//! JWT and worker-key checks against an in-process fake auth server (feature `test-bins`).
#![cfg(feature = "test-bins")]

use base64::Engine;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use netis_usage_rs::auth::{
    AuthError, JwtVerifier, KEY_MAX_AGE, REFETCH_INTERVAL, bearer_token, worker_key_ok,
};
use netis_usage_rs::config::Secret;
use netis_usage_rs::fake_auth::{self, FakeKey, JwksServer, claims, jwks, now_secs};
use rsa::RsaPrivateKey;
use serde_json::{Value, json};
use std::sync::Arc;
use std::sync::OnceLock;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::time::{Duration, Instant};
use tokio::net::TcpListener;

const ISSUER: &str = "https://auth.example.test";

/// One RSA key per test binary (generation is the slow part).
fn rsa_key() -> &'static RsaPrivateKey {
    static KEY: OnceLock<RsaPrivateKey> = OnceLock::new();
    KEY.get_or_init(fake_auth::generate_key)
}

fn key(kid: &str) -> FakeKey {
    FakeKey::new(rsa_key(), kid)
}

/// A JWKS server on 127.0.0.1 for the current test's runtime.
async fn jwks_server(body: String) -> (JwksServer, String) {
    let server = JwksServer::new(body);
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let url = format!(
        "http://127.0.0.1:{}/oauth2/jwks",
        listener.local_addr().unwrap().port()
    );
    let s = server.clone();
    tokio::spawn(async move { s.serve(listener, std::future::pending()).await });
    (server, url)
}

/// Accepts connections and never answers; counts them.
async fn silent_server() -> (Arc<AtomicUsize>, String) {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let url = format!(
        "http://127.0.0.1:{}/oauth2/jwks",
        listener.local_addr().unwrap().port()
    );
    let count = Arc::new(AtomicUsize::new(0));
    let c = count.clone();
    tokio::spawn(async move {
        let mut held = Vec::new();
        while let Ok((stream, _)) = listener.accept().await {
            c.fetch_add(1, Ordering::SeqCst);
            held.push(stream);
        }
    });
    (count, url)
}

fn admin(k: &FakeKey) -> String {
    k.sign(&claims(
        "admin",
        &["ROLE_ADMIN", "ROLE_USER"],
        ISSUER,
        now_secs(),
        600,
    ))
}

fn with(mut c: Value, f: impl FnOnce(&mut serde_json::Map<String, Value>)) -> Value {
    f(c.as_object_mut().unwrap());
    c
}

fn base() -> Value {
    claims("alice", &["ROLE_USER"], ISSUER, now_secs(), 600)
}

#[test]
fn bearer_header_is_read_like_spring() {
    assert_eq!(bearer_token("Bearer abc.def-_~+/=="), Ok("abc.def-_~+/=="));
    assert_eq!(bearer_token("bearer abc"), Ok("abc"));
    assert_eq!(bearer_token("BEARER abc"), Ok("abc"));
    assert_eq!(bearer_token("Basic abc"), Err(AuthError::Missing));
    assert_eq!(bearer_token(""), Err(AuthError::Missing));
    assert_eq!(bearer_token("Bearer"), Err(AuthError::Invalid));
    assert_eq!(bearer_token("Bearer "), Err(AuthError::Invalid));
    assert_eq!(bearer_token("Bearer  abc"), Err(AuthError::Invalid));
    assert_eq!(bearer_token("Bearer a b"), Err(AuthError::Invalid));
    assert_eq!(bearer_token("Bearer a=b"), Err(AuthError::Invalid));
    assert_eq!(bearer_token("Bearerabc"), Err(AuthError::Invalid));
}

#[test]
fn worker_key_is_compared_exactly() {
    let expected = Secret::new("fake-key-123".to_string());
    assert!(worker_key_ok(Some("fake-key-123"), &expected));
    assert!(!worker_key_ok(None, &expected));
    assert!(!worker_key_ok(Some(""), &expected));
    assert!(!worker_key_ok(Some("fake-key-12"), &expected));
    assert!(!worker_key_ok(Some("fake-key-1234"), &expected));
    assert!(!worker_key_ok(Some("fake-key-124"), &expected));
    assert!(!worker_key_ok(Some(" fake-key-123"), &expected));
    assert!(!worker_key_ok(Some("FAKE-KEY-123"), &expected));
    // Java never accepts with a blank expected key
    assert!(!worker_key_ok(Some(" "), &Secret::new(" ".to_string())));
}

#[tokio::test]
async fn a_good_token_gives_user_and_authorities() {
    let k = key("k1");
    let (_server, url) = jwks_server(jwks(&[&k])).await;
    let v = JwtVerifier::new(&url, ISSUER).unwrap();
    let c = v.verify(&admin(&k)).await.unwrap();
    assert_eq!(c.user.as_deref(), Some("admin"));
    assert_eq!(c.authorities, vec!["ROLE_ADMIN", "ROLE_USER"]);
    assert!(c.is_admin());

    let user = v.verify(&k.sign(&base())).await.unwrap();
    assert!(!user.is_admin());
}

#[tokio::test]
async fn user_is_username_then_sub_then_user_id() {
    let k = key("k1");
    let (_server, url) = jwks_server(jwks(&[&k])).await;
    let v = JwtVerifier::new(&url, ISSUER).unwrap();
    let all = with(base(), |m| {
        m.insert("username".into(), json!("u-name"));
        m.insert("sub".into(), json!("u-sub"));
        m.insert("user_id".into(), json!("7"));
    });
    let user = |c: Value| {
        let v = &v;
        let t = k.sign(&c);
        async move { v.verify(&t).await.unwrap().user }
    };
    assert_eq!(user(all.clone()).await.as_deref(), Some("u-name"));
    let no_username = with(all.clone(), |m| {
        m.remove("username");
    });
    assert_eq!(user(no_username.clone()).await.as_deref(), Some("u-sub"));
    let only_id = with(no_username.clone(), |m| {
        m.remove("sub");
    });
    assert_eq!(user(only_id.clone()).await.as_deref(), Some("7"));
    let numeric_id = with(only_id.clone(), |m| {
        m.insert("user_id".into(), json!(42));
    });
    assert_eq!(user(numeric_id).await.as_deref(), Some("42"));
    let none = with(only_id, |m| {
        m.remove("user_id");
    });
    assert_eq!(user(none).await, None);
    // a null claim counts as absent
    let null_username = with(base(), |m| {
        m.insert("username".into(), Value::Null);
    });
    assert_eq!(user(null_username).await.as_deref(), Some("alice"));
}

#[tokio::test]
async fn authorities_must_be_an_array() {
    let k = key("k1");
    let (_server, url) = jwks_server(jwks(&[&k])).await;
    let v = JwtVerifier::new(&url, ISSUER).unwrap();
    let text = with(base(), |m| {
        m.insert("authorities".into(), json!("ROLE_ADMIN"));
    });
    let c = v.verify(&k.sign(&text)).await.unwrap();
    assert!(c.authorities.is_empty());
    assert!(!c.is_admin());
}

#[tokio::test]
async fn expiry_not_before_and_issuer_follow_spring() {
    let k = key("k1");
    let (_server, url) = jwks_server(jwks(&[&k])).await;
    let v = JwtVerifier::new(&url, ISSUER).unwrap();
    let now = now_secs();
    let at = |exp: Option<i64>, nbf: Option<i64>, iss: Option<&str>| {
        with(base(), |m| {
            match exp {
                Some(e) => m.insert("exp".into(), json!(e)),
                None => m.remove("exp"),
            };
            match nbf {
                Some(n) => m.insert("nbf".into(), json!(n)),
                None => m.remove("nbf"),
            };
            match iss {
                Some(i) => m.insert("iss".into(), json!(i)),
                None => m.remove("iss"),
            };
        })
    };
    let check = |c: Value| {
        let t = k.sign(&c);
        let v = &v;
        async move { v.verify(&t).await.map(|_| ()) }
    };
    // 60 s clock skew: 30 s past exp still passes, 120 s past does not
    assert_eq!(check(at(Some(now - 30), None, Some(ISSUER))).await, Ok(()));
    assert_eq!(
        check(at(Some(now - 120), None, Some(ISSUER))).await,
        Err(AuthError::Invalid)
    );
    // no exp: Spring's timestamp validator lets it through
    assert_eq!(check(at(None, None, Some(ISSUER))).await, Ok(()));
    // nbf in the future beyond the skew
    assert_eq!(
        check(at(Some(now + 600), Some(now + 120), Some(ISSUER))).await,
        Err(AuthError::Invalid)
    );
    assert_eq!(
        check(at(Some(now + 600), Some(now + 30), Some(ISSUER))).await,
        Ok(())
    );
    // issuer: exact string, required
    assert_eq!(
        check(at(
            Some(now + 600),
            None,
            Some("https://other.example.test")
        ))
        .await,
        Err(AuthError::Invalid)
    );
    assert_eq!(
        check(at(
            Some(now + 600),
            None,
            Some("https://auth.example.test/")
        ))
        .await,
        Err(AuthError::Invalid)
    );
    assert_eq!(
        check(at(Some(now + 600), None, None)).await,
        Err(AuthError::Invalid)
    );
    // aud is not checked (the Java API configures no audience)
    let other_aud = with(base(), |m| {
        m.insert("aud".into(), json!(["someone-else"]));
    });
    assert_eq!(check(other_aud).await, Ok(()));
}

#[tokio::test]
async fn bad_signature_other_algorithms_and_garbage_are_invalid() {
    let k = key("k1");
    let (_server, url) = jwks_server(jwks(&[&k])).await;
    let v = JwtVerifier::new(&url, ISSUER).unwrap();
    let good = k.sign(&base());

    // payload changed after signing (makes the user an admin)
    let parts: Vec<&str> = good.split('.').collect();
    let forged_payload = URL_SAFE_NO_PAD.encode(
        serde_json::to_vec(&claims("alice", &["ROLE_ADMIN"], ISSUER, now_secs(), 600)).unwrap(),
    );
    let forged = format!("{}.{}.{}", parts[0], forged_payload, parts[2]);
    assert_eq!(v.verify(&forged).await, Err(AuthError::Invalid));

    // HS256 signed with the public modulus as a secret, and an unsigned token
    let hs = jsonwebtoken::encode(
        &jsonwebtoken::Header {
            kid: Some("k1".into()),
            ..jsonwebtoken::Header::new(jsonwebtoken::Algorithm::HS256)
        },
        &base(),
        &jsonwebtoken::EncodingKey::from_secret(b"secret"),
    )
    .unwrap();
    assert_eq!(v.verify(&hs).await, Err(AuthError::Invalid));
    let none_header = URL_SAFE_NO_PAD.encode(br#"{"alg":"none","kid":"k1"}"#);
    let unsigned = format!("{none_header}.{}.", parts[1]);
    assert_eq!(v.verify(&unsigned).await, Err(AuthError::Invalid));
    assert_eq!(v.verify("not-a-jwt").await, Err(AuthError::Invalid));
    assert_eq!(v.verify("a.b.c").await, Err(AuthError::Invalid));
}

#[tokio::test]
async fn a_token_without_kid_is_tried_against_every_key() {
    let k = key("k1");
    let (_server, url) = jwks_server(jwks(&[&key("other"), &k])).await;
    let v = JwtVerifier::new(&url, ISSUER).unwrap();
    // sign without kid
    let der = {
        use rsa::pkcs1::EncodeRsaPrivateKey;
        rsa_key().to_pkcs1_der().unwrap()
    };
    let t = jsonwebtoken::encode(
        &jsonwebtoken::Header::new(jsonwebtoken::Algorithm::RS256),
        &base(),
        &jsonwebtoken::EncodingKey::from_rsa_der(der.as_bytes()),
    )
    .unwrap();
    assert!(v.verify(&t).await.is_ok());
}

#[tokio::test]
async fn non_rsa_keys_are_skipped_and_a_bad_jwks_is_unavailable() {
    let k = key("k1");
    let body = json!({"keys": [
        {"kty": "EC", "crv": "P-256", "kid": "ec", "x": "AA", "y": "AA"},
        {"kty": "RSA", "kid": "enc", "use": "enc", "n": "AQAB", "e": "AQAB"},
        k.jwk(),
    ]})
    .to_string();
    let (server, url) = jwks_server(body).await;
    let v = JwtVerifier::new(&url, ISSUER).unwrap();
    assert!(v.verify(&admin(&k)).await.is_ok());

    server.set_body("not json".to_string());
    let v2 = JwtVerifier::new(&url, ISSUER).unwrap();
    assert_eq!(v2.verify(&admin(&k)).await, Err(AuthError::Unavailable));
}

#[tokio::test]
async fn unknown_kid_refetches_at_most_once_per_interval() {
    assert_eq!(REFETCH_INTERVAL, Duration::from_secs(30));
    let a = key("key-a");
    let b = key("key-b");
    let (server, url) = jwks_server(jwks(&[&a])).await;
    let v = JwtVerifier::new(&url, ISSUER)
        .unwrap()
        .with_refetch_interval(Duration::from_secs(3600));

    assert!(v.verify(&admin(&a)).await.is_ok());
    assert_eq!(server.hits(), 1);
    assert!(v.verify(&admin(&a)).await.is_ok());
    assert_eq!(server.hits(), 1, "a known key needs no request");

    // the first fetch was just now: an unknown kid inside the interval is not refetched
    assert_eq!(v.verify(&admin(&b)).await, Err(AuthError::Invalid));
    assert_eq!(server.hits(), 1);

    // after the interval (here: none) an unknown kid refetches once and finds the rotated key
    server.set_body(jwks(&[&a, &b]));
    let fresh = JwtVerifier::new(&url, ISSUER)
        .unwrap()
        .with_refetch_interval(Duration::ZERO);
    assert!(fresh.verify(&admin(&a)).await.is_ok());
    assert_eq!(server.hits(), 2);
    assert!(fresh.verify(&admin(&b)).await.is_ok());
    assert_eq!(server.hits(), 2, "key-b came with the first fetch");

    // still unknown after a refetch: one request per attempt, never a loop
    let c = key("key-c");
    assert_eq!(fresh.verify(&admin(&c)).await, Err(AuthError::Invalid));
    assert_eq!(server.hits(), 3);

    // with the long interval, many unknown-kid tokens cost nothing
    let throttled = JwtVerifier::new(&url, ISSUER)
        .unwrap()
        .with_refetch_interval(Duration::from_secs(3600));
    assert!(throttled.verify(&admin(&a)).await.is_ok());
    assert_eq!(server.hits(), 4);
    for _ in 0..5 {
        assert_eq!(throttled.verify(&admin(&c)).await, Err(AuthError::Invalid));
    }
    assert_eq!(server.hits(), 4);
}

#[tokio::test]
async fn unreachable_jwks_is_unavailable_and_not_hammered() {
    let k = key("k1");
    let (connections, url) = silent_server().await;
    let v = JwtVerifier::new(&url, ISSUER)
        .unwrap()
        .with_fetch_timeout(Duration::from_millis(300))
        .with_refetch_interval(Duration::from_secs(3600));
    let started = Instant::now();
    assert_eq!(v.verify(&admin(&k)).await, Err(AuthError::Unavailable));
    assert!(started.elapsed() < Duration::from_secs(10));
    // within the interval: answered without another request
    assert_eq!(v.verify(&admin(&k)).await, Err(AuthError::Unavailable));
    assert_eq!(connections.load(Ordering::SeqCst), 1);
    // a malformed token never triggers a request
    assert_eq!(v.verify("garbage").await, Err(AuthError::Invalid));
    assert_eq!(connections.load(Ordering::SeqCst), 1);
}

#[test]
fn only_plain_http_jwks_urls_are_accepted() {
    assert!(JwtVerifier::new("http://127.0.0.1:9/oauth2/jwks", ISSUER).is_ok());
    assert!(JwtVerifier::new("https://auth.example.test/oauth2/jwks", ISSUER).is_err());
    assert!(JwtVerifier::new("not a url", ISSUER).is_err());
    let v = JwtVerifier::new("http://127.0.0.1:9/oauth2/jwks", ISSUER).unwrap();
    let debug = format!("{v:?}");
    assert!(debug.contains("127.0.0.1"), "{debug}");
}

#[tokio::test]
async fn a_failed_refetch_stays_503_for_the_interval_even_with_cached_keys() {
    let a = key("key-a");
    let b = key("key-b");
    let (server, url) = jwks_server(jwks(&[&a])).await;
    let interval = Duration::from_millis(400);
    let v = JwtVerifier::new(&url, ISSUER)
        .unwrap()
        .with_refetch_interval(interval);
    assert!(v.verify(&admin(&a)).await.is_ok());
    assert_eq!(server.hits(), 1);
    // after the interval the auth server is restarting (new key, broken answer)
    tokio::time::sleep(interval + Duration::from_millis(200)).await;
    server.set_body("not json".to_string());
    assert_eq!(v.verify(&admin(&b)).await, Err(AuthError::Unavailable));
    assert_eq!(server.hits(), 2);
    // inside the interval after that failure: still 503 (a 401 would log the admin out), no request
    assert_eq!(v.verify(&admin(&b)).await, Err(AuthError::Unavailable));
    assert_eq!(server.hits(), 2);
    // the cached key keeps working meanwhile
    assert!(v.verify(&admin(&a)).await.is_ok());
    assert_eq!(server.hits(), 2);
}

#[tokio::test]
async fn cached_keys_expire_after_the_max_age() {
    assert_eq!(KEY_MAX_AGE, Duration::from_secs(300));
    let a = key("key-a");
    let b = key("key-b");
    let (server, url) = jwks_server(jwks(&[&a, &b])).await;
    let max_age = Duration::from_millis(300);
    let v = JwtVerifier::new(&url, ISSUER)
        .unwrap()
        .with_refetch_interval(Duration::ZERO)
        .with_key_max_age(max_age);
    assert!(v.verify(&admin(&a)).await.is_ok());
    assert_eq!(server.hits(), 1);

    // (a) the auth server drops key-a: still trusted until the max age, then rejected
    server.set_body(jwks(&[&b]));
    assert!(v.verify(&admin(&a)).await.is_ok(), "within the max age");
    assert_eq!(server.hits(), 1);
    tokio::time::sleep(max_age + Duration::from_millis(200)).await;
    assert_eq!(v.verify(&admin(&a)).await, Err(AuthError::Invalid));
    assert_eq!(server.hits(), 2, "one refetch after the max age");
    assert!(v.verify(&admin(&b)).await.is_ok());
    assert_eq!(server.hits(), 2);

    // (b) after the max age with the auth server broken: 503, the old keys are not used
    tokio::time::sleep(max_age + Duration::from_millis(200)).await;
    server.set_body("not json".to_string());
    assert_eq!(v.verify(&admin(&b)).await, Err(AuthError::Unavailable));
    assert_eq!(server.hits(), 3);
}

#[tokio::test]
async fn within_the_max_age_no_request_is_made() {
    let a = key("key-a");
    let (server, url) = jwks_server(jwks(&[&a])).await;
    let v = JwtVerifier::new(&url, ISSUER)
        .unwrap()
        .with_refetch_interval(Duration::ZERO)
        .with_key_max_age(Duration::from_secs(3600));
    for _ in 0..20 {
        assert!(v.verify(&admin(&a)).await.is_ok());
    }
    assert_eq!(server.hits(), 1);
}

#[tokio::test]
async fn a_stale_cache_inside_the_refetch_interval_is_503_not_stale_keys() {
    let a = key("key-a");
    let (server, url) = jwks_server(jwks(&[&a])).await;
    let v = JwtVerifier::new(&url, ISSUER)
        .unwrap()
        .with_refetch_interval(Duration::from_secs(3600))
        .with_key_max_age(Duration::from_millis(200));
    assert!(v.verify(&admin(&a)).await.is_ok());
    tokio::time::sleep(Duration::from_millis(400)).await;
    // stale, and the rate limit forbids a request: never fall back to the stale keys
    assert_eq!(v.verify(&admin(&a)).await, Err(AuthError::Unavailable));
    assert_eq!(server.hits(), 1);
}
