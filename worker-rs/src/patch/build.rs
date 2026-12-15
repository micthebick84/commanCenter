//! The partial-patch step of a close (Java `PatchBuilder.build`): find the merge commit and its base-side parent, build
//! both with the catalog pre-build command in detached worktrees, compare the entry hashes, zip only the changed
//! entries with `PATCH-INFO.txt` and `DELETED.txt`, check the file count and upload the zip. The "after" hash list is
//! kept per repository so the next close of that repository skips its "before" build.
//!
//! Same order and failure texts as Java. Java's `IOException` (git, worktree, file and zip errors) becomes
//! `부분 패치 실패: <detail>`; its `PatchException` texts (lookup, base commit, build, file count, upload, the
//! scanner's fixed texts) come through as they are; a scanner error that is not an `IOException` becomes
//! `부분 패치 실패: <class>: <message>` as `TaskCloser.step` words it. Every reason is masked like the other close
//! reasons (the configured tokens, URL credentials, bare tokens) before it leaves.

use std::collections::BTreeMap;
use std::ffi::OsString;
use std::fs::{self, File};
use std::path::{Path, PathBuf};
use std::time::Duration;

use crate::api::ApiClient;
use crate::artifact::{sha256_hex, upload_failure};
use crate::close::work_dir;
use crate::config::{ClosePatchConfig, Toolchain};
use crate::contract::{patch_constants, patch_text};
use crate::dto::{ClosePatchSpec, PrebuildSpec, TaskClaim};
use crate::log;
use crate::mask::{hide_token_values, mask_note};
use crate::patch::base;
use crate::patch::diff;
use crate::patch::glob::Ignore;
use crate::patch::info::{PatchInfoDoc, now_seoul};
use crate::patch::javastr::{head_utf16, java_is_blank, java_strip, java_trim, tail_utf16};
use crate::patch::manifest::{self, ManifestStore};
use crate::patch::scan::{ScanError, Scanner};
use crate::patch::zipwrite;
use crate::prebuild;
use crate::repo::{GitCache, Host, RepoRef};
use crate::worktree::{PatchKind, Worktrees, delete_tree};

/// Java `PatchBuilder.Outcome`: `empty` — the two builds do not differ, nothing was uploaded; `file_count` — the files
/// in the stored patch (0 when empty).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Outcome {
    pub empty: bool,
    pub file_count: u64,
}

/// What the step borrows; every field is something the close already holds.
pub struct PatchDeps<'a> {
    pub api: &'a ApiClient,
    /// The shared repository cache.
    pub cache: &'a GitCache,
    pub worktrees: &'a Worktrees,
    /// The pre-build toolchains (`DeployConfig.toolchains`).
    pub toolchains: &'a BTreeMap<String, Toolchain>,
    /// The pre-build time limit (`DeployConfig.prebuild_timeout`), for each of the two builds.
    pub prebuild_timeout: Duration,
    /// The worker's environment; the stack secrets are removed from it for the build command.
    pub parent_env: &'a [(OsString, OsString)],
    /// The repository cache folder: the work folder is `close/task-<id>/patch` and the hash lists
    /// `close/patch-manifests` next to it ([`work_dir`]).
    pub repos_dir: &'a Path,
    /// Ignore globs, upload time limit and hash lists kept per repository.
    pub cfg: &'a ClosePatchConfig,
    /// The configured tokens, replaced literally in every reason, log line and the `PATCH-INFO.txt` command line, as
    /// the close reasons are. The close passes its own list (`close.rs` `close_tokens`: the close settings' GitLab and
    /// GitHub tokens, then the cache's), so the step hides exactly what the close reasons hide.
    pub tokens: &'a [Option<&'a str>],
}

impl PatchDeps<'_> {
    /// The mask of every close reason (`close.rs` `mask_reason`): the configured tokens replaced literally, then URL
    /// credentials and bare tokens.
    fn mask(&self, text: &str) -> String {
        mask_note(&hide_token_values(text, self.tokens))
    }

    /// Java `PatchBuilder.detail`: the message masked, then cut to 300 UTF-16 units (no strip). Masking comes first
    /// so the cut cannot leave half a secret.
    fn detail(&self, message: &str) -> String {
        head_utf16(&self.mask(message), patch_constants().detail_units)
    }

    /// Java's `catch (IOException e)` around the step.
    fn io_failure(&self, message: &str) -> String {
        format!("{}{}", patch_text("부분 패치 실패: "), self.detail(message))
    }
}

/// Java `TaskCloser.requirePatchReady`, before the merge of a close whose patch is pending (`MERGED` not done yet), in
/// Java's order: a rebase merge outside GitLab (`merge_method`, compared ignoring case: no merge commit to find the
/// "before" side by), a blank build command, a toolchain this worker does not have. A missing or blank toolchain name
/// passes (the build runs without one); a name is looked up trimmed (Java `toolchainConfigured`) and named as the claim
/// wrote it. Java's first check (the builder beans are missing) has no Rust case: the step is always here.
pub fn require_ready(
    spec: &ClosePatchSpec,
    merge_method: &str,
    repo: &RepoRef,
    toolchains: &BTreeMap<String, Toolchain>,
) -> Result<(), String> {
    if merge_method.eq_ignore_ascii_case(patch_text("rebase")) && repo.host != Host::Gitlab {
        return Err(patch_text("부분 패치는 rebase 병합을 지원하지 않습니다").to_string());
    }
    if spec.command.as_deref().is_none_or(java_is_blank) {
        return Err(patch_text("부분 패치 빌드 명령이 비어 있습니다").to_string());
    }
    if let Some(name) = spec.toolchain.as_deref().filter(|n| !java_is_blank(n))
        && !toolchains
            .get(java_trim(name))
            .is_some_and(|t| !java_is_blank(&t.java_home))
    {
        return Err(format!(
            "{}{name}",
            patch_text("부분 패치 빌드 도구가 워커에 설정되지 않았습니다: ")
        ));
    }
    Ok(())
}

/// Runs the step for a close whose claim carries `closePatch`. `merge_sha` is the merge commit of the close (`None` or
/// blank when it was not recorded). The error is the final failure reason, already masked. Never panics on I/O or API
/// errors; the work folder and both worktrees are removed on every path once the merge commit is known.
pub fn build(
    deps: &PatchDeps,
    task: &TaskClaim,
    merge_sha: Option<&str>,
) -> Result<Outcome, String> {
    run(deps, task, merge_sha).map_err(|reason| deps.mask(&reason))
}

/// Java `verifyFileCount`'s comparison: the `patch/` files of the zip against the compared added + changed entries.
pub fn check_file_count(expected: u64, actual: u64) -> Result<(), String> {
    if expected == actual {
        return Ok(());
    }
    Err(format!(
        "{}{expected}{}{actual}",
        patch_text("패치 파일 수가 맞지 않습니다: 기대 "),
        patch_text(", 실제 ")
    ))
}

/// Java `sourceChanges`: `git diff --name-status before after` in the cache, for `PATCH-INFO.txt` only. A failure is a
/// warning and an empty list.
pub fn source_changes(deps: &PatchDeps, dir: &Path, before: &str, after: &str) -> Vec<String> {
    match deps.cache.diff_name_status(dir, before, after) {
        Ok(list) => list,
        Err(e) => {
            log::warn(&format!(
                "부분 패치: 소스 변경 목록을 읽지 못함(빈 목록으로 진행) {}",
                deps.detail(&e)
            ));
            Vec::new()
        }
    }
}

fn run(deps: &PatchDeps, task: &TaskClaim, merge_sha: Option<&str>) -> Result<Outcome, String> {
    let Some(spec) = task.close_patch.as_ref() else {
        return Err(patch_text("부분 패치 지시가 없습니다").to_string());
    };
    let id = task.id;

    match deps.api.current_patch(id) {
        Err(e) => {
            return Err(format!(
                "{}{}",
                patch_text("부분 패치: 보관 여부 조회 실패 — "),
                deps.detail(&e.to_string())
            ));
        }
        // uploaded, then cut off before the progress report: the stored patch stands
        Ok(Some(info)) => {
            log::info(&deps.mask(&format!(
                "부분 패치: 이미 보관됨 task={id} {} 파일 {}개",
                info.name, info.file_count
            )));
            return Ok(Outcome {
                empty: false,
                file_count: u64::try_from(info.file_count).unwrap_or(0),
            });
        }
        Ok(None) => {}
    }
    let merge = merge_sha.unwrap_or_default();
    if java_is_blank(merge) {
        // fails with the fixed text; outside the cleanup like Java (nothing was made yet)
        base::resolve(merge, spec.base_sha.as_deref(), &[])?;
    }

    let repo = RepoRef::from_snapshot(&task.github_repo, task.git_url.as_deref());
    let repo_key = repo.local_key();
    let task_dir = work_dir(deps.repos_dir, id);
    let step = Step {
        deps,
        id,
        repo_dir: deps.cache.repos_dir.join(&repo_key),
        repo_key,
        close_root: task_dir.parent().map(Path::to_path_buf).unwrap_or_default(),
        work: task_dir.join(&patch_constants().work_dir),
    };
    let _cleanup = Cleanup(&step);
    step.run(task, spec, &repo, merge)
}

/// One run of the step after the merge commit is known (Java's `try` block).
struct Step<'s, 'a> {
    deps: &'s PatchDeps<'a>,
    id: i64,
    /// `GitRemotes.localKey`: the cache folder name and the hash list folder.
    repo_key: String,
    /// The cache folder ([`GitCache::fetch_patch_commits`] returns the same one).
    repo_dir: PathBuf,
    close_root: PathBuf,
    /// `close/task-<id>/patch`.
    work: PathBuf,
}

impl Step<'_, '_> {
    fn run(
        &self,
        task: &TaskClaim,
        spec: &ClosePatchSpec,
        repo: &RepoRef,
        merge: &str,
    ) -> Result<Outcome, String> {
        let d = self.deps;
        let consts = patch_constants();
        let prebuild = PrebuildSpec {
            command: spec.command.clone().unwrap_or_default(),
            artifact: spec.artifact.clone().unwrap_or_default(),
            toolchain: spec.toolchain.clone(),
        };
        let key = manifest::key(
            spec.command.as_deref(),
            spec.toolchain.as_deref(),
            spec.artifact.as_deref(),
            &d.cfg.ignore,
        );
        // both sides read with the same ignore list; the hash list key holds it too
        let scanner = Scanner::new(Ignore::new(&d.cfg.ignore));
        let manifests = ManifestStore::new(
            self.close_root.join(&consts.manifests_dir),
            d.cfg.keep_manifests,
        );

        let cache_dir = d
            .cache
            .fetch_patch_commits(repo, &task.github_branch, merge)
            .map_err(|e| d.io_failure(&e))?;
        let parents = d
            .cache
            .parents(&cache_dir, merge)
            .map_err(|e| d.io_failure(&e))?;
        let before = base::resolve(merge, spec.base_sha.as_deref(), &parents)?;

        let before_tree = match manifests.load(&self.repo_key, &before, &key) {
            Some(tree) => {
                log::info(&format!(
                    "부분 패치: 전 커밋 {} 해시 목록 재사용 — 전 빌드 건너뜀 task={}",
                    abbrev(&before),
                    self.id
                ));
                tree
            }
            None => {
                let artifact = self.build_at(
                    &cache_dir,
                    PatchKind::Before,
                    &before,
                    &prebuild,
                    patch_text("전"),
                )?;
                scanner.scan(&artifact).map_err(|e| self.scan_failure(e))?
            }
        };
        let after_artifact = self.build_at(
            &cache_dir,
            PatchKind::After,
            merge,
            &prebuild,
            patch_text("후"),
        )?;
        let after_tree = scanner
            .scan(&after_artifact)
            .map_err(|e| self.scan_failure(e))?;

        let delta = diff::diff(&before_tree, &after_tree)?;
        // saved before the empty check: the next close of this repo starts from this merge commit either way
        manifests.save(&self.repo_key, merge, &key, &after_tree);
        log::info(&format!(
            "부분 패치: task={} 전 {} → 후 {} 추가 {} · 변경 {} · 삭제 {}",
            self.id,
            abbrev(&before),
            abbrev(merge),
            delta.added.len(),
            delta.changed.len(),
            delta.deleted.len()
        ));
        if delta.is_empty() {
            return Ok(Outcome {
                empty: true,
                file_count: 0,
            });
        }

        let expected = delta.file_count() as u64;
        let files: Vec<String> = delta.added.iter().chain(&delta.changed).cloned().collect();
        let patch_dir = self.work.join(patch_text("patch"));
        fs::create_dir_all(&patch_dir).map_err(|e| d.io_failure(&e.to_string()))?;
        scanner
            .extract(&after_artifact, &files, &patch_dir)
            .map_err(|e| self.scan_failure(e))?;
        let created_at = now_seoul();
        let source_changes = source_changes(d, &cache_dir, &before, merge);
        let doc = PatchInfoDoc {
            task_id: self.id,
            title: task.title.clone(),
            repo_alias: repo_alias(task),
            before,
            after: merge.to_string(),
            created_at,
            // Java writes this line raw; the spec forbids secrets in PATCH-INFO.txt, so it is masked like a reason
            // (R16). The hash-list key above and the build itself still use the raw command.
            command: d.mask(spec.command.as_deref().unwrap_or_default()),
            delta,
            source_changes,
        };
        let zip = self.work.join(patch_text("patch.zip"));
        zipwrite::write(&zip, &patch_dir, &doc).map_err(|e| d.io_failure(&e.to_string()))?;
        // a patch with a missing file must not go out as a good one
        let actual = zipwrite::count_patch_files(&zip).map_err(|e| d.io_failure(&e.to_string()))?;
        check_file_count(expected, actual)?;
        let sha = File::open(&zip)
            .and_then(|mut f| sha256_hex(&mut f))
            .map_err(|e| d.io_failure(&e.to_string()))?;
        self.upload(expected, &zip, &sha)?;
        let size = fs::metadata(&zip).map(|m| m.len()).unwrap_or(0);
        log::info(&format!(
            "부분 패치 보관: task={} {size}B 파일 {expected}개",
            self.id
        ));
        Ok(Outcome {
            empty: false,
            file_count: expected,
        })
    }

    /// Java `buildAt`: a detached worktree of `sha`, then the pre-build command there. A failed build is
    /// `패치 빌드 실패(<side>): <message>` plus the output tail (masked, stripped, cut to `…` + the last 1500 units).
    fn build_at(
        &self,
        cache_dir: &Path,
        kind: PatchKind,
        sha: &str,
        prebuild: &PrebuildSpec,
        side: &str,
    ) -> Result<PathBuf, String> {
        let d = self.deps;
        let wt = d
            .worktrees
            .create_at_commit(d.cache, cache_dir, &self.repo_key, kind, self.id, sha)
            .map_err(|e| d.io_failure(&e))?;
        log::info(&format!(
            "부분 패치: {side} 빌드 시작 task={} 커밋 {}",
            self.id,
            abbrev(sha)
        ));
        let env = lossy_env(d.parent_env);
        let mask = |line: &str| d.mask(line);
        // Java logs the `[미리 빌드` lines at info and the build output at debug, which this log does not have. The
        // header line (`[미리 빌드] $ <command>`) reaches the sink unmasked: mask every line here, as Java does.
        let mut sink = |line: &str| {
            if line.starts_with("[미리 빌드") {
                log::info(&format!("패치 빌드: {}", d.mask(line)));
            }
        };
        prebuild::build_only(
            prebuild,
            &wt,
            d.toolchains,
            d.prebuild_timeout,
            &env,
            &mask,
            &mut sink,
        )
        .map_err(|e| {
            let full = java_strip(&d.mask(&e.log_tail)).to_string();
            if !full.is_empty() {
                log::warn(&format!(
                    "부분 패치 {side} 빌드 출력 끝 task={}:\n{full}",
                    self.id
                ));
            }
            let units = patch_constants().reason_tail_units;
            let tail = if full.encode_utf16().count() > units {
                format!("{}{}", patch_text("…"), tail_utf16(&full, units))
            } else {
                full
            };
            let mut reason = format!(
                "{}{side}{}{}",
                patch_text("패치 빌드 실패("),
                patch_text("): "),
                d.mask(&e.message)
            );
            if !tail.is_empty() {
                reason.push('\n');
                reason.push_str(&tail);
            }
            reason
        })
    }

    /// Java `upload`: the zip as the request body. A file that cannot be opened is part of the upload in Java
    /// (`BodyPublishers.ofFile` inside `uploadPatch`), so it is an upload failure too. The API failure is worded by
    /// [`upload_failure`] (the two timeouts, `서버 응답 <status>: <body cut to 300>`, the contract's
    /// `uploadRejected`), then cut to 300 as a whole by `detail`.
    fn upload(&self, file_count: u64, zip: &Path, sha: &str) -> Result<(), String> {
        let d = self.deps;
        let fail = |why: String| format!("{}{why}", patch_text("부분 패치: 업로드 실패 — "));
        let mut body = File::open(zip).map_err(|e| fail(d.detail(&e.to_string())))?;
        let timeout = d.cfg.upload_timeout;
        d.api
            .put_patch(self.id, file_count, sha, &mut body, timeout)
            .map_err(|e| fail(d.detail(&upload_failure(&e, timeout))))
    }

    /// What Java's scanner threw, as the step words it (see the module comment).
    fn scan_failure(&self, e: ScanError) -> String {
        match e {
            ScanError::Patch(text) => text,
            ScanError::Io(message) => self.deps.io_failure(&message),
            ScanError::Other { class, message } => {
                format!("{}{class}: {message}", patch_text("부분 패치 실패: "))
            }
        }
    }
}

/// Java's `finally`: both worktrees, the work folder, and `close/task-<id>` when nothing else is in it. Failures are
/// warnings only.
struct Cleanup<'r, 's, 'a>(&'r Step<'s, 'a>);

impl Drop for Cleanup<'_, '_, '_> {
    fn drop(&mut self) {
        let s = self.0;
        let d = s.deps;
        for kind in [PatchKind::Before, PatchKind::After] {
            d.worktrees
                .discard_patch(d.cache, &s.repo_dir, &s.repo_key, kind, s.id);
        }
        let (failures, _) = delete_tree(&s.work);
        if failures > 0 {
            log::warn(&format!(
                "부분 패치 작업 폴더 정리 실패 {failures}건: {}",
                s.work.display()
            ));
        }
        if let Some(parent) = s.work.parent() {
            // only an empty close/task-<id>: another step's files keep it
            let _ = fs::remove_dir(parent);
        }
    }
}

/// Java `repoAlias`: the catalog alias, or the repository path when it is missing or blank.
fn repo_alias(task: &TaskClaim) -> String {
    match task
        .close_context
        .as_ref()
        .and_then(|c| c.repo_alias.as_deref())
    {
        Some(alias) if !java_is_blank(alias) => alias.to_string(),
        _ => task.github_repo.clone(),
    }
}

/// Java `abbrev`: the first 7 characters.
fn abbrev(sha: &str) -> String {
    head_utf16(sha, 7)
}

fn lossy_env(env: &[(OsString, OsString)]) -> Vec<(String, String)> {
    env.iter()
        .map(|(k, v)| {
            (
                k.to_string_lossy().into_owned(),
                v.to_string_lossy().into_owned(),
            )
        })
        .collect()
}
