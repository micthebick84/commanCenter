//! Replays every case of `contract/cases/cost.json` (Java `UsagePriceBook.resolveKey` +
//! `UsageCostCalculator.cost`). Costs are compared as `toPlainString` text, so the scale counts.

mod common;

use common::{assert_all, book, cases, counts, tokens};
use netis_usage_rs::cost::cost;
use serde_json::{Value, json};

const COST_CASES: &str = include_str!("../contract/cases/cost.json");

fn run(input: &Value) -> Value {
    let book = book(input);
    let key = input["model"].as_str().and_then(|m| book.resolve_key(m));
    let c = key.and_then(|k| {
        cost(
            book.price(k),
            &tokens(&input["tokens"]),
            input["fast"].as_bool().expect("fast"),
            input["longContext"].as_bool().expect("longContext"),
        )
    });
    json!({"key": key, "cost": c.map(|d| d.to_plain_string())})
}

#[test]
fn cost_family_has_the_exact_case_count() {
    let cases = cases(COST_CASES);
    assert_eq!(cases.len(), 40);
    assert_eq!(counts(&cases).get("cost"), Some(&40));
}

#[test]
fn every_cost_case_matches_java() {
    let cases = cases(COST_CASES);
    let all: Vec<&Value> = cases.iter().collect();
    assert_all(&all, run);
}
