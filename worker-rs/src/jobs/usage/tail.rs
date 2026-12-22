//! Reads a jsonl file from a byte position, complete lines only (Java `JsonlTail`).

use std::fs::File;
use std::io::{self, Read, Seek, SeekFrom};
use std::path::Path;

/// Java `JsonlTail.BUFFER_SIZE`.
const BUFFER_SIZE: usize = 1 << 20;

/// Hands every complete line from `offset` on to `on_line` (split at LF, one trailing CR taken
/// off) and returns the position after the last one. A last piece without LF may still be being
/// written and is left. Stops at the line end where `budget` bytes are reached, so a line longer
/// than the budget still comes through.
///
/// A read error can come after some lines were handed over: the collector keeps what it merged,
/// leaves the file's mark where it was and reads those lines again next round.
///
/// Memory is the read buffer and the one line being put together: lines are not collected, and
/// the file and the budget do not count. A single line is not capped (nor is it in Java).
pub fn read(
    file: &Path,
    offset: u64,
    budget: u64,
    on_line: &mut dyn FnMut(&[u8]),
) -> io::Result<u64> {
    // std opens with delete sharing on Windows, so Claude Code's cleanup is not blocked
    let mut input = File::open(file)?;
    input.seek(SeekFrom::Start(offset))?;
    let mut buffer = vec![0; BUFFER_SIZE];
    let mut carry: Vec<u8> = Vec::new();
    let mut next = offset;
    let mut buffer_start = offset;
    loop {
        let n = match input.read(&mut buffer) {
            Ok(0) => return Ok(next),
            Ok(n) => n,
            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
            Err(e) => return Err(e),
        };
        let mut start = 0;
        while let Some(len) = buffer[start..n].iter().position(|b| *b == b'\n') {
            let end = start + len;
            if carry.is_empty() {
                on_line(without_cr(&buffer[start..end]));
            } else {
                carry.extend_from_slice(&buffer[start..end]);
                on_line(without_cr(&carry));
                carry.clear();
                carry.shrink_to(BUFFER_SIZE);
            }
            start = end + 1;
            next = buffer_start + start as u64;
            if next - offset >= budget {
                return Ok(next);
            }
        }
        carry.extend_from_slice(&buffer[start..n]);
        buffer_start += n as u64;
    }
}

fn without_cr(line: &[u8]) -> &[u8] {
    line.strip_suffix(b"\r").unwrap_or(line)
}
