//! Replays every `summary` case (summary.json) and every `serviceCsv` case (csv.json) through
//! `summary::summary` / `summary::csv` with a fake repository built from the case. The fake
//! answers `aggregate` only for the exact `(from, to, bucketUnit, thresholds)` the case lists and
//! records every call in order; the record must equal `expected.repositoryCalls`.

mod common;

use chrono::{DateTime, FixedOffset};
use common::{assert_all, book, cases, counts, date, instant, rows, str_of};
use netis_usage_rs::db::DbError;
use netis_usage_rs::dec::Dec;
use netis_usage_rs::dto::{AggRow, CollectorStatus, FeeEntry};
use netis_usage_rs::period::{Window, format_instant};
use netis_usage_rs::summary::{self, UsageRepo};
use serde_json::{Value, json};
use std::sync::Mutex;

const SUMMARY: &str = include_str!("../contract/cases/summary.json");
const CSV: &str = include_str!("../contract/cases/csv.json");

struct FakeRepo {
    aggregates: Vec<(Value, Vec<AggRow>)>,
    collectors: Vec<CollectorStatus>,
    earliest: Option<DateTime<FixedOffset>>,
    fees: Vec<FeeEntry>,
    calls: Mutex<Vec<Value>>,
}

fn opt_instant(v: &Value) -> Option<DateTime<FixedOffset>> {
    v.as_str()
        .map(|s| DateTime::parse_from_rfc3339(s).expect("case instant"))
}

impl FakeRepo {
    fn from_input(input: &Value) -> FakeRepo {
        let aggregates = input["aggregateRows"]
            .as_array()
            .expect("aggregateRows")
            .iter()
            .map(|a| {
                let key = json!({"fn": "aggregate", "from": a["from"], "to": a["to"],
                    "bucketUnit": a["bucketUnit"], "thresholds": a["thresholds"]});
                (key, rows(a))
            })
            .collect();
        let collectors = input["collectors"]
            .as_array()
            .map(|list| {
                list.iter()
                    .map(|c| CollectorStatus {
                        machine: str_of(c, "machine").to_string(),
                        last_reported_at: opt_instant(&c["lastReportedAt"]),
                        last_event_at: opt_instant(&c["lastEventAt"]),
                        unreadable_lines: i32::try_from(
                            c["unreadableLines"].as_i64().expect("unreadableLines"),
                        )
                        .expect("fits i32"),
                    })
                    .collect()
            })
            .unwrap_or_default();
        let fees = input["fees"]
            .as_array()
            .map(|list| {
                list.iter()
                    .map(|f| FeeEntry {
                        effective_from: date(f, "effectiveFrom"),
                        monthly_fee: Dec::parse(str_of(f, "monthlyFee")).expect("fee"),
                    })
                    .collect()
            })
            .unwrap_or_default();
        FakeRepo {
            aggregates,
            collectors,
            earliest: opt_instant(&input["earliestEventAt"]),
            fees,
            calls: Mutex::new(Vec::new()),
        }
    }

    fn record(&self, call: Value) {
        self.calls.lock().expect("calls").push(call);
    }

    fn calls(&self) -> Value {
        Value::Array(self.calls.lock().expect("calls").clone())
    }
}

impl UsageRepo for FakeRepo {
    async fn aggregate(
        &self,
        window: &Window,
        bucket_unit: &str,
        thresholds: &[i64],
    ) -> Result<Vec<AggRow>, DbError> {
        let call = json!({"fn": "aggregate", "from": format_instant(&window.from),
            "to": format_instant(&window.to), "bucketUnit": bucket_unit, "thresholds": thresholds});
        let rows = self
            .aggregates
            .iter()
            .find(|(key, _)| *key == call)
            .map(|(_, rows)| rows.clone());
        // An unlisted call answers nothing and shows up in the recorded calls.
        let unmatched = rows.is_none();
        self.record(if unmatched {
            json!({"unmatched": call})
        } else {
            call
        });
        Ok(rows.unwrap_or_default())
    }

    async fn collectors(&self) -> Result<Vec<CollectorStatus>, DbError> {
        self.record(json!({"fn": "collectors"}));
        Ok(self.collectors.clone())
    }

    async fn earliest_event_at(
        &self,
        not_before: DateTime<FixedOffset>,
    ) -> Result<Option<DateTime<FixedOffset>>, DbError> {
        self.record(json!({"fn": "earliestEventAt", "since": format_instant(&not_before)}));
        Ok(self.earliest)
    }

    // Not a repository call in Java (UsageSubscriptionFeeService.entries) and not listed in the
    // cases: served from the case input without being recorded.
    async fn fee_entries(&self) -> Result<Vec<FeeEntry>, DbError> {
        Ok(self.fees.clone())
    }
}

/// The cases write money as JSON strings ("19.0400"); the service writes bare numbers. Wrapping
/// every number literal that has a decimal point in quotes makes the two comparable without
/// ever reading money through a float. Token counts are integers and stay numbers.
fn quote_decimals(text: &str) -> String {
    let bytes = text.as_bytes();
    let mut out = String::with_capacity(text.len() + 16);
    let mut i = 0;
    while i < bytes.len() {
        let b = bytes[i];
        if b == b'"' {
            let start = i;
            i += 1;
            while bytes[i] != b'"' {
                if bytes[i] == b'\\' {
                    i += 1;
                }
                i += 1;
            }
            i += 1;
            out.push_str(&text[start..i]);
        } else if b == b'-' || b.is_ascii_digit() {
            let start = i;
            while i < bytes.len()
                && matches!(bytes[i], b'-' | b'+' | b'.' | b'e' | b'E' | b'0'..=b'9')
            {
                i += 1;
            }
            let lit = &text[start..i];
            if lit.contains('.') {
                out.push('"');
                out.push_str(lit);
                out.push('"');
            } else {
                out.push_str(lit);
            }
        } else {
            out.push(b as char);
            i += 1;
        }
    }
    out
}

fn now_of(input: &Value) -> DateTime<FixedOffset> {
    instant(input, "now")
}

fn runtime() -> tokio::runtime::Runtime {
    tokio::runtime::Builder::new_current_thread()
        .build()
        .expect("runtime")
}

fn run_summary(input: &Value) -> Value {
    let repo = FakeRepo::from_input(input);
    let result = runtime().block_on(summary::summary(
        &repo,
        &book(input),
        date(input, "countFrom"),
        input["period"].as_str(),
        input["date"].as_str(),
        now_of(input),
    ));
    match result {
        Ok(response) => {
            let text = serde_json::to_string(&response).expect("serializes");
            let response: Value =
                serde_json::from_str(&quote_decimals(&text)).expect("quoted text parses");
            json!({"response": response, "repositoryCalls": repo.calls()})
        }
        Err(e) => json!({"error": {"status": e.status, "message": e.message},
            "repositoryCalls": repo.calls()}),
    }
}

fn run_csv(input: &Value) -> Value {
    let repo = FakeRepo::from_input(input);
    let result = runtime().block_on(summary::csv(
        &repo,
        &book(input),
        date(input, "countFrom"),
        input["period"].as_str(),
        input["date"].as_str(),
        now_of(input),
    ));
    match result {
        Ok(f) => json!({"fileName": f.file_name,
            "body": String::from_utf8(f.body).expect("utf-8"),
            "repositoryCalls": repo.calls()}),
        Err(e) => json!({"error": {"status": e.status, "message": e.message},
            "repositoryCalls": repo.calls()}),
    }
}

#[test]
fn summary_and_service_csv_case_counts_are_exact() {
    let s = cases(SUMMARY);
    assert_eq!(counts(&s).get("summary"), Some(&27));
    assert_eq!(s.len(), 27);
    let c = cases(CSV);
    assert_eq!(counts(&c).get("serviceCsv"), Some(&7));
    assert_eq!(c.len(), 30);
}

#[test]
fn every_summary_case_matches_java_with_the_same_repository_calls() {
    let all = cases(SUMMARY);
    let picked: Vec<&Value> = all.iter().collect();
    assert_all(&picked, run_summary);
}

#[test]
fn every_service_csv_case_matches_java_with_the_same_repository_calls() {
    let all = cases(CSV);
    let picked: Vec<&Value> = all
        .iter()
        .filter(|c| common::fn_of(c) == "serviceCsv")
        .collect();
    assert_eq!(picked.len(), 7);
    assert_all(&picked, run_csv);
}

#[test]
fn quote_decimals_only_touches_decimal_literals() {
    assert_eq!(
        quote_decimals(r#"{"a":"1.5","b":19.6800,"c":-0.20,"d":12,"e":"x\"9.9"}"#),
        r#"{"a":"1.5","b":"19.6800","c":"-0.20","d":12,"e":"x\"9.9"}"#
    );
}
