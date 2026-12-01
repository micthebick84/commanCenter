//! Task 6: what the close flow reuses from the deploy step. `stop_container` must do exactly
//! what `process_undeploy` does (same docker calls, same DNS requests, same wording), against
//! `fake-docker` and an in-process fake Cloudflare. Never the real docker or Cloudflare.
#![cfg(feature = "test-bins")]

mod common;

use common::TempDir;
use common::deploy::fake_deploy_config;
use common::http::FakeServer;
use netis_worker_rs::claude::ClaudeExec;
use netis_worker_rs::config::{DeployConfig, DnsConfig};
use netis_worker_rs::deploy::{DeployDeps, MIN_REGENERATE_TIME, process_undeploy, stop_container};
use netis_worker_rs::dns::Cloudflare;
use netis_worker_rs::docker::{Docker, Timeouts};
use netis_worker_rs::dto::TaskClaim;
use netis_worker_rs::mcp::McpSupport;
use netis_worker_rs::repo::GitCache;
use netis_worker_rs::worktree::Worktrees;
use serde_json::{Value, json};
use std::path::PathBuf;
use std::time::Duration;

const TASK_ID: i64 = 9000001;

fn cf_ok(result: &str) -> (u16, String) {
    (
        200,
        format!(r#"{{"success":true,"errors":[],"result":{result}}}"#),
    )
}

/// What a run left behind: the docker calls and the DNS requests (method, url).
#[derive(Debug, PartialEq)]
struct Seen {
    docker: Vec<Vec<String>>,
    dns: Vec<(String, String)>,
}

struct Case {
    root: TempDir,
    cfg: DeployConfig,
    script: Value,
}

impl Case {
    fn new(script: Value, dns: Option<&FakeServer>) -> Case {
        let root = TempDir::new("close-exports");
        let mut cfg = fake_deploy_config(root.path());
        if let Some(srv) = dns {
            cfg.public_access = true;
            cfg.slug_suffix = "-win".to_string();
            cfg.dns = Some(DnsConfig {
                api_base: srv.base_url.clone(),
                token: "fake-token-abc123".to_string(),
                zone_id: "zone1".to_string(),
                tunnel_id: "tun-1".to_string(),
                owner_id: "java-worker-1".to_string(),
            });
        }
        Case { root, cfg, script }
    }

    fn record(&self) -> PathBuf {
        self.root.path().join("docker.jsonl")
    }

    fn with_deps<T>(&self, f: impl FnOnce(&DeployDeps) -> T) -> T {
        let repos = self.root.path().join("repos");
        let cache = GitCache {
            repos_dir: repos.clone(),
            github_pat: None,
            gitlab_token: None,
            lock_wait: Duration::from_secs(10),
            lock_poll: Duration::from_millis(20),
            git_timeout: Duration::from_secs(60),
        };
        let worktrees = Worktrees {
            root: self.cfg.worktree_root.clone(),
        };
        let claude_json = self.root.path().join("claude.json");
        let claude = ClaudeExec {
            cli: PathBuf::from(env!("CARGO_BIN_EXE_fake-claude")),
            mcp: McpSupport::init(&claude_json, &self.root.path().join("worker-mcp.json")),
        };
        let docker = Docker::new(&self.cfg)
            .with_timeouts(Timeouts {
                rm: Duration::from_secs(1),
                ..Timeouts::default()
            })
            .with_env(vec![
                ("FAKE_DOCKER_SCRIPT".to_string(), self.script.to_string()),
                (
                    "FAKE_DOCKER_RECORD".to_string(),
                    self.record().to_string_lossy().into_owned(),
                ),
            ]);
        let dns = self.cfg.dns.as_ref().map(Cloudflare::new);
        let parent = netis_worker_rs::proc::parent_env();
        let deps = DeployDeps {
            worker_id: "rs-worker-1",
            cache: &cache,
            worktrees: &worktrees,
            claude: &claude,
            docker: &docker,
            dns: dns.as_ref(),
            cfg: &self.cfg,
            repos_dir: &repos,
            parent_env: &parent,
            min_regenerate_time: MIN_REGENERATE_TIME,
        };
        f(&deps)
    }

    fn docker_calls(&self) -> Vec<Vec<String>> {
        std::fs::read_to_string(self.record())
            .unwrap_or_default()
            .lines()
            .map(|l| {
                serde_json::from_str::<Value>(l).unwrap()["args"]
                    .as_array()
                    .unwrap()
                    .iter()
                    .map(|a| a.as_str().unwrap().to_string())
                    .collect()
            })
            .collect()
    }
}

fn dns_seen(srv: &Option<FakeServer>) -> Vec<(String, String)> {
    srv.as_ref()
        .map(|s| {
            s.requests()
                .into_iter()
                .map(|r| (r.method, r.url))
                .collect()
        })
        .unwrap_or_default()
}

fn dns_server() -> FakeServer {
    FakeServer::start(|r| {
        if r.method == "GET" {
            cf_ok(r#"[{"id":"rec7","name":"task-9000001-win.apps.example.test"}]"#)
        } else {
            cf_ok("{}")
        }
    })
}

/// Runs `stop_container` and, on an identical fresh setup, `process_undeploy`; returns the
/// outcome and what `stop_container` left behind, what `process_undeploy` reported and left.
fn both(
    script: Value,
    dns: bool,
    dns_status: Option<u16>,
) -> (Result<(), String>, Seen, Value, Seen) {
    let mk = || {
        if !dns {
            return None;
        }
        Some(match dns_status {
            Some(code) => FakeServer::start(move |_r| (code, r#"{"success":false}"#.to_string())),
            None => dns_server(),
        })
    };
    let srv_a = mk();
    let a = Case::new(script.clone(), srv_a.as_ref());
    let res = a.with_deps(|deps| stop_container(TASK_ID, deps));
    let seen_a = Seen {
        docker: a.docker_calls(),
        dns: dns_seen(&srv_a),
    };

    let srv_b = mk();
    let b = Case::new(script, srv_b.as_ref());
    let claim: TaskClaim = serde_json::from_value(
        json!({"id": TASK_ID, "kind": "UNDEPLOY", "githubRepo": "acme/widgets"}),
    )
    .unwrap();
    let r = b.with_deps(|deps| process_undeploy(&claim, deps));
    let seen_b = Seen {
        docker: b.docker_calls(),
        dns: dns_seen(&srv_b),
    };
    let reported = json!({
        "status": r.status,
        "deployLog": r.deploy_log,
        "failureReason": r.failure_reason,
    });
    (res, seen_a, reported, seen_b)
}

#[test]
fn stop_container_matches_process_undeploy_steps() {
    let (res, seen, reported, seen_undeploy) = both(json!({}), true, None);
    assert_eq!(res, Ok(()));
    assert_eq!(seen, seen_undeploy, "same docker calls and DNS requests");
    assert_eq!(
        seen.docker,
        vec![vec![
            "rm".to_string(),
            "-f".to_string(),
            "netis-task-9000001".to_string()
        ]]
    );
    assert_eq!(seen.dns.len(), 2);
    assert_eq!(seen.dns[1].0, "DELETE");
    assert!(seen.dns[1].1.ends_with("/dns_records/rec7"));
    assert_eq!(reported["status"], "PR_CREATED");
    assert_eq!(
        reported["deployLog"],
        "container netis-task-9000001 중지/제거"
    );
}

#[test]
fn stop_container_without_dns_only_calls_docker() {
    let (res, seen, _reported, seen_undeploy) = both(json!({}), false, None);
    assert_eq!(res, Ok(()));
    assert_eq!(seen, seen_undeploy);
    assert!(seen.dns.is_empty());
    assert_eq!(seen.docker.len(), 1);
}

#[test]
fn stop_container_ignores_dns_failure_like_process_undeploy() {
    let (res, seen, reported, seen_undeploy) = both(json!({}), true, Some(500));
    assert_eq!(res, Ok(()), "a DNS failure is only a warning");
    assert_eq!(seen, seen_undeploy);
    assert_eq!(seen.dns.len(), 1);
    assert_eq!(reported["status"], "PR_CREATED");
}

#[test]
fn stop_container_docker_failure_keeps_error_text_and_skips_dns() {
    let script = json!({"rm": [{"exit": 0, "sleepMs": 20000}]});
    let (res, seen, reported, seen_undeploy) = both(script, true, None);
    let err = res.unwrap_err();
    assert!(err.starts_with("컨테이너 중지 실패: "), "{err}");
    assert_eq!(seen, seen_undeploy);
    assert!(seen.dns.is_empty(), "no DNS request after a failed stop");
    assert_eq!(reported["status"], "DEPLOY_FAILED");
    assert_eq!(
        reported["failureReason"],
        json!(format!("중지 실패: {err}")),
        "process_undeploy wraps the same text"
    );
}
