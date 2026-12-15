//! Deploy prebuild (Java `DeployPrebuilder`): runs the catalog's build command in the deploy
//! worktree with a toolchain environment and without the stack secrets, picks exactly one
//! artifact, and stages it (plus an optional delivery file) under `.netis-prebuild/`.
//!
//! The golden file `contract/cases/prebuild.json` pins the pure helpers.
//!
//! The output buffer ([`append_bounded`], [`tail`]) is a `Vec<u16>` because Java's lengths and
//! cuts are in UTF-16 code units.

use crate::config::Toolchain;
use crate::dockerfile;
use crate::dto::PrebuildSpec;
use crate::{contract, proc};
use std::collections::BTreeMap;
use std::ffi::OsString;
use std::fs;
use std::path::{Component, Path, PathBuf};
use std::process::Command;
use std::time::Duration;

/// Staging folder below the worktree root.
pub const STAGE_DIR: &str = ".netis-prebuild";
/// Where the build command may leave one delivery file.
pub const DELIVERY_SOURCE_DIR: &str = ".netis-artifact";
/// Staging folder of the delivery file.
pub const DELIVERY_STAGE_DIR: &str = ".netis-prebuild/artifact";
/// Allowed delivery extensions as shown to people (`ArtifactNames.ALLOWED_LABEL`).
pub const ALLOWED_LABEL: &str = ".war·.jar·.zip·.tar.gz·.tgz";
/// Longest first, so `tar.gz` is seen before the others (`ArtifactNames.EXTENSIONS`).
const EXTENSIONS: [&str; 5] = ["tar.gz", "tgz", "zip", "war", "jar"];

const LOG_TAIL_UNITS: usize = 8000;
const BUFFER_MAX_UNITS: usize = 64_000;
const MAX_LISTED: usize = 5;

/// What was staged. `delivery_name` is the staged delivery file, if any.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Staged {
    pub artifact_name: String,
    /// Size of the staged artifact in bytes.
    pub size_bytes: u64,
    /// Artifact path relative to the worktree, with `/` separators.
    pub source_relative: String,
    pub delivery_name: Option<String>,
}

/// Prebuild failure: `message` is the deploy-failure reason, `log_tail` goes to the deploy log.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PrebuildError {
    pub message: String,
    pub log_tail: String,
}

impl PrebuildError {
    fn bare(message: impl Into<String>) -> PrebuildError {
        PrebuildError {
            message: message.into(),
            log_tail: String::new(),
        }
    }

    fn with_tail(message: impl Into<String>, buf: &[u16]) -> PrebuildError {
        PrebuildError {
            message: message.into(),
            log_tail: tail(buf),
        }
    }
}

impl std::fmt::Display for PrebuildError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.message)
    }
}

impl std::error::Error for PrebuildError {}

/// Java `String.trim()`: drops every char up to U+0020 at both ends.
fn java_trim(s: &str) -> &str {
    s.trim_matches(|c: char| c <= ' ')
}

// ---- pure helpers ------------------------------------------------------------------------

/// Toolchain env: `JAVA_HOME=home`, `PATH = home/bin + tc.path pieces + current PATH` (blank
/// pieces dropped), joined by `sep`. The home keeps the separator style it was written in
/// (backslashes only when it has no `/`); trailing separators are cut (but a lone one stays).
pub fn toolchain_env(
    tc: &Toolchain,
    current_path: Option<&str>,
    sep: &str,
) -> Vec<(String, String)> {
    let mut home = java_trim(&tc.java_home).to_string();
    let path_sep = if home.contains('\\') && !home.contains('/') {
        "\\"
    } else {
        "/"
    };
    while home.chars().count() > 1 && (home.ends_with('/') || home.ends_with('\\')) {
        home.pop();
    }

    let mut parts = vec![format!("{home}{path_sep}bin")];
    parts.extend(
        tc.path
            .iter()
            .map(|p| java_trim(p))
            .filter(|p| !p.is_empty())
            .map(str::to_string),
    );
    if let Some(cur) = current_path
        && !cur.trim().is_empty()
    {
        parts.push(cur.to_string());
    }
    vec![
        ("JAVA_HOME".to_string(), home),
        ("PATH".to_string(), parts.join(sep)),
    ]
}

/// The command for the worker's OS shell. `/d` skips AutoRun, `/s` fixes the quote rule (only
/// the outer pair of quotes is stripped), so on Windows the command is wrapped in one pair.
pub fn shell_command(command: &str, windows: bool) -> Vec<String> {
    let v = if windows {
        vec!["cmd.exe", "/d", "/s", "/c"]
    } else {
        vec!["sh", "-c"]
    };
    let mut out: Vec<String> = v.into_iter().map(str::to_string).collect();
    out.push(if windows {
        format!("\"{command}\"")
    } else {
        command.to_string()
    });
    out
}

/// `[미리 빌드 산출물] src (x.xMB) → .netis-prebuild/name`.
pub fn artifact_staged_line(source_relative: &str, size_bytes: u64, file_name: &str) -> String {
    format!(
        "[미리 빌드 산출물] {source_relative} ({}MB) → {STAGE_DIR}/{file_name}",
        format_mb(size_bytes)
    )
}

/// `%.1f` of `bytes / 1 MiB` with Java's HALF_UP rounding (Rust's `{:.1}` rounds ties to even:
/// 0.25 would print `0.2`), done in integers.
fn format_mb(bytes: u64) -> String {
    const MIB: u128 = 1024 * 1024;
    let tenths = (bytes as u128 * 10 + MIB / 2) / MIB;
    format!("{}.{}", tenths / 10, tenths % 10)
}

/// Timeout failure reason: `미리 빌드 시간 초과(N분)`, or `N초` when not a whole minute.
pub fn timeout_reason(timeout: Duration) -> String {
    let s = timeout.as_secs();
    let shown = if s.is_multiple_of(60) {
        format!("{}분", s / 60)
    } else {
        format!("{s}초")
    };
    format!("미리 빌드 시간 초과({shown})")
}

/// Adds a line to the output buffer. Past 64000 units the front is dropped, keeping 16000.
pub fn append_bounded(buf: &mut Vec<u16>, line: &str) {
    buf.extend(line.encode_utf16());
    buf.push(u16::from(b'\n'));
    if buf.len() > BUFFER_MAX_UNITS {
        let cut = buf.len() - 2 * LOG_TAIL_UNITS;
        buf.drain(..cut);
    }
}

/// Output tail for the deploy log: the whole buffer, or `…` + its last 8000 UTF-16 units.
/// (A cut inside a surrogate pair becomes U+FFFD.)
pub fn tail(buf: &[u16]) -> String {
    if buf.len() <= LOG_TAIL_UNITS {
        String::from_utf16_lossy(buf)
    } else {
        format!(
            "…{}",
            String::from_utf16_lossy(&buf[buf.len() - LOG_TAIL_UNITS..])
        )
    }
}

fn utf16_cmp(a: &str, b: &str) -> std::cmp::Ordering {
    a.encode_utf16().cmp(b.encode_utf16())
}

/// `a, b, c, d, e` and `, …` when there are more than five (names already sorted).
fn list_names(names: &[String]) -> String {
    let mut s = names[..names.len().min(MAX_LISTED)].join(", ");
    if names.len() > MAX_LISTED {
        s.push_str(", …");
    }
    s
}

fn is_dir_no_follow(p: &Path) -> bool {
    fs::symlink_metadata(p).is_ok_and(|m| m.is_dir())
}

fn is_file_no_follow(p: &Path) -> bool {
    fs::symlink_metadata(p).is_ok_and(|m| m.is_file())
}

/// `DeployPrebuilder.dockerfileUsesStage`: the Dockerfile text mentions the staging folder.
pub fn dockerfile_uses_stage(dockerfile_text: &str) -> bool {
    dockerfile_text.contains(STAGE_DIR)
}

/// `DeployPrebuilder.dockerfileUsesDeliveryStage`: it mentions the delivery staging folder.
pub fn dockerfile_uses_delivery_stage(dockerfile_text: &str) -> bool {
    dockerfile_text.contains(DELIVERY_STAGE_DIR)
}

/// A reparse point (symlink or junction) at `p`, looked at without following it.
fn is_link_no_follow(p: &Path) -> bool {
    let Ok(m) = fs::symlink_metadata(p) else {
        return false;
    };
    m.file_type().is_symlink() || is_reparse_point(&m)
}

#[cfg(windows)]
fn is_reparse_point(m: &fs::Metadata) -> bool {
    use std::os::windows::fs::MetadataExt;
    const FILE_ATTRIBUTE_REPARSE_POINT: u32 = 0x400;
    m.file_attributes() & FILE_ATTRIBUTE_REPARSE_POINT != 0
}

#[cfg(not(windows))]
fn is_reparse_point(_: &fs::Metadata) -> bool {
    false
}

/// `Files.copy(source, target, REPLACE_EXISTING)`: the same file is left alone, and a link at the
/// target is replaced itself instead of being written through to what it points at.
pub fn copy_replacing(source: &Path, target: &Path) -> std::io::Result<()> {
    if is_link_no_follow(target) {
        fs::remove_file(target).or_else(|_| fs::remove_dir(target))?;
    } else if fs::symlink_metadata(target).is_ok()
        && let (Ok(a), Ok(b)) = (fs::canonicalize(source), fs::canonicalize(target))
        && a == b
    {
        return Ok(());
    }
    fs::copy(source, target).map(|_| ())
}

/// `Path.normalize()`: resolves `.` and `..` lexically, touching no file.
fn normalize(p: &Path) -> PathBuf {
    let mut out = PathBuf::new();
    for c in p.components() {
        match c {
            Component::CurDir => {}
            Component::ParentDir => {
                if !out.pop() {
                    out.push("..");
                }
            }
            other => out.push(other.as_os_str()),
        }
    }
    out
}

fn absolute_normalized(p: &Path) -> PathBuf {
    normalize(&std::path::absolute(p).unwrap_or_else(|_| p.to_path_buf()))
}

// ---- glob (Java `FileSystems.getDefault().getPathMatcher("glob:...")` on a file name) ---------

#[derive(Debug, Clone)]
enum Tok {
    Lit(char),
    /// `?`
    One,
    /// `*` and `**` (a file name has no separator to stop at)
    Many,
    Class {
        negated: bool,
        ranges: Vec<(char, char)>,
    },
}

enum Seg {
    Toks(Vec<Tok>),
    Group(Vec<Vec<Tok>>),
}

/// Parses a `[...]` class starting after the `[`; `None` when it is invalid like in Java.
fn parse_class(chars: &[char], i: &mut usize) -> Option<Tok> {
    let mut negated = false;
    let mut ranges: Vec<(char, char)> = Vec::new();
    if chars.get(*i) == Some(&'^') {
        ranges.push(('^', '^'));
        *i += 1;
    } else {
        if chars.get(*i) == Some(&'!') {
            negated = true;
            *i += 1;
        }
        if chars.get(*i) == Some(&'-') {
            ranges.push(('-', '-'));
            *i += 1;
        }
    }
    let mut last: Option<char> = None;
    loop {
        let c = *chars.get(*i)?; // unclosed class
        *i += 1;
        match c {
            ']' => break,
            '/' => return None,
            '-' => {
                let start = last?; // a range needs a start
                match chars.get(*i) {
                    None => return None,
                    Some(']') => {
                        *i += 1;
                        ranges.push(('-', '-'));
                        break;
                    }
                    Some(&end) => {
                        *i += 1;
                        if end < start {
                            return None;
                        }
                        ranges.pop();
                        ranges.push((start, end));
                        last = None;
                    }
                }
            }
            _ => {
                ranges.push((c, c));
                last = Some(c);
            }
        }
    }
    if ranges.is_empty() {
        return None;
    }
    Some(Tok::Class { negated, ranges })
}

/// Compiles a glob into its alternatives (`{a,b}` groups are expanded; they cannot nest).
fn compile_glob(pattern: &str) -> Option<Vec<Vec<Tok>>> {
    let chars: Vec<char> = pattern.chars().collect();
    let mut segs: Vec<Seg> = Vec::new();
    let mut cur: Vec<Tok> = Vec::new();
    let mut group: Option<Vec<Vec<Tok>>> = None;
    let mut i = 0;
    while i < chars.len() {
        let c = chars[i];
        i += 1;
        let tok = match c {
            '\\' => {
                let lit = *chars.get(i)?;
                i += 1;
                Tok::Lit(lit)
            }
            '[' => parse_class(&chars, &mut i)?,
            '{' => {
                if group.is_some() {
                    return None;
                }
                segs.push(Seg::Toks(std::mem::take(&mut cur)));
                group = Some(Vec::new());
                continue;
            }
            '}' if group.is_some() => {
                let mut alts = group.take().expect("checked");
                alts.push(std::mem::take(&mut cur));
                segs.push(Seg::Group(alts));
                continue;
            }
            ',' if group.is_some() => {
                group
                    .as_mut()
                    .expect("checked")
                    .push(std::mem::take(&mut cur));
                continue;
            }
            '*' => {
                if chars.get(i) == Some(&'*') {
                    i += 1;
                }
                Tok::Many
            }
            '?' => Tok::One,
            other => Tok::Lit(other),
        };
        cur.push(tok);
    }
    if group.is_some() {
        return None; // unclosed '{'
    }
    segs.push(Seg::Toks(cur));

    let mut alts: Vec<Vec<Tok>> = vec![Vec::new()];
    for seg in segs {
        match seg {
            Seg::Toks(t) => alts.iter_mut().for_each(|a| a.extend(t.iter().cloned())),
            Seg::Group(options) => {
                alts = alts
                    .iter()
                    .flat_map(|a| {
                        options.iter().map(move |o| {
                            let mut v = a.clone();
                            v.extend(o.iter().cloned());
                            v
                        })
                    })
                    .collect();
            }
        }
    }
    Some(alts)
}

/// Windows file names ignore case (the Java Windows glob matcher is case-insensitive).
fn same_char(a: char, b: char) -> bool {
    a == b || (cfg!(windows) && a.to_lowercase().eq(b.to_lowercase()))
}

fn class_has(ranges: &[(char, char)], c: char) -> bool {
    let hit = |x: char| ranges.iter().any(|&(lo, hi)| lo <= x && x <= hi);
    if hit(c) {
        return true;
    }
    cfg!(windows) && (c.to_lowercase().any(hit) || c.to_uppercase().any(hit))
}

fn tokens_match(toks: &[Tok], text: &[char]) -> bool {
    match toks.split_first() {
        None => text.is_empty(),
        Some((Tok::Many, rest)) => (0..=text.len()).any(|n| tokens_match(rest, &text[n..])),
        Some((Tok::One, rest)) => !text.is_empty() && tokens_match(rest, &text[1..]),
        Some((Tok::Lit(l), rest)) => {
            text.first().is_some_and(|&c| same_char(*l, c)) && tokens_match(rest, &text[1..])
        }
        Some((Tok::Class { negated, ranges }, rest)) => {
            text.first()
                .is_some_and(|&c| c != '/' && class_has(ranges, c) != *negated)
                && tokens_match(rest, &text[1..])
        }
    }
}

// ---- artifact ----------------------------------------------------------------------------

/// Resolves the catalog's artifact path. `\` becomes `/`; only the last piece is a glob (the
/// folders before it are literal). Links are not followed and only regular files count, so a
/// folder with the same name matching too is ignored. Exactly one file must match, and the
/// folder must lie inside `root`. The path returned is below `root` made absolute and
/// normalized; the error is the deploy-failure reason.
pub fn resolve_artifact(root: &Path, pattern: &str) -> Result<PathBuf, String> {
    let normalized = java_trim(pattern).replace('\\', "/");
    let (parent, name) = match normalized.rfind('/') {
        Some(slash) => (&normalized[..slash], &normalized[slash + 1..]),
        None => ("", normalized.as_str()),
    };
    let not_found = || format!("미리 빌드 산출물 없음: {normalized}");
    if name.is_empty() {
        return Err(not_found());
    }

    let base = absolute_normalized(root);
    let dir = if parent.is_empty() {
        base.clone()
    } else {
        normalize(&base.join(parent))
    };
    if !dir.starts_with(&base) || !is_dir_no_follow(&dir) {
        return Err(not_found());
    }

    let Some(alts) = compile_glob(name) else {
        return Err(not_found()); // invalid glob
    };
    let matches_name = |file: &str| {
        let chars: Vec<char> = file.chars().collect();
        alts.iter().any(|a| tokens_match(a, &chars))
    };
    let mut files: Vec<String> = Vec::new();
    let mut any_match = false;
    let entries =
        fs::read_dir(&dir).map_err(|e| format!("미리 빌드 산출물 없음: {normalized} ({e})"))?;
    for entry in entries {
        let entry = entry.map_err(|e| format!("미리 빌드 산출물 없음: {normalized} ({e})"))?;
        let file_name = entry.file_name().to_string_lossy().into_owned();
        if !matches_name(&file_name) {
            continue;
        }
        any_match = true;
        if is_file_no_follow(&entry.path()) {
            files.push(file_name);
        }
    }
    match files.len() {
        1 => Ok(dir.join(&files[0])),
        0 => Err(if any_match {
            format!("미리 빌드 산출물이 일반 파일이 아님: {normalized}")
        } else {
            not_found()
        }),
        _ => {
            files.sort_by(|a, b| utf16_cmp(a, b));
            Err(format!(
                "미리 빌드 산출물이 여러 개: {}",
                list_names(&files)
            ))
        }
    }
}

fn delivery_error(reason: &str) -> String {
    format!("미리 빌드 납품 파일은 {DELIVERY_SOURCE_DIR}/ 바로 아래 하나여야 함({reason})")
}

/// The regular files directly below `.netis-artifact/` (links not followed, sub folders
/// ignored), sorted by UTF-16. The caller has checked that the folder exists.
fn delivery_files(worktree: &Path) -> Result<Vec<String>, String> {
    let entries = fs::read_dir(worktree.join(DELIVERY_SOURCE_DIR))
        .map_err(|e| delivery_error(&format!("읽기 실패: {e}")))?;
    let mut names = Vec::new();
    for entry in entries {
        let entry = entry.map_err(|e| delivery_error(&format!("읽기 실패: {e}")))?;
        if is_file_no_follow(&entry.path()) {
            names.push(entry.file_name().to_string_lossy().into_owned());
        }
    }
    names.sort_by(|a, b| utf16_cmp(a, b));
    Ok(names)
}

/// `ArtifactNames.extension(name).isPresent()`: ends with an allowed extension, ignoring case.
fn has_allowed_extension(name: &str) -> bool {
    let lower = name.to_lowercase();
    EXTENSIONS.iter().any(|e| lower.ends_with(&format!(".{e}")))
}

/// Copies the delivery file the build left in `.netis-artifact/` to `.netis-prebuild/artifact/`
/// and writes its screen line to `sink`. No folder: `Ok(None)`. Otherwise exactly one regular
/// file with an allowed extension must be directly below it.
pub fn stage_delivery(
    worktree: &Path,
    sink: &mut dyn FnMut(&str),
) -> Result<Option<String>, String> {
    if !is_dir_no_follow(&worktree.join(DELIVERY_SOURCE_DIR)) {
        return Ok(None);
    }
    let names = delivery_files(worktree)?;
    let name = match names.as_slice() {
        [] => return Err(delivery_error("파일 없음")),
        [one] => one.clone(),
        many => return Err(delivery_error(&format!("여러 개: {}", list_names(many)))),
    };
    if !has_allowed_extension(&name) {
        return Err(delivery_error(&format!(
            "확장자 밖: {name} — {ALLOWED_LABEL}"
        )));
    }
    let size = (|| {
        let dir = worktree.join(DELIVERY_STAGE_DIR);
        fs::create_dir_all(&dir)?;
        let target = dir.join(&name);
        copy_replacing(&worktree.join(DELIVERY_SOURCE_DIR).join(&name), &target)?;
        fs::metadata(&target).map(|m| m.len())
    })()
    .map_err(|e| delivery_error(&format!("복사 실패: {e}")))?;
    sink(&format!(
        "[미리 빌드 납품] {name} ({}MB) → {DELIVERY_STAGE_DIR}/",
        format_mb(size)
    ));
    Ok(Some(name))
}

/// The arguments for [`dockerfile::prebuild_prompt_section`]: staged file name, catalog pattern.
pub fn prompt_section_args(staged: &Staged, pattern: &str) -> (String, String) {
    (staged.artifact_name.clone(), pattern.to_string())
}

/// The Dockerfile prompt section for a finished prebuild.
pub fn prompt_section(staged: &Staged, pattern: &str) -> String {
    let (name, pattern) = prompt_section_args(staged, pattern);
    dockerfile::prebuild_prompt_section(&name, &pattern)
}

// ---- run ---------------------------------------------------------------------------------

/// Builds the OS shell command for `command`, running in `worktree`.
fn shell_process(command: &str, worktree: &Path) -> Command {
    let args = shell_command(command, cfg!(windows));
    let mut cmd = Command::new(&args[0]);
    cmd.current_dir(worktree);
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        // Std would escape the inner quotes with backslashes; cmd /s needs them raw.
        cmd.args(&args[1..args.len() - 1])
            .raw_arg(&args[args.len() - 1]);
    }
    #[cfg(not(windows))]
    cmd.args(&args[1..]);
    cmd
}

/// Runs the build command and returns the output buffer for the tail of later failures.
/// Output lines go to `sink` as they come; the header line goes to `sink` only (the caller
/// logs the `[미리 빌드` lines itself, a tail copy would print it twice).
fn execute(
    spec: &PrebuildSpec,
    worktree: &Path,
    toolchains: &BTreeMap<String, Toolchain>,
    timeout: Duration,
    parent_env: &[(String, String)],
    mask: &dyn Fn(&str) -> String,
    sink: &mut dyn FnMut(&str),
) -> Result<Vec<u16>, PrebuildError> {
    let tool_name = spec
        .toolchain
        .as_deref()
        .map(java_trim)
        .filter(|n| !n.is_empty());
    let mut extra: Vec<(String, String)> = Vec::new();
    if let Some(name) = tool_name {
        let Some(tc) = toolchains.get(name) else {
            return Err(PrebuildError::bare(format!(
                "미리 빌드 도구 '{name}'가 이 워커에 설정되지 않음"
            )));
        };
        let current = parent_env
            .iter()
            .find(|(k, _)| k.eq_ignore_ascii_case("PATH"))
            .map(|(_, v)| v.as_str());
        let sep = if cfg!(windows) { ";" } else { ":" };
        extra = toolchain_env(tc, current, sep);
    }

    let mut buf: Vec<u16> = Vec::new();
    sink(&format!(
        "[미리 빌드] $ {} (도구={})",
        spec.command,
        tool_name.unwrap_or("워커 env")
    ));

    let parent: Vec<(OsString, OsString)> = parent_env
        .iter()
        .map(|(k, v)| (OsString::from(k), OsString::from(v)))
        .collect();
    let mut cmd = shell_process(&spec.command, worktree);
    proc::apply_env(&mut cmd, &parent, contract::secret_env_names(), &extra);

    let result = {
        let mut both = |line: &str| {
            let line = mask(line);
            append_bounded(&mut buf, &line);
            sink(&line);
        };
        proc::run_merged(&mut cmd, timeout, Some(&mut both))
    };
    let out = match result {
        Ok(out) => out,
        Err(e) => {
            return Err(PrebuildError::with_tail(
                format!("미리 빌드 실행 실패: {e}"),
                &buf,
            ));
        }
    };
    if out.timed_out {
        return Err(PrebuildError::with_tail(timeout_reason(timeout), &buf));
    }
    if out.exit_code != 0 {
        return Err(PrebuildError::with_tail(
            format!("미리 빌드 실패 (exit={})", out.exit_code),
            &buf,
        ));
    }
    Ok(buf)
}

/// Runs the build command, picks the artifact and copies it to `.netis-prebuild/`, then stages
/// the optional delivery file. Command output and the screen lines go to `sink`. The start of
/// every failure reason is fixed: the deploy flow uses it as the deploy-failure reason.
///
/// `parent_env` is the worker's environment; the stack secrets are removed from it, and the
/// toolchain's `JAVA_HOME` / `PATH` are added when the spec names one.
pub fn run(
    spec: &PrebuildSpec,
    worktree: &Path,
    toolchains: &BTreeMap<String, Toolchain>,
    timeout: Duration,
    parent_env: &[(String, String)],
    sink: &mut dyn FnMut(&str),
) -> Result<Staged, PrebuildError> {
    run_masked(
        spec,
        worktree,
        toolchains,
        timeout,
        parent_env,
        &|line| line.to_string(),
        sink,
    )
}

/// [`run`] with every output line of the build command passed through `mask` before it is kept
/// for a failure's log tail and before it reaches `sink`: the tail is masked before it is cut,
/// so a secret at the cut cannot leave a piece of itself behind (the deploy flow masks secrets).
pub fn run_masked(
    spec: &PrebuildSpec,
    worktree: &Path,
    toolchains: &BTreeMap<String, Toolchain>,
    timeout: Duration,
    parent_env: &[(String, String)],
    mask: &dyn Fn(&str) -> String,
    sink: &mut dyn FnMut(&str),
) -> Result<Staged, PrebuildError> {
    let buf = execute(spec, worktree, toolchains, timeout, parent_env, mask, sink)?;

    let artifact = resolve_artifact(worktree, &spec.artifact)
        .map_err(|m| PrebuildError::with_tail(m, &buf))?;
    let file_name = artifact
        .file_name()
        .map(|n| n.to_string_lossy().into_owned())
        .unwrap_or_default();
    let source_relative = artifact
        .strip_prefix(absolute_normalized(worktree))
        .unwrap_or(&artifact)
        .to_string_lossy()
        .replace('\\', "/");
    let size = (|| {
        let stage = worktree.join(STAGE_DIR);
        fs::create_dir_all(&stage)?;
        let target = stage.join(&file_name);
        copy_replacing(&artifact, &target)?;
        fs::metadata(&target).map(|m| m.len())
    })()
    .map_err(|e| PrebuildError::with_tail(format!("미리 빌드 산출물 복사 실패: {e}"), &buf))?;
    sink(&artifact_staged_line(&source_relative, size, &file_name));
    let delivery_name =
        stage_delivery(worktree, sink).map_err(|m| PrebuildError::with_tail(m, &buf))?;
    Ok(Staged {
        artifact_name: file_name,
        size_bytes: size,
        source_relative,
        delivery_name,
    })
}

/// Builds for the partial patch and returns the file to compare, without staging anything
/// (Java `DeployPrebuilder.buildOnly`): the command runs like [`run_masked`]; then the one regular
/// file directly below `.netis-artifact/` wins (two or more is the delivery error of
/// [`stage_delivery`]; no folder or an empty one falls through), else the catalog pattern
/// ([`resolve_artifact`]). Nothing is copied to `.netis-prebuild/`, so the "before" and "after"
/// worktrees stay as they are. Every failure after the command carries the output tail; a missing
/// toolchain is `미리 빌드 도구 '<name>'가 이 워커에 설정되지 않음` as in [`run`].
pub fn build_only(
    spec: &PrebuildSpec,
    worktree: &Path,
    toolchains: &BTreeMap<String, Toolchain>,
    timeout: Duration,
    parent_env: &[(String, String)],
    mask: &dyn Fn(&str) -> String,
    sink: &mut dyn FnMut(&str),
) -> Result<PathBuf, PrebuildError> {
    let buf = execute(spec, worktree, toolchains, timeout, parent_env, mask, sink)?;
    let delivery = if is_dir_no_follow(&worktree.join(DELIVERY_SOURCE_DIR)) {
        let names = delivery_files(worktree).map_err(|m| PrebuildError::with_tail(m, &buf))?;
        match names.as_slice() {
            [] => None,
            [one] => Some(one.clone()),
            many => {
                return Err(PrebuildError::with_tail(
                    delivery_error(&format!("여러 개: {}", list_names(many))),
                    &buf,
                ));
            }
        }
    } else {
        None
    };
    match delivery {
        Some(name) => Ok(worktree.join(DELIVERY_SOURCE_DIR).join(name)),
        None => resolve_artifact(worktree, &spec.artifact)
            .map_err(|m| PrebuildError::with_tail(m, &buf)),
    }
}
