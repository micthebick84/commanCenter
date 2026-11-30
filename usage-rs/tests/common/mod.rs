//! Shared helpers for replaying `contract/cases/*.json` (generated from the Java code).
#![allow(dead_code)]

use chrono::{DateTime, FixedOffset, NaiveDate, NaiveDateTime};
use netis_usage_rs::contract::{ModelPrice, PriceBook};
use netis_usage_rs::dto::{AggRow, Tokens};
use serde_json::Value;
use std::collections::BTreeMap;

pub fn cases(text: &str) -> Vec<Value> {
    serde_json::from_str(text).expect("case file parses")
}

pub fn str_of<'a>(v: &'a Value, key: &str) -> &'a str {
    v[key]
        .as_str()
        .unwrap_or_else(|| panic!("missing string {key} in {v}"))
}

pub fn fn_of(case: &Value) -> &str {
    str_of(&case["input"], "fn")
}

/// Counts per `input.fn`.
pub fn counts(cases: &[Value]) -> BTreeMap<String, usize> {
    let mut out = BTreeMap::new();
    for c in cases {
        *out.entry(fn_of(c).to_string()).or_default() += 1;
    }
    out
}

pub fn date(v: &Value, key: &str) -> NaiveDate {
    NaiveDate::parse_from_str(str_of(v, key), "%Y-%m-%d").expect("case date")
}

pub fn instant(v: &Value, key: &str) -> DateTime<FixedOffset> {
    DateTime::parse_from_rfc3339(str_of(v, key)).expect("case instant")
}

pub fn book(input: &Value) -> PriceBook {
    let prices: BTreeMap<String, ModelPrice> =
        serde_json::from_value(input["prices"].clone()).expect("case prices");
    PriceBook::new(prices)
}

pub fn tokens(v: &Value) -> Tokens {
    serde_json::from_value(v.clone()).expect("case tokens")
}

pub fn bucket(text: &str) -> NaiveDateTime {
    NaiveDateTime::parse_from_str(text, "%Y-%m-%dT%H:%M:%S").expect("case bucket")
}

pub fn bucket_text(b: &NaiveDateTime) -> String {
    b.format("%Y-%m-%dT%H:%M:%S").to_string()
}

pub fn rows(input: &Value) -> Vec<AggRow> {
    input["rows"]
        .as_array()
        .expect("rows")
        .iter()
        .map(|r| AggRow {
            bucket: bucket(str_of(r, "bucket")),
            category: str_of(r, "category").to_string(),
            model: str_of(r, "model").to_string(),
            speed: r["speed"].as_str().map(str::to_string),
            over: r["over"]
                .as_array()
                .expect("over")
                .iter()
                .map(|b| b.as_bool().expect("over flag"))
                .collect(),
            tokens: tokens(&r["tokens"]),
        })
        .collect()
}

pub fn error_json(message: String) -> Value {
    serde_json::json!({"error": {"exception": "IllegalArgumentException", "message": message}})
}

/// Fails with every differing case listed.
pub fn assert_all(cases: &[&Value], run: impl Fn(&Value) -> Value) {
    let mut failures = Vec::new();
    for c in cases {
        let actual = run(&c["input"]);
        if actual != c["expected"] {
            failures.push(format!(
                "{}\n  expected {}\n  actual   {}",
                str_of(c, "name"),
                c["expected"],
                actual
            ));
        }
    }
    assert!(
        failures.is_empty(),
        "{} of {} cases differ:\n{}",
        failures.len(),
        cases.len(),
        failures.join("\n")
    );
}

#[cfg(feature = "db-tests")]
pub mod pg;
