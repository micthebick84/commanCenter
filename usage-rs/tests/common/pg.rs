//! A throwaway database per test, on the cluster `scripts/test-db.sh` starts.
//!
//! Each test creates its own database (`usage_rs_t_*`), creates the schema `com` in it and applies
//! the repository's real `V42__claude_usage.sql`, so the production SQL (with its `com.` prefix)
//! runs unchanged and tests cannot disturb each other. The database is dropped with the value.
//! With the feature on and `USAGE_RS_TEST_DATABASE_URL` missing, `TestDb::new` panics: these
//! tests fail rather than skip.

use netis_usage_rs::config::{DbConfig, Secret};
use netis_usage_rs::db::Db;
use sqlx::postgres::{PgConnectOptions, PgPool, PgPoolOptions};
use sqlx::{ConnectOptions, Connection, Executor};
use std::str::FromStr;
use std::sync::atomic::{AtomicU32, Ordering};

pub const URL_VAR: &str = "USAGE_RS_TEST_DATABASE_URL";
static NEXT: AtomicU32 = AtomicU32::new(0);

pub struct TestDb {
    /// The code under test, connected as production code connects.
    pub db: Db,
    /// A second pool on the same database for the test's own SQL.
    pub sql: PgPool,
    pub config: DbConfig,
    admin: PgConnectOptions,
    name: String,
}

fn admin_options() -> PgConnectOptions {
    let url = std::env::var(URL_VAR).unwrap_or_else(|_| {
        panic!(
            "{URL_VAR} is not set. The db-tests feature needs a throwaway PostgreSQL: start one \
             with usage-rs/scripts/test-db.sh start and export the printed URL"
        )
    });
    PgConnectOptions::from_str(&url).unwrap_or_else(|_| panic!("{URL_VAR} is not a PostgreSQL URL"))
}

fn migration() -> String {
    let path = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../src/main/resources/db/migration/V42__claude_usage.sql");
    std::fs::read_to_string(&path).unwrap_or_else(|e| panic!("read {}: {e}", path.display()))
}

impl TestDb {
    /// A new empty database with schema `com` and V42 applied.
    pub async fn new() -> TestDb {
        let admin = admin_options();
        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .subsec_nanos();
        let name = format!(
            "usage_rs_t_{}_{}_{nanos}",
            std::process::id(),
            NEXT.fetch_add(1, Ordering::SeqCst)
        );
        let mut conn = admin.connect().await.expect("connect to the test cluster");
        conn.execute(format!("CREATE DATABASE \"{name}\"").as_str())
            .await
            .expect("create the test database");
        conn.close().await.ok();

        let options = admin.clone().database(&name);
        let mut conn = options
            .connect()
            .await
            .expect("connect to the test database");
        conn.execute("CREATE SCHEMA com")
            .await
            .expect("create schema com");
        conn.execute(sqlx::raw_sql(&migration()))
            .await
            .expect("apply V42");
        conn.close().await.ok();

        let config = DbConfig {
            host: admin.get_host().to_string(),
            port: admin.get_port(),
            database: name.clone(),
            params: Vec::new(),
            username: admin.get_username().to_string(),
            password: Secret::new(String::new()),
        };
        let db = Db::connect(&config, 4).await.expect("Db::connect");
        let sql = PgPoolOptions::new()
            .max_connections(2)
            .connect_with(options)
            .await
            .expect("test pool");
        TestDb {
            db,
            sql,
            config,
            admin,
            name,
        }
    }
}

impl Drop for TestDb {
    fn drop(&mut self) {
        let admin = self.admin.clone();
        let name = self.name.clone();
        // A separate thread with its own runtime: Drop cannot await, and this may run while the
        // test's runtime is shutting down after a panic.
        let _ = std::thread::spawn(move || {
            let Ok(rt) = tokio::runtime::Builder::new_current_thread()
                .enable_all()
                .build()
            else {
                return;
            };
            rt.block_on(async move {
                if let Ok(mut conn) = admin.connect().await {
                    let _ = conn
                        .execute(
                            format!("DROP DATABASE IF EXISTS \"{name}\" WITH (FORCE)").as_str(),
                        )
                        .await;
                    let _ = conn.close().await;
                }
            });
        })
        .join();
    }
}
