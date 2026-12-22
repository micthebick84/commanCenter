//! The parts the periodic cleanup jobs use: the non-waiting repo lock, the folder name kinds,
//! discarding under a held lock, and the counted delete.

mod common;

use common::TempDir;
use common::git::{Remote, git};
use netis_worker_rs::repo::{GitCache, RepoRef};
use netis_worker_rs::worktree::{
    Discard, WorktreeKind, Worktrees, delete_tree_counted, discard_ref_under_lock, parse_kind,
};
use serde_json::Value;
use std::fs::File;
use std::path::{Path, PathBuf};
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

struct Fixture {
    _remote: Remote,
    _repos: TempDir,
    wt_root: TempDir,
    c: GitCache,
    wt: Worktrees,
    key: String,
    cache_dir: PathBuf,
}

fn fixture() -> Fixture {
    let remote = Remote::new();
    let repos = TempDir::new("repos");
    let wt_root = TempDir::new("worktrees");
    let r = RepoRef::from_snapshot("acme/widgets", Some(&remote.url()));
    let c = cache(repos.path());
    let cache_dir = c.ensure_fresh(&r, "main").unwrap().dir;
    let wt = Worktrees {
        root: wt_root.path().to_path_buf(),
    };
    Fixture {
        _remote: remote,
        _repos: repos,
        wt_root,
        c,
        wt,
        key: r.local_key(),
        cache_dir,
    }
}

fn add_worktree(f: &Fixture, dir_name: &str) -> PathBuf {
    let dir = f.wt_root.path().join(&f.key).join(dir_name);
    std::fs::create_dir_all(dir.parent().unwrap()).unwrap();
    git(
        &f.cache_dir,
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

fn branches(f: &Fixture) -> Vec<String> {
    git(&f.cache_dir, &["branch", "--format=%(refname:short)"])
        .lines()
        .map(str::to_string)
        .collect()
}

// ---- try_with_repo_lock -------------------------------------------------------------------------

#[test]
fn try_lock_returns_none_while_held_and_leaves_no_last_used_marker() {
    let repos = TempDir::new("trylock");
    let c = cache(repos.path());
    let marker = repos.path().join("acme").join("widgets.last-used");
    let lock_path = repos.path().join("acme").join("widgets.lock");
    std::fs::create_dir_all(lock_path.parent().unwrap()).unwrap();
    let holder = File::options()
        .create(true)
        .write(true)
        .truncate(false)
        .open(&lock_path)
        .unwrap();
    holder.try_lock().unwrap();

    let mut ran = false;
    let got = c.try_with_repo_lock("acme/widgets", || {
        ran = true;
        Ok(())
    });
    assert_eq!(got, Ok(None));
    assert!(!ran, "the closure must not run while the lock is held");
    assert!(!marker.exists());

    holder.unlock().unwrap();
    drop(holder);
    assert_eq!(c.try_with_repo_lock("acme/widgets", || Ok(5)), Ok(Some(5)));
    assert!(!marker.exists(), "a taken try-lock is not a use either");

    std::fs::write(&marker, "earlier").unwrap();
    c.try_with_repo_lock("acme/widgets", || Ok(())).unwrap();
    assert_eq!(std::fs::read_to_string(&marker).unwrap(), "earlier");
}

#[test]
fn try_lock_creates_the_lock_file_and_never_deletes_it() {
    let repos = TempDir::new("trylock-file");
    let c = cache(repos.path());
    let lock_path = repos.path().join("_gitlab").join("acme+widgets.lock");
    let got = c.try_with_repo_lock("_gitlab/acme+widgets", || {
        // held while the closure runs
        let other = File::options().write(true).open(&lock_path).unwrap();
        assert!(other.try_lock().is_err());
        Err::<(), String>("boom".to_string())
    });
    assert_eq!(got, Err("boom".to_string()));
    assert!(lock_path.is_file());
    assert_eq!(
        c.try_with_repo_lock("_gitlab/acme+widgets", || Ok(())),
        Ok(Some(())),
        "released after a failing closure"
    );
    assert!(lock_path.is_file());
}

#[test]
fn try_lock_reports_an_unusable_lock_file_as_an_error() {
    let repos = TempDir::new("trylock-bad");
    let c = cache(repos.path());
    std::fs::create_dir_all(repos.path().join("acme.lock")).unwrap();
    assert!(c.try_with_repo_lock("acme", || Ok(())).is_err());
}

// ---- folder names -------------------------------------------------------------------------------

#[test]
fn parse_kind_follows_every_java_case() {
    let cases: Vec<Value> =
        serde_json::from_str(include_str!("../contract/cases/job-worktree-names.json")).unwrap();
    assert_eq!(cases.len(), 22, "every case replayed");
    for case in &cases {
        let name = case["in"]["dirName"].as_str().unwrap();
        let expected = case["out"].as_object().map(|o| {
            let kind = match o["kind"].as_str().unwrap() {
                "TASK" => WorktreeKind::Task,
                "DEPLOY" => WorktreeKind::Deploy,
                "DESIGN" => WorktreeKind::Design,
                "PATCH_BEFORE" => WorktreeKind::PatchBefore,
                "PATCH_AFTER" => WorktreeKind::PatchAfter,
                other => panic!("unknown kind {other}"),
            };
            (kind, o["taskId"].as_i64().unwrap())
        });
        assert_eq!(parse_kind(name), expected, "{}", case["name"]);
    }
}

// ---- counted delete -----------------------------------------------------------------------------

#[test]
fn counted_delete_sums_regular_files_and_skips_link_targets() {
    let root = TempDir::new("counted");
    let target = root.path().join("target");
    std::fs::create_dir_all(&target).unwrap();
    std::fs::write(target.join("keep.txt"), vec![0u8; 1000]).unwrap();
    let tree = root.path().join("tree");
    std::fs::create_dir_all(tree.join("inner")).unwrap();
    std::fs::write(tree.join("a.bin"), vec![0u8; 10]).unwrap();
    std::fs::write(tree.join("inner").join("b.bin"), vec![0u8; 7]).unwrap();
    make_dir_link(&tree.join("inner").join("link"), &target);
    let ro = tree.join("ro.bin");
    std::fs::write(&ro, vec![0u8; 3]).unwrap();
    let mut perms = std::fs::metadata(&ro).unwrap().permissions();
    perms.set_readonly(true);
    std::fs::set_permissions(&ro, perms).unwrap();

    let got = delete_tree_counted(&tree);
    assert_eq!((got.freed_bytes, got.failures), (20, 0));
    assert!(got.first_error.is_none());
    assert!(!tree.exists());
    assert!(target.join("keep.txt").exists());

    // a link at the top is removed as an entry and never entered
    let top = root.path().join("top-link");
    make_dir_link(&top, &target);
    let got = delete_tree_counted(&top);
    assert_eq!((got.freed_bytes, got.failures), (0, 0));
    assert!(std::fs::symlink_metadata(&top).is_err());
    assert!(target.join("keep.txt").exists());

    // already gone: nothing freed, no failure
    let got = delete_tree_counted(&tree);
    assert_eq!((got.freed_bytes, got.failures), (0, 0));
}

// ---- reference worktrees ------------------------------------------------------------------------

#[test]
fn ref_without_a_cache_is_deleted_without_git() {
    let root = TempDir::new("ref-nocache");
    let c = cache(&root.path().join("repos"));
    let missing = root.path().join("no-cache");
    for (name, cache_dir) in [("a", None), ("b", Some(missing.as_path()))] {
        // looks locked: without a cache there is no lock check and no git
        let dir = root.path().join(name);
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(dir.join(".git"), "not a gitdir line").unwrap();
        assert_eq!(
            discard_ref_under_lock(&c, &dir, cache_dir),
            Ok(Discard::Removed)
        );
        assert!(!dir.exists());
        assert_eq!(
            discard_ref_under_lock(&c, &dir, cache_dir),
            Ok(Discard::Absent)
        );
    }
}

#[test]
fn ref_with_a_git_lock_stays() {
    let f = fixture();
    let dir = add_worktree(&f, "ref-1");
    git(&f.cache_dir, &["worktree", "lock", &dir.to_string_lossy()]);
    assert_eq!(
        discard_ref_under_lock(&f.c, &dir, Some(&f.cache_dir)),
        Ok(Discard::GitLocked)
    );
    assert!(dir.join("first.txt").exists());

    git(
        &f.cache_dir,
        &["worktree", "unlock", &dir.to_string_lossy()],
    );
    assert_eq!(
        discard_ref_under_lock(&f.c, &dir, Some(&f.cache_dir)),
        Ok(Discard::Removed)
    );
    assert!(!dir.exists());
    assert!(!git(&f.cache_dir, &["worktree", "list"]).contains("ref-1"));
}

/// A folder under a real cache whose lock state cannot be read: `GitLocked`, nothing deleted.
fn assert_counts_as_locked(f: &Fixture, dir: &Path) {
    assert_eq!(
        discard_ref_under_lock(&f.c, dir, Some(&f.cache_dir)),
        Ok(Discard::GitLocked),
        "{}",
        dir.display()
    );
    assert!(std::fs::symlink_metadata(dir).is_ok());
}

#[test]
fn an_unreadable_git_entry_counts_as_locked() {
    let f = fixture();
    let dir = f.wt_root.path().join("git-is-a-folder");
    std::fs::create_dir_all(dir.join(".git")).unwrap();
    assert_counts_as_locked(&f, &dir);

    // the `locked` marker cannot be looked up (not "not found"): Java counts that as locked
    let dir = f.wt_root.path().join("bad-gitdir");
    std::fs::create_dir_all(&dir).unwrap();
    std::fs::write(dir.join(".git"), "gitdir: bad\0path").unwrap();
    assert_counts_as_locked(&f, &dir);

    // Windows answers "not found" for a path below a file, so these two only exist on Unix.
    #[cfg(unix)]
    {
        let file = f.wt_root.path().join("a-file");
        std::fs::write(&file, "x").unwrap();
        assert_counts_as_locked(&f, &file);

        let dir = f.wt_root.path().join("gitdir-is-a-file");
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(dir.join(".git"), format!("gitdir: {}", file.display())).unwrap();
        assert_counts_as_locked(&f, &dir);
    }
}

// ---- discard under a held lock ------------------------------------------------------------------

#[test]
fn discard_under_lock_deletes_branches_for_the_task_kind_only() {
    let f = fixture();
    let task = add_worktree(&f, "task-7");
    let deploy = add_worktree(&f, "deploy-7");
    for b in [
        "netismaker/task-7",
        "netismaker/task-7-x",
        "netismaker/task-70",
    ] {
        git(&f.cache_dir, &["branch", b, "origin/main"]);
    }
    let discard = |kind| {
        // the caller holds the repo lock
        f.c.with_repo_lock(&f.key, || {
            f.wt.discard_under_lock(&f.c, &f.key, kind, 7, "netismaker/")
        })
    };

    assert_eq!(discard(WorktreeKind::Deploy), Ok(Discard::Removed));
    assert!(!deploy.exists());
    assert!(branches(&f).contains(&"netismaker/task-7".to_string()));

    assert_eq!(discard(WorktreeKind::Task), Ok(Discard::Removed));
    assert!(!task.exists());
    let left = branches(&f);
    assert!(!left.iter().any(|b| b == "netismaker/task-7"), "{left:?}");
    assert!(!left.iter().any(|b| b == "netismaker/task-7-x"), "{left:?}");
    assert!(left.iter().any(|b| b == "netismaker/task-70"), "{left:?}");

    assert_eq!(discard(WorktreeKind::Task), Ok(Discard::Absent));
    assert_eq!(discard(WorktreeKind::PatchAfter), Ok(Discard::Absent));
}

#[test]
fn discard_under_lock_leaves_a_git_locked_worktree() {
    let f = fixture();
    let dir = add_worktree(&f, "design-3");
    git(&f.cache_dir, &["worktree", "lock", &dir.to_string_lossy()]);
    assert_eq!(
        f.wt.discard_under_lock(&f.c, &f.key, WorktreeKind::Design, 3, "netismaker/"),
        Ok(Discard::GitLocked)
    );
    assert!(dir.exists());
}

#[cfg(windows)]
#[test]
fn discard_under_lock_reports_leftovers_as_an_error() {
    use std::os::windows::fs::OpenOptionsExt;
    let root = TempDir::new("leftover");
    let c = cache(&root.path().join("repos"));
    let wt = Worktrees {
        root: root.path().join("wt"),
    };
    let dir = wt.root.join("acme/widgets").join("patch-before-9");
    std::fs::create_dir_all(&dir).unwrap();
    std::fs::write(dir.join("held.txt"), "x").unwrap();
    // no sharing: the file cannot be deleted while this handle is open
    let held = File::options()
        .read(true)
        .share_mode(0)
        .open(dir.join("held.txt"))
        .unwrap();
    let err = wt
        .discard_under_lock(
            &c,
            "acme/widgets",
            WorktreeKind::PatchBefore,
            9,
            "netismaker/",
        )
        .unwrap_err();
    assert!(err.contains("worktree 폴더 삭제 실패"), "{err}");
    drop(held);
}

// ---- links and unknown states at the new entry points -------------------------------------------

/// `link` must still be a link to the registered worktree `target`, which is untouched.
fn assert_link_left_alone(f: &Fixture, link: &Path, target: &Path, target_name: &str) {
    assert!(target.join("first.txt").exists(), "target was emptied");
    assert!(target.join(".git").is_file());
    assert!(git(&f.cache_dir, &["worktree", "list"]).contains(target_name));
    assert!(std::fs::symlink_metadata(link).is_ok(), "the link is gone");
    assert!(link.join("first.txt").exists());
}

#[test]
fn discard_under_lock_refuses_a_folder_that_is_a_link() {
    let f = fixture();
    // `mklink` does not accept the `/` of the repo key: rebuild with native separators
    let target: PathBuf = add_worktree(&f, "task-9").components().collect();
    let link = target.parent().unwrap().join("task-5");
    make_dir_link(&link, &target);
    git(
        &f.cache_dir,
        &["branch", "netismaker/task-5", "origin/main"],
    );

    let err =
        f.wt.discard_under_lock(&f.c, &f.key, WorktreeKind::Task, 5, "netismaker/")
            .unwrap_err();
    assert!(err.contains("task-5") && err.contains("링크"), "{err}");
    assert_link_left_alone(&f, &link, &target, "task-9");
    assert!(branches(&f).contains(&"netismaker/task-5".to_string()));
}

#[test]
fn discard_ref_under_lock_refuses_a_folder_that_is_a_link() {
    let f = fixture();
    // `mklink` does not accept the `/` of the repo key: rebuild with native separators
    let target: PathBuf = add_worktree(&f, "ref-9").components().collect();
    let link = target.parent().unwrap().join("ref-5");
    make_dir_link(&link, &target);

    for cache_dir in [Some(f.cache_dir.as_path()), None] {
        let err = discard_ref_under_lock(&f.c, &link, cache_dir).unwrap_err();
        assert!(err.contains("ref-5") && err.contains("링크"), "{err}");
        assert_link_left_alone(&f, &link, &target, "ref-9");
    }
}

#[test]
fn ref_with_a_cache_in_an_unknown_state_stays() {
    let root = TempDir::new("ref-unknown");
    let c = cache(&root.path().join("repos"));
    let dir = root.path().join("ref");
    std::fs::create_dir_all(&dir).unwrap();
    std::fs::write(dir.join("a.txt"), "a").unwrap();

    let linked = root.path().join("linked-git");
    std::fs::create_dir_all(&linked).unwrap();
    std::fs::create_dir_all(root.path().join("real-git")).unwrap();
    make_dir_link(&linked.join(".git"), &root.path().join("real-git"));
    let file = root.path().join("file-git");
    std::fs::create_dir_all(&file).unwrap();
    std::fs::write(file.join(".git"), "gitdir: elsewhere").unwrap();

    for cache_dir in [root.path().join("bad\0cache"), linked, file] {
        let got = discard_ref_under_lock(&c, &dir, Some(&cache_dir));
        assert!(got.is_err(), "{}: {got:?}", cache_dir.display());
        assert!(dir.join("a.txt").exists());
    }
}

#[test]
fn a_folder_in_an_unknown_state_is_an_error_and_keeps_the_branches() {
    let f = fixture();
    git(
        &f.cache_dir,
        &["branch", "netismaker/task-5", "origin/main"],
    );
    let wt = Worktrees {
        root: f.wt_root.path().join("bad\0root"),
    };
    let got = wt.discard_under_lock(&f.c, &f.key, WorktreeKind::Task, 5, "netismaker/");
    assert!(got.is_err(), "{got:?}");
    assert!(branches(&f).contains(&"netismaker/task-5".to_string()));

    let bad = f.wt_root.path().join("bad\0ref");
    for cache_dir in [Some(f.cache_dir.as_path()), None] {
        let got = discard_ref_under_lock(&f.c, &bad, cache_dir);
        assert!(got.is_err(), "{got:?}");
    }
}

#[test]
fn counted_delete_does_not_count_a_file_it_could_not_delete() {
    let root = TempDir::new("counted-fail");
    let tree = root.path().join("tree");
    let stuck = tree.join("stuck");
    std::fs::create_dir_all(&stuck).unwrap();
    std::fs::write(tree.join("gone.bin"), vec![0u8; 4]).unwrap();
    std::fs::write(stuck.join("kept.bin"), vec![0u8; 1000]).unwrap();

    // no delete sharing: the file cannot be deleted while this handle is open
    #[cfg(windows)]
    let held = {
        use std::os::windows::fs::OpenOptionsExt;
        File::options()
            .read(true)
            .share_mode(0)
            .open(stuck.join("kept.bin"))
            .unwrap()
    };
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        std::fs::set_permissions(&stuck, std::fs::Permissions::from_mode(0o500)).unwrap();
        if std::fs::write(stuck.join("probe"), "x").is_ok() {
            return; // root ignores the permission
        }
    }

    let got = delete_tree_counted(&tree);
    assert_eq!(got.freed_bytes, 4);
    assert!(got.failures >= 1);
    assert!(got.first_error.is_some());
    assert!(stuck.join("kept.bin").exists());

    #[cfg(windows)]
    drop(held);
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        std::fs::set_permissions(&stuck, std::fs::Permissions::from_mode(0o700)).unwrap();
    }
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
