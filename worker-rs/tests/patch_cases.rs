//! The pure patch modules against what Java recorded: `contract/cases/patch-{base,diff,glob,ignore}.json`
//! (bare arrays `[{name, input:{fn,…}, expected}]`, errors as `expected:{error}`), plus the UTF-16 string helpers
//! and the rule that every fixed patch text the Rust sources use is a text of `contract/patch-texts.json`.

use std::collections::BTreeSet;
use std::fs;
use std::path::Path;

use netis_worker_rs::contract::{has_patch_text, patch_constants};
use netis_worker_rs::patch::base::resolve;
use netis_worker_rs::patch::diff::{PatchTree, diff};
use netis_worker_rs::patch::glob::{Ignore, parse_ignore_env};
use netis_worker_rs::patch::javastr::{JavaString, head_utf16, java_cmp, tail_utf16};
use serde_json::Value;

fn root() -> &'static Path {
    Path::new(env!("CARGO_MANIFEST_DIR"))
}

/// The cases of one file, which must hold at least `min` of them (a truncated file fails here, not silently).
fn cases(file: &str, min: usize) -> Vec<Value> {
    let text =
        fs::read_to_string(root().join("contract/cases").join(file)).expect("read case file");
    let all: Value = serde_json::from_str(&text).expect("parse case file");
    let list = all.as_array().expect("a bare array of cases").clone();
    assert!(
        list.len() >= min,
        "{file}: {} cases, expected at least {min}",
        list.len()
    );
    list
}

fn name_of(case: &Value) -> &str {
    case["name"].as_str().expect("case name")
}

fn strings(v: &Value) -> Vec<String> {
    v.as_array()
        .expect("string list")
        .iter()
        .map(|s| s.as_str().expect("string").to_string())
        .collect()
}

#[test]
fn base_cases() {
    for case in cases("patch-base.json", 19) {
        let name = name_of(&case);
        let input = &case["input"];
        assert_eq!(input["fn"], "resolve", "{name}");
        // Java treats a null merge sha like a blank one (`mergeSha == null || mergeSha.isBlank()`).
        let merge = input["mergeSha"].as_str().unwrap_or("");
        let recorded = input["recordedBase"].as_str();
        let parents = strings(&input["parents"]);
        let got = resolve(merge, recorded, &parents);
        let expected = &case["expected"];
        match expected.as_str() {
            Some(sha) => assert_eq!(got, Ok(sha.to_string()), "{name}"),
            None => assert_eq!(
                got,
                Err(expected["error"].as_str().expect("error text").to_string()),
                "{name}"
            ),
        }
    }
}

fn tree(v: &Value) -> PatchTree {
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

#[test]
fn diff_cases() {
    for case in cases("patch-diff.json", 13) {
        let name = name_of(&case);
        let input = &case["input"];
        assert_eq!(input["fn"], "diff", "{name}");
        let got = diff(&tree(&input["before"]), &tree(&input["after"]));
        let expected = &case["expected"];
        if let Some(error) = expected.get("error") {
            assert_eq!(
                got,
                Err(error.as_str().expect("error text").to_string()),
                "{name}"
            );
            continue;
        }
        let delta = got.unwrap_or_else(|e| panic!("{name}: {e}"));
        assert_eq!(delta.added, strings(&expected["added"]), "{name} added");
        assert_eq!(
            delta.changed,
            strings(&expected["changed"]),
            "{name} changed"
        );
        assert_eq!(
            delta.deleted,
            strings(&expected["deleted"]),
            "{name} deleted"
        );
        assert_eq!(
            delta.file_count(),
            delta.added.len() + delta.changed.len(),
            "{name}"
        );
        assert_eq!(
            delta.is_empty(),
            delta.added.is_empty() && delta.changed.is_empty() && delta.deleted.is_empty(),
            "{name}"
        );
    }
}

#[test]
fn glob_cases() {
    let mut checked = 0;
    for case in cases("patch-glob.json", 21) {
        let name = name_of(&case);
        let input = &case["input"];
        assert_eq!(input["fn"], "glob", "{name}");
        let pattern = input["pattern"].as_str().expect("pattern");
        let ignore = Ignore::new(&[pattern.to_string()]);
        let expected = case["expected"].as_array().expect("expected list");
        assert_eq!(
            expected.len(),
            input["names"].as_array().expect("names").len(),
            "{name}"
        );
        for e in expected {
            let entry = e["name"].as_str().expect("entry name");
            let matches = e["matches"].as_bool().expect("matches");
            assert_eq!(
                ignore.is_ignored(entry),
                matches,
                "{name}: pattern {pattern:?}, entry {entry:?}"
            );
            checked += 1;
        }
    }
    assert!(checked >= 100, "only {checked} glob checks");
}

/// The cases give the bound list (`null`, or elements that may be `null`); the worker reads the raw env value. Spring
/// splits the value on commas before the list reaches `ClosePatchWorkerProperties`, so the env form of a list is its
/// elements joined with `,` (a `null` element is an empty piece, which the constructor drops the same way).
#[test]
fn ignore_env_cases() {
    for case in cases("patch-ignore.json", 12) {
        let name = name_of(&case);
        let input = &case["input"];
        assert_eq!(input["fn"], "ignore", "{name}");
        let raw = match &input["ignore"] {
            Value::Null => None,
            Value::Array(items) => Some(
                items
                    .iter()
                    .map(|i| {
                        let s = i.as_str().unwrap_or("");
                        assert!(
                            !s.contains(','),
                            "{name}: an element with a comma has no env form"
                        );
                        s
                    })
                    .collect::<Vec<_>>()
                    .join(","),
            ),
            other => panic!("{name}: unexpected ignore input {other}"),
        };
        assert_eq!(
            parse_ignore_env(raw.as_deref()),
            strings(&case["expected"]),
            "{name}"
        );
    }
}

#[test]
fn unset_env_gives_the_contract_default() {
    let default = &patch_constants().ignore_default;
    assert_eq!(
        default,
        &vec![
            "META-INF/MANIFEST.MF".to_string(),
            "META-INF/maven/**".to_string()
        ]
    );
    assert_eq!(&parse_ignore_env(None), default);
    assert_eq!(&parse_ignore_env(Some("")), default);
    assert_eq!(&parse_ignore_env(Some(" , ,")), default);
}

/// A text the contract does not have comes back as given (the fallback the literal check below guards).
#[test]
fn patch_text_falls_back_to_its_argument() {
    use netis_worker_rs::contract::patch_text;
    let absent = "계약에 없는 문구";
    assert!(!has_patch_text(absent));
    assert_eq!(patch_text(absent), absent);
    assert!(has_patch_text("bundle:"));
}

/// `Ignore::new` is the scanner constructor: `isBlank`/`strip` (Java `Character.isWhitespace`), unlike the property
/// constructor's `trim`. U+3000 is Java whitespace (stripped), NBSP is not (kept), U+0085 is not either.
#[test]
fn ignore_new_strips_java_whitespace() {
    let ignore = Ignore::new(&[
        "\u{3000}a.txt\u{3000}".to_string(),
        "\u{1C}b.txt\t".to_string(),
        "\u{A0}c.txt".to_string(),
        "   ".to_string(),
        String::new(),
    ]);
    assert!(ignore.is_ignored("a.txt"));
    assert!(ignore.is_ignored("b.txt"));
    assert!(!ignore.is_ignored("c.txt"));
    assert!(ignore.is_ignored("\u{A0}c.txt"));
    // the blank globs were dropped, not turned into patterns matching the empty name
    assert!(!ignore.is_ignored(""));
}

#[test]
fn java_string_order_and_utf16_cuts() {
    // U+FF21 (one unit, 0xFF21) sorts after U+1F600 (high surrogate 0xD83D) in Java, before it by code point.
    assert_eq!(
        java_cmp("a\u{FF21}", "a\u{1F600}"),
        std::cmp::Ordering::Greater
    );
    assert_eq!("a\u{FF21}".cmp("a\u{1F600}"), std::cmp::Ordering::Less);
    assert_eq!(java_cmp("a", "a"), std::cmp::Ordering::Equal);
    assert_eq!(java_cmp("a", "ab"), std::cmp::Ordering::Less);
    let set: BTreeSet<JavaString> = ["aＡ.txt", "a😀.txt", "a.txt"]
        .iter()
        .map(|s| JavaString(s.to_string()))
        .collect();
    let order: Vec<&str> = set.iter().map(|s| s.0.as_str()).collect();
    assert_eq!(order, ["a.txt", "a😀.txt", "aＡ.txt"]);

    // a surrogate pair split by the limit is dropped (Rust strings cannot hold half of it)
    assert_eq!(head_utf16("a😀b", 1), "a");
    assert_eq!(head_utf16("a😀b", 2), "a");
    assert_eq!(head_utf16("a😀b", 3), "a😀");
    assert_eq!(head_utf16("a😀b", 4), "a😀b");
    assert_eq!(head_utf16("abc", 10), "abc");
    assert_eq!(head_utf16("abc", 0), "");
    assert_eq!(tail_utf16("a😀b", 1), "b");
    assert_eq!(tail_utf16("a😀b", 2), "b");
    assert_eq!(tail_utf16("a😀b", 3), "😀b");
    assert_eq!(tail_utf16("a😀b", 4), "a😀b");
    assert_eq!(tail_utf16("abc", 10), "abc");
    assert_eq!(tail_utf16("abc", 0), "");
}

fn collect_sources(dir: &Path, out: &mut String) {
    let mut entries: Vec<_> = fs::read_dir(dir)
        .expect("read src dir")
        .map(|e| e.expect("dir entry").path())
        .collect();
    entries.sort();
    for path in entries {
        if path.is_dir() {
            collect_sources(&path, out);
        } else if path.extension().is_some_and(|e| e == "rs") {
            out.push_str(&fs::read_to_string(&path).expect("read source"));
            out.push('\n');
        }
    }
}

/// Fixed patch texts reach the code through `patch_text("...")`, which hands back its argument when the contract does
/// not have it, so a typo would hide behind that fallback: every call in `src/` takes a literal and every literal is a
/// text of `contract/patch-texts.json`. (The other direction — every contract text is used — waits until the whole
/// patch flow is ported.)
#[test]
fn patch_literals_are_in_contract() {
    let mut sources = String::new();
    collect_sources(&root().join("src"), &mut sources);
    // `patch_text("...")`, also with the literal on the next line and a trailing comma
    let literal_call =
        regex::Regex::new(r#"\bpatch_text\(\s*"((?:[^"\\]|\\.)*)"\s*,?\s*\)"#).unwrap();
    // every call, whatever its argument (`has_patch_text(` is another function: no word boundary)
    let any_call = regex::Regex::new(r"\bpatch_text\(").unwrap();
    let definition = regex::Regex::new(r"\bfn\s+patch_text\(").unwrap();

    let mut used = Vec::new();
    let mut missing = Vec::new();
    for c in literal_call.captures_iter(&sources) {
        // the literal as the compiler reads it (escapes of the sources are quotes and backslashes)
        let text = c[1].replace("\\\"", "\"").replace("\\\\", "\\");
        if !has_patch_text(&text) {
            missing.push(text.clone());
        }
        used.push(text);
    }
    let calls = any_call.find_iter(&sources).count() - definition.find_iter(&sources).count();
    assert_eq!(
        used.len(),
        calls,
        "every patch_text call in src/ must take a string literal (the check cannot read others)"
    );
    assert!(
        missing.is_empty(),
        "patch_text literals missing from contract/patch-texts.json:\n{}",
        missing.join("\n")
    );
    // the base, diff and scanner texts are all in use
    for text in [
        "패치 기준 커밋을 확인할 수 없습니다: ",
        "병합 직전 기준 브랜치를 기록하지 못했고 병합 커밋이 아닙니다",
        "패치 전·후 빌드 결과의 구성이 다릅니다",
        "패치 경로가 겹칩니다: ",
        "압축 항목 경로가 잘못됐습니다: ",
        "패치 항목을 찾지 못했습니다: ",
        "묶음 안에 같은 이름의 war가 둘 이상 있습니다: ",
        "대소문자만 다른 경로가 있습니다: ",
        " / ",
        "tar.gz 묶음은 부분 패치를 지원하지 않습니다",
        "지원하지 않는 산출물 형식입니다: ",
        "single:war",
        "single:jar",
        "bundle:",
    ] {
        assert!(
            used.iter().any(|u| u == text),
            "no patch_text call uses {text:?}"
        );
    }
}
