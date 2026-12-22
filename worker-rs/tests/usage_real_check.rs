//! Run by hand before the usage collection is given to this worker; skipped without the
//! environment variables (CI, normal test runs).
//!
//! `usage_events_of_a_frozen_copy`: collects a frozen copy of real Claude Code records and writes
//! what the API would have received, to be compared with the file Java's `ClaudeUsageRealCheck`
//! writes for the same copy:
//!
//! ```text
//! USAGE_CHECK_PROJECTS=<folder that holds the copy as "projects"> USAGE_CHECK_OUT=<file>
//! [USAGE_CHECK_ROOTS=<comma list, text only>] [USAGE_CHECK_MAX_MB=256]
//!   cargo test --release --locked --features test-bins --test usage_real_check -- --nocapture
//! ```
//!
//! `live_state_is_resumed_from`: with `USAGE_CHECK_STATE=<copy of the live state file>` and
//! `USAGE_CHECK_LIVE=<the real "projects" folder>` it only compares sizes and times.
//!
//! The output holds session ids: keep it on this PC and delete it afterwards.

mod common;

use common::TempDir;
use netis_worker_rs::api::ApiClient;
use netis_worker_rs::jobs::config::UsageConfig;
use netis_worker_rs::jobs::usage::state::{self, State};
use netis_worker_rs::jobs::usage::{Collector, RoundResult};
use serde::de::IgnoredAny;
use serde_json::{Value, json};
use std::collections::{BTreeMap, HashMap};
use std::fs;
use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant, UNIX_EPOCH};

fn env(name: &str) -> Option<String> {
    std::env::var(name).ok().filter(|v| !v.trim().is_empty())
}

/// The events of a batch as sent, one text each.
fn event_texts(body: &str) -> Vec<&str> {
    let key = "\"events\":[";
    let mut rest = &body[body.find(key).expect("events") + key.len()..];
    let mut out = Vec::new();
    while !rest.starts_with(']') {
        let mut values = serde_json::Deserializer::from_str(rest).into_iter::<IgnoredAny>();
        values.next().expect("an event").expect("event json");
        let end = values.byte_offset();
        out.push(&rest[..end]);
        rest = rest[end..].strip_prefix(',').unwrap_or(&rest[end..]);
    }
    out
}

/// The last event of each key, as sent, and the machine names seen.
#[derive(Default)]
struct Received {
    events: BTreeMap<String, String>,
    machines: BTreeMap<String, u64>,
}

/// Keeps no request (the shared fake server does), so that the memory seen is the collector's.
fn receiver(
    stop: Arc<AtomicBool>,
    seen: Arc<Mutex<Received>>,
) -> (String, std::thread::JoinHandle<()>) {
    let server = tiny_http::Server::http("127.0.0.1:0").expect("bind");
    let port = server.server_addr().to_ip().expect("ip").port();
    let thread = std::thread::spawn(move || {
        while !stop.load(Ordering::Relaxed) {
            let Ok(Some(mut req)) = server.recv_timeout(Duration::from_millis(20)) else {
                continue;
            };
            let mut body = String::new();
            req.as_reader().read_to_string(&mut body).expect("body");
            let texts = event_texts(&body);
            {
                let mut seen = seen.lock().unwrap();
                let head: Value = serde_json::from_str(&body).expect("batch");
                let machine = head["machine"].as_str().expect("machine").to_string();
                *seen.machines.entry(machine).or_default() += 1;
                for text in &texts {
                    let event: Value = serde_json::from_str(text).expect("event");
                    let key = event["eventKey"].as_str().expect("key").to_string();
                    seen.events.insert(key, (*text).to_string());
                }
            }
            let reply = json!({"received": texts.len(), "inserted": texts.len(), "updated": 0, "skipped": 0});
            let _ = req.respond(
                tiny_http::Response::from_string(reply.to_string()).with_header(
                    tiny_http::Header::from_bytes("Content-Type", "application/json").unwrap(),
                ),
            );
        }
    });
    (format!("http://127.0.0.1:{port}"), thread)
}

#[test]
fn usage_events_of_a_frozen_copy() {
    let (Some(config_dir), Some(out)) = (env("USAGE_CHECK_PROJECTS"), env("USAGE_CHECK_OUT"))
    else {
        return;
    };
    let max_mb: u64 =
        env("USAGE_CHECK_MAX_MB").map_or(256, |v| v.parse().expect("USAGE_CHECK_MAX_MB"));
    let roots: Vec<String> = env("USAGE_CHECK_ROOTS")
        .map(|v| v.split(',').map(|s| s.trim().to_string()).collect())
        .unwrap_or_default();
    let home = TempDir::new("usage-real-check");
    let stop = Arc::new(AtomicBool::new(false));
    let seen = Arc::new(Mutex::new(Received::default()));
    let (base_url, thread) = receiver(stop.clone(), seen.clone());
    let collector = Collector {
        cfg: UsageConfig {
            first_delay: Duration::ZERO,
            interval: Duration::from_secs(300),
            include_direct: true,
            symphony_roots: roots,
            count_from: time::macros::date!(2026 - 10 - 01),
            machine: Some("usage-check".to_string()),
            max_bytes_per_run: max_mb * 1024 * 1024,
            api_base_url: base_url.clone(),
            worktree_root: home.path().join("no-worktrees"),
        },
        home: home.path().to_path_buf(),
        env: HashMap::from([("CLAUDE_CONFIG_DIR".to_string(), config_dir)]),
        repos_dir: home.path().join("no-repos"),
        api: ApiClient::new(&base_url, "fake-api-key", "usage-check", &[]),
        hostname: "usage-check".to_string(),
    };

    let began = Instant::now();
    let mut total = RoundResult::default();
    let mut rounds = 0;
    loop {
        let r = collector.run_once().expect("round").expect("not skipped");
        assert!(r.sent, "the receiver refused a batch");
        rounds += 1;
        total.files = r.files;
        total.new_lines += r.new_lines;
        total.symphony += r.symphony;
        total.direct += r.direct;
        total.direct_dropped += r.direct_dropped;
        total.before_count_from += r.before_count_from;
        total.unreadable += r.unreadable;
        total.inserted += r.inserted;
        if !r.budget_hit {
            break;
        }
    }
    let took = began.elapsed();
    stop.store(true, Ordering::Relaxed);
    thread.join().expect("receiver");

    let seen = seen.lock().unwrap();
    let mut file = std::io::BufWriter::new(fs::File::create(&out).expect("USAGE_CHECK_OUT"));
    for text in seen.events.values() {
        writeln!(file, "{text}").unwrap();
    }
    writeln!(
        file,
        "TOTAL rounds={rounds} files={} newLines={} symphony={} direct={} directDropped={} \
         beforeCountFrom={} unreadable={} sentEvents={} keys={} machines={}",
        total.files,
        total.new_lines,
        total.symphony,
        total.direct,
        total.direct_dropped,
        total.before_count_from,
        total.unreadable,
        total.inserted,
        seen.events.len(),
        seen.machines.keys().cloned().collect::<Vec<_>>().join("|"),
    )
    .unwrap();
    file.flush().unwrap();
    println!(
        "usage check: {rounds} rounds, {} keys, {took:?}",
        seen.events.len()
    );
}

fn jsonl_below(dir: &Path, out: &mut Vec<PathBuf>) {
    for entry in fs::read_dir(dir).expect("folder") {
        let path = entry.expect("entry").path();
        if path.is_dir() {
            jsonl_below(&path, out);
        } else if path.extension().is_some_and(|e| e == "jsonl") {
            out.push(path);
        }
    }
}

/// Only reads: which of the live files the Rust worker would leave alone, read on, or read again
/// from the start when it takes over Java's state file.
#[test]
fn live_state_is_resumed_from() {
    let (Some(state_copy), Some(live)) = (env("USAGE_CHECK_STATE"), env("USAGE_CHECK_LIVE")) else {
        return;
    };
    let state = State::load(Path::new(&state_copy));
    assert!(
        !state.files.is_empty(),
        "no marks in the copy of the state file"
    );
    let mut files = Vec::new();
    jsonl_below(Path::new(&live), &mut files);
    let (mut same, mut on, mut again, mut new, mut bytes) = (0, 0, 0, 0, 0);
    for file in &files {
        let meta = fs::metadata(file).expect("metadata");
        let at = meta.modified().unwrap().duration_since(UNIX_EPOCH).unwrap();
        let (size, mtime) = (meta.len(), at.as_millis() as i64);
        let mark = state.files.get(&file.to_string_lossy().into_owned());
        let start = state::start_offset(mark, size, mtime);
        match mark {
            None => new += 1,
            _ if state::unchanged(mark, size, mtime) => {
                same += 1;
                continue;
            }
            Some(_) if start == 0 => again += 1,
            Some(_) => on += 1,
        }
        bytes += size - start;
    }
    println!(
        "usage state: 표시 {} · 파일 {} — 바뀌지 않음 {same} / 이어 읽기 {on} / 새 파일 {new} / 처음부터 {again} · 읽을 양 {} KB",
        state.files.len(),
        files.len(),
        bytes / 1024
    );
}
