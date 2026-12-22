//! `java.time` text forms the worker shares with Java: `OffsetDateTime.parse` and the decimal
//! seconds the Java `RestClient` writes for an `OffsetDateTime`.

use serde_json::value::RawValue;
use time::{Date, Month, OffsetDateTime, PrimitiveDateTime, Time, UtcOffset};

/// The largest year taken. Java reaches 999,999,999; `time` (with `large-dates`) stops at
/// 999,999, and one year of margin keeps the UTC form of any accepted value representable.
const MAX_YEAR: i64 = 999_998;

/// Java `OffsetDateTime.parse` (`ISO_OFFSET_DATE_TIME`): `yyyy-MM-ddTHH:mm[:ss[.fraction]]` and
/// an offset `Z` or `+HH[:mm[:ss]]`; `T` and `Z` in either case; nothing may follow.
pub fn parse_offset_date_time(s: &str) -> Option<OffsetDateTime> {
    let mut c = Cursor(s.as_bytes());
    let year = c.year()?;
    c.literal(b'-')?;
    let month = Month::try_from(c.two()?).ok()?;
    c.literal(b'-')?;
    let date = Date::from_calendar_date(year, month, c.two()?).ok()?;
    if !c.eat(b'T') && !c.eat(b't') {
        return None;
    }
    let hour = c.two()?;
    c.literal(b':')?;
    let minute = c.two()?;
    let (mut second, mut nano) = (0, 0);
    if c.eat(b':') {
        second = c.two()?;
        if c.eat(b'.') {
            // zero to nine digits; a tenth is left over and fails the offset
            let mut scale = 100_000_000;
            while scale > 0 && c.0.first().is_some_and(u8::is_ascii_digit) {
                nano += u32::from(c.0[0] - b'0') * scale;
                scale /= 10;
                c.0 = &c.0[1..];
            }
        }
    }
    let time = Time::from_hms_nano(hour, minute, second, nano).ok()?;
    let offset = c.offset()?;
    c.0.is_empty()
        .then(|| PrimitiveDateTime::new(date, time).assume_offset(offset))
}

struct Cursor<'a>(&'a [u8]);

impl Cursor<'_> {
    fn eat(&mut self, byte: u8) -> bool {
        let found = self.0.first() == Some(&byte);
        if found {
            self.0 = &self.0[1..];
        }
        found
    }

    fn literal(&mut self, byte: u8) -> Option<()> {
        self.eat(byte).then_some(())
    }

    /// Exactly two digits.
    fn two(&mut self) -> Option<u8> {
        match self.0 {
            [a @ b'0'..=b'9', b @ b'0'..=b'9', rest @ ..] => {
                self.0 = rest;
                Some((a - b'0') * 10 + (b - b'0'))
            }
            _ => None,
        }
    }

    /// Java `appendValue(YEAR, 4, 10, SignStyle.EXCEEDS_PAD)`, strict: four digits without a
    /// sign, five or more with `+`, four or more (not zero) with `-`.
    fn year(&mut self) -> Option<i32> {
        let plus = self.eat(b'+');
        let minus = !plus && self.eat(b'-');
        let len = self.0.iter().take_while(|b| b.is_ascii_digit()).count();
        let fits = match (plus, minus) {
            (true, _) => (5..=10).contains(&len),
            (_, true) => (4..=10).contains(&len),
            _ => len == 4,
        };
        if !fits {
            return None;
        }
        let digits = &self.0[..len];
        let value = digits
            .iter()
            .fold(0i64, |n, d| n * 10 + i64::from(d - b'0'));
        self.0 = &self.0[len..];
        if value > MAX_YEAR || (minus && value == 0) {
            return None;
        }
        i32::try_from(if minus { -value } else { value }).ok()
    }

    /// `Z`, or a sign, two hour digits and optional `:mm` then `:ss`; within ±18:00.
    fn offset(&mut self) -> Option<UtcOffset> {
        if self.eat(b'Z') || self.eat(b'z') {
            return Some(UtcOffset::UTC);
        }
        let sign: i8 = if self.eat(b'+') {
            1
        } else {
            self.literal(b'-')?;
            -1
        };
        let hours = self.two()?;
        // a part that does not fit is left unread, so the whole text fails
        let part = |c: &mut Self| {
            let before = c.0;
            let value = c.eat(b':').then(|| c.two()).flatten().filter(|v| *v <= 59);
            if value.is_none() {
                c.0 = before;
            }
            value
        };
        let minutes = part(self);
        let seconds = minutes.and_then(|_| part(self));
        let (minutes, seconds) = (minutes.unwrap_or(0), seconds.unwrap_or(0));
        let total = u32::from(hours) * 3600 + u32::from(minutes) * 60 + u32::from(seconds);
        if total > 18 * 3600 {
            return None;
        }
        UtcOffset::from_hms(
            sign * i8::try_from(hours).ok()?,
            sign * i8::try_from(minutes).ok()?,
            sign * i8::try_from(seconds).ok()?,
        )
        .ok()
    }
}

/// `<seconds>.<nine nano digits>`, the number Java's `RestClient` writes: Jackson
/// `DecimalUtils` joins the floored epoch seconds and the nanos as text (so half a second before
/// the epoch is `-1.500000000`), and writes the epoch itself as `0.0`.
pub fn epoch_decimal(at: OffsetDateTime) -> Box<RawValue> {
    let (seconds, nanos) = (at.unix_timestamp(), at.nanosecond());
    let text = if (seconds, nanos) == (0, 0) {
        "0.0".to_string()
    } else {
        format!("{seconds}.{nanos:09}")
    };
    RawValue::from_string(text).expect("a decimal is a JSON number")
}
