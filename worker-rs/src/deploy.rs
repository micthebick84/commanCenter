//! Deploy and undeploy flows: Java `WorkerMainLoop.processDeploy` / `processUndeploy`,
//! `DeployService.deploy` / `undeploy` and `DnsRegisteringDeployTarget.deploy` / `stop`, in the
//! same order, with the same log lines and failure reasons.
//!
//! Every outcome is a ready-to-report [`ResultRequest`]: `DEPLOYED` or `DEPLOY_FAILED` for a
//! deploy, `PR_CREATED` or `DEPLOY_FAILED` for an undeploy. Two logs, split like Java:
//! - the relay (live, to the build-log screen): prebuild output, the docker command echoes and
//!   output, health-check and restart-policy lines, the container log, the DNS line;
//! - the result log (`deployLog`): the summary lines written here (`[빌드 커밋] …`,
//!   `[Dockerfile 없음 → claude 생성]`, `[베이스 이미지] …`, `[로케일] …`, `[env 주입: N개 키]`,
//!   `[DB 연결] …`), the claude output tail, the `[미리 빌드` lines, then the docker log.
//!
//! Java와 다르게 (design 2026-11-29 section 2): every relay line, the result log and the failure
//! reason pass the claim's [`SecretMasker`] (secret env values become `•••`, then URL
//! credentials are hidden).
//!
//! Failure reasons are Java's: a `DeployException` message as it stands, a generic exception as
//! `<SimpleName>: <message>` (`IOException`, `ProcessException`, `IllegalStateException`), and a
//! panic as `처리 중 예외: panic: <message>` (Java: `처리 중 예외: <SimpleName>: <message>`).

use crate::analysis::panic_payload_text;
use crate::claude::{ClaudeExec, tail_utf16};
use crate::config::DeployConfig;
use crate::dns::Cloudflare;
use crate::docker::{self, DeploySpec, Docker, ImageAvailability, route};
use crate::dto::{EnvVar, ResultRequest, TaskClaim};
use crate::mask::SecretMasker;
use crate::parser::java_is_whitespace;
use crate::repo::{GitCache, RepoRef};
use crate::worktree::Worktrees;
use crate::{contract, dockerfile, log, mask, overrides, prebuild};
use std::ffi::OsString;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};

/// Claude output kept in the result log, in UTF-16 units (Java `tail(stdout, 2000)`).
const CLAUDE_TAIL_UNITS: usize = 2000;
/// Java `DeployService.MIN_REGENERATE_TIME`: below this much of the Dockerfile budget left, a
/// missing base image is not regenerated. The runner passes it as
/// [`DeployDeps::min_regenerate_time`].
pub const MIN_REGENERATE_TIME: Duration = Duration::from_secs(60);

/// What a deploy or undeploy needs; built once by the runner.
pub struct DeployDeps<'a> {
    pub worker_id: &'a str,
    pub cache: &'a GitCache,
    pub worktrees: &'a Worktrees,
    pub claude: &'a ClaudeExec,
    pub docker: &'a Docker,
    /// `Some` when `DEPLOY_PUBLIC_DNS_PROVIDER=cloudflare`: register after the health check,
    /// delete after an undeploy.
    pub dns: Option<&'a Cloudflare>,
    pub cfg: &'a DeployConfig,
    /// The shared repo cache folder; the override copies go to its sibling `deploy-override`.
    pub repos_dir: &'a Path,
    /// Environment the claude and prebuild children start from (secrets are removed later).
    pub parent_env: &'a [(OsString, OsString)],
    /// [`MIN_REGENERATE_TIME`] in production; tests shorten it so a budget of seconds can show
    /// that the regeneration only gets what is left.
    pub min_regenerate_time: Duration,
}

/// The worker-log line Java writes after a finished deploy or undeploy has been reported
/// (`WorkerMainLoop.processDeploy` / `processUndeploy`, after `reportTerminal` whatever it
/// returned): `배포 완료: …` / `배포 중지 완료: …`. `None` for a failure or another kind.
pub fn completion_line(task: &TaskClaim, result: &ResultRequest) -> Option<String> {
    match (task.kind.as_str(), result.status.as_str()) {
        ("DEPLOY", "DEPLOYED") => {
            let built = result.head_sha.as_deref().map(short_sha);
            Some(format!(
                "배포 완료: task={} url={} 빌드 커밋={}",
                task.id,
                result.deploy_url.as_deref().unwrap_or("null"),
                built.as_deref().unwrap_or("(모름)")
            ))
        }
        ("UNDEPLOY", "PR_CREATED") => Some(format!("배포 중지 완료: task={}", task.id)),
        _ => None,
    }
}

/// A finished deploy, before it becomes the report.
struct Done {
    url: String,
    container_id: String,
    host_port: u16,
    image: String,
    log: String,
    built_sha: Option<String>,
}

/// Java `DeployException(message, deployLog)`; `log: None` is Java's null log.
struct Failure {
    reason: String,
    log: Option<String>,
}

impl Failure {
    fn new(reason: impl Into<String>, log: &str) -> Failure {
        Failure {
            reason: reason.into(),
            log: Some(log.to_string()),
        }
    }

    /// Java's generic catch around a call that failed with an `IOException`.
    fn io(e: impl std::fmt::Display, log: &str) -> Failure {
        Failure::new(format!("IOException: {e}"), log)
    }

    /// Java's generic catch for the git helpers, whose errors arrive here as text: a non-zero
    /// `requireSuccess` is a `ProcessException`, everything else (fetch, time limit, lock) an
    /// `IOException`.
    fn git(message: &str, log: &str) -> Failure {
        let class = if message.starts_with("process failed (") {
            "ProcessException"
        } else {
            "IOException"
        };
        Failure::new(format!("{class}: {message}"), log)
    }
}

/// Deletes the task's override folder (it holds plaintext secrets) when dropped: on every return
/// of the deploy and on unwinding (Java: `finally`).
struct OverrideDir {
    root: PathBuf,
    task_id: i64,
}

impl Drop for OverrideDir {
    fn drop(&mut self) {
        overrides::cleanup_task_dir(&self.root, self.task_id);
    }
}

/// Java `String.isBlank()`.
fn is_blank(s: &str) -> bool {
    s.chars().all(java_is_whitespace)
}

/// Java `DeployService.shortSha`: the first 7 characters.
fn short_sha(sha: &str) -> String {
    sha.chars().take(7).collect()
}

/// `DEPLOY_FAILED` with the reason and log masked; `log: None` leaves the log out like Java's null.
fn failed(
    worker_id: &str,
    masker: &SecretMasker,
    reason: &str,
    log: Option<&str>,
) -> ResultRequest {
    let mut r = ResultRequest::deploy_failed(
        worker_id,
        &masker.apply(reason),
        &masker.apply(log.unwrap_or("")),
    );
    if log.is_none() {
        r.deploy_log = None;
    }
    r
}

/// A panic inside a deploy or undeploy: logged, reported as `처리 중 예외: panic: <message>`.
fn panicked(
    task: &TaskClaim,
    worker_id: &str,
    masker: &SecretMasker,
    payload: &(dyn std::any::Any + Send),
) -> ResultRequest {
    let message = masker.apply(&panic_payload_text(payload));
    log::error(&format!("작업 처리 중 예외 task={}: {message}", task.id));
    failed(
        worker_id,
        masker,
        &format!("처리 중 예외: panic: {message}"),
        None,
    )
}

/// Runs one deploy; never panics. `relay` gets the live build-log lines (masked, no line break).
pub fn process_deploy(
    task: &TaskClaim,
    deps: &DeployDeps,
    relay: &mut dyn FnMut(&str),
) -> ResultRequest {
    let started = Instant::now();
    let masker = SecretMasker::from_claim(task);
    let mut masked_relay = |line: &str| relay(&masker.apply(line));
    let outcome = catch_unwind(AssertUnwindSafe(|| {
        deploy(task, deps, &masker, &mut masked_relay)
    }));
    let id = deps.worker_id;
    match outcome {
        Ok(Ok(done)) => {
            let duration_ms = i64::try_from(started.elapsed().as_millis()).unwrap_or(i64::MAX);
            ResultRequest::deployed(
                id,
                &done.url,
                &done.container_id,
                i32::from(done.host_port),
                &done.image,
                duration_ms,
                &masker.apply(&done.log),
                done.built_sha.as_deref(),
            )
        }
        Ok(Err(f)) => failed(id, &masker, &f.reason, f.log.as_deref()),
        Err(payload) => panicked(task, id, &masker, payload.as_ref()),
    }
}

/// Stops the task's container, then deletes its public DNS record; never panics.
pub fn process_undeploy(task: &TaskClaim, deps: &DeployDeps) -> ResultRequest {
    let masker = SecretMasker::from_claim(task);
    let id = deps.worker_id;
    match catch_unwind(AssertUnwindSafe(|| stop_container(task.id, deps))) {
        Ok(Ok(())) => {
            ResultRequest::undeployed(id, &format!("container netis-task-{} 중지/제거", task.id))
        }
        Ok(Err(reason)) => failed(id, &masker, &format!("중지 실패: {reason}"), None),
        Err(payload) => panicked(task, id, &masker, payload.as_ref()),
    }
}

/// `docker rm -f`, then the DNS delete (a failure there is only a warning: the Java GC collects
/// the record later). The undeploy step of `process_undeploy`, also used by the close flow.
pub fn stop_container(task_id: i64, deps: &DeployDeps) -> Result<(), String> {
    deps.docker
        .stop(&docker::container_name(task_id))
        .map_err(|e| format!("컨테이너 중지 실패: {e}"))?;
    if let Some(dns) = deps.dns {
        let host = route::hostname(task_id, &deps.cfg.base_domain, &deps.cfg.slug_suffix);
        if let Err(e) = dns.delete(&host) {
            log::warn(&format!(
                "공개 주소 DNS 삭제 실패 (다음 GC에서 재시도): {host} — {e}"
            ));
        }
    }
    Ok(())
}

/// Java `DeployService.deploy` plus the DNS step of `DnsRegisteringDeployTarget.deploy`.
fn deploy(
    task: &TaskClaim,
    deps: &DeployDeps,
    masker: &SecretMasker,
    relay: &mut dyn FnMut(&str),
) -> Result<Done, Failure> {
    let head = match task.head_branch.as_deref() {
        Some(b) if !is_blank(b) => b,
        _ => {
            return Err(Failure {
                reason: "head 브랜치 정보 없음 (PR생성 안 된 task?)".to_string(),
                log: None,
            });
        }
    };
    let mut result_log = String::new();
    let deploy_overrides = task.deploy_overrides.as_ref();
    // a problem with the deploy settings or the chosen connection stops before the fetch
    if let Some(error) = deploy_overrides.and_then(|o| o.error.as_deref()) {
        return Err(Failure::new(error, &result_log));
    }
    let files = deploy_overrides.map(|o| o.files.as_slice()).unwrap_or(&[]);
    let has_files = !files.is_empty();

    // fetch only (checking out the head branch would collide with an implementation worktree);
    // the worktree is a detached checkout of origin/<head>
    let repo_ref = RepoRef::from_snapshot(&task.github_repo, task.git_url.as_deref());
    let key = repo_ref.local_key();
    let checkout = deps
        .cache
        .fetch_only(&repo_ref, head)
        .map_err(|e| Failure::git(&e, &result_log))?;
    let wt = deps
        .worktrees
        .create_for_deploy(deps.cache, &checkout.dir, &key, head, task.id)
        .map_err(|e| Failure::git(&e, &result_log))?;
    // the branch tip is what gets built: image tag and report use it, not the recorded head_sha
    let built_sha = built_commit(deps.cache, &wt, task.head_sha.as_deref(), &mut result_log);
    let dockerfile_path = wt.join("Dockerfile");

    // prebuild before the Dockerfile (the generation prompt names the artifact). All output goes
    // to the relay; the result log keeps only the runner's `[미리 빌드` lines, plus the output
    // tail on failure.
    let staged = match &task.prebuild {
        None => None,
        Some(spec) => {
            let parent = lossy_env(deps.parent_env);
            let mask_line = |line: &str| masker.apply(line);
            let result = {
                let mut sink = |line: &str| {
                    if line.starts_with("[미리 빌드") {
                        result_log.push_str(line);
                        result_log.push('\n');
                    }
                    relay(line);
                };
                prebuild::run_masked(
                    spec,
                    &wt,
                    &deps.cfg.toolchains,
                    deps.cfg.prebuild_timeout,
                    &parent,
                    &mask_line,
                    &mut sink,
                )
            };
            match result {
                Ok(staged) => Some(staged),
                Err(e) => {
                    return Err(Failure::new(
                        e.message,
                        &format!("{result_log}{}", e.log_tail),
                    ));
                }
            }
        }
    };

    // a Dockerfile the prebuild left at the root counts as the repo's (recorded before generating)
    let repo_dockerfile = dockerfile_path.exists();

    if has_files {
        let Some(staged) = &staged else {
            return Err(Failure::new(
                "설정 파일 덮어쓰기는 미리 빌드가 켜진 레포에서만 됩니다",
                &result_log,
            ));
        };
        if !staged.artifact_name.ends_with(".war") {
            return Err(Failure::new(
                format!(
                    "설정 파일 덮어쓰기는 WAR 산출물에만 됩니다: {}",
                    staged.artifact_name
                ),
                &result_log,
            ));
        }
        if repo_dockerfile {
            return Err(Failure::new(
                "레포에 Dockerfile이 있어 설정 파일 덮어쓰기를 붙이지 않습니다 — 배포 DB를 '고르지 않음'으로 바꾸거나 레포 Dockerfile을 빼세요",
                &result_log,
            ));
        }
    }

    if !repo_dockerfile {
        result_log.push_str("[Dockerfile 없음 → claude 생성]\n");
        let section = match (&staged, &task.prebuild) {
            (Some(s), Some(spec)) => Some(prebuild::prompt_section(s, &spec.artifact)),
            _ => None,
        };
        let prompt = dockerfile::build_prompt(
            Some(dockerfile::default_template()),
            &task.github_repo,
            head,
            section.as_deref(),
            has_files,
            None,
        );
        // one dockerfile_timeout for generating and regenerating: the API's stale judgement
        // counts this limit once
        let budget = deps.cfg.dockerfile_timeout;
        let started = Instant::now();
        generate(deps, masker, &prompt, &wt, &mut result_log, budget)?;
        let missing = missing_base_images(deps.docker, &dockerfile_path, &mut result_log)?;
        if !missing.is_empty() {
            let names = missing.join(", ");
            let left = budget.saturating_sub(started.elapsed());
            if left < deps.min_regenerate_time {
                return Err(Failure::new(
                    format!(
                        "베이스 이미지가 레지스트리에 없음: {names} (다시 생성할 시간이 남지 않음)"
                    ),
                    &result_log,
                ));
            }
            result_log.push_str(&format!(
                "[베이스 이미지 없음] {names} → claude 다시 생성\n"
            ));
            let again = format!("{prompt}{}", dockerfile::regenerate_section(&missing));
            generate(deps, masker, &again, &wt, &mut result_log, left)?;
            let still = missing_base_images(deps.docker, &dockerfile_path, &mut result_log)?;
            if !still.is_empty() {
                return Err(Failure::new(
                    format!("베이스 이미지가 레지스트리에 없음: {}", still.join(", ")),
                    &result_log,
                ));
            }
        }
        // after (re)generation, so a regenerated Dockerfile gets it too
        let (localized, appended) =
            dockerfile::append_java_locale(&read_text(&dockerfile_path, &result_log)?);
        if appended {
            write_text(&dockerfile_path, &localized, &result_log)?;
            result_log
                .push_str("[로케일] JAVA_TOOL_OPTIONS=-Duser.language=ko -Duser.country=KR 추가\n");
        } else {
            result_log.push_str("[로케일] Dockerfile이 이미 정함 — 그대로 둠\n");
        }
        if has_files {
            let generated = read_text(&dockerfile_path, &result_log)?;
            if dockerfile::touches_tomcat_context(&generated) {
                return Err(Failure::new(
                    "생성한 Dockerfile이 Tomcat 설정을 직접 바꿨습니다 — 다시 배포하세요",
                    &result_log,
                ));
            }
            let image = dockerfile::final_stage_image(&generated).unwrap_or_default();
            let Some(major) = dockerfile::tomcat_major(&image) else {
                return Err(Failure::new(
                    format!("설정 파일 덮어쓰기는 tomcat 이미지에서만 됩니다: {image}"),
                    &result_log,
                ));
            };
            write_text(
                &dockerfile_path,
                &dockerfile::append_config_override(&generated, major),
                &result_log,
            )?;
            result_log.push_str(&format!("[설정 덮어쓰기] tomcat {major} 블록 추가\n"));
        }
        if staged.as_ref().is_some_and(|s| s.delivery_name.is_some()) {
            let text = read_text(&dockerfile_path, &result_log)?;
            write_text(
                &dockerfile_path,
                &dockerfile::append_artifact_copy(&text),
                &result_log,
            )?;
            result_log.push_str(&format!(
                "[납품 파일] COPY {}/ → {}/ 추가\n",
                prebuild::DELIVERY_STAGE_DIR,
                contract::image_dir_artifact()
            ));
        }
        if staged.is_some() {
            // written after generation: the worker's file wins over one claude may have made
            let ignore = wt.join(".dockerignore");
            let replaced = ignore.exists();
            write_text(
                &ignore,
                dockerfile::dockerignore_for_prebuild(),
                &result_log,
            )?;
            result_log.push_str("[빌드 컨텍스트] .dockerignore를 미리 빌드 산출물만 보내도록 씀");
            if replaced {
                result_log.push_str(" (레포의 .dockerignore 교체)");
            }
            result_log.push('\n');
        }
    } else {
        result_log.push_str("[기존 Dockerfile 사용]\n");
        if staged.as_ref().is_some_and(|s| s.delivery_name.is_some())
            && !prebuild::dockerfile_uses_delivery_stage(&read_text(&dockerfile_path, &result_log)?)
        {
            result_log.push_str(&format!(
                "[경고] Dockerfile이 {}/를 쓰지 않음 — 납품 파일이 이미지에 들어가지 않음\n",
                prebuild::DELIVERY_STAGE_DIR
            ));
        }
    }
    if staged.is_some()
        && !prebuild::dockerfile_uses_stage(&read_text(&dockerfile_path, &result_log)?)
    {
        result_log.push_str(&format!(
            "[경고] Dockerfile이 {}/를 쓰지 않음 — 미리 빌드 산출물이 이미지에 들어가지 않을 수 있음\n",
            prebuild::STAGE_DIR
        ));
    }

    let port = dockerfile::parse_exposed_port(&read_text(&dockerfile_path, &result_log)?)
        .unwrap_or(i32::from(deps.cfg.default_port));
    result_log.push_str(&format!("[containerPort={port}]\n"));
    // Java hands any int to docker, whose run then fails; a port outside u16 stops here
    let Ok(container_port) = u16::try_from(port) else {
        return Err(Failure::new(
            format!("EXPOSE 포트가 범위 밖: {port}"),
            &result_log,
        ));
    };

    // config-file copies: outside the build context (never in the image), put in by
    // create -> cp -> start; the folder goes away when this function ends, whatever happens
    let override_guard = has_files.then(|| OverrideDir {
        root: overrides::override_root(deps.repos_dir),
        task_id: task.id,
    });
    let override_dir = match (&override_guard, &staged) {
        (Some(guard), Some(staged)) => {
            let dir = overrides::prepare_task_dir(&guard.root, task.id)
                .map_err(|e| Failure::io(e, &result_log))?;
            let war = wt.join(prebuild::STAGE_DIR).join(&staged.artifact_name);
            overrides::write_overrides(&war, files, &dir)
                .map_err(|e| Failure::new(e.deploy_reason(), &result_log))?;
            Some(dir)
        }
        _ => None,
    };

    // with deploy overrides their env list is the final one (even when empty)
    let env = env_for(match deploy_overrides {
        Some(o) => &o.env,
        None => &task.env_vars,
    });
    result_log.push_str(&format!("[env 주입: {}개 키]\n", env.len()));
    if let Some(summary) = deploy_overrides.and_then(|o| o.summary.as_deref()) {
        result_log.push_str(&format!("[DB 연결] {summary}\n"));
    }

    // image tag and NETIS_GIT_SHA name the same commit: the built one, else the recorded one
    let image_sha = built_sha.clone().or_else(|| task.head_sha.clone());
    let spec = DeploySpec {
        task_id: task.id,
        context_dir: wt.clone(),
        image: docker::image_name(task.id, image_sha.as_deref()),
        container: docker::container_name(task.id),
        container_port,
        env,
        labels: vec![("netis-maker.task".to_string(), task.id.to_string())],
        build_args: match image_sha.as_deref() {
            Some(sha) if !is_blank(sha) => vec![("NETIS_GIT_SHA".to_string(), sha.to_string())],
            _ => Vec::new(),
        },
        override_dir,
    };

    let deployed = deps.docker.deploy(&spec, masker, relay).map_err(|f| {
        // Ruling 8: the docker log only when the failure is not a generic exception; the
        // tried-ports line always
        let mut log = result_log.clone();
        if f.exception.is_none() {
            log.push_str(&f.log);
        }
        if let Some(note) = &f.conflict_note {
            log.push_str(note);
            log.push('\n');
        }
        Failure {
            reason: f.reason(),
            log: Some(log),
        }
    })?;
    let mut target_log = deployed.log;

    // DNS only after the health check passed; a failed registration takes the container down
    // (an address that never opens must not be reported as deployed)
    if let Some(dns) = deps.dns {
        let host = route::hostname(task.id, &deps.cfg.base_domain, &deps.cfg.slug_suffix);
        if let Err(e) = dns.upsert(&host) {
            let line = format!("[공개 주소 DNS 등록 실패: {host} — {e}]");
            relay(&line);
            if let Err(stop) = deps.docker.stop(&spec.container) {
                log::warn(&format!(
                    "DNS 등록 실패 후 컨테이너 정리 실패 ({}): {stop}",
                    spec.container
                ));
            }
            return Err(Failure::new(
                format!("공개 주소 DNS 등록 실패: {e}"),
                &format!("{result_log}{target_log}\n{line}\n"),
            ));
        }
        let line = format!("[공개 주소 DNS 등록: {host}]");
        relay(&line);
        target_log = format!("{target_log}\n{line}\n");
    }

    // the container runs from the image: the build context is not needed any more
    deps.worktrees
        .discard_deploy(deps.cache, &checkout.dir, &key, task.id);
    Ok(Done {
        url: deployed.url,
        container_id: deployed.container_id,
        host_port: deployed.host_port,
        image: spec.image,
        log: format!("{result_log}{target_log}"),
        built_sha,
    })
}

/// Java `DeployService.builtCommit`: the worktree's `HEAD` (40 characters, lower case) and the
/// `[빌드 커밋]` line; when it differs from the recorded head_sha the line says so. Unreadable:
/// a warning, the fallback line, and `None` (the recorded head_sha tags the image).
fn built_commit(
    cache: &GitCache,
    wt: &Path,
    recorded: Option<&str>,
    result_log: &mut String,
) -> Option<String> {
    let sha = cache.rev_parse_head(wt).and_then(|s| {
        let s = s.to_lowercase();
        if s.encode_utf16().count() == 40 {
            Ok(s)
        } else {
            Err(format!("40자 커밋이 아님: {s}"))
        }
    });
    match sha {
        Ok(sha) => {
            result_log.push_str(&format!("[빌드 커밋] {}", short_sha(&sha)));
            let recorded = recorded
                .map(|r| r.trim().to_lowercase())
                .unwrap_or_default();
            if !recorded.is_empty() && !sha.starts_with(&recorded) {
                result_log.push_str(&format!(
                    " — 기록된 head_sha는 {}, 브랜치 끝을 빌드",
                    short_sha(&recorded)
                ));
            }
            result_log.push('\n');
            Some(sha)
        }
        Err(e) => {
            log::warn(&format!(
                "빌드 커밋 확인 실패(기록된 head_sha로 이미지 태그): {} ({})",
                wt.display(),
                mask::mask(&e)
            ));
            result_log.push_str("[빌드 커밋] 확인 못 함 — 기록된 head_sha로 이미지 태그\n");
            None
        }
    }
}

/// One claude run that must leave a `Dockerfile` in the worktree. The output tail goes to the
/// result log either way; every cut (claude's stderr tail, this 2000-unit tail) comes after the
/// masking.
fn generate(
    deps: &DeployDeps,
    masker: &SecretMasker,
    prompt: &str,
    wt: &Path,
    result_log: &mut String,
    timeout: Duration,
) -> Result<(), Failure> {
    let exec = deps
        .claude
        .exec_skip_permissions_masked(prompt, wt, timeout, deps.parent_env, &|text| {
            masker.apply(text)
        })
        .map_err(|e| Failure::io(e, result_log))?;
    let (tail, cut) = tail_utf16(&masker.apply(&exec.stdout), CLAUDE_TAIL_UNITS);
    if cut {
        result_log.push('…');
    }
    result_log.push_str(&tail);
    result_log.push('\n');
    if exec.exit_code != 0 {
        return Err(Failure::new(
            format!("Dockerfile 생성 claude exit={}", exec.exit_code),
            result_log,
        ));
    }
    if !wt.join("Dockerfile").exists() {
        return Err(Failure::new(
            "claude가 Dockerfile을 생성하지 못함",
            result_log,
        ));
    }
    Ok(())
}

/// Checks the generated Dockerfile's `FROM` images, writes one `[베이스 이미지]` line and returns
/// the images the registry surely lacks ("could not check" passes: the build decides).
fn missing_base_images(
    docker: &Docker,
    dockerfile_path: &Path,
    result_log: &mut String,
) -> Result<Vec<String>, Failure> {
    let images = dockerfile::parse_base_images(&read_text(dockerfile_path, result_log)?);
    let mut missing = Vec::new();
    if images.is_empty() {
        return Ok(missing);
    }
    let mut parts = Vec::with_capacity(images.len());
    for image in images {
        let availability = docker.check_image(&image);
        let word = match availability {
            ImageAvailability::Present => "있음",
            ImageAvailability::Missing => "없음",
            ImageAvailability::Unknown => "확인 못 함",
        };
        parts.push(format!("{image}={word}"));
        if availability == ImageAvailability::Missing {
            missing.push(image);
        }
    }
    result_log.push_str(&format!("[베이스 이미지] {}\n", parts.join(", ")));
    Ok(missing)
}

/// `docker -e` pairs in order: blank keys skipped, a repeated key keeps its first place and takes
/// the last value (Java `LinkedHashMap.put`).
fn env_for(vars: &[EnvVar]) -> Vec<(String, String)> {
    let mut env: Vec<(String, String)> = Vec::new();
    for var in vars.iter().filter(|v| !is_blank(&v.key)) {
        match env.iter_mut().find(|(k, _)| *k == var.key) {
            Some(slot) => slot.1 = var.value.clone(),
            None => env.push((var.key.clone(), var.value.clone())),
        }
    }
    env
}

/// The parent environment as text for [`prebuild::run_masked`] (its signature); a non-Unicode
/// entry becomes U+FFFD there, which only a Windows unpaired surrogate can produce.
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

fn read_text(path: &Path, result_log: &str) -> Result<String, Failure> {
    std::fs::read_to_string(path).map_err(|e| Failure::io(e, result_log))
}

fn write_text(path: &Path, text: &str, result_log: &str) -> Result<(), Failure> {
    std::fs::write(path, text).map_err(|e| Failure::io(e, result_log))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn var(key: &str, value: &str) -> EnvVar {
        EnvVar {
            key: key.to_string(),
            value: value.to_string(),
            secret: false,
        }
    }

    #[test]
    fn env_keeps_first_place_and_last_value_and_skips_blank_keys() {
        let env = env_for(&[
            var("A", "1"),
            var(" \t", "x"),
            var("B", "2"),
            var("A", "3"),
            var("", "y"),
        ]);
        assert_eq!(
            env,
            [
                ("A".to_string(), "3".to_string()),
                ("B".to_string(), "2".to_string())
            ]
        );
    }

    #[test]
    fn git_errors_get_the_java_exception_names() {
        assert_eq!(
            Failure::git("process failed (128): git worktree add", "").reason,
            "ProcessException: process failed (128): git worktree add"
        );
        for msg in [
            "git failed (128): fatal: x",
            "process timeout (600s): git fetch",
            "repo lock timeout (60s): acme/widgets",
        ] {
            assert_eq!(Failure::git(msg, "").reason, format!("IOException: {msg}"));
        }
    }

    #[test]
    fn short_sha_is_seven_characters_or_less() {
        assert_eq!(short_sha("0123456789abcdef"), "0123456");
        assert_eq!(short_sha("abc"), "abc");
    }

    fn claim(kind: &str) -> TaskClaim {
        serde_json::from_value(serde_json::json!({"id": 42, "kind": kind})).unwrap()
    }

    #[test]
    fn completion_lines_are_java_texts_for_successes_only() {
        let sha = "abcdef0123456789abcdef0123456789abcdef01";
        let deployed = |built: Option<&str>| {
            ResultRequest::deployed(
                "w",
                "http://h.example.test:19000",
                "c1",
                19000,
                "netis-task-42:abcdef0",
                5,
                "log",
                built,
            )
        };
        assert_eq!(
            completion_line(&claim("DEPLOY"), &deployed(Some(sha))).as_deref(),
            Some("배포 완료: task=42 url=http://h.example.test:19000 빌드 커밋=abcdef0")
        );
        assert_eq!(
            completion_line(&claim("DEPLOY"), &deployed(None)).as_deref(),
            Some("배포 완료: task=42 url=http://h.example.test:19000 빌드 커밋=(모름)")
        );
        assert_eq!(
            completion_line(
                &claim("UNDEPLOY"),
                &ResultRequest::undeployed("w", "container netis-task-42 중지/제거")
            )
            .as_deref(),
            Some("배포 중지 완료: task=42")
        );
        let failed = ResultRequest::deploy_failed("w", "r", "");
        assert_eq!(completion_line(&claim("DEPLOY"), &failed), None);
        assert_eq!(completion_line(&claim("UNDEPLOY"), &failed), None);
        let analysis = ResultRequest {
            worker_id: "w".to_string(),
            status: "COMPLETED".to_string(),
            ..ResultRequest::default()
        };
        assert_eq!(completion_line(&claim("ANALYSIS"), &analysis), None);
    }
}
