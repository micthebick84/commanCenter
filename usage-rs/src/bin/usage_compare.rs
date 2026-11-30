//! Operator tool: compares the Java API's usage summary with the Rust service's (see
//! `netis_usage_rs::compare` and `--help`).

use chrono::Utc;
use netis_usage_rs::compare::{self, Parsed};
use netis_usage_rs::period::SEOUL;
use std::io::Write;

#[tokio::main]
async fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let env = |name: &str| std::env::var(name).ok();
    let code = match compare::parse_args(&args, &env, Utc::now().with_timezone(&SEOUL)) {
        Ok(Parsed::Help) => {
            print!("{}", compare::HELP);
            0
        }
        Ok(Parsed::Run(config)) => {
            let mut out = std::io::stdout();
            let mut err = std::io::stderr();
            let code = compare::run(&config, &mut out, &mut err).await;
            let _ = out.flush();
            code
        }
        Err(message) => {
            eprintln!("usage-compare: {message}");
            eprintln!("usage-compare: run with --help for the options");
            2
        }
    };
    std::process::exit(code);
}
