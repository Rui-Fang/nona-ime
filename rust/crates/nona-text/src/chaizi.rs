//! `u`-mode radical decomposition lookup (`chaizi.ntab`) backed by zero-copy mmap.

use std::fs::File;
use std::io::{BufRead, BufReader, Write};
use std::path::Path;
use memmap2::Mmap;
use crate::TextError;

const MAGIC: [u8; 8] = *b"NCHZ0001";
const HEADER_SIZE: usize = 24; // magic(8) + count(4) + strings_off(4) + reserved(8)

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

pub struct ChaiziTable {
    backing: Backing,
    count: usize,
    strings_off: usize,
}

impl ChaiziTable {
    pub fn from_file(path: impl AsRef<Path>) -> Result<Self, TextError> {
        let f = File::open(path)?;
        // SAFETY: immutable compiled chaizi table.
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
        let strings_off = u32::from_le_bytes([r[12], r[13], r[14], r[15]]) as usize;
        if HEADER_SIZE + count * 12 > strings_off || strings_off > r.len() {
            return Err(TextError::Corrupted("chaizi section bounds"));
        }
        Ok(Self {
            backing,
            count,
            strings_off,
        })
    }

    /// Look up candidates matching `query` (ASCII radical pinyin without `'`, e.g. `"huohuo"` -> `"炎"`).
    /// Returns exact matches first, followed by prefix matches up to `limit`.
    pub fn lookup<'a>(&'a self, query: &str, limit: usize) -> Vec<(&'a str, &'a str)> {
        if query.is_empty() || self.count == 0 {
            return Vec::new();
        }
        let q = query.as_bytes();
        let r = self.backing.as_bytes();
        let str_base = self.strings_off;

        // Binary search for lower bound of `q`
        let mut lo = 0usize;
        let mut hi = self.count;
        while lo < hi {
            let mid = lo + (hi - lo) / 2;
            let o = HEADER_SIZE + mid * 12;
            let k_off = u32::from_le_bytes([r[o], r[o + 1], r[o + 2], r[o + 3]]) as usize;
            let k_len = u16::from_le_bytes([r[o + 4], r[o + 5]]) as usize;
            let k = r.get(str_base + k_off..str_base + k_off + k_len).unwrap_or(&[]);
            if k < q {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }

        let mut exact = Vec::new();
        let mut prefix = Vec::new();
        for idx in lo..self.count {
            let o = HEADER_SIZE + idx * 12;
            let k_off = u32::from_le_bytes([r[o], r[o + 1], r[o + 2], r[o + 3]]) as usize;
            let k_len = u16::from_le_bytes([r[o + 4], r[o + 5]]) as usize;
            let k = r.get(str_base + k_off..str_base + k_off + k_len).unwrap_or(&[]);
            if !k.starts_with(q) {
                break;
            }
            let v_off = u32::from_le_bytes([r[o + 6], r[o + 7], r[o + 8], r[o + 9]]) as usize;
            let v_len = u16::from_le_bytes([r[o + 10], r[o + 11]]) as usize;
            let word = r
                .get(str_base + v_off..str_base + v_off + v_len)
                .and_then(|s| std::str::from_utf8(s).ok())
                .unwrap_or("");
            let key_str = std::str::from_utf8(k).unwrap_or("");
            if k.len() == q.len() {
                exact.push((word, key_str));
            } else if prefix.len() < limit {
                prefix.push((word, key_str));
            }
            if exact.len() >= limit {
                break;
            }
        }
        exact.extend(prefix.into_iter().take(limit.saturating_sub(exact.len())));
        exact
    }

    pub fn compile_from_text(
        chaizi_txt: impl AsRef<Path>,
        out_path: impl AsRef<Path>,
    ) -> Result<usize, TextError> {
        let f = File::open(chaizi_txt)?;
        let mut rows: Vec<(String, String)> = Vec::new();
        for line in BufReader::new(f).lines() {
            let line = line?;
            let t = line.trim();
            if t.is_empty() || t.starts_with('#') {
                continue;
            }
            let mut parts = t.split_whitespace();
            let (Some(hanzi), Some(code)) = (parts.next(), parts.next()) else { continue };
            let compact: String = code
                .chars()
                .filter(|c| c.is_ascii_alphabetic())
                .map(|c| c.to_ascii_lowercase())
                .collect();
            if !compact.is_empty() && !hanzi.is_empty() {
                rows.push((compact, hanzi.to_string()));
            }
        }
        rows.sort_unstable();
        rows.dedup();

        let mut strings: Vec<u8> = Vec::new();
        let mut out = vec![0u8; HEADER_SIZE];
        for (k, v) in &rows {
            let ko = strings.len() as u32;
            let kl = k.len() as u16;
            strings.extend_from_slice(k.as_bytes());
            let vo = strings.len() as u32;
            let vl = v.len() as u16;
            strings.extend_from_slice(v.as_bytes());
            out.extend_from_slice(&ko.to_le_bytes());
            out.extend_from_slice(&kl.to_le_bytes());
            out.extend_from_slice(&vo.to_le_bytes());
            out.extend_from_slice(&vl.to_le_bytes());
        }
        let strings_off = out.len() as u32;
        out.extend_from_slice(&strings);
        out[0..8].copy_from_slice(&MAGIC);
        out[8..12].copy_from_slice(&(rows.len() as u32).to_le_bytes());
        out[12..16].copy_from_slice(&strings_off.to_le_bytes());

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
