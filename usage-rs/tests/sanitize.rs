//! Replays every case of `contract/cases/sanitize.json` (Java `ClaudeCodeUsageSanitizer`: the
//! event sanitizer and `machine`) and guards the ingest bodies against `ingest-request.json` /
//! `ingest-response.json` and the worker's real wire body `ingest-request-wire.json` (Java
//! `UsageRsContractTest`), and pins `occurredAt` reading against Jackson 2.18.2.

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
const INGEST_REQUEST_WIRE: &str = include_str!("../contract/ingest-request-wire.json");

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

    // A value Jackson cannot read is a whole-request error (HttpMessageNotReadable): a string that
    // is neither an ISO offset date-time nor an epoch number, or a non-number token. Epoch numbers
    // are what the worker really sends; see `occurred_at_reads_like_jackson`.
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
    // refused by ISO_OFFSET_DATE_TIME itself. `+0900` is refused only here: Jackson inserts the
    // colon before parsing, so as an `occurredAt` string it is accepted (occurred_at_reads_like_jackson).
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

/// The worker's real body: `RestClient.builder()`'s `MappingJackson2HttpMessageConverter` writes
/// `occurredAt` as epoch seconds with nine fraction digits. Read byte for byte, then sanitized.
#[test]
fn ingest_request_wire_reads_like_java() {
    assert!(INGEST_REQUEST_WIRE.contains(r#""occurredAt":1796000523.456000000"#));
    let req: IngestRequest =
        serde_json::from_slice(INGEST_REQUEST_WIRE.as_bytes()).expect("wire parses");
    assert_eq!(req.machine.as_deref(), Some("test-pc"));
    assert_eq!(req.unreadable_lines, Some(0));
    let events = req.events.clone().expect("events");
    assert_eq!(events.len(), 3);
    assert!(events.iter().all(Option::is_some));

    let s = sanitize(req.events);
    assert_eq!(s.skipped, 0);
    let at = |e: &Event| format_offset_date_time(&e.occurred_at);
    let tokens = |e: &Event| {
        [
            e.input_tokens,
            e.output_tokens,
            e.cache_write5m_tokens,
            e.cache_write1h_tokens,
            e.cache_read_tokens,
        ]
    };
    let texts = |e: &Event| {
        (
            e.speed.clone(),
            e.service_tier.clone(),
            e.entrypoint.clone(),
            e.session_id.clone(),
        )
    };
    let some = |s: &str| Some(s.to_string());
    let [a, b, c] = &s.events[..] else {
        panic!("three events: {:?}", s.events)
    };
    assert_eq!(a.event_key, "msg_01abc:req_01xyz");
    assert_eq!(at(a), "2026-11-30T01:02:03.456Z");
    assert_eq!(a.occurred_at.timestamp(), 1_796_000_523);
    assert_eq!(a.occurred_at.timestamp_subsec_nanos(), 456_000_000);
    assert_eq!(
        (a.category.as_str(), a.model.as_str()),
        ("SYMPHONY", "claude-opus-5-5")
    );
    assert_eq!(
        texts(a),
        (
            some("fast"),
            some("standard"),
            some("cli"),
            some("0f8e6c1a-2b3d-4e5f-8a9b-0c1d2e3f4a5b")
        )
    );
    assert!(a.sidechain);
    assert_eq!(
        tokens(a),
        [9_007_199_254_740_993, 3_000_000_000, 1_234_567, 0, i64::MAX]
    );

    assert_eq!(b.event_key, "msg_02abc");
    assert_eq!(at(b), "2026-11-30T01:05:00Z");
    assert_eq!(b.occurred_at.timestamp(), 1_796_000_700);
    assert_eq!(b.occurred_at.timestamp_subsec_nanos(), 0);
    assert_eq!(
        (b.category.as_str(), b.model.as_str()),
        ("DIRECT", "unknown")
    );
    assert_eq!(texts(b), (None, None, None, None));
    assert!(!b.sidechain);
    assert_eq!(tokens(b), [0; 5]);

    assert_eq!(c.event_key, "msg_03abc:req_03xyz");
    assert_eq!(at(c), "2026-11-30T23:59:59.001Z");
    assert_eq!(c.occurred_at.timestamp(), 1_796_083_199);
    assert_eq!(c.occurred_at.timestamp_subsec_nanos(), 1_000_000);
    assert_eq!(
        (c.category.as_str(), c.model.as_str()),
        ("DIRECT", "claude-sonnet-5-5")
    );
    assert_eq!(
        texts(c),
        (None, some("priority"), some("sdk-ts"), some("session-3"))
    );
    assert!(!c.sidechain);
    assert_eq!(tokens(c), [12, 345, 0, 6_789, 10]);

    assert_eq!(s.last_event_at, Some(c.occurred_at));
}

/// What Jackson 2.18.2 (`InstantDeserializer.OFFSET_DATE_TIME` under the API's Spring Boot
/// mapper) does with each `occurredAt` value. Every row was run through that mapper in `jshell`
/// with the project's Gradle-cache jars. `At(instant)` = accepted (Java's UTC result), `Null` =
/// null, `Fail` = the whole request fails.
#[test]
fn occurred_at_reads_like_jackson() {
    enum J {
        At(&'static str),
        Null,
        Fail,
    }
    use J::{At, Fail, Null};
    let table: &[(&str, J)] = &[
        // numbers: epoch seconds (integer = whole seconds; decimal via DecimalUtils, truncated)
        ("1796000523", At("2026-11-30T01:02:03Z")),
        ("1796000523.456000000", At("2026-11-30T01:02:03.456Z")),
        (
            "1796000523.4567891239",
            At("2026-11-30T01:02:03.456789123Z"),
        ),
        (
            "1796000523.1234567899",
            At("2026-11-30T01:02:03.123456789Z"),
        ),
        ("1.0000000001", At("1970-01-01T00:00:01Z")),
        ("0.000000001", At("1970-01-01T00:00:00.000000001Z")),
        ("0", At("1970-01-01T00:00Z")),
        ("-0", At("1970-01-01T00:00Z")),
        ("-0.0", At("1970-01-01T00:00Z")),
        ("-1", At("1969-12-31T23:59:59Z")),
        // Jackson's Math.abs on the nanos of negative seconds: -1.5 reads as -0.5
        ("-1.5", At("1969-12-31T23:59:59.500Z")),
        ("-1.25", At("1969-12-31T23:59:59.250Z")),
        ("-2.5", At("1969-12-31T23:59:58.500Z")),
        ("-0.5", At("1969-12-31T23:59:59.500Z")),
        ("-0.000000001", At("1969-12-31T23:59:59.999999999Z")),
        ("-1.000000001", At("1969-12-31T23:59:59.000000001Z")),
        ("-1.0000000019", At("1969-12-31T23:59:59.000000001Z")),
        ("1.7960005234E9", At("2026-11-30T01:02:03.400Z")),
        ("1E3", At("1970-01-01T00:16:40Z")),
        ("0.5E1", At("1970-01-01T00:00:05Z")),
        ("1e-3", At("1970-01-01T00:00:00.001Z")),
        ("1e-10", At("1970-01-01T00:00Z")),
        ("-1e-10", At("1970-01-01T00:00Z")),
        ("1E-64", At("1970-01-01T00:00Z")),
        ("1E-70", At("1970-01-01T00:00Z")),
        ("1E64", At("1970-01-01T00:00Z")),
        ("1E70", At("1970-01-01T00:00Z")),
        // longValue keeps the low 64 bits: 2^64 + 0.5 reads as 0.5
        ("18446744073709551616.5", At("1970-01-01T00:00:00.500Z")),
        ("17960005234567890123", Fail),
        ("9223372036854775807", Fail),
        ("31556889864403199", Fail),
        ("31556889864403200", Fail),
        ("1E19", Fail),
        ("1E20", Fail),
        ("-1E20", Fail),
        ("1E63", Fail),
        ("9.2233720368547758075E18", Fail),
        // strings of digits with at most one point are epoch seconds too
        (r#""1796000523""#, At("2026-11-30T01:02:03Z")),
        (r#""1796000523.5""#, At("2026-11-30T01:02:03.500Z")),
        (
            r#""1796000523.1234567899""#,
            At("2026-11-30T01:02:03.123456789Z"),
        ),
        (r#"" 1796000523 ""#, At("2026-11-30T01:02:03Z")),
        (r#""1796000523.""#, At("2026-11-30T01:02:03Z")),
        (r#"".5""#, At("1970-01-01T00:00:00.500Z")),
        (r#""5""#, At("1970-01-01T00:00:05Z")),
        (r#""007""#, At("1970-01-01T00:00:07Z")),
        (r#""00.5""#, At("1970-01-01T00:00:00.500Z")),
        (r#""1.0000000001""#, At("1970-01-01T00:00:01Z")),
        (r#""-1""#, Fail),
        (r#""-1.5""#, Fail),
        (r#""+5""#, Fail),
        (r#""1E3""#, Fail),
        (r#""1.2.3""#, Fail),
        (r#"".""#, Fail),
        (r#""99999999999999999999""#, Fail),
        (r#""99999999999999999999.5""#, Fail),
        // empty and blank strings are null (the sanitizer then skips the event)
        (r#""""#, Null),
        (r#""   ""#, Null),
        ("null", Null),
        // ISO strings: trimmed, colon inserted into a trailing ±HHMM, then ISO_OFFSET_DATE_TIME
        (r#""2026-11-15T01:02:03+0900""#, At("2026-11-14T16:02:03Z")),
        (r#""2026-11-15T01:02:03-0530""#, At("2026-11-15T06:32:03Z")),
        (r#""2026-11-15T01:02:03+0930""#, At("2026-11-14T15:32:03Z")),
        (
            r#""2026-11-15T01:02:03.5+0900""#,
            At("2026-11-14T16:02:03.500Z"),
        ),
        (r#""2026-11-15T01:02+0900""#, At("2026-11-14T16:02Z")),
        (r#""2026-11-15T01:02:03.+0900""#, At("2026-11-14T16:02:03Z")),
        (r#""2026-11-15T01:02:03+09""#, At("2026-11-14T16:02:03Z")),
        (r#""2026-11-15T01:02:03.Z""#, At("2026-11-15T01:02:03Z")),
        (
            r#""2026-11-15T01:02:03+09:00:30""#,
            At("2026-11-14T16:01:33Z"),
        ),
        (r#"" 2026-11-15T01:02:03Z ""#, At("2026-11-15T01:02:03Z")),
        (r#""2026-11-15T01:02:03+00:00""#, At("2026-11-15T01:02:03Z")),
        (r#""2026-11-15T01:02:03+0000""#, At("2026-11-15T01:02:03Z")),
        (r#""2026-11-15T01:02:03+00""#, At("2026-11-15T01:02:03Z")),
        (r#""2026-11-15T01:02:03-00""#, At("2026-11-15T01:02:03Z")),
        (r#""2026-11-15T01:02:03-00:00""#, At("2026-11-15T01:02:03Z")),
        (r#""2026-11-15T01:02Z""#, At("2026-11-15T01:02Z")),
        (r#""2026-11-15t01:02:03z""#, At("2026-11-15T01:02:03Z")),
        (r#""+12026-11-15T01:02:03Z""#, At("+12026-11-15T01:02:03Z")),
        (r#""2026-11-15T01:02:03+090030""#, Fail),
        (r#""2026-11-15T01:02:03""#, Fail),
        (r#""2026-11-15T01:02:03+9:00""#, Fail),
        (r#""2026-11-15T01:02:03+1900""#, Fail),
        (r#""2026-11-15T01:02:03+09:3""#, Fail),
        (r#""2026-11-15T01:02:03+093""#, Fail),
        (r#""2026-11-15T01:02:03+0900Z""#, Fail),
        (r#""2026-11-15T01:02:03Z+0900""#, Fail),
        (r#""20261115T010203Z""#, Fail),
        (r#""2026-11-15T01:02:03.1234567890Z""#, Fail),
        (r#""2026-11-15T01:02:03 Z""#, Fail),
        ("true", Fail),
        ("[]", Fail),
        ("{}", Fail),
    ];
    let mut failures = Vec::new();
    for (value, want) in table {
        let body = format!(r#"{{"events":[{{"occurredAt":{value}}}]}}"#);
        let got = serde_json::from_str::<IngestRequest>(&body).map(|r| {
            r.events.expect("events")[0]
                .as_ref()
                .expect("event")
                .occurred_at
        });
        let ok = match (want, &got) {
            (At(java), Ok(Some(t))) => parse_offset_date_time(java).expect("java instant") == *t,
            (Null, Ok(None)) | (Fail, Err(_)) => true,
            _ => false,
        };
        if !ok {
            failures.push(format!("{value}: got {got:?}"));
        }
    }
    assert!(
        failures.is_empty(),
        "differ from Jackson:\n{}",
        failures.join("\n")
    );
}
