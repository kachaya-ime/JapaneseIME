use std::collections::{BTreeSet, HashMap};
use std::fs::{self, File};
use std::io::{self, BufRead, BufReader, Read};
use std::path::{Path, PathBuf};

pub const CC100_JA_URL: &str = "https://data.statmt.org/cc-100/ja.txt.xz";
pub const UNIDIC_SRC_URL: &str =
    "https://clrd.ninjal.ac.jp/unidic_archive/cwj/2.1.2/unidic-mecab-2.1.2_src.zip";
pub const UNIDIC_ZIP_NAME: &str = "unidic-mecab-2.1.2_src.zip";
pub const LEFT_ID_DEF_NAME: &str = "left-id.def";

pub fn is_symbol_major(major: &str) -> bool {
    matches!(major, "記号" | "補助記号")
}

/// 助動詞の活用型を前接続・活用のふるまいが同じグループへ集約する対応表（案A）
pub fn map_auxiliary_infl_type(infl_type: &str) -> &str {
    match infl_type {
        // 1. 丁寧（連用接続）
        "助動詞-マス" | "助動詞-ヤス" => "マス",
        // 2. 丁寧断定
        "助動詞-デス" | "助動詞-ドス" => "デス",
        // 3. 常体断定
        "助動詞-ダ" | "助動詞-ジャ" | "助動詞-ヤ" | "無変化型" => "ダ",
        // 4. 受身・使役（未然接続・下一段）
        "助動詞-レル" | "下一段-サ行" | "下一段-マ行" => "レル",
        // 5. 打ち消し（形容詞型）
        "助動詞-ナイ" => "ナイ",
        // 6. 打ち消し（非形容詞型・方言含む）
        "助動詞-ヌ" | "助動詞-ヘン" | "助動詞-ナンダ" | "助動詞-マイ" => "ヌ",
        // 7. 補助動詞系・下一段（連用接続）
        "下一段-ア行"
        | "下一段-カ行"
        | "下一段-ガ行"
        | "下一段-タ行"
        | "下一段-ダ行"
        | "下一段-ラ行" => "連用下一段",
        // 8. 補助動詞系・五段（連用接続）
        "五段-カ行" | "五段-サ行" | "五段-ラ行" | "五段-ワア行" => "連用五段",
        // 9. 単独維持（高頻度・固有活用型）
        "助動詞-タ" => "タ",
        "助動詞-タイ" => "タイ",
        "助動詞-ラシイ" => "ラシイ",
        other => other,
    }
}

/// Sudachiのカタカナ読みをひらがな（長音ーは維持）に高速変換
pub fn kata_to_hira(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    for ch in text.chars() {
        let code = ch as u32;
        if (0x30A1..=0x30F6).contains(&code) {
            if let Some(h) = char::from_u32(code - 0x60) {
                out.push(h);
                continue;
            }
        }
        out.push(ch);
    }
    out
}

/// ひらがな文字列をカタカナに変換
pub fn hira_to_kata(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    for ch in text.chars() {
        let code = ch as u32;
        if (0x3041..=0x3096).contains(&code) {
            if let Some(k) = char::from_u32(code + 0x60) {
                out.push(k);
                continue;
            }
        }
        out.push(ch);
    }
    out
}

#[inline]
fn is_kana_kanji_char(ch: char) -> bool {
    let c = ch as u32;
    (0x3041..=0x3096).contains(&c)
        || (0x30A1..=0x30FA).contains(&c)
        || (0x4E00..=0x9FFF).contains(&c)
        || (0x3400..=0x4DBF).contains(&c)
        || matches!(ch, '々' | '〇' | 'ヶ' | 'ー')
}

#[inline]
fn is_digit_char(ch: char) -> bool {
    ch.is_ascii_digit() || ('０'..='９').contains(&ch)
}

#[inline]
fn is_kana_only_char(ch: char) -> bool {
    let c = ch as u32;
    (0x3041..=0x3096).contains(&c) || (0x30A1..=0x30FA).contains(&c) || ch == 'ー'
}

#[inline]
fn is_katakana_or_long_mark(ch: char) -> bool {
    let c = ch as u32;
    (0x30A1..=0x30FA).contains(&c) || ch == 'ー'
}

#[inline]
fn is_hiragana_or_prolonged(ch: char) -> bool {
    let c = ch as u32;
    (0x3041..=0x3096).contains(&c) || ch == 'ー'
}

pub fn is_valid_reading(reading_hira: &str) -> bool {
    !reading_hira.is_empty() && reading_hira.chars().all(is_hiragana_or_prolonged)
}

/// 表記がかな漢字、かつ読みがひらがな・長音のみか判定
pub fn is_valid_token(surface: &str, reading_hira: &str) -> bool {
    !surface.is_empty() && surface.chars().all(is_kana_kanji_char) && is_valid_reading(reading_hira)
}

/// 数詞トークンの表記が算用数字・かな漢字、かつ読みがひらがな・長音のみか判定
pub fn is_valid_numeral_token(surface: &str, reading_hira: &str) -> bool {
    !surface.is_empty()
        && surface
            .chars()
            .all(|ch| is_digit_char(ch) || is_kana_kanji_char(ch))
        && is_valid_reading(reading_hira)
}

pub fn is_emoji_surface(surface: &str) -> bool {
    // 1. 全角1文字幅 (1 Em) を超える多重結合記号 (ZWJ \u{200D}、Keycap \u{20E3}、Tag 修飾子) を除外
    let overflows_single_cell = surface.chars().any(|c| {
        let code = c as u32;
        (0xE0020..=0xE007F).contains(&code) || c == '\u{200D}' || c == '\u{20E3}'
    });

    if overflows_single_cell {
        return false;
    }

    // 2. 本物のカラー絵文字・ピクトグラム領域 (U+1F000〜U+1FAFF)
    // ※ ひらがな・カタカナ・漢字・テキスト記号領域 (U+2600〜U+9FFF) は含みません
    surface.chars().any(|c| {
        let code = c as u32;
        (0x1F300..=0x1FAFF).contains(&code)
            || (0x1F600..=0x1F64F).contains(&code)
            || (0x1F680..=0x1F6FF).contains(&code)
            || (0x1F1E6..=0x1F1FF).contains(&code)
    })
}

pub fn word_entry_rejection_reason(
    surface: &str,
    reading_hira: &str,
    pos_tag: &str,
) -> Option<&'static str> {
    if pos_tag.starts_with("補助記号") {
        if !is_emoji_surface(surface) {
            return Some("補助記号の表記が絵文字以外のため除外");
        }
        return None;
    }
    if is_symbol_major(pos_tag) {
        if surface.chars().count() == 1 {
            let ch = surface.chars().next().unwrap();
            if is_kana_only_char(ch) && ch != 'ー' {
                return Some("記号・補助記号の表記が1文字のひらがな・カタカナのため除外");
            }
        }
        return None;
    }
    if pos_tag.starts_with("助詞") {
        if !surface.chars().all(|c| (0x3041..=0x3096).contains(&(c as u32)) || c == 'ー') {
            return Some("助詞の表記がひらがな以外を含むため除外");
        }
    }
    let has_kata_or_long = surface.chars().any(is_katakana_or_long_mark);
    if has_kata_or_long {
        if pos_tag.starts_with("助動詞") {
            return Some("助動詞の表記にカタカナまたは長音記号を含む");
        }
        if pos_tag.starts_with("連体詞") {
            return Some("連体詞の表記にカタカナまたは長音記号を含む");
        }
        if pos_tag.starts_with("接頭辞") {
            return Some("接頭辞の表記にカタカナまたは長音記号を含む");
        }
        if pos_tag.starts_with("接続詞") {
            return Some("接続詞の表記にカタカナまたは長音記号を含む");
        }
        if pos_tag.starts_with("接尾辞") {
            return Some("接尾辞の表記にカタカナまたは長音記号を含む");
        }
    }
    if !surface.is_empty()
        && surface.chars().all(is_kana_only_char)
        && kata_to_hira(surface) != reading_hira
    {
        return Some("かな表記をひらがな化した値と読みが不一致");
    }
    None
}

/// 文語（文語活用・已然形・ク語法・形状詞タリ）、フィラー、および補助記号AA（顔文字等）を除外判定
pub fn is_discarded_pos<S: AsRef<str>>(pos: &[S]) -> bool {
    let major = pos[0].as_ref();
    let sub1 = pos[1].as_ref();
    let infl_type = pos[4].as_ref();
    let infl_form = pos[5].as_ref();

    if major == "感動詞" && sub1 == "フィラー" {
        return true;
    }
    if major == "形状詞" && sub1 == "タリ" {
        return true;
    }
    if major == "補助記号" && matches!(sub1, "ＡＡ" | "AA") {
        return true;
    }
    if infl_type.contains("文語") {
        return true;
    }
    if infl_form.starts_with("已然形") || infl_form.starts_with("ク語法") {
        return true;
    }
    false
}

/// 品詞スライスから集約済みの品詞＋活用型＋基本活用形タグを生成
pub fn get_inflected_pos<S: AsRef<str>>(pos: &[S]) -> String {
    let major = pos[0].as_ref();
    let sub1 = pos[1].as_ref();
    let sub2 = if pos.len() > 2 { pos[2].as_ref() } else { "" };
    let infl_type = if pos.len() > 4 { pos[4].as_ref() } else { "" };
    let infl_form = if pos.len() > 5 { pos[5].as_ref() } else { "" };

    let mut prefix = if matches!(
        major,
        "動詞" | "形容詞" | "形状詞" | "感動詞" | "記号" | "補助記号"
    ) {
        major.to_string()
    } else if major == "名詞" && sub1 == "普通名詞" && sub2 == "サ変可能" {
        "名詞-普通名詞-サ変可能".to_string()
    } else if !sub1.is_empty() && sub1 != "*" {
        format!("{major}-{sub1}")
    } else {
        major.to_string()
    };

    if !infl_type.is_empty() && infl_type != "*" && !infl_form.is_empty() && infl_form != "*" {
        let base_infl_type = if matches!(prefix.as_str(), "動詞" | "接尾辞-動詞的")
            && (infl_type.starts_with("五段-")
                || infl_type.starts_with("上一段-")
                || infl_type.starts_with("下一段-"))
        {
            infl_type.split('-').next().unwrap_or(infl_type)
        } else if prefix == "助動詞" {
            map_auxiliary_infl_type(infl_type)
        } else {
            infl_type
        };
        let base_infl_form = infl_form.split('-').next().unwrap_or(infl_form);
        if prefix == "形容詞" || prefix == base_infl_type {
            prefix = format!("{prefix}-{base_infl_form}");
        } else {
            prefix = format!("{prefix}-{base_infl_type}-{base_infl_form}");
        }
    }

    prefix
}

pub struct LeftIdPosTable {
    pub left_id_map: HashMap<i32, Option<String>>,
    pub valid_pos_tags: Vec<String>,
    pub pos_to_new_id: HashMap<String, i32>,
    pub id_to_pos: HashMap<i32, String>,
}

pub fn open_http_reader(
    url: &str,
    user_agent: &str,
) -> Result<Box<dyn Read + Send>, Box<dyn std::error::Error + Send + Sync>> {
    let resp = ureq::get(url).header("User-Agent", user_agent).call()?;
    Ok(Box::new(resp.into_body().into_reader()))
}

pub fn download_file(
    url: &str,
    target: &Path,
    user_agent: &str,
) -> Result<(), Box<dyn std::error::Error + Send + Sync>> {
    if let Some(parent) = target.parent() {
        fs::create_dir_all(parent)?;
    }
    let tmp = target.with_extension("part");
    let res = (|| -> Result<(), Box<dyn std::error::Error + Send + Sync>> {
        let mut reader = open_http_reader(url, user_agent)?;
        let mut file = File::create(&tmp)?;
        io::copy(&mut reader, &mut file)?;
        file.sync_all()?;
        Ok(())
    })();
    match res {
        Ok(()) => {
            fs::rename(&tmp, target)?;
            Ok(())
        }
        Err(e) => {
            let _ = fs::remove_file(&tmp);
            Err(e)
        }
    }
}

/// unidic-mecab-2.1.2_src.zip をダウンロードし、left-id.def を展開して返す
pub fn ensure_left_id_def(
    download_dir: &Path,
) -> Result<PathBuf, Box<dyn std::error::Error + Send + Sync>> {
    fs::create_dir_all(download_dir)?;
    let left_id_path = download_dir.join(LEFT_ID_DEF_NAME);
    let zip_path = download_dir.join(UNIDIC_ZIP_NAME);

    if left_id_path.is_file() && fs::metadata(&left_id_path)?.len() > 0 {
        return Ok(left_id_path);
    }

    if !zip_path.is_file() || fs::metadata(&zip_path)?.len() == 0 {
        println!(
            "Downloading UniDic POS definition archive: {} -> {}",
            UNIDIC_SRC_URL,
            zip_path.display()
        );
        download_file(UNIDIC_SRC_URL, &zip_path, "Mozilla/5.0 (PonzuIME/1.0)")?;
    }

    println!(
        "Extracting {} from {} -> {}",
        LEFT_ID_DEF_NAME,
        zip_path
            .file_name()
            .and_then(|s| s.to_str())
            .unwrap_or(UNIDIC_ZIP_NAME),
        left_id_path.display()
    );
    let zip_file = File::open(&zip_path)?;
    let mut archive = zip::ZipArchive::new(zip_file)?;
    let mut found = false;
    for i in 0..archive.len() {
        let mut entry = archive.by_index(i)?;
        let name = entry.name()?.to_string();
        if name == LEFT_ID_DEF_NAME || name.ends_with(&format!("/{LEFT_ID_DEF_NAME}")) {
            let mut out = File::create(&left_id_path)?;
            io::copy(&mut entry, &mut out)?;
            found = true;
            break;
        }
    }
    if !found {
        return Err(format!(
            "{} 内に {} が見つかりません",
            zip_path.display(),
            LEFT_ID_DEF_NAME
        )
        .into());
    }
    Ok(left_id_path)
}

pub fn load_left_id_pos_table(
    left_id_path: &Path,
) -> Result<LeftIdPosTable, Box<dyn std::error::Error + Send + Sync>> {
    let mut left_id_map: HashMap<i32, Option<String>> = HashMap::new();
    let mut valid_tags: BTreeSet<String> = BTreeSet::new();

    let file = File::open(left_id_path)?;
    let reader = BufReader::new(file);
    for line_res in reader.lines() {
        let line = line_res?;
        let trimmed = line.trim();
        if trimmed.is_empty() {
            continue;
        }
        let Some((id_str, rest)) = trimmed.split_once(' ') else {
            continue;
        };
        let left_id: i32 = id_str.parse()?;
        let cols: Vec<&str> = rest.split(',').take(6).collect();
        if cols.len() < 6 {
            continue;
        }
        let major = cols[0];

        if major == "BOS/EOS" {
            left_id_map.insert(left_id, Some("BOS/EOS".to_string()));
            continue;
        }
        if major == "空白" {
            left_id_map.insert(left_id, None);
            continue;
        }
        if matches!(major, "動詞" | "形容詞" | "助動詞") && cols[5] == "*" {
            left_id_map.insert(left_id, None);
            continue;
        }
        if is_discarded_pos(&cols) {
            left_id_map.insert(left_id, None);
            continue;
        }

        let pos_tag = get_inflected_pos(&cols);
        left_id_map.insert(left_id, Some(pos_tag.clone()));
        valid_tags.insert(pos_tag);
    }

    let valid_pos_tags: Vec<String> = valid_tags.into_iter().collect();
    let mut pos_to_new_id: HashMap<String, i32> = HashMap::with_capacity(valid_pos_tags.len() + 1);
    let mut id_to_pos: HashMap<i32, String> = HashMap::with_capacity(valid_pos_tags.len() + 1);
    pos_to_new_id.insert("BOS/EOS".to_string(), 0);
    id_to_pos.insert(0, "BOS/EOS".to_string());
    for (idx, tag) in valid_pos_tags.iter().enumerate() {
        let pid = (idx + 1) as i32;
        pos_to_new_id.insert(tag.clone(), pid);
        id_to_pos.insert(pid, tag.clone());
    }

    Ok(LeftIdPosTable {
        left_id_map,
        valid_pos_tags,
        pos_to_new_id,
        id_to_pos,
    })
}

pub fn format_commas(n: i64) -> String {
    let neg = n < 0;
    let s = n.unsigned_abs().to_string();
    let mut out = String::with_capacity(s.len() + s.len() / 3 + usize::from(neg));
    if neg {
        out.push('-');
    }
    let len = s.len();
    for (i, ch) in s.chars().enumerate() {
        if i > 0 && (len - i).is_multiple_of(3) {
            out.push(',');
        }
        out.push(ch);
    }
    out
}

pub fn split_sentences(text: &str) -> impl Iterator<Item = &str> {
    text.split(['。', '！', '？', '\n', '\r'])
}
