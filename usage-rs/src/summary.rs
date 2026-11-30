//! `UsageSummaryService`: the admin summary and CSV, over a small repository trait so the
//! contract cases can replay the exact calls Java makes.
//!
//! Call order is Java's: the request (`period`, then `date`) is parsed before anything is read,
//! so a bad request never touches the database. Then the fee history, the current aggregate, the
//! previous aggregate, the collectors and the earliest event. An empty window makes no aggregate
//! call (Java: `w.isEmpty() ? List.of() : repo.aggregate(...)`).

use crate::assemble::{self, MissingOverColumn};
use crate::contract::PriceBook;
use crate::db::{Db, DbError};
use crate::dec::Dec;
use crate::dto::{AggRow, CollectorStatus, Coverage, FeeEntry, PreviousUsage, SummaryResponse};
use crate::fee;
use crate::period::{self, BadRequest, Period, SEOUL, Unit, Window, start_of_day};
use chrono::{DateTime, FixedOffset, NaiveDate};
use std::fmt;
use std::future::Future;

/// What the summary reads. `Db` implements it; the contract replay uses a recording fake.
pub trait UsageRepo {
    fn aggregate(
        &self,
        window: &Window,
        bucket_unit: &str,
        thresholds: &[i64],
    ) -> impl Future<Output = Result<Vec<AggRow>, DbError>> + Send;
    fn collectors(&self) -> impl Future<Output = Result<Vec<CollectorStatus>, DbError>> + Send;
    fn earliest_event_at(
        &self,
        not_before: DateTime<FixedOffset>,
    ) -> impl Future<Output = Result<Option<DateTime<FixedOffset>>, DbError>> + Send;
    /// The fee history (any order; the share calculation sorts it).
    fn fee_entries(&self) -> impl Future<Output = Result<Vec<FeeEntry>, DbError>> + Send;
}

impl UsageRepo for Db {
    async fn aggregate(
        &self,
        window: &Window,
        bucket_unit: &str,
        thresholds: &[i64],
    ) -> Result<Vec<AggRow>, DbError> {
        Db::aggregate(self, window, bucket_unit, thresholds).await
    }

    async fn collectors(&self) -> Result<Vec<CollectorStatus>, DbError> {
        Db::collectors(self).await
    }

    async fn earliest_event_at(
        &self,
        not_before: DateTime<FixedOffset>,
    ) -> Result<Option<DateTime<FixedOffset>>, DbError> {
        Db::earliest_event_at(self, not_before).await
    }

    async fn fee_entries(&self) -> Result<Vec<FeeEntry>, DbError> {
        Ok(Db::fees(self)
            .await?
            .into_iter()
            .map(|f| FeeEntry {
                effective_from: f.effective_from,
                monthly_fee: f.monthly_fee,
            })
            .collect())
    }
}

/// An error answer: the status and the message Java puts in its body. `detail` is for the log
/// only and never reaches a response.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ApiError {
    pub status: u16,
    pub message: String,
    /// Field → message, for validation errors (Java `fields`).
    pub fields: Vec<(String, String)>,
    detail: Option<String>,
}

/// The message of every 500: nothing about the cause.
pub const INTERNAL_MESSAGE: &str = "서버 내부 오류가 발생했습니다";

impl ApiError {
    pub fn new(status: u16, message: impl Into<String>) -> ApiError {
        ApiError {
            status,
            message: message.into(),
            fields: Vec::new(),
            detail: None,
        }
    }

    /// 400 `검증 오류` with the failed fields (Java `MethodArgumentNotValidException`).
    pub fn validation(fields: Vec<(String, String)>) -> ApiError {
        ApiError {
            status: 400,
            message: "검증 오류".to_string(),
            fields,
            detail: None,
        }
    }

    /// 500 with a fixed message; `detail` goes to the log only.
    pub fn internal(detail: impl fmt::Display) -> ApiError {
        ApiError {
            status: 500,
            message: INTERNAL_MESSAGE.to_string(),
            fields: Vec::new(),
            detail: Some(detail.to_string()),
        }
    }

    /// What the log may say about the cause (never sent to the client).
    pub fn detail(&self) -> Option<&str> {
        self.detail.as_deref()
    }
}

impl From<BadRequest> for ApiError {
    fn from(e: BadRequest) -> ApiError {
        ApiError::new(e.status, e.message)
    }
}

impl From<DbError> for ApiError {
    fn from(e: DbError) -> ApiError {
        ApiError::internal(e)
    }
}

/// Java throws `IllegalArgumentException` here, which no handler maps: Spring answers 500.
impl From<MissingOverColumn> for ApiError {
    fn from(e: MissingOverColumn) -> ApiError {
        ApiError::internal(e)
    }
}

impl fmt::Display for ApiError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{} {}", self.status, self.message)
    }
}

impl std::error::Error for ApiError {}

/// The CSV download: `claude-usage-{period}-{period start}.csv` and the UTF-8 body.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CsvFile {
    pub file_name: String,
    pub body: Vec<u8>,
}

struct Request {
    date: NaiveDate,
    period: Period,
    now: DateTime<FixedOffset>,
}

fn request(
    period: Option<&str>,
    date: Option<&str>,
    now: DateTime<FixedOffset>,
) -> Result<Request, ApiError> {
    let unit = Unit::parse(period)?;
    let day = period::parse_date(date, now)?;
    Ok(Request {
        date: day,
        period: Period::containing(unit, day),
        now: now.with_timezone(&SEOUL),
    })
}

/// In progress: up to now; otherwise the whole period (the fee share uses the same window).
fn cost_window(p: &Period, count_from: NaiveDate, now: DateTime<FixedOffset>) -> Window {
    if p.in_progress(now) {
        p.elapsed_window(count_from, now)
    } else {
        p.full_window(count_from)
    }
}

async fn aggregate<R: UsageRepo>(
    repo: &R,
    w: &Window,
    unit: Unit,
    thresholds: &[i64],
) -> Result<Vec<AggRow>, ApiError> {
    if w.is_empty() {
        return Ok(Vec::new());
    }
    Ok(repo.aggregate(w, unit.bucket_unit(), thresholds).await?)
}

fn money(v: &Dec) -> Dec {
    v.set_scale_half_up(4)
}

/// `UsageSummaryService.summary`: `period` missing = month, `date` missing or blank = Seoul today
/// of `now`. A malformed value is 400 before any read.
pub async fn summary<R: UsageRepo>(
    repo: &R,
    book: &PriceBook,
    count_from: NaiveDate,
    period: Option<&str>,
    date: Option<&str>,
    now: DateTime<FixedOffset>,
) -> Result<SummaryResponse, ApiError> {
    let req = request(period, date, now)?;
    let p = req.period;
    let in_progress = p.in_progress(req.now);
    let window = cost_window(&p, count_from, req.now);
    let thresholds = book.thresholds();
    let fee_entries = repo.fee_entries().await?;

    let rows = aggregate(repo, &window, p.unit, &thresholds).await?;
    let cur = assemble::assemble(&rows, book, &thresholds)?;
    let share = fee::between(&fee_entries, &window);
    let full_share = fee::between(&fee_entries, &p.full_window(count_from));

    let prev_window = p.previous_comparable(count_from, req.now);
    let prev_rows = aggregate(repo, &prev_window, p.unit, &thresholds).await?;
    let prev = assemble::assemble(&prev_rows, book, &thresholds)?;
    let prev_share = fee::between(&fee_entries, &prev_window);
    let previous = PreviousUsage {
        start: p.previous().start_at(),
        until: prev_window.to.with_timezone(&SEOUL),
        cost: money(&prev.cost),
        fee_share: money(&prev_share.share),
        ratio: fee::ratio(&prev.cost, &prev_share),
    };

    let collectors = repo
        .collectors()
        .await?
        .into_iter()
        .map(|c| CollectorStatus {
            machine: c.machine,
            last_reported_at: c.last_reported_at.map(|t| t.with_timezone(&SEOUL)),
            last_event_at: c.last_event_at.map(|t| t.with_timezone(&SEOUL)),
            unreadable_lines: c.unreadable_lines,
        })
        .collect();
    let earliest = repo
        .earliest_event_at(start_of_day(count_from))
        .await?
        .map(|t| t.with_timezone(&SEOUL));

    Ok(SummaryResponse {
        period: p.unit.wire().to_string(),
        date: req.date,
        start: p.start_at(),
        end: p.end_at(),
        count_from,
        in_progress,
        tokens: cur.tokens,
        cost: money(&cur.cost),
        fee_configured: share.any_fee,
        fee_missing: share.missing_days,
        fee_share: money(&share.share),
        full_period_fee_share: money(&full_share.share),
        ratio: fee::ratio(&cur.cost, &share),
        previous,
        series: assemble::series(&p, &cur.cost_by_bucket),
        coverage: Coverage {
            collectors,
            earliest_event_at: earliest,
            unpriced_models: cur.unpriced,
        },
        by_category: cur.by_category,
        by_model: cur.by_model,
    })
}

/// `UsageSummaryService.csv`: the rows of the summary's cost window, one line per bucket,
/// category and model.
pub async fn csv<R: UsageRepo>(
    repo: &R,
    book: &PriceBook,
    count_from: NaiveDate,
    period: Option<&str>,
    date: Option<&str>,
    now: DateTime<FixedOffset>,
) -> Result<CsvFile, ApiError> {
    let req = request(period, date, now)?;
    let p = req.period;
    let window = cost_window(&p, count_from, req.now);
    let thresholds = book.thresholds();
    let rows = aggregate(repo, &window, p.unit, &thresholds).await?;
    let body = assemble::csv(&rows, book, &thresholds, p.unit)?;
    Ok(CsvFile {
        file_name: format!(
            "claude-usage-{}-{}.csv",
            p.unit.wire(),
            period::format_date(p.start)
        ),
        body: body.into_bytes(),
    })
}
