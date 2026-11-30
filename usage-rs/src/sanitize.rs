//! Ingest event cleanup (`ClaudeCodeUsageSanitizer`, pure).
//!
//! Invalid events are skipped and counted; strings lose NUL (PostgreSQL text cannot hold it) and
//! are cut to their column length in UTF-16 code units; negative tokens become 0; events with
//! the same key merge into one with the per-column maximum tokens (other fields from the first
//! one). A key holding NUL is skipped, not fixed (it would break duplicate detection).
//! Output order is by key in Java `String` order (UTF-16 code units), like a `TreeMap`.

use crate::dto::{Event, RawEvent};
use crate::jstr;
use chrono::{DateTime, FixedOffset};
use std::collections::HashMap;

const KEY_MAX: usize = 200;
const MODEL_MAX: usize = 100;
const SPEED_MAX: usize = 20;
const TIER_MAX: usize = 30;
const ENTRYPOINT_MAX: usize = 30;
const SESSION_MAX: usize = 100;

/// `skipped` counts null elements and invalid events; `last_event_at` is the latest instant
/// among the kept events (first in key order on a tie). Its offset is the event's as read (see
/// `Event::occurred_at`; Java would hold the same instant in UTC); it only reaches a `timestamptz` column.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Sanitized {
    pub events: Vec<Event>,
    pub skipped: usize,
    pub last_event_at: Option<DateTime<FixedOffset>>,
}

/// A null list behaves like an empty one; null elements are skipped.
pub fn sanitize(raw: Option<Vec<Option<RawEvent>>>) -> Sanitized {
    let raw = raw.unwrap_or_default();
    let mut by_key: HashMap<String, Event> = HashMap::new();
    let mut skipped = 0;
    for e in raw {
        let Some(clean) = e.and_then(clean) else {
            skipped += 1;
            continue;
        };
        match by_key.get_mut(&clean.event_key) {
            Some(first) => max_tokens(first, &clean),
            None => {
                by_key.insert(clean.event_key.clone(), clean);
            }
        }
    }
    let mut events: Vec<Event> = by_key.into_values().collect();
    events.sort_by(|a, b| jstr::cmp_utf16(&a.event_key, &b.event_key));
    let mut last: Option<DateTime<FixedOffset>> = None;
    for e in &events {
        if last.is_none_or(|l| e.occurred_at > l) {
            last = Some(e.occurred_at);
        }
    }
    Sanitized {
        events,
        skipped,
        last_event_at: last,
    }
}

/// The request-level machine name only loses NUL; blank and length are request validation.
pub fn machine(raw: Option<&str>) -> Option<String> {
    strip_nul(raw)
}

fn clean(e: RawEvent) -> Option<Event> {
    let key = e.event_key?;
    if jstr::is_blank(&key) || jstr::utf16_len(&key) > KEY_MAX || key.contains('\0') {
        return None;
    }
    let occurred_at = e.occurred_at?;
    let category = e.category?;
    if category != "SYMPHONY" && category != "DIRECT" {
        return None;
    }
    let model = match strip_nul(e.model.as_deref()) {
        Some(m) if !jstr::is_blank(&m) => cut(m, MODEL_MAX),
        _ => "unknown".to_string(),
    };
    Some(Event {
        event_key: key,
        occurred_at,
        category,
        model,
        speed: strip_nul(e.speed.as_deref()).map(|s| cut(s, SPEED_MAX)),
        service_tier: strip_nul(e.service_tier.as_deref()).map(|s| cut(s, TIER_MAX)),
        entrypoint: strip_nul(e.entrypoint.as_deref()).map(|s| cut(s, ENTRYPOINT_MAX)),
        session_id: strip_nul(e.session_id.as_deref()).map(|s| cut(s, SESSION_MAX)),
        sidechain: e.sidechain == Some(true),
        input_tokens: e.input_tokens.max(0),
        output_tokens: e.output_tokens.max(0),
        cache_write5m_tokens: e.cache_write5m_tokens.max(0),
        cache_write1h_tokens: e.cache_write1h_tokens.max(0),
        cache_read_tokens: e.cache_read_tokens.max(0),
    })
}

/// Keeps `first`'s non-token fields and the larger value of each token column.
fn max_tokens(first: &mut Event, other: &Event) {
    first.input_tokens = first.input_tokens.max(other.input_tokens);
    first.output_tokens = first.output_tokens.max(other.output_tokens);
    first.cache_write5m_tokens = first.cache_write5m_tokens.max(other.cache_write5m_tokens);
    first.cache_write1h_tokens = first.cache_write1h_tokens.max(other.cache_write1h_tokens);
    first.cache_read_tokens = first.cache_read_tokens.max(other.cache_read_tokens);
}

fn strip_nul(s: Option<&str>) -> Option<String> {
    s.map(|s| s.replace('\0', ""))
}

/// Java `s.length() > max ? s.substring(0, max) : s` in UTF-16 code units. Where Java would cut
/// a surrogate pair in half (leaving a lone surrogate, which a Rust string cannot hold), the
/// whole character is dropped instead, so the result has `max - 1` units.
fn cut(s: String, max: usize) -> String {
    if jstr::utf16_len(&s) <= max {
        return s;
    }
    let mut units = 0;
    let mut end = 0;
    for (i, c) in s.char_indices() {
        if units + c.len_utf16() > max {
            break;
        }
        units += c.len_utf16();
        end = i + c.len_utf8();
    }
    s[..end].to_string()
}

#[cfg(test)]
mod tests {
    use super::cut;

    #[test]
    fn cut_counts_utf16_units_and_drops_a_split_pair() {
        assert_eq!(cut("abc".to_string(), 2), "ab");
        assert_eq!(cut("ab".to_string(), 2), "ab");
        assert_eq!(cut("😀😀".to_string(), 2), "😀");
        // Java would keep a lone high surrogate here (3 units); Rust keeps 2
        assert_eq!(cut("😀😀".to_string(), 3), "😀");
        assert_eq!(cut("a😀".to_string(), 2), "a");
    }
}
