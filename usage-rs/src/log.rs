//! Log lines: `<ISO-8601 Seoul time> <LEVEL> <message>` on stdout (UTF-8), like `worker-rs`.
//! Callers never pass secrets; [`crate::config::Secret`] prints `***` anyway.

use crate::period::{SEOUL, format_instant};
use chrono::{DateTime, FixedOffset, Utc};
use std::io::Write;

pub fn format_line(at: &DateTime<FixedOffset>, level: &str, msg: &str) -> String {
    format!("{} {level} {msg}", format_instant(at))
}

/// The single line a fatal start-up or run error ends with.
pub fn fatal_line(msg: &str) -> String {
    format!("usage-rs fatal: {msg}")
}

fn emit(level: &str, msg: &str) {
    let line = format_line(&Utc::now().with_timezone(&SEOUL), level, msg);
    let stdout = std::io::stdout();
    let mut out = stdout.lock();
    // A closed stdout must never take the service down.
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

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn line_has_seoul_time_level_and_message() {
        let at = DateTime::parse_from_rfc3339("2026-11-28T00:30:00Z").unwrap();
        assert_eq!(
            format_line(&at, "INFO", "안녕 hello"),
            "2026-11-28T09:30:00+09:00 INFO 안녕 hello"
        );
        assert_eq!(fatal_line("db down"), "usage-rs fatal: db down");
    }
}
