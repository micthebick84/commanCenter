//! Close artifact step (Java `ArtifactPublisher`): copy the delivery file out of the deployed
//! image with docker (`create --entrypoint true` + `cp`), pick the right file, hash it in buffers
//! and stream it to the API.
//!
//! Docker runs through [`Docker::run_plain`] (so `DOCKER_HOST` is inherited and a remote daemon
//! copies the file to this PC). The picking rules take a docker-call closure, so the Java golden
//! cases can replay them without a process.
//!
//! Failure texts are the Java ones (`산출물: ...`; an API error is Java `WorkerHttpClient`'s
//! `서버 응답 <status>: <body>`, stripped). Differences, by design: the API error body is masked
//! with [`mask_note`] before it is cut to 300 UTF-16 units (rulings F6/F7), and docker output is
//! masked with [`mask_note`] (URL credentials and bare tokens) where Java masks URL credentials
//! only.

use crate::api::{ApiClient, ApiError};
use crate::config::CloseConfig;
use crate::contract::{close_text, image_dir_artifact};
use crate::docker::{self, Docker};
use crate::dto::{ArtifactInfo, TaskClaim};
use crate::log;
use crate::mask::mask_note;
use crate::parser::java_is_whitespace;
use sha2::{Digest, Sha256};
use std::fs::File;
use std::io::Read;
use std::path::Path;
use std::time::Duration;

/// Time limit of every docker call except `cp` (Java `SHORT_TIMEOUT_SECONDS`).
const SHORT_TIMEOUT: Duration = Duration::from_secs(120);
/// Hash buffer: the file is never read as a whole.
const HASH_BUFFER: usize = 64 * 1024;
const TAIL_UNITS: usize = 300;
const ERROR_BODY_UNITS: usize = 300;
/// Allowed delivery file extensions, longest first (Java `ArtifactNames`).
const EXTENSIONS: [&str; 5] = ["tar.gz", "tgz", "zip", "war", "jar"];
/// Human readable list of [`EXTENSIONS`] (Java `ArtifactNames.ALLOWED_LABEL`).
const ALLOWED_LABEL: &str = ".war·.jar·.zip·.tar.gz·.tgz";

/// The stored artifact and whether it was already stored before this call (a retry that died
/// after the upload but before the progress report).
#[derive(Debug, Clone, PartialEq)]
pub struct Published {
    pub info: ArtifactInfo,
    pub reused: bool,
}

/// What a docker call answered (stdout and stderr merged).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DockerOut {
    pub exit_code: i32,
    pub output: String,
}

/// One docker call: arguments without the word `docker`, time limit. `Err` is the reason the call
/// could not run or timed out (spawn failure, `process timeout (..)`), not a non-zero exit.
pub type DockerRun<'a> = dyn FnMut(&[String], Duration) -> Result<DockerOut, String> + 'a;

// ---- publish -------------------------------------------------------------------------------

/// Looks for an already stored artifact, else copies the file out of the task's image and uploads
/// it. `work_dir` is the task's close folder (`<close>/task-<id>`): the file goes to its
/// `artifact` sub-folder, which is removed again, and `work_dir` itself when that leaves it empty
/// (the note step may keep files in it). The temporary container is removed on success and on
/// failure. The error is the final close-failure reason.
pub fn publish(
    task: &TaskClaim,
    docker: &Docker,
    api: &ApiClient,
    cfg: &CloseConfig,
    work_dir: &Path,
) -> Result<Published, String> {
    let mut run = |args: &[String], timeout: Duration| -> Result<DockerOut, String> {
        docker
            .run_plain(args, timeout)
            .map(|out| DockerOut {
                exit_code: out.exit_code,
                output: out.output,
            })
            .map_err(|e| e.message().to_string())
    };
    publish_with(task, &mut run, api, cfg, work_dir)
}

fn publish_with(
    task: &TaskClaim,
    run: &mut DockerRun<'_>,
    api: &ApiClient,
    cfg: &CloseConfig,
    work_dir: &Path,
) -> Result<Published, String> {
    match api.get_artifact(task.id) {
        // Died after the upload, before the progress report: do not copy the image again.
        Ok(Some(info)) => return Ok(Published { info, reused: true }),
        Ok(None) => {}
        Err(e) => {
            return Err(format!(
                "{}{}",
                close_text("산출물: 보관 여부 조회 실패: "),
                cut_utf16(&mask_note(&e.to_string()), ERROR_BODY_UNITS)
            ));
        }
    }

    let image = image_name(task);
    inspect_image(&image, run)?;
    let path = resolve_path(task, &image, &cfg.artifact_search_dirs, run)?;
    let name = file_name(task, &path);

    let artifact_dir = work_dir.join("artifact");
    let target = Target {
        image: &image,
        path: &path,
        name: &name,
        dir: &artifact_dir,
    };
    let result = copy_and_upload(task, run, api, cfg, &target);
    if let Err(e) = std::fs::remove_dir_all(&artifact_dir)
        && e.kind() != std::io::ErrorKind::NotFound
    {
        log::warn(&format!(
            "산출물 작업 폴더 정리 실패: {} ({e})",
            artifact_dir.display()
        ));
    }
    // Only an empty close/task-<id>: files of the note step keep it, a missing folder is fine.
    let _ = std::fs::remove_dir(work_dir);
    result.map(|info| Published {
        info,
        reused: false,
    })
}

/// What is copied where.
struct Target<'a> {
    image: &'a str,
    path: &'a str,
    name: &'a str,
    dir: &'a Path,
}

fn copy_and_upload(
    task: &TaskClaim,
    run: &mut DockerRun<'_>,
    api: &ApiClient,
    cfg: &CloseConfig,
    t: &Target<'_>,
) -> Result<ArtifactInfo, String> {
    let io_failure = |e: std::io::Error| {
        format!(
            "{}{}",
            close_text("산출물: 임시 파일 처리 실패 — "),
            detail(&e.to_string())
        )
    };
    std::fs::create_dir_all(t.dir).map_err(io_failure)?;
    let local = t.dir.join(t.name);
    copy_out(
        task.id,
        t.image,
        t.path,
        &local,
        cfg.artifact_copy_timeout,
        run,
    )?;
    let sha = {
        let mut file = File::open(&local).map_err(io_failure)?;
        sha256_hex(&mut file).map_err(io_failure)?
    };
    let source = format!("{}:{}", t.image, t.path);
    upload(
        api,
        task.id,
        t.name,
        &source,
        &local,
        &sha,
        cfg.artifact_upload_timeout,
    )
}

/// Streams the file to the API; every failure becomes the close-failure reason (a rejection and
/// a broken connection read the same).
fn upload(
    api: &ApiClient,
    task_id: i64,
    name: &str,
    source: &str,
    local: &Path,
    sha: &str,
    timeout: Duration,
) -> Result<ArtifactInfo, String> {
    let failure = |why: String| format!("{}{why}", close_text("산출물: 업로드 실패 — "));
    let mut file = File::open(local).map_err(|e| failure(detail(&e.to_string())))?;
    api.put_artifact(task_id, name, Some(source), sha, &mut file, timeout)
        .map_err(|e| failure(upload_failure(&e, timeout)))
}

/// Why an upload failed, after the Java text: connect and request timeouts, `서버 응답 <status>:
/// <body>` (stripped), anything else its own message. Masked first, cut to 300 units afterwards.
pub fn upload_failure(e: &ApiError, timeout: Duration) -> String {
    match e {
        ApiError::Transport(msg) if msg.starts_with("timeout: connect") => {
            close_text("API 서버 연결 시간 초과").to_string()
        }
        ApiError::Transport(msg) if msg.starts_with("timeout: ") => format!(
            "{}{}{}",
            close_text("시간 초과("),
            timeout.as_secs(),
            close_text("초)")
        ),
        ApiError::Client { status, body } | ApiError::Server { status, body } => {
            // Java `WorkerHttpClient` builds `서버 응답 <status>: <body cut to 300>` and `detail`
            // strips the whole text: a blank body leaves no trailing space.
            let text = format!(
                "{}{status}: {}",
                close_text("서버 응답 "),
                cut_utf16(&mask_note(body), ERROR_BODY_UNITS)
            );
            java_strip(&text).to_string()
        }
        ApiError::Transport(msg) => cut_utf16(&mask_note(msg.trim()), ERROR_BODY_UNITS),
    }
}

// ---- docker steps --------------------------------------------------------------------------

/// `netis-task-<id>:<first 7 of head_sha | latest>` (`DeployService.imageName`).
pub fn image_name(task: &TaskClaim) -> String {
    docker::image_name(task.id, task.head_sha.as_deref())
}

/// One docker call; a spawn failure or timeout is the close-failure reason.
fn call(run: &mut DockerRun<'_>, args: &[&str], timeout: Duration) -> Result<DockerOut, String> {
    let args: Vec<String> = args.iter().map(|a| a.to_string()).collect();
    run(&args, timeout).map_err(|why| {
        format!(
            "{}{}{}{}",
            close_text("산출물: docker "),
            args[0],
            close_text(" 실패: "),
            detail(&why)
        )
    })
}

/// The task's image must exist. Only "no such image/object" is told as a missing image: a daemon
/// that is down or an ssh error exits the same way and must not lead to the irreversible
/// "close without artifact" choice.
pub fn inspect_image(image: &str, run: &mut DockerRun<'_>) -> Result<(), String> {
    let r = call(
        run,
        &["image", "inspect", "--format", "{{.Id}}", image],
        SHORT_TIMEOUT,
    )?;
    if r.exit_code == 0 {
        return Ok(());
    }
    let lower = r.output.to_lowercase();
    if lower.contains("no such image") || lower.contains("no such object") {
        return Err(format!(
            "{}{image}{}",
            close_text("산출물: 이미지 없음("),
            close_text(") — 재시도하거나 '산출물 없이 마무리'")
        ));
    }
    let why = tail(&collapse_whitespace(&r.output));
    Err(format!(
        "{}{image}{}{}{}",
        close_text("산출물: docker 이미지 확인 실패("),
        close_text(")"),
        why_suffix(&why),
        close_text(" — 데몬 상태를 확인하고 재시도")
    ))
}

/// ` — <why>`, nothing when `why` is blank.
fn why_suffix(why: &str) -> String {
    if is_blank(why) {
        String::new()
    } else {
        format!("{}{why}", close_text(" — "))
    }
}

/// Path of the delivery file in the image: catalog path, else the one file directly in the
/// delivery folder, else the one WAR or JAR in `search_dirs`. The folder is looked at first: an
/// image can hold a deploy WAR and the delivery zip together.
pub fn resolve_path(
    task: &TaskClaim,
    image: &str,
    search_dirs: &[String],
    run: &mut DockerRun<'_>,
) -> Result<String, String> {
    let dir = image_dir_artifact();
    let catalog = task
        .close_artifact
        .as_ref()
        .and_then(|spec| spec.path.as_deref())
        .filter(|p| !is_blank(p));
    let path = match catalog {
        Some(p) => java_trim(p).to_string(),
        None => {
            let probe = call(
                run,
                &[
                    "run",
                    "--rm",
                    "--entrypoint",
                    "find",
                    image,
                    dir,
                    "-mindepth",
                    "1",
                    "-maxdepth",
                    "1",
                    "-type",
                    "f",
                ],
                SHORT_TIMEOUT,
            )?;
            let bundle = bundle_files(&probe.output);
            // Only "folder missing" and "no find" mean no delivery folder; a daemon or ssh error
            // must not let one WAR of an image with a delivery zip be stored silently.
            if probe.exit_code != 0 && bundle.is_empty() && !bundle_absent(&probe.output) {
                let why = tail(&collapse_whitespace(&probe.output));
                return Err(format!(
                    "{}{}{}",
                    close_text("산출물: 납품 폴더 확인 실패"),
                    why_suffix(&why),
                    close_text(" — 데몬 상태를 확인하고 재시도")
                ));
            }
            if bundle.len() > 1 {
                return Err(format!(
                    "{}{dir}{}{}{}{}",
                    close_text("산출물: "),
                    close_text("/에 파일이 여러 개입니다 — 하나만 두거나 "),
                    close_text("카탈로그에 경로를 지정하세요(후보: "),
                    bundle.join(close_text(", ")),
                    close_text(")")
                ));
            }
            match bundle.into_iter().next() {
                Some(one) => one,
                None => search_war_or_jar(image, search_dirs, run)?,
            }
        }
    };
    if extension(&path).is_none() {
        return Err(format!(
            "{}{ALLOWED_LABEL}{}{path}",
            close_text("산출물: "),
            close_text("만 보관합니다: ")
        ));
    }
    Ok(path)
}

/// The delivery folder is empty: the one WAR or JAR in the search folders.
fn search_war_or_jar(
    image: &str,
    search_dirs: &[String],
    run: &mut DockerRun<'_>,
) -> Result<String, String> {
    let mut args: Vec<&str> = vec!["run", "--rm", "--entrypoint", "find", image];
    args.extend(search_dirs.iter().map(String::as_str));
    args.extend([
        "-maxdepth",
        "2",
        "-type",
        "f",
        "(",
        "-name",
        "*.war",
        "-o",
        "-name",
        "*.jar",
        ")",
    ]);
    let found = candidates(&call(run, &args, SHORT_TIMEOUT)?.output);
    if found.len() != 1 {
        return Err(format!(
            "{}{}{}",
            close_text(
                "산출물: 경로를 정할 수 없습니다 — 레포 카탈로그에 이미지 안 산출물 경로를 지정하세요(후보: "
            ),
            if found.is_empty() {
                close_text("없음").to_string()
            } else {
                found.join(close_text(", "))
            },
            close_text(")")
        ));
    }
    Ok(found.into_iter().next().unwrap_or_default())
}

/// `docker create` a stopped container, `docker cp` the file out, always remove the container.
fn copy_out(
    task_id: i64,
    image: &str,
    path: &str,
    local: &Path,
    copy_timeout: Duration,
    run: &mut DockerRun<'_>,
) -> Result<(), String> {
    let container = format!("netis-artifact-{task_id}");
    // Left over from an earlier attempt: fails when there is none, which is fine.
    call(run, &["rm", "-f", &container], SHORT_TIMEOUT)?;
    let result = (|| {
        let c = call(
            run,
            &[
                "create",
                "--name",
                &container,
                "--entrypoint",
                "true",
                image,
            ],
            SHORT_TIMEOUT,
        )?;
        if c.exit_code != 0 {
            return Err(format!(
                "{}{}",
                close_text("산출물: 임시 컨테이너 생성 실패: "),
                tail(&c.output)
            ));
        }
        let source = format!("{container}:{path}");
        let cp = call(
            run,
            &["cp", &source, &local.to_string_lossy()],
            copy_timeout,
        )?;
        if cp.exit_code != 0 || !local.is_file() {
            return Err(format!(
                "{}{path}{}{}",
                close_text("산출물: 이미지에서 꺼내기 실패("),
                close_text("): "),
                tail(&cp.output)
            ));
        }
        Ok(())
    })();
    if let Err(e) = call(run, &["rm", "-f", &container], SHORT_TIMEOUT) {
        log::warn(&format!("임시 컨테이너 정리 실패: {container} {e}"));
    }
    result
}

// ---- picking rules (Java static helpers) -----------------------------------------------------

/// `{last part of the repo path}-task-{id}-{sha7}.{extension, lower case}`; characters outside
/// `A-Za-z0-9._-` become `_` (per UTF-16 unit like Java), a blank or dot-leading part gets a
/// `repo` prefix, the part is cut to 100 units. Only for a path whose extension is allowed.
pub fn file_name(task: &TaskClaim, path: &str) -> String {
    let repo = task.github_repo.as_str();
    let last = repo.rsplit('/').next().unwrap_or(repo);
    let mut last: String = last
        .encode_utf16()
        .map(|u| match u8::try_from(u) {
            Ok(b) if b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'-') => char::from(b),
            _ => '_',
        })
        .collect();
    if last.is_empty() || last.starts_with('.') {
        last = format!("repo{last}");
    }
    let last: String = last.chars().take(100).collect();
    let ext = extension(path).unwrap_or_default();
    // `DeployService.shortSha`: the first 7 units of the sha, `latest` when there is none.
    let tag = docker::image_name(task.id, task.head_sha.as_deref());
    let sha7 = tag.rsplit(':').next().unwrap_or_default();
    format!("{last}-task-{}-{sha7}.{ext}", task.id)
}

/// Extension of a delivery file name (lower case), `None` outside the allowed list.
fn extension(name: &str) -> Option<&'static str> {
    let lower = name.to_lowercase();
    EXTENSIONS
        .into_iter()
        .find(|e| lower.ends_with(&format!(".{e}")))
}

/// Whether a failed delivery-folder `find` says "folder missing" or "no find in the image".
pub fn bundle_absent(output: &str) -> bool {
    let lower = output.to_lowercase();
    lower.contains("no such file or directory") || lower.contains("executable file not found")
}

/// Lines of the delivery-folder `find` output that are paths under the folder, each once.
pub fn bundle_files(stdout: &str) -> Vec<String> {
    let prefix = format!("{}/", image_dir_artifact());
    distinct(
        java_lines(stdout)
            .into_iter()
            .map(java_strip)
            .filter(|l| l.starts_with(&prefix)),
    )
}

/// Lines of the WAR/JAR `find` output that are absolute `.war` / `.jar` paths, each once.
pub fn candidates(stdout: &str) -> Vec<String> {
    distinct(
        java_lines(stdout)
            .into_iter()
            .map(java_strip)
            .filter(|l| l.starts_with('/') && (l.ends_with(".war") || l.ends_with(".jar"))),
    )
}

fn distinct<'a>(lines: impl Iterator<Item = &'a str>) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    for l in lines {
        if !out.iter().any(|o| o == l) {
            out.push(l.to_string());
        }
    }
    out
}

// ---- hashing -------------------------------------------------------------------------------

/// SHA-256 (lower-case hex) of everything `reader` yields, read in 64 KiB buffers.
pub fn sha256_hex(reader: &mut dyn Read) -> std::io::Result<String> {
    let mut hasher = Sha256::new();
    let mut buf = vec![0u8; HASH_BUFFER];
    loop {
        match reader.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => hasher.update(&buf[..n]),
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => {}
            Err(e) => return Err(e),
        }
    }
    Ok(hasher
        .finalize()
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect())
}

// ---- Java string helpers ---------------------------------------------------------------------

/// Java `String.lines()`: breaks at `\n`, `\r\n` and lone `\r`, no trailing empty line.
fn java_lines(s: &str) -> Vec<&str> {
    let mut lines = Vec::new();
    let mut start = 0;
    let mut chars = s.char_indices().peekable();
    while let Some((i, c)) = chars.next() {
        if c == '\n' || c == '\r' {
            lines.push(&s[start..i]);
            start = i + 1;
            if c == '\r' && matches!(chars.peek(), Some(&(_, '\n'))) {
                chars.next();
                start = i + 2;
            }
        }
    }
    if start < s.len() {
        lines.push(&s[start..]);
    }
    lines
}

/// Java `String.strip()` (`Character.isWhitespace`).
fn java_strip(s: &str) -> &str {
    s.trim_matches(java_is_whitespace)
}

/// Java `String.trim()`: everything up to U+0020.
fn java_trim(s: &str) -> &str {
    s.trim_matches(|c: char| c <= ' ')
}

/// Java `String.isBlank()`.
fn is_blank(s: &str) -> bool {
    s.chars().all(java_is_whitespace)
}

/// Java `replaceAll("\\s+", " ")` (ASCII whitespace only).
fn collapse_whitespace(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let mut in_run = false;
    for c in s.chars() {
        if matches!(c, ' ' | '\t' | '\n' | '\u{B}' | '\u{C}' | '\r') {
            if !in_run {
                out.push(' ');
            }
            in_run = true;
        } else {
            out.push(c);
            in_run = false;
        }
    }
    out
}

/// Java `tail`: stripped, masked first, then the last 300 UTF-16 units behind a `…`.
fn tail(s: &str) -> String {
    let masked = mask_note(java_strip(s));
    let (kept, cut) = crate::claude::tail_utf16(&masked, TAIL_UNITS);
    if cut {
        format!("{}{kept}", close_text("…"))
    } else {
        kept
    }
}

/// Why a call failed: the message, stripped and masked (Java `detail`).
fn detail(message: &str) -> String {
    mask_note(java_strip(message))
}

/// The first `max` UTF-16 units of `s` (a split surrogate pair is dropped).
fn cut_utf16(s: &str, max: usize) -> String {
    let mut units = 0;
    for (idx, ch) in s.char_indices() {
        units += ch.len_utf16();
        if units > max {
            return s[..idx].to_string();
        }
    }
    s.to_string()
}
