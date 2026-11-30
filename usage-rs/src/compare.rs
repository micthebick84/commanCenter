//! `usage-compare`: fetches the usage summary (`/api/usage/summary` and `/api/usage/summary.csv`)
//! from the Java API and from this service and compares the answers. It is the gate for moving
//! the report screens to the Rust service. The binary (`src/bin/usage_compare.rs`) only parses
//! the process arguments and calls [`run`].
//!
//! What is compared, per period (day, ISO week, month) between `--from` and `--to`:
//! - a finished period: status, `Content-Type` (and `Content-Disposition` for the csv) and the
//!   whole body, byte for byte;
//! - the period in progress (the one holding "now"): the same, except that the summary JSON is
//!   compared field by field without the fields that are a function of "now": see
//!   [`NOW_DEPENDENT_TOP`] and [`NOW_DEPENDENT_PREVIOUS`]. The csv has no such column and is
//!   compared in full.
//!
//! Plain `http://` only (the crate has no TLS stack). The token comes from an environment
//! variable and is never printed: not in messages, not in excerpts (any occurrence in a body is
//! replaced before it is shown).

use crate::assemble::CSV_HEADER;
use crate::config::Secret;
use crate::contract;
use crate::http::{CSV_PATH, SUMMARY_PATH};
use crate::period::{self, Period, SEOUL, Unit, format_date};
use chrono::{DateTime, FixedOffset, NaiveDate};
use http_body_util::{BodyExt, Empty, Limited};
use hyper::body::Bytes;
use hyper::header::{self, HeaderValue};
use hyper::{Method, Request};
use hyper_util::client::legacy::Client;
use hyper_util::client::legacy::connect::HttpConnector;
use hyper_util::rt::TokioExecutor;
use serde_json::value::RawValue;
use std::collections::BTreeMap;
use std::io::Write;
use std::time::Duration;

/// Top-level summary fields left out for an in-progress period. Java computes the fee share over
/// the elapsed window [start, now) in nanoseconds (`SubscriptionFeeShare.between` with
/// `UsageSummaryService.costWindow`), and `ratio` is cost / that share.
pub const NOW_DEPENDENT_TOP: [&str; 2] = ["feeShare", "ratio"];
/// `previous.*` fields left out: while the period is in progress the previous period is cut at
/// start + the elapsed time (`UsagePeriod.previousComparable`), so `until` and everything computed
/// over that window (cost, fee share, ratio) move with "now".
pub const NOW_DEPENDENT_PREVIOUS: [&str; 4] = ["until", "cost", "feeShare", "ratio"];

/// A response body larger than this is a failure.
const MAX_BODY_BYTES: usize = 64 * 1024 * 1024;
/// Per-request time limit unless `--timeout-secs` says otherwise.
pub const DEFAULT_TIMEOUT: Duration = Duration::from_secs(30);

pub const HELP: &str = "\
usage-compare: compares the usage summary of the Java API with the Rust service.

USAGE
  usage-compare --java <base> --rust <base> --token-env <NAME> [options]

REQUIRED
  --java <base>       base URL of the Java API, e.g. http://host:8090 (plain http only)
  --rust <base>       base URL of the Rust service, e.g. http://host:8095
  --token-env <NAME>  name of the environment variable holding an admin bearer token; the
                      token is never printed

OPTIONS
  --from <date>       first day to cover, YYYY-MM-DD (default: the service's count-from date)
  --to <date>         last day to cover (default: today in +09:00)
  --timeout-secs <n>  time limit per request, default 30
  -v, --verbose       one line per compared item (default: differences and a summary)
  -h, --help          this text

WHAT IS COMPARED
  Every day, ISO week and month that touches --from..--to is requested from both services as
  GET <base>/api/usage/summary?period=<day|week|month>&date=<YYYY-MM-DD> and
  GET <base>/api/usage/summary.csv?period=...&date=... (date = first day of the period; for the
  period in progress, today).
  Finished periods: status, Content-Type, Content-Disposition (csv) and the body must be
  identical bytes. The period in progress: the same, but the summary JSON leaves out the fields
  that depend on the clock (feeShare, ratio, previous.until, previous.cost, previous.feeShare,
  previous.ratio; for those only whether it is null is compared); every other field and the whole csv
  are compared. The mask applies only when both answers say inProgress=true.
  Every 200 answer must be what was asked for (non-empty; the summary names the requested
  period and date; the csv starts with its header line), else the run stops with exit 2.
  A difference prints the period, the path, the byte offset of the first difference and about
  40 bytes of each side.

LIMITATION
  The two requests are made one after the other, not at the same instant. If new usage events
  arrive between them (or between the first and the last request of a run), an in-progress
  period, and a finished period the events still land in, can differ without either service
  being wrong. Run it while the collectors are quiet, or run it again before believing a
  difference in a recent period. Clock differences between the machines also matter near
  midnight (+09:00). A period is treated as finished or in progress by this machine's clock.

EXIT CODES
  0  everything compared is equal and at least one finished period was compared
  1  at least one difference
  2  usage, configuration or transport problem: bad arguments, empty token variable, server
     unreachable, timeout, a 5xx answer, a 401/403 (reported once, not as differences), an
     answer that is not the requested summary/csv, --java equal to --rust, or no finished period
     in the range (the closing line counts finished and in-progress periods per kind)
";

/// The settings of one run.
pub struct Config {
    pub java: String,
    pub rust: String,
    pub token: Secret,
    pub from: NaiveDate,
    pub to: NaiveDate,
    /// The clock: decides which periods are finished.
    pub now: DateTime<FixedOffset>,
    pub timeout: Duration,
    pub verbose: bool,
}

pub enum Parsed {
    Help,
    Run(Config),
}

fn base_url(flag: &str, raw: &str) -> Result<String, String> {
    let trimmed = raw.trim().trim_end_matches('/');
    let lower = trimmed.to_ascii_lowercase();
    if lower.starts_with("https://") {
        return Err(format!(
            "{flag}: https:// is not supported (this tool has no TLS); use an http:// address, for example the LAN address or a local tunnel"
        ));
    }
    if !lower.starts_with("http://") || trimmed.len() <= "http://".len() {
        return Err(format!("{flag}: expected a base URL like http://host:port"));
    }
    trimmed
        .parse::<hyper::Uri>()
        .map_err(|_| format!("{flag}: not a valid URL"))?;
    Ok(trimmed.to_string())
}

/// Parses the arguments (without the program name). `env` reads the environment, `now` is the
/// clock. An `Err` is a usage/configuration problem (exit 2) and never contains the token.
pub fn parse_args(
    args: &[String],
    env: &dyn Fn(&str) -> Option<String>,
    now: DateTime<FixedOffset>,
) -> Result<Parsed, String> {
    let (mut java, mut rust, mut token_env) = (None, None, None);
    let (mut from, mut to) = (None, None);
    let mut timeout = DEFAULT_TIMEOUT;
    let mut verbose = false;
    let mut it = args.iter();
    while let Some(arg) = it.next() {
        let mut value = |name: &str| {
            it.next()
                .cloned()
                .ok_or_else(|| format!("{name} needs a value"))
        };
        match arg.as_str() {
            "-h" | "--help" => return Ok(Parsed::Help),
            "-v" | "--verbose" => verbose = true,
            "--java" => java = Some(value("--java")?),
            "--rust" => rust = Some(value("--rust")?),
            "--token-env" => token_env = Some(value("--token-env")?),
            "--from" => from = Some(value("--from")?),
            "--to" => to = Some(value("--to")?),
            "--timeout-secs" => {
                let secs: u64 = value("--timeout-secs")?
                    .parse()
                    .ok()
                    .filter(|s| *s > 0)
                    .ok_or("--timeout-secs must be a positive whole number")?;
                timeout = Duration::from_secs(secs);
            }
            other => return Err(format!("unknown argument: {other}")),
        }
    }
    let java = base_url("--java", &java.ok_or("--java is required")?)?;
    let rust = base_url("--rust", &rust.ok_or("--rust is required")?)?;
    if java.eq_ignore_ascii_case(&rust) {
        return Err(
            "--java and --rust are the same address: nothing would be compared".to_string(),
        );
    }
    let token_env = token_env.ok_or("--token-env is required")?;
    let token = env(&token_env)
        .map(|t| t.trim().to_string())
        .filter(|t| !t.is_empty())
        .ok_or_else(|| format!("environment variable {token_env} is not set or is empty"))?;
    if HeaderValue::from_str(&format!("Bearer {token}")).is_err() {
        return Err(format!(
            "environment variable {token_env} does not hold a usable token (not a valid header value)"
        ));
    }
    let date = |flag: &str, raw: Option<String>, default: NaiveDate| match raw {
        None => Ok(default),
        Some(text) => period::parse_iso_date(&text)
            .ok_or_else(|| format!("{flag}: not a date YYYY-MM-DD: {text}")),
    };
    let count_from = period::parse_iso_date(&contract::values().count_from_default)
        .ok_or("built-in count-from date is invalid")?;
    let today = now.with_timezone(&SEOUL).date_naive();
    let from = date("--from", from, count_from)?;
    let to = date("--to", to, today)?;
    if from > to {
        return Err(format!(
            "--from {} is after --to {}",
            format_date(from),
            format_date(to)
        ));
    }
    Ok(Parsed::Run(Config {
        java,
        rust,
        token: Secret::new(token),
        from,
        to,
        now,
        timeout,
        verbose,
    }))
}

// ---- what to compare ----

struct Item {
    unit: Unit,
    start: NaiveDate,
    /// The `date` the request carries.
    query_date: NaiveDate,
    in_progress: bool,
    path: &'static str,
}

impl Item {
    fn label(&self) -> String {
        let tail = if self.in_progress {
            " (in progress)"
        } else {
            ""
        };
        format!("{} {}{tail}", self.unit.wire(), format_date(self.start))
    }
}

/// Every period of every unit that touches [from, to] and has started, each with both paths.
fn items(cfg: &Config) -> Vec<Item> {
    let today = cfg.now.with_timezone(&SEOUL).date_naive();
    let mut out = Vec::new();
    for unit in [Unit::Day, Unit::Week, Unit::Month] {
        let mut p = Period::containing(unit, cfg.from);
        while p.start <= cfg.to && p.start_at() <= cfg.now {
            let in_progress = p.end_at() > cfg.now;
            for path in [SUMMARY_PATH, CSV_PATH] {
                out.push(Item {
                    unit,
                    start: p.start,
                    query_date: if in_progress { today } else { p.start },
                    in_progress,
                    path,
                });
            }
            p = Period::containing(unit, p.end_exclusive);
        }
    }
    out
}

// ---- HTTP ----

struct Reply {
    status: u16,
    content_type: Option<String>,
    content_disposition: Option<String>,
    body: Vec<u8>,
}

struct Http {
    client: Client<HttpConnector, Empty<Bytes>>,
    auth: HeaderValue,
    timeout: Duration,
}

impl Http {
    async fn get(&self, url: &str) -> Result<Reply, String> {
        let work = async {
            let request = Request::builder()
                .method(Method::GET)
                .uri(url)
                .header(header::AUTHORIZATION, self.auth.clone())
                .body(Empty::<Bytes>::new())
                .map_err(|_| "the request could not be built".to_string())?;
            let response = self.client.request(request).await.map_err(|e| {
                use std::error::Error;
                match e.source() {
                    Some(cause) => format!("{e}: {cause}"),
                    None => e.to_string(),
                }
            })?;
            let (parts, body) = response.into_parts();
            let text = |name| {
                parts
                    .headers
                    .get(name)
                    .map(|v| String::from_utf8_lossy(v.as_bytes()).into_owned())
            };
            let content_type = text(header::CONTENT_TYPE);
            let content_disposition = text(header::CONTENT_DISPOSITION);
            let body = Limited::new(body, MAX_BODY_BYTES)
                .collect()
                .await
                .map_err(|_| "the response body could not be read in full".to_string())?
                .to_bytes()
                .to_vec();
            Ok(Reply {
                status: parts.status.as_u16(),
                content_type,
                content_disposition,
                body,
            })
        };
        match tokio::time::timeout(self.timeout, work).await {
            Ok(result) => result,
            Err(_) => Err(format!("timed out after {:?}", self.timeout)),
        }
    }
}

// ---- comparing ----

enum Verdict {
    Equal,
    Different(String),
    /// Stop the run: exit 2 with this message.
    Abort(String),
}

fn first_diff(a: &[u8], b: &[u8]) -> Option<usize> {
    let common = a.iter().zip(b).take_while(|(x, y)| x == y).count();
    (common < a.len() || common < b.len()).then_some(common)
}

fn replace_token(body: &[u8], token: &[u8]) -> Vec<u8> {
    if token.is_empty() {
        return body.to_vec();
    }
    let mut out = Vec::with_capacity(body.len());
    let mut i = 0;
    while i < body.len() {
        if body[i..].starts_with(token) {
            out.extend_from_slice(b"***");
            i += token.len();
        } else {
            out.push(body[i]);
            i += 1;
        }
    }
    out
}

fn escape(bytes: &[u8]) -> String {
    let mut out = String::new();
    for &b in bytes {
        match b {
            b'\n' => out.push_str("\\n"),
            b'\r' => out.push_str("\\r"),
            b'\t' => out.push_str("\\t"),
            b'"' => out.push_str("\\\""),
            b'\\' => out.push_str("\\\\"),
            0x20..=0x7e => out.push(char::from(b)),
            _ => out.push_str(&format!("\\x{b:02x}")),
        }
    }
    out
}

/// About 40 bytes starting a little before `at`.
fn excerpt(body: &[u8], at: usize) -> String {
    let start = at.saturating_sub(8).min(body.len());
    let end = (start + 40).min(body.len());
    escape(&body[start..end])
}

/// `first difference at offset N (...): java "…" vs rust "…"`, or `None` when equal. The offset
/// is of the real bytes; the excerpts come from copies with the token replaced.
fn diff_text(java: &[u8], rust: &[u8], token: &str) -> Option<String> {
    let offset = first_diff(java, rust)?;
    let (a, b) = (
        replace_token(java, token.as_bytes()),
        replace_token(rust, token.as_bytes()),
    );
    let at = first_diff(&a, &b).unwrap_or(offset);
    Some(format!(
        "first difference at offset {offset} (java {} bytes, rust {} bytes): java \"{}\" vs rust \"{}\"",
        java.len(),
        rust.len(),
        excerpt(&a, at),
        excerpt(&b, at)
    ))
}

type Fields = BTreeMap<String, Box<RawValue>>;

/// The summary's fields as raw JSON text without the now-dependent ones; `previous` is opened up
/// into `previous.<name>`.
fn comparable_fields(body: &[u8]) -> Option<BTreeMap<String, String>> {
    let top: Fields = serde_json::from_slice(body).ok()?;
    let mut out = BTreeMap::new();
    for (name, value) in top {
        if NOW_DEPENDENT_TOP.contains(&name.as_str()) {
            out.insert(name, masked(value.get()));
            continue;
        }
        match (name.as_str(), serde_json::from_str::<Fields>(value.get())) {
            ("previous", Ok(inner)) => {
                for (k, v) in inner {
                    let key = format!("previous.{k}");
                    if NOW_DEPENDENT_PREVIOUS.contains(&k.as_str()) {
                        out.insert(key, masked(v.get()));
                    } else {
                        out.insert(key, v.get().to_string());
                    }
                }
            }
            _ => {
                out.insert(name, value.get().to_string());
            }
        }
    }
    Some(out)
}

/// What stands in for a now-dependent value: only whether it is `null` is compared (that does
/// not depend on "now": fee history decides it).
fn masked(raw: &str) -> String {
    if raw.trim() == "null" {
        "null".to_string()
    } else {
        "(a value, not compared)".to_string()
    }
}

/// Checks that a 200 answer is the thing that was asked for. Returns the `inProgress` flag of a
/// summary (`None` for a csv).
fn validate(item: &Item, body: &[u8]) -> Result<Option<bool>, String> {
    if body.is_empty() {
        return Err("empty body".to_string());
    }
    if item.path == CSV_PATH {
        return if body.starts_with(CSV_HEADER.as_bytes()) {
            Ok(None)
        } else {
            Err("the csv does not start with the expected header line".to_string())
        };
    }
    let fields: Fields =
        serde_json::from_slice(body).map_err(|_| "the body is not a JSON object".to_string())?;
    let text = |name: &str| {
        fields
            .get(name)
            .and_then(|v| serde_json::from_str::<String>(v.get()).ok())
    };
    let expect = |name: &str, want: String| match text(name) {
        Some(got) if got == want => Ok(()),
        Some(got) => Err(format!("{name} is {got:?}, expected {want:?}")),
        None => Err(format!("{name} is missing")),
    };
    expect("period", item.unit.wire().to_string())?;
    expect("date", format_date(item.query_date))?;
    fields
        .get("inProgress")
        .and_then(|v| serde_json::from_str::<bool>(v.get()).ok())
        .map(Some)
        .ok_or_else(|| "inProgress is missing or not a boolean".to_string())
}

fn diff_fields(java: &[u8], rust: &[u8], token: &str) -> Option<String> {
    let (Some(a), Some(b)) = (comparable_fields(java), comparable_fields(rust)) else {
        let bad = if comparable_fields(java).is_none() {
            "java"
        } else {
            "rust"
        };
        return Some(format!("the {bad} body is not a JSON object"));
    };
    let mut found = Vec::new();
    let names: std::collections::BTreeSet<&String> = a.keys().chain(b.keys()).collect();
    for name in names {
        match (a.get(name), b.get(name)) {
            (Some(x), Some(y)) => {
                if let Some(d) = diff_text(x.as_bytes(), y.as_bytes(), token) {
                    found.push(format!("field {name}: {d}"));
                }
            }
            (Some(_), None) => found.push(format!("field {name} is only in the java answer")),
            (None, Some(_)) => found.push(format!("field {name} is only in the rust answer")),
            (None, None) => {}
        }
    }
    (!found.is_empty()).then(|| found.join("; "))
}

async fn check(http: &Http, cfg: &Config, item: &Item) -> Verdict {
    let label = item.label();
    let query = format!(
        "period={}&date={}",
        item.unit.wire(),
        format_date(item.query_date)
    );
    let mut replies = Vec::new();
    for (side, base) in [("java", &cfg.java), ("rust", &cfg.rust)] {
        match http.get(&format!("{base}{}?{query}", item.path)).await {
            Ok(reply) => replies.push(reply),
            Err(e) => {
                return Verdict::Abort(format!(
                    "transport error on {side} for {label} {}: {e}",
                    item.path
                ));
            }
        }
    }
    let (java, rust) = (&replies[0], &replies[1]);
    for (side, r) in [("java", java), ("rust", rust)] {
        if r.status == 401 || r.status == 403 {
            return Verdict::Abort(format!(
                "auth failure: {side} answered {} for {label} {} (token rejected, or not an admin token)",
                r.status, item.path
            ));
        }
    }
    for (side, r) in [("java", java), ("rust", rust)] {
        if r.status >= 500 {
            return Verdict::Abort(format!(
                "server error: {side} answered {} for {label} {}",
                r.status, item.path
            ));
        }
    }
    let mut problems = Vec::new();
    if java.status != rust.status {
        problems.push(format!("status java {}, rust {}", java.status, rust.status));
    } else if java.status != 200 {
        problems.push(format!("unexpected status {} on both sides", java.status));
    } else {
        let mut flags = [None, None];
        for (i, (side, r)) in [("java", java), ("rust", rust)].into_iter().enumerate() {
            match validate(item, &r.body) {
                Ok(flag) => flags[i] = flag,
                Err(why) => {
                    return Verdict::Abort(format!(
                        "invalid answer from {side} for {label} {}: {why}",
                        item.path
                    ));
                }
            }
        }
        // The mask follows the answers: it applies only when both say the period is in progress
        // (and this machine's clock agrees, otherwise the run stops).
        let mut mask = false;
        if let [Some(a), Some(b)] = flags {
            if a != b {
                return Verdict::Different(format!("inProgress differs: java {a}, rust {b}"));
            }
            if a != item.in_progress {
                return Verdict::Abort(format!(
                    "both answers for {label} {} say inProgress={a} but this machine's clock says {}; fix the clock or rerun",
                    item.path, item.in_progress
                ));
            }
            mask = a;
        }
        if java.content_type != rust.content_type {
            problems.push(format!(
                "header Content-Type differs: java {:?}, rust {:?}",
                java.content_type, rust.content_type
            ));
        }
        if item.path == CSV_PATH && java.content_disposition != rust.content_disposition {
            problems.push(format!(
                "header Content-Disposition differs: java {:?}, rust {:?}",
                java.content_disposition, rust.content_disposition
            ));
        }
        let token = cfg.token.expose();
        let body = if mask {
            diff_fields(&java.body, &rust.body, token)
        } else {
            diff_text(&java.body, &rust.body, token)
        };
        problems.extend(body);
    }
    if problems.is_empty() {
        Verdict::Equal
    } else {
        Verdict::Different(problems.join("; "))
    }
}

/// Writes lines, replacing the token wherever it would show up.
struct Printer<'a> {
    out: &'a mut dyn Write,
    err: &'a mut dyn Write,
    token: String,
}

impl Printer<'_> {
    fn clean(&self, line: &str) -> String {
        if self.token.is_empty() {
            line.to_string()
        } else {
            line.replace(&self.token, "***")
        }
    }

    fn out(&mut self, line: &str) {
        let line = self.clean(line);
        let _ = writeln!(self.out, "{line}");
    }

    fn err(&mut self, line: &str) {
        let line = self.clean(line);
        let _ = writeln!(self.err, "{line}");
    }
}

/// Runs the comparison and returns the exit code: 0 equal, 1 differences, 2 usage/transport.
pub async fn run(cfg: &Config, out: &mut dyn Write, err: &mut dyn Write) -> i32 {
    let mut pr = Printer {
        out,
        err,
        token: cfg.token.expose().to_string(),
    };
    let Ok(mut auth) = HeaderValue::from_str(&format!("Bearer {}", cfg.token.expose())) else {
        pr.err("usage-compare: the token is not a valid header value");
        return 2;
    };
    auth.set_sensitive(true);
    let http = Http {
        client: Client::builder(TokioExecutor::new()).build_http(),
        auth,
        timeout: cfg.timeout,
    };
    let items = items(cfg);
    let total = items.len();
    let (mut equal, mut different) = (0usize, 0usize);
    // Periods compared per kind [day, week, month], counted once per period (summary path).
    let (mut closed, mut running) = ([0usize; 3], [0usize; 3]);
    for (i, item) in items.iter().enumerate() {
        if total >= 50 && i % 25 == 0 {
            pr.err(&format!("progress: {i}/{total}"));
        }
        match check(&http, cfg, item).await {
            Verdict::Equal => {
                equal += 1;
                if cfg.verbose {
                    pr.out(&format!("equal {} {}", item.label(), item.path));
                }
            }
            Verdict::Different(why) => {
                different += 1;
                pr.out(&format!("DIFFERENT {} {}: {why}", item.label(), item.path));
            }
            Verdict::Abort(message) => {
                pr.err(&format!("usage-compare: {message}"));
                pr.err(&format!(
                    "usage-compare: stopped after {i} of {total} items ({different} different so far)"
                ));
                return 2;
            }
        }
        if item.path == SUMMARY_PATH {
            let slot = match item.unit {
                Unit::Day => 0,
                Unit::Week => 1,
                Unit::Month => 2,
            };
            if item.in_progress {
                running[slot] += 1;
            } else {
                closed[slot] += 1;
            }
        }
    }
    let kinds = |n: [usize; 3]| format!("day {}, week {}, month {}", n[0], n[1], n[2]);
    pr.out(&format!(
        "{total} compared, {equal} equal, {different} different; closed periods: {}; in progress: {}",
        kinds(closed),
        kinds(running)
    ));
    if different > 0 {
        return 1;
    }
    if closed.iter().sum::<usize>() == 0 {
        pr.err("usage-compare: no finished period was compared (the range is empty or only covers periods still in progress), so nothing was proved; widen --from/--to");
        return 2;
    }
    0
}
