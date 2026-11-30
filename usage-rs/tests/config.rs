//! `Config::from_env_with` takes the environment as a map, so these tests never read the real one.

use chrono::NaiveDate;
use netis_usage_rs::config::Config;
use netis_usage_rs::contract;
use std::collections::HashMap;

const PASSWORD: &str = "fake-password-123";
const WORKER_KEY: &str = "fake-worker-key-qzx1";

fn base() -> HashMap<String, String> {
    [
        ("SPRING_DATASOURCE_PASSWORD", PASSWORD),
        ("WORKER_API_KEY", WORKER_KEY),
        ("USAGE_RS_JWKS_URL", "http://127.0.0.1:9000/oauth2/jwks"),
        ("USAGE_RS_ISSUER", "https://auth.example.test"),
    ]
    .into_iter()
    .map(|(k, v)| (k.to_string(), v.to_string()))
    .collect()
}

fn with(pairs: &[(&str, &str)]) -> HashMap<String, String> {
    let mut env = base();
    for (k, v) in pairs {
        env.insert(k.to_string(), v.to_string());
    }
    env
}

fn without(key: &str) -> HashMap<String, String> {
    let mut env = base();
    env.remove(key);
    env
}

#[test]
fn defaults_come_from_contract() {
    let c = Config::from_env_with(&base()).expect("config");
    let defaults = &contract::values().datasource_defaults;
    assert_eq!(
        defaults.url, "jdbc:postgresql://localhost:5432/postgres",
        "contract default changed: check the parsing below still applies"
    );
    assert_eq!(c.port, 8095);
    assert_eq!(c.db.host, "localhost");
    assert_eq!(c.db.port, 5432);
    assert_eq!(c.db.database, "postgres");
    assert!(c.db.params.is_empty());
    assert_eq!(c.db.username, defaults.username);
    assert_eq!(c.db.password.expose(), PASSWORD);
    assert_eq!(c.worker_key.expose(), WORKER_KEY);
    assert_eq!(c.jwks_url, "http://127.0.0.1:9000/oauth2/jwks");
    assert_eq!(c.issuer, "https://auth.example.test");
    assert_eq!(
        c.count_from,
        NaiveDate::parse_from_str(&contract::values().count_from_default, "%Y-%m-%d").unwrap()
    );
}

#[test]
fn explicit_values_win() {
    let c = Config::from_env_with(&with(&[
        ("USAGE_RS_PORT", "18095"),
        ("SPRING_DATASOURCE_USERNAME", "usage_reader"),
        ("USAGE_COUNT_FROM", " 2026-11-01 "),
    ]))
    .unwrap();
    assert_eq!(c.port, 18095);
    assert_eq!(c.db.username, "usage_reader");
    assert_eq!(c.count_from, NaiveDate::from_ymd_opt(2026, 11, 1).unwrap());
    // blank count-from falls back to the default, like UsageProperties
    let c = Config::from_env_with(&with(&[("USAGE_COUNT_FROM", "  ")])).unwrap();
    assert_eq!(c.count_from, NaiveDate::from_ymd_opt(2026, 10, 1).unwrap());
}

#[test]
fn jdbc_url_is_parsed() {
    let db = |url: &str| {
        Config::from_env_with(&with(&[("SPRING_DATASOURCE_URL", url)]))
            .map(|c| c.db)
            .map_err(|e| e.to_string())
    };
    let d = db("jdbc:postgresql://db.example.test:15432/usage").unwrap();
    assert_eq!(
        (d.host.as_str(), d.port, d.database.as_str()),
        ("db.example.test", 15432, "usage")
    );
    let d = db("jdbc:postgresql://192.0.2.10/postgres").unwrap();
    assert_eq!((d.host.as_str(), d.port), ("192.0.2.10", 5432));
    let d = db("jdbc:postgresql://[::1]:5433/postgres?currentSchema=com&ApplicationName=usage")
        .unwrap();
    assert_eq!((d.host.as_str(), d.port), ("::1", 5433));
    assert_eq!(
        d.params,
        vec![
            ("currentSchema".to_string(), "com".to_string()),
            ("ApplicationName".to_string(), "usage".to_string())
        ]
    );
    for bad in [
        "postgresql://localhost:5432/postgres",
        "jdbc:mysql://localhost:3306/x",
        "jdbc:postgresql://localhost:5432",
        "jdbc:postgresql://localhost:5432/",
        "jdbc:postgresql://:5432/postgres",
        "jdbc:postgresql://localhost:0/postgres",
        "jdbc:postgresql://localhost:99999/postgres",
        "jdbc:postgresql://localhost:x/postgres",
        "jdbc:postgresql://h1,h2/postgres",
        "jdbc:postgresql://user:pw@localhost/postgres",
        "jdbc:postgresql://localhost/a/b",
        "jdbc:postgresql://[::1/postgres",
    ] {
        let e = db(bad).expect_err(bad);
        assert!(e.contains("SPRING_DATASOURCE_URL"), "{bad}: {e}");
        assert!(!e.contains(bad), "error echoes the value: {e}");
    }
}

#[test]
fn missing_worker_key_or_jwks_or_issuer_refuses() {
    for key in [
        "WORKER_API_KEY",
        "USAGE_RS_JWKS_URL",
        "USAGE_RS_ISSUER",
        "SPRING_DATASOURCE_PASSWORD",
    ] {
        let e = Config::from_env_with(&without(key)).expect_err(key);
        assert!(e.contains(key), "{key}: {e}");
        let e = Config::from_env_with(&with(&[(key, "   ")])).expect_err(key);
        assert!(e.contains(key), "{key} blank: {e}");
    }
    let e = Config::from_env_with(&with(&[("USAGE_RS_JWKS_URL", "ftp://h/jwks")])).unwrap_err();
    assert!(e.contains("USAGE_RS_JWKS_URL"), "{e}");
}

#[test]
fn worker_key_and_password_are_taken_byte_for_byte() {
    let c = Config::from_env_with(&with(&[
        ("WORKER_API_KEY", " key with spaces "),
        ("SPRING_DATASOURCE_PASSWORD", " pw "),
    ]))
    .unwrap();
    assert_eq!(c.worker_key.expose(), " key with spaces ");
    assert_eq!(c.db.password.expose(), " pw ");
}

#[test]
fn bad_port_or_date_refuses() {
    for (key, value) in [
        ("USAGE_RS_PORT", "0"),
        ("USAGE_RS_PORT", "65536"),
        ("USAGE_RS_PORT", "80a"),
        ("USAGE_RS_PORT", "-1"),
        ("USAGE_COUNT_FROM", "2026-02-30"),
        ("USAGE_COUNT_FROM", "2026/10/01"),
        ("USAGE_COUNT_FROM", "2026-1-1"),
    ] {
        let e = Config::from_env_with(&with(&[(key, value)])).expect_err(value);
        assert!(e.contains(key), "{key}={value}: {e}");
        assert!(!e.contains(value), "error echoes the value: {e}");
    }
}

#[test]
fn secrets_never_in_debug_or_error() {
    let c = Config::from_env_with(&with(&[(
        "SPRING_DATASOURCE_URL",
        "jdbc:postgresql://localhost/postgres?ssl=false&token=fake-url-secret-qzx2",
    )]))
    .unwrap();
    let debug = format!("{c:?}");
    for secret in [PASSWORD, WORKER_KEY, "fake-url-secret-qzx2"] {
        assert!(!debug.contains(secret), "{secret} in {debug}");
    }
    assert!(debug.contains("ssl"), "param names stay visible: {debug}");
    assert_eq!(format!("{}", c.worker_key), "***");
    assert_eq!(format!("{:?}", c.db.password), "***");

    // a broken URL that carries a password is not echoed
    let e = Config::from_env_with(&with(&[(
        "SPRING_DATASOURCE_URL",
        "jdbc:postgresql://u:fake-url-secret-qzx3@h/db",
    )]))
    .unwrap_err();
    assert!(!e.contains("fake-url-secret-qzx3"), "{e}");
    // other errors do not carry the secrets either
    let mut env = with(&[("USAGE_RS_PORT", "bad")]);
    env.remove("USAGE_RS_ISSUER");
    let e = Config::from_env_with(&env).unwrap_err();
    for secret in [PASSWORD, WORKER_KEY] {
        assert!(!e.contains(secret), "{e}");
    }
}

#[test]
fn jdbc_url_parts_are_percent_decoded() {
    let db = |url: &str| {
        Config::from_env_with(&with(&[("SPRING_DATASOURCE_URL", url)]))
            .map(|c| c.db)
            .map_err(|e| e.to_string())
    };
    let d = db(
        "jdbc:postgresql://db%2Eexample.test:5433/my%2Ddb%20x?application%5FName=a%20b%26c&%73sl=fa%6Cse",
    )
    .unwrap();
    assert_eq!(d.host, "db.example.test");
    assert_eq!(d.database, "my-db x");
    assert_eq!(
        d.params,
        vec![
            ("application_Name".to_string(), "a b&c".to_string()),
            ("ssl".to_string(), "false".to_string())
        ]
    );
    // a decoded slash is part of the name, not a path separator
    assert!(db("jdbc:postgresql://localhost/a%2Fb").is_err());
    for bad in [
        "jdbc:postgresql://localhost/db%zz",
        "jdbc:postgresql://localhost/db%2",
        "jdbc:postgresql://localhost/db%ff",
        "jdbc:postgresql://loc%ffalhost/db",
        "jdbc:postgresql://localhost/db?a=%",
        "jdbc:postgresql://localhost/db?%c3=1",
    ] {
        let e = db(bad).expect_err(bad);
        assert!(e.contains("SPRING_DATASOURCE_URL"), "{bad}: {e}");
        assert!(e.contains("percent"), "{bad}: {e}");
    }
}

#[test]
fn jdbc_url_with_password_or_user_parameter_is_refused_without_echo() {
    for (url, name, secret) in [
        (
            "jdbc:postgresql://localhost/postgres?password=fake-url-secret-qzx4",
            "password",
            "fake-url-secret-qzx4",
        ),
        (
            "jdbc:postgresql://localhost/postgres?ssl=false&Password=fake-url-secret-qzx5",
            "password",
            "fake-url-secret-qzx5",
        ),
        (
            "jdbc:postgresql://localhost/postgres?pass%77ord=fake-url-secret-qzx6",
            "password",
            "fake-url-secret-qzx6",
        ),
        (
            "jdbc:postgresql://localhost/postgres?password",
            "password",
            "never-present",
        ),
        (
            "jdbc:postgresql://localhost/postgres?user=fake-user-qzx7",
            "user",
            "fake-user-qzx7",
        ),
    ] {
        let e = Config::from_env_with(&with(&[("SPRING_DATASOURCE_URL", url)])).unwrap_err();
        assert!(e.contains("SPRING_DATASOURCE_URL"), "{url}: {e}");
        assert!(e.contains(name), "names the parameter: {e}");
        assert!(!e.contains(secret), "value echoed: {e}");
        assert!(!e.contains(PASSWORD), "{e}");
    }
    // other parameter names are fine
    Config::from_env_with(&with(&[(
        "SPRING_DATASOURCE_URL",
        "jdbc:postgresql://localhost/postgres?passwordless=1&users=2",
    )]))
    .unwrap();
}
