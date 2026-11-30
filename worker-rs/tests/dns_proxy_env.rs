//! The Cloudflare agent ignores env proxy variables (own binary: it sets process env).

mod common;

use common::http::FakeServer;
use netis_worker_rs::config::DnsConfig;
use netis_worker_rs::dns::Cloudflare;

#[test]
fn env_proxy_variables_do_not_reroute_cloudflare_calls() {
    // SAFETY: the only test in this binary, so no other thread reads or writes the env.
    unsafe {
        for k in [
            "HTTP_PROXY",
            "http_proxy",
            "HTTPS_PROXY",
            "https_proxy",
            "ALL_PROXY",
            "all_proxy",
        ] {
            std::env::set_var(k, "http://127.0.0.1:1"); // nothing listens there
        }
        std::env::remove_var("NO_PROXY");
        std::env::remove_var("no_proxy");
    }
    let srv = FakeServer::start(|r| {
        if r.method == "GET" {
            (
                200,
                r#"{"success":true,"errors":[],"result":[]}"#.to_string(),
            )
        } else {
            (
                200,
                r#"{"success":true,"errors":[],"result":{}}"#.to_string(),
            )
        }
    });
    let cfg = DnsConfig {
        api_base: srv.base_url.clone(),
        token: "fake-token-abc123".to_string(),
        zone_id: "zone1".to_string(),
        tunnel_id: "tun-1".to_string(),
        owner_id: "worker-x".to_string(),
    };
    Cloudflare::new(&cfg)
        .upsert("task-1-win.example.test")
        .expect("the call must go straight to the fake, not through HTTP_PROXY");
    assert_eq!(srv.requests().len(), 2);
}
