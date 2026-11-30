//! Test-only stand-in for the `claude` CLI (built only with `--features test-bins`).
//!
//! Behavior is driven by environment variables so tests need no per-OS shell scripts:
//!
//! | variable                      | effect                                                        |
//! |-------------------------------|---------------------------------------------------------------|
//! | `FAKE_CLAUDE_ECHO_STDIN=1`    | copy stdin (read to EOF) to stdout                            |
//! | `FAKE_CLAUDE_STDOUT_FILE`     | print that file's bytes to stdout                             |
//! | `FAKE_CLAUDE_STDERR`          | print that string to stderr                                   |
//! | `FAKE_CLAUDE_RECORD`          | write `{"args","stdin","cwd","envKeys"}` JSON to that path    |
//! | `FAKE_CLAUDE_SPAWN_CHILD=1`   | spawn a copy of this program (inherits stdout/stderr) that    |
//! |                               | sleeps `FAKE_CLAUDE_CHILD_SLEEP_MS` (default 60000), and      |
//! |                               | print `child_pid=<pid>` on stdout                             |
//! | `FAKE_CLAUDE_SLEEP_MS`        | sleep this long before exiting                                |
//! | `FAKE_CLAUDE_CHILD_PID_FILE`  | with SPAWN_CHILD: also write the spawned child's pid to that file |
//! | `FAKE_CLAUDE_AUTH_JSON`       | when args are `auth status --json`: print this text, then exit |
//! | `FAKE_CLAUDE_EXIT`            | exit code (default 0)                                         |
//! | `FAKE_CLAUDE_PRINT_ENV=1`     | print every environment variable as `env:NAME=value` to stdout |
//! | `FAKE_CLAUDE_SCRIPT`          | JSON list of timed writes, run after the plain outputs above:  |
//! |                               | `{"stream":"out" or "err","text":"..","hex":"ff fe 41","sleepMs":N}` |
//! |                               | (sleep first, then write `text` or the raw bytes of `hex`, flush) |
//! | `FAKE_CLAUDE_NEST=1`           | with SPAWN_CHILD: the child spawns the grandchild and exits at once |
//! | `FAKE_CLAUDE_CHILD_SCRIPT`    | with SPAWN_CHILD: becomes the spawned child's SCRIPT           |
//! | `FAKE_CLAUDE_DOCKERFILES`     | JSON list: the Nth claude-style call (args contain `-p`) writes |
//! |                               | entry N (the last one repeats) to `./Dockerfile`; `null` writes |
//! |                               | nothing. Other calls (e.g. as a build command) never write     |
//! | `FAKE_CLAUDE_CALLS`           | file holding the number of claude-style calls so far (needed  |
//! |                               | for N > 0; without it every call is the first)                 |
//! | `FAKE_CLAUDE_SLEEPS_MS`       | JSON list of numbers: the Nth claude-style call sleeps entry N |
//! |                               | (the last one repeats) instead of `FAKE_CLAUDE_SLEEP_MS`       |
//!
//! Stdin is only read when `ECHO_STDIN` or `RECORD` is set, so a caller that never
//! closes stdin does not hang a run that does not need it.

use std::io::{Read, Write};
use std::process::{Command, Stdio};
use std::time::Duration;

fn var(name: &str) -> Option<String> {
    std::env::var(name).ok().filter(|v| !v.is_empty())
}

fn decode_hex(text: &str) -> Vec<u8> {
    let digits: Vec<u8> = text
        .bytes()
        .filter(u8::is_ascii_hexdigit)
        .map(|b| (b as char).to_digit(16).expect("hex digit") as u8)
        .collect();
    digits.chunks(2).map(|p| p[0] * 16 + p[1]).collect()
}

/// Runs the `FAKE_CLAUDE_SCRIPT` steps: sleep, write to stdout or stderr, flush.
fn run_script(script: &str) {
    let steps: Vec<serde_json::Value> =
        serde_json::from_str(script).expect("FAKE_CLAUDE_SCRIPT json");
    for step in steps {
        if let Some(ms) = step["sleepMs"].as_u64() {
            std::thread::sleep(Duration::from_millis(ms));
        }
        let bytes = match step["hex"].as_str() {
            Some(hex) => decode_hex(hex),
            None => step["text"].as_str().unwrap_or("").as_bytes().to_vec(),
        };
        if step["stream"].as_str() == Some("err") {
            let mut err = std::io::stderr();
            let _ = err.write_all(&bytes);
            let _ = err.flush();
        } else {
            let mut out = std::io::stdout();
            let _ = out.write_all(&bytes);
            let _ = out.flush();
        }
    }
}

/// Counts this claude-style call in `FAKE_CLAUDE_CALLS`; returns its index (0 = first).
fn next_claude_call() -> usize {
    let calls = var("FAKE_CLAUDE_CALLS");
    let index = calls
        .as_ref()
        .and_then(|p| std::fs::read_to_string(p).ok())
        .and_then(|t| t.trim().parse::<usize>().ok())
        .unwrap_or(0);
    if let Some(path) = &calls {
        std::fs::write(path, (index + 1).to_string()).expect("write calls file");
    }
    index
}

/// Entry `index` of the JSON list in `name` (the last one repeats); `None` without the list.
fn per_call_entry(name: &str, index: usize) -> Option<serde_json::Value> {
    let list: Vec<serde_json::Value> =
        serde_json::from_str(&var(name)?).unwrap_or_else(|_| panic!("{name} json"));
    list.get(index.min(list.len().saturating_sub(1))).cloned()
}

/// Writes the `FAKE_CLAUDE_DOCKERFILES` entry of call `index` to `./Dockerfile`.
fn write_dockerfile(index: usize) {
    if let Some(text) = per_call_entry("FAKE_CLAUDE_DOCKERFILES", index)
        .as_ref()
        .and_then(|v| v.as_str())
    {
        std::fs::write("Dockerfile", text).expect("write Dockerfile");
    }
}

// The spawned child is deliberately never waited for: tests need it to outlive us.
#[allow(clippy::zombie_processes)]
fn main() {
    let echo = var("FAKE_CLAUDE_ECHO_STDIN").as_deref() == Some("1");
    let record = var("FAKE_CLAUDE_RECORD");

    let mut stdin_bytes = Vec::new();
    if echo || record.is_some() {
        let _ = std::io::stdin().read_to_end(&mut stdin_bytes);
    }

    if let Some(path) = record {
        let mut env_keys: Vec<String> = std::env::vars().map(|(k, _)| k).collect();
        env_keys.sort();
        let doc = serde_json::json!({
            "args": std::env::args().skip(1).collect::<Vec<_>>(),
            "stdin": String::from_utf8_lossy(&stdin_bytes),
            "cwd": std::env::current_dir().map(|p| p.display().to_string()).unwrap_or_default(),
            "envKeys": env_keys,
        });
        std::fs::write(path, doc.to_string()).expect("write record file");
    }

    let argv: Vec<String> = std::env::args().skip(1).collect();
    let claude_call = argv.iter().any(|a| a == "-p").then(next_claude_call);
    if let Some(index) = claude_call {
        write_dockerfile(index);
    }

    let mut stdout = std::io::stdout();
    if argv == ["auth", "status", "--json"]
        && let Some(json) = var("FAKE_CLAUDE_AUTH_JSON")
    {
        let _ = stdout.write_all(json.as_bytes());
        let _ = stdout.flush();
        let code = var("FAKE_CLAUDE_EXIT")
            .and_then(|v| v.parse::<i32>().ok())
            .unwrap_or(0);
        std::process::exit(code);
    }
    if echo {
        let _ = stdout.write_all(&stdin_bytes);
    }
    if let Some(path) = var("FAKE_CLAUDE_STDOUT_FILE") {
        let _ = stdout.write_all(&std::fs::read(path).expect("read stdout file"));
    }
    if let Some(text) = var("FAKE_CLAUDE_STDERR") {
        let _ = std::io::stderr().write_all(text.as_bytes());
    }

    if var("FAKE_CLAUDE_PRINT_ENV").as_deref() == Some("1") {
        for (k, v) in std::env::vars() {
            let _ = writeln!(stdout, "env:{k}={v}");
        }
        let _ = stdout.flush();
    }
    if let Some(script) = var("FAKE_CLAUDE_SCRIPT") {
        run_script(&script);
    }

    if var("FAKE_CLAUDE_SPAWN_CHILD").as_deref() == Some("1") {
        let exe = std::env::current_exe().expect("current exe");
        let child_sleep = var("FAKE_CLAUDE_CHILD_SLEEP_MS").unwrap_or_else(|| "60000".into());
        // NEST=1: the spawned child exits at once after spawning a grandchild of its own
        // (script/sleep/pid file are passed down), so the grandchild is orphaned - on Windows
        // `taskkill /T` from the top process no longer reaches it.
        let nest = var("FAKE_CLAUDE_NEST").as_deref() == Some("1");
        let mut cmd = Command::new(exe);
        if nest {
            cmd.env("FAKE_CLAUDE_SPAWN_CHILD", "1")
                .env("FAKE_CLAUDE_SLEEP_MS", "0")
                .env_remove("FAKE_CLAUDE_NEST")
                .env_remove("FAKE_CLAUDE_SCRIPT");
        } else {
            cmd.env_remove("FAKE_CLAUDE_SPAWN_CHILD")
                .env_remove("FAKE_CLAUDE_SCRIPT")
                .env_remove("FAKE_CLAUDE_CHILD_PID_FILE")
                .env_remove("FAKE_CLAUDE_CHILD_SCRIPT")
                .env("FAKE_CLAUDE_SLEEP_MS", &child_sleep)
                .envs(var("FAKE_CLAUDE_CHILD_SCRIPT").map(|v| ("FAKE_CLAUDE_SCRIPT", v)));
        }
        let child = cmd
            .env_remove("FAKE_CLAUDE_STDOUT_FILE")
            .env_remove("FAKE_CLAUDE_STDERR")
            .env_remove("FAKE_CLAUDE_RECORD")
            .env_remove("FAKE_CLAUDE_ECHO_STDIN")
            .env_remove("FAKE_CLAUDE_EXIT")
            .env_remove("FAKE_CLAUDE_AUTH_JSON")
            .env_remove("FAKE_CLAUDE_PRINT_ENV")
            .stdin(Stdio::null())
            .stdout(Stdio::inherit())
            .stderr(Stdio::inherit())
            .spawn()
            .expect("spawn child");
        let _ = writeln!(stdout, "child_pid={}", child.id());
        if let Some(path) = var("FAKE_CLAUDE_CHILD_PID_FILE").filter(|_| !nest) {
            std::fs::write(path, child.id().to_string()).expect("write child pid file");
        }
    }
    let _ = stdout.flush();

    let sleep = claude_call
        .and_then(|i| per_call_entry("FAKE_CLAUDE_SLEEPS_MS", i))
        .and_then(|v| v.as_u64())
        .or_else(|| var("FAKE_CLAUDE_SLEEP_MS").and_then(|v| v.parse::<u64>().ok()));
    if let Some(ms) = sleep {
        std::thread::sleep(Duration::from_millis(ms));
    }
    let code = var("FAKE_CLAUDE_EXIT")
        .and_then(|v| v.parse::<i32>().ok())
        .unwrap_or(0);
    std::process::exit(code);
}
