//! The retention cleanup of task worktrees (Java `WorktreeCleanupJob` and
//! `WorktreeCleanupPlanner`): `<root>/<a>/<b>/<kind>-<id>` and the read-only reference worktrees
//! `<root>/_refs/task-<id>/<catalog id>` older than the retention days. When something cannot be
//! told, the folder stays. Paths are the configured ones; resolved (`canonicalize`) paths are
//! only compared, never handed to git or a delete.

use crate::jobs::config::WorktreeCleanupConfig;
use crate::jobs::fsview::{guarded_root, is_plain_dir, plain_dirs, try_job_lock};
use crate::log;
use crate::repo::GitCache;
use crate::worktree::{
    Discard, WorktreeKind, Worktrees, discard_ref_under_lock, is_git_locked, is_link, parse_kind,
};
use std::collections::HashSet;
use std::io;
use std::path::{Component, Path, PathBuf};
use std::time::{Duration, SystemTime};

const JOB_LOCK: &str = ".worktree-cleanup.lock";
/// Java `WorktreeService.REFS_DIR`.
const REFS_DIR: &str = "_refs";
const GITDIR_PREFIX: &str = "gitdir:";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Outcome {
    Removed,
    Active,
    TooNew,
    Busy,
    GitLocked,
    Unknown,
    Failed,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Round {
    /// Nothing was looked at, with Java's reason.
    Skipped(String),
    Done(Vec<(PathBuf, Outcome)>),
}

/// The ids of the tasks that are being worked on now (`GET /worker/active-worktree-tasks`).
pub type ActiveLookup<'a> = &'a dyn Fn() -> Result<HashSet<i64>, String>;

/// One round (Java `runOnce`). `now` is the clock of the first judgement; the judgement inside a
/// repo lock reads the clock and the folder times again. `Err` when the root or `repos-dir` is
/// refused, or the root cannot be locked or listed.
pub fn run_once(
    cfg: &WorktreeCleanupConfig,
    cache: &GitCache,
    home: &Path,
    active: ActiveLookup,
    now: SystemTime,
) -> Result<Round, String> {
    run(cfg, cache, home, active, now, &|_| {})
}

/// [`run_once`] with a step between a folder's first judgement and its repo lock, for tests.
fn run(
    cfg: &WorktreeCleanupConfig,
    cache: &GitCache,
    home: &Path,
    active: ActiveLookup,
    now: SystemTime,
    before_lock: &dyn Fn(&Path),
) -> Result<Round, String> {
    let Some(root) = guarded_root(&cfg.root, home, "worktree-root")? else {
        return Ok(Round::Done(Vec::new()));
    };
    guarded_root(&cache.repos_dir, home, "repos-dir")?;
    let lock_path = root.join(JOB_LOCK);
    let Some(_job_lock) =
        try_job_lock(&lock_path).map_err(|e| format!("{}: {e}", lock_path.display()))?
    else {
        return Ok(Round::Skipped(
            "같은 worktree-root를 다른 워커가 정리 중".to_string(),
        ));
    };
    let active = match active() {
        Ok(ids) => ids,
        Err(e) => {
            log::warn(&format!(
                "worktree 정리: 진행 중 작업 조회 실패 — 이번 회차 건너뜀 (fail-closed): {e}"
            ));
            return Ok(Round::Skipped("진행 중 작업 조회 실패".to_string()));
        }
    };
    let round = Cleanup {
        cfg,
        cache,
        worktrees: Worktrees { root: root.clone() },
        active: &active,
        before_lock,
    };
    let mut done = Vec::new();
    scan(&root, &mut |found| match found {
        Found::Candidate(c) => {
            let outcome = round.clean(&c, now);
            done.push((c.dir, outcome));
        }
        // only when empty: a plain remove_dir refuses anything else
        Found::EndOfTaskDir(dir) => {
            if parents_still_plain(&root, dir) && is_plain_dir(dir) {
                let _ = std::fs::remove_dir(dir);
            }
        }
    })?;
    Ok(Round::Done(done))
}

/// What [`run_once`] would do, without taking any lock, creating or deleting anything. It cannot
/// report [`Outcome::Busy`].
pub fn judge_only(
    cfg: &WorktreeCleanupConfig,
    repos_dir: &Path,
    home: &Path,
    active: &HashSet<i64>,
    now: SystemTime,
) -> Result<Vec<(PathBuf, Outcome)>, String> {
    let Some(root) = guarded_root(&cfg.root, home, "worktree-root")? else {
        return Ok(Vec::new());
    };
    guarded_root(repos_dir, home, "repos-dir")?;
    let mut judged = Vec::new();
    scan(&root, &mut |found| {
        let Found::Candidate(c) = found else {
            return;
        };
        let mut outcome = judge(
            c.task_id,
            active,
            last_activity(&c.dir),
            now,
            cfg.retention_days,
        );
        if outcome == Outcome::Removed {
            outcome = match c.shape {
                Shape::Reference if ref_source_key(&c.dir, repos_dir).is_err() => Outcome::Unknown,
                _ => lock_verdict(&c.dir),
            };
        }
        judged.push((c.dir, outcome));
    })?;
    Ok(judged)
}

/// Java's summary line of a finished round.
pub fn summary(done: &[(PathBuf, Outcome)], retention_days: u32, elapsed_ms: u128) -> String {
    let count = |o: Outcome| done.iter().filter(|(_, x)| *x == o).count();
    format!(
        "worktree 정리 완료 ({retention_days}일 기준, {elapsed_ms}ms) — 삭제 {} / 진행 중 {} / \
         기간 미달 {} / 사용 중(락) {} / git lock {} / 판단 불가 {} · 실패 {}",
        count(Outcome::Removed),
        count(Outcome::Active),
        count(Outcome::TooNew),
        count(Outcome::Busy),
        count(Outcome::GitLocked),
        count(Outcome::Unknown),
        count(Outcome::Failed),
    )
}

struct Candidate {
    dir: PathBuf,
    task_id: i64,
    shape: Shape,
}

enum Shape {
    Target {
        local_key: String,
        kind: WorktreeKind,
    },
    Reference,
}

enum Found<'a> {
    Candidate(Candidate),
    /// A `_refs/task-<id>` folder whose entries have all been visited.
    EndOfTaskDir(&'a Path),
}

/// Java `cleanUnder` and `cleanRefs`: every candidate, targets first, then the reference folders.
/// Only the root listing may fail; a folder below it that cannot be listed loses its own subtree.
fn scan(root: &Path, visit: &mut dyn FnMut(Found)) -> Result<(), String> {
    let top = plain_dirs(root).map_err(|e| format!("{}: {e}", root.display()))?;
    let mut refs = None;
    for a in top {
        let Some(owner) = name_of(&a) else { continue };
        // the job's own entries start with a dot; a repository below may too (".github")
        if owner.starts_with('.') {
            continue;
        }
        if owner == REFS_DIR {
            refs = Some(a);
            continue;
        }
        for b in plain_dirs_or_skip(&a) {
            let Some(repo) = name_of(&b) else { continue };
            let local_key = format!("{owner}/{repo}");
            for dir in plain_dirs_or_skip(&b) {
                let Some((kind, task_id)) = name_of(&dir).and_then(parse_kind) else {
                    continue;
                };
                visit(Found::Candidate(Candidate {
                    dir,
                    task_id,
                    shape: Shape::Target {
                        local_key: local_key.clone(),
                        kind,
                    },
                }));
            }
        }
    }
    let Some(refs) = refs else { return Ok(()) };
    for task_dir in plain_dirs_or_skip(&refs) {
        let Some((WorktreeKind::Task, task_id)) = name_of(&task_dir).and_then(parse_kind) else {
            continue;
        };
        for dir in plain_dirs_or_skip(&task_dir) {
            if !name_of(&dir).is_some_and(is_catalog_id) {
                continue;
            }
            visit(Found::Candidate(Candidate {
                dir,
                task_id,
                shape: Shape::Reference,
            }));
        }
        visit(Found::EndOfTaskDir(&task_dir));
    }
    Ok(())
}

fn name_of(path: &Path) -> Option<&str> {
    path.file_name()?.to_str()
}

/// Java `CATALOG_ID`: a positive decimal of at most 18 digits without a leading zero.
fn is_catalog_id(name: &str) -> bool {
    (1..=18).contains(&name.len())
        && !name.starts_with('0')
        && name.bytes().all(|b| b.is_ascii_digit())
}

fn plain_dirs_or_skip(dir: &Path) -> Vec<PathBuf> {
    // listed a while ago: it may have been swapped for a link since
    if !is_plain_dir(dir) {
        log::warn(&format!(
            "worktree 정리: 폴더가 아니거나 링크로 바뀌어 그 하위만 건너뜀 — {}",
            dir.display()
        ));
        return Vec::new();
    }
    plain_dirs(dir).unwrap_or_else(|e| {
        log::warn(&format!(
            "worktree 정리: 디렉터리를 읽지 못해 그 하위만 건너뜀 — {} ({e})",
            dir.display()
        ));
        Vec::new()
    })
}

struct Cleanup<'a> {
    cfg: &'a WorktreeCleanupConfig,
    cache: &'a GitCache,
    worktrees: Worktrees,
    active: &'a HashSet<i64>,
    before_lock: &'a dyn Fn(&Path),
}

impl Cleanup<'_> {
    fn judge(&self, c: &Candidate, now: SystemTime) -> Outcome {
        judge(
            c.task_id,
            self.active,
            last_activity(&c.dir),
            now,
            self.cfg.retention_days,
        )
    }

    /// Java `cleanOne` / `cleanRef`.
    fn clean(&self, c: &Candidate, now: SystemTime) -> Outcome {
        let first = self.judge(c, now);
        if first != Outcome::Removed {
            return first;
        }
        let (result, label) = match &c.shape {
            Shape::Target { local_key, kind } => {
                (self.clean_target(c, local_key, *kind), "worktree 정리 실패")
            }
            Shape::Reference => (self.clean_reference(c), "참조 worktree 정리 실패"),
        };
        result.unwrap_or_else(|e| {
            log::warn(&format!("{label}: {} ({e})", c.dir.display()));
            Outcome::Failed
        })
    }

    fn clean_target(
        &self,
        c: &Candidate,
        local_key: &str,
        kind: WorktreeKind,
    ) -> Result<Outcome, String> {
        self.under_repo_lock(c, local_key, || {
            self.worktrees.discard_under_lock(
                self.cache,
                local_key,
                kind,
                c.task_id,
                &self.cfg.branch_prefix,
            )
        })
    }

    fn clean_reference(&self, c: &Candidate) -> Result<Outcome, String> {
        let key = match ref_source_key(&c.dir, &self.cache.repos_dir) {
            Ok(key) => key,
            Err(e) => {
                log::warn(&format!(
                    "참조 worktree 원본 캐시를 확인할 수 없어 남김: {} ({e})",
                    c.dir.display()
                ));
                return Ok(Outcome::Unknown);
            }
        };
        let Some(key) = key else {
            // no known source: no repo lock and no git, but a locked folder still stays
            (self.before_lock)(&c.dir);
            let outcome = self.delete(c, || discard_ref_under_lock(self.cache, &c.dir, None))?;
            if outcome == Outcome::Removed {
                log::info(&format!(
                    "참조 worktree 원본 캐시를 찾지 못해 폴더만 지움: {}",
                    c.dir.display()
                ));
            }
            return Ok(outcome);
        };
        let cache_dir = self.cache.repos_dir.join(&key);
        self.under_repo_lock(c, &key, || {
            discard_ref_under_lock(self.cache, &c.dir, Some(&cache_dir))
        })
    }

    /// Takes the repo lock without waiting, judges again, then deletes.
    fn under_repo_lock(
        &self,
        c: &Candidate,
        key: &str,
        discard: impl FnOnce() -> Result<Discard, String>,
    ) -> Result<Outcome, String> {
        (self.before_lock)(&c.dir);
        let locked = self.cache.try_with_repo_lock(key, || {
            // a retry may have made the worktree again since the first judgement
            match self.judge(c, SystemTime::now()) {
                Outcome::Removed => self.delete(c, discard),
                again => Ok(again),
            }
        })?;
        Ok(locked.unwrap_or(Outcome::Busy))
    }

    /// The last looks before a delete: `git worktree lock`, then the folders above.
    fn delete(
        &self,
        c: &Candidate,
        discard: impl FnOnce() -> Result<Discard, String>,
    ) -> Result<Outcome, String> {
        let lock = lock_verdict(&c.dir);
        if lock != Outcome::Removed {
            return Ok(lock);
        }
        // a folder above that became a link since the listing would lead the delete elsewhere
        if !parents_still_plain(&self.worktrees.root, &c.dir) {
            return Err("상위 폴더가 링크이거나 폴더가 아니라 지우지 않음".to_string());
        }
        Ok(match discard()? {
            Discard::Removed | Discard::Absent => Outcome::Removed,
            Discard::GitLocked => Outcome::GitLocked,
        })
    }
}

/// Whether `git worktree lock` allows a delete: [`Outcome::Removed`], or why the folder stays.
/// Both the configured and the resolved path are asked, because a relative `gitdir` behind a
/// linked root only leads to the lock file from the resolved one.
fn lock_verdict(dir: &Path) -> Outcome {
    if is_git_locked(dir) {
        return Outcome::GitLocked;
    }
    match dir.canonicalize() {
        Ok(real) if is_git_locked(&real) => Outcome::GitLocked,
        Ok(_) => Outcome::Removed,
        Err(_) => Outcome::Unknown,
    }
}

/// Every level between `root` (which may be a link) and `dir` is still a real folder.
fn parents_still_plain(root: &Path, dir: &Path) -> bool {
    dir.ancestors()
        .skip(1)
        .take_while(|p| *p != root)
        .all(is_plain_dir)
}

/// Java `WorktreeCleanupPlanner.judge`; [`Outcome::Removed`] stands for "may be removed".
fn judge(
    task_id: i64,
    active: &HashSet<i64>,
    last_activity: Option<SystemTime>,
    now: SystemTime,
    retention_days: u32,
) -> Outcome {
    if active.contains(&task_id) {
        return Outcome::Active;
    }
    let Some(last) = last_activity else {
        return Outcome::Unknown;
    };
    let retention = Duration::from_secs(u64::from(retention_days) * 86_400);
    match now.checked_sub(retention) {
        Some(cutoff) if last <= cutoff => Outcome::Removed,
        _ => Outcome::TooNew,
    }
}

/// Java `lastActivity`: the later of the folder's and its `.git`'s modification time. `None` when
/// the folder time cannot be read, or `.git` fails other than by not being there.
fn last_activity(dir: &Path) -> Option<SystemTime> {
    let folder = std::fs::symlink_metadata(dir).ok()?.modified().ok()?;
    match std::fs::symlink_metadata(dir.join(".git")) {
        Ok(git) => Some(folder.max(git.modified().ok()?)),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Some(folder),
        Err(_) => None,
    }
}

/// "Not found" becomes `None`; any other error stays an error (it cannot be told).
fn there<T>(found: io::Result<T>) -> io::Result<Option<T>> {
    match found {
        Ok(value) => Ok(Some(value)),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(e) => Err(e),
    }
}

/// Java `refSourceKey`: the `<a>/<b>` of the cache a reference worktree was made from, read from
/// its `.git` file. `Ok(None)`: there is no source that can be trusted. `Err`: it cannot be told
/// (Java treats that like `None`), and the folder must stay.
fn ref_source_key(ref_dir: &Path, repos_dir: &Path) -> io::Result<Option<String>> {
    let Some(repos_real) = there(repos_dir.canonicalize())? else {
        return Ok(None);
    };
    let git_file = ref_dir.join(".git");
    match there(std::fs::symlink_metadata(&git_file))? {
        Some(m) if m.is_file() && !is_link(&m) => {}
        _ => return Ok(None),
    }
    let Some(text) = there(std::fs::read_to_string(&git_file))? else {
        return Ok(None);
    };
    let first = text.lines().next().unwrap_or("");
    let raw = first.strip_prefix(GITDIR_PREFIX).map_or("", str::trim);
    if raw.is_empty() {
        return Ok(None);
    }
    // git wrote a relative path from where the folder really is (reading only)
    let Some(from) = there(ref_dir.canonicalize())? else {
        return Ok(None);
    };
    let meta = normalized(&from.join(raw));
    let Some(dot_git) = meta
        .parent()
        .filter(|p| name_of(p) == Some("worktrees"))
        .and_then(Path::parent)
        .filter(|p| name_of(p) == Some(".git"))
    else {
        return Ok(None);
    };
    let Some(cache) = dot_git.parent() else {
        return Ok(None);
    };
    let Some(cache) = there(cache.canonicalize())? else {
        return Ok(None);
    };
    let Ok(below) = cache.strip_prefix(&repos_real) else {
        return Ok(None);
    };
    let mut parts = below.components();
    let (Some(owner), Some(repo), None) = (parts.next(), parts.next(), parts.next()) else {
        return Ok(None);
    };
    let (Some(owner), Some(repo)) = (owner.as_os_str().to_str(), repo.as_os_str().to_str()) else {
        return Err(io::Error::other("cache folder name is not UTF-8"));
    };
    if owner.starts_with('.') {
        return Ok(None);
    }
    match there(std::fs::symlink_metadata(cache.join(".git")))? {
        Some(m) if m.is_dir() && !is_link(&m) => Ok(Some(format!("{owner}/{repo}"))),
        _ => Ok(None),
    }
}

/// Java `Path.normalize`: `.` and `..` removed by text alone.
fn normalized(path: &Path) -> PathBuf {
    let mut out = PathBuf::new();
    for part in path.components() {
        match part {
            Component::CurDir => {}
            Component::ParentDir => match out.components().next_back() {
                Some(Component::Normal(_)) => {
                    out.pop();
                }
                Some(Component::RootDir) => {}
                _ => out.push(part),
            },
            _ => out.push(part),
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::jobs::config::DailyAt;

    fn make_old(folder: &Path) {
        let mut options = std::fs::OpenOptions::new();
        #[cfg(windows)]
        {
            use std::os::windows::fs::OpenOptionsExt;
            // FILE_WRITE_ATTRIBUTES; FILE_FLAG_BACKUP_SEMANTICS opens folders
            options.access_mode(0x0100).custom_flags(0x0200_0000);
        }
        #[cfg(not(windows))]
        options.read(true);
        let month_ago = SystemTime::now() - Duration::from_secs(30 * 86_400);
        options
            .open(folder)
            .unwrap()
            .set_modified(month_ago)
            .unwrap();
    }

    /// The repo lock is taken without waiting, so a test cannot make the round wait for another
    /// holder: the folder is made again in the step between the judgement and the lock instead.
    /// Without that step the same old folder is removed, so only the new folder time keeps it.
    #[test]
    fn rejudges_inside_the_repo_lock() {
        let base =
            std::env::temp_dir().join(format!("netis-worker-rs-rejudge-{}", std::process::id()));
        let dir = base.join("wt").join("acme").join("ghost").join("task-9");
        let cfg = WorktreeCleanupConfig {
            root: base.join("wt"),
            branch_prefix: "netismaker/".to_string(),
            at: DailyAt {
                hour: 2,
                minute: 30,
                second: 0,
            },
            retention_days: 7,
        };
        let cache = GitCache {
            repos_dir: base.join("repos"),
            github_pat: None,
            gitlab_token: None,
            lock_wait: Duration::from_secs(1),
            lock_poll: Duration::from_millis(10),
            git_timeout: Duration::from_secs(10),
        };
        let round = |before_lock: &dyn Fn(&Path)| {
            std::fs::create_dir_all(&dir).unwrap();
            make_old(&dir);
            run(
                &cfg,
                &cache,
                &base.join("home"),
                &|| Ok(HashSet::new()),
                SystemTime::now(),
                before_lock,
            )
        };

        let made_again = round(&|folder| {
            std::fs::remove_dir(folder).unwrap();
            std::fs::create_dir(folder).unwrap();
        });
        let kept = dir.is_dir();
        let untouched = round(&|_| {});
        let left = dir.is_dir();
        crate::worktree::remove_dir_no_follow(&base).unwrap();

        assert_eq!(
            made_again,
            Ok(Round::Done(vec![(dir.clone(), Outcome::TooNew)]))
        );
        assert!(kept);
        assert_eq!(
            untouched,
            Ok(Round::Done(vec![(dir.clone(), Outcome::Removed)]))
        );
        assert!(!left);
    }

    // ---- a parent folder swapped for a link during the round -------------------------------------

    struct Swap {
        base: PathBuf,
    }

    impl Swap {
        fn new(tag: &str) -> Swap {
            let base = std::env::temp_dir()
                .join(format!("netis-worker-rs-swap-{tag}-{}", std::process::id()));
            std::fs::create_dir_all(&base).unwrap();
            Swap { base }
        }

        fn path(&self, relative: &str) -> PathBuf {
            relative
                .split('/')
                .fold(self.base.clone(), |p, c| p.join(c))
        }

        /// A month old folder with a file in it.
        fn old_folder(&self, relative: &str) {
            let dir = self.path(relative);
            std::fs::create_dir_all(&dir).unwrap();
            std::fs::write(dir.join("keep.txt"), "keep").unwrap();
            make_old(&dir);
        }

        /// Moves `relative` away and puts a link to `target` in its place.
        fn swap(&self, relative: &str, target: &str) {
            let at = self.path(relative);
            std::fs::rename(&at, self.path("moved-away")).unwrap();
            let target = self.path(target);
            #[cfg(windows)]
            assert!(
                std::process::Command::new("cmd")
                    .args(["/c", "mklink", "/J"])
                    .arg(&at)
                    .arg(&target)
                    .output()
                    .unwrap()
                    .status
                    .success()
            );
            #[cfg(unix)]
            std::os::unix::fs::symlink(&target, &at).unwrap();
        }

        /// One round over `wt`; `hook` runs before the first locked (or unlocked) delete.
        fn round(&self, hook: &dyn Fn()) -> Vec<(PathBuf, Outcome)> {
            let cfg = WorktreeCleanupConfig {
                root: self.path("wt"),
                branch_prefix: "netismaker/".to_string(),
                at: DailyAt {
                    hour: 2,
                    minute: 30,
                    second: 0,
                },
                retention_days: 7,
            };
            let cache = GitCache {
                repos_dir: self.path("repos"),
                github_pat: None,
                gitlab_token: None,
                lock_wait: Duration::from_secs(1),
                lock_poll: Duration::from_millis(10),
                git_timeout: Duration::from_secs(10),
            };
            let done = std::cell::Cell::new(false);
            let round = run(
                &cfg,
                &cache,
                &self.path("home"),
                &|| Ok(HashSet::new()),
                SystemTime::now(),
                &|_| {
                    if !done.replace(true) {
                        hook();
                    }
                },
            );
            assert!(done.get(), "the hook did not run");
            match round {
                Ok(Round::Done(done)) => done,
                other => panic!("{other:?}"),
            }
        }
    }

    impl Drop for Swap {
        fn drop(&mut self) {
            let _ = crate::worktree::remove_dir_no_follow(&self.base);
        }
    }

    #[test]
    fn a_target_whose_parent_became_a_link_is_not_deleted() {
        for level in ["wt/acme", "wt/acme/ghost"] {
            let t = Swap::new("target");
            t.old_folder("wt/acme/ghost/task-9");
            t.old_folder("outside/ghost/task-9");
            t.old_folder("outside/task-9");
            let to = if level == "wt/acme" {
                "outside"
            } else {
                "outside/ghost"
            };
            let done = t.round(&|| t.swap(level, to));
            assert!(t.path("outside/ghost/task-9/keep.txt").is_file(), "{level}");
            assert!(t.path("outside/task-9/keep.txt").is_file(), "{level}");
            assert_eq!(
                done,
                vec![(t.path("wt/acme/ghost/task-9"), Outcome::Failed)]
            );
        }
    }

    #[test]
    fn a_reference_whose_parent_became_a_link_is_not_deleted() {
        // with a known source cache (under its repo lock) and without one
        for sourced in [true, false] {
            for (level, to) in [
                ("wt/_refs", "outside"),
                ("wt/_refs/task-1", "outside/task-1"),
            ] {
                let t = Swap::new("reference");
                t.old_folder("wt/_refs/task-1/1");
                t.old_folder("outside/task-1/1");
                if sourced {
                    let cache_git = t.path("repos/acme/widgets/.git");
                    std::fs::create_dir_all(&cache_git).unwrap();
                    let line = format!("gitdir: {}/worktrees/1\n", cache_git.display());
                    let dir = t.path("wt/_refs/task-1/1");
                    std::fs::write(dir.join(".git"), line).unwrap();
                    make_old(&dir.join(".git"));
                    make_old(&dir);
                }
                let done = t.round(&|| t.swap(level, to));
                let at = format!("{level}, sourced {sourced}");
                assert!(t.path("outside/task-1/1/keep.txt").is_file(), "{at}");
                assert_eq!(
                    done,
                    vec![(t.path("wt/_refs/task-1/1"), Outcome::Failed)],
                    "{at}"
                );
            }
        }
    }

    #[test]
    fn a_folder_swapped_for_a_link_before_it_is_listed_is_not_entered() {
        // at every level that is listed after the first candidate has been handled
        for (level, inside) in [
            ("wt/zeta", "outside/widgets/task-7"),
            ("wt/acme/zeta", "outside/task-7"),
            ("wt/_refs", "outside/task-7/1"),
        ] {
            let t = Swap::new("listing");
            t.old_folder("wt/acme/ghost/task-9");
            std::fs::create_dir_all(t.path(level)).unwrap();
            t.old_folder(inside);
            let done = t.round(&|| t.swap(level, "outside"));
            assert!(t.path(inside).join("keep.txt").is_file(), "{level}");
            assert_eq!(
                done,
                vec![(t.path("wt/acme/ghost/task-9"), Outcome::Removed)],
                "{level}"
            );
        }
    }

    // ---- what cannot be told ----------------------------------------------------------------------

    #[test]
    fn an_unreadable_time_is_unknown() {
        let bad = std::env::temp_dir().join("nul\0byte");
        assert_eq!(last_activity(&bad), None);
        assert_eq!(
            judge(
                1,
                &HashSet::new(),
                last_activity(&bad),
                SystemTime::now(),
                7
            ),
            Outcome::Unknown
        );
    }

    /// Unix only: a Windows folder cannot be made unlistable without changing its ACL.
    #[cfg(unix)]
    #[test]
    fn an_unlistable_folder_loses_only_its_own_subtree() {
        use std::os::unix::fs::PermissionsExt;
        let t = Swap::new("unlistable");
        t.old_folder("wt/acme/ghost/task-9");
        t.old_folder("wt/closed/ghost/task-8");
        let mode =
            |m| std::fs::set_permissions(t.path("wt/closed"), std::fs::Permissions::from_mode(m));
        mode(0o000).unwrap();
        let done = t.round(&|| {});
        mode(0o755).unwrap();
        assert_eq!(
            done,
            vec![(t.path("wt/acme/ghost/task-9"), Outcome::Removed)]
        );
        assert!(t.path("wt/closed/ghost/task-8/keep.txt").is_file());
    }
}
