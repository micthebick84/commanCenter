//! The run loop: three threads (polling, heartbeat, admin) around one shared API client,
//! dead-letter store and login state (Java `WorkerMainLoop` heartbeat / startup / poll).
//! The periodic jobs, when configured, run on threads of their own beside them ([`jobs`]).
//! The polling thread processes one claim at a time: `ANALYSIS`, `DEPLOY` (with the build-log
//! relay), `UNDEPLOY` or `CLOSE`.
//!
//! A panic in the own loop code of the poll, heartbeat or maintenance thread ends the whole
//! process (`worker-rs fatal: ...`, exit code 1) so a half-dead daemon never keeps
//! heartbeating while it no longer polls. A panic in a periodic job's loop stops only that
//! group (see [`jobs`]); at shutdown the job threads are waited for at most 5 s.
//! A claim of a kind this worker is not configured for is fatal too (fail-stop): [`run_with`]
//! stops every thread and returns the reason, and `main` ends the process with exit code 1 -
//! the server's dead-worker recovery then puts what was captured back in the queue or marks it
//! failed, depending on its state.

use crate::analysis::{self, Deps};
use crate::api::ApiClient;
use crate::auth_probe::{self, AuthState};
use crate::claude::ClaudeExec;
use crate::close::{self, CloseDeps};
use crate::closer::{Closer, GitHubCloser, GitLabCloser};
use crate::config::{Config, DeployConfig, Toolchain, remote_config_warning};
use crate::deploy::{self, DeployDeps};
use crate::dns::Cloudflare;
use crate::docker::Docker;
use crate::dto::{Heartbeat, ResultRequest, TaskClaim};
use crate::jobs::{self, JobsContext, schedule::SystemClock};
use crate::log;
use crate::mask::SecretMasker;
use crate::mcp::McpSupport;
use crate::overrides;
use crate::proc;
use crate::repo::GitCache;
use crate::report::{self, DEFAULT_BACKOFF, DeadLetter};
use crate::worktree::Worktrees;
use std::collections::{BTreeMap, HashMap};
use std::ffi::OsString;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::PathBuf;
use std::process::Command;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

/// Capability sent with every claim by a worker that takes `DEPLOY` (Java
/// `WorkerHttpClient.SUPPORTS` minus the tokens of kinds this program does not implement).
const DEPLOY_SUPPORTS: &str = "deployOverrides";
/// Capability of a worker that takes `CLOSE`: it knows the close without a merge (keeps the
/// branch).
const CLOSE_SUPPORTS: &str = "closeKeepBranch";
/// Capability of a worker that takes `CLOSE`: it builds the partial patch of a close
/// (`close::process_close` with `patch::build`), so the API may hand it a close with `closePatch`.
pub const PATCH_SUPPORTS: &str = "closePatch";

const REPLAY_MAX_ATTEMPTS: u32 = 3;
const HOSTNAME_MAX_UNITS: usize = 100;
/// How often a sleeping thread looks at the stop flag.
const STOP_CHECK: Duration = Duration::from_millis(50);
/// How long a stop waits for the periodic job threads; a round still running then is left behind.
const JOBS_SHUTDOWN_WAIT: Duration = Duration::from_secs(5);

#[derive(Debug, Clone)]
pub struct Timings {
    pub poll: Duration,
    pub heartbeat: Duration,
    pub replay: Duration,
    pub auth_check: Duration,
    pub backoff: Vec<Duration>,
    pub analysis_timeout: Duration,
}

impl Default for Timings {
    fn default() -> Timings {
        Timings {
            poll: Duration::from_secs(5),
            heartbeat: Duration::from_secs(10),
            replay: Duration::from_secs(60),
            auth_check: Duration::from_secs(300),
            backoff: DEFAULT_BACKOFF.to_vec(),
            analysis_timeout: Duration::from_secs(600),
        }
    }
}

/// Changes the docker runner deploys use (tests: the fake docker's script, a readiness probe
/// without a server behind the port).
pub type DockerSetup = Arc<dyn Fn(Docker) -> Docker + Send + Sync>;

/// Pieces tests replace so they never touch the real environment.
/// No `Default`: an empty environment would start claude without `PATH`/`SystemRoot`.
#[derive(Clone)]
pub struct RunOptions {
    /// The environment the analysis claude children start from and the login probe decides on.
    pub env: HashMap<String, String>,
    /// The same environment exactly as the process has it (no lossy conversion), for the deploy's
    /// children; `None` derives it from `env` (tests).
    pub os_env: Option<Vec<(OsString, OsString)>>,
    /// `None` (production): `Docker::new` as it is.
    pub docker: Option<DockerSetup>,
}

/// Hand-written: the environment holds every secret of the process. Only the counts are printed.
impl std::fmt::Debug for RunOptions {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("RunOptions")
            .field("env_vars", &self.env.len())
            .field("os_env_vars", &self.os_env.as_ref().map(Vec::len))
            .field("docker_setup", &self.docker.is_some())
            .finish()
    }
}

impl RunOptions {
    /// This process's environment: `env` converts non-Unicode values lossily, `os_env` keeps
    /// them (one snapshot for both).
    pub fn from_process() -> RunOptions {
        let exact = proc::parent_env();
        RunOptions {
            env: exact
                .iter()
                .map(|(k, v)| {
                    (
                        k.to_string_lossy().into_owned(),
                        v.to_string_lossy().into_owned(),
                    )
                })
                .collect(),
            os_env: Some(exact),
            docker: None,
        }
    }
}

/// The environment the deploy's claude and prebuild children start from (Ruling 12: exact when
/// the process's own environment is known).
fn deploy_child_env(opts: &RunOptions) -> Vec<(OsString, OsString)> {
    match &opts.os_env {
        Some(exact) => exact.clone(),
        None => opts
            .env
            .iter()
            .map(|(k, v)| (OsString::from(k), OsString::from(v)))
            .collect(),
    }
}

/// Cuts `s` to at most `max_units` UTF-16 code units on a character boundary.
pub fn clip_utf16(s: &str, max_units: usize) -> String {
    let mut units = 0;
    let mut out = String::new();
    for ch in s.chars() {
        units += ch.len_utf16();
        if units > max_units {
            break;
        }
        out.push(ch);
    }
    out
}

/// The heartbeat's host name: trimmed, cut to 100 UTF-16 units, `unknown` when absent.
pub fn hostname_from(raw: Option<&str>) -> String {
    match raw.map(str::trim).filter(|h| !h.is_empty()) {
        Some(h) => clip_utf16(h, HOSTNAME_MAX_UNITS),
        None => "unknown".to_string(),
    }
}

fn os_hostname() -> String {
    let from_env = ["COMPUTERNAME", "HOSTNAME"]
        .iter()
        .find_map(|k| std::env::var(k).ok().filter(|v| !v.trim().is_empty()));
    let raw = from_env.or_else(|| {
        let out = proc::run(&mut Command::new("hostname"), None, Duration::from_secs(5)).ok()?;
        (out.exit_code == 0 && !out.timed_out).then_some(out.stdout)
    });
    hostname_from(raw.as_deref())
}

fn sleep_unless_stopped(stop: &AtomicBool, total: Duration) {
    let end = Instant::now() + total;
    while !stop.load(Ordering::Relaxed) {
        let now = Instant::now();
        if now >= end {
            return;
        }
        std::thread::sleep((end - now).min(STOP_CHECK));
    }
}

/// Runs a thread body; a panic in it ends the process instead of leaving a half-dead daemon.
/// The message is not repeated here: the panic hook already logged it, masked with the secrets
/// of the claim in progress, which have been dropped by the time the panic arrives here.
fn guarded<T>(name: &str, f: impl FnOnce() -> T) -> T {
    match catch_unwind(AssertUnwindSafe(f)) {
        Ok(v) => v,
        Err(_) => {
            log::error(&format!(
                "worker-rs fatal: {name} thread panicked (see the panic line above)"
            ));
            std::process::exit(1);
        }
    }
}

fn mcp_out_file(config: &Config) -> PathBuf {
    let dir = config
        .repos_dir
        .parent()
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from("."));
    dir.join(format!("worker-mcp-{}.json", config.worker_id))
}

/// Production entry point. `Err` = a fatal condition (the reason, without the `worker-rs fatal:`
/// prefix), returned after the three threads have stopped; `main` logs it and exits with code 1.
/// A job thread still in a round may be running then, and the line may come up to 5 s later.
/// `Ok` only when `stop` was set from outside (tests); `main` never sets it.
pub fn run(config: Config, timings: Timings, stop: Arc<AtomicBool>) -> Result<(), String> {
    run_with(config, timings, stop, RunOptions::from_process())
}

/// [`run`] with injected options. On a fatal condition the stop flag is set, the three threads
/// are joined, the job threads get 5 s to end (one still in a round is left running), and the
/// reason is returned.
pub fn run_with(
    config: Config,
    timings: Timings,
    stop: Arc<AtomicBool>,
    opts: RunOptions,
) -> Result<(), String> {
    // `Config::from_env` reads the deploy settings for these kinds; a hand-built config may not
    if (takes(&config, "DEPLOY") || takes(&config, "UNDEPLOY")) && config.deploy.is_none() {
        return Err("DEPLOY/UNDEPLOY configured without deploy settings".to_string());
    }
    // closing needs docker (stop the deployment, read the artifact) and the close settings
    if takes(&config, "CLOSE") && (config.deploy.is_none() || config.close.is_none()) {
        return Err("CLOSE configured without deploy and close settings".to_string());
    }
    if config.jobs.needs_docker() && config.deploy.is_none() {
        return Err("RECONCILE/DOCKER_GC configured without deploy settings".to_string());
    }
    log::add_configured_secrets(&configured_tokens(&config));
    let mcp = McpSupport::init(&config.home.join(".claude.json"), &mcp_out_file(&config));
    for line in startup_lines(&config) {
        match line.level {
            Level::Info => log::info(&line.text),
            Level::Warn => log::warn(&line.text),
        }
    }

    let supports = supports_for(&config.kinds);
    let api = ApiClient::new(
        &config.api_base_url,
        &config.api_key,
        &config.worker_id,
        &config.kinds,
    )
    .with_supports(&supports);
    let dead_letter = DeadLetter::new(&config.dead_letter_dir, &config.worker_id);
    let cache = GitCache {
        repos_dir: config.repos_dir.clone(),
        github_pat: config.github_pat.clone(),
        gitlab_token: config.gitlab_token.clone(),
        lock_wait: Duration::from_secs(60),
        lock_poll: Duration::from_millis(500),
        git_timeout: Duration::from_secs(600),
    };
    let claude = ClaudeExec {
        cli: config.claude_cli.clone(),
        mcp,
    };
    let auth: Mutex<AuthState> = Mutex::new(AuthState::default());
    let hostname = os_hostname();
    let parent_env: Vec<(String, String)> = opts
        .env
        .iter()
        .map(|(k, v)| (k.clone(), v.clone()))
        .collect();
    let parent_env_os = deploy_child_env(&opts);

    let shared = Shared {
        config: &config,
        timings: &timings,
        stop: &stop,
        api: &api,
        dead_letter: &dead_letter,
        cache: &cache,
        claude: &claude,
        auth: &auth,
        hostname: &hostname,
        env: &opts.env,
        parent_env: &parent_env,
        parent_env_os: &parent_env_os,
        docker_setup: opts.docker.as_ref(),
    };
    // outside the scope: a job in a long round must not hold back the end of the worker
    let job_threads = jobs::spawn(
        JobsContext {
            cfg: config.jobs.clone(),
            worker_id: config.worker_id.clone(),
            api_base_url: config.api_base_url.clone(),
            api_key: config.api_key.clone(),
            deploy: config.deploy.clone(),
            docker_setup: opts.docker.clone(),
            cache: cache.clone(),
            home: config.home.clone(),
            env: opts.env.clone(),
            hostname: hostname.clone(),
            clock: Arc::new(SystemClock),
            on_loop_fault: log::error,
        },
        stop.clone(),
    );
    let outcome = std::thread::scope(|s| {
        let polling = s.spawn(|| guarded("polling", || shared.poll_loop()));
        s.spawn(|| guarded("heartbeat", || shared.heartbeat_loop()));
        s.spawn(|| guarded("admin", || shared.admin_loop()));
        // `guarded` exits the process on a panic, so a join error is not expected here.
        let outcome = polling
            .join()
            .unwrap_or_else(|_| Err("polling thread ended abnormally".to_string()));
        // Whatever ended the polling thread ends the other two as well.
        stop.store(true, Ordering::Relaxed);
        outcome
    });
    job_threads.wait_up_to(JOBS_SHUTDOWN_WAIT);
    outcome
}

struct Shared<'a> {
    config: &'a Config,
    timings: &'a Timings,
    stop: &'a AtomicBool,
    api: &'a ApiClient,
    dead_letter: &'a DeadLetter,
    cache: &'a GitCache,
    claude: &'a ClaudeExec,
    auth: &'a Mutex<AuthState>,
    hostname: &'a str,
    env: &'a HashMap<String, String>,
    parent_env: &'a [(String, String)],
    /// The same environment for the deploy's claude and prebuild children.
    parent_env_os: &'a [(OsString, OsString)],
    docker_setup: Option<&'a DockerSetup>,
}

/// The deploy pieces, built once on the polling thread (the only thread that deploys).
struct DeployRuntime {
    docker: Docker,
    dns: Option<Cloudflare>,
    worktrees: Worktrees,
}

/// The docker of the settings, shared by deploys and the periodic jobs.
pub(crate) fn docker_for(cfg: &DeployConfig, setup: Option<&DockerSetup>) -> Docker {
    let docker = Docker::new(cfg);
    match setup {
        Some(change) => change(docker),
        None => docker,
    }
}

impl DeployRuntime {
    fn new(cfg: &DeployConfig, setup: Option<&DockerSetup>) -> DeployRuntime {
        DeployRuntime {
            docker: docker_for(cfg, setup),
            dns: cfg.dns.as_ref().map(Cloudflare::new),
            worktrees: Worktrees {
                root: cfg.worktree_root.clone(),
            },
        }
    }
}

/// The `supports` tokens of the claim URL: what this worker's configured kinds can do. Java's
/// order in `WorkerHttpClient.SUPPORTS` (`closeKeepBranch`, `deployOverrides`, `closePatch`).
pub fn supports_for(kinds: &[String]) -> Vec<&'static str> {
    let has = |k: &str| kinds.iter().any(|x| x == k);
    let mut tokens = Vec::new();
    if has("CLOSE") {
        tokens.push(CLOSE_SUPPORTS);
    }
    if has("DEPLOY") {
        tokens.push(DEPLOY_SUPPORTS);
    }
    if has("CLOSE") {
        tokens.push(PATCH_SUPPORTS);
    }
    tokens
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Level {
    Info,
    Warn,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct StartupLine {
    pub level: Level,
    pub text: String,
}

fn startup_line(level: Level, text: impl Into<String>) -> StartupLine {
    StartupLine {
        level,
        text: text.into(),
    }
}

/// Warning of a worker that takes `CLOSE` without a note vault: every close fails at the vault
/// check (before anything irreversible), so it is said once at startup.
pub const CLOSE_WITHOUT_VAULT_WARNING: &str = "CLOSE 종류를 처리하지만 CLOSE_OBSIDIAN_VAULT_DIR이 설정되지 않았습니다 — 종료 작업은 노트 단계 확인에서 실패합니다";

/// Warning of a worker that takes `CLOSE` with a vault setting that is not a folder (a file, or
/// nothing there yet): every close fails at the same vault check (`노트: 볼트 폴더가 없습니다`).
pub fn close_vault_not_a_folder_warning(vault: &std::path::Path) -> String {
    format!(
        "CLOSE 종류를 처리하지만 CLOSE_OBSIDIAN_VAULT_DIR이 폴더가 아닙니다({}) — 종료 작업은 노트 단계 확인에서 실패합니다",
        vault.display()
    )
}

/// The lines written at startup after the MCP preparation, in order.
pub fn startup_lines(config: &Config) -> Vec<StartupLine> {
    let mut started = format!(
        "worker-rs started: id={} kinds={}",
        config.worker_id,
        config.kinds.join(",")
    );
    if !config.jobs.owned.is_empty() {
        let names: Vec<&str> = config.jobs.owned.iter().map(|j| j.name()).collect();
        started.push_str(&format!(" jobs={}", names.join(",")));
    }
    let mut lines = vec![startup_line(Level::Info, started)];
    if let Some(d) = &config.deploy {
        // settings read for the docker jobs alone: this worker pre-builds nothing
        let only_jobs = config.jobs.needs_docker()
            && !["DEPLOY", "UNDEPLOY", "CLOSE"]
                .iter()
                .any(|k| takes(config, k));
        if !only_jobs {
            lines.push(startup_line(
                Level::Info,
                prebuild_tools_line(&d.toolchains),
            ));
        }
        let (info, warning) = docker_daemon_lines(d.remote_daemon, &d.public_host);
        lines.extend(info.map(|l| startup_line(Level::Info, l)));
        lines.extend(warning.map(|l| startup_line(Level::Warn, l)));
    }
    if let Some(close) = config.close.as_ref().filter(|_| takes(config, "CLOSE")) {
        match close.vault_dir.as_deref() {
            None => lines.push(startup_line(Level::Warn, CLOSE_WITHOUT_VAULT_WARNING)),
            Some(vault) if !vault.is_dir() => lines.push(startup_line(
                Level::Warn,
                close_vault_not_a_folder_warning(vault),
            )),
            Some(_) => {}
        }
    }
    lines.extend(jobs::startup_lines(&config.jobs));
    lines
}

/// Tokens the panic hook hides besides the claim secrets.
fn configured_tokens(config: &Config) -> Vec<String> {
    let mut tokens = vec![config.api_key.clone()];
    tokens.extend(config.github_pat.clone());
    tokens.extend(config.gitlab_token.clone());
    if let Some(dns) = config.deploy.as_ref().and_then(|d| d.dns.as_ref()) {
        tokens.push(dns.token.clone());
    }
    if let Some(c) = &config.close {
        tokens.extend(c.github_pat.clone());
        tokens.extend(c.gitlab_token.clone());
    }
    tokens
}

/// The hosts' closers (Java `List<MergeRequestCloser>`): GitLab over REST with `GITLAB_TOKEN`,
/// GitHub through the `gh` found on `PATH` (Ruling F2) with `GITHUB_PAT`.
fn close_runtime(config: &Config) -> Vec<Box<dyn Closer>> {
    let Some(close) = config.close.as_ref().filter(|_| takes(config, "CLOSE")) else {
        return Vec::new();
    };
    vec![
        Box::new(GitLabCloser::new(
            close.gitlab_token.clone(),
            Box::new(std::thread::sleep),
        )),
        Box::new(GitHubCloser::new(
            PathBuf::from("gh"),
            close.github_pat.clone(),
            Box::new(std::thread::sleep),
        )),
    ]
}

fn takes(config: &Config, kind: &str) -> bool {
    config.kinds.iter().any(|k| k == kind)
}

/// Java `LocalDockerTarget`'s startup lines: (info) a remote daemon is used, (warning) it is
/// paired with a loopback public host.
fn docker_daemon_lines(remote_daemon: bool, public_host: &str) -> (Option<String>, Option<String>) {
    let info = remote_daemon
        .then(|| format!("배포 docker 데몬: 원격 DOCKER_HOST 사용, publicHost={public_host}"));
    (info, remote_config_warning(remote_daemon, public_host))
}

/// Java `DeployPrebuilder.logToolchains`: the configured pre-build toolchains, sorted by name.
fn prebuild_tools_line(toolchains: &BTreeMap<String, Toolchain>) -> String {
    let configured = toolchains
        .iter()
        .map(|(name, tc)| format!("{name}(java={})", tc.java_home))
        .collect::<Vec<_>>()
        .join(", ");
    format!(
        "미리 빌드 도구: {}",
        if configured.is_empty() {
            "없음"
        } else {
            &configured
        }
    )
}

impl Shared<'_> {
    fn stopped(&self) -> bool {
        self.stop.load(Ordering::Relaxed)
    }

    fn heartbeat_loop(&self) {
        while !self.stopped() {
            let auth = self.auth.lock().unwrap_or_else(|e| e.into_inner()).clone();
            let hb = Heartbeat {
                worker_id: self.config.worker_id.clone(),
                hostname: self.hostname.to_string(),
                version: self.config.version.clone(),
                // undetermined stays undetermined (the key is left out), never `false`
                claude_session_ok: auth.ok,
                vpn_status: None,
                mcps: self.claude.mcp.server_names().to_vec(),
                lost_report_count: self.dead_letter.pending_count() as i64,
                claude_auth_method: auth.method,
                claude_auth_expires_at: auth.expires_at,
                dead_report_count: self.dead_letter.dead_count() as i64,
            };
            if let Err(e) = self.api.heartbeat(&hb) {
                log::warn(&format!("heartbeat failed: {e}"));
            }
            sleep_unless_stopped(self.stop, self.timings.heartbeat);
        }
    }

    fn admin_loop(&self) {
        let mut next_probe = Instant::now();
        let mut next_replay = Instant::now() + self.timings.replay;
        while !self.stopped() {
            let now = Instant::now();
            if now >= next_probe {
                let state = auth_probe::probe(self.env, &self.config.home, &self.config.claude_cli);
                *self.auth.lock().unwrap_or_else(|e| e.into_inner()) = state;
                next_probe = Instant::now() + self.timings.auth_check;
            }
            if now >= next_replay {
                self.dead_letter.replay(self.api, REPLAY_MAX_ATTEMPTS);
                next_replay = Instant::now() + self.timings.replay;
            }
            sleep_unless_stopped(self.stop, STOP_CHECK);
        }
    }

    /// Retries the startup notice until it succeeds; `false` when stopped first.
    fn report_startup(&self) -> bool {
        while !self.stopped() {
            match self.api.startup(&self.dead_letter.pending_task_ids()) {
                Ok(()) => {
                    log::info("startup reported");
                    return true;
                }
                Err(e) => {
                    log::warn(&format!("startup notice failed (retrying next cycle): {e}"));
                    sleep_unless_stopped(self.stop, self.timings.poll);
                }
            }
        }
        false
    }

    /// `Err` = fatal (a claim of a kind this worker is not configured for); `Ok` when stopped.
    fn poll_loop(&self) -> Result<(), String> {
        if !self.report_startup() {
            return Ok(());
        }
        let analysis_deps = Deps {
            worker_id: &self.config.worker_id,
            cache: self.cache,
            claude: self.claude,
            analysis_timeout: self.timings.analysis_timeout,
            parent_env: Some(self.parent_env),
        };
        let runtime = self
            .config
            .deploy
            .as_ref()
            .map(|cfg| (cfg, DeployRuntime::new(cfg, self.docker_setup)));
        let deploy_deps = runtime.as_ref().map(|(cfg, rt)| DeployDeps {
            worker_id: &self.config.worker_id,
            cache: self.cache,
            worktrees: &rt.worktrees,
            claude: self.claude,
            docker: &rt.docker,
            dns: rt.dns.as_ref(),
            cfg,
            repos_dir: &self.config.repos_dir,
            parent_env: self.parent_env_os,
            min_regenerate_time: deploy::MIN_REGENERATE_TIME,
        });
        let closers = close_runtime(self.config);
        let close_deps = match (&runtime, self.config.close.as_ref(), deploy_deps.as_ref()) {
            (Some((_, rt)), Some(cfg), Some(deploy)) if takes(self.config, "CLOSE") => {
                Some(CloseDeps {
                    worker_id: &self.config.worker_id,
                    api: self.api,
                    cache: self.cache,
                    worktrees: &rt.worktrees,
                    claude: self.claude,
                    docker: &rt.docker,
                    deploy,
                    closers: &closers,
                    cfg,
                    repos_dir: &self.config.repos_dir,
                    today: close::seoul_today,
                })
            }
            _ => None,
        };
        let override_root = overrides::override_root(&self.config.repos_dir);
        // Only a worker that takes DEPLOY (the one kind that writes override copies) sweeps them:
        // an analysis-only worker sharing `REPOS_DIR` must never ask for the active list or
        // delete anything there (Ruling 18; unlike Java, where every worker sweeps).
        let mut overrides_swept = !takes(self.config, "DEPLOY");
        while !self.stopped() {
            // Java `cleanStaleDeployOverrides`: after the startup notice (which has turned this
            // worker's interrupted deploys into failures, so they are off the active list), once
            // per poll until a sweep succeeds. A failed sweep never holds back the claim.
            if !overrides_swept {
                overrides_swept = overrides::startup_sweep(&override_root, self.api);
            }
            match self.api.next_task() {
                Err(e) => log::warn(&format!("next-task 폴링 실패: {e}")),
                Ok(None) => {}
                Ok(Some(task)) => {
                    log::info(&format!(
                        "작업 claim: id={} kind={} repo={}/{}",
                        task.id, task.kind, task.github_repo, task.github_branch
                    ));
                    if !takes(self.config, &task.kind) {
                        // Fail-stop: a server that ignored `kinds` would otherwise hand this
                        // worker one foreign task per poll. Not processed, not reported.
                        log::error(&format!(
                            "task {} has kind {} which this worker does not process - stopping; the server's dead-worker recovery puts it back in the queue or marks it failed, depending on its state",
                            task.id, task.kind
                        ));
                        return Err(fatal_wrong_kind(&task.kind, task.id));
                    }
                    self.process(
                        &task,
                        &analysis_deps,
                        deploy_deps.as_ref(),
                        close_deps.as_ref(),
                    )?;
                }
            }
            sleep_unless_stopped(self.stop, self.timings.poll);
        }
        Ok(())
    }

    /// Processes one claim and reports it. While it runs, the panic hook also masks the claim's
    /// secret env values (a panic message can quote them, and the hook runs before any catch).
    /// `Err` only for a kind without its pieces (`run_with` refuses that configuration).
    fn process(
        &self,
        task: &TaskClaim,
        analysis_deps: &Deps,
        deploy_deps: Option<&DeployDeps>,
        close_deps: Option<&CloseDeps>,
    ) -> Result<(), String> {
        let _secrets = log::task_secrets(SecretMasker::from_claim(task));
        let result = match (task.kind.as_str(), deploy_deps, close_deps) {
            ("ANALYSIS", _, _) => analysis::process(task, analysis_deps),
            ("DEPLOY", Some(deps), _) => self.deploy(task, deps),
            ("UNDEPLOY", Some(deps), _) => deploy::process_undeploy(task, deps),
            // the close flow writes Java `TaskCloser`'s own `작업 종료 완료/실패` lines itself
            ("CLOSE", _, Some(deps)) => close::process_close(task, deps),
            _ => return Err(fatal_wrong_kind(&task.kind, task.id)),
        };
        // `배포 완료 …` / `배포 중지 완료 …` come after the report like in Java, which writes them
        // once `reportTerminal` has returned, whether the result went out or into the dead letter.
        let completion = deploy::completion_line(task, &result);
        let delivered = report::report_terminal(
            self.api,
            self.dead_letter,
            task.id,
            result,
            &self.timings.backoff,
        );
        if let Some(line) = completion {
            log::info(&line);
        }
        log::info(&format!(
            "task {} reported (delivered={delivered})",
            task.id
        ));
        Ok(())
    }

    /// Java `processDeploy`: the build log goes out live, line by line, as chunks numbered from
    /// 0 for the task, each with its line break.
    fn deploy(&self, task: &TaskClaim, deps: &DeployDeps) -> ResultRequest {
        let mut seq: i32 = 0;
        let mut relay = |line: &str| {
            self.api.post_deploy_log(task.id, seq, &format!("{line}\n"));
            seq = seq.wrapping_add(1);
        };
        deploy::process_deploy(task, deps, &mut relay)
    }
}

/// Reason for the fatal stop after a claim of a kind this worker does not take. The phase-1
/// wording ("does not implement") is kept on purpose (tests pin it); it also covers a kind that
/// is implemented but not configured.
pub fn fatal_wrong_kind(kind: &str, task_id: i64) -> String {
    format!("claimed a task of a kind this worker does not implement: {kind} (task {task_id})")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn run_options_debug_prints_no_env_values() {
        let opts = RunOptions {
            docker: None,
            env: HashMap::from([(
                "WORKER_API_KEY".to_string(),
                "run-options-secret".to_string(),
            )]),
            os_env: Some(vec![("WORKER_API_KEY".into(), "run-options-secret".into())]),
        };
        for text in [format!("{opts:?}"), format!("{opts:#?}")] {
            assert!(!text.contains("run-options-secret"), "{text}");
            assert!(!text.contains("WORKER_API_KEY"), "{text}");
        }
    }

    #[test]
    fn deploy_children_get_the_exact_process_environment() {
        let exact: Vec<(OsString, OsString)> = vec![("A".into(), "1".into())];
        let opts = RunOptions {
            env: HashMap::from([("B".to_string(), "2".to_string())]),
            os_env: Some(exact.clone()),
            docker: None,
        };
        assert_eq!(deploy_child_env(&opts), exact);
        // no exact form (tests): derived from the map
        let opts = RunOptions {
            os_env: None,
            ..opts
        };
        assert_eq!(
            deploy_child_env(&opts),
            vec![(OsString::from("B"), OsString::from("2"))]
        );
        // production keeps both forms of one snapshot of the process environment
        let process = RunOptions::from_process();
        let exact = process
            .os_env
            .as_ref()
            .expect("the exact environment is kept");
        assert_eq!(exact.len(), process.env.len());
        for (k, _) in exact {
            assert!(process.env.contains_key(&*k.to_string_lossy()), "{k:?}");
        }
    }

    #[test]
    fn wrong_kind_reason_names_kind_and_task() {
        assert_eq!(
            fatal_wrong_kind("DEPLOY", 7),
            "claimed a task of a kind this worker does not implement: DEPLOY (task 7)"
        );
    }

    #[test]
    fn hostname_is_cut_to_100_utf16_units() {
        let long = "가".repeat(150);
        assert_eq!(hostname_from(Some(&long)).encode_utf16().count(), 100);
        // an emoji straddling the limit is dropped whole: 1 + 49 emoji = 99 units
        let emoji = format!("a{}", "😀".repeat(60));
        let cut = hostname_from(Some(&emoji));
        assert_eq!(cut.encode_utf16().count(), 99);
        assert!(cut.starts_with('a'));
        assert_eq!(hostname_from(Some("  host-a \n")), "host-a");
    }

    #[test]
    fn missing_or_blank_hostname_is_unknown() {
        assert_eq!(hostname_from(None), "unknown");
        assert_eq!(hostname_from(Some("  \n")), "unknown");
    }

    #[test]
    fn default_timings_match_the_constants() {
        let t = Timings::default();
        assert_eq!(t.poll, Duration::from_secs(5));
        assert_eq!(t.heartbeat, Duration::from_secs(10));
        assert_eq!(t.replay, Duration::from_secs(60));
        assert_eq!(t.auth_check, Duration::from_secs(300));
        assert_eq!(t.analysis_timeout, Duration::from_secs(600));
        assert_eq!(t.backoff.len(), 5);
    }

    #[test]
    fn prebuild_tools_line_follows_java_wording() {
        let mut tools = BTreeMap::new();
        assert_eq!(prebuild_tools_line(&tools), "미리 빌드 도구: 없음");
        for (name, home) in [("jdk8-maven", "/jdk8"), ("jdk11-maven", "/jdk11")] {
            let tc = Toolchain {
                java_home: home.to_string(),
                path: vec![],
            };
            tools.insert(name.to_string(), tc);
        }
        assert_eq!(
            prebuild_tools_line(&tools),
            "미리 빌드 도구: jdk11-maven(java=/jdk11), jdk8-maven(java=/jdk8)"
        );
    }

    #[test]
    fn docker_daemon_lines_follow_local_docker_target() {
        assert_eq!(docker_daemon_lines(false, "localhost"), (None, None));
        assert_eq!(
            docker_daemon_lines(true, "build.example.test"),
            (
                Some(
                    "배포 docker 데몬: 원격 DOCKER_HOST 사용, publicHost=build.example.test".into()
                ),
                None
            )
        );
        let (info, warning) = docker_daemon_lines(true, "localhost");
        assert_eq!(
            info.as_deref(),
            Some("배포 docker 데몬: 원격 DOCKER_HOST 사용, publicHost=localhost")
        );
        assert_eq!(warning, remote_config_warning(true, "localhost"));
        assert!(warning.is_some());
    }
}
