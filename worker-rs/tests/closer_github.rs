//! GitHub closer (merge, branch delete, retarget through the `gh` CLI) against the scripted
//! `fake-gh` helper (never a real `gh`, never GitHub).
//!
//! The replay test serves the Java `GitHubPrCloser` cases (`contract/cases/gh-commands.json`,
//! written by `WorkerRsCloseRequestCasesTest`): each case scripts what `gh` answers per call, and
//! lists the argument lists Java passed to `gh` (without the leading `gh`), the sleeps and the
//! outcome. Outcome mapping for Rust:
//! - `refused` -> `CloseError::Refused(msg)`, `error` -> `CloseError::Other(msg)` where the Java
//!   text is `"<JavaExceptionSimpleName>: <msg>"` and only `<msg>` is compared;
//! - rulings F6/F7: Rust masks URL credentials and bare tokens in every message before cutting,
//!   so the expected text is compared through `mask::mask_note`. The `*-bare-token-is-not-masked-by-java`
//!   cases record Java leaving such a token in place; Rust must not.
//!
//! `GH_TOKEN` (Java: set from `GITHUB_PAT` when present) is proved through the fake, which records
//! whether the variable arrived and a hash of its value, never the value.

mod common;

use common::TempDir;
use netis_worker_rs::closer::{CloseError, Closer, GitHubCloser, closer_for};
use netis_worker_rs::mask::mask_note;
use netis_worker_rs::repo::RepoRef;
use serde_json::{Value, json};
use std::cell::RefCell;
use std::fs;
use std::path::{Path, PathBuf};
use std::rc::Rc;
use std::time::Duration;

/// Fake PAT: no known prefix and too short for the bare-token mask, so only the closer's own
/// literal replacement can hide it.
const PAT: &str = "FakeGhPat-AbCdEfGh12";
/// The token the bare-token cases echo back (Java leaves it in its message, Rust must not).
const BARE_TOKEN: &str = "glpat-FAKEBAREBAREBARE1";
const BARE_TOKEN_SUFFIX: &str = "-bare-token-is-not-masked-by-java";

type Sleeps = Rc<RefCell<Vec<u64>>>;

fn recording_sleeper() -> (Sleeps, Box<dyn Fn(Duration)>) {
    let sleeps: Sleeps = Rc::new(RefCell::new(Vec::new()));
    let s = sleeps.clone();
    let sleeper: Box<dyn Fn(Duration)> =
        Box::new(move |d: Duration| s.borrow_mut().push(d.as_millis() as u64));
    (sleeps, sleeper)
}

/// FNV-1a 64 bit, like `fake-gh`'s `ghTokenFingerprint`.
fn fingerprint(value: &str) -> String {
    let mut hash: u64 = 0xcbf2_9ce4_8422_2325;
    for byte in value.bytes() {
        hash ^= u64::from(byte);
        hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
    }
    format!("{hash:016x}")
}

fn fake_gh() -> PathBuf {
    PathBuf::from(env!("CARGO_BIN_EXE_fake-gh"))
}

/// One scripted run: a closer aimed at `fake-gh` and the file its calls are recorded in.
struct Rig {
    _dir: TempDir,
    record: PathBuf,
    closer: GitHubCloser,
    sleeps: Sleeps,
}

impl Rig {
    fn new(replies: &[Value], pat: Option<&str>) -> Rig {
        let dir = TempDir::new("gh-closer");
        let record = dir.path().join("record.jsonl");
        let (sleeps, sleeper) = recording_sleeper();
        let closer = GitHubCloser::new(fake_gh(), pat.map(str::to_string), sleeper).with_env(vec![
            ("FAKE_GH_SCRIPT".to_string(), json!(replies).to_string()),
            (
                "FAKE_GH_RECORD".to_string(),
                record.to_string_lossy().into_owned(),
            ),
        ]);
        Rig {
            _dir: dir,
            record,
            closer,
            sleeps,
        }
    }

    /// The recorded calls, in order.
    fn calls(&self) -> Vec<Value> {
        fs::read_to_string(&self.record)
            .unwrap_or_default()
            .lines()
            .map(|l| serde_json::from_str(l).expect("record line is JSON"))
            .collect()
    }

    fn args(&self) -> Vec<Vec<String>> {
        self.calls()
            .iter()
            .map(|c| {
                c["args"]
                    .as_array()
                    .expect("args")
                    .iter()
                    .map(|a| a.as_str().expect("arg").to_string())
                    .collect()
            })
            .collect()
    }
}

fn reply(exit_code: i32, stdout: &str) -> Value {
    json!({ "exitCode": exit_code, "stdout": stdout })
}

fn github_ref(repo: &str) -> RepoRef {
    RepoRef::from_snapshot(repo, None)
}

fn load_cases(file: &str) -> Vec<Value> {
    let path = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("contract/cases")
        .join(file);
    let raw = fs::read_to_string(&path).unwrap_or_else(|e| panic!("read {path:?}: {e}"));
    let cases: Vec<Value> =
        serde_json::from_str(&raw).unwrap_or_else(|e| panic!("parse {path:?}: {e}"));
    assert!(!cases.is_empty(), "{file}: no cases");
    cases
}

fn text(v: &Value, key: &str) -> String {
    v[key]
        .as_str()
        .unwrap_or_else(|| panic!("{key} is not a string: {v}"))
        .to_string()
}

/// Strips Java's `"<SimpleName>: "` from an `error` outcome.
fn human_part(java_error: &str) -> String {
    let (name, msg) = java_error
        .split_once(": ")
        .unwrap_or_else(|| panic!("error outcome without a class name: {java_error:?}"));
    assert!(
        !name.is_empty() && name.chars().all(|c| c.is_ascii_alphanumeric() || c == '_'),
        "not a Java simple class name: {name:?}"
    );
    msg.to_string()
}

/// Runs the case's call; the result as the case's `outcome` object (with Rust's message text).
fn run_call(closer: &GitHubCloser, r: &RepoRef, call: &Value) -> Value {
    let result: Result<Value, CloseError> = match call["op"].as_str() {
        Some("merge") => closer
            .merge(
                r,
                call["number"].as_i64().expect("number") as i32,
                &text(call, "headSha"),
                &text(call, "method"),
            )
            .map(|sha| sha.map_or(Value::Null, Value::String)),
        Some("deleteBranch") => closer
            .delete_branch(r, &text(call, "branch"))
            .map(|()| Value::Null),
        Some("retarget") => closer
            .retarget_dependents(r, &text(call, "branch"), &text(call, "newTarget"))
            .map(|moved| json!(moved)),
        other => panic!("unknown op {other:?}"),
    };
    match result {
        Ok(v) => json!({ "ok": v }),
        Err(CloseError::Refused(m)) => json!({ "refused": m }),
        Err(CloseError::Other(m)) => json!({ "error": m }),
    }
}

/// The expected outcome in Rust terms: human part of `error`, every message through `mask_note`.
fn expected_outcome(outcome: &Value) -> Value {
    let (kind, value) = outcome
        .as_object()
        .and_then(|o| o.iter().next())
        .expect("outcome has one key");
    match kind.as_str() {
        "ok" => json!({ "ok": value }),
        "refused" => json!({ "refused": mask_note(value.as_str().expect("refused text")) }),
        "error" => {
            json!({ "error": mask_note(&human_part(value.as_str().expect("error text"))) })
        }
        other => panic!("unknown outcome kind {other}"),
    }
}

/// Replays every case with the PAT set; returns how many ran.
fn replay(file: &str) -> usize {
    let cases = load_cases(file);
    let mut failures: Vec<String> = Vec::new();
    for case in &cases {
        let name = text(case, "name");
        let call = &case["call"];
        assert_eq!(call["host"].as_str(), Some("github"), "{name}: host");
        assert!(call["gitUrl"].is_null(), "{name}: gitUrl");
        let replies = case["replies"].as_array().expect("replies");
        let rig = Rig::new(replies, Some(PAT));
        let got = run_call(&rig.closer, &github_ref(&text(call, "repo")), call);

        let mut problems: Vec<String> = Vec::new();
        let want_calls: Vec<Vec<String>> = case["calls"]
            .as_array()
            .expect("calls")
            .iter()
            .map(|c| {
                c.as_array()
                    .expect("call args")
                    .iter()
                    .map(|a| a.as_str().expect("arg").to_string())
                    .collect()
            })
            .collect();
        assert_eq!(
            replies.len(),
            want_calls.len(),
            "{name}: every recorded call has one reply"
        );
        let got_calls = rig.args();
        if got_calls != want_calls {
            problems.push(format!("gh calls {got_calls:?} != {want_calls:?}"));
        }
        // GH_TOKEN reaches every call as an environment variable, and only as that
        for (i, c) in rig.calls().iter().enumerate() {
            if c["ghTokenFingerprint"].as_str() != Some(&fingerprint(PAT)) {
                problems.push(format!("call {i}: GH_TOKEN missing or wrong"));
            }
            if c["args"].to_string().contains(PAT) {
                problems.push(format!("call {i}: token in the arguments"));
            }
        }
        let want_sleeps: Vec<u64> = case["sleeps"]
            .as_array()
            .expect("sleeps")
            .iter()
            .map(|s| s.as_u64().expect("sleep ms"))
            .collect();
        if *rig.sleeps.borrow() != want_sleeps {
            problems.push(format!(
                "sleeps {:?} != {want_sleeps:?}",
                rig.sleeps.borrow()
            ));
        }
        let want = expected_outcome(&case["outcome"]);
        if got != want {
            problems.push(format!("outcome {got} != {want}"));
        }
        let got_text = got.to_string();
        if got_text.contains(PAT) || got_text.contains(BARE_TOKEN) {
            problems.push(format!("token in the outcome: {got_text}"));
        }
        if name.ends_with(BARE_TOKEN_SUFFIX) && !case["outcome"].to_string().contains(BARE_TOKEN) {
            problems.push("bare-token case no longer carries the token".to_string());
        }
        if !problems.is_empty() {
            failures.push(format!("{file}/{name}:\n  {}", problems.join("\n  ")));
        }
    }
    assert!(
        failures.is_empty(),
        "{} of {} cases differ:\n{}",
        failures.len(),
        cases.len(),
        failures.join("\n")
    );
    cases.len()
}

#[test]
fn gh_cases_replay() {
    let n = replay("gh-commands.json");
    println!("replayed {n} cases from gh-commands.json");
    assert_eq!(n, 49, "the Java case file changed size");
}

#[test]
fn gh_cases_include_bare_token_cases() {
    let n = load_cases("gh-commands.json")
        .iter()
        .filter(|c| text(c, "name").ends_with(BARE_TOKEN_SUFFIX))
        .count();
    assert_eq!(n, 2);
}

// ---- GH_TOKEN ----

const VIEW_MERGED: &str = r#"{"state":"MERGED","isDraft":false,"headRefOid":"0123456789abcdef0123456789abcdef01234567","mergeStateStatus":"UNKNOWN","mergeCommit":{"oid":"89abcdef0123456789abcdef0123456789abcdef"}}"#;

#[test]
fn gh_token_is_only_set_when_the_pat_is_present() {
    let ambient = std::env::var_os("GH_TOKEN").is_some();
    for (pat, set, fingerprint_of) in [
        (None, ambient, None),
        (Some(""), ambient, None),
        (Some("   "), ambient, None),
        (Some(PAT), true, Some(PAT)),
    ] {
        let rig = Rig::new(&[reply(0, VIEW_MERGED)], pat);
        let sha = rig
            .closer
            .merge(&github_ref("acme/widgets"), 5, &"0".repeat(40), "merge")
            .expect("already merged");
        assert_eq!(
            sha.as_deref(),
            Some("89abcdef0123456789abcdef0123456789abcdef")
        );
        let calls = rig.calls();
        assert_eq!(calls.len(), 1);
        assert_eq!(calls[0]["ghTokenPresent"], json!(set), "pat {pat:?}");
        if let Some(t) = fingerprint_of {
            assert_eq!(calls[0]["ghTokenFingerprint"], json!(fingerprint(t)));
        }
    }
}

#[test]
fn the_pat_never_appears_in_arguments_or_messages() {
    // gh echoes the token in its error output, in plain and in URL form
    let echoed = format!("HTTP 500 {PAT} https://oauth2:{PAT}@github.example.test/x.git");
    let rig = Rig::new(&[reply(1, &echoed)], Some(PAT));
    let err = rig
        .closer
        .delete_branch(&github_ref("acme/widgets"), "feature/x")
        .expect_err("500");
    let msg = err.to_string();
    assert!(msg.starts_with("브랜치 삭제 실패: HTTP 500 "), "{msg}");
    assert!(!msg.contains(PAT), "{msg}");
    assert!(msg.contains("***"), "{msg}");
    assert!(!format!("{:?}", rig.closer).contains(PAT));
    assert!(!rig.calls()[0]["args"].to_string().contains(PAT));
}

#[test]
fn stderr_output_is_part_of_a_failure_message() {
    // Java merges stderr into stdout; the reason must show what gh printed on stderr
    let rig = Rig::new(
        &[json!({"exitCode": 1, "stdout": "", "stderr": "Reference does not exist"})],
        None,
    );
    rig.closer
        .delete_branch(&github_ref("acme/widgets"), "gone")
        .expect("already gone is a success");
    let rig = Rig::new(
        &[json!({"exitCode": 1, "stdout": "", "stderr": "boom"})],
        None,
    );
    let err = rig
        .closer
        .delete_branch(&github_ref("acme/widgets"), "x")
        .expect_err("boom");
    assert_eq!(err, CloseError::Other("브랜치 삭제 실패: boom".to_string()));
}

#[test]
fn stderr_noise_does_not_break_a_successful_json_read() {
    let rig = Rig::new(
        &[
            json!({"exitCode": 0, "stdout": VIEW_MERGED, "stderr": "A new release of gh is available"}),
        ],
        None,
    );
    let sha = rig
        .closer
        .merge(&github_ref("acme/widgets"), 5, &"0".repeat(40), "merge")
        .expect("merged");
    assert_eq!(
        sha.as_deref(),
        Some("89abcdef0123456789abcdef0123456789abcdef")
    );
}

// ---- process failures ----

#[test]
fn a_missing_gh_binary_is_an_error_without_the_token() {
    let (_sleeps, sleeper) = recording_sleeper();
    let closer = GitHubCloser::new(
        PathBuf::from("definitely-not-a-gh-binary-8f3a"),
        Some(PAT.to_string()),
        sleeper,
    );
    let err = closer
        .delete_branch(&github_ref("acme/widgets"), "x")
        .expect_err("cannot start");
    assert!(matches!(err, CloseError::Other(_)), "{err:?}");
    assert!(!err.to_string().contains(PAT));
}

#[test]
fn a_hanging_gh_times_out() {
    let (_sleeps, sleeper) = recording_sleeper();
    let script = json!([{"exitCode": 0, "stdout": "", "sleepMs": 20000}]).to_string();
    let closer = GitHubCloser::new(fake_gh(), Some(PAT.to_string()), sleeper)
        .with_timeout(Duration::from_millis(300))
        .with_env(vec![("FAKE_GH_SCRIPT".to_string(), script)]);
    let started = std::time::Instant::now();
    let err = closer
        .delete_branch(&github_ref("acme/widgets"), "x")
        .expect_err("timeout");
    assert!(started.elapsed() < Duration::from_secs(10));
    let msg = err.to_string();
    assert!(matches!(err, CloseError::Other(_)), "{msg}");
    assert!(msg.starts_with("process timeout ("), "{msg}");
    assert!(!msg.contains(PAT), "{msg}");
}

// ---- host selection ----

#[test]
fn supports_everything_but_gitlab() {
    let (_s, sleeper) = recording_sleeper();
    let closer = GitHubCloser::new(fake_gh(), None, sleeper);
    let gitlab = RepoRef::from_snapshot(
        "acme/widgets",
        Some("https://git.example.test/acme/widgets.git"),
    );
    let github = github_ref("acme/widgets");
    assert!(closer.supports(&github));
    assert!(!closer.supports(&gitlab));
    let closers: Vec<Box<dyn Closer>> = vec![Box::new(closer)];
    assert!(closer_for(&closers, &github).is_ok());
    assert!(closer_for(&closers, &gitlab).is_err());
}
