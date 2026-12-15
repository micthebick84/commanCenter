//! `prebuild::build_only` (Java `DeployPrebuilder.buildOnly`): the build command runs, the
//! comparison file is picked, and nothing is staged. The "build command" is `echo`; the files it
//! would leave are laid out beforehand.

mod common;

use common::TempDir;
use netis_worker_rs::config::Toolchain;
use netis_worker_rs::dto::PrebuildSpec;
use netis_worker_rs::prebuild::{self, PrebuildError};
use std::collections::BTreeMap;
use std::fs;
use std::path::{Path, PathBuf};
use std::time::Duration;

fn spec(artifact: &str, toolchain: Option<&str>) -> PrebuildSpec {
    PrebuildSpec {
        command: "echo built".into(),
        artifact: artifact.into(),
        toolchain: toolchain.map(str::to_string),
    }
}

fn env() -> Vec<(String, String)> {
    std::env::vars().collect()
}

fn build(
    spec: &PrebuildSpec,
    wt: &Path,
    tcs: &BTreeMap<String, Toolchain>,
    lines: &mut Vec<String>,
) -> Result<PathBuf, PrebuildError> {
    prebuild::build_only(
        spec,
        wt,
        tcs,
        Duration::from_secs(30),
        &env(),
        &|l| l.to_string(),
        &mut |l| lines.push(l.to_string()),
    )
}

fn put(root: &Path, rel: &str) {
    let p = root.join(rel);
    fs::create_dir_all(p.parent().unwrap()).unwrap();
    fs::write(p, "x").unwrap();
}

#[test]
fn delivery_file_wins() {
    let dir = TempDir::new("bo-delivery");
    put(dir.path(), ".netis-artifact/bundle.zip");
    put(dir.path(), "target/out.war");
    let mut lines = Vec::new();
    let got = build(
        &spec("target/out.war", None),
        dir.path(),
        &BTreeMap::new(),
        &mut lines,
    )
    .unwrap();
    assert_eq!(got, dir.path().join(".netis-artifact").join("bundle.zip"));
    // the header goes to the sink, and so does the command output
    assert!(
        lines[0].starts_with("[미리 빌드] $ echo built"),
        "{lines:?}"
    );
    assert!(lines.iter().any(|l| l.contains("built")), "{lines:?}");
}

#[test]
fn two_delivery_files_fail() {
    let dir = TempDir::new("bo-two");
    put(dir.path(), ".netis-artifact/b.zip");
    put(dir.path(), ".netis-artifact/a.zip");
    put(dir.path(), "target/out.war");
    let mut lines = Vec::new();
    let err = build(
        &spec("target/out.war", None),
        dir.path(),
        &BTreeMap::new(),
        &mut lines,
    )
    .unwrap_err();
    assert_eq!(
        err.message,
        "미리 빌드 납품 파일은 .netis-artifact/ 바로 아래 하나여야 함(여러 개: a.zip, b.zip)"
    );
    assert!(err.log_tail.contains("built"), "{err:?}");
}

#[test]
fn falls_back_to_catalog_artifact() {
    let dir = TempDir::new("bo-catalog");
    put(dir.path(), "target/out.war");
    let mut lines = Vec::new();
    let got = build(
        &spec("target/*.war", None),
        dir.path(),
        &BTreeMap::new(),
        &mut lines,
    )
    .unwrap();
    assert_eq!(got.file_name().unwrap(), "out.war");
    assert!(got.starts_with(std::path::absolute(dir.path()).unwrap()));

    // an empty delivery folder and a sub folder do not count as a delivery file
    fs::create_dir_all(dir.path().join(".netis-artifact/sub")).unwrap();
    put(dir.path(), ".netis-artifact/sub/inner.zip");
    let again = build(
        &spec("target/*.war", None),
        dir.path(),
        &BTreeMap::new(),
        &mut lines,
    )
    .unwrap();
    assert_eq!(again, got);

    // no match at all: the catalog text, with the output tail
    let err = build(
        &spec("target/none.war", None),
        dir.path(),
        &BTreeMap::new(),
        &mut lines,
    )
    .unwrap_err();
    assert_eq!(err.message, "미리 빌드 산출물 없음: target/none.war");
    assert!(err.log_tail.contains("built"), "{err:?}");
}

#[test]
fn no_staging_dir_created() {
    let dir = TempDir::new("bo-nostage");
    put(dir.path(), ".netis-artifact/bundle.zip");
    let mut lines = Vec::new();
    build(
        &spec("x.war", None),
        dir.path(),
        &BTreeMap::new(),
        &mut lines,
    )
    .unwrap();
    assert!(!dir.path().join(".netis-prebuild").exists());

    let other = TempDir::new("bo-nostage2");
    put(other.path(), "out.war");
    build(
        &spec("out.war", None),
        other.path(),
        &BTreeMap::new(),
        &mut lines,
    )
    .unwrap();
    assert!(!other.path().join(".netis-prebuild").exists());
}

#[test]
fn missing_toolchain_text() {
    let dir = TempDir::new("bo-tc");
    put(dir.path(), "out.war");
    let mut lines = Vec::new();
    let err = build(
        &spec("out.war", Some(" jdk8-maven ")),
        dir.path(),
        &BTreeMap::new(),
        &mut lines,
    )
    .unwrap_err();
    assert_eq!(
        err.message,
        "미리 빌드 도구 'jdk8-maven'가 이 워커에 설정되지 않음"
    );
    assert_eq!(err.log_tail, "");
    assert!(lines.is_empty(), "the command must not run: {lines:?}");
}
