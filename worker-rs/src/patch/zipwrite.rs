//! The partial patch zip (Java `PatchZipWriter.write`, `PatchBuilder.verifyFileCount`): `PATCH-INFO.txt`,
//! `DELETED.txt` and `patch/<path>` for every regular file of the patch folder.

use std::fs::{self, File};
use std::io::{self, BufReader, BufWriter, Write};
use std::path::Path;

use zip::write::SimpleFileOptions;
use zip::{CompressionMethod, DateTime, ZipWriter};

use crate::contract::patch_constants;
use crate::patch::info::{PatchInfoDoc, deleted_text, info_text};
use crate::patch::javastr::java_cmp;
use crate::zipread::CentralZip;

fn other(e: zip::result::ZipError) -> io::Error {
    match e {
        zip::result::ZipError::Io(e) => e,
        e => io::Error::other(e.to_string()),
    }
}

/// Every regular file under `dir` (Java `Files.walk` + `isRegularFile`) as a `/`-separated path relative to `root`.
fn collect(root: &Path, dir: &Path, out: &mut Vec<(String, std::path::PathBuf)>) -> io::Result<()> {
    for entry in fs::read_dir(dir)? {
        let path = entry?.path();
        if path.is_dir() {
            collect(root, &path, out)?;
        } else if path.is_file() {
            let rel = path.strip_prefix(root).expect("below the root");
            let name = rel
                .components()
                .map(|c| c.as_os_str().to_string_lossy().into_owned())
                .collect::<Vec<_>>()
                .join("/");
            out.push((name, path));
        }
    }
    Ok(())
}

/// The entry time: the document's creation time as written (its own offset), as a DOS time; out of the DOS range it
/// is the zip crate's default.
fn entry_time(doc: &PatchInfoDoc) -> DateTime {
    let t = doc.created_at;
    u16::try_from(t.year())
        .ok()
        .and_then(|y| {
            DateTime::from_date_and_time(
                y,
                u8::from(t.month()),
                t.day(),
                t.hour(),
                t.minute(),
                t.second(),
            )
            .ok()
        })
        .unwrap_or_default()
}

/// Writes the zip. Entry order is the two texts, then the files by path (UTF-16 order, as Java sorts them).
pub fn write(zip: &Path, patch_dir: &Path, doc: &PatchInfoDoc) -> io::Result<()> {
    let mut files = Vec::new();
    collect(patch_dir, patch_dir, &mut files)?;
    files.sort_by(|a, b| java_cmp(&a.0, &b.0));
    let c = patch_constants();
    let time = entry_time(doc);
    let base = SimpleFileOptions::default()
        .compression_method(CompressionMethod::Deflated)
        .last_modified_time(time);
    let mut w = ZipWriter::new(BufWriter::new(File::create(zip)?));
    for (name, text) in [
        (c.zip_info_entry.clone(), info_text(doc)),
        (
            c.zip_deleted_entry.clone(),
            deleted_text(&doc.delta.deleted),
        ),
    ] {
        w.start_file(name, base).map_err(other)?;
        w.write_all(text.as_bytes())?;
    }
    for (name, path) in files {
        let large = fs::metadata(&path)?.len() >= u64::from(u32::MAX);
        w.start_file(
            format!("{}{name}", c.zip_patch_prefix),
            base.large_file(large),
        )
        .map_err(other)?;
        io::copy(&mut File::open(&path)?, &mut w)?;
    }
    w.finish().map_err(other)?.flush()
}

/// What Java `verifyFileCount` counts: entries that are not directories (name not ending in `/`) and whose name starts
/// with `patch/`, read through the central directory.
pub fn count_patch_files(zip: &Path) -> io::Result<u64> {
    let z = CentralZip::open(BufReader::new(File::open(zip)?))?;
    let prefix = &patch_constants().zip_patch_prefix;
    Ok(z.entries()
        .iter()
        .filter(|e| !e.is_dir && e.name.starts_with(prefix.as_str()))
        .count() as u64)
}
