//! Compact 4-bit-packed stroke table (`stroke.ntab`) backed by zero-copy mmap.
//! Replaces runtime construction of two heap DATries in fcitx5 pinyinhelper.

use std::fs::File;
use std::io::{BufRead, BufReader, Write};
use std::path::Path;
use memmap2::Mmap;
use crate::TextError;

const MAGIC: [u8; 8] = *b"NSTR0001";
const HEADER_SIZE: usize = 24;

enum Backing {
    Mmap(Mmap),
    Owned(Vec<u8>),
}

impl Backing {
    fn as_bytes(&self) -> &[u8] {
        match self {
            Backing::Mmap(m) => m,
            Backing::Owned(v) => v,
        }
    }
}

pub struct StrokeTable {
    backing: Backing,
    count: usize,
    payload_off: usize,
}

impl StrokeTable {
    pub fn from_file(path: impl AsRef<Path>) -> Result<Self, TextError> {
        let f = File::open(path)?;
        // SAFETY: immutable compiled stroke table.
        let mmap = unsafe { Mmap::map(&f)? };
        Self::from_backing(Backing::Mmap(mmap))
    }

    /// # Safety
    /// Underlying file region must remain immutable.
    pub unsafe fn from_file_slice(file: &File, offset: u64, len: usize) -> Result<Self, TextError> {
        let file_len = file.metadata()?.len();
        let end = offset.checked_add(len as u64).ok_or(TextError::InvalidHeader)?;
        if len == 0 || end > file_len {
            return Err(TextError::Corrupted("file slice out of bounds"));
        }
        let mmap = memmap2::MmapOptions::new().offset(offset).len(len).map(file)?;
        Self::from_backing(Backing::Mmap(mmap))
    }

    pub fn from_bytes(bytes: Vec<u8>) -> Result<Self, TextError> {
        Self::from_backing(Backing::Owned(bytes))
    }

    fn from_backing(backing: Backing) -> Result<Self, TextError> {
        let r = backing.as_bytes();
        if r.len() < HEADER_SIZE || r[0..8] != MAGIC {
            return Err(TextError::InvalidHeader);
        }
        let count = u32::from_le_bytes([r[8], r[9], r[10], r[11]]) as usize;
        let payload_off = u32::from_le_bytes([r[12], r[13], r[14], r[15]]) as usize;
        if HEADER_SIZE + count * 9 > payload_off || payload_off > r.len() {
            return Err(TextError::Corrupted("stroke section bounds"));
        }
        Ok(Self {
            backing,
            count,
            payload_off,
        })
    }

    /// Check whether `ch`'s stroke sequence starts with `filter` (ASCII `'1'..='5'` digits).
    pub fn matches_prefix(&self, ch: char, filter: &[u8]) -> bool {
        if filter.is_empty() {
            return true;
        }
        let target = ch as u32;
        let r = self.backing.as_bytes();
        let mut lo = 0usize;
        let mut hi = self.count;
        while lo < hi {
            let mid = lo + (hi - lo) / 2;
            let o = HEADER_SIZE + mid * 9;
            let cp = u32::from_le_bytes([r[o], r[o + 1], r[o + 2], r[o + 3]]);
            if cp < target {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        // Multiple stroke variants may exist for the same codepoint; check all adjacent entries.
        let mut idx = lo;
        while idx < self.count {
            let o = HEADER_SIZE + idx * 9;
            let cp = u32::from_le_bytes([r[o], r[o + 1], r[o + 2], r[o + 3]]);
            if cp != target {
                break;
            }
            let p_off = u32::from_le_bytes([r[o + 4], r[o + 5], r[o + 6], r[o + 7]]) as usize;
            let s_len = r[o + 8] as usize;
            if s_len >= filter.len() {
                let mut ok = true;
                for (i, &want) in filter.iter().enumerate() {
                    let want_nib = want.wrapping_sub(b'0');
                    let Some(&byte) = r.get(self.payload_off + p_off + (i >> 1)) else {
                        ok = false;
                        break;
                    };
                    let got_nib = if (i & 1) == 0 { byte & 0x0F } else { byte >> 4 };
                    if got_nib != want_nib {
                        ok = false;
                        break;
                    }
                }
                if ok {
                    return true;
                }
            }
            idx += 1;
        }
        false
    }

    pub fn compile_from_mb(
        mb_path: impl AsRef<Path>,
        out_path: impl AsRef<Path>,
    ) -> Result<usize, TextError> {
        let f = File::open(mb_path)?;
        let mut rows: Vec<(u32, Vec<u8>)> = Vec::new();
        for line in BufReader::new(f).lines() {
            let line = line?;
            let t = line.trim();
            if t.is_empty() || t.starts_with('#') {
                continue;
            }
            let mut parts = t.split_whitespace();
            let (Some(strokes), Some(val)) = (parts.next(), parts.next()) else { continue };
            let mut chars = val.chars();
            let (Some(ch), None) = (chars.next(), chars.next()) else { continue };
            if strokes.is_empty() || strokes.len() > 250 || !strokes.bytes().all(|b| (b'1'..=b'5').contains(&b)) {
                continue;
            }
            rows.push((ch as u32, strokes.as_bytes().to_vec()));
        }
        rows.sort_unstable();
        rows.dedup();

        let mut payload: Vec<u8> = Vec::new();
        let mut out = vec![0u8; HEADER_SIZE];
        for (cp, strokes) in &rows {
            let p_off = payload.len() as u32;
            let s_len = strokes.len() as u8;
            for pair in strokes.chunks(2) {
                let lo = pair[0] - b'0';
                let hi = pair.get(1).map(|&b| b - b'0').unwrap_or(0);
                payload.push((hi << 4) | lo);
            }
            out.extend_from_slice(&cp.to_le_bytes());
            out.extend_from_slice(&p_off.to_le_bytes());
            out.push(s_len);
        }
        let payload_off = out.len() as u32;
        out.extend_from_slice(&payload);
        out[0..8].copy_from_slice(&MAGIC);
        out[8..12].copy_from_slice(&(rows.len() as u32).to_le_bytes());
        out[12..16].copy_from_slice(&payload_off.to_le_bytes());

        let tmp = out_path.as_ref().with_extension("ntab.tmp");
        {
            let mut f = File::create(&tmp)?;
            f.write_all(&out)?;
            f.sync_all()?;
        }
        std::fs::rename(&tmp, out_path)?;
        Ok(out.len())
    }
}
