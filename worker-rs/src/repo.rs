//! Repository identification and the shared git cache (Java `RepoRef`, `GitRemotes`,
//! `GitRepoCache.ensureFresh` / `withRepoLock`).
//!
//! The cache folder is shared with the Java worker, so folder keys, the `<key>.lock`
//! and `<key>.last-used` files, and the git commands match the Java code.

use crate::{log, mask, proc};
use regex::Regex;
use std::fs::{File, OpenOptions, TryLockError};
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::OnceLock;
use std::time::{Duration, Instant};
use time::OffsetDateTime;
use time::format_description::well_known::Rfc3339;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Host {
    Github,
    Gitlab,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RepoRef {
    pub host: Host,
    /// GitHub: `owner/repo`; GitLab: the full project path.
    pub path: String,
    /// Plain https URL without credentials.
    pub git_url: String,
}

/// Java `^(https?://)(?:[^@/\s]+@)?([^/\s]+)` (`\s` is ASCII-only in Java).
fn origin_pattern() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"^(https?://)(?:[^@/ \t\n\x0B\x0C\r]+@)?([^/ \t\n\x0B\x0C\r]+)")
            .expect("valid origin regex")
    })
}

/// Java `GitRepoCache.isFullSha`: 40 or 64 hex digits.
fn is_full_sha(s: &str) -> bool {
    matches!(s.len(), 40 | 64) && s.bytes().all(|b| b.is_ascii_hexdigit())
}

fn is_blank(s: &str) -> bool {
    // Java `String.isBlank` treats Unicode white space as blank.
    s.chars().all(char::is_whitespace)
}

impl RepoRef {
    /// Restores a ref from the task snapshot. No `git_url` means GitHub; otherwise the
    /// host name decides (`github.com`, case-insensitive, port ignored -> GitHub).
    pub fn from_snapshot(path: &str, git_url: Option<&str>) -> RepoRef {
        let url = match git_url {
            Some(u) if !is_blank(u) => u,
            _ => {
                return RepoRef {
                    host: Host::Github,
                    path: path.to_string(),
                    git_url: format!("https://github.com/{path}.git"),
                };
            }
        };
        let authority = origin_pattern()
            .captures(url)
            .and_then(|c| c.get(2))
            .map(|m| m.as_str())
            .unwrap_or("");
        let host_name = strip_port(authority);
        RepoRef {
            host: if host_name.eq_ignore_ascii_case("github.com") {
                Host::Github
            } else {
                Host::Gitlab
            },
            path: path.to_string(),
            git_url: url.to_string(),
        }
    }

    /// REST API base: the `scheme://host[:port]` of `git_url` (Java `RepoRef.apiBase()`, user
    /// info dropped). `None` where Java throws because the URL has no host.
    pub fn api_base(&self) -> Option<String> {
        let caps = origin_pattern().captures(&self.git_url)?;
        Some(format!("{}{}", &caps[1], &caps[2]))
    }

    /// Local folder key: GitHub `owner/repo`, GitLab `_gitlab/<path with / -> +>`.
    pub fn local_key(&self) -> String {
        match self.host {
            Host::Github => self.path.clone(),
            Host::Gitlab => format!("_gitlab/{}", self.path.replace('/', "+")),
        }
    }
}

/// Java `replaceAll(":\\d+$", "")`.
fn strip_port(authority: &str) -> &str {
    match authority.rfind(':') {
        Some(i)
            if i + 1 < authority.len()
                && authority[i + 1..].bytes().all(|b| b.is_ascii_digit()) =>
        {
            &authority[..i]
        }
        _ => authority,
    }
}

/// URL for clone/fetch: `https://oauth2:<token>@host/path.git` when the host's token is
/// set, else the plain URL (an empty `oauth2:@` password is rejected by GitHub).
pub fn authenticated_url(
    r: &RepoRef,
    github_pat: Option<&str>,
    gitlab_token: Option<&str>,
) -> String {
    let token = match r.host {
        Host::Gitlab => gitlab_token,
        Host::Github => github_pat,
    };
    let Some(token) = token.filter(|t| !is_blank(t)) else {
        return r.git_url.clone();
    };
    for scheme in ["https://", "http://"] {
        if let Some(rest) = r.git_url.strip_prefix(scheme) {
            return format!("{scheme}oauth2:{token}@{rest}");
        }
    }
    r.git_url.clone()
}

#[derive(Debug, Clone)]
pub struct CheckedOut {
    pub dir: PathBuf,
    pub commit_sha: String,
}

#[derive(Clone)]
pub struct GitCache {
    pub repos_dir: PathBuf,
    pub github_pat: Option<String>,
    pub gitlab_token: Option<String>,
    /// Production: 60 s.
    pub lock_wait: Duration,
    /// Production: 500 ms.
    pub lock_poll: Duration,
    /// Production: 600 s.
    pub git_timeout: Duration,
}

/// Hand-written so the PAT and the GitLab token are never printed (`***` when set).
impl std::fmt::Debug for GitCache {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let hidden = |v: &Option<String>| v.as_ref().map(|_| "***");
        f.debug_struct("GitCache")
            .field("repos_dir", &self.repos_dir)
            .field("github_pat", &hidden(&self.github_pat))
            .field("gitlab_token", &hidden(&self.gitlab_token))
            .field("lock_wait", &self.lock_wait)
            .field("lock_poll", &self.lock_poll)
            .field("git_timeout", &self.git_timeout)
            .finish()
    }
}

impl GitCache {
    /// Clones or fast-forwards the cache for `r` and returns the folder and `HEAD` sha.
    /// Holds the repo lock for the duration of the call.
    pub fn ensure_fresh(&self, r: &RepoRef, branch: &str) -> Result<CheckedOut, String> {
        self.with_repo_lock(&r.local_key(), || self.do_ensure_fresh(r, branch))
    }

    /// Fetches `branch` into `refs/remotes/origin/<branch>` without moving the checkout
    /// (Java `fetchOnly`, used by deploys: the worktree is made from `origin/<branch>`).
    /// Clones the branch when there is no cache yet. Holds the repo lock.
    pub fn fetch_only(&self, r: &RepoRef, branch: &str) -> Result<CheckedOut, String> {
        self.with_repo_lock(&r.local_key(), || self.do_fetch_only(r, branch))
    }

    /// Runs `f` while holding the cross-process lock `<repos_dir>/<key>.lock` (waits up to
    /// `lock_wait`, then `repo lock timeout (<n>s): <key>`) and records `.last-used`.
    /// Not re-entrant: `f` must not take the same lock again.
    pub fn with_repo_lock<T>(
        &self,
        key: &str,
        f: impl FnOnce() -> Result<T, String>,
    ) -> Result<T, String> {
        let lock_path = self.repos_dir.join(format!("{key}.lock"));
        if let Some(parent) = lock_path.parent() {
            std::fs::create_dir_all(parent).map_err(|e| format!("{e}"))?;
        }
        // Keep the handle open while holding the lock; never delete the lock file.
        let lock = OpenOptions::new()
            .create(true)
            .write(true)
            .truncate(false)
            .open(&lock_path)
            .map_err(|e| format!("{e}"))?;
        self.acquire(&lock, key)?;
        self.touch_last_used(key);
        let result = f();
        let _ = lock.unlock();
        drop(lock);
        result
    }

    fn do_fetch_only(&self, r: &RepoRef, branch: &str) -> Result<CheckedOut, String> {
        let key = r.local_key();
        let target = self.repos_dir.join(&key);
        let parent = target
            .parent()
            .ok_or_else(|| "repo cache path has no parent".to_string())?
            .to_path_buf();
        std::fs::create_dir_all(&parent).map_err(|e| format!("{e}"))?;
        let dir_name = target
            .file_name()
            .and_then(|n| n.to_str())
            .ok_or_else(|| "repo cache path has no name".to_string())?
            .to_string();
        let auth = authenticated_url(r, self.github_pat.as_deref(), self.gitlab_token.as_deref());

        if !target.join(".git").exists() {
            // Deploys normally target an already cached repo; without one, clone the head branch.
            self.git(
                &parent,
                &[
                    "-c",
                    "credential.helper=",
                    "clone",
                    "--depth=1",
                    "--branch",
                    branch,
                    &auth,
                    &dir_name,
                ],
            )?;
            self.scrub_origin(&target, r)?;
        } else {
            self.scrub_origin(&target, r)?;
            // Explicit tracking refspec: the cache is a single-branch shallow clone.
            let refspec = format!("{branch}:refs/remotes/origin/{branch}");
            self.git(
                &target,
                &[
                    "-c",
                    "credential.helper=",
                    "fetch",
                    "--force",
                    &auth,
                    &refspec,
                ],
            )?;
        }
        let commit_sha = self.rev_parse_head(&target)?;
        Ok(CheckedOut {
            dir: target,
            commit_sha,
        })
    }

    fn acquire(&self, lock: &File, key: &str) -> Result<(), String> {
        let deadline = Instant::now() + self.lock_wait;
        loop {
            match lock.try_lock() {
                Ok(()) => return Ok(()),
                Err(TryLockError::WouldBlock) => {}
                Err(TryLockError::Error(e)) => return Err(format!("{e}")),
            }
            if Instant::now() >= deadline {
                return Err(format!(
                    "repo lock timeout ({}s): {key}",
                    self.lock_wait.as_secs()
                ));
            }
            std::thread::sleep(self.lock_poll);
        }
    }

    /// Records the last use. Failure is only a warning (the cleanup job then falls back
    /// to git metadata mtimes).
    fn touch_last_used(&self, key: &str) {
        let marker = self.repos_dir.join(format!("{key}.last-used"));
        let stamp = OffsetDateTime::now_utc()
            .format(&Rfc3339)
            .unwrap_or_default();
        if let Err(e) = std::fs::write(&marker, stamp) {
            log::warn(&format!(
                "repo cache last-used write failed (continuing): {} - {e}",
                marker.display()
            ));
        }
    }

    fn do_ensure_fresh(&self, r: &RepoRef, branch: &str) -> Result<CheckedOut, String> {
        let key = r.local_key();
        let target = self.repos_dir.join(&key);
        let parent = target
            .parent()
            .ok_or_else(|| "repo cache path has no parent".to_string())?
            .to_path_buf();
        std::fs::create_dir_all(&parent).map_err(|e| format!("{e}"))?;
        let dir_name = target
            .file_name()
            .and_then(|n| n.to_str())
            .ok_or_else(|| "repo cache path has no name".to_string())?
            .to_string();
        let auth = authenticated_url(r, self.github_pat.as_deref(), self.gitlab_token.as_deref());

        if !target.join(".git").exists() {
            self.git(
                &parent,
                &[
                    "-c",
                    "credential.helper=",
                    "clone",
                    "--depth=1",
                    "--branch",
                    branch,
                    &auth,
                    &dir_name,
                ],
            )?;
            // Scrub right away; a failure above propagates (masked) instead.
            self.scrub_origin(&target, r)?;
        } else {
            self.scrub_origin(&target, r)?;
            let refspec = format!("+refs/heads/{branch}:refs/remotes/origin/{branch}");
            self.git(
                &target,
                &[
                    "-c",
                    "credential.helper=",
                    "fetch",
                    "--prune",
                    &auth,
                    &refspec,
                ],
            )?;
            let remote_ref = format!("origin/{branch}");
            self.git(&target, &["checkout", "--force", "--detach", &remote_ref])?;
        }
        let commit_sha = self.rev_parse_head(&target)?;
        Ok(CheckedOut {
            dir: target,
            commit_sha,
        })
    }

    fn scrub_origin(&self, target: &Path, r: &RepoRef) -> Result<(), String> {
        self.git(target, &["remote", "set-url", "origin", &r.git_url])
            .map(|_| ())
    }

    /// `git rev-parse HEAD`. Unlike the Java code, a non-zero exit or empty output is an
    /// error (an empty sha must never reach a prompt).
    pub fn rev_parse_head(&self, dir: &Path) -> Result<String, String> {
        let out = self.git(dir, &["rev-parse", "HEAD"])?;
        let sha = out.trim().to_string();
        if sha.is_empty() {
            return Err("git failed (0): rev-parse HEAD returned nothing".to_string());
        }
        Ok(sha)
    }

    /// The tip sha of `refs/heads/<branch>` on the remote (Java `GitOpsService.remoteBranchTip`):
    /// `git ls-remote <authenticated url> refs/heads/<branch>`, run like the other reference
    /// git calls (no credential helper, no askpass, no terminal prompt; the token only travels in
    /// the transport URL). `None` when the branch is missing and for every failure (access,
    /// time out, start); the reason only goes to a masked log line.
    pub fn remote_branch_tip(&self, r: &RepoRef, branch: &str) -> Option<String> {
        if is_blank(branch) {
            return None;
        }
        let ref_name = format!("refs/heads/{branch}");
        let auth = authenticated_url(r, self.github_pat.as_deref(), self.gitlab_token.as_deref());
        let mut cmd = git_command();
        cmd.current_dir(std::env::temp_dir())
            .args([
                "-c",
                "credential.helper=",
                "-c",
                "core.askPass=",
                "ls-remote",
            ])
            .arg(&auth)
            .arg(&ref_name)
            .env("GIT_TERMINAL_PROMPT", "0")
            .env("GCM_INTERACTIVE", "never")
            .env_remove("GIT_ASKPASS")
            .env_remove("SSH_ASKPASS");
        let out = match proc::run(&mut cmd, None, self.git_timeout) {
            Ok(out) => out,
            Err(e) => {
                log::warn(&self.tip_failure_line(branch, None, &format!("{e}")));
                return None;
            }
        };
        if out.timed_out {
            log::warn(&self.tip_failure_line(branch, None, "time out"));
            return None;
        }
        if out.exit_code != 0 {
            let output = format!("{}{}", out.stdout, out.stderr);
            log::warn(&self.tip_failure_line(branch, Some(out.exit_code), &output));
            return None;
        }
        out.stdout.lines().find_map(|line| {
            let mut cols = line.split_whitespace();
            match (cols.next(), cols.next(), cols.next()) {
                (Some(sha), Some(name), None) if name == ref_name && is_full_sha(sha) => {
                    Some(sha.to_string())
                }
                _ => None,
            }
        })
    }

    /// The warning for a remote tip that could not be read (Java: `<branch> (exit=<code>)
    /// <output>` for a failed git, `<branch> (<cause>)` otherwise): URL credentials, bare tokens
    /// and the configured tokens themselves are hidden, and the text is cut to 300 UTF-16 units.
    fn tip_failure_line(&self, branch: &str, exit_code: Option<i32>, why: &str) -> String {
        let mut text = why.to_string();
        for token in [self.github_pat.as_deref(), self.gitlab_token.as_deref()]
            .into_iter()
            .flatten()
        {
            if token.encode_utf16().count() >= 8 {
                text = text.replace(token, "***");
            }
        }
        let text = mask::mask_note(text.trim());
        let mut cut = String::new();
        let mut units = 0;
        for ch in text.chars() {
            units += ch.len_utf16();
            if units > 300 {
                cut.push('…');
                break;
            }
            cut.push(ch);
        }
        match exit_code {
            Some(code) => format!("원격 브랜치 끝을 읽지 못함: {branch} (exit={code}) {cut}"),
            None => format!("원격 브랜치 끝을 읽지 못함: {branch} ({cut})"),
        }
    }

    /// Runs `git -c core.longpaths=true <args>` in `dir` ([`git_command`]); returns stdout.
    /// Errors are masked strings: `process timeout (<n>s): <command>` or
    /// `git failed (<code>): <output>`.
    fn git(&self, dir: &Path, args: &[&str]) -> Result<String, String> {
        let mut cmd = git_command();
        cmd.current_dir(dir).args(args);
        let out = proc::run(&mut cmd, None, self.git_timeout)
            .map_err(|e| mask::mask(&format!("git failed to start: {e}")))?;
        if out.timed_out {
            return Err(format!(
                "process timeout ({}s): {}",
                self.git_timeout.as_secs(),
                mask::mask(&git_argv(args).join(" "))
            ));
        }
        if out.exit_code != 0 {
            // Java merges stderr into stdout for these calls; do the same for the message.
            return Err(git_failure_message(out.exit_code, &out.stdout, &out.stderr));
        }
        Ok(out.stdout)
    }
}

/// What every worker git command puts right after `git` (Java `WorkerGit.PREFIX`, the interview
/// service's `LONG_PATHS_GIT_PREFIX`). Git for Windows stops with `Filename too long` on a checkout
/// path past 260 characters while `core.longpaths` is off (its default) — in clone and checkout,
/// and in status, add and merge as well — and the worker's cache and worktree paths come within a
/// few characters of that, so every call turns it on instead of relying on the operator PC's
/// global git config. Other systems ignore the setting.
pub const GIT_LONG_PATHS: [&str; 2] = ["-c", "core.longpaths=true"];

/// Name and value of the setting in [`GIT_LONG_PATHS`] (Java `WorkerGit.LONG_PATHS_KEY`/`_VALUE`),
/// also given to claude's children through [`long_paths_config_env`].
pub const LONG_PATHS_KEY: &str = "core.longpaths";
pub const LONG_PATHS_VALUE: &str = "true";

/// git's environment config count (git 2.31+): git then reads `GIT_CONFIG_KEY_n` and
/// `GIT_CONFIG_VALUE_n` from 0 (Java `WorkerGit.CONFIG_COUNT`).
pub const GIT_CONFIG_COUNT: &str = "GIT_CONFIG_COUNT";

/// How git reads `GIT_CONFIG_COUNT` (config.c, `strtoul`), Java `WorkerGit.configCount`: absent
/// or empty is 0; leading whitespace and one sign are accepted; no digits or anything after them
/// is rejected (`bogus count`); past `INT_MAX` is rejected (`too many entries` — `strtoul` reads
/// `-1` as a huge number, `-0` is 0). `None` = rejected. The cases are in the contract file
/// `claude-git-env.json`, checked against git 2.55.
pub fn git_config_count(raw: Option<&str>) -> Option<u32> {
    let raw = match raw {
        None | Some("") => return Some(0),
        Some(r) => r,
    };
    let rest = raw.trim_start_matches([' ', '\t', '\n', '\u{0B}', '\u{0C}', '\r']);
    let (negative, rest) = match rest.as_bytes().first() {
        Some(b'+') => (false, &rest[1..]),
        Some(b'-') => (true, &rest[1..]),
        _ => (false, rest),
    };
    if rest.is_empty() || !rest.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let digits = rest.trim_start_matches('0');
    if digits.is_empty() {
        return Some(0);
    }
    if negative || digits.len() > 10 {
        return None;
    }
    let value: u64 = digits.parse().ok()?;
    u32::try_from(value).ok().filter(|v| *v <= i32::MAX as u32)
}

/// The three entries that add [`LONG_PATHS_KEY`]=[`LONG_PATHS_VALUE`] after `count` (the current
/// `GIT_CONFIG_COUNT`, `None` when absent) existing ones — Java `WorkerGit.longPathsEnv`. Given
/// to claude's children so the git a session runs itself in its worktree passes 260 characters
/// as the worker's own git does ([`GIT_LONG_PATHS`]); like `-c`, it wins over the global and
/// system config. `None` when git rejects `count`: such an env fails every git command anyway
/// (`bogus count`), so it is neither fixed nor hidden.
pub fn long_paths_config_env(count: Option<&str>) -> Option<Vec<(String, String)>> {
    let n = git_config_count(count)?;
    if n == i32::MAX as u32 {
        return None; // one more entry and git rejects the count (too many entries)
    }
    Some(vec![
        (GIT_CONFIG_COUNT.to_string(), (n + 1).to_string()),
        (format!("GIT_CONFIG_KEY_{n}"), LONG_PATHS_KEY.to_string()),
        (
            format!("GIT_CONFIG_VALUE_{n}"),
            LONG_PATHS_VALUE.to_string(),
        ),
    ])
}

/// `git` with [`GIT_LONG_PATHS`] already added: the only way worker code starts git (a source
/// check in the tests keeps it so).
pub fn git_command() -> Command {
    let mut cmd = Command::new("git");
    cmd.args(GIT_LONG_PATHS);
    cmd
}

/// `git`, [`GIT_LONG_PATHS`], then `args`: the whole command as failure texts echo it (Java
/// `WorkerGit.git`, same order).
pub fn git_argv(args: &[&str]) -> Vec<String> {
    std::iter::once("git")
        .chain(GIT_LONG_PATHS)
        .chain(args.iter().copied())
        .map(str::to_string)
        .collect()
}

/// `git failed (<code>): <masked output>`. Java merges stderr into stdout for these calls;
/// the message does the same, then hides `user:secret@` in URLs.
fn git_failure_message(exit_code: i32, stdout: &str, stderr: &str) -> String {
    let mut text = String::from(stdout);
    text.push_str(stderr);
    format!("git failed ({exit_code}): {}", mask::mask(text.trim_end()))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_prefix_and_the_claude_env_turn_on_the_same_setting() {
        assert_eq!(
            GIT_LONG_PATHS[1],
            format!("{LONG_PATHS_KEY}={LONG_PATHS_VALUE}")
        );
    }

    #[test]
    fn failure_message_masks_credentials_in_output() {
        let msg = git_failure_message(
            128,
            "Cloning into 'x'...\n",
            "fatal: unable to access 'https://oauth2:secret@h/x.git/'\n",
        );
        assert!(msg.starts_with("git failed (128): "), "{msg}");
        assert!(msg.contains("https://***@h/x.git/"), "{msg}");
        assert!(!msg.contains("secret"), "{msg}");
    }

    #[test]
    fn tip_failure_line_hides_every_form_of_token() {
        let cache = GitCache {
            repos_dir: PathBuf::from("repos"),
            github_pat: Some("FakeGhPat-AbCdEfGh12".into()),
            gitlab_token: Some("FakeLabTok-12345678".into()),
            lock_wait: Duration::from_secs(1),
            lock_poll: Duration::from_millis(1),
            git_timeout: Duration::from_secs(1),
        };
        let why = "fatal: https://oauth2:FakeGhPat-AbCdEfGh12@h/x.git FakeLabTok-12345678 glpat-FAKEBAREBAREBARE1";
        let line = cache.tip_failure_line("main", Some(128), why);
        assert!(
            line.starts_with("원격 브랜치 끝을 읽지 못함: main (exit=128) fatal: "),
            "{line}"
        );
        for secret in ["FakeGhPat", "FakeLabTok", "glpat-FAKE"] {
            assert!(!line.contains(secret), "{line}");
        }
        let long = cache.tip_failure_line("main", Some(1), &"x".repeat(400));
        assert!(long.ends_with(&format!("{}…", "x".repeat(300))), "{long}");
        // a time-out or a git that could not start: `(<cause>)`, closed like Java's `({})`
        assert_eq!(
            cache.tip_failure_line("main", None, "time out"),
            "원격 브랜치 끝을 읽지 못함: main (time out)"
        );
        let secret = cache.tip_failure_line("main", None, "spawn: FakeLabTok-12345678");
        assert_eq!(secret, "원격 브랜치 끝을 읽지 못함: main (spawn: ***)");
    }

    #[test]
    fn debug_never_prints_tokens() {
        let cache = GitCache {
            repos_dir: PathBuf::from("repos"),
            github_pat: Some("pat-secret-value".into()),
            gitlab_token: Some("gitlab-secret-value".into()),
            lock_wait: Duration::from_secs(1),
            lock_poll: Duration::from_millis(1),
            git_timeout: Duration::from_secs(1),
        };
        for text in [format!("{cache:?}"), format!("{cache:#?}")] {
            assert!(!text.contains("pat-secret-value"), "{text}");
            assert!(!text.contains("gitlab-secret-value"), "{text}");
            assert!(text.contains("***"), "{text}");
        }
    }
}
