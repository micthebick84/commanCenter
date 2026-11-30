//! Test-only stand-in for the auth server (feature `test-bins`): an RSA key, its JWKS, signed
//! tokens shaped like netis-auth's, and a tiny server for `/oauth2/jwks`. Used in-process by the
//! tests and by the `fake-auth` program (which a later end-to-end test also points the Java API
//! at, so the tokens must be ones Spring's resource server accepts).

use axum::Router;
use axum::extract::State;
use axum::http::header;
use axum::response::IntoResponse;
use axum::routing::get;
use base64::Engine;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use jsonwebtoken::{Algorithm, EncodingKey, Header};
use rsa::RsaPrivateKey;
use rsa::pkcs1::EncodeRsaPrivateKey;
use rsa::traits::PublicKeyParts;
use serde_json::{Value, json};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, RwLock};
use tokio::net::TcpListener;

/// 2048 bits: the size Spring (Nimbus) accepts without question.
pub const KEY_BITS: usize = 2048;

/// A fresh RSA key (slow in debug builds; generate once and share).
pub fn generate_key() -> RsaPrivateKey {
    RsaPrivateKey::new(&mut rand::rngs::OsRng, KEY_BITS).expect("RSA key generation")
}

/// One signing key under one key id.
#[derive(Clone)]
pub struct FakeKey {
    kid: String,
    n: String,
    e: String,
    encoding: EncodingKey,
}

impl std::fmt::Debug for FakeKey {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("FakeKey")
            .field("kid", &self.kid)
            .finish_non_exhaustive()
    }
}

impl FakeKey {
    pub fn new(key: &RsaPrivateKey, kid: &str) -> FakeKey {
        let der = key.to_pkcs1_der().expect("PKCS#1 DER");
        FakeKey {
            kid: kid.to_string(),
            n: URL_SAFE_NO_PAD.encode(key.n().to_bytes_be()),
            e: URL_SAFE_NO_PAD.encode(key.e().to_bytes_be()),
            encoding: EncodingKey::from_rsa_der(der.as_bytes()),
        }
    }

    pub fn kid(&self) -> &str {
        &self.kid
    }

    /// The JWK of the public key (`kty`, `e`, `use`, `kid`, `alg`, `n`).
    pub fn jwk(&self) -> Value {
        json!({"kty": "RSA", "e": self.e, "use": "sig", "kid": self.kid, "alg": "RS256", "n": self.n})
    }

    /// Signs `claims` with RS256 and this key's `kid` in the header (`typ` JWT).
    pub fn sign(&self, claims: &Value) -> String {
        let mut header = Header::new(Algorithm::RS256);
        header.kid = Some(self.kid.clone());
        jsonwebtoken::encode(&header, claims, &self.encoding).expect("sign")
    }
}

/// `{"keys": [...]}` for the given keys.
pub fn jwks(keys: &[&FakeKey]) -> String {
    json!({"keys": keys.iter().map(|k| k.jwk()).collect::<Vec<_>>()}).to_string()
}

/// netis-auth's claim shape: `sub` and `username` = user, `authorities` array, `iss`, `aud`,
/// `iat` = `nbf` = `now`, `exp` = `now + ttl`, a `jti`.
pub fn claims(user: &str, authorities: &[&str], issuer: &str, now: i64, ttl_secs: i64) -> Value {
    json!({
        "sub": user,
        "aud": "netis-maker-test",
        "nbf": now,
        "iss": issuer,
        "exp": now + ttl_secs,
        "iat": now,
        "jti": format!("fake-{user}-{now}"),
        "username": user,
        "authorities": authorities,
    })
}

/// Seconds since the epoch.
pub fn now_secs() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| i64::try_from(d.as_secs()).unwrap_or(i64::MAX))
        .unwrap_or(0)
}

/// The JWKS server: what it serves can change while it runs, and it counts requests.
#[derive(Clone, Default)]
pub struct JwksServer {
    body: Arc<RwLock<String>>,
    hits: Arc<AtomicUsize>,
}

impl JwksServer {
    pub fn new(body: String) -> JwksServer {
        JwksServer {
            body: Arc::new(RwLock::new(body)),
            hits: Arc::new(AtomicUsize::new(0)),
        }
    }

    pub fn set_body(&self, body: String) {
        *self.body.write().unwrap_or_else(|e| e.into_inner()) = body;
    }

    /// How many `/oauth2/jwks` requests were answered.
    pub fn hits(&self) -> usize {
        self.hits.load(Ordering::SeqCst)
    }

    pub fn router(&self) -> Router {
        Router::new()
            .route("/oauth2/jwks", get(serve_jwks))
            .with_state(self.clone())
    }

    /// Serves until `shutdown` completes.
    pub async fn serve(
        &self,
        listener: TcpListener,
        shutdown: impl std::future::Future<Output = ()> + Send + 'static,
    ) -> std::io::Result<()> {
        axum::serve(listener, self.router())
            .with_graceful_shutdown(shutdown)
            .await
    }
}

async fn serve_jwks(State(server): State<JwksServer>) -> impl IntoResponse {
    server.hits.fetch_add(1, Ordering::SeqCst);
    let body = server
        .body
        .read()
        .unwrap_or_else(|e| e.into_inner())
        .clone();
    ([(header::CONTENT_TYPE, "application/json")], body)
}
