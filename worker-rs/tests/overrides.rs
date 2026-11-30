//! WAR `.properties` overrides and the per-task override folders, against temp directories only.

mod common;

use common::TempDir;
use netis_worker_rs::dto::FileOverride;
use netis_worker_rs::overrides::{
    ActiveTasks, OverrideError, build_block, clean_stale, cleanup_task_dir, escape_key,
    escape_value, override_root, prepare_task_dir, startup_sweep, task_dir, write_overrides,
};
use serde_json::Value;
use std::cell::Cell;
use std::collections::HashSet;
use std::io::Write;
use std::path::{Path, PathBuf};

const SECRET: &str = "fake-password-123";
const COMMENT: &str = "# Symphony 배포 덮어쓰기";

fn pairs(v: &[(&str, &str)]) -> Vec<(String, String)> {
    v.iter()
        .map(|(k, v)| (k.to_string(), v.to_string()))
        .collect()
}

fn file_override(path: &str, entries: &[(&str, &str)]) -> FileOverride {
    FileOverride {
        path: path.to_string(),
        entries: pairs(entries),
    }
}

/// Builds a WAR with the crate's own writer: (name, bytes, deflated). A name ending in `/` is a
/// directory entry.
fn make_war(path: &Path, entries: &[(&str, &[u8], bool)]) {
    let file = std::fs::File::create(path).unwrap();
    let mut zip = zip::ZipWriter::new(file);
    for (name, bytes, deflated) in entries {
        let method = if *deflated {
            zip::CompressionMethod::Deflated
        } else {
            zip::CompressionMethod::Stored
        };
        let options = zip::write::SimpleFileOptions::default().compression_method(method);
        if name.ends_with('/') {
            zip.add_directory(name.trim_end_matches('/'), options)
                .unwrap();
        } else {
            zip.start_file(*name, options).unwrap();
            zip.write_all(bytes).unwrap();
        }
    }
    zip.finish().unwrap();
}

#[test]
fn properties_cases_from_contract() {
    let raw = include_str!("../contract/cases/properties.json");
    let cases: Vec<Value> = serde_json::from_str(raw).unwrap();
    let (mut escape_n, mut append_n) = (0, 0);
    for case in &cases {
        let name = case["name"].as_str().unwrap();
        let input = &case["input"];
        let expected = case["expected"]
            .as_str()
            .unwrap_or_else(|| panic!("case {name}: expected is not a plain string"));
        match input["fn"].as_str().unwrap() {
            "escape" => {
                escape_n += 1;
                let text = input["text"].as_str().unwrap();
                let actual = if input["key"].as_bool().unwrap() {
                    escape_key(text)
                } else {
                    escape_value(text)
                };
                assert_eq!(actual, expected, "case {name}");
            }
            "append" => {
                append_n += 1;
                let original = input["original"].as_str().unwrap();
                let entries: Vec<(String, String)> = input["entries"]
                    .as_array()
                    .unwrap()
                    .iter()
                    .map(|p| {
                        (
                            p[0].as_str().unwrap().to_string(),
                            p[1].as_str().unwrap().to_string(),
                        )
                    })
                    .collect();
                let mut out = original.as_bytes().to_vec();
                out.extend(build_block(original.as_bytes(), &entries));
                let actual = String::from_utf8(out)
                    .unwrap_or_else(|_| panic!("case {name}: output is not UTF-8"));
                assert_eq!(actual, expected, "case {name}");
            }
            other => panic!("case {name}: unknown fn {other}"),
        }
    }
    assert_eq!(escape_n, 48, "escape case count");
    assert_eq!(append_n, 15, "append case count");
    assert_eq!(cases.len(), 63, "total case count");
}

#[test]
fn writes_original_plus_block_for_each_file() {
    let dir = TempDir::new("ov-write");
    let war = dir.path().join("app.war");
    // Latin-1 byte 0xE9 in the original must survive untouched; no trailing newline.
    let a_original: &[u8] = b"db.url=jdbc:old\nmsg=caf\xe9";
    let b_original: &[u8] = b"x=1\n";
    make_war(
        &war,
        &[
            ("WEB-INF/classes/a.properties", a_original, true),
            ("WEB-INF/classes/sub/b.properties", b_original, false),
            ("WEB-INF/classes/untouched.properties", b"u=1\n", true),
        ],
    );
    let root = dir.path().join("root");
    std::fs::create_dir_all(&root).unwrap();
    let files = vec![
        file_override(
            "WEB-INF/classes/a.properties",
            &[("db.url", "jdbc:new"), ("db.password", SECRET)],
        ),
        file_override("WEB-INF/classes/sub/b.properties", &[("한글 키", "값")]),
    ];
    write_overrides(&war, &files, &root).unwrap();

    let a = std::fs::read(root.join("WEB-INF/classes/a.properties")).unwrap();
    let mut expected_a = a_original.to_vec();
    expected_a.extend_from_slice(
        format!("\n{COMMENT}\ndb.url=jdbc:new\ndb.password={SECRET}\n").as_bytes(),
    );
    assert_eq!(a, expected_a);

    let b = std::fs::read(root.join("WEB-INF/classes/sub/b.properties")).unwrap();
    let mut expected_b = b_original.to_vec();
    expected_b
        .extend_from_slice(format!("{COMMENT}\n\\uD55C\\uAE00\\ \\uD0A4=\\uAC12\n").as_bytes());
    assert_eq!(b, expected_b);
    assert!(!root.join("WEB-INF/classes/untouched.properties").exists());
}

#[test]
fn missing_entry_is_error_with_path() {
    let dir = TempDir::new("ov-missing");
    let war = dir.path().join("app.war");
    make_war(
        &war,
        &[
            ("WEB-INF/classes/a.properties", b"a=1\n", true),
            ("WEB-INF/classes/dir/", b"", false),
        ],
    );
    let root = dir.path().join("root");
    for path in ["WEB-INF/classes/nope.properties", "WEB-INF/classes/dir"] {
        let err =
            write_overrides(&war, &[file_override(path, &[("k", SECRET)])], &root).expect_err(path);
        assert_eq!(err, OverrideError::MissingEntry(path.to_string()), "{path}");
        assert_eq!(
            err.to_string(),
            format!("WAR에 설정 파일이 없습니다: {path}"),
            "{path}"
        );
    }
}

#[test]
fn path_escape_outside_root_is_rejected() {
    let dir = TempDir::new("ov-escape");
    let war = dir.path().join("app.war");
    make_war(&war, &[("x", b"a=1\n", true)]);
    let root = dir.path().join("root");
    std::fs::create_dir_all(&root).unwrap();
    let mut escapes = vec!["../x", "a/../../x", "", ".", "a/..", "/abs/x"];
    // A backslash root and a drive prefix are path syntax on Windows only. Elsewhere they are
    // plain file-name characters, so the path stays inside the root (same as Java's
    // platform `Path`) and fails later as a missing WAR entry - checked below.
    let windows_only = ["\\abs\\x", "C:/abs/x"];
    if cfg!(windows) {
        escapes.extend(windows_only);
    } else {
        for path in windows_only {
            let err = write_overrides(&war, &[file_override(path, &[("k", SECRET)])], &root)
                .expect_err(path);
            assert_eq!(
                err,
                OverrideError::MissingEntry(path.to_string()),
                "{path:?}"
            );
        }
    }
    for path in escapes {
        let err =
            write_overrides(&war, &[file_override(path, &[("k", SECRET)])], &root).expect_err(path);
        assert_eq!(
            err,
            OverrideError::OutsideRoot(path.to_string()),
            "{path:?}"
        );
        assert_eq!(
            err.to_string(),
            format!("덮어쓰기 경로가 루트 밖입니다: {path}"),
            "{path:?}"
        );
    }
    assert!(!dir.path().join("x").exists());
    // A path that normalizes to a file inside the root passes the root check (the WAR lookup
    // uses the raw name like Java, so here it is then a missing entry, not an escape).
    let inside = write_overrides(&war, &[file_override("a/../x", &[("k", "v")])], &root);
    assert_eq!(
        inside,
        Err(OverrideError::MissingEntry("a/../x".to_string()))
    );
}

#[test]
fn not_a_zip_is_io_error() {
    let dir = TempDir::new("ov-notzip");
    let war = dir.path().join("app.war");
    std::fs::write(&war, b"this is not a zip").unwrap();
    let err = write_overrides(
        &war,
        &[file_override(
            "WEB-INF/classes/a.properties",
            &[("k", SECRET)],
        )],
        &dir.path().join("root"),
    )
    .unwrap_err();
    assert!(matches!(err, OverrideError::Io(_)), "{err:?}");
    let missing = write_overrides(
        &dir.path().join("no-such.war"),
        &[file_override("a", &[("k", SECRET)])],
        &dir.path().join("root"),
    )
    .unwrap_err();
    assert!(matches!(missing, OverrideError::Io(_)), "{missing:?}");
}

#[test]
fn error_messages_never_contain_entry_values() {
    let dir = TempDir::new("ov-secret");
    let war = dir.path().join("app.war");
    make_war(&war, &[("WEB-INF/classes/a.properties", b"a=1\n", true)]);
    let root = dir.path().join("root");
    let not_zip = dir.path().join("bad.war");
    std::fs::write(&not_zip, b"junk").unwrap();
    let kv = [("db.password", SECRET)];
    let errors = [
        write_overrides(
            &war,
            &[file_override("WEB-INF/classes/b.properties", &kv)],
            &root,
        )
        .unwrap_err(),
        write_overrides(&war, &[file_override("../x", &kv)], &root).unwrap_err(),
        write_overrides(
            &not_zip,
            &[file_override("WEB-INF/classes/a.properties", &kv)],
            &root,
        )
        .unwrap_err(),
        write_overrides(
            &dir.path().join("none.war"),
            &[file_override("a", &kv)],
            &root,
        )
        .unwrap_err(),
    ];
    for e in &errors {
        assert!(!e.to_string().contains(SECRET), "Display: {e}");
        assert!(!format!("{e:?}").contains(SECRET), "Debug: {e:?}");
        assert!(!e.deploy_reason().contains(SECRET), "reason: {e}");
    }
    let f = file_override("p", &kv);
    assert!(!format!("{f:?}").contains(SECRET));
}

#[test]
fn deploy_reason_matches_the_java_failure_text() {
    assert_eq!(
        OverrideError::MissingEntry("a/b.properties".into()).deploy_reason(),
        "WAR에 설정 파일이 없습니다: a/b.properties"
    );
    assert_eq!(
        OverrideError::OutsideRoot("../x".into()).deploy_reason(),
        "IOException: 덮어쓰기 경로가 루트 밖입니다: ../x"
    );
    assert_eq!(
        OverrideError::Io("boom".into()).deploy_reason(),
        "IOException: boom"
    );
}

#[test]
fn override_root_is_a_sibling_of_the_repos_dir() {
    let p = |s: &str| PathBuf::from(s);
    assert_eq!(
        override_root(&p("home").join("repos")),
        p("home").join("deploy-override")
    );
    assert_eq!(override_root(&p("repos")), p("deploy-override"));
    assert_eq!(
        task_dir(&p("home").join("deploy-override"), 54),
        p("home").join("deploy-override").join("task-54")
    );
}

#[test]
fn prepare_replaces_old_tree() {
    let dir = TempDir::new("ov-prepare");
    let root = dir.path().join("deploy-override");
    // The root does not exist yet: prepare creates it.
    let first = prepare_task_dir(&root, 7).unwrap();
    assert_eq!(first, root.join("task-7"));
    std::fs::create_dir_all(first.join("WEB-INF/classes")).unwrap();
    std::fs::write(first.join("WEB-INF/classes/old.properties"), SECRET).unwrap();
    std::fs::write(first.join("stale.txt"), "x").unwrap();
    let other = prepare_task_dir(&root, 8).unwrap();
    std::fs::write(other.join("keep.txt"), "x").unwrap();

    let second = prepare_task_dir(&root, 7).unwrap();
    assert_eq!(second, first);
    assert!(second.is_dir());
    assert_eq!(
        std::fs::read_dir(&second).unwrap().count(),
        0,
        "old tree gone"
    );
    assert!(other.join("keep.txt").is_file(), "other task untouched");

    // A leftover plain file in the way is replaced by the folder.
    let blocked = root.join("task-9");
    std::fs::write(&blocked, "file").unwrap();
    assert!(prepare_task_dir(&root, 9).unwrap().is_dir());
}

#[test]
fn cleanup_removes_task_dir_and_empty_parent_only() {
    let dir = TempDir::new("ov-cleanup");
    let root = dir.path().join("deploy-override");
    let a = prepare_task_dir(&root, 1).unwrap();
    let b = prepare_task_dir(&root, 2).unwrap();
    std::fs::create_dir_all(a.join("deep/er")).unwrap();
    std::fs::write(a.join("deep/er/f.properties"), SECRET).unwrap();

    cleanup_task_dir(&root, 1);
    assert!(!a.exists());
    assert!(b.is_dir(), "the other task's folder stays");
    assert!(root.is_dir(), "parent stays while another folder is in it");

    cleanup_task_dir(&root, 2);
    assert!(!b.exists());
    assert!(!root.exists(), "empty parent is removed");

    // Already gone: no panic.
    cleanup_task_dir(&root, 2);
    assert!(dir.path().is_dir());
}

struct Fixed {
    ids: Result<HashSet<i64>, String>,
    calls: Cell<usize>,
}

impl Fixed {
    fn ok(ids: &[i64]) -> Fixed {
        Fixed {
            ids: Ok(ids.iter().copied().collect()),
            calls: Cell::new(0),
        }
    }
    fn failing(msg: &str) -> Fixed {
        Fixed {
            ids: Err(msg.to_string()),
            calls: Cell::new(0),
        }
    }
}

impl ActiveTasks for Fixed {
    fn active_ids(&self) -> Result<HashSet<i64>, String> {
        self.calls.set(self.calls.get() + 1);
        self.ids.clone()
    }
}

#[test]
fn clean_stale_skips_active_ids_and_non_matching_names() {
    let dir = TempDir::new("ov-stale");
    let root = dir.path().join("deploy-override");
    for name in ["task-1", "task-2", "task-123456789012345678"] {
        let d = root.join(name);
        std::fs::create_dir_all(d.join("WEB-INF")).unwrap();
        std::fs::write(d.join("WEB-INF/a.properties"), SECRET).unwrap();
    }
    // Names that must be left alone: zero, leading zero, non-digits, too long, wrong case,
    // text around the name, and a plain file called like a candidate.
    let keep_dirs = [
        "task-0",
        "task-01",
        "task-abc",
        "task-",
        "task-1234567890123456789",
        "Task-5",
        "task-5x",
        "xtask-5",
        "task--5",
        "other",
    ];
    for name in keep_dirs {
        std::fs::create_dir_all(root.join(name)).unwrap();
    }
    std::fs::write(root.join("task-6"), "i am a file").unwrap();

    let active = Fixed::ok(&[2]);
    let removed = clean_stale(&root, &active).unwrap();
    assert_eq!(removed, 2, "task-1 and the 18-digit id");
    assert_eq!(active.calls.get(), 1);
    assert!(!root.join("task-1").exists());
    assert!(!root.join("task-123456789012345678").exists());
    assert!(root.join("task-2").is_dir(), "active task stays");
    for name in keep_dirs {
        assert!(root.join(name).is_dir(), "{name} must stay");
    }
    assert!(root.join("task-6").is_file(), "plain file must stay");
    assert!(root.is_dir());
}

#[test]
fn clean_stale_removes_empty_root_and_missing_root_is_zero() {
    let dir = TempDir::new("ov-stale-root");
    let root = dir.path().join("deploy-override");
    let active = Fixed::ok(&[]);
    assert_eq!(clean_stale(&root, &active).unwrap(), 0);
    assert_eq!(active.calls.get(), 0, "no folder, no API call");

    prepare_task_dir(&root, 3).unwrap();
    assert_eq!(clean_stale(&root, &active).unwrap(), 1);
    assert!(!root.exists(), "empty root is removed");
}

#[test]
fn clean_stale_does_not_call_api_without_candidates() {
    let dir = TempDir::new("ov-stale-nocand");
    let root = dir.path().join("deploy-override");
    std::fs::create_dir_all(root.join("task-0")).unwrap();
    std::fs::create_dir_all(root.join("task-abc")).unwrap();
    std::fs::write(root.join("task-7"), "file").unwrap();
    // The API would fail; with no candidate it must not even be asked.
    let active = Fixed::failing("api down");
    assert_eq!(clean_stale(&root, &active).unwrap(), 0);
    assert_eq!(active.calls.get(), 0);
    assert!(root.join("task-0").is_dir());
}

#[test]
fn clean_stale_deletes_nothing_when_api_fails() {
    let dir = TempDir::new("ov-stale-fail");
    let root = dir.path().join("deploy-override");
    let a = prepare_task_dir(&root, 11).unwrap();
    std::fs::write(a.join("a.properties"), SECRET).unwrap();
    let active = Fixed::failing("HTTP 503");
    let err = clean_stale(&root, &active).unwrap_err();
    assert_eq!(err, "HTTP 503");
    assert_eq!(active.calls.get(), 1);
    assert!(a.join("a.properties").is_file());
}

#[cfg(windows)]
#[test]
fn clean_stale_does_not_follow_links() {
    let dir = TempDir::new("ov-stale-link");
    let root = dir.path().join("deploy-override");
    std::fs::create_dir_all(&root).unwrap();
    let target = dir.path().join("precious");
    std::fs::create_dir_all(&target).unwrap();
    std::fs::write(target.join("data.txt"), "keep").unwrap();
    // A junction named like a candidate is not a real directory: not a candidate.
    let link = root.join("task-4");
    let made = std::process::Command::new("cmd")
        .args(["/C", "mklink", "/J"])
        .arg(&link)
        .arg(&target)
        .output()
        .unwrap();
    if !made.status.success() {
        return; // junction creation unavailable here; nothing to assert
    }
    let active = Fixed::failing("must not be asked");
    assert_eq!(clean_stale(&root, &active).unwrap(), 0);
    assert_eq!(active.calls.get(), 0);
    assert!(target.join("data.txt").is_file());
}

#[test]
fn startup_sweep_reports_success_and_failure() {
    let dir = TempDir::new("ov-sweep");
    let root = dir.path().join("deploy-override");
    prepare_task_dir(&root, 5).unwrap();
    assert!(startup_sweep(&root, &Fixed::ok(&[])));
    assert!(!root.exists());
    let kept = prepare_task_dir(&root, 6).unwrap();
    assert!(!startup_sweep(&root, &Fixed::failing("HTTP 503")));
    assert!(kept.is_dir(), "a failed sweep deletes nothing");
    // No folder at all counts as success without asking.
    assert!(startup_sweep(
        &dir.path().join("none"),
        &Fixed::failing("x")
    ));
}
