//! Whether a log line's `cwd` is under a Symphony work folder (Java `UsagePathClassifier`): pure
//! string work, so every OS gives the same answer.

use crate::patch::javastr::{java_is_blank, java_trim};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Category {
    Symphony,
    Direct,
}

impl Category {
    /// The name the API takes.
    pub fn name(self) -> &'static str {
        match self {
            Category::Symphony => "SYMPHONY",
            Category::Direct => "DIRECT",
        }
    }
}

#[derive(Debug, Clone, PartialEq)]
pub struct Roots {
    /// Normalised, without repeats.
    pub accepted: Vec<String>,
    /// Refused candidates (empty, a drive root or the home folder), as written.
    pub ignored: Vec<String>,
}

/// trim → `\` to `/` → no `//?/` → `/c/…` to `c:/…` → single `/` → no trailing `/` → lower case.
pub fn normalize(path: &str) -> String {
    let mut s = java_trim(path).replace('\\', "/");
    if let Some(rest) = s.strip_prefix("//?/") {
        s = rest.to_string();
    }
    let mut chars = s.chars();
    if let (Some('/'), Some(drive)) = (chars.next(), chars.next()) {
        let rest = chars.as_str();
        let alone = rest.is_empty() || rest.starts_with('/');
        if alone && drive.is_alphabetic() && drive.len_utf16() == 1 {
            s = format!("{drive}:{rest}");
        }
    }
    let mut out = String::with_capacity(s.len());
    for c in s.chars() {
        if c != '/' || !out.ends_with('/') {
            out.push(c);
        }
    }
    out.trim_end_matches('/').to_lowercase()
}

fn expand_home(raw: &str, home: &str) -> String {
    let s = java_trim(raw);
    if java_is_blank(home) {
        return s.to_string();
    }
    if s == "~" {
        return home.to_string();
    }
    match s.strip_prefix("~/").or_else(|| s.strip_prefix("~\\")) {
        Some(rest) => format!("{home}/{rest}"),
        None => s.to_string(),
    }
}

/// The candidates: the worktree root, the repo cache, `{parent of the cache}/close` (where the
/// close note's claude runs), `{home}/netis-maker` and the configured folders. An empty `home`
/// means unknown.
pub fn roots(
    worktree_root: Option<&str>,
    repos_dir: Option<&str>,
    home: &str,
    configured: &[String],
) -> Roots {
    let norm_home = normalize(home);
    let mut candidates: Vec<String> = Vec::new();
    candidates.extend(worktree_root.map(str::to_string));
    if let Some(repos) = repos_dir {
        candidates.push(repos.to_string());
        let norm = normalize(repos);
        if let Some(slash) = norm.rfind('/').filter(|i| *i > 0) {
            candidates.push(format!("{}/close", &norm[..slash]));
        }
    }
    if !java_is_blank(home) {
        candidates.push(format!("{home}/netis-maker"));
    }
    candidates.extend(configured.iter().map(|c| expand_home(c, home)));

    let mut accepted: Vec<String> = Vec::new();
    let mut ignored = Vec::new();
    for c in &candidates {
        let norm = normalize(c);
        let drive_root = matches!(norm.as_bytes(), [b'a'..=b'z', b':']);
        if norm.is_empty() || drive_root || (!norm_home.is_empty() && norm == norm_home) {
            ignored.push(java_trim(c).to_string());
        } else if !accepted.contains(&norm) {
            accepted.push(norm);
        }
    }
    Roots { accepted, ignored }
}

pub fn classify(cwd: Option<&str>, accepted: &[String]) -> Category {
    let Some(cwd) = cwd.filter(|c| !java_is_blank(c)) else {
        return Category::Direct;
    };
    let norm = normalize(cwd);
    let under = accepted.iter().any(|root| {
        !root.is_empty()
            && norm
                .strip_prefix(root.as_str())
                .is_some_and(|rest| rest.is_empty() || rest.starts_with('/'))
    });
    if under {
        Category::Symphony
    } else {
        Category::Direct
    }
}
