//! Character and GPT-2 ByteLevel BPE tokenizers loaded directly from `.nnlm` binary table.

use rustc_hash::FxHashMap;

pub(crate) enum Tokenizer {
    Bpe(Box<BpeTokenizer>),
    Char(CharTokenizer),
}

impl Tokenizer {
    pub fn encode(&self, text: &str, out: &mut Vec<u16>) {
        match self {
            Self::Bpe(tok) => tok.encode(text, out),
            Self::Char(tok) => tok.encode(text, out),
        }
    }
}

pub struct CharTokenizer {
    unk_id: u16,
    char_to_id: FxHashMap<char, u16>,
}

impl CharTokenizer {
    pub fn from_bytes(blob: &[u8], vocab_size: usize) -> Option<Self> {
        if blob.len() < 12 || &blob[..4] != b"CTOK" || blob[6..8] != [0, 0] {
            return None;
        }
        let unk_id = u16::from_le_bytes(blob[4..6].try_into().ok()?);
        let count = u32::from_le_bytes(blob[8..12].try_into().ok()?) as usize;
        if unk_id as usize >= vocab_size || blob.len() - 12 != count.checked_mul(6)? {
            return None;
        }
        let mut char_to_id = FxHashMap::default();
        for entry in blob[12..].chunks_exact(6) {
            let ch = char::from_u32(u32::from_le_bytes(entry[..4].try_into().ok()?))?;
            let id = u16::from_le_bytes([entry[4], entry[5]]);
            if id as usize >= vocab_size {
                return None;
            }
            char_to_id.insert(ch, id);
        }
        Some(Self { unk_id, char_to_id })
    }

    pub fn encode(&self, text: &str, out: &mut Vec<u16>) {
        for ch in text.chars() {
            out.push(*self.char_to_id.get(&ch).unwrap_or(&self.unk_id));
        }
    }
}

// build_nnlm.py: <4sHHI followed by <IH for each of 的 and A.
#[cfg(test)]
pub(crate) const CTOK: &[u8] = b"CTOK\x03\0\0\0\x02\0\0\0\x84\x76\0\0\x04\0A\0\0\0\x05\0";

#[test]
fn character_table_and_invalid_entries() {
    let tok = CharTokenizer::from_bytes(CTOK, 6).unwrap();
    let mut out = vec![];
    tok.encode("", &mut out);
    assert!(out.is_empty());
    tok.encode("的A🦀", &mut out);
    assert_eq!(out, [4, 5, 3]);
    assert!(CharTokenizer::from_bytes(&CTOK[..23], 6).is_none());
    for (offset, byte) in [(0, 0), (4, 6), (6, 1), (8, 0), (13, 0xd8), (16, 6)] {
        let mut bad = CTOK.to_vec();
        bad[offset] = byte;
        assert!(CharTokenizer::from_bytes(&bad, 6).is_none());
    }
}

pub struct BpeTokenizer {
    byte_to_id: [u16; 256],
    /// `(left_id, right_id) -> (merged_id, merge_rank)`
    merges: FxHashMap<(u16, u16), (u16, u32)>,
}

impl BpeTokenizer {
    pub fn from_bytes(blob: &[u8]) -> Option<Self> {
        if blob.len() < 512 + 4 {
            return None;
        }
        let mut byte_to_id = [0u16; 256];
        for i in 0..256 {
            byte_to_id[i] = u16::from_le_bytes([blob[i * 2], blob[i * 2 + 1]]);
        }
        let num_merges = u32::from_le_bytes([blob[512], blob[513], blob[514], blob[515]]) as usize;
        let expected = 516usize.checked_add(num_merges.checked_mul(6)?)?;
        if blob.len() < expected {
            return None;
        }
        let mut merges = FxHashMap::with_capacity_and_hasher(num_merges, Default::default());
        let mut off = 516;
        for rank in 0..num_merges {
            let l = u16::from_le_bytes([blob[off], blob[off + 1]]);
            let r = u16::from_le_bytes([blob[off + 2], blob[off + 3]]);
            let m = u16::from_le_bytes([blob[off + 4], blob[off + 5]]);
            merges.entry((l, r)).or_insert((m, rank as u32));
            off += 6;
        }
        Some(Self { byte_to_id, merges })
    }

    /// Encode UTF-8 text into BPE token IDs using GPT-2 ByteLevel pre-tokenization + BPE merges.
    pub fn encode(&self, text: &str, out: &mut Vec<u16>) {
        if text.is_empty() {
            return;
        }
        let mut chunk_ids: Vec<u16> = Vec::with_capacity(32);
        let bytes = text.as_bytes();
        let n = bytes.len();
        let mut i = 0usize;

        // Pre-tokenize matching HuggingFace ByteLevel(use_regex=True) GPT-2 pattern:
        // `'s|'t|'re|'ve|'m|'ll|'d| ?\p{L}+| ?\p{N}+| ?[^\s\p{L}\p{N}]+|\s+(?!\S)|\s+`
        while i < n {
            let start = i;
            // 1. English contractions `'s|'t|'re|'ve|'m|'ll|'d`
            if bytes[i] == b'\'' {
                let rem = &text[i..];
                let clen = if rem.starts_with("'re") || rem.starts_with("'ve") || rem.starts_with("'ll") {
                    3
                } else if rem.starts_with("'s")
                    || rem.starts_with("'t")
                    || rem.starts_with("'m")
                    || rem.starts_with("'d")
                {
                    2
                } else {
                    0
                };
                if clen > 0 {
                    self.bpe_chunk(&bytes[start..start + clen], &mut chunk_ids, out);
                    i += clen;
                    continue;
                }
            }

            // Peek optional leading single ASCII space before letter/number/punct run
            let lead_space = bytes[i] == b' ' && i + 1 < n && !is_ws_at(text, i + 1);
            let p = if lead_space { i + 1 } else { i };
            let ch = next_char(text, p);

            if is_gpt2_letter(ch) {
                let mut cur = p + ch.len_utf8();
                while cur < n {
                    let c2 = next_char(text, cur);
                    if is_gpt2_letter(c2) {
                        cur += c2.len_utf8();
                    } else {
                        break;
                    }
                }
                self.bpe_chunk(&bytes[start..cur], &mut chunk_ids, out);
                i = cur;
            } else if is_gpt2_number(ch) {
                let mut cur = p + ch.len_utf8();
                while cur < n {
                    let c2 = next_char(text, cur);
                    if is_gpt2_number(c2) {
                        cur += c2.len_utf8();
                    } else {
                        break;
                    }
                }
                self.bpe_chunk(&bytes[start..cur], &mut chunk_ids, out);
                i = cur;
            } else if !ch.is_whitespace() {
                let mut cur = p + ch.len_utf8();
                while cur < n {
                    let c2 = next_char(text, cur);
                    if !c2.is_whitespace() && !is_gpt2_letter(c2) && !is_gpt2_number(c2) {
                        cur += c2.len_utf8();
                    } else {
                        break;
                    }
                }
                self.bpe_chunk(&bytes[start..cur], &mut chunk_ids, out);
                i = cur;
            } else {
                // Whitespace run: `\s+(?!\S)|\s+`
                let mut cur = i + ch.len_utf8();
                while cur < n {
                    let c2 = next_char(text, cur);
                    if c2.is_whitespace() {
                        cur += c2.len_utf8();
                    } else {
                        break;
                    }
                }
                // If followed by non-whitespace and len > 1, leave the last whitespace char for next token
                if cur < n && cur - start > 1 {
                    let mut last_ws = start;
                    let mut scan = start;
                    while scan < cur {
                        last_ws = scan;
                        scan += next_char(text, scan).len_utf8();
                    }
                    if last_ws > start {
                        cur = last_ws;
                    }
                }
                self.bpe_chunk(&bytes[start..cur], &mut chunk_ids, out);
                i = cur;
            }
        }
    }

    fn bpe_chunk(&self, chunk: &[u8], ids: &mut Vec<u16>, out: &mut Vec<u16>) {
        ids.clear();
        for &b in chunk {
            ids.push(self.byte_to_id[b as usize]);
        }
        while ids.len() >= 2 {
            let mut best_rank = u32::MAX;
            let mut best_pos = usize::MAX;
            let mut best_merged = 0u16;
            for j in 0..(ids.len() - 1) {
                if let Some(&(merged, rank)) = self.merges.get(&(ids[j], ids[j + 1])) {
                    if rank < best_rank {
                        best_rank = rank;
                        best_pos = j;
                        best_merged = merged;
                    }
                }
            }
            if best_pos == usize::MAX {
                break;
            }
            // Merge all non-overlapping occurrences of the winning pair `(a, b)` left-to-right
            let a = ids[best_pos];
            let b = ids[best_pos + 1];
            let mut write = 0usize;
            let mut read = 0usize;
            while read < ids.len() {
                if read + 1 < ids.len() && ids[read] == a && ids[read + 1] == b {
                    ids[write] = best_merged;
                    write += 1;
                    read += 2;
                } else {
                    ids[write] = ids[read];
                    write += 1;
                    read += 1;
                }
            }
            ids.truncate(write);
        }
        out.extend_from_slice(ids);
    }
}

#[inline]
fn next_char(s: &str, byte_idx: usize) -> char {
    s[byte_idx..].chars().next().unwrap_or('\0')
}

#[inline]
fn is_ws_at(s: &str, byte_idx: usize) -> bool {
    next_char(s, byte_idx).is_whitespace()
}

#[inline]
fn is_gpt2_letter(c: char) -> bool {
    c.is_alphabetic()
}

#[inline]
fn is_gpt2_number(c: char) -> bool {
    c.is_numeric()
}
