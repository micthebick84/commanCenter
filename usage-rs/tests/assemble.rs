//! Replays every case of `contract/cases/assemble.json` and the direct `csv` cases of
//! `contract/cases/csv.json` (Java `UsageSummaryAssembler.assemble`, `series`, `csv`), and builds
//! the summary of `summary-response.json` from the same inputs the Java contract test used, then
//! compares the serialized text byte for byte.
//!
//! The `serviceCsv` cases of csv.json and the `summary` family run through the summary service
//! with recorded repository calls; they are replayed by the service task (Task 6).

mod common;

use chrono::{DateTime, NaiveDate};
use common::{
    assert_all, book, bucket, bucket_text, cases, counts, error_json, fn_of, rows, str_of,
};
use netis_usage_rs::assemble::{assemble, csv, series};
use netis_usage_rs::contract::PriceBook;
use netis_usage_rs::dec::Dec;
use netis_usage_rs::dto::{
    AggRow, CollectorStatus, Coverage, FeeEntry, PreviousUsage, SummaryResponse, Tokens,
};
use netis_usage_rs::fee::{between, ratio};
use netis_usage_rs::period::{Period, Unit, format_instant};
use serde_json::{Value, json};

const ASSEMBLE_CASES: &str = include_str!("../contract/cases/assemble.json");
const CSV_CASES: &str = include_str!("../contract/cases/csv.json");
const SUMMARY_RESPONSE: &str = include_str!("../contract/summary-response.json");

fn unit(v: &Value) -> Unit {
    Unit::parse(Some(str_of(v, "unit"))).expect("case unit")
}

fn run_assemble(input: &Value) -> Value {
    let book = book(input);
    let thresholds = book.thresholds();
    let a = match assemble(&rows(input), &book, &thresholds) {
        Ok(a) => a,
        Err(e) => return error_json(e.to_string()),
    };
    let mut out = json!({
        "thresholds": thresholds,
        "tokens": a.tokens,
        "cost": a.cost.to_plain_string(),
        "byCategory": a.by_category.iter().map(|c| json!({
            "category": c.category, "tokens": c.tokens, "cost": c.cost.to_plain_string(),
        })).collect::<Vec<_>>(),
        "byModel": a.by_model.iter().map(|m| json!({
            "model": m.model, "tokens": m.tokens, "cost": m.cost.as_ref().map(Dec::to_plain_string),
        })).collect::<Vec<_>>(),
        "costByBucket": a.cost_by_bucket.iter().map(|(b, c)| json!({
            "bucket": bucket_text(b), "cost": c.to_plain_string(),
        })).collect::<Vec<_>>(),
        "unpriced": a.unpriced.iter().map(|u| json!({"model": u.model, "tokens": u.tokens}))
            .collect::<Vec<_>>(),
    });
    let s = &input["series"];
    if !s.is_null() {
        let p = Period::containing(unit(s), common::date(s, "date"));
        out["series"] = series(&p, &a.cost_by_bucket)
            .iter()
            .map(|pt| json!({"at": format_instant(&pt.at), "cost": pt.cost.to_plain_string()}))
            .collect();
    }
    out
}

fn run_csv(input: &Value) -> Value {
    let book = book(input);
    let thresholds = book.thresholds();
    match csv(&rows(input), &book, &thresholds, unit(input)) {
        Ok(text) => json!(text),
        Err(e) => error_json(e.to_string()),
    }
}

#[test]
fn assemble_family_has_the_exact_case_count() {
    let cases = cases(ASSEMBLE_CASES);
    assert_eq!(cases.len(), 42);
    assert_eq!(counts(&cases).get("assemble"), Some(&42));
}

#[test]
fn every_assemble_case_matches_java() {
    let cases = cases(ASSEMBLE_CASES);
    let all: Vec<&Value> = cases.iter().collect();
    assert_all(&all, run_assemble);
}

/// 30 = 23 direct assembler cases (here) + 7 `serviceCsv` cases (Task 6, with the service).
#[test]
fn csv_family_has_the_exact_case_counts() {
    let cases = cases(CSV_CASES);
    assert_eq!(cases.len(), 30);
    let c = counts(&cases);
    assert_eq!(c.get("csv"), Some(&23));
    assert_eq!(c.get("serviceCsv"), Some(&7));
    assert_eq!(c.len(), 2);
}

#[test]
fn every_direct_csv_case_matches_java() {
    let cases = cases(CSV_CASES);
    let direct: Vec<&Value> = cases.iter().filter(|c| fn_of(c) == "csv").collect();
    assert_eq!(direct.len(), 23);
    assert_all(&direct, run_csv);
}

// ---------- summary-response.json ----------

fn row(day: &str, category: &str, model: &str, speed: Option<&str>, t: [i64; 5]) -> AggRow {
    AggRow {
        bucket: bucket(&format!("{day}T00:00:00")),
        category: category.to_string(),
        model: model.to_string(),
        speed: speed.map(str::to_string),
        over: vec![],
        tokens: Tokens {
            input: t[0],
            output: t[1],
            cache_write5m: t[2],
            cache_write1h: t[3],
            cache_read: t[4],
        },
    }
}

fn at(s: &str) -> DateTime<chrono::FixedOffset> {
    DateTime::parse_from_rfc3339(s).expect("instant")
}

fn money(v: &Dec) -> Dec {
    v.set_scale_half_up(4)
}

/// The inputs of the Java `UsageRsContractTest.summaryExample` (fixed clock 2026-11-15 12:00
/// Seoul, month period, fee 200.00 from 2026-11-01, one collector), put through the Rust pieces
/// the way `UsageSummaryService.summary` combines them.
#[test]
fn summary_response_serializes_like_java() {
    let book = PriceBook::from_contract();
    let thresholds = book.thresholds();
    let now = at("2026-11-15T03:00:00Z");
    let count_from = NaiveDate::from_ymd_opt(2026, 10, 1).expect("date");
    let date = NaiveDate::from_ymd_opt(2026, 11, 15).expect("date");
    let p = Period::containing(Unit::Month, date);
    let in_progress = p.in_progress(now);
    let window = p.elapsed_window(count_from, now);
    let fees = vec![FeeEntry {
        effective_from: NaiveDate::from_ymd_opt(2026, 11, 1).expect("date"),
        monthly_fee: Dec::parse("200.00").expect("fee"),
    }];

    let current = vec![
        row(
            "2026-11-02",
            "SYMPHONY",
            "claude-opus-5-5",
            None,
            [1_200_000, 300_000, 400_000, 0, 5_000_000],
        ),
        row(
            "2026-11-02",
            "DIRECT",
            "claude-sonnet-5-5-20261001",
            Some("standard"),
            [800_000, 150_000, 0, 100_000, 2_500_000],
        ),
        row(
            "2026-11-03",
            "DIRECT",
            "claude-opus-5-5",
            Some("fast"),
            [50_000, 20_000, 0, 0, 100_000],
        ),
        row(
            "2026-11-03",
            "SYMPHONY",
            "claude-mystery-9",
            None,
            [7_000, 3_000, 0, 0, 0],
        ),
        row(
            "2026-11-10",
            "DIRECT",
            "claude-sonnet-5-5",
            None,
            [90_000, 40_000, 0, 0, 300_000],
        ),
    ];
    let previous = vec![row(
        "2026-10-05",
        "SYMPHONY",
        "claude-haiku-4-5",
        None,
        [500_000, 100_000, 0, 0, 1_000_000],
    )];

    let cur = assemble(&current, &book, &thresholds).expect("assemble");
    let share = between(&fees, &window);
    let full_share = between(&fees, &p.full_window(count_from));
    let prev_window = p.previous_comparable(count_from, now);
    let prev = assemble(&previous, &book, &thresholds).expect("assemble");
    let prev_share = between(&fees, &prev_window);

    let res = SummaryResponse {
        period: Unit::Month.wire().to_string(),
        date,
        start: p.start_at(),
        end: p.end_at(),
        count_from,
        in_progress,
        tokens: cur.tokens,
        cost: money(&cur.cost),
        by_category: cur.by_category.clone(),
        by_model: cur.by_model.clone(),
        fee_configured: share.any_fee,
        fee_missing: share.missing_days,
        fee_share: money(&share.share),
        full_period_fee_share: money(&full_share.share),
        ratio: ratio(&cur.cost, &share),
        previous: PreviousUsage {
            start: p.previous().start_at(),
            until: prev_window.to,
            cost: money(&prev.cost),
            fee_share: money(&prev_share.share),
            ratio: ratio(&prev.cost, &prev_share),
        },
        series: series(&p, &cur.cost_by_bucket),
        coverage: Coverage {
            collectors: vec![CollectorStatus {
                machine: "test-pc".to_string(),
                last_reported_at: Some(at("2026-11-15T02:55:00Z")),
                last_event_at: Some(at("2026-11-15T02:50:30Z")),
                unreadable_lines: 3,
            }],
            earliest_event_at: Some(at("2026-10-05T00:30:00Z")),
            unpriced_models: cur.unpriced.clone(),
        },
    };
    let text = serde_json::to_string_pretty(&res).expect("serializes") + "\n";
    assert_eq!(text, SUMMARY_RESPONSE);
}

/// Nulls are written, not omitted (Jackson): a collector without events, no earliest event, an
/// unpriced model and a null ratio.
#[test]
fn summary_nulls_are_written() {
    let coverage = Coverage {
        collectors: vec![CollectorStatus {
            machine: "pc".to_string(),
            last_reported_at: Some(at("2026-11-15T02:55:00Z")),
            last_event_at: None,
            unreadable_lines: 0,
        }],
        earliest_event_at: None,
        unpriced_models: vec![],
    };
    let text = serde_json::to_string(&coverage).expect("serializes");
    assert_eq!(
        text,
        r#"{"collectors":[{"machine":"pc","lastReportedAt":"2026-11-15T11:55:00+09:00","lastEventAt":null,"unreadableLines":0}],"earliestEventAt":null,"unpricedModels":[]}"#
    );
    let prev = PreviousUsage {
        start: at("2026-10-01T00:00:00+09:00"),
        until: at("2026-10-15T12:00:00+09:00"),
        cost: Dec::parse("1.1000").expect("d"),
        fee_share: Dec::parse("0.0000").expect("d"),
        ratio: None,
    };
    assert_eq!(
        serde_json::to_string(&prev).expect("serializes"),
        r#"{"start":"2026-10-01T00:00:00+09:00","until":"2026-10-15T12:00:00+09:00","cost":1.1000,"feeShare":0.0000,"ratio":null}"#
    );
}
