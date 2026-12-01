//! The run loop takes `CLOSE` claims when, and only when, `CLOSE` is a configured kind: the claim
//! URL (`supports`), the startup lines and the dispatch. A worker configured for the earlier kinds
//! behaves exactly as before.
#![cfg(feature = "test-bins")]

mod common;

use common::TempDir;
use common::deploy::fake_deploy_config;
use common::http::{FakeServer, Recorded};
use netis_worker_rs::close::PATCH_REFUSED;
use netis_worker_rs::config::{CloseConfig, Config};
use netis_worker_rs::runner::{
    self, CLOSE_WITHOUT_VAULT_WARNING, Level, RunOptions, StartupLine, Timings, startup_lines,
    supports_for,
};
use serde_json::{Value, json};
use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

fn close_config(vault: Option<PathBuf>) -> CloseConfig {
    CloseConfig {
        vault_dir: vault,
        note_folder: "HamonSoft/netisMaker".into(),
        merge_method: "merge".into(),
        note_model: "sonnet".into(),
        note_timeout: Duration::from_secs(60),
        artifact_search_dirs: vec!["/app".into()],
        artifact_copy_timeout: Duration::from_secs(60),
        artifact_upload_timeout: Duration::from_secs(60),
        gitlab_token: None,
        github_pat: None,
        test_only_project: None,
        branch_prefix: "netismaker/".into(),
    }
}

/// A config for `kinds`; deploy settings when a deploy-side kind is among them, close settings
/// (with or without a vault folder) when `CLOSE` is.
fn config(root: &TempDir, server: &FakeServer, kinds: &[&str], vault: bool) -> Config {
    let home = root.path().join("home");
    std::fs::create_dir_all(&home).unwrap();
    let vault_dir = root.path().join("vault");
    std::fs::create_dir_all(&vault_dir).unwrap();
    let has = |k: &str| kinds.contains(&k);
    Config {
        worker_id: "w-close".to_string(),
        api_base_url: server.base_url.clone(),
        api_key: "k".to_string(),
        kinds: kinds.iter().map(|k| k.to_string()).collect(),
        version: "t1".to_string(),
        repos_dir: root.path().join("repos"),
        dead_letter_dir: root.path().join("dead"),
        claude_cli: env!("CARGO_BIN_EXE_fake-claude").into(),
        github_pat: None,
        gitlab_token: None,
        auth_check_interval: Duration::from_secs(3600),
        home,
        deploy: (has("DEPLOY") || has("UNDEPLOY") || has("CLOSE"))
            .then(|| fake_deploy_config(root.path())),
        close: has("CLOSE").then(|| close_config(vault.then_some(vault_dir))),
    }
}

fn timings() -> Timings {
    Timings {
        poll: Duration::from_millis(20),
        heartbeat: Duration::from_millis(200),
        replay: Duration::from_secs(3600),
        auth_check: Duration::from_secs(3600),
        backoff: vec![Duration::from_millis(1)],
        analysis_timeout: Duration::from_secs(60),
    }
}

fn options() -> RunOptions {
    let mut env: HashMap<String, String> = HashMap::new();
    for key in ["SystemRoot", "PATH"] {
        if let Ok(v) = std::env::var(key) {
            env.insert(key.to_string(), v);
        }
    }
    RunOptions {
        env,
        os_env: None,
        docker: None,
    }
}

/// A running worker; stopped and joined by `finish`.
struct Running {
    stop: Arc<AtomicBool>,
    handle: std::thread::JoinHandle<Result<(), String>>,
}

impl Running {
    fn start(config: Config) -> Running {
        let stop = Arc::new(AtomicBool::new(false));
        let stop2 = stop.clone();
        let handle =
            std::thread::spawn(move || runner::run_with(config, timings(), stop2, options()));
        Running { stop, handle }
    }

    fn finish(self) -> Result<(), String> {
        self.stop.store(true, Ordering::Relaxed);
        self.handle.join().expect("runner thread")
    }
}

fn wait_for(server: &FakeServer, what: &str, found: impl Fn(&[Recorded]) -> bool) {
    let deadline = Instant::now() + Duration::from_secs(30);
    while !found(&server.requests()) {
        assert!(Instant::now() < deadline, "timed out waiting for {what}");
        std::thread::sleep(Duration::from_millis(10));
    }
}

/// The first claim URL of a worker with `kinds` (nothing to claim).
fn first_claim_url(kinds: &[&str]) -> String {
    let server = FakeServer::start(|r| {
        if r.url.starts_with("/worker/next-task") {
            (204, String::new())
        } else {
            (200, "{}".into())
        }
    });
    let root = TempDir::new("close-runner-url");
    let running = Running::start(config(&root, &server, kinds, true));
    wait_for(&server, "a claim", |reqs| {
        reqs.iter().any(|r| r.url.starts_with("/worker/next-task"))
    });
    assert_eq!(running.finish(), Ok(()));
    server
        .requests()
        .iter()
        .find(|r| r.url.starts_with("/worker/next-task"))
        .map(|r| r.url.clone())
        .unwrap()
}

#[test]
fn supports_tokens_follow_kinds() {
    let k = |kinds: &[&str]| kinds.iter().map(|s| s.to_string()).collect::<Vec<_>>();
    // the four combinations of DEPLOY and CLOSE; closePatch never
    assert_eq!(supports_for(&k(&["ANALYSIS"])), Vec::<&str>::new());
    assert_eq!(
        supports_for(&k(&["ANALYSIS", "UNDEPLOY"])),
        Vec::<&str>::new()
    );
    assert_eq!(
        supports_for(&k(&["ANALYSIS", "DEPLOY", "UNDEPLOY"])),
        ["deployOverrides"]
    );
    assert_eq!(supports_for(&k(&["CLOSE"])), ["closeKeepBranch"]);
    assert_eq!(
        supports_for(&k(&["DEPLOY", "CLOSE"])),
        ["closeKeepBranch", "deployOverrides"]
    );
    for kinds in [
        &["ANALYSIS"][..],
        &["DEPLOY"],
        &["CLOSE"],
        &["ANALYSIS", "DEPLOY", "UNDEPLOY", "CLOSE"],
    ] {
        assert!(!supports_for(&k(kinds)).contains(&"closePatch"));
    }
    // and on the wire
    let base = "/worker/next-task?workerId=w-close&kinds=";
    assert_eq!(first_claim_url(&["ANALYSIS"]), format!("{base}ANALYSIS"));
    assert_eq!(
        first_claim_url(&["DEPLOY"]),
        format!("{base}DEPLOY&supports=deployOverrides")
    );
    assert_eq!(
        first_claim_url(&["CLOSE"]),
        format!("{base}CLOSE&supports=closeKeepBranch")
    );
    assert_eq!(
        first_claim_url(&["DEPLOY", "CLOSE"]),
        format!("{base}DEPLOY,CLOSE&supports=closeKeepBranch,deployOverrides")
    );
}

fn lines(level: Level, text: &str) -> StartupLine {
    StartupLine {
        level,
        text: text.to_string(),
    }
}

/// The configuration the live Rust worker runs today: its claim URL and startup lines are the
/// ones it had before CLOSE existed (the same lines as the 2026-12-01 run before the change).
#[test]
fn analysis_only_config_unchanged() {
    let server = FakeServer::start(|_| (200, "{}".into()));
    let root = TempDir::new("close-runner-unchanged");

    // analysis only: one line, no supports
    let analysis = config(&root, &server, &["ANALYSIS"], true);
    assert_eq!(
        startup_lines(&analysis),
        [lines(
            Level::Info,
            "worker-rs started: id=w-close kinds=ANALYSIS"
        )]
    );
    assert_eq!(
        first_claim_url(&["ANALYSIS"]),
        "/worker/next-task?workerId=w-close&kinds=ANALYSIS"
    );

    // the live configuration
    let live = config(&root, &server, &["ANALYSIS", "DEPLOY", "UNDEPLOY"], true);
    assert_eq!(
        startup_lines(&live),
        [
            lines(
                Level::Info,
                "worker-rs started: id=w-close kinds=ANALYSIS,DEPLOY,UNDEPLOY"
            ),
            lines(Level::Info, "미리 빌드 도구: 없음"),
            lines(
                Level::Info,
                "배포 docker 데몬: 원격 DOCKER_HOST 사용, publicHost=deploy-host.example.test"
            ),
        ]
    );
    assert_eq!(
        first_claim_url(&["ANALYSIS", "DEPLOY", "UNDEPLOY"]),
        "/worker/next-task?workerId=w-close&kinds=ANALYSIS,DEPLOY,UNDEPLOY&supports=deployOverrides"
    );
}

#[test]
fn close_without_vault_warns_at_startup() {
    let server = FakeServer::start(|_| (200, "{}".into()));
    let root = TempDir::new("close-runner-vault");
    let without = startup_lines(&config(&root, &server, &["CLOSE"], false));
    let warnings: Vec<&StartupLine> = without.iter().filter(|l| l.level == Level::Warn).collect();
    assert_eq!(warnings.len(), 1, "{without:?}");
    assert_eq!(warnings[0].text, CLOSE_WITHOUT_VAULT_WARNING);
    assert!(without.contains(&lines(
        Level::Info,
        "worker-rs started: id=w-close kinds=CLOSE"
    )));
    // with a vault, or without CLOSE, there is no such line
    for (kinds, vault) in [(&["CLOSE"][..], true), (&["ANALYSIS", "DEPLOY"], false)] {
        let all = startup_lines(&config(&root, &server, kinds, vault));
        assert!(
            all.iter().all(|l| l.text != CLOSE_WITHOUT_VAULT_WARNING),
            "{all:?}"
        );
    }

    // startup continues: the worker still reports and polls
    let server = FakeServer::start(|r| {
        if r.url.starts_with("/worker/next-task") {
            (204, String::new())
        } else {
            (200, "{}".into())
        }
    });
    let running = Running::start(config(&root, &server, &["CLOSE"], false));
    wait_for(&server, "a poll", |reqs| {
        reqs.iter().any(|r| r.url.starts_with("/worker/next-task"))
    });
    assert_eq!(running.finish(), Ok(()));
}

fn close_claim(patch: bool) -> Value {
    let mut claim = json!({
        "id": 7, "kind": "CLOSE", "githubRepo": "acme/widgets", "githubBranch": "main",
        "title": "t", "headBranch": "netismaker/task-7", "headSha": "abc1234", "prNumber": 3,
    });
    if patch {
        claim["closePatch"] = json!({});
    }
    claim
}

/// Serves `claim` once, then nothing; every other request is answered `{}`.
fn serve_once(claim: Value) -> FakeServer {
    let claims = AtomicUsize::new(0);
    let claim = Mutex::new(claim);
    FakeServer::start(move |r| {
        if r.url.starts_with("/worker/next-task") {
            if claims.fetch_add(1, Ordering::SeqCst) == 0 {
                return (200, claim.lock().unwrap().to_string());
            }
            return (204, String::new());
        }
        (200, "{}".into())
    })
}

#[test]
fn close_kind_dispatches_to_close_flow() {
    // a partial-patch claim is refused by the close flow before anything is done, and the
    // refusal is reported as the close failure
    let server = serve_once(close_claim(true));
    let root = TempDir::new("close-runner-dispatch");
    let running = Running::start(config(&root, &server, &["CLOSE"], true));
    wait_for(&server, "the close result", |reqs| {
        reqs.iter().any(|r| r.url == "/worker/tasks/7/result")
    });
    assert_eq!(running.finish(), Ok(()));
    let reqs = server.requests();
    let result = reqs
        .iter()
        .find(|r| r.url == "/worker/tasks/7/result")
        .unwrap();
    let body: Value = serde_json::from_str(&result.body).unwrap();
    assert_eq!(body["status"], "CLOSE_FAILED", "{body}");
    assert_eq!(body["failureReason"], PATCH_REFUSED, "{body}");
    // nothing irreversible was asked for: no progress report, no host call
    assert!(
        reqs.iter().all(|r| !r.url.contains("close-progress")),
        "{:?}",
        reqs.iter().map(|r| &r.url).collect::<Vec<_>>()
    );
}

#[test]
fn close_claim_is_fatal_for_a_worker_not_configured_for_it() {
    let server = serve_once(close_claim(false));
    let root = TempDir::new("close-runner-foreign");
    let running = Running::start(config(
        &root,
        &server,
        &["ANALYSIS", "DEPLOY", "UNDEPLOY"],
        true,
    ));
    let outcome = {
        let deadline = Instant::now() + Duration::from_secs(30);
        while !running.handle.is_finished() {
            assert!(Instant::now() < deadline, "the worker did not stop");
            std::thread::sleep(Duration::from_millis(10));
        }
        running.finish()
    };
    assert_eq!(
        outcome,
        Err(runner::fatal_wrong_kind("CLOSE", 7)),
        "a worker without CLOSE must not process it"
    );
    assert!(
        server
            .requests()
            .iter()
            .all(|r| !r.url.starts_with("/worker/tasks/7")),
        "nothing is reported for a task this worker did not take"
    );
}

/// Java `LocalDate.now(Clock.system(ZoneId.of("Asia/Seoul")))`: the Seoul calendar date, not the
/// UTC one (the note file name and the progress note carry it).
#[test]
fn close_date_is_the_seoul_date() {
    use time::macros::{date, datetime};
    let seoul = netis_worker_rs::close::seoul_date;
    assert_eq!(
        seoul(datetime!(2026-11-30 14:59:59 UTC)),
        date!(2026 - 11 - 30)
    );
    assert_eq!(
        seoul(datetime!(2026-11-30 15:00:00 UTC)),
        date!(2026 - 12 - 01)
    );
    assert_eq!(
        seoul(datetime!(2026-12-01 00:30:00 +09:00)),
        date!(2026 - 12 - 01)
    );
    assert_eq!(
        seoul(datetime!(2026-12-01 23:59:59 -08:00)),
        date!(2026 - 12 - 02)
    );
    // the runner hands the close flow this clock
    let today = netis_worker_rs::close::seoul_today();
    let now = time::OffsetDateTime::now_utc();
    assert!((today - seoul(now)).whole_days().abs() <= 1);
}

/// The configured tokens of a worker are hidden in the panic line, whatever their shape.
#[test]
fn run_registers_the_configured_tokens_for_the_panic_hook() {
    let server = FakeServer::start(|r| {
        if r.url.starts_with("/worker/next-task") {
            (204, String::new())
        } else {
            (200, "{}".into())
        }
    });
    let root = TempDir::new("close-runner-tokens");
    let mut cfg = config(&root, &server, &["CLOSE"], true);
    cfg.gitlab_token = Some("plain-gitlab-token-qzxg".to_string());
    cfg.close.as_mut().unwrap().github_pat = Some("plain-github-token-qzxh".to_string());
    let running = Running::start(cfg);
    wait_for(&server, "a poll", |reqs| {
        reqs.iter().any(|r| r.url.starts_with("/worker/next-task"))
    });
    assert_eq!(running.finish(), Ok(()));
    let line = netis_worker_rs::log::panic_line(
        "boom plain-gitlab-token-qzxg and plain-github-token-qzxh",
        None,
    );
    assert_eq!(line, "worker-rs fatal: panic: boom *** and ***");
}
