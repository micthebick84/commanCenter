//! Task worktrees: the deploy worktree (Java `WorktreeService.createForDeploy` / `discard` for
//! the DEPLOY kind), the close's cleanup of every worktree kind of a task with its local
//! implementation branches (Java `TaskCloser.cleanupLocal` → `WorktreeService.discard`), the
//! folder name kinds (Java `WorktreeKind`), the discards under a held lock for the cleanup jobs
//! (Java `discardUnderLock` / `discardRefUnderLock`), and the link-safe recursive delete they use.

use crate::repo::{GitCache, git_argv, git_command, is_full_sha};
use crate::{contract, log, proc};
use std::ffi::OsStr;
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
        self.kind_dir(local_key, WorktreeKind::Deploy, task_id)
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
                remove_worktree(cache, Some(repo_dir), &dir, false, target_git)?;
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
        self.kind_dir(local_key, kind.kind(), task_id)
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
                remove_worktree(cache, Some(repo_dir), &dir, false, target_git)?;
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
        self.discard_kind(cache, repo_dir, local_key, kind.kind(), task_id, None);
    }

    /// Best effort cleanup after a deploy: `git worktree remove --force`, then a recursive delete
    /// that never follows links, then `git worktree prune`. Skipped when the worktree is
    /// `git worktree lock`ed. Failures are only logged.
    pub fn discard_deploy(&self, cache: &GitCache, repo_dir: &Path, local_key: &str, task_id: i64) {
        self.discard_kind(
            cache,
            repo_dir,
            local_key,
            WorktreeKind::Deploy,
            task_id,
            None,
        );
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
        for (kind, _) in KINDS {
            let branches = (kind == WorktreeKind::Task).then_some(branch_prefix);
            self.discard_kind(cache, repo_dir, local_key, kind, task_id, branches);
        }
    }

    /// Java `WorktreeService.discard` for one kind. `branch_prefix` is set for the implementation
    /// kind only: its local `<prefix>task-<id>` and `<prefix>task-<id>-*` branches go too.
    fn discard_kind(
        &self,
        cache: &GitCache,
        repo_dir: &Path,
        local_key: &str,
        kind: WorktreeKind,
        task_id: i64,
        branch_prefix: Option<&str>,
    ) {
        let dir = self.kind_dir(local_key, kind, task_id);
        let result = cache.with_repo_lock(local_key, || {
            discard_dir(cache, repo_dir, &dir, task_id, branch_prefix)
        });
        match result {
            Ok(Discard::Removed | Discard::Absent) => {}
            Ok(Discard::GitLocked) => log::info(&format!(
                "worktree 정리 건너뜀(git worktree lock): {}",
                dir.display()
            )),
            Err(e) => log::warn(&format!(
                "worktree 정리 실패(주기 정리가 다시 시도): {} ({e})",
                dir.display()
            )),
        }
    }

    /// Java `WorktreeService.discardUnderLock`: the caller holds the repo lock of `local_key`.
    /// The folder is `<root>/<local_key>/<kind prefix><task_id>`, the cache
    /// `<repos_dir>/<local_key>`; local branches go for [`WorktreeKind::Task`] only. A
    /// `git worktree lock`ed folder is left alone; leftovers after the delete are an error, and so
    /// is a folder that is a link or whose state cannot be read (see [`folder_present`]).
    pub fn discard_under_lock(
        &self,
        cache: &GitCache,
        local_key: &str,
        kind: WorktreeKind,
        task_id: i64,
        branch_prefix: &str,
    ) -> Result<Discard, String> {
        let dir = self.kind_dir(local_key, kind, task_id);
        let repo_dir = cache.repos_dir.join(local_key);
        folder_present(&dir)?;
        let branches = (kind == WorktreeKind::Task).then_some(branch_prefix);
        discard_dir(cache, &repo_dir, &dir, task_id, branches)
    }

    fn kind_dir(&self, local_key: &str, kind: WorktreeKind, task_id: i64) -> PathBuf {
        self.root
            .join(local_key)
            .join(format!("{}{task_id}", kind.prefix()))
    }
}

/// The in-lock body of a target worktree discard.
fn discard_dir(
    cache: &GitCache,
    repo_dir: &Path,
    dir: &Path,
    task_id: i64,
    branch_prefix: Option<&str>,
) -> Result<Discard, String> {
    let has_cache = has_git_dir(repo_dir);
    let present = std::fs::symlink_metadata(dir).is_ok();
    if present && is_git_locked(dir) {
        return Ok(Discard::GitLocked);
    }
    remove_worktree(cache, has_cache.then_some(repo_dir), dir, true, target_git)?;
    if let (true, Some(branch_prefix)) = (has_cache, branch_prefix) {
        delete_task_branches(cache, repo_dir, branch_prefix, task_id)?;
    }
    if present {
        log::info(&format!("worktree 정리: {}", dir.display()));
        Ok(Discard::Removed)
    } else {
        Ok(Discard::Absent)
    }
}

/// Java `WorktreeService.discardRefUnderLock`, for one read-only reference worktree. With a
/// `cache_dir` the caller holds that cache's repo lock. Without one (or when it has no `.git`:
/// the source cache is unknown) there is no lock check and no git, only the folder goes.
/// Reference worktrees are detached, so there is no branch to delete.
///
/// An error, with nothing deleted: `ref_dir` is a link or its state cannot be read
/// ([`folder_present`]), or it cannot be told whether `cache_dir` is a cache
/// ([`given_cache`]).
pub fn discard_ref_under_lock(
    cache: &GitCache,
    ref_dir: &Path,
    cache_dir: Option<&Path>,
) -> Result<Discard, String> {
    let present = folder_present(ref_dir)?;
    let cache_dir = given_cache(cache_dir)?;
    if present && cache_dir.is_some() && is_git_locked(ref_dir) {
        return Ok(Discard::GitLocked);
    }
    remove_worktree(cache, cache_dir, ref_dir, true, ref_git)?;
    if present {
        log::info(&format!("참조 worktree 정리: {}", ref_dir.display()));
        Ok(Discard::Removed)
    } else {
        Ok(Discard::Absent)
    }
}

/// The folder a new discard entry point is about to delete: `false` only when it is not there.
/// A link is refused, because `git worktree remove` follows it and deletes the worktree it
/// points at; so is any state that cannot be read.
fn folder_present(dir: &Path) -> Result<bool, String> {
    match std::fs::symlink_metadata(dir) {
        Ok(meta) if is_link(&meta) => Err(format!(
            "worktree 폴더가 링크라 지우지 않음: {}",
            dir.display()
        )),
        Ok(_) => Ok(true),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(false),
        Err(e) => Err(format!(
            "worktree 폴더 상태를 알 수 없어 지우지 않음: {} ({e})",
            dir.display()
        )),
    }
}

/// The given source cache of a reference worktree: with a plain `.git` folder it is used, without
/// any `.git` there is none. Anything else is unknown, and then nothing may be deleted.
fn given_cache(cache_dir: Option<&Path>) -> Result<Option<&Path>, String> {
    let Some(dir) = cache_dir else {
        return Ok(None);
    };
    let git_dir = dir.join(".git");
    let unknown = |why: String| {
        format!(
            "원본 캐시를 알 수 없어 지우지 않음: {} ({why})",
            git_dir.display()
        )
    };
    match std::fs::symlink_metadata(&git_dir) {
        Ok(meta) if meta.is_dir() && !is_link(&meta) => Ok(Some(dir)),
        Ok(_) => Err(unknown("폴더가 아님".to_string())),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(e) => Err(unknown(e.to_string())),
    }
}

/// Whether `dir` is a cache: it has a `.git` folder (not a link).
fn has_git_dir(dir: &Path) -> bool {
    std::fs::symlink_metadata(dir.join(".git"))
        .map(|m| m.is_dir())
        .unwrap_or(false)
}

/// Java `WorktreeKind`: what a folder `<root>/<local_key>/<prefix><task_id>` is for.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum WorktreeKind {
    Task,
    Deploy,
    Design,
    PatchBefore,
    PatchAfter,
}

/// The one table of folder prefixes, in the Java order.
const KINDS: [(WorktreeKind, &str); 5] = [
    (WorktreeKind::Task, "task-"),
    (WorktreeKind::Deploy, "deploy-"),
    (WorktreeKind::Design, "design-"),
    (WorktreeKind::PatchBefore, "patch-before-"),
    (WorktreeKind::PatchAfter, "patch-after-"),
];

impl WorktreeKind {
    /// Looked up by kind in [`KINDS`], so the order of the table and of the enum do not matter.
    fn prefix(self) -> &'static str {
        KINDS
            .iter()
            .find(|(kind, _)| *kind == self)
            .map(|(_, prefix)| *prefix)
            .expect("every kind has a row in KINDS")
    }
}

/// Java `WorktreeKind.parse`: exactly `<prefix><id>`, where the id is 1 to 18 ASCII digits with
/// no leading zero. Anything else is an unknown folder, which the cleanup never touches.
pub fn parse_kind(dir_name: &str) -> Option<(WorktreeKind, i64)> {
    let (kind, rest) = KINDS
        .iter()
        .find_map(|(kind, prefix)| Some((*kind, dir_name.strip_prefix(prefix)?)))?;
    let valid = (1..=18).contains(&rest.len())
        && !rest.starts_with('0')
        && rest.bytes().all(|b| b.is_ascii_digit());
    if !valid {
        return None;
    }
    Some((kind, rest.parse().ok()?))
}

/// What a discard did (Java `DiscardResult`).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Discard {
    Removed,
    Absent,
    /// `git worktree lock`ed (or its lock state cannot be read): left as it is.
    GitLocked,
}

/// Which of the two partial patch builds a worktree is for (Java `WorktreeKind.PATCH_BEFORE` /
/// `PATCH_AFTER`).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PatchKind {
    Before,
    After,
}

impl PatchKind {
    fn kind(self) -> WorktreeKind {
        match self {
            PatchKind::Before => WorktreeKind::PatchBefore,
            PatchKind::After => WorktreeKind::PatchAfter,
        }
    }

    /// The folder prefix, taken from [`KINDS`].
    fn prefix(self) -> &'static str {
        self.kind().prefix()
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

/// How [`remove_worktree`] calls git: the plain one for target worktrees, the no-prompt one for
/// reference worktrees (Java `TARGET_GIT` / `REF_GIT`). The exit code is not looked at; a git that
/// cannot run is an error.
type WorktreeGit = fn(&GitCache, &Path, &[&OsStr]) -> Result<(), String>;

fn target_git(cache: &GitCache, repo_dir: &Path, args: &[&OsStr]) -> Result<(), String> {
    let mut cmd = git_command();
    cmd.current_dir(repo_dir).args(args);
    proc::run_merged(&mut cmd, cache.git_timeout, None)
        .map(drop)
        .map_err(|e| e.to_string())
}

fn ref_git(cache: &GitCache, repo_dir: &Path, args: &[&OsStr]) -> Result<(), String> {
    let args = args
        .iter()
        .map(|a| a.to_string_lossy().into_owned())
        .collect();
    cache.run_ref_git(repo_dir, args).map(drop)
}

/// Java `removeWorktree`: detach from the cache (failure ignored), delete what is left, and for
/// `discard` fail on leftovers and prune.
fn remove_worktree(
    cache: &GitCache,
    cache_dir: Option<&Path>,
    dir: &Path,
    discard: bool,
    git: WorktreeGit,
) -> Result<(), String> {
    if let Some(cache_dir) = cache_dir
        && std::fs::symlink_metadata(dir).is_ok()
    {
        let args = [
            "worktree".as_ref(),
            "remove".as_ref(),
            "--force".as_ref(),
            dir.as_os_str(),
        ];
        if let Err(e) = git(cache, cache_dir, &args) {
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
        git(cache, cache_dir, &["worktree".as_ref(), "prune".as_ref()])?;
    }
    Ok(())
}

/// Java `isGitLocked`: true when the worktree's admin folder has a `locked` file; an unreadable
/// or unusual `.git` counts as locked (do not touch).
pub(crate) fn is_git_locked(dir: &Path) -> bool {
    let git_file = dir.join(".git");
    if is_absent(&git_file) {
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
    !is_absent(&meta.join("locked"))
}

/// "Not found" and nothing else: any other error means unknown.
fn is_absent(path: &Path) -> bool {
    std::fs::symlink_metadata(path).is_err_and(|e| e.kind() == io::ErrorKind::NotFound)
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
    let deleted = delete_tree_counted(path);
    (deleted.failures, deleted.first_error)
}

/// What [`delete_tree_counted`] did (Java `FileTrees.DeleteResult`, plus the first error).
#[derive(Debug, Default)]
pub struct Deleted {
    /// Total size of the regular files that were really deleted.
    pub freed_bytes: u64,
    /// Entries that could not be removed; not zero means something is left.
    pub failures: usize,
    pub first_error: Option<io::Error>,
}

impl Deleted {
    fn fail(&mut self, e: io::Error) {
        self.failures += 1;
        self.first_error.get_or_insert(e);
    }
}

/// Recursive delete that never follows links (also not one at the top) and keeps going after a
/// failure (Java `FileTrees.deleteTree`). A path that is already gone is not a failure.
pub fn delete_tree_counted(path: &Path) -> Deleted {
    let mut deleted = Deleted::default();
    delete_into(path, &mut deleted);
    deleted
}

fn delete_into(path: &Path, deleted: &mut Deleted) {
    let meta = match std::fs::symlink_metadata(path) {
        Ok(m) => m,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return,
        Err(e) => return deleted.fail(e),
    };
    if is_link(&meta) {
        // Removes the link itself. A directory link needs remove_dir on Windows.
        match std::fs::remove_file(path).or_else(|_| std::fs::remove_dir(path)) {
            Err(e) if e.kind() != io::ErrorKind::NotFound => deleted.fail(e),
            _ => {}
        }
        return;
    }
    if !meta.is_dir() {
        match remove_file_clearing_read_only(path) {
            Ok(()) => {
                if meta.is_file() {
                    deleted.freed_bytes += meta.len();
                }
            }
            Err(e) if e.kind() == io::ErrorKind::NotFound => {}
            Err(e) => deleted.fail(e),
        }
        return;
    }
    match std::fs::read_dir(path) {
        Ok(entries) => {
            for entry in entries {
                match entry {
                    Ok(entry) => delete_into(&entry.path(), deleted),
                    Err(e) => deleted.fail(e),
                }
            }
        }
        Err(e) => deleted.fail(e),
    }
    if let Err(e) = std::fs::remove_dir(path)
        && e.kind() != io::ErrorKind::NotFound
    {
        deleted.fail(e);
    }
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
