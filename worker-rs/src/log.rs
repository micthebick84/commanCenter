//! Log lines: `<ISO-8601 time with offset> <LEVEL> <message>` on stdout (UTF-8).

use crate::mask::SecretMasker;
use std::io::Write;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use time::OffsetDateTime;
use time::format_description::well_known::Rfc3339;

/// Current time with the local offset; falls back to UTC when the offset is unknown.
fn now() -> OffsetDateTime {
    OffsetDateTime::now_local().unwrap_or_else(|_| OffsetDateTime::now_utc())
}

pub fn format_line(at: OffsetDateTime, level: &str, msg: &str) -> String {
    let ts = at
        .format(&Rfc3339)
        .unwrap_or_else(|_| at.unix_timestamp().to_string());
    format!("{ts} {level} {msg}")
}

fn emit(level: &str, msg: &str) {
    let line = format_line(now(), level, msg);
    let stdout = std::io::stdout();
    let mut out = stdout.lock();
    // A closed stdout must never take the worker down.
    let _ = writeln!(out, "{line}");
    let _ = out.flush();
}

pub fn info(msg: &str) {
    emit("INFO", msg);
}

pub fn warn(msg: &str) {
    emit("WARN", msg);
}

pub fn error(msg: &str) {
    emit("ERROR", msg);
}

/// The line the panic hook logs: `worker-rs fatal: panic: <masked message> at <location>`.
/// The hook also runs for panics that are then caught (an analysis panic becomes a FAILED
/// result and the worker keeps running); such a line is followed by the task's report.
/// The message loses the secrets of every claim in progress ([`task_secrets`]), the configured
/// tokens ([`add_configured_secrets`]), URL credentials and bare tokens (`ghp_...`, `glpat-...`).
pub fn panic_line(message: &str, location: Option<&str>) -> String {
    let message = crate::mask::mask_note(&mask_configured_secrets(&mask_task_secrets(message)));
    match location {
        Some(at) => format!("worker-rs fatal: panic: {message} at {at}"),
        None => format!("worker-rs fatal: panic: {message}"),
    }
}

/// Configured tokens (`GITLAB_TOKEN`, `GITHUB_PAT`, the API key, `CLOUDFLARE_API_TOKEN`), hidden
/// in panic lines whatever their shape. Added once at startup; a poisoned lock is still readable.
static CONFIGURED: Mutex<Vec<String>> = Mutex::new(Vec::new());

/// Values shorter than this (UTF-16 units) are not replaced literally: they would hide ordinary
/// words (same limit as the close flow's token masking).
const CONFIGURED_MIN_UTF16: usize = 8;

/// Registers tokens the panic hook must hide. Short values are ignored.
pub fn add_configured_secrets<S: AsRef<str>>(values: &[S]) {
    let mut known = CONFIGURED.lock().unwrap_or_else(PoisonError::into_inner);
    for v in values {
        let v = v.as_ref();
        if v.encode_utf16().count() >= CONFIGURED_MIN_UTF16 && !known.iter().any(|k| k == v) {
            known.push(v.to_string());
        }
    }
    // longest first, so a token that contains another one is hidden as a whole
    known.sort_by_key(|k| std::cmp::Reverse(k.len()));
}

fn mask_configured_secrets(text: &str) -> String {
    let known: Vec<String> = CONFIGURED
        .lock()
        .unwrap_or_else(PoisonError::into_inner)
        .clone();
    known.iter().fold(text.to_string(), |text, secret| {
        text.replace(secret.as_str(), "***")
    })
}

type Registered = Vec<(u64, Arc<SecretMasker>)>;

/// The secret maskers of the claims being processed now, read by the panic hook. A set rather
/// than one slot: several runners can share a process (tests), and each guard removes only its
/// own entry. Nothing that can panic runs while the lock is held, so the hook cannot deadlock on
/// it and it is never poisoned.
static TASK_SECRETS: Mutex<Registered> = Mutex::new(Vec::new());
static NEXT_GUARD: AtomicU64 = AtomicU64::new(0);

fn registered() -> MutexGuard<'static, Registered> {
    TASK_SECRETS.lock().unwrap_or_else(PoisonError::into_inner)
}

fn mask_task_secrets(text: &str) -> String {
    // copied out so the masking runs without the lock
    let maskers: Vec<Arc<SecretMasker>> = registered().iter().map(|(_, m)| m.clone()).collect();
    maskers
        .iter()
        .fold(text.to_string(), |text, masker| masker.apply(&text))
}

/// While it lives, panic lines mask one claim's secrets; dropping it (also while unwinding)
/// ends that.
#[derive(Debug)]
#[must_use = "the secrets are masked only while the guard lives"]
pub struct TaskSecrets {
    id: u64,
}

/// Masks `masker`'s secrets in panic lines until the returned guard is dropped. The panic hook
/// runs before any catch, so a std panic quoting its input (an `unwrap` on an error carrying a
/// connection string, say) would otherwise log a claim's secret env value.
pub fn task_secrets(masker: SecretMasker) -> TaskSecrets {
    let id = NEXT_GUARD.fetch_add(1, Ordering::Relaxed);
    registered().push((id, Arc::new(masker)));
    TaskSecrets { id }
}

impl Drop for TaskSecrets {
    fn drop(&mut self) {
        registered().retain(|(id, _)| *id != self.id);
    }
}

/// The line the installed hook logs for `info`.
pub fn panic_hook_line(info: &std::panic::PanicHookInfo<'_>) -> String {
    let message = info.payload_as_str().unwrap_or("unknown panic");
    let location = info
        .location()
        .map(|l| format!("{}:{}", l.file(), l.line()));
    panic_line(message, location.as_deref())
}

/// Replaces the default panic output (raw message on stderr) with one masked log line.
pub fn install_panic_hook() {
    std::panic::set_hook(Box::new(|info| error(&panic_hook_line(info))));
}

#[cfg(test)]
mod tests {
    use super::*;
    use time::macros::datetime;

    #[test]
    fn line_has_time_level_and_message() {
        let line = format_line(datetime!(2026-11-28 09:30:00 +09:00), "INFO", "안녕 hello");
        assert_eq!(line, "2026-11-28T09:30:00+09:00 INFO 안녕 hello");
    }

    #[test]
    fn utc_is_written_as_z() {
        let line = format_line(datetime!(2026-11-28 00:00:00 UTC), "WARN", "x");
        assert_eq!(line, "2026-11-28T00:00:00Z WARN x");
    }

    #[test]
    fn panic_line_masks_credentials() {
        let line = panic_line(
            "clone of https://oauth2:panic-secret@h/x.git failed",
            Some("src/repo.rs:10"),
        );
        assert_eq!(
            line,
            "worker-rs fatal: panic: clone of https://***@h/x.git failed at src/repo.rs:10"
        );
        assert_eq!(panic_line("boom", None), "worker-rs fatal: panic: boom");
    }

    fn masker(secret: &str) -> crate::mask::SecretMasker {
        let claim: crate::dto::TaskClaim = serde_json::from_value(serde_json::json!({
            "id": 1, "kind": "DEPLOY",
            "envVars": [{"key": "DB_PASSWORD", "value": secret, "secret": true}]
        }))
        .unwrap();
        crate::mask::SecretMasker::from_claim(&claim)
    }

    // Tests here run in parallel and share the process-wide set: each uses its own secrets.

    #[test]
    fn panic_line_masks_the_secrets_of_a_claim_in_progress() {
        let line = || {
            panic_line(
                "called `Result::unwrap()` on an `Err` value: \"db=fake-secret-log-qzxa\"",
                None,
            )
        };
        let guard = task_secrets(masker("fake-secret-log-qzxa"));
        assert_eq!(
            line(),
            "worker-rs fatal: panic: called `Result::unwrap()` on an `Err` value: \"db=•••\""
        );
        drop(guard);
        assert!(line().contains("db=fake-secret-log-qzxa"), "{}", line());
    }

    #[test]
    fn each_guard_removes_only_its_own_secrets() {
        let text = "fake-secret-one-qzxb fake-secret-two-qzxc";
        let one = task_secrets(masker("fake-secret-one-qzxb"));
        let two = task_secrets(masker("fake-secret-two-qzxc"));
        assert_eq!(panic_line(text, None), "worker-rs fatal: panic: ••• •••");
        drop(one);
        assert_eq!(
            panic_line(text, None),
            "worker-rs fatal: panic: fake-secret-one-qzxb •••"
        );
        drop(two);
        assert_eq!(
            panic_line(text, None),
            format!("worker-rs fatal: panic: {text}")
        );
    }

    #[test]
    fn guard_goes_away_when_its_claim_unwinds() {
        let caught = std::panic::catch_unwind(|| {
            let _secrets = task_secrets(masker("fake-secret-unwind-qzxd"));
            // unwinds like a panic without running the panic hook (no stray output)
            std::panic::resume_unwind(Box::new("boom"));
        });
        assert!(caught.is_err());
        let line = panic_line("fake-secret-unwind-qzxd", None);
        assert!(line.contains("fake-secret-unwind-qzxd"), "{line}");
    }

    #[test]
    fn panic_line_masks_bare_and_configured_tokens() {
        // a bare token of a known shape needs no registration
        let bare = "ghp_FAKEFAKEFAKEFAKEFAKE12345";
        assert_eq!(
            panic_line(&format!("auth failed with {bare}"), None),
            "worker-rs fatal: panic: auth failed with ***"
        );
        // a token of any shape is hidden once configured; short values are not
        add_configured_secrets(&["plain-config-token-qzxe", "short"]);
        assert_eq!(
            panic_line("x plain-config-token-qzxe y short", None),
            "worker-rs fatal: panic: x *** y short"
        );
    }

    #[test]
    fn emit_does_not_panic() {
        info("i");
        warn("w");
        error("e");
    }
}
