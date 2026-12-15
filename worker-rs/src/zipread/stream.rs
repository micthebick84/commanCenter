//! `StreamZip`: the local-header reader, a port of JDK 21 `java.util.zip.ZipInputStream` over its
//! `PushbackInputStream(in, 512)` and `InflaterInputStream` (`readLOC`, `read`, `readEnd`, `readFully`, `fill`).

use std::io::{self, Read};

use flate2::{Crc, Decompress};

use super::central::inflate;
use super::{
    DEFLATED, EXTHDR, EXTSIG, FLAG_DATA_DESCRIPTOR, FLAG_ENCRYPTED, JavaClass, LOCHDR, LOCSIG,
    STORED, ZIP64_EXTHDR, ZIP64_EXTID, ZIP64_MAGICVAL, ZipError, read_some, u16_at, u32_at, u64_at,
    utf8,
};

/// Size of Java's pushback buffer and of the inflater's input buffer (`ZipInputStream` passes 512 to both).
const BUF: usize = 512;

/// One entry as `ZipInputStream.getNextEntry` returns it.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct StreamEntry {
    pub name: String,
    pub is_dir: bool,
}

/// What `readLOC` recorded for the entry being read. Sizes and CRC keep Java's `-1` ("unknown") as `u64::MAX`.
struct Current {
    method: u16,
    flag: u16,
    crc: u64,
    csize: u64,
    size: u64,
    /// STORED bytes left (`remaining`, a Java long).
    remaining: i64,
    /// The inflater reached the end of the deflate stream.
    finished: bool,
}

/// A zip read from the front, like `new ZipInputStream(in)`: entries in local-header order, ending at the first
/// thing that is not a local header (bytes before the archive, the central directory, the end of the input).
/// Reading an entry (`Read`) gives its content; at its end the sizes and CRC are checked like Java does. Only a
/// 512-byte look-ahead window and the inflater's 512-byte input are held in memory.
///
/// After an error every later call returns the same error (Java's stream is left mid-entry; the scanner stops).
pub struct StreamZip<R: Read> {
    r: R,
    /// `PushbackInputStream`: unread bytes are `pb[pb_pos..]`.
    pb: [u8; BUF],
    pb_pos: usize,
    /// `InflaterInputStream.buf`: the inflater's input is `ibuf[ipos..ilen]`.
    ibuf: [u8; BUF],
    ilen: usize,
    ipos: usize,
    dec: Decompress,
    crc: Crc,
    entry: Option<Current>,
    failed: Option<ZipError>,
}

impl<R: Read> StreamZip<R> {
    pub fn new(r: R) -> Self {
        StreamZip {
            r,
            pb: [0; BUF],
            pb_pos: BUF,
            ibuf: [0; BUF],
            ilen: 0,
            ipos: 0,
            dec: Decompress::new(false),
            crc: Crc::new(),
            entry: None,
            failed: None,
        }
    }

    /// `getNextEntry`: finishes the current entry (reading it to its end, with its checks), then reads the next
    /// local header. `Ok(None)` when the next bytes are not a local header or fewer than 30 bytes are left.
    pub fn next_entry(&mut self) -> Result<Option<StreamEntry>, ZipError> {
        if let Some(e) = &self.failed {
            return Err(e.clone());
        }
        let result = self.next_entry_inner();
        if let Err(e) = &result {
            self.failed = Some(e.clone());
        }
        result
    }

    /// The reader, with whatever the stream has already taken from it (up to the 512-byte look-ahead and the
    /// inflater's input) gone: it is not given back.
    pub fn into_inner(self) -> R {
        self.r
    }

    fn next_entry_inner(&mut self) -> Result<Option<StreamEntry>, ZipError> {
        if self.entry.is_some() {
            // closeEntry
            let mut tmp = [0u8; BUF];
            while self.read_entry(&mut tmp)? > 0 {}
        }
        self.crc.reset();
        self.dec.reset(false);
        self.ilen = 0;
        self.ipos = 0;
        let Some((cur, name)) = self.read_loc()? else {
            self.entry = None;
            return Ok(None);
        };
        self.entry = Some(cur);
        Ok(Some(StreamEntry {
            is_dir: name.ends_with('/'),
            name,
        }))
    }

    /// `readLOC`.
    fn read_loc(&mut self) -> Result<Option<(Current, String)>, ZipError> {
        let mut hdr = [0u8; LOCHDR];
        match self.read_fully(&mut hdr) {
            Ok(()) => {}
            // Java catches EOFException here, whoever threw it (a nested reader's included).
            Err(e) if e.class == JavaClass::EofException => return Ok(None),
            Err(e) => return Err(e),
        }
        if u32_at(&hdr, 0) != u64::from(LOCSIG) {
            return Ok(None);
        }
        let flag = u16_at(&hdr, 6);
        let mut name = vec![0u8; usize::from(u16_at(&hdr, 26))];
        self.read_fully(&mut name)?;
        let name =
            utf8(&name).map_err(|m| ZipError::new(JavaClass::IllegalArgumentException, m))?;
        if flag & FLAG_ENCRYPTED != 0 {
            return Err(ZipError::zip("encrypted ZIP entry not supported"));
        }
        let method = u16_at(&hdr, 8);
        let mut cur = Current {
            method,
            flag,
            crc: u64::MAX,
            csize: u64::MAX,
            size: u64::MAX,
            remaining: 0,
            finished: false,
        };
        if flag & FLAG_DATA_DESCRIPTOR != 0 {
            if method != DEFLATED {
                return Err(ZipError::zip(
                    "only DEFLATED entries can have EXT descriptor",
                ));
            }
        } else {
            cur.crc = u32_at(&hdr, 14);
            cur.csize = u32_at(&hdr, 18);
            cur.size = u32_at(&hdr, 22);
        }
        let elen = usize::from(u16_at(&hdr, 28));
        if elen > 0 {
            let mut extra = vec![0u8; elen];
            self.read_fully(&mut extra)?;
            if cur.csize == ZIP64_MAGICVAL || cur.size == ZIP64_MAGICVAL {
                loc_zip64_sizes(&extra, &mut cur);
            }
        }
        if method == STORED {
            cur.remaining = cur.size as i64;
        }
        Ok(Some((cur, name)))
    }

    /// `ZipInputStream.read` for the current entry: 0 at its end (after the end checks).
    fn read_entry(&mut self, out: &mut [u8]) -> Result<usize, ZipError> {
        if out.is_empty() {
            return Ok(0);
        }
        let Some(cur) = &self.entry else {
            return Ok(0);
        };
        match cur.method {
            DEFLATED => {
                let n = self.read_inflated(out)?;
                if n == 0 {
                    self.read_end()?;
                    self.entry = None;
                } else {
                    self.crc.update(&out[..n]);
                }
                Ok(n)
            }
            STORED => {
                let remaining = cur.remaining;
                if remaining <= 0 {
                    self.entry = None;
                    return Ok(0);
                }
                let len = (out.len() as u64).min(remaining as u64) as usize;
                let n = self.pb_read(&mut out[..len])?;
                if n == 0 {
                    return Err(ZipError::zip("unexpected EOF"));
                }
                self.crc.update(&out[..n]);
                let cur = self.entry.as_mut().expect("entry checked above");
                cur.remaining -= n as i64;
                if cur.remaining == 0 && cur.crc != u64::from(self.crc.sum()) {
                    return Err(ZipError::zip(format!(
                        "invalid entry CRC (expected 0x{:x} but got 0x{:x})",
                        cur.crc,
                        self.crc.sum()
                    )));
                }
                Ok(n)
            }
            m => Err(ZipError::zip(format!("invalid compression method {m}"))),
        }
    }

    /// `InflaterInputStream.read` over `fill` (512 bytes at a time from the pushback stream).
    fn read_inflated(&mut self, out: &mut [u8]) -> Result<usize, ZipError> {
        loop {
            if self.entry.as_ref().is_none_or(|c| c.finished) {
                return Ok(0);
            }
            let (consumed, produced, end) =
                inflate(&mut self.dec, &self.ibuf[self.ipos..self.ilen], out)?;
            self.ipos += consumed;
            if end && let Some(c) = self.entry.as_mut() {
                c.finished = true;
            }
            if produced > 0 {
                return Ok(produced);
            }
            if end {
                continue;
            }
            if self.ipos < self.ilen {
                if consumed == 0 {
                    return Err(ZipError::zip("invalid deflate data (no progress)"));
                }
                continue;
            }
            // fill
            let n = self.pb_read_window()?;
            if n == 0 {
                return Err(ZipError::eof("Unexpected end of ZLIB input stream"));
            }
            self.ilen = n;
            self.ipos = 0;
        }
    }

    /// `fill`'s `in.read(buf, 0, 512)` into the inflater's buffer.
    fn pb_read_window(&mut self) -> Result<usize, ZipError> {
        let mut window = [0u8; BUF];
        let n = self.pb_read(&mut window)?;
        self.ibuf[..n].copy_from_slice(&window[..n]);
        Ok(n)
    }

    /// `readEnd`: gives back the input the inflater did not use, reads the data descriptor if the entry has one,
    /// then checks size, compressed size and CRC, in Java's order.
    fn read_end(&mut self) -> Result<(), ZipError> {
        let rest = self.ibuf[self.ipos..self.ilen].to_vec();
        self.unread(&rest)?;
        self.ipos = self.ilen;
        let written = self.dec.total_out();
        let read = self.dec.total_in();
        let (flag, mut crc, mut csize, mut size) = {
            let c = self.entry.as_ref().expect("read_end runs for an entry");
            (c.flag, c.crc, c.csize, c.size)
        };
        if flag & FLAG_DATA_DESCRIPTOR != 0 {
            if written > ZIP64_MAGICVAL || read > ZIP64_MAGICVAL {
                let mut dd = [0u8; ZIP64_EXTHDR];
                self.read_fully(&mut dd)?;
                let sig = u32_at(&dd, 0);
                if sig != u64::from(EXTSIG) {
                    // No signature: the four bytes were the CRC, and the last four belong to what follows.
                    crc = sig;
                    csize = u64_at(&dd, 4);
                    size = u64_at(&dd, 12);
                    self.unread(&dd[ZIP64_EXTHDR - 4..])?;
                } else {
                    crc = u32_at(&dd, 4);
                    csize = u64_at(&dd, 8);
                    size = u64_at(&dd, 16);
                }
            } else {
                let mut dd = [0u8; EXTHDR];
                self.read_fully(&mut dd)?;
                let sig = u32_at(&dd, 0);
                if sig != u64::from(EXTSIG) {
                    crc = sig;
                    csize = u32_at(&dd, 4);
                    size = u32_at(&dd, 8);
                    self.unread(&dd[EXTHDR - 4..])?;
                } else {
                    crc = u32_at(&dd, 4);
                    csize = u32_at(&dd, 8);
                    size = u32_at(&dd, 12);
                }
            }
        }
        if size != written {
            return Err(ZipError::zip(format!(
                "invalid entry size (expected {} but got {written} bytes)",
                size as i64
            )));
        }
        if csize != read {
            return Err(ZipError::zip(format!(
                "invalid entry compressed size (expected {} but got {read} bytes)",
                csize as i64
            )));
        }
        let got = u64::from(self.crc.sum());
        if crc != got {
            return Err(ZipError::zip(format!(
                "invalid entry CRC (expected 0x{crc:x} but got 0x{got:x})"
            )));
        }
        Ok(())
    }

    /// `PushbackInputStream.read`: the pushed-back bytes first, then one read of the underlying stream for the rest.
    fn pb_read(&mut self, out: &mut [u8]) -> Result<usize, ZipError> {
        if out.is_empty() {
            return Ok(0);
        }
        let avail = (BUF - self.pb_pos).min(out.len());
        out[..avail].copy_from_slice(&self.pb[self.pb_pos..self.pb_pos + avail]);
        self.pb_pos += avail;
        if avail == out.len() {
            return Ok(avail);
        }
        let n = read_some(&mut self.r, &mut out[avail..]).map_err(ZipError::from)?;
        Ok(avail + n)
    }

    /// `PushbackInputStream.unread`.
    fn unread(&mut self, bytes: &[u8]) -> Result<(), ZipError> {
        if bytes.len() > self.pb_pos {
            return Err(ZipError::new(
                JavaClass::IoException,
                "Push back buffer is full",
            ));
        }
        self.pb_pos -= bytes.len();
        self.pb[self.pb_pos..self.pb_pos + bytes.len()].copy_from_slice(bytes);
        Ok(())
    }

    /// `ZipInputStream.readFully`: `EOFException` when the input ends first.
    fn read_fully(&mut self, buf: &mut [u8]) -> Result<(), ZipError> {
        let mut done = 0;
        while done < buf.len() {
            let n = self.pb_read(&mut buf[done..])?;
            if n == 0 {
                return Err(ZipError::eof("unexpected end of zip stream"));
            }
            done += n;
        }
        Ok(())
    }
}

/// `ZipEntry.setExtra0(extra, true, isLOC=true)`: a zip64 block of at least 16 bytes gives both sizes (the last
/// such block wins); a block running past the extra field ends the walk.
fn loc_zip64_sizes(extra: &[u8], cur: &mut Current) {
    let mut off = 0;
    while off + 4 < extra.len() {
        let tag = u16_at(extra, off);
        let sz = usize::from(u16_at(extra, off + 2));
        off += 4;
        if off + sz > extra.len() {
            break;
        }
        if tag == ZIP64_EXTID && sz >= 16 {
            cur.size = u64_at(extra, off);
            cur.csize = u64_at(extra, off + 8);
        }
        off += sz;
    }
}

/// The current entry's content; 0 at its end. Errors carry a [`ZipError`] (see `From<io::Error> for ZipError`).
impl<R: Read> Read for StreamZip<R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if let Some(e) = &self.failed {
            return Err(e.clone().into());
        }
        match self.read_entry(buf) {
            Ok(n) => Ok(n),
            Err(e) => {
                self.failed = Some(e.clone());
                Err(e.into())
            }
        }
    }
}
