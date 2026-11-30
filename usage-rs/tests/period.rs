//! Replays every case of `contract/cases/period.json` (generated from the Java `UsagePeriod` and
//! `UsagePeriodUnit`). Instants are compared as formatted text, so a wrong offset or a padded
//! fraction fails even when the instant is right.

use chrono::{DateTime, FixedOffset, NaiveDate};
use netis_usage_rs::period::{self, BadRequest, Period, Unit, Window, format_date, format_instant};
use serde_json::{Value, json};
use std::collections::BTreeMap;

const PERIOD_CASES: &str = include_str!("../contract/cases/period.json");

/// Exact counts per function (Task 2 report); the total is 87.
const EXPECTED_COUNTS: &[(&str, usize)] = &[
    ("containing", 18),
    ("inProgress", 10),
    ("fullWindow", 11),
    ("elapsedWindow", 10),
    ("previousComparable", 16),
    ("parseUnit", 9),
    ("parseDate", 13),
];

fn cases() -> Vec<Value> {
    serde_json::from_str(PERIOD_CASES).expect("period.json parses")
}

fn str_of<'a>(v: &'a Value, key: &str) -> &'a str {
    v[key]
        .as_str()
        .unwrap_or_else(|| panic!("missing string {key} in {v}"))
}

fn date(v: &Value, key: &str) -> NaiveDate {
    NaiveDate::parse_from_str(str_of(v, key), "%Y-%m-%d").expect("case date")
}

fn instant(v: &Value, key: &str) -> DateTime<FixedOffset> {
    DateTime::parse_from_rfc3339(str_of(v, key)).expect("case instant")
}

fn unit(v: &Value) -> Unit {
    Unit::parse(Some(str_of(v, "unit"))).expect("case unit")
}

fn period_of(input: &Value) -> Period {
    Period::containing(unit(input), date(input, "date"))
}

fn window_json(w: &Window) -> Value {
    json!({"from": format_instant(&w.from), "to": format_instant(&w.to), "empty": w.is_empty()})
}

fn period_json(p: &Period) -> Value {
    json!({
        "start": format_date(p.start),
        "endExclusive": format_date(p.end_exclusive),
        "startAt": format_instant(&p.start_at()),
        "endAt": format_instant(&p.end_at()),
    })
}

fn error_json(e: &BadRequest) -> Value {
    json!({"error": {"status": e.status, "message": e.message}})
}

fn run(input: &Value) -> Value {
    match str_of(input, "fn") {
        "containing" => {
            let p = period_of(input);
            let mut out = period_json(&p);
            let buckets: Vec<String> = p.buckets().iter().map(format_instant).collect();
            out["previous"] = period_json(&p.previous());
            out["bucketCount"] = json!(buckets.len());
            out["buckets"] = json!(buckets);
            out
        }
        "inProgress" => json!(period_of(input).in_progress(instant(input, "now"))),
        "fullWindow" => window_json(&period_of(input).full_window(date(input, "countFrom"))),
        "elapsedWindow" => window_json(
            &period_of(input).elapsed_window(date(input, "countFrom"), instant(input, "now")),
        ),
        "previousComparable" => window_json(
            &period_of(input).previous_comparable(date(input, "countFrom"), instant(input, "now")),
        ),
        "parseUnit" => match Unit::parse(input["raw"].as_str()) {
            Ok(u) => json!({"wire": u.wire(), "bucketUnit": u.bucket_unit()}),
            Err(e) => error_json(&e),
        },
        "parseDate" => match period::parse_date(input["raw"].as_str(), instant(input, "now")) {
            Ok(d) => json!(format_date(d)),
            Err(e) => error_json(&e),
        },
        other => panic!("unknown fn {other}"),
    }
}

#[test]
fn period_family_has_the_exact_case_counts() {
    let cases = cases();
    assert_eq!(cases.len(), 87);
    let mut counts: BTreeMap<String, usize> = BTreeMap::new();
    for c in &cases {
        *counts
            .entry(str_of(&c["input"], "fn").to_string())
            .or_default() += 1;
    }
    let expected: BTreeMap<String, usize> = EXPECTED_COUNTS
        .iter()
        .map(|(k, n)| (k.to_string(), *n))
        .collect();
    assert_eq!(counts, expected);
}

#[test]
fn every_period_case_matches_java() {
    let mut failures = Vec::new();
    let cases = cases();
    for c in &cases {
        let actual = run(&c["input"]);
        // containing cases carry the keys in a different order; Value equality ignores order.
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

#[test]
fn bad_request_is_status_400() {
    let e = Unit::parse(Some("year")).unwrap_err();
    assert_eq!(e.status, 400);
    let now = DateTime::parse_from_rfc3339("2026-11-15T12:00:00+09:00").unwrap();
    let e = period::parse_date(Some("x"), now).unwrap_err();
    assert_eq!(e.status, 400);
}

/// Java `LocalDate.parse` (strict ISO) beyond what the cases pin: a year with more than four
/// digits needs a `+`, four digits must not have one, `-0000` is refused, the raw (untrimmed)
/// text goes into the message, and only Java whitespace counts as blank.
#[test]
fn parse_date_follows_java_strict_iso() {
    let now = DateTime::parse_from_rfc3339("2026-11-15T12:00:00+09:00").unwrap();
    let ok = |raw: &str| period::parse_date(Some(raw), now).map(format_date);
    assert_eq!(ok("+12026-01-05").unwrap(), "+12026-01-05");
    assert_eq!(ok("-0001-01-05").unwrap(), "-0001-01-05");
    assert_eq!(ok("0000-01-05").unwrap(), "0000-01-05");
    for bad in [
        "+2026-01-05",
        "12026-01-05",
        "-0000-01-05",
        "2026-01-5",
        "2026-001-05",
        "2026-01-05x",
        "2026-01-05T00:00",
        "２０２６-01-05",
        "2026-00-10",
        "2026-04-31",
    ] {
        let e = ok(bad).unwrap_err();
        assert_eq!(e.message, format!("날짜 형식이 틀렸습니다: {bad}"), "{bad}");
    }
    // trim strips chars <= U+0020 only; U+2003 stays and fails the parse
    let e = ok("\u{2003}2026-01-05").unwrap_err();
    assert_eq!(e.message, "날짜 형식이 틀렸습니다: \u{2003}2026-01-05");
    assert_eq!(ok("\t2026-01-05\n").unwrap(), "2026-01-05");
    // blank by Character.isWhitespace (U+2003 yes, NBSP no)
    assert_eq!(ok("\u{2003} ").unwrap(), "2026-11-15");
    assert!(ok("\u{00A0}").is_err());
}

#[test]
fn instants_print_like_java_iso_offset_date_time() {
    let t = |s: &str| format_instant(&DateTime::parse_from_rfc3339(s).unwrap());
    assert_eq!(t("2026-11-15T03:00:00Z"), "2026-11-15T12:00:00+09:00");
    assert_eq!(
        t("2026-11-15T12:00:00.5+09:00"),
        "2026-11-15T12:00:00.5+09:00"
    );
    assert_eq!(
        t("2026-11-15T12:00:00.120+09:00"),
        "2026-11-15T12:00:00.12+09:00"
    );
    assert_eq!(
        t("2026-11-15T12:00:00.000000001+09:00"),
        "2026-11-15T12:00:00.000000001+09:00"
    );
}
