//! Incremental prefix-Arena Lattice decoder for T9, 26-key Full Pinyin, and Shuangpin.
//!
//! Each input byte position `0..=N` owns a column in `Arena`:
//! - Appending a key extends ONLY column `N` (reusing columns `0..N-1` verbatim).
//! - Backspacing truncates `columns.truncate(N)` in O(1), guaranteeing exact forward/backward parity.

use std::cmp::Ordering;
use std::collections::BinaryHeap;
use nona_dict::NdictView;
use nona_lm::{LmState, NlmView, PreparedLmState};
use nona_pinyin::graph::{
    build_qwerty_graph_with_alts, build_shuangpin_graph, build_t9_graph_with_alts, KeyAlts,
    SegEdgeKind, SegmentGraph, SyllableLock,
};
use nona_pinyin::{FuzzyFlags, ShuangpinScheme, SyllableId};
use nona_user::UserStore;
use rustc_hash::{FxHashMap, FxHashSet};
use smallvec::SmallVec;

#[derive(Copy, Clone, Debug)]
pub struct DecodeConfig {
    pub beam_size: usize,
    pub frame_size: usize,
    pub nbest: usize,
    pub fuzzy: FuzzyFlags,
    pub t9_allow_abbrev: bool,
    pub t9_max_abbr_len: usize,
    pub t9_tail_penalty_q1000: i32,
}

impl Default for DecodeConfig {
    fn default() -> Self {
        Self {
            beam_size: 24,
            frame_size: 36,
            nbest: 16,
            fuzzy: FuzzyFlags::empty(),
            t9_allow_abbrev: true,
            t9_max_abbr_len: 6,
            t9_tail_penalty_q1000: -15_000,
        }
    }
}

/// Apply conservative damping to single-char high-ambiguity T9 initial-abbreviation edges so
/// everyday single characters (`花`/`会`/`更`/`好`) never hijack 3-digit T9 queries, while
/// whole multi-char dictionary words (`哈哈哈`, `共和国`) and exact full-pinyin words keep 100% boost.
#[inline]
fn effective_user_boost(
    is_t9_mode: bool,
    edge: &WordEdge,
    lm_p: i32,
    prev_word: Option<&str>,
    user: &UserStore,
) -> i32 {
    let raw = user.score_boost_q1000_from_base(prev_word, &edge.word, lm_p);
    clamp_user_boost(is_t9_mode, edge, raw)
}

#[inline]
fn clamp_user_boost(is_t9_mode: bool, edge: &WordEdge, raw: i32) -> i32 {
    if is_t9_mode && edge.syllables.len() == 1 && edge.dict_cost_q1000 <= -700 {
        (raw / 2).min(450)
    } else {
        raw
    }
}

/// Active cursor inside one mounted `.ndict`'s T9 digit trie.
#[derive(Copy, Clone, Debug)]
struct T9Cursor {
    start: u16,
    dict_idx: u16,
    node_idx: u32,
    spatial_pen_q1000: i16,
    drifted_count: u8,
}

/// Compact Copy-able inline syllable-byte-length list (up to 15 syllables, zero heap/drop glue).
#[derive(Copy, Clone, Debug)]
struct SylLens {
    data: [u8; 15],
    len: u8,
}

impl SylLens {
    #[inline]
    const fn new() -> Self {
        Self {
            data: [0; 15],
            len: 0,
        }
    }

    #[inline]
    fn push(&mut self, v: u8) {
        let l = self.len as usize;
        if l < 15 {
            self.data[l] = v;
            self.len += 1;
        }
    }

    #[inline]
    fn len(&self) -> usize {
        self.len as usize
    }

    #[inline]
    fn as_slice(&self) -> &[u8] {
        &self.data[..self.len as usize]
    }

    #[inline]
    fn to_smallvec(self) -> SmallVec<[u8; 6]> {
        SmallVec::from_slice(self.as_slice())
    }
}

/// Active cursor inside one mounted `.ndict`'s 16-bit syllable CSR trie (`Copy`, zero heap).
#[derive(Copy, Clone, Debug)]
struct SylCursor {
    start: u16,
    dict_idx: u16,
    node_idx: u32,
    penalty_q1000: i16,
    first_initial: u8,
    syl_lens: SylLens,
}

/// Bound `cursors` to `cap` without alphabetical `node_idx` starvation across initials.
///
/// When `drop_leaves` is true, trie nodes with `child_count == 0` are discarded first (100% lossless
/// because they already emitted postings at the current column and cannot be extended further).
/// When truncation is still needed, cursors with better `(penalty_q1000, start)` always take priority,
/// and equal-`(penalty_q1000, start)` cursors are interleaved round-robin across `first_initial`
/// (preferring nodes with richer subtrees / more postings within each initial).
fn cap_syl_cursors(
    cursors: &mut Vec<SylCursor>,
    dicts: &[&NdictView],
    cap: usize,
    drop_leaves: bool,
    ranked_buf: &mut Vec<(i16, u16, u8, u32, u32, usize)>,
    keep_buf: &mut Vec<bool>,
) {
    if drop_leaves {
        cursors.retain(|c| dicts[c.dict_idx as usize].syl_child_count(c.node_idx) > 0);
    }
    if cursors.len() <= cap {
        return;
    }

    let priority = |c: &SylCursor| -> u32 {
        let d = dicts[c.dict_idx as usize];
        if drop_leaves {
            ((d.syl_child_count(c.node_idx) as u32) << 16)
                | (d.syl_post_count(c.node_idx).min(u16::MAX as u32))
        } else {
            ((d.syl_post_count(c.node_idx).min(u16::MAX as u32)) << 16)
                | (d.syl_child_count(c.node_idx) as u32)
        }
    };

    // Group by `(penalty_q1000 desc, start asc, first_initial asc, priority desc)` to assign fair round-robin ranks
    ranked_buf.clear();
    ranked_buf.extend(
        cursors
            .iter()
            .enumerate()
            .map(|(idx, c)| (c.penalty_q1000, c.start, c.first_initial, 0u32, priority(c), idx)),
    );
    ranked_buf.sort_unstable_by(|a, b| {
        b.0.cmp(&a.0)
            .then_with(|| a.1.cmp(&b.1))
            .then_with(|| a.2.cmp(&b.2))
            .then_with(|| b.4.cmp(&a.4))
    });

    let mut prev_group = (i16::MIN, u16::MAX, u8::MAX);
    let mut round = 0u32;
    for item in ranked_buf.iter_mut() {
        let grp = (item.0, item.1, item.2);
        if grp != prev_group {
            prev_group = grp;
            round = 0;
        }
        item.3 = round;
        round += 1;
    }

    let cmp_round = |a: &(i16, u16, u8, u32, u32, usize), b: &(i16, u16, u8, u32, u32, usize)| {
        b.0.cmp(&a.0)
            .then_with(|| a.1.cmp(&b.1))
            .then_with(|| a.3.cmp(&b.3))
            .then_with(|| b.4.cmp(&a.4))
    };
    ranked_buf.select_nth_unstable_by(cap, cmp_round);
    ranked_buf.truncate(cap);

    keep_buf.clear();
    keep_buf.resize(cursors.len(), false);
    for &(_, _, _, _, _, idx) in ranked_buf.iter() {
        keep_buf[idx] = true;
    }
    let mut pos = 0usize;
    cursors.retain(|_| {
        let k = keep_buf[pos];
        pos += 1;
        k
    });
}

/// Active multi-syllable cursor inside `UserStore` for QWERTY, Shuangpin, and fuzzy-T9.
#[derive(Clone, Debug)]
struct UserSylCursor {
    start: u16,
    syls: SmallVec<[SyllableId; 6]>,
    syl_lens: SmallVec<[u8; 6]>,
    penalty_q1000: i16,
}

/// A word candidate span ending at column `end` in the Arena.
#[derive(Clone, Debug)]
pub struct WordEdge {
    pub start: u16,
    pub end: u16,
    pub word: String,
    pub word_id: u32,
    pub uni_prob_q1000: i32,
    pub dict_cost_q1000: i32,
    pub is_user_word: bool,
    pub syllables: SmallVec<[SyllableId; 6]>,
    /// Exact input byte length consumed by each syllable (excluding inline separators),
    /// used to prevent abbreviated syllables from auto-completing un-typed letters in preedit.
    pub syl_lens: SmallVec<[u8; 6]>,
}

/// A beam hypothesis ending at column `pos`.
#[derive(Clone, Debug)]
struct BeamNode {
    score: i32,
    lm_state: LmState,
    prep_lm: PreparedLmState,
    prev_col: u16,
    prev_beam_idx: u16,
    edge_idx: u16,
}

#[derive(Clone, Debug, Default)]
struct Column {
    t9_cursors: Vec<T9Cursor>,
    syl_cursors: Vec<SylCursor>,
    user_syl_cursors: Vec<UserSylCursor>,
    edges: Vec<WordEdge>,
    beam: Vec<BeamNode>,
    has_stray_separator: bool,
}

#[derive(Copy, Clone, Debug)]
struct CachedSingleChar {
    word_off: u32,
    word_len: u16,
    word_id: u32,
    base_score_q1000: i32,
}

const LM_ID_CACHE_SIZE: usize = 16_384;
const LM_ID_CACHE_MASK: usize = LM_ID_CACHE_SIZE - 1;

enum PendingSyls {
    DictExact {
        dict_idx: u16,
        syl_seq_off: u32,
    },
    DictWithLens {
        dict_idx: u16,
        syl_seq_off: u32,
        syl_lens: SylLens,
    },
    Inline {
        syllables: SmallVec<[SyllableId; 6]>,
        syl_lens: SmallVec<[u8; 6]>,
    },
}

struct PendingEdge<'a> {
    start: u16,
    word: &'a str,
    word_id: u32,
    uni_prob_q1000: i32,
    rank_score: i32,
    dict_cost_q1000: i32,
    is_user_word: bool,
    syls: PendingSyls,
}

#[inline]
fn resolve_entry_lm_id(
    entry_lm_id: u32,
    dict_matches_lm: bool,
    dict_tag: u64,
    word_off: u32,
    word: &str,
    lm: &NlmView,
    cache: &mut Vec<(u64, u32)>,
) -> u32 {
    if dict_matches_lm && entry_lm_id != u32::MAX {
        return entry_lm_id;
    }
    if cache.is_empty() {
        cache.resize(LM_ID_CACHE_SIZE, (0, 0));
    }
    let h = dict_tag ^ (word_off as u64).wrapping_mul(0x517C_C1B7_2722_0A95);
    let key = h | 1;
    let slot = ((h >> 50) as usize) & LM_ID_CACHE_MASK;
    let (ck, cv) = cache[slot];
    if ck == key {
        return cv;
    }
    let wid = lm.word_id_or_unk(word);
    cache[slot] = (key, wid);
    wid
}

#[allow(clippy::too_many_arguments)]
#[inline]
fn push_pending_edge<'a>(
    start: u16,
    word: &'a str,
    word_id: u32,
    dict_cost_q1000: i32,
    is_user_word: bool,
    syls: PendingSyls,
    unk_id: u32,
    lm: &NlmView,
    pending_edges: &mut Vec<PendingEdge<'a>>,
    pending_by_id: &mut FxHashMap<u64, usize>,
    pending_oov: &mut FxHashMap<(u16, &'a str), usize>,
) {
    if word_id != unk_id {
        let key = ((start as u64) << 32) | (word_id as u64);
        if let Some(&idx) = pending_by_id.get(&key) {
            let existing = &mut pending_edges[idx];
            if dict_cost_q1000 > existing.dict_cost_q1000 {
                existing.rank_score = existing.uni_prob_q1000 + dict_cost_q1000;
                existing.dict_cost_q1000 = dict_cost_q1000;
                existing.is_user_word = is_user_word;
                existing.syls = syls;
            }
            return;
        }
        let uni = lm.unigram_score(word_id);
        let idx = pending_edges.len();
        pending_edges.push(PendingEdge {
            start,
            word,
            word_id,
            uni_prob_q1000: uni,
            rank_score: uni + dict_cost_q1000,
            dict_cost_q1000,
            is_user_word,
            syls,
        });
        pending_by_id.insert(key, idx);
    } else {
        if let Some(&idx) = pending_oov.get(&(start, word)) {
            let existing = &mut pending_edges[idx];
            if dict_cost_q1000 > existing.dict_cost_q1000 {
                existing.rank_score = existing.uni_prob_q1000 + dict_cost_q1000;
                existing.dict_cost_q1000 = dict_cost_q1000;
                existing.is_user_word = is_user_word;
                existing.syls = syls;
            }
            return;
        }
        let uni = lm.unigram_score(word_id);
        let idx = pending_edges.len();
        pending_edges.push(PendingEdge {
            start,
            word,
            word_id,
            uni_prob_q1000: uni,
            rank_score: uni + dict_cost_q1000,
            dict_cost_q1000,
            is_user_word,
            syls,
        });
        pending_oov.insert((start, word), idx);
    }
}

#[allow(clippy::too_many_arguments)]
fn emit_syl_cursor_postings<'a>(
    mode: DecoderMode,
    t9_exact_already_emitted: bool,
    cursors: &[SylCursor],
    dicts: &[&'a NdictView],
    dict_matches_lm: &[bool],
    dict_tags: &[u64],
    cfg: &DecodeConfig,
    unk_id: u32,
    lm: &NlmView,
    lm_id_cache: &mut Vec<(u64, u32)>,
    pending_edges: &mut Vec<PendingEdge<'a>>,
    pending_by_id: &mut FxHashMap<u64, usize>,
    pending_oov: &mut FxHashMap<(u16, &'a str), usize>,
) {
    let is_t9_mode = mode == DecoderMode::T9;
    for &sc in cursors {
        if t9_exact_already_emitted && sc.penalty_q1000 == 0 {
            continue;
        }
        let di = sc.dict_idx as usize;
        let dict = dicts[di];
        let d_matches = dict_matches_lm[di];
        let d_tag = dict_tags[di];
        let mut emitted = 0usize;
        let limit = if sc.penalty_q1000 < -500 {
            if dict.is_lm_presorted() {
                if is_t9_mode { 2 } else { 4 }
            } else {
                12
            }
        } else if dict.is_lm_presorted() {
            cfg.frame_size
        } else {
            256
        };
        let k = sc.syl_lens.len();
        let all_single_byte = k >= 2 && sc.syl_lens.as_slice().iter().all(|&l| l == 1);
        let effective_pen: i32 = if sc.start == 0 && all_single_byte && k <= 4 {
            if is_t9_mode && sc.penalty_q1000 == -750 * (k as i16) {
                match k {
                    2 => -900,
                    3 => -1050,
                    4 => -1100,
                    _ => sc.penalty_q1000 as i32,
                }
            } else if mode == DecoderMode::Qwerty && sc.penalty_q1000 <= -1000 * (k as i16) {
                let base = match k {
                    2 => -1800,
                    3 => -2400,
                    4 => -2900,
                    _ => sc.penalty_q1000 as i32,
                };
                let extra_rf = (sc.penalty_q1000 as i32) - (-1000 * (k as i32));
                base + extra_rf
            } else {
                sc.penalty_q1000 as i32
            }
        } else {
            sc.penalty_q1000 as i32
        };

        dict.for_each_syl_posting(sc.node_idx, |entry| {
            let wid = resolve_entry_lm_id(
                entry.lm_word_id,
                d_matches,
                d_tag,
                entry.word_off,
                entry.word,
                lm,
                lm_id_cache,
            );
            push_pending_edge(
                sc.start,
                entry.word,
                wid,
                entry.cost_q1000 as i32 + effective_pen,
                false,
                PendingSyls::DictWithLens {
                    dict_idx: sc.dict_idx,
                    syl_seq_off: entry.syl_seq_off,
                    syl_lens: sc.syl_lens,
                },
                unk_id,
                lm,
                pending_edges,
                pending_by_id,
                pending_oov,
            );
            emitted += 1;
            emitted < limit
        });
    }
}

fn materialize_truncated_edges(
    col: usize,
    is_t9_mode: bool,
    frame_size: usize,
    dicts: &[&NdictView],
    pending_edges: &[PendingEdge<'_>],
    syl_scratch: &mut Vec<SyllableId>,
    by_start: &mut Vec<Vec<usize>>,
) -> (Vec<WordEdge>, SmallVec<[(u16, usize, usize); 24]>) {
    if by_start.len() < col {
        by_start.resize_with(col, Vec::new);
    }
    for v in by_start.iter_mut().take(col) {
        v.clear();
    }
    for (idx, pe) in pending_edges.iter().enumerate() {
        let st = pe.start as usize;
        if st < col {
            by_start[st].push(idx);
        }
    }

    let mut all_edges: Vec<WordEdge> = Vec::with_capacity(pending_edges.len().min(col * frame_size));
    let mut edge_groups: SmallVec<[(u16, usize, usize); 24]> = SmallVec::new();

    for (st, idxs) in by_start.iter_mut().take(col).enumerate() {
        if idxs.is_empty() {
            continue;
        }
        let cmp_idx = |&a: &usize, &b: &usize| {
            pending_edges[b]
                .rank_score
                .cmp(&pending_edges[a].rank_score)
                .then_with(|| pending_edges[a].word.cmp(pending_edges[b].word))
        };
        let reserve_pure_abbrev = is_t9_mode && st == 0 && (2..=4).contains(&col);
        if idxs.len() > frame_size {
            if reserve_pure_abbrev {
                idxs.sort_unstable_by(cmp_idx);
                let mut kept: Vec<usize> = Vec::with_capacity(frame_size + 8);
                let mut extra_pure: Vec<usize> = Vec::with_capacity(8);
                for (pos, &idx) in idxs.iter().enumerate() {
                    if pos < frame_size {
                        kept.push(idx);
                    } else if extra_pure.len() < 8 {
                        let is_pure = match &pending_edges[idx].syls {
                            PendingSyls::DictWithLens { syl_lens, .. } => {
                                syl_lens.len() == col && syl_lens.as_slice().iter().all(|&l| l == 1)
                            }
                            PendingSyls::Inline { syl_lens, .. } => {
                                syl_lens.len() == col && syl_lens.iter().all(|&l| l == 1)
                            }
                            PendingSyls::DictExact { dict_idx, syl_seq_off } => {
                                dicts[*dict_idx as usize].read_syllables(*syl_seq_off, syl_scratch);
                                syl_scratch.len() == col
                                    && syl_scratch.iter().all(|s| s.pinyin_len() == 1)
                            }
                        };
                        if is_pure {
                            extra_pure.push(idx);
                        }
                    }
                }
                kept.extend(extra_pure);
                *idxs = kept;
            } else {
                idxs.select_nth_unstable_by(frame_size, cmp_idx);
                idxs.truncate(frame_size);
                idxs.sort_unstable_by(cmp_idx);
            }
        } else {
            idxs.sort_unstable_by(cmp_idx);
        }

        let g_start = all_edges.len();
        for &idx in idxs.iter() {
            let pe = &pending_edges[idx];
            let (syllables, syl_lens) = match &pe.syls {
                PendingSyls::DictExact { dict_idx, syl_seq_off } => {
                    dicts[*dict_idx as usize].read_syllables(*syl_seq_off, syl_scratch);
                    let sv: SmallVec<[SyllableId; 6]> = syl_scratch.iter().copied().collect();
                    let sl: SmallVec<[u8; 6]> = sv.iter().map(|s| s.pinyin_len() as u8).collect();
                    (sv, sl)
                }
                PendingSyls::DictWithLens {
                    dict_idx,
                    syl_seq_off,
                    syl_lens,
                } => {
                    dicts[*dict_idx as usize].read_syllables(*syl_seq_off, syl_scratch);
                    let sv: SmallVec<[SyllableId; 6]> = syl_scratch.iter().copied().collect();
                    (sv, syl_lens.to_smallvec())
                }
                PendingSyls::Inline { syllables, syl_lens } => (syllables.clone(), syl_lens.clone()),
            };
            all_edges.push(WordEdge {
                start: st as u16,
                end: col as u16,
                word: pe.word.to_string(),
                word_id: pe.word_id,
                uni_prob_q1000: pe.uni_prob_q1000,
                dict_cost_q1000: pe.dict_cost_q1000,
                is_user_word: pe.is_user_word,
                syllables,
                syl_lens,
            });
        }
        let g_end = all_edges.len();
        if g_end > g_start {
            edge_groups.push((st as u16, g_start, g_end));
        }
    }
    (all_edges, edge_groups)
}

#[derive(Clone, Debug)]
pub struct DecodedPath {
    pub sentence: String,
    pub score: i32,
    pub end_col: u16,
    pub segments: Vec<DecodedSegment>,
}

#[derive(Clone, Debug)]
pub struct DecodedSegment {
    pub start: u16,
    pub end: u16,
    pub word: String,
    pub syllables: SmallVec<[SyllableId; 6]>,
    pub syl_lens: SmallVec<[u8; 6]>,
    pub is_user_word: bool,
}

#[derive(Copy, Clone, Eq, PartialEq, Debug)]
pub enum DecoderMode {
    T9,
    Qwerty,
    Shuangpin(ShuangpinScheme),
}

pub struct IncrementalDecoder {
    mode: DecoderMode,
    input: String,
    key_alts: Vec<KeyAlts>,
    locks: Vec<SyllableLock>,
    prefix_lm_state: LmState,
    prefix_prev_word: Option<String>,
    columns: Vec<Column>,
    /// Ephemeral overlay for the last column (`input.len()`) when `graph.edges_ending_at[n]`
    /// contains tail-only edges (`is_tail_only == true`), avoiding double-column recomputation.
    tail_col: Option<Column>,
    graph: SegmentGraph,
    /// Cached syllable scratch buffer to avoid per-posting allocations.
    syl_scratch: Vec<SyllableId>,
    /// Reusable scratch maps/buffers across `compute_column` calls.
    pending_by_id: FxHashMap<u64, usize>,
    viterbi_scratch: FxHashMap<(LmState, u64), BeamNode>,
    viterbi_scores_scratch: Vec<i32>,
    cap_ranked_scratch: Vec<(i16, u16, u8, u32, u32, usize)>,
    cap_keep_scratch: Vec<bool>,
    by_start_scratch: Vec<Vec<usize>>,
    /// Direct-mapped `(dict_tag, word_off) -> lm_word_id` fallback cache for legacy `NDICT001` dicts.
    lm_id_cache: Vec<(u64, u32)>,
    cached_lm_crc32: u32,
    cached_lm_vocab: u32,
    col0_prepared_lm: (u32, u32, LmState),
    /// Per-`(dict_crc32, dict_entry_count, SyllableId)` cache of single-syllable character postings.
    single_syl_cache: FxHashMap<(u32, u32, u16), Vec<CachedSingleChar>>,
}

impl IncrementalDecoder {
    pub fn new(mode: DecoderMode, bos_state: LmState) -> Self {
        let mut col0 = Column::default();
        col0.beam.push(BeamNode {
            score: 0,
            lm_state: bos_state,
            prep_lm: PreparedLmState::EMPTY,
            prev_col: 0,
            prev_beam_idx: 0,
            edge_idx: u16::MAX,
        });
        Self {
            mode,
            input: String::new(),
            key_alts: Vec::new(),
            locks: Vec::new(),
            prefix_lm_state: bos_state,
            prefix_prev_word: None,
            columns: vec![col0],
            tail_col: None,
            graph: SegmentGraph::default(),
            syl_scratch: Vec::with_capacity(8),
            pending_by_id: FxHashMap::default(),
            viterbi_scratch: FxHashMap::default(),
            viterbi_scores_scratch: Vec::with_capacity(64),
            cap_ranked_scratch: Vec::new(),
            cap_keep_scratch: Vec::new(),
            by_start_scratch: Vec::new(),
            lm_id_cache: Vec::new(),
            cached_lm_crc32: 0,
            cached_lm_vocab: 0,
            col0_prepared_lm: (0, 0, LmState::EMPTY),
            single_syl_cache: FxHashMap::default(),
        }
    }

    #[inline]
    pub fn has_tail_col(&self) -> bool {
        self.tail_col.is_some()
    }

    /// Fast O(edges_from_0) 64-bit signature of column `col`'s edges starting at 0, used for exact
    /// short-prefix cache coherency across tail overlays, locks, and T9 abbrev flips.
    pub fn col_from0_sig(&self, col: usize) -> u64 {
        if col == 0 || col > self.input.len() || col >= self.columns.len() {
            return 0;
        }
        let mut h = 0xcbf29ce484222325u64;
        let mut cnt = 0u64;
        for e in &self.view_col(col).edges {
            if e.start == 0 {
                h ^= ((e.word_id as u64) << 32) ^ (e.dict_cost_q1000 as u32 as u64);
                h = h.wrapping_mul(0x100000001b3);
                h ^= (e.word.len() as u64) ^ ((e.is_user_word as u64) << 16);
                h = h.wrapping_mul(0x100000001b3);
                cnt += 1;
            }
        }
        h ^ cnt.wrapping_mul(0x9E37_79B9_7F4A_7C15)
    }

    #[inline]
    fn view_col(&self, col: usize) -> &Column {
        if col == self.input.len() {
            if let Some(ref tc) = self.tail_col {
                return tc;
            }
        }
        &self.columns[col]
    }

    #[inline]
    fn has_tail_edges_at(&self, col: usize) -> bool {
        self.graph
            .edges_ending_at
            .get(col)
            .map(|es| es.iter().any(|e| e.is_tail_only))
            .unwrap_or(false)
    }

    #[inline]
    fn sync_lm_caches(&mut self, lm: &NlmView) {
        let crc = lm.header_crc32();
        let vocab = lm.vocab_count();
        if self.cached_lm_crc32 != crc || self.cached_lm_vocab != vocab {
            self.cached_lm_crc32 = crc;
            self.cached_lm_vocab = vocab;
            if !self.lm_id_cache.is_empty() {
                self.lm_id_cache.fill((0, 0));
            }
            self.single_syl_cache.clear();
        }
        if self.col0_prepared_lm != (crc, vocab, self.prefix_lm_state) {
            if let Some(b0) = self.columns.first_mut().and_then(|c| c.beam.first_mut()) {
                b0.prep_lm = lm.prepare_state(self.prefix_lm_state);
            }
            self.col0_prepared_lm = (crc, vocab, self.prefix_lm_state);
        }
    }

    pub fn input(&self) -> &str {
        &self.input
    }

    pub fn key_alts(&self) -> &[KeyAlts] {
        &self.key_alts
    }

    #[inline]
    pub fn has_spatial_alts_in(&self, start: usize, end: usize) -> bool {
        let lo = start.min(self.key_alts.len());
        let hi = end.min(self.key_alts.len());
        self.key_alts[lo..hi].iter().any(|a| !a.is_empty())
    }

    pub fn mode(&self) -> DecoderMode {
        self.mode
    }

    pub fn locks(&self) -> &[SyllableLock] {
        &self.locks
    }

    pub fn full_reachable_to_end(&self) -> Vec<bool> {
        let n = self.input.len();
        let mut reachable = vec![false; n + 1];
        reachable[n] = true;
        for start in (0..n).rev() {
            reachable[start] = self.graph.edges_starting_at[start].iter().any(|edge| {
                let end = edge.end as usize;
                reachable[end] && (edge.kind != SegEdgeKind::Abbrev || (edge.is_tail_only && end == n))
            });
        }
        reachable
    }

    pub fn graph(&self) -> &SegmentGraph {
        &self.graph
    }

    pub fn reset(&mut self, mode: DecoderMode, bos_state: LmState, prev_word: Option<String>) {
        self.mode = mode;
        self.input.clear();
        self.key_alts.clear();
        self.locks.clear();
        self.prefix_lm_state = bos_state;
        self.prefix_prev_word = prev_word;
        self.columns.clear();
        let mut col0 = Column::default();
        col0.beam.push(BeamNode {
            score: 0,
            lm_state: bos_state,
            prep_lm: PreparedLmState::EMPTY,
            prev_col: 0,
            prev_beam_idx: 0,
            edge_idx: u16::MAX,
        });
        self.columns.push(col0);
        self.tail_col = None;
        self.graph = SegmentGraph::default();
        self.col0_prepared_lm = (0, 0, LmState::EMPTY);
    }

    /// Rebuild all columns from scratch (used after `forget_candidate`, `fuzzy` change, or partial selection).
    pub fn rebuild_all(
        &mut self,
        dicts: &[&NdictView],
        lm: &NlmView,
        user: &UserStore,
        cfg: &DecodeConfig,
    ) {
        self.rebuild_graph(cfg);
        self.tail_col = None;
        if self.input.is_empty() {
            self.columns.truncate(1);
        } else {
            self.rebuild_from(1, dicts, lm, user, cfg);
        }
    }

    /// Replace input, locks, and initial LM state cleanly (used when advancing/reverting `committed_prefix`).
    pub fn reset_with_input(
        &mut self,
        mode: DecoderMode,
        bos_state: LmState,
        prev_word: Option<String>,
        input: &str,
        locks: Vec<SyllableLock>,
        dicts: &[&NdictView],
        lm: &NlmView,
        user: &UserStore,
        cfg: &DecodeConfig,
    ) {
        self.reset_with_input_and_alts(mode, bos_state, prev_word, input, &[], locks, dicts, lm, user, cfg);
    }

    #[allow(clippy::too_many_arguments)]
    pub fn reset_with_input_and_alts(
        &mut self,
        mode: DecoderMode,
        bos_state: LmState,
        prev_word: Option<String>,
        input: &str,
        alts: &[KeyAlts],
        locks: Vec<SyllableLock>,
        dicts: &[&NdictView],
        lm: &NlmView,
        user: &UserStore,
        cfg: &DecodeConfig,
    ) {
        self.reset(mode, bos_state, prev_word);
        self.input.push_str(input);
        self.key_alts.resize(self.input.len(), KeyAlts::NONE);
        let copy_len = alts.len().min(self.key_alts.len());
        self.key_alts[..copy_len].copy_from_slice(&alts[..copy_len]);
        self.locks = locks;
        self.rebuild_all(dicts, lm, user, cfg);
    }

    /// Push one key character and incrementally extend column `input.len()`.
    pub fn push_char(
        &mut self,
        ch: char,
        dicts: &[&NdictView],
        lm: &NlmView,
        user: &UserStore,
        cfg: &DecodeConfig,
    ) {
        self.push_char_with_alts(ch, KeyAlts::NONE, dicts, lm, user, cfg);
    }

    #[inline]
    fn has_nonexact_lock(&self) -> bool {
        self.locks.iter().any(|lk| {
            lk.syllable.is_abbrev() || lk.syllable.pinyin_len() != (lk.end - lk.begin) as usize
        })
    }

    #[inline]
    fn uses_full_syl_trie(&self, cfg: &DecodeConfig) -> bool {
        self.mode != DecoderMode::T9
            || !cfg.fuzzy.is_empty()
            || self.has_nonexact_lock()
            || (cfg.t9_allow_abbrev && self.input.len() <= cfg.t9_max_abbr_len)
    }

    /// Push one key character together with optional spatial touch-drift alternatives.
    pub fn push_char_with_alts(
        &mut self,
        ch: char,
        alts: KeyAlts,
        dicts: &[&NdictView],
        lm: &NlmView,
        user: &UserStore,
        cfg: &DecodeConfig,
    ) {
        if self.input.len() >= 96 {
            return;
        }
        let prev_future_unstable = self.graph.future_unstable_from;
        let prev_use_full = self.uses_full_syl_trie(cfg);
        self.input.push(ch);
        while self.key_alts.len() < self.input.len() {
            self.key_alts.push(alts);
        }
        let new_len = self.input.len();

        self.rebuild_graph(cfg);
        self.tail_col = None;
        match self.mode {
            DecoderMode::T9 => {
                if prev_use_full != self.uses_full_syl_trie(cfg)
                    || (cfg.t9_allow_abbrev && new_len - 1 == cfg.t9_max_abbr_len)
                {
                    self.rebuild_from(1, dicts, lm, user, cfg);
                } else {
                    let from = new_len
                        .min(prev_future_unstable)
                        .min(self.graph.changed_from)
                        .max(1);
                    self.rebuild_from(from, dicts, lm, user, cfg);
                }
            }
            DecoderMode::Qwerty => {
                let from = new_len
                    .min(prev_future_unstable)
                    .min(self.graph.changed_from)
                    .max(1);
                self.rebuild_from(from, dicts, lm, user, cfg);
            }
            DecoderMode::Shuangpin(_) => {
                let from = new_len.saturating_sub(1).max(1);
                self.rebuild_from(from, dicts, lm, user, cfg);
            }
        }
    }

    /// Pop last character with exact forward/backward consistency (including lock pruning & tail edges).
    pub fn pop_char(
        &mut self,
        dicts: &[&NdictView],
        lm: &NlmView,
        user: &UserStore,
        cfg: &DecodeConfig,
    ) -> bool {
        if self.input.is_empty() {
            return false;
        }
        let prev_changed = self.graph.changed_from;
        let prev_use_full = self.uses_full_syl_trie(cfg);
        self.input.pop();
        self.key_alts.truncate(self.input.len());
        let new_len = self.input.len();
        let mut min_removed_lock_begin: Option<usize> = None;
        self.locks.retain(|lk| {
            if (lk.end as usize) <= new_len {
                true
            } else {
                let b = lk.begin as usize;
                min_removed_lock_begin = Some(min_removed_lock_begin.map_or(b, |m| m.min(b)));
                false
            }
        });
        self.rebuild_graph(cfg);
        self.tail_col = None;

        if new_len == 0 {
            self.columns.truncate(1);
            return true;
        }

        let use_full_flipped = prev_use_full != self.uses_full_syl_trie(cfg);

        if let Some(lock_b) = min_removed_lock_begin {
            let from = if use_full_flipped
                || (self.mode == DecoderMode::T9
                    && cfg.t9_allow_abbrev
                    && new_len == cfg.t9_max_abbr_len)
            {
                1
            } else {
                (lock_b + 1)
                    .min(prev_changed)
                    .min(self.graph.changed_from)
                    .min(self.graph.future_unstable_from)
                    .min(new_len)
                    .max(1)
            };
            self.rebuild_from(from, dicts, lm, user, cfg);
            return true;
        }

        match self.mode {
            DecoderMode::T9 => {
                // Rebuild from col 1 whenever `uses_full_syl_trie` flips (e.g. `t9_allow_abbrev` OFF -> ON)
                if use_full_flipped || (cfg.t9_allow_abbrev && new_len == cfg.t9_max_abbr_len) {
                    self.rebuild_from(1, dicts, lm, user, cfg);
                } else {
                    let min_u = prev_changed
                        .min(self.graph.changed_from)
                        .min(self.graph.future_unstable_from);
                    if min_u <= new_len {
                        self.rebuild_from(min_u.max(1), dicts, lm, user, cfg);
                    } else {
                        self.columns.truncate(new_len + 1);
                        if self.has_tail_edges_at(new_len) {
                            self.sync_lm_caches(lm);
                            self.compute_tail_overlay(new_len, dicts, lm, user, cfg);
                        }
                    }
                }
            }
            DecoderMode::Qwerty => {
                let min_u = prev_changed
                    .min(self.graph.changed_from)
                    .min(self.graph.future_unstable_from);
                if min_u <= new_len {
                    self.rebuild_from(min_u.max(1), dicts, lm, user, cfg);
                } else {
                    self.columns.truncate(new_len + 1);
                    if self.has_tail_edges_at(new_len) {
                        self.sync_lm_caches(lm);
                        self.compute_tail_overlay(new_len, dicts, lm, user, cfg);
                    }
                }
            }
            DecoderMode::Shuangpin(_) => {
                let from = new_len.saturating_sub(1).max(1);
                self.rebuild_from(from, dicts, lm, user, cfg);
            }
        }
        true
    }

    /// Apply a T9 syllable lock at `[begin..end]` and recompute from `begin + 1`
    /// (or column `1` if `uses_full_syl_trie` or T9 rescue state flipped).
    pub fn add_lock(
        &mut self,
        lock: SyllableLock,
        dicts: &[&NdictView],
        lm: &NlmView,
        user: &UserStore,
        cfg: &DecodeConfig,
    ) -> bool {
        if (lock.end as usize) > self.input.len() || lock.begin >= lock.end {
            return false;
        }
        let prev_use_full = self.uses_full_syl_trie(cfg);
        let prev_changed = self.graph.changed_from;
        self.locks.retain(|l| l.end <= lock.begin || l.begin >= lock.end);
        self.locks.push(lock);
        self.locks.sort_by_key(|l| l.begin);
        self.rebuild_graph(cfg);
        let start_col = if prev_use_full != self.uses_full_syl_trie(cfg) {
            1
        } else {
            ((lock.begin as usize) + 1)
                .min(prev_changed)
                .min(self.graph.changed_from)
                .max(1)
        };
        self.columns.truncate(start_col);
        self.rebuild_from(start_col, dicts, lm, user, cfg);
        true
    }

    pub fn pop_last_lock(
        &mut self,
        dicts: &[&NdictView],
        lm: &NlmView,
        user: &UserStore,
        cfg: &DecodeConfig,
    ) -> bool {
        let prev_use_full = self.uses_full_syl_trie(cfg);
        let prev_changed = self.graph.changed_from;
        let Some(removed) = self.locks.pop() else {
            return false;
        };
        self.rebuild_graph(cfg);
        let start_col = if prev_use_full != self.uses_full_syl_trie(cfg) {
            1
        } else {
            ((removed.begin as usize) + 1)
                .min(prev_changed)
                .min(self.graph.changed_from)
                .max(1)
        };
        self.columns.truncate(start_col);
        self.rebuild_from(start_col, dicts, lm, user, cfg);
        true
    }

    fn rebuild_graph(&mut self, cfg: &DecodeConfig) {
        self.graph = match self.mode {
            DecoderMode::T9 => build_t9_graph_with_alts(
                &self.input,
                &self.key_alts,
                &self.locks,
                cfg.fuzzy,
                cfg.t9_allow_abbrev,
                cfg.t9_max_abbr_len,
            ),
            DecoderMode::Qwerty => build_qwerty_graph_with_alts(&self.input, &self.key_alts, cfg.fuzzy),
            DecoderMode::Shuangpin(scheme) => build_shuangpin_graph(&self.input, scheme, cfg.fuzzy),
        };
    }

    fn rebuild_from(
        &mut self,
        from_col: usize,
        dicts: &[&NdictView],
        lm: &NlmView,
        user: &UserStore,
        cfg: &DecodeConfig,
    ) {
        self.sync_lm_caches(lm);
        self.tail_col = None;
        let n = self.input.len();
        self.columns.truncate(from_col);
        self.columns.resize_with(n + 1, Column::default);
        for col in from_col..=n {
            self.compute_column(col, dicts, lm, user, cfg);
        }
        if n > 0 && self.has_tail_edges_at(n) {
            self.compute_tail_overlay(n, dicts, lm, user, cfg);
        }
    }

    /// Compute permanent (non-tail) word spans, active trie cursors, and Viterbi beam states at `col` (`1..=n`).
    fn compute_column(
        &mut self,
        col: usize,
        dicts: &[&NdictView],
        lm: &NlmView,
        user: &UserStore,
        cfg: &DecodeConfig,
    ) {
        let mut next_t9_cursors: Vec<T9Cursor> = Vec::new();
        let mut next_syl_cursors: Vec<SylCursor> = Vec::new();
        let mut next_user_syl_cursors: Vec<UserSylCursor> = Vec::new();

        let bytes = self.input.as_bytes();
        let last_b = bytes[col - 1];

        // 0. Separator edge (`'` or T9 `1`): carry beam AND trie cursors forward cleanly so `xi'an`/`94126` matches multi-syllable words
        if last_b == b'\'' || (self.mode == DecoderMode::T9 && last_b == b'1') {
            let mut col_data = Column::default();
            let prev = &self.columns[col - 1];
            col_data.t9_cursors = prev.t9_cursors.clone();
            col_data.syl_cursors = prev.syl_cursors.clone();
            col_data.user_syl_cursors = prev.user_syl_cursors.clone();
            for (bi, bn) in prev.beam.iter().enumerate() {
                col_data.beam.push(BeamNode {
                    score: bn.score,
                    lm_state: bn.lm_state,
                    prep_lm: bn.prep_lm,
                    prev_col: (col - 1) as u16,
                    prev_beam_idx: bi as u16,
                    edge_idx: u16::MAX,
                });
            }
            self.columns[col] = col_data;
            return;
        }

        let is_t9_mode = self.mode == DecoderMode::T9;
        let lm_crc = lm.header_crc32();
        let lm_vocab = lm.vocab_count();
        let unk_id = lm.unk_id();
        let mut dict_matches_lm: SmallVec<[bool; 8]> = SmallVec::with_capacity(dicts.len());
        let mut dict_tags: SmallVec<[u64; 8]> = SmallVec::with_capacity(dicts.len());
        for d in dicts {
            dict_matches_lm.push(d.matches_lm(lm_crc, lm_vocab));
            let tag = ((d.header_crc32() as u64) << 32) ^ (d.entry_count() as u64);
            dict_tags.push(tag.wrapping_mul(0x9E37_79B9_7F4A_7C15));
        }

        // Precompute last separator position strictly before `col` for O(1) inline-separator check
        let mut last_sep_plus1 = 0usize;
        for idx in (0..col).rev() {
            let b = bytes[idx];
            if b == b'\'' || (is_t9_mode && b == b'1') {
                last_sep_plus1 = idx + 1;
                break;
            }
        }

        // Move reusable scratch buffers out to satisfy disjoint borrows with zero allocation
        let mut pending_by_id = std::mem::take(&mut self.pending_by_id);
        pending_by_id.clear();
        let mut lm_id_cache = std::mem::take(&mut self.lm_id_cache);
        let mut syl_scratch = std::mem::take(&mut self.syl_scratch);
        let mut cap_ranked = std::mem::take(&mut self.cap_ranked_scratch);
        let mut cap_keep = std::mem::take(&mut self.cap_keep_scratch);
        let mut by_start_scratch = std::mem::take(&mut self.by_start_scratch);

        let mut pending_edges: Vec<PendingEdge<'_>> = Vec::with_capacity(256);
        let mut pending_oov: FxHashMap<(u16, &str), usize> = FxHashMap::default();

        let locks = &self.locks;
        let check_locks = |start: usize, end: usize, syls: &[SyllableId]| -> bool {
            let has_sep = start < last_sep_plus1;
            if has_sep {
                let mut pos = start;
                for &s in syls {
                    while pos < end && (bytes[pos] == b'\'' || (is_t9_mode && bytes[pos] == b'1')) {
                        pos += 1;
                    }
                    let slen = s.pinyin_len();
                    if pos + slen > end {
                        return false;
                    }
                    if bytes[pos..pos + slen]
                        .iter()
                        .any(|&b| b == b'\'' || (is_t9_mode && b == b'1'))
                    {
                        return false;
                    }
                    pos += slen;
                }
                while pos < end && (bytes[pos] == b'\'' || (is_t9_mode && bytes[pos] == b'1')) {
                    pos += 1;
                }
                if pos != end {
                    return false;
                }
            }
            if locks.is_empty() {
                return true;
            }
            for lk in locks {
                let lb = lk.begin as usize;
                let le = lk.end as usize;
                if le <= start || lb >= end {
                    continue;
                }
                if start > lb || end < le {
                    return false;
                }
                let mut cursor_pos = start;
                let mut matched = false;
                for &s in syls {
                    while cursor_pos < end
                        && (bytes[cursor_pos] == b'\'' || (is_t9_mode && bytes[cursor_pos] == b'1'))
                    {
                        cursor_pos += 1;
                    }
                    let slen = s.pinyin_len();
                    let matches_lock = if lk.syllable.is_abbrev() {
                        cursor_pos == lb && s.initial() == lk.syllable.initial()
                    } else {
                        cursor_pos == lb && cursor_pos + slen == le && s == lk.syllable
                    };
                    if matches_lock {
                        matched = true;
                        break;
                    }
                    cursor_pos += slen;
                    if cursor_pos > lb {
                        break;
                    }
                }
                if !matched {
                    return false;
                }
            }
            true
        };

        // 1. Fast T9 O(1) popcount digit-trie stepping (handles all exact full-syllable T9 multi-char & single-char words,
        //    plus strict seam-only 1-digit drift recovery when `last_alts` is non-empty!)
        if is_t9_mode && cfg.fuzzy.is_empty() && (b'2'..=b'9').contains(&last_b) {
            let last_alts = self.key_alts.get(col - 1).copied().unwrap_or(KeyAlts::NONE);
            let mut push_t9_cursor = |cand: T9Cursor| {
                if cand.drifted_count > 0 {
                    if let Some(existing) = next_t9_cursors.iter_mut().find(|x| {
                        x.start == cand.start
                            && x.dict_idx == cand.dict_idx
                            && x.node_idx == cand.node_idx
                    }) {
                        if cand.spatial_pen_q1000 > existing.spatial_pen_q1000 {
                            *existing = cand;
                        }
                        return;
                    }
                }
                next_t9_cursors.push(cand);
            };
            let prev_t9 = &self.columns[col - 1].t9_cursors;
            for &c in prev_t9 {
                let dict = dicts[c.dict_idx as usize];
                if let Some(next_node) = dict.step_t9_digit(c.node_idx, last_b) {
                    push_t9_cursor(T9Cursor {
                        start: c.start,
                        dict_idx: c.dict_idx,
                        node_idx: next_node,
                        spatial_pen_q1000: c.spatial_pen_q1000,
                        drifted_count: c.drifted_count,
                    });
                }
                if c.drifted_count == 0 && !last_alts.is_empty() {
                    for &(alt_d, alt_pen) in last_alts.as_slice() {
                        if (b'2'..=b'9').contains(&alt_d) && alt_d != last_b {
                            if let Some(next_node) = dict.step_t9_digit(c.node_idx, alt_d) {
                                push_t9_cursor(T9Cursor {
                                    start: c.start,
                                    dict_idx: c.dict_idx,
                                    node_idx: next_node,
                                    spatial_pen_q1000: alt_pen,
                                    drifted_count: 1,
                                });
                            }
                        }
                    }
                }
            }
            if !self.columns[col - 1].beam.is_empty() {
                let start_pos = (col - 1) as u16;
                let inside_lock = locks
                    .iter()
                    .any(|lk| start_pos > lk.begin && start_pos < lk.end);
                if !inside_lock {
                    for (di, dict) in dicts.iter().enumerate() {
                        if let Some(next_node) = dict.step_t9_digit(0, last_b) {
                            push_t9_cursor(T9Cursor {
                                start: start_pos,
                                dict_idx: di as u16,
                                node_idx: next_node,
                                spatial_pen_q1000: 0,
                                drifted_count: 0,
                            });
                        }
                        if !last_alts.is_empty() {
                            for &(alt_d, alt_pen) in last_alts.as_slice() {
                                if (b'2'..=b'9').contains(&alt_d) && alt_d != last_b {
                                    if let Some(next_node) = dict.step_t9_digit(0, alt_d) {
                                        push_t9_cursor(T9Cursor {
                                            start: start_pos,
                                            dict_idx: di as u16,
                                            node_idx: next_node,
                                            spatial_pen_q1000: alt_pen,
                                            drifted_count: 1,
                                        });
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Emit postings from active T9 cursors ending at `col`.
            for &c in &next_t9_cursors {
                if c.drifted_count > 0 && col.saturating_sub(c.start as usize) < 4 {
                    continue;
                }
                let di = c.dict_idx as usize;
                let dict = dicts[di];
                let d_matches = dict_matches_lm[di];
                let d_tag = dict_tags[di];
                let mut emitted = 0usize;
                let max_per_cursor = if dict.is_lm_presorted() {
                    cfg.frame_size
                } else {
                    256
                };
                let spatial_pen = c.spatial_pen_q1000 as i32;
                let need_check = !locks.is_empty() || (c.start as usize) < last_sep_plus1;
                dict.for_each_t9_posting(c.node_idx, |entry| {
                    if need_check {
                        dict.read_syllables(entry.syl_seq_off, &mut syl_scratch);
                        if !check_locks(c.start as usize, col, &syl_scratch) {
                            return emitted < max_per_cursor;
                        }
                    }
                    let wid = resolve_entry_lm_id(
                        entry.lm_word_id,
                        d_matches,
                        d_tag,
                        entry.word_off,
                        entry.word,
                        lm,
                        &mut lm_id_cache,
                    );
                    push_pending_edge(
                        c.start,
                        entry.word,
                        wid,
                        entry.cost_q1000 as i32 + spatial_pen,
                        false,
                        PendingSyls::DictExact {
                            dict_idx: c.dict_idx,
                            syl_seq_off: entry.syl_seq_off,
                        },
                        unk_id,
                        lm,
                        &mut pending_edges,
                        &mut pending_by_id,
                        &mut pending_oov,
                    );
                    emitted += 1;
                    emitted < max_per_cursor
                });
            }

            // Also check UserDict T9 matches ending at `col` (stripping inline separators `'1'`/`'\''`)
            if user.has_user_words() {
                let mut stripped = String::with_capacity(24);
                for start in col.saturating_sub(24)..col {
                    if self.columns[start].beam.is_empty() {
                        continue;
                    }
                    let span = &self.input[start..col];
                    stripped.clear();
                    let mut ok = true;
                    for b in span.bytes() {
                        if (b'2'..=b'9').contains(&b) {
                            stripped.push(b as char);
                        } else if b != b'1' && b != b'\'' {
                            ok = false;
                            break;
                        }
                    }
                    if !ok || stripped.is_empty() {
                        continue;
                    }
                    for (syls, word) in user.lookup_user_t9(&stripped) {
                        if check_locks(start, col, syls) {
                            let sv: SmallVec<[SyllableId; 6]> = syls.iter().copied().collect();
                            let lens: SmallVec<[u8; 6]> =
                                sv.iter().map(|s| s.pinyin_len() as u8).collect();
                            let wid = lm.word_id_or_unk(word);
                            push_pending_edge(
                                start as u16,
                                word.as_str(),
                                wid,
                                0,
                                true,
                                PendingSyls::Inline {
                                    syllables: sv,
                                    syl_lens: lens,
                                },
                                unk_id,
                                lm,
                                &mut pending_edges,
                                &mut pending_by_id,
                                &mut pending_oov,
                            );
                        }
                    }
                }
            }
        }

        // 2. Syllable CSR Trie stepping (permanent `!seg_edge.is_tail_only` edges only!):
        let has_nonexact_lock = self.has_nonexact_lock();
        let use_syl_trie_full = self.uses_full_syl_trie(cfg);
        let edges_here = &self.graph.edges_ending_at[col];
        let mut has_stray_separator = false;

        for seg_edge in edges_here {
            if seg_edge.is_tail_only {
                continue;
            }
            if seg_edge.kind == SegEdgeKind::Separator {
                if seg_edge.begin as usize == col - 1 {
                    has_stray_separator = true;
                }
                continue;
            }
            if !use_syl_trie_full && seg_edge.kind != SegEdgeKind::Abbrev {
                continue;
            }
            let begin = seg_edge.begin as usize;
            if self.columns[begin].beam.is_empty() {
                continue;
            }

            // Borrow directly — zero cloning of `syl_cursors` or `user_syl_cursors`!
            let prev_syls = &self.columns[begin].syl_cursors;
            let prev_user_syls = &self.columns[begin].user_syl_cursors;
            let has_user_words = user.has_user_words();
            let edge_span_len = (col - begin) as u8;
            for &(syl, edge_pen) in &seg_edge.syllables {
                // a) Extend multi-syllable cursors
                for &sc in prev_syls {
                    let dict = dicts[sc.dict_idx as usize];
                    let total_pen = sc.penalty_q1000.saturating_add(edge_pen);
                    if syl.is_abbrev() {
                        if is_t9_mode && sc.start > 0 && (sc.syl_lens.len() >= 2 || sc.penalty_q1000 <= -750) {
                            continue;
                        }
                        if is_t9_mode && sc.syl_lens.len() >= 4 {
                            continue;
                        }
                        dict.step_initial(sc.node_idx, syl.initial() as u8, |nid, _| {
                            let mut lens = sc.syl_lens;
                            lens.push(edge_span_len);
                            next_syl_cursors.push(SylCursor {
                                start: sc.start,
                                dict_idx: sc.dict_idx,
                                node_idx: nid,
                                penalty_q1000: total_pen,
                                first_initial: sc.first_initial,
                                syl_lens: lens,
                            });
                        });
                    } else if let Some(nid) = dict.step_syllable(sc.node_idx, syl) {
                        let mut lens = sc.syl_lens;
                        lens.push(edge_span_len);
                        next_syl_cursors.push(SylCursor {
                            start: sc.start,
                            dict_idx: sc.dict_idx,
                            node_idx: nid,
                            penalty_q1000: total_pen,
                            first_initial: sc.first_initial,
                            syl_lens: lens,
                        });
                    }
                }

                // b) Start new root cursors at `begin`
                let root_initial = syl.initial() as u8;
                let mut root_lens = SylLens::new();
                root_lens.push(edge_span_len);
                for (di, dict) in dicts.iter().enumerate() {
                    if syl.is_abbrev() {
                        dict.step_initial(0, root_initial, |nid, _| {
                            next_syl_cursors.push(SylCursor {
                                start: seg_edge.begin,
                                dict_idx: di as u16,
                                node_idx: nid,
                                penalty_q1000: edge_pen,
                                first_initial: root_initial,
                                syl_lens: root_lens,
                            });
                        });
                    } else if let Some(nid) = dict.step_syllable(0, syl) {
                        next_syl_cursors.push(SylCursor {
                            start: seg_edge.begin,
                            dict_idx: di as u16,
                            node_idx: nid,
                            penalty_q1000: edge_pen,
                            first_initial: root_initial,
                            syl_lens: root_lens,
                        });
                    }
                }

                // c) Single- and multi-syllable UserDict words across all modes
                if !syl.is_abbrev() && has_user_words {
                    for usc in prev_user_syls {
                        if usc.syls.len() < 6 {
                            let mut extended = usc.syls.clone();
                            extended.push(syl);
                            if user.has_user_syllable_prefix(&extended) {
                                let total_pen = usc.penalty_q1000.saturating_add(edge_pen);
                                let mut ext_lens = usc.syl_lens.clone();
                                ext_lens.push(edge_span_len);
                                for w in user.lookup_user_syllables(&extended) {
                                    let wid = lm.word_id_or_unk(w);
                                    push_pending_edge(
                                        usc.start,
                                        w.as_str(),
                                        wid,
                                        total_pen as i32,
                                        true,
                                        PendingSyls::Inline {
                                            syllables: extended.clone(),
                                            syl_lens: ext_lens.clone(),
                                        },
                                        unk_id,
                                        lm,
                                        &mut pending_edges,
                                        &mut pending_by_id,
                                        &mut pending_oov,
                                    );
                                }
                                next_user_syl_cursors.push(UserSylCursor {
                                    start: usc.start,
                                    syls: extended,
                                    syl_lens: ext_lens,
                                    penalty_q1000: total_pen,
                                });
                            }
                        }
                    }
                    let single = [syl];
                    if user.has_user_syllable_prefix(&single) {
                        let mut sv: SmallVec<[SyllableId; 6]> = SmallVec::new();
                        sv.push(syl);
                        let mut sl: SmallVec<[u8; 6]> = SmallVec::new();
                        sl.push(edge_span_len);
                        for w in user.lookup_user_syllables(&single) {
                            let wid = lm.word_id_or_unk(w);
                            push_pending_edge(
                                seg_edge.begin,
                                w.as_str(),
                                wid,
                                edge_pen as i32,
                                true,
                                PendingSyls::Inline {
                                    syllables: sv.clone(),
                                    syl_lens: sl.clone(),
                                },
                                unk_id,
                                lm,
                                &mut pending_edges,
                                &mut pending_by_id,
                                &mut pending_oov,
                            );
                        }
                        next_user_syl_cursors.push(UserSylCursor {
                            start: seg_edge.begin,
                            syls: sv,
                            syl_lens: sl,
                            penalty_q1000: edge_pen,
                        });
                    }
                }
            }
        }

        // Deduplicate `(start, dict_idx, node_idx)` keeping best penalty
        if next_syl_cursors.len() > 1 {
            next_syl_cursors.sort_unstable_by(|a, b| {
                a.start
                    .cmp(&b.start)
                    .then_with(|| a.dict_idx.cmp(&b.dict_idx))
                    .then_with(|| a.node_idx.cmp(&b.node_idx))
                    .then_with(|| b.penalty_q1000.cmp(&a.penalty_q1000))
            });
            next_syl_cursors.dedup_by(|a, b| {
                a.start == b.start && a.dict_idx == b.dict_idx && a.node_idx == b.node_idx
            });
        }

        if is_t9_mode && col >= 4 && next_syl_cursors.len() > 1024 {
            cap_syl_cursors(
                &mut next_syl_cursors,
                dicts,
                1024,
                false,
                &mut cap_ranked,
                &mut cap_keep,
            );
        }

        let t9_exact_already_emitted = is_t9_mode && cfg.fuzzy.is_empty() && !has_nonexact_lock;
        emit_syl_cursor_postings(
            self.mode,
            t9_exact_already_emitted,
            &next_syl_cursors,
            dicts,
            &dict_matches_lm,
            &dict_tags,
            cfg,
            unk_id,
            lm,
            &mut lm_id_cache,
            &mut pending_edges,
            &mut pending_by_id,
            &mut pending_oov,
        );

        let carry_cap = if is_t9_mode && col <= 2 { 4096 } else { 512 };
        cap_syl_cursors(
            &mut next_syl_cursors,
            dicts,
            carry_cap,
            true,
            &mut cap_ranked,
            &mut cap_keep,
        );

        // 3. Truncate each `(start -> col)` frame and materialize only the surviving <= frame_size edges
        let (all_edges, edge_groups) = materialize_truncated_edges(
            col,
            is_t9_mode,
            cfg.frame_size,
            dicts,
            &pending_edges,
            &mut syl_scratch,
            &mut by_start_scratch,
        );

        // Restore scratch buffers before running Viterbi
        self.pending_by_id = pending_by_id;
        self.lm_id_cache = lm_id_cache;
        self.syl_scratch = syl_scratch;
        self.cap_ranked_scratch = cap_ranked;
        self.cap_keep_scratch = cap_keep;
        self.by_start_scratch = by_start_scratch;

        // 4. Forward Viterbi Beam Search into column `col` (preparing LM states for next columns)
        let beam = self.run_viterbi_beam(
            col,
            &all_edges,
            &edge_groups,
            has_stray_separator,
            false,
            lm,
            user,
            cfg,
            true,
        );

        self.columns[col] = Column {
            t9_cursors: next_t9_cursors,
            syl_cursors: next_syl_cursors,
            user_syl_cursors: next_user_syl_cursors,
            edges: all_edges,
            beam,
            has_stray_separator,
        };
    }

    /// Compute lightweight ephemeral tail overlay at the final column `col == input.len()`
    /// incrementally: seeds Viterbi directly from `self.columns[col].beam` and evaluates ONLY the
    /// newly added/improved tail edges (`is_tail_only == true`), avoiding any redundant work on
    /// permanent edges.
    fn compute_tail_overlay(
        &mut self,
        col: usize,
        dicts: &[&NdictView],
        lm: &NlmView,
        user: &UserStore,
        cfg: &DecodeConfig,
    ) {
        let is_t9_mode = self.mode == DecoderMode::T9;
        let lm_crc = lm.header_crc32();
        let lm_vocab = lm.vocab_count();
        let unk_id = lm.unk_id();
        let mut dict_matches_lm: SmallVec<[bool; 8]> = SmallVec::with_capacity(dicts.len());
        let mut dict_tags: SmallVec<[u64; 8]> = SmallVec::with_capacity(dicts.len());
        for d in dicts {
            dict_matches_lm.push(d.matches_lm(lm_crc, lm_vocab));
            let tag = ((d.header_crc32() as u64) << 32) ^ (d.entry_count() as u64);
            dict_tags.push(tag.wrapping_mul(0x9E37_79B9_7F4A_7C15));
        }

        let mut pending_by_id = std::mem::take(&mut self.pending_by_id);
        pending_by_id.clear();
        let mut lm_id_cache = std::mem::take(&mut self.lm_id_cache);
        let mut syl_scratch = std::mem::take(&mut self.syl_scratch);
        let mut cap_ranked = std::mem::take(&mut self.cap_ranked_scratch);
        let mut cap_keep = std::mem::take(&mut self.cap_keep_scratch);
        let mut by_start_scratch = std::mem::take(&mut self.by_start_scratch);

        // Step A: Collect tail-only syllable cursors and check for tail stray separator
        let mut tail_syl_cursors: Vec<SylCursor> = Vec::new();
        let mut tail_user_edges: Vec<(u16, &str, u32, i32, SmallVec<[SyllableId; 6]>, SmallVec<[u8; 6]>)> =
            Vec::new();
        let mut tail_adds_stray_sep = false;
        let has_user_words = user.has_user_words();

        for seg_edge in &self.graph.edges_ending_at[col] {
            if !seg_edge.is_tail_only {
                continue;
            }
            if seg_edge.kind == SegEdgeKind::Separator {
                if seg_edge.begin as usize == col - 1 && !self.columns[col].has_stray_separator {
                    tail_adds_stray_sep = true;
                }
                continue;
            }
            let begin = seg_edge.begin as usize;
            if self.columns[begin].beam.is_empty() {
                continue;
            }
            let prev_syls = &self.columns[begin].syl_cursors;
            let prev_user_syls = &self.columns[begin].user_syl_cursors;
            let edge_span_len = (col - begin) as u8;
            for &(syl, edge_pen) in &seg_edge.syllables {
                for &sc in prev_syls {
                    let dict = dicts[sc.dict_idx as usize];
                    let total_pen = sc.penalty_q1000.saturating_add(edge_pen);
                    if syl.is_abbrev() {
                        if is_t9_mode && sc.start > 0 && (sc.syl_lens.len() >= 2 || sc.penalty_q1000 <= -750) {
                            continue;
                        }
                        if is_t9_mode && sc.syl_lens.len() >= 4 {
                            continue;
                        }
                        dict.step_initial(sc.node_idx, syl.initial() as u8, |nid, _| {
                            let mut lens = sc.syl_lens;
                            lens.push(edge_span_len);
                            tail_syl_cursors.push(SylCursor {
                                start: sc.start,
                                dict_idx: sc.dict_idx,
                                node_idx: nid,
                                penalty_q1000: total_pen,
                                first_initial: sc.first_initial,
                                syl_lens: lens,
                            });
                        });
                    } else if let Some(nid) = dict.step_syllable(sc.node_idx, syl) {
                        let mut lens = sc.syl_lens;
                        lens.push(edge_span_len);
                        tail_syl_cursors.push(SylCursor {
                            start: sc.start,
                            dict_idx: sc.dict_idx,
                            node_idx: nid,
                            penalty_q1000: total_pen,
                            first_initial: sc.first_initial,
                            syl_lens: lens,
                        });
                    }
                }
                let root_initial = syl.initial() as u8;
                let mut root_lens = SylLens::new();
                root_lens.push(edge_span_len);
                for (di, dict) in dicts.iter().enumerate() {
                    if syl.is_abbrev() {
                        dict.step_initial(0, root_initial, |nid, _| {
                            tail_syl_cursors.push(SylCursor {
                                start: seg_edge.begin,
                                dict_idx: di as u16,
                                node_idx: nid,
                                penalty_q1000: edge_pen,
                                first_initial: root_initial,
                                syl_lens: root_lens,
                            });
                        });
                    } else if let Some(nid) = dict.step_syllable(0, syl) {
                        tail_syl_cursors.push(SylCursor {
                            start: seg_edge.begin,
                            dict_idx: di as u16,
                            node_idx: nid,
                            penalty_q1000: edge_pen,
                            first_initial: root_initial,
                            syl_lens: root_lens,
                        });
                    }
                }
                if !syl.is_abbrev() && has_user_words {
                    for usc in prev_user_syls {
                        if usc.syls.len() < 6 {
                            let mut extended = usc.syls.clone();
                            extended.push(syl);
                            if user.has_user_syllable_prefix(&extended) {
                                let total_pen = usc.penalty_q1000.saturating_add(edge_pen);
                                let mut ext_lens = usc.syl_lens.clone();
                                ext_lens.push(edge_span_len);
                                for w in user.lookup_user_syllables(&extended) {
                                    let wid = lm.word_id_or_unk(w);
                                    tail_user_edges.push((
                                        usc.start,
                                        w.as_str(),
                                        wid,
                                        total_pen as i32,
                                        extended.clone(),
                                        ext_lens.clone(),
                                    ));
                                }
                            }
                        }
                    }
                    let single = [syl];
                    if user.has_user_syllable_prefix(&single) {
                        let mut sv: SmallVec<[SyllableId; 6]> = SmallVec::new();
                        sv.push(syl);
                        let mut sl: SmallVec<[u8; 6]> = SmallVec::new();
                        sl.push(edge_span_len);
                        for w in user.lookup_user_syllables(&single) {
                            let wid = lm.word_id_or_unk(w);
                            tail_user_edges.push((
                                seg_edge.begin,
                                w.as_str(),
                                wid,
                                edge_pen as i32,
                                sv.clone(),
                                sl.clone(),
                            ));
                        }
                    }
                }
            }
        }

        if tail_syl_cursors.is_empty() && tail_user_edges.is_empty() && !tail_adds_stray_sep {
            self.pending_by_id = pending_by_id;
            self.lm_id_cache = lm_id_cache;
            self.syl_scratch = syl_scratch;
            self.cap_ranked_scratch = cap_ranked;
            self.cap_keep_scratch = cap_keep;
            self.by_start_scratch = by_start_scratch;
            return;
        }

        if tail_syl_cursors.len() > 1 {
            tail_syl_cursors.sort_unstable_by(|a, b| {
                a.start
                    .cmp(&b.start)
                    .then_with(|| a.dict_idx.cmp(&b.dict_idx))
                    .then_with(|| a.node_idx.cmp(&b.node_idx))
                    .then_with(|| b.penalty_q1000.cmp(&a.penalty_q1000))
            });
            tail_syl_cursors.dedup_by(|a, b| {
                a.start == b.start && a.dict_idx == b.dict_idx && a.node_idx == b.node_idx
            });
        }
        if is_t9_mode && col >= 4 && tail_syl_cursors.len() > 1024 {
            cap_syl_cursors(
                &mut tail_syl_cursors,
                dicts,
                1024,
                false,
                &mut cap_ranked,
                &mut cap_keep,
            );
        }

        // Emit ONLY tail postings into `pending_edges` (do NOT copy or re-materialize permanent edges!)
        let mut pending_edges: Vec<PendingEdge<'_>> = Vec::with_capacity(tail_syl_cursors.len() * 4);
        let mut pending_oov: FxHashMap<(u16, &str), usize> = FxHashMap::default();

        for (st, w, wid, pen, sv, sl) in tail_user_edges {
            push_pending_edge(
                st,
                w,
                wid,
                pen,
                true,
                PendingSyls::Inline {
                    syllables: sv,
                    syl_lens: sl,
                },
                unk_id,
                lm,
                &mut pending_edges,
                &mut pending_by_id,
                &mut pending_oov,
            );
        }

        let has_nonexact_lock = self.locks.iter().any(|lk| {
            lk.syllable.is_abbrev() || lk.syllable.pinyin_len() != (lk.end - lk.begin) as usize
        });
        let t9_exact_already_emitted = is_t9_mode && cfg.fuzzy.is_empty() && !has_nonexact_lock;
        emit_syl_cursor_postings(
            self.mode,
            t9_exact_already_emitted,
            &tail_syl_cursors,
            dicts,
            &dict_matches_lm,
            &dict_tags,
            cfg,
            unk_id,
            lm,
            &mut lm_id_cache,
            &mut pending_edges,
            &mut pending_by_id,
            &mut pending_oov,
        );

        let (mut new_tail_edges, mut new_groups) = materialize_truncated_edges(
            col,
            is_t9_mode,
            cfg.frame_size,
            dicts,
            &pending_edges,
            &mut syl_scratch,
            &mut by_start_scratch,
        );

        self.pending_by_id = pending_by_id;
        self.lm_id_cache = lm_id_cache;
        self.syl_scratch = syl_scratch;
        self.cap_ranked_scratch = cap_ranked;
        self.cap_keep_scratch = cap_keep;
        self.by_start_scratch = by_start_scratch;

        if new_tail_edges.is_empty() && !tail_adds_stray_sep {
            return;
        }

        // Combine: existing `perm_edges` keep indices `0..perm_len` (so seeded permanent `BeamNode`s
        // retain valid `edge_idx` with ZERO Viterbi recomputation!); append ONLY `new_tail_edges`
        // shifted by `perm_len` and run Viterbi ONLY over `new_tail_edges`!
        let perm_len = self.columns[col].edges.len();
        let mut combined_edges = Vec::with_capacity(perm_len + new_tail_edges.len());
        combined_edges.extend(self.columns[col].edges.iter().cloned());
        combined_edges.append(&mut new_tail_edges);
        for g in &mut new_groups {
            g.1 += perm_len;
            g.2 += perm_len;
        }

        let beam = self.run_viterbi_beam(
            col,
            &combined_edges,
            &new_groups,
            tail_adds_stray_sep,
            true, // seed from `self.columns[col].beam`!
            lm,
            user,
            cfg,
            false,
        );

        self.tail_col = Some(Column {
            t9_cursors: Vec::new(),
            syl_cursors: Vec::new(),
            user_syl_cursors: Vec::new(),
            edges: combined_edges,
            beam,
            has_stray_separator: self.columns[col].has_stray_separator || tail_adds_stray_sep,
        });
    }

    #[allow(clippy::too_many_arguments)]
    fn run_viterbi_beam(
        &mut self,
        col: usize,
        all_edges: &[WordEdge],
        edge_groups: &[(u16, usize, usize)],
        has_stray_separator: bool,
        seed_from_perm_beam: bool,
        lm: &NlmView,
        user: &UserStore,
        cfg: &DecodeConfig,
        prepare_beam_states: bool,
    ) -> Vec<BeamNode> {
        let is_t9_mode = self.mode == DecoderMode::T9;
        let unk_id = lm.unk_id();
        let has_user_history = user.has_history();
        let allow_prune = cfg.beam_size > 0 && !(is_t9_mode && (2..=4).contains(&col));

        let mut best_by_state = std::mem::take(&mut self.viterbi_scratch);
        best_by_state.clear();
        let mut scores_buf = std::mem::take(&mut self.viterbi_scores_scratch);

        let compute_cutoff =
            |map: &FxHashMap<(LmState, u64), BeamNode>, k: usize, buf: &mut Vec<i32>| -> i32 {
                if map.len() < k {
                    return i32::MIN;
                }
                buf.clear();
                buf.extend(map.values().map(|bn| bn.score));
                let idx = k - 1;
                let (_, nth, _) = buf.select_nth_unstable_by(idx, |a, b| b.cmp(a));
                *nth
            };

        if seed_from_perm_beam {
            for bn in &self.columns[col].beam {
                let oov_tag = if bn.edge_idx != u16::MAX {
                    let e = &all_edges[bn.edge_idx as usize];
                    if e.word_id == unk_id {
                        let mut h = 0xcbf29ce484222325u64;
                        for &b in e.word.as_bytes() {
                            h ^= b as u64;
                            h = h.wrapping_mul(0x100000001b3);
                        }
                        h.max(1)
                    } else {
                        0u64
                    }
                } else {
                    0u64
                };
                best_by_state.insert((bn.lm_state, oov_tag), bn.clone());
            }
        }

        let mut cutoff = if allow_prune {
            compute_cutoff(&best_by_state, cfg.beam_size, &mut scores_buf)
        } else {
            i32::MIN
        };

        // Order edge groups by highest optimistic score first so `cutoff` tightens immediately
        let mut ordered_groups: SmallVec<[(i32, u16, usize, usize); 24]> =
            SmallVec::with_capacity(edge_groups.len());
        for &(start, g_start, g_end) in edge_groups {
            let prev_beam = &self.columns[start as usize].beam;
            if prev_beam.is_empty() || g_start >= g_end {
                continue;
            }
            // Edges within each group are initially sorted by descending `uni_prob + dict_cost`
            let top_e = &all_edges[g_start];
            let est = prev_beam[0]
                .score
                .saturating_add(top_e.uni_prob_q1000)
                .saturating_add(top_e.dict_cost_q1000);
            ordered_groups.push((est, start, g_start, g_end));
        }
        if ordered_groups.len() > 1 {
            ordered_groups.sort_unstable_by(|a, b| b.0.cmp(&a.0));
        }

        let mut sorted_eis: SmallVec<[usize; 64]> = SmallVec::new();
        let mut oov_tags: SmallVec<[u64; 64]> = SmallVec::new();
        let mut maybe_user: SmallVec<[bool; 64]> = SmallVec::new();

        for &(_, start, g_start, g_end) in &ordered_groups {
            let prev_col = start as usize;
            let prev_beam = &self.columns[prev_col].beam;
            let glen = g_end - g_start;
            sorted_eis.clear();
            oov_tags.clear();
            maybe_user.clear();
            let mut group_max_dict = i32::MIN / 4;
            let mut group_max_rank = i32::MIN / 4;
            let mut group_has_user = false;
            for ei in g_start..g_end {
                sorted_eis.push(ei);
                let edge = &all_edges[ei];
                group_max_dict = group_max_dict.max(edge.dict_cost_q1000);
                group_max_rank = group_max_rank.max(edge.uni_prob_q1000 + edge.dict_cost_q1000);
                let oov_tag = if edge.word_id == unk_id {
                    let mut h = 0xcbf29ce484222325u64;
                    for &b in edge.word.as_bytes() {
                        h ^= b as u64;
                        h = h.wrapping_mul(0x100000001b3);
                    }
                    h.max(1)
                } else {
                    0u64
                };
                oov_tags.push(oov_tag);
                if has_user_history {
                    let hu = user.has_unigram(&edge.word);
                    if hu {
                        group_has_user = true;
                    }
                    maybe_user.push(hu);
                }
            }
            if glen > 1 {
                sorted_eis.sort_unstable_by_key(|&ei| all_edges[ei].word_id);
            }

            // Outer loop over `prev_beam` keeps each beam node's bigram/trigram slices L1-resident
            // while sweeping `sorted_eis` in strictly non-decreasing `word_id` order, pruning
            // any transition mathematically guaranteed to fall strictly below the exact Top-K cutoff.
            for (bi, pnode) in prev_beam.iter().enumerate() {
                if allow_prune && cutoff > i32::MIN && !group_has_user {
                    let hit_ub = pnode
                        .score
                        .saturating_add(pnode.prep_lm.max_hit_q1000)
                        .saturating_add(group_max_dict);
                    let uni_ub = pnode
                        .score
                        .saturating_add(pnode.prep_lm.bi_bow_q1000)
                        .saturating_add(group_max_rank);
                    if hit_ub.max(uni_ub) < cutoff {
                        continue;
                    }
                }

                let mut tri_lo = pnode.prep_lm.tri_start;
                let mut bi_lo = pnode.prep_lm.bi_start;
                let prev_word_str = if group_has_user {
                    self.resolve_prev_word(prev_col, bi)
                } else {
                    None
                };
                let mut changed_top = false;

                for &ei in &sorted_eis {
                    let edge = &all_edges[ei];
                    let local_idx = ei - g_start;
                    let edge_has_user = group_has_user && maybe_user[local_idx];

                    if allow_prune && cutoff > i32::MIN && !edge_has_user {
                        let hit_ub = pnode
                            .score
                            .saturating_add(pnode.prep_lm.max_hit_q1000)
                            .saturating_add(edge.dict_cost_q1000);
                        let uni_ub = pnode
                            .score
                            .saturating_add(pnode.prep_lm.bi_bow_q1000)
                            .saturating_add(edge.uni_prob_q1000)
                            .saturating_add(edge.dict_cost_q1000);
                        if hit_ub.max(uni_ub) < cutoff {
                            continue;
                        }
                    }

                    let lm_p = lm.score_prepared_monotonic(
                        &pnode.prep_lm,
                        edge.word_id,
                        edge.uni_prob_q1000,
                        &mut tri_lo,
                        &mut bi_lo,
                    );
                    let user_boost = if edge_has_user {
                        effective_user_boost(is_t9_mode, edge, lm_p, prev_word_str, user)
                    } else {
                        0
                    };
                    let total = pnode.score + lm_p + edge.dict_cost_q1000 + user_boost;
                    if allow_prune && total < cutoff {
                        continue;
                    }

                    let next_state = pnode.lm_state.advance(edge.word_id);
                    let oov_tag = oov_tags[local_idx];
                    match best_by_state.entry((next_state, oov_tag)) {
                        std::collections::hash_map::Entry::Occupied(mut occ) => {
                            let cur = occ.get_mut();
                            if total > cur.score {
                                cur.score = total;
                                cur.prev_col = start;
                                cur.prev_beam_idx = bi as u16;
                                cur.edge_idx = ei as u16;
                                changed_top = true;
                            }
                        }
                        std::collections::hash_map::Entry::Vacant(vac) => {
                            vac.insert(BeamNode {
                                score: total,
                                lm_state: next_state,
                                prep_lm: PreparedLmState::EMPTY,
                                prev_col: start,
                                prev_beam_idx: bi as u16,
                                edge_idx: ei as u16,
                            });
                            changed_top = true;
                        }
                    }
                }

                if allow_prune && changed_top && best_by_state.len() >= cfg.beam_size {
                    let new_c = compute_cutoff(&best_by_state, cfg.beam_size, &mut scores_buf);
                    if new_c > cutoff {
                        cutoff = new_c;
                    }
                }
            }
        }

        if has_stray_separator {
            let prev_beam = &self.columns[col - 1].beam;
            for (bi, pnode) in prev_beam.iter().enumerate() {
                let hop_score = pnode.score.saturating_sub(1500);
                if allow_prune && hop_score < cutoff {
                    continue;
                }
                let oov_tag = if pnode.lm_state.prev1 == unk_id {
                    if let Some(pw) = self.resolve_prev_word(col - 1, bi) {
                        let mut h = 0xcbf29ce484222325u64;
                        for b in pw.as_bytes() {
                            h ^= *b as u64;
                            h = h.wrapping_mul(0x100000001b3);
                        }
                        h.max(1)
                    } else {
                        0u64
                    }
                } else {
                    0u64
                };
                best_by_state
                    .entry((pnode.lm_state, oov_tag))
                    .and_modify(|cur| {
                        if hop_score > cur.score {
                            cur.score = hop_score;
                            cur.prep_lm = pnode.prep_lm;
                            cur.prev_col = (col - 1) as u16;
                            cur.prev_beam_idx = bi as u16;
                            cur.edge_idx = u16::MAX;
                        }
                    })
                    .or_insert(BeamNode {
                        score: hop_score,
                        lm_state: pnode.lm_state,
                        prep_lm: pnode.prep_lm,
                        prev_col: (col - 1) as u16,
                        prev_beam_idx: bi as u16,
                        edge_idx: u16::MAX,
                    });
            }
        }

        let mut beam: Vec<BeamNode> = best_by_state.drain().map(|(_, v)| v).collect();
        self.viterbi_scratch = best_by_state;
        self.viterbi_scores_scratch = scores_buf;

        beam.sort_unstable_by(|a, b| {
            b.score
                .cmp(&a.score)
                .then_with(|| a.lm_state.prev1.cmp(&b.lm_state.prev1))
                .then_with(|| a.lm_state.prev2.cmp(&b.lm_state.prev2))
        });
        if is_t9_mode && (2..=4).contains(&col) && beam.len() > cfg.beam_size {
            let mut kept: Vec<BeamNode> = Vec::with_capacity(cfg.beam_size + 6);
            let mut extra_pure: Vec<BeamNode> = Vec::with_capacity(6);
            for (idx, bn) in beam.into_iter().enumerate() {
                if idx < cfg.beam_size {
                    kept.push(bn);
                } else if extra_pure.len() < 6 && bn.prev_col == 0 && bn.edge_idx != u16::MAX {
                    let e = &all_edges[bn.edge_idx as usize];
                    if e.syl_lens.len() == col && e.syl_lens.iter().all(|&l| l == 1) {
                        extra_pure.push(bn);
                    }
                }
            }
            kept.extend(extra_pure);
            beam = kept;
        } else {
            beam.truncate(cfg.beam_size);
        }

        if prepare_beam_states {
            for bn in &mut beam {
                if bn.edge_idx != u16::MAX {
                    bn.prep_lm = lm.prepare_state(bn.lm_state);
                }
            }
        }
        beam
    }

    fn resolve_prev_word(&self, prev_col: usize, bi: usize) -> Option<&str> {
        let mut c = prev_col;
        let mut b_idx = bi;
        while c > 0 {
            let col_ref = self.view_col(c);
            let node = &col_ref.beam[b_idx];
            if node.edge_idx != u16::MAX {
                return Some(col_ref.edges[node.edge_idx as usize].word.as_str());
            }
            if node.prev_col as usize >= c {
                break;
            }
            c = node.prev_col as usize;
            b_idx = node.prev_beam_idx as usize;
        }
        self.prefix_prev_word.as_deref()
    }

    pub(crate) fn beam_snapshot(&self, _lm: &NlmView, user: &UserStore) -> BeamLattice {
        let end = (1..=self.input.len()).rev().find(|&c| !self.view_col(c).beam.is_empty()).unwrap_or(0);
        let columns: Vec<_> = (0..=end).map(|c| self.view_col(c).edges.clone()).collect();
        let hop = (0..=end).map(|c| self.view_col(c).beam.iter().any(|h| h.edge_idx == u16::MAX)).collect();
        let mut protected = vec![false; end + 1];
        let mut c = end;
        let mut bi = 0;
        while c > 0 {
            protected[c] = true;
            let h = &self.view_col(c).beam[bi];
            c = h.prev_col as usize;
            bi = h.prev_beam_idx as usize;
        }
        let boosts = UserBoostSnapshot::capture(&columns, self.prefix_prev_word.as_deref(), user);
        BeamLattice {
            columns,
            hop,
            protected,
            prefix_lm_state: self.prefix_lm_state,
            prefix_prev_word: self.prefix_prev_word.clone(),
            boosts,
            is_t9: self.mode == DecoderMode::T9,
        }
    }
}

// Capture only personal probabilities. The trigram score depends on the
// actual beam hypothesis and is already computed during off-lock decoding.
#[derive(Default)]
struct UserBoostSnapshot {
    uni_prob: FxHashMap<String, f64>,
    bi_prob: FxHashMap<String, FxHashMap<String, f64>>,
}

impl UserBoostSnapshot {
    fn capture(columns: &[Vec<WordEdge>], prefix: Option<&str>, user: &UserStore) -> Self {
        let mut snapshot = Self::default();
        if !user.has_history() {
            return snapshot;
        }
        for word in columns.iter().flatten().map(|e| e.word.as_str()).chain(prefix) {
            if !snapshot.uni_prob.contains_key(word) {
                if let Some(prob) = user.effective_user_prob(None, word) {
                    snapshot.uni_prob.insert(word.to_owned(), prob);
                }
            }
        }
        for prev in snapshot.uni_prob.keys() {
            let mut row = FxHashMap::default();
            for word in user.bigram_targets(prev) {
                if snapshot.uni_prob.contains_key(word) {
                    if let Some(prob) = user.effective_user_prob(Some(prev), word) {
                        row.insert(word.to_owned(), prob);
                    }
                }
            }
            if !row.is_empty() {
                snapshot.bi_prob.insert(prev.clone(), row);
            }
        }
        snapshot
    }

    fn boost(&self, is_t9: bool, edge: &WordEdge, prev: Option<&str>, base: i32) -> i32 {
        let prob = prev
            .and_then(|p| self.bi_prob.get(p))
            .and_then(|row| row.get(&edge.word))
            .or_else(|| self.uni_prob.get(&edge.word));
        prob.map_or(0, |&p| {
            clamp_user_boost(is_t9, edge, UserStore::score_boost_from_user_prob(p, base))
        })
    }
}

pub(crate) struct BeamLattice {
    columns: Vec<Vec<WordEdge>>,
    hop: Vec<bool>,
    protected: Vec<bool>,
    prefix_lm_state: LmState,
    prefix_prev_word: Option<String>,
    boosts: UserBoostSnapshot,
    is_t9: bool,
}

impl BeamLattice {
    /// Second pass over the immutable input lattice. The first-pass beam supplies
    /// endpoints, separator hops and a protected path, never a recombination key.
    pub(crate) fn neural_guided_decode(
        &self,
        lm: &NlmView,
        nnlm: &nona_nn::NnlmView,
        tree: &mut nona_nn::KvTreeSession,
        root: u32,
        cfg: &crate::session::EngineConfig,
    ) -> Vec<(DecodedPath, f32)> {
        #[derive(Clone)]
        struct NeuralBeamHyp {
            kv_node: u32,
            lm_state: LmState,
            prep_lm: PreparedLmState,
            lattice_score: i32,
            nn_log10: f32,
            combined: f64,
            char_count: u16,
            prev_col: u16,
            prev_hyp_idx: u16,
            edge_idx: u16,
        }
        struct Proposal<'a> {
            parent: u32,
            word: &'a str,
            start: usize,
            bi: usize,
            ei: u16,
            lattice: i32,
            chars: u16,
            est: f64,
        }

        let end = self.columns.len() - 1;
        let hop = &self.hop;
        let protected = &self.protected;
        let mut back = vec![i32::MIN; end + 1];
        back[end] = 0;
        for c in (1..=end).rev() {
            if back[c] == i32::MIN {
                continue;
            }
            let edges = &self.columns[c];
            for e in edges {
                let start = e.start as usize;
                let future = back[c].saturating_add(e.uni_prob_q1000).saturating_add(e.dict_cost_q1000);
                back[start] = back[start].max(future);
            }
            if hop[c] {
                back[c - 1] = back[c - 1].max(back[c].saturating_sub(1500));
            }
        }

        // Compare complete paths in the same unigram units in both directions.
        // Always protect the best contextual first-pass path as well.
        let mut forward = vec![i32::MIN; end + 1];
        forward[0] = 0;
        for c in 1..=end {
            if back[c] == i32::MIN {
                continue;
            }
            for e in &self.columns[c] {
                let prev = forward[e.start as usize];
                if prev != i32::MIN {
                    forward[c] = forward[c]
                        .max(prev.saturating_add(e.uni_prob_q1000).saturating_add(e.dict_cost_q1000));
                }
            }
            if hop[c] {
                forward[c] = forward[c].max(forward[c - 1].saturating_sub(1500));
            }
        }
        const COLUMN_MARGIN_Q1000: i32 = 4_000;
        let beta = cfg.neural_beta_q1000;
        let bonus = cfg.neural_len_bonus_q1000;
        let budget = cfg.neural_beam_expand.max(1);
        let mut beams = vec![Vec::new(); end + 1];
        beams[0].push(NeuralBeamHyp {
            kv_node: root,
            lm_state: self.prefix_lm_state,
            prep_lm: lm.prepare_state(self.prefix_lm_state),
            lattice_score: 0,
            nn_log10: 0.0,
            combined: 0.0,
            char_count: 0,
            prev_col: 0,
            prev_hyp_idx: 0,
            edge_idx: u16::MAX,
        });
        let mut proposals: Vec<Proposal> = Vec::new();
        let mut unique = FxHashMap::default();
        let mut counts = FxHashMap::default();
        let mut batch = Vec::new();
        let mut seen = FxHashSet::default();
        for c in 1..=end {
            if back[c] == i32::MIN {
                continue;
            }
            if !protected[c]
                && forward[c].saturating_add(back[c]) < back[0].saturating_sub(COLUMN_MARGIN_Q1000)
            {
                continue;
            }
            let edges = &self.columns[c];
            proposals.clear();
            unique.clear();
            for ei in 0..edges.len() + hop[c] as usize {
                let edge = edges.get(ei);
                let (start, word, idx) = match edge {
                    Some(e) => (e.start as usize, e.word.as_str(), ei as u16),
                    None => (c - 1, "", u16::MAX),
                };
                let chars = word.chars().count() as u16;
                let learned = self.boosts.uni_prob.contains_key(word);
                for (bi, prev) in beams[start].iter().enumerate() {
                    let step = if let Some(e) = edge {
                        let p = lm.score_prepared(&prev.prep_lm, e.word_id, e.uni_prob_q1000);
                        let boost = if learned {
                            let mut at = start;
                            let mut h = prev;
                            while at > 0 && h.edge_idx == u16::MAX {
                                at = h.prev_col as usize;
                                h = &beams[at][h.prev_hyp_idx as usize];
                            }
                            let prev_word = if at == 0 {
                                self.prefix_prev_word.as_deref()
                            } else {
                                Some(self.columns[at][h.edge_idx as usize].word.as_str())
                            };
                            self.boosts.boost(self.is_t9, e, prev_word, p)
                        } else {
                            0
                        };
                        p + e.dict_cost_q1000 + boost
                    } else {
                        -1500
                    };
                    let lattice = prev.lattice_score + step;
                    let index = *unique.entry((prev.kv_node, word)).or_insert(proposals.len());
                    let proposal = Proposal {
                        parent: prev.kv_node,
                        word,
                        start,
                        bi,
                        ei: idx,
                        lattice,
                        chars: prev.char_count + chars,
                        est: prev.combined + step as f64 + bonus * chars as f64,
                    };
                    if index == proposals.len() {
                        proposals.push(proposal);
                    } else if lattice > proposals[index].lattice {
                        proposals[index] = proposal;
                    }
                }
            }
            if proposals.is_empty() {
                continue;
            }
            if proposals.len() > budget {
                proposals.sort_by(|a, b| b.est.total_cmp(&a.est));
                // Reserve up to two per distinct prefix when feasible. The root
                // competes for all spare slots, including single-parent columns.
                counts.clear();
                for p in &proposals {
                    counts.entry(p.parent).or_insert(0usize);
                }
                let quota = (budget / counts.len()).min(2);
                if quota > 0 {
                    let mut reserved = 0;
                    for i in 0..proposals.len() {
                        let count = counts.get_mut(&proposals[i].parent).unwrap();
                        if *count < quota {
                            *count += 1;
                            proposals[reserved..=i].rotate_right(1);
                            reserved += 1;
                        }
                    }
                }
                proposals.truncate(budget);
            }
            batch.clear();
            batch.extend(proposals.iter().map(|p| (p.parent, p.word)));
            let scores = tree.score_text_extensions(nnlm, &batch);
            let mut next = Vec::with_capacity(scores.len());
            for (p, (kv_node, delta)) in proposals.iter().zip(scores) {
                let prev = &beams[p.start][p.bi];
                let nn_log10 = prev.nn_log10 + delta;
                let lm_state = if p.ei == u16::MAX {
                    prev.lm_state
                } else {
                    prev.lm_state.advance(edges[p.ei as usize].word_id)
                };
                next.push(NeuralBeamHyp {
                    kv_node,
                    lm_state,
                    prep_lm: prev.prep_lm,
                    lattice_score: p.lattice,
                    nn_log10,
                    char_count: p.chars,
                    combined: p.lattice as f64 + beta * nn_log10 as f64 + bonus * p.chars as f64,
                    prev_col: p.start as u16,
                    prev_hyp_idx: p.bi as u16,
                    edge_idx: p.ei,
                });
            }
            next.sort_by(|a, b| b.combined.total_cmp(&a.combined));
            seen.clear();
            next.retain(|h| seen.insert(h.kv_node));
            next.truncate(cfg.neural_beam_size.min(u16::MAX as usize));
            for h in &mut next {
                h.prep_lm = lm.prepare_state(h.lm_state);
            }
            beams[c] = next;
        }

        beams[end]
            .iter()
            .map(|hyp| {
                let eos = lm.eos_id();
                let eos_score = if eos == u32::MAX { 0 } else { lm.score(hyp.lm_state, eos).0 };
                let score = hyp.lattice_score + eos_score;
                let mut segments = Vec::new();
                let mut c = end;
                let mut h = hyp;
                while c > 0 {
                    if h.edge_idx != u16::MAX {
                        let e = &self.columns[c][h.edge_idx as usize];
                        segments.push(DecodedSegment {
                            start: e.start,
                            end: e.end,
                            word: e.word.clone(),
                            syllables: e.syllables.clone(),
                            syl_lens: e.syl_lens.clone(),
                            is_user_word: e.is_user_word,
                        });
                    }
                    c = h.prev_col as usize;
                    h = &beams[c][h.prev_hyp_idx as usize];
                }
                segments.reverse();
                let sentence = segments.iter().map(|s| s.word.as_str()).collect();
                (DecodedPath { sentence, score, end_col: end as u16, segments }, hyp.nn_log10)
            })
            .collect()
    }

}

impl IncrementalDecoder {
    /// Extract Top-K distinct full-sentence paths using A* backward search over the flat Arena columns.
    pub fn nbest_sentences(&self, lm: &NlmView, user: &UserStore, max_k: usize) -> Vec<DecodedPath> {
        let n = self.input.len();
        if n == 0 || n >= self.columns.len() {
            return Vec::new();
        }
        let mut end_col = n;
        while end_col > 0 && self.view_col(end_col).beam.is_empty() {
            end_col -= 1;
        }
        if end_col == 0 {
            return Vec::new();
        }

        let eos_id = lm.eos_id();
        let has_user_history = user.has_history();

        #[derive(Clone)]
        struct AStarNode {
            f_score: i32,
            suffix_score: i32,
            col: u16,
            beam_idx: u16,
            rev_edges: SmallVec<[(u16, u16); 12]>,
        }
        impl Eq for AStarNode {}
        impl PartialEq for AStarNode {
            fn eq(&self, other: &Self) -> bool {
                self.f_score == other.f_score
            }
        }
        impl Ord for AStarNode {
            fn cmp(&self, other: &Self) -> Ordering {
                self.f_score.cmp(&other.f_score)
            }
        }
        impl PartialOrd for AStarNode {
            fn partial_cmp(&self, other: &Self) -> Option<Ordering> {
                Some(self.cmp(other))
            }
        }

        let mut heap = BinaryHeap::new();
        for (bi, bn) in self.view_col(end_col).beam.iter().enumerate() {
            let (eos_p, _) = if eos_id != u32::MAX {
                lm.score(bn.lm_state, eos_id)
            } else {
                (0, bn.lm_state)
            };
            heap.push(AStarNode {
                f_score: bn.score + eos_p,
                suffix_score: eos_p,
                col: end_col as u16,
                beam_idx: bi as u16,
                rev_edges: SmallVec::new(),
            });
        }

        let mut seen = FxHashSet::default();
        let mut results = Vec::with_capacity(max_k);
        let mut expansions = 0usize;

        while let Some(node) = heap.pop() {
            if node.col == 0 {
                let mut segs = Vec::with_capacity(node.rev_edges.len());
                let mut sentence = String::new();
                for &(ec, ei) in node.rev_edges.iter().rev() {
                    let edge = &self.view_col(ec as usize).edges[ei as usize];
                    sentence.push_str(&edge.word);
                    segs.push(DecodedSegment {
                        start: edge.start,
                        end: edge.end,
                        word: edge.word.clone(),
                        syllables: edge.syllables.clone(),
                        syl_lens: edge.syl_lens.clone(),
                        is_user_word: edge.is_user_word,
                    });
                }
                if seen.insert(sentence.clone()) {
                    results.push(DecodedPath {
                        sentence,
                        score: node.f_score,
                        end_col: end_col as u16,
                        segments: segs,
                    });
                    if results.len() >= max_k {
                        break;
                    }
                }
                continue;
            }

            expansions += 1;
            if expansions > max_k * 48 {
                break;
            }

            let cur_col = node.col as usize;
            let cur_col_ref = self.view_col(cur_col);
            let bn = &cur_col_ref.beam[node.beam_idx as usize];
            if bn.edge_idx == u16::MAX {
                heap.push(AStarNode {
                    f_score: node.f_score,
                    suffix_score: node.suffix_score,
                    col: bn.prev_col,
                    beam_idx: bn.prev_beam_idx,
                    rev_edges: node.rev_edges,
                });
                continue;
            }

            let chosen_edge = &cur_col_ref.edges[bn.edge_idx as usize];
            {
                let prev_score = self.columns[bn.prev_col as usize].beam[bn.prev_beam_idx as usize].score;
                let step_cost = bn.score - prev_score;
                let mut rev = node.rev_edges.clone();
                rev.push((node.col, bn.edge_idx));
                heap.push(AStarNode {
                    f_score: prev_score + step_cost + node.suffix_score,
                    suffix_score: step_cost + node.suffix_score,
                    col: bn.prev_col,
                    beam_idx: bn.prev_beam_idx,
                    rev_edges: rev,
                });
            }

            if max_k > 1 {
                let prev_col = chosen_edge.start as usize;
                let edge_has_user = has_user_history && user.has_unigram(&chosen_edge.word);
                for (pbi, pnode) in self.columns[prev_col].beam.iter().enumerate().take(6) {
                    if pbi as u16 == bn.prev_beam_idx {
                        continue;
                    }
                    let next_st = pnode.lm_state.advance(chosen_edge.word_id);
                    if next_st != bn.lm_state {
                        continue;
                    }
                    let lm_p = lm.score_prepared(
                        &pnode.prep_lm,
                        chosen_edge.word_id,
                        chosen_edge.uni_prob_q1000,
                    );
                    let user_boost = if edge_has_user {
                        let prev_word_str = self.resolve_prev_word(prev_col, pbi);
                        effective_user_boost(
                            self.mode == DecoderMode::T9,
                            chosen_edge,
                            lm_p,
                            prev_word_str,
                            user,
                        )
                    } else {
                        0
                    };
                    let step_cost = lm_p + chosen_edge.dict_cost_q1000 + user_boost;
                    let mut rev = node.rev_edges.clone();
                    rev.push((node.col, bn.edge_idx));
                    heap.push(AStarNode {
                        f_score: pnode.score + step_cost + node.suffix_score,
                        suffix_score: step_cost + node.suffix_score,
                        col: chosen_edge.start,
                        beam_idx: pbi as u16,
                        rev_edges: rev,
                    });
                }
            }
        }
        results
    }

    /// Extract top whole-word pure-initial T9 abbreviations spanning `0..n` directly from column `n` edges.
    pub fn top_t9_pure_abbrevs(
        &self,
        lm: &NlmView,
        user: &UserStore,
        limit: usize,
    ) -> Vec<DecodedPath> {
        let n = self.input.len();
        if self.mode != DecoderMode::T9 || !(2..=4).contains(&n) || n >= self.columns.len() || limit == 0 {
            return Vec::new();
        }
        let Some(col0_bn) = self.columns[0].beam.first() else {
            return Vec::new();
        };
        let eos_id = lm.eos_id();
        let prev_w = self.prefix_prev_word.as_deref();
        let has_user_history = user.has_history();
        let mut hits: Vec<(i32, &WordEdge)> = Vec::new();
        for e in &self.view_col(n).edges {
            if e.start == 0 && e.syl_lens.len() == n && e.syl_lens.iter().all(|&l| l == 1) {
                let lm_p = lm.score_prepared(&col0_bn.prep_lm, e.word_id, e.uni_prob_q1000);
                let ns = col0_bn.lm_state.advance(e.word_id);
                let (eos_p, _) = if eos_id != u32::MAX {
                    lm.score(ns, eos_id)
                } else {
                    (0, ns)
                };
                let ub = if has_user_history {
                    effective_user_boost(true, e, lm_p, prev_w, user)
                } else {
                    0
                };
                let score = col0_bn.score + lm_p + eos_p + e.dict_cost_q1000 + ub;
                hits.push((score, e));
            }
        }
        hits.sort_unstable_by(|a, b| b.0.cmp(&a.0).then_with(|| a.1.word.cmp(&b.1.word)));
        hits.into_iter()
            .take(limit)
            .map(|(score, e)| DecodedPath {
                sentence: e.word.clone(),
                score,
                end_col: n as u16,
                segments: vec![DecodedSegment {
                    start: e.start,
                    end: e.end,
                    word: e.word.clone(),
                    syllables: e.syllables.clone(),
                    syl_lens: e.syl_lens.clone(),
                    is_user_word: e.is_user_word,
                }],
            })
            .collect()
    }

    /// Collect prefix candidates starting at `from_pos` (partial words & all single-syllable characters).
    pub fn prefix_candidates_from(
        &mut self,
        from_pos: usize,
        dicts: &[&NdictView],
        lm: &NlmView,
        user: &UserStore,
        limit: usize,
    ) -> Vec<(String, u16, i32, SmallVec<[SyllableId; 6]>, bool)> {
        let n = self.input.len();
        self.prefix_candidates_range(from_pos, from_pos + 1, n, dicts, lm, user, limit)
    }

    /// Collect prefix candidates starting at `from_pos` whose end column falls in `min_end..=max_end`.
    /// Uses the per-`(dict, SyllableId)` cache for uncapped single-syllable characters to eliminate
    /// repeated dictionary traversal and LM string lookups across keystrokes.
    #[allow(clippy::too_many_arguments)]
    pub fn prefix_candidates_range(
        &mut self,
        from_pos: usize,
        min_end: usize,
        max_end: usize,
        dicts: &[&NdictView],
        lm: &NlmView,
        user: &UserStore,
        limit: usize,
    ) -> Vec<(String, u16, i32, SmallVec<[SyllableId; 6]>, bool)> {
        let n = self.input.len();
        let hi = max_end.min(n);
        let lo = min_end.max(from_pos + 1);
        if from_pos >= n || lo > hi || limit == 0 {
            return Vec::new();
        }
        self.sync_lm_caches(lm);
        let lm_crc = lm.header_crc32();
        let lm_vocab = lm.vocab_count();
        let has_user_history = user.has_history();
        let has_user_words = user.has_user_words();

        let mut out: Vec<(String, u16, i32, SmallVec<[SyllableId; 6]>, bool)> = Vec::new();
        let prev_word = self.prefix_prev_word.as_deref();

        // Collect all valid full/locked single-syllable edges starting at `from_pos` within `lo..=hi`
        let lock_at_start = self
            .locks
            .iter()
            .find(|lk| lk.begin as usize == from_pos)
            .copied();
        let mut single_syls_by_end: SmallVec<[(usize, SmallVec<[(SyllableId, i16); 16]>); 6]> =
            SmallVec::new();
        if lo <= from_pos + 6 {
            if let Some(edges) = self.graph.edges_starting_at.get(from_pos) {
                for e in edges {
                    if e.kind != SegEdgeKind::Full && e.kind != SegEdgeKind::Locked {
                        continue;
                    }
                    let end_col = e.end as usize;
                    if end_col < lo || end_col > hi {
                        continue;
                    }
                    for &(syl, pen) in &e.syllables {
                        if syl.is_abbrev() {
                            continue;
                        }
                        if self.mode == DecoderMode::T9 && pen <= -1400 {
                            continue;
                        }
                        if let Some(lk) = lock_at_start {
                            if lk.end != e.end {
                                continue;
                            }
                            if lk.syllable.is_abbrev() {
                                if syl.initial() != lk.syllable.initial() {
                                    continue;
                                }
                            } else if syl != lk.syllable {
                                continue;
                            }
                        }
                        if let Some(slot) = single_syls_by_end.iter_mut().find(|(ec, _)| *ec == end_col) {
                            slot.1.push((syl, pen));
                        } else {
                            let mut sv = SmallVec::new();
                            sv.push((syl, pen));
                            single_syls_by_end.push((end_col, sv));
                        }
                    }
                }
            }
        }

        // Warm single-syllable cache before borrowing `self.columns` / `self.prefix_prev_word`
        for (_, syl_list) in &single_syls_by_end {
            for &(syl, _) in syl_list {
                for dict in dicts {
                    let key = (dict.header_crc32(), dict.entry_count() as u32, syl.0);
                    if !self.single_syl_cache.contains_key(&key) {
                        let d_matches = dict.matches_lm(lm_crc, lm_vocab);
                        let mut cached = Vec::new();
                        dict.lookup_syllables(&[syl], |entry| {
                            let wid = if d_matches && entry.lm_word_id != u32::MAX {
                                entry.lm_word_id
                            } else {
                                lm.word_id_or_unk(entry.word)
                            };
                            let base_score_q1000 = lm.unigram_score(wid) + entry.cost_q1000 as i32;
                            cached.push(CachedSingleChar {
                                word_off: entry.word_off,
                                word_len: entry.word.len() as u16,
                                word_id: wid,
                                base_score_q1000,
                            });
                            true
                        });
                        // Pre-sort descending once on cache fill so single-syllable queries can stream directly
                        cached.sort_unstable_by(|a, b| {
                            b.base_score_q1000.cmp(&a.base_score_q1000).then_with(|| {
                                dict.string_slice(a.word_off, a.word_len)
                                    .cmp(dict.string_slice(b.word_off, b.word_len))
                            })
                        });
                        self.single_syl_cache.insert(key, cached);
                    }
                }
            }
        }

        // Borrowed dedup set (zero duplicate `String` clones — all `&str` live in `dicts`/`self`/`user`)
        let mut seen: FxHashSet<&str> = FxHashSet::default();

        // Longer spans first (multi-char words before single chars), ranked by LM unigram + dict cost + user boost
        for end_col in (lo..=hi).rev() {
            let col_edges = &self.view_col(end_col).edges;
            let syl_list_opt = single_syls_by_end
                .iter()
                .find(|(ec, _)| *ec == end_col)
                .map(|(_, sl)| sl.as_slice());

            // Fast zero-hash/zero-sort path: single dict, single zero-penalty syllable,
            // no other lattice edges from `from_pos`, no user data.
            // Because `pen == 0` and all edge penalties are `<= 0`, any `col_edges` entry with
            // `e.syllables == [syl]` is already covered in `single_syl_cache` with `>=` score.
            if let Some(&[(syl, pen)]) = syl_list_opt {
                if pen == 0
                    && !has_user_history
                    && !has_user_words
                    && dicts.len() == 1
                    && !col_edges
                        .iter()
                        .any(|e| e.start as usize == from_pos && e.syllables.as_slice() != [syl])
                {
                    let dict = dicts[0];
                    let key = (dict.header_crc32(), dict.entry_count() as u32, syl.0);
                    if let Some(entries) = self.single_syl_cache.get(&key) {
                        let mut sv: SmallVec<[SyllableId; 6]> = SmallVec::new();
                        sv.push(syl);
                        for ce in entries {
                            let w = dict.string_slice(ce.word_off, ce.word_len);
                            if seen.insert(w) {
                                out.push((
                                    w.to_string(),
                                    end_col as u16,
                                    ce.base_score_q1000 + pen as i32,
                                    sv.clone(),
                                    false,
                                ));
                                if out.len() >= limit {
                                    return out;
                                }
                            }
                        }
                    }
                    continue;
                }
            }

            let mut span_map: FxHashMap<&str, (i32, SmallVec<[SyllableId; 6]>, bool)> =
                FxHashMap::default();

            for e in col_edges.iter().filter(|e| e.start as usize == from_pos) {
                let user_boost = if has_user_history {
                    user.score_boost_q1000_with_id(lm, prev_word, &e.word, e.word_id)
                } else {
                    0
                };
                let score = e.uni_prob_q1000 + e.dict_cost_q1000 + user_boost;
                span_map
                    .entry(e.word.as_str())
                    .and_modify(|cur| {
                        if score > cur.0 {
                            *cur = (score, e.syllables.clone(), e.is_user_word);
                        }
                    })
                    .or_insert((score, e.syllables.clone(), e.is_user_word));
            }

            if let Some(syl_list) = syl_list_opt {
                for &(syl, pen) in syl_list {
                    let mut sv: SmallVec<[SyllableId; 6]> = SmallVec::new();
                    sv.push(syl);
                    for dict in dicts {
                        let key = (dict.header_crc32(), dict.entry_count() as u32, syl.0);
                        if let Some(entries) = self.single_syl_cache.get(&key) {
                            for ce in entries {
                                let w = dict.string_slice(ce.word_off, ce.word_len);
                                let user_boost = if has_user_history {
                                    user.score_boost_q1000_with_id(lm, prev_word, w, ce.word_id)
                                } else {
                                    0
                                };
                                let score = ce.base_score_q1000 + pen as i32 + user_boost;
                                if let Some(cur) = span_map.get_mut(w) {
                                    if score > cur.0 {
                                        cur.0 = score;
                                        cur.1 = sv.clone();
                                        cur.2 = false;
                                    }
                                } else {
                                    span_map.insert(w, (score, sv.clone(), false));
                                }
                            }
                        }
                    }
                    if has_user_words {
                        for w in user.lookup_user_syllables(&[syl]) {
                            let wid = lm.word_id_or_unk(w);
                            let user_boost = if has_user_history {
                                user.score_boost_q1000_with_id(lm, prev_word, w, wid)
                            } else {
                                0
                            };
                            let score = lm.unigram_score(wid) + pen as i32 + user_boost;
                            if let Some(cur) = span_map.get_mut(w.as_str()) {
                                if score > cur.0 {
                                    cur.0 = score;
                                    cur.1 = sv.clone();
                                    cur.2 = true;
                                }
                            } else {
                                span_map.insert(w.as_str(), (score, sv.clone(), true));
                            }
                        }
                    }
                }
            }

            if span_map.is_empty() {
                continue;
            }
            let mut ranked: Vec<(&str, i32, SmallVec<[SyllableId; 6]>, bool)> = span_map
                .into_iter()
                .map(|(w, (sc, syls, is_u))| (w, sc, syls, is_u))
                .collect();
            ranked.sort_unstable_by(|a, b| b.1.cmp(&a.1).then_with(|| a.0.cmp(b.0)));

            for (word, score, syls, is_user) in ranked {
                if seen.insert(word) {
                    out.push((word.to_string(), end_col as u16, score, syls, is_user));
                    if out.len() >= limit {
                        return out;
                    }
                }
            }
        }
        out
    }

    /// Collect left-panel T9 syllable options starting at `frontier` (after locked spans).
    /// Prioritizes exact syllables actually used at `frontier` by top decoded candidates (matching v0.1 `libime`),
    /// then remaining exact complete syllables (longest first, excluding fuzzy expansions from other digits),
    /// and falls back to initial abbreviations (`g`, `h`) only if no full syllable starts at `frontier`.
    pub fn t9_options_at(
        &self,
        frontier: usize,
        priority_syls: &[(u16, u16, SyllableId)],
    ) -> Vec<(u16, u16, SyllableId, String)> {
        if self.mode != DecoderMode::T9 || frontier >= self.input.len() {
            return Vec::new();
        }
        let mut seen = FxHashSet::default();
        let mut opts = Vec::new();
        if let Some(edges) = self.graph.edges_starting_at.get(frontier) {
            // Collect exact (non-fuzzy, pen == 0) full syllables available at `frontier`
            let mut valid_full: FxHashSet<(u16, u16, SyllableId)> = FxHashSet::default();
            let mut sorted: Vec<&nona_pinyin::SegEdge> = edges
                .iter()
                .filter(|e| e.kind == SegEdgeKind::Full || e.kind == SegEdgeKind::Locked)
                .collect();
            sorted.sort_by(|a, b| b.end.cmp(&a.end));
            for e in &sorted {
                for &(syl, pen) in &e.syllables {
                    if pen == 0 && !syl.is_abbrev() {
                        valid_full.insert((e.begin, e.end, syl));
                    }
                }
            }

            // 1. Prioritize exact full syllables used at `frontier` by top decoded candidates
            for &(b, e, syl) in priority_syls {
                if b as usize == frontier
                    && valid_full.contains(&(b, e, syl))
                    && seen.insert((b, e, syl))
                {
                    opts.push((b, e, syl, syl.to_pinyin_string()));
                }
            }

            // 2. Append remaining exact full syllables (longest span first)
            for e in sorted {
                for &(syl, pen) in &e.syllables {
                    if pen == 0 && !syl.is_abbrev() && seen.insert((e.begin, e.end, syl)) {
                        opts.push((e.begin, e.end, syl, syl.to_pinyin_string()));
                    }
                }
            }

            // 3. If no full syllable starts at `frontier`, offer tail incomplete-syllable prefixes (len >= 2)
            // before falling back to single-digit initial abbreviations (matching v0.1 libime).
            if opts.is_empty() {
                let mut barrier = self.input.len();
                for lk in &self.locks {
                    if (lk.begin as usize) > frontier && (lk.begin as usize) < barrier {
                        barrier = lk.begin as usize;
                    }
                }
                let bytes = self.input.as_bytes();
                for i in frontier..barrier {
                    if bytes[i] == b'\'' || bytes[i] == b'1' {
                        barrier = i;
                        break;
                    }
                }
                let rem_len = barrier.saturating_sub(frontier);
                if (2..=5).contains(&rem_len) {
                    let tail_slice = &self.input[frontier..barrier];
                    for &ps in nona_pinyin::t9::t9_prefix_syllables(tail_slice).iter().take(12) {
                        if seen.insert((frontier as u16, barrier as u16, ps)) {
                            opts.push((frontier as u16, barrier as u16, ps, ps.to_pinyin_string()));
                        }
                    }
                }
            }

            if opts.is_empty() {
                let mut abbrevs: Vec<&nona_pinyin::SegEdge> = edges
                    .iter()
                    .filter(|e| e.kind == SegEdgeKind::Abbrev)
                    .collect();
                abbrevs.sort_by(|a, b| b.end.cmp(&a.end));
                // Prioritize initials used at `frontier` by top decoded candidates
                for &(b, _, psyl) in priority_syls {
                    if b as usize != frontier {
                        continue;
                    }
                    let target_ini = psyl.initial();
                    for e in &abbrevs {
                        for &(syl, _) in &e.syllables {
                            if syl.is_abbrev() && syl.initial() == target_ini {
                                let label = syl.to_pinyin_string();
                                if !label.is_empty() && seen.insert((e.begin, e.end, syl)) {
                                    opts.push((e.begin, e.end, syl, label));
                                }
                            }
                        }
                    }
                }
                for e in abbrevs {
                    for &(syl, _) in &e.syllables {
                        if syl.is_abbrev() {
                            let label = syl.to_pinyin_string();
                            if !label.is_empty() && seen.insert((e.begin, e.end, syl)) {
                                opts.push((e.begin, e.end, syl, label));
                            }
                        }
                    }
                }
            }
        }
        opts
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use nona_dict::{compile_entries_to_bytes, DictEntryInput};
    use nona_lm::compiler::{compile_arpa_to_file, ArpaCompileOptions};
    use nona_pinyin::syllable::encode_pinyin_sequence;

    #[test]
    fn snapshot_matches_live_user_boost() {
        let mut user = UserStore::new_in_memory();
        user.learn_sentence(&[("你".into(), "ni".into(), false), ("好".into(), "hao".into(), false)], 1);
        user.learn_sentence(&[("好".into(), "hao".into(), false)], 604_800_001);
        let edges = ["好", "号"].map(|word| WordEdge {
            start: 0,
            end: 3,
            word: word.into(),
            word_id: 1,
            uni_prob_q1000: -4000,
            dict_cost_q1000: -700,
            is_user_word: false,
            syllables: SmallVec::from_slice(&[SyllableId::parse("hao").unwrap()]),
            syl_lens: SmallVec::from_slice(&[3]),
        });
        let columns = [Vec::from(edges)];
        let snapshot = UserBoostSnapshot::capture(&columns, Some("你"), &user);
        assert!(snapshot.bi_prob["你"]["好"] > snapshot.uni_prob["好"]);
        for edge in &columns[0] {
            for prev in [None, Some("你"), Some("好"), Some("号")] {
                for base in [-8000, -5000, -3729, -2000, 0] {
                    for t9 in [false, true] {
                        assert_eq!(
                            snapshot.boost(t9, edge, prev, base),
                            effective_user_boost(t9, edge, base, prev, &user)
                        );
                    }
                }
            }
        }
    }

    #[test]
    #[ignore = "requires NONA_ASSETS and a release build for the 2 ms latency budget"]
    fn populated_t9_latency() {
        use std::time::{Duration, Instant};
        let dir = std::path::PathBuf::from(std::env::var_os("NONA_ASSETS").unwrap());
        let dict = NdictView::from_file(dir.join("base.ndict")).unwrap();
        let modern = NlmView::from_file(dir.join("base.nlm")).unwrap();
        let mut ids: Vec<_> = (0..modern.vocab_count())
            .filter(|&id| modern.word_str(id).starts_with(|c| ('一'..='鿿').contains(&c)))
            .collect();
        ids.sort_unstable_by_key(|&id| std::cmp::Reverse(modern.unigram_score(id)));
        let words: Vec<_> = ids[..300]
            .iter()
            .map(|&id| (modern.word_str(id).to_owned(), String::new(), false))
            .collect();
        let mut user = UserStore::new_in_memory();
        user.learn_sentence(&words, 1);
        assert!(words.iter().all(|(w, _, _)| user.has_unigram(w)));

        const INPUT: &str = "5468426842674936639264";
        let mut decoder = IncrementalDecoder::new(DecoderMode::T9, modern.bos_state());
        for ch in INPUT.chars() {
            decoder.push_char(ch, &[&dict], &modern, &user, &DecodeConfig::default());
        }
        let start = Instant::now();
        let lattice = decoder.beam_snapshot(&modern, &user);
        let elapsed = start.elapsed();
        eprintln!("beam_snapshot={elapsed:?} columns={}", lattice.columns.len());
        assert_eq!(lattice.columns.len(), INPUT.len() + 1);
        assert!(!lattice.boosts.uni_prob.is_empty());
        assert!(elapsed < Duration::from_millis(2));

        use crate::{EngineConfig, EngineResources, InputMode, NonaSession};
        use std::sync::Arc;
        let base_dict = Arc::new(dict);
        let measure = |lm| {
            let resources = EngineResources {
                base_dict: base_dict.clone(),
                lm: Arc::new(lm),
                tw_dict: None,
                hk_dict: None,
                extra_dicts: Vec::new(),
                nnlm: None,
                opencc: None,
                chaizi: None,
                stroke: None,
                english: None,
            };
            let cfg = EngineConfig { input_mode: InputMode::ChineseT9, ..Default::default() };
            let mut history = UserStore::new_in_memory();
            history.learn_sentence(&words, 1);
            let mut session = NonaSession::new(resources, history, cfg);
            let mut times = Vec::new();
            for run in 0..21 {
                session.reset();
                for ch in INPUT.chars() {
                    let start = Instant::now();
                    session.push_char(ch);
                    if run > 0 {
                        times.push(start.elapsed());
                    }
                }
            }
            times.sort_unstable();
            eprintln!("push_char p50={:?} p95={:?}", times[times.len() / 2], times[times.len() * 95 / 100]);
        };
        measure(modern);
        if let Some(path) = std::env::var_os("NONA_COMPARE_LM") {
            measure(NlmView::from_file(path).unwrap());
        }
    }

    fn make_test_resources() -> (NdictView, NlmView, std::path::PathBuf) {
        let dir = std::env::temp_dir().join("nona_arena_reg_test");
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let entries = vec![
            DictEntryInput {
                word: "红".into(),
                syllables: encode_pinyin_sequence("hong").unwrap(),
                log10_prob: -0.5,
            },
            DictEntryInput {
                word: "你".into(),
                syllables: encode_pinyin_sequence("ni").unwrap(),
                log10_prob: -0.4,
            },
            DictEntryInput {
                word: "好".into(),
                syllables: encode_pinyin_sequence("hao").unwrap(),
                log10_prob: -0.4,
            },
            DictEntryInput {
                word: "你好".into(),
                syllables: encode_pinyin_sequence("ni'hao").unwrap(),
                log10_prob: -0.3,
            },
        ];
        let dict = NdictView::from_bytes(compile_entries_to_bytes(&entries).unwrap()).unwrap();
        let arpa = dir.join("test.arpa");
        let nlm = dir.join("test.nlm");
        std::fs::write(
            &arpa,
            "\\data\\\nngram 1=6\nngram 2=1\n\n\\1-grams:\n-1.0 <s> -0.1\n-1.0 </s>\n-1.2 红 -0.1\n-1.1 你 -0.1\n-1.1 好 -0.1\n-0.8 你好 -0.1\n\n\\2-grams:\n-0.5 你 好\n\n\\end\\\n",
        )
        .unwrap();
        compile_arpa_to_file(&arpa, &nlm, &ArpaCompileOptions::default()).unwrap();
        let lm = NlmView::from_file(&nlm).unwrap();
        (dict, lm, dir)
    }

    #[test]
    fn test_t9_tail_prefix_lock_and_qwerty_stray_separator() {
        let (dict, lm, dir) = make_test_resources();
        let user = UserStore::new_in_memory();
        let dicts: [&NdictView; 1] = [&dict];
        let cfg = DecodeConfig::default();

        // 1. T9 input "466" with tail-prefix lock 0..3 -> "hong" (len 4 != span 3) must yield "红"
        let mut t9 = IncrementalDecoder::new(DecoderMode::T9, lm.bos_state());
        t9.reset_with_input(
            DecoderMode::T9,
            lm.bos_state(),
            None,
            "466",
            vec![SyllableLock {
                begin: 0,
                end: 3,
                syllable: SyllableId::parse("hong").unwrap(),
            }],
            &dicts,
            &lm,
            &user,
            &cfg,
        );
        let t9_res = t9.nbest_sentences(&lm, &user, 5);
        assert!(
            t9_res.iter().any(|s| s.sentence == "红"),
            "expected '红' for locked tail-prefix 466->hong, got {:?}",
            t9_res
        );

        // 2. QWERTY stray characters "niuvhao" must bridge over u/v separator and decode "你好"
        let mut qw = IncrementalDecoder::new(DecoderMode::Qwerty, lm.bos_state());
        qw.reset_with_input(
            DecoderMode::Qwerty,
            lm.bos_state(),
            None,
            "niuvhao",
            Vec::new(),
            &dicts,
            &lm,
            &user,
            &cfg,
        );
        let qw_res = qw.nbest_sentences(&lm, &user, 5);
        assert!(
            qw_res.iter().any(|s| s.sentence == "你好"),
            "expected '你好' for stray 'niuvhao', got {:?}",
            qw_res
        );

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_single_syllable_candidates_are_not_truncated_by_frame_size() {
        let dir = std::env::temp_dir().join("nona_arena_uncapped_char_test");
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let syl_yan = encode_pinyin_sequence("yan").unwrap();
        let syl_ya = encode_pinyin_sequence("ya").unwrap();
        let mut entries = Vec::new();
        let mut arpa = String::from("\\data\\\nngram 1=65\n\n\\1-grams:\n-1.0 <s>\n-1.0 </s>\n");
        // Insert 60 distinct `yan` single chars (> frame_size=36), with `彦` at rank #45
        for i in 0..60u32 {
            let ch = if i == 44 {
                '彦'
            } else {
                char::from_u32(0x4E00 + i).unwrap()
            };
            let w = ch.to_string();
            let lp = -1.0 - (i as f32) * 0.05;
            entries.push(DictEntryInput {
                word: w.clone(),
                syllables: syl_yan.clone(),
                log10_prob: 0.0,
            });
            arpa.push_str(&format!("{lp:.3}\t{w}\n"));
        }
        // Also insert a high-frequency `ya` character to verify `yan` #45 ranks BEFORE `ya`
        entries.push(DictEntryInput {
            word: "压".into(),
            syllables: syl_ya,
            log10_prob: 0.0,
        });
        arpa.push_str("-0.500\t压\n\\end\\\n");

        let dict = NdictView::from_bytes(compile_entries_to_bytes(&entries).unwrap()).unwrap();
        let arpa_path = dir.join("test.arpa");
        let nlm_path = dir.join("test.nlm");
        std::fs::write(&arpa_path, arpa).unwrap();
        compile_arpa_to_file(&arpa_path, &nlm_path, &ArpaCompileOptions::default()).unwrap();
        let lm = NlmView::from_file(&nlm_path).unwrap();

        let user = UserStore::new_in_memory();
        let cfg = DecodeConfig::default(); // frame_size = 36
        let mut dec = IncrementalDecoder::new(DecoderMode::Qwerty, lm.bos_state());
        for ch in "yan".chars() {
            dec.push_char(ch, &[&dict], &lm, &user, &cfg);
        }
        let cands = dec.prefix_candidates_from(0, &[&dict], &lm, &user, usize::MAX);
        let yan_idx = cands.iter().position(|c| c.0 == "彦").expect("彦 must not be truncated by frame_size");
        let ya_idx = cands.iter().position(|c| c.0 == "压").expect("压 prefix char should follow yan");
        assert!(yan_idx < 60, "彦 should be within the 60 yan characters, got idx={yan_idx}");
        assert!(yan_idx < ya_idx, "All yan characters must precede shorter ya prefix characters");

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_t9_444_does_not_starve_h_initial_or_overboost_single_char_repeat() {
        let dir = std::env::temp_dir().join("nona_arena_t9_444_test");
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();

        let g_syls = [
            "ga", "gai", "gan", "gang", "gao", "ge", "gei", "gen", "geng", "gong", "gou", "gu",
            "gua", "guai", "guan", "guang", "gui", "gun", "guo",
        ];
        let mut entries = Vec::new();
        let mut arpa_words: Vec<(f32, String)> = Vec::new();
        // Populate 400+ distinct g*->g* 2-syllable prefixes (each with a 3-syl child so they are non-leaf)
        // to exceed the old 384 cursor cap before `ha'ha` (`h*` has higher node_idx than `g*`).
        for (i, s1) in g_syls.iter().enumerate() {
            for (j, s2) in g_syls.iter().enumerate() {
                let w3 = format!("词{}_{}", i, j);
                entries.push(DictEntryInput {
                    word: w3.clone(),
                    syllables: encode_pinyin_sequence(&format!("{s1}'{s2}'ge")).unwrap(),
                    log10_prob: -5.5,
                });
                arpa_words.push((-6.0, w3));
            }
        }
        entries.push(DictEntryInput {
            word: "共和国".into(),
            syllables: encode_pinyin_sequence("gong'he'guo").unwrap(),
            log10_prob: 0.0,
        });
        entries.push(DictEntryInput {
            word: "哈哈哈".into(),
            syllables: encode_pinyin_sequence("ha'ha'ha").unwrap(),
            log10_prob: 0.0,
        });
        entries.push(DictEntryInput {
            word: "花".into(),
            syllables: encode_pinyin_sequence("hua").unwrap(),
            log10_prob: 0.0,
        });
        arpa_words.push((-4.257, "共和国".into()));
        arpa_words.push((-5.333, "哈哈哈".into()));
        arpa_words.push((-3.729, "花".into()));

        let mut arpa = format!(
            "\\data\\\nngram 1={}\n\n\\1-grams:\n-1.0\t<s>\n-1.0\t</s>\n",
            arpa_words.len() + 2
        );
        for (lp, w) in &arpa_words {
            arpa.push_str(&format!("{lp:.3}\t{w}\n"));
        }
        arpa.push_str("\\end\\\n");

        let dict = NdictView::from_bytes(compile_entries_to_bytes(&entries).unwrap()).unwrap();
        let arpa_path = dir.join("test.arpa");
        let nlm_path = dir.join("test.nlm");
        std::fs::write(&arpa_path, arpa).unwrap();
        compile_arpa_to_file(&arpa_path, &nlm_path, &ArpaCompileOptions::default()).unwrap();
        let lm = NlmView::from_file(&nlm_path).unwrap();

        // Simulate light user history with a single [花, 花] pair
        let mut user = UserStore::new_in_memory();
        for i in 0..20 {
            user.learn_sentence(
                &[("我".into(), "wo".into(), false), ("的".into(), "de".into(), false)],
                1000 + i,
            );
        }
        user.learn_sentence(
            &[("花".into(), "hua".into(), false), ("花".into(), "hua".into(), false)],
            2000,
        );

        let cfg = DecodeConfig::default();
        let mut dec = IncrementalDecoder::new(DecoderMode::T9, lm.bos_state());
        for ch in "444".chars() {
            dec.push_char(ch, &[&dict], &lm, &user, &cfg);
        }
        let nbest = dec.nbest_sentences(&lm, &user, 5);
        let top_words: Vec<&str> = nbest.iter().map(|p| p.sentence.as_str()).collect();
        let hhh_pos = top_words.iter().position(|&w| w == "哈哈哈");
        assert!(
            hhh_pos.is_some() && hhh_pos.unwrap() <= 1,
            "哈哈哈 must rank in top 2 for T9 444 even with 361+ g* prefixes and [花,花] history, got {:?}",
            top_words
        );
        assert!(
            top_words.first() != Some(&"花花花"),
            "single-char repeat 花花花 must not outrank 共和国/哈哈哈, got {:?}",
            top_words
        );

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_spatial_touch_drift_recovery_and_backspace_parity() {
        let dir = std::env::temp_dir().join(format!("nona_drift_test_{}", std::process::id()));
        let _ = std::fs::create_dir_all(&dir);
        let entries = vec![
            DictEntryInput { word: "你".into(), syllables: encode_pinyin_sequence("ni").unwrap(), log10_prob: 0.0 },
            DictEntryInput { word: "好".into(), syllables: encode_pinyin_sequence("hao").unwrap(), log10_prob: 0.0 },
            DictEntryInput { word: "你好".into(), syllables: encode_pinyin_sequence("ni'hao").unwrap(), log10_prob: 0.0 },
            DictEntryInput { word: "怒".into(), syllables: encode_pinyin_sequence("nu").unwrap(), log10_prob: 0.0 },
            DictEntryInput { word: "哈".into(), syllables: encode_pinyin_sequence("ha").unwrap(), log10_prob: 0.0 },
        ];
        let arpa = "\\data\\\nngram 1=7\n\n\\1-grams:\n-1.0\t<s>\n-1.0\t</s>\n-2.2\t你好\n-2.5\t你\n-2.5\t好\n-4.5\t怒\n-4.5\t哈\n\\end\\\n";
        let dict = NdictView::from_bytes(compile_entries_to_bytes(&entries).unwrap()).unwrap();
        let arpa_path = dir.join("drift.arpa");
        let nlm_path = dir.join("drift.nlm");
        std::fs::write(&arpa_path, arpa).unwrap();
        compile_arpa_to_file(&arpa_path, &nlm_path, &ArpaCompileOptions::default()).unwrap();
        let lm = NlmView::from_file(&nlm_path).unwrap();
        let user = UserStore::new_in_memory();
        let cfg = DecodeConfig::default();

        // 1. QWERTY drifted `nuhap` (`u`->`i`, `p`->`o`) recovers `你好` as top-1 AND backspaces identically
        let mut qdec = IncrementalDecoder::new(DecoderMode::Qwerty, lm.bos_state());
        let seq = [
            ('n', KeyAlts::NONE),
            ('u', KeyAlts::from_slice(&[(b'i', -650)])),
            ('h', KeyAlts::NONE),
            ('a', KeyAlts::NONE),
            ('p', KeyAlts::from_slice(&[(b'o', -600)])),
        ];
        let mut snaps = Vec::new();
        for &(ch, ka) in &seq {
            qdec.push_char_with_alts(ch, ka, &[&dict], &lm, &user, &cfg);
            snaps.push(qdec.nbest_sentences(&lm, &user, 3).into_iter().map(|p| p.sentence).collect::<Vec<_>>());
        }
        assert_eq!(snaps.last().unwrap().first().map(|s| s.as_str()), Some("你好"));
        for i in (0..seq.len() - 1).rev() {
            assert!(qdec.pop_char(&[&dict], &lm, &user, &cfg));
            let after: Vec<String> = qdec.nbest_sentences(&lm, &user, 3).into_iter().map(|p| p.sentence).collect();
            assert_eq!(after, snaps[i], "QWERTY drift backspace mismatch at len {}", i + 1);
        }

        // 2. T9 strict seam slip `64423` (last digit `3` near seam of `6`, -3400) recovers multi-char `你好` (5 digits),
        //    while short 2-digit exact input `64` with seam alt (`6`->`3`, -3400) must NOT hijack `你`
        let mut tdec = IncrementalDecoder::new(DecoderMode::T9, lm.bos_state());
        tdec.push_char_with_alts('6', KeyAlts::from_slice(&[(b'3', -3400)]), &[&dict], &lm, &user, &cfg);
        tdec.push_char_with_alts('4', KeyAlts::NONE, &[&dict], &lm, &user, &cfg);
        let short_best = tdec.nbest_sentences(&lm, &user, 3);
        assert_eq!(short_best.first().map(|p| p.sentence.as_str()), Some("你"));

        tdec.reset(DecoderMode::T9, lm.bos_state(), None);
        for &(ch, ka) in &[
            ('6', KeyAlts::NONE),
            ('4', KeyAlts::NONE),
            ('4', KeyAlts::NONE),
            ('2', KeyAlts::NONE),
            ('3', KeyAlts::from_slice(&[(b'6', -3400)])),
        ] {
            tdec.push_char_with_alts(ch, ka, &[&dict], &lm, &user, &cfg);
        }
        let tbest = tdec.nbest_sentences(&lm, &user, 5);
        assert_eq!(tbest.first().map(|p| p.sentence.as_str()), Some("你好"));

        // 3. Non-exact T9 lock at `begin > 0` on `len > t9_max_abbr_len` flips `uses_full_syl_trie`
        //    and must match a full `rebuild_all` both on `add_lock` and `pop_last_lock`!
        let mut ldec = IncrementalDecoder::new(DecoderMode::T9, lm.bos_state());
        for ch in "6442664".chars() {
            ldec.push_char(ch, &[&dict], &lm, &user, &cfg);
        }
        let abbrev_h = SyllableId::new(nona_pinyin::Initial::H, nona_pinyin::Final::Zero);
        assert!(ldec.add_lock(
            SyllableLock { begin: 2, end: 5, syllable: abbrev_h },
            &[&dict],
            &lm,
            &user,
            &cfg
        ));
        let inc_locked: Vec<String> = ldec.nbest_sentences(&lm, &user, 5).into_iter().map(|p| p.sentence).collect();
        let mut ref_dec = IncrementalDecoder::new(DecoderMode::T9, lm.bos_state());
        ref_dec.reset_with_input(
            DecoderMode::T9,
            lm.bos_state(),
            None,
            "6442664",
            vec![SyllableLock { begin: 2, end: 5, syllable: abbrev_h }],
            &[&dict],
            &lm,
            &user,
            &cfg,
        );
        let ref_locked: Vec<String> = ref_dec.nbest_sentences(&lm, &user, 5).into_iter().map(|p| p.sentence).collect();
        assert_eq!(inc_locked, ref_locked, "Incremental non-exact lock at begin>0 diverged from full rebuild");

        assert!(ldec.pop_last_lock(&[&dict], &lm, &user, &cfg));
        let inc_unlocked: Vec<String> = ldec.nbest_sentences(&lm, &user, 5).into_iter().map(|p| p.sentence).collect();
        ref_dec.reset_with_input(
            DecoderMode::T9,
            lm.bos_state(),
            None,
            "6442664",
            Vec::new(),
            &[&dict],
            &lm,
            &user,
            &cfg,
        );
        let ref_unlocked: Vec<String> = ref_dec.nbest_sentences(&lm, &user, 5).into_iter().map(|p| p.sentence).collect();
        assert_eq!(inc_unlocked, ref_unlocked, "Incremental pop_last_lock diverged from full rebuild");

        let _ = std::fs::remove_dir_all(&dir);
    }
}

impl IncrementalDecoder {
    /// Propagate reference byte offsets independently through all materialized edges
    /// and through the actual Viterbi backpointers (including the final tail overlay).
    pub(crate) fn reference_trace(&self, target: &str) -> (bool, bool, Option<usize>) {
        let n = self.input.len();
        let mut reachable = vec![vec![false; target.len() + 1]; n + 1];
        reachable[0][0] = true;
        let mut beams = vec![vec![Some(0usize)]];
        let mut loss = None;
        for i in 1..=n {
            let col = self.view_col(i);
            if col.has_stray_separator
                || self.input.as_bytes()[i - 1] == b'\''
                || (self.mode == DecoderMode::T9 && self.input.as_bytes()[i - 1] == b'1')
            {
                reachable[i] = reachable[i - 1].clone();
            }
            for edge in &col.edges {
                for j in 0..=target.len() {
                    if reachable[edge.start as usize][j] && target[j..].starts_with(&edge.word) {
                        reachable[i][j + edge.word.len()] = true;
                    }
                }
            }
            let offsets: Vec<_> = col
                .beam
                .iter()
                .map(|node| {
                    let j = beams[node.prev_col as usize][node.prev_beam_idx as usize]?;
                    if node.edge_idx == u16::MAX {
                        return Some(j);
                    }
                    let word = &col.edges[node.edge_idx as usize].word;
                    target[j..].starts_with(word).then_some(j + word.len())
                })
                .collect();
            if reachable[i].contains(&true) && offsets.iter().all(Option::is_none) {
                loss.get_or_insert(i);
            }
            beams.push(offsets);
        }
        (
            reachable[n][target.len()],
            beams[n].contains(&Some(target.len())),
            loss,
        )
    }
}
