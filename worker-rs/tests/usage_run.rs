//! One round of the usage collector against the rounds Java ran
//! (`contract/cases/job-usage-run.json`, `job-summaries.json`). Temp folders and an in-process
//! fake API only: never the real `~/.claude`, `~/netis-maker` or API.

mod common;

use common::TempDir;
use common::http::FakeServer;
use netis_worker_rs::api::ApiClient;
use netis_worker_rs::jobs::config::UsageConfig;
use netis_worker_rs::jobs::usage::line::{ParsedLine, parse};
use netis_worker_rs::jobs::usage::{Collector, RoundResult, summary};
use serde_json::{Value, json};
use std::collections::{BTreeMap, HashMap};
use std::fs;
use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::time::{Duration, UNIX_EPOCH};

const STATE: &str = "claude-usage-collector.state.json";
const LOCK: &str = "claude-usage-collector.lock";

fn cases(name: &str) -> Vec<Value> {
    let path = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("contract/cases")
        .join(name);
    serde_json::from_str(&fs::read_to_string(path).expect("case file")).expect("case json")
}

/// A fake API answering the n-th batch with `replies[n]` (the last one when there are more).
struct Api {
    server: FakeServer,
    replies: Arc<Mutex<(Vec<Value>, usize)>>,
}

impl Api {
    fn new() -> Api {
        let replies = Arc::new(Mutex::new((vec![ok()], 0)));
        let shared = replies.clone();
        let server = FakeServer::start(move |r| {
            let mut guard = shared.lock().unwrap();
            let (list, next) = &mut *guard;
            let reply = list[(*next).min(list.len() - 1)].clone();
            *next += 1;
            let sent: Value = serde_json::from_str(&r.body).unwrap();
            let body = json!({
                "received": sent["events"].as_array().unwrap().len(),
                "inserted": reply["inserted"], "updated": reply["updated"],
                "skipped": reply["skipped"],
            });
            (reply["status"].as_u64().unwrap() as u16, body.to_string())
        });
        Api { server, replies }
    }

    fn answer(&self, replies: Vec<Value>) {
        *self.replies.lock().unwrap() = (replies, 0);
    }

    fn batches(&self) -> Vec<Value> {
        self.server
            .requests()
            .iter()
            .map(|r| {
                assert_eq!(r.url, "/worker/usage/claude-code-events");
                serde_json::from_str(&r.body).unwrap()
            })
            .collect()
    }
}

fn ok() -> Value {
    status(200)
}

fn status(code: u16) -> Value {
    json!({"status": code, "inserted": 5, "updated": 3, "skipped": 2})
}

fn config(include_direct: bool) -> UsageConfig {
    UsageConfig {
        first_delay: Duration::from_secs(60),
        interval: Duration::from_secs(300),
        include_direct,
        symphony_roots: vec!["C:/fake/extra".to_string()],
        count_from: time::macros::date!(2026 - 10 - 01),
        machine: Some("pc-test".to_string()),
        max_bytes_per_run: 256 * 1024 * 1024,
        api_base_url: String::new(),
        worktree_root: PathBuf::from("C:/fake/wt"),
    }
}

fn collector(cfg: UsageConfig, home: &Path, api: &Api) -> Collector {
    Collector {
        cfg,
        home: home.to_path_buf(),
        env: HashMap::new(),
        repos_dir: PathBuf::from("C:/fake/netis/repos"),
        api: ApiClient::new(&api.server.base_url, "fake-api-key", "w-1", &[]),
        hostname: "host-x".to_string(),
    }
}

fn run(c: &Collector) -> RoundResult {
    c.run_once().expect("round").expect("not skipped")
}

fn projects(home: &Path) -> PathBuf {
    let dir = home.join(".claude").join("projects");
    fs::create_dir_all(&dir).unwrap();
    dir
}

fn state_file(home: &Path) -> PathBuf {
    home.join("netis-maker").join(STATE)
}

/// The keys of the state file (none when there is no file).
fn state_keys(home: &Path) -> Vec<String> {
    let Ok(text) = fs::read_to_string(state_file(home)) else {
        return Vec::new();
    };
    let root: Value = serde_json::from_str(&text).unwrap();
    let mut keys: Vec<String> = root["files"].as_object().unwrap().keys().cloned().collect();
    keys.sort();
    keys
}

/// One assistant line of a Symphony task folder.
fn event(id: &str) -> String {
    format!(
        "{{\"type\":\"assistant\",\"timestamp\":\"2026-11-01T00:00:00Z\",\
         \"cwd\":\"C:/fake/wt/acme/widgets/task-1\",\
         \"message\":{{\"id\":\"{id}\",\"model\":\"m\",\
         \"usage\":{{\"input_tokens\":1,\"output_tokens\":1}}}}}}\n"
    )
}

fn keys_of(batch: &Value) -> Vec<String> {
    batch["events"]
        .as_array()
        .unwrap()
        .iter()
        .map(|e| e["eventKey"].as_str().unwrap().to_string())
        .collect()
}

fn append(file: &Path, text: &str) {
    let mut out = fs::OpenOptions::new()
        .create(true)
        .append(true)
        .open(file)
        .unwrap();
    out.write_all(text.as_bytes()).unwrap();
}

// ---------- golden rounds ----------

fn expand(parts: &Value) -> Vec<u8> {
    let mut out = String::new();
    for p in parts.as_array().unwrap() {
        if let Some(text) = p["text"].as_str() {
            out.push_str(text);
        } else if let Some(d) = p.get("pad") {
            out.push_str(d["prefix"].as_str().unwrap());
            out.push_str(
                &d["char"]
                    .as_str()
                    .unwrap()
                    .repeat(d["count"].as_u64().unwrap() as usize),
            );
            out.push_str(d["suffix"].as_str().unwrap());
        } else {
            let d = &p["repeat"];
            for i in 0..d["count"].as_u64().unwrap() {
                out.push_str(
                    &d["template"]
                        .as_str()
                        .unwrap()
                        .replace("{i}", &i.to_string()),
                );
            }
        }
    }
    out.into_bytes()
}

fn apply(projects: &Path, write: &Value) {
    let file = write["path"]
        .as_str()
        .unwrap()
        .split('/')
        .fold(projects.to_path_buf(), |dir, name| dir.join(name));
    if write.get("delete").is_some() {
        fs::remove_file(file).unwrap();
        return;
    }
    fs::create_dir_all(file.parent().unwrap()).unwrap();
    if let Some(parts) = write.get("content") {
        fs::write(&file, expand(parts)).unwrap();
    }
    if let Some(parts) = write.get("append") {
        append(&file, std::str::from_utf8(&expand(parts)).unwrap());
    }
    let nanos = write["mtimeNanos"].as_u64().unwrap();
    fs::OpenOptions::new()
        .write(true)
        .open(&file)
        .unwrap()
        .set_modified(UNIX_EPOCH + Duration::from_nanos(nanos))
        .unwrap();
}

fn result_json(r: &RoundResult) -> Value {
    json!({
        "skipped": false, "files": r.files, "newLines": r.new_lines, "symphony": r.symphony,
        "direct": r.direct, "directDropped": r.direct_dropped,
        "beforeCountFrom": r.before_count_from, "unreadable": r.unreadable,
        "budgetHit": r.budget_hit, "sent": r.sent, "inserted": r.inserted, "updated": r.updated,
        "rejected": r.rejected,
    })
}

fn summarized(batch: &Value) -> Value {
    let events = batch["events"].as_array().unwrap();
    json!({
        "machine": batch["machine"], "unreadableLines": batch["unreadableLines"],
        "size": events.len(), "first": events.first(), "last": events.last(),
    })
}

/// The state file with its keys turned into the case file's `{projects}/…`.
fn recorded_state(home: &Path, projects: &Path) -> Value {
    let Ok(text) = fs::read_to_string(state_file(home)) else {
        return Value::Null;
    };
    let mut root: Value = serde_json::from_str(&text).unwrap();
    let prefix = projects.to_str().unwrap();
    let files: BTreeMap<String, Value> = root["files"]
        .as_object()
        .unwrap()
        .iter()
        .map(|(key, mark)| {
            let rest = key.strip_prefix(prefix).expect("key under projects");
            (
                format!("{{projects}}{}", rest.replace('\\', "/")),
                mark.clone(),
            )
        })
        .collect();
    root["files"] = json!(files);
    root
}

/// Equal JSON, numbers compared by value (the case file may read `1.7934912E+9`).
fn assert_same(got: &Value, want: &Value, at: &str) {
    match (got, want) {
        (Value::Number(a), Value::Number(b)) => assert_eq!(a.as_f64(), b.as_f64(), "{at}"),
        (Value::Array(a), Value::Array(b)) => {
            assert_eq!(a.len(), b.len(), "length at {at}");
            for (i, (a, b)) in a.iter().zip(b).enumerate() {
                assert_same(a, b, &format!("{at}[{i}]"));
            }
        }
        (Value::Object(a), Value::Object(b)) => {
            assert_eq!(
                a.keys().collect::<Vec<_>>(),
                b.keys().collect::<Vec<_>>(),
                "keys at {at}"
            );
            for (key, a) in a {
                assert_same(a, &b[key], &format!("{at}.{key}"));
            }
        }
        _ => assert_eq!(got, want, "{at}"),
    }
}

#[test]
fn run_cases_match_java() {
    let all = cases("job-usage-run.json");
    assert_eq!(all.len(), 22, "case count");
    for case in &all {
        let name = case["name"].as_str().unwrap();
        let input = &case["in"];
        let home = TempDir::new("usage-run");
        let api = Api::new();
        match input["op"].as_str().unwrap() {
            "machine" => {
                // the config layer reads a blank value as unset
                let configured = input["configured"]
                    .as_str()
                    .filter(|s| !s.trim().is_empty());
                let mut cfg = config(false);
                cfg.machine = configured.map(str::to_string);
                run(&collector(cfg, home.path(), &api));
                let want = case["out"]
                    .as_str()
                    .unwrap()
                    .replace("{hostname}", "host-x");
                assert_eq!(api.batches()[0]["machine"], json!(want), "{name}");
            }
            "run" => {
                let c = &input["config"];
                let mut cfg = config(c["includeDirect"].as_bool().unwrap());
                cfg.symphony_roots = c["symphonyRoots"]
                    .as_array()
                    .unwrap()
                    .iter()
                    .map(|r| r.as_str().unwrap().to_string())
                    .collect();
                assert_eq!(c["countFrom"], "2026-10-01", "{name}");
                cfg.machine = Some(c["machine"].as_str().unwrap().to_string());
                cfg.max_bytes_per_run = c["maxMbPerRun"].as_u64().unwrap() * 1024 * 1024;
                cfg.worktree_root = PathBuf::from(c["worktreeRoot"].as_str().unwrap());
                let projects = projects(home.path());
                let mut col = collector(cfg, home.path(), &api);
                col.repos_dir = PathBuf::from(c["reposDir"].as_str().unwrap());

                let rounds = input["rounds"].as_array().unwrap();
                let wants = case["out"]["rounds"].as_array().unwrap();
                assert_eq!(rounds.len(), wants.len(), "{name}");
                let mut seen = 0;
                for (i, (round, want)) in rounds.iter().zip(wants).enumerate() {
                    let at = format!("{name} round {i}");
                    for write in round["writes"].as_array().unwrap() {
                        apply(&projects, write);
                    }
                    api.answer(match round.get("replies") {
                        Some(list) => list.as_array().unwrap().clone(),
                        None => vec![round["reply"].clone()],
                    });
                    let result = run(&col);
                    let batches = api.batches().split_off(seen);
                    seen += batches.len();
                    let large = batches
                        .iter()
                        .any(|b| b["events"].as_array().unwrap().len() > 100);
                    let batches: Vec<Value> = if large {
                        batches.iter().map(summarized).collect()
                    } else {
                        batches
                    };
                    assert_same(&result_json(&result), &want["result"], &at);
                    assert_same(&json!(batches), &want["batches"], &at);
                    assert_same(&recorded_state(home.path(), &projects), &want["state"], &at);
                }
            }
            other => panic!("unknown op {other} in {name}"),
        }
    }
}

#[test]
fn summary_lines_match_java() {
    let mut checked = 0;
    for case in cases("job-summaries.json") {
        let i = &case["in"];
        if i["op"] != "usageSummary" {
            continue;
        }
        let n = |key: &str| i[key].as_u64().unwrap();
        let result = RoundResult {
            files: n("files") as usize,
            new_lines: n("newLines"),
            symphony: n("symphony") as u32,
            direct: n("direct") as u32,
            direct_dropped: n("directDropped") as u32,
            before_count_from: n("beforeCountFrom") as u32,
            unreadable: n("unreadable") as u32,
            budget_hit: i["budgetHit"].as_bool().unwrap(),
            sent: true,
            inserted: n("inserted") as i64,
            updated: n("updated") as i64,
            rejected: n("rejected") as i64,
        };
        assert_eq!(
            summary(&result, n("maxMbPerRun")),
            case["out"].as_str().unwrap(),
            "{}",
            case["name"]
        );
        checked += 1;
    }
    assert_eq!(checked, 2);
}

// ---------- the rest of the round ----------

#[test]
fn failed_rounds_keep_the_position_and_the_next_success_sends_everything() {
    let home = TempDir::new("usage-fail");
    let file = projects(home.path()).join("a.jsonl");
    let api = Api::new();
    let c = collector(config(false), home.path(), &api);
    append(&file, &event("one"));
    api.answer(vec![status(500)]);
    assert!(!run(&c).sent);
    assert!(!state_file(home.path()).exists());
    api.answer(vec![status(500)]);
    assert!(!run(&c).sent);
    assert!(!state_file(home.path()).exists());
    append(&file, &event("two"));
    api.answer(vec![ok()]);
    assert!(run(&c).sent);
    assert!(state_file(home.path()).exists());
    let batches = api.batches();
    assert_eq!(batches.len(), 3);
    assert_eq!(keys_of(&batches[0]), ["one"]);
    assert_eq!(keys_of(&batches[2]), ["one", "two"]);
    assert_eq!(batches[2]["events"][0], batches[0]["events"][0]);
}

#[test]
fn a_state_that_cannot_be_saved_fails_the_round() {
    let home = TempDir::new("usage-save");
    append(&projects(home.path()).join("a.jsonl"), &event("one"));
    // a folder where the state file belongs
    fs::create_dir_all(state_file(home.path()).join("in-the-way")).unwrap();
    let api = Api::new();
    let c = collector(config(false), home.path(), &api);
    assert!(c.run_once().is_err());
    assert!(c.run_once().is_err());
    let batches = api.batches();
    assert_eq!(batches.len(), 2);
    assert_eq!(keys_of(&batches[1]), ["one"]);
}

#[test]
fn files_go_in_the_order_of_the_whole_path_text() {
    let home = TempDir::new("usage-order");
    let root = projects(home.path());
    // by whole text: "a-b\x" before "a\x" ('-' < '\'), and on Windows "Z" after "a"
    for (dir, id) in [("a", "plain"), ("a-b", "dashed"), ("Z", "zed")] {
        fs::create_dir_all(root.join(dir)).unwrap();
        append(&root.join(dir).join("x.jsonl"), &event(id));
    }
    let api = Api::new();
    run(&collector(config(false), home.path(), &api));
    let want = if cfg!(windows) {
        ["dashed", "plain", "zed"]
    } else {
        // Java on Unix compares bytes: 'Z' < 'a', '-' < '/'
        ["zed", "dashed", "plain"]
    };
    assert_eq!(keys_of(&api.batches()[0]), want);
}

#[cfg(windows)]
#[test]
fn state_keys_use_backslashes_on_windows() {
    let home = TempDir::new("usage-keys");
    let claude = home.path().join("elsewhere").join(".claude");
    fs::create_dir_all(claude.join("projects").join("p")).unwrap();
    append(
        &claude.join("projects").join("p").join("A.jsonl"),
        &event("k"),
    );
    let api = Api::new();
    let mut c = collector(config(false), home.path(), &api);
    // forward slashes, a doubled and a trailing one, as an operator might write it
    let configured = claude.to_str().unwrap().replace('\\', "/");
    let configured = configured.replace("/elsewhere/", "/elsewhere//") + "/";
    c.env.insert("CLAUDE_CONFIG_DIR".to_string(), configured);
    run(&c);
    let want = format!("{}\\projects\\p\\A.jsonl", claude.to_str().unwrap());
    assert!(!want.contains('/'), "{want}");
    assert_eq!(state_keys(home.path()), [want]);
}

#[test]
fn a_held_lock_skips_the_round() {
    let home = TempDir::new("usage-lock");
    append(&projects(home.path()).join("a.jsonl"), &event("one"));
    let base = home.path().join("netis-maker");
    fs::create_dir_all(&base).unwrap();
    let held = fs::File::create(base.join(LOCK)).unwrap();
    held.lock().unwrap();
    let api = Api::new();
    let c = collector(config(false), home.path(), &api);
    assert!(c.run_once().expect("no error").is_none());
    assert!(api.batches().is_empty());
    assert!(!state_file(home.path()).exists());
    held.unlock().unwrap();
    assert!(run(&c).sent);
}

#[cfg(windows)]
fn make_dir_link(link: &Path, target: &Path) {
    let out = std::process::Command::new("cmd")
        .args(["/c", "mklink", "/J"])
        .arg(link)
        .arg(target)
        .output()
        .expect("run mklink");
    assert!(out.status.success(), "mklink /J failed");
}

#[cfg(unix)]
fn make_dir_link(link: &Path, target: &Path) {
    std::os::unix::fs::symlink(target, link).unwrap();
}

#[test]
fn links_are_not_followed() {
    let home = TempDir::new("usage-link");
    let outside = TempDir::new("usage-outside");
    append(&outside.path().join("out.jsonl"), &event("outside"));
    let root = projects(home.path());
    append(&root.join("in.jsonl"), &event("inside"));
    make_dir_link(&root.join("linked"), outside.path());
    #[cfg(unix)]
    std::os::unix::fs::symlink(outside.path().join("out.jsonl"), root.join("file.jsonl")).unwrap();
    let api = Api::new();
    let r = run(&collector(config(false), home.path(), &api));
    assert_eq!(r.files, 1);
    assert_eq!(keys_of(&api.batches()[0]), ["inside"]);
}

/// A moved `projects` folder behind a link is still read, as Java's `isDirectory` follows it;
/// reading nothing there would drop every resume mark.
#[cfg(windows)]
#[test]
fn a_linked_projects_folder_is_read() {
    let home = TempDir::new("usage-root-link");
    let moved = TempDir::new("usage-moved");
    append(&moved.path().join("a.jsonl"), &event("moved"));
    fs::create_dir_all(home.path().join(".claude")).unwrap();
    make_dir_link(&home.path().join(".claude").join("projects"), moved.path());
    let api = Api::new();
    let r = run(&collector(config(false), home.path(), &api));
    assert_eq!(r.files, 1);
    assert_eq!(keys_of(&api.batches()[0]), ["moved"]);
}

#[test]
fn a_file_that_disappears_is_dropped_from_the_state() {
    let home = TempDir::new("usage-gone");
    let root = projects(home.path());
    append(&root.join("a.jsonl"), &event("one"));
    append(&root.join("b.jsonl"), &event("two"));
    let api = Api::new();
    let c = collector(config(false), home.path(), &api);
    run(&c);
    assert_eq!(state_keys(home.path()).len(), 2);
    fs::remove_file(root.join("b.jsonl")).unwrap();
    assert_eq!(run(&c).files, 1);
    let keys = state_keys(home.path());
    assert_eq!(keys.len(), 1);
    assert!(keys[0].ends_with("a.jsonl"), "{keys:?}");
}

/// Another process holds the file without sharing: it is skipped and its mark kept.
#[cfg(windows)]
#[test]
fn an_unreadable_file_keeps_its_previous_mark() {
    use std::os::windows::fs::OpenOptionsExt;
    let home = TempDir::new("usage-busy");
    let file = projects(home.path()).join("a.jsonl");
    append(&file, &event("one"));
    let api = Api::new();
    let c = collector(config(false), home.path(), &api);
    run(&c);
    let before = fs::read_to_string(state_file(home.path())).unwrap();
    append(&file, &event("two"));
    let held = fs::OpenOptions::new()
        .read(true)
        .share_mode(0)
        .open(&file)
        .unwrap();
    let r = run(&c);
    assert_eq!((r.files, r.new_lines, r.sent), (1, 0, true));
    assert_eq!(fs::read_to_string(state_file(home.path())).unwrap(), before);
    drop(held);
    run(&c);
    assert_eq!(keys_of(api.batches().last().unwrap()), ["two"]);
}

#[test]
fn machine_is_unknown_without_a_host_name() {
    let home = TempDir::new("usage-machine");
    let api = Api::new();
    let mut cfg = config(false);
    cfg.machine = None;
    let mut c = collector(cfg, home.path(), &api);
    c.hostname = String::new();
    run(&c);
    assert_eq!(api.batches()[0]["machine"], "unknown");
}

#[test]
fn nothing_private_leaves() {
    let home = TempDir::new("usage-private-marker");
    let root = projects(home.path()).join("folder-marker");
    fs::create_dir_all(&root).unwrap();
    let line = "{\"type\":\"assistant\",\"timestamp\":\"2026-11-01T00:00:00Z\",\
                \"cwd\":\"C:/fake/wt/cwd-marker\",\
                \"message\":{\"id\":\"p\",\"content\":[{\"type\":\"tool_use\",\
                \"input\":{\"command\":\"content-marker\"}}],\
                \"usage\":{\"input_tokens\":1}}}\n";
    append(&root.join("file-marker.jsonl"), line);
    let api = Api::new();
    run(&collector(config(false), home.path(), &api));
    let requests = api.server.requests();
    assert_eq!(keys_of(&api.batches()[0]), ["p"]);
    for private in [
        "cwd",
        "content",
        "folder-marker",
        "file-marker",
        "usage-private-marker",
        "C:/fake",
        ".claude",
    ] {
        assert!(!requests[0].body.contains(private), "{private}");
    }
}

#[test]
fn a_parsed_line_never_prints_its_cwd() {
    let ParsedLine::Event(line) = parse(event("k").trim_end().as_bytes()) else {
        panic!("an event line");
    };
    assert!(line.cwd.is_some());
    let shown = format!("{line:?}");
    assert!(shown.contains("event_key"), "{shown}");
    assert!(!shown.contains("acme"), "{shown}");
}
