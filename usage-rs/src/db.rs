//! PostgreSQL layer: the same statements as the Java `ClaudeCodeUsageEventStore`,
//! `ClaudeUsageReportRepository` and `UsageSubscriptionFeeService`, on sqlx.
//!
//! Time: `created_at` / `last_reported_at` / `updated_at` of the event and collector tables use
//! the database's `now()`, like Java. The fee's `created_at` is computed in code in Java, so
//! `save_fee` takes the instant. Money and sums never go through floating point: `monthly_fee`
//! travels as text, token sums are cast to `bigint` (an overflow is an error, like `getLong`).

use crate::config::DbConfig;
use crate::dec::Dec;
use crate::dto::{AggRow, CollectorStatus, Event, FeeView, Tokens};
use crate::period::{SEOUL, Window};
use crate::sanitize::Sanitized;
use chrono::{DateTime, FixedOffset, NaiveDate, NaiveDateTime, Utc};
use sqlx::postgres::{PgConnectOptions, PgPool, PgPoolOptions, PgSslMode};
use sqlx::{Postgres, Row, Transaction};
use std::fmt;
use std::time::Duration;

/// How long a connection attempt may take before it is an error (a dead database must not hang
/// a request).
const CONNECT_TIMEOUT: Duration = Duration::from_secs(5);
/// 15 columns per row; 4000 rows = 60,000 bind parameters, under PostgreSQL's 65,535. The
/// ingest limit is 1000 events, so this only splits batches Java would refuse to send anyway.
const UPSERT_CHUNK: usize = 4000;

const UPSERT_HEAD: &str = "INSERT INTO com.claude_usage_event AS e
    (event_key, occurred_at, machine, category, model, speed, service_tier, entrypoint, session_id,
     is_sidechain, input_tokens, output_tokens, cache_write_5m_tokens, cache_write_1h_tokens, cache_read_tokens)
VALUES ";

const UPSERT_TAIL: &str = "
ON CONFLICT (event_key) DO UPDATE SET
    input_tokens          = GREATEST(e.input_tokens, EXCLUDED.input_tokens),
    output_tokens         = GREATEST(e.output_tokens, EXCLUDED.output_tokens),
    cache_write_5m_tokens = GREATEST(e.cache_write_5m_tokens, EXCLUDED.cache_write_5m_tokens),
    cache_write_1h_tokens = GREATEST(e.cache_write_1h_tokens, EXCLUDED.cache_write_1h_tokens),
    cache_read_tokens     = GREATEST(e.cache_read_tokens, EXCLUDED.cache_read_tokens)
WHERE EXCLUDED.input_tokens > e.input_tokens
   OR EXCLUDED.output_tokens > e.output_tokens
   OR EXCLUDED.cache_write_5m_tokens > e.cache_write_5m_tokens
   OR EXCLUDED.cache_write_1h_tokens > e.cache_write_1h_tokens
   OR EXCLUDED.cache_read_tokens > e.cache_read_tokens
RETURNING (xmax = 0) AS inserted
";

const TOUCH_SQL: &str = "INSERT INTO com.claude_usage_collector AS c (machine, last_reported_at, last_event_at, unreadable_lines, updated_at)
VALUES ($1, now(), $2, $3, now())
ON CONFLICT (machine) DO UPDATE SET
    last_reported_at = now(),
    last_event_at    = GREATEST(c.last_event_at, EXCLUDED.last_event_at),
    unreadable_lines = EXCLUDED.unreadable_lines,
    updated_at       = now()";

const PROMPT_TOKENS: &str =
    "(input_tokens + cache_write_5m_tokens + cache_write_1h_tokens + cache_read_tokens)";

const COLLECTORS_SQL: &str = "SELECT machine, last_reported_at, last_event_at, unreadable_lines
FROM com.claude_usage_collector
ORDER BY machine";

const EARLIEST_SQL: &str =
    "SELECT min(occurred_at) FROM com.claude_usage_event WHERE occurred_at >= $1";

const FEES_SQL: &str =
    "SELECT id, effective_from, monthly_fee::text AS monthly_fee, currency, created_by, created_at
FROM com.usage_subscription_fee
ORDER BY effective_from DESC";

/// Save = upsert by `effective_from` (Java: find by date, else new with currency USD; set fee,
/// author and time). One statement, so two concurrent saves cannot both insert.
const SAVE_FEE_SQL: &str = "INSERT INTO com.usage_subscription_fee (effective_from, monthly_fee, currency, created_by, created_at)
VALUES ($1, $2::text::numeric, 'USD', $3, $4)
ON CONFLICT (effective_from) DO UPDATE SET
    monthly_fee = EXCLUDED.monthly_fee,
    created_by  = EXCLUDED.created_by,
    created_at  = EXCLUDED.created_at
RETURNING id, currency";

/// What the service needs from the schema.
const SCHEMA: &[(&str, &[&str])] = &[
    (
        "claude_usage_event",
        &[
            "id",
            "event_key",
            "occurred_at",
            "machine",
            "category",
            "model",
            "speed",
            "service_tier",
            "entrypoint",
            "session_id",
            "is_sidechain",
            "input_tokens",
            "output_tokens",
            "cache_write_5m_tokens",
            "cache_write_1h_tokens",
            "cache_read_tokens",
            "created_at",
        ],
    ),
    (
        "claude_usage_collector",
        &[
            "machine",
            "last_reported_at",
            "last_event_at",
            "unreadable_lines",
            "updated_at",
        ],
    ),
    (
        "usage_subscription_fee",
        &[
            "id",
            "effective_from",
            "monthly_fee",
            "currency",
            "created_by",
            "created_at",
        ],
    ),
];

/// A database problem. The text never carries the connection string or the password.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DbError(String);

impl DbError {
    fn new(message: impl Into<String>) -> DbError {
        DbError(message.into())
    }
}

impl fmt::Display for DbError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.0)
    }
}

impl std::error::Error for DbError {}

impl From<sqlx::Error> for DbError {
    fn from(e: sqlx::Error) -> DbError {
        DbError(format!("database error: {e}"))
    }
}

/// Counted from the `RETURNING (xmax = 0)` rows: a conflicting row that is not larger returns
/// nothing and counts as neither.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct UpsertCounts {
    pub inserted: usize,
    pub updated: usize,
}

#[derive(Clone)]
pub struct Db {
    pool: PgPool,
}

impl fmt::Debug for Db {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("Db")
    }
}

fn seoul(t: DateTime<Utc>) -> DateTime<FixedOffset> {
    t.with_timezone(&SEOUL)
}

/// pgjdbc sends instants as text rounded half-up to the microsecond; sqlx would truncate. Every
/// instant that is bound goes through this, so stored values and the half-open window
/// comparisons match Java.
fn round_micros(t: DateTime<FixedOffset>) -> DateTime<FixedOffset> {
    let nanos = i64::from(t.timestamp_subsec_nanos()).min(999_999_999);
    let micros = t.timestamp() * 1_000_000 + (nanos + 500) / 1000;
    DateTime::from_timestamp_micros(micros).map_or(t, |u| u.with_timezone(t.offset()))
}

/// `PGOPTIONS` would be sent as session options (`-c ...`) and sqlx cannot clear it once read, so
/// a non-empty value refuses the connection. The message names the variable, never its value.
fn pgoptions_problem(value: Option<&std::ffi::OsStr>) -> Option<DbError> {
    value.filter(|v| !v.is_empty()).map(|_| {
        DbError::new(
            "the environment variable PGOPTIONS is set; unset it for this service \
             (it would change every database session)",
        )
    })
}

impl Db {
    /// A small pool (`max` connections); gives up after 5 seconds when the database does not
    /// answer.
    pub async fn connect(config: &DbConfig, max: u32) -> Result<Db, DbError> {
        Db::connect_with_timeout(config, max, CONNECT_TIMEOUT).await
    }

    pub async fn connect_with_timeout(
        config: &DbConfig,
        max: u32,
        timeout: Duration,
    ) -> Result<Db, DbError> {
        if let Some(e) = pgoptions_problem(std::env::var_os("PGOPTIONS").as_deref()) {
            return Err(e);
        }
        // `new_without_pgpass` (no password file) reads PG* variables; each one that could matter
        // is overridden here from the config:
        //   PGHOST / PGHOSTADDR -> .host     PGPORT -> .port        PGDATABASE -> .database
        //   PGUSER -> .username              PGPASSWORD -> .password PGAPPNAME -> .application_name
        //   PGSSLMODE -> .ssl_mode(Disable); PGSSLROOTCERT / PGSSLCERT / PGSSLKEY are only used with
        //   TLS, which Disable never starts.   PGOPTIONS -> refused above.
        // tests/db_env.rs starts the binary with all of them pointing elsewhere.
        let mut options = PgConnectOptions::new_without_pgpass()
            .host(&config.host)
            .port(config.port)
            .database(&config.database)
            .username(&config.username)
            .password(config.password.expose())
            .application_name("netis-usage-rs")
            .ssl_mode(PgSslMode::Disable);
        for (key, value) in &config.params {
            if key.eq_ignore_ascii_case("sslmode") {
                match value.as_str() {
                    "require" | "verify-ca" | "verify-full" => {
                        return Err(DbError::new(
                            "the database URL asks for TLS (sslmode), which this build does not support",
                        ));
                    }
                    _ => {}
                }
            }
            // legacy pgjdbc `ssl` (anything but `false`, also bare) means TLS with verification
            if key.eq_ignore_ascii_case("ssl") && !value.eq_ignore_ascii_case("false") {
                return Err(DbError::new(
                    "the database URL asks for TLS (ssl), which this build does not support",
                ));
            }
            if key.eq_ignore_ascii_case("ApplicationName") && !value.is_empty() {
                options = options.application_name(value);
            }
        }
        let pool = PgPoolOptions::new()
            .max_connections(max.max(1))
            .acquire_timeout(timeout)
            .connect_with(options)
            .await
            .map_err(|e| DbError::new(format!("cannot connect to the database: {e}")))?;
        Ok(Db { pool })
    }

    /// Names the first missing table or column of the schema `com`.
    pub async fn check_schema(&self) -> Result<(), DbError> {
        for (table, columns) in SCHEMA {
            let found: Vec<String> = sqlx::query_scalar(
                "SELECT column_name::text FROM information_schema.columns \
                 WHERE table_schema = 'com' AND table_name = $1",
            )
            .bind(*table)
            .fetch_all(&self.pool)
            .await?;
            if found.is_empty() {
                return Err(DbError::new(format!("table com.{table} is missing")));
            }
            for column in *columns {
                if !found.iter().any(|f| f == column) {
                    return Err(DbError::new(format!(
                        "column {column} of table com.{table} is missing"
                    )));
                }
            }
        }
        Ok(())
    }

    /// Upsert and collector touch in one transaction (also for an empty batch): any error
    /// leaves nothing written. `machine` is already sanitized; an absent `unreadable` is 0.
    pub async fn ingest(
        &self,
        machine: &str,
        unreadable: Option<i32>,
        batch: &Sanitized,
    ) -> Result<UpsertCounts, DbError> {
        let mut tx = self.pool.begin().await?;
        let mut counts = UpsertCounts {
            inserted: 0,
            updated: 0,
        };
        for chunk in batch.events.chunks(UPSERT_CHUNK) {
            let flags = upsert(&mut tx, machine, chunk).await?;
            let inserted = flags.iter().filter(|f| **f).count();
            counts.inserted += inserted;
            counts.updated += flags.len() - inserted;
        }
        sqlx::query(TOUCH_SQL)
            .bind(machine)
            .bind(batch.last_event_at.map(round_micros))
            .bind(unreadable.unwrap_or(0))
            .execute(&mut *tx)
            .await?;
        tx.commit().await?;
        Ok(counts)
    }

    /// Events of `[from, to)` by Seoul bucket (`bucket_unit` = `date_trunc` unit), category,
    /// model, speed and the over-threshold flags. An empty window gives nothing without a query.
    pub async fn aggregate(
        &self,
        window: &Window,
        bucket_unit: &str,
        thresholds: &[i64],
    ) -> Result<Vec<AggRow>, DbError> {
        if window.is_empty() {
            return Ok(Vec::new());
        }
        let n = thresholds.len();
        let mut sql = String::from(
            "SELECT date_trunc($1, occurred_at AT TIME ZONE 'Asia/Seoul') AS bucket, category, model, speed",
        );
        for i in 0..n {
            sql.push_str(&format!(
                ",\n       {PROMPT_TOKENS} > ${} AS over_{i}",
                i + 2
            ));
        }
        sql.push_str(
            ",\n       SUM(input_tokens)::bigint AS input_sum, SUM(output_tokens)::bigint AS output_sum,
       SUM(cache_write_5m_tokens)::bigint AS cache_write_5m_sum, SUM(cache_write_1h_tokens)::bigint AS cache_write_1h_sum,
       SUM(cache_read_tokens)::bigint AS cache_read_sum
FROM com.claude_usage_event
",
        );
        sql.push_str(&format!(
            "WHERE occurred_at >= ${} AND occurred_at < ${}\nGROUP BY bucket, category, model, speed",
            n + 2,
            n + 3
        ));
        for i in 0..n {
            sql.push_str(&format!(", over_{i}"));
        }
        let mut query = sqlx::query(&sql).persistent(false).bind(bucket_unit);
        for t in thresholds {
            query = query.bind(*t);
        }
        let rows = query
            .bind(round_micros(window.from))
            .bind(round_micros(window.to))
            .fetch_all(&self.pool)
            .await?;
        rows.iter()
            .map(|r| {
                let over = (0..n)
                    .map(|i| r.try_get::<bool, _>(format!("over_{i}").as_str()))
                    .collect::<Result<Vec<_>, _>>()?;
                Ok(AggRow {
                    bucket: r.try_get::<NaiveDateTime, _>("bucket")?,
                    category: r.try_get("category")?,
                    model: r.try_get("model")?,
                    speed: r.try_get("speed")?,
                    over,
                    tokens: Tokens {
                        input: r.try_get("input_sum")?,
                        output: r.try_get("output_sum")?,
                        cache_write5m: r.try_get("cache_write_5m_sum")?,
                        cache_write1h: r.try_get("cache_write_1h_sum")?,
                        cache_read: r.try_get("cache_read_sum")?,
                    },
                })
            })
            .collect::<Result<Vec<_>, sqlx::Error>>()
            .map_err(DbError::from)
    }

    /// The last report of every collector, by machine.
    pub async fn collectors(&self) -> Result<Vec<CollectorStatus>, DbError> {
        let rows = sqlx::query(COLLECTORS_SQL).fetch_all(&self.pool).await?;
        rows.iter()
            .map(|r| {
                Ok(CollectorStatus {
                    machine: r.try_get("machine")?,
                    last_reported_at: r
                        .try_get::<Option<DateTime<Utc>>, _>("last_reported_at")?
                        .map(seoul),
                    last_event_at: r
                        .try_get::<Option<DateTime<Utc>>, _>("last_event_at")?
                        .map(seoul),
                    unreadable_lines: r.try_get("unreadable_lines")?,
                })
            })
            .collect::<Result<Vec<_>, sqlx::Error>>()
            .map_err(DbError::from)
    }

    /// The earliest event at or after `not_before`.
    pub async fn earliest_event_at(
        &self,
        not_before: DateTime<FixedOffset>,
    ) -> Result<Option<DateTime<FixedOffset>>, DbError> {
        let min: Option<DateTime<Utc>> = sqlx::query_scalar(EARLIEST_SQL)
            .bind(round_micros(not_before))
            .fetch_one(&self.pool)
            .await?;
        Ok(min.map(seoul))
    }

    /// The fee history, latest start date first.
    pub async fn fees(&self) -> Result<Vec<FeeView>, DbError> {
        let rows = sqlx::query(FEES_SQL).fetch_all(&self.pool).await?;
        rows.iter()
            .map(|r| {
                let text: String = r.try_get("monthly_fee")?;
                let monthly_fee = Dec::parse(&text)
                    .map_err(|_| DbError::new("monthly_fee is not a decimal number"))?;
                Ok(FeeView {
                    id: r.try_get("id")?,
                    effective_from: r.try_get::<NaiveDate, _>("effective_from")?,
                    monthly_fee,
                    currency: r.try_get("currency")?,
                    created_by: r.try_get("created_by")?,
                    created_at: seoul(r.try_get::<DateTime<Utc>, _>("created_at")?),
                })
            })
            .collect::<Result<Vec<_>, DbError>>()
    }

    /// Inserts the fee, or overwrites amount, author and time of the row with the same start
    /// date (id and currency stay). The view carries the amount as sent, like the Java entity
    /// that `save` returns; `now` is the caller's clock, as in Java.
    pub async fn save_fee(
        &self,
        effective_from: NaiveDate,
        monthly_fee: &Dec,
        user: &str,
        now: DateTime<FixedOffset>,
    ) -> Result<FeeView, DbError> {
        let row = sqlx::query(SAVE_FEE_SQL)
            .bind(effective_from)
            .bind(monthly_fee.to_plain_string())
            .bind(user)
            .bind(round_micros(now))
            .fetch_one(&self.pool)
            .await?;
        Ok(FeeView {
            id: row.try_get("id")?,
            effective_from,
            monthly_fee: monthly_fee.clone(),
            currency: row.try_get("currency")?,
            created_by: user.to_string(),
            created_at: now.with_timezone(&SEOUL),
        })
    }
}

/// One multi-row statement; `true` = the row was inserted, `false` = an existing row was raised.
async fn upsert(
    tx: &mut Transaction<'_, Postgres>,
    machine: &str,
    events: &[Event],
) -> Result<Vec<bool>, DbError> {
    if events.is_empty() {
        return Ok(Vec::new());
    }
    let mut sql = String::from(UPSERT_HEAD);
    for i in 0..events.len() {
        if i > 0 {
            sql.push_str(", ");
        }
        sql.push('(');
        for c in 1..=15 {
            if c > 1 {
                sql.push_str(", ");
            }
            sql.push_str(&format!("${}", i * 15 + c));
        }
        sql.push(')');
    }
    sql.push_str(UPSERT_TAIL);
    let mut query = sqlx::query(&sql).persistent(false);
    for e in events {
        query = query
            .bind(&e.event_key)
            .bind(round_micros(e.occurred_at))
            .bind(machine)
            .bind(&e.category)
            .bind(&e.model)
            .bind(e.speed.as_deref())
            .bind(e.service_tier.as_deref())
            .bind(e.entrypoint.as_deref())
            .bind(e.session_id.as_deref())
            .bind(e.sidechain)
            .bind(e.input_tokens)
            .bind(e.output_tokens)
            .bind(e.cache_write5m_tokens)
            .bind(e.cache_write1h_tokens)
            .bind(e.cache_read_tokens);
    }
    let rows = query.fetch_all(&mut **tx).await?;
    rows.iter()
        .map(|r| r.try_get::<bool, _>(0).map_err(DbError::from))
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::ffi::OsStr;

    #[test]
    fn only_a_non_empty_pgoptions_is_refused_and_its_value_is_not_echoed() {
        assert!(pgoptions_problem(None).is_none());
        assert!(pgoptions_problem(Some(OsStr::new(""))).is_none());
        let e = pgoptions_problem(Some(OsStr::new("-c search_path=evil"))).unwrap();
        let text = e.to_string();
        assert!(text.contains("PGOPTIONS"), "{text}");
        assert!(!text.contains("search_path"), "{text}");
    }
}
