//! Binary layout for `.nlm` v1 (little-endian, zero-copy mmap).

pub const NLM_MAGIC: [u8; 8] = *b"NONALM01";
pub const HEADER_SIZE: usize = 96;

pub const BI_PROB_BINS: usize = 64;
pub const BI_BOW_BINS: usize = 64;
pub const TRI_PROB_BINS: usize = 32;
pub const CODEBOOK_BYTES: usize = (BI_PROB_BINS + BI_BOW_BINS + TRI_PROB_BINS) * 2;
pub const JUMP_TABLE_BYTES: usize = 257 * 4;

pub const WORD_ID_MASK: u32 = (1 << 19) - 1; // 524,287 max vocab words
pub const NONE_WORD: u32 = u32::MAX;

#[derive(Copy, Clone, Debug)]
pub struct NlmHeader {
    pub magic: [u8; 8],
    pub crc32: u32,
    pub flags: u32,
    pub vocab_count: u32,
    pub bigram_count: u32,
    pub tri_parent_count: u32,
    pub trigram_count: u32,
    pub predict_count: u32,
    pub unk_id: u32,
    pub bos_id: u32,
    pub eos_id: u32,
    pub unk_prob_q1000: i32,
    pub word_offsets_off: u32,
    pub word_bytes_off: u32,
    pub unigrams_off: u32,
    pub bigrams_off: u32,
    pub tri_bitmap_off: u32,
    pub tri_rank_off: u32,
    pub tri_starts_off: u32,
    pub trigrams_off: u32,
    pub predict_offsets_off: u32,
    pub predict_targets_off: u32,
}

impl NlmHeader {
    pub fn to_bytes(&self) -> [u8; HEADER_SIZE] {
        let mut b = [0u8; HEADER_SIZE];
        b[0..8].copy_from_slice(&self.magic);
        let mut put = |off: usize, v: u32| b[off..off + 4].copy_from_slice(&v.to_le_bytes());
        put(8, self.crc32);
        put(12, self.flags);
        put(16, self.vocab_count);
        put(20, self.bigram_count);
        put(24, self.tri_parent_count);
        put(28, self.trigram_count);
        put(32, self.predict_count);
        put(36, self.unk_id);
        put(40, self.bos_id);
        put(44, self.eos_id);
        put(48, self.unk_prob_q1000 as u32);
        put(52, self.word_offsets_off);
        put(56, self.word_bytes_off);
        put(60, self.unigrams_off);
        put(64, self.bigrams_off);
        put(68, self.tri_bitmap_off);
        put(72, self.tri_rank_off);
        put(76, self.tri_starts_off);
        put(80, self.trigrams_off);
        put(84, self.predict_offsets_off);
        put(88, self.predict_targets_off);
        b
    }

    pub fn from_bytes(b: &[u8]) -> Option<Self> {
        if b.len() < HEADER_SIZE + CODEBOOK_BYTES + JUMP_TABLE_BYTES || b[0..8] != NLM_MAGIC {
            return None;
        }
        let rd = |off: usize| -> u32 {
            u32::from_le_bytes([b[off], b[off + 1], b[off + 2], b[off + 3]])
        };
        Some(Self {
            magic: NLM_MAGIC,
            crc32: rd(8),
            flags: rd(12),
            vocab_count: rd(16),
            bigram_count: rd(20),
            tri_parent_count: rd(24),
            trigram_count: rd(28),
            predict_count: rd(32),
            unk_id: rd(36),
            bos_id: rd(40),
            eos_id: rd(44),
            unk_prob_q1000: rd(48) as i32,
            word_offsets_off: rd(52),
            word_bytes_off: rd(56),
            unigrams_off: rd(60),
            bigrams_off: rd(64),
            tri_bitmap_off: rd(68),
            tri_rank_off: rd(72),
            tri_starts_off: rd(76),
            trigrams_off: rd(80),
            predict_offsets_off: rd(84),
            predict_targets_off: rd(88),
        })
    }
}

/// Pack a bigram into 4 bytes: `w2 (19b) | prob_idx (6b) | bow_idx (6b) | has_tri (1b)`.
#[inline]
pub const fn pack_bigram(w2: u32, prob_idx: u8, bow_idx: u8, has_tri: bool) -> u32 {
    (w2 & WORD_ID_MASK)
        | (((prob_idx as u32) & 0x3F) << 19)
        | (((bow_idx as u32) & 0x3F) << 25)
        | ((has_tri as u32) << 31)
}

#[inline]
pub const fn unpack_bigram(v: u32) -> (u32, usize, usize, bool) {
    let w2 = v & WORD_ID_MASK;
    let prob_idx = ((v >> 19) & 0x3F) as usize;
    let bow_idx = ((v >> 25) & 0x3F) as usize;
    let has_tri = (v >> 31) != 0;
    (w2, prob_idx, bow_idx, has_tri)
}

/// Pack a trigram into 3 bytes (24 bits): `w3 (19b) | prob_idx (5b)`.
#[inline]
pub const fn pack_trigram(w3: u32, prob_idx: u8) -> [u8; 3] {
    let v = (w3 & WORD_ID_MASK) | (((prob_idx as u32) & 0x1F) << 19);
    [v as u8, (v >> 8) as u8, (v >> 16) as u8]
}

#[inline]
pub const fn unpack_trigram(b: [u8; 3]) -> (u32, usize) {
    let v = (b[0] as u32) | ((b[1] as u32) << 8) | ((b[2] as u32) << 16);
    (v & WORD_ID_MASK, ((v >> 19) & 0x1F) as usize)
}
