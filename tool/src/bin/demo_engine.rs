use std::path::PathBuf;

use clap::Parser;
use ponzu::engine::run_interactive_demo;

#[derive(Parser, Debug)]
#[command(
    name = "demo_engine",
    about = "Kana-Kanji (Viterbi) + Next Word Prediction Engine Demo"
)]
struct DemoArgs {
    /// SQLite Database for IME
    #[arg(long = "db-file", default_value = "output/system_dict.db")]
    db_file: PathBuf,
}

fn main() {
    let args = DemoArgs::parse();
    if let Err(err) = run_interactive_demo(&args.db_file) {
        eprintln!("Error: {err}");
        std::process::exit(1);
    }
}
