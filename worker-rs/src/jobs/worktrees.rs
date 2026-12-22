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
        repos_real: resolved_dir(&cache.repos_dir),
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
            let _ = std::fs::remove_dir(dir);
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
    let repos_real = resolved_dir(repos_dir);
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
        // a reference worktree without a known source cache has no lock to honour
        let checks_lock = match c.shape {
            Shape::Target { .. } => true,
            Shape::Reference => ref_source_key(&c.dir, repos_real.as_deref()).is_some(),
        };
        if outcome == Outcome::Removed && checks_lock && is_git_locked(&c.dir) {
            outcome = Outcome::GitLocked;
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
    repos_real: Option<PathBuf>,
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
        let Some(key) = ref_source_key(&c.dir, self.repos_real.as_deref()) else {
            discard_ref_under_lock(self.cache, &c.dir, None)?;
            log::info(&format!(
                "참조 worktree 원본 캐시를 찾지 못해 폴더만 지움: {}",
                c.dir.display()
            ));
            return Ok(Outcome::Removed);
        };
        let cache_dir = self.cache.repos_dir.join(&key);
        self.under_repo_lock(c, &key, || {
            discard_ref_under_lock(self.cache, &c.dir, Some(&cache_dir))
        })
    }

    /// Takes the repo lock without waiting, judges again, then discards.
    fn under_repo_lock(
        &self,
        c: &Candidate,
        key: &str,
        discard: impl FnOnce() -> Result<Discard, String>,
    ) -> Result<Outcome, String> {
        (self.before_lock)(&c.dir);
        let locked = self.cache.try_with_repo_lock(key, || {
            // a retry may have made the worktree again since the first judgement
            let again = self.judge(c, SystemTime::now());
            if again != Outcome::Removed {
                return Ok(again);
            }
            Ok(match discard()? {
                Discard::Removed | Discard::Absent => Outcome::Removed,
                Discard::GitLocked => Outcome::GitLocked,
            })
        })?;
        Ok(locked.unwrap_or(Outcome::Busy))
    }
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

/// The resolved path of a folder, for comparisons; `None` when it is not there or not a folder.
fn resolved_dir(dir: &Path) -> Option<PathBuf> {
    dir.canonicalize().ok().filter(|real| real.is_dir())
}

/// Java `refSourceKey`: the `<a>/<b>` of the cache a reference worktree was made from, read from
/// its `.git` file. `None` when it cannot be trusted; the folder is then removed without git.
fn ref_source_key(ref_dir: &Path, repos_real: Option<&Path>) -> Option<String> {
    let repos_real = repos_real?;
    let git_file = ref_dir.join(".git");
    let meta_data = std::fs::symlink_metadata(&git_file).ok()?;
    if !meta_data.is_file() || is_link(&meta_data) {
        return None;
    }
    let text = std::fs::read_to_string(&git_file).ok()?;
    let raw = text.lines().next()?.strip_prefix(GITDIR_PREFIX)?.trim();
    if raw.is_empty() {
        return None;
    }
    let meta = normalized(&ref_dir.join(raw));
    let worktrees = meta.parent().filter(|p| name_of(p) == Some("worktrees"))?;
    let dot_git = worktrees.parent().filter(|p| name_of(p) == Some(".git"))?;
    let cache = dot_git.parent()?.canonicalize().ok()?;
    let mut below = cache.strip_prefix(repos_real).ok()?.components();
    let (owner, repo) = (below.next()?, below.next()?);
    if below.next().is_some() {
        return None;
    }
    let (owner, repo) = (owner.as_os_str().to_str()?, repo.as_os_str().to_str()?);
    if owner.starts_with('.') || !is_plain_dir(&cache.join(".git")) {
        return None;
    }
    Some(format!("{owner}/{repo}"))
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
}
