//! The cleanup of repository caches nobody has used for a long time (Java `RepoCacheCleanupJob`).
//!
//! A cache is `<repos>/<a>/<b>` with a `.git` folder and the `<b>.lock` file that
//! `withRepoLock` leaves next to it; without both it is not netisMaker's and is not touched.
//! It goes only when it was last used more than `unused_days` ago and no worktree holds it.
//! Inside the repo lock it is judged again and moved to `<repos>/.trash` by one rename; the trash
//! is emptied later, outside every repo lock. When something cannot be told, the cache stays.
//! Renames and deletes get the configured paths; resolved (`canonicalize`) paths are only for
//! reading and comparing.

use crate::jobs::config::RepoCacheConfig;
use crate::jobs::fsview::{
    Presence, guarded_root, is_plain_dir, normalized, plain_dirs, presence_following,
    presence_no_follow, there, try_job_lock,
};
use crate::log;
use crate::repo::GitCache;
use crate::worktree::{delete_tree_counted, is_link};
use std::io;
use std::path::{Path, PathBuf};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

/// Java `TRASH_DIR`; a repository owner cannot start with a dot.
const TRASH_DIR: &str = ".trash";
/// Java `JOB_LOCK`.
const JOB_LOCK: &str = ".repo-cache-cleanup.lock";
/// Java `GitRepoCache.LOCK_SUFFIX` / `LAST_USED_SUFFIX`.
const LOCK_SUFFIX: &str = ".lock";
const LAST_USED_SUFFIX: &str = ".last-used";
/// Java `GIT_ACTIVITY_FILES`, below the cache's `.git`.
const GIT_ACTIVITY_FILES: [&str; 6] = [
    "FETCH_HEAD",
    "HEAD",
    "index",
    "config",
    "logs/HEAD",
    "worktrees",
];

// The reasons of a holder that mean "could not look", not "is in use". The holder texts below are
// made from them, and the jobs check tool treats a holder with one of them as a failed check.
const LIST_UNREADABLE: &str = "목록 읽기 실패";
const META_UNREADABLE: &str = "메타 읽기 실패";
const GITDIR_UNREADABLE: &str = "gitdir 읽기 실패";
const GITDIR_UNRESOLVED: &str = "gitdir 경로 해석 실패";
const ROOT_UNREACHABLE: &str = "worktree-root 접근 불가";
const NO_PARENT: &str = "존재하는 상위 경로 없음";
const PARENT_UNCONFIRMED: &str = "상위 경로 존재 확인 불가";
const PARENT_UNRESOLVED: &str = "상위 경로 해석 실패";
pub const UNSEEN_REASONS: [&str; 8] = [
    LIST_UNREADABLE,
    META_UNREADABLE,
    GITDIR_UNREADABLE,
    GITDIR_UNRESOLVED,
    ROOT_UNREACHABLE,
    NO_PARENT,
    PARENT_UNCONFIRMED,
    PARENT_UNRESOLVED,
];

/// What the log says when [`run_once`] returns `None`.
pub const SKIPPED: &str = "레포 캐시 정리 건너뜀 — 같은 repos-dir을 다른 워커가 정리 중";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Outcome {
    Deleted,
    Recent,
    Busy,
    Worktree,
    Unknown,
    Failed,
}

/// Java `Result` of a round that was not skipped.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct Report {
    /// `<a>/<b>` and what became of it, for every folder looked at.
    pub outcomes: Vec<(String, Outcome)>,
    /// For [`Outcome::Worktree`]: the worktrees (or metadata entries, with why) that hold it.
    pub holders: Vec<(String, Vec<String>)>,
    /// Size of the files really deleted, leftovers of earlier rounds included.
    pub freed_bytes: u64,
    /// Entries of `.trash` that could not be deleted; the next round tries again.
    pub trash_left: usize,
}

/// One round (Java `runOnce`). `Ok(None)` when another worker is cleaning the same `repos-dir`.
/// `Err` when `repos-dir` is refused or cannot be listed, or `.trash` is not a real folder.
pub fn run_once(
    cfg: &RepoCacheConfig,
    cache: &GitCache,
    home: &Path,
    now: SystemTime,
) -> Result<Option<Report>, String> {
    run(cfg, cache, home, now, &NO_STEPS)
}

/// Places inside a round where a test can change the folders.
struct Steps<'a> {
    /// Between a cache's first judgement and its repo lock.
    before_lock: &'a dyn Fn(&str),
    /// Inside the repo lock, after the second judgement, before the looks that guard the rename.
    before_rename: &'a dyn Fn(&str),
    /// Before each entry of `.trash` is looked at and deleted.
    before_entry: &'a dyn Fn(&Path),
}

const NO_STEPS: Steps = Steps {
    before_lock: &|_| {},
    before_rename: &|_| {},
    before_entry: &|_| {},
};

/// [`run_once`] with [`Steps`].
fn run(
    cfg: &RepoCacheConfig,
    cache: &GitCache,
    home: &Path,
    now: SystemTime,
    steps: &Steps,
) -> Result<Option<Report>, String> {
    let Some(repos) = guarded_root(&cache.repos_dir, home, "repos-dir")? else {
        return Ok(Some(Report::default()));
    };
    let lock_path = repos.join(JOB_LOCK);
    let Some(_job_lock) =
        try_job_lock(&lock_path).map_err(|e| format!("{}: {e}", lock_path.display()))?
    else {
        return Ok(None);
    };
    // someone may have put a link or a file there: nothing is moved or deleted beyond it
    let trash = repos.join(TRASH_DIR);
    let _ = std::fs::create_dir_all(&trash);
    if !is_plain_dir(&trash) {
        return Err(bad_trash(&trash));
    }
    let round = Round::new(cfg, repos, now)?;
    let mut report = Report::default();
    for found in round.caches()? {
        let outcome = if found.is_ours() {
            round.clean(cache, &found, &mut report.holders, steps)
        } else {
            Outcome::Unknown
        };
        report.outcomes.push((found.key, outcome));
    }
    round.empty_trash(&mut report, steps)?;
    Ok(Some(report))
}

/// What [`run_once`] would do, without taking any lock, creating or deleting anything: what would
/// be deleted is marked [`Outcome::Deleted`]. It cannot report [`Outcome::Busy`].
pub fn judge_only(
    cfg: &RepoCacheConfig,
    repos_dir: &Path,
    home: &Path,
    now: SystemTime,
) -> Result<Report, String> {
    let mut report = Report::default();
    let Some(repos) = guarded_root(repos_dir, home, "repos-dir")? else {
        return Ok(report);
    };
    let trash = repos.join(TRASH_DIR);
    if presence_no_follow(&trash) != Presence::Absent && !is_plain_dir(&trash) {
        return Err(bad_trash(&trash));
    }
    let round = Round::new(cfg, repos, now)?;
    for found in round.caches()? {
        let outcome = if !found.is_ours() {
            Outcome::Unknown
        } else if let Some(kept) = round.judge(&found, &mut report.holders) {
            kept
        } else if round.require_cache_under(&found).is_ok() {
            Outcome::Deleted
        } else {
            Outcome::Failed
        };
        report.outcomes.push((found.key, outcome));
    }
    Ok(report)
}

/// Java's summary line of a finished round.
pub fn summary(r: &Report, unused_days: u32, elapsed_ms: u128) -> String {
    let count = |o: Outcome| r.outcomes.iter().filter(|(_, x)| *x == o).count();
    format!(
        "레포 캐시 정리 완료 ({unused_days}일 미사용 기준, {elapsed_ms}ms): 검사 {} · 삭제 {} \
         (해제 {}) · 건너뜀 — 최근 사용 {} / 사용 중(락) {} / worktree {} / 판단불가 {} · 실패 {} · \
         휴지통 잔여 {}",
        r.outcomes.len(),
        count(Outcome::Deleted),
        human_bytes(r.freed_bytes),
        count(Outcome::Recent),
        count(Outcome::Busy),
        count(Outcome::Worktree),
        count(Outcome::Unknown),
        count(Outcome::Failed),
        r.trash_left,
    )
}

/// Java's lines after the summary: why a cache was not reclaimed.
pub fn holder_lines(r: &Report) -> Vec<String> {
    r.holders
        .iter()
        .map(|(key, holders)| {
            format!(
                "레포 캐시 보존(worktree {}개가 사용 중): {key} ← {}",
                holders.len(),
                abbreviate(holders)
            )
        })
        .collect()
}

/// Java `humanBytes`; `%.1f` there rounds a tie up, so the tenths are counted in whole numbers.
pub fn human_bytes(n: u64) -> String {
    if n < 1024 {
        return format!("{n} B");
    }
    let n = u128::from(n);
    let mut unit = 1024u128;
    let mut name = "KB";
    for larger in ["MB", "GB", "TB"] {
        if n < unit * 1024 {
            break;
        }
        unit *= 1024;
        name = larger;
    }
    let tenths = (n * 20 + unit) / (unit * 2);
    format!("{}.{} {name}", tenths / 10, tenths % 10)
}

/// Java `abbreviate`: the first five, then how many more.
pub fn abbreviate(items: &[String]) -> String {
    let shown = items.len().min(5);
    let head = items[..shown].join(", ");
    match items.len() - shown {
        0 => head,
        more => format!("{head} 외 {more}개"),
    }
}

fn bad_trash(trash: &Path) -> String {
    format!("휴지통 경로가 디렉터리가 아님(링크?): {}", trash.display())
}

/// One `<a>/<b>` folder.
struct Found {
    key: String,
    owner: PathBuf,
    dir: PathBuf,
    /// `None` when a name is not UTF-8: no lock can be named for it.
    name: Option<String>,
}

impl Found {
    /// A clone with netisMaker's mark next to it. Looked at before any lock is taken, because
    /// taking the lock would make the lock file.
    fn is_ours(&self) -> bool {
        let Some(name) = &self.name else { return false };
        let mark = self.owner.join(format!("{name}{LOCK_SUFFIX}"));
        is_plain_dir(&self.dir.join(".git"))
            && std::fs::symlink_metadata(mark).is_ok_and(|m| m.is_file() && !is_link(&m))
    }
}

struct Round<'a> {
    cfg: &'a RepoCacheConfig,
    /// The configured `repos-dir` made absolute: what renames and deletes get.
    repos: PathBuf,
    /// The same folder resolved, to compare with.
    repos_real: PathBuf,
    /// Used before this: old enough. `None` (the clock cannot go back that far): nothing is.
    cutoff: Option<SystemTime>,
    /// Resolved `worktree-root`; `None` when it cannot be seen now.
    worktree_root: Option<PathBuf>,
}

impl<'a> Round<'a> {
    fn new(cfg: &'a RepoCacheConfig, repos: PathBuf, now: SystemTime) -> Result<Self, String> {
        let repos_real = repos
            .canonicalize()
            .map_err(|e| format!("{}: {e}", repos.display()))?;
        let unused = Duration::from_secs(u64::from(cfg.unused_days) * 86_400);
        Ok(Round {
            cfg,
            repos,
            repos_real,
            cutoff: now.checked_sub(unused),
            worktree_root: real_dir(&cfg.worktree_root),
        })
    }

    /// The real folders two levels down. Links are left out; an owner folder that cannot be
    /// listed loses only its own subtree.
    fn caches(&self) -> Result<Vec<Found>, String> {
        let owners =
            plain_dirs(&self.repos).map_err(|e| format!("{}: {e}", self.repos.display()))?;
        let mut found = Vec::new();
        for owner in owners {
            let Some(owner_name) = owner.file_name() else {
                continue;
            };
            let shown = owner_name.to_string_lossy().into_owned();
            // .trash and other entries of the jobs
            if shown.starts_with('.') {
                continue;
            }
            // listed a while ago: it may have been swapped for a link since
            if !is_plain_dir(&owner) {
                continue;
            }
            let dirs = match plain_dirs(&owner) {
                Ok(dirs) => dirs,
                Err(e) => {
                    log::warn(&format!(
                        "레포 캐시 목록 읽기 실패 {shown} (이 항목만 건너뜀): {e}"
                    ));
                    continue;
                }
            };
            for dir in dirs {
                let Some(repo) = dir.file_name() else {
                    continue;
                };
                let name = owner_name.to_str().and(repo.to_str()).map(str::to_string);
                found.push(Found {
                    key: format!("{shown}/{}", repo.to_string_lossy()),
                    owner: owner.clone(),
                    name,
                    dir,
                });
            }
        }
        Ok(found)
    }

    /// Java `judge`: `None` when the cache may go.
    fn judge(&self, c: &Found, holders: &mut Vec<(String, Vec<String>)>) -> Option<Outcome> {
        let Some(last) = last_used(&self.repos, &c.dir, &c.key) else {
            return Some(Outcome::Unknown);
        };
        if self.cutoff.is_none_or(|cutoff| last >= cutoff) {
            return Some(Outcome::Recent);
        }
        let live = live_worktrees(&c.dir, self.worktree_root.as_deref());
        if live.is_empty() {
            return None;
        }
        holders.push((c.key.clone(), live));
        Some(Outcome::Worktree)
    }

    /// Java `cleanOne`.
    fn clean(
        &self,
        cache: &GitCache,
        c: &Found,
        holders: &mut Vec<(String, Vec<String>)>,
        steps: &Steps,
    ) -> Outcome {
        // without the lock first: most caches end here and nobody has to wait
        if let Some(kept) = self.judge(c, holders) {
            return kept;
        }
        (steps.before_lock)(&c.key);
        let moved = self.require_cache_under(c).and_then(|()| {
            // the lock file is in the owner folder, which was just seen to be a real one
            cache.try_with_repo_lock(&c.key, || {
                // another worker may have started to use it since the first judgement
                match self.judge(c, holders) {
                    Some(kept) => Ok(kept),
                    None => {
                        (steps.before_rename)(&c.key);
                        self.move_to_trash(c).map(|()| Outcome::Deleted)
                    }
                }
            })
        });
        match moved {
            Ok(Some(outcome)) => outcome,
            Ok(None) => Outcome::Busy,
            Err(e) => {
                log::warn(&format!("레포 캐시 정리 실패 {}: {e}", c.key));
                Outcome::Failed
            }
        }
    }

    /// Java `requireCacheUnder`: two real folders below `repos-dir`, and nothing in between leads
    /// elsewhere.
    fn require_cache_under(&self, c: &Found) -> Result<(), String> {
        let expected = c
            .owner
            .file_name()
            .zip(c.dir.file_name())
            .map(|(owner, repo)| self.repos_real.join(owner).join(repo));
        if is_plain_dir(&c.owner) && is_plain_dir(&c.dir) && c.dir.canonicalize().ok() == expected {
            Ok(())
        } else {
            Err(format!(
                "repos-dir 하위 캐시 경로가 아님: {}",
                c.dir.display()
            ))
        }
    }

    /// `.trash` is still the real folder directly below `repos-dir`.
    fn require_trash(&self) -> Result<PathBuf, String> {
        let trash = self.repos.join(TRASH_DIR);
        let expected = self.repos_real.join(TRASH_DIR);
        if is_plain_dir(&trash) && trash.canonicalize().ok() == Some(expected) {
            Ok(trash)
        } else {
            Err(bad_trash(&trash))
        }
    }

    /// One rename, inside the repo lock: all of it moves or nothing does. No copy instead.
    fn move_to_trash(&self, c: &Found) -> Result<(), String> {
        self.require_cache_under(c)?;
        let trash = self.require_trash()?;
        let millis = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map_or(0, |d| d.as_millis());
        let dest = trash.join(format!("{}-{millis}", c.key.replace('/', "+")));
        std::fs::rename(&c.dir, &dest)
            .map_err(|e| format!("{} → {}: {e}", c.dir.display(), dest.display()))?;
        log::info(&format!(
            "레포 캐시 삭제: {} ({}일 넘게 미사용)",
            c.key, self.cfg.unused_days
        ));
        // left behind it does no harm: the next use writes it again
        let _ = std::fs::remove_file(self.repos.join(format!("{}{LAST_USED_SUFFIX}", c.key)));
        Ok(())
    }

    /// Outside every repo lock: what this round moved and what earlier ones could not delete
    /// (Java `deleteContained` for every direct child). Links are removed, never entered.
    fn empty_trash(&self, report: &mut Report, steps: &Steps) -> Result<(), String> {
        let trash = self.require_trash()?;
        let listed: io::Result<Vec<PathBuf>> = std::fs::read_dir(&trash)
            .and_then(|entries| entries.map(|e| e.map(|e| e.path())).collect());
        for entry in listed.map_err(|e| format!("{}: {e}", trash.display()))? {
            (steps.before_entry)(&entry);
            self.require_trash()?;
            let deleted = delete_tree_counted(&entry);
            report.freed_bytes += deleted.freed_bytes;
            if deleted.failures > 0 {
                report.trash_left += 1;
                log::warn(&format!(
                    "레포 캐시 휴지통 삭제 미완료 {} — {}개 항목 실패, 다음 회차 재시도",
                    entry.file_name().unwrap_or_default().to_string_lossy(),
                    deleted.failures
                ));
            }
        }
        Ok(())
    }
}

/// Java `lastUsed`: the latest time of the marker and the git metadata. `None` when none is there,
/// or one of them fails other than by not being there (it might be the recent one).
fn last_used(repos: &Path, dir: &Path, key: &str) -> Option<SystemTime> {
    let git = dir.join(".git");
    let marker = repos.join(format!("{key}{LAST_USED_SUFFIX}"));
    let mut latest = None;
    for path in std::iter::once(marker).chain(GIT_ACTIVITY_FILES.iter().map(|f| git.join(f))) {
        match there(std::fs::symlink_metadata(path).and_then(|m| m.modified())) {
            Ok(time) => latest = latest.max(time),
            Err(_) => return None,
        }
    }
    latest
}

/// Java `liveWorktrees`: what under `.git/worktrees` still holds the cache. A worktree is stale
/// only when both its `.git` file and its folder are confirmed gone, below a visible
/// `worktree-root`.
fn live_worktrees(dir: &Path, worktree_root: Option<&Path>) -> Vec<String> {
    let meta = dir.join(".git").join("worktrees");
    if presence_no_follow(&meta) == Presence::Absent {
        return Vec::new();
    }
    let entries: io::Result<Vec<PathBuf>> = std::fs::read_dir(&meta).and_then(|entries| {
        let mut paths = entries
            .map(|e| e.map(|e| e.path()))
            .collect::<io::Result<Vec<_>>>()?;
        paths.sort();
        Ok(paths)
    });
    match entries {
        Ok(entries) => entries
            .iter()
            .filter_map(|entry| holder(entry, worktree_root))
            .collect(),
        Err(_) => vec![format!("{} ({LIST_UNREADABLE})", meta.display())],
    }
}

/// Why one metadata entry holds the cache, or `None` when it does not.
fn holder(entry: &Path, worktree_root: Option<&Path>) -> Option<String> {
    let because = |why: &str| Some(format!("{} ({why})", entry.display()));
    let found = match there(std::fs::symlink_metadata(entry)) {
        Ok(Some(found)) => found,
        // pruned in the meantime
        Ok(None) => return None,
        Err(_) => return because(META_UNREADABLE),
    };
    // a link (a junction too) is not judged
    if is_link(&found) {
        return because("디렉터리 아님");
    }
    if found.is_file() {
        return None;
    }
    if !found.is_dir() {
        return because("디렉터리 아님");
    }
    if presence_no_follow(&entry.join("locked")) != Presence::Absent {
        return because("git worktree lock");
    }
    let Ok(text) = std::fs::read_to_string(entry.join("gitdir")) else {
        return because(GITDIR_UNREADABLE);
    };
    // Java `String.trim`
    let gitdir = text.trim_matches(|c| c <= ' ');
    if gitdir.is_empty() {
        return because("gitdir 비어 있음");
    }
    if gitdir.contains('\0') || (cfg!(windows) && gitdir.chars().any(|c| c < ' ')) {
        return because(GITDIR_UNRESOLVED);
    }
    let mut target: PathBuf = Path::new(gitdir).components().collect();
    if !target.is_absolute() {
        // git wrote it from where the folder really is (reading only)
        let Ok(from) = entry.canonicalize() else {
            return because(GITDIR_UNRESOLVED);
        };
        target = normalized(&unverbatim(from).join(&target));
    }
    let parent = target.parent();
    if presence_following(&target) != Presence::Absent {
        // the gitdir is the worktree's .git file; show the worktree folder
        let dot_git = target.file_name().is_some_and(|n| n == ".git");
        let shown = parent.filter(|_| dot_git).unwrap_or(&target);
        return Some(shown.display().to_string());
    }
    if let Some(parent) = parent.filter(|p| presence_following(p) != Presence::Absent) {
        return Some(parent.display().to_string());
    }
    let why = unconfirmed_absence(&target, worktree_root)?;
    Some(format!("{} ({why})", parent.unwrap_or(&target).display()))
}

/// Java `unconfirmedAbsence`: `None` when a missing worktree path can be believed, else why not.
/// Worktrees are all made below `worktree-root`, so the nearest ancestor that is there has to be
/// below it; otherwise the place itself may be out of sight (a volume that is not attached).
/// Unlike Java's `Files.notExists`, a link that is there but leads nowhere ends the search, so
/// that it holds the cache.
fn unconfirmed_absence(missing: &Path, worktree_root: Option<&Path>) -> Option<String> {
    let Some(root) = worktree_root else {
        return Some(ROOT_UNREACHABLE.to_string());
    };
    let absolute = std::path::absolute(missing).unwrap_or_else(|_| missing.to_path_buf());
    let absolute = normalized(&absolute);
    let nearest = absolute.ancestors().find(|p| {
        presence_following(p) != Presence::Absent || presence_no_follow(p) != Presence::Absent
    });
    let Some(p) = nearest else {
        return Some(NO_PARENT.to_string());
    };
    if presence_following(p) != Presence::Exists {
        return Some(format!("{PARENT_UNCONFIRMED}: {}", p.display()));
    }
    match p.canonicalize() {
        Ok(real) if real.starts_with(root) => None,
        Ok(_) => Some(format!(
            "worktree-root 밖 — 볼륨·링크 끊김?: {}",
            p.display()
        )),
        Err(_) => Some(format!("{PARENT_UNRESOLVED}: {}", p.display())),
    }
}

/// Java `realDirOrNull`: the resolved folder, or `None` when it is not set or cannot be seen.
fn real_dir(dir: &Path) -> Option<PathBuf> {
    if dir.to_string_lossy().trim().is_empty() {
        return None;
    }
    let real = std::path::absolute(dir).ok()?.canonicalize().ok()?;
    real.is_dir().then_some(real)
}

/// A resolved Windows path without its `\\?\` prefix, for joining and showing.
fn unverbatim(path: PathBuf) -> PathBuf {
    let Some(text) = path.to_str() else {
        return path;
    };
    match text.strip_prefix(r"\\?\") {
        Some(rest) => match rest.strip_prefix(r"UNC\") {
            Some(share) => PathBuf::from(format!(r"\\{share}")),
            None => PathBuf::from(rest),
        },
        None => path,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::jobs::config::DailyAt;

    struct Fixture {
        base: PathBuf,
    }

    impl Fixture {
        /// `repos/acme/widgets` with its lock file, a month old.
        fn new(tag: &str) -> Fixture {
            let base = std::env::temp_dir().join(format!(
                "netis-worker-rs-repo-cache-{tag}-{}",
                std::process::id()
            ));
            let f = Fixture { base };
            for root in ["repos", "outside"] {
                f.cache_under(&format!("{root}/acme/widgets"));
            }
            std::fs::write(f.path("repos/acme/widgets.lock"), "").unwrap();
            f
        }

        fn path(&self, relative: &str) -> PathBuf {
            relative
                .split('/')
                .fold(self.base.clone(), |p, c| p.join(c))
        }

        fn cache_under(&self, relative: &str) {
            let head = self.path(relative).join(".git").join("HEAD");
            std::fs::create_dir_all(head.parent().unwrap()).unwrap();
            std::fs::write(&head, "ref").unwrap();
            let month_ago = SystemTime::now() - Duration::from_secs(31 * 86_400);
            std::fs::OpenOptions::new()
                .write(true)
                .open(&head)
                .unwrap()
                .set_modified(month_ago)
                .unwrap();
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

        /// One round; `hook` runs between the first judgement and the lock of the cache.
        fn round(&self, hook: &dyn Fn()) -> Result<Option<Report>, String> {
            let ran = std::cell::Cell::new(false);
            let round = self.round_with(&Steps {
                before_lock: &|key| {
                    assert_eq!(key, "acme/widgets");
                    ran.set(true);
                    hook();
                },
                ..NO_STEPS
            });
            assert!(ran.get(), "the hook did not run");
            round
        }

        fn round_with(&self, steps: &Steps) -> Result<Option<Report>, String> {
            let cfg = RepoCacheConfig {
                at: DailyAt {
                    hour: 3,
                    minute: 0,
                    second: 0,
                },
                unused_days: 30,
                worktree_root: self.path("wt"),
            };
            let cache = GitCache {
                repos_dir: self.path("repos"),
                github_pat: None,
                gitlab_token: None,
                lock_wait: Duration::from_secs(1),
                lock_poll: Duration::from_millis(10),
                git_timeout: Duration::from_secs(10),
            };
            run(&cfg, &cache, &self.path("home"), SystemTime::now(), steps)
        }

        fn outcome(&self, hook: &dyn Fn()) -> Outcome {
            let report = self.round(hook).unwrap().unwrap();
            assert_eq!(report.outcomes.len(), 1);
            report.outcomes[0].1
        }
    }

    impl Drop for Fixture {
        fn drop(&mut self) {
            let _ = crate::worktree::remove_dir_no_follow(&self.base);
        }
    }

    #[test]
    fn without_a_step_between_the_cache_is_deleted() {
        let f = Fixture::new("control");
        assert_eq!(f.outcome(&|| {}), Outcome::Deleted);
        assert!(!f.path("repos/acme/widgets").exists());
    }

    #[test]
    fn a_cache_used_between_the_judgement_and_the_lock_stays() {
        let f = Fixture::new("used");
        let marker = f.path("repos/acme/widgets.last-used");
        let outcome = f.outcome(&|| std::fs::write(&marker, "now").unwrap());
        assert_eq!(outcome, Outcome::Recent);
        assert!(f.path("repos/acme/widgets/.git/HEAD").is_file());
    }

    #[test]
    fn a_worktree_added_between_the_judgement_and_the_lock_keeps_the_cache() {
        let f = Fixture::new("added");
        let entry = f.path("repos/acme/widgets/.git/worktrees/task-1");
        let outcome = f.outcome(&|| {
            std::fs::create_dir_all(&entry).unwrap();
            std::fs::write(entry.join("locked"), "").unwrap();
        });
        // the new metadata folder is itself a recent use
        assert_eq!(outcome, Outcome::Recent);
        assert!(f.path("repos/acme/widgets/.git/HEAD").is_file());
    }

    #[test]
    fn a_folder_swapped_for_a_link_before_the_lock_is_not_moved() {
        for (level, to) in [
            ("repos/acme", "outside/acme"),
            ("repos/acme/widgets", "outside/acme/widgets"),
        ] {
            let f = Fixture::new("swapped");
            assert_eq!(f.outcome(&|| f.swap(level, to)), Outcome::Failed, "{level}");
            assert!(
                f.path("outside/acme/widgets/.git/HEAD").is_file(),
                "{level}"
            );
            // no lock file was made beyond the link
            assert!(!f.path("outside/acme/widgets.lock").exists(), "{level}");
            let trash = std::fs::read_dir(f.path("repos/.trash")).unwrap().count();
            assert_eq!(trash, 0, "{level}");
        }
    }

    #[test]
    fn a_trash_swapped_for_a_link_gets_nothing_and_is_not_emptied() {
        let f = Fixture::new("trash");
        std::fs::write(f.path("outside/keep.txt"), "keep").unwrap();
        let round = f.round(&|| f.swap("repos/.trash", "outside"));
        assert!(round.is_err(), "{round:?}");
        assert!(f.path("repos/acme/widgets/.git/HEAD").is_file());
        assert!(f.path("outside/keep.txt").is_file());
        assert!(f.path("outside/acme/widgets/.git/HEAD").is_file());
        assert_eq!(std::fs::read_dir(f.path("outside")).unwrap().count(), 2);
    }

    /// The repo lock is held in the owner folder, and Windows refuses to rename a folder with an
    /// open file in it: only the cache folder can be swapped there, Unix can swap both.
    #[test]
    fn a_folder_swapped_for_a_link_right_before_the_rename_is_not_moved() {
        let owner = ("repos/acme", "outside/acme");
        let cache = ("repos/acme/widgets", "outside/acme/widgets");
        let levels = if cfg!(windows) {
            vec![cache]
        } else {
            vec![owner, cache]
        };
        for (level, to) in levels {
            let f = Fixture::new("rename");
            let ran = std::cell::Cell::new(false);
            let report = f.round_with(&Steps {
                before_rename: &|_| {
                    ran.set(true);
                    f.swap(level, to);
                },
                ..NO_STEPS
            });
            assert!(ran.get(), "the step did not run");
            let report = report.unwrap().unwrap();
            let want = [("acme/widgets".to_string(), Outcome::Failed)];
            assert_eq!(report.outcomes, want, "{level}");
            // the link is still where it was put, and what it leads to is whole
            assert!(f.path(level).exists(), "{level}");
            assert!(
                f.path("outside/acme/widgets/.git/HEAD").is_file(),
                "{level}"
            );
            let trash = std::fs::read_dir(f.path("repos/.trash")).unwrap().count();
            assert_eq!(trash, 0, "{level}");
        }
    }

    #[test]
    fn a_trash_swapped_for_a_link_between_two_entries_deletes_nothing_outside() {
        let f = Fixture::new("entries");
        // the same names on both sides: a path through the link would find these
        for name in ["a", "b"] {
            for root in ["repos/.trash", "outside"] {
                let dir = f.path(&format!("{root}/{name}"));
                std::fs::create_dir_all(&dir).unwrap();
                std::fs::write(dir.join("pack"), "x").unwrap();
            }
        }
        // nothing to move in this round: only the leftovers
        std::fs::remove_file(f.path("repos/acme/widgets.lock")).unwrap();
        let seen = std::cell::Cell::new(0);
        let round = f.round_with(&Steps {
            before_entry: &|_| {
                seen.set(seen.get() + 1);
                if seen.get() == 2 {
                    f.swap("repos/.trash", "outside");
                }
            },
            ..NO_STEPS
        });
        assert!(seen.get() >= 2, "the step did not run twice");
        assert!(f.path("outside/a/pack").is_file());
        assert!(f.path("outside/b/pack").is_file());
        assert!(round.is_err(), "{round:?}");
    }

    /// Unix cannot produce this: `/` is always there, and a relative path is made absolute.
    #[cfg(windows)]
    #[test]
    fn a_path_with_no_ancestor_at_all_holds() {
        let missing = ('A'..='Z')
            .map(|letter| PathBuf::from(format!(r"{letter}:\")))
            .find(|drive| presence_following(drive) == Presence::Absent)
            .expect("a drive letter that is not used");
        let root = std::env::temp_dir().canonicalize().unwrap();
        assert_eq!(
            unconfirmed_absence(&missing.join("wt").join("task-1"), Some(&root)),
            Some("존재하는 상위 경로 없음".to_string())
        );
    }

    #[test]
    fn a_time_that_cannot_be_read_is_unknown() {
        let bad = std::env::temp_dir().join("nul\0byte");
        assert_eq!(last_used(&bad, &bad, "a/b"), None);
    }

    #[test]
    fn a_resolved_path_loses_its_verbatim_prefix() {
        for (from, to) in [
            (r"\\?\C:\fake\repos", r"C:\fake\repos"),
            (r"\\?\UNC\server\share\repos", r"\\server\share\repos"),
            ("/fake/repos", "/fake/repos"),
        ] {
            assert_eq!(unverbatim(PathBuf::from(from)), PathBuf::from(to));
        }
    }
}
