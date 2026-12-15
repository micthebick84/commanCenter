//! The "before" commit of a partial patch (Java `PatchBase`): the merge commit's first parent, checked against the
//! base branch tip read just before the merge.

use crate::contract::patch_text;
use crate::patch::javastr::{head_utf16, java_is_blank};

/// Java `PatchBase.resolve`. `merge_sha` is the merge commit (blank = not recorded), `recorded_base` the base branch
/// tip read just before merging (may be absent), `parents` the merge commit's parents (base side first). The error is
/// the fixed failure reason.
pub fn resolve(
    merge_sha: &str,
    recorded_base: Option<&str>,
    parents: &[String],
) -> Result<String, String> {
    let fail = |why: String| {
        Err(format!(
            "{}{why}",
            patch_text("패치 기준 커밋을 확인할 수 없습니다: ")
        ))
    };
    if java_is_blank(merge_sha) {
        return fail(patch_text("병합 커밋이 기록되지 않았습니다").to_string());
    }
    let Some(first) = parents.first() else {
        return fail(patch_text("병합 커밋의 부모를 읽지 못했습니다").to_string());
    };
    // A record equal to the merge commit itself (a retry cut off after merging but before the MERGED report read the
    // already merged tip) is no record.
    if let Some(recorded) = recorded_base.filter(|r| !java_is_blank(r) && *r != merge_sha) {
        if recorded != first {
            return fail(format!(
                "{}{}{}{}{}",
                patch_text("병합 직전 기준 브랜치 끝("),
                abbrev(recorded),
                patch_text(")과 병합 커밋의 부모("),
                abbrev(first),
                patch_text(")가 다릅니다"),
            ));
        }
        return Ok(first.clone());
    }
    if parents.len() != 2 {
        return fail(
            patch_text("병합 직전 기준 브랜치를 기록하지 못했고 병합 커밋이 아닙니다").to_string(),
        );
    }
    Ok(first.clone())
}

/// The first 7 UTF-16 units, like Java's `abbrev`.
fn abbrev(sha: &str) -> String {
    head_utf16(sha, 7)
}
