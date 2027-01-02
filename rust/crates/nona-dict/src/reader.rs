use std::fs::File;
use std::path::Path;
use memmap2::Mmap;
use nona_pinyin::SyllableId;
use crate::format::{
    read_posting, read_syl_node, read_t9_node, NdictHeader, Posting, SylNode, T9Node,
    FLAG_HAS_LM_IDS, POSTING_SIZE, SYL_NODE_SIZE, T9_NODE_SIZE,
};
use crate::DictError;

#[derive(Copy, Clone, Debug)]
pub struct DictEntryRef<'a> {
    pub word: &'a str,
    pub word_off: u32,
    pub cost_q1000: i16,
    pub syl_seq_off: u32,
    /// Pre-resolved LM word ID if `.ndict` v2 matches active `.nlm`, else `u32::MAX`.
    pub lm_word_id: u32,
}

enum Backing {
    Mmap(Mmap),
    Owned(Vec<u8>),
}

impl Backing {
    #[inline]
    fn as_bytes(&self) -> &[u8] {
        match self {
            Backing::Mmap(m) => m,
            Backing::Owned(v) => v,
        }
    }
}

/// Zero-copy read-only `.ndict` view backed by `mmap` or owned bytes.
pub struct NdictView {
    backing: Backing,
    header: NdictHeader,
    /// Optional sub-slice bounds for `AAsset` FD mmap from inside an APK.
    slice_start: usize,
    slice_len: usize,
}

impl NdictView {
    /// Request asynchronous readahead without changing the random-access policy.
    pub fn warm_hot_pages(&self) -> usize {
        #[cfg(unix)]
        if let Backing::Mmap(mmap) = &self.backing {
            const MIB: usize = 1024 * 1024;
            let h = &self.header;
            let advise = |off: u32, size: usize, cap: usize| {
                let off = off as usize;
                let len = size.min(cap * MIB).min(self.slice_len.saturating_sub(off));
                if len > 0 && mmap.advise_range(memmap2::Advice::WillNeed, self.slice_start + off, len).is_ok() {
                    len
                } else {
                    0
                }
            };
            let mut bytes = advise(h.syl_nodes_off, h.syl_nodes_len as usize * SYL_NODE_SIZE, 4)
                + advise(h.t9_nodes_off, h.t9_nodes_len as usize * T9_NODE_SIZE, 4)
                + advise(h.t9_idx_off, h.t9_idx_len as usize * 4, 4)
                + advise(h.postings_off, h.postings_len as usize * POSTING_SIZE, 4)
                + advise(h.strings_off, h.strings_len as usize, 4);
            if self.has_lm_ids() {
                bytes += advise(h.lm_ids_off, h.postings_len as usize * 4, 2);
            }
            return bytes;
        }
        0
    }

    pub fn from_file(path: impl AsRef<Path>) -> Result<Self, DictError> {
        let file = File::open(path)?;
        // SAFETY: `.ndict` files are immutable compiled artifacts opened read-only.
        let mmap = unsafe { Mmap::map(&file)? };
        #[cfg(unix)]
        {
            let _ = mmap.advise(memmap2::Advice::Random);
        }
        let len = mmap.len();
        Self::from_backing(Backing::Mmap(mmap), 0, len)
    }

    /// Open a `.ndict` file and verify full CRC32 + internal index bounds (used for external user-imported dicts).
    pub fn from_file_verified(path: impl AsRef<Path>) -> Result<Self, DictError> {
        let view = Self::from_file(path)?;
        view.validate_integrity()?;
        Ok(view)
    }

    /// Validate CRC32 checksum and every internal section index so crafted/corrupted files are rejected upfront.
    pub fn validate_integrity(&self) -> Result<(), DictError> {
        let raw = self.raw();
        let hdr_sz = self.header.header_size();
        if raw.len() < hdr_sz {
            return Err(DictError::InvalidHeader);
        }
        let actual_crc = crc32fast::hash(&raw[hdr_sz..]);
        if actual_crc != self.header.crc32 {
            return Err(DictError::Corrupted("crc32 mismatch"));
        }
        let syl_n = self.header.syl_nodes_len as usize;
        let t9_n = self.header.t9_nodes_len as usize;
        let t9_idx_n = self.header.t9_idx_len as usize;
        let post_n = self.header.postings_len as usize;
        let seq_n = self.header.syl_seqs_len as usize;
        let str_n = self.header.strings_len as usize;

        let syl_bytes = self.syl_nodes_bytes();
        for i in 0..syl_n {
            let n = read_syl_node(syl_bytes, i);
            let c_end = (n.child_start as usize).saturating_add(n.child_count as usize);
            let p_end = (n.post_start as usize).saturating_add(n.post_count as usize);
            if c_end > syl_n || p_end > post_n {
                return Err(DictError::Corrupted("syl node index out of bounds"));
            }
        }
        let t9_bytes = self.t9_nodes_bytes();
        for i in 0..t9_n {
            let n = read_t9_node(t9_bytes, i);
            let c_end = (n.child_start as usize).saturating_add(n.child_mask.count_ones() as usize);
            let p_end = (n.post_start as usize).saturating_add(n.post_count as usize);
            if c_end > t9_n || p_end > t9_idx_n {
                return Err(DictError::Corrupted("t9 node index out of bounds"));
            }
        }
        let t9_idx = self.t9_idx_bytes();
        for i in 0..t9_idx_n {
            let o = i * 4;
            let pid = u32::from_le_bytes([t9_idx[o], t9_idx[o + 1], t9_idx[o + 2], t9_idx[o + 3]]) as usize;
            if pid >= post_n {
                return Err(DictError::Corrupted("t9 posting index out of bounds"));
            }
        }
        let posts = self.postings_bytes();
        let strings = self.strings_bytes();
        let syl_seqs = self.syl_seqs_bytes();
        for i in 0..post_n {
            let p = read_posting(posts, i);
            let w_start = p.word_off as usize;
            let w_end = w_start.saturating_add(p.word_len as usize);
            if w_end > str_n || std::str::from_utf8(&strings[w_start..w_end]).is_err() {
                return Err(DictError::Corrupted("posting string offset or UTF-8 invalid"));
            }
            let seq_off = p.syl_seq_off as usize;
            if seq_off >= seq_n {
                return Err(DictError::Corrupted("posting syllable offset out of bounds"));
            }
            let byte_off = seq_off
                .checked_mul(2)
                .ok_or(DictError::Corrupted("syllable offset overflow"))?;
            let seq_len = u16::from_le_bytes([syl_seqs[byte_off], syl_seqs[byte_off + 1]]) as usize;
            let seq_end = seq_off
                .checked_add(1)
                .and_then(|v| v.checked_add(seq_len))
                .ok_or(DictError::Corrupted("syllable seq overflow"))?;
            if seq_end > seq_n {
                return Err(DictError::Corrupted("posting syllable sequence truncated"));
            }
        }
        if self.has_lm_ids() {
            let lm_ids = self.lm_ids_bytes();
            let vocab = self.header.lm_vocab_count;
            for i in 0..post_n {
                let o = i * 4;
                let wid = u32::from_le_bytes([lm_ids[o], lm_ids[o + 1], lm_ids[o + 2], lm_ids[o + 3]]);
                if wid != u32::MAX && wid >= vocab {
                    return Err(DictError::Corrupted("posting lm_word_id out of bounds"));
                }
            }
        }
        Ok(())
    }

    /// Map a slice directly out of a file descriptor (e.g., uncompressed APK asset via `AAsset_openFileDescriptor`).
    ///
    /// # Safety
    /// Caller must ensure `file` remains valid during `mmap` creation and the underlying region is immutable.
    pub unsafe fn from_file_slice(file: &File, offset: u64, len: usize) -> Result<Self, DictError> {
        let file_len = file.metadata()?.len();
        let end = offset.checked_add(len as u64).ok_or(DictError::InvalidHeader)?;
        if len == 0 || end > file_len {
            return Err(DictError::Corrupted("file slice out of bounds"));
        }
        let mmap = memmap2::MmapOptions::new().offset(offset).len(len).map(file)?;
        #[cfg(unix)]
        {
            let _ = mmap.advise(memmap2::Advice::Random);
        }
        Self::from_backing(Backing::Mmap(mmap), 0, len)
    }

    pub fn from_bytes(bytes: Vec<u8>) -> Result<Self, DictError> {
        let len = bytes.len();
        Self::from_backing(Backing::Owned(bytes), 0, len)
    }

    fn from_backing(backing: Backing, slice_start: usize, slice_len: usize) -> Result<Self, DictError> {
        let raw = &backing.as_bytes()[slice_start..slice_start + slice_len];
        let header = NdictHeader::from_bytes(raw).ok_or(DictError::InvalidHeader)?;

        let hdr_sz = header.header_size();
        let check = |off: u32, len: u32, elem: usize| -> Result<(), DictError> {
            if len > 0 && (off as usize) < hdr_sz {
                return Err(DictError::Corrupted("section overlaps header"));
            }
            let end = (off as usize)
                .checked_add((len as usize).checked_mul(elem).ok_or(DictError::Corrupted("overflow"))?)
                .ok_or(DictError::Corrupted("overflow"))?;
            if end > raw.len() {
                return Err(DictError::Corrupted("section out of bounds"));
            }
            Ok(())
        };
        check(header.syl_nodes_off, header.syl_nodes_len, SYL_NODE_SIZE)?;
        check(header.t9_nodes_off, header.t9_nodes_len, T9_NODE_SIZE)?;
        check(header.t9_idx_off, header.t9_idx_len, 4)?;
        check(header.postings_off, header.postings_len, POSTING_SIZE)?;
        check(header.syl_seqs_off, header.syl_seqs_len, 2)?;
        check(header.strings_off, header.strings_len, 1)?;
        if (header.flags & FLAG_HAS_LM_IDS) != 0 {
            check(header.lm_ids_off, header.postings_len, 4)?;
        }

        Ok(Self {
            backing,
            header,
            slice_start,
            slice_len,
        })
    }

    #[inline]
    fn raw(&self) -> &[u8] {
        &self.backing.as_bytes()[self.slice_start..self.slice_start + self.slice_len]
    }

    #[inline]
    pub fn entry_count(&self) -> usize {
        self.header.entry_count as usize
    }

    #[inline]
    pub fn header_crc32(&self) -> u32 {
        self.header.crc32
    }

    #[inline]
    pub fn string_slice(&self, word_off: u32, word_len: u16) -> &str {
        let s = self.strings_bytes();
        let start = word_off as usize;
        let end = start.saturating_add(word_len as usize);
        s.get(start..end)
            .and_then(|sl| std::str::from_utf8(sl).ok())
            .unwrap_or("")
    }

    #[inline]
    pub fn is_lm_presorted(&self) -> bool {
        (self.header.flags & crate::format::FLAG_LM_PRESORTED) != 0
    }

    #[inline]
    pub fn has_lm_ids(&self) -> bool {
        (self.header.flags & FLAG_HAS_LM_IDS) != 0
    }

    #[inline]
    pub fn matches_lm(&self, lm_crc32: u32, lm_vocab_count: u32) -> bool {
        self.has_lm_ids()
            && self.header.lm_crc32 == lm_crc32
            && self.header.lm_vocab_count == lm_vocab_count
    }

    #[inline]
    fn lm_ids_bytes(&self) -> &[u8] {
        if !self.has_lm_ids() {
            return &[];
        }
        let o = self.header.lm_ids_off as usize;
        &self.raw()[o..o + self.header.postings_len as usize * 4]
    }

    #[inline]
    fn syl_nodes_bytes(&self) -> &[u8] {
        let o = self.header.syl_nodes_off as usize;
        &self.raw()[o..o + self.header.syl_nodes_len as usize * SYL_NODE_SIZE]
    }

    #[inline]
    fn t9_nodes_bytes(&self) -> &[u8] {
        let o = self.header.t9_nodes_off as usize;
        &self.raw()[o..o + self.header.t9_nodes_len as usize * T9_NODE_SIZE]
    }

    #[inline]
    fn t9_idx_bytes(&self) -> &[u8] {
        let o = self.header.t9_idx_off as usize;
        &self.raw()[o..o + self.header.t9_idx_len as usize * 4]
    }

    #[inline]
    fn postings_bytes(&self) -> &[u8] {
        let o = self.header.postings_off as usize;
        &self.raw()[o..o + self.header.postings_len as usize * POSTING_SIZE]
    }

    #[inline]
    fn syl_seqs_bytes(&self) -> &[u8] {
        let o = self.header.syl_seqs_off as usize;
        &self.raw()[o..o + self.header.syl_seqs_len as usize * 2]
    }

    #[inline]
    fn strings_bytes(&self) -> &[u8] {
        let o = self.header.strings_off as usize;
        &self.raw()[o..o + self.header.strings_len as usize]
    }

    #[inline]
    fn posting_to_ref(&self, p: Posting, lm_word_id: u32) -> DictEntryRef<'_> {
        let s = self.strings_bytes();
        let start = p.word_off as usize;
        let end = start.saturating_add(p.word_len as usize);
        let word = s
            .get(start..end)
            .and_then(|sl| std::str::from_utf8(sl).ok())
            .unwrap_or("");
        DictEntryRef {
            word,
            word_off: p.word_off,
            cost_q1000: p.cost_q1000,
            syl_seq_off: p.syl_seq_off,
            lm_word_id,
        }
    }

    /// Read syllable sequence (`len`, then `len` `SyllableId`s) for a posting.
    #[inline]
    pub fn read_syllables(&self, syl_seq_off: u32, out: &mut Vec<SyllableId>) {
        out.clear();
        let b = self.syl_seqs_bytes();
        let Some(off) = (syl_seq_off as usize).checked_mul(2) else {
            return;
        };
        let Some(hdr_end) = off.checked_add(2) else {
            return;
        };
        if hdr_end > b.len() {
            return;
        }
        let len = u16::from_le_bytes([b[off], b[off + 1]]) as usize;
        if let Some(need) = len.checked_mul(2).and_then(|n| hdr_end.checked_add(n)) {
            if need <= b.len() {
                out.reserve(len);
                let slice = &b[hdr_end..need];
                for chunk in slice.chunks_exact(2) {
                    out.push(SyllableId(u16::from_le_bytes([chunk[0], chunk[1]])));
                }
                return;
            }
        }
        let avail = (b.len() - hdr_end) / 2;
        let count = len.min(avail);
        out.reserve(count);
        for chunk in b[hdr_end..hdr_end + count * 2].chunks_exact(2) {
            out.push(SyllableId(u16::from_le_bytes([chunk[0], chunk[1]])));
        }
    }

    /// Check whether a posting's syllable sequence starts with / matches `syls` at index `k`.
    #[inline]
    pub fn syllable_at(&self, syl_seq_off: u32, idx: usize) -> Option<SyllableId> {
        let b = self.syl_seqs_bytes();
        let off = (syl_seq_off as usize).checked_mul(2)?;
        let hdr_end = off.checked_add(2)?;
        if hdr_end > b.len() {
            return None;
        }
        let len = u16::from_le_bytes([b[off], b[off + 1]]) as usize;
        if idx >= len {
            return None;
        }
        let p = idx.checked_mul(2)?.checked_add(hdr_end)?;
        if p.checked_add(2)? > b.len() {
            return None;
        }
        Some(SyllableId(u16::from_le_bytes([b[p], b[p + 1]])))
    }

    #[inline]
    pub fn syllable_len(&self, syl_seq_off: u32) -> usize {
        let b = self.syl_seqs_bytes();
        let Some(off) = (syl_seq_off as usize).checked_mul(2) else {
            return 0;
        };
        let Some(hdr_end) = off.checked_add(2) else {
            return 0;
        };
        if hdr_end > b.len() {
            return 0;
        }
        let len = u16::from_le_bytes([b[off], b[off + 1]]) as usize;
        len.min((b.len() - hdr_end) / 2)
    }

    /// Step one syllable down the syllable trie (binary search on sorted children).
    #[inline]
    pub fn step_syllable(&self, node_idx: u32, syl: SyllableId) -> Option<u32> {
        let nodes = self.syl_nodes_bytes();
        if node_idx as usize >= self.header.syl_nodes_len as usize {
            return None;
        }
        let node: SylNode = read_syl_node(nodes, node_idx as usize);
        let mut lo = node.child_start as usize;
        let mut hi = lo.saturating_add(node.child_count as usize).min(self.header.syl_nodes_len as usize);
        let target = syl.0;
        while lo < hi {
            let mid = lo + (hi - lo) / 2;
            let mid_id = u16::from_le_bytes([
                nodes[mid * SYL_NODE_SIZE],
                nodes[mid * SYL_NODE_SIZE + 1],
            ]);
            if mid_id == target {
                return Some(mid as u32);
            } else if mid_id < target {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        None
    }

    /// Iterate children of `node_idx` whose `Initial` equals `initial` (for abbreviation matching).
    pub fn step_initial<F: FnMut(u32, SyllableId)>(&self, node_idx: u32, initial: u8, mut f: F) {
        let nodes = self.syl_nodes_bytes();
        if node_idx as usize >= self.header.syl_nodes_len as usize {
            return;
        }
        let node = read_syl_node(nodes, node_idx as usize);
        let start = node.child_start as usize;
        let end = start.saturating_add(node.child_count as usize).min(self.header.syl_nodes_len as usize);
        let target_hi = (initial as u16) << 8;
        let target_end = ((initial as u16) + 1) << 8;
        // Binary search for lower bound of `target_hi`
        let mut lo = start;
        let mut hi = end;
        while lo < hi {
            let mid = lo + (hi - lo) / 2;
            let mid_id = u16::from_le_bytes([
                nodes[mid * SYL_NODE_SIZE],
                nodes[mid * SYL_NODE_SIZE + 1],
            ]);
            if mid_id < target_hi {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        for idx in lo..end {
            let id = u16::from_le_bytes([
                nodes[idx * SYL_NODE_SIZE],
                nodes[idx * SYL_NODE_SIZE + 1],
            ]);
            if id >= target_end {
                break;
            }
            f(idx as u32, SyllableId(id));
        }
    }

    /// Return the number of child syllable edges under `node_idx` (0 for leaves).
    #[inline]
    pub fn syl_child_count(&self, node_idx: u32) -> u16 {
        if node_idx as usize >= self.header.syl_nodes_len as usize {
            return 0;
        }
        read_syl_node(self.syl_nodes_bytes(), node_idx as usize).child_count
    }

    /// Return the number of postings stored directly on syllable node `node_idx`.
    #[inline]
    pub fn syl_post_count(&self, node_idx: u32) -> u32 {
        if node_idx as usize >= self.header.syl_nodes_len as usize {
            return 0;
        }
        read_syl_node(self.syl_nodes_bytes(), node_idx as usize).post_count
    }

    /// Visit postings stored directly on syllable node `node_idx` (sorted best cost first).
    pub fn for_each_syl_posting<'a, F: FnMut(DictEntryRef<'a>) -> bool>(&'a self, node_idx: u32, mut f: F) {
        if node_idx as usize >= self.header.syl_nodes_len as usize {
            return;
        }
        let node = read_syl_node(self.syl_nodes_bytes(), node_idx as usize);
        let posts = self.postings_bytes();
        let lm_ids = self.lm_ids_bytes();
        let has_lm = !lm_ids.is_empty();
        let start = node.post_start as usize;
        let end = start.saturating_add(node.post_count as usize).min(self.header.postings_len as usize);
        for idx in start..end {
            let lm_id = if has_lm {
                let lo = idx * 4;
                u32::from_le_bytes([lm_ids[lo], lm_ids[lo + 1], lm_ids[lo + 2], lm_ids[lo + 3]])
            } else {
                u32::MAX
            };
            let entry = self.posting_to_ref(read_posting(posts, idx), lm_id);
            if !f(entry) {
                break;
            }
        }
    }

    /// Exact lookup by full syllable sequence (returns postings sorted by cost descending).
    pub fn lookup_syllables<'a, F: FnMut(DictEntryRef<'a>) -> bool>(&'a self, syls: &[SyllableId], f: F) {
        if self.header.syl_nodes_len == 0 || syls.is_empty() {
            return;
        }
        let mut cur = 0u32;
        for &s in syls {
            let Some(next) = self.step_syllable(cur, s) else {
                return;
            };
            cur = next;
        }
        self.for_each_syl_posting(cur, f);
    }

    /// O(1) per-digit step in the derived T9 digit trie (`digit` in `b'2'..=b'9'`).
    #[inline]
    pub fn step_t9_digit(&self, node_idx: u32, digit: u8) -> Option<u32> {
        if !(b'2'..=b'9').contains(&digit) || node_idx as usize >= self.header.t9_nodes_len as usize {
            return None;
        }
        let node: T9Node = read_t9_node(self.t9_nodes_bytes(), node_idx as usize);
        let bit = 1u8 << (digit - b'2');
        if (node.child_mask & bit) == 0 {
            return None;
        }
        let rank = (node.child_mask & (bit - 1)).count_ones();
        let next = node.child_start.saturating_add(rank);
        if next < self.header.t9_nodes_len {
            Some(next)
        } else {
            None
        }
    }

    /// Visit postings at T9 node `node_idx` (sorted best cost first).
    pub fn for_each_t9_posting<'a, F: FnMut(DictEntryRef<'a>) -> bool>(&'a self, node_idx: u32, mut f: F) {
        if node_idx as usize >= self.header.t9_nodes_len as usize {
            return;
        }
        let node = read_t9_node(self.t9_nodes_bytes(), node_idx as usize);
        let t9_idx = self.t9_idx_bytes();
        let posts = self.postings_bytes();
        let lm_ids = self.lm_ids_bytes();
        let has_lm = !lm_ids.is_empty();
        let start = node.post_start as usize;
        let end = start.saturating_add(node.post_count as usize).min(self.header.t9_idx_len as usize);
        let max_post = self.header.postings_len as usize;
        for i in start..end {
            let o = i * 4;
            let post_id = u32::from_le_bytes([t9_idx[o], t9_idx[o + 1], t9_idx[o + 2], t9_idx[o + 3]]) as usize;
            if post_id >= max_post {
                continue;
            }
            let lm_id = if has_lm {
                let lo = post_id * 4;
                u32::from_le_bytes([lm_ids[lo], lm_ids[lo + 1], lm_ids[lo + 2], lm_ids[lo + 3]])
            } else {
                u32::MAX
            };
            let entry = self.posting_to_ref(read_posting(posts, post_id), lm_id);
            if !f(entry) {
                break;
            }
        }
    }

    /// Exact lookup by T9 digit string (e.g. `"64426"` -> `"你好"`).
    pub fn lookup_t9_exact<'a, F: FnMut(DictEntryRef<'a>) -> bool>(&'a self, digits: &str, f: F) {
        if self.header.t9_nodes_len == 0 || digits.is_empty() {
            return;
        }
        let mut cur = 0u32;
        for b in digits.bytes() {
            let Some(next) = self.step_t9_digit(cur, b) else {
                return;
            };
            cur = next;
        }
        self.for_each_t9_posting(cur, f);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::compiler::{compile_entries_to_bytes, compile_entries_to_bytes_with_lm, DictEntryInput};
    use crate::format::FLAG_HAS_LM_IDS;
    use nona_pinyin::syllable::encode_pinyin_sequence;

    #[test]
    fn warm_hot_pages_only_advises_unix_mmaps() {
        let data = compile_entries_to_bytes(&[DictEntryInput {
            word: "你好".into(),
            syllables: encode_pinyin_sequence("ni'hao").unwrap(),
            log10_prob: -0.5,
        }]).unwrap();
        let file = std::env::temp_dir().join(format!("warm-{}.ndict", std::process::id()));
        std::fs::write(&file, &data).unwrap();
        let bytes = NdictView::from_file(&file).unwrap().warm_hot_pages();
        std::fs::remove_file(file).unwrap();
        assert_eq!(bytes > 0, cfg!(unix));
        assert_eq!(NdictView::from_bytes(data).unwrap().warm_hot_pages(), 0);
    }

    #[test]
    fn test_ndict_header_and_integrity_rejects_malformed_inputs() {
        let entries = vec![DictEntryInput {
            word: "你好".into(),
            syllables: encode_pinyin_sequence("ni'hao").unwrap(),
            log10_prob: -0.5,
        }];

        // 1. v1 header with FLAG_HAS_LM_IDS set must be rejected
        let mut v1 = compile_entries_to_bytes(&entries).unwrap();
        let old_flags = u32::from_le_bytes(v1[12..16].try_into().unwrap());
        v1[12..16].copy_from_slice(&(old_flags | FLAG_HAS_LM_IDS).to_le_bytes());
        assert!(NdictView::from_bytes(v1).is_err());

        // 2. v2 with out-of-range lm_word_id must fail validate_integrity
        let mut v2 = compile_entries_to_bytes_with_lm(
            &entries,
            0x1234_5678,
            100,
            &|_| 42u32,
            &|_, _| 0i32,
        )
        .unwrap();
        let valid_v2 = NdictView::from_bytes(v2.clone()).unwrap();
        assert!(valid_v2.validate_integrity().is_ok());

        let lm_ids_off = u32::from_le_bytes(v2[76..80].try_into().unwrap()) as usize;
        v2[lm_ids_off..lm_ids_off + 4].copy_from_slice(&500u32.to_le_bytes());
        let bad_lm = NdictView::from_bytes(v2).unwrap();
        assert!(bad_lm.validate_integrity().is_err());

        // 3. Invalid UTF-8 bytes in string pool must fail validate_integrity
        let mut bad_utf8 = compile_entries_to_bytes(&entries).unwrap();
        let strings_off = u32::from_le_bytes(bad_utf8[60..64].try_into().unwrap()) as usize;
        bad_utf8[strings_off] = 0xFF;
        let bad_str_view = NdictView::from_bytes(bad_utf8).unwrap();
        assert!(bad_str_view.validate_integrity().is_err());
    }
}
