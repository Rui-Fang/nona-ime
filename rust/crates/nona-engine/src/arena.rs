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
    build_qwerty_graph, build_shuangpin_graph, build_t9_graph, SegEdgeKind, SegmentGraph,
    SyllableLock,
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
            nbest: 5,
            fuzzy: FuzzyFlags::empty(),
            t9_allow_abbrev: true,
            t9_max_abbr_len: 6,
            t9_tail_penalty_q1000: -15_000,
        }
    }
}

/// Active cursor inside one mounted `.ndict`'s T9 digit trie.
#[derive(Copy, Clone, Debug)]
struct T9Cursor {
    start: u16,
    dict_idx: u16,
    node_idx: u32,
}

/// Active cursor inside one mounted `.ndict`'s 16-bit syllable CSR trie.
#[derive(Clone, Debug)]
struct SylCursor {
    start: u16,
    dict_idx: u16,
    node_idx: u32,
    penalty_q1000: i16,
    syl_lens: SmallVec<[u8; 6]>,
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
        self.reset(mode, bos_state, prev_word);
        self.input.push_str(input);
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
        if self.input.len() >= 96 {
            return;
        }
        let prev_had_tail = self.last_col_had_tail_edge;
        self.input.push(ch);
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
            DecoderMode::T9 => build_t9_graph(
                &self.input,
                &self.locks,
                cfg.fuzzy,
                cfg.t9_allow_abbrev,
                cfg.t9_max_abbr_len,
            ),
            DecoderMode::Qwerty => build_qwerty_graph(&self.input, cfg.fuzzy),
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
        // Per `(start, word)` deduplication keeping best score
        let mut frame_buckets: FxHashMap<u16, Vec<(i32, WordEdge)>> = FxHashMap::default();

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
                    let slen = s.to_pinyin_string().len();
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
                    let slen = s.to_pinyin_string().len();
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
            let word_id = lm.word_id_or_unk(word);
            let uni = lm.unigram_score(word_id);
            let rank_score = uni + dict_cost_q1000;
            let bucket = frame_buckets.entry(start).or_default();
            if let Some(existing) = bucket.iter_mut().find(|(_, e)| e.word == word) {
                if dict_cost_q1000 > existing.1.dict_cost_q1000 {
                    existing.0 = rank_score;
                    existing.1.dict_cost_q1000 = dict_cost_q1000;
                    existing.1.syllables = syls;
                    existing.1.syl_lens = syl_lens;
                }
            } else {
                bucket.push((
                    rank_score,
                    WordEdge {
                        start,
                        end: col as u16,
                        word: word.to_string(),
                        word_id,
                        dict_cost_q1000,
                        is_user_word,
                        syllables: syls,
                        syl_lens,
                    },
                ));
            }
        };

        // 1. Fast T9 O(1) popcount digit-trie stepping (handles all exact full-syllable T9 multi-char & single-char words!)
        if self.mode == DecoderMode::T9 && cfg.fuzzy.is_empty() && (b'2'..=b'9').contains(&last_b) {
            // Advance existing cursors from col - 1
            let prev_t9 = &self.columns[col - 1].t9_cursors;
            for &c in prev_t9 {
                let dict = dicts[c.dict_idx as usize];
                if let Some(next_node) = dict.step_t9_digit(c.node_idx, last_b) {
                    next_t9_cursors.push(T9Cursor {
                        start: c.start,
                        dict_idx: c.dict_idx,
                        node_idx: next_node,
                    });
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
                            next_t9_cursors.push(T9Cursor {
                                start: start_pos,
                                dict_idx: di as u16,
                                node_idx: next_node,
                            });
                        }
                    }
                }
            }

            // Emit postings from active T9 cursors ending at `col`
            for &c in &next_t9_cursors {
                let dict = dicts[c.dict_idx as usize];
                let mut emitted = 0usize;
                let max_per_cursor = if dict.is_lm_presorted() {
                    cfg.frame_size
                } else {
                    usize::MAX
                };
                dict.for_each_t9_posting(c.node_idx, |entry| {
                    dict.read_syllables(entry.syl_seq_off, &mut self.syl_scratch);
                    if check_locks(c.start as usize, col, &self.syl_scratch) {
                        let syls: SmallVec<[SyllableId; 6]> =
                            self.syl_scratch.iter().copied().collect();
                        let lens: SmallVec<[u8; 6]> = syls
                            .iter()
                            .map(|s| s.to_pinyin_string().len() as u8)
                            .collect();
                        push_candidate(c.start, entry.word, entry.cost_q1000 as i32, false, syls, lens);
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
                                .map(|s| s.to_pinyin_string().len() as u8)
                                .collect();
                            push_candidate(start as u16, word, 0, true, sv, lens);
                        }
                    }
                }
            }
        }

        // 2. Syllable CSR Trie stepping:
        //    - Always used for QWERTY & Shuangpin & fuzzy T9
        //    - Also used in T9 when short abbrev/mixed full+abbrev matching is active or an abbrev lock exists
        let has_abbrev_lock = self.locks.iter().any(|lk| lk.syllable.is_abbrev());
        let use_syl_trie_full = self.mode != DecoderMode::T9
            || !cfg.fuzzy.is_empty()
            || has_abbrev_lock
            || (cfg.t9_allow_abbrev && self.input.len() <= cfg.t9_max_abbr_len);
        let edges_here = &self.graph.edges_ending_at[col];

        for seg_edge in edges_here {
            if seg_edge.kind == SegEdgeKind::Separator {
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
                            syl_lens: lens,
                        });
                    }
                }

                // b) Start new root cursors at `begin` (iterate all matching finals; no 16-child truncation!)
                for (di, dict) in dicts.iter().enumerate() {
                    if syl.is_abbrev() {
                        dict.step_initial(0, syl.initial() as u8, |nid, _| {
                            let mut lens = SmallVec::new();
                            lens.push(edge_span_len);
                            next_syl_cursors.push(SylCursor {
                                start: seg_edge.begin,
                                dict_idx: di as u16,
                                node_idx: nid,
                                penalty_q1000: edge_pen,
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

        // For deeper T9 columns (col >= 4), cap cursors before posting emission to guarantee low P99.
        // For col <= 3 (e.g. `75`, `94`, `644`, `444`), emit postings BEFORE capping so equal-penalty
        // abbrev cursors (`sh+j` 时间 vs `q+l` 起来) compete fairly by LM unigram score!
        if is_t9_mode && col >= 4 && next_syl_cursors.len() > 512 {
            next_syl_cursors.sort_unstable_by(|a, b| {
                b.penalty_q1000
                    .cmp(&a.penalty_q1000)
                    .then_with(|| a.start.cmp(&b.start))
            });
            next_syl_cursors.truncate(512);
        }

        let t9_exact_already_emitted = is_t9_mode && cfg.fuzzy.is_empty() && !has_abbrev_lock;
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
                usize::MAX
            };
            dict.for_each_syl_posting(sc.node_idx, |entry| {
                dict.read_syllables(entry.syl_seq_off, &mut self.syl_scratch);
                let sv: SmallVec<[SyllableId; 6]> = self.syl_scratch.iter().copied().collect();
                push_candidate(
                    sc.start,
                    entry.word,
                    entry.cost_q1000 as i32 + sc.penalty_q1000 as i32,
                    false,
                    sv,
                    sc.syl_lens.clone(),
                );
                emitted += 1;
                emitted < limit
            });
        }

        // Cap `next_syl_cursors` carried forward to subsequent columns for bounded worst-case latency
        if next_syl_cursors.len() > 384 {
            next_syl_cursors.sort_unstable_by(|a, b| {
                b.penalty_q1000
                    .cmp(&a.penalty_q1000)
                    .then_with(|| a.start.cmp(&b.start))
            });
            next_syl_cursors.truncate(384);
        }

        // 3. Truncate each `(start -> col)` frame to top `cfg.frame_size` by `unigram + dict_cost`
        let mut all_edges: Vec<WordEdge> = Vec::new();
        let mut starts: Vec<u16> = frame_buckets.keys().copied().collect();
        starts.sort_unstable();
        for st in starts {
            let mut bucket = frame_buckets.remove(&st).unwrap();
            bucket.sort_unstable_by(|a, b| b.0.cmp(&a.0).then_with(|| a.1.word.cmp(&b.1.word)));
            bucket.truncate(cfg.frame_size);
            for (_, edge) in bucket {
                all_edges.push(edge);
            }
        }

        // 4. Forward Viterbi Beam Search into column `col`
        let mut best_by_state: FxHashMap<LmState, BeamNode> = FxHashMap::default();
        for (ei, edge) in all_edges.iter().enumerate() {
            let prev_col = edge.start as usize;
            let prev_beam = &self.columns[prev_col].beam;
            if prev_beam.is_empty() {
                continue;
            }
            for (bi, pnode) in prev_beam.iter().enumerate() {
                let (lm_p, next_state) = lm.score(pnode.lm_state, edge.word_id);
                // Walk past separator hops (`edge_idx == u16::MAX`) to preserve bigram boost across `'` / T9 `1`
                let prev_word_str = {
                    let mut c = prev_col;
                    let mut b_idx = bi;
                    let mut found = None;
                    while c > 0 {
                        let node = &self.columns[c].beam[b_idx];
                        if node.edge_idx != u16::MAX {
                            found = Some(self.columns[c].edges[node.edge_idx as usize].word.as_str());
                            break;
                        }
                        if node.prev_col as usize >= c {
                            break;
                        }
                        c = node.prev_col as usize;
                        b_idx = node.prev_beam_idx as usize;
                    }
                    found.or_else(|| self.prefix_prev_word.as_deref())
                };
                let user_boost = user.score_boost_q1000(lm, prev_word_str, &edge.word);
                let total = pnode.score + lm_p + edge.dict_cost_q1000 + user_boost;

                best_by_state
                    .entry(next_state)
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

        let mut beam: Vec<BeamNode> = best_by_state.into_values().collect();
        beam.sort_unstable_by(|a, b| b.score.cmp(&a.score));
        beam.truncate(cfg.beam_size);

        self.columns[col] = Column {
            t9_cursors: next_t9_cursors,
            syl_cursors: next_syl_cursors,
            user_syl_cursors: next_user_syl_cursors,
            edges: all_edges,
            beam,
        };
    }

    /// Extract Top-K distinct full-sentence paths using A* backward search over the flat Arena columns.
    pub fn nbest_sentences(&self, lm: &NlmView, max_k: usize) -> Vec<DecodedPath> {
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
                    let step_cost = lm_p + chosen_edge.dict_cost_q1000;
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

    /// Collect prefix candidates starting at `from_pos` (e.g., partial words & single characters for selection).
    pub fn prefix_candidates_from(
        &self,
        from_pos: usize,
        lm: &NlmView,
        limit: usize,
    ) -> Vec<(String, u16, i32, SmallVec<[SyllableId; 6]>, bool)> {
        let n = self.input.len();
        if from_pos >= n {
            return Vec::new();
        }
        let mut out: Vec<(String, u16, i32, SmallVec<[SyllableId; 6]>, bool)> = Vec::new();
        let mut seen: FxHashSet<String> = FxHashSet::default();

        // Longer spans first (multi-char words before single chars), ranked by unigram + dict cost
        for end_col in (from_pos + 1..=n).rev() {
            let mut span_edges: Vec<&WordEdge> = self.columns[end_col]
                .edges
                .iter()
                .filter(|e| e.start as usize == from_pos)
                .collect();
            span_edges.sort_unstable_by(|a, b| {
                let sa = lm.unigram_score(a.word_id) + a.dict_cost_q1000;
                let sb = lm.unigram_score(b.word_id) + b.dict_cost_q1000;
                sb.cmp(&sa)
            });
            for e in span_edges {
                if seen.insert(e.word.clone()) {
                    let score = lm.unigram_score(e.word_id) + e.dict_cost_q1000;
                    out.push((e.word.clone(), e.end, score, e.syllables.clone(), e.is_user_word));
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
