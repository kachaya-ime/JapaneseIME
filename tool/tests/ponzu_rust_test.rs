use std::fs;
use std::path::{Path, PathBuf};

use ponzu::builder::{BuildDictionaryArgs, default_workers, run_build_dictionary};
use ponzu::engine::KanaKanjiEngine;
use ponzu::export_tsv::export_tsvs;
use ponzu::pos_rules::{
    get_inflected_pos, hira_to_kata, is_discarded_pos, kata_to_hira, load_left_id_pos_table,
    word_entry_rejection_reason,
};

#[test]
fn test_kana_conversion() {
    assert_eq!(kata_to_hira("ヨロシクオネガイシマスー"), "よろしくおねがいしますー");
    assert_eq!(hira_to_kata("よろしくおねがいしますー"), "ヨロシクオネガイシマスー");
}

#[test]
fn test_pos_rules_and_auxiliary_grouping() {
    assert_eq!(
        get_inflected_pos(&["動詞", "一般", "*", "*", "五段-カ行", "連用形-イ音便"]),
        "動詞-五段-連用形"
    );
    assert_eq!(
        get_inflected_pos(&["接尾辞", "動詞的", "*", "*", "下一段-ラ行", "終止形-一般"]),
        "接尾辞-動詞的-下一段-終止形"
    );
    assert_eq!(
        get_inflected_pos(&["助動詞", "*", "*", "*", "助動詞-ヤス", "終止形-一般"]),
        "助動詞-マス-終止形"
    );
    assert_eq!(
        get_inflected_pos(&["助動詞", "*", "*", "*", "助動詞-ドス", "終止形-一般"]),
        "助動詞-デス-終止形"
    );
    assert_eq!(
        get_inflected_pos(&["助動詞", "*", "*", "*", "下一段-サ行", "終止形-一般"]),
        "助動詞-レル-終止形"
    );
    assert_eq!(
        get_inflected_pos(&["助動詞", "*", "*", "*", "下一段-タ行", "終止形-一般"]),
        "助動詞-連用下一段-終止形"
    );
    assert_eq!(get_inflected_pos(&["記号", "文字", "*", "*", "*", "*"]), "記号");
    assert_eq!(
        get_inflected_pos(&["補助記号", "句点", "*", "*", "*", "*"]),
        "補助記号"
    );

    assert!(is_discarded_pos(&["補助記号", "ＡＡ", "顔文字", "*", "*", "*"]));
    assert!(is_discarded_pos(&["感動詞", "フィラー", "*", "*", "*", "*"]));
    assert!(!is_discarded_pos(&["補助記号", "一般", "*", "*", "*", "*"]));

    assert!(word_entry_rejection_reason("ゐ", "い", "記号").is_none());
    assert!(word_entry_rejection_reason("は", "わ", "助詞-係助詞").is_some());
    assert!(word_entry_rejection_reason("ワ", "わ", "助詞-係助詞").is_some());
}

fn find_existing_file(path_str: &str) -> Option<PathBuf> {
    let p = Path::new(path_str);
    if p.is_file() {
        return Some(p.to_path_buf());
    }
    let parent_p = Path::new("..").join(path_str);
    if parent_p.is_file() {
        return Some(parent_p);
    }
    None
}

fn find_existing_dir(path_str: &str) -> PathBuf {
    let p = Path::new(path_str);
    if p.is_dir() {
        return p.to_path_buf();
    }
    let parent_p = Path::new("..").join(path_str);
    if parent_p.is_dir() {
        return parent_p;
    }
    p.to_path_buf()
}

#[test]
fn test_left_id_pos_table_matches_157() {
    let left_id_path = match find_existing_file("downloads/left-id.def") {
        Some(p) => p,
        None => return,
    };
    let table = load_left_id_pos_table(&left_id_path).expect("load left-id.def");
    assert_eq!(table.pos_to_new_id.len(), 157);
    assert_eq!(table.id_to_pos.get(&0).map(String::as_str), Some("BOS/EOS"));
    assert!(table.pos_to_new_id.contains_key("記号"));
    assert!(table.pos_to_new_id.contains_key("補助記号"));
    assert!(table.pos_to_new_id.contains_key("助動詞-マス-終止形"));
    assert!(table.pos_to_new_id.contains_key("助動詞-レル-終止形"));
}

#[test]
fn test_end_to_end_build_export_and_convert() {
    let left_id_path = match find_existing_file("downloads/left-id.def") {
        Some(p) => p,
        None => return,
    };

    let tmp_dir = std::env::temp_dir().join(format!("ponzu_rs_e2e_{}", std::process::id()));
    let _ = fs::remove_dir_all(&tmp_dir);
    fs::create_dir_all(&tmp_dir).unwrap();

    let out_dir = tmp_dir.join("output");
    let cache_dir = tmp_dir.join("cache");
    let db_file = tmp_dir.join("temp.db");
    let download_dir = find_existing_dir("downloads");

    let args = BuildDictionaryArgs {
        count: 200,
        mode: "C".to_string(),
        dict: "full".to_string(),
        dict_path: None,
        workers: default_workers(),
        coverage: 0.8,
        export_only: false,
        outdir: out_dir.clone(),
        assets_dir: out_dir.clone(),
        download_dir,
        cache_dir,
        db_file,
        show_pos_list: false,
    };

    let stats = run_build_dictionary(&args)
        .expect("run_build_dictionary")
        .expect("stats");
    assert_eq!(stats.pos_count, 157);

    let ime_db = out_dir.join("system_dict.db");
    assert!(ime_db.is_file());

    let tsv_stats = export_tsvs(&ime_db, &out_dir).expect("export_tsvs");
    assert_eq!(tsv_stats.pos_count, 157);
    assert_eq!(tsv_stats.word_count, stats.surface_count);
    assert!(out_dir.join("pos_id.tsv").is_file());
    assert!(out_dir.join("word_dict.tsv").is_file());
    assert!(out_dir.join("pos_matrix.tsv").is_file());
    assert!(out_dir.join("pos_trans.tsv").is_file());
    assert!(out_dir.join("word_trans.tsv").is_file());

    let engine = KanaKanjiEngine::load(&ime_db).expect("load engine");
    assert_eq!(engine.num_pos, 157);

    let yoroshiku = engine.convert("よろしくおねがいします", 3);
    assert!(!yoroshiku.is_empty());
    assert_eq!(yoroshiku[0].phrase, "よろしくお願いします");

    let hachigatsu = engine.convert("はちがつ", 3);
    assert!(hachigatsu.iter().any(|c| c.phrase == "8月" || c.phrase == "八月"));

    let _ = fs::remove_dir_all(&tmp_dir);
}

#[test]
fn test_load_existing_database_if_present() {
    let existing_db = match find_existing_file("app/src/main/assets/dictionary/system_dict.db")
        .or_else(|| find_existing_file("output/ime_dictionary.db"))
    {
        Some(p) => p,
        None => return,
    };
    let engine = KanaKanjiEngine::load(&existing_db).expect("load existing db");
    let res = engine.convert("よろしくおねがいします", 3);
    assert!(!res.is_empty());
    assert_eq!(res[0].phrase, "よろしくお願いします");
}
