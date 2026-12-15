//! Entry hash lists of the "before" and "after" builds and their comparison (Java `PatchTree`, `PatchDelta`,
//! `PatchDiff`).

use std::collections::BTreeMap;

use crate::contract::patch_text;
use crate::patch::javastr::JavaString;

/// The entry hashes of one artifact (Java `PatchTree`).
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct PatchTree {
    /// How the artifact is made up (`single:war`, `single:jar`, `bundle:[a.war, b.war]`); two trees compare only when
    /// it is the same.
    pub shape: String,
    /// Deploy path inside the patch (no `patch/` prefix) → hash, in Java (UTF-16) order.
    pub hashes: BTreeMap<JavaString, String>,
}

/// What changed between two trees (Java `PatchDelta`); each list ascends in Java (UTF-16) order.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct PatchDelta {
    pub added: Vec<String>,
    pub changed: Vec<String>,
    pub deleted: Vec<String>,
}

impl PatchDelta {
    pub fn is_empty(&self) -> bool {
        self.added.is_empty() && self.changed.is_empty() && self.deleted.is_empty()
    }

    /// Files the patch carries (added + changed); a deletion carries no file.
    pub fn file_count(&self) -> usize {
        self.added.len() + self.changed.len()
    }
}

/// Java `PatchDiff.diff`. The error is the fixed failure reason.
pub fn diff(before: &PatchTree, after: &PatchTree) -> Result<PatchDelta, String> {
    if before.shape != after.shape {
        return Err(patch_text("패치 전·후 빌드 결과의 구성이 다릅니다").to_string());
    }
    let mut delta = PatchDelta::default();
    for (path, hash) in &after.hashes {
        match before.hashes.get(path) {
            None => delta.added.push(path.0.clone()),
            Some(old) if old != hash => delta.changed.push(path.0.clone()),
            Some(_) => {}
        }
    }
    for path in before.hashes.keys() {
        if !after.hashes.contains_key(path) {
            delta.deleted.push(path.0.clone());
        }
    }
    // BTreeMap iteration in JavaString order: already ascending, as Java's SortedMap.
    Ok(delta)
}
