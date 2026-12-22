//! The `netis-jobs-check` binary: it lists what the cleanup jobs would delete and changes
//! nothing. Every run has a cleared environment aimed at temp folders, an in-process fake API
//! (and fake Cloudflare) and `fake-docker`; never the real ones.
#![cfg(feature = "test-bins")]

mod common;

use common::TempDir;
use common::http::{FakeServer, refused_base_url};
use common::tree::Tree;
use serde_json::{Value, json};
use std::collections::BTreeMap;
use std::path::{Path, PathBuf};
use std::process::Command;
use std::time::SystemTime;

const KEY: &str = "fake-api-key-0123456789";
const CF_TOKEN: &str = "fake-cf-token-0123456789";
const DRY: &str = "[점검 — 지우지 않음] ";
const DEPLOYED: &str = r#"[{"id":7,"status":"DEPLOYED"}]"#;
const HOST_5: &str = "task-5-test.apps.example.test";

/// Every name and byte, and every time, of a case folder.
type State = (
    BTreeMap<String, Option<Vec<u8>>>,
    BTreeMap<String, SystemTime>,
);

struct Run {
    code: i32,
    out: String,
    err: String,
}

/// One case: the folders, a home and the environment of the tool.
struct Case {
    tree: Tree,
    home: TempDir,
    env: BTreeMap<&'static str, String>,
}

fn text(p: PathBuf) -> String {
    p.to_string_lossy().into_owned()
}

impl Case {
    fn new(setup: Value, api_url: &str) -> Case {
        let tree = Tree::build(&json!({ "setup": setup }));
        let home = TempDir::new("jobs-check-home");
        let mut env = BTreeMap::from([
            ("USERPROFILE", text(home.path().to_path_buf())),
            ("HOME", text(home.path().to_path_buf())),
            ("WORKTREE_ROOT", text(tree.path("worktrees"))),
            ("REPOS_DIR", text(tree.path("repos"))),
            ("API_BASE_URL", api_url.to_string()),
            ("WORKER_API_KEY", KEY.to_string()),
        ]);
        if let Ok(root) = std::env::var("SystemRoot") {
            env.insert("SystemRoot", root);
        }
        Case { tree, home, env }
    }

    /// A case for the `docker` command: `fake-docker` answering `script`.
    fn docker(script: Value, api_url: &str) -> Case {
        let mut c = Case::new(json!([]), api_url);
        let record = text(c.home.path().join("docker.jsonl"));
        c.env
            .insert("DOCKER_BIN", env!("CARGO_BIN_EXE_fake-docker").to_string());
        c.env.insert("FAKE_DOCKER_SCRIPT", script.to_string());
        c.env.insert("FAKE_DOCKER_RECORD", record);
        c
    }

    fn with_dns(mut self, cloudflare: &str) -> Case {
        for (k, v) in [
            ("DEPLOY_PUBLIC_ACCESS_ENABLED", "true"),
            ("DEPLOY_PUBLIC_DNS_PROVIDER", "cloudflare"),
            ("DEPLOY_PUBLIC_SLUG_SUFFIX", "-test"),
            ("DEPLOY_PUBLIC_BASE_DOMAIN", "apps.example.test"),
            ("CLOUDFLARE_ZONE_ID", "zone-1"),
            ("CLOUDFLARE_TUNNEL_ID", "tunnel-1"),
            ("CLOUDFLARE_API_TOKEN", CF_TOKEN),
            ("CLOUDFLARE_API_BASE", cloudflare),
            ("DEPLOY_DNS_OWNER_ID", "owner-1"),
        ] {
            self.env.insert(k, v.to_string());
        }
        self
    }

    fn run(&self, args: &[&str]) -> Run {
        let out = Command::new(env!("CARGO_BIN_EXE_netis-jobs-check"))
            .args(args)
            .env_clear()
            .envs(&self.env)
            .current_dir(self.home.path())
            .output()
            .expect("run netis-jobs-check");
        let run = Run {
            code: out.status.code().expect("exit code"),
            out: String::from_utf8(out.stdout).expect("utf-8 stdout"),
            err: String::from_utf8(out.stderr).expect("utf-8 stderr"),
        };
        for secret in [KEY, CF_TOKEN, "s3cretpass"] {
            assert!(!run.out.contains(secret), "stdout: {}", run.out);
            assert!(!run.err.contains(secret), "stderr: {}", run.err);
        }
        run
    }

    /// The verdict lines (`<VERDICT>  <what>`), `what` relative to the case folder with `/`.
    fn items(&self, run: &Run) -> Vec<String> {
        let root = self.tree.root.to_string_lossy().replace('\\', "/");
        run.out
            .lines()
            .filter(|l| {
                l.split_once("  ").is_some_and(|(v, _)| {
                    !v.is_empty() && v.bytes().all(|b| b.is_ascii_uppercase() || b == b'_')
                })
            })
            .map(|l| l.replace('\\', "/").replace(&format!("{root}/"), ""))
            .collect()
    }

    /// Every name, byte and time of the case folder.
    fn state(&self) -> State {
        (self.tree.snapshot(""), self.tree.mtimes())
    }

    /// The home holds nothing but what `fake-docker` recorded.
    fn assert_home_untouched(&self) {
        let names: Vec<String> = std::fs::read_dir(self.home.path())
            .unwrap()
            .map(|e| e.unwrap().file_name().to_string_lossy().into_owned())
            .filter(|n| !n.starts_with("docker.jsonl"))
            .collect();
        assert_eq!(names, Vec::<String>::new());
    }

    fn docker_calls(&self) -> Vec<Vec<String>> {
        std::fs::read_to_string(self.home.path().join("docker.jsonl"))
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

fn api(status: u16, body: &str) -> FakeServer {
    let body = body.to_string();
    FakeServer::start(move |_| (status, body.clone()))
}

fn requests(server: &FakeServer) -> Vec<(String, String)> {
    server
        .requests()
        .into_iter()
        .map(|r| (r.method, r.url))
        .collect()
}

fn cloudflare() -> FakeServer {
    api(
        200,
        &json!({ "success": true, "result": [
            { "id": "r1", "name": HOST_5, "comment": "netis-maker:owner-1" },
        ]})
        .to_string(),
    )
}

/// `task-1` old, `task-2` old and in progress, `task-3` new.
fn worktree_setup() -> Value {
    json!([
        { "op": "file", "path": "worktrees/acme/widgets/task-1/a.txt", "text": "a" },
        { "op": "file", "path": "worktrees/acme/widgets/task-2/a.txt", "text": "b" },
        { "op": "file", "path": "worktrees/acme/widgets/task-3/a.txt", "text": "c" },
        { "op": "ageTree", "path": "worktrees/acme/widgets/task-1", "days": 30 },
        { "op": "ageTree", "path": "worktrees/acme/widgets/task-2", "days": 30 },
    ])
}

/// `acme/old` unused for long, `acme/new` just used, one folder left in the trash.
fn repo_setup() -> Value {
    json!([
        { "op": "file", "path": "repos/acme/old/.git/HEAD", "text": "ref" },
        { "op": "file", "path": "repos/acme/old.lock", "text": "" },
        { "op": "file", "path": "repos/acme/new/.git/HEAD", "text": "ref" },
        { "op": "file", "path": "repos/acme/new.lock", "text": "" },
        { "op": "file", "path": "repos/.trash/acme+gone-1/a.txt", "text": "a" },
        { "op": "ageTree", "path": "repos/acme/old", "days": 90 },
    ])
}

/// Container 5 stopped long ago (unprotected), 7 stopped but protected. The newest image of
/// task 5 (`aaa`) stays (keep 1).
fn docker_script() -> Value {
    json!({
        "ps": [{ "stdout": "netis-task-5|exited|netis-task-5:aaa\nnetis-task-7|exited|netis-task-7:bbb\n" }],
        "images": [{ "stdout": "netis-task-5:aaa|1\nnetis-task-7:bbb|2\nnetis-task-5:old|3\n" }],
        "inspect": [{ "byArg": {
            "{{.Created}} netis-task-5": { "stdout": "2026-01-01T02:00:00Z|2026-01-01T01:00:00Z\n" },
            "{{.Created}} netis-task-7": { "stdout": "2026-01-01T02:00:00Z|2026-01-01T01:00:00Z\n" },
            "{{.State.Restarting}} netis-task-5": { "stdout": "false|false\n" },
        }}],
    })
}

#[test]
fn worktrees_lists_verdicts_and_deletes_nothing() {
    let server = api(200, r#"[{"id":2,"status":"IMPLEMENTING"}]"#);
    let case = Case::new(worktree_setup(), &server.base_url);
    let before = case.state();

    let run = case.run(&["worktrees"]);

    assert_eq!(run.code, 0, "{}{}", run.out, run.err);
    assert_eq!(run.err, "");
    assert_eq!(
        case.items(&run),
        [
            "REMOVED  worktrees/acme/widgets/task-1",
            "ACTIVE  worktrees/acme/widgets/task-2",
            "TOO_NEW  worktrees/acme/widgets/task-3",
        ]
    );
    let last = run.out.lines().last().unwrap();
    assert!(
        last.starts_with(&format!("{DRY}worktree 정리 완료 (7일 기준, ")),
        "{last}"
    );
    assert!(last.contains("삭제 1 / 진행 중 1 / 기간 미달 1"), "{last}");
    assert_eq!(
        requests(&server),
        [(
            "GET".to_string(),
            "/worker/active-worktree-tasks".to_string()
        )]
    );
    assert_eq!(case.state(), before);
    case.assert_home_untouched();
    println!("{}", run.out);
    case.tree.finish();
}

#[test]
fn repos_creates_no_file() {
    let server = api(200, "[]");
    let case = Case::new(repo_setup(), &server.base_url);
    let before = case.state();

    let run = case.run(&["repos"]);

    assert_eq!(run.code, 0, "{}{}", run.out, run.err);
    assert_eq!(run.err, "");
    assert_eq!(
        case.items(&run),
        [
            "RECENT  acme/new",
            "DELETED  acme/old",
            "DELETED  .trash/acme+gone-1",
        ]
    );
    let last = run.out.lines().last().unwrap();
    assert!(
        last.starts_with(&format!("{DRY}레포 캐시 정리 완료 (30일 미사용 기준, ")),
        "{last}"
    );
    assert!(last.contains("검사 2 · 삭제 1"), "{last}");
    // no job lock, no new .trash, nothing moved
    assert_eq!(case.state(), before);
    assert_eq!(requests(&server), []);
    case.assert_home_untouched();
    println!("{}", run.out);
    case.tree.finish();
}

#[test]
fn repos_without_a_trash_folder_does_not_make_one() {
    let server = api(200, "[]");
    let case = Case::new(
        json!([
            { "op": "file", "path": "repos/acme/old/.git/HEAD", "text": "ref" },
            { "op": "file", "path": "repos/acme/old.lock", "text": "" },
            { "op": "ageTree", "path": "repos/acme/old", "days": 90 },
        ]),
        &server.base_url,
    );
    let before = case.state();
    let run = case.run(&["repos"]);
    assert_eq!(run.code, 0, "{}{}", run.out, run.err);
    assert_eq!(case.items(&run), ["DELETED  acme/old"]);
    assert_eq!(case.state(), before);
    assert!(!case.tree.path("repos/.trash").exists());
    case.tree.finish();
}

#[test]
fn a_cache_whose_times_cannot_be_told_exits_2() {
    // marked as ours, but `.git` holds none of the files whose time says when it was used
    let server = api(200, "[]");
    let case = Case::new(
        json!([
            { "op": "dir", "path": "repos/acme/bare/.git" },
            { "op": "file", "path": "repos/acme/bare.lock", "text": "" },
        ]),
        &server.base_url,
    );
    let run = case.run(&["repos"]);
    assert_eq!(run.code, 2, "{}{}", run.out, run.err);
    assert_eq!(case.items(&run), ["UNKNOWN  acme/bare"]);
    assert!(run.err.contains("acme/bare"), "{}", run.err);
    case.tree.finish();
}

#[test]
fn a_folder_that_is_not_a_cache_is_no_problem() {
    let server = api(200, "[]");
    let case = Case::new(
        json!([{ "op": "file", "path": "repos/acme/other/.git/HEAD", "text": "ref" }]),
        &server.base_url,
    );
    let run = case.run(&["repos"]);
    assert_eq!(run.code, 0, "{}{}", run.out, run.err);
    assert_eq!(run.err, "");
    let items = case.items(&run);
    assert_eq!(items.len(), 1);
    assert!(items[0].starts_with("UNKNOWN  acme/other ("), "{items:?}");
    case.tree.finish();
}

#[test]
fn a_holder_that_cannot_be_read_exits_2() {
    let server = api(200, "[]");
    let case = Case::new(
        json!([
            { "op": "file", "path": "repos/acme/held/.git/HEAD", "text": "ref" },
            { "op": "dir", "path": "repos/acme/held/.git/worktrees/task-1" },
            { "op": "file", "path": "repos/acme/held.lock", "text": "" },
            { "op": "ageTree", "path": "repos/acme/held", "days": 90 },
        ]),
        &server.base_url,
    );
    let run = case.run(&["repos"]);
    assert_eq!(run.code, 2, "{}{}", run.out, run.err);
    assert_eq!(case.items(&run), ["WORKTREE  acme/held"]);
    assert!(run.err.contains("gitdir 읽기 실패"), "{}", run.err);
    case.tree.finish();
}

#[test]
fn an_unknown_worktree_exits_2() {
    // a reference worktree whose `.git` file cannot be read as text
    let server = api(200, "[]");
    let case = Case::new(
        json!([{ "op": "file", "path": "worktrees/_refs/task-1/1/.git", "text": "" }]),
        &server.base_url,
    );
    let dir = case.tree.path("worktrees/_refs/task-1/1");
    std::fs::write(dir.join(".git"), [0xff, 0xfe]).unwrap();
    common::tree::age_tree(&dir, 30);
    let run = case.run(&["worktrees"]);
    assert_eq!(run.code, 2, "{}{}", run.out, run.err);
    assert_eq!(case.items(&run), ["UNKNOWN  worktrees/_refs/task-1/1"]);
    assert!(run.err.contains("읽지 못함"), "{}", run.err);
    case.tree.finish();
}

#[test]
fn docker_only_reads() {
    let server = api(200, DEPLOYED);
    let cf = cloudflare();
    let case = Case::docker(docker_script(), &server.base_url).with_dns(&cf.base_url);
    let before = case.state();

    let run = case.run(&["docker"]);

    assert_eq!(run.code, 0, "{}{}", run.out, run.err);
    assert_eq!(run.err, "");
    assert_eq!(case.state(), before);
    assert_eq!(
        case.items(&run),
        [
            "REMOVED  netis-task-5".to_string(),
            "REMOVED  netis-task-5:old".to_string(),
            format!("REMOVED  {HOST_5}"),
        ]
    );
    assert!(
        run.out
            .contains(&format!("{DRY}GC: 컨테이너 1개, 이미지 1개 제거\n")),
        "{}",
        run.out
    );
    assert!(
        run.out
            .contains(&format!("{DRY}GC: 공개 주소 DNS 레코드 1개 제거\n")),
        "{}",
        run.out
    );
    let calls = case.docker_calls();
    let mut subs: Vec<&str> = calls.iter().map(|c| c[0].as_str()).collect();
    subs.sort_unstable();
    subs.dedup();
    assert_eq!(subs, ["images", "inspect", "ps"]);
    assert_eq!(
        requests(&server),
        [("GET".to_string(), "/worker/deployed-tasks".to_string())]
    );
    let cf_requests = cf.requests();
    assert!(!cf_requests.is_empty());
    assert!(
        cf_requests.iter().all(|r| r.method == "GET"),
        "{cf_requests:?}"
    );
    assert!(
        cf_requests[0]
            .url
            .ends_with("comment.exact=netis-maker%3Aowner-1")
    );
    case.assert_home_untouched();
    println!("{}", run.out);
    case.tree.finish();
}

#[test]
fn docker_without_dns_says_so() {
    let server = api(200, DEPLOYED);
    let case = Case::docker(docker_script(), &server.base_url);
    let run = case.run(&["docker"]);
    assert_eq!(run.code, 0, "{}{}", run.out, run.err);
    assert!(run.out.contains("DNS: 설정 없음"), "{}", run.out);
    assert!(!run.out.contains("DNS 레코드"), "{}", run.out);
    case.tree.finish();
}

#[test]
fn a_failed_dns_listing_is_not_zero_records() {
    let server = api(200, DEPLOYED);
    let cf = api(
        500,
        r#"{"success":false,"errors":[{"code":1,"message":"boom"}]}"#,
    );
    let case = Case::docker(docker_script(), &server.base_url).with_dns(&cf.base_url);
    let run = case.run(&["docker"]);
    assert_eq!(run.code, 2, "{}{}", run.out, run.err);
    assert!(
        run.err
            .contains("DNS: 조회 실패 — 지울 레코드를 알 수 없음"),
        "{}",
        run.err
    );
    assert!(!run.out.contains("DNS 레코드"), "{}", run.out);
    // the containers and images are still shown
    assert_eq!(case.items(&run)[0], "REMOVED  netis-task-5");
    case.tree.finish();
}

#[test]
fn an_unreadable_container_is_named_and_exits_2() {
    let server = api(200, "[]");
    let cf = cloudflare();
    let script = json!({
        "ps": [{ "stdout": "netis-task-5|exited|netis-task-5:aaa\n" }],
        "inspect": [{ "exit": 1, "stderr": "cannot connect" }],
    });
    let case = Case::docker(script, &server.base_url).with_dns(&cf.base_url);
    let run = case.run(&["docker"]);
    assert_eq!(run.code, 2, "{}{}", run.out, run.err);
    assert_eq!(
        case.items(&run),
        [
            "UNKNOWN  netis-task-5".to_string(),
            format!("UNKNOWN  {HOST_5}"),
        ]
    );
    assert!(run.err.contains("netis-task-5"), "{}", run.err);
    assert!(run.err.contains(HOST_5), "{}", run.err);
    case.tree.finish();
}

#[test]
fn a_failed_docker_listing_exits_2() {
    for sub in ["ps", "images"] {
        let server = api(200, "[]");
        let case = Case::docker(
            json!({ sub: [{ "exit": 1, "stderr": "cannot connect" }] }),
            &server.base_url,
        );
        let run = case.run(&["docker"]);
        assert_eq!(run.code, 2, "{}{}", run.out, run.err);
        assert!(run.err.contains(&format!("docker {sub}")), "{}", run.err);
        assert!(!run.out.contains(DRY), "{}", run.out);
        case.tree.finish();
    }
}

#[test]
fn a_missing_dns_owner_exits_2_before_anything_is_asked() {
    let server = api(200, DEPLOYED);
    let cf = cloudflare();
    let mut case = Case::docker(docker_script(), &server.base_url).with_dns(&cf.base_url);
    case.env.remove("DEPLOY_DNS_OWNER_ID");
    let run = case.run(&["docker"]);
    assert_eq!(run.code, 2, "{}{}", run.out, run.err);
    assert!(run.err.contains("DEPLOY_DNS_OWNER_ID"), "{}", run.err);
    assert!(cf.requests().is_empty());
    assert_eq!(case.docker_calls(), Vec::<Vec<String>>::new());
    case.tree.finish();
}

#[test]
fn a_failed_protected_list_exits_2() {
    for (command, path, setup) in [
        (
            "worktrees",
            "/worker/active-worktree-tasks",
            worktree_setup(),
        ),
        ("docker", "/worker/deployed-tasks", json!([])),
    ] {
        // an error, and an answer that is not a list
        for (status, body) in [(500, "down"), (200, "")] {
            let server = api(status, body);
            let mut case = Case::new(setup.clone(), &server.base_url);
            case.env
                .insert("DOCKER_BIN", env!("CARGO_BIN_EXE_fake-docker").to_string());
            let record = text(case.home.path().join("docker.jsonl"));
            case.env.insert("FAKE_DOCKER_RECORD", record);
            let run = case.run(&[command]);
            assert_eq!(run.code, 2, "{command}: {}{}", run.out, run.err);
            assert!(run.err.contains("목록 조회 실패"), "{}", run.err);
            assert_eq!(case.items(&run), Vec::<String>::new());
            assert!(!run.out.contains(DRY), "{}", run.out);
            assert_eq!(case.docker_calls(), Vec::<Vec<String>>::new());
            assert_eq!(requests(&server), [("GET".to_string(), path.to_string())]);
            case.tree.finish();
        }
    }
}

#[test]
fn a_switched_off_job_exits_2_with_the_reason() {
    for (command, key, value) in [
        ("worktrees", "WORKTREE_CLEANUP_ENABLED", "false"),
        ("worktrees", "WORKTREE_CLEANUP_CRON", "-"),
        ("repos", "REPO_CACHE_CLEANUP_ENABLED", "false"),
        ("docker", "DEPLOY_GC_ENABLED", "false"),
    ] {
        let server = api(200, "[]");
        let mut case = Case::new(worktree_setup(), &server.base_url);
        case.env.insert(key, value.to_string());
        let run = case.run(&[command]);
        assert_eq!(run.code, 2, "{command}: {}{}", run.out, run.err);
        assert!(run.err.contains(&format!("{key}={value}")), "{}", run.err);
        assert_eq!(requests(&server), []);
        case.tree.finish();
    }
}

#[test]
fn a_refused_folder_and_a_missing_setting_exit_2() {
    let server = api(200, "[]");
    let mut case = Case::new(json!([]), &server.base_url);
    case.env
        .insert("REPOS_DIR", text(case.home.path().to_path_buf()));
    let run = case.run(&["repos"]);
    assert_eq!(run.code, 2, "{}{}", run.out, run.err);
    assert!(run.err.contains("repos-dir"), "{}", run.err);
    assert!(!run.out.contains(DRY), "{}", run.out);
    for key in ["API_BASE_URL", "WORKER_API_KEY"] {
        let mut case = Case::new(json!([]), &server.base_url);
        case.env.remove(key);
        let run = case.run(&["repos"]);
        assert_eq!(run.code, 2, "{key}");
        assert!(run.err.contains(key), "{}", run.err);
        case.tree.finish();
    }
    case.tree.finish();
}

#[test]
fn an_absent_folder_is_not_counted_as_nothing() {
    let server = api(200, "[]");
    for (command, key) in [("worktrees", "WORKTREE_ROOT"), ("repos", "REPOS_DIR")] {
        let mut case = Case::new(json!([]), &server.base_url);
        case.env.insert(key, text(case.tree.path("no-such-folder")));
        let run = case.run(&[command]);
        assert_eq!(run.code, 2, "{}{}", run.out, run.err);
        assert!(
            run.err.contains("폴더가 없어 검사한 것이 없음"),
            "{}",
            run.err
        );
        assert!(!run.out.contains(DRY), "{}", run.out);
        assert!(!case.tree.path("no-such-folder").exists());

        case.env.insert(key, text(case.tree.path("a-file")));
        std::fs::write(case.tree.path("a-file"), "x").unwrap();
        let run = case.run(&[command]);
        assert_eq!(run.code, 2, "{}{}", run.out, run.err);
        assert!(run.err.contains("폴더가 아님"), "{}", run.err);
        assert!(!run.out.contains(DRY), "{}", run.out);
        case.tree.finish();
    }
}

/// A repo with a worktree `task-1`, locked with `git worktree lock` when `lock`.
fn git_worktree_setup(lock: bool) -> Value {
    let dir = "worktrees/acme/widgets/task-1";
    let mut steps = vec![
        json!({ "op": "repo", "path": "repos/acme/widgets" }),
        json!({ "op": "worktree", "repo": "repos/acme/widgets", "path": dir }),
    ];
    if lock {
        steps.push(json!({ "op": "gitlock", "repo": "repos/acme/widgets", "path": dir }));
    }
    steps.push(json!({ "op": "ageTree", "path": dir, "days": 30 }));
    Value::Array(steps)
}

#[test]
fn a_locked_worktree_is_no_problem() {
    let server = api(200, "[]");
    let case = Case::new(git_worktree_setup(true), &server.base_url);
    let run = case.run(&["worktrees"]);
    assert_eq!(run.code, 0, "{}{}", run.out, run.err);
    assert_eq!(run.err, "");
    assert_eq!(
        case.items(&run),
        ["GIT_LOCKED  worktrees/acme/widgets/task-1"]
    );
    case.tree.finish();
}

#[test]
fn a_lock_that_cannot_be_told_is_not_reported_as_somebodys_lock() {
    let server = api(200, "[]");
    for (git, reason) in [
        (Some(&b"junk"[..]), "gitdir: 줄이 없음"),
        (Some(&[0xff, 0xfe][..]), ".git을 읽을 수 없음"),
        (None, ".git을 읽을 수 없음"),
    ] {
        let case = Case::new(
            json!([{ "op": "dir", "path": "worktrees/acme/widgets/task-1" }]),
            &server.base_url,
        );
        let dir = case.tree.path("worktrees/acme/widgets/task-1");
        match git {
            Some(bytes) => std::fs::write(dir.join(".git"), bytes).unwrap(),
            None => std::fs::create_dir(dir.join(".git")).unwrap(),
        }
        common::tree::age_tree(&dir, 30);
        let run = case.run(&["worktrees"]);
        assert_eq!(run.code, 2, "{reason}: {}{}", run.out, run.err);
        assert_eq!(
            case.items(&run),
            ["GIT_LOCKED  worktrees/acme/widgets/task-1"]
        );
        let err = run.err.replace('\\', "/");
        assert!(err.contains("잠금 여부를 확인하지 못함"), "{err}");
        assert!(err.contains("worktrees/acme/widgets/task-1"), "{err}");
        assert!(err.contains(reason), "{reason}: {err}");
        case.tree.finish();
    }
}

#[test]
fn docker_says_what_it_looks_at_and_what_it_cannot_predict() {
    let server = api(200, DEPLOYED);
    let cf = cloudflare();
    let mut case = Case::docker(docker_script(), &server.base_url).with_dns(&cf.base_url);
    case.env.insert(
        "DOCKER_HOST",
        "ssh://someone@deploy.example.test".to_string(),
    );
    case.env
        .insert("DEPLOY_PUBLIC_HOST", "deploy.example.test".to_string());
    let run = case.run(&["docker"]);
    assert_eq!(run.code, 0, "{}{}", run.out, run.err);
    let first_item = run.out.find("REMOVED  ").expect("an item");
    for said in [
        format!("API: {}", server.base_url),
        "docker 데몬: 원격 ssh://deploy.example.test".to_string(),
        "공개 호스트: deploy.example.test".to_string(),
        "기준 도메인: apps.example.test".to_string(),
        "DNS 소유자: owner-1".to_string(),
    ] {
        let at = run
            .out
            .find(&said)
            .unwrap_or_else(|| panic!("{said}: {}", run.out));
        assert!(at < first_item, "{said}: {}", run.out);
    }
    assert!(!run.out.contains("someone"), "{}", run.out);
    let last = run.out.lines().last().unwrap();
    assert!(
        last.contains("다시 확인") && last.contains("dangling"),
        "{last}"
    );
    case.tree.finish();
}

/// Makes `dir` unlistable until dropped.
struct Unlistable(PathBuf);

impl Unlistable {
    fn new(dir: &Path) -> Unlistable {
        set_listable(dir, false);
        // made before the assert, so that a failure restores the folder too
        let guard = Unlistable(dir.to_path_buf());
        assert!(
            std::fs::read_dir(dir).is_err(),
            "still listable: {}",
            dir.display()
        );
        guard
    }
}

impl Drop for Unlistable {
    fn drop(&mut self) {
        set_listable(&self.0, true);
    }
}

#[cfg(windows)]
fn set_listable(dir: &Path, on: bool) {
    // "Everyone" by SID, so the name of the account never matters: deny "list folder" only
    let change: &[&str] = if on {
        &["/remove:d", "*S-1-1-0"]
    } else {
        &["/deny", "*S-1-1-0:(RD)"]
    };
    let out = Command::new("icacls")
        .arg(dir)
        .args(change)
        .output()
        .expect("run icacls");
    assert!(out.status.success(), "icacls failed");
}

#[cfg(unix)]
fn set_listable(dir: &Path, on: bool) {
    use std::os::unix::fs::PermissionsExt;
    let mode = if on { 0o755 } else { 0o000 };
    std::fs::set_permissions(dir, std::fs::Permissions::from_mode(mode)).unwrap();
}

#[test]
fn an_unlistable_folder_is_named_and_exits_2() {
    let server = api(200, "[]");
    for (command, setup, closed) in [
        ("worktrees", worktree_setup(), "worktrees/acme"),
        ("worktrees", worktree_setup(), "worktrees/acme/widgets"),
        ("repos", repo_setup(), "repos/acme"),
        ("repos", repo_setup(), "repos/.trash"),
    ] {
        let case = Case::new(setup, &server.base_url);
        let run = {
            let _closed = Unlistable::new(&case.tree.path(closed));
            case.run(&[command])
        };
        assert_eq!(run.code, 2, "{closed}: {}{}", run.out, run.err);
        let err = run.err.replace('\\', "/");
        assert!(err.contains(closed), "{closed}: {err}");
        case.tree.finish();
    }
}

#[test]
fn the_api_key_is_never_printed() {
    // `run` fails the test on any secret in either stream
    let echo = api(500, &format!("bad key {KEY}"));
    let cf = api(
        500,
        &json!({ "success": false, "errors": [{ "code": 1, "message": CF_TOKEN }] }).to_string(),
    );
    let case = Case::new(json!([]), &echo.base_url);
    let run = case.run(&["worktrees"]);
    assert_eq!(run.code, 2);
    assert!(run.err.contains("bad key ***"), "{}", run.err);
    case.tree.finish();

    let server = api(200, DEPLOYED);
    let case = Case::docker(docker_script(), &server.base_url).with_dns(&cf.base_url);
    let run = case.run(&["docker"]);
    assert_eq!(run.code, 2);
    assert!(run.err.contains("***"), "{}", run.err);
    case.tree.finish();

    // the address is printed, so the password has a place where it could have leaked
    let refused = refused_base_url();
    let with_password = refused.replace("http://", "http://user:s3cretpass@");
    let case = Case::docker(docker_script(), &with_password);
    let run = case.run(&["docker"]);
    assert_eq!(run.code, 2);
    let host = refused.trim_start_matches("http://");
    assert!(run.out.contains(host), "{}", run.out);
    case.tree.finish();
}

#[test]
fn usage_text_and_bad_arguments() {
    let case = Case::new(json!([]), "http://127.0.0.1:1");
    for help in ["-h", "--help"] {
        let run = case.run(&[help]);
        assert_eq!(run.code, 0);
        for word in ["worktrees|repos|docker", "GET", "ps·images·inspect"] {
            assert!(run.out.contains(word), "{}", run.out);
        }
    }
    for args in [&[][..], &["all"][..], &["repos", "docker"][..]] {
        let run = case.run(args);
        assert_eq!(run.code, 2, "{args:?}");
        assert!(run.err.contains("usage: netis-jobs-check"), "{}", run.err);
    }
    case.tree.finish();
}
