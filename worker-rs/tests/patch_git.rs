//! Partial patch git plumbing: `fetch_patch_commits`, `parents`, `diff_name_status` and the
//! commit-pinned worktrees, against local bare repositories reached through `file://` (so the
//! shallow fetches really are shallow). Never a real remote.

mod common;

use common::TempDir;
use common::git::{Remote, git};
use netis_worker_rs::repo::{GitCache, RepoRef};
use netis_worker_rs::worktree::{PatchKind, Worktrees};
use std::path::Path;
use std::time::Duration;

fn cache(repos: &Path) -> GitCache {
    GitCache {
        repos_dir: repos.to_path_buf(),
        github_pat: None,
        gitlab_token: None,
        lock_wait: Duration::from_secs(10),
        lock_poll: Duration::from_millis(20),
        git_timeout: Duration::from_secs(60),
    }
}

fn file_url(path: &Path) -> String {
    let p = path.to_string_lossy().replace('\\', "/");
    if p.starts_with('/') {
        format!("file://{p}")
    } else {
        format!("file:///{p}")
    }
}

struct Merged {
    /// the first commit of `main` (first parent of the merge)
    before: String,
    /// the tip of the feature branch (second parent)
    feature: String,
    merge: String,
}

/// Merges a feature branch (adds `feat.txt`, changes `first.txt`) into `main` with a merge
/// commit and pushes `main`. The merge commit is the tip of `main` afterwards.
fn merge_feature(remote: &Remote) -> Merged {
    let w = &remote.work;
    let before = git(w, &["rev-parse", "HEAD"]);
    git(w, &["checkout", "-b", "feature"]);
    std::fs::write(w.join("feat.txt"), "feat").unwrap();
    std::fs::write(w.join("first.txt"), "changed").unwrap();
    git(w, &["add", "."]);
    git(w, &["commit", "-m", "feature"]);
    let feature = git(w, &["rev-parse", "HEAD"]);
    git(w, &["checkout", "main"]);
    git(w, &["merge", "--no-ff", "-m", "merge feature", "feature"]);
    git(w, &["push", "origin", "main"]);
    let merge = git(w, &["rev-parse", "HEAD"]);
    Merged {
        before,
        feature,
        merge,
    }
}

fn push_more(remote: &Remote, name: &str) -> String {
    let w = &remote.work;
    std::fs::write(w.join(name), name).unwrap();
    git(w, &["add", "."]);
    git(w, &["commit", "-m", name]);
    git(w, &["push", "origin", "main"]);
    git(w, &["rev-parse", "HEAD"])
}

struct Fixture {
    remote: Remote,
    repos: TempDir,
    wt_root: TempDir,
    r: RepoRef,
    c: GitCache,
    wt: Worktrees,
}

fn fixture() -> Fixture {
    let remote = Remote::new();
    let repos = TempDir::new("patch-repos");
    let wt_root = TempDir::new("patch-worktrees");
    let r = RepoRef::from_snapshot("acme/widgets", Some(&file_url(&remote.bare)));
    let c = cache(repos.path());
    let wt = Worktrees {
        root: wt_root.path().to_path_buf(),
    };
    Fixture {
        remote,
        repos,
        wt_root,
        r,
        c,
        wt,
    }
}

fn cat_file_ok(dir: &Path, sha: &str) -> bool {
    std::process::Command::new("git")
        .current_dir(dir)
        .args(["cat-file", "-e", &format!("{sha}^{{commit}}")])
        .status()
        .unwrap()
        .success()
}

#[test]
fn fetch_by_sha_without_touching_origin_refs() {
    let f = fixture();
    // an existing cache at the old tip; the merge arrives afterwards
    let old = f.c.ensure_fresh(&f.r, "main").unwrap();
    let remotes_before = git(
        &old.dir,
        &[
            "for-each-ref",
            "--format=%(refname) %(objectname)",
            "refs/remotes",
        ],
    );
    let m = merge_feature(&f.remote);

    let dir = f.c.fetch_patch_commits(&f.r, "main", &m.merge).unwrap();
    assert_eq!(dir, old.dir);
    assert!(cat_file_ok(&dir, &m.merge));
    assert!(cat_file_ok(&dir, &m.before));
    assert!(cat_file_ok(&dir, &m.feature));
    // origin refs and HEAD stay where they were
    assert_eq!(
        git(
            &dir,
            &[
                "for-each-ref",
                "--format=%(refname) %(objectname)",
                "refs/remotes"
            ]
        ),
        remotes_before
    );
    assert_eq!(git(&dir, &["rev-parse", "HEAD"]), old.commit_sha);
    // the sha fetch worked, so the branch namespace was not needed
    assert_eq!(git(&dir, &["for-each-ref", "refs/netis-refs"]), "");
    // the origin url is the plain one
    assert_eq!(git(&dir, &["remote", "get-url", "origin"]), f.r.git_url);
}

#[test]
fn fetch_clones_a_missing_cache() {
    let f = fixture();
    let m = merge_feature(&f.remote);
    let dir = f.c.fetch_patch_commits(&f.r, "main", &m.merge).unwrap();
    assert_eq!(dir, f.repos.path().join(f.r.local_key()));
    assert!(cat_file_ok(&dir, &m.merge));
    // an upper-case sha is accepted and lower-cased like Java
    let upper = m.merge.to_uppercase();
    let again = f.c.fetch_patch_commits(&f.r, "main", &upper).unwrap();
    assert_eq!(again, dir);
}

#[test]
fn fetch_falls_back_to_branch_depth() {
    let f = fixture();
    let old = f.c.ensure_fresh(&f.r, "main").unwrap();
    // protocol v0 + a server that only serves advertised tips: the merge commit stops being the
    // tip, so asking for it by sha is refused (v2 would serve any sha)
    git(&old.dir, &["config", "protocol.version", "0"]);
    git(
        &f.remote.bare,
        &["config", "uploadpack.allowReachableSHA1InWant", "false"],
    );
    git(
        &f.remote.bare,
        &["config", "uploadpack.allowAnySHA1InWant", "false"],
    );
    let m = merge_feature(&f.remote);
    push_more(&f.remote, "later.txt");

    let dir = f.c.fetch_patch_commits(&f.r, "main", &m.merge).unwrap();
    assert!(cat_file_ok(&dir, &m.merge));
    assert!(cat_file_ok(&dir, &m.before));
    // it came through the branch fetch into the namespace of its own
    assert!(
        git(&dir, &["for-each-ref", "refs/netis-refs"]).contains("refs/netis-refs/main"),
        "fallback ref missing"
    );
    assert_eq!(git(&dir, &["rev-parse", "HEAD"]), old.commit_sha);
    assert!(
        !git(&dir, &["for-each-ref", "refs/remotes"]).contains(&m.merge),
        "origin refs must not move"
    );
}

#[test]
fn missing_commit_fails_with_fixed_text() {
    let f = fixture();
    let ghost = "0123456789abcdef0123456789abcdef01234567";
    let err = f.c.fetch_patch_commits(&f.r, "main", ghost).unwrap_err();
    assert_eq!(err, "병합 커밋을 받지 못했습니다");
}

#[test]
fn rejects_short_sha_and_blank_branch() {
    let f = fixture();
    let sha = f.remote.head_sha();
    assert_eq!(
        f.c.fetch_patch_commits(&f.r, "main", &sha[..39])
            .unwrap_err(),
        "병합 커밋 정보가 올바르지 않습니다"
    );
    assert_eq!(
        f.c.fetch_patch_commits(&f.r, "main", "").unwrap_err(),
        "병합 커밋 정보가 올바르지 않습니다"
    );
    assert_eq!(
        f.c.fetch_patch_commits(&f.r, "  ", &sha).unwrap_err(),
        "기준 브랜치 정보가 없습니다"
    );
    // nothing was cloned for the rejected calls
    assert!(!f.repos.path().join(f.r.local_key()).exists());
}

#[test]
fn parents_of_merge_commit() {
    let f = fixture();
    let m = merge_feature(&f.remote);
    let dir = f.c.fetch_patch_commits(&f.r, "main", &m.merge).unwrap();
    assert_eq!(
        f.c.parents(&dir, &m.merge).unwrap(),
        vec![m.before.clone(), m.feature.clone()]
    );
    // the parents of a parent are cut off by the depth-2 fetch (a shallow boundary)
    assert!(f.c.parents(&dir, &m.feature).unwrap().is_empty());
    assert_eq!(
        f.c.parents(&dir, "abc").unwrap_err(),
        "커밋 정보가 올바르지 않습니다"
    );
    let ghost = "0123456789abcdef0123456789abcdef01234567";
    assert!(f.c.parents(&dir, ghost).is_err());
}

#[test]
fn diff_name_status_lines() {
    let f = fixture();
    let m = merge_feature(&f.remote);
    let dir = f.c.fetch_patch_commits(&f.r, "main", &m.merge).unwrap();
    assert_eq!(
        f.c.diff_name_status(&dir, &m.before, &m.merge).unwrap(),
        vec!["A\tfeat.txt".to_string(), "M\tfirst.txt".to_string()]
    );
    assert_eq!(
        f.c.diff_name_status(&dir, &m.merge, &m.merge).unwrap(),
        Vec::<String>::new()
    );
    assert_eq!(
        f.c.diff_name_status(&dir, "abc", &m.merge).unwrap_err(),
        "커밋 정보가 올바르지 않습니다"
    );
}

fn head_of(dir: &Path) -> String {
    git(dir, &["rev-parse", "HEAD"])
}

#[test]
fn create_at_commit_detached() {
    let f = fixture();
    let m = merge_feature(&f.remote);
    let repo = f.c.fetch_patch_commits(&f.r, "main", &m.merge).unwrap();
    let key = f.r.local_key();

    let after =
        f.wt.create_at_commit(&f.c, &repo, &key, PatchKind::After, 7, &m.merge)
            .unwrap();
    let before =
        f.wt.create_at_commit(&f.c, &repo, &key, PatchKind::Before, 7, &m.before)
            .unwrap();
    assert_eq!(after, f.wt.patch_dir(&key, PatchKind::After, 7));
    assert_eq!(before, f.wt.patch_dir(&key, PatchKind::Before, 7));
    assert_eq!(after, f.wt_root.path().join(&key).join("patch-after-7"));
    assert_eq!(before, f.wt_root.path().join(&key).join("patch-before-7"));
    assert_eq!(head_of(&after), m.merge);
    assert_eq!(head_of(&before), m.before);
    // detached: HEAD is not a branch
    assert_eq!(git(&after, &["rev-parse", "--abbrev-ref", "HEAD"]), "HEAD");
    assert!(after.join("feat.txt").exists());
    assert!(!before.join("feat.txt").exists());

    assert_eq!(
        f.wt.create_at_commit(&f.c, &repo, &key, PatchKind::After, 8, &m.merge[..10])
            .unwrap_err(),
        "커밋 정보가 올바르지 않습니다"
    );
}

#[test]
fn create_at_commit_replaces_leftover_dir() {
    let f = fixture();
    let m = merge_feature(&f.remote);
    let repo = f.c.fetch_patch_commits(&f.r, "main", &m.merge).unwrap();
    let key = f.r.local_key();

    // a plain leftover folder
    let dir = f.wt.patch_dir(&key, PatchKind::After, 9);
    std::fs::create_dir_all(&dir).unwrap();
    std::fs::write(dir.join("leftover.txt"), "x").unwrap();
    let made =
        f.wt.create_at_commit(&f.c, &repo, &key, PatchKind::After, 9, &m.merge)
            .unwrap();
    assert_eq!(made, dir);
    assert!(!dir.join("leftover.txt").exists());
    assert_eq!(head_of(&dir), m.merge);

    // an earlier worktree of the same name, at another commit
    std::fs::write(dir.join("scratch.txt"), "x").unwrap();
    f.wt.create_at_commit(&f.c, &repo, &key, PatchKind::After, 9, &m.before)
        .unwrap();
    assert_eq!(head_of(&dir), m.before);
    assert!(!dir.join("scratch.txt").exists());
}

#[test]
fn discard_patch_removes_dir() {
    let f = fixture();
    let m = merge_feature(&f.remote);
    let repo = f.c.fetch_patch_commits(&f.r, "main", &m.merge).unwrap();
    let key = f.r.local_key();
    let a =
        f.wt.create_at_commit(&f.c, &repo, &key, PatchKind::After, 11, &m.merge)
            .unwrap();
    let b =
        f.wt.create_at_commit(&f.c, &repo, &key, PatchKind::Before, 11, &m.before)
            .unwrap();
    f.wt.discard_patch(&f.c, &repo, &key, PatchKind::After, 11);
    assert!(!a.exists());
    assert!(b.exists(), "the other kind stays");
    f.wt.discard_patch(&f.c, &repo, &key, PatchKind::Before, 11);
    assert!(!b.exists());
    // git forgot both worktrees
    let listed = git(&repo, &["worktree", "list"]);
    assert!(
        !listed.contains("patch-after-") && !listed.contains("patch-before-"),
        "{listed}"
    );
    // discarding what is gone is fine
    f.wt.discard_patch(&f.c, &repo, &key, PatchKind::Before, 11);
}
