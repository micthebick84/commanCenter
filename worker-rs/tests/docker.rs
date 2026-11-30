//! `docker`: golden cases for the pure helpers, and the deploy / stop / image flows against the
//! `fake-docker` helper (a scripted stand-in for the docker CLI).

mod common;

use common::TempDir;
use netis_worker_rs::config::DeployConfig;
use netis_worker_rs::docker::{
    self, ContainerStatus, DeploySpec, Docker, ImageAvailability, PublicMode, Readiness, route,
};
use netis_worker_rs::dto::TaskClaim;
use netis_worker_rs::mask::SecretMasker;
use serde_json::{Value, json};
use std::cell::{Cell, RefCell};
use std::collections::{BTreeMap, HashSet};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::time::Duration;

// ---- golden helpers --------------------------------------------------------------------

fn load(raw: &str) -> Vec<Value> {
    serde_json::from_str(raw).expect("case file json")
}

fn cases_of<'a>(all: &'a [Value], func: &str) -> Vec<&'a Value> {
    all.iter().filter(|c| c["input"]["fn"] == func).collect()
}

/// Asserts the per-function case count (not `>=`), so a regenerated golden file cannot silently
/// shrink the coverage.
fn expect_count<'a>(all: &'a [Value], func: &str, expected: usize) -> Vec<&'a Value> {
    let found = cases_of(all, func);
    assert_eq!(found.len(), expected, "case count of {func}");
    found
}

fn name(case: &Value) -> &str {
    case["name"].as_str().unwrap()
}

fn pairs(v: &Value) -> Vec<(String, String)> {
    v.as_array()
        .unwrap()
        .iter()
        .map(|p| {
            (
                p[0].as_str().unwrap().to_string(),
                p[1].as_str().unwrap().to_string(),
            )
        })
        .collect()
}

fn spec_from(input: &Value) -> DeploySpec {
    DeploySpec {
        task_id: input["taskId"].as_i64().unwrap(),
        context_dir: PathBuf::from("."),
        image: input["imageName"].as_str().unwrap().to_string(),
        container: input["containerName"].as_str().unwrap().to_string(),
        container_port: input["containerPort"].as_u64().unwrap() as u16,
        env: pairs(&input["env"]),
        labels: pairs(&input["labels"]),
        build_args: pairs(&input["buildArgs"]),
        override_dir: None,
    }
}

fn public_from(input: &Value) -> Option<PublicMode> {
    input["publicMode"].as_bool().unwrap().then(|| PublicMode {
        network: input["network"].as_str().unwrap().to_string(),
        base_domain: input["baseDomain"].as_str().unwrap().to_string(),
        slug_suffix: input["slugSuffix"].as_str().unwrap().to_string(),
    })
}

fn strings(v: &Value) -> Vec<String> {
    v.as_array()
        .unwrap()
        .iter()
        .map(|s| s.as_str().unwrap().to_string())
        .collect()
}

// ---- golden: pure functions -------------------------------------------------------------

#[test]
fn docker_args_cases_from_contract() {
    let all = load(include_str!("../contract/cases/docker-args.json"));
    for case in expect_count(&all, "buildCommand", 6) {
        let got = docker::build_args(&spec_from(&case["input"]));
        assert_eq!(got, strings(&case["expected"]), "case {}", name(case));
    }
    for case in expect_count(&all, "buildRunArgs", 30) {
        let i = &case["input"];
        let got = docker::run_args(
            &spec_from(i),
            i["hostPort"].as_u64().unwrap() as u16,
            public_from(i).as_ref(),
        );
        assert_eq!(got, strings(&case["expected"]), "case {}", name(case));
    }
    for case in expect_count(&all, "buildCreateArgs", 30) {
        let i = &case["input"];
        let got = docker::create_args(
            &spec_from(i),
            i["hostPort"].as_u64().unwrap() as u16,
            public_from(i).as_ref(),
        );
        assert_eq!(got, strings(&case["expected"]), "case {}", name(case));
    }
    for case in expect_count(&all, "buildCopyArgs", 7) {
        let i = &case["input"];
        let got = docker::copy_args(
            i["overrideDirAbsolute"].as_str().unwrap(),
            i["separator"].as_str().unwrap(),
            i["containerName"].as_str().unwrap(),
        );
        assert_eq!(got, strings(&case["expected"]), "case {}", name(case));
    }
    assert_eq!(all.len(), 73, "every case of the file is covered above");
}

#[test]
fn run_echo_cases_from_contract() {
    let all = load(include_str!("../contract/cases/command-echo.json"));
    for case in expect_count(&all, "buildRunEcho", 24) {
        let i = &case["input"];
        let got = docker::run_echo(
            &spec_from(i),
            i["hostPort"].as_u64().unwrap() as u16,
            public_from(i).as_ref(),
            i["withOverride"].as_bool().unwrap(),
        );
        assert_eq!(
            got,
            case["expected"].as_str().unwrap(),
            "case {}",
            name(case)
        );
    }
}

#[test]
fn ports_cases_from_contract() {
    let all = load(include_str!("../contract/cases/ports.json"));
    for case in expect_count(&all, "allocateFor", 13) {
        let i = &case["input"];
        let in_use: HashSet<u16> = i["inUse"]
            .as_array()
            .unwrap()
            .iter()
            .map(|p| p.as_u64().unwrap() as u16)
            .collect();
        let got = docker::pick_port(
            i["from"].as_u64().unwrap() as u16,
            i["to"].as_u64().unwrap() as u16,
            &in_use,
            &HashSet::new(),
            i["remoteDaemon"].as_bool().unwrap(),
        );
        let expected = &case["expected"];
        match expected.get("error") {
            Some(msg) => assert_eq!(
                got,
                Err(msg.as_str().unwrap().to_string()),
                "case {}",
                name(case)
            ),
            None => assert_eq!(
                got,
                Ok(expected.as_u64().unwrap() as u16),
                "case {}",
                name(case)
            ),
        }
    }
    for case in expect_count(&all, "parsePublishedPorts", 15) {
        let got = docker::parse_published_ports(case["input"]["output"].as_str().unwrap());
        let want: HashSet<u16> = case["expected"]
            .as_array()
            .unwrap()
            .iter()
            .map(|p| p.as_u64().unwrap() as u16)
            .collect();
        assert_eq!(got, want, "case {}", name(case));
    }
    // The config module owns these two (Task 3); the golden file pins them next to the ports.
    for case in expect_count(&all, "isRemoteDaemon", 11) {
        let host = case["input"]["dockerHost"].as_str().unwrap_or("");
        assert_eq!(
            netis_worker_rs::config::is_remote_daemon(host),
            case["expected"].as_bool().unwrap(),
            "case {}",
            name(case)
        );
    }
    for case in expect_count(&all, "remoteConfigWarning", 14) {
        let i = &case["input"];
        // a null host: Java treats it as empty and prints it as the text "null"
        let (host, expected) = match i["publicHost"].as_str() {
            Some(h) => (h, case["expected"].as_str().map(str::to_string)),
            None => (
                "",
                case["expected"]
                    .as_str()
                    .map(|t| t.replace("DEPLOY_PUBLIC_HOST=null", "DEPLOY_PUBLIC_HOST=")),
            ),
        };
        assert_eq!(
            netis_worker_rs::config::remote_config_warning(
                i["remoteDaemon"].as_bool().unwrap(),
                host
            ),
            expected,
            "case {}",
            name(case)
        );
    }
    // `portRange` (17 cases): run through `Config::from_env_with` by
    // `port_range_and_base_domain_goldens_via_config` below.
    assert_eq!(cases_of(&all, "portRange").len(), 17);
    assert_eq!(
        all.len(),
        13 + 15 + 11 + 14 + 17,
        "every case of the file is accounted for"
    );
}

fn readiness_name(r: Readiness) -> &'static str {
    match r {
        Readiness::NotYet => "NOT_YET",
        Readiness::Ready => "READY",
        Readiness::AppFailed => "APP_FAILED",
    }
}

#[test]
fn readiness_cases_from_contract() {
    let all = load(include_str!("../contract/cases/readiness.json"));
    for case in expect_count(&all, "judgeReadiness", 17) {
        let i = &case["input"];
        let logs = i["logs"].as_str().map(str::to_string);
        let read = Cell::new(false);
        let verdict = docker::judge_readiness(i["httpStatus"].as_i64().unwrap() as i32, || {
            read.set(true);
            logs.clone()
        });
        assert_eq!(
            readiness_name(verdict),
            case["expected"]["verdict"].as_str().unwrap(),
            "case {}",
            name(case)
        );
        assert_eq!(
            read.get(),
            case["expected"]["logsRead"].as_bool().unwrap(),
            "logsRead of case {}",
            name(case)
        );
    }
    for case in expect_count(&all, "startupFailureMarker", 14) {
        let got = docker::startup_failure_marker(case["input"]["logs"].as_str());
        assert_eq!(got, case["expected"].as_str(), "case {}", name(case));
    }
    for case in expect_count(&all, "classifyManifestInspect", 13) {
        let i = &case["input"];
        let got = docker::classify_manifest_inspect(
            i["exitCode"].as_i64().unwrap() as i32,
            i["output"].as_str(),
        );
        let text = match got {
            ImageAvailability::Present => "PRESENT",
            ImageAvailability::Missing => "MISSING",
            ImageAvailability::Unknown => "UNKNOWN",
        };
        assert_eq!(
            text,
            case["expected"].as_str().unwrap(),
            "case {}",
            name(case)
        );
    }
    for case in expect_count(&all, "parseContainerState", 19) {
        let i = &case["input"];
        let got = docker::parse_container_state(
            i["dockerExitCode"].as_i64().unwrap() as i32,
            i["stdout"].as_str().unwrap_or(""),
        );
        assert_eq!(
            got.running,
            case["expected"]["running"].as_bool().unwrap(),
            "running of case {}",
            name(case)
        );
        assert_eq!(
            i64::from(got.exit_code),
            case["expected"]["exitCode"].as_i64().unwrap(),
            "exit code of case {}",
            name(case)
        );
    }
    for case in expect_count(&all, "classifyStatus", 15) {
        let i = &case["input"];
        let got = docker::classify_status(
            i["dockerExitCode"].as_i64().unwrap() as i32,
            i["stdout"].as_str(),
        );
        let text = match got {
            ContainerStatus::Running => "RUNNING",
            ContainerStatus::Stopped => "STOPPED",
            ContainerStatus::Unknown => "UNKNOWN",
        };
        assert_eq!(
            text,
            case["expected"].as_str().unwrap(),
            "case {}",
            name(case)
        );
    }
    assert_eq!(
        all.len(),
        17 + 14 + 13 + 19 + 15,
        "every case of the file is covered above"
    );
}

#[test]
fn public_route_cases_from_contract() {
    let all = load(include_str!("../contract/cases/public-route.json"));
    for case in expect_count(&all, "slug", 26) {
        let i = &case["input"];
        let got = route::slug(
            i["taskId"].as_i64().unwrap(),
            i["suffix"].as_str().unwrap_or(""),
        );
        assert_eq!(
            got,
            case["expected"].as_str().unwrap(),
            "case {}",
            name(case)
        );
    }
    for case in expect_count(&all, "hostname", 6) {
        let i = &case["input"];
        let got = route::hostname(
            i["taskId"].as_i64().unwrap(),
            i["baseDomain"].as_str().unwrap(),
            i["suffix"].as_str().unwrap_or(""),
        );
        assert_eq!(
            got,
            case["expected"].as_str().unwrap(),
            "case {}",
            name(case)
        );
    }
    for case in expect_count(&all, "publicUrl", 7) {
        let i = &case["input"];
        let got = route::url(
            i["taskId"].as_i64().unwrap(),
            i["baseDomain"].as_str().unwrap(),
            i["suffix"].as_str().unwrap_or(""),
        );
        assert_eq!(
            got,
            case["expected"].as_str().unwrap(),
            "case {}",
            name(case)
        );
    }
    for case in expect_count(&all, "dockerLabels", 8) {
        let i = &case["input"];
        let got = route::labels(
            i["taskId"].as_i64().unwrap(),
            i["containerPort"].as_u64().unwrap() as u16,
            i["baseDomain"].as_str().unwrap(),
            i["suffix"].as_str().unwrap_or(""),
        );
        assert_eq!(got, strings(&case["expected"]), "case {}", name(case));
    }
    for case in expect_count(&all, "taskIdOf", 33) {
        let i = &case["input"];
        // a null host or domain never matches
        let got = match (i["hostname"].as_str(), i["baseDomain"].as_str()) {
            (Some(host), Some(base)) => {
                route::task_id_of(host, base, i["suffix"].as_str().unwrap_or(""))
            }
            _ => None,
        };
        assert_eq!(got, case["expected"].as_i64(), "case {}", name(case));
    }
    // `publicAccessBaseDomain` (1 case) is run through `Config::from_env_with` by
    // `port_range_and_base_domain_goldens_via_config`.
    assert_eq!(cases_of(&all, "publicAccessBaseDomain").len(), 1);
    assert_eq!(
        all.len(),
        26 + 6 + 7 + 8 + 33 + 1,
        "every case of the file is accounted for"
    );
}

#[test]
fn port_conflict_detection() {
    for text in [
        "docker: Error response from daemon: driver failed programming external connectivity: Bind for 0.0.0.0:19000 failed: port is already allocated.",
        "listen tcp4 0.0.0.0:19000: bind: Address already in use",
        "Ports are not available: exposing port TCP 0.0.0.0:19000 -> 0.0.0.0:0: listen tcp 0.0.0.0:19000",
        "PORT IS ALREADY ALLOCATED",
        "Address Already In Use",
        "PORTS ARE NOT AVAILABLE",
    ] {
        assert!(docker::is_port_conflict(text), "{text}");
    }
    for text in [
        "",
        "Unable to find image 'netis-task-7:abc1234' locally",
        "docker: Error response from daemon: No such image",
        "port 19000 is busy",
        "address in use",
    ] {
        assert!(!docker::is_port_conflict(text), "{text}");
    }
}

#[test]
fn names_follow_the_java_naming() {
    assert_eq!(docker::container_name(54), "netis-task-54");
    assert_eq!(
        docker::image_name(54, Some("0123456789abcdef")),
        "netis-task-54:0123456"
    );
    assert_eq!(docker::image_name(54, Some("abc")), "netis-task-54:abc");
    assert_eq!(docker::image_name(54, None), "netis-task-54:latest");
}

#[test]
fn pick_port_skips_tried_ports() {
    let none = HashSet::new();
    let tried: HashSet<u16> = [19000, 19001].into_iter().collect();
    assert_eq!(
        docker::pick_port(19000, 19005, &none, &tried, true),
        Ok(19002)
    );
    let published: HashSet<u16> = [19002].into_iter().collect();
    assert_eq!(
        docker::pick_port(19000, 19005, &published, &tried, true),
        Ok(19003)
    );
    assert_eq!(
        docker::pick_port(19000, 19001, &none, &tried, true),
        Err("사용 가능한 포트가 범위에 없음: 19000-19001".to_string())
    );
}

// Note: Rust std sets SO_REUSEADDR on Unix listeners, while Java binds with
// `setReuseAddress(false)` (PortAllocator). On Linux a port in TIME_WAIT counts as free here but
// not in Java; Windows (the live PC) is unaffected, and the port-conflict retry absorbs a miss.
#[test]
fn remote_daemon_skips_bind_test() {
    // a port that something on THIS machine is listening on
    let busy = std::net::TcpListener::bind("0.0.0.0:0").unwrap();
    let port = busy.local_addr().unwrap().port();
    let none = HashSet::new();
    assert_eq!(docker::pick_port(port, port, &none, &none, true), Ok(port));
    assert!(docker::pick_port(port, port, &none, &none, false).is_err());
}

/// Cases where Rust's `parse_port_range` deliberately differs from Java (accepted deviations).
const PORT_RANGE_DEVIATIONS: [(&str, &str); 3] = [
    (
        "portRange/three-parts-uses-first-two",
        "Java takes the first two parts; Rust rejects a range with more than one dash",
    ),
    (
        "portRange/fullwidth-digits-are-accepted",
        "Java parseInt takes fullwidth digits; Rust accepts ASCII digits only",
    ),
    (
        "portRange/reversed",
        "Java accepts from > to and fails at allocation; Rust fails early in config",
    ),
];

fn deploy_env_for(dir: &Path) -> std::collections::HashMap<String, String> {
    let claude = dir.join("fake-claude-file");
    let docker = dir.join("fake-docker-file");
    std::fs::write(&claude, "").unwrap();
    std::fs::write(&docker, "").unwrap();
    [
        ("WORKER_ID", "w-test"),
        ("API_BASE_URL", "http://127.0.0.1:1"),
        ("WORKER_API_KEY", "fake-key-123456"),
        ("WORKER_KINDS", "DEPLOY,UNDEPLOY"),
    ]
    .iter()
    .map(|(k, v)| (k.to_string(), v.to_string()))
    .chain([
        (
            "CLAUDE_CLI".to_string(),
            claude.to_string_lossy().into_owned(),
        ),
        (
            "DOCKER_BIN".to_string(),
            docker.to_string_lossy().into_owned(),
        ),
    ])
    .collect()
}

#[test]
fn port_range_and_base_domain_goldens_via_config() {
    let dir = TempDir::new("cfg-goldens");
    let config_with = |extra: (&str, Option<&str>)| {
        let mut env = deploy_env_for(dir.path());
        if let Some(v) = extra.1 {
            env.insert(extra.0.to_string(), v.to_string());
        }
        netis_worker_rs::config::Config::from_env_with(&env, dir.path(), &["DEPLOY", "UNDEPLOY"])
    };
    let all = load(include_str!("../contract/cases/ports.json"));
    let mut checked = 0;
    for case in expect_count(&all, "portRange", 17) {
        let raw = case["input"]["portRange"].as_str();
        let got = config_with(("DEPLOY_PORT_RANGE", raw)).map(|c| {
            let d = c.deploy.unwrap();
            (d.port_from, d.port_to)
        });
        let n = name(case);
        if let Some((_, why)) = PORT_RANGE_DEVIATIONS.iter().find(|(d, _)| *d == n) {
            // accepted deviation: Rust's config is fatal here
            let err = got.expect_err(why);
            assert!(err.contains("DEPLOY_PORT_RANGE"), "{n}: {err}");
            continue;
        }
        let expected = &case["expected"];
        match expected.get("error") {
            Some(_) => {
                let err = got.expect_err(n);
                assert!(err.contains("DEPLOY_PORT_RANGE"), "{n}: {err}");
            }
            None => assert_eq!(
                got,
                Ok((
                    expected["from"].as_u64().unwrap() as u16,
                    expected["to"].as_u64().unwrap() as u16
                )),
                "{n}"
            ),
        }
        checked += 1;
    }
    assert_eq!(checked, 17 - PORT_RANGE_DEVIATIONS.len());

    let routes = load(include_str!("../contract/cases/public-route.json"));
    for case in expect_count(&routes, "publicAccessBaseDomain", 1) {
        let cfg = config_with((
            "DEPLOY_PUBLIC_BASE_DOMAIN",
            case["input"]["configured"].as_str(),
        ))
        .unwrap();
        assert_eq!(
            cfg.deploy.unwrap().base_domain,
            case["expected"].as_str().unwrap(),
            "case {}",
            name(case)
        );
    }
}

// ---- fake docker fixture -----------------------------------------------------------------

struct Fixture {
    dir: TempDir,
    context: PathBuf,
    record: PathBuf,
    script: RefCell<Value>,
}

impl Fixture {
    fn new() -> Fixture {
        let dir = TempDir::new("docker");
        let context = dir.path().join("context");
        std::fs::create_dir_all(&context).unwrap();
        let record = dir.path().join("record.jsonl");
        Fixture {
            dir,
            context,
            record,
            script: RefCell::new(Value::Null),
        }
    }

    fn config(&self) -> DeployConfig {
        DeployConfig {
            docker_bin: PathBuf::from(env!("CARGO_BIN_EXE_fake-docker")),
            worktree_root: self.dir.path().join("worktrees"),
            public_host: "deploy-host.example.test".to_string(),
            port_from: 19000,
            port_to: 19099,
            default_port: 8080,
            build_timeout: Duration::from_secs(60),
            dockerfile_timeout: Duration::from_secs(60),
            prebuild_timeout: Duration::from_secs(60),
            healthcheck_seconds: 3,
            readiness_seconds: 3,
            readiness_path: "/".to_string(),
            public_access: false,
            base_domain: "apps.example.test".to_string(),
            slug_suffix: String::new(),
            network: "netis-deploy".to_string(),
            dns: None,
            toolchains: BTreeMap::new(),
            // no local bind test: the ports must not depend on what runs on the test machine
            remote_daemon: true,
        }
    }

    /// The fake's script and record file, handed to every docker call as environment.
    fn env(&self) -> Vec<(String, String)> {
        vec![
            (
                "FAKE_DOCKER_SCRIPT".to_string(),
                self.script.borrow().to_string(),
            ),
            (
                "FAKE_DOCKER_RECORD".to_string(),
                self.record.to_string_lossy().into_owned(),
            ),
        ]
    }

    /// A docker that polls fast and whose probe always answers `status`.
    fn docker(&self, cfg: &DeployConfig, status: i32) -> Docker {
        Docker::new(cfg)
            .with_poll_interval(Duration::from_millis(1))
            .with_probe(Box::new(move |_url| status))
            .with_env(self.env())
    }

    fn spec(&self) -> DeploySpec {
        DeploySpec {
            task_id: 7,
            context_dir: self.context.clone(),
            image: docker::image_name(7, Some("abc1234def")),
            container: docker::container_name(7),
            container_port: 8080,
            env: vec![("MODE".to_string(), "prod".to_string())],
            labels: vec![("netis-maker.task".to_string(), "7".to_string())],
            build_args: vec![("NETIS_GIT_SHA".to_string(), "abc1234def".to_string())],
            override_dir: None,
        }
    }

    fn script(&self, script: Value) {
        *self.script.borrow_mut() = script;
    }

    fn records(&self) -> Vec<Value> {
        std::fs::read_to_string(&self.record)
            .unwrap_or_default()
            .lines()
            .map(|l| serde_json::from_str(l).unwrap())
            .collect()
    }

    fn calls(&self) -> Vec<Vec<String>> {
        self.records().iter().map(|r| strings(&r["args"])).collect()
    }

    fn subs(&self) -> Vec<String> {
        self.calls().into_iter().map(|c| c[0].clone()).collect()
    }

    fn count(&self, sub: &str) -> usize {
        self.subs().iter().filter(|s| *s == sub).count()
    }
}

fn ok(stdout: &str) -> Value {
    json!({"exit": 0, "stdout": stdout})
}

fn fail(code: i32, stdout: &str) -> Value {
    json!({"exit": code, "stdout": stdout})
}

/// A script where everything succeeds: `docker run` prints a container id, the container stays up.
fn healthy_script() -> Value {
    json!({
        "build": [ok("Step 1/3 : FROM base\nSuccessfully built abc\n")],
        "rm": [ok("")],
        "ps": [ok("")],
        "run": [ok("c0ffee123456\n")],
        "create": [ok("c0ffee123456\n")],
        "cp": [ok("")],
        "start": [ok("netis-task-7\n")],
        "inspect": [ok("true 0\n")],
        "logs": [ok("Server startup in 1200 ms\n")],
        "update": [ok("netis-task-7\n")],
        "stop": [ok("")],
    })
}

struct Run {
    result: Result<docker::Deployed, docker::DeployFailed>,
    sink: Vec<String>,
}

fn deploy(docker: &Docker, spec: &DeploySpec, masker: &SecretMasker) -> Run {
    let mut sink: Vec<String> = Vec::new();
    let result = docker.deploy(spec, masker, &mut |s: &str| sink.push(s.to_string()));
    Run { result, sink }
}

fn no_secrets() -> SecretMasker {
    SecretMasker::from_claim(
        &serde_json::from_value::<TaskClaim>(json!({"id": 7, "kind": "DEPLOY"})).unwrap(),
    )
}

fn same_dir(a: &str, b: &Path) -> bool {
    let a = std::fs::canonicalize(a).ok();
    a.is_some() && a == std::fs::canonicalize(b).ok()
}

// ---- flows -------------------------------------------------------------------------------

#[test]
fn happy_path_runs_commands_in_java_order() {
    let fx = Fixture::new();
    let mut script = healthy_script();
    script["ps"] = json!([ok("0.0.0.0:19000->8080/tcp, :::19000->8080/tcp\n")]);
    fx.script(script);
    let cfg = fx.config();
    let run = deploy(&fx.docker(&cfg, 200), &fx.spec(), &no_secrets());
    let deployed = run.result.expect("deploy succeeds");

    assert_eq!(
        fx.subs(),
        ["build", "rm", "ps", "run", "inspect", "update", "logs"]
    );
    let calls = fx.calls();
    assert_eq!(
        calls[0],
        [
            "build",
            "-t",
            "netis-task-7:abc1234",
            "--label",
            "netis-maker.task=7",
            "--build-arg",
            "NETIS_GIT_SHA=abc1234def",
            "."
        ]
    );
    assert_eq!(calls[1], ["rm", "-f", "netis-task-7"]);
    assert_eq!(calls[2], ["ps", "--format", "{{.Ports}}"]);
    assert_eq!(
        calls[3],
        [
            "run",
            "-d",
            "--name",
            "netis-task-7",
            "-p",
            "19001:8080",
            "--label",
            "netis-maker.task=7",
            "-e",
            "MODE=prod",
            "netis-task-7:abc1234"
        ]
    );
    assert_eq!(
        calls[4],
        [
            "inspect",
            "-f",
            "{{.State.Running}} {{.State.ExitCode}}",
            "netis-task-7"
        ]
    );
    assert_eq!(
        calls[5],
        ["update", "--restart", "unless-stopped", "netis-task-7"]
    );
    assert_eq!(calls[6], ["logs", "--tail", "100", "netis-task-7"]);

    // build, rm and run use the build context as working directory, the rest the worker's own
    let records = fx.records();
    for i in [0, 1, 3, 5] {
        assert!(
            same_dir(records[i]["cwd"].as_str().unwrap(), &fx.context),
            "call {i}"
        );
    }
    let here = std::env::current_dir().unwrap();
    for i in [2, 4, 6] {
        assert!(
            same_dir(records[i]["cwd"].as_str().unwrap(), &here),
            "call {i}"
        );
    }

    assert_eq!(deployed.container_id, "c0ffee123456");
    assert_eq!(deployed.host_port, 19001);
    assert_eq!(deployed.url, "http://deploy-host.example.test:19001");
    assert_eq!(
        deployed.log,
        "$ docker build -t netis-task-7:abc1234 --label netis-maker.task=7 --build-arg NETIS_GIT_SHA=abc1234def .\n\
         Step 1/3 : FROM base\nSuccessfully built abc\n\
         \n$ docker run -d --name netis-task-7 -p 19001:8080 --label netis-maker.task=7 -e MODE=••• netis-task-7:abc1234\n\
         c0ffee123456\n\
         \n[헬스체크: 최대 3초 — 생존 확인 + HTTP readiness(/)]\n\
         [헬스체크 통과: 1초 — HTTP readiness 확인(/ → 200)]\n\
         [재시작 정책 부여: --restart unless-stopped]\n"
    );
    // the sink gets the same pieces (without the newline of the `$` lines), then the app log
    assert_eq!(
        run.sink[0],
        "$ docker build -t netis-task-7:abc1234 --label netis-maker.task=7 --build-arg NETIS_GIT_SHA=abc1234def ."
    );
    assert_eq!(run.sink[1], "Step 1/3 : FROM base");
    assert_eq!(
        run.sink.last().unwrap(),
        "--- container logs ---\nServer startup in 1200 ms\n"
    );
}

#[test]
fn build_failure_stops_before_run() {
    let fx = Fixture::new();
    let mut script = healthy_script();
    script["build"] = json!([fail(1, "boom line\n")]);
    fx.script(script);
    let cfg = fx.config();
    let err = deploy(&fx.docker(&cfg, 200), &fx.spec(), &no_secrets())
        .result
        .unwrap_err();
    assert_eq!(err.message, "docker build 실패 (exit=1)");
    assert_eq!(err.exception, None);
    assert!(err.log.contains("boom line\n"), "{}", err.log);
    assert_eq!(fx.subs(), ["build"]);
}

#[test]
fn build_timeout_is_a_generic_failure() {
    let fx = Fixture::new();
    let mut script = healthy_script();
    script["build"] = json!([{"exit": 0, "stdout": "", "sleepMs": 5000}]);
    fx.script(script);
    let mut cfg = fx.config();
    cfg.build_timeout = Duration::from_secs(1);
    let err = deploy(&fx.docker(&cfg, 200), &fx.spec(), &no_secrets())
        .result
        .unwrap_err();
    assert!(
        err.message
            .starts_with("process timeout (1s): docker build -t netis-task-7:abc1234"),
        "{}",
        err.message
    );
    assert_eq!(err.exception, Some("IOException"));
    assert_eq!(fx.subs(), ["build"]);
}

#[test]
fn override_path_uses_create_cp_start() {
    let fx = Fixture::new();
    fx.script(healthy_script());
    let cfg = fx.config();
    let mut spec = fx.spec();
    let overrides = fx.dir.path().join("deploy-override").join("task-7");
    std::fs::create_dir_all(&overrides).unwrap();
    spec.override_dir = Some(overrides.clone());
    let run = deploy(&fx.docker(&cfg, 200), &spec, &no_secrets());
    let deployed = run.result.expect("deploy succeeds");
    assert_eq!(
        fx.subs(),
        [
            "build", "rm", "ps", "create", "cp", "start", "inspect", "update", "logs"
        ]
    );
    let calls = fx.calls();
    assert_eq!(calls[3][..2], ["create", "--name"]);
    let abs = std::path::absolute(&overrides).unwrap();
    assert_eq!(
        calls[4],
        [
            "cp".to_string(),
            format!("{}{}.", abs.to_string_lossy(), std::path::MAIN_SEPARATOR),
            "netis-task-7:/opt/netis-override/".to_string()
        ]
    );
    assert_eq!(calls[5], ["start", "netis-task-7"]);
    assert_eq!(deployed.container_id, "c0ffee123456");
    assert!(
        deployed
            .log
            .contains("\n$ docker create --name netis-task-7 -p 19000:8080"),
        "{}",
        deployed.log
    );
    assert!(
        deployed
            .log
            .contains("$ docker start netis-task-7\nnetis-task-7\n"),
        "{}",
        deployed.log
    );
}

#[test]
fn cp_failure_removes_container() {
    let fx = Fixture::new();
    let mut script = healthy_script();
    script["cp"] = json!([fail(1, "no space left on device\n")]);
    fx.script(script);
    let cfg = fx.config();
    let mut spec = fx.spec();
    spec.override_dir = Some(fx.dir.path().join("override"));
    let err = deploy(&fx.docker(&cfg, 200), &spec, &no_secrets())
        .result
        .unwrap_err();
    assert_eq!(err.message, "설정 파일 사본을 컨테이너에 넣지 못했습니다");
    assert_eq!(err.exception, None);
    assert!(
        err.log.contains("no space left on device\n\n"),
        "{}",
        err.log
    );
    assert_eq!(fx.subs(), ["build", "rm", "ps", "create", "cp", "rm"]);
    assert_eq!(fx.calls()[5], ["rm", "-f", "netis-task-7"]);
}

#[test]
fn container_exits_early_is_failure_with_logs() {
    let fx = Fixture::new();
    let mut script = healthy_script();
    script["inspect"] = json!([ok("false 137\n")]);
    script["logs"] = json!([ok("kaboom\n")]);
    fx.script(script);
    let cfg = fx.config();
    let err = deploy(&fx.docker(&cfg, -1), &fx.spec(), &no_secrets())
        .result
        .unwrap_err();
    assert_eq!(
        err.message,
        "컨테이너가 기동 직후 종료됨 (exit=137). 앱 부팅 실패 가능 — 컨테이너 로그 확인."
    );
    assert_eq!(err.exception, None);
    assert!(
        err.log.ends_with(
            "[헬스체크 실패: 컨테이너가 기동 직후 종료 (exit=137, 1초)]\n--- container logs ---\nkaboom\n\n"
        ),
        "{}",
        err.log
    );
    assert_eq!(fx.subs(), ["build", "rm", "ps", "run", "inspect", "logs"]);
}

#[test]
fn http_404_with_marker_is_app_failure_and_stops_container() {
    let fx = Fixture::new();
    let mut script = healthy_script();
    script["logs"] = json!([ok(
        "INFO boot\nSEVERE: One or more listeners failed to start\n"
    )]);
    fx.script(script);
    let cfg = fx.config();
    let err = deploy(&fx.docker(&cfg, 404), &fx.spec(), &no_secrets())
        .result
        .unwrap_err();
    assert_eq!(
        err.message,
        "앱 기동 실패 — 컨테이너는 떴지만 앱이 올라오지 않음(\"One or more listeners failed to start\"). 컨테이너 로그 확인."
    );
    assert!(
        err.log.contains(
            "[헬스체크 실패: 앱 기동 실패 (HTTP 404, 1초, 로그: \"One or more listeners failed to start\")]\n--- container logs ---\n"
        ),
        "{}",
        err.log
    );
    assert_eq!(
        fx.calls().last().unwrap(),
        &["stop", "-t", "10", "netis-task-7"]
    );
    assert_eq!(fx.count("update"), 0);
}

#[test]
fn never_ready_but_alive_is_success() {
    let fx = Fixture::new();
    fx.script(healthy_script());
    let cfg = fx.config();
    let run = deploy(&fx.docker(&cfg, -1), &fx.spec(), &no_secrets());
    let deployed = run.result.expect("liveness is enough");
    assert_eq!(fx.count("inspect"), 3);
    // one scan of the log for a failure marker, one for the startup relay
    assert_eq!(fx.count("logs"), 2);
    assert_eq!(
        fx.calls().iter().find(|c| c[0] == "logs").unwrap(),
        &["logs", "--tail", "2000", "netis-task-7"]
    );
    assert!(
        deployed.log.contains(
            "[헬스체크: 3초간 생존했으나 HTTP 응답 미확인 — liveness 기준으로 배포완료 처리(비-HTTP 앱 가능)]\n"
        ),
        "{}",
        deployed.log
    );
}

#[test]
fn never_ready_with_marker_in_log_is_app_failure() {
    let fx = Fixture::new();
    let mut script = healthy_script();
    script["logs"] = json!([ok("APPLICATION FAILED TO START\n")]);
    fx.script(script);
    let cfg = fx.config();
    let err = deploy(&fx.docker(&cfg, -1), &fx.spec(), &no_secrets())
        .result
        .unwrap_err();
    assert!(err.message.starts_with(
        "앱 기동 실패 — 컨테이너는 떴지만 앱이 올라오지 않음(\"APPLICATION FAILED TO START\")"
    ));
    assert!(
        err.log
            .contains("(HTTP 응답 없음, 3초, 로그: \"APPLICATION FAILED TO START\")"),
        "{}",
        err.log
    );
}

#[test]
fn restart_policy_failure_is_only_a_warning() {
    let fx = Fixture::new();
    let mut script = healthy_script();
    script["update"] = json!([fail(1, "nope\n")]);
    fx.script(script);
    let cfg = fx.config();
    let deployed = deploy(&fx.docker(&cfg, 200), &fx.spec(), &no_secrets())
        .result
        .unwrap();
    assert!(
        deployed
            .log
            .contains("[경고: 재시작 정책 부여 실패 (exit=1) — 데몬 재시작 시 자동 복구 안 됨]\n"),
        "{}",
        deployed.log
    );
}

fn conflict_text(port: u16) -> String {
    format!(
        "docker: Error response from daemon: Bind for 0.0.0.0:{port} failed: port is already allocated.\n"
    )
}

#[test]
fn port_conflict_retries_with_new_port_and_removes_container() {
    let fx = Fixture::new();
    let mut script = healthy_script();
    script["run"] = json!([
        fail(125, &conflict_text(19000)),
        fail(125, &conflict_text(19001)),
        ok("c0ffee123456\n")
    ]);
    fx.script(script);
    let cfg = fx.config();
    let run = deploy(&fx.docker(&cfg, 200), &fx.spec(), &no_secrets());
    let deployed = run.result.expect("third attempt works");
    assert_eq!(
        fx.subs()[..11],
        [
            "build", "rm", "ps", "run", "rm", "ps", "run", "rm", "ps", "run", "inspect"
        ]
    );
    let ports: Vec<String> = fx
        .calls()
        .iter()
        .filter(|c| c[0] == "run")
        .map(|c| c[c.iter().position(|a| a == "-p").unwrap() + 1].clone())
        .collect();
    assert_eq!(ports, ["19000:8080", "19001:8080", "19002:8080"]);
    let removes: Vec<_> = fx.calls().into_iter().filter(|c| c[0] == "rm").collect();
    assert_eq!(removes.len(), 3);
    assert!(removes.iter().all(|c| c == &["rm", "-f", "netis-task-7"]));
    assert_eq!(deployed.host_port, 19002);
    assert!(
        deployed
            .log
            .contains("[포트 충돌: 19000 사용 중 — 다른 포트로 다시 시도합니다 (1/3)]\n"),
        "{}",
        deployed.log
    );
    assert!(
        deployed
            .log
            .contains("[포트 충돌: 19001 사용 중 — 다른 포트로 다시 시도합니다 (2/3)]\n"),
        "{}",
        deployed.log
    );
}

#[test]
fn port_conflict_retry_also_covers_start_on_the_override_path() {
    let fx = Fixture::new();
    let mut script = healthy_script();
    script["start"] = json!([
        fail(1, "Error: ports are not available: exposing port\n"),
        ok("netis-task-7\n")
    ]);
    fx.script(script);
    let cfg = fx.config();
    let mut spec = fx.spec();
    spec.override_dir = Some(fx.dir.path().join("override"));
    let deployed = deploy(&fx.docker(&cfg, 200), &spec, &no_secrets())
        .result
        .expect("second attempt works");
    assert_eq!(
        fx.subs()[..11],
        [
            "build", "rm", "ps", "create", "cp", "start", "rm", "ps", "create", "cp", "start"
        ]
    );
    assert_eq!(deployed.host_port, 19001);
}

#[test]
fn port_conflict_three_times_fails_and_logs_tried_ports() {
    let fx = Fixture::new();
    let mut script = healthy_script();
    script["run"] = json!([fail(125, &conflict_text(19000))]);
    fx.script(script);
    let cfg = fx.config();
    let err = deploy(&fx.docker(&cfg, 200), &fx.spec(), &no_secrets())
        .result
        .unwrap_err();
    // the text Java gives for a failed `docker run`, with the last tried port in it
    assert!(
        err.message.starts_with(
            "process failed (125): docker run -d --name netis-task-7 -p 19002:8080 --label netis-maker.task=7 -e MODE=••• netis-task-7:abc1234\n--- output ---\n"
        ),
        "{}",
        err.message
    );
    assert_eq!(err.exception, Some("ProcessException"));
    // a generic exception: the log is dropped, only the conflict line is kept
    assert_eq!(err.log, "");
    assert_eq!(
        err.conflict_note.as_deref(),
        Some("[포트 충돌: 19000, 19001, 19002 — 3번 모두 사용 중]")
    );
    assert_eq!(fx.count("run"), 3);
    assert_eq!(fx.count("inspect"), 0);
}

#[test]
fn other_run_failure_is_not_retried() {
    let fx = Fixture::new();
    let mut script = healthy_script();
    script["run"] = json!([fail(
        125,
        "Unable to find image 'netis-task-7:abc1234' locally\n"
    )]);
    fx.script(script);
    let cfg = fx.config();
    let err = deploy(&fx.docker(&cfg, 200), &fx.spec(), &no_secrets())
        .result
        .unwrap_err();
    assert!(
        err.message
            .starts_with("process failed (125): docker run -d"),
        "{}",
        err.message
    );
    assert_eq!(err.exception, Some("ProcessException"));
    assert_eq!(fx.count("run"), 1);
    assert_eq!(fx.count("rm"), 1);
}

#[test]
fn conflict_text_on_a_zero_exit_is_not_a_conflict() {
    let fx = Fixture::new();
    let mut script = healthy_script();
    script["run"] = json!([ok(
        "WARNING: port is already allocated elsewhere\nc0ffee123456\n"
    )]);
    fx.script(script);
    let cfg = fx.config();
    assert!(
        deploy(&fx.docker(&cfg, 200), &fx.spec(), &no_secrets())
            .result
            .is_ok()
    );
    assert_eq!(fx.count("run"), 1);
}

#[test]
fn no_free_port_is_a_generic_failure() {
    let fx = Fixture::new();
    let mut script = healthy_script();
    script["ps"] = json!([ok("0.0.0.0:19000->80/tcp\n")]);
    fx.script(script);
    let mut cfg = fx.config();
    cfg.port_to = 19000;
    let err = deploy(&fx.docker(&cfg, 200), &fx.spec(), &no_secrets())
        .result
        .unwrap_err();
    assert_eq!(err.message, "사용 가능한 포트가 범위에 없음: 19000-19000");
    assert_eq!(err.exception, Some("IllegalStateException"));
    assert_eq!(fx.count("run"), 0);
}

#[test]
fn echoed_run_command_masks_env_values() {
    let fx = Fixture::new();
    fx.script(healthy_script());
    let cfg = fx.config();
    let mut spec = fx.spec();
    spec.env = vec![
        ("DB_PASSWORD".to_string(), "fake-password-123".to_string()),
        ("MODE".to_string(), "prod".to_string()),
    ];
    let run = deploy(&fx.docker(&cfg, 200), &spec, &no_secrets());
    let deployed = run.result.unwrap();
    let echo = "\n$ docker run -d --name netis-task-7 -p 19000:8080 --label netis-maker.task=7 -e DB_PASSWORD=••• -e MODE=••• netis-task-7:abc1234";
    assert!(run.sink.iter().any(|s| s == echo), "{:?}", run.sink);
    assert!(
        deployed.log.contains(&format!("{echo}\n")),
        "{}",
        deployed.log
    );
    // the real command still carries the value
    assert!(
        fx.calls()
            .iter()
            .any(|c| c.contains(&"DB_PASSWORD=fake-password-123".to_string()))
    );
    for text in run.sink.iter().chain([&deployed.log]) {
        assert!(!text.contains("fake-password-123"), "{text}");
    }
}

fn secret_masker() -> SecretMasker {
    masker_for("fake-password-123")
}

/// A masker for one secret env value, as a deploy claim builds it.
fn masker_for(secret: &str) -> SecretMasker {
    let claim: TaskClaim = serde_json::from_value(json!({
        "id": 7, "kind": "DEPLOY",
        "envVars": [{"key": "DB_PASSWORD", "value": secret, "secret": true}]
    }))
    .unwrap();
    SecretMasker::from_claim(&claim)
}

fn leaky_script() -> Value {
    let leak = "connecting with fake-password-123 ok\n";
    let mut script = healthy_script();
    script["build"] = json!([ok(leak)]);
    script["run"] = json!([ok(&format!("c0ffee123456\n{leak}"))]);
    script["logs"] = json!([ok(leak)]);
    script["update"] = json!([fail(1, leak)]);
    script
}

#[test]
fn secret_values_never_appear_in_sink_or_failure() {
    let fx = Fixture::new();
    let mut spec = fx.spec();
    spec.env = vec![("DB_PASSWORD".to_string(), "fake-password-123".to_string())];
    let cfg = fx.config();

    // success: every relayed line and the result are masked, also the container id field
    fx.script(leaky_script());
    let run = deploy(&fx.docker(&cfg, 200), &spec, &secret_masker());
    let deployed = run.result.unwrap();
    assert!(
        deployed.log.contains("connecting with ••• ok"),
        "{}",
        deployed.log
    );
    for text in run
        .sink
        .iter()
        .chain([&deployed.log, &deployed.container_id, &deployed.url])
    {
        assert!(!text.contains("fake-password-123"), "{text}");
    }

    // run failure: the output tail of the message and the log
    let mut script = leaky_script();
    script["run"] = json!([fail(1, "denied for fake-password-123\n")]);
    fx.script(script);
    let run = deploy(&fx.docker(&cfg, 200), &spec, &secret_masker());
    let err = run.result.unwrap_err();
    assert!(err.message.contains("denied for •••"), "{}", err.message);
    for text in run.sink.iter().chain([&err.message, &err.log]) {
        assert!(!text.contains("fake-password-123"), "{text}");
    }

    // build failure and early container exit (the container log is quoted in the log)
    let mut script = leaky_script();
    script["build"] = json!([fail(1, "leak fake-password-123\n")]);
    fx.script(script);
    let err = deploy(&fx.docker(&cfg, 200), &spec, &secret_masker())
        .result
        .unwrap_err();
    assert!(!err.log.contains("fake-password-123"), "{}", err.log);

    let mut script = leaky_script();
    script["inspect"] = json!([ok("false 1\n")]);
    fx.script(script);
    let err = deploy(&fx.docker(&cfg, -1), &spec, &secret_masker())
        .result
        .unwrap_err();
    assert!(!err.log.contains("fake-password-123"), "{}", err.log);
    assert!(err.log.contains("connecting with ••• ok"), "{}", err.log);
}

#[test]
fn public_mode_adds_network_and_labels_and_https_url() {
    let fx = Fixture::new();
    fx.script(healthy_script());
    let mut cfg = fx.config();
    cfg.public_access = true;
    cfg.slug_suffix = "-win".to_string();
    let deployed = deploy(&fx.docker(&cfg, 200), &fx.spec(), &no_secrets())
        .result
        .unwrap();
    let run_call = fx.calls().into_iter().find(|c| c[0] == "run").unwrap();
    let tail: Vec<&str> = run_call
        .iter()
        .skip_while(|a| *a != "--network")
        .map(String::as_str)
        .collect();
    assert_eq!(
        tail,
        [
            "--network",
            "netis-deploy",
            "--label",
            "traefik.enable=true",
            "--label",
            "traefik.http.routers.task-7-win.rule=Host(`task-7-win.apps.example.test`)",
            "--label",
            "traefik.http.services.task-7-win.loadbalancer.server.port=8080",
            "netis-task-7:abc1234",
        ]
    );
    assert_eq!(deployed.url, "https://task-7-win.apps.example.test");
    // the host port is still published
    assert_eq!(deployed.host_port, 19000);
}

#[test]
fn probe_gets_the_public_host_port_and_path() {
    let fx = Fixture::new();
    fx.script(healthy_script());
    let mut cfg = fx.config();
    cfg.readiness_path = "health".to_string();
    let seen = Arc::new(std::sync::Mutex::new(Vec::<String>::new()));
    let seen_in = seen.clone();
    let d = Docker::new(&cfg)
        .with_poll_interval(Duration::from_millis(1))
        .with_probe(Box::new(move |url| {
            seen_in.lock().unwrap().push(url.to_string());
            200
        }))
        .with_env(fx.env());
    deploy(&d, &fx.spec(), &no_secrets()).result.unwrap();
    assert_eq!(
        *seen.lock().unwrap(),
        ["http://deploy-host.example.test:19000/health"]
    );
}

#[test]
fn zero_health_seconds_skips_the_health_check() {
    let fx = Fixture::new();
    fx.script(healthy_script());
    let mut cfg = fx.config();
    cfg.healthcheck_seconds = 0;
    cfg.readiness_seconds = 0;
    let calls = Arc::new(AtomicUsize::new(0));
    let c = calls.clone();
    let d = Docker::new(&cfg)
        .with_probe(Box::new(move |_| {
            c.fetch_add(1, Ordering::SeqCst);
            200
        }))
        .with_env(fx.env());
    let deployed = deploy(&d, &fx.spec(), &no_secrets()).result.unwrap();
    assert_eq!(calls.load(Ordering::SeqCst), 0);
    assert_eq!(fx.subs(), ["build", "rm", "ps", "run", "update", "logs"]);
    assert!(!deployed.log.contains("[헬스체크"), "{}", deployed.log);
}

#[test]
fn deploy_log_is_cut_to_the_last_8000_units() {
    let fx = Fixture::new();
    let mut script = healthy_script();
    script["build"] = json!([ok(&"x".repeat(20_000))]);
    fx.script(script);
    let cfg = fx.config();
    let deployed = deploy(&fx.docker(&cfg, 200), &fx.spec(), &no_secrets())
        .result
        .unwrap();
    assert!(deployed.log.starts_with('…'));
    assert_eq!(deployed.log.encode_utf16().count(), 8001);
}

// ---- stop, status, image check -------------------------------------------------------------

#[test]
fn stop_succeeds_when_container_missing() {
    let fx = Fixture::new();
    fx.script(json!({"rm": [fail(1, "Error: No such container: netis-task-7\n")]}));
    let cfg = fx.config();
    assert_eq!(fx.docker(&cfg, 200).stop("netis-task-7"), Ok(()));
    assert_eq!(fx.calls(), [["rm", "-f", "netis-task-7"]]);
}

#[test]
fn stop_fails_only_on_timeout_or_spawn_error() {
    let fx = Fixture::new();
    fx.script(json!({"rm": [{"exit": 0, "stdout": "", "sleepMs": 5000}]}));
    let cfg = fx.config();
    let slow = fx.docker(&cfg, 200).with_timeouts(docker::Timeouts {
        rm: Duration::from_secs(1),
        ..docker::Timeouts::default()
    });
    assert_eq!(
        slow.stop("netis-task-7"),
        Err("process timeout (1s): docker rm -f netis-task-7".to_string())
    );

    let mut missing = fx.config();
    missing.docker_bin = fx.dir.path().join("no-such-docker");
    let err = fx.docker(&missing, 200).stop("netis-task-7").unwrap_err();
    assert!(!err.is_empty());
}

#[test]
fn status_follows_inspect() {
    let fx = Fixture::new();
    let cfg = fx.config();
    fx.script(json!({"inspect": [ok("true|false\n")]}));
    assert_eq!(
        fx.docker(&cfg, 200).status("netis-task-7"),
        ContainerStatus::Running
    );
    assert_eq!(
        fx.calls()[0],
        [
            "inspect",
            "-f",
            "{{.State.Running}}|{{.State.Restarting}}",
            "netis-task-7"
        ]
    );
    fx.script(json!({"inspect": [fail(1, "Error: No such object: netis-task-7\n")]}));
    assert_eq!(
        fx.docker(&cfg, 200).status("netis-task-7"),
        ContainerStatus::Stopped
    );
    fx.script(json!({"inspect": [fail(1, "Cannot connect to the Docker daemon\n")]}));
    assert_eq!(
        fx.docker(&cfg, 200).status("netis-task-7"),
        ContainerStatus::Unknown
    );
}

#[test]
fn check_image_asks_the_daemon_then_the_registry() {
    let fx = Fixture::new();
    let cfg = fx.config();

    fx.script(json!({"image": [ok("sha256:abc\n")]}));
    assert_eq!(
        fx.docker(&cfg, 200).check_image("tomcat:9.0.1"),
        ImageAvailability::Present
    );
    assert_eq!(fx.subs(), ["image"]);
    assert_eq!(
        fx.calls()[0],
        ["image", "inspect", "--format", "{{.Id}}", "tomcat:9.0.1"]
    );

    fx.script(json!({"image": [fail(1, "Error: No such image\n")], "manifest": [ok("{}")]}));
    assert_eq!(
        fx.docker(&cfg, 200).check_image("tomcat:9.0.1"),
        ImageAvailability::Present
    );
    assert_eq!(
        fx.calls().last().unwrap(),
        &["manifest", "inspect", "tomcat:9.0.1"]
    );

    fx.script(json!({
        "image": [fail(1, "")],
        "manifest": [fail(1, "no such manifest: docker.io/library/tomcat:9.0.1\n")]
    }));
    assert_eq!(
        fx.docker(&cfg, 200).check_image("tomcat:9.0.1"),
        ImageAvailability::Missing
    );

    fx.script(json!({"image": [fail(1, "")], "manifest": [fail(1, "unauthorized\n")]}));
    assert_eq!(
        fx.docker(&cfg, 200).check_image("tomcat:9.0.1"),
        ImageAvailability::Unknown
    );

    let mut missing = fx.config();
    missing.docker_bin = fx.dir.path().join("no-such-docker");
    assert_eq!(
        fx.docker(&missing, 200).check_image("tomcat:9.0.1"),
        ImageAvailability::Unknown
    );
}

#[test]
fn deploy_spec_debug_hides_env_values() {
    let fx = Fixture::new();
    let mut spec = fx.spec();
    spec.env = vec![("DB_PASSWORD".to_string(), "fake-password-123".to_string())];
    let shown = format!("{spec:?}");
    assert!(!shown.contains("fake-password-123"), "{shown}");
    assert!(shown.contains("DB_PASSWORD"), "{shown}");
    assert!(shown.contains("netis-task-7"), "{shown}");
    // the other result types carry only masked text and no env at all
    let failed = docker::DeployFailed {
        message: "m".into(),
        log: String::new(),
        conflict_note: None,
        exception: None,
    };
    assert!(!format!("{failed:?}").contains("fake-password-123"));
}

/// The secret of the suffix-scanning tests below. Every 4+ character suffix ends in `zqxv`,
/// letters that never occur in a temp path, a process id or a docker id, so a hit is always a
/// real leak (`fake-password-123` once matched a temp path of pid 12348 through `-123`).
const SECRET: &str = "fake-password-zqxv";

fn suffix_test_masker() -> SecretMasker {
    masker_for(SECRET)
}

/// No suffix (4+ chars) of the secret is left in `text`: a half-masked secret at a cut.
fn assert_no_secret_part(text: &str, what: &str) {
    for i in 0..=SECRET.len() - 4 {
        assert!(
            !text.contains(&SECRET[i..]),
            "{what}: leaked {:?} in {}",
            &SECRET[i..],
            text.chars().take(300).collect::<String>()
        );
    }
}

fn assert_failure_clean(sink: &[String], err: &docker::DeployFailed) {
    for line in sink {
        assert_no_secret_part(line, "sink");
    }
    assert_no_secret_part(&err.message, "message");
    assert_no_secret_part(&err.log, "log");
    if let Some(n) = &err.conflict_note {
        assert_no_secret_part(n, "conflict_note");
    }
    assert_no_secret_part(&err.reason(), "reason");
}

/// Text that ends `cut - inside` units after the start of the secret, so a cut keeping the last
/// `cut` units starts `inside` units before the secret's end... i.e. inside the secret.
fn leak_straddling(cut: usize, inside: usize) -> String {
    let after = cut - inside;
    format!("{SECRET}{}\n", "y".repeat(after - 1))
}

#[test]
fn secret_at_the_cut_boundary_is_masked_before_cutting() {
    let fx = Fixture::new();
    let mut spec = fx.spec();
    spec.env = vec![("DB_PASSWORD".to_string(), SECRET.to_string())];
    let cfg = fx.config();

    // run failure: the output tail of the ProcessException message is cut at 2000 units
    let mut script = healthy_script();
    script["run"] = json!([fail(1, &leak_straddling(2000, 5))]);
    fx.script(script);
    let run = deploy(&fx.docker(&cfg, 200), &spec, &suffix_test_masker());
    let err = run.result.unwrap_err();
    assert!(err.message.contains("--- output ---\n"), "{}", err.message);
    assert_failure_clean(&run.sink, &err);

    // early exit: the container log is cut at 4000 units
    let mut script = healthy_script();
    script["inspect"] = json!([ok("false 1\n")]);
    script["logs"] = json!([ok(&leak_straddling(4000, 5))]);
    fx.script(script);
    let run = deploy(&fx.docker(&cfg, -1), &spec, &suffix_test_masker());
    let err = run.result.unwrap_err();
    assert!(
        run.sink
            .iter()
            .any(|s| s.contains("--- container logs ---")),
        "early-exit log reached the sink"
    );
    assert_failure_clean(&run.sink, &err);

    // startup relay after a healthy deploy: the log is cut at 4000 units
    let mut script = healthy_script();
    script["logs"] = json!([ok(&leak_straddling(4000, 5))]);
    fx.script(script);
    let run = deploy(&fx.docker(&cfg, 200), &spec, &suffix_test_masker());
    let deployed = run.result.clone().unwrap();
    for line in run.sink.iter().chain([&deployed.log]) {
        assert_no_secret_part(line, "relay");
    }
    assert!(
        run.sink
            .iter()
            .any(|s| s.contains("--- container logs ---"))
    );

    // app startup failure (404 + marker): the log is cut at 4000 units
    let mut script = healthy_script();
    script["logs"] = json!([ok(&format!(
        "SEVERE: One or more listeners failed to start\n{}",
        leak_straddling(4000, 5)
    ))]);
    fx.script(script);
    let run = deploy(&fx.docker(&cfg, 404), &spec, &suffix_test_masker());
    let err = run.result.unwrap_err();
    assert!(err.message.starts_with("앱 기동 실패"), "{}", err.message);
    assert!(
        run.sink
            .iter()
            .any(|s| s.contains("--- container logs ---")),
        "startup-failure log reached the sink"
    );
    assert_failure_clean(&run.sink, &err);
}

#[test]
fn secret_never_appears_in_cp_conflict_and_timeout_failures() {
    let fx = Fixture::new();
    let mut spec = fx.spec();
    spec.env = vec![("DB_PASSWORD".to_string(), SECRET.to_string())];
    spec.build_args = vec![("TOKEN".to_string(), SECRET.to_string())];
    let cfg = fx.config();
    let leak = format!("leak {SECRET} here\n");

    // cp failure output (the override path)
    let mut script = healthy_script();
    script["cp"] = json!([fail(1, &leak)]);
    fx.script(script);
    let mut with_override = spec.clone();
    with_override.override_dir = Some(fx.dir.path().join("override"));
    let run = deploy(&fx.docker(&cfg, 200), &with_override, &suffix_test_masker());
    let err = run.result.unwrap_err();
    assert_eq!(err.message, "설정 파일 사본을 컨테이너에 넣지 못했습니다");
    assert!(err.log.contains("leak ••• here"), "{}", err.log);
    assert_failure_clean(&run.sink, &err);

    // 3x port conflict: message, note and sink
    let mut script = healthy_script();
    script["run"] = json!([fail(125, &format!("{leak}{}", conflict_text(19000)))]);
    fx.script(script);
    let run = deploy(&fx.docker(&cfg, 200), &spec, &suffix_test_masker());
    let err = run.result.unwrap_err();
    assert!(err.conflict_note.is_some());
    assert!(err.message.contains("leak ••• here"), "{}", err.message);
    assert_failure_clean(&run.sink, &err);

    // 404 + marker: the log relay and the message
    let mut script = healthy_script();
    script["logs"] = json!([ok(&format!(
        "SEVERE: One or more listeners failed to start\n{leak}"
    ))]);
    fx.script(script);
    let run = deploy(&fx.docker(&cfg, 404), &spec, &suffix_test_masker());
    let err = run.result.unwrap_err();
    assert!(run.sink.iter().any(|s| s.contains("leak ••• here")));
    assert_failure_clean(&run.sink, &err);

    // build timeout (the build args carry the secret)
    let mut script = healthy_script();
    script["build"] = json!([{"exit": 0, "stdout": "", "sleepMs": 5000}]);
    fx.script(script);
    let mut short = fx.config();
    short.build_timeout = Duration::from_secs(1);
    let run = deploy(&fx.docker(&short, 200), &spec, &suffix_test_masker());
    let err = run.result.unwrap_err();
    assert!(
        err.message.starts_with("process timeout (1s)"),
        "{}",
        err.message
    );
    assert_failure_clean(&run.sink, &err);

    // run timeout (the env carries the secret)
    let mut script = healthy_script();
    script["run"] = json!([{"exit": 0, "stdout": "", "sleepMs": 5000}]);
    fx.script(script);
    let slow = fx.docker(&cfg, 200).with_timeouts(docker::Timeouts {
        run: Duration::from_secs(1),
        ..docker::Timeouts::default()
    });
    let run = deploy(&slow, &spec, &suffix_test_masker());
    let err = run.result.unwrap_err();
    assert!(
        err.message.starts_with("process timeout (1s)"),
        "{}",
        err.message
    );
    assert_failure_clean(&run.sink, &err);
}
