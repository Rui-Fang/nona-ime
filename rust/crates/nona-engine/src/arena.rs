//! Incremental prefix-Arena Lattice decoder for T9, 26-key Full Pinyin, and Shuangpin.
//!
//! Each input byte position `0..=N` owns a column in `Arena`:
//! - Appending a key extends ONLY column `N` (reusing columns `0..N-1` verbatim).
//! - Backspacing truncates `columns.truncate(N)` in O(1), guaranteeing exact forward/backward parity.

use std::cmp::Ordering;
use std::collections::BinaryHeap;
use nona_dict::NdictView;
use nona_lm::{LmState, NlmView};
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

/// Active cursor inside one mounted `.ndict`'s 16-bit syllable CSR trie.
#[derive(Clone, Debug)]
struct SylCursor {
    start: u16,
    dict_idx: u16,
    node_idx: u32,
    penalty_q1000: i16,
    first_initial: u8,
    syl_lens: SmallVec<[u8; 6]>,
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
    let mut ranked: Vec<(i16, u16, u8, u32, u32, usize)> = cursors
        .iter()
        .enumerate()
        .map(|(idx, c)| (c.penalty_q1000, c.start, c.first_initial, 0u32, priority(c), idx))
        .collect();
    ranked.sort_unstable_by(|a, b| {
        b.0.cmp(&a.0)
            .then_with(|| a.1.cmp(&b.1))
            .then_with(|| a.2.cmp(&b.2))
            .then_with(|| b.4.cmp(&a.4))
    });

    let mut prev_group = (i16::MIN, u16::MAX, u8::MAX);
    let mut round = 0u32;
    for item in &mut ranked {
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
    ranked.select_nth_unstable_by(cap, cmp_round);
    ranked.truncate(cap);

    let mut keep = vec![false; cursors.len()];
    for (_, _, _, _, _, idx) in ranked {
        keep[idx] = true;
    }
    let mut pos = 0usize;
    cursors.retain(|_| {
        let k = keep[pos];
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
    graph: SegmentGraph,
    /// Cached syllable scratch buffer to avoid per-posting allocations.
    syl_scratch: Vec<SyllableId>,
    /// Whether the last column in the previous graph contained a tail-prefix or fallback-abbrev edge.
    last_col_had_tail_edge: bool,
}

impl IncrementalDecoder {
    pub fn new(mode: DecoderMode, bos_state: LmState) -> Self {
        let mut col0 = Column::default();
        col0.beam.push(BeamNode {
            score: 0,
            lm_state: bos_state,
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
            graph: SegmentGraph::default(),
            syl_scratch: Vec::with_capacity(8),
            last_col_had_tail_edge: false,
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
            prev_col: 0,
            prev_beam_idx: 0,
            edge_idx: u16::MAX,
        });
        self.columns.push(col0);
        self.graph = SegmentGraph::default();
        self.last_col_had_tail_edge = false;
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
        let prev_had_tail = self.last_col_had_tail_edge;
        self.input.push(ch);
        while self.key_alts.len() < self.input.len() {
            self.key_alts.push(alts);
        }
        let new_len = self.input.len();

        self.rebuild_graph(cfg);
        match self.mode {
            DecoderMode::T9 => {
                // Only rebuild from col 1 on the exact transition where `t9_allow_abbrev` flips ON -> OFF.
                if cfg.t9_allow_abbrev && new_len == cfg.t9_max_abbr_len + 1 {
                    self.rebuild_from(1, dicts, lm, user, cfg);
                } else {
                    let from = if prev_had_tail && new_len > 1 {
                        new_len - 1
                    } else {
                        new_len
                    };
                    self.rebuild_from(from, dicts, lm, user, cfg);
                }
            }
            DecoderMode::Qwerty => {
                let from = if prev_had_tail && new_len > 1 {
                    new_len - 1
                } else {
                    new_len
                };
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

        if new_len == 0 {
            self.columns.truncate(1);
            return true;
        }

        if let Some(lock_b) = min_removed_lock_begin {
            let from = (lock_b + 1).min(new_len);
            self.rebuild_from(from, dicts, lm, user, cfg);
            return true;
        }

        match self.mode {
            DecoderMode::T9 => {
                // Only rebuild from col 1 on the exact transition where `t9_allow_abbrev` flips OFF -> ON.
                if cfg.t9_allow_abbrev && new_len == cfg.t9_max_abbr_len {
                    self.rebuild_from(1, dicts, lm, user, cfg);
                } else {
                    self.columns.truncate(new_len + 1);
                    if self.last_col_had_tail_edge {
                        self.rebuild_from(new_len, dicts, lm, user, cfg);
                    }
                }
            }
            DecoderMode::Qwerty => {
                self.columns.truncate(new_len + 1);
                if self.last_col_had_tail_edge {
                    self.rebuild_from(new_len, dicts, lm, user, cfg);
                }
            }
            DecoderMode::Shuangpin(_) => {
                let from = new_len.saturating_sub(1).max(1);
                self.rebuild_from(from, dicts, lm, user, cfg);
            }
        }
        true
    }

    /// Apply a T9 syllable lock at `[begin..end]` and recompute from `begin + 1`.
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
        self.locks.retain(|l| l.end <= lock.begin || l.begin >= lock.end);
        self.locks.push(lock);
        self.locks.sort_by_key(|l| l.begin);
        self.rebuild_graph(cfg);
        let start_col = (lock.begin as usize) + 1;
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
        let Some(removed) = self.locks.pop() else {
            return false;
        };
        self.rebuild_graph(cfg);
        let start_col = (removed.begin as usize) + 1;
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
        let n = self.input.len();
        self.last_col_had_tail_edge = if n == 0 {
            false
        } else {
            self.graph.edges_ending_at[n].iter().any(|e| {
                // Tail incomplete-syllable prefix (`end - begin >= 2` with Abbrev kind)
                // or T9 fallback rescue abbrev when `n > t9_max_abbr_len`
                e.kind == SegEdgeKind::Abbrev
                    && ((e.end - e.begin) >= 2
                        || (self.mode == DecoderMode::T9 && n > cfg.t9_max_abbr_len))
            })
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
        let n = self.input.len();
        self.columns.truncate(from_col);
        self.columns.resize_with(n + 1, Column::default);
        for col in from_col..=n {
            self.compute_column(col, dicts, lm, user, cfg);
        }
    }

    /// Compute word spans, active trie cursors, and Viterbi beam states ending at `col` (`1..=n`).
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
        // Per `(start, word)` O(1) deduplication keeping best score
        struct PendingEdge {
            rank_score: i32,
            word_id: u32,
            dict_cost_q1000: i32,
            is_user_word: bool,
            syllables: SmallVec<[SyllableId; 6]>,
            syl_lens: SmallVec<[u8; 6]>,
        }
        let mut frame_buckets: FxHashMap<u16, FxHashMap<String, PendingEdge>> = FxHashMap::default();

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
                    prev_col: (col - 1) as u16,
                    prev_beam_idx: bi as u16,
                    edge_idx: u16::MAX,
                });
            }
            self.columns[col] = col_data;
            return;
        }

        let locks = &self.locks;
        let is_t9_mode = self.mode == DecoderMode::T9;
        let check_locks = |start: usize, end: usize, syls: &[SyllableId]| -> bool {
            // Ensure any inline separator (`'` or T9 `1`) inside `[start..end]` falls strictly
            // on a syllable boundary rather than inside a single syllable (e.g. `94126` must match `xi'an`, not `xiao`).
            let has_sep = bytes[start..end]
                .iter()
                .any(|&b| b == b'\'' || (is_t9_mode && b == b'1'));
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
                    // No separator may appear inside a single syllable's span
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
                // Any word overlapping a locked syllable must align with lock boundary and match syllable!
                if start > lb || end < le {
                    return false;
                }
                // Verify the syllable at byte offset `lb` matches `lk.syllable` (skipping inline separators)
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

        let mut push_candidate = |start: u16,
                                  word: &str,
                                  dict_cost_q1000: i32,
                                  is_user_word: bool,
                                  syls: SmallVec<[SyllableId; 6]>,
                                  syl_lens: SmallVec<[u8; 6]>| {
            let bucket = frame_buckets.entry(start).or_default();
            if let Some(existing) = bucket.get_mut(word) {
                if dict_cost_q1000 > existing.dict_cost_q1000 {
                    let uni = lm.unigram_score(existing.word_id);
                    existing.rank_score = uni + dict_cost_q1000;
                    existing.dict_cost_q1000 = dict_cost_q1000;
                    existing.syllables = syls;
                    existing.syl_lens = syl_lens;
                }
            } else {
                let word_id = lm.word_id_or_unk(word);
                let uni = lm.unigram_score(word_id);
                let rank_score = uni + dict_cost_q1000;
                bucket.insert(
                    word.to_string(),
                    PendingEdge {
                        rank_score,
                        word_id,
                        dict_cost_q1000,
                        is_user_word,
                        syllables: syls,
                        syl_lens,
                    },
                );
            }
        };

        // 1. Fast T9 O(1) popcount digit-trie stepping (handles all exact full-syllable T9 multi-char & single-char words,
        //    plus strict seam-only 1-digit drift recovery when `last_alts` is non-empty!)
        if self.mode == DecoderMode::T9 && cfg.fuzzy.is_empty() && (b'2'..=b'9').contains(&last_b) {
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
            // Advance existing cursors from col - 1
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
            // Spawn fresh root cursors at `col - 1` if `col - 1` is reachable by beam
            if !self.columns[col - 1].beam.is_empty() {
                let start_pos = (col - 1) as u16;
                // Don't start strictly inside a locked span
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
            // Guard drifted cursors strictly to multi-syllable spans (`col - start >= 4` digits) so short
            // 1–3 digit words/single chars are never polluted by adjacent T9 keys.
            for &c in &next_t9_cursors {
                if c.drifted_count > 0 && col.saturating_sub(c.start as usize) < 4 {
                    continue;
                }
                let dict = dicts[c.dict_idx as usize];
                let mut emitted = 0usize;
                let max_per_cursor = if dict.is_lm_presorted() {
                    cfg.frame_size
                } else {
                    256
                };
                let spatial_pen = c.spatial_pen_q1000 as i32;
                dict.for_each_t9_posting(c.node_idx, |entry| {
                    dict.read_syllables(entry.syl_seq_off, &mut self.syl_scratch);
                    if check_locks(c.start as usize, col, &self.syl_scratch) {
                        let syls: SmallVec<[SyllableId; 6]> =
                            self.syl_scratch.iter().copied().collect();
                        let lens: SmallVec<[u8; 6]> = syls
                            .iter()
                            .map(|s| s.pinyin_len() as u8)
                            .collect();
                        push_candidate(
                            c.start,
                            entry.word,
                            entry.cost_q1000 as i32 + spatial_pen,
                            false,
                            syls,
                            lens,
                        );
                        emitted += 1;
                    }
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
                            let lens: SmallVec<[u8; 6]> = sv
                                .iter()
                                .map(|s| s.pinyin_len() as u8)
                                .collect();
                            push_candidate(start as u16, word, 0, true, sv, lens);
                        }
                    }
                }
            }
        }

        // 2. Syllable CSR Trie stepping:
        //    - Always used for QWERTY & Shuangpin & fuzzy T9
        //    - Also used in T9 when short abbrev/mixed full+abbrev matching is active or a non-exact/abbrev lock exists
        let has_nonexact_lock = self.locks.iter().any(|lk| {
            lk.syllable.is_abbrev() || lk.syllable.pinyin_len() != (lk.end - lk.begin) as usize
        });
        let use_syl_trie_full = self.mode != DecoderMode::T9
            || !cfg.fuzzy.is_empty()
            || has_nonexact_lock
            || (cfg.t9_allow_abbrev && self.input.len() <= cfg.t9_max_abbr_len);
        let edges_here = &self.graph.edges_ending_at[col];
        let mut has_stray_separator = false;

        for seg_edge in edges_here {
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

            // Step existing syllable cursors from `begin` -> `col`
            let prev_syls = self.columns[begin].syl_cursors.clone();
            let prev_user_syls = if user.has_user_words() {
                self.columns[begin].user_syl_cursors.clone()
            } else {
                Vec::new()
            };
            let edge_span_len = (col - begin) as u8;
            for &(syl, edge_pen) in &seg_edge.syllables {
                // a) Extend multi-syllable cursors (iterate all matching finals; no 16-child truncation!)
                for sc in &prev_syls {
                    let dict = dicts[sc.dict_idx as usize];
                    let total_pen = sc.penalty_q1000.saturating_add(edge_pen);
                    if syl.is_abbrev() {
                        // In T9, bound deep multi-abbrev fan-out on non-prefix interior spans
                        if is_t9_mode && sc.start > 0 && (sc.syl_lens.len() >= 2 || sc.penalty_q1000 <= -750) {
                            continue;
                        }
                        if is_t9_mode && sc.syl_lens.len() >= 4 {
                            continue;
                        }
                        dict.step_initial(sc.node_idx, syl.initial() as u8, |nid, _| {
                            let mut lens = sc.syl_lens.clone();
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
                        let mut lens = sc.syl_lens.clone();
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

                // b) Start new root cursors at `begin` (iterate all matching finals; no 16-child truncation!)
                let root_initial = syl.initial() as u8;
                for (di, dict) in dicts.iter().enumerate() {
                    if syl.is_abbrev() {
                        dict.step_initial(0, root_initial, |nid, _| {
                            let mut lens = SmallVec::new();
                            lens.push(edge_span_len);
                            next_syl_cursors.push(SylCursor {
                                start: seg_edge.begin,
                                dict_idx: di as u16,
                                node_idx: nid,
                                penalty_q1000: edge_pen,
                                first_initial: root_initial,
                                syl_lens: lens,
                            });
                        });
                    } else if let Some(nid) = dict.step_syllable(0, syl) {
                        let mut lens = SmallVec::new();
                        lens.push(edge_span_len);
                        next_syl_cursors.push(SylCursor {
                            start: seg_edge.begin,
                            dict_idx: di as u16,
                            node_idx: nid,
                            penalty_q1000: edge_pen,
                            first_initial: root_initial,
                            syl_lens: lens,
                        });
                    }
                }

                // c) Single- and multi-syllable UserDict words across all modes (QWERTY, Shuangpin, fuzzy-T9)
                if !syl.is_abbrev() && user.has_user_words() {
                    for usc in &prev_user_syls {
                        if usc.syls.len() < 6 {
                            let mut extended = usc.syls.clone();
                            extended.push(syl);
                            if user.has_user_syllable_prefix(&extended) {
                                let total_pen = usc.penalty_q1000.saturating_add(edge_pen);
                                let mut ext_lens = usc.syl_lens.clone();
                                ext_lens.push(edge_span_len);
                                for w in user.lookup_user_syllables(&extended) {
                                    push_candidate(
                                        usc.start,
                                        w,
                                        total_pen as i32,
                                        true,
                                        extended.clone(),
                                        ext_lens.clone(),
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
                            push_candidate(seg_edge.begin, w, edge_pen as i32, true, sv.clone(), sl.clone());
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

        // Deduplicate `(start, dict_idx, node_idx)` keeping best penalty so identical trie nodes
        // are never emitted or stepped multiple times.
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

        // For deeper T9 columns (col >= 4), cap cursors fairly across initials before posting emission
        // to guarantee low P99 without starving higher letters (`h`, `s`, `z`).
        // For col <= 3 (e.g. `75`, `94`, `644`, `444`), emit postings BEFORE capping so all equal-penalty
        // abbrev cursors compete fairly by LM unigram score.
        if is_t9_mode && col >= 4 && next_syl_cursors.len() > 1024 {
            cap_syl_cursors(&mut next_syl_cursors, dicts, 1024, false);
        }

        let t9_exact_already_emitted = is_t9_mode && cfg.fuzzy.is_empty() && !has_nonexact_lock;
        for sc in &next_syl_cursors {
            // Exact T9 full-syllable words (penalty == 0) were already emitted by Step 1's O(1) T9 digit trie.
            if t9_exact_already_emitted && sc.penalty_q1000 == 0 {
                continue;
            }
            let dict = dicts[sc.dict_idx as usize];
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
            // Sub-linear whole-word pure-abbreviation cost:
            // Avoid crushing 2-4 char whole-word initial abbreviations (`969 -> 怎么样`, `776 -> 是什么`,
            // `2449 -> 不好意思`, `yyds -> 永远的神`, `xswl -> 笑死我了`) with linear `-750*k` / `-1000*k`
            // penalties against fragmented half-full/half-abbrev splits (`y+po -> 压迫`, `意义+第三`).
            let k = sc.syl_lens.len();
            let all_single_byte = k >= 2 && sc.syl_lens.iter().all(|&l| l == 1);
            let effective_pen: i32 = if sc.start == 0 && all_single_byte && k <= 4 {
                if is_t9_mode && sc.penalty_q1000 == -750 * (k as i16) {
                    match k {
                        2 => -900,
                        3 => -1050,
                        4 => -1100,
                        _ => sc.penalty_q1000 as i32,
                    }
                } else if self.mode == DecoderMode::Qwerty && sc.penalty_q1000 <= -1000 * (k as i16) {
                    // Preserve small retroflex tie-breaker (`-40` per z/c/s -> zh/ch/sh) while keeping
                    // whole-word pure abbrevs ahead of fragmented multi-word abbrev chains.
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
                dict.read_syllables(entry.syl_seq_off, &mut self.syl_scratch);
                let sv: SmallVec<[SyllableId; 6]> = self.syl_scratch.iter().copied().collect();
                push_candidate(
                    sc.start,
                    entry.word,
                    entry.cost_q1000 as i32 + effective_pen,
                    false,
                    sv,
                    sc.syl_lens.clone(),
                );
                emitted += 1;
                emitted < limit
            });
        }

        // Drop leaf cursors (`child_count == 0`, lossless) and cap carried-forward cursors fairly across initials.
        // At `col <= 2`, allow up to 4096 non-leaf cursors (exact across the entire T9 keyboard, max 3256 on `99`)
        // so 3-char T9 abbreviations (`444 -> 哈哈哈`, `777 -> 是什么`, `999 -> 一下子`) never drop higher initials.
        let carry_cap = if is_t9_mode && col <= 2 { 4096 } else { 512 };
        cap_syl_cursors(&mut next_syl_cursors, dicts, carry_cap, true);

        // 3. Truncate each `(start -> col)` frame to top `cfg.frame_size` by `unigram + dict_cost`.
        //    For short T9 columns (`start == 0`, `col in 2..=4`), reserve up to 8 dedicated slots for
        //    whole-word pure-initial abbreviations (`syl_lens.len() == col && all == 1`) so high-freq
        //    abbreviations (`不好意思`, `没关系`, `对不起`, `中国人`, `你好`, `现在`) are never evicted
        //    from `frame_buckets[0]` by 36 single-char or half-abbrev words before Viterbi/Rewriter sees them.
        let mut all_edges: Vec<WordEdge> = Vec::new();
        let mut starts: Vec<u16> = frame_buckets.keys().copied().collect();
        starts.sort_unstable();
        for st in starts {
            let mut bucket: Vec<(String, PendingEdge)> =
                frame_buckets.remove(&st).unwrap().into_iter().collect();
            let cmp_edge = |a: &(String, PendingEdge), b: &(String, PendingEdge)| {
                b.1.rank_score
                    .cmp(&a.1.rank_score)
                    .then_with(|| a.0.cmp(&b.0))
            };
            let reserve_pure_abbrev = is_t9_mode && st == 0 && (2..=4).contains(&col);
            if bucket.len() > cfg.frame_size {
                if reserve_pure_abbrev {
                    bucket.sort_unstable_by(cmp_edge);
                    let mut kept: Vec<(String, PendingEdge)> = Vec::with_capacity(cfg.frame_size + 8);
                    let mut extra_pure: Vec<(String, PendingEdge)> = Vec::with_capacity(8);
                    for (idx, item) in bucket.into_iter().enumerate() {
                        if idx < cfg.frame_size {
                            kept.push(item);
                        } else if extra_pure.len() < 8
                            && item.1.syl_lens.len() == col
                            && item.1.syl_lens.iter().all(|&l| l == 1)
                        {
                            extra_pure.push(item);
                        }
                    }
                    kept.extend(extra_pure);
                    bucket = kept;
                } else {
                    bucket.select_nth_unstable_by(cfg.frame_size, cmp_edge);
                    bucket.truncate(cfg.frame_size);
                    bucket.sort_unstable_by(cmp_edge);
                }
            } else {
                bucket.sort_unstable_by(cmp_edge);
            }
            for (word, pe) in bucket {
                all_edges.push(WordEdge {
                    start: st,
                    end: col as u16,
                    word,
                    word_id: pe.word_id,
                    dict_cost_q1000: pe.dict_cost_q1000,
                    is_user_word: pe.is_user_word,
                    syllables: pe.syllables,
                    syl_lens: pe.syl_lens,
                });
            }
        }

        // 4. Forward Viterbi Beam Search into column `col`
        // Key by `(LmState, oov_hash)` so distinct personal/external OOV homophones sharing `unk_id`
        // are not collapsed into a single surviving beam node.
        let unk_id = lm.unk_id();
        let mut best_by_state: FxHashMap<(LmState, u64), BeamNode> = FxHashMap::default();
        for (ei, edge) in all_edges.iter().enumerate() {
            let prev_col = edge.start as usize;
            let prev_beam = &self.columns[prev_col].beam;
            if prev_beam.is_empty() {
                continue;
            }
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
            for (bi, pnode) in prev_beam.iter().enumerate() {
                let (lm_p, next_state) = lm.score(pnode.lm_state, edge.word_id);
                // Walk past separator hops (`edge_idx == u16::MAX`) to preserve bigram boost across `'` / T9 `1`
                let prev_word_str = self.resolve_prev_word(prev_col, bi);
                let user_boost =
                    effective_user_boost(is_t9_mode, edge, lm_p, prev_word_str, user);
                let total = pnode.score + lm_p + edge.dict_cost_q1000 + user_boost;

                best_by_state
                    .entry((next_state, oov_tag))
                    .and_modify(|cur| {
                        if total > cur.score {
                            *cur = BeamNode {
                                score: total,
                                lm_state: next_state,
                                prev_col: edge.start,
                                prev_beam_idx: bi as u16,
                                edge_idx: ei as u16,
                            };
                        }
                    })
                    .or_insert(BeamNode {
                        score: total,
                        lm_state: next_state,
                        prev_col: edge.start,
                        prev_beam_idx: bi as u16,
                        edge_idx: ei as u16,
                    });
            }
        }

        // Propagate beam across stray-character `SegEdgeKind::Separator` edges (e.g. QWERTY `i`/`u`/`v` or stray `;`)
        // with a negative penalty so valid parses win while stray typos never dead-end subsequent syllables.
        if has_stray_separator {
            let prev_beam = &self.columns[col - 1].beam;
            for (bi, pnode) in prev_beam.iter().enumerate() {
                let hop_score = pnode.score.saturating_sub(1500);
                best_by_state
                    .entry((pnode.lm_state, 0))
                    .and_modify(|cur| {
                        if hop_score > cur.score {
                            *cur = BeamNode {
                                score: hop_score,
                                lm_state: pnode.lm_state,
                                prev_col: (col - 1) as u16,
                                prev_beam_idx: bi as u16,
                                edge_idx: u16::MAX,
                            };
                        }
                    })
                    .or_insert(BeamNode {
                        score: hop_score,
                        lm_state: pnode.lm_state,
                        prev_col: (col - 1) as u16,
                        prev_beam_idx: bi as u16,
                        edge_idx: u16::MAX,
                    });
            }
        }

        let mut beam: Vec<BeamNode> = best_by_state.into_values().collect();
        beam.sort_unstable_by(|a, b| b.score.cmp(&a.score));
        // On short T9 columns (2..=4), keep up to 6 whole-word pure-initial abbreviations in the beam
        // even if 24 mixed half-abbrev / single-char states outscore them, so the Rewriter channel can surface them.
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

        self.columns[col] = Column {
            t9_cursors: next_t9_cursors,
            syl_cursors: next_syl_cursors,
            user_syl_cursors: next_user_syl_cursors,
            edges: all_edges,
            beam,
        };
    }

    fn resolve_prev_word(&self, prev_col: usize, bi: usize) -> Option<&str> {
        let mut c = prev_col;
        let mut b_idx = bi;
        while c > 0 {
            let node = &self.columns[c].beam[b_idx];
            if node.edge_idx != u16::MAX {
                return Some(self.columns[c].edges[node.edge_idx as usize].word.as_str());
            }
            if node.prev_col as usize >= c {
                break;
            }
            c = node.prev_col as usize;
            b_idx = node.prev_beam_idx as usize;
        }
        self.prefix_prev_word.as_deref()
    }

    /// Extract Top-K distinct full-sentence paths using A* backward search over the flat Arena columns.
    pub fn nbest_sentences(&self, lm: &NlmView, user: &UserStore, max_k: usize) -> Vec<DecodedPath> {
        let n = self.input.len();
        if n == 0 || n >= self.columns.len() {
            return Vec::new();
        }
        let mut end_col = n;
        while end_col > 0 && self.columns[end_col].beam.is_empty() {
            end_col -= 1;
        }
        if end_col == 0 {
            return Vec::new();
        }

        let eos_id = lm.eos_id();

        #[derive(Clone)]
        struct AStarNode {
            f_score: i32,        // exact suffix score + forward best score at `col`
            suffix_score: i32,   // exact score of suffix edges chosen so far
            col: u16,            // current frontier moving backward toward 0
            beam_idx: u16,       // target forward beam node at `col`
            /// Suffix edges accumulated in reverse order: `(end_col, edge_idx)`
            rev_edges: Vec<(u16, u16)>,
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
        for (bi, bn) in self.columns[end_col].beam.iter().enumerate() {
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
                rev_edges: Vec::new(),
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
                    let edge = &self.columns[ec as usize].edges[ei as usize];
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
            let bn = &self.columns[cur_col].beam[node.beam_idx as usize];
            if bn.edge_idx == u16::MAX {
                // Separator hop
                heap.push(AStarNode {
                    f_score: node.f_score,
                    suffix_score: node.suffix_score,
                    col: bn.prev_col,
                    beam_idx: bn.prev_beam_idx,
                    rev_edges: node.rev_edges,
                });
                continue;
            }

            let chosen_edge = &self.columns[cur_col].edges[bn.edge_idx as usize];
            // 1. Always push the primary Viterbi backpointer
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

            // 2. Also branch to top alternative previous beam states entering `chosen_edge` for true N-best diversity
            if max_k > 1 {
                let prev_col = chosen_edge.start as usize;
                for (pbi, pnode) in self.columns[prev_col].beam.iter().enumerate().take(6) {
                    if pbi as u16 == bn.prev_beam_idx {
                        continue;
                    }
                    let (lm_p, next_st) = lm.score(pnode.lm_state, chosen_edge.word_id);
                    if next_st != bn.lm_state {
                        continue;
                    }
                    let prev_word_str = self.resolve_prev_word(prev_col, pbi);
                    let user_boost = effective_user_boost(
                        self.mode == DecoderMode::T9,
                        chosen_edge,
                        lm_p,
                        prev_word_str,
                        user,
                    );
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
    /// Used by the Rewriter's short-input T9 channel so high-frequency 2-4 char abbreviations
    /// (`不好意思`, `没关系`, `对不起`, `中国人`, `你好`, `现在`) remain accessible even when 24+
    /// single-character or half-abbrev candidates outscore them in the main Viterbi beam.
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
        let mut hits: Vec<(i32, &WordEdge)> = Vec::new();
        for e in &self.columns[n].edges {
            if e.start == 0 && e.syl_lens.len() == n && e.syl_lens.iter().all(|&l| l == 1) {
                let (lm_p, ns) = lm.score(col0_bn.lm_state, e.word_id);
                let (eos_p, _) = if eos_id != u32::MAX {
                    lm.score(ns, eos_id)
                } else {
                    (0, ns)
                };
                let ub = effective_user_boost(true, e, lm_p, prev_w, user);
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
    ///
    /// Viterbi lattice edges stay bounded by `cfg.frame_size` for fast multi-syllable decoding, while
    /// single-syllable dictionary + user entries starting at `from_pos` are read directly from `dicts`
    /// without truncation so high-homophone syllables (e.g., `yan`, `yi`, `ji`) expose every character.
    pub fn prefix_candidates_from(
        &self,
        from_pos: usize,
        dicts: &[&NdictView],
        lm: &NlmView,
        user: &UserStore,
        limit: usize,
    ) -> Vec<(String, u16, i32, SmallVec<[SyllableId; 6]>, bool)> {
        let n = self.input.len();
        if from_pos >= n || limit == 0 {
            return Vec::new();
        }
        let mut out: Vec<(String, u16, i32, SmallVec<[SyllableId; 6]>, bool)> = Vec::new();
        let mut seen: FxHashSet<String> = FxHashSet::default();
        let prev_word = self.prefix_prev_word.as_deref();

        // Collect all valid full/locked single-syllable edges starting at `from_pos`, grouped by `end_col`.
        let lock_at_start = self
            .locks
            .iter()
            .find(|lk| lk.begin as usize == from_pos);
        let mut single_syls_by_end: FxHashMap<usize, Vec<(SyllableId, i16)>> = FxHashMap::default();
        if let Some(edges) = self.graph.edges_starting_at.get(from_pos) {
            for e in edges {
                if e.kind != SegEdgeKind::Full && e.kind != SegEdgeKind::Locked {
                    continue;
                }
                let end_col = e.end as usize;
                if end_col <= from_pos || end_col > n {
                    continue;
                }
                for &(syl, pen) in &e.syllables {
                    if syl.is_abbrev() {
                        continue;
                    }
                    // On T9, never pollute single-syllable prefix candidates with neighbor-key drift alternatives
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
                    single_syls_by_end.entry(end_col).or_default().push((syl, pen));
                }
            }
        }

        // Longer spans first (multi-char words before single chars), ranked by LM unigram + dict cost + user boost
        for end_col in (from_pos + 1..=n).rev() {
            let mut span_map: FxHashMap<String, (i32, SmallVec<[SyllableId; 6]>, bool)> = FxHashMap::default();

            for e in self.columns[end_col].edges.iter().filter(|e| e.start as usize == from_pos) {
                let user_boost = user.score_boost_q1000_with_id(lm, prev_word, &e.word, e.word_id);
                let score = lm.unigram_score(e.word_id) + e.dict_cost_q1000 + user_boost;
                span_map
                    .entry(e.word.clone())
                    .and_modify(|cur| {
                        if score > cur.0 {
                            *cur = (score, e.syllables.clone(), e.is_user_word);
                        }
                    })
                    .or_insert((score, e.syllables.clone(), e.is_user_word));
            }

            if let Some(syl_list) = single_syls_by_end.get(&end_col) {
                for &(syl, pen) in syl_list {
                    let mut sv: SmallVec<[SyllableId; 6]> = SmallVec::new();
                    sv.push(syl);
                    for dict in dicts {
                        dict.lookup_syllables(&[syl], |entry| {
                            let wid = lm.word_id_or_unk(entry.word);
                            let user_boost = user.score_boost_q1000_with_id(lm, prev_word, entry.word, wid);
                            let score = lm.unigram_score(wid) + entry.cost_q1000 as i32 + pen as i32 + user_boost;
                            if let Some(cur) = span_map.get_mut(entry.word) {
                                if score > cur.0 {
                                    cur.0 = score;
                                    cur.1 = sv.clone();
                                    cur.2 = false;
                                }
                            } else {
                                span_map.insert(entry.word.to_string(), (score, sv.clone(), false));
                            }
                            true
                        });
                    }
                    if user.has_user_words() {
                        for w in user.lookup_user_syllables(&[syl]) {
                            let wid = lm.word_id_or_unk(w);
                            let user_boost = user.score_boost_q1000_with_id(lm, prev_word, w, wid);
                            let score = lm.unigram_score(wid) + pen as i32 + user_boost;
                            if let Some(cur) = span_map.get_mut(w) {
                                if score > cur.0 {
                                    cur.0 = score;
                                    cur.1 = sv.clone();
                                    cur.2 = true;
                                }
                            } else {
                                span_map.insert(w.to_string(), (score, sv.clone(), true));
                            }
                        }
                    }
                }
            }

            if span_map.is_empty() {
                continue;
            }
            let mut ranked: Vec<(String, i32, SmallVec<[SyllableId; 6]>, bool)> = span_map
                .into_iter()
                .map(|(w, (sc, syls, is_u))| (w, sc, syls, is_u))
                .collect();
            ranked.sort_unstable_by(|a, b| b.1.cmp(&a.1).then_with(|| a.0.cmp(&b.0)));

            for (word, score, syls, is_user) in ranked {
                if seen.insert(word.clone()) {
                    out.push((word, end_col as u16, score, syls, is_user));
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

        let _ = std::fs::remove_dir_all(&dir);
    }
}
