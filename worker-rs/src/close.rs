//! Task close (Java `TaskCloser.process`): merge, partial patch, undeploy, delivery artifact, note,
//! branch cleanup and local cleanup, each step reported to the API, in Java's order and with Java's
//! skipping of the steps the claim's `closeProgress` says are done. A failure stops the close;
//! the steps after it are left for the retry.
//!
//! Before the first irreversible step (the merge, then the undeploy), and before anything else:
//! - with `CLOSE_TEST_ONLY_PROJECT` set, another repository is refused (isolated runs only);
//! - Java's pre-checks: the vault while the note is still to be written, the partial patch's
//!   readiness ([`patch::build::require_ready`]) while the patch is pending and the merge is still
//!   to come, the task branch on the remote for a keep-branch close whose undeploy is still to come;
//! - a blank head sha is refused before the merge is called (Java would send it on).
//!
//! The partial patch (Java `patchPending`) is pending when the close merges (not keep-branch), the
//! claim carries `closePatch` and `PATCH_BUILT` is not done. Then the base branch tip is read before
//! the merge and goes with `MERGED` (unless it is the merge commit itself), and the patch step
//! ([`patch::build::build`]) runs between `MERGED` and the undeploy. A close without a pending
//! patch takes none of these branches: the same calls and the same progress bodies as before.
//!
//! Failure reasons: a refusal of the host (`CloseError::Refused`, `closer_for` included), the
//! artifact step's reasons and the note folder's are used as they are; anything unexpected is
//! `<단계> 실패: <원인>` (Java와 다르게: no Java exception class name). Every reason and every log
//! line built from one has the configured tokens, URL credentials and bare tokens masked
//! (rulings F6/F7/F10); a reason that is cut is masked before the cut.
//!
//! The usage of the two claude runs (folder pick and note) is summed like Java `TaskCloser.sum`
//! and goes with `CLOSED`, and with `CLOSE_FAILED` once claude has run. A panic never escapes: it
//! becomes `처리 중 예외: panic: <message>` (Java's main loop: `처리 중 예외: <SimpleName>: …`),
//! with the claude usage known by then (Java's steps keep it for an unexpected exception).

use crate::analysis::panic_payload_text;
use crate::api::ApiClient;
use crate::artifact;
use crate::claude::ClaudeExec;
use crate::closer::{CloseError, Closer, closer_for, head_mismatch_hint};
use crate::config::CloseConfig;
use crate::contract::{StepLabel, close_text};
use crate::deploy::{self, DeployDeps};
use crate::docker::Docker;
use crate::dto::{
    ArtifactInfo, CloseContext, CloseProgressRequest, CloseStep, ResultRequest, TaskClaim, Usage,
};
use crate::mask::{hide_token_values, mask_note};
use crate::parser::java_is_whitespace;
use crate::patch;
use crate::patch::build::PatchDeps;
use crate::repo::{GitCache, RepoRef};
use crate::worktree::{Worktrees, remove_dir_no_follow};
use crate::{log, note};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::{Path, PathBuf};

/// What a close needs; built once by the runner. `deploy` carries the undeploy's docker and DNS
/// settings and the parent environment of the claude children; `docker` is the one the artifact
/// is copied with (the same daemon).
pub struct CloseDeps<'a> {
    pub worker_id: &'a str,
    pub api: &'a ApiClient,
    pub cache: &'a GitCache,
    pub worktrees: &'a Worktrees,
    pub claude: &'a ClaudeExec,
    pub docker: &'a Docker,
    pub deploy: &'a DeployDeps<'a>,
    pub closers: &'a [Box<dyn Closer>],
    pub cfg: &'a CloseConfig,
    /// The shared repo cache folder; the close work folders go to its sibling `close`.
    pub repos_dir: &'a Path,
    /// Today in Asia/Seoul (Java `LocalDate.now(Clock.system(ZoneId.of("Asia/Seoul")))`): the note
    /// file name and the progress note. The runner passes [`seoul_today`].
    pub today: fn() -> time::Date,
}

/// Today in Asia/Seoul (Java `LocalDate.now(Clock.system(ZoneId.of("Asia/Seoul")))`): the zone has
/// no daylight saving, so a fixed +09:00 offset is exact.
pub fn seoul_today() -> time::Date {
    seoul_date(time::OffsetDateTime::now_utc())
}

/// The Seoul calendar date of an instant.
pub fn seoul_date(at: time::OffsetDateTime) -> time::Date {
    at.to_offset(time::UtcOffset::from_hms(9, 0, 0).expect("valid offset"))
        .date()
}

/// Claude output kept in a failed note generation, in UTF-16 units (Java `substring(0, 300)`).
const NOTE_FAILURE_UNITS: usize = 300;

/// `<repos_dir sibling close>/task-<id>` (Java `Paths.get(reposDir).resolveSibling("close")`):
/// where the artifact is copied to and claude runs for the note.
pub fn work_dir(repos_dir: &Path, task_id: i64) -> PathBuf {
    let close = match repos_dir.parent() {
        Some(parent) => parent.join("close"),
        None => PathBuf::from("close"),
    };
    close.join(format!("task-{task_id}"))
}

/// Java `TaskCloser.neverDeployed`: the close context has neither a deploy URL nor a deploy
/// time. No context means unknown (false: the container is stopped). Same rule as the API.
pub fn never_deployed(ctx: Option<&CloseContext>) -> bool {
    ctx.is_some_and(|c| c.deploy_url.is_none() && c.deployed_at.is_none())
}

/// Java `TaskCloser.sum`: the usage of the folder pick plus the note; one side missing gives the
/// other. Tokens add with Java's `long` wrap-around; the cost adds as decimals (Java
/// `BigDecimal.add`), so `0.1 + 0.2` is `0.3`, not the float sum.
pub fn sum_usage(a: Option<Usage>, b: Option<Usage>) -> Option<Usage> {
    match (a, b) {
        (None, b) => b,
        (a, None) => a,
        (Some(a), Some(b)) => Some(Usage {
            cost_usd: add_decimal(a.cost_usd, b.cost_usd),
            input_tokens: a.input_tokens.wrapping_add(b.input_tokens),
            output_tokens: a.output_tokens.wrapping_add(b.output_tokens),
            cache_creation_tokens: a
                .cache_creation_tokens
                .wrapping_add(b.cache_creation_tokens),
            cache_read_tokens: a.cache_read_tokens.wrapping_add(b.cache_read_tokens),
        }),
    }
}

/// `a + b` over the shortest decimal text of each value (what the claude envelope carried):
/// unscaled integers at the larger scale. Falls back to the float sum when a value does not fit.
fn add_decimal(a: f64, b: f64) -> f64 {
    let exact = || -> Option<f64> {
        let (ma, sa) = decimal(a)?;
        let (mb, sb) = decimal(b)?;
        let scale = sa.max(sb);
        let ma = ma.checked_mul(10i128.checked_pow(scale - sa)?)?;
        let mb = mb.checked_mul(10i128.checked_pow(scale - sb)?)?;
        decimal_text(ma.checked_add(mb)?, scale).parse().ok()
    };
    exact().unwrap_or(a + b)
}

/// The unscaled value and scale of `x`'s shortest round-trip text (Rust prints no exponent).
fn decimal(x: f64) -> Option<(i128, u32)> {
    if !x.is_finite() {
        return None;
    }
    let text = x.to_string();
    let (negative, digits) = match text.strip_prefix('-') {
        Some(rest) => (true, rest),
        None => (false, text.as_str()),
    };
    let (int, frac) = digits.split_once('.').unwrap_or((digits, ""));
    let mut unscaled: i128 = 0;
    for c in int.chars().chain(frac.chars()) {
        unscaled = unscaled
            .checked_mul(10)?
            .checked_add(i128::from(c.to_digit(10)?))?;
    }
    let scale = u32::try_from(frac.len()).ok()?;
    Some((if negative { -unscaled } else { unscaled }, scale))
}

fn decimal_text(unscaled: i128, scale: u32) -> String {
    let sign = if unscaled < 0 { "-" } else { "" };
    let digits = unscaled.unsigned_abs().to_string();
    let scale = scale as usize;
    if scale == 0 {
        return format!("{sign}{digits}");
    }
    let padded = format!("{digits:0>width$}", width = scale + 1);
    let (int, frac) = padded.split_at(padded.len() - scale);
    format!("{sign}{int}.{frac}")
}

/// A failed close: the reason as the API gets it (before the final mask) and the usage of the
/// claude runs it carries, if any.
#[derive(Debug)]
struct Failed {
    reason: String,
    usage: Option<Usage>,
}

impl Failed {
    fn new(reason: impl Into<String>) -> Failed {
        Failed {
            reason: reason.into(),
            usage: None,
        }
    }

    fn with_usage(mut self, usage: Option<Usage>) -> Failed {
        self.usage = usage;
        self
    }
}

/// Java `step(label, …)` for an unexpected failure: `<label> 실패: <cause>`.
fn labelled(label: &str, cause: &str) -> Failed {
    Failed::new(format!("{label}{}{cause}", close_text(" 실패: ")))
}

/// A closer's error: a refusal as it is, anything else under the step's label.
fn closer_failure(label: StepLabel) -> impl Fn(CloseError) -> Failed {
    move |e| match e {
        CloseError::Refused(reason) => Failed::new(reason),
        CloseError::Other(cause) => labelled(label.text(), &cause),
    }
}

/// Java `String.isBlank`.
fn is_blank(s: &str) -> bool {
    s.chars().all(java_is_whitespace)
}

/// The first `max` UTF-16 units of `s`, on a character boundary.
fn cut_utf16(s: &str, max: usize) -> &str {
    let mut units = 0;
    for (i, c) in s.char_indices() {
        units += c.len_utf16();
        if units > max {
            return &s[..i];
        }
    }
    s
}

/// The configured tokens every close text hides, in this order: the close settings' GitLab and
/// GitHub tokens, then the repository cache's. The close reasons and the partial patch step
/// ([`PatchDeps::tokens`]) use this one list.
fn close_tokens<'d>(deps: &'d CloseDeps) -> [Option<&'d str>; 4] {
    [
        deps.cfg.gitlab_token.as_deref(),
        deps.cfg.github_pat.as_deref(),
        deps.cache.gitlab_token.as_deref(),
        deps.cache.github_pat.as_deref(),
    ]
}

/// The configured tokens replaced literally (F10: older tokens have no recognisable shape).
fn hide_tokens(text: &str, deps: &CloseDeps) -> String {
    hide_token_values(text, &close_tokens(deps))
}

/// What the partial patch step borrows from the close: the API, the repository cache and the
/// worktrees, the deploy settings' pre-build toolchains, time limit and parent environment, the
/// patch settings, and the close's token list ([`close_tokens`]).
fn patch_deps<'a>(deps: &'a CloseDeps, tokens: &'a [Option<&'a str>]) -> PatchDeps<'a> {
    PatchDeps {
        api: deps.api,
        cache: deps.cache,
        worktrees: deps.worktrees,
        toolchains: &deps.deploy.cfg.toolchains,
        prebuild_timeout: deps.deploy.cfg.prebuild_timeout,
        parent_env: deps.deploy.parent_env,
        repos_dir: deps.repos_dir,
        cfg: &deps.cfg.patch,
        tokens,
    }
}

/// Every text that leaves the close: configured tokens, URL credentials, bare tokens.
fn mask_reason(text: &str, deps: &CloseDeps) -> String {
    mask_note(&hide_tokens(text, deps))
}

/// Runs one close; never panics. The result is ready to report (masked).
pub fn process_close(task: &TaskClaim, deps: &CloseDeps) -> ResultRequest {
    let mut usage: Option<Usage> = None;
    let outcome = catch_unwind(AssertUnwindSafe(|| close(task, deps, &mut usage)));
    let id = deps.worker_id;
    match outcome {
        Ok(Ok(())) => ResultRequest::closed(id, usage),
        Ok(Err(f)) => {
            let reason = mask_reason(&f.reason, deps);
            log::warn(&format!("작업 종료 실패: task={} {reason}", task.id));
            // Java: the failure's own usage, else the one of a note written earlier
            ResultRequest::close_failed(id, &reason, f.usage.or(usage))
        }
        Err(payload) => {
            let message = mask_reason(&panic_payload_text(payload.as_ref()), deps);
            log::error(&format!("작업 처리 중 예외 task={}: {message}", task.id));
            // Java's step() turns an unexpected exception into the step's failure with the usage
            // known by then: the claude runs' usage once they have run
            ResultRequest::close_failed(id, &format!("처리 중 예외: panic: {message}"), usage)
        }
    }
}

/// Java `TaskCloser.process` between its `try` and its `catch`. `usage` follows the claude runs
/// of the note step as they finish (the folder pick, then both), so every later failure reports
/// it, a panic included.
fn close(task: &TaskClaim, deps: &CloseDeps, usage: &mut Option<Usage>) -> Result<(), Failed> {
    let done = CloseStep::parse(task.close_progress.as_deref().unwrap_or(""));
    let repo = RepoRef::from_snapshot(&task.github_repo, task.git_url.as_deref());
    if let Some(allowed) = deps
        .cfg
        .test_only_project
        .as_deref()
        .filter(|p| !is_blank(p))
        && repo.path != allowed
    {
        return Err(Failed::new(format!(
            "시험 전용 설정 CLOSE_TEST_ONLY_PROJECT={allowed}: 다른 레포({}) 종료는 하지 않습니다",
            repo.path
        )));
    }
    let keep = task.close_keep_branch == Some(true);
    let mut merge_sha: Option<String> = task
        .close_context
        .as_ref()
        .and_then(|c| c.merge_commit_sha.clone());
    // Java `patchPending`: a keep-branch close ignores the order (nothing is merged to compare)
    let patch = task
        .close_patch
        .as_ref()
        .filter(|_| !keep && !done.contains(&CloseStep::PatchBuilt));

    // the vault first: a missing setting must not be found only after the (irreversible) merge
    if !done.contains(&CloseStep::NoteWritten) {
        require_vault(deps.cfg)?;
    }
    // the patch next, for the same reason; after MERGED the step itself fails instead (as in Java)
    if let Some(spec) = patch
        && !done.contains(&CloseStep::Merged)
    {
        patch::build::require_ready(
            spec,
            &deps.cfg.merge_method,
            &repo,
            &deps.deploy.cfg.toolchains,
        )
        .map_err(Failed::new)?;
    }
    // keep-branch: the task branch must still be on the remote before the (irreversible) undeploy
    if keep && !done.contains(&CloseStep::Undeployed) {
        require_remote_branch(task, &repo, deps)?;
    }
    if !keep && !done.contains(&CloseStep::Merged) {
        let Some(pr) = task.pr_number else {
            return Err(Failed::new(close_text("PR 번호가 없어 병합할 수 없습니다")));
        };
        // Java: the base branch tip before the merge, `null` when it cannot be read
        let mut base_sha =
            patch.and_then(|_| deps.cache.remote_branch_tip(&repo, &task.github_branch));
        let closer = closer_for(deps.closers, &repo).map_err(closer_failure(StepLabel::Merge))?;
        let head = pinned_head(task)?;
        let merged = closer
            .merge(&repo, pr, head, &deps.cfg.merge_method)
            .map_err(closer_failure(StepLabel::Merge))?;
        if merged.is_some() {
            merge_sha = merged;
        }
        // merged earlier and cut off before MERGED: the tip read is the merge commit, not the base
        if base_sha.is_some() && base_sha == merge_sha {
            base_sha = None;
        }
        let report = match base_sha {
            Some(base) => CloseProgressRequest::merged_with_base(
                deps.worker_id,
                merge_sha.as_deref(),
                Some(base),
            ),
            None => CloseProgressRequest::merged(deps.worker_id, merge_sha.as_deref()),
        };
        progress(task, deps, report)?;
    }
    if patch.is_some() {
        let outcome = patch::build::build(
            &patch_deps(deps, &close_tokens(deps)),
            task,
            merge_sha.as_deref(),
        )
        .map_err(Failed::new)?;
        progress(
            task,
            deps,
            CloseProgressRequest::patch_built(deps.worker_id, outcome.empty, outcome.file_count),
        )?;
    }
    if !done.contains(&CloseStep::Undeployed) {
        if never_deployed(task.close_context.as_ref()) {
            // nothing was ever started (a DB task closed from its PR): record the step only
            log::info(&format!(
                "배포 중지: 띄운 컨테이너 없음 — 건너뜀 task={}",
                task.id
            ));
        } else {
            deploy::stop_container(task.id, deps.deploy)
                .map_err(|cause| labelled(StepLabel::Undeploy.text(), &cause))?;
        }
        step_done(task, deps, CloseStep::Undeployed)?;
    }
    let mut uploaded: Option<ArtifactInfo> = None;
    if task.close_artifact.is_some() && !done.contains(&CloseStep::ArtifactUploaded) {
        let work = work_dir(deps.repos_dir, task.id);
        let published =
            artifact::publish(task, deps.docker, deps.api, deps.cfg, &work).map_err(Failed::new)?;
        log::info(&format!(
            "산출물 {}: task={} {} {}B",
            if published.reused {
                "이미 보관됨"
            } else {
                "보관"
            },
            task.id,
            published.info.name,
            published.info.size_bytes
        ));
        uploaded = Some(published.info);
        step_done(task, deps, CloseStep::ArtifactUploaded)?;
    }
    if !done.contains(&CloseStep::NoteWritten) {
        // from here on a failure reports the note's usage too (Java: `e.usage() ?? usage`)
        let note = write_note(task, deps, merge_sha.as_deref(), uploaded.as_ref(), usage)?;
        progress(
            task,
            deps,
            CloseProgressRequest::note_written(
                deps.worker_id,
                &note.relative_path,
                note.record_folder.as_deref(),
            ),
        )?;
    }
    if !keep && !done.contains(&CloseStep::BranchDeleted) {
        retarget_dependents(task, &repo, deps)?;
        let closer =
            closer_for(deps.closers, &repo).map_err(closer_failure(StepLabel::BranchDelete))?;
        let branch = head_branch(task, StepLabel::BranchDelete)?;
        closer
            .delete_branch(&repo, branch)
            .map_err(closer_failure(StepLabel::BranchDelete))?;
        step_done(task, deps, CloseStep::BranchDeleted)?;
    }
    let local_key = repo.local_key();
    cleanup_local(
        task,
        deps,
        &deps.cache.repos_dir.join(&local_key),
        &local_key,
    );
    log::info(&format!(
        "작업 종료 완료: task={} merge={}",
        task.id,
        if keep {
            "없음(브랜치 유지)"
        } else {
            merge_sha.as_deref().unwrap_or("null")
        }
    ));
    Ok(())
}

/// Java `requireVault`: the vault setting is there and is a folder.
fn require_vault(cfg: &CloseConfig) -> Result<&Path, Failed> {
    let Some(vault) = cfg.vault_dir.as_deref() else {
        return Err(Failed::new(close_text(
            "노트: CLOSE_OBSIDIAN_VAULT_DIR 미설정 — 워커 public.env에 볼트 경로를 넣고 재시도하세요",
        )));
    };
    if !vault.is_dir() {
        return Err(Failed::new(format!(
            "{}{}",
            close_text("노트: 볼트 폴더가 없습니다: "),
            vault.display()
        )));
    }
    Ok(vault)
}

/// Java `requireRemoteBranch`: a missing branch and a failed read both stop the close (nothing
/// has been done yet). Java prints a missing branch name as `null`.
fn require_remote_branch(task: &TaskClaim, repo: &RepoRef, deps: &CloseDeps) -> Result<(), Failed> {
    let branch = task.head_branch.as_deref();
    if deps
        .cache
        .remote_branch_tip(repo, branch.unwrap_or(""))
        .is_some()
    {
        return Ok(());
    }
    Err(Failed::new(format!(
        "{}{}{}",
        close_text("브랜치 유지: 작업 브랜치 "),
        branch.unwrap_or("null"),
        close_text("를 원격에서 찾지 못했습니다 — 브랜치가 남아 있는지 확인하세요")
    )))
}

/// The head sha the merge is pinned to. Blank is refused before the merge is called: Java sends
/// it on and fails the pin with a head mismatch (its text, with `?` for both unknown shas), but an
/// empty sha must never reach a merge request.
fn pinned_head(task: &TaskClaim) -> Result<&str, Failed> {
    match task.head_sha.as_deref() {
        Some(sha) if !is_blank(sha) => Ok(sha),
        _ => Err(Failed::new(format!(
            "{}?{}?{}{}",
            close_text("head 불일치: 확인한 커밋 "),
            close_text(" 이후 브랜치가 "),
            close_text("(으)로 바뀌었습니다"),
            head_mismatch_hint()
        ))),
    }
}

/// The task branch for a branch call. Missing or blank fails the step (Java fails it with a
/// `NullPointerException`; a blank name must never reach a branch delete or an MR filter).
fn head_branch(task: &TaskClaim, label: StepLabel) -> Result<&str, Failed> {
    task.head_branch
        .as_deref()
        .filter(|b| !is_blank(b))
        .ok_or_else(|| labelled(label.text(), "head 브랜치 정보 없음"))
}

/// Java `retargetDependents`: open PRs/MRs whose target is the head branch move to the task's
/// base branch before it is deleted; a failure stops the close and keeps the branch. Nothing to
/// do when the base is blank or is the head branch itself.
fn retarget_dependents(task: &TaskClaim, repo: &RepoRef, deps: &CloseDeps) -> Result<(), Failed> {
    let base = task.github_branch.as_str();
    if is_blank(base) || task.head_branch.as_deref() == Some(base) {
        return Ok(());
    }
    let label = StepLabel::RetargetBeforeDelete;
    let closer = closer_for(deps.closers, repo).map_err(closer_failure(label))?;
    let branch = head_branch(task, label)?;
    let moved = closer
        .retarget_dependents(repo, branch, base)
        .map_err(closer_failure(label))?;
    if !moved.is_empty() {
        log::info(&format!(
            "작업 종료: task={} {branch}를 target으로 쓰던 [{}]의 target을 {base}로 옮김",
            task.id,
            moved.join(", ")
        ));
    }
    Ok(())
}

/// Java `progress`: the step report; a failed report fails the close (`진행 보고(<step>) 실패: …`).
fn progress(task: &TaskClaim, deps: &CloseDeps, req: CloseProgressRequest) -> Result<(), Failed> {
    deps.api.post_close_progress(task.id, &req).map_err(|e| {
        let label = format!(
            "{}{}{}",
            close_text("진행 보고("),
            req.step.name(),
            close_text(")")
        );
        labelled(&label, &e.to_string())
    })
}

fn step_done(task: &TaskClaim, deps: &CloseDeps, step: CloseStep) -> Result<(), Failed> {
    progress(task, deps, CloseProgressRequest::step(deps.worker_id, step))
}

/// Where the note went; `record_folder` = the folder to remember in the catalog (decided this
/// time).
struct NoteOutcome {
    relative_path: String,
    record_folder: Option<String>,
}

/// Deletes the close work folder when dropped (Java `finally deleteTree`): after the folder pick
/// and after the note generation, also on unwinding. Links are not followed.
struct WorkDirCleanup<'a>(&'a Path);

impl Drop for WorkDirCleanup<'_> {
    fn drop(&mut self) {
        if let Err(e) = remove_dir_no_follow(self.0)
            && e.kind() != std::io::ErrorKind::NotFound
        {
            log::warn(&format!(
                "노트 작업 폴더 정리 실패: {} ({e})",
                self.0.display()
            ));
        }
    }
}

/// The claude children start from the deploy's parent environment (the worker's own; the stack
/// secrets are removed by the claude runner).
fn claude_env(deps: &CloseDeps) -> impl Iterator<Item = (String, String)> {
    deps.deploy.parent_env.iter().map(|(k, v)| {
        (
            k.to_string_lossy().into_owned(),
            v.to_string_lossy().into_owned(),
        )
    })
}

/// Java `writeNote`: folder, claude's note text, then the vault file and the progress line.
/// `usage` is set to the claude runs' usage as each finishes (the folder pick, then the sum), so
/// a panic after them still reports it (Java: the `노트 생성` / `노트 저장` steps carry it).
fn write_note(
    task: &TaskClaim,
    deps: &CloseDeps,
    merge_sha: Option<&str>,
    uploaded: Option<&ArtifactInfo>,
    usage: &mut Option<Usage>,
) -> Result<NoteOutcome, Failed> {
    let vault = require_vault(deps.cfg)?;
    let work = work_dir(deps.repos_dir, task.id);
    let folder = {
        let _cleanup = WorkDirCleanup(&work);
        note::resolve_folder_with_env(vault, task, deps.cfg, deps.claude, &work, claude_env(deps))
            .map_err(|f| Failed::new(f.message).with_usage(f.usage))?
    };
    let folder_usage = folder.usage.clone();
    *usage = folder_usage.clone();
    let generated = {
        let _cleanup = WorkDirCleanup(&work);
        let generate_failed = |cause: String| {
            labelled(StepLabel::NoteGenerate.text(), &cause).with_usage(folder_usage.clone())
        };
        std::fs::create_dir_all(&work).map_err(|e| generate_failed(e.to_string()))?;
        deps.claude
            .exec_without_tools_with_env(
                &note::render_prompt(task, merge_sha),
                &work,
                deps.cfg.note_timeout,
                &deps.cfg.note_model,
                claude_env(deps),
            )
            .map_err(generate_failed)?
    };
    let total = sum_usage(folder_usage, generated.usage.clone());
    *usage = total.clone();
    // a reply that is only a code fence is empty after cleaning: the same as an empty note
    if generated.exit_code != 0 || note::clean(&generated.stdout).is_empty() {
        // F6/F7: masked before the cut (a cut inside a credential would leave a piece of it)
        let masked = mask_reason(&generated.stdout, deps);
        return Err(Failed::new(format!(
            "{}{}{}{}",
            close_text("노트 생성 실패(exit="),
            generated.exit_code,
            close_text("): "),
            cut_utf16(&masked, NOTE_FAILURE_UNITS)
        ))
        .with_usage(total));
    }
    let meta = note::meta(task, merge_sha, uploaded);
    // the writer masks URL credentials and bare tokens; the configured tokens go first
    let body = hide_tokens(&generated.stdout, deps);
    let written = note::write(
        vault,
        &folder.folder,
        &deps.cfg.note_folder,
        &meta,
        &body,
        (deps.today)(),
    )
    .map_err(|cause| labelled(StepLabel::NoteSave.text(), &cause).with_usage(total))?;
    Ok(NoteOutcome {
        relative_path: written.relative_path,
        record_folder: folder.record.then_some(folder.folder),
    })
}

/// Java `cleanupLocal`: the task's worktrees of every kind (and its local implementation
/// branches) go; failures are only logged by the worktree code. `repo_dir` is the cache folder of
/// `local_key`.
fn cleanup_local(task: &TaskClaim, deps: &CloseDeps, repo_dir: &Path, local_key: &str) {
    deps.worktrees.discard_all_with_branch_prefix(
        deps.cache,
        repo_dir,
        local_key,
        task.id,
        &deps.cfg.branch_prefix,
    );
}
