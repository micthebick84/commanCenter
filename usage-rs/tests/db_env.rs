//! Ambient `PG*` variables must not change the connection. The environment is only ever set on a
//! child process (the real binary), never on this test process: no `unsafe` env calls.
//! - `PGOPTIONS` (non-empty) refuses to connect: sqlx would send it as session options and there
//!   is no way to clear it.
//! - Every other variable sqlx reads is overridden by an explicit option from the config.
#![cfg(feature = "db-tests")]

mod common;

use common::pg::TestDb;
use std::io::{BufRead, BufReader};
use std::process::{Command, Stdio};
use std::sync::mpsc;
use std::time::Duration;

/// Kills the child on drop, so a failing test leaves no process.
struct Child(std::process::Child);

impl Drop for Child {
    fn drop(&mut self) {
        let _ = self.0.kill();
        let _ = self.0.wait();
    }
}

fn service(t: &TestDb, extra: &[(&str, &str)]) -> Command {
    let port = std::net::TcpListener::bind("127.0.0.1:0")
        .unwrap()
        .local_addr()
        .unwrap()
        .port();
    let mut cmd = Command::new(env!("CARGO_BIN_EXE_netis-usage-rs"));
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
            t.config.host, t.config.port, t.config.database
        ),
    )
    .env("SPRING_DATASOURCE_USERNAME", &t.config.username)
    .env("SPRING_DATASOURCE_PASSWORD", "fake-password-123")
    .env("WORKER_API_KEY", "fake-worker-key-123")
    // nothing listens there; no token is verified in these tests
    .env("USAGE_RS_JWKS_URL", "http://127.0.0.1:9/oauth2/jwks")
    .env("USAGE_RS_ISSUER", "https://auth.example.test")
    .env("USAGE_RS_PORT", port.to_string());
    for (k, v) in extra {
        cmd.env(k, v);
    }
    cmd.stdout(Stdio::piped()).stderr(Stdio::null());
    cmd
}

/// Lines of stdout until the ready line, the fatal line or the deadline.
fn first_outcome(child: &mut std::process::Child) -> Vec<String> {
    let stdout = child.stdout.take().unwrap();
    let (tx, rx) = mpsc::channel();
    std::thread::spawn(move || {
        for line in BufReader::new(stdout).lines().map_while(Result::ok) {
            if tx.send(line).is_err() {
                break;
            }
        }
    });
    let mut lines = Vec::new();
    while let Ok(line) = rx.recv_timeout(Duration::from_secs(30)) {
        let done = line.contains("usage-rs started:") || line.contains("usage-rs fatal:");
        lines.push(line);
        if done {
            break;
        }
    }
    lines
}

#[tokio::test]
async fn ambient_pgoptions_refuses_to_connect_without_echoing_it() {
    let t = TestDb::new().await;
    let value = "-c default_transaction_read_only=on";
    let mut child = Child(
        service(&t, &[("PGOPTIONS", value)])
            .spawn()
            .expect("start netis-usage-rs"),
    );
    let lines = first_outcome(&mut child.0);
    let text = lines.join("\n");
    assert!(text.contains("usage-rs fatal:"), "{text}");
    assert!(text.contains("PGOPTIONS"), "{text}");
    assert!(!text.contains("default_transaction_read_only"), "{text}");
    let status = child.0.wait().unwrap();
    assert_eq!(status.code(), Some(1));
}

#[tokio::test]
async fn other_pg_variables_do_not_change_the_connection() {
    let t = TestDb::new().await;
    // each would point the connection elsewhere if it were used (sqlx-postgres 0.8
    // `PgConnectOptions::new_without_pgpass` reads all of them); an empty PGOPTIONS is harmless
    let mut child = Child(
        service(
            &t,
            &[
                ("PGHOST", "192.0.2.10"),
                ("PGHOSTADDR", "192.0.2.10"),
                ("PGPORT", "1"),
                ("PGUSER", "nobody"),
                ("PGPASSWORD", "wrong-password"),
                ("PGDATABASE", "no_such_database"),
                ("PGSSLMODE", "require"),
                ("PGSSLROOTCERT", "C:/no/such/root.crt"),
                ("PGSSLCERT", "C:/no/such/client.crt"),
                ("PGSSLKEY", "C:/no/such/client.key"),
                ("PGAPPNAME", "not-the-service"),
                ("PGOPTIONS", ""),
                ("PGPASSFILE", "C:/no/such/pgpass"),
            ],
        )
        .spawn()
        .expect("start netis-usage-rs"),
    );
    let lines = first_outcome(&mut child.0);
    let text = lines.join("\n");
    assert!(text.contains("usage-rs started: port="), "{text}");
    // the pool's sessions are ours, under our name, on the configured database
    let names: Vec<String> = sqlx::query_scalar(
        "SELECT application_name::text FROM pg_stat_activity \
         WHERE datname = current_database() AND pid <> pg_backend_pid() AND usename IS NOT NULL",
    )
    .fetch_all(&t.sql)
    .await
    .unwrap();
    assert!(
        names.iter().any(|n| n == "netis-usage-rs"),
        "sessions: {names:?}"
    );
    assert!(!names.iter().any(|n| n == "not-the-service"), "{names:?}");
}
