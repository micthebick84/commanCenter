//! Authentication: the worker key (`X-Worker-API-Key`) and the admin JWT of the auth server.
//!
//! The JWT check follows what the Java API's resource server does with `jwk-set-uri` +
//! `issuer-uri` (Spring Security 6.4 `JwtValidators.createDefaultWithIssuer`):
//! - RS256 only (Spring Boot's default `jws-algorithms`), signature by a key of the JWKS;
//! - `exp` and `nbf` checked when present, with 60 seconds of clock skew (a token without `exp`
//!   passes, as in Spring);
//! - `iss` required and equal to the configured issuer string (never fetched);
//! - `aud` not checked (no audience is configured in the Java API).
//!
//! Public keys come from the JWKS URL over plain HTTP, are kept in memory and fetched lazily: on
//! the first token, and again when a token names a key id the cache does not have, at most once
//! per refetch interval (30 s). Keys older than the max age (5 min) are not used: the next
//! request refetches them under the same rate limit, and a failed refetch is 503, never the old
//! keys. A failed fetch counts as an attempt. Tokens, keys and the JWKS
//! body never reach a log line, an error text or a `Debug` output.

use crate::config::Secret;
use http_body_util::{BodyExt, Empty, Limited};
use hyper::body::Bytes;
use hyper_util::client::legacy::Client;
use hyper_util::client::legacy::connect::HttpConnector;
use hyper_util::rt::TokioExecutor;
use jsonwebtoken::errors::ErrorKind;
use jsonwebtoken::{Algorithm, DecodingKey, Validation};
use serde::Deserialize;
use serde_json::Value;
use std::fmt;
use std::sync::{Arc, RwLock};
use std::time::{Duration, Instant};

/// Spring's default clock skew for `exp` / `nbf`.
const LEEWAY_SECONDS: u64 = 60;
/// Default: one JWKS request per this interval at most when a token names an unknown key id.
pub const REFETCH_INTERVAL: Duration = Duration::from_secs(30);
/// Default: a JWKS request (connect, headers and body) that takes longer is a failure.
pub const FETCH_TIMEOUT: Duration = Duration::from_secs(5);
/// Default: cached keys older than this are not used (a key the auth server withdrew stops
/// working within this time); the next request refetches them.
pub const KEY_MAX_AGE: Duration = Duration::from_secs(300);
/// A JWKS body larger than this is a failure.
const MAX_JWKS_BYTES: usize = 1024 * 1024;

/// The authority that opens the report endpoints.
pub const ROLE_ADMIN: &str = "ROLE_ADMIN";

/// What a verified token says about its user.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Claims {
    /// `username`, else `sub`, else `user_id` (Java `AuthContext.requireUserId`); `None` when
    /// none of them is present (Java then fails with 500 where it needs the user).
    pub user: Option<String>,
    /// The `authorities` claim when it is an array (each element as text), else empty.
    pub authorities: Vec<String>,
}

impl Claims {
    pub fn is_admin(&self) -> bool {
        self.authorities.iter().any(|a| a == ROLE_ADMIN)
    }
}

/// Why a request is not authenticated. The text never contains the token.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum AuthError {
    /// No `Authorization: Bearer` header (401).
    Missing,
    /// Malformed, badly signed, expired, wrong issuer, unknown key (401).
    Invalid,
    /// The public keys could not be fetched (503).
    Unavailable,
}

impl fmt::Display for AuthError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(match self {
            AuthError::Missing => "no bearer token",
            AuthError::Invalid => "invalid bearer token",
            AuthError::Unavailable => "the auth server's public keys are unavailable",
        })
    }
}

impl std::error::Error for AuthError {}

/// The token of an `Authorization` header value, like Spring's `DefaultBearerTokenResolver`: a
/// value not starting with `bearer` (any case) carries no token; one that does must be
/// `Bearer <token68>` exactly, else it is invalid.
pub fn bearer_token(header: &str) -> Result<&str, AuthError> {
    let starts_with_bearer = header
        .get(..6)
        .is_some_and(|p| p.eq_ignore_ascii_case("bearer"));
    if !starts_with_bearer {
        return Err(AuthError::Missing);
    }
    let token = header
        .get(7..)
        .filter(|_| header.as_bytes().get(6) == Some(&b' '))
        .ok_or(AuthError::Invalid)?;
    let body = token.trim_end_matches('=');
    let token68 = !body.is_empty()
        && body.bytes().all(|b| {
            b.is_ascii_alphanumeric() || matches!(b, b'-' | b'.' | b'_' | b'~' | b'+' | b'/')
        });
    if token68 {
        Ok(token)
    } else {
        Err(AuthError::Invalid)
    }
}

/// Java `expectedKey.equals(provided)` in constant time (for a given expected key). The header
/// value is compared as Java sees it: bytes read as ISO-8859-1 characters.
pub fn worker_key_ok(provided: Option<&str>, expected: &Secret) -> bool {
    let expected = expected.expose();
    let Some(provided) = provided else {
        return false;
    };
    if expected.trim().is_empty() {
        return false;
    }
    let a: Vec<char> = provided.chars().collect();
    let mut diff = u32::from(a.len() != expected.chars().count());
    for (i, e) in expected.chars().enumerate() {
        let p = a.get(i).copied().unwrap_or('\0');
        diff |= u32::from(p) ^ u32::from(e);
    }
    std::hint::black_box(diff) == 0
}

#[derive(Clone)]
struct Key {
    kid: Option<String>,
    key: DecodingKey,
}

#[derive(Deserialize)]
struct JwkSet {
    keys: Vec<Value>,
}

/// RSA signing keys of a JWKS body; other key types and other uses are skipped.
fn parse_jwks(body: &[u8]) -> Option<Vec<Key>> {
    let set: JwkSet = serde_json::from_slice(body).ok()?;
    let mut out = Vec::new();
    for k in set.keys {
        let text = |name: &str| k.get(name).and_then(Value::as_str);
        if text("kty") != Some("RSA") {
            continue;
        }
        if !matches!(k.get("use"), None | Some(Value::Null)) && text("use") != Some("sig") {
            continue;
        }
        if !matches!(k.get("alg"), None | Some(Value::Null)) && text("alg") != Some("RS256") {
            continue;
        }
        let (Some(n), Some(e)) = (text("n"), text("e")) else {
            continue;
        };
        let Ok(key) = DecodingKey::from_rsa_components(n, e) else {
            continue;
        };
        out.push(Key {
            kid: text("kid").map(str::to_string),
            key,
        });
    }
    Some(out)
}

/// When the JWKS was last requested and whether that failed.
#[derive(Clone, Copy)]
struct Attempt {
    at: Instant,
    failed: bool,
}

enum Fetch {
    Ok(Vec<Key>),
    Failed,
}

/// Verifies the auth server's tokens with its cached public keys.
pub struct JwtVerifier {
    jwks_url: hyper::Uri,
    issuer: String,
    fetch_timeout: Duration,
    refetch_interval: Duration,
    key_max_age: Duration,
    client: Client<HttpConnector, Empty<Bytes>>,
    /// The keys and when they were fetched (`None` = never).
    keys: RwLock<(Arc<Vec<Key>>, Option<Instant>)>,
    /// Serializes fetches; holds the last attempt.
    last_attempt: tokio::sync::Mutex<Option<Attempt>>,
}

impl fmt::Debug for JwtVerifier {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("JwtVerifier")
            .field("jwks_url", &self.jwks_url.to_string())
            .field("issuer", &self.issuer)
            .finish_non_exhaustive()
    }
}

/// Why a JWKS URL cannot be used.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BadJwksUrl(pub String);

impl fmt::Display for BadJwksUrl {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.0)
    }
}

impl std::error::Error for BadJwksUrl {}

impl JwtVerifier {
    /// `jwks_url` must be a plain `http://` URL (this build has no TLS); `issuer` is compared
    /// with `iss` as a string.
    pub fn new(jwks_url: &str, issuer: &str) -> Result<JwtVerifier, BadJwksUrl> {
        let uri: hyper::Uri = jwks_url
            .parse()
            .map_err(|_| BadJwksUrl("USAGE_RS_JWKS_URL is not a valid URL".to_string()))?;
        if uri.scheme_str() != Some("http") || uri.host().is_none() {
            return Err(BadJwksUrl(
                "USAGE_RS_JWKS_URL must be an http:// URL (this build has no TLS)".to_string(),
            ));
        }
        Ok(JwtVerifier {
            jwks_url: uri,
            issuer: issuer.to_string(),
            fetch_timeout: FETCH_TIMEOUT,
            refetch_interval: REFETCH_INTERVAL,
            key_max_age: KEY_MAX_AGE,
            client: Client::builder(TokioExecutor::new()).build_http(),
            keys: RwLock::new((Arc::new(Vec::new()), None)),
            last_attempt: tokio::sync::Mutex::new(None),
        })
    }

    /// Changes how long one JWKS request may take.
    pub fn with_fetch_timeout(mut self, timeout: Duration) -> JwtVerifier {
        self.fetch_timeout = timeout;
        self
    }

    /// Changes how long fetched keys may be used.
    pub fn with_key_max_age(mut self, max_age: Duration) -> JwtVerifier {
        self.key_max_age = max_age;
        self
    }

    /// Changes the minimum time between two JWKS requests.
    pub fn with_refetch_interval(mut self, interval: Duration) -> JwtVerifier {
        self.refetch_interval = interval;
        self
    }

    /// The cached keys while younger than the max age; `None` when never fetched or too old.
    fn cached(&self) -> Option<Arc<Vec<Key>>> {
        let guard = self.keys.read().unwrap_or_else(|e| e.into_inner());
        match guard.1 {
            Some(at) if at.elapsed() < self.key_max_age => Some(guard.0.clone()),
            _ => None,
        }
    }

    /// Checks a bearer token (the text after `Bearer `).
    pub async fn verify(&self, token: &str) -> Result<Claims, AuthError> {
        let header = jsonwebtoken::decode_header(token).map_err(|_| AuthError::Invalid)?;
        if header.alg != Algorithm::RS256 {
            return Err(AuthError::Invalid);
        }
        let kid = header.kid;
        let keys = match self.cached() {
            Some(keys) if !keys.is_empty() && has_kid(&keys, kid.as_deref()) => keys,
            _ => self.refresh(kid.as_deref()).await?,
        };
        self.check(token, &keys, kid.as_deref())
    }

    /// Fetches the keys when the cache cannot answer, at most once per interval.
    async fn refresh(&self, kid: Option<&str>) -> Result<Arc<Vec<Key>>, AuthError> {
        let mut last = self.last_attempt.lock().await;
        // Another request may have fetched while this one waited.
        let keys = self.cached();
        if let Some(keys) = &keys
            && !keys.is_empty()
            && has_kid(keys, kid)
        {
            return Ok(keys.clone());
        }
        if let Some(a) = *last
            && a.at.elapsed() < self.refetch_interval
        {
            // Throttled. After a failed request, or with no usable keys (none yet, or older than
            // the max age), the auth server is the problem: 503 (a 401 would log the admin out).
            // After a good request with fresh keys the key id is simply unknown.
            let fresh = keys.as_ref().is_some_and(|k| !k.is_empty());
            return if a.failed || !fresh {
                Err(AuthError::Unavailable)
            } else {
                Err(AuthError::Invalid)
            };
        }
        let at = Instant::now();
        match self.fetch().await {
            Fetch::Ok(fresh) => {
                *last = Some(Attempt { at, failed: false });
                let fresh = Arc::new(fresh);
                *self.keys.write().unwrap_or_else(|e| e.into_inner()) = (fresh.clone(), Some(at));
                Ok(fresh)
            }
            // The request's log line says why it got 503; nothing is logged here.
            Fetch::Failed => {
                *last = Some(Attempt { at, failed: true });
                Err(AuthError::Unavailable)
            }
        }
    }

    async fn fetch(&self) -> Fetch {
        let work = async {
            let response = self.client.get(self.jwks_url.clone()).await.ok()?;
            if response.status() != hyper::StatusCode::OK {
                return None;
            }
            let body = Limited::new(response.into_body(), MAX_JWKS_BYTES)
                .collect()
                .await
                .ok()?
                .to_bytes();
            parse_jwks(&body)
        };
        match tokio::time::timeout(self.fetch_timeout, work).await {
            Ok(Some(keys)) => Fetch::Ok(keys),
            _ => Fetch::Failed,
        }
    }

    fn check(&self, token: &str, keys: &[Key], kid: Option<&str>) -> Result<Claims, AuthError> {
        let mut validation = Validation::new(Algorithm::RS256);
        validation.leeway = LEEWAY_SECONDS;
        validation.validate_exp = true;
        validation.validate_nbf = true;
        validation.validate_aud = false;
        validation.required_spec_claims.clear();
        for k in keys
            .iter()
            .filter(|k| kid.is_none() || k.kid.as_deref() == kid)
        {
            match jsonwebtoken::decode::<Value>(token, &k.key, &validation) {
                Ok(data) => return self.claims(&data.claims),
                Err(e) if matches!(e.kind(), ErrorKind::InvalidSignature) => continue,
                Err(_) => return Err(AuthError::Invalid),
            }
        }
        Err(AuthError::Invalid)
    }

    fn claims(&self, claims: &Value) -> Result<Claims, AuthError> {
        if claims.get("iss").and_then(Value::as_str) != Some(self.issuer.as_str()) {
            return Err(AuthError::Invalid);
        }
        let user = ["username", "sub", "user_id"]
            .iter()
            .find_map(|name| claim_text(claims.get(*name)));
        let authorities = match claims.get("authorities") {
            Some(Value::Array(items)) => items.iter().filter_map(|v| claim_text(Some(v))).collect(),
            _ => Vec::new(),
        };
        Ok(Claims { user, authorities })
    }
}

fn has_kid(keys: &[Key], kid: Option<&str>) -> bool {
    match kid {
        None => true,
        Some(kid) => keys.iter().any(|k| k.kid.as_deref() == Some(kid)),
    }
}

/// A claim as Java's `toString()` would give it for the usual shapes; null counts as absent.
fn claim_text(v: Option<&Value>) -> Option<String> {
    match v? {
        Value::Null => None,
        Value::String(s) => Some(s.clone()),
        other => Some(other.to_string()),
    }
}
