//! `netis-jobs-check worktrees|repos|docker`: what one of the periodic cleanup jobs would delete
//! right now, for a person to read before the job is switched over (spec 2026-12-22 §7.2).
//!
//! It only reads: it never deletes, renames, creates or locks anything, sends nothing but GET
//! requests to the worker API and to Cloudflare, and runs only `ps`, `images` and `inspect` of
//! docker. It takes the environment of the worker and reads no file of settings and writes no log
//! file.
//!
//! Stdout: one `<VERDICT>  <path or name>` line per item and Java's summary line marked as a
//! check. Stderr: what could not be read. Exit code 0 when everything was read, 2 otherwise, so
//! that an empty list never passes for "nothing to delete".

use std::collections::{HashMap, HashSet};
use std::fs::Metadata;
use std::io::{self, Write};
use std::path::{Path, PathBuf};
use std::process::ExitCode;
use std::time::{Instant, SystemTime};

use netis_worker_rs::api::ApiClient;
use netis_worker_rs::config::deploy_config_from_env;
use netis_worker_rs::dns::Cloudflare;
use netis_worker_rs::docker::Docker;
use netis_worker_rs::jobs::config::{Job, JobsConfig};
use netis_worker_rs::jobs::docker_gc::{self, GcInputs};
use netis_worker_rs::jobs::fsview::plain_dirs;
use netis_worker_rs::jobs::{repo_cache, worktrees};
use netis_worker_rs::log;
use netis_worker_rs::mask::{hide_token_values, mask_note};
use time::OffsetDateTime;

const USAGE: &str = "usage: netis-jobs-check worktrees|repos|docker
주기 정리 작업이 지금 지울 것을 보여 준다. 읽기 전용: 지우거나 이름을 바꾸거나 만들거나 잠그지 않는다.
API와 Cloudflare에는 GET만, docker에는 ps·images·inspect만 보낸다.
환경 변수는 워커와 같다: API_BASE_URL, WORKER_API_KEY 필수, WORKER_ID(기본 jobs-check),
docker에서 DNS를 쓰면 DEPLOY_DNS_OWNER_ID 필수.
종료 코드: 0 모두 읽음, 2 읽지 못한 것이 있거나 오류";

/// The summary of a check, in front of Java's summary line.
const DRY: &str = "[점검 — 지우지 않음] ";

/// Everything printed goes through here: no token leaves, and a problem makes the exit code 2.
#[derive(Default)]
struct Out {
    secrets: Vec<String>,
    failed: bool,
}

impl Out {
    fn clean(&self, text: &str) -> String {
        let secrets: Vec<Option<&str>> = self.secrets.iter().map(|s| Some(s.as_str())).collect();
        mask_note(&hide_token_values(text, &secrets))
    }

    fn say(&mut self, text: &str) {
        let line = self.clean(text);
        // a closed stdout (`| head`) does not change the result
        if let Err(e) = writeln!(io::stdout().lock(), "{line}")
            && e.kind() != io::ErrorKind::BrokenPipe
        {
            self.problem(&format!("출력 실패: {e}"));
        }
    }

    fn problem(&mut self, text: &str) {
        self.failed = true;
        let line = self.clean(text);
        let _ = writeln!(io::stderr().lock(), "netis-jobs-check: {line}");
    }
}

/// The worker's settings as this process got them.
struct Settings {
    env: HashMap<String, String>,
    home: PathBuf,
    api_base_url: String,
    api_key: String,
    worker_id: String,
}

/// Value of `key`, trimmed; `None` when missing or blank (as the worker reads it).
fn get<'a>(env: &'a HashMap<String, String>, key: &str) -> Option<&'a str> {
    env.get(key).map(|v| v.trim()).filter(|v| !v.is_empty())
}

impl Settings {
    fn from_env(env: HashMap<String, String>) -> Result<Settings, String> {
        let required = |key: &str| {
            get(&env, key)
                .map(str::to_string)
                .ok_or_else(|| format!("{key} is required"))
        };
        let api_base_url = required("API_BASE_URL")?;
        let api_key = required("WORKER_API_KEY")?;
        if !api_base_url.starts_with("http://") {
            return Err("API_BASE_URL must start with http://".to_string());
        }
        let home = ["USERPROFILE", "HOME"]
            .iter()
            .find_map(|k| env.get(*k).filter(|v| !v.is_empty()))
            .map(PathBuf::from)
            .ok_or("home directory unknown (USERPROFILE/HOME not set)")?;
        let worker_id = get(&env, "WORKER_ID").unwrap_or("jobs-check").to_string();
        Ok(Settings {
            env,
            home,
            api_base_url,
            api_key,
            worker_id,
        })
    }

    /// The settings of one job; an error when it is switched off.
    fn job(&self, job: Job) -> Result<JobsConfig, String> {
        let cfg = JobsConfig::load(&self.env, &self.home, &self.api_base_url, &[job])?;
        match cfg.off.first() {
            Some((job, reason)) => Err(format!("{} 작업이 꺼져 있음: {reason}", job.name())),
            None => Ok(cfg),
        }
    }

    fn repos_dir(&self) -> PathBuf {
        get(&self.env, "REPOS_DIR")
            .map(PathBuf::from)
            .unwrap_or_else(|| self.home.join("netis-maker").join("repos"))
    }

    fn api(&self) -> ApiClient {
        ApiClient::new(&self.api_base_url, &self.api_key, &self.worker_id, &[])
    }
}

/// The folder as an absolute path, for showing.
fn shown(dir: &Path) -> String {
    std::path::absolute(dir)
        .unwrap_or_else(|_| dir.to_path_buf())
        .display()
        .to_string()
}

/// The job would do nothing here, so nothing was checked: a mistyped or missing setting must not
/// pass for "nothing to delete".
fn require_folder(dir: &Path, what: &str) -> Result<(), String> {
    let why = match std::fs::metadata(dir) {
        Ok(m) if m.is_dir() => return Ok(()),
        Ok(_) => format!("{what}: 폴더가 아님 — 검사한 것이 없음"),
        Err(e) if e.kind() == io::ErrorKind::NotFound => {
            format!("{what} 폴더가 없어 검사한 것이 없음")
        }
        Err(e) => format!("{what}: 상태를 읽지 못함 ({e})"),
    };
    Err(format!("{why} (경로 설정을 확인할 것): {}", shown(dir)))
}

/// The real folders in `dir`; one that cannot be listed is a problem, one that is gone is not.
fn listed(dir: &Path, out: &mut Out) -> Vec<PathBuf> {
    plain_dirs(dir).unwrap_or_else(|e| {
        if e.kind() != io::ErrorKind::NotFound {
            out.problem(&format!(
                "읽지 못한 폴더 (그 하위는 검사하지 못함): {} ({e})",
                dir.display()
            ));
        }
        Vec::new()
    })
}

fn name(dir: &Path) -> String {
    dir.file_name()
        .unwrap_or_default()
        .to_string_lossy()
        .into_owned()
}

fn worktree_verdict(o: worktrees::Outcome) -> &'static str {
    use worktrees::Outcome::*;
    match o {
        Removed => "REMOVED",
        Active => "ACTIVE",
        TooNew => "TOO_NEW",
        Busy => "BUSY",
        GitLocked => "GIT_LOCKED",
        Unknown => "UNKNOWN",
        Failed => "FAILED",
    }
}

fn cache_verdict(o: repo_cache::Outcome) -> &'static str {
    use repo_cache::Outcome::*;
    match o {
        Deleted => "DELETED",
        Recent => "RECENT",
        Busy => "BUSY",
        Worktree => "WORKTREE",
        Unknown => "UNKNOWN",
        Failed => "FAILED",
    }
}

/// The job calls a worktree locked also when it cannot tell (Java `isGitLocked`). This looks again,
/// only reading: `Ok` when a `locked` file is really there, else why that is not known. The job
/// asks the configured and the resolved path, and either can lead to the file.
fn really_locked(dir: &Path) -> Result<(), String> {
    let first = lock_file(dir);
    match dir.canonicalize() {
        Ok(real) if first.is_err() => lock_file(&real).or(first),
        _ => first,
    }
}

fn lock_file(dir: &Path) -> Result<(), String> {
    let text = std::fs::read_to_string(dir.join(".git"))
        .map_err(|e| format!(".git을 읽을 수 없음 ({e})"))?;
    let rest = text
        .trim()
        .strip_prefix("gitdir:")
        .ok_or(".git에 gitdir: 줄이 없음")?;
    let locked = dir.join(rest.trim()).join("locked");
    std::fs::symlink_metadata(&locked)
        .map(|_| ())
        .map_err(|e| format!("locked 파일의 상태를 알 수 없음 ({e})"))
}

fn check_worktrees(s: &Settings, out: &mut Out) -> Result<(), String> {
    let started = Instant::now();
    let jobs = s.job(Job::WorktreeCleanup)?;
    let cfg = jobs.worktrees.ok_or("worktree 정리 설정이 없음")?;
    let active: HashSet<i64> = s
        .api()
        .active_worktree_tasks()
        .map_err(|e| format!("진행 중 작업 목록 조회 실패: {e}"))?
        .iter()
        .map(|t| t.id)
        .collect();
    let repos = s.repos_dir();
    out.say(&format!(
        "worktree-root: {} (보존 {}일), repos-dir: {}",
        shown(&cfg.root),
        cfg.retention_days,
        shown(&repos)
    ));
    let judged = worktrees::judge_only(&cfg, &repos, &s.home, &active, SystemTime::now())?;
    require_folder(&cfg.root, "worktree-root")?;
    // the judgement only logs a folder it cannot list and goes on without it
    let root = std::path::absolute(&cfg.root).map_err(|e| format!("worktree-root: {e}"))?;
    for a in listed(&root, out) {
        if name(&a).starts_with('.') {
            continue;
        }
        for b in listed(&a, out) {
            listed(&b, out);
        }
    }
    for (dir, outcome) in &judged {
        out.say(&format!(
            "{}  {}",
            worktree_verdict(*outcome),
            dir.display()
        ));
        if *outcome == worktrees::Outcome::GitLocked
            && let Err(why) = really_locked(dir)
        {
            out.problem(&format!(
                "잠금 여부를 확인하지 못함 — {why}: {}",
                dir.display()
            ));
        }
        if *outcome == worktrees::Outcome::Unknown {
            out.problem(&format!("판단에 필요한 것을 읽지 못함: {}", dir.display()));
        }
    }
    let summary = worktrees::summary(&judged, cfg.retention_days, started.elapsed().as_millis());
    out.say(&format!("{DRY}{summary}"));
    Ok(())
}

fn check_repos(s: &Settings, out: &mut Out) -> Result<(), String> {
    let started = Instant::now();
    let jobs = s.job(Job::RepoCacheCleanup)?;
    let cfg = jobs.repo_cache.ok_or("레포 캐시 정리 설정이 없음")?;
    let repos = s.repos_dir();
    out.say(&format!(
        "repos-dir: {} (미사용 {}일), worktree-root: {}",
        shown(&repos),
        cfg.unused_days,
        shown(&cfg.worktree_root)
    ));
    let report = repo_cache::judge_only(&cfg, &repos, &s.home, SystemTime::now())?;
    require_folder(&repos, "repos-dir")?;
    let root = std::path::absolute(&repos).map_err(|e| format!("repos-dir: {e}"))?;
    for owner in listed(&root, out) {
        if !name(&owner).starts_with('.') {
            listed(&owner, out);
        }
    }
    for (key, outcome) in &report.outcomes {
        use repo_cache::Outcome::{Failed, Unknown};
        let verdict = cache_verdict(*outcome);
        // UNKNOWN is also the verdict of a folder that is not netisMaker's, which is no problem
        if *outcome == Unknown {
            match is_ours(&root, key) {
                Ok(true) => {}
                Ok(false) => {
                    out.say(&format!(
                        "{verdict}  {key} (netisMaker 캐시가 아니라 건드리지 않음)"
                    ));
                    continue;
                }
                Err(e) => out.problem(&format!("netisMaker 캐시인지 확인하지 못함: {key} ({e})")),
            }
        }
        out.say(&format!("{verdict}  {key}"));
        if matches!(outcome, Unknown | Failed) {
            out.problem(&format!("판단에 필요한 것을 읽지 못함: {key}"));
        }
    }
    trash(&root.join(".trash"), out);
    let summary = repo_cache::summary(&report, cfg.unused_days, started.elapsed().as_millis());
    out.say(&format!("{DRY}{summary}"));
    for line in repo_cache::holder_lines(&report) {
        out.say(&format!("{DRY}{line}"));
    }
    // a cache held because something about its worktrees could not be read or seen
    for (key, holders) in &report.holders {
        for holder in holders
            .iter()
            .filter(|h| repo_cache::UNSEEN_REASONS.iter().any(|why| h.contains(why)))
        {
            out.problem(&format!("읽지 못함: {key} ← {holder}"));
        }
    }
    Ok(())
}

/// The mark of a netisMaker cache, as the job looks for it: a `.git` folder and `<name>.lock`.
/// Only reads. An error when the look itself fails, so that "could not read" never passes for
/// "not ours".
fn is_ours(repos: &Path, key: &str) -> io::Result<bool> {
    ours(
        std::fs::symlink_metadata(repos.join(key).join(".git")),
        std::fs::symlink_metadata(repos.join(format!("{key}.lock"))),
    )
}

/// Whether the looks at `.git` and `<name>.lock` show a netisMaker cache. "Not found" and the
/// wrong kind (a link is neither a folder nor a file here) mean no.
fn ours(dir: io::Result<Metadata>, mark: io::Result<Metadata>) -> io::Result<bool> {
    let is = |look: io::Result<Metadata>, kind: fn(&Metadata) -> bool| match look {
        Ok(m) => Ok(kind(&m)),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(false),
        Err(e) => Err(e),
    };
    let dir = is(dir, Metadata::is_dir)?;
    let mark = is(mark, Metadata::is_file)?;
    Ok(dir && mark)
}

/// What an earlier round left in `.trash`: the next round deletes it too.
fn trash(dir: &Path, out: &mut Out) {
    let entries: io::Result<Vec<PathBuf>> =
        std::fs::read_dir(dir).and_then(|entries| entries.map(|e| e.map(|e| e.path())).collect());
    match entries {
        Ok(mut entries) => {
            entries.sort();
            for entry in entries {
                out.say(&format!("DELETED  .trash/{}", name(&entry)));
            }
        }
        Err(e) if e.kind() == io::ErrorKind::NotFound => {}
        Err(e) => out.problem(&format!("휴지통을 읽지 못함: {} ({e})", dir.display())),
    }
}

fn check_docker(s: &Settings, out: &mut Out) -> Result<(), String> {
    let jobs = s.job(Job::DockerGc)?;
    let cfg = jobs.docker_gc.ok_or("docker 정리 설정이 없음")?;
    let deploy = deploy_config_from_env(&s.env, &s.home, &s.worker_id)?;
    // with the default owner the listing would look for another worker's records and find none
    if deploy.dns.is_some() && get(&s.env, "DEPLOY_DNS_OWNER_ID").is_none() {
        return Err("DEPLOY_DNS_OWNER_ID가 없음 — 배포를 하는 워커의 값을 줄 것".to_string());
    }
    out.say(&format!("API: {}", without_user(&s.api_base_url)));
    out.say(&format!("docker 데몬: {}", daemon(s, deploy.remote_daemon)));
    out.say(&format!(
        "공개 호스트: {}, 기준 도메인: {}",
        deploy.public_host, deploy.base_domain
    ));
    match &deploy.dns {
        Some(d) => out.say(&format!("DNS 소유자: {}", d.owner_id)),
        None => out.say("DNS: 설정 없음 — 레코드는 검사하지 않음"),
    }
    let protected: HashSet<String> = s
        .api()
        .deployed_tasks()
        .map_err(|e| format!("GC 보호 목록 조회 실패: {e}"))?
        .iter()
        .map(|t| netis_worker_rs::docker::container_name(t.id))
        .collect();
    out.say(&format!("보호 작업 {}개", protected.len()));
    let docker = Docker::new(&deploy);
    let dns = deploy.dns.as_ref().map(Cloudflare::new);
    let inputs = GcInputs {
        docker: &docker,
        dns: dns.as_ref(),
        base_domain: &deploy.base_domain,
        slug_suffix: &deploy.slug_suffix,
    };
    let found = docker_gc::preview(&inputs, &cfg, &protected, OffsetDateTime::now_utc())?;
    let hosts = found.dns.as_deref().unwrap_or_default();
    for item in found.plan.containers.iter().chain(&found.plan.images) {
        out.say(&format!("REMOVED  {item}"));
    }
    for host in hosts {
        out.say(&format!("REMOVED  {host}"));
    }
    for item in &found.unread {
        out.say(&format!("UNKNOWN  {item}"));
        out.problem(&format!("상태나 정지 시각을 읽지 못함: {item}"));
    }
    out.say(&format!(
        "{DRY}GC: 컨테이너 {}개, 이미지 {}개 제거",
        found.plan.containers.len(),
        found.plan.images.len()
    ));
    match &found.dns {
        Ok(hosts) if inputs.dns.is_some() => out.say(&format!(
            "{DRY}GC: 공개 주소 DNS 레코드 {}개 제거",
            hosts.len()
        )),
        Ok(_) => {}
        Err(e) => out.problem(&format!("DNS: 조회 실패 — 지울 레코드를 알 수 없음 ({e})")),
    }
    out.say(
        "참고: 실제 실행은 지우기 직전에 다시 확인하므로 여기보다 적게 지울 수 있고, \
         여기에 없는 dangling 이미지도 정리한다",
    );
    Ok(())
}

/// `url` without a user name (or password) in front of the host.
fn without_user(url: &str) -> String {
    let (scheme, rest) = match url.split_once("://") {
        Some((scheme, rest)) => (format!("{scheme}://"), rest),
        None => (String::new(), url),
    };
    let end = rest.find('/').unwrap_or(rest.len());
    let (authority, path) = rest.split_at(end);
    let host = authority.rsplit('@').next().unwrap_or(authority);
    format!("{scheme}{host}{path}")
}

/// The docker daemon being asked, for showing.
fn daemon(s: &Settings, remote: bool) -> String {
    match get(&s.env, "DOCKER_HOST") {
        Some(host) if remote => format!("원격 {}", without_user(host)),
        _ => "로컬".to_string(),
    }
}

fn main() -> ExitCode {
    log::install_panic_hook();
    let args: Vec<String> = std::env::args_os()
        .skip(1)
        .map(|a| a.to_string_lossy().into_owned())
        .collect();
    let check: fn(&Settings, &mut Out) -> Result<(), String> = match args.as_slice() {
        [one] if one == "-h" || one == "--help" => {
            let _ = writeln!(io::stdout().lock(), "{USAGE}");
            return ExitCode::SUCCESS;
        }
        [one] if one == "worktrees" => check_worktrees,
        [one] if one == "repos" => check_repos,
        [one] if one == "docker" => check_docker,
        _ => {
            let _ = writeln!(io::stderr().lock(), "{USAGE}");
            return ExitCode::from(2);
        }
    };
    // vars_os + lossy conversion: a non-Unicode variable must not panic the process
    let env: HashMap<String, String> = std::env::vars_os()
        .map(|(k, v)| {
            (
                k.to_string_lossy().into_owned(),
                v.to_string_lossy().into_owned(),
            )
        })
        .collect();
    let mut out = Out {
        secrets: [
            "WORKER_API_KEY",
            "CLOUDFLARE_API_TOKEN",
            "GITHUB_PAT",
            "GITLAB_TOKEN",
        ]
        .iter()
        .filter_map(|k| get(&env, k).map(str::to_string))
        .collect(),
        failed: false,
    };
    log::add_configured_secrets(&out.secrets);
    if let Err(e) = Settings::from_env(env).and_then(|s| check(&s, &mut out)) {
        out.problem(&e);
    }
    if out.failed {
        ExitCode::from(2)
    } else {
        ExitCode::SUCCESS
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_not_found_or_the_wrong_kind_means_not_ours() {
        let here = Path::new(env!("CARGO_MANIFEST_DIR"));
        let folder = || std::fs::symlink_metadata(here);
        let file = || std::fs::symlink_metadata(here.join("Cargo.toml"));
        let missing = || Err(io::ErrorKind::NotFound.into());
        let denied = || Err(io::ErrorKind::PermissionDenied.into());
        assert!(ours(folder(), file()).unwrap());
        assert!(!ours(missing(), file()).unwrap());
        assert!(!ours(folder(), missing()).unwrap());
        assert!(!ours(file(), file()).unwrap());
        assert!(!ours(folder(), folder()).unwrap());
        assert!(ours(denied(), file()).is_err());
        assert!(ours(folder(), denied()).is_err());
    }
}
