//! One line of a Claude Code log (jsonl), as Java `ClaudeCodeUsageLineParser` reads it: an
//! assistant line with `message.usage` is an event, other lines are skipped, and a broken line or
//! a usage line without key or time is unreadable. `message.content` and tool input are never
//! decoded, and no tree of the line is built.
//!
//! Differences from Java, both kept on purpose: Jackson refuses nesting deeper than 1,000 and a
//! string longer than 20,000,000 characters, so Java counts such a line as unreadable; here it is
//! read. (Jackson's limits on the length of a number and of a field name are not copied either.)
//! The whole line must be UTF-8, including bytes after the first JSON value that Java never looks
//! at. A lone `\ud83d`-style escape in a value that is decoded becomes U+FFFD (Java keeps the
//! half surrogate, which a Rust string cannot hold).

use std::fmt;

use serde::Deserialize;
use serde::de::{DeserializeSeed, Deserializer, IgnoredAny, MapAccess, Visitor};
use serde_json::value::RawValue;
use time::OffsetDateTime;

use crate::javatime::parse_offset_date_time;
use crate::patch::javastr::{java_is_blank, java_trim};

/// Java `KEY_MAX`, in UTF-16 units.
const KEY_MAX: usize = 200;

#[derive(Clone, PartialEq)]
pub struct UsageLine {
    pub event_key: String,
    pub occurred_at: OffsetDateTime,
    /// Only for telling Symphony from direct use; never sent.
    pub cwd: Option<String>,
    pub model: String,
    pub speed: Option<String>,
    pub service_tier: Option<String>,
    pub entrypoint: Option<String>,
    pub session_id: Option<String>,
    pub sidechain: bool,
    pub input: i64,
    pub output: i64,
    pub cache_write_5m: i64,
    pub cache_write_1h: i64,
    pub cache_read: i64,
}

// Hand-written: `cwd` is a folder path and is never printed.
impl fmt::Debug for UsageLine {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("UsageLine")
            .field("event_key", &self.event_key)
            .field("occurred_at", &self.occurred_at)
            .field("model", &self.model)
            .field("speed", &self.speed)
            .field("service_tier", &self.service_tier)
            .field("entrypoint", &self.entrypoint)
            .field("session_id", &self.session_id)
            .field("sidechain", &self.sidechain)
            .field("input", &self.input)
            .field("output", &self.output)
            .field("cache_write_5m", &self.cache_write_5m)
            .field("cache_write_1h", &self.cache_write_1h)
            .field("cache_read", &self.cache_read)
            .finish_non_exhaustive()
    }
}

impl UsageLine {
    /// The same answer is logged on several lines: each token column takes the larger value, the
    /// rest stays as in `self`.
    pub fn max_with(&mut self, o: &UsageLine) {
        self.input = self.input.max(o.input);
        self.output = self.output.max(o.output);
        self.cache_write_5m = self.cache_write_5m.max(o.cache_write_5m);
        self.cache_write_1h = self.cache_write_1h.max(o.cache_write_1h);
        self.cache_read = self.cache_read.max(o.cache_read);
    }
}

#[derive(Debug, Clone, PartialEq)]
// a parsed line is used at once, never stored, so the large variant costs nothing
#[allow(clippy::large_enum_variant)]
pub enum ParsedLine {
    Skip,
    Unreadable,
    Event(UsageLine),
}

pub fn parse(line: &[u8]) -> ParsedLine {
    let Ok(text) = std::str::from_utf8(line) else {
        return ParsedLine::Unreadable;
    };
    let text = text.strip_prefix('\u{feff}').unwrap_or(text);
    let text = text.trim_start_matches([' ', '\t', '\r', '\n']);
    if text.is_empty() {
        return ParsedLine::Skip;
    }
    // Only the first value counts, as with `readTree`; this pass checks all of its syntax.
    let first = IgnoredAny::deserialize(&mut serde_json::Deserializer::from_str(text));
    if !text.starts_with('{') || first.is_err() {
        return ParsedLine::Unreadable;
    }
    event(text)
}

/// `text` starts with a syntactically valid JSON object.
fn event(text: &str) -> ParsedLine {
    let Some(
        [
            kind,
            message,
            request_id,
            timestamp,
            cwd,
            entrypoint,
            session_id,
            sidechain,
        ],
    ) = fields(
        text,
        [
            "type",
            "message",
            "requestId",
            "timestamp",
            "cwd",
            "entrypoint",
            "sessionId",
            "isSidechain",
        ],
    )
    else {
        return ParsedLine::Unreadable;
    };
    if string(kind).as_deref() != Some("assistant") {
        return ParsedLine::Skip;
    }
    let Some([id, model, usage]) = object(message, ["id", "model", "usage"]) else {
        return ParsedLine::Skip;
    };
    let Some(
        [
            input,
            output,
            cache_read,
            cache_write,
            split,
            speed,
            service_tier,
        ],
    ) = object(
        usage,
        [
            "input_tokens",
            "output_tokens",
            "cache_read_input_tokens",
            "cache_creation_input_tokens",
            "cache_creation",
            "speed",
            "service_tier",
        ],
    )
    else {
        return ParsedLine::Skip;
    };

    let Some(message_id) = string(id).filter(|s| !java_is_blank(s)) else {
        return ParsedLine::Unreadable;
    };
    let event_key = match string(request_id).filter(|s| !java_is_blank(s)) {
        Some(request) => format!("{message_id}:{request}"),
        None => message_id,
    };
    if event_key.encode_utf16().count() > KEY_MAX {
        return ParsedLine::Unreadable;
    }
    let Some(occurred_at) = string(timestamp).and_then(|s| parse_offset_date_time(&s)) else {
        return ParsedLine::Unreadable;
    };

    let (mut write_5m, mut write_1h) = object(
        split,
        ["ephemeral_5m_input_tokens", "ephemeral_1h_input_tokens"],
    )
    .map_or((0, 0), |[five, hour]| (tokens(five), tokens(hour)));
    // Java's long addition wraps
    if write_5m.wrapping_add(write_1h) == 0 {
        write_5m = tokens(cache_write);
        write_1h = 0;
    }
    ParsedLine::Event(UsageLine {
        event_key,
        occurred_at,
        cwd: string(cwd),
        model: string(model)
            .filter(|s| !java_is_blank(s))
            .unwrap_or_else(|| "unknown".to_string()),
        speed: string(speed),
        service_tier: string(service_tier),
        entrypoint: string(entrypoint),
        session_id: string(session_id),
        sidechain: boolean(sidechain),
        input: tokens(input),
        output: tokens(output),
        cache_write_5m: write_5m,
        cache_write_1h: write_1h,
        cache_read: tokens(cache_read),
    })
}

/// The raw values of the named members of the object `json` starts with; a repeated name keeps
/// its last value.
fn fields<'a, const N: usize>(
    json: &'a str,
    names: [&str; N],
) -> Option<[Option<&'a RawValue>; N]> {
    serde_json::Deserializer::from_str(json)
        .deserialize_map(Members(names))
        .ok()
}

/// [`fields`] of a member that is an object; `None` when it is absent or something else.
fn object<'a, const N: usize>(
    raw: Option<&'a RawValue>,
    names: [&str; N],
) -> Option<[Option<&'a RawValue>; N]> {
    let json = raw?.get();
    json.starts_with('{').then(|| fields(json, names)).flatten()
}

struct Members<'n, const N: usize>([&'n str; N]);

impl<'de, const N: usize> Visitor<'de> for Members<'_, N> {
    type Value = [Option<&'de RawValue>; N];

    fn expecting(&self, f: &mut fmt::Formatter) -> fmt::Result {
        f.write_str("an object")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut found = [None; N];
        while let Some(name) = map.next_key_seed(Bytes)? {
            match self.0.iter().position(|n| n.as_bytes() == name) {
                Some(i) => found[i] = Some(map.next_value::<&RawValue>()?),
                None => {
                    map.next_value::<IgnoredAny>()?;
                }
            }
        }
        Ok(found)
    }
}

/// A JSON string as bytes: unlike `String`, this takes a lone surrogate escape (as WTF-8).
struct Bytes;

impl<'de> DeserializeSeed<'de> for Bytes {
    type Value = Vec<u8>;

    fn deserialize<D: Deserializer<'de>>(self, d: D) -> Result<Vec<u8>, D::Error> {
        d.deserialize_bytes(Bytes)
    }
}

impl Visitor<'_> for Bytes {
    type Value = Vec<u8>;

    fn expecting(&self, f: &mut fmt::Formatter) -> fmt::Result {
        f.write_str("a string")
    }

    fn visit_bytes<E>(self, v: &[u8]) -> Result<Vec<u8>, E> {
        Ok(v.to_vec())
    }
}

/// Java `text(node, field)`: the value of a string member, else nothing.
fn string(raw: Option<&RawValue>) -> Option<String> {
    let json = raw?.get();
    if !json.starts_with('"') {
        return None;
    }
    let bytes = Bytes
        .deserialize(&mut serde_json::Deserializer::from_str(json))
        .ok()?;
    Some(from_wtf8(bytes))
}

/// Each half surrogate (`ED A0..BF xx`) becomes one U+FFFD, so it still counts as one UTF-16 unit.
fn from_wtf8(bytes: Vec<u8>) -> String {
    let mut rest = match String::from_utf8(bytes) {
        Ok(s) => return s,
        Err(e) => e.into_bytes(),
    };
    let mut out = String::new();
    loop {
        let valid = match std::str::from_utf8(&rest) {
            Ok(s) => {
                out.push_str(s);
                return out;
            }
            Err(e) => e.valid_up_to(),
        };
        out.push_str(&String::from_utf8_lossy(&rest[..valid]));
        out.push('\u{fffd}');
        rest.drain(..rest.len().min(valid + 3));
    }
}

/// Java `tokens`: a number that fits a long (a fraction is cut off), never below zero; anything
/// else is zero.
fn tokens(raw: Option<&RawValue>) -> i64 {
    let Some(number) = raw.map(RawValue::get) else {
        return 0;
    };
    let value = if number.contains(['.', 'e', 'E']) {
        // Jackson's range check is made in doubles, and the cast saturates like Java's
        number
            .parse::<f64>()
            .ok()
            .filter(|f| *f >= i64::MIN as f64 && *f <= i64::MAX as f64)
            .map_or(0, |f| f as i64)
    } else {
        number.parse::<i64>().unwrap_or(0)
    };
    value.max(0)
}

/// Jackson `asBoolean(false)`: a boolean, the text `true` (trimmed), or a non-zero integer.
fn boolean(raw: Option<&RawValue>) -> bool {
    let Some(json) = raw.map(RawValue::get) else {
        return false;
    };
    match json.as_bytes().first() {
        Some(b'"') => string(raw).is_some_and(|s| java_trim(&s) == "true"),
        Some(b'-' | b'0'..=b'9') => {
            !json.contains(['.', 'e', 'E']) && json.bytes().any(|b| matches!(b, b'1'..=b'9'))
        }
        _ => json == "true",
    }
}
