//! Java `String` semantics the patch code depends on.
//!
//! Java's `TreeMap`, `TreeSet` and `sort(null)` order strings by UTF-16 code unit; Rust's `str` orders by code point.
//! The two agree except where a supplementary character (a surrogate pair, 0xD800–0xDFFF) meets a character in
//! U+E000–U+FFFF: Java puts the pair first, Rust last. Every list or map key the patch writes out or hashes is ordered
//! with [`java_cmp`] (or kept in a [`JavaString`]). Java's cut limits count UTF-16 units too ([`head_utf16`],
//! [`tail_utf16`]); whitespace is `Character.isWhitespace` for `strip`/`isBlank` and `<= U+0020` for `trim`.

use std::cmp::Ordering;
use std::fmt;

use crate::parser::java_is_whitespace;

/// A string ordered like a Java `String`: by UTF-16 code unit. Equality and hashing are those of the string (the
/// UTF-16 encoding is one-to-one, so equal under [`java_cmp`] means equal strings). It deliberately does not implement
/// `Borrow<str>`: `str`'s own order differs, which would break a `BTreeMap` looked up by `&str`.
#[derive(Debug, Clone, PartialEq, Eq, Hash, Default)]
pub struct JavaString(pub String);

impl JavaString {
    pub fn as_str(&self) -> &str {
        &self.0
    }
}

impl Ord for JavaString {
    fn cmp(&self, other: &Self) -> Ordering {
        java_cmp(&self.0, &other.0)
    }
}

impl PartialOrd for JavaString {
    fn partial_cmp(&self, other: &Self) -> Option<Ordering> {
        Some(self.cmp(other))
    }
}

impl From<&str> for JavaString {
    fn from(s: &str) -> Self {
        JavaString(s.to_string())
    }
}

impl From<String> for JavaString {
    fn from(s: String) -> Self {
        JavaString(s)
    }
}

impl fmt::Display for JavaString {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.0)
    }
}

/// Java `String.compareTo`: lexicographic by UTF-16 code unit, a proper prefix first.
pub fn java_cmp(a: &str, b: &str) -> Ordering {
    a.encode_utf16().cmp(b.encode_utf16())
}

/// The first `units` UTF-16 units of `s`. A surrogate pair the limit would split is dropped (Java's `substring` keeps
/// its first half, which a Rust string cannot hold).
pub fn head_utf16(s: &str, units: usize) -> String {
    let mut used = 0;
    for (idx, ch) in s.char_indices() {
        used += ch.len_utf16();
        if used > units {
            return s[..idx].to_string();
        }
    }
    s.to_string()
}

/// The last `units` UTF-16 units of `s`. A surrogate pair the limit would split is dropped, as in [`head_utf16`].
pub fn tail_utf16(s: &str, units: usize) -> String {
    let mut used = 0;
    let mut start = s.len();
    for (idx, ch) in s.char_indices().rev() {
        let n = ch.len_utf16();
        if used + n > units {
            break;
        }
        used += n;
        start = idx;
    }
    s[start..].to_string()
}

/// Java `String.strip`: `Character.isWhitespace` removed from both ends.
pub fn java_strip(s: &str) -> &str {
    s.trim_matches(java_is_whitespace)
}

/// Java `String.isBlank`: empty or only `Character.isWhitespace`.
pub fn java_is_blank(s: &str) -> bool {
    s.chars().all(java_is_whitespace)
}

/// Java `String.trim`: characters up to U+0020 (spaces and control characters) removed from both ends.
pub fn java_trim(s: &str) -> &str {
    s.trim_matches(|c: char| c <= ' ')
}
