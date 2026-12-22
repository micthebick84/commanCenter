//! Which periodic jobs this worker owns (`WORKER_JOBS`) and their settings. Env names, defaults
//! and messages follow Java `WorkerProperties`, `UsageCollectProperties` and
//! `application-worker.yml`. A job's settings are read only when the job is named; a job switched
//! off by its `*_ENABLED` flag (or cron `-`) reads nothing else.

use crate::config::{bool_or_default, branch_prefix, get, int_or_default, worktree_root};
use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::time::Duration;
use time::{Date, Month};

/// Java `UsageCollectProperties.DEFAULT_COUNT_FROM`.
const DEFAULT_COUNT_FROM: &str = "2026-10-01";
/// Java `ClaudeCodeUsageCollector.INITIAL_DELAY`.
const USAGE_FIRST_DELAY: Duration = Duration::from_secs(60);
const DEFAULT_WORKTREE_CRON: &str = "0 30 2 * * *";
const DEFAULT_REPO_CACHE_CRON: &str = "0 0 3 * * *";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Job {
    Reconcile,
    DockerGc,
    Usage,
    WorktreeCleanup,
    RepoCacheCleanup,
}

impl Job {
    pub const ALL: [Job; 5] = [
        Job::Reconcile,
        Job::DockerGc,
        Job::Usage,
        Job::WorktreeCleanup,
        Job::RepoCacheCleanup,
    ];

    /// The name used in `WORKER_JOBS`.
    pub fn name(self) -> &'static str {
        match self {
            Job::Reconcile => "RECONCILE",
            Job::DockerGc => "DOCKER_GC",
            Job::Usage => "USAGE",
            Job::WorktreeCleanup => "WORKTREE_CLEANUP",
            Job::RepoCacheCleanup => "REPO_CACHE_CLEANUP",
        }
    }
}

/// A time of day (local), from a `second minute hour * * *` cron.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct DailyAt {
    pub hour: u8,
    pub minute: u8,
    pub second: u8,
}

#[derive(Debug, Clone, PartialEq)]
pub struct ReconcileConfig {
    pub interval: Duration,
}

#[derive(Debug, Clone, PartialEq)]
pub struct DockerGcConfig {
    pub interval: Duration,
    pub grace: Duration,
    pub keep_images: usize,
}

#[derive(Clone, PartialEq)]
pub struct UsageConfig {
    pub first_delay: Duration,
    pub interval: Duration,
    pub include_direct: bool,
    /// Trimmed, blanks dropped, not normalised.
    pub symphony_roots: Vec<String>,
    pub count_from: Date,
    /// `None` = not set.
    pub machine: Option<String>,
    pub max_bytes_per_run: u64,
    /// `USAGE_API_BASE_URL`, else `API_BASE_URL`.
    pub api_base_url: String,
    pub worktree_root: PathBuf,
}

// Hand-written: the URL may carry credentials.
impl std::fmt::Debug for UsageConfig {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("UsageConfig")
            .field("first_delay", &self.first_delay)
            .field("interval", &self.interval)
            .field("include_direct", &self.include_direct)
            .field("symphony_roots", &self.symphony_roots)
            .field("count_from", &self.count_from)
            .field("machine", &self.machine)
            .field("max_bytes_per_run", &self.max_bytes_per_run)
            .field("api_base_url", &crate::mask::mask(&self.api_base_url))
            .field("worktree_root", &self.worktree_root)
            .finish()
    }
}

#[derive(Debug, Clone, PartialEq)]
pub struct WorktreeCleanupConfig {
    pub root: PathBuf,
    pub branch_prefix: String,
    pub at: DailyAt,
    pub retention_days: u32,
}

#[derive(Debug, Clone, PartialEq)]
pub struct RepoCacheConfig {
    pub at: DailyAt,
    pub unused_days: u32,
    pub worktree_root: PathBuf,
}

#[derive(Debug, Clone, Default, PartialEq)]
pub struct JobsConfig {
    /// Named jobs that are not off, in the order of [`Job::ALL`].
    pub owned: Vec<Job>,
    /// Named jobs that are switched off, with the setting that did it.
    pub off: Vec<(Job, String)>,
    pub reconcile: Option<ReconcileConfig>,
    pub docker_gc: Option<DockerGcConfig>,
    pub usage: Option<UsageConfig>,
    pub worktrees: Option<WorktreeCleanupConfig>,
    pub repo_cache: Option<RepoCacheConfig>,
}

impl JobsConfig {
    /// The jobs named by `WORKER_JOBS` (none when unset) and their settings.
    pub fn from_env(
        env: &HashMap<String, String>,
        home: &Path,
        api_base_url: &str,
    ) -> Result<JobsConfig, String> {
        let jobs = parse_jobs(env)?;
        JobsConfig::load(env, home, api_base_url, &jobs)
    }

    /// The settings of `jobs`, whatever `WORKER_JOBS` says; the off switches still apply.
    pub fn load(
        env: &HashMap<String, String>,
        home: &Path,
        api_base_url: &str,
        jobs: &[Job],
    ) -> Result<JobsConfig, String> {
        let mut out = JobsConfig::default();
        for job in Job::ALL.into_iter().filter(|j| jobs.contains(j)) {
            let off = match job {
                Job::Reconcile => unless_disabled(env, "DEPLOY_RECONCILE_ENABLED", || {
                    out.reconcile = Some(reconcile(env)?);
                    Ok(None)
                })?,
                Job::DockerGc => unless_disabled(env, "DEPLOY_GC_ENABLED", || {
                    out.docker_gc = Some(docker_gc(env)?);
                    Ok(None)
                })?,
                Job::Usage => unless_disabled(env, "USAGE_COLLECT_ENABLED", || {
                    out.usage = Some(usage(env, home, api_base_url)?);
                    Ok(None)
                })?,
                Job::WorktreeCleanup => unless_disabled(env, "WORKTREE_CLEANUP_ENABLED", || {
                    let key = "WORKTREE_CLEANUP_CRON";
                    let Some(at) = daily_at(env, key, DEFAULT_WORKTREE_CRON)? else {
                        return Ok(Some(format!("{key}=-")));
                    };
                    out.worktrees = Some(worktree_cleanup(env, home, at)?);
                    Ok(None)
                })?,
                Job::RepoCacheCleanup => {
                    unless_disabled(env, "REPO_CACHE_CLEANUP_ENABLED", || {
                        let key = "REPO_CACHE_CLEANUP_CRON";
                        let Some(at) = daily_at(env, key, DEFAULT_REPO_CACHE_CRON)? else {
                            return Ok(Some(format!("{key}=-")));
                        };
                        out.repo_cache = Some(repo_cache(env, home, at)?);
                        Ok(None)
                    })?
                }
            };
            match off {
                Some(reason) => out.off.push((job, reason)),
                None => out.owned.push(job),
            }
        }
        Ok(out)
    }

    /// An owned job talks to docker.
    pub fn needs_docker(&self) -> bool {
        self.reconcile.is_some() || self.docker_gc.is_some()
    }
}

/// The off reason of a job: its `*_ENABLED` flag when false, else what `load` finds (`None` =
/// the job was loaded).
fn unless_disabled(
    env: &HashMap<String, String>,
    flag: &str,
    load: impl FnOnce() -> Result<Option<String>, String>,
) -> Result<Option<String>, String> {
    if bool_or_default(env, flag, true)? {
        load()
    } else {
        Ok(Some(format!("{flag}=false")))
    }
}

/// `WORKER_JOBS`: comma-separated names, trimmed and case-insensitive like `WORKER_KINDS`.
fn parse_jobs(env: &HashMap<String, String>) -> Result<Vec<Job>, String> {
    get(env, "WORKER_JOBS")
        .unwrap_or("")
        .split(',')
        .map(|part| part.trim().to_uppercase())
        .filter(|name| !name.is_empty())
        .map(|name| {
            Job::ALL
                .into_iter()
                .find(|j| j.name() == name)
                .ok_or_else(|| format!("WORKER_JOBS has an unknown job: {name}"))
        })
        .collect()
}

/// A number where zero or less means the default (Java record constructors); Java binds these as
/// `int`, so anything larger is refused.
fn count(env: &HashMap<String, String>, key: &str, default: u32) -> Result<u32, String> {
    let n = int_or_default(env, key, i64::from(default))?;
    i32::try_from(n)
        .map(i32::unsigned_abs)
        .map_err(|_| format!("{key} must be a whole number"))
}

/// A number with a lowest allowed value; below it is an error, not the default.
fn at_least(
    env: &HashMap<String, String>,
    key: &str,
    default: u32,
    min: i32,
    rule: &str,
) -> Result<u32, String> {
    let Some(raw) = get(env, key) else {
        return Ok(default);
    };
    let n: i32 = raw
        .parse()
        .map_err(|_| format!("{key} must be a whole number"))?;
    if n < min {
        return Err(format!("{key}{rule}: {n}"));
    }
    Ok(n.unsigned_abs())
}

/// `None` for `-` (job off). Only `second minute hour * * *` with plain numbers is taken.
fn daily_at(
    env: &HashMap<String, String>,
    key: &str,
    default: &str,
) -> Result<Option<DailyAt>, String> {
    let raw = get(env, key).unwrap_or(default);
    if raw == "-" {
        return Ok(None);
    }
    let number = |s: &str, max: u8| {
        s.bytes()
            .all(|b| b.is_ascii_digit())
            .then(|| s.parse::<u8>().ok())
            .flatten()
            .filter(|n| *n <= max)
    };
    let fields: Vec<&str> = raw.split_whitespace().collect();
    let at = match fields.as_slice() {
        [second, minute, hour, "*", "*", "*"] => {
            match (number(hour, 23), number(minute, 59), number(second, 59)) {
                (Some(hour), Some(minute), Some(second)) => Some(DailyAt {
                    hour,
                    minute,
                    second,
                }),
                _ => None,
            }
        }
        _ => None,
    };
    at.map(Some)
        .ok_or_else(|| format!("{key}은 '초 분 시 * * *' 또는 '-'이어야 한다: '{raw}'"))
}

/// `YYYY-MM-DD` naming a real day, as `LocalDate.parse` takes it.
fn parse_date(s: &str) -> Option<Date> {
    let shaped = s.len() == 10
        && s.bytes().enumerate().all(|(i, b)| match i {
            4 | 7 => b == b'-',
            _ => b.is_ascii_digit(),
        });
    if !shaped {
        return None;
    }
    let month = Month::try_from(s[5..7].parse::<u8>().ok()?).ok()?;
    Date::from_calendar_date(s[..4].parse().ok()?, month, s[8..].parse().ok()?).ok()
}

fn reconcile(env: &HashMap<String, String>) -> Result<ReconcileConfig, String> {
    let seconds = count(env, "DEPLOY_RECONCILE_INTERVAL_SEC", 300)?;
    Ok(ReconcileConfig {
        interval: Duration::from_secs(u64::from(seconds)),
    })
}

fn docker_gc(env: &HashMap<String, String>) -> Result<DockerGcConfig, String> {
    let minutes = |key: &str| -> Result<Duration, String> {
        Ok(Duration::from_secs(u64::from(count(env, key, 60)?) * 60))
    };
    Ok(DockerGcConfig {
        interval: minutes("DEPLOY_GC_INTERVAL_MIN")?,
        grace: minutes("DEPLOY_GC_ORPHAN_GRACE_MIN")?,
        keep_images: count(env, "DEPLOY_GC_KEEP_IMAGES", 1)? as usize,
    })
}

fn usage(
    env: &HashMap<String, String>,
    home: &Path,
    api_base_url: &str,
) -> Result<UsageConfig, String> {
    let interval = at_least(
        env,
        "USAGE_COLLECT_INTERVAL_SECONDS",
        300,
        30,
        "는 30 이상이어야 합니다",
    )?;
    let count_from = get(env, "USAGE_COLLECT_COUNT_FROM").unwrap_or(DEFAULT_COUNT_FROM);
    let count_from = parse_date(count_from).ok_or_else(|| {
        format!("USAGE_COLLECT_COUNT_FROM은 YYYY-MM-DD 형식이어야 합니다: {count_from}")
    })?;
    let megabytes = at_least(
        env,
        "USAGE_COLLECT_MAX_MB_PER_RUN",
        256,
        1,
        "은 1 이상이어야 합니다",
    )?;
    // Java `normalizeBaseUrl`: trim, drop trailing slashes, trim; nothing left = not set
    let own = get(env, "USAGE_API_BASE_URL")
        .map(|u| u.trim_end_matches('/').trim())
        .filter(|u| !u.is_empty());
    if own.is_some_and(|u| !u.starts_with("http://")) {
        // the value is not echoed: it can hold credentials
        return Err("USAGE_API_BASE_URL must start with http://".to_string());
    }
    Ok(UsageConfig {
        first_delay: USAGE_FIRST_DELAY,
        interval: Duration::from_secs(u64::from(interval)),
        include_direct: bool_or_default(env, "USAGE_COLLECT_INCLUDE_DIRECT", false)?,
        symphony_roots: get(env, "USAGE_COLLECT_SYMPHONY_ROOTS")
            .unwrap_or("")
            .split(',')
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string)
            .collect(),
        count_from,
        machine: get(env, "USAGE_COLLECT_MACHINE").map(str::to_string),
        max_bytes_per_run: u64::from(megabytes) * 1024 * 1024,
        api_base_url: own.unwrap_or(api_base_url).to_string(),
        worktree_root: worktree_root(env, home),
    })
}

fn worktree_cleanup(
    env: &HashMap<String, String>,
    home: &Path,
    at: DailyAt,
) -> Result<WorktreeCleanupConfig, String> {
    Ok(WorktreeCleanupConfig {
        root: worktree_root(env, home),
        branch_prefix: branch_prefix(env),
        at,
        retention_days: at_least(
            env,
            "WORKTREE_CLEANUP_RETENTION_DAYS",
            7,
            1,
            "는 1 이상이어야 한다",
        )?,
    })
}

fn repo_cache(
    env: &HashMap<String, String>,
    home: &Path,
    at: DailyAt,
) -> Result<RepoCacheConfig, String> {
    Ok(RepoCacheConfig {
        at,
        unused_days: count(env, "REPO_CACHE_CLEANUP_UNUSED_DAYS", 30)?,
        worktree_root: worktree_root(env, home),
    })
}
