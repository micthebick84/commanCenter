//! Deploy and undeploy flows (`deploy::process_deploy` / `process_undeploy`) against a local bare
//! repository, the `fake-claude` and `fake-docker` helpers and an in-process fake Cloudflare.
//! Never the real docker, claude or Cloudflare.
#![cfg(feature = "test-bins")]

mod common;

use common::TempDir;
use common::git::{Remote, git};
use common::http::FakeServer;
use netis_worker_rs::claude::ClaudeExec;
use netis_worker_rs::config::{DeployConfig, DnsConfig};
use netis_worker_rs::deploy::{self, DeployDeps, process_deploy, process_undeploy};
use netis_worker_rs::dns::Cloudflare;
use netis_worker_rs::docker::{self, Docker, Timeouts};
use netis_worker_rs::dockerfile;
use netis_worker_rs::dto::{ResultRequest, TaskClaim};
use netis_worker_rs::mcp::McpSupport;
use netis_worker_rs::proc;
use netis_worker_rs::repo::GitCache;
use netis_worker_rs::worktree::Worktrees;
use serde_json::{Value, json};
use std::collections::BTreeMap;
use std::ffi::OsString;
use std::io::Write;
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::Duration;

const TASK_ID: i64 = 9000001;
const BRANCH: &str = "feature/x";
const SECRET: &str = "fake-password-123";
const WORKER: &str = "rs-worker-1";
const CONTAINER: &str = "netis-task-9000001";

// ---- helpers -------------------------------------------------------------------------------

fn fake_claude() -> PathBuf {
    PathBuf::from(env!("CARGO_BIN_EXE_fake-claude"))
}

fn ok(stdout: &str) -> Value {
    json!({"exit": 0, "stdout": stdout})
}

fn fail(code: i32, stdout: &str) -> Value {
    json!({"exit": code, "stdout": stdout})
}

/// Every docker call succeeds and the container stays up.
fn healthy() -> Value {
    json!({
        "build": [ok("Step 1/3 : FROM base\nSuccessfully built abc\n")],
        "run": [ok("c0ffee123456\n")],
        "create": [ok("c0ffee123456\n")],
        "start": [ok("netis-task-9000001\n")],
        "inspect": [ok("true 0\n")],
        "logs": [ok("Server startup in 1200 ms\n")],
        "update": [ok("netis-task-9000001\n")],
    })
}

fn strings(v: &Value) -> Vec<String> {
    v.as_array()
        .unwrap()
        .iter()
        .map(|s| s.as_str().unwrap().to_string())
        .collect()
}

/// A WAR (zip) with the given entries, stored without compression.
fn war(entries: &[(&str, &[u8])]) -> Vec<u8> {
    let mut buf = std::io::Cursor::new(Vec::new());
    {
        let mut zip = zip::ZipWriter::new(&mut buf);
        let options = zip::write::SimpleFileOptions::default()
            .compression_method(zip::CompressionMethod::Stored);
        for (name, bytes) in entries {
            zip.start_file(*name, options).unwrap();
            zip.write_all(bytes).unwrap();
        }
        zip.finish().unwrap();
    }
    buf.into_inner()
}

/// The prebuild command: the fake-claude helper (no `-p`, so it never writes a Dockerfile).
fn prebuild_command() -> String {
    format!("\"{}\"", fake_claude().display())
}

fn prebuild(artifact: &str) -> Value {
    json!({"command": prebuild_command(), "artifact": artifact, "toolchain": null})
}

fn template_prompt(
    section: Option<&str>,
    with_override: bool,
    missing: Option<&[String]>,
) -> String {
    dockerfile::build_prompt(
        Some(dockerfile::default_template()),
        "acme/widgets",
        BRANCH,
        section,
        with_override,
        missing,
    )
}

fn has_line(lines: &[String], prefix: &str) -> bool {
    lines.iter().any(|l| l.starts_with(prefix))
}

struct Run {
    r: ResultRequest,
    relay: Vec<String>,
}

impl Run {
    fn log(&self) -> &str {
        self.r.deploy_log.as_deref().unwrap_or("")
    }

    fn reason(&self) -> &str {
        self.r.failure_reason.as_deref().unwrap_or("")
    }
}

struct Fx {
    remote: Remote,
    root: TempDir,
    cfg: DeployConfig,
    script: Value,
    /// Added to the parent environment of claude and the prebuild command.
    claude_env: Vec<(String, String)>,
    claude_json: Option<String>,
    timeouts: Option<Timeouts>,
    /// `DeployDeps.min_regenerate_time`: Java's minute unless a test shortens it.
    min_regenerate: Duration,
}

impl Fx {
    fn new() -> Fx {
        let remote = Remote::new();
        let root = TempDir::new("deploy");
        let cfg = DeployConfig {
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
            // no local bind test: ports must not depend on what runs on the test machine
            remote_daemon: true,
        };
        Fx {
            remote,
            root,
            cfg,
            script: healthy(),
            claude_env: Vec::new(),
            claude_json: None,
            timeouts: None,
            min_regenerate: deploy::MIN_REGENERATE_TIME,
        }
    }

    fn repos(&self) -> PathBuf {
        self.root.path().join("repos")
    }

    fn worktree(&self) -> PathBuf {
        self.cfg
            .worktree_root
            .join("_gitlab")
            .join("acme+widgets")
            .join(format!("deploy-{TASK_ID}"))
    }

    fn override_root(&self) -> PathBuf {
        self.root.path().join("deploy-override")
    }

    fn override_dir(&self) -> PathBuf {
        self.override_root().join(format!("task-{TASK_ID}"))
    }

    fn docker_record(&self) -> PathBuf {
        self.root.path().join("docker.jsonl")
    }

    fn claude_record(&self) -> PathBuf {
        self.root.path().join("claude-record.json")
    }

    fn claude_calls_file(&self) -> PathBuf {
        self.root.path().join("claude-calls")
    }

    /// Commits `files` on a new branch `name` (from main), pushes it and returns its sha.
    fn push(&self, name: &str, files: &[(&str, &[u8])]) -> String {
        let work = &self.remote.work;
        git(work, &["checkout", "-b", name, "main"]);
        for (path, bytes) in files {
            let target = work.join(path);
            std::fs::create_dir_all(target.parent().unwrap()).unwrap();
            std::fs::write(target, bytes).unwrap();
        }
        git(work, &["add", "-A"]);
        git(work, &["commit", "-m", name]);
        git(work, &["push", "origin", name]);
        let sha = git(work, &["rev-parse", "HEAD"]);
        git(work, &["checkout", "main"]);
        sha
    }

    fn claim_on(&self, branch: &str, sha: &str, extra: Value) -> TaskClaim {
        let mut v = json!({
            "id": TASK_ID,
            "kind": "DEPLOY",
            "githubRepo": "acme/widgets",
            "githubBranch": "main",
            "title": "deploy test",
            "gitUrl": self.remote.url(),
            "headBranch": branch,
            "headSha": sha,
            "envVars": [],
        });
        for (k, x) in extra.as_object().unwrap() {
            v[k] = x.clone();
        }
        serde_json::from_value(v).unwrap()
    }

    fn claim(&self, sha: &str, extra: Value) -> TaskClaim {
        self.claim_on(BRANCH, sha, extra)
    }

    fn undeploy_claim(&self) -> TaskClaim {
        serde_json::from_value(
            json!({"id": TASK_ID, "kind": "UNDEPLOY", "githubRepo": "acme/widgets"}),
        )
        .unwrap()
    }

    /// Sets up public access with the Cloudflare registrar aimed at `srv`.
    fn use_dns(&mut self, srv: &FakeServer) {
        self.cfg.public_access = true;
        self.cfg.slug_suffix = "-win".to_string();
        self.cfg.dns = Some(DnsConfig {
            api_base: srv.base_url.clone(),
            token: "fake-token-abc123".to_string(),
            zone_id: "zone1".to_string(),
            tunnel_id: "tun-1".to_string(),
            owner_id: "java-worker-1".to_string(),
        });
    }

    fn parent_env(&self) -> Vec<(OsString, OsString)> {
        let mut env = proc::parent_env();
        env.push((
            "FAKE_CLAUDE_RECORD".into(),
            self.claude_record().into_os_string(),
        ));
        env.push((
            "FAKE_CLAUDE_CALLS".into(),
            self.claude_calls_file().into_os_string(),
        ));
        env.extend(
            self.claude_env
                .iter()
                .map(|(k, v)| (OsString::from(k), OsString::from(v))),
        );
        env
    }

    fn reset_records(&self) {
        for p in [
            self.docker_record(),
            PathBuf::from(format!("{}.state", self.docker_record().display())),
            self.claude_record(),
            self.claude_calls_file(),
        ] {
            let _ = std::fs::remove_file(p);
        }
    }

    /// Runs `f` with deploy dependencies wired to the fakes.
    fn with_deps<T>(&self, f: impl FnOnce(&DeployDeps) -> T) -> T {
        self.reset_records();
        let repos = self.repos();
        let cache = GitCache {
            repos_dir: repos.clone(),
            github_pat: None,
            gitlab_token: None,
            lock_wait: Duration::from_secs(10),
            lock_poll: Duration::from_millis(20),
            git_timeout: Duration::from_secs(60),
        };
        let worktrees = Worktrees {
            root: self.cfg.worktree_root.clone(),
        };
        let claude_json = self.root.path().join("claude.json");
        if let Some(text) = &self.claude_json {
            std::fs::write(&claude_json, text).unwrap();
        }
        let claude = ClaudeExec {
            cli: fake_claude(),
            mcp: McpSupport::init(&claude_json, &self.root.path().join("worker-mcp.json")),
        };
        let mut docker = Docker::new(&self.cfg)
            .with_poll_interval(Duration::from_millis(1))
            .with_probe(Box::new(|_url| 200))
            .with_env(vec![
                ("FAKE_DOCKER_SCRIPT".to_string(), self.script.to_string()),
                (
                    "FAKE_DOCKER_RECORD".to_string(),
                    self.docker_record().to_string_lossy().into_owned(),
                ),
            ]);
        if let Some(t) = &self.timeouts {
            docker = docker.with_timeouts(t.clone());
        }
        let dns = self.cfg.dns.as_ref().map(Cloudflare::new);
        let parent = self.parent_env();
        let deps = DeployDeps {
            worker_id: WORKER,
            cache: &cache,
            worktrees: &worktrees,
            claude: &claude,
            docker: &docker,
            dns: dns.as_ref(),
            cfg: &self.cfg,
            repos_dir: &repos,
            parent_env: &parent,
            min_regenerate_time: self.min_regenerate,
        };
        f(&deps)
    }

    fn deploy(&self, task: &TaskClaim) -> Run {
        let mut relay = Vec::new();
        let r = self.deploy_with(task, &mut |l| relay.push(l.to_string()));
        Run { r, relay }
    }

    fn deploy_with(&self, task: &TaskClaim, relay: &mut dyn FnMut(&str)) -> ResultRequest {
        self.with_deps(|deps| process_deploy(task, deps, relay))
    }

    fn undeploy(&self) -> ResultRequest {
        let task = self.undeploy_claim();
        self.with_deps(|deps| process_undeploy(&task, deps))
    }

    fn calls(&self) -> Vec<Vec<String>> {
        std::fs::read_to_string(self.docker_record())
            .unwrap_or_default()
            .lines()
            .map(|l| strings(&serde_json::from_str::<Value>(l).unwrap()["args"]))
            .collect()
    }

    fn subs(&self) -> Vec<String> {
        self.calls().into_iter().map(|c| c[0].clone()).collect()
    }

    fn count(&self, sub: &str) -> usize {
        self.subs().iter().filter(|s| *s == sub).count()
    }

    fn call(&self, sub: &str) -> Vec<String> {
        self.calls()
            .into_iter()
            .find(|c| c[0] == sub)
            .unwrap_or_else(|| panic!("no docker {sub} call"))
    }

    fn claude_rec(&self) -> Value {
        serde_json::from_str(&std::fs::read_to_string(self.claude_record()).unwrap()).unwrap()
    }

    fn claude_calls(&self) -> usize {
        std::fs::read_to_string(self.claude_calls_file())
            .map(|t| t.trim().parse().unwrap())
            .unwrap_or(0)
    }

    fn dockerfile_in_worktree(&self) -> String {
        std::fs::read_to_string(self.worktree().join("Dockerfile")).unwrap()
    }
}

fn dockerfiles(list: &[&str]) -> (String, String) {
    (
        "FAKE_CLAUDE_DOCKERFILES".to_string(),
        json!(list).to_string(),
    )
}

fn sha7(sha: &str) -> &str {
    &sha[..7]
}

// ---- deploy: success paths -----------------------------------------------------------------

#[test]
fn repo_dockerfile_path_reports_deployed() {
    let fx = Fx::new();
    let sha = fx.push(BRANCH, &[("Dockerfile", b"FROM base\nEXPOSE 9090\n")]);
    let task = fx.claim(
        &sha,
        json!({"envVars": [
            {"key": "APP_MODE", "value": "dev", "secret": false},
            {"key": "DB_PASSWORD", "value": SECRET, "secret": true},
        ]}),
    );
    let run = fx.deploy(&task);
    let r = &run.r;
    assert_eq!(r.status, "DEPLOYED", "reason: {:?}", r.failure_reason);
    assert_eq!(r.worker_id, WORKER);
    assert_eq!(
        r.deploy_url.as_deref(),
        Some("http://deploy-host.example.test:19000")
    );
    assert_eq!(r.deploy_container_id.as_deref(), Some("c0ffee123456"));
    assert_eq!(r.deploy_host_port, Some(19000));
    let image = format!("netis-task-{TASK_ID}:{}", sha7(&sha));
    assert_eq!(r.deploy_image.as_deref(), Some(image.as_str()));
    assert_eq!(r.head_sha.as_deref(), Some(sha.as_str()));
    assert!(r.duration_ms.is_some_and(|d| d >= 0));
    assert_eq!(r.failure_reason, None);

    let log = run.log();
    for want in [
        format!("[빌드 커밋] {}\n", sha7(&sha)),
        "[기존 Dockerfile 사용]\n".to_string(),
        "[containerPort=9090]\n".to_string(),
        "[env 주입: 2개 키]\n".to_string(),
    ] {
        assert!(log.contains(&want), "missing {want:?} in {log}");
    }
    assert!(log.starts_with("[빌드 커밋] "), "{log}");
    // the summary lines come first, the docker log after them
    assert!(log.find("[env 주입").unwrap() < log.find("$ docker build").unwrap());
    assert!(!log.contains(SECRET));

    let run_args = fx.call("run");
    assert!(run_args.contains(&"19000:9090".to_string()), "{run_args:?}");
    assert!(run_args.contains(&format!("DB_PASSWORD={SECRET}")));
    assert!(run_args.contains(&"APP_MODE=dev".to_string()));
    let sha_arg = format!("NETIS_GIT_SHA={sha}");
    assert_eq!(
        fx.call("build"),
        [
            "build",
            "-t",
            image.as_str(),
            "--label",
            "netis-maker.task=9000001",
            "--build-arg",
            sha_arg.as_str(),
            "."
        ]
    );
    assert_eq!(
        fx.count("image"),
        0,
        "no base-image check for a repo Dockerfile"
    );
    assert_eq!(fx.claude_calls(), 0);
}

#[test]
fn generated_dockerfile_path_calls_claude_with_skip_permissions_and_prompt() {
    let mut fx = Fx::new();
    fx.claude_json = Some(
        r#"{"mcpServers":{"srv":{"type":"http","url":"https://mcp.example.test/srv"}}}"#.into(),
    );
    let secret_name = netis_worker_rs::contract::secret_env_names()[0].clone();
    fx.claude_env = vec![
        dockerfiles(&["FROM tomcat:9.0\nEXPOSE 8080\n"]),
        (secret_name.clone(), "fake-api-key-value".to_string()),
    ];
    let sha = fx.push(BRANCH, &[("app.txt", b"app")]);
    let run = fx.deploy(&fx.claim(&sha, json!({})));
    assert_eq!(
        run.r.status, "DEPLOYED",
        "reason: {:?}",
        run.r.failure_reason
    );

    assert_eq!(fx.claude_calls(), 1);
    let rec = fx.claude_rec();
    let args = strings(&rec["args"]);
    assert_eq!(
        args[..6],
        [
            "-p",
            "--output-format",
            "json",
            "--setting-sources",
            "project",
            "--dangerously-skip-permissions"
        ]
    );
    assert_eq!(args[6], "--mcp-config");
    assert_eq!(
        args[args.len() - 3..],
        ["--strict-mcp-config", "--allowedTools", "mcp__srv"]
    );
    assert!(!args.contains(&"--model".to_string()));
    assert_eq!(rec["stdin"], template_prompt(None, false, None));
    let cwd = PathBuf::from(rec["cwd"].as_str().unwrap());
    assert!(cwd.ends_with(format!("deploy-{TASK_ID}")), "{cwd:?}");
    let keys = strings(&rec["envKeys"]);
    assert!(
        keys.iter().all(|k| !k.eq_ignore_ascii_case(&secret_name)),
        "stack secret reached claude"
    );

    let log = run.log();
    for want in [
        "[Dockerfile 없음 → claude 생성]\n",
        "[베이스 이미지] tomcat:9.0=있음\n",
        "[로케일] JAVA_TOOL_OPTIONS=-Duser.language=ko -Duser.country=KR 추가\n",
        "[containerPort=8080]\n",
    ] {
        assert!(log.contains(want), "missing {want:?} in {log}");
    }
    assert!(!log.contains("[기존 Dockerfile 사용]"));
    // the base image is checked before the build
    assert_eq!(fx.subs()[..2], ["image", "build"]);
}

#[test]
fn missing_base_image_regenerates_once() {
    let mut fx = Fx::new();
    fx.script["image"] = json!([fail(1, "Error: No such image\n")]);
    fx.script["manifest"] = json!([
        fail(
            1,
            "no such manifest: docker.io/library/tomcat:7.0.109-jre8\n"
        ),
        ok("{}\n")
    ]);
    fx.claude_env = vec![dockerfiles(&[
        "FROM tomcat:7.0.109-jre8\n",
        "FROM tomcat:9.0\nEXPOSE 8080\n",
    ])];
    let sha = fx.push(BRANCH, &[("app.txt", b"app")]);
    let run = fx.deploy(&fx.claim(&sha, json!({})));
    assert_eq!(
        run.r.status, "DEPLOYED",
        "reason: {:?}",
        run.r.failure_reason
    );
    assert_eq!(fx.claude_calls(), 2);
    let missing = vec!["tomcat:7.0.109-jre8".to_string()];
    assert_eq!(
        fx.claude_rec()["stdin"],
        template_prompt(None, false, Some(&missing)),
        "the second prompt carries the regenerate section"
    );
    let log = run.log();
    let first = log
        .find("[베이스 이미지] tomcat:7.0.109-jre8=없음\n")
        .expect("first check line");
    let regen = log
        .find("[베이스 이미지 없음] tomcat:7.0.109-jre8 → claude 다시 생성\n")
        .expect("regenerate line");
    let second = log
        .find("[베이스 이미지] tomcat:9.0=있음\n")
        .expect("second check line");
    assert!(first < regen && regen < second, "{log}");
}

#[test]
fn missing_base_image_without_time_left_fails() {
    let mut fx = Fx::new();
    // less than the one minute a regeneration needs
    fx.cfg.dockerfile_timeout = Duration::from_secs(30);
    fx.script["image"] = json!([fail(1, "Error: No such image\n")]);
    fx.script["manifest"] = json!([fail(1, "no such manifest: x\n")]);
    fx.claude_env = vec![dockerfiles(&["FROM tomcat:7.0.109-jre8\n"])];
    let sha = fx.push(BRANCH, &[("app.txt", b"app")]);
    let run = fx.deploy(&fx.claim(&sha, json!({})));
    assert_eq!(run.r.status, "DEPLOY_FAILED");
    assert_eq!(
        run.reason(),
        "베이스 이미지가 레지스트리에 없음: tomcat:7.0.109-jre8 (다시 생성할 시간이 남지 않음)"
    );
    assert_eq!(fx.claude_calls(), 1);
    assert_eq!(fx.count("build"), 0);
    assert!(
        run.log()
            .contains("[베이스 이미지] tomcat:7.0.109-jre8=없음\n")
    );
}

#[test]
fn base_image_still_missing_after_regenerating_fails() {
    let mut fx = Fx::new();
    fx.script["image"] = json!([fail(1, "Error: No such image\n")]);
    fx.script["manifest"] = json!([fail(1, "no such manifest: x\n")]);
    fx.claude_env = vec![dockerfiles(&["FROM acme/a:1\n", "FROM acme/b:2\n"])];
    let sha = fx.push(BRANCH, &[("app.txt", b"app")]);
    let run = fx.deploy(&fx.claim(&sha, json!({})));
    assert_eq!(run.reason(), "베이스 이미지가 레지스트리에 없음: acme/b:2");
    assert_eq!(fx.claude_calls(), 2);
    assert_eq!(fx.count("build"), 0);
}

// The two budget tests shorten Java's one-minute regeneration minimum (a `DeployDeps` field) so the
// budget is seconds, not minutes.

#[test]
fn first_generation_can_use_up_the_regeneration_time() {
    let mut fx = Fx::new();
    fx.cfg.dockerfile_timeout = Duration::from_secs(3);
    fx.min_regenerate = Duration::from_secs(1);
    fx.script["image"] = json!([fail(1, "Error: No such image\n")]);
    fx.script["manifest"] = json!([fail(1, "no such manifest: x\n"), ok("{}\n")]);
    // the first run takes 2.2 s of the 3 s: 0.8 s is left, less than the 1 s minimum (0.8 s of slack
    // before the first run itself would hit the budget)
    fx.claude_env = vec![
        dockerfiles(&["FROM tomcat:7.0.109-jre8\n", "FROM tomcat:9.0\n"]),
        ("FAKE_CLAUDE_SLEEP_MS".to_string(), "2200".to_string()),
    ];
    let sha = fx.push(BRANCH, &[("app.txt", b"app")]);
    let run = fx.deploy(&fx.claim(&sha, json!({})));
    assert_eq!(
        run.reason(),
        "베이스 이미지가 레지스트리에 없음: tomcat:7.0.109-jre8 (다시 생성할 시간이 남지 않음)"
    );
    assert_eq!(fx.claude_calls(), 1);
}

#[test]
fn regeneration_gets_only_what_is_left_of_the_budget() {
    let mut fx = Fx::new();
    fx.cfg.dockerfile_timeout = Duration::from_secs(4);
    fx.min_regenerate = Duration::from_millis(500);
    fx.script["image"] = json!([fail(1, "Error: No such image\n")]);
    fx.script["manifest"] = json!([fail(1, "no such manifest: x\n"), ok("{}\n")]);
    // the first run takes 0.5 s; the second needs 3.8 s: more than what is left (at most 3.5 s)
    // but less than the whole 4 s budget
    fx.claude_env = vec![
        dockerfiles(&["FROM tomcat:7.0.109-jre8\n", "FROM tomcat:9.0\n"]),
        (
            "FAKE_CLAUDE_SLEEPS_MS".to_string(),
            "[500, 3800]".to_string(),
        ),
    ];
    let sha = fx.push(BRANCH, &[("app.txt", b"app")]);
    let run = fx.deploy(&fx.claim(&sha, json!({})));
    assert_eq!(fx.claude_calls(), 2);
    assert!(
        run.log()
            .contains("[베이스 이미지 없음] tomcat:7.0.109-jre8 → claude 다시 생성\n"),
        "{}",
        run.log()
    );
    let limit: f64 = run
        .reason()
        .strip_prefix("IOException: claude timeout after PT")
        .and_then(|r| r.strip_suffix('S'))
        .and_then(|s| s.parse().ok())
        .unwrap_or_else(|| panic!("not a claude time-limit failure: {}", run.reason()));
    assert!(
        limit <= 3.5,
        "the regeneration got {limit}s, more than what was left"
    );
}

#[test]
fn claude_stderr_is_masked_before_its_tail_is_cut() {
    // 4+ character suffixes of this value cannot turn up by chance (no digits)
    const CUT_SECRET: &str = "fake-password-zqxv";
    let mut fx = Fx::new();
    // claude keeps the last 2000 units of stderr (a line break is added at the end): unmasked,
    // that tail would start 8 units into the secret
    let filler = "B".repeat(2000 - 1 - (CUT_SECRET.len() - 8));
    fx.claude_env = vec![
        (
            "FAKE_CLAUDE_STDERR".to_string(),
            format!("{CUT_SECRET}{filler}"),
        ),
        ("FAKE_CLAUDE_EXIT".to_string(), "1".to_string()),
    ];
    let sha = fx.push(BRANCH, &[("app.txt", b"app")]);
    let task = fx.claim(
        &sha,
        json!({"envVars": [{"key": "DB_PASSWORD", "value": CUT_SECRET, "secret": true}]}),
    );
    let run = fx.deploy(&task);
    assert_eq!(run.reason(), "Dockerfile 생성 claude exit=1");
    for text in [run.log(), run.reason()] {
        for i in 0..=CUT_SECRET.len() - 4 {
            assert!(
                !text.contains(&CUT_SECRET[i..]),
                "piece {:?} of the secret survived the cut",
                &CUT_SECRET[i..]
            );
        }
    }
    // claude kept all of the masked stderr; the 2000-unit tail here cuts into `[stderr]`
    assert!(run.log().contains("derr]\n•••B"), "{}", run.log());
}

#[test]
fn locale_block_appended_only_to_generated() {
    let mut fx = Fx::new();
    // a failed build keeps the worktree, so the Dockerfile can be read afterwards
    fx.script["build"] = json!([fail(1, "boom\n")]);
    let locale = &netis_worker_rs::contract::deploy_texts().blocks.java_locale;

    // generated: the block is appended
    fx.claude_env = vec![dockerfiles(&["FROM tomcat:9.0\nEXPOSE 8080\n"])];
    let sha = fx.push("gen", &[("app.txt", b"app")]);
    let run = fx.deploy(&fx.claim_on("gen", &sha, json!({})));
    assert_eq!(run.reason(), "docker build 실패 (exit=1)");
    assert!(
        run.log()
            .contains("[로케일] JAVA_TOOL_OPTIONS=-Duser.language=ko -Duser.country=KR 추가\n")
    );
    let text = fx.dockerfile_in_worktree();
    assert!(text.ends_with(locale.as_str()), "{text}");

    // generated but the Dockerfile already sets it: left alone
    let own = "FROM tomcat:9.0\nENV JAVA_TOOL_OPTIONS=-Xmx512m\n";
    fx.claude_env = vec![dockerfiles(&[own])];
    let sha = fx.push("gen-own", &[("app.txt", b"app")]);
    let run = fx.deploy(&fx.claim_on("gen-own", &sha, json!({})));
    assert!(
        run.log()
            .contains("[로케일] Dockerfile이 이미 정함 — 그대로 둠\n")
    );
    assert_eq!(fx.dockerfile_in_worktree(), own);

    // the repo's Dockerfile: no locale step at all
    fx.claude_env = Vec::new();
    let sha = fx.push("repo", &[("Dockerfile", b"FROM base\n")]);
    let run = fx.deploy(&fx.claim_on("repo", &sha, json!({})));
    assert!(!run.log().contains("[로케일]"), "{}", run.log());
    assert!(!fx.dockerfile_in_worktree().contains("JAVA_TOOL_OPTIONS"));
}

#[test]
fn prebuild_path_stages_and_writes_dockerignore_and_prompt_section() {
    let mut fx = Fx::new();
    fx.script["build"] = json!([fail(1, "boom\n")]); // keep the worktree for inspection
    let generated = "FROM tomcat:9.0\nCOPY .netis-prebuild/app.war /usr/local/tomcat/webapps/ROOT.war\nEXPOSE 8080\n";
    fx.claude_env = vec![dockerfiles(&[generated])];
    let sha = fx.push(
        BRANCH,
        &[
            ("target/app.war", b"war"),
            (".netis-artifact/bundle.zip", b"zip"),
            (".dockerignore", b"node_modules\n"),
        ],
    );
    let run = fx.deploy(&fx.claim(&sha, json!({"prebuild": prebuild("target/*.war")})));
    assert_eq!(run.reason(), "docker build 실패 (exit=1)");

    let wt = fx.worktree();
    assert!(wt.join(".netis-prebuild/app.war").is_file());
    assert!(wt.join(".netis-prebuild/artifact/bundle.zip").is_file());
    assert_eq!(
        std::fs::read_to_string(wt.join(".dockerignore")).unwrap(),
        dockerfile::dockerignore_for_prebuild()
    );
    let section = dockerfile::prebuild_prompt_section("app.war", "target/*.war");
    assert_eq!(
        fx.claude_rec()["stdin"],
        template_prompt(Some(&section), false, None)
    );
    let blocks = &netis_worker_rs::contract::deploy_texts().blocks;
    assert!(
        fx.dockerfile_in_worktree()
            .ends_with(blocks.artifact_copy.as_str())
    );

    let log = run.log();
    for want in [
        format!(
            "[미리 빌드] $ {} (도구=워커 env)\n",
            prebuild_command()
        ),
        "[미리 빌드 산출물] target/app.war (0.0MB) → .netis-prebuild/app.war\n".to_string(),
        "[미리 빌드 납품] bundle.zip (0.0MB) → .netis-prebuild/artifact/\n".to_string(),
        "[납품 파일] COPY .netis-prebuild/artifact/ → /opt/netis-artifact/ 추가\n".to_string(),
        "[빌드 컨텍스트] .dockerignore를 미리 빌드 산출물만 보내도록 씀 (레포의 .dockerignore 교체)\n"
            .to_string(),
    ] {
        assert!(log.contains(&want), "missing {want:?} in {log}");
    }
    assert!(!log.contains("[경고]"), "{log}");
}

#[test]
fn repo_dockerfile_warnings_for_unused_prebuild_folders() {
    let fx = Fx::new();
    let sha = fx.push(
        BRANCH,
        &[
            ("Dockerfile", b"FROM base\nCOPY app /app\n"),
            ("target/app.war", b"war"),
            (".netis-artifact/bundle.zip", b"zip"),
        ],
    );
    let run = fx.deploy(&fx.claim(&sha, json!({"prebuild": prebuild("target/*.war")})));
    assert_eq!(
        run.r.status, "DEPLOYED",
        "reason: {:?}",
        run.r.failure_reason
    );
    let log = run.log();
    assert!(log.contains(
        "[경고] Dockerfile이 .netis-prebuild/artifact/를 쓰지 않음 — 납품 파일이 이미지에 들어가지 않음\n"
    ));
    assert!(log.contains(
        "[경고] Dockerfile이 .netis-prebuild/를 쓰지 않음 — 미리 빌드 산출물이 이미지에 들어가지 않을 수 있음\n"
    ));
    // the repo's Dockerfile path never writes .dockerignore or appends blocks
    assert!(!log.contains("[빌드 컨텍스트]"));
    assert!(!log.contains("[납품 파일]"));
}

#[test]
fn overrides_env_replaces_env_vars() {
    let fx = Fx::new();
    let sha = fx.push(BRANCH, &[("Dockerfile", b"FROM base\n")]);
    let task = fx.claim(
        &sha,
        json!({
            "envVars": [{"key": "APP_MODE", "value": "dev", "secret": false}],
            "deployOverrides": {
                "env": [
                    {"key": "B", "value": "2", "secret": false},
                    {"key": "  ", "value": "blank key", "secret": false},
                    {"key": "C", "value": "3", "secret": false},
                    {"key": "B", "value": "4", "secret": false},
                ],
                "files": [], "summary": null, "error": null,
            },
        }),
    );
    let run = fx.deploy(&task);
    assert_eq!(
        run.r.status, "DEPLOYED",
        "reason: {:?}",
        run.r.failure_reason
    );
    let args = fx.call("run");
    let envs: Vec<&String> = args
        .windows(2)
        .filter(|w| w[0] == "-e")
        .map(|w| &w[1])
        .collect();
    // LinkedHashMap: a repeated key keeps its first place and takes the last value
    assert_eq!(envs, ["B=4", "C=3"]);
    assert!(run.log().contains("[env 주입: 2개 키]\n"));
    assert!(!run.log().contains("[DB 연결]"));

    // overrides present but with no env at all: still replaces the task's env
    let task = fx.claim(
        &sha,
        json!({
            "envVars": [{"key": "APP_MODE", "value": "dev", "secret": false}],
            "deployOverrides": {"env": [], "files": [], "summary": "s", "error": null},
        }),
    );
    let run = fx.deploy(&task);
    assert!(!fx.call("run").contains(&"-e".to_string()));
    assert!(run.log().contains("[env 주입: 0개 키]\n[DB 연결] s\n"));
}

#[test]
fn built_sha_mismatch_line_and_reported_head_sha() {
    let fx = Fx::new();
    let recorded = fx.remote.head_sha(); // main's commit, not the branch tip
    let tip = fx.push(BRANCH, &[("Dockerfile", b"FROM base\n")]);
    let run = fx.deploy(&fx.claim(&recorded, json!({})));
    assert_eq!(
        run.r.status, "DEPLOYED",
        "reason: {:?}",
        run.r.failure_reason
    );
    assert!(run.log().contains(&format!(
        "[빌드 커밋] {} — 기록된 head_sha는 {}, 브랜치 끝을 빌드\n",
        sha7(&tip),
        sha7(&recorded)
    )));
    assert_eq!(run.r.head_sha.as_deref(), Some(tip.as_str()));
    let image = format!("netis-task-{TASK_ID}:{}", sha7(&tip));
    assert_eq!(run.r.deploy_image.as_deref(), Some(image.as_str()));
    assert!(fx.call("build").contains(&format!("NETIS_GIT_SHA={tip}")));

    // the recorded sha is compared case-insensitively (Java lower-cases it)
    let run = fx.deploy(&fx.claim(&tip.to_uppercase(), json!({})));
    assert!(
        run.log()
            .starts_with(&format!("[빌드 커밋] {}\n", sha7(&tip))),
        "{}",
        run.log()
    );
}

#[test]
fn worktree_removed_on_success_kept_on_failure() {
    let mut fx = Fx::new();
    let sha = fx.push(BRANCH, &[("Dockerfile", b"FROM base\n")]);
    let run = fx.deploy(&fx.claim(&sha, json!({})));
    assert_eq!(
        run.r.status, "DEPLOYED",
        "reason: {:?}",
        run.r.failure_reason
    );
    assert!(!fx.worktree().exists(), "worktree left after success");

    fx.script["build"] = json!([fail(1, "boom\n")]);
    let run = fx.deploy(&fx.claim(&sha, json!({})));
    assert_eq!(run.r.status, "DEPLOY_FAILED");
    assert!(
        fx.worktree().join("Dockerfile").exists(),
        "worktree gone after failure"
    );
    // Ruling 8: a docker failure that is not a generic exception keeps the docker log
    let log = run.log();
    assert!(
        log.contains("[env 주입: 0개 키]\n$ docker build -t "),
        "{log}"
    );
    assert!(log.contains("boom\n"), "{log}");
}

#[test]
fn relay_lines_and_result_log_follow_java_split() {
    let mut fx = Fx::new();
    fx.claude_env = vec![(
        "FAKE_CLAUDE_SCRIPT".to_string(),
        r#"[{"stream":"out","text":"compiling module a\n"}]"#.to_string(),
    )];
    let sha = fx.push(
        BRANCH,
        &[
            (
                "Dockerfile",
                b"FROM base\nCOPY .netis-prebuild/app.war /app.war\n",
            ),
            ("target/app.war", b"war"),
        ],
    );
    let run = fx.deploy(&fx.claim(&sha, json!({"prebuild": prebuild("target/*.war")})));
    assert_eq!(
        run.r.status, "DEPLOYED",
        "reason: {:?}",
        run.r.failure_reason
    );

    let relay = &run.relay;
    for want in [
        "[미리 빌드] $ ",
        "compiling module a",
        "[미리 빌드 산출물] ",
        "$ docker build -t ",
        "Step 1/3 : FROM base",
    ] {
        assert!(has_line(relay, want), "relay misses {want:?}: {relay:?}");
    }
    for summary in [
        "[빌드 커밋]",
        "[기존 Dockerfile 사용]",
        "[containerPort=",
        "[env 주입:",
    ] {
        assert!(
            !relay.iter().any(|l| l.contains(summary)),
            "summary line {summary:?} relayed"
        );
    }

    let log = run.log();
    for want in [
        "[빌드 커밋] ",
        "[미리 빌드] $ ",
        "[미리 빌드 산출물] ",
        "[기존 Dockerfile 사용]",
        "[containerPort=",
        "[env 주입:",
        "$ docker build -t ",
        "Step 1/3 : FROM base",
    ] {
        assert!(log.contains(want), "result log misses {want:?}: {log}");
    }
    assert!(
        !log.contains("compiling module a"),
        "prebuild output belongs to the relay only"
    );
}

#[test]
fn generated_path_summary_lines_stay_out_of_the_relay() {
    let mut fx = Fx::new();
    fx.claude_env = vec![dockerfiles(&[
        "FROM tomcat:9.0\nCOPY .netis-prebuild/app.war /usr/local/tomcat/webapps/ROOT.war\nEXPOSE 8080\n",
    ])];
    let sha = fx.push(
        BRANCH,
        &[
            ("target/app.war", b"war"),
            (".netis-artifact/bundle.zip", b"zip"),
        ],
    );
    let task = fx.claim(
        &sha,
        json!({
            "prebuild": prebuild("target/*.war"),
            "deployOverrides": {
                "env": [], "files": [],
                "summary": "netis@db.example.test:3306/netis", "error": null,
            },
        }),
    );
    let run = fx.deploy(&task);
    assert_eq!(
        run.r.status, "DEPLOYED",
        "reason: {:?}",
        run.r.failure_reason
    );
    let log = run.log();
    for summary in [
        "[빌드 커밋] ",
        "[Dockerfile 없음",
        "[베이스 이미지] ",
        "[로케일] ",
        "[납품 파일] ",
        "[빌드 컨텍스트] ",
        "[containerPort=",
        "[env 주입: ",
        "[DB 연결] ",
    ] {
        assert!(
            log.contains(summary),
            "result log misses {summary:?}: {log}"
        );
        assert!(
            !run.relay.iter().any(|l| l.contains(summary)),
            "summary line {summary:?} relayed: {:?}",
            run.relay
        );
    }
    // the screen still gets the prebuild and the docker lines
    for want in ["[미리 빌드] $ ", "[미리 빌드 납품] ", "$ docker build -t "] {
        assert!(has_line(&run.relay, want), "relay misses {want:?}");
    }
}

// ---- deploy: failures ----------------------------------------------------------------------

#[test]
fn missing_head_branch_fails_before_git() {
    let fx = Fx::new();
    for head in [Value::Null, json!("  ")] {
        let task = fx.claim_on("unused", "0000000", json!({"headBranch": head}));
        let run = fx.deploy(&task);
        assert_eq!(run.r.status, "DEPLOY_FAILED");
        assert_eq!(run.reason(), "head 브랜치 정보 없음 (PR생성 안 된 task?)");
        assert_eq!(run.r.deploy_log, None, "Java reports a null log here");
        assert!(run.relay.is_empty());
    }
    assert!(!fx.repos().exists(), "git ran");
    assert!(fx.calls().is_empty());
}

#[test]
fn override_error_fails_with_that_reason_before_git() {
    let fx = Fx::new();
    let task = fx.claim(
        "0000000",
        json!({"deployOverrides": {
            "env": [], "files": [], "summary": null,
            "error": "배포 덮어쓰기 준비 실패: IllegalStateException",
        }}),
    );
    let run = fx.deploy(&task);
    assert_eq!(run.r.status, "DEPLOY_FAILED");
    assert_eq!(
        run.reason(),
        "배포 덮어쓰기 준비 실패: IllegalStateException"
    );
    assert_eq!(run.r.deploy_log.as_deref(), Some(""));
    assert!(!fx.repos().exists(), "git ran");
    assert!(fx.calls().is_empty());
}

#[test]
fn claude_nonzero_exit_reason() {
    let mut fx = Fx::new();
    fx.claude_env = vec![
        ("FAKE_CLAUDE_EXIT".to_string(), "2".to_string()),
        (
            "FAKE_CLAUDE_STDERR".to_string(),
            "claude broke\n".to_string(),
        ),
    ];
    let sha = fx.push(BRANCH, &[("app.txt", b"app")]);
    let run = fx.deploy(&fx.claim(&sha, json!({})));
    assert_eq!(run.r.status, "DEPLOY_FAILED");
    assert_eq!(run.reason(), "Dockerfile 생성 claude exit=2");
    assert!(run.log().contains("[Dockerfile 없음 → claude 생성]\n"));
    assert!(run.log().contains("claude broke"), "{}", run.log());
    assert_eq!(fx.count("build"), 0);
}

#[test]
fn claude_timeout_reason_is_io_exception() {
    let mut fx = Fx::new();
    fx.cfg.dockerfile_timeout = Duration::from_secs(1);
    fx.claude_env = vec![("FAKE_CLAUDE_SLEEP_MS".to_string(), "20000".to_string())];
    let sha = fx.push(BRANCH, &[("app.txt", b"app")]);
    let run = fx.deploy(&fx.claim(&sha, json!({})));
    assert_eq!(run.reason(), "IOException: claude timeout after PT1S");
    // Java throws before the output tail is appended: the log ends at the generation line
    assert!(
        run.log().ends_with("[Dockerfile 없음 → claude 생성]\n"),
        "{}",
        run.log()
    );
    assert!(fx.calls().is_empty());
}

#[test]
fn claude_did_not_create_dockerfile_reason() {
    let fx = Fx::new();
    let sha = fx.push(BRANCH, &[("app.txt", b"app")]);
    let run = fx.deploy(&fx.claim(&sha, json!({})));
    assert_eq!(run.reason(), "claude가 Dockerfile을 생성하지 못함");
    assert_eq!(fx.claude_calls(), 1);
    assert!(fx.calls().is_empty());
}

#[test]
fn prebuild_failure_reason_and_log_tail() {
    let mut fx = Fx::new();
    fx.claude_env = vec![
        (
            "FAKE_CLAUDE_SCRIPT".to_string(),
            r#"[{"stream":"out","text":"compile error at Foo.java\n"}]"#.to_string(),
        ),
        ("FAKE_CLAUDE_EXIT".to_string(), "3".to_string()),
    ];
    let sha = fx.push(BRANCH, &[("Dockerfile", b"FROM base\n")]);
    let run = fx.deploy(&fx.claim(&sha, json!({"prebuild": prebuild("target/*.war")})));
    assert_eq!(run.r.status, "DEPLOY_FAILED");
    assert_eq!(run.reason(), "미리 빌드 실패 (exit=3)");
    assert_eq!(
        run.log(),
        format!(
            "[빌드 커밋] {}\n[미리 빌드] $ {} (도구=워커 env)\ncompile error at Foo.java\n",
            sha7(&sha),
            prebuild_command()
        )
    );
    assert!(has_line(&run.relay, "compile error at Foo.java"));
    assert!(fx.calls().is_empty());
}

fn override_files(path: &str) -> Value {
    json!({
        "env": [
            {"key": "DB_URL", "value": "jdbc:mysql://db.example.test:3306/netis", "secret": false},
            {"key": "DB_PASSWORD", "value": SECRET, "secret": true},
        ],
        "files": [{"path": path, "entries": {
            "db.url": "jdbc:mysql://db.example.test:3306/netis",
            "db.password": SECRET,
        }}],
        "summary": "netis@db.example.test:3306/netis",
        "error": null,
    })
}

const PROPS: &str = "WEB-INF/classes/app.properties";
const TOMCAT_DOCKERFILE: &str = "FROM tomcat:9.0-jdk17\nCOPY .netis-prebuild/app.war /usr/local/tomcat/webapps/ROOT.war\nEXPOSE 8080\n";

#[test]
fn override_files_require_prebuild_war_and_no_repo_dockerfile() {
    let fx = Fx::new();
    let war_bytes = war(&[(PROPS, b"db.url=jdbc:old\n")]);

    let sha = fx.push("no-prebuild", &[("target/app.war", &war_bytes)]);
    let run = fx.deploy(&fx.claim_on(
        "no-prebuild",
        &sha,
        json!({"deployOverrides": override_files(PROPS)}),
    ));
    assert_eq!(
        run.reason(),
        "설정 파일 덮어쓰기는 미리 빌드가 켜진 레포에서만 됩니다"
    );

    let sha = fx.push("jar", &[("target/app.jar", b"jar")]);
    let run = fx.deploy(&fx.claim_on(
        "jar",
        &sha,
        json!({"deployOverrides": override_files(PROPS), "prebuild": prebuild("target/*.jar")}),
    ));
    assert_eq!(
        run.reason(),
        "설정 파일 덮어쓰기는 WAR 산출물에만 됩니다: app.jar"
    );

    let sha = fx.push(
        "repo-dockerfile",
        &[
            ("target/app.war", &war_bytes),
            ("Dockerfile", b"FROM tomcat:9.0\n"),
        ],
    );
    let run = fx.deploy(&fx.claim_on(
        "repo-dockerfile",
        &sha,
        json!({"deployOverrides": override_files(PROPS), "prebuild": prebuild("target/*.war")}),
    ));
    assert_eq!(
        run.reason(),
        "레포에 Dockerfile이 있어 설정 파일 덮어쓰기를 붙이지 않습니다 — 배포 DB를 '고르지 않음'으로 바꾸거나 레포 Dockerfile을 빼세요"
    );
    assert!(run.log().starts_with("[빌드 커밋] "), "{}", run.log());

    assert_eq!(fx.claude_calls(), 0);
    assert_eq!(fx.count("build"), 0);
    assert!(!fx.override_dir().exists());
}

#[test]
fn override_files_need_a_plain_tomcat_image() {
    let mut fx = Fx::new();
    let war_bytes = war(&[(PROPS, b"db.url=jdbc:old\n")]);
    let sha = fx.push(BRANCH, &[("target/app.war", &war_bytes)]);
    let task = fx.claim(
        &sha,
        json!({"deployOverrides": override_files(PROPS), "prebuild": prebuild("target/*.war")}),
    );

    fx.claude_env = vec![dockerfiles(&[
        "FROM jetty:11\nCOPY .netis-prebuild/app.war /x\n",
    ])];
    let run = fx.deploy(&task);
    assert_eq!(
        run.reason(),
        "설정 파일 덮어쓰기는 tomcat 이미지에서만 됩니다: jetty:11"
    );

    fx.claude_env = vec![dockerfiles(&[
        "FROM tomcat:9.0\nRUN sed -i 's/x/y/' conf/context.xml\n",
    ])];
    let run = fx.deploy(&task);
    assert_eq!(
        run.reason(),
        "생성한 Dockerfile이 Tomcat 설정을 직접 바꿨습니다 — 다시 배포하세요"
    );
    // the generation prompt carried the override rule
    let stdin = fx.claude_rec()["stdin"].as_str().unwrap().to_string();
    assert!(
        stdin.ends_with(
            &netis_worker_rs::contract::deploy_texts()
                .rules
                .config_override
        )
    );
    assert_eq!(fx.count("build"), 0);
    assert!(!fx.override_dir().exists());
}

#[test]
fn override_path_end_to_end() {
    let mut fx = Fx::new();
    fx.claude_env = vec![dockerfiles(&[TOMCAT_DOCKERFILE])];
    let war_bytes = war(&[(PROPS, b"db.url=jdbc:old\n")]);
    let sha = fx.push(BRANCH, &[("target/app.war", &war_bytes)]);
    let task = fx.claim(
        &sha,
        json!({
            "envVars": [{"key": "APP_MODE", "value": "dev", "secret": false}],
            "deployOverrides": override_files(PROPS),
            "prebuild": prebuild("target/*.war"),
        }),
    );
    let copy_file = fx.override_dir().join(PROPS);
    let mut copied: Option<String> = None;
    let mut relay: Vec<String> = Vec::new();
    let r = fx.deploy_with(&task, &mut |line| {
        if line.starts_with("$ docker cp ") {
            copied = std::fs::read_to_string(&copy_file).ok();
        }
        relay.push(line.to_string());
    });
    assert_eq!(r.status, "DEPLOYED", "reason: {:?}", r.failure_reason);

    let subs = fx.subs();
    assert!(subs.contains(&"create".to_string()) && subs.contains(&"start".to_string()));
    assert!(!subs.contains(&"run".to_string()));
    let cp = fx.call("cp");
    let expected = docker::copy_args_for(&fx.override_dir(), CONTAINER);
    assert_eq!(cp, expected[1..]);
    let create = fx.call("create");
    assert!(create.contains(&format!("DB_PASSWORD={SECRET}")));
    assert!(!create.iter().any(|a| a.starts_with("APP_MODE=")));

    let copied = copied.expect("override copy existed while docker cp ran");
    assert!(copied.starts_with("db.url=jdbc:old\n"), "{copied}");
    assert!(copied.contains("# Symphony 배포 덮어쓰기"));
    assert!(copied.contains(&format!("db.password={SECRET}")));
    assert!(!fx.override_dir().exists(), "override copy left behind");
    assert!(
        !fx.override_root().exists(),
        "empty override root left behind"
    );

    let log = r.deploy_log.unwrap();
    for want in [
        "[설정 덮어쓰기] tomcat 9 블록 추가\n",
        "[env 주입: 2개 키]\n[DB 연결] netis@db.example.test:3306/netis\n",
    ] {
        assert!(log.contains(want), "missing {want:?} in {log}");
    }
    assert!(!log.contains(SECRET));
    assert!(relay.iter().all(|l| !l.contains(SECRET)));
    let stdin = fx.claude_rec()["stdin"].as_str().unwrap().to_string();
    assert!(
        stdin.contains(
            &netis_worker_rs::contract::deploy_texts()
                .rules
                .config_override
        )
    );
}

#[test]
fn override_dir_removed_on_failure_too() {
    let mut fx = Fx::new();
    fx.claude_env = vec![dockerfiles(&[TOMCAT_DOCKERFILE])];
    fx.script["build"] = json!([fail(1, "boom\n")]);
    let war_bytes = war(&[(PROPS, b"db.url=jdbc:old\n")]);
    let sha = fx.push(BRANCH, &[("target/app.war", &war_bytes)]);

    let task = fx.claim(
        &sha,
        json!({"deployOverrides": override_files(PROPS), "prebuild": prebuild("target/*.war")}),
    );
    let dir = fx.override_dir();
    let mut existed = false;
    let r = fx.deploy_with(&task, &mut |line| {
        if line.starts_with("$ docker build") {
            existed = dir.join(PROPS).is_file();
        }
    });
    assert_eq!(
        r.failure_reason.as_deref(),
        Some("docker build 실패 (exit=1)")
    );
    assert!(existed, "the copy was written before the build");
    assert!(!fx.override_dir().exists(), "override copy left behind");

    // a missing entry fails while writing the copies: removed as well
    let task = fx.claim(
        &sha,
        json!({
            "deployOverrides": override_files("WEB-INF/classes/missing.properties"),
            "prebuild": prebuild("target/*.war"),
        }),
    );
    let run = fx.deploy(&task);
    assert!(
        run.reason().starts_with("WAR에 설정 파일이 없습니다: "),
        "{}",
        run.reason()
    );
    assert!(!fx.override_dir().exists(), "override copy left behind");

    // a docker call over its time limit: removed as well
    fx.script["build"] = json!([{"exit": 0, "sleepMs": 20000}]);
    fx.cfg.build_timeout = Duration::from_secs(1);
    let task = fx.claim(
        &sha,
        json!({"deployOverrides": override_files(PROPS), "prebuild": prebuild("target/*.war")}),
    );
    let run = fx.deploy(&task);
    assert!(
        run.reason()
            .starts_with("IOException: process timeout (1s): docker build "),
        "{}",
        run.reason()
    );
    assert!(!fx.override_dir().exists(), "override copy left behind");
}

#[test]
fn worktree_add_failure_is_a_process_exception() {
    let mut fx = Fx::new();
    fx.script["build"] = json!([fail(1, "boom\n")]); // keeps the worktree
    let sha = fx.push(BRANCH, &[("Dockerfile", b"FROM base\n")]);
    let run = fx.deploy(&fx.claim(&sha, json!({})));
    assert_eq!(run.reason(), "docker build 실패 (exit=1)");

    // registered, locked and missing: `git worktree add --force` refuses that path
    let cache = fx.repos().join("_gitlab").join("acme+widgets");
    git(
        &cache,
        &["worktree", "lock", fx.worktree().to_str().unwrap()],
    );
    std::fs::remove_dir_all(fx.worktree()).unwrap();
    let run = fx.deploy(&fx.claim(&sha, json!({})));
    assert_eq!(run.r.status, "DEPLOY_FAILED");
    assert!(
        run.reason().starts_with(
            "ProcessException: process failed (128): git -c core.longpaths=true worktree add --force --detach "
        ),
        "{}",
        run.reason()
    );
    // Java's generic catch keeps the log written so far: nothing yet
    assert_eq!(run.r.deploy_log.as_deref(), Some(""));
    assert!(fx.calls().is_empty());
}

#[test]
fn failure_reasons_use_java_prefixes() {
    let mut fx = Fx::new();
    let sha = fx.push(BRANCH, &[("Dockerfile", b"FROM base\nEXPOSE 9090\n")]);
    let task = fx.claim(&sha, json!({}));

    // a failing docker run (not a port conflict)
    fx.script["run"] = json!([fail(125, "docker: invalid mount config\n")]);
    let run = fx.deploy(&task);
    assert!(
        run.reason().starts_with(
            "ProcessException: process failed (125): docker run -d --name netis-task-9000001 -p 19000:9090"
        ),
        "{}",
        run.reason()
    );
    assert_eq!(fx.count("run"), 1, "other failures are not retried");
    // Ruling 8: a generic exception drops the docker log (the relay already carried it)
    assert!(
        run.log()
            .ends_with("[containerPort=9090]\n[env 주입: 0개 키]\n"),
        "{}",
        run.log()
    );
    assert!(has_line(&run.relay, "$ docker build -t "));

    // three port conflicts in a row
    fx.script["run"] = json!([fail(
        125,
        "docker: Bind for 0.0.0.0:19000 failed: port is already allocated\n"
    )]);
    let run = fx.deploy(&task);
    assert!(
        run.reason()
            .starts_with("ProcessException: process failed (125): docker run -d"),
        "{}",
        run.reason()
    );
    assert!(
        run.log()
            .ends_with("[포트 충돌: 19000, 19001, 19002 — 3번 모두 사용 중]\n"),
        "{}",
        run.log()
    );
    assert_eq!(fx.count("run"), 3);

    // no free port in the range
    fx.script = healthy();
    fx.script["ps"] = json!([ok("0.0.0.0:19000->80/tcp\n0.0.0.0:19001->80/tcp\n")]);
    fx.cfg.port_to = 19001;
    let run = fx.deploy(&task);
    assert_eq!(
        run.reason(),
        "IllegalStateException: 사용 가능한 포트가 범위에 없음: 19000-19001"
    );

    // a docker call over its time limit
    fx.script = healthy();
    fx.script["build"] = json!([{"exit": 0, "sleepMs": 20000}]);
    fx.cfg.build_timeout = Duration::from_secs(1);
    let run = fx.deploy(&task);
    assert_eq!(
        run.reason(),
        format!(
            "IOException: process timeout (1s): docker build -t netis-task-9000001:{} --label netis-maker.task=9000001 --build-arg NETIS_GIT_SHA={sha} .",
            sha7(&sha)
        )
    );

    // git: a branch the remote does not have
    let run = fx.deploy(&fx.claim_on("no/such-branch", &sha, json!({})));
    assert!(
        run.reason().starts_with("IOException: git failed ("),
        "{}",
        run.reason()
    );
}

#[test]
fn secret_env_value_masked_everywhere() {
    let secret_env = json!([{"key": "DB_PASSWORD", "value": SECRET, "secret": true}]);
    let leaked = |text: &str| text.contains(SECRET) || text.contains("sword-123");

    // success: prebuild output, build output and the container log all echo the secret
    let mut fx = Fx::new();
    fx.claude_env = vec![(
        "FAKE_CLAUDE_SCRIPT".to_string(),
        format!(r#"[{{"stream":"out","text":"password is {SECRET}\n"}}]"#),
    )];
    fx.script["build"] = json!([ok(&format!("Step 2/3 : ENV X={SECRET}\n"))]);
    fx.script["logs"] = json!([ok(&format!("connecting with {SECRET}\n"))]);
    let sha = fx.push(
        BRANCH,
        &[
            (
                "Dockerfile",
                b"FROM base\nCOPY .netis-prebuild/app.war /a.war\n",
            ),
            ("target/app.war", b"war"),
        ],
    );
    let task = fx.claim(
        &sha,
        json!({"envVars": secret_env, "prebuild": prebuild("target/*.war")}),
    );
    let run = fx.deploy(&task);
    assert_eq!(
        run.r.status, "DEPLOYED",
        "reason: {:?}",
        run.r.failure_reason
    );
    assert!(!leaked(run.log()), "{}", run.log());
    assert!(run.relay.iter().all(|l| !leaked(l)), "{:?}", run.relay);
    assert!(run.relay.iter().any(|l| l.contains("password is •••")));

    // failure: the docker run output carries the secret into the reason
    fx.script["run"] = json!([fail(125, &format!("docker: bad value {SECRET}\n"))]);
    let run = fx.deploy(&task);
    assert_eq!(run.r.status, "DEPLOY_FAILED");
    assert!(!leaked(run.reason()), "{}", run.reason());
    assert!(run.reason().contains("•••"));
    assert!(!leaked(run.log()));

    // prebuild failure whose output tail cut falls inside the secret: masked before the cut
    let filler = "B".repeat(8000 - 1 - 9);
    let mut fx = Fx::new();
    fx.claude_env = vec![
        (
            "FAKE_CLAUDE_SCRIPT".to_string(),
            json!([{"stream": "out", "text": format!("{SECRET}{filler}\n")}]).to_string(),
        ),
        ("FAKE_CLAUDE_EXIT".to_string(), "1".to_string()),
    ];
    let sha = fx.push(BRANCH, &[("Dockerfile", b"FROM base\n")]);
    let run = fx.deploy(&fx.claim(
        &sha,
        json!({"envVars": secret_env, "prebuild": prebuild("target/*.war")}),
    ));
    assert_eq!(run.reason(), "미리 빌드 실패 (exit=1)");
    assert!(!leaked(run.log()), "a piece of the secret survived the cut");

    // claude output (generation path) with the secret
    let mut fx = Fx::new();
    fx.claude_env = vec![
        (
            "FAKE_CLAUDE_STDERR".to_string(),
            format!("using {SECRET}\n"),
        ),
        ("FAKE_CLAUDE_EXIT".to_string(), "1".to_string()),
    ];
    let sha = fx.push(BRANCH, &[("app.txt", b"app")]);
    let run = fx.deploy(&fx.claim(&sha, json!({"envVars": secret_env})));
    assert_eq!(run.reason(), "Dockerfile 생성 claude exit=1");
    assert!(!leaked(run.log()), "{}", run.log());
    assert!(run.log().contains("using •••"));
}

#[test]
fn panic_becomes_failed_result_and_cleans_override_dir() {
    let mut fx = Fx::new();
    fx.claude_env = vec![dockerfiles(&[TOMCAT_DOCKERFILE])];
    let war_bytes = war(&[(PROPS, b"db.url=jdbc:old\n")]);
    let sha = fx.push(BRANCH, &[("target/app.war", &war_bytes)]);
    let task = fx.claim(
        &sha,
        json!({"deployOverrides": override_files(PROPS), "prebuild": prebuild("target/*.war")}),
    );
    let dir = fx.override_dir();
    let mut existed = false;
    let r = fx.deploy_with(&task, &mut |line| {
        if line.starts_with("$ docker build") {
            existed = dir.join(PROPS).is_file();
            panic!("relay boom {SECRET}");
        }
    });
    assert!(existed, "the panic came after the copy was written");
    assert_eq!(r.status, "DEPLOY_FAILED");
    assert_eq!(
        r.failure_reason.as_deref(),
        Some("처리 중 예외: panic: relay boom •••")
    );
    assert_eq!(r.deploy_log, None, "Java reports a null log here");
    assert!(!fx.override_dir().exists(), "override copy left behind");
}

// ---- deploy: public DNS --------------------------------------------------------------------

fn cf_ok(result: &str) -> (u16, String) {
    (
        200,
        format!(r#"{{"success":true,"errors":[],"result":{result}}}"#),
    )
}

#[test]
fn dns_registered_after_health_and_log_lines() {
    let mut fx = Fx::new();
    let record = fx.docker_record();
    // docker calls already made when each DNS request arrived
    let seen: Arc<Mutex<Vec<Vec<String>>>> = Arc::new(Mutex::new(Vec::new()));
    let seen2 = seen.clone();
    let srv = FakeServer::start(move |r| {
        let subs: Vec<String> = std::fs::read_to_string(&record)
            .unwrap_or_default()
            .lines()
            .map(|l| {
                serde_json::from_str::<Value>(l).unwrap()["args"][0]
                    .as_str()
                    .unwrap()
                    .to_string()
            })
            .collect();
        seen2.lock().unwrap().push(subs);
        if r.method == "GET" {
            cf_ok("[]")
        } else {
            cf_ok(r#"{"id":"rec1"}"#)
        }
    });
    fx.use_dns(&srv);
    let sha = fx.push(BRANCH, &[("Dockerfile", b"FROM base\n")]);
    let run = fx.deploy(&fx.claim(&sha, json!({})));
    assert_eq!(
        run.r.status, "DEPLOYED",
        "reason: {:?}",
        run.r.failure_reason
    );

    let host = "task-9000001-win.apps.example.test";
    assert_eq!(
        run.r.deploy_url.as_deref(),
        Some("https://task-9000001-win.apps.example.test")
    );
    let reqs = srv.requests();
    assert_eq!(reqs.len(), 2);
    assert_eq!(reqs[1].method, "POST");
    assert!(
        reqs[1]
            .body
            .contains(r#""comment":"netis-maker:java-worker-1""#)
    );
    assert!(reqs[1].body.contains(&format!(r#""name":"{host}""#)));
    for subs in seen.lock().unwrap().iter() {
        assert_eq!(
            subs,
            &["build", "rm", "ps", "run", "inspect", "update", "logs"],
            "DNS before the docker deploy finished"
        );
    }

    let line = format!("[공개 주소 DNS 등록: {host}]");
    let health = run
        .relay
        .iter()
        .position(|l| l.contains("[헬스체크 통과"))
        .expect("health line relayed");
    let dns = run
        .relay
        .iter()
        .position(|l| *l == line)
        .expect("dns line relayed");
    assert!(health < dns);
    assert!(run.log().ends_with(&format!("\n{line}\n")), "{}", run.log());
    let args = fx.call("run");
    assert!(args.windows(2).any(|w| w == ["--network", "netis-deploy"]));
}

#[test]
fn dns_failure_stops_container_and_fails() {
    let mut fx = Fx::new();
    let srv = FakeServer::start(|_r| {
        (
            500,
            r#"{"success":false,"errors":[{"code":1000,"message":"boom"}]}"#.to_string(),
        )
    });
    fx.use_dns(&srv);
    let sha = fx.push(BRANCH, &[("Dockerfile", b"FROM base\n")]);
    let run = fx.deploy(&fx.claim(&sha, json!({})));
    assert_eq!(run.r.status, "DEPLOY_FAILED");
    let cause = "Cloudflare API GET 실패 (HTTP 500): 1000 boom";
    assert_eq!(run.reason(), format!("공개 주소 DNS 등록 실패: {cause}"));
    let line = format!("[공개 주소 DNS 등록 실패: task-9000001-win.apps.example.test — {cause}]");
    assert!(run.relay.contains(&line), "{:?}", run.relay);
    assert!(run.log().ends_with(&format!("\n{line}\n")), "{}", run.log());
    let calls = fx.calls();
    assert_eq!(calls.last().unwrap(), &["rm", "-f", CONTAINER]);
    assert_eq!(
        fx.subs()[..7],
        ["build", "rm", "ps", "run", "inspect", "update", "logs"]
    );
    assert!(srv.requests().iter().all(|r| r.method == "GET"));
    assert!(fx.worktree().exists(), "worktree kept after a failure");
}

// ---- undeploy ------------------------------------------------------------------------------

#[test]
fn undeploy_reports_pr_created_with_log_text() {
    let fx = Fx::new();
    let r = fx.undeploy();
    assert_eq!(r.status, "PR_CREATED");
    assert_eq!(r.worker_id, WORKER);
    assert_eq!(
        r.deploy_log.as_deref(),
        Some("container netis-task-9000001 중지/제거")
    );
    assert_eq!(r.failure_reason, None);
    assert_eq!(fx.calls(), [["rm", "-f", CONTAINER]]);
}

#[test]
fn undeploy_deletes_dns_and_ignores_dns_failure() {
    let mut fx = Fx::new();
    let srv = FakeServer::start(|r| {
        if r.method == "GET" {
            cf_ok(r#"[{"id":"rec7","name":"task-9000001-win.apps.example.test"}]"#)
        } else {
            cf_ok("{}")
        }
    });
    fx.use_dns(&srv);
    let r = fx.undeploy();
    assert_eq!(r.status, "PR_CREATED");
    let reqs = srv.requests();
    assert_eq!(reqs.len(), 2);
    assert!(
        reqs[0]
            .url
            .contains("name.exact=task-9000001-win.apps.example.test")
    );
    assert_eq!(reqs[1].method, "DELETE");
    assert!(reqs[1].url.ends_with("/dns_records/rec7"));

    let broken = FakeServer::start(|_r| (500, r#"{"success":false}"#.to_string()));
    fx.use_dns(&broken);
    let r = fx.undeploy();
    assert_eq!(r.status, "PR_CREATED", "a DNS failure is only a warning");
    assert_eq!(r.failure_reason, None);
    assert_eq!(broken.requests().len(), 1);
}

#[test]
fn undeploy_timeout_is_deploy_failed_with_prefix() {
    let mut fx = Fx::new();
    let srv = FakeServer::start(|_r| cf_ok("[]"));
    fx.use_dns(&srv);
    fx.script["rm"] = json!([{"exit": 0, "sleepMs": 20000}]);
    fx.timeouts = Some(Timeouts {
        rm: Duration::from_secs(1),
        ..Timeouts::default()
    });
    let r = fx.undeploy();
    assert_eq!(r.status, "DEPLOY_FAILED");
    assert_eq!(
        r.failure_reason.as_deref(),
        Some(
            "중지 실패: 컨테이너 중지 실패: process timeout (1s): docker rm -f netis-task-9000001"
        )
    );
    assert_eq!(r.deploy_log, None, "Java reports a null log here");
    assert!(
        srv.requests().is_empty(),
        "no DNS delete after a failed stop"
    );
}
