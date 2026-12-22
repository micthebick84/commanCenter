//! Repository identification and the shared git cache (Java `RepoRef`, `GitRemotes`,
//! `GitRepoCache.ensureFresh` / `withRepoLock`).
//!
//! The cache folder is shared with the Java worker, so folder keys, the `<key>.lock`
//! and `<key>.last-used` files, and the git commands match the Java code.

use crate::{contract, log, mask, proc};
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
pub(crate) fn is_full_sha(s: &str) -> bool {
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

/// Java `REF_NAMESPACE`: where a fallback fetch puts a branch, apart from `refs/remotes/origin/*`.
pub const REF_NAMESPACE: &str = "refs/netis-refs/";

/// Exit code and joined output of a git call ([`GitCache::run_ref_git`]).
pub(crate) struct RefGitOutput {
    exit_code: i32,
    output: String,
}

/// Java `refCloneArgs`: single-branch shallow clone for a cache that does not exist yet.
fn ref_clone_args(auth_url: &str, branch: &str, dir_name: &str) -> Vec<String> {
    ["clone", "--depth=1", "--branch", branch, auth_url, dir_name]
        .map(str::to_string)
        .to_vec()
}

/// Java `refGit("fetch", "--no-tags", "--depth=<n>", url, sha)`: no refspec, so no ref moves.
fn ref_fetch_sha_args(auth_url: &str, sha: &str, depth: u32) -> Vec<String> {
    vec![
        "fetch".to_string(),
        "--no-tags".to_string(),
        format!("--depth={depth}"),
        auth_url.to_string(),
        sha.to_string(),
    ]
}

/// Java `refFetchBranchArgs`: the branch into [`REF_NAMESPACE`] down to `depth` commits.
fn ref_fetch_branch_args(auth_url: &str, branch: &str, depth: u32) -> Vec<String> {
    vec![
        "fetch".to_string(),
        "--no-tags".to_string(),
        format!("--depth={depth}"),
        auth_url.to_string(),
        format!("+refs/heads/{branch}:{REF_NAMESPACE}{branch}"),
    ]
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
        // Keep the handle open while holding the lock; never delete the lock file.
        let lock = self.open_lock_file(key)?;
        self.acquire(&lock, key)?;
        self.touch_last_used(key);
        let result = f();
        let _ = lock.unlock();
        drop(lock);
        result
    }

    /// [`GitCache::with_repo_lock`] without waiting (Java `GitRepoCache.tryWithRepoLock`, used by
    /// the cleanup jobs): `Ok(None)` when another holder has the lock, and `f` does not run.
    /// Creates the lock file like the waiting form, but never records `.last-used`, so that a
    /// cleanup's own look is not counted as a use. Not re-entrant.
    pub fn try_with_repo_lock<T>(
        &self,
        key: &str,
        f: impl FnOnce() -> Result<T, String>,
    ) -> Result<Option<T>, String> {
        let lock = self.open_lock_file(key)?;
        match lock.try_lock() {
            Ok(()) => {}
            Err(TryLockError::WouldBlock) => return Ok(None),
            Err(TryLockError::Error(e)) => return Err(format!("{e}")),
        }
        let result = f();
        let _ = lock.unlock();
        drop(lock);
        result.map(Some)
    }

    /// Opens (and creates) `<repos_dir>/<key>.lock` and its folder. The lock file is never deleted.
    fn open_lock_file(&self, key: &str) -> Result<File, String> {
        let lock_path = self.repos_dir.join(format!("{key}.lock"));
        if let Some(parent) = lock_path.parent() {
            std::fs::create_dir_all(parent).map_err(|e| format!("{e}"))?;
        }
        OpenOptions::new()
            .create(true)
            .write(true)
            .truncate(false)
            .open(&lock_path)
            .map_err(|e| format!("{e}"))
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

    // ---- close partial patch: merge commit fetch, parents, diff ---------------------------------

    /// Brings the merge commit `after_sha` and its parent into the cache for the partial patch
    /// (Java `GitRepoCache.fetchPatchCommits`) and returns the cache folder. Takes the repo lock
    /// itself. A missing cache is made with the single-branch shallow clone of `base_branch`.
    ///
    /// 1. `fetch --depth=2 <url> <sha>`; when the server refuses it, or the commit is still
    ///    missing,
    /// 2. `fetch --depth=50 <url> +refs/heads/<base>:refs/netis-refs/<base>` (a namespace of its
    ///    own),
    /// 3. a commit that is still missing is `병합 커밋을 받지 못했습니다` (the masked git output
    ///    goes to a warning).
    ///
    /// `refs/remotes/origin/*` and the cache `HEAD` are not touched, so other tasks of the same
    /// repo keep their base. Every git call carries no credential helper, no askpass and no
    /// terminal prompt; the token only travels in the transport URL.
    ///
    /// Errors: `병합 커밋 정보가 올바르지 않습니다` (not a full sha), `기준 브랜치 정보가 없습니다` (blank branch),
    /// `병합 커밋을 받지 못했습니다`, a lock timeout, or a masked `git failed (<code>): <output>` /
    /// `process timeout (<n>s): <command>` of the clone and the origin scrub.
    pub fn fetch_patch_commits(
        &self,
        r: &RepoRef,
        base_branch: &str,
        after_sha: &str,
    ) -> Result<PathBuf, String> {
        if !is_full_sha(after_sha) {
            return Err(contract::patch_text("병합 커밋 정보가 올바르지 않습니다").to_string());
        }
        if is_blank(base_branch) {
            return Err(contract::patch_text("기준 브랜치 정보가 없습니다").to_string());
        }
        let commit = after_sha.to_lowercase();
        self.with_repo_lock(&r.local_key(), || {
            self.do_fetch_patch_commits(r, base_branch, &commit)
        })
    }

    fn do_fetch_patch_commits(
        &self,
        r: &RepoRef,
        base_branch: &str,
        commit: &str,
    ) -> Result<PathBuf, String> {
        let target = self.repos_dir.join(r.local_key());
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
            self.require_ref_git(&parent, ref_clone_args(&auth, base_branch, &dir_name))?;
        }
        self.require_ref_git(
            &target,
            ["remote", "set-url", "origin", r.git_url.as_str()]
                .map(str::to_string)
                .to_vec(),
        )?;

        // Fetch even when the cache has it: a shallow boundary may have hidden the parent.
        let constants = contract::patch_constants();
        let mut last = self.run_ref_git(
            &target,
            ref_fetch_sha_args(&auth, commit, constants.sha_depth),
        )?;
        if last.exit_code != 0 || !self.has_commit(&target, commit)? {
            last = self.run_ref_git(
                &target,
                ref_fetch_branch_args(&auth, base_branch, constants.branch_depth),
            )?;
        }
        if !self.has_commit(&target, commit)? {
            log::warn(&format!(
                "패치 병합 커밋 받기 실패: {} (exit={}) {}",
                &commit[..7],
                last.exit_code,
                self.masked_cut(&last.output, 500)
            ));
            return Err(contract::patch_text("병합 커밋을 받지 못했습니다").to_string());
        }
        Ok(target)
    }

    /// `git cat-file -e <commit>^{commit}`.
    fn has_commit(&self, dir: &Path, commit: &str) -> Result<bool, String> {
        let out = self.run_ref_git(
            dir,
            vec![
                "cat-file".to_string(),
                "-e".to_string(),
                format!("{commit}^{{commit}}"),
            ],
        )?;
        Ok(out.exit_code == 0)
    }

    /// Java `runRefGit`: git without a credential helper, askpass or terminal prompt, started
    /// only through [`git_command`]. Stdout and stderr are joined into `output`. A git that
    /// cannot start, or runs out of time, is an error with a masked text.
    pub(crate) fn run_ref_git(
        &self,
        dir: &Path,
        args: Vec<String>,
    ) -> Result<RefGitOutput, String> {
        let mut cmd = git_command();
        cmd.current_dir(dir)
            .args(["-c", "credential.helper=", "-c", "core.askPass="])
            .args(&args)
            .env("GIT_TERMINAL_PROMPT", "0")
            .env("GCM_INTERACTIVE", "never")
            .env_remove("GIT_ASKPASS")
            .env_remove("SSH_ASKPASS");
        let out = proc::run(&mut cmd, None, self.git_timeout)
            .map_err(|e| mask::mask(&format!("git failed to start: {e}")))?;
        if out.timed_out {
            let shown: Vec<&str> = args.iter().map(String::as_str).collect();
            return Err(format!(
                "process timeout ({}s): {}",
                self.git_timeout.as_secs(),
                mask::mask(&git_argv(&shown).join(" "))
            ));
        }
        Ok(RefGitOutput {
            exit_code: out.exit_code,
            output: format!("{}{}", out.stdout, out.stderr),
        })
    }

    /// Java `requireRefGit`: [`GitCache::run_ref_git`], and a non-zero exit is a masked
    /// `git failed (<code>): <output>`.
    fn require_ref_git(&self, dir: &Path, args: Vec<String>) -> Result<String, String> {
        let out = self.run_ref_git(dir, args)?;
        if out.exit_code != 0 {
            return Err(git_failure_message(out.exit_code, &out.output, ""));
        }
        Ok(out.output)
    }

    /// The parents of a commit (Java `GitOpsService.parents`): `git rev-list --parents -n 1
    /// <sha>` from the second column on (a root commit has none, a merge commit two, first
    /// parent first). Errors: `커밋 정보가 올바르지 않습니다` when `sha` is not a full sha, a masked git
    /// failure, or `커밋의 부모를 읽지 못했습니다: <masked output>`.
    pub fn parents(&self, dir: &Path, sha: &str) -> Result<Vec<String>, String> {
        if !is_full_sha(sha) {
            return Err(contract::patch_text("커밋 정보가 올바르지 않습니다").to_string());
        }
        let out = self.git(dir, &["rev-list", "--parents", "-n", "1", sha])?;
        let lower = sha.to_lowercase();
        let Some(line) = out.lines().map(str::trim).find(|l| l.starts_with(&lower)) else {
            return Err(format!(
                "{}{}",
                contract::patch_text("커밋의 부모를 읽지 못했습니다: "),
                mask::mask(out.trim())
            ));
        };
        Ok(line
            .split_whitespace()
            .skip(1)
            .filter(|t| is_full_sha(t))
            .map(str::to_string)
            .collect())
    }

    /// `git diff --name-status <before> <after>` lines as they come, blank lines left out
    /// (Java `GitOpsService.diffNameStatus`; stdout only). Errors: `커밋 정보가 올바르지 않습니다` when
    /// either is not a full sha, or a masked git failure.
    pub fn diff_name_status(
        &self,
        dir: &Path,
        before: &str,
        after: &str,
    ) -> Result<Vec<String>, String> {
        if !is_full_sha(before) || !is_full_sha(after) {
            return Err(contract::patch_text("커밋 정보가 올바르지 않습니다").to_string());
        }
        let out = self.git(dir, &["diff", "--name-status", before, after])?;
        Ok(out
            .lines()
            .filter(|l| !is_blank(l))
            .map(str::to_string)
            .collect())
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
        let cut = self.masked_cut(why, 300);
        match exit_code {
            Some(code) => format!("원격 브랜치 끝을 읽지 못함: {branch} (exit={code}) {cut}"),
            None => format!("원격 브랜치 끝을 읽지 못함: {branch} ({cut})"),
        }
    }

    /// Java `GitRemotes.maskAndCut`: the configured tokens themselves, URL credentials and bare
    /// tokens are hidden, then the trimmed text is cut to `limit` UTF-16 units (`…` after a cut).
    fn masked_cut(&self, why: &str, limit: usize) -> String {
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
            if units > limit {
                cut.push('…');
                break;
            }
            cut.push(ch);
        }
        cut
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
