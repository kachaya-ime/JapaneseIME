use std::fs;
use std::path::PathBuf;

use clap::Parser;
use ponzu::export_tsv::export_tsvs;
use ponzu::pos_rules::format_commas;

#[derive(Parser, Debug)]
#[command(
    name = "export_dictionary_tsv",
    about = "Export TSV files for inspection and debugging from IME SQLite DB"
)]
struct ExportArgs {
    /// SQLite Database for IME
    #[arg(long = "db-file", default_value = "output/system_dict.db")]
    db_file: PathBuf,

    /// TSV Output Directory
    #[arg(long = "outdir", default_value = "output")]
    outdir: PathBuf,
}

fn main() {
    let args = ExportArgs::parse();
    match export_tsvs(&args.db_file, &args.outdir) {
        Ok(stats) => {
            let abs_out = fs::canonicalize(&args.outdir).unwrap_or(args.outdir);
            println!("Exported TSVs to: {}", abs_out.display());
            println!(
                "POS: {} / Words: {} / Excluded: {} / POS Transitions: {} / Word Transitions: {}",
                stats.pos_count,
                format_commas(stats.word_count as i64),
                format_commas(stats.excluded_count as i64),
                format_commas(stats.pos_transition_count as i64),
                format_commas(stats.word_transition_count as i64)
            );
        }
        Err(err) => {
            eprintln!("Error: {err}");
            std::process::exit(1);
        }
    }
}
