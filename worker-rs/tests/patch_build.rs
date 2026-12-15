//! `patch::build` (Java `PatchBuilder.build`): the whole partial-patch step against a local bare remote with a merge
//! commit, an in-process fake API that keeps the uploaded bytes, and a tiny build command that copies the committed
//! `app.zip` to `target/app.war` and appends the commit it built to a log file. Never a real remote, API or build.

mod common;

use common::TempDir;
use common::git::{Remote, git};
use netis_worker_rs::api::ApiClient;
use netis_worker_rs::config::ClosePatchConfig;
use netis_worker_rs::dto::TaskClaim;
use netis_worker_rs::patch::build::{self, Outcome, PatchDeps};
use netis_worker_rs::patch::info::deleted_text;
use netis_worker_rs::patch::manifest::{self, ManifestStore};
use netis_worker_rs::repo::{GitCache, RepoRef};
use netis_worker_rs::worktree::{PatchKind, Worktrees};
use sha2::{Digest, Sha256};
use std::collections::BTreeMap;
use std::ffi::OsString;
use std::io::{Cursor, Read, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::JoinHandle;
use std::time::Duration;

/// A configured token (as `CLOSE`'s config would hold it) with no recognisable shape: only the literal replacement
/// hides it.
const CONFIG_TOKEN: &str = "FAKE-config-token-42";
/// A bare GitLab token shape: `mask_note` hides it wherever it shows up.
const BARE_TOKEN: &str = "glpat-FAKEFAKEFAKEFAKEFAKE";

// ---- fake API that keeps the raw upload bytes ---------------------------------------------------

#[derive(Debug, Clone, Default)]
struct Seen {
    method: String,
    url: String,
    headers: Vec<(String, String)>,
    body: Vec<u8>,
}

impl Seen {
    fn header(&self, name: &str) -> Option<&str> {
        self.headers
            .iter()
            .find(|(k, _)| k.eq_ignore_ascii_case(name))
            .map(|(_, v)| v.as_str())
    }
}

struct Api {
    base_url: String,
    seen: Arc<Mutex<Vec<Seen>>>,
    stop: Arc<AtomicBool>,
    thread: Option<JoinHandle<()>>,
}

impl Api {
    /// `get`: the answer to the "already stored?" lookup; `put`: the answer to the upload.
    fn start(get: (u16, &str), put: (u16, &str)) -> Api {
        Api::start_slow(get, put, Duration::ZERO)
    }

    /// Like [`Api::start`], with the upload answered only after `put_delay`.
    fn start_slow(get: (u16, &str), put: (u16, &str), put_delay: Duration) -> Api {
        let (get, put) = ((get.0, get.1.to_string()), (put.0, put.1.to_string()));
        let server = tiny_http::Server::http("127.0.0.1:0").expect("bind fake server");
        let port = server.server_addr().to_ip().expect("ip addr").port();
        let seen = Arc::new(Mutex::new(Vec::new()));
        let stop = Arc::new(AtomicBool::new(false));
        let (seen2, stop2) = (seen.clone(), stop.clone());
        let thread = std::thread::spawn(move || {
            while !stop2.load(Ordering::Relaxed) {
                let Ok(Some(mut req)) = server.recv_timeout(Duration::from_millis(20)) else {
                    continue;
                };
                let mut entry = Seen {
                    method: req.method().to_string(),
                    url: req.url().to_string(),
                    headers: req
                        .headers()
                        .iter()
                        .map(|h| (h.field.to_string(), h.value.to_string()))
                        .collect(),
                    ..Seen::default()
                };
                let _ = req.as_reader().read_to_end(&mut entry.body);
                let (status, body) = if entry.method == "PUT" {
                    std::thread::sleep(put_delay);
                    put.clone()
                } else {
                    get.clone()
                };
                seen2.lock().unwrap().push(entry);
                let resp = tiny_http::Response::from_string(body)
                    .with_status_code(status)
                    .with_header(
                        tiny_http::Header::from_bytes("Content-Type", "application/json").unwrap(),
                    );
                let _ = req.respond(resp);
            }
        });
        Api {
            base_url: format!("http://127.0.0.1:{port}"),
            seen,
            stop,
            thread: Some(thread),
        }
    }

    fn client(&self) -> ApiClient {
        ApiClient::new(&self.base_url, "test-key", "w-1", &["CLOSE".to_string()])
    }

    fn seen(&self) -> Vec<Seen> {
        self.seen.lock().unwrap().clone()
    }

    fn puts(&self) -> Vec<Seen> {
        self.seen()
            .into_iter()
            .filter(|s| s.method == "PUT")
            .collect()
    }
}

impl Drop for Api {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Relaxed);
        if let Some(t) = self.thread.take() {
            let _ = t.join();
        }
    }
}

const NOT_STORED: (u16, &str) = (404, "");
const STORED_OK: (u16, &str) = (
    200,
    r#"{"name":"20261215_x.zip","sizeBytes":10,"sha256":"aa","fileCount":2}"#,
);

// ---- repository with a merge commit ------------------------------------------------------------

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

/// Commits `app.zip` (the "source" the build copies) on the current branch; `None` deletes it.
fn commit_app(w: &Path, entries: Option<&[(&str, &str)]>, msg: &str) {
    match entries {
        Some(e) => std::fs::write(w.join("app.zip"), zip_bytes(e)).unwrap(),
        None => {
            let _ = std::fs::remove_file(w.join("app.zip"));
        }
    }
    std::fs::write(w.join("note.txt"), msg).unwrap();
    git(w, &["add", "-A"]);
    git(w, &["commit", "-m", msg]);
}

struct Merged {
    /// the base branch tip just before merging (first parent)
    before: String,
    merge: String,
}

/// On `main`: commits `base` (unless `None` — then `main` stays where it is), then merges a feature branch that
/// commits `feature` with `--no-ff`, and pushes `main`.
fn merge(
    remote: &Remote,
    name: &str,
    base: Option<&[(&str, &str)]>,
    feature: Option<&[(&str, &str)]>,
) -> Merged {
    let w = &remote.work;
    if let Some(b) = base {
        commit_app(w, Some(b), &format!("{name} base"));
        git(w, &["push", "origin", "main"]);
    }
    let before = git(w, &["rev-parse", "HEAD"]);
    git(w, &["checkout", "-b", name]);
    commit_app(w, feature, &format!("{name} change"));
    git(w, &["checkout", "main"]);
    git(
        w,
        &["merge", "--no-ff", "-m", &format!("merge {name}"), name],
    );
    git(w, &["push", "origin", "main"]);
    Merged {
        before,
        merge: git(w, &["rev-parse", "HEAD"]),
    }
}

const BASE: &[(&str, &str)] = &[("a.txt", "1"), ("b.txt", "2"), ("d.txt", "4")];
const FEATURE: &[(&str, &str)] = &[("a.txt", "1"), ("b.txt", "22"), ("c.txt", "3")];

// ---- fixture -------------------------------------------------------------------------------------

struct Fx {
    root: TempDir,
    remote: Remote,
    repos: PathBuf,
    cache: GitCache,
    wt: Worktrees,
    builds_log: PathBuf,
    env: Vec<(OsString, OsString)>,
    cfg: ClosePatchConfig,
    toolchains: BTreeMap<String, netis_worker_rs::config::Toolchain>,
}

impl Fx {
    fn new(tag: &str) -> Fx {
        let root = TempDir::new(tag);
        // the close folder is the repos folder's sibling: keep both inside this test's own folder
        let repos = root.path().join("repos");
        let wt_root = root.path().join("worktrees");
        std::fs::create_dir_all(&repos).unwrap();
        std::fs::create_dir_all(&wt_root).unwrap();
        Fx {
            builds_log: root.path().join("builds.txt"),
            cache: GitCache {
                repos_dir: repos.clone(),
                github_pat: None,
                gitlab_token: None,
                lock_wait: Duration::from_secs(20),
                lock_poll: Duration::from_millis(20),
                git_timeout: Duration::from_secs(60),
            },
            wt: Worktrees { root: wt_root },
            repos,
            remote: Remote::new(),
            env: std::env::vars_os().collect(),
            cfg: ClosePatchConfig::default(),
            toolchains: BTreeMap::new(),
            root,
        }
    }

    fn close_root(&self) -> PathBuf {
        self.root.path().join("close")
    }

    fn repo_ref(&self) -> RepoRef {
        RepoRef::from_snapshot("acme/widgets", Some(&file_url(&self.remote.bare)))
    }

    /// Copies `app.zip` to `target/app.war` and appends the commit it built to the builds log.
    fn build_command(&self) -> String {
        let log = self.builds_log.display();
        if cfg!(windows) {
            format!(
                "mkdir target && copy /y app.zip target\\app.war >nul && git rev-parse HEAD>>\"{log}\""
            )
        } else {
            format!("mkdir -p target && cp app.zip target/app.war && git rev-parse HEAD >> '{log}'")
        }
    }

    fn task(&self, id: i64, base_sha: Option<&str>, command: &str) -> TaskClaim {
        serde_json::from_value(serde_json::json!({
            "id": id,
            "kind": "CLOSE",
            "githubRepo": "acme/widgets",
            "githubBranch": "main",
            "title": "패치 시험",
            "gitUrl": file_url(&self.remote.bare),
            "closeContext": {"repoAlias": "widgets"},
            "closePatch": {
                "command": command,
                "artifact": "target/app.war",
                "baseSha": base_sha
            }
        }))
        .unwrap()
    }

    fn deps<'a>(&'a self, api: &'a ApiClient, tokens: &'a [Option<&'a str>]) -> PatchDeps<'a> {
        PatchDeps {
            api,
            cache: &self.cache,
            worktrees: &self.wt,
            toolchains: &self.toolchains,
            prebuild_timeout: Duration::from_secs(120),
            parent_env: &self.env,
            repos_dir: &self.repos,
            cfg: &self.cfg,
            tokens,
        }
    }

    fn run(&self, api: &Api, task: &TaskClaim, merge_sha: Option<&str>) -> Result<Outcome, String> {
        let client = api.client();
        let tokens = [Some(CONFIG_TOKEN)];
        build::build(&self.deps(&client, &tokens), task, merge_sha)
    }

    /// The commits built so far, in order.
    fn builds(&self) -> Vec<String> {
        match std::fs::read_to_string(&self.builds_log) {
            Ok(text) => text
                .lines()
                .map(|l| l.trim().to_string())
                .filter(|l| !l.is_empty())
                .collect(),
            Err(_) => Vec::new(),
        }
    }

    fn worktree_dir(&self, kind: PatchKind, id: i64) -> PathBuf {
        self.wt.patch_dir(&self.repo_ref().local_key(), kind, id)
    }

    fn task_dir(&self, id: i64) -> PathBuf {
        self.close_root().join(format!("task-{id}"))
    }

    fn assert_cleaned(&self, id: i64) {
        assert!(
            !self.worktree_dir(PatchKind::Before, id).exists(),
            "before worktree left"
        );
        assert!(
            !self.worktree_dir(PatchKind::After, id).exists(),
            "after worktree left"
        );
        assert!(
            !self.task_dir(id).join("patch").exists(),
            "patch work folder left"
        );
    }

    fn manifest_file(&self, commit: &str, command: &str) -> PathBuf {
        let key = manifest::key(
            Some(command),
            None,
            Some("target/app.war"),
            &self.cfg.ignore,
        );
        self.close_root()
            .join("patch-manifests")
            .join(ManifestStore::file_name(
                &self.repo_ref().local_key(),
                commit,
                &key,
            ))
    }
}

fn sha256_hex(bytes: &[u8]) -> String {
    Sha256::digest(bytes)
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect()
}

/// `(name, text)` of every entry of a zip, in central directory order.
fn zip_entries(bytes: &[u8]) -> Vec<(String, String)> {
    let mut z = zip::ZipArchive::new(Cursor::new(bytes.to_vec())).expect("uploaded zip");
    (0..z.len())
        .map(|i| {
            let mut f = z.by_index(i).unwrap();
            let mut text = String::new();
            f.read_to_string(&mut text).unwrap();
            (f.name().to_string(), text)
        })
        .collect()
}

fn units(s: &str) -> usize {
    s.encode_utf16().count()
}

// ---- tests ---------------------------------------------------------------------------------------

#[test]
fn changed_build_uploads_zip() {
    let fx = Fx::new("pb-changed");
    let m = merge(&fx.remote, "feature", Some(BASE), Some(FEATURE));
    let api = Api::start(NOT_STORED, STORED_OK);
    let cmd = fx.build_command();
    let task = fx.task(7, Some(&m.before), &cmd);

    let out = fx.run(&api, &task, Some(&m.merge)).unwrap();
    assert_eq!(
        out,
        Outcome {
            empty: false,
            file_count: 2
        }
    );
    // both sides were built, "before" first
    assert_eq!(fx.builds(), vec![m.before.clone(), m.merge.clone()]);

    let seen = api.seen();
    assert_eq!(seen.len(), 2, "{seen:?}");
    assert_eq!(seen[0].method, "GET");
    assert_eq!(seen[0].url, "/worker/tasks/7/patch");
    let put = &seen[1];
    assert_eq!(put.method, "PUT");
    assert_eq!(put.url, "/worker/tasks/7/patch?workerId=w-1&fileCount=2");
    assert_eq!(
        put.header("X-Artifact-Sha256"),
        Some(sha256_hex(&put.body).as_str())
    );

    let entries = zip_entries(&put.body);
    let names: Vec<&str> = entries.iter().map(|(n, _)| n.as_str()).collect();
    assert_eq!(
        names,
        [
            "PATCH-INFO.txt",
            "DELETED.txt",
            "patch/b.txt",
            "patch/c.txt"
        ]
    );
    assert_eq!(entries[1].1, deleted_text(&["d.txt".to_string()]));
    assert_eq!(entries[1].1, "d.txt\n");
    assert_eq!(entries[2].1, "22");
    assert_eq!(entries[3].1, "3");
    let info = &entries[0].1;
    assert!(info.contains("작업: #7 패치 시험\n"), "{info}");
    assert!(info.contains("레포: widgets\n"), "{info}");
    assert!(
        info.contains(&format!("패치 전 커밋: {}\n", m.before)),
        "{info}"
    );
    assert!(
        info.contains(&format!("패치 후 커밋: {}\n", m.merge)),
        "{info}"
    );
    // the source changes of the merge are listed for reference
    assert!(info.contains("app.zip"), "{info}");

    // the "after" list is kept under the merge commit; nothing of the step is left behind
    assert!(fx.manifest_file(&m.merge, &cmd).is_file());
    fx.assert_cleaned(7);
    assert!(!fx.task_dir(7).exists(), "empty close/task-7 left");
}

/// R16: the `빌드 명령:` line of PATCH-INFO.txt is masked (Java writes it raw); the rest of the command is unchanged,
/// and the hash list is still keyed by the raw command.
#[test]
fn patch_info_command_is_masked() {
    let fx = Fx::new("pb-info-mask");
    let m = merge(&fx.remote, "feature", Some(BASE), Some(FEATURE));
    let api = Api::start(NOT_STORED, STORED_OK);
    let base = fx.build_command();
    let cmd = format!("{base} && echo https://user:secret@host.example/x.git {CONFIG_TOKEN}");
    let task = fx.task(8, Some(&m.before), &cmd);

    let out = fx.run(&api, &task, Some(&m.merge)).unwrap();
    assert_eq!(
        out,
        Outcome {
            empty: false,
            file_count: 2
        }
    );
    // the raw command ran on both sides
    assert_eq!(fx.builds(), vec![m.before.clone(), m.merge.clone()]);

    let puts = api.puts();
    assert_eq!(puts.len(), 1, "{puts:?}");
    let entries = zip_entries(&puts[0].body);
    assert_eq!(entries[0].0, "PATCH-INFO.txt");
    let info = &entries[0].1;
    assert!(
        info.contains(&format!(
            "빌드 명령: {base} && echo https://***@host.example/x.git ***\n"
        )),
        "{info}"
    );
    assert!(!info.contains("secret"), "{info}");
    assert!(!info.contains(CONFIG_TOKEN), "{info}");

    // the hash list key is the raw command
    assert!(fx.manifest_file(&m.merge, &cmd).is_file());
    fx.assert_cleaned(8);
}

#[test]
fn no_change_reports_empty_without_upload() {
    let fx = Fx::new("pb-empty");
    // the feature changes other files only: app.zip stays byte for byte
    let m = merge(&fx.remote, "feature", Some(BASE), Some(BASE));
    let api = Api::start(NOT_STORED, STORED_OK);
    let cmd = fx.build_command();
    let task = fx.task(7, Some(&m.before), &cmd);

    let out = fx.run(&api, &task, Some(&m.merge)).unwrap();
    assert_eq!(
        out,
        Outcome {
            empty: true,
            file_count: 0
        }
    );
    assert_eq!(fx.builds(), vec![m.before.clone(), m.merge.clone()]);
    assert!(api.puts().is_empty(), "nothing to upload");
    // saved even though empty (Java saves before the empty check)
    assert!(fx.manifest_file(&m.merge, &cmd).is_file());
    fx.assert_cleaned(7);
    assert!(!fx.task_dir(7).exists());
}

#[test]
fn existing_patch_is_reused() {
    let fx = Fx::new("pb-existing");
    let m = merge(&fx.remote, "feature", Some(BASE), Some(FEATURE));
    let api = Api::start(
        (
            200,
            r#"{"name":"20261215_x.zip","sizeBytes":10,"sha256":"aa","fileCount":4}"#,
        ),
        STORED_OK,
    );
    let task = fx.task(7, Some(&m.before), &fx.build_command());

    let out = fx.run(&api, &task, Some(&m.merge)).unwrap();
    assert_eq!(
        out,
        Outcome {
            empty: false,
            file_count: 4
        }
    );
    assert!(fx.builds().is_empty(), "no build");
    let seen = api.seen();
    assert_eq!(seen.len(), 1, "{seen:?}");
    assert_eq!(seen[0].method, "GET");
}

#[test]
fn lookup_failure_text() {
    let fx = Fx::new("pb-lookup");
    let m = merge(&fx.remote, "feature", Some(BASE), Some(FEATURE));
    let api = Api::start((500, "boom"), STORED_OK);
    let task = fx.task(7, Some(&m.before), &fx.build_command());

    let err = fx.run(&api, &task, Some(&m.merge)).unwrap_err();
    assert_eq!(
        err,
        "부분 패치: 보관 여부 조회 실패 — HTTP 500 (server error): boom"
    );
    assert!(fx.builds().is_empty());
    assert!(api.puts().is_empty());
}

#[test]
fn lookup_failure_body_is_masked() {
    let fx = Fx::new("pb-lookup-mask");
    let m = merge(&fx.remote, "feature", Some(BASE), Some(FEATURE));
    let body = format!("{CONFIG_TOKEN} {BARE_TOKEN} https://u:pw@h.example/x");
    let api = Api::start((500, &body), STORED_OK);
    let task = fx.task(7, Some(&m.before), &fx.build_command());

    let err = fx.run(&api, &task, Some(&m.merge)).unwrap_err();
    assert_eq!(
        err,
        "부분 패치: 보관 여부 조회 실패 — HTTP 500 (server error): *** *** https://***@h.example/x"
    );
}

#[test]
fn missing_spec_fails() {
    let fx = Fx::new("pb-nospec");
    let api = Api::start(NOT_STORED, STORED_OK);
    let mut task = fx.task(7, None, "x");
    task.close_patch = None;
    let err = fx.run(&api, &task, Some(&"a".repeat(40))).unwrap_err();
    assert_eq!(err, "부분 패치 지시가 없습니다");
    assert!(api.seen().is_empty(), "nothing asked before the spec check");
}

#[test]
fn blank_merge_sha_fails_with_base_text() {
    let fx = Fx::new("pb-blank");
    let api = Api::start(NOT_STORED, STORED_OK);
    let task = fx.task(7, Some(&"a".repeat(40)), &fx.build_command());
    for merge_sha in [None, Some(""), Some("  ")] {
        let err = fx.run(&api, &task, merge_sha).unwrap_err();
        assert_eq!(
            err, "패치 기준 커밋을 확인할 수 없습니다: 병합 커밋이 기록되지 않았습니다",
            "{merge_sha:?}"
        );
    }
    // the lookup comes first (an upload cut off before its report is reused), then the check
    assert_eq!(api.seen().len(), 3);
    assert!(fx.builds().is_empty());
    assert!(!fx.close_root().exists(), "nothing was created");
}

#[test]
fn base_mismatch_fails_before_build() {
    let fx = Fx::new("pb-mismatch");
    let first = fx.remote.head_sha();
    let m = merge(&fx.remote, "feature", Some(BASE), Some(FEATURE));
    assert_ne!(first, m.before);
    let api = Api::start(NOT_STORED, STORED_OK);
    // the recorded base is an older commit, not the merge's first parent
    let task = fx.task(7, Some(&first), &fx.build_command());

    let err = fx.run(&api, &task, Some(&m.merge)).unwrap_err();
    assert_eq!(
        err,
        format!(
            "패치 기준 커밋을 확인할 수 없습니다: 병합 직전 기준 브랜치 끝({})과 병합 커밋의 부모({})가 다릅니다",
            &first[..7],
            &m.before[..7]
        )
    );
    assert!(fx.builds().is_empty(), "the build command ran 0 times");
    assert!(api.puts().is_empty());
    fx.assert_cleaned(7);
}

#[test]
fn manifest_reuse_skips_before_build() {
    let fx = Fx::new("pb-reuse");
    let cmd = fx.build_command();
    let m1 = merge(&fx.remote, "one", Some(BASE), Some(FEATURE));
    let api = Api::start(NOT_STORED, STORED_OK);
    fx.run(&api, &fx.task(7, Some(&m1.before), &cmd), Some(&m1.merge))
        .unwrap();
    assert_eq!(fx.builds(), vec![m1.before.clone(), m1.merge.clone()]);

    // the next close of the same repo: its "before" is the first close's merge commit
    let m2 = merge(
        &fx.remote,
        "two",
        None,
        Some(&[("a.txt", "11"), ("b.txt", "22"), ("c.txt", "3")]),
    );
    assert_eq!(m2.before, m1.merge);
    let out = fx
        .run(&api, &fx.task(8, Some(&m2.before), &cmd), Some(&m2.merge))
        .unwrap();
    assert_eq!(
        out,
        Outcome {
            empty: false,
            file_count: 1
        }
    );
    // only the "after" side was built the second time
    assert_eq!(
        fx.builds(),
        vec![m1.before.clone(), m1.merge.clone(), m2.merge.clone()]
    );
    let puts = api.puts();
    assert_eq!(puts.len(), 2);
    assert_eq!(
        puts[1].url,
        "/worker/tasks/8/patch?workerId=w-1&fileCount=1"
    );
    let names: Vec<String> = zip_entries(&puts[1].body)
        .into_iter()
        .map(|(n, _)| n)
        .collect();
    assert_eq!(names, ["PATCH-INFO.txt", "DELETED.txt", "patch/a.txt"]);
    fx.assert_cleaned(8);
}

#[test]
fn retry_of_same_task_rebuilds_both() {
    let fx = Fx::new("pb-retry");
    let cmd = fx.build_command();
    let m = merge(&fx.remote, "feature", Some(BASE), Some(FEATURE));
    // an upload refused once, so the step runs again for the same merge commit
    let refused = Api::start(NOT_STORED, (500, "busy"));
    let task = fx.task(7, Some(&m.before), &cmd);
    fx.run(&refused, &task, Some(&m.merge)).unwrap_err();
    assert_eq!(fx.builds(), vec![m.before.clone(), m.merge.clone()]);

    // its own "after" list is kept under the merge commit, but "before" is the parent: no reuse
    let api = Api::start(NOT_STORED, STORED_OK);
    let out = fx.run(&api, &task, Some(&m.merge)).unwrap();
    assert_eq!(
        out,
        Outcome {
            empty: false,
            file_count: 2
        }
    );
    assert_eq!(
        fx.builds(),
        vec![
            m.before.clone(),
            m.merge.clone(),
            m.before.clone(),
            m.merge.clone()
        ]
    );
    assert_eq!(api.puts().len(), 1);
}

#[test]
fn build_failure_reason_has_masked_tail() {
    let fx = Fx::new("pb-buildfail");
    let m = merge(&fx.remote, "feature", Some(BASE), Some(FEATURE));
    let api = Api::start(NOT_STORED, STORED_OK);
    let long = "x".repeat(1600);
    let cmd = format!(
        "echo {long} && echo token {BARE_TOKEN} && echo config {CONFIG_TOKEN} && echo https://u:pw@h.example/r.git && exit 3"
    );
    let task = fx.task(7, Some(&m.before), &cmd);

    let err = fx.run(&api, &task, Some(&m.merge)).unwrap_err();
    let (head, tail) = err.split_once('\n').expect("a tail follows the reason");
    assert_eq!(head, "패치 빌드 실패(전): 미리 빌드 실패 (exit=3)");
    // the tail is cut to "…" plus its last 1500 UTF-16 units, and the cut is after masking
    assert!(tail.starts_with('…'), "{tail}");
    assert_eq!(units(tail), 1501);
    assert!(tail.contains("token ***"), "{tail}");
    assert!(tail.contains("config ***"), "{tail}");
    assert!(tail.contains("https://***@h.example/r.git"), "{tail}");
    assert!(!err.contains(BARE_TOKEN));
    assert!(!err.contains(CONFIG_TOKEN));
    assert!(!err.contains("u:pw@"));
    // the end of the output is kept, without its trailing whitespace
    assert!(tail.ends_with("r.git"), "{tail:?}");
    assert!(api.puts().is_empty());
    fx.assert_cleaned(7);
}

#[test]
fn short_build_failure_tail_is_not_cut() {
    let fx = Fx::new("pb-buildfail-short");
    let m = merge(&fx.remote, "feature", Some(BASE), Some(FEATURE));
    let api = Api::start(NOT_STORED, STORED_OK);
    let task = fx.task(7, Some(&m.before), "echo broken && exit 2");

    let err = fx.run(&api, &task, Some(&m.merge)).unwrap_err();
    assert_eq!(err, "패치 빌드 실패(전): 미리 빌드 실패 (exit=2)\nbroken");
}

#[test]
fn upload_rejected_reports_failure() {
    let fx = Fx::new("pb-413");
    let m = merge(&fx.remote, "feature", Some(BASE), Some(FEATURE));
    let api = Api::start(NOT_STORED, (413, r#"{"message":"too large"}"#));
    let task = fx.task(7, Some(&m.before), &fx.build_command());

    let err = fx.run(&api, &task, Some(&m.merge)).unwrap_err();
    assert_eq!(
        err,
        r#"부분 패치: 업로드 실패 — 서버 응답 413: {"message":"too large"}"#
    );
    assert_eq!(api.puts().len(), 1);
    fx.assert_cleaned(7);
    assert!(!fx.task_dir(7).exists());
}

#[test]
fn upload_refusal_is_cut_to_300_units() {
    let fx = Fx::new("pb-413-long");
    let m = merge(&fx.remote, "feature", Some(BASE), Some(FEATURE));
    let body = "y".repeat(400);
    let api = Api::start(NOT_STORED, (413, &body));
    let task = fx.task(7, Some(&m.before), &fx.build_command());

    let err = fx.run(&api, &task, Some(&m.merge)).unwrap_err();
    let detail = err
        .strip_prefix("부분 패치: 업로드 실패 — ")
        .expect("upload failure");
    // Java cuts the body to 300, then `detail` cuts the whole `서버 응답 413: …` message to 300
    assert_eq!(units(detail), 300);
    assert_eq!(detail, format!("서버 응답 413: {}", "y".repeat(289)));
}

#[test]
fn upload_timeout_reports_the_configured_seconds() {
    let mut fx = Fx::new("pb-upload-timeout");
    fx.cfg.upload_timeout = Duration::from_secs(1);
    let m = merge(&fx.remote, "feature", Some(BASE), Some(FEATURE));
    let api = Api::start_slow(NOT_STORED, STORED_OK, Duration::from_secs(3));
    let task = fx.task(7, Some(&m.before), &fx.build_command());

    let err = fx.run(&api, &task, Some(&m.merge)).unwrap_err();
    assert_eq!(err, "부분 패치: 업로드 실패 — 시간 초과(1초)");
    fx.assert_cleaned(7);
}

#[test]
fn retry_with_leftover_worktrees_builds() {
    let fx = Fx::new("pb-leftover");
    let m = merge(&fx.remote, "feature", Some(BASE), Some(FEATURE));
    for kind in [PatchKind::Before, PatchKind::After] {
        let dir = fx.worktree_dir(kind, 7);
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(dir.join("stale.txt"), "left by a cut-off run").unwrap();
    }
    let api = Api::start(NOT_STORED, STORED_OK);
    let task = fx.task(7, Some(&m.before), &fx.build_command());

    let out = fx.run(&api, &task, Some(&m.merge)).unwrap();
    assert_eq!(
        out,
        Outcome {
            empty: false,
            file_count: 2
        }
    );
    assert_eq!(fx.builds(), vec![m.before.clone(), m.merge.clone()]);
    fx.assert_cleaned(7);
}

#[test]
fn file_count_mismatch_is_refused() {
    assert_eq!(
        build::check_file_count(2, 1).unwrap_err(),
        "패치 파일 수가 맞지 않습니다: 기대 2, 실제 1"
    );
    assert_eq!(
        build::check_file_count(0, 3).unwrap_err(),
        "패치 파일 수가 맞지 않습니다: 기대 0, 실제 3"
    );
    assert_eq!(build::check_file_count(5, 5), Ok(()));
}

#[test]
fn source_changes_failure_is_empty_list() {
    let fx = Fx::new("pb-sources");
    let m = merge(&fx.remote, "feature", Some(BASE), Some(FEATURE));
    let api = Api::start(NOT_STORED, STORED_OK);
    let client = api.client();
    let tokens = [Some(CONFIG_TOKEN)];
    let deps = fx.deps(&client, &tokens);

    // a folder that is no repository: git fails, the list is empty and the step goes on
    let not_a_repo = fx.root.path().join("plain");
    std::fs::create_dir_all(&not_a_repo).unwrap();
    assert_eq!(
        build::source_changes(&deps, &not_a_repo, &m.before, &m.merge),
        Vec::<String>::new()
    );

    // the real cache lists the merge's source changes
    let dir = fx
        .cache
        .fetch_patch_commits(&fx.repo_ref(), "main", &m.merge)
        .unwrap();
    let list = build::source_changes(&deps, &dir, &m.before, &m.merge);
    assert!(
        list.iter()
            .any(|l| l.ends_with("app.zip") && l.starts_with('M')),
        "{list:?}"
    );
    assert!(list.iter().any(|l| l.ends_with("note.txt")), "{list:?}");
}

#[test]
fn cleans_up_on_failure() {
    let fx = Fx::new("pb-cleanup");
    // the merge deletes app.zip: "before" builds, "after" fails after both worktrees exist
    let m = merge(&fx.remote, "feature", Some(BASE), None);
    // another close step's file in close/task-9 must stay (only an empty folder is removed)
    std::fs::create_dir_all(fx.task_dir(9)).unwrap();
    std::fs::write(fx.task_dir(9).join("other-step.txt"), "keep").unwrap();
    let api = Api::start(NOT_STORED, STORED_OK);
    let task = fx.task(9, Some(&m.before), &fx.build_command());

    let err = fx.run(&api, &task, Some(&m.merge)).unwrap_err();
    assert!(
        err.starts_with("패치 빌드 실패(후): 미리 빌드 실패 (exit="),
        "{err}"
    );
    assert_eq!(fx.builds(), vec![m.before.clone()]);
    assert!(api.puts().is_empty());
    fx.assert_cleaned(9);
    assert!(fx.task_dir(9).join("other-step.txt").is_file());
}

#[test]
fn git_failure_is_a_patch_failure() {
    let fx = Fx::new("pb-gitfail");
    let api = Api::start(NOT_STORED, STORED_OK);
    // a merge commit the remote does not have
    let missing = "0123456789abcdef0123456789abcdef01234567";
    let task = fx.task(7, Some(&"a".repeat(40)), &fx.build_command());

    let err = fx.run(&api, &task, Some(missing)).unwrap_err();
    assert!(err.starts_with("부분 패치 실패: "), "{err}");
    assert!(units(&err) <= units("부분 패치 실패: ") + 300, "{err}");
    assert!(fx.builds().is_empty());
    fx.assert_cleaned(7);
    assert!(!fx.task_dir(7).exists());
}
