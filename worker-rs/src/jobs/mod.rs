//! The periodic jobs this worker takes over from the Java worker (named by `WORKER_JOBS`) and the
//! threads that run them: one per group (docker: status check and cleanup / usage / the two daily
//! cleanups), only for groups with a job. A round that fails or panics ends that round only; the
//! wrapper texts follow the Java methods (`DeployReconcileJob.reconcile`, `DockerGcJob.reap`,
//! `ClaudeCodeUsageCollector.collect`, `WorktreeCleanupJob.cleanup`,
//! `RepoCacheCleanupJob.cleanup`).

pub mod config;
pub mod docker_cli;
pub mod docker_gc;
pub mod fsview;
pub mod reconcile;
pub mod repo_cache;
pub mod schedule;

pub mod usage;
pub mod worktrees;

use crate::api::ApiClient;
use crate::config::DeployConfig;
use crate::dns::Cloudflare;
use crate::docker::Docker;
use crate::log;
use crate::mask::{mask, mask_note};
use crate::repo::GitCache;
use crate::runner::{DockerSetup, Level, StartupLine, docker_for};
use config::{DailyAt, DockerGcConfig, Job, JobsConfig, UsageConfig};
use schedule::{Clock, next_daily, next_period};
use std::collections::HashMap;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::PathBuf;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::thread::JoinHandle;
use std::time::{Duration, Instant, SystemTime};
use time::OffsetDateTime;

/// How often a job thread looks at the clock and the stop flag.
const TICK: Duration = Duration::from_millis(50);
const ALIVE_EVERY: Duration = Duration::from_secs(3600);
/// A daily round is never due later than a day after the wall clock (the hour is leeway); a next
/// time further ahead was computed while the clock ran ahead.
const MAX_DAILY_WAIT: time::Duration = time::Duration::hours(25);

/// What the job threads work with; they outlive the borrow of the run loop, so all is owned.
pub struct JobsContext {
    pub cfg: JobsConfig,
    pub worker_id: String,
    pub api_base_url: String,
    pub api_key: String,
    /// Needed by the docker jobs.
    pub deploy: Option<DeployConfig>,
    pub docker_setup: Option<DockerSetup>,
    pub cache: GitCache,
    pub home: PathBuf,
    pub env: HashMap<String, String>,
    pub hostname: String,
    pub clock: Arc<dyn Clock>,
    /// Writes the line said when the loop of a group dies (the error log).
    pub on_loop_fault: fn(&str),
}

pub struct JobThreads {
    threads: Vec<(&'static str, JoinHandle<()>)>,
}

impl JobThreads {
    /// The groups a thread was started for (`docker`, `usage`, `cleanup`).
    pub fn groups(&self) -> Vec<&'static str> {
        self.threads.iter().map(|(group, _)| *group).collect()
    }

    /// Waits up to `max` for the threads to end (the caller has set `stop`). A thread still in a
    /// long round is left behind and ends with the process. A cleanup cut off that way is safe:
    /// what it leaves is taken again by the next round.
    pub fn wait_up_to(self, max: Duration) {
        let end = Instant::now() + max;
        while Instant::now() < end && !self.threads.iter().all(|(_, t)| t.is_finished()) {
            std::thread::sleep(TICK);
        }
        for (_, thread) in self.threads {
            if thread.is_finished() {
                // a panic was caught inside the thread
                let _ = thread.join();
            }
        }
    }
}

/// Starts one thread per group that has a job. The first run times are counted from this call.
pub fn spawn(ctx: JobsContext, stop: Arc<AtomicBool>) -> JobThreads {
    let ctx = Arc::new(ctx);
    let mut threads = Vec::new();
    let cfg = &ctx.cfg;
    if cfg.needs_docker() {
        let started = ctx.clock.mono();
        start(
            &mut threads,
            "docker",
            "도커",
            &ctx,
            &stop,
            move |c, stop| docker_loop(c, stop, started),
        );
    }
    if cfg.usage.is_some() {
        let started = ctx.clock.mono();
        start(
            &mut threads,
            "usage",
            "사용량",
            &ctx,
            &stop,
            move |c, stop| usage_loop(c, stop, started),
        );
    }
    if cfg.worktrees.is_some() || cfg.repo_cache.is_some() {
        let started = ctx.clock.wall();
        start(
            &mut threads,
            "cleanup",
            "삭제",
            &ctx,
            &stop,
            move |c, stop| cleanup_loop(c, stop, started),
        );
    }
    JobThreads { threads }
}

/// A thread named `jobs-<group>`. A panic of the loop itself (outside a round) ends this group
/// only and is said once; the process goes on.
fn start(
    threads: &mut Vec<(&'static str, JoinHandle<()>)>,
    group: &'static str,
    label: &'static str,
    ctx: &Arc<JobsContext>,
    stop: &Arc<AtomicBool>,
    body: impl FnOnce(&JobsContext, &AtomicBool) + Send + 'static,
) {
    let (ctx, stop) = (ctx.clone(), stop.clone());
    let spawned = std::thread::Builder::new()
        .name(format!("jobs-{group}"))
        .spawn(move || {
            if catch_unwind(AssertUnwindSafe(|| body(&ctx, &stop))).is_err() {
                (ctx.on_loop_fault)(&loop_fault_line(label));
            }
        });
    match spawned {
        Ok(thread) => threads.push((group, thread)),
        Err(e) => log::error(&format!("주기 작업 스레드를 만들지 못함({label}): {e}")),
    }
}

/// The error line of a group whose loop (not a round) panicked.
pub fn loop_fault_line(group: &str) -> String {
    format!("주기 작업 스레드가 중단됨({group}) — 워커를 다시 띄울 때까지 이 묶음은 돌지 않는다")
}

/// Computes `next` again when it lies out of reach: the wall clock ran ahead and was set back,
/// and waiting for the stored time would stop the job until that date.
fn keep_in_reach(job: Job, next: &mut OffsetDateTime, wall: OffsetDateTime, at: DailyAt) {
    if *next - wall > MAX_DAILY_WAIT {
        *next = next_daily(wall, at);
        log::info(&format!(
            "주기 작업 {}: 시계가 뒤로 바뀌어 다음 실행 시각을 다시 잡음",
            job.name()
        ));
    }
}

/// One round of `job`; a panic ends the round only (the panic hook has logged it).
fn round(job: Job, f: impl FnOnce()) {
    if catch_unwind(AssertUnwindSafe(f)).is_err() {
        log::warn(&format!(
            "주기 작업 {} 회차가 중단됨(다음 주기에 다시)",
            job.name()
        ));
    }
}

fn stopped(stop: &AtomicBool) -> bool {
    stop.load(Ordering::Relaxed)
}

fn api(ctx: &JobsContext, base_url: &str) -> ApiClient {
    ApiClient::new(base_url, &ctx.api_key, &ctx.worker_id, &[])
}

/// The docker of one round, built like the deploy runtime's.
fn docker(ctx: &JobsContext, cfg: &DeployConfig) -> Docker {
    docker_for(cfg, ctx.docker_setup.as_ref())
}

/// Status check and cleanup, each at a fixed rate from the start; the check goes first.
fn docker_loop(ctx: &JobsContext, stop: &AtomicBool, started: Instant) {
    let Some(deploy) = &ctx.deploy else {
        log::error("주기 작업 스레드를 시작하지 못함(도커): 도커 설정이 없음");
        return;
    };
    let api = api(ctx, &ctx.api_base_url);
    let mut alive = Alive::default();
    let mut reconcile = ctx
        .cfg
        .reconcile
        .as_ref()
        .map(|c| (c.interval, next_period(started, c.interval, started)));
    let mut gc = ctx
        .cfg
        .docker_gc
        .as_ref()
        .map(|c| (c, next_period(started, c.interval, started)));
    while !stopped(stop) {
        if let Some((interval, next)) = &mut reconcile
            && ctx.clock.mono() >= *next
        {
            round(Job::Reconcile, || {
                if let Some(seen) = reconcile::run_once(&api, &docker(ctx, deploy))
                    && let Some(line) = alive.line(seen, ctx.clock.mono())
                {
                    log::info(&line);
                }
            });
            // outside the round: a round that panics must not run again at once
            *next = next_period(started, *interval, ctx.clock.mono());
        }
        if let Some((cfg, next)) = &mut gc
            && !stopped(stop)
            && ctx.clock.mono() >= *next
        {
            round(Job::DockerGc, || gc_round(ctx, &api, deploy, cfg));
            *next = next_period(started, cfg.interval, ctx.clock.mono());
        }
        std::thread::sleep(TICK);
    }
}

fn gc_round(ctx: &JobsContext, api: &ApiClient, deploy: &DeployConfig, cfg: &DockerGcConfig) {
    let docker = docker(ctx, deploy);
    let dns = deploy.dns.as_ref().map(Cloudflare::new);
    let inputs = docker_gc::GcInputs {
        docker: &docker,
        dns: dns.as_ref(),
        base_domain: &deploy.base_domain,
        slug_suffix: &deploy.slug_suffix,
    };
    docker_gc::run_once(api, &inputs, cfg, OffsetDateTime::now_utc());
}

/// Java `FixedDelayTask`: the first round after `first_delay`, then `interval` after the end of
/// the round before.
fn usage_loop(ctx: &JobsContext, stop: &AtomicBool, started: Instant) {
    let Some(cfg) = &ctx.cfg.usage else { return };
    let collector = usage::Collector {
        cfg: cfg.clone(),
        home: ctx.home.clone(),
        env: ctx.env.clone(),
        repos_dir: ctx.cache.repos_dir.clone(),
        api: api(ctx, &cfg.api_base_url),
        hostname: ctx.hostname.clone(),
    };
    let max_mb = cfg.max_bytes_per_run / (1024 * 1024);
    let mut next = started + cfg.first_delay;
    while !stopped(stop) {
        if ctx.clock.mono() >= next {
            round(Job::Usage, || {
                emit(usage_line(&collector.run_once(), max_mb));
            });
            next = ctx.clock.mono() + cfg.interval;
        }
        std::thread::sleep(TICK);
    }
}

/// The two daily cleanups, one after the other. A time that passed while the worker was not
/// running is not caught up; one that passed while the PC slept runs once on waking.
fn cleanup_loop(ctx: &JobsContext, stop: &AtomicBool, started: OffsetDateTime) {
    let mut worktrees = ctx
        .cfg
        .worktrees
        .as_ref()
        .map(|c| (c, next_daily(started, c.at)));
    let mut repo_cache = ctx
        .cfg
        .repo_cache
        .as_ref()
        .map(|c| (c, next_daily(started, c.at)));
    let api = api(ctx, &ctx.api_base_url);
    while !stopped(stop) {
        let wall = ctx.clock.wall();
        if let Some((cfg, next)) = &mut worktrees {
            keep_in_reach(Job::WorktreeCleanup, next, wall, cfg.at);
        }
        if let Some((cfg, next)) = &mut repo_cache {
            keep_in_reach(Job::RepoCacheCleanup, next, wall, cfg.at);
        }
        if let Some((cfg, next)) = &mut worktrees
            && ctx.clock.wall() >= *next
        {
            round(Job::WorktreeCleanup, || {
                let began = Instant::now();
                let active = || {
                    api.active_worktree_tasks()
                        .map(|tasks| tasks.iter().map(|t| t.id).collect())
                        .map_err(|e| e.to_string())
                };
                let result = worktrees::run_once(
                    cfg,
                    &ctx.cache,
                    &ctx.home,
                    &active,
                    // ages come from file times, so the real clock
                    SystemTime::now(),
                );
                for line in worktree_lines(&result, cfg.retention_days, millis_since(began)) {
                    emit(Some(line));
                }
            });
            // at least the time it was due: a clock stepping back must not repeat it
            *next = next_daily(ctx.clock.wall().max(*next), cfg.at);
        }
        if let Some((cfg, next)) = &mut repo_cache
            && !stopped(stop)
            && ctx.clock.wall() >= *next
        {
            round(Job::RepoCacheCleanup, || {
                let began = Instant::now();
                let result = repo_cache::run_once(cfg, &ctx.cache, &ctx.home, SystemTime::now());
                for line in repo_cache_lines(&result, cfg.unused_days, millis_since(began)) {
                    emit(Some(line));
                }
            });
            *next = next_daily(ctx.clock.wall().max(*next), cfg.at);
        }
        std::thread::sleep(TICK);
    }
}

fn millis_since(began: Instant) -> u128 {
    began.elapsed().as_millis()
}

/// The sign of life of the status check, which is otherwise silent when nothing changed: the
/// first successful round, then at most one line an hour.
#[derive(Debug, Default)]
pub struct Alive {
    last: Option<Instant>,
}

impl Alive {
    pub fn line(&mut self, seen: reconcile::Seen, now: Instant) -> Option<String> {
        if self
            .last
            .is_some_and(|last| now.saturating_duration_since(last) < ALIVE_EVERY)
        {
            return None;
        }
        self.last = Some(now);
        Some(format!(
            "reconcile: 확인 {} · 보고 {} · 모름 {}",
            seen.checked, seen.reported, seen.unknown
        ))
    }
}

fn line(level: Level, text: impl Into<String>) -> StartupLine {
    StartupLine {
        level,
        text: text.into(),
    }
}

fn emit(line: Option<StartupLine>) {
    if let Some(line) = line {
        match line.level {
            Level::Info => log::info(&line.text),
            Level::Warn => log::warn(&line.text),
        }
    }
}

/// The log line of a usage round: the summary of a round that was sent, or the failure. A round
/// that could not send has warned already, and one another worker holds says nothing.
pub fn usage_line(
    result: &Result<Option<usage::RoundResult>, String>,
    max_mb: u64,
) -> Option<StartupLine> {
    match result {
        Ok(Some(r)) if r.sent => Some(line(Level::Info, usage::summary(r, max_mb))),
        Ok(_) => None,
        Err(e) => Some(line(
            Level::Warn,
            format!(
                "Claude 사용량 수집 실패 (다음 회차 재시도): {}",
                mask_note(e)
            ),
        )),
    }
}

/// The log lines of a worktree cleanup round.
pub fn worktree_lines(
    result: &Result<worktrees::Round, String>,
    retention_days: u32,
    elapsed_ms: u128,
) -> Vec<StartupLine> {
    vec![match result {
        Ok(worktrees::Round::Skipped(why)) => {
            line(Level::Info, format!("worktree 정리 건너뜀 — {why}"))
        }
        Ok(worktrees::Round::Done(done)) => line(
            Level::Info,
            worktrees::summary(done, retention_days, elapsed_ms),
        ),
        Err(e) => line(
            Level::Warn,
            format!("worktree 정리 실패 (다음 주기 재시도): {}", mask_note(e)),
        ),
    }]
}

/// The log lines of a repo cache cleanup round: the summary, then what holds a cache.
pub fn repo_cache_lines(
    result: &Result<Option<repo_cache::Report>, String>,
    unused_days: u32,
    elapsed_ms: u128,
) -> Vec<StartupLine> {
    match result {
        Ok(None) => vec![line(Level::Info, repo_cache::SKIPPED)],
        Ok(Some(report)) => std::iter::once(repo_cache::summary(report, unused_days, elapsed_ms))
            .chain(repo_cache::holder_lines(report))
            .map(|text| line(Level::Info, text))
            .collect(),
        Err(e) => vec![line(
            Level::Warn,
            format!("레포 캐시 정리 실패 (다음 주기 재시도): {}", mask_note(e)),
        )],
    }
}

/// The startup lines of the jobs: the switched-off ones, then where usage goes.
pub fn startup_lines(cfg: &JobsConfig) -> Vec<StartupLine> {
    let mut lines: Vec<StartupLine> = cfg
        .off
        .iter()
        .map(|(job, why)| {
            line(
                Level::Info,
                format!("주기 작업 꺼짐: {}({why})", job.name()),
            )
        })
        .collect();
    if let Some(UsageConfig { api_base_url, .. }) = &cfg.usage {
        lines.push(line(
            Level::Info,
            format!("사용량 전송 주소: {}", address_for_log(api_base_url)),
        ));
    }
    lines
}

/// Java `WorkerHttpClient.addressForLog`: `scheme://host[:port]` only, so that user info, path and
/// query are never written; a fixed text for what cannot be told apart safely.
fn address_for_log(url: &str) -> String {
    let parsed = || {
        let (scheme, rest) = url.split_once("://")?;
        let end = rest.find(['/', '?', '#']).unwrap_or(rest.len());
        let (authority, tail) = rest.split_at(end);
        // an '@' further on: the split may have cut a password in two
        if tail.contains('@') {
            return None;
        }
        let address = authority.rsplit_once('@').map_or(authority, |(_, a)| a);
        let (host, port) = match address.rsplit_once(':') {
            Some((host, port)) if !port.contains(']') => (host, Some(port)),
            _ => (address, None),
        };
        let host_ok = !host.is_empty()
            && host
                .chars()
                .all(|c| c.is_alphanumeric() || "-._[]:".contains(c));
        let port_ok = port.is_none_or(|p| p.bytes().all(|b| b.is_ascii_digit()));
        (host_ok && port_ok).then(|| mask(&format!("{scheme}://{address}")))
    };
    parsed().unwrap_or_else(|| "(주소를 해석할 수 없음)".to_string())
}
