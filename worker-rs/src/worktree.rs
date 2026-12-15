//! Task worktrees: the deploy worktree (Java `WorktreeService.createForDeploy` / `discard` for
//! the DEPLOY kind), the close's cleanup of every worktree kind of a task with its local
//! implementation branches (Java `TaskCloser.cleanupLocal` → `WorktreeService.discard`), and the
//! link-safe recursive delete they use.

use crate::repo::{GitCache, git_argv, git_command, is_full_sha};
use crate::{contract, log, proc};
use std::io;
use std::path::{Path, PathBuf};
use std::process::Command;

#[derive(Debug, Clone)]
pub struct Worktrees {
    pub root: PathBuf,
}

impl Worktrees {
    /// `<root>/<local_key>/deploy-<task_id>`.
    pub fn deploy_dir(&self, local_key: &str, task_id: i64) -> PathBuf {
        self.root.join(local_key).join(format!("deploy-{task_id}"))
    }

    /// Makes a detached worktree of `origin/<head_branch>` for building. An existing folder is
    /// removed first (idempotent). Holds the repo lock. `repo_dir` is the cache folder.
    pub fn create_for_deploy(
        &self,
        cache: &GitCache,
        repo_dir: &Path,
        local_key: &str,
        head_branch: &str,
        task_id: i64,
    ) -> Result<PathBuf, String> {
        cache.with_repo_lock(local_key, || {
            let dir = self.deploy_dir(local_key, task_id);
            if let Some(parent) = dir.parent() {
                std::fs::create_dir_all(parent).map_err(|e| e.to_string())?;
            }
            if std::fs::symlink_metadata(&dir).is_ok() {
                log::warn(&format!(
                    "기존 deploy worktree 발견, 강제 제거: {}",
                    dir.display()
                ));
                remove_worktree(cache, Some(repo_dir), &dir, false)?;
            }
            add_detached(cache, repo_dir, &dir, &format!("origin/{head_branch}"))?;
            log::info(&format!(
                "deploy worktree 생성: task={task_id} branch={head_branch} dir={}",
                dir.display()
            ));
            Ok(dir)
        })
    }

    /// `<root>/<local_key>/patch-before-<task_id>` or `patch-after-<task_id>`.
    pub fn patch_dir(&self, local_key: &str, kind: PatchKind, task_id: i64) -> PathBuf {
        self.root
            .join(local_key)
            .join(format!("{}{task_id}", kind.prefix()))
    }

    /// A detached worktree of one commit, for the partial patch's "before" and "after" builds
    /// (Java `WorktreeService.createAtCommit`). Same lock and `worktree add --force --detach`
    /// as [`Worktrees::create_for_deploy`], with the sha as the target; an existing folder is
    /// warned about and removed first (idempotent). The commit must already be in the cache
    /// ([`GitCache::fetch_patch_commits`]). Holds the repo lock. `repo_dir` is the cache folder.
    ///
    /// Errors: `커밋 정보가 올바르지 않습니다` when `sha` is not a full sha, a lock timeout, an I/O text,
    /// or the git text of the add (`git failed (<code>): ...`, `process timeout ...`).
    pub fn create_at_commit(
        &self,
        cache: &GitCache,
        repo_dir: &Path,
        local_key: &str,
        kind: PatchKind,
        task_id: i64,
        sha: &str,
    ) -> Result<PathBuf, String> {
        if !is_full_sha(sha) {
            return Err(contract::patch_text("커밋 정보가 올바르지 않습니다").to_string());
        }
        cache.with_repo_lock(local_key, || {
            let dir = self.patch_dir(local_key, kind, task_id);
            if let Some(parent) = dir.parent() {
                std::fs::create_dir_all(parent).map_err(|e| e.to_string())?;
            }
            if std::fs::symlink_metadata(&dir).is_ok() {
                log::warn(&format!(
                    "기존 {}{task_id} worktree 발견, 강제 제거: {}",
                    kind.prefix(),
                    dir.display()
                ));
                remove_worktree(cache, Some(repo_dir), &dir, false)?;
            }
            add_detached(cache, repo_dir, &dir, sha)?;
            log::info(&format!(
                "{}{task_id} worktree 생성: sha={} dir={}",
                kind.prefix(),
                &sha[..7],
                dir.display()
            ));
            Ok(dir)
        })
    }

    /// Best effort removal of a patch worktree ([`Worktrees::discard_deploy`] for a patch kind).
    pub fn discard_patch(
        &self,
        cache: &GitCache,
        repo_dir: &Path,
        local_key: &str,
        kind: PatchKind,
        task_id: i64,
    ) {
        self.discard_kind(cache, repo_dir, local_key, kind.prefix(), task_id, None);
    }

    /// Best effort cleanup after a deploy: `git worktree remove --force`, then a recursive delete
    /// that never follows links, then `git worktree prune`. Skipped when the worktree is
    /// `git worktree lock`ed. Failures are only logged.
    pub fn discard_deploy(&self, cache: &GitCache, repo_dir: &Path, local_key: &str, task_id: i64) {
        self.discard_kind(cache, repo_dir, local_key, "deploy-", task_id, None);
    }

    /// Java `TaskCloser.cleanupLocal`: [`Worktrees::discard_kind`] for every Java `WorktreeKind`
    /// of the task, one repo lock each. Only the exact folders `<prefix><task_id>` are touched
    /// (`task-12` never matches `task-123`), and the local branches of an implementation worktree
    /// are deleted with `branch_prefix` (the close settings' `BRANCH_PREFIX`, Java default
    /// `netismaker/`).
    pub fn discard_all_with_branch_prefix(
        &self,
        cache: &GitCache,
        repo_dir: &Path,
        local_key: &str,
        task_id: i64,
        branch_prefix: &str,
    ) {
        for dir_prefix in KIND_PREFIXES {
            let branches = (dir_prefix == "task-").then_some(branch_prefix);
            self.discard_kind(cache, repo_dir, local_key, dir_prefix, task_id, branches);
        }
    }

    /// Java `WorktreeService.discard` for one kind. `branch_prefix` is set for the implementation
    /// kind only: its local `<prefix>task-<id>` and `<prefix>task-<id>-*` branches go too.
    fn discard_kind(
        &self,
        cache: &GitCache,
        repo_dir: &Path,
        local_key: &str,
        dir_prefix: &str,
        task_id: i64,
        branch_prefix: Option<&str>,
    ) {
        let dir = self
            .root
            .join(local_key)
            .join(format!("{dir_prefix}{task_id}"));
        let result = cache.with_repo_lock(local_key, || {
            let has_cache = std::fs::symlink_metadata(repo_dir.join(".git"))
                .map(|m| m.is_dir())
                .unwrap_or(false);
            let present = std::fs::symlink_metadata(&dir).is_ok();
            if present && is_git_locked(&dir) {
                return Ok(false);
            }
            remove_worktree(cache, has_cache.then_some(repo_dir), &dir, true)?;
            if let (true, Some(branch_prefix)) = (has_cache, branch_prefix) {
                delete_task_branches(cache, repo_dir, branch_prefix, task_id)?;
            }
            if present {
                log::info(&format!("worktree 정리: {}", dir.display()));
            }
            Ok(true)
        });
        match result {
            Ok(true) => {}
            Ok(false) => log::info(&format!(
                "worktree 정리 건너뜀(git worktree lock): {}",
                dir.display()
            )),
            Err(e) => log::warn(&format!(
                "worktree 정리 실패(주기 정리가 다시 시도): {} ({e})",
                dir.display()
            )),
        }
    }
}

/// Which of the two partial patch builds a worktree is for (Java `WorktreeKind.PATCH_BEFORE` /
/// `PATCH_AFTER`).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PatchKind {
    Before,
    After,
}

impl PatchKind {
    /// The folder prefix, taken from [`KIND_PREFIXES`].
    fn prefix(self) -> &'static str {
        match self {
            PatchKind::Before => KIND_PREFIXES[3],
            PatchKind::After => KIND_PREFIXES[4],
        }
    }
}

/// `git worktree add --force --detach <dir> <target>` in the cache folder.
fn add_detached(cache: &GitCache, repo_dir: &Path, dir: &Path, target: &str) -> Result<(), String> {
    let args = git_argv(&[
        "worktree",
        "add",
        "--force",
        "--detach",
        &dir.to_string_lossy(),
        target,
    ]);
    let mut cmd = Command::new(&args[0]);
    cmd.current_dir(repo_dir).args(&args[1..]);
    let out = proc::run_merged(&mut cmd, cache.git_timeout, None)
        .map_err(|e| proc::ProcError::from(e).to_string())?;
    if out.timed_out {
        return Err(proc::ProcError::timeout(cache.git_timeout.as_secs(), &args).to_string());
    }
    proc::require_success(&args, &out).map_err(|e| e.to_string())
}

/// Folder prefixes of the Java `WorktreeKind` values, in its order.
const KIND_PREFIXES: [&str; 5] = [
    "task-",
    "deploy-",
    "design-",
    "patch-before-",
    "patch-after-",
];

/// Java `deleteTaskBranches`: the cache's local `<prefix>task-<id>` and `<prefix>task-<id>-*`
/// branches (already pushed). A failed delete is only a warning; failing to list is an error.
fn delete_task_branches(
    cache: &GitCache,
    cache_dir: &Path,
    branch_prefix: &str,
    task_id: i64,
) -> Result<(), String> {
    let exact = format!("{branch_prefix}task-{task_id}");
    let base = format!("refs/heads/{exact}");
    let args = git_argv(&[
        "for-each-ref",
        "--format=%(refname:short)",
        &base,
        &format!("{base}-*"),
    ]);
    let mut cmd = Command::new(&args[0]);
    cmd.current_dir(cache_dir).args(&args[1..]);
    let out = proc::run_merged(&mut cmd, cache.git_timeout, None)
        .map_err(|e| proc::ProcError::from(e).to_string())?;
    if out.timed_out {
        return Err(proc::ProcError::timeout(cache.git_timeout.as_secs(), &args).to_string());
    }
    proc::require_success(&args, &out).map_err(|e| e.to_string())?;
    let dash = format!("{exact}-");
    for branch in out.output.lines().map(str::trim).filter(|s| !s.is_empty()) {
        if branch != exact && !branch.starts_with(&dash) {
            continue;
        }
        let mut cmd = git_command();
        cmd.current_dir(cache_dir).args(["branch", "-D", branch]);
        match proc::run_merged(&mut cmd, cache.git_timeout, None) {
            Ok(o) if o.exit_code == 0 => {}
            Ok(o) => log::warn(&format!(
                "로컬 브랜치 삭제 실패: {branch} ({})",
                o.output.trim()
            )),
            Err(e) => log::warn(&format!("로컬 브랜치 삭제 실패: {branch} ({e})")),
        }
    }
    Ok(())
}

/// Java `removeWorktree`: detach from the cache (failure ignored), delete what is left, and for
/// `discard` fail on leftovers and prune.
fn remove_worktree(
    cache: &GitCache,
    cache_dir: Option<&Path>,
    dir: &Path,
    discard: bool,
) -> Result<(), String> {
    if let Some(cache_dir) = cache_dir
        && std::fs::symlink_metadata(dir).is_ok()
    {
        let mut cmd = git_command();
        cmd.current_dir(cache_dir)
            .args(["worktree", "remove", "--force"])
            .arg(dir);
        if let Err(e) = proc::run_merged(&mut cmd, cache.git_timeout, None) {
            log::warn(&format!("worktree remove 실패 (계속): {e}"));
        }
    }
    if std::fs::symlink_metadata(dir).is_ok() {
        let (failures, _) = delete_tree(dir);
        if failures > 0 {
            if discard {
                return Err(format!(
                    "worktree 폴더 삭제 실패 {failures}건: {}",
                    dir.display()
                ));
            }
            log::warn(&format!(
                "기존 worktree 폴더 삭제 미완료: {} ({failures}개 항목 실패)",
                dir.display()
            ));
        }
    }
    if let (true, Some(cache_dir)) = (discard, cache_dir) {
        let mut cmd = git_command();
        cmd.current_dir(cache_dir).args(["worktree", "prune"]);
        proc::run_merged(&mut cmd, cache.git_timeout, None).map_err(|e| e.to_string())?;
    }
    Ok(())
}

/// Java `isGitLocked`: true when the worktree's admin folder has a `locked` file; an unreadable
/// or unusual `.git` counts as locked (do not touch).
fn is_git_locked(dir: &Path) -> bool {
    let git_file = dir.join(".git");
    if std::fs::symlink_metadata(&git_file).is_err() {
        return false;
    }
    let Ok(text) = std::fs::read_to_string(&git_file) else {
        return true;
    };
    let line = text.trim();
    let Some(rest) = line.strip_prefix("gitdir:") else {
        return true;
    };
    let meta = dir.join(rest.trim());
    std::fs::symlink_metadata(meta.join("locked")).is_ok()
}

/// Recursive delete that never follows symlinks or Windows junctions: a link is removed as an
/// entry and never entered. Keeps going after a failure; returns the first error.
pub fn remove_dir_no_follow(dir: &Path) -> io::Result<()> {
    match delete_tree(dir) {
        (0, _) => Ok(()),
        (_, Some(e)) => Err(e),
        (_, None) => Err(io::Error::other("delete failed")),
    }
}

pub(crate) fn is_link(meta: &std::fs::Metadata) -> bool {
    meta.file_type().is_symlink() || is_reparse_point(meta)
}

/// Windows junctions are reparse points that `is_symlink` does not report.
#[cfg(windows)]
fn is_reparse_point(meta: &std::fs::Metadata) -> bool {
    use std::os::windows::fs::MetadataExt;
    const FILE_ATTRIBUTE_REPARSE_POINT: u32 = 0x400;
    meta.file_attributes() & FILE_ATTRIBUTE_REPARSE_POINT != 0
}

#[cfg(not(windows))]
fn is_reparse_point(_: &std::fs::Metadata) -> bool {
    false
}

/// Returns the number of entries that could not be removed and the first error.
pub(crate) fn delete_tree(path: &Path) -> (usize, Option<io::Error>) {
    let meta = match std::fs::symlink_metadata(path) {
        Ok(m) => m,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return (0, None),
        Err(e) => return (1, Some(e)),
    };
    if is_link(&meta) {
        // Removes the link itself. A directory link needs remove_dir on Windows.
        return match std::fs::remove_file(path).or_else(|_| std::fs::remove_dir(path)) {
            Ok(()) => (0, None),
            Err(e) if e.kind() == io::ErrorKind::NotFound => (0, None),
            Err(e) => (1, Some(e)),
        };
    }
    if !meta.is_dir() {
        return match remove_file_clearing_read_only(path) {
            Ok(()) => (0, None),
            Err(e) if e.kind() == io::ErrorKind::NotFound => (0, None),
            Err(e) => (1, Some(e)),
        };
    }
    let mut failures = 0;
    let mut first: Option<io::Error> = None;
    match std::fs::read_dir(path) {
        Ok(entries) => {
            for entry in entries {
                match entry {
                    Ok(entry) => {
                        let (f, e) = delete_tree(&entry.path());
                        failures += f;
                        if first.is_none() {
                            first = e;
                        }
                    }
                    Err(e) => {
                        failures += 1;
                        first.get_or_insert(e);
                    }
                }
            }
        }
        Err(e) => {
            failures += 1;
            first.get_or_insert(e);
        }
    }
    if let Err(e) = std::fs::remove_dir(path)
        && e.kind() != io::ErrorKind::NotFound
    {
        failures += 1;
        first.get_or_insert(e);
    }
    (failures, first)
}

/// Windows: git pack/idx files are read-only; clear the flag once and retry.
fn remove_file_clearing_read_only(path: &Path) -> io::Result<()> {
    match std::fs::remove_file(path) {
        Err(e) if e.kind() == io::ErrorKind::PermissionDenied => {
            let mut perms = std::fs::metadata(path)?.permissions();
            #[allow(clippy::permissions_set_readonly_false)]
            perms.set_readonly(false);
            std::fs::set_permissions(path, perms)?;
            std::fs::remove_file(path)
        }
        other => other,
    }
}
