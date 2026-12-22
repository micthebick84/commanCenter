//! Worker settings from the environment. `Config::from_env` takes the environment and the
//! home directory as arguments so tests never touch the real ones.

use crate::contract::{self, IMPLEMENTED_KINDS, known_kinds};
use crate::jobs::config::JobsConfig;
use std::collections::{BTreeMap, HashMap};
use std::path::{Path, PathBuf};
use std::time::Duration;

const MAX_ID_LEN: usize = 50;
const DEFAULT_VERSION: &str = "0.1.0";
/// Kinds taken when `WORKER_KINDS` names none: deploying has to be configured explicitly.
const DEFAULT_KINDS: &[&str] = &["ANALYSIS"];

#[derive(Clone, PartialEq)]
pub struct Config {
    pub worker_id: String,
    pub api_base_url: String,
    pub api_key: String,
    pub kinds: Vec<String>,
    pub version: String,
    pub repos_dir: PathBuf,
    pub dead_letter_dir: PathBuf,
    pub claude_cli: PathBuf,
    pub github_pat: Option<String>,
    pub gitlab_token: Option<String>,
    pub auth_check_interval: Duration,
    pub home: PathBuf,
    /// `Some` when the configured kinds contain `DEPLOY`, `UNDEPLOY` or `CLOSE` (closing needs
    /// docker to stop the deployment and to read the artifact), or an owned job needs docker.
    pub deploy: Option<DeployConfig>,
    /// `Some` only when the configured kinds contain `CLOSE`.
    pub close: Option<CloseConfig>,
    /// The periodic jobs named by `WORKER_JOBS`; empty when none is named.
    pub jobs: JobsConfig,
}

/// Hand-written so the API key and repo tokens are never printed (`***` when set).
impl std::fmt::Debug for Config {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let hidden = |v: &Option<String>| v.as_ref().map(|_| "***");
        f.debug_struct("Config")
            .field("worker_id", &self.worker_id)
            .field("api_base_url", &crate::mask::mask(&self.api_base_url))
            .field("api_key", &"***")
            .field("kinds", &self.kinds)
            .field("version", &self.version)
            .field("repos_dir", &self.repos_dir)
            .field("dead_letter_dir", &self.dead_letter_dir)
            .field("claude_cli", &self.claude_cli)
            .field("github_pat", &hidden(&self.github_pat))
            .field("gitlab_token", &hidden(&self.gitlab_token))
            .field("auth_check_interval", &self.auth_check_interval)
            .field("home", &self.home)
            .field("deploy", &self.deploy)
            .field("close", &self.close)
            .field("jobs", &self.jobs)
            .finish()
    }
}

/// Value of `key`, trimmed; `None` when missing or blank.
pub(crate) fn get<'a>(env: &'a HashMap<String, String>, key: &str) -> Option<&'a str> {
    env.get(key).map(|v| v.trim()).filter(|v| !v.is_empty())
}

/// Length in UTF-16 code units (the unit the Java side counts in).
fn utf16_len(s: &str) -> usize {
    s.encode_utf16().count()
}

fn required<'a>(env: &'a HashMap<String, String>, key: &str) -> Result<&'a str, String> {
    get(env, key).ok_or_else(|| format!("{key} is required"))
}

fn parse_kinds(env: &HashMap<String, String>, implemented: &[&str]) -> Result<Vec<String>, String> {
    let mut kinds: Vec<String> = Vec::new();
    if let Some(raw) = get(env, "WORKER_KINDS") {
        for part in raw.split(',') {
            let kind = part.trim().to_uppercase();
            if kind.is_empty() {
                continue;
            }
            if !known_kinds().contains(&kind) {
                return Err(format!("WORKER_KINDS has an unknown kind: {kind}"));
            }
            if !implemented.contains(&kind.as_str()) {
                return Err(format!(
                    "WORKER_KINDS has a kind this worker does not implement: {kind}"
                ));
            }
            if !kinds.contains(&kind) {
                kinds.push(kind);
            }
        }
    }
    if kinds.is_empty() {
        kinds = DEFAULT_KINDS.iter().map(|k| k.to_string()).collect();
    }
    Ok(kinds)
}

/// `CLAUDE_CLI` if it is an existing file, else `claude(.exe)` on `PATH`, else `~/.local/bin`.
fn find_claude(env: &HashMap<String, String>, home: &Path) -> Result<PathBuf, String> {
    if let Some(explicit) = get(env, "CLAUDE_CLI") {
        let p = PathBuf::from(explicit);
        if p.is_file() {
            return Ok(p);
        }
    }
    let names = ["claude.exe", "claude"];
    if let Some(path) = env.get("PATH").or_else(|| env.get("Path")) {
        for dir in std::env::split_paths(path) {
            for name in names {
                let p = dir.join(name);
                if p.is_file() {
                    return Ok(p);
                }
            }
        }
    }
    for name in names {
        let p = home.join(".local").join("bin").join(name);
        if p.is_file() {
            return Ok(p);
        }
    }
    Err(
        "claude executable not found (set CLAUDE_CLI, or put claude on PATH or in ~/.local/bin)"
            .to_string(),
    )
}

/// Deploy settings (kinds DEPLOY / UNDEPLOY). Names and defaults follow `WorkerProperties.Deploy`,
/// `PrebuildProperties` and `application-worker.yml`; the defaults come from the contract file.
#[derive(Debug, Clone, PartialEq)]
pub struct DeployConfig {
    pub docker_bin: PathBuf,
    pub worktree_root: PathBuf,
    pub public_host: String,
    pub port_from: u16,
    pub port_to: u16,
    pub default_port: u16,
    pub build_timeout: Duration,
    pub dockerfile_timeout: Duration,
    pub prebuild_timeout: Duration,
    pub healthcheck_seconds: u64,
    pub readiness_seconds: u64,
    pub readiness_path: String,
    pub public_access: bool,
    pub base_domain: String,
    pub slug_suffix: String,
    pub network: String,
    /// `Some` only when `DEPLOY_PUBLIC_DNS_PROVIDER=cloudflare`.
    pub dns: Option<DnsConfig>,
    /// Pre-build toolchains by name; only entries with a non-blank `java_home` exist.
    pub toolchains: BTreeMap<String, Toolchain>,
    /// `DOCKER_HOST` points at a remote daemon (`ssh://`, `tcp://`, ...).
    pub remote_daemon: bool,
}

/// Close settings (kind CLOSE). Names and defaults follow `CloseProperties`,
/// `ArtifactProperties` and `application-worker.yml`.
#[derive(Clone, PartialEq)]
pub struct CloseConfig {
    /// `CLOSE_OBSIDIAN_VAULT_DIR`; unset = the note step fails before anything irreversible.
    pub vault_dir: Option<PathBuf>,
    pub note_folder: String,
    /// `merge`, `squash` or `rebase` (lower case).
    pub merge_method: String,
    pub note_model: String,
    pub note_timeout: Duration,
    pub artifact_search_dirs: Vec<String>,
    pub artifact_copy_timeout: Duration,
    pub artifact_upload_timeout: Duration,
    pub gitlab_token: Option<String>,
    pub github_pat: Option<String>,
    /// `CLOSE_TEST_ONLY_PROJECT`: isolated end-to-end runs only, empty in production. When set,
    /// a claim whose repo path differs from it is failed before anything is done.
    pub test_only_project: Option<String>,
    /// `BRANCH_PREFIX` (Java `WorkerProperties.branchPrefix`): unset or blank = `netismaker/`, a
    /// set value is used as it is (not trimmed). The prefix of the local task branches the close
    /// deletes together with the task worktrees.
    pub branch_prefix: String,
    /// Partial-patch settings (Java `ClosePatchWorkerProperties`).
    pub patch: ClosePatchConfig,
}

/// Partial-patch close settings; the defaults come from the shared contract constants.
#[derive(Debug, Clone, PartialEq)]
pub struct ClosePatchConfig {
    /// `CLOSE_PATCH_IGNORE`: entries left out of the before/after comparison (globs).
    pub ignore: Vec<String>,
    /// `CLOSE_PATCH_UPLOAD_TIMEOUT`: bound of the patch zip upload.
    pub upload_timeout: Duration,
    /// Hash lists kept per repository (no env in Java either).
    pub keep_manifests: usize,
}

impl Default for ClosePatchConfig {
    fn default() -> ClosePatchConfig {
        let k = contract::patch_constants();
        ClosePatchConfig {
            ignore: k.ignore_default.clone(),
            upload_timeout: Duration::from_secs(k.upload_timeout_seconds),
            keep_manifests: k.keep_manifests,
        }
    }
}

// Hand-written: the tokens are never printed.
impl std::fmt::Debug for CloseConfig {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let hidden = |v: &Option<String>| v.as_ref().map(|_| "***");
        f.debug_struct("CloseConfig")
            .field("vault_dir", &self.vault_dir)
            .field("note_folder", &self.note_folder)
            .field("merge_method", &self.merge_method)
            .field("note_model", &self.note_model)
            .field("note_timeout", &self.note_timeout)
            .field("artifact_search_dirs", &self.artifact_search_dirs)
            .field("artifact_copy_timeout", &self.artifact_copy_timeout)
            .field("artifact_upload_timeout", &self.artifact_upload_timeout)
            .field("gitlab_token", &hidden(&self.gitlab_token))
            .field("github_pat", &hidden(&self.github_pat))
            .field("test_only_project", &self.test_only_project)
            .field("branch_prefix", &self.branch_prefix)
            .field("patch_ignore", &self.patch.ignore)
            .field("patch_upload_timeout", &self.patch.upload_timeout)
            .field("patch_keep_manifests", &self.patch.keep_manifests)
            .finish()
    }
}

const DEFAULT_CLOSE_NOTE_FOLDER: &str = "HamonSoft/netisMaker";
const DEFAULT_ARTIFACT_SEARCH_DIRS: &[&str] = &["/usr/local/tomcat/webapps", "/app"];

fn close_from_env(env: &HashMap<String, String>) -> Result<CloseConfig, String> {
    let merge_method = get(env, "CLOSE_MERGE_METHOD")
        .unwrap_or("merge")
        .to_lowercase();
    if !matches!(merge_method.as_str(), "merge" | "squash" | "rebase") {
        return Err(format!(
            "CLOSE_MERGE_METHOD는 merge|squash|rebase 중 하나여야 한다: '{merge_method}'"
        ));
    }
    let ten_minutes = Duration::from_secs(600);
    let mut dirs: Vec<String> = get(env, "CLOSE_ARTIFACT_SEARCH_DIRS")
        .unwrap_or("")
        .split(',')
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
        .collect();
    if dirs.is_empty() {
        dirs = DEFAULT_ARTIFACT_SEARCH_DIRS
            .iter()
            .map(|d| d.to_string())
            .collect();
    }
    Ok(CloseConfig {
        vault_dir: get(env, "CLOSE_OBSIDIAN_VAULT_DIR").map(PathBuf::from),
        note_folder: get(env, "CLOSE_NOTE_FOLDER")
            .unwrap_or(DEFAULT_CLOSE_NOTE_FOLDER)
            .to_string(),
        merge_method,
        note_model: get(env, "CLOSE_NOTE_MODEL").unwrap_or("sonnet").to_string(),
        note_timeout: duration_or_default(env, "CLOSE_NOTE_TIMEOUT", ten_minutes)?,
        artifact_search_dirs: dirs,
        artifact_copy_timeout: duration_or_default(
            env,
            "CLOSE_ARTIFACT_COPY_TIMEOUT",
            ten_minutes,
        )?,
        artifact_upload_timeout: duration_or_default(
            env,
            "CLOSE_ARTIFACT_UPLOAD_TIMEOUT",
            ten_minutes,
        )?,
        gitlab_token: get(env, "GITLAB_TOKEN").map(str::to_string),
        github_pat: get(env, "GITHUB_PAT").map(str::to_string),
        test_only_project: get(env, "CLOSE_TEST_ONLY_PROJECT").map(str::to_string),
        branch_prefix: branch_prefix(env),
        patch: ClosePatchConfig {
            ignore: crate::patch::glob::parse_ignore_env(get(env, "CLOSE_PATCH_IGNORE")),
            upload_timeout: duration_or_default(
                env,
                "CLOSE_PATCH_UPLOAD_TIMEOUT",
                ClosePatchConfig::default().upload_timeout,
            )?,
            keep_manifests: ClosePatchConfig::default().keep_manifests,
        },
    })
}

/// Java `WorkerProperties`: a blank `BRANCH_PREFIX` falls back to `netismaker/`; otherwise the
/// raw value is kept (no trim).
pub const DEFAULT_BRANCH_PREFIX: &str = "netismaker/";

pub(crate) fn branch_prefix(env: &HashMap<String, String>) -> String {
    match env.get("BRANCH_PREFIX") {
        Some(p) if !p.trim().is_empty() => p.clone(),
        _ => DEFAULT_BRANCH_PREFIX.to_string(),
    }
}

/// Cloudflare DNS registration settings.
#[derive(Clone, PartialEq)]
pub struct DnsConfig {
    /// `https://api.cloudflare.com/client/v4` unless `CLOUDFLARE_API_BASE` is set (a test-only
    /// knob so tests can aim the registrar at an in-process server; production leaves it unset).
    pub api_base: String,
    pub token: String,
    pub zone_id: String,
    pub tunnel_id: String,
    /// Written into the `comment` of every record this worker creates: `DEPLOY_DNS_OWNER_ID`,
    /// else the worker id.
    pub owner_id: String,
}

// Hand-written: the token is never printed.
impl std::fmt::Debug for DnsConfig {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("DnsConfig")
            .field("api_base", &self.api_base)
            .field("token", &"***")
            .field("zone_id", &self.zone_id)
            .field("tunnel_id", &self.tunnel_id)
            .field("owner_id", &self.owner_id)
            .finish()
    }
}

/// A pre-build toolchain: `JAVA_HOME` plus folders put in front of `PATH`.
#[derive(Debug, Clone, PartialEq)]
pub struct Toolchain {
    pub java_home: String,
    pub path: Vec<String>,
}

const DEFAULT_CLOUDFLARE_API_BASE: &str = "https://api.cloudflare.com/client/v4";
const DEFAULT_BASE_DOMAIN: &str = "micthebick.dev";
const JDK8_MAVEN: &str = "jdk8-maven";

/// A non-positive or blank number falls back to the default like the Java record constructors;
/// text that is not a number is fatal (Spring refuses to bind it).
pub(crate) fn int_or_default(
    env: &HashMap<String, String>,
    key: &str,
    default: i64,
) -> Result<i64, String> {
    match get(env, key) {
        None => Ok(default),
        Some(raw) => {
            let n: i64 = raw
                .parse()
                .map_err(|_| format!("{key} must be a whole number"))?;
            Ok(if n <= 0 { default } else { n })
        }
    }
}

pub(crate) fn bool_or_default(
    env: &HashMap<String, String>,
    key: &str,
    default: bool,
) -> Result<bool, String> {
    match get(env, key).map(str::to_ascii_lowercase).as_deref() {
        None => Ok(default),
        Some("true" | "on" | "yes" | "1") => Ok(true),
        Some("false" | "off" | "no" | "0") => Ok(false),
        Some(_) => Err(format!("{key} must be true or false")),
    }
}

/// Spring duration text: `30m`, `45s`, `2h`, `1d`, `500ms`, a bare number (= ms) or the ISO form
/// `PT1H30M`. Zero is treated as unset (default).
fn duration_or_default(
    env: &HashMap<String, String>,
    key: &str,
    default: Duration,
) -> Result<Duration, String> {
    let Some(raw) = get(env, key) else {
        return Ok(default);
    };
    let bad = || format!("{key} is not a duration (use e.g. 30m, 45s, 2h)");
    let lower = raw.to_ascii_lowercase();
    let total = if let Some(rest) = lower.strip_prefix("pt") {
        let mut secs: u64 = 0;
        let mut digits = String::new();
        for c in rest.chars() {
            if c.is_ascii_digit() {
                digits.push(c);
                continue;
            }
            let n: u64 = digits.parse().map_err(|_| bad())?;
            digits.clear();
            let unit = match c {
                'h' => 3600,
                'm' => 60,
                's' => 1,
                _ => return Err(bad()),
            };
            secs = n
                .checked_mul(unit)
                .and_then(|v| secs.checked_add(v))
                .ok_or_else(bad)?;
        }
        if !digits.is_empty() || rest.is_empty() {
            return Err(bad());
        }
        Duration::from_secs(secs)
    } else {
        let split = lower
            .find(|c: char| !c.is_ascii_digit())
            .unwrap_or(lower.len());
        let (num, unit) = lower.split_at(split);
        let n: u64 = num.parse().map_err(|_| bad())?;
        let factor_ns: u128 = match unit {
            "ns" => 1,
            "us" => 1_000,
            "" | "ms" => 1_000_000,
            "s" => 1_000_000_000,
            "m" => 60 * 1_000_000_000,
            "h" => 3_600 * 1_000_000_000,
            "d" => 86_400 * 1_000_000_000,
            _ => return Err(bad()),
        };
        let nanos = u128::from(n) * factor_ns;
        Duration::new(
            u64::try_from(nanos / 1_000_000_000).map_err(|_| bad())?,
            (nanos % 1_000_000_000) as u32,
        )
    };
    Ok(if total.is_zero() { default } else { total })
}

/// `from-to`, both 1..=65535 and `from <= to`.
fn parse_port_range(raw: &str) -> Result<(u16, u16), String> {
    let bad = || "DEPLOY_PORT_RANGE must look like 19000-19099".to_string();
    let (a, b) = raw.split_once('-').ok_or_else(bad)?;
    let port = |s: &str| s.trim().parse::<u16>().ok().filter(|p| *p > 0);
    let (from, to) = (port(a).ok_or_else(bad)?, port(b).ok_or_else(bad)?);
    if from > to {
        return Err(bad());
    }
    Ok((from, to))
}

/// `(-[a-z0-9]+)*` (empty is fine): the suffix ends up in DNS labels.
fn valid_slug_suffix(s: &str) -> bool {
    s.split('-').enumerate().all(|(i, part)| {
        if i == 0 {
            part.is_empty()
        } else {
            !part.is_empty()
                && part
                    .bytes()
                    .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit())
        }
    })
}

/// Empty or a local transport (`npipe://`, `unix://`) is the local daemon; anything else
/// (`ssh://`, `tcp://`, ...) is remote.
pub fn is_remote_daemon(docker_host: &str) -> bool {
    let h = docker_host.trim().to_lowercase();
    if h.is_empty() {
        return false;
    }
    !(h.starts_with("npipe://") || h.starts_with("unix://"))
}

/// Warning text when the daemon is remote but the public host is loopback (readiness checks and
/// `deploy_url` would then point at the worker PC); `None` when all is well.
pub fn remote_config_warning(remote_daemon: bool, public_host: &str) -> Option<String> {
    if !remote_daemon {
        return None;
    }
    let h = public_host.trim().to_lowercase();
    if h.is_empty() || h == "localhost" || h.starts_with("127.") || h == "::1" {
        return Some(format!(
            "DOCKER_HOST가 원격인데 DEPLOY_PUBLIC_HOST={public_host} — readiness 확인과 deploy_url이 워커 PC를 가리켜 배포가 실패한다. 원격 PC 주소로 설정할 것"
        ));
    }
    None
}

/// `DOCKER_BIN` if it is an existing file, else `docker(.exe)` on `PATH` (the passed map's),
/// else `~/.local/bin/docker(.exe)` - the order the API's app-log uses (`APP_LOG_DOCKER_PATH`,
/// PATH, `~\.local\bin\docker.exe`).
fn find_docker(env: &HashMap<String, String>, home: &Path) -> Result<PathBuf, String> {
    if let Some(explicit) = get(env, "DOCKER_BIN") {
        let p = PathBuf::from(explicit);
        if p.is_file() {
            return Ok(p);
        }
    }
    let names = ["docker.exe", "docker"];
    if let Some(path) = env.get("PATH").or_else(|| env.get("Path")) {
        for dir in std::env::split_paths(path) {
            for name in names {
                let p = dir.join(name);
                if p.is_file() {
                    return Ok(p);
                }
            }
        }
    }
    for name in names {
        let p = home.join(".local").join("bin").join(name);
        if p.is_file() {
            return Ok(p);
        }
    }
    Err(
        "docker executable not found (set DOCKER_BIN, or put docker on PATH or in ~/.local/bin)"
            .to_string(),
    )
}

fn parse_toolchains(env: &HashMap<String, String>) -> BTreeMap<String, Toolchain> {
    let mut out = BTreeMap::new();
    if let Some(java_home) = get(env, "PREBUILD_JDK8_JAVA_HOME") {
        let sep = if cfg!(windows) { ';' } else { ':' };
        let path = get(env, "PREBUILD_JDK8_PATH")
            .map(|p| {
                p.split(sep)
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(str::to_string)
                    .collect()
            })
            .unwrap_or_default();
        out.insert(
            JDK8_MAVEN.to_string(),
            Toolchain {
                java_home: java_home.to_string(),
                path,
            },
        );
    }
    out
}

fn parse_dns(
    env: &HashMap<String, String>,
    worker_id: &str,
    public_access: bool,
    slug_suffix: &str,
) -> Result<Option<DnsConfig>, String> {
    let provider = get(env, "DEPLOY_PUBLIC_DNS_PROVIDER")
        .map(str::to_lowercase)
        .unwrap_or_else(|| "none".to_string());
    match provider.as_str() {
        "none" => return Ok(None),
        "cloudflare" => {}
        other => {
            return Err(format!(
                "DEPLOY_PUBLIC_DNS_PROVIDER는 none|cloudflare만 허용한다: '{other}'"
            ));
        }
    }
    if !public_access {
        return Err(
            "DEPLOY_PUBLIC_DNS_PROVIDER=cloudflare는 DEPLOY_PUBLIC_ACCESS_ENABLED=true일 때만 쓸 수 있다"
                .to_string(),
        );
    }
    if slug_suffix.is_empty() {
        return Err(
            "provider=cloudflare에는 DEPLOY_PUBLIC_SLUG_SUFFIX가 필요하다 — 같은 zone의 다른 스택(와일드카드)과 이름이 겹친다"
                .to_string(),
        );
    }
    let token = get(env, "CLOUDFLARE_API_TOKEN");
    let zone_id = get(env, "CLOUDFLARE_ZONE_ID");
    let tunnel_id = get(env, "CLOUDFLARE_TUNNEL_ID");
    let missing: Vec<&str> = [
        ("CLOUDFLARE_API_TOKEN", token),
        ("CLOUDFLARE_ZONE_ID", zone_id),
        ("CLOUDFLARE_TUNNEL_ID", tunnel_id),
    ]
    .iter()
    .filter(|(_, v)| v.is_none())
    .map(|(k, _)| *k)
    .collect();
    if !missing.is_empty() {
        return Err(format!("Cloudflare DNS 설정 누락: {}", missing.join(", ")));
    }
    let api_base = get(env, "CLOUDFLARE_API_BASE")
        .unwrap_or(DEFAULT_CLOUDFLARE_API_BASE)
        .trim_end_matches('/')
        .to_string();
    check_cloudflare_api_base(&api_base)?;
    Ok(Some(DnsConfig {
        api_base,
        token: token.unwrap_or_default().to_string(),
        zone_id: zone_id.unwrap_or_default().to_string(),
        tunnel_id: tunnel_id.unwrap_or_default().to_string(),
        owner_id: get(env, "DEPLOY_DNS_OWNER_ID")
            .unwrap_or(worker_id)
            .to_string(),
    }))
}

/// `CLOUDFLARE_API_BASE` is a test knob and the bearer token goes to whatever it names, so only
/// `https://` is accepted, plus plain `http://` to a loopback host (the in-process fake).
fn check_cloudflare_api_base(base: &str) -> Result<(), String> {
    if base.starts_with("https://") {
        return Ok(());
    }
    let Some(rest) = base.strip_prefix("http://") else {
        return Err(format!(
            "CLOUDFLARE_API_BASE는 https:// 로 시작해야 한다: '{base}'"
        ));
    };
    let authority = rest.split(['/', '?', '#']).next().unwrap_or("");
    let host = match authority.strip_prefix('[') {
        Some(v6) => v6.split_once(']').map(|(h, _)| format!("[{h}]")),
        None => Some(authority.split(':').next().unwrap_or("").to_string()),
    };
    let loopback = !authority.contains('@')
        && host.is_some_and(|h| {
            matches!(
                h.to_ascii_lowercase().as_str(),
                "127.0.0.1" | "localhost" | "[::1]"
            )
        });
    if loopback {
        Ok(())
    } else {
        Err(format!(
            "CLOUDFLARE_API_BASE는 https:// 이거나 loopback(127.0.0.1, localhost, [::1])의 http:// 여야 한다 — 토큰이 평문으로 나간다: '{base}'"
        ))
    }
}

/// `WORKTREE_ROOT`, else `~/netis-maker/worktrees`.
pub(crate) fn worktree_root(env: &HashMap<String, String>, home: &Path) -> PathBuf {
    get(env, "WORKTREE_ROOT")
        .map(PathBuf::from)
        .unwrap_or_else(|| home.join("netis-maker").join("worktrees"))
}

fn deploy_from_env(
    env: &HashMap<String, String>,
    home: &Path,
    worker_id: &str,
) -> Result<DeployConfig, String> {
    let d = contract::deploy_defaults();
    let docker_bin = find_docker(env, home)?;
    let range = get(env, "DEPLOY_PORT_RANGE").unwrap_or(&d.port_range);
    let (port_from, port_to) = parse_port_range(range)?;
    let default_port = u16::try_from(int_or_default(
        env,
        "DEPLOY_DEFAULT_PORT",
        i64::from(d.default_port),
    )?)
    .map_err(|_| "DEPLOY_DEFAULT_PORT must be at most 65535".to_string())?;
    let minutes = |m: u64| Duration::from_secs(m * 60);
    let slug_suffix = get(env, "DEPLOY_PUBLIC_SLUG_SUFFIX")
        .unwrap_or("")
        .to_string();
    if !valid_slug_suffix(&slug_suffix) {
        return Err(format!(
            "DEPLOY_PUBLIC_SLUG_SUFFIX는 '-소문자영숫자' 형식이어야 한다: '{slug_suffix}'"
        ));
    }
    let public_access = bool_or_default(env, "DEPLOY_PUBLIC_ACCESS_ENABLED", false)?;
    let dns = parse_dns(env, worker_id, public_access, &slug_suffix)?;
    let remote_daemon = get(env, "DOCKER_HOST").is_some_and(is_remote_daemon);
    let positive = |key: &str, default: u64| -> Result<u64, String> {
        Ok(int_or_default(env, key, i64::try_from(default).unwrap_or(i64::MAX))? as u64)
    };
    Ok(DeployConfig {
        docker_bin,
        worktree_root: worktree_root(env, home),
        public_host: get(env, "DEPLOY_PUBLIC_HOST")
            .unwrap_or("localhost")
            .to_string(),
        port_from,
        port_to,
        default_port,
        build_timeout: duration_or_default(
            env,
            "DEPLOY_BUILD_TIMEOUT",
            minutes(d.build_timeout_minutes),
        )?,
        dockerfile_timeout: duration_or_default(
            env,
            "DEPLOY_DOCKERFILE_TIMEOUT",
            minutes(d.dockerfile_timeout_minutes),
        )?,
        prebuild_timeout: duration_or_default(
            env,
            "DEPLOY_PREBUILD_TIMEOUT",
            minutes(d.prebuild_timeout_minutes),
        )?,
        healthcheck_seconds: positive("DEPLOY_HEALTHCHECK_SECONDS", d.healthcheck_seconds)?,
        readiness_seconds: positive("DEPLOY_READINESS_SECONDS", d.readiness_seconds)?,
        readiness_path: get(env, "DEPLOY_READINESS_PATH")
            .unwrap_or(&d.readiness_path)
            .to_string(),
        public_access,
        base_domain: get(env, "DEPLOY_PUBLIC_BASE_DOMAIN")
            .unwrap_or(DEFAULT_BASE_DOMAIN)
            .to_lowercase(),
        slug_suffix,
        network: d.public_network.clone(),
        dns,
        toolchains: parse_toolchains(env),
        remote_daemon,
    })
}

/// The deploy settings on their own, whatever `WORKER_KINDS` says (the jobs check tool).
pub fn deploy_config_from_env(
    env: &HashMap<String, String>,
    home: &Path,
    worker_id: &str,
) -> Result<DeployConfig, String> {
    deploy_from_env(env, home, worker_id)
}

impl Config {
    /// Settings for the kinds this program implements (`contract::IMPLEMENTED_KINDS`). No
    /// `WORKER_KINDS` means `ANALYSIS` only.
    pub fn from_env(env: &HashMap<String, String>, home: &Path) -> Result<Config, String> {
        Config::from_env_with(env, home, IMPLEMENTED_KINDS)
    }

    /// Like `from_env`, with the set of implemented kinds passed in (tests).
    pub fn from_env_with(
        env: &HashMap<String, String>,
        home: &Path,
        implemented: &[&str],
    ) -> Result<Config, String> {
        let worker_id = required(env, "WORKER_ID")?.to_string();
        let api_base_url = required(env, "API_BASE_URL")?.to_string();
        let api_key = required(env, "WORKER_API_KEY")?.to_string();
        if utf16_len(&worker_id) > MAX_ID_LEN {
            return Err(format!("WORKER_ID is longer than {MAX_ID_LEN} characters"));
        }
        let version = get(env, "WORKER_VERSION")
            .unwrap_or(DEFAULT_VERSION)
            .to_string();
        if utf16_len(&version) > MAX_ID_LEN {
            return Err(format!(
                "WORKER_VERSION is longer than {MAX_ID_LEN} characters"
            ));
        }
        if !api_base_url.starts_with("http://") {
            return Err("API_BASE_URL must start with http://".to_string());
        }
        let kinds = parse_kinds(env, implemented)?;
        let claude_cli = find_claude(env, home)?;
        let jobs = JobsConfig::from_env(env, home, &api_base_url)?;
        let deploy = if kinds
            .iter()
            .any(|k| k == "DEPLOY" || k == "UNDEPLOY" || k == "CLOSE")
            || jobs.needs_docker()
        {
            Some(deploy_from_env(env, home, &worker_id)?)
        } else {
            None
        };
        let close = if kinds.iter().any(|k| k == "CLOSE") {
            Some(close_from_env(env)?)
        } else {
            None
        };
        let base = home.join("netis-maker");
        let dir = |key: &str, default: &str| {
            get(env, key)
                .map(PathBuf::from)
                .unwrap_or_else(|| base.join(default))
        };
        Ok(Config {
            worker_id,
            api_base_url,
            api_key,
            kinds,
            version,
            repos_dir: dir("REPOS_DIR", "repos"),
            dead_letter_dir: dir("DEAD_LETTER_DIR", "dead-letter"),
            claude_cli,
            github_pat: get(env, "GITHUB_PAT").map(str::to_string),
            gitlab_token: get(env, "GITLAB_TOKEN").map(str::to_string),
            auth_check_interval: Duration::from_secs(300),
            home: home.to_path_buf(),
            deploy,
            close,
            jobs,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    struct Fixture {
        home: PathBuf,
        claude: PathBuf,
    }

    impl Fixture {
        fn new(tag: &str) -> Fixture {
            let home = std::env::temp_dir().join(format!(
                "netis-worker-rs-config-{}-{tag}",
                std::process::id()
            ));
            let _ = fs::remove_dir_all(&home);
            fs::create_dir_all(&home).unwrap();
            let claude = home.join("fake-claude");
            fs::write(&claude, "").unwrap();
            Fixture { home, claude }
        }

        fn env(&self) -> HashMap<String, String> {
            let mut m = HashMap::new();
            m.insert("WORKER_ID".into(), "w-1".into());
            m.insert("API_BASE_URL".into(), "http://localhost:8090".into());
            m.insert("WORKER_API_KEY".into(), "k".into());
            m.insert("CLAUDE_CLI".into(), self.claude.to_string_lossy().into());
            m
        }

        fn load(&self, env: &HashMap<String, String>) -> Result<Config, String> {
            Config::from_env(env, &self.home)
        }
    }

    impl Drop for Fixture {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.home);
        }
    }

    #[test]
    fn debug_never_prints_secrets() {
        let f = Fixture::new("debug-redacted");
        let mut env = f.env();
        env.insert("WORKER_API_KEY".into(), "api-key-secret-1".into());
        env.insert("GITHUB_PAT".into(), "github-pat-secret-2".into());
        env.insert("GITLAB_TOKEN".into(), "gitlab-token-secret-3".into());
        let cfg = f.load(&env).unwrap();
        for text in [format!("{cfg:?}"), format!("{cfg:#?}")] {
            for secret in [
                "api-key-secret-1",
                "github-pat-secret-2",
                "gitlab-token-secret-3",
            ] {
                assert!(!text.contains(secret), "{secret} leaked: {text}");
            }
            assert!(text.contains("w-1"), "{text}");
        }
    }

    #[test]
    fn empty_kinds_default_to_analysis_only() {
        // deploying must be configured explicitly, so no kind list means analysis only
        let f = Fixture::new("kinds-default");
        let mut env = f.env();
        let cfg = f.load(&env).unwrap();
        assert_eq!(cfg.kinds, ["ANALYSIS"]);
        assert_eq!(cfg.deploy, None);
        env.insert("WORKER_KINDS".into(), " , ".into());
        assert_eq!(f.load(&env).unwrap().kinds, ["ANALYSIS"]);
        env.insert("WORKER_KINDS".into(), "".into());
        assert_eq!(f.load(&env).unwrap().kinds, ["ANALYSIS"]);
    }

    #[test]
    fn unknown_kind_is_fatal() {
        let f = Fixture::new("kinds-unknown");
        let mut env = f.env();
        env.insert("WORKER_KINDS".into(), "ANALYSIS,BOGUS".into());
        assert!(f.load(&env).unwrap_err().contains("BOGUS"));
    }

    #[test]
    fn unimplemented_kind_is_fatal() {
        let f = Fixture::new("kinds-unimpl");
        let mut env = f.env();
        env.insert("WORKER_KINDS".into(), "ANALYSIS,DESIGN".into());
        assert_eq!(
            f.load(&env).unwrap_err(),
            "WORKER_KINDS has a kind this worker does not implement: DESIGN"
        );
    }

    #[test]
    fn kinds_are_trimmed_and_uppercased() {
        let f = Fixture::new("kinds-trim");
        let mut env = f.env();
        env.insert("WORKER_KINDS".into(), " analysis ".into());
        assert_eq!(f.load(&env).unwrap().kinds, ["ANALYSIS"]);
    }

    #[test]
    fn https_base_url_is_fatal() {
        let f = Fixture::new("https");
        let mut env = f.env();
        env.insert("API_BASE_URL".into(), "https://example.com".into());
        assert!(f.load(&env).unwrap_err().contains("http://"));
    }

    #[test]
    fn missing_required_is_fatal() {
        let f = Fixture::new("missing");
        for key in ["WORKER_ID", "API_BASE_URL", "WORKER_API_KEY"] {
            let mut env = f.env();
            env.remove(key);
            assert!(f.load(&env).unwrap_err().contains(key), "{key}");
            env.insert(key.into(), "  ".into());
            assert!(f.load(&env).unwrap_err().contains(key), "blank {key}");
        }
    }

    #[test]
    fn worker_id_over_50_is_fatal() {
        let f = Fixture::new("id-len");
        let mut env = f.env();
        env.insert("WORKER_ID".into(), "a".repeat(51));
        assert!(f.load(&env).unwrap_err().contains("WORKER_ID"));
        env.insert("WORKER_ID".into(), "a".repeat(50));
        assert!(f.load(&env).is_ok());
        // 25 emoji are 50 UTF-16 units; 26 are 52.
        env.insert("WORKER_ID".into(), "😀".repeat(25));
        assert!(f.load(&env).is_ok());
        env.insert("WORKER_ID".into(), "😀".repeat(26));
        assert!(f.load(&env).is_err());
    }

    #[test]
    fn version_over_50_is_fatal() {
        let f = Fixture::new("ver-len");
        let mut env = f.env();
        env.insert("WORKER_VERSION".into(), "v".repeat(51));
        assert!(f.load(&env).unwrap_err().contains("WORKER_VERSION"));
    }

    #[test]
    fn claude_cli_missing_is_fatal() {
        let f = Fixture::new("claude-missing");
        let mut env = f.env();
        env.insert(
            "CLAUDE_CLI".into(),
            f.home.join("nope").to_string_lossy().into(),
        );
        assert!(f.load(&env).unwrap_err().contains("claude"));
    }

    #[test]
    fn claude_cli_resolution() {
        let f = Fixture::new("claude-resolve");
        let mut env = f.env();
        assert_eq!(f.load(&env).unwrap().claude_cli, f.claude);

        env.remove("CLAUDE_CLI");
        let bin = f.home.join(".local").join("bin");
        fs::create_dir_all(&bin).unwrap();
        fs::write(bin.join("claude"), "").unwrap();
        assert_eq!(f.load(&env).unwrap().claude_cli, bin.join("claude"));

        fs::write(bin.join("claude.exe"), "").unwrap();
        assert_eq!(f.load(&env).unwrap().claude_cli, bin.join("claude.exe"));

        // a CLAUDE_CLI that does not exist falls through to the search
        env.insert(
            "CLAUDE_CLI".into(),
            f.home.join("nope").to_string_lossy().into(),
        );
        assert_eq!(f.load(&env).unwrap().claude_cli, bin.join("claude.exe"));
    }

    #[test]
    fn defaults() {
        let f = Fixture::new("defaults");
        let cfg = f.load(&f.env()).unwrap();
        assert_eq!(cfg.repos_dir, f.home.join("netis-maker").join("repos"));
        assert_eq!(
            cfg.dead_letter_dir,
            f.home.join("netis-maker").join("dead-letter")
        );
        assert_eq!(cfg.version, "0.1.0");
        assert_eq!(cfg.auth_check_interval, Duration::from_secs(300));
        assert_eq!(cfg.home, f.home);
        assert_eq!(cfg.github_pat, None);
        assert_eq!(cfg.gitlab_token, None);
    }

    #[test]
    fn overrides_and_tokens() {
        let f = Fixture::new("overrides");
        let mut env = f.env();
        env.insert("REPOS_DIR".into(), "/x/repos".into());
        env.insert("DEAD_LETTER_DIR".into(), "/x/dead".into());
        env.insert("GITHUB_PAT".into(), "p".into());
        env.insert("GITLAB_TOKEN".into(), "g".into());
        env.insert("WORKER_VERSION".into(), "rs-abc1234".into());
        let cfg = f.load(&env).unwrap();
        assert_eq!(cfg.repos_dir, PathBuf::from("/x/repos"));
        assert_eq!(cfg.dead_letter_dir, PathBuf::from("/x/dead"));
        assert_eq!(cfg.github_pat.as_deref(), Some("p"));
        assert_eq!(cfg.gitlab_token.as_deref(), Some("g"));
        assert_eq!(cfg.version, "rs-abc1234");
    }

    // ---- deploy settings ----

    const ALL_KINDS: &[&str] = &["ANALYSIS", "DEPLOY", "UNDEPLOY"];

    impl Fixture {
        /// An environment that configures the deploy kinds with a fake docker file.
        fn deploy_env(&self) -> HashMap<String, String> {
            let docker = self.home.join("fake-docker");
            fs::write(&docker, "").unwrap();
            let mut env = self.env();
            env.insert("WORKER_KINDS".into(), "ANALYSIS,DEPLOY,UNDEPLOY".into());
            env.insert("DOCKER_BIN".into(), docker.to_string_lossy().into());
            env
        }

        fn load_deploy(&self, env: &HashMap<String, String>) -> Result<DeployConfig, String> {
            Config::from_env_with(env, &self.home, ALL_KINDS)
                .map(|c| c.deploy.expect("deploy config present"))
        }
    }

    fn set(env: &mut HashMap<String, String>, pairs: &[(&str, &str)]) {
        for (k, v) in pairs {
            env.insert((*k).into(), (*v).into());
        }
    }

    #[test]
    fn default_set_takes_the_deploy_kinds() {
        let f = Fixture::new("deploy-kind-gate");
        let env = f.deploy_env();
        let cfg = f.load(&env).unwrap();
        assert_eq!(cfg.kinds, ALL_KINDS);
        assert!(cfg.deploy.is_some());
        // an injected narrower set still refuses them
        let err = Config::from_env_with(&env, &f.home, &["ANALYSIS"]).unwrap_err();
        assert!(err.contains("DEPLOY"), "{err}");
    }

    #[test]
    fn deploy_config_absent_when_kinds_are_analysis_only() {
        let f = Fixture::new("deploy-absent");
        let mut env = f.env();
        env.insert("WORKER_KINDS".into(), "ANALYSIS".into());
        // garbage deploy settings and no docker anywhere must not stop an analysis worker
        set(
            &mut env,
            &[
                ("DEPLOY_PORT_RANGE", "nonsense"),
                ("DEPLOY_PUBLIC_DNS_PROVIDER", "cloudfalre"),
                ("DEPLOY_BUILD_TIMEOUT", "soon"),
            ],
        );
        let cfg = Config::from_env_with(&env, &f.home, ALL_KINDS).unwrap();
        assert_eq!(cfg.deploy, None);
        assert_eq!(f.load(&env).unwrap().deploy, None);
        // only UNDEPLOY configured: deploy settings are read (and checked)
        env.insert("WORKER_KINDS".into(), "UNDEPLOY".into());
        assert!(Config::from_env_with(&env, &f.home, ALL_KINDS).is_err());
    }

    #[test]
    fn deploy_defaults_match_contract() {
        let f = Fixture::new("deploy-defaults");
        let d = f.load_deploy(&f.deploy_env()).unwrap();
        let c = crate::contract::deploy_defaults();
        assert_eq!((d.port_from, d.port_to), (19000, 19099));
        assert_eq!(c.port_range, "19000-19099");
        assert_eq!(u64::from(d.default_port), u64::from(c.default_port));
        assert_eq!(
            d.build_timeout,
            Duration::from_secs(c.build_timeout_minutes * 60)
        );
        assert_eq!(
            d.dockerfile_timeout,
            Duration::from_secs(c.dockerfile_timeout_minutes * 60)
        );
        assert_eq!(
            d.prebuild_timeout,
            Duration::from_secs(c.prebuild_timeout_minutes * 60)
        );
        assert_eq!(d.healthcheck_seconds, c.healthcheck_seconds);
        assert_eq!(d.readiness_seconds, c.readiness_seconds);
        assert_eq!(d.readiness_path, c.readiness_path);
        assert_eq!(d.network, c.public_network);
        assert_eq!(d.public_host, "localhost");
        assert!(!d.public_access);
        assert_eq!(d.slug_suffix, "");
        assert_eq!(d.dns, None);
        assert!(d.toolchains.is_empty());
        assert!(!d.remote_daemon);
        assert_eq!(
            d.worktree_root,
            f.home.join("netis-maker").join("worktrees")
        );
        assert_eq!(d.docker_bin, f.home.join("fake-docker"));
    }

    #[test]
    fn deploy_overrides_and_duration_formats() {
        let f = Fixture::new("deploy-overrides");
        let mut env = f.deploy_env();
        set(
            &mut env,
            &[
                ("DEPLOY_PORT_RANGE", " 20000 - 20010 "),
                ("DEPLOY_DEFAULT_PORT", "9090"),
                ("DEPLOY_PUBLIC_HOST", "build.example.test"),
                ("DEPLOY_BUILD_TIMEOUT", "45s"),
                ("DEPLOY_DOCKERFILE_TIMEOUT", "PT2M"),
                ("DEPLOY_PREBUILD_TIMEOUT", "1h"),
                ("DEPLOY_HEALTHCHECK_SECONDS", "0"),
                ("DEPLOY_READINESS_SECONDS", "90"),
                ("DEPLOY_READINESS_PATH", "/health"),
                ("WORKTREE_ROOT", "/x/wt"),
                ("DEPLOY_PUBLIC_BASE_DOMAIN", "Apps.Example.Test"),
                ("DEPLOY_PUBLIC_ACCESS_ENABLED", "TRUE"),
                ("DEPLOY_PUBLIC_SLUG_SUFFIX", "-win"),
            ],
        );
        let d = f.load_deploy(&env).unwrap();
        assert_eq!((d.port_from, d.port_to), (20000, 20010));
        assert_eq!(d.default_port, 9090);
        assert_eq!(d.public_host, "build.example.test");
        assert_eq!(d.build_timeout, Duration::from_secs(45));
        assert_eq!(d.dockerfile_timeout, Duration::from_secs(120));
        assert_eq!(d.prebuild_timeout, Duration::from_secs(3600));
        assert_eq!(d.healthcheck_seconds, 15, "non-positive falls back");
        assert_eq!(d.readiness_seconds, 90);
        assert_eq!(d.readiness_path, "/health");
        assert_eq!(d.worktree_root, PathBuf::from("/x/wt"));
        assert_eq!(d.base_domain, "apps.example.test");
        assert!(d.public_access);
        assert_eq!(d.slug_suffix, "-win");
        env.insert("DEPLOY_BUILD_TIMEOUT".into(), "1500".into());
        assert_eq!(
            f.load_deploy(&env).unwrap().build_timeout,
            Duration::from_millis(1500)
        );
    }

    #[test]
    fn port_range_parse_errors_are_fatal() {
        let f = Fixture::new("deploy-ports");
        for bad in [
            "19000",
            "a-b",
            "19099-19000",
            "0-10",
            "1-70000",
            "1-2-3",
            "-",
        ] {
            let mut env = f.deploy_env();
            env.insert("DEPLOY_PORT_RANGE".into(), bad.into());
            let err = f.load_deploy(&env).unwrap_err();
            assert!(err.contains("DEPLOY_PORT_RANGE"), "{bad}: {err}");
        }
        for (key, bad) in [
            ("DEPLOY_DEFAULT_PORT", "http"),
            ("DEPLOY_DEFAULT_PORT", "70000"),
            ("DEPLOY_HEALTHCHECK_SECONDS", "x"),
            ("DEPLOY_BUILD_TIMEOUT", "soon"),
            ("DEPLOY_PREBUILD_TIMEOUT", "5 lightyears"),
            ("DEPLOY_PUBLIC_ACCESS_ENABLED", "maybe"),
            ("DEPLOY_PUBLIC_SLUG_SUFFIX", "win"),
            ("DEPLOY_PUBLIC_SLUG_SUFFIX", "-Win"),
            ("DEPLOY_PUBLIC_SLUG_SUFFIX", "-"),
        ] {
            let mut env = f.deploy_env();
            env.insert(key.into(), bad.into());
            let err = f.load_deploy(&env).unwrap_err();
            assert!(err.contains(key), "{key}={bad}: {err}");
        }
    }

    fn cloudflare_env(f: &Fixture) -> HashMap<String, String> {
        let mut env = f.deploy_env();
        set(
            &mut env,
            &[
                ("DEPLOY_PUBLIC_DNS_PROVIDER", "cloudflare"),
                ("DEPLOY_PUBLIC_ACCESS_ENABLED", "true"),
                ("DEPLOY_PUBLIC_SLUG_SUFFIX", "-win"),
                ("CLOUDFLARE_API_TOKEN", "cf-token-secret-9"),
                ("CLOUDFLARE_ZONE_ID", "zone-1"),
                ("CLOUDFLARE_TUNNEL_ID", "tunnel-1"),
            ],
        );
        env
    }

    #[test]
    fn cloudflare_requires_public_access_suffix_and_ids() {
        let f = Fixture::new("deploy-cf");
        let ok = f.load_deploy(&cloudflare_env(&f)).unwrap().dns.unwrap();
        assert_eq!(ok.api_base, "https://api.cloudflare.com/client/v4");
        assert_eq!(ok.token, "cf-token-secret-9");
        assert_eq!(ok.zone_id, "zone-1");
        assert_eq!(ok.tunnel_id, "tunnel-1");

        let mut env = cloudflare_env(&f);
        env.insert("DEPLOY_PUBLIC_ACCESS_ENABLED".into(), "false".into());
        assert!(
            f.load_deploy(&env)
                .unwrap_err()
                .contains("DEPLOY_PUBLIC_ACCESS_ENABLED=true")
        );

        let mut env = cloudflare_env(&f);
        env.remove("DEPLOY_PUBLIC_SLUG_SUFFIX");
        assert!(
            f.load_deploy(&env)
                .unwrap_err()
                .contains("DEPLOY_PUBLIC_SLUG_SUFFIX가 필요")
        );

        let mut env = cloudflare_env(&f);
        env.remove("CLOUDFLARE_ZONE_ID");
        env.insert("CLOUDFLARE_TUNNEL_ID".into(), "  ".into());
        let err = f.load_deploy(&env).unwrap_err();
        assert_eq!(
            err,
            "Cloudflare DNS 설정 누락: CLOUDFLARE_ZONE_ID, CLOUDFLARE_TUNNEL_ID"
        );
        assert!(!err.contains("cf-token-secret-9"));

        let mut env = cloudflare_env(&f);
        env.insert("DEPLOY_PUBLIC_DNS_PROVIDER".into(), "cloudfalre".into());
        assert!(f.load_deploy(&env).unwrap_err().contains("none|cloudflare"));
    }

    #[test]
    fn dns_owner_defaults_to_worker_id_and_env_overrides() {
        let f = Fixture::new("deploy-owner");
        let mut env = cloudflare_env(&f);
        assert_eq!(f.load_deploy(&env).unwrap().dns.unwrap().owner_id, "w-1");
        env.insert("DEPLOY_DNS_OWNER_ID".into(), "shared-owner".into());
        assert_eq!(
            f.load_deploy(&env).unwrap().dns.unwrap().owner_id,
            "shared-owner"
        );
        env.insert("DEPLOY_DNS_OWNER_ID".into(), "  ".into());
        assert_eq!(f.load_deploy(&env).unwrap().dns.unwrap().owner_id, "w-1");
        env.insert(
            "CLOUDFLARE_API_BASE".into(),
            "http://127.0.0.1:9/client/v4/".into(),
        );
        assert_eq!(
            f.load_deploy(&env).unwrap().dns.unwrap().api_base,
            "http://127.0.0.1:9/client/v4"
        );
    }

    #[test]
    fn cloudflare_api_base_allows_https_and_loopback_http_only() {
        let f = Fixture::new("deploy-cf-base");
        let mut env = cloudflare_env(&f);
        for ok in [
            "https://api.example.test/client/v4",
            "http://127.0.0.1:9/client/v4",
            "http://localhost:9",
            "http://LOCALHOST/x",
            "http://[::1]:9/client/v4",
        ] {
            env.insert("CLOUDFLARE_API_BASE".into(), ok.into());
            assert!(f.load_deploy(&env).is_ok(), "{ok}");
        }
        for bad in [
            "http://api.example.test/client/v4",
            "http://192.0.2.10:9",
            "http://127.0.0.1.example.test/x",
            "http://127.0.0.1@api.example.test/x",
            "http://localhost.example.test",
            "ftp://127.0.0.1",
            "api.example.test/client/v4",
        ] {
            env.insert("CLOUDFLARE_API_BASE".into(), bad.into());
            let err = f.load_deploy(&env).unwrap_err();
            assert!(err.contains("CLOUDFLARE_API_BASE"), "{bad}: {err}");
        }
    }

    #[test]
    fn toolchain_configured_only_with_java_home() {
        let f = Fixture::new("deploy-toolchain");
        let mut env = f.deploy_env();
        set(&mut env, &[("PREBUILD_JDK8_PATH", "/opt/maven/bin")]);
        assert!(f.load_deploy(&env).unwrap().toolchains.is_empty());
        env.insert("PREBUILD_JDK8_JAVA_HOME".into(), "  ".into());
        assert!(f.load_deploy(&env).unwrap().toolchains.is_empty());
        let sep = if cfg!(windows) { ";" } else { ":" };
        env.insert("PREBUILD_JDK8_JAVA_HOME".into(), "/opt/jdk8".into());
        env.insert(
            "PREBUILD_JDK8_PATH".into(),
            format!("/opt/maven/bin{sep} {sep}/opt/other/bin"),
        );
        let d = f.load_deploy(&env).unwrap();
        let tc = &d.toolchains["jdk8-maven"];
        assert_eq!(tc.java_home, "/opt/jdk8");
        assert_eq!(tc.path, ["/opt/maven/bin", "/opt/other/bin"]);
        env.remove("PREBUILD_JDK8_PATH");
        assert!(
            f.load_deploy(&env).unwrap().toolchains["jdk8-maven"]
                .path
                .is_empty()
        );
    }

    #[test]
    fn remote_daemon_detection() {
        for (host, remote) in [
            ("ssh://user@host.example.test", true),
            ("tcp://192.0.2.10:2375", true),
            ("TCP://host:2375", true),
            ("npipe:////./pipe/docker_engine", false),
            ("unix:///var/run/docker.sock", false),
            ("", false),
            ("  ", false),
        ] {
            assert_eq!(is_remote_daemon(host), remote, "{host:?}");
        }
        let f = Fixture::new("deploy-remote");
        let mut env = f.deploy_env();
        assert!(!f.load_deploy(&env).unwrap().remote_daemon);
        env.insert("DOCKER_HOST".into(), "ssh://u@h.example.test".into());
        assert!(f.load_deploy(&env).unwrap().remote_daemon);
        env.insert(
            "DOCKER_HOST".into(),
            "npipe:////./pipe/docker_engine".into(),
        );
        assert!(!f.load_deploy(&env).unwrap().remote_daemon);
    }

    #[test]
    fn remote_daemon_with_loopback_public_host_warns() {
        assert_eq!(remote_config_warning(false, "localhost"), None);
        assert_eq!(remote_config_warning(true, "build.example.test"), None);
        for host in ["localhost", "127.0.0.1", "::1", ""] {
            let w = remote_config_warning(true, host).expect(host);
            assert!(w.contains("DEPLOY_PUBLIC_HOST"), "{w}");
        }
    }

    #[test]
    fn docker_bin_missing_is_fatal() {
        let f = Fixture::new("deploy-docker");
        let mut env = f.deploy_env();
        env.remove("DOCKER_BIN");
        assert!(f.load_deploy(&env).unwrap_err().contains("docker"));
        // an explicit path that does not exist falls through to the search, then fails
        env.insert(
            "DOCKER_BIN".into(),
            f.home.join("nope").to_string_lossy().into(),
        );
        assert!(f.load_deploy(&env).unwrap_err().contains("docker"));
        // PATH of the passed map is searched
        let bin = f.home.join("pathbin");
        fs::create_dir_all(&bin).unwrap();
        fs::write(bin.join("docker"), "").unwrap();
        env.insert("PATH".into(), bin.to_string_lossy().into());
        assert_eq!(f.load_deploy(&env).unwrap().docker_bin, bin.join("docker"));
        // and ~/.local/bin as the last resort
        env.remove("PATH");
        let local = f.home.join(".local").join("bin");
        fs::create_dir_all(&local).unwrap();
        fs::write(local.join("docker.exe"), "").unwrap();
        assert_eq!(
            f.load_deploy(&env).unwrap().docker_bin,
            local.join("docker.exe")
        );
    }

    #[test]
    fn debug_hides_cloudflare_token() {
        let f = Fixture::new("deploy-debug");
        let cfg = Config::from_env_with(&cloudflare_env(&f), &f.home, ALL_KINDS).unwrap();
        for text in [format!("{cfg:?}"), format!("{cfg:#?}")] {
            assert!(!text.contains("cf-token-secret-9"), "{text}");
            assert!(text.contains("zone-1"), "{text}");
        }
    }
}
