//! `prebuild`: golden cases for the pure helpers, artifact and delivery rules on real folders,
//! and the build command run through the `fake-claude` helper.

mod common;

use common::TempDir;
use netis_worker_rs::config::Toolchain;
use netis_worker_rs::dto::PrebuildSpec;
use netis_worker_rs::prebuild::{self, PrebuildError, Staged};
use serde_json::Value;
use std::collections::BTreeMap;
use std::fs;
use std::path::Path;
use std::time::Duration;

fn text(v: &Value) -> Option<String> {
    v.as_str().map(str::to_string)
}

/// `null`, a string or `{"repeat":[{"text","times"}]}`.
fn expand(v: &Value) -> String {
    match v {
        Value::String(s) => s.clone(),
        Value::Null => String::new(),
        other => other["repeat"]
            .as_array()
            .unwrap()
            .iter()
            .map(|r| {
                r["text"]
                    .as_str()
                    .unwrap()
                    .repeat(r["times"].as_u64().unwrap() as usize)
            })
            .collect(),
    }
}

fn units(s: &str) -> Vec<u16> {
    s.encode_utf16().collect()
}

/// `{length, first, last}` with first/last 30 UTF-16 units, or the text itself when short.
fn summary_or_text(s: &str) -> Value {
    let u = units(s);
    if u.len() <= 200 {
        return Value::String(s.to_string());
    }
    serde_json::json!({
        "length": u.len(),
        "first": String::from_utf16_lossy(&u[..30]),
        "last": String::from_utf16_lossy(&u[u.len() - 30..]),
    })
}

fn build_layout(root: &Path, files: &Value) {
    for f in files.as_array().unwrap() {
        let path = f["path"].as_str().unwrap();
        let p = root.join(path);
        if path.ends_with('/') {
            fs::create_dir_all(&p).unwrap();
        } else {
            fs::create_dir_all(p.parent().unwrap()).unwrap();
            fs::write(&p, vec![0u8; f["size"].as_u64().unwrap_or(1) as usize]).unwrap();
        }
    }
}

fn relative(root: &Path, p: &Path) -> String {
    let base = std::path::absolute(root).unwrap();
    p.strip_prefix(&base)
        .unwrap()
        .to_string_lossy()
        .replace('\\', "/")
}

#[test]
fn prebuild_cases_from_contract() {
    let raw = include_str!("../contract/cases/prebuild.json");
    let cases: Vec<Value> = serde_json::from_str(raw).unwrap();
    let mut counts: BTreeMap<String, usize> = BTreeMap::new();
    for case in &cases {
        let name = case["name"].as_str().unwrap();
        let input = &case["input"];
        let exp = &case["expected"];
        let f = input["fn"].as_str().unwrap();
        *counts.entry(f.to_string()).or_default() += 1;
        match f {
            "toolchainEnv" => {
                let sep = input["pathSeparator"].as_str().unwrap();
                let path: Vec<String> = text(&input["path"])
                    .map(|p| {
                        p.split(sep)
                            .map(|s| s.trim().to_string())
                            .filter(|s| !s.is_empty())
                            .collect()
                    })
                    .unwrap_or_default();
                let tc = Toolchain {
                    java_home: input["javaHome"].as_str().unwrap().to_string(),
                    path,
                };
                let got = prebuild::toolchain_env(&tc, input["currentPath"].as_str(), sep);
                let names: Vec<&str> = got.iter().map(|(k, _)| k.as_str()).collect();
                assert_eq!(names, ["JAVA_HOME", "PATH"], "{name}");
                assert_eq!(got[0].1, exp["JAVA_HOME"].as_str().unwrap(), "{name}");
                assert_eq!(got[1].1, exp["PATH"].as_str().unwrap(), "{name}");
            }
            "shellCommand" => {
                let got = prebuild::shell_command(
                    input["command"].as_str().unwrap(),
                    input["windows"].as_bool().unwrap(),
                );
                let want: Vec<String> = exp
                    .as_array()
                    .unwrap()
                    .iter()
                    .map(|s| s.as_str().unwrap().to_string())
                    .collect();
                assert_eq!(got, want, "{name}");
            }
            "timeoutReason" => {
                let d = Duration::from_secs(input["seconds"].as_u64().unwrap())
                    + Duration::from_millis(input["millis"].as_u64().unwrap());
                assert_eq!(prebuild::timeout_reason(d), exp.as_str().unwrap(), "{name}");
            }
            "artifactStagedLine" => {
                let got = prebuild::artifact_staged_line(
                    input["sourceRelative"].as_str().unwrap(),
                    input["sizeBytes"].as_u64().unwrap(),
                    input["fileName"].as_str().unwrap(),
                );
                assert_eq!(got, exp.as_str().unwrap(), "{name}");
            }
            "tail8000" => {
                let got = prebuild::tail(&units(&expand(&input["text"])));
                assert_eq!(summary_or_text(&got), *exp, "{name}");
            }
            "appendBounded" => {
                let mut buf = units(&expand(&input["buffer"]));
                prebuild::append_bounded(&mut buf, input["line"].as_str().unwrap());
                let got = String::from_utf16_lossy(&buf);
                assert_eq!(summary_or_text(&got), *exp, "{name}");
            }
            "resolveArtifact" => {
                let dir = TempDir::new("art");
                if let Some(files) = input.get("files") {
                    build_layout(dir.path(), files);
                }
                let pattern = input["pattern"].as_str().unwrap_or("");
                let got = match prebuild::resolve_artifact(dir.path(), pattern) {
                    Ok(p) => serde_json::json!({"path": relative(dir.path(), &p)}),
                    Err(e) => serde_json::json!({"error": e}),
                };
                assert_eq!(got, *exp, "{name}");
            }
            "stageDelivery" => {
                let dir = TempDir::new("del");
                build_layout(dir.path(), &input["files"]);
                let mut sink: Vec<String> = Vec::new();
                let got = match prebuild::stage_delivery(dir.path(), &mut |l| sink.push(l.into())) {
                    Ok(n) => {
                        if let Some(n) = &n {
                            assert!(
                                dir.path().join(".netis-prebuild/artifact").join(n).exists(),
                                "{name}: not staged"
                            );
                        }
                        serde_json::json!({"name": n, "sink": sink})
                    }
                    Err(e) => {
                        assert!(sink.is_empty(), "{name}");
                        serde_json::json!({"error": e})
                    }
                };
                assert_eq!(got, *exp, "{name}");
            }
            "dockerfileUsesStage" | "dockerfileUsesDeliveryStage" => {
                let df = text(&input["dockerfile"]).unwrap_or_default();
                let got = if f == "dockerfileUsesStage" {
                    prebuild::dockerfile_uses_stage(&df)
                } else {
                    prebuild::dockerfile_uses_delivery_stage(&df)
                };
                assert_eq!(serde_json::json!(got), *exp, "{name}");
            }
            "promptSection" => {
                let staged = Staged {
                    artifact_name: input["stagedName"].as_str().unwrap().to_string(),
                    size_bytes: 1,
                    source_relative: String::new(),
                    delivery_name: None,
                };
                let got =
                    prebuild::prompt_section(&staged, input["artifactPattern"].as_str().unwrap());
                assert_eq!(serde_json::json!(got), *exp, "{name}");
            }
            // The plain tail rule is checked next to its Rust implementations (claude.rs,
            // docker.rs, proc.rs), not here.
            "tailChars" => {}
            other => panic!("unknown case function {other}"),
        }
    }
    for (f, n) in [
        ("toolchainEnv", 20),
        ("shellCommand", 16),
        ("timeoutReason", 12),
        ("artifactStagedLine", 14),
        ("tail8000", 6),
        ("appendBounded", 6),
        ("resolveArtifact", 41),
        ("stageDelivery", 21),
        ("dockerfileUsesStage", 8),
        ("dockerfileUsesDeliveryStage", 8),
        ("promptSection", 5),
        ("tailChars", 9),
    ] {
        assert_eq!(counts.get(f), Some(&n), "case count for {f}");
    }
}

#[test]
fn prompt_section_uses_the_staged_name() {
    let staged = Staged {
        artifact_name: "app.war".into(),
        size_bytes: 1,
        source_relative: "target/app.war".into(),
        delivery_name: None,
    };
    let cases: Vec<Value> =
        serde_json::from_str(include_str!("../contract/cases/prebuild.json")).unwrap();
    let c = cases
        .iter()
        .find(|c| c["name"] == "promptSection/section-1")
        .unwrap();
    assert_eq!(
        prebuild::prompt_section(&staged, "target/*.war"),
        c["expected"].as_str().unwrap()
    );
}

// ---- artifact rules on real folders ------------------------------------------------------

#[test]
fn artifact_exactly_one() {
    let dir = TempDir::new("one");
    let r = dir.path();
    fs::create_dir_all(r.join("target/hm")).unwrap();
    fs::write(r.join("target/a.war"), "x").unwrap();
    // exactly one regular file, the folder with a similar name is ignored
    assert!(
        prebuild::resolve_artifact(r, "target/*.war")
            .unwrap()
            .ends_with("a.war")
    );
    assert_eq!(
        prebuild::resolve_artifact(r, "target/hm").unwrap_err(),
        "미리 빌드 산출물이 일반 파일이 아님: target/hm"
    );
    assert_eq!(
        prebuild::resolve_artifact(r, "target/*.jar").unwrap_err(),
        "미리 빌드 산출물 없음: target/*.jar"
    );
    for n in ["f", "e", "d", "c", "b"] {
        fs::write(r.join(format!("target/{n}.war")), "x").unwrap();
    }
    assert_eq!(
        prebuild::resolve_artifact(r, "target/*.war").unwrap_err(),
        "미리 빌드 산출물이 여러 개: a.war, b.war, c.war, d.war, e.war, …"
    );
    assert_eq!(
        prebuild::resolve_artifact(r, "../x.war").unwrap_err(),
        "미리 빌드 산출물 없음: ../x.war"
    );
}

#[test]
fn artifact_staged_under_netis_prebuild() {
    let dir = TempDir::new("stage");
    let wt = dir.path();
    fs::create_dir_all(wt.join("target")).unwrap();
    fs::write(wt.join("target/app.war"), vec![1u8; 1_572_864]).unwrap();
    fs::create_dir_all(wt.join(".netis-artifact")).unwrap();
    fs::write(wt.join(".netis-artifact/pack.zip"), "z").unwrap();
    let spec = PrebuildSpec {
        command: fake_command(&[]),
        artifact: "target/*.war".into(),
        toolchain: None,
    };
    let mut lines: Vec<String> = Vec::new();
    let staged = prebuild::run(
        &spec,
        wt,
        &BTreeMap::new(),
        Duration::from_secs(60),
        &env(&[]),
        &mut |l| lines.push(l.into()),
    )
    .unwrap();
    assert_eq!(staged.artifact_name, "app.war");
    assert_eq!(staged.source_relative, "target/app.war");
    assert_eq!(staged.size_bytes, 1_572_864);
    assert_eq!(staged.delivery_name.as_deref(), Some("pack.zip"));
    assert!(wt.join(".netis-prebuild/app.war").is_file());
    assert!(wt.join(".netis-prebuild/artifact/pack.zip").is_file());
    assert!(lines.contains(
        &"[미리 빌드 산출물] target/app.war (1.5MB) → .netis-prebuild/app.war".to_string()
    ));
    assert_eq!(
        lines.last().unwrap(),
        "[미리 빌드 납품] pack.zip (0.0MB) → .netis-prebuild/artifact/"
    );
}

#[test]
fn delivery_dir_rules() {
    let none = TempDir::new("d0");
    assert_eq!(prebuild::stage_delivery(none.path(), &mut |_| {}), Ok(None));

    let one = TempDir::new("d1");
    fs::create_dir_all(one.path().join(".netis-artifact")).unwrap();
    fs::write(one.path().join(".netis-artifact/x.TGZ"), "x").unwrap();
    assert_eq!(
        prebuild::stage_delivery(one.path(), &mut |_| {}),
        Ok(Some("x.TGZ".into()))
    );

    let many = TempDir::new("d2");
    fs::create_dir_all(many.path().join(".netis-artifact")).unwrap();
    fs::write(many.path().join(".netis-artifact/b.war"), "x").unwrap();
    fs::write(many.path().join(".netis-artifact/a.war"), "x").unwrap();
    assert_eq!(
        prebuild::stage_delivery(many.path(), &mut |_| {}).unwrap_err(),
        "미리 빌드 납품 파일은 .netis-artifact/ 바로 아래 하나여야 함(여러 개: a.war, b.war)"
    );

    let bad = TempDir::new("d3");
    fs::create_dir_all(bad.path().join(".netis-artifact")).unwrap();
    fs::write(bad.path().join(".netis-artifact/n.txt"), "x").unwrap();
    assert_eq!(
        prebuild::stage_delivery(bad.path(), &mut |_| {}).unwrap_err(),
        "미리 빌드 납품 파일은 .netis-artifact/ 바로 아래 하나여야 함(확장자 밖: n.txt — .war·.jar·.zip·.tar.gz·.tgz)"
    );
}

// ---- running the build command (fake-claude is the "build command") ------------------------

fn fake_exe() -> String {
    env!("CARGO_BIN_EXE_fake-claude").to_string()
}

/// The command text: the helper path quoted, so it works through `cmd /s /c` and `sh -c`.
fn fake_command(_unused: &[(&str, &str)]) -> String {
    format!("\"{}\"", fake_exe())
}

/// Process env for the build: the real one plus `extra`.
fn env(extra: &[(&str, &str)]) -> Vec<(String, String)> {
    let mut v: Vec<(String, String)> = std::env::vars().collect();
    v.extend(extra.iter().map(|(k, x)| (k.to_string(), x.to_string())));
    v
}

fn spec(command: String, toolchain: Option<&str>) -> PrebuildSpec {
    PrebuildSpec {
        command,
        artifact: "out.war".into(),
        toolchain: toolchain.map(str::to_string),
    }
}

fn run_with(
    spec: &PrebuildSpec,
    wt: &Path,
    tcs: &BTreeMap<String, Toolchain>,
    timeout: Duration,
    env: &[(String, String)],
    lines: &mut Vec<String>,
) -> Result<Staged, PrebuildError> {
    prebuild::run(spec, wt, tcs, timeout, env, &mut |l| lines.push(l.into()))
}

#[test]
fn unknown_toolchain_fails_with_java_text() {
    let dir = TempDir::new("tc");
    let mut lines = Vec::new();
    let err = run_with(
        &spec("echo hi".into(), Some("  jdk8-maven ")),
        dir.path(),
        &BTreeMap::new(),
        Duration::from_secs(5),
        &env(&[]),
        &mut lines,
    )
    .unwrap_err();
    assert_eq!(
        err.message,
        "미리 빌드 도구 'jdk8-maven'가 이 워커에 설정되지 않음"
    );
    assert_eq!(err.log_tail, "");
    assert!(lines.is_empty(), "no header before the toolchain check");
}

#[test]
fn command_runs_in_worktree_with_toolchain_env_and_without_secrets() {
    let dir = TempDir::new("env");
    fs::write(dir.path().join("out.war"), "w").unwrap();
    let record = dir.path().join("record.json");
    let secret = netis_worker_rs::contract::secret_env_names()[0].clone();
    let mut tcs = BTreeMap::new();
    tcs.insert(
        "jdk8-maven".to_string(),
        Toolchain {
            java_home: "/fake/jdk8".into(),
            path: vec!["/fake/maven/bin".into()],
        },
    );
    let mut lines = Vec::new();
    let staged = run_with(
        &spec(fake_command(&[]), Some("jdk8-maven")),
        dir.path(),
        &tcs,
        Duration::from_secs(60),
        &env(&[
            ("FAKE_CLAUDE_RECORD", record.to_str().unwrap()),
            ("FAKE_CLAUDE_PRINT_ENV", "1"),
            (secret.as_str(), "fake-password-123"),
            ("JAVA_HOME", "/somewhere/else"),
        ]),
        &mut lines,
    )
    .unwrap();
    assert_eq!(staged.artifact_name, "out.war");
    let rec: Value = serde_json::from_str(&fs::read_to_string(&record).unwrap()).unwrap();
    let keys: Vec<String> = rec["envKeys"]
        .as_array()
        .unwrap()
        .iter()
        .map(|k| k.as_str().unwrap().to_uppercase())
        .collect();
    assert!(keys.contains(&"JAVA_HOME".to_string()));
    assert!(!keys.contains(&secret.to_uppercase()), "secret leaked");
    // Canonicalize both sides: the temp dir may be spelled with a Windows 8.3 short name
    // (`RUNNER~1`) on one side and the long name on the other.
    let cwd = std::fs::canonicalize(rec["cwd"].as_str().unwrap()).unwrap();
    let wt = std::fs::canonicalize(dir.path()).unwrap();
    assert_eq!(cwd, wt, "the command must run in the worktree");
    assert!(lines.iter().any(|l| l == "env:JAVA_HOME=/fake/jdk8"));
    let path_line = lines
        .iter()
        .find(|l| l.starts_with("env:PATH=") || l.starts_with("env:Path="))
        .unwrap();
    assert!(
        path_line.contains("/fake/jdk8/bin") && path_line.contains("/fake/maven/bin"),
        "{path_line}"
    );
    assert!(lines.iter().all(|l| !l.contains("fake-password-123")));
}

#[test]
fn output_lines_reach_sink_and_header_line_first() {
    let dir = TempDir::new("lines");
    fs::write(dir.path().join("out.war"), "w").unwrap();
    let mut lines = Vec::new();
    let script = r#"[{"stream":"out","text":"one\ntwo\n"},{"stream":"err","text":"three\n"}]"#;
    let sp = spec(fake_command(&[]), None);
    run_with(
        &sp,
        dir.path(),
        &BTreeMap::new(),
        Duration::from_secs(60),
        &env(&[("FAKE_CLAUDE_SCRIPT", script)]),
        &mut lines,
    )
    .unwrap();
    assert_eq!(
        lines[0],
        format!("[미리 빌드] $ {} (도구=워커 env)", sp.command)
    );
    for want in ["one", "two", "three"] {
        assert!(lines.iter().any(|l| l == want), "missing {want}: {lines:?}");
    }
    assert!(
        lines
            .iter()
            .any(|l| l.starts_with("[미리 빌드 산출물] out.war (0.0MB)"))
    );
}

#[test]
fn nonzero_exit_reports_exit_code_and_tail() {
    let dir = TempDir::new("exit");
    let mut lines = Vec::new();
    let script = r#"[{"stream":"out","text":"build broke\n"}]"#;
    let err = run_with(
        &spec(fake_command(&[]), None),
        dir.path(),
        &BTreeMap::new(),
        Duration::from_secs(60),
        &env(&[("FAKE_CLAUDE_SCRIPT", script), ("FAKE_CLAUDE_EXIT", "3")]),
        &mut lines,
    )
    .unwrap_err();
    assert_eq!(err.message, "미리 빌드 실패 (exit=3)");
    assert_eq!(
        err.log_tail, "build broke\n",
        "header line stays out of the tail"
    );
}

#[test]
fn timeout_text_uses_minutes_or_seconds() {
    let dir = TempDir::new("timeout");
    let mut lines = Vec::new();
    let err = run_with(
        &spec(fake_command(&[]), None),
        dir.path(),
        &BTreeMap::new(),
        Duration::from_secs(1),
        &env(&[("FAKE_CLAUDE_SLEEP_MS", "20000")]),
        &mut lines,
    )
    .unwrap_err();
    assert_eq!(err.message, "미리 빌드 시간 초과(1초)");
    assert_eq!(
        prebuild::timeout_reason(Duration::from_secs(1200)),
        "미리 빌드 시간 초과(20분)"
    );
}

#[test]
fn missing_artifact_after_build_keeps_the_output_tail() {
    let dir = TempDir::new("noart");
    let mut lines = Vec::new();
    let script = r#"[{"stream":"out","text":"done\n"}]"#;
    let err = run_with(
        &spec(fake_command(&[]), None),
        dir.path(),
        &BTreeMap::new(),
        Duration::from_secs(60),
        &env(&[("FAKE_CLAUDE_SCRIPT", script)]),
        &mut lines,
    )
    .unwrap_err();
    assert_eq!(err.message, "미리 빌드 산출물 없음: out.war");
    assert_eq!(err.log_tail, "done\n");
}

#[test]
fn copy_onto_the_same_file_leaves_it_alone() {
    let dir = TempDir::new("copy-same");
    let f = dir.path().join("app.war");
    fs::write(&f, b"payload").unwrap();
    prebuild::copy_replacing(&f, &f).unwrap();
    assert_eq!(fs::read(&f).unwrap(), b"payload");
    // Another spelling of the same path (`dir/./app.war`) is the same file too.
    let dotted = dir.path().join(".").join("app.war");
    prebuild::copy_replacing(&f, &dotted).unwrap();
    assert_eq!(fs::read(&f).unwrap(), b"payload");
}

#[test]
fn copy_replaces_a_plain_existing_file() {
    let dir = TempDir::new("copy-plain");
    let (src, dst) = (dir.path().join("a"), dir.path().join("b"));
    fs::write(&src, b"new").unwrap();
    fs::write(&dst, b"older and longer").unwrap();
    prebuild::copy_replacing(&src, &dst).unwrap();
    assert_eq!(fs::read(&dst).unwrap(), b"new");
}

/// A file link at the destination is replaced, and what it pointed at is not written through.
#[test]
fn copy_replaces_a_file_symlink_instead_of_writing_through() {
    let dir = TempDir::new("copy-symlink");
    let (src, victim, dst) = (
        dir.path().join("src"),
        dir.path().join("victim"),
        dir.path().join("dst"),
    );
    fs::write(&src, b"new").unwrap();
    fs::write(&victim, b"keep me").unwrap();
    #[cfg(windows)]
    let made = std::os::windows::fs::symlink_file(&victim, &dst);
    #[cfg(unix)]
    let made = std::os::unix::fs::symlink(&victim, &dst);
    if let Err(e) = made {
        eprintln!(
            "SKIPPED copy_replaces_a_file_symlink_instead_of_writing_through: cannot create a symlink here ({e})"
        );
        return;
    }
    prebuild::copy_replacing(&src, &dst).unwrap();
    assert_eq!(fs::read(&victim).unwrap(), b"keep me", "written through");
    let meta = fs::symlink_metadata(&dst).unwrap();
    assert!(meta.is_file() && !meta.file_type().is_symlink());
    assert_eq!(fs::read(&dst).unwrap(), b"new");
}

/// A Windows junction (a directory link) at the destination is removed, not followed.
#[cfg(windows)]
#[test]
fn copy_replaces_a_junction_instead_of_writing_through() {
    let dir = TempDir::new("copy-junction");
    let (src, victim_dir, dst) = (
        dir.path().join("src"),
        dir.path().join("victim"),
        dir.path().join("dst"),
    );
    fs::write(&src, b"new").unwrap();
    fs::create_dir(&victim_dir).unwrap();
    fs::write(victim_dir.join("keep.txt"), b"keep me").unwrap();
    let out = std::process::Command::new("cmd")
        .args(["/c", "mklink", "/J"])
        .arg(&dst)
        .arg(&victim_dir)
        .output();
    if !out.is_ok_and(|o| o.status.success()) {
        eprintln!(
            "SKIPPED copy_replaces_a_junction_instead_of_writing_through: cannot create a junction here"
        );
        return;
    }
    prebuild::copy_replacing(&src, &dst).unwrap();
    assert_eq!(fs::read(victim_dir.join("keep.txt")).unwrap(), b"keep me");
    let meta = fs::symlink_metadata(&dst).unwrap();
    assert!(meta.is_file(), "the junction itself must be replaced");
    assert_eq!(fs::read(&dst).unwrap(), b"new");
}
