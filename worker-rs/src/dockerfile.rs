//! Dockerfile parsing, post-processing and the Dockerfile-generation prompt.
//!
//! Pure functions mirroring `DockerfileSupport`, `DeployService` (prompt part) and
//! `DeployPrebuilder.promptSection`. Java semantics are kept on purpose: lines end at
//! `\R` (`\r\n`, `\n`, VT, FF, `\r`, NEL, LS, PS), `trim()` cuts chars <= U+0020, `\s` is
//! ASCII-only, digits are Unicode `Nd` BMP characters (`Character.digit`).
//! The golden file `contract/cases/dockerfile.json` pins all of it.

use std::collections::HashMap;

use crate::contract::{DOCKERFILE_PROMPT, deploy_texts};
use crate::parser::java_is_whitespace;

/// `DeployService.DEFAULT_DOCKERFILE_PROMPT` (used when the configured template is blank).
/// Pinned by the golden cases `dockerfilePrompt/blank-template-uses-default`,
/// `null-template-uses-default` and `empty-template-uses-default`.
const DEFAULT_DOCKERFILE_PROMPT: &str = "현재 디렉토리 프로젝트를 컨테이너로 실행할 production용 Dockerfile을\n현재 디렉토리 루트에 생성하세요. 멀티스테이지 빌드, EXPOSE 포트 명시,\nDockerfile 외 파일 생성 금지. 완료 후 내용을 출력하세요.\n";

/// The Dockerfile prompt template from `worker.yml` (golden copy), for callers that need the
/// configured default.
pub fn default_template() -> &'static str {
    DOCKERFILE_PROMPT
}

/// Java `String.split("\\R")` segments (empty segments kept; callers ignore them).
fn lines(text: &str) -> Vec<&str> {
    let mut out = Vec::new();
    let mut start = 0;
    let mut iter = text.char_indices().peekable();
    while let Some((i, c)) = iter.next() {
        let len = match c {
            '\r' => {
                if matches!(iter.peek(), Some((_, '\n'))) {
                    iter.next();
                    2
                } else {
                    1
                }
            }
            '\n' | '\u{B}' | '\u{C}' | '\u{85}' | '\u{2028}' | '\u{2029}' => c.len_utf8(),
            _ => continue,
        };
        out.push(&text[start..i]);
        start = i + len;
    }
    out.push(&text[start..]);
    out
}

/// Java `String.trim()`: removes chars up to and including U+0020.
fn trim(s: &str) -> &str {
    s.trim_matches(|c: char| c <= ' ')
}

/// Java regex `\s` (ASCII only).
fn is_regex_space(c: char) -> bool {
    matches!(c, ' ' | '\t' | '\n' | '\u{B}' | '\u{C}' | '\r')
}

/// Java `Character.toUpperCase(char)` (single char only; multi-char mappings stay unchanged).
fn upper(c: char) -> char {
    let mut it = c.to_uppercase();
    match (it.next(), it.next()) {
        (Some(u), None) => u,
        _ => c,
    }
}

fn lower(c: char) -> char {
    let mut it = c.to_lowercase();
    match (it.next(), it.next()) {
        (Some(l), None) => l,
        _ => c,
    }
}

/// Java `equalsIgnoreCase` / `regionMatches(true, ..)` per-char rule.
fn eq_ignore_case_char(a: char, b: char) -> bool {
    a == b || upper(a) == upper(b) || lower(upper(a)) == lower(upper(b))
}

fn eq_ignore_case(a: &str, b: &str) -> bool {
    let mut x = a.chars();
    let mut y = b.chars();
    loop {
        match (x.next(), y.next()) {
            (None, None) => return true,
            (Some(p), Some(q)) if eq_ignore_case_char(p, q) => {}
            _ => return false,
        }
    }
}

/// `line.regionMatches(true, 0, keyword, 0, keyword.len())`; returns the rest after the keyword.
fn strip_keyword_ignore_case<'a>(line: &'a str, keyword: &str) -> Option<&'a str> {
    let mut chars = line.char_indices();
    for k in keyword.chars() {
        let (_, c) = chars.next()?;
        if !eq_ignore_case_char(c, k) {
            return None;
        }
    }
    Some(chars.next().map_or("", |(i, _)| &line[i..]))
}

/// Zero code points of the BMP `Nd` ranges (`Character.digit(char, 10)` works on UTF-16 units).
const DIGIT_ZEROS: &[u32] = &[
    0x0030, 0x0660, 0x06F0, 0x07C0, 0x0966, 0x09E6, 0x0A66, 0x0AE6, 0x0B66, 0x0BE6, 0x0C66, 0x0CE6,
    0x0D66, 0x0DE6, 0x0E50, 0x0ED0, 0x0F20, 0x1040, 0x1090, 0x17E0, 0x1810, 0x1946, 0x19D0, 0x1A80,
    0x1A90, 0x1B50, 0x1BB0, 0x1C40, 0x1C50, 0xA620, 0xA8D0, 0xA900, 0xA9D0, 0xA9F0, 0xAA50, 0xABF0,
    0xFF10,
];

/// Java `Character.digit(c, 10)`.
fn java_digit(c: char) -> Option<u32> {
    let cp = c as u32;
    if cp > 0xFFFF {
        return None;
    }
    DIGIT_ZEROS
        .iter()
        .find(|&&z| cp >= z && cp < z + 10)
        .map(|&z| cp - z)
}

/// Java `Integer.parseInt(s)` (radix 10).
pub(crate) fn java_parse_int(s: &str) -> Option<i32> {
    let mut chars = s.chars().peekable();
    let negative = match chars.peek() {
        Some('-') => {
            chars.next();
            true
        }
        Some('+') => {
            chars.next();
            false
        }
        _ => false,
    };
    let mut value: i64 = 0;
    let mut any = false;
    for c in chars {
        let d = java_digit(c)?;
        any = true;
        value = value * 10 + i64::from(d);
        if value > i64::from(i32::MAX) + 1 {
            return None;
        }
    }
    if !any {
        return None;
    }
    let value = if negative { -value } else { value };
    i32::try_from(value).ok()
}

/// First non-comment `EXPOSE` directive's first port. A non-numeric first port ends the search
/// (Java returns empty). Java returns an `Integer`, so the type is `i32` (`EXPOSE -1` is `-1`).
pub fn parse_exposed_port(text: &str) -> Option<i32> {
    for raw in lines(text) {
        let line = trim(raw);
        if line.starts_with('#') {
            continue;
        }
        let Some(rest) = strip_keyword_ignore_case(line, "EXPOSE") else {
            continue;
        };
        let rest = trim(rest);
        if rest.is_empty() {
            continue;
        }
        let first_token = rest.split(is_regex_space).next().unwrap_or("");
        let port = first_token.split('/').next().unwrap_or("");
        return java_parse_int(port);
    }
    None
}

/// `JAVA_LOCALE_BLOCK` appended (with a newline separator when needed); the flag says whether it
/// was appended. A non-comment line that already mentions `JAVA_TOOL_OPTIONS` or `user.language`
/// leaves the text untouched (`false`). (Java `null` input is `Optional.empty`; callers map it.)
pub fn append_java_locale(text: &str) -> (String, bool) {
    for raw in lines(text) {
        let line = trim(raw);
        if line.starts_with('#') {
            continue;
        }
        if line.contains("JAVA_TOOL_OPTIONS") || line.contains("user.language") {
            return (text.to_string(), false);
        }
    }
    (append_block(text, &deploy_texts().blocks.java_locale), true)
}

fn append_block(text: &str, block: &str) -> String {
    let sep = if text.is_empty() || text.ends_with('\n') {
        ""
    } else {
        "\n"
    };
    format!("{text}{sep}{block}")
}

/// Delivery-file COPY block appended unconditionally (generated Dockerfiles only).
pub fn append_artifact_copy(text: &str) -> String {
    append_block(text, &deploy_texts().blocks.artifact_copy)
}

/// Whether a non-comment line touches the Tomcat context (`VirtualWebappLoader`, `PreResources`,
/// `context.xml`; case-sensitive).
pub fn touches_tomcat_context(text: &str) -> bool {
    lines(text).into_iter().any(|raw| {
        let line = trim(raw);
        !line.starts_with('#')
            && (line.contains("VirtualWebappLoader")
                || line.contains("PreResources")
                || line.contains("context.xml"))
    })
}

/// `{image token, AS name}` of a FROM line (flags such as `--platform=` skipped); `None` for
/// comments and other directives.
fn parse_from(raw: &str) -> Option<(&str, Option<&str>)> {
    let line = trim(raw);
    if line.starts_with('#') {
        return None;
    }
    let tokens: Vec<&str> = line
        .split(is_regex_space)
        .filter(|t| !t.is_empty())
        .collect();
    if tokens.len() < 2 || !eq_ignore_case(tokens[0], "FROM") {
        return None;
    }
    let mut i = 1;
    while i < tokens.len() && tokens[i].starts_with("--") {
        i += 1;
    }
    if i >= tokens.len() {
        return None;
    }
    let alias = if i + 2 < tokens.len() && eq_ignore_case(tokens[i + 1], "AS") {
        Some(tokens[i + 2])
    } else {
        None
    };
    Some((tokens[i], alias))
}

/// Registry images named by FROM lines (first-seen order, no duplicates). Earlier stage names
/// (case-insensitive), `scratch` and names containing `$` are skipped.
pub fn parse_base_images(text: &str) -> Vec<String> {
    let mut images: Vec<String> = Vec::new();
    let mut stages: Vec<String> = Vec::new();
    for raw in lines(text) {
        let Some((image, alias)) = parse_from(raw) else {
            continue;
        };
        let key = image.to_lowercase();
        let registry = key != "scratch" && !image.contains('$') && !stages.contains(&key);
        if registry && !images.iter().any(|i| i == image) {
            images.push(image.to_string());
        }
        if let Some(a) = alias {
            stages.push(a.to_lowercase());
        }
    }
    images
}

/// Image of the last FROM; a stage-name reference is followed back to its defining image.
pub fn final_stage_image(text: &str) -> Option<String> {
    let mut stage_images: HashMap<String, String> = HashMap::new();
    let mut last = None;
    for raw in lines(text) {
        let Some((image, alias)) = parse_from(raw) else {
            continue;
        };
        let resolved = stage_images
            .get(&image.to_lowercase())
            .cloned()
            .unwrap_or_else(|| image.to_string());
        if let Some(a) = alias {
            stage_images.insert(a.to_lowercase(), resolved.clone());
        }
        last = Some(resolved);
    }
    last
}

/// Major version of an official `tomcat:<digits>...` image (1 to 3 leading digits).
pub fn tomcat_major(image: &str) -> Option<u32> {
    let mut r = trim(image);
    if let Some(at) = r.find('@') {
        r = &r[..at];
    }
    let last = r.rsplit('/').next().unwrap_or(r);
    let colon = last.find(':')?;
    if !eq_ignore_case(&last[..colon], "tomcat") {
        return None;
    }
    let tag = &last[colon + 1..];
    let digits: Vec<u32> = tag.chars().map_while(java_digit).collect();
    if digits.is_empty() || digits.len() > 3 {
        return None;
    }
    Some(digits.iter().fold(0, |acc, d| acc * 10 + d))
}

/// Last USER value of the final stage (reset by every FROM).
fn final_stage_last_user(text: &str) -> Option<String> {
    let mut user: Option<String> = None;
    for raw in lines(text) {
        let line = trim(raw);
        if line.starts_with('#') {
            continue;
        }
        if parse_from(raw).is_some() {
            user = None;
        } else if let Some(rest) = strip_keyword_ignore_case(line, "USER")
            && rest.chars().next().is_some_and(java_is_whitespace)
        {
            let value = trim(rest);
            if !value.is_empty() {
                user = Some(value.to_string());
            }
        }
    }
    user
}

/// Config-override block (Tomcat <= 7: VirtualWebappLoader, else PreResources) appended, then
/// `USER <last user of the final stage>` when there was one.
pub fn append_config_override(text: &str, tomcat_major: u32) -> String {
    let blocks = &deploy_texts().blocks;
    let block = if tomcat_major <= 7 {
        &blocks.config_override_tomcat7
    } else {
        &blocks.config_override_tomcat8
    };
    let mut out = append_block(text, block);
    if let Some(user) = final_stage_last_user(text) {
        out.push_str("USER ");
        out.push_str(&user);
        out.push('\n');
    }
    out
}

/// `.dockerignore` content that sends only the prebuild folder as build context.
pub fn dockerignore_for_prebuild() -> &'static str {
    &deploy_texts().blocks.dockerignore_prebuild
}

/// `DeployPrebuilder.promptSection(stagedName, artifactPattern)`.
pub fn prebuild_prompt_section(staged_name: &str, artifact_pattern: &str) -> String {
    let tpl = &deploy_texts().rules.prebuild_section;
    let mut out = String::with_capacity(tpl.len() + staged_name.len() + artifact_pattern.len());
    let mut rest = tpl.as_str();
    while let Some(pos) = rest.find('{') {
        out.push_str(&rest[..pos]);
        let tail = &rest[pos..];
        if let Some(t) = tail.strip_prefix("{staged}") {
            out.push_str(staged_name);
            rest = t;
        } else if let Some(t) = tail.strip_prefix("{artifact}") {
            out.push_str(artifact_pattern);
            rest = t;
        } else {
            out.push('{');
            rest = &tail[1..];
        }
    }
    out.push_str(rest);
    out
}

/// `DeployService.regenerateSection(missing)`.
pub fn regenerate_section(missing: &[String]) -> String {
    deploy_texts()
        .rules
        .regenerate
        .replacen("%s", &missing.join(", "), 1)
}

/// Java `String.isBlank()`.
fn is_blank(s: &str) -> bool {
    s.chars().all(java_is_whitespace)
}

/// Dockerfile-generation prompt: `DeployService.dockerfilePrompt(...)` plus, when
/// `regenerate_missing` is given, `regenerateSection`.
///
/// Signature differs from the brief (the Java function takes the template and a ready-made
/// prebuild section): `template` is the configured template (`None`/blank -> default),
/// `prebuild_section` is the text from [`prebuild_prompt_section`] (`None`/blank -> omitted).
pub fn build_prompt(
    template: Option<&str>,
    github_repo: &str,
    branch: &str,
    prebuild_section: Option<&str>,
    with_override_rule: bool,
    regenerate_missing: Option<&[String]>,
) -> String {
    let rules = &deploy_texts().rules;
    let base = match template {
        Some(t) if !is_blank(t) => t,
        _ => DEFAULT_DOCKERFILE_PROMPT,
    };
    let mut out = base
        .replace("{github_repo}", github_repo)
        .replace("{branch}", branch);
    if let Some(section) = prebuild_section.filter(|s| !is_blank(s)) {
        if !out.ends_with('\n') {
            out.push('\n');
        }
        out.push('\n');
        out.push_str(section);
        if !section.ends_with('\n') {
            out.push('\n');
        }
    }
    out.push_str(&rules.no_build);
    if with_override_rule {
        out.push_str(&rules.config_override);
    }
    if let Some(missing) = regenerate_missing {
        out.push_str(&regenerate_section(missing));
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::Value;

    fn s(v: &Value) -> Option<&str> {
        v.as_str()
    }

    fn strings(v: &Value) -> Option<Vec<String>> {
        v.as_array()
            .map(|a| a.iter().map(|x| x.as_str().unwrap().to_string()).collect())
    }

    #[test]
    fn dockerfile_cases_from_contract() {
        let raw = include_str!("../contract/cases/dockerfile.json");
        let cases: Vec<Value> = serde_json::from_str(raw).unwrap();
        let mut counts: std::collections::BTreeMap<String, usize> =
            std::collections::BTreeMap::new();
        for case in &cases {
            let name = case["name"].as_str().unwrap();
            let input = &case["input"];
            let exp = &case["expected"];
            let f = input["fn"].as_str().unwrap();
            let df = s(&input["dockerfile"]);
            *counts.entry(f.to_string()).or_default() += 1;
            match f {
                "parseExposedPort" => {
                    let got = df.and_then(parse_exposed_port);
                    assert_eq!(got.map(i64::from), exp.as_i64(), "{name}");
                }
                "appendJavaLocale" => {
                    let got = df.map(append_java_locale).filter(|r| r.1).map(|r| r.0);
                    assert_eq!(got.as_deref(), s(exp), "{name}");
                }
                "appendArtifactCopy" => {
                    assert_eq!(
                        append_artifact_copy(df.unwrap_or("")),
                        exp.as_str().unwrap(),
                        "{name}"
                    );
                }
                "touchesTomcatContext" => {
                    let got = df.is_some_and(touches_tomcat_context);
                    assert_eq!(Some(got), exp.as_bool(), "{name}");
                }
                "parseBaseImages" => {
                    let got = df.map(parse_base_images).unwrap_or_default();
                    assert_eq!(Some(got), strings(exp), "{name}");
                }
                "finalStageImage" => {
                    let got = df.and_then(final_stage_image);
                    assert_eq!(got.as_deref(), s(exp), "{name}");
                }
                "tomcatMajor" => {
                    let got = s(&input["image"]).and_then(tomcat_major);
                    assert_eq!(got.map(i64::from), exp.as_i64(), "{name}");
                }
                "appendConfigOverride" => {
                    let major = input["tomcatMajor"].as_u64().unwrap() as u32;
                    assert_eq!(
                        append_config_override(df.unwrap_or(""), major),
                        exp.as_str().unwrap(),
                        "{name}"
                    );
                }
                "dockerfilePrompt" => {
                    let missing = strings(&input["missingBaseImages"]);
                    let got = build_prompt(
                        s(&input["template"]),
                        s(&input["repo"]).unwrap(),
                        s(&input["branch"]).unwrap(),
                        s(&input["prebuildSection"]),
                        input["hasOverrideFiles"].as_bool().unwrap(),
                        missing.as_deref(),
                    );
                    assert_eq!(got, exp.as_str().unwrap(), "{name}");
                }
                "regenerateSection" => {
                    let missing = strings(&input["missing"]).unwrap();
                    assert_eq!(
                        regenerate_section(&missing),
                        exp.as_str().unwrap(),
                        "{name}"
                    );
                }
                other => panic!("{name}: unknown fn {other}"),
            }
        }
        let expected = [
            ("parseExposedPort", 37),
            ("appendJavaLocale", 13),
            ("appendArtifactCopy", 5),
            ("touchesTomcatContext", 11),
            ("parseBaseImages", 25),
            ("finalStageImage", 14),
            ("tomcatMajor", 27),
            ("appendConfigOverride", 42),
            ("dockerfilePrompt", 18),
            ("regenerateSection", 2),
        ];
        for (f, n) in expected {
            assert_eq!(counts.get(f).copied().unwrap_or(0), n, "case count for {f}");
        }
        assert_eq!(cases.len(), 194, "total case count");
    }

    #[test]
    fn prompt_has_no_unreplaced_placeholders() {
        let section = prebuild_prompt_section("app.war", "target/*.war");
        let expected = deploy_texts()
            .rules
            .prebuild_section
            .replace("{staged}", "app.war")
            .replace("{artifact}", "target/*.war");
        assert_eq!(section, expected);
        let raw = include_str!("../contract/cases/dockerfile.json");
        let cases: Vec<Value> = serde_json::from_str(raw).unwrap();
        let golden = cases
            .iter()
            .find(|c| c["name"] == "dockerfilePrompt/template-with-trailing-newline-and-section")
            .unwrap();
        assert_eq!(
            Some(section.as_str()),
            golden["input"]["prebuildSection"].as_str()
        );
        assert!(section.contains(".netis-prebuild/app.war"));
        assert!(section.contains("`target/*.war`"));
        let missing = vec!["a:1".to_string(), "b:2".to_string()];
        let p = build_prompt(
            Some(default_template()),
            "acme/widgets",
            "main",
            Some(&section),
            true,
            Some(&missing),
        );
        for ph in ["{github_repo}", "{branch}", "{staged}", "{artifact}", "%s"] {
            assert!(!p.contains(ph), "unreplaced {ph}");
        }
        assert!(p.contains("a:1, b:2"));
        assert!(p.contains("acme/widgets"));
    }
}
