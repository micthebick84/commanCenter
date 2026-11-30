//! Service settings from the environment. `Config::from_env_with` takes the environment as a map
//! so tests never touch the real one. Errors name the variable and never carry its value.

use crate::contract;
use crate::period::parse_iso_date;
use chrono::NaiveDate;
use std::collections::HashMap;
use std::fmt;

const DEFAULT_PORT: u16 = 8095;
const DEFAULT_PG_PORT: u16 = 5432;
const JDBC_PREFIX: &str = "jdbc:postgresql://";
const JDBC_SHAPE: &str = "jdbc:postgresql://host[:port]/database[?params]";

/// A secret value (worker key, database password). `Debug` and `Display` print `***`; read the
/// value with [`Secret::expose`] only where it is used.
#[derive(Clone)]
pub struct Secret(String);

impl Secret {
    pub fn new(value: String) -> Secret {
        Secret(value)
    }

    pub fn expose(&self) -> &str {
        &self.0
    }
}

impl fmt::Debug for Secret {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("***")
    }
}

impl fmt::Display for Secret {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("***")
    }
}

/// The PostgreSQL connection from `SPRING_DATASOURCE_*`.
#[derive(Clone)]
pub struct DbConfig {
    pub host: String,
    pub port: u16,
    pub database: String,
    /// Query parameters of the JDBC URL in order, split at the first `=`, then percent-decoded.
    /// Never `password` or `user` (refused at parse time).
    pub params: Vec<(String, String)>,
    pub username: String,
    pub password: Secret,
}

/// Hand-written: parameter values are hidden (a JDBC URL can carry `password=`).
impl fmt::Debug for DbConfig {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        let params: Vec<String> = self
            .params
            .iter()
            .map(|(k, _)| format!("{k}=***"))
            .collect();
        f.debug_struct("DbConfig")
            .field("host", &self.host)
            .field("port", &self.port)
            .field("database", &self.database)
            .field("params", &params)
            .field("username", &self.username)
            .field("password", &self.password)
            .finish()
    }
}

#[derive(Clone)]
pub struct Config {
    /// `USAGE_RS_PORT`, default 8095.
    pub port: u16,
    pub db: DbConfig,
    /// `WORKER_API_KEY`, exactly as given (it must equal what the workers send).
    pub worker_key: Secret,
    /// `USAGE_RS_JWKS_URL`: where the auth server's public keys are fetched.
    pub jwks_url: String,
    /// `USAGE_RS_ISSUER`: the `iss` tokens must carry.
    pub issuer: String,
    /// `USAGE_COUNT_FROM`, default `values.json` `countFromDefault`.
    pub count_from: NaiveDate,
}

/// Hand-written so the worker key never prints (`***`); the database part hides its own secrets.
impl fmt::Debug for Config {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("Config")
            .field("port", &self.port)
            .field("db", &self.db)
            .field("worker_key", &"***")
            .field("jwks_url", &self.jwks_url)
            .field("issuer", &self.issuer)
            .field("count_from", &self.count_from)
            .finish()
    }
}

/// Trimmed value; `None` when missing or blank.
fn trimmed<'a>(env: &'a HashMap<String, String>, key: &str) -> Option<&'a str> {
    env.get(key).map(|v| v.trim()).filter(|v| !v.is_empty())
}

/// Raw value (secrets are not trimmed); `None` when missing or blank.
fn raw<'a>(env: &'a HashMap<String, String>, key: &str) -> Option<&'a str> {
    env.get(key)
        .map(String::as_str)
        .filter(|v| !v.trim().is_empty())
}

fn required<'a>(value: Option<&'a str>, key: &str, errors: &mut Vec<String>) -> Option<&'a str> {
    if value.is_none() {
        errors.push(format!("{key} is required"));
    }
    value
}

impl Config {
    /// Reads every setting and reports all problems at once (`; `-separated), naming variables
    /// only.
    pub fn from_env_with(env: &HashMap<String, String>) -> Result<Config, String> {
        let mut errors = Vec::new();
        let defaults = &contract::values().datasource_defaults;

        let port = match trimmed(env, "USAGE_RS_PORT") {
            None => Some(DEFAULT_PORT),
            Some(v) => match v.parse::<u16>() {
                Ok(p) if p > 0 => Some(p),
                _ => {
                    errors.push("USAGE_RS_PORT must be a port number between 1 and 65535".into());
                    None
                }
            },
        };

        let url = trimmed(env, "SPRING_DATASOURCE_URL").unwrap_or(&defaults.url);
        let location = match parse_jdbc_url(url) {
            Ok(l) => Some(l),
            Err(why) => {
                errors.push(format!(
                    "SPRING_DATASOURCE_URL must look like {JDBC_SHAPE} ({why})"
                ));
                None
            }
        };
        let username = trimmed(env, "SPRING_DATASOURCE_USERNAME").unwrap_or(&defaults.username);
        let password = required(
            raw(env, "SPRING_DATASOURCE_PASSWORD"),
            "SPRING_DATASOURCE_PASSWORD",
            &mut errors,
        );
        let worker_key = required(raw(env, "WORKER_API_KEY"), "WORKER_API_KEY", &mut errors);

        let jwks_url = required(
            trimmed(env, "USAGE_RS_JWKS_URL"),
            "USAGE_RS_JWKS_URL",
            &mut errors,
        );
        if let Some(u) = jwks_url
            && !(u.starts_with("http://") || u.starts_with("https://"))
        {
            errors.push("USAGE_RS_JWKS_URL must start with http:// or https://".into());
        }
        let issuer = required(
            trimmed(env, "USAGE_RS_ISSUER"),
            "USAGE_RS_ISSUER",
            &mut errors,
        );

        // UsageProperties: blank → default, else LocalDate.parse(trim)
        let count_from = match env.get("USAGE_COUNT_FROM") {
            Some(v) if !crate::jstr::is_blank(v) => parse_iso_date(crate::jstr::trim(v)),
            _ => parse_iso_date(&contract::values().count_from_default),
        };
        if count_from.is_none() {
            errors.push("USAGE_COUNT_FROM must be a date YYYY-MM-DD".into());
        }

        match (
            port, location, password, worker_key, jwks_url, issuer, count_from,
        ) {
            (
                Some(port),
                Some((host, db_port, database, params)),
                Some(password),
                Some(worker_key),
                Some(jwks_url),
                Some(issuer),
                Some(count_from),
            ) if errors.is_empty() => Ok(Config {
                port,
                db: DbConfig {
                    host,
                    port: db_port,
                    database,
                    params,
                    username: username.to_string(),
                    password: Secret::new(password.to_string()),
                },
                worker_key: Secret::new(worker_key.to_string()),
                jwks_url: jwks_url.to_string(),
                issuer: issuer.to_string(),
                count_from,
            }),
            _ => Err(errors.join("; ")),
        }
    }
}

type JdbcLocation = (String, u16, String, Vec<(String, String)>);

/// `%XX` escapes only (`+` stays `+`); the result must be UTF-8.
fn percent_decode(text: &str) -> Result<String, &'static str> {
    const BAD: &str = "bad percent-encoding";
    let bytes = text.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' {
            let hex = bytes.get(i + 1..i + 3).ok_or(BAD)?;
            let hex = std::str::from_utf8(hex).map_err(|_| BAD)?;
            if !hex.bytes().all(|b| b.is_ascii_hexdigit()) {
                return Err(BAD);
            }
            out.push(u8::from_str_radix(hex, 16).map_err(|_| BAD)?);
            i += 3;
        } else {
            out.push(bytes[i]);
            i += 1;
        }
    }
    String::from_utf8(out).map_err(|_| BAD)
}

/// `jdbc:postgresql://host[:port]/database[?params]`, one host (an IPv6 host in brackets).
/// Host, database and parameters are percent-decoded. The credentials come only from
/// `SPRING_DATASOURCE_USERNAME` / `SPRING_DATASOURCE_PASSWORD`, so a `password` or `user`
/// parameter is refused (by name; its value is never quoted). The reason never quotes the URL.
fn parse_jdbc_url(url: &str) -> Result<JdbcLocation, &'static str> {
    let rest = url
        .strip_prefix(JDBC_PREFIX)
        .ok_or("not a jdbc:postgresql URL")?;
    let (address, path) = rest.split_once('/').ok_or("no database")?;
    let (database, query) = match path.split_once('?') {
        Some((d, q)) => (d, Some(q)),
        None => (path, None),
    };
    if database.is_empty() || database.contains('/') {
        return Err("bad database name");
    }
    if address.contains('@') {
        return Err("credentials do not belong in the URL");
    }
    if address.contains(',') {
        return Err("only one host is supported");
    }
    let (host, port) = if let Some(v6) = address.strip_prefix('[') {
        let (host, after) = v6.split_once(']').ok_or("bad IPv6 host")?;
        match after {
            "" => (host, None),
            p => (host, Some(p.strip_prefix(':').ok_or("bad port")?)),
        }
    } else {
        match address.split_once(':') {
            Some((h, p)) => (h, Some(p)),
            None => (address, None),
        }
    };
    if host.is_empty() {
        return Err("no host");
    }
    let port = match port {
        None => DEFAULT_PG_PORT,
        Some(p) => match p.parse::<u16>() {
            Ok(n) if n > 0 && p.bytes().all(|b| b.is_ascii_digit()) => n,
            _ => return Err("bad port"),
        },
    };
    let host = percent_decode(host)?;
    let database = percent_decode(database)?;
    if database.is_empty() || database.contains('/') {
        return Err("bad database name");
    }
    let mut params = Vec::new();
    for part in query
        .into_iter()
        .flat_map(|q| q.split('&'))
        .filter(|p| !p.is_empty())
    {
        let (key, value) = part.split_once('=').unwrap_or((part, ""));
        let (key, value) = (percent_decode(key)?, percent_decode(value)?);
        if key.eq_ignore_ascii_case("password") {
            return Err(
                "the password parameter is not allowed; the password comes only from SPRING_DATASOURCE_PASSWORD",
            );
        }
        if key.eq_ignore_ascii_case("user") {
            return Err(
                "the user parameter is not allowed; the user name comes only from SPRING_DATASOURCE_USERNAME",
            );
        }
        params.push((key, value));
    }
    Ok((host, port, database, params))
}
