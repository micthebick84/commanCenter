//! Close note: prompt, folder decision, text cleaning, metadata and the vault writer, replayed
//! against the Java cases (`contract/cases/close-note-*.json`, `close-folder.json`, written by
//! `WorkerRsCloseCasesTest`; never edited here) with temporary vaults and a fake claude only.
//!
//! Claim JSON is parsed from the case TEXT (`Box<RawValue>`), never through `serde_json::Value`,
//! so the scale of a cost (`0.4200`) survives, as it does for a claim read from the HTTP body.
//!
//! Rust deviations from Java (all listed in the task report):
//! - ruling F6/F7: a failure reason is masked (URL credentials and bare tokens) BEFORE it is cut,
//!   so folder-pick error texts are compared through `mask_note`; the one case that records Java
//!   leaking half a credential (`...cut-in-half-at-300`) is skipped by name and covered by
//!   `claude_failure_reason_is_masked_before_the_cut`;
//! - Rust has no exception class names, only the message is compared.

mod common;

use common::TempDir;
use netis_worker_rs::contract::has_close_text;
use netis_worker_rs::dto::{ArtifactInfo, CloseUsageLine, DecimalText, TaskClaim};
use netis_worker_rs::mask::mask_note;
use netis_worker_rs::note::{self, NoteMeta};
use serde::Deserialize;
use serde_json::Value;
use serde_json::value::RawValue;
use sha2::{Digest, Sha256};
use std::fs;
use std::path::Path;

const CASES: &str = concat!(env!("CARGO_MANIFEST_DIR"), "/contract/cases/");

#[derive(Deserialize)]
struct Case {
    name: String,
    input: Box<RawValue>,
    expected: Box<RawValue>,
}

fn load_cases(file: &str, expected_count: usize) -> Vec<Case> {
    let path = format!("{CASES}{file}");
    let raw = fs::read_to_string(&path).unwrap_or_else(|e| panic!("read {path}: {e}"));
    let cases: Vec<Case> =
        serde_json::from_str(&raw).unwrap_or_else(|e| panic!("parse {path}: {e}"));
    assert!(!cases.is_empty(), "{file}: no cases");
    assert_eq!(cases.len(), expected_count, "{file}: case count");
    cases
}

fn input_value(c: &Case) -> Value {
    serde_json::from_str(c.input.get()).expect("case input is JSON")
}

fn expected_value(c: &Case) -> Value {
    serde_json::from_str(c.expected.get()).expect("case expected is JSON")
}

fn opt(v: &Value) -> Option<String> {
    v.as_str().map(str::to_string)
}

// ---- long expected texts are stored as a summary ----

fn summary(s: &str) -> Value {
    let units: Vec<u16> = s.encode_utf16().collect();
    let mut end = units.len().min(30);
    if end < units.len() && (0xD800..0xDC00).contains(&units[end - 1]) {
        end -= 1;
    }
    let mut start = units.len().saturating_sub(30);
    if start > 0 && (0xDC00..0xE000).contains(&units[start]) {
        start += 1;
    }
    let hash: String = Sha256::digest(s.as_bytes())
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect();
    serde_json::json!({
        "lengthUtf16": units.len(),
        "firstUtf16Max30": String::from_utf16(&units[..end]).unwrap(),
        "lastUtf16Max30": String::from_utf16(&units[start..]).unwrap(),
        "sha256Utf8": hash,
    })
}

// ---- prompt ----

#[derive(Deserialize)]
struct RenderInput {
    template: Option<String>,
    task: TaskClaim,
    #[serde(rename = "mergeSha")]
    merge_sha: Option<String>,
}

#[test]
fn prompt_render_cases_replay() {
    let cases = load_cases("close-note-prompt-render.json", 27);
    let mut summarized = 0;
    for c in &cases {
        let input: RenderInput = serde_json::from_str(c.input.get()).expect(&c.name);
        let got = note::render_prompt_with_template(
            input.template.as_deref(),
            &input.task,
            input.merge_sha.as_deref(),
        );
        match expected_value(c) {
            Value::String(want) => assert_eq!(got, want, "{}", c.name),
            summary_want => {
                summarized += 1;
                assert_eq!(summary(&got), summary_want, "{}", c.name);
            }
        }
        if input.template.is_none() {
            // the one-argument form of the brief is the default template
            assert_eq!(
                note::render_prompt(&input.task, input.merge_sha.as_deref()),
                got,
                "{}",
                c.name
            );
        }
    }
    assert_eq!(summarized, 2, "summarized long prompts");
}

#[test]
fn prompt_contract_file_is_the_default_template() {
    let file = fs::read_to_string(format!(
        "{}/contract/close-note-prompt.txt",
        env!("CARGO_MANIFEST_DIR")
    ))
    .unwrap();
    assert_eq!(
        note::DEFAULT_TEMPLATE.replace("\r\n", "\n"),
        file.replace("\r\n", "\n")
    );
}

// ---- decimal text (the usage cost) ----

#[test]
fn decimal_text_prints_like_java_big_decimal() {
    let java = |json: &str| {
        let line: CloseUsageLine =
            serde_json::from_str(&format!("{{\"costUsd\":{json}}}")).unwrap();
        line.cost_usd.unwrap().java_string()
    };
    assert_eq!(java("0.4200"), "0.4200");
    assert_eq!(java("2"), "2");
    assert_eq!(java("3.00"), "3.00");
    assert_eq!(java("0.10"), "0.10");
    assert_eq!(java("0.000123"), "0.000123");
    assert_eq!(java("0.0000001"), "1E-7");
    assert_eq!(java("1e3"), "1E+3");
    assert_eq!(java("1.5E2"), "1.5E+2");
    assert_eq!(java("12e-1"), "1.2");
    assert_eq!(java("-0.50"), "-0.50");
    assert_eq!(java("-0.0"), "0.0");
    assert_eq!(java("0"), "0");
    assert_eq!(java("100"), "100");
}

#[test]
fn decimal_text_accepts_null_and_absent_and_rejects_non_numbers() {
    let absent: CloseUsageLine = serde_json::from_str("{}").unwrap();
    assert_eq!(absent.cost_usd, None);
    let null: CloseUsageLine = serde_json::from_str(r#"{"costUsd":null}"#).unwrap();
    assert_eq!(null.cost_usd, None);
    for bad in [r#""0.4""#, "true", "[1]", r#"{"a":1}"#] {
        let r = serde_json::from_str::<CloseUsageLine>(&format!("{{\"costUsd\":{bad}}}"));
        assert!(r.is_err(), "{bad} must be rejected");
    }
    // text kept as written (scale intact) when read from a string, number text when read from a Value
    let line: CloseUsageLine = serde_json::from_str(r#"{"costUsd":0.4200}"#).unwrap();
    assert_eq!(
        line.cost_usd.as_ref().map(DecimalText::as_str),
        Some("0.4200")
    );
    let line: CloseUsageLine = serde_json::from_value(serde_json::json!({"costUsd": 1.5})).unwrap();
    assert_eq!(line.cost_usd.unwrap().java_string(), "1.5");
}

// ---- clean / mask ----

#[test]
fn clean_cases_replay() {
    let cases = load_cases("close-note-clean.json", 22);
    let (mut cleaned, mut masked, mut skipped_null) = (0, 0, 0);
    for c in &cases {
        let input = input_value(c);
        match input["fn"].as_str().unwrap() {
            "clean" => {
                cleaned += 1;
                let body = input["body"].as_str().unwrap_or("");
                assert_eq!(
                    Value::String(note::clean(body)),
                    expected_value(c),
                    "{}",
                    c.name
                );
            }
            "maskSecrets" => match input["text"].as_str() {
                Some(text) => {
                    masked += 1;
                    assert_eq!(
                        Value::String(mask_note(text)),
                        expected_value(c),
                        "{}",
                        c.name
                    );
                }
                None => {
                    // Rust has no null text
                    assert_eq!(expected_value(c), Value::Null);
                    skipped_null += 1;
                }
            },
            other => panic!("unknown fn {other}"),
        }
    }
    assert_eq!((cleaned, masked, skipped_null), (20, 1, 1));
}

#[test]
fn note_text_masks_bare_tokens() {
    let token = "ghp_FAKEFAKEFAKEFAKEFAKEFAKE";
    assert_eq!(note::clean(&format!("a {token} b")), "a *** b");
    let vault = TempDir::new("note-bare");
    let mut m = meta(1, "토큰", Some("0123456789"));
    m.pr_url = Some(format!("https://u:pw@gitlab.example.test/x?t={token}"));
    m.artifact_line = Some(format!("산출물: x {token}"));
    note::write(
        vault.path(),
        "HamonSoft/a",
        "HamonSoft/p",
        &m,
        &format!("본문 {token}"),
        date(2026, 12, 1),
    )
    .unwrap();
    for (path, text) in all_files(vault.path()) {
        assert!(!text.contains(token), "{path} leaked a token");
        assert!(!text.contains("pw@"), "{path} leaked URL credentials");
    }
}

// ---- meta ----

#[derive(Deserialize)]
struct MetaInput {
    task: TaskClaim,
    #[serde(rename = "mergeSha")]
    merge_sha: Option<String>,
    uploaded: Option<ArtifactInfo>,
}

fn meta_json(m: &NoteMeta) -> Value {
    serde_json::json!({
        "taskId": m.task_id,
        "title": if m.title.is_empty() { Value::Null } else { Value::String(m.title.clone()) },
        "prUrl": m.pr_url,
        "mergeCommitSha": m.merge_commit_sha,
        "artifact": m.artifact,
        "artifactLine": m.artifact_line,
        "branchKept": m.branch_kept,
    })
}

#[test]
fn note_meta_cases_replay() {
    let cases = load_cases("close-note-meta.json", 31);
    for c in &cases {
        let input: MetaInput = serde_json::from_str(c.input.get()).expect(&c.name);
        let got = note::meta(
            &input.task,
            input.merge_sha.as_deref(),
            input.uploaded.as_ref(),
        );
        assert_eq!(meta_json(&got), expected_value(c), "{}", c.name);
    }
}

#[test]
fn artifact_size_rounds_half_up_to_one_decimal() {
    let task: TaskClaim =
        serde_json::from_str(r#"{"id":1,"kind":"CLOSE","headSha":"abcdef0123"}"#).unwrap();
    let line = |size: u64| {
        let up = ArtifactInfo {
            name: "a.zip".into(),
            size_bytes: size,
            sha256: "0".repeat(64),
        };
        note::meta(&task, None, Some(&up)).artifact_line.unwrap()
    };
    // exact ties (k / 4 MB): Java %.1f rounds up, not to even
    assert_eq!(line(262_144), "산출물: a.zip (0.3 MB, 배포 커밋 abcdef0)");
    assert_eq!(line(786_432), "산출물: a.zip (0.8 MB, 배포 커밋 abcdef0)");
    assert_eq!(line(1_310_720), "산출물: a.zip (1.3 MB, 배포 커밋 abcdef0)");
    assert_eq!(line(2_621_440), "산출물: a.zip (2.5 MB, 배포 커밋 abcdef0)");
    assert_eq!(
        line(10_485_760 - 1),
        "산출물: a.zip (10.0 MB, 배포 커밋 abcdef0)"
    );
    assert_eq!(
        line(1_048_576 * 10 - 52_429),
        "산출물: a.zip (9.9 MB, 배포 커밋 abcdef0)"
    );
}

// ---- writer ----

fn date(y: i32, m: u8, d: u8) -> time::Date {
    time::Date::from_calendar_date(y, time::Month::try_from(m).unwrap(), d).unwrap()
}

fn parse_date(text: &str) -> time::Date {
    let p: Vec<&str> = text.split('-').collect();
    date(
        p[0].parse().unwrap(),
        p[1].parse().unwrap(),
        p[2].parse().unwrap(),
    )
}

fn meta(task_id: i64, title: &str, merge: Option<&str>) -> NoteMeta {
    NoteMeta {
        task_id,
        title: title.to_string(),
        pr_url: Some("https://gitlab.example.test/acme/widgets/-/merge_requests/7".into()),
        merge_commit_sha: merge.map(str::to_string),
        artifact: None,
        artifact_line: None,
        branch_kept: None,
    }
}

/// Every file under `root` as (relative path with `/`, text), sorted by UTF-16 path order.
fn all_files(root: &Path) -> Vec<(String, String)> {
    fn walk(dir: &Path, root: &Path, out: &mut Vec<(String, String)>) {
        for e in fs::read_dir(dir).unwrap() {
            let p = e.unwrap().path();
            if p.is_dir() {
                walk(&p, root, out);
            } else {
                let rel = p
                    .strip_prefix(root)
                    .unwrap()
                    .components()
                    .map(|c| c.as_os_str().to_string_lossy().into_owned())
                    .collect::<Vec<_>>()
                    .join("/");
                out.push((rel, String::from_utf8(fs::read(&p).unwrap()).unwrap()));
            }
        }
    }
    let mut out = Vec::new();
    walk(root, root, &mut out);
    out.sort_by(|a, b| a.0.encode_utf16().cmp(b.0.encode_utf16()));
    out
}

fn meta_from_json(m: &Value) -> NoteMeta {
    NoteMeta {
        task_id: m["taskId"].as_i64().unwrap(),
        title: m["title"].as_str().unwrap_or("").to_string(),
        pr_url: opt(&m["prUrl"]),
        merge_commit_sha: opt(&m["mergeCommitSha"]),
        artifact: opt(&m["artifact"]),
        artifact_line: opt(&m["artifactLine"]),
        branch_kept: opt(&m["branchKept"]),
    }
}

#[test]
fn writer_and_slug_cases_replay() {
    let cases = load_cases("close-note-writer.json", 61);
    let (mut writes, mut slugs) = (0, 0);
    for c in &cases {
        let input = input_value(c);
        let want = expected_value(c);
        match input["fn"].as_str().unwrap() {
            "slug" => {
                slugs += 1;
                let title = input["title"].as_str().unwrap_or("");
                assert_eq!(Value::String(note::slug(title)), want, "{}", c.name);
            }
            "write" => {
                writes += 1;
                let vault = TempDir::new("note-writer");
                for seed in input["seed"].as_array().unwrap() {
                    let path = vault.path().join(seed[0].as_str().unwrap());
                    fs::create_dir_all(path.parent().unwrap()).unwrap();
                    fs::write(&path, seed[1].as_str().unwrap()).unwrap();
                }
                let mut results = Vec::new();
                for call in input["calls"].as_array().unwrap() {
                    let folder = call["noteFolder"].as_str().unwrap();
                    let progress = call["progressFolder"].as_str().unwrap_or(folder);
                    let body = call["body"].as_str().unwrap_or("");
                    let r = note::write(
                        vault.path(),
                        folder,
                        progress,
                        &meta_from_json(&call["meta"]),
                        body,
                        parse_date(call["date"].as_str().unwrap()),
                    );
                    results.push(match r {
                        Ok(w) => Value::String(w.relative_path),
                        Err(message) => serde_json::json!({"error": message}),
                    });
                }
                // Rust has no exception class names: only the message is compared
                let want_results: Vec<Value> = want["results"]
                    .as_array()
                    .unwrap()
                    .iter()
                    .map(|r| match r.get("error") {
                        Some(e) => serde_json::json!({"error": e}),
                        None => r.clone(),
                    })
                    .collect();
                assert_eq!(results, want_results, "{}: results", c.name);
                let files: Vec<Value> = all_files(vault.path())
                    .into_iter()
                    .map(|(p, t)| serde_json::json!([p, t]))
                    .collect();
                assert_eq!(Value::Array(files), want["files"], "{}: files", c.name);
            }
            other => panic!("unknown fn {other}"),
        }
    }
    assert_eq!((writes, slugs), (42, 19));
}

#[test]
fn rewrite_same_note_overwrites_and_adds_progress_once() {
    let vault = TempDir::new("note-rewrite");
    let m = meta(9000001, "위젯", Some("89abcdef0123"));
    let day = date(2026, 12, 1);
    let first = note::write(
        vault.path(),
        "HamonSoft/w",
        "HamonSoft/p",
        &m,
        "처음 본문",
        day,
    )
    .unwrap();
    let second = note::write(
        vault.path(),
        "HamonSoft/w",
        "HamonSoft/p",
        &m,
        "고친 본문",
        day,
    )
    .unwrap();
    assert_eq!(first.relative_path, second.relative_path);
    let files = all_files(vault.path());
    assert_eq!(files.len(), 2, "{files:?}");
    let note_text = &files
        .iter()
        .find(|f| f.0.starts_with("HamonSoft/w/"))
        .unwrap()
        .1;
    assert!(note_text.contains("고친 본문") && !note_text.contains("처음 본문"));
    let progress = &files
        .iter()
        .find(|f| f.0.starts_with("HamonSoft/p/"))
        .unwrap()
        .1;
    assert_eq!(
        progress.matches("[[위젯-작업9000001-2026-12-01]]").count(),
        1,
        "{progress}"
    );
}

#[test]
fn writer_stays_inside_the_vault() {
    let vault = TempDir::new("note-escape");
    let m = meta(1, "x", None);
    for folder in ["../outside", "HamonSoft/../../outside", "a/../../b"] {
        let r = note::write(
            vault.path(),
            folder,
            "HamonSoft/p",
            &m,
            "b",
            date(2026, 12, 1),
        );
        assert_eq!(
            r.unwrap_err(),
            format!("노트 폴더가 볼트 밖입니다: {folder}")
        );
    }
    assert!(all_files(vault.path()).is_empty());
}

/// Every form of a folder outside the vault is refused, for the note folder and for the progress
/// folder, before anything is written (Java `vault.resolve(folder).normalize()` + `startsWith`).
/// Backslashes and drive letters are path syntax only on Windows: on Linux they are ordinary name
/// characters, so such a folder is a folder inside the vault there (Java alike).
#[test]
fn writer_refuses_every_form_of_escape() {
    let root = TempDir::new("note-escape-forms");
    let vault = root.path().join("vault");
    fs::create_dir_all(&vault).unwrap();
    let outside = root.path().join("outside");
    let absolute = outside.to_str().unwrap().to_string();
    let slashed = absolute.replace('\\', "/");
    // a leading `/` without a drive (Windows: on the drive of the current directory)
    let rooted = match slashed.split_once(':') {
        Some((_, rest)) if cfg!(windows) => rest.to_string(),
        _ => slashed.clone(),
    };
    let mut escaping = vec![absolute, rooted, "../outside".to_string()];
    let backslashed = ["..\\outside", "HamonSoft\\..\\..\\outside"].map(str::to_string);
    let mut inside_on_linux = Vec::new();
    if cfg!(windows) {
        escaping.push(slashed); // `C:/…/outside`: a drive letter and forward slashes
        escaping.extend(backslashed);
    } else {
        inside_on_linux.push("C:/outside".to_string());
        inside_on_linux.extend(backslashed);
    }
    let m = meta(1, "x", None);
    for folder in &escaping {
        // as the note folder
        let r = note::write(&vault, folder, "HamonSoft/p", &m, "b", date(2026, 12, 1));
        assert_eq!(
            r.unwrap_err(),
            format!("노트 폴더가 볼트 밖입니다: {folder}"),
            "note folder {folder:?}"
        );
        // as the progress folder (CLOSE_NOTE_FOLDER), next to a good note folder
        let r = note::write(&vault, "HamonSoft/w", folder, &m, "b", date(2026, 12, 1));
        assert_eq!(
            r.unwrap_err(),
            format!("노트 폴더가 볼트 밖입니다: {folder}"),
            "progress folder {folder:?}"
        );
    }
    assert!(all_files(&vault).is_empty(), "{:?}", all_files(&vault));
    for folder in &inside_on_linux {
        let r = note::write(&vault, folder, folder, &m, "b", date(2026, 12, 1));
        assert!(r.is_ok(), "{folder:?}: {r:?}");
    }
    // nothing was made next to the vault
    let beside: Vec<_> = fs::read_dir(root.path())
        .unwrap()
        .map(|e| e.unwrap().file_name())
        .collect();
    assert_eq!(beside, ["vault"]);
    assert!(!outside.exists());
}

// ---- carry rule: fixed literals come from the contract ----

#[test]
fn fixed_literals_are_contract_texts() {
    for text in note::CONTRACT_LITERALS {
        assert!(has_close_text(text), "not in close-texts.json: {text:?}");
    }
}

// ---- folder decision (needs the fake claude) ----

#[cfg(feature = "test-bins")]
mod folder {
    use super::*;
    use netis_worker_rs::claude::{ClaudeExec, no_tools_command_args};
    use netis_worker_rs::config::{CloseConfig, ClosePatchConfig};
    use netis_worker_rs::mcp::McpSupport;
    use netis_worker_rs::note::StepFailure;
    use std::time::Duration;

    fn exec_for(dir: &TempDir) -> ClaudeExec {
        ClaudeExec {
            cli: env!("CARGO_BIN_EXE_fake-claude").into(),
            mcp: McpSupport::init(
                &dir.path().join("absent.claude.json"),
                &dir.path().join("worker-mcp.json"),
            ),
        }
    }

    fn cfg(note_folder: &str, model: &str) -> CloseConfig {
        CloseConfig {
            vault_dir: None,
            note_folder: note_folder.into(),
            merge_method: "merge".into(),
            note_model: model.into(),
            note_timeout: Duration::from_secs(60),
            artifact_search_dirs: vec![],
            artifact_copy_timeout: Duration::from_secs(60),
            artifact_upload_timeout: Duration::from_secs(60),
            gitlab_token: None,
            github_pat: None,
            test_only_project: None,
            branch_prefix: "netismaker/".into(),
            patch: ClosePatchConfig::default(),
        }
    }

    fn base_env(extra: &[(&str, &str)]) -> Vec<(String, String)> {
        let mut env: Vec<(String, String)> = ["SystemRoot", "PATH"]
            .iter()
            .filter_map(|k| std::env::var(k).ok().map(|v| (k.to_string(), v)))
            .collect();
        env.extend(extra.iter().map(|(k, v)| (k.to_string(), v.to_string())));
        env
    }

    /// What the fake claude was asked to do and what it received.
    struct Run {
        result: Result<note::Resolved, StepFailure>,
        called: bool,
        prompt: String,
        args: Vec<String>,
    }

    /// Runs `resolve_folder` with a fake claude that answers `stdout` (inside a claude envelope
    /// carrying `usage` when given) and exits with `exit`.
    fn run_folder(
        task: &TaskClaim,
        note_folder: &str,
        model: &str,
        dirs: &[String],
        files: &[String],
        claude: Option<(i32, Option<String>, Option<Value>)>,
    ) -> Run {
        run_folder_prepared(
            task,
            note_folder,
            model,
            |_, vault| {
                for d in dirs {
                    fs::create_dir_all(vault.join(d)).unwrap();
                }
                for f in files {
                    let p = vault.join(f);
                    fs::create_dir_all(p.parent().unwrap()).unwrap();
                    fs::write(p, "x").unwrap();
                }
            },
            claude,
        )
    }

    /// [`run_folder`] with the vault (`<dir>/vault`, empty) laid out by `prepare(dir, vault)`.
    fn run_folder_prepared(
        task: &TaskClaim,
        note_folder: &str,
        model: &str,
        prepare: impl FnOnce(&Path, &Path),
        claude: Option<(i32, Option<String>, Option<Value>)>,
    ) -> Run {
        let dir = TempDir::new("note-folder");
        let vault = dir.path().join("vault");
        fs::create_dir_all(&vault).unwrap();
        prepare(dir.path(), &vault);
        let record = dir.path().join("rec.json");
        let out_file = dir.path().join("stdout.bin");
        let mut env = vec![("FAKE_CLAUDE_RECORD", record.to_str().unwrap().to_string())];
        if let Some((exit, stdout, usage)) = &claude {
            let text = stdout.clone().unwrap_or_default();
            let bytes = match usage {
                Some(u) => serde_json::json!({
                    "type": "result",
                    "result": text,
                    "total_cost_usd": u["costUsd"].as_str().unwrap().parse::<f64>().unwrap(),
                    "usage": {
                        "input_tokens": u["inputTokens"],
                        "output_tokens": u["outputTokens"],
                        "cache_creation_input_tokens": u["cacheCreationTokens"],
                        "cache_read_input_tokens": u["cacheReadTokens"],
                    }
                })
                .to_string(),
                None => text,
            };
            fs::write(&out_file, bytes).unwrap();
            env.push((
                "FAKE_CLAUDE_STDOUT_FILE",
                out_file.to_str().unwrap().to_string(),
            ));
            env.push(("FAKE_CLAUDE_EXIT", exit.to_string()));
        }
        let env_refs: Vec<(&str, &str)> = env.iter().map(|(k, v)| (*k, v.as_str())).collect();
        let result = note::resolve_folder_with_env(
            &vault,
            task,
            &cfg(note_folder, model),
            &exec_for(&dir),
            &dir.path().join("work"),
            base_env(&env_refs).into_iter(),
        );
        let (called, prompt, args) = match fs::read_to_string(&record) {
            Ok(raw) => {
                let rec: Value = serde_json::from_str(&raw).unwrap();
                (
                    true,
                    rec["stdin"].as_str().unwrap().to_string(),
                    rec["args"]
                        .as_array()
                        .unwrap()
                        .iter()
                        .map(|a| a.as_str().unwrap().to_string())
                        .collect(),
                )
            }
            Err(_) => (false, String::new(), Vec::new()),
        };
        Run {
            result,
            called,
            prompt,
            args,
        }
    }

    fn usage_json(u: &netis_worker_rs::dto::Usage) -> Value {
        serde_json::json!({
            "costUsd": format!("{}", u.cost_usd),
            "inputTokens": u.input_tokens,
            "outputTokens": u.output_tokens,
            "cacheCreationTokens": u.cache_creation_tokens,
            "cacheReadTokens": u.cache_read_tokens,
        })
    }

    const SKIPPED: &str = "resolve/claude-exit-nonzero-credentials-cut-in-half-at-300";

    #[test]
    fn folder_cases_replay() {
        let cases = load_cases("close-folder.json", 108);
        let (mut replayed, mut skipped) = (0, 0);
        for c in &cases {
            if c.name == SKIPPED {
                // ruling F6 (progress.md): Java cuts at 300 and then masks, leaving half a credential
                // in the failure reason; Rust masks first. Covered by
                // `claude_failure_reason_is_masked_before_the_cut`.
                skipped += 1;
                continue;
            }
            replayed += 1;
            let input = input_value(c);
            let want = expected_value(c);
            let task = serde_json::from_str::<FolderIn>(c.input.get())
                .expect(&c.name)
                .task;
            let model = input["closeNoteModel"].as_str().unwrap();
            assert_eq!(input["pickTimeoutSeconds"], 120, "{}", c.name);
            assert_eq!(note::PICK_TIMEOUT, Duration::from_secs(120), "{}", c.name);
            let claude = input["claude"].as_object().map(|o| {
                (
                    o["exitCode"].as_i64().unwrap() as i32,
                    opt(&o["stdout"]),
                    (!o["usage"].is_null()).then(|| o["usage"].clone()),
                )
            });
            let usage_given = claude.as_ref().is_some_and(|(_, _, u)| u.is_some());
            let strings = |key: &str| -> Vec<String> {
                input[key]
                    .as_array()
                    .unwrap()
                    .iter()
                    .map(|v| v.as_str().unwrap().to_string())
                    .collect()
            };
            let run = run_folder(
                &task,
                input["closeNoteFolder"].as_str().unwrap(),
                model,
                &strings("dirs"),
                &strings("files"),
                claude,
            );
            assert_eq!(
                run.called, want["claudeCalled"],
                "{}: claude called",
                c.name
            );
            if run.called {
                assert_eq!(
                    Value::String(run.prompt.clone()),
                    want["prompt"],
                    "{}: prompt",
                    c.name
                );
                assert_eq!(run.args, no_tools_command_args(model), "{}: args", c.name);
                assert_eq!(want["model"], model, "{}", c.name);
            }
            match (run.result, want.get("error")) {
                (Ok(r), None) => {
                    assert_eq!(
                        Value::String(r.folder),
                        want["folder"],
                        "{}: folder",
                        c.name
                    );
                    assert_eq!(Value::Bool(r.record), want["record"], "{}: record", c.name);
                    assert_eq!(
                        r.usage.as_ref().map(usage_json).unwrap_or(Value::Null),
                        want["usage"],
                        "{}: usage",
                        c.name
                    );
                }
                (Err(f), Some(error)) => {
                    // F6/F7: masked before cut; a raw (non-envelope) stdout reaches Rust with the
                    // final newline Java's mocked adapter does not add
                    let mut message = f.message.clone();
                    if !usage_given && message.ends_with('\n') {
                        message.pop();
                    }
                    assert_eq!(
                        message,
                        mask_note(error.as_str().unwrap()),
                        "{}: error",
                        c.name
                    );
                    assert_eq!(
                        f.usage.as_ref().map(usage_json).unwrap_or(Value::Null),
                        want["usage"],
                        "{}: failure usage",
                        c.name
                    );
                }
                (got, want_error) => panic!("{}: got {got:?}, want error {want_error:?}", c.name),
            }
        }
        assert_eq!((replayed, skipped), (107, 1));
    }

    #[derive(Deserialize)]
    struct FolderIn {
        task: TaskClaim,
    }

    fn claim(json: &str) -> TaskClaim {
        serde_json::from_str(json).unwrap()
    }

    #[test]
    fn folder_claude_failure_carries_usage() {
        let task = claim(
            r#"{"id":1,"kind":"CLOSE","title":"t","githubRepo":"acme/widgets",
                "closeContext":{"repoAlias":"widgets"}}"#,
        );
        let usage = serde_json::json!({"costUsd":"0.05","inputTokens":1200,"outputTokens":30,
            "cacheCreationTokens":400,"cacheReadTokens":800});
        let run = run_folder(
            &task,
            "HamonSoft/netisMaker",
            "sonnet",
            &["HamonSoft/alpha".to_string()],
            &[],
            Some((1, Some("rate limited".into()), Some(usage))),
        );
        let failure = run.result.unwrap_err();
        assert_eq!(
            failure.message,
            "노트 폴더 고르기 실패(exit=1): rate limited"
        );
        let u = failure
            .usage
            .expect("the claude run's usage rides on the failure");
        assert_eq!((u.input_tokens, u.output_tokens), (1200, 30));
        assert_eq!(u.cost_usd, 0.05);
    }

    #[test]
    fn claude_failure_reason_is_masked_before_the_cut() {
        let task = claim(r#"{"id":1,"kind":"CLOSE","closeContext":{"repoAlias":"widgets"}}"#);
        // Java cuts at 300 and masks afterwards: the cut lands inside the credential URL
        let stdout = format!(
            "{}https://oauth2:glpat-FAKEFAKEFAKEFAKE1@gitlab.example.test/x tail",
            "a".repeat(290)
        );
        let run = run_folder(
            &task,
            "HamonSoft/netisMaker",
            "sonnet",
            &["HamonSoft/alpha".to_string()],
            &[],
            Some((5, Some(stdout), None)),
        );
        let message = run.result.unwrap_err().message;
        for leak in ["glpat", "oauth2", "FAKEFAKE"] {
            assert!(!message.contains(leak), "{leak} leaked: {message}");
        }
        assert!(
            message.starts_with("노트 폴더 고르기 실패(exit=5): aaaa"),
            "{message}"
        );
    }

    #[test]
    fn catalog_folder_longer_than_500_units_is_rejected() {
        let long = format!("HamonSoft/{}", "가".repeat(495));
        let task = claim(&format!(
            r#"{{"id":1,"kind":"CLOSE","closeContext":{{"noteFolder":"{long}"}}}}"#
        ));
        let run = run_folder(&task, "HamonSoft/netisMaker", "sonnet", &[], &[], None);
        let failure = run.result.unwrap_err();
        assert!(!run.called);
        assert_eq!(
            failure.message,
            format!(
                "노트: 카탈로그 노트 폴더 값이 잘못됐습니다: {long} (노트 폴더가 너무 깁니다(500자)) — 레포 카탈로그에서 고친 뒤 재시도하세요"
            )
        );
    }

    /// A task whose alias folder is `HamonSoft/widgets`; claude answers `HamonSoft/alpha`, a
    /// folder that is only reachable through the link at the candidate root.
    fn link_root_run(make_link: impl FnOnce(&Path, &Path)) -> Run {
        let task = claim(r#"{"id":1,"kind":"CLOSE","closeContext":{"repoAlias":"widgets"}}"#);
        run_folder_prepared(
            &task,
            "HamonSoft/netisMaker",
            "sonnet",
            |dir, vault| {
                let target = dir.join("elsewhere");
                fs::create_dir_all(target.join("alpha")).unwrap();
                make_link(&target, &vault.join("HamonSoft"));
            },
            Some((0, Some("HamonSoft/alpha".into()), None)),
        )
    }

    /// Java lists the candidate root with `Files.isDirectory(dir, NOFOLLOW_LINKS)`, which is true
    /// for a Windows junction (a folder to Java), so the folders behind it are candidates. Rust
    /// std cannot tell a junction from a symbolic link on Windows, so a link at the root is
    /// followed there.
    #[cfg(windows)]
    #[test]
    fn junction_at_the_candidate_root_is_followed_like_java() {
        let run = link_root_run(|target, link| {
            let status = std::process::Command::new("cmd")
                .args(["/C", "mklink", "/J"])
                .arg(link)
                .arg(target)
                .stdout(std::process::Stdio::null())
                .status()
                .unwrap();
            assert!(status.success(), "mklink /J failed");
        });
        assert!(run.called, "the folders behind the junction are candidates");
        assert!(run.prompt.contains("- HamonSoft/alpha"), "{}", run.prompt);
        let picked = run.result.unwrap();
        assert_eq!(picked.folder, "HamonSoft/alpha");
        assert!(picked.record);
    }

    /// A symbolic link at the candidate root is not followed (Java `NOFOLLOW_LINKS`): no
    /// candidates, so claude is not asked and the alias folder is used.
    #[cfg(unix)]
    #[test]
    fn symlink_at_the_candidate_root_gives_the_alias_folder_like_java() {
        let run = link_root_run(|target, link| std::os::unix::fs::symlink(target, link).unwrap());
        assert!(!run.called, "claude must not be asked: {}", run.prompt);
        let picked = run.result.unwrap();
        assert_eq!(picked.folder, "HamonSoft/widgets");
        assert!(picked.record);
        assert_eq!(picked.usage, None);
    }

    #[test]
    fn folder_prompt_matches_the_contract_file() {
        let task = claim(
            r#"{"id":9000001,"kind":"CLOSE","title":"위젯 목록 검색 추가","githubRepo":"acme/widgets",
                "closeContext":{"repoAlias":"widgets","repoDescription":"위젯 목록 서비스"}}"#,
        );
        let candidates = ["HamonSoft/alpha", "HamonSoft/alpha/sub", "HamonSoft/beta"]
            .map(str::to_string)
            .to_vec();
        let want = fs::read_to_string(format!(
            "{}/contract/close-folder-prompt.txt",
            env!("CARGO_MANIFEST_DIR")
        ))
        .unwrap();
        assert_eq!(
            note::folder_prompt(&task, &candidates).replace("\r\n", "\n"),
            want.replace("\r\n", "\n")
        );
    }

    /// The prompt of a shared repo: the same task and candidates, plus the task's title, description
    /// and the head of its plan.
    #[test]
    fn per_task_folder_prompt_matches_the_contract_file() {
        let task = claim(
            r###"{"id":9000001,"kind":"CLOSE","title":"위젯 목록 검색 추가","githubRepo":"acme/widgets",
                "description":"목록 화면에 검색 상자를 추가합니다.",
                "closeContext":{"repoAlias":"widgets","repoDescription":"위젯 목록 서비스",
                "planMarkdown":"## 계획\n목록 화면에 검색 상자를 붙인다.","noteFolderPerTask":true}}"###,
        );
        let candidates = ["HamonSoft/alpha", "HamonSoft/alpha/sub", "HamonSoft/beta"]
            .map(str::to_string)
            .to_vec();
        let want = fs::read_to_string(format!(
            "{}/contract/close-folder-prompt-per-task.txt",
            env!("CARGO_MANIFEST_DIR")
        ))
        .unwrap();
        assert_eq!(
            note::folder_prompt_per_task(&task, &candidates).replace("\r\n", "\n"),
            want.replace("\r\n", "\n")
        );
    }

    /// A shared repo asks claude even when the catalog has a folder; the answer is not recorded and
    /// a failed run falls back to the catalog folder with its usage (the close goes on).
    #[test]
    fn per_task_pick_is_not_recorded_and_a_failed_run_falls_back() {
        let task = claim(
            r#"{"id":1,"kind":"CLOSE","title":"t","githubRepo":"acme/widgets",
                "closeContext":{"repoAlias":"widgets","noteFolder":"HamonSoft/fallback",
                "noteFolderPerTask":true}}"#,
        );
        let usage = serde_json::json!({"costUsd":"0.05","inputTokens":1200,"outputTokens":30,
            "cacheCreationTokens":400,"cacheReadTokens":800});
        let dirs = ["HamonSoft/alpha".to_string()];
        let ok = run_folder(
            &task,
            "HamonSoft/netisMaker",
            "sonnet",
            &dirs,
            &[],
            Some((0, Some("HamonSoft/alpha".into()), None)),
        );
        assert!(ok.called);
        let picked = ok.result.unwrap();
        assert_eq!(picked.folder, "HamonSoft/alpha");
        assert!(!picked.record);

        let failed = run_folder(
            &task,
            "HamonSoft/netisMaker",
            "sonnet",
            &dirs,
            &[],
            Some((1, Some("rate limited".into()), Some(usage))),
        );
        let r = failed
            .result
            .expect("a failed pick must not fail the close");
        assert_eq!(r.folder, "HamonSoft/fallback");
        assert!(!r.record);
        let u = r.usage.expect("the failed run is billed");
        assert_eq!((u.input_tokens, u.output_tokens), (1200, 30));

        // a catalog folder that is wrong still stops the close, shared repo or not
        let bad = claim(
            r#"{"id":1,"kind":"CLOSE","closeContext":{"noteFolder":"../x","noteFolderPerTask":true}}"#,
        );
        let run = run_folder(&bad, "HamonSoft/netisMaker", "sonnet", &dirs, &[], None);
        assert!(!run.called);
        assert!(
            run.result
                .unwrap_err()
                .message
                .starts_with("노트: 카탈로그 노트 폴더 값이 잘못됐습니다: ../x")
        );
    }
}
