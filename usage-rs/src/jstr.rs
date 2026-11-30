//! Java `String` semantics where they decide results: lengths and order in UTF-16 code units,
//! `isBlank` (Java `Character.isWhitespace`) and `trim` (chars ≤ U+0020).

use std::cmp::Ordering;

/// `Character.isWhitespace`: Unicode space/line/paragraph separators except the no-break ones
/// (U+00A0, U+2007, U+202F), plus U+0009..U+000D and U+001C..U+001F.
pub fn is_java_whitespace(c: char) -> bool {
    matches!(
        c,
        '\u{09}'..='\u{0D}'
            | '\u{1C}'..='\u{20}'
            | '\u{1680}'
            | '\u{2000}'..='\u{2006}'
            | '\u{2008}'..='\u{200A}'
            | '\u{2028}'
            | '\u{2029}'
            | '\u{205F}'
            | '\u{3000}'
    )
}

/// `String.isBlank`: empty or only [`is_java_whitespace`] characters.
pub fn is_blank(s: &str) -> bool {
    s.chars().all(is_java_whitespace)
}

/// `String.trim`: removes leading and trailing characters ≤ U+0020 (not other whitespace).
pub fn trim(s: &str) -> &str {
    s.trim_matches(|c: char| c <= ' ')
}

/// `String.length()`: UTF-16 code units.
pub fn utf16_len(s: &str) -> usize {
    s.chars().map(char::len_utf16).sum()
}

/// `String.compareTo`: UTF-16 code-unit order (differs from `str` order for supplementary
/// characters against U+E000..U+FFFF).
pub fn cmp_utf16(a: &str, b: &str) -> Ordering {
    a.encode_utf16().cmp(b.encode_utf16())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn whitespace_matches_java() {
        for c in [
            ' ', '\t', '\n', '\u{0B}', '\u{0C}', '\r', '\u{1C}', '\u{1F}', '\u{2003}', '\u{3000}',
            '\u{2028}',
        ] {
            assert!(is_java_whitespace(c), "{:?}", c);
        }
        for c in [
            '\u{00A0}', '\u{2007}', '\u{202F}', '\u{200B}', '\u{FEFF}', '\u{0}', 'a', '\u{180E}',
        ] {
            assert!(!is_java_whitespace(c), "{:?}", c);
        }
        assert!(is_blank(""));
        assert!(is_blank(" \u{2003}\t"));
        assert!(!is_blank("\u{00A0}"));
    }

    #[test]
    fn trim_strips_control_and_space_only() {
        assert_eq!(trim("\u{0}\t x \n"), "x");
        assert_eq!(trim("\u{2003}x\u{2003}"), "\u{2003}x\u{2003}");
        assert_eq!(trim("\u{00A0}x"), "\u{00A0}x");
    }

    #[test]
    fn utf16_length_and_order() {
        assert_eq!(utf16_len("a한😀"), 4);
        // U+1F600 (surrogates D83D..) sorts before U+FF5E in UTF-16, after it in UTF-8
        assert_eq!(cmp_utf16("😀", "\u{FF5E}"), Ordering::Less);
        assert_eq!("😀".cmp("\u{FF5E}"), Ordering::Greater);
        assert_eq!(cmp_utf16("ab", "abc"), Ordering::Less);
    }
}
