//! Deploy status check and docker / DNS cleanup (`jobs::{docker_cli, docker_gc, reconcile}`)
//! against the `fake-docker` helper, an in-process fake API and a fake Cloudflare. Never the
//! real docker, API or DNS.
#![cfg(feature = "test-bins")]

mod common;

use common::TempDir;
use common::deploy::fake_deploy_config;
use common::http::{FakeServer, Recorded};
use netis_worker_rs::api::ApiClient;
use netis_worker_rs::config::DnsConfig;
use netis_worker_rs::dns::Cloudflare;
use netis_worker_rs::docker::{ContainerStatus, Docker};
use netis_worker_rs::dto::{UsageBatch, UsageEvent};
use netis_worker_rs::javatime::{epoch_decimal, parse_offset_date_time};
use netis_worker_rs::jobs::config::DockerGcConfig;
use netis_worker_rs::jobs::docker_cli::{self, ContainerRow};
use netis_worker_rs::jobs::docker_gc::{self, GcInputs, Round};
use netis_worker_rs::jobs::reconcile::{self, Seen};
use serde_json::{Value, json};
use std::collections::HashSet;
use std::path::PathBuf;
use std::time::Duration;
use time::OffsetDateTime;

const DEPLOYED_TASKS: &str = include_str!("../contract/deployed-tasks.json");
const PS_LINE: &str = "netis-task-5|exited|netis-task-5:aaa\n";
const OLD: &str = "2026-12-01T02:00:00Z|2026-12-01T01:00:00Z\n";

fn now() -> OffsetDateTime {
    at("2026-12-01T12:00:00Z")
}

fn at(text: &str) -> OffsetDateTime {
    parse_offset_date_time(text).unwrap()
}

fn gc_cfg() -> DockerGcConfig {
    DockerGcConfig {
        interval: Duration::from_secs(3600),
        grace: Duration::from_secs(3600),
        keep_images: 1,
    }
}

fn api(server: &FakeServer) -> ApiClient {
    ApiClient::new(&server.base_url, "fake-api-key", "w-1", &[])
}

/// An API that answers the deployed list with `status` / `body` and accepts everything else.
fn api_server(status: u16, body: &str) -> FakeServer {
    let body = body.to_string();
    FakeServer::start(move |r| {
        if r.method == "GET" {
            (status, body.clone())
        } else {
            (200, String::new())
        }
    })
}

fn out(stdout: &str) -> Value {
    json!({ "stdout": stdout })
}

fn failed(stderr: &str) -> Value {
    json!({ "exit": 1, "stderr": stderr })
}

struct Fake {
    dir: TempDir,
    record: PathBuf,
}

impl Fake {
    fn new() -> Fake {
        let dir = TempDir::new("jobs-docker");
        let record = dir.path().join("docker.jsonl");
        Fake { dir, record }
    }

    /// A docker on the fake. `DOCKER_HOST` is overridden with nothing, so a value of this
    /// machine never reaches a child.
    fn docker(&self, script: Value) -> Docker {
        let env = [
            ("DOCKER_HOST", String::new()),
            ("FAKE_DOCKER_SCRIPT", script.to_string()),
            (
                "FAKE_DOCKER_RECORD",
                self.record.to_string_lossy().into_owned(),
            ),
        ];
        Docker::new(&fake_deploy_config(self.dir.path()))
            .with_env(env.map(|(k, v)| (k.to_string(), v)).to_vec())
    }

    /// The recorded calls, each as its arguments joined with one space.
    fn calls(&self) -> Vec<String> {
        std::fs::read_to_string(&self.record)
            .unwrap_or_default()
            .lines()
            .map(|line| {
                let v: Value = serde_json::from_str(line).unwrap();
                let args: Vec<&str> = v["args"]
                    .as_array()
                    .unwrap()
                    .iter()
                    .map(|a| a.as_str().unwrap())
                    .collect();
                args.join(" ")
            })
            .collect()
    }

    fn calls_of(&self, sub: &str) -> Vec<String> {
        self.calls()
            .into_iter()
            .filter(|c| c.split(' ').next() == Some(sub))
            .collect()
    }

    fn assert_nothing_removed(&self) {
        let removing: Vec<String> = self
            .calls()
            .into_iter()
            .filter(|c| ["rm ", "rmi ", "image "].iter().any(|p| c.starts_with(p)))
            .collect();
        assert_eq!(removing, Vec::<String>::new());
    }
}

/// The round that removes one container, one image and prunes. Every "nothing is removed" test
/// changes one part of this.
fn baseline() -> Value {
    json!({
        "ps": [out(PS_LINE)],
        "images": [out("netis-task-5:new|sha256:2\nnetis-task-5:aaa|sha256:1\n")],
        "inspect": [{ "byArg": {
            "{{.Created}} netis-task-5": out(OLD),
            "{{.State.Restarting}} netis-task-5": out("false|false\n"),
        }}],
    })
}

fn round(api_server: &FakeServer, docker: &Docker, dns: Option<&Cloudflare>) -> Round {
    let inputs = GcInputs {
        docker,
        dns,
        base_domain: "apps.example.test",
        slug_suffix: "-win",
    };
    docker_gc::round(&api(api_server), &inputs, &gc_cfg(), now())
}

// ---- contract ------------------------------------------------------------------------------

#[test]
fn gc_plan_cases_from_contract() {
    let cases: Vec<Value> =
        serde_json::from_str(include_str!("../contract/cases/job-docker-gc.json")).unwrap();
    assert_eq!(cases.len(), 10);
    let text = |v: &Value| v.as_str().unwrap_or("").to_string();
    let texts = |v: &Value| -> Vec<String> { v.as_array().unwrap().iter().map(text).collect() };
    for case in &cases {
        let input = &case["in"];
        let containers: Vec<ContainerRow> = input["containers"]
            .as_array()
            .unwrap()
            .iter()
            .map(|c| ContainerRow {
                name: text(&c["name"]),
                state: text(&c["state"]),
                grace_ref: c["graceRefAt"].as_str().map(at),
                image: text(&c["imageRef"]),
            })
            .collect();
        let images: Vec<String> = input["images"]
            .as_array()
            .unwrap()
            .iter()
            .map(|i| text(&i["repoTag"]))
            .collect();
        let cfg = DockerGcConfig {
            interval: Duration::from_secs(3600),
            grace: Duration::from_secs(input["orphanGraceMinutes"].as_u64().unwrap() * 60),
            keep_images: input["keepImagesPerTask"].as_u64().unwrap() as usize,
        };
        let protected: HashSet<String> = texts(&input["protected"]).into_iter().collect();
        let plan = docker_gc::plan(
            &containers,
            &images,
            at(input["now"].as_str().unwrap()),
            &cfg,
            &protected,
        );
        let name = case["name"].as_str().unwrap();
        assert_eq!(
            plan.containers,
            texts(&case["out"]["containersToRemove"]),
            "{name}"
        );
        assert_eq!(plan.images, texts(&case["out"]["imagesToRemove"]), "{name}");
    }
}

#[test]
fn reconcile_reads_the_contract_task_list() {
    let server = api_server(200, DEPLOYED_TASKS);
    let fake = Fake::new();
    let docker = fake.docker(json!({ "inspect": [out("true|false\n")] }));
    let seen = reconcile::run_once(&api(&server), &docker);
    // 11 and 12 are looked at, 13 (DEPLOYING) is not
    assert_eq!(
        fake.calls(),
        vec![
            "inspect -f {{.State.Running}}|{{.State.Restarting}} netis-task-11",
            "inspect -f {{.State.Running}}|{{.State.Restarting}} netis-task-12",
        ]
    );
    assert_eq!(
        seen,
        Some(Seen {
            checked: 2,
            reported: 1,
            unknown: 0
        })
    );
    assert_eq!(server.requests()[0].url, "/worker/deployed-tasks");
    assert_eq!(
        server.requests()[0].header("X-Worker-API-Key"),
        Some("fake-api-key")
    );
}

#[test]
fn runtime_status_bodies_match_contract() {
    let server = api_server(200, DEPLOYED_TASKS);
    let fake = Fake::new();
    let docker = fake.docker(json!({ "inspect": [{ "byArg": {
        "netis-task-11": out("false|false\n"),
        "netis-task-12": out("true|false\n"),
    }}]}));
    reconcile::run_once(&api(&server), &docker);
    let posts: Vec<Recorded> = server
        .requests()
        .into_iter()
        .filter(|r| r.method == "POST")
        .collect();
    assert_eq!(posts.len(), 2);
    for (post, id, golden) in [
        (
            &posts[0],
            11,
            include_str!("../contract/runtime-status-lost.json"),
        ),
        (
            &posts[1],
            12,
            include_str!("../contract/runtime-status-recovered.json"),
        ),
    ] {
        assert_eq!(post.url, format!("/worker/tasks/{id}/runtime-status"));
        assert_eq!(
            serde_json::from_str::<Value>(&post.body).unwrap(),
            serde_json::from_str::<Value>(golden).unwrap()
        );
    }
}

#[test]
fn usage_calls_match_contract_text() {
    let golden: Value = serde_json::from_str(include_str!("../contract/usage-call.json")).unwrap();
    let server = FakeServer::start(|_| {
        (
            200,
            r#"{"received":2,"inserted":1,"updated":1,"skipped":0}"#.to_string(),
        )
    });
    let instant =
        |nanos: i128| epoch_decimal(OffsetDateTime::from_unix_timestamp_nanos(nanos).unwrap());
    let full = UsageEvent {
        event_key: "msg_1:req_1".into(),
        occurred_at: instant(1_796_000_523_456_000_000),
        category: "SYMPHONY".into(),
        model: "claude-opus-5-5".into(),
        speed: Some("standard".into()),
        service_tier: Some("standard".into()),
        entrypoint: Some("cli".into()),
        session_id: Some("session-1".into()),
        sidechain: true,
        input_tokens: 10,
        output_tokens: 20,
        cache_write5m_tokens: 30,
        cache_write1h_tokens: 40,
        cache_read_tokens: 50,
    };
    let sparse = UsageEvent {
        event_key: "msg_2".into(),
        occurred_at: instant(1_796_000_523_000_000_000),
        category: "DIRECT".into(),
        model: "unknown".into(),
        speed: None,
        service_tier: None,
        entrypoint: None,
        session_id: None,
        sidechain: false,
        input_tokens: 0,
        output_tokens: 0,
        cache_write5m_tokens: 0,
        cache_write1h_tokens: 0,
        cache_read_tokens: 0,
    };
    let client = api(&server);
    let reply = client
        .post_usage_events(&UsageBatch {
            machine: "pc-test".into(),
            unreadable_lines: 2,
            events: vec![full, sparse],
        })
        .unwrap();
    assert_eq!(
        (reply.received, reply.inserted, reply.updated, reply.skipped),
        (2, 1, 1, 0)
    );
    client
        .post_usage_events(&UsageBatch {
            machine: "pc-test".into(),
            unreadable_lines: 0,
            events: Vec::new(),
        })
        .unwrap();
    let requests = server.requests();
    for (sent, key) in requests.iter().zip(["with-events", "empty"]) {
        assert_eq!(sent.method, golden[key]["method"].as_str().unwrap());
        assert_eq!(sent.url, golden[key]["path"].as_str().unwrap());
        assert_eq!(sent.header("X-Worker-API-Key"), Some("fake-api-key"));
        assert_eq!(sent.header("Content-Type"), Some("application/json"));
        assert_eq!(sent.body, golden[key]["bodyText"].as_str().unwrap());
    }
}

#[test]
fn usage_post_without_a_reply_body_is_an_error() {
    let batch = UsageBatch {
        machine: "pc-test".into(),
        unreadable_lines: 0,
        events: Vec::new(),
    };
    for body in ["", "null"] {
        let empty = FakeServer::start(move |_| (200, body.to_string()));
        assert!(api(&empty).post_usage_events(&batch).is_err(), "{body:?}");
    }
}

// ---- docker answers ------------------------------------------------------------------------

#[test]
fn classify_only_trusts_a_missing_container() {
    use ContainerStatus::{Running, Stopped, Unknown};
    for text in [
        "Error: No such object: x",
        "Error response from daemon: No such container: x",
        "error: no such object: x",
    ] {
        assert_eq!(docker_cli::classify(1, text), Stopped, "{text}");
    }
    for text in [
        "ssh: Could not resolve hostname h: no such host",
        "Warning: identity file: No such file or directory",
        "Cannot connect to the Docker daemon",
        "",
    ] {
        assert_eq!(docker_cli::classify(1, text), Unknown, "{text}");
    }
    for (text, expected) in [
        ("true|false\n", Running),
        ("false|true\n", Running),
        ("  false|false  \n", Stopped),
        ("Warning: something\ntrue|false\n", Running),
        ("false|false\nWarning: something\n", Stopped),
        ("Warning: something\n", Unknown),
        ("", Unknown),
        ("true|false\nfalse|false\n", Unknown),
    ] {
        assert_eq!(docker_cli::classify(0, text), expected, "{text:?}");
    }
}

#[test]
fn status_that_cannot_run_docker_is_unknown() {
    let dir = TempDir::new("jobs-nodocker");
    let mut cfg = fake_deploy_config(dir.path());
    cfg.docker_bin = dir.path().join("no-such-docker");
    let docker = Docker::new(&cfg);
    assert_eq!(
        docker_cli::status(&docker, "netis-task-1"),
        ContainerStatus::Unknown
    );
}

#[test]
fn listings_skip_noise_and_use_the_java_arguments() {
    let fake = Fake::new();
    let docker = fake.docker(json!({
        "ps": [out("Warning: known hosts\nnetis-task-1|running|netis-task-1:a\nother|exited|nginx\n")],
        "images": [out("Warning: x\nnetis-task-1:b|sha256:2\nnginx:latest|sha256:3\nnetis-task-1:<none>|sha256:1\nnetis-task-9 broken\n")],
        "inspect": [out("Warning: y\n0001-01-01T00:00:00Z|2026-11-30T00:00:00.5Z\n")],
    }));
    let rows = docker_cli::owned_containers(&docker).unwrap();
    assert_eq!(rows.len(), 2);
    assert_eq!(rows[0].name, "netis-task-1");
    assert_eq!(
        rows[0].grace_ref, None,
        "running containers are not inspected"
    );
    // never started: the creation time
    assert_eq!(rows[1].grace_ref, Some(at("2026-11-30T00:00:00.5Z")));
    assert_eq!(
        docker_cli::own_images(&docker).unwrap(),
        vec!["netis-task-1:b", "netis-task-1:<none>"]
    );
    assert_eq!(
        fake.calls(),
        vec![
            "ps -a --filter label=netis-maker.task --format {{.Names}}|{{.State}}|{{.Image}}",
            "inspect -f {{.State.FinishedAt}}|{{.Created}} other",
            "images --format {{.Repository}}:{{.Tag}}|{{.ID}}",
        ]
    );
}

#[test]
fn creation_time_stands_in_only_for_a_container_that_never_ran() {
    for (answer, expected) in [
        (
            "2026-11-01T00:00:00Z|2026-10-01T00:00:00Z\n",
            Some("2026-11-01T00:00:00Z"),
        ),
        // never ran (year <= 2000): the creation time
        (
            "0001-01-01T00:00:00Z|2026-10-01T00:00:00Z\n",
            Some("2026-10-01T00:00:00Z"),
        ),
        // an unreadable finish time is not "never ran": the creation time is always older
        ("garbage|2026-10-01T00:00:00Z\n", None),
        ("|2026-10-01T00:00:00Z\n", None),
        ("garbage|garbage\n", None),
        ("0001-01-01T00:00:00Z|garbage\n", None),
        ("no separator\n", None),
    ] {
        let fake = Fake::new();
        let docker = fake.docker(json!({
            "ps": [out(PS_LINE)],
            "inspect": [out(answer)],
        }));
        let rows = docker_cli::owned_containers(&docker).unwrap();
        assert_eq!(rows[0].grace_ref, expected.map(at), "{answer:?}");
    }
    // a failed inspect keeps the container
    let fake = Fake::new();
    let docker = fake.docker(json!({ "ps": [out(PS_LINE)], "inspect": [failed("boom")] }));
    assert_eq!(
        docker_cli::owned_containers(&docker).unwrap()[0].grace_ref,
        None
    );
}

// ---- reconcile -----------------------------------------------------------------------------

#[test]
fn reconcile_reports_lost_and_recovered_only() {
    let tasks = r#"[{"id":1,"status":"DEPLOYED"},{"id":2,"status":"DEPLOY_LOST"},
        {"id":3,"status":"CLOSING"},{"id":4,"status":"DEPLOYED"},{"id":5,"status":"DEPLOY_LOST"},
        {"id":6,"status":"DEPLOYED"}]"#;
    let server = api_server(200, tasks);
    let fake = Fake::new();
    let docker = fake.docker(json!({ "inspect": [{ "byArg": {
        "netis-task-1": failed("Error: No such object: netis-task-1"),
        "netis-task-2": out("true|false\n"),
        "netis-task-4": out("true|false\n"),
        "netis-task-5": out("false|false\n"),
        "netis-task-6": failed("ssh: no such host"),
    }}]}));
    let seen = reconcile::run_once(&api(&server), &docker);
    let posts: Vec<(String, bool)> = server
        .requests()
        .into_iter()
        .filter(|r| r.method == "POST")
        .map(|r| {
            let v: Value = serde_json::from_str(&r.body).unwrap();
            (r.url, v["running"].as_bool().unwrap())
        })
        .collect();
    assert_eq!(
        posts,
        vec![
            ("/worker/tasks/1/runtime-status".to_string(), false),
            ("/worker/tasks/2/runtime-status".to_string(), true),
        ]
    );
    assert_eq!(
        seen,
        Some(Seen {
            checked: 5,
            reported: 2,
            unknown: 1
        })
    );
    assert!(!fake.calls().iter().any(|c| c.ends_with("netis-task-3")));
}

#[test]
fn reconcile_continues_after_a_failed_report() {
    let tasks = r#"[{"id":1,"status":"DEPLOYED"},{"id":2,"status":"DEPLOYED"}]"#;
    let server = FakeServer::start(move |r| {
        if r.method == "GET" {
            (200, tasks.to_string())
        } else if r.url.contains("/tasks/1/") {
            (500, "boom".to_string())
        } else {
            (200, String::new())
        }
    });
    let fake = Fake::new();
    let docker = fake.docker(json!({ "inspect": [out("false|false\n")] }));
    let seen = reconcile::run_once(&api(&server), &docker);
    assert_eq!(server.requests().len(), 3);
    assert_eq!(
        seen,
        Some(Seen {
            checked: 2,
            reported: 1,
            unknown: 0
        })
    );
}

#[test]
fn reconcile_without_a_list_does_nothing() {
    for (status, body) in [(500, "boom"), (200, ""), (200, "null")] {
        let server = api_server(status, body);
        let fake = Fake::new();
        let docker = fake.docker(json!({}));
        assert_eq!(
            reconcile::run_once(&api(&server), &docker),
            None,
            "{body:?}"
        );
        assert!(fake.calls().is_empty());
    }
}

// ---- cleanup -------------------------------------------------------------------------------

#[test]
fn gc_removes_the_planned_container_and_image() {
    let server = api_server(200, "[]");
    let fake = Fake::new();
    let report = round(&server, &fake.docker(baseline()), None);
    assert_eq!(
        fake.calls(),
        vec![
            "ps -a --filter label=netis-maker.task --format {{.Names}}|{{.State}}|{{.Image}}",
            "inspect -f {{.State.FinishedAt}}|{{.Created}} netis-task-5",
            "images --format {{.Repository}}:{{.Tag}}|{{.ID}}",
            "inspect -f {{.State.Running}}|{{.State.Restarting}} netis-task-5",
            "inspect -f {{.State.FinishedAt}}|{{.Created}} netis-task-5",
            "rm -f netis-task-5",
            "rmi netis-task-5:aaa",
            "image prune -f --filter label=netis-maker.task",
        ]
    );
    assert_eq!(report.lines, vec!["INFO GC: 컨테이너 1개, 이미지 1개 제거"]);
}

#[test]
fn gc_lists_containers_by_label() {
    let server = api_server(200, "[]");
    let fake = Fake::new();
    round(&server, &fake.docker(json!({})), None);
    assert!(fake.calls_of("ps")[0].contains("--filter label=netis-maker.task"));
}

#[test]
fn gc_keeps_protected_tasks() {
    let server = api_server(200, r#"[{"id":5,"status":"DEPLOYED"}]"#);
    let fake = Fake::new();
    round(&server, &fake.docker(baseline()), None);
    assert!(fake.calls_of("rm").is_empty());
    assert!(fake.calls_of("rmi").is_empty());
}

#[test]
fn gc_skips_the_round_when_the_deployed_list_fails() {
    for (status, body) in [(500, "boom"), (200, ""), (200, "null")] {
        let server = api_server(status, body);
        let fake = Fake::new();
        let report = round(&server, &fake.docker(baseline()), None);
        assert!(fake.calls().is_empty(), "{body:?}");
        assert!(
            report.lines[0]
                .starts_with("WARN GC 보호 목록 조회 실패 — 이번 주기 스킵 (fail-closed): "),
            "{:?}",
            report.lines
        );
    }
}

#[test]
fn gc_skips_the_round_when_ps_or_images_fails() {
    for (sub, answer) in [
        ("ps", failed("Cannot connect")),
        ("images", failed("Cannot connect")),
        // an in-use image may hide in a row that cannot be read
        (
            "ps",
            out("netis-task-1|running\nnetis-task-5|exited|netis-task-5:aaa\n"),
        ),
        ("ps", out("Warning netis-task-1|running|netis-task-1:a\n")),
    ] {
        let server = api_server(200, "[]");
        let fake = Fake::new();
        let mut script = baseline();
        script[sub] = json!([answer]);
        let report = round(&server, &fake.docker(script), None);
        fake.assert_nothing_removed();
        assert_eq!(report.lines.len(), 1, "{:?}", report.lines);
        assert!(
            report.lines[0].starts_with(&format!("WARN docker {sub} 조회 실패")),
            "{:?}",
            report.lines
        );
    }
}

#[test]
fn gc_rechecks_before_removing() {
    for recheck in [
        out("true|false\n"),
        out("Warning only\n"),
        failed("Cannot connect"),
    ] {
        let server = api_server(200, "[]");
        let fake = Fake::new();
        let mut script = baseline();
        script["inspect"][0]["byArg"]["{{.State.Restarting}} netis-task-5"] = recheck;
        let report = round(&server, &fake.docker(script), None);
        assert!(fake.calls_of("rm").is_empty(), "{:?}", fake.calls());
        assert_eq!(report.containers, 0);
        assert!(
            report
                .lines
                .contains(&"INFO GC 스킵: netis-task-5 가 계획 수립 후 다시 활성화됨".to_string())
        );
    }
}

#[test]
fn gc_reads_the_time_again_before_removing() {
    for again in [
        // a redeploy of the same name, still being filled by `docker cp`
        out("0001-01-01T00:00:00Z|2026-12-01T11:59:00Z\n"),
        out("garbage|2026-10-01T00:00:00Z\n"),
        failed("Cannot connect"),
    ] {
        let server = api_server(200, "[]");
        let fake = Fake::new();
        let mut script = baseline();
        script["inspect"] = json!([out(OLD), out("false|false\n"), again]);
        let report = round(&server, &fake.docker(script), None);
        assert_eq!(fake.calls_of("inspect").len(), 3);
        assert!(fake.calls_of("rm").is_empty(), "{:?}", fake.calls());
        assert_eq!(report.containers, 0);
        assert_eq!(
            report.lines[0],
            "INFO GC 스킵: netis-task-5 의 정지 시각이 유예 안이거나 읽을 수 없음"
        );
    }
}

#[test]
fn gc_warnings_carry_only_the_masked_end_of_docker_output() {
    let server = api_server(200, "[]");
    let fake = Fake::new();
    let mut script = baseline();
    // the token straddles the cut: cutting before masking would leave its tail readable
    let secret = "ghp_FAKEFAKEFAKEFAKEFAKE12345";
    script["rmi"] = json!([failed(&format!(
        "HEAD{} {secret} {}",
        "a".repeat(100),
        "b".repeat(280)
    ))]);
    let report = round(&server, &fake.docker(script), None);
    assert_eq!(
        report.lines[0],
        format!(
            "WARN GC 이미지 제거 netis-task-5:aaa 실패: exit 1: {} *** {}",
            "a".repeat(15),
            "b".repeat(280)
        )
    );
}

#[test]
fn gc_counts_only_what_was_removed() {
    let server = api_server(200, "[]");
    let fake = Fake::new();
    let mut script = baseline();
    let secret = "ghp_FAKEFAKEFAKEFAKEFAKE12345";
    script["rmi"] = json!([failed(&format!("conflict: {secret}\nimage is in use\n"))]);
    let report = round(&server, &fake.docker(script), None);
    assert_eq!(
        fake.calls_of("rmi"),
        vec!["rmi netis-task-5:aaa"],
        "never -f"
    );
    assert_eq!((report.containers, report.images), (1, 0));
    assert_eq!(
        report.lines,
        vec![
            "WARN GC 이미지 제거 netis-task-5:aaa 실패: exit 1: conflict: *** image is in use",
            "INFO GC: 컨테이너 1개, 이미지 0개 제거",
        ]
    );
}

// ---- DNS -----------------------------------------------------------------------------------

fn cloudflare(server: &FakeServer) -> Cloudflare {
    Cloudflare::new(&DnsConfig {
        api_base: server.base_url.clone(),
        token: "fake-token-abc123".to_string(),
        zone_id: "zone1".to_string(),
        tunnel_id: "tun-1".to_string(),
        owner_id: "worker-x".to_string(),
    })
}

fn host(label: &str) -> String {
    format!("{label}.apps.example.test")
}

/// Two pages of records; `list_status` is what the listing answers.
fn dns_server(list_status: u16) -> FakeServer {
    FakeServer::start(move |r| {
        let ok = |result: Value, pages: u32| {
            json!({"success": true, "errors": [], "result": result,
                   "result_info": {"total_pages": pages}})
            .to_string()
        };
        let record = |label: &str, comment: &str| json!({"id": format!("id-{label}"), "name": host(label), "comment": comment});
        let own = "netis-maker:worker-x";
        if r.method != "GET" {
            return (200, ok(json!({}), 1));
        }
        if let Some((_, name)) = r.url.split_once("name.exact=") {
            let label = name.split('.').next().unwrap();
            return (200, ok(json!([record(label, own)]), 1));
        }
        let page = if r.url.contains("&page=1&") {
            json!([
                record("task-1-win", own),
                record("task-2-win", own),
                record("task-3-win", own),
                record("task-4-win", own),
                record("task-5-mac", own),
                record("task-6-win", "netis-maker:someone-else"),
            ])
        } else {
            json!([record("task-7-win", own)])
        };
        (list_status, ok(page, 2))
    })
}

fn dns_script() -> Value {
    let stopped = failed("Error: No such object: x");
    json!({ "inspect": [{ "byArg": {
        "netis-task-1": stopped.clone(),
        "netis-task-2": out("true|false\n"),
        "netis-task-3": failed("Cannot connect"),
        "netis-task-4": stopped.clone(),
        "netis-task-5": stopped.clone(),
        "netis-task-6": stopped.clone(),
        "netis-task-7": stopped,
    }}]})
}

fn deleted(server: &FakeServer) -> Vec<String> {
    server
        .requests()
        .into_iter()
        .filter(|r| r.method == "DELETE")
        .map(|r| r.url.rsplit('/').next().unwrap().to_string())
        .collect()
}

#[test]
fn dns_sweep_deletes_only_confirmed_stopped_unprotected_records() {
    let server = api_server(200, r#"[{"id":1,"status":"DEPLOYED"}]"#);
    let dns = dns_server(200);
    let cf = cloudflare(&dns);
    let fake = Fake::new();
    let report = round(&server, &fake.docker(dns_script()), Some(&cf));
    assert_eq!(deleted(&dns), vec!["id-task-4-win", "id-task-7-win"]);
    assert_eq!(report.dns, 2);
    assert!(
        report
            .lines
            .contains(&"INFO GC: 공개 주소 DNS 레코드 2개 제거".to_string())
    );
    assert_eq!(
        dns.requests()[0].url,
        "/zones/zone1/dns_records?type=CNAME&per_page=100&page=1&comment.exact=netis-maker%3Aworker-x"
    );
    assert!(dns.requests()[1].url.contains("&page=2&"));
}

#[test]
fn a_failed_dns_list_skips_only_the_dns_part() {
    let server = api_server(200, "[]");
    let dns = dns_server(500);
    let cf = cloudflare(&dns);
    let fake = Fake::new();
    let report = round(&server, &fake.docker(baseline()), Some(&cf));
    assert_eq!((report.containers, report.images), (1, 1));
    assert!(deleted(&dns).is_empty());
    assert!(
        report
            .lines
            .last()
            .unwrap()
            .starts_with("WARN 공개 주소 DNS 목록 조회 실패 — 이번 주기 DNS 정리 스킵: "),
        "{:?}",
        report.lines
    );
}

#[test]
fn a_skipped_round_leaves_dns_alone() {
    let server = api_server(200, "[]");
    let dns = dns_server(200);
    let cf = cloudflare(&dns);
    let fake = Fake::new();
    round(
        &server,
        &fake.docker(json!({ "images": [failed("x")] })),
        Some(&cf),
    );
    assert!(dns.requests().is_empty());
}

#[test]
fn owned_record_list_needs_a_result_and_stops_at_a_hundred_pages() {
    let broken = FakeServer::start(|_| (200, r#"{"success":true}"#.to_string()));
    assert!(cloudflare(&broken).list_owned().is_err());
    let endless = FakeServer::start(|_| {
        (
            200,
            r#"{"success":true,"result":[{"name":"a.example.test","comment":"netis-maker:worker-x"}],"result_info":{"total_pages":1000}}"#
                .to_string(),
        )
    });
    assert_eq!(
        cloudflare(&endless).list_owned().unwrap(),
        vec!["a.example.test"]
    );
    assert_eq!(endless.requests().len(), 100);
}

#[test]
fn collect_changes_nothing() {
    let dns = dns_server(200);
    let cf = cloudflare(&dns);
    let fake = Fake::new();
    let mut script = baseline();
    script["inspect"][0]["byArg"]["netis-task-4"] = failed("No such container: netis-task-4");
    let docker = fake.docker(script);
    let inputs = GcInputs {
        docker: &docker,
        dns: Some(&cf),
        base_domain: "apps.example.test",
        slug_suffix: "-win",
    };
    let protected = HashSet::from(["netis-task-1".to_string()]);
    let (plan, names) = docker_gc::collect(&inputs, &gc_cfg(), &protected, now()).unwrap();
    assert_eq!(plan.containers, vec!["netis-task-5"]);
    assert_eq!(plan.images, vec!["netis-task-5:aaa"]);
    assert_eq!(names, vec![host("task-4-win")]);
    fake.assert_nothing_removed();
    assert!(deleted(&dns).is_empty());
}
