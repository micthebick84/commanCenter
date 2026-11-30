//! Cloudflare DNS registrar against an in-process fake (never the real API).

mod common;

use common::http::{FakeServer, Recorded};
use netis_worker_rs::config::DnsConfig;
use netis_worker_rs::dns::Cloudflare;

const TOKEN: &str = "fake-token-abc123";
const RECORDS: &str = "/zones/zone1/dns_records";

fn cfg(base: &str) -> DnsConfig {
    DnsConfig {
        api_base: base.to_string(),
        token: TOKEN.to_string(),
        zone_id: "zone1".to_string(),
        tunnel_id: "tun-1".to_string(),
        owner_id: "worker-x".to_string(),
    }
}

fn ok(result: &str) -> (u16, String) {
    (
        200,
        format!(r#"{{"success":true,"errors":[],"result":{result}}}"#),
    )
}

fn is_get(r: &Recorded) -> bool {
    r.method == "GET"
}

#[test]
fn upsert_posts_when_absent() {
    let srv = FakeServer::start(|r| if is_get(r) { ok("[]") } else { ok("{}") });
    Cloudflare::new(&cfg(&srv.base_url))
        .upsert("task-1-win.example.test")
        .unwrap();
    let reqs = srv.requests();
    assert_eq!(reqs.len(), 2);
    assert_eq!(
        reqs[0].url,
        format!("{RECORDS}?type=CNAME&name.exact=task-1-win.example.test")
    );
    assert_eq!(reqs[1].method, "POST");
    assert_eq!(reqs[1].url, RECORDS);
    assert_eq!(
        reqs[1].body,
        r#"{"type":"CNAME","name":"task-1-win.example.test","content":"tun-1.cfargotunnel.com","proxied":true,"ttl":1,"comment":"netis-maker:worker-x"}"#
    );
    assert_eq!(reqs[1].header("Content-Type"), Some("application/json"));
}

#[test]
fn upsert_puts_when_present() {
    let srv = FakeServer::start(|r| {
        if is_get(r) {
            ok(r#"[{"id":"rec9","name":"task-1-win.example.test"}]"#)
        } else {
            ok("{}")
        }
    });
    Cloudflare::new(&cfg(&srv.base_url))
        .upsert("task-1-win.example.test")
        .unwrap();
    let reqs = srv.requests();
    assert_eq!(reqs[1].method, "PUT");
    assert_eq!(reqs[1].url, format!("{RECORDS}/rec9"));
    assert!(reqs[1].body.contains(r#""comment":"netis-maker:worker-x""#));
}

#[test]
fn lookup_rechecks_name_case_insensitively() {
    // The server ignores name.exact and returns other records plus a differently-cased match.
    let srv = FakeServer::start(|r| {
        if is_get(r) {
            ok(
                r#"[{"id":"other","name":"mac-stack.example.test"},{"id":"rec2","name":"TASK-1-Win.Example.Test"}]"#,
            )
        } else {
            ok("{}")
        }
    });
    Cloudflare::new(&cfg(&srv.base_url))
        .upsert("task-1-win.example.test")
        .unwrap();
    assert_eq!(srv.requests()[1].url, format!("{RECORDS}/rec2"));

    // No name matches: POST, never an overwrite of someone else's record.
    let srv = FakeServer::start(|r| {
        if is_get(r) {
            ok(r#"[{"id":"other","name":"mac-stack.example.test"}]"#)
        } else {
            ok("{}")
        }
    });
    Cloudflare::new(&cfg(&srv.base_url))
        .upsert("task-1-win.example.test")
        .unwrap();
    assert_eq!(srv.requests()[1].method, "POST");
}

#[test]
fn delete_is_noop_when_absent() {
    let srv = FakeServer::start(|_| ok("[]"));
    Cloudflare::new(&cfg(&srv.base_url))
        .delete("task-1-win.example.test")
        .unwrap();
    let reqs = srv.requests();
    assert_eq!(reqs.len(), 1);
    assert_eq!(reqs[0].method, "GET");
}

#[test]
fn delete_deletes_by_id() {
    let srv = FakeServer::start(|r| {
        if is_get(r) {
            ok(r#"[{"id":"rec7","name":"task-1-win.example.test"}]"#)
        } else {
            ok(r#"{"id":"rec7"}"#)
        }
    });
    Cloudflare::new(&cfg(&srv.base_url))
        .delete("task-1-win.example.test")
        .unwrap();
    let reqs = srv.requests();
    assert_eq!(reqs[1].method, "DELETE");
    assert_eq!(reqs[1].url, format!("{RECORDS}/rec7"));
    assert_eq!(reqs[1].body, "");
}

#[test]
fn authorization_header_is_bearer_token() {
    let srv = FakeServer::start(|r| if is_get(r) { ok("[]") } else { ok("{}") });
    Cloudflare::new(&cfg(&srv.base_url))
        .upsert("h.example.test")
        .unwrap();
    let reqs = srv.requests();
    assert_eq!(reqs.len(), 2);
    for r in reqs {
        assert_eq!(
            r.header("Authorization"),
            Some(format!("Bearer {TOKEN}").as_str())
        );
    }
}

#[test]
fn failure_message_matches_java_and_hides_token() {
    let srv = FakeServer::start(|_| {
        (
            403,
            r#"{"success":false,"errors":[{"code":10000,"message":"Authentication error"},{"code":"x1","message":"second"}]}"#
                .to_string(),
        )
    });
    let err = Cloudflare::new(&cfg(&srv.base_url))
        .upsert("h.example.test")
        .unwrap_err();
    assert_eq!(
        err,
        "Cloudflare API GET 실패 (HTTP 403): 10000 Authentication error; x1 second"
    );
    assert!(!err.contains(TOKEN));

    // No errors array, non-JSON body, empty body: the placeholder text.
    for body in [r#"{"success":false}"#, "<html>bad gateway</html>", ""] {
        let srv = FakeServer::start(move |_| (502, body.to_string()));
        let err = Cloudflare::new(&cfg(&srv.base_url))
            .delete("h.example.test")
            .unwrap_err();
        assert_eq!(
            err,
            "Cloudflare API GET 실패 (HTTP 502): (오류 메시지 없음)"
        );
    }
}

#[test]
fn failure_names_the_failing_method() {
    let srv = FakeServer::start(|r| {
        if is_get(r) {
            ok("[]")
        } else {
            (
                400,
                r#"{"success":false,"errors":[{"code":81053,"message":"exists"}]}"#.to_string(),
            )
        }
    });
    let err = Cloudflare::new(&cfg(&srv.base_url))
        .upsert("h.example.test")
        .unwrap_err();
    assert_eq!(err, "Cloudflare API POST 실패 (HTTP 400): 81053 exists");
}

#[test]
fn success_false_with_200_is_failure() {
    let srv = FakeServer::start(|_| {
        (
            200,
            r#"{"success":false,"errors":[{"code":1,"message":"nope"}],"result":[]}"#.to_string(),
        )
    });
    let err = Cloudflare::new(&cfg(&srv.base_url))
        .upsert("h.example.test")
        .unwrap_err();
    assert_eq!(err, "Cloudflare API GET 실패 (HTTP 200): 1 nope");
    // A 200 whose body is not JSON at all has no success flag either.
    let srv = FakeServer::start(|_| (200, "ok".to_string()));
    assert!(
        Cloudflare::new(&cfg(&srv.base_url))
            .upsert("h.example.test")
            .is_err()
    );
}

#[test]
fn redirect_is_not_followed() {
    let target = FakeServer::start(|_| ok("[]"));
    let location = format!("{}{RECORDS}", target.base_url);
    let srv = FakeServer::start_with_headers(move |_| {
        (
            302,
            String::new(),
            vec![("Location".to_string(), location.clone())],
        )
    });
    let err = Cloudflare::new(&cfg(&srv.base_url))
        .upsert("h.example.test")
        .unwrap_err();
    assert!(
        err.starts_with("Cloudflare API GET 실패 (HTTP 302)"),
        "{err}"
    );
    assert!(
        target.requests().is_empty(),
        "the redirect target must never be called"
    );
}

#[test]
fn host_is_url_encoded_in_query() {
    let srv = FakeServer::start(|_| ok("[]"));
    Cloudflare::new(&cfg(&srv.base_url))
        .delete("a b&c=d+é.example.test")
        .unwrap();
    assert_eq!(
        srv.requests()[0].url,
        format!("{RECORDS}?type=CNAME&name.exact=a+b%26c%3Dd%2B%C3%A9.example.test")
    );
}

#[test]
fn unreachable_server_is_an_error_without_token() {
    let base = common::http::refused_base_url();
    let err = Cloudflare::new(&cfg(&base))
        .upsert("h.example.test")
        .unwrap_err();
    assert!(err.starts_with("Cloudflare API GET"), "{err}");
    assert!(!err.contains(TOKEN));
}
