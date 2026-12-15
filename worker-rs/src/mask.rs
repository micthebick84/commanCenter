//! Hides `user:secret@` in URLs. Same behavior as the Java mask
//! `(?<=://)[^/@\s:]+:[^/@\s]+@` -> `***@`.
//!
//! Rust `regex` has no lookbehind, so `://` is captured and put back. Java `\s` is
//! ASCII-only, so the whitespace set is spelled out instead of using Unicode `\s`.

use crate::dto::TaskClaim;
use regex::Regex;
use std::sync::OnceLock;

fn pattern() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(://)[^/@ \t\n\x0B\x0C\r:]+:[^/@ \t\n\x0B\x0C\r]+@").expect("valid mask regex")
    })
}

pub fn mask(text: &str) -> String {
    pattern().replace_all(text, "${1}***@").into_owned()
}

fn bare_tokens() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(
            r"ghp_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|glpat-[A-Za-z0-9_-]{16,}|sk-ant-[A-Za-z0-9_-]{16,}",
        )
        .expect("valid bare token regex")
    })
}

/// Hides tokens that appear outside a URL (GitHub classic and fine-grained PATs, GitLab PATs,
/// Anthropic keys). Same behavior as Java `SecretMasks.maskBareTokens`.
pub fn mask_bare_tokens(text: &str) -> String {
    bare_tokens()
        .replace_all(text, regex::NoExpand("***"))
        .into_owned()
}

/// URL credentials first, then bare tokens: Java `SecretMasks.maskUrlAndTokens`, the mask of
/// the closing note and of every close failure reason.
pub fn mask_note(text: &str) -> String {
    mask_bare_tokens(&mask(text))
}

/// Configured tokens shorter than this are not replaced literally (they would hide words).
const TOKEN_MIN_UTF16: usize = 8;

/// Each token of `tokens` (in order) replaced literally by `***`; a missing one, or one shorter than
/// [`TOKEN_MIN_UTF16`] UTF-16 units, is skipped (F10: older tokens have no recognisable shape). Shared by the close
/// reasons and the partial patch step.
pub fn hide_token_values(text: &str, tokens: &[Option<&str>]) -> String {
    let mut out = text.to_string();
    for token in tokens.iter().copied().flatten() {
        if token.encode_utf16().count() >= TOKEN_MIN_UTF16 {
            out = out.replace(token, "***");
        }
    }
    out
}

/// Secret values shorter than this (UTF-16 units) are not masked: they would hide ordinary words.
const SECRET_MIN_UTF16: usize = 6;
const SECRET_REPLACEMENT: &str = "•••";

/// Hides the values of a deploy task's `secret` env entries (from `envVars` and from
/// `deployOverrides.env`) in text that leaves the worker (build log lines, results, reasons).
///
/// Unlike the Java worker, which relies on the user's env names only for the app-log view, the
/// Rust worker masks the values itself (design 2026-11-29 section 2). Values are matched
/// literally, longest first, so a secret that contains another one is hidden as a whole. A
/// multi-line value is also matched line by line (log lines are relayed one at a time). After
/// that the phase-1 URL credential mask runs. Never panics; the cost per call is one scan per
/// distinct secret.
pub struct SecretMasker {
    needles: Vec<String>,
}

impl SecretMasker {
    pub fn from_claim(task: &TaskClaim) -> SecretMasker {
        let overrides = task
            .deploy_overrides
            .as_ref()
            .map(|o| o.env.as_slice())
            .unwrap_or(&[]);
        let mut needles: Vec<String> = Vec::new();
        for var in task.env_vars.iter().chain(overrides).filter(|v| v.secret) {
            let value = var.value.as_str();
            let mut push = |s: &str| {
                if s.encode_utf16().count() >= SECRET_MIN_UTF16 {
                    needles.push(s.to_string());
                    // A panic or `unwrap` message prints the value `{:?}`-escaped (`"` -> `\"`,
                    // a backslash doubled, control characters as `\t`, `\n`), which the raw text does not match.
                    let debug = format!("{s:?}");
                    let inner = &debug[1..debug.len() - 1];
                    if inner != s {
                        needles.push(inner.to_string());
                    }
                }
            };
            push(value);
            if value.contains('\n') {
                for line in value.split('\n') {
                    push(line.trim_end_matches('\r'));
                }
            }
        }
        needles.sort_by(|a, b| {
            let (la, lb) = (a.encode_utf16().count(), b.encode_utf16().count());
            lb.cmp(&la).then_with(|| a.cmp(b))
        });
        needles.dedup();
        SecretMasker { needles }
    }

    pub fn apply(&self, text: &str) -> String {
        let mut current = std::borrow::Cow::Borrowed(text);
        for needle in &self.needles {
            if current.contains(needle.as_str()) {
                current =
                    std::borrow::Cow::Owned(current.replace(needle.as_str(), SECRET_REPLACEMENT));
            }
        }
        mask(&current)
    }
}

// Hand-written: the needles are the secrets themselves.
impl std::fmt::Debug for SecretMasker {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("SecretMasker")
            .field("secrets", &self.needles.len())
            .finish()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn mask_cases_from_contract() {
        let raw = include_str!("../contract/mask-cases.json");
        let cases: Vec<serde_json::Value> = serde_json::from_str(raw).unwrap();
        assert!(!cases.is_empty());
        for case in cases {
            let input = case["input"].as_str().unwrap();
            let output = case["output"].as_str().unwrap();
            assert_eq!(mask(input), output, "input: {input:?}");
        }
    }

    // ---- SecretMasker ----

    use crate::dto::EnvVar;

    fn claim_with(env: &[(&str, &str, bool)], overrides: &[(&str, &str, bool)]) -> TaskClaim {
        let vars = |items: &[(&str, &str, bool)]| -> Vec<serde_json::Value> {
            items
                .iter()
                .map(|(k, v, s)| serde_json::json!({"key": k, "value": v, "secret": s}))
                .collect()
        };
        let mut body = serde_json::json!({"id": 1, "kind": "DEPLOY", "envVars": vars(env)});
        if !overrides.is_empty() {
            body["deployOverrides"] = serde_json::json!({"env": vars(overrides), "files": []});
        }
        serde_json::from_value(body).unwrap()
    }

    #[test]
    fn secret_values_are_replaced_longest_first() {
        let claim = claim_with(
            &[
                ("A", "abcdef", true),
                ("B", "abcdefghij", true),
                ("C", "zz-secret-zz", true),
            ],
            &[],
        );
        let m = SecretMasker::from_claim(&claim);
        // the short secret is a prefix of the long one: the long one must go first
        assert_eq!(m.apply("x abcdefghij y abcdef z"), "x ••• y ••• z");
        assert_eq!(m.apply("[zz-secret-zz]"), "[•••]");
        assert_eq!(m.apply("abcdefghijabcdef"), "••••••");
    }

    #[test]
    fn debug_escaped_forms_of_secrets_are_masked_too() {
        // quote, backslash and a tab: all escaped by `{:?}`
        let secret = "pa\"ss\\wo\trd-1";
        let multi = "line-one-xx\nline-two-yy";
        let claim = claim_with(&[("PW", secret, true), ("ML", multi, true)], &[]);
        let m = SecretMasker::from_claim(&claim);
        // what `unwrap` prints for an error that quotes the value
        let unwrap_msg = format!(
            "called `Result::unwrap()` on an `Err` value: {:?}",
            Err::<(), _>(secret)
        );
        assert!(unwrap_msg.contains(r#"pa\"ss\\wo\trd-1"#), "{unwrap_msg}");
        assert_eq!(
            m.apply(&unwrap_msg),
            "called `Result::unwrap()` on an `Err` value: Err(\"•••\")"
        );
        // the raw form still goes
        assert_eq!(m.apply(&format!("x {secret} y")), "x ••• y");
        // a multi-line value printed escaped as one string
        assert_eq!(m.apply(&format!("{multi:?}")), "\"•••\"");
    }

    #[test]
    fn short_secrets_are_not_masked() {
        let claim = claim_with(
            &[("A", "abcde", true), ("B", "ab", true), ("C", "", true)],
            &[],
        );
        let m = SecretMasker::from_claim(&claim);
        assert_eq!(m.apply("abcde ab"), "abcde ab");
        // 6 UTF-16 units is enough: 3 emoji are 6 units, 2 emoji are only 4
        let claim = claim_with(&[("A", "😀😀😀", true), ("B", "😀😀", true)], &[]);
        let m = SecretMasker::from_claim(&claim);
        assert_eq!(m.apply("a😀😀😀b 😀😀"), "a•••b 😀😀");
    }

    #[test]
    fn non_secret_values_stay() {
        let claim = claim_with(
            &[
                ("MODE", "development-mode", false),
                ("PW", "hunter2-hunter2", true),
            ],
            &[],
        );
        let m = SecretMasker::from_claim(&claim);
        assert_eq!(
            m.apply("development-mode hunter2-hunter2"),
            "development-mode •••"
        );
    }

    #[test]
    fn masker_also_masks_credential_urls() {
        let claim = claim_with(&[("PW", "hunter2-hunter2", true)], &[]);
        let m = SecretMasker::from_claim(&claim);
        assert_eq!(
            m.apply("pull https://oauth2:tok123@host/x.git with hunter2-hunter2"),
            "pull https://***@host/x.git with •••"
        );
        // with no secrets at all it is the plain phase-1 mask
        let none = SecretMasker::from_claim(&claim_with(&[], &[]));
        assert_eq!(none.apply("https://u:p@h/x"), "https://***@h/x");
    }

    #[test]
    fn overrides_env_secrets_are_included() {
        let claim = claim_with(
            &[("A", "plain-value-1", false)],
            &[
                ("SPRING_DATASOURCE_PASSWORD", "override-secret-9", true),
                (
                    "SPRING_DATASOURCE_URL",
                    "jdbc:mysql://db.example.test/x",
                    false,
                ),
            ],
        );
        let m = SecretMasker::from_claim(&claim);
        assert_eq!(
            m.apply("pw=override-secret-9 url=jdbc:mysql://db.example.test/x"),
            "pw=••• url=jdbc:mysql://db.example.test/x"
        );
    }

    #[test]
    fn multi_line_secret_is_also_masked_line_by_line() {
        let claim = claim_with(
            &[(
                "KEY",
                "-----BEGIN KEY-----\r\nline-one-of-key\nxyz\n-----END KEY-----",
                true,
            )],
            &[],
        );
        let m = SecretMasker::from_claim(&claim);
        assert_eq!(m.apply("line-one-of-key"), "•••");
        assert_eq!(m.apply("-----BEGIN KEY-----"), "•••");
        assert_eq!(m.apply("xyz"), "xyz", "short lines stay");
    }

    #[test]
    fn masker_never_panics_and_debug_hides_secrets() {
        let claim = claim_with(&[("A", "secret-value-1", true)], &[]);
        let m = SecretMasker::from_claim(&claim);
        for text in [
            "",
            "\u{0}",
            "😀\u{FFFF}secret-value",
            "••••••",
            "secret-value-1secret-value-1",
        ] {
            let _ = m.apply(text);
        }
        assert_eq!(m.apply("secret-value-1secret-value-1"), "••••••");
        let _ = EnvVar {
            key: String::new(),
            value: String::new(),
            secret: true,
        };
        for printed in [format!("{m:?}"), format!("{m:#?}")] {
            assert!(!printed.contains("secret-value-1"), "{printed}");
        }
    }
}
