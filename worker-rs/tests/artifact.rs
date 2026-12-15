//! Close artifact step: the Java picking cases replayed, and `artifact::publish` against
//! `fake-docker` and an in-process fake API (127.0.0.1, OS-assigned port, never the real API).
#![cfg(feature = "test-bins")]

mod common;

use common::TempDir;
use common::deploy::fake_deploy_config;
use netis_worker_rs::api::{ApiClient, ApiError};
use netis_worker_rs::artifact::{self, DockerOut, DockerRun};
use netis_worker_rs::config::{CloseConfig, ClosePatchConfig};
use netis_worker_rs::contract::has_close_text;
use netis_worker_rs::docker::Docker;
use netis_worker_rs::dto::TaskClaim;
use regex::Regex;
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::io::Read;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::JoinHandle;
use std::time::Duration;

const BUNDLE: &str = "/opt/netis-artifact/widgets-bundle.zip";
const FILE_NAME: &str = "widgets-task-9000001-0123456.zip";
const CONTAINER: &str = "netis-artifact-9000001";

fn claim() -> TaskClaim {
    serde_json::from_str(include_str!("../contract/claim-close.json")).expect("golden claim")
}

fn sha_hex(bytes: &[u8]) -> String {
    let mut h = Sha256::new();
    h.update(bytes);
    h.finalize().iter().map(|b| format!("{b:02x}")).collect()
}

// ---- replay of artifact-pick.json ------------------------------------------------------------

fn strings(v: &Value) -> Vec<String> {
    v.as_array()
        .expect("array")
        .iter()
        .map(|s| s.as_str().expect("string").to_string())
        .collect()
}

/// Scripted docker: the 1st call answers the bundle probe, the 2nd the search probe (or the
/// inspect probe); every call and its time limit is recorded.
fn scripted<'a>(
    probes: Vec<Option<&'a Value>>,
    calls: &'a Mutex<Vec<Vec<String>>>,
) -> impl FnMut(&[String], Duration) -> Result<DockerOut, String> + 'a {
    let mut next = 0;
    move |args: &[String], timeout: Duration| {
        assert_eq!(timeout, Duration::from_secs(120), "short docker time limit");
        calls.lock().unwrap().push(args.to_vec());
        let probe = probes
            .get(next)
            .copied()
            .flatten()
            .unwrap_or_else(|| panic!("unexpected docker call {args:?}"));
        next += 1;
        Ok(DockerOut {
            exit_code: probe["exit"].as_i64().unwrap() as i32,
            output: probe["stdout"].as_str().unwrap_or("").to_string(),
        })
    }
}

#[test]
fn artifact_pick_cases() {
    let cases: Vec<Value> =
        serde_json::from_str(include_str!("../contract/cases/artifact-pick.json")).unwrap();
    let mut counts = std::collections::BTreeMap::<String, usize>::new();
    for case in &cases {
        let name = case["name"].as_str().unwrap();
        let input = &case["input"];
        let expected = &case["expected"];
        let function = input["fn"].as_str().unwrap().to_string();
        *counts.entry(function.clone()).or_default() += 1;
        let task: Option<TaskClaim> = input
            .get("task")
            .filter(|t| !t.is_null())
            .map(|t| serde_json::from_value(t.clone()).unwrap_or_else(|e| panic!("{name}: {e}")));
        match function.as_str() {
            "bundleFiles" => {
                let got = artifact::bundle_files(input["stdout"].as_str().unwrap_or(""));
                assert_eq!(got, strings(expected), "{name}");
            }
            "candidates" => {
                let got = artifact::candidates(input["stdout"].as_str().unwrap_or(""));
                assert_eq!(got, strings(expected), "{name}");
            }
            "bundleAbsent" => {
                let got = artifact::bundle_absent(input["stdout"].as_str().unwrap_or(""));
                assert_eq!(got, expected.as_bool().unwrap(), "{name}");
            }
            "fileName" => {
                let got = artifact::file_name(&task.unwrap(), input["path"].as_str().unwrap());
                assert_eq!(got, expected.as_str().unwrap(), "{name}");
            }
            "inspect" => {
                let calls = Mutex::new(Vec::new());
                let mut run = scripted(vec![Some(&input["probe"])], &calls);
                let run: &mut DockerRun = &mut run;
                let got = artifact::inspect_image(input["image"].as_str().unwrap(), run);
                match expected.get("error") {
                    Some(e) => assert_eq!(got.unwrap_err(), e.as_str().unwrap(), "{name}"),
                    None => assert_eq!(got, Ok(()), "{name}"),
                }
                let want: Vec<Vec<String>> = expected["dockerCalls"]
                    .as_array()
                    .unwrap()
                    .iter()
                    .map(strings)
                    .collect();
                assert_eq!(*calls.lock().unwrap(), want, "{name}: docker calls");
            }
            "resolvePath" => {
                let calls = Mutex::new(Vec::new());
                let probes = vec![
                    Some(&input["bundleProbe"]).filter(|p| !p.is_null()),
                    Some(&input["searchProbe"]).filter(|p| !p.is_null()),
                ];
                let mut run = scripted(probes, &calls);
                let run: &mut DockerRun = &mut run;
                // Java ArtifactProperties: trimmed, blanks dropped, defaults when none are left.
                let mut dirs: Vec<String> = input["searchDirs"]
                    .as_array()
                    .map(|a| {
                        a.iter()
                            .map(|d| d.as_str().unwrap().trim().to_string())
                            .filter(|d| !d.is_empty())
                            .collect()
                    })
                    .unwrap_or_default();
                if dirs.is_empty() {
                    dirs = vec!["/usr/local/tomcat/webapps".into(), "/app".into()];
                }
                let got = artifact::resolve_path(
                    &task.unwrap(),
                    input["image"].as_str().unwrap(),
                    &dirs,
                    run,
                );
                match expected.get("error") {
                    Some(e) => assert_eq!(got.unwrap_err(), e.as_str().unwrap(), "{name}"),
                    None => assert_eq!(got.unwrap(), expected["path"].as_str().unwrap(), "{name}"),
                }
                let want: Vec<Vec<String>> = expected["dockerCalls"]
                    .as_array()
                    .unwrap()
                    .iter()
                    .map(strings)
                    .collect();
                assert_eq!(*calls.lock().unwrap(), want, "{name}: docker calls");
            }
            other => panic!("{name}: unknown fn {other}"),
        }
    }
    assert_eq!(cases.len(), 91, "every case replayed");
    let want: Vec<(&str, usize)> = vec![
        ("bundleAbsent", 8),
        ("bundleFiles", 8),
        ("candidates", 8),
        ("fileName", 17),
        ("inspect", 11),
        ("resolvePath", 39),
    ];
    let got: Vec<(&str, usize)> = counts.iter().map(|(k, v)| (k.as_str(), *v)).collect();
    assert_eq!(got, want);
}

// ---- hashing ---------------------------------------------------------------------------------

struct PatternReader {
    left: u64,
    pos: u64,
    reads: usize,
    max_buf: usize,
}

impl Read for PatternReader {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        self.reads += 1;
        self.max_buf = self.max_buf.max(buf.len());
        let n = (self.left as usize).min(buf.len());
        for b in &mut buf[..n] {
            *b = ((self.pos ^ (self.pos >> 8)) & 0xff) as u8;
            self.pos += 1;
        }
        self.left -= n as u64;
        Ok(n)
    }
}

#[test]
fn sha256_is_computed_in_buffers() {
    assert_eq!(
        artifact::sha256_hex(&mut &b"abc"[..]).unwrap(),
        "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    );
    let mut reader = PatternReader {
        left: 64 * 1024 * 1024,
        pos: 0,
        reads: 0,
        max_buf: 0,
    };
    artifact::sha256_hex(&mut reader).unwrap();
    assert!(reader.max_buf <= 1024 * 1024, "buffer {}", reader.max_buf);
    assert!(reader.reads >= 64, "reads {}", reader.reads);
}

// ---- fake API --------------------------------------------------------------------------------

#[derive(Debug, Clone, Default)]
struct Seen {
    method: String,
    url: String,
    headers: Vec<(String, String)>,
    body_len: u64,
    sha: String,
    /// Kept only up to 1 MiB.
    body: Vec<u8>,
    reads: usize,
    max_read: usize,
    chunked: bool,
}

impl Seen {
    fn header(&self, name: &str) -> Option<&str> {
        self.headers
            .iter()
            .find(|(k, _)| k.eq_ignore_ascii_case(name))
            .map(|(_, v)| v.as_str())
    }
}

struct ApiServer {
    base_url: String,
    seen: Arc<Mutex<Vec<Seen>>>,
    stop: Arc<AtomicBool>,
    thread: Option<JoinHandle<()>>,
}

impl ApiServer {
    /// `get`: answer of the lookup; `put`: answer of the upload, delayed by `put_delay`.
    fn start(get: (u16, String), put: (u16, String), put_delay: Duration) -> ApiServer {
        let server = tiny_http::Server::http("127.0.0.1:0").expect("bind fake server");
        let port = server.server_addr().to_ip().expect("ip addr").port();
        let seen = Arc::new(Mutex::new(Vec::new()));
        let stop = Arc::new(AtomicBool::new(false));
        let (seen2, stop2) = (seen.clone(), stop.clone());
        let thread = std::thread::spawn(move || {
            while !stop2.load(Ordering::Relaxed) {
                let Ok(Some(mut req)) = server.recv_timeout(Duration::from_millis(20)) else {
                    continue;
                };
                let mut entry = Seen {
                    method: req.method().to_string(),
                    url: req.url().to_string(),
                    headers: req
                        .headers()
                        .iter()
                        .map(|h| (h.field.to_string(), h.value.to_string()))
                        .collect(),
                    chunked: req.body_length().is_none(),
                    ..Seen::default()
                };
                let mut hasher = Sha256::new();
                let mut buf = vec![0u8; 64 * 1024];
                let reader = req.as_reader();
                loop {
                    let n = reader.read(&mut buf).unwrap_or(0);
                    if n == 0 {
                        break;
                    }
                    entry.reads += 1;
                    entry.max_read = entry.max_read.max(n);
                    entry.body_len += n as u64;
                    hasher.update(&buf[..n]);
                    if entry.body.len() < 1024 * 1024 {
                        entry.body.extend_from_slice(&buf[..n]);
                    }
                }
                entry.sha = hasher
                    .finalize()
                    .iter()
                    .map(|b| format!("{b:02x}"))
                    .collect();
                let is_put = entry.method == "PUT";
                seen2.lock().unwrap().push(entry);
                let (status, body) = if is_put {
                    std::thread::sleep(put_delay);
                    put.clone()
                } else {
                    get.clone()
                };
                let resp = tiny_http::Response::from_string(body)
                    .with_status_code(status)
                    .with_header(
                        tiny_http::Header::from_bytes("Content-Type", "application/json").unwrap(),
                    );
                let _ = req.respond(resp);
            }
        });
        ApiServer {
            base_url: format!("http://127.0.0.1:{port}"),
            seen,
            stop,
            thread: Some(thread),
        }
    }

    fn client(&self) -> ApiClient {
        ApiClient::new(
            &self.base_url,
            "secret-key-123",
            "w-1",
            &["CLOSE".to_string()],
        )
    }

    fn seen(&self) -> Vec<Seen> {
        self.seen.lock().unwrap().clone()
    }
}

impl Drop for ApiServer {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Relaxed);
        if let Some(t) = self.thread.take() {
            let _ = t.join();
        }
    }
}

fn info_json(name: &str, size: u64, sha: &str) -> String {
    json!({"name": name, "sizeBytes": size, "sha256": sha}).to_string()
}

fn not_found() -> (u16, String) {
    (404, String::new())
}

// ---- fake docker environment -----------------------------------------------------------------

struct Env {
    root: TempDir,
    record: PathBuf,
}

impl Env {
    fn new() -> Env {
        let root = TempDir::new("artifact");
        let record = root.path().join("docker.jsonl");
        Env { root, record }
    }

    fn docker(&self, script: Value) -> Docker {
        Docker::new(&fake_deploy_config(self.root.path())).with_env(vec![
            ("FAKE_DOCKER_SCRIPT".into(), script.to_string()),
            (
                "FAKE_DOCKER_RECORD".into(),
                self.record.to_string_lossy().into_owned(),
            ),
        ])
    }

    fn work_dir(&self) -> PathBuf {
        self.root.path().join("close").join("task-9000001")
    }

    /// Every docker call so far, arguments only.
    fn calls(&self) -> Vec<Vec<String>> {
        std::fs::read_to_string(&self.record)
            .unwrap_or_default()
            .lines()
            .map(|l| {
                let v: Value = serde_json::from_str(l).unwrap();
                strings(&v["args"])
            })
            .collect()
    }
}

fn cfg(copy: Duration, upload: Duration) -> CloseConfig {
    CloseConfig {
        vault_dir: None,
        note_folder: "HamonSoft/netisMaker".into(),
        merge_method: "merge".into(),
        note_model: "sonnet".into(),
        note_timeout: Duration::from_secs(60),
        artifact_search_dirs: vec!["/usr/local/tomcat/webapps".into(), "/app".into()],
        artifact_copy_timeout: copy,
        artifact_upload_timeout: upload,
        gitlab_token: None,
        github_pat: None,
        test_only_project: None,
        branch_prefix: "netismaker/".into(),
        patch: ClosePatchConfig::default(),
    }
}

fn default_cfg() -> CloseConfig {
    cfg(Duration::from_secs(60), Duration::from_secs(60))
}

fn bundle_probe() -> Value {
    json!([{"exit": 0, "stdout": format!("{BUNDLE}\n")}])
}

fn args(list: &[&str]) -> Vec<String> {
    list.iter().map(|s| s.to_string()).collect()
}

fn local_path(env: &Env) -> String {
    env.work_dir()
        .join("artifact")
        .join(FILE_NAME)
        .to_string_lossy()
        .into_owned()
}

// ---- publish ---------------------------------------------------------------------------------

#[test]
fn publish_uploads_and_reports_info() {
    let env = Env::new();
    let content = "delivery bytes \u{1F600} 12345";
    let sha = sha_hex(content.as_bytes());
    let server = ApiServer::start(
        not_found(),
        (200, info_json(FILE_NAME, content.len() as u64, &sha)),
        Duration::ZERO,
    );
    let docker = env.docker(json!({"run": bundle_probe(), "cp": [{"cpText": content}]}));
    let got = artifact::publish(
        &claim(),
        &docker,
        &server.client(),
        &default_cfg(),
        &env.work_dir(),
    )
    .expect("published");
    assert!(!got.reused);
    assert_eq!(got.info.name, FILE_NAME);
    assert_eq!(got.info.size_bytes, content.len() as u64);
    assert_eq!(got.info.sha256, sha);

    let local = local_path(&env);
    assert_eq!(
        env.calls(),
        vec![
            args(&[
                "image",
                "inspect",
                "--format",
                "{{.Id}}",
                "netis-task-9000001:0123456"
            ]),
            args(&[
                "run",
                "--rm",
                "--entrypoint",
                "find",
                "netis-task-9000001:0123456",
                "/opt/netis-artifact",
                "-mindepth",
                "1",
                "-maxdepth",
                "1",
                "-type",
                "f"
            ]),
            args(&["rm", "-f", CONTAINER]),
            args(&[
                "create",
                "--name",
                CONTAINER,
                "--entrypoint",
                "true",
                "netis-task-9000001:0123456"
            ]),
            args(&["cp", &format!("{CONTAINER}:{BUNDLE}"), &local]),
            args(&["rm", "-f", CONTAINER]),
        ]
    );

    let seen = server.seen();
    assert_eq!(seen.len(), 2);
    assert_eq!(seen[0].method, "GET");
    let put = &seen[1];
    assert_eq!(put.method, "PUT");
    assert_eq!(
        put.url,
        format!(
            "/worker/tasks/9000001/artifact?workerId=w-1&name={FILE_NAME}&source=netis-task-9000001%3A0123456%3A%2Fopt%2Fnetis-artifact%2Fwidgets-bundle.zip"
        )
    );
    assert_eq!(put.header("X-Artifact-Sha256"), Some(sha.as_str()));
    assert_eq!(put.header("Content-Type"), Some("application/octet-stream"));
    assert_eq!(put.body, content.as_bytes());
    // temporary file and folder are gone
    assert!(!env.work_dir().exists());
}

#[test]
fn publish_reuses_stored() {
    let env = Env::new();
    // Java reuse rule: anything stored is returned as it is, even another name or hash.
    let server = ApiServer::start(
        (200, info_json("older-name.zip", 7, "ab")),
        (500, String::new()),
        Duration::ZERO,
    );
    let docker = env.docker(json!({}));
    let got = artifact::publish(
        &claim(),
        &docker,
        &server.client(),
        &default_cfg(),
        &env.work_dir(),
    )
    .expect("reused");
    assert!(got.reused);
    assert_eq!(got.info.name, "older-name.zip");
    assert!(env.calls().is_empty(), "no docker call: {:?}", env.calls());
    assert_eq!(server.seen().len(), 1, "lookup only, no upload");
}

#[test]
fn publish_cleans_up_when_cp_fails() {
    let env = Env::new();
    let server = ApiServer::start(not_found(), (200, "{}".into()), Duration::ZERO);
    let docker = env.docker(json!({
        "run": bundle_probe(),
        "cp": [{"exit": 1, "stdout": "Error: no such path glpat-FAKEFAKEFAKEFAKEFAKE"}]
    }));
    // a file of the note step must keep the task folder
    std::fs::create_dir_all(env.work_dir()).unwrap();
    std::fs::write(env.work_dir().join("note.md"), "keep").unwrap();
    let err = artifact::publish(
        &claim(),
        &docker,
        &server.client(),
        &default_cfg(),
        &env.work_dir(),
    )
    .unwrap_err();
    assert_eq!(
        err,
        format!("산출물: 이미지에서 꺼내기 실패({BUNDLE}): Error: no such path ***")
    );
    let calls = env.calls();
    assert_eq!(calls.last().unwrap(), &args(&["rm", "-f", CONTAINER]));
    assert_eq!(calls.iter().filter(|c| c[0] == "rm").count(), 2);
    assert!(!env.work_dir().join("artifact").exists());
    assert!(env.work_dir().join("note.md").exists());
    assert_eq!(server.seen().len(), 1, "no upload");
}

#[test]
fn publish_cleans_up_when_cp_makes_no_file() {
    let env = Env::new();
    let server = ApiServer::start(not_found(), (200, "{}".into()), Duration::ZERO);
    let docker = env.docker(json!({"run": bundle_probe()}));
    let err = artifact::publish(
        &claim(),
        &docker,
        &server.client(),
        &default_cfg(),
        &env.work_dir(),
    )
    .unwrap_err();
    assert_eq!(err, format!("산출물: 이미지에서 꺼내기 실패({BUNDLE}): "));
    assert!(!env.work_dir().exists());
}

#[test]
fn publish_cleans_up_when_create_fails() {
    let env = Env::new();
    let server = ApiServer::start(not_found(), (200, "{}".into()), Duration::ZERO);
    let docker = env.docker(json!({
        "run": bundle_probe(),
        "create": [{"exit": 1, "stdout": "  denied\n"}]
    }));
    let err = artifact::publish(
        &claim(),
        &docker,
        &server.client(),
        &default_cfg(),
        &env.work_dir(),
    )
    .unwrap_err();
    assert_eq!(err, "산출물: 임시 컨테이너 생성 실패: denied");
    assert_eq!(env.calls().last().unwrap(), &args(&["rm", "-f", CONTAINER]));
    assert!(!env.work_dir().exists());
}

#[test]
fn publish_cleans_up_when_upload_is_rejected() {
    let env = Env::new();
    let body = format!("too big glpat-FAKEFAKEFAKEFAKEFAKE {}", "x".repeat(400));
    let server = ApiServer::start(not_found(), (413, body), Duration::ZERO);
    let docker = env.docker(json!({"run": bundle_probe(), "cp": [{"cpText": "bytes"}]}));
    let err = artifact::publish(
        &claim(),
        &docker,
        &server.client(),
        &default_cfg(),
        &env.work_dir(),
    )
    .unwrap_err();
    let prefix = "산출물: 업로드 실패 — 서버 응답 413: too big ***";
    assert!(err.starts_with(prefix), "{err}");
    // 300 units of the masked body, nothing more
    let reason_body = err
        .strip_prefix("산출물: 업로드 실패 — 서버 응답 413: ")
        .unwrap();
    assert_eq!(reason_body.encode_utf16().count(), 300);
    assert!(!err.contains("glpat"));
    assert_eq!(env.calls().last().unwrap(), &args(&["rm", "-f", CONTAINER]));
    assert!(!env.work_dir().exists());
}

#[test]
fn lookup_failure_is_masked_and_cut() {
    let env = Env::new();
    let body = format!("{} ghp_{}", "y".repeat(280), "A".repeat(30));
    let server = ApiServer::start((500, body), (200, "{}".into()), Duration::ZERO);
    let docker = env.docker(json!({}));
    let err = artifact::publish(
        &claim(),
        &docker,
        &server.client(),
        &default_cfg(),
        &env.work_dir(),
    )
    .unwrap_err();
    let rest = err
        .strip_prefix("산출물: 보관 여부 조회 실패: ")
        .expect("prefix");
    assert!(rest.encode_utf16().count() <= 300);
    assert!(!rest.contains("ghp_"), "{rest}");
    assert!(env.calls().is_empty());
}

#[test]
fn missing_image_stops_before_any_copy() {
    let env = Env::new();
    let server = ApiServer::start(not_found(), (200, "{}".into()), Duration::ZERO);
    let docker = env.docker(json!({"image": [{"exit": 1, "stdout": "Error: No such image: x"}]}));
    let err = artifact::publish(
        &claim(),
        &docker,
        &server.client(),
        &default_cfg(),
        &env.work_dir(),
    )
    .unwrap_err();
    assert_eq!(
        err,
        "산출물: 이미지 없음(netis-task-9000001:0123456) — 재시도하거나 '산출물 없이 마무리'"
    );
    assert_eq!(env.calls().len(), 1);
}

#[test]
fn catalog_path_and_blank_sha_names() {
    // blank head_sha: tag "" like Java `substring(0, 0)`; no head_sha: latest
    let mut task = claim();
    task.close_artifact = Some(netis_worker_rs::dto::CloseArtifactSpec {
        path: Some(" /app/build/a.war ".into()),
    });
    task.head_sha = None;
    assert_eq!(artifact::image_name(&task), "netis-task-9000001:latest");
    assert_eq!(
        artifact::file_name(&task, "/app/build/a.war"),
        "widgets-task-9000001-latest.war"
    );
    task.head_sha = Some(String::new());
    assert_eq!(artifact::image_name(&task), "netis-task-9000001:");
    assert_eq!(
        artifact::file_name(&task, "/app/build/a.war"),
        "widgets-task-9000001-.war"
    );
}

// ---- limits and streaming --------------------------------------------------------------------

#[test]
fn copy_timeout_is_reported_and_container_removed() {
    let env = Env::new();
    let server = ApiServer::start(not_found(), (200, "{}".into()), Duration::ZERO);
    let docker = env.docker(json!({"run": bundle_probe(), "cp": [{"sleepMs": 8000}]}));
    let err = artifact::publish(
        &claim(),
        &docker,
        &server.client(),
        &cfg(Duration::from_secs(1), Duration::from_secs(60)),
        &env.work_dir(),
    )
    .unwrap_err();
    let local = local_path(&env);
    assert_eq!(
        err,
        format!(
            "산출물: docker cp 실패: process timeout (1s): docker cp {CONTAINER}:{BUNDLE} {local}"
        )
    );
    assert_eq!(env.calls().last().unwrap(), &args(&["rm", "-f", CONTAINER]));
    assert!(!env.work_dir().exists());
}

#[test]
fn upload_timeout_text() {
    let env = Env::new();
    let server = ApiServer::start(not_found(), (200, "{}".into()), Duration::from_secs(4));
    let docker = env.docker(json!({"run": bundle_probe(), "cp": [{"cpText": "bytes"}]}));
    let err = artifact::publish(
        &claim(),
        &docker,
        &server.client(),
        &cfg(Duration::from_secs(60), Duration::from_secs(1)),
        &env.work_dir(),
    )
    .unwrap_err();
    assert_eq!(err, "산출물: 업로드 실패 — 시간 초과(1초)");
    assert!(!env.work_dir().exists());
}

#[test]
fn upload_failure_texts() {
    let t = Duration::from_secs(600);
    assert_eq!(
        artifact::upload_failure(&ApiError::Transport("timeout: connect".into()), t),
        "API 서버 연결 시간 초과"
    );
    assert_eq!(
        artifact::upload_failure(&ApiError::Transport("timeout: global".into()), t),
        "시간 초과(600초)"
    );
    assert_eq!(
        artifact::upload_failure(&ApiError::Transport("io: broken pipe".into()), t),
        "io: broken pipe"
    );
    assert_eq!(
        artifact::upload_failure(
            &ApiError::Server {
                status: 502,
                body: "http://u:pw@h/x".into()
            },
            t
        ),
        "서버 응답 502: http://***@h/x"
    );
}

/// Java `ArtifactPublisher.detail` strips the whole `서버 응답 <status>: <body>` text, so an empty
/// or blank body leaves no trailing space and a body's trailing line break goes.
#[test]
fn upload_failure_is_stripped_like_java() {
    let t = Duration::from_secs(600);
    for (body, want) in [
        ("", "서버 응답 413:"),
        ("  \r\n", "서버 응답 413:"),
        ("too big \n", "서버 응답 413: too big"),
    ] {
        let got = artifact::upload_failure(
            &ApiError::Client {
                status: 413,
                body: body.into(),
            },
            t,
        );
        assert_eq!(got, want, "{body:?}");
    }
}

#[test]
fn publish_streams_large_file() {
    let env = Env::new();
    const SIZE: u64 = 64 * 1024 * 1024;
    let expected = artifact::sha256_hex(&mut PatternReader {
        left: SIZE,
        pos: 0,
        reads: 0,
        max_buf: 0,
    })
    .unwrap();
    let server = ApiServer::start(
        not_found(),
        (200, info_json(FILE_NAME, SIZE, &expected)),
        Duration::ZERO,
    );
    let docker = env.docker(json!({"run": bundle_probe(), "cp": [{"cpBytes": SIZE}]}));
    let got = artifact::publish(
        &claim(),
        &docker,
        &server.client(),
        &default_cfg(),
        &env.work_dir(),
    )
    .expect("published");
    assert_eq!(got.info.size_bytes, SIZE);

    let put = server
        .seen()
        .into_iter()
        .find(|s| s.method == "PUT")
        .unwrap();
    assert_eq!(put.body_len, SIZE);
    assert_eq!(put.sha, expected, "bytes the server got");
    assert_eq!(put.header("X-Artifact-Sha256"), Some(expected.as_str()));
    // streamed: chunked body, received in many pieces, none of them the whole file
    assert!(
        put.chunked,
        "body is sent chunked, not as one Content-Length block"
    );
    assert!(put.reads > 100, "pieces: {}", put.reads);
    assert!(put.max_read <= 64 * 1024);
    assert!(!env.work_dir().exists());
}

// ---- carry rule ------------------------------------------------------------------------------

/// Every fixed literal of `src/artifact.rs` that goes through `close_text(...)` is a contract
/// text; the only Korean literals outside it are log lines.
#[test]
fn every_fixed_literal_is_a_contract_text() {
    let path = Path::new(env!("CARGO_MANIFEST_DIR")).join("src/artifact.rs");
    let src = std::fs::read_to_string(path).unwrap();
    let call = Regex::new(r#"close_text\(\s*"((?:[^"\\]|\\.)*)"\s*,?\s*\)"#).unwrap();
    let mut seen = 0;
    let mut missing = Vec::new();
    for cap in call.captures_iter(&src) {
        seen += 1;
        if !has_close_text(&cap[1]) {
            missing.push(cap[1].to_string());
        }
    }
    assert!(seen >= 20, "only {seen} close_text literals found");
    assert!(missing.is_empty(), "not in close-texts.json: {missing:?}");
    let wrapped: Vec<String> = call.captures_iter(&src).map(|c| c[1].to_string()).collect();
    // any Korean literal that is not behind close_text must be the one known exception
    let korean = Regex::new(r#""[^"\n]*[\u{AC00}-\u{D7A3}][^"\n]*""#).unwrap();
    let outside: Vec<&str> = korean
        .find_iter(&src)
        .map(|m| m.as_str())
        .filter(|lit| !wrapped.contains(&lit.trim_matches('"').to_string()))
        .filter(|lit| !lit.trim_matches('"').is_empty())
        .collect();
    for lit in &outside {
        // lines of code comments never reach here (the pattern needs quotes); strings in
        // log lines are the only others
        assert!(
            lit.contains("산출물 작업 폴더 정리 실패") || lit.contains("임시 컨테이너 정리 실패"),
            "Korean literal outside close_text: {lit}"
        );
    }
}
