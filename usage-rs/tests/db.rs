//! The PostgreSQL layer against a real throwaway database (feature `db-tests`, see
//! `scripts/test-db.sh`). Only `db_down_is_an_error_not_a_panic` needs no database.

mod common;

#[cfg(feature = "db-tests")]
use chrono::{DateTime, FixedOffset};
use netis_usage_rs::config::{DbConfig, Secret};
#[cfg(feature = "db-tests")]
use netis_usage_rs::dto::Event;
#[cfg(feature = "db-tests")]
use netis_usage_rs::sanitize::Sanitized;
use std::time::{Duration, Instant};

#[cfg(feature = "db-tests")]
fn at(text: &str) -> DateTime<FixedOffset> {
    DateTime::parse_from_rfc3339(text).expect("test instant")
}

#[cfg(feature = "db-tests")]
fn ev(key: &str, when: &str, t: [i64; 5]) -> Event {
    Event {
        event_key: key.to_string(),
        occurred_at: at(when),
        category: "DIRECT".to_string(),
        model: "claude-test-1".to_string(),
        speed: None,
        service_tier: None,
        entrypoint: None,
        session_id: None,
        sidechain: false,
        input_tokens: t[0],
        output_tokens: t[1],
        cache_write5m_tokens: t[2],
        cache_write1h_tokens: t[3],
        cache_read_tokens: t[4],
    }
}

#[cfg(feature = "db-tests")]
fn batch(events: Vec<Event>) -> Sanitized {
    let last_event_at = events.iter().map(|e| e.occurred_at).max();
    Sanitized {
        events,
        skipped: 0,
        last_event_at,
    }
}

fn config_for(port: u16, params: Vec<(String, String)>) -> DbConfig {
    DbConfig {
        host: "127.0.0.1".to_string(),
        port,
        database: "postgres".to_string(),
        params,
        username: "postgres".to_string(),
        password: Secret::new("fake-password-123".to_string()),
    }
}

fn assert_no_secrets(text: &str) {
    assert!(!text.is_empty());
    assert!(!text.contains("fake-password-123"), "{text}");
    assert!(!text.contains("postgres://"), "{text}");
    assert!(!text.to_lowercase().contains("password="), "{text}");
}

#[tokio::test]
async fn db_down_is_an_error_not_a_panic() {
    // The real hang: something accepts the connection and never answers. Streams stay open on a
    // thread for the whole test.
    let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
    let port = listener.local_addr().unwrap().port();
    let (stop_tx, stop_rx) = std::sync::mpsc::channel::<()>();
    let holder = std::thread::spawn(move || {
        listener.set_nonblocking(true).unwrap();
        let mut held = Vec::new();
        while stop_rx.try_recv().is_err() {
            match listener.accept() {
                Ok((stream, _)) => held.push(stream),
                Err(_) => std::thread::sleep(Duration::from_millis(20)),
            }
        }
    });
    let started = Instant::now();
    let err = netis_usage_rs::db::Db::connect_with_timeout(
        &config_for(port, vec![]),
        2,
        Duration::from_secs(1),
    )
    .await
    .expect_err("a server that never answers is an error");
    // generous bound: only a hang (no limit at all) would fail it
    assert!(
        started.elapsed() < Duration::from_secs(15),
        "gave up late: {:?}",
        started.elapsed()
    );
    assert_no_secrets(&err.to_string());
    stop_tx.send(()).unwrap();
    holder.join().unwrap();

    // a closed port is an error too (no timing claim)
    let closed = {
        let l = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        l.local_addr().unwrap().port()
    };
    let err = netis_usage_rs::db::Db::connect_with_timeout(
        &config_for(closed, vec![]),
        2,
        Duration::from_secs(1),
    )
    .await
    .expect_err("nothing listens");
    assert_no_secrets(&err.to_string());
}

#[tokio::test]
async fn tls_url_parameters_are_refused_not_downgraded() {
    let closed = {
        let l = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        l.local_addr().unwrap().port()
    };
    let try_with = |key: &str, value: &str| {
        let config = config_for(closed, vec![(key.to_string(), value.to_string())]);
        async move {
            netis_usage_rs::db::Db::connect_with_timeout(&config, 1, Duration::from_millis(500))
                .await
                .expect_err("nothing listens")
                .to_string()
        }
    };
    for (key, value) in [
        ("ssl", "true"),
        ("ssl", "TRUE"),
        ("ssl", ""),
        ("sslmode", "require"),
        ("sslmode", "verify-full"),
    ] {
        let e = try_with(key, value).await;
        assert!(e.contains("TLS"), "{key}={value}: {e}");
        assert_no_secrets(&e);
    }
    // accepted: it gets as far as trying to connect
    for (key, value) in [
        ("ssl", "false"),
        ("sslmode", "disable"),
        ("sslmode", "prefer"),
    ] {
        let e = try_with(key, value).await;
        assert!(!e.contains("TLS"), "{key}={value}: {e}");
    }
}

#[cfg(feature = "db-tests")]
mod with_database {
    use super::*;
    use crate::common::pg::TestDb;
    use chrono::{NaiveDate, NaiveDateTime, Utc};
    use netis_usage_rs::dec::Dec;
    use netis_usage_rs::dto::Tokens;
    use netis_usage_rs::period::{SEOUL, Window};

    type EventRow = (String, String, String, i64, i64, i64, i64, i64);

    async fn event_rows(t: &TestDb) -> Vec<EventRow> {
        sqlx::query_as(
            "SELECT event_key, machine, model, input_tokens, output_tokens, cache_write_5m_tokens, \
             cache_write_1h_tokens, cache_read_tokens FROM com.claude_usage_event ORDER BY event_key",
        )
        .fetch_all(&t.sql)
        .await
        .unwrap()
    }

    async fn count(t: &TestDb, table: &str) -> i64 {
        sqlx::query_scalar(&format!("SELECT count(*) FROM com.{table}"))
            .fetch_one(&t.sql)
            .await
            .unwrap()
    }

    #[tokio::test]
    async fn schema_check_names_the_missing_table_or_column() {
        let t = TestDb::new().await;
        t.db.check_schema()
            .await
            .expect("the real V42 schema passes");

        sqlx::query("ALTER TABLE com.claude_usage_event DROP COLUMN speed")
            .execute(&t.sql)
            .await
            .unwrap();
        let e = t.db.check_schema().await.unwrap_err().to_string();
        assert!(
            e.contains("claude_usage_event") && e.contains("speed"),
            "{e}"
        );

        sqlx::query("ALTER TABLE com.claude_usage_event ADD COLUMN speed VARCHAR(20)")
            .execute(&t.sql)
            .await
            .unwrap();
        t.db.check_schema()
            .await
            .expect("column back, schema passes again");
        sqlx::query("DROP TABLE com.usage_subscription_fee")
            .execute(&t.sql)
            .await
            .unwrap();
        let e = t.db.check_schema().await.unwrap_err().to_string();
        assert!(e.contains("usage_subscription_fee"), "{e}");

        sqlx::query("DROP SCHEMA com CASCADE")
            .execute(&t.sql)
            .await
            .unwrap();
        let e = t.db.check_schema().await.unwrap_err().to_string();
        assert!(e.contains("claude_usage_event"), "{e}");
    }

    #[tokio::test]
    async fn ingest_inserts_then_updates_only_when_larger() {
        let t = TestDb::new().await;
        let first = batch(vec![
            ev("a", "2026-11-01T10:00:00+09:00", [10, 20, 0, 0, 5]),
            ev("b", "2026-11-01T10:01:00+09:00", [10, 20, 0, 0, 5]),
            ev("c", "2026-11-01T10:02:00+09:00", [10, 20, 0, 0, 5]),
        ]);
        let c = t.db.ingest("pc-1", None, &first).await.unwrap();
        assert_eq!((c.inserted, c.updated), (3, 0));

        // a: identical (neither); b: one column larger (updated); c: every column smaller (neither)
        let second = batch(vec![
            ev("a", "2026-11-01T10:00:00+09:00", [10, 20, 0, 0, 5]),
            ev("b", "2026-11-01T10:01:00+09:00", [10, 25, 0, 0, 5]),
            ev("c", "2026-11-01T10:02:00+09:00", [1, 2, 0, 0, 0]),
            ev("d", "2026-11-01T10:03:00+09:00", [1, 1, 1, 1, 1]),
        ]);
        let c = t.db.ingest("pc-2", None, &second).await.unwrap();
        assert_eq!((c.inserted, c.updated), (1, 1));

        // mixed: input lower but cache_read higher -> updated, each column keeps its own maximum
        let third = batch(vec![ev("a", "2026-11-01T10:00:00+09:00", [3, 2, 0, 7, 50])]);
        let c = t.db.ingest("pc-3", None, &third).await.unwrap();
        assert_eq!((c.inserted, c.updated), (0, 1));

        let rows = event_rows(&t).await;
        let m = "claude-test-1".to_string();
        assert_eq!(
            rows,
            vec![
                ("a".into(), "pc-1".into(), m.clone(), 10, 20, 0, 7, 50),
                ("b".into(), "pc-1".into(), m.clone(), 10, 25, 0, 0, 5),
                ("c".into(), "pc-1".into(), m.clone(), 10, 20, 0, 0, 5),
                ("d".into(), "pc-2".into(), m, 1, 1, 1, 1, 1),
            ],
            "machine and the other columns stay as first written; tokens only grow"
        );
    }

    #[tokio::test]
    async fn ingest_writes_every_field_and_exact_instant() {
        let t = TestDb::new().await;
        let mut e = ev("full", "2026-11-01T10:00:00.123456+09:00", [1, 2, 3, 4, 5]);
        e.category = "SYMPHONY".into();
        e.speed = Some("fast".into());
        e.service_tier = Some("standard".into());
        e.entrypoint = Some("cli".into());
        e.session_id = Some("sess-1".into());
        e.sidechain = true;
        t.db.ingest("pc-1", None, &batch(vec![e])).await.unwrap();
        type Row = (
            String,
            String,
            Option<String>,
            Option<String>,
            Option<String>,
            Option<String>,
            bool,
            DateTime<Utc>,
        );
        let row: Row = sqlx::query_as(
            "SELECT category, model, speed, service_tier, entrypoint, session_id, is_sidechain, occurred_at \
             FROM com.claude_usage_event",
        )
        .fetch_one(&t.sql)
        .await
        .unwrap();
        assert_eq!(row.0, "SYMPHONY");
        assert_eq!(row.2.as_deref(), Some("fast"));
        assert_eq!(row.3.as_deref(), Some("standard"));
        assert_eq!(row.4.as_deref(), Some("cli"));
        assert_eq!(row.5.as_deref(), Some("sess-1"));
        assert!(row.6);
        assert_eq!(
            row.7,
            at("2026-11-01T10:00:00.123456+09:00").with_timezone(&Utc)
        );
    }

    #[tokio::test]
    async fn ingest_is_one_transaction() {
        let t = TestDb::new().await;

        // the collector touch fails after the events were written: nothing stays
        sqlx::raw_sql(
            "CREATE FUNCTION com.boom() RETURNS trigger LANGUAGE plpgsql AS \
             $$ BEGIN RAISE EXCEPTION 'boom'; END $$; \
             CREATE TRIGGER boom BEFORE INSERT OR UPDATE ON com.claude_usage_collector \
             FOR EACH ROW EXECUTE FUNCTION com.boom();",
        )
        .execute(&t.sql)
        .await
        .unwrap();
        let b = batch(vec![
            ev("a", "2026-11-01T10:00:00+09:00", [1, 1, 1, 1, 1]),
            ev("b", "2026-11-01T10:01:00+09:00", [1, 1, 1, 1, 1]),
        ]);
        t.db.ingest("pc-1", Some(2), &b)
            .await
            .expect_err("touch fails");
        assert_eq!(count(&t, "claude_usage_event").await, 0);
        assert_eq!(count(&t, "claude_usage_collector").await, 0);
        sqlx::query("DROP TRIGGER boom ON com.claude_usage_collector")
            .execute(&t.sql)
            .await
            .unwrap();
        let c = t.db.ingest("pc-1", Some(2), &b).await.unwrap();
        assert_eq!(
            (c.inserted, c.updated),
            (2, 0),
            "no leftovers from the failed try"
        );

        // a bad row in the second chunk of a big batch undoes the first chunk too
        let mut many: Vec<Event> = (0..4500)
            .map(|i| {
                ev(
                    &format!("k{i:05}"),
                    "2026-11-02T10:00:00+09:00",
                    [1, 1, 1, 1, 1],
                )
            })
            .collect();
        many.last_mut().unwrap().category = "NOT-A-CATEGORY".into();
        t.db.ingest("pc-9", None, &batch(many))
            .await
            .expect_err("check constraint");
        assert_eq!(count(&t, "claude_usage_event").await, 2);
        let collectors = t.db.collectors().await.unwrap();
        assert_eq!(
            collectors
                .iter()
                .map(|c| c.machine.as_str())
                .collect::<Vec<_>>(),
            vec!["pc-1"],
            "the failed batch did not touch its collector"
        );
    }

    #[tokio::test]
    async fn the_collector_touch_is_inside_the_ingest_transaction() {
        let t = TestDb::new().await;
        // fails only at COMMIT: the events and the touch have both run by then
        sqlx::raw_sql(
            "CREATE FUNCTION com.boom_at_commit() RETURNS trigger LANGUAGE plpgsql AS \
             $$ BEGIN RAISE EXCEPTION 'boom at commit'; END $$; \
             CREATE CONSTRAINT TRIGGER boom AFTER INSERT ON com.claude_usage_event \
             DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION com.boom_at_commit();",
        )
        .execute(&t.sql)
        .await
        .unwrap();
        let b = batch(vec![
            ev("a", "2026-11-01T10:00:00+09:00", [1, 1, 1, 1, 1]),
            ev("b", "2026-11-01T10:01:00+09:00", [1, 1, 1, 1, 1]),
        ]);
        t.db.ingest("pc-1", Some(2), &b)
            .await
            .expect_err("the commit fails");
        assert_eq!(count(&t, "claude_usage_event").await, 0);
        assert_eq!(
            count(&t, "claude_usage_collector").await,
            0,
            "the touch must not be committed on its own"
        );
    }

    #[tokio::test]
    async fn instants_are_rounded_half_up_to_the_microsecond_like_pgjdbc() {
        let t = TestDb::new().await;
        let events = vec![
            // 7 digits: .1234565 -> .123457 (half-up; sqlx alone would truncate to .123456)
            ev("up", "2026-11-01T10:00:00.1234565+09:00", [1, 0, 0, 0, 0]),
            ev(
                "down",
                "2026-11-01T10:00:01.1234564+09:00",
                [10, 0, 0, 0, 0],
            ),
            // carries into the next second
            ev(
                "carry",
                "2026-11-01T10:00:02.9999995+09:00",
                [100, 0, 0, 0, 0],
            ),
            ev(
                "plain",
                "2026-11-01T10:00:00.123456+09:00",
                [1000, 0, 0, 0, 0],
            ),
        ];
        t.db.ingest("pc-1", None, &batch(events)).await.unwrap();
        let stored: Vec<(String, DateTime<Utc>)> = sqlx::query_as(
            "SELECT event_key, occurred_at FROM com.claude_usage_event ORDER BY event_key",
        )
        .fetch_all(&t.sql)
        .await
        .unwrap();
        let want = |text: &str| at(text).with_timezone(&Utc);
        assert_eq!(
            stored,
            vec![
                ("carry".to_string(), want("2026-11-01T10:00:03+09:00")),
                ("down".to_string(), want("2026-11-01T10:00:01.123456+09:00")),
                (
                    "plain".to_string(),
                    want("2026-11-01T10:00:00.123456+09:00")
                ),
                ("up".to_string(), want("2026-11-01T10:00:00.123457+09:00")),
            ]
        );
        // collector last_event_at is rounded the same way
        let c = t.db.collectors().await.unwrap();
        assert_eq!(c[0].last_event_at, Some(at("2026-11-01T10:00:03+09:00")));

        // a 9-digit window bound rounds half-up too: from .1234565 -> .123457 leaves out the
        // event at .123456 (truncation would have kept it); to .123456500 -> .123457 leaves out
        // the event at .123457
        let one = |from: &str, to: &str| Window {
            from: at(from),
            to: at(to),
        };
        let w = one(
            "2026-11-01T10:00:00.123456500+09:00",
            "2026-11-01T10:00:00.999999999+09:00",
        );
        let rows = t.db.aggregate(&w, "day", &[]).await.unwrap();
        assert_eq!(rows.len(), 1);
        assert_eq!(rows[0].tokens.input, 1, "only the event at .123457");
        let w = one(
            "2026-11-01T10:00:00+09:00",
            "2026-11-01T10:00:00.123456500+09:00",
        );
        let rows = t.db.aggregate(&w, "day", &[]).await.unwrap();
        assert_eq!(rows[0].tokens.input, 1000, "to = .123457 is exclusive");
        // earliest_event_at: the bound is rounded as well
        let found =
            t.db.earliest_event_at(at("2026-11-01T10:00:00.1234565+09:00"))
                .await
                .unwrap();
        assert_eq!(found, Some(at("2026-11-01T10:00:00.123457+09:00")));
        // a fee's created_at goes through the same rounding
        let d = NaiveDate::from_ymd_opt(2026, 11, 1).unwrap();
        t.db.save_fee(
            d,
            &Dec::parse("10").unwrap(),
            "admin",
            at("2026-11-15T12:00:00.1234565+09:00"),
        )
        .await
        .unwrap();
        assert_eq!(
            t.db.fees().await.unwrap()[0].created_at,
            at("2026-11-15T12:00:00.123457+09:00")
        );
    }

    #[tokio::test]
    async fn big_batches_are_split_and_fully_counted() {
        let t = TestDb::new().await;
        let many: Vec<Event> = (0..4500)
            .map(|i| {
                ev(
                    &format!("k{i:05}"),
                    "2026-11-02T10:00:00+09:00",
                    [1, 2, 3, 4, 5],
                )
            })
            .collect();
        let c =
            t.db.ingest("pc-1", None, &batch(many.clone()))
                .await
                .unwrap();
        assert_eq!((c.inserted, c.updated), (4500, 0));
        let c = t.db.ingest("pc-1", None, &batch(many)).await.unwrap();
        assert_eq!((c.inserted, c.updated), (0, 0), "same values: neither");
        assert_eq!(count(&t, "claude_usage_event").await, 4500);
    }

    #[tokio::test]
    async fn concurrent_batches_with_the_same_key_keep_the_max() {
        let t = TestDb::new().await;
        let workers: i64 = 8;
        let keys: Vec<String> = (0..60).map(|i| format!("shared-{i:03}")).collect();
        let mut tasks = Vec::new();
        for w in 0..workers {
            let db = t.db.clone();
            let keys = keys.clone();
            tasks.push(tokio::spawn(async move {
                // keys in sorted order, like the sanitizer's output, so no lock-order deadlocks
                let events = keys
                    .iter()
                    .enumerate()
                    .map(|(i, k)| {
                        let i = i as i64;
                        ev(
                            k,
                            "2026-11-03T10:00:00+09:00",
                            [
                                w * 10 + i,
                                (workers - w) * 10,
                                (w * 7 + i) % 13,
                                w,
                                (workers - w) * i,
                            ],
                        )
                    })
                    .collect();
                db.ingest(&format!("pc-{w}"), None, &batch(events))
                    .await
                    .unwrap()
            }));
        }
        let (mut inserted, mut updated) = (0, 0);
        for task in tasks {
            let c = task.await.unwrap();
            inserted += c.inserted;
            updated += c.updated;
        }
        assert_eq!(inserted, keys.len(), "each key is inserted exactly once");
        assert!(updated <= keys.len() * (workers as usize - 1));
        let rows = event_rows(&t).await;
        assert_eq!(rows.len(), keys.len());
        for (i, row) in rows.iter().enumerate() {
            let i = i as i64;
            let max = |f: &dyn Fn(i64) -> i64| (0..workers).map(f).max().unwrap();
            assert_eq!(row.3, max(&|w| w * 10 + i), "input of {}", row.0);
            assert_eq!(row.4, max(&|w| (workers - w) * 10), "output of {}", row.0);
            assert_eq!(
                row.5,
                max(&|w| (w * 7 + i) % 13),
                "cache_write_5m of {}",
                row.0
            );
            assert_eq!(row.6, max(&|w| w), "cache_write_1h of {}", row.0);
            assert_eq!(
                row.7,
                max(&|w| (workers - w) * i),
                "cache_read of {}",
                row.0
            );
        }
    }

    #[tokio::test]
    async fn empty_batch_touches_the_collector() {
        let t = TestDb::new().await;
        let c = t.db.ingest("pc-1", Some(4), &batch(vec![])).await.unwrap();
        assert_eq!((c.inserted, c.updated), (0, 0));
        let rows = t.db.collectors().await.unwrap();
        assert_eq!(rows.len(), 1);
        assert_eq!(rows[0].machine, "pc-1");
        assert_eq!(rows[0].unreadable_lines, 4);
        assert_eq!(rows[0].last_event_at, None);
        let reported = rows[0].last_reported_at.expect("reported");
        let age = (Utc::now() - reported.with_timezone(&Utc))
            .num_seconds()
            .abs();
        assert!(
            age < 60,
            "last_reported_at is the database's now(), {age}s off"
        );
        assert_eq!(reported.offset(), &SEOUL);

        // a later batch: last_event_at only moves forward, unreadable_lines is overwritten,
        // an absent count is 0
        let b = batch(vec![ev("a", "2026-11-01T10:00:00+09:00", [1, 1, 1, 1, 1])]);
        t.db.ingest("pc-1", Some(1), &b).await.unwrap();
        let older = batch(vec![ev("b", "2026-10-31T10:00:00+09:00", [1, 1, 1, 1, 1])]);
        t.db.ingest("pc-1", None, &older).await.unwrap();
        t.db.ingest("pc-2", Some(9), &batch(vec![])).await.unwrap();
        let rows = t.db.collectors().await.unwrap();
        assert_eq!(
            rows.iter().map(|r| r.machine.as_str()).collect::<Vec<_>>(),
            vec!["pc-1", "pc-2"],
            "ordered by machine"
        );
        assert_eq!(rows[0].last_event_at, Some(at("2026-11-01T10:00:00+09:00")));
        assert_eq!(rows[0].unreadable_lines, 0);
        assert_eq!(rows[1].unreadable_lines, 9);
    }

    #[tokio::test]
    async fn aggregate_buckets_in_seoul_time_and_flags_thresholds() {
        let t = TestDb::new().await;
        let day = |d: &str| {
            NaiveDateTime::parse_from_str(&format!("{d}T00:00:00"), "%Y-%m-%dT%H:%M:%S").unwrap()
        };
        let mut fast = ev("fast", "2026-11-01T09:00:00+09:00", [100, 1, 0, 0, 0]);
        fast.speed = Some("fast".into());
        let mut sym = ev("sym", "2026-11-01T09:30:00+09:00", [100, 1, 0, 0, 0]);
        sym.category = "SYMPHONY".into();
        let events = vec![
            // 15:00 UTC on the 31st is midnight on the 1st in Seoul
            ev("a-small", "2026-11-01T00:00:00+09:00", [100, 10, 5, 5, 40]), // prompt 150
            ev("b-small", "2026-11-01T23:59:59+09:00", [60, 20, 0, 0, 0]),   // prompt 60
            ev("c-mid", "2026-11-01T12:00:00+09:00", [200, 30, 0, 0, 100]),  // prompt 300
            ev(
                "d-big",
                "2026-11-01T13:00:00+09:00",
                [1000, 5_000_000_000, 0, 0, 1_000_000],
            ), // prompt 1_001_000
            ev("e-next", "2026-11-02T00:00:00+09:00", [7, 7, 7, 7, 7]),
            fast,
            sym,
        ];
        t.db.ingest("pc-1", None, &batch(events)).await.unwrap();

        let w = Window {
            from: at("2026-11-01T00:00:00+09:00"),
            to: at("2026-11-03T00:00:00+09:00"),
        };
        let mut rows = t.db.aggregate(&w, "day", &[200, 1000]).await.unwrap();
        rows.sort_by(|a, b| {
            (a.bucket, &a.category, &a.speed, &a.over).cmp(&(
                b.bucket,
                &b.category,
                &b.speed,
                &b.over,
            ))
        });
        let got: Vec<_> = rows
            .iter()
            .map(|r| {
                (
                    r.bucket,
                    r.category.as_str(),
                    r.speed.as_deref(),
                    r.over.clone(),
                    r.tokens,
                )
            })
            .collect();
        let tk = |input, output, w5, w1, read| Tokens {
            input,
            output,
            cache_write5m: w5,
            cache_write1h: w1,
            cache_read: read,
        };
        assert_eq!(
            got,
            vec![
                // DIRECT, no speed, below both thresholds: a-small (150) + b-small (60)
                (
                    day("2026-11-01"),
                    "DIRECT",
                    None,
                    vec![false, false],
                    tk(160, 30, 5, 5, 40)
                ),
                // only the first threshold: c-mid (300)
                (
                    day("2026-11-01"),
                    "DIRECT",
                    None,
                    vec![true, false],
                    tk(200, 30, 0, 0, 100)
                ),
                // both: d-big, output sum beyond i32
                (
                    day("2026-11-01"),
                    "DIRECT",
                    None,
                    vec![true, true],
                    tk(1000, 5_000_000_000, 0, 0, 1_000_000)
                ),
                (
                    day("2026-11-01"),
                    "DIRECT",
                    Some("fast"),
                    vec![false, false],
                    tk(100, 1, 0, 0, 0)
                ),
                (
                    day("2026-11-01"),
                    "SYMPHONY",
                    None,
                    vec![false, false],
                    tk(100, 1, 0, 0, 0)
                ),
                (
                    day("2026-11-02"),
                    "DIRECT",
                    None,
                    vec![false, false],
                    tk(7, 7, 7, 7, 7)
                ),
            ]
        );
        assert!(rows.iter().all(|r| r.model == "claude-test-1"));

        // other units and no thresholds
        let week = t.db.aggregate(&w, "week", &[]).await.unwrap();
        assert!(!week.is_empty());
        let mut weeks: Vec<_> = week.iter().map(|r| r.bucket).collect();
        weeks.sort();
        weeks.dedup();
        assert_eq!(
            weeks,
            vec![day("2026-10-26"), day("2026-11-02")],
            "ISO weeks start on Monday (Sunday 11-01 is in the week of 10-26)"
        );
        assert!(week.iter().all(|r| r.over.is_empty()));
        let month = t.db.aggregate(&w, "month", &[]).await.unwrap();
        assert!(month.iter().all(|r| r.bucket == day("2026-11-01")));
    }

    #[tokio::test]
    async fn aggregate_window_is_half_open() {
        let t = TestDb::new().await;
        let events = vec![
            ev(
                "1-before",
                "2026-11-01T09:59:59.999999+09:00",
                [1, 0, 0, 0, 0],
            ),
            ev("2-from", "2026-11-01T10:00:00+09:00", [10, 0, 0, 0, 0]),
            ev("3-inside", "2026-11-01T10:30:00+09:00", [100, 0, 0, 0, 0]),
            ev("4-to", "2026-11-01T11:00:00+09:00", [1000, 0, 0, 0, 0]),
        ];
        t.db.ingest("pc-1", None, &batch(events)).await.unwrap();
        let w = Window {
            from: at("2026-11-01T10:00:00+09:00"),
            to: at("2026-11-01T11:00:00+09:00"),
        };
        let rows = t.db.aggregate(&w, "day", &[]).await.unwrap();
        assert_eq!(rows.len(), 1);
        assert_eq!(rows[0].tokens.input, 110, "from is in, to is out");

        // an empty or inverted window gives nothing
        let same = Window {
            from: w.from,
            to: w.from,
        };
        assert!(t.db.aggregate(&same, "day", &[]).await.unwrap().is_empty());
        let inverted = Window {
            from: w.to,
            to: w.from,
        };
        assert!(
            t.db.aggregate(&inverted, "day", &[])
                .await
                .unwrap()
                .is_empty()
        );
    }

    #[tokio::test]
    async fn aggregate_sum_overflow_is_an_error_not_a_wrong_number() {
        let t = TestDb::new().await;
        let events = vec![
            ev("a", "2026-11-01T10:00:00+09:00", [i64::MAX, 0, 0, 0, 0]),
            ev("b", "2026-11-01T10:01:00+09:00", [i64::MAX, 0, 0, 0, 0]),
        ];
        t.db.ingest("pc-1", None, &batch(events)).await.unwrap();
        let w = Window {
            from: at("2026-11-01T00:00:00+09:00"),
            to: at("2026-11-02T00:00:00+09:00"),
        };
        t.db.aggregate(&w, "day", &[])
            .await
            .expect_err("sum does not fit a long");
    }

    #[tokio::test]
    async fn earliest_event_at_is_the_first_at_or_after_the_bound() {
        let t = TestDb::new().await;
        let from = at("2026-10-01T00:00:00+09:00");
        assert_eq!(t.db.earliest_event_at(from).await.unwrap(), None);
        let events = vec![
            ev("old", "2026-09-30T23:59:59+09:00", [1, 1, 1, 1, 1]),
            ev("first", "2026-10-01T00:00:00+09:00", [1, 1, 1, 1, 1]),
            ev("later", "2026-10-05T00:00:00+09:00", [1, 1, 1, 1, 1]),
        ];
        t.db.ingest("pc-1", None, &batch(events)).await.unwrap();
        assert_eq!(
            t.db.earliest_event_at(from).await.unwrap(),
            Some(at("2026-10-01T00:00:00+09:00"))
        );
        let found =
            t.db.earliest_event_at(at("2026-10-02T00:00:00+09:00"))
                .await
                .unwrap();
        assert_eq!(found, Some(at("2026-10-05T00:00:00+09:00")));
        assert_eq!(found.unwrap().offset(), &SEOUL);
        assert_eq!(
            t.db.earliest_event_at(at("2027-01-01T00:00:00+09:00"))
                .await
                .unwrap(),
            None
        );
    }

    #[tokio::test]
    async fn fees_latest_first_and_save_upserts_by_date() {
        let t = TestDb::new().await;
        assert!(t.db.fees().await.unwrap().is_empty());
        let d = |y, m, day| NaiveDate::from_ymd_opt(y, m, day).unwrap();
        let fee = |text: &str| Dec::parse(text).unwrap();
        let now = at("2026-11-15T12:00:00.123456+09:00");

        let nov =
            t.db.save_fee(d(2026, 11, 1), &fee("200.00"), "admin", now)
                .await
                .unwrap();
        let oct =
            t.db.save_fee(d(2026, 10, 1), &fee("199.99"), "admin", now)
                .await
                .unwrap();
        assert_eq!(nov.effective_from, d(2026, 11, 1));
        assert_eq!(nov.currency, "USD");
        assert_eq!(nov.created_by, "admin");
        assert_eq!(nov.created_at, now);
        assert_eq!(nov.created_at.offset(), &SEOUL);
        assert_ne!(nov.id, oct.id);

        let list = t.db.fees().await.unwrap();
        assert_eq!(
            list.iter().map(|f| f.effective_from).collect::<Vec<_>>(),
            vec![d(2026, 11, 1), d(2026, 10, 1)],
            "latest first"
        );
        assert_eq!(list[1].monthly_fee.to_plain_string(), "199.99");
        assert_eq!(
            list[0].created_at, now,
            "microseconds survive the round trip"
        );
        assert_eq!(list[0].created_at.offset(), &SEOUL);

        // the same start date overwrites amount, author and time, and keeps the row
        let later = at("2026-11-20T08:00:00+09:00");
        let again =
            t.db.save_fee(d(2026, 11, 1), &fee("250"), "other", later)
                .await
                .unwrap();
        assert_eq!(again.id, nov.id);
        assert_eq!(again.created_by, "other");
        assert_eq!(again.created_at, later);
        assert_eq!(
            again.monthly_fee.to_plain_string(),
            "250",
            "the view carries the amount as sent, like the entity"
        );
        let list = t.db.fees().await.unwrap();
        assert_eq!(list.len(), 2);
        assert_eq!(
            list[0].monthly_fee.to_plain_string(),
            "250.00",
            "the column has scale 2"
        );
        assert_eq!(list[0].created_by, "other");
        assert_eq!(list[0].created_at, later);

        // exact, no floating point: more digits than f64 holds
        t.db.save_fee(d(2026, 12, 1), &fee("9999999999.99"), "admin", now)
            .await
            .unwrap();
        assert_eq!(
            t.db.fees().await.unwrap()[0].monthly_fee.to_plain_string(),
            "9999999999.99"
        );

        // the table's rule: a fee must be positive
        t.db.save_fee(d(2027, 1, 1), &Dec::zero(), "admin", now)
            .await
            .expect_err("monthly_fee > 0");
        assert_eq!(t.db.fees().await.unwrap().len(), 3);
    }
}
