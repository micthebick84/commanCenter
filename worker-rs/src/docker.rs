//! Docker layer of the Rust deploy (Java `LocalDockerTarget`, `PortAllocator`, `PublicRoute`):
//! build, run (or create / cp / start), port choice with a port-conflict retry, health check,
//! restart policy, container-log relay, stop, status and the base-image check.
//!
//! Every docker call is the CLI and inherits the worker's environment (`DOCKER_HOST`). The
//! argument lists start with the word `docker` like the Java lists do (the golden files pin them);
//! the program that is really started is [`DeployConfig::docker_bin`].
//!
//! Differences from Java, both decided in the design (2026-11-29 sections 2 and 7):
//! - every line that leaves this module (sink, result log, failure text) goes through the
//!   [`SecretMasker`];
//! - a failed `docker run` (or `docker start` on the override path) whose output says the port is
//!   taken is retried with another port, up to three attempts in all.
//!
//! Failures: [`DeployFailed::exception`] is the simple name of the Java exception the generic
//! catch of `DeployService` would put in front of the message (`ProcessException`, `IOException`,
//! `IllegalStateException`); it is `None` for the failures `LocalDockerTarget` raises as
//! `DeployFailedException` (their message is final). [`DeployFailed::reason`] joins the two.

use crate::claude::tail_utf16;
use crate::config::DeployConfig;
use crate::dockerfile::java_parse_int;
use crate::mask::SecretMasker;
use crate::{contract, log, proc};
use regex::Regex;
use std::collections::HashSet;
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::OnceLock;
use std::time::Duration;

const DOCKER: &str = "docker";
const LOG_TAIL_UNITS: usize = 8000;
const CONTAINER_LOG_UNITS: usize = 4000;
/// Port-conflict attempts in all (the first one included).
const MAX_PORT_ATTEMPTS: usize = 3;
const PORT_CONFLICT_PHRASES: [&str; 3] = [
    "port is already allocated",
    "address already in use",
    "ports are not available",
];

// ---- types -------------------------------------------------------------------------------

/// Java `DeployTarget.DeploySpec`; `env`, `labels` and `build_args` keep their order.
#[derive(Clone)]
pub struct DeploySpec {
    pub task_id: i64,
    pub context_dir: PathBuf,
    pub image: String,
    pub container: String,
    pub container_port: u16,
    pub env: Vec<(String, String)>,
    pub labels: Vec<(String, String)>,
    pub build_args: Vec<(String, String)>,
    /// Folder with the config-file copies: `create` -> `cp` -> `start` instead of `run`.
    pub override_dir: Option<PathBuf>,
}

// Hand-written: `env` holds the claim's values, secrets included; only the keys are printed.
impl std::fmt::Debug for DeploySpec {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let keys: Vec<&str> = self.env.iter().map(|(k, _)| k.as_str()).collect();
        f.debug_struct("DeploySpec")
            .field("task_id", &self.task_id)
            .field("context_dir", &self.context_dir)
            .field("image", &self.image)
            .field("container", &self.container)
            .field("container_port", &self.container_port)
            .field("env_keys", &keys)
            .field("labels", &self.labels)
            .field("build_args", &self.build_args)
            .field("override_dir", &self.override_dir)
            .finish()
    }
}

/// Public (Traefik) mode: shared network and routing labels.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PublicMode {
    pub network: String,
    pub base_domain: String,
    pub slug_suffix: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Deployed {
    pub container_id: String,
    pub host_port: u16,
    pub url: String,
    pub log: String,
}

/// A deploy failure: `message` is the reason (masked).
///
/// Result-log rules (Java drops the target log when a generic exception ends the deploy):
/// - `exception` is `None`: `log` is the masked tail of the deploy log.
/// - `exception` is `Some`: `log` is empty (the relay sink already carried the live lines and
///   `message` carries the output tail).
/// - `conflict_note` is set only for the failure after the 3rd port conflict: the tried-ports
///   line (`[포트 충돌: a, b, c — 3번 모두 사용 중]`), which belongs in the result log.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DeployFailed {
    pub message: String,
    pub log: String,
    pub conflict_note: Option<String>,
    /// Java exception class a generic catch would prefix (`ProcessException`, `IOException`,
    /// `IllegalStateException`); `None` when the message is final as it stands.
    pub exception: Option<&'static str>,
}

impl DeployFailed {
    /// The reason as `DeployService` reports it: `<exception>: <message>` or the bare message.
    pub fn reason(&self) -> String {
        match self.exception {
            Some(name) => format!("{name}: {}", self.message),
            None => self.message.clone(),
        }
    }
}

impl std::fmt::Display for DeployFailed {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.reason())
    }
}

impl std::error::Error for DeployFailed {}

/// Result of the HTTP readiness judgement.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Readiness {
    NotYet,
    Ready,
    AppFailed,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ContainerStatus {
    Running,
    Stopped,
    Unknown,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ImageAvailability {
    Present,
    Missing,
    Unknown,
}

/// `docker inspect -f {{.State.Running}} {{.State.ExitCode}}`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ContainerState {
    pub running: bool,
    pub exit_code: i32,
}

/// Time limits of the single docker calls (the build limit comes from the config).
#[derive(Debug, Clone)]
pub struct Timeouts {
    /// `run`, `create`, `cp`, `start`.
    pub run: Duration,
    pub rm: Duration,
    pub ps: Duration,
    pub inspect: Duration,
    pub logs: Duration,
    pub update: Duration,
    pub stop: Duration,
    /// `image inspect`, `manifest inspect`.
    pub image: Duration,
}

impl Default for Timeouts {
    fn default() -> Timeouts {
        Timeouts {
            run: Duration::from_secs(120),
            rm: Duration::from_secs(60),
            ps: Duration::from_secs(30),
            inspect: Duration::from_secs(30),
            logs: Duration::from_secs(30),
            update: Duration::from_secs(30),
            stop: Duration::from_secs(60),
            image: Duration::from_secs(60),
        }
    }
}

/// Judges one HTTP probe of the readiness URL: the status code, or -1 for no answer.
pub type Probe = Box<dyn Fn(&str) -> i32 + Send + Sync>;

// ---- names --------------------------------------------------------------------------------

pub fn container_name(task_id: i64) -> String {
    format!("netis-task-{task_id}")
}

/// `netis-task-<id>:<first 7 chars of the commit | latest>` (`DeployService.imageName`).
pub fn image_name(task_id: i64, sha: Option<&str>) -> String {
    let tag: String = match sha {
        Some(s) => s.chars().take(7).collect(),
        None => "latest".to_string(),
    };
    format!("netis-task-{task_id}:{tag}")
}

// ---- argument lists (Java buildCommand / buildRunArgs / buildCreateArgs / buildCopyArgs) ----

/// `docker build -t <image> --label k=v ... --build-arg k=v ... .`
pub fn build_args(spec: &DeploySpec) -> Vec<String> {
    let mut args: Vec<String> = [DOCKER, "build", "-t", spec.image.as_str()]
        .iter()
        .map(|s| s.to_string())
        .collect();
    for (k, v) in &spec.labels {
        args.push("--label".to_string());
        args.push(format!("{k}={v}"));
    }
    for (k, v) in &spec.build_args {
        args.push("--build-arg".to_string());
        args.push(format!("{k}={v}"));
    }
    args.push(".".to_string());
    args
}

fn container_args(
    head: &[&str],
    spec: &DeploySpec,
    host_port: u16,
    public: Option<&PublicMode>,
) -> Vec<String> {
    let mut args: Vec<String> = head.iter().map(|s| s.to_string()).collect();
    args.push("--name".to_string());
    args.push(spec.container.clone());
    args.push("-p".to_string());
    args.push(format!("{host_port}:{}", spec.container_port));
    for (k, v) in &spec.labels {
        args.push("--label".to_string());
        args.push(format!("{k}={v}"));
    }
    for (k, v) in &spec.env {
        args.push("-e".to_string());
        args.push(format!("{k}={v}"));
    }
    if let Some(p) = public {
        args.push("--network".to_string());
        args.push(p.network.clone());
        for label in route::labels(
            spec.task_id,
            spec.container_port,
            &p.base_domain,
            &p.slug_suffix,
        ) {
            args.push("--label".to_string());
            args.push(label);
        }
    }
    args.push(spec.image.clone());
    args
}

/// `docker run -d ...` (no `--restart`: it is given after the health check, see [`Docker::deploy`]).
pub fn run_args(spec: &DeploySpec, host_port: u16, public: Option<&PublicMode>) -> Vec<String> {
    container_args(&[DOCKER, "run", "-d"], spec, host_port, public)
}

/// `docker create ...`: like [`run_args`] for the path that copies config files before `start`.
pub fn create_args(spec: &DeploySpec, host_port: u16, public: Option<&PublicMode>) -> Vec<String> {
    container_args(&[DOCKER, "create"], spec, host_port, public)
}

/// `docker cp <dir><sep>. <container>:/opt/netis-override/`; the trailing `<sep>.` copies the
/// contents of the folder, not the folder.
pub fn copy_args(override_dir_absolute: &str, separator: &str, container: &str) -> Vec<String> {
    vec![
        DOCKER.to_string(),
        "cp".to_string(),
        format!("{override_dir_absolute}{separator}."),
        format!("{container}:{}/", contract::deploy_override_container_dir()),
    ]
}

/// [`copy_args`] for a folder on this machine (absolute path, this OS's separator).
pub fn copy_args_for(override_dir: &Path, container: &str) -> Vec<String> {
    let abs = std::path::absolute(override_dir).unwrap_or_else(|_| override_dir.to_path_buf());
    copy_args(
        &abs.to_string_lossy(),
        std::path::MAIN_SEPARATOR_STR,
        container,
    )
}

/// The `run`/`create` command as shown in the deploy log: `-e` values are always `•••`.
pub fn run_echo(
    spec: &DeploySpec,
    host_port: u16,
    public: Option<&PublicMode>,
    with_override: bool,
) -> String {
    let mut echo = format!(
        "{DOCKER}{} --name {} -p {host_port}:{}",
        if with_override { " create" } else { " run -d" },
        spec.container,
        spec.container_port
    );
    for (k, v) in &spec.labels {
        echo.push_str(&format!(" --label {k}={v}"));
    }
    for (k, _) in &spec.env {
        echo.push_str(&format!(" -e {k}=•••"));
    }
    if let Some(p) = public {
        echo.push_str(&format!(" --network {}", p.network));
        for label in route::labels(
            spec.task_id,
            spec.container_port,
            &p.base_domain,
            &p.slug_suffix,
        ) {
            echo.push_str(&format!(" --label {label}"));
        }
    }
    echo.push(' ');
    echo.push_str(&spec.image);
    echo
}

// ---- ports ---------------------------------------------------------------------------------

/// First free host port in `from..=to` (Java `PortAllocator.allocateFor`), skipping the ports
/// docker already publishes and those tried before. A local daemon also needs the port to be
/// bindable here; a remote one publishes on another machine, so no local bind test.
pub fn pick_port(
    from: u16,
    to: u16,
    published: &HashSet<u16>,
    tried: &HashSet<u16>,
    remote: bool,
) -> Result<u16, String> {
    for port in from..=to {
        if published.contains(&port) || tried.contains(&port) {
            continue;
        }
        if remote || std::net::TcpListener::bind(("0.0.0.0", port)).is_ok() {
            return Ok(port);
        }
    }
    Err(format!("사용 가능한 포트가 범위에 없음: {from}-{to}"))
}

/// Host ports in `docker ps --format {{.Ports}}` output, e.g. `0.0.0.0:19000->8080/tcp`.
/// Like Java, a number beyond `int` ends the scan (what was found before stays); numbers that
/// fit `int` but not a port are dropped.
pub fn parse_published_ports(ps_output: &str) -> HashSet<u16> {
    static RE: OnceLock<Regex> = OnceLock::new();
    let re = RE.get_or_init(|| Regex::new(r":([0-9]+)->").expect("valid published-port regex"));
    let mut ports = HashSet::new();
    for caps in re.captures_iter(ps_output) {
        match caps[1].parse::<i32>() {
            Ok(v) => {
                if let Ok(p) = u16::try_from(v) {
                    ports.insert(p);
                }
            }
            Err(_) => break,
        }
    }
    ports
}

/// The output of a failed `run` / `start` says the host port is taken (case-insensitive).
pub fn is_port_conflict(output: &str) -> bool {
    let lower = output.to_lowercase();
    PORT_CONFLICT_PHRASES.iter().any(|p| lower.contains(p))
}

// ---- judgements (pure) -----------------------------------------------------------------------

/// First app-startup-failure phrase found in the logs (`STARTUP_FAILURE_MARKERS` order).
pub fn startup_failure_marker(logs: Option<&str>) -> Option<&'static str> {
    let logs = logs.filter(|l| !l.is_empty())?;
    contract::deploy_texts()
        .startup_failure_markers
        .iter()
        .map(String::as_str)
        .find(|m| logs.contains(m))
}

/// HTTP status -> readiness: no answer (<= 0) is not yet, anything but 404 is serving, and 404
/// is serving unless the container log (read only then, through `logs`) shows a startup failure.
pub fn judge_readiness<F: FnOnce() -> Option<String>>(http_status: i32, logs: F) -> Readiness {
    if http_status <= 0 {
        return Readiness::NotYet;
    }
    if http_status != 404 {
        return Readiness::Ready;
    }
    let logs = logs();
    if startup_failure_marker(logs.as_deref()).is_some() {
        Readiness::AppFailed
    } else {
        Readiness::Ready
    }
}

/// Java `String.trim()`: drops every char up to U+0020 at both ends.
fn java_trim(s: &str) -> &str {
    s.trim_matches(|c: char| c <= ' ')
}

fn is_java_space(c: char) -> bool {
    matches!(c, ' ' | '\t' | '\n' | '\x0B' | '\x0C' | '\r')
}

/// `docker inspect -f "{{.State.Running}} {{.State.ExitCode}}"` -> state; any failure is
/// not-running with exit code -1.
pub fn parse_container_state(exit_code: i32, stdout: &str) -> ContainerState {
    if exit_code != 0 {
        return ContainerState {
            running: false,
            exit_code: -1,
        };
    }
    let mut parts = java_trim(stdout)
        .split(is_java_space)
        .filter(|p| !p.is_empty());
    let running = parts.next() == Some("true");
    let exit = parts
        .next()
        .and_then(|p| java_parse_int(java_trim(p)))
        .unwrap_or(-1);
    ContainerState {
        running,
        exit_code: exit,
    }
}

/// `docker inspect -f "{{.State.Running}}|{{.State.Restarting}}"` -> status. Only a missing
/// container is `Stopped`; an unreachable daemon is `Unknown`.
pub fn classify_status(exit_code: i32, stdout: Option<&str>) -> ContainerStatus {
    let out = stdout.unwrap_or("");
    if exit_code != 0 {
        return if out.to_lowercase().contains("no such") {
            ContainerStatus::Stopped
        } else {
            ContainerStatus::Unknown
        };
    }
    let mut parts = java_trim(out).split('|');
    let running = parts.next() == Some("true");
    let restarting = parts.next() == Some("true");
    if running || restarting {
        ContainerStatus::Running
    } else {
        ContainerStatus::Stopped
    }
}

/// `docker manifest inspect` -> availability; only `no such manifest` is a sure `Missing`
/// (a missing and a private repository both look like a refusal).
pub fn classify_manifest_inspect(exit_code: i32, output: Option<&str>) -> ImageAvailability {
    if exit_code == 0 {
        return ImageAvailability::Present;
    }
    if output.is_some_and(|o| o.to_lowercase().contains("no such manifest")) {
        return ImageAvailability::Missing;
    }
    ImageAvailability::Unknown
}

// ---- public route (Java PublicRoute) --------------------------------------------------------

pub mod route {
    use regex::Regex;

    /// `task-<id><suffix>`: router / service name and sub-domain.
    pub fn slug(task_id: i64, suffix: &str) -> String {
        format!("task-{task_id}{suffix}")
    }

    /// `<slug>.<base domain>`.
    pub fn hostname(task_id: i64, base_domain: &str, suffix: &str) -> String {
        format!("{}.{base_domain}", slug(task_id, suffix))
    }

    pub fn url(task_id: i64, base_domain: &str, suffix: &str) -> String {
        format!("https://{}", hostname(task_id, base_domain, suffix))
    }

    /// The three Traefik labels (`key=value`).
    pub fn labels(
        task_id: i64,
        container_port: u16,
        base_domain: &str,
        suffix: &str,
    ) -> Vec<String> {
        let s = slug(task_id, suffix);
        vec![
            "traefik.enable=true".to_string(),
            format!(
                "traefik.http.routers.{s}.rule=Host(`{}`)",
                hostname(task_id, base_domain, suffix)
            ),
            format!("traefik.http.services.{s}.loadbalancer.server.port={container_port}"),
        ]
    }

    /// Host name -> task id, only for exactly `task-<1..18 digits><suffix>.<base domain>` (host
    /// trimmed and lower-cased like Java; the domain and suffix are compared as given).
    pub fn task_id_of(host: &str, base_domain: &str, suffix: &str) -> Option<i64> {
        let pattern = format!(
            "^task-([0-9]{{1,18}}){}\\.{}$",
            regex::escape(suffix),
            regex::escape(base_domain)
        );
        let re = Regex::new(&pattern).ok()?;
        let host = super::java_trim(host).to_lowercase();
        re.captures(&host)?.get(1)?.as_str().parse::<i64>().ok()
    }
}

// ---- the docker driver ----------------------------------------------------------------------

/// Tail of `s` of at most `max` UTF-16 units, with a leading `…` when something was cut.
fn tail_java(s: &str, max: usize) -> String {
    let (text, cut) = tail_utf16(s, max);
    if cut { format!("…{text}") } else { text }
}

/// The deploy log being built, and the sink it is relayed to; everything is masked on the way in.
struct Logger<'a> {
    buf: String,
    sink: &'a mut dyn FnMut(&str),
    masker: &'a SecretMasker,
}

impl Logger<'_> {
    /// A line: the buffer gets it with a newline, the sink without (Java `$ cmd` lines).
    fn emit(&mut self, text: &str) {
        let t = self.masker.apply(text);
        self.buf.push_str(&t);
        self.buf.push('\n');
        (self.sink)(&t);
    }

    /// Text as it is (it brings its own newlines), to buffer and sink.
    fn raw(&mut self, text: &str) {
        let t = self.masker.apply(text);
        self.buf.push_str(&t);
        (self.sink)(&t);
    }

    fn sink_only(&mut self, text: &str) {
        let t = self.masker.apply(text);
        (self.sink)(&t);
    }

    fn tail(&self) -> String {
        tail_java(&self.buf, LOG_TAIL_UNITS)
    }

    fn failure(&self, message: &str, exception: Option<&'static str>) -> DeployFailed {
        DeployFailed {
            message: self.masker.apply(message),
            log: if exception.is_some() {
                String::new()
            } else {
                self.tail()
            },
            conflict_note: None,
            exception,
        }
    }

    /// A failed process call as the generic catch of `DeployService` sees it.
    fn process_failure(&self, e: &proc::ProcError) -> DeployFailed {
        let exception = match e {
            proc::ProcError::Failed { .. } => "ProcessException",
            _ => "IOException",
        };
        self.failure(e.message(), Some(exception))
    }
}

enum LaunchError {
    /// `run` / `start` failed because the host port is taken.
    Conflict(proc::ProcError),
    Fatal(DeployFailed),
}

/// Runs the docker CLI for one deploy target. Cheap to build; holds no process state.
pub struct Docker {
    bin: PathBuf,
    public_host: String,
    port_from: u16,
    port_to: u16,
    build_timeout: Duration,
    healthcheck_seconds: u64,
    readiness_seconds: u64,
    readiness_path: String,
    public: Option<PublicMode>,
    remote_daemon: bool,
    timeouts: Timeouts,
    poll_interval: Duration,
    probe: Probe,
    extra_env: Vec<(String, String)>,
}

fn http_probe() -> Probe {
    let agent: ureq::Agent = ureq::Agent::config_builder()
        .http_status_as_error(false)
        .max_redirects(0)
        .max_redirects_will_error(false)
        .proxy(None)
        .timeout_connect(Some(Duration::from_secs(2)))
        .timeout_recv_response(Some(Duration::from_secs(2)))
        .timeout_global(Some(Duration::from_secs(5)))
        .build()
        .into();
    Box::new(move |url| match agent.get(url).call() {
        Ok(resp) => i32::from(resp.status().as_u16()),
        Err(_) => -1,
    })
}

impl Docker {
    pub fn new(cfg: &DeployConfig) -> Docker {
        Docker {
            bin: cfg.docker_bin.clone(),
            public_host: cfg.public_host.clone(),
            port_from: cfg.port_from,
            port_to: cfg.port_to,
            build_timeout: cfg.build_timeout,
            healthcheck_seconds: cfg.healthcheck_seconds,
            readiness_seconds: cfg.readiness_seconds,
            readiness_path: cfg.readiness_path.clone(),
            public: cfg.public_access.then(|| PublicMode {
                network: cfg.network.clone(),
                base_domain: cfg.base_domain.clone(),
                slug_suffix: cfg.slug_suffix.clone(),
            }),
            remote_daemon: cfg.remote_daemon,
            timeouts: Timeouts::default(),
            poll_interval: Duration::from_secs(1),
            probe: http_probe(),
            extra_env: Vec::new(),
        }
    }

    /// Replaces the readiness probe (tests: a fake docker has no server behind its port).
    pub fn with_probe(mut self, probe: Probe) -> Docker {
        self.probe = probe;
        self
    }

    /// Pause before every health-check round (default 1 s).
    pub fn with_poll_interval(mut self, interval: Duration) -> Docker {
        self.poll_interval = interval;
        self
    }

    pub fn with_timeouts(mut self, timeouts: Timeouts) -> Docker {
        self.timeouts = timeouts;
        self
    }

    /// Environment added to every docker call (tests drive the fake docker with it).
    pub fn with_env(mut self, env: Vec<(String, String)>) -> Docker {
        self.extra_env = env;
        self
    }

    /// Runs `args` (whose first word `docker` stands for the configured binary). A timeout and a
    /// spawn failure are errors; a non-zero exit is not (the caller decides).
    fn exec(
        &self,
        args: &[String],
        cwd: Option<&Path>,
        timeout: Duration,
        on_line: Option<&mut dyn FnMut(&str)>,
    ) -> Result<proc::StreamOutput, proc::ProcError> {
        let mut cmd = Command::new(&self.bin);
        cmd.args(&args[1..]);
        if let Some(dir) = cwd {
            cmd.current_dir(dir);
        }
        cmd.envs(self.extra_env.iter().map(|(k, v)| (k, v)));
        let out = proc::run_merged(&mut cmd, timeout, on_line)?;
        if out.timed_out {
            return Err(proc::ProcError::timeout(timeout.as_secs(), args));
        }
        Ok(out)
    }

    /// Runs `docker <args>` for the close artifact step (`args` without the word `docker`; a
    /// timeout message still names it). A timeout and a spawn failure are errors; a non-zero exit
    /// is not (the caller decides). Same environment handling as every other docker call.
    pub fn run_plain(
        &self,
        args: &[String],
        timeout: Duration,
    ) -> Result<proc::StreamOutput, proc::ProcError> {
        let full: Vec<String> = std::iter::once(DOCKER.to_string())
            .chain(args.iter().cloned())
            .collect();
        self.exec(&full, None, timeout, None)
    }

    fn args(rest: &[&str]) -> Vec<String> {
        std::iter::once(DOCKER)
            .chain(rest.iter().copied())
            .map(str::to_string)
            .collect()
    }

    /// `docker ps` ports in use; any failure gives what is known (nothing).
    fn published_ports(&self) -> HashSet<u16> {
        let args = Docker::args(&["ps", "--format", "{{.Ports}}"]);
        match self.exec(&args, None, self.timeouts.ps, None) {
            Ok(out) if out.exit_code == 0 => parse_published_ports(&out.output),
            Ok(_) => HashSet::new(),
            Err(e) => {
                log::warn(&format!("docker ps 포트 조회 실패 (계속): {}", e.message()));
                HashSet::new()
            }
        }
    }

    fn remove_container(&self, container: &str, cwd: Option<&Path>) {
        let args = Docker::args(&["rm", "-f", container]);
        let _ = self.exec(&args, cwd, self.timeouts.rm, None);
    }

    fn inspect_state(&self, container: &str) -> ContainerState {
        let args = Docker::args(&[
            "inspect",
            "-f",
            "{{.State.Running}} {{.State.ExitCode}}",
            container,
        ]);
        match self.exec(&args, None, self.timeouts.inspect, None) {
            Ok(out) => parse_container_state(out.exit_code, &out.output),
            Err(_) => ContainerState {
                running: false,
                exit_code: -1,
            },
        }
    }

    /// Masked first, cut afterwards (a secret at the cut must not leave a half behind).
    fn logs_tail(&self, container: &str, max: usize, masker: &SecretMasker) -> String {
        let args = Docker::args(&["logs", "--tail", "100", container]);
        match self.exec(&args, None, self.timeouts.logs, None) {
            Ok(out) => tail_java(&masker.apply(&out.output), max),
            Err(e) => format!("(docker logs 조회 실패: {})", e.message()),
        }
    }

    /// Longer log for the startup-failure scan; empty when it cannot be read.
    fn logs_for_scan(&self, container: &str) -> String {
        let args = Docker::args(&["logs", "--tail", "2000", container]);
        match self.exec(&args, None, self.timeouts.logs, None) {
            Ok(out) if out.exit_code == 0 => out.output,
            _ => String::new(),
        }
    }

    fn readiness_url(&self, host_port: u16) -> String {
        let path = &self.readiness_path;
        let sep = if path.starts_with('/') { "" } else { "/" };
        format!("http://{}:{host_port}{sep}{path}", self.public_host)
    }

    /// Build, replace the container, run it (retrying a taken port), health check, restart
    /// policy, one relay of the container log. `sink` gets the log live.
    pub fn deploy(
        &self,
        spec: &DeploySpec,
        masker: &SecretMasker,
        sink: &mut dyn FnMut(&str),
    ) -> Result<Deployed, DeployFailed> {
        let mut lg = Logger {
            buf: String::new(),
            sink,
            masker,
        };
        let ctx = spec.context_dir.as_path();

        // 1. build
        let build = build_args(spec);
        lg.emit(&format!("$ {}", build.join(" ")));
        let built = self.exec(
            &build,
            Some(ctx),
            self.build_timeout,
            Some(&mut |line: &str| lg.emit(line)),
        );
        let built = built.map_err(|e| lg.process_failure(&e))?;
        if built.exit_code != 0 {
            return Err(lg.failure(
                &format!("docker build 실패 (exit={})", built.exit_code),
                None,
            ));
        }

        // 2. replace an existing container
        self.remove_container(&spec.container, Some(ctx));

        // 3.-4. port and run, again with another port when the port is taken
        let mut tried_order: Vec<u16> = Vec::new();
        let (container_id, host_port) = loop {
            let tried: HashSet<u16> = tried_order.iter().copied().collect();
            let port = pick_port(
                self.port_from,
                self.port_to,
                &self.published_ports(),
                &tried,
                self.remote_daemon,
            )
            .map_err(|m| lg.failure(&m, Some("IllegalStateException")))?;
            tried_order.push(port);
            match self.launch(spec, port, &mut lg) {
                Ok(id) => break (id, port),
                Err(LaunchError::Fatal(f)) => return Err(f),
                Err(LaunchError::Conflict(err)) => {
                    if tried_order.len() >= MAX_PORT_ATTEMPTS {
                        let ports: Vec<String> = tried_order.iter().map(u16::to_string).collect();
                        let note = format!(
                            "[포트 충돌: {} — {MAX_PORT_ATTEMPTS}번 모두 사용 중]",
                            ports.join(", ")
                        );
                        lg.raw(&format!("{note}\n"));
                        let mut failed = lg.process_failure(&err);
                        failed.conflict_note = Some(note);
                        return Err(failed);
                    }
                    lg.raw(&format!(
                        "[포트 충돌: {port} 사용 중 — 다른 포트로 다시 시도합니다 ({}/{MAX_PORT_ATTEMPTS})]\n",
                        tried_order.len()
                    ));
                    self.remove_container(&spec.container, Some(ctx));
                }
            }
        };

        // 5. health check
        self.health_check(spec, host_port, &mut lg)?;

        // restart policy only after the health check: given at `run` time a startup crash loop
        // would look alive (State.Running) and defeat the check. A failure is only a warning.
        let update = Docker::args(&["update", "--restart", "unless-stopped", &spec.container]);
        match self.exec(&update, Some(ctx), self.timeouts.update, None) {
            Ok(out) => lg.raw(&if out.exit_code == 0 {
                "[재시작 정책 부여: --restart unless-stopped]\n".to_string()
            } else {
                format!(
                    "[경고: 재시작 정책 부여 실패 (exit={}) — 데몬 재시작 시 자동 복구 안 됨]\n",
                    out.exit_code
                )
            }),
            Err(e) => log::warn(&format!(
                "docker update --restart 실패 (배포는 계속): {}",
                e.message()
            )),
        }

        // the app's startup log, once
        let startup = self.logs_tail(&spec.container, CONTAINER_LOG_UNITS, masker);
        lg.sink_only(&format!("--- container logs ---\n{startup}"));

        let url = match &self.public {
            Some(p) => route::url(spec.task_id, &p.base_domain, &p.slug_suffix),
            None => format!("http://{}:{host_port}", self.public_host),
        };
        log::info(&format!(
            "배포 완료: container={} url={url}",
            spec.container
        ));
        Ok(Deployed {
            container_id: masker.apply(&container_id),
            host_port,
            url,
            log: lg.tail(),
        })
    }

    /// One start attempt on `port`: `run`, or `create` -> `cp` -> `start`. Returns the container id.
    fn launch(&self, spec: &DeploySpec, port: u16, lg: &mut Logger) -> Result<String, LaunchError> {
        let ctx = spec.context_dir.as_path();
        let public = self.public.as_ref();
        let with_override = spec.override_dir.is_some();
        let args = if with_override {
            create_args(spec, port, public)
        } else {
            run_args(spec, port, public)
        };
        // the echo never shows env values; the real command keeps them
        lg.emit(&format!(
            "\n$ {}",
            run_echo(spec, port, public, with_override)
        ));
        let out = self
            .exec(&args, Some(ctx), self.timeouts.run, None)
            .map_err(|e| LaunchError::Fatal(lg.process_failure(&e)))?;
        // a plain `run` can hit the taken port; `create` binds nothing yet (its `start` does)
        let output = Docker::require(&args, &out, lg, !with_override)?;
        lg.raw(&output);
        let container_id = java_trim(&output).to_string();

        if let Some(dir) = &spec.override_dir {
            let cp = copy_args_for(dir, &spec.container);
            lg.emit(&format!("$ {}", cp.join(" ")));
            let cp_failure = match self.exec(&cp, Some(ctx), self.timeouts.run, None) {
                Ok(o) if o.exit_code == 0 => None,
                Ok(o) => Some(o.output),
                Err(e) => Some(e.message().to_string()),
            };
            if let Some(text) = cp_failure {
                self.remove_container(&spec.container, Some(ctx));
                lg.emit(&text);
                return Err(LaunchError::Fatal(
                    lg.failure("설정 파일 사본을 컨테이너에 넣지 못했습니다", None),
                ));
            }
            let start = Docker::args(&["start", &spec.container]);
            lg.emit(&format!("$ {}", start.join(" ")));
            let out = self
                .exec(&start, Some(ctx), self.timeouts.run, None)
                .map_err(|e| LaunchError::Fatal(lg.process_failure(&e)))?;
            let output = Docker::require(&start, &out, lg, true)?;
            lg.raw(&output);
        }
        Ok(container_id)
    }

    /// Output of a finished call when it exited 0; otherwise the Java `ProcessException`, as a
    /// port conflict when `conflict_possible` and the output says so.
    fn require(
        args: &[String],
        out: &proc::StreamOutput,
        lg: &Logger,
        conflict_possible: bool,
    ) -> Result<String, LaunchError> {
        match proc::require_success_masked(args, out, &|t| lg.masker.apply(t)) {
            Ok(()) => Ok(out.output.clone()),
            Err(e) if conflict_possible && is_port_conflict(&out.output) => {
                Err(LaunchError::Conflict(e))
            }
            Err(e) => Err(LaunchError::Fatal(lg.process_failure(&e))),
        }
    }

    /// Liveness every round plus an HTTP readiness probe, up to the larger of the two limits.
    /// A container that exits, or a servlet container answering 404 with a startup failure in its
    /// log, fails the deploy. No HTTP answer at all but still alive counts as deployed (non-HTTP
    /// apps), unless the log shows a startup failure.
    fn health_check(
        &self,
        spec: &DeploySpec,
        host_port: u16,
        lg: &mut Logger,
    ) -> Result<(), DeployFailed> {
        let limit = self.healthcheck_seconds.max(self.readiness_seconds);
        if limit == 0 {
            return Ok(());
        }
        let path = &self.readiness_path;
        lg.raw(&format!(
            "\n[헬스체크: 최대 {limit}초 — 생존 확인 + HTTP readiness({path})]\n"
        ));
        let url = self.readiness_url(host_port);
        let name = spec.container.as_str();
        for round in 1..=limit {
            std::thread::sleep(self.poll_interval);
            let state = self.inspect_state(name);
            if !state.running {
                let logs = self.logs_tail(name, CONTAINER_LOG_UNITS, lg.masker);
                lg.raw(&format!(
                    "[헬스체크 실패: 컨테이너가 기동 직후 종료 (exit={}, {round}초)]\n--- container logs ---\n{logs}\n",
                    state.exit_code
                ));
                return Err(lg.failure(
                    &format!(
                        "컨테이너가 기동 직후 종료됨 (exit={}). 앱 부팅 실패 가능 — 컨테이너 로그 확인.",
                        state.exit_code
                    ),
                    None,
                ));
            }
            let code = (self.probe)(&url);
            match judge_readiness(code, || Some(self.logs_for_scan(name))) {
                Readiness::AppFailed => {
                    return Err(self.fail_app_startup(
                        name,
                        &format!("HTTP {code}, {round}초"),
                        lg,
                    ));
                }
                Readiness::Ready => {
                    lg.raw(&format!(
                        "[헬스체크 통과: {round}초 — HTTP readiness 확인({path} → {code})]\n"
                    ));
                    return Ok(());
                }
                Readiness::NotYet => {}
            }
        }
        if startup_failure_marker(Some(&self.logs_for_scan(name))).is_some() {
            return Err(self.fail_app_startup(name, &format!("HTTP 응답 없음, {limit}초"), lg));
        }
        lg.raw(&format!(
            "[헬스체크: {limit}초간 생존했으나 HTTP 응답 미확인 — liveness 기준으로 배포완료 처리(비-HTTP 앱 가능)]\n"
        ));
        Ok(())
    }

    /// App startup failure: stop the container (a running one would never be collected), attach
    /// the log, fail the deploy.
    fn fail_app_startup(&self, container: &str, when: &str, lg: &mut Logger) -> DeployFailed {
        let logs = self.logs_for_scan(container);
        let marker = startup_failure_marker(Some(&logs));
        lg.raw(&format!(
            "[헬스체크 실패: 앱 기동 실패 ({when}, 로그: \"{}\")]\n--- container logs ---\n{}\n",
            marker.unwrap_or("null"),
            tail_java(&lg.masker.apply(&logs), CONTAINER_LOG_UNITS)
        ));
        let stop = Docker::args(&["stop", "-t", "10", container]);
        if let Err(e) = self.exec(&stop, None, self.timeouts.stop, None) {
            log::warn(&format!(
                "앱 기동 실패 컨테이너 중지 실패 {container}: {}",
                e.message()
            ));
        }
        lg.failure(
            &format!(
                "앱 기동 실패 — 컨테이너는 떴지만 앱이 올라오지 않음(\"{}\"). 컨테이너 로그 확인.",
                marker.unwrap_or("null")
            ),
            None,
        )
    }

    /// `docker rm -f`: a missing container is fine; only a timeout or a spawn failure is an error.
    pub fn stop(&self, container: &str) -> Result<(), String> {
        let args = Docker::args(&["rm", "-f", container]);
        self.exec(&args, None, self.timeouts.rm, None)
            .map_err(|e| e.message().to_string())?;
        log::info(&format!("컨테이너 중지/제거: {container}"));
        Ok(())
    }

    pub fn status(&self, container: &str) -> ContainerStatus {
        let args = Docker::args(&[
            "inspect",
            "-f",
            "{{.State.Running}}|{{.State.Restarting}}",
            container,
        ]);
        match self.exec(&args, None, self.timeouts.inspect, None) {
            Ok(out) => classify_status(out.exit_code, Some(&out.output)),
            Err(_) => ContainerStatus::Unknown,
        }
    }

    /// The daemon first (build cache, local-only images), then `docker manifest inspect` asks the
    /// registry without pulling.
    pub fn check_image(&self, image: &str) -> ImageAvailability {
        let local = Docker::args(&["image", "inspect", "--format", "{{.Id}}", image]);
        let remote = Docker::args(&["manifest", "inspect", image]);
        let result = (|| {
            let out = self.exec(&local, None, self.timeouts.image, None)?;
            if out.exit_code == 0 {
                return Ok(ImageAvailability::Present);
            }
            let out = self.exec(&remote, None, self.timeouts.image, None)?;
            Ok(classify_manifest_inspect(out.exit_code, Some(&out.output)))
        })();
        result.unwrap_or_else(|e: proc::ProcError| {
            log::warn(&format!(
                "베이스 이미지 확인 실패 (빌드에 맡김): {image} — {}",
                e.message()
            ));
            ImageAvailability::Unknown
        })
    }
}

/// The `tailChars` goldens (Java `DeployService.tail`) against docker.rs `tail_java`.
#[cfg(test)]
mod tail_golden {
    #[test]
    fn tail_chars_cases_from_contract() {
        let raw = include_str!("../contract/cases/prebuild.json");
        let cases: Vec<serde_json::Value> = serde_json::from_str(raw).unwrap();
        let mut n = 0;
        for case in cases.iter().filter(|c| c["input"]["fn"] == "tailChars") {
            let input = &case["input"];
            // a null text is "" in Rust
            let text = input["text"].as_str().unwrap_or("");
            let max = usize::try_from(input["max"].as_i64().unwrap()).unwrap();
            let got = super::tail_java(text, max);
            assert_eq!(got, case["expected"].as_str().unwrap(), "{}", case["name"]);
            n += 1;
        }
        assert_eq!(n, 9, "tailChars case count");
    }
}
