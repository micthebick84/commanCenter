//! Report periods in Seoul time (`UsagePeriod`, `UsagePeriodUnit`, `UsageWindow`).
//!
//! A period is a half-open range of Seoul dates [start, end_exclusive); boundaries are Seoul
//! midnights and weeks start on ISO Monday. Seoul is a fixed `+09:00` (no DST in the range this
//! service covers). "Now" is always a parameter. Instants carry nanoseconds; comparisons are by
//! instant and every window boundary is expressed in Seoul time.

use crate::jstr;
use chrono::{DateTime, Datelike, Days, FixedOffset, Months, NaiveDate, TimeDelta, Timelike};

/// `+09:00`.
pub const SEOUL: FixedOffset = match FixedOffset::east_opt(9 * 3600) {
    Some(offset) => offset,
    None => panic!("valid offset"),
};

/// Dates outside these years are refused by [`parse_date`] (Java accepts up to ±999,999,999; the
/// date library here stops near ±262,000, and the database far earlier).
const MAX_ABS_YEAR: i64 = 200_000;

/// A Java `TaskException` with status 400: same message, same status.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BadRequest {
    pub status: u16,
    pub message: String,
}

impl BadRequest {
    fn new(message: String) -> BadRequest {
        BadRequest {
            status: 400,
            message,
        }
    }
}

impl std::fmt::Display for BadRequest {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.message)
    }
}

impl std::error::Error for BadRequest {}

/// The `period` request value. `wire` = request text, `bucket_unit` = chart bucket (SQL
/// `date_trunc` unit).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Unit {
    Day,
    Week,
    Month,
}

impl Unit {
    /// `None` → month; exactly lowercase `day`, `week`, `month`; anything else is 400
    /// `알 수 없는 기간: <raw>`.
    pub fn parse(raw: Option<&str>) -> Result<Unit, BadRequest> {
        match raw {
            None | Some("month") => Ok(Unit::Month),
            Some("day") => Ok(Unit::Day),
            Some("week") => Ok(Unit::Week),
            Some(other) => Err(BadRequest::new(format!("알 수 없는 기간: {other}"))),
        }
    }

    pub fn wire(self) -> &'static str {
        match self {
            Unit::Day => "day",
            Unit::Week => "week",
            Unit::Month => "month",
        }
    }

    pub fn bucket_unit(self) -> &'static str {
        match self {
            Unit::Day => "hour",
            Unit::Week | Unit::Month => "day",
        }
    }
}

/// `UsagePeriod.parseDate`: null or blank (Java `isBlank`) → Seoul today of `now`; else Java
/// `LocalDate.parse(raw.trim())` (strict ISO), failing with 400 `날짜 형식이 틀렸습니다: <raw>`
/// (the untrimmed raw text).
pub fn parse_date(raw: Option<&str>, now: DateTime<FixedOffset>) -> Result<NaiveDate, BadRequest> {
    match raw {
        None => Ok(seoul_date(now)),
        Some(r) if jstr::is_blank(r) => Ok(seoul_date(now)),
        Some(r) => parse_iso_date(jstr::trim(r))
            .ok_or_else(|| BadRequest::new(format!("날짜 형식이 틀렸습니다: {r}"))),
    }
}

fn seoul_date(now: DateTime<FixedOffset>) -> NaiveDate {
    now.with_timezone(&SEOUL).date_naive()
}

/// Java `DateTimeFormatter.ISO_LOCAL_DATE` in strict mode: year of 4 to 10 ASCII digits (more
/// than 4 only with `+`, `+` only with more than 4, `-` allowed but not for zero), then `-MM-DD`
/// with exactly two digits each, a real calendar date, and nothing after. Also used for
/// `USAGE_COUNT_FROM` (`UsageProperties` parses it the same way).
pub fn parse_iso_date(text: &str) -> Option<NaiveDate> {
    let bytes = text.as_bytes();
    let (sign, rest) = match bytes.first()? {
        b'+' => (Some(true), &bytes[1..]),
        b'-' => (Some(false), &bytes[1..]),
        _ => (None, bytes),
    };
    let year_len = rest
        .iter()
        .take(10)
        .take_while(|b| b.is_ascii_digit())
        .count();
    if year_len < 4 {
        return None;
    }
    let year_digits = std::str::from_utf8(&rest[..year_len]).ok()?;
    let year_abs: i64 = year_digits.parse().ok()?;
    match sign {
        Some(true) if year_len <= 4 => return None,
        None if year_len > 4 => return None,
        Some(false) if year_abs == 0 => return None,
        _ => {}
    }
    let tail = &rest[year_len..];
    // "-MM-DD" exactly
    if tail.len() != 6 || tail[0] != b'-' || tail[3] != b'-' {
        return None;
    }
    let two = |s: &[u8]| -> Option<u32> {
        if s.iter().all(u8::is_ascii_digit) {
            Some(u32::from(s[0] - b'0') * 10 + u32::from(s[1] - b'0'))
        } else {
            None
        }
    };
    let month = two(&tail[1..3])?;
    let day = two(&tail[4..6])?;
    if year_abs > MAX_ABS_YEAR {
        return None;
    }
    let year = i32::try_from(if sign == Some(false) {
        -year_abs
    } else {
        year_abs
    })
    .ok()?;
    NaiveDate::from_ymd_opt(year, month, day)
}

/// Java `LocalDate.toString()`: `yyyy-MM-dd`, a `+` before years above 9999.
pub fn format_date(d: NaiveDate) -> String {
    let year = d.year();
    let y = if year > 9999 {
        format!("+{year}")
    } else if year < 0 {
        format!("-{:04}", year.unsigned_abs())
    } else {
        format!("{year:04}")
    };
    format!("{y}-{:02}-{:02}", d.month(), d.day())
}

/// The instant in Seoul time as Java `ISO_OFFSET_DATE_TIME` prints it: seconds always, the
/// fraction with as few digits as needed (`.5`, `.123456789`), offset `+09:00`.
pub fn format_instant(t: &DateTime<FixedOffset>) -> String {
    let s = t.with_timezone(&SEOUL);
    let nanos = s.nanosecond();
    let fraction = if nanos == 0 {
        String::new()
    } else {
        let digits = format!("{nanos:09}");
        format!(".{}", digits.trim_end_matches('0'))
    };
    format!(
        "{}T{:02}:{:02}:{:02}{fraction}+09:00",
        format_date(s.date_naive()),
        s.hour(),
        s.minute(),
        s.second()
    )
}

/// Seoul midnight starting `d`.
pub fn start_of_day(d: NaiveDate) -> DateTime<FixedOffset> {
    d.and_time(chrono::NaiveTime::MIN)
        .and_local_timezone(SEOUL)
        .single()
        .expect("a fixed offset has one local time")
}

/// `UsageWindow`: the half-open range [from, to); empty when `from` is not before `to`.
/// Inverted windows (from after to) are kept as they are, like Java.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Window {
    pub from: DateTime<FixedOffset>,
    pub to: DateTime<FixedOffset>,
}

impl Window {
    pub fn is_empty(&self) -> bool {
        self.from >= self.to
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Period {
    pub unit: Unit,
    pub start: NaiveDate,
    pub end_exclusive: NaiveDate,
}

impl Period {
    /// The day, the ISO week (Monday first) or the month containing `date`.
    pub fn containing(unit: Unit, date: NaiveDate) -> Period {
        let (start, end_exclusive) = match unit {
            Unit::Day => (date, add_days(date, 1)),
            Unit::Week => {
                let monday = date
                    .checked_sub_days(Days::new(u64::from(date.weekday().num_days_from_monday())))
                    .expect("date in range");
                (monday, add_days(monday, 7))
            }
            Unit::Month => {
                let first = date.with_day(1).expect("day 1 exists");
                let next = first
                    .checked_add_months(Months::new(1))
                    .expect("date in range");
                (first, next)
            }
        };
        Period {
            unit,
            start,
            end_exclusive,
        }
    }

    /// The period of the same unit containing the day before `start`.
    pub fn previous(&self) -> Period {
        let day_before = self
            .start
            .checked_sub_days(Days::new(1))
            .expect("date in range");
        Period::containing(self.unit, day_before)
    }

    pub fn start_at(&self) -> DateTime<FixedOffset> {
        start_of_day(self.start)
    }

    pub fn end_at(&self) -> DateTime<FixedOffset> {
        start_of_day(self.end_exclusive)
    }

    /// start_at ≤ now < end_at.
    pub fn in_progress(&self, now: DateTime<FixedOffset>) -> bool {
        now >= self.start_at() && now < self.end_at()
    }

    /// The whole period: [max(start_at, count_from midnight), end_at).
    pub fn full_window(&self, count_from: NaiveDate) -> Window {
        clipped(count_from, self.start_at(), self.end_at())
    }

    /// So far: [max(start_at, count_from midnight), min(end_at, now)).
    pub fn elapsed_window(&self, count_from: NaiveDate, now: DateTime<FixedOffset>) -> Window {
        clipped(
            count_from,
            self.start_at(),
            earlier(self.end_at(), now.with_timezone(&SEOUL)),
        )
    }

    /// The previous period's comparison window: while this period is in progress, the previous
    /// period's start plus the same elapsed time (nanoseconds), capped at its end; otherwise the
    /// whole previous period. Clipped by `count_from` like the others.
    pub fn previous_comparable(&self, count_from: NaiveDate, now: DateTime<FixedOffset>) -> Window {
        let prev = self.previous();
        if !self.in_progress(now) {
            return prev.full_window(count_from);
        }
        let elapsed: TimeDelta = now.signed_duration_since(self.start_at());
        let same_elapsed = prev.start_at() + elapsed;
        clipped(
            count_from,
            prev.start_at(),
            earlier(prev.end_at(), same_elapsed),
        )
    }

    /// Chart bucket starts (Seoul): 24 hours for a day, one per date for a week or month.
    pub fn buckets(&self) -> Vec<DateTime<FixedOffset>> {
        let end = self.end_at();
        let mut out = Vec::new();
        match self.unit {
            Unit::Day => {
                let mut t = self.start_at();
                while t < end {
                    out.push(t);
                    t += TimeDelta::hours(1);
                }
            }
            Unit::Week | Unit::Month => {
                let mut d = self.start;
                while d < self.end_exclusive {
                    out.push(start_of_day(d));
                    d = add_days(d, 1);
                }
            }
        }
        out
    }
}

fn add_days(d: NaiveDate, n: u64) -> NaiveDate {
    d.checked_add_days(Days::new(n)).expect("date in range")
}

fn clipped(
    count_from: NaiveDate,
    from: DateTime<FixedOffset>,
    to: DateTime<FixedOffset>,
) -> Window {
    let floor = start_of_day(count_from);
    Window {
        from: if from < floor { floor } else { from },
        to,
    }
}

/// `b` when strictly before `a`, else `a` (Java `earlier`).
fn earlier(a: DateTime<FixedOffset>, b: DateTime<FixedOffset>) -> DateTime<FixedOffset> {
    if b < a { b } else { a }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn extreme_parsed_dates_do_not_panic() {
        let now = DateTime::parse_from_rfc3339("2026-11-15T12:00:00+09:00").unwrap();
        for raw in ["+200000-12-31", "-200000-01-01"] {
            let d = parse_date(Some(raw), now).expect(raw);
            for unit in [Unit::Day, Unit::Week, Unit::Month] {
                let p = Period::containing(unit, d);
                let _ = p.previous().full_window(d);
                let _ = p.previous_comparable(d, now);
                assert!(!p.buckets().is_empty());
            }
        }
        assert!(parse_date(Some("+200001-01-01"), now).is_err());
    }
}
