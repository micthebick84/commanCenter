//! The real router on 127.0.0.1:0 against a throwaway database (feature `db-tests`, see
//! `scripts/test-db.sh`) and an in-process fake auth server. Each test has its own database,
//! its own JWKS server and its own service.
#![cfg(feature = "db-tests")]

mod common;

use base64::Engine;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use chrono::{DateTime, NaiveDate, Utc};
use common::pg::TestDb;
use http_body_util::{BodyExt, Full};
use hyper::body::Bytes;
use hyper_util::client::legacy::Client;
use hyper_util::client::legacy::connect::HttpConnector;
use hyper_util::rt::TokioExecutor;
use netis_usage_rs::auth::JwtVerifier;
use netis_usage_rs::config::Secret;
use netis_usage_rs::contract::PriceBook;
use netis_usage_rs::fake_auth::{self, FakeKey, JwksServer, claims, jwks, now_secs};
use netis_usage_rs::http::{self, AppState, INGEST_BODY_LIMIT};
use netis_usage_rs::summary;
use rsa::RsaPrivateKey;
use serde_json::{Value, json};
use sqlx::{Executor, Row};
use std::io::{BufRead, BufReader};
use std::sync::Arc;
use std::sync::OnceLock;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::time::{Duration, Instant};
use tokio::net::TcpListener;
use tokio::sync::oneshot;
use tokio::task::JoinHandle;

const ISSUER: &str = "https://auth.example.test";
const WORKER_KEY: &str = "fake-worker-key-123";
const WIRE: &[u8] = include_bytes!("../contract/ingest-request-wire.json");

fn rsa_key() -> &'static RsaPrivateKey {
    static KEY: OnceLock<RsaPrivateKey> = OnceLock::new();
    KEY.get_or_init(fake_auth::generate_key)
}

fn count_from() -> NaiveDate {
    NaiveDate::from_ymd_opt(2026, 10, 1).unwrap()
}

struct Svc {
    base: String,
    tdb: TestDb,
    jwks: JwksServer,
    key: FakeKey,
    stop: Option<oneshot::Sender<()>>,
    task: Option<JoinHandle<std::io::Result<()>>>,
}

async fn jwks_server(body: String) -> (JwksServer, String) {
    let server = JwksServer::new(body);
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let url = format!(
        "http://127.0.0.1:{}/oauth2/jwks",
        listener.local_addr().unwrap().port()
    );
    let s = server.clone();
    tokio::spawn(async move { s.serve(listener, std::future::pending()).await });
    (server, url)
}

/// Accepts connections and never answers.
async fn silent_url() -> String {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let url = format!(
        "http://127.0.0.1:{}/oauth2/jwks",
        listener.local_addr().unwrap().port()
    );
    tokio::spawn(async move {
        let mut held = Vec::new();
        while let Ok((stream, _)) = listener.accept().await {
            held.push(stream);
        }
    });
    url
}

async fn start_with(verifier: impl FnOnce(&str) -> JwtVerifier) -> Svc {
    let tdb = TestDb::new().await;
    let key = FakeKey::new(rsa_key(), "test-key-1");
    let (jwks, url) = jwks_server(jwks(&[&key])).await;
    let state = AppState::new(
        tdb.db.clone(),
        PriceBook::from_contract(),
        count_from(),
        Secret::new(WORKER_KEY.to_string()),
        verifier(&url),
    );
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let base = format!("http://127.0.0.1:{}", listener.local_addr().unwrap().port());
    let (stop_tx, stop_rx) = oneshot::channel::<()>();
    let task = tokio::spawn(http::serve(
        listener,
        http::router(state),
        async move {
            let _ = stop_rx.await;
        },
        http::ServeLimits {
            grace: Duration::from_secs(30),
            ..http::ServeLimits::PRODUCTION
        },
    ));
    Svc {
        base,
        tdb,
        jwks,
        key,
        stop: Some(stop_tx),
        task: Some(task),
    }
}

async fn start() -> Svc {
    start_with(|url| JwtVerifier::new(url, ISSUER).unwrap()).await
}

struct Resp {
    status: u16,
    headers: hyper::HeaderMap,
    body: Vec<u8>,
}

impl Resp {
    fn text(&self) -> String {
        String::from_utf8(self.body.clone()).expect("utf-8 body")
    }
    fn json(&self) -> Value {
        serde_json::from_slice(&self.body).unwrap_or_else(|_| panic!("json body: {}", self.text()))
    }
}

async fn send(method: &str, url: &str, headers: &[(&str, &str)], body: Vec<u8>) -> Resp {
    // a client per call, so no idle connection outlives the request
    let client: Client<HttpConnector, Full<Bytes>> =
        Client::builder(TokioExecutor::new()).build_http();
    let mut b = hyper::Request::builder().method(method).uri(url);
    for (k, v) in headers {
        b = b.header(*k, *v);
    }
    let res = client
        .request(b.body(Full::new(Bytes::from(body))).unwrap())
        .await
        .expect("request");
    let status = res.status().as_u16();
    let headers = res.headers().clone();
    let body = res.into_body().collect().await.unwrap().to_bytes().to_vec();
    Resp {
        status,
        headers,
        body,
    }
}

impl Svc {
    fn url(&self, path: &str) -> String {
        format!("{}{path}", self.base)
    }

    fn admin_token(&self) -> String {
        self.key.sign(&claims(
            "admin",
            &["ROLE_ADMIN", "ROLE_USER"],
            ISSUER,
            now_secs(),
            600,
        ))
    }

    fn user_token(&self) -> String {
        self.key
            .sign(&claims("alice", &["ROLE_USER"], ISSUER, now_secs(), 600))
    }

    async fn get(&self, path: &str, token: Option<&str>) -> Resp {
        let auth = token.map(|t| format!("Bearer {t}"));
        let headers: Vec<(&str, &str)> = auth
            .as_deref()
            .map(|a| vec![("authorization", a)])
            .unwrap_or_default();
        send("GET", &self.url(path), &headers, Vec::new()).await
    }

    async fn post_fee(&self, token: &str, body: &str) -> Resp {
        let auth = format!("Bearer {token}");
        send(
            "POST",
            &self.url("/api/usage/subscription-fees"),
            &[
                ("authorization", &auth),
                ("content-type", "application/json"),
            ],
            body.as_bytes().to_vec(),
        )
        .await
    }

    async fn ingest(&self, key: Option<&str>, body: &[u8]) -> Resp {
        let mut headers = vec![("content-type", "application/json")];
        if let Some(k) = key {
            headers.push(("x-worker-api-key", k));
        }
        send(
            "POST",
            &self.url("/worker/usage/claude-code-events"),
            &headers,
            body.to_vec(),
        )
        .await
    }

    async fn count(&self, table: &str) -> i64 {
        sqlx::query_scalar::<_, i64>(&format!("SELECT count(*) FROM com.{table}"))
            .fetch_one(&self.tdb.sql)
            .await
            .unwrap()
    }

    async fn shutdown(&mut self) -> std::io::Result<()> {
        if let Some(stop) = self.stop.take() {
            let _ = stop.send(());
        }
        match self.task.take() {
            Some(t) => t.await.expect("server task"),
            None => Ok(()),
        }
    }
}

fn event(key: &str, at: &str, model: &str, category: &str, tokens: [i64; 5]) -> Value {
    json!({"eventKey": key, "occurredAt": at, "category": category, "model": model,
        "speed": null, "serviceTier": null, "entrypoint": "cli", "sessionId": "s-1",
        "sidechain": false, "inputTokens": tokens[0], "outputTokens": tokens[1],
        "cacheWrite5mTokens": tokens[2], "cacheWrite1hTokens": tokens[3], "cacheReadTokens": tokens[4]})
}

fn batch(machine: &str, events: Vec<Value>) -> Vec<u8> {
    serde_json::to_vec(&json!({"machine": machine, "unreadableLines": 0, "events": events}))
        .unwrap()
}

// ---------------------------------------------------------------- ingest

#[tokio::test]
async fn ingest_ok_counts() {
    let mut s = start().await;
    let body = batch(
        "test-pc",
        vec![
            event(
                "k1",
                "2026-11-02T10:00:00+09:00",
                "claude-opus-5-5",
                "DIRECT",
                [10, 1, 0, 0, 0],
            ),
            event(
                "k2",
                "2026-11-02T11:00:00+09:00",
                "claude-opus-5-5",
                "SYMPHONY",
                [20, 2, 0, 0, 0],
            ),
        ],
    );
    let r = s.ingest(Some(WORKER_KEY), &body).await;
    assert_eq!(r.status, 200, "{}", r.text());
    assert_eq!(
        r.text(),
        r#"{"received":2,"inserted":2,"updated":0,"skipped":0}"#
    );
    assert_eq!(r.headers.get("content-type").unwrap(), "application/json");

    // resend: nothing larger, nothing counted; one larger: updated
    let again = s.ingest(Some(WORKER_KEY), &body).await;
    assert_eq!(
        again.text(),
        r#"{"received":2,"inserted":0,"updated":0,"skipped":0}"#
    );
    let bigger = batch(
        "test-pc",
        vec![event(
            "k1",
            "2026-11-02T10:00:00+09:00",
            "claude-opus-5-5",
            "DIRECT",
            [11, 1, 0, 0, 0],
        )],
    );
    let r = s.ingest(Some(WORKER_KEY), &bigger).await;
    assert_eq!(
        r.text(),
        r#"{"received":1,"inserted":0,"updated":1,"skipped":0}"#
    );

    // an empty batch still touches the collector
    let empty = s
        .ingest(Some(WORKER_KEY), br#"{"machine":"other-pc","events":[]}"#)
        .await;
    assert_eq!(
        empty.text(),
        r#"{"received":0,"inserted":0,"updated":0,"skipped":0}"#
    );
    assert_eq!(s.count("claude_usage_event").await, 2);
    assert_eq!(s.count("claude_usage_collector").await, 2);
    s.shutdown().await.unwrap();
}

#[tokio::test]
async fn ingest_wire_bytes_of_the_real_collector_store_exact_instants() {
    let mut s = start().await;
    let r = s.ingest(Some(WORKER_KEY), WIRE).await;
    assert_eq!(r.status, 200, "{}", r.text());
    assert_eq!(
        r.text(),
        r#"{"received":3,"inserted":3,"updated":0,"skipped":0}"#
    );
    let rows = sqlx::query(
        "SELECT event_key, occurred_at, input_tokens, cache_read_tokens, model, is_sidechain \
         FROM com.claude_usage_event ORDER BY event_key",
    )
    .fetch_all(&s.tdb.sql)
    .await
    .unwrap();
    let got: Vec<(String, DateTime<Utc>, i64, i64, String, bool)> = rows
        .iter()
        .map(|r| (r.get(0), r.get(1), r.get(2), r.get(3), r.get(4), r.get(5)))
        .collect();
    let at = |secs: i64, micros: u32| DateTime::from_timestamp(secs, micros * 1000).unwrap();
    assert_eq!(got.len(), 3);
    assert_eq!(got[0].0, "msg_01abc:req_01xyz");
    assert_eq!(got[0].1, at(1_796_000_523, 456_000));
    assert_eq!(got[0].2, 9_007_199_254_740_993);
    assert_eq!(got[0].3, i64::MAX);
    assert!(got[0].5);
    assert_eq!(got[1].0, "msg_02abc");
    assert_eq!(got[1].1, at(1_796_000_700, 0));
    assert_eq!(got[1].4, "unknown");
    assert_eq!(got[2].0, "msg_03abc:req_03xyz");
    assert_eq!(got[2].1, at(1_796_083_199, 1_000));
    let last: DateTime<Utc> = sqlx::query_scalar(
        "SELECT last_event_at FROM com.claude_usage_collector WHERE machine = 'test-pc'",
    )
    .fetch_one(&s.tdb.sql)
    .await
    .unwrap();
    assert_eq!(last, at(1_796_083_199, 1_000));
    s.shutdown().await.unwrap();
}

#[tokio::test]
async fn ingest_without_or_wrong_key_is_rejected_like_java() {
    let mut s = start().await;
    let body = batch("test-pc", vec![]);
    for key in [
        None,
        Some(""),
        Some("wrong-key"),
        Some("fake-worker-key-12"),
        Some("FAKE-WORKER-KEY-123"),
    ] {
        let r = s.ingest(key, &body).await;
        // Spring's worker chain has no entry point: Http403ForbiddenEntryPoint
        assert_eq!(r.status, 403, "{key:?}");
        assert!(!r.text().contains(WORKER_KEY));
    }
    // the key is checked before the body is even looked at
    let r = s.ingest(Some("wrong-key"), b"not json").await;
    assert_eq!(r.status, 403);
    // a bearer token is no substitute
    let token = format!("Bearer {}", s.admin_token());
    let r = send(
        "POST",
        &s.url("/worker/usage/claude-code-events"),
        &[
            ("authorization", &token),
            ("content-type", "application/json"),
        ],
        body.clone(),
    )
    .await;
    assert_eq!(r.status, 403);
    assert_eq!(s.count("claude_usage_collector").await, 0);
    assert_eq!(s.count("usage_subscription_fee").await, 0);
    s.shutdown().await.unwrap();
}

#[tokio::test]
async fn ingest_validation_400() {
    let mut s = start().await;
    let fields_of = |r: &Resp| {
        let v = r.json();
        assert_eq!(v["error"], "Bad Request");
        assert_eq!(v["message"], "검증 오류");
        v["fields"]
            .as_object()
            .unwrap()
            .keys()
            .cloned()
            .collect::<Vec<_>>()
    };
    let cases: Vec<(Value, &str)> = vec![
        (json!({"events": []}), "machine"),
        (json!({"machine": null, "events": []}), "machine"),
        (json!({"machine": "  \t ", "events": []}), "machine"),
        (json!({"machine": "\u{0}", "events": []}), "machine"),
        (json!({"machine": "x".repeat(101), "events": []}), "machine"),
        (
            json!({"machine": "pc", "unreadableLines": -1}),
            "unreadableLines",
        ),
        (
            json!({"machine": "pc", "events": vec![Value::Null; 1001]}),
            "events",
        ),
    ];
    for (body, field) in cases {
        let r = s
            .ingest(Some(WORKER_KEY), &serde_json::to_vec(&body).unwrap())
            .await;
        assert_eq!(r.status, 400, "{body}");
        assert_eq!(fields_of(&r), vec![field.to_string()], "{body}");
    }
    // at the limits it is fine: 100 UTF-16 units (an emoji is 2), exactly 1000 events
    let ok = json!({"machine": "😀".repeat(50), "events": vec![Value::Null; 1000]});
    let r = s
        .ingest(Some(WORKER_KEY), &serde_json::to_vec(&ok).unwrap())
        .await;
    assert_eq!(r.status, 200, "{}", r.text());
    assert_eq!(
        r.text(),
        r#"{"received":1000,"inserted":0,"updated":0,"skipped":1000}"#
    );

    // unreadable JSON and type errors: Java's fixed message
    for bad in [
        &b"{"[..],
        b"",
        b"null",
        br#"{"machine":"pc","unreadableLines":"x"}"#,
    ] {
        let r = s.ingest(Some(WORKER_KEY), bad).await;
        assert_eq!(r.status, 400);
        assert_eq!(
            r.json(),
            json!({"error": "Bad Request", "message": "요청 본문을 읽을 수 없습니다 (JSON 형식 오류)"})
        );
    }
    // not JSON at all: 415 like Spring
    let r = send(
        "POST",
        &s.url("/worker/usage/claude-code-events"),
        &[
            ("x-worker-api-key", WORKER_KEY),
            ("content-type", "text/plain"),
        ],
        batch("pc", vec![]),
    )
    .await;
    assert_eq!(r.status, 415);
    assert_eq!(s.count("claude_usage_collector").await, 1);
    s.shutdown().await.unwrap();
}

#[tokio::test]
async fn ingest_body_over_limit_is_413() {
    let mut s = start().await;
    let mut body = batch("pc", vec![]);
    body.resize(INGEST_BODY_LIMIT + 1, b' ');
    let r = s.ingest(Some(WORKER_KEY), &body).await;
    assert_eq!(r.status, 413);
    // exactly at the limit is read (trailing spaces are valid JSON whitespace)
    body.truncate(INGEST_BODY_LIMIT);
    let r = s.ingest(Some(WORKER_KEY), &body).await;
    assert_eq!(r.status, 200, "{}", r.text());
    s.shutdown().await.unwrap();
}

#[tokio::test]
async fn ingest_db_down_is_5xx() {
    let mut s = start().await;
    // 1) a statement fails inside the transaction (after the events were written)
    s.tdb
        .sql
        .execute(
            "CREATE FUNCTION com.fail_touch() RETURNS trigger LANGUAGE plpgsql AS \
             $$ BEGIN RAISE EXCEPTION 'secret-detail-xyz'; END $$; \
             CREATE TRIGGER fail_touch BEFORE INSERT ON com.claude_usage_collector \
             FOR EACH ROW EXECUTE FUNCTION com.fail_touch();",
        )
        .await
        .unwrap();
    let body = batch(
        "test-pc",
        vec![event(
            "k1",
            "2026-11-02T10:00:00+09:00",
            "claude-opus-5-5",
            "DIRECT",
            [1, 1, 0, 0, 0],
        )],
    );
    let r = s.ingest(Some(WORKER_KEY), &body).await;
    assert_eq!(r.status, 500);
    assert_eq!(r.text(), r#"{"error":"Internal Server Error"}"#);
    assert_eq!(s.count("claude_usage_event").await, 0, "rolled back");
    s.tdb
        .sql
        .execute("DROP TRIGGER fail_touch ON com.claude_usage_collector")
        .await
        .unwrap();

    // 2) the database goes away: its connections are cut and new ones refused (done from the
    // cluster's admin database, since a database cannot do this to itself)
    let name = s.tdb.config.database.clone();
    let admin_url = std::env::var(common::pg::URL_VAR).unwrap();
    let mut admin = <sqlx::PgConnection as sqlx::Connection>::connect(&admin_url)
        .await
        .unwrap();
    admin
        .execute(format!("ALTER DATABASE \"{name}\" ALLOW_CONNECTIONS false").as_str())
        .await
        .unwrap();
    sqlx::query("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = $1")
        .bind(&name)
        .execute(&mut admin)
        .await
        .unwrap();
    let r = s.ingest(Some(WORKER_KEY), &body).await;
    assert_eq!(r.status, 500);
    assert_eq!(r.text(), r#"{"error":"Internal Server Error"}"#);
    let token = s.admin_token();
    for path in [
        "/api/usage/summary",
        "/api/usage/summary.csv",
        "/api/usage/subscription-fees",
    ] {
        let r = s.get(path, Some(&token)).await;
        assert_eq!(r.status, 500, "{path}");
        assert_eq!(r.text(), r#"{"error":"Internal Server Error"}"#, "{path}");
    }
    let r = s
        .post_fee(
            &token,
            r#"{"effectiveFrom":"2026-11-01","monthlyFee":200.00}"#,
        )
        .await;
    assert_eq!(r.status, 500);
    assert_eq!(r.text(), r#"{"error":"Internal Server Error"}"#);
    admin
        .execute(format!("ALTER DATABASE \"{name}\" ALLOW_CONNECTIONS true").as_str())
        .await
        .unwrap();
    assert_eq!(s.count("claude_usage_event").await, 0);
    assert_eq!(s.count("claude_usage_collector").await, 0);
    s.shutdown().await.unwrap();
}

#[tokio::test]
async fn ingest_bad_events_are_skipped_not_400() {
    let mut s = start().await;
    let body = json!({"machine": "test-pc", "events": [
        null,
        {"eventKey": "", "occurredAt": "2026-11-02T10:00:00+09:00", "category": "DIRECT"},
        {"eventKey": "no-time", "category": "DIRECT"},
        {"eventKey": "bad-category", "occurredAt": "2026-11-02T10:00:00+09:00", "category": "OTHER"},
        {"eventKey": "x".repeat(201), "occurredAt": "2026-11-02T10:00:00+09:00", "category": "DIRECT"},
        {"eventKey": "ok", "occurredAt": "2026-11-02T10:00:00+09:00", "category": "DIRECT",
         "inputTokens": -5, "outputTokens": 7},
    ]});
    let r = s
        .ingest(Some(WORKER_KEY), &serde_json::to_vec(&body).unwrap())
        .await;
    assert_eq!(r.status, 200, "{}", r.text());
    assert_eq!(
        r.text(),
        r#"{"received":6,"inserted":1,"updated":0,"skipped":5}"#
    );
    let (model, input): (String, i64) =
        sqlx::query_as("SELECT model, input_tokens FROM com.claude_usage_event")
            .fetch_one(&s.tdb.sql)
            .await
            .unwrap();
    assert_eq!((model.as_str(), input), ("unknown", 0));
    s.shutdown().await.unwrap();
}

// ---------------------------------------------------------------- reports

#[tokio::test]
async fn summary_requires_admin() {
    let mut s = start().await;
    for path in [
        "/api/usage/summary",
        "/api/usage/summary.csv",
        "/api/usage/subscription-fees",
    ] {
        let r = s.get(path, None).await;
        assert_eq!(r.status, 401, "{path}");
        assert_eq!(r.headers.get("www-authenticate").unwrap(), "Bearer");
        assert!(r.body.is_empty());
        let r = s.get(path, Some(&s.user_token())).await;
        assert_eq!(r.status, 403, "{path}");
        assert!(r.body.is_empty());
        let r = send(
            "GET",
            &s.url(path),
            &[("authorization", "Basic YTpi")],
            Vec::new(),
        )
        .await;
        assert_eq!(r.status, 401, "{path}");
        // only the header carries the token
        let r = s
            .get(&format!("{path}?access_token={}", s.admin_token()), None)
            .await;
        assert_eq!(r.status, 401, "{path}");
    }
    let r = s
        .post_fee(
            &s.user_token(),
            r#"{"effectiveFrom":"2026-11-01","monthlyFee":1}"#,
        )
        .await;
    assert_eq!(r.status, 403);
    // ruling P11: the admin check comes before the body, so an invalid body is 403 too (Java: 400)
    for body in [
        "{",
        "{}",
        r#"{"effectiveFrom":"2026-11-01","monthlyFee":-1}"#,
    ] {
        let r = s.post_fee(&s.user_token(), body).await;
        assert_eq!(r.status, 403, "{body}");
        assert!(r.body.is_empty());
    }
    assert_eq!(s.count("usage_subscription_fee").await, 0);
    let r = s.get("/api/usage/summary", Some(&s.admin_token())).await;
    assert_eq!(r.status, 200);
    s.shutdown().await.unwrap();
}

#[tokio::test]
async fn summary_bad_period_or_date_is_400_before_db() {
    let mut s = start().await;
    // every table the summary reads is gone: any read would be a 500
    for t in [
        "claude_usage_event",
        "claude_usage_collector",
        "usage_subscription_fee",
    ] {
        s.tdb
            .sql
            .execute(format!("ALTER TABLE com.{t} RENAME TO {t}_gone").as_str())
            .await
            .unwrap();
    }
    let token = s.admin_token();
    for (q, message) in [
        ("period=year", "알 수 없는 기간: year"),
        ("period=Month", "알 수 없는 기간: Month"),
        ("period=", "알 수 없는 기간: "),
        ("period=year&date=garbage", "알 수 없는 기간: year"),
        ("date=2026-02-30", "날짜 형식이 틀렸습니다: 2026-02-30"),
        (
            "period=week&date=2026%2F11%2F15",
            "날짜 형식이 틀렸습니다: 2026/11/15",
        ),
    ] {
        for path in ["/api/usage/summary", "/api/usage/summary.csv"] {
            let r = s.get(&format!("{path}?{q}"), Some(&token)).await;
            assert_eq!(r.status, 400, "{path}?{q}");
            assert_eq!(
                r.json(),
                json!({"error": "Bad Request", "message": message})
            );
        }
    }
    let r = s.get("/api/usage/summary?period=day", Some(&token)).await;
    assert_eq!(r.status, 500, "a valid request does read");
    s.shutdown().await.unwrap();
}

/// October 2026 is over (count from 2026-10-01), so nothing depends on the clock.
async fn seed_october(s: &Svc) {
    let body = batch(
        "test-pc",
        vec![
            event(
                "o1",
                "2026-10-05T10:00:00+09:00",
                "claude-opus-5-5",
                "DIRECT",
                [1_000_000, 100_000, 0, 0, 0],
            ),
            event(
                "o2",
                "2026-10-06T23:59:59.999+09:00",
                "claude-sonnet-5-5-20261001",
                "SYMPHONY",
                [200_000, 30_000, 0, 10_000, 500_000],
            ),
            event(
                "o3",
                "2026-10-31T15:00:00Z",
                "claude-opus-5-5",
                "DIRECT",
                [5, 5, 0, 0, 0],
            ),
            event(
                "o4",
                "2026-10-07T01:00:00+09:00",
                "claude-mystery-9",
                "DIRECT",
                [7_000, 3_000, 0, 0, 0],
            ),
        ],
    );
    let r = s.ingest(Some(WORKER_KEY), &body).await;
    assert_eq!(r.status, 200, "{}", r.text());
    let r = s
        .post_fee(
            &s.admin_token(),
            r#"{"effectiveFrom":"2026-10-01","monthlyFee":200.00}"#,
        )
        .await;
    assert_eq!(r.status, 200, "{}", r.text());
}

#[tokio::test]
async fn summary_matches_contract_for_a_closed_period() {
    let mut s = start().await;
    seed_october(&s).await;
    let r = s
        .get(
            "/api/usage/summary?period=month&date=2026-10-15",
            Some(&s.admin_token()),
        )
        .await;
    assert_eq!(r.status, 200, "{}", r.text());
    assert_eq!(r.headers.get("content-type").unwrap(), "application/json");
    let text = r.text();
    // the same calculation the contract cases pin, straight on the database
    let direct = summary::summary(
        &s.tdb.db,
        &PriceBook::from_contract(),
        count_from(),
        Some("month"),
        Some("2026-10-15"),
        Utc::now().fixed_offset(),
    )
    .await
    .unwrap();
    assert_eq!(text, serde_json::to_string(&direct).unwrap());
    // money keeps its scale in the body text
    // opus-5-5: 1M input × 4 + 0.1M output × 20 = 6.0000; o3 (Seoul 11-01 00:00) is outside October
    for needle in [
        r#""period":"month","date":"2026-10-15","start":"2026-10-01T00:00:00+09:00","end":"2026-11-01T00:00:00+09:00","countFrom":"2026-10-01","inProgress":false"#,
        r#"{"model":"claude-opus-5-5","tokens":{"input":1000000,"output":100000,"cacheWrite5m":0,"cacheWrite1h":0,"cacheRead":0},"cost":6.0000}"#,
        r#""feeConfigured":true,"feeMissing":false,"feeShare":200.0000,"fullPeriodFeeShare":200.0000"#,
        r#"{"model":"claude-mystery-9","tokens":{"input":7000,"output":3000,"cacheWrite5m":0,"cacheWrite1h":0,"cacheRead":0},"cost":null}"#,
        r#"{"at":"2026-10-05T00:00:00+09:00","cost":6.0000}"#,
        r#"{"at":"2026-10-01T00:00:00+09:00","cost":0.0000}"#,
    ] {
        assert!(text.contains(needle), "missing {needle} in {text}");
    }
    // October 6 23:59:59.999 Seoul stays in the 6th's bucket (sonnet-5-5 via its dated name):
    // 0.2M×2 + 0.03M×10 + 0.01M×4 + 0.5M×0.2 = 0.8400
    assert!(
        text.contains(r#"{"at":"2026-10-06T00:00:00+09:00","cost":0.8400}"#),
        "{text}"
    );
    assert!(
        text.contains(r#"{"at":"2026-10-07T00:00:00+09:00","cost":0.0000}"#),
        "{text}"
    );
    s.shutdown().await.unwrap();
}

#[tokio::test]
async fn csv_headers_and_filename() {
    let mut s = start().await;
    seed_october(&s).await;
    let r = s
        .get(
            "/api/usage/summary.csv?period=month&date=2026-10-15",
            Some(&s.admin_token()),
        )
        .await;
    assert_eq!(r.status, 200);
    assert_eq!(
        r.headers.get("content-type").unwrap(),
        "text/csv;charset=UTF-8"
    );
    assert_eq!(
        r.headers.get("content-disposition").unwrap(),
        "attachment; filename=\"=?UTF-8?Q?claude-usage-month-2026-10-01.csv?=\"; filename*=UTF-8''claude-usage-month-2026-10-01.csv"
    );
    let text = r.text();
    assert!(
        text.starts_with(
            "\u{feff}날짜,구분,모델,입력,출력,캐시쓰기5분,캐시쓰기1시간,캐시읽기,비용USD\n"
        ),
        "{text}"
    );
    assert!(
        text.contains("2026-10-05,DIRECT,claude-opus-5-5,1000000,100000,0,0,0,6.0000\n"),
        "{text}"
    );
    assert!(
        text.contains("2026-10-07,DIRECT,claude-mystery-9,7000,3000,0,0,0,\n"),
        "{text}"
    );
    let direct = summary::csv(
        &s.tdb.db,
        &PriceBook::from_contract(),
        count_from(),
        Some("month"),
        Some("2026-10-15"),
        Utc::now().fixed_offset(),
    )
    .await
    .unwrap();
    assert_eq!(r.body, direct.body);

    let day = s
        .get(
            "/api/usage/summary.csv?period=day&date=2026-10-05",
            Some(&s.admin_token()),
        )
        .await;
    assert!(
        day.headers
            .get("content-disposition")
            .unwrap()
            .to_str()
            .unwrap()
            .ends_with("claude-usage-day-2026-10-05.csv")
    );
    assert!(
        day.text()
            .contains("2026-10-05 10:00,DIRECT,claude-opus-5-5,"),
        "{}",
        day.text()
    );
    s.shutdown().await.unwrap();
}

#[tokio::test]
async fn fees_list_and_save() {
    let mut s = start().await;
    let now = now_secs();
    let sign = |c: Value| s.key.sign(&c);
    let base = claims("fee-admin", &["ROLE_ADMIN"], ISSUER, now, 600);
    let without = |c: &Value, names: &[&str]| {
        let mut c = c.clone();
        for n in names {
            c.as_object_mut().unwrap().remove(*n);
        }
        c
    };
    let mut all = base.clone();
    all["sub"] = json!("the-sub");
    all["user_id"] = json!("77");

    let r = s
        .post_fee(
            &sign(all.clone()),
            r#"{"effectiveFrom":"2026-10-01","monthlyFee":250}"#,
        )
        .await;
    assert_eq!(r.status, 200, "{}", r.text());
    let v = r.json();
    assert_eq!(v["createdBy"], "fee-admin");
    // the saved view carries the amount as sent, like Java's saved entity
    assert!(r.text().contains(r#""effectiveFrom":"2026-10-01","monthlyFee":250,"currency":"USD","createdBy":"fee-admin","createdAt":""#), "{}", r.text());
    let r = s
        .post_fee(
            &sign(without(&all, &["username"])),
            r#"{"effectiveFrom":"2026-11-01","monthlyFee":"199.99"}"#,
        )
        .await;
    assert_eq!(r.json()["createdBy"], "the-sub");
    let r = s
        .post_fee(
            &sign(without(&all, &["username", "sub"])),
            r#"{"effectiveFrom":"2026-12-01","monthlyFee":1E+2}"#,
        )
        .await;
    assert_eq!(r.json()["createdBy"], "77");
    // no claim names the user: Java's IllegalStateException is a 500
    let r = s
        .post_fee(
            &sign(without(&all, &["username", "sub", "user_id"])),
            r#"{"effectiveFrom":"2027-01-01","monthlyFee":1}"#,
        )
        .await;
    assert_eq!(r.status, 500);
    assert_eq!(r.text(), r#"{"error":"Internal Server Error"}"#);
    // same start date: amount and author change, the id stays
    let first_id = s
        .get("/api/usage/subscription-fees", Some(&s.admin_token()))
        .await
        .json()[2]["id"]
        .clone();
    let r = s
        .post_fee(
            &s.admin_token(),
            r#"{"effectiveFrom":"2026-10-01","monthlyFee":260.50}"#,
        )
        .await;
    assert_eq!(r.json()["id"], first_id);

    let list = s
        .get("/api/usage/subscription-fees", Some(&s.admin_token()))
        .await;
    assert_eq!(list.status, 200);
    let text = list.text();
    let dates: Vec<String> = list
        .json()
        .as_array()
        .unwrap()
        .iter()
        .map(|f| f["effectiveFrom"].as_str().unwrap().to_string())
        .collect();
    assert_eq!(dates, vec!["2026-12-01", "2026-11-01", "2026-10-01"]);
    // read back from numeric(…, 2): the scale is the column's
    assert!(text.contains(r#""monthlyFee":100.00"#), "{text}");
    assert!(text.contains(r#""monthlyFee":199.99"#), "{text}");
    assert!(
        text.contains(r#""monthlyFee":260.50,"currency":"USD","createdBy":"admin""#),
        "{text}"
    );
    assert!(
        text.contains(r#""createdAt":""#) && text.contains("+09:00\""),
        "{text}"
    );
    s.shutdown().await.unwrap();
}

#[tokio::test]
async fn fee_validation_400() {
    let mut s = start().await;
    let token = s.admin_token();
    let field_of = |r: &Resp| -> Vec<String> {
        let v = r.json();
        assert_eq!(v["message"], "검증 오류", "{v}");
        v["fields"].as_object().unwrap().keys().cloned().collect()
    };
    let started = Instant::now();
    for (body, field) in [
        (r#"{"effectiveFrom":"2026-11-01"}"#, "monthlyFee"),
        (r#"{"monthlyFee":10}"#, "effectiveFrom"),
        (
            r#"{"effectiveFrom":"2026-11-01","monthlyFee":0}"#,
            "monthlyFee",
        ),
        (
            r#"{"effectiveFrom":"2026-11-01","monthlyFee":0.00}"#,
            "monthlyFee",
        ),
        (
            r#"{"effectiveFrom":"2026-11-01","monthlyFee":-1}"#,
            "monthlyFee",
        ),
        (
            r#"{"effectiveFrom":"2026-11-01","monthlyFee":12345678901}"#,
            "monthlyFee",
        ),
        (
            r#"{"effectiveFrom":"2026-11-01","monthlyFee":1.234}"#,
            "monthlyFee",
        ),
        (
            r#"{"effectiveFrom":"2026-11-01","monthlyFee":1e-2000000000}"#,
            "monthlyFee",
        ),
        (
            r#"{"effectiveFrom":"2026-11-01","monthlyFee":1e2000000000}"#,
            "monthlyFee",
        ),
        (
            r#"{"effectiveFrom":"2026-11-01","monthlyFee":1E+10}"#,
            "monthlyFee",
        ),
    ] {
        let r = s.post_fee(&token, body).await;
        assert_eq!(r.status, 400, "{body}: {}", r.text());
        assert_eq!(field_of(&r), vec![field.to_string()], "{body}");
    }
    assert!(
        started.elapsed() < Duration::from_secs(20),
        "huge exponents must be cheap"
    );
    let both = s.post_fee(&token, "{}").await;
    assert_eq!(
        field_of(&both),
        vec!["effectiveFrom".to_string(), "monthlyFee".to_string()]
    );

    // within @Digits(10, 2) after stripping trailing zeros
    for (date, fee) in [
        ("2026-01-01", "1234567890"),
        ("2026-02-01", "1.230"),
        ("2026-03-01", "9999999999.99"),
        ("2026-04-01", "0.01"),
        ("2026-05-01", "1.2300000000000000000000000"),
        ("2026-06-01", "1E+9"),
    ] {
        let r = s
            .post_fee(
                &token,
                &format!(r#"{{"effectiveFrom":"{date}","monthlyFee":{fee}}}"#),
            )
            .await;
        assert_eq!(r.status, 200, "{fee}: {}", r.text());
    }
    // unreadable: not JSON, a number longer than Jackson allows, a bad date, a bad number string
    let long = format!(
        r#"{{"effectiveFrom":"2026-07-01","monthlyFee":1.{}}}"#,
        "0".repeat(1000)
    );
    for body in [
        "{",
        long.as_str(),
        r#"{"effectiveFrom":"2026-13-01","monthlyFee":1}"#,
        r#"{"effectiveFrom":"2026-07-01","monthlyFee":"abc"}"#,
        r#"{"effectiveFrom":"2026-07-01","monthlyFee":true}"#,
    ] {
        let r = s.post_fee(&token, body).await;
        assert_eq!(r.status, 400, "{body}");
        assert_eq!(
            r.json()["message"],
            "요청 본문을 읽을 수 없습니다 (JSON 형식 오류)"
        );
    }
    let auth = format!("Bearer {token}");
    let r = send(
        "POST",
        &s.url("/api/usage/subscription-fees"),
        &[("authorization", &auth), ("content-type", "text/plain")],
        b"{}".to_vec(),
    )
    .await;
    assert_eq!(r.status, 415);
    assert_eq!(s.count("usage_subscription_fee").await, 6);
    s.shutdown().await.unwrap();
}

// ---------------------------------------------------------------- auth

#[tokio::test]
async fn expired_or_wrong_issuer_or_bad_signature_is_401() {
    let mut s = start().await;
    let now = now_secs();
    let expired = s
        .key
        .sign(&claims("admin", &["ROLE_ADMIN"], ISSUER, now - 7200, 3600));
    let wrong_iss = s.key.sign(&claims(
        "admin",
        &["ROLE_ADMIN"],
        "https://evil.example.test",
        now,
        600,
    ));
    let user = s.user_token();
    let parts: Vec<&str> = user.split('.').collect();
    let forged = format!(
        "{}.{}.{}",
        parts[0],
        URL_SAFE_NO_PAD.encode(
            serde_json::to_vec(&claims("alice", &["ROLE_ADMIN"], ISSUER, now, 600)).unwrap()
        ),
        parts[2]
    );
    for t in [
        expired.as_str(),
        wrong_iss.as_str(),
        forged.as_str(),
        "garbage",
        "a.b.c",
    ] {
        let r = s.get("/api/usage/summary", Some(t)).await;
        assert_eq!(r.status, 401, "{t}");
        assert_eq!(
            r.headers.get("www-authenticate").unwrap(),
            "Bearer error=\"invalid_token\""
        );
        assert!(r.body.is_empty());
    }
    let r = send(
        "GET",
        &s.url("/api/usage/summary"),
        &[("authorization", "Bearer a b")],
        Vec::new(),
    )
    .await;
    assert_eq!(r.status, 401);
    s.shutdown().await.unwrap();
}

#[tokio::test]
async fn jwks_unreachable_is_503_for_reports_and_ingest_still_works() {
    let silent = silent_url().await;
    let mut s = start_with(|_| {
        JwtVerifier::new(&silent, ISSUER)
            .unwrap()
            .with_fetch_timeout(Duration::from_millis(500))
    })
    .await;
    for path in [
        "/api/usage/summary",
        "/api/usage/summary.csv",
        "/api/usage/subscription-fees",
    ] {
        let r = s.get(path, Some(&s.admin_token())).await;
        assert_eq!(r.status, 503, "{path}");
        assert_eq!(r.text(), r#"{"error":"Service Unavailable"}"#);
    }
    // no token: 401 without asking the auth server
    assert_eq!(s.get("/api/usage/summary", None).await.status, 401);
    let r = s.ingest(Some(WORKER_KEY), &batch("test-pc", vec![])).await;
    assert_eq!(r.status, 200);
    assert_eq!(s.jwks.hits(), 0);
    s.shutdown().await.unwrap();
}

#[tokio::test]
async fn unknown_kid_refetches_at_most_once_per_interval() {
    let mut s = start_with(|url| {
        JwtVerifier::new(url, ISSUER)
            .unwrap()
            .with_refetch_interval(Duration::from_secs(3600))
    })
    .await;
    assert_eq!(
        s.get("/api/usage/summary", Some(&s.admin_token()))
            .await
            .status,
        200
    );
    assert_eq!(s.jwks.hits(), 1);
    let rotated = FakeKey::new(rsa_key(), "test-key-2");
    s.jwks.set_body(jwks(&[&s.key, &rotated]));
    let token = rotated.sign(&claims("admin", &["ROLE_ADMIN"], ISSUER, now_secs(), 600));
    for _ in 0..3 {
        assert_eq!(s.get("/api/usage/summary", Some(&token)).await.status, 401);
    }
    assert_eq!(s.jwks.hits(), 1, "inside the interval nothing is refetched");
    s.shutdown().await.unwrap();

    // with the interval elapsed (zero here) the unknown kid is fetched once and accepted
    let mut s = start_with(|url| {
        JwtVerifier::new(url, ISSUER)
            .unwrap()
            .with_refetch_interval(Duration::ZERO)
    })
    .await;
    assert_eq!(
        s.get("/api/usage/summary", Some(&s.admin_token()))
            .await
            .status,
        200
    );
    let rotated = FakeKey::new(rsa_key(), "test-key-2");
    s.jwks.set_body(jwks(&[&s.key, &rotated]));
    let token = rotated.sign(&claims("admin", &["ROLE_ADMIN"], ISSUER, now_secs(), 600));
    assert_eq!(s.get("/api/usage/summary", Some(&token)).await.status, 200);
    assert_eq!(s.get("/api/usage/summary", Some(&token)).await.status, 200);
    assert_eq!(s.jwks.hits(), 2);
    s.shutdown().await.unwrap();
}

/// Kills the child on drop, so a failing test leaves no process.
struct Child(Option<std::process::Child>);

impl Drop for Child {
    fn drop(&mut self) {
        if let Some(mut c) = self.0.take() {
            let _ = c.kill();
            let _ = c.wait();
        }
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn token_and_key_never_in_logs_or_bodies() {
    let tdb = TestDb::new().await;
    let key = FakeKey::new(rsa_key(), "bin-key-1");
    let (jwks_srv, jwks_url) = jwks_server(jwks(&[&key])).await;
    let port = {
        let l = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        l.local_addr().unwrap().port()
    };
    let password = "fake-password-123";
    let mut cmd = std::process::Command::new(env!("CARGO_BIN_EXE_netis-usage-rs"));
    cmd.env_clear();
    for keep in ["SystemRoot", "SYSTEMROOT", "windir", "TEMP", "TMP"] {
        if let Ok(v) = std::env::var(keep) {
            cmd.env(keep, v);
        }
    }
    cmd.env(
        "SPRING_DATASOURCE_URL",
        format!(
            "jdbc:postgresql://{}:{}/{}",
            tdb.config.host, tdb.config.port, tdb.config.database
        ),
    )
    .env("SPRING_DATASOURCE_USERNAME", &tdb.config.username)
    .env("SPRING_DATASOURCE_PASSWORD", password)
    .env("WORKER_API_KEY", WORKER_KEY)
    .env("USAGE_RS_JWKS_URL", &jwks_url)
    .env("USAGE_RS_ISSUER", ISSUER)
    .env("USAGE_RS_PORT", port.to_string())
    .stdout(std::process::Stdio::piped())
    .stderr(std::process::Stdio::piped());
    let mut child = Child(Some(cmd.spawn().expect("start netis-usage-rs")));
    let stdout = child.0.as_mut().unwrap().stdout.take().unwrap();
    let lines = Arc::new(std::sync::Mutex::new(Vec::<String>::new()));
    let ready = Arc::new(AtomicUsize::new(0));
    let (l2, r2) = (lines.clone(), ready.clone());
    let reader = std::thread::spawn(move || {
        for line in BufReader::new(stdout).lines().map_while(Result::ok) {
            if line.contains("usage-rs started: port=") {
                r2.store(1, Ordering::SeqCst);
            }
            l2.lock().unwrap().push(line);
        }
    });
    let deadline = Instant::now() + Duration::from_secs(60);
    while ready.load(Ordering::SeqCst) == 0 {
        assert!(
            Instant::now() < deadline,
            "no ready line: {:?}",
            lines.lock().unwrap()
        );
        tokio::time::sleep(Duration::from_millis(50)).await;
    }
    let base = format!("http://127.0.0.1:{port}");
    let admin = key.sign(&claims("admin", &["ROLE_ADMIN"], ISSUER, now_secs(), 600));
    let user = key.sign(&claims("alice", &["ROLE_USER"], ISSUER, now_secs(), 600));
    let expired = key.sign(&claims(
        "admin",
        &["ROLE_ADMIN"],
        ISSUER,
        now_secs() - 7200,
        3600,
    ));
    let wrong_key = "wrong-worker-key-456";
    let machine = "machine-name-should-not-be-logged";
    let session = "session-id-should-not-be-logged";
    let body = serde_json::to_vec(&json!({"machine": machine, "events": [
        {"eventKey": "e1", "occurredAt": "2026-10-05T10:00:00+09:00", "category": "DIRECT",
         "model": "claude-opus-5-5", "sessionId": session, "inputTokens": 1}]}))
    .unwrap();
    let mut bodies = Vec::new();
    let ingest_url = format!("{base}/worker/usage/claude-code-events");
    for (k, expect) in [(WORKER_KEY, 200), (wrong_key, 403)] {
        let r = send(
            "POST",
            &ingest_url,
            &[
                ("x-worker-api-key", k),
                ("content-type", "application/json"),
            ],
            body.clone(),
        )
        .await;
        assert_eq!(r.status, expect);
        bodies.push(r.text());
    }
    for (t, expect) in [(&admin, 200), (&user, 403), (&expired, 401)] {
        for path in [
            "/api/usage/summary?period=month&date=2026-10-15",
            "/api/usage/subscription-fees",
        ] {
            let auth = format!("Bearer {t}");
            let r = send(
                "GET",
                &format!("{base}{path}"),
                &[("authorization", &auth)],
                Vec::new(),
            )
            .await;
            assert_eq!(r.status, expect, "{path}");
            bodies.push(r.text());
        }
    }
    let auth = format!("Bearer {admin}");
    let r = send(
        "POST",
        &format!("{base}/api/usage/subscription-fees"),
        &[
            ("authorization", &auth),
            ("content-type", "application/json"),
        ],
        br#"{"effectiveFrom":"2026-10-01","monthlyFee":200.00}"#.to_vec(),
    )
    .await;
    assert_eq!(r.status, 200);
    bodies.push(r.text());
    assert_eq!(
        send("GET", &format!("{base}/health"), &[], Vec::new())
            .await
            .status,
        200
    );

    // the database goes away: the 5xx answers and their log lines must not leak either
    let admin_url = std::env::var(common::pg::URL_VAR).unwrap();
    let mut admin_conn = <sqlx::PgConnection as sqlx::Connection>::connect(&admin_url)
        .await
        .unwrap();
    let db_name = tdb.config.database.clone();
    admin_conn
        .execute(format!("ALTER DATABASE \"{db_name}\" ALLOW_CONNECTIONS false").as_str())
        .await
        .unwrap();
    sqlx::query("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = $1")
        .bind(&db_name)
        .execute(&mut admin_conn)
        .await
        .unwrap();
    let r = send(
        "GET",
        &format!("{base}/api/usage/summary"),
        &[("authorization", &auth)],
        Vec::new(),
    )
    .await;
    assert_eq!(r.status, 500);
    bodies.push(r.text());
    let r = send(
        "POST",
        &ingest_url,
        &[
            ("x-worker-api-key", WORKER_KEY),
            ("content-type", "application/json"),
        ],
        body.clone(),
    )
    .await;
    assert_eq!(r.status, 500);
    bodies.push(r.text());
    admin_conn
        .execute(format!("ALTER DATABASE \"{db_name}\" ALLOW_CONNECTIONS true").as_str())
        .await
        .unwrap();

    drop(child);
    reader.join().unwrap();
    let log = lines.lock().unwrap().join("\n");
    let jwk_n = key.jwk()["n"].as_str().unwrap().to_string();
    let jdbc_url = format!(
        "jdbc:postgresql://{}:{}/{}",
        tdb.config.host, tdb.config.port, tdb.config.database
    );
    let secrets = [
        jdbc_url.as_str(),
        "postgres://",
        "jdbc:",
        admin.as_str(),
        user.as_str(),
        expired.as_str(),
        WORKER_KEY,
        wrong_key,
        password,
        jwk_n.as_str(),
        machine,
        session,
    ];
    for secret in secrets {
        assert!(!log.contains(secret), "log leaks {secret}:\n{log}");
        for b in &bodies {
            // the machine name is report content (coverage.collectors), like in Java
            assert!(
                secret == machine || !b.contains(secret),
                "body leaks {secret}: {b}"
            );
        }
    }
    // one line per request, with method, path (no query), status and duration
    assert!(log.contains("usage-rs started: port="), "{log}");
    assert!(
        log.contains("POST /worker/usage/claude-code-events 200 "),
        "{log}"
    );
    assert!(
        log.contains("POST /worker/usage/claude-code-events 403 "),
        "{log}"
    );
    assert!(log.contains("GET /api/usage/summary 200 "), "{log}");
    assert!(log.contains("GET /api/usage/summary 401 "), "{log}");
    assert!(!log.contains("period=month"), "{log}");
    assert!(log.contains("GET /api/usage/summary 500 "), "{log}");
    assert!(
        log.contains("POST /worker/usage/claude-code-events 500 "),
        "{log}"
    );
    let request_lines = log
        .lines()
        .filter(|l| l.contains(" /api/") || l.contains(" /worker/") || l.contains(" /health"))
        .count();
    assert_eq!(request_lines, 12, "{log}");
    assert_eq!(jwks_srv.hits(), 1);
}

// ---------------------------------------------------------------- other

#[tokio::test]
async fn unknown_path_is_404() {
    let mut s = start().await;
    let token = format!("Bearer {}", s.admin_token());
    for (method, path) in [
        ("GET", "/"),
        ("GET", "/api/usage/claude"),
        ("GET", "/api/usage/other"),
        ("GET", "/api/usage/summary/"),
        ("POST", "/worker/usage/rate-limits"),
        ("GET", "/actuator/health"),
        ("GET", "/oauth2/jwks"),
    ] {
        let r = send(
            method,
            &s.url(path),
            &[("authorization", &token), ("x-worker-api-key", WORKER_KEY)],
            Vec::new(),
        )
        .await;
        assert_eq!(r.status, 404, "{method} {path}");
    }
    let r = send(
        "DELETE",
        &s.url("/api/usage/summary"),
        &[("authorization", &token)],
        Vec::new(),
    )
    .await;
    assert_eq!(r.status, 405);
    let r = send(
        "GET",
        &s.url("/worker/usage/claude-code-events"),
        &[("x-worker-api-key", WORKER_KEY)],
        Vec::new(),
    )
    .await;
    assert_eq!(r.status, 405);
    s.shutdown().await.unwrap();
}

#[tokio::test]
async fn health_is_up_without_auth() {
    let mut s = start().await;
    // no database access: the tables can be gone
    s.tdb
        .sql
        .execute("ALTER TABLE com.claude_usage_event RENAME TO gone")
        .await
        .unwrap();
    let r = s.get("/health", None).await;
    assert_eq!(r.status, 200);
    assert_eq!(r.text(), r#"{"status":"UP"}"#);
    assert_eq!(s.jwks.hits(), 0);
    s.shutdown().await.unwrap();
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn graceful_shutdown_finishes_in_flight() {
    let mut s = start().await;
    // hold the collector table so an ingest waits inside its transaction
    let mut tx = s.tdb.sql.begin().await.unwrap();
    tx.execute("LOCK TABLE com.claude_usage_collector IN ACCESS EXCLUSIVE MODE")
        .await
        .unwrap();
    let url = s.url("/worker/usage/claude-code-events");
    let body = batch(
        "test-pc",
        vec![event(
            "g1",
            "2026-11-02T10:00:00+09:00",
            "claude-opus-5-5",
            "DIRECT",
            [1, 1, 0, 0, 0],
        )],
    );
    let in_flight = tokio::spawn(async move {
        send(
            "POST",
            &url,
            &[
                ("x-worker-api-key", WORKER_KEY),
                ("content-type", "application/json"),
            ],
            body,
        )
        .await
    });
    // wait until the ingest is blocked on the lock
    let deadline = Instant::now() + Duration::from_secs(20);
    loop {
        let waiting: i64 = sqlx::query_scalar(
            "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() \
             AND wait_event_type = 'Lock'",
        )
        .fetch_one(&s.tdb.sql)
        .await
        .unwrap();
        if waiting > 0 {
            break;
        }
        assert!(
            Instant::now() < deadline,
            "the ingest never reached the lock"
        );
        tokio::time::sleep(Duration::from_millis(50)).await;
    }
    let _ = s.stop.take().unwrap().send(());
    let task = s.task.take().unwrap();
    tokio::time::sleep(Duration::from_millis(300)).await;
    assert!(
        !task.is_finished(),
        "the server must wait for the running request"
    );
    // no new requests are accepted any more
    let refused = tokio::time::timeout(
        Duration::from_secs(5),
        hyper_util::client::legacy::Client::builder(TokioExecutor::new())
            .build_http::<Full<Bytes>>()
            .request(
                hyper::Request::get(s.url("/health"))
                    .body(Full::new(Bytes::new()))
                    .unwrap(),
            ),
    )
    .await;
    assert!(
        !matches!(refused, Ok(Ok(_))),
        "a new request was served after the stop signal"
    );

    tx.rollback().await.unwrap();
    let r = in_flight.await.unwrap();
    assert_eq!(r.status, 200, "{}", r.text());
    assert_eq!(
        r.text(),
        r#"{"received":1,"inserted":1,"updated":0,"skipped":0}"#
    );
    tokio::time::timeout(Duration::from_secs(20), task)
        .await
        .expect("server stops after the request")
        .unwrap()
        .unwrap();
    assert_eq!(s.count("claude_usage_event").await, 1);
}
