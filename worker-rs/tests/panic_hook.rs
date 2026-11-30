//! While a claim is processed, the panic hook masks that claim's secret env values: a std panic
//! message can quote its input, and the hook runs before any catch. Single test in its own
//! binary: it replaces the process-wide panic hook.
#![cfg(feature = "test-bins")]

mod common;

use common::TempDir;
use common::git::{Remote, git};
use common::http::FakeServer;
use netis_worker_rs::config::{Config, DeployConfig};
use netis_worker_rs::docker::Docker;
use netis_worker_rs::log;
use netis_worker_rs::runner::{self, RunOptions, Timings};
use serde_json::{Value, json};
use std::collections::{BTreeMap, HashMap};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

const SECRET: &str = "fake-password-zqxv";
const BRANCH: &str = "feature/x";

/// A std panic whose message quotes its input: `unwrap` on an error that carries the text
/// (``called `Result::unwrap()` on an `Err` value: "not a number: <text>"``).
fn panic_quoting(text: &str) -> i32 {
    text.parse::<i32>()
        .map_err(|_| format!("not a number: {text}"))
        .unwrap()
}

fn quoted_secret() -> String {
    format!("db={SECRET}")
}

#[test]
fn panic_while_processing_a_claim_is_logged_with_its_secrets_masked() {
    // the hook body `main` installs, collected (and printed, so a failing assertion of this
    // test still shows its message)
    let lines: Arc<Mutex<Vec<String>>> = Arc::default();
    let sink = lines.clone();
    std::panic::set_hook(Box::new(move |info| {
        let line = log::panic_hook_line(info);
        eprintln!("{line}");
        sink.lock().unwrap().push(line);
    }));

    let remote = Remote::new();
    git(&remote.work, &["checkout", "-b", BRANCH, "main"]);
    std::fs::write(remote.work.join("Dockerfile"), "FROM base\nEXPOSE 8080\n").unwrap();
    git(&remote.work, &["add", "-A"]);
    git(&remote.work, &["commit", "-m", "dockerfile"]);
    git(&remote.work, &["push", "origin", BRANCH]);

    let claims = AtomicUsize::new(0);
    let remote_url = remote.url();
    let server = FakeServer::start(move |r| {
        if r.url.starts_with("/worker/next-task") {
            if claims.fetch_add(1, Ordering::SeqCst) == 0 {
                let claim = json!({
                    "id": 1, "kind": "DEPLOY", "githubRepo": "acme/widgets",
                    "githubBranch": "main", "title": "t", "gitUrl": remote_url,
                    "headBranch": BRANCH,
                    "envVars": [{"key": "DB_PASSWORD", "value": SECRET, "secret": true}],
                });
                return (200, claim.to_string());
            }
            return (204, String::new());
        }
        (200, "{}".into())
    });

    let root = TempDir::new("panic-hook");
    let home = root.path().join("home");
    std::fs::create_dir_all(&home).unwrap();
    let config = Config {
        worker_id: "w-panic".to_string(),
        api_base_url: server.base_url.clone(),
        api_key: "k".to_string(),
        kinds: ["ANALYSIS", "DEPLOY", "UNDEPLOY"]
            .map(String::from)
            .to_vec(),
        version: "t1".to_string(),
        repos_dir: root.path().join("repos"),
        dead_letter_dir: root.path().join("dead"),
        claude_cli: env!("CARGO_BIN_EXE_fake-claude").into(),
        github_pat: None,
        gitlab_token: None,
        auth_check_interval: Duration::from_secs(3600),
        home,
        deploy: Some(DeployConfig {
            docker_bin: PathBuf::from(env!("CARGO_BIN_EXE_fake-docker")),
            worktree_root: root.path().join("worktrees"),
            public_host: "deploy-host.example.test".to_string(),
            port_from: 19000,
            port_to: 19099,
            default_port: 8080,
            build_timeout: Duration::from_secs(60),
            dockerfile_timeout: Duration::from_secs(120),
            prebuild_timeout: Duration::from_secs(60),
            healthcheck_seconds: 3,
            readiness_seconds: 3,
            readiness_path: "/".to_string(),
            public_access: false,
            base_domain: "apps.example.test".to_string(),
            slug_suffix: String::new(),
            network: "netis-deploy".to_string(),
            dns: None,
            toolchains: BTreeMap::new(),
            remote_daemon: true,
        }),
    };
    let script: Value = json!({
        "run": [{"exit": 0, "stdout": "c0ffee123456\n"}],
        "inspect": [{"exit": 0, "stdout": "true 0\n"}],
    });
    // the readiness probe runs on the polling thread in the middle of the deploy
    let docker: runner::DockerSetup = Arc::new(move |d: Docker| {
        d.with_env(vec![("FAKE_DOCKER_SCRIPT".to_string(), script.to_string())])
            .with_probe(Box::new(|_url| panic_quoting(&quoted_secret())))
            .with_poll_interval(Duration::from_millis(1))
    });
    let mut env: HashMap<String, String> = HashMap::new();
    for key in ["SystemRoot", "PATH"] {
        if let Ok(v) = std::env::var(key) {
            env.insert(key.to_string(), v);
        }
    }
    let timings = Timings {
        poll: Duration::from_millis(20),
        heartbeat: Duration::from_millis(200),
        replay: Duration::from_secs(3600),
        auth_check: Duration::from_secs(3600),
        backoff: vec![Duration::from_millis(1)],
        analysis_timeout: Duration::from_secs(60),
    };
    let stop = Arc::new(AtomicBool::new(false));
    let stop2 = stop.clone();
    let opts = RunOptions {
        env,
        os_env: None,
        docker: Some(docker),
    };
    let handle = std::thread::spawn(move || runner::run_with(config, timings, stop2, opts));

    // a poll after the result: by then the claim's processing (and its guard) has ended
    let deadline = Instant::now() + Duration::from_secs(30);
    let result = loop {
        let reqs = server.requests();
        let result_at = reqs.iter().position(|r| r.url == "/worker/tasks/1/result");
        if let Some(at) = result_at
            && reqs[at..]
                .iter()
                .any(|r| r.url.starts_with("/worker/next-task"))
        {
            break reqs[at].clone();
        }
        if Instant::now() > deadline || handle.is_finished() {
            stop.store(true, Ordering::Relaxed);
            let urls: Vec<String> = reqs.iter().map(|r| r.url.clone()).collect();
            panic!("no result followed by a poll; requests: {urls:?}");
        }
        std::thread::sleep(Duration::from_millis(10));
    };
    stop.store(true, Ordering::Relaxed);
    let outcome = handle.join().expect("runner thread");
    assert_eq!(outcome, Ok(()));

    let reported: Value = serde_json::from_str(&result.body).unwrap();
    assert_eq!(reported["status"], "DEPLOY_FAILED", "{reported}");
    let reason = reported["failureReason"].as_str().unwrap();
    assert!(
        reason.starts_with("처리 중 예외: panic: called `Result::unwrap()`"),
        "{reason}"
    );
    assert!(!result.body.contains(SECRET), "{}", result.body);

    let logged: Vec<String> = lines
        .lock()
        .unwrap()
        .iter()
        .filter(|l| l.contains("not a number"))
        .cloned()
        .collect();
    assert_eq!(logged.len(), 1, "{logged:?}");
    assert!(
        logged[0].starts_with("worker-rs fatal: panic: called `Result::unwrap()`"),
        "{}",
        logged[0]
    );
    assert!(logged[0].contains("not a number: db=•••"), "{}", logged[0]);
    assert!(!logged[0].contains(SECRET), "{}", logged[0]);

    // after the claim its secrets are no longer applied: the same panic is logged as it is
    let caught = std::panic::catch_unwind(|| panic_quoting(&quoted_secret()));
    assert!(caught.is_err());
    let last = lines.lock().unwrap().last().cloned().unwrap();
    assert!(last.contains(&quoted_secret()), "{last}");
    drop(std::panic::take_hook());
}
