//! The run loop takes `CLOSE` claims when, and only when, `CLOSE` is a configured kind: the claim
//! URL (`supports`), the startup lines and the dispatch. A worker configured for the earlier kinds
//! behaves exactly as before.
#![cfg(feature = "test-bins")]

mod common;

use common::TempDir;
use common::deploy::fake_deploy_config;
use common::http::{FakeServer, Recorded};
use netis_worker_rs::close::PATCH_REFUSED;
use netis_worker_rs::config::{CloseConfig, ClosePatchConfig, Config, DnsConfig};
use netis_worker_rs::runner::{
    self, CLOSE_WITHOUT_VAULT_WARNING, Level, RunOptions, StartupLine, Timings,
    close_vault_not_a_folder_warning, startup_lines, supports_for,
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
        patch: ClosePatchConfig::default(),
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
        Running::start_with(config, options())
    }

    fn start_with(config: Config, opts: RunOptions) -> Running {
        let stop = Arc::new(AtomicBool::new(false));
        let stop2 = stop.clone();
        let handle = std::thread::spawn(move || runner::run_with(config, timings(), stop2, opts));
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
    cfg.deploy.as_mut().unwrap().dns = Some(DnsConfig {
        api_base: server.base_url.clone(),
        token: "plain-cloudflare-token-qzxi".to_string(),
        zone_id: "zone1".to_string(),
        tunnel_id: "tun-1".to_string(),
        owner_id: "w-close".to_string(),
    });
    let running = Running::start(cfg);
    wait_for(&server, "a poll", |reqs| {
        reqs.iter().any(|r| r.url.starts_with("/worker/next-task"))
    });
    assert_eq!(running.finish(), Ok(()));
    let line = netis_worker_rs::log::panic_line(
        "boom plain-gitlab-token-qzxg and plain-github-token-qzxh, dns plain-cloudflare-token-qzxi",
        None,
    );
    assert_eq!(line, "worker-rs fatal: panic: boom *** and ***, dns ***");
}

// ---- one normal close through the run loop ----

const CLOSE_TASK: i64 = 9000001;
/// `GITLAB_TOKEN` as the close settings hold it; the worker-level copy differs on purpose so the
/// fake GitLab can tell which one the closers were built with.
const CLOSE_GITLAB_TOKEN: &str = "close-gitlab-token-qzxa";
const WORKER_GITLAB_TOKEN: &str = "worker-gitlab-token-qzxb";
const CF_TOKEN: &str = "fake-cloudflare-token-qzxc";
const CLOSE_PROJECT: &str = "/api/v4/projects/acme%2Fwidgets";
const DNS_RECORDS: &str = "/zones/zone1/dns_records";
const DNS_HOST: &str = "task-9000001.apps.example.test";
const BUNDLE: &str = "/opt/netis-artifact/widgets-bundle.zip";
const ARTIFACT: &str = "widgets-task-9000001-0123456.zip";
const MERGE_COMMIT: &str = "89abcdef0123456789abcdef0123456789abcdef";

/// The fake API, GitLab and Cloudflare of [`one_close_runs_through_the_run_loop`]: serves the
/// claim put into the returned slot once (204 while it is empty), answers the close's requests
/// like a happy server; GitLab answers 401 to any other token than [`CLOSE_GITLAB_TOKEN`].
fn close_server() -> (FakeServer, Arc<Mutex<Option<Value>>>) {
    let slot: Arc<Mutex<Option<Value>>> = Arc::new(Mutex::new(None));
    let claim = slot.clone();
    let server = FakeServer::start(move |r| {
        let (method, url) = (r.method.as_str(), r.url.as_str());
        if url.starts_with("/worker/next-task") {
            return match claim.lock().unwrap().take() {
                Some(c) => (200, c.to_string()),
                None => (204, String::new()),
            };
        }
        if url == format!("/worker/tasks/{CLOSE_TASK}/artifact") && method == "GET" {
            return (404, String::new());
        }
        if url.starts_with(&format!("/worker/tasks/{CLOSE_TASK}/artifact?")) {
            let info = json!({"name": ARTIFACT, "sizeBytes": r.body.len(), "sha256": "ab"});
            return (200, info.to_string());
        }
        if let Some(rest) = url.strip_prefix(CLOSE_PROJECT) {
            if r.header("PRIVATE-TOKEN") != Some(CLOSE_GITLAB_TOKEN) {
                return (401, "{\"message\":\"401 Unauthorized\"}".into());
            }
            return match (method, rest) {
                ("GET", "/merge_requests/7") => (
                    200,
                    json!({"iid": 7, "state": "opened", "sha": "0123456789abcdef0123456789abcdef01234567",
                        "draft": false, "detailed_merge_status": "mergeable",
                        "has_conflicts": false, "title": "t", "target_branch": "main"})
                    .to_string(),
                ),
                ("PUT", "/merge_requests/7/merge") => (
                    200,
                    json!({"iid": 7, "state": "merged", "merge_commit_sha": MERGE_COMMIT})
                        .to_string(),
                ),
                ("GET", _) if rest.starts_with("/merge_requests?") => (200, "[]".into()),
                ("DELETE", _) if rest.starts_with("/repository/branches/") => (204, String::new()),
                _ => (599, "unexpected GitLab request".into()),
            };
        }
        if url.starts_with(DNS_RECORDS) {
            return match method {
                "GET" => (
                    200,
                    json!({"success": true, "result": [{"id": "rec-1", "name": DNS_HOST}]})
                        .to_string(),
                ),
                "DELETE" => (200, json!({"success": true, "result": {}}).to_string()),
                _ => (599, "unexpected Cloudflare request".into()),
            };
        }
        (200, "{}".into())
    });
    (server, slot)
}

/// One normal CLOSE claim through `run_with`, the way production wires it: the claim URL, the
/// close deps built by the run loop (one repos folder and one docker for the undeploy and the
/// artifact, the closers' token from the close settings, the Seoul date, the DNS registrar of the
/// deploy settings, the branch prefix of the close settings) and the result report.
#[test]
fn one_close_runs_through_the_run_loop() {
    use common::git::{Remote, git};
    use netis_worker_rs::close::seoul_today;
    use netis_worker_rs::docker::Docker;
    use std::fs;
    use std::path::Path;

    let root = TempDir::new("close-runner-normal");
    let (server, claim_slot) = close_server();

    // CLOSE only; the deploy settings carry the fake Cloudflare, the close settings their own
    // GitLab token and a branch prefix that is not the default
    let mut cfg = config(&root, &server, &["CLOSE"], true);
    cfg.gitlab_token = Some(WORKER_GITLAB_TOKEN.to_string());
    let deploy = cfg.deploy.as_mut().unwrap();
    deploy.dns = Some(DnsConfig {
        api_base: server.base_url.clone(),
        token: CF_TOKEN.to_string(),
        zone_id: "zone1".to_string(),
        tunnel_id: "tun-1".to_string(),
        owner_id: "java-worker-1".to_string(),
    });
    let worktree_root = deploy.worktree_root.clone();
    let close = cfg.close.as_mut().unwrap();
    close.gitlab_token = Some(CLOSE_GITLAB_TOKEN.to_string());
    close.branch_prefix = "custom/".to_string();
    let vault = close.vault_dir.clone().unwrap();
    let repos = cfg.repos_dir.clone();

    // the shared cache of acme/widgets on this host: the task's worktree, its local branches under
    // the configured prefix, and a look-alike under the default prefix that must stay
    let remote = Remote::new();
    let key = Path::new("_gitlab").join("acme+widgets");
    let cache = repos.join(&key);
    fs::create_dir_all(cache.parent().unwrap()).unwrap();
    git(
        root.path(),
        &["clone", "-q", &remote.url(), cache.to_str().unwrap()],
    );
    let task_worktree = worktree_root.join(&key).join(format!("task-{CLOSE_TASK}"));
    git(
        &cache,
        &[
            "worktree",
            "add",
            "-q",
            "--detach",
            task_worktree.to_str().unwrap(),
        ],
    );
    for branch in [
        "custom/task-9000001",
        "custom/task-9000001-x",
        "netismaker/task-9000001-x",
    ] {
        git(&cache, &["branch", branch]);
    }

    // the run loop's children: fake claude writes the note, fake docker records every call
    let claude_out = root.path().join("claude-stdout.json");
    let envelope = json!({
        "type": "result", "result": "## 작업 요약\n검색 상자를 붙였다.\n", "total_cost_usd": 0.06,
        "usage": {"input_tokens": 50, "output_tokens": 25,
            "cache_creation_input_tokens": 10, "cache_read_input_tokens": 5}
    });
    fs::write(&claude_out, envelope.to_string()).unwrap();
    let mut opts = options();
    for (k, v) in [
        // the login probe decides from this, so it never runs the fake claude itself
        ("CLAUDE_CODE_OAUTH_TOKEN", "fake-oauth-token".to_string()),
        (
            "FAKE_CLAUDE_STDOUT_FILE",
            claude_out.to_string_lossy().into_owned(),
        ),
        (
            "FAKE_CLAUDE_CALLS",
            root.path()
                .join("claude-calls.txt")
                .to_string_lossy()
                .into_owned(),
        ),
    ] {
        opts.env.insert(k.to_string(), v);
    }
    let record = root.path().join("docker.jsonl");
    let docker_env = vec![
        (
            "FAKE_DOCKER_SCRIPT".to_string(),
            json!({"cp": [{"cpText": "bundle bytes"}]}).to_string(),
        ),
        (
            "FAKE_DOCKER_RECORD".to_string(),
            record.to_string_lossy().into_owned(),
        ),
    ];
    opts.docker = Some(Arc::new(move |d: Docker| d.with_env(docker_env.clone())));

    // the golden close claim, aimed at the fake GitLab, with the artifact step
    let mut claim: Value =
        serde_json::from_str(include_str!("../contract/claim-close.json")).unwrap();
    claim["gitUrl"] = json!(format!("{}/acme/widgets.git", server.base_url));
    claim["closeArtifact"] = json!({"path": BUNDLE});
    *claim_slot.lock().unwrap() = Some(claim);

    let first_day = seoul_today();
    let running = Running::start_with(cfg, opts);
    let result_url = format!("/worker/tasks/{CLOSE_TASK}/result");
    wait_for(&server, "the close result", |reqs| {
        reqs.iter().any(|r| r.url == result_url)
    });
    assert_eq!(running.finish(), Ok(()));
    let last_day = seoul_today();
    let reqs = server.requests();

    // claimed with the CLOSE capability, reported closed with the note's usage
    let claim_url = reqs
        .iter()
        .find(|r| r.url.starts_with("/worker/next-task"))
        .map(|r| r.url.clone())
        .unwrap();
    assert_eq!(
        claim_url,
        "/worker/next-task?workerId=w-close&kinds=CLOSE&supports=closeKeepBranch"
    );
    let result: Value =
        serde_json::from_str(&reqs.iter().find(|r| r.url == result_url).unwrap().body).unwrap();
    assert_eq!(result["status"], "CLOSED", "{result}");
    assert_eq!(result["usage"]["inputTokens"], 50, "{result}");
    let steps: Vec<String> = reqs
        .iter()
        .filter(|r| r.url.ends_with("/close-progress"))
        .map(|r| serde_json::from_str::<Value>(&r.body).unwrap()["step"].to_string())
        .collect();
    assert_eq!(
        steps,
        [
            "\"MERGED\"",
            "\"UNDEPLOYED\"",
            "\"ARTIFACT_UPLOADED\"",
            "\"NOTE_WRITTEN\"",
            "\"BRANCH_DELETED\""
        ]
    );

    // the closers use the close settings' token
    let gitlab: Vec<&Recorded> = reqs
        .iter()
        .filter(|r| r.url.starts_with(CLOSE_PROJECT))
        .collect();
    assert_eq!(gitlab.len(), 4, "MR read, merge, dependents, branch delete");
    assert!(
        gitlab
            .iter()
            .all(|r| r.header("PRIVATE-TOKEN") == Some(CLOSE_GITLAB_TOKEN))
    );

    // the undeploy removes the DNS record with the deploy settings' registrar
    let dns: Vec<(String, String, Option<String>)> = reqs
        .iter()
        .filter(|r| r.url.starts_with(DNS_RECORDS))
        .map(|r| {
            (
                r.method.clone(),
                r.url.clone(),
                r.header("Authorization").map(str::to_string),
            )
        })
        .collect();
    let bearer = Some(format!("Bearer {CF_TOKEN}"));
    assert_eq!(
        dns,
        [
            (
                "GET".to_string(),
                format!("{DNS_RECORDS}?type=CNAME&name.exact={DNS_HOST}"),
                bearer.clone()
            ),
            ("DELETE".to_string(), format!("{DNS_RECORDS}/rec-1"), bearer),
        ]
    );

    // one docker for the undeploy and the artifact, the artifact copied next to the repos folder
    let calls: Vec<Vec<String>> = fs::read_to_string(&record)
        .unwrap()
        .lines()
        .map(|l| {
            serde_json::from_str::<Value>(l).unwrap()["args"]
                .as_array()
                .unwrap()
                .iter()
                .map(|a| a.as_str().unwrap().to_string())
                .collect()
        })
        .collect();
    let subcommands: Vec<&str> = calls.iter().map(|c| c[0].as_str()).collect();
    assert_eq!(subcommands, ["rm", "image", "rm", "create", "cp", "rm"]);
    assert_eq!(calls[0], ["rm", "-f", "netis-task-9000001"]);
    let copied_to = repos
        .parent()
        .unwrap()
        .join("close")
        .join(format!("task-{CLOSE_TASK}"))
        .join("artifact")
        .join(ARTIFACT);
    assert_eq!(calls[4][2], copied_to.to_string_lossy());

    // the note carries the Seoul date (the day may turn while the test runs)
    let day = |d: time::Date| format!("{:04}-{:02}-{:02}", d.year(), d.month() as u8, d.day());
    let note_for = |d: time::Date| {
        vault.join("HamonSoft").join("widgets").join(format!(
            "위젯-목록-검색-추가-작업{CLOSE_TASK}-{}.md",
            day(d)
        ))
    };
    assert!(
        note_for(first_day).exists() || note_for(last_day).exists(),
        "no note named with the Seoul date {} under {}",
        day(first_day),
        vault.display()
    );

    // the local cleanup used the configured prefix on the shared cache
    assert!(!task_worktree.exists(), "the task worktree is gone");
    let left = git(&cache, &["branch", "--format=%(refname:short)"]);
    let left: Vec<&str> = left.lines().collect();
    assert!(!left.contains(&"custom/task-9000001"), "{left:?}");
    assert!(!left.contains(&"custom/task-9000001-x"), "{left:?}");
    assert!(left.contains(&"netismaker/task-9000001-x"), "{left:?}");
}

/// A vault setting that is not a folder (a file, or nothing there) fails every close at the vault
/// check like an unset one, so it is warned about at startup too. Without CLOSE: no line.
#[test]
fn close_with_a_vault_that_is_not_a_folder_warns_at_startup() {
    let server = FakeServer::start(|_| (200, "{}".into()));
    let root = TempDir::new("close-runner-vault-file");
    let file = root.path().join("vault-file.md");
    std::fs::write(&file, "not a folder").unwrap();
    let missing = root.path().join("no-such-vault");
    for vault in [&file, &missing] {
        let mut cfg = config(&root, &server, &["CLOSE"], true);
        cfg.close.as_mut().unwrap().vault_dir = Some(vault.clone());
        let warnings: Vec<StartupLine> = startup_lines(&cfg)
            .into_iter()
            .filter(|l| l.level == Level::Warn)
            .collect();
        assert_eq!(
            warnings,
            [lines(Level::Warn, &close_vault_not_a_folder_warning(vault))],
            "{vault:?}"
        );
    }
    let text = close_vault_not_a_folder_warning(&file);
    assert!(text.contains("CLOSE_OBSIDIAN_VAULT_DIR"), "{text}");
    assert!(text.contains(&file.display().to_string()), "{text}");
    // a folder: no warning
    let ok = config(&root, &server, &["CLOSE"], true);
    assert!(
        startup_lines(&ok).iter().all(|l| l.level == Level::Info),
        "{:?}",
        startup_lines(&ok)
    );
}
