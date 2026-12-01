//! `GitCache::remote_branch_tip` (Java `GitOpsService.remoteBranchTip`) against local bare
//! repositories and an in-process fake HTTP server. Never a real remote.

mod common;

use common::TempDir;
use common::git::{Remote, git};
use common::http::FakeServer;
use netis_worker_rs::repo::{GitCache, RepoRef};
use std::time::Duration;

fn cache(root: &TempDir, github_pat: Option<&str>, gitlab_token: Option<&str>) -> GitCache {
    GitCache {
        repos_dir: root.path().join("repos"),
        github_pat: github_pat.map(str::to_string),
        gitlab_token: gitlab_token.map(str::to_string),
        lock_wait: Duration::from_secs(5),
        lock_poll: Duration::from_millis(10),
        git_timeout: Duration::from_secs(30),
    }
}

fn local_ref(remote: &Remote) -> RepoRef {
    RepoRef::from_snapshot("acme/widgets", Some(&remote.url()))
}

/// Answers every request 401 with a Basic challenge: git only sends credentials after one.
fn challenging_server() -> FakeServer {
    FakeServer::start_with_headers(|_r| {
        (
            401,
            "denied".to_string(),
            vec![(
                "WWW-Authenticate".to_string(),
                "Basic realm=\"fake\"".to_string(),
            )],
        )
    })
}

fn http_ref(server: &FakeServer) -> RepoRef {
    let port = server.base_url.rsplit(':').next().unwrap();
    let url = format!("http://127.0.0.1:{port}/acme/widgets.git");
    RepoRef::from_snapshot("acme/widgets", Some(&url))
}

#[test]
fn remote_tip_reads_existing_branch() {
    let remote = Remote::new();
    let root = TempDir::new("tip");
    let want = remote.head_sha();
    assert_eq!(want.len(), 40);
    let got = cache(&root, None, None).remote_branch_tip(&local_ref(&remote), "main");
    assert_eq!(got.as_deref(), Some(want.as_str()));

    // a pushed branch with a slash, and a newer commit on it
    git(&remote.work, &["checkout", "-b", "netismaker/task-1-x"]);
    std::fs::write(remote.work.join("more.txt"), "more").unwrap();
    git(&remote.work, &["add", "."]);
    git(&remote.work, &["commit", "-m", "more"]);
    git(&remote.work, &["push", "origin", "netismaker/task-1-x"]);
    let branch_tip = git(&remote.work, &["rev-parse", "HEAD"]);
    assert_ne!(branch_tip, want);
    let got =
        cache(&root, None, None).remote_branch_tip(&local_ref(&remote), "netismaker/task-1-x");
    assert_eq!(got.as_deref(), Some(branch_tip.as_str()));
}

#[test]
fn remote_tip_none_for_missing_branch() {
    let remote = Remote::new();
    let root = TempDir::new("tip-missing");
    let c = cache(&root, None, None);
    assert_eq!(
        c.remote_branch_tip(&local_ref(&remote), "no-such-branch"),
        None
    );
    // an exact ref name: a prefix of an existing branch is not that branch
    assert_eq!(c.remote_branch_tip(&local_ref(&remote), "mai"), None);
    assert_eq!(c.remote_branch_tip(&local_ref(&remote), ""), None);
    assert_eq!(c.remote_branch_tip(&local_ref(&remote), "  "), None);
}

#[test]
fn remote_tip_none_when_the_remote_cannot_be_read() {
    let root = TempDir::new("tip-unreadable");
    let missing = root.path().join("nowhere.git");
    let r = RepoRef::from_snapshot("acme/widgets", Some(missing.to_str().unwrap()));
    assert_eq!(cache(&root, None, None).remote_branch_tip(&r, "main"), None);
}

#[test]
fn remote_tip_error_never_shows_token() {
    // The token travels in the URL; a failing remote must not leak it through the result (the
    // only value that leaves) and the failure goes nowhere but a masked log line (unit-tested in
    // repo.rs). The fake answers 401 to everything: git must fail fast, never prompt.
    const TOKEN: &str = "FakeGhPat-AbCdEfGh12";
    let server = challenging_server();
    let r = http_ref(&server);
    let root = TempDir::new("tip-401");
    let started = std::time::Instant::now();
    let got = cache(&root, None, Some(TOKEN)).remote_branch_tip(&r, "main");
    assert_eq!(got, None);
    assert!(
        started.elapsed() < Duration::from_secs(25),
        "git waited for a prompt?"
    );
    // the credentials went to the server (transport), and only there
    let sent_auth = server.requests().iter().any(|q| {
        q.header("Authorization")
            .is_some_and(|h| h.starts_with("Basic "))
    });
    assert!(sent_auth, "the token was not used for transport");
    assert!(!format!("{:?}", cache(&root, None, Some(TOKEN))).contains(TOKEN));
}

#[test]
fn remote_tip_without_token_does_not_prompt() {
    let server = challenging_server();
    let r = http_ref(&server);
    let root = TempDir::new("tip-noprompt");
    let started = std::time::Instant::now();
    assert_eq!(cache(&root, None, None).remote_branch_tip(&r, "main"), None);
    assert!(started.elapsed() < Duration::from_secs(25));
    assert!(
        server
            .requests()
            .iter()
            .all(|q| q.header("Authorization").is_none())
    );
}
