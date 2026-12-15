//! The `netis-patch-check` binary: exit codes (0 no difference, 1 differences, 2 error), the stdout summary and the
//! `--out` dump (`a.json`, `b.json`, `delta.json`) against what Java's scan recorded for the fixed inputs.

mod common;

use std::fs;
use std::path::{Path, PathBuf};
use std::process::{Command, Output};

use common::TempDir;
use netis_worker_rs::patch::diff::{PatchTree, diff};
use netis_worker_rs::patch::javastr::JavaString;
use netis_worker_rs::patch::manifest::{ManifestStore, key};
use serde_json::{Value, json};

fn root() -> &'static Path {
    Path::new(env!("CARGO_MANIFEST_DIR"))
}

fn fixture(name: &str) -> PathBuf {
    root().join("contract/patch-fixtures").join(name)
}

fn run(args: &[&str]) -> Output {
    Command::new(env!("CARGO_BIN_EXE_netis-patch-check"))
        .args(args)
        .env_remove("PATCH_CHECK_IGNORE")
        .output()
        .expect("run netis-patch-check")
}

fn code(o: &Output) -> i32 {
    o.status.code().expect("exit code")
}

/// The tree Java's scan recorded for a fixture (`contract/cases/patch-scan.json`).
fn expected_tree(file: &str) -> Value {
    let all: Value = serde_json::from_str(
        &fs::read_to_string(root().join("contract/cases/patch-scan.json")).expect("read cases"),
    )
    .expect("parse cases");
    let case = all
        .as_array()
        .expect("array")
        .iter()
        .find(|c| c["input"]["fn"] == "scan" && c["input"]["file"] == file)
        .unwrap_or_else(|| panic!("no scan case for {file}"));
    case["expected"].clone()
}

fn tree_of(expected: &Value) -> PatchTree {
    PatchTree {
        shape: expected["shape"].as_str().unwrap().to_string(),
        hashes: expected["hashes"]
            .as_object()
            .unwrap()
            .iter()
            .map(|(k, v)| (JavaString(k.clone()), v.as_str().unwrap().to_string()))
            .collect(),
    }
}

fn read_json(p: &Path) -> Value {
    serde_json::from_str(&fs::read_to_string(p).expect("read dump")).expect("dump is json")
}

#[test]
fn different_builds_exit_1_and_dump_what_java_computes() {
    let out_dir = TempDir::new("patch-check-out");
    let dump = out_dir.path().join("nested").join("dump");
    let a = fixture("nested-diff-a.war");
    let b = fixture("nested-diff-b.war");
    let o = run(&[
        a.to_str().unwrap(),
        b.to_str().unwrap(),
        "--out",
        dump.to_str().unwrap(),
    ]);
    assert_eq!(
        code(&o),
        1,
        "stderr: {}",
        String::from_utf8_lossy(&o.stderr)
    );
    let stdout = String::from_utf8(o.stdout).unwrap();
    assert!(stdout.contains("WEB-INF/lib/x.jar"), "{stdout}");

    let ea = expected_tree("nested-diff-a.war");
    let eb = expected_tree("nested-diff-b.war");
    let delta = diff(&tree_of(&ea), &tree_of(&eb)).unwrap();
    assert_eq!(delta.changed, ["WEB-INF/lib/x.jar"]);
    assert_eq!(
        read_json(&dump.join("delta.json")),
        json!({"added": delta.added, "changed": delta.changed, "deleted": delta.deleted})
    );
    assert_eq!(
        read_json(&dump.join("a.json")),
        json!({"shape": ea["shape"], "hashes": ea["hashes"]})
    );
    assert_eq!(
        read_json(&dump.join("b.json")),
        json!({"shape": eb["shape"], "hashes": eb["hashes"]})
    );
}

#[test]
fn the_dumped_list_loads_back_through_the_manifest_store() {
    let out_dir = TempDir::new("patch-check-roundtrip");
    let a = fixture("nested-diff-a.war");
    let o = run(&[
        a.to_str().unwrap(),
        a.to_str().unwrap(),
        "--out",
        out_dir.path().join("dump").to_str().unwrap(),
    ]);
    assert_eq!(code(&o), 0);

    // put a.json where the store looks for a list, and read it with the store
    let commit = "0123456789abcdef0123456789abcdef01234567";
    let k = key(Some("c"), None, None, &[]);
    let store_dir = out_dir.path().join("store");
    let target = store_dir.join(ManifestStore::file_name("o/r", commit, &k));
    fs::create_dir_all(target.parent().unwrap()).unwrap();
    fs::copy(out_dir.path().join("dump/a.json"), &target).unwrap();
    let loaded = ManifestStore::new(store_dir, 20)
        .load("o/r", commit, &k)
        .expect("a.json is a stored list");
    assert_eq!(loaded, tree_of(&expected_tree("nested-diff-a.war")));
}

#[test]
fn same_file_twice_exits_0() {
    let a = fixture("nested-diff-a.war");
    let o = run(&[a.to_str().unwrap(), a.to_str().unwrap()]);
    assert_eq!(
        code(&o),
        0,
        "stderr: {}",
        String::from_utf8_lossy(&o.stderr)
    );
    assert!(o.stderr.is_empty());
}

#[test]
fn missing_file_exits_2_with_one_stderr_line() {
    let a = fixture("nested-diff-a.war");
    let o = run(&[a.to_str().unwrap(), "no/such/file.war"]);
    assert_eq!(code(&o), 2);
    let err = String::from_utf8(o.stderr).unwrap();
    assert_eq!(err.trim_end().lines().count(), 1, "{err}");
    assert!(!err.contains("panicked"), "{err}");
}

#[test]
fn bad_arguments_exit_2_with_usage() {
    let a = fixture("nested-diff-a.war");
    let a = a.to_str().unwrap();
    for args in [
        vec![],
        vec![a],
        vec![a, a, "extra"],
        vec![a, a, "--bogus"],
        vec![a, a, "--ignore"],
        vec![a, a, "--out"],
    ] {
        let o = run(&args);
        assert_eq!(code(&o), 2, "{args:?}");
        assert!(
            String::from_utf8_lossy(&o.stderr).contains("netis-patch-check"),
            "{args:?}"
        );
    }
}

#[test]
fn ignore_flag_wins_over_the_env_var_and_hides_the_difference() {
    let a = fixture("nested-diff-a.war");
    let b = fixture("nested-diff-b.war");
    let (a, b) = (a.to_str().unwrap(), b.to_str().unwrap());
    let with = |env: Option<&str>, flag: Option<&str>| {
        let mut c = Command::new(env!("CARGO_BIN_EXE_netis-patch-check"));
        c.args([a, b]);
        if let Some(f) = flag {
            c.args(["--ignore", f]);
        }
        match env {
            Some(e) => c.env("PATCH_CHECK_IGNORE", e),
            None => c.env_remove("PATCH_CHECK_IGNORE"),
        };
        c.output().unwrap().status.code().unwrap()
    };
    assert_eq!(with(None, Some("WEB-INF/lib/*.jar")), 0);
    assert_eq!(with(Some("WEB-INF/lib/*.jar"), None), 0);
    // the flag wins: the env var would hide it, the flag ignores something else
    assert_eq!(with(Some("WEB-INF/lib/*.jar"), Some("nothing")), 1);
    // blank behaves like CLOSE_PATCH_IGNORE: the contract default
    assert_eq!(with(None, Some("  ,")), 1);
}

#[cfg(unix)]
#[test]
fn non_utf8_ignore_value_exits_2_without_a_panic() {
    use std::os::unix::ffi::OsStrExt;
    let a = fixture("nested-diff-a.war");
    let o = Command::new(env!("CARGO_BIN_EXE_netis-patch-check"))
        .arg(&a)
        .arg(&a)
        .arg("--ignore")
        .arg(std::ffi::OsStr::from_bytes(b"\xff\xfe"))
        .env_remove("PATCH_CHECK_IGNORE")
        .output()
        .unwrap();
    assert_eq!(code(&o), 2);
    assert!(!String::from_utf8_lossy(&o.stderr).contains("panicked"));
}

#[cfg(unix)]
#[test]
fn non_utf8_path_is_a_scan_error_not_a_panic() {
    use std::os::unix::ffi::OsStrExt;
    let a = fixture("nested-diff-a.war");
    let o = Command::new(env!("CARGO_BIN_EXE_netis-patch-check"))
        .arg(&a)
        .arg(std::ffi::OsStr::from_bytes(b"/no/such/\xff.war"))
        .env_remove("PATCH_CHECK_IGNORE")
        .output()
        .unwrap();
    assert_eq!(code(&o), 2);
    assert!(!String::from_utf8_lossy(&o.stderr).contains("panicked"));
}

#[test]
fn unknown_option_message_stays_one_line() {
    let a = fixture("nested-diff-a.war");
    let o = run(&[a.to_str().unwrap(), a.to_str().unwrap(), "--bad\nopt"]);
    assert_eq!(code(&o), 2);
    let err = String::from_utf8(o.stderr).unwrap();
    // the message line plus the usage line, and the option name did not add a line of its own
    assert_eq!(err.trim_end().lines().count(), 2, "{err}");
}

/// stdout is a pipe whose read end is closed right after the spawn: the diff result (1) still counts, and the dump is
/// written; the write error is not a panic (101).
#[test]
fn closed_stdout_keeps_the_diff_result() {
    use std::process::Stdio;
    let out_dir = TempDir::new("patch-check-closed-stdout");
    let a = fixture("nested-diff-a.war");
    let b = fixture("nested-diff-b.war");
    let mut child = Command::new(env!("CARGO_BIN_EXE_netis-patch-check"))
        .arg(&a)
        .arg(&b)
        .arg("--out")
        .arg(out_dir.path())
        .env_remove("PATCH_CHECK_IGNORE")
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .unwrap();
    drop(child.stdout.take());
    let o = child.wait_with_output().unwrap();
    assert_eq!(
        code(&o),
        1,
        "stderr: {}",
        String::from_utf8_lossy(&o.stderr)
    );
    assert!(!String::from_utf8_lossy(&o.stderr).contains("panicked"));
    assert!(out_dir.path().join("delta.json").is_file());
}
