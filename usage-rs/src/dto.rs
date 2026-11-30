//! Request and response bodies of the usage endpoints, shaped like the Java records
//! (`ClaudeCodeUsage*`, `UsageSummaryResponse`, `SubscriptionFee*`, `UsageTokens`, `UsageAggRow`).
//!
//! Serialized output matches Jackson as the Java API writes it:
//! - fields in record component order, camelCase, nulls written (`"ratio": null`);
//! - money as a JSON **number** with its scale kept (`19.6800`, `200.00`), written from the exact
//!   decimal text through serde_json's `RawValue` (no floating point);
//! - dates as `yyyy-MM-dd`, instants in Seoul `+09:00` like Java `seoul()` + `ISO_OFFSET_DATE_TIME`.
//!
//! Requests are tolerant like Jackson with Spring's defaults: unknown fields are ignored, missing
//! fields and explicit nulls are accepted (null/missing token counts are 0, like a Java `long`).
//! Element-level problems in the ingest batch are the sanitizer's job, not a 400.

use crate::dec::Dec;
use crate::period::{format_date, format_instant};
use chrono::{DateTime, FixedOffset, NaiveDate, NaiveDateTime, NaiveTime, Timelike};
use serde::de::{self, Deserializer};
use serde::ser::{self, Serializer};
use serde::{Deserialize, Serialize};
use serde_json::value::RawValue;

// ---------- tokens ----------

/// `UsageTokens`. Sums wrap like Java `long` arithmetic.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Tokens {
    pub input: i64,
    pub output: i64,
    pub cache_write5m: i64,
    pub cache_write1h: i64,
    pub cache_read: i64,
}

impl Tokens {
    pub const ZERO: Tokens = Tokens {
        input: 0,
        output: 0,
        cache_write5m: 0,
        cache_write1h: 0,
        cache_read: 0,
    };

    pub fn plus(&self, o: &Tokens) -> Tokens {
        Tokens {
            input: self.input.wrapping_add(o.input),
            output: self.output.wrapping_add(o.output),
            cache_write5m: self.cache_write5m.wrapping_add(o.cache_write5m),
            cache_write1h: self.cache_write1h.wrapping_add(o.cache_write1h),
            cache_read: self.cache_read.wrapping_add(o.cache_read),
        }
    }

    pub fn total(&self) -> i64 {
        self.input
            .wrapping_add(self.output)
            .wrapping_add(self.cache_write5m)
            .wrapping_add(self.cache_write1h)
            .wrapping_add(self.cache_read)
    }

    /// Prompt length = every input-side token (output excluded).
    pub fn prompt_tokens(&self) -> i64 {
        self.input
            .wrapping_add(self.cache_write5m)
            .wrapping_add(self.cache_write1h)
            .wrapping_add(self.cache_read)
    }
}

// ---------- ingest ----------

/// `ClaudeCodeUsageBatchRequest`. Bean validation (`@NotBlank`, `@Size`, `@PositiveOrZero`) is
/// the endpoint's job; this only reads the body.
#[derive(Debug, Clone, Default, PartialEq, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct IngestRequest {
    #[serde(default)]
    pub machine: Option<String>,
    #[serde(default)]
    pub unreadable_lines: Option<i32>,
    /// `null` elements are kept: the sanitizer counts them as skipped.
    #[serde(default)]
    pub events: Option<Vec<Option<RawEvent>>>,
}

/// `ClaudeCodeUsageEvent` as received (any field may be missing or null).
#[derive(Debug, Clone, Default, PartialEq, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RawEvent {
    #[serde(default)]
    pub event_key: Option<String>,
    #[serde(default, deserialize_with = "de_opt_offset_date_time")]
    pub occurred_at: Option<DateTime<FixedOffset>>,
    #[serde(default)]
    pub category: Option<String>,
    #[serde(default)]
    pub model: Option<String>,
    #[serde(default)]
    pub speed: Option<String>,
    #[serde(default)]
    pub service_tier: Option<String>,
    #[serde(default)]
    pub entrypoint: Option<String>,
    #[serde(default)]
    pub session_id: Option<String>,
    #[serde(default)]
    pub sidechain: Option<bool>,
    #[serde(default, deserialize_with = "de_long")]
    pub input_tokens: i64,
    #[serde(default, deserialize_with = "de_long")]
    pub output_tokens: i64,
    #[serde(default, deserialize_with = "de_long")]
    pub cache_write5m_tokens: i64,
    #[serde(default, deserialize_with = "de_long")]
    pub cache_write1h_tokens: i64,
    #[serde(default, deserialize_with = "de_long")]
    pub cache_read_tokens: i64,
}

/// A sanitized event: key, time and category present and valid, strings cut, tokens ≥ 0.
/// `occurred_at` keeps the offset it arrived with.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Event {
    pub event_key: String,
    pub occurred_at: DateTime<FixedOffset>,
    pub category: String,
    pub model: String,
    pub speed: Option<String>,
    pub service_tier: Option<String>,
    pub entrypoint: Option<String>,
    pub session_id: Option<String>,
    pub sidechain: bool,
    pub input_tokens: i64,
    pub output_tokens: i64,
    pub cache_write5m_tokens: i64,
    pub cache_write1h_tokens: i64,
    pub cache_read_tokens: i64,
}

/// `ClaudeCodeUsageBatchResponse`: `received` counts every element including skipped ones.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
pub struct IngestResponse {
    pub received: i32,
    pub inserted: i32,
    pub updated: i32,
    pub skipped: i32,
}

// ---------- aggregation ----------

/// `UsageAggRow`: one SQL aggregate row — Seoul bucket start (hour or day) × category × model ×
/// speed × over-threshold flags. `over[i]` = the rows' prompt tokens > `thresholds[i]`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AggRow {
    pub bucket: NaiveDateTime,
    pub category: String,
    pub model: String,
    pub speed: Option<String>,
    pub over: Vec<bool>,
    pub tokens: Tokens,
}

// ---------- summary ----------

/// `UsageSummaryResponse`. Money values must already carry their response scale (4, ratio 2);
/// they are written as they are.
#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SummaryResponse {
    pub period: String,
    #[serde(serialize_with = "ser_date")]
    pub date: NaiveDate,
    #[serde(serialize_with = "ser_instant")]
    pub start: DateTime<FixedOffset>,
    #[serde(serialize_with = "ser_instant")]
    pub end: DateTime<FixedOffset>,
    #[serde(serialize_with = "ser_date")]
    pub count_from: NaiveDate,
    pub in_progress: bool,
    pub tokens: Tokens,
    #[serde(serialize_with = "ser_money")]
    pub cost: Dec,
    pub by_category: Vec<CategoryUsage>,
    pub by_model: Vec<ModelUsage>,
    pub fee_configured: bool,
    pub fee_missing: bool,
    #[serde(serialize_with = "ser_money")]
    pub fee_share: Dec,
    #[serde(serialize_with = "ser_money")]
    pub full_period_fee_share: Dec,
    #[serde(serialize_with = "ser_opt_money")]
    pub ratio: Option<Dec>,
    pub previous: PreviousUsage,
    pub series: Vec<SeriesPoint>,
    pub coverage: Coverage,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct CategoryUsage {
    pub category: String,
    pub tokens: Tokens,
    #[serde(serialize_with = "ser_money")]
    pub cost: Dec,
}

/// `model` is `"{model} (fast)"` for fast rows; `cost` is null when unpriced.
#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct ModelUsage {
    pub model: String,
    pub tokens: Tokens,
    #[serde(serialize_with = "ser_opt_money")]
    pub cost: Option<Dec>,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PreviousUsage {
    #[serde(serialize_with = "ser_instant")]
    pub start: DateTime<FixedOffset>,
    #[serde(serialize_with = "ser_instant")]
    pub until: DateTime<FixedOffset>,
    #[serde(serialize_with = "ser_money")]
    pub cost: Dec,
    #[serde(serialize_with = "ser_money")]
    pub fee_share: Dec,
    #[serde(serialize_with = "ser_opt_money")]
    pub ratio: Option<Dec>,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct SeriesPoint {
    #[serde(serialize_with = "ser_instant")]
    pub at: DateTime<FixedOffset>,
    #[serde(serialize_with = "ser_money")]
    pub cost: Dec,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Coverage {
    pub collectors: Vec<CollectorStatus>,
    #[serde(serialize_with = "ser_opt_instant")]
    pub earliest_event_at: Option<DateTime<FixedOffset>>,
    pub unpriced_models: Vec<UnpricedModel>,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CollectorStatus {
    pub machine: String,
    #[serde(serialize_with = "ser_opt_instant")]
    pub last_reported_at: Option<DateTime<FixedOffset>>,
    #[serde(serialize_with = "ser_opt_instant")]
    pub last_event_at: Option<DateTime<FixedOffset>>,
    pub unreadable_lines: i32,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct UnpricedModel {
    pub model: String,
    pub tokens: Tokens,
}

// ---------- subscription fees ----------

/// `SubscriptionFeeRequest`. `monthlyFee` keeps the digits and scale of the JSON number (or
/// string) it came as; validation (`@NotNull`, `@DecimalMin`, `@Digits(10,2)`) is the endpoint's.
#[derive(Debug, Clone, Default, PartialEq, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FeeRequest {
    #[serde(default, deserialize_with = "de_opt_date")]
    pub effective_from: Option<NaiveDate>,
    #[serde(default, deserialize_with = "de_opt_money")]
    pub monthly_fee: Option<Dec>,
}

/// `SubscriptionFeeView`: `createdAt` in Seoul.
#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct FeeView {
    pub id: i64,
    #[serde(serialize_with = "ser_date")]
    pub effective_from: NaiveDate,
    #[serde(serialize_with = "ser_money")]
    pub monthly_fee: Dec,
    pub currency: String,
    pub created_by: String,
    #[serde(serialize_with = "ser_instant")]
    pub created_at: DateTime<FixedOffset>,
}

/// `SubscriptionFeeShare.FeeEntry`: the monthly fee (USD) that applies from `effective_from`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FeeEntry {
    pub effective_from: NaiveDate,
    pub monthly_fee: Dec,
}

// ---------- text forms ----------

/// Java `ISO_OFFSET_DATE_TIME` printing with the instant's own offset (as Jackson writes an
/// `OffsetDateTime` it did not convert): seconds always, minimal fraction digits, `Z` for a zero
/// offset, otherwise `±HH:MM` (`:SS` when the offset has seconds).
pub fn format_offset_date_time(t: &DateTime<FixedOffset>) -> String {
    let nanos = t.nanosecond();
    let fraction = if nanos == 0 {
        String::new()
    } else {
        let digits = format!("{nanos:09}");
        format!(".{}", digits.trim_end_matches('0'))
    };
    let secs = t.offset().local_minus_utc();
    let offset = if secs == 0 {
        "Z".to_string()
    } else {
        let sign = if secs < 0 { '-' } else { '+' };
        let a = secs.unsigned_abs();
        let (h, m, s) = (a / 3600, a / 60 % 60, a % 60);
        if s == 0 {
            format!("{sign}{h:02}:{m:02}")
        } else {
            format!("{sign}{h:02}:{m:02}:{s:02}")
        }
    };
    format!(
        "{}T{:02}:{:02}:{:02}{fraction}{offset}",
        format_date(t.date_naive()),
        t.hour(),
        t.minute(),
        t.second()
    )
}

/// Java `OffsetDateTime.parse` (`ISO_OFFSET_DATE_TIME`, the base of Jackson's deserializer):
/// `yyyy-MM-ddTHH:mm[:ss[.f{0,9}]]` then `Z` or `±HH[:MM[:SS]]` up to ±18:00; `T` and `Z` in
/// either case. Checked against JDK 21 `OffsetDateTime.parse` for every input of the test
/// `offset_date_times_parse_and_print_like_java`. Not covered: years outside 0000–9999 (Java
/// takes `+`/`-` extended years) and Jackson's own pre-processing (epoch numbers).
pub fn parse_offset_date_time(text: &str) -> Option<DateTime<FixedOffset>> {
    let b = text.as_bytes();
    let digits = |from: usize, n: usize| -> Option<u32> {
        let s = b.get(from..from + n)?;
        if !s.iter().all(u8::is_ascii_digit) {
            return None;
        }
        std::str::from_utf8(s).ok()?.parse().ok()
    };
    let expect = |at: usize, c: u8| b.get(at).map(|x| x.eq_ignore_ascii_case(&c)) == Some(true);
    let year = digits(0, 4)?;
    if !(expect(4, b'-') && expect(7, b'-') && expect(10, b'T') && expect(13, b':')) {
        return None;
    }
    let (month, day, hour, minute) = (digits(5, 2)?, digits(8, 2)?, digits(11, 2)?, digits(14, 2)?);
    let mut i = 16;
    let (mut second, mut nanos) = (0, 0);
    if expect(i, b':') {
        second = digits(i + 1, 2)?;
        i += 3;
        if expect(i, b'.') {
            let start = i + 1;
            let mut end = start;
            while end < b.len() && b[end].is_ascii_digit() {
                end += 1;
            }
            // Java accepts a bare point (`03.Z`): the fraction has 0 to 9 digits
            let n = end - start;
            if n > 9 {
                return None;
            }
            if n > 0 {
                nanos = digits(start, n)? * 10u32.pow(u32::try_from(9 - n).ok()?);
            }
            i = end;
        }
    }
    let offset_secs: i32 = match b.get(i)? {
        b'Z' | b'z' if i + 1 == b.len() => 0,
        sign @ (b'+' | b'-') => {
            // `+HH`, `+HH:MM` or `+HH:MM:SS` (Java `+HH:MM:ss` parses hour-only too, not `+HHMM`)
            let h = digits(i + 1, 2)?;
            let (mut m, mut s) = (0, 0);
            let end = if expect(i + 3, b':') {
                m = digits(i + 4, 2)?;
                if expect(i + 6, b':') {
                    s = digits(i + 7, 2)?;
                    i + 9
                } else {
                    i + 6
                }
            } else {
                i + 3
            };
            if end != b.len() || h > 18 || m > 59 || s > 59 {
                return None;
            }
            let v = i32::try_from(h * 3600 + m * 60 + s).ok()?;
            if v > 18 * 3600 {
                return None;
            }
            if *sign == b'-' { -v } else { v }
        }
        _ => return None,
    };
    let date = NaiveDate::from_ymd_opt(i32::try_from(year).ok()?, month, day)?;
    let time = NaiveTime::from_hms_nano_opt(hour, minute, second, nanos)?;
    let offset = FixedOffset::east_opt(offset_secs)?;
    date.and_time(time).and_local_timezone(offset).single()
}

// ---------- serde helpers ----------

fn raw_number<S: Serializer>(text: String, s: S) -> Result<S::Ok, S::Error> {
    let raw = RawValue::from_string(text).map_err(ser::Error::custom)?;
    raw.serialize(s)
}

/// Money as a JSON number with exactly the decimal's digits and scale (`toPlainString`).
pub fn ser_money<S: Serializer>(v: &Dec, s: S) -> Result<S::Ok, S::Error> {
    raw_number(v.to_plain_string(), s)
}

pub fn ser_opt_money<S: Serializer>(v: &Option<Dec>, s: S) -> Result<S::Ok, S::Error> {
    match v {
        Some(d) => ser_money(d, s),
        None => s.serialize_none(),
    }
}

/// An instant as Java `seoul(t)` then `ISO_OFFSET_DATE_TIME`.
pub fn ser_instant<S: Serializer>(v: &DateTime<FixedOffset>, s: S) -> Result<S::Ok, S::Error> {
    s.serialize_str(&format_instant(v))
}

pub fn ser_opt_instant<S: Serializer>(
    v: &Option<DateTime<FixedOffset>>,
    s: S,
) -> Result<S::Ok, S::Error> {
    match v {
        Some(t) => ser_instant(t, s),
        None => s.serialize_none(),
    }
}

pub fn ser_date<S: Serializer>(v: &NaiveDate, s: S) -> Result<S::Ok, S::Error> {
    s.serialize_str(&format_date(*v))
}

/// A Java `long` field: null or missing is 0.
fn de_long<'de, D: Deserializer<'de>>(d: D) -> Result<i64, D::Error> {
    Ok(Option::<i64>::deserialize(d)?.unwrap_or(0))
}

fn de_opt_offset_date_time<'de, D: Deserializer<'de>>(
    d: D,
) -> Result<Option<DateTime<FixedOffset>>, D::Error> {
    match Option::<String>::deserialize(d)? {
        None => Ok(None),
        Some(text) => parse_offset_date_time(&text)
            .map(Some)
            .ok_or_else(|| de::Error::custom("not an ISO-8601 date-time with offset")),
    }
}

fn de_opt_date<'de, D: Deserializer<'de>>(d: D) -> Result<Option<NaiveDate>, D::Error> {
    match Option::<String>::deserialize(d)? {
        None => Ok(None),
        Some(text) => crate::period::parse_iso_date(&text)
            .map(Some)
            .ok_or_else(|| de::Error::custom("not an ISO-8601 date")),
    }
}

/// A `BigDecimal` field read from the raw JSON text: a number keeps its digits and scale
/// (`200.00` → scale 2), a string holding a decimal is accepted like Jackson does, null → None.
/// Needs a text deserializer (`serde_json::from_str`/`from_slice`), not `from_value`.
fn de_opt_money<'de, D: Deserializer<'de>>(d: D) -> Result<Option<Dec>, D::Error> {
    let raw: Option<Box<RawValue>> = Option::deserialize(d)?;
    let Some(raw) = raw else { return Ok(None) };
    let text = raw.get();
    if text == "null" {
        return Ok(None);
    }
    let body = if text.starts_with('"') {
        serde_json::from_str::<String>(text).map_err(de::Error::custom)?
    } else {
        text.to_string()
    };
    Dec::parse(&body)
        .map(Some)
        .map_err(|_| de::Error::custom("not a decimal number"))
}
