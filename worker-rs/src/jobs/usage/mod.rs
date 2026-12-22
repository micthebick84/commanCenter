//! Claude Code usage collection: one round of Java `ClaudeCodeUsageCollector`, and the pure rules
//! shared with the Java worker.
//!
//! A round walks `{CLAUDE_CONFIG_DIR or ~/.claude}/projects`, reads each `.jsonl` on from its
//! resume mark, merges the lines by event key and sends them in batches. The resume file and the
//! lock file are the Java worker's own, so the keys are the text Java's `Path.toString()` gives.
//! The marks are saved only after every batch was accepted.
//!
//! What a round holds in memory: the file list, one mark per file, one merged event per key
//! (without its `cwd`), and, while reading or sending, the read buffer and one batch of 1,000.
//!
//! Differences from Java: links below `projects` (junctions too) are never entered, while Java
//! walks into a junction; when `projects` itself is a symbolic link, Java's `walkFileTree` does
//! not enter it (no files) and this reads it (a junction there is read by both); a folder that
//! cannot be listed is warned about without its name; ignored Symphony folders are warned about
//! once and only counted; the send warning has the standard reason phrase of the status.

pub mod line;
pub mod paths;
pub mod state;
pub mod tail;

use std::collections::{HashMap, HashSet};
use std::fs::{self, OpenOptions, TryLockError};
use std::io;
use std::path::{Path, PathBuf};
use std::sync::Once;
use std::time::{SystemTime, UNIX_EPOCH};

use time::{OffsetDateTime, UtcOffset};

use crate::api::{ApiClient, ApiError};
use crate::auth_probe::claude_config_dir;
use crate::dto::{UsageBatch, UsageEvent};
use crate::javatime::epoch_decimal;
use crate::jobs::config::UsageConfig;
use crate::patch::javastr::{java_is_blank, java_trim};
use crate::{log, mask};
use line::{ParsedLine, UsageLine};
use paths::Category;
use state::{FileMark, State};

const LOCK_FILE: &str = "claude-usage-collector.lock";
const STATE_FILE: &str = "claude-usage-collector.state.json";
const BATCH_SIZE: usize = 1000;
/// The API's limit on the machine name, in UTF-16 units.
const MACHINE_MAX: usize = 100;

pub struct Collector {
    pub cfg: UsageConfig,
    pub home: PathBuf,
    pub env: HashMap<String, String>,
    pub repos_dir: PathBuf,
    /// Built by the caller for `cfg.api_base_url`.
    pub api: ApiClient,
    /// Empty when the PC's name could not be read.
    pub hostname: String,
}

/// What a round did. Line counts are of the complete lines read this time; `symphony` and
/// `direct` count the lines that went into the events sent, `direct_dropped` those left out
/// because direct use is not collected.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct RoundResult {
    /// Files found that were still there at the end of the round.
    pub files: usize,
    pub new_lines: u64,
    pub symphony: u32,
    pub direct: u32,
    pub direct_dropped: u32,
    pub before_count_from: u32,
    pub unreadable: u32,
    pub budget_hit: bool,
    /// Every batch was accepted and the marks were saved.
    pub sent: bool,
    pub inserted: i64,
    pub updated: i64,
    /// Events the API skipped.
    pub rejected: i64,
}

/// The log line of a round (Java `summary`).
pub fn summary(r: &RoundResult, max_mb: u64) -> String {
    let mut line = format!(
        "Claude 사용량 수집: 파일 {} · 새 줄 {} · Symphony {} · 직접 {} · 직접 제외 {} · \
         시작일 이전 {} · 못 읽은 줄 {} · 새로 {} · 갱신 {} · 거절 {}",
        r.files,
        r.new_lines,
        r.symphony,
        r.direct,
        r.direct_dropped,
        r.before_count_from,
        r.unreadable,
        r.inserted,
        r.updated,
        r.rejected
    );
    if r.budget_hit {
        line.push_str(&format!(
            " · 읽기 상한 {max_mb}MB 도달 — 다음 회차에 이어 읽음"
        ));
    }
    line
}

impl Collector {
    /// One round under the lock: read, send, and save the marks when everything was accepted.
    /// `None` = another worker of this PC holds the lock.
    pub fn run_once(&self) -> Result<Option<RoundResult>, String> {
        let base = self.home.join("netis-maker");
        fs::create_dir_all(&base).map_err(|e| format!("{e}"))?;
        // Never deleted; the lock goes with the handle.
        let lock = OpenOptions::new()
            .create(true)
            .write(true)
            .truncate(false)
            .open(base.join(LOCK_FILE))
            .map_err(|e| format!("{e}"))?;
        match lock.try_lock() {
            Ok(()) => {}
            Err(TryLockError::WouldBlock) => return Ok(None),
            Err(TryLockError::Error(e)) => return Err(format!("{e}")),
        }
        let result = self.collect(&base.join(STATE_FILE));
        let _ = lock.unlock();
        result.map(Some)
    }

    fn collect(&self, state_file: &Path) -> Result<RoundResult, String> {
        let mut state = State::load(state_file);
        let config_dir = claude_config_dir(&self.env, &self.home);
        let projects = java_join(&java_path(&config_dir.to_string_lossy()), "projects");
        // follows a link, as Java `Files.isDirectory` does
        let files = if Path::new(&projects).is_dir() {
            list_jsonl(&projects)
        } else {
            Vec::new()
        };

        let mut round = Round::new(&self.cfg, self.symphony_roots());
        let (marks, present) = read_files(files, &state, self.cfg.max_bytes_per_run, &mut round);

        let Round {
            mut result,
            pending,
            ..
        } = round;
        result.files = present.len();
        result.sent = self.send(&pending, &mut result);
        if result.sent {
            state.files.extend(marks);
            state.files.retain(|key, _| present.contains(key));
            state
                .save_atomically(state_file)
                .map_err(|e| format!("{e}"))?;
        }
        Ok(result)
    }

    /// Sends the events in batches, one even when there are none ("stopped collecting" and
    /// "nothing used" must differ). Stops at the first failure.
    fn send(&self, pending: &[(UsageLine, Category)], result: &mut RoundResult) -> bool {
        let machine = self.machine_name();
        let mut from = 0;
        loop {
            let to = pending.len().min(from + BATCH_SIZE);
            let batch = UsageBatch {
                machine: machine.clone(),
                unreadable_lines: i64::from(result.unreadable),
                events: pending[from..to].iter().map(event).collect(),
            };
            match self.api.post_usage_events(&batch) {
                Ok(reply) => {
                    result.inserted += reply.inserted;
                    result.updated += reply.updated;
                    result.rejected += reply.skipped;
                }
                Err(e) => {
                    log::warn(&format!(
                        "Claude 사용량 보내기 실패 — 위치를 그대로 두고 다음 회차에 다시 보냄: {}",
                        failure_reason(&e)
                    ));
                    return false;
                }
            }
            from = to;
            if from >= pending.len() {
                return true;
            }
        }
    }

    fn symphony_roots(&self) -> Vec<String> {
        static WARNED: Once = Once::new();
        let roots = paths::roots(
            Some(&self.cfg.worktree_root.to_string_lossy()),
            Some(&self.repos_dir.to_string_lossy()),
            &self.home.to_string_lossy(),
            &self.cfg.symphony_roots,
        );
        if !roots.ignored.is_empty() {
            // counted only: the value is a folder path
            WARNED.call_once(|| {
                log::warn(&format!(
                    "Symphony 폴더 설정 무시(홈·파일시스템 루트): {}개",
                    roots.ignored.len()
                ))
            });
        }
        roots.accepted
    }

    /// The setting, else the host name, else `unknown`; at most 100 UTF-16 units.
    fn machine_name(&self) -> String {
        let name = self.cfg.machine.as_deref().unwrap_or(&self.hostname);
        if java_is_blank(name) {
            return "unknown".to_string();
        }
        let mut units = 0;
        java_trim(name)
            .chars()
            .take_while(|c| {
                units += c.len_utf16();
                units <= MACHINE_MAX
            })
            .collect()
    }
}

/// Reads the listed files on from their marks into `round` until the budget is used up: the new
/// marks, and the keys of the files that are still there.
fn read_files(
    files: Vec<(String, PathBuf)>,
    state: &State,
    budget: u64,
    round: &mut Round,
) -> (Vec<(String, FileMark)>, HashSet<String>) {
    let mut marks = Vec::new();
    let mut present = HashSet::new();
    let mut remaining = budget;
    for (key, path) in files {
        present.insert(key.clone());
        if round.result.budget_hit {
            continue; // the other files are not touched this round
        }
        match read_on(&path, state.files.get(&key), remaining, round) {
            Ok(None) => {}
            Ok(Some((start, mark))) => {
                remaining = remaining.saturating_sub(mark.offset - start);
                round.result.budget_hit = remaining == 0;
                marks.push((key, mark));
            }
            // deleted since the walk (Claude Code's cleanup): its old mark goes too
            Err(e) if e.kind() == io::ErrorKind::NotFound => {
                present.remove(&key);
            }
            // skipped this round only; the previous mark stays
            Err(e) => log::warn(&unreadable_warning(&path, &e)),
        }
    }
    (marks, present)
}

/// Reads `path` on from its mark into `round`: the start position and the new mark, or `None`
/// when the file has not changed. Size and time are taken once, before reading. After an error
/// the lines already handed over stay counted and no mark comes back.
fn read_on(
    path: &Path,
    prev: Option<&FileMark>,
    budget: u64,
    round: &mut Round,
) -> io::Result<Option<(u64, FileMark)>> {
    let meta = fs::metadata(path)?;
    let size = meta.len();
    let mtime_millis = millis(meta.modified()?);
    if state::unchanged(prev, size, mtime_millis) {
        return Ok(None);
    }
    let start = state::start_offset(prev, size, mtime_millis);
    let offset = tail::read(path, start, budget, &mut |line| round.accept(line))?;
    Ok(Some((
        start,
        FileMark {
            offset,
            size,
            mtime_millis,
        },
    )))
}

/// Whole milliseconds since the epoch, rounded down (Java `FileTime.toMillis`).
fn millis(at: SystemTime) -> i64 {
    match at.duration_since(UNIX_EPOCH) {
        Ok(after) => after.as_millis() as i64,
        Err(e) => -(e.duration().as_nanos().div_ceil(1_000_000) as i64),
    }
}

/// The lines of one round: a merged event per key in the order first seen, and the counts.
struct Round {
    result: RoundResult,
    pending: Vec<(UsageLine, Category)>,
    by_key: HashMap<String, usize>,
    count_from: OffsetDateTime,
    include_direct: bool,
    roots: Vec<String>,
}

impl Round {
    fn new(cfg: &UsageConfig, roots: Vec<String>) -> Round {
        // midnight in Seoul (+09:00 for every date that can be meant here)
        let seoul = UtcOffset::from_hms(9, 0, 0).expect("a valid offset");
        Round {
            result: RoundResult::default(),
            pending: Vec::new(),
            by_key: HashMap::new(),
            count_from: cfg.count_from.midnight().assume_offset(seoul),
            include_direct: cfg.include_direct,
            roots,
        }
    }

    fn accept(&mut self, raw: &[u8]) {
        self.result.new_lines += 1;
        let mut line = match line::parse(raw) {
            ParsedLine::Skip => return,
            ParsedLine::Unreadable => {
                self.result.unreadable += 1;
                return;
            }
            ParsedLine::Event(line) => line,
        };
        if line.occurred_at < self.count_from {
            self.result.before_count_from += 1;
            return;
        }
        let category = paths::classify(line.cwd.as_deref(), &self.roots);
        line.cwd = None; // not needed any more, never sent
        match category {
            Category::Direct if !self.include_direct => {
                self.result.direct_dropped += 1;
                return;
            }
            Category::Direct => self.result.direct += 1,
            Category::Symphony => self.result.symphony += 1,
        }
        match self.by_key.get(&line.event_key) {
            Some(&at) => self.pending[at].0.max_with(&line),
            None => {
                self.by_key
                    .insert(line.event_key.clone(), self.pending.len());
                self.pending.push((line, category));
            }
        }
    }
}

/// Java `UsageLine.toEvent`.
fn event((line, category): &(UsageLine, Category)) -> UsageEvent {
    UsageEvent {
        event_key: line.event_key.clone(),
        occurred_at: epoch_decimal(line.occurred_at),
        category: category.name().to_string(),
        model: line.model.clone(),
        speed: line.speed.clone(),
        service_tier: line.service_tier.clone(),
        entrypoint: line.entrypoint.clone(),
        session_id: line.session_id.clone(),
        sidechain: line.sidechain,
        input_tokens: line.input,
        output_tokens: line.output,
        cache_write5m_tokens: line.cache_write_5m,
        cache_write1h_tokens: line.cache_write_1h,
        cache_read_tokens: line.cache_read,
    }
}

/// The text Java's `Path.of(raw).toString()` gives. Windows: backslashes, none repeated or
/// trailing (a drive root keeps its one), no `\\?\` prefix. Elsewhere the same with `/`.
/// `.`, `..` and letter case stay as written; the file system is not asked.
fn java_path(raw: &str) -> String {
    let sep = std::path::MAIN_SEPARATOR;
    let mut s = raw.to_string();
    if cfg!(windows) {
        s = s.replace('/', "\\");
        if let Some(rest) = s.strip_prefix(r"\\?\UNC\") {
            s = format!(r"\\{rest}");
        } else if let Some(rest) = s.strip_prefix(r"\\?\") {
            s = rest.to_string();
        }
    }
    let mut out = String::with_capacity(s.len());
    if cfg!(windows) && s.starts_with(r"\\") {
        out.push(sep); // the second one of a UNC name comes with the loop
    }
    let mut after_sep = false;
    for c in s.chars() {
        if c != sep || !after_sep {
            out.push(c);
        }
        after_sep = c == sep;
    }
    while out.len() > 1 && out.ends_with(sep) && !(cfg!(windows) && out.ends_with(":\\")) {
        out.pop();
    }
    out
}

/// `name` under the folder `dir` (a [`java_path`] text).
fn java_join(dir: &str, name: &str) -> String {
    let sep = std::path::MAIN_SEPARATOR;
    // `C:name` is relative to drive C's current folder and takes no separator
    let drive_only = cfg!(windows) && dir.len() == 2 && dir.ends_with(':');
    if dir.is_empty() || dir.ends_with(sep) || drive_only {
        format!("{dir}{name}")
    } else {
        format!("{dir}{sep}{name}")
    }
}

/// Java's order of paths: the whole text, on Windows each UTF-16 unit upper-cased one to one.
fn path_order(key: &str) -> Vec<u16> {
    if !cfg!(windows) {
        // Java compares the bytes on Unix
        return key.bytes().map(u16::from).collect();
    }
    key.encode_utf16()
        .map(|unit| {
            let Some(c) = char::from_u32(u32::from(unit)) else {
                return unit; // half of a pair
            };
            let mut upper = c.to_uppercase();
            match (upper.next(), upper.next()) {
                (Some(u), None) => u16::try_from(u32::from(u)).unwrap_or(unit),
                _ => unit,
            }
        })
        .collect()
}

/// Every `.jsonl` file under `root` as (state key, path), in Java's order. Links are neither
/// entered nor read. A folder that cannot be listed skips only itself.
fn list_jsonl(root: &str) -> Vec<(String, PathBuf)> {
    let mut found = Vec::new();
    let mut folders = vec![(root.to_string(), PathBuf::from(root))];
    while let Some((folder_key, folder)) = folders.pop() {
        let entries = match fs::read_dir(&folder) {
            Ok(entries) => entries,
            Err(e) => {
                warn_walk(&folder, &e);
                continue;
            }
        };
        for entry in entries {
            let (entry, kind) = match entry.and_then(|e| e.file_type().map(|k| (e, k))) {
                Ok(found) => found,
                Err(e) => {
                    warn_walk(&folder, &e);
                    continue;
                }
            };
            let name = entry.file_name();
            let name = name.to_string_lossy();
            // a link (a junction too) is neither a folder nor a file here
            if kind.is_dir() {
                folders.push((java_join(&folder_key, &name), entry.path()));
            } else if kind.is_file() && name.ends_with(".jsonl") {
                found.push((java_join(&folder_key, &name), entry.path()));
            }
        }
    }
    found.sort_by_cached_key(|(key, _)| path_order(key));
    found
}

fn warn_walk(folder: &Path, e: &io::Error) {
    if let Some(warning) = walk_warning(folder, e) {
        log::warn(&warning);
    }
}

/// The warning for a folder that could not be listed, none when it is simply gone. The folder is
/// not named: Claude's project folders are named after working paths.
fn walk_warning(_folder: &Path, e: &io::Error) -> Option<String> {
    (e.kind() != io::ErrorKind::NotFound).then(|| skipped_warning("(폴더)", e))
}

/// Names the file only (a session id), never its folder.
fn unreadable_warning(path: &Path, e: &io::Error) -> String {
    skipped_warning(&path.file_name().unwrap_or_default().to_string_lossy(), e)
}

fn skipped_warning(what: &str, e: &io::Error) -> String {
    format!(
        "Claude 사용량 기록을 읽지 못해 이번 회차에서 건너뜀: {what} ({:?}{})",
        e.kind(),
        e.raw_os_error()
            .map(|n| format!(", os error {n}"))
            .unwrap_or_default()
    )
}

/// Why a batch was not accepted: never the response body, never credentials.
fn failure_reason(e: &ApiError) -> String {
    match e {
        ApiError::Client { status: 404, .. } => "404(구버전 API)".to_string(),
        ApiError::Client { status, .. } | ApiError::Server { status, .. } => {
            let reason = ureq::http::StatusCode::from_u16(*status)
                .ok()
                .and_then(|s| s.canonical_reason())
                .unwrap_or("");
            format!("{status} {reason}").trim_end().to_string()
        }
        ApiError::Transport(message) => mask::mask(message),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn send_failure_says_status_and_reason_only() {
        let client = |status| ApiError::Client {
            status,
            body: "body-marker".to_string(),
        };
        assert_eq!(failure_reason(&client(404)), "404(구버전 API)");
        assert_eq!(failure_reason(&client(400)), "400 Bad Request");
        let server = ApiError::Server {
            status: 500,
            body: "body-marker".to_string(),
        };
        assert_eq!(failure_reason(&server), "500 Internal Server Error");
        let transport =
            ApiError::Transport("no route to http://user:fake-pass@h.test/x".to_string());
        assert_eq!(
            failure_reason(&transport),
            "no route to http://***@h.test/x"
        );
    }

    #[test]
    fn read_warning_names_the_file_only() {
        let path = Path::new("folder-marker").join("a.jsonl");
        let e = io::Error::from(io::ErrorKind::PermissionDenied);
        assert_eq!(
            unreadable_warning(&path, &e),
            "Claude 사용량 기록을 읽지 못해 이번 회차에서 건너뜀: a.jsonl (PermissionDenied)"
        );
    }

    #[test]
    fn a_listed_file_that_is_gone_leaves_the_present_set() {
        let cfg = UsageConfig {
            first_delay: std::time::Duration::ZERO,
            interval: std::time::Duration::ZERO,
            include_direct: true,
            symphony_roots: Vec::new(),
            count_from: time::macros::date!(2026 - 10 - 01),
            machine: None,
            max_bytes_per_run: 1,
            api_base_url: String::new(),
            worktree_root: PathBuf::new(),
        };
        let gone = std::env::temp_dir()
            .join(format!("netis-usage-gone-{}", std::process::id()))
            .join("gone.jsonl");
        let mut state = State::default();
        let mark = FileMark {
            offset: 1,
            size: 1,
            mtime_millis: 1,
        };
        state.files.insert("gone".to_string(), mark);
        let mut round = Round::new(&cfg, Vec::new());
        let (marks, present) =
            read_files(vec![("gone".to_string(), gone)], &state, 100, &mut round);
        assert!(marks.is_empty());
        assert!(present.is_empty());
    }

    #[test]
    fn folder_warning_has_no_folder_name() {
        // a project folder is named after a working path, so its name can carry a customer's
        let folder = Path::new("projects").join("C--work-acme-marker");
        let denied = io::Error::from(io::ErrorKind::PermissionDenied);
        assert_eq!(
            walk_warning(&folder, &denied).as_deref(),
            Some("Claude 사용량 기록을 읽지 못해 이번 회차에서 건너뜀: (폴더) (PermissionDenied)")
        );
        let gone = io::Error::from(io::ErrorKind::NotFound);
        assert_eq!(walk_warning(&folder, &gone), None);
    }

    #[test]
    fn paths_read_as_java_writes_them() {
        // recorded from Java 21 `Path.of(raw).resolve("projects")`
        let cases: &[(&str, &str)] = if cfg!(windows) {
            &[
                ("C:/x/.claude", r"C:\x\.claude\projects"),
                (r"C:\\x\\\y\", r"C:\x\y\projects"),
                ("c:/", r"c:\projects"),
                ("//srv/share/a/", r"\\srv\share\a\projects"),
                (r"\\srv\share", r"\\srv\share\projects"),
                ("/rooted/x/", r"\rooted\x\projects"),
                ("C:rel", r"C:rel\projects"),
                (r"\\?\C:\x", r"C:\x\projects"),
                ("C:/x/./y/..", r"C:\x\.\y\..\projects"),
            ]
        } else {
            &[
                ("/x//y/", "/x/y/projects"),
                ("/", "/projects"),
                ("rel/a", "rel/a/projects"),
            ]
        };
        for (raw, want) in cases {
            assert_eq!(java_join(&java_path(raw), "projects"), *want, "{raw}");
        }
    }
}
