//! Child-process runner (Java `ProcessRunner.execute` / `ClaudeExecAdapter.run`).
//!
//! Reader threads drain stdout and stderr while the caller waits for the process to
//! EXIT (not for EOF) up to a limit. After a normal exit the readers get at most
//! [`READER_GRACE`] to finish, so a grandchild that keeps the pipes open cannot block
//! the call. On timeout the whole process tree is killed.

use crate::{log, mask};
use std::collections::HashSet;
use std::ffi::OsString;
use std::io::{Read, Write};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::process::{Child, Command, ExitStatus, Stdio};
use std::sync::{Arc, Mutex, mpsc};
use std::thread::JoinHandle;
use std::time::{Duration, Instant};

/// How long to wait for the output readers once the process has exited (or was killed).
const READER_GRACE: Duration = Duration::from_secs(2);
const EXIT_POLL: Duration = Duration::from_millis(15);
/// Upper bound for the kill helper, and for the child's exit after the kill.
/// After a timeout kill, how long output is still collected (Java `drain.join(5s)`).
const POST_KILL_DRAIN: Duration = Duration::from_secs(5);
const KILL_WAIT: Duration = Duration::from_secs(10);

#[derive(Debug, Clone)]
pub struct Output {
    pub exit_code: i32,
    pub stdout: String,
    pub stderr: String,
    pub timed_out: bool,
    pub duration_ms: u64,
}

/// Output collected by a reader thread. `closed` mirrors Java `OutputDrain.close()`: once
/// `run` has taken its final snapshot the thread discards anything it still reads, so a
/// grandchild that keeps writing cannot grow memory after the call returned.
#[derive(Clone, Default)]
struct Sink(Arc<Mutex<SinkState>>);

#[derive(Default)]
struct SinkState {
    buf: Vec<u8>,
    closed: bool,
}

impl Sink {
    fn push(&self, data: &[u8]) {
        if let Ok(mut s) = self.0.lock()
            && !s.closed
        {
            s.buf.extend_from_slice(data);
        }
    }

    /// Final snapshot as lossy UTF-8; later `push` calls are ignored.
    fn take_and_close(&self) -> String {
        let bytes = match self.0.lock() {
            Ok(mut s) => {
                s.closed = true;
                std::mem::take(&mut s.buf)
            }
            Err(_) => Vec::new(),
        };
        String::from_utf8_lossy(&bytes).into_owned()
    }
}

fn drain<R: Read + Send + 'static>(mut src: R) -> (Sink, JoinHandle<()>) {
    let sink = Sink::default();
    let target = sink.clone();
    let handle = std::thread::spawn(move || {
        let mut buf = [0u8; 8192];
        loop {
            match src.read(&mut buf) {
                Ok(0) | Err(_) => break,
                Ok(n) => target.push(&buf[..n]),
            }
        }
    });
    (sink, handle)
}

/// Runs `cmd` with piped stdout/stderr. `stdin` (if any) is written on its own thread and
/// then closed; without it the child's stdin is null.
pub fn run(cmd: &mut Command, stdin: Option<&[u8]>, timeout: Duration) -> std::io::Result<Output> {
    cmd.stdin(if stdin.is_some() {
        Stdio::piped()
    } else {
        Stdio::null()
    })
    .stdout(Stdio::piped())
    .stderr(Stdio::piped());
    #[cfg(unix)]
    {
        use std::os::unix::process::CommandExt;
        cmd.process_group(0); // own group, so the whole tree can be killed
    }

    let started = Instant::now();
    let mut child = cmd.spawn()?;
    let (out_sink, out_reader) = drain(child.stdout.take().expect("piped stdout"));
    let (err_sink, err_reader) = drain(child.stderr.take().expect("piped stderr"));
    if let (Some(data), Some(mut pipe)) = (stdin, child.stdin.take()) {
        let data = data.to_vec();
        // Own thread: a child that writes a lot before reading must not deadlock us.
        std::thread::spawn(move || {
            let _ = pipe.write_all(&data);
            // dropping `pipe` closes the child's stdin
        });
    }

    // Every early return closes both sinks, so detached readers stop collecting output.
    let close_sinks = || {
        out_sink.take_and_close();
        err_sink.take_and_close();
    };
    let deadline = started + timeout;
    let mut timed_out = false;
    let status = loop {
        match child.try_wait() {
            Ok(Some(status)) => break status,
            Ok(None) => {}
            Err(e) => {
                let _ = kill_tree(&mut child);
                close_sinks();
                return Err(e);
            }
        }
        if Instant::now() >= deadline {
            timed_out = true;
            match kill_tree(&mut child) {
                Ok(status) => break status,
                Err(e) => {
                    close_sinks();
                    return Err(e);
                }
            }
        }
        std::thread::sleep(EXIT_POLL);
    };
    let duration_ms = started.elapsed().as_millis() as u64;

    // Readers may be stuck behind a grandchild that holds the pipe: wait briefly, then
    // return whatever was read so far (the threads are detached and end with the pipe).
    let grace_end = Instant::now() + READER_GRACE;
    while !(out_reader.is_finished() && err_reader.is_finished()) && Instant::now() < grace_end {
        std::thread::sleep(Duration::from_millis(10));
    }

    Ok(Output {
        exit_code: status.code().unwrap_or(-1),
        stdout: out_sink.take_and_close(),
        stderr: err_sink.take_and_close(),
        timed_out,
        duration_ms,
    })
}

/// Polls `poll` every [`EXIT_POLL`] until it yields a value or `limit` has passed.
/// `Ok(None)` = still nothing after `limit`; an error from `poll` ends the wait at once.
fn wait_bounded<T>(
    limit: Duration,
    mut poll: impl FnMut() -> std::io::Result<Option<T>>,
) -> std::io::Result<Option<T>> {
    let end = Instant::now() + limit;
    loop {
        if let Some(v) = poll()? {
            return Ok(Some(v));
        }
        if Instant::now() >= end {
            return Ok(None);
        }
        std::thread::sleep(EXIT_POLL);
    }
}

/// Runs a kill helper (`taskkill` / `kill`) and waits for it at most [`KILL_WAIT`]; a helper
/// that hangs is killed itself. Never blocks longer than that.
fn run_kill_helper(cmd: &mut Command) {
    let Ok(mut helper) = cmd
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
    else {
        return;
    };
    if !matches!(wait_bounded(KILL_WAIT, || helper.try_wait()), Ok(Some(_))) {
        log::warn(&format!(
            "kill helper (pid {}) did not finish in {}s - killing it",
            helper.id(),
            KILL_WAIT.as_secs()
        ));
        let _ = helper.kill();
        let _ = wait_bounded(KILL_WAIT, || helper.try_wait());
    }
}

/// Kills the child and everything it started, then waits (bounded) for the child's exit.
/// `Err` when the child is still alive after [`KILL_WAIT`] - logged with its pid; the caller
/// gets the error instead of hanging (the process is not ended here).
fn kill_tree(child: &mut Child) -> std::io::Result<ExitStatus> {
    let pid = child.id();
    #[cfg(windows)]
    run_kill_helper(Command::new("taskkill").args(["/PID", &pid.to_string(), "/T", "/F"]));
    #[cfg(unix)]
    run_kill_helper(Command::new("kill").args(["-KILL", "--", &format!("-{pid}")]));
    let _ = child.kill(); // fallback: at least the direct child
    match wait_bounded(KILL_WAIT, || child.try_wait()) {
        Ok(Some(status)) => Ok(status),
        Ok(None) => {
            log::error(&format!(
                "process {pid} could not be killed (still running {}s after the kill)",
                KILL_WAIT.as_secs()
            ));
            Err(std::io::Error::other(format!(
                "process {pid} could not be killed"
            )))
        }
        Err(e) => Err(e),
    }
}

// ---- merged, line-streaming run (Java `ProcessRunner.execute` with a line callback) ------

/// Result of [`run_merged`]: stdout and stderr in one stream, one `\n` after every line
/// (like Java's `OutputDrain`, the last partial line included).
#[derive(Debug, Clone)]
pub struct StreamOutput {
    pub exit_code: i32,
    pub output: String,
    pub timed_out: bool,
    pub duration_ms: u64,
}

/// Splits a byte stream into lines like Java `BufferedReader.readLine`: `\n`, `\r\n` and a
/// lone `\r` all end a line (docker prints `\r`-only progress updates). Bytes of an unfinished
/// line are kept between reads, so a multi-byte UTF-8 character split across reads decodes
/// correctly; invalid UTF-8 becomes U+FFFD. Cost is linear: every byte is scanned once.
#[derive(Default)]
struct LineSplitter {
    pending: Vec<u8>,
    /// The previous chunk ended with `\r`: a `\n` right after it belongs to the same break.
    after_cr: bool,
}

impl LineSplitter {
    fn feed(&mut self, mut data: &[u8], emit: &mut impl FnMut(String)) {
        if self.after_cr {
            self.after_cr = false;
            if data.first() == Some(&b'\n') {
                data = &data[1..];
            }
        }
        while let Some(i) = data.iter().position(|&b| b == b'\n' || b == b'\r') {
            self.pending.extend_from_slice(&data[..i]);
            emit(String::from_utf8_lossy(&self.pending).into_owned());
            self.pending.clear();
            let cr = data[i] == b'\r';
            data = &data[i + 1..];
            if cr {
                match data.first() {
                    Some(&b'\n') => data = &data[1..],
                    None => self.after_cr = true,
                    _ => {}
                }
            }
        }
        self.pending.extend_from_slice(data);
    }

    /// End of stream: an unfinished line is still a line.
    fn finish(&mut self, emit: &mut impl FnMut(String)) {
        if !self.pending.is_empty() {
            emit(String::from_utf8_lossy(&self.pending).into_owned());
            self.pending.clear();
        }
    }
}

/// Reads `src` to EOF on a detached thread and sends complete lines. When the receiver is gone
/// (the call returned) the thread keeps reading and discards, like Java `OutputDrain.close()`:
/// closing the pipe instead could make a grandchild that still writes fail.
fn pump_lines<R: Read + Send + 'static>(mut src: R, tx: mpsc::Sender<String>) -> JoinHandle<()> {
    std::thread::spawn(move || {
        let mut splitter = LineSplitter::default();
        let mut send = |line: String| {
            let _ = tx.send(line);
        };
        let mut buf = vec![0u8; 64 * 1024];
        loop {
            match src.read(&mut buf) {
                Ok(0) | Err(_) => break,
                Ok(n) => splitter.feed(&buf[..n], &mut send),
            }
        }
        splitter.finish(&mut send);
    })
}

/// Runs `cmd` with stdout and stderr merged into one line stream (stdin is null).
///
/// Java merges the two at OS level (`redirectErrorStream`); `std::process` cannot do that
/// without extra crates, so two reader threads feed one channel and the order between the two
/// streams is by ARRIVAL, not byte-exact. `on_line` is called on the CALLING thread, in
/// arrival order, with the line break removed; a panicking callback is ignored (Java ignores
/// callback exceptions). Like [`run`] the wait is for process EXIT, not EOF, up to `timeout`;
/// on timeout the whole tree is killed and `timed_out` is set. After the exit the readers get
/// at most [`READER_GRACE`] of silence (a grandchild may hold the pipe), and the callback is
/// never called after this function returned. A timed-out run collects for at most
/// [`POST_KILL_DRAIN`] after the kill, however chatty a surviving grandchild is.
///
/// The line channel is unbounded: a slow `on_line` makes memory grow, it never stalls the child.
/// A panicking `on_line` is caught and ignored for that line.
pub fn run_merged(
    cmd: &mut Command,
    timeout: Duration,
    mut on_line: Option<&mut dyn FnMut(&str)>,
) -> std::io::Result<StreamOutput> {
    cmd.stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    #[cfg(unix)]
    {
        use std::os::unix::process::CommandExt;
        cmd.process_group(0);
    }
    let started = Instant::now();
    let mut child = cmd.spawn()?;
    let (tx, rx) = mpsc::channel::<String>();
    let _out_reader = pump_lines(child.stdout.take().expect("piped stdout"), tx.clone());
    let _err_reader = pump_lines(child.stderr.take().expect("piped stderr"), tx);

    let mut output = String::new();
    let mut deliver = |line: String| {
        output.push_str(&line);
        output.push('\n');
        if let Some(f) = on_line.as_mut() {
            let _ = catch_unwind(AssertUnwindSafe(|| f(&line)));
        }
    };

    let deadline = started + timeout;
    let mut timed_out = false;
    let status = loop {
        match child.try_wait() {
            Ok(Some(status)) => break status,
            Ok(None) => {}
            Err(e) => {
                let _ = kill_tree(&mut child);
                return Err(e);
            }
        }
        if Instant::now() >= deadline {
            timed_out = true;
            break kill_tree(&mut child)?;
        }
        // Wakes at once for a line; otherwise re-checks the child every EXIT_POLL. (When both
        // readers have ended the channel is disconnected and this returns at once: the loop
        // then spins on try_wait only until the child is reaped, which is immediate.)
        match rx.recv_timeout(EXIT_POLL) {
            Ok(line) => deliver(line),
            Err(mpsc::RecvTimeoutError::Timeout) => {}
            Err(mpsc::RecvTimeoutError::Disconnected) => std::thread::sleep(EXIT_POLL),
        }
    };
    let duration_ms = started.elapsed().as_millis() as u64;

    // Lines still queued or in flight. Ends at EOF of both pipes, after READER_GRACE without a
    // new line (a grandchild holding the pipe), or - after a normal exit - at the time limit.
    // A timed-out run gets its own absolute cap (Java: `drain.join(5s)` after the kill): a
    // grandchild that survived the tree kill and keeps writing must not keep us here.
    let hard_end = if timed_out {
        Instant::now() + POST_KILL_DRAIN
    } else {
        deadline
    };
    let mut last_progress = Instant::now();
    loop {
        match rx.try_recv() {
            Ok(line) => {
                deliver(line);
                last_progress = Instant::now();
                if Instant::now() >= hard_end {
                    break;
                }
                continue;
            }
            Err(mpsc::TryRecvError::Disconnected) => break,
            Err(mpsc::TryRecvError::Empty) => {}
        }
        let idle = last_progress.elapsed();
        let wait = (READER_GRACE.saturating_sub(idle))
            .min(hard_end.saturating_duration_since(Instant::now()));
        if wait.is_zero() {
            break;
        }
        match rx.recv_timeout(wait) {
            Ok(line) => {
                deliver(line);
                last_progress = Instant::now();
                if Instant::now() >= hard_end {
                    break;
                }
            }
            Err(_) => break,
        }
    }
    drop(rx); // readers keep draining and discard; nothing reaches the callback any more

    Ok(StreamOutput {
        exit_code: status.code().unwrap_or(-1),
        output,
        timed_out,
        duration_ms,
    })
}

/// Java `ProcessRunner.applyEnv` on a fresh environment: start from `parent`, drop every name
/// in `remove` AND every name that equals an `extra` name, both case-insensitively (Windows
/// env names ignore case; Java upper-cases with `Locale.ROOT`), then add `extra`. Applied with
/// `env_clear` + `envs`, so the child sees exactly that set. It calls `env_clear()`, so it
/// must run BEFORE any other `cmd.env(..)` (those would be wiped). `parent` is `OsString` pairs
/// (`std::env::vars_os()`, see [`parent_env`]) because a parent value need not be Unicode;
/// names are compared via their lossy text, values are passed through untouched.
pub fn apply_env(
    cmd: &mut Command,
    parent: &[(OsString, OsString)],
    remove: &[String],
    extra: &[(String, String)],
) {
    let doomed: HashSet<String> = remove
        .iter()
        .map(|n| n.as_str())
        .chain(extra.iter().map(|(k, _)| k.as_str()))
        .map(|n| n.to_uppercase())
        .collect();
    cmd.env_clear();
    cmd.envs(
        parent
            .iter()
            .filter(|(k, _)| !doomed.contains(&k.to_string_lossy().to_uppercase()))
            .map(|(k, v)| (k, v)),
    );
    cmd.envs(extra.iter().map(|(k, v)| (k, v)));
}

/// The current process environment, for [`apply_env`]'s `parent`.
pub fn parent_env() -> Vec<(OsString, OsString)> {
    std::env::vars_os().collect()
}

// ---- command text and error messages (Java `describe`, `ProcessException`) ------------------

const MASKED_VALUE: &str = "•••";
const ERROR_TAIL_UTF16: usize = 2000;

fn mask_env_assignment(assignment: &str) -> String {
    match assignment.find('=') {
        Some(eq) => format!("{}{MASKED_VALUE}", &assignment[..=eq]),
        None => assignment.to_string(),
    }
}

/// Command line for logs and error texts: `-e`/`--env` assignment values (also `--env=` and
/// glued `-eNAME=value`) become `•••`, URL credentials are hidden. Same quirks as Java: an
/// `-e` right after `-e` is taken as the value, `-eX` without `=` after the name is left alone.
pub fn describe(args: &[String]) -> String {
    let mut shown: Vec<String> = Vec::with_capacity(args.len());
    let mut next_is_env = false;
    for arg in args {
        if next_is_env {
            shown.push(mask_env_assignment(arg));
            next_is_env = false;
        } else if arg == "-e" || arg == "--env" {
            shown.push(arg.clone());
            next_is_env = true;
        } else if let Some(rest) = arg.strip_prefix("--env=") {
            shown.push(format!("--env={}", mask_env_assignment(rest)));
        } else if arg.starts_with("-e") && arg.len() > 2 && arg.find('=').is_some_and(|i| i > 2) {
            shown.push(format!("-e{}", mask_env_assignment(&arg[2..])));
        } else {
            shown.push(arg.clone());
        }
    }
    mask::mask(&shown.join(" "))
}

/// Java `ProcessRunner.timeoutMessage`.
pub fn timeout_message(secs: u64, args: &[String]) -> String {
    format!("process timeout ({secs}s): {}", describe(args))
}

/// Last `max` UTF-16 units of `s`, with a leading `…` when something was cut (Java `tail`).
/// A cut inside a surrogate pair cannot be represented in a Rust string: that half becomes U+FFFD.
fn tail_utf16(s: &str, max: usize) -> String {
    let units: Vec<u16> = s.encode_utf16().collect();
    if units.len() <= max {
        return s.to_string();
    }
    format!("…{}", String::from_utf16_lossy(&units[units.len() - max..]))
}

/// Java `ProcessException` message: command (masked) and the masked tail of the output. Java cuts
/// the tail first and masks the URL credentials afterwards (the contract pins this). With
/// `mask_first` the whole output is masked before the cut, so no half of a secret survives it.
fn failure_message(
    args: &[String],
    code: i32,
    output: &str,
    mask_first: Option<&dyn Fn(&str) -> String>,
) -> String {
    let mut msg = format!("process failed ({code}): {}", describe(args));
    if !output.chars().all(crate::parser::java_is_whitespace) {
        msg.push_str("\n--- output ---\n");
        match mask_first {
            Some(mask_text) => msg.push_str(&tail_utf16(&mask_text(output), ERROR_TAIL_UTF16)),
            None => msg.push_str(&mask::mask(&tail_utf16(output, ERROR_TAIL_UTF16))),
        }
    }
    msg
}

/// Why a process call failed; `Display` is the Java exception message.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ProcError {
    Failed { code: i32, message: String },
    Timeout { message: String },
    Io(String),
}

impl ProcError {
    pub fn timeout(secs: u64, args: &[String]) -> ProcError {
        ProcError::Timeout {
            message: timeout_message(secs, args),
        }
    }

    pub fn message(&self) -> &str {
        match self {
            ProcError::Failed { message, .. }
            | ProcError::Timeout { message }
            | ProcError::Io(message) => message,
        }
    }
}

impl std::fmt::Display for ProcError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(self.message())
    }
}

impl std::error::Error for ProcError {}

impl From<std::io::Error> for ProcError {
    fn from(e: std::io::Error) -> ProcError {
        ProcError::Io(e.to_string())
    }
}

/// Java `ProcessRunner.requireSuccess`: Ok for exit code 0, otherwise `Failed` with the Java
/// message. A timed-out run is not special here (Java throws the timeout before it gets this
/// far): callers check `timed_out` first and build [`ProcError::timeout`] with their limit.
pub fn require_success(cmd_args: &[String], out: &StreamOutput) -> Result<(), ProcError> {
    check_exit(cmd_args, out, None)
}

/// [`require_success`] with a caller-supplied mask for the output (e.g. a `SecretMasker`), applied
/// to the whole output before the tail is cut. `mask_text` must include the URL mask.
pub fn require_success_masked(
    cmd_args: &[String],
    out: &StreamOutput,
    mask_text: &dyn Fn(&str) -> String,
) -> Result<(), ProcError> {
    check_exit(cmd_args, out, Some(mask_text))
}

fn check_exit(
    cmd_args: &[String],
    out: &StreamOutput,
    mask_first: Option<&dyn Fn(&str) -> String>,
) -> Result<(), ProcError> {
    if out.exit_code == 0 {
        return Ok(());
    }
    Err(ProcError::Failed {
        code: out.exit_code,
        message: failure_message(cmd_args, out.exit_code, &out.output, mask_first),
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::mpsc;

    /// A reader fed from a channel, so the test decides when data arrives.
    struct ChannelReader(mpsc::Receiver<Vec<u8>>);

    impl Read for ChannelReader {
        fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
            match self.0.recv() {
                Ok(data) => {
                    buf[..data.len()].copy_from_slice(&data);
                    Ok(data.len())
                }
                Err(_) => Ok(0),
            }
        }
    }

    #[test]
    fn wait_bounded_gives_up_on_a_condition_that_never_holds() {
        let t0 = Instant::now();
        let mut polls = 0;
        let got = wait_bounded::<()>(Duration::from_millis(120), || {
            polls += 1;
            Ok(None)
        })
        .unwrap();
        assert_eq!(got, None);
        let took = t0.elapsed();
        assert!(took >= Duration::from_millis(120), "{took:?}");
        assert!(took < Duration::from_secs(5), "{took:?}");
        assert!(polls >= 2, "polled {polls} times");
    }

    #[test]
    fn wait_bounded_returns_as_soon_as_the_value_appears() {
        let mut polls = 0;
        let got = wait_bounded(Duration::from_secs(30), || {
            polls += 1;
            Ok((polls == 3).then_some(42))
        })
        .unwrap();
        assert_eq!(got, Some(42));
        assert_eq!(polls, 3);
    }

    #[test]
    fn wait_bounded_passes_a_poll_error_through() {
        let got = wait_bounded::<()>(Duration::from_secs(30), || {
            Err(std::io::Error::other("try_wait failed"))
        });
        assert_eq!(got.unwrap_err().to_string(), "try_wait failed");
    }

    #[test]
    fn drain_discards_data_after_close() {
        let (tx, rx) = mpsc::channel();
        let (sink, handle) = drain(ChannelReader(rx));
        tx.send(b"before".to_vec()).unwrap();
        // Wait (bounded) until the thread has collected the first chunk.
        let t0 = Instant::now();
        while sink.0.lock().unwrap().buf.is_empty() && t0.elapsed() < Duration::from_secs(5) {
            std::thread::sleep(Duration::from_millis(5));
        }
        assert_eq!(sink.take_and_close(), "before");
        // The "grandchild" keeps writing after run returned: nothing may be kept.
        tx.send(b"after-after-after".to_vec()).unwrap();
        drop(tx);
        handle.join().unwrap();
        let state = sink.0.lock().unwrap();
        assert!(
            state.buf.is_empty(),
            "collected after close: {:?}",
            state.buf
        );
    }

    fn strings(v: &serde_json::Value) -> Vec<String> {
        v.as_array()
            .unwrap()
            .iter()
            .map(|s| s.as_str().unwrap().to_string())
            .collect()
    }

    #[test]
    fn describe_cases_from_contract() {
        let raw = include_str!("../contract/cases/command-echo.json");
        let cases: Vec<serde_json::Value> = serde_json::from_str(raw).unwrap();
        let mut n = 0;
        for case in cases {
            if case["input"]["fn"] != "describe" {
                continue; // buildRunEcho belongs to the deploy target
            }
            n += 1;
            let name = case["name"].as_str().unwrap();
            let got = describe(&strings(&case["input"]["command"]));
            assert_eq!(got, case["expected"].as_str().unwrap(), "{name}");
        }
        assert!(n >= 20, "only {n} describe cases");
    }

    /// `stdout` is null, a string, or `{"repeat":[{"text","times"}]}`.
    fn contract_stdout(v: &serde_json::Value) -> Option<String> {
        match v {
            serde_json::Value::Null => None,
            serde_json::Value::String(s) => Some(s.clone()),
            other => Some(
                other["repeat"]
                    .as_array()
                    .unwrap()
                    .iter()
                    .map(|r| {
                        r["text"]
                            .as_str()
                            .unwrap()
                            .repeat(r["times"].as_u64().unwrap() as usize)
                    })
                    .collect(),
            ),
        }
    }

    #[test]
    fn process_error_texts_from_contract() {
        let raw = include_str!("../contract/cases/process-errors.json");
        let cases: Vec<serde_json::Value> = serde_json::from_str(raw).unwrap();
        let (mut failed, mut timeouts) = (0, 0);
        for case in cases {
            let name = case["name"].as_str().unwrap();
            let input = &case["input"];
            let args = strings(&input["command"]);
            let expected = case["expected"].as_str().unwrap();
            match input["fn"].as_str().unwrap() {
                "timeoutMessage" => {
                    timeouts += 1;
                    let secs = input["seconds"].as_u64().unwrap();
                    assert_eq!(timeout_message(secs, &args), expected, "{name}");
                    assert_eq!(
                        ProcError::timeout(secs, &args).to_string(),
                        expected,
                        "{name}"
                    );
                }
                "processException" => {
                    failed += 1;
                    let code = input["exitCode"].as_i64().unwrap() as i32;
                    // Java treats a null stdout like an empty one.
                    let output = contract_stdout(&input["stdout"]).unwrap_or_default();
                    let out = StreamOutput {
                        exit_code: code,
                        output,
                        timed_out: false,
                        duration_ms: 0,
                    };
                    match require_success(&args, &out) {
                        Err(ProcError::Failed { code: c, message }) => {
                            assert_eq!(c, code, "{name}");
                            assert_eq!(message, expected, "{name}");
                        }
                        other => panic!("{name}: {other:?}"),
                    }
                }
                other => panic!("{name}: unknown fn {other}"),
            }
        }
        assert!(failed >= 10 && timeouts >= 5, "{failed} / {timeouts}");
    }

    #[test]
    fn require_success_ok_on_zero() {
        let out = StreamOutput {
            exit_code: 0,
            output: "fine\n".into(),
            timed_out: false,
            duration_ms: 1,
        };
        assert_eq!(
            require_success(&["docker".into(), "ps".into()], &out),
            Ok(())
        );
    }

    fn split_all(chunks: &[&[u8]]) -> Vec<String> {
        let mut lines = Vec::new();
        let mut s = LineSplitter::default();
        for c in chunks {
            s.feed(c, &mut |l| lines.push(l));
        }
        s.finish(&mut |l| lines.push(l));
        lines
    }

    #[test]
    fn splitter_handles_all_line_endings_across_chunk_edges() {
        assert_eq!(split_all(&[b"a\r\nb\rc\nd"]), ["a", "b", "c", "d"]);
        assert_eq!(
            split_all(&[b"a\r", b"\nb\r", b"\r", b"c"]),
            ["a", "b", "", "c"]
        );
        assert_eq!(split_all(&[b"\n\n"]), ["", ""]);
        assert_eq!(split_all(&[b"x\r\n", b"\r\ny"]), ["x", "", "y"]);
        assert!(split_all(&[b""]).is_empty());
    }

    #[test]
    fn splitter_keeps_split_utf8_and_replaces_invalid_bytes() {
        let ga = "가".as_bytes(); // 3 bytes
        assert_eq!(split_all(&[&ga[..1], &ga[1..2], &ga[2..], b"\n"]), ["가"]);
        assert_eq!(split_all(&[b"a\xffb\xc3"]), ["a\u{FFFD}b\u{FFFD}"]);
    }

    #[test]
    fn splitter_long_line_in_small_chunks() {
        let big = vec![b'x'; 1_000_000];
        let mut lines = Vec::new();
        let mut s = LineSplitter::default();
        for c in big.chunks(7) {
            s.feed(c, &mut |l| lines.push(l));
        }
        s.feed(b"\n", &mut |l| lines.push(l));
        assert_eq!(lines.len(), 1);
        assert_eq!(lines[0].len(), 1_000_000);
    }

    #[test]
    fn failure_output_is_masked_before_it_is_cut() {
        let secret = "fake-password-123";
        let output = format!(
            "{secret}{}
",
            "y".repeat(1994)
        );
        let out = StreamOutput {
            exit_code: 1,
            output,
            timed_out: false,
            duration_ms: 0,
        };
        let args = vec!["docker".to_string(), "run".to_string()];
        let mask = |t: &str| t.replace(secret, "•••");
        let Err(ProcError::Failed { message, .. }) = require_success_masked(&args, &out, &mask)
        else {
            panic!("expected a failure");
        };
        for i in 0..=secret.len() - 4 {
            assert!(!message.contains(&secret[i..]), "{message}");
        }
        assert!(message.contains("•••yyy"), "{message}");
    }
}

/// The `tailChars` goldens (Java `DeployService.tail`) against proc.rs `tail_utf16`.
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
            let got = super::tail_utf16(text, max);
            assert_eq!(got, case["expected"].as_str().unwrap(), "{}", case["name"]);
            n += 1;
        }
        assert_eq!(n, 9, "tailChars case count");
    }
}
