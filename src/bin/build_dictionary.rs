use clap::Parser;
use ponzu::builder::{BuildDictionaryArgs, run_build_dictionary};

fn main() {
    let args = BuildDictionaryArgs::parse();
    if let Err(err) = run_build_dictionary(&args) {
        eprintln!("エラー: {err}");
        std::process::exit(1);
    }
}
