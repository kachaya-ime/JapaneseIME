use std::collections::{HashMap, HashSet};
use std::io::{self, BufRead, Write};
use std::path::{Path, PathBuf};

use rusqlite::Connection;

use crate::pos_rules::{format_commas, hira_to_kata};

type DynError = Box<dyn std::error::Error + Send + Sync>;

#[derive(Debug, Clone)]
pub struct ConvertedSegment {
    pub reading: String,
    pub pos_id: i32,
    pub pos: String,
    pub cost: i32,
    pub surface: String,
    pub candidates: Vec<String>,
}

#[derive(Debug, Clone)]
pub struct ConversionCandidate {
    pub phrase: String,
    pub segments: Vec<ConvertedSegment>,
    pub cost: i32,
}

#[derive(Debug, Clone)]
pub struct WordPrediction {
    pub next_surface: String,
    pub occurrence_percent: f64,
    pub next_reading: String,
}

#[derive(Debug, Clone)]
struct LatticeNode {
    reading: String,
    pos_id: i32,
    cost: i32,
    len: usize,
}

pub struct KanaKanjiEngine {
    pub db_path: PathBuf,
    pub pos_to_id: HashMap<String, i32>,
    pub id_to_pos: HashMap<i32, String>,
    viterbi_dict: HashMap<String, Vec<(i32, i32)>>,
    surface_dict: HashMap<(String, i32), Vec<String>>,
    word_transitions: HashMap<String, Vec<WordPrediction>>,
    pub num_pos: usize,
    pos_matrix: Vec<i32>,
    pub default_transition_cost: i32,
    pub bos_id: i32,
    pub eos_id: i32,
}

impl KanaKanjiEngine {
    pub fn load(db_path: impl AsRef<Path>) -> Result<Self, DynError> {
        let db_path = db_path.as_ref().to_path_buf();
        println!("=== Loading Kana-Kanji Engine Dictionary ===");
        if !db_path.is_file() {
            return Err(
                format!("IME SQLite DB not found: {}", db_path.display()).into(),
            );
        }

        let conn = Connection::open(&db_path)?;

        let mut metadata: HashMap<String, String> = HashMap::new();
        {
            let mut stmt = conn.prepare("SELECT key, value FROM metadata;")?;
            let rows =
                stmt.query_map([], |row| Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?)))?;
            for r in rows {
                let (k, v) = r?;
                metadata.insert(k, v);
            }
        }
        if metadata.get("schema_version").map(String::as_str) != Some("1") {
            return Err(format!(
                "未対応のIME辞書DBスキーマです: {:?}",
                metadata.get("schema_version")
            )
            .into());
        }

        let num_pos: usize = metadata
            .get("pos_count")
            .ok_or("pos_count メタデータがありません")?
            .parse()?;
        let bos_id: i32 = metadata
            .get("bos_eos_pos_id")
            .ok_or("bos_eos_pos_id メタデータがありません")?
            .parse()?;
        let eos_id = bos_id;
        let default_transition_cost: i32 = metadata
            .get("default_transition_cost")
            .and_then(|s| s.parse().ok())
            .unwrap_or(32767);

        let mut pos_to_id: HashMap<String, i32> = HashMap::with_capacity(num_pos);
        let mut id_to_pos: HashMap<i32, String> = HashMap::with_capacity(num_pos);
        {
            let mut stmt = conn.prepare("SELECT pos_id, pos_tag FROM pos_tags ORDER BY pos_id;")?;
            let rows =
                stmt.query_map([], |row| Ok((row.get::<_, i32>(0)?, row.get::<_, String>(1)?)))?;
            for r in rows {
                let (pid, tag) = r?;
                pos_to_id.insert(tag.clone(), pid);
                id_to_pos.insert(pid, tag);
            }
        }
        if id_to_pos.len() != num_pos {
            return Err(format!(
                "品詞数 ({}) がDBメタデータの値 ({}) と一致しません",
                id_to_pos.len(),
                num_pos
            )
            .into());
        }

        let mut viterbi_dict: HashMap<String, Vec<(i32, i32)>> = HashMap::new();
        {
            let mut stmt = conn.prepare(
                "SELECT reading, pos_id, word_cost FROM reading_pos ORDER BY reading, pos_id;",
            )?;
            let rows = stmt.query_map([], |row| {
                Ok((
                    row.get::<_, String>(0)?,
                    row.get::<_, i32>(1)?,
                    row.get::<_, i32>(2)?,
                ))
            })?;
            for r in rows {
                let (reading, pos_id, word_cost) = r?;
                viterbi_dict.entry(reading).or_default().push((pos_id, word_cost));
            }
        }

        let mut surface_dict: HashMap<(String, i32), Vec<String>> = HashMap::new();
        let mut surface_count = 0usize;
        {
            let mut stmt = conn.prepare(
                "SELECT reading, pos_id, surface FROM surface_candidates
                 ORDER BY reading, pos_id, timestamp DESC, surface ASC;",
            )?;
            let rows = stmt.query_map([], |row| {
                Ok((
                    row.get::<_, String>(0)?,
                    row.get::<_, i32>(1)?,
                    row.get::<_, String>(2)?,
                ))
            })?;
            for r in rows {
                let (reading, pos_id, surface) = r?;
                surface_dict
                    .entry((reading, pos_id))
                    .or_default()
                    .push(surface);
                surface_count += 1;
            }
        }

        let mut pos_matrix = vec![default_transition_cost; num_pos * num_pos];
        let mut transition_count = 0usize;
        {
            let mut stmt = conn.prepare(
                "SELECT previous_pos_id, next_pos_id, cost
                 FROM pos_transition_costs
                 ORDER BY previous_pos_id, next_pos_id;",
            )?;
            let rows = stmt.query_map([], |row| {
                Ok((
                    row.get::<_, i32>(0)?,
                    row.get::<_, i32>(1)?,
                    row.get::<_, i32>(2)?,
                ))
            })?;
            for r in rows {
                let (prev_id, next_id, cost) = r?;
                pos_matrix[(prev_id as usize) * num_pos + (next_id as usize)] = cost;
                transition_count += 1;
            }
        }
        if transition_count != num_pos * num_pos {
            return Err(format!(
                "品詞接続コスト数 ({}) が期待値 {} と一致しません",
                transition_count,
                num_pos * num_pos
            )
            .into());
        }

        let mut word_transitions: HashMap<String, Vec<WordPrediction>> = HashMap::new();
        let mut word_transition_count = 0usize;
        {
            let mut stmt = conn.prepare(
                "SELECT previous_surface, next_surface, occurrence_percent, next_reading
                 FROM word_transitions
                 ORDER BY occurrence_percent DESC, previous_surface, next_surface;",
            )?;
            let rows = stmt.query_map([], |row| {
                Ok((
                    row.get::<_, String>(0)?,
                    row.get::<_, String>(1)?,
                    row.get::<_, f64>(2)?,
                    row.get::<_, String>(3)?,
                ))
            })?;
            for r in rows {
                let (prev_surface, next_surface, occurrence_percent, next_reading) = r?;
                word_transitions
                    .entry(prev_surface)
                    .or_default()
                    .push(WordPrediction {
                        next_surface,
                        occurrence_percent,
                        next_reading,
                    });
                word_transition_count += 1;
            }
        }

        println!(
            " - Word Dict: {} readings / Viterbi States: {} / {} surfaces",
            format_commas(viterbi_dict.len() as i64),
            format_commas(surface_dict.len() as i64),
            format_commas(surface_count as i64)
        );
        println!(
            " - POS Transition 1D Matrix: dimension={}, elements={}",
            num_pos,
            format_commas(transition_count as i64)
        );
        println!(
            " - Word Transitions (Next Word Prediction): {} patterns",
            format_commas(word_transition_count as i64)
        );
        println!("=== Dictionary Loaded ===\n");

        Ok(Self {
            db_path,
            pos_to_id,
            id_to_pos,
            viterbi_dict,
            surface_dict,
            word_transitions,
            num_pos,
            pos_matrix,
            default_transition_cost,
            bos_id,
            eos_id,
        })
    }

    /// 指定された (読み, 品詞ID) に一致する表記候補リストをタイムスタンプ順で返す
    pub fn get_surfaces(&self, reading: &str, pos_id: i32) -> Vec<String> {
        if let Some(list) = self.surface_dict.get(&(reading.to_string(), pos_id)) {
            return list.clone();
        }
        let kata = hira_to_kata(reading);
        if kata != reading {
            vec![reading.to_string(), kata]
        } else {
            vec![reading.to_string()]
        }
    }

    /// ひらがな文字列を受け取り、品詞ベース Viterbi N-best 探索＋表記展開結果を返す
    pub fn convert(&self, query_hira: &str, n_best: usize) -> Vec<ConversionCandidate> {
        let query = query_hira.trim();
        if query.is_empty() {
            return Vec::new();
        }

        let mut char_to_byte: Vec<usize> = query.char_indices().map(|(i, _)| i).collect();
        char_to_byte.push(query.len());
        let n = char_to_byte.len() - 1;

        let noun_pos_id = self.pos_to_id.get("名詞-普通名詞").copied().unwrap_or(0);
        let mut lattice: Vec<Vec<LatticeNode>> = vec![Vec::new(); n + 1];

        for start in 0..n {
            let mut has_single_char_noun = false;
            let max_end = (start + 16).min(n + 1);
            for end in (start + 1)..max_end {
                let sub = &query[char_to_byte[start]..char_to_byte[end]];
                if let Some(entries) = self.viterbi_dict.get(sub) {
                    for &(pid, grp_cost) in entries {
                        if end - start == 1 && pid == noun_pos_id {
                            has_single_char_noun = true;
                        }
                        lattice[start].push(LatticeNode {
                            reading: sub.to_string(),
                            pos_id: pid,
                            cost: grp_cost,
                            len: end - start,
                        });
                    }
                }
            }

            if !has_single_char_noun {
                let sub1 = &query[char_to_byte[start]..char_to_byte[start + 1]];
                lattice[start].push(LatticeNode {
                    reading: sub1.to_string(),
                    pos_id: noun_pos_id,
                    cost: 12_000,
                    len: 1,
                });
            }
        }

        let bos_node = LatticeNode {
            reading: String::new(),
            pos_id: self.bos_id,
            cost: 0,
            len: 0,
        };
        let mut dp: Vec<Vec<(i32, Vec<LatticeNode>)>> = vec![Vec::new(); n + 1];
        dp[0].push((0, vec![bos_node]));

        for i in 0..n {
            if dp[i].is_empty() {
                continue;
            }
            dp[i].sort_by_key(|(cost, _)| *cost);
            let current_paths: Vec<(i32, Vec<LatticeNode>)> =
                dp[i].iter().take(10).cloned().collect();

            for node in &lattice[i] {
                let next_idx = i + node.len;
                let length_bonus = -((node.len as i32) * 800);
                for (prev_cost, prev_path) in &current_paths {
                    let prev_pid = prev_path.last().unwrap().pos_id as usize;
                    let next_pid = node.pos_id as usize;
                    let trans_cost = self.pos_matrix[prev_pid * self.num_pos + next_pid];
                    let total_cost = prev_cost
                        .saturating_add(node.cost)
                        .saturating_add(trans_cost)
                        .saturating_add(length_bonus);
                    let mut new_path = Vec::with_capacity(prev_path.len() + 1);
                    new_path.extend(prev_path.iter().cloned());
                    new_path.push(node.clone());
                    dp[next_idx].push((total_cost, new_path));
                }
            }
        }

        if dp[n].is_empty() {
            return Vec::new();
        }

        let mut final_paths: Vec<(i32, Vec<LatticeNode>)> = dp[n]
            .drain(..)
            .map(|(cost, path)| {
                let last_pid = path.last().unwrap().pos_id as usize;
                let eos_cost = self.pos_matrix[last_pid * self.num_pos + (self.eos_id as usize)];
                (cost.saturating_add(eos_cost), path)
            })
            .collect();
        final_paths.sort_by_key(|(cost, _)| *cost);

        let mut candidates = Vec::with_capacity(n_best);
        let mut seen_structures: HashSet<Vec<(String, i32)>> = HashSet::new();

        for (cost, path) in final_paths {
            let raw_segments = &path[1..];
            let structure_key: Vec<(String, i32)> = raw_segments
                .iter()
                .map(|seg| (seg.reading.clone(), seg.pos_id))
                .collect();
            if !seen_structures.insert(structure_key) {
                continue;
            }

            let mut segments = Vec::with_capacity(raw_segments.len());
            let mut phrase = String::new();
            for seg in raw_segments {
                let surf_candidates = self.get_surfaces(&seg.reading, seg.pos_id);
                let top_surface = surf_candidates[0].clone();
                phrase.push_str(&top_surface);
                segments.push(ConvertedSegment {
                    reading: seg.reading.clone(),
                    pos_id: seg.pos_id,
                    pos: self
                        .id_to_pos
                        .get(&seg.pos_id)
                        .cloned()
                        .unwrap_or_else(|| seg.pos_id.to_string()),
                    cost: seg.cost,
                    surface: top_surface,
                    candidates: surf_candidates,
                });
            }

            candidates.push(ConversionCandidate {
                phrase,
                segments,
                cost,
            });
            if candidates.len() >= n_best {
                break;
            }
        }

        candidates
    }

    /// 確定した単語に続く予測候補を出現頻度順に返す
    pub fn predict_next(&self, word: &str, top_k: usize) -> Vec<WordPrediction> {
        self.word_transitions
            .get(word)
            .map(|v| v.iter().take(top_k).cloned().collect())
            .unwrap_or_default()
    }
}

pub fn run_interactive_demo(db_path: impl AsRef<Path>) -> Result<(), DynError> {
    let engine = KanaKanjiEngine::load(db_path)?;

    println!("==================================================================");
    println!("[+] Kana-Kanji & Next Word Prediction Engine Demo (Rust)");
    println!(" - Enter Hiragana to convert using Viterbi algorithm.");
    println!(" - Select candidate number to commit and show next-word predictions.");
    println!(" - Enter 'q' or Ctrl+C to quit.");
    println!("==================================================================\n");

    let sample_queries = [
        "よろしくおねがいします",
        "いつもおせわになっております",
        "きょうはいいてnきですね",
        "じんこうちのうのはってん",
        "ないようをかくにんしてください",
    ];
    println!("[Sample Inputs]");
    for sq in sample_queries {
        println!("  - {sq}");
    }
    println!();

    let stdin = io::stdin();
    let mut lines = stdin.lock().lines();
    let mut stdout = io::stdout();

    loop {
        print!("Enter Hiragana > ");
        stdout.flush()?;
        let Some(sel_res) = lines.next() else {
            println!("\nExiting.");
            break;
        };
        let query = sel_res?.trim().to_string();
        if query.is_empty() {
            continue;
        }
        if matches!(query.to_ascii_lowercase().as_str(), "q" | "quit" | "exit") {
            println!("Exiting.");
            break;
        }

        let results = engine.convert(&query, 5);
        if results.is_empty() {
            println!("  (No conversion candidates found)\n");
            continue;
        }

        println!("\n--- Conversion Candidates (POS Viterbi N-best + Candidate Attachment) ---");
        for (idx, cand) in results.iter().enumerate() {
            let details: Vec<String> = cand
                .segments
                .iter()
                .map(|seg| {
                    if seg.candidates.len() > 1 {
                        let shown: Vec<&str> =
                            seg.candidates.iter().take(5).map(String::as_str).collect();
                        let suffix = if seg.candidates.len() > 5 { "/..." } else { "" };
                        format!("{}({}{})[{}]", seg.reading, shown.join("/"), suffix, seg.pos)
                    } else {
                        format!("{}[{}]", seg.surface, seg.pos)
                    }
                })
                .collect();
            println!(
                "  [{}] {}  (Score: {}, Segments: {})",
                idx + 1,
                cand.phrase,
                cand.cost,
                details.join(" + ")
            );
        }

        let mut chosen_word = String::new();
        loop {
            print!("\nSelect candidate [1-5] (Enter for #1, c to cancel) > ");
            stdout.flush()?;
            let Some(sel_res) = lines.next() else {
                break;
            };
            let sel = sel_res?.trim().to_string();
            if sel.is_empty() || sel == "1" {
                let chosen = &results[0];
                chosen_word = chosen.segments.last().unwrap().surface.clone();
                println!(" -> Committed: \"{}\"", chosen.phrase);
                break;
            } else if matches!(sel.as_str(), "2" | "3" | "4" | "5") {
                let idx_num = sel.parse::<usize>().unwrap() - 1;
                if idx_num < results.len() {
                    let chosen = &results[idx_num];
                    chosen_word = chosen.segments.last().unwrap().surface.clone();
                    println!(" -> Committed: \"{}\"", chosen.phrase);
                    break;
                }
            } else if sel.eq_ignore_ascii_case("c") {
                chosen_word.clear();
                break;
            } else {
                chosen_word = sel;
                println!(" -> Selected context: \"{chosen_word}\"");
                break;
            }
        }

        if !chosen_word.is_empty() {
            let predictions = engine.predict_next(&chosen_word, 8);
            println!("\n> Next Word Predictions for \"{chosen_word}\" (Bigram)");
            if !predictions.is_empty() {
                for (rank, pred) in predictions.iter().enumerate() {
                    let reading_disp = if !pred.next_reading.is_empty() {
                        format!(" ({})", pred.next_reading)
                    } else {
                        String::new()
                    };
                    println!(
                        "    ({}) {}{} - {:.6}%",
                        rank + 1,
                        pred.next_surface,
                        reading_disp,
                        pred.occurrence_percent
                    );
                }
            } else {
                println!("    (No next-word predictions found)");
            }
        }
        println!("\n{}\n", "-".repeat(60));
    }

    Ok(())
}
