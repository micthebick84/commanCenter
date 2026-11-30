//! WAR `.properties` config overrides and the per-task override folders (Java
//! `WarPropertiesOverride`, `DeployService.cleanStaleOverrides`, `WorkerMainLoop.cleanStaleDeployOverrides`).
//!
//! The override files hold plaintext secrets (DB passwords) while a deploy runs. Entry values
//! never reach an error string, a log line or `Debug` output; only paths and counts do.

use crate::dto::FileOverride;
use crate::log;
use crate::worktree::{delete_tree, is_link};
use std::collections::HashSet;
use std::fmt;
use std::fs;
use std::io;
use std::io::Read;
use std::path::{Component, Path, PathBuf};

const COMMENT: &str = "# Symphony 배포 덮어쓰기";

/// Why writing the override files failed. Messages carry paths only, never entry values.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum OverrideError {
    /// The WAR has no such (file) entry. Java: `NoSuchFileException`.
    MissingEntry(String),
    /// The target path leaves the override root. Java: `IOException`.
    OutsideRoot(String),
    /// Reading the WAR or writing a file failed. Java: some other `IOException`.
    Io(String),
}

impl OverrideError {
    /// The deploy failure reason Java's `DeployService` builds from the same exception:
    /// `WAR에 설정 파일이 없습니다: <path>` for a missing entry, else `IOException: <message>`.
    pub fn deploy_reason(&self) -> String {
        match self {
            OverrideError::MissingEntry(_) => self.to_string(),
            OverrideError::OutsideRoot(_) | OverrideError::Io(_) => {
                format!("IOException: {self}")
            }
        }
    }
}

impl fmt::Display for OverrideError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            OverrideError::MissingEntry(path) => write!(f, "WAR에 설정 파일이 없습니다: {path}"),
            OverrideError::OutsideRoot(path) => write!(f, "덮어쓰기 경로가 루트 밖입니다: {path}"),
            OverrideError::Io(message) => f.write_str(message),
        }
    }
}

impl std::error::Error for OverrideError {}

/// Java `Properties.store` escaping over UTF-16 code units (a space is escaped in a key or at
/// the very start; `= : # !` only in a key; non-printable ASCII and everything above `~` as
/// `\uXXXX`).
fn escape(s: &str, key: bool) -> String {
    let mut out = String::with_capacity(s.len() + 8);
    for (i, unit) in s.encode_utf16().enumerate() {
        match unit {
            0x20 => {
                if key || i == 0 {
                    out.push('\\');
                }
                out.push(' ');
            }
            0x5C => out.push_str("\\\\"),
            0x09 => out.push_str("\\t"),
            0x0A => out.push_str("\\n"),
            0x0D => out.push_str("\\r"),
            0x0C => out.push_str("\\f"),
            0x3D | 0x3A | 0x23 | 0x21 => {
                if key {
                    out.push('\\');
                }
                out.push(unit as u8 as char);
            }
            u if !(0x20..=0x7E).contains(&u) => out.push_str(&format!("\\u{u:04X}")),
            u => out.push(u as u8 as char),
        }
    }
    out
}

pub fn escape_key(s: &str) -> String {
    escape(s, true)
}

pub fn escape_value(s: &str) -> String {
    escape(s, false)
}

/// The block appended after `original`: a newline when the original is non-empty and does not
/// end in `\n`, the comment line, then one `key=value` line per entry (UTF-8).
pub fn build_block(original: &[u8], entries: &[(String, String)]) -> Vec<u8> {
    let mut block = String::new();
    if !original.is_empty() && !original.ends_with(b"\n") {
        block.push('\n');
    }
    block.push_str(COMMENT);
    block.push('\n');
    for (key, value) in entries {
        block.push_str(&escape_key(key));
        block.push('=');
        block.push_str(&escape_value(value));
        block.push('\n');
    }
    block.into_bytes()
}

/// Lexical normalisation like Java `Path.normalize()`: drops `.`, resolves `..` against a
/// preceding name, and never climbs above a root or prefix.
fn normalize(path: &Path) -> PathBuf {
    let mut parts: Vec<Component<'_>> = Vec::new();
    for component in path.components() {
        match component {
            Component::CurDir => {}
            Component::ParentDir => match parts.last() {
                Some(Component::Normal(_)) => {
                    parts.pop();
                }
                Some(Component::RootDir | Component::Prefix(_)) => {}
                _ => parts.push(component),
            },
            other => parts.push(other),
        }
    }
    parts.iter().collect()
}

fn read_entry_bytes(war: &Path, entry_path: &str) -> Result<Vec<u8>, OverrideError> {
    let file = fs::File::open(war)
        .map_err(|e| OverrideError::Io(format!("WAR를 열 수 없습니다: {}", e)))?;
    let mut archive = zip::ZipArchive::new(file)
        .map_err(|e| OverrideError::Io(format!("WAR를 읽을 수 없습니다: {e}")))?;
    let mut entry = match archive.by_name(entry_path) {
        Ok(entry) => entry,
        Err(zip::result::ZipError::FileNotFound) => {
            return Err(OverrideError::MissingEntry(entry_path.to_string()));
        }
        Err(e) => {
            return Err(OverrideError::Io(format!(
                "WAR 항목을 읽을 수 없습니다: {e}"
            )));
        }
    };
    if entry.is_dir() {
        return Err(OverrideError::MissingEntry(entry_path.to_string()));
    }
    let mut bytes = Vec::new();
    entry
        .read_to_end(&mut bytes)
        .map_err(|e| OverrideError::Io(format!("WAR 항목을 읽을 수 없습니다: {}", e)))?;
    Ok(bytes)
}

/// Java `writeOverrides`: for each file, `<root>/<path>` = the WAR entry's original bytes plus
/// the override block. Checks the path against the root first, then the entry, in file order;
/// files written before a failure stay (the caller deletes the whole folder).
pub fn write_overrides(
    war: &Path,
    files: &[FileOverride],
    root: &Path,
) -> Result<(), OverrideError> {
    let root = std::path::absolute(root)
        .map(|p| normalize(&p))
        .map_err(|e| OverrideError::Io(format!("루트 경로를 정할 수 없습니다: {e}")))?;
    for file in files {
        let target = normalize(&root.join(&file.path));
        if !target.starts_with(&root) || target == root {
            return Err(OverrideError::OutsideRoot(file.path.clone()));
        }
        let original = read_entry_bytes(war, &file.path)?;
        let block = build_block(&original, &file.entries);
        let mut out = original;
        out.extend_from_slice(&block);
        if let Some(parent) = target.parent() {
            fs::create_dir_all(parent).map_err(|e| {
                OverrideError::Io(format!("덮어쓰기 폴더를 만들 수 없습니다: {}", e))
            })?;
        }
        fs::write(&target, out)
            .map_err(|e| OverrideError::Io(format!("덮어쓰기 파일을 쓸 수 없습니다: {}", e)))?;
    }
    Ok(())
}

/// Java `Paths.get(reposDir).resolveSibling("deploy-override")`.
pub fn override_root(repos_dir: &Path) -> PathBuf {
    match repos_dir.parent() {
        Some(parent) => parent.join("deploy-override"),
        None => PathBuf::from("deploy-override"),
    }
}

pub fn task_dir(root: &Path, task_id: i64) -> PathBuf {
    root.join(format!("task-{task_id}"))
}

/// Deletes an old `task-<id>` tree (a failure is ignored like Java's `deleteTree` result) and
/// creates it empty. Another process may remove the then-empty parent between creating it and
/// creating the task folder, so one retry is made when the folder is not found.
pub fn prepare_task_dir(root: &Path, task_id: i64) -> io::Result<PathBuf> {
    let dir = task_dir(root, task_id);
    let _ = delete_tree(&dir);
    match fs::create_dir_all(&dir) {
        Ok(()) => Ok(dir),
        Err(e) if e.kind() == io::ErrorKind::NotFound => {
            fs::create_dir_all(&dir)?;
            Ok(dir)
        }
        Err(e) => Err(e),
    }
}

/// Deletes the task folder (failures are logged, never raised) and then the parent, which only
/// goes away when it is empty.
pub fn cleanup_task_dir(root: &Path, task_id: i64) {
    let dir = task_dir(root, task_id);
    let (failures, _) = delete_tree(&dir);
    if failures > 0 {
        log::warn(&format!(
            "배포 덮어쓰기 사본 정리 실패 {failures}건: {}",
            dir.display()
        ));
    }
    let _ = fs::remove_dir(root);
}

/// The ids of tasks whose override folder must be kept (Java: the API's active worktree list).
pub trait ActiveTasks {
    fn active_ids(&self) -> Result<HashSet<i64>, String>;
}

impl ActiveTasks for crate::api::ApiClient {
    fn active_ids(&self) -> Result<HashSet<i64>, String> {
        self.active_worktree_tasks()
            .map(|tasks| tasks.into_iter().map(|t| t.id).collect())
            .map_err(|e| e.to_string())
    }
}

/// Java `OVERRIDE_TASK_DIR` = `task-([1-9][0-9]{0,17})`, full match.
fn candidate_id(name: &str) -> Option<i64> {
    let digits = name.strip_prefix("task-")?;
    let first = *digits.as_bytes().first()?;
    if digits.len() > 18 || !(b'1'..=b'9').contains(&first) {
        return None;
    }
    if !digits.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    digits.parse().ok()
}

/// A real directory: not a file, not a symlink or junction.
fn is_real_dir(path: &Path) -> bool {
    match fs::symlink_metadata(path) {
        Ok(meta) => meta.is_dir() && !is_link(&meta),
        Err(_) => false,
    }
}

/// Java `cleanStaleOverrides`: removes `task-<id>` folders left by a process that died mid-deploy,
/// except those of tasks in the active list. Returns how many folders were removed.
///
/// No folder, or no candidate folder, means the active list is not even asked. When the list
/// cannot be fetched this returns its error and deletes nothing (fail closed). The root goes
/// away when it ends up empty. The runner sweeps only on a worker that takes `DEPLOY`.
pub fn clean_stale(root: &Path, active: &dyn ActiveTasks) -> Result<usize, String> {
    if !is_real_dir(root) {
        return Ok(0);
    }
    let children = match fs::read_dir(root) {
        Ok(children) => children,
        Err(e) => {
            log::warn(&format!(
                "배포 덮어쓰기 사본 폴더를 읽지 못함: {} — {e}",
                root.display()
            ));
            return Ok(0);
        }
    };
    let mut candidates: Vec<(i64, PathBuf)> = Vec::new();
    for child in children.flatten() {
        let path = child.path();
        let Some(id) = child.file_name().to_str().and_then(candidate_id) else {
            continue;
        };
        if is_real_dir(&path) {
            candidates.push((id, path));
        }
    }
    if candidates.is_empty() {
        return Ok(0);
    }
    let active_ids = active.active_ids()?;
    let mut removed = 0;
    for (id, path) in candidates {
        if active_ids.contains(&id) {
            continue;
        }
        let (failures, _) = delete_tree(&path);
        if failures > 0 {
            log::warn(&format!(
                "남은 배포 덮어쓰기 사본 정리 실패 {failures}건: {}",
                path.display()
            ));
        } else {
            removed += 1;
        }
    }
    let _ = fs::remove_dir(root);
    Ok(removed)
}

/// Java `WorkerMainLoop.cleanStaleDeployOverrides`: one sweep with its log lines. Returns false
/// when the sweep failed (the caller tries again on the next poll); never blocks a claim.
pub fn startup_sweep(root: &Path, active: &dyn ActiveTasks) -> bool {
    match clean_stale(root, active) {
        Ok(n) => {
            if n > 0 {
                log::warn(&format!(
                    "이전 프로세스가 남긴 배포 덮어쓰기 사본 {n}개를 지웠다"
                ));
            }
            true
        }
        Err(e) => {
            log::warn(&format!(
                "남은 배포 덮어쓰기 사본 청소 실패(다음 폴링에 다시): {e}"
            ));
            false
        }
    }
}
