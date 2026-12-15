//! Values shared with the Java side, embedded from `worker-rs/contract/`.

use serde::Deserialize;
use std::collections::BTreeMap;
use std::sync::OnceLock;

pub const ANALYSIS_PROMPT: &str = include_str!("../contract/analysis-prompt.txt");
pub const DOCKERFILE_PROMPT: &str = include_str!("../contract/dockerfile-prompt.txt");
const CONSTANTS_JSON: &str = include_str!("../contract/constants.json");
const DEPLOY_TEXTS_JSON: &str = include_str!("../contract/deploy-texts.json");
const CLOSE_TEXTS_JSON: &str = include_str!("../contract/close-texts.json");
const PATCH_TEXTS_JSON: &str = include_str!("../contract/patch-texts.json");
const PATCH_CONSTANTS_JSON: &str = include_str!("../contract/patch-constants.json");

/// Task kinds this program can process.
pub const IMPLEMENTED_KINDS: &[&str] = &["ANALYSIS", "DEPLOY", "UNDEPLOY", "CLOSE"];

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Constants {
    secret_env_names: Vec<String>,
    task_statuses: BTreeMap<String, String>,
    kinds: Vec<String>,
    deploy_defaults: DeployDefaults,
    deploy_override_container_dir: String,
    image_dir_artifact: String,
}

/// Defaults of the deploy settings (`WorkerProperties.Deploy`, `PrebuildProperties`).
#[derive(Deserialize, Debug, Clone, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct DeployDefaults {
    pub port_range: String,
    pub default_port: u16,
    pub build_timeout_minutes: u64,
    pub dockerfile_timeout_minutes: u64,
    pub prebuild_timeout_minutes: u64,
    pub healthcheck_seconds: u64,
    pub readiness_seconds: u64,
    pub readiness_path: String,
    pub public_network: String,
}

/// Fixed Korean texts the deploy flow sends to claude or appends to Dockerfiles. Some rules keep
/// sentinel placeholders (`%s`, `{staged}`, `{artifact}`) the caller fills in.
#[derive(Deserialize, Debug, Clone, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct DeployTexts {
    pub rules: DeployRules,
    pub blocks: DeployBlocks,
    pub startup_failure_markers: Vec<String>,
}

#[derive(Deserialize, Debug, Clone, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct DeployRules {
    pub no_build: String,
    pub config_override: String,
    pub regenerate: String,
    pub prebuild_section: String,
}

#[derive(Deserialize, Debug, Clone, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct DeployBlocks {
    pub java_locale: String,
    pub artifact_copy: String,
    pub config_override_tomcat7: String,
    pub config_override_tomcat8: String,
    pub dockerignore_prebuild: String,
}

fn constants() -> &'static Constants {
    static C: OnceLock<Constants> = OnceLock::new();
    C.get_or_init(|| {
        serde_json::from_str(CONSTANTS_JSON).expect("embedded constants.json is valid")
    })
}

pub fn deploy_defaults() -> &'static DeployDefaults {
    &constants().deploy_defaults
}

/// Container directory the override files are copied to (no trailing slash).
pub fn deploy_override_container_dir() -> &'static str {
    &constants().deploy_override_container_dir
}

/// Image directory the delivery artifact is copied to (no trailing slash).
pub fn image_dir_artifact() -> &'static str {
    &constants().image_dir_artifact
}

pub fn deploy_texts() -> &'static DeployTexts {
    static T: OnceLock<DeployTexts> = OnceLock::new();
    T.get_or_init(|| {
        serde_json::from_str(DEPLOY_TEXTS_JSON).expect("embedded deploy-texts.json is valid")
    })
}

/// Fixed Korean texts of the close flow (`close-texts.json`): the step labels in failure reasons
/// and every literal fragment of the Java closers, each with its source file and how often it
/// occurs there.
#[derive(Deserialize, Debug, Clone, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct CloseTexts {
    pub step_labels: Vec<String>,
    pub fragments: Vec<CloseFragment>,
}

#[derive(Deserialize, Debug, Clone, PartialEq)]
pub struct CloseFragment {
    pub file: String,
    pub text: String,
    pub count: u32,
}

pub fn close_texts() -> &'static CloseTexts {
    static T: OnceLock<CloseTexts> = OnceLock::new();
    T.get_or_init(|| {
        serde_json::from_str(CLOSE_TEXTS_JSON).expect("embedded close-texts.json is valid")
    })
}

/// The steps a close failure reason is labelled with, in the order of `close-texts.json`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum StepLabel {
    Merge,
    Undeploy,
    BranchDelete,
    RetargetBeforeDelete,
    NoteGenerate,
    NoteSave,
}

impl StepLabel {
    pub const ALL: [StepLabel; 6] = [
        StepLabel::Merge,
        StepLabel::Undeploy,
        StepLabel::BranchDelete,
        StepLabel::RetargetBeforeDelete,
        StepLabel::NoteGenerate,
        StepLabel::NoteSave,
    ];

    /// The label text (`병합`, `배포 중지`, ...) from the contract file.
    pub fn text(self) -> &'static str {
        &close_texts().step_labels[self as usize]
    }
}

/// Whether `text` is a close text of the contract (exact match).
pub fn has_close_text(text: &str) -> bool {
    close_texts().fragments.iter().any(|f| f.text == text)
}

/// The contract's copy of a close text. Never panics: a text the contract does not have comes
/// back unchanged, so a typo on a rare failure branch cannot lose the real reason. Tests check
/// the literals the code uses with [`has_close_text`].
pub fn close_text(text: &str) -> &str {
    close_texts()
        .fragments
        .iter()
        .find(|f| f.text == text)
        .map(|f| f.text.as_str())
        .unwrap_or(text)
}

/// Fixed texts of the close partial patch (`patch-texts.json`): every literal fragment of the Java patch code, each
/// with its source file and how often it occurs there (same shape as the close texts).
#[derive(Deserialize, Debug, Clone, PartialEq)]
pub struct PatchTexts {
    pub fragments: Vec<CloseFragment>,
}

pub fn patch_texts() -> &'static PatchTexts {
    static T: OnceLock<PatchTexts> = OnceLock::new();
    T.get_or_init(|| {
        serde_json::from_str(PATCH_TEXTS_JSON).expect("embedded patch-texts.json is valid")
    })
}

/// Whether `text` is a patch text of the contract (exact match).
pub fn has_patch_text(text: &str) -> bool {
    patch_texts().fragments.iter().any(|f| f.text == text)
}

/// The contract's copy of a patch text. Never panics: a text the contract does not have comes back unchanged, like
/// [`close_text`]. Tests check the literals the code uses with [`has_patch_text`].
pub fn patch_text(text: &str) -> &str {
    patch_texts()
        .fragments
        .iter()
        .find(|f| f.text == text)
        .map(|f| f.text.as_str())
        .unwrap_or(text)
}

/// Values of the close partial patch shared with Java (`patch-constants.json`): defaults of
/// `ClosePatchWorkerProperties`, the cut limits of the failure reasons, fetch depths, folder and zip entry names.
#[derive(Deserialize, Debug, Clone, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct PatchConstants {
    /// `ClosePatchWorkerProperties.DEFAULT_IGNORE`.
    pub ignore_default: Vec<String>,
    pub upload_timeout_seconds: u64,
    pub keep_manifests: usize,
    /// UTF-16 units of a build output tail kept in a failure reason.
    pub reason_tail_units: usize,
    /// UTF-16 units of an exception message kept in a failure reason.
    pub detail_units: usize,
    pub sha_depth: u32,
    pub branch_depth: u32,
    pub manifests_dir: String,
    pub work_dir: String,
    pub env_ignore: String,
    pub env_upload_timeout: String,
    pub zip_info_entry: String,
    pub zip_deleted_entry: String,
    pub zip_patch_prefix: String,
}

pub fn patch_constants() -> &'static PatchConstants {
    static C: OnceLock<PatchConstants> = OnceLock::new();
    C.get_or_init(|| {
        serde_json::from_str(PATCH_CONSTANTS_JSON).expect("embedded patch-constants.json is valid")
    })
}

/// Env names removed from child processes and never logged.
pub fn secret_env_names() -> &'static [String] {
    &constants().secret_env_names
}

/// Korean display name of a task status constant (`COMPLETED` -> `분석완료`).
pub fn status_ko(name: &str) -> Option<&'static str> {
    constants().task_statuses.get(name).map(String::as_str)
}

/// Every task kind the server knows.
pub fn known_kinds() -> &'static [String] {
    &constants().kinds
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn secret_names_include_worker_api_key() {
        assert!(secret_env_names().iter().any(|n| n == "WORKER_API_KEY"));
    }

    #[test]
    fn status_ko_completed_is_분석완료() {
        assert_eq!(status_ko("COMPLETED"), Some("분석완료"));
        assert_eq!(status_ko("NOPE"), None);
    }

    /// `analysis.rs` hard-codes these two status names in every result it builds.
    #[test]
    fn status_names_used_by_analysis_exist() {
        assert!(status_ko("FAILED").is_some());
        assert!(status_ko("COMPLETED").is_some());
    }

    #[test]
    fn prompt_has_all_placeholders() {
        for p in [
            "{github_repo}",
            "{github_branch}",
            "{commit_sha}",
            "{title}",
            "{description}",
        ] {
            assert!(ANALYSIS_PROMPT.contains(p), "missing {p}");
        }
    }

    #[test]
    fn embedded_contract_text_has_no_carriage_return() {
        assert!(!ANALYSIS_PROMPT.contains('\r'));
        assert!(!CONSTANTS_JSON.contains('\r'));
    }

    #[test]
    fn deploy_texts_are_complete() {
        let t = deploy_texts();
        assert!(t.rules.regenerate.contains("%s"));
        assert!(t.rules.prebuild_section.contains("{staged}"));
        assert!(t.rules.prebuild_section.contains("{artifact}"));
        assert_eq!(t.startup_failure_markers.len(), 6);
        assert!(!t.blocks.java_locale.is_empty());
        assert!(!t.blocks.config_override_tomcat7.is_empty());
        assert!(!t.blocks.config_override_tomcat8.is_empty());
    }

    #[test]
    fn dockerfile_prompt_has_placeholders_and_no_cr() {
        assert!(DOCKERFILE_PROMPT.contains("{github_repo}"));
        assert!(DOCKERFILE_PROMPT.contains("{branch}"));
        assert!(!DOCKERFILE_PROMPT.contains('\r'));
        assert!(!DEPLOY_TEXTS_JSON.contains('\r'));
    }

    #[test]
    fn deploy_defaults_and_dirs_load() {
        let d = deploy_defaults();
        assert_eq!(d.port_range, "19000-19099");
        assert_eq!(d.default_port, 8080);
        assert_eq!(deploy_override_container_dir(), "/opt/netis-override");
        assert_eq!(image_dir_artifact(), "/opt/netis-artifact");
    }

    #[test]
    fn implemented_kinds_are_analysis_deploy_undeploy_and_close() {
        assert_eq!(
            IMPLEMENTED_KINDS,
            ["ANALYSIS", "DEPLOY", "UNDEPLOY", "CLOSE"]
        );
    }

    #[test]
    fn implemented_kinds_are_known() {
        for k in IMPLEMENTED_KINDS {
            assert!(known_kinds().iter().any(|n| n == k));
        }
    }

    #[test]
    fn patch_texts_and_constants_load() {
        assert!(!PATCH_TEXTS_JSON.contains('\r'));
        assert!(!PATCH_CONSTANTS_JSON.contains('\r'));
        assert!(patch_texts().fragments.len() > 40);
        assert!(has_patch_text("single:war"));
        assert!(!has_patch_text("single:ear"));
        let c = patch_constants();
        assert_eq!(
            c.ignore_default,
            ["META-INF/MANIFEST.MF", "META-INF/maven/**"]
        );
        assert_eq!(c.env_ignore, "CLOSE_PATCH_IGNORE");
        assert_eq!(c.reason_tail_units, 1500);
        assert_eq!(c.detail_units, 300);
    }
}
