//! Zip reading that behaves like Java's two readers, which disagree on odd archives:
//!
//! - [`CentralZip`] is `java.util.zip.ZipFile`: it trusts the central directory (bytes before the archive are allowed,
//!   names are checked when it opens) and checks neither CRC nor sizes when an entry is read.
//! - [`StreamZip`] is `java.util.zip.ZipInputStream`: it walks local headers from the start, stops at the first thing
//!   that is not one, and checks size, compressed size and CRC at the end of every entry.
//!
//! Both follow OpenJDK 21 (`ZipFile.Source.findEND`/`initCEN`/`checkAndAddEntry`, `ZipFileInputStream`,
//! `ZipFileInflaterInputStream`; `ZipInputStream.readLOC`/`read`/`readEnd`) and are held to
//! `contract/cases/zip-read.json`, which JDK 21 recorded on `contract/patch-fixtures/`. Neither loads an artifact into
//! memory: `CentralZip` keeps the parsed directory and seeks to an entry when it is read, `StreamZip` reads through a
//! 512-byte window like Java's `PushbackInputStream`.
//!
//! Errors carry the simple name of the exception class Java would have thrown ([`ZipError::java_class`]) because the
//! scanner's failure kind depends on it (`IOException` subtypes vs `IllegalArgumentException`); the message is ours,
//! not the JDK's wording.

mod central;
mod stream;

pub use central::{CentralEntry, CentralZip};
pub use stream::{StreamEntry, StreamZip};

use std::fmt;
use std::io;

/// The Java exception a zip read failure corresponds to.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum JavaClass {
    /// `java.util.zip.ZipException` (an `IOException`): malformed archive, CRC or size mismatch, bad method.
    ZipException,
    /// `java.io.EOFException` (an `IOException`): the data ended inside a header, a descriptor or deflate data.
    EofException,
    /// `java.lang.IllegalArgumentException` (not an `IOException`): `ZipInputStream` met an entry name that is not
    /// valid UTF-8.
    IllegalArgumentException,
    /// `java.io.IOException`: the underlying reader failed.
    IoException,
}

impl JavaClass {
    /// The class's simple name, as `getClass().getSimpleName()` gives it.
    pub fn simple_name(self) -> &'static str {
        match self {
            JavaClass::ZipException => "ZipException",
            JavaClass::EofException => "EOFException",
            JavaClass::IllegalArgumentException => "IllegalArgumentException",
            JavaClass::IoException => "IOException",
        }
    }

    /// Whether Java would catch it as an `IOException`.
    pub fn is_io(self) -> bool {
        !matches!(self, JavaClass::IllegalArgumentException)
    }
}

/// A zip read failure: the Java exception class and a message of our own (never the JDK's text).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ZipError {
    pub class: JavaClass,
    pub message: String,
}

impl ZipError {
    pub fn new(class: JavaClass, message: impl Into<String>) -> ZipError {
        ZipError {
            class,
            message: message.into(),
        }
    }

    /// Simple name of the Java exception class, e.g. `ZipException`.
    pub fn java_class(&self) -> &'static str {
        self.class.simple_name()
    }

    /// Whether Java would catch it as an `IOException`.
    pub fn is_io(&self) -> bool {
        self.class.is_io()
    }

    pub(crate) fn zip(message: impl Into<String>) -> ZipError {
        ZipError::new(JavaClass::ZipException, message)
    }

    pub(crate) fn eof(message: impl Into<String>) -> ZipError {
        ZipError::new(JavaClass::EofException, message)
    }
}

/// The message only, like Java's `getMessage()`.
impl fmt::Display for ZipError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.message)
    }
}

impl std::error::Error for ZipError {}

/// Wraps the error so the class survives a trip through `Read` (a stream over an entry of another zip reader).
impl From<ZipError> for io::Error {
    fn from(e: ZipError) -> io::Error {
        let kind = match e.class {
            JavaClass::EofException => io::ErrorKind::UnexpectedEof,
            JavaClass::IoException => io::ErrorKind::Other,
            _ => io::ErrorKind::InvalidData,
        };
        io::Error::new(kind, e)
    }
}

/// Unwraps a [`ZipError`] carried by an `io::Error`; any other error is an `IOException`
/// (`EOFException` when it is an unexpected end of file).
impl From<io::Error> for ZipError {
    fn from(e: io::Error) -> ZipError {
        if let Some(z) = e.get_ref().and_then(|r| r.downcast_ref::<ZipError>()) {
            return z.clone();
        }
        let class = match e.kind() {
            io::ErrorKind::UnexpectedEof => JavaClass::EofException,
            _ => JavaClass::IoException,
        };
        ZipError::new(class, e.to_string())
    }
}

// ---- record layout (java.util.zip.ZipConstants / ZipConstants64) ----

const LOCSIG: u32 = 0x0403_4b50;
const CENSIG: u32 = 0x0201_4b50;
const ENDSIG: u32 = 0x0605_4b50;
const EXTSIG: u32 = 0x0807_4b50;
const ZIP64_ENDSIG: u32 = 0x0606_4b50;
const ZIP64_LOCSIG: u32 = 0x0706_4b50;

const LOCHDR: usize = 30;
const CENHDR: usize = 46;
const ENDHDR: usize = 22;
const EXTHDR: usize = 16;
const ZIP64_EXTHDR: usize = 24;
const ZIP64_LOCHDR: usize = 20;
const ZIP64_ENDHDR: usize = 56;

const ZIP64_MAGICVAL: u64 = 0xFFFF_FFFF;
const ZIP64_MAGICCOUNT: u64 = 0xFFFF;
const ZIP64_EXTID: u16 = 0x0001;

const STORED: u16 = 0;
const DEFLATED: u16 = 8;

const FLAG_ENCRYPTED: u16 = 1;
const FLAG_DATA_DESCRIPTOR: u16 = 8;

fn u16_at(b: &[u8], off: usize) -> u16 {
    u16::from_le_bytes([b[off], b[off + 1]])
}

/// Java `get32`: unsigned 32 bits in a long.
fn u32_at(b: &[u8], off: usize) -> u64 {
    u64::from(u32::from_le_bytes([
        b[off],
        b[off + 1],
        b[off + 2],
        b[off + 3],
    ]))
}

/// Java `get64`: the bits of a signed long (compare with `as i64` where Java tests the sign).
fn u64_at(b: &[u8], off: usize) -> u64 {
    u32_at(b, off) | (u32_at(b, off + 4) << 32)
}

/// Strict UTF-8, like the JDK's `newStringUTF8NoRepl` (the default charset of both readers): surrogates, overlong
/// forms and values past U+10FFFF are rejected. The error text mirrors the JDK's shape but is not compared.
fn utf8(bytes: &[u8]) -> Result<String, String> {
    match std::str::from_utf8(bytes) {
        Ok(s) => Ok(s.to_string()),
        Err(e) => {
            let off = e.valid_up_to();
            let len = e.error_len().unwrap_or(bytes.len() - off);
            Err(format!("malformed input off : {off}, length : {len}"))
        }
    }
}

/// `read` that retries when interrupted, like a blocking Java `InputStream.read`.
fn read_some<R: io::Read + ?Sized>(r: &mut R, buf: &mut [u8]) -> io::Result<usize> {
    loop {
        match r.read(buf) {
            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
            other => return other,
        }
    }
}
