//! Binary layout definitions for `.ndict` v1/v2 (little-endian, zero-copy mmap).

pub const NDICT_MAGIC: [u8; 8] = *b"NDICT001";
pub const NDICT_MAGIC_V2: [u8; 8] = *b"NDICT002";
pub const HEADER_SIZE: usize = 64;
pub const HEADER_SIZE_V2: usize = 80;
/// Bit flag indicating postings on every node are pre-sorted by `(dict_cost + base_lm_unigram)` descending.
pub const FLAG_LM_PRESORTED: u32 = 1 << 0;
/// Bit flag indicating a pre-resolved `[u32; postings_len]` LM word-ID table is embedded in `.ndict` v2.
pub const FLAG_HAS_LM_IDS: u32 = 1 << 1;

#[derive(Copy, Clone, Debug)]
pub struct NdictHeader {
    pub magic: [u8; 8],
    pub crc32: u32,
    pub flags: u32,
    pub entry_count: u32,
    pub syl_nodes_off: u32,
    pub syl_nodes_len: u32,
    pub t9_nodes_off: u32,
    pub t9_nodes_len: u32,
    pub t9_idx_off: u32,
    pub t9_idx_len: u32,
    pub postings_off: u32,
    pub postings_len: u32,
    pub syl_seqs_off: u32,
    pub syl_seqs_len: u32,
    pub strings_off: u32,
    pub strings_len: u32,
    /// Optional `.ndict` v2 fields (zero for v1).
    pub lm_crc32: u32,
    pub lm_vocab_count: u32,
    pub lm_ids_off: u32,
}

impl NdictHeader {
    #[inline]
    pub fn header_size(&self) -> usize {
        if self.magic == NDICT_MAGIC_V2 {
            HEADER_SIZE_V2
        } else {
            HEADER_SIZE
        }
    }

    pub fn to_bytes(&self) -> [u8; HEADER_SIZE] {
        let mut buf = [0u8; HEADER_SIZE];
        buf[0..8].copy_from_slice(&self.magic);
        buf[8..12].copy_from_slice(&self.crc32.to_le_bytes());
        buf[12..16].copy_from_slice(&self.flags.to_le_bytes());
        buf[16..20].copy_from_slice(&self.entry_count.to_le_bytes());
        buf[20..24].copy_from_slice(&self.syl_nodes_off.to_le_bytes());
        buf[24..28].copy_from_slice(&self.syl_nodes_len.to_le_bytes());
        buf[28..32].copy_from_slice(&self.t9_nodes_off.to_le_bytes());
        buf[32..36].copy_from_slice(&self.t9_nodes_len.to_le_bytes());
        buf[36..40].copy_from_slice(&self.t9_idx_off.to_le_bytes());
        buf[40..44].copy_from_slice(&self.t9_idx_len.to_le_bytes());
        buf[44..48].copy_from_slice(&self.postings_off.to_le_bytes());
        buf[48..52].copy_from_slice(&self.postings_len.to_le_bytes());
        buf[52..56].copy_from_slice(&self.syl_seqs_off.to_le_bytes());
        buf[56..60].copy_from_slice(&self.syl_seqs_len.to_le_bytes());
        buf[60..64].copy_from_slice(&self.strings_off.to_le_bytes());
        buf
    }

    pub fn to_bytes_v2(&self) -> [u8; HEADER_SIZE_V2] {
        let mut buf = [0u8; HEADER_SIZE_V2];
        buf[0..HEADER_SIZE].copy_from_slice(&self.to_bytes());
        buf[64..68].copy_from_slice(&self.strings_len.to_le_bytes());
        buf[68..72].copy_from_slice(&self.lm_crc32.to_le_bytes());
        buf[72..76].copy_from_slice(&self.lm_vocab_count.to_le_bytes());
        buf[76..80].copy_from_slice(&self.lm_ids_off.to_le_bytes());
        buf
    }

    pub fn from_bytes(buf: &[u8]) -> Option<Self> {
        if buf.len() < HEADER_SIZE {
            return None;
        }
        let is_v2 = if buf[0..8] == NDICT_MAGIC {
            false
        } else if buf[0..8] == NDICT_MAGIC_V2 {
            if buf.len() < HEADER_SIZE_V2 {
                return None;
            }
            true
        } else {
            return None;
        };
        let rd = |off: usize| -> u32 {
            u32::from_le_bytes([buf[off], buf[off + 1], buf[off + 2], buf[off + 3]])
        };
        let flags = rd(12);
        if !is_v2 && (flags & FLAG_HAS_LM_IDS) != 0 {
            return None;
        }
        let strings_off = rd(60);
        if (strings_off as usize) > buf.len() {
            return None;
        }
        let (magic, strings_len, lm_crc32, lm_vocab_count, lm_ids_off) = if is_v2 {
            (NDICT_MAGIC_V2, rd(64), rd(68), rd(72), rd(76))
        } else {
            let s_len = u32::try_from(buf.len() - strings_off as usize).ok()?;
            (NDICT_MAGIC, s_len, 0, 0, 0)
        };
        Some(Self {
            magic,
            crc32: rd(8),
            flags,
            entry_count: rd(16),
            syl_nodes_off: rd(20),
            syl_nodes_len: rd(24),
            t9_nodes_off: rd(28),
            t9_nodes_len: rd(32),
            t9_idx_off: rd(36),
            t9_idx_len: rd(40),
            postings_off: rd(44),
            postings_len: rd(48),
            syl_seqs_off: rd(52),
            syl_seqs_len: rd(56),
            strings_off,
            strings_len,
            lm_crc32,
            lm_vocab_count,
            lm_ids_off,
        })
    }
}

/// 16-byte syllable trie node (aligned, zero-copy).
#[derive(Copy, Clone, Debug, Default)]
#[repr(C)]
pub struct SylNode {
    pub syl_id: u16,
    pub child_count: u16,
    pub child_start: u32,
    pub post_start: u32,
    pub post_count: u32,
}

/// 12-byte T9 digit trie node with 8-bit child mask (`'2'..='9'`).
#[derive(Copy, Clone, Debug, Default)]
#[repr(C)]
pub struct T9Node {
    pub child_mask: u8,
    pub _pad: u8,
    pub post_count: u16,
    pub child_start: u32,
    pub post_start: u32,
}

/// 12-byte posting entry referencing UTF-8 string pool and syllable sequence pool.
#[derive(Copy, Clone, Debug, Default)]
#[repr(C)]
pub struct Posting {
    pub word_off: u32,
    pub word_len: u16,
    /// Quantized log10(prob) * 1000 (e.g. -544 represents -0.544).
    pub cost_q1000: i16,
    /// Index into `syl_seqs` (`u16` array: `[len, syl_0, syl_1, ...]`).
    pub syl_seq_off: u32,
}

pub const SYL_NODE_SIZE: usize = 16;
pub const T9_NODE_SIZE: usize = 12;
pub const POSTING_SIZE: usize = 12;

#[inline]
pub fn read_syl_node(bytes: &[u8], idx: usize) -> SylNode {
    let o = idx * SYL_NODE_SIZE;
    SylNode {
        syl_id: u16::from_le_bytes([bytes[o], bytes[o + 1]]),
        child_count: u16::from_le_bytes([bytes[o + 2], bytes[o + 3]]),
        child_start: u32::from_le_bytes([bytes[o + 4], bytes[o + 5], bytes[o + 6], bytes[o + 7]]),
        post_start: u32::from_le_bytes([bytes[o + 8], bytes[o + 9], bytes[o + 10], bytes[o + 11]]),
        post_count: u32::from_le_bytes([bytes[o + 12], bytes[o + 13], bytes[o + 14], bytes[o + 15]]),
    }
}

#[inline]
pub fn read_t9_node(bytes: &[u8], idx: usize) -> T9Node {
    let o = idx * T9_NODE_SIZE;
    T9Node {
        child_mask: bytes[o],
        _pad: bytes[o + 1],
        post_count: u16::from_le_bytes([bytes[o + 2], bytes[o + 3]]),
        child_start: u32::from_le_bytes([bytes[o + 4], bytes[o + 5], bytes[o + 6], bytes[o + 7]]),
        post_start: u32::from_le_bytes([bytes[o + 8], bytes[o + 9], bytes[o + 10], bytes[o + 11]]),
    }
}

#[inline]
pub fn read_posting(bytes: &[u8], idx: usize) -> Posting {
    let o = idx * POSTING_SIZE;
    Posting {
        word_off: u32::from_le_bytes([bytes[o], bytes[o + 1], bytes[o + 2], bytes[o + 3]]),
        word_len: u16::from_le_bytes([bytes[o + 4], bytes[o + 5]]),
        cost_q1000: i16::from_le_bytes([bytes[o + 6], bytes[o + 7]]),
        syl_seq_off: u32::from_le_bytes([bytes[o + 8], bytes[o + 9], bytes[o + 10], bytes[o + 11]]),
    }
}
