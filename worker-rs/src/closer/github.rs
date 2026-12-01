//! GitHub closer through the `gh` CLI, ported statement by statement from Java `GitHubPrCloser`
//! (same `gh` invocations in the same order, same waits, same refusal texts; pinned by
//! `contract/cases/gh-commands.json`):
//!
//! - `gh pr view <n> --repo <path> --json state,isDraft,headRefOid,mergeStateStatus,mergeCommit`
//! - `gh pr ready <n> --repo <path>` releases a draft (and `--undo` restores it on refusal)
//! - `gh pr merge <n> --repo <path> --<method> --match-head-commit <sha>` pinned to the head sha
//! - `gh api -X DELETE repos/<path>/git/refs/heads/<branch>` only `Reference does not exist`
//!   means already gone
//! - `gh pr list --base <branch> --state open --json number --limit 100`, then
//!   `gh pr edit <n> --base <new target>` before a delete
//!
//! `gh` exits 0 for a merge that was only queued or scheduled, so after the merge the closer
//! polls `pr view` (2 s, at most 5 times) until the state is `MERGED`.
//!
//! The token only goes into the `GH_TOKEN` environment variable of the `gh` child (Java: set
//! from `GITHUB_PAT` when present, otherwise the parent's environment is inherited as is), never
//! into an argument. Every message masks URL credentials, bare tokens and the configured token
//! itself before a `gh` output is cut to 300 UTF-16 units (rulings F6/F7/F10).
//!
//! Like Java (stderr merged into stdout), failure messages show both streams; a successful
//! `gh` output is read as JSON from stdout only, so a stderr notice cannot break the parse.

use std::fmt;
use std::path::PathBuf;
use std::process::Command;
use std::time::Duration;

use serde_json::Value;

use super::gitlab::{
    boolean, cut_utf16, elements, is_blank, java_equals_ignore_case, read_tree, text, text_of,
};
use super::{CloseError, Closer, conflict_refused, head_mismatch_hint};
use crate::contract::close_text;
use crate::log;
use crate::mask::mask_note;
use crate::parser::java_is_whitespace;
use crate::proc;
use crate::repo::{Host, RepoRef};

/// Java `GH_TIMEOUT_SECONDS`.
const GH_TIMEOUT: Duration = Duration::from_secs(120);
const MERGE_POLL_ATTEMPTS: usize = 5;
const MERGE_POLL: Duration = Duration::from_millis(2000);
const VIEW_FIELDS: &str = "state,isDraft,headRefOid,mergeStateStatus,mergeCommit";
const SNIPPET_MAX_UTF16: usize = 300;
/// A configured token shorter than this is not replaced literally (it would hide ordinary words).
const TOKEN_LITERAL_MIN_UTF16: usize = 8;

pub struct GitHubCloser {
    gh_path: PathBuf,
    pat: Option<String>,
    sleeper: Box<dyn Fn(Duration)>,
    timeout: Duration,
    env: Vec<(String, String)>,
}

// Hand-written: the token never goes into debug output.
impl fmt::Debug for GitHubCloser {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("GitHubCloser")
            .field("gh_path", &self.gh_path)
            .field("token_set", &self.pat.is_some())
            .finish_non_exhaustive()
    }
}

/// What one `gh` run printed: `output` is stdout then stderr (Java's merged stream).
struct Gh {
    exit_code: i32,
    stdout: String,
    output: String,
}

impl GitHubCloser {
    /// `gh_path` is `gh` resolved from PATH in the worker; `pat` is `GITHUB_PAT`
    /// (`CloseConfig.github_pat`); `sleeper` waits between polls (`std::thread::sleep` in the
    /// worker, a recorder in tests).
    pub fn new(gh_path: PathBuf, pat: Option<String>, sleeper: Box<dyn Fn(Duration)>) -> Self {
        GitHubCloser {
            gh_path,
            pat,
            sleeper,
            timeout: GH_TIMEOUT,
            env: Vec::new(),
        }
    }

    /// Extra environment for the `gh` child (tests point the fake at its script).
    pub fn with_env(mut self, env: Vec<(String, String)>) -> Self {
        self.env = env;
        self
    }

    /// Per-call time limit (tests; production keeps Java's 120 s).
    pub fn with_timeout(mut self, timeout: Duration) -> Self {
        self.timeout = timeout;
        self
    }

    // ---- masking ----

    /// The configured token literally, then URL credentials and bare tokens.
    fn scrub(&self, text: &str) -> String {
        match self.pat.as_deref() {
            Some(t) if t.encode_utf16().count() >= TOKEN_LITERAL_MIN_UTF16 && text.contains(t) => {
                mask_note(&text.replace(t, "***"))
            }
            _ => mask_note(text),
        }
    }

    fn scrub_err(&self, e: CloseError) -> CloseError {
        match e {
            CloseError::Refused(m) => CloseError::Refused(self.scrub(&m)),
            CloseError::Other(m) => CloseError::Other(self.scrub(&m)),
        }
    }

    /// Java `snippet`: stripped, masked, then cut to 300 UTF-16 units plus `…`.
    fn snippet(&self, out: &str) -> String {
        let masked = self.scrub(out.trim_matches(java_is_whitespace));
        match cut_utf16(&masked, SNIPPET_MAX_UTF16) {
            Some(head) => format!("{head}{}", close_text("…")),
            None => masked,
        }
    }

    // ---- gh ----

    fn gh(&self, args: &[&str]) -> Result<Gh, CloseError> {
        let mut cmd = Command::new(&self.gh_path);
        cmd.args(args);
        for (k, v) in &self.env {
            cmd.env(k, v);
        }
        if let Some(pat) = self.pat.as_deref().filter(|p| !is_blank(p)) {
            cmd.env("GH_TOKEN", pat);
        }
        let out = proc::run(&mut cmd, None, self.timeout)
            .map_err(|e| CloseError::Other(self.scrub(&format!("gh failed to start: {e}"))))?;
        if out.timed_out {
            return Err(CloseError::Other(self.scrub(&format!(
                "process timeout ({}s): gh {}",
                self.timeout.as_secs(),
                args.join(" ")
            ))));
        }
        let output = format!("{}{}", out.stdout, out.stderr);
        Ok(Gh {
            exit_code: out.exit_code,
            stdout: out.stdout,
            output,
        })
    }

    /// `gh pr view`: the parsed JSON. Non-zero exit is `gh pr view 실패: …`.
    fn view(&self, repo: &str, n: &str) -> Result<Value, CloseError> {
        let r = self.gh(&["pr", "view", n, "--repo", repo, "--json", VIEW_FIELDS])?;
        if r.exit_code != 0 {
            return Err(CloseError::Other(format!(
                "{}{}",
                close_text("gh pr view 실패: "),
                self.snippet(&r.output)
            )));
        }
        read_tree(&r.stdout)
    }

    // ---- merge ----

    fn merge_inner(
        &self,
        r: &RepoRef,
        number: i32,
        head_sha: &str,
        method: &str,
    ) -> Result<Option<String>, CloseError> {
        if !matches!(method, "merge" | "squash" | "rebase") {
            return Err(CloseError::Other(
                "method must be one of: merge, squash, rebase".to_string(),
            ));
        }
        let n = number.to_string();
        let repo = r.path.as_str();
        let pr = self.view(repo, &n)?;
        match text(&pr, "state").as_str() {
            "MERGED" => {
                log::info(&format!("PR #{number} 이미 병합됨 — 성공 처리"));
                return Ok(merge_oid(&pr));
            }
            "CLOSED" => {
                return Err(CloseError::Refused(format!(
                    "{}{number}{}",
                    close_text("PR #"),
                    close_text(
                        "이 병합 없이 닫혀 있습니다 — 다시 열거나 직접 처리한 뒤 재시도하세요"
                    )
                )));
            }
            _ => {}
        }
        let head = text(&pr, "headRefOid");
        if !java_equals_ignore_case(&head, head_sha) {
            return Err(CloseError::Refused(format!(
                "{}{}{}{}{}{}",
                close_text("head 불일치: 확인한 커밋 "),
                short_sha(head_sha),
                close_text(" 이후 브랜치가 "),
                short_sha(&head),
                close_text("(으)로 바뀌었습니다"),
                head_mismatch_hint()
            )));
        }
        let merge_state = text(&pr, "mergeStateStatus");
        if merge_state == "DIRTY" {
            return Err(CloseError::Refused(conflict_refused().to_string()));
        }
        let was_draft = boolean(&pr, "isDraft");
        if was_draft {
            let ready = self.gh(&["pr", "ready", &n, "--repo", repo])?;
            if ready.exit_code != 0 {
                return Err(CloseError::Other(format!(
                    "{}{}",
                    close_text("draft 해제 실패: "),
                    self.snippet(&ready.output)
                )));
            }
        }
        let flag = format!("--{method}");
        let merged = self.gh(&[
            "pr",
            "merge",
            &n,
            "--repo",
            repo,
            &flag,
            "--match-head-commit",
            head_sha,
        ]);
        match merged {
            Err(e) => {
                // an unexpected failure: restore the draft, but the error stays the cause
                if was_draft {
                    self.undo_ready(repo, &n);
                }
                return Err(e);
            }
            Ok(m) if m.exit_code != 0 => {
                let undo = if was_draft {
                    self.undo_ready(repo, &n)
                } else {
                    String::new()
                };
                return Err(CloseError::Refused(format!(
                    "{}{undo}",
                    self.classify(&merge_state, &m.output)
                )));
            }
            Ok(_) => {}
        }
        self.await_merged(repo, &n)
    }

    /// `gh` exits 0 for a queued or auto-merge-scheduled merge: poll until `MERGED`. If it never
    /// is, refuse without restoring the draft (the merge request was accepted).
    fn await_merged(&self, repo: &str, n: &str) -> Result<Option<String>, CloseError> {
        let mut pr = self.view(repo, n)?;
        let mut i = 0;
        while text(&pr, "state") != "MERGED" {
            if i >= MERGE_POLL_ATTEMPTS {
                log::warn(&format!(
                    "PR #{n} 병합 수락 후 {MERGE_POLL_ATTEMPTS}회 확인에도 MERGED가 아님(state={})",
                    text(&pr, "state")
                ));
                return Err(CloseError::Refused(
                    close_text("병합 대기열/진행 중 — 병합이 끝난 뒤 재시도하세요").to_string(),
                ));
            }
            (self.sleeper)(MERGE_POLL);
            pr = self.view(repo, n)?;
            i += 1;
        }
        Ok(merge_oid(&pr))
    }

    /// Java `undoReady`: the suffix to append to the refusal; a failure only costs a warning.
    fn undo_ready(&self, repo: &str, n: &str) -> String {
        let failed = close_text(" (draft 원복 실패 — 수동으로 draft 전환 필요)").to_string();
        match self.gh(&["pr", "ready", n, "--repo", repo, "--undo"]) {
            Ok(r) if r.exit_code == 0 => String::new(),
            Ok(r) => {
                log::warn(&format!(
                    "draft 원복 실패: PR #{n} {}",
                    self.scrub(&r.output)
                ));
                failed
            }
            Err(e) => {
                log::warn(&format!("draft 원복 실패: PR #{n} {e}"));
                failed
            }
        }
    }

    /// Java `classify`: what the refusal says, from the merge state and `gh`'s output.
    fn classify(&self, merge_state: &str, out: &str) -> String {
        let o = out.to_lowercase();
        let kind = if o.contains("head branch was modified") || o.contains("head commit") {
            close_text("head 불일치")
        } else if merge_state == "BEHIND" || o.contains("not up to date") {
            close_text("base보다 뒤처짐 — 브랜치 업데이트 필요")
        } else if merge_state == "BLOCKED" || o.contains("status check") || o.contains("checks") {
            close_text("CI 대기 중·실패 또는 필수 리뷰 미충족")
        } else if o.contains("permission") || o.contains("protected") {
            close_text("권한·보호 규칙")
        } else {
            close_text("병합 거부")
        };
        format!("{kind}{}{}", close_text(": "), self.snippet(out))
    }
}

impl Closer for GitHubCloser {
    fn supports(&self, r: &RepoRef) -> bool {
        r.host != Host::Gitlab
    }

    fn merge(
        &self,
        r: &RepoRef,
        pr: i32,
        head_sha: &str,
        method: &str,
    ) -> Result<Option<String>, CloseError> {
        self.merge_inner(r, pr, head_sha, method)
            .map_err(|e| self.scrub_err(e))
    }

    fn delete_branch(&self, r: &RepoRef, branch: &str) -> Result<(), CloseError> {
        let endpoint = format!("repos/{}/git/refs/heads/{branch}", r.path);
        let res = self
            .gh(&["api", "-X", "DELETE", &endpoint])
            .map_err(|e| self.scrub_err(e))?;
        if res.exit_code == 0 {
            return Ok(());
        }
        if res.output.contains("Reference does not exist") {
            log::info(&format!("브랜치 이미 없음: {branch}"));
            return Ok(());
        }
        Err(self.scrub_err(CloseError::Other(format!(
            "{}{}",
            close_text("브랜치 삭제 실패: "),
            self.snippet(&res.output)
        ))))
    }

    fn retarget_dependents(
        &self,
        r: &RepoRef,
        branch: &str,
        new_target: &str,
    ) -> Result<Vec<String>, CloseError> {
        self.retarget_inner(r, branch, new_target)
            .map_err(|e| self.scrub_err(e))
    }
}

impl GitHubCloser {
    fn retarget_inner(
        &self,
        r: &RepoRef,
        branch: &str,
        new_target: &str,
    ) -> Result<Vec<String>, CloseError> {
        let repo = r.path.as_str();
        let listed = self.gh(&[
            "pr", "list", "--repo", repo, "--base", branch, "--state", "open", "--json", "number",
            "--limit", "100",
        ])?;
        if listed.exit_code != 0 {
            return Err(CloseError::Other(format!(
                "{}{branch}{}{}",
                close_text("base가 "),
                close_text("인 PR 조회 실패: "),
                self.snippet(&listed.output)
            )));
        }
        let tree = read_tree(&listed.stdout)?;
        let mut moved = Vec::new();
        for p in elements(&tree) {
            let n = text(p, "number");
            let edited = self.gh(&["pr", "edit", &n, "--repo", repo, "--base", new_target])?;
            if edited.exit_code != 0 {
                return Err(CloseError::Other(format!(
                    "{}{n}{}{}",
                    close_text("PR #"),
                    close_text(" base 변경 실패: "),
                    self.snippet(&edited.output)
                )));
            }
            log::info(&format!("PR #{n} base 변경: {branch} → {new_target}"));
            moved.push(format!("#{n}"));
        }
        Ok(moved)
    }
}

/// `mergeCommit.oid`; blank counts as none.
fn merge_oid(pr: &Value) -> Option<String> {
    text_of(pr.get("mergeCommit").and_then(|m| m.get("oid"))).filter(|oid| !is_blank(oid))
}

/// Java `shortSha` (GitHub flavour): `?` only for a missing sha, else the first 7 UTF-16 units.
fn short_sha(sha: &str) -> &str {
    cut_utf16(sha, 7).unwrap_or(sha)
}
