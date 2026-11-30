//! `api` tests against an in-process fake server.

mod common;

use common::http::{FakeServer, refused_base_url};
use netis_worker_rs::api::{ApiClient, ApiError};
use netis_worker_rs::dto::{Heartbeat, ResultRequest, Usage};
use serde_json::Value;

const KEY: &str = "secret-key-123";

fn client(base: &str) -> ApiClient {
    ApiClient::new(base, KEY, "w1", &["ANALYSIS".to_string()])
}

fn heartbeat() -> Heartbeat {
    Heartbeat {
        worker_id: "w1".into(),
        hostname: "h".into(),
        version: "0.1.0".into(),
        claude_session_ok: Some(true),
        vpn_status: Some("UP".into()),
        mcps: vec![],
        lost_report_count: 0,
        claude_auth_method: None,
        claude_auth_expires_at: None,
        dead_report_count: 0,
    }
}

fn failed_result() -> ResultRequest {
    ResultRequest {
        worker_id: "w1".into(),
        status: "FAILED".into(),
        markdown_result: None,
        subtasks_json: None,
        claude_log: None,
        duration_ms: None,
        failure_reason: Some("x".into()),
        usage: None,
        ..ResultRequest::default()
    }
}

fn json(raw: &str) -> Value {
    serde_json::from_str(raw).unwrap()
}

#[test]
fn every_request_has_api_key_header() {
    let srv = FakeServer::start(|r| {
        if r.url.contains("next-task") {
            (204, String::new())
        } else {
            (200, "{}".into())
        }
    });
    let c = client(&srv.base_url);
    c.heartbeat(&heartbeat()).unwrap();
    c.startup(&[1]).unwrap();
    c.next_task().unwrap();
    c.post_result(5, &failed_result()).unwrap();
    let reqs = srv.requests();
    assert_eq!(reqs.len(), 4);
    for q in reqs {
        assert_eq!(q.header("X-Worker-API-Key"), Some(KEY), "{}", q.url);
    }
}

#[test]
fn next_task_url_always_has_kinds() {
    let srv = FakeServer::start(|_| (204, String::new()));
    client(&srv.base_url).next_task().unwrap();
    let reqs = srv.requests();
    assert_eq!(reqs[0].method, "GET");
    assert_eq!(reqs[0].url, "/worker/next-task?workerId=w1&kinds=ANALYSIS");
    assert!(!reqs[0].url.contains("supports"));
}

#[test]
fn next_task_joins_several_kinds_with_literal_comma() {
    let srv = FakeServer::start(|_| (204, String::new()));
    let c = ApiClient::new(
        &srv.base_url,
        KEY,
        "w1",
        &["IMPLEMENTATION".to_string(), "DESIGN".to_string()],
    );
    c.next_task().unwrap();
    assert_eq!(
        srv.requests()[0].url,
        "/worker/next-task?workerId=w1&kinds=IMPLEMENTATION,DESIGN"
    );
}

#[test]
fn worker_id_is_percent_encoded_in_query() {
    let srv = FakeServer::start(|_| (204, String::new()));
    let c = ApiClient::new(&srv.base_url, KEY, "a b&c", &["ANALYSIS".to_string()]);
    c.next_task().unwrap();
    assert_eq!(
        srv.requests()[0].url,
        "/worker/next-task?workerId=a%20b%26c&kinds=ANALYSIS"
    );
}

#[test]
fn base_url_trailing_slash_is_tolerated() {
    let srv = FakeServer::start(|_| (204, String::new()));
    client(&format!("{}/", srv.base_url)).next_task().unwrap();
    assert!(srv.requests()[0].url.starts_with("/worker/next-task?"));
}

#[test]
fn next_task_204_is_none() {
    let srv = FakeServer::start(|_| (204, String::new()));
    assert_eq!(client(&srv.base_url).next_task().unwrap(), None);
}

#[test]
fn next_task_200_empty_body_is_none() {
    let srv = FakeServer::start(|_| (200, String::new()));
    assert_eq!(client(&srv.base_url).next_task().unwrap(), None);
}

#[test]
fn next_task_200_parses_contract_claim() {
    let srv = FakeServer::start(|_| {
        (
            200,
            include_str!("../contract/claim-analysis.json").to_string(),
        )
    });
    let claim = client(&srv.base_url).next_task().unwrap().unwrap();
    assert_eq!(claim.id, 1);
    assert_eq!(claim.kind, "ANALYSIS");
    assert_eq!(claim.github_repo, "acme/widgets");
}

#[test]
fn next_task_garbage_body_is_error() {
    let srv = FakeServer::start(|_| (200, "not json".into()));
    assert!(client(&srv.base_url).next_task().is_err());
}

#[test]
fn startup_ok_for_200_empty_and_404() {
    for (status, body) in [
        (200, include_str!("../contract/startup-response.json")),
        (200, ""),
        (204, ""),
        (404, "{\"error\":\"nope\"}"),
    ] {
        let srv = FakeServer::start(move |_| (status, body.to_string()));
        client(&srv.base_url)
            .startup(&[3, 7])
            .unwrap_or_else(|e| panic!("{status}: {e}"));
        let reqs = srv.requests();
        assert_eq!(reqs[0].method, "POST");
        assert_eq!(reqs[0].url, "/worker/startup?workerId=w1");
        assert_eq!(json(&reqs[0].body), json("{\"pendingTaskIds\":[3,7]}"));
    }
}

#[test]
fn startup_err_for_401_and_500_and_refused() {
    for status in [401, 403, 500, 503] {
        let srv = FakeServer::start(move |_| (status, "no".into()));
        let err = client(&srv.base_url).startup(&[]).unwrap_err();
        match (status, err) {
            (401 | 403, ApiError::Client { status: s, .. }) => assert_eq!(s, status),
            (500 | 503, ApiError::Server { status: s, .. }) => assert_eq!(s, status),
            (_, other) => panic!("{status}: {other:?}"),
        }
    }
    let err = client(&refused_base_url()).startup(&[]).unwrap_err();
    assert!(matches!(err, ApiError::Transport(_)), "{err:?}");
}

#[test]
fn heartbeat_body_matches_contract() {
    let srv = FakeServer::start(|_| (200, String::new()));
    let hb = Heartbeat {
        worker_id: "w-1".into(),
        hostname: "host-a".into(),
        version: "0.1.0".into(),
        claude_session_ok: Some(true),
        vpn_status: Some("UP".into()),
        mcps: vec!["docs".into()],
        lost_report_count: 0,
        claude_auth_method: Some("env-token".into()),
        claude_auth_expires_at: Some("2026-12-31T00:00:00Z".into()),
        dead_report_count: 0,
    };
    client(&srv.base_url).heartbeat(&hb).unwrap();
    let reqs = srv.requests();
    assert_eq!(reqs[0].url, "/worker/heartbeat");
    assert_eq!(
        json(&reqs[0].body),
        json(include_str!("../contract/heartbeat.json"))
    );
    assert!(
        reqs[0]
            .header("Content-Type")
            .unwrap()
            .starts_with("application/json")
    );
}

#[test]
fn post_result_body_matches_contract_shape() {
    let srv = FakeServer::start(|_| (200, String::new()));
    let r = ResultRequest {
        worker_id: "w-1".into(),
        status: "COMPLETED".into(),
        markdown_result: Some("## 1. 요구사항 요약\n내용".into()),
        subtasks_json: Some("[]".into()),
        claude_log: None,
        duration_ms: Some(1234),
        failure_reason: None,
        usage: Some(Usage {
            cost_usd: 0.12,
            input_tokens: 100,
            output_tokens: 50,
            cache_creation_tokens: 0,
            cache_read_tokens: 0,
        }),
        ..ResultRequest::default()
    };
    client(&srv.base_url).post_result(42, &r).unwrap();
    let reqs = srv.requests();
    assert_eq!(reqs[0].method, "POST");
    assert_eq!(reqs[0].url, "/worker/tasks/42/result");
    assert_eq!(
        json(&reqs[0].body),
        json(include_str!("../contract/result-analysis-ok.json"))
    );
}

#[test]
fn client_and_server_errors_are_distinguished() {
    let srv = FakeServer::start(|r| {
        if r.url.contains("/tasks/1/") {
            (409, "stale".into())
        } else {
            (502, "bad gateway".into())
        }
    });
    let c = client(&srv.base_url);
    let r = failed_result();
    match c.post_result(1, &r).unwrap_err() {
        ApiError::Client { status, body } => {
            assert_eq!(status, 409);
            assert_eq!(body, "stale");
        }
        other => panic!("{other:?}"),
    }
    assert!(matches!(
        c.post_result(2, &r).unwrap_err(),
        ApiError::Server { status: 502, .. }
    ));
}

#[test]
fn errors_never_contain_the_api_key() {
    let srv = FakeServer::start(|_| (500, "boom".into()));
    let refused = client(&refused_base_url()).startup(&[]).unwrap_err();
    let texts = [
        client(&srv.base_url).startup(&[]).unwrap_err().to_string(),
        refused.to_string(),
        format!("{refused:?}"),
        format!("{:?}", client(&srv.base_url).next_task().unwrap_err()),
    ];
    for t in texts {
        assert!(!t.contains(KEY), "{t}");
    }
}

/// A server that answers every request with 302 to a second local server.
fn redirecting_pair(status: u16) -> (FakeServer, FakeServer) {
    let target = FakeServer::start(|r| {
        if r.url.contains("next-task") {
            (204, String::new())
        } else {
            (200, "{}".into())
        }
    });
    let location = format!("{}/elsewhere", target.base_url);
    let redirector = FakeServer::start_with_headers(move |_| {
        (
            status,
            String::new(),
            vec![("Location".to_string(), location.clone())],
        )
    });
    (redirector, target)
}

#[test]
fn redirects_are_not_followed_and_count_as_server_errors() {
    for status in [301, 302, 303, 307, 308] {
        let (redirector, target) = redirecting_pair(status);
        let c = client(&redirector.base_url);
        let res = c.post_result(5, &failed_result());
        assert!(
            matches!(res, Err(ApiError::Server { status: s, .. }) if s == status),
            "{status}: {res:?}"
        );
        assert!(
            matches!(c.next_task(), Err(ApiError::Server { .. })),
            "{status}: next_task"
        );
        assert!(
            matches!(c.heartbeat(&heartbeat()), Err(ApiError::Server { .. })),
            "{status}: heartbeat"
        );
        assert!(
            matches!(c.startup(&[1]), Err(ApiError::Server { .. })),
            "{status}: startup"
        );
        assert_eq!(redirector.requests().len(), 4, "{status}");
        assert!(
            target.requests().is_empty(),
            "{status}: the redirect target was contacted: {:?}",
            target.requests()
        );
    }
}

#[test]
fn empty_kinds_never_poll_without_a_filter() {
    let srv = FakeServer::start(|_| (204, String::new()));
    let c = ApiClient::new(&srv.base_url, KEY, "w1", &[]);
    assert!(matches!(c.next_task(), Err(ApiError::Transport(_))));
    assert!(srv.requests().is_empty(), "{:?}", srv.requests());
}

#[test]
fn error_bodies_are_masked() {
    let srv = FakeServer::start(|_| (500, "boom https://oauth2:body-secret@h/x".into()));
    let err = client(&srv.base_url)
        .post_result(1, &failed_result())
        .unwrap_err();
    let text = err.to_string();
    assert!(!text.contains("body-secret"), "{text}");
    assert!(text.contains("https://***@h/x"), "{text}");
}

// ---- deploy additions ----

#[test]
fn supports_param_only_when_set() {
    let srv = FakeServer::start(|_| (204, String::new()));
    let kinds = ["ANALYSIS", "DEPLOY", "UNDEPLOY"].map(String::from);
    ApiClient::new(&srv.base_url, KEY, "w1", &kinds)
        .with_supports(&["deployOverrides"])
        .next_task()
        .unwrap();
    ApiClient::new(&srv.base_url, KEY, "w1", &kinds)
        .with_supports(&[])
        .next_task()
        .unwrap();
    ApiClient::new(&srv.base_url, KEY, "w1", &kinds)
        .with_supports(&["a", "b c"])
        .next_task()
        .unwrap();
    let urls: Vec<String> = srv.requests().into_iter().map(|r| r.url).collect();
    assert_eq!(
        urls[0],
        "/worker/next-task?workerId=w1&kinds=ANALYSIS,DEPLOY,UNDEPLOY&supports=deployOverrides"
    );
    assert_eq!(
        urls[1],
        "/worker/next-task?workerId=w1&kinds=ANALYSIS,DEPLOY,UNDEPLOY"
    );
    assert_eq!(
        urls[2],
        "/worker/next-task?workerId=w1&kinds=ANALYSIS,DEPLOY,UNDEPLOY&supports=a,b%20c"
    );
}

#[test]
fn deploy_claims_parse_through_next_task() {
    let srv = FakeServer::start(|_| {
        (
            200,
            include_str!("../contract/claim-deploy-overrides.json").to_string(),
        )
    });
    let claim = client(&srv.base_url).next_task().unwrap().unwrap();
    assert_eq!(claim.kind, "DEPLOY");
    assert_eq!(claim.env_vars.len(), 2);
    assert!(claim.deploy_overrides.is_some());
}

#[test]
fn post_deploy_log_body_matches_contract() {
    let srv = FakeServer::start(|_| (200, String::new()));
    client(&srv.base_url).post_deploy_log(42, 3, "Step 1/5 : FROM tomcat:9\n");
    let reqs = srv.requests();
    assert_eq!(reqs.len(), 1);
    assert_eq!(reqs[0].method, "POST");
    assert_eq!(reqs[0].url, "/worker/tasks/42/deploy-log");
    assert_eq!(reqs[0].header("X-Worker-API-Key"), Some(KEY));
    assert_eq!(
        json(&reqs[0].body),
        json(include_str!("../contract/deploy-log-chunk.json"))
    );
}

#[test]
fn post_deploy_log_masks_url_credentials() {
    let srv = FakeServer::start(|_| (200, String::new()));
    client(&srv.base_url).post_deploy_log(1, 0, "clone https://oauth2:chunk-secret@h/x.git");
    let body = &srv.requests()[0].body;
    assert!(!body.contains("chunk-secret"), "{body}");
    assert!(body.contains("https://***@h/x.git"), "{body}");
}

#[test]
fn post_deploy_log_failure_is_swallowed() {
    // refused connection, a 500 and a 404: no panic, no error to the caller, every call tried
    client(&refused_base_url()).post_deploy_log(1, 0, "x");
    let srv = FakeServer::start(|_| (500, "no".into()));
    let c = client(&srv.base_url);
    for seq in 0..5 {
        c.post_deploy_log(7, seq, "line");
    }
    c.post_deploy_log(8, 0, "line");
    assert_eq!(srv.requests().len(), 6);
}

#[test]
fn active_worktree_tasks_parses_contract() {
    let srv = FakeServer::start(|_| {
        (
            200,
            include_str!("../contract/active-worktree-tasks.json").to_string(),
        )
    });
    let tasks = client(&srv.base_url).active_worktree_tasks().unwrap();
    assert_eq!(srv.requests()[0].url, "/worker/active-worktree-tasks");
    assert_eq!(srv.requests()[0].method, "GET");
    assert_eq!(tasks.len(), 2);
    assert_eq!((tasks[0].id, tasks[0].status.as_str()), (5, "DEPLOYING"));
    assert_eq!(tasks[1].status, "IMPLEMENTING");
}

#[test]
fn active_worktree_tasks_fails_closed() {
    for (status, body) in [
        (200, ""),
        (200, "  "),
        (200, "not json"),
        (200, "{}"),
        (500, "x"),
    ] {
        let srv = FakeServer::start(move |_| (status, body.to_string()));
        assert!(
            client(&srv.base_url).active_worktree_tasks().is_err(),
            "{status} {body:?}"
        );
    }
    let srv = FakeServer::start(|_| (200, "[]".into()));
    assert_eq!(client(&srv.base_url).active_worktree_tasks().unwrap(), []);
}

#[test]
fn bad_claim_json_error_does_not_echo_values() {
    // wrong types make serde_json quote the offending value in its own message
    for body in [
        r#"{"id":1,"kind":"DEPLOY","envVars":[{"key":"K","value":"fake-password-123","secret":"fake-password-123"}]}"#,
        r#"{"id":"fake-password-123","kind":"DEPLOY"}"#,
        r#"{"id":1,"kind":"DEPLOY","deployOverrides":{"files":[{"path":"p","entries":{"k":["fake-password-123"]}}]}}"#,
        r#"{"id":1,"kind":"DEPLOY","envVars":[{"key":"K","value":"fake-password-123""#,
    ] {
        let srv = FakeServer::start(move |_| (200, body.to_string()));
        let err = client(&srv.base_url).next_task().unwrap_err();
        let text = format!("{err} {err:?}");
        assert!(matches!(err, ApiError::Transport(_)), "{text}");
        assert!(!text.contains("fake-password-123"), "{text}");
        assert!(text.contains("invalid claim body"), "{text}");
    }
}
