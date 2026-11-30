//! Replays every case of `contract/cases/sanitize.json` (Java `ClaudeCodeUsageSanitizer`: the
//! event sanitizer and `machine`) and guards the ingest bodies against `ingest-request.json` /
//! `ingest-response.json` (Java `UsageRsContractTest`).

mod common;

use common::{assert_all, cases, counts, fn_of};
use netis_usage_rs::dto::{
    Event, IngestRequest, IngestResponse, RawEvent, format_offset_date_time, parse_offset_date_time,
};
use netis_usage_rs::sanitize::{machine, sanitize};
use serde_json::{Value, json};

const SANITIZE_CASES: &str = include_str!("../contract/cases/sanitize.json");
const INGEST_REQUEST: &str = include_str!("../contract/ingest-request.json");
const INGEST_RESPONSE: &str = include_str!("../contract/ingest-response.json");

fn event_json(e: &Event) -> Value {
    json!({
        "eventKey": e.event_key,
        "occurredAt": format_offset_date_time(&e.occurred_at),
        "category": e.category,
        "model": e.model,
        "speed": e.speed,
        "serviceTier": e.service_tier,
        "entrypoint": e.entrypoint,
        "sessionId": e.session_id,
        "sidechain": e.sidechain,
        "inputTokens": e.input_tokens,
        "outputTokens": e.output_tokens,
        "cacheWrite5mTokens": e.cache_write5m_tokens,
        "cacheWrite1hTokens": e.cache_write1h_tokens,
        "cacheReadTokens": e.cache_read_tokens,
    })
}

fn run(input: &Value) -> Value {
    match input["fn"].as_str().expect("fn") {
        "sanitize" => {
            let raw: Option<Vec<Option<RawEvent>>> =
                serde_json::from_value(input["events"].clone()).expect("case events");
            let s = sanitize(raw);
            json!({
                "events": s.events.iter().map(event_json).collect::<Vec<_>>(),
                "skipped": s.skipped,
                "lastEventAt": s.last_event_at.as_ref().map(format_offset_date_time),
            })
        }
        "machine" => json!(machine(input["raw"].as_str())),
        other => panic!("unknown fn {other}"),
    }
}

#[test]
fn sanitize_family_has_the_exact_case_counts() {
    let cases = cases(SANITIZE_CASES);
    assert_eq!(cases.len(), 54);
    let c = counts(&cases);
    assert_eq!(c.get("sanitize"), Some(&49));
    assert_eq!(c.get("machine"), Some(&5));
    assert_eq!(c.len(), 2);
}

#[test]
fn every_sanitize_case_matches_java() {
    let cases = cases(SANITIZE_CASES);
    let all: Vec<&Value> = cases.iter().filter(|c| fn_of(c) == "sanitize").collect();
    assert_eq!(all.len(), 49);
    assert_all(&all, run);
}

#[test]
fn every_machine_case_matches_java() {
    let cases = cases(SANITIZE_CASES);
    let all: Vec<&Value> = cases.iter().filter(|c| fn_of(c) == "machine").collect();
    assert_eq!(all.len(), 5);
    assert_all(&all, run);
}

#[test]
fn ingest_request_golden_reads_like_java() {
    let req: IngestRequest = serde_json::from_str(INGEST_REQUEST).expect("golden parses");
    assert_eq!(req.machine.as_deref(), Some("test-pc"));
    assert_eq!(req.unreadable_lines, Some(2));
    let events = req.events.expect("events");
    assert_eq!(events.len(), 2);
    let full = events[0].as_ref().expect("first event");
    assert_eq!(full.event_key.as_deref(), Some("msg_01:req_01"));
    assert_eq!(
        full.occurred_at,
        parse_offset_date_time("2026-11-15T01:02:03Z")
    );
    assert_eq!(full.category.as_deref(), Some("SYMPHONY"));
    assert_eq!(full.model.as_deref(), Some("claude-opus-5-5"));
    assert_eq!(full.speed.as_deref(), Some("fast"));
    assert_eq!(full.service_tier.as_deref(), Some("standard"));
    assert_eq!(full.entrypoint.as_deref(), Some("cli"));
    assert_eq!(full.session_id.as_deref(), Some("session-0001"));
    assert_eq!(full.sidechain, Some(false));
    assert_eq!(
        (
            full.input_tokens,
            full.output_tokens,
            full.cache_write5m_tokens,
            full.cache_write1h_tokens,
            full.cache_read_tokens
        ),
        (1200, 340, 5000, 0, 9000)
    );
    let minimal = events[1].as_ref().expect("second event");
    assert_eq!(minimal.speed, None);
    assert_eq!(minimal.service_tier, None);
    assert_eq!(minimal.entrypoint, None);
    assert_eq!(minimal.session_id, None);
    assert_eq!(minimal.sidechain, None);
    assert_eq!(minimal.output_tokens, 20);
}

#[test]
fn ingest_response_serializes_like_java() {
    let res = IngestResponse {
        received: 4,
        inserted: 2,
        updated: 1,
        skipped: 1,
    };
    let text = serde_json::to_string_pretty(&res).expect("serializes") + "\n";
    assert_eq!(text, INGEST_RESPONSE);
}

/// Jackson with Spring's defaults: unknown fields ignored, missing fields and explicit nulls
/// accepted (a Java `long` reads null/missing as 0); a null element stays for the sanitizer.
#[test]
fn ingest_request_accepts_unknown_fields_and_nulls() {
    let body = r#"{
        "machine": "pc", "extra": {"nested": [1, 2]}, "unreadableLines": null,
        "events": [
            null,
            {"eventKey": "k", "occurredAt": "2026-11-15T10:00+09:00", "category": "DIRECT",
             "inputTokens": null, "outputTokens": 7, "somethingNew": true, "model": null},
            {}
        ]
    }"#;
    let req: IngestRequest = serde_json::from_str(body).expect("tolerant parse");
    assert_eq!(req.machine.as_deref(), Some("pc"));
    assert_eq!(req.unreadable_lines, None);
    let events = req.events.clone().expect("events");
    assert_eq!(events.len(), 3);
    assert!(events[0].is_none());
    let e = events[1].as_ref().expect("event");
    assert_eq!(e.input_tokens, 0);
    assert_eq!(e.output_tokens, 7);
    assert_eq!(e.cache_read_tokens, 0);
    assert_eq!(e.model, None);
    assert_eq!(
        e.occurred_at
            .map(|t| format_offset_date_time(&t))
            .as_deref(),
        Some("2026-11-15T10:00:00+09:00")
    );
    assert_eq!(events[2], Some(RawEvent::default()));

    let s = sanitize(req.events);
    assert_eq!(s.skipped, 2);
    assert_eq!(s.events.len(), 1);
    assert_eq!(s.events[0].model, "unknown");

    let empty: IngestRequest = serde_json::from_str("{}").expect("empty object");
    assert_eq!(empty, IngestRequest::default());
    let nulls: IngestRequest =
        serde_json::from_str(r#"{"machine":null,"events":null}"#).expect("nulls");
    assert_eq!(nulls, IngestRequest::default());

    // A malformed value is a whole-request error, as in Jackson (HttpMessageNotReadable).
    let bad_time = r#"{"events":[{"occurredAt":"yesterday"}]}"#;
    assert!(serde_json::from_str::<IngestRequest>(bad_time).is_err());
    let bad_tokens = r#"{"events":[{"inputTokens":"x"}]}"#;
    assert!(serde_json::from_str::<IngestRequest>(bad_tokens).is_err());
}

#[test]
fn offset_date_times_parse_and_print_like_java() {
    let round = |s: &str| parse_offset_date_time(s).map(|t| format_offset_date_time(&t));
    let same = |s: &str| assert_eq!(round(s).as_deref(), Some(s), "{s}");
    same("2026-11-15T01:02:03Z");
    same("2026-11-15T01:02:03.000000001-05:30");
    same("2026-11-15T01:02:03+09:00:30");
    assert_eq!(
        round("2026-11-15t01:02:03z").as_deref(),
        Some("2026-11-15T01:02:03Z")
    );
    assert_eq!(
        round("2026-11-15T01:02Z").as_deref(),
        Some("2026-11-15T01:02:00Z")
    );
    assert_eq!(
        round("2026-11-15T01:02:03.120+09:00").as_deref(),
        Some("2026-11-15T01:02:03.12+09:00")
    );
    assert_eq!(
        round("2026-11-15T01:02:03+00:00").as_deref(),
        Some("2026-11-15T01:02:03Z")
    );
    assert_eq!(
        round("2026-11-15T01:02:03-00:00").as_deref(),
        Some("2026-11-15T01:02:03Z")
    );
    // accepted by JDK 21 OffsetDateTime.parse: a bare point, an hour-only offset, ±18:00
    assert_eq!(
        round("2026-11-15T01:02:03.Z").as_deref(),
        Some("2026-11-15T01:02:03Z")
    );
    assert_eq!(
        round("2026-11-15T01:02:03+09").as_deref(),
        Some("2026-11-15T01:02:03+09:00")
    );
    same("2026-11-15T01:02:03+18:00");
    // refused by JDK 21 OffsetDateTime.parse
    for bad in [
        "2026-11-15T01:02:03",
        "2026-11-15 01:02:03Z",
        "2026-11-15T01:02:03.1234567890Z",
        "2026-11-15T01:02:03+0900",
        "2026-11-15T01:02:03+19:00",
        "2026-02-30T01:02:03Z",
        "2026-11-15T24:00:00Z",
        "2026-11-15T01:02:03Zx",
    ] {
        assert_eq!(round(bad), None, "{bad}");
    }
}
