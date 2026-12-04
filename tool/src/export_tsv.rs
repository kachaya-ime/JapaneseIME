use std::collections::{HashMap, HashSet};
use std::fs::{self, File};
use std::io::{BufWriter, Write};
use std::path::Path;

use rusqlite::{Connection, params};

type DynError = Box<dyn std::error::Error + Send + Sync>;

const WORD_HEADER: &[&str] = &["読み", "表記", "品詞タグ", "単語生起コスト", "タイムスタンプ"];
const POS_TRANSITION_HEADER: &[&str] = &["前品詞(活用形)", "次品詞(活用形)", "接続コスト"];
const WORD_TRANSITION_HEADER: &[&str] = &[
    "前単語読み",
    "前単語表記",
    "前単語品詞",
    "次単語読み",
    "次単語表記",
    "次単語品詞",
    "出現パーセント",
];
const EXCLUDED_HEADER: &[&str] = &["読み", "表記", "品詞タグ", "除外理由", "出現回数"];

#[derive(Debug, Clone)]
pub struct ExportTsvStats {
    pub pos_count: usize,
    pub word_count: usize,
    pub excluded_count: usize,
    pub pos_transition_count: usize,
    pub word_transition_count: usize,
    pub pos_specific_word_files: usize,
}

fn write_tsv_field<W: Write>(w: &mut W, field: &str) -> std::io::Result<()> {
    let needs_quoting = field
        .bytes()
        .any(|b| matches!(b, b'\t' | b'"' | b'\r' | b'\n'));
    if !needs_quoting {
        w.write_all(field.as_bytes())
    } else {
        w.write_all(b"\"")?;
        for ch in field.chars() {
            if ch == '"' {
                w.write_all(b"\"\"")?;
            } else {
                let mut buf = [0u8; 4];
                w.write_all(ch.encode_utf8(&mut buf).as_bytes())?;
            }
        }
        w.write_all(b"\"")
    }
}

fn write_tsv_row<W: Write, S: AsRef<str>>(w: &mut W, fields: &[S]) -> std::io::Result<()> {
    for (i, f) in fields.iter().enumerate() {
        if i > 0 {
            w.write_all(b"\t")?;
        }
        write_tsv_field(w, f.as_ref())?;
    }
    w.write_all(b"\n")
}

fn sanitize_filename(tag: &str) -> String {
    tag.chars()
        .map(|c| match c {
            '<' | '>' | ':' | '"' | '/' | '\\' | '|' | '?' | '*' => '_',
            other => other,
        })
        .collect()
}

pub fn export_tsvs(db_path: &Path, out_dir: &Path) -> Result<ExportTsvStats, DynError> {
    if !db_path.is_file() {
        return Err(
            format!("IME用SQLiteデータベースが見つかりません: {}", db_path.display()).into(),
        );
    }

    let conn = Connection::open(db_path)?;

    let mut metadata: HashMap<String, String> = HashMap::new();
    {
        let mut stmt = conn.prepare("SELECT key, value FROM metadata;")?;
        let rows = stmt.query_map([], |row| Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?)))?;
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

    let mut tables: HashSet<String> = HashSet::new();
    {
        let mut stmt = conn.prepare("SELECT name FROM sqlite_master WHERE type = 'table';")?;
        let rows = stmt.query_map([], |row| row.get::<_, String>(0))?;
        for r in rows {
            tables.insert(r?);
        }
    }
    let required = [
        "pos_tags",
        "reading_pos",
        "surface_candidates",
        "pos_transition_costs",
        "word_transitions",
        "debug_excluded_candidates",
    ];
    let mut missing: Vec<&str> = required
        .into_iter()
        .filter(|t| !tables.contains(*t))
        .collect();
    missing.sort_unstable();
    if !missing.is_empty() {
        return Err(format!(
            "TSV出力に必要なテーブルがIME用DBにありません: {}。build_dictionaryでDBを再生成してください。",
            missing.join(", ")
        )
        .into());
    }

    let mut pos_tags: Vec<(i32, String)> = Vec::new();
    {
        let mut stmt = conn.prepare("SELECT pos_id, pos_tag FROM pos_tags ORDER BY pos_id;")?;
        let rows = stmt.query_map([], |row| Ok((row.get::<_, i32>(0)?, row.get::<_, String>(1)?)))?;
        for r in rows {
            pos_tags.push(r?);
        }
    }
    let pos_count: usize = metadata
        .get("pos_count")
        .ok_or("pos_count メタデータがありません")?
        .parse()?;
    if pos_tags.len() != pos_count
        || pos_tags
            .iter()
            .enumerate()
            .any(|(i, (pid, _))| *pid != i as i32)
    {
        return Err("IME用DBの品詞ID定義が不正です".into());
    }
    let id_to_pos: HashMap<i32, String> = pos_tags.iter().cloned().collect();

    fs::create_dir_all(out_dir)?;

    // 1. pos_id.tsv
    {
        let mut w = BufWriter::new(File::create(out_dir.join("pos_id.tsv"))?);
        write_tsv_row(&mut w, &["品詞ID", "品詞タグ"])?;
        for (pid, tag) in &pos_tags {
            write_tsv_row(&mut w, &[pid.to_string(), tag.clone()])?;
        }
        w.flush()?;
    }

    let word_query_base = "SELECT rp.reading, sc.surface, pt.pos_tag, rp.word_cost, sc.timestamp
         FROM surface_candidates sc
         INNER JOIN reading_pos rp
             ON sc.reading = rp.reading AND sc.pos_id = rp.pos_id
         INNER JOIN pos_tags pt ON rp.pos_id = pt.pos_id";
    let word_order = " ORDER BY rp.reading, rp.pos_id, sc.timestamp DESC, sc.surface ASC;";

    // 2. word_dict.tsv
    let mut word_count = 0usize;
    {
        let mut w = BufWriter::with_capacity(256 * 1024, File::create(out_dir.join("word_dict.tsv"))?);
        write_tsv_row(&mut w, WORD_HEADER)?;
        let mut stmt = conn.prepare(&format!("{word_query_base}{word_order}"))?;
        let rows = stmt.query_map([], |row| {
            Ok((
                row.get::<_, String>(0)?,
                row.get::<_, String>(1)?,
                row.get::<_, String>(2)?,
                row.get::<_, i32>(3)?,
                row.get::<_, i32>(4)?,
            ))
        })?;
        for r in rows {
            let (reading, surface, pos_tag, cost, ts) = r?;
            write_tsv_row(&mut w, &[reading, surface, pos_tag, cost.to_string(), ts.to_string()])?;
            word_count += 1;
        }
        w.flush()?;
    }

    // 3. word_dict_by_pos_debug/
    let by_pos_dir = out_dir.join("word_dict_by_pos_debug");
    fs::create_dir_all(&by_pos_dir)?;
    for entry_res in fs::read_dir(&by_pos_dir)? {
        let entry = entry_res?;
        let name = entry.file_name();
        let name_str = name.to_string_lossy();
        if name_str.starts_with("word_dict_") && name_str.ends_with(".tsv") {
            let _ = fs::remove_file(entry.path());
        }
    }

    let mut pos_specific_word_files = 0usize;
    {
        let mut stmt = conn.prepare(&format!("{word_query_base} WHERE rp.pos_id = ?1{word_order}"))?;
        for (pos_id, pos_tag) in &pos_tags {
            if *pos_id == 0 {
                continue;
            }
            let safe_tag = sanitize_filename(pos_tag);
            let path = by_pos_dir.join(format!("word_dict_{pos_id:02}_{safe_tag}.tsv"));
            let mut w = BufWriter::new(File::create(path)?);
            write_tsv_row(&mut w, WORD_HEADER)?;
            let mut count = 0usize;
            let rows = stmt.query_map(params![pos_id], |row| {
                Ok((
                    row.get::<_, String>(0)?,
                    row.get::<_, String>(1)?,
                    row.get::<_, String>(2)?,
                    row.get::<_, i32>(3)?,
                    row.get::<_, i32>(4)?,
                ))
            })?;
            for r in rows {
                let (reading, surface, tag, cost, ts) = r?;
                write_tsv_row(&mut w, &[reading, surface, tag, cost.to_string(), ts.to_string()])?;
                count += 1;
            }
            w.flush()?;
            if count > 0 {
                pos_specific_word_files += 1;
            }
        }
    }

    // 4. word_dict_excluded_debug.tsv
    let mut excluded_count = 0usize;
    {
        let mut w = BufWriter::new(File::create(out_dir.join("word_dict_excluded_debug.tsv"))?);
        write_tsv_row(&mut w, EXCLUDED_HEADER)?;
        let mut stmt = conn.prepare(
            "SELECT reading, surface, pos_tag, reason, count
             FROM debug_excluded_candidates
             ORDER BY count DESC, reading ASC, surface ASC, pos_tag ASC, reason ASC;",
        )?;
        let rows = stmt.query_map([], |row| {
            Ok((
                row.get::<_, String>(0)?,
                row.get::<_, String>(1)?,
                row.get::<_, String>(2)?,
                row.get::<_, String>(3)?,
                row.get::<_, i64>(4)?,
            ))
        })?;
        for r in rows {
            let (reading, surface, tag, reason, cnt) = r?;
            write_tsv_row(&mut w, &[reading, surface, tag, reason, cnt.to_string()])?;
            excluded_count += 1;
        }
        w.flush()?;
    }

    // 5. pos_matrix.tsv & pos_trans.tsv
    let default_cost: i32 = metadata
        .get("default_transition_cost")
        .and_then(|s| s.parse().ok())
        .unwrap_or(32767);

    let mut transition_costs: Vec<(i32, i32, i32)> = Vec::with_capacity(pos_count * pos_count);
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
            transition_costs.push(r?);
        }
    }
    if transition_costs.len() != pos_count * pos_count {
        return Err("品詞接続コストマトリクスの要素数が不正です".into());
    }
    for (index, &(prev_id, next_id, _)) in transition_costs.iter().enumerate() {
        if prev_id != (index / pos_count) as i32 || next_id != (index % pos_count) as i32 {
            return Err("品詞接続コストマトリクスの品詞ID順が不正です".into());
        }
    }

    {
        let mut w = BufWriter::new(File::create(out_dir.join("pos_matrix.tsv"))?);
        writeln!(w, "{pos_count}")?;
        for &(_, _, cost) in &transition_costs {
            writeln!(w, "{cost}")?;
        }
        w.flush()?;
    }

    let mut pair_rows: Vec<(String, String, i32)> = transition_costs
        .iter()
        .filter(|&&(_, _, cost)| cost != default_cost)
        .map(|&(prev_id, next_id, cost)| {
            (id_to_pos[&prev_id].clone(), id_to_pos[&next_id].clone(), cost)
        })
        .collect();
    pair_rows.sort_by(|a, b| a.2.cmp(&b.2).then_with(|| a.0.cmp(&b.0)).then_with(|| a.1.cmp(&b.1)));

    let pos_transition_count = pair_rows.len();
    {
        let mut w = BufWriter::new(File::create(out_dir.join("pos_trans.tsv"))?);
        write_tsv_row(&mut w, POS_TRANSITION_HEADER)?;
        for (p1, p2, cost) in &pair_rows {
            write_tsv_row(&mut w, &[p1.as_str(), p2.as_str(), &cost.to_string()])?;
        }
        w.flush()?;
    }

    // 6. word_trans.tsv
    let mut word_transition_count = 0usize;
    {
        let mut w = BufWriter::with_capacity(256 * 1024, File::create(out_dir.join("word_trans.tsv"))?);
        write_tsv_row(&mut w, WORD_TRANSITION_HEADER)?;
        let mut stmt = conn.prepare(
            "SELECT previous_reading, previous_surface, previous_pos_id,
                    next_reading, next_surface, next_pos_id, occurrence_percent
             FROM word_transitions
             ORDER BY occurrence_percent DESC, previous_surface ASC, next_surface ASC,
                      previous_reading ASC, next_reading ASC,
                      previous_pos_id ASC, next_pos_id ASC;",
        )?;
        let rows = stmt.query_map([], |row| {
            Ok((
                row.get::<_, String>(0)?,
                row.get::<_, String>(1)?,
                row.get::<_, i32>(2)?,
                row.get::<_, String>(3)?,
                row.get::<_, String>(4)?,
                row.get::<_, i32>(5)?,
                row.get::<_, f64>(6)?,
            ))
        })?;
        for r in rows {
            let (r1, s1, p1, r2, s2, p2, pct) = r?;
            write_tsv_row(
                &mut w,
                &[
                    r1.as_str(),
                    s1.as_str(),
                    id_to_pos[&p1].as_str(),
                    r2.as_str(),
                    s2.as_str(),
                    id_to_pos[&p2].as_str(),
                    &format!("{pct:.6}"),
                ],
            )?;
            word_transition_count += 1;
        }
        w.flush()?;
    }

    Ok(ExportTsvStats {
        pos_count,
        word_count,
        excluded_count,
        pos_transition_count,
        word_transition_count,
        pos_specific_word_files,
    })
}
