//! HTTP client for the worker API (`/worker/*`), ported from `WorkerHttpClient.java`.
//!
//! HTTP status codes are classified here (4xx / 5xx) rather than turned into transport errors.
//! No error value or log line ever contains the API key.

use crate::dto::{
    ActiveTask, ArtifactInfo, CloseProgressRequest, DeployLogChunk, Heartbeat, PatchInfo,
    ResultRequest, RuntimeStatus, StartupRequest, TaskClaim, UsageBatch, UsageBatchReply,
};
use crate::log;
use crate::mask::{mask, mask_note};
use std::fmt;
use std::io::Read;
use std::sync::Mutex;
use std::time::Duration;

const CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
const REQUEST_TIMEOUT: Duration = Duration::from_secs(60);
/// Largest response body read (claims carry a description and attachments' text paths only).
const MAX_BODY_BYTES: u64 = 16 * 1024 * 1024;
/// Error bodies are kept short; they end up in logs and dead-letter reasons.
const MAX_ERROR_BODY_CHARS: usize = 500;

#[derive(Debug, Clone, PartialEq)]
pub enum ApiError {
    /// 4xx: the request itself was refused; retrying the same request is pointless.
    Client { status: u16, body: String },
    /// 5xx (or any other non-success status): the server is unwell; retrying may help.
    Server { status: u16, body: String },
    /// Connection, timeout, TLS-less protocol or body-decoding problems.
    Transport(String),
}

impl fmt::Display for ApiError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            ApiError::Client { status, body } => write!(f, "HTTP {status} (client error): {body}"),
            ApiError::Server { status, body } => write!(f, "HTTP {status} (server error): {body}"),
            ApiError::Transport(msg) => write!(f, "transport error: {msg}"),
        }
    }
}

impl std::error::Error for ApiError {}

/// What came back, before the caller decides what the status means.
struct Reply {
    status: u16,
    body: String,
}

pub struct ApiClient {
    agent: ureq::Agent,
    base_url: String,
    api_key: String,
    worker_id: String,
    kinds: Vec<String>,
    /// Capability tokens sent as `supports=` with every claim (empty = parameter left out).
    supports: Vec<String>,
    /// Task whose deploy-log failure was already warned about (one warning per task).
    deploy_log_warned: Mutex<Option<i64>>,
}

fn truncate_chars(s: &str, max: usize) -> String {
    match s.char_indices().nth(max) {
        Some((idx, _)) => format!("{}...", &s[..idx]),
        None => s.to_string(),
    }
}

/// Percent-encodes everything but RFC 3986 unreserved characters.
fn encode_component(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for b in s.bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'~') {
            out.push(b as char);
        } else {
            out.push_str(&format!("%{b:02X}"));
        }
    }
    out
}

impl ApiClient {
    pub fn new(base_url: &str, api_key: &str, worker_id: &str, kinds: &[String]) -> ApiClient {
        // Redirects are never followed: a 3xx comes back as a response and is classified as a
        // server error, so a result is retried / dead-lettered instead of being "delivered" to
        // another host (with the API key header) or turned from POST into GET.
        let config = ureq::Agent::config_builder()
            .http_status_as_error(false)
            .max_redirects(0)
            .timeout_connect(Some(CONNECT_TIMEOUT))
            .timeout_global(Some(REQUEST_TIMEOUT))
            .build();
        ApiClient {
            agent: config.into(),
            base_url: base_url.trim_end_matches('/').to_string(),
            api_key: api_key.to_string(),
            worker_id: worker_id.to_string(),
            kinds: kinds.to_vec(),
            supports: Vec::new(),
            deploy_log_warned: Mutex::new(None),
        }
    }

    /// Announces capabilities to the claim endpoint (`supports=a,b`); an empty list sends none.
    pub fn with_supports(mut self, tokens: &[&str]) -> ApiClient {
        self.supports = tokens.iter().map(|t| t.to_string()).collect();
        self
    }

    fn url(&self, path_and_query: &str) -> String {
        format!("{}{}", self.base_url, path_and_query)
    }

    fn read_reply(mut resp: ureq::http::Response<ureq::Body>) -> Result<Reply, ApiError> {
        let status = resp.status().as_u16();
        let body = resp
            .body_mut()
            .with_config()
            .limit(MAX_BODY_BYTES)
            .read_to_string()
            .map_err(|e| ApiError::Transport(format!("reading response body: {e}")))?;
        Ok(Reply { status, body })
    }

    fn get(&self, path_and_query: &str) -> Result<Reply, ApiError> {
        let resp = self
            .agent
            .get(self.url(path_and_query))
            .header("X-Worker-API-Key", &self.api_key)
            .call()
            .map_err(|e| ApiError::Transport(e.to_string()))?;
        Self::read_reply(resp)
    }

    fn post_json<T: serde::Serialize>(
        &self,
        path_and_query: &str,
        body: &T,
    ) -> Result<Reply, ApiError> {
        let resp = self
            .agent
            .post(self.url(path_and_query))
            .header("X-Worker-API-Key", &self.api_key)
            .send_json(body)
            .map_err(|e| ApiError::Transport(e.to_string()))?;
        Self::read_reply(resp)
    }

    /// 2xx is success; 4xx and everything else are classified.
    fn require_success(reply: Reply) -> Result<Reply, ApiError> {
        match reply.status {
            200..=299 => Ok(reply),
            status => Err(Self::classify(status, reply.body)),
        }
    }

    fn classify(status: u16, body: String) -> ApiError {
        // Masked here (URL credentials, then bare tokens) and only then cut: a token cut in half
        // would be too short for any later mask to recognise. So no log line or dead-letter
        // reason built from it can carry credentials.
        let body = truncate_chars(&mask_note(&body), MAX_ERROR_BODY_CHARS);
        if (400..500).contains(&status) {
            ApiError::Client { status, body }
        } else {
            ApiError::Server { status, body }
        }
    }

    pub fn heartbeat(&self, hb: &Heartbeat) -> Result<(), ApiError> {
        Self::require_success(self.post_json("/worker/heartbeat", hb)?).map(|_| ())
    }

    /// Tells the API which task ids this worker still holds. A 404 means an API that does not
    /// know the endpoint yet (old version) and counts as success; everything else that is not a
    /// success is an error so the caller retries and does not claim meanwhile.
    pub fn startup(&self, pending: &[i64]) -> Result<(), ApiError> {
        let path = format!(
            "/worker/startup?workerId={}",
            encode_component(&self.worker_id)
        );
        let body = StartupRequest {
            pending_task_ids: pending.to_vec(),
        };
        let reply = self.post_json(&path, &body)?;
        if reply.status == 404 {
            log::warn(
                "startup notice: the API does not know /worker/startup (404, older API) - continuing",
            );
            return Ok(());
        }
        Self::require_success(reply).map(|_| ())
    }

    /// Next claimable task, or `None` when there is nothing to do (204 or an empty body).
    /// An empty kind list is refused before anything is sent: a request without a `kinds`
    /// filter would let the server hand out a task of any kind.
    pub fn next_task(&self) -> Result<Option<TaskClaim>, ApiError> {
        if self.kinds.is_empty() {
            return Err(ApiError::Transport(
                "refusing to poll without a kind filter (no kinds configured)".to_string(),
            ));
        }
        let kinds = self
            .kinds
            .iter()
            .map(|k| encode_component(k))
            .collect::<Vec<_>>()
            .join(",");
        let mut path = format!(
            "/worker/next-task?workerId={}&kinds={}",
            encode_component(&self.worker_id),
            kinds
        );
        if !self.supports.is_empty() {
            let supports = self
                .supports
                .iter()
                .map(|t| encode_component(t))
                .collect::<Vec<_>>()
                .join(",");
            path.push_str(&format!("&supports={supports}"));
        }
        let reply = self.get(&path)?;
        if reply.status == 204 {
            return Ok(None);
        }
        let reply = Self::require_success(reply)?;
        if reply.body.trim().is_empty() {
            return Ok(None);
        }
        serde_json::from_str::<TaskClaim>(&reply.body)
            .map(Some)
            .map_err(|e| ApiError::Transport(format!("invalid claim body: {}", parse_failure(&e))))
    }

    pub fn post_result(&self, task_id: i64, r: &ResultRequest) -> Result<(), ApiError> {
        let path = format!("/worker/tasks/{task_id}/result");
        Self::require_success(self.post_json(&path, r)?).map(|_| ())
    }
}

impl ApiClient {
    /// Streams one chunk of the build log (`seq` counts from 0 per task). Credentials in URLs are
    /// masked here, the last stop before the text leaves the worker. A failure never stops the
    /// deploy: it is swallowed, and only the first failure of a task is logged (as a warning
    /// without the chunk text) so a dead API does not print one line per log line.
    pub fn post_deploy_log(&self, task_id: i64, seq: i32, content: &str) {
        let chunk = DeployLogChunk {
            seq,
            content: mask(content),
        };
        let path = format!("/worker/tasks/{task_id}/deploy-log");
        let outcome = self
            .post_json(&path, &chunk)
            .and_then(|reply| Self::require_success(reply).map(|_| ()));
        if let Err(e) = outcome {
            let mut warned = self
                .deploy_log_warned
                .lock()
                .unwrap_or_else(|p| p.into_inner());
            if *warned != Some(task_id) {
                *warned = Some(task_id);
                log::warn(&format!(
                    "deploy log upload failed for task {task_id} (further failures of this task are not logged): {e}"
                ));
            }
        }
    }

    /// Tasks whose worktrees must be kept. A missing body is a failure, not an empty list:
    /// reading "nothing active" from a broken 2xx would let cleanup delete live worktrees.
    pub fn active_worktree_tasks(&self) -> Result<Vec<ActiveTask>, ApiError> {
        let reply = Self::require_success(self.get("/worker/active-worktree-tasks")?)?;
        if reply.body.trim().is_empty() {
            return Err(ApiError::Transport(
                "active worktree task list has no body".to_string(),
            ));
        }
        serde_json::from_str::<Vec<ActiveTask>>(&reply.body).map_err(|e| {
            ApiError::Transport(format!(
                "invalid active worktree task list: {}",
                parse_failure(&e)
            ))
        })
    }

    /// Deployments the docker jobs compare and protect. A missing or `null` body is a failure:
    /// Java reads it as "none", and the cleanup would then run with nothing protected.
    pub fn deployed_tasks(&self) -> Result<Vec<ActiveTask>, ApiError> {
        let reply = Self::require_success(self.get("/worker/deployed-tasks")?)?;
        if reply.body.trim().is_empty() {
            return Err(ApiError::Transport(
                "deployed task list has no body".to_string(),
            ));
        }
        serde_json::from_str::<Vec<ActiveTask>>(&reply.body).map_err(|e| {
            ApiError::Transport(format!("invalid deployed task list: {}", parse_failure(&e)))
        })
    }

    /// Reports that a container stopped or came back (`POST /worker/tasks/{id}/runtime-status`).
    pub fn post_runtime_status(
        &self,
        task_id: i64,
        running: bool,
        detail: &str,
    ) -> Result<(), ApiError> {
        let path = format!("/worker/tasks/{task_id}/runtime-status");
        let body = RuntimeStatus {
            worker_id: &self.worker_id,
            running,
            detail,
        };
        Self::require_success(self.post_json(&path, &body)?).map(|_| ())
    }

    /// Sends one batch of usage events; an answer without a readable body is an error.
    pub fn post_usage_events(&self, batch: &UsageBatch) -> Result<UsageBatchReply, ApiError> {
        // compact like Java's body (`send_json` writes it indented; the golden file pins the text)
        let body = serde_json::to_string(batch)
            .map_err(|e| ApiError::Transport(format!("writing usage batch: {e}")))?;
        let resp = self
            .agent
            .post(self.url("/worker/usage/claude-code-events"))
            .header("X-Worker-API-Key", &self.api_key)
            .header("Content-Type", "application/json")
            .send(body.as_str())
            .map_err(|e| ApiError::Transport(e.to_string()))?;
        let reply = Self::require_success(Self::read_reply(resp)?)?;
        serde_json::from_str::<UsageBatchReply>(&reply.body)
            .map_err(|e| ApiError::Transport(format!("invalid usage reply: {}", parse_failure(&e))))
    }
}

impl ApiClient {
    /// Reports a finished close step (`POST /worker/tasks/{id}/close-progress`). A failure is the
    /// caller's to turn into a failed close: the step is repeated on the retry.
    pub fn post_close_progress(
        &self,
        task_id: i64,
        req: &CloseProgressRequest,
    ) -> Result<(), ApiError> {
        let path = format!("/worker/tasks/{task_id}/close-progress");
        Self::require_success(self.post_json(&path, req)?).map(|_| ())
    }

    /// The stored delivery artifact of the task; `None` for 404 (nothing stored) or an empty
    /// body (Java `Optional.ofNullable`).
    pub fn get_artifact(&self, task_id: i64) -> Result<Option<ArtifactInfo>, ApiError> {
        let reply = self.get(&format!("/worker/tasks/{task_id}/artifact"))?;
        if reply.status == 404 {
            return Ok(None);
        }
        let reply = Self::require_success(reply)?;
        if reply.body.trim().is_empty() {
            return Ok(None);
        }
        parse_artifact(&reply.body).map(Some)
    }

    /// Uploads the artifact (`PUT /worker/tasks/{id}/artifact`): the raw bytes of `body` are
    /// streamed (chunked, never collected in memory) as `application/octet-stream`, with the
    /// file's SHA-256 in `X-Artifact-Sha256`. `source` says where the file came from (`None` =
    /// not sent; Java omits it only for null). `timeout` bounds the whole request instead of the usual 60 seconds. A non-2xx
    /// answer is an [`ApiError`] with the (masked, cut) body; an answer sent before the body was
    /// read completely may instead surface as [`ApiError::Transport`] (broken connection).
    pub fn put_artifact(
        &self,
        task_id: i64,
        name: &str,
        source: Option<&str>,
        sha256: &str,
        body: &mut dyn Read,
        timeout: Duration,
    ) -> Result<ArtifactInfo, ApiError> {
        let mut path = format!(
            "/worker/tasks/{task_id}/artifact?workerId={}&name={}",
            encode_component(&self.worker_id),
            encode_component(name)
        );
        if let Some(source) = source {
            path.push_str(&format!("&source={}", encode_component(source)));
        }
        let resp = self
            .agent
            .put(self.url(&path))
            .config()
            .timeout_global(Some(timeout))
            .build()
            .header("X-Worker-API-Key", &self.api_key)
            .header("X-Artifact-Sha256", sha256)
            .header("Content-Type", "application/octet-stream")
            .send(ureq::SendBody::from_reader(body))
            .map_err(|e| ApiError::Transport(e.to_string()))?;
        let reply = Self::require_success(Self::read_reply(resp)?)?;
        parse_artifact(&reply.body)
    }
}

impl ApiClient {
    /// The stored partial patch of the task; `None` for 404 (nothing stored) or an empty body.
    pub fn current_patch(&self, task_id: i64) -> Result<Option<PatchInfo>, ApiError> {
        let reply = self.get(&format!("/worker/tasks/{task_id}/patch"))?;
        if reply.status == 404 {
            return Ok(None);
        }
        let reply = Self::require_success(reply)?;
        if reply.body.trim().is_empty() {
            return Ok(None);
        }
        serde_json::from_str::<PatchInfo>(&reply.body)
            .map(Some)
            .map_err(|e| ApiError::Transport(format!("invalid patch body: {}", parse_failure(&e))))
    }

    /// Uploads the patch zip (`PUT /worker/tasks/{id}/patch?workerId=..&fileCount=..`): the raw bytes
    /// of `body` are streamed as `application/octet-stream` with the file's SHA-256 in
    /// `X-Artifact-Sha256`. `timeout` bounds the whole request. Errors are as for
    /// [`ApiClient::put_artifact`] (masked, cut body); the answer body is not needed.
    pub fn put_patch(
        &self,
        task_id: i64,
        file_count: u64,
        sha256: &str,
        body: &mut dyn Read,
        timeout: Duration,
    ) -> Result<(), ApiError> {
        let path = format!(
            "/worker/tasks/{task_id}/patch?workerId={}&fileCount={file_count}",
            encode_component(&self.worker_id)
        );
        let resp = self
            .agent
            .put(self.url(&path))
            .config()
            .timeout_global(Some(timeout))
            .build()
            .header("X-Worker-API-Key", &self.api_key)
            .header("X-Artifact-Sha256", sha256)
            .header("Content-Type", "application/octet-stream")
            .send(ureq::SendBody::from_reader(body))
            .map_err(|e| ApiError::Transport(e.to_string()))?;
        Self::require_success(Self::read_reply(resp)?).map(|_| ())
    }
}

fn parse_artifact(body: &str) -> Result<ArtifactInfo, ApiError> {
    serde_json::from_str::<ArtifactInfo>(body)
        .map_err(|e| ApiError::Transport(format!("invalid artifact body: {}", parse_failure(&e))))
}

/// Where and what kind of JSON problem, never the offending value: serde_json's own message for
/// a wrong type quotes the value (`invalid type: string "..."`), and claim bodies carry secrets.
fn parse_failure(e: &serde_json::Error) -> String {
    format!(
        "{:?} error at line {} column {}",
        e.classify(),
        e.line(),
        e.column()
    )
}

impl crate::report::ResultSink for ApiClient {
    fn post_result(&self, task_id: i64, r: &ResultRequest) -> Result<(), ApiError> {
        ApiClient::post_result(self, task_id, r)
    }
}
