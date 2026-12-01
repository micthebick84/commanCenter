//! GitLab closer (merge with a pinned head sha, branch delete, retarget) against an in-process
//! fake GitLab on 127.0.0.1 (never a real GitLab).
//!
//! The replay test serves the Java `GitLabMrCloser` request cases (`contract/cases/gitlab-*.json`,
//! written by `WorkerRsCloseRequestCasesTest`) and checks that the Rust closer sends the same
//! requests, sleeps the same way and ends the same way. Outcome mapping for Rust:
//! - `refused` -> `CloseError::Refused(msg)`, `error` -> `CloseError::Other(msg)` where the Java
//!   text is `"<JavaExceptionSimpleName>: <msg>"` and only `<msg>` is compared (Rust has no Java
//!   exception names);
//! - rulings F6/F7: Rust masks URL credentials and bare tokens in every message before cutting,
//!   so the expected text is compared through `mask::mask_note`. The `*-bare-token-is-not-masked-by-java`
//!   cases record Java leaving such a token in place; Rust must not.

mod common;

use common::http::{FakeServer, Recorded, refused_base_url};
use netis_worker_rs::closer::{CloseError, Closer, GitLabCloser, closer_for};
use netis_worker_rs::contract::has_close_text;
use netis_worker_rs::mask::mask_note;
use netis_worker_rs::repo::RepoRef;
use regex::Regex;
use serde_json::{Value, json};
use std::cell::RefCell;
use std::collections::VecDeque;
use std::fs;
use std::path::Path;
use std::rc::Rc;
use std::sync::{Arc, Mutex};
use std::time::Duration;

/// Fake token (glpat- prefix, but too short for the bare-token mask: the header check must see it).
const TOKEN: &str = "glpat-FAKEFAKEFAKE";
/// Status the fake answers when the closer asks for more than the case recorded.
const NO_MORE: u16 = 599;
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

/// A fake GitLab that answers the given `(status, body)` pairs in order, then `NO_MORE`.
fn scripted_server(responses: Vec<(u16, String)>) -> FakeServer {
    let queue = Arc::new(Mutex::new(VecDeque::from(responses)));
    FakeServer::start(move |_r| {
        queue.lock().unwrap().pop_front().unwrap_or((
            NO_MORE,
            "{\"message\":\"no more scripted responses\"}".to_string(),
        ))
    })
}

fn port_of(srv: &FakeServer) -> &str {
    srv.base_url.rsplit(':').next().expect("port in base url")
}

fn gitlab_ref(srv: &FakeServer, repo: &str) -> RepoRef {
    let url = format!("http://127.0.0.1:{}/{repo}.git", port_of(srv));
    RepoRef::from_snapshot(repo, Some(&url))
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
fn run_call(closer: &GitLabCloser, r: &RepoRef, call: &Value) -> Value {
    let result: Result<Value, CloseError> = match call["op"].as_str() {
        Some("merge") => closer
            .merge(
                r,
                call["iid"].as_i64().expect("iid") as i32,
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

fn check_request(
    i: usize,
    got: &Recorded,
    want: &Value,
    token_set: bool,
    problems: &mut Vec<String>,
) {
    let mut fail = |what: String| problems.push(format!("request {i}: {what}"));
    if got.method != text(want, "method") {
        fail(format!("method {} != {}", got.method, want["method"]));
    }
    if got.url != text(want, "path") {
        fail(format!("path {:?} != {}", got.url, want["path"]));
    }
    match &want["body"] {
        Value::Null => {
            if !got.body.is_empty() {
                fail(format!("unexpected body {:?}", got.body));
            }
        }
        body => match serde_json::from_str::<Value>(&got.body) {
            Ok(parsed) if &parsed == body => {}
            Ok(parsed) => fail(format!("body {parsed} != {body}")),
            Err(e) => fail(format!("body {:?} is not JSON: {e}", got.body)),
        },
    }
    match want["contentType"].as_str() {
        None => {
            if let Some(ct) = got.header("Content-Type") {
                fail(format!("unexpected Content-Type {ct:?}"));
            }
        }
        Some(ct) => {
            if got.header("Content-Type") != Some(ct) {
                fail(format!(
                    "Content-Type {:?} != {ct:?}",
                    got.header("Content-Type")
                ));
            }
        }
    }
    let content_types = got
        .headers
        .iter()
        .filter(|(k, _)| k.eq_ignore_ascii_case("Content-Type"))
        .count();
    if content_types > 1 {
        fail(format!("{content_types} Content-Type headers"));
    }
    if token_set && got.header("PRIVATE-TOKEN") != Some(TOKEN) {
        fail("PRIVATE-TOKEN header missing or wrong".to_string());
    }
    if !token_set && got.header("PRIVATE-TOKEN").is_some() {
        fail("PRIVATE-TOKEN sent although no token is set".to_string());
    }
    if got.url.contains(TOKEN) || got.body.contains(TOKEN) {
        fail("token in the url or body".to_string());
    }
}

/// Replays one case file; returns how many cases ran.
fn replay_file(file: &str) -> usize {
    let cases = load_cases(file);
    let mut failures: Vec<String> = Vec::new();
    for case in &cases {
        let name = text(case, "name");
        assert_eq!(
            case["tokenHeader"].as_str(),
            Some("PRIVATE-TOKEN"),
            "{file}/{name}: token header name"
        );
        let call = &case["call"];
        let repo = text(call, "repo");
        assert_eq!(
            call["gitUrlTemplate"].as_str(),
            Some("http://127.0.0.1:{port}/{repo}.git"),
            "{file}/{name}: url template"
        );
        let token_set = call["tokenSet"].as_bool().expect("tokenSet");
        let responses: Vec<(u16, String)> = case["responses"]
            .as_array()
            .expect("responses")
            .iter()
            .map(|r| {
                (
                    r["status"].as_u64().expect("status") as u16,
                    text(r, "body"),
                )
            })
            .collect();
        let want_requests = case["requests"].as_array().expect("requests");
        assert_eq!(
            responses.len(),
            want_requests.len(),
            "{file}/{name}: every recorded request has one response"
        );

        let srv = scripted_server(responses);
        let r = gitlab_ref(&srv, &repo);
        let (sleeps, sleeper) = recording_sleeper();
        let closer = GitLabCloser::new(token_set.then(|| TOKEN.to_string()), sleeper);
        let got = run_call(&closer, &r, call);
        let requests = srv.requests();

        let mut problems: Vec<String> = Vec::new();
        if requests.len() != want_requests.len() {
            problems.push(format!(
                "{} requests sent, {} recorded: {:?}",
                requests.len(),
                want_requests.len(),
                requests
                    .iter()
                    .map(|q| format!("{} {}", q.method, q.url))
                    .collect::<Vec<_>>()
            ));
        }
        for (i, (g, w)) in requests.iter().zip(want_requests).enumerate() {
            check_request(i, g, w, token_set, &mut problems);
        }
        let want_sleeps: Vec<u64> = case["sleeps"]
            .as_array()
            .expect("sleeps")
            .iter()
            .map(|s| s.as_u64().expect("sleep ms"))
            .collect();
        if *sleeps.borrow() != want_sleeps {
            problems.push(format!("sleeps {:?} != {want_sleeps:?}", sleeps.borrow()));
        }
        let want = expected_outcome(&case["outcome"]);
        if got != want {
            problems.push(format!("outcome {got} != {want}"));
        }
        let got_text = got.to_string();
        if got_text.contains(TOKEN) || got_text.contains(BARE_TOKEN) {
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
fn gitlab_cases_replay() {
    let mut total = 0;
    for file in [
        "gitlab-merge.json",
        "gitlab-delete-branch.json",
        "gitlab-retarget.json",
    ] {
        let n = replay_file(file);
        println!("replayed {n} cases from {file}");
        assert!(n > 0, "{file}: zero cases replayed");
        total += n;
    }
    assert!(total > 0);
}

#[test]
fn bare_token_cases_exist_in_every_file() {
    for file in [
        "gitlab-merge.json",
        "gitlab-delete-branch.json",
        "gitlab-retarget.json",
    ] {
        let n = load_cases(file)
            .iter()
            .filter(|c| text(c, "name").ends_with(BARE_TOKEN_SUFFIX))
            .count();
        assert!(n > 0, "{file}: no bare-token case");
    }
}

// ---- token handling beyond the recorded cases ----

/// A legacy-style token (no `glpat-` prefix): only the closer itself knows it is a secret.
const LEGACY_TOKEN: &str = "FakeLegacyTok3nAbCdEfGh";

#[test]
fn token_echoed_by_the_server_never_reaches_a_failure_reason() {
    for token in [LEGACY_TOKEN, "glpat-FAKEFAKEFAKEFAKE12"] {
        let echo = format!("{{\"message\":\"bad token {token}\"}}");
        // merge: MR read fails
        let srv = scripted_server(vec![(401, echo.clone())]);
        let closer = GitLabCloser::new(Some(token.to_string()), recording_sleeper().1);
        let err = closer
            .merge(&gitlab_ref(&srv, "acme/widgets"), 7, "abc", "merge")
            .unwrap_err();
        assert!(matches!(err, CloseError::Other(_)), "{err:?}");
        assert_no_token(&err, token);
        assert_token_in_header_only(&srv, token, 1);

        // delete branch fails
        let srv = scripted_server(vec![(500, echo.clone())]);
        let err = closer
            .delete_branch(&gitlab_ref(&srv, "acme/widgets"), "feature/x")
            .unwrap_err();
        assert_no_token(&err, token);
        assert_token_in_header_only(&srv, token, 1);

        // retarget: list fails, then a target update fails
        let srv = scripted_server(vec![(500, echo.clone())]);
        let err = closer
            .retarget_dependents(&gitlab_ref(&srv, "acme/widgets"), "feature/x", "main")
            .unwrap_err();
        assert_no_token(&err, token);
        assert_token_in_header_only(&srv, token, 1);
        let srv = scripted_server(vec![
            (200, "[{\"iid\":8}]".to_string()),
            (500, echo.clone()),
        ]);
        let err = closer
            .retarget_dependents(&gitlab_ref(&srv, "acme/widgets"), "feature/x", "main")
            .unwrap_err();
        assert_no_token(&err, token);
        assert_token_in_header_only(&srv, token, 2);

        // merge refused with a server-provided value that carries the token (closed state)
        let srv = scripted_server(vec![(
            200,
            format!("{{\"state\":\"closed {token}\",\"sha\":\"abc\"}}"),
        )]);
        let err = closer
            .merge(&gitlab_ref(&srv, "acme/widgets"), 7, "abc", "merge")
            .unwrap_err();
        assert!(matches!(err, CloseError::Refused(_)), "{err:?}");
        assert_no_token(&err, token);
        assert_token_in_header_only(&srv, token, 1);

        // draft release fails with the token in the body
        let srv = scripted_server(vec![
            (
                200,
                "{\"state\":\"opened\",\"draft\":true,\"title\":\"Draft: x\",\"sha\":\"abc\",\"detailed_merge_status\":\"draft_status\"}"
                    .to_string(),
            ),
            (500, echo.clone()),
        ]);
        let err = closer
            .merge(&gitlab_ref(&srv, "acme/widgets"), 7, "abc", "merge")
            .unwrap_err();
        assert_no_token(&err, token);
        // no title restore after a failed release (Java): the read and the release PUT only
        assert_token_in_header_only(&srv, token, 2);
    }
}

#[test]
fn token_straddling_the_300_cut_is_masked_before_cutting() {
    for token in [LEGACY_TOKEN, "glpat-FAKEFAKEFAKEFAKE12"] {
        // The token starts 5 characters before the cut: Java would keep a 5-character stub of
        // it after masking only URL credentials and cutting; Rust masks the whole token first
        // (295 + "***" fits in 300, so nothing is cut).
        let body = format!("{}{token}", "x".repeat(295));
        let srv = scripted_server(vec![(500, body)]);
        let closer = GitLabCloser::new(Some(token.to_string()), recording_sleeper().1);
        let err = closer
            .delete_branch(&gitlab_ref(&srv, "acme/widgets"), "b")
            .unwrap_err();
        let CloseError::Other(msg) = &err else {
            panic!("{err:?}")
        };
        assert!(!msg.contains(&token[..5]), "{msg}");
        assert!(msg.ends_with(&format!("{}***", "x".repeat(295))), "{msg}");
    }
}

#[test]
fn debug_output_hides_the_token() {
    let closer = GitLabCloser::new(Some(LEGACY_TOKEN.to_string()), recording_sleeper().1);
    for printed in [format!("{closer:?}"), format!("{closer:#?}")] {
        assert!(!printed.contains(LEGACY_TOKEN), "{printed}");
    }
}

/// Every request the fake received carried the token in the header and nowhere else.
fn assert_token_in_header_only(srv: &FakeServer, token: &str, expected_requests: usize) {
    let requests = srv.requests();
    assert_eq!(requests.len(), expected_requests);
    for q in requests {
        assert_eq!(q.header("PRIVATE-TOKEN"), Some(token));
        assert!(!q.url.contains(token) && !q.body.contains(token));
    }
}

fn assert_no_token(err: &CloseError, token: &str) {
    let msg = match err {
        CloseError::Refused(m) | CloseError::Other(m) => m,
    };
    assert!(!msg.contains(token), "token in {msg:?}");
    assert!(!format!("{err:?}").contains(token));
}

// ---- waiting ----

const COMPUTING_MR: &str = "{\"state\":\"opened\",\"draft\":false,\"title\":\"t\",\"sha\":\"abc\",\"has_conflicts\":false,\"detailed_merge_status\":\"checking\"}";

#[test]
fn mergeability_wait_never_sleeps_more_than_ten_times() {
    // A GitLab that never finishes computing: ten 2-second waits, then the refusal.
    let srv = scripted_server(vec![(200, COMPUTING_MR.to_string()); 30]);
    let (sleeps, sleeper) = recording_sleeper();
    let closer = GitLabCloser::new(Some(TOKEN.to_string()), sleeper);
    let err = closer
        .merge(&gitlab_ref(&srv, "acme/widgets"), 7, "abc", "merge")
        .unwrap_err();
    assert_eq!(
        err,
        CloseError::Refused("병합 가능 여부 확인 중 — 잠시 뒤 재시도하세요".to_string())
    );
    assert_eq!(*sleeps.borrow(), vec![2000; 10]);
    assert_eq!(srv.requests().len(), 11, "first read + one read per wait");
    assert!(
        srv.requests().iter().all(|q| q.method == "GET"),
        "no merge or title change"
    );
}

// ---- draft restore after a transport failure ----

/// One request as the cutting server read it.
#[derive(Debug, Clone, PartialEq)]
struct RawRequest {
    method: String,
    path: String,
    body: Option<Value>,
}

/// A fake GitLab on a raw socket (tiny_http would answer a dropped request with a 500, which is
/// a status, not a transport failure). It answers the scripted `(status, body)` pairs in order,
/// but request number `cut_at` (1-based) is read in full and then the connection is closed with
/// no response at all. Every answer closes its connection, so no request is retried on a pooled
/// one.
struct CuttingServer {
    base_url: String,
    requests: Arc<Mutex<Vec<RawRequest>>>,
    stop: Arc<std::sync::atomic::AtomicBool>,
    thread: Option<std::thread::JoinHandle<()>>,
}

impl CuttingServer {
    fn start(cut_at: usize, answers: Vec<(u16, String)>) -> CuttingServer {
        use std::io::Write;
        use std::sync::atomic::{AtomicBool, Ordering};
        let listener = std::net::TcpListener::bind("127.0.0.1:0").expect("bind");
        listener.set_nonblocking(true).unwrap();
        let port = listener.local_addr().unwrap().port();
        let requests = Arc::new(Mutex::new(Vec::new()));
        let stop = Arc::new(AtomicBool::new(false));
        let (reqs, stop2) = (requests.clone(), stop.clone());
        let thread = std::thread::spawn(move || {
            let mut answers = VecDeque::from(answers);
            let mut seen = 0;
            while !stop2.load(Ordering::Relaxed) {
                let mut stream = match listener.accept() {
                    Ok((stream, _)) => stream,
                    Err(_) => {
                        std::thread::sleep(Duration::from_millis(10));
                        continue;
                    }
                };
                stream.set_nonblocking(false).unwrap();
                stream
                    .set_read_timeout(Some(Duration::from_secs(10)))
                    .unwrap();
                let Some(request) = read_request(&mut stream) else {
                    continue;
                };
                reqs.lock().unwrap().push(request);
                seen += 1;
                if seen == cut_at {
                    // the request went through, the answer never comes
                    let _ = stream.shutdown(std::net::Shutdown::Both);
                    continue;
                }
                let (status, body) = answers
                    .pop_front()
                    .unwrap_or((NO_MORE, "{\"message\":\"no more\"}".to_string()));
                let reply = format!(
                    "HTTP/1.1 {status} X\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                    body.len()
                );
                let _ = stream.write_all(reply.as_bytes());
                let _ = stream.flush();
                let _ = stream.shutdown(std::net::Shutdown::Write);
            }
        });
        CuttingServer {
            base_url: format!("http://127.0.0.1:{port}"),
            requests,
            stop,
            thread: Some(thread),
        }
    }

    fn repo(&self) -> RepoRef {
        let url = format!("{}/acme/widgets.git", self.base_url);
        RepoRef::from_snapshot("acme/widgets", Some(&url))
    }

    fn requests(&self) -> Vec<RawRequest> {
        self.requests.lock().unwrap().clone()
    }
}

impl Drop for CuttingServer {
    fn drop(&mut self) {
        self.stop.store(true, std::sync::atomic::Ordering::Relaxed);
        if let Some(t) = self.thread.take() {
            let _ = t.join();
        }
    }
}

/// Reads one HTTP/1.1 request (headers, then a `Content-Length` or chunked body).
fn read_request(stream: &mut std::net::TcpStream) -> Option<RawRequest> {
    use std::io::{BufRead, BufReader, Read};
    let mut reader = BufReader::new(stream);
    let mut line = String::new();
    reader.read_line(&mut line).ok()?;
    let mut parts = line.split_whitespace();
    let method = parts.next()?.to_string();
    let path = parts.next()?.to_string();
    let (mut length, mut chunked) = (0usize, false);
    loop {
        let mut header = String::new();
        reader.read_line(&mut header).ok()?;
        let header = header.trim_end();
        if header.is_empty() {
            break;
        }
        let (name, value) = header.split_once(':')?;
        if name.eq_ignore_ascii_case("Content-Length") {
            length = value.trim().parse().ok()?;
        }
        if name.eq_ignore_ascii_case("Transfer-Encoding") && value.contains("chunked") {
            chunked = true;
        }
    }
    let mut body = Vec::new();
    if chunked {
        loop {
            let mut size = String::new();
            reader.read_line(&mut size).ok()?;
            let size = usize::from_str_radix(size.trim(), 16).ok()?;
            let mut chunk = vec![0u8; size + 2];
            reader.read_exact(&mut chunk).ok()?;
            if size == 0 {
                break;
            }
            body.extend_from_slice(&chunk[..size]);
        }
    } else {
        body.resize(length, 0);
        reader.read_exact(&mut body).ok()?;
    }
    let body = (!body.is_empty()).then(|| serde_json::from_slice(&body).expect("JSON body"));
    Some(RawRequest { method, path, body })
}

const MR_PATH: &str = "/api/v4/projects/acme%2Fwidgets/merge_requests/7";

fn draft_mr(draft: bool) -> String {
    json!({
        "iid": 7, "state": "opened", "sha": "abc", "draft": draft,
        "title": if draft { "Draft: 위젯 검색" } else { "위젯 검색" },
        "detailed_merge_status": "mergeable", "merge_status": "can_be_merged",
        "has_conflicts": false, "target_branch": "main"
    })
    .to_string()
}

fn raw(method: &str, path: &str, body: Option<Value>) -> RawRequest {
    RawRequest {
        method: method.to_string(),
        path: path.to_string(),
        body,
    }
}

#[test]
fn draft_is_restored_when_the_release_put_gets_no_answer() {
    // GET the draft MR, PUT the released title (connection closed, no answer), PUT it back
    let srv = CuttingServer::start(2, vec![(200, draft_mr(true)), (200, "{}".to_string())]);
    let closer = GitLabCloser::new(Some(TOKEN.to_string()), recording_sleeper().1);
    let err = closer.merge(&srv.repo(), 7, "abc", "merge").unwrap_err();
    assert!(matches!(err, CloseError::Other(_)), "{err:?}");
    assert_eq!(
        srv.requests(),
        vec![
            raw("GET", MR_PATH, None),
            raw("PUT", MR_PATH, Some(json!({"title": "위젯 검색"}))),
            raw("PUT", MR_PATH, Some(json!({"title": "Draft: 위젯 검색"}))),
        ],
        "the release may have gone through: the original title is put back, no merge"
    );
}

#[test]
fn draft_is_restored_when_the_merge_put_gets_no_answer() {
    // released, then the merge PUT is cut: the draft title goes back
    let srv = CuttingServer::start(
        3,
        vec![
            (200, draft_mr(true)),
            (200, draft_mr(false)),
            (200, "{}".to_string()),
        ],
    );
    let closer = GitLabCloser::new(Some(TOKEN.to_string()), recording_sleeper().1);
    let err = closer.merge(&srv.repo(), 7, "abc", "merge").unwrap_err();
    assert!(matches!(err, CloseError::Other(_)), "{err:?}");
    let merge_body = json!({"sha": "abc", "should_remove_source_branch": false});
    assert_eq!(
        srv.requests(),
        vec![
            raw("GET", MR_PATH, None),
            raw("PUT", MR_PATH, Some(json!({"title": "위젯 검색"}))),
            raw("PUT", &format!("{MR_PATH}/merge"), Some(merge_body.clone())),
            raw("PUT", MR_PATH, Some(json!({"title": "Draft: 위젯 검색"}))),
        ]
    );

    // an MR that was never a draft keeps its title: nothing to put back
    let srv = CuttingServer::start(2, vec![(200, draft_mr(false))]);
    let err = closer.merge(&srv.repo(), 7, "abc", "merge").unwrap_err();
    assert!(matches!(err, CloseError::Other(_)), "{err:?}");
    assert_eq!(
        srv.requests(),
        vec![
            raw("GET", MR_PATH, None),
            raw("PUT", &format!("{MR_PATH}/merge"), Some(merge_body)),
        ]
    );
}

// ---- errors that are not HTTP statuses ----

#[test]
fn connection_failure_is_other_without_the_token() {
    let url = format!("{}/acme/widgets.git", refused_base_url());
    let r = RepoRef::from_snapshot("acme/widgets", Some(&url));
    let closer = GitLabCloser::new(Some(LEGACY_TOKEN.to_string()), recording_sleeper().1);
    for err in [
        closer.merge(&r, 7, "abc", "merge").unwrap_err(),
        closer.delete_branch(&r, "b").unwrap_err(),
        closer.retarget_dependents(&r, "b", "main").unwrap_err(),
    ] {
        assert!(matches!(err, CloseError::Other(_)), "{err:?}");
        assert_no_token(&err, LEGACY_TOKEN);
    }
}

#[test]
fn ok_merge_with_invalid_json_body_is_other() {
    let srv = scripted_server(vec![(200, "not json".to_string())]);
    let closer = GitLabCloser::new(Some(TOKEN.to_string()), recording_sleeper().1);
    let err = closer
        .merge(&gitlab_ref(&srv, "acme/widgets"), 7, "abc", "merge")
        .unwrap_err();
    assert!(matches!(err, CloseError::Other(_)), "{err:?}");
}

#[test]
fn ok_merge_read_with_empty_body_is_treated_as_missing_fields() {
    // Jackson reads an empty body as a missing node: every field is "" -> "closed without merge".
    let srv = scripted_server(vec![(200, String::new())]);
    let closer = GitLabCloser::new(Some(TOKEN.to_string()), recording_sleeper().1);
    let err = closer
        .merge(&gitlab_ref(&srv, "acme/widgets"), 7, "abc", "merge")
        .unwrap_err();
    assert_eq!(
        err,
        CloseError::Refused(
            "MR !7이 병합 없이 닫혀 있습니다() — 다시 열거나 직접 처리한 뒤 재시도하세요"
                .to_string()
        )
    );
}

#[test]
fn retarget_item_without_iid_is_moved_as_zero_like_java() {
    let srv = scripted_server(vec![(200, "[{}]".to_string()), (200, "{}".to_string())]);
    let closer = GitLabCloser::new(Some(TOKEN.to_string()), recording_sleeper().1);
    let moved = closer
        .retarget_dependents(&gitlab_ref(&srv, "acme/widgets"), "b", "main")
        .unwrap();
    assert_eq!(moved, vec!["!0".to_string()]);
    assert_eq!(
        srv.requests()[1].url,
        "/api/v4/projects/acme%2Fwidgets/merge_requests/0"
    );
}

// ---- host selection ----

#[test]
fn supports_gitlab_only_and_selection_names_the_host() {
    let closer = GitLabCloser::new(Some(TOKEN.to_string()), recording_sleeper().1);
    let gitlab = RepoRef::from_snapshot(
        "acme/widgets",
        Some("https://gitlab.example.test/acme/widgets.git"),
    );
    let github = RepoRef::from_snapshot("acme/widgets", None);
    assert!(closer.supports(&gitlab));
    assert!(!closer.supports(&github));

    let closers: Vec<Box<dyn Closer>> = vec![Box::new(closer)];
    assert!(closer_for(&closers, &gitlab).is_ok());
    let Err(err) = closer_for(&closers, &github) else {
        panic!("github must not be served by the GitLab closer")
    };
    assert_eq!(
        err,
        CloseError::Refused("이 레포 호스트의 병합을 지원하지 않습니다: github".to_string())
    );
}

// ---- fixed texts ----

/// Every `close_text("...")` literal in `src/closer/` must be a contract text: `close_text`
/// returns its input when the contract lacks it, so a typo would otherwise go unnoticed.
#[test]
fn every_close_text_literal_in_the_closer_is_in_the_contract() {
    let dir = Path::new(env!("CARGO_MANIFEST_DIR")).join("src/closer");
    // rustfmt puts a trailing comma after a lone argument that does not fit on one line
    let call = Regex::new(r#"close_text\(\s*"((?:[^"\\]|\\.)*)"\s*,?\s*\)"#).unwrap();
    // every call, whatever its argument (`has_close_text(` is another function: no word boundary)
    let any_call = Regex::new(r"\bclose_text\(").unwrap();
    let (mut seen, mut calls) = (0, 0);
    let mut missing = Vec::new();
    for entry in fs::read_dir(&dir).expect("src/closer exists") {
        let path = entry.unwrap().path();
        if path.extension().is_none_or(|e| e != "rs") {
            continue;
        }
        let src = fs::read_to_string(&path).unwrap();
        calls += any_call.find_iter(&src).count();
        for cap in call.captures_iter(&src) {
            let literal = cap[1].replace("\\\"", "\"").replace("\\\\", "\\");
            seen += 1;
            if !has_close_text(&literal) {
                missing.push(format!("{}: {literal:?}", path.display()));
            }
        }
    }
    assert!(seen > 0, "no close_text literal found in src/closer");
    assert_eq!(
        seen, calls,
        "every close_text call in src/closer must take a string literal"
    );
    assert!(
        missing.is_empty(),
        "not in close-texts.json:\n{}",
        missing.join("\n")
    );
}
