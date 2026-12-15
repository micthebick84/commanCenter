//! zipread: `CentralZip` (Java `ZipFile`) and `StreamZip` (Java `ZipInputStream`) against
//! `contract/cases/zip-read.json`, which JDK 21 recorded on the fixtures in `contract/patch-fixtures/` (both generated
//! by the Java side, never edited here). The oracle compares the Java exception class, never the JDK message text.
//!
//! The oracle's `central` side lists names only, so entry content read through `CentralZip::reader` is checked against
//! the stream hashes, against `patch-scan.json`, and against values JDK 21 `ZipFile.getInputStream` returned (jshell).
//! Every fixture is under 1 KB, so a hand-built archive with large deflated entries and data descriptors checks the
//! multi-buffer paths, read through a reader that returns one byte per call as well. The outcomes expected for the
//! hand-built archives (contents, and the exception class of each truncated or damaged one) are what JDK 21
//! `ZipFile`/`ZipInputStream` gave for the same bytes (jshell, 2026-12-15).

use std::fs::File;
use std::io::{self, BufReader, Cursor, Read, Seek, SeekFrom, Write};
use std::path::PathBuf;

use netis_worker_rs::zipread::{CentralZip, StreamZip, ZipError};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};

const FIXTURE_COUNT: usize = 37;

fn fixture(name: &str) -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("contract/patch-fixtures")
        .join(name)
}

fn cases() -> Vec<Value> {
    serde_json::from_str(include_str!("../contract/cases/zip-read.json")).unwrap()
}

fn file_of(case: &Value) -> String {
    case["input"]["file"].as_str().unwrap().to_string()
}

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

fn sha256(bytes: &[u8]) -> String {
    hex(&Sha256::digest(bytes))
}

/// Hashes `r` to its end like the Java harness (`while ((n = in.read(buf)) > 0)`).
fn sha256_of(r: &mut impl Read) -> Result<String, ZipError> {
    let mut md = Sha256::new();
    let mut buf = [0u8; 8192];
    loop {
        let n = r.read(&mut buf).map_err(ZipError::from)?;
        if n == 0 {
            return Ok(hex(&md.finalize()));
        }
        md.update(&buf[..n]);
    }
}

/// The expected value without the JDK message text (`message` is JDK-version wording, never compared).
fn without_message(v: &Value) -> Value {
    let mut v = v.clone();
    v.as_object_mut().unwrap().remove("message");
    v
}

/// What the Java harness recorded for `new ZipFile(f).entries()`.
fn central_view<R: Read + Seek>(r: R) -> Value {
    match CentralZip::open(r) {
        Ok(z) => json!({
            "entries": z.entries().iter().map(|e| json!({"name": e.name, "dir": e.is_dir})).collect::<Vec<_>>()
        }),
        // CentralZip checks the whole central directory in `open`, like JDK 21, so an error never comes with
        // entries seen before it; `entriesBeforeError` in the oracle would therefore fail the comparison loudly.
        Err(e) => json!({"error": e.java_class()}),
    }
}

/// What the Java harness recorded for `new ZipInputStream(f)`: entries in `getNextEntry` order, each hashed to its
/// end; an entry whose read failed stays in the list with `sha256: null`.
fn stream_view<R: Read>(r: R) -> Value {
    let mut z = StreamZip::new(r);
    let mut entries = Vec::new();
    let mut end = "ok".to_string();
    loop {
        match z.next_entry() {
            Ok(Some(e)) => match sha256_of(&mut z) {
                Ok(h) => entries.push(json!({"name": e.name, "dir": e.is_dir, "sha256": h})),
                Err(err) => {
                    entries.push(json!({"name": e.name, "dir": e.is_dir, "sha256": null}));
                    end = format!("error:{}", err.java_class());
                    break;
                }
            },
            Ok(None) => break,
            Err(err) => {
                end = format!("error:{}", err.java_class());
                break;
            }
        }
    }
    json!({"entries": entries, "end": end})
}

fn open_file(name: &str) -> BufReader<File> {
    BufReader::new(File::open(fixture(name)).unwrap())
}

/// A reader that hands out at most one byte per `read`, to cross every buffer boundary.
struct OneByte<R>(R);

impl<R: Read> Read for OneByte<R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let n = buf.len().min(1);
        self.0.read(&mut buf[..n])
    }
}

impl<R: Seek> Seek for OneByte<R> {
    fn seek(&mut self, pos: SeekFrom) -> io::Result<u64> {
        self.0.seek(pos)
    }
}

/// Counts the bytes read through it.
struct Counting<R> {
    inner: R,
    count: u64,
}

impl<R: Read> Read for Counting<R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let n = self.inner.read(buf)?;
        self.count += n as u64;
        Ok(n)
    }
}

impl<R: Seek> Seek for Counting<R> {
    fn seek(&mut self, pos: SeekFrom) -> io::Result<u64> {
        self.inner.seek(pos)
    }
}

#[test]
fn the_oracle_covers_every_fixture() {
    let cases = cases();
    let on_disk = std::fs::read_dir(fixture("")).unwrap().count();
    assert!(on_disk >= FIXTURE_COUNT, "{on_disk} fixtures");
    assert!(
        cases.len() >= on_disk,
        "{} cases for {on_disk} fixtures",
        cases.len()
    );
    for c in &cases {
        assert!(fixture(&file_of(c)).is_file(), "{}", c["name"]);
    }
}

#[test]
fn central_matches_java() {
    let cases = cases();
    assert!(cases.len() >= FIXTURE_COUNT);
    let mut checked = 0;
    let mut mismatches = Vec::new();
    for c in &cases {
        let expected = without_message(&c["expected"]["central"]);
        let actual = central_view(open_file(&file_of(c)));
        if actual != expected {
            mismatches.push(format!(
                "{}\n  expected {expected}\n  actual   {actual}",
                c["name"]
            ));
        }
        checked += 1;
    }
    assert!(
        mismatches.is_empty(),
        "{} mismatches:\n{}",
        mismatches.len(),
        mismatches.join("\n")
    );
    assert!(checked >= FIXTURE_COUNT);
}

fn check_stream(reader: impl Fn(&str) -> Box<dyn Read>) {
    let cases = cases();
    assert!(cases.len() >= FIXTURE_COUNT);
    let mut checked = 0;
    let mut mismatches = Vec::new();
    for c in &cases {
        let expected = without_message(&c["expected"]["stream"]);
        let actual = stream_view(reader(&file_of(c)));
        if actual != expected {
            mismatches.push(format!(
                "{}\n  expected {expected}\n  actual   {actual}",
                c["name"]
            ));
        }
        checked += 1;
    }
    assert!(
        mismatches.is_empty(),
        "{} mismatches:\n{}",
        mismatches.len(),
        mismatches.join("\n")
    );
    assert!(checked >= FIXTURE_COUNT);
}

#[test]
fn stream_matches_java() {
    check_stream(|f| Box::new(open_file(f)));
}

#[test]
fn stream_matches_java_one_byte_at_a_time() {
    check_stream(|f| Box::new(OneByte(File::open(fixture(f)).unwrap())));
}

/// Where the stream read every entry, `CentralZip::reader` must hand out the same bytes for the same entries.
#[test]
fn central_reader_matches_the_stream_hashes() {
    let mut compared = 0;
    for c in &cases() {
        let central = &c["expected"]["central"];
        let stream = &c["expected"]["stream"];
        let (Some(names), Some(streamed)) =
            (central["entries"].as_array(), stream["entries"].as_array())
        else {
            continue;
        };
        let same_names = names.len() == streamed.len()
            && names
                .iter()
                .zip(streamed)
                .all(|(a, b)| a["name"] == b["name"]);
        if stream["end"] != "ok" || !same_names {
            continue;
        }
        let file = file_of(c);
        let mut zips: Vec<CentralZip<Box<dyn ReadSeek>>> = vec![
            CentralZip::open(Box::new(open_file(&file)) as Box<dyn ReadSeek>).unwrap(),
            CentralZip::open(
                Box::new(OneByte(File::open(fixture(&file)).unwrap())) as Box<dyn ReadSeek>
            )
            .unwrap(),
        ];
        for z in &mut zips {
            for (i, e) in streamed.iter().enumerate() {
                let got = sha256_of(&mut z.reader(i).unwrap()).unwrap();
                assert_eq!(got, e["sha256"].as_str().unwrap(), "{file} entry {i}");
                compared += 1;
            }
        }
    }
    // 46 entries in the fixtures today, each read by both readers.
    assert!(compared >= 92, "{compared}");
}

trait ReadSeek: Read + Seek {}
impl<T: Read + Seek> ReadSeek for T {}

/// The stream sees nothing in `outer-prefixed.war` (bytes before the first local header); the central directory finds
/// both entries at their offset plus the prefix — the scanner hashed them in `patch-scan.json`.
#[test]
fn central_reader_reads_past_a_prefix() {
    let scans: Vec<Value> =
        serde_json::from_str(include_str!("../contract/cases/patch-scan.json")).unwrap();
    let scan = scans
        .iter()
        .find(|c| c["name"] == "scan/outer-prefixed.war")
        .unwrap();
    let hashes = scan["expected"]["hashes"].as_object().unwrap();
    let mut z = CentralZip::open(open_file("outer-prefixed.war")).unwrap();
    let names: Vec<String> = z.entries().iter().map(|e| e.name.clone()).collect();
    assert_eq!(names.len(), 2);
    for (i, name) in names.iter().enumerate() {
        let got = sha256_of(&mut z.reader(i).unwrap()).unwrap();
        assert_eq!(&got, hashes[name].as_str().unwrap(), "{name}");
    }
}

/// An entry as JDK 21 read it: name, length, SHA-256 of the content.
type JdkRead = (&'static str, usize, &'static str);

/// What JDK 21 `ZipFile.getInputStream` returned for these fixtures (jshell, 2026-12-15): it checks neither CRC nor
/// sizes, so the bad-CRC and bad-size jars read in full, and the STORED entries flagged with a data descriptor read
/// by their central-directory size.
#[test]
fn central_reader_matches_jdk_zipfile_on_odd_archives() {
    let expected: &[(&str, &[JdkRead])] = &[
        (
            "inner-badcrc.jar",
            &[
                (
                    "p/A.class",
                    30000,
                    "a6a9a0919595ab04bca01cc7a96007f2d0254ac49aaf92ba7a6671ce4e0dfeda",
                ),
                (
                    "p/B.class",
                    1,
                    "3e23e8160039594a33894f6564e1b1348bbd7a0088d42c4acb73eeaed59c009d",
                ),
            ],
        ),
        (
            "inner-badsize.jar",
            &[
                (
                    "p/A.class",
                    30000,
                    "a6a9a0919595ab04bca01cc7a96007f2d0254ac49aaf92ba7a6671ce4e0dfeda",
                ),
                (
                    "p/B.class",
                    1,
                    "3e23e8160039594a33894f6564e1b1348bbd7a0088d42c4acb73eeaed59c009d",
                ),
            ],
        ),
        (
            "inner-stored-dd.jar",
            &[
                (
                    "p/A.class",
                    8,
                    "189dc7c9734b41c930c8cb67afee1dd214e063e9269f3de218316c7fa389c92a",
                ),
                (
                    "p/B.class",
                    8,
                    "c693a3294e97672118864195045288792031687d40511b335ca54f11e2ea45bb",
                ),
            ],
        ),
        (
            "inner-prefixed.jar",
            &[
                (
                    "p/A.class",
                    7,
                    "52b79f6b1601d3e3b78a2a6fb53bbce9dc7184f2a57a8cef703fb98507fbc016",
                ),
                (
                    "p/B.class",
                    7,
                    "68f963b5551ac62f436dd455fc4998c1e87a2c5980d0417faa647c9d8d5cae4a",
                ),
                (
                    "META-INF/MANIFEST.MF",
                    22,
                    "51b6d211a461039ad64b8b09eabb809673e8affd06b605f5efefa6b5ebe2f742",
                ),
            ],
        ),
    ];
    for (file, entries) in expected {
        let mut z = CentralZip::open(open_file(file)).unwrap();
        assert_eq!(z.entries().len(), entries.len(), "{file}");
        for (i, (name, len, hash)) in entries.iter().enumerate() {
            assert_eq!(z.entries()[i].name, *name, "{file}");
            let mut bytes = Vec::new();
            z.reader(i).unwrap().read_to_end(&mut bytes).unwrap();
            assert_eq!(
                (bytes.len(), sha256(&bytes)),
                (*len, hash.to_string()),
                "{file} {name}"
            );
        }
    }
}

/// The scanner reads a jar inside a war as `ZipInputStream(zipFile.getInputStream(jar))`: streaming the jar entry of
/// each `nested-*.war` must give what the oracle recorded for the same jar on its own (`inner-*.jar`).
#[test]
fn stream_over_a_central_entry_matches_the_jar_on_its_own() {
    let cases = cases();
    let stream_of = |file: &str| {
        let c = cases.iter().find(|c| file_of(c) == file).unwrap();
        without_message(&c["expected"]["stream"])
    };
    let pairs = [
        "badcrc",
        "badsize",
        "dd",
        "dup",
        "empty",
        "prefixed",
        "stored-dd",
    ];
    for p in pairs {
        let war = format!("nested-{p}.war");
        let jar = format!("inner-{p}.jar");
        let mut z = CentralZip::open(open_file(&war)).unwrap();
        let i = z
            .entries()
            .iter()
            .position(|e| e.name.ends_with(".jar"))
            .unwrap();
        let mut bytes = Vec::new();
        z.reader(i).unwrap().read_to_end(&mut bytes).unwrap();
        assert_eq!(
            bytes,
            std::fs::read(fixture(&jar)).unwrap(),
            "{war} holds {jar}"
        );
        assert_eq!(stream_view(z.reader(i).unwrap()), stream_of(&jar), "{war}");
    }
}

/// The scanner hashes the raw bytes of a jar the stream finds no entry in: whatever `StreamZip` pulled from its reader
/// has passed through it, and `into_inner` hands back the reader to finish the rest.
#[test]
fn into_inner_hands_back_the_reader_after_a_non_zip() {
    for file in [
        "inner-prefixed.jar",
        "inner-empty.jar",
        "notzip.jar",
        "x.txt",
        "x.tar.gz",
        "outer-prefixed.war",
    ] {
        let bytes = std::fs::read(fixture(file)).unwrap();
        let mut z = StreamZip::new(Counting {
            inner: Cursor::new(bytes.clone()),
            count: 0,
        });
        assert!(z.next_entry().unwrap().is_none(), "{file}");
        let mut inner = z.into_inner();
        let mut rest = Vec::new();
        inner.read_to_end(&mut rest).unwrap();
        assert_eq!(inner.count, bytes.len() as u64, "{file}");
        assert!(bytes.ends_with(&rest), "{file}");
    }
}

#[test]
fn errors_carry_the_java_class() {
    let e = central_err(b"PK\x03\x04 not a zip at all");
    assert_eq!((e.java_class(), e.is_io()), ("ZipException", true));
    assert_eq!(central_err(b"").java_class(), "ZipException");

    let mut z = StreamZip::new(File::open(fixture("name-euckr.war")).unwrap());
    let first = z.next_entry().unwrap().unwrap();
    sha256_of(&mut z).unwrap();
    assert!(!first.is_dir);
    let e = z.next_entry().unwrap_err();
    assert_eq!(
        (e.java_class(), e.is_io()),
        ("IllegalArgumentException", false)
    );

    // The class survives the trip through `io::Error`, as nested readers need.
    let back = ZipError::from(io::Error::from(e.clone()));
    assert_eq!(back, e);
    let plain = ZipError::from(io::Error::other("disk on fire"));
    assert_eq!((plain.java_class(), plain.is_io()), ("IOException", true));
    let eof = ZipError::from(io::Error::from(io::ErrorKind::UnexpectedEof));
    assert_eq!((eof.java_class(), eof.is_io()), ("EOFException", true));
}

fn central_err(bytes: &[u8]) -> ZipError {
    match CentralZip::open(Cursor::new(bytes.to_vec())) {
        Ok(_) => panic!("opened"),
        Err(e) => e,
    }
}

// ---- hand-built archives: large entries, data descriptors, truncation ----

#[derive(Clone, Copy, PartialEq)]
enum Dd {
    No,
    WithSignature,
    WithoutSignature,
}

struct Item {
    name: String,
    data: Vec<u8>,
    deflate: bool,
    dd: Dd,
}

struct Built {
    bytes: Vec<u8>,
    /// Offset of each entry's compressed data and its length.
    data_at: Vec<(usize, usize)>,
    /// Offset of each entry's central directory header.
    cen_at: Vec<usize>,
}

fn crc32(data: &[u8]) -> u32 {
    let mut c = flate2::Crc::new();
    c.update(data);
    c.sum()
}

fn deflate_raw(data: &[u8]) -> Vec<u8> {
    let mut e = flate2::write::DeflateEncoder::new(Vec::new(), flate2::Compression::default());
    e.write_all(data).unwrap();
    e.finish().unwrap()
}

fn build(prefix: &[u8], items: &[Item]) -> Built {
    let mut out = prefix.to_vec();
    let base = out.len();
    let mut cen = Vec::new();
    let mut data_at = Vec::new();
    let mut cen_at = Vec::new();
    for it in items {
        let comp = if it.deflate {
            deflate_raw(&it.data)
        } else {
            it.data.clone()
        };
        let crc = crc32(&it.data);
        let flags: u16 = 0x800 | if it.dd == Dd::No { 0 } else { 8 };
        let method: u16 = if it.deflate { 8 } else { 0 };
        let loc_off = (out.len() - base) as u32;
        let (lcrc, lcsize, lsize) = if it.dd == Dd::No {
            (crc, comp.len() as u32, it.data.len() as u32)
        } else {
            (0, 0, 0)
        };
        out.extend(0x0403_4b50u32.to_le_bytes());
        out.extend(20u16.to_le_bytes());
        out.extend(flags.to_le_bytes());
        out.extend(method.to_le_bytes());
        out.extend(0u16.to_le_bytes());
        out.extend(0x5821u16.to_le_bytes());
        out.extend(lcrc.to_le_bytes());
        out.extend(lcsize.to_le_bytes());
        out.extend(lsize.to_le_bytes());
        out.extend((it.name.len() as u16).to_le_bytes());
        out.extend(0u16.to_le_bytes());
        out.extend(it.name.as_bytes());
        data_at.push((out.len(), comp.len()));
        out.extend(&comp);
        if it.dd == Dd::WithSignature {
            out.extend(0x0807_4b50u32.to_le_bytes());
        }
        if it.dd != Dd::No {
            out.extend(crc.to_le_bytes());
            out.extend((comp.len() as u32).to_le_bytes());
            out.extend((it.data.len() as u32).to_le_bytes());
        }
        cen_at.push(cen.len());
        cen.extend(0x0201_4b50u32.to_le_bytes());
        cen.extend(20u16.to_le_bytes());
        cen.extend(20u16.to_le_bytes());
        cen.extend(flags.to_le_bytes());
        cen.extend(method.to_le_bytes());
        cen.extend(0u16.to_le_bytes());
        cen.extend(0x5821u16.to_le_bytes());
        cen.extend(crc.to_le_bytes());
        cen.extend((comp.len() as u32).to_le_bytes());
        cen.extend((it.data.len() as u32).to_le_bytes());
        cen.extend((it.name.len() as u16).to_le_bytes());
        cen.extend([0u8; 12]);
        cen.extend(loc_off.to_le_bytes());
        cen.extend(it.name.as_bytes());
    }
    let cen_off = out.len() - base;
    let cen_pos = out.len();
    for c in &mut cen_at {
        *c += cen_pos;
    }
    out.extend(&cen);
    out.extend(0x0605_4b50u32.to_le_bytes());
    out.extend([0u8; 4]);
    out.extend((items.len() as u16).to_le_bytes());
    out.extend((items.len() as u16).to_le_bytes());
    out.extend((cen.len() as u32).to_le_bytes());
    out.extend((cen_off as u32).to_le_bytes());
    out.extend(0u16.to_le_bytes());
    Built {
        bytes: out,
        data_at,
        cen_at,
    }
}

/// Bytes that deflate poorly (a linear congruential sequence) so the compressed data spans many 512-byte fills.
fn noise(len: usize, seed: u32) -> Vec<u8> {
    let mut x = seed;
    (0..len)
        .map(|_| {
            x = x.wrapping_mul(1_103_515_245).wrapping_add(12_345);
            (x >> 16) as u8
        })
        .collect()
}

fn text(len: usize) -> Vec<u8> {
    let line = "<entry id=\"%\">한글 텍스트 and some repeated markup</entry>\n".as_bytes();
    line.iter().copied().cycle().take(len).collect()
}

fn big_items() -> Vec<Item> {
    vec![
        Item {
            name: "a/noise-dd.bin".into(),
            data: noise(300_000, 7),
            deflate: true,
            dd: Dd::WithSignature,
        },
        Item {
            name: "a/text-dd-nosig.txt".into(),
            data: text(400_000),
            deflate: true,
            dd: Dd::WithoutSignature,
        },
        Item {
            name: "a/".into(),
            data: Vec::new(),
            deflate: false,
            dd: Dd::No,
        },
        Item {
            name: "a/stored.bin".into(),
            data: noise(150_000, 11),
            deflate: false,
            dd: Dd::No,
        },
        Item {
            name: "a/한글.txt".into(),
            data: text(5_000),
            deflate: true,
            dd: Dd::No,
        },
        Item {
            name: "a/empty-dd.txt".into(),
            data: Vec::new(),
            deflate: true,
            dd: Dd::WithoutSignature,
        },
        Item {
            name: "a/last.bin".into(),
            data: noise(70_000, 3),
            deflate: true,
            dd: Dd::WithSignature,
        },
    ]
}

#[test]
fn large_entries_with_data_descriptors_read_the_same_in_every_mode() {
    let items = big_items();
    let built = build(b"", &items);
    // The `zip` crate agrees the hand-built archive is what it claims to be.
    let mut reference = zip::ZipArchive::new(Cursor::new(built.bytes.clone())).unwrap();
    for (i, it) in items.iter().enumerate() {
        let mut got = Vec::new();
        reference
            .by_index(i)
            .unwrap()
            .read_to_end(&mut got)
            .unwrap();
        assert!(got == it.data, "zip crate, {}", it.name);
    }
    let want: Vec<Value> = items
        .iter()
        .map(|it| json!({"name": it.name, "dir": it.name.ends_with('/'), "sha256": sha256(&it.data)}))
        .collect();
    let want = json!({"entries": want, "end": "ok"});
    assert_eq!(stream_view(Cursor::new(built.bytes.clone())), want);
    assert_eq!(stream_view(OneByte(Cursor::new(built.bytes.clone()))), want);

    for prefix in [&b""[..], b"#!/bin/sh\nexec java -jar \"$0\"\n"] {
        let built = build(prefix, &items);
        for one_byte in [false, true] {
            let r: Box<dyn ReadSeek> = if one_byte {
                Box::new(OneByte(Cursor::new(built.bytes.clone())))
            } else {
                Box::new(Cursor::new(built.bytes.clone()))
            };
            let mut z = CentralZip::open(r).unwrap();
            assert_eq!(z.entries().len(), items.len());
            for (i, it) in items.iter().enumerate() {
                assert_eq!(
                    (z.entries()[i].name.as_str(), z.entries()[i].is_dir),
                    (it.name.as_str(), it.name.ends_with('/'))
                );
                let mut got = Vec::new();
                z.reader(i).unwrap().read_to_end(&mut got).unwrap();
                assert!(
                    got == it.data,
                    "central, prefix {}, one byte {one_byte}, {}",
                    prefix.len(),
                    it.name
                );
            }
        }
    }
}

/// Neither reader loads the artifact: `open` reads the END record and the central directory, `next_entry` one local
/// header, and an entry's bytes are read only as the caller reads them.
#[test]
fn headers_are_read_without_the_contents() {
    let items = vec![Item {
        name: "big.bin".into(),
        data: noise(2 << 20, 5),
        deflate: false,
        dd: Dd::No,
    }];
    let built = build(b"", &items);

    let mut counting = Counting {
        inner: Cursor::new(built.bytes.clone()),
        count: 0,
    };
    let mut z = CentralZip::open(&mut counting).unwrap();
    assert_eq!(z.entries().len(), 1);
    z.reader(0).unwrap().read_exact(&mut [0u8; 100]).unwrap();
    drop(z);
    assert!(
        counting.count < 4096,
        "open and a 100-byte read took {} bytes",
        counting.count
    );

    let mut s = StreamZip::new(Counting {
        inner: Cursor::new(built.bytes),
        count: 0,
    });
    assert_eq!(s.next_entry().unwrap().unwrap().name, "big.bin");
    let count = s.into_inner().count;
    assert!(count < 4096, "next_entry took {count} bytes");
}

#[test]
fn truncated_streams_fail_like_java() {
    let items = vec![
        Item {
            name: "s.bin".into(),
            data: noise(20_000, 1),
            deflate: false,
            dd: Dd::No,
        },
        Item {
            name: "d.bin".into(),
            data: noise(20_000, 2),
            deflate: true,
            dd: Dd::WithSignature,
        },
    ];
    let built = build(b"", &items);
    let class_at = |cut: usize| {
        let v = stream_view(Cursor::new(built.bytes[..cut].to_vec()));
        (
            v["entries"].as_array().unwrap().len(),
            v["end"].as_str().unwrap().to_string(),
        )
    };
    // Inside STORED data: ZipInputStream throws ZipException("unexpected EOF").
    let (s_at, s_len) = built.data_at[0];
    assert_eq!(class_at(s_at + s_len / 2), (1, "error:ZipException".into()));
    // Inside deflated data: InflaterInputStream.fill throws EOFException.
    let (d_at, d_len) = built.data_at[1];
    assert_eq!(class_at(d_at + d_len / 2), (2, "error:EOFException".into()));
    // Inside the data descriptor: readFully throws EOFException.
    assert_eq!(class_at(d_at + d_len + 6), (2, "error:EOFException".into()));
    // Inside the second local header's name: readFully throws EOFException from getNextEntry.
    assert_eq!(class_at(d_at - 2), (1, "error:EOFException".into()));
    // Inside the second fixed local header: a short header is the end of the stream, not an error.
    assert_eq!(class_at(s_at + s_len + 10), (1, "ok".into()));
}

#[test]
fn central_reads_fail_like_java() {
    let items = vec![Item {
        name: "d.bin".into(),
        data: noise(20_000, 2),
        deflate: true,
        dd: Dd::No,
    }];
    let built = build(b"", &items);

    // A central size shorter than the deflated data: ZipFile feeds one dummy byte, then EOFException.
    let mut short = built.bytes.clone();
    let at = built.cen_at[0] + 20;
    short[at..at + 4].copy_from_slice(&((built.data_at[0].1 / 2) as u32).to_le_bytes());
    let mut z = CentralZip::open(Cursor::new(short)).unwrap();
    let e = sha256_of(&mut z.reader(0).unwrap()).unwrap_err();
    assert_eq!(e.java_class(), "EOFException");

    // Corrupt deflate data: the inflater's DataFormatException becomes ZipException.
    let mut corrupt = built.bytes.clone();
    corrupt[built.data_at[0].0] = 0xFF;
    let mut z = CentralZip::open(Cursor::new(corrupt)).unwrap();
    let e = sha256_of(&mut z.reader(0).unwrap()).unwrap_err();
    assert_eq!(e.java_class(), "ZipException");

    // A central offset that does not point at a local header: checked on the first read, not at open.
    let mut moved = built.bytes.clone();
    let at = built.cen_at[0] + 42;
    moved[at..at + 4].copy_from_slice(&4u32.to_le_bytes());
    let mut z = CentralZip::open(Cursor::new(moved)).unwrap();
    let mut r = z.reader(0).unwrap();
    assert_eq!(
        ZipError::from(r.read(&mut [0u8; 16]).unwrap_err()).java_class(),
        "ZipException"
    );

    // An unsupported method in the central directory fails `new ZipFile`.
    let mut method = built.bytes.clone();
    let at = built.cen_at[0] + 10;
    method[at..at + 2].copy_from_slice(&12u16.to_le_bytes());
    assert_eq!(central_err(&method).java_class(), "ZipException");

    // An END comment length past the end of the file, on an otherwise valid archive: readFully throws EOFException.
    let mut comment = built.bytes.clone();
    let n = comment.len();
    comment[n - 2..].copy_from_slice(&10u16.to_le_bytes());
    assert_eq!(central_err(&comment).java_class(), "EOFException");
}

// ---- crafted zip64 values: no panic, Java's long arithmetic ----

/// One STORED entry whose central record says "compressed size in the zip64 block" and puts a negative long there
/// (the extra-field check only looks at the compressed size when the block is 16 bytes or more).
fn negative_zip64_csize(data: &[u8]) -> Vec<u8> {
    let name = b"n.bin";
    let mut out = Vec::new();
    out.extend(0x0403_4b50u32.to_le_bytes());
    out.extend([45, 0, 0, 8, 0, 0, 0, 0, 0, 0]); // version, flags (UTF-8), STORED, time, date
    out.extend(crc32(data).to_le_bytes());
    out.extend((data.len() as u32).to_le_bytes());
    out.extend((data.len() as u32).to_le_bytes());
    out.extend((name.len() as u16).to_le_bytes());
    out.extend(0u16.to_le_bytes());
    out.extend(name);
    out.extend(data);
    let cen_off = out.len();
    out.extend(0x0201_4b50u32.to_le_bytes());
    out.extend([45, 0, 45, 0, 0, 8, 0, 0, 0, 0, 0, 0]); // made by, needed, flags, STORED, time, date
    out.extend(crc32(data).to_le_bytes());
    out.extend(u32::MAX.to_le_bytes()); // compressed size: see the zip64 block
    out.extend((data.len() as u32).to_le_bytes());
    out.extend((name.len() as u16).to_le_bytes());
    out.extend(12u16.to_le_bytes()); // extra length
    out.extend([0u8; 10]); // comment length, disk, internal and external attributes
    out.extend(0u32.to_le_bytes()); // local header offset
    out.extend(name);
    out.extend(1u16.to_le_bytes());
    out.extend(8u16.to_le_bytes());
    out.extend(0x8000_0000_0000_0010u64.to_le_bytes());
    let cen_len = out.len() - cen_off;
    out.extend(0x0605_4b50u32.to_le_bytes());
    out.extend([0, 0, 0, 0, 1, 0, 1, 0]);
    out.extend((cen_len as u32).to_le_bytes());
    out.extend((cen_off as u32).to_le_bytes());
    out.extend(0u16.to_le_bytes());
    out
}

/// A zip64 END record whose central directory size is `i64::MIN` (the plain END record holds the magic values, so
/// the double-check passes).
fn negative_zip64_cen_size() -> Vec<u8> {
    let mut out = b"junk".to_vec();
    out.extend(0x0606_4b50u32.to_le_bytes());
    out.extend(44u64.to_le_bytes());
    out.extend([45, 0, 45, 0, 0, 0, 0, 0, 0, 0, 0, 0]); // made by, needed, disk, disk with the directory
    out.extend(0u64.to_le_bytes()); // entries on this disk
    out.extend(0u64.to_le_bytes()); // entries
    out.extend(0x8000_0000_0000_0000u64.to_le_bytes()); // directory size
    out.extend(0u64.to_le_bytes()); // directory offset
    out.extend(0x0706_4b50u32.to_le_bytes());
    out.extend(0u32.to_le_bytes());
    out.extend(4u64.to_le_bytes()); // where the zip64 END record is
    out.extend(1u32.to_le_bytes());
    out.extend(0x0605_4b50u32.to_le_bytes());
    out.extend([0, 0, 0, 0, 0xFF, 0xFF, 0xFF, 0xFF]);
    out.extend(u32::MAX.to_le_bytes());
    out.extend(u32::MAX.to_le_bytes());
    out.extend(0u16.to_le_bytes());
    out
}

/// JDK 21 on the same bytes (jshell, 2026-12-15): `ZipFile` reads the first 16 bytes of the first archive and stops,
/// and refuses the second with `ZipException` (bad central directory offset).
#[test]
fn crafted_zip64_values_do_not_panic() {
    // The negative size narrows to 16: Java reads 16 bytes and stops; a small buffer reads them in pieces.
    let data = noise(32, 9);
    for chunk in [8192, 4, 1] {
        let mut z = CentralZip::open(Cursor::new(negative_zip64_csize(&data))).unwrap();
        let mut r = z.reader(0).unwrap();
        let mut got: Vec<u8> = Vec::new();
        let mut buf = vec![0u8; chunk];
        loop {
            let n = r.read(&mut buf).unwrap();
            if n == 0 {
                break;
            }
            got.extend(&buf[..n]);
        }
        assert_eq!(got, data[..16], "buffer of {chunk}");
    }
    // The negative directory size wraps the directory position below zero: "bad central directory offset".
    assert_eq!(
        central_err(&negative_zip64_cen_size()).java_class(),
        "ZipException"
    );
}
