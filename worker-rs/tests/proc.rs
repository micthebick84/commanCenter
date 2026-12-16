//! `proc::run` tests. They drive the `fake-claude` helper (needs `--features test-bins`).
#![cfg(feature = "test-bins")]

mod common;

use common::TempDir;
use netis_worker_rs::proc;
use std::process::Command;
use std::time::{Duration, Instant};

fn fake() -> Command {
    Command::new(env!("CARGO_BIN_EXE_fake-claude"))
}

fn parse_child_pid(stdout: &str) -> u32 {
    stdout
        .lines()
        .find_map(|l| l.strip_prefix("child_pid="))
        .expect("child_pid line")
        .trim()
        .parse()
        .expect("pid")
}

fn pid_alive(pid: u32) -> bool {
    if cfg!(windows) {
        let out = Command::new("tasklist")
            .args(["/FI", &format!("PID eq {pid}"), "/NH"])
            .output()
            .expect("tasklist");
        String::from_utf8_lossy(&out.stdout).contains(&pid.to_string())
    } else {
        Command::new("kill")
            .args(["-0", &pid.to_string()])
            .status()
            .map(|s| s.success())
            .unwrap_or(false)
    }
}

fn force_kill(pid: u32) {
    if cfg!(windows) {
        let _ = Command::new("taskkill")
            .args(["/PID", &pid.to_string(), "/F"])
            .output();
    } else {
        let _ = Command::new("kill")
            .args(["-KILL", &pid.to_string()])
            .status();
    }
}

/// Kills the grandchild when dropped, so a failing assertion cannot leak it.
struct KillOnDrop(u32);

impl Drop for KillOnDrop {
    fn drop(&mut self) {
        force_kill(self.0);
    }
}

#[test]
fn captures_stdout_and_stderr_separately() {
    let dir = TempDir::new("proc-out");
    let file = dir.path().join("out.txt");
    std::fs::write(&file, "hello out").unwrap();
    let mut cmd = fake();
    cmd.env("FAKE_CLAUDE_STDOUT_FILE", &file)
        .env("FAKE_CLAUDE_STDERR", "oops err");
    let out = proc::run(&mut cmd, None, Duration::from_secs(30)).unwrap();
    assert_eq!(out.exit_code, 0);
    assert_eq!(out.stdout, "hello out");
    assert_eq!(out.stderr, "oops err");
    assert!(!out.timed_out);
}

#[test]
fn writes_stdin_then_closes() {
    let mut cmd = fake();
    cmd.env("FAKE_CLAUDE_ECHO_STDIN", "1");
    let out = proc::run(
        &mut cmd,
        Some(b"line one\nline two"),
        Duration::from_secs(30),
    )
    .unwrap();
    assert_eq!(out.stdout, "line one\nline two");
}

#[test]
fn utf8_roundtrip_korean() {
    let text = "안녕하세요 NetisMaker 😀";
    let mut cmd = fake();
    cmd.env("FAKE_CLAUDE_ECHO_STDIN", "1");
    let out = proc::run(&mut cmd, Some(text.as_bytes()), Duration::from_secs(30)).unwrap();
    assert_eq!(out.stdout, text);
}

#[test]
fn nonzero_exit_is_reported() {
    let mut cmd = fake();
    cmd.env("FAKE_CLAUDE_EXIT", "7")
        .env("FAKE_CLAUDE_STDERR", "bad");
    let out = proc::run(&mut cmd, None, Duration::from_secs(30)).unwrap();
    assert_eq!(out.exit_code, 7);
    assert_eq!(out.stderr, "bad");
    assert!(!out.timed_out);
}

#[test]
fn timeout_kills_process_tree() {
    let mut cmd = fake();
    cmd.env("FAKE_CLAUDE_SPAWN_CHILD", "1")
        .env("FAKE_CLAUDE_SLEEP_MS", "120000")
        .env("FAKE_CLAUDE_CHILD_SLEEP_MS", "120000");
    let started = Instant::now();
    let out = proc::run(&mut cmd, None, Duration::from_secs(3)).unwrap();
    let elapsed = started.elapsed();
    let grandchild = parse_child_pid(&out.stdout);
    let _guard = KillOnDrop(grandchild);
    // Give the OS a moment to finish tearing the process down before looking.
    std::thread::sleep(Duration::from_millis(300));
    let alive = pid_alive(grandchild);
    assert!(out.timed_out, "expected timed_out");
    assert!(!alive, "grandchild {grandchild} survived the timeout");
    assert!(elapsed < Duration::from_secs(15), "took {elapsed:?}");
}

#[test]
fn returns_when_child_exits_but_grandchild_holds_stdout() {
    let mut cmd = fake();
    cmd.env("FAKE_CLAUDE_SPAWN_CHILD", "1")
        .env("FAKE_CLAUDE_SLEEP_MS", "0")
        .env("FAKE_CLAUDE_CHILD_SLEEP_MS", "120000");
    let started = Instant::now();
    let out = proc::run(&mut cmd, None, Duration::from_secs(30)).unwrap();
    let elapsed = started.elapsed();
    let _guard = KillOnDrop(parse_child_pid(&out.stdout));
    assert!(!out.timed_out);
    assert_eq!(out.exit_code, 0);
    assert!(elapsed < Duration::from_secs(10), "took {elapsed:?}");
}

// ---- proc::run_merged / apply_env -------------------------------------------------------

use std::ffi::OsString;

fn script(steps: serde_json::Value) -> String {
    steps.to_string()
}

fn run_collect(cmd: &mut Command, secs: u64) -> (proc::StreamOutput, Vec<String>) {
    let mut lines: Vec<String> = Vec::new();
    let out = {
        let mut sink = |l: &str| lines.push(l.to_string());
        proc::run_merged(cmd, Duration::from_secs(secs), Some(&mut sink)).unwrap()
    };
    (out, lines)
}

#[test]
fn merged_output_keeps_arrival_order_roughly() {
    let mut cmd = fake();
    cmd.env(
        "FAKE_CLAUDE_SCRIPT",
        script(serde_json::json!([
            {"stream": "out", "text": "one\n"},
            {"stream": "err", "text": "two\n", "sleepMs": 250},
            {"stream": "out", "text": "three\n", "sleepMs": 250},
        ])),
    );
    let (out, lines) = run_collect(&mut cmd, 30);
    assert_eq!(out.exit_code, 0);
    assert!(!out.timed_out);
    assert_eq!(out.output, "one\ntwo\nthree\n");
    assert_eq!(lines, ["one", "two", "three"]);
}

#[test]
fn callback_gets_each_line_once() {
    let mut cmd = fake();
    cmd.env(
        "FAKE_CLAUDE_SCRIPT",
        script(serde_json::json!([
            {"stream": "out", "text": "a\r\nb\n\nc"},
            {"stream": "err", "text": "e1\ne2\n", "sleepMs": 100},
            // keeps the child (and so its stdout) open: without it the EOF that completes "c" races "e2"
            {"stream": "err", "text": "", "sleepMs": 250},
        ])),
    );
    let (out, lines) = run_collect(&mut cmd, 30);
    // the unfinished "c" is only complete at stdout EOF, after the stderr lines
    assert_eq!(lines, ["a", "b", "", "e1", "e2", "c"]);
    // Java appends "\n" after every line it read, the last partial one included.
    assert_eq!(out.output, "a\nb\n\ne1\ne2\nc\n");
}

#[test]
fn works_without_callback() {
    let mut cmd = fake();
    cmd.env("FAKE_CLAUDE_STDERR", "boom\n")
        .env("FAKE_CLAUDE_EXIT", "3");
    let out = proc::run_merged(&mut cmd, Duration::from_secs(30), None).unwrap();
    assert_eq!(out.exit_code, 3);
    assert_eq!(out.output, "boom\n");
}

#[test]
fn cr_only_progress_lines_are_split() {
    let mut cmd = fake();
    cmd.env(
        "FAKE_CLAUDE_SCRIPT",
        script(serde_json::json!([
            {"stream": "out", "text": "10%\r20%\r"},
            {"stream": "out", "text": "\n30%\r\ndone\n", "sleepMs": 100},
        ])),
    );
    let (out, lines) = run_collect(&mut cmd, 30);
    // "20%\r" + "\n" arriving in a later read is ONE line break, not two.
    assert_eq!(lines, ["10%", "20%", "30%", "done"]);
    assert_eq!(out.output, "10%\n20%\n30%\ndone\n");
}

#[test]
fn invalid_utf8_does_not_panic() {
    let mut cmd = fake();
    cmd.env(
        "FAKE_CLAUDE_SCRIPT",
        script(serde_json::json!([
            // "ok " + 0xFF + " end\n", then the 3 bytes of U+AC00 split over two writes.
            {"stream": "out", "hex": "6f 6b 20 ff 20 65 6e 64 0a"},
            {"stream": "out", "hex": "ea b0", "sleepMs": 100},
            {"stream": "out", "hex": "80 0a", "sleepMs": 100},
        ])),
    );
    let (out, lines) = run_collect(&mut cmd, 30);
    assert_eq!(lines, ["ok \u{FFFD} end", "\u{AC00}"]);
    assert_eq!(out.output, "ok \u{FFFD} end\n\u{AC00}\n");
}

#[test]
fn very_long_line_is_delivered() {
    let dir = TempDir::new("proc-long");
    let file = dir.path().join("long.txt");
    let mut body = "x".repeat(1_000_000);
    body.push_str("\nafter\n");
    std::fs::write(&file, &body).unwrap();
    let mut cmd = fake();
    cmd.env("FAKE_CLAUDE_STDOUT_FILE", &file);
    let started = Instant::now();
    let (out, lines) = run_collect(&mut cmd, 30);
    assert_eq!(lines.len(), 2);
    assert_eq!(lines[0].len(), 1_000_000);
    assert_eq!(lines[1], "after");
    assert_eq!(out.output.len(), 1_000_000 + 1 + 6);
    assert!(started.elapsed() < Duration::from_secs(15));
}

#[test]
fn no_callback_after_return_when_grandchild_holds_pipe() {
    let dir = TempDir::new("proc-late");
    let pid_file = dir.path().join("child.pid");
    let mut cmd = fake();
    cmd.env("FAKE_CLAUDE_SPAWN_CHILD", "1")
        .env("FAKE_CLAUDE_CHILD_PID_FILE", &pid_file)
        .env("FAKE_CLAUDE_CHILD_SLEEP_MS", "30000")
        .env(
            "FAKE_CLAUDE_CHILD_SCRIPT",
            script(serde_json::json!([
                {"stream": "out", "text": "early\n"},
                {"stream": "out", "text": "late\n", "sleepMs": 3500},
            ])),
        );
    let seen = std::sync::Arc::new(std::sync::Mutex::new(Vec::<String>::new()));
    let started = Instant::now();
    let out = {
        let seen = seen.clone();
        let mut sink = move |l: &str| seen.lock().unwrap().push(l.to_string());
        proc::run_merged(&mut cmd, Duration::from_secs(60), Some(&mut sink)).unwrap()
    };
    let elapsed = started.elapsed();
    let pid: u32 = std::fs::read_to_string(&pid_file)
        .expect("pid file")
        .trim()
        .parse()
        .unwrap();
    let _guard = KillOnDrop(pid);
    assert!(elapsed < Duration::from_millis(4500), "took {elapsed:?}");
    let at_return = seen.lock().unwrap().clone();
    assert!(at_return.contains(&"early".to_string()), "{at_return:?}");
    assert!(!out.output.contains("late"));
    // The grandchild writes its second line after run_merged returned.
    std::thread::sleep(Duration::from_millis(3000));
    assert_eq!(*seen.lock().unwrap(), at_return, "callback after return");
}

#[test]
fn timeout_kills_tree_and_reports_timed_out() {
    let mut cmd = fake();
    cmd.env("FAKE_CLAUDE_SPAWN_CHILD", "1")
        .env("FAKE_CLAUDE_SLEEP_MS", "120000")
        .env("FAKE_CLAUDE_CHILD_SLEEP_MS", "120000")
        .env(
            "FAKE_CLAUDE_SCRIPT",
            script(serde_json::json!([{"stream": "err", "text": "partial\n"}])),
        );
    let started = Instant::now();
    let (out, lines) = run_collect(&mut cmd, 3);
    let elapsed = started.elapsed();
    let grandchild = parse_child_pid(&out.output);
    let _guard = KillOnDrop(grandchild);
    std::thread::sleep(Duration::from_millis(300));
    assert!(out.timed_out, "expected timed_out");
    assert!(!pid_alive(grandchild), "grandchild {grandchild} survived");
    assert!(elapsed < Duration::from_secs(15), "took {elapsed:?}");
    assert!(lines.contains(&"partial".to_string()), "{lines:?}");
}

fn os(s: &str) -> OsString {
    OsString::from(s)
}

/// Runs the fake with the env built by `apply_env` and returns the `env:` lines it prints.
fn env_seen_by_child(
    parent: &[(OsString, OsString)],
    remove: &[String],
    extra: &[(String, String)],
) -> Vec<(String, String)> {
    let mut cmd = fake();
    proc::apply_env(&mut cmd, parent, remove, extra);
    cmd.env("FAKE_CLAUDE_PRINT_ENV", "1"); // after apply_env: it is not part of the rules
    let out = proc::run_merged(&mut cmd, Duration::from_secs(30), None).unwrap();
    assert_eq!(out.exit_code, 0, "{}", out.output);
    out.output
        .lines()
        .filter_map(|l| l.strip_prefix("env:"))
        .filter_map(|l| l.split_once('='))
        .map(|(k, v)| (k.to_string(), v.to_string()))
        .collect()
}

#[test]
fn apply_env_removes_case_insensitively_then_adds() {
    let parent = vec![(os("Path"), os("parent-path")), (os("KEEP_ME"), os("kept"))];
    let seen = env_seen_by_child(&parent, &[], &[("PATH".into(), "extra-path".into())]);
    let paths: Vec<_> = seen
        .iter()
        .filter(|(k, _)| k.eq_ignore_ascii_case("path"))
        .collect();
    assert_eq!(paths.len(), 1, "{paths:?}");
    assert_eq!(paths[0].1, "extra-path");
    assert!(seen.contains(&("KEEP_ME".to_string(), "kept".to_string())));
}

#[test]
fn apply_env_strips_secret_names() {
    let parent = vec![
        (os("Netis_Secret_Token"), os("fake-token-123")),
        (os("OTHER"), os("fine")),
    ];
    let remove = vec!["NETIS_SECRET_TOKEN".to_string(), "NOT_THERE".to_string()];
    let seen = env_seen_by_child(&parent, &remove, &[("EXTRA_ONE".into(), "1".into())]);
    assert!(
        !seen
            .iter()
            .any(|(k, _)| k.eq_ignore_ascii_case("NETIS_SECRET_TOKEN")),
        "{seen:?}"
    );
    assert!(seen.contains(&("OTHER".to_string(), "fine".to_string())));
    assert!(seen.contains(&("EXTRA_ONE".to_string(), "1".to_string())));
}

#[test]
fn panicking_callback_does_not_crash_run_merged() {
    let mut cmd = fake();
    cmd.env(
        "FAKE_CLAUDE_SCRIPT",
        script(serde_json::json!([{"stream": "out", "text": "one
two
three
"}])),
    );
    let mut calls = 0;
    let out = {
        let mut sink = |_: &str| {
            calls += 1;
            panic!("callback boom");
        };
        proc::run_merged(&mut cmd, Duration::from_secs(30), Some(&mut sink)).unwrap()
    };
    assert_eq!(calls, 3, "later lines are still delivered");
    assert_eq!(
        out.output,
        "one
two
three
"
    );
}

#[test]
fn timed_out_run_delivers_lines_before_timeout_and_nothing_after() {
    let mut cmd = fake();
    cmd.env("FAKE_CLAUDE_SLEEP_MS", "120000").env(
        "FAKE_CLAUDE_SCRIPT",
        script(serde_json::json!([{"stream": "out", "text": "before
"}])),
    );
    let seen = std::sync::Arc::new(std::sync::Mutex::new(Vec::<String>::new()));
    let out = {
        let seen = seen.clone();
        let mut sink = move |l: &str| seen.lock().unwrap().push(l.to_string());
        proc::run_merged(&mut cmd, Duration::from_secs(2), Some(&mut sink)).unwrap()
    };
    assert!(out.timed_out);
    assert_eq!(*seen.lock().unwrap(), ["before"]);
    std::thread::sleep(Duration::from_millis(500));
    assert_eq!(seen.lock().unwrap().len(), 1, "callback after return");
}

#[test]
fn chatty_surviving_grandchild_cannot_hold_a_timed_out_run() {
    // The grandchild prints every 500 ms for ~40 s. On Windows it survives the tree kill
    // (its parent exited first); on Unix the group kill may take it down - then the run simply
    // ends sooner. Either way the call must return within the post-kill cap.
    let dir = TempDir::new("proc-chatty");
    let pid_file = dir.path().join("gc.pid");
    let steps: Vec<_> = (0..80)
        .map(|_| {
            serde_json::json!({"stream": "out", "text": "tick
", "sleepMs": 500})
        })
        .collect();
    let mut cmd = fake();
    cmd.env("FAKE_CLAUDE_SPAWN_CHILD", "1")
        .env("FAKE_CLAUDE_NEST", "1")
        .env("FAKE_CLAUDE_SLEEP_MS", "120000")
        .env("FAKE_CLAUDE_CHILD_SLEEP_MS", "60000")
        .env("FAKE_CLAUDE_CHILD_PID_FILE", &pid_file)
        .env(
            "FAKE_CLAUDE_CHILD_SCRIPT",
            script(serde_json::Value::Array(steps)),
        );
    let started = Instant::now();
    let out = proc::run_merged(&mut cmd, Duration::from_secs(2), None).unwrap();
    let elapsed = started.elapsed();
    if let Some(pid) = std::fs::read_to_string(&pid_file)
        .ok()
        .and_then(|t| t.trim().parse::<u32>().ok())
    {
        let _guard = KillOnDrop(pid);
    }
    assert!(out.timed_out);
    // 2 s timeout + kill + 5 s cap, with slack.
    assert!(elapsed < Duration::from_secs(10), "took {elapsed:?}");
}
