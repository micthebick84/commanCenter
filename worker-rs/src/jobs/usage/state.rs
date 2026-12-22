//! The collector's resume marks, a file shared with the Java worker (Java `UsageCollectorState`):
//! `{"version":1,"files":{"<path>":{"offset":…,"size":…,"mtimeMillis":…}}}`.
//! A missing or broken file means an empty state: everything is read again and the API drops the
//! repeats by key.

use std::collections::BTreeMap;
use std::fs;
use std::io::{self, Write};
use std::path::Path;
use std::sync::atomic::{AtomicU64, Ordering};

use serde::{Deserialize, Serialize};
use serde_json::Value;

const VERSION: i64 = 1;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
pub struct FileMark {
    /// Where reading stopped (below `size` when the budget ran out).
    pub offset: u64,
    /// Size seen just before reading.
    pub size: u64,
    /// Modification time seen just before reading.
    #[serde(rename = "mtimeMillis")]
    pub mtime_millis: i64,
}

#[derive(Debug, Clone, Default, PartialEq)]
pub struct State {
    pub files: BTreeMap<String, FileMark>,
}

/// The state in `bytes`; `None` when the file must be refused (Java `fresh`): any other shape or
/// version, or one bad mark. Text after the first JSON value is not looked at.
pub fn parse(bytes: &[u8]) -> Option<State> {
    let bytes = bytes.strip_prefix(b"\xEF\xBB\xBF").unwrap_or(bytes);
    let root = Value::deserialize(&mut serde_json::Deserializer::from_slice(bytes)).ok()?;
    if root.get("version")?.as_i64() != Some(VERSION) {
        return None;
    }
    let mut files = BTreeMap::new();
    for (path, mark) in root.get("files")?.as_object()? {
        let number = |name: &str| mark.get(name)?.as_i64();
        let mark = FileMark {
            offset: u64::try_from(number("offset")?).ok()?,
            size: u64::try_from(number("size")?).ok()?,
            mtime_millis: number("mtimeMillis")?,
        };
        files.insert(path.clone(), mark);
    }
    Some(State { files })
}

impl State {
    pub fn load(file: &Path) -> State {
        if !file.is_file() {
            return State::default();
        }
        fs::read(file)
            .ok()
            .and_then(|bytes| parse(&bytes))
            .unwrap_or_default()
    }

    /// Writes a temp file beside `file` and renames it over, so a half-written state is never
    /// seen.
    pub fn save_atomically(&self, file: &Path) -> io::Result<()> {
        static SEQUENCE: AtomicU64 = AtomicU64::new(0);

        #[derive(Serialize)]
        struct OnDisk<'a> {
            version: i64,
            files: &'a BTreeMap<String, FileMark>,
        }

        let name = file
            .file_name()
            .ok_or_else(|| io::Error::from(io::ErrorKind::InvalidInput))?;
        if let Some(dir) = file.parent().filter(|d| !d.as_os_str().is_empty()) {
            fs::create_dir_all(dir)?;
        }
        let json = serde_json::to_vec(&OnDisk {
            version: VERSION,
            files: &self.files,
        })?;
        let mut temp = name.to_os_string();
        temp.push(format!(
            ".{}-{}.tmp",
            std::process::id(),
            SEQUENCE.fetch_add(1, Ordering::Relaxed)
        ));
        let temp = file.with_file_name(temp);
        let written = fs::File::create(&temp)
            .and_then(|mut out| out.write_all(&json))
            .and_then(|()| fs::rename(&temp, file));
        if written.is_err() {
            let _ = fs::remove_file(&temp);
        }
        written
    }
}

/// Read to the end and not touched since. A file with a piece left without LF is not: that piece
/// is read again every round.
pub fn unchanged(prev: Option<&FileMark>, size: u64, mtime_millis: i64) -> bool {
    prev.is_some_and(|p| p.offset == size && size == p.size && mtime_millis == p.mtime_millis)
}

/// Where to start: 0 without a mark, when the file shrank (below the last size or the last
/// position), or when it has the same size but another time; else the last position.
pub fn start_offset(prev: Option<&FileMark>, size: u64, mtime_millis: i64) -> u64 {
    match prev {
        Some(p)
            if size >= p.size
                && size >= p.offset
                && !(size == p.size && mtime_millis != p.mtime_millis) =>
        {
            p.offset
        }
        _ => 0,
    }
}
