//! `patch::scan::Scanner` against what Java's `PatchScanner` did with the committed fixtures
//! (`contract/cases/patch-scan.json`, recorded by JDK 21 on `contract/patch-fixtures/`): the same shape, the same
//! entry hashes in the same (UTF-16) order, the same extracted files, and the same failures — fixed texts byte for
//! byte, IO failures by kind (the JDK's wording is not reproduced).

mod common;

use std::fs;
use std::io::{Cursor, Write};
use std::path::{Path, PathBuf};

use common::TempDir;
use netis_worker_rs::patch::glob::Ignore;
use netis_worker_rs::patch::javastr::java_cmp;
use netis_worker_rs::patch::scan::{ScanError, Scanner};
use serde_json::Value;
use sha2::{Digest, Sha256};

fn root() -> &'static Path {
    Path::new(env!("CARGO_MANIFEST_DIR"))
}

fn fixture(name: &str) -> PathBuf {
    root().join("contract/patch-fixtures").join(name)
}

fn cases_of(func: &str, min: usize) -> Vec<Value> {
    let text =
        fs::read_to_string(root().join("contract/cases/patch-scan.json")).expect("read cases");
    let all: Value = serde_json::from_str(&text).expect("parse cases");
    let list: Vec<Value> = all
        .as_array()
        .expect("a bare array of cases")
        .iter()
        .filter(|c| c["input"]["fn"] == func)
        .cloned()
        .collect();
    assert!(
        list.len() >= min,
        "patch-scan.json: {} {func} cases, expected at least {min}",
        list.len()
    );
    list
}

fn scanner(input: &Value) -> Scanner {
    let globs: Vec<String> = input["ignore"]
        .as_array()
        .expect("ignore list")
        .iter()
        .map(|g| g.as_str().expect("glob").to_string())
        .collect();
    Scanner::new(Ignore::new(&globs))
}

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

/// A failure as Java recorded it: `kind` patch (fixed text, compared byte for byte), io (an `IOException`; the JDK's
/// message and the exact subclass are not ours to reproduce — `ScanError::Io` carries the message only) or other (a
/// non-IO exception, compared by class).
fn check_failure(name: &str, got: &ScanError, expected: &Value) {
    let kind = expected["kind"].as_str().expect("failure kind");
    match kind {
        "patch" => assert_eq!(
            got,
            &ScanError::Patch(expected["error"].as_str().expect("error text").to_string()),
            "{name}"
        ),
        "io" => {
            let class = expected["exception"].as_str().expect("exception class");
            assert!(
                ["ZipException", "EOFException", "IOException"].contains(&class),
                "{name}: {class} is not an IOException the scanner can meet"
            );
            assert!(
                matches!(got, ScanError::Io(m) if !m.is_empty()),
                "{name}: {got:?}"
            );
        }
        "other" => match got {
            ScanError::Other { class, .. } => {
                assert_eq!(
                    *class,
                    expected["exception"].as_str().expect("class"),
                    "{name}"
                )
            }
            _ => panic!("{name}: expected a non-IO failure, got {got:?}"),
        },
        _ => panic!("{name}: unknown failure kind {kind}"),
    }
}

#[test]
fn scan_matches_java() {
    let cases = cases_of("scan", 34);
    let (mut ok, mut failed) = (0, 0);
    for case in &cases {
        let name = case["name"].as_str().expect("case name");
        let input = &case["input"];
        let expected = &case["expected"];
        let got = scanner(input).scan(&fixture(input["file"].as_str().expect("file")));
        if expected.get("error").is_some() {
            let err = got.expect_err(name);
            check_failure(name, &err, expected);
            failed += 1;
            continue;
        }
        let tree = got.unwrap_or_else(|e| panic!("{name}: {e:?}"));
        assert_eq!(
            tree.shape,
            expected["shape"].as_str().expect("shape"),
            "{name}"
        );
        let order: Vec<&str> = tree.hashes.keys().map(|k| k.0.as_str()).collect();
        let expected_order: Vec<&str> = expected["order"]
            .as_array()
            .expect("order")
            .iter()
            .map(|p| p.as_str().expect("path"))
            .collect();
        assert_eq!(order, expected_order, "{name}: entry order");
        let hashes = expected["hashes"].as_object().expect("hashes");
        assert_eq!(hashes.len(), tree.hashes.len(), "{name}");
        for (path, hash) in &tree.hashes {
            assert_eq!(
                Some(hash.as_str()),
                hashes[&path.0].as_str(),
                "{name}: hash of {}",
                path.0
            );
        }
        ok += 1;
    }
    assert!(ok >= 20 && failed >= 10, "{ok} ok / {failed} failed scans");
}

/// Regular files under `dir`, as `path → sha256` in Java's (UTF-16) order, paths with `/`.
fn files_under(dir: &Path) -> Vec<(String, String)> {
    fn walk(base: &Path, dir: &Path, out: &mut Vec<(String, String)>) {
        let Ok(rd) = fs::read_dir(dir) else { return };
        for e in rd {
            let path = e.expect("dir entry").path();
            if path.is_dir() {
                walk(base, &path, out);
            } else {
                let rel = path
                    .strip_prefix(base)
                    .expect("under base")
                    .components()
                    .map(|c| c.as_os_str().to_string_lossy().into_owned())
                    .collect::<Vec<_>>()
                    .join("/");
                let bytes = fs::read(&path).expect("read extracted file");
                out.push((rel, hex(&Sha256::digest(&bytes))));
            }
        }
    }
    let mut out = Vec::new();
    walk(dir, dir, &mut out);
    out.sort_by(|a, b| java_cmp(&a.0, &b.0));
    out
}

/// Extract failures that come during or after the walk and so may leave files copied before them: a wanted path the
/// walk never meets (checked after it), a bad entry name further on, a second war of the same name.
const WRITES_BEFORE_FAILING: &[&str] = &[
    "extract/single-missing-and-present",
    "extract/dotdot-entry-in-artifact",
    "extract/dupwar",
];

#[test]
fn extract_matches_java() {
    let cases = cases_of("extract", 27);
    let (mut ok, mut failed) = (0, 0);
    for case in &cases {
        let name = case["name"].as_str().expect("case name");
        let input = &case["input"];
        let expected = &case["expected"];
        let paths: Vec<String> = input["paths"]
            .as_array()
            .expect("paths")
            .iter()
            .map(|p| p.as_str().expect("path").to_string())
            .collect();
        let tmp = TempDir::new("patch-extract");
        let dest = tmp.path().join("out");
        fs::create_dir_all(&dest).expect("create dest");
        let got = scanner(input).extract(
            &fixture(input["file"].as_str().expect("file")),
            &paths,
            &dest,
        );
        if expected.get("error").is_some() {
            let err = got.expect_err(name);
            check_failure(name, &err, expected);
            // Java copies during the walk and finds "not found" only after it, so a failure in or after the walk
            // keeps what it wrote before; every other failure comes before anything is written.
            let written: Vec<String> = files_under(&dest).into_iter().map(|(p, _)| p).collect();
            assert!(
                written.iter().all(|p| paths.contains(p)),
                "{name}: wrote {written:?}"
            );
            if !WRITES_BEFORE_FAILING.contains(&name) {
                assert!(written.is_empty(), "{name}: wrote {written:?}");
            }
            failed += 1;
            continue;
        }
        got.unwrap_or_else(|e| panic!("{name}: {e:?}"));
        let expected_files: Vec<(String, String)> = expected["files"]
            .as_array()
            .expect("files")
            .iter()
            .map(|f| {
                (
                    f["path"].as_str().expect("path").to_string(),
                    f["sha256"].as_str().expect("sha256").to_string(),
                )
            })
            .collect();
        assert_eq!(files_under(&dest), expected_files, "{name}");
        ok += 1;
    }
    assert!(
        ok >= 10 && failed >= 10,
        "{ok} ok / {failed} failed extracts"
    );
}

/// The fixture whose names sort differently by UTF-16 unit and by code point: Java's TreeMap puts `a😀.txt`
/// (0xD83D…) before `aＡ.txt` (0xFF21), Rust's `str` order the other way round.
#[test]
fn utf16_order_case() {
    let scanner = Scanner::new(Ignore::new(&[]));
    let tree = scanner
        .scan(&fixture("utf16-order.war"))
        .expect("scan utf16-order.war");
    let order: Vec<&str> = tree.hashes.keys().map(|k| k.0.as_str()).collect();
    assert_eq!(order, ["a.txt", "a😀.txt", "aＡ.txt"]);
    let mut by_code_point = order.clone();
    by_code_point.sort();
    assert_ne!(
        by_code_point, order,
        "the fixture must tell the two orders apart"
    );
}

fn zip_bytes(entries: &[(&str, &[u8])]) -> Vec<u8> {
    let mut buf = Cursor::new(Vec::new());
    {
        let mut zip = zip::ZipWriter::new(&mut buf);
        let options = zip::write::SimpleFileOptions::default()
            .compression_method(zip::CompressionMethod::Stored);
        for (name, bytes) in entries {
            zip.start_file(*name, options).expect("start entry");
            zip.write_all(bytes).expect("write entry");
        }
        zip.finish().expect("finish zip");
    }
    buf.into_inner()
}

/// `ZipInputStream` throws `IllegalArgumentException` (not an `IOException`) for an entry name that is not UTF-8; Java's
/// scanner lets it through, so the failure is `other` with that class. No committed fixture puts `name-euckr.war`
/// where `ZipInputStream` reads it (Java's `ZipFile` already refuses it as the outer artifact), so these are built here.
#[test]
fn malformed_names_read_by_the_stream_reader_are_other() {
    let euckr = fs::read(fixture("name-euckr.war")).expect("read fixture");
    let tmp = TempDir::new("patch-other");

    // as a nested jar of a war: jarHash reads it with ZipInputStream
    let war = tmp.path().join("app.war");
    fs::write(
        &war,
        zip_bytes(&[("index.jsp", b"<html/>"), ("WEB-INF/lib/x.jar", &euckr)]),
    )
    .unwrap();
    let scanner = Scanner::new(Ignore::new(&[]));
    match scanner.scan(&war) {
        Err(ScanError::Other { class, message }) => {
            assert_eq!(class, "IllegalArgumentException");
            assert!(!message.is_empty());
        }
        other => panic!("nested jar: {other:?}"),
    }
    // extracting the jar copies its bytes without reading inside it
    let out = tmp.path().join("out-war");
    scanner
        .extract(&war, &["WEB-INF/lib/x.jar".to_string()], &out)
        .expect("extract the jar as is");
    assert_eq!(fs::read(out.join("WEB-INF/lib/x.jar")).unwrap(), euckr);

    // as a war of a bundle: walkWar reads it with ZipInputStream, past its first (ASCII) entry
    let bundle = tmp.path().join("bundle.zip");
    fs::write(&bundle, zip_bytes(&[("x.war", &euckr)])).unwrap();
    for result in [
        scanner.scan(&bundle).map(|_| ()),
        scanner.extract(
            &bundle,
            &["x/ok.txt".to_string()],
            &tmp.path().join("out-zip"),
        ),
    ] {
        match result {
            Err(ScanError::Other { class, .. }) => assert_eq!(class, "IllegalArgumentException"),
            other => panic!("bundled war: {other:?}"),
        }
    }
}

/// The entry lines of a nested jar are sorted like Java's `sort(null)`, by UTF-16 unit: `a😀` (0xD83D…) before `aＡ`
/// (0xFF21), the reverse of Rust's `str` order. No committed fixture has such a jar, so the hash is computed here from
/// the lines in Java's order.
#[test]
fn nested_jar_lines_sort_in_java_order() {
    let tmp = TempDir::new("patch-jar-order");
    let jar = zip_bytes(&[("aＡ.class", b"full-width"), ("a😀.class", b"emoji")]);
    let war = tmp.path().join("app.war");
    fs::write(&war, zip_bytes(&[("WEB-INF/lib/x.jar", &jar)])).unwrap();
    let tree = Scanner::new(Ignore::new(&[])).scan(&war).expect("scan");
    let line = |name: &str, body: &[u8]| format!("{name}\0{}\n", hex(&Sha256::digest(body)));
    let java_order = line("a😀.class", b"emoji") + &line("aＡ.class", b"full-width");
    let code_point_order = line("aＡ.class", b"full-width") + &line("a😀.class", b"emoji");
    let got = tree.hashes.values().next().expect("one entry").clone();
    assert_eq!(got, hex(&Sha256::digest(java_order.as_bytes())));
    assert_ne!(got, hex(&Sha256::digest(code_point_order.as_bytes())));
}

/// Java's drive check is `matches("^[A-Za-z]:.*")`, whose `.` stops at a line terminator: `C:` followed by one is an
/// ordinary relative name, kept in the tree. No committed fixture has such a name.
#[test]
fn drive_check_stops_at_line_terminators() {
    let tmp = TempDir::new("patch-drive-terminator");
    let scanner = Scanner::new(Ignore::new(&[]));
    for name in ["C:\nx", "C:x\r", "d:\u{2028}", "Z:a\u{85}b"] {
        let war = tmp.path().join("app.war");
        fs::write(&war, zip_bytes(&[(name, b"body")])).unwrap();
        let tree = scanner
            .scan(&war)
            .unwrap_or_else(|e| panic!("{name:?}: {e}"));
        let keys: Vec<&str> = tree.hashes.keys().map(|k| k.as_str()).collect();
        assert_eq!(keys, [name], "{name:?}");
    }
    let war = tmp.path().join("app.war");
    fs::write(&war, zip_bytes(&[("C:x\ty", b"body")])).unwrap();
    assert_eq!(
        scanner.scan(&war),
        Err(ScanError::Patch(
            "압축 항목 경로가 잘못됐습니다: C:x\ty".into()
        ))
    );
}

/// A nested jar's hash covers every byte when the jar has no entries Java can read, and only the entry lines when it
/// has some: a war holding the same jar twice under two names gets two equal hashes, and an uppercase `.JAR` is a jar.
#[test]
fn nested_jars_are_hashed_by_entry_content() {
    let tmp = TempDir::new("patch-jar");
    let jar_a = zip_bytes(&[("a/A.class", b"one"), ("META-INF/MANIFEST.MF", b"x: 1\n")]);
    let jar_b = zip_bytes(&[("META-INF/MANIFEST.MF", b"x: 2\n"), ("a/A.class", b"one")]);
    let war = tmp.path().join("APP.WAR");
    fs::write(
        &war,
        zip_bytes(&[
            ("lib/a.jar", &jar_a),
            ("lib/B.JAR", &jar_b),
            ("lib/c.txt", &jar_a),
        ]),
    )
    .unwrap();
    let tree = Scanner::new(Ignore::new(&["META-INF/MANIFEST.MF".to_string()]))
        .scan(&war)
        .expect("scan");
    assert_eq!(tree.shape, "single:war");
    let hash = |p: &str| {
        tree.hashes
            .iter()
            .find(|(k, _)| k.0 == p)
            .map(|(_, h)| h.clone())
            .unwrap()
    };
    // the manifests differ and are ignored inside the jars; entry order and timestamps do not count
    assert_eq!(hash("lib/a.jar"), hash("lib/B.JAR"));
    // a .txt is hashed by its bytes
    assert_eq!(hash("lib/c.txt"), hex(&Sha256::digest(&jar_a)));
    assert_ne!(hash("lib/a.jar"), hash("lib/c.txt"));
}

/// On Windows, Java's `root.resolve(p)` refuses a name with `:`, `?`, … or a step ending in a space
/// (`InvalidPathException`, not an IOException) before anything is written, and a NUL step fails when copied (an
/// IOException). Rust std would write the first kind somewhere else (`a/b:c` → `a\b` plus an alternate data stream,
/// `a/x /y` → `a\x\y`) and the NUL one to the device, reporting success. The bad path sorts after a good one here, so
/// an empty destination shows the check came before the walk.
#[cfg(windows)]
#[test]
fn windows_rejects_what_java_cannot_write() {
    let tmp = TempDir::new("patch-windows-names");
    let scanner = Scanner::new(Ignore::new(&[]));
    let rejected: [(&str, Option<&str>); 4] = [
        ("a/b:c", Some("Illegal char <:> at index 3: a/b:c")),
        ("a/x /y", Some("Trailing char < > at index 3: a/x /y")),
        ("a/b?c", Some("Illegal char <?> at index 3: a/b?c")),
        ("a/NUL", None),
    ];
    for (i, (bad, java_message)) in rejected.into_iter().enumerate() {
        let war = tmp.path().join(format!("app{i}.war"));
        fs::write(&war, zip_bytes(&[("a/a.txt", b"good"), (bad, b"bad")])).unwrap();
        let dest = tmp.path().join(format!("out{i}"));
        fs::create_dir_all(&dest).unwrap();
        let got = scanner.extract(&war, &["a/a.txt".to_string(), bad.to_string()], &dest);
        match (java_message, got) {
            (Some(message), Err(ScanError::Other { class, message: m })) => {
                assert_eq!(class, "InvalidPathException", "{bad:?}");
                assert_eq!(m, message, "{bad:?}");
            }
            (None, Err(ScanError::Io(m))) => assert!(m.starts_with("a/NUL: "), "{m}"),
            (_, other) => panic!("{bad:?}: {other:?}"),
        }
        assert_eq!(files_under(&dest), Vec::new(), "{bad:?}");
        assert_eq!(fs::read_dir(&dest).unwrap().count(), 0, "{bad:?}");
    }
    // still written, as by Java: CON, COM1 and nul.txt are ordinary files there
    let war = tmp.path().join("ok.war");
    let names = ["a/CON", "a/COM1", "a/nul.txt"];
    fs::write(
        &war,
        zip_bytes(&[("a/CON", b"1"), ("a/COM1", b"2"), ("a/nul.txt", b"3")]),
    )
    .unwrap();
    let dest = tmp.path().join("out-ok");
    fs::create_dir_all(&dest).unwrap();
    let wanted: Vec<String> = names.iter().map(|n| n.to_string()).collect();
    scanner.extract(&war, &wanted, &dest).expect("extract");
    for (name, body) in names.iter().zip([b"1", b"2", b"3"]) {
        assert_eq!(fs::read(dest.join(name)).unwrap(), body, "{name}");
    }
}
