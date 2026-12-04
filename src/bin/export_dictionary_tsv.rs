use std::fs;
use std::path::PathBuf;

use clap::Parser;
use ponzu::export_tsv::export_tsvs;
use ponzu::pos_rules::format_commas;

#[derive(Parser, Debug)]
#[command(
    name = "export_dictionary_tsv",
    about = "IME用SQLite辞書から確認・デバッグ用TSVを出力します"
)]
struct ExportArgs {
    /// IME用SQLiteデータベース
    #[arg(long = "db-file", default_value = "output/ime_dictionary.db")]
    db_file: PathBuf,

    /// TSV出力ディレクトリ
    #[arg(long = "outdir", default_value = "output")]
    outdir: PathBuf,
}

fn main() {
    let args = ExportArgs::parse();
    match export_tsvs(&args.db_file, &args.outdir) {
        Ok(stats) => {
            let abs_out = fs::canonicalize(&args.outdir).unwrap_or(args.outdir);
            println!("TSVを出力しました: {}", abs_out.display());
            println!(
                "品詞 {} / 単語 {} / 除外候補 {} / 品詞接続 {} / 次単語連接 {}",
                stats.pos_count,
                format_commas(stats.word_count as i64),
                format_commas(stats.excluded_count as i64),
                format_commas(stats.pos_transition_count as i64),
                format_commas(stats.word_transition_count as i64)
            );
        }
        Err(err) => {
            eprintln!("エラー: {err}");
            std::process::exit(1);
        }
    }
}
