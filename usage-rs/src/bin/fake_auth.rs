//! fake-auth: a stand-in for the auth server for tests (feature `test-bins`).
//!
//! Generates a 2048-bit RSA key, serves its JWKS at `http://127.0.0.1:<port>/oauth2/jwks`, prints
//! signed tokens and serves until Ctrl-C. The tokens have the shape netis-auth issues and Spring's
//! resource server accepts (RS256, `kid`, `iss`, `exp`, `iat`, `nbf`, `sub`, `username`,
//! `authorities` array), so the same program can stand in for the auth server of the Java API.
//!
//! ```text
//! fake-auth --issuer <iss> [--port <p>] [--user <name>] [--authorities A,B] [--ttl-secs <n>] [--kid <id>]
//! ```
//!
//! Output (stdout), one per line:
//! `jwks=<url>`, `token=<user with the given authorities>`, `user-token=<same user, ROLE_USER only>`,
//! `expired-token=<expired an hour ago>`, `wrong-issuer-token=<iss + "-wrong">`, then `fake-auth ready`.

use netis_usage_rs::fake_auth::{FakeKey, JwksServer, claims, generate_key, jwks, now_secs};
use std::io::Write;
use std::process::ExitCode;

struct Args {
    issuer: String,
    port: u16,
    user: String,
    authorities: Vec<String>,
    ttl_secs: i64,
    kid: String,
}

const USAGE: &str = "usage: fake-auth --issuer <iss> [--port <p>] [--user <name>] \
[--authorities A,B] [--ttl-secs <n>] [--kid <id>]";

fn parse(mut it: impl Iterator<Item = String>) -> Result<Args, String> {
    let mut args = Args {
        issuer: String::new(),
        port: 0,
        user: "admin".to_string(),
        authorities: vec!["ROLE_ADMIN".to_string(), "ROLE_USER".to_string()],
        ttl_secs: 3600,
        kid: "fake-auth-1".to_string(),
    };
    while let Some(flag) = it.next() {
        let value = it.next().ok_or_else(|| format!("{flag} needs a value"))?;
        match flag.as_str() {
            "--issuer" => args.issuer = value,
            "--port" => args.port = value.parse().map_err(|_| "bad --port".to_string())?,
            "--user" => args.user = value,
            "--authorities" => {
                args.authorities = value
                    .split(',')
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(str::to_string)
                    .collect();
            }
            "--ttl-secs" => {
                args.ttl_secs = value.parse().map_err(|_| "bad --ttl-secs".to_string())?;
            }
            "--kid" => args.kid = value,
            other => return Err(format!("unknown option {other}")),
        }
    }
    if args.issuer.is_empty() {
        return Err("--issuer is required".to_string());
    }
    Ok(args)
}

fn main() -> ExitCode {
    let args = match parse(std::env::args().skip(1)) {
        Ok(a) => a,
        Err(e) => {
            eprintln!("fake-auth: {e}\n{USAGE}");
            return ExitCode::from(2);
        }
    };
    let rt = match tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()
    {
        Ok(rt) => rt,
        Err(e) => {
            eprintln!("fake-auth: runtime: {e}");
            return ExitCode::FAILURE;
        }
    };
    rt.block_on(run(args))
}

async fn run(args: Args) -> ExitCode {
    let key = FakeKey::new(&generate_key(), &args.kid);
    let server = JwksServer::new(jwks(&[&key]));
    let listener = match tokio::net::TcpListener::bind(("127.0.0.1", args.port)).await {
        Ok(l) => l,
        Err(e) => {
            eprintln!("fake-auth: bind: {e}");
            return ExitCode::FAILURE;
        }
    };
    let port = listener.local_addr().map(|a| a.port()).unwrap_or(args.port);
    let now = now_secs();
    let authorities: Vec<&str> = args.authorities.iter().map(String::as_str).collect();
    let token = key.sign(&claims(
        &args.user,
        &authorities,
        &args.issuer,
        now,
        args.ttl_secs,
    ));
    let user_token = key.sign(&claims(
        &args.user,
        &["ROLE_USER"],
        &args.issuer,
        now,
        args.ttl_secs,
    ));
    let expired = key.sign(&claims(
        &args.user,
        &authorities,
        &args.issuer,
        now - 7200,
        3600,
    ));
    let wrong_issuer = key.sign(&claims(
        &args.user,
        &authorities,
        &format!("{}-wrong", args.issuer),
        now,
        args.ttl_secs,
    ));
    {
        let mut out = std::io::stdout().lock();
        let _ = writeln!(out, "jwks=http://127.0.0.1:{port}/oauth2/jwks");
        let _ = writeln!(out, "token={token}");
        let _ = writeln!(out, "user-token={user_token}");
        let _ = writeln!(out, "expired-token={expired}");
        let _ = writeln!(out, "wrong-issuer-token={wrong_issuer}");
        let _ = writeln!(out, "fake-auth ready");
        let _ = out.flush();
    }
    let shutdown = async {
        let _ = tokio::signal::ctrl_c().await;
    };
    match server.serve(listener, shutdown).await {
        Ok(()) => ExitCode::SUCCESS,
        Err(e) => {
            eprintln!("fake-auth: serve: {e}");
            ExitCode::FAILURE
        }
    }
}
