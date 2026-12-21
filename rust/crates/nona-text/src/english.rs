//! English 26-key prefix word completion + curated T9 Chinese-English mixed lexicon (`en_words.ntab`).

use std::fs::File;
use std::io::{BufRead, BufReader, Write};
use std::path::Path;
use memmap2::Mmap;
use nona_pinyin::pinyin_to_t9_digits;
use rustc_hash::FxHashMap;
use crate::TextError;

const MAGIC: [u8; 8] = *b"NENG0001";
const HEADER_SIZE: usize = 32;
// Header: magic(8) | en_count(4) | t9_count(4) | t9_off(4) | strings_off(4) | pad(8)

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

pub struct EnglishTable {
    backing: Backing,
    en_count: usize,
    t9_count: usize,
    t9_off: usize,
    strings_off: usize,
}

impl EnglishTable {
    pub fn from_file(path: impl AsRef<Path>) -> Result<Self, TextError> {
        let f = File::open(path)?;
        // SAFETY: immutable compiled English lexicon.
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
        let rd = |o: usize| u32::from_le_bytes([r[o], r[o + 1], r[o + 2], r[o + 3]]) as usize;
        let en_count = rd(8);
        let t9_count = rd(12);
        let t9_off = rd(16);
        let strings_off = rd(20);
        if HEADER_SIZE + en_count * 12 > t9_off
            || t9_off + t9_count * 12 > strings_off
            || strings_off > r.len()
        {
            return Err(TextError::Corrupted("en_words section bounds"));
        }
        Ok(Self {
            backing,
            en_count,
            t9_count,
            t9_off,
            strings_off,
        })
    }

    /// Prefix completion for 26-key English mode (preserves user's TitleCase / UPPERCASE style).
    pub fn complete_prefix(&self, prefix: &str, limit: usize) -> Vec<String> {
        if prefix.is_empty() || self.en_count == 0 || limit == 0 {
            return Vec::new();
        }
        let lower = prefix.to_ascii_lowercase();
        let q = lower.as_bytes();
        let r = self.backing.as_bytes();
        let str_base = self.strings_off;

        let mut lo = 0usize;
        let mut hi = self.en_count;
        while lo < hi {
            let mid = lo + (hi - lo) / 2;
            let o = HEADER_SIZE + mid * 12;
            let w_off = u32::from_le_bytes([r[o], r[o + 1], r[o + 2], r[o + 3]]) as usize;
            let w_len = u16::from_le_bytes([r[o + 4], r[o + 5]]) as usize;
            let w = r.get(str_base + w_off..str_base + w_off + w_len).unwrap_or(&[]);
            if cmp_ascii_lower(w, q).is_lt() {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }

        let mut matches: Vec<(&str, u16, u8)> = Vec::new();
        // tier: 3 = exact match, 2 = prefix match, 1 = adjacent/transposition DL-1, 0 = other DL-1
        let mut has_exact = false;
        for idx in lo..self.en_count {
            let o = HEADER_SIZE + idx * 12;
            let w_off = u32::from_le_bytes([r[o], r[o + 1], r[o + 2], r[o + 3]]) as usize;
            let w_len = u16::from_le_bytes([r[o + 4], r[o + 5]]) as usize;
            let w = r.get(str_base + w_off..str_base + w_off + w_len).unwrap_or(&[]);
            if !starts_with_ascii_lower(w, q) {
                break;
            }
            let freq = u16::from_le_bytes([r[o + 6], r[o + 7]]);
            if let Ok(s) = std::str::from_utf8(w) {
                let exact = w.len() == q.len();
                if exact {
                    has_exact = true;
                }
                matches.push((s, freq, if exact { 3 } else { 2 }));
            }
        }

        // Fast Damerau-Levenshtein-1 typo correction when input >= 3 chars and not an exact known word
        // (or when prefix matches are sparse), prioritizing QWERTY-adjacent substitutions & transpositions.
        if q.len() >= 3 && (!has_exact || matches.len() < 4) {
            let max_prefix_freq = matches.iter().map(|m| m.1).max().unwrap_or(0);
            let qlen = q.len();
            let mut fuzzy_hits: Vec<(&str, u16, u8)> = Vec::new();
            for idx in 0..self.en_count {
                let o = HEADER_SIZE + idx * 12;
                let w_len = u16::from_le_bytes([r[o + 4], r[o + 5]]) as usize;
                if w_len < 2 || w_len.abs_diff(qlen) > 1 {
                    continue;
                }
                let w_off = u32::from_le_bytes([r[o], r[o + 1], r[o + 2], r[o + 3]]) as usize;
                let Some(w) = r.get(str_base + w_off..str_base + w_off + w_len) else {
                    continue;
                };
                if let Some(kind) = damerau_levenshtein_1_lower(w, q) {
                    if kind == 0 {
                        continue; // exact match already handled above
                    }
                    let freq = u16::from_le_bytes([r[o + 6], r[o + 7]]);
                    if freq < 5 {
                        continue;
                    }
                    if let Ok(s) = std::str::from_utf8(w) {
                        // Only promote high-frequency transposition/QWERTY-adjacent corrections (e.g. "teh" -> "the")
                        // when no common prefix completion already matches the typed prefix.
                        let tier = if !has_exact && max_prefix_freq < 500 && kind == 2 && freq >= 2000 {
                            3
                        } else if kind == 2 {
                            1
                        } else {
                            0
                        };
                        fuzzy_hits.push((s, freq, tier));
                    }
                }
            }
            fuzzy_hits.sort_unstable_by(|a, b| b.2.cmp(&a.2).then_with(|| b.1.cmp(&a.1)));
            for hit in fuzzy_hits.into_iter().take(6) {
                if !matches.iter().any(|(existing, _, _)| existing.eq_ignore_ascii_case(hit.0)) {
                    matches.push(hit);
                }
            }
        }

        // Sort: exact match first, then prefix matches (by freq), then DL-1 typo corrections (by tier, freq)
        matches.sort_unstable_by(|a, b| b.2.cmp(&a.2).then_with(|| b.1.cmp(&a.1)));

        let alpha_count = prefix.bytes().filter(|b| b.is_ascii_alphabetic()).count();
        let all_upper = alpha_count > 1 && prefix.bytes().all(|b| !b.is_ascii_lowercase());
        let first_upper = prefix.as_bytes()[0].is_ascii_uppercase();

        matches
            .into_iter()
            .take(limit)
            .map(|(word, _, _)| {
                if all_upper {
                    word.to_ascii_uppercase()
                } else if first_upper && word.bytes().all(|b| !b.is_ascii_uppercase()) {
                    let mut s = String::with_capacity(word.len());
                    let mut chars = word.chars();
                    if let Some(c0) = chars.next() {
                        s.push(c0.to_ascii_uppercase());
                        s.push_str(chars.as_str());
                    }
                    s
                } else {
                    word.to_string()
                }
            })
            .collect()
    }

    /// Exact lookup in curated T9 Chinese-English mixed lexicon (e.g. `"778"` -> `["PPT"]`).
    pub fn lookup_t9_mixed<'a>(&'a self, digits: &str, limit: usize) -> Vec<&'a str> {
        if digits.len() < 2 || self.t9_count == 0 || limit == 0 {
            return Vec::new();
        }
        let q = digits.as_bytes();
        let r = self.backing.as_bytes();
        let str_base = self.strings_off;

        let mut lo = 0usize;
        let mut hi = self.t9_count;
        while lo < hi {
            let mid = lo + (hi - lo) / 2;
            let o = self.t9_off + mid * 12;
            let k_off = u32::from_le_bytes([r[o], r[o + 1], r[o + 2], r[o + 3]]) as usize;
            let k_len = u16::from_le_bytes([r[o + 4], r[o + 5]]) as usize;
            let k = r.get(str_base + k_off..str_base + k_off + k_len).unwrap_or(&[]);
            if k < q {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }

        let mut out = Vec::new();
        for idx in lo..self.t9_count {
            let o = self.t9_off + idx * 12;
            let k_off = u32::from_le_bytes([r[o], r[o + 1], r[o + 2], r[o + 3]]) as usize;
            let k_len = u16::from_le_bytes([r[o + 4], r[o + 5]]) as usize;
            let k = r.get(str_base + k_off..str_base + k_off + k_len).unwrap_or(&[]);
            if k != q {
                break;
            }
            let w_off = u32::from_le_bytes([r[o + 6], r[o + 7], r[o + 8], r[o + 9]]) as usize;
            let w_len = u16::from_le_bytes([r[o + 10], r[o + 11]]) as usize;
            if let Some(slice) = r.get(str_base + w_off..str_base + w_off + w_len) {
                if let Ok(s) = std::str::from_utf8(slice) {
                    out.push(s);
                }
            }
            if out.len() >= limit {
                break;
            }
        }
        out
    }

    pub fn compile(
        en_dict_txt: impl AsRef<Path>,
        t9_mixed_txt: impl AsRef<Path>,
        out_path: impl AsRef<Path>,
        max_en_words: usize,
    ) -> Result<usize, TextError> {
        // 1. Load en_dict.txt (`<freq> <word>`)
        let mut en_map: FxHashMap<String, (String, u16)> = FxHashMap::default();
        if en_dict_txt.as_ref().is_file() {
            let mut raw: Vec<(u32, String)> = Vec::new();
            for line in BufReader::new(File::open(en_dict_txt)?).lines() {
                let line = line?;
                let mut parts = line.split_whitespace();
                let (Some(f_str), Some(word)) = (parts.next(), parts.next()) else { continue };
                let freq: u32 = f_str.parse().unwrap_or(1);
                if word.len() >= 1 && word.len() <= 32 && word.bytes().all(|b| b.is_ascii_alphabetic() || b == b'\'') {
                    raw.push((freq, word.to_string()));
                }
            }
            raw.sort_unstable_by(|a, b| b.0.cmp(&a.0));
            for (freq, word) in raw.into_iter().take(max_en_words) {
                let lower = word.to_ascii_lowercase();
                let qf = freq.min(u16::MAX as u32) as u16;
                en_map.entry(lower).or_insert((word, qf));
            }
        }

        // 2. Load curated T9 mixed English words (`data/t9_english.txt`, ordered by priority)
        let mut t9_rows: Vec<(String, u16, String)> = Vec::new();
        if t9_mixed_txt.as_ref().is_file() {
            for (rank, line) in BufReader::new(File::open(t9_mixed_txt)?).lines().enumerate() {
                let line = line?;
                let w = line.trim();
                if w.is_empty() || w.starts_with('#') {
                    continue;
                }
                let digits = pinyin_to_t9_digits(w);
                if digits.len() >= 2 {
                    t9_rows.push((digits, rank.min(u16::MAX as usize) as u16, w.to_string()));
                }
                // Also ensure canonical-cased curated word is present in 26-key English list
                let lower = w.to_ascii_lowercase();
                let boost_freq = 50000u16.saturating_sub((rank as u16).saturating_mul(10));
                en_map
                    .entry(lower)
                    .and_modify(|e| {
                        if w.bytes().any(|b| b.is_ascii_uppercase()) {
                            e.0 = w.to_string();
                        }
                        e.1 = e.1.max(boost_freq);
                    })
                    .or_insert_with(|| (w.to_string(), boost_freq));
            }
        }

        let mut en_list: Vec<(String, String, u16)> = en_map
            .into_iter()
            .map(|(lower, (canon, freq))| (lower, canon, freq))
            .collect();
        en_list.sort_unstable_by(|a, b| a.0.as_bytes().cmp(b.0.as_bytes()));

        t9_rows.sort_unstable_by(|a, b| a.0.as_bytes().cmp(b.0.as_bytes()).then_with(|| a.1.cmp(&b.1)));

        let mut strings: Vec<u8> = Vec::new();
        let mut out = vec![0u8; HEADER_SIZE];

        // English sorted table: 12 bytes/entry (`word_off: u32, word_len: u16, freq: u16, pad: u32`)
        for (_, canon, freq) in &en_list {
            let wo = strings.len() as u32;
            let wl = canon.len() as u16;
            strings.extend_from_slice(canon.as_bytes());
            out.extend_from_slice(&wo.to_le_bytes());
            out.extend_from_slice(&wl.to_le_bytes());
            out.extend_from_slice(&freq.to_le_bytes());
            out.extend_from_slice(&0u32.to_le_bytes());
        }

        let t9_off = out.len() as u32;
        for (digits, _, canon) in &t9_rows {
            let ko = strings.len() as u32;
            let kl = digits.len() as u16;
            strings.extend_from_slice(digits.as_bytes());
            let wo = strings.len() as u32;
            let wl = canon.len() as u16;
            strings.extend_from_slice(canon.as_bytes());
            out.extend_from_slice(&ko.to_le_bytes());
            out.extend_from_slice(&kl.to_le_bytes());
            out.extend_from_slice(&wo.to_le_bytes());
            out.extend_from_slice(&wl.to_le_bytes());
        }

        let strings_off = out.len() as u32;
        out.extend_from_slice(&strings);

        out[0..8].copy_from_slice(&MAGIC);
        out[8..12].copy_from_slice(&(en_list.len() as u32).to_le_bytes());
        out[12..16].copy_from_slice(&(t9_rows.len() as u32).to_le_bytes());
        out[16..20].copy_from_slice(&t9_off.to_le_bytes());
        out[20..24].copy_from_slice(&strings_off.to_le_bytes());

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

#[inline]
fn cmp_ascii_lower(a: &[u8], b_lower: &[u8]) -> std::cmp::Ordering {
    for (&x, &y) in a.iter().zip(b_lower.iter()) {
        let xl = x.to_ascii_lowercase();
        if xl != y {
            return xl.cmp(&y);
        }
    }
    a.len().cmp(&b_lower.len())
}

#[inline]
fn starts_with_ascii_lower(a: &[u8], prefix_lower: &[u8]) -> bool {
    if a.len() < prefix_lower.len() {
        return false;
    }
    a.iter()
        .zip(prefix_lower.iter())
        .all(|(&x, &y)| x.to_ascii_lowercase() == y)
}

/// Returns:
/// - `Some(0)` if exact case-insensitive match
/// - `Some(2)` if distance-1 transposition or QWERTY-adjacent substitution
/// - `Some(1)` if other distance-1 edit (insertion / deletion / non-adjacent substitution)
/// - `None` if edit distance > 1
#[inline]
fn damerau_levenshtein_1_lower(cand: &[u8], q_lower: &[u8]) -> Option<u8> {
    let cl = cand.len();
    let ql = q_lower.len();
    if cl == ql {
        let mut diff_idx: Option<usize> = None;
        for i in 0..cl {
            let cb = cand[i].to_ascii_lowercase();
            let qb = q_lower[i];
            if cb != qb {
                if let Some(first) = diff_idx {
                    // Check adjacent transposition at (first, i)
                    if i == first + 1
                        && cand[first].to_ascii_lowercase() == qb
                        && cb == q_lower[first]
                    {
                        // Verify rest of string matches
                        for j in (i + 1)..cl {
                            if cand[j].to_ascii_lowercase() != q_lower[j] {
                                return None;
                            }
                        }
                        return Some(2);
                    }
                    return None;
                }
                diff_idx = Some(i);
            }
        }
        match diff_idx {
            None => Some(0),
            Some(i) => {
                let a = cand[i].to_ascii_lowercase();
                let b = q_lower[i];
                Some(if is_qwerty_adjacent(a, b) { 2 } else { 1 })
            }
        }
    } else if cl + 1 == ql {
        // q has 1 extra char (user hit an extra key, e.g. "helllo" -> "hello")
        let mut i = 0;
        let mut j = 0;
        let mut skipped = false;
        while i < cl && j < ql {
            if cand[i].to_ascii_lowercase() == q_lower[j] {
                i += 1;
                j += 1;
            } else if !skipped {
                skipped = true;
                j += 1;
            } else {
                return None;
            }
        }
        Some(1)
    } else if cl == ql + 1 {
        // q is missing 1 char (e.g. "helo" -> "hello")
        let mut i = 0;
        let mut j = 0;
        let mut skipped = false;
        while i < cl && j < ql {
            if cand[i].to_ascii_lowercase() == q_lower[j] {
                i += 1;
                j += 1;
            } else if !skipped {
                skipped = true;
                i += 1;
            } else {
                return None;
            }
        }
        Some(1)
    } else {
        None
    }
}

#[inline]
fn qwerty_pos(b: u8) -> Option<(i8, i8)> {
    Some(match b {
        b'q' => (0, 0), b'w' => (1, 0), b'e' => (2, 0), b'r' => (3, 0), b't' => (4, 0),
        b'y' => (5, 0), b'u' => (6, 0), b'i' => (7, 0), b'o' => (8, 0), b'p' => (9, 0),
        b'a' => (0, 1), b's' => (1, 1), b'd' => (2, 1), b'f' => (3, 1), b'g' => (4, 1),
        b'h' => (5, 1), b'j' => (6, 1), b'k' => (7, 1), b'l' => (8, 1),
        b'z' => (1, 2), b'x' => (2, 2), b'c' => (3, 2), b'v' => (4, 2), b'b' => (5, 2),
        b'n' => (6, 2), b'm' => (7, 2),
        _ => return None,
    })
}

#[inline]
fn is_qwerty_adjacent(a: u8, b: u8) -> bool {
    match (qwerty_pos(a), qwerty_pos(b)) {
        (Some((x1, y1)), Some((x2, y2))) => (x1 - x2).abs() <= 1 && (y1 - y2).abs() <= 1,
        _ => false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_english_prefix_and_typo_correction() {
        let dir = std::env::temp_dir().join("nona_en_typo_test");
        let _ = std::fs::create_dir_all(&dir);
        let en_txt = dir.join("en.txt");
        let t9_txt = dir.join("t9.txt");
        let out = dir.join("en.ntab");
        // Include 300+ 't' words before "the" to verify the old 256-entry cap is gone
        let mut lines = String::new();
        for i in 0..300 {
            lines.push_str(&format!("10 ta{:03}\n", i));
        }
        lines.push_str("60000 the\n50000 to\n45000 that\n40000 hello\n30000 world\n25000 thanks\n20000 i'm\n55000 she\n30000 when\n28000 where\n58000 for\n35000 from\n");
        std::fs::write(&en_txt, &lines).unwrap();
        std::fs::write(&t9_txt, "PPT\n").unwrap();
        EnglishTable::compile(&en_txt, &t9_txt, &out, 1000).unwrap();
        let tbl = EnglishTable::from_file(&out).unwrap();

        let t_hits = tbl.complete_prefix("t", 5);
        assert_eq!(t_hits.first().map(|s| s.as_str()), Some("the"));

        let im_hits = tbl.complete_prefix("I'", 5);
        assert_eq!(im_hits.first().map(|s| s.as_str()), Some("I'm"));

        let teh_hits = tbl.complete_prefix("teh", 5);
        assert!(teh_hits.iter().any(|w| w == "the"), "expected 'the' for 'teh', got {:?}", teh_hits);

        let helo_hits = tbl.complete_prefix("helo", 5);
        assert!(helo_hits.iter().any(|w| w == "hello"), "expected 'hello' for 'helo', got {:?}", helo_hits);

        let hellp_hits = tbl.complete_prefix("hellp", 5);
        assert!(hellp_hits.iter().any(|w| w == "hello"), "expected 'hello' for 'hellp', got {:?}", hellp_hits);

        // Common prefixes must not be beaten by DL-1 typo corrections
        let whe_hits = tbl.complete_prefix("whe", 5);
        assert_eq!(whe_hits.first().map(|s| s.as_str()), Some("when"), "whe -> {:?}", whe_hits);

        let fro_hits = tbl.complete_prefix("fro", 5);
        assert_eq!(fro_hits.first().map(|s| s.as_str()), Some("from"), "fro -> {:?}", fro_hits);

        let _ = std::fs::remove_dir_all(&dir);
    }
}
