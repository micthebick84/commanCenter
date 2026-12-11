//! Files whose checkout path passes the Windows 260-character limit (own binary: it sets process
//! env). Git for Windows stops with `Filename too long` when `core.longpaths` is off (its
//! default) — 2026-12-11 question session #81 failed that way in the interview service (PR #161),
//! and the worker's cache and worktree paths are only a few characters below the limit. The
//! operator PC turns `core.longpaths` on globally, so the test empties the global and system git
//! config first; the plain `git clone` control below proves that took effect. Other systems have
//! no such limit, so this runs on Windows only.
#![cfg(windows)]

mod common;

use common::TempDir;
use common::git::{Remote, git};
use netis_worker_rs::claude::{apply_claude_env, claude_env};
use netis_worker_rs::proc;
use netis_worker_rs::repo::{GitCache, RepoRef};
use netis_worker_rs::worktree::Worktrees;
use std::path::{Path, PathBuf};
use std::process::Command;
use std::time::Duration;

/// Full length of the long file's checkout path.
const TOTAL: usize = 270;

/// The in-repo path (129 characters): inside the limit in the remote's work folder, past it once
/// joined to a checkout folder.
fn long_file() -> String {
    format!("deep/{}.txt", "a".repeat(120))
}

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

/// Path length in UTF-16 units, the unit of the Windows limit.
fn len(p: &Path) -> usize {
    use std::os::windows::ffi::OsStrExt;
    p.as_os_str().encode_wide().count()
}

/// `<base>/<tag><p…>` such that `<that>/<tail>` is exactly [`TOTAL`] characters long, so only the
/// long file passes the limit.
fn padded(base: &Path, tag: &str, tail: &str) -> PathBuf {
    let without = len(&base.join(tag).join(tail));
    let pad = TOTAL
        .checked_sub(without)
        .unwrap_or_else(|| panic!("{} is already {without} characters long", base.display()));
    let dir = base.join(format!("{tag}{}", "p".repeat(pad)));
    assert_eq!(len(&dir.join(tail)), TOTAL);
    dir
}

fn assert_long(file: &Path) {
    assert!(len(file) > 260, "{}", file.display());
    let text = std::fs::read_to_string(file).unwrap_or_else(|e| panic!("{}: {e}", file.display()));
    assert!(text == "long\n" || text == "long\r\n", "{text:?}");
}

#[test]
fn worker_git_checks_out_files_past_260_characters_without_global_config() {
    let scratch = TempDir::new("longpaths");
    let empty = scratch.path().join("empty.gitconfig");
    std::fs::write(&empty, "").unwrap();
    // SAFETY: the only test in this binary, so no other thread reads or writes the env.
    unsafe {
        std::env::set_var("GIT_CONFIG_GLOBAL", &empty);
        std::env::set_var("GIT_CONFIG_NOSYSTEM", "1");
        std::env::set_var("LC_ALL", "C"); // English git messages
    }
    let file = long_file();
    let remote = Remote::new();
    std::fs::create_dir_all(remote.work.join("deep")).unwrap();
    std::fs::write(remote.work.join(&file), "long\n").unwrap();
    // The remote's work folder is close to the limit on some temp paths: set up with long paths on.
    git(&remote.work, &["-c", "core.longpaths=true", "add", "."]);
    git(
        &remote.work,
        &["-c", "core.longpaths=true", "commit", "-m", "long"],
    );
    git(&remote.work, &["push", "origin", "main"]);
    // A local path remote is not github.com, so the cache key is `_gitlab/acme+widgets`.
    let r = RepoRef::from_snapshot("acme/widgets", Some(&remote.url()));
    let key = r.local_key();
    let tail = format!("repos/{key}/{file}");

    // 1. A cache whose first checkout failed (session #81's folder): the control. A plain git
    //    clone cannot check the file out, so the emptied config reached the git children.
    let repos = padded(scratch.path(), "a", &tail).join("repos");
    let cache_dir = repos.join(&key);
    std::fs::create_dir_all(cache_dir.parent().unwrap()).unwrap();
    let plain = Command::new("git")
        .args(["clone", "-q", &remote.url()])
        .arg(&cache_dir)
        .output()
        .unwrap();
    let stderr = String::from_utf8_lossy(&plain.stderr);
    assert!(!plain.status.success(), "{stderr}");
    assert!(stderr.contains("Filename too long"), "{stderr}");
    assert!(cache_dir.join(".git").is_dir());
    // ensure_fresh (fetch + checkout) finishes it.
    cache(&repos)
        .ensure_fresh(&r, "main")
        .expect("ensure_fresh");
    assert_long(&cache_dir.join(&file));

    // 2. A fresh clone.
    let repos = padded(scratch.path(), "b", &tail).join("repos");
    let fresh = cache(&repos)
        .ensure_fresh(&r, "main")
        .expect("ensure_fresh");
    assert_long(&fresh.dir.join(&file));

    // 3. A deploy worktree: the cache path is short, only the worktree folder is long.
    let short = cache(&scratch.path().join("r"));
    let fetched = short.fetch_only(&r, "main").expect("fetch_only");
    let wt = Worktrees {
        root: padded(scratch.path(), "c", &format!("w/{key}/deploy-7/{file}")).join("w"),
    };
    let dir = wt
        .create_for_deploy(&short, &fetched.dir, &key, "main", 7)
        .expect("create_for_deploy");
    assert_long(&dir.join(&file));

    // 4. The git a claude session runs itself in its worktree: with the env the worker starts
    //    claude with (`claude_env` — analysis, close note; `apply_claude_env` — Dockerfile run) it
    //    sees and stages an edit to a long tracked file and a new long file. Plain git (this
    //    process's env) gets them silently wrong: no edit in `status`, `Filename too long` on stderr.
    let session = padded(scratch.path(), "d", &file);
    std::fs::create_dir_all(session.join("deep")).unwrap();
    git(&session, &["init", "-q", "-b", "main"]);
    std::fs::write(session.join(&file), "long\n").unwrap();
    git(&session, &["-c", "core.longpaths=true", "add", "."]);
    git(
        &session,
        &["-c", "core.longpaths=true", "commit", "-q", "-m", "long"],
    );
    std::fs::write(session.join(&file), "changed\n").unwrap();
    let added = format!("deep/{}.txt", "b".repeat(120));
    std::fs::write(session.join(&added), "added\n").unwrap();
    assert_eq!(len(&session.join(&added)), TOTAL);
    let plain = run(
        Command::new("git").args(["status", "--porcelain"]),
        &session,
    );
    assert!(!plain.0.contains(&file), "{plain:?}");
    assert!(plain.1.contains("Filename too long"), "{plain:?}");

    let claude_git = |args: &[&str]| {
        let mut cmd = Command::new("git");
        cmd.env_clear().envs(claude_env(std::env::vars()));
        cmd.args(args);
        run(&mut cmd, &session)
    };
    let status = claude_git(&["status", "--porcelain"]);
    assert!(!status.1.contains("Filename too long"), "{status:?}");
    assert!(status.0.contains(&format!(" M {file}")), "{status:?}");
    assert!(status.0.contains(&format!("?? {added}")), "{status:?}");

    let mut add = Command::new("git");
    apply_claude_env(&mut add, &proc::parent_env());
    let add = run(add.args(["add", "-A"]), &session);
    assert!(!add.1.contains("Filename too long"), "{add:?}");
    let staged = claude_git(&["diff", "--cached", "--name-only"]);
    let mut staged: Vec<&str> = staged.0.lines().collect();
    staged.sort();
    assert_eq!(staged, [file.as_str(), added.as_str()]);
}

/// Runs `cmd` in `dir`; (stdout, stderr). Git's long-path errors go to stderr while stdout is
/// silently short, so the output is what gets checked.
fn run(cmd: &mut Command, dir: &Path) -> (String, String) {
    let out = cmd.current_dir(dir).output().expect("run git");
    (
        String::from_utf8_lossy(&out.stdout).into_owned(),
        String::from_utf8_lossy(&out.stderr).into_owned(),
    )
}
