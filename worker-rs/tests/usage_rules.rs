//! The pure rules of the usage collector against the cases the Java classes wrote
//! (`contract/cases/job-usage-{line,paths,tail,state}.json`, `job-offset-datetime.json`).

use netis_worker_rs::javatime::{epoch_decimal, parse_offset_date_time};
use netis_worker_rs::jobs::usage::line::{ParsedLine, parse};
use netis_worker_rs::jobs::usage::paths::{Category, classify, normalize, roots};
use netis_worker_rs::jobs::usage::state::{self, FileMark, State, start_offset, unchanged};
use netis_worker_rs::jobs::usage::tail;
use serde_json::{Value, json};
use std::fs;
use std::path::PathBuf;

fn cases(name: &str, count: usize) -> Vec<Value> {
    let path = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("contract/cases")
        .join(name);
    let text = fs::read_to_string(path).expect("case file");
    let all: Vec<Value> = serde_json::from_str(&text).expect("case json");
    assert_eq!(all.len(), count, "case count of {name}");
    all
}

/// An empty folder under the build's temp dir; tests never touch live folders.
fn temp_dir(name: &str) -> PathBuf {
    let dir = PathBuf::from(env!("CARGO_TARGET_TMPDIR"))
        .join(format!("usage_rules-{}-{name}", std::process::id()));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).unwrap();
    dir
}

fn base64(s: &str) -> Vec<u8> {
    const ABC: &[u8] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let (mut out, mut acc, mut bits) = (Vec::new(), 0u32, 0);
    for c in s.bytes().take_while(|c| *c != b'=') {
        acc = (acc << 6) | ABC.iter().position(|a| *a == c).expect("base64") as u32;
        bits += 6;
        if bits >= 8 {
            bits -= 8;
            out.push((acc >> bits) as u8);
        }
    }
    out
}

#[test]
fn line_cases_match_java() {
    for c in cases("job-usage-line.json", 77) {
        let name = c["name"].as_str().unwrap();
        let got = match parse(&base64(c["in"]["base64"].as_str().unwrap())) {
            ParsedLine::Skip => json!({"kind": "SKIP"}),
            ParsedLine::Unreadable => json!({"kind": "UNREADABLE"}),
            ParsedLine::Event(l) => json!({"kind": "EVENT", "line": {
                "eventKey": l.event_key,
                "occurredAt": {"epochSecond": l.occurred_at.unix_timestamp(), "nano": l.occurred_at.nanosecond()},
                "cwd": l.cwd, "model": l.model, "speed": l.speed, "serviceTier": l.service_tier,
                "entrypoint": l.entrypoint, "sessionId": l.session_id, "sidechain": l.sidechain,
                "input": l.input, "output": l.output, "cacheWrite5m": l.cache_write_5m,
                "cacheWrite1h": l.cache_write_1h, "cacheRead": l.cache_read,
            }}),
        };
        assert_eq!(got, c["out"], "{name}");
    }
}

#[test]
fn path_cases_match_java() {
    for c in cases("job-usage-paths.json", 45) {
        let name = c["name"].as_str().unwrap();
        let i = &c["in"];
        // A Java null (path, home, configured entry, configured list) is the empty string / list
        // here: Java gives the same answer for both.
        let got = match i["op"].as_str().unwrap() {
            "normalize" => json!(normalize(i["path"].as_str().unwrap_or(""))),
            "roots" => {
                let configured: Vec<String> = i["configured"]
                    .as_array()
                    .map(|a| {
                        a.iter()
                            .map(|v| v.as_str().unwrap_or("").to_string())
                            .collect()
                    })
                    .unwrap_or_default();
                let r = roots(
                    i["worktreeRoot"].as_str(),
                    i["reposDir"].as_str(),
                    i["home"].as_str().unwrap_or(""),
                    &configured,
                );
                json!({"accepted": r.accepted, "ignored": r.ignored})
            }
            "classify" => {
                let accepted: Vec<String> = serde_json::from_value(i["roots"].clone()).unwrap();
                json!(match classify(i["cwd"].as_str(), &accepted) {
                    Category::Symphony => "SYMPHONY",
                    Category::Direct => "DIRECT",
                })
            }
            op => panic!("unknown op {op}"),
        };
        assert_eq!(got, c["out"], "{name}");
    }
}

#[test]
fn tail_cases_match_java() {
    let dir = temp_dir("tail");
    for (n, c) in cases("job-usage-tail.json", 16).into_iter().enumerate() {
        let name = c["name"].as_str().unwrap();
        let file = dir.join(format!("{n}.jsonl"));
        fs::write(&file, c["in"]["content"].as_str().unwrap()).unwrap();
        let mut lines = Vec::new();
        let next = tail::read(
            &file,
            c["in"]["offset"].as_u64().unwrap(),
            c["in"]["budget"].as_u64().unwrap(),
            &mut |l| lines.push(String::from_utf8(l.to_vec()).unwrap()),
        )
        .unwrap();
        assert_eq!(
            json!({"lines": lines, "nextOffset": next}),
            c["out"],
            "{name}"
        );
    }
}

fn mark(v: &Value) -> Option<FileMark> {
    (!v.is_null()).then(|| FileMark {
        offset: v["offset"].as_u64().unwrap(),
        size: v["size"].as_u64().unwrap(),
        mtime_millis: v["mtimeMillis"].as_i64().unwrap(),
    })
}

#[test]
fn state_cases_match_java() {
    let dir = temp_dir("state");
    for (n, c) in cases("job-usage-state.json", 33).into_iter().enumerate() {
        let name = c["name"].as_str().unwrap();
        let i = &c["in"];
        let got = match i["op"].as_str().unwrap() {
            "marks" => {
                let prev = mark(&i["prev"]);
                let size = i["size"].as_u64().unwrap();
                let mtime = i["mtimeMillis"].as_i64().unwrap();
                json!({
                    "unchanged": unchanged(prev.as_ref(), size, mtime),
                    "startOffset": start_offset(prev.as_ref(), size, mtime),
                })
            }
            "load" => {
                let text = i["text"].as_str().unwrap();
                let file = dir.join(format!("{n}.json"));
                fs::write(&file, text).unwrap();
                let loaded = State::load(&file);
                let files: serde_json::Map<String, Value> = loaded
                    .files
                    .iter()
                    .map(|(k, m)| {
                        let m = json!({"offset": m.offset, "size": m.size, "mtimeMillis": m.mtime_millis});
                        (k.clone(), m)
                    })
                    .collect();
                // Java `fresh()`: the file was rejected.
                json!({"fresh": state::parse(text.as_bytes()).is_none(), "files": files})
            }
            op => panic!("unknown op {op}"),
        };
        assert_eq!(got, c["out"], "{name}");
    }
    assert!(State::load(&dir.join("absent.json")).files.is_empty());
}

#[test]
fn offset_date_time_cases_match_java() {
    for c in cases("job-offset-datetime.json", 31) {
        let name = c["name"].as_str().unwrap();
        let got = parse_offset_date_time(c["in"]["text"].as_str().unwrap());
        if c["out"].get("error").is_some() {
            assert_eq!(got, None, "{name}");
        } else {
            let at = got.unwrap_or_else(|| panic!("{name} did not parse"));
            let got = json!({"epochSecond": at.unix_timestamp(), "nano": at.nanosecond()});
            assert_eq!(got, c["out"], "{name}");
        }
    }
}

#[test]
fn epoch_decimal_has_nine_digits() {
    let at = time::OffsetDateTime::from_unix_timestamp_nanos(1_796_000_523_456_000_000).unwrap();
    assert_eq!(epoch_decimal(at).get(), "1796000523.456000000");
    let whole = parse_offset_date_time("1970-01-01T00:00:07Z").unwrap();
    assert_eq!(epoch_decimal(whole).get(), "7.000000000");
    // Jackson joins the floored seconds and the nanos as text, also before 1970
    let before = parse_offset_date_time("1969-12-31T23:59:59.5Z").unwrap();
    assert_eq!(epoch_decimal(before).get(), "-1.500000000");
}

// Not pinned by a Java case: a half surrogate in a decoded value becomes one U+FFFD.
#[test]
fn lone_surrogate_in_a_decoded_value_is_replaced() {
    let line = br#"{"type":"assistant","timestamp":"2026-11-01T00:00:00Z","cwd":"\udc00x","message":{"id":"a\ud83d","usage":{}}}"#;
    let ParsedLine::Event(l) = parse(line) else {
        panic!("not an event");
    };
    assert_eq!(l.event_key, "a\u{fffd}");
    assert_eq!(l.cwd.as_deref(), Some("\u{fffd}x"));
}

#[test]
fn tail_joins_a_line_across_read_buffers() {
    let file = temp_dir("join").join("a.jsonl");
    let long = "x".repeat((1 << 20) + 7);
    fs::write(&file, format!("{long}\r\nshort\n")).unwrap();
    let mut lines = Vec::new();
    let next = tail::read(&file, 0, u64::MAX, &mut |l| lines.push(l.to_vec())).unwrap();
    assert_eq!(lines, [long.as_bytes().to_vec(), b"short".to_vec()]);
    assert_eq!(next, long.len() as u64 + 2 + 6);
}

#[test]
fn state_written_here_equals_the_java_readable_case() {
    let all = cases("job-usage-state.json", 33);
    let case = all
        .iter()
        .find(|c| c["name"] == "written-by-rust")
        .expect("written-by-rust case");
    let mut written = State::default();
    for (path, m) in case["out"]["files"].as_object().unwrap() {
        written.files.insert(path.clone(), mark(m).unwrap());
    }
    let file = temp_dir("written").join("state.json");
    written.save_atomically(&file).unwrap();
    let ours: Value = serde_json::from_slice(&fs::read(&file).unwrap()).unwrap();
    let java: Value = serde_json::from_str(case["in"]["text"].as_str().unwrap()).unwrap();
    assert_eq!(ours, java);
}

#[test]
fn state_save_replaces_the_old_file_and_leaves_no_temp() {
    let dir = temp_dir("replace").join("not-there-yet");
    let file = dir.join("state.json");
    let mut s = State::default();
    let first = FileMark {
        offset: 1,
        size: 2,
        mtime_millis: 3,
    };
    s.files.insert("a".into(), first);
    s.save_atomically(&file).unwrap();
    s.files.clear();
    s.files.insert("b".into(), first);
    s.save_atomically(&file).unwrap();
    assert_eq!(State::load(&file), s);
    let left: Vec<_> = fs::read_dir(&dir)
        .unwrap()
        .map(|e| e.unwrap().file_name())
        .collect();
    assert_eq!(left, ["state.json"]);
}
