use std::collections::{HashMap, HashSet};
use std::fs::{self, File};
use std::io::{self, BufRead, BufReader, Read};
use std::path::{Path, PathBuf};
use std::process::Command;
use std::time::Instant;

use clap::Parser;
use lzma_rust2::XzReader;
use rayon::prelude::*;
use rusqlite::{Connection, params};
use sudachi::analysis::stateful_tokenizer::StatefulTokenizer;
use sudachi::config::Config;
use sudachi::dic::dictionary::JapaneseDictionary;
use sudachi::dic::subset::InfoSubset;
use sudachi::prelude::*;

use crate::pos_rules::{
    CC100_JA_URL, LeftIdPosTable, download_file, ensure_left_id_def, format_commas, get_inflected_pos,
    is_discarded_pos, is_symbol_major, is_valid_numeral_token, is_valid_token, kata_to_hira,
    load_left_id_pos_table, open_http_reader, split_sentences, word_entry_rejection_reason,
};

type DynError = Box<dyn std::error::Error + Send + Sync>;

#[derive(Parser, Debug, Clone)]
#[command(
    name = "build_dictionary",
    about = "Build integrated SQLite dictionary DB from CC100 corpus in a single pass"
)]
pub struct BuildDictionaryArgs {
    /// 解析する段落数
    #[arg(short = 'c', long = "count", default_value_t = 10_000)]
    pub count: usize,

    /// Sudachi分割モード (A, B, C)
    #[arg(short = 'm', long = "mode", default_value = "C")]
    pub mode: String,

    /// Sudachi辞書種別 (small, core, full)
    #[arg(short = 'd', long = "dict", default_value = "full")]
    pub dict: String,

    /// Sudachi辞書バイナリ (.dic) を明示指定
    #[arg(long = "dict-path")]
    pub dict_path: Option<PathBuf>,

    /// 並列ワーカー数 (デフォルト: 最大12)
    #[arg(short = 'w', long = "workers", default_value_t = default_workers())]
    pub workers: usize,

    /// 次単語予測の累積出現カバー率上限
    #[arg(long = "coverage", default_value_t = 0.8)]
    pub coverage: f64,

    /// コーパスを再走査せず既存の集計用SQLite DBからIME用DBを再生成する
    #[arg(long = "export-only", default_value_t = false)]
    pub export_only: bool,

    /// 成果物出力ディレクトリ
    #[arg(long = "outdir", default_value = "output")]
    pub outdir: PathBuf,

    /// Wikipedia ダンプから解析する記事数上限 (デフォルト: 10,000)
    #[arg(long = "wiki-count", default_value_t = 10_000)]
    pub wiki_count: usize,

    /// アセット配備先ディレクトリ
    #[arg(long = "assets-dir", default_value = "app/src/main/assets/dictionary")]
    pub assets_dir: PathBuf,

    /// ダウンロード/コーパス保存先
    #[arg(long = "download-dir", default_value = "downloads")]
    pub download_dir: PathBuf,

    /// 抽出段落テキストキャッシュの保存先
    #[arg(long = "cache-dir", default_value = "cache")]
    pub cache_dir: PathBuf,

    /// 集計用一時SQLiteデータベースパス
    #[arg(long = "db-file", default_value = "cache/transitions_temp.db")]
    pub db_file: PathBuf,

    /// left-id.def を参照して集約後の理論品詞一覧を表示して終了
    #[arg(long = "show-pos-list", default_value_t = false)]
    pub show_pos_list: bool,
}

pub fn default_workers() -> usize {
    std::thread::available_parallelism()
        .map(|n| n.get())
        .unwrap_or(4)
        .min(12)
        .max(1)
}

#[derive(Debug, Clone)]
pub struct ImeDbStats {
    pub pos_count: usize,
    pub reading_pos_count: usize,
    pub surface_count: usize,
    pub pos_transition_count: usize,
    pub word_transition_count: usize,
}

#[derive(Default)]
struct BatchCounts {
    words: HashMap<(String, String, i32), i64>,
    pos_trans: HashMap<(i32, i32), i64>,
    pos_examples: HashMap<(i32, i32, String, String), i64>,
    word_trans: HashMap<(String, String, i32, String, String, i32), i64>,
    rejected_entries: HashMap<(String, String, String, String), i64>,
}

impl BatchCounts {
    fn merge_from(&mut self, other: BatchCounts) {
        for (k, v) in other.words {
            *self.words.entry(k).or_insert(0) += v;
        }
        for (k, v) in other.pos_trans {
            *self.pos_trans.entry(k).or_insert(0) += v;
        }
        for (k, v) in other.pos_examples {
            *self.pos_examples.entry(k).or_insert(0) += v;
        }
        for (k, v) in other.word_trans {
            *self.word_trans.entry(k).or_insert(0) += v;
        }
        for (k, v) in other.rejected_entries {
            *self.rejected_entries.entry(k).or_insert(0) += v;
        }
    }

    fn clear(&mut self) {
        self.words.clear();
        self.pos_trans.clear();
        self.pos_examples.clear();
        self.word_trans.clear();
        self.rejected_entries.clear();
    }
}

pub fn parse_split_mode(mode: &str) -> Result<Mode, DynError> {
    match mode.to_ascii_uppercase().as_str() {
        "A" => Ok(Mode::A),
        "B" => Ok(Mode::B),
        "C" => Ok(Mode::C),
        _ => Err(format!("不正なSudachi分割モードです: {mode} (A, B, C のいずれかを指定)").into()),
    }
}

pub fn open_sudachi_dictionary(dict_path: &Path) -> Result<JapaneseDictionary, DynError> {
    let mut cfg = Config::new_embedded()?.with_system_dic(dict_path.to_path_buf());
    cfg.path_rewrite_plugins.retain(|p| {
        p.get("class")
            .and_then(|v| v.as_str())
            .map(|s| !s.contains("JoinNumericPlugin"))
            .unwrap_or(true)
    });
    Ok(JapaneseDictionary::from_cfg(&cfg)?)
}

fn detect_python_sudachi_dict(dict_type: &str) -> Option<PathBuf> {
    let module_name = format!("sudachidict_{dict_type}");
    let script = format!(
        "import {module_name}, pathlib; print(pathlib.Path({module_name}.__file__).parent / 'resources' / 'system.dic')"
    );
    let output = Command::new("python").args(["-c", &script]).output().ok()?;
    if !output.status.success() {
        return None;
    }
    let out = String::from_utf8_lossy(&output.stdout).trim().to_string();
    if out.is_empty() {
        return None;
    }
    let p = PathBuf::from(out);
    if p.is_file() && fs::metadata(&p).map(|m| m.len() > 0).unwrap_or(false) {
        Some(p)
    } else {
        None
    }
}

pub fn resolve_sudachi_dict_path(
    dict_type: &str,
    explicit_path: Option<&Path>,
    download_dir: &Path,
) -> Result<PathBuf, DynError> {
    if let Some(p) = explicit_path {
        if !p.is_file() {
            return Err(format!("指定されたSudachi辞書ファイルが見つかりません: {}", p.display()).into());
        }
        return Ok(p.to_path_buf());
    }

    let normalized = dict_type.to_ascii_lowercase();
    let local_candidates = [
        download_dir.join(format!("system_{normalized}.dic")),
        download_dir.join("system.dic"),
        PathBuf::from(format!("downloads/system_{normalized}.dic")),
    ];
    for candidate in local_candidates {
        if candidate.is_file() && fs::metadata(&candidate)?.len() > 0 {
            return Ok(candidate);
        }
    }

    if let Some(py_dic) = detect_python_sudachi_dict(&normalized) {
        return Ok(py_dic);
    }

    fs::create_dir_all(download_dir)?;
    let target_dic = download_dir.join(format!("system_{normalized}.dic"));
    let zip_path = download_dir.join(format!("sudachi-dictionary-latest-{normalized}.zip"));
    let urls = [
        format!(
            "http://sudachi.s3-website-ap-northeast-1.amazonaws.com/sudachidict/v1/sudachi-dictionary-latest-{normalized}.zip"
        ),
        format!(
            "http://sudachi.s3-website-ap-northeast-1.amazonaws.com/sudachidict/sudachi-dictionary-latest-{normalized}.zip"
        ),
    ];

    if !zip_path.is_file() || fs::metadata(&zip_path)?.len() == 0 {
        let mut last_err: Option<DynError> = None;
        for url in &urls {
            println!("Downloading Sudachi Dictionary: {} -> {}", url, zip_path.display());
            match download_file(url, &zip_path, "Mozilla/5.0 (PonzuIME/1.0)") {
                Ok(()) => {
                    last_err = None;
                    break;
                }
                Err(e) => last_err = Some(e),
            }
        }
        if let Some(err) = last_err {
            return Err(format!(
                "Sudachi辞書のダウンロードに失敗しました。--dict-path で system_{normalized}.dic を指定してください: {err}"
            )
            .into());
        }
    }

    println!(
        "{} から辞書バイナリを展開中 -> {}",
        zip_path
            .file_name()
            .and_then(|s| s.to_str())
            .unwrap_or("sudachi.zip"),
        target_dic.display()
    );
    let zip_file = File::open(&zip_path)?;
    let mut archive = zip::ZipArchive::new(zip_file)?;
    let mut found = false;
    for i in 0..archive.len() {
        let mut entry = archive.by_index(i)?;
        if entry.name()?.ends_with(".dic") {
            let mut out = File::create(&target_dic)?;
            io::copy(&mut entry, &mut out)?;
            found = true;
            break;
        }
    }
    if !found {
        return Err(format!("{} 内に .dic ファイルが見つかりません", zip_path.display()).into());
    }
    Ok(target_dic)
}

fn process_sentence_tokens(
    morphemes: &MorphemeList<&JapaneseDictionary>,
    pos_to_id: &HashMap<String, i32>,
    counts: &mut BatchCounts,
    valid_chain: &mut Vec<(String, String, i32)>,
    sentence_first_pos: &mut Option<i32>,
    sentence_last_pos: &mut Option<i32>,
) {
    let record_chain = |chain: &[(String, String, i32)], counts: &mut BatchCounts| {
        if chain.len() < 2 {
            return;
        }
        for pair in chain.windows(2) {
            let (s1, r1, pid1) = &pair[0];
            let (s2, r2, pid2) = &pair[1];
            *counts.pos_trans.entry((*pid1, *pid2)).or_insert(0) += 1;
            *counts
                .pos_examples
                .entry((*pid1, *pid2, s1.clone(), s2.clone()))
                .or_insert(0) += 1;
            *counts
                .word_trans
                .entry((
                    r1.clone(),
                    s1.clone(),
                    *pid1,
                    r2.clone(),
                    s2.clone(),
                    *pid2,
                ))
                .or_insert(0) += 1;
        }
    };

    for m in morphemes.iter() {
        if m.is_oov() {
            record_chain(valid_chain, counts);
            valid_chain.clear();
            continue;
        }

        let surface_ref = m.surface();
        let surface: &str = surface_ref.as_ref();
        let reading = kata_to_hira(m.reading_form());
        let pos = m.part_of_speech();
        let pos_major = pos[0].as_str();

        let is_symbol = is_symbol_major(pos_major);
        let is_numeral = pos_major == "名詞" && pos[1].as_str() == "数詞";
        let is_valid_entry = if is_symbol {
            !surface.is_empty() && !reading.is_empty() && reading != "*"
        } else if is_numeral {
            is_valid_numeral_token(surface, &reading)
        } else {
            is_valid_token(surface, &reading)
        };

        if is_valid_entry && !is_discarded_pos(pos) {
            let pos_tag = get_inflected_pos(pos);
            if let Some(reason) = word_entry_rejection_reason(surface, &reading, &pos_tag) {
                *counts
                    .rejected_entries
                    .entry((reading, surface.to_string(), pos_tag, reason.to_string()))
                    .or_insert(0) += 1;
                record_chain(valid_chain, counts);
                valid_chain.clear();
            } else if let Some(&pos_id) = pos_to_id.get(&pos_tag) {
                *counts
                    .words
                    .entry((reading.clone(), surface.to_string(), pos_id))
                    .or_insert(0) += 1;
                valid_chain.push((surface.to_string(), reading, pos_id));
                if sentence_first_pos.is_none() {
                    *sentence_first_pos = Some(pos_id);
                }
                *sentence_last_pos = Some(pos_id);
            } else {
                record_chain(valid_chain, counts);
                valid_chain.clear();
            }
        } else {
            record_chain(valid_chain, counts);
            valid_chain.clear();
        }
    }
}

fn process_paragraph_slice(
    paragraphs: &[String],
    tokenizer: &mut StatefulTokenizer<&JapaneseDictionary>,
    morphemes: &mut MorphemeList<&JapaneseDictionary>,
    pos_to_id: &HashMap<String, i32>,
) -> BatchCounts {
    let mut counts = BatchCounts::default();
    let mut valid_chain: Vec<(String, String, i32)> = Vec::new();

    for text in paragraphs {
        for raw_sentence in split_sentences(text) {
            let sentence = raw_sentence.trim();
            if sentence.is_empty() {
                continue;
            }

            valid_chain.clear();
            let mut sentence_first_pos: Option<i32> = None;
            let mut sentence_last_pos: Option<i32> = None;

            tokenizer.reset().push_str(sentence);
            if tokenizer.do_tokenize().is_ok() && morphemes.collect_results(tokenizer).is_ok() {
                process_sentence_tokens(
                    morphemes,
                    pos_to_id,
                    &mut counts,
                    &mut valid_chain,
                    &mut sentence_first_pos,
                    &mut sentence_last_pos,
                );
            } else {
                let chars: Vec<char> = sentence.chars().collect();
                for chunk in chars.chunks(2000) {
                    let sub: String = chunk.iter().collect();
                    tokenizer.reset().push_str(&sub);
                    if tokenizer.do_tokenize().is_ok()
                        && morphemes.collect_results(tokenizer).is_ok()
                    {
                        process_sentence_tokens(
                            morphemes,
                            pos_to_id,
                            &mut counts,
                            &mut valid_chain,
                            &mut sentence_first_pos,
                            &mut sentence_last_pos,
                        );
                    }
                }
            }

            if valid_chain.len() >= 2 {
                for pair in valid_chain.windows(2) {
                    let (s1, r1, pid1) = &pair[0];
                    let (s2, r2, pid2) = &pair[1];
                    *counts.pos_trans.entry((*pid1, *pid2)).or_insert(0) += 1;
                    *counts
                        .pos_examples
                        .entry((*pid1, *pid2, s1.clone(), s2.clone()))
                        .or_insert(0) += 1;
                    *counts
                        .word_trans
                        .entry((
                            r1.clone(),
                            s1.clone(),
                            *pid1,
                            r2.clone(),
                            s2.clone(),
                            *pid2,
                        ))
                        .or_insert(0) += 1;
                }
            }
            if let (Some(first_pos), Some(last_pos)) = (sentence_first_pos, sentence_last_pos) {
                *counts.pos_trans.entry((0, first_pos)).or_insert(0) += 1;
                *counts.pos_trans.entry((last_pos, 0)).or_insert(0) += 1;
            }
        }
    }

    counts
}

fn setup_database(db_path: &Path, reset_all: bool) -> Result<Connection, DynError> {
    if reset_all {
        let base = db_path.to_string_lossy().to_string();
        for p in [
            PathBuf::from(&base),
            PathBuf::from(format!("{base}-wal")),
            PathBuf::from(format!("{base}-shm")),
        ] {
            let _ = fs::remove_file(p);
        }
    }

    let conn = Connection::open(db_path)?;
    conn.execute_batch(
        "
        PRAGMA journal_mode = WAL;
        PRAGMA synchronous = NORMAL;
        PRAGMA cache_size = -64000;
        ",
    )?;

    if reset_all {
        conn.execute_batch(
            "
            DROP TABLE IF EXISTS words;
            DROP TABLE IF EXISTS pos_transitions;
            DROP TABLE IF EXISTS pos_examples;
            DROP TABLE IF EXISTS word_transitions;
            DROP TABLE IF EXISTS rejected_entries;
            ",
        )?;
    }

    conn.execute_batch(
        "
        CREATE TABLE IF NOT EXISTS words (
            reading TEXT,
            surface TEXT,
            pos_id INTEGER,
            count INTEGER,
            PRIMARY KEY (reading, surface, pos_id)
        );
        CREATE TABLE IF NOT EXISTS pos_transitions (
            p1 INTEGER,
            p2 INTEGER,
            count INTEGER,
            PRIMARY KEY (p1, p2)
        );
        CREATE TABLE IF NOT EXISTS pos_examples (
            p1 INTEGER,
            p2 INTEGER,
            w1 TEXT,
            w2 TEXT,
            count INTEGER,
            PRIMARY KEY (p1, p2, w1, w2)
        );
        CREATE TABLE IF NOT EXISTS word_transitions (
            r1 TEXT,
            w1 TEXT,
            p1 INTEGER,
            r2 TEXT,
            w2 TEXT,
            p2 INTEGER,
            count INTEGER,
            PRIMARY KEY (r1, w1, p1, r2, w2, p2)
        );
        CREATE TABLE IF NOT EXISTS rejected_entries (
            reading TEXT,
            surface TEXT,
            pos_tag TEXT,
            reason TEXT,
            count INTEGER,
            PRIMARY KEY (reading, surface, pos_tag, reason)
        );
        ",
    )?;

    Ok(conn)
}

fn flush_to_sqlite(conn: &mut Connection, counts: &mut BatchCounts) -> Result<(), DynError> {
    let tx = conn.transaction()?;

    if !counts.words.is_empty() {
        let mut stmt = tx.prepare_cached(
            "INSERT INTO words (reading, surface, pos_id, count) VALUES (?1, ?2, ?3, ?4)
             ON CONFLICT(reading, surface, pos_id) DO UPDATE SET count = count + excluded.count;",
        )?;
        for ((r, s, pid), cnt) in &counts.words {
            stmt.execute(params![r, s, pid, cnt])?;
        }
    }

    if !counts.pos_trans.is_empty() {
        let mut stmt = tx.prepare_cached(
            "INSERT INTO pos_transitions (p1, p2, count) VALUES (?1, ?2, ?3)
             ON CONFLICT(p1, p2) DO UPDATE SET count = count + excluded.count;",
        )?;
        for ((p1, p2), cnt) in &counts.pos_trans {
            stmt.execute(params![p1, p2, cnt])?;
        }
    }

    if !counts.pos_examples.is_empty() {
        let mut stmt = tx.prepare_cached(
            "INSERT INTO pos_examples (p1, p2, w1, w2, count) VALUES (?1, ?2, ?3, ?4, ?5)
             ON CONFLICT(p1, p2, w1, w2) DO UPDATE SET count = count + excluded.count;",
        )?;
        for ((p1, p2, w1, w2), cnt) in &counts.pos_examples {
            stmt.execute(params![p1, p2, w1, w2, cnt])?;
        }
    }

    if !counts.word_trans.is_empty() {
        let mut stmt = tx.prepare_cached(
            "INSERT INTO word_transitions (r1, w1, p1, r2, w2, p2, count) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)
             ON CONFLICT(r1, w1, p1, r2, w2, p2) DO UPDATE SET count = count + excluded.count;",
        )?;
        for ((r1, w1, p1, r2, w2, p2), cnt) in &counts.word_trans {
            stmt.execute(params![r1, w1, p1, r2, w2, p2, cnt])?;
        }
    }

    if !counts.rejected_entries.is_empty() {
        let mut stmt = tx.prepare_cached(
            "INSERT INTO rejected_entries (reading, surface, pos_tag, reason, count) VALUES (?1, ?2, ?3, ?4, ?5)
             ON CONFLICT(reading, surface, pos_tag, reason) DO UPDATE SET count = count + excluded.count;",
        )?;
        for ((r, s, pos_tag, reason), cnt) in &counts.rejected_entries {
            stmt.execute(params![r, s, pos_tag, reason, cnt])?;
        }
    }

    tx.commit()?;
    counts.clear();
    Ok(())
}

fn load_sudachi_symbol_entries(
    dict: &JapaneseDictionary,
    pos_to_id: &HashMap<String, i32>,
) -> Result<Vec<(String, String, i32)>, DynError> {
    let mut seen: HashSet<(String, String, i32)> = HashSet::new();
    let mut entries: Vec<(String, String, i32)> = Vec::new();
    let subset = InfoSubset::HEADWORD | InfoSubset::READING_FORM | InfoSubset::POS_ID;

    for morpheme_res in dict.entries_subset(subset) {
        let m = morpheme_res?;
        let pos = m.part_of_speech();
        if !is_symbol_major(pos[0].as_str()) {
            continue;
        }
        if is_discarded_pos(pos) {
            continue;
        }
        let pos_tag = get_inflected_pos(pos);
        let Some(&pos_id) = pos_to_id.get(&pos_tag) else {
            continue;
        };
        let surface = m.surface().to_string();
        let reading = kata_to_hira(m.reading_form());
        if surface.is_empty() || reading.is_empty() || reading == "*" {
            continue;
        }
        let key = (reading, surface, pos_id);
        if seen.insert(key.clone()) {
            entries.push(key);
        }
    }

    Ok(entries)
}

fn seed_symbol_entries(
    conn: &mut Connection,
    dict: &JapaneseDictionary,
    pos_to_id: &HashMap<String, i32>,
) -> Result<(usize, usize), DynError> {
    let symbol_entries = load_sudachi_symbol_entries(dict, pos_to_id)?;
    if symbol_entries.is_empty() {
        return Ok((0, 0));
    }

    let mut inserted = 0usize;
    let tx = conn.transaction()?;
    {
        let mut stmt = tx.prepare_cached(
            "INSERT OR IGNORE INTO words (reading, surface, pos_id, count) VALUES (?1, ?2, ?3, 1);",
        )?;
        for (reading, surface, pos_id) in &symbol_entries {
            inserted += stmt.execute(params![reading, surface, pos_id])?;
        }
    }
    tx.commit()?;
    Ok((symbol_entries.len(), inserted))
}

fn filter_existing_dictionary_entries(
    conn: &mut Connection,
    id_to_pos: &HashMap<i32, String>,
) -> Result<usize, DynError> {
    let mut rejected: HashMap<(String, String, String, String), i64> = HashMap::new();
    let mut keys_to_delete: Vec<(String, String, i32)> = Vec::new();

    {
        let mut stmt = conn.prepare("SELECT reading, surface, pos_id, count FROM words;")?;
        let rows = stmt.query_map([], |row| {
            Ok((
                row.get::<_, String>(0)?,
                row.get::<_, String>(1)?,
                row.get::<_, i32>(2)?,
                row.get::<_, i64>(3)?,
            ))
        })?;
        for row_res in rows {
            let (reading, surface, pos_id, count) = row_res?;
            let Some(pos_tag) = id_to_pos.get(&pos_id) else {
                continue;
            };
            if let Some(reason) = word_entry_rejection_reason(&surface, &reading, pos_tag) {
                *rejected
                    .entry((
                        reading.clone(),
                        surface.clone(),
                        pos_tag.clone(),
                        reason.to_string(),
                    ))
                    .or_insert(0) += count;
                keys_to_delete.push((reading, surface, pos_id));
            }
        }
    }

    if !rejected.is_empty() {
        let tx = conn.transaction()?;
        {
            let mut del_stmt = tx.prepare_cached(
                "DELETE FROM words WHERE reading = ?1 AND surface = ?2 AND pos_id = ?3;",
            )?;
            for (r, s, pid) in &keys_to_delete {
                del_stmt.execute(params![r, s, pid])?;
            }
            let mut ins_stmt = tx.prepare_cached(
                "INSERT INTO rejected_entries (reading, surface, pos_tag, reason, count)
                 VALUES (?1, ?2, ?3, ?4, ?5)
                 ON CONFLICT(reading, surface, pos_tag, reason) DO UPDATE SET count = count + excluded.count;",
            )?;
            for ((r, s, pos_tag, reason), cnt) in &rejected {
                ins_stmt.execute(params![r, s, pos_tag, reason, cnt])?;
            }
        }
        tx.commit()?;
    }

    Ok(keys_to_delete.len())
}

fn filter_low_frequency_long_nouns(
    conn: &Connection,
    pos_to_id: &HashMap<String, i32>,
) -> Result<usize, DynError> {
    let noun_ids: Vec<i32> = pos_to_id
        .iter()
        .filter(|(tag, _)| tag.starts_with("名詞"))
        .map(|(_, &pid)| pid)
        .collect();
    if noun_ids.is_empty() {
        return Ok(0);
    }
    let placeholders = vec!["?"; noun_ids.len()].join(",");
    let sql = format!(
        "DELETE FROM words WHERE count < 2 AND pos_id IN ({placeholders}) AND LENGTH(surface) > 4;"
    );
    let deleted = conn.execute(&sql, rusqlite::params_from_iter(noun_ids.iter()))?;
    Ok(deleted)
}

fn export_ime_database_from_aggregate_db(
    source_conn: &Connection,
    pos_table: &LeftIdPosTable,
    download_dir: &Path,
    db_path: &Path,
    assets_dir: &Path,
    coverage: f64,
    default_transition_cost: i32,
) -> Result<ImeDbStats, DynError> {
    let id_to_pos = &pos_table.id_to_pos;
    let num_pos = id_to_pos.len();
    for pid in 0..num_pos {
        if !id_to_pos.contains_key(&(pid as i32)) {
            return Err("品詞IDは0から連続した値である必要があります".into());
        }
    }

    let total_words: i64 = source_conn
        .query_row("SELECT COALESCE(SUM(count), 0) FROM words;", [], |r| {
            r.get::<_, i64>(0)
        })?
        .max(1);

    let mut group_costs: Vec<(String, i32, i32)> = Vec::new();
    {
        let mut stmt = source_conn
            .prepare("SELECT reading, pos_id, SUM(count) FROM words GROUP BY reading, pos_id;")?;
        let rows = stmt.query_map([], |row| {
            Ok((
                row.get::<_, String>(0)?,
                row.get::<_, i32>(1)?,
                row.get::<_, i64>(2)?,
            ))
        })?;
        for row_res in rows {
            let (reading, pos_id, group_count) = row_res?;
            let prob = (group_count as f64 + 0.5) / (total_words as f64 + 0.5 * 100000.0);
            let cost = (-1000.0 * prob.ln()).round() as i32;
            group_costs.push((reading, pos_id, cost.clamp(0, 32767)));
        }
    }

    let matrix = if let Some(sudachi_matrix) = find_and_aggregate_sudachi_matrix(download_dir, pos_table, num_pos) {
        sudachi_matrix
    } else {
        vec![default_transition_cost; num_pos * num_pos]
    };

    let total_word_transition_count: i64 = source_conn
        .query_row(
            "SELECT COALESCE(SUM(wt.count), 0)
             FROM word_transitions wt
             INNER JOIN words w_prev
                 ON wt.r1 = w_prev.reading AND wt.w1 = w_prev.surface AND wt.p1 = w_prev.pos_id
             INNER JOIN words w_next
                 ON wt.r2 = w_next.reading AND wt.w2 = w_next.surface AND wt.p2 = w_next.pos_id
             INNER JOIN pos_transitions pt
                 ON wt.p1 = pt.p1 AND wt.p2 = pt.p2;",
            [],
            |r| r.get::<_, i64>(0),
        )?
        .max(1);

    let target_cumulative_count = if coverage > 0.0 && coverage < 1.0 {
        Some((total_word_transition_count as f64) * coverage)
    } else {
        None
    };

    source_conn.execute(
        "CREATE INDEX IF NOT EXISTS idx_word_trans ON word_transitions (count DESC, w1 ASC, w2 ASC);",
        [],
    )?;

    if let Some(parent) = db_path.parent() {
        fs::create_dir_all(parent)?;
    }
    let tmp_path = db_path.with_file_name(format!(
        ".{}.{}.tmp",
        db_path
            .file_name()
            .and_then(|s| s.to_str())
            .unwrap_or("ime_dictionary.db"),
        std::process::id()
    ));
    let _ = fs::remove_file(&tmp_path);

    let mut surface_count = 0usize;
    let mut word_transition_count = 0usize;

    let build_res = (|| -> Result<(), DynError> {
        let mut target_conn = Connection::open(&tmp_path)?;
        target_conn.execute_batch("PRAGMA foreign_keys = ON;")?;
        let tx = target_conn.transaction()?;

        tx.execute_batch(
            "
            CREATE TABLE metadata (key TEXT PRIMARY KEY, value TEXT NOT NULL);
            CREATE TABLE pos_tags (
                pos_id INTEGER PRIMARY KEY,
                pos_tag TEXT NOT NULL UNIQUE
            );
            CREATE TABLE reading_pos (
                reading TEXT NOT NULL,
                pos_id INTEGER NOT NULL,
                word_cost INTEGER NOT NULL,
                PRIMARY KEY (reading, pos_id),
                FOREIGN KEY (pos_id) REFERENCES pos_tags(pos_id)
            );
            CREATE TABLE surface_candidates (
                reading TEXT NOT NULL,
                pos_id INTEGER NOT NULL,
                surface TEXT NOT NULL,
                score INTEGER NOT NULL,
                PRIMARY KEY (reading, pos_id, surface),
                FOREIGN KEY (reading, pos_id)
                    REFERENCES reading_pos(reading, pos_id)
            );
            CREATE TABLE pos_transition_costs (
                previous_pos_id INTEGER NOT NULL,
                next_pos_id INTEGER NOT NULL,
                cost INTEGER NOT NULL,
                PRIMARY KEY (previous_pos_id, next_pos_id),
                FOREIGN KEY (previous_pos_id) REFERENCES pos_tags(pos_id),
                FOREIGN KEY (next_pos_id) REFERENCES pos_tags(pos_id)
            );
            CREATE TABLE word_transitions (
                previous_reading TEXT NOT NULL,
                previous_surface TEXT NOT NULL,
                previous_pos_id INTEGER NOT NULL,
                next_reading TEXT NOT NULL,
                next_surface TEXT NOT NULL,
                next_pos_id INTEGER NOT NULL,
                occurrence_percent REAL NOT NULL,
                PRIMARY KEY (
                    previous_reading, previous_surface, previous_pos_id,
                    next_reading, next_surface, next_pos_id
                ),
                FOREIGN KEY (previous_pos_id) REFERENCES pos_tags(pos_id),
                FOREIGN KEY (next_pos_id) REFERENCES pos_tags(pos_id)
            );
            CREATE TABLE debug_excluded_candidates (
                reading TEXT NOT NULL,
                surface TEXT NOT NULL,
                pos_tag TEXT NOT NULL,
                reason TEXT NOT NULL,
                count INTEGER NOT NULL,
                PRIMARY KEY (reading, surface, pos_tag, reason)
            );
            ",
        )?;

        let out_dir = db_path.parent().unwrap_or_else(|| Path::new("output"));

        {
            let mut stmt = tx.prepare("INSERT INTO pos_tags (pos_id, pos_tag) VALUES (?1, ?2);")?;
            for pid in 0..num_pos {
                let tag = &id_to_pos[&(pid as i32)];
                stmt.execute(params![pid as i32, tag])?;
            }
            if let Err(e) = export_pos_definitions(num_pos, id_to_pos, out_dir, assets_dir) {
                eprintln!("  警告: 品詞定義 TSV/BIN 出力失敗: {e}");
            }
        }

        {
            let mut stmt = tx.prepare("INSERT INTO metadata (key, value) VALUES (?1, ?2);")?;
            stmt.execute(params!["schema_version", "1"])?;
            stmt.execute(params!["pos_count", num_pos.to_string()])?;
            stmt.execute(params!["bos_eos_pos_id", "0"])?;
            stmt.execute(params![
                "default_transition_cost",
                default_transition_cost.to_string()
            ])?;
        }

        {
            let mut src_stmt = source_conn
                .prepare("SELECT reading, surface, pos_tag, reason, count FROM rejected_entries;")?;
            let mut dst_stmt = tx.prepare(
                "INSERT INTO debug_excluded_candidates (reading, surface, pos_tag, reason, count)
                 VALUES (?1, ?2, ?3, ?4, ?5);",
            )?;
            let rows = src_stmt.query_map([], |row| {
                Ok((
                    row.get::<_, String>(0)?,
                    row.get::<_, String>(1)?,
                    row.get::<_, String>(2)?,
                    row.get::<_, String>(3)?,
                    row.get::<_, i64>(4)?,
                ))
            })?;
            for row_res in rows {
                let (r, s, pt, reason, cnt) = row_res?;
                dst_stmt.execute(params![r, s, pt, reason, cnt])?;
            }
        }

        {
            let mut dst_stmt = tx.prepare(
                "INSERT INTO reading_pos (reading, pos_id, word_cost) VALUES (?1, ?2, ?3);",
            )?;
            for (reading, pos_id, word_cost) in &group_costs {
                dst_stmt.execute(params![reading, pos_id, word_cost])?;
            }
        }

        {
            let mut src_stmt = source_conn.prepare(
                "SELECT reading, surface, pos_id, count
                 FROM words
                 ORDER BY reading ASC, pos_id ASC, count DESC, surface ASC;",
            )?;
            let mut dst_stmt = tx.prepare(
                "INSERT INTO surface_candidates (reading, pos_id, surface, score)
                 VALUES (?1, ?2, ?3, ?4);",
            )?;
            let mut current_group: Option<(String, i32)> = None;
            let mut score = 999i64;
            let rows = src_stmt.query_map([], |row| {
                Ok((
                    row.get::<_, String>(0)?,
                    row.get::<_, String>(1)?,
                    row.get::<_, i32>(2)?,
                ))
            })?;
            for row_res in rows {
                let (reading, surface, pos_id) = row_res?;
                let same_group = current_group
                    .as_ref()
                    .map(|(cr, cp)| cr == &reading && *cp == pos_id)
                    .unwrap_or(false);
                if !same_group {
                    current_group = Some((reading.clone(), pos_id));
                    score = 999;
                } else {
                    score = (score - 1).max(1);
                }
                dst_stmt.execute(params![reading, pos_id, surface, score])?;
                surface_count += 1;
            }
        }

        {
            let mut dst_stmt = tx.prepare(
                "INSERT INTO pos_transition_costs (previous_pos_id, next_pos_id, cost)
                 VALUES (?1, ?2, ?3);",
            )?;
            for (index, &cost) in matrix.iter().enumerate() {
                dst_stmt.execute(params![(index / num_pos) as i32, (index % num_pos) as i32, cost])?;
            }
            if let Err(e) = export_pos_matrix(num_pos, id_to_pos, &matrix, out_dir, assets_dir) {
                eprintln!("  警告: 接続マトリクス TSV/BIN 出力失敗: {e}");
            }
        }

        {
            let mut src_stmt = source_conn.prepare(
                "SELECT wt.r1, wt.w1, wt.p1, wt.r2, wt.w2, wt.p2, wt.count
                 FROM word_transitions wt
                 INNER JOIN words w_prev
                     ON wt.r1 = w_prev.reading AND wt.w1 = w_prev.surface AND wt.p1 = w_prev.pos_id
                 INNER JOIN words w_next
                     ON wt.r2 = w_next.reading AND wt.w2 = w_next.surface AND wt.p2 = w_next.pos_id
                 INNER JOIN pos_transitions pt
                     ON wt.p1 = pt.p1 AND wt.p2 = pt.p2
                 ORDER BY wt.count DESC, wt.w1 ASC, wt.w2 ASC;",
            )?;
            let mut dst_stmt = tx.prepare(
                "INSERT INTO word_transitions (
                     previous_reading, previous_surface, previous_pos_id,
                     next_reading, next_surface, next_pos_id, occurrence_percent
                 ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7);",
            )?;
            let mut cumulative_count = 0i64;
            let rows = src_stmt.query_map([], |row| {
                Ok((
                    row.get::<_, String>(0)?,
                    row.get::<_, String>(1)?,
                    row.get::<_, i32>(2)?,
                    row.get::<_, String>(3)?,
                    row.get::<_, String>(4)?,
                    row.get::<_, i32>(5)?,
                    row.get::<_, i64>(6)?,
                ))
            })?;
            for row_res in rows {
                let (r1, w1, p1, r2, w2, p2, cnt) = row_res?;
                let pct = (cnt as f64) / (total_word_transition_count as f64) * 100.0;
                dst_stmt.execute(params![r1, w1, p1, r2, w2, p2, pct])?;
                word_transition_count += 1;
                cumulative_count += cnt;
                if let Some(target) = target_cumulative_count {
                    if (cumulative_count as f64) >= target {
                        break;
                    }
                }
            }
        }

        tx.execute_batch(
            "
            CREATE INDEX idx_surface_candidates_rank
            ON surface_candidates (reading, pos_id, score DESC, surface ASC);
            CREATE INDEX idx_word_transitions_previous_surface
            ON word_transitions (previous_surface);
            ",
        )?;

        tx.commit()?;
        Ok(())
    })();

    match build_res {
        Ok(()) => {
            if db_path.exists() {
                let _ = fs::remove_file(db_path);
            }
            fs::rename(&tmp_path, db_path)?;
            Ok(ImeDbStats {
                pos_count: num_pos,
                reading_pos_count: group_costs.len(),
                surface_count,
                pos_transition_count: matrix.len(),
                word_transition_count,
            })
        }
        Err(e) => {
            let _ = fs::remove_file(&tmp_path);
            Err(e)
        }
    }
}

fn for_each_corpus_batch<F>(
    target_count: usize,
    batch_size: usize,
    cache_file: &Path,
    local_xz: Option<&Path>,
    mut on_batch: F,
) -> Result<(), DynError>
where
    F: FnMut(Vec<String>) -> Result<(), DynError>,
{
    let mut accumulated: Vec<String> = Vec::with_capacity(batch_size);
    let mut total_yielded = 0usize;

    let emit_if_ready = |accumulated: &mut Vec<String>,
                         total_yielded: &mut usize,
                         on_batch: &mut F,
                         force: bool|
     -> Result<(), DynError> {
        if accumulated.is_empty() || *total_yielded >= target_count {
            return Ok(());
        }
        let remaining = target_count - *total_yielded;
        if force || accumulated.len() >= batch_size.min(remaining) {
            let take_n = remaining.min(accumulated.len());
            let batch: Vec<String> = accumulated.drain(..take_n).collect();
            *total_yielded += batch.len();
            on_batch(batch)?;
        }
        Ok(())
    };

    if cache_file.is_file() && fs::metadata(cache_file)?.len() > 0 {
        println!("  Corpus Source: Cache Text ({})", cache_file.display());
        let text = fs::read_to_string(cache_file)?;
        for part in text.split("\n\n") {
            let clean = part.trim();
            if !clean.is_empty() {
                accumulated.push(clean.to_string());
                emit_if_ready(&mut accumulated, &mut total_yielded, &mut on_batch, false)?;
                if total_yielded >= target_count {
                    break;
                }
            }
        }
        emit_if_ready(&mut accumulated, &mut total_yielded, &mut on_batch, true)?;
    } else if let Some(xz_path) = local_xz {
        println!("  Corpus Source: Local Archive ({})", xz_path.display());
        let file = File::open(xz_path)?;
        let xz_reader = XzReader::new(BufReader::with_capacity(1024 * 1024, file), true);
        let mut reader = BufReader::with_capacity(1024 * 1024, xz_reader);
        let mut current_lines: Vec<String> = Vec::new();
        let mut line_buf: Vec<u8> = Vec::new();

        while total_yielded < target_count {
            line_buf.clear();
            let n = reader.read_until(b'\n', &mut line_buf)?;
            if n == 0 {
                break;
            }
            let line = String::from_utf8_lossy(&line_buf);
            let trimmed = line.trim();
            if trimmed.is_empty() {
                if !current_lines.is_empty() {
                    let p_clean = current_lines.join("\n").trim().to_string();
                    current_lines.clear();
                    if p_clean.chars().count() >= 20 {
                        accumulated.push(p_clean);
                        emit_if_ready(&mut accumulated, &mut total_yielded, &mut on_batch, false)?;
                    }
                }
            } else {
                current_lines.push(trimmed.to_string());
            }
        }
        if !current_lines.is_empty() && total_yielded < target_count {
            let p_clean = current_lines.join("\n").trim().to_string();
            if p_clean.chars().count() >= 20 {
                accumulated.push(p_clean);
            }
        }
        emit_if_ready(&mut accumulated, &mut total_yielded, &mut on_batch, true)?;
    } else {
        println!("  Corpus Source: Web Streaming ({CC100_JA_URL})");
        let http_reader = open_http_reader(CC100_JA_URL, "Mozilla/5.0 (CC100Batch/1.0)")?;
        let xz_reader = XzReader::new(BufReader::with_capacity(1024 * 1024, http_reader), true);
        let mut reader = BufReader::with_capacity(1024 * 1024, xz_reader);
        let mut current_lines: Vec<String> = Vec::new();
        let mut cached_paragraphs: Vec<String> = Vec::new();
        let mut line_buf: Vec<u8> = Vec::new();

        while total_yielded < target_count {
            line_buf.clear();
            let n = reader.read_until(b'\n', &mut line_buf)?;
            if n == 0 {
                break;
            }
            let line = String::from_utf8_lossy(&line_buf);
            let trimmed = line.trim();
            if trimmed.is_empty() {
                if !current_lines.is_empty() {
                    let p_clean = current_lines.join("\n").trim().to_string();
                    current_lines.clear();
                    if p_clean.chars().count() >= 20 {
                        accumulated.push(p_clean);
                        let remaining = target_count - total_yielded;
                        if accumulated.len() >= batch_size.min(remaining) {
                            let take_n = remaining.min(accumulated.len());
                            let batch: Vec<String> = accumulated.drain(..take_n).collect();
                            cached_paragraphs.extend(batch.iter().cloned());
                            total_yielded += batch.len();
                            on_batch(batch)?;
                        }
                    }
                }
            } else {
                current_lines.push(trimmed.to_string());
            }
        }
        if !current_lines.is_empty() && total_yielded < target_count {
            let p_clean = current_lines.join("\n").trim().to_string();
            if p_clean.chars().count() >= 20 {
                accumulated.push(p_clean);
            }
        }
        if !accumulated.is_empty() && total_yielded < target_count {
            let take_n = (target_count - total_yielded).min(accumulated.len());
            let batch: Vec<String> = accumulated.drain(..take_n).collect();
            cached_paragraphs.extend(batch.iter().cloned());
            on_batch(batch)?;
        }
        if !cached_paragraphs.is_empty() {
            if let Some(parent) = cache_file.parent() {
                fs::create_dir_all(parent)?;
            }
            fs::write(cache_file, cached_paragraphs.join("\n\n"))?;
        }
    }

    Ok(())
}

pub fn run_build_dictionary(args: &BuildDictionaryArgs) -> Result<Option<ImeDbStats>, DynError> {
    fs::create_dir_all(&args.outdir)?;
    fs::create_dir_all(&args.cache_dir)?;
    if let Some(parent) = args.db_file.parent() {
        fs::create_dir_all(parent)?;
    }

    let left_id_path = ensure_left_id_def(&args.download_dir)?;
    let pos_table = load_left_id_pos_table(&left_id_path)?;

    if args.show_pos_list {
        println!(
            "[+] left-id.def ({}) count: {} IDs",
            left_id_path.display(),
            format_commas(pos_table.left_id_map.len() as i64)
        );
        println!("[+] Aggregated POS ID count: {} (BOS/EOS=0)", pos_table.pos_to_new_id.len());
        for pid in 0..pos_table.id_to_pos.len() {
            println!("  {:3}\t{}", pid, pos_table.id_to_pos[&(pid as i32)]);
        }
        return Ok(None);
    }

    let split_mode = parse_split_mode(&args.mode)?;
    let dict_type = args.dict.to_ascii_lowercase();
    if !matches!(dict_type.as_str(), "small" | "core" | "full") {
        return Err(format!("Invalid dictionary type: {}", args.dict).into());
    }
    let resolved_dict_path =
        resolve_sudachi_dict_path(&dict_type, args.dict_path.as_deref(), &args.download_dir)?;
    let ime_db_path = args.outdir.join("system_dict.db");

    let abs_left_id = fs::canonicalize(&left_id_path).unwrap_or_else(|_| left_id_path.clone());
    let abs_dict = fs::canonicalize(&resolved_dict_path).unwrap_or_else(|_| resolved_dict_path.clone());

    println!("{}", "=".repeat(70));
    println!("[+] Ponzu IME Dictionary Builder (Rust / build_dictionary)");
    println!(" - Target Paragraphs : {}", format_commas(args.count as i64));
    println!(
        " - Sudachi Mode     : {} ({}: {})",
        args.mode.to_ascii_uppercase(),
        dict_type,
        abs_dict.display()
    );
    println!(" - Parallel Workers  : {} threads", args.workers.max(1));
    println!(
        " - POS Definition    : {} ({} IDs -> {} aggregated POS)",
        abs_left_id.display(),
        format_commas(pos_table.left_id_map.len() as i64),
        pos_table.valid_pos_tags.len()
    );
    println!(" - Temp Database     : {}", args.db_file.display());
    println!(" - Cache Dir         : {}", args.cache_dir.display());
    println!(" - Output Dir        : {}", args.outdir.display());
    println!("{}", "=".repeat(70));

    let sudachi_dict = open_sudachi_dictionary(&resolved_dict_path)?;
    let mut conn = setup_database(&args.db_file, !args.export_only)?;

    if !args.export_only {
        let cache_file = args
            .cache_dir
            .join(format!("cc100_paragraphs_{}.txt", args.count));
        let local_xz = [
            args.download_dir.join("ja.txt.xz"),
            PathBuf::from("downloads/ja.txt.xz"),
        ]
        .into_iter()
        .find(|p| p.is_file());

        let batch_size = 2000usize;
        println!(
            "\n[Corpus Scan] Aggregating all statistics in 1 parallel pass..."
        );

        let pool = rayon::ThreadPoolBuilder::new()
            .num_threads(args.workers.max(1))
            .build()?;
        let mut mem_counts = BatchCounts::default();
        let mut total_processed = 0usize;
        let t0 = Instant::now();

        for_each_corpus_batch(
            args.count,
            batch_size,
            &cache_file,
            local_xz.as_deref(),
            |batch| {
                let batch_len = batch.len();
                let sub_batches: Vec<&[String]> = batch.chunks(200).collect();
                let partial_counts: Vec<BatchCounts> = pool.install(|| {
                    sub_batches
                        .into_par_iter()
                        .map_init(
                            || {
                                let mut tok = StatefulTokenizer::new(&sudachi_dict, split_mode);
                                tok.set_subset(
                                    InfoSubset::HEADWORD
                                        | InfoSubset::READING_FORM
                                        | InfoSubset::POS_ID,
                                );
                                let mlist = MorphemeList::empty(&sudachi_dict);
                                (tok, mlist)
                            },
                            |(tok, mlist), slice| {
                                process_paragraph_slice(slice, tok, mlist, &pos_table.pos_to_new_id)
                            },
                        )
                        .collect()
                });

                for pc in partial_counts {
                    mem_counts.merge_from(pc);
                }

                total_processed += batch_len;
                if mem_counts.word_trans.len() >= 400_000 || mem_counts.words.len() >= 200_000 {
                    flush_to_sqlite(&mut conn, &mut mem_counts)?;
                }

                let elapsed = t0.elapsed().as_secs_f64();
                let speed = if elapsed > 0.0 {
                    (total_processed as f64) / elapsed
                } else {
                    0.0
                };
                let pct = if args.count > 0 {
                    (total_processed as f64 / args.count as f64) * 100.0
                } else {
                    100.0
                };
                println!(
                    "  Progress: {} / {} paragraphs ({:.1}%) | Speed: {} para/sec",
                    format_commas(total_processed as i64),
                    format_commas(args.count as i64),
                    pct,
                    format_commas(speed.round() as i64)
                );
                Ok(())
            },
        )?;

        flush_to_sqlite(&mut conn, &mut mem_counts)?;
        println!(
            "\nAnalysis of all {} paragraphs completed in {:.1} sec",
            format_commas(total_processed as i64),
            t0.elapsed().as_secs_f64()
        );
        println!("{}", "=".repeat(70));
    }

    if !args.export_only {
        let wiki_files = find_all_wiki_dump_files(&args.download_dir);
        let wiki_limit = args.wiki_count;
        let wiki_cache_file = args.cache_dir.join(format!("wiki_paragraphs_{}.txt", if wiki_limit == 0 { "all".to_string() } else { wiki_limit.to_string() }));

        let mut wiki_mem_counts = BatchCounts::default();
        let t_wiki = Instant::now();
        let pool = rayon::ThreadPoolBuilder::new().num_threads(args.workers.max(1)).build()?;

        if wiki_cache_file.is_file() && fs::metadata(&wiki_cache_file).map(|m| m.len() > 0).unwrap_or(false) {
            println!("\n[Wikipedia Corpus Scan] Loading pre-extracted paragraphs from cache: {}", wiki_cache_file.display());
            let text = fs::read_to_string(&wiki_cache_file)?;
            let paragraphs: Vec<String> = text.split("\n\n").map(|s| s.trim().to_string()).filter(|s| !s.is_empty()).collect();
            println!("  Loaded {} paragraphs from Wikipedia cache.", format_commas(paragraphs.len() as i64));

            let sub_batches: Vec<&[String]> = paragraphs.chunks(200).collect();
            let partial_counts: Vec<BatchCounts> = pool.install(|| {
                sub_batches
                    .into_par_iter()
                    .map_init(
                        || {
                            let mut tok = StatefulTokenizer::new(&sudachi_dict, split_mode);
                            tok.set_subset(InfoSubset::HEADWORD | InfoSubset::READING_FORM | InfoSubset::POS_ID);
                            let mlist = MorphemeList::empty(&sudachi_dict);
                            (tok, mlist)
                        },
                        |(tok, mlist), slice| {
                            process_paragraph_slice(slice, tok, mlist, &pos_table.pos_to_new_id)
                        },
                    )
                    .collect()
            });

            for pc in partial_counts {
                wiki_mem_counts.merge_from(pc);
            }
            flush_to_sqlite(&mut conn, &mut wiki_mem_counts)?;
            println!("  Wikipedia Cache Analysis completed in {:.1} sec", t_wiki.elapsed().as_secs_f64());
            println!("{}", "=".repeat(70));
        } else if !wiki_files.is_empty() {
            println!("\n[Wikipedia Corpus Scan] Found {} Wikipedia dump file(s).", wiki_files.len());
            for f in &wiki_files {
                println!("  - {}", f.display());
            }

            let mut all_wiki_paragraphs: Vec<String> = Vec::new();

            let _ = stream_wiki_paragraphs(&wiki_files, wiki_limit, 2000, |batch| {
                all_wiki_paragraphs.extend(batch.iter().cloned());
                let sub_batches: Vec<&[String]> = batch.chunks(200).collect();
                let partial_counts: Vec<BatchCounts> = pool.install(|| {
                    sub_batches
                        .into_par_iter()
                        .map_init(
                            || {
                                let mut tok = StatefulTokenizer::new(&sudachi_dict, split_mode);
                                tok.set_subset(InfoSubset::HEADWORD | InfoSubset::READING_FORM | InfoSubset::POS_ID);
                                let mlist = MorphemeList::empty(&sudachi_dict);
                                (tok, mlist)
                            },
                            |(tok, mlist), slice| {
                                process_paragraph_slice(slice, tok, mlist, &pos_table.pos_to_new_id)
                            },
                        )
                        .collect()
                });

                for pc in partial_counts {
                    wiki_mem_counts.merge_from(pc);
                }

                if wiki_mem_counts.word_trans.len() >= 400_000 || wiki_mem_counts.words.len() >= 200_000 {
                    let _ = flush_to_sqlite(&mut conn, &mut wiki_mem_counts);
                }
                Ok(())
            });

            flush_to_sqlite(&mut conn, &mut wiki_mem_counts)?;

            if !all_wiki_paragraphs.is_empty() {
                if let Some(parent) = wiki_cache_file.parent() {
                    let _ = fs::create_dir_all(parent);
                }
                if let Ok(_) = fs::write(&wiki_cache_file, all_wiki_paragraphs.join("\n\n")) {
                    println!("  Saved {} extracted Wikipedia paragraphs to cache: {}", format_commas(all_wiki_paragraphs.len() as i64), wiki_cache_file.display());
                }
            }

            println!("  Wikipedia Corpus Analysis completed in {:.1} sec", t_wiki.elapsed().as_secs_f64());
            println!("{}", "=".repeat(70));
        }
    }

    let (symbol_total, symbol_inserted) =
        seed_symbol_entries(&mut conn, &sudachi_dict, &pos_table.pos_to_new_id)?;
    let filtered_existing = filter_existing_dictionary_entries(&mut conn, &pos_table.id_to_pos)?;
    let filtered_nouns = filter_low_frequency_long_nouns(&conn, &pos_table.pos_to_new_id)?;
    let stats = export_ime_database_from_aggregate_db(
        &conn,
        &pos_table,
        &args.download_dir,
        &ime_db_path,
        &args.assets_dir,
        args.coverage,
        32767,
    )?;

    let abs_out = fs::canonicalize(&ime_db_path).unwrap_or_else(|_| ime_db_path.clone());
    println!("{}", "=".repeat(70));
    println!("[+] IME SQLite DB Generation Completed!");
    println!(
        "    Symbols: {} total ({} newly added)",
        format_commas(symbol_total as i64),
        format_commas(symbol_inserted as i64)
    );
    println!(
        "    Filtered existing entries: {}",
        format_commas(filtered_existing as i64)
    );
    println!(
        "    Filtered low-freq long nouns: {}",
        format_commas(filtered_nouns as i64)
    );
    println!(
        " 4. IME SQLite DB: {} ({} reading-POS / {} surfaces / {} word transitions)",
        abs_out.display(),
        format_commas(stats.reading_pos_count as i64),
        format_commas(stats.surface_count as i64),
        format_commas(stats.word_transition_count as i64)
    );

    // ZIP compression
    let zip_db_path = args.outdir.join("system_dict.db.zip");
    println!(" 5. Compressing ZIP: {} -> {}", ime_db_path.display(), zip_db_path.display());
    compress_file_to_zip(&ime_db_path, &zip_db_path, "system_dict.db")?;
    let checksum = compute_file_sha256(&zip_db_path)?;
    println!("    ZIP Compression Done (SHA-256: {})", checksum);

    // Deploy to app/src/main/assets/dictionary
    if !args.assets_dir.as_os_str().is_empty() {
        fs::create_dir_all(&args.assets_dir)?;
        let target_zip = args.assets_dir.join("system_dict.db.zip");
        let target_checksum = args.assets_dir.join("dict_checksum.txt");

        if zip_db_path != target_zip {
            fs::copy(&zip_db_path, &target_zip)?;
        }
        fs::write(&target_checksum, format!("{checksum}\n"))?;

        let abs_zip = fs::canonicalize(&target_zip).unwrap_or_else(|_| target_zip.clone());
        println!(" 6. Asset Deployment Completed:");
        println!("    - Asset ZIP  : {}", abs_zip.display());
        println!("    - Checksum   : {}", target_checksum.display());
    }
    println!("{}", "=".repeat(70));

    Ok(Some(stats))
}

fn compress_file_to_zip(src_file: &Path, zip_file: &Path, entry_name: &str) -> Result<(), DynError> {
    if let Some(parent) = zip_file.parent() {
        fs::create_dir_all(parent)?;
    }
    let f = File::create(zip_file)?;
    let mut zip = zip::ZipWriter::new(f);
    let options = zip::write::SimpleFileOptions::default()
        .compression_method(zip::CompressionMethod::Deflated);

    zip.start_file(entry_name, options)?;
    let mut src_f = File::open(src_file)?;
    io::copy(&mut src_f, &mut zip)?;
    zip.finish()?;
    Ok(())
}

fn compute_file_sha256(path: &Path) -> Result<String, DynError> {
    use sha2::{Digest, Sha256};
    let mut file = File::open(path)?;
    let mut hasher = Sha256::new();
    let mut buffer = [0u8; 8192];
    loop {
        let count = file.read(&mut buffer)?;
        if count == 0 {
            break;
        }
        hasher.update(&buffer[..count]);
    }
    Ok(format!("{:x}", hasher.finalize()))
}

fn export_pos_definitions(
    num_pos: usize,
    id_to_pos: &HashMap<i32, String>,
    out_dir: &Path,
    assets_dir: &Path,
) -> Result<(), Box<dyn std::error::Error + Send + Sync>> {
    let tsv_content = {
        let mut lines = Vec::with_capacity(num_pos + 1);
        lines.push("品詞ID\t品詞名".to_string());
        for pid in 0..num_pos {
            if let Some(tag) = id_to_pos.get(&(pid as i32)) {
                lines.push(format!("{}\t{}", pid, tag));
            }
        }
        lines.join("\n") + "\n"
    };

    let _ = fs::create_dir_all(out_dir);
    let out_tsv = out_dir.join("pos_id.tsv");
    fs::write(&out_tsv, &tsv_content)?;
    println!("  品詞定義 TSV (デバッグ用) を出力完了: {}", out_tsv.display());

    let assets_tsv = assets_dir.join("pos_id.tsv");
    if assets_tsv.exists() {
        let _ = fs::remove_file(assets_tsv);
    }

    let bin_bytes = {
        let mut bytes = Vec::new();
        bytes.extend_from_slice(&(num_pos as u16).to_be_bytes());
        for pid in 0..num_pos {
            let tag = id_to_pos.get(&(pid as i32)).map(|s| s.as_str()).unwrap_or("");
            let tag_bytes = tag.as_bytes();
            bytes.extend_from_slice(&(tag_bytes.len() as u16).to_be_bytes());
            bytes.extend_from_slice(tag_bytes);
        }
        bytes
    };

    let out_bin = out_dir.join("pos_id.bin");
    let _ = fs::write(&out_bin, &bin_bytes);

    let assets_bin = assets_dir.join("pos_id.bin");
    let _ = fs::create_dir_all(&assets_dir);
    fs::write(&assets_bin, &bin_bytes)?;
    println!("  品詞定義バイナリ pos_id.bin を配備完了: {}", assets_bin.display());

    Ok(())
}

fn export_pos_matrix(
    num_pos: usize,
    id_to_pos: &HashMap<i32, String>,
    matrix: &[i32],
    out_dir: &Path,
    assets_dir: &Path,
) -> Result<(), Box<dyn std::error::Error + Send + Sync>> {
    let bin_bytes = {
        let mut bytes = Vec::with_capacity(4 + num_pos * num_pos * 2);
        bytes.extend_from_slice(&(num_pos as u16).to_be_bytes());
        bytes.extend_from_slice(&(num_pos as u16).to_be_bytes());
        for &cost in matrix {
            let clamped_cost = cost.clamp(0, 32767) as i16;
            bytes.extend_from_slice(&clamped_cost.to_be_bytes());
        }
        bytes
    };

    let out_bin = out_dir.join("pos_matrix.bin");
    let _ = fs::write(&out_bin, &bin_bytes);

    let assets_bin = assets_dir.join("pos_matrix.bin");
    let _ = fs::create_dir_all(&assets_dir);
    fs::write(&assets_bin, &bin_bytes)?;
    println!("  接続マトリクスバイナリ pos_matrix.bin ({}x{}) を配備完了: {}", num_pos, num_pos, assets_bin.display());

    let assets_tsv = assets_dir.join("pos_matrix.tsv");
    if assets_tsv.exists() {
        let _ = fs::remove_file(assets_tsv);
    }

    let tsv_content = {
        let mut lines = Vec::with_capacity(num_pos * num_pos + 1);
        lines.push("前品詞ID\t前品詞名\t次品詞ID\t次品詞名\t接続コスト".to_string());
        for p1 in 0..num_pos {
            let p1_tag = id_to_pos.get(&(p1 as i32)).map(|s| s.as_str()).unwrap_or("");
            for p2 in 0..num_pos {
                let p2_tag = id_to_pos.get(&(p2 as i32)).map(|s| s.as_str()).unwrap_or("");
                let cost = matrix[p1 * num_pos + p2];
                lines.push(format!("{}\t{}\t{}\t{}\t{}", p1, p1_tag, p2, p2_tag, cost));
            }
        }
        lines.join("\n") + "\n"
    };

    let _ = fs::create_dir_all(out_dir);
    let out_tsv = out_dir.join("pos_matrix.tsv");
    fs::write(&out_tsv, &tsv_content)?;
    println!("  接続マトリクス TSV (デバッグ用) を出力完了: {}", out_tsv.display());

    Ok(())
}

fn find_and_aggregate_sudachi_matrix(
    download_dir: &Path,
    pos_table: &LeftIdPosTable,
    num_pos: usize,
) -> Option<Vec<i32>> {
    let mut files_to_check = Vec::new();

    let user_downloads = if let Ok(profile) = std::env::var("USERPROFILE") {
        Some(PathBuf::from(profile).join("Downloads"))
    } else {
        None
    };

    let search_dirs = [
        Some(download_dir.to_path_buf()),
        Some(download_dir.join("jawiki")),
        Some(PathBuf::from("download")),
        Some(PathBuf::from("downloads")),
        Some(PathBuf::from("download/jawiki")),
        Some(PathBuf::from("downloads/jawiki")),
        user_downloads,
    ];

    for dir in search_dirs.into_iter().flatten() {
        if !dir.is_dir() {
            continue;
        }
        if let Ok(entries) = fs::read_dir(&dir) {
            for entry in entries.flatten() {
                let path = entry.path();
                if path.is_file() {
                    let name = path.file_name().and_then(|s| s.to_str()).unwrap_or("").to_lowercase();
                    if name.contains("matrix") && (name.ends_with(".zip") || name.ends_with(".def") || name.ends_with(".txt")) {
                        if !files_to_check.contains(&path) {
                            files_to_check.push(path);
                        }
                    }
                }
            }
        }
    }

    for file_path in files_to_check {
        println!("  [Sudachi Matrix] Attempting to load matrix from: {}", file_path.display());
        let mut matrix = vec![32767i32; num_pos * num_pos];
        let mut loaded_count = 0usize;

        let content_result: Result<String, DynError> = (|| {
            let name = file_path.file_name().and_then(|s| s.to_str()).unwrap_or("").to_lowercase();
            if name.ends_with(".zip") {
                let f = File::open(&file_path)?;
                let mut zip = zip::ZipArchive::new(f)?;
                for i in 0..zip.len() {
                    let mut file = zip.by_index(i)?;
                    let fname = file.enclosed_name().and_then(|p| p.to_str().map(|s| s.to_lowercase())).unwrap_or_default();
                    if fname.contains("matrix.def") || fname.contains("matrix") {
                        let mut s = String::new();
                        file.read_to_string(&mut s)?;
                        return Ok(s);
                    }
                }
                Err("No matrix.def inside zip".into())
            } else {
                let s = fs::read_to_string(&file_path)?;
                Ok(s)
            }
        })();

        if let Ok(text) = content_result {
            for line in text.lines() {
                let parts: Vec<&str> = line.split_whitespace().collect();
                if parts.len() >= 3 {
                    if let (Ok(left_id), Ok(right_id), Ok(cost)) = (parts[0].parse::<i32>(), parts[1].parse::<i32>(), parts[2].parse::<i32>()) {
                        let p1 = pos_table.left_id_map.get(&left_id).cloned().flatten();
                        let p2 = pos_table.left_id_map.get(&right_id).cloned().flatten();
                        if let (Some(tag1), Some(tag2)) = (p1, p2) {
                            if let (Some(&new_p1), Some(&new_p2)) = (pos_table.pos_to_new_id.get(&tag1), pos_table.pos_to_new_id.get(&tag2)) {
                                let idx = (new_p1 as usize) * num_pos + (new_p2 as usize);
                                matrix[idx] = matrix[idx].min(cost.max(0));
                                loaded_count += 1;
                            }
                        }
                    }
                }
            }

            if loaded_count > 100_000 {
                println!("  [Sudachi Matrix] Successfully aggregated {} original connection rules into {}x{} matrix!", format_commas(loaded_count as i64), num_pos, num_pos);
                return Some(matrix);
            }
        }
    }
    None
}

fn find_all_wiki_dump_files(download_dir: &Path) -> Vec<PathBuf> {
    let mut files = Vec::new();
    let user_downloads = if let Ok(profile) = std::env::var("USERPROFILE") {
        Some(PathBuf::from(profile).join("Downloads"))
    } else {
        None
    };

    let search_dirs = [
        Some(download_dir.to_path_buf()),
        Some(download_dir.join("jawiki")),
        Some(PathBuf::from("download")),
        Some(PathBuf::from("downloads")),
        Some(PathBuf::from("download/jawiki")),
        Some(PathBuf::from("downloads/jawiki")),
        user_downloads,
    ];

    for dir in search_dirs.into_iter().flatten() {
        if !dir.is_dir() {
            continue;
        }
        if let Ok(entries) = fs::read_dir(&dir) {
            for entry in entries.flatten() {
                let path = entry.path();
                if path.is_file() {
                    let name = path.file_name().and_then(|s| s.to_str()).unwrap_or("").to_lowercase();
                    if (name.contains("jawiki") || name.contains("cirrus") || name.contains("content"))
                        && (name.ends_with(".bz2") || name.ends_with(".gz") || name.ends_with(".json") || name.ends_with(".xml"))
                    {
                        if !name.contains("unidic") && !name.contains("left-id") && !files.contains(&path) {
                            files.push(path);
                        }
                    }
                }
            }
        }
    }
    files.sort();
    files
}

fn stream_wiki_paragraphs<F>(
    files: &[PathBuf],
    max_articles: usize,
    batch_size: usize,
    mut on_batch: F,
) -> Result<usize, DynError>
where
    F: FnMut(Vec<String>) -> Result<(), DynError>,
{
    let target_limit = if max_articles == 0 { usize::MAX } else { max_articles };
    let mut article_count = 0usize;
    let mut paragraph_count = 0usize;
    let mut accumulated = Vec::with_capacity(batch_size);

    for (file_idx, file_path) in files.iter().enumerate() {
        if article_count >= target_limit {
            break;
        }
        println!("  [Wikipedia Scan] ({}/{}) Reading dump: {}", file_idx + 1, files.len(), file_path.display());
        let file = File::open(file_path)?;
        let buf_reader = BufReader::with_capacity(2 * 1024 * 1024, file);

        let name = file_path.file_name().and_then(|s| s.to_str()).unwrap_or("").to_lowercase();
        let reader: Box<dyn Read> = if name.ends_with(".bz2") {
            Box::new(bzip2::read::BzDecoder::new(buf_reader))
        } else if name.ends_with(".gz") {
            Box::new(flate2::read::GzDecoder::new(buf_reader))
        } else {
            Box::new(buf_reader)
        };

        let mut line_reader = BufReader::with_capacity(2 * 1024 * 1024, reader);
        let mut line_buf = Vec::with_capacity(64 * 1024);

        while article_count < target_limit {
            line_buf.clear();
            let n = line_reader.read_until(b'\n', &mut line_buf)?;
            if n == 0 {
                break;
            }
            let line_str = String::from_utf8_lossy(&line_buf);

            if line_str.contains("\"text\"") || line_str.contains("\"auxiliary_text\"") {
                if let Ok(v) = serde_json::from_str::<serde_json::Value>(&line_str) {
                    let mut found_article = false;
                    if let Some(text) = v.get("text").and_then(|t| t.as_str()) {
                        if text.chars().count() >= 20 {
                            found_article = true;
                            for para in text.split('\n') {
                                let mut clean_para = para.trim();
                                // 脚注・出典セクション ( ^ “...” や  ^ “...” ) 以降のメタデータ文節をカット
                                if let Some(pos) = clean_para.find(" ^ ") {
                                    clean_para = &clean_para[..pos];
                                }
                                if let Some(pos) = clean_para.find(" ^\"") {
                                    clean_para = &clean_para[..pos];
                                }
                                let clean = clean_para.trim();
                                if clean.chars().count() >= 15 {
                                    accumulated.push(clean.to_string());
                                    paragraph_count += 1;
                                    if accumulated.len() >= batch_size {
                                        let batch = accumulated.drain(..).collect();
                                        on_batch(batch)?;
                                    }
                                }
                            }
                        }
                    } else if let Some(aux) = v.get("auxiliary_text").and_then(|t| t.as_array()) {
                        for para in aux {
                            if let Some(clean) = para.as_str().map(|s| s.trim()).filter(|s| s.chars().count() >= 15) {
                                accumulated.push(clean.to_string());
                                paragraph_count += 1;
                                found_article = true;
                                if accumulated.len() >= batch_size {
                                    let batch = accumulated.drain(..).collect();
                                    on_batch(batch)?;
                                }
                            }
                        }
                    }
                    if found_article {
                        article_count += 1;
                        if article_count % 5000 == 0 {
                            println!("    Wikipedia progress: {} articles ({} paragraphs extracted)", format_commas(article_count as i64), format_commas(paragraph_count as i64));
                        }
                    }
                }
            } else if name.contains(".xml") || line_str.contains("<text") {
                let clean = line_str.trim();
                if clean.chars().count() >= 20 && !clean.starts_with('<') && !clean.starts_with('|') && !clean.starts_with('{') {
                    accumulated.push(clean.to_string());
                    paragraph_count += 1;
                    article_count += 1;
                    if accumulated.len() >= batch_size {
                        let batch = accumulated.drain(..).collect();
                        on_batch(batch)?;
                    }
                }
            }
        }
    }

    if !accumulated.is_empty() {
        on_batch(accumulated)?;
    }

    println!("  [Wikipedia Scan] Complete! Total {} articles ({} paragraphs) processed.", format_commas(article_count as i64), format_commas(paragraph_count as i64));
    Ok(article_count)
}
