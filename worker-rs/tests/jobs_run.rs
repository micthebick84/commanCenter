//! The threads that run the periodic jobs (`jobs::{spawn, schedule}`) and their wiring into
//! `runner::run_with`, against a fake API, `fake-docker` and temp folders. Never the real docker,
//! API or home folder. Waits are on conditions with a generous limit; "nothing happened" is
//! asserted only after the loop in question has read the clock again.
#![cfg(feature = "test-bins")]

mod common;

use common::TempDir;
use common::deploy::fake_deploy_config;
use common::http::{FakeServer, Recorded};
use netis_worker_rs::config::{Config, DnsConfig};
use netis_worker_rs::docker::Docker;
use netis_worker_rs::jobs::config::{
    DailyAt, DockerGcConfig, Job, JobsConfig, ReconcileConfig, RepoCacheConfig, UsageConfig,
    WorktreeCleanupConfig,
};
use netis_worker_rs::jobs::reconcile::Seen;
use netis_worker_rs::jobs::repo_cache;
use netis_worker_rs::jobs::schedule::{Clock, next_daily, next_period};
use netis_worker_rs::jobs::usage::RoundResult;
use netis_worker_rs::jobs::worktrees::Round;
use netis_worker_rs::jobs::{self, Alive, JobThreads, JobsContext};
use netis_worker_rs::repo::GitCache;
use netis_worker_rs::runner::{self, DockerSetup, Level, RunOptions, StartupLine, Timings};
use serde_json::{Value, json};
use std::collections::HashMap;
use std::io::{BufRead, BufReader};
use std::path::PathBuf;
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use time::OffsetDateTime;
use time::macros::{date, datetime};

const DOCKER_THREAD: &str = "jobs-docker";
const USAGE_THREAD: &str = "jobs-usage";
const CLEANUP_THREAD: &str = "jobs-cleanup";
const LIMIT: Duration = Duration::from_secs(30);

fn wait_until(what: &str, cond: impl Fn() -> bool) {
    let deadline = Instant::now() + LIMIT;
    while !cond() {
        assert!(Instant::now() < deadline, "timed out waiting for {what}");
        std::thread::sleep(Duration::from_millis(5));
    }
}

fn thread_name() -> String {
    std::thread::current().name().unwrap_or("").to_string()
}

// ---- the fake clock ------------------------------------------------------------------------

struct FakeClock {
    base: Instant,
    now: Mutex<(Duration, OffsetDateTime)>,
    reads: Mutex<HashMap<String, u64>>,
    /// The monotonic read panics on this thread (a fault in loop code, not in a round).
    broken_on: Option<&'static str>,
}

impl FakeClock {
    fn at(wall: OffsetDateTime) -> Arc<FakeClock> {
        FakeClock::broken(wall, None)
    }

    fn broken(wall: OffsetDateTime, broken_on: Option<&'static str>) -> Arc<FakeClock> {
        Arc::new(FakeClock {
            base: Instant::now(),
            now: Mutex::new((Duration::ZERO, wall)),
            reads: Mutex::default(),
            broken_on,
        })
    }

    /// Sets the monotonic time to `since_start` after the start.
    fn mono_at(&self, since_start: u64) {
        self.now.lock().unwrap().0 = Duration::from_secs(since_start);
    }

    fn set_wall(&self, wall: OffsetDateTime) {
        self.now.lock().unwrap().1 = wall;
    }

    fn reads(&self, thread: &str) -> u64 {
        *self.reads.lock().unwrap().get(thread).unwrap_or(&0)
    }

    /// Waits until the loop of `thread` has read the clock often enough that a whole pass (its
    /// rounds included) started after this call and has ended.
    fn settle(&self, thread: &str) {
        let target = self.reads(thread) + 8;
        wait_until("the loop to look at the clock", || {
            self.reads(thread) >= target
        });
    }

    fn count(&self) -> (Duration, OffsetDateTime) {
        *self.reads.lock().unwrap().entry(thread_name()).or_insert(0) += 1;
        *self.now.lock().unwrap()
    }
}

impl Clock for FakeClock {
    fn wall(&self) -> OffsetDateTime {
        self.count().1
    }

    fn mono(&self) -> Instant {
        if self.broken_on == Some(thread_name().as_str()) {
            // unwinds without the panic hook: no stray output
            std::panic::resume_unwind(Box::new("broken clock"));
        }
        self.base + self.count().0
    }
}

// ---- fixtures ------------------------------------------------------------------------------

struct Fx {
    root: TempDir,
}

impl Fx {
    fn new() -> Fx {
        let root = TempDir::new("jobs-run");
        for dir in ["home/.claude/projects", "worktrees", "repos"] {
            std::fs::create_dir_all(root.path().join(dir)).unwrap();
        }
        Fx { root }
    }

    fn path(&self, name: &str) -> PathBuf {
        self.root.path().join(name)
    }

    /// A docker on the fake with `script`; `DOCKER_HOST` of this machine never reaches it.
    fn fake(&self, script: Value) -> impl Fn(Docker) -> Docker + Send + Sync + 'static {
        let env: Vec<(String, String)> = [
            ("DOCKER_HOST", String::new()),
            ("FAKE_DOCKER_SCRIPT", script.to_string()),
            (
                "FAKE_DOCKER_RECORD",
                self.path("docker.jsonl").to_string_lossy().into_owned(),
            ),
        ]
        .map(|(k, v)| (k.to_string(), v))
        .to_vec();
        move |d: Docker| d.with_env(env.clone())
    }

    /// How often the fake docker was asked for sub-command `sub`.
    fn calls(&self, sub: &str) -> usize {
        std::fs::read_to_string(self.path("docker.jsonl"))
            .unwrap_or_default()
            .lines()
            .filter_map(|l| serde_json::from_str::<Value>(l).ok())
            .filter(|v| v["args"][0] == sub)
            .count()
    }

    fn context(
        &self,
        server: &FakeServer,
        cfg: JobsConfig,
        clock: Arc<FakeClock>,
        docker: DockerSetup,
    ) -> JobsContext {
        JobsContext {
            cfg,
            worker_id: "w-jobs".to_string(),
            api_base_url: server.base_url.clone(),
            api_key: "k".to_string(),
            deploy: Some(fake_deploy_config(self.root.path())),
            docker_setup: Some(docker),
            cache: GitCache {
                repos_dir: self.path("repos"),
                github_pat: None,
                gitlab_token: None,
                lock_wait: Duration::from_secs(10),
                lock_poll: Duration::from_millis(20),
                git_timeout: Duration::from_secs(60),
            },
            home: self.path("home"),
            env: HashMap::new(),
            hostname: "host-a".to_string(),
            clock,
            on_loop_fault: |_| {},
        }
    }

    fn usage(&self, server: &FakeServer, first_delay: u64, interval: u64) -> UsageConfig {
        UsageConfig {
            first_delay: Duration::from_secs(first_delay),
            interval: Duration::from_secs(interval),
            include_direct: false,
            symphony_roots: Vec::new(),
            count_from: date!(2026 - 10 - 01),
            machine: None,
            max_bytes_per_run: 1024 * 1024,
            api_base_url: server.base_url.clone(),
            worktree_root: self.path("worktrees"),
        }
    }
}

/// Stops the job threads on drop, so a failed assertion does not leave them running.
struct Jobs {
    stop: Arc<AtomicBool>,
    threads: Option<JobThreads>,
}

impl Jobs {
    fn start(ctx: JobsContext) -> Jobs {
        let stop = Arc::new(AtomicBool::new(false));
        let threads = Some(jobs::spawn(ctx, stop.clone()));
        Jobs { stop, threads }
    }

    fn groups(&self) -> Vec<&'static str> {
        self.threads.as_ref().unwrap().groups()
    }
}

impl Drop for Jobs {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Relaxed);
        if let Some(t) = self.threads.take() {
            t.wait_up_to(LIMIT);
        }
    }
}

/// Every list is `deployed` / empty, everything else is accepted.
fn answer(r: &Recorded, deployed: &str) -> (u16, String) {
    if r.url.starts_with("/worker/next-task") {
        (204, String::new())
    } else if r.url.starts_with("/worker/deployed-tasks") {
        (200, deployed.to_string())
    } else if r.url.starts_with("/worker/active-worktree-tasks") {
        (200, "[]".to_string())
    } else if r.url.starts_with("/worker/usage/") {
        (
            200,
            r#"{"received":0,"inserted":0,"updated":0,"skipped":0}"#.to_string(),
        )
    } else {
        (200, "{}".to_string())
    }
}

fn api(deployed: &'static str) -> FakeServer {
    FakeServer::start(move |r| answer(r, deployed))
}

const ONE_DEPLOYED: &str = r#"[{"id":5,"status":"DEPLOYED"}]"#;

fn running_docker() -> Value {
    json!({"inspect": [{"stdout": "true|false\n"}]})
}

fn count(server: &FakeServer, needle: &str) -> usize {
    server
        .requests()
        .iter()
        .filter(|r| r.url.contains(needle))
        .count()
}

fn every(millis: u64) -> Option<ReconcileConfig> {
    Some(ReconcileConfig {
        interval: Duration::from_millis(millis),
    })
}

fn owning(jobs: &[Job]) -> JobsConfig {
    JobsConfig {
        owned: jobs.to_vec(),
        ..JobsConfig::default()
    }
}

// ---- pure schedule -------------------------------------------------------------------------

#[test]
fn next_daily_is_the_first_time_after_now() {
    let at = DailyAt {
        hour: 2,
        minute: 30,
        second: 0,
    };
    for (now, next) in [
        (
            datetime!(2026-12-01 02:29:59 +9),
            datetime!(2026-12-01 02:30 +9),
        ),
        (
            datetime!(2026-12-01 02:30:00 +9),
            datetime!(2026-12-02 02:30 +9),
        ),
        (
            datetime!(2026-12-01 02:30:00.5 +9),
            datetime!(2026-12-02 02:30 +9),
        ),
        (
            datetime!(2026-12-31 23:59 +9),
            datetime!(2027-01-01 02:30 +9),
        ),
    ] {
        let got = next_daily(now, at);
        assert_eq!((got, got.offset()), (next, now.offset()), "{now}");
    }
}

#[test]
fn a_late_fixed_rate_round_does_not_cause_a_burst() {
    let start = Instant::now();
    let s = Duration::from_secs;
    let next = |now| next_period(start, s(300), start + now) - start;
    assert_eq!(next(s(0)), s(300));
    assert_eq!(next(s(300)), s(600));
    assert_eq!(next(s(301)), s(600));
    assert_eq!(next(s(3000)), s(3300));
    // a zero period never spins
    assert!(next_period(start, Duration::ZERO, start) > start);
}

// ---- the threads ---------------------------------------------------------------------------

#[test]
fn first_runs_wait_like_java() {
    let fx = Fx::new();
    let server = api(ONE_DEPLOYED);
    let clock = FakeClock::at(datetime!(2026-12-01 12:00 +9));
    let mut cfg = owning(&[Job::Reconcile, Job::DockerGc, Job::Usage]);
    cfg.reconcile = every(300_000);
    cfg.docker_gc = Some(DockerGcConfig {
        interval: Duration::from_secs(3600),
        grace: Duration::from_secs(3600),
        keep_images: 1,
    });
    cfg.usage = Some(fx.usage(&server, 60, 300));
    let docker: DockerSetup = Arc::new(fx.fake(running_docker()));
    let jobs = Jobs::start(fx.context(&server, cfg, clock.clone(), docker));
    assert_eq!(jobs.groups(), ["docker", "usage"]);
    let at = |t: u64| {
        clock.mono_at(t);
        clock.settle(DOCKER_THREAD);
        clock.settle(USAGE_THREAD);
        (fx.calls("inspect"), fx.calls("ps"), count(&server, "usage"))
    };
    // (reconcile rounds, gc rounds, usage rounds)
    assert_eq!(at(0), (0, 0, 0));
    assert_eq!(at(59), (0, 0, 0));
    assert_eq!(at(60), (0, 0, 1));
    assert_eq!(at(299), (0, 0, 1));
    assert_eq!(at(300), (1, 0, 1));
    // usage: a fixed delay after the end of the round that ran at 60
    assert_eq!(at(359), (1, 0, 1));
    assert_eq!(at(360), (1, 0, 2));
    // far behind: one reconcile round, and the next at the next multiple of the period
    assert_eq!(at(3000), (2, 0, 3));
    assert_eq!(at(3299), (2, 0, 3));
    assert_eq!(at(3300), (3, 0, 4));
    assert_eq!(at(3600), (4, 1, 5));
}

fn cleanup_config(fx: &Fx) -> JobsConfig {
    let mut cfg = owning(&[Job::WorktreeCleanup]);
    cfg.worktrees = Some(WorktreeCleanupConfig {
        root: fx.path("worktrees"),
        branch_prefix: "netismaker/".to_string(),
        at: DailyAt {
            hour: 2,
            minute: 30,
            second: 0,
        },
        retention_days: 7,
    });
    cfg
}

#[test]
fn daily_job_runs_once_after_a_clock_jump() {
    let fx = Fx::new();
    let server = api("[]");
    let clock = FakeClock::at(datetime!(2026-12-01 02:00 +9));
    let docker: DockerSetup = Arc::new(fx.fake(json!({})));
    let jobs = Jobs::start(fx.context(&server, cleanup_config(&fx), clock.clone(), docker));
    assert_eq!(jobs.groups(), ["cleanup"]);
    let rounds = |wall| {
        clock.set_wall(wall);
        clock.settle(CLEANUP_THREAD);
        count(&server, "active-worktree-tasks")
    };
    assert_eq!(rounds(datetime!(2026-12-01 02:00 +9)), 0);
    // the PC slept over 02:30
    assert_eq!(rounds(datetime!(2026-12-01 09:00 +9)), 1);
    assert_eq!(rounds(datetime!(2026-12-02 02:29:59 +9)), 1);
    assert_eq!(rounds(datetime!(2026-12-02 02:30 +9)), 2);
    // several days asleep: one round, not one a day
    assert_eq!(rounds(datetime!(2026-12-05 09:00 +9)), 3);
    assert_eq!(rounds(datetime!(2026-12-06 02:30 +9)), 4);
    // the repo cache cleanup has no settings here: it never runs
    assert!(!fx.path("repos").join(".trash").exists());
}

fn both_cleanups(fx: &Fx) -> JobsConfig {
    let mut cfg = cleanup_config(fx);
    cfg.owned.push(Job::RepoCacheCleanup);
    cfg.repo_cache = Some(RepoCacheConfig {
        at: DailyAt {
            hour: 3,
            minute: 0,
            second: 0,
        },
        unused_days: 30,
        worktree_root: fx.path("worktrees"),
    });
    cfg
}

/// Sets the wall clock and, once the loop has passed, returns how many worktree rounds ran so far
/// and whether a repo cache round ran since the last call.
fn cleanups_at(
    fx: &Fx,
    server: &FakeServer,
    clock: &FakeClock,
    wall: OffsetDateTime,
) -> (usize, bool) {
    clock.set_wall(wall);
    clock.settle(CLEANUP_THREAD);
    let trash = fx.path("repos").join(".trash");
    let cache_ran = trash.exists();
    if cache_ran {
        std::fs::remove_dir(trash).unwrap();
    }
    (count(server, "active-worktree-tasks"), cache_ran)
}

#[test]
fn a_clock_set_back_after_running_ahead_does_not_stop_the_cleanups() {
    let fx = Fx::new();
    let server = api("[]");
    let clock = FakeClock::at(datetime!(2026-12-01 02:00 +9));
    let docker: DockerSetup = Arc::new(fx.fake(json!({})));
    let _jobs = Jobs::start(fx.context(&server, both_cleanups(&fx), clock.clone(), docker));
    let at = |wall| cleanups_at(&fx, &server, &clock, wall);
    assert_eq!(at(datetime!(2026-12-01 03:01 +9)), (1, true));
    // the clock runs ahead, then is put right
    assert_eq!(at(datetime!(2027-01-25 09:00 +9)), (2, true));
    assert_eq!(at(datetime!(2026-12-01 09:00 +9)), (2, false));
    assert_eq!(at(datetime!(2026-12-02 03:01 +9)), (3, true));
    assert_eq!(at(datetime!(2026-12-03 03:01 +9)), (4, true));
}

#[test]
fn a_worker_started_with_a_clock_ahead_cleans_once_it_is_put_right() {
    let fx = Fx::new();
    let server = api("[]");
    let clock = FakeClock::at(datetime!(2026-12-31 12:00 +9));
    let docker: DockerSetup = Arc::new(fx.fake(json!({})));
    let _jobs = Jobs::start(fx.context(&server, both_cleanups(&fx), clock.clone(), docker));
    let at = |wall| cleanups_at(&fx, &server, &clock, wall);
    assert_eq!(at(datetime!(2026-12-01 09:00 +9)), (0, false));
    assert_eq!(at(datetime!(2026-12-02 03:01 +9)), (1, true));
}

#[test]
fn a_small_step_back_does_not_run_a_daily_round_twice() {
    let fx = Fx::new();
    let clock = FakeClock::at(datetime!(2026-12-01 02:00 +9));
    let server = {
        let clock = clock.clone();
        let stepped = AtomicBool::new(false);
        FakeServer::start(move |r| {
            // the clock steps back while the first round runs
            if r.url.starts_with("/worker/active-worktree-tasks")
                && !stepped.swap(true, Ordering::SeqCst)
            {
                clock.set_wall(datetime!(2026-12-01 02:29:59 +9));
            }
            answer(r, "[]")
        })
    };
    let docker: DockerSetup = Arc::new(fx.fake(json!({})));
    let _jobs = Jobs::start(fx.context(&server, cleanup_config(&fx), clock.clone(), docker));
    let at = |wall| cleanups_at(&fx, &server, &clock, wall).0;
    assert_eq!(at(datetime!(2026-12-01 02:30 +9)), 1);
    assert_eq!(at(datetime!(2026-12-01 02:30:01 +9)), 1);
    assert_eq!(at(datetime!(2026-12-02 02:30 +9)), 2);
}

#[test]
fn cleanups_run_one_after_another() {
    let fx = Fx::new();
    let clock = FakeClock::at(datetime!(2026-12-01 02:29 +9));
    let release = Arc::new(AtomicBool::new(false));
    let server = {
        let (clock, release) = (clock.clone(), release.clone());
        FakeServer::start(move |r| {
            if r.url.starts_with("/worker/active-worktree-tasks") {
                // the worktree round is still running when 03:00 comes
                clock.set_wall(datetime!(2026-12-01 03:00:01 +9));
                let deadline = Instant::now() + LIMIT;
                while !release.load(Ordering::SeqCst) && Instant::now() < deadline {
                    std::thread::sleep(Duration::from_millis(5));
                }
            }
            answer(r, "[]")
        })
    };
    let mut cfg = cleanup_config(&fx);
    cfg.owned.push(Job::RepoCacheCleanup);
    cfg.repo_cache = Some(RepoCacheConfig {
        at: DailyAt {
            hour: 3,
            minute: 0,
            second: 0,
        },
        unused_days: 30,
        worktree_root: fx.path("worktrees"),
    });
    let docker: DockerSetup = Arc::new(fx.fake(json!({})));
    let _jobs = Jobs::start(fx.context(&server, cfg, clock.clone(), docker));
    // the repo cache round's first trace
    let trash = fx.path("repos").join(".trash");
    let job_lock = fx.path("worktrees").join(".worktree-cleanup.lock");
    clock.set_wall(datetime!(2026-12-01 02:30 +9));
    wait_until("the worktree round", || job_lock.exists());
    std::thread::sleep(Duration::from_millis(300));
    assert!(!trash.exists(), "ran beside the worktree round");
    release.store(true, Ordering::SeqCst);
    wait_until("the repo cache round", || trash.exists());
}

#[test]
fn a_stuck_docker_does_not_delay_usage() {
    let fx = Fx::new();
    let server = api(ONE_DEPLOYED);
    let clock = FakeClock::at(datetime!(2026-12-01 12:00 +9));
    let mut cfg = owning(&[Job::Reconcile, Job::Usage]);
    cfg.reconcile = every(10_000);
    cfg.usage = Some(fx.usage(&server, 20, 300));
    let script = json!({"inspect": [{"sleepMs": 8000, "stdout": "false|false\n"}]});
    let docker: DockerSetup = Arc::new(fx.fake(script));
    let _jobs = Jobs::start(fx.context(&server, cfg, clock.clone(), docker));
    clock.mono_at(10);
    wait_until("docker to be asked", || fx.calls("inspect") == 1);
    clock.mono_at(20);
    wait_until("the usage batch", || count(&server, "usage") == 1);
    // the reconcile round is still waiting for docker: nothing reported yet
    assert_eq!(count(&server, "runtime-status"), 0);
    wait_until("the reconcile report", || {
        count(&server, "runtime-status") == 1
    });
    // the cleanup job has no settings here: it never runs
    assert_eq!(fx.calls("ps"), 0);
}

#[test]
fn a_fault_in_one_loop_ends_only_that_group() {
    static SAID: Mutex<Vec<String>> = Mutex::new(Vec::new());
    let fx = Fx::new();
    let server = api(ONE_DEPLOYED);
    let clock = FakeClock::broken(datetime!(2026-12-01 12:00 +9), Some(USAGE_THREAD));
    let mut cfg = owning(&[Job::Reconcile, Job::Usage]);
    cfg.reconcile = every(10_000);
    cfg.usage = Some(fx.usage(&server, 0, 300));
    let docker: DockerSetup = Arc::new(fx.fake(running_docker()));
    let mut ctx = fx.context(&server, cfg, clock.clone(), docker);
    ctx.on_loop_fault = |line| SAID.lock().unwrap().push(line.to_string());
    let _jobs = Jobs::start(ctx);
    clock.mono_at(10);
    wait_until("the docker group", || fx.calls("inspect") == 1);
    assert_eq!(count(&server, "usage"), 0);
    wait_until("the error line", || !SAID.lock().unwrap().is_empty());
    assert_eq!(*SAID.lock().unwrap(), [jobs::loop_fault_line("사용량")]);
    assert_eq!(
        jobs::loop_fault_line("사용량"),
        "주기 작업 스레드가 중단됨(사용량) — 워커를 다시 띄울 때까지 이 묶음은 돌지 않는다"
    );
}

// ---- through run_with ----------------------------------------------------------------------

fn config(fx: &Fx, server: &FakeServer, jobs: JobsConfig) -> Config {
    Config {
        worker_id: "w-jobs".to_string(),
        api_base_url: server.base_url.clone(),
        api_key: "k".to_string(),
        kinds: vec!["ANALYSIS".to_string()],
        version: "t1".to_string(),
        repos_dir: fx.path("repos"),
        dead_letter_dir: fx.path("dead"),
        claude_cli: env!("CARGO_BIN_EXE_fake-claude").into(),
        github_pat: None,
        gitlab_token: None,
        auth_check_interval: Duration::from_secs(3600),
        home: fx.path("home"),
        deploy: jobs
            .needs_docker()
            .then(|| fake_deploy_config(fx.root.path())),
        close: None,
        jobs,
    }
}

struct Running {
    stop: Arc<AtomicBool>,
    handle: Option<std::thread::JoinHandle<Result<(), String>>>,
}

impl Running {
    fn start(config: Config, docker: Option<DockerSetup>) -> Running {
        let mut env = HashMap::new();
        for key in ["SystemRoot", "PATH"] {
            if let Ok(v) = std::env::var(key) {
                env.insert(key.to_string(), v);
            }
        }
        // answers the login probe without starting a process, which would otherwise be part of
        // how long a stop takes
        env.insert(
            "CLAUDE_CODE_OAUTH_TOKEN".to_string(),
            "fake-oauth-token".to_string(),
        );
        let opts = RunOptions {
            env,
            os_env: None,
            docker,
        };
        let timings = Timings {
            poll: Duration::from_millis(20),
            heartbeat: Duration::from_millis(50),
            replay: Duration::from_secs(3600),
            auth_check: Duration::from_secs(3600),
            backoff: vec![Duration::from_millis(1)],
            analysis_timeout: Duration::from_secs(60),
        };
        let stop = Arc::new(AtomicBool::new(false));
        let stop2 = stop.clone();
        let handle = std::thread::spawn(move || runner::run_with(config, timings, stop2, opts));
        Running {
            stop,
            handle: Some(handle),
        }
    }

    fn finish(mut self) -> Result<(), String> {
        self.stop.store(true, Ordering::Relaxed);
        self.handle.take().unwrap().join().expect("runner thread")
    }
}

impl Drop for Running {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Relaxed);
        if let Some(h) = self.handle.take() {
            let _ = h.join();
        }
    }
}

#[test]
fn a_panicking_round_does_not_stop_the_worker() {
    let fx = Fx::new();
    let server = api(ONE_DEPLOYED);
    let mut jobs = owning(&[Job::Reconcile]);
    jobs.reconcile = every(100);
    let fake = fx.fake(running_docker());
    let rounds = Arc::new(AtomicUsize::new(0));
    let seen = rounds.clone();
    let docker: DockerSetup = Arc::new(move |d: Docker| {
        // the first round only; the polling thread builds its docker through here too
        if thread_name() == DOCKER_THREAD && seen.fetch_add(1, Ordering::SeqCst) == 0 {
            std::panic::resume_unwind(Box::new("first round"));
        }
        fake(d)
    });
    let running = Running::start(config(&fx, &server, jobs), Some(docker));
    wait_until("a later round", || fx.calls("inspect") >= 2);
    assert!(rounds.load(Ordering::SeqCst) >= 3);
    let (beats, claims) = (count(&server, "heartbeat"), count(&server, "next-task"));
    wait_until("the worker to go on", || {
        count(&server, "heartbeat") > beats + 2 && count(&server, "next-task") > claims + 2
    });
    running.finish().unwrap();
}

#[test]
fn shutdown_does_not_wait_for_a_long_job() {
    let fx = Fx::new();
    let server = api("[]");
    let mut jobs = owning(&[Job::Reconcile]);
    jobs.reconcile = every(10);
    let inside = Arc::new(AtomicBool::new(false));
    let release = Arc::new(AtomicBool::new(false));
    let (entered, released) = (inside.clone(), release.clone());
    let fake = fx.fake(json!({}));
    let docker: DockerSetup = Arc::new(move |d: Docker| {
        if thread_name() == DOCKER_THREAD {
            entered.store(true, Ordering::SeqCst);
            // a round of up to 30 seconds; it ends without asking anyone anything
            let end = Instant::now() + LIMIT;
            while !released.load(Ordering::SeqCst) && Instant::now() < end {
                std::thread::sleep(Duration::from_millis(5));
            }
            std::panic::resume_unwind(Box::new("the long round is over"));
        }
        fake(d)
    });
    let running = Running::start(config(&fx, &server, jobs), Some(docker));
    wait_until("the long round", || inside.load(Ordering::SeqCst));
    // only the three idle loops and the wait for the job are measured
    wait_until("the login probe to be done", || {
        server
            .requests()
            .iter()
            .any(|r| r.url.contains("heartbeat") && r.body.contains("ENV_TOKEN"))
    });
    let asked = Instant::now();
    running.finish().unwrap();
    let took = asked.elapsed();
    // five seconds for the job, not the 30 the round would take; room for a slow runner
    assert!(took < Duration::from_secs(15), "{took:?}");
    // it did give the round its five seconds
    assert!(took >= Duration::from_secs(5), "{took:?}");
    release.store(true, Ordering::SeqCst);
}

#[test]
fn no_jobs_starts_no_thread_and_adds_no_request() {
    let fx = Fx::new();
    let server = api("[]");
    let clock = FakeClock::at(datetime!(2026-12-01 12:00 +9));
    let docker: DockerSetup = Arc::new(fx.fake(json!({})));
    let jobs = Jobs::start(fx.context(&server, JobsConfig::default(), clock, docker));
    assert!(jobs.groups().is_empty());

    let running = Running::start(config(&fx, &server, JobsConfig::default()), None);
    wait_until("some polling", || count(&server, "next-task") >= 10);
    running.finish().unwrap();
    for path in [
        "deployed-tasks",
        "active-worktree",
        "usage",
        "runtime-status",
    ] {
        assert_eq!(count(&server, path), 0, "{path}");
    }

    // the startup lines of a deploy worker without jobs, as they were
    let mut cfg = config(&fx, &server, JobsConfig::default());
    cfg.kinds = vec!["ANALYSIS".to_string(), "DEPLOY".to_string()];
    cfg.deploy = Some(fake_deploy_config(fx.root.path()));
    assert_eq!(
        runner::startup_lines(&cfg),
        [
            info("worker-rs started: id=w-jobs kinds=ANALYSIS,DEPLOY"),
            info("미리 빌드 도구: 없음"),
            info("배포 docker 데몬: 원격 DOCKER_HOST 사용, publicHost=deploy-host.example.test"),
        ]
    );
}

#[test]
fn docker_jobs_without_docker_settings_stop_the_start() {
    let fx = Fx::new();
    let server = api("[]");
    let mut jobs = owning(&[Job::Reconcile]);
    jobs.reconcile = every(1000);
    let mut cfg = config(&fx, &server, jobs);
    cfg.deploy = None;
    let err = Running::start(cfg, None).finish().unwrap_err();
    assert_eq!(
        err,
        "RECONCILE/DOCKER_GC configured without deploy settings"
    );
}

#[test]
fn job_tokens_are_hidden_in_panic_lines() {
    let fx = Fx::new();
    let server = api("[]");
    let mut jobs = owning(&[Job::DockerGc]);
    jobs.docker_gc = Some(DockerGcConfig {
        interval: Duration::from_secs(3600),
        grace: Duration::from_secs(3600),
        keep_images: 1,
    });
    let mut cfg = config(&fx, &server, jobs);
    cfg.deploy.as_mut().unwrap().dns = Some(DnsConfig {
        api_base: server.base_url.clone(),
        token: "fake-dns-token-jobs-run".to_string(),
        zone_id: "z".to_string(),
        tunnel_id: "t".to_string(),
        owner_id: "o".to_string(),
    });
    let docker: DockerSetup = Arc::new(fx.fake(json!({})));
    Running::start(cfg, Some(docker)).finish().unwrap();
    let line = netis_worker_rs::log::panic_line(
        "dns fake-dns-token-jobs-run usage http://u:fake-url-pw@host:1/x",
        None,
    );
    assert_eq!(
        line,
        "worker-rs fatal: panic: dns *** usage http://***@host:1/x"
    );
}

// ---- log texts -----------------------------------------------------------------------------

fn info(text: &str) -> StartupLine {
    StartupLine {
        level: Level::Info,
        text: text.to_string(),
    }
}

fn warn(text: &str) -> StartupLine {
    StartupLine {
        level: Level::Warn,
        text: text.to_string(),
    }
}

#[test]
fn reconcile_logs_first_success_then_hourly() {
    let seen = Seen {
        checked: 3,
        reported: 1,
        unknown: 2,
    };
    let start = Instant::now();
    let at = |minutes: u64| start + Duration::from_secs(minutes * 60);
    let text = "reconcile: 확인 3 · 보고 1 · 모름 2".to_string();
    let mut alive = Alive::default();
    assert_eq!(alive.line(seen, at(0)), Some(text.clone()));
    assert_eq!(alive.line(seen, at(5)), None);
    assert_eq!(alive.line(seen, at(59)), None);
    assert_eq!(alive.line(seen, at(60)), Some(text.clone()));
    assert_eq!(alive.line(seen, at(119)), None);
    assert_eq!(alive.line(seen, at(121)), Some(text));
}

#[test]
fn startup_lines_name_the_jobs() {
    let fx = Fx::new();
    let server = api("[]");
    let mut jobs = owning(&[Job::Reconcile, Job::Usage]);
    jobs.off = vec![(Job::DockerGc, "DEPLOY_GC_ENABLED=false".to_string())];
    jobs.reconcile = every(1000);
    let mut usage = fx.usage(&server, 60, 300);
    usage.api_base_url = "http://user:fake-pw@usage-host.example.test:8095/base?k=v".to_string();
    jobs.usage = Some(usage);
    let off = info("주기 작업 꺼짐: DOCKER_GC(DEPLOY_GC_ENABLED=false)");
    let address = info("사용량 전송 주소: http://usage-host.example.test:8095");
    assert_eq!(jobs::startup_lines(&jobs), [off.clone(), address.clone()]);

    // a docker-jobs worker: the daemon line, no pre-build line
    let cfg = config(&fx, &server, jobs.clone());
    assert_eq!(
        runner::startup_lines(&cfg),
        [
            info("worker-rs started: id=w-jobs kinds=ANALYSIS jobs=RECONCILE,USAGE"),
            info("배포 docker 데몬: 원격 DOCKER_HOST 사용, publicHost=deploy-host.example.test"),
            off,
            address,
        ]
    );
    // with a deploy kind the pre-build line stays
    let mut cfg = config(&fx, &server, jobs);
    cfg.kinds = vec!["UNDEPLOY".to_string()];
    assert_eq!(runner::startup_lines(&cfg)[1], info("미리 빌드 도구: 없음"));
    // only switched-off jobs: no `jobs=`
    let jobs = JobsConfig {
        off: vec![(Job::Usage, "USAGE_COLLECT_ENABLED=false".to_string())],
        ..JobsConfig::default()
    };
    assert_eq!(
        runner::startup_lines(&config(&fx, &server, jobs)),
        [
            info("worker-rs started: id=w-jobs kinds=ANALYSIS"),
            info("주기 작업 꺼짐: USAGE(USAGE_COLLECT_ENABLED=false)"),
        ]
    );
}

#[test]
fn an_unreadable_usage_address_is_not_echoed() {
    let fx = Fx::new();
    let server = api("[]");
    for url in [
        "http://user:fa/ke@host:1",
        "http://user:fake-pw",
        "http://",
        "no scheme",
    ] {
        let mut jobs = owning(&[Job::Usage]);
        let mut usage = fx.usage(&server, 60, 300);
        usage.api_base_url = url.to_string();
        jobs.usage = Some(usage);
        assert_eq!(
            jobs::startup_lines(&jobs),
            [info("사용량 전송 주소: (주소를 해석할 수 없음)")],
            "{url}"
        );
    }
}

#[test]
fn round_lines_follow_java() {
    let done = Ok(Round::Done(Vec::new()));
    assert_eq!(
        jobs::worktree_lines(&done, 7, 12),
        [info(
            "worktree 정리 완료 (7일 기준, 12ms) — 삭제 0 / 진행 중 0 / 기간 미달 0 / 사용 중(락) 0 \
             / git lock 0 / 판단 불가 0 · 실패 0"
        )]
    );
    assert_eq!(
        jobs::worktree_lines(&Ok(Round::Skipped("까닭".to_string())), 7, 1),
        [info("worktree 정리 건너뜀 — 까닭")]
    );
    assert_eq!(
        jobs::worktree_lines(&Err("boom http://u:p@h/x".to_string()), 7, 1),
        [warn(
            "worktree 정리 실패 (다음 주기 재시도): boom http://***@h/x"
        )]
    );

    assert_eq!(
        jobs::repo_cache_lines(&Ok(None), 30, 1),
        [info(repo_cache::SKIPPED)]
    );
    let report = repo_cache::Report {
        holders: vec![("acme/widgets".to_string(), vec!["w1".to_string()])],
        ..Default::default()
    };
    let lines = jobs::repo_cache_lines(&Ok(Some(report.clone())), 30, 5);
    // Java's order: the summary, then what holds a cache
    assert_eq!(
        lines,
        [
            info(&repo_cache::summary(&report, 30, 5)),
            info(&repo_cache::holder_lines(&report)[0]),
        ]
    );
    assert_eq!(
        jobs::repo_cache_lines(&Err("boom".to_string()), 30, 1),
        [warn("레포 캐시 정리 실패 (다음 주기 재시도): boom")]
    );

    let mut result = RoundResult {
        sent: true,
        ..Default::default()
    };
    assert_eq!(
        jobs::usage_line(&Ok(Some(result.clone())), 256),
        Some(info(&netis_worker_rs::jobs::usage::summary(&result, 256)))
    );
    result.sent = false;
    assert_eq!(jobs::usage_line(&Ok(Some(result)), 256), None);
    assert_eq!(jobs::usage_line(&Ok(None), 256), None);
    assert_eq!(
        jobs::usage_line(&Err("boom".to_string()), 256),
        Some(warn("Claude 사용량 수집 실패 (다음 회차 재시도): boom"))
    );
}

// ---- the program ---------------------------------------------------------------------------

struct Kill(Child);

impl Drop for Kill {
    fn drop(&mut self) {
        let _ = self.0.kill();
        let _ = self.0.wait();
    }
}

#[test]
fn the_program_prints_the_job_lines() {
    let fx = Fx::new();
    let server = api(ONE_DEPLOYED);
    let mut command = Command::new(env!("CARGO_BIN_EXE_netis-worker-rs"));
    command.env_clear();
    for key in ["SystemRoot", "PATH", "TEMP", "TMP"] {
        if let Ok(v) = std::env::var(key) {
            command.env(key, v);
        }
    }
    command
        .env("USERPROFILE", fx.path("home"))
        .env("HOME", fx.path("home"))
        .env("WORKER_ID", "w-jobs")
        .env("API_BASE_URL", &server.base_url)
        .env("WORKER_API_KEY", "k")
        .env("CLAUDE_CLI", env!("CARGO_BIN_EXE_fake-claude"))
        .env("DOCKER_BIN", env!("CARGO_BIN_EXE_fake-docker"))
        .env("FAKE_DOCKER_SCRIPT", running_docker().to_string())
        .env("FAKE_DOCKER_RECORD", fx.path("docker.jsonl"))
        .env("WORKER_JOBS", "RECONCILE,DOCKER_GC")
        .env("DEPLOY_GC_ENABLED", "false")
        .env("DEPLOY_RECONCILE_INTERVAL_SEC", "1")
        .stdout(Stdio::piped())
        .stderr(Stdio::null());
    let mut child = Kill(command.spawn().unwrap());
    let out = child.0.stdout.take().unwrap();
    let lines = Arc::new(Mutex::new(Vec::<String>::new()));
    let sink = lines.clone();
    let reader = std::thread::spawn(move || {
        for line in BufReader::new(out).lines().map_while(Result::ok) {
            sink.lock().unwrap().push(line);
        }
    });
    // three rounds have asked docker, so two have certainly finished
    wait_until("three reconcile rounds", || fx.calls("inspect") >= 3);
    drop(child);
    reader.join().unwrap();
    let lines = lines.lock().unwrap();
    let ending = |end: &str| lines.iter().filter(|l| l.ends_with(end)).count();
    assert_eq!(
        ending(" INFO worker-rs started: id=w-jobs kinds=ANALYSIS jobs=RECONCILE"),
        1,
        "{lines:#?}"
    );
    assert_eq!(
        ending(" INFO 주기 작업 꺼짐: DOCKER_GC(DEPLOY_GC_ENABLED=false)"),
        1,
        "{lines:#?}"
    );
    assert_eq!(
        ending(" INFO reconcile: 확인 1 · 보고 0 · 모름 0"),
        1,
        "{lines:#?}"
    );
}
