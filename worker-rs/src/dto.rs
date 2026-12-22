//! JSON bodies exchanged with the API (camelCase on the wire).
//!
//! Requests omit null fields; responses may carry nulls and unknown fields, which are ignored.

use crate::mask::mask;
use serde::de::{MapAccess, Visitor};
use serde::{Deserialize, Deserializer, Serialize};
use serde_json::value::RawValue;
use std::collections::{BTreeMap, BTreeSet};
use std::fmt;

fn null_as_default<'de, D, T>(d: D) -> Result<T, D::Error>
where
    D: Deserializer<'de>,
    T: Deserialize<'de> + Default,
{
    Ok(Option::<T>::deserialize(d)?.unwrap_or_default())
}

#[derive(Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct McpSpec {
    pub name: String,
    pub url: String,
    pub transport: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub headers: Option<BTreeMap<String, String>>,
}

/// Header names only: header values (tokens) are never printed.
pub(crate) fn header_names(h: &Option<BTreeMap<String, String>>) -> Option<Vec<&str>> {
    h.as_ref().map(|m| m.keys().map(String::as_str).collect())
}

// Hand-written: `headers` may carry tokens and `url` may carry `user:secret@`.
impl fmt::Debug for McpSpec {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("McpSpec")
            .field("name", &self.name)
            .field("url", &mask(&self.url))
            .field("transport", &self.transport)
            .field("header_names", &header_names(&self.headers))
            .finish()
    }
}

/// One environment entry of a deploy task. The value (secret or not) is never printed.
#[derive(Clone, PartialEq, Deserialize)]
pub struct EnvVar {
    #[serde(default, deserialize_with = "null_as_default")]
    pub key: String,
    #[serde(default, deserialize_with = "null_as_default")]
    pub value: String,
    #[serde(default, deserialize_with = "null_as_default")]
    pub secret: bool,
}

impl fmt::Debug for EnvVar {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("EnvVar")
            .field("key", &self.key)
            .field("value", &"***")
            .field("secret", &self.secret)
            .finish()
    }
}

/// Pre-build step the worker runs before the image build (catalog setting of the repo).
#[derive(Debug, Clone, PartialEq, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PrebuildSpec {
    #[serde(default, deserialize_with = "null_as_default")]
    pub command: String,
    #[serde(default, deserialize_with = "null_as_default")]
    pub artifact: String,
    #[serde(default)]
    pub toolchain: Option<String>,
}

/// A JSON object read as ordered pairs. The order of the entries is the order of the file, so
/// a map type is avoided (serde_json's default map sorts keys); no extra crate is needed.
fn ordered_entries<'de, D>(d: D) -> Result<Vec<(String, String)>, D::Error>
where
    D: Deserializer<'de>,
{
    struct Entries;
    impl<'de> Visitor<'de> for Entries {
        type Value = Vec<(String, String)>;

        fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
            f.write_str("an object of text entries")
        }

        fn visit_unit<E>(self) -> Result<Self::Value, E> {
            Ok(Vec::new())
        }

        fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
            let mut out = Vec::with_capacity(map.size_hint().unwrap_or(0));
            while let Some((k, v)) = map.next_entry::<String, Option<String>>()? {
                out.push((k, v.unwrap_or_default()));
            }
            Ok(out)
        }
    }
    d.deserialize_any(Entries)
}

/// A properties-style file the API wants overwritten in the container (entries in file order).
#[derive(Clone, PartialEq, Deserialize)]
pub struct FileOverride {
    #[serde(default, deserialize_with = "null_as_default")]
    pub path: String,
    #[serde(default, deserialize_with = "ordered_entries")]
    pub entries: Vec<(String, String)>,
}

// Hand-written: entry values are connection settings; only the keys are printed.
impl fmt::Debug for FileOverride {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        let keys: Vec<&str> = self.entries.iter().map(|(k, _)| k.as_str()).collect();
        f.debug_struct("FileOverride")
            .field("path", &self.path)
            .field("entry_keys", &keys)
            .finish()
    }
}

/// Settings the API resolved for this deploy (the chosen DB connection). `error` set = the API
/// could not prepare them; the worker then fails the deploy instead of starting without them.
#[derive(Debug, Clone, PartialEq, Deserialize)]
pub struct DeployOverrides {
    #[serde(default, deserialize_with = "null_as_default")]
    pub env: Vec<EnvVar>,
    #[serde(default, deserialize_with = "null_as_default")]
    pub files: Vec<FileOverride>,
    #[serde(default)]
    pub summary: Option<String>,
    #[serde(default)]
    pub error: Option<String>,
}

/// A claimed task. `kind` stays a plain string so an unknown kind still deserializes.
#[derive(Clone, PartialEq, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TaskClaim {
    pub id: i64,
    // A missing or null text field becomes "" (the analysis rail turns an empty repo or
    // branch into a failed result instead of the program refusing the claim).
    #[serde(default, deserialize_with = "null_as_default")]
    pub github_repo: String,
    #[serde(default, deserialize_with = "null_as_default")]
    pub github_branch: String,
    #[serde(default, deserialize_with = "null_as_default")]
    pub title: String,
    #[serde(default)]
    pub description: Option<String>,
    pub kind: String,
    #[serde(default, deserialize_with = "null_as_default")]
    pub mcps_extra: Vec<McpSpec>,
    #[serde(default)]
    pub model: Option<String>,
    #[serde(default)]
    pub effort: Option<String>,
    #[serde(default)]
    pub git_url: Option<String>,
    #[serde(default)]
    pub head_branch: Option<String>,
    #[serde(default)]
    pub head_sha: Option<String>,
    #[serde(default, deserialize_with = "null_as_default")]
    pub env_vars: Vec<EnvVar>,
    #[serde(default)]
    pub prebuild: Option<PrebuildSpec>,
    #[serde(default)]
    pub deploy_overrides: Option<DeployOverrides>,
    /// CLOSE: number of the merge request / pull request.
    #[serde(default)]
    pub pr_number: Option<i32>,
    #[serde(default)]
    pub pr_url: Option<String>,
    /// CLOSE: comma-separated names of the steps already done (see [`CloseStep::parse`]).
    #[serde(default)]
    pub close_progress: Option<String>,
    #[serde(default)]
    pub close_context: Option<CloseContext>,
    #[serde(default)]
    pub close_artifact: Option<CloseArtifactSpec>,
    /// CLOSE: a partial-patch order (Java `ClosePatchSpec`); `Debug` of the claim shows only that it exists.
    #[serde(default)]
    pub close_patch: Option<ClosePatchSpec>,
    #[serde(default)]
    pub close_keep_branch: Option<bool>,
}

/// One line of the status history in a [`CloseContext`] (`at` stays the API's timestamp text).
#[derive(Debug, Clone, PartialEq, Deserialize)]
pub struct CloseHistoryLine {
    #[serde(default)]
    pub at: Option<String>,
    #[serde(default)]
    pub from: Option<String>,
    #[serde(default)]
    pub to: Option<String>,
    #[serde(default)]
    pub actor: Option<String>,
    #[serde(default)]
    pub reason: Option<String>,
}

/// A JSON number kept as its text, so the scale the API sent (`0.4200`, `2`, `3.00`) survives:
/// the closing note prints a cost the way Java prints a `BigDecimal` (`$0.4200`), which an `f64`
/// cannot do. Held as written; only a JSON number is accepted.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DecimalText(String);

impl DecimalText {
    /// The number text as the API wrote it.
    pub fn as_str(&self) -> &str {
        &self.0
    }

    /// Java `BigDecimal.toString()` of the number (what Jackson would have read from this text):
    /// plain digits with the original scale; scientific form (`1E+3`, `1E-7`) where Java uses it.
    pub fn java_string(&self) -> String {
        let t = self.0.as_str();
        let (negative, t) = match t.strip_prefix('-') {
            Some(rest) => (true, rest),
            None => (false, t),
        };
        let (mantissa, exp) = match t.find(['e', 'E']) {
            Some(i) => (&t[..i], t[i + 1..].parse::<i64>().unwrap_or(0)),
            None => (t, 0),
        };
        let (int_part, frac_part) = mantissa.split_once('.').unwrap_or((mantissa, ""));
        let digits = format!("{int_part}{frac_part}");
        let coeff = digits.trim_start_matches('0');
        let coeff = if coeff.is_empty() { "0" } else { coeff };
        let scale = frac_part.len() as i64 - exp;
        let sign = if negative && coeff != "0" { "-" } else { "" };
        let adjusted = coeff.len() as i64 - 1 - scale;
        let body = if scale == 0 {
            coeff.to_string()
        } else if scale > 0 && adjusted >= -6 {
            let scale = scale as usize;
            if coeff.len() > scale {
                let (whole, frac) = coeff.split_at(coeff.len() - scale);
                format!("{whole}.{frac}")
            } else {
                format!("0.{}{coeff}", "0".repeat(scale - coeff.len()))
            }
        } else {
            let (first, rest) = coeff.split_at(1);
            let point = if rest.is_empty() {
                String::new()
            } else {
                format!(".{rest}")
            };
            let plus = if adjusted >= 0 { "+" } else { "" };
            format!("{first}{point}E{plus}{adjusted}")
        };
        format!("{sign}{body}")
    }
}

impl<'de> Deserialize<'de> for DecimalText {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        // RawValue hands over the number text untouched (a plain number visit would parse it to f64)
        let raw = Box::<RawValue>::deserialize(d)?;
        let text = raw.get().trim();
        text.parse::<serde_json::Number>()
            .map_err(|_| serde::de::Error::custom("expected a JSON number"))?;
        Ok(DecimalText(text.to_string()))
    }
}

/// One stage of the usage table in a [`CloseContext`].
#[derive(Debug, Clone, PartialEq, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CloseUsageLine {
    #[serde(default)]
    pub stage: Option<String>,
    /// `None` = null or absent (Java prints `null`).
    #[serde(default)]
    pub cost_usd: Option<DecimalText>,
    #[serde(default, deserialize_with = "null_as_default")]
    pub input_tokens: i64,
    #[serde(default, deserialize_with = "null_as_default")]
    pub output_tokens: i64,
}

/// Material of the closing note (Java `CloseContext`): the worker builds the note prompt from
/// it alone. Bodies are already cut by the API.
#[derive(Clone, PartialEq, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CloseContext {
    #[serde(default)]
    pub plan_markdown: Option<String>,
    #[serde(default)]
    pub analysis_markdown: Option<String>,
    #[serde(default)]
    pub implementation_tail: Option<String>,
    #[serde(default)]
    pub merge_commit_sha: Option<String>,
    #[serde(default)]
    pub deploy_url: Option<String>,
    #[serde(default)]
    pub deployed_at: Option<String>,
    #[serde(default, deserialize_with = "null_as_default")]
    pub history: Vec<CloseHistoryLine>,
    #[serde(default, deserialize_with = "null_as_default")]
    pub usage: Vec<CloseUsageLine>,
    #[serde(default)]
    pub artifact_name: Option<String>,
    #[serde(default)]
    pub artifact_size_bytes: Option<i64>,
    #[serde(default, deserialize_with = "null_as_default")]
    pub artifact_skipped: bool,
    #[serde(default)]
    pub task_url: Option<String>,
    #[serde(default)]
    pub repo_alias: Option<String>,
    #[serde(default)]
    pub repo_description: Option<String>,
    #[serde(default)]
    pub note_folder: Option<String>,
    /// A shared repo: claude picks the note folder from the task each close (the catalog folder is
    /// only the fallback and is never recorded). Absent (the API omits it when off) = false.
    #[serde(default, deserialize_with = "null_as_default")]
    pub note_folder_per_task: bool,
}

// Hand-written: the bodies are long free text; only their sizes are printed.
impl fmt::Debug for CloseContext {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        let len = |t: &Option<String>| t.as_ref().map(|s| s.len());
        f.debug_struct("CloseContext")
            .field("plan_markdown", &len(&self.plan_markdown))
            .field("analysis_markdown", &len(&self.analysis_markdown))
            .field("implementation_tail", &len(&self.implementation_tail))
            .field("merge_commit_sha", &self.merge_commit_sha)
            .field("deploy_url", &self.deploy_url.as_deref().map(mask))
            .field("deployed_at", &self.deployed_at)
            .field("history", &self.history.len())
            .field("usage", &self.usage.len())
            .field("artifact_name", &self.artifact_name)
            .field("artifact_size_bytes", &self.artifact_size_bytes)
            .field("artifact_skipped", &self.artifact_skipped)
            .field("task_url", &self.task_url.as_deref().map(mask))
            .field("repo_alias", &self.repo_alias)
            .field("repo_description", &len(&self.repo_description))
            .field("note_folder", &self.note_folder)
            .field("note_folder_per_task", &self.note_folder_per_task)
            .finish()
    }
}

/// Delivery-artifact order of a CLOSE claim: `path` = path inside the image; `None` = the worker
/// picks it when the candidate folder holds exactly one file.
#[derive(Debug, Clone, PartialEq, Deserialize)]
pub struct CloseArtifactSpec {
    #[serde(default)]
    pub path: Option<String>,
}

/// A step of the task close, in execution order (Java `CloseStep`).
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash, Serialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum CloseStep {
    Merged,
    PatchBuilt,
    Undeployed,
    ArtifactUploaded,
    NoteWritten,
    BranchDeleted,
}

impl CloseStep {
    pub const ALL: [CloseStep; 6] = [
        CloseStep::Merged,
        CloseStep::PatchBuilt,
        CloseStep::Undeployed,
        CloseStep::ArtifactUploaded,
        CloseStep::NoteWritten,
        CloseStep::BranchDeleted,
    ];

    /// The name on the wire (the Java enum constant).
    pub fn name(self) -> &'static str {
        match self {
            CloseStep::Merged => "MERGED",
            CloseStep::PatchBuilt => "PATCH_BUILT",
            CloseStep::Undeployed => "UNDEPLOYED",
            CloseStep::ArtifactUploaded => "ARTIFACT_UPLOADED",
            CloseStep::NoteWritten => "NOTE_WRITTEN",
            CloseStep::BranchDeleted => "BRANCH_DELETED",
        }
    }

    /// Like Java `CloseStep.parse`: comma-separated, each name trimmed (Java `trim`: characters up
    /// to U+0020 only) and matched exactly (case-sensitive); unknown names and empty parts are
    /// ignored.
    pub fn parse(csv: &str) -> BTreeSet<CloseStep> {
        csv.split(',')
            .map(|part| part.trim_matches(|c: char| c <= ' '))
            .filter_map(|name| CloseStep::ALL.into_iter().find(|s| s.name() == name))
            .collect()
    }
}

impl fmt::Display for CloseStep {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.name())
    }
}

/// The partial-patch order of a close claim (`closePatch`): the pre-build command, toolchain and
/// artifact path of the catalog and the base branch tip read by the API. Unknown fields are ignored.
/// `Debug` prints no values: the command may carry paths or credentials.
#[derive(Clone, PartialEq, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ClosePatchSpec {
    #[serde(default)]
    pub command: Option<String>,
    #[serde(default)]
    pub toolchain: Option<String>,
    #[serde(default)]
    pub artifact: Option<String>,
    #[serde(default)]
    pub base_sha: Option<String>,
}

impl fmt::Debug for ClosePatchSpec {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("ClosePatchSpec").finish_non_exhaustive()
    }
}

/// A stored partial patch (lookup answer; same JSON as Java `PatchInfo`).
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PatchInfo {
    pub name: String,
    pub size_bytes: i64,
    pub sha256: String,
    pub file_count: i64,
}

/// Step-finished report (`POST /worker/tasks/{id}/close-progress`). The partial-patch fields
/// (`baseSha`, `patchEmpty`, `patchFileCount`) are only set by [`CloseProgressRequest::merged_with_base`]
/// and [`CloseProgressRequest::patch_built`]; every other report omits them.
#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CloseProgressRequest {
    pub worker_id: String,
    pub step: CloseStep,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub merge_commit_sha: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub note_path: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub note_folder: Option<String>,
    /// MERGED of a patch close: the base branch tip read before the merge.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub base_sha: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub patch_empty: Option<bool>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub patch_file_count: Option<u64>,
}

impl CloseProgressRequest {
    /// A step that carries nothing else.
    pub fn step(worker_id: &str, step: CloseStep) -> CloseProgressRequest {
        CloseProgressRequest {
            worker_id: worker_id.to_string(),
            step,
            merge_commit_sha: None,
            note_path: None,
            note_folder: None,
            base_sha: None,
            patch_empty: None,
            patch_file_count: None,
        }
    }

    /// MERGED of a patch close: the merge commit and the base branch tip (`None` = not sent).
    pub fn merged_with_base(
        worker_id: &str,
        merge_commit_sha: Option<&str>,
        base_sha: Option<String>,
    ) -> CloseProgressRequest {
        CloseProgressRequest {
            base_sha,
            ..CloseProgressRequest::merged(worker_id, merge_commit_sha)
        }
    }

    /// PATCH_BUILT: whether the patch is empty and how many files it holds.
    pub fn patch_built(worker_id: &str, empty: bool, file_count: u64) -> CloseProgressRequest {
        CloseProgressRequest {
            patch_empty: Some(empty),
            patch_file_count: Some(file_count),
            ..CloseProgressRequest::step(worker_id, CloseStep::PatchBuilt)
        }
    }

    pub fn merged(worker_id: &str, merge_commit_sha: Option<&str>) -> CloseProgressRequest {
        CloseProgressRequest {
            merge_commit_sha: merge_commit_sha.map(str::to_string),
            ..CloseProgressRequest::step(worker_id, CloseStep::Merged)
        }
    }

    /// `note_folder` only when the worker chose it this time (the API records it in the catalog).
    pub fn note_written(
        worker_id: &str,
        note_path: &str,
        note_folder: Option<&str>,
    ) -> CloseProgressRequest {
        CloseProgressRequest {
            note_path: Some(note_path.to_string()),
            note_folder: note_folder.map(str::to_string),
            ..CloseProgressRequest::step(worker_id, CloseStep::NoteWritten)
        }
    }
}

/// A stored delivery artifact (upload response and lookup; same JSON as Java `ArtifactInfo`).
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ArtifactInfo {
    pub name: String,
    pub size_bytes: u64,
    pub sha256: String,
}

// Hand-written: the per-task MCP headers (via `McpSpec`) and `git_url` must not be printed raw.
impl fmt::Debug for TaskClaim {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("TaskClaim")
            .field("id", &self.id)
            .field("github_repo", &self.github_repo)
            .field("github_branch", &self.github_branch)
            .field("title", &self.title)
            .field("description", &self.description.as_ref().map(|d| d.len()))
            .field("kind", &self.kind)
            .field("mcps_extra", &self.mcps_extra)
            .field("model", &self.model)
            .field("effort", &self.effort)
            .field("git_url", &self.git_url.as_deref().map(mask))
            .field("head_branch", &self.head_branch)
            .field("head_sha", &self.head_sha)
            .field("env_vars", &self.env_vars)
            .field("prebuild", &self.prebuild)
            .field("deploy_overrides", &self.deploy_overrides)
            .field("pr_number", &self.pr_number)
            .field("pr_url", &self.pr_url.as_deref().map(mask))
            .field("close_progress", &self.close_progress)
            .field("close_context", &self.close_context)
            .field("close_artifact", &self.close_artifact)
            .field("close_patch", &self.close_patch.is_some())
            .field("close_keep_branch", &self.close_keep_branch)
            .finish()
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Usage {
    pub cost_usd: f64,
    pub input_tokens: i64,
    pub output_tokens: i64,
    pub cache_creation_tokens: i64,
    pub cache_read_tokens: i64,
}

#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ResultRequest {
    pub worker_id: String,
    pub status: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub markdown_result: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub subtasks_json: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub claude_log: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub duration_ms: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub failure_reason: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub usage: Option<Usage>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub head_sha: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub deploy_url: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub deploy_container_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub deploy_host_port: Option<i32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub deploy_image: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub deploy_log: Option<String>,
}

impl ResultRequest {
    /// A finished deploy. `built_sha` is the commit the image was really built from.
    #[allow(clippy::too_many_arguments)]
    pub fn deployed(
        worker_id: &str,
        url: &str,
        container_id: &str,
        host_port: i32,
        image: &str,
        duration_ms: i64,
        log: &str,
        built_sha: Option<&str>,
    ) -> ResultRequest {
        ResultRequest {
            worker_id: worker_id.to_string(),
            status: "DEPLOYED".to_string(),
            duration_ms: Some(duration_ms),
            head_sha: built_sha.map(str::to_string),
            deploy_url: Some(url.to_string()),
            deploy_container_id: Some(container_id.to_string()),
            deploy_host_port: Some(host_port),
            deploy_image: Some(image.to_string()),
            deploy_log: Some(log.to_string()),
            ..ResultRequest::default()
        }
    }

    pub fn deploy_failed(worker_id: &str, reason: &str, log: &str) -> ResultRequest {
        ResultRequest {
            worker_id: worker_id.to_string(),
            status: "DEPLOY_FAILED".to_string(),
            failure_reason: Some(reason.to_string()),
            deploy_log: Some(log.to_string()),
            ..ResultRequest::default()
        }
    }

    /// A finished undeploy: the task goes back to `PR_CREATED`.
    pub fn undeployed(worker_id: &str, log: &str) -> ResultRequest {
        ResultRequest {
            worker_id: worker_id.to_string(),
            status: "PR_CREATED".to_string(),
            deploy_log: Some(log.to_string()),
            ..ResultRequest::default()
        }
    }

    /// A finished close; `usage` is the sum over the claude calls of this attempt, if any.
    pub fn closed(worker_id: &str, usage: Option<Usage>) -> ResultRequest {
        ResultRequest {
            worker_id: worker_id.to_string(),
            status: "CLOSED".to_string(),
            usage,
            ..ResultRequest::default()
        }
    }

    pub fn close_failed(worker_id: &str, reason: &str, usage: Option<Usage>) -> ResultRequest {
        ResultRequest {
            worker_id: worker_id.to_string(),
            status: "CLOSE_FAILED".to_string(),
            failure_reason: Some(reason.to_string()),
            usage,
            ..ResultRequest::default()
        }
    }

    /// Masks credentials in every free-text field.
    pub fn masked(mut self) -> ResultRequest {
        for text in [
            &mut self.markdown_result,
            &mut self.subtasks_json,
            &mut self.claude_log,
            &mut self.failure_reason,
            &mut self.deploy_log,
        ]
        .into_iter()
        .flatten()
        {
            *text = mask(text);
        }
        self
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Heartbeat {
    pub worker_id: String,
    pub hostname: String,
    pub version: String,
    /// `None` = not determined yet (before the first probe, or the probe could not decide):
    /// the key is then left out, never sent as `false` (the UI shows `false` as an alarm).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub claude_session_ok: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub vpn_status: Option<String>,
    pub mcps: Vec<String>,
    pub lost_report_count: i64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub claude_auth_method: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub claude_auth_expires_at: Option<String>,
    pub dead_report_count: i64,
}

/// One streamed piece of the build log (`POST /worker/tasks/{id}/deploy-log`).
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct DeployLogChunk {
    pub seq: i32,
    pub content: String,
}

/// A task whose worktree must not be cleaned up. `status` stays free text so a status this
/// worker does not know still deserializes.
#[derive(Debug, Clone, PartialEq, Deserialize)]
pub struct ActiveTask {
    pub id: i64,
    pub status: String,
}

/// `POST /worker/tasks/{id}/runtime-status` (Java `WorkerRuntimeStatusRequest`).
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RuntimeStatus<'a> {
    pub worker_id: &'a str,
    pub running: bool,
    pub detail: &'a str,
}

/// `POST /worker/usage/claude-code-events` (Java `ClaudeCodeUsageBatchRequest`).
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct UsageBatch {
    pub machine: String,
    pub unreadable_lines: i64,
    pub events: Vec<UsageEvent>,
}

/// One usage record (Java `ClaudeCodeUsageEvent`, same field order; `None` is sent as `null`).
/// `occurred_at` is the decimal number of [`crate::javatime::epoch_decimal`].
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct UsageEvent {
    pub event_key: String,
    pub occurred_at: Box<RawValue>,
    pub category: String,
    pub model: String,
    pub speed: Option<String>,
    pub service_tier: Option<String>,
    pub entrypoint: Option<String>,
    pub session_id: Option<String>,
    pub sidechain: bool,
    pub input_tokens: i64,
    pub output_tokens: i64,
    pub cache_write5m_tokens: i64,
    pub cache_write1h_tokens: i64,
    pub cache_read_tokens: i64,
}

/// `received` counts every event sent, skipped ones included.
#[derive(Debug, Clone, PartialEq, Deserialize)]
pub struct UsageBatchReply {
    pub received: i64,
    pub inserted: i64,
    pub updated: i64,
    pub skipped: i64,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StartupRequest {
    pub pending_task_ids: Vec<i64>,
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::{Value, json};

    fn contract(raw: &str) -> Value {
        serde_json::from_str(raw).unwrap()
    }

    #[test]
    fn claim_analysis_deserializes() {
        let claim: TaskClaim =
            serde_json::from_str(include_str!("../contract/claim-analysis.json")).unwrap();
        assert_eq!(claim.id, 1);
        assert_eq!(claim.kind, "ANALYSIS");
        assert_eq!(claim.github_repo, "acme/widgets");
        assert_eq!(claim.mcps_extra.len(), 1);
        assert_eq!(claim.mcps_extra[0].transport, "http");
        assert_eq!(claim.git_url, None);
        assert_eq!(claim.model.as_deref(), Some("sonnet"));
    }

    #[test]
    fn unknown_kind_and_fields_still_deserialize() {
        let claim: TaskClaim = serde_json::from_value(json!({
            "id": 9, "githubRepo": "a/b", "githubBranch": "main", "title": "t",
            "description": null, "kind": "FUTURE_KIND", "mcpsExtra": null,
            "model": null, "effort": null, "gitUrl": "https://example.com/a/b.git",
            "somethingNew": {"x": 1}
        }))
        .unwrap();
        assert_eq!(claim.kind, "FUTURE_KIND");
        assert!(claim.mcps_extra.is_empty());
        assert_eq!(claim.description, None);
        assert_eq!(
            claim.git_url.as_deref(),
            Some("https://example.com/a/b.git")
        );
    }

    #[test]
    fn null_or_missing_text_fields_become_empty() {
        let claim: TaskClaim = serde_json::from_value(json!({
            "id": 9, "githubRepo": null, "title": null, "kind": "ANALYSIS"
        }))
        .unwrap();
        assert_eq!(claim.github_repo, "");
        assert_eq!(claim.github_branch, "");
        assert_eq!(claim.title, "");
    }

    fn ok_request() -> ResultRequest {
        ResultRequest {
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
        }
    }

    #[test]
    fn result_ok_matches_contract() {
        let got = serde_json::to_value(ok_request()).unwrap();
        assert_eq!(
            got,
            contract(include_str!("../contract/result-analysis-ok.json"))
        );
    }

    #[test]
    fn result_failed_matches_contract() {
        let req = ResultRequest {
            worker_id: "w-1".into(),
            status: "FAILED".into(),
            markdown_result: None,
            subtasks_json: None,
            claude_log: None,
            duration_ms: Some(500),
            failure_reason: Some("분석 시간 초과".into()),
            usage: None,
            ..ResultRequest::default()
        };
        let got = serde_json::to_value(req).unwrap();
        assert_eq!(
            got,
            contract(include_str!("../contract/result-analysis-failed.json"))
        );
    }

    #[test]
    fn heartbeat_matches_contract() {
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
        let got = serde_json::to_value(hb).unwrap();
        assert_eq!(got, contract(include_str!("../contract/heartbeat.json")));
    }

    #[test]
    fn heartbeat_omits_undetermined_session_state() {
        let hb = Heartbeat {
            worker_id: "w-1".into(),
            hostname: "host-a".into(),
            version: "0.1.0".into(),
            claude_session_ok: None,
            vpn_status: None,
            mcps: vec![],
            lost_report_count: 0,
            claude_auth_method: None,
            claude_auth_expires_at: None,
            dead_report_count: 0,
        };
        let got = serde_json::to_value(&hb).unwrap();
        assert!(got.get("claudeSessionOk").is_none(), "{got}");
        let hb = Heartbeat {
            claude_session_ok: Some(false),
            ..hb
        };
        assert_eq!(
            serde_json::to_value(&hb).unwrap()["claudeSessionOk"],
            json!(false)
        );
    }

    fn secret_spec() -> McpSpec {
        McpSpec {
            name: "docs".into(),
            url: "https://user:mcp-url-secret@example.test/mcp".into(),
            transport: "http".into(),
            headers: Some(BTreeMap::from([(
                "Authorization".to_string(),
                "Bearer mcp-header-secret".to_string(),
            )])),
        }
    }

    #[test]
    fn mcp_spec_debug_hides_header_values_and_url_credentials() {
        let spec = secret_spec();
        for text in [format!("{spec:?}"), format!("{spec:#?}")] {
            assert!(!text.contains("mcp-header-secret"), "{text}");
            assert!(!text.contains("mcp-url-secret"), "{text}");
            assert!(text.contains("Authorization"), "{text}");
        }
    }

    #[test]
    fn task_claim_debug_hides_secrets() {
        let mut claim: TaskClaim =
            serde_json::from_str(include_str!("../contract/claim-analysis.json")).unwrap();
        claim.mcps_extra = vec![secret_spec()];
        claim.git_url = Some("https://oauth2:claim-git-secret@example.test/a/b.git".into());
        for text in [format!("{claim:?}"), format!("{claim:#?}")] {
            assert!(!text.contains("mcp-header-secret"), "{text}");
            assert!(!text.contains("mcp-url-secret"), "{text}");
            assert!(!text.contains("claim-git-secret"), "{text}");
        }
    }

    #[test]
    fn startup_request_matches_contract() {
        let got = serde_json::to_value(StartupRequest {
            pending_task_ids: vec![3, 7],
        })
        .unwrap();
        assert_eq!(
            got,
            contract(include_str!("../contract/startup-request.json"))
        );
    }

    #[test]
    fn masked_hides_credentials_in_all_text_fields() {
        let secret = "https://oauth2:tok123@host/x.git";
        let req = ResultRequest {
            worker_id: "w-1".into(),
            status: "FAILED".into(),
            markdown_result: Some(format!("a {secret}")),
            subtasks_json: Some(format!("b {secret}")),
            claude_log: Some(format!("c {secret}")),
            duration_ms: Some(1),
            failure_reason: Some(format!("d {secret}")),
            usage: None,
            ..ResultRequest::default()
        }
        .masked();
        let text = serde_json::to_string(&req).unwrap();
        assert!(!text.contains("tok123"), "{text}");
        assert_eq!(
            req.markdown_result.as_deref(),
            Some("a https://***@host/x.git")
        );
        assert_eq!(
            req.failure_reason.as_deref(),
            Some("d https://***@host/x.git")
        );
    }

    #[test]
    fn masked_keeps_absent_fields_absent() {
        let masked = ok_request().masked();
        assert_eq!(masked.claude_log, None);
        assert_eq!(masked, ok_request());
    }

    // ---- deploy ----

    #[test]
    fn claim_deploy_deserializes() {
        let claim: TaskClaim =
            serde_json::from_str(include_str!("../contract/claim-deploy.json")).unwrap();
        assert_eq!(claim.kind, "DEPLOY");
        assert_eq!(claim.head_branch.as_deref(), Some("feature/x"));
        assert_eq!(
            claim.head_sha.as_deref(),
            Some("0123456789abcdef0123456789abcdef01234567")
        );
        assert_eq!(claim.env_vars.len(), 2);
        assert_eq!(claim.env_vars[0].key, "APP_MODE");
        assert_eq!(claim.env_vars[0].value, "dev");
        assert!(!claim.env_vars[0].secret);
        assert_eq!(claim.env_vars[1].key, "DB_PASSWORD");
        assert!(claim.env_vars[1].secret);
        let prebuild = claim.prebuild.unwrap();
        assert_eq!(prebuild.command, "mvn -o -q package");
        assert_eq!(prebuild.artifact, "target/*.war");
        assert_eq!(prebuild.toolchain.as_deref(), Some("jdk8-maven"));
        assert_eq!(claim.deploy_overrides, None);
    }

    #[test]
    fn claim_overrides_keep_entry_order() {
        let claim: TaskClaim =
            serde_json::from_str(include_str!("../contract/claim-deploy-overrides.json")).unwrap();
        let o = claim.deploy_overrides.unwrap();
        assert_eq!(o.error, None);
        assert_eq!(
            o.summary.as_deref(),
            Some("netis@db.example.test:3306/netis")
        );
        assert_eq!(o.env.len(), 2);
        assert_eq!(o.env[0].key, "SPRING_DATASOURCE_URL");
        assert!(o.env[1].secret);
        assert_eq!(o.files.len(), 1);
        assert_eq!(o.files[0].path, "WEB-INF/classes/app.properties");
        // "jdbc.username" comes before "jdbc.url" in the file; a sorted map would swap them
        assert_eq!(
            o.files[0].entries,
            [
                ("jdbc.username".to_string(), "netis".to_string()),
                (
                    "jdbc.url".to_string(),
                    "jdbc:mysql://db.example.test:3306/netis".to_string()
                ),
            ]
        );
    }

    #[test]
    fn claim_override_error_deserializes() {
        let claim: TaskClaim =
            serde_json::from_str(include_str!("../contract/claim-deploy-override-error.json"))
                .unwrap();
        let o = claim.deploy_overrides.unwrap();
        assert_eq!(
            o.error.as_deref(),
            Some("배포 덮어쓰기 준비 실패: IllegalStateException")
        );
        assert!(o.env.is_empty());
        assert!(o.files.is_empty());
        assert_eq!(o.summary, None);
    }

    #[test]
    fn claim_undeploy_deserializes() {
        let claim: TaskClaim =
            serde_json::from_str(include_str!("../contract/claim-undeploy.json")).unwrap();
        assert_eq!(claim.kind, "UNDEPLOY");
        assert_eq!(claim.id, 9000001);
        assert!(claim.env_vars.is_empty());
        assert_eq!(claim.prebuild, None);
        assert_eq!(claim.head_branch.as_deref(), Some("feature/x"));
    }

    #[test]
    fn claim_without_deploy_fields_still_deserializes() {
        let claim: TaskClaim =
            serde_json::from_str(include_str!("../contract/claim-analysis.json")).unwrap();
        assert!(claim.env_vars.is_empty());
        assert_eq!(claim.head_sha, None);
        let claim: TaskClaim = serde_json::from_value(json!({
            "id": 2, "kind": "DEPLOY", "envVars": null,
            "deployOverrides": {"env": null, "files": [{"path": null, "entries": null}]}
        }))
        .unwrap();
        assert!(claim.env_vars.is_empty());
        let o = claim.deploy_overrides.unwrap();
        assert!(o.env.is_empty());
        assert_eq!(o.files[0].path, "");
        assert!(o.files[0].entries.is_empty());
    }

    #[test]
    fn result_deployed_matches_contract() {
        let got = serde_json::to_value(ResultRequest::deployed(
            "w-1",
            "https://task-9000001.example.test",
            "0123456789ab",
            19001,
            "netis-task-9000001:0123456",
            123456,
            "[기존 Dockerfile 사용]\n[containerPort=8080]\n",
            Some("0123456789abcdef0123456789abcdef01234567"),
        ))
        .unwrap();
        assert_eq!(
            got,
            contract(include_str!("../contract/result-deployed.json"))
        );
        // no built sha known: the key is left out
        let got = serde_json::to_value(ResultRequest::deployed(
            "w-1", "u", "c", 1, "i", 1, "l", None,
        ))
        .unwrap();
        assert!(got.get("headSha").is_none(), "{got}");
    }

    #[test]
    fn result_deploy_failed_matches_contract() {
        let got = serde_json::to_value(ResultRequest::deploy_failed(
            "w-1",
            "docker build 실패 (exit=1)",
            "$ docker build -t netis-task-9000001:0123456 .\n",
        ))
        .unwrap();
        assert_eq!(
            got,
            contract(include_str!("../contract/result-deploy-failed.json"))
        );
    }

    #[test]
    fn result_undeployed_matches_contract() {
        let got = serde_json::to_value(ResultRequest::undeployed(
            "w-1",
            "container netis-task-9000001 중지/제거",
        ))
        .unwrap();
        assert_eq!(
            got,
            contract(include_str!("../contract/result-undeployed.json"))
        );
    }

    #[test]
    fn masked_also_masks_deploy_log() {
        let req = ResultRequest::deploy_failed("w", "r", "pull https://oauth2:log-secret@h/x.git")
            .masked();
        assert_eq!(req.deploy_log.as_deref(), Some("pull https://***@h/x.git"));
    }

    #[test]
    fn deploy_log_chunk_matches_contract() {
        let got = serde_json::to_value(DeployLogChunk {
            seq: 3,
            content: "Step 1/5 : FROM tomcat:9\n".into(),
        })
        .unwrap();
        assert_eq!(
            got,
            contract(include_str!("../contract/deploy-log-chunk.json"))
        );
    }

    #[test]
    fn active_tasks_deserialize_unknown_status() {
        let tasks: Vec<ActiveTask> =
            serde_json::from_str(include_str!("../contract/active-worktree-tasks.json")).unwrap();
        assert_eq!(tasks.len(), 2);
        assert_eq!(tasks[0].id, 5);
        assert_eq!(tasks[0].status, "DEPLOYING");
        let tasks: Vec<ActiveTask> =
            serde_json::from_value(json!([{"id": 7, "status": "SOMETHING_NEW", "extra": 1}]))
                .unwrap();
        assert_eq!(tasks[0].status, "SOMETHING_NEW");
    }

    #[test]
    fn debug_never_shows_env_values_or_override_entries() {
        let mut claim: TaskClaim =
            serde_json::from_str(include_str!("../contract/claim-deploy-overrides.json")).unwrap();
        claim.env_vars.push(EnvVar {
            key: "PLAIN".into(),
            value: "plain-env-value-77".into(),
            secret: false,
        });
        let overrides = claim.deploy_overrides.clone().unwrap();
        let var = claim.env_vars[1].clone();
        let file = overrides.files[0].clone();
        let printed = [
            format!("{claim:?}"),
            format!("{claim:#?}"),
            format!("{var:?}"),
            format!("{var:#?}"),
            format!("{overrides:?}"),
            format!("{overrides:#?}"),
            format!("{file:?}"),
            format!("{file:#?}"),
        ];
        for text in printed {
            for hidden in ["fake-password-123", "plain-env-value-77", "jdbc:mysql"] {
                assert!(!text.contains(hidden), "{hidden} leaked: {text}");
            }
            // names stay visible for troubleshooting
            assert!(
                text.contains("PASSWORD") || text.contains("jdbc.url"),
                "{text}"
            );
        }
        assert!(format!("{file:?}").contains("jdbc.username"));
        assert!(format!("{var:?}").contains("DB_PASSWORD"));
    }
}
