//! `CentralZip`: the central-directory reader, a port of JDK 21 `java.util.zip.ZipFile`
//! (`Source.findEND`, `initCEN`, `checkAndAddEntry`, `checkExtraFields`; `ZipFileInputStream`;
//! `ZipFileInflaterInputStream`). Java's `long` arithmetic is kept as `i64` where Java tests a sign.

use std::io::{self, Read, Seek, SeekFrom};

use flate2::{Decompress, FlushDecompress, Status};

use super::{
    CENHDR, CENSIG, DEFLATED, ENDHDR, ENDSIG, FLAG_ENCRYPTED, JavaClass, LOCHDR, LOCSIG, STORED,
    ZIP64_ENDHDR, ZIP64_ENDSIG, ZIP64_EXTID, ZIP64_LOCHDR, ZIP64_LOCSIG, ZIP64_MAGICCOUNT,
    ZIP64_MAGICVAL, ZipError, read_some, u16_at, u32_at, u64_at, utf8,
};

/// `ZipFile.Source.READBLOCKSZ`: the END record is searched backwards in blocks of this size.
const READBLOCKSZ: i64 = 128;
/// Largest END record with its comment.
const END_MAXLEN: i64 = 0xFFFF + ENDHDR as i64;

/// One central directory entry, in directory order (duplicate names are kept, as `ZipFile.entries()` does).
#[derive(Debug, Clone)]
pub struct CentralEntry {
    pub name: String,
    pub is_dir: bool,
    method: u16,
    /// CENLEN as stored (before zip64), which sizes the inflater buffer like `ZipFile.getInputStream`.
    cen_len: u64,
    /// Compressed size after zip64 resolution (`ZipFileInputStream.rem`).
    rem: i64,
    /// Offset of the local header from the start of the source (`CENOFF` after zip64, plus the prefix length).
    loc: i64,
}

/// A zip read through its central directory, like `new ZipFile(file)`. Bytes before the archive (an
/// executable stub, a script) are allowed. Only the END record and the central directory are read by
/// [`CentralZip::open`]; an entry's data is read when its reader is.
pub struct CentralZip<R: Read + Seek> {
    r: R,
    entries: Vec<CentralEntry>,
}

/// Where the END record says the central directory is (`ZipFile.Source.End`).
struct End {
    cenlen: i64,
    cenoff: i64,
    endpos: i64,
}

impl<R: Read + Seek> CentralZip<R> {
    /// Reads and checks the whole central directory, as `new ZipFile` does: a bad signature, an encrypted entry, a
    /// method other than STORED/DEFLATED, a bad extra field or a name or comment that is not UTF-8 fails here.
    pub fn open(mut r: R) -> Result<Self, ZipError> {
        let ziplen = r.seek(SeekFrom::End(0)).map_err(ZipError::from)?;
        let ziplen = i64::try_from(ziplen).map_err(|_| ZipError::zip("zip file is too large"))?;
        if ziplen <= 0 {
            return Err(ZipError::zip("zip file is empty"));
        }
        let end = find_end(&mut r, ziplen)?;
        let entries = init_cen(&mut r, &end)?;
        Ok(CentralZip { r, entries })
    }

    /// Entries in central directory order.
    pub fn entries(&self) -> &[CentralEntry] {
        &self.entries
    }

    /// The content of entry `i`, like `ZipFile.getInputStream(entry)` for that directory record (Java finds the
    /// record by name but reuses the position of the entry just listed, so duplicate names read their own data).
    /// Nothing is read until the first `read`, which checks the local header. Neither CRC nor sizes are checked; a
    /// STORED entry cut short by the end of the source just ends, a deflated one fails with `EOFException`.
    pub fn reader(&mut self, i: usize) -> Result<impl Read + '_, ZipError> {
        let e = self.entries.get(i).ok_or_else(|| {
            ZipError::new(
                JavaClass::IllegalArgumentException,
                format!("no entry {i} (the archive has {})", self.entries.len()),
            )
        })?;
        let raw = RawEntry {
            r: &mut self.r,
            pos: e.loc.wrapping_neg(),
            rem: e.rem,
            at: None,
        };
        Ok(match e.method {
            STORED => EntryReader::Stored(raw),
            DEFLATED => {
                // ZipFile.getInputStream: "Inflater likes a bit of slack".
                let mut size = e.cen_len + 2;
                if size > 65536 {
                    size = 8192;
                }
                EntryReader::Deflated(Box::new(Inflating {
                    raw,
                    buf: vec![0; size as usize],
                    len: 0,
                    pos: 0,
                    eof: false,
                    finished: false,
                    dec: Decompress::new(false),
                }))
            }
            // checkAndAddEntry admits only these two.
            m => return Err(ZipError::zip(format!("invalid compression method {m}"))),
        })
    }
}

/// `readFullyAt`: `RandomAccessFile.readFully` throws `EOFException` past the end.
fn read_fully_at<R: Read + Seek>(r: &mut R, pos: i64, buf: &mut [u8]) -> Result<(), ZipError> {
    let start = u64::try_from(pos)
        .map_err(|_| ZipError::new(JavaClass::IoException, "negative seek offset"))?;
    r.seek(SeekFrom::Start(start)).map_err(ZipError::from)?;
    let mut done = 0;
    while done < buf.len() {
        let n = read_some(r, &mut buf[done..]).map_err(ZipError::from)?;
        if n == 0 {
            return Err(ZipError::eof(format!(
                "unexpected end of file at {}",
                start + done as u64
            )));
        }
        done += n;
    }
    Ok(())
}

/// `ZipFile.Source.findEND`.
fn find_end<R: Read + Seek>(r: &mut R, ziplen: i64) -> Result<End, ZipError> {
    let mut buf = [0u8; READBLOCKSZ as usize];
    let min_hdr = (ziplen - END_MAXLEN).max(0);
    let step = READBLOCKSZ - ENDHDR as i64;
    let min_pos = min_hdr - step;
    let mut pos = ziplen - READBLOCKSZ;
    while pos >= min_pos {
        let mut off = 0usize;
        if pos < 0 {
            // Pretend there are some NUL bytes before the start of the file.
            off = (-pos) as usize;
            buf[..off].fill(0);
        }
        read_fully_at(r, pos + off as i64, &mut buf[off..])?;
        for i in (0..=buf.len() - ENDHDR).rev() {
            if u32_at(&buf, i) != u64::from(ENDSIG) {
                continue;
            }
            let endbuf = &buf[i..i + ENDHDR];
            let centot = u64::from(u16_at(endbuf, 10));
            let mut end = End {
                cenlen: u32_at(endbuf, 12) as i64,
                cenoff: u32_at(endbuf, 16) as i64,
                endpos: pos + i as i64,
            };
            let comlen = i64::from(u16_at(endbuf, 20));
            if end.endpos + ENDHDR as i64 + comlen != ziplen {
                // The comment length does not reach the end of the file (padding after the archive, or this is
                // not the END record): accept it only if the CEN and first LOC signatures are where it says.
                let cenpos = end.endpos - end.cenlen;
                let locpos = cenpos - end.cenoff;
                if cenpos < 0
                    || locpos < 0
                    || sig_at(r, cenpos)? != CENSIG
                    || sig_at(r, locpos)? != LOCSIG
                {
                    continue;
                }
            }
            if comlen > 0 && end.endpos + ENDHDR as i64 + comlen > ziplen {
                // Java reads the comment with readFully.
                return Err(ZipError::eof("zip comment runs past the end of the file"));
            }
            // A zip64 end record is always permitted; any failure to read one leaves the plain END values.
            if let Some(z64) = zip64_end(r, &end, centot) {
                end = z64;
            }
            return Ok(end);
        }
        pos -= step;
    }
    Err(ZipError::zip("zip END header not found"))
}

fn sig_at<R: Read + Seek>(r: &mut R, pos: i64) -> Result<u32, ZipError> {
    let mut s = [0u8; 4];
    read_fully_at(r, pos, &mut s)?;
    Ok(u32::from_le_bytes(s))
}

/// The zip64 part of `findEND`: `None` when there is no usable zip64 end record (Java catches the IOException).
fn zip64_end<R: Read + Seek>(r: &mut R, end: &End, centot: u64) -> Option<End> {
    if end.endpos < ZIP64_LOCHDR as i64 {
        return None;
    }
    let mut loc64 = [0u8; ZIP64_LOCHDR];
    read_fully_at(r, end.endpos - ZIP64_LOCHDR as i64, &mut loc64).ok()?;
    if u32_at(&loc64, 0) != u64::from(ZIP64_LOCSIG) {
        return None;
    }
    let end64pos = u64_at(&loc64, 8) as i64;
    let mut end64 = [0u8; ZIP64_ENDHDR];
    read_fully_at(r, end64pos, &mut end64).ok()?;
    if u32_at(&end64, 0) != u64::from(ZIP64_ENDSIG) {
        return None;
    }
    let cenlen64 = u64_at(&end64, 40) as i64;
    let cenoff64 = u64_at(&end64, 48) as i64;
    let centot64 = u64_at(&end64, 32);
    // Double-check against the plain END record.
    if cenlen64 != end.cenlen && end.cenlen as u64 != ZIP64_MAGICVAL
        || cenoff64 != end.cenoff && end.cenoff as u64 != ZIP64_MAGICVAL
        || centot64 != centot && centot != ZIP64_MAGICCOUNT
    {
        return None;
    }
    Some(End {
        cenlen: cenlen64,
        cenoff: cenoff64,
        endpos: end64pos,
    })
}

/// `ZipFile.Source.initCEN`: reads the directory and checks every record. The entry count in the END record is
/// not trusted (Java recounts when it is short), so it is not used.
fn init_cen<R: Read + Seek>(r: &mut R, end: &End) -> Result<Vec<CentralEntry>, ZipError> {
    if end.endpos == 0 {
        // Only an END header.
        return Ok(Vec::new());
    }
    if end.cenlen > end.endpos {
        return Err(ZipError::zip(
            "invalid END header (bad central directory size)",
        ));
    }
    // Java's long arithmetic: a negative zip64 size wraps here and fails one of the checks below.
    let cenpos = end.endpos.wrapping_sub(end.cenlen);
    // Position of the first local header, allowing for a stub before the archive.
    let locpos = cenpos.wrapping_sub(end.cenoff);
    if locpos < 0 {
        return Err(ZipError::zip(
            "invalid END header (bad central directory offset)",
        ));
    }
    if end.cenlen < 0 || end.cenlen + ENDHDR as i64 >= i64::from(i32::MAX) {
        // A negative zip64 size makes Java allocate a negative array (NegativeArraySizeException); refuse it here.
        return Err(ZipError::zip(
            "invalid END header (central directory size too large)",
        ));
    }
    let mut cen = vec![0u8; end.cenlen as usize + ENDHDR];
    read_fully_at(r, cenpos, &mut cen)?;

    let limit = cen.len() - ENDHDR;
    let mut entries = Vec::new();
    let mut pos = 0usize;
    while pos + CENHDR <= limit {
        let (entry, next) = check_entry(&cen, pos, locpos)?;
        entries.push(entry);
        pos = next;
    }
    if pos + ENDHDR != cen.len() {
        return Err(ZipError::zip("invalid CEN header (bad header size)"));
    }
    Ok(entries)
}

/// `checkAndAddEntry`, plus what `ZipFileInputStream` reads from the same record. Returns the entry and the position
/// of the next record.
fn check_entry(cen: &[u8], pos: usize, locpos: i64) -> Result<(CentralEntry, usize), ZipError> {
    if u32_at(cen, pos) != u64::from(CENSIG) {
        return Err(ZipError::zip("invalid CEN header (bad signature)"));
    }
    let method = u16_at(cen, pos + 10);
    let flag = u16_at(cen, pos + 8);
    if flag & FLAG_ENCRYPTED != 0 {
        return Err(ZipError::zip("invalid CEN header (encrypted entry)"));
    }
    if method != STORED && method != DEFLATED {
        return Err(ZipError::zip(format!(
            "invalid CEN header (bad compression method: {method})"
        )));
    }
    let entry_pos = pos + CENHDR;
    let nlen = usize::from(u16_at(cen, pos + 28));
    if entry_pos + nlen > cen.len() - ENDHDR {
        return Err(ZipError::zip("invalid CEN header (bad header size)"));
    }
    let elen = usize::from(u16_at(cen, pos + 30));
    let clen = usize::from(u16_at(cen, pos + 32));
    let csize = u32_at(cen, pos + 20);
    let size = u32_at(cen, pos + 24);
    if elen > 0 {
        check_extra_fields(cen, pos, entry_pos + nlen, elen, csize, size)?;
    }
    let bad_name = || ZipError::zip("invalid CEN header (bad entry name or comment)");
    let name = utf8(&cen[entry_pos..entry_pos + nlen]).map_err(|_| bad_name())?;
    if clen > 0 {
        let start = entry_pos + nlen + elen;
        let comment = cen.get(start..start + clen).ok_or_else(bad_name)?;
        utf8(comment).map_err(|_| bad_name())?;
    }

    // ZipFileInputStream: sizes and offset, with zip64 values where the record holds the magic value.
    let mut rem = csize as i64;
    let mut usize_ = size as i64;
    let mut off = u32_at(cen, pos + 42) as i64;
    if rem as u64 == ZIP64_MAGICVAL
        || usize_ as u64 == ZIP64_MAGICVAL
        || off as u64 == ZIP64_MAGICVAL
    {
        check_zip64(cen, entry_pos + nlen, elen, &mut usize_, &mut rem, &mut off);
    }
    let entry = CentralEntry {
        is_dir: name.ends_with('/'),
        name,
        method,
        cen_len: size,
        rem,
        loc: off.wrapping_add(locpos),
    };
    Ok((entry, entry_pos + nlen + clen + elen))
}

/// `checkExtraFields` with `checkZip64ExtraFieldValues`.
fn check_extra_fields(
    cen: &[u8],
    cen_pos: usize,
    start: usize,
    elen: usize,
    csize: u64,
    size: u64,
) -> Result<(), ZipError> {
    let extra_end = start + elen;
    if extra_end > cen.len() {
        return Err(ZipError::zip(
            "Invalid CEN header (extra data field size too long)",
        ));
    }
    let mut cur = start;
    while cur + 4 <= extra_end {
        let tag = u16_at(cen, cur);
        let block = usize::from(u16_at(cen, cur + 2));
        cur += 4;
        if cur + block > extra_end {
            return Err(ZipError::zip(format!(
                "Invalid CEN header (invalid extra data field size for tag: 0x{tag:04x} at {cen_pos})"
            )));
        }
        if tag == ZIP64_EXTID {
            if block == 0 {
                if csize == ZIP64_MAGICVAL || size == ZIP64_MAGICVAL {
                    return Err(ZipError::zip(
                        "Invalid CEN header (invalid zip64 extra data field size)",
                    ));
                }
            } else {
                if !matches!(block, 8 | 16 | 24 | 28) {
                    return Err(ZipError::zip(
                        "Invalid CEN header (invalid zip64 extra data field size)",
                    ));
                }
                if size == ZIP64_MAGICVAL && (u64_at(cen, cur) as i64) < 0 {
                    return Err(ZipError::zip("Invalid zip64 extra block size value"));
                }
                if csize == ZIP64_MAGICVAL && block >= 16 && (u64_at(cen, cur + 8) as i64) < 0 {
                    return Err(ZipError::zip(
                        "Invalid zip64 extra block compressed size value",
                    ));
                }
            }
        }
        cur += block;
    }
    Ok(())
}

/// `ZipFileInputStream.checkZIP64`: takes size, compressed size and offset, in that order, from the zip64 extra
/// block for each one that holds the magic value; a short block leaves the rest as they are.
fn check_zip64(
    cen: &[u8],
    start: usize,
    elen: usize,
    size: &mut i64,
    rem: &mut i64,
    pos: &mut i64,
) {
    let mut off = start;
    let end = start + elen;
    while off + 4 < end {
        let tag = u16_at(cen, off);
        let mut sz = usize::from(u16_at(cen, off + 2));
        off += 4;
        if off + sz > end {
            break;
        }
        if tag == ZIP64_EXTID {
            for field in [&mut *size, &mut *rem, &mut *pos] {
                if *field as u64 != ZIP64_MAGICVAL {
                    continue;
                }
                if sz < 8 || off + 8 > end {
                    break;
                }
                *field = u64_at(cen, off) as i64;
                sz -= 8;
                off += 8;
            }
            break;
        }
        off += sz;
    }
}

/// `ZipFileInputStream`: the raw bytes of one entry.
struct RawEntry<'a, R> {
    r: &'a mut R,
    /// Java's `pos`: zero or negative until the local header has been read (then the data position).
    pos: i64,
    /// Bytes left (`rem`).
    rem: i64,
    /// Where the source is known to stand, to skip a seek when reads follow each other.
    at: Option<i64>,
}

impl<R: Read + Seek> RawEntry<'_, R> {
    /// `initDataOffset`: the local header's name and extra lengths may differ from the directory's.
    fn init(&mut self) -> Result<(), ZipError> {
        if self.pos > 0 {
            return Ok(());
        }
        self.pos = self.pos.wrapping_neg();
        let mut loc = [0u8; LOCHDR];
        read_fully_at(self.r, self.pos, &mut loc)?;
        if u32_at(&loc, 0) != u64::from(LOCSIG) {
            return Err(ZipError::zip("ZipFile invalid LOC header (bad signature)"));
        }
        let skip = LOCHDR as i64 + i64::from(u16_at(&loc, 26)) + i64::from(u16_at(&loc, 28));
        self.pos = self.pos.wrapping_add(skip);
        self.at = None;
        Ok(())
    }

    fn read_raw(&mut self, buf: &mut [u8]) -> Result<usize, ZipError> {
        self.init()?;
        if self.rem == 0 {
            return Ok(0);
        }
        let mut len = buf.len().min(i32::MAX as usize) as i64;
        if len > self.rem {
            // Java narrows the long to an int here.
            len = i64::from(self.rem as i32);
        }
        if len <= 0 {
            // Java returns 0 for a remaining size it cannot narrow; the caller sees it as the end.
            return Ok(0);
        }
        // A negative zip64 size can narrow to more than the buffer holds (Java then throws an unchecked
        // IndexOutOfBoundsException); read what fits instead.
        let len = (len as usize).min(buf.len());
        if self.at != Some(self.pos) {
            let start = u64::try_from(self.pos)
                .map_err(|_| ZipError::new(JavaClass::IoException, "negative seek offset"))?;
            self.r
                .seek(SeekFrom::Start(start))
                .map_err(ZipError::from)?;
        }
        let n = read_some(self.r, &mut buf[..len]).map_err(ZipError::from)?;
        self.pos = self.pos.wrapping_add(n as i64);
        self.rem = self.rem.wrapping_sub(n as i64);
        self.at = Some(self.pos);
        Ok(n)
    }
}

/// `ZipFileInflaterInputStream`: inflates the raw bytes, adding one dummy zero byte after them (raw deflate may need
/// it to finish), and fails with `EOFException` when it needs input after that.
struct Inflating<'a, R> {
    raw: RawEntry<'a, R>,
    buf: Vec<u8>,
    len: usize,
    pos: usize,
    eof: bool,
    finished: bool,
    dec: Decompress,
}

impl<R: Read + Seek> Inflating<'_, R> {
    fn fill(&mut self) -> Result<(), ZipError> {
        if self.eof {
            return Err(ZipError::eof("Unexpected end of ZLIB input stream"));
        }
        let n = self.raw.read_raw(&mut self.buf)?;
        if n == 0 {
            self.buf[0] = 0;
            self.len = 1;
            self.eof = true;
        } else {
            self.len = n;
        }
        self.pos = 0;
        Ok(())
    }

    /// `InflaterInputStream.read`.
    fn read_inflated(&mut self, out: &mut [u8]) -> Result<usize, ZipError> {
        if out.is_empty() {
            return Ok(0);
        }
        loop {
            if self.finished {
                return Ok(0);
            }
            let (consumed, produced, end) =
                inflate(&mut self.dec, &self.buf[self.pos..self.len], out)?;
            self.pos += consumed;
            self.finished = end;
            if produced > 0 {
                return Ok(produced);
            }
            if self.finished {
                continue;
            }
            if self.pos < self.len {
                if consumed == 0 {
                    return Err(ZipError::zip("invalid deflate data (no progress)"));
                }
                continue;
            }
            self.fill()?;
        }
    }
}

/// One `Decompress::decompress` call: (input consumed, output produced, stream ended). Pending output held by the
/// inflater comes out first, so a call with no input is how `hasPendingOutput` is drained.
pub(super) fn inflate(
    dec: &mut Decompress,
    input: &[u8],
    out: &mut [u8],
) -> Result<(usize, usize, bool), ZipError> {
    let (in0, out0) = (dec.total_in(), dec.total_out());
    let status = dec
        .decompress(input, out, FlushDecompress::None)
        .map_err(|e| ZipError::zip(format!("invalid deflate data: {e}")))?;
    let consumed = (dec.total_in() - in0) as usize;
    let produced = (dec.total_out() - out0) as usize;
    Ok((consumed, produced, status == Status::StreamEnd))
}

enum EntryReader<'a, R> {
    Stored(RawEntry<'a, R>),
    Deflated(Box<Inflating<'a, R>>),
}

impl<R: Read + Seek> Read for EntryReader<'_, R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let r = match self {
            EntryReader::Stored(raw) => raw.read_raw(buf),
            EntryReader::Deflated(inf) => inf.read_inflated(buf),
        };
        r.map_err(io::Error::from)
    }
}
