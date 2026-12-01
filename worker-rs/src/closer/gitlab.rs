//! GitLab REST closer, ported statement by statement from Java `GitLabMrCloser` (same requests in
//! the same order, same waits, same refusal texts; pinned by `contract/cases/gitlab-*.json`):
//!
//! - `GET    …/merge_requests/:iid` state, draft, sha, `detailed_merge_status`
//! - `PUT    …/merge_requests/:iid` title without its `Draft:` prefix (= release the draft), restored on refusal
//! - `PUT    …/merge_requests/:iid/merge` pinned sha, `squash` for the squash method (rebase is sent like merge)
//! - `DELETE …/repository/branches/:branch` only a 404 `Branch Not Found` means already gone
//! - `GET    …/merge_requests?state=opened&target_branch=` before a delete, then `PUT target_branch`
//! - `GET    …/repository/branches/:branch` whether a conflicting MR's target was deleted
//!
//! Mergeability wait: right after another MR lands on the same target, GitLab recomputes
//! mergeability and a merge `PUT` fails with 422 meanwhile, so the closer waits (2 s, at most 10
//! times) while `detailed_merge_status` is `checking`/`unchecked`/`preparing`, or, only while it
//! is hidden by a draft (`draft_status` or blank), while the legacy `merge_status` is still
//! computing; after releasing a draft it waits once more. `has_conflicts` is trusted only after.
//!
//! The token only goes into the `PRIVATE-TOKEN` header. Every message masks URL credentials, bare
//! tokens and the configured token itself before a server body is cut to 300 UTF-16 units
//! (rulings F6/F7; Java masks URL credentials only).

use std::fmt;
use std::sync::OnceLock;
use std::time::Duration;

use regex::Regex;
use serde::Serialize;
use serde_json::Value;
use ureq::tls::{RootCerts, TlsConfig, TlsProvider};

use super::{CloseError, Closer, conflict_refused, head_mismatch_hint};
use crate::contract::close_text;
use crate::log;
use crate::mask::mask_note;
use crate::parser::java_is_whitespace;
use crate::repo::{Host, RepoRef};

const CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
/// Per request, like Java's `HttpRequest.timeout(30 s)`.
const REQUEST_TIMEOUT: Duration = Duration::from_secs(30);
const MAX_BODY_BYTES: u64 = 16 * 1024 * 1024;
const TOKEN_HEADER: &str = "PRIVATE-TOKEN";

/// Polls after a merge `PUT` that was accepted but is not merged yet.
const MERGE_POLL_ATTEMPTS: usize = 5;
const MERGE_POLL: Duration = Duration::from_millis(2000);
/// Mergeability wait before the merge `PUT` (Java `MERGEABILITY_POLL_*`).
const MERGEABILITY_POLL_ATTEMPTS: usize = 10;
const MERGEABILITY_POLL: Duration = Duration::from_millis(2000);
/// `detailed_merge_status` values meaning GitLab is still computing.
const COMPUTING: [&str; 3] = ["checking", "unchecked", "preparing"];
/// Legacy `merge_status` values meaning the same; looked at only while a draft hides the
/// detailed status.
const LEGACY_COMPUTING: [&str; 3] = ["unchecked", "checking", "cannot_be_merged_recheck"];

/// Server bodies in messages are cut to this many UTF-16 units (after masking).
const SNIPPET_MAX_UTF16: usize = 300;
/// A configured token shorter than this is not replaced literally (it would hide ordinary words).
const TOKEN_LITERAL_MIN_UTF16: usize = 8;

/// Java `^\s*(\[draft]|\(draft\)|draft:|wip:)\s*`, `CASE_INSENSITIVE`: both ASCII-only in Java.
fn draft_prefix() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"^[ \t\n\x0B\x0C\r]*(?i-u:\[draft\]|\(draft\)|draft:|wip:)[ \t\n\x0B\x0C\r]*")
            .expect("valid draft prefix regex")
    })
}

pub struct GitLabCloser {
    agent: ureq::Agent,
    token: Option<String>,
    sleeper: Box<dyn Fn(Duration)>,
}

// Hand-written: the token never goes into debug output.
impl fmt::Debug for GitLabCloser {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("GitLabCloser")
            .field("token_set", &self.token.is_some())
            .finish_non_exhaustive()
    }
}

/// Status and body (lossy UTF-8, like Java's `BodyHandlers.ofString`) of one response.
struct Reply {
    status: u16,
    body: String,
}

#[derive(Serialize)]
struct TitleBody<'a> {
    title: &'a str,
}

/// Field order is Java's `LinkedHashMap` order.
#[derive(Serialize)]
struct MergeBody<'a> {
    sha: &'a str,
    should_remove_source_branch: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    squash: Option<bool>,
}

#[derive(Serialize)]
struct TargetBody<'a> {
    target_branch: &'a str,
}

impl GitLabCloser {
    /// `token` is `GITLAB_TOKEN` (`CloseConfig.gitlab_token`); `sleeper` waits between polls
    /// (`std::thread::sleep` in the worker, a recorder in tests).
    pub fn new(token: Option<String>, sleeper: Box<dyn Fn(Duration)>) -> GitLabCloser {
        // Same agent as the phase-2 Cloudflare client: redirects are never followed (the token
        // must not travel to another host; a 3xx is a status like any other, as with Java's
        // HttpClient), env proxies are ignored, https uses the OS certificate store.
        let config = ureq::Agent::config_builder()
            .http_status_as_error(false)
            .max_redirects(0)
            .proxy(None)
            .timeout_connect(Some(CONNECT_TIMEOUT))
            .timeout_global(Some(REQUEST_TIMEOUT))
            .tls_config(
                TlsConfig::builder()
                    .provider(TlsProvider::NativeTls)
                    .root_certs(RootCerts::PlatformVerifier)
                    .build(),
            )
            .build();
        GitLabCloser {
            agent: config.into(),
            token,
            sleeper,
        }
    }

    // ---- masking ----

    /// The configured token literally, then URL credentials and bare tokens.
    fn scrub(&self, text: &str) -> String {
        match self.token.as_deref() {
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
    fn snippet(&self, body: &str) -> String {
        let masked = self.scrub(body.trim_matches(java_is_whitespace));
        match cut_utf16(&masked, SNIPPET_MAX_UTF16) {
            Some(head) => format!("{head}{}", close_text("…")),
            None => masked,
        }
    }

    // ---- HTTP ----

    /// Java `requireToken`: no requests without a token.
    fn require_token(&self) -> Result<(), CloseError> {
        match self.token.as_deref() {
            Some(t) if !is_blank(t) => Ok(()),
            _ => Err(CloseError::Other(
                close_text("GITLAB_TOKEN 미설정 — GitLab MR을 다룰 수 없습니다").to_string(),
            )),
        }
    }

    /// Callers have passed [`Self::require_token`].
    fn token(&self) -> &str {
        self.token.as_deref().unwrap_or_default()
    }

    fn read(
        &self,
        sent: Result<ureq::http::Response<ureq::Body>, ureq::Error>,
    ) -> Result<Reply, CloseError> {
        let mut resp = sent.map_err(|e| CloseError::Other(self.scrub(&e.to_string())))?;
        let status = resp.status().as_u16();
        let bytes = resp
            .body_mut()
            .with_config()
            .limit(MAX_BODY_BYTES)
            .read_to_vec()
            .map_err(|e| CloseError::Other(self.scrub(&e.to_string())))?;
        Ok(Reply {
            status,
            body: String::from_utf8_lossy(&bytes).into_owned(),
        })
    }

    fn get(&self, url: &str) -> Result<Reply, CloseError> {
        self.read(
            self.agent
                .get(url)
                .header(TOKEN_HEADER, self.token())
                .call(),
        )
    }

    fn delete(&self, url: &str) -> Result<Reply, CloseError> {
        self.read(
            self.agent
                .delete(url)
                .header(TOKEN_HEADER, self.token())
                .call(),
        )
    }

    fn put(&self, url: &str, body: &impl Serialize) -> Result<Reply, CloseError> {
        let json = serde_json::to_string(body).map_err(|e| CloseError::Other(e.to_string()))?;
        self.read(
            self.agent
                .put(url)
                .header(TOKEN_HEADER, self.token())
                .header("Content-Type", "application/json")
                .send(json),
        )
    }

    /// Java `getJson`: a non-200 read is an error with the (masked, cut) body.
    fn get_json(&self, url: &str) -> Result<Value, CloseError> {
        let res = self.get(url)?;
        if res.status != 200 {
            return Err(CloseError::Other(format!(
                "{}{}{}{}",
                close_text("GitLab MR 조회 실패("),
                res.status,
                close_text("): "),
                self.snippet(&res.body)
            )));
        }
        read_tree(&res.body)
    }

    /// `<api base>/api/v4/projects/<form-encoded path>`.
    fn project_url(&self, r: &RepoRef) -> Result<String, CloseError> {
        let base = r.api_base().ok_or_else(|| {
            CloseError::Other(format!(
                "gitUrl에서 호스트를 찾을 수 없습니다: {}",
                r.git_url
            ))
        })?;
        Ok(format!("{base}/api/v4/projects/{}", form_encode(&r.path)))
    }

    // ---- merge ----

    fn merge_inner(
        &self,
        r: &RepoRef,
        iid: i32,
        head_sha: &str,
        method: &str,
    ) -> Result<Option<String>, CloseError> {
        if !matches!(method, "merge" | "squash" | "rebase") {
            return Err(CloseError::Other(
                "method must be one of: merge, squash, rebase".to_string(),
            ));
        }
        self.require_token()?;
        let base = format!("{}/merge_requests/{iid}", self.project_url(r)?);
        let mr = self.get_json(&base)?;
        if is_merged(&mr) {
            log::info(&format!("MR !{iid} 이미 병합됨 — 성공 처리"));
            return Ok(commit_of(&mr));
        }
        require_open_and_pinned(&mr, iid, head_sha)?;
        // has_conflicts is not reliable before the computation ends: wait first (a draft's
        // title is still untouched here).
        let mr = self.await_mergeability(&base, mr)?;
        // It may have been merged or pushed to meanwhile: the same checks again.
        if is_merged(&mr) {
            log::info(&format!("MR !{iid} 대기 중 병합됨 — 성공 처리"));
            return Ok(commit_of(&mr));
        }
        require_open_and_pinned(&mr, iid, head_sha)?;
        if let Some(conflict) = self.conflict_of(r, &mr) {
            return Err(CloseError::Refused(conflict));
        }
        let title = text(&mr, "title");
        let was_draft = boolean(&mr, "draft") || boolean(&mr, "work_in_progress");
        if was_draft {
            let released = draft_prefix().replace(&title, "");
            let u = match self.put(&base, &TitleBody { title: &released }) {
                Ok(u) => u,
                Err(e) => {
                    // The request may have gone through: restoring is idempotent, so always try.
                    self.restore_title(&base, &title);
                    return Err(e);
                }
            };
            if u.status != 200 {
                return Err(CloseError::Other(format!(
                    "{}{}{}{}",
                    close_text("draft 해제 실패("),
                    u.status,
                    close_text("): "),
                    self.snippet(&u.body)
                )));
            }
            let undrafted = read_tree(&u.body)?;
            if boolean(&undrafted, "draft") {
                return Err(CloseError::Refused(
                    close_text("draft 해제 실패 — 제목의 Draft 접두어를 확인하세요").to_string(),
                ));
            }
            // Released, the detailed status may now show a computation: wait once more. Any
            // refusal from here on must restore the title first.
            let (settled, refused) = match self.settle_released(r, &base, undrafted, iid, head_sha)
            {
                Ok(done) => done,
                Err(CloseError::Refused(m)) => {
                    let undo = self.restore_title(&base, &title);
                    return Err(CloseError::Refused(format!("{m}{undo}")));
                }
                Err(e) => {
                    self.restore_title(&base, &title);
                    return Err(e);
                }
            };
            if is_merged(&settled) {
                log::info(&format!("MR !{iid} 해제 뒤 대기 중 병합됨 — 성공 처리"));
                return Ok(commit_of(&settled));
            }
            if let Some(m) = refused {
                let undo = self.restore_title(&base, &title);
                return Err(CloseError::Refused(format!("{m}{undo}")));
            }
        }
        let payload = MergeBody {
            sha: head_sha,
            should_remove_source_branch: false,
            squash: (method == "squash").then_some(true),
        };

        // From here the draft is released: every path but success restores the title.
        let res = match self.put(&format!("{base}/merge"), &payload) {
            Ok(res) => res,
            Err(e) => {
                if was_draft {
                    self.restore_title(&base, &title);
                }
                return Err(e);
            }
        };
        if res.status == 200 {
            let body = read_tree(&res.body)?;
            if is_merged(&body) {
                return Ok(commit_of(&body));
            }
            // Accepted but still merging: the title stays released.
            return self.await_merged(&base, iid);
        }

        // The reason is read while the draft is still released (a draft would hide it as
        // draft_status), so before restoring.
        let reason = if res.status == 409 {
            close_text("head 불일치: 병합 요청 직전 브랜치가 바뀌었습니다 (HTTP 409)").to_string()
        } else {
            let detailed = match self.get_json(&base) {
                Ok(mr) => text(&mr, "detailed_merge_status"),
                Err(e) => {
                    log::warn(&format!("병합 거부 사유 조회 실패: {e}"));
                    String::new()
                }
            };
            format!(
                "{}{}{}{}",
                classify(&detailed),
                close_text(" (HTTP "),
                res.status,
                close_text(")")
            )
        };
        let undo = if was_draft {
            self.restore_title(&base, &title)
        } else {
            ""
        };
        Err(CloseError::Refused(format!("{reason}{undo}")))
    }

    /// After releasing a draft: wait again, check state and pin unless merged meanwhile, and
    /// look for a conflict (Java computes it even for a merged MR).
    fn settle_released(
        &self,
        r: &RepoRef,
        base: &str,
        undrafted: Value,
        iid: i32,
        head_sha: &str,
    ) -> Result<(Value, Option<String>), CloseError> {
        let settled = self.await_mergeability(base, undrafted)?;
        if !is_merged(&settled) {
            require_open_and_pinned(&settled, iid, head_sha)?;
        }
        let refused = self.conflict_of(r, &settled);
        Ok((settled, refused))
    }

    /// Waits 2 s at a time, at most 10 times, while GitLab is still computing mergeability.
    fn await_mergeability(&self, base: &str, mut mr: Value) -> Result<Value, CloseError> {
        let mut polls = 0;
        while polls < MERGEABILITY_POLL_ATTEMPTS && is_computing(&mr) {
            (self.sleeper)(MERGEABILITY_POLL);
            mr = self.get_json(base)?;
            polls += 1;
        }
        if is_computing(&mr) {
            return Err(CloseError::Refused(
                close_text("병합 가능 여부 확인 중 — 잠시 뒤 재시도하세요").to_string(),
            ));
        }
        Ok(mr)
    }

    /// A merge `PUT` answered 200 can still be finishing asynchronously: poll until merged.
    fn await_merged(&self, base: &str, iid: i32) -> Result<Option<String>, CloseError> {
        for _ in 0..MERGE_POLL_ATTEMPTS {
            (self.sleeper)(MERGE_POLL);
            let mr = self.get_json(base)?;
            if is_merged(&mr) {
                return Ok(commit_of(&mr));
            }
        }
        log::warn(&format!(
            "MR !{iid} 병합 수락 후 {MERGE_POLL_ATTEMPTS}회 확인에도 merged가 아님"
        ));
        Err(CloseError::Refused(
            close_text("병합 진행 중 — 잠시 뒤 재시도하세요").to_string(),
        ))
    }

    /// The refusal for a computed MR that has conflicts, if it has. GitLab also shows an MR
    /// whose target branch was deleted as conflicting: that gets its own reason.
    fn conflict_of(&self, r: &RepoRef, mr: &Value) -> Option<String> {
        if !boolean(mr, "has_conflicts") {
            return None;
        }
        let target = text(mr, "target_branch");
        if !is_blank(&target) && self.branch_missing(r, &target) {
            return Some(format!(
                "{}{target}{}",
                close_text("target 브랜치 없음: "),
                close_text("이(가) 삭제됐습니다 — MR의 target 브랜치를 바꾼 뒤 재시도하세요")
            ));
        }
        Some(conflict_refused().to_string())
    }

    /// True only when GitLab says the branch does not exist; a failed lookup is "don't know".
    fn branch_missing(&self, r: &RepoRef, branch: &str) -> bool {
        let found = self.project_url(r).and_then(|project| {
            self.get(&format!(
                "{project}/repository/branches/{}",
                form_encode(branch)
            ))
        });
        match found {
            Ok(res) => res.status == 404 && res.body.contains("Branch Not Found"),
            Err(e) => {
                log::warn(&format!("target 브랜치 확인 실패: {e}"));
                false
            }
        }
    }

    /// Puts the original (draft) title back. `""` when that worked, else the manual-action note
    /// appended to the refusal.
    fn restore_title(&self, base: &str, original: &str) -> &'static str {
        let undo_failed = close_text(" (draft 원복 실패 — 수동으로 draft 전환 필요)");
        match self.put(base, &TitleBody { title: original }) {
            Ok(res) if res.status == 200 => "",
            Ok(res) => {
                log::warn(&format!(
                    "draft 제목 원복 실패({}): {}",
                    res.status,
                    self.snippet(&res.body)
                ));
                undo_failed
            }
            Err(e) => {
                log::warn(&format!("draft 제목 원복 실패: {e}"));
                undo_failed
            }
        }
    }

    // ---- branch delete and retarget ----

    fn delete_branch_inner(&self, r: &RepoRef, branch: &str) -> Result<(), CloseError> {
        self.require_token()?;
        let url = format!(
            "{}/repository/branches/{}",
            self.project_url(r)?,
            form_encode(branch)
        );
        let res = self.delete(&url)?;
        let s = res.status;
        if s == 204 || s == 200 {
            return Ok(());
        }
        // A 404 also comes for a wrong project or path: only this message means already gone.
        if s == 404 && res.body.contains("Branch Not Found") {
            log::info(&format!("브랜치 이미 없음: {branch}"));
            return Ok(());
        }
        if s == 401 || s == 403 {
            return Err(CloseError::Other(format!(
                "{}{s}{}",
                close_text("GitLab 인증 실패("),
                close_text(") — 토큰 scope(api) 확인")
            )));
        }
        Err(CloseError::Other(format!(
            "{}{s}{}{}",
            close_text("브랜치 삭제 실패("),
            close_text("): "),
            self.snippet(&res.body)
        )))
    }

    fn retarget_inner(
        &self,
        r: &RepoRef,
        branch: &str,
        new_target: &str,
    ) -> Result<Vec<String>, CloseError> {
        self.require_token()?;
        let project = self.project_url(r)?;
        let res = self.get(&format!(
            "{project}/merge_requests?state=opened&per_page=100&target_branch={}",
            form_encode(branch)
        ))?;
        if res.status != 200 {
            return Err(CloseError::Other(format!(
                "{}{branch}{}{}{}{}",
                close_text("target이 "),
                close_text("인 MR 조회 실패("),
                res.status,
                close_text("): "),
                self.snippet(&res.body)
            )));
        }
        let listed = read_tree(&res.body)?;
        let mut moved = Vec::new();
        for m in elements(&listed) {
            let iid = int(m, "iid");
            let u = self.put(
                &format!("{project}/merge_requests/{iid}"),
                &TargetBody {
                    target_branch: new_target,
                },
            )?;
            if u.status != 200 {
                return Err(CloseError::Other(format!(
                    "{}{iid}{}{}{}{}",
                    close_text("MR !"),
                    close_text(" target 변경 실패("),
                    u.status,
                    close_text("): "),
                    self.snippet(&u.body)
                )));
            }
            log::info(&self.scrub(&format!("MR !{iid} target 변경: {branch} → {new_target}")));
            moved.push(format!("!{iid}"));
        }
        Ok(moved)
    }
}

impl Closer for GitLabCloser {
    fn supports(&self, r: &RepoRef) -> bool {
        r.host == Host::Gitlab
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
        self.delete_branch_inner(r, branch)
            .map_err(|e| self.scrub_err(e))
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

// ---- merge request state ----

fn is_merged(mr: &Value) -> bool {
    text(mr, "state") == "merged"
}

/// Refuses an MR closed without merge, or whose sha is not the checked one (case-insensitive).
fn require_open_and_pinned(mr: &Value, iid: i32, head_sha: &str) -> Result<(), CloseError> {
    let state = text(mr, "state");
    if state != "opened" {
        return Err(CloseError::Refused(format!(
            "{}{iid}{}{state}{}",
            close_text("MR !"),
            close_text("이 병합 없이 닫혀 있습니다("),
            close_text(") — 다시 열거나 직접 처리한 뒤 재시도하세요")
        )));
    }
    let sha = text(mr, "sha");
    if !java_equals_ignore_case(&sha, head_sha) {
        return Err(CloseError::Refused(format!(
            "{}{}{}{}{}{}",
            close_text("head 불일치: 확인한 커밋 "),
            short_sha(head_sha),
            close_text(" 이후 브랜치가 "),
            short_sha(&sha),
            close_text("(으)로 바뀌었습니다"),
            head_mismatch_hint()
        )));
    }
    Ok(())
}

/// Still computing: `detailed_merge_status` says so, or a draft hides it (`draft_status` or
/// blank) and the legacy `merge_status` says so. A settled detailed status wins over a lagging
/// legacy one.
fn is_computing(mr: &Value) -> bool {
    let detailed = text(mr, "detailed_merge_status");
    if COMPUTING.contains(&detailed.as_str()) {
        return true;
    }
    let hidden_by_draft = is_blank(&detailed) || detailed == "draft_status";
    hidden_by_draft && LEGACY_COMPUTING.contains(&text(mr, "merge_status").as_str())
}

/// The reason for a refused merge `PUT`, from the MR's `detailed_merge_status`.
fn classify(detailed: &str) -> String {
    if COMPUTING.contains(&detailed) {
        return close_text("병합 가능 여부 확인 중").to_string();
    }
    let reason = match detailed {
        "ci_still_running" => close_text("CI 대기 중"),
        "ci_must_pass" => close_text("CI 실패 또는 미통과"),
        "conflict" | "broken_status" => {
            close_text("충돌 — 작업 상세의 '기준 브랜치 반영'으로 해결하세요")
        }
        "need_rebase" => {
            close_text("리베이스 필요 — 작업 상세의 '기준 브랜치 반영'으로 해결하세요")
        }
        "not_approved" => close_text("승인 필요"),
        "discussions_not_resolved" => close_text("미해결 토론"),
        _ => {
            let shown = if is_blank(detailed) {
                close_text("사유 미상")
            } else {
                detailed
            };
            return format!("{}{shown}{}", close_text("병합 거부("), close_text(")"));
        }
    };
    reason.to_string()
}

/// The merge (or squash) commit sha; blank and the text `null` count as none.
fn commit_of(mr: &Value) -> Option<String> {
    ["merge_commit_sha", "squash_commit_sha"]
        .iter()
        .filter_map(|f| text_of(mr.get(*f)))
        .find(|v| !is_blank(v) && v != "null")
}

// ---- Jackson `JsonNode` reading rules ----

/// Java `ObjectMapper.readTree`: no content is a missing node (here `Null`, which has no
/// fields and no elements); only the first value is read.
pub(super) fn read_tree(body: &str) -> Result<Value, CloseError> {
    if body.trim_matches([' ', '\t', '\n', '\r']).is_empty() {
        return Ok(Value::Null);
    }
    serde_json::Deserializer::from_str(body)
        .into_iter::<Value>()
        .next()
        .unwrap_or(Ok(Value::Null))
        .map_err(|e| CloseError::Other(e.to_string()))
}

/// `asText` of a node: `None` for missing or null (the caller's default), `""` for containers.
pub(super) fn text_of(v: Option<&Value>) -> Option<String> {
    match v? {
        Value::Null => None,
        Value::String(s) => Some(s.clone()),
        Value::Bool(b) => Some(b.to_string()),
        Value::Number(n) => Some(n.to_string()),
        Value::Array(_) | Value::Object(_) => Some(String::new()),
    }
}

/// `node.path(field).asText("")`.
pub(super) fn text(node: &Value, field: &str) -> String {
    text_of(node.get(field)).unwrap_or_default()
}

/// `node.path(field).asBoolean(false)`: booleans, non-zero integers, the text `true`.
pub(super) fn boolean(node: &Value, field: &str) -> bool {
    match node.get(field) {
        Some(Value::Bool(b)) => *b,
        Some(Value::Number(n)) => n
            .as_i64()
            .map(|i| i != 0)
            .or_else(|| n.as_u64().map(|u| u != 0))
            .unwrap_or(false),
        Some(Value::String(s)) => s.trim_matches(|c: char| c <= ' ') == "true",
        _ => false,
    }
}

/// `node.path(field).asInt()`: 0 when missing, Java `(int)` casts for other numbers.
fn int(node: &Value, field: &str) -> i32 {
    match node.get(field) {
        Some(Value::Number(n)) => {
            if let Some(i) = n.as_i64() {
                i as i32
            } else if let Some(u) = n.as_u64() {
                u as i32
            } else {
                n.as_f64().map_or(0, |f| f as i32)
            }
        }
        Some(Value::Bool(b)) => i32::from(*b),
        Some(Value::String(s)) => {
            let s = s.trim_matches(|c: char| c <= ' ');
            s.parse::<i32>()
                .ok()
                .or_else(|| {
                    let digits = s.strip_prefix(['+', '-']).unwrap_or(s);
                    if !digits.is_empty() && digits.bytes().all(|b| b.is_ascii_digit()) {
                        None // all digits but out of range: Java falls back to 0
                    } else {
                        s.parse::<f64>().ok().map(|f| f as i32)
                    }
                })
                .unwrap_or(0)
        }
        _ => 0,
    }
}

/// Iterating a node: array items, object values (serde order), nothing for anything else.
pub(super) fn elements(node: &Value) -> Vec<&Value> {
    match node {
        Value::Array(items) => items.iter().collect(),
        Value::Object(fields) => fields.values().collect(),
        _ => Vec::new(),
    }
}

// ---- Java string rules ----

/// Java `String.isBlank`.
pub(super) fn is_blank(s: &str) -> bool {
    s.chars().all(java_is_whitespace)
}

/// Java `URLEncoder.encode(s, UTF_8)`: form encoding (space as `+`, `*` kept).
fn form_encode(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for b in s.bytes() {
        match b {
            b'a'..=b'z' | b'A'..=b'Z' | b'0'..=b'9' | b'.' | b'-' | b'*' | b'_' => {
                out.push(char::from(b))
            }
            b' ' => out.push('+'),
            _ => out.push_str(&format!("%{b:02X}")),
        }
    }
    out
}

/// The first `max` UTF-16 units of `s` when it is longer (a split surrogate pair is dropped).
pub(super) fn cut_utf16(s: &str, max: usize) -> Option<&str> {
    let mut units = 0;
    for (idx, ch) in s.char_indices() {
        let n = ch.len_utf16();
        if units + n > max {
            return Some(&s[..idx]);
        }
        units += n;
    }
    None
}

/// Java `shortSha`: `?` for a blank sha, else its first 7 UTF-16 units.
fn short_sha(sha: &str) -> &str {
    if is_blank(sha) {
        return "?";
    }
    cut_utf16(sha, 7).unwrap_or(sha)
}

/// Java `String.equalsIgnoreCase`: unit by unit, equal or equal after simple upper/lower casing.
pub(super) fn java_equals_ignore_case(a: &str, b: &str) -> bool {
    let (a, b): (Vec<u16>, Vec<u16>) = (a.encode_utf16().collect(), b.encode_utf16().collect());
    a.len() == b.len()
        && a.iter().zip(&b).all(|(&x, &y)| {
            if x == y {
                return true;
            }
            let (ux, uy) = (simple_upper(x), simple_upper(y));
            ux == uy || simple_lower(ux) == simple_lower(uy)
        })
}

fn simple_upper(unit: u16) -> u16 {
    single_bmp(
        char::from_u32(u32::from(unit)).map(|c| c.to_uppercase().collect()),
        unit,
    )
}

fn simple_lower(unit: u16) -> u16 {
    single_bmp(
        char::from_u32(u32::from(unit)).map(|c| c.to_lowercase().collect()),
        unit,
    )
}

/// The mapped unit when the mapping is one BMP character, else the unit unchanged (Java's
/// `char` case mappings never change the length; surrogates map to themselves).
fn single_bmp(mapped: Option<String>, unit: u16) -> u16 {
    let Some(mapped) = mapped else {
        return unit;
    };
    let mut chars = mapped.chars();
    match (chars.next(), chars.next()) {
        (Some(c), None) => u16::try_from(u32::from(c)).unwrap_or(unit),
        _ => unit,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn form_encoding_matches_java_url_encoder() {
        assert_eq!(form_encode("acme/team/widgets"), "acme%2Fteam%2Fwidgets");
        assert_eq!(form_encode("feature/a b#c&d"), "feature%2Fa+b%23c%26d");
        assert_eq!(form_encode("a+b~c*d.e-f_g"), "a%2Bb%7Ec*d.e-f_g");
        assert_eq!(
            form_encode("작업/검색"),
            "%EC%9E%91%EC%97%85%2F%EA%B2%80%EC%83%89"
        );
    }

    #[test]
    fn draft_prefix_is_ascii_case_insensitive_and_first_only() {
        let strip = |t: &str| draft_prefix().replace(t, "").into_owned();
        assert_eq!(strip("Draft: x"), "x");
        assert_eq!(strip(" \t[DRAFT]  x"), "x");
        assert_eq!(strip("(draft) wip: x"), "wip: x");
        assert_eq!(strip("WIP:x"), "x");
        assert_eq!(strip("x Draft: y"), "x Draft: y");
        // Java `\s` is ASCII: an ideographic space is not stripped
        assert_eq!(strip("\u{3000}Draft: x"), "\u{3000}Draft: x");
        assert_eq!(strip("Draft:\u{3000}x"), "\u{3000}x");
    }

    #[test]
    fn jackson_reading_rules() {
        let mr = json!({"s": "x", "n": null, "i": 5, "b": true, "o": {}, "t": " true ", "f": 2.9});
        assert_eq!(text(&mr, "s"), "x");
        assert_eq!(text(&mr, "n"), "");
        assert_eq!(text(&mr, "missing"), "");
        assert_eq!(text(&mr, "i"), "5");
        assert_eq!(text(&mr, "o"), "");
        assert!(boolean(&mr, "b") && boolean(&mr, "i") && boolean(&mr, "t"));
        assert!(!boolean(&mr, "s") && !boolean(&mr, "n") && !boolean(&mr, "missing"));
        assert_eq!(int(&mr, "i"), 5);
        assert_eq!(int(&mr, "f"), 2);
        assert_eq!(int(&mr, "missing"), 0);
        assert_eq!(int(&json!({"v": " 12 "}), "v"), 12);
        assert_eq!(int(&json!({"v": "99999999999"}), "v"), 0);
        assert_eq!(int(&json!({"v": "1e2"}), "v"), 100);
        assert_eq!(int(&json!({"v": 4294967297_i64}), "v"), 1);
        assert_eq!(read_tree(" \n").unwrap(), Value::Null);
        assert_eq!(read_tree("{\"a\":1} trailing").unwrap(), json!({"a": 1}));
        assert!(read_tree("oops").is_err());
    }

    #[test]
    fn commit_of_skips_blank_and_null_text() {
        assert_eq!(
            commit_of(&json!({"merge_commit_sha": " ", "squash_commit_sha": "s1"})),
            Some("s1".to_string())
        );
        assert_eq!(commit_of(&json!({"merge_commit_sha": "null"})), None);
        assert_eq!(commit_of(&json!({"merge_commit_sha": null})), None);
        assert_eq!(commit_of(&Value::Null), None);
    }

    #[test]
    fn short_sha_and_case_insensitive_compare() {
        assert_eq!(short_sha("0123456789"), "0123456");
        assert_eq!(short_sha("abc"), "abc");
        assert_eq!(short_sha(" "), "?");
        assert_eq!(short_sha("😀😀😀😀"), "😀😀😀");
        assert!(java_equals_ignore_case("ABCdef", "abcDEF"));
        assert!(java_equals_ignore_case("Ä", "ä"));
        assert!(!java_equals_ignore_case("abc", "abcd"));
        assert!(!java_equals_ignore_case("", "a"));
        assert!(java_equals_ignore_case("", ""));
    }

    #[test]
    fn snippet_masks_before_cutting_at_300_units() {
        let closer = GitLabCloser::new(Some("FakeLegacyTok3nAbCdEfGh".into()), Box::new(|_| {}));
        assert_eq!(closer.snippet("  boom \n"), "boom");
        let long = "x".repeat(301);
        assert_eq!(closer.snippet(&long), format!("{}…", "x".repeat(300)));
        assert_eq!(closer.snippet(&"x".repeat(300)), "x".repeat(300));
        // a pair straddling the cut is dropped whole
        let emoji = format!("{}😀", "x".repeat(299));
        assert_eq!(closer.snippet(&emoji), format!("{}…", "x".repeat(299)));
        let echoed = format!("{}FakeLegacyTok3nAbCdEfGh", "y".repeat(295));
        assert_eq!(closer.snippet(&echoed), format!("{}***", "y".repeat(295)));
    }

    #[test]
    fn short_configured_tokens_are_not_replaced_literally() {
        let closer = GitLabCloser::new(Some("abc".into()), Box::new(|_| {}));
        assert_eq!(closer.scrub("abc def"), "abc def");
    }
}
