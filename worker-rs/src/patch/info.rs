//! The texts inside the patch zip (Java `PatchZipWriter.infoText` / `deletedText`) and the time they carry.

use time::{OffsetDateTime, UtcOffset};

use crate::contract::patch_text;
use crate::patch::diff::PatchDelta;

/// What `PATCH-INFO.txt` says (Java `PatchInfoDoc`).
#[derive(Debug, Clone)]
pub struct PatchInfoDoc {
    pub task_id: i64,
    pub title: String,
    pub repo_alias: String,
    pub before: String,
    pub after: String,
    pub created_at: OffsetDateTime,
    pub command: String,
    pub delta: PatchDelta,
    pub source_changes: Vec<String>,
}

/// Seoul time with a fixed `+09:00`; the machine's time zone is never looked up.
pub fn now_seoul() -> OffsetDateTime {
    let seoul = UtcOffset::from_hms(9, 0, 0).expect("+09:00 is a valid offset");
    OffsetDateTime::now_utc().to_offset(seoul)
}

/// Java `DateTimeFormatter.ISO_OFFSET_DATE_TIME`: seconds always, the fraction only when not zero (trailing zeros
/// cut, up to nine digits), the offset as `Z` or `+HH:MM` (`:SS` only when the offset has seconds).
pub fn format_created_at(t: OffsetDateTime) -> String {
    let year = t.year();
    let year = if year > 9999 {
        format!("+{year}")
    } else if year < 0 {
        format!("-{:04}", -year)
    } else {
        format!("{year:04}")
    };
    let mut s = format!(
        "{year}-{:02}-{:02}T{:02}:{:02}:{:02}",
        u8::from(t.month()),
        t.day(),
        t.hour(),
        t.minute(),
        t.second()
    );
    let nano = t.nanosecond();
    if nano != 0 {
        let frac = format!("{nano:09}");
        s.push('.');
        s.push_str(frac.trim_end_matches('0'));
    }
    let (h, m, sec) = t.offset().as_hms();
    if h == 0 && m == 0 && sec == 0 {
        s.push('Z');
    } else {
        let sign = if h < 0 || m < 0 || sec < 0 { '-' } else { '+' };
        s.push_str(&format!("{sign}{:02}:{:02}", h.abs(), m.abs()));
        if sec != 0 {
            s.push_str(&format!(":{:02}", sec.abs()));
        }
    }
    s
}

/// `(없음)` when there is nothing to list.
fn none() -> &'static str {
    patch_text("(없음)")
}

/// `DELETED.txt`: one path per line in the given order, or `(없음)`.
pub fn deleted_text(deleted: &[String]) -> String {
    if deleted.is_empty() {
        return format!("{}\n", none());
    }
    format!("{}\n", deleted.join("\n"))
}

fn section(out: &mut String, header: &str, items: &[String]) {
    out.push_str(header);
    out.push('\n');
    if items.is_empty() {
        out.push_str(none());
        out.push('\n');
        return;
    }
    for item in items {
        out.push_str(item);
        out.push('\n');
    }
}

/// `PATCH-INFO.txt`.
pub fn info_text(doc: &PatchInfoDoc) -> String {
    let d = &doc.delta;
    let mut s = String::new();
    s.push_str(patch_text("작업: #"));
    s.push_str(&doc.task_id.to_string());
    s.push(' ');
    s.push_str(&doc.title);
    s.push('\n');
    s.push_str(patch_text("레포: "));
    s.push_str(&doc.repo_alias);
    s.push('\n');
    s.push_str(patch_text("패치 전 커밋: "));
    s.push_str(&doc.before);
    s.push('\n');
    s.push_str(patch_text("패치 후 커밋: "));
    s.push_str(&doc.after);
    s.push('\n');
    // Not in contract/patch-texts.json (its scanner left out literals with escapes); pinned by the patch-info.json cases.
    s.push_str("※ 이 패치는 '패치 전' 커밋 상태의 배포본에만 적용한다.\n");
    s.push_str(patch_text("만든 시각: "));
    s.push_str(&format_created_at(doc.created_at));
    s.push('\n');
    s.push_str(patch_text("빌드 명령: "));
    s.push_str(&doc.command);
    s.push('\n');
    s.push_str(patch_text("추가 "));
    s.push_str(&d.added.len().to_string());
    s.push_str(patch_text(" · 변경 "));
    s.push_str(&d.changed.len().to_string());
    s.push_str(patch_text(" · 삭제 "));
    s.push_str(&d.deleted.len().to_string());
    s.push('\n');
    section(&mut s, patch_text("[추가]"), &d.added);
    section(&mut s, patch_text("[변경]"), &d.changed);
    section(&mut s, patch_text("[삭제]"), &d.deleted);
    section(&mut s, patch_text("[소스 변경(참고)]"), &doc.source_changes);
    s
}
