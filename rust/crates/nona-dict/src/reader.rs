use std::fs::File;
use std::path::Path;
use memmap2::Mmap;
use nona_pinyin::SyllableId;
use crate::format::{
    read_posting, read_syl_node, read_t9_node, NdictHeader, Posting, SylNode, T9Node,
    HEADER_SIZE, POSTING_SIZE, SYL_NODE_SIZE, T9_NODE_SIZE,
};
use crate::DictError;

#[derive(Copy, Clone, Debug)]
pub struct DictEntryRef<'a> {
    pub word: &'a str,
    pub cost_q1000: i16,
    pub syl_seq_off: u32,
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
    pub fn from_file(path: impl AsRef<Path>) -> Result<Self, DictError> {
        let file = File::open(path)?;
        // SAFETY: `.ndict` files are immutable compiled artifacts opened read-only.
        let mmap = unsafe { Mmap::map(&file)? };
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
        if raw.len() < HEADER_SIZE {
            return Err(DictError::InvalidHeader);
        }
        let actual_crc = crc32fast::hash(&raw[HEADER_SIZE..]);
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
        for i in 0..post_n {
            let p = read_posting(posts, i);
            let w_end = (p.word_off as usize).saturating_add(p.word_len as usize);
            if w_end > str_n || (p.syl_seq_off as usize) >= seq_n {
                return Err(DictError::Corrupted("posting string/syllable offset out of bounds"));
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
        Self::from_backing(Backing::Mmap(mmap), 0, len)
    }

    pub fn from_bytes(bytes: Vec<u8>) -> Result<Self, DictError> {
        let len = bytes.len();
        Self::from_backing(Backing::Owned(bytes), 0, len)
    }

    fn from_backing(backing: Backing, slice_start: usize, slice_len: usize) -> Result<Self, DictError> {
        let raw = &backing.as_bytes()[slice_start..slice_start + slice_len];
        let header = NdictHeader::from_bytes(raw).ok_or(DictError::InvalidHeader)?;

        let check = |off: u32, len: u32, elem: usize| -> Result<(), DictError> {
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
    pub fn is_lm_presorted(&self) -> bool {
        (self.header.flags & crate::format::FLAG_LM_PRESORTED) != 0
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
    fn posting_to_ref(&self, p: Posting) -> DictEntryRef<'_> {
        let s = self.strings_bytes();
        let start = p.word_off as usize;
        let end = start.saturating_add(p.word_len as usize);
        let word = s
            .get(start..end)
            .and_then(|sl| std::str::from_utf8(sl).ok())
            .unwrap_or("");
        DictEntryRef {
            word,
            cost_q1000: p.cost_q1000,
            syl_seq_off: p.syl_seq_off,
        }
    }

    /// Read syllable sequence (`len`, then `len` `SyllableId`s) for a posting.
    pub fn read_syllables(&self, syl_seq_off: u32, out: &mut Vec<SyllableId>) {
        out.clear();
        let b = self.syl_seqs_bytes();
        let off = syl_seq_off as usize * 2;
        if off + 2 > b.len() {
            return;
        }
        let len = u16::from_le_bytes([b[off], b[off + 1]]) as usize;
        for i in 0..len {
            let p = off + 2 + i * 2;
            if p + 2 <= b.len() {
                out.push(SyllableId(u16::from_le_bytes([b[p], b[p + 1]])));
            }
        }
    }

    /// Check whether a posting's syllable sequence starts with / matches `syls` at index `k`.
    #[inline]
    pub fn syllable_at(&self, syl_seq_off: u32, idx: usize) -> Option<SyllableId> {
        let b = self.syl_seqs_bytes();
        let off = syl_seq_off as usize * 2;
        if off + 2 > b.len() {
            return None;
        }
        let len = u16::from_le_bytes([b[off], b[off + 1]]) as usize;
        if idx >= len {
            return None;
        }
        let p = off + 2 + idx * 2;
        if p + 2 > b.len() {
            return None;
        }
        Some(SyllableId(u16::from_le_bytes([b[p], b[p + 1]])))
    }

    #[inline]
    pub fn syllable_len(&self, syl_seq_off: u32) -> usize {
        let b = self.syl_seqs_bytes();
        let off = syl_seq_off as usize * 2;
        if off + 2 > b.len() {
            return 0;
        }
        u16::from_le_bytes([b[off], b[off + 1]]) as usize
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
    pub fn for_each_syl_posting<F: FnMut(DictEntryRef<'_>) -> bool>(&self, node_idx: u32, mut f: F) {
        if node_idx as usize >= self.header.syl_nodes_len as usize {
            return;
        }
        let node = read_syl_node(self.syl_nodes_bytes(), node_idx as usize);
        let posts = self.postings_bytes();
        let start = node.post_start as usize;
        let end = start.saturating_add(node.post_count as usize).min(self.header.postings_len as usize);
        for idx in start..end {
            let entry = self.posting_to_ref(read_posting(posts, idx));
            if !f(entry) {
                break;
            }
        }
    }

    /// Exact lookup by full syllable sequence (returns postings sorted by cost descending).
    pub fn lookup_syllables<F: FnMut(DictEntryRef<'_>) -> bool>(&self, syls: &[SyllableId], f: F) {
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
    pub fn for_each_t9_posting<F: FnMut(DictEntryRef<'_>) -> bool>(&self, node_idx: u32, mut f: F) {
        if node_idx as usize >= self.header.t9_nodes_len as usize {
            return;
        }
        let node = read_t9_node(self.t9_nodes_bytes(), node_idx as usize);
        let t9_idx = self.t9_idx_bytes();
        let posts = self.postings_bytes();
        let start = node.post_start as usize;
        let end = start.saturating_add(node.post_count as usize).min(self.header.t9_idx_len as usize);
        let max_post = self.header.postings_len as usize;
        for i in start..end {
            let o = i * 4;
            let post_id = u32::from_le_bytes([t9_idx[o], t9_idx[o + 1], t9_idx[o + 2], t9_idx[o + 3]]) as usize;
            if post_id >= max_post {
                continue;
            }
            let entry = self.posting_to_ref(read_posting(posts, post_id));
            if !f(entry) {
                break;
            }
        }
    }

    /// Exact lookup by T9 digit string (e.g. `"64426"` -> `"你好"`).
    pub fn lookup_t9_exact<F: FnMut(DictEntryRef<'_>) -> bool>(&self, digits: &str, f: F) {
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
