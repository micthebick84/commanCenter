//! Test-only stand-in for the `docker` CLI (built only with `--features test-bins`).
//!
//! | variable             | effect                                                                 |
//! |----------------------|------------------------------------------------------------------------|
//! | `FAKE_DOCKER_SCRIPT` | JSON object: sub-command -> list of `{"exit","stdout","stderr","sleepMs"}` |
//! | `FAKE_DOCKER_RECORD` | file that gets one JSON line `{"args","cwd","envKeys"}` per call       |
//!
//! The sub-command is the first argument (`build`, `run`, `create`, `cp`, `start`, `rm`, `ps`,
//! `inspect`, `logs`, `update`, `stop`, `image`, `manifest`, ...). The Nth call of a sub-command
//! gets the Nth response of its list; the last response repeats. A sub-command without an entry
//! answers exit 0 with no output. The per-sub-command call counters live in
//! `<FAKE_DOCKER_RECORD>.state`, so separate processes advance them (without a record file the
//! counters do not persist and every call gets the first response).
//!
//! `sleepMs` delays the answer; `stdout` / `stderr` are printed as they are.
//!
//! A response may carry `byArg`, an object `ending -> response`: when the arguments joined with
//! one space end with a key, that response answers instead (for one sub-command asked in several
//! formats or about several containers). When several keys match, the longest ending wins (two
//! different endings of one string never have the same length). No match leaves the response.
//!
//! A `cp` response may also carry `cpText` (file content) or `cpBytes` (that many bytes of a
//! fixed pattern, byte i = `(i ^ (i >> 8)) & 0xff`): the file is written to the destination
//! (the 3rd argument) before the answer, like a successful `docker cp <container>:<path> <file>`.

use std::io::Write;
use std::time::Duration;

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let record = std::env::var("FAKE_DOCKER_RECORD")
        .ok()
        .filter(|v| !v.is_empty());
    let sub = args.first().cloned().unwrap_or_default();

    if let Some(path) = &record {
        let mut keys: Vec<String> = std::env::vars_os()
            .map(|(k, _)| k.to_string_lossy().into_owned())
            .collect();
        keys.sort();
        let line = serde_json::json!({
            "args": args,
            "cwd": std::env::current_dir().map(|p| p.to_string_lossy().into_owned()).unwrap_or_default(),
            "envKeys": keys,
        });
        let mut file = std::fs::OpenOptions::new()
            .create(true)
            .append(true)
            .open(path)
            .expect("open FAKE_DOCKER_RECORD");
        writeln!(file, "{line}").expect("write record");
    }

    let script: serde_json::Value = match std::env::var("FAKE_DOCKER_SCRIPT") {
        Ok(text) if !text.is_empty() => {
            serde_json::from_str(&text).expect("FAKE_DOCKER_SCRIPT json")
        }
        _ => serde_json::Value::Null,
    };

    // Call counter for this sub-command.
    let state_path = record.as_ref().map(|p| format!("{p}.state"));
    let mut counters: serde_json::Map<String, serde_json::Value> = state_path
        .as_ref()
        .and_then(|p| std::fs::read_to_string(p).ok())
        .and_then(|t| serde_json::from_str(&t).ok())
        .unwrap_or_default();
    let index = counters.get(&sub).and_then(|v| v.as_u64()).unwrap_or(0) as usize;
    counters.insert(sub.clone(), serde_json::Value::from(index as u64 + 1));
    if let Some(p) = &state_path {
        let _ = std::fs::write(p, serde_json::Value::Object(counters).to_string());
    }

    let mut response = script
        .get(&sub)
        .and_then(|list| list.as_array())
        .filter(|list| !list.is_empty())
        .map(|list| list[index.min(list.len() - 1)].clone())
        .unwrap_or(serde_json::Value::Null);
    let joined = args.join(" ");
    let chosen = response["byArg"].as_object().and_then(|by| {
        by.iter()
            .filter(|(ending, _)| joined.ends_with(ending.as_str()))
            .max_by_key(|(ending, _)| ending.len())
            .map(|(_, r)| r.clone())
    });
    if let Some(r) = chosen {
        response = r;
    }

    if let Some(ms) = response["sleepMs"].as_u64() {
        std::thread::sleep(Duration::from_millis(ms));
    }
    if sub == "cp" && args.len() >= 3 {
        write_cp_file(&args[2], &response);
    }
    let mut out = std::io::stdout();
    let _ = out.write_all(response["stdout"].as_str().unwrap_or("").as_bytes());
    let _ = out.flush();
    let mut err = std::io::stderr();
    let _ = err.write_all(response["stderr"].as_str().unwrap_or("").as_bytes());
    let _ = err.flush();
    std::process::exit(response["exit"].as_i64().unwrap_or(0) as i32);
}

/// Materialises the file a scripted `cp` hands out (nothing when the response has neither field).
fn write_cp_file(dest: &str, response: &serde_json::Value) {
    if let Some(text) = response["cpText"].as_str() {
        std::fs::write(dest, text).expect("write cp text");
    } else if let Some(n) = response["cpBytes"].as_u64() {
        let mut file =
            std::io::BufWriter::new(std::fs::File::create(dest).expect("create cp file"));
        let mut chunk = vec![0u8; 64 * 1024];
        let mut done = 0u64;
        while done < n {
            let len = (n - done).min(chunk.len() as u64) as usize;
            for (j, b) in chunk[..len].iter_mut().enumerate() {
                let i = done + j as u64;
                *b = ((i ^ (i >> 8)) & 0xff) as u8;
            }
            file.write_all(&chunk[..len]).expect("write cp bytes");
            done += len as u64;
        }
        file.flush().expect("flush cp file");
    }
}
