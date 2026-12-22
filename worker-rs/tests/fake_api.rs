//! `runner::run` against an in-process fake API (127.0.0.1, OS-assigned port), `fake-claude` and
//! `fake-docker`. Conditions are awaited with a bounded deadline; the runner is always stopped
//! and joined.
#![cfg(feature = "test-bins")]

mod common;

use common::TempDir;
use common::deploy::{DOCKERFILE_BRANCH, fake_deploy_config, remote_with_dockerfile};
use common::git::Remote;
use common::http::{FakeServer, Recorded};
use netis_worker_rs::config::Config;
use netis_worker_rs::docker::Docker;
use netis_worker_rs::dto::ResultRequest;
use netis_worker_rs::report::DeadLetter;
use netis_worker_rs::runner::{self, RunOptions, Timings};
use serde_json::{Value, json};
use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::thread::JoinHandle;
use std::time::{Duration, Instant};

const WORKER_ID: &str = "w-test";
/// A secret env value of the deploy claims; it must never reach a log chunk or a result.
const SECRET: &str = "fake-password-zqxv";
const ALL_KINDS: &[&str] = &["ANALYSIS", "DEPLOY", "UNDEPLOY"];
const MARKDOWN: &str = "## 1. 요구사항 요약\n요약\n\n## 2. 영향 범위\n- a\n\n## 3. 접근 방법\n방법\n\n## 4. Subtask 분해\n- **제목**: 첫째\n  - 대상 파일: `a.rs`\n  - 예상 LoC: 약 1줄\n  - 위험도: L\n  - 설명: x\n";

fn timings() -> Timings {
    Timings {
        poll: Duration::from_millis(20),
        heartbeat: Duration::from_millis(50),
        replay: Duration::from_millis(50),
        auth_check: Duration::from_secs(3600),
        backoff: vec![Duration::from_millis(1), Duration::from_millis(1)],
        analysis_timeout: Duration::from_secs(60),
    }
}

/// Stops and joins the runner thread on drop, so an assertion failure cannot leak it.
struct RunGuard {
    stop: Arc<AtomicBool>,
    handle: Option<JoinHandle<Result<(), String>>>,
}

impl Drop for RunGuard {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Relaxed);
        if let Some(h) = self.handle.take() {
            let _ = h.join();
        }
    }
}

struct Harness {
    // field order = drop order: the runner stops before the server it talks to
    _runner: RunGuard,
    server: FakeServer,
    root: TempDir,
    _remote: Remote,
}

type Prepare = Box<dyn Fn(&TempDir)>;
type Adjust = Box<dyn FnOnce(Config) -> Config>;

struct Setup {
    timings: Timings,
    env: Vec<(&'static str, String)>,
    claude_json: Option<Value>,
    prepare: Option<Prepare>,
    kinds: Vec<&'static str>,
    /// Deploy settings aimed at `fake-docker` (needed for the DEPLOY / UNDEPLOY kinds).
    deploy: bool,
    /// The fake docker's script (`FAKE_DOCKER_SCRIPT`).
    docker_script: Value,
    /// Last change to the config before the runner starts.
    adjust: Option<Adjust>,
}

impl Setup {
    fn new() -> Setup {
        Setup {
            timings: timings(),
            env: Vec::new(),
            claude_json: None,
            prepare: None,
            kinds: vec!["ANALYSIS"],
            deploy: false,
            docker_script: healthy_docker(),
            adjust: None,
        }
    }

    /// A worker that takes every implemented kind, deploys included.
    fn deploy() -> Setup {
        Setup {
            kinds: ALL_KINDS.to_vec(),
            deploy: true,
            ..Setup::new()
        }
    }
}

fn docker_ok(stdout: &str) -> Value {
    json!({"exit": 0, "stdout": stdout})
}

/// Every docker call succeeds and the container stays up.
fn healthy_docker() -> Value {
    json!({
        "build": [docker_ok("Step 1/2 : FROM base\nSuccessfully built abc\n")],
        "run": [docker_ok("c0ffee123456\n")],
        "inspect": [docker_ok("true 0\n")],
        "logs": [docker_ok("Server startup in 1200 ms\n")],
        "update": [docker_ok("netis-task-1\n")],
    })
}

fn claim_json(remote_url: &str, kind: &str) -> String {
    claim_json_for(1, remote_url, kind)
}

fn claim_json_for(id: i64, remote_url: &str, kind: &str) -> String {
    let mut claim = json!({
        "id": id, "githubRepo": "acme/widgets", "githubBranch": "main",
        "title": "제목", "description": "상세", "kind": kind,
        "gitUrl": remote_url
    });
    if kind == "DEPLOY" {
        claim["headBranch"] = json!(DOCKERFILE_BRANCH);
        claim["envVars"] = json!([{"key": "DB_PASSWORD", "value": SECRET, "secret": true}]);
    }
    claim.to_string()
}

fn start(
    remote: Remote,
    setup: Setup,
    handler: impl Fn(&Recorded, &str) -> (u16, String) + Send + Sync + 'static,
) -> Harness {
    let root = TempDir::new("fake-api");
    let home = root.path().join("home");
    std::fs::create_dir_all(&home).unwrap();
    if let Some(cj) = &setup.claude_json {
        std::fs::write(home.join(".claude.json"), cj.to_string()).unwrap();
    }
    if let Some(prepare) = &setup.prepare {
        prepare(&root);
    }
    let remote_url = remote.url();
    let server = FakeServer::start(move |r| handler(r, &remote_url));
    let mut config = Config {
        worker_id: WORKER_ID.to_string(),
        api_base_url: server.base_url.clone(),
        api_key: "k".to_string(),
        kinds: setup.kinds.iter().map(|k| k.to_string()).collect(),
        version: "t1".to_string(),
        repos_dir: root.path().join("repos"),
        dead_letter_dir: root.path().join("dead"),
        claude_cli: env!("CARGO_BIN_EXE_fake-claude").into(),
        github_pat: None,
        gitlab_token: None,
        auth_check_interval: Duration::from_secs(3600),
        home,
        deploy: setup.deploy.then(|| fake_deploy_config(root.path())),
        close: None,
        jobs: netis_worker_rs::jobs::config::JobsConfig::default(),
    };
    if let Some(adjust) = setup.adjust {
        config = adjust(config);
    }
    let mut env: HashMap<String, String> = HashMap::new();
    for key in ["SystemRoot", "PATH"] {
        if let Ok(v) = std::env::var(key) {
            env.insert(key.to_string(), v);
        }
    }
    env.insert("FAKE_CLAUDE_STDOUT_FILE".to_string(), envelope_file(&root));
    for (k, v) in &setup.env {
        env.insert(k.to_string(), v.clone());
    }
    // the fake docker reads its script and record file from its environment; there is no server
    // behind the deployed port, so the readiness probe answers 200 itself
    let script = setup.docker_script.to_string();
    let record = docker_record(&root).to_string_lossy().into_owned();
    let docker: runner::DockerSetup = Arc::new(move |d: Docker| {
        d.with_env(vec![
            ("FAKE_DOCKER_SCRIPT".to_string(), script.clone()),
            ("FAKE_DOCKER_RECORD".to_string(), record.clone()),
        ])
        .with_probe(Box::new(|_url| 200))
        .with_poll_interval(Duration::from_millis(1))
    });
    let opts = RunOptions {
        env,
        os_env: None,
        docker: Some(docker),
    };
    let stop = Arc::new(AtomicBool::new(false));
    let stop2 = stop.clone();
    let timings = setup.timings;
    let handle = std::thread::spawn(move || runner::run_with(config, timings, stop2, opts));
    Harness {
        _runner: RunGuard {
            stop,
            handle: Some(handle),
        },
        server,
        root,
        _remote: remote,
    }
}

impl Harness {
    fn requests(&self) -> Vec<Recorded> {
        self.server.requests()
    }

    fn count(&self, needle: &str) -> usize {
        self.requests()
            .iter()
            .filter(|r| r.url.contains(needle))
            .count()
    }

    fn wait(&self, what: &str, cond: impl Fn(&[Recorded]) -> bool) {
        let deadline = Instant::now() + Duration::from_secs(30);
        loop {
            let reqs = self.requests();
            if cond(&reqs) {
                return;
            }
            if Instant::now() > deadline {
                let urls: Vec<String> = reqs.iter().map(|r| r.url.clone()).collect();
                panic!("timed out waiting for {what}; requests so far: {urls:?}");
            }
            std::thread::sleep(Duration::from_millis(10));
        }
    }

    /// Waits (bounded) for the runner to return on its own - without setting `stop` - and
    /// gives back what it returned.
    fn runner_outcome(&mut self) -> Result<(), String> {
        let deadline = Instant::now() + Duration::from_secs(30);
        let handle = self._runner.handle.take().expect("runner still owned");
        while !handle.is_finished() {
            if Instant::now() > deadline {
                self._runner.handle = Some(handle);
                panic!("the runner did not stop by itself");
            }
            std::thread::sleep(Duration::from_millis(10));
        }
        handle.join().expect("runner thread panicked")
    }

    fn dead_dir(&self) -> std::path::PathBuf {
        self.root.path().join("dead")
    }

    /// The fake docker's calls so far (arguments only).
    fn docker_calls(&self) -> Vec<Vec<String>> {
        std::fs::read_to_string(docker_record(&self.root))
            .unwrap_or_default()
            .lines()
            .map(|l| {
                let v: Value = serde_json::from_str(l).unwrap();
                v["args"]
                    .as_array()
                    .unwrap()
                    .iter()
                    .map(|a| a.as_str().unwrap().to_string())
                    .collect()
            })
            .collect()
    }
}

fn docker_record(root: &TempDir) -> PathBuf {
    root.path().join("docker.jsonl")
}

/// The override copies' folder: the sibling `deploy-override` of the harness's `repos`.
fn override_root(root: &TempDir) -> PathBuf {
    root.path().join("deploy-override")
}

/// A leftover override folder of task `id` with a plaintext secret inside.
fn leftover_override(root: &TempDir, id: i64) -> PathBuf {
    let dir = override_root(root).join(format!("task-{id}"));
    std::fs::create_dir_all(dir.join("WEB-INF")).unwrap();
    std::fs::write(dir.join("WEB-INF").join("db.properties"), "db.password=x\n").unwrap();
    dir
}

fn envelope_file(root: &TempDir) -> String {
    let p = root.path().join("claude-out.json");
    let body = json!({
        "type": "result", "result": MARKDOWN, "total_cost_usd": 0.1,
        "usage": {"input_tokens": 1, "output_tokens": 1,
                  "cache_creation_input_tokens": 0, "cache_read_input_tokens": 0}
    });
    std::fs::write(&p, body.to_string()).unwrap();
    p.to_str().unwrap().to_string()
}

fn is_next_task(r: &Recorded) -> bool {
    r.url.starts_with("/worker/next-task")
}

fn is_result(r: &Recorded) -> bool {
    r.url.starts_with("/worker/tasks/") && r.url.ends_with("/result")
}

fn body(r: &Recorded) -> Value {
    serde_json::from_str(&r.body).unwrap_or(Value::Null)
}

/// Serves the claim once, then 204.
fn claim_once(kind: &'static str) -> impl Fn(&Recorded, &str) -> (u16, String) + Send + Sync {
    let served = AtomicUsize::new(0);
    move |r, remote| {
        if r.url.starts_with("/worker/startup") {
            return (200, "{}".into());
        }
        if is_next_task(r) {
            if served.fetch_add(1, Ordering::SeqCst) == 0 {
                return (200, claim_json(remote, kind));
            }
            return (204, String::new());
        }
        (200, "{}".into())
    }
}

#[test]
fn startup_is_retried_until_ok_and_no_claim_before() {
    let startups = AtomicUsize::new(0);
    let h = start(Remote::new(), Setup::new(), move |r, _| {
        if r.url.starts_with("/worker/startup") {
            return if startups.fetch_add(1, Ordering::SeqCst) < 2 {
                (500, "boom".into())
            } else {
                (200, "{}".into())
            };
        }
        if is_next_task(r) {
            return (204, String::new());
        }
        (200, "{}".into())
    });
    h.wait("a next-task poll", |reqs| reqs.iter().any(is_next_task));
    let reqs = h.requests();
    let first_poll = reqs.iter().position(is_next_task).unwrap();
    let before: Vec<&str> = reqs[..first_poll]
        .iter()
        .filter(|r| r.url.starts_with("/worker/startup"))
        .map(|r| r.url.as_str())
        .collect();
    assert_eq!(before.len(), 3, "2 failures then the successful one");
    assert!(before[0].contains("workerId=w-test"));
    drop(reqs);
    h.wait("more polls", |reqs| {
        reqs.iter().filter(|r| is_next_task(r)).count() >= 3
    });
    assert_eq!(h.count("/worker/startup"), 3, "no startup after success");
    let polls = h.requests();
    let poll = polls.iter().find(|r| is_next_task(r)).unwrap();
    assert!(poll.url.contains("kinds=ANALYSIS"), "{}", poll.url);
}

#[test]
fn heartbeat_carries_counts_mcps_and_auth() {
    let mut setup = Setup::new();
    setup.timings.replay = Duration::from_secs(3600);
    setup.env = vec![("CLAUDE_CODE_OAUTH_TOKEN", "test-token".to_string())];
    setup.claude_json = Some(json!({
        "mcpServers": {"alpha": {"type": "http", "url": "https://example.test/a"}}
    }));
    setup.prepare = Some(Box::new(|root| {
        let dir = root.path().join("dead");
        let dl = DeadLetter::new(&dir, WORKER_ID);
        let req = ResultRequest {
            worker_id: WORKER_ID.into(),
            status: "FAILED".into(),
            markdown_result: None,
            subtasks_json: None,
            claude_log: None,
            duration_ms: None,
            failure_reason: Some("x".into()),
            usage: None,
            ..ResultRequest::default()
        };
        dl.record(11, &req, false, "test");
        dl.record(12, &req, false, "test");
        std::fs::write(dir.join(format!("{WORKER_ID}.dead.jsonl")), "{}\n").unwrap();
    }));
    let h = start(Remote::new(), setup, |r, _| {
        if is_next_task(r) {
            return (204, String::new());
        }
        (200, "{}".into())
    });
    h.wait(
        "a heartbeat with the auth state and the startup notice",
        |reqs| {
            reqs.iter()
                .any(|r| r.url == "/worker/heartbeat" && body(r)["claudeAuthMethod"] == "ENV_TOKEN")
                && reqs.iter().any(|r| r.url.starts_with("/worker/startup"))
        },
    );
    let reqs = h.requests();
    let hb = body(
        reqs.iter()
            .find(|r| r.url == "/worker/heartbeat" && body(r)["claudeAuthMethod"] == "ENV_TOKEN")
            .unwrap(),
    );
    assert_eq!(hb["workerId"], WORKER_ID);
    assert_eq!(hb["version"], "t1");
    assert_eq!(hb["lostReportCount"], 2);
    assert_eq!(hb["deadReportCount"], 1);
    assert_eq!(hb["mcps"], json!(["alpha"]));
    assert_eq!(hb["claudeSessionOk"], true);
    assert!(hb.get("vpnStatus").is_none());
    let hostname = hb["hostname"].as_str().unwrap();
    assert!(!hostname.is_empty() && hostname.encode_utf16().count() <= 100);
    let startup = reqs
        .iter()
        .find(|r| r.url.starts_with("/worker/startup"))
        .unwrap();
    assert_eq!(body(startup)["pendingTaskIds"], json!([11, 12]));
}

#[test]
fn claims_processes_and_reports_completed() {
    let h = start(Remote::new(), Setup::new(), claim_once("ANALYSIS"));
    h.wait("the result report", |reqs| reqs.iter().any(is_result));
    let reqs = h.requests();
    let res = reqs.iter().find(|r| is_result(r)).unwrap();
    assert_eq!(res.url, "/worker/tasks/1/result");
    let b = body(res);
    assert_eq!(b["status"], "COMPLETED");
    assert_eq!(b["workerId"], WORKER_ID);
    assert!(!b["markdownResult"].as_str().unwrap().is_empty());
    assert_eq!(res.header("X-Worker-API-Key"), Some("k"));
}

/// A claim of `kind` stops the worker without processing or reporting it.
fn assert_fail_stop(setup: Setup, kind: &'static str) {
    let mut h = start(Remote::new(), setup, claim_once(kind));
    let outcome = h.runner_outcome();
    assert_eq!(
        outcome,
        Err(format!(
            "claimed a task of a kind this worker does not implement: {kind} (task 1)"
        ))
    );
    // let any request still in flight land before counting (the runner already returned)
    std::thread::sleep(Duration::from_millis(200));
    let reqs = h.requests();
    assert_eq!(
        reqs.iter().filter(|r| is_next_task(r)).count(),
        1,
        "polled again after the foreign claim"
    );
    assert_eq!(reqs.iter().filter(|r| is_result(r)).count(), 0);
    assert!(
        !h.dead_dir().join(format!("{WORKER_ID}.jsonl")).exists(),
        "the foreign task must not be reported or dead-lettered"
    );
    assert!(
        h.docker_calls().is_empty(),
        "docker ran for a foreign claim"
    );
}

#[test]
fn design_claim_still_stops_the_worker() {
    // every implemented kind configured: DESIGN is still not one of them
    assert_fail_stop(Setup::deploy(), "DESIGN");
}

#[test]
fn deploy_claim_stops_an_analysis_only_worker() {
    // implemented, but not configured: the worker has no deploy settings to run it with
    assert_fail_stop(Setup::new(), "DEPLOY");
}

#[test]
fn heartbeat_omits_session_state_while_undetermined() {
    // No token, no credentials file, and fake-claude's `auth status` prints no `loggedIn`:
    // the probe cannot decide, so no heartbeat may say `claudeSessionOk: false`.
    let mut setup = Setup::new();
    setup.timings.auth_check = Duration::from_millis(100);
    let h = start(Remote::new(), setup, |r, _| {
        if is_next_task(r) {
            return (204, String::new());
        }
        (200, "{}".into())
    });
    h.wait("twenty heartbeats", |reqs| {
        reqs.iter().filter(|r| r.url == "/worker/heartbeat").count() >= 20
    });
    for hb in h
        .requests()
        .iter()
        .filter(|r| r.url == "/worker/heartbeat")
        .map(body)
    {
        assert!(hb.get("claudeSessionOk").is_none(), "{hb}");
        assert!(hb.get("claudeAuthMethod").is_none(), "{hb}");
    }
}

#[test]
fn result_5xx_is_dead_lettered_then_replayed() {
    let fail = Arc::new(AtomicBool::new(true));
    let ok_results = Arc::new(AtomicUsize::new(0));
    let (fail2, ok2) = (fail.clone(), ok_results.clone());
    let inner = claim_once("ANALYSIS");
    let handler = move |r: &Recorded, remote: &str| {
        if is_result(r) {
            if fail2.load(Ordering::SeqCst) {
                return (500, "down".into());
            }
            ok2.fetch_add(1, Ordering::SeqCst);
            return (200, "{}".into());
        }
        inner(r, remote)
    };
    let h = start(Remote::new(), Setup::new(), handler);
    let dl = DeadLetter::new(&h.dead_dir(), WORKER_ID);
    h.wait("the report to land in the dead-letter file", |_| {
        dl.pending_count() == 1
    });
    assert!(h.count("/result") >= 3, "retried before giving up");
    fail.store(false, Ordering::SeqCst);
    h.wait("the replayed report to be accepted", |_| {
        ok_results.load(Ordering::SeqCst) >= 1
    });
    h.wait("the dead-letter file to empty", |_| dl.pending_count() == 0);
}

#[test]
fn no_polling_while_processing() {
    let mut setup = Setup::new();
    setup.env = vec![("FAKE_CLAUDE_SLEEP_MS", "1500".to_string())];
    let h = start(Remote::new(), setup, claim_once("ANALYSIS"));
    h.wait("the result report", |reqs| reqs.iter().any(is_result));
    let reqs = h.requests();
    let result_at = reqs.iter().position(is_result).unwrap();
    // claim_once serves the task on the first next-task poll, so the claiming poll is the only
    // legitimate one before the result. The task runs for 1.5 s, so any further poll before the
    // result was made while it was being processed.
    let polls_before_result = reqs[..result_at].iter().filter(|r| is_next_task(r)).count();
    assert_eq!(
        polls_before_result, 1,
        "next-task was polled while the task was being processed"
    );
}

// ---- deploy and undeploy -------------------------------------------------------------------

fn is_deploy_log(r: &Recorded) -> bool {
    r.url == "/worker/tasks/1/deploy-log"
}

fn is_active_list(r: &Recorded) -> bool {
    r.url == "/worker/active-worktree-tasks"
}

fn positions(reqs: &[Recorded], pred: impl Fn(&Recorded) -> bool) -> Vec<usize> {
    reqs.iter()
        .enumerate()
        .filter(|(_, r)| pred(r))
        .map(|(i, _)| i)
        .collect()
}

#[test]
fn deploy_claim_is_processed_and_reported() {
    let h = start(
        remote_with_dockerfile(),
        Setup::deploy(),
        claim_once("DEPLOY"),
    );
    h.wait("the result report", |reqs| reqs.iter().any(is_result));
    let reqs = h.requests();
    let result_at = reqs.iter().position(is_result).unwrap();
    assert_eq!(reqs[result_at].url, "/worker/tasks/1/result");
    let res = body(&reqs[result_at]);
    assert_eq!(res["status"], "DEPLOYED", "{res}");
    assert_eq!(res["workerId"], WORKER_ID);
    assert_eq!(res["deployUrl"], "http://deploy-host.example.test:19000");
    assert!(!reqs[result_at].body.contains(SECRET));

    // the build-log relay: chunks numbered from 0 in the order sent, each ending in a line
    // break (Java `line + "\n"`), all before the result
    let chunks = positions(&reqs, is_deploy_log);
    assert!(chunks.len() >= 3, "{} chunks", chunks.len());
    let mut relayed = String::new();
    for (n, at) in chunks.iter().enumerate() {
        let chunk = body(&reqs[*at]);
        assert_eq!(chunk["seq"], n, "{chunk}");
        let content = chunk["content"].as_str().unwrap();
        assert!(content.ends_with('\n'), "{content:?}");
        assert!(*at < result_at, "a log chunk after the result");
        relayed.push_str(content);
    }
    assert!(relayed.contains("Successfully built abc"), "{relayed}");
    assert!(relayed.contains("DB_PASSWORD=•••"), "{relayed}");
    assert!(!relayed.contains(SECRET), "{relayed}");

    let subs: Vec<String> = h.docker_calls().into_iter().map(|c| c[0].clone()).collect();
    for sub in ["build", "run", "update"] {
        assert!(subs.iter().any(|s| s == sub), "no docker {sub}: {subs:?}");
    }
}

#[test]
fn undeploy_claim_is_processed_and_reported() {
    let h = start(Remote::new(), Setup::deploy(), claim_once("UNDEPLOY"));
    h.wait("the result report", |reqs| reqs.iter().any(is_result));
    let reqs = h.requests();
    let res = body(reqs.iter().find(|r| is_result(r)).unwrap());
    assert_eq!(res["status"], "PR_CREATED", "{res}");
    assert_eq!(res["workerId"], WORKER_ID);
    assert_eq!(res["deployLog"], "container netis-task-1 중지/제거");
    assert_eq!(h.docker_calls(), vec![vec!["rm", "-f", "netis-task-1"]]);
    assert_eq!(reqs.iter().filter(|r| is_deploy_log(r)).count(), 0);
}

#[test]
fn heartbeat_continues_during_long_deploy() {
    let mut setup = Setup::deploy();
    setup.docker_script["build"] =
        json!([{"exit": 0, "stdout": "Successfully built abc\n", "sleepMs": 1500}]);
    let h = start(remote_with_dockerfile(), setup, claim_once("DEPLOY"));
    h.wait("the result report", |reqs| reqs.iter().any(is_result));
    let reqs = h.requests();
    let claim_at = reqs.iter().position(is_next_task).unwrap();
    let result_at = reqs.iter().position(is_result).unwrap();
    assert_eq!(body(&reqs[result_at])["status"], "DEPLOYED");
    let during = &reqs[claim_at..result_at];
    // a heartbeat every 50 ms over a deploy of at least 1.5 s
    let beats = during
        .iter()
        .filter(|r| r.url == "/worker/heartbeat")
        .count();
    assert!(beats >= 10, "only {beats} heartbeats during the deploy");
    assert_eq!(
        during.iter().filter(|r| is_next_task(r)).count(),
        1,
        "next-task was polled while the deploy ran"
    );
}

// ---- kinds and supports ----------------------------------------------------------------------

/// The first claim request of a worker set up by `setup` (nothing to claim).
fn first_poll_url(setup: Setup) -> String {
    let h = start(Remote::new(), setup, |r, _| {
        if is_next_task(r) {
            return (204, String::new());
        }
        (200, "{}".into())
    });
    h.wait("a next-task poll", |reqs| reqs.iter().any(is_next_task));
    h.requests().into_iter().find(is_next_task).unwrap().url
}

#[test]
fn supports_sent_only_when_deploy_is_configured() {
    let url = first_poll_url(Setup::deploy());
    assert!(
        url.ends_with("&kinds=ANALYSIS,DEPLOY,UNDEPLOY&supports=deployOverrides"),
        "{url}"
    );
    // UNDEPLOY alone claims nothing that carries deploy overrides
    let undeploy_only = Setup {
        kinds: vec!["ANALYSIS", "UNDEPLOY"],
        ..Setup::deploy()
    };
    let url = first_poll_url(undeploy_only);
    assert!(url.ends_with("&kinds=ANALYSIS,UNDEPLOY"), "{url}");
    let url = first_poll_url(Setup::new());
    assert!(url.ends_with("&kinds=ANALYSIS"), "{url}");
}

/// A full worker environment whose deploy settings are all broken: no docker anywhere, a bad
/// port range, a bad time value and a Cloudflare provider without its token.
fn broken_deploy_env(kinds: &str, c: &Config) -> HashMap<String, String> {
    let root = c.home.parent().unwrap();
    let path = |p: &Path| p.to_string_lossy().into_owned();
    [
        ("WORKER_ID", WORKER_ID.to_string()),
        ("API_BASE_URL", c.api_base_url.clone()),
        ("WORKER_API_KEY", "k".to_string()),
        ("WORKER_VERSION", "t1".to_string()),
        ("WORKER_KINDS", kinds.to_string()),
        ("CLAUDE_CLI", path(&c.claude_cli)),
        ("REPOS_DIR", path(&c.repos_dir)),
        ("DEAD_LETTER_DIR", path(&c.dead_letter_dir)),
        ("DOCKER_BIN", path(&root.join("no-such-docker"))),
        ("PATH", path(&root.join("no-such-bin"))),
        ("DEPLOY_PORT_RANGE", "19000-oops".to_string()),
        ("DEPLOY_BUILD_TIMEOUT", "soon".to_string()),
        ("DEPLOY_PUBLIC_DNS_PROVIDER", "cloudflare".to_string()),
    ]
    .into_iter()
    .map(|(k, v)| (k.to_string(), v))
    .collect()
}

#[test]
fn analysis_only_config_ignores_broken_deploy_env() {
    let mut setup = Setup::new();
    setup.adjust = Some(Box::new(|c: Config| {
        // the same environment with the deploy kinds refuses to start
        let err = Config::from_env(&broken_deploy_env("ANALYSIS,DEPLOY,UNDEPLOY", &c), &c.home)
            .unwrap_err();
        assert!(err.contains("docker"), "{err}");
        let cfg = Config::from_env(&broken_deploy_env("ANALYSIS", &c), &c.home)
            .expect("an analysis-only worker starts");
        assert_eq!(cfg.kinds, ["ANALYSIS"]);
        assert_eq!(cfg.deploy, None);
        cfg
    }));
    let h = start(Remote::new(), setup, claim_once("ANALYSIS"));
    h.wait("the result report", |reqs| reqs.iter().any(is_result));
    let reqs = h.requests();
    let poll = reqs.iter().find(|r| is_next_task(r)).unwrap();
    assert!(poll.url.ends_with("&kinds=ANALYSIS"), "{}", poll.url);
    let res = body(reqs.iter().find(|r| is_result(r)).unwrap());
    assert_eq!(res["status"], "COMPLETED", "{res}");
}

// ---- leftover override copies ----------------------------------------------------------------

#[test]
fn stale_override_dirs_cleaned_once_after_startup() {
    let mut setup = Setup::deploy();
    setup.prepare = Some(Box::new(|root| {
        leftover_override(root, 5);
        leftover_override(root, 6);
    }));
    let startups = AtomicUsize::new(0);
    let h = start(Remote::new(), setup, move |r, _| {
        if r.url.starts_with("/worker/startup") {
            return if startups.fetch_add(1, Ordering::SeqCst) == 0 {
                (500, "boom".into())
            } else {
                (200, "{}".into())
            };
        }
        if is_active_list(r) {
            return (200, json!([{"id": 5, "status": "DEPLOYING"}]).to_string());
        }
        if is_next_task(r) {
            return (204, String::new());
        }
        (200, "{}".into())
    });
    let stale = override_root(&h.root).join("task-6");
    h.wait("the stale copy to go, then five more polls", |reqs| {
        let Some(at) = reqs.iter().position(is_active_list) else {
            return false;
        };
        !stale.exists() && reqs[at..].iter().filter(|r| is_next_task(r)).count() >= 5
    });
    let reqs = h.requests();
    let lists = positions(&reqs, is_active_list);
    assert_eq!(lists.len(), 1, "the sweep ran again after it succeeded");
    let last_startup = reqs
        .iter()
        .rposition(|r| r.url.starts_with("/worker/startup"))
        .unwrap();
    let first_poll = reqs.iter().position(is_next_task).unwrap();
    assert!(
        last_startup < lists[0] && lists[0] < first_poll,
        "the sweep must follow the startup notice and come before the first claim request"
    );
    let kept = override_root(&h.root).join("task-5");
    assert!(
        kept.join("WEB-INF").join("db.properties").exists(),
        "the copy of an active task was removed"
    );
}

#[test]
fn stale_cleanup_retries_until_api_ok_and_claims_meanwhile() {
    // a deploy worker; the claim it keeps taking meanwhile is an analysis
    let mut setup = Setup::deploy();
    setup.prepare = Some(Box::new(|root| {
        leftover_override(root, 7);
    }));
    let lists = AtomicUsize::new(0);
    let claims = AtomicUsize::new(0);
    let h = start(Remote::new(), setup, move |r, remote| {
        if is_active_list(r) {
            return if lists.fetch_add(1, Ordering::SeqCst) < 2 {
                (500, "down".into())
            } else {
                (200, "[]".into())
            };
        }
        if is_next_task(r) {
            return if claims.fetch_add(1, Ordering::SeqCst) == 0 {
                (200, claim_json(remote, "ANALYSIS"))
            } else {
                (204, String::new())
            };
        }
        (200, "{}".into())
    });
    h.wait("the third sweep, then three more polls", |reqs| {
        let lists = positions(reqs, is_active_list);
        lists.len() >= 3 && reqs[lists[2]..].iter().filter(|r| is_next_task(r)).count() >= 3
    });
    let reqs = h.requests();
    let lists = positions(&reqs, is_active_list);
    assert_eq!(lists.len(), 3, "the sweep ran again after it succeeded");
    assert!(
        !override_root(&h.root).join("task-7").exists(),
        "the leftover copy survived the successful sweep"
    );
    let first_poll = reqs.iter().position(is_next_task).unwrap();
    let result_at = reqs.iter().position(is_result).unwrap();
    assert!(
        lists[0] < first_poll && first_poll < lists[1],
        "no claim request after the first failed sweep"
    );
    assert!(
        result_at < lists[1],
        "the claim was not processed while the sweep kept failing"
    );
    assert_eq!(body(&reqs[result_at])["status"], "COMPLETED");
}

#[test]
fn deploy_kinds_without_deploy_settings_refuse_to_start() {
    // a hand-built config; `Config::from_env` always reads the settings for these kinds
    let setup = Setup {
        kinds: ALL_KINDS.to_vec(),
        ..Setup::new()
    };
    let mut h = start(Remote::new(), setup, |_, _| (200, "{}".into()));
    assert_eq!(
        h.runner_outcome(),
        Err("DEPLOY/UNDEPLOY configured without deploy settings".into())
    );
    assert!(h.requests().is_empty(), "the worker talked to the API");
}

#[test]
fn analysis_only_worker_never_sweeps_override_copies() {
    // Ruling 18: only a worker that takes DEPLOY sweeps; UNDEPLOY makes no copies either
    let undeploy_only = Setup {
        kinds: vec!["ANALYSIS", "UNDEPLOY"],
        ..Setup::deploy()
    };
    for (what, mut setup) in [("analysis-only", Setup::new()), ("undeploy", undeploy_only)] {
        setup.prepare = Some(Box::new(|root| {
            leftover_override(root, 7);
        }));
        // an empty active list: a sweep would delete the copy
        let h = start(Remote::new(), setup, |r, _| {
            if is_active_list(r) {
                return (200, "[]".into());
            }
            if is_next_task(r) {
                return (204, String::new());
            }
            (200, "{}".into())
        });
        h.wait("ten polls", |reqs| {
            reqs.iter().filter(|r| is_next_task(r)).count() >= 10
        });
        assert_eq!(
            h.count("/worker/active-worktree-tasks"),
            0,
            "{what}: asked for the active list"
        );
        let copy = override_root(&h.root).join("task-7");
        assert!(
            copy.join("WEB-INF").join("db.properties").exists(),
            "{what}: the override copy was touched"
        );
    }
}

#[test]
fn relay_seq_restarts_for_each_deploy_and_adds_one_line_break() {
    let claims = AtomicUsize::new(0);
    let h = start(
        remote_with_dockerfile(),
        Setup::deploy(),
        move |r, remote| {
            if is_next_task(r) {
                let n = claims.fetch_add(1, Ordering::SeqCst);
                if n < 2 {
                    return (200, claim_json_for(n as i64 + 1, remote, "DEPLOY"));
                }
                return (204, String::new());
            }
            (200, "{}".into())
        },
    );
    h.wait("both results", |reqs| {
        reqs.iter().filter(|r| is_result(r)).count() >= 2
    });
    let reqs = h.requests();
    let chunks_of = |id: i64| -> Vec<(i64, String)> {
        let url = format!("/worker/tasks/{id}/deploy-log");
        reqs.iter()
            .filter(|r| r.url == url)
            .map(|r| {
                let chunk = body(r);
                let seq = chunk["seq"].as_i64().unwrap();
                (seq, chunk["content"].as_str().unwrap().to_string())
            })
            .collect()
    };
    let (first, second) = (chunks_of(1), chunks_of(2));
    for (id, chunks) in [(1, &first), (2, &second)] {
        assert!(chunks.len() >= 3, "task {id}: {} chunks", chunks.len());
        let seqs: Vec<i64> = chunks.iter().map(|(seq, _)| *seq).collect();
        let expected: Vec<i64> = (0..seqs.len() as i64).collect();
        assert_eq!(
            seqs, expected,
            "task {id}: seq must count from 0 per deploy"
        );
    }
    for id in [1, 2] {
        let res = reqs
            .iter()
            .find(|r| r.url == format!("/worker/tasks/{id}/result"))
            .unwrap();
        assert_eq!(body(res)["status"], "DEPLOYED", "task {id}");
    }

    // the second deploy relays the same texts as the first (its task id aside)
    let texts: Vec<String> = first.iter().map(|(_, c)| c.clone()).collect();
    let second_texts: Vec<String> = second
        .iter()
        .map(|(_, c)| {
            c.replace("netis-task-2", "netis-task-1")
                .replace("task=2", "task=1")
        })
        .collect();
    assert_eq!(second_texts, texts);

    // exactly one line break is added to every relayed text (Java `line + "\n"`): a line ends
    // in one, and a text that brings its own break (Java's sink gets those too) ends in two
    for line in ["Step 1/2 : FROM base", "Successfully built abc"] {
        assert!(texts.contains(&format!("{line}\n")), "{line}: {texts:#?}");
    }
    let health = "\n[헬스체크: 최대 3초 — 생존 확인 + HTTP readiness(/)]\n";
    assert!(texts.contains(&format!("{health}\n")), "{texts:#?}");
    for text in &texts {
        assert!(text.ends_with('\n'), "{text:?}");
        assert!(!text.ends_with("\n\n\n"), "{text:?}");
    }
}
