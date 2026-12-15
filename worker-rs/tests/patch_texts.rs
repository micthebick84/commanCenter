//! The partial patch's fixed texts (`contract/patch-texts.json`, every literal fragment of the Java patch code) against
//! the Rust sources, both ways: every `patch_text("...")` literal is a contract text, and every contract text is
//! emitted by Rust (through `patch_text` or, for the texts both contracts share, `close_text`) or listed in
//! [`PATCH_TEXTS_NOT_EMITTED_BY_RUST`] with the reason. `patch_text` gives an unknown text back unchanged at run time,
//! so without this a typo, or a Java text added to the contract and never ported, would go unnoticed.

use std::fs;
use std::path::Path;

/// Texts of `patch-texts.json` the Rust worker never emits. Each entry claims that no `patch_text("...")` or
/// `close_text("...")` call uses it, with the reason.
const PATCH_TEXTS_NOT_EMITTED_BY_RUST: &[(&str, &str)] = &[
    (
        "부분 패치",
        "Java `TaskCloser.step` label, only seen in `<label> 중단됨` and `<label> 실패: <class>: …`; the Rust step \
         words its own failures (`부분 패치 실패: …`) and has no interrupt",
    ),
    (
        "부분 패치: 워커에 패치 빌더가 없습니다",
        "Java: the patch builder beans can be absent; the Rust worker always has the step",
    ),
    (
        "Asia/Seoul",
        "Java zone id; Rust uses the fixed +09:00 offset of Seoul (`patch::info::now_seoul`)",
    ),
    (
        "PATCH-INFO.txt",
        "Rust reads it from patch-constants.json (`zipInfoEntry`)",
    ),
    (
        "DELETED.txt",
        "Rust reads it from patch-constants.json (`zipDeletedEntry`)",
    ),
    (
        "patch/",
        "Rust reads it from patch-constants.json (`zipPatchPrefix`)",
    ),
    (
        "patch-manifests",
        "Rust reads it from patch-constants.json (`manifestsDir`)",
    ),
    (
        "close",
        "folder name of the close work folder, built by `close::work_dir`",
    ),
    (
        "task-",
        "folder name of the close work folder, built by `close::work_dir`",
    ),
];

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

/// The literals of every `<function>("...")` call in `sources` (also with the literal on the next line and a
/// trailing comma), as the compiler reads them (the sources escape quotes and backslashes only). Asserts that every
/// call of `function` takes a literal, since the check cannot read anything else.
fn literals(sources: &str, function: &str) -> Vec<String> {
    let literal_call = regex::Regex::new(&format!(
        r#"\b{function}\(\s*"((?:[^"\\]|\\.)*)"\s*,?\s*\)"#
    ))
    .unwrap();
    // every call, whatever its argument (`has_<function>(` is another function: no word boundary)
    let any_call = regex::Regex::new(&format!(r"\b{function}\(")).unwrap();
    let definition = regex::Regex::new(&format!(r"\bfn\s+{function}\(")).unwrap();
    let found: Vec<String> = literal_call
        .captures_iter(sources)
        .map(|c| c[1].replace("\\\"", "\"").replace("\\\\", "\\"))
        .collect();
    let calls = any_call.find_iter(sources).count() - definition.find_iter(sources).count();
    assert_eq!(
        found.len(),
        calls,
        "every {function} call in src/ must take a string literal (the check cannot read others)"
    );
    found
}

#[test]
fn patch_texts_match_the_contract_both_ways() {
    let root = Path::new(env!("CARGO_MANIFEST_DIR"));
    let json: serde_json::Value = serde_json::from_str(
        &fs::read_to_string(root.join("contract/patch-texts.json")).expect("read json"),
    )
    .expect("parse json");
    let known: Vec<&str> = json["fragments"]
        .as_array()
        .expect("fragments list")
        .iter()
        .map(|f| f["text"].as_str().expect("fragment text"))
        .collect();
    assert!(known.len() > 40, "patch text list looks truncated");

    let mut sources = String::new();
    collect_sources(&root.join("src"), &mut sources);
    let patch_literals = literals(&sources, "patch_text");
    let close_literals = literals(&sources, "close_text");
    assert!(
        patch_literals.len() > 40,
        "only {} patch_text literals",
        patch_literals.len()
    );

    // Rust -> contract: a patch_text literal the contract does not have would silently stay as written
    let missing: Vec<&String> = patch_literals
        .iter()
        .filter(|t| !known.contains(&t.as_str()))
        .collect();
    assert!(
        missing.is_empty(),
        "patch_text literals missing from contract/patch-texts.json:\n{missing:#?}"
    );

    // contract -> Rust: every Java text is emitted by Rust, or excluded with the reason
    let used = |text: &str| {
        patch_literals.iter().any(|u| u == text) || close_literals.iter().any(|u| u == text)
    };
    let not_emitted = |text: &str| {
        PATCH_TEXTS_NOT_EMITTED_BY_RUST
            .iter()
            .any(|(t, _)| *t == text)
    };
    let unported: Vec<&str> = known
        .iter()
        .copied()
        .filter(|k| !used(k) && !not_emitted(k))
        .collect();
    assert!(
        unported.is_empty(),
        "contract/patch-texts.json texts no patch_text or close_text call uses (port them, or list them in \
         PATCH_TEXTS_NOT_EMITTED_BY_RUST with the reason):\n{}",
        unported.join("\n")
    );
    // an exclusion that Rust uses after all, or that left the contract, is stale
    for (text, reason) in PATCH_TEXTS_NOT_EMITTED_BY_RUST {
        assert!(!reason.is_empty());
        assert!(
            known.contains(text),
            "stale exclusion (not in the contract): {text:?}"
        );
        assert!(!used(text), "stale exclusion (Rust emits it): {text:?}");
    }
}
