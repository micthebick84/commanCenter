//! The per-repo store of the "after" hash lists (Java `PatchManifestStore`): the next close for the same commit and
//! build settings reads one as its "before" and skips that build. It is a cache, so nothing here fails the caller.

use std::fs;
use std::path::{Path, PathBuf};
use std::time::SystemTime;

use serde::Deserialize;
use sha2::{Digest, Sha256};

use crate::log;
use crate::patch::diff::PatchTree;
use crate::patch::javastr::{JavaString, head_utf16};

/// What is stored: `{"shape":…,"hashes":{…}}`. Unknown fields are refused, as Jackson does by default.
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Stored {
    shape: Option<String>,
    hashes: Option<std::collections::BTreeMap<String, String>>,
}

/// Java `PatchManifestStore.key`: the SHA-256 (lower hex) of `command`, `toolchain`, `artifact` and the comma-joined
/// ignore list, joined with `\n`. Pass the values exactly as the claim's `closePatch` carries them; a missing one is
/// the text `null`.
pub fn key(
    command: Option<&str>,
    toolchain: Option<&str>,
    artifact: Option<&str>,
    ignore: &[String],
) -> String {
    let joined = [
        command.unwrap_or("null"),
        toolchain.unwrap_or("null"),
        artifact.unwrap_or("null"),
        &ignore.join(","),
    ]
    .join("\n");
    Sha256::digest(joined.as_bytes())
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect()
}

/// Java `[0-9a-f]{40}`, whole string.
fn valid_commit(commit: &str) -> bool {
    commit.len() == 40
        && commit
            .bytes()
            .all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
}

fn modified(p: &Path) -> SystemTime {
    fs::metadata(p)
        .and_then(|m| m.modified())
        .unwrap_or(SystemTime::UNIX_EPOCH)
}

pub struct ManifestStore {
    dir: PathBuf,
    keep: usize,
}

impl ManifestStore {
    pub fn new(dir: PathBuf, keep: usize) -> Self {
        ManifestStore { dir, keep }
    }

    /// Where a list lives under the store folder: `<repo key with / as +>/<commit>-<first 16 of key>.json`.
    pub fn file_name(repo_key: &str, commit: &str, key: &str) -> PathBuf {
        let folder = repo_key.replace('/', "+");
        let prefix = head_utf16(key, 16);
        PathBuf::from(folder).join(format!("{commit}-{prefix}.json"))
    }

    /// The stored list, or `None` for a bad commit, a missing file or anything the file holds that is not exactly a
    /// `{shape, hashes}` of strings.
    pub fn load(&self, repo_key: &str, commit: &str, key: &str) -> Option<PatchTree> {
        if !valid_commit(commit) {
            return None;
        }
        let file = self.checked_path(repo_key, commit, key)?;
        if !file.is_file() {
            return None;
        }
        let value: serde_json::Value = serde_json::from_slice(&fs::read(&file).ok()?).ok()?;
        if !value.is_object() {
            return None;
        }
        let stored: Stored = serde_json::from_value(value).ok()?;
        Some(PatchTree {
            shape: stored.shape?,
            hashes: stored
                .hashes?
                .into_iter()
                .map(|(k, h)| (JavaString(k), h))
                .collect(),
        })
    }

    /// Writes the list, then keeps the newest `keep` files of that repo folder (by modification time). A failure is a
    /// warning only.
    pub fn save(&self, repo_key: &str, commit: &str, key: &str, tree: &PatchTree) {
        if !valid_commit(commit) {
            return;
        }
        let Some(file) = self.checked_path(repo_key, commit, key) else {
            log::warn("패치 해시 목록 보관 건너뜀: 레포 키가 안전하지 않습니다");
            return;
        };
        if let Err(e) = self.write_and_prune(&file, tree) {
            log::warn(&format!("패치 해시 목록 보관 실패(무시): {e}"));
        }
    }

    /// The file of a list, or `None` when the repo key could lead out of the store folder (empty, leading `/`, a
    /// `\` or `:`, an empty, `.` or `..` step) — a cache miss, never a write or prune elsewhere.
    fn checked_path(&self, repo_key: &str, commit: &str, key: &str) -> Option<PathBuf> {
        let bad_step = |s: &str| s.is_empty() || s == "." || s == "..";
        if repo_key.is_empty()
            || key.contains(['/', '\\'])
            || repo_key.starts_with('/')
            || repo_key.contains(['\\', ':'])
            || repo_key.split('/').any(bad_step)
        {
            return None;
        }
        let file = self.dir.join(Self::file_name(repo_key, commit, key));
        file.starts_with(&self.dir).then_some(file)
    }

    fn write_and_prune(&self, file: &Path, tree: &PatchTree) -> std::io::Result<()> {
        let folder = file.parent().expect("a file name has a folder");
        fs::create_dir_all(folder)?;
        fs::write(file, render(tree))?;
        self.prune(folder)
    }

    fn prune(&self, folder: &Path) -> std::io::Result<()> {
        let mut files: Vec<PathBuf> = fs::read_dir(folder)?
            .filter_map(Result::ok)
            .map(|e| e.path())
            .filter(|p| p.extension().is_some_and(|x| x == "json"))
            .collect();
        // newest first; equal times by name so the outcome does not depend on the directory order
        files.sort_by(|a, b| modified(b).cmp(&modified(a)).then_with(|| a.cmp(b)));
        for old in files.iter().skip(self.keep) {
            let _ = fs::remove_file(old);
        }
        Ok(())
    }
}

/// Compact `{"shape":…,"hashes":{…}}` like Jackson, with the paths in Java (UTF-16) order; non-ASCII text stays raw.
pub fn render(tree: &PatchTree) -> String {
    let text = |s: &str| serde_json::to_string(s).expect("a string always serializes");
    let hashes: Vec<String> = tree
        .hashes
        .iter()
        .map(|(k, h)| format!("{}:{}", text(k.as_str()), text(h)))
        .collect();
    format!(
        "{{\"shape\":{},\"hashes\":{{{}}}}}",
        text(&tree.shape),
        hashes.join(",")
    )
}
