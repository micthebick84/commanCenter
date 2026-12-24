//! Values shared with the Java side, embedded from `usage-rs/contract/values.json` (written and
//! guarded by the Java `UsageRsContractTest`; never edit it by hand).

use crate::dec::Dec;
use serde::Deserialize;
use std::collections::BTreeMap;
use std::sync::OnceLock;

const VALUES_JSON: &str = include_str!("../contract/values.json");

/// `values.json`: the price book bound from `application.yml`, the default count-from date, the
/// ingest length limits, the categories and the datasource defaults (no password: Ruling P1).
#[derive(Deserialize, Debug, Clone)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct Values {
    pub prices: BTreeMap<String, ModelPrice>,
    /// `YYYY-MM-DD` text; `config` parses it with the Java date rules.
    pub count_from_default: String,
    pub limits: Limits,
    pub categories: Vec<String>,
    pub datasource_defaults: DatasourceDefaults,
}

/// Ingest field limits (`ClaudeCodeUsageSanitizer`), counted in UTF-16 code units.
#[derive(Deserialize, Debug, Clone, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct Limits {
    pub key: usize,
    pub model: usize,
    pub speed: usize,
    pub tier: usize,
    pub entrypoint: usize,
    pub session: usize,
    pub machine: usize,
    pub batch: usize,
}

#[derive(Deserialize, Debug, Clone, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct DatasourceDefaults {
    pub url: String,
    pub username: String,
}

/// One model's prices (USD per million tokens), `UsageProperties.ModelPrice`. Decimals keep the
/// scale of their text.
#[derive(Deserialize, Debug, Clone, PartialEq)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct ModelPrice {
    pub input: Dec,
    pub output: Dec,
    pub cache_write5m: Dec,
    pub cache_write1h: Dec,
    pub cache_read: Dec,
    #[serde(default)]
    pub fast_multiplier: Option<Dec>,
    #[serde(default)]
    pub long_context: Option<LongContext>,
}

/// Prices for prompts above `threshold` tokens; a missing slot uses the base price.
#[derive(Deserialize, Debug, Clone, PartialEq)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct LongContext {
    #[serde(default)]
    pub threshold: Option<i64>,
    #[serde(default)]
    pub input: Option<Dec>,
    #[serde(default)]
    pub output: Option<Dec>,
    #[serde(default)]
    pub cache_write5m: Option<Dec>,
    #[serde(default)]
    pub cache_write1h: Option<Dec>,
    #[serde(default)]
    pub cache_read: Option<Dec>,
}

pub fn values() -> &'static Values {
    static V: OnceLock<Values> = OnceLock::new();
    V.get_or_init(|| serde_json::from_str(VALUES_JSON).expect("embedded values.json is valid"))
}

/// `UsagePriceBook`: model name → price key → prices. Built from any `prices` object (the
/// contract cases bring their own books).
#[derive(Debug, Clone, PartialEq)]
pub struct PriceBook {
    prices: BTreeMap<String, ModelPrice>,
}

impl PriceBook {
    pub fn new(prices: BTreeMap<String, ModelPrice>) -> PriceBook {
        PriceBook { prices }
    }

    /// The book of `values.json` (= `application.yml`).
    pub fn from_contract() -> PriceBook {
        PriceBook::new(values().prices.clone())
    }

    /// Exact key first; else the model with one trailing `-YYYYMMDD` removed (Java
    /// `replaceFirst("-[0-9]{8}$", "")`, where `$` also matches before a final line terminator).
    pub fn resolve_key(&self, model: &str) -> Option<&str> {
        if let Some((key, _)) = self.prices.get_key_value(model) {
            return Some(key);
        }
        let stripped = strip_date_suffix(model)?;
        self.prices
            .get_key_value(&stripped)
            .map(|(k, _)| k.as_str())
    }

    /// Prices of a key from [`PriceBook::resolve_key`]. Panics on an unknown key (Java would
    /// return null and fail later).
    pub fn price(&self, key: &str) -> &ModelPrice {
        self.prices
            .get(key)
            .unwrap_or_else(|| panic!("no price for key {key}"))
    }

    /// The distinct `longContext.threshold` values, ascending (null thresholds skipped).
    pub fn thresholds(&self) -> Vec<i64> {
        let mut out: Vec<i64> = self
            .prices
            .values()
            .filter_map(|p| p.long_context.as_ref().and_then(|lc| lc.threshold))
            .collect();
        out.sort_unstable();
        out.dedup();
        out
    }
}

/// Java's `$` (no MULTILINE): end of input, or just before a line terminator that ends the input.
const LINE_TERMINATORS: [&str; 6] = ["\r\n", "\n", "\r", "\u{85}", "\u{2028}", "\u{2029}"];

fn strip_date_suffix(model: &str) -> Option<String> {
    let mut ends = vec![(model, "")];
    for t in LINE_TERMINATORS {
        if let Some(body) = model.strip_suffix(t) {
            ends.push((body, t));
            // "\r\n" is one terminator: `$` does not match between its two chars
            break;
        }
    }
    // the leftmost match wins; a body ending before the terminator starts earlier
    ends.reverse();
    for (body, terminator) in ends {
        let bytes = body.as_bytes();
        if bytes.len() >= 9 {
            let tail = &bytes[bytes.len() - 9..];
            if tail[0] == b'-' && tail[1..].iter().all(u8::is_ascii_digit) {
                return Some(format!("{}{terminator}", &body[..body.len() - 9]));
            }
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn values_load_with_the_real_price_book() {
        let v = values();
        assert_eq!(v.prices.len(), 7);
        let opus = &v.prices["claude-opus-5-5"];
        assert_eq!(opus.cache_read.to_plain_string(), "0.2");
        assert_eq!(
            opus.fast_multiplier.as_ref().map(Dec::to_plain_string),
            Some("2".into())
        );
        let opus56 = &v.prices["claude-opus-5-6"];
        assert_eq!(opus56.input.to_plain_string(), "4");
        assert_eq!(opus56.output.to_plain_string(), "20");
        assert_eq!(opus56.cache_read.to_plain_string(), "0.2");
        assert_eq!(
            opus56.fast_multiplier.as_ref().map(Dec::to_plain_string),
            Some("2".into())
        );
        let sonnet56 = &v.prices["claude-sonnet-5-6"];
        assert_eq!(sonnet56.input.to_plain_string(), "2");
        assert_eq!(sonnet56.output.to_plain_string(), "10");
        assert_eq!(sonnet56.cache_read.to_plain_string(), "0.1");
        assert!(sonnet56.fast_multiplier.is_none());
        assert!(v.prices["claude-haiku-4-5"].fast_multiplier.is_none());
        assert_eq!(v.count_from_default, "2026-10-01");
        assert_eq!(v.limits.batch, 1000);
        assert_eq!(v.limits.model, 100);
        assert_eq!(v.categories, ["SYMPHONY", "DIRECT"]);
        assert_eq!(v.datasource_defaults.username, "postgres");
    }

    fn book() -> PriceBook {
        let json = r#"{
            "claude-a": {"input":"1","output":"2","cacheWrite5m":"3","cacheWrite1h":"4","cacheRead":"0.10",
                         "longContext":{"threshold":200000,"input":"2"}},
            "claude-b": {"input":"1","output":"2","cacheWrite5m":"3","cacheWrite1h":"4","cacheRead":"0.1",
                         "fastMultiplier":"1.50","longContext":{"threshold":null,"cacheRead":"0.05"}},
            "claude-c": {"input":"1","output":"2","cacheWrite5m":"3","cacheWrite1h":"4","cacheRead":"0.1",
                         "longContext":{"threshold":1000000}},
            "claude-d": {"input":"1","output":"2","cacheWrite5m":"3","cacheWrite1h":"4","cacheRead":"0.1",
                         "longContext":{"threshold":200000}},
            "claude-a-20260101": {"input":"9","output":"9","cacheWrite5m":"9","cacheWrite1h":"9","cacheRead":"9"}
        }"#;
        PriceBook::new(serde_json::from_str(json).unwrap())
    }

    #[test]
    fn resolve_key_exact_first_then_one_date_suffix() {
        let b = book();
        assert_eq!(b.resolve_key("claude-a"), Some("claude-a"));
        assert_eq!(
            b.resolve_key("claude-a-20260101"),
            Some("claude-a-20260101")
        );
        assert_eq!(b.resolve_key("claude-a-20270101"), Some("claude-a"));
        assert_eq!(b.resolve_key("claude-b-20270101-20270101"), None);
        assert_eq!(b.resolve_key("claude-a-2027010"), None);
        assert_eq!(b.resolve_key("claude-a-202701011"), None);
        assert_eq!(b.resolve_key("claude-a20270101"), None);
        assert_eq!(b.resolve_key("Claude-A"), None);
        assert_eq!(b.resolve_key("claude-a-２０２７０１０１"), None);
        assert_eq!(b.resolve_key(""), None);
        // the suffix before a final newline is stripped, the newline stays (so no key matches)
        assert_eq!(strip_date_suffix("m-20260101\n").as_deref(), Some("m\n"));
        assert_eq!(
            strip_date_suffix("m-20260101\r\n").as_deref(),
            Some("m\r\n")
        );
        assert_eq!(strip_date_suffix("m-20260101\n\n"), None);
        assert_eq!(b.resolve_key("claude-a-20270101\n"), None);
        assert_eq!(b.price("claude-b").cache_read.to_plain_string(), "0.1");
    }

    #[test]
    fn thresholds_are_distinct_ascending_without_nulls() {
        assert_eq!(book().thresholds(), vec![200000, 1000000]);
        assert!(PriceBook::from_contract().thresholds().is_empty());
    }
}
