//! When the periodic jobs run (spec 2026-12-22 §5.1): the daily time of the two cleanups (Java
//! cron `second minute hour * * *`), the fixed rate of the docker jobs (Java `@Scheduled`
//! `fixedRate`) and the clock they are judged by.

use super::config::DailyAt;
use std::time::{Duration, Instant};
use time::{OffsetDateTime, Time};

/// The wall clock decides the daily jobs, the monotonic one the periods. Tests drive both.
pub trait Clock: Send + Sync {
    /// Local time with its offset.
    fn wall(&self) -> OffsetDateTime;
    fn mono(&self) -> Instant;
}

pub struct SystemClock;

impl Clock for SystemClock {
    /// The source of the log lines' time: local, else UTC.
    fn wall(&self) -> OffsetDateTime {
        OffsetDateTime::now_local().unwrap_or_else(|_| OffsetDateTime::now_utc())
    }

    fn mono(&self) -> Instant {
        Instant::now()
    }
}

/// The first `at` after `now`, in `now`'s offset.
pub fn next_daily(now: OffsetDateTime, at: DailyAt) -> OffsetDateTime {
    let time = Time::from_hms(at.hour, at.minute, at.second).unwrap_or(Time::MIDNIGHT);
    let today = now.replace_time(time);
    if today > now {
        today
    } else {
        today.saturating_add(time::Duration::DAY)
    }
}

/// The first `start + k * period` after `now`: a fixed rate measured from the start, where a
/// late round is not made up for by a burst.
pub fn next_period(start: Instant, period: Duration, now: Instant) -> Instant {
    let period = period.max(Duration::from_millis(1)).as_nanos();
    let next = (now.saturating_duration_since(start).as_nanos() / period + 1) * period;
    start + Duration::from_nanos(u64::try_from(next).unwrap_or(u64::MAX))
}
