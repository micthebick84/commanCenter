//! Ignore patterns of the patch comparison: Java `PatchScanner`'s constructor and `globToRegex`, and the
//! `CLOSE_PATCH_IGNORE` value as `ClosePatchWorkerProperties` reads it.

use regex::Regex;

use crate::contract::patch_constants;
use crate::patch::javastr::{java_is_blank, java_strip, java_trim};

/// Java regex `.` without flags: any character but the line terminators `\n`, `\r`, U+0085, U+2028 and U+2029 (the
/// `regex` crate's `.` excludes `\n` only).
const JAVA_DOT: &str = r"[^\n\r\x{85}\x{2028}\x{2029}]";

/// Compiled ignore globs. `/` is the only separator: `*` matches within one level, `**` across levels, `**/` any
/// leading directories (or none); every other character matches itself, case-sensitive.
#[derive(Debug, Clone)]
pub struct Ignore {
    /// `None`: a glob that can never match (see [`glob_to_regex`]).
    patterns: Vec<Option<Regex>>,
}

impl Ignore {
    /// Java `PatchScanner(List<String>)`: blank globs (`isBlank`) are dropped, the rest stripped (`strip`).
    pub fn new(globs: &[String]) -> Ignore {
        let patterns = globs
            .iter()
            .filter(|g| !java_is_blank(g))
            .map(|g| glob_to_regex(java_strip(g)))
            .collect();
        Ignore { patterns }
    }

    /// Java `isIgnored`: some glob matches the whole name.
    pub fn is_ignored(&self, name: &str) -> bool {
        self.patterns
            .iter()
            .any(|p| p.as_ref().is_some_and(|r| r.is_match(name)))
    }
}

/// Java `globToRegex` for the `regex` crate, anchored at both ends (`Matcher.matches`).
///
/// Java walks the glob by UTF-16 unit and quotes every unit on its own, so a supplementary character becomes two lone
/// surrogates, and the compiled pattern compares code points: no string with whole characters matches it (the contract
/// case `glob/surrogate-pair-literal`). A Rust string never holds a lone surrogate, so such a glob never matches here
/// either: `None`. `None` too if the `regex` crate refuses the pattern (only for a glob of absurd size).
fn glob_to_regex(glob: &str) -> Option<Regex> {
    if glob.chars().any(|c| c.len_utf16() == 2) {
        return None;
    }
    let mut re = String::from(r"\A(?:");
    let mut rest = glob;
    while let Some(c) = rest.chars().next() {
        if c == '*' {
            if rest.starts_with("**/") {
                re.push_str("(?:");
                re.push_str(JAVA_DOT);
                re.push_str("*/)?");
                rest = &rest[3..];
            } else if rest.starts_with("**") {
                re.push_str(JAVA_DOT);
                re.push('*');
                rest = &rest[2..];
            } else {
                re.push_str("[^/]*");
                rest = &rest[1..];
            }
        } else {
            let mut buf = [0u8; 4];
            re.push_str(&regex::escape(c.encode_utf8(&mut buf)));
            rest = &rest[c.len_utf8()..];
        }
    }
    re.push_str(r")\z");
    Regex::new(&re).ok()
}

/// The ignore globs of `CLOSE_PATCH_IGNORE` (`netis-maker.worker.close.patch.ignore`). Unset, the yml default is the
/// contract default. Set, Spring splits the value on commas and `ClosePatchWorkerProperties` trims each piece
/// (`String.trim`: up to U+0020 — U+3000 and NBSP stay), drops the empty ones, and falls back to the default when none
/// is left.
pub fn parse_ignore_env(raw: Option<&str>) -> Vec<String> {
    let default = || patch_constants().ignore_default.clone();
    let Some(raw) = raw else {
        return default();
    };
    let globs: Vec<String> = raw
        .split(',')
        .map(java_trim)
        .filter(|g| !g.is_empty())
        .map(str::to_string)
        .collect();
    if globs.is_empty() { default() } else { globs }
}
