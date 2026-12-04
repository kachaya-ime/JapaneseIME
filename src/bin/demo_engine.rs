use std::path::PathBuf;

use clap::Parser;
use ponzu::engine::run_interactive_demo;

#[derive(Parser, Debug)]
#[command(
    name = "demo_engine",
    about = "かな漢字変換（Viterbi）＋ 次単語予測エンジンのプロトタイプ デモ"
)]
struct DemoArgs {
    /// IME用SQLiteデータベース
    #[arg(long = "db-file", default_value = "output/ime_dictionary.db")]
    db_file: PathBuf,
}

fn main() {
    let args = DemoArgs::parse();
    if let Err(err) = run_interactive_demo(&args.db_file) {
        eprintln!("エラー: {err}");
        std::process::exit(1);
    }
}
