//! Spec section 10: the Rust worker takes its wording from the same list as the Java worker.
//! Every fragment in `contract/deploy-texts.json` must appear verbatim in `src/**/*.rs`,
//! except the ones in `NOT_EMITTED_BY_RUST`, which belong to code that stays in Java.

use std::fs;
use std::path::Path;

/// Fragments owned by code that stays in Java. Each entry claims that the Rust worker never emits it.
const NOT_EMITTED_BY_RUST: &[(&str, &str)] = &[
    (
        "미리 빌드 실행기가 없음",
        "Java: the prebuilder bean can be absent; the Rust worker always has one",
    ),
    (
        "미리 빌드 중단(인터럽트)",
        "Java: thread interrupt while waiting; the Rust worker has no interruptible wait",
    ),
    (
        "공개 주소 DNS 목록 조회 실패 — 이번 주기 DNS 정리 스킵",
        "Java: the DNS GC pass; GC and reconcile stay in the Java worker",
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

#[test]
fn every_contract_fragment_appears_in_rust_sources() {
    let root = Path::new(env!("CARGO_MANIFEST_DIR"));
    let json: serde_json::Value = serde_json::from_str(
        &fs::read_to_string(root.join("contract/deploy-texts.json")).expect("read json"),
    )
    .expect("parse json");
    let fragments = json["fragments"].as_array().expect("fragments list");
    assert!(
        fragments.len() > 100,
        "fragment list looks truncated: {}",
        fragments.len()
    );

    let mut raw = String::new();
    collect_sources(&root.join("src"), &mut raw);
    // Rust string literals escape quotes; compare against the unescaped form as well.
    let unescaped = raw.replace("\\\"", "\"").replace("\\\\", "\\");

    let mut missing = Vec::new();
    for fragment in fragments {
        let text = fragment["text"].as_str().expect("fragment text");
        if NOT_EMITTED_BY_RUST
            .iter()
            .any(|(excluded, _)| *excluded == text)
        {
            continue;
        }
        // slf4j placeholders: each piece around `{}` must appear on its own.
        for piece in text.split("{}").filter(|p| !p.is_empty()) {
            if !raw.contains(piece) && !unescaped.contains(piece) {
                missing.push(format!(
                    "{} | {piece:?}",
                    fragment["file"].as_str().unwrap_or("?")
                ));
            }
        }
    }
    assert!(
        missing.is_empty(),
        "contract fragments missing from worker-rs/src:\n{}",
        missing.join("\n")
    );

    // An exclusion that is no longer in the list is stale.
    for (excluded, reason) in NOT_EMITTED_BY_RUST {
        assert!(!reason.is_empty());
        assert!(
            fragments
                .iter()
                .any(|f| f["text"].as_str() == Some(excluded)),
            "stale exclusion: {excluded:?}"
        );
    }
}

/// Close texts of `close-texts.json` the Rust worker never emits. Each entry claims that no
/// `close_text("...")` call uses it, with the reason.
const CLOSE_TEXTS_NOT_EMITTED_BY_RUST: &[(&str, &str)] = &[
    (
        " 중단됨",
        "Java: `<step> 중단됨` after a thread interrupt; the Rust worker has no interruptible wait",
    ),
    (
        "노트 폴더 고르기 중단됨",
        "Java: thread interrupt during the folder pick; no interrupt in Rust",
    ),
    (
        "산출물 중단됨",
        "Java: thread interrupt during the artifact step; no interrupt in Rust",
    ),
];

/// Fixed texts the close flow takes from `close-texts.json` through `close_text("...")`, checked
/// both ways. A text the contract does not have comes back unchanged at run time, so a typo would
/// hide behind that fallback: every call in `src/` takes a literal and every literal is in the
/// contract. And every contract text is used by Rust or listed in
/// [`CLOSE_TEXTS_NOT_EMITTED_BY_RUST`], so a Java text added to the contract is not left unported.
#[test]
fn close_texts_match_the_contract_both_ways() {
    let root = Path::new(env!("CARGO_MANIFEST_DIR"));
    let json: serde_json::Value = serde_json::from_str(
        &fs::read_to_string(root.join("contract/close-texts.json")).expect("read json"),
    )
    .expect("parse json");
    let known: Vec<&str> = json["fragments"]
        .as_array()
        .expect("fragments list")
        .iter()
        .map(|f| f["text"].as_str().expect("fragment text"))
        .collect();
    assert!(known.len() > 20, "close text list looks truncated");

    let mut sources = String::new();
    collect_sources(&root.join("src"), &mut sources);
    // `close_text("...")`, also with the literal on the next line and a trailing comma
    let literal_call =
        regex::Regex::new(r#"close_text\(\s*"((?:[^"\\]|\\.)*)"\s*,?\s*\)"#).unwrap();
    // every call, whatever its argument (`has_close_text(` is another function: no word boundary)
    let any_call = regex::Regex::new(r"\bclose_text\(").unwrap();
    let definition = regex::Regex::new(r"\bfn\s+close_text\(").unwrap();

    let mut used = Vec::new();
    let mut missing = Vec::new();
    for c in literal_call.captures_iter(&sources) {
        // the literal as the compiler reads it (escapes of the sources are quotes and backslashes)
        let text = c[1].replace("\\\"", "\"").replace("\\\\", "\\");
        if !known.contains(&text.as_str()) {
            missing.push(text.clone());
        }
        used.push(text);
    }
    let calls = any_call.find_iter(&sources).count() - definition.find_iter(&sources).count();
    assert_eq!(
        used.len(),
        calls,
        "every close_text call in src/ must take a string literal (the check cannot read others)"
    );
    assert!(
        missing.is_empty(),
        "close_text literals missing from contract/close-texts.json:\n{}",
        missing.join("\n")
    );

    let not_emitted = |text: &str| {
        CLOSE_TEXTS_NOT_EMITTED_BY_RUST
            .iter()
            .any(|(t, _)| *t == text)
    };
    let unported: Vec<&str> = known
        .iter()
        .copied()
        .filter(|k| !used.iter().any(|u| u == k) && !not_emitted(k))
        .collect();
    assert!(
        unported.is_empty(),
        "contract/close-texts.json texts no close_text call uses (port them, or list them in \
         CLOSE_TEXTS_NOT_EMITTED_BY_RUST with the reason):\n{}",
        unported.join("\n")
    );
    // an exclusion that Rust uses after all, or that left the contract, is stale
    for (text, reason) in CLOSE_TEXTS_NOT_EMITTED_BY_RUST {
        assert!(!reason.is_empty());
        assert!(
            known.contains(text),
            "stale exclusion (not in the contract): {text:?}"
        );
        assert!(
            !used.iter().any(|u| u == text),
            "stale exclusion (Rust emits it): {text:?}"
        );
    }
}
