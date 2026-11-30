//! `usage-compare` against two in-process fake servers (127.0.0.1, OS-assigned ports): the
//! library driver for the cases, the real binary for exit codes and the token guarantee.

use axum::Router;
use axum::body::Body;
use axum::extract::Request;
use axum::http::{HeaderValue, StatusCode};
use axum::response::Response;
use chrono::{DateTime, FixedOffset, NaiveDate};
use netis_usage_rs::assemble::CSV_HEADER;
use netis_usage_rs::compare::{self, Config, Parsed};
use netis_usage_rs::config::Secret;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tokio::net::TcpListener;

const TOKEN: &str = "fake-token-abc123-never-print";
const JAVA: u8 = 0;
const RUST: u8 = 1;

/// What a fake server sees of a request.
struct Req {
    path: String,
    period: String,
    date: String,
    auth: Option<String>,
}

#[derive(Clone)]
struct Reply {
    status: u16,
    headers: Vec<(&'static str, String)>,
    body: Vec<u8>,
}

type Handler = Arc<dyn Fn(&Req) -> Reply + Send + Sync>;

#[derive(Clone)]
struct Fake {
    base: String,
    hits: Arc<AtomicUsize>,
    /// `path?query` of every request, in order.
    log: Arc<Mutex<Vec<String>>>,
}

async fn spawn(handler: Handler) -> Fake {
    let hits = Arc::new(AtomicUsize::new(0));
    let counter = hits.clone();
    let log = Arc::new(Mutex::new(Vec::new()));
    let seen = log.clone();
    let app = Router::new().fallback(move |request: Request| {
        let handler = handler.clone();
        let counter = counter.clone();
        let seen = seen.clone();
        async move {
            counter.fetch_add(1, Ordering::SeqCst);
            let query = request.uri().query().unwrap_or("").to_string();
            seen.lock()
                .unwrap()
                .push(format!("{}?{query}", request.uri().path()));
            let param = |name: &str| {
                query
                    .split('&')
                    .find_map(|p| p.strip_prefix(&format!("{name}=")))
                    .unwrap_or("")
                    .to_string()
            };
            let req = Req {
                path: request.uri().path().to_string(),
                period: param("period"),
                date: param("date"),
                auth: request
                    .headers()
                    .get("authorization")
                    .and_then(|v| v.to_str().ok())
                    .map(str::to_string),
            };
            // The handlers are plain functions; a slow one must not stall the runtime.
            let reply = tokio::task::spawn_blocking(move || handler(&req))
                .await
                .unwrap();
            let mut response = Response::new(Body::from(reply.body));
            *response.status_mut() = StatusCode::from_u16(reply.status).unwrap();
            for (k, v) in reply.headers {
                response
                    .headers_mut()
                    .insert(k, HeaderValue::from_str(&v).unwrap());
            }
            response
        }
    });
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let port = listener.local_addr().unwrap().port();
    tokio::spawn(async move {
        axum::serve(listener, app).await.unwrap();
    });
    Fake {
        base: format!("http://127.0.0.1:{port}"),
        hits,
        log,
    }
}

fn now() -> DateTime<FixedOffset> {
    DateTime::parse_from_rfc3339("2026-11-15T12:00:00+09:00").unwrap()
}

fn d(text: &str) -> NaiveDate {
    NaiveDate::parse_from_str(text, "%Y-%m-%d").unwrap()
}

/// The fixed "today" of these fakes: Sunday 2026-11-15.
fn is_current(period: &str, date: &str) -> bool {
    match period {
        "day" => date == "2026-11-15",
        "week" => ("2026-11-09"..="2026-11-15").contains(&date),
        _ => date.starts_with("2026-11"),
    }
}

/// A realistic reply; `side` only changes the fields that depend on "now" in an in-progress period.
fn standard(r: &Req, side: u8) -> Reply {
    if r.auth.as_deref() != Some(&format!("Bearer {TOKEN}")) {
        return Reply {
            status: 401,
            headers: vec![],
            body: vec![],
        };
    }
    let current = is_current(&r.period, &r.date);
    if r.path == "/api/usage/summary.csv" {
        let body = format!(
            "{CSV_HEADER}{} 00:00,SYMPHONY,claude-x,10,20,0,0,5,0.1234\n",
            r.date
        );
        return Reply {
            status: 200,
            headers: vec![
                ("content-type", "text/csv;charset=UTF-8".into()),
                (
                    "content-disposition",
                    format!(
                        "attachment; filename*=UTF-8''claude-usage-{}-{}.csv",
                        r.period, r.date
                    ),
                ),
            ],
            body: body.into_bytes(),
        };
    }
    let n = if current { u32::from(side) + 1 } else { 0 };
    let body = format!(
        r#"{{"period":"{p}","date":"{date}","start":"{date}T00:00:00+09:00","end":"{date}T23:59:59+09:00","countFrom":"2026-10-01","inProgress":{current},"tokens":{{"input":10,"output":20}},"cost":12.3400,"byCategory":[{{"category":"SYMPHONY","cost":12.3400}},{{"category":"DIRECT","cost":0.0000}}],"byModel":[],"feeConfigured":true,"feeMissing":false,"feeShare":{n}.5000,"fullPeriodFeeShare":9.0000,"ratio":{n}.25,"previous":{{"start":"{date}T00:00:00+09:00","until":"{date}T0{n}:00:00+09:00","cost":{n}.0000,"feeShare":{n}.1000,"ratio":{n}.50}},"series":[{{"at":"{date}T00:00:00+09:00","cost":12.3400}}],"coverage":{{"collectors":[],"earliestEventAt":null,"unpricedModels":[]}}}}"#,
        p = r.period,
        date = r.date,
    );
    Reply {
        status: 200,
        headers: vec![("content-type", "application/json".into())],
        body: body.into_bytes(),
    }
}

fn plain(side: u8) -> Handler {
    Arc::new(move |r| standard(r, side))
}

/// `standard`, then `edit` on the reply.
fn edited(side: u8, edit: impl Fn(&Req, &mut Reply) + Send + Sync + 'static) -> Handler {
    Arc::new(move |r| {
        let mut reply = standard(r, side);
        edit(r, &mut reply);
        reply
    })
}

fn fixed(status: u16, body: &[u8]) -> Handler {
    let body = body.to_vec();
    Arc::new(move |_| Reply {
        status,
        headers: vec![("content-type", "application/json".into())],
        body: body.clone(),
    })
}

fn config(java: &Fake, rust: &Fake) -> Config {
    Config {
        java: java.base.clone(),
        rust: rust.base.clone(),
        token: Secret::new(TOKEN.to_string()),
        from: d("2026-11-01"),
        to: d("2026-11-15"),
        now: now(),
        timeout: Duration::from_secs(10),
        verbose: false,
    }
}

async fn run(cfg: &Config) -> (i32, String, String) {
    let (mut out, mut err) = (Vec::new(), Vec::new());
    let code = compare::run(cfg, &mut out, &mut err).await;
    (
        code,
        String::from_utf8_lossy(&out).into_owned(),
        String::from_utf8_lossy(&err).into_owned(),
    )
}

// 14 closed days + 2 closed weeks, two paths each, plus the current day, week and month with
// two paths each.
const ITEMS: usize = (14 + 2) * 2 + 3 * 2;

#[tokio::test]
async fn identical_is_zero_exit() {
    let (java, rust) = (spawn(plain(JAVA)).await, spawn(plain(JAVA)).await);
    let (code, out, err) = run(&config(&java, &rust)).await;
    assert_eq!(code, 0, "out: {out}\nerr: {err}");
    assert!(
        out.contains(&format!("{ITEMS} compared, {ITEMS} equal, 0 different")),
        "{out}"
    );
    assert!(
        out.contains(
            "closed periods: day 14, week 2, month 0; in progress: day 1, week 1, month 1"
        ),
        "{out}"
    );
    assert_eq!(java.hits.load(Ordering::SeqCst), ITEMS);
    assert_eq!(rust.hits.load(Ordering::SeqCst), ITEMS);
}

#[tokio::test]
async fn one_byte_difference_is_reported_with_period_and_path() {
    let java = spawn(plain(JAVA)).await;
    let rust = spawn(edited(JAVA, |r, reply| {
        if r.path.ends_with(".csv") && r.date == "2026-11-03" && r.period == "day" {
            let at = reply.body.len() - 3;
            reply.body[at] = b'9';
        }
    }))
    .await;
    let (code, out, _) = run(&config(&java, &rust)).await;
    assert_eq!(code, 1, "{out}");
    assert!(out.contains("day 2026-11-03"), "{out}");
    assert!(out.contains("/api/usage/summary.csv"), "{out}");
    assert!(
        out.contains(&format!("offset {}", CSV_HEADER.len() + 51)),
        "{out}"
    );
    assert!(out.contains("0.1294") && out.contains("0.1234"), "{out}");
    assert!(
        out.contains(&format!(
            "{ITEMS} compared, {} equal, 1 different",
            ITEMS - 1
        )),
        "{out}"
    );
    assert_eq!(out.matches("DIFFERENT").count(), 1, "{out}");
}

#[tokio::test]
async fn in_progress_period_ignores_now_dependent_fields() {
    // Java and Rust answer the current day, week and month with different feeShare, ratio and
    // previous.{until,cost,feeShare,ratio}: those depend on "now".
    let (java, rust) = (spawn(plain(JAVA)).await, spawn(plain(RUST)).await);
    let (code, out, err) = run(&config(&java, &rust)).await;
    assert_eq!(code, 0, "out: {out}\nerr: {err}");

    // Everything else is still compared: a different token count in the current week fails.
    let rust = spawn(edited(RUST, |r, reply| {
        if r.period == "week" && !r.path.ends_with(".csv") {
            let text = String::from_utf8(reply.body.clone()).unwrap();
            reply.body = text.replace(r#""input":10"#, r#""input":11"#).into_bytes();
        }
    }))
    .await;
    let (code, out, _) = run(&config(&java, &rust)).await;
    assert_eq!(code, 1, "{out}");
    assert!(out.contains("week 2026-11-09 (in progress)"), "{out}");
    assert!(out.contains("field tokens"), "{out}");
    assert!(!out.contains("feeShare"), "{out}");

    // So does a field that is only missing on one side.
    let rust = spawn(edited(RUST, |r, reply| {
        if r.period == "day" && !r.path.ends_with(".csv") && r.date == "2026-11-15" {
            let text = String::from_utf8(reply.body.clone()).unwrap();
            reply.body = text.replace(r#""feeConfigured":true,"#, "").into_bytes();
        }
    }))
    .await;
    let (code, out, _) = run(&config(&java, &rust)).await;
    assert_eq!(code, 1, "{out}");
    assert!(out.contains("feeConfigured"), "{out}");
}

#[tokio::test]
async fn in_progress_csv_is_compared_in_full() {
    let java = spawn(plain(JAVA)).await;
    let rust = spawn(edited(JAVA, |r, reply| {
        if r.period == "month" && r.path.ends_with(".csv") {
            reply.body.extend_from_slice(b"extra\n");
        }
    }))
    .await;
    let (code, out, _) = run(&config(&java, &rust)).await;
    assert_eq!(code, 1, "{out}");
    assert!(out.contains("month 2026-11-01 (in progress)"), "{out}");
}

#[tokio::test]
async fn header_and_status_differences_are_failures() {
    let java = spawn(plain(JAVA)).await;
    let rust = spawn(edited(JAVA, |r, reply| {
        if r.path.ends_with(".csv") && r.date == "2026-11-02" && r.period == "day" {
            reply.headers[1].1 = "attachment; filename*=UTF-8''other.csv".into();
        }
        if !r.path.ends_with(".csv") && r.date == "2026-11-04" && r.period == "day" {
            reply.status = 400;
        }
    }))
    .await;
    let (code, out, _) = run(&config(&java, &rust)).await;
    assert_eq!(code, 1, "{out}");
    assert!(out.contains("Content-Disposition"), "{out}");
    assert!(out.contains("status java 200, rust 400"), "{out}");
    assert!(out.contains("2 different"), "{out}");
}

#[tokio::test]
async fn token_never_printed() {
    // The bodies echo the Authorization header and differ, so the excerpt would carry the token
    // if nothing stopped it.
    let echo = |suffix: &'static str| {
        edited(JAVA, move |r, reply| {
            if r.path.ends_with(".csv") && r.date == "2026-11-03" {
                reply.body = format!(
                    "{CSV_HEADER}echo {}{suffix}\n",
                    r.auth.clone().unwrap_or_default()
                )
                .into_bytes();
            }
        })
    };
    let java = spawn(echo("")).await;
    let rust = spawn(echo("!")).await;
    let mut cfg = config(&java, &rust);
    cfg.verbose = true;
    let (code, out, err) = run(&cfg).await;
    assert_eq!(code, 1, "{out}");
    assert!(out.contains("day 2026-11-03"), "{out}");
    for text in [&out, &err] {
        assert!(!text.contains(TOKEN), "{text}");
        assert!(!text.to_lowercase().contains("bearer fake"), "{text}");
    }
}

#[tokio::test]
async fn server_error_is_a_failure_not_a_match() {
    // Both sides answer 500 for everything: equal bodies, still not a match.
    let broken = fixed(500, br#"{"error":"Internal Server Error"}"#);
    let (java, rust) = (spawn(broken.clone()).await, spawn(broken).await);
    let (code, out, err) = run(&config(&java, &rust)).await;
    assert_eq!(code, 2, "out: {out}\nerr: {err}");
    assert!(err.contains("server error"), "{err}");
    assert!(!out.contains("0 different"), "{out}");
    // Stopped at the first one.
    assert_eq!(java.hits.load(Ordering::SeqCst), 1);

    // One side broken, the other fine: also a failure.
    let up = spawn(plain(JAVA)).await;
    let down = spawn(fixed(503, b"")).await;
    let (code, _, err) = run(&config(&up, &down)).await;
    assert_eq!(code, 2, "{err}");
    assert!(err.contains("rust"), "{err}");

    // An unreachable server is a failure too.
    let free = {
        let l = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        l.local_addr().unwrap().port()
    };
    let mut cfg = config(&up, &up);
    cfg.rust = format!("http://127.0.0.1:{free}");
    let (code, _, err) = run(&cfg).await;
    assert_eq!(code, 2, "{err}");
    assert!(err.contains("rust"), "{err}");
}

#[tokio::test]
async fn auth_failure_is_reported_once() {
    let denied = fixed(403, b"");
    let (java, rust) = (spawn(denied.clone()).await, spawn(denied).await);
    let (code, out, err) = run(&config(&java, &rust)).await;
    assert_eq!(code, 2, "{out}");
    assert_eq!(err.matches("auth failure").count(), 1, "{err}");
    assert_eq!(java.hits.load(Ordering::SeqCst), 1);
    assert!(!out.contains("DIFFERENT"), "{out}");
}

#[tokio::test]
async fn slow_server_times_out_as_a_failure() {
    let hang = spawn(Arc::new(|_| {
        std::thread::sleep(Duration::from_millis(1500));
        Reply {
            status: 200,
            headers: vec![],
            body: vec![],
        }
    }))
    .await;
    let up = spawn(plain(JAVA)).await;
    let mut cfg = config(&hang, &up);
    cfg.timeout = Duration::from_millis(300);
    let (code, _, err) = run(&cfg).await;
    assert_eq!(code, 2, "{err}");
    assert!(err.contains("timed out"), "{err}");
}

fn args(list: &[&str]) -> Vec<String> {
    list.iter().map(|s| (*s).to_string()).collect()
}

fn parsed(list: &[&str], token: Option<&'static str>) -> Result<Parsed, String> {
    let env = move |name: &str| {
        if name == "CMP_TOKEN" {
            token.map(str::to_string)
        } else {
            None
        }
    };
    compare::parse_args(&args(list), &env, now())
}

#[test]
fn arguments_defaults_and_errors() {
    let ok = [
        "--java",
        "http://a:1",
        "--rust",
        "http://b:2/",
        "--token-env",
        "CMP_TOKEN",
    ];
    let Ok(Parsed::Run(cfg)) = parsed(&ok, Some("t")) else {
        panic!("expected a run");
    };
    assert_eq!(cfg.from, d("2026-10-01"), "count-from default");
    assert_eq!(cfg.to, d("2026-11-15"), "today in +09:00");
    assert_eq!(cfg.rust, "http://b:2", "trailing slash dropped");

    let missing = parsed(&ok, None).err().unwrap();
    assert!(missing.contains("CMP_TOKEN"), "{missing}");
    let empty = parsed(&ok, Some("  ")).err().unwrap();
    assert!(empty.contains("CMP_TOKEN"), "{empty}");

    let https = [
        "--java",
        "https://a",
        "--rust",
        "http://b",
        "--token-env",
        "CMP_TOKEN",
    ];
    let e = parsed(&https, Some("t")).err().unwrap();
    assert!(e.contains("https"), "{e}");
    assert!(
        parsed(&["--java", "http://a"], Some("t")).is_err(),
        "--rust and --token-env are required"
    );
    let base = [
        "--java",
        "http://a",
        "--rust",
        "http://b",
        "--token-env",
        "CMP_TOKEN",
    ];
    let with = |extra: &[&str]| {
        let mut v: Vec<&str> = base.to_vec();
        v.extend_from_slice(extra);
        parsed(&v, Some("t"))
    };
    assert!(with(&["--from", "2026-11-10", "--to", "2026-11-01"]).is_err());
    assert!(with(&["--from", "nope"]).is_err());
    assert!(with(&["--bogus"]).is_err());
    assert!(matches!(parsed(&["--help"], None), Ok(Parsed::Help)));
    assert!(
        compare::HELP.contains("new usage events"),
        "the limitation is documented"
    );
}

// ---- the real binary ----

async fn binary(
    java: &Fake,
    rust: &Fake,
    extra: &[&str],
    token_env: Option<&str>,
) -> (i32, String, String) {
    let mut cmd = std::process::Command::new(env!("CARGO_BIN_EXE_usage-compare"));
    cmd.args([
        "--java",
        &java.base,
        "--rust",
        &rust.base,
        "--token-env",
        "CMP_TEST_TOKEN",
    ])
    .args(["--from", "2026-10-01", "--to", "2026-10-03"])
    .args(extra)
    .env_remove("CMP_TEST_TOKEN");
    if let Some(value) = token_env {
        cmd.env("CMP_TEST_TOKEN", value);
    }
    // The fakes run on this runtime: the child must not block it.
    let output = tokio::task::spawn_blocking(move || cmd.output().expect("run usage-compare"))
        .await
        .unwrap();
    (
        output.status.code().expect("exit code"),
        String::from_utf8_lossy(&output.stdout).into_owned(),
        String::from_utf8_lossy(&output.stderr).into_owned(),
    )
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn binary_exit_codes_and_no_token_in_output() {
    let (java, rust) = (spawn(plain(JAVA)).await, spawn(plain(JAVA)).await);
    // 3 days + 1 week + 1 month, two paths each.
    let (code, out, err) = binary(&java, &rust, &["--verbose"], Some(TOKEN)).await;
    assert_eq!(code, 0, "out: {out}\nerr: {err}");
    assert!(out.contains("10 compared, 10 equal, 0 different"), "{out}");
    assert!(!out.contains(TOKEN) && !err.contains(TOKEN));

    // One closed day differs in Rust, and the bodies echo the token: exit 1, no token.
    let echoing = spawn(edited(JAVA, |r, reply| {
        if r.path.ends_with(".csv") && r.date == "2026-10-02" && r.period == "day" {
            reply.body =
                format!("{CSV_HEADER}echo {}\n", r.auth.clone().unwrap_or_default()).into_bytes();
        }
    }))
    .await;
    let (code, out, err) = binary(&java, &echoing, &[], Some(TOKEN)).await;
    assert_eq!(code, 1, "out: {out}\nerr: {err}");
    assert!(out.contains("day 2026-10-02"), "{out}");
    assert!(!out.contains(TOKEN) && !err.contains(TOKEN), "{out}{err}");

    // Missing token variable: exit 2, names the variable only; no request is made.
    let before = java.hits.load(Ordering::SeqCst);
    let (code, out, err) = binary(&java, &rust, &[], None).await;
    assert_eq!(code, 2, "{out}{err}");
    assert!(err.contains("CMP_TEST_TOKEN"), "{err}");
    assert_eq!(java.hits.load(Ordering::SeqCst), before);

    // Auth failure: exit 2.
    let denied = spawn(fixed(401, b"")).await;
    let (code, out, err) = binary(&denied, &rust, &[], Some(TOKEN)).await;
    assert_eq!(code, 2, "{out}{err}");
    assert!(!out.contains(TOKEN) && !err.contains(TOKEN));

    // A server error: exit 2.
    let broken = spawn(fixed(500, b"{}")).await;
    let (code, out, err) = binary(&java, &broken, &[], Some(TOKEN)).await;
    assert_eq!(code, 2, "{out}{err}");
}

#[test]
fn binary_help_exits_zero() {
    let output = std::process::Command::new(env!("CARGO_BIN_EXE_usage-compare"))
        .arg("--help")
        .output()
        .unwrap();
    assert_eq!(output.status.code(), Some(0));
    assert!(String::from_utf8_lossy(&output.stdout).contains("--token-env"));
}

// ---- fix round 1: a run must not say "all equal" without proving something ----

fn replace_in_body(reply: &mut Reply, from: &str, to: &str) {
    let text = String::from_utf8(reply.body.clone()).unwrap();
    assert!(text.contains(from), "{from} not in {text}");
    reply.body = text.replacen(from, to, 1).into_bytes();
}

fn is_summary(r: &Req) -> bool {
    !r.path.ends_with(".csv")
}

#[tokio::test]
async fn closed_period_differing_only_in_a_now_dependent_field_is_reported() {
    let java = spawn(plain(JAVA)).await;
    let rust = spawn(edited(JAVA, |r, reply| {
        if is_summary(r) && r.period == "day" && r.date == "2026-11-03" {
            replace_in_body(reply, r#""feeShare":0.5000"#, r#""feeShare":0.6000"#);
        }
    }))
    .await;
    let (code, out, _) = run(&config(&java, &rust)).await;
    assert_eq!(code, 1, "{out}");
    assert!(
        out.contains("day 2026-11-03") && out.contains("offset"),
        "{out}"
    );
    assert!(out.contains("0.6000"), "{out}");
}

#[tokio::test]
async fn in_progress_scale_difference_in_a_compared_field_is_reported() {
    let java = spawn(plain(JAVA)).await;
    let rust = spawn(edited(RUST, |r, reply| {
        if is_summary(r) && r.period == "day" && r.date == "2026-11-15" {
            replace_in_body(reply, r#""cost":12.3400,"#, r#""cost":12.34,"#);
        }
    }))
    .await;
    let (code, out, _) = run(&config(&java, &rust)).await;
    assert_eq!(code, 1, "{out}");
    assert!(
        out.contains("day 2026-11-15 (in progress)") && out.contains("field cost"),
        "{out}"
    );
}

#[tokio::test]
async fn masked_field_null_on_one_side_is_a_difference() {
    // Whether `ratio` is null does not depend on "now" (fee history and gaps decide it).
    let java = spawn(plain(JAVA)).await;
    let rust = spawn(edited(RUST, |r, reply| {
        if is_summary(r) && r.period == "day" && r.date == "2026-11-15" {
            replace_in_body(reply, r#""ratio":2.25,"#, r#""ratio":null,"#);
        }
    }))
    .await;
    let (code, out, _) = run(&config(&java, &rust)).await;
    assert_eq!(code, 1, "{out}");
    assert!(out.contains("field ratio"), "{out}");
}

#[tokio::test]
async fn sides_disagreeing_about_in_progress_is_a_difference() {
    let java = spawn(plain(RUST)).await;
    let rust = spawn(edited(RUST, |r, reply| {
        if is_summary(r) && r.period == "day" && r.date == "2026-11-15" {
            replace_in_body(reply, r#""inProgress":true"#, r#""inProgress":false"#);
        }
    }))
    .await;
    let (code, out, _) = run(&config(&java, &rust)).await;
    assert_eq!(code, 1, "{out}");
    assert!(out.contains("inProgress differs"), "{out}");
}

#[tokio::test]
async fn nothing_is_masked_for_a_closed_period_both_sides_call_in_progress() {
    // The mask follows the answers and the clock together: here both sides claim a finished day
    // is in progress and also differ in feeShare. That must not pass quietly.
    let claim = |fee: &'static str| {
        edited(JAVA, move |r, reply| {
            if is_summary(r) && r.period == "day" && r.date == "2026-11-03" {
                replace_in_body(reply, r#""inProgress":false"#, r#""inProgress":true"#);
                replace_in_body(reply, r#""feeShare":0.5000"#, fee);
            }
        })
    };
    let java = spawn(claim(r#""feeShare":0.5000"#)).await;
    let rust = spawn(claim(r#""feeShare":0.6000"#)).await;
    let (code, out, err) = run(&config(&java, &rust)).await;
    assert_eq!(code, 2, "{out}{err}");
    assert!(err.contains("inProgress"), "{err}");
}

#[tokio::test]
async fn empty_and_only_in_progress_ranges_are_not_a_match() {
    let (java, rust) = (spawn(plain(JAVA)).await, spawn(plain(JAVA)).await);
    // Nothing has started yet.
    let mut cfg = config(&java, &rust);
    cfg.from = d("2026-12-01");
    cfg.to = d("2026-12-31");
    let (code, out, err) = run(&cfg).await;
    assert_eq!(code, 2, "{out}{err}");
    assert!(err.contains("no finished period"), "{err}");
    // Only today: every period is still in progress.
    let mut cfg = config(&java, &rust);
    cfg.from = d("2026-11-15");
    cfg.to = d("2026-11-15");
    let (code, out, err) = run(&cfg).await;
    assert_eq!(code, 2, "{out}{err}");
    assert!(err.contains("no finished period"), "{err}");
    assert!(
        out.contains("closed periods: day 0, week 0, month 0; in progress: day 1, week 1, month 1"),
        "{out}"
    );
}

#[tokio::test]
async fn an_answer_that_is_not_the_summary_never_counts_as_equal() {
    let page = |body: &'static [u8]| -> Handler {
        Arc::new(move |_| Reply {
            status: 200,
            headers: vec![("content-type", "application/json".into())],
            body: body.to_vec(),
        })
    };
    for body in [
        &b"{}"[..],
        b"",
        b"<html><body>Please sign in</body></html>",
        b"[]",
    ] {
        let (java, rust) = (spawn(page(body)).await, spawn(page(body)).await);
        let (code, out, err) = run(&config(&java, &rust)).await;
        assert_eq!(code, 2, "{body:?}: {out}{err}");
        assert!(err.contains("invalid answer"), "{err}");
    }
    // A summary of another period (right shape, wrong date), the same on both sides.
    let wrong_date = || {
        edited(JAVA, |r, reply| {
            if is_summary(r) && r.period == "day" {
                let from = format!(r#""date":"{}""#, r.date);
                replace_in_body(reply, &from, r#""date":"2020-01-01""#);
            }
        })
    };
    let (java, rust) = (spawn(wrong_date()).await, spawn(wrong_date()).await);
    let (code, out, err) = run(&config(&java, &rust)).await;
    assert_eq!(code, 2, "{out}{err}");
    assert!(err.contains("date"), "{err}");
    // A csv without the header line.
    let headless = || {
        edited(JAVA, |r, reply| {
            if !is_summary(r) {
                reply.body = b"<html>sign in</html>".to_vec();
            }
        })
    };
    let (java, rust) = (spawn(headless()).await, spawn(headless()).await);
    let (code, out, err) = run(&config(&java, &rust)).await;
    assert_eq!(code, 2, "{out}{err}");
    assert!(err.contains("header"), "{err}");
}

#[tokio::test]
async fn requests_carry_the_period_start_for_finished_periods_and_today_for_the_current_one() {
    let pair = |q: &str| {
        vec![
            format!("/api/usage/summary?{q}"),
            format!("/api/usage/summary.csv?{q}"),
        ]
    };
    let (java, rust) = (spawn(plain(JAVA)).await, spawn(plain(JAVA)).await);
    // Finished days, week (Monday 10-26) and month (October), then the running month.
    let mut cfg = config(&java, &rust);
    cfg.from = d("2026-10-31");
    cfg.to = d("2026-11-01");
    let (code, out, err) = run(&cfg).await;
    assert_eq!(code, 0, "{out}{err}");
    let expected: Vec<String> = [
        "period=day&date=2026-10-31",
        "period=day&date=2026-11-01",
        "period=week&date=2026-10-26",
        "period=month&date=2026-10-01",
        "period=month&date=2026-11-15",
    ]
    .iter()
    .flat_map(|q| pair(q))
    .collect();
    assert_eq!(*java.log.lock().unwrap(), expected);
    assert_eq!(*rust.log.lock().unwrap(), expected);

    // The running day and week are asked for with today's date.
    let (java, rust) = (spawn(plain(JAVA)).await, spawn(plain(JAVA)).await);
    let mut cfg = config(&java, &rust);
    cfg.from = d("2026-11-14");
    cfg.to = d("2026-11-15");
    let (code, out, err) = run(&cfg).await;
    assert_eq!(code, 0, "{out}{err}");
    let expected: Vec<String> = [
        "period=day&date=2026-11-14",
        "period=day&date=2026-11-15",
        "period=week&date=2026-11-15",
        "period=month&date=2026-11-15",
    ]
    .iter()
    .flat_map(|q| pair(q))
    .collect();
    assert_eq!(*java.log.lock().unwrap(), expected);
}

#[test]
fn the_same_address_for_both_sides_is_refused() {
    for (a, b) in [("http://h:1", "http://h:1"), ("http://H:1/", "http://h:1")] {
        let list = ["--java", a, "--rust", b, "--token-env", "CMP_TOKEN"];
        let e = parsed(&list, Some("t")).err().expect("refused");
        assert!(e.contains("same"), "{e}");
    }
}
