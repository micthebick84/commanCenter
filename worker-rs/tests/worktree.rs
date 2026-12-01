//! `fetch_only` and deploy worktrees against local bare repositories.

mod common;

use common::TempDir;
use common::git::{Remote, git};
use netis_worker_rs::repo::{GitCache, RepoRef};
use netis_worker_rs::worktree::{Worktrees, remove_dir_no_follow};
use std::fs::File;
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

/// Pushes a new branch `name` with one commit and returns its sha.
fn push_branch(remote: &Remote, name: &str) -> String {
    git(&remote.work, &["checkout", "-b", name]);
    std::fs::write(remote.work.join(format!("{name}.txt")), name).unwrap();
    git(&remote.work, &["add", "."]);
    git(&remote.work, &["commit", "-m", name]);
    git(&remote.work, &["push", "origin", name]);
    let sha = git(&remote.work, &["rev-parse", "HEAD"]);
    git(&remote.work, &["checkout", "main"]);
    sha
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
    let repos = TempDir::new("repos");
    let wt_root = TempDir::new("worktrees");
    let r = RepoRef::from_snapshot("acme/widgets", Some(&remote.url()));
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

#[test]
fn fetch_only_gets_branch_without_moving_checkout() {
    let f = fixture();
    let before = f.c.ensure_fresh(&f.r, "main").unwrap();
    let feature = push_branch(&f.remote, "feature");
    let got = f.c.fetch_only(&f.r, "feature").unwrap();
    assert_eq!(got.commit_sha, before.commit_sha, "checkout must not move");
    assert_eq!(git(&got.dir, &["rev-parse", "origin/feature"]), feature);
    assert!(!got.dir.join("feature.txt").exists());
}

#[test]
fn fetch_only_clones_when_cache_missing() {
    let f = fixture();
    let got = f.c.fetch_only(&f.r, "main").unwrap();
    assert_eq!(got.commit_sha, f.remote.head_sha());
    assert!(got.dir.join(".git").exists());
}

#[test]
fn origin_has_no_credentials_after_fetch_only() {
    let mut f = fixture();
    f.c.gitlab_token = Some("tok-123".into());
    let got = f.c.fetch_only(&f.r, "main").unwrap();
    git(
        &got.dir,
        &[
            "remote",
            "set-url",
            "origin",
            "https://oauth2:tok-123@git.example.test/acme/widgets.git",
        ],
    );
    push_branch(&f.remote, "feature");
    f.c.fetch_only(&f.r, "feature").unwrap();
    let config = std::fs::read_to_string(got.dir.join(".git").join("config")).unwrap();
    assert!(!config.contains("oauth2:"), "{config}");
    assert!(!config.contains("tok-123"), "{config}");
}

#[test]
fn create_for_deploy_checks_out_head_branch_tip() {
    let f = fixture();
    let feature = push_branch(&f.remote, "feature");
    let checked = f.c.fetch_only(&f.r, "feature").unwrap();
    let dir =
        f.wt.create_for_deploy(&f.c, &checked.dir, &f.r.local_key(), "feature", 7)
            .unwrap();
    assert_eq!(
        dir,
        f.wt_root
            .path()
            .join("_gitlab")
            .join("acme+widgets")
            .join("deploy-7")
    );
    assert_eq!(git(&dir, &["rev-parse", "HEAD"]), feature);
    assert!(dir.join("feature.txt").exists());
}

#[test]
fn create_replaces_existing_dir() {
    let f = fixture();
    push_branch(&f.remote, "feature");
    let checked = f.c.fetch_only(&f.r, "feature").unwrap();
    let key = f.r.local_key();
    let dir =
        f.wt.create_for_deploy(&f.c, &checked.dir, &key, "feature", 8)
            .unwrap();
    std::fs::write(dir.join("stray.txt"), "x").unwrap();
    let again =
        f.wt.create_for_deploy(&f.c, &checked.dir, &key, "feature", 8)
            .unwrap();
    assert_eq!(dir, again);
    assert!(!again.join("stray.txt").exists());
    assert!(again.join("feature.txt").exists());
}

#[test]
fn discard_removes_worktree_and_prunes() {
    let f = fixture();
    push_branch(&f.remote, "feature");
    let checked = f.c.fetch_only(&f.r, "feature").unwrap();
    let key = f.r.local_key();
    let dir =
        f.wt.create_for_deploy(&f.c, &checked.dir, &key, "feature", 9)
            .unwrap();
    assert!(git(&checked.dir, &["worktree", "list"]).contains("deploy-9"));
    f.wt.discard_deploy(&f.c, &checked.dir, &key, 9);
    assert!(!dir.exists());
    assert!(!git(&checked.dir, &["worktree", "list"]).contains("deploy-9"));
}

/// Adds a detached worktree `<key>/<dir_name>` of origin/main and returns its folder.
fn add_kind(f: &Fixture, cache_dir: &Path, key: &str, dir_name: &str) -> std::path::PathBuf {
    let dir = f.wt_root.path().join(key).join(dir_name);
    std::fs::create_dir_all(dir.parent().unwrap()).unwrap();
    git(
        cache_dir,
        &[
            "worktree",
            "add",
            "--force",
            "--detach",
            &dir.to_string_lossy(),
            "origin/main",
        ],
    );
    dir
}

#[test]
fn discard_all_removes_every_kind_and_keeps_others() {
    let f = fixture();
    let checked = f.c.fetch_only(&f.r, "main").unwrap();
    let key = f.r.local_key();
    let c = &checked.dir;
    let mine = [
        "task-7",
        "deploy-7",
        "design-7",
        "patch-before-7",
        "patch-after-7",
    ];
    let others = [
        "task-70",
        "task-17",
        "deploy-70",
        "design-8",
        "patch-after-77",
        "notes-7",
    ];
    let mine_dirs: Vec<_> = mine.iter().map(|n| add_kind(&f, c, &key, n)).collect();
    let other_dirs: Vec<_> = others.iter().map(|n| add_kind(&f, c, &key, n)).collect();
    // the same folder name under another repo key is never looked at
    let foreign = add_kind(&f, c, "_gitlab/other+repo", "task-7");

    for b in [
        "netismaker/task-7",
        "netismaker/task-7-fix-login",
        "netismaker/task-7-fix-login-r2",
        "netismaker/task-70",
        "netismaker/task-70-x",
        "netismaker/task-17",
        "netismaker/task-7x",
        "other/task-7",
        "task-7",
    ] {
        git(c, &["branch", b, "origin/main"]);
    }

    f.wt.discard_all_with_branch_prefix(&f.c, c, &key, 7, "netismaker/");

    for d in &mine_dirs {
        assert!(!d.exists(), "{} must be gone", d.display());
    }
    for d in other_dirs.iter().chain([&foreign]) {
        assert!(d.exists(), "{} must stay", d.display());
    }
    let branches = git(c, &["branch", "--format=%(refname:short)"]);
    let branches: Vec<&str> = branches.lines().collect();
    for gone in [
        "netismaker/task-7",
        "netismaker/task-7-fix-login",
        "netismaker/task-7-fix-login-r2",
    ] {
        assert!(!branches.contains(&gone), "{gone} must go: {branches:?}");
    }
    for kept in [
        "netismaker/task-70",
        "netismaker/task-70-x",
        "netismaker/task-17",
        "netismaker/task-7x",
        "other/task-7",
        "task-7",
    ] {
        assert!(branches.contains(&kept), "{kept} must stay: {branches:?}");
    }
}

/// The branch prefix is the one passed in (the close settings' `BRANCH_PREFIX`), not a default:
/// with `custom/`, the `custom/task-<id>*` branches go and `netismaker/task-<id>` stays.
#[test]
fn discard_all_deletes_the_branches_of_the_given_prefix() {
    let f = fixture();
    let checked = f.c.fetch_only(&f.r, "main").unwrap();
    let key = f.r.local_key();
    let c = &checked.dir;
    let dir = add_kind(&f, c, &key, "task-5");
    for b in [
        "custom/task-5",
        "custom/task-5-x",
        "custom/task-50",
        "netismaker/task-5",
        "netismaker/task-5-x",
    ] {
        git(c, &["branch", b, "origin/main"]);
    }

    f.wt.discard_all_with_branch_prefix(&f.c, c, &key, 5, "custom/");

    assert!(!dir.exists());
    let branches = git(c, &["branch", "--format=%(refname:short)"]);
    let branches: Vec<&str> = branches.lines().collect();
    for gone in ["custom/task-5", "custom/task-5-x"] {
        assert!(!branches.contains(&gone), "{gone} must go: {branches:?}");
    }
    for kept in ["custom/task-50", "netismaker/task-5", "netismaker/task-5-x"] {
        assert!(branches.contains(&kept), "{kept} must stay: {branches:?}");
    }
}

#[test]
fn discard_all_skips_a_locked_worktree_and_still_does_the_rest() {
    let f = fixture();
    let checked = f.c.fetch_only(&f.r, "main").unwrap();
    let key = f.r.local_key();
    let design = add_kind(&f, &checked.dir, &key, "design-3");
    let patch = add_kind(&f, &checked.dir, &key, "patch-before-3");
    git(
        &checked.dir,
        &["worktree", "lock", &design.to_string_lossy()],
    );
    f.wt.discard_all_with_branch_prefix(&f.c, &checked.dir, &key, 3, "netismaker/");
    assert!(design.exists(), "a git worktree lock means hands off");
    assert!(!patch.exists());
}

#[test]
fn discard_all_is_quiet_without_cache_and_still_removes_folders() {
    let f = fixture();
    f.wt.discard_all_with_branch_prefix(
        &f.c,
        &f.repos.path().join("missing"),
        "acme/none",
        2,
        "netismaker/",
    );
    let dir = f.wt_root.path().join("acme+none").join("task-2");
    std::fs::create_dir_all(&dir).unwrap();
    std::fs::write(dir.join("a.txt"), "x").unwrap();
    f.wt.discard_all_with_branch_prefix(
        &f.c,
        &f.repos.path().join("missing"),
        "acme+none",
        2,
        "netismaker/",
    );
    assert!(!dir.exists());
}

#[test]
fn discard_all_gives_up_while_the_repo_lock_is_held() {
    let mut f = fixture();
    let checked = f.c.fetch_only(&f.r, "main").unwrap();
    let key = f.r.local_key();
    let dir = add_kind(&f, &checked.dir, &key, "task-4");
    let lock_path = f.repos.path().join("_gitlab").join("acme+widgets.lock");
    let holder = File::options()
        .create(true)
        .write(true)
        .truncate(false)
        .open(&lock_path)
        .unwrap();
    holder.try_lock().unwrap();
    f.c.lock_wait = Duration::from_millis(300);
    f.wt.discard_all_with_branch_prefix(&f.c, &checked.dir, &key, 4, "netismaker/");
    assert!(dir.exists());
    drop(holder);
}

#[test]
fn discard_is_quiet_when_already_gone() {
    let f = fixture();
    let checked = f.c.fetch_only(&f.r, "main").unwrap();
    let key = f.r.local_key();
    f.wt.discard_deploy(&f.c, &checked.dir, &key, 1);
    // No cache at all is fine too.
    f.wt.discard_deploy(&f.c, &f.repos.path().join("missing"), "acme/none", 2);
}

#[test]
fn operations_take_the_repo_lock() {
    let mut f = fixture();
    push_branch(&f.remote, "feature");
    let checked = f.c.fetch_only(&f.r, "feature").unwrap();
    let key = f.r.local_key();
    let lock_path = f.repos.path().join("_gitlab").join("acme+widgets.lock");
    let holder = File::options()
        .create(true)
        .write(true)
        .truncate(false)
        .open(&lock_path)
        .unwrap();
    holder.try_lock().expect("test takes the lock first");
    f.c.lock_wait = Duration::from_millis(300);
    let err = f.c.fetch_only(&f.r, "feature").unwrap_err();
    assert!(err.contains("repo lock timeout"), "{err}");
    let err =
        f.wt.create_for_deploy(&f.c, &checked.dir, &key, "feature", 5)
            .unwrap_err();
    assert!(err.contains("repo lock timeout"), "{err}");
    assert!(!f.wt.deploy_dir(&key, 5).exists());
    drop(holder);

    // discard only logs when it cannot get the lock, and must leave the worktree alone.
    let dir =
        f.wt.create_for_deploy(&f.c, &checked.dir, &key, "feature", 6)
            .unwrap();
    let holder = File::options().write(true).open(&lock_path).unwrap();
    holder.try_lock().unwrap();
    f.wt.discard_deploy(&f.c, &checked.dir, &key, 6);
    assert!(dir.exists(), "discard must give up while the lock is held");
    drop(holder);
}

#[test]
fn remove_dir_no_follow_keeps_junction_target() {
    let root = TempDir::new("junction");
    let target = root.path().join("target");
    std::fs::create_dir_all(target.join("sub")).unwrap();
    std::fs::write(target.join("keep.txt"), "keep").unwrap();
    std::fs::write(target.join("sub").join("deep.txt"), "deep").unwrap();
    let tree = root.path().join("tree");
    std::fs::create_dir_all(tree.join("inner")).unwrap();
    std::fs::write(tree.join("inner").join("f.txt"), "f").unwrap();
    make_dir_link(&tree.join("inner").join("link"), &target);
    // A read-only file must not stop the delete.
    let ro = tree.join("ro.txt");
    std::fs::write(&ro, "ro").unwrap();
    let mut perms = std::fs::metadata(&ro).unwrap().permissions();
    perms.set_readonly(true);
    std::fs::set_permissions(&ro, perms).unwrap();

    remove_dir_no_follow(&tree).unwrap();
    assert!(!tree.exists());
    assert_eq!(
        std::fs::read_to_string(target.join("keep.txt")).unwrap(),
        "keep"
    );
    assert!(target.join("sub").join("deep.txt").exists());
    // A path that is already gone is not an error.
    remove_dir_no_follow(&tree).unwrap();
}

#[cfg(windows)]
fn make_dir_link(link: &Path, target: &Path) {
    let out = std::process::Command::new("cmd")
        .args(["/c", "mklink", "/J"])
        .arg(link)
        .arg(target)
        .output()
        .expect("run mklink");
    assert!(
        out.status.success(),
        "mklink /J failed: {}{}",
        String::from_utf8_lossy(&out.stdout),
        String::from_utf8_lossy(&out.stderr)
    );
}

#[cfg(unix)]
fn make_dir_link(link: &Path, target: &Path) {
    std::os::unix::fs::symlink(target, link).unwrap();
}
