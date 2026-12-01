//! Merging a task's PR/MR at close time and deleting its head branch (Java `MergeRequestCloser`).
//!
//! The merge is pinned to the head sha the task was checked at: if the branch moved since, the
//! host refuses. A refusal (CI, conflict, head mismatch, rights) leaves nothing changed (a draft
//! that was released is restored first) and comes back as [`CloseError::Refused`] with the
//! human-readable reason, which becomes the task's failure reason as is. Anything unexpected
//! (HTTP errors, connection problems, bad JSON) is [`CloseError::Other`]; the close flow puts
//! `<step> 실패: ` in front of it.
//!
//! Every message a closer produces has URL credentials, bare tokens and the closer's own token
//! masked (rulings F6/F7), before any cutting.

pub mod github;
pub mod gitlab;

pub use github::GitHubCloser;
pub use gitlab::GitLabCloser;

use std::fmt;

use crate::contract::close_text;
use crate::repo::{Host, RepoRef};

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CloseError {
    /// The host refused (Java `CloseRefusedException`): the human-readable reason, as is.
    Refused(String),
    /// Anything else (Java `IOException` and friends): the cause, without a Java class name.
    Other(String),
}

impl fmt::Display for CloseError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            CloseError::Refused(m) | CloseError::Other(m) => f.write_str(m),
        }
    }
}

impl std::error::Error for CloseError {}

/// One host's merge, branch delete and retarget (Java `MergeRequestCloser`).
pub trait Closer {
    fn supports(&self, r: &RepoRef) -> bool;

    /// Merges PR/MR `pr` pinned to `head_sha` with `method` (`merge`, `squash` or `rebase`).
    /// Returns the merge commit sha (`None` when the host does not tell). An already merged
    /// PR/MR is a success with its commit.
    fn merge(
        &self,
        r: &RepoRef,
        pr: i32,
        head_sha: &str,
        method: &str,
    ) -> Result<Option<String>, CloseError>;

    /// Deletes the remote head branch; a branch that is already gone is a success.
    fn delete_branch(&self, r: &RepoRef, branch: &str) -> Result<(), CloseError>;

    /// Moves the open PRs/MRs whose target is `branch` to `new_target`, before `branch` is
    /// deleted (so another task's MR is not left pointing at a missing target). Returns what was
    /// moved, e.g. `!2` or `#5`.
    fn retarget_dependents(
        &self,
        r: &RepoRef,
        branch: &str,
        new_target: &str,
    ) -> Result<Vec<String>, CloseError>;
}

/// Conflict refusal (Java `CONFLICT_REFUSED`): resolving it by hand would move the branch tip and
/// make the retry a head mismatch, so it points at '기준 브랜치 반영'.
pub fn conflict_refused() -> &'static str {
    close_text("충돌: 기준 브랜치와 충돌합니다 — 작업 상세의 '기준 브랜치 반영'으로 해결하세요")
}

/// What to do next, appended to a head-mismatch refusal (Java `HEAD_MISMATCH_HINT`).
pub fn head_mismatch_hint() -> &'static str {
    close_text(
        " — '종료 취소' 뒤 재배포(또는 '기준 브랜치 반영')로 새 커밋을 확인하고 다시 종료하세요",
    )
}

/// The first closer that supports the repository's host (Java `TaskCloser.closerFor`). None is
/// a refusal with Java's text, which Java's close flow reports without a step label.
pub fn closer_for<'a>(
    closers: &'a [Box<dyn Closer>],
    r: &RepoRef,
) -> Result<&'a dyn Closer, CloseError> {
    closers
        .iter()
        .find(|c| c.supports(r))
        .map(|c| c.as_ref())
        .ok_or_else(|| {
            let host = match r.host {
                Host::Github => "github",
                Host::Gitlab => "gitlab",
            };
            CloseError::Refused(format!(
                "{}{host}",
                close_text("이 레포 호스트의 병합을 지원하지 않습니다: ")
            ))
        })
}
