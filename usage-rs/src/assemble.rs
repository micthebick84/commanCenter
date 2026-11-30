//! `UsageSummaryAssembler`: aggregate rows → summary pieces and the evidence CSV (pure).
//!
//! One row's cost is computed in one place ([`row_cost`]) so the totals and the CSV cannot
//! disagree. Only priced rows add to costs; unpriced rows (model not in the book, fast without a
//! multiplier) add to tokens and are reported.

use crate::contract::PriceBook;
use crate::cost;
use crate::dec::Dec;
use crate::dto::{AggRow, CategoryUsage, ModelUsage, SeriesPoint, Tokens, UnpricedModel};
use crate::jstr;
use crate::period::{Period, Unit, format_date};
use chrono::{NaiveDateTime, Timelike};
use std::cmp::Ordering;
use std::collections::{BTreeMap, HashMap};

/// Display and CSV order of the known categories; unknown ones follow in first-seen order.
const CATEGORIES: [&str; 2] = ["SYMPHONY", "DIRECT"];
const SYNTHETIC: &str = "<synthetic>";
/// The first line of every csv (BOM included); `usage-compare` checks it too.
pub const CSV_HEADER: &str =
    "\u{FEFF}날짜,구분,모델,입력,출력,캐시쓰기5분,캐시쓰기1시간,캐시읽기,비용USD\n";

/// `cost` and `cost_by_bucket` are unrounded (the ratio divides unrounded values);
/// `by_category` and `by_model` costs are response money (scale 4).
#[derive(Debug, Clone, PartialEq)]
pub struct Assembled {
    pub tokens: Tokens,
    pub cost: Dec,
    pub by_category: Vec<CategoryUsage>,
    pub by_model: Vec<ModelUsage>,
    pub cost_by_bucket: BTreeMap<NaiveDateTime, Dec>,
    pub unpriced: Vec<UnpricedModel>,
}

/// Java `IllegalArgumentException`: a row lacks the over-threshold column a model needs.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MissingOverColumn {
    pub threshold: i64,
}

impl std::fmt::Display for MissingOverColumn {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(
            f,
            "구간 기준값 {}의 초과 칸이 집계 행에 없습니다",
            self.threshold
        )
    }
}

impl std::error::Error for MissingOverColumn {}

pub fn assemble(
    rows: &[AggRow],
    book: &PriceBook,
    thresholds: &[i64],
) -> Result<Assembled, MissingOverColumn> {
    let mut tokens = Tokens::ZERO;
    let mut cost = Dec::zero();
    let mut categories: Vec<(String, Sum)> = CATEGORIES
        .iter()
        .map(|c| (c.to_string(), Sum::default()))
        .collect();
    let mut models: HashMap<ModelKey, Sum> = HashMap::new();
    let mut by_bucket: BTreeMap<NaiveDateTime, Dec> = BTreeMap::new();
    for r in rows {
        let c = row_cost(r, book, thresholds)?;
        tokens = tokens.plus(&r.tokens);
        match categories.iter_mut().find(|(name, _)| *name == r.category) {
            Some((_, sum)) => sum.add(&r.tokens, c.as_ref()),
            None => {
                let mut sum = Sum::default();
                sum.add(&r.tokens, c.as_ref());
                categories.push((r.category.clone(), sum));
            }
        }
        models
            .entry(ModelKey::of(r))
            .or_default()
            .add(&r.tokens, c.as_ref());
        if let Some(c) = c {
            cost = cost.add(&c);
            let merged = match by_bucket.get(&r.bucket) {
                Some(prev) => prev.add(&c),
                None => c,
            };
            by_bucket.insert(r.bucket, merged);
        }
    }
    let by_category = categories
        .into_iter()
        .map(|(category, sum)| CategoryUsage {
            category,
            tokens: sum.tokens,
            cost: money(&sum.cost),
        })
        .collect();
    // models with zero tokens are left out of the table and the warnings
    let used: Vec<(ModelKey, Sum)> = models
        .into_iter()
        .filter(|(_, s)| s.tokens.total() > 0)
        .collect();
    let mut by_model: Vec<ModelUsage> = used
        .iter()
        .map(|(k, s)| ModelUsage {
            model: k.label(),
            tokens: s.tokens,
            cost: s.priced_cost(),
        })
        .collect();
    by_model.sort_by(model_order);
    let mut unpriced: Vec<UnpricedModel> = used
        .iter()
        .filter(|(k, s)| !s.priced && k.model != SYNTHETIC)
        .map(|(k, s)| UnpricedModel {
            model: k.label(),
            tokens: s.tokens,
        })
        .collect();
    unpriced.sort_by(|a, b| {
        b.tokens
            .total()
            .cmp(&a.tokens.total())
            .then_with(|| jstr::cmp_utf16(&a.model, &b.model))
    });
    Ok(Assembled {
        tokens,
        cost,
        by_category,
        by_model,
        cost_by_bucket: by_bucket,
        unpriced,
    })
}

/// Every bucket of the period (a day: 24 hours; a week or month: dates) in Seoul time, with the
/// bucket's cost as money; buckets without records are 0.
pub fn series(p: &Period, cost_by_bucket: &BTreeMap<NaiveDateTime, Dec>) -> Vec<SeriesPoint> {
    p.buckets()
        .into_iter()
        .map(|at| {
            let cost = cost_by_bucket
                .get(&at.naive_local())
                .map(money)
                .unwrap_or_else(|| money(&Dec::zero()));
            SeriesPoint { at, cost }
        })
        .collect()
}

/// Evidence CSV: UTF-8 BOM, `\n` line ends, lines by bucket · category · model label, lines
/// with zero tokens left out. A day period prints hours (`yyyy-MM-dd HH:00`), week and month
/// print dates. The cost cell is the line's cost as money, empty when unpriced.
pub fn csv(
    rows: &[AggRow],
    book: &PriceBook,
    thresholds: &[i64],
    unit: Unit,
) -> Result<String, MissingOverColumn> {
    let mut lines: HashMap<(NaiveDateTime, String, ModelKey), Sum> = HashMap::new();
    for r in rows {
        let c = row_cost(r, book, thresholds)?;
        lines
            .entry((r.bucket, r.category.clone(), ModelKey::of(r)))
            .or_default()
            .add(&r.tokens, c.as_ref());
    }
    let mut kept: Vec<((NaiveDateTime, String, ModelKey), Sum)> = lines
        .into_iter()
        .filter(|(_, s)| s.tokens.total() > 0)
        .collect();
    kept.sort_by(|((ba, ca, ma), _), ((bb, cb, mb), _)| {
        ba.cmp(bb)
            .then_with(|| category_order(ca).cmp(&category_order(cb)))
            .then_with(|| jstr::cmp_utf16(ca, cb))
            .then_with(|| jstr::cmp_utf16(&ma.label(), &mb.label()))
    });
    let mut out = String::from(CSV_HEADER);
    for ((bucket, category, model), sum) in kept {
        let t = sum.tokens;
        let when = match unit {
            Unit::Day => format!("{} {:02}:00", format_date(bucket.date()), bucket.hour()),
            Unit::Week | Unit::Month => format_date(bucket.date()),
        };
        let cost = sum
            .priced_cost()
            .map(|c| c.to_plain_string())
            .unwrap_or_default();
        out.push_str(&format!(
            "{when},{},{},{},{},{},{},{},{cost}\n",
            cell(&category),
            cell(&model.label()),
            t.input,
            t.output,
            t.cache_write5m,
            t.cache_write1h,
            t.cache_read
        ));
    }
    Ok(out)
}

/// Response money: `setScale(4, HALF_UP)`.
fn money(v: &Dec) -> Dec {
    v.set_scale_half_up(4)
}

/// Java `"fast".equalsIgnoreCase(speed)`: per UTF-16 unit, equal after upper-casing (or after
/// upper- then lower-casing). Besides ASCII case only U+017F (long s, upper-cases to `S`) maps
/// onto these four letters.
fn is_fast(speed: Option<&str>) -> bool {
    let Some(s) = speed else { return false };
    let chars: Vec<char> = s.chars().collect();
    chars.len() == 4
        && matches!(chars[0], 'f' | 'F')
        && matches!(chars[1], 'a' | 'A')
        && matches!(chars[2], 's' | 'S' | '\u{017F}')
        && matches!(chars[3], 't' | 'T')
}

/// One row's cost: key → fast → the model's threshold column → calculator. `None` = unpriced.
fn row_cost(
    r: &AggRow,
    book: &PriceBook,
    thresholds: &[i64],
) -> Result<Option<Dec>, MissingOverColumn> {
    let Some(key) = book.resolve_key(&r.model) else {
        return Ok(None);
    };
    let price = book.price(key);
    let over = match price.long_context.as_ref().and_then(|lc| lc.threshold) {
        None => false,
        Some(threshold) => match thresholds.iter().position(|t| *t == threshold) {
            Some(i) if i < r.over.len() => r.over[i],
            _ => return Err(MissingOverColumn { threshold }),
        },
    };
    Ok(cost::cost(
        price,
        &r.tokens,
        is_fast(r.speed.as_deref()),
        over,
    ))
}

/// Priced models first by cost descending, unpriced last; then tokens descending, then label.
fn model_order(a: &ModelUsage, b: &ModelUsage) -> Ordering {
    let by_cost = match (&a.cost, &b.cost) {
        (Some(x), Some(y)) => y.cmp(x),
        (Some(_), None) => Ordering::Less,
        (None, Some(_)) => Ordering::Greater,
        (None, None) => Ordering::Equal,
    };
    by_cost
        .then_with(|| b.tokens.total().cmp(&a.tokens.total()))
        .then_with(|| jstr::cmp_utf16(&a.model, &b.model))
}

fn category_order(category: &str) -> usize {
    CATEGORIES
        .iter()
        .position(|c| *c == category)
        .unwrap_or(CATEGORIES.len())
}

/// One CSV cell: a leading `= + - @ TAB CR` gets an apostrophe (no formula execution), then a
/// cell with a comma, quote, LF or CR is quoted with quotes doubled (RFC 4180).
fn cell(v: &str) -> String {
    let s = match v.chars().next() {
        Some('=' | '+' | '-' | '@' | '\t' | '\r') => format!("'{v}"),
        _ => v.to_string(),
    };
    if s.contains([',', '"', '\n', '\r']) {
        format!("\"{}\"", s.replace('"', "\"\""))
    } else {
        s
    }
}

/// A model table / CSV line identity: the model and whether the row is fast.
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
struct ModelKey {
    model: String,
    fast: bool,
}

impl ModelKey {
    fn of(r: &AggRow) -> ModelKey {
        ModelKey {
            model: r.model.clone(),
            fast: is_fast(r.speed.as_deref()),
        }
    }

    /// `"{model} (fast)"` for fast rows.
    fn label(&self) -> String {
        if self.fast {
            format!("{} (fast)", self.model)
        } else {
            self.model.clone()
        }
    }
}

/// Token and cost running totals; `priced` = no unpriced row was added.
#[derive(Debug, Clone)]
struct Sum {
    tokens: Tokens,
    cost: Dec,
    priced: bool,
}

impl Default for Sum {
    fn default() -> Sum {
        Sum {
            tokens: Tokens::ZERO,
            cost: Dec::zero(),
            priced: true,
        }
    }
}

impl Sum {
    fn add(&mut self, t: &Tokens, c: Option<&Dec>) {
        self.tokens = self.tokens.plus(t);
        match c {
            None => self.priced = false,
            Some(c) => self.cost = self.cost.add(c),
        }
    }

    /// Money, or `None` when an unpriced row was mixed in.
    fn priced_cost(&self) -> Option<Dec> {
        self.priced.then(|| money(&self.cost))
    }
}

#[cfg(test)]
mod tests {
    use super::{cell, is_fast};

    #[test]
    fn fast_is_java_equals_ignore_case() {
        for s in ["fast", "FAST", "FaSt", "fa\u{017F}t"] {
            assert!(is_fast(Some(s)), "{s}");
        }
        for s in ["fast ", "standard", "", "fas", "fasts"] {
            assert!(!is_fast(Some(s)), "{s}");
        }
        assert!(!is_fast(None));
    }

    #[test]
    fn cells_are_prefixed_then_quoted() {
        assert_eq!(cell("plain"), "plain");
        assert_eq!(cell("=1+1"), "'=1+1");
        assert_eq!(cell("-a,b"), "\"'-a,b\"");
        assert_eq!(cell("a\"b"), "\"a\"\"b\"");
        assert_eq!(cell("\rx"), "\"'\rx\"");
        assert_eq!(cell(""), "");
    }
}
