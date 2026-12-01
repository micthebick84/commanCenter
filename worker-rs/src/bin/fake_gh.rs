//! Test-only stand-in for the GitHub CLI `gh` (built only with `--features test-bins`).
//!
//! | variable         | effect                                                                          |
//! |------------------|---------------------------------------------------------------------------------|
//! | `FAKE_GH_SCRIPT` | JSON list of replies `{"exitCode","stdout","stderr","sleepMs"}`, served in order |
//! | `FAKE_GH_RECORD` | file that gets one JSON line per call (see below)                                |
//!
//! The Nth call gets the Nth reply. A call beyond the script is a test failure: it answers exit 97
//! with a message on stderr (and is recorded, so the test sees the extra call). Without a record
//! file the call number cannot persist and every call gets the first reply.
//!
//! Record line: `{"args","ghTokenPresent","ghTokenFingerprint","envKeys"}`. The value of `GH_TOKEN`
//! is never written anywhere; `ghTokenFingerprint` is its FNV-1a 64 bit hash (hex), so a test can
//! prove which token arrived without the token itself leaving the process.

use std::io::Write;
use std::time::Duration;

/// FNV-1a, 64 bit. Tests compute the same hash of the token they handed to the closer.
fn fingerprint(value: &str) -> String {
    let mut hash: u64 = 0xcbf2_9ce4_8422_2325;
    for byte in value.bytes() {
        hash ^= u64::from(byte);
        hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
    }
    format!("{hash:016x}")
}

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let record = std::env::var("FAKE_GH_RECORD")
        .ok()
        .filter(|v| !v.is_empty());

    let mut index = 0usize;
    if let Some(path) = &record {
        index = std::fs::read_to_string(path)
            .map(|t| t.lines().count())
            .unwrap_or(0);
        let token = std::env::var("GH_TOKEN").ok();
        let mut keys: Vec<String> = std::env::vars_os()
            .map(|(k, _)| k.to_string_lossy().into_owned())
            .collect();
        keys.sort();
        let line = serde_json::json!({
            "args": args,
            "ghTokenPresent": token.is_some(),
            "ghTokenFingerprint": token.as_deref().map(fingerprint),
            "envKeys": keys,
        });
        let mut file = std::fs::OpenOptions::new()
            .create(true)
            .append(true)
            .open(path)
            .expect("open FAKE_GH_RECORD");
        writeln!(file, "{line}").expect("write record");
    }

    let script: Vec<serde_json::Value> = match std::env::var("FAKE_GH_SCRIPT") {
        Ok(text) if !text.is_empty() => serde_json::from_str(&text).expect("FAKE_GH_SCRIPT json"),
        _ => Vec::new(),
    };
    let Some(reply) = script.get(index) else {
        eprintln!(
            "fake gh: unexpected call #{} (script has {} replies)",
            index + 1,
            script.len()
        );
        std::process::exit(97);
    };

    if let Some(ms) = reply["sleepMs"].as_u64() {
        std::thread::sleep(Duration::from_millis(ms));
    }
    let mut out = std::io::stdout();
    let _ = out.write_all(reply["stdout"].as_str().unwrap_or("").as_bytes());
    let _ = out.flush();
    let mut err = std::io::stderr();
    let _ = err.write_all(reply["stderr"].as_str().unwrap_or("").as_bytes());
    let _ = err.flush();
    std::process::exit(reply["exitCode"].as_i64().unwrap_or(0) as i32);
}
