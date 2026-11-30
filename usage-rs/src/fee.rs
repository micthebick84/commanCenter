//! `SubscriptionFeeShare` and the summary ratio. For every Seoul date the window touches:
//! (that day's monthly fee ÷ days in its month, scale 10 HALF_UP) × (overlap ÷ day length in
//! nanoseconds, scale 10 HALF_UP), summed.

use crate::dec::Dec;
use crate::dto::FeeEntry;
use crate::period::{SEOUL, Window, start_of_day};
use chrono::{DateTime, Datelike, Days, FixedOffset, Months, NaiveDate};

const SCALE: i32 = 10;

/// `missing_days`: the window has a day without an applicable fee (that day adds 0).
/// `any_fee`: the fee history is not empty (window or not).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FeeShare {
    pub share: Dec,
    pub missing_days: bool,
    pub any_fee: bool,
}

/// The applicable fee of a day is the entry with the latest `effective_from` ≤ that day; among
/// equal dates the first listed wins (Java's stable sort). An empty window gives zero (scale 0).
pub fn between(fees: &[FeeEntry], w: &Window) -> FeeShare {
    let mut latest_first: Vec<&FeeEntry> = fees.iter().collect();
    // a stable sort: entries with equal dates keep their listed order
    latest_first.sort_by_key(|f| std::cmp::Reverse(f.effective_from));
    let mut share = Dec::zero();
    let mut missing_days = false;
    if !w.is_empty() {
        let from = w.from.with_timezone(&SEOUL);
        let to = w.to.with_timezone(&SEOUL);
        let mut day = from.date_naive();
        while start_of_day(day) < to {
            let next = day.checked_add_days(Days::new(1)).expect("date in range");
            match applicable(&latest_first, day) {
                None => missing_days = true,
                Some(fee) => {
                    let day_start = start_of_day(day);
                    let day_end = start_of_day(next);
                    let overlap = nanos(day_start.max(from), day_end.min(to));
                    let daily = fee
                        .monthly_fee
                        .div_half_up(&Dec::from_i64(days_in_month(day)), SCALE);
                    let part = daily
                        .multiply(&overlap)
                        .div_half_up(&nanos(day_start, day_end), SCALE);
                    share = share.add(&part);
                }
            }
            day = next;
        }
    }
    FeeShare {
        share,
        missing_days,
        any_fee: !fees.is_empty(),
    }
}

/// `cost ÷ share` (unrounded values, result scale 2 HALF_UP). `None` when there is no fee
/// history, a day without a fee, or a zero share.
pub fn ratio(cost: &Dec, share: &FeeShare) -> Option<Dec> {
    if !share.any_fee || share.missing_days || share.share.signum() == 0 {
        return None;
    }
    Some(cost.div_half_up(&share.share, 2))
}

fn applicable<'a>(latest_first: &[&'a FeeEntry], day: NaiveDate) -> Option<&'a FeeEntry> {
    latest_first
        .iter()
        .find(|f| f.effective_from <= day)
        .copied()
}

fn days_in_month(day: NaiveDate) -> i64 {
    let first = day.with_day(1).expect("day 1 exists");
    let next = first
        .checked_add_months(Months::new(1))
        .expect("date in range");
    next.signed_duration_since(first).num_days()
}

/// `Duration.between(from, to).toNanos()` as a decimal (unbounded, no overflow).
fn nanos(from: DateTime<FixedOffset>, to: DateTime<FixedOffset>) -> Dec {
    let d = to.signed_duration_since(from);
    let secs = Dec::from_i64(d.num_seconds()).multiply(&Dec::from_i64(1_000_000_000));
    secs.add(&Dec::from_i64(i64::from(d.subsec_nanos())))
}
