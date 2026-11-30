//! `UsageCostCalculator`: tokens × price ÷ 1,000,000 per column, summed, never rounded. The
//! result's scale follows the prices' scales (Java `BigDecimal` exact divide).

use crate::contract::ModelPrice;
use crate::dec::Dec;
use crate::dto::Tokens;

/// `long_context` picks the long-context price of each column that has one (the threshold
/// decision is the caller's). `None` when `fast` and the model has no fast multiplier (unpriced).
pub fn cost(p: &ModelPrice, t: &Tokens, fast: bool, long_context: bool) -> Option<Dec> {
    let lc = if long_context {
        p.long_context.as_ref()
    } else {
        None
    };
    let pick = |over: Option<&Dec>, base: &Dec| over.unwrap_or(base).clone();
    let sum = slot(t.input, &pick(lc.and_then(|l| l.input.as_ref()), &p.input))
        .add(&slot(
            t.output,
            &pick(lc.and_then(|l| l.output.as_ref()), &p.output),
        ))
        .add(&slot(
            t.cache_write5m,
            &pick(lc.and_then(|l| l.cache_write5m.as_ref()), &p.cache_write5m),
        ))
        .add(&slot(
            t.cache_write1h,
            &pick(lc.and_then(|l| l.cache_write1h.as_ref()), &p.cache_write1h),
        ))
        .add(&slot(
            t.cache_read,
            &pick(lc.and_then(|l| l.cache_read.as_ref()), &p.cache_read),
        ));
    if !fast {
        return Some(sum);
    }
    p.fast_multiplier.as_ref().map(|m| sum.multiply(m))
}

/// `price.multiply(valueOf(tokens)).divide(1_000_000)`; dividing by a power of ten always
/// terminates.
fn slot(tokens: i64, price: &Dec) -> Dec {
    price
        .multiply(&Dec::from_i64(tokens))
        .div_exact(&Dec::from_i64(1_000_000))
        .expect("dividing by 10^6 terminates")
}
