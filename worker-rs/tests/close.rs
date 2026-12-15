//! The close flow (`close::process_close`, Java `TaskCloser.process`) end to end against an
//! in-process fake API and fake GitLab (one tiny_http server on 127.0.0.1, OS-assigned port),
//! `fake-docker`, `fake-claude`, a temporary vault and local git remotes. Never the real API,
//! GitLab, docker, claude or vault.
//!
//! Also replays the Java cases of `TaskCloser.sum` / `usageOf` (`close-usage-sum.json`) and
//! `TaskCloser.neverDeployed` (`close-never-deployed.json`).
#![cfg(feature = "test-bins")]

mod common;

use common::TempDir;
use common::deploy::fake_deploy_config;
use common::git::{Remote, git};
use common::http::{FakeServer, Recorded};
use netis_worker_rs::api::ApiClient;
use netis_worker_rs::claude::ClaudeExec;
use netis_worker_rs::close::{self, CloseDeps};
use netis_worker_rs::closer::{
    CloseError, Closer, GitLabCloser, conflict_refused, head_mismatch_hint,
};
use netis_worker_rs::config::{CloseConfig, ClosePatchConfig};
use netis_worker_rs::contract::has_close_text;
use netis_worker_rs::deploy::{self, DeployDeps};
use netis_worker_rs::docker::Docker;
use netis_worker_rs::dto::{CloseArtifactSpec, CloseContext, ResultRequest, TaskClaim, Usage};
use netis_worker_rs::mcp::McpSupport;
use netis_worker_rs::repo::{GitCache, RepoRef};
use netis_worker_rs::worktree::Worktrees;
use regex::Regex;
use serde_json::{Value, json};
use std::cell::RefCell;
use std::ffi::OsString;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::Command;
use std::rc::Rc;
use std::time::Duration;

const TASK: i64 = 9000001;
const WORKER: &str = "w-1";
const HEAD_SHA: &str = "0123456789abcdef0123456789abcdef01234567";
const MERGE_SHA: &str = "89abcdef0123456789abcdef0123456789abcdef";
const HEAD_BRANCH: &str = "netismaker/task-9000001-x";
/// Configured GitLab token (too short for the bare-token mask: only the literal replacement of
/// the configured token can hide it).
const TOKEN: &str = "glpat-FAKEFAKEFAKE";
/// A token-shaped string the bare-token mask must hide.
const BARE_TOKEN: &str = "glpat-FAKEBAREBAREBARE1";
const PROJECT: &str = "/api/v4/projects/acme%2Fwidgets";
const BUNDLE: &str = "/opt/netis-artifact/widgets-bundle.zip";
const ARTIFACT_NAME: &str = "widgets-task-9000001-0123456.zip";
const NOTE_BODY: &str = "## 작업 요약\n위젯 목록에 검색 상자를 붙였다.\n";
const NOTE_PATH: &str = "HamonSoft/widgets/위젯-목록-검색-추가-작업9000001-2026-12-01.md";

// short request labels (GitLab paths are relative to the project)
const MR: &str = "GET /merge_requests/7";
const MERGE: &str = "PUT /merge_requests/7/merge";
const DEPENDENTS: &str =
    "GET /merge_requests?state=opened&per_page=100&target_branch=netismaker%2Ftask-9000001-x";
const DELETE: &str = "DELETE /repository/branches/netismaker%2Ftask-9000001-x";
const ARTIFACT_GET: &str = "GET artifact";
const ARTIFACT_PUT: &str = "PUT artifact";

fn today() -> time::Date {
    time::macros::date!(2026 - 12 - 01)
}

/// Usage of one fake claude call; two calls add up to `contract/result-closed.json`.
fn call_usage() -> Usage {
    Usage {
        cost_usd: 0.06,
        input_tokens: 50,
        output_tokens: 25,
        cache_creation_tokens: 10,
        cache_read_tokens: 5,
    }
}

fn twice(u: &Usage) -> Usage {
    Usage {
        cost_usd: 0.12,
        input_tokens: u.input_tokens * 2,
        output_tokens: u.output_tokens * 2,
        cache_creation_tokens: u.cache_creation_tokens * 2,
        cache_read_tokens: u.cache_read_tokens * 2,
    }
}

fn contract_text(name: &str) -> String {
    let path = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("contract")
        .join(name);
    fs::read_to_string(&path).unwrap_or_else(|e| panic!("read {path:?}: {e}"))
}

fn golden(name: &str) -> Value {
    serde_json::from_str(&contract_text(name)).unwrap()
}

/// A golden claim, parsed from its text (the usage costs keep their number text).
fn golden_claim(name: &str) -> TaskClaim {
    serde_json::from_str(&contract_text(name)).unwrap()
}

// ---- fake API + fake GitLab -------------------------------------------------------------------

/// What the fake GitLab and the fake API answer. `Default` is the happy path.
#[derive(Clone)]
struct Script {
    mr: (u16, Value),
    merge: (u16, Value),
    dependents: (u16, Value),
    retarget: (u16, String),
    delete: (u16, String),
    /// The close-progress step answered 500 (all others 200).
    progress_fails_at: Option<&'static str>,
    /// Body of failure answers (a server echoing secrets, say).
    echo: String,
}

fn opened_mr() -> Value {
    json!({
        "iid": 7, "state": "opened", "sha": HEAD_SHA, "draft": false,
        "detailed_merge_status": "mergeable", "merge_status": "can_be_merged",
        "has_conflicts": false, "title": "feat: 위젯 목록 검색 추가", "target_branch": "main"
    })
}

impl Default for Script {
    fn default() -> Script {
        Script {
            mr: (200, opened_mr()),
            merge: (
                200,
                json!({"iid": 7, "state": "merged", "merge_commit_sha": MERGE_SHA}),
            ),
            dependents: (200, json!([])),
            retarget: (200, "{}".into()),
            delete: (204, String::new()),
            progress_fails_at: None,
            echo: "boom".into(),
        }
    }
}

fn answer(s: &Script, r: &Recorded) -> (u16, String) {
    let url = r.url.as_str();
    let method = r.method.as_str();
    if url == format!("/worker/tasks/{TASK}/close-progress") {
        let body: Value = serde_json::from_str(&r.body).unwrap_or(Value::Null);
        if s.progress_fails_at.is_some() && body["step"].as_str() == s.progress_fails_at {
            return (500, s.echo.clone());
        }
        return (200, "{}".into());
    }
    if url == format!("/worker/tasks/{TASK}/artifact") && method == "GET" {
        return (404, String::new());
    }
    if url.starts_with(&format!("/worker/tasks/{TASK}/artifact?")) && method == "PUT" {
        let info = json!({"name": ARTIFACT_NAME, "sizeBytes": r.body.len(), "sha256": "ab"});
        return (200, info.to_string());
    }
    let Some(rest) = url.strip_prefix(PROJECT) else {
        return (599, "unexpected request".into());
    };
    let reply = |(status, body): &(u16, Value)| (*status, body.to_string());
    match method {
        "GET" if rest == "/merge_requests/7" => reply(&s.mr),
        "PUT" if rest == "/merge_requests/7/merge" => reply(&s.merge),
        "GET" if rest.starts_with("/merge_requests?state=opened") => reply(&s.dependents),
        "PUT" if rest.starts_with("/merge_requests/") => s.retarget.clone(),
        "DELETE" if rest.starts_with("/repository/branches/") => s.delete.clone(),
        "GET" if rest.starts_with("/repository/branches/") => (200, "{}".into()),
        _ => (599, "unexpected request".into()),
    }
}

/// A short, readable name for a recorded request.
fn label(r: &Recorded) -> String {
    let url = r.url.as_str();
    if let Some(rest) = url.strip_prefix(PROJECT) {
        return format!("{} {rest}", r.method);
    }
    if url.ends_with("/close-progress") {
        let v: Value = serde_json::from_str(&r.body).unwrap();
        return format!("progress {}", v["step"].as_str().unwrap());
    }
    if url.starts_with(&format!("/worker/tasks/{TASK}/artifact")) {
        return format!("{} artifact", r.method);
    }
    format!("{} {url}", r.method)
}

fn progress(step: &str) -> String {
    format!("progress {step}")
}

// ---- environment -------------------------------------------------------------------------------

/// Answer of the fake claude (every call gets the same one).
struct ClaudeAnswer {
    stdout: String,
    exit: i32,
}

/// The claude envelope `claude -p --output-format json` prints, with [`call_usage`].
fn envelope(result: &str) -> String {
    let u = call_usage();
    json!({
        "type": "result",
        "result": result,
        "total_cost_usd": u.cost_usd,
        "usage": {
            "input_tokens": u.input_tokens,
            "output_tokens": u.output_tokens,
            "cache_creation_input_tokens": u.cache_creation_tokens,
            "cache_read_input_tokens": u.cache_read_tokens,
        }
    })
    .to_string()
}

struct Env {
    root: TempDir,
    server: FakeServer,
    /// `CLOSE_OBSIDIAN_VAULT_DIR` (`None` = unset).
    vault: Option<PathBuf>,
    cfg: CloseConfig,
    claude: ClaudeAnswer,
    docker_script: Value,
    docker_bin: Option<PathBuf>,
    /// `None` = one GitLab closer with [`TOKEN`].
    closers: Option<Vec<Box<dyn Closer>>>,
    /// The close flow's clock (the note date).
    today: fn() -> time::Date,
    /// More environment for the fake claude (e.g. `FAKE_CLAUDE_SLEEPS_MS`).
    claude_extra_env: Vec<(&'static str, String)>,
}

impl Env {
    fn new(script: Script) -> Env {
        let root = TempDir::new("close");
        let vault = root.path().join("vault");
        // one candidate folder: the folder-pick claude runs (and answers none of them, so the
        // alias folder HamonSoft/widgets is used and recorded)
        fs::create_dir_all(vault.join("HamonSoft").join("other")).unwrap();
        let server = FakeServer::start(move |r| answer(&script, r));
        Env {
            cfg: CloseConfig {
                vault_dir: Some(vault.clone()),
                note_folder: "HamonSoft/netisMaker".into(),
                merge_method: "merge".into(),
                note_model: "sonnet".into(),
                note_timeout: Duration::from_secs(60),
                artifact_search_dirs: vec!["/usr/local/tomcat/webapps".into(), "/app".into()],
                artifact_copy_timeout: Duration::from_secs(60),
                artifact_upload_timeout: Duration::from_secs(60),
                gitlab_token: Some(TOKEN.into()),
                github_pat: None,
                test_only_project: None,
                branch_prefix: "netismaker/".into(),
                patch: ClosePatchConfig::default(),
            },
            root,
            server,
            vault: Some(vault),
            claude: ClaudeAnswer {
                stdout: envelope(NOTE_BODY),
                exit: 0,
            },
            docker_script: json!({"cp": [{"cpText": "bundle bytes"}]}),
            docker_bin: None,
            closers: None,
            today,
            claude_extra_env: Vec::new(),
        }
    }

    fn vault(&self) -> &Path {
        self.vault.as_deref().expect("vault")
    }

    fn git_url(&self) -> String {
        format!("{}/acme/widgets.git", self.server.base_url)
    }

    /// A golden claim aimed at this environment's fake GitLab.
    fn claim(&self, name: &str) -> TaskClaim {
        let mut t = golden_claim(name);
        t.git_url = Some(self.git_url());
        t
    }

    fn file(&self, name: &str) -> PathBuf {
        self.root.path().join(name)
    }

    fn repos_dir(&self) -> PathBuf {
        self.root.path().join("repos")
    }

    fn worktree_root(&self) -> PathBuf {
        fake_deploy_config(self.root.path()).worktree_root
    }

    /// The task's close work folder (`<repos sibling close>/task-<id>`).
    fn work_dir(&self) -> PathBuf {
        self.root.path().join("close").join(format!("task-{TASK}"))
    }

    /// The parent environment of the claude children.
    fn claude_env(&self) -> Vec<(OsString, OsString)> {
        let out = self.file("claude-stdout.bin");
        fs::write(&out, &self.claude.stdout).unwrap();
        let mut env: Vec<(OsString, OsString)> = ["SystemRoot", "PATH"]
            .iter()
            .filter_map(|k| std::env::var_os(k).map(|v| (OsString::from(k), v)))
            .collect();
        for (k, v) in [
            ("FAKE_CLAUDE_STDOUT_FILE", out),
            ("FAKE_CLAUDE_CALLS", self.file("claude-calls.txt")),
            ("FAKE_CLAUDE_RECORD", self.file("claude-record.json")),
        ] {
            env.push((k.into(), v.into_os_string()));
        }
        env.push((
            "FAKE_CLAUDE_EXIT".into(),
            self.claude.exit.to_string().into(),
        ));
        for (k, v) in &self.claude_extra_env {
            env.push((k.into(), v.into()));
        }
        env
    }

    fn run(&self, task: &TaskClaim) -> ResultRequest {
        let repos = self.repos_dir();
        let mut cfg = self.cfg.clone();
        cfg.vault_dir = self.vault.clone();
        let cache = GitCache {
            repos_dir: repos.clone(),
            github_pat: None,
            gitlab_token: cfg.gitlab_token.clone(),
            lock_wait: Duration::from_secs(10),
            lock_poll: Duration::from_millis(20),
            git_timeout: Duration::from_secs(60),
        };
        let mut deploy_cfg = fake_deploy_config(self.root.path());
        if let Some(bin) = &self.docker_bin {
            deploy_cfg.docker_bin = bin.clone();
        }
        let worktrees = Worktrees {
            root: deploy_cfg.worktree_root.clone(),
        };
        let claude = ClaudeExec {
            cli: env!("CARGO_BIN_EXE_fake-claude").into(),
            mcp: McpSupport::init(
                &self.file("absent.claude.json"),
                &self.file("worker-mcp.json"),
            ),
        };
        let docker = Docker::new(&deploy_cfg).with_env(vec![
            ("FAKE_DOCKER_SCRIPT".into(), self.docker_script.to_string()),
            (
                "FAKE_DOCKER_RECORD".into(),
                self.file("docker.jsonl").to_string_lossy().into_owned(),
            ),
        ]);
        let parent = self.claude_env();
        let deploy_deps = DeployDeps {
            worker_id: WORKER,
            cache: &cache,
            worktrees: &worktrees,
            claude: &claude,
            docker: &docker,
            dns: None,
            cfg: &deploy_cfg,
            repos_dir: &repos,
            parent_env: &parent,
            min_regenerate_time: deploy::MIN_REGENERATE_TIME,
        };
        let api = ApiClient::new(
            &self.server.base_url,
            "fake-api-key",
            WORKER,
            &["CLOSE".to_string()],
        );
        let gitlab: Vec<Box<dyn Closer>> = vec![Box::new(GitLabCloser::new(
            Some(TOKEN.into()),
            Box::new(|_| {}),
        ))];
        let closers = self.closers.as_deref().unwrap_or(&gitlab);
        let deps = CloseDeps {
            worker_id: WORKER,
            api: &api,
            cache: &cache,
            worktrees: &worktrees,
            claude: &claude,
            docker: &docker,
            deploy: &deploy_deps,
            closers,
            cfg: &cfg,
            repos_dir: &repos,
            today: self.today,
        };
        close::process_close(task, &deps)
    }

    fn requests(&self) -> Vec<Recorded> {
        self.server.requests()
    }

    fn labels(&self) -> Vec<String> {
        self.requests().iter().map(label).collect()
    }

    fn gitlab_labels(&self) -> Vec<String> {
        self.requests()
            .iter()
            .filter(|r| r.url.starts_with(PROJECT))
            .map(label)
            .collect()
    }

    fn progress_bodies(&self) -> Vec<Value> {
        self.requests()
            .iter()
            .filter(|r| r.url.ends_with("/close-progress"))
            .map(|r| serde_json::from_str(&r.body).unwrap())
            .collect()
    }

    fn progress_steps(&self) -> Vec<String> {
        self.progress_bodies()
            .iter()
            .map(|b| b["step"].as_str().unwrap().to_string())
            .collect()
    }

    fn docker_calls(&self) -> Vec<Vec<String>> {
        fs::read_to_string(self.file("docker.jsonl"))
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

    fn claude_calls(&self) -> usize {
        fs::read_to_string(self.file("claude-calls.txt"))
            .ok()
            .and_then(|t| t.trim().parse().ok())
            .unwrap_or(0)
    }

    fn claude_record(&self) -> Value {
        serde_json::from_str(&fs::read_to_string(self.file("claude-record.json")).unwrap()).unwrap()
    }

    fn note(&self, relative: &str) -> String {
        fs::read_to_string(self.vault().join(relative)).unwrap()
    }

    fn progress_note(&self) -> String {
        self.note("HamonSoft/netisMaker/netisMaker-진행상황-2026-12-01.md")
    }

    /// Nothing reached GitLab, docker, claude or the progress endpoint.
    fn assert_untouched(&self, what: &str) {
        assert!(self.requests().is_empty(), "{what}: {:?}", self.labels());
        assert!(self.docker_calls().is_empty(), "{what}: docker called");
        assert_eq!(self.claude_calls(), 0, "{what}: claude called");
    }
}

fn rm_task() -> Vec<String> {
    vec!["rm".into(), "-f".into(), format!("netis-task-{TASK}")]
}

fn failed(result: &ResultRequest) -> &str {
    assert_eq!(result.status, "CLOSE_FAILED", "{result:?}");
    result.failure_reason.as_deref().expect("failure reason")
}

fn assert_closed(result: &ResultRequest) {
    assert_eq!(
        result.status, "CLOSED",
        "close failed: {:?}",
        result.failure_reason
    );
    assert!(result.failure_reason.is_none());
}

fn strings(list: &[&str]) -> Vec<String> {
    list.iter().map(|s| s.to_string()).collect()
}

// ---- the whole flow -----------------------------------------------------------------------------

#[test]
fn merge_close_runs_all_steps_in_order() {
    let env = Env::new(Script::default());
    let mut task = env.claim("claim-close.json");
    task.close_artifact = Some(CloseArtifactSpec {
        path: Some(BUNDLE.into()),
    });
    let result = env.run(&task);

    // result: closed, usage = folder pick + note (each call_usage) = the golden
    assert_closed(&result);
    assert_eq!(result.usage, Some(twice(&call_usage())));
    assert_eq!(
        serde_json::to_value(&result).unwrap(),
        golden("result-closed.json")
    );

    // every request, in order
    assert_eq!(
        env.labels(),
        strings(&[
            MR,
            MERGE,
            &progress("MERGED"),
            &progress("UNDEPLOYED"),
            ARTIFACT_GET,
            ARTIFACT_PUT,
            &progress("ARTIFACT_UPLOADED"),
            &progress("NOTE_WRITTEN"),
            DEPENDENTS,
            DELETE,
            &progress("BRANCH_DELETED"),
        ])
    );
    let merge = env
        .requests()
        .into_iter()
        .find(|r| label(r) == MERGE)
        .unwrap();
    assert_eq!(
        serde_json::from_str::<Value>(&merge.body).unwrap(),
        json!({"sha": HEAD_SHA, "should_remove_source_branch": false})
    );
    assert!(
        env.requests()
            .iter()
            .filter(|r| r.url.starts_with(PROJECT))
            .all(|r| r.header("PRIVATE-TOKEN") == Some(TOKEN))
    );

    // progress bodies are the goldens
    let bodies = env.progress_bodies();
    assert_eq!(bodies[0], golden("close-progress-merged.json"));
    assert_eq!(bodies[1], golden("close-progress-step.json"));
    assert_eq!(
        bodies[2],
        json!({"workerId": WORKER, "step": "ARTIFACT_UPLOADED"})
    );
    assert_eq!(bodies[3], golden("close-progress-note.json"));
    assert_eq!(
        bodies[4],
        json!({"workerId": WORKER, "step": "BRANCH_DELETED"})
    );
    assert_eq!(
        golden("close-progress-call.json")["path"],
        json!(format!("/worker/tasks/{TASK}/close-progress"))
    );

    // docker: undeploy, then the artifact copy into the close work folder
    let calls = env.docker_calls();
    assert_eq!(calls[0], rm_task());
    let subs: Vec<&str> = calls.iter().map(|c| c[0].as_str()).collect();
    assert_eq!(subs, ["rm", "image", "rm", "create", "cp", "rm"]);
    let local = env.work_dir().join("artifact").join(ARTIFACT_NAME);
    assert_eq!(calls[4][2], local.to_string_lossy());

    // claude: folder pick, then the note (no tools, the configured model)
    assert_eq!(env.claude_calls(), 2);
    let args = env.claude_record()["args"].clone();
    let args: Vec<&str> = args
        .as_array()
        .unwrap()
        .iter()
        .map(|a| a.as_str().unwrap())
        .collect();
    assert!(
        args.windows(2).any(|w| w == ["--model", "sonnet"]),
        "{args:?}"
    );
    assert!(args.contains(&"--strict-mcp-config"), "{args:?}");

    // the note and its progress line, the work folder is gone
    let note = env.note(NOTE_PATH);
    assert!(note.contains(MERGE_SHA), "{note}");
    assert!(note.contains("위젯 목록에 검색 상자를 붙였다."), "{note}");
    assert!(note.contains(ARTIFACT_NAME), "{note}");
    let line = env.progress_note();
    assert_eq!(
        line.matches("작업9000001-2026-12-01]]").count(),
        1,
        "{line}"
    );
    assert!(!env.work_dir().exists());
}

#[test]
fn keep_branch_close_skips_merge_and_delete() {
    let remote = Remote::new();
    git(&remote.work, &["checkout", "-b", HEAD_BRANCH]);
    git(&remote.work, &["push", "origin", HEAD_BRANCH]);
    let env = Env::new(Script::default());
    let mut task = golden_claim("claim-close-keep-branch.json");
    task.git_url = Some(remote.url());
    let result = env.run(&task);

    assert_closed(&result);
    assert_eq!(result.usage, Some(twice(&call_usage())));
    assert!(env.gitlab_labels().is_empty(), "{:?}", env.labels());
    assert_eq!(
        env.labels(),
        strings(&[&progress("UNDEPLOYED"), &progress("NOTE_WRITTEN")])
    );
    assert_eq!(env.docker_calls(), vec![rm_task()]);
    let note = env.note(NOTE_PATH);
    assert!(
        note.contains(&format!("branch_kept: {HEAD_BRANCH}")),
        "{note}"
    );
    assert!(env.progress_note().contains("(병합 안 함 · 브랜치 유지)"));
}

#[test]
fn keep_branch_missing_remote_fails_before_undeploy() {
    let remote = Remote::new(); // the task branch was never pushed
    let env = Env::new(Script::default());
    let mut task = golden_claim("claim-close-keep-branch.json");
    task.git_url = Some(remote.url());
    let result = env.run(&task);

    assert_eq!(
        failed(&result),
        format!(
            "브랜치 유지: 작업 브랜치 {HEAD_BRANCH}를 원격에서 찾지 못했습니다 — 브랜치가 남아 있는지 확인하세요"
        )
    );
    assert_eq!(result.usage, None);
    env.assert_untouched("missing remote branch");

    // the branch check is skipped once the undeploy is done (Java: only before the undeploy)
    let env = Env::new(Script::default());
    task.close_progress = Some("UNDEPLOYED".into());
    assert_closed(&env.run(&task));
    assert_eq!(env.labels(), strings(&[&progress("NOTE_WRITTEN")]));
}

#[test]
fn missing_vault_fails_before_merge() {
    let mut env = Env::new(Script::default());
    env.vault = None;
    let result = env.run(&env.claim("claim-close.json"));
    assert_eq!(
        failed(&result),
        "노트: CLOSE_OBSIDIAN_VAULT_DIR 미설정 — 워커 public.env에 볼트 경로를 넣고 재시도하세요"
    );
    env.assert_untouched("vault unset");

    let mut env = Env::new(Script::default());
    let missing = env.file("no-such-vault");
    env.vault = Some(missing.clone());
    let result = env.run(&env.claim("claim-close.json"));
    assert_eq!(
        failed(&result),
        format!("노트: 볼트 폴더가 없습니다: {}", missing.display())
    );
    env.assert_untouched("vault missing");
}

#[test]
fn patch_claim_checks_vault_then_patch_before_merge() {
    // the vault check comes first (Java `requireVault`, then `requirePatchReady`)
    let mut env = Env::new(Script::default());
    env.vault = None;
    let result = env.run(&env.claim("claim-close-patch.json"));
    assert_eq!(
        failed(&result),
        "노트: CLOSE_OBSIDIAN_VAULT_DIR 미설정 — 워커 public.env에 볼트 경로를 넣고 재시도하세요"
    );
    assert_eq!(result.usage, None);
    env.assert_untouched("patch claim, vault unset");

    // then the patch readiness, before the merge: the golden order's toolchain is not set up here
    let env = Env::new(Script::default());
    let result = env.run(&env.claim("claim-close-patch.json"));
    assert_eq!(
        failed(&result),
        "부분 패치 빌드 도구가 워커에 설정되지 않았습니다: jdk8-maven"
    );
    assert_eq!(result.usage, None);
    env.assert_untouched("patch claim, toolchain missing");

    // a keep-branch close carrying a patch order ignores it (Java `patchPending = !keep && …`)
    // and ends as the keep-branch close does
    let remote = Remote::new();
    git(&remote.work, &["checkout", "-b", HEAD_BRANCH]);
    git(&remote.work, &["push", "origin", HEAD_BRANCH]);
    let env = Env::new(Script::default());
    let mut task = golden_claim("claim-close-keep-branch.json");
    task.git_url = Some(remote.url());
    task.close_patch = golden_claim("claim-close-patch.json").close_patch;
    assert!(task.close_patch.is_some() && task.close_keep_branch == Some(true));
    let result = env.run(&task);
    assert_closed(&result);
    assert!(env.gitlab_labels().is_empty(), "{:?}", env.labels());
    assert_eq!(
        env.labels(),
        strings(&[&progress("UNDEPLOYED"), &progress("NOTE_WRITTEN")])
    );

    // a patch already built is not in the way
    let env = Env::new(Script::default());
    let mut task = env.claim("claim-close-patch.json");
    task.close_progress = Some("MERGED,PATCH_BUILT".into());
    assert_closed(&env.run(&task));
}

#[test]
fn retry_skips_done_steps() {
    struct Row {
        done: &'static str,
        artifact: bool,
        vault: bool,
        labels: Vec<String>,
        docker: Vec<&'static str>,
        claude: usize,
    }
    let after_merge =
        |rest: &[&str]| -> Vec<String> { rest.iter().map(|s| s.to_string()).collect() };
    let rows = vec![
        Row {
            done: "MERGED,UNDEPLOYED",
            artifact: false,
            vault: true,
            labels: after_merge(&[
                &progress("NOTE_WRITTEN"),
                DEPENDENTS,
                DELETE,
                &progress("BRANCH_DELETED"),
            ]),
            docker: vec![],
            claude: 2,
        },
        Row {
            done: " MERGED , BOGUS ,UNDEPLOYED",
            artifact: false,
            vault: true,
            labels: after_merge(&[
                &progress("NOTE_WRITTEN"),
                DEPENDENTS,
                DELETE,
                &progress("BRANCH_DELETED"),
            ]),
            docker: vec![],
            claude: 2,
        },
        Row {
            done: "MERGED",
            artifact: false,
            vault: true,
            labels: after_merge(&[
                &progress("UNDEPLOYED"),
                &progress("NOTE_WRITTEN"),
                DEPENDENTS,
                DELETE,
                &progress("BRANCH_DELETED"),
            ]),
            docker: vec!["rm"],
            claude: 2,
        },
        Row {
            done: "UNDEPLOYED",
            artifact: false,
            vault: true,
            labels: after_merge(&[
                MR,
                MERGE,
                &progress("MERGED"),
                &progress("NOTE_WRITTEN"),
                DEPENDENTS,
                DELETE,
                &progress("BRANCH_DELETED"),
            ]),
            docker: vec![],
            claude: 2,
        },
        Row {
            done: "MERGED,UNDEPLOYED,NOTE_WRITTEN",
            artifact: false,
            vault: false,
            labels: after_merge(&[DEPENDENTS, DELETE, &progress("BRANCH_DELETED")]),
            docker: vec![],
            claude: 0,
        },
        Row {
            done: "MERGED,UNDEPLOYED,NOTE_WRITTEN,BRANCH_DELETED",
            artifact: true,
            vault: false,
            labels: after_merge(&[ARTIFACT_GET, ARTIFACT_PUT, &progress("ARTIFACT_UPLOADED")]),
            docker: vec!["image", "rm", "create", "cp", "rm"],
            claude: 0,
        },
        Row {
            done: "MERGED,UNDEPLOYED,ARTIFACT_UPLOADED,NOTE_WRITTEN,BRANCH_DELETED",
            artifact: true,
            vault: false,
            labels: vec![],
            docker: vec![],
            claude: 0,
        },
        Row {
            done: "MERGED,UNDEPLOYED,ARTIFACT_UPLOADED",
            artifact: true,
            vault: true,
            labels: after_merge(&[
                &progress("NOTE_WRITTEN"),
                DEPENDENTS,
                DELETE,
                &progress("BRANCH_DELETED"),
            ]),
            docker: vec![],
            claude: 2,
        },
        Row {
            done: "MERGED,UNDEPLOYED",
            artifact: true,
            vault: true,
            labels: after_merge(&[
                ARTIFACT_GET,
                ARTIFACT_PUT,
                &progress("ARTIFACT_UPLOADED"),
                &progress("NOTE_WRITTEN"),
                DEPENDENTS,
                DELETE,
                &progress("BRANCH_DELETED"),
            ]),
            docker: vec!["image", "rm", "create", "cp", "rm"],
            claude: 2,
        },
    ];
    for row in rows {
        let mut env = Env::new(Script::default());
        if !row.vault {
            env.vault = None;
        }
        let mut task = env.claim("claim-close-retry.json");
        task.close_progress = Some(row.done.into());
        if row.artifact {
            task.close_artifact = Some(CloseArtifactSpec {
                path: Some(BUNDLE.into()),
            });
        }
        let result = env.run(&task);
        assert_closed(&result);
        assert_eq!(env.labels(), row.labels, "{}", row.done);
        let subs: Vec<String> = env.docker_calls().iter().map(|c| c[0].clone()).collect();
        assert_eq!(subs, row.docker, "{}", row.done);
        assert_eq!(env.claude_calls(), row.claude, "{}", row.done);
        if row.claude > 0 {
            // the merge commit of the earlier attempt comes from the claim's close context
            assert!(env.note(NOTE_PATH).contains(MERGE_SHA), "{}", row.done);
            assert_eq!(result.usage, Some(twice(&call_usage())), "{}", row.done);
        } else {
            assert_eq!(result.usage, None, "{}", row.done);
        }
    }
}

#[test]
fn never_deployed_records_undeploy_without_docker() {
    let env = Env::new(Script::default());
    let mut task = env.claim("claim-close.json");
    let ctx = task.close_context.as_mut().unwrap();
    ctx.deploy_url = None;
    ctx.deployed_at = None;
    let result = env.run(&task);
    assert_closed(&result);
    assert!(env.docker_calls().is_empty());
    assert_eq!(env.progress_bodies()[1], golden("close-progress-step.json"));

    // no close context at all: unknown, so the container is stopped (Java)
    let env = Env::new(Script::default());
    let mut task = env.claim("claim-close.json");
    task.close_context = None;
    assert_closed(&env.run(&task));
    assert_eq!(env.docker_calls(), vec![rm_task()]);
}

#[test]
fn retarget_failure_keeps_branch() {
    let script = Script {
        dependents: (200, json!([{"iid": 12, "target_branch": HEAD_BRANCH}])),
        retarget: (500, "nope".into()),
        ..Script::default()
    };
    let env = Env::new(script);
    let result = env.run(&env.claim("claim-close.json"));
    assert_eq!(
        failed(&result),
        "브랜치 삭제 전 target 옮기기 실패: MR !12 target 변경 실패(500): nope"
    );
    // claude ran before: its usage goes with the failure
    assert_eq!(result.usage, Some(twice(&call_usage())));
    assert_eq!(
        env.labels(),
        strings(&[
            MR,
            MERGE,
            &progress("MERGED"),
            &progress("UNDEPLOYED"),
            &progress("NOTE_WRITTEN"),
            DEPENDENTS,
            "PUT /merge_requests/12",
        ])
    );

    // nothing to move when the base is blank or is the head branch itself: straight to the delete
    for base in ["", " ", HEAD_BRANCH] {
        let env = Env::new(Script::default());
        let mut task = env.claim("claim-close.json");
        task.github_branch = base.into();
        task.close_progress = Some("MERGED,UNDEPLOYED,NOTE_WRITTEN".into());
        assert_closed(&env.run(&task));
        assert_eq!(
            env.labels(),
            strings(&[DELETE, &progress("BRANCH_DELETED")]),
            "base {base:?}"
        );
    }
}

#[test]
fn merge_refused_reports_reason_verbatim() {
    // conflict: GitLab's refusal text as it is, no step label
    let mut conflicted = opened_mr();
    conflicted["has_conflicts"] = json!(true);
    let env = Env::new(Script {
        mr: (200, conflicted),
        ..Script::default()
    });
    let result = env.run(&env.claim("claim-close.json"));
    assert_eq!(failed(&result), conflict_refused());
    assert_eq!(
        env.labels(),
        strings(&[MR, "GET /repository/branches/main"])
    );
    assert!(env.docker_calls().is_empty());
    assert_eq!(env.claude_calls(), 0);

    // head mismatch
    let mut moved = opened_mr();
    moved["sha"] = json!("fedcba9876543210fedcba9876543210fedcba98");
    let env = Env::new(Script {
        mr: (200, moved),
        ..Script::default()
    });
    let result = env.run(&env.claim("claim-close.json"));
    assert_eq!(
        failed(&result),
        format!(
            "head 불일치: 확인한 커밋 0123456 이후 브랜치가 fedcba9(으)로 바뀌었습니다{}",
            head_mismatch_hint()
        )
    );
    assert_eq!(env.labels(), strings(&[MR]));
}

#[test]
fn merge_preconditions_refused_before_any_request() {
    // blank or missing head sha: refused before the merge is called (Java would send it on
    // and fail the pin; an empty sha must never reach a merge request)
    for head in [Some(""), Some("  "), None] {
        let env = Env::new(Script::default());
        let mut task = env.claim("claim-close.json");
        task.head_sha = head.map(str::to_string);
        let result = env.run(&task);
        assert_eq!(
            failed(&result),
            format!(
                "head 불일치: 확인한 커밋 ? 이후 브랜치가 ?(으)로 바뀌었습니다{}",
                head_mismatch_hint()
            ),
            "{head:?}"
        );
        env.assert_untouched("blank head sha");
    }

    // no PR number
    let env = Env::new(Script::default());
    let mut task = env.claim("claim-close.json");
    task.pr_number = None;
    assert_eq!(failed(&env.run(&task)), "PR 번호가 없어 병합할 수 없습니다");
    env.assert_untouched("no pr number");

    // no closer for the host: Java's text, no step label
    let mut env = Env::new(Script::default());
    env.closers = Some(Vec::new());
    let result = env.run(&env.claim("claim-close.json"));
    assert_eq!(
        failed(&result),
        "이 레포 호스트의 병합을 지원하지 않습니다: gitlab"
    );
    env.assert_untouched("no closer");
}

#[test]
fn note_failure_reports_usage() {
    // a fence-only reply is an empty note; both claude runs (folder pick + note) are billed
    let mut env = Env::new(Script::default());
    env.claude.stdout = envelope("```markdown\n```");
    let result = env.run(&env.claim("claim-close.json"));
    assert_eq!(failed(&result), "노트 생성 실패(exit=0): ```markdown\n```");
    assert_eq!(result.usage, Some(twice(&call_usage())));
    assert_eq!(env.claude_calls(), 2);
    assert_eq!(
        env.labels(),
        strings(&[MR, MERGE, &progress("MERGED"), &progress("UNDEPLOYED")])
    );
    assert!(!env.work_dir().exists());

    // claude exits non-zero; its output is masked BEFORE the 300-unit cut (F6), the catalog
    // folder skips the pick, so only the note run is billed
    let mut env = Env::new(Script::default());
    let output = format!(
        "{} https://oauth2:secretpassword123@gitlab.example.test/a.git and more",
        "x".repeat(280)
    );
    env.claude.stdout = envelope(&output);
    env.claude.exit = 3;
    let mut task = env.claim("claim-close.json");
    task.close_context.as_mut().unwrap().note_folder = Some("HamonSoft/widgets".into());
    let result = env.run(&task);
    let reason = failed(&result);
    assert!(
        reason.starts_with("노트 생성 실패(exit=3): xxx"),
        "{reason}"
    );
    assert!(reason.contains("https://***@gitl"), "{reason}");
    assert!(!reason.contains("oauth2"), "{reason}");
    assert_eq!(
        reason.encode_utf16().count(),
        "노트 생성 실패(exit=3): ".encode_utf16().count() + 300
    );
    assert_eq!(result.usage, Some(call_usage()));
    assert_eq!(env.claude_calls(), 1);
}

#[test]
fn note_generation_failure_carries_the_folder_usage() {
    // the folder pick answers, the note run overruns its time limit (Java step 노트 생성: the
    // folder pick's usage rides on the failure)
    let mut env = Env::new(Script::default());
    env.cfg.note_timeout = Duration::from_secs(1);
    env.claude_extra_env
        .push(("FAKE_CLAUDE_SLEEPS_MS", "[0, 20000]".to_string()));
    let result = env.run(&env.claim("claim-close.json"));
    assert_eq!(failed(&result), "노트 생성 실패: claude timeout after PT1S");
    assert_eq!(result.usage, Some(call_usage()));
    assert_eq!(env.claude_calls(), 2);
    assert_eq!(
        env.labels(),
        strings(&[MR, MERGE, &progress("MERGED"), &progress("UNDEPLOYED")])
    );
    assert!(!env.work_dir().exists());
}

/// A failed NOTE_WRITTEN report stops the close: no retarget, no branch delete, no local
/// cleanup, and the note's usage is reported.
#[test]
fn note_written_report_failure_stops_with_the_usage() {
    let remote = Remote::new();
    let env = Env::new(Script {
        progress_fails_at: Some("NOTE_WRITTEN"),
        ..Script::default()
    });
    let (cache, mine, _) = local_worktrees(&env, &remote);
    let result = env.run(&env.claim("claim-close.json"));
    assert_eq!(
        failed(&result),
        "진행 보고(NOTE_WRITTEN) 실패: HTTP 500 (server error): boom"
    );
    assert_eq!(result.usage, Some(twice(&call_usage())));
    assert_eq!(
        env.labels(),
        strings(&[
            MR,
            MERGE,
            &progress("MERGED"),
            &progress("UNDEPLOYED"),
            &progress("NOTE_WRITTEN"),
        ])
    );
    assert!(mine.iter().all(|d| d.exists()), "local cleanup ran");
    assert!(branches(&cache).contains(&format!("netismaker/task-{TASK}-x")));
}

/// A failed BRANCH_DELETED report stops the close before the local cleanup, with the usage.
#[test]
fn branch_deleted_report_failure_stops_with_the_usage() {
    let remote = Remote::new();
    let env = Env::new(Script {
        progress_fails_at: Some("BRANCH_DELETED"),
        ..Script::default()
    });
    let (cache, mine, _) = local_worktrees(&env, &remote);
    let result = env.run(&env.claim("claim-close.json"));
    assert_eq!(
        failed(&result),
        "진행 보고(BRANCH_DELETED) 실패: HTTP 500 (server error): boom"
    );
    assert_eq!(result.usage, Some(twice(&call_usage())));
    let labels = env.labels();
    assert_eq!(
        labels[labels.len() - 3..],
        strings(&[DEPENDENTS, DELETE, &progress("BRANCH_DELETED")])
    );
    assert!(mine.iter().all(|d| d.exists()), "local cleanup ran");
    assert!(branches(&cache).contains(&format!("netismaker/task-{TASK}-x")));
}

#[test]
fn unexpected_error_reason_format() {
    // a GitLab error during the merge: "<단계> 실패: <원인>"
    let env = Env::new(Script {
        mr: (500, json!("boom")),
        ..Script::default()
    });
    let result = env.run(&env.claim("claim-close.json"));
    assert_eq!(
        failed(&result),
        "병합 실패: GitLab MR 조회 실패(500): \"boom\""
    );

    // a progress report that fails stops the close
    let env = Env::new(Script {
        progress_fails_at: Some("MERGED"),
        ..Script::default()
    });
    let result = env.run(&env.claim("claim-close.json"));
    assert_eq!(
        failed(&result),
        "진행 보고(MERGED) 실패: HTTP 500 (server error): boom"
    );
    assert!(env.docker_calls().is_empty());

    // docker cannot run at all
    let mut env = Env::new(Script::default());
    env.docker_bin = Some(env.file("no-such-docker.exe"));
    let result = env.run(&env.claim("claim-close.json"));
    assert!(
        failed(&result).starts_with("배포 중지 실패: 컨테이너 중지 실패: "),
        "{result:?}"
    );
    assert_eq!(env.progress_steps(), ["MERGED"]);

    // the branch delete
    let env = Env::new(Script {
        delete: (500, "gone wrong".into()),
        ..Script::default()
    });
    let result = env.run(&env.claim("claim-close.json"));
    assert_eq!(
        failed(&result),
        "브랜치 삭제 실패: 브랜치 삭제 실패(500): gone wrong"
    );
    assert_eq!(result.usage, Some(twice(&call_usage())));

    // the note cannot be saved (a file where the note folder should be)
    let env = Env::new(Script::default());
    fs::write(env.vault().join("HamonSoft").join("widgets"), "a file").unwrap();
    let result = env.run(&env.claim("claim-close.json"));
    assert!(
        failed(&result).starts_with("노트 저장 실패: "),
        "{result:?}"
    );
    assert_eq!(result.usage, Some(twice(&call_usage())));
    assert_eq!(env.progress_steps(), ["MERGED", "UNDEPLOYED"]);
}

/// Where [`StubCloser`] panics.
#[derive(Clone, Copy, PartialEq)]
enum PanicIn {
    Nowhere,
    Merge,
    DeleteBranch,
}

/// A closer that panics (with a token in the message) in one call, or merges without a commit.
struct StubCloser {
    panic: PanicIn,
    merges: Rc<RefCell<usize>>,
}

impl Closer for StubCloser {
    fn supports(&self, _r: &RepoRef) -> bool {
        true
    }

    fn merge(
        &self,
        _r: &RepoRef,
        _pr: i32,
        _head_sha: &str,
        _method: &str,
    ) -> Result<Option<String>, CloseError> {
        *self.merges.borrow_mut() += 1;
        if self.panic == PanicIn::Merge {
            panic!("closer exploded near {BARE_TOKEN}");
        }
        Ok(None)
    }

    fn delete_branch(&self, _r: &RepoRef, _branch: &str) -> Result<(), CloseError> {
        if self.panic == PanicIn::DeleteBranch {
            panic!("closer exploded near {BARE_TOKEN}");
        }
        Ok(())
    }

    fn retarget_dependents(
        &self,
        _r: &RepoRef,
        _branch: &str,
        _new_target: &str,
    ) -> Result<Vec<String>, CloseError> {
        Ok(Vec::new())
    }
}

#[test]
fn panic_becomes_masked_close_failure() {
    let mut env = Env::new(Script::default());
    let merges = Rc::new(RefCell::new(0));
    env.closers = Some(vec![Box::new(StubCloser {
        panic: PanicIn::Merge,
        merges: merges.clone(),
    })]);
    let result = env.run(&env.claim("claim-close.json"));
    assert_eq!(
        failed(&result),
        "처리 중 예외: panic: closer exploded near ***"
    );
    assert_eq!(result.usage, None, "claude has not run yet");
    assert_eq!(*merges.borrow(), 1);
    assert!(env.requests().is_empty());
}

fn exploding_clock() -> time::Date {
    panic!("clock exploded")
}

/// Java turns an unexpected exception inside a step into the step's failure with the usage
/// known by then: a panic keeps the claude runs' usage once they have run.
#[test]
fn panic_after_the_claude_runs_reports_their_usage() {
    // after the note: the branch delete panics
    let mut env = Env::new(Script::default());
    env.closers = Some(vec![Box::new(StubCloser {
        panic: PanicIn::DeleteBranch,
        merges: Rc::new(RefCell::new(0)),
    })]);
    let result = env.run(&env.claim("claim-close.json"));
    assert_eq!(
        failed(&result),
        "처리 중 예외: panic: closer exploded near ***"
    );
    assert_eq!(result.usage, Some(twice(&call_usage())));
    assert_eq!(
        env.progress_steps(),
        ["MERGED", "UNDEPLOYED", "NOTE_WRITTEN"]
    );

    // while the note is saved (Java step 노트 저장): both claude runs are already billed
    let mut env = Env::new(Script::default());
    env.today = exploding_clock;
    let result = env.run(&env.claim("claim-close.json"));
    assert_eq!(failed(&result), "처리 중 예외: panic: clock exploded");
    assert_eq!(result.usage, Some(twice(&call_usage())));
    assert_eq!(env.claude_calls(), 2);
    assert_eq!(env.progress_steps(), ["MERGED", "UNDEPLOYED"]);
    assert!(!env.work_dir().exists());
}

#[test]
fn merge_without_commit_keeps_the_context_commit() {
    for (context_sha, want) in [
        (
            Some(MERGE_SHA),
            json!({"workerId": WORKER, "step": "MERGED", "mergeCommitSha": MERGE_SHA}),
        ),
        (None, json!({"workerId": WORKER, "step": "MERGED"})),
    ] {
        let mut env = Env::new(Script::default());
        env.closers = Some(vec![Box::new(StubCloser {
            panic: PanicIn::Nowhere,
            merges: Rc::new(RefCell::new(0)),
        })]);
        let mut task = env.claim("claim-close.json");
        task.close_context.as_mut().unwrap().merge_commit_sha = context_sha.map(str::to_string);
        assert_closed(&env.run(&task));
        assert_eq!(env.progress_bodies()[0], want);
    }
}

#[test]
fn test_only_project_refuses_other_repo() {
    let mut env = Env::new(Script::default());
    env.vault = None; // refused before the vault check too
    env.cfg.test_only_project = Some("acme/other".into());
    let result = env.run(&env.claim("claim-close.json"));
    let reason = failed(&result);
    assert!(reason.contains("CLOSE_TEST_ONLY_PROJECT"), "{reason}");
    assert!(
        reason.contains("acme/other") && reason.contains("acme/widgets"),
        "{reason}"
    );
    env.assert_untouched("other project");

    let mut env = Env::new(Script::default());
    env.cfg.test_only_project = Some("acme/widgets".into());
    assert_closed(&env.run(&env.claim("claim-close.json")));
    assert_eq!(env.progress_steps().len(), 4);
}

/// Makes the shared cache of acme/widgets (GitLab key) with the task's worktrees of every kind,
/// a local task branch, and a look-alike of another task that must survive.
fn local_worktrees(env: &Env, remote: &Remote) -> (PathBuf, Vec<PathBuf>, PathBuf) {
    let key = Path::new("_gitlab").join("acme+widgets");
    let cache = env.repos_dir().join(&key);
    fs::create_dir_all(cache.parent().unwrap()).unwrap();
    git(
        env.root.path(),
        &["clone", "-q", &remote.url(), cache.to_str().unwrap()],
    );
    let wt_dir = env.worktree_root().join(&key);
    let mine: Vec<PathBuf> = ["task-", "deploy-", "design-"]
        .iter()
        .map(|p| wt_dir.join(format!("{p}{TASK}")))
        .collect();
    let other = wt_dir.join(format!("task-{TASK}1"));
    for dir in mine.iter().chain([&other]) {
        git(
            &cache,
            &["worktree", "add", "-q", "--detach", dir.to_str().unwrap()],
        );
    }
    for branch in [
        format!("netismaker/task-{TASK}"),
        format!("netismaker/task-{TASK}-x"),
        format!("netismaker/task-{TASK}1"),
    ] {
        git(&cache, &["branch", &branch]);
    }
    (cache, mine, other)
}

fn branches(cache: &Path) -> String {
    git(cache, &["branch", "--format=%(refname:short)"])
}

#[test]
fn local_worktrees_discarded_after_success() {
    let remote = Remote::new();

    // a failed close keeps them (Java cleans up only after the last step)
    let env = Env::new(Script {
        delete: (500, "no".into()),
        ..Script::default()
    });
    let (cache, mine, other) = local_worktrees(&env, &remote);
    failed(&env.run(&env.claim("claim-close.json")));
    assert!(mine.iter().all(|d| d.exists()));
    assert!(branches(&cache).contains(&format!("netismaker/task-{TASK}-x")));

    let env = Env::new(Script::default());
    let (cache, mine, other_ok) = local_worktrees(&env, &remote);
    assert_closed(&env.run(&env.claim("claim-close.json")));
    for dir in &mine {
        assert!(!dir.exists(), "{dir:?} still there");
    }
    assert!(other_ok.exists(), "another task's worktree was removed");
    let left = branches(&cache);
    assert!(
        !left.contains(&format!("netismaker/task-{TASK}\n")),
        "{left}"
    );
    assert!(
        !left.contains(&format!("netismaker/task-{TASK}-x")),
        "{left}"
    );
    assert!(left.contains(&format!("netismaker/task-{TASK}1")), "{left}");
    assert!(other.exists());
}

// ---- secrets -------------------------------------------------------------------------------------

const CHILD: &str = "NETIS_CLOSE_TEST_CHILD";
const SECRETS: [&str; 4] = [TOKEN, BARE_TOKEN, "secretpassword123", "oauth2:"];

/// The scenario of [`no_token_anywhere`], run in a child process whose stdout (the worker log)
/// the parent reads. A GitLab that echoes the token in its error bodies, a claude that writes it
/// into the note.
fn no_token_scenario() {
    let echo = format!(
        "{{\"message\":\"denied for {TOKEN} {BARE_TOKEN} https://oauth2:secretpassword123@gitlab.example.test/x.git\"}}"
    );
    let mut env = Env::new(Script {
        delete: (500, echo.clone()),
        echo,
        ..Script::default()
    });
    env.claude.stdout = envelope(&format!(
        "{NOTE_BODY}토큰 {TOKEN} 맨 토큰 {BARE_TOKEN} 주소 https://oauth2:secretpassword123@gitlab.example.test/x.git\n"
    ));
    let result = env.run(&env.claim("claim-close.json"));
    let reason = failed(&result).to_string();
    assert!(reason.starts_with("브랜치 삭제 실패: "), "{reason}");
    let mut seen = vec![
        ("result", serde_json::to_string(&result).unwrap()),
        ("progress", format!("{:?}", env.progress_bodies())),
        ("note", env.note(NOTE_PATH)),
        ("progress note", env.progress_note()),
    ];
    seen.push(("requests", {
        // the token is only ever a request header
        let reqs = env.requests();
        assert!(
            reqs.iter()
                .any(|r| r.header("PRIVATE-TOKEN") == Some(TOKEN))
        );
        reqs.iter()
            .map(|r| format!("{} {} {}", r.method, r.url, r.body))
            .collect::<Vec<_>>()
            .join("\n")
    }));
    for (what, text) in &seen {
        for secret in SECRETS {
            assert!(!text.contains(secret), "{what} shows a secret");
        }
    }
    // the close failure is logged (the parent looks for this line)
    println!("child scenario done");
}

#[test]
fn no_token_anywhere() {
    if std::env::var_os(CHILD).is_some() {
        no_token_scenario();
        return;
    }
    let out = Command::new(std::env::current_exe().unwrap())
        .args([
            "no_token_anywhere",
            "--exact",
            "--nocapture",
            "--test-threads=1",
        ])
        .env(CHILD, "1")
        .output()
        .unwrap();
    let mut log = String::from_utf8_lossy(&out.stdout).into_owned();
    log.push_str(&String::from_utf8_lossy(&out.stderr));
    let shown = SECRETS
        .iter()
        .fold(log.clone(), |t, s| t.replace(s, "<SECRET>"));
    assert!(out.status.success(), "child failed:\n{shown}");
    assert!(log.contains("child scenario done"), "{shown}");
    assert!(
        log.contains(&format!("작업 종료 실패: task={TASK} 브랜치 삭제 실패: ")),
        "the close failure was not logged:\n{shown}"
    );
    for secret in SECRETS {
        assert!(!log.contains(secret), "the log shows a secret:\n{shown}");
    }
}

// ---- Java cases ---------------------------------------------------------------------------------

fn cases(file: &str) -> Vec<Value> {
    let raw = contract_text(&format!("cases/{file}"));
    let cases: Vec<Value> = serde_json::from_str(&raw).unwrap();
    assert!(!cases.is_empty());
    cases
}

/// Java's usage report in Rust terms: `dto::Usage` has no null field (the claude envelope parser
/// writes 0 for a missing one), so a null reads as 0 on both sides of a case, and the cost is
/// compared as a number (a `f64` keeps no decimal scale).
fn usage_of(v: &Value) -> Option<Usage> {
    if v.is_null() {
        return None;
    }
    let cost = match &v["costUsd"] {
        Value::Null => 0.0,
        c => c.as_str().expect("cost text").parse::<f64>().unwrap(),
    };
    let long = |k: &str| v[k].as_i64().unwrap_or(0);
    Some(Usage {
        cost_usd: cost,
        input_tokens: long("inputTokens"),
        output_tokens: long("outputTokens"),
        cache_creation_tokens: long("cacheCreationTokens"),
        cache_read_tokens: long("cacheReadTokens"),
    })
}

#[test]
fn usage_sum_cases() {
    let mut replayed = 0;
    for case in cases("close-usage-sum.json") {
        let name = case["name"].as_str().unwrap();
        let input = &case["input"];
        let expected = usage_of(&case["expected"]);
        match input["fn"].as_str().unwrap() {
            "sum" => {
                let got = close::sum_usage(usage_of(&input["a"]), usage_of(&input["b"]));
                assert_eq!(got, expected, "{name}");
            }
            // the claude result already carries the report type: usageOf is the identity
            "usageOf" => assert_eq!(usage_of(&input["usage"]), expected, "{name}"),
            other => panic!("{name}: unknown fn {other}"),
        }
        replayed += 1;
    }
    assert_eq!(replayed, 15);
    // the exact decimal sum (BigDecimal), not the float one
    let tenth = |c: f64| Usage {
        cost_usd: c,
        input_tokens: 0,
        output_tokens: 0,
        cache_creation_tokens: 0,
        cache_read_tokens: 0,
    };
    assert_eq!(
        close::sum_usage(Some(tenth(0.1)), Some(tenth(0.2)))
            .unwrap()
            .cost_usd,
        0.3
    );
    // Java adds longs with wrap-around; so does Rust (no overflow panic)
    let max = Usage {
        input_tokens: i64::MAX,
        ..tenth(0.0)
    };
    let one = Usage {
        input_tokens: 1,
        ..tenth(0.0)
    };
    assert_eq!(
        close::sum_usage(Some(max), Some(one)).unwrap().input_tokens,
        i64::MIN
    );
}

#[test]
fn never_deployed_cases() {
    let raw = contract_text("cases/close-never-deployed.json");
    // parsed from the text: the usage costs of the context keep their number text
    let typed: Vec<NeverDeployedCase> = serde_json::from_str(&raw).unwrap();
    assert_eq!(typed.len(), 6);
    for case in typed {
        assert_eq!(
            close::never_deployed(case.input.close_context.as_ref()),
            case.expected,
            "{}",
            case.name
        );
    }
}

#[derive(serde::Deserialize)]
struct NeverDeployedCase {
    name: String,
    input: NeverDeployedInput,
    expected: bool,
}

#[derive(serde::Deserialize)]
#[serde(rename_all = "camelCase")]
struct NeverDeployedInput {
    close_context: Option<CloseContext>,
}

// ---- carry rule ----------------------------------------------------------------------------------

/// Every fixed literal of `src/close.rs` that goes through `close_text(...)` is a contract text.
/// Korean literals outside it are only the Rust-only texts (the test-only refusal, the panic
/// prefix, the missing-head cause) and log lines.
#[test]
fn every_fixed_literal_is_a_contract_text() {
    let path = Path::new(env!("CARGO_MANIFEST_DIR")).join("src/close.rs");
    let src = fs::read_to_string(path).unwrap();
    let call = Regex::new(r#"close_text\(\s*"((?:[^"\\]|\\.)*)"\s*,?\s*\)"#).unwrap();
    let wrapped: Vec<String> = call.captures_iter(&src).map(|c| c[1].to_string()).collect();
    assert!(
        wrapped.len() >= 10,
        "only {} close_text literals",
        wrapped.len()
    );
    let missing: Vec<&String> = wrapped.iter().filter(|t| !has_close_text(t)).collect();
    assert!(missing.is_empty(), "not in close-texts.json: {missing:?}");

    let korean = Regex::new(r#""[^"\n]*[\u{AC00}-\u{D7A3}][^"\n]*""#).unwrap();
    // exact literals, so a new fixed text cannot slip past close_text by resembling one of these
    let rust_only = [
        "시험 전용 설정 CLOSE_TEST_ONLY_PROJECT={allowed}: 다른 레포({}) 종료는 하지 않습니다",
        "head 브랜치 정보 없음",
        "처리 중 예외: panic: {message}",
    ];
    let log_lines = [
        "작업 종료 실패: task={} {reason}",
        "작업 처리 중 예외 task={}: {message}",
        "배포 중지: 띄운 컨테이너 없음 — 건너뜀 task={}",
        "산출물 {}: task={} {} {}B",
        "이미 보관됨",
        "보관",
        "작업 종료 완료: task={} merge={}",
        "없음(브랜치 유지)",
        "작업 종료: task={} {branch}를 target으로 쓰던 [{}]의 target을 {base}로 옮김",
        "노트 작업 폴더 정리 실패: {} ({e})",
    ];
    for m in korean.find_iter(&src) {
        let lit = m.as_str().trim_matches('"');
        if wrapped.iter().any(|w| w == lit) || rust_only.contains(&lit) || log_lines.contains(&lit)
        {
            continue;
        }
        panic!("Korean literal outside close_text: {lit}");
    }
}
