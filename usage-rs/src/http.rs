//! HTTP routes: the five paths of the Java API that move here, plus `GET /health`. Every other
//! path is 404 (axum's default; a wrong method is axum's 405).
//!
//! Statuses follow the Java API:
//! - worker key missing or wrong: 403 (the worker filter chain has no entry point, so Spring
//!   answers with `Http403ForbiddenEntryPoint`);
//! - no or bad bearer token: 401; a token without `ROLE_ADMIN`: 403; public keys unavailable:
//!   503 (Spring would fail with 500 here; the service says what is wrong instead);
//! - request body not JSON: 415; unreadable JSON: 400 `요청 본문을 읽을 수 없습니다 (JSON 형식 오류)`;
//!   bean-validation failures: 400 `검증 오류` with `fields`; bad `period`/`date`: 400 with Java's text;
//! - anything else (database down, ...): 500 with no detail. The ingest never answers 2xx unless
//!   the batch was committed.
//!
//! Bodies of 400/413 carry `error` and `message` (the frontend shows `message`); other error
//! bodies carry only `error`, like Spring's, so the screens keep their own fallback text. 401 and
//! 403 for tokens have no body, as in Spring. Responses are written with `serde_json::to_vec`, so
//! money keeps its scale.
//!
//! One log line per request: method, path (never the query), status, duration, and for 5xx a
//! short reason. Bodies, tokens and the worker key are never logged.

use crate::auth::{AuthError, Claims, JwtVerifier, bearer_token, worker_key_ok};
use crate::config::Secret;
use crate::contract::PriceBook;
use crate::db::Db;
use crate::dec::Dec;
use crate::dto::{FeeRequest, IngestRequest, IngestResponse};
use crate::jstr;
use crate::period::SEOUL;
use crate::sanitize;
use crate::summary::{self, ApiError};
use axum::Router;
use axum::body::{Body, Bytes};
use axum::extract::{Request, State};
use axum::http::{HeaderMap, HeaderValue, StatusCode, header};
use axum::middleware::{self, Next};
use axum::response::{IntoResponse, Response};
use axum::routing::{get, post};
use chrono::{DateTime, FixedOffset, Utc};
use http_body_util::{BodyExt, LengthLimitError, Limited};
use serde::Serialize;
use std::future::Future;
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::net::TcpListener;

/// The ingest body limit (a full 1000-event batch is far smaller).
pub const INGEST_BODY_LIMIT: usize = 8 * 1024 * 1024;
/// The fee body limit.
pub const FEE_BODY_LIMIT: usize = 64 * 1024;
/// A request still running after this answers 503 (an ingest is rolled back when cut off).
pub const REQUEST_TIMEOUT: Duration = Duration::from_secs(60);

pub const INGEST_PATH: &str = "/worker/usage/claude-code-events";
pub const SUMMARY_PATH: &str = "/api/usage/summary";
pub const CSV_PATH: &str = "/api/usage/summary.csv";
pub const FEES_PATH: &str = "/api/usage/subscription-fees";
pub const HEALTH_PATH: &str = "/health";

const UNREADABLE: &str = "요청 본문을 읽을 수 없습니다 (JSON 형식 오류)";

/// Everything a request needs.
#[derive(Clone)]
pub struct AppState {
    inner: Arc<Inner>,
}

struct Inner {
    db: Db,
    book: PriceBook,
    count_from: chrono::NaiveDate,
    worker_key: Secret,
    verifier: JwtVerifier,
}

impl std::fmt::Debug for AppState {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("AppState")
            .field("count_from", &self.inner.count_from)
            .field("verifier", &self.inner.verifier)
            .finish_non_exhaustive()
    }
}

impl AppState {
    pub fn new(
        db: Db,
        book: PriceBook,
        count_from: chrono::NaiveDate,
        worker_key: Secret,
        verifier: JwtVerifier,
    ) -> AppState {
        AppState {
            inner: Arc::new(Inner {
                db,
                book,
                count_from,
                worker_key,
                verifier,
            }),
        }
    }
}

/// The router with all routes, the per-request time limit and the log line.
pub fn router(state: AppState) -> Router {
    Router::new()
        .route(INGEST_PATH, post(ingest))
        .route(SUMMARY_PATH, get(summary_json))
        .route(CSV_PATH, get(summary_csv))
        .route(FEES_PATH, get(list_fees).post(save_fee))
        .route(HEALTH_PATH, get(health))
        .with_state(state)
        .layer(middleware::from_fn(move |req, next| {
            limit_time(REQUEST_TIMEOUT, req, next)
        }))
        .layer(middleware::from_fn(log_request))
}

/// Serves until `shutdown` completes, then stops accepting and lets running requests finish for
/// at most `grace`.
pub async fn serve(
    listener: TcpListener,
    app: Router,
    shutdown: impl Future<Output = ()> + Send + 'static,
    grace: Duration,
) -> std::io::Result<()> {
    let (stop_tx, mut stop_rx) = tokio::sync::watch::channel(false);
    let server = axum::serve(listener, app).with_graceful_shutdown(async move {
        shutdown.await;
        let _ = stop_tx.send(true);
    });
    let server = std::pin::pin!(server.into_future());
    let overdue = async move {
        let _ = stop_rx.wait_for(|stopped| *stopped).await;
        tokio::time::sleep(grace).await;
    };
    tokio::select! {
        result = server => result,
        () = overdue => {
            crate::log::warn("shutdown: requests still running after the grace period were cut off");
            Ok(())
        }
    }
}

/// A reason for the request's log line (never sent to the client).
#[derive(Clone)]
struct LogDetail(String);

async fn log_request(req: Request, next: Next) -> Response {
    let method = req.method().clone();
    let path = req.uri().path().to_string();
    let started = Instant::now();
    let response = next.run(req).await;
    let ms = started.elapsed().as_millis();
    let status = response.status().as_u16();
    let line = match response.extensions().get::<LogDetail>() {
        Some(LogDetail(why)) => format!("{method} {path} {status} {ms}ms ({why})"),
        None => format!("{method} {path} {status} {ms}ms"),
    };
    if status >= 500 {
        crate::log::error(&line);
    } else {
        crate::log::info(&line);
    }
    response
}

async fn limit_time(limit: Duration, req: Request, next: Next) -> Response {
    match tokio::time::timeout(limit, next.run(req)).await {
        Ok(response) => response,
        Err(_) => with_detail(
            error_response(StatusCode::SERVICE_UNAVAILABLE, None),
            "request timed out",
        ),
    }
}

fn with_detail(mut response: Response, why: &str) -> Response {
    response.extensions_mut().insert(LogDetail(why.to_string()));
    response
}

fn json_response<T: Serialize>(status: StatusCode, value: &T) -> Response {
    match serde_json::to_vec(value) {
        Ok(body) => (
            status,
            [(
                header::CONTENT_TYPE,
                HeaderValue::from_static("application/json"),
            )],
            body,
        )
            .into_response(),
        Err(_) => with_detail(
            error_response(StatusCode::INTERNAL_SERVER_ERROR, None),
            "response could not be written",
        ),
    }
}

#[derive(Serialize)]
struct ErrorBody<'a> {
    error: &'a str,
    #[serde(skip_serializing_if = "Option::is_none")]
    message: Option<&'a str>,
    #[serde(skip_serializing_if = "Option::is_none")]
    fields: Option<std::collections::BTreeMap<&'a str, &'a str>>,
}

fn reason(status: StatusCode) -> &'static str {
    status.canonical_reason().unwrap_or("Error")
}

/// `{"error": <reason phrase>, "message": ...}`; `message` only where Java sends one.
fn error_response(status: StatusCode, message: Option<&str>) -> Response {
    let body = ErrorBody {
        error: reason(status),
        message,
        fields: None,
    };
    json_response(status, &body)
}

fn api_error(e: &ApiError) -> Response {
    let status = StatusCode::from_u16(e.status).unwrap_or(StatusCode::INTERNAL_SERVER_ERROR);
    if status == StatusCode::BAD_REQUEST {
        let fields = (!e.fields.is_empty()).then(|| {
            e.fields
                .iter()
                .map(|(k, v)| (k.as_str(), v.as_str()))
                .collect()
        });
        return json_response(
            status,
            &ErrorBody {
                error: reason(status),
                message: Some(&e.message),
                fields,
            },
        );
    }
    let response = error_response(status, None);
    match e.detail() {
        Some(why) => with_detail(response, why),
        None => response,
    }
}

fn unauthorized(error: Option<&str>) -> Response {
    let challenge = match error {
        None => "Bearer".to_string(),
        Some(code) => format!("Bearer error=\"{code}\""),
    };
    let mut response = StatusCode::UNAUTHORIZED.into_response();
    if let Ok(v) = HeaderValue::from_str(&challenge) {
        response.headers_mut().insert(header::WWW_AUTHENTICATE, v);
    }
    response
}

fn forbidden_for_token() -> Response {
    let mut response = StatusCode::FORBIDDEN.into_response();
    response.headers_mut().insert(
        header::WWW_AUTHENTICATE,
        HeaderValue::from_static("Bearer error=\"insufficient_scope\""),
    );
    response
}

/// The admin check of the report routes: 401 / 503 / 403, or the claims.
async fn admin(state: &AppState, headers: &HeaderMap) -> Result<Claims, Box<Response>> {
    let Some(value) = headers.get(header::AUTHORIZATION) else {
        return Err(Box::new(unauthorized(None)));
    };
    let token = match value.to_str() {
        Ok(text) => bearer_token(text),
        Err(_) => Err(AuthError::Invalid),
    };
    let claims = match token {
        Ok(token) => state.inner.verifier.verify(token).await,
        Err(e) => Err(e),
    };
    let refused = match claims {
        Ok(c) if c.is_admin() => return Ok(c),
        Ok(_) => forbidden_for_token(),
        Err(AuthError::Missing) => unauthorized(None),
        Err(AuthError::Invalid) => unauthorized(Some("invalid_token")),
        Err(AuthError::Unavailable) => with_detail(
            error_response(StatusCode::SERVICE_UNAVAILABLE, None),
            "auth server public keys unavailable",
        ),
    };
    Err(Box::new(refused))
}

/// A header as Java's `getHeader` sees it: the first value, bytes as ISO-8859-1 characters.
fn header_latin1(headers: &HeaderMap, name: &str) -> Option<String> {
    headers
        .get(name)
        .map(|v| v.as_bytes().iter().map(|b| char::from(*b)).collect())
}

/// Spring reads `@RequestBody` only for `application/json` or `application/*+json`.
fn is_json(headers: &HeaderMap) -> bool {
    let Some(value) = headers
        .get(header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
    else {
        return false;
    };
    let media = value
        .split(';')
        .next()
        .unwrap_or("")
        .trim()
        .to_ascii_lowercase();
    media == "application/json" || (media.starts_with("application/") && media.ends_with("+json"))
}

/// The body up to `limit` bytes: 413 beyond it, 400 when it cannot be read.
async fn read_body(body: Body, limit: usize) -> Result<Bytes, Box<Response>> {
    match Limited::new(body, limit).collect().await {
        Ok(collected) => Ok(collected.to_bytes()),
        Err(e) if e.downcast_ref::<LengthLimitError>().is_some() => Err(Box::new(error_response(
            StatusCode::PAYLOAD_TOO_LARGE,
            Some("요청 본문이 너무 큽니다"),
        ))),
        Err(_) => Err(Box::new(error_response(
            StatusCode::BAD_REQUEST,
            Some(UNREADABLE),
        ))),
    }
}

fn now() -> DateTime<FixedOffset> {
    Utc::now().with_timezone(&SEOUL)
}

// ---- ingest ----

/// `ClaudeCodeUsageBatchRequest`'s constraints: `@NotBlank @Size(max = 100) machine`,
/// `@PositiveOrZero unreadableLines`, `@Size(max = 1000) events`.
fn validate_ingest(req: &IngestRequest) -> Vec<(String, String)> {
    let mut fields = Vec::new();
    match req.machine.as_deref() {
        None => fields.push(("machine".into(), "공백일 수 없습니다".into())),
        Some(m) if jstr::trim(m).is_empty() => {
            fields.push(("machine".into(), "공백일 수 없습니다".into()));
        }
        Some(m) if jstr::utf16_len(m) > 100 => {
            fields.push(("machine".into(), "크기가 0에서 100 사이여야 합니다".into()));
        }
        Some(_) => {}
    }
    if req.unreadable_lines.is_some_and(|n| n < 0) {
        fields.push((
            "unreadableLines".into(),
            "0보다 크거나 같아야 합니다".into(),
        ));
    }
    if req.events.as_ref().is_some_and(|e| e.len() > 1000) {
        fields.push(("events".into(), "크기가 0에서 1000 사이여야 합니다".into()));
    }
    fields
}

async fn ingest(State(state): State<AppState>, req: Request) -> Response {
    let (parts, body) = req.into_parts();
    let key = header_latin1(&parts.headers, "x-worker-api-key");
    if !worker_key_ok(key.as_deref(), &state.inner.worker_key) {
        return error_response(StatusCode::FORBIDDEN, None);
    }
    if !is_json(&parts.headers) {
        return error_response(StatusCode::UNSUPPORTED_MEDIA_TYPE, None);
    }
    let bytes = match read_body(body, INGEST_BODY_LIMIT).await {
        Ok(b) => b,
        Err(r) => return *r,
    };
    let Ok(request) = serde_json::from_slice::<IngestRequest>(&bytes) else {
        return error_response(StatusCode::BAD_REQUEST, Some(UNREADABLE));
    };
    let fields = validate_ingest(&request);
    if !fields.is_empty() {
        return api_error(&ApiError::validation(fields));
    }
    let received = request.events.as_ref().map_or(0, Vec::len);
    let machine = sanitize::machine(request.machine.as_deref()).unwrap_or_default();
    let clean = sanitize::sanitize(request.events);
    match state
        .inner
        .db
        .ingest(&machine, request.unreadable_lines, &clean)
        .await
    {
        Ok(counts) => json_response(
            StatusCode::OK,
            &IngestResponse {
                received: to_i32(received),
                inserted: to_i32(counts.inserted),
                updated: to_i32(counts.updated),
                skipped: to_i32(clean.skipped),
            },
        ),
        Err(e) => api_error(&ApiError::internal(e)),
    }
}

fn to_i32(n: usize) -> i32 {
    i32::try_from(n).unwrap_or(i32::MAX)
}

// ---- reports ----

/// Spring's `@RequestParam String`: percent-decoded, `+` = space, several values joined by `,`;
/// `None` when the parameter is absent.
fn query_param(query: Option<&str>, name: &str) -> Option<String> {
    let values: Vec<String> = query?
        .split('&')
        .filter_map(|pair| {
            let (k, v) = pair.split_once('=').unwrap_or((pair, ""));
            (decode(k) == name).then(|| decode(v))
        })
        .collect();
    (!values.is_empty()).then(|| values.join(","))
}

fn decode(text: &str) -> String {
    let bytes = text.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        match bytes[i] {
            b'+' => out.push(b' '),
            b'%' if i + 2 < bytes.len() => {
                match std::str::from_utf8(&bytes[i + 1..i + 3])
                    .ok()
                    .and_then(|h| u8::from_str_radix(h, 16).ok())
                {
                    Some(b) => {
                        out.push(b);
                        i += 2;
                    }
                    None => out.push(b'%'),
                }
            }
            b => out.push(b),
        }
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

async fn summary_json(State(state): State<AppState>, req: Request) -> Response {
    if let Err(r) = admin(&state, req.headers()).await {
        return *r;
    }
    let query = req.uri().query();
    let period = query_param(query, "period");
    let date = query_param(query, "date");
    let s = &state.inner;
    match summary::summary(
        &s.db,
        &s.book,
        s.count_from,
        period.as_deref(),
        date.as_deref(),
        now(),
    )
    .await
    {
        Ok(response) => json_response(StatusCode::OK, &response),
        Err(e) => api_error(&e),
    }
}

/// Spring's `ContentDisposition.attachment().filename(name, UTF_8)` for the ASCII names used here.
fn content_disposition(name: &str) -> String {
    format!("attachment; filename=\"=?UTF-8?Q?{name}?=\"; filename*=UTF-8''{name}")
}

async fn summary_csv(State(state): State<AppState>, req: Request) -> Response {
    if let Err(r) = admin(&state, req.headers()).await {
        return *r;
    }
    let query = req.uri().query();
    let period = query_param(query, "period");
    let date = query_param(query, "date");
    let s = &state.inner;
    match summary::csv(
        &s.db,
        &s.book,
        s.count_from,
        period.as_deref(),
        date.as_deref(),
        now(),
    )
    .await
    {
        Ok(file) => {
            let mut response = (StatusCode::OK, file.body).into_response();
            let headers = response.headers_mut();
            headers.insert(
                header::CONTENT_TYPE,
                HeaderValue::from_static("text/csv;charset=UTF-8"),
            );
            match HeaderValue::from_str(&content_disposition(&file.file_name)) {
                Ok(v) => {
                    headers.insert(header::CONTENT_DISPOSITION, v);
                }
                Err(_) => {
                    return api_error(&ApiError::internal("file name is not a header value"));
                }
            }
            response
        }
        Err(e) => api_error(&e),
    }
}

async fn list_fees(State(state): State<AppState>, headers: HeaderMap) -> Response {
    if let Err(r) = admin(&state, &headers).await {
        return *r;
    }
    match state.inner.db.fees().await {
        Ok(fees) => json_response(StatusCode::OK, &fees),
        Err(e) => api_error(&ApiError::internal(e)),
    }
}

/// `@Digits(integer = 10, fraction = 2)` as Hibernate Validator computes it
/// (`stripTrailingZeros`, then integer digits = precision - scale, fraction digits = max(scale,
/// 0)), from the digit text and the scale only: no arithmetic on the value, so an exponent like
/// `1e-2000000000` costs nothing.
pub fn fee_digits_ok(fee: &Dec) -> bool {
    let (precision, scale) = if fee.signum() == 0 {
        (1i64, 0i64)
    } else {
        let digits = fee.unscaled().magnitude().to_string();
        let zeros = digits.bytes().rev().take_while(|b| *b == b'0').count();
        let zeros = i64::try_from(zeros).unwrap_or(i64::MAX);
        let len = i64::try_from(digits.len()).unwrap_or(i64::MAX);
        (len - zeros, i64::from(fee.scale()) - zeros)
    };
    let integer = precision - scale;
    let fraction = scale.max(0);
    integer <= 10 && fraction <= 2
}

/// `SubscriptionFeeRequest`: `@NotNull effectiveFrom`, `@NotNull @DecimalMin("0", inclusive =
/// false) @Digits(integer = 10, fraction = 2) monthlyFee`.
pub fn validate_fee(req: &FeeRequest) -> Vec<(String, String)> {
    let mut fields = Vec::new();
    if req.effective_from.is_none() {
        fields.push(("effectiveFrom".into(), "널이어서는 안됩니다".into()));
    }
    match &req.monthly_fee {
        None => fields.push(("monthlyFee".into(), "널이어서는 안됩니다".into())),
        Some(fee) => {
            if fee.signum() <= 0 {
                fields.push(("monthlyFee".into(), "0보다 커야 합니다".into()));
            } else if !fee_digits_ok(fee) {
                fields.push((
                    "monthlyFee".into(),
                    "숫자 값이 한계를 초과합니다(<10 자리>.<2 자리> 예상)".into(),
                ));
            }
        }
    }
    fields
}

async fn save_fee(State(state): State<AppState>, req: Request) -> Response {
    let (parts, body) = req.into_parts();
    let claims = match admin(&state, &parts.headers).await {
        Ok(c) => c,
        Err(r) => return *r,
    };
    if !is_json(&parts.headers) {
        return error_response(StatusCode::UNSUPPORTED_MEDIA_TYPE, None);
    }
    let bytes = match read_body(body, FEE_BODY_LIMIT).await {
        Ok(b) => b,
        Err(r) => return *r,
    };
    let Ok(request) = serde_json::from_slice::<FeeRequest>(&bytes) else {
        return error_response(StatusCode::BAD_REQUEST, Some(UNREADABLE));
    };
    let fields = validate_fee(&request);
    if !fields.is_empty() {
        return api_error(&ApiError::validation(fields));
    }
    let (Some(effective_from), Some(fee)) = (request.effective_from, request.monthly_fee) else {
        return api_error(&ApiError::internal("validated fee request lost a field"));
    };
    // Java AuthContext.requireUserId: IllegalStateException (500) when no claim names the user
    let Some(user) = claims.user else {
        return api_error(&ApiError::internal("token names no user"));
    };
    match state
        .inner
        .db
        .save_fee(effective_from, &fee, &user, now())
        .await
    {
        Ok(view) => json_response(StatusCode::OK, &view),
        Err(e) => api_error(&ApiError::internal(e)),
    }
}

async fn health() -> Response {
    json_response(StatusCode::OK, &serde_json::json!({"status": "UP"}))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn query_params_decode_like_spring() {
        assert_eq!(query_param(None, "period"), None);
        assert_eq!(
            query_param(Some("period=day"), "period").as_deref(),
            Some("day")
        );
        assert_eq!(
            query_param(Some("a=1&period="), "period").as_deref(),
            Some("")
        );
        assert_eq!(query_param(Some("period"), "period").as_deref(), Some(""));
        assert_eq!(
            query_param(Some("period=a&period=b"), "period").as_deref(),
            Some("a,b")
        );
        assert_eq!(
            query_param(Some("date=2026%2F11%2F15+x"), "date").as_deref(),
            Some("2026/11/15 x")
        );
        assert_eq!(
            query_param(Some("date=%zz%4"), "date").as_deref(),
            Some("%zz%4")
        );
        assert_eq!(query_param(Some("dat%65=1"), "date").as_deref(), Some("1"));
    }

    #[test]
    fn fee_digits_follow_hibernate_digits_10_2() {
        let ok = |s: &str| fee_digits_ok(&Dec::parse(s).unwrap());
        for good in [
            "1234567890",
            "9999999999.99",
            "1.230",
            "0.01",
            "100E-2",
            "1E+9",
            "0",
            "1.2300000000000000000000",
        ] {
            assert!(ok(good), "{good}");
        }
        for bad in [
            "12345678901",
            "1.234",
            "0.001",
            "1E+10",
            "1e-2000000000",
            "1e2000000000",
            "-12345678901",
        ] {
            assert!(!ok(bad), "{bad}");
        }
    }

    #[test]
    fn huge_exponents_in_bodies_are_cheap() {
        let started = std::time::Instant::now();
        for v in [
            "1e2000000000",
            "1e-2000000000",
            "-1E+2147483647",
            "1E-2147483647",
        ] {
            let ingest = format!(
                r#"{{"machine":"pc","events":[{{"eventKey":"k","occurredAt":{v},"category":"DIRECT"}}]}}"#
            );
            let _ = serde_json::from_str::<IngestRequest>(&ingest);
            let fee = format!(r#"{{"effectiveFrom":"2026-11-01","monthlyFee":{v}}}"#);
            if let Ok(req) = serde_json::from_str::<FeeRequest>(&fee) {
                assert!(!validate_fee(&req).is_empty(), "{v}");
            }
        }
        assert!(started.elapsed() < std::time::Duration::from_secs(2));
    }

    #[test]
    fn content_disposition_matches_spring() {
        assert_eq!(
            content_disposition("claude-usage-month-2026-11-01.csv"),
            "attachment; filename=\"=?UTF-8?Q?claude-usage-month-2026-11-01.csv?=\"; \
             filename*=UTF-8''claude-usage-month-2026-11-01.csv"
        );
    }

    #[test]
    fn json_media_types_like_spring() {
        let mut h = HeaderMap::new();
        assert!(!is_json(&h));
        for (v, ok) in [
            ("application/json", true),
            ("application/json;charset=UTF-8", true),
            ("Application/JSON ; charset=utf-8", true),
            ("application/problem+json", true),
            ("text/plain", false),
            ("application/x-www-form-urlencoded", false),
        ] {
            h.insert(header::CONTENT_TYPE, HeaderValue::from_static(v));
            assert_eq!(is_json(&h), ok, "{v}");
        }
    }
}
