use std::cmp::Ordering;
use std::fs::File;
use std::path::Path;
use memmap2::Mmap;
use crate::format::{
    unpack_bigram, unpack_trigram, NlmHeader, BI_BOW_BINS, BI_PROB_BINS, CODEBOOK_BYTES,
    HEADER_SIZE, JUMP_TABLE_BYTES, NONE_WORD, TRI_PROB_BINS, WORD_ID_MASK,
};
use crate::LmError;

#[derive(Copy, Clone, Eq, PartialEq, Hash, Debug)]
pub struct LmState {
    pub prev2: u32,
    pub prev1: u32,
}

impl LmState {
    pub const EMPTY: LmState = LmState {
        prev2: NONE_WORD,
        prev1: NONE_WORD,
    };

    #[inline]
    pub const fn bos(bos_id: u32) -> Self {
        Self {
            prev2: NONE_WORD,
            prev1: bos_id,
        }
    }

    #[inline]
    pub const fn advance(self, word_id: u32) -> Self {
        Self {
            prev2: self.prev1,
            prev1: word_id,
        }
    }
}

/// Pre-resolved LM context slices for one surviving Viterbi beam state `(prev2, prev1)`.
///
/// Computed once per surviving beam node (~24x/col) instead of repeating `find_bigram(prev2, prev1)`,
/// `trigram_parent_rank`, and `unigram_info(prev1)` across every outgoing word edge (~2000x/col).
#[derive(Copy, Clone, Debug)]
pub struct PreparedLmState {
    pub prev1: u32,
    pub tri_start: u32,
    pub tri_end: u32,
    pub bi_start: u32,
    pub bi_end: u32,
    pub tri_bow_q1000: i32,
    pub bi_bow_q1000: i32,
    /// Exact upper bound on any 3-gram or 2-gram hit score from this state (`i32::MIN / 4` if none).
    pub max_hit_q1000: i32,
}

impl PreparedLmState {
    pub const EMPTY: Self = Self {
        prev1: NONE_WORD,
        tri_start: 0,
        tri_end: 0,
        bi_start: 0,
        bi_end: 0,
        tri_bow_q1000: 0,
        bi_bow_q1000: 0,
        max_hit_q1000: i32::MIN / 4,
    };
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

/// Zero-copy read-only `.nlm` language model view.
pub struct NlmView {
    backing: Backing,
    header: NlmHeader,
    bi_prob_cb: [i16; BI_PROB_BINS],
    bi_bow_cb: [i16; BI_BOW_BINS],
    tri_prob_cb: [i16; TRI_PROB_BINS],
    max_bi_prob: i32,
    max_tri_prob: i32,
    jump: [u32; 257],
}

impl NlmView {
    pub fn warm_hot_pages(&self) -> usize {
        #[cfg(unix)]
        if let Backing::Mmap(mmap) = &self.backing {
            const MIB: usize = 1024 * 1024;
            let h = &self.header;
            let bigrams = h.bigram_count as usize;
            let words = bigrams.div_ceil(64);
            let bitmap = (words * 8).min(2 * MIB);
            // Section bounds are checked by from_backing.
            let advise = |off: u32, len: usize| {
                if len > 0 && mmap.advise_range(memmap2::Advice::WillNeed, off as usize, len).is_ok() {
                    len
                } else {
                    0
                }
            };
            return advise(h.unigrams_off, (h.vocab_count as usize * 8 + 4).min(8 * MIB))
                + advise(h.bigrams_off, (bigrams * 4).min(4 * MIB))
                + advise(h.tri_bitmap_off, bitmap)
                + advise(h.tri_rank_off, ((words + 1) * 4).min(2 * MIB - bitmap));
        }
        0
    }

    pub fn from_file(path: impl AsRef<Path>) -> Result<Self, LmError> {
        let file = File::open(path)?;
        // SAFETY: `.nlm` files are immutable read-only compiled language models.
        let mmap = unsafe { Mmap::map(&file)? };
        #[cfg(unix)]
        {
            let _ = mmap.advise(memmap2::Advice::Random);
        }
        Self::from_backing(Backing::Mmap(mmap))
    }

    /// Map directly from an uncompressed APK asset FD slice.
    ///
    /// # Safety
    /// Underlying file region must remain immutable.
    pub unsafe fn from_file_slice(file: &File, offset: u64, len: usize) -> Result<Self, LmError> {
        let file_len = file.metadata()?.len();
        let end = offset.checked_add(len as u64).ok_or(LmError::InvalidHeader)?;
        if len == 0 || end > file_len {
            return Err(LmError::Corrupted("file slice out of bounds"));
        }
        let mmap = memmap2::MmapOptions::new().offset(offset).len(len).map(file)?;
        #[cfg(unix)]
        {
            let _ = mmap.advise(memmap2::Advice::Random);
        }
        Self::from_backing(Backing::Mmap(mmap))
    }

    pub fn from_bytes(bytes: Vec<u8>) -> Result<Self, LmError> {
        Self::from_backing(Backing::Owned(bytes))
    }

    fn from_backing(backing: Backing) -> Result<Self, LmError> {
        let raw = backing.as_bytes();
        let header = NlmHeader::from_bytes(raw).ok_or(LmError::InvalidHeader)?;

        let mut bi_prob_cb = [0i16; BI_PROB_BINS];
        let mut bi_bow_cb = [0i16; BI_BOW_BINS];
        let mut tri_prob_cb = [0i16; TRI_PROB_BINS];
        let mut off = HEADER_SIZE;
        for v in &mut bi_prob_cb {
            *v = i16::from_le_bytes([raw[off], raw[off + 1]]);
            off += 2;
        }
        for v in &mut bi_bow_cb {
            *v = i16::from_le_bytes([raw[off], raw[off + 1]]);
            off += 2;
        }
        for v in &mut tri_prob_cb {
            *v = i16::from_le_bytes([raw[off], raw[off + 1]]);
            off += 2;
        }
        debug_assert_eq!(off, HEADER_SIZE + CODEBOOK_BYTES);

        let mut jump = [0u32; 257];
        for v in &mut jump {
            *v = u32::from_le_bytes([raw[off], raw[off + 1], raw[off + 2], raw[off + 3]]);
            off += 4;
        }
        debug_assert_eq!(off, HEADER_SIZE + CODEBOOK_BYTES + JUMP_TABLE_BYTES);

        // Bounds validate key sections
        let v_cnt = header.vocab_count as usize;
        let b_cnt = header.bigram_count as usize;
        let tp_cnt = header.tri_parent_count as usize;
        let t_cnt = header.trigram_count as usize;
        let p_cnt = header.predict_count as usize;
        let check = |start: u32, bytes: usize| -> Result<(), LmError> {
            let end = (start as usize)
                .checked_add(bytes)
                .ok_or(LmError::Corrupted("overflow"))?;
            if end > raw.len() {
                return Err(LmError::Corrupted("section out of bounds"));
            }
            Ok(())
        };
        check(header.word_offsets_off, (v_cnt + 1) * 4)?;
        check(header.unigrams_off, v_cnt * 8 + 4)?;
        check(header.bigrams_off, b_cnt * 4)?;
        let bm_words = b_cnt.div_ceil(64);
        check(header.tri_bitmap_off, bm_words * 8)?;
        check(header.tri_rank_off, (bm_words + 1) * 4)?;
        check(header.tri_starts_off, (tp_cnt + 1) * 4)?;
        check(header.trigrams_off, t_cnt * 3)?;
        check(header.predict_offsets_off, (v_cnt + 1) * 4)?;
        check(header.predict_targets_off, p_cnt * 4)?;

        let max_bi_prob = bi_prob_cb.iter().copied().max().unwrap_or(0) as i32;
        let max_tri_prob = tri_prob_cb.iter().copied().max().unwrap_or(0) as i32;

        Ok(Self {
            backing,
            header,
            bi_prob_cb,
            bi_bow_cb,
            tri_prob_cb,
            max_bi_prob,
            max_tri_prob,
            jump,
        })
    }

    #[inline]
    fn raw(&self) -> &[u8] {
        self.backing.as_bytes()
    }

    #[inline]
    pub fn header_crc32(&self) -> u32 {
        self.header.crc32
    }

    #[inline]
    pub fn vocab_count(&self) -> u32 {
        self.header.vocab_count
    }

    #[inline]
    pub fn unk_id(&self) -> u32 {
        self.header.unk_id
    }

    pub fn unk_prob_q1000(&self) -> i32 {
        self.header.unk_prob_q1000
    }

    #[inline]
    pub fn bos_id(&self) -> u32 {
        self.header.bos_id
    }

    #[inline]
    pub fn eos_id(&self) -> u32 {
        self.header.eos_id
    }

    #[inline]
    pub fn bos_state(&self) -> LmState {
        LmState::bos(self.header.bos_id)
    }

    #[inline]
    fn read_u32_at(&self, byte_off: usize) -> u32 {
        let r = self.raw();
        u32::from_le_bytes([r[byte_off], r[byte_off + 1], r[byte_off + 2], r[byte_off + 3]])
    }

    #[inline]
    fn read_u64_at(&self, byte_off: usize) -> u64 {
        let r = self.raw();
        u64::from_le_bytes([
            r[byte_off], r[byte_off + 1], r[byte_off + 2], r[byte_off + 3],
            r[byte_off + 4], r[byte_off + 5], r[byte_off + 6], r[byte_off + 7],
        ])
    }

    #[inline]
    pub fn word_str(&self, word_id: u32) -> &str {
        if word_id >= self.header.vocab_count {
            return "";
        }
        let off_base = self.header.word_offsets_off as usize;
        let s_start = self.read_u32_at(off_base + word_id as usize * 4) as usize;
        let s_end = self.read_u32_at(off_base + (word_id as usize + 1) * 4) as usize;
        let bytes_base = self.header.word_bytes_off as usize;
        let slice = self
            .raw()
            .get(bytes_base.saturating_add(s_start)..bytes_base.saturating_add(s_end))
            .unwrap_or(&[]);
        std::str::from_utf8(slice).unwrap_or("")
    }

    /// Look up UTF-8 word in sorted vocab via 256-way jump table + binary search (~25-60 ns).
    pub fn word_id(&self, word: &str) -> Option<u32> {
        let wb = word.as_bytes();
        if wb.is_empty() {
            return None;
        }
        let b0 = wb[0] as usize;
        let mut lo = self.jump[b0] as usize;
        let mut hi = self.jump[b0 + 1] as usize;
        let off_base = self.header.word_offsets_off as usize;
        let bytes_base = self.header.word_bytes_off as usize;
        let raw = self.raw();
        while lo < hi {
            let mid = lo + (hi - lo) / 2;
            let o = off_base + mid * 4;
            let s0 = u32::from_le_bytes([raw[o], raw[o + 1], raw[o + 2], raw[o + 3]]) as usize;
            let s1 = u32::from_le_bytes([raw[o + 4], raw[o + 5], raw[o + 6], raw[o + 7]]) as usize;
            let Some(cand) = raw.get(bytes_base.saturating_add(s0)..bytes_base.saturating_add(s1)) else {
                return None;
            };
            match cand.cmp(wb) {
                Ordering::Equal => return Some(mid as u32),
                Ordering::Less => lo = mid + 1,
                Ordering::Greater => hi = mid,
            }
        }
        None
    }

    #[inline]
    pub fn word_id_or_unk(&self, word: &str) -> u32 {
        self.word_id(word).unwrap_or(self.header.unk_id)
    }

    /// Read `(prob_q1000, bow_q1000, bi_start, bi_end)` for unigram `w`.
    #[inline]
    fn unigram_info(&self, w: u32) -> (i32, i32, u32, u32) {
        if w >= self.header.vocab_count {
            return (self.header.unk_prob_q1000, 0, 0, 0);
        }
        let r = self.raw();
        let o = self.header.unigrams_off as usize + w as usize * 8;
        let prob = i16::from_le_bytes([r[o], r[o + 1]]) as i32;
        let bow = i16::from_le_bytes([r[o + 2], r[o + 3]]) as i32;
        let bi_start = u32::from_le_bytes([r[o + 4], r[o + 5], r[o + 6], r[o + 7]]);
        // Next entry's bi_start (at offset +12 for non-last, or sentinel u32 at offset +8 for last)
        let bi_end = if w + 1 < self.header.vocab_count {
            let o2 = o + 8;
            u32::from_le_bytes([r[o2 + 4], r[o2 + 5], r[o2 + 6], r[o2 + 7]])
        } else {
            let sentinel_off = self.header.unigrams_off as usize + self.header.vocab_count as usize * 8;
            u32::from_le_bytes([
                r[sentinel_off],
                r[sentinel_off + 1],
                r[sentinel_off + 2],
                r[sentinel_off + 3],
            ])
        };
        (prob, bow, bi_start, bi_end)
    }

    /// Binary search bigram `(w1, w2)` -> returns `(bigram_idx, packed_u32)`.
    #[inline]
    fn find_bigram(&self, w1: u32, w2: u32) -> Option<(u32, u32)> {
        if w1 >= self.header.vocab_count || w2 >= self.header.vocab_count {
            return None;
        }
        let (_, _, mut lo, mut hi) = self.unigram_info(w1);
        let base = self.header.bigrams_off as usize;
        let raw = self.raw();
        while lo < hi {
            let mid = lo + (hi - lo) / 2;
            let o = base + mid as usize * 4;
            let packed = u32::from_le_bytes([raw[o], raw[o + 1], raw[o + 2], raw[o + 3]]);
            let mid_w2 = packed & WORD_ID_MASK;
            if mid_w2 == w2 {
                return Some((mid, packed));
            } else if mid_w2 < w2 {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        None
    }

    /// O(1) rank of bigram `bi_idx` among bigrams with `has_trigram == true`.
    #[inline]
    fn trigram_parent_rank(&self, bi_idx: u32) -> u32 {
        let word_idx = (bi_idx >> 6) as usize;
        let bit_idx = bi_idx & 63;
        let block_rank = self.read_u32_at(self.header.tri_rank_off as usize + word_idx * 4);
        let mask = if bit_idx == 0 { 0 } else { (1u64 << bit_idx) - 1 };
        let bm = self.read_u64_at(self.header.tri_bitmap_off as usize + word_idx * 8);
        block_rank + (bm & mask).count_ones()
    }

    /// Binary search trigram `(parent_rank, w3)` -> `prob_q1000`.
    #[inline]
    fn find_trigram(&self, bi_idx: u32, w3: u32) -> Option<i32> {
        let rank = self.trigram_parent_rank(bi_idx) as usize;
        if rank >= self.header.tri_parent_count as usize {
            return None;
        }
        let ts_base = self.header.tri_starts_off as usize;
        let mut lo = self
            .read_u32_at(ts_base + rank * 4)
            .min(self.header.trigram_count);
        let mut hi = self
            .read_u32_at(ts_base + (rank + 1) * 4)
            .min(self.header.trigram_count);
        let tri_base = self.header.trigrams_off as usize;
        let raw = self.raw();
        while lo < hi {
            let mid = lo + (hi - lo) / 2;
            let o = tri_base + mid as usize * 3;
            let (mid_w3, prob_idx) = unpack_trigram([raw[o], raw[o + 1], raw[o + 2]]);
            if mid_w3 == w3 {
                return Some(self.tri_prob_cb[prob_idx] as i32);
            } else if mid_w3 < w3 {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        None
    }

    /// Pre-resolve trigram and bigram slices + backoff weights for `state = (prev2, prev1)`.
    pub fn prepare_state(&self, state: LmState) -> PreparedLmState {
        let mut tri_start = 0u32;
        let mut tri_end = 0u32;
        let mut tri_bow_q1000 = 0i32;

        if state.prev2 != NONE_WORD && state.prev1 != NONE_WORD {
            if let Some((bi_idx, packed)) = self.find_bigram(state.prev2, state.prev1) {
                let (_, _, bow_idx, has_tri) = unpack_bigram(packed);
                tri_bow_q1000 = self.bi_bow_cb[bow_idx] as i32;
                if has_tri {
                    let rank = self.trigram_parent_rank(bi_idx) as usize;
                    if rank < self.header.tri_parent_count as usize {
                        let ts_base = self.header.tri_starts_off as usize;
                        tri_start = self
                            .read_u32_at(ts_base + rank * 4)
                            .min(self.header.trigram_count);
                        tri_end = self
                            .read_u32_at(ts_base + (rank + 1) * 4)
                            .min(self.header.trigram_count);
                    }
                }
            }
        }

        let mut bi_start = 0u32;
        let mut bi_end = 0u32;
        let mut bi_bow_q1000 = tri_bow_q1000;
        if state.prev1 != NONE_WORD && state.prev1 < self.header.vocab_count {
            let (_, bow1, bs, be) = self.unigram_info(state.prev1);
            bi_start = bs.min(self.header.bigram_count);
            bi_end = be.min(self.header.bigram_count);
            bi_bow_q1000 = tri_bow_q1000 + bow1;
        }

        let mut max_hit_q1000 = i32::MIN / 4;
        if tri_start < tri_end {
            max_hit_q1000 = max_hit_q1000.max(self.max_tri_prob);
        }
        if bi_start < bi_end {
            max_hit_q1000 = max_hit_q1000.max(tri_bow_q1000 + self.max_bi_prob);
        }

        PreparedLmState {
            prev1: state.prev1,
            tri_start,
            tri_end,
            bi_start,
            bi_end,
            tri_bow_q1000,
            bi_bow_q1000,
            max_hit_q1000,
        }
    }

    /// Exact Kneser-Ney backoff score using a `PreparedLmState` and monotonically non-decreasing `w` queries.
    ///
    /// Advances `tri_lo` / `bi_lo` to the lower bound for `w` via galloping + binary search so sequential
    /// sorted edges stay L1-cache-resident and touch each bigram/trigram array once.
    /// Bit-for-bit identical to `self.score(state, w).0`.
    #[inline]
    pub fn score_prepared_monotonic(
        &self,
        prep: &PreparedLmState,
        w: u32,
        w_uni_q1000: i32,
        tri_lo: &mut u32,
        bi_lo: &mut u32,
    ) -> i32 {
        if w >= self.header.vocab_count {
            return prep.bi_bow_q1000 + w_uni_q1000;
        }
        let raw = self.raw();

        // 1. Try 3-gram (prev2, prev1, w)
        if *tri_lo < prep.tri_end {
            let tri_base = self.header.trigrams_off as usize;
            let mut lo = *tri_lo;
            let end = prep.tri_end;
            // Gallop forward from `lo` to bracket `w`
            let mut step = 1u32;
            let mut hi = lo;
            loop {
                let o = tri_base + hi as usize * 3;
                let (mw, pidx) = unpack_trigram([raw[o], raw[o + 1], raw[o + 2]]);
                if mw == w {
                    *tri_lo = hi;
                    return self.tri_prob_cb[pidx] as i32;
                }
                if mw > w {
                    break;
                }
                lo = hi + 1;
                if lo >= end {
                    *tri_lo = end;
                    hi = end;
                    break;
                }
                hi = lo.saturating_add(step).min(end - 1);
                step = step.saturating_mul(2);
            }
            if lo < hi {
                let mut l = lo;
                let mut r = hi;
                while l < r {
                    let mid = l + ((r - l) >> 1);
                    let o = tri_base + mid as usize * 3;
                    let (mw, pidx) = unpack_trigram([raw[o], raw[o + 1], raw[o + 2]]);
                    if mw == w {
                        *tri_lo = mid;
                        return self.tri_prob_cb[pidx] as i32;
                    } else if mw < w {
                        l = mid + 1;
                    } else {
                        r = mid;
                    }
                }
                *tri_lo = l;
            } else if lo < end {
                *tri_lo = lo;
            }
        }

        // 2. Try 2-gram (prev1, w)
        if *bi_lo < prep.bi_end {
            let bi_base = self.header.bigrams_off as usize;
            let mut lo = *bi_lo;
            let end = prep.bi_end;
            let mut step = 1u32;
            let mut hi = lo;
            loop {
                let o = bi_base + hi as usize * 4;
                let packed = u32::from_le_bytes([raw[o], raw[o + 1], raw[o + 2], raw[o + 3]]);
                let mw = packed & WORD_ID_MASK;
                if mw == w {
                    *bi_lo = hi;
                    let (_, prob_idx, _, _) = unpack_bigram(packed);
                    return prep.tri_bow_q1000 + self.bi_prob_cb[prob_idx] as i32;
                }
                if mw > w {
                    break;
                }
                lo = hi + 1;
                if lo >= end {
                    *bi_lo = end;
                    hi = end;
                    break;
                }
                hi = lo.saturating_add(step).min(end - 1);
                step = step.saturating_mul(2);
            }
            if lo < hi {
                let mut l = lo;
                let mut r = hi;
                while l < r {
                    let mid = l + ((r - l) >> 1);
                    let o = bi_base + mid as usize * 4;
                    let packed = u32::from_le_bytes([raw[o], raw[o + 1], raw[o + 2], raw[o + 3]]);
                    let mw = packed & WORD_ID_MASK;
                    if mw == w {
                        *bi_lo = mid;
                        let (_, prob_idx, _, _) = unpack_bigram(packed);
                        return prep.tri_bow_q1000 + self.bi_prob_cb[prob_idx] as i32;
                    } else if mw < w {
                        l = mid + 1;
                    } else {
                        r = mid;
                    }
                }
                *bi_lo = l;
            } else if lo < end {
                *bi_lo = lo;
            }
        }

        // 3. Fall back to pre-fetched 1-gram (w)
        prep.bi_bow_q1000 + w_uni_q1000
    }

    /// Exact Kneser-Ney backoff score using a `PreparedLmState` for a single unordered query `w`.
    #[inline]
    pub fn score_prepared(&self, prep: &PreparedLmState, w: u32, w_uni_q1000: i32) -> i32 {
        let mut tri_lo = prep.tri_start;
        let mut bi_lo = prep.bi_start;
        self.score_prepared_monotonic(prep, w, w_uni_q1000, &mut tri_lo, &mut bi_lo)
    }

    /// Exact Kneser-Ney backoff score in `log10 * 1000` units.
    pub fn score(&self, state: LmState, w: u32) -> (i32, LmState) {
        let next_state = state.advance(w);
        let mut backoff_acc = 0i32;

        // 1. Try 3-gram (prev2, prev1, w)
        if state.prev2 != NONE_WORD && state.prev1 != NONE_WORD {
            if let Some((bi_idx, packed)) = self.find_bigram(state.prev2, state.prev1) {
                let (_, _, bow_idx, has_tri) = unpack_bigram(packed);
                if has_tri {
                    if let Some(tri_p) = self.find_trigram(bi_idx, w) {
                        return (tri_p, next_state);
                    }
                }
                backoff_acc += self.bi_bow_cb[bow_idx] as i32;
            }
        }

        // 2. Try 2-gram (prev1, w)
        if state.prev1 != NONE_WORD {
            if let Some((_, packed)) = self.find_bigram(state.prev1, w) {
                let (_, prob_idx, _, _) = unpack_bigram(packed);
                return (backoff_acc + self.bi_prob_cb[prob_idx] as i32, next_state);
            }
            let (_, bow1, _, _) = self.unigram_info(state.prev1);
            backoff_acc += bow1;
        }

        // 3. Fall back to 1-gram (w)
        let (uni_p, _, _, _) = self.unigram_info(w);
        (backoff_acc + uni_p, next_state)
    }

    /// Score unigram log10*1000 directly.
    #[inline]
    pub fn unigram_score(&self, w: u32) -> i32 {
        self.unigram_info(w).0
    }

    /// Return Top-K predicted next words following `prev_word`.
    /// Filters out special tokens and pure punctuation, and falls back to scanning `w1`'s
    /// bigram slice when precomputed `predict_offsets` is empty or depleted after filtering.
    pub fn predict_next<'a>(&'a self, prev_word: &str, limit: usize) -> Vec<&'a str> {
        if limit == 0 {
            return Vec::new();
        }
        let Some(w1) = self.word_id(prev_word) else {
            return Vec::new();
        };
        let mut out: Vec<&'a str> = Vec::with_capacity(limit);

        // 1. Fast path: precomputed top-K prediction slice
        let off_base = self.header.predict_offsets_off as usize;
        let start = self.read_u32_at(off_base + w1 as usize * 4) as usize;
        let end = self.read_u32_at(off_base + (w1 as usize + 1) * 4) as usize;
        let tgt_base = self.header.predict_targets_off as usize;
        for pos in start..end {
            let w2 = self.read_u32_at(tgt_base + pos * 4);
            let s = self.word_str(w2);
            if is_predictable_token(s) && !out.contains(&s) {
                out.push(s);
                if out.len() >= limit {
                    return out;
                }
            }
        }

        // 2. Fallback: scan `w1`'s sorted bigram range (covers mid/tail words not in `predict_targets`
        //    and replenishes slots when punctuation dominated the precomputed top-K).
        let (_, _, bi_start, bi_end) = self.unigram_info(w1);
        if bi_end > bi_start {
            let total = (bi_end - bi_start) as usize;
            let scan_len = total.min(4096);
            let base = self.header.bigrams_off as usize;
            let raw = self.raw();
            let mut ranked: Vec<(i32, i16, &'a str)> = Vec::with_capacity(scan_len.min(64));
            for i in 0..scan_len {
                let o = base + (bi_start as usize + i) * 4;
                let packed = u32::from_le_bytes([raw[o], raw[o + 1], raw[o + 2], raw[o + 3]]);
                let (w2, prob_idx, _, _) = unpack_bigram(packed);
                let bi_p = self.bi_prob_cb[prob_idx];
                if bi_p < -4500 {
                    continue;
                }
                let s = self.word_str(w2);
                if is_predictable_token(s) && !out.contains(&s) {
                    let w2_uni = self.unigram_info(w2).0 as i16;
                    let score = crate::compiler::predict_rank_score(bi_p, w2_uni, s);
                    ranked.push((score, bi_p, s));
                }
            }
            ranked.sort_unstable_by(|a, b| {
                b.0.cmp(&a.0)
                    .then_with(|| b.1.cmp(&a.1))
                    .then_with(|| a.2.cmp(&b.2))
            });
            for (_, _, s) in ranked {
                if !out.contains(&s) {
                    out.push(s);
                    if out.len() >= limit {
                        break;
                    }
                }
            }
        }
        out
    }
}

#[inline]
fn is_predictable_token(s: &str) -> bool {
    if s.is_empty() || s == "</s>" || s == "<s>" || s == "<unk>" {
        return false;
    }
    s.chars().any(|c| {
        c.is_ascii_alphanumeric()
            || matches!(
                c as u32,
                0x4E00..=0x9FFF | 0x3400..=0x4DBF | 0x20000..=0x2A6DF
            )
    })
}
