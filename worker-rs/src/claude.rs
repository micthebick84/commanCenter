//! `claude -p` executor (Java `ClaudeExecAdapter`): command line, stdin prompt, separate
//! stdout/stderr, timeout with process-tree kill, envelope parsing, stderr tail.

use crate::contract::secret_env_names;
use crate::dto::{McpSpec, Usage};
use crate::log;
use crate::mcp::{McpArgs, McpSupport};
use crate::proc;
use crate::repo;
use serde_json::Value;
use std::ffi::OsString;
use std::path::{Path, PathBuf};
use std::process::Command;
use std::time::Duration;

/// Longest stderr tail appended to a failed run, in UTF-16 code units (Java `String.length`).
const STDERR_TAIL_UNITS: usize = 2000;

#[derive(Debug, Clone)]
pub struct ExecResult {
    pub exit_code: i32,
    pub stdout: String,
    pub duration_ms: u64,
    pub usage: Option<Usage>,
}

#[derive(Clone)]
pub struct ClaudeExec {
    pub cli: PathBuf,
    pub mcp: McpSupport,
}

/// Hand-written so a future change to `McpSupport` cannot leak MCP headers through here:
/// only the CLI path and the MCP server names are printed.
impl std::fmt::Debug for ClaudeExec {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("ClaudeExec")
            .field("cli", &self.cli)
            .field("mcp_servers", &self.mcp.server_names())
            .finish()
    }
}

/// Command-line arguments after the program name, in the order pinned by the Java
/// `ClaudeExecAdapterTest`: `-p --output-format json --setting-sources project
/// [--model m] [--effort e] <mcp args>` (`--allowedTools` is variadic, so it goes last).
/// The permission-bypass flag is never added for analysis.
pub fn build_args(model: Option<&str>, effort: Option<&str>, mcp_args: &[String]) -> Vec<String> {
    let mut args: Vec<String> = [
        "-p",
        "--output-format",
        "json",
        "--setting-sources",
        "project",
    ]
    .iter()
    .map(|s| s.to_string())
    .collect();
    if let Some(m) = model.filter(|m| !m.trim().is_empty()) {
        args.push("--model".into());
        args.push(m.to_string());
    }
    if let Some(e) = effort.filter(|e| !e.trim().is_empty()) {
        args.push("--effort".into());
        args.push(e.to_string());
    }
    args.extend(mcp_args.iter().cloned());
    args
}

/// Arguments of the Dockerfile-generation run, Java `buildCommand(path, true, null, null,
/// mcpArgs)`: the fixed five, `--dangerously-skip-permissions`, then the MCP arguments. No model,
/// no effort. Only the deploy uses it; [`build_args`] never adds the flag.
pub fn skip_permissions_args(mcp_args: &[String]) -> Vec<String> {
    let mut args = build_args(None, None, &[]);
    args.push("--dangerously-skip-permissions".into());
    args.extend(mcp_args.iter().cloned());
    args
}

/// Java `ClaudeExecAdapter.NO_TOOLS_ARGS`: no tools and no MCP servers, text only.
pub const NO_TOOLS_ARGS: [&str; 3] = ["--strict-mcp-config", "--tools", ""];

/// Command-line arguments of the tool-less run, Java `buildCommand(path, false, model, null,
/// NO_TOOLS_ARGS)`: the fixed five, `--model` when the model is not blank, then
/// [`NO_TOOLS_ARGS`]. No effort, no MCP arguments, never the permission-bypass flag.
pub fn no_tools_command_args(model: &str) -> Vec<String> {
    let extra: Vec<String> = NO_TOOLS_ARGS.iter().map(|s| s.to_string()).collect();
    build_args(Some(model), None, &extra)
}

/// Parent env minus the stack secrets (names compared case-insensitively).
pub fn child_env(parent: impl Iterator<Item = (String, String)>) -> Vec<(String, String)> {
    parent
        .filter(|(k, _)| !secret_env_names().iter().any(|n| n.eq_ignore_ascii_case(k)))
        .collect()
}

/// The env claude runs with (analysis, the close note): [`child_env`] plus git's long-paths
/// setting as environment config entries ([`repo::long_paths_config_env`]) — Java
/// `ClaudeExecAdapter.processBuilder`. The git a session runs itself in its worktree does not go
/// through [`repo::GIT_LONG_PATHS`], and past 260 characters it stops or silently misses edits.
/// An existing `GIT_CONFIG_COUNT` is continued, not overwritten; one git rejects leaves the env
/// as it is (a warning).
pub fn claude_env(parent: impl Iterator<Item = (String, String)>) -> Vec<(String, String)> {
    let mut env = child_env(parent);
    let count = env
        .iter()
        .find(|(k, _)| same_env_name(k, repo::GIT_CONFIG_COUNT))
        .map(|(_, v)| v.clone());
    let extra = long_paths_entries(count.as_deref());
    env.retain(|(k, _)| !extra.iter().any(|(e, _)| same_env_name(k, e)));
    env.extend(extra);
    env
}

/// [`claude_env`] for the Dockerfile run, which hands the parent env over as OS strings
/// ([`proc::apply_env`]: same-name entries are replaced). A count that is not even text turns
/// into U+FFFD here, which git's rule rejects as well.
pub fn apply_claude_env(cmd: &mut Command, parent: &[(OsString, OsString)]) {
    let count = parent
        .iter()
        .find(|(k, _)| same_env_name(&k.to_string_lossy(), repo::GIT_CONFIG_COUNT))
        .map(|(_, v)| v.to_string_lossy());
    let extra = long_paths_entries(count.as_deref());
    proc::apply_env(cmd, parent, secret_env_names(), &extra);
}

/// The entries to add after `count` (the current `GIT_CONFIG_COUNT`, `None` when absent); empty,
/// with a warning, when git rejects it.
fn long_paths_entries(count: Option<&str>) -> Vec<(String, String)> {
    match repo::long_paths_config_env(count) {
        Some(entries) => entries,
        None => {
            log::warn(&format!(
                "{} is a value git does not accept, so core.longpaths was not added to claude's env - every git in that env fails",
                repo::GIT_CONFIG_COUNT
            ));
            Vec::new()
        }
    }
}

/// Env names: case-insensitive on Windows (as the system and git there), exact elsewhere.
fn same_env_name(a: &str, b: &str) -> bool {
    if cfg!(windows) {
        a.eq_ignore_ascii_case(b)
    } else {
        a == b
    }
}

/// `java.time.Duration.toString`: `PT10M`, `PT30S`, `PT1H30M`, `PT1.5S`, `PT0S`.
pub fn iso_duration(d: Duration) -> String {
    let total = d.as_secs();
    let (h, m, s) = (total / 3600, (total % 3600) / 60, total % 60);
    let nanos = d.subsec_nanos();
    if total == 0 && nanos == 0 {
        return "PT0S".into();
    }
    let mut out = String::from("PT");
    if h != 0 {
        out.push_str(&format!("{h}H"));
    }
    if m != 0 {
        out.push_str(&format!("{m}M"));
    }
    if s != 0 || nanos != 0 {
        out.push_str(&s.to_string());
        if nanos != 0 {
            let frac = format!("{nanos:09}");
            out.push('.');
            out.push_str(frac.trim_end_matches('0'));
        }
        out.push('S');
    }
    out
}

/// The last `max_units` UTF-16 code units of `s`, and whether anything was cut.
/// Cuts only at character boundaries: if the cut would fall inside a surrogate pair
/// (an emoji), the whole character is dropped, so the tail is never longer than
/// `max_units` and never invalid. Reused by the result reporter (Task 7).
pub fn tail_utf16(s: &str, max_units: usize) -> (String, bool) {
    let total: usize = s.chars().map(char::len_utf16).sum();
    if total <= max_units {
        return (s.to_string(), false);
    }
    let mut units = 0;
    let mut start = s.len();
    for (idx, ch) in s.char_indices().rev() {
        let n = ch.len_utf16();
        if units + n > max_units {
            break;
        }
        units += n;
        start = idx;
    }
    (s[start..].to_string(), true)
}

/// Java `BufferedReader.readLine` loop that appends `'\n'` to every line: line ends
/// (`\n`, `\r\n`, lone `\r`) become `\n` and a missing final one is added.
fn java_lines(s: &str) -> String {
    let mut out = String::with_capacity(s.len() + 1);
    let mut chars = s.chars().peekable();
    let mut pending = false;
    while let Some(c) = chars.next() {
        match c {
            '\r' => {
                if chars.peek() == Some(&'\n') {
                    chars.next();
                }
                out.push('\n');
                pending = false;
            }
            '\n' => {
                out.push('\n');
                pending = false;
            }
            _ => {
                out.push(c);
                pending = true;
            }
        }
    }
    if pending {
        out.push('\n');
    }
    out
}

/// Jackson `JsonNode.asLong(0)`: numbers truncate, numeric strings parse, booleans are
/// 1/0, everything else (missing, null, object, array) is 0.
fn as_long(v: Option<&Value>) -> i64 {
    match v {
        Some(Value::Number(n)) => n.as_i64().unwrap_or_else(|| {
            n.as_u64()
                .map(|u| u.min(i64::MAX as u64) as i64)
                .unwrap_or_else(|| n.as_f64().map(|f| f as i64).unwrap_or(0))
        }),
        Some(Value::String(s)) => {
            let t = s.trim();
            t.parse::<i64>()
                .ok()
                .or_else(|| t.parse::<f64>().ok().map(|f| f as i64))
                .unwrap_or(0)
        }
        Some(Value::Bool(b)) => i64::from(*b),
        _ => 0,
    }
}

/// Unwraps the `claude -p --output-format json` envelope. Anything that does not fit
/// (not a JSON object, no cost/usage, `result` not a string) yields the raw text and no
/// usage. Usage is the sum over `modelUsage` (it includes sub-agents) when that object is
/// non-empty, else the `usage` fields; `is_error` is not looked at.
pub fn parse_envelope(raw: &str) -> (String, Option<Usage>) {
    if raw.trim().is_empty() {
        return (raw.to_string(), None);
    }
    // like Jackson `readTree`: only the first value matters, trailing text is ignored
    let first = serde_json::Deserializer::from_str(raw.trim())
        .into_iter::<Value>()
        .next();
    let Some(Ok(Value::Object(node))) = first else {
        return (raw.to_string(), None);
    };
    let cost = node.get("total_cost_usd").filter(|v| v.is_number());
    let usage_obj = node.get("usage").filter(|v| v.is_object());
    if cost.is_none() && usage_obj.is_none() {
        return (raw.to_string(), None);
    }
    let cost_usd = cost.and_then(Value::as_f64).unwrap_or(0.0);
    let model_usage = node
        .get("modelUsage")
        .and_then(Value::as_object)
        .filter(|m| !m.is_empty());
    let usage = match model_usage {
        Some(models) => {
            let mut u = Usage {
                cost_usd,
                input_tokens: 0,
                output_tokens: 0,
                cache_creation_tokens: 0,
                cache_read_tokens: 0,
            };
            for m in models.values() {
                u.input_tokens += as_long(m.get("inputTokens"));
                u.output_tokens += as_long(m.get("outputTokens"));
                u.cache_creation_tokens += as_long(m.get("cacheCreationInputTokens"));
                u.cache_read_tokens += as_long(m.get("cacheReadInputTokens"));
            }
            u
        }
        None => {
            let u = usage_obj;
            let field = |name: &str| as_long(u.and_then(|o| o.get(name)));
            Usage {
                cost_usd,
                input_tokens: field("input_tokens"),
                output_tokens: field("output_tokens"),
                cache_creation_tokens: field("cache_creation_input_tokens"),
                cache_read_tokens: field("cache_read_input_tokens"),
            }
        }
    };
    let text = match node.get("result") {
        Some(Value::String(s)) => s.clone(),
        _ => raw.to_string(),
    };
    (text, Some(usage))
}

impl ClaudeExec {
    /// Dockerfile generation (Java `exec(prompt, dir, timeout, List.of(), true)`): permission
    /// checks skipped, the merged base MCP config only, no model or effort. The child starts from
    /// `parent_env` (OS strings, so nothing is converted lossily) minus the stack secrets.
    /// `Err` = could not run, or the limit was hit (`claude timeout after PT10M`).
    pub fn exec_skip_permissions(
        &self,
        prompt: &str,
        dir: &Path,
        timeout: Duration,
        parent_env: &[(OsString, OsString)],
    ) -> Result<ExecResult, String> {
        self.skip_permissions_run(prompt, dir, timeout, parent_env, None)
    }

    /// [`ClaudeExec::exec_skip_permissions`] with `mask` applied to the answer text and to stderr
    /// before the stderr tail is cut (2000 units, as in Java): a secret at the cut cannot leave a
    /// piece of itself behind. The deploy passes its claim's `SecretMasker`.
    pub fn exec_skip_permissions_masked(
        &self,
        prompt: &str,
        dir: &Path,
        timeout: Duration,
        parent_env: &[(OsString, OsString)],
        mask: &dyn Fn(&str) -> String,
    ) -> Result<ExecResult, String> {
        self.skip_permissions_run(prompt, dir, timeout, parent_env, Some(mask))
    }

    fn skip_permissions_run(
        &self,
        prompt: &str,
        dir: &Path,
        timeout: Duration,
        parent_env: &[(OsString, OsString)],
        mask: Option<&dyn Fn(&str) -> String>,
    ) -> Result<ExecResult, String> {
        let mut cmd = Command::new(&self.cli);
        apply_claude_env(&mut cmd, parent_env);
        cmd.args(skip_permissions_args(&self.mcp.base_args()))
            .current_dir(dir);
        self.run_command(cmd, prompt, timeout, mask)
    }

    /// Text only, no tools and no MCP servers (Java `execWithoutTools`, the close note). Runs with
    /// the worker's own environment (secrets stripped). `Err` = could not run, or the limit was
    /// hit (`claude timeout after PT2M`).
    pub fn exec_without_tools(
        &self,
        prompt: &str,
        dir: &Path,
        timeout: Duration,
        model: &str,
    ) -> Result<ExecResult, String> {
        let parent = std::env::vars_os().map(|(k, v)| {
            (
                k.to_string_lossy().into_owned(),
                v.to_string_lossy().into_owned(),
            )
        });
        self.exec_without_tools_with_env(prompt, dir, timeout, model, parent)
    }

    /// [`ClaudeExec::exec_without_tools`] with an explicit parent environment (tests inject their own).
    pub fn exec_without_tools_with_env(
        &self,
        prompt: &str,
        dir: &Path,
        timeout: Duration,
        model: &str,
        parent_env: impl Iterator<Item = (String, String)>,
    ) -> Result<ExecResult, String> {
        let mut cmd = Command::new(&self.cli);
        cmd.args(no_tools_command_args(model))
            .current_dir(dir)
            .env_clear()
            .envs(claude_env(parent_env));
        self.run_command(cmd, prompt, timeout, None)
    }

    /// Runs claude with the worker's own environment (secrets stripped).
    pub fn exec(
        &self,
        prompt: &str,
        dir: &Path,
        timeout: Duration,
        mcps_extra: &[McpSpec],
        model: Option<&str>,
        effort: Option<&str>,
    ) -> Result<ExecResult, String> {
        // Lossy like the rest of the program: a non-Unicode entry is kept, not dropped.
        let parent = std::env::vars_os().map(|(k, v)| {
            (
                k.to_string_lossy().into_owned(),
                v.to_string_lossy().into_owned(),
            )
        });
        self.exec_with_env(prompt, dir, timeout, mcps_extra, model, effort, parent)
    }

    /// [`ClaudeExec::exec`] with an explicit parent environment (tests inject their own).
    /// `Err` = could not run, or the limit was hit (`claude timeout after PT10M`).
    #[allow(clippy::too_many_arguments)]
    pub fn exec_with_env(
        &self,
        prompt: &str,
        dir: &Path,
        timeout: Duration,
        mcps_extra: &[McpSpec],
        model: Option<&str>,
        effort: Option<&str>,
        parent_env: impl Iterator<Item = (String, String)>,
    ) -> Result<ExecResult, String> {
        let mcp_args = match self.mcp.args_for(mcps_extra) {
            Ok(a) => a,
            Err(e) => {
                log::error(&format!(
                    "per-task MCP config failed - continuing without extras: {e}"
                ));
                McpArgs {
                    args: self.mcp.base_args(),
                    temp_file: None,
                }
            }
        };
        let result = self.run(
            prompt,
            dir,
            timeout,
            model,
            effort,
            &mcp_args.args,
            parent_env,
        );
        if let Some(tmp) = &mcp_args.temp_file
            && let Err(e) = std::fs::remove_file(tmp)
            && e.kind() != std::io::ErrorKind::NotFound
        {
            log::warn(&format!(
                "could not delete temporary MCP config {}: {e}",
                tmp.display()
            ));
        }
        result
    }

    #[allow(clippy::too_many_arguments)]
    fn run(
        &self,
        prompt: &str,
        dir: &Path,
        timeout: Duration,
        model: Option<&str>,
        effort: Option<&str>,
        mcp_args: &[String],
        parent_env: impl Iterator<Item = (String, String)>,
    ) -> Result<ExecResult, String> {
        let mut cmd = Command::new(&self.cli);
        cmd.args(build_args(model, effort, mcp_args))
            .current_dir(dir)
            .env_clear()
            .envs(claude_env(parent_env));
        self.run_command(cmd, prompt, timeout, None)
    }

    /// Runs a prepared claude command: prompt on stdin, envelope unwrapped, stderr tail added
    /// to a failed run's text.
    /// `mask` (deploy only) is applied to the answer text and to stderr before its tail is cut;
    /// without it the output is exactly Java's.
    fn run_command(
        &self,
        mut cmd: Command,
        prompt: &str,
        timeout: Duration,
        mask: Option<&dyn Fn(&str) -> String>,
    ) -> Result<ExecResult, String> {
        let out = proc::run(&mut cmd, Some(prompt.as_bytes()), timeout)
            .map_err(|e| format!("claude could not be started: {}", e.kind()))?;
        if out.timed_out {
            return Err(format!("claude timeout after {}", iso_duration(timeout)));
        }
        let stdout = java_lines(&out.stdout);
        let stderr = java_lines(&out.stderr);
        let (mut text, usage) = parse_envelope(&stdout);
        if usage.is_none() {
            log::warn(&format!(
                "claude envelope not parsed - usage not collected (stdout {} bytes)",
                stdout.len()
            ));
        }
        if let Some(mask) = mask {
            text = mask(&text);
        }
        if out.exit_code != 0 && !stderr.is_empty() {
            let stderr = match mask {
                Some(mask) => mask(&stderr),
                None => stderr,
            };
            let (tail, cut) = tail_utf16(&stderr, STDERR_TAIL_UNITS);
            text.push_str("\n[stderr]\n");
            if cut {
                text.push('…');
            }
            text.push_str(&tail);
        }
        Ok(ExecResult {
            exit_code: out.exit_code,
            stdout: text,
            duration_ms: out.duration_ms,
            usage,
        })
    }
}

/// The `tailChars` goldens (Java `DeployService.tail`) against the claude-output tail rule in deploy.rs (`…` pushed before `tail_utf16`'s text when it cut).
#[cfg(test)]
mod tail_golden {
    #[test]
    fn tail_chars_cases_from_contract() {
        let raw = include_str!("../contract/cases/prebuild.json");
        let cases: Vec<serde_json::Value> = serde_json::from_str(raw).unwrap();
        let mut n = 0;
        for case in cases.iter().filter(|c| c["input"]["fn"] == "tailChars") {
            let input = &case["input"];
            // a null text is "" in Rust
            let text = input["text"].as_str().unwrap_or("");
            let max = usize::try_from(input["max"].as_i64().unwrap()).unwrap();
            let (tail, cut) = super::tail_utf16(text, max);
            let got = if cut { format!("…{tail}") } else { tail };
            assert_eq!(got, case["expected"].as_str().unwrap(), "{}", case["name"]);
            n += 1;
        }
        assert_eq!(n, 9, "tailChars case count");
    }
}
