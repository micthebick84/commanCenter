//! The per-repo hash list store, the PATCH-INFO.txt / DELETED.txt texts and the patch zip, against what Java recorded:
//! `contract/cases/patch-manifest.json`, `contract/cases/patch-info.json` and the manifest file Java wrote
//! (`contract/patch-manifest-java.json`). The manifest Rust writes is pinned in `tests/data/patch-manifest-rust.json`
//! (regenerate with `NETIS_UPDATE_GOLDEN=1`); the Java test `PatchManifestCrossReadTest` loads that same file.

use std::collections::BTreeSet;
use std::fs::{self, File, OpenOptions};
use std::io::{BufReader, Read};
use std::path::{Path, PathBuf};
use std::time::{Duration, SystemTime};

use netis_worker_rs::contract::patch_constants;
use netis_worker_rs::patch::diff::{PatchDelta, PatchTree};
use netis_worker_rs::patch::info::{
    PatchInfoDoc, deleted_text, format_created_at, info_text, now_seoul,
};
use netis_worker_rs::patch::javastr::JavaString;
use netis_worker_rs::patch::manifest::{ManifestStore, key};
use netis_worker_rs::patch::zipwrite::{count_patch_files, write};
use netis_worker_rs::zipread::CentralZip;
use serde_json::Value;
use time::{OffsetDateTime, UtcOffset};

fn root() -> &'static Path {
    Path::new(env!("CARGO_MANIFEST_DIR"))
}

fn cases(file: &str, min: usize) -> Vec<Value> {
    let text =
        fs::read_to_string(root().join("contract/cases").join(file)).expect("read case file");
    let all: Value = serde_json::from_str(&text).expect("parse case file");
    let list = all.as_array().expect("a bare array of cases").clone();
    assert!(list.len() >= min, "{file}: {} cases, min {min}", list.len());
    list
}

fn temp(name: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!("netis-patch-store-{}-{name}", std::process::id()));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).unwrap();
    dir
}

fn tree_of(v: &Value) -> PatchTree {
    PatchTree {
        shape: v["shape"].as_str().expect("shape").to_string(),
        hashes: v["hashes"]
            .as_object()
            .expect("hashes")
            .iter()
            .map(|(k, h)| (JavaString(k.clone()), h.as_str().expect("hash").to_string()))
            .collect(),
    }
}

fn strings(v: &Value) -> Vec<String> {
    v.as_array()
        .map(|a| a.iter().map(|s| s.as_str().unwrap().to_string()).collect())
        .unwrap_or_default()
}

fn rel(p: &Path) -> String {
    p.to_string_lossy().replace('\\', "/")
}

#[test]
fn manifest_key_cases() {
    let mut n = 0;
    for case in cases("patch-manifest.json", 41) {
        let i = &case["input"];
        if i["fn"] != "key" {
            continue;
        }
        let ignore = strings(&i["ignore"]);
        let got = key(
            i["command"].as_str(),
            i["toolchain"].as_str(),
            i["artifact"].as_str(),
            &ignore,
        );
        assert_eq!(got, case["expected"].as_str().unwrap(), "{}", case["name"]);
        n += 1;
    }
    assert_eq!(n, 16);
}

#[test]
fn manifest_file_name_cases() {
    let mut n = 0;
    for case in cases("patch-manifest.json", 41) {
        let i = &case["input"];
        if i["fn"] != "file" {
            continue;
        }
        let got = ManifestStore::file_name(
            i["repoKey"].as_str().unwrap(),
            i["commit"].as_str().unwrap(),
            i["key"].as_str().unwrap(),
        );
        assert_eq!(
            rel(&got),
            case["expected"].as_str().unwrap(),
            "{}",
            case["name"]
        );
        n += 1;
    }
    assert_eq!(n, 9);
}

#[test]
fn save_load_cases() {
    let mut n = 0;
    for case in cases("patch-manifest.json", 41) {
        let i = &case["input"];
        if i["fn"] != "saveLoad" {
            continue;
        }
        n += 1;
        let name = case["name"].as_str().unwrap();
        let dir = temp(&format!("saveload-{n}"));
        let store = ManifestStore::new(dir.clone(), 20);
        let exp = &case["expected"];
        // a repo key or key the caller does not have (Java null) never reaches the store in Rust
        let (Some(repo), Some(commit), Some(k)) = (
            i["repoKey"].as_str(),
            i["commit"].as_str(),
            i["key"].as_str(),
        ) else {
            assert_eq!(exp["loaded"], false, "{name}");
            continue;
        };
        if i.get("tree").is_some() {
            let tree = tree_of(&i["tree"]);
            store.save(repo, commit, k, &tree);
            let file = dir.join(ManifestStore::file_name(repo, commit, k));
            if exp["fileWritten"] == false {
                assert!(!file.exists(), "{name}: file written");
                assert!(store.load(repo, commit, k).is_none(), "{name}");
                continue;
            }
            assert_eq!(
                rel(&ManifestStore::file_name(repo, commit, k)),
                exp["file"].as_str().unwrap(),
                "{name}"
            );
            let stored: Value = serde_json::from_slice(&fs::read(&file).unwrap()).unwrap();
            assert_eq!(stored, exp["storedJson"], "{name}");
            // the keys are written in Java (UTF-16) order, not the order of serde_json's map
            let text = fs::read_to_string(&file).unwrap();
            let pos = |s: &str| text.find(s).unwrap();
            assert!(pos("\"a/x.jar\"") < pos("\"a😀\"") && pos("\"a😀\"") < pos("\"aＡ\""));
            assert_eq!(store.load(repo, commit, k), Some(tree), "{name}");
            assert_eq!(
                tree_of(&exp["loaded"]),
                store.load(repo, commit, k).unwrap()
            );
        } else {
            if let Some(content) = i["fileContent"].as_str() {
                let file = dir.join(ManifestStore::file_name(repo, commit, k));
                fs::create_dir_all(file.parent().unwrap()).unwrap();
                fs::write(&file, content).unwrap();
            }
            let got = store.load(repo, commit, k);
            assert_eq!(got.is_some(), exp["loaded"] == true, "{name}");
        }
        let _ = fs::remove_dir_all(&dir);
    }
    assert_eq!(n, 16);
}

#[test]
fn load_rejects_bad_commit() {
    let dir = temp("badcommit");
    let store = ManifestStore::new(dir.clone(), 20);
    let good = "0123456789abcdef0123456789abcdef01234567";
    let k = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    let tree = PatchTree {
        shape: "single:war".into(),
        hashes: Default::default(),
    };
    store.save("acme/widgets", good, k, &tree);
    let content = fs::read(dir.join(ManifestStore::file_name("acme/widgets", good, k))).unwrap();
    // put the good file under bad commits too: load must still refuse them by the commit alone
    for bad in [
        "0123456789ABCDEF0123456789ABCDEF01234567",
        "0123456789abcdef0123456789abcdef0123456",
        "0123456789abcdef0123456789abcdef012345670",
        "gggggggggggggggggggggggggggggggggggggggg",
        "",
    ] {
        let f = dir.join(ManifestStore::file_name("acme/widgets", bad, k));
        fs::create_dir_all(f.parent().unwrap()).unwrap();
        // a plain write (not a copy): on a case-insensitive disk the upper-case name is the good file itself
        fs::write(&f, &content).unwrap_or_else(|e| panic!("write {f:?}: {e}"));
        assert!(store.load("acme/widgets", bad, k).is_none(), "{bad:?}");
    }
    assert!(store.load("acme/widgets", good, k).is_some());
    let _ = fs::remove_dir_all(&dir);
}

fn java_sample_tree() -> PatchTree {
    let pairs = [
        ("b/y.txt", "h2"),
        ("a/x.jar", "h1"),
        ("a\u{1F600}", "h3"),
        ("a\u{FF21}", "h4"),
        ("한글/파일.txt", "h5"),
    ];
    PatchTree {
        shape: "bundle:[a.war, b.war]".into(),
        hashes: pairs
            .iter()
            .map(|(k, h)| (JavaString(k.to_string()), h.to_string()))
            .collect(),
    }
}

const COMMIT: &str = "0123456789abcdef0123456789abcdef01234567";
const LONG_KEY: &str = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

#[test]
fn reads_java_manifest() {
    let dir = temp("readjava");
    let store = ManifestStore::new(dir.clone(), 20);
    let target = dir.join(ManifestStore::file_name("acme/widgets", COMMIT, LONG_KEY));
    fs::create_dir_all(target.parent().unwrap()).unwrap();
    fs::copy(root().join("contract/patch-manifest-java.json"), &target).unwrap();
    assert_eq!(
        store.load("acme/widgets", COMMIT, LONG_KEY),
        Some(java_sample_tree())
    );
    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn writes_rust_manifest_golden() {
    let dir = temp("rustgolden");
    let store = ManifestStore::new(dir.clone(), 20);
    store.save("acme/widgets", COMMIT, LONG_KEY, &java_sample_tree());
    let written = fs::read(dir.join(ManifestStore::file_name("acme/widgets", COMMIT, LONG_KEY)))
        .expect("manifest written");
    let golden = root().join("tests/data/patch-manifest-rust.json");
    if std::env::var_os("NETIS_UPDATE_GOLDEN").is_some() {
        fs::write(&golden, &written).unwrap();
    }
    assert_eq!(
        String::from_utf8(written).unwrap(),
        fs::read_to_string(&golden).expect("golden exists (NETIS_UPDATE_GOLDEN=1 writes it)")
    );
    let _ = fs::remove_dir_all(&dir);
}

fn set_mtime(path: &Path, secs: u64) {
    let f = OpenOptions::new().write(true).open(path).unwrap();
    f.set_modified(SystemTime::UNIX_EPOCH + Duration::from_secs(secs))
        .unwrap();
}

#[test]
fn prunes_to_keep() {
    let dir = temp("prune");
    let keep = patch_constants().keep_manifests as usize;
    assert_eq!(keep, 20);
    let store = ManifestStore::new(dir.clone(), keep);
    let tree = java_sample_tree();
    let commit = |i: usize| format!("{i:040x}");
    // 20 files with explicit, increasing times; commit 0 is the oldest
    for i in 0..keep {
        store.save("acme/widgets", &commit(i), LONG_KEY, &tree);
        let f = dir.join(ManifestStore::file_name(
            "acme/widgets",
            &commit(i),
            LONG_KEY,
        ));
        set_mtime(&f, 1_000_000 + i as u64 * 10);
    }
    let folder = dir.join("acme+widgets");
    assert_eq!(fs::read_dir(&folder).unwrap().count(), 20);
    // the 21st is newest (now): the oldest one goes
    store.save("acme/widgets", &commit(99), LONG_KEY, &tree);
    let names: BTreeSet<String> = fs::read_dir(&folder)
        .unwrap()
        .map(|e| e.unwrap().file_name().to_string_lossy().into_owned())
        .collect();
    assert_eq!(names.len(), 20);
    let file = |i: usize| {
        rel(&ManifestStore::file_name(
            "acme/widgets",
            &commit(i),
            LONG_KEY,
        ))
        .rsplit('/')
        .next()
        .unwrap()
        .to_string()
    };
    assert!(!names.contains(&file(0)), "oldest kept");
    assert!(names.contains(&file(1)) && names.contains(&file(19)) && names.contains(&file(99)));
    // another repo folder is not touched
    store.save("other/repo", &commit(1), LONG_KEY, &tree);
    assert_eq!(fs::read_dir(&folder).unwrap().count(), 20);
    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn save_never_fails_the_caller() {
    let dir = temp("savefail");
    // the store folder is a file: creating the repo folder fails, save only warns
    let blocker = dir.join("blocked");
    fs::write(&blocker, "x").unwrap();
    let store = ManifestStore::new(blocker, 20);
    store.save("acme/widgets", COMMIT, LONG_KEY, &java_sample_tree());
    assert!(store.load("acme/widgets", COMMIT, LONG_KEY).is_none());
    let _ = fs::remove_dir_all(&dir);
}

fn doc_of(i: &Value) -> PatchInfoDoc {
    let at = &i["createdAt"];
    let offset = at["offset"].as_str().unwrap();
    let sign = if offset.starts_with('-') { -1 } else { 1 };
    let h: i8 = offset[1..3].parse().unwrap();
    let m: i8 = offset[4..6].parse().unwrap();
    let off = UtcOffset::from_hms(sign * h, sign * m, 0).unwrap();
    let created = OffsetDateTime::from_unix_timestamp(at["epochSecond"].as_i64().unwrap())
        .unwrap()
        .replace_nanosecond(at["nano"].as_u64().unwrap() as u32)
        .unwrap()
        .to_offset(off);
    PatchInfoDoc {
        task_id: i["taskId"].as_i64().unwrap(),
        title: i["title"].as_str().unwrap().to_string(),
        repo_alias: i["repoAlias"].as_str().unwrap().to_string(),
        before: i["beforeSha"].as_str().unwrap().to_string(),
        after: i["afterSha"].as_str().unwrap().to_string(),
        created_at: created,
        command: i["command"].as_str().unwrap().to_string(),
        delta: PatchDelta {
            added: strings(&i["delta"]["added"]),
            changed: strings(&i["delta"]["changed"]),
            deleted: strings(&i["delta"]["deleted"]),
        },
        source_changes: strings(&i["sourceChanges"]),
    }
}

#[test]
fn info_text_cases() {
    let mut n = 0;
    for case in cases("patch-info.json", 14) {
        let i = &case["input"];
        if i["fn"] != "infoText" {
            continue;
        }
        n += 1;
        assert_eq!(
            info_text(&doc_of(i)),
            case["expected"].as_str().unwrap(),
            "{}",
            case["name"]
        );
    }
    assert_eq!(n, 11);
}

#[test]
fn deleted_text_cases() {
    let mut n = 0;
    for case in cases("patch-info.json", 14) {
        let i = &case["input"];
        if i["fn"] != "deletedText" {
            continue;
        }
        n += 1;
        let list = strings(&i["deleted"]);
        assert_eq!(
            deleted_text(&list),
            case["expected"].as_str().unwrap(),
            "{}",
            case["name"]
        );
    }
    assert_eq!(n, 3);
}

#[test]
fn created_at_formatting() {
    let t = |s, nano, h, m| {
        OffsetDateTime::from_unix_timestamp(s)
            .unwrap()
            .replace_nanosecond(nano)
            .unwrap()
            .to_offset(UtcOffset::from_hms(h, m, 0).unwrap())
    };
    assert_eq!(
        format_created_at(t(1797294600, 0, 9, 0)),
        "2026-12-15T09:30:00+09:00"
    );
    assert_eq!(
        format_created_at(t(1797294600, 0, 0, 0)),
        "2026-12-15T00:30:00Z"
    );
    assert_eq!(
        format_created_at(t(1797294600, 10_000_000, -3, -30)),
        "2026-12-14T21:00:00.01-03:30"
    );
    assert_eq!(
        format_created_at(t(1797294600, 999_999_999, 9, 0)),
        "2026-12-15T09:30:00.999999999+09:00"
    );
    assert_eq!(now_seoul().offset(), UtcOffset::from_hms(9, 0, 0).unwrap());
}

fn write_doc() -> PatchInfoDoc {
    let case = cases("patch-info.json", 14).remove(0);
    doc_of(&case["input"])
}

#[test]
fn zip_has_same_entries_and_contents() {
    let dir = temp("zipwrite");
    let patch = dir.join("patch-src");
    fs::create_dir_all(patch.join("WEB-INF/lib")).unwrap();
    fs::create_dir_all(patch.join("empty-dir")).unwrap();
    fs::write(patch.join("index.jsp"), b"<html>\r\n").unwrap();
    fs::write(patch.join("WEB-INF/lib/a.jar"), vec![7u8; 100_000]).unwrap();
    fs::write(patch.join("한글.txt"), "내용".as_bytes()).unwrap();
    let zip = dir.join("out.zip");
    let doc = write_doc();
    write(&zip, &patch, &doc).unwrap();

    let mut z = CentralZip::open(BufReader::new(File::open(&zip).unwrap())).unwrap();
    let names: BTreeSet<String> = z.entries().iter().map(|e| e.name.clone()).collect();
    let want: BTreeSet<String> = [
        "PATCH-INFO.txt",
        "DELETED.txt",
        "patch/index.jsp",
        "patch/WEB-INF/lib/a.jar",
        "patch/한글.txt",
    ]
    .iter()
    .map(|s| s.to_string())
    .collect();
    assert_eq!(names, want);
    assert_eq!(z.entries().len(), 5, "no duplicate or directory entries");
    let read = |z: &mut CentralZip<BufReader<File>>, name: &str| {
        let i = z.entries().iter().position(|e| e.name == name).unwrap();
        let mut v = Vec::new();
        z.reader(i).unwrap().read_to_end(&mut v).unwrap();
        v
    };
    assert_eq!(read(&mut z, "PATCH-INFO.txt"), info_text(&doc).into_bytes());
    assert_eq!(
        read(&mut z, "DELETED.txt"),
        deleted_text(&doc.delta.deleted).into_bytes()
    );
    assert_eq!(read(&mut z, "patch/index.jsp"), b"<html>\r\n");
    assert_eq!(read(&mut z, "patch/WEB-INF/lib/a.jar"), vec![7u8; 100_000]);
    assert_eq!(read(&mut z, "patch/한글.txt"), "내용".as_bytes());
    assert_eq!(count_patch_files(&zip).unwrap(), 3);
    assert!(count_patch_files(&dir.join("missing.zip")).is_err());
    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn zip_of_empty_patch_dir_has_only_the_texts() {
    let dir = temp("zipempty");
    let patch = dir.join("p");
    fs::create_dir_all(&patch).unwrap();
    let zip = dir.join("out.zip");
    write(&zip, &patch, &write_doc()).unwrap();
    assert_eq!(count_patch_files(&zip).unwrap(), 0);
    let z = CentralZip::open(BufReader::new(File::open(&zip).unwrap())).unwrap();
    assert_eq!(z.entries().len(), 2);
    let _ = fs::remove_dir_all(&dir);
}

const UNSAFE_REPO_KEYS: [&str; 9] = [
    "../x",
    "a/../../x",
    "..",
    "C:/x",
    "/abs",
    "a\\b",
    "a//b",
    "",
    "a/./b",
];

#[test]
fn unsafe_repo_keys_never_leave_the_store() {
    let outer = temp("escape");
    let dir = outer.join("store");
    fs::create_dir_all(&dir).unwrap();
    let store = ManifestStore::new(dir.clone(), 1);
    let tree = java_sample_tree();
    // a json file a prune outside the store would delete
    let sentinel = outer.join("sentinel.json");
    fs::write(&sentinel, "{}").unwrap();
    // and a manifest really sitting where `..` would lead: still not read
    let planted = outer.join(format!("{COMMIT}-0123456789abcdef.json"));
    fs::write(&planted, r#"{"shape":"s","hashes":{}}"#).unwrap();
    let before = fs::read_dir(&outer).unwrap().count();
    for bad in UNSAFE_REPO_KEYS {
        store.save(bad, COMMIT, LONG_KEY, &tree);
        assert!(store.load(bad, COMMIT, LONG_KEY).is_none(), "{bad:?}");
    }
    // a key with a separator would leave the repo folder too
    store.save("acme/widgets", COMMIT, "../../sentinel", &tree);
    assert!(
        sentinel.is_file() && planted.is_file(),
        "a file outside was removed"
    );
    assert_eq!(
        fs::read_dir(&outer).unwrap().count(),
        before,
        "written beside the store"
    );
    assert_eq!(
        fs::read_dir(&dir).unwrap().count(),
        0,
        "written in the store"
    );
    // the real shapes (GitHub, GitLab with '+', no owner) still work
    for ok in ["owner/repo", "_gitlab/group+sub/widgets", "widgets"] {
        store.save(ok, COMMIT, LONG_KEY, &tree);
        assert_eq!(store.load(ok, COMMIT, LONG_KEY), Some(tree.clone()), "{ok}");
    }
    let _ = fs::remove_dir_all(&outer);
}
