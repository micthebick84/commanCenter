//! The partial patch inside the close (`close::process_close`, Java `TaskCloser.process` with `patchPending`): the
//! readiness check before the merge, the base branch tip read before the merge and sent with MERGED, the patch step
//! (`patch::build::build`) between MERGED and UNDEPLOYED and its PATCH_BUILT report, the retry after MERGED, the
//! keep-branch close that ignores the order, and a close without `closePatch` that is byte for byte what it was.
//!
//! Against an in-process fake API (tiny_http on 127.0.0.1, OS-assigned port), a local bare remote whose merge commit a
//! stub closer makes, `fake-docker`, `fake-claude`, a temporary vault and a tiny build command that copies the
//! committed `app.zip` to `target/app.war`. Never the real API, a real host, docker, claude or build. The fake
//! environment is copied from `tests/close.rs` (its helpers stay where they are).
#![cfg(feature = "test-bins")]

mod common;

use common::TempDir;
use common::deploy::fake_deploy_config;
use common::git::{Remote, git};
use common::http::{FakeServer, Recorded};
use netis_worker_rs::api::ApiClient;
use netis_worker_rs::claude::ClaudeExec;
use netis_worker_rs::close::{self, CloseDeps};
use netis_worker_rs::closer::{CloseError, Closer};
use netis_worker_rs::config::{CloseConfig, ClosePatchConfig, Toolchain};
use netis_worker_rs::deploy::{self, DeployDeps};
use netis_worker_rs::docker::Docker;
use netis_worker_rs::dto::{ClosePatchSpec, ResultRequest, TaskClaim, Usage};
use netis_worker_rs::mcp::McpSupport;
use netis_worker_rs::repo::{GitCache, RepoRef};
use netis_worker_rs::worktree::{PatchKind, Worktrees};
use serde_json::{Value, json};
use std::cell::RefCell;
use std::collections::BTreeMap;
use std::ffi::OsString;
use std::fs;
use std::io::{Cursor, Write};
use std::path::{Path, PathBuf};
use std::rc::Rc;
use std::time::Duration;

const TASK: i64 = 9000001;
const WORKER: &str = "w-1";
/// The merge commit of the goldens (`close-progress-merged.json`).
const MERGE_SHA: &str = "89abcdef0123456789abcdef0123456789abcdef";
const HEAD_BRANCH: &str = "netismaker/task-9000001-x";
const NOTE_BODY: &str = "## 작업 요약\n위젯 목록에 검색 상자를 붙였다.\n";
const ARTIFACT: &str = "target/app.war";
/// A configured token with no recognisable shape (only the literal replacement hides it), at least 8 UTF-16 units.
const SECRET: &str = "FAKE-config-token-4711";
/// The part of [`SECRET`] the 1500-unit tail of a failed build keeps when nothing hid the token before the cut.
const SECRET_PIECE: &str = "token-4711";

const RULE_REBASE: &str = "부분 패치는 rebase 병합을 지원하지 않습니다";
const RULE_COMMAND: &str = "부분 패치 빌드 명령이 비어 있습니다";
const RULE_TOOLCHAIN: &str = "부분 패치 빌드 도구가 워커에 설정되지 않았습니다: ";

fn today() -> time::Date {
    time::macros::date!(2026 - 12 - 01)
}

fn call_usage() -> Usage {
    Usage {
        cost_usd: 0.06,
        input_tokens: 50,
        output_tokens: 25,
        cache_creation_tokens: 10,
        cache_read_tokens: 5,
    }
}

/// Folder pick + note: two fake claude calls.
fn twice() -> Usage {
    let u = call_usage();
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

fn golden_claim(name: &str) -> TaskClaim {
    serde_json::from_str(&contract_text(name)).unwrap()
}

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

// ---- fake API ----------------------------------------------------------------------------------

/// Progress reports and the patch upload succeed; the patch lookup says "nothing stored"; anything else (a git
/// call aimed at the server, say) is a 404 that the request list shows.
fn answer(r: &Recorded) -> (u16, String) {
    let url = r.url.as_str();
    if url == format!("/worker/tasks/{TASK}/close-progress") {
        return (200, "{}".into());
    }
    if url == format!("/worker/tasks/{TASK}/patch") && r.method == "GET" {
        return (404, String::new());
    }
    if url.starts_with(&format!("/worker/tasks/{TASK}/patch?")) && r.method == "PUT" {
        return (200, "{}".into());
    }
    (404, "unexpected request".into())
}

fn label(r: &Recorded) -> String {
    let url = r.url.as_str();
    if url.ends_with("/close-progress") {
        let v: Value = serde_json::from_str(&r.body).unwrap();
        return format!("progress {}", v["step"].as_str().unwrap());
    }
    if url.starts_with(&format!("/worker/tasks/{TASK}/patch")) {
        return format!("{} patch", r.method);
    }
    format!("{} {url}", r.method)
}

fn progress(step: &str) -> String {
    format!("progress {step}")
}

fn strings(list: &[&str]) -> Vec<String> {
    list.iter().map(|s| s.to_string()).collect()
}

// ---- the remote and the closer -----------------------------------------------------------------

fn zip_bytes(entries: &[(&str, &str)]) -> Vec<u8> {
    let mut buf = Cursor::new(Vec::new());
    {
        let mut zip = zip::ZipWriter::new(&mut buf);
        let options = zip::write::SimpleFileOptions::default()
            .compression_method(zip::CompressionMethod::Stored);
        for (name, text) in entries {
            zip.start_file(*name, options).expect("start entry");
            zip.write_all(text.as_bytes()).expect("write entry");
        }
        zip.finish().expect("finish zip");
    }
    buf.into_inner()
}

fn file_url(path: &Path) -> String {
    let p = path.to_string_lossy().replace('\\', "/");
    if p.starts_with('/') {
        format!("file://{p}")
    } else {
        format!("file:///{p}")
    }
}

/// Commits `app.zip` (what the build copies) and a note on the current branch.
fn commit_app(w: &Path, entries: &[(&str, &str)], msg: &str) {
    fs::write(w.join("app.zip"), zip_bytes(entries)).unwrap();
    fs::write(w.join("note.txt"), msg).unwrap();
    git(w, &["add", "-A"]);
    git(w, &["commit", "-m", msg]);
}

const BASE: &[(&str, &str)] = &[("a.txt", "1"), ("b.txt", "2"), ("d.txt", "4")];
/// Against [`BASE`]: `b.txt` changed, `c.txt` added, `d.txt` deleted — two files in the patch.
const FEATURE: &[(&str, &str)] = &[("a.txt", "1"), ("b.txt", "22"), ("c.txt", "3")];

/// A remote whose `main` carries [`BASE`] and whose local `feature` branch (not merged yet) carries `feature`.
struct Repo {
    remote: Remote,
    /// The `main` tip before the merge.
    before: String,
}

impl Repo {
    fn new(feature: &[(&str, &str)]) -> Repo {
        let remote = Remote::new();
        let w = &remote.work;
        commit_app(w, BASE, "base");
        git(w, &["push", "origin", "main"]);
        let before = git(w, &["rev-parse", "HEAD"]);
        git(w, &["checkout", "-b", "feature"]);
        commit_app(w, feature, "feature change");
        git(w, &["checkout", "main"]);
        Repo { remote, before }
    }

    fn url(&self) -> String {
        file_url(&self.remote.bare)
    }

    fn local_key(&self) -> String {
        RepoRef::from_snapshot("acme/widgets", Some(&self.url())).local_key()
    }
}

/// Merges `feature` into `main` with a merge commit and pushes it; the merge commit.
fn merge_feature(work: &Path) -> String {
    git(
        work,
        &["merge", "--no-ff", "-m", "merge feature", "feature"],
    );
    git(work, &["push", "origin", "main"]);
    git(work, &["rev-parse", "HEAD"])
}

/// What the stub closer's merge does.
enum MergeBy {
    /// Merges the feature branch of this working copy now (the base tip read before is the pre-merge tip).
    Git(PathBuf),
    /// Already merged (a retry cut off before MERGED was reported): answers this commit, touches nothing.
    Already(String),
}

/// A closer for the local remote: records every call; the merge is [`MergeBy`].
struct StubCloser {
    merge: MergeBy,
    calls: Rc<RefCell<Vec<String>>>,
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
        method: &str,
    ) -> Result<Option<String>, CloseError> {
        self.calls.borrow_mut().push(format!("merge {method}"));
        match &self.merge {
            MergeBy::Git(work) => Ok(Some(merge_feature(work))),
            MergeBy::Already(sha) => Ok(Some(sha.clone())),
        }
    }

    fn delete_branch(&self, _r: &RepoRef, branch: &str) -> Result<(), CloseError> {
        self.calls.borrow_mut().push(format!("delete {branch}"));
        Ok(())
    }

    fn retarget_dependents(
        &self,
        _r: &RepoRef,
        branch: &str,
        new_target: &str,
    ) -> Result<Vec<String>, CloseError> {
        self.calls
            .borrow_mut()
            .push(format!("retarget {branch} -> {new_target}"));
        Ok(Vec::new())
    }
}

// ---- environment -------------------------------------------------------------------------------

struct Env {
    root: TempDir,
    server: FakeServer,
    cfg: CloseConfig,
    /// The repository cache's tokens (the close settings' are in `cfg`).
    cache_gitlab_token: Option<String>,
    cache_github_pat: Option<String>,
    /// The pre-build toolchains of the deploy settings.
    toolchains: BTreeMap<String, Toolchain>,
    calls: Rc<RefCell<Vec<String>>>,
}

impl Env {
    fn new() -> Env {
        let root = TempDir::new("close-patch");
        let vault = root.path().join("vault");
        // one candidate folder: the folder pick runs and picks none of them (alias folder HamonSoft/widgets)
        fs::create_dir_all(vault.join("HamonSoft").join("other")).unwrap();
        Env {
            cfg: CloseConfig {
                vault_dir: Some(vault),
                note_folder: "HamonSoft/netisMaker".into(),
                merge_method: "merge".into(),
                note_model: "sonnet".into(),
                note_timeout: Duration::from_secs(60),
                artifact_search_dirs: vec!["/usr/local/tomcat/webapps".into(), "/app".into()],
                artifact_copy_timeout: Duration::from_secs(60),
                artifact_upload_timeout: Duration::from_secs(60),
                gitlab_token: None,
                github_pat: None,
                test_only_project: None,
                branch_prefix: "netismaker/".into(),
                patch: ClosePatchConfig::default(),
            },
            server: FakeServer::start(answer),
            root,
            cache_gitlab_token: None,
            cache_github_pat: None,
            toolchains: BTreeMap::new(),
            calls: Rc::new(RefCell::new(Vec::new())),
        }
    }

    fn file(&self, name: &str) -> PathBuf {
        self.root.path().join(name)
    }

    fn builds_log(&self) -> PathBuf {
        self.file("builds.txt")
    }

    /// Copies `app.zip` to `target/app.war` and appends the commit it built to the builds log.
    fn build_command(&self) -> String {
        let log = self.builds_log();
        let log = log.display();
        if cfg!(windows) {
            format!(
                "mkdir target && copy /y app.zip target\\app.war >nul && git rev-parse HEAD>>\"{log}\""
            )
        } else {
            format!("mkdir -p target && cp app.zip target/app.war && git rev-parse HEAD >> '{log}'")
        }
    }

    /// The commits built so far, in order.
    fn builds(&self) -> Vec<String> {
        fs::read_to_string(self.builds_log())
            .unwrap_or_default()
            .lines()
            .map(|l| l.trim().to_string())
            .filter(|l| !l.is_empty())
            .collect()
    }

    fn worktree_root(&self) -> PathBuf {
        fake_deploy_config(self.root.path()).worktree_root
    }

    /// The parent environment of the claude children and of the build command: this process's environment plus
    /// the fake claude's answer.
    fn parent_env(&self) -> Vec<(OsString, OsString)> {
        let out = self.file("claude-stdout.bin");
        fs::write(&out, envelope(NOTE_BODY)).unwrap();
        let mut env: Vec<(OsString, OsString)> = std::env::vars_os()
            .filter(|(k, _)| !k.to_string_lossy().starts_with("FAKE_"))
            .collect();
        for (k, v) in [
            ("FAKE_CLAUDE_STDOUT_FILE", out),
            ("FAKE_CLAUDE_CALLS", self.file("claude-calls.txt")),
            ("FAKE_CLAUDE_RECORD", self.file("claude-record.json")),
        ] {
            env.push((k.into(), v.into_os_string()));
        }
        env.push(("FAKE_CLAUDE_EXIT".into(), "0".into()));
        env
    }

    fn run(&self, task: &TaskClaim, merge: MergeBy) -> ResultRequest {
        let repos = self.root.path().join("repos");
        let cache = GitCache {
            repos_dir: repos.clone(),
            github_pat: self.cache_github_pat.clone(),
            gitlab_token: self.cache_gitlab_token.clone(),
            lock_wait: Duration::from_secs(20),
            lock_poll: Duration::from_millis(20),
            git_timeout: Duration::from_secs(60),
        };
        let mut deploy_cfg = fake_deploy_config(self.root.path());
        deploy_cfg.toolchains = self.toolchains.clone();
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
            ("FAKE_DOCKER_SCRIPT".into(), "{}".into()),
            (
                "FAKE_DOCKER_RECORD".into(),
                self.file("docker.jsonl").to_string_lossy().into_owned(),
            ),
        ]);
        let parent = self.parent_env();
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
        let closers: Vec<Box<dyn Closer>> = vec![Box::new(StubCloser {
            merge,
            calls: self.calls.clone(),
        })];
        let deps = CloseDeps {
            worker_id: WORKER,
            api: &api,
            cache: &cache,
            worktrees: &worktrees,
            claude: &claude,
            docker: &docker,
            deploy: &deploy_deps,
            closers: &closers,
            cfg: &self.cfg,
            repos_dir: &repos,
            today,
        };
        close::process_close(task, &deps)
    }

    fn requests(&self) -> Vec<Recorded> {
        self.server.requests()
    }

    fn labels(&self) -> Vec<String> {
        self.requests().iter().map(label).collect()
    }

    /// The close-progress bodies exactly as sent.
    fn raw_progress(&self) -> Vec<String> {
        self.requests()
            .iter()
            .filter(|r| r.url.ends_with("/close-progress"))
            .map(|r| r.body.clone())
            .collect()
    }

    fn progress_steps(&self) -> Vec<String> {
        self.raw_progress()
            .iter()
            .map(|b| {
                serde_json::from_str::<Value>(b).unwrap()["step"]
                    .as_str()
                    .unwrap()
                    .to_string()
            })
            .collect()
    }

    fn closer_calls(&self) -> Vec<String> {
        self.calls.borrow().clone()
    }

    fn docker_calls(&self) -> usize {
        fs::read_to_string(self.file("docker.jsonl"))
            .unwrap_or_default()
            .lines()
            .count()
    }

    fn claude_calls(&self) -> usize {
        fs::read_to_string(self.file("claude-calls.txt"))
            .ok()
            .and_then(|t| t.trim().parse().ok())
            .unwrap_or(0)
    }

    /// Nothing reached the API, the closer, docker or claude.
    fn assert_untouched(&self, what: &str) {
        assert!(self.requests().is_empty(), "{what}: {:?}", self.labels());
        assert!(
            self.closer_calls().is_empty(),
            "{what}: {:?}",
            self.closer_calls()
        );
        assert_eq!(self.docker_calls(), 0, "{what}: docker called");
        assert_eq!(self.claude_calls(), 0, "{what}: claude called");
    }

    /// Both patch worktrees and the patch work folder are gone.
    fn assert_patch_cleaned(&self, repo: &Repo) {
        let wt = Worktrees {
            root: self.worktree_root(),
        };
        for kind in [PatchKind::Before, PatchKind::After] {
            let dir = wt.patch_dir(&repo.local_key(), kind, TASK);
            assert!(!dir.exists(), "patch worktree left: {dir:?}");
        }
        let work = self
            .root
            .path()
            .join("close")
            .join(format!("task-{TASK}"))
            .join("patch");
        assert!(!work.exists(), "patch work folder left");
    }
}

fn spec(command: Option<&str>, toolchain: Option<&str>, base_sha: Option<&str>) -> ClosePatchSpec {
    ClosePatchSpec {
        command: command.map(str::to_string),
        toolchain: toolchain.map(str::to_string),
        artifact: Some(ARTIFACT.into()),
        base_sha: base_sha.map(str::to_string),
    }
}

/// The golden patch claim aimed at `git_url` (`None` = no `gitUrl`, a GitHub repository) with `patch`.
fn patch_claim(git_url: Option<String>, patch: ClosePatchSpec) -> TaskClaim {
    let mut t = golden_claim("claim-close-patch.json");
    t.git_url = git_url;
    t.close_patch = Some(patch);
    t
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

/// A close-progress body exactly as the client sends it (the HTTP client pretty-prints with two spaces), keys in the
/// order given.
fn body(fields: &[(&str, Value)]) -> String {
    let lines: Vec<String> = fields
        .iter()
        .map(|(k, v)| format!("  \"{k}\": {v}"))
        .collect();
    format!("{{\n{}\n}}", lines.join(",\n"))
}

fn merged_body(merge: &str, base: Option<&str>) -> String {
    let mut fields = vec![
        ("workerId", json!(WORKER)),
        ("step", json!("MERGED")),
        ("mergeCommitSha", json!(merge)),
    ];
    if let Some(b) = base {
        fields.push(("baseSha", json!(b)));
    }
    body(&fields)
}

fn patch_built_body(empty: bool, count: u64) -> String {
    body(&[
        ("workerId", json!(WORKER)),
        ("step", json!("PATCH_BUILT")),
        ("patchEmpty", json!(empty)),
        ("patchFileCount", json!(count)),
    ])
}

fn step_body(step: &str) -> String {
    body(&[("workerId", json!(WORKER)), ("step", json!(step))])
}

/// `NOTE_WRITTEN` of the golden claims (`close-progress-note.json`), as sent.
fn note_body() -> String {
    body(&[
        ("workerId", json!(WORKER)),
        ("step", json!("NOTE_WRITTEN")),
        (
            "notePath",
            json!("HamonSoft/widgets/위젯-목록-검색-추가-작업9000001-2026-12-01.md"),
        ),
        ("noteFolder", json!("HamonSoft/widgets")),
    ])
}

// ---- the whole patch close ---------------------------------------------------------------------

/// Java order: base tip read → merge → MERGED with `baseSha` → `부분 패치` → PATCH_BUILT → undeploy → note → branch.
#[test]
fn patch_close_full_order() {
    let repo = Repo::new(FEATURE);
    let env = Env::new();
    let task = patch_claim(
        Some(repo.url()),
        spec(Some(&env.build_command()), None, None),
    );
    let result = env.run(&task, MergeBy::Git(repo.remote.work.clone()));

    assert_closed(&result);
    assert_eq!(result.usage, Some(twice()));
    let merge = git(&repo.remote.work, &["rev-parse", "HEAD"]);
    assert_ne!(merge, repo.before);
    assert_eq!(
        env.labels(),
        strings(&[
            &progress("MERGED"),
            "GET patch",
            "PUT patch",
            &progress("PATCH_BUILT"),
            &progress("UNDEPLOYED"),
            &progress("NOTE_WRITTEN"),
            &progress("BRANCH_DELETED"),
        ])
    );
    // the base tip read before the merge goes with MERGED; the bodies are exactly these bytes
    assert_eq!(
        env.raw_progress(),
        vec![
            merged_body(&merge, Some(&repo.before)),
            patch_built_body(false, 2),
            step_body("UNDEPLOYED"),
            note_body(),
            step_body("BRANCH_DELETED"),
        ]
    );
    // the same shape as the goldens
    let keys = |v: &Value| -> Vec<String> { v.as_object().unwrap().keys().cloned().collect() };
    let sent: Value = serde_json::from_str(&env.raw_progress()[0]).unwrap();
    assert_eq!(
        keys(&sent),
        keys(&golden("close-progress-merged-base.json"))
    );
    let sent: Value = serde_json::from_str(&env.raw_progress()[1]).unwrap();
    assert_eq!(
        keys(&sent),
        keys(&golden("close-progress-patch-built.json"))
    );
    // the upload carries the file count
    let put = env
        .requests()
        .into_iter()
        .find(|r| r.method == "PUT")
        .unwrap();
    assert!(put.url.contains("fileCount=2"), "{}", put.url);

    // the claim has no baseSha on a first close: the "before" side is the merge's first parent
    assert_eq!(env.builds(), vec![repo.before.clone(), merge.clone()]);
    assert_eq!(
        env.closer_calls(),
        vec![
            "merge merge".to_string(),
            format!("retarget {HEAD_BRANCH} -> main"),
            format!("delete {HEAD_BRANCH}"),
        ]
    );
    assert!(env.docker_calls() > 0);
    assert_eq!(env.claude_calls(), 2);
    env.assert_patch_cleaned(&repo);
}

#[test]
fn empty_patch_is_reported_empty() {
    // the feature changes only a source note: both builds are the same war
    let repo = Repo::new(BASE);
    let env = Env::new();
    let task = patch_claim(
        Some(repo.url()),
        spec(Some(&env.build_command()), None, None),
    );
    let result = env.run(&task, MergeBy::Git(repo.remote.work.clone()));

    assert_closed(&result);
    assert_eq!(
        env.labels(),
        strings(&[
            &progress("MERGED"),
            "GET patch",
            &progress("PATCH_BUILT"),
            &progress("UNDEPLOYED"),
            &progress("NOTE_WRITTEN"),
            &progress("BRANCH_DELETED"),
        ])
    );
    assert_eq!(env.raw_progress()[1], patch_built_body(true, 0));
    env.assert_patch_cleaned(&repo);
}

/// Merged, then cut off before MERGED was reported: the retry reads the tip after the merge, which is the merge
/// commit itself — it is not sent as the base (Java `baseSha.equals(mergeSha)`).
#[test]
fn base_sha_dropped_when_equal_to_merge() {
    let repo = Repo::new(FEATURE);
    let merge = merge_feature(&repo.remote.work);
    let env = Env::new();
    let task = patch_claim(
        Some(repo.url()),
        spec(Some(&env.build_command()), None, None),
    );
    let result = env.run(&task, MergeBy::Already(merge.clone()));

    assert_closed(&result);
    assert_eq!(env.raw_progress()[0], merged_body(&merge, None));
    assert_eq!(env.raw_progress()[1], patch_built_body(false, 2));
    assert_eq!(
        env.progress_steps(),
        [
            "MERGED",
            "PATCH_BUILT",
            "UNDEPLOYED",
            "NOTE_WRITTEN",
            "BRANCH_DELETED"
        ]
    );
    assert_eq!(env.builds(), vec![repo.before.clone(), merge]);
}

// ---- refused before the merge ------------------------------------------------------------------

#[test]
fn rebase_on_github_refused_before_merge() {
    // GitHub (no gitUrl) + rebase: no merge commit to find the "before" side by
    for method in ["rebase", "Rebase", "REBASE"] {
        let mut env = Env::new();
        env.cfg.merge_method = method.into();
        let result = env.run(
            &patch_claim(None, spec(Some("mvn package"), None, None)),
            MergeBy::Already(MERGE_SHA.into()),
        );
        assert_eq!(failed(&result), RULE_REBASE, "{method}");
        assert_eq!(result.usage, None);
        env.assert_untouched("rebase on GitHub");
    }
    // the rebase rule comes before the command rule
    let mut env = Env::new();
    env.cfg.merge_method = "rebase".into();
    let result = env.run(
        &patch_claim(None, spec(None, Some("no-such-tool"), None)),
        MergeBy::Already(MERGE_SHA.into()),
    );
    assert_eq!(failed(&result), RULE_REBASE);

    // GitLab makes a merge commit even with rebase: not refused (the next rule speaks)
    let mut env = Env::new();
    env.cfg.merge_method = "rebase".into();
    let gitlab = Some("https://gitlab.example.test/acme/widgets.git".to_string());
    let result = env.run(
        &patch_claim(gitlab, spec(Some(" "), None, None)),
        MergeBy::Already(MERGE_SHA.into()),
    );
    assert_eq!(failed(&result), RULE_COMMAND);
    env.assert_untouched("rebase on GitLab, blank command");

    // squash on GitHub is fine (the next rule speaks)
    let mut env = Env::new();
    env.cfg.merge_method = "squash".into();
    let result = env.run(
        &patch_claim(None, spec(None, None, None)),
        MergeBy::Already(MERGE_SHA.into()),
    );
    assert_eq!(failed(&result), RULE_COMMAND);
}

#[test]
fn blank_command_refused() {
    // Java `command == null || command.isBlank()` (Unicode white space is blank too); before the toolchain rule
    for command in [None, Some(""), Some(" \t\n"), Some("\u{2003}")] {
        let env = Env::new();
        let result = env.run(
            &patch_claim(None, spec(command, Some("no-such-tool"), None)),
            MergeBy::Already(MERGE_SHA.into()),
        );
        assert_eq!(failed(&result), RULE_COMMAND, "{command:?}");
        assert_eq!(result.usage, None);
        env.assert_untouched("blank command");
    }
}

#[test]
fn missing_toolchain_refused() {
    let env = Env::new();
    let result = env.run(
        &patch_claim(None, spec(Some("mvn package"), Some("jdk8-maven"), None)),
        MergeBy::Already(MERGE_SHA.into()),
    );
    assert_eq!(failed(&result), format!("{RULE_TOOLCHAIN}jdk8-maven"));
    assert_eq!(result.usage, None);
    env.assert_untouched("missing toolchain");

    // the reason names the toolchain as the claim wrote it; the lookup trims it (Java `trim`)
    let mut env = Env::new();
    env.toolchains.insert(
        "jdk8-maven".into(),
        Toolchain {
            java_home: "/fake/jdk8".into(),
            path: Vec::new(),
        },
    );
    let result = env.run(
        &patch_claim(None, spec(Some("mvn package"), Some(" jdk8-x "), None)),
        MergeBy::Already(MERGE_SHA.into()),
    );
    assert_eq!(failed(&result), format!("{RULE_TOOLCHAIN} jdk8-x "));
    env.assert_untouched("missing padded toolchain");

    // a configured name (padded) and a blank name pass: the close goes on to the merge preconditions
    for toolchain in [Some(" jdk8-maven "), Some(""), Some("  "), None] {
        let mut task = patch_claim(None, spec(Some("mvn package"), toolchain, None));
        task.pr_number = None;
        let result = env.run(&task, MergeBy::Already(MERGE_SHA.into()));
        assert_eq!(
            failed(&result),
            "PR 번호가 없어 병합할 수 없습니다",
            "{toolchain:?}"
        );
    }
    env.assert_untouched("passed readiness");
}

// ---- the retry after MERGED --------------------------------------------------------------------

/// MERGED is done: no readiness check, no merge, no tip read; the merge commit comes from `closeContext`, the base
/// from the claim's `closePatch.baseSha` (Java `PatchBuilder.build(task, mergeSha)`).
#[test]
fn merged_retry_skips_ready_check_and_builds() {
    let repo = Repo::new(FEATURE);
    let merge = merge_feature(&repo.remote.work);
    let env = Env::new();
    let mut task = patch_claim(
        Some(repo.url()),
        spec(Some(&env.build_command()), Some("   "), Some(&repo.before)),
    );
    task.close_progress = Some("MERGED".into());
    task.close_context.as_mut().unwrap().merge_commit_sha = Some(merge.clone());
    let result = env.run(&task, MergeBy::Already("not-this-one".into()));

    assert_closed(&result);
    assert!(env.closer_calls().iter().all(|c| !c.starts_with("merge")));
    assert_eq!(
        env.labels(),
        strings(&[
            "GET patch",
            "PUT patch",
            &progress("PATCH_BUILT"),
            &progress("UNDEPLOYED"),
            &progress("NOTE_WRITTEN"),
            &progress("BRANCH_DELETED"),
        ])
    );
    assert_eq!(env.raw_progress()[0], patch_built_body(false, 2));
    assert_eq!(env.builds(), vec![repo.before.clone(), merge]);
    env.assert_patch_cleaned(&repo);
}

/// Review Focus 4: after MERGED the readiness check is skipped (as in Java), so a toolchain missing on this worker
/// fails the patch step itself, with the build's reason — not the readiness text — and nothing after it runs.
#[test]
fn merged_retry_without_toolchain_fails_at_build() {
    let repo = Repo::new(FEATURE);
    let merge = merge_feature(&repo.remote.work);
    let env = Env::new();
    let mut task = patch_claim(
        Some(repo.url()),
        spec(
            Some(&env.build_command()),
            Some("jdk8-maven"),
            Some(&repo.before),
        ),
    );
    task.close_progress = Some("MERGED".into());
    task.close_context.as_mut().unwrap().merge_commit_sha = Some(merge);
    let result = env.run(&task, MergeBy::Already("not-this-one".into()));

    assert_eq!(
        failed(&result),
        "패치 빌드 실패(전): 미리 빌드 도구 'jdk8-maven'가 이 워커에 설정되지 않음"
    );
    assert_eq!(result.usage, None);
    assert_eq!(env.labels(), strings(&["GET patch"]));
    assert!(env.closer_calls().is_empty());
    assert_eq!(env.docker_calls(), 0);
    assert_eq!(env.claude_calls(), 0);
    assert!(env.builds().is_empty());
    env.assert_patch_cleaned(&repo);
}

// ---- the patch step fails ----------------------------------------------------------------------

#[test]
fn patch_failure_is_close_failed_with_reason() {
    let repo = Repo::new(FEATURE);
    let env = Env::new();
    let command = if cfg!(windows) { "exit /b 1" } else { "exit 1" };
    let task = patch_claim(Some(repo.url()), spec(Some(command), None, None));
    let result = env.run(&task, MergeBy::Git(repo.remote.work.clone()));

    // the step's reason as it is: no step label around it (Java `step` passes PatchException text verbatim)
    assert_eq!(
        failed(&result),
        "패치 빌드 실패(전): 미리 빌드 실패 (exit=1)"
    );
    assert_eq!(result.usage, None);
    // merged and reported; no PATCH_BUILT, no undeploy, no note, no branch delete
    assert_eq!(env.progress_steps(), ["MERGED"]);
    assert_eq!(env.labels(), strings(&[&progress("MERGED"), "GET patch"]));
    assert_eq!(env.closer_calls(), ["merge merge"]);
    assert_eq!(env.docker_calls(), 0);
    assert_eq!(env.claude_calls(), 0);
    env.assert_patch_cleaned(&repo);
}

/// R18: the patch step masks with the same four tokens as the close (`PatchDeps.tokens`). A token in the failed
/// build's output that straddles the 1500-unit tail cut is hidden before the cut; if the step had no tokens, the
/// close's final mask (which only replaces whole tokens) would let the cut piece through.
#[test]
fn patch_failure_reason_hides_every_configured_token() {
    type Place = fn(&mut Env);
    let places: [(&str, Place); 4] = [
        ("close GitLab token", |e| {
            e.cfg.gitlab_token = Some(SECRET.into())
        }),
        ("close GitHub token", |e| {
            e.cfg.github_pat = Some(SECRET.into())
        }),
        ("cache GitLab token", |e| {
            e.cache_gitlab_token = Some(SECRET.into())
        }),
        ("cache GitHub token", |e| {
            e.cache_github_pat = Some(SECRET.into())
        }),
    ];
    for (place, set) in places {
        let repo = Repo::new(FEATURE);
        let mut env = Env::new();
        set(&mut env);
        // one output line: 10 + token + 1490 units, so the last 1500 start inside the token unless it was hidden
        let out = env.file("build-output.txt");
        fs::write(
            &out,
            format!("{}{SECRET}{}", "A".repeat(10), "B".repeat(1490)),
        )
        .unwrap();
        let command = if cfg!(windows) {
            format!("type \"{}\" & exit /b 1", out.display())
        } else {
            format!("cat '{}'; exit 1", out.display())
        };
        let task = patch_claim(Some(repo.url()), spec(Some(&command), None, None));
        let result = env.run(&task, MergeBy::Git(repo.remote.work.clone()));

        let reason = failed(&result);
        assert!(
            reason.starts_with("패치 빌드 실패(전): 미리 빌드 실패 (exit=1)\n…"),
            "{place}: {reason}"
        );
        assert!(!reason.contains(SECRET), "{place}: token in {reason}");
        assert!(
            !reason.contains(SECRET_PIECE),
            "{place}: a cut piece of the token in the reason"
        );
        assert!(
            reason.contains(&format!("{}***{}", "A".repeat(7), "B".repeat(20))),
            "{place}: masked form missing"
        );
    }
}

// ---- a keep-branch close and a close without closePatch ----------------------------------------

/// Java `patchPending = !keep && …`: a keep-branch close ignores the order — no readiness check (the order below
/// would fail all of it), no patch step — and ends as the keep-branch close does today.
#[test]
fn keep_branch_ignores_patch_order() {
    let remote = Remote::new();
    git(&remote.work, &["checkout", "-b", HEAD_BRANCH]);
    git(&remote.work, &["push", "origin", HEAD_BRANCH]);
    let mut env = Env::new();
    env.cfg.merge_method = "rebase".into();
    let mut task = golden_claim("claim-close-keep-branch.json");
    task.git_url = Some(remote.url());
    task.close_patch = Some(spec(None, Some("no-such-tool"), None));
    assert_eq!(task.close_keep_branch, Some(true));
    let result = env.run(&task, MergeBy::Already(MERGE_SHA.into()));

    assert_closed(&result);
    assert_eq!(
        env.labels(),
        strings(&[&progress("UNDEPLOYED"), &progress("NOTE_WRITTEN")])
    );
    assert_eq!(env.raw_progress()[0], step_body("UNDEPLOYED"));
    assert!(env.closer_calls().is_empty());
}

/// A claim without `closePatch` takes no new branch: no tip read (a git call aimed at the fake server would show
/// up in the request list), and every progress body is byte for byte the old one (no `baseSha` key).
#[test]
fn non_patch_close_unchanged() {
    let env = Env::new();
    let server_repo = format!("{}/acme/widgets.git", env.server.base_url);
    let mut task = golden_claim("claim-close.json");
    task.git_url = Some(server_repo.clone());
    assert!(task.close_patch.is_none());
    let result = env.run(&task, MergeBy::Already(MERGE_SHA.into()));

    assert_closed(&result);
    assert_eq!(
        serde_json::to_value(&result).unwrap(),
        golden("result-closed.json")
    );
    assert_eq!(
        env.labels(),
        strings(&[
            &progress("MERGED"),
            &progress("UNDEPLOYED"),
            &progress("NOTE_WRITTEN"),
            &progress("BRANCH_DELETED"),
        ])
    );
    let raw = env.raw_progress();
    assert_eq!(
        raw,
        vec![
            merged_body(MERGE_SHA, None),
            step_body("UNDEPLOYED"),
            note_body(),
            step_body("BRANCH_DELETED"),
        ]
    );
    let parsed: Vec<Value> = raw
        .iter()
        .map(|b| serde_json::from_str(b).unwrap())
        .collect();
    assert_eq!(parsed[0], golden("close-progress-merged.json"));
    assert_eq!(parsed[1], golden("close-progress-step.json"));
    assert_eq!(parsed[2], golden("close-progress-note.json"));
    assert_eq!(
        env.closer_calls(),
        vec![
            "merge merge".to_string(),
            format!("retarget {HEAD_BRANCH} -> main"),
            format!("delete {HEAD_BRANCH}"),
        ]
    );

    // control: the same claim with a patch order reads the base tip from that server first (so the list above
    // would have shown a stray read), then cannot fetch from it
    let env = Env::new();
    let mut task = golden_claim("claim-close.json");
    task.git_url = Some(format!("{}/acme/widgets.git", env.server.base_url));
    task.close_patch = Some(spec(Some("exit 0"), None, None));
    let result = env.run(&task, MergeBy::Already(MERGE_SHA.into()));
    assert!(
        failed(&result).starts_with("부분 패치 실패: "),
        "{result:?}"
    );
    let labels = env.labels();
    let merged = labels
        .iter()
        .position(|l| l == &progress("MERGED"))
        .expect("MERGED reported");
    assert!(
        labels[..merged]
            .iter()
            .any(|l| l.contains("/acme/widgets.git/info/refs")),
        "{labels:?}"
    );
    // the tip could not be read: MERGED goes without a base
    assert_eq!(env.raw_progress()[0], merged_body(MERGE_SHA, None));
}
