//! Looking at folders before a cleanup job deletes them: what is there, what is a link, which
//! root may be cleaned, and the one-process-at-a-time job lock (the helpers of Java
//! `WorktreeCleanupJob` and `RepoCacheCleanupJob`). "Absent" means "not found" and nothing else.

use crate::worktree::is_link;
use std::fs::{File, Metadata, OpenOptions, TryLockError};
use std::io;
use std::path::{Component, Path, PathBuf};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Presence {
    Exists,
    Absent,
    /// Any error other than "not found".
    Unknown,
}

fn presence(found: io::Result<Metadata>) -> Presence {
    match found {
        Ok(_) => Presence::Exists,
        Err(e) if e.kind() == io::ErrorKind::NotFound => Presence::Absent,
        Err(_) => Presence::Unknown,
    }
}

/// Whether the entry itself is there (a link counts, whatever it points at).
pub fn presence_no_follow(p: &Path) -> Presence {
    presence(std::fs::symlink_metadata(p))
}

/// Whether what the path leads to is there.
pub fn presence_following(p: &Path) -> Presence {
    presence(std::fs::metadata(p))
}

/// A real folder: not a symlink, not a Windows junction, and its state can be read.
pub fn is_plain_dir(p: &Path) -> bool {
    std::fs::symlink_metadata(p).is_ok_and(|m| m.is_dir() && !is_link(&m))
}

/// The real folders directly under `dir`, sorted by name (Java `plainDirs`). Links, files and
/// entries whose state cannot be read are left out; failing to list `dir` is an error.
pub fn plain_dirs(dir: &Path) -> io::Result<Vec<PathBuf>> {
    let mut out = Vec::new();
    for entry in std::fs::read_dir(dir)? {
        let path = entry?.path();
        if is_plain_dir(&path) {
            out.push(path);
        }
    }
    out.sort();
    Ok(out)
}

/// The root a cleanup job may work under: the configured path made absolute (links are resolved
/// only to compare, never for git or a delete). `Ok(None)` when there is no such folder. An error
/// for an empty setting, a filesystem root, the home folder, a folder that contains the home
/// folder, or a state that cannot be read. `what` is `worktree-root` or `repos-dir`.
pub fn guarded_root(configured: &Path, home: &Path, what: &str) -> Result<Option<PathBuf>, String> {
    let (env, particle) = match what {
        "repos-dir" => ("REPOS_DIR", "이"),
        _ => ("WORKTREE_ROOT", "가"),
    };
    if configured.to_string_lossy().trim().is_empty() {
        return Err(format!("{what}({env}){particle} 비어 있어 정리를 거부한다"));
    }
    let unknown = |p: &Path, e: io::Error| {
        format!(
            "{what} 상태를 알 수 없어 정리를 거부한다: {} ({e})",
            p.display()
        )
    };
    let absolute = std::path::absolute(configured).map_err(|e| unknown(configured, e))?;
    match std::fs::metadata(&absolute) {
        Ok(meta) if meta.is_dir() => {}
        Ok(_) => return Ok(None),
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(None),
        Err(e) => return Err(unknown(&absolute, e)),
    }
    let real = absolute.canonicalize().map_err(|e| unknown(&absolute, e))?;
    // both sides resolved; a home that is not there cannot be inside the root
    let holds_home = match home.canonicalize() {
        Ok(home) => home.starts_with(&real),
        Err(e) if e.kind() == io::ErrorKind::NotFound => false,
        Err(e) => return Err(unknown(home, e)),
    };
    if real.parent().is_none() || holds_home {
        return Err(format!(
            "{what}{particle} 홈·파일시스템 루트라 정리를 거부한다: {}",
            real.display()
        ));
    }
    Ok(Some(absolute))
}

/// Takes the job lock without waiting (Java `tryLockOrNull`): `Ok(None)` when another process
/// holds it. The file is created and never deleted; the lock lasts as long as the handle.
pub fn try_job_lock(file: &Path) -> io::Result<Option<File>> {
    let lock = OpenOptions::new()
        .create(true)
        .write(true)
        .truncate(false)
        .open(file)?;
    match lock.try_lock() {
        Ok(()) => Ok(Some(lock)),
        Err(TryLockError::WouldBlock) => Ok(None),
        Err(TryLockError::Error(e)) => Err(e),
    }
}

/// Every level between `root` (which may be a link) and `dir` is still a real folder.
pub(crate) fn parents_still_plain(root: &Path, dir: &Path) -> bool {
    dir.ancestors()
        .skip(1)
        .take_while(|p| *p != root)
        .all(is_plain_dir)
}

/// "Not found" becomes `None`; any other error stays an error (it cannot be told).
pub(crate) fn there<T>(found: io::Result<T>) -> io::Result<Option<T>> {
    match found {
        Ok(value) => Ok(Some(value)),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(e) => Err(e),
    }
}

/// Java `Path.normalize`: `.` and `..` removed by text alone.
pub(crate) fn normalized(path: &Path) -> PathBuf {
    let mut out = PathBuf::new();
    for part in path.components() {
        match part {
            Component::CurDir => {}
            Component::ParentDir => match out.components().next_back() {
                Some(Component::Normal(_)) => {
                    out.pop();
                }
                Some(Component::RootDir) => {}
                _ => out.push(part),
            },
            _ => out.push(part),
        }
    }
    out
}
