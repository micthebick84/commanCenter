//! Entry hashes of a build artifact (war, jar, or a zip bundle of wars) and extraction of chosen entries — Java
//! `PatchScanner`, step for step.
//!
//! A nested `.jar` is one path: its hash is the SHA-256 of its entry lines (`name\0sha256\n`, ignore globs applied,
//! sorted in Java order, duplicates kept), so entry times, order and compression do not count; a jar with no entry Java
//! can read is hashed by its bytes. Every other entry is hashed by its bytes.
//!
//! The readers are Java's: the artifact through its central directory ([`CentralZip`], `ZipFile`), a war inside a
//! bundle and a nested jar through their local headers ([`StreamZip`], `ZipInputStream`) — the two disagree on odd
//! archives and the contract cases pin Java's choice. Nothing is loaded whole: entries stream through 64 KB buffers,
//! a bundled war and a nested jar are read from the enclosing entry as it streams.

use std::collections::btree_map::Entry;
use std::collections::hash_map::Entry as HashEntry;
use std::collections::{BTreeMap, BTreeSet, HashMap, HashSet};
use std::fmt::{self, Write as _};
use std::fs::{self, File};
use std::io::{self, BufReader, Read};
use std::path::{Component, Path, PathBuf};

use sha2::{Digest, Sha256};

use crate::contract::patch_text;
use crate::patch::diff::PatchTree;
use crate::patch::glob::Ignore;
use crate::patch::javastr::{JavaString, java_cmp};
use crate::zipread::{CentralZip, StreamZip, ZipError};

/// Read buffer of an entry (Java `BUFFER`).
const BUFFER: usize = 64 * 1024;

/// Why a scan or an extraction failed, by what Java threw.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ScanError {
    /// A fixed reason (Java `PatchException`); the text is the failure reason as is.
    Patch(String),
    /// The message of an `IOException` (a damaged archive, a read or write error); the caller prefixes it.
    Io(String),
    /// An exception that is not an `IOException` (`ZipInputStream`'s `IllegalArgumentException` for an entry name
    /// that is not UTF-8), with its simple class name.
    Other {
        class: &'static str,
        message: String,
    },
}

impl From<ZipError> for ScanError {
    fn from(e: ZipError) -> Self {
        if e.is_io() {
            ScanError::Io(e.message)
        } else {
            ScanError::Other {
                class: e.java_class(),
                message: e.message,
            }
        }
    }
}

/// A read through an entry reader carries its [`ZipError`]; any other I/O error is an `IOException`.
impl From<io::Error> for ScanError {
    fn from(e: io::Error) -> Self {
        ZipError::from(e).into()
    }
}

/// For logs and tests only: the message, a non-IO failure as `<simple class>: <message>`. Not a Java text — a failure
/// reason is built from the variants (Java `PatchBuilder.detail` differs).
impl fmt::Display for ScanError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            ScanError::Patch(m) | ScanError::Io(m) => f.write_str(m),
            ScanError::Other { class, message } => write!(f, "{class}: {message}"),
        }
    }
}

impl std::error::Error for ScanError {}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Kind {
    War,
    Jar,
    Bundle,
}

/// What a walk hands each file to: its patch path, its own entry name, and its content (read or not).
type Visitor<'v> = dyn FnMut(&str, &str, &mut dyn Read) -> Result<(), ScanError> + 'v;

type ArtifactZip = CentralZip<BufReader<File>>;

/// Hashes and extracts artifact entries (Java `PatchScanner`).
#[derive(Debug, Clone)]
pub struct Scanner {
    ignore: Ignore,
}

impl Scanner {
    pub fn new(ignore: Ignore) -> Self {
        Scanner { ignore }
    }

    /// Java `scan`: the entry hashes and the shape of `artifact`.
    pub fn scan(&self, artifact: &Path) -> Result<PatchTree, ScanError> {
        let kind = kind_of(artifact)?;
        let mut hashes: BTreeMap<JavaString, String> = BTreeMap::new();
        let mut war_names: BTreeSet<JavaString> = BTreeSet::new();
        self.walk(
            artifact,
            kind,
            &|_| true,
            &mut war_names,
            &mut |path, name, content| {
                let hash = if is_jar(name) {
                    self.jar_hash(content)?
                } else {
                    sha256_of(content)?
                };
                match hashes.entry(JavaString(path.to_string())) {
                    // Keeping one copy would drop the other from the comparison: a change could vanish from the patch.
                    Entry::Occupied(_) => Err(ScanError::Patch(format!(
                        "{}{path}",
                        patch_text("패치 경로가 겹칩니다: ")
                    ))),
                    Entry::Vacant(v) => {
                        v.insert(hash);
                        Ok(())
                    }
                }
            },
        )?;
        check_case_collisions(hashes.keys())?;
        let shape = match kind {
            Kind::War => patch_text("single:war").to_string(),
            Kind::Jar => patch_text("single:jar").to_string(),
            // Java `"bundle:" + List.copyOf(warNames)`: the TreeSet as `[a.war, b.war]`
            Kind::Bundle => format!(
                "{}[{}]",
                patch_text("bundle:"),
                war_names
                    .iter()
                    .map(JavaString::as_str)
                    .collect::<Vec<_>>()
                    .join(", ")
            ),
        };
        Ok(PatchTree { shape, hashes })
    }

    /// Java `extract`: writes the entries at `paths` (patch paths, as `scan` gives them) under `dest`. A nested jar is
    /// copied as it is in the artifact. Every path must be found; the first copy of a path wins.
    pub fn extract(&self, artifact: &Path, paths: &[String], dest: &Path) -> Result<(), ScanError> {
        let kind = kind_of(artifact)?;
        let root = normalize(&std::path::absolute(dest)?);
        let wanted: BTreeSet<JavaString> = paths.iter().map(|p| JavaString(p.clone())).collect();
        for p in &wanted {
            check_name(p.as_str())?;
            // Java's `root.resolve(p)` parses p as a Windows path there and throws before anything is written; Rust
            // would write such a name somewhere else (`a:b` as an alternate data stream, `x ` as `x`).
            if cfg!(windows)
                && let Some(message) = windows_path_problem(p.as_str())
            {
                return Err(ScanError::Other {
                    class: "InvalidPathException",
                    message,
                });
            }
            if !normalize(&root.join(p.as_str())).starts_with(&root) {
                return Err(bad_name(p.as_str()));
            }
        }
        // Java fails a NUL step only when it copies (an IOException); Rust would write to the device and report success.
        // Checked after every path passed the checks above, so it never hides a failure Java throws first.
        if cfg!(windows) {
            for p in &wanted {
                if names_nul_device(&root, p.as_str()) {
                    return Err(ScanError::Io(format!(
                        "{}: NUL 장치 이름이라 파일로 쓸 수 없습니다",
                        p.as_str()
                    )));
                }
            }
        }
        let lookup: HashSet<&str> = wanted.iter().map(JavaString::as_str).collect();
        let mut found: HashSet<String> = HashSet::new();
        let war_wanted = |prefix: &str| {
            let head = format!("{prefix}/");
            wanted.iter().any(|p| p.as_str().starts_with(&head))
        };
        self.walk(
            artifact,
            kind,
            &war_wanted,
            &mut BTreeSet::new(),
            &mut |path, _name, content| {
                if lookup.contains(path) && found.insert(path.to_string()) {
                    let target = normalize(&root.join(path));
                    if let Some(parent) = target.parent() {
                        fs::create_dir_all(parent)?;
                    }
                    copy_to_file(content, &target)?;
                }
                Ok(())
            },
        )?;
        for p in &wanted {
            if !found.contains(p.as_str()) {
                return Err(ScanError::Patch(format!(
                    "{}{}",
                    patch_text("패치 항목을 찾지 못했습니다: "),
                    p.as_str()
                )));
            }
        }
        Ok(())
    }

    // ---- walking ----

    /// Java `walk`: every file entry of the artifact in central directory order, a bundle's wars entry by entry.
    /// `war_wanted` tells, by its prefix, whether a bundled war is read at all.
    fn walk(
        &self,
        artifact: &Path,
        kind: Kind,
        war_wanted: &dyn Fn(&str) -> bool,
        war_names: &mut BTreeSet<JavaString>,
        visitor: &mut Visitor<'_>,
    ) -> Result<(), ScanError> {
        let file = File::open(artifact)?;
        let mut zf = CentralZip::open(BufReader::with_capacity(BUFFER, file))?;
        for i in 0..zf.entries().len() {
            let entry = &zf.entries()[i];
            if entry.is_dir {
                continue;
            }
            let name = entry.name.clone();
            check_name(&name)?;
            if self.ignore.is_ignored(&name) {
                continue;
            }
            if kind == Kind::Bundle && name.to_lowercase().ends_with(".war") {
                self.walk_war(&mut zf, i, &name, war_wanted, war_names, visitor)?;
            } else {
                // like `getInputStream`, nothing is read until the visitor reads
                let mut content = zf.reader(i)?;
                visitor(&name, &name, &mut content)?;
            }
        }
        Ok(())
    }

    /// Java `walkWar`: the entries of a bundled war, as `<war name without .war>/<entry>`.
    fn walk_war(
        &self,
        zf: &mut ArtifactZip,
        i: usize,
        entry_name: &str,
        war_wanted: &dyn Fn(&str) -> bool,
        war_names: &mut BTreeSet<JavaString>,
        visitor: &mut Visitor<'_>,
    ) -> Result<(), ScanError> {
        let war_name = last_segment(entry_name);
        // the name ends in ".war" in any case: four ASCII characters
        let cut = war_name.char_indices().rev().nth(3).map_or(0, |(at, _)| at);
        let prefix = &war_name[..cut];
        if !war_names.insert(JavaString(war_name.to_string())) {
            return Err(ScanError::Patch(format!(
                "{}{war_name}",
                patch_text("묶음 안에 같은 이름의 war가 둘 이상 있습니다: ")
            )));
        }
        if !war_wanted(prefix) {
            return Ok(());
        }
        let mut zin = StreamZip::new(zf.reader(i)?);
        while let Some(inner) = zin.next_entry()? {
            if inner.is_dir {
                continue;
            }
            check_name(&inner.name)?;
            if self.ignore.is_ignored(&inner.name) {
                continue;
            }
            let path = format!("{prefix}/{}", inner.name);
            visitor(&path, &inner.name, &mut zin)?;
        }
        Ok(())
    }

    // ---- hashing ----

    /// Java `jarHash`. A jar may hold the same name twice (xmlbeans-2.6.0.jar does): every copy is a line, so a change
    /// to any of them changes the hash. The stream is read once, so the raw bytes are hashed on the way through, for a
    /// jar `ZipInputStream` reads no entry from (an executable jar with a script in front, not a zip, an empty zip):
    /// without entry lines every version would hash alike and the change would vanish.
    fn jar_hash(&self, content: &mut dyn Read) -> Result<String, ScanError> {
        let mut raw = HashingReader {
            inner: content,
            digest: Sha256::new(),
        };
        let mut lines: Vec<String> = Vec::new();
        let mut seen = 0usize;
        {
            let mut zin = StreamZip::new(&mut raw);
            while let Some(e) = zin.next_entry()? {
                seen += 1;
                if e.is_dir || self.ignore.is_ignored(&e.name) {
                    continue;
                }
                let hash = sha256_of(&mut zin)?;
                lines.push(format!("{}\0{hash}\n", e.name));
            }
        }
        if seen == 0 {
            // what the stream reader looked at is already in the digest; the rest follows
            let mut buf = vec![0u8; BUFFER];
            while read_some(&mut raw, &mut buf)? > 0 {}
            return Ok(hex(&raw.digest.finalize()));
        }
        lines.sort_by(|a, b| java_cmp(a, b));
        let mut md = Sha256::new();
        for line in &lines {
            md.update(line.as_bytes());
        }
        Ok(hex(&md.finalize()))
    }
}

/// Java `DigestInputStream`: hashes every byte read through it.
struct HashingReader<'a> {
    inner: &'a mut dyn Read,
    digest: Sha256,
}

impl Read for HashingReader<'_> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let n = self.inner.read(buf)?;
        self.digest.update(&buf[..n]);
        Ok(n)
    }
}

/// One `read`, retried when interrupted.
fn read_some(r: &mut dyn Read, buf: &mut [u8]) -> Result<usize, ScanError> {
    loop {
        match r.read(buf) {
            Ok(n) => return Ok(n),
            Err(e) if e.kind() == io::ErrorKind::Interrupted => {}
            Err(e) => return Err(e.into()),
        }
    }
}

/// SHA-256 of the rest of `r`, lowercase hex.
fn sha256_of(r: &mut dyn Read) -> Result<String, ScanError> {
    let mut md = Sha256::new();
    let mut buf = vec![0u8; BUFFER];
    loop {
        let n = read_some(r, &mut buf)?;
        if n == 0 {
            return Ok(hex(&md.finalize()));
        }
        md.update(&buf[..n]);
    }
}

/// Java `Files.copy(in, target, REPLACE_EXISTING)`.
fn copy_to_file(r: &mut dyn Read, target: &Path) -> Result<(), ScanError> {
    let mut out = File::create(target)?;
    let mut buf = vec![0u8; BUFFER];
    loop {
        let n = read_some(r, &mut buf)?;
        if n == 0 {
            return Ok(());
        }
        io::Write::write_all(&mut out, &buf[..n])?;
    }
}

fn hex(bytes: &[u8]) -> String {
    let mut s = String::with_capacity(bytes.len() * 2);
    for b in bytes {
        let _ = write!(s, "{b:02x}");
    }
    s
}

/// The patch is unpacked on Windows, where two paths differing only in case are one file.
fn check_case_collisions<'a>(paths: impl Iterator<Item = &'a JavaString>) -> Result<(), ScanError> {
    let mut seen: HashMap<String, &str> = HashMap::new();
    for p in paths {
        match seen.entry(p.as_str().to_lowercase()) {
            HashEntry::Occupied(prev) => {
                return Err(ScanError::Patch(format!(
                    "{}{}{}{}",
                    patch_text("대소문자만 다른 경로가 있습니다: "),
                    prev.get(),
                    patch_text(" / "),
                    p.as_str()
                )));
            }
            HashEntry::Vacant(v) => {
                v.insert(p.as_str());
            }
        }
    }
    Ok(())
}

// ---- names ----

/// Java `kindOf`, by the file name alone (before the file is opened).
fn kind_of(artifact: &Path) -> Result<Kind, ScanError> {
    let file_name = artifact
        .file_name()
        .map(|n| n.to_string_lossy().into_owned())
        .unwrap_or_default();
    let lower = file_name.to_lowercase();
    if lower.ends_with(".tar.gz") || lower.ends_with(".tgz") {
        return Err(ScanError::Patch(
            patch_text("tar.gz 묶음은 부분 패치를 지원하지 않습니다").to_string(),
        ));
    }
    if lower.ends_with(".war") {
        Ok(Kind::War)
    } else if lower.ends_with(".jar") {
        Ok(Kind::Jar)
    } else if lower.ends_with(".zip") {
        Ok(Kind::Bundle)
    } else {
        Err(ScanError::Patch(format!(
            "{}{file_name}",
            patch_text("지원하지 않는 산출물 형식입니다: ")
        )))
    }
}

fn is_jar(name: &str) -> bool {
    name.to_lowercase().ends_with(".jar")
}

/// After the last `/` or `\`.
fn last_segment(name: &str) -> &str {
    name.rfind(['/', '\\']).map_or(name, |at| &name[at + 1..])
}

fn bad_name(name: &str) -> ScanError {
    ScanError::Patch(format!(
        "{}{name}",
        patch_text("압축 항목 경로가 잘못됐습니다: ")
    ))
}

/// Java `checkName`: refuses an empty name, an absolute one (`/…`, `C:…`) and one whose `..` climbs out.
fn check_name(name: &str) -> Result<(), ScanError> {
    let n = name.replace('\\', "/");
    let mut bad = n.is_empty() || n.starts_with('/') || drive_like(&n);
    if !bad {
        let mut depth: i64 = 0;
        for seg in n.split('/') {
            if seg == ".." {
                depth -= 1;
                if depth < 0 {
                    bad = true;
                    break;
                }
            } else if !seg.is_empty() && seg != "." {
                depth += 1;
            }
        }
    }
    if bad { Err(bad_name(name)) } else { Ok(()) }
}

/// Java `n.matches("^[A-Za-z]:.*")`, whose `.` stops at a line terminator: `C:` followed by one is not drive-like.
fn drive_like(n: &str) -> bool {
    let mut chars = n.chars();
    let starts = matches!(
        (chars.next(), chars.next()),
        (Some(c), Some(':')) if c.is_ascii_alphabetic()
    );
    starts && !chars.any(|c| matches!(c, '\n' | '\r' | '\u{85}' | '\u{2028}' | '\u{2029}'))
}

/// Java `WindowsPathParser.parse` as `Path.resolve(String)` runs it on Windows: the `InvalidPathException` message for the
/// first character a Windows path cannot hold (below U+0020 or one of `<>:"|?*`) or the first step ending in a space,
/// scanning left to right; `None` when the parser accepts `p`. `/` and `\` both separate steps. A leading drive (`C:`,
/// `C:/`) is the parser's root and is not scanned. Indexes count UTF-16 units, like Java's.
fn windows_path_problem(p: &str) -> Option<String> {
    let chars: Vec<char> = p.chars().collect();
    let root = match chars.as_slice() {
        [d, ':', '/' | '\\', ..] if d.is_ascii_alphabetic() => 3,
        [d, ':', ..] if d.is_ascii_alphabetic() => 2,
        _ => 0,
    };
    let mut at = 0;
    let mut last = '\0';
    for (i, &c) in chars.iter().enumerate() {
        let here = at;
        at += c.len_utf16();
        if i < root {
            continue;
        }
        if c == '/' || c == '\\' {
            if last == ' ' {
                return Some(format!("Trailing char < > at index {}: {p}", here - 1));
            }
        } else if c < ' ' || "<>:\"|?*".contains(c) {
            return Some(format!("Illegal char <{c}> at index {here}: {p}"));
        } else {
            last = c;
        }
    }
    (last == ' ').then(|| format!("Trailing char < > at index {}: {p}", at - 1))
}

/// Whether `p` under `root`, normalized, has a step Windows opens as the NUL device: `nul` in any case, trailing dots and
/// spaces ignored (`NUL`, `nul.`, `Nul .`). Measured on Windows 11 with JDK 21: only NUL fails in Java; `CON`, `AUX`,
/// `COM1`, `nul.txt` … are written as ordinary files by both Java and Rust.
fn names_nul_device(root: &Path, p: &str) -> bool {
    let target = normalize(&root.join(p));
    let Ok(rel) = target.strip_prefix(root) else {
        return false;
    };
    rel.components().any(|c| match c {
        Component::Normal(step) => step
            .to_string_lossy()
            .trim_end_matches(['.', ' '])
            .eq_ignore_ascii_case("nul"),
        _ => false,
    })
}

/// Java `Path.normalize`: `.` dropped and `..` folded into its parent, without touching the file system. A `..` at the
/// root stays at the root.
fn normalize(p: &Path) -> PathBuf {
    let mut out = PathBuf::new();
    for c in p.components() {
        match c {
            Component::CurDir => {}
            Component::ParentDir => match out.components().next_back() {
                Some(Component::Normal(_)) => {
                    out.pop();
                }
                Some(Component::RootDir | Component::Prefix(_)) => {}
                _ => out.push(".."),
            },
            other => out.push(other.as_os_str()),
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Expected texts are what JDK 21 on Windows printed for `root.resolve(p)` (2026-12-15 probe).
    #[test]
    fn windows_path_problem_follows_the_jdk_parser() {
        let rejected = [
            ("a/b:c", "Illegal char <:> at index 3: a/b:c"),
            ("a/x /y", "Trailing char < > at index 3: a/x /y"),
            ("a/b?c", "Illegal char <?> at index 3: a/b?c"),
            ("a\\b:c", "Illegal char <:> at index 3: a\\b:c"),
            ("a/b\tc", "Illegal char <\t> at index 3: a/b\tc"),
            ("C:\nx", "Illegal char <\n> at index 2: C:\nx"),
            ("a/x  ", "Trailing char < > at index 4: a/x  "),
            ("a//b ", "Trailing char < > at index 4: a//b "),
            ("a/<b>", "Illegal char <<> at index 2: a/<b>"),
            ("a/\"q\"", "Illegal char <\"> at index 2: a/\"q\""),
            ("a/b|c", "Illegal char <|> at index 3: a/b|c"),
            ("a/b*c", "Illegal char <*> at index 3: a/b*c"),
            ("a/nul ", "Trailing char < > at index 5: a/nul "),
            ("a/C:x10", "Illegal char <:> at index 3: a/C:x10"),
            ("a/f11::$DATA", "Illegal char <:> at index 5: a/f11::$DATA"),
            ("a/x12 . . ", "Trailing char < > at index 9: a/x12 . . "),
            // indexes count UTF-16 units: the emoji takes two
            ("😀/b:c", "Illegal char <:> at index 4: 😀/b:c"),
        ];
        for (p, message) in rejected {
            assert_eq!(windows_path_problem(p).as_deref(), Some(message), "{p:?}");
        }
        let accepted = [
            "a\\b",
            "a/b\u{85}c",
            "a/ x",
            "a/x.",
            "a/NUL .txt",
            "a/",
            "C:\u{2028}x",
            "C:/\u{2028}x",
        ];
        for p in accepted {
            assert_eq!(windows_path_problem(p), None, "{p:?}");
        }
    }

    #[test]
    fn nul_device_steps() {
        let root = Path::new("/r");
        for p in [
            "a/NUL", "a/nul.", "a/Nul", "a/NUL .", "a/nul..", "NUL/x", "a/NUL. .",
        ] {
            assert!(names_nul_device(root, p), "{p:?}");
        }
        for p in [
            "a/nul.txt",
            "a/NUL .txt",
            "a/CON",
            "a/COM1",
            "a/AUX",
            "NUL/../x",
            "a/NUL/../y",
            "a/nulx",
        ] {
            assert!(!names_nul_device(root, p), "{p:?}");
        }
    }
}
