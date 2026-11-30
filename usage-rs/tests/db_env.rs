//! Ambient `PG*` variables must not change the connection. Environment changes are process-wide,
//! so this is the only test in its own binary, and it puts the environment back before the
//! test database is dropped.
#![cfg(feature = "db-tests")]

mod common;

use common::pg::TestDb;
use netis_usage_rs::db::Db;
use netis_usage_rs::dto::Event;
use netis_usage_rs::sanitize::Sanitized;
use sqlx::ConnectOptions;
use std::str::FromStr;

/// Removes the variable even when the test panics (declared after the `TestDb`, so it drops first).
struct Restore(&'static str);

impl Drop for Restore {
    fn drop(&mut self) {
        // SAFETY: single-threaded use at the end of the only test of this binary.
        unsafe { std::env::remove_var(self.0) };
    }
}

#[tokio::test]
async fn ambient_pgoptions_does_not_change_the_connection() {
    let t = TestDb::new().await;
    let url = std::env::var(common::pg::URL_VAR).unwrap();
    let _restore = Restore("PGOPTIONS");
    // SAFETY: no other thread of this binary reads the environment concurrently.
    unsafe { std::env::set_var("PGOPTIONS", "-c default_transaction_read_only=on") };

    // control: a plain sqlx connection does pick it up (so the variable would matter)
    let mut plain = sqlx::postgres::PgConnectOptions::from_str(&url)
        .unwrap()
        .database(&t.config.database)
        .connect()
        .await
        .unwrap();
    let control = sqlx::query("CREATE TABLE public.control (i int)")
        .execute(&mut plain)
        .await;
    assert!(control.is_err(), "PGOPTIONS would make writes fail");

    // the service connection ignores it
    let db = Db::connect(&t.config, 1).await.unwrap();
    let event = Event {
        event_key: "k".into(),
        occurred_at: chrono::DateTime::parse_from_rfc3339("2026-11-01T10:00:00+09:00").unwrap(),
        category: "DIRECT".into(),
        model: "m".into(),
        speed: None,
        service_tier: None,
        entrypoint: None,
        session_id: None,
        sidechain: false,
        input_tokens: 1,
        output_tokens: 1,
        cache_write5m_tokens: 0,
        cache_write1h_tokens: 0,
        cache_read_tokens: 0,
    };
    let batch = Sanitized {
        last_event_at: Some(event.occurred_at),
        events: vec![event],
        skipped: 0,
    };
    let counts = db.ingest("pc-1", None, &batch).await.unwrap();
    assert_eq!((counts.inserted, counts.updated), (1, 0));
    assert_eq!(
        std::env::var("PGOPTIONS").as_deref(),
        Ok("-c default_transaction_read_only=on"),
        "connect puts the variable back"
    );
}
