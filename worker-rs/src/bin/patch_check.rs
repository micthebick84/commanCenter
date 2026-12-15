//! `netis-patch-check <A> <B> [--ignore g1,g2] [--out <dir>]`: the operator's check before partial patches are switched
//! on for a repo. A and B are two builds (war, jar or zip) of the same commit; they must compare as identical, and any
//! difference means the ignore patterns need widening. It is the Rust counterpart of the Java test harness
//! `PatchRealArtifactCheck` and runs the same pure scan and diff (`patch::scan`, `patch::diff`).
//!
//! Exit code: 0 no difference, 1 differences, 2 error (bad arguments, unreadable file, scan error). An error is one
//! line on stderr.
//!
//! Ignore globs: `--ignore g1,g2` (parsed like `CLOSE_PATCH_IGNORE`: blank or empty pieces fall back to the contract
//! default), else the env var `PATCH_CHECK_IGNORE` (the Java harness's variable; the flag wins), else the contract
//! default.
//!
//! `--out <dir>` (created if missing) gets three files, which the Java harness writes too with `PATCH_CHECK_DUMP` and
//! which are equal as JSON values (key order and whitespace may differ):
//! - `a.json`, `b.json`: `{"shape":"single:war","hashes":{"<path>":"<sha256>",…}}`, the shape `PatchManifestStore`
//!   stores (`ManifestStore::load` reads them);
//! - `delta.json`: `{"added":[…],"changed":[…],"deleted":[…]}`, each list in Java (UTF-16) order.
//!
//! Stdout is a human summary: the shape, the counts and the listed paths (at most `MAX_LISTED` lines, then a tail with
//! the number left out).

use std::fs;
use std::path::{Path, PathBuf};
use std::process::ExitCode;

use netis_worker_rs::patch::diff::{PatchDelta, PatchTree, diff};
use netis_worker_rs::patch::glob::{Ignore, parse_ignore_env};
use netis_worker_rs::patch::manifest::render;
use netis_worker_rs::patch::scan::Scanner;

const MAX_LISTED: usize = 50;
const USAGE: &str = "usage: netis-patch-check <A> <B> [--ignore g1,g2] [--out <dir>]";

struct Args {
    a: PathBuf,
    b: PathBuf,
    ignore: Option<String>,
    out: Option<PathBuf>,
}

enum Parsed {
    Run(Args),
    Help,
}

fn parse(args: impl Iterator<Item = String>) -> Result<Parsed, String> {
    let mut positional = Vec::new();
    let mut ignore = None;
    let mut out = None;
    let mut args = args;
    while let Some(arg) = args.next() {
        if arg == "-h" || arg == "--help" {
            return Ok(Parsed::Help);
        } else if arg == "--ignore" {
            ignore = Some(args.next().ok_or("--ignore needs a value")?);
        } else if let Some(v) = arg.strip_prefix("--ignore=") {
            ignore = Some(v.to_string());
        } else if arg == "--out" {
            out = Some(PathBuf::from(args.next().ok_or("--out needs a folder")?));
        } else if let Some(v) = arg.strip_prefix("--out=") {
            out = Some(PathBuf::from(v));
        } else if arg.starts_with("--") {
            return Err(format!("unknown option: {arg}"));
        } else {
            positional.push(PathBuf::from(arg));
        }
    }
    let [a, b]: [PathBuf; 2] = positional
        .try_into()
        .map_err(|_| "exactly two artifact paths are needed".to_string())?;
    Ok(Parsed::Run(Args { a, b, ignore, out }))
}

fn json_text(s: &str) -> String {
    serde_json::to_string(s).expect("a string always serializes")
}

fn delta_json(d: &PatchDelta) -> String {
    let list = |v: &[String]| {
        let items: Vec<String> = v.iter().map(|s| json_text(s)).collect();
        format!("[{}]", items.join(","))
    };
    format!(
        "{{\"added\":{},\"changed\":{},\"deleted\":{}}}",
        list(&d.added),
        list(&d.changed),
        list(&d.deleted)
    )
}

fn dump(dir: &Path, a: &PatchTree, b: &PatchTree, delta: &PatchDelta) -> Result<(), String> {
    fs::create_dir_all(dir).map_err(|e| format!("cannot create {}: {e}", dir.display()))?;
    let write = |name: &str, text: String| {
        let file = dir.join(name);
        fs::write(&file, text).map_err(|e| format!("cannot write {}: {e}", file.display()))
    };
    write("a.json", render(a))?;
    write("b.json", render(b))?;
    write("delta.json", delta_json(delta))
}

fn summary(a: &PatchTree, delta: &PatchDelta) -> String {
    let mut text = format!(
        "모양: {}\n추가 {}개, 변경 {}개, 삭제 {}개\n",
        a.shape,
        delta.added.len(),
        delta.changed.len(),
        delta.deleted.len()
    );
    let lines: Vec<String> = delta
        .added
        .iter()
        .map(|p| format!("추가 {p}"))
        .chain(delta.changed.iter().map(|p| format!("변경 {p}")))
        .chain(delta.deleted.iter().map(|p| format!("삭제 {p}")))
        .collect();
    for l in lines.iter().take(MAX_LISTED) {
        text.push_str("  ");
        text.push_str(l);
        text.push('\n');
    }
    if lines.len() > MAX_LISTED {
        text.push_str(&format!("  … 외 {}개\n", lines.len() - MAX_LISTED));
    }
    text
}

fn run(args: Args) -> Result<bool, String> {
    let env = std::env::var("PATCH_CHECK_IGNORE").ok();
    let globs = parse_ignore_env(args.ignore.as_deref().or(env.as_deref()));
    let scanner = Scanner::new(Ignore::new(&globs));
    let scan = |p: &Path, label: &str| {
        scanner
            .scan(p)
            .map_err(|e| format!("{label} ({}) 검사 실패: {e}", p.display()))
    };
    let a = scan(&args.a, "A")?;
    let b = scan(&args.b, "B")?;
    // the shapes differing is a failure of the check, not a difference of entries
    let delta = diff(&a, &b)?;
    if let Some(dir) = &args.out {
        dump(dir, &a, &b, &delta)?;
    }
    print!("{}", summary(&a, &delta));
    Ok(delta.is_empty())
}

fn main() -> ExitCode {
    match parse(std::env::args().skip(1)) {
        Ok(Parsed::Help) => {
            println!("{USAGE}");
            ExitCode::SUCCESS
        }
        Ok(Parsed::Run(args)) => match run(args) {
            Ok(true) => ExitCode::SUCCESS,
            Ok(false) => ExitCode::from(1),
            Err(e) => {
                eprintln!("netis-patch-check: {}", e.replace('\n', " "));
                ExitCode::from(2)
            }
        },
        Err(e) => {
            eprintln!("netis-patch-check: {e}\n{USAGE}");
            ExitCode::from(2)
        }
    }
}
