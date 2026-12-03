//! netis-usage-rs: the usage ingest and admin usage reports.
//!
//! Start: settings from the environment → JWKS URL check → database pool → schema check →
//! listen on `0.0.0.0:<port>` (other PCs on the LAN send ingest batches) → the ready line
//! `usage-rs started: port=<p>` → serve until Ctrl-C / terminate, then finish running requests
//! for at most 10 seconds. While serving, a request head must arrive within 30 seconds (also
//! between keep-alive requests), a connection with no request running and no bytes moving for 60
//! seconds is shut down gracefully and dropped if still silent 60 seconds later, and at most 64
//! connections are served at once (`http::ServeLimits::PRODUCTION`). A start-up failure prints
//! one `usage-rs fatal: <reason>` line (never a secret) and exits with 1.

use netis_usage_rs::auth::JwtVerifier;
use netis_usage_rs::config::Config;
use netis_usage_rs::contract::PriceBook;
use netis_usage_rs::db::Db;
use netis_usage_rs::http::{self, AppState};
use netis_usage_rs::log;
use std::collections::HashMap;
use std::process::ExitCode;

/// Database pool size.
const POOL_SIZE: u32 = 5;

fn fatal(reason: &str) -> ExitCode {
    log::error(&log::fatal_line(reason));
    ExitCode::from(1)
}

fn main() -> ExitCode {
    // Variables that are not valid UTF-8 are skipped (none of ours can be).
    let env: HashMap<String, String> = std::env::vars_os()
        .filter_map(|(k, v)| Some((k.into_string().ok()?, v.into_string().ok()?)))
        .collect();
    let config = match Config::from_env_with(&env) {
        Ok(c) => c,
        Err(reason) => return fatal(&reason),
    };
    let verifier = match JwtVerifier::new(&config.jwks_url, &config.issuer) {
        Ok(v) => v,
        Err(reason) => return fatal(&reason.to_string()),
    };
    let runtime = match tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()
    {
        Ok(rt) => rt,
        Err(e) => return fatal(&format!("cannot start the async runtime: {}", e.kind())),
    };
    match runtime.block_on(run(config, verifier)) {
        Ok(()) => ExitCode::SUCCESS,
        Err(reason) => fatal(&reason),
    }
}

async fn run(config: Config, verifier: JwtVerifier) -> Result<(), String> {
    let db = Db::connect(&config.db, POOL_SIZE)
        .await
        .map_err(|e| e.to_string())?;
    db.check_schema()
        .await
        .map_err(|e| format!("schema check failed: {e}"))?;
    let listener = tokio::net::TcpListener::bind(("0.0.0.0", config.port))
        .await
        .map_err(|e| format!("cannot listen on port {}: {}", config.port, e.kind()))?;
    let port = listener
        .local_addr()
        .map(|a| a.port())
        .unwrap_or(config.port);
    let state = AppState::new(
        db,
        PriceBook::from_contract(),
        config.count_from,
        config.worker_key,
        verifier,
    );
    log::info(&format!("usage-rs started: port={port}"));
    http::serve(
        listener,
        http::router(state),
        stop_signal(),
        http::ServeLimits::PRODUCTION,
    )
    .await
    .map_err(|e| format!("server stopped: {}", e.kind()))?;
    log::info("usage-rs stopped");
    Ok(())
}

/// Ctrl-C everywhere; on Windows also the console close / shutdown events, on Unix SIGTERM.
async fn stop_signal() {
    #[cfg(windows)]
    {
        use tokio::signal::windows;
        let close = windows::ctrl_close();
        let shutdown = windows::ctrl_shutdown();
        let brk = windows::ctrl_break();
        match (close, shutdown, brk) {
            (Ok(mut close), Ok(mut shutdown), Ok(mut brk)) => {
                tokio::select! {
                    _ = tokio::signal::ctrl_c() => {}
                    _ = close.recv() => {}
                    _ = shutdown.recv() => {}
                    _ = brk.recv() => {}
                }
            }
            _ => {
                let _ = tokio::signal::ctrl_c().await;
            }
        }
    }
    #[cfg(unix)]
    {
        use tokio::signal::unix::{SignalKind, signal};
        match signal(SignalKind::terminate()) {
            Ok(mut term) => {
                tokio::select! {
                    _ = tokio::signal::ctrl_c() => {}
                    _ = term.recv() => {}
                }
            }
            Err(_) => {
                let _ = tokio::signal::ctrl_c().await;
            }
        }
    }
    log::info("usage-rs stopping: finishing running requests");
}
