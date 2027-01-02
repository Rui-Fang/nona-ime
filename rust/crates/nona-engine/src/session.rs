//! High-level IME session state machine coordinating decoding, candidate assembly,
//! `u`-mode Chaizi, English 26-key completion, OpenCC S2T/T2S, stroke filter, and learning.

use std::sync::Arc;
use nona_dict::NdictView;
use nona_lm::{LmState, NlmView};
use nona_nn::{KvTreeSession, NnlmView};
use nona_pinyin::graph::{KeyAlts, SyllableLock};
use nona_pinyin::{FuzzyFlags, ShuangpinScheme, SyllableId};
use nona_text::{ChaiziTable, EnglishTable, OpenCcMode, OpenCcTable, StrokeTable};
use nona_user::UserStore;
use rustc_hash::FxHashSet;
use smallvec::SmallVec;
use crate::arena::{DecodeConfig, DecodedSegment, DecoderMode, IncrementalDecoder};

#[derive(Copy, Clone, Eq, PartialEq, Debug, Default)]
#[repr(u8)]
pub enum InputMode {
    #[default]
    ChineseT9 = 0,
    ChineseQwerty = 1,
    ChineseShuangpin = 2,
    EnglishQwerty = 3,
}

impl InputMode {
    pub fn from_u8(v: u8) -> Self {
        match v {
            0 => Self::ChineseT9,
            1 => Self::ChineseQwerty,
            2 => Self::ChineseShuangpin,
            3 => Self::EnglishQwerty,
            _ => Self::ChineseT9,
        }
    }
}

#[derive(Copy, Clone, Eq, PartialEq, Debug)]
#[repr(u8)]
pub enum CandidateSource {
    Sentence = 0,
    PrefixWord = 1,
    CustomPhrase = 2,
    MixedEnglish = 3,
    Chaizi = 4,
    EnglishWord = 5,
    Prediction = 6,
}

#[derive(Clone, Debug)]
pub struct CandidateItem {
    /// Display text (after OpenCC conversion if active).
    pub display: String,
    /// Underlying Simplified text (used for learning/LM continuity).
    pub raw_simplified: String,
    /// Optional comment (e.g. chaizi decomposition or pinyin hint).
    pub comment: String,
    pub source: CandidateSource,
    /// Byte offset in current composing input consumed if selected.
    pub consume_end: u16,
    pub syllables: SmallVec<[SyllableId; 6]>,
    pub is_user_word: bool,
    /// First-pass lattice log10 score in q1000 units (for neural rescoring & diagnostics).
    pub score_q1000: i32,
    /// Word-level segments for `CandidateSource::Sentence` (for per-word learning and LM context).
    pub segments: Vec<DecodedSegment>,
}

#[derive(Clone, Debug)]
pub struct PreeditSpan {
    pub text: String,
    pub locked: bool,
}

#[derive(Clone, Debug)]
pub struct T9SideOption {
    pub begin: u16,
    pub end: u16,
    pub syllable: SyllableId,
    pub label: String,
}

#[derive(Copy, Clone, Eq, PartialEq, Debug, Default)]
#[repr(u8)]
pub enum NeuralGateMode {
    #[default]
    Legacy = 0,
    Contextual = 1,
    All = 2,
}

#[derive(Clone, Debug)]
pub struct EngineConfig {
    pub input_mode: InputMode,
    pub shuangpin_scheme: ShuangpinScheme,
    pub opencc_mode: OpenCcMode,
    pub fuzzy: FuzzyFlags,
    pub enable_prediction: bool,
    pub enable_t9_mixed_english: bool,
    pub enable_english_completion: bool,
    pub enable_learning: bool,
    pub enable_neural_rescore: bool,
    pub neural_gate_mode: NeuralGateMode,
    pub neural_min_chars: usize,
    pub neural_rescore_single_seg: bool,
    pub neural_len_bonus_q1000: f64,
    pub neural_beta_q1000: f64,
    pub neural_topk: usize,
    /// Zero retains the original rerank-only neural pass.
    pub neural_beam_size: usize,
    pub neural_beam_expand: usize,
    pub decode: DecodeConfig,
}

impl Default for EngineConfig {
    fn default() -> Self {
        Self {
            input_mode: InputMode::ChineseT9,
            shuangpin_scheme: ShuangpinScheme::Xiaohe,
            opencc_mode: OpenCcMode::Off,
            fuzzy: FuzzyFlags::empty(),
            enable_prediction: true,
            enable_t9_mixed_english: true,
            enable_english_completion: true,
            enable_learning: true,
            enable_neural_rescore: true,
            neural_gate_mode: NeuralGateMode::Legacy,
            neural_min_chars: 5,
            neural_rescore_single_seg: false,
            neural_len_bonus_q1000: 0.0,
            neural_beta_q1000: 700.0,
            neural_topk: 8,
            neural_beam_size: 0,
            neural_beam_expand: 24,
            decode: DecodeConfig::default(),
        }
    }
}

/// Shared read-only mmap resources mounted into the engine.
#[derive(Clone)]
pub struct EngineResources {
    pub base_dict: Arc<NdictView>,
    /// Optional Taiwan regional overlay `.ndict` (auto-mounted in `OpenCcMode::S2TW` / `S2TWP`).
    pub tw_dict: Option<Arc<NdictView>>,
    /// Optional Hong Kong regional overlay `.ndict` (auto-mounted in `OpenCcMode::S2HK`).
    pub hk_dict: Option<Arc<NdictView>>,
    pub extra_dicts: Vec<(String, Arc<NdictView>, bool)>, // (id, view, enabled)
    pub lm: Arc<NlmView>,
    /// Optional zero-copy mmap quantized neural LM rescorer (`base.nnlm`).
    pub nnlm: Option<Arc<NnlmView>>,
    pub opencc: Option<Arc<OpenCcTable>>,
    pub chaizi: Option<Arc<ChaiziTable>>,
    pub stroke: Option<Arc<StrokeTable>>,
    pub english: Option<Arc<EnglishTable>>,
}

pub struct BeamRescoreJob {
    revision: u64,
    pub nnlm: Arc<NnlmView>,
    lm: Arc<NlmView>,
    opencc: Option<Arc<OpenCcTable>>,
    lattice: crate::arena::BeamLattice,
    context: String,
    config: EngineConfig,
    indices: Vec<usize>,
    first_pass: Vec<CandidateItem>,
}

pub struct BeamRescoreResult {
    revision: u64,
    indices: Vec<usize>,
    items: Vec<CandidateItem>,
    displays: FxHashSet<String>,
}

impl BeamRescoreJob {
    pub fn execute(&self, tree: &mut KvTreeSession) -> BeamRescoreResult {
        let nnlm = &self.nnlm;
        let root = tree.reset_for_context(nnlm, &self.context);
        let paths = self.lattice.neural_guided_decode(&self.lm, nnlm, tree, root, &self.config);
        let end = self.first_pass[0].consume_end;
        let mut union = Vec::new();
        let mut missing = Vec::new();
        for item in &self.first_pass {
            if let Some((path, lp)) = paths.iter().find(|(p, _)| p.sentence == item.raw_simplified) {
                if item.score_q1000 >= path.score {
                    union.push((item.clone(), *lp));
                }
            } else {
                missing.push(item);
            }
        }
        let batch: Vec<_> = missing.iter().map(|c| (root, c.raw_simplified.as_str())).collect();
        let scores = tree.score_text_extensions(nnlm, &batch);
        union.extend(missing.into_iter().zip(scores).map(|(item, (_, lp))| (item.clone(), lp)));
        for (path, lp) in paths {
            if path.end_col != end
                || path.sentence.is_empty()
                || union.iter().any(|(item, _)| item.raw_simplified == path.sentence)
            {
                continue;
            }
            let item = CandidateItem {
                display: self.opencc.as_ref().map_or_else(
                    || path.sentence.clone(),
                    |occ| occ.convert(&path.sentence, self.config.opencc_mode),
                ),
                raw_simplified: path.sentence,
                comment: String::new(),
                source: CandidateSource::Sentence,
                consume_end: end,
                syllables: path.segments.iter().flat_map(|s| s.syllables.iter().copied()).collect(),
                is_user_word: path.segments.len() == 1 && path.segments[0].is_user_word,
                score_q1000: path.score,
                segments: path.segments,
            };
            union.push((item, lp));
        }
        let fused = |(item, lp): &(CandidateItem, f32)| {
            item.score_q1000 as f64
                + self.config.neural_beta_q1000 * *lp as f64
                + self.config.neural_len_bonus_q1000 * item.raw_simplified.chars().count() as f64
        };
        union.sort_by(|a, b| {
            fused(b).total_cmp(&fused(a)).then_with(|| a.0.raw_simplified.cmp(&b.0.raw_simplified))
        });
        let mut displays = FxHashSet::default();
        union.retain(|(item, _)| displays.insert(item.display.clone()));
        BeamRescoreResult {
            revision: self.revision,
            indices: self.indices.clone(),
            items: union.into_iter().map(|(item, _)| item).collect(),
            displays,
        }
    }
}

/// Self-contained snapshot extracted under lock so neural rescoring runs 100% lock-free.
pub struct RescoreJob {
    pub revision: u64,
    pub nnlm: Arc<NnlmView>,
    pub context: String,
    pub indices: Vec<usize>,
    pub texts: Vec<String>,
}

impl EngineResources {
    pub fn active_dicts_for(&self, opencc_mode: OpenCcMode) -> Vec<&NdictView> {
        let mut v = Vec::with_capacity(2 + self.extra_dicts.len());
        v.push(self.base_dict.as_ref());
        match opencc_mode {
            OpenCcMode::S2TW | OpenCcMode::S2TWP => {
                if let Some(ref tw) = self.tw_dict {
                    v.push(tw.as_ref());
                }
            }
            OpenCcMode::S2HK => {
                if let Some(ref hk) = self.hk_dict {
                    v.push(hk.as_ref());
                }
            }
            _ => {}
        }
        for (_, d, enabled) in &self.extra_dicts {
            if *enabled {
                v.push(d.as_ref());
            }
        }
        v
    }
}

#[derive(Clone, Debug)]
struct PendingLearning {
    prev_word: Option<String>,
    first_word: Option<String>,
    learn_segs: Vec<(String, String, bool)>,
    coined_phrase: Option<(String, String)>,
    now_ms: i64,
}

#[derive(Clone, Eq, PartialEq, Debug)]
struct ShortColKey {
    prefix: SmallVec<[u8; 6]>,
    mode: InputMode,
    shuangpin: ShuangpinScheme,
    opencc: OpenCcMode,
    fuzzy_bits: u32,
    locks_sig: u64,
    dicts_sig: u64,
    user_rev: u64,
    prev_word: Option<SmallVec<[u8; 16]>>,
    col_from0_sig: u64,
    alts_sig: u64,
}

#[derive(Clone, Eq, PartialEq, Debug)]
struct ShortTailState {
    short_max_end: usize,
    col_keys: SmallVec<[ShortColKey; 6]>,
    excluded_raw: Vec<String>,
    excluded_disp: Vec<String>,
}

const MAX_SURROUNDING_CONTEXT_CHARS: usize = 32;

fn sanitize_surrounding_text(raw: &str) -> String {
    // Only keep text on the current line after the last line/paragraph separator,
    // scanning backwards so oversized host buffers remain O(MAX_SURROUNDING_CONTEXT_CHARS).
    let line = raw
        .rsplit(['\n', '\r', '\u{2028}', '\u{2029}'])
        .next()
        .unwrap_or("");
    let mut rev_chars: SmallVec<[char; MAX_SURROUNDING_CONTEXT_CHARS]> = SmallVec::new();
    for c in line.chars().rev() {
        if c == '\t' {
            rev_chars.push(' ');
        } else if !c.is_control()
            && !matches!(c, '\u{200B}' | '\u{200C}' | '\u{200D}' | '\u{FEFF}')
        {
            rev_chars.push(c);
        }
        if rev_chars.len() >= MAX_SURROUNDING_CONTEXT_CHARS {
            break;
        }
    }
    rev_chars.reverse();
    let trimmed: String = rev_chars.into_iter().collect();
    trimmed.trim_start().to_string()
}

pub struct NonaSession {
    pub resources: EngineResources,
    pub user: UserStore,
    pub config: EngineConfig,
    decoder: IncrementalDecoder,
    kv_tree: Option<(Arc<NnlmView>, Box<KvTreeSession>)>,
    /// Complete raw key string for the current utterance (including bytes consumed by `committed_prefix`).
    full_input: String,
    /// Spatial touch-drift alternatives parallel to `full_input` (one entry per byte).
    full_alts: Vec<KeyAlts>,
    /// Selected prefix segments within the current utterance: `(simplified_word, syllables, end_byte_in_full_input)`.
    committed_prefix: Vec<(String, SmallVec<[SyllableId; 6]>, usize)>,
    /// Current raw input for English or `u`-mode Chaizi.
    raw_buffer: String,
    /// Active stroke filter digits (`b'1'..=b'5'`).
    stroke_filter: Vec<u8>,
    /// Transient surrounding context word before cursor (1-4 CJK chars for 3-gram LM & bigram prediction).
    surrounding_word: Option<String>,
    /// Transient richer surrounding text before cursor (up to 32 chars incl. punctuation/digits/English for neural rescoring).
    surrounding_text: String,
    /// Whether `surrounding_word` originated while `enable_learning` was true (prevents incognito -> normal bigram leak).
    surrounding_learnable: bool,
    /// Deferred learning record from the most recent commit; flushed on forward action or discarded on immediate delete.
    pending_learning: Option<PendingLearning>,
    /// Cached candidates for the current state.
    candidates: Vec<CandidateItem>,
    display_order: Vec<usize>,
    /// Per-column (`end_col = 1..=6`) cache of sorted single-syllable/short prefix candidates.
    /// Avoids recomputing `end_col < input.len()` during keystrokes 1..=6 and all backspaces.
    short_col_cache: [Option<(ShortColKey, Vec<CandidateItem>)>; 6],
    /// In-place tail cache for `self.candidates[cached_tail_start..]` (`end_col = 1..=min(n, 6)`),
    /// supporting collision-tolerant `splice(0..cached_tail_start, head)` with zero allocations.
    cached_tail_state: Option<ShortTailState>,
    cached_tail_start: usize,
    cached_tail_raw: FxHashSet<String>,
    cached_tail_disp: FxHashSet<String>,
    /// Cached preedit spans.
    preedit_spans: Vec<PreeditSpan>,
    /// Cached left-panel T9 options.
    t9_options: Vec<T9SideOption>,
    /// Last committed text produced by `select_candidate` / `commit_raw` (consumed by caller).
    pub pending_commit: Option<String>,
    /// Monotonic revision for T9 lock staleness validation.
    pub revision: u64,
}

impl NonaSession {
    pub fn new(resources: EngineResources, user: UserStore, config: EngineConfig) -> Self {
        let bos = resources.lm.bos_state();
        let dmode = decoder_mode_for(&config);
        Self {
            resources,
            user,
            config,
            kv_tree: None,
            decoder: IncrementalDecoder::new(dmode, bos),
            full_input: String::new(),
            full_alts: Vec::new(),
            committed_prefix: Vec::new(),
            raw_buffer: String::new(),
            stroke_filter: Vec::new(),
            surrounding_word: None,
            surrounding_text: String::new(),
            surrounding_learnable: false,
            pending_learning: None,
            candidates: Vec::new(),
            display_order: Vec::new(),
            short_col_cache: std::array::from_fn(|_| None),
            cached_tail_state: None,
            cached_tail_start: 0,
            cached_tail_raw: FxHashSet::default(),
            cached_tail_disp: FxHashSet::default(),
            preedit_spans: Vec::new(),
            t9_options: Vec::new(),
            pending_commit: None,
            revision: 1,
        }
    }

    pub fn is_composing(&self) -> bool {
        !self.decoder.input().is_empty()
            || !self.committed_prefix.is_empty()
            || !self.raw_buffer.is_empty()
    }

    pub fn is_chaizi_mode(&self) -> bool {
        self.raw_buffer.starts_with('u') && self.config.input_mode == InputMode::ChineseQwerty
    }

    /// Canonical storage. UI indices are slots in display_order().
    pub fn candidates(&self) -> &[CandidateItem] {
        &self.candidates
    }

    pub fn canonical_candidates(&self) -> &[CandidateItem] {
        &self.candidates
    }

    pub fn display_order(&self) -> &[usize] {
        &self.display_order
    }

    pub fn display_candidate(&self, slot: usize) -> Option<&CandidateItem> {
        self.candidates.get(*self.display_order.get(slot)?)
    }

    pub fn display_candidates(&self) -> impl Iterator<Item = &CandidateItem> {
        self.display_order.iter().map(|&i| &self.candidates[i])
    }

    pub fn internal_sentence_candidates(&self) -> Vec<&CandidateItem> {
        self.candidates
            .iter()
            .filter(|c| c.source == CandidateSource::Sentence)
            .collect()
    }

    pub fn remaining_keys(&self) -> &str {
        self.decoder.input()
    }

    pub fn selected_prefix(&self) -> String {
        self.committed_prefix
            .iter()
            .map(|(w, _, _)| self.apply_opencc(w))
            .collect()
    }

    fn long_sentence(&self, top: &CandidateItem) -> bool {
        self.raw_buffer.is_empty()
            && self.stroke_filter.is_empty()
            && self.config.input_mode != InputMode::EnglishQwerty
            && top.display.chars().count() >= 4
            && !is_whole_pure_abbrev(top)
    }

    // Each cut uses a decoder key offset, including abbreviated syllables and separators.
    fn boundaries(&self, path: &CandidateItem, end: u16) -> Vec<(String, u16, usize)> {
        let frontier = self.decoder.locks().last().map_or(0, |l| l.end);
        let mut text = String::new();
        let mut count = 0;
        let mut cuts = Vec::new();
        for seg in &path.segments {
            text.push_str(&seg.word);
            count += seg.syllables.len();
            let len = text.chars().count();
            if len > 4 || seg.end >= end {
                break;
            }
            if len >= 2 && seg.end >= frontier {
                cuts.push((text.clone(), seg.end, count));
            }
        }
        cuts
    }

    fn rebuild_display_order(&mut self) {
        self.display_order.clear();
        self.display_order.extend(0..self.candidates.len());
        let mut sentences = self
            .candidates
            .iter()
            .enumerate()
            .filter(|(_, c)| c.source == CandidateSource::Sentence);
        let Some((first, top)) = sentences.next() else {
            return;
        };
        if !self.long_sentence(top) {
            return;
        }
        let four = top.display.chars().count() == 4;
        let next = sentences.next().map(|(i, _)| i);
        let best = self
            .candidates
            .iter()
            .filter(|c| c.source == CandidateSource::Sentence)
            .map(|c| c.score_q1000)
            .max()
            .unwrap_or_default();
        // Sum relative probabilities at matching segment ends in log10 score units.
        let mut support = std::collections::BTreeMap::new();
        for (i, path) in self
            .candidates
            .iter()
            .enumerate()
            .filter(|(_, c)| c.source == CandidateSource::Sentence)
        {
            let weight = 10f64.powf((path.score_q1000 as f64 - best as f64) / 1000.0);
            for (word, end, _) in self.boundaries(path, top.consume_end) {
                let entry = support
                    .entry(word)
                    .or_insert_with(std::collections::BTreeMap::new)
                    .entry(end)
                    .or_insert((0.0, false));
                entry.0 += weight;
                entry.1 |= i == first;
            }
        }
        let mut cuts = Vec::new();
        for (i, c) in self.candidates.iter().enumerate() {
            if c.source != CandidateSource::PrefixWord || c.syllables.len() < 2 {
                continue;
            }
            if let Some(&(mass, primary)) = support
                .get(&c.raw_simplified)
                .and_then(|ends| ends.get(&c.consume_end))
            {
                let len = c.display.chars().count();
                if (2..=4).contains(&len) && !(four && len == 4) {
                    cuts.push((i, len, mass.ln() + if primary { 12.0 } else { 0.0 }));
                }
            }
        }
        cuts.sort_by(|a, b| b.2.total_cmp(&a.2));
        if let Some(pos) = cuts.iter().position(|c| c.1 <= 3) {
            cuts[..=pos].rotate_right(1);
        }
        let mut front = vec![first];
        if four {
            front.extend(next);
        }
        front.extend(cuts.iter().map(|c| c.0));
        let offset = self
            .candidates
            .iter()
            .take_while(|c| c.source == CandidateSource::CustomPhrase)
            .count();
        let tail = offset + front.len();
        for (slot, index) in front.into_iter().enumerate() {
            let rest = &mut self.display_order[offset + slot..];
            let pos = rest.iter().position(|&i| i == index).unwrap();
            rest[..=pos].rotate_right(1);
        }

        // Stable groups keep the decoder's order within each band. Only the
        // projection changes, so selection and forgetting use the same slots.
        if !four {
            let is_t9 = self.config.input_mode == InputMode::ChineseT9;
            let reachable = self.decoder.full_reachable_to_end();
            let fallback = !reachable[..self.decoder.input().len()].contains(&true);
            self.display_order[tail..].sort_by_cached_key(|&i| {
                let c = &self.candidates[i];
                let len = c.display.chars().count();
                let has_t9_abbrev = is_t9
                    && !c.syllables.is_empty()
                    && c.syllables.iter().map(|&s| min_t9_full_digits(s)).sum::<usize>()
                        > c.consume_end as usize;
                if c.source != CandidateSource::PrefixWord || len > 4 {
                    4
                } else if has_t9_abbrev || (!fallback && !reachable[c.consume_end as usize]) {
                    3
                } else {
                    match len {
                        1 => 2,
                        4 => 1,
                        _ => 0,
                    }
                }
            });
            return;
        }
        self.display_order[tail..].sort_by_key(|&i| {
            let c = &self.candidates[i];
            match (c.source, c.display.chars().count()) {
                (CandidateSource::Sentence, _) => 2,
                (CandidateSource::PrefixWord, 1) => 1,
                (_, len) if len > 3 => 2,
                _ => 0,
            }
        });
    }

    pub fn preedit_spans(&self) -> &[PreeditSpan] {
        &self.preedit_spans
    }

    pub fn t9_options(&self) -> &[T9SideOption] {
        &self.t9_options
    }

    pub fn stroke_filter(&self) -> &[u8] {
        &self.stroke_filter
    }

    pub fn has_locks(&self) -> bool {
        !self.decoder.locks().is_empty()
    }

    pub fn take_commit(&mut self) -> Option<String> {
        self.pending_commit.take()
    }

    pub fn set_config(&mut self, cfg: EngineConfig) {
        let mode_changed = cfg.input_mode != self.config.input_mode
            || cfg.shuangpin_scheme != self.config.shuangpin_scheme;
        let fuzzy_changed = cfg.fuzzy != self.config.fuzzy;
        let abbrev_changed = cfg.decode.t9_allow_abbrev != self.config.decode.t9_allow_abbrev
            || cfg.decode.t9_max_abbr_len != self.config.decode.t9_max_abbr_len;
        let opencc_changed = cfg.opencc_mode != self.config.opencc_mode;
        let was_learning = self.config.enable_learning;
        let had_predictions = !self.is_composing() && !self.candidates.is_empty();
        self.config = cfg;
        if !self.config.enable_learning {
            self.pending_learning = None;
            self.surrounding_learnable = false;
            if !self.config.enable_prediction {
                self.surrounding_word = None;
                self.surrounding_text.clear();
            }
        } else if !was_learning && !self.surrounding_learnable {
            // Leaving a sensitive/no-learning field: never retain its surrounding text into a learnable field
            self.surrounding_word = None;
            self.surrounding_text.clear();
        }
        if mode_changed {
            self.reset();
        } else if self.is_composing() {
            if (fuzzy_changed || abbrev_changed || opencc_changed) && !self.decoder.input().is_empty() {
                let dicts = self.resources.active_dicts_for(self.config.opencc_mode);
                let mut dcfg = self.config.decode;
                dcfg.fuzzy = self.config.fuzzy;
                self.decoder.rebuild_all(&dicts, &self.resources.lm, &self.user, &dcfg);
            }
            if !self.raw_buffer.is_empty() {
                if self.config.input_mode == InputMode::EnglishQwerty {
                    self.refresh_english_outputs();
                } else {
                    self.refresh_chaizi_outputs();
                }
            } else {
                self.refresh_outputs();
            }
        } else if had_predictions {
            if self.config.input_mode == InputMode::EnglishQwerty {
                if !self.config.enable_prediction || !self.config.enable_english_completion {
                    self.candidates.clear();
                    self.display_order.clear();
                }
            } else if self.config.enable_prediction {
                self.populate_predictions();
            } else {
                self.candidates.clear();
                self.display_order.clear();
            }
        }
    }

    pub fn set_surrounding_context(&mut self, text_before_cursor: &str) {
        if text_before_cursor.is_empty()
            || (!self.config.enable_learning && !self.config.enable_prediction)
        {
            self.surrounding_word = None;
            self.surrounding_text.clear();
            self.surrounding_learnable = false;
            return;
        }
        self.set_surrounding_text(text_before_cursor);
    }

    /// Supply explicit offline query context before reset, independent of prediction.
    /// Editor integrations should use set_surrounding_context for privacy filtering.
    pub fn set_surrounding_text(&mut self, text_before_cursor: &str) {
        let cleaned = sanitize_surrounding_text(text_before_cursor);
        if cleaned.is_empty() {
            self.surrounding_word = None;
            self.surrounding_text.clear();
            self.surrounding_learnable = false;
            return;
        }
        // Normalize Traditional surrounding context to Simplified for both neural rescoring and base.nlm lookup
        let norm_text = if let Some(ref occ) = self.resources.opencc {
            occ.convert(&cleaned, OpenCcMode::T2S)
        } else {
            cleaned
        };
        self.surrounding_text = norm_text;
        self.surrounding_learnable = self.config.enable_learning;

        // Extract trailing 1-4 CJK characters as transient 3-gram / bigram LM prefix context
        let tail: String = self
            .surrounding_text
            .chars()
            .rev()
            .take_while(|c| is_cjk(*c))
            .take(4)
            .collect::<Vec<_>>()
            .into_iter()
            .rev()
            .collect();
        if tail.is_empty() {
            self.surrounding_word = None;
            return;
        }
        // Longest suffix present in LM vocab (or user bigram history when learning is enabled)
        let chars: Vec<char> = tail.chars().collect();
        for start in 0..chars.len() {
            let slice: String = chars[start..].iter().collect();
            if self.resources.lm.word_id(&slice).is_some()
                || (self.config.enable_learning
                    && !self.user.predict_next_words(&slice, 1).is_empty())
            {
                self.surrounding_word = Some(slice);
                return;
            }
        }
        self.surrounding_word = None;
    }

    fn append_surrounding_text(&mut self, text: &str) {
        if text.is_empty() {
            return;
        }
        let mut combined = String::with_capacity(self.surrounding_text.len() + text.len());
        combined.push_str(&self.surrounding_text);
        combined.push_str(text);
        self.surrounding_text = sanitize_surrounding_text(&combined);
    }

    /// Commit any deferred learning staged by the previous `select_candidate` into `UserStore`.
    pub fn confirm_pending_learning(&mut self) -> bool {
        let Some(pl) = self.pending_learning.take() else {
            return false;
        };
        if !self.config.enable_learning {
            return false;
        }
        if let (Some(prev), Some(first)) = (pl.prev_word.as_deref(), pl.first_word.as_deref()) {
            if !prev.is_empty() && !first.is_empty() {
                self.user.learn_bigram(prev, first, pl.now_ms);
            }
        }
        if !pl.learn_segs.is_empty() {
            self.user.learn_sentence(&pl.learn_segs, pl.now_ms);
        }
        if let Some((py, word)) = pl.coined_phrase {
            let _ = self.user.add_user_word(&py, &word, pl.now_ms);
        }
        true
    }

    /// Discard deferred learning when the user immediately deletes the just-committed text.
    pub fn cancel_pending_learning(&mut self) -> bool {
        self.pending_learning.take().is_some()
    }

    pub fn has_pending_learning(&self) -> bool {
        self.pending_learning.is_some()
    }

    pub fn surrounding_text(&self) -> &str {
        &self.surrounding_text
    }

    pub fn reset(&mut self) {
        let bos = self.initial_lm_state();
        let dmode = decoder_mode_for(&self.config);
        self.decoder.reset(dmode, bos, self.surrounding_word.clone());
        self.full_input.clear();
        self.full_alts.clear();
        self.committed_prefix.clear();
        self.raw_buffer.clear();
        self.stroke_filter.clear();
        self.candidates.clear();
        self.display_order.clear();
        self.short_col_cache = std::array::from_fn(|_| None);
        self.cached_tail_state = None;
        self.cached_tail_start = 0;
        self.preedit_spans.clear();
        self.t9_options.clear();
        self.revision = self.revision.wrapping_add(1);
    }

    fn initial_lm_state(&self) -> LmState {
        let mut st = self.resources.lm.bos_state();
        if let Some(ref w) = self.surrounding_word {
            if let Some(id) = self.resources.lm.word_id(w) {
                st = LmState {
                    prev2: self.resources.lm.bos_id(),
                    prev1: id,
                };
            }
        }
        st
    }

    fn prefix_lm_state_and_prev(&self) -> (LmState, Option<String>) {
        let mut st = self.initial_lm_state();
        let mut prev_w = self.surrounding_word.clone();
        for (w, _, _) in &self.committed_prefix {
            let wid = self.resources.lm.word_id_or_unk(w);
            let (_, next_st) = self.resources.lm.score(st, wid);
            st = next_st;
            prev_w = Some(w.clone());
        }
        (st, prev_w)
    }

    fn frontier_offset(&self) -> usize {
        self.committed_prefix.last().map(|(_, _, end)| *end).unwrap_or(0)
    }

    fn rebuild_decoder_from_frontier(&mut self, locks: Vec<SyllableLock>) {
        let frontier = self.frontier_offset();
        let rem = self.full_input.get(frontier..).unwrap_or("").to_string();
        let rem_alts: Vec<KeyAlts> = self.full_alts.get(frontier..).unwrap_or(&[]).to_vec();
        let (bos, prev_w) = self.prefix_lm_state_and_prev();
        let dmode = decoder_mode_for(&self.config);
        let dicts = self.resources.active_dicts_for(self.config.opencc_mode);
        let mut dcfg = self.config.decode;
        dcfg.fuzzy = self.config.fuzzy;
        self.decoder.reset_with_input_and_alts(
            dmode,
            bos,
            prev_w,
            &rem,
            &rem_alts,
            locks,
            &dicts,
            &self.resources.lm,
            &self.user,
            &dcfg,
        );
    }

    /// Handle a character input (T9 `'1'..='9'`, QWERTY/Shuangpin/English ASCII letter or `'`).
    pub fn push_char(&mut self, ch: char) {
        self.push_char_with_alts(ch, KeyAlts::NONE);
    }

    /// Handle a character input with optional spatial touch-drift alternatives from keyboard coordinates.
    pub fn push_char_with_alts(&mut self, ch: char, alts: KeyAlts) {
        self.push_key(ch, alts, true);
    }

    /// Decode a complete offline query without building UI candidates for every prefix.
    pub fn push_query(&mut self, input: &str) {
        for ch in input.chars() {
            self.push_key(ch, KeyAlts::NONE, false);
        }
        if !self.decoder.input().is_empty() && self.raw_buffer.is_empty() {
            self.refresh_outputs();
        }
    }

    fn push_key(&mut self, ch: char, alts: KeyAlts, refresh: bool) {
        if self.full_input.is_empty() && self.raw_buffer.is_empty() {
            // Starting a new composing utterance confirms the previous commit was kept (not deleted)
            self.confirm_pending_learning();
        }
        self.stroke_filter.clear();
        self.revision = self.revision.wrapping_add(1);

        // 1. English 26-key mode
        if self.config.input_mode == InputMode::EnglishQwerty {
            if ch.is_ascii_alphabetic() || ch == '\'' {
                if self.raw_buffer.len() < 96 {
                    self.raw_buffer.push(ch);
                    self.refresh_english_outputs();
                }
            } else {
                // Commit pending English word + punctuation directly
                let mut out = std::mem::take(&mut self.raw_buffer);
                out.push(ch);
                if self.config.enable_learning || self.config.enable_prediction {
                    self.append_surrounding_text(&out);
                } else {
                    self.surrounding_text.clear();
                }
                self.surrounding_word = None;
                self.surrounding_learnable = false;
                self.pending_commit = Some(out);
                self.candidates.clear();
                self.display_order.clear();
                self.preedit_spans.clear();
            }
            return;
        }

        // 2. `u`-mode Chaizi radical lookup (strictly 26-key Full Pinyin only; never hijack Shuangpin `sh-`/`zh-`!)
        if self.config.input_mode == InputMode::ChineseQwerty {
            if self.decoder.input().is_empty() && self.raw_buffer.is_empty() && ch.eq_ignore_ascii_case(&'u') {
                self.raw_buffer.push('u');
                self.refresh_chaizi_outputs();
                return;
            }
            if self.raw_buffer.starts_with('u') {
                if ch.is_ascii_alphabetic() && self.raw_buffer.len() < 96 {
                    self.raw_buffer.push(ch.to_ascii_lowercase());
                    self.refresh_chaizi_outputs();
                }
                return;
            }
        }

        // 3. Validate ASCII input for Chinese Pinyin modes (T9 / QWERTY / Shuangpin)
        let norm_ch = match self.config.input_mode {
            InputMode::ChineseT9 => {
                if ('1'..='9').contains(&ch) || ch == '\'' {
                    ch
                } else {
                    return;
                }
            }
            InputMode::ChineseQwerty => {
                if ch.is_ascii_alphabetic() || ch == '\'' {
                    ch.to_ascii_lowercase()
                } else {
                    return;
                }
            }
            InputMode::ChineseShuangpin => {
                if ch.is_ascii_alphabetic() || ch == ';' || ch == '\'' {
                    ch.to_ascii_lowercase()
                } else {
                    return;
                }
            }
            InputMode::EnglishQwerty => unreachable!(),
        };

        if self.full_input.is_empty() {
            let (bos, prev_w) = self.prefix_lm_state_and_prev();
            self.decoder
                .reset(decoder_mode_for(&self.config), bos, prev_w);
        }
        if self.full_input.len() >= 96 {
            return;
        }
        self.full_input.push(norm_ch);
        while self.full_alts.len() < self.full_input.len() {
            self.full_alts.push(alts);
        }
        let dicts = self.resources.active_dicts_for(self.config.opencc_mode);
        let mut dcfg = self.config.decode;
        dcfg.fuzzy = self.config.fuzzy;
        self.decoder
            .push_char_with_alts(norm_ch, alts, &dicts, &self.resources.lm, &self.user, &dcfg);
        if refresh {
            self.refresh_outputs();
        }
    }

    /// Backspace one key (or stroke digit, or trailing T9 lock, matching v0.1 `t9Backspace`).
    pub fn backspace(&mut self) -> bool {
        if !self.stroke_filter.is_empty() {
            self.stroke_filter.pop();
            self.refresh_current_outputs();
            return true;
        }
        if !self.raw_buffer.is_empty() {
            self.raw_buffer.pop();
            self.revision = self.revision.wrapping_add(1);
            if self.raw_buffer.is_empty() {
                self.candidates.clear();
                self.display_order.clear();
                self.preedit_spans.clear();
            } else if self.config.input_mode == InputMode::EnglishQwerty {
                self.refresh_english_outputs();
            } else {
                self.refresh_chaizi_outputs();
            }
            return true;
        }

        // Match v0.1 `t9Backspace()`: if a lock ends right at the tail of current input, unlock it first (keeping digits).
        let dec_len = self.decoder.input().len();
        if self.config.input_mode == InputMode::ChineseT9 && dec_len > 0 {
            if let Some(last_lk) = self.decoder.locks().last() {
                if last_lk.end as usize == dec_len {
                    return self.unlock_last_t9_syllable();
                }
            }
        }

        if dec_len > 0 {
            self.full_input.pop();
            self.full_alts.truncate(self.full_input.len());
            let dicts = self.resources.active_dicts_for(self.config.opencc_mode);
            let mut dcfg = self.config.decode;
            dcfg.fuzzy = self.config.fuzzy;
            let ok = self
                .decoder
                .pop_char(&dicts, &self.resources.lm, &self.user, &dcfg);
            self.revision = self.revision.wrapping_add(1);
            if self.decoder.input().is_empty() {
                if !self.committed_prefix.is_empty() {
                    // Revert last partial selection so user returns to editing its digits instead of getting stuck
                    self.committed_prefix.pop();
                    self.rebuild_decoder_from_frontier(Vec::new());
                    self.refresh_outputs();
                } else {
                    self.reset();
                }
            } else {
                self.refresh_outputs();
            }
            return ok;
        }

        if !self.committed_prefix.is_empty() {
            self.committed_prefix.pop();
            self.revision = self.revision.wrapping_add(1);
            self.rebuild_decoder_from_frontier(Vec::new());
            if self.decoder.input().is_empty() {
                self.reset();
            } else {
                self.refresh_outputs();
            }
            return true;
        }
        false
    }

    pub fn push_stroke_filter(&mut self, stroke_digit: u8) {
        if (b'1'..=b'5').contains(&stroke_digit) && self.stroke_filter.len() < 12 {
            self.stroke_filter.push(stroke_digit);
            self.refresh_current_outputs();
        }
    }

    pub fn clear_stroke_filter(&mut self) {
        if !self.stroke_filter.is_empty() {
            self.stroke_filter.clear();
            self.refresh_current_outputs();
        }
    }

    fn refresh_current_outputs(&mut self) {
        if !self.raw_buffer.is_empty() {
            if self.config.input_mode == InputMode::EnglishQwerty {
                self.refresh_english_outputs();
            } else {
                self.refresh_chaizi_outputs();
            }
        } else {
            self.refresh_outputs();
        }
    }

    pub fn lock_t9_syllable(&mut self, expected_rev: u64, begin: u16, end: u16, syl: SyllableId) -> bool {
        if expected_rev != 0 && expected_rev != self.revision {
            return false;
        }
        let dicts = self.resources.active_dicts_for(self.config.opencc_mode);
        let mut dcfg = self.config.decode;
        dcfg.fuzzy = self.config.fuzzy;
        let ok = self.decoder.add_lock(
            SyllableLock {
                begin,
                end,
                syllable: syl,
            },
            &dicts,
            &self.resources.lm,
            &self.user,
            &dcfg,
        );
        if ok {
            self.revision = self.revision.wrapping_add(1);
            self.refresh_outputs();
        }
        ok
    }

    pub fn unlock_last_t9_syllable(&mut self) -> bool {
        let dicts = self.resources.active_dicts_for(self.config.opencc_mode);
        let mut dcfg = self.config.decode;
        dcfg.fuzzy = self.config.fuzzy;
        let ok = self
            .decoder
            .pop_last_lock(&dicts, &self.resources.lm, &self.user, &dcfg);
        if ok {
            self.revision = self.revision.wrapping_add(1);
            self.refresh_outputs();
        }
        ok
    }

    /// Select candidate at index `idx`, committing if full input consumed or advancing partial prefix.
    pub fn select_candidate(&mut self, idx: usize, now_ms: i64) -> Option<String> {
        let item = self.display_candidate(idx)?.clone();

        // Predictions, English, Chaizi, CustomPhrase, MixedEnglish commit immediately
        match item.source {
            CandidateSource::Prediction
            | CandidateSource::EnglishWord
            | CandidateSource::Chaizi
            | CandidateSource::CustomPhrase
            | CandidateSource::MixedEnglish => {
                // Selecting another candidate confirms any prior un-deleted commit
                self.confirm_pending_learning();
                let committed = item.display.clone();
                let triggers_predict = matches!(
                    item.source,
                    CandidateSource::Prediction | CandidateSource::Chaizi | CandidateSource::CustomPhrase
                );
                if item.source == CandidateSource::Prediction
                    && self.config.enable_learning
                    && self.surrounding_learnable
                {
                    if let Some(prev) = self.surrounding_word.clone() {
                        if !prev.is_empty() && !item.raw_simplified.is_empty() {
                            self.pending_learning = Some(PendingLearning {
                                prev_word: Some(prev),
                                first_word: Some(item.raw_simplified.clone()),
                                learn_segs: Vec::new(),
                                coined_phrase: None,
                                now_ms,
                            });
                        }
                    }
                }
                if self.config.enable_learning || self.config.enable_prediction {
                    self.append_surrounding_text(&item.raw_simplified);
                    if triggers_predict {
                        // Refresh `surrounding_word` from trailing CJK while keeping accumulated `surrounding_text`
                        let combined = self.surrounding_text.clone();
                        self.set_surrounding_context(&combined);
                    } else {
                        self.surrounding_word = None;
                        self.surrounding_learnable = false;
                    }
                } else {
                    self.surrounding_text.clear();
                    self.surrounding_word = None;
                    self.surrounding_learnable = false;
                }
                self.reset();
                if self.config.enable_prediction {
                    if self.config.input_mode == InputMode::EnglishQwerty
                        && self.config.enable_english_completion
                        && matches!(item.source, CandidateSource::EnglishWord | CandidateSource::Prediction)
                    {
                        self.populate_english_predictions(&committed);
                    } else if triggers_predict {
                        self.populate_predictions();
                    }
                }
                self.pending_commit = Some(committed.clone());
                return Some(committed);
            }
            CandidateSource::Sentence | CandidateSource::PrefixWord => {}
        }

        let dec_input = self.decoder.input();
        let dec_bytes = dec_input.as_bytes();
        let is_t9 = self.config.input_mode == InputMode::ChineseT9;
        // Skip any separators (`'` or T9 `1`) immediately following the consumed span so `641` / `xi'` commits cleanly
        let mut consumed_end = (item.consume_end as usize).min(dec_bytes.len());
        while consumed_end < dec_bytes.len()
            && (dec_bytes[consumed_end] == b'\'' || (is_t9 && dec_bytes[consumed_end] == b'1'))
        {
            consumed_end += 1;
        }

        if consumed_end >= dec_bytes.len() {
            // Full commit!
            let mut full_raw = String::new();
            let mut full_syls: SmallVec<[SyllableId; 8]> = SmallVec::new();
            let mut learn_segs: Vec<(String, String, bool)> = Vec::new();
            let mut last_word = String::new();
            let had_prefix = !self.committed_prefix.is_empty();

            for (w, syls, _) in &self.committed_prefix {
                full_raw.push_str(w);
                full_syls.extend_from_slice(syls);
                let py = syls.iter().map(|s| s.to_pinyin_string()).collect::<Vec<_>>().join("'");
                learn_segs.push((w.clone(), py, false));
                last_word = w.clone();
            }

            if !item.segments.is_empty() {
                for seg in &item.segments {
                    full_raw.push_str(&seg.word);
                    full_syls.extend_from_slice(&seg.syllables);
                    let seg_py = seg
                        .syllables
                        .iter()
                        .map(|s| s.to_pinyin_string())
                        .collect::<Vec<_>>()
                        .join("'");
                    learn_segs.push((seg.word.clone(), seg_py, seg.is_user_word));
                    last_word = seg.word.clone();
                }
            } else {
                full_raw.push_str(&item.raw_simplified);
                full_syls.extend_from_slice(&item.syllables);
                let py = item
                    .syllables
                    .iter()
                    .map(|s| s.to_pinyin_string())
                    .collect::<Vec<_>>()
                    .join("'");
                learn_segs.push((item.raw_simplified.clone(), py, item.is_user_word));
                last_word = item.raw_simplified.clone();
            }

            let display = self.apply_opencc(&full_raw);
            // Confirm any prior un-deleted commit before staging this commit's deferred learning
            self.confirm_pending_learning();
            if self.config.enable_learning {
                let char_cnt = full_raw.chars().count();
                let coined_phrase = if had_prefix && (2..=8).contains(&char_cnt) && !full_syls.is_empty() {
                    let full_py = full_syls
                        .iter()
                        .map(|s| s.to_pinyin_string())
                        .collect::<Vec<_>>()
                        .join("'");
                    Some((full_py, full_raw.clone()))
                } else {
                    None
                };
                self.pending_learning = Some(PendingLearning {
                    prev_word: if self.surrounding_learnable {
                        self.surrounding_word.clone()
                    } else {
                        None
                    },
                    first_word: learn_segs.first().map(|(w, _, _)| w.clone()),
                    learn_segs,
                    coined_phrase,
                    now_ms,
                });
            }
            if self.config.enable_learning || self.config.enable_prediction {
                self.append_surrounding_text(&full_raw);
                // Prefer full committed phrase (<=4 chars) as surrounding context if known to LM/user,
                // falling back to the final segment so next-word prediction sees "你好" instead of just "好".
                let next_ctx = if (2..=4).contains(&full_raw.chars().count())
                    && (self.resources.lm.word_id(&full_raw).is_some()
                        || (self.config.enable_learning
                            && !self.user.predict_next_words(&full_raw, 1).is_empty()))
                {
                    full_raw.clone()
                } else {
                    last_word
                };
                // Keep transient surrounding word for static LM next-word prediction when prediction is enabled,
                // while marking `surrounding_learnable` strictly from `enable_learning`.
                self.surrounding_word = if next_ctx.is_empty() { None } else { Some(next_ctx) };
                self.surrounding_learnable = self.config.enable_learning;
            } else {
                self.surrounding_text.clear();
                self.surrounding_word = None;
                self.surrounding_learnable = false;
            }
            self.reset();
            if self.config.enable_prediction {
                self.populate_predictions();
            }
            self.pending_commit = Some(display.clone());
            Some(display)
        } else {
            // Partial selection: advance frontier, prune locks before consumed_end, shift surviving locks,
            // and re-decode the remaining slice from the updated LM state (matching v0.1 libime).
            let new_abs_end = self.frontier_offset() + consumed_end;
            let surviving_locks: Vec<SyllableLock> = self
                .decoder
                .locks()
                .iter()
                .filter(|lk| (lk.begin as usize) >= consumed_end)
                .map(|lk| SyllableLock {
                    begin: lk.begin - consumed_end as u16,
                    end: lk.end - consumed_end as u16,
                    syllable: lk.syllable,
                })
                .collect();
            self.committed_prefix
                .push((item.raw_simplified, item.syllables, new_abs_end));
            self.stroke_filter.clear();
            self.revision = self.revision.wrapping_add(1);
            self.rebuild_decoder_from_frontier(surviving_locks);
            self.refresh_outputs();
            None
        }
    }

    /// Forget a candidate (by index) using its underlying Simplified segments,
    /// removing personal words if applicable and rebuilding the decoder Arena immediately.
    pub fn forget_candidate(&mut self, idx: usize) -> bool {
        let Some(item) = self.display_candidate(idx).cloned() else {
            return false;
        };
        let mut changed = false;

        // Scrub matching words from any unconfirmed `pending_learning` so a subsequent forward action
        // cannot re-persist a word the user just explicitly forgot.
        if let Some(ref mut pl) = self.pending_learning {
            let matches_forgotten = |w: &str| -> bool {
                w == item.raw_simplified || item.segments.iter().any(|s| s.word == w)
            };
            if pl.first_word.as_deref().is_some_and(matches_forgotten) {
                pl.first_word = None;
                changed = true;
            }
            if pl.prev_word.as_deref().is_some_and(matches_forgotten) {
                pl.prev_word = None;
                changed = true;
            }
            if pl.coined_phrase.as_ref().is_some_and(|(_, w)| matches_forgotten(w)) {
                pl.coined_phrase = None;
                changed = true;
            }
            let before_len = pl.learn_segs.len();
            pl.learn_segs.retain(|(w, _, _)| !matches_forgotten(w));
            if pl.learn_segs.len() != before_len {
                changed = true;
            }
            if pl.learn_segs.is_empty()
                && pl.coined_phrase.is_none()
                && (pl.prev_word.is_none() || pl.first_word.is_none())
            {
                self.pending_learning = None;
            }
        }

        if !item.segments.is_empty() {
            for seg in &item.segments {
                let seg_py = seg
                    .syllables
                    .iter()
                    .map(|s| s.to_pinyin_string())
                    .collect::<Vec<_>>()
                    .join("'");
                if seg.is_user_word {
                    changed |= self.user.remove_user_word(&seg_py, &seg.word);
                }
                changed |= self.user.forget_history_word(&seg.word);
            }
        } else {
            let py = item
                .syllables
                .iter()
                .map(|s| s.to_pinyin_string())
                .collect::<Vec<_>>()
                .join("'");
            if item.is_user_word {
                changed |= self.user.remove_user_word(&py, &item.raw_simplified);
            }
            changed |= self.user.forget_history_word(&item.raw_simplified);
        }
        if changed {
            self.revision = self.revision.wrapping_add(1);
            if !self.decoder.input().is_empty() {
                let dicts = self.resources.active_dicts_for(self.config.opencc_mode);
                let mut dcfg = self.config.decode;
                dcfg.fuzzy = self.config.fuzzy;
                self.decoder.rebuild_all(&dicts, &self.resources.lm, &self.user, &dcfg);
                self.refresh_outputs();
            } else if self.is_composing() {
                self.refresh_current_outputs();
            } else if self.config.enable_prediction {
                self.populate_predictions();
            }
        }
        changed
    }

    pub fn commit_raw_input(&mut self) -> Option<String> {
        let raw = if !self.raw_buffer.is_empty() {
            self.raw_buffer.clone()
        } else if !self.committed_prefix.is_empty() || !self.decoder.input().is_empty() {
            let mut out = String::new();
            for (w, _, _) in &self.committed_prefix {
                out.push_str(&self.apply_opencc(w));
            }
            out.push_str(self.decoder.input());
            out
        } else {
            return None;
        };
        self.confirm_pending_learning();
        if self.config.enable_learning || self.config.enable_prediction {
            self.append_surrounding_text(&raw);
        } else {
            self.surrounding_text.clear();
        }
        self.surrounding_word = None;
        self.surrounding_learnable = false;
        self.reset();
        self.pending_commit = Some(raw.clone());
        Some(raw)
    }

    /// Convert arbitrary text (e.g., offline voice recognition output) using the active OpenCC mode.
    pub fn convert_opencc(&self, s: &str) -> String {
        self.apply_opencc(s)
    }

    fn apply_opencc(&self, s: &str) -> String {
        if self.config.opencc_mode == OpenCcMode::Off {
            return s.to_string();
        }
        if let Some(ref occ) = self.resources.opencc {
            occ.convert(s, self.config.opencc_mode)
        } else {
            s.to_string()
        }
    }

    fn refresh_chaizi_outputs(&mut self) {
        self.candidates.clear();
        self.display_order.clear();
        self.cached_tail_state = None;
        self.cached_tail_start = 0;
        self.t9_options.clear();
        self.preedit_spans = vec![PreeditSpan {
            text: self.raw_buffer.clone(),
            locked: false,
        }];
        let query = self.raw_buffer.strip_prefix('u').unwrap_or("");
        if query.is_empty() {
            return;
        }
        if let Some(ref cz) = self.resources.chaizi {
            for (word, code) in cz.lookup(query, 40) {
                let display = self.apply_opencc(word);
                if !self.stroke_filter.is_empty() {
                    let Some(ref st) = self.resources.stroke else { continue };
                    let mut chars = display.chars();
                    let matches = match (chars.next(), chars.next()) {
                        (Some(ch), None) => st.matches_prefix(ch, &self.stroke_filter),
                        _ => false,
                    };
                    if !matches {
                        continue;
                    }
                }
                self.candidates.push(CandidateItem {
                    display,
                    raw_simplified: word.to_string(),
                    comment: code.to_string(),
                    source: CandidateSource::Chaizi,
                    consume_end: self.raw_buffer.len() as u16,
                    syllables: SmallVec::new(),
                    is_user_word: false,
                    score_q1000: 0,
                    segments: Vec::new(),
                });
            }
        }
        self.rebuild_display_order();
    }

    fn refresh_english_outputs(&mut self) {
        self.candidates.clear();
        self.display_order.clear();
        self.cached_tail_state = None;
        self.cached_tail_start = 0;
        self.t9_options.clear();
        self.preedit_spans = vec![PreeditSpan {
            text: self.raw_buffer.clone(),
            locked: false,
        }];
        if !self.config.enable_english_completion || self.raw_buffer.is_empty() {
            return;
        }
        let mut seen = FxHashSet::default();
        let completions = self
            .resources
            .english
            .as_ref()
            .map(|en| en.complete_prefix(&self.raw_buffer, 24))
            .unwrap_or_default();
        let autocorrect_top = self
            .resources
            .english
            .as_ref()
            .and_then(|en| en.high_confidence_autocorrect(&self.raw_buffer));

        if let Some(top) = autocorrect_top {
            if seen.insert(top.clone()) {
                self.candidates.push(CandidateItem {
                    display: top.clone(),
                    raw_simplified: top,
                    comment: String::new(),
                    source: CandidateSource::EnglishWord,
                    consume_end: self.raw_buffer.len() as u16,
                    syllables: SmallVec::new(),
                    is_user_word: false,
                    score_q1000: 0,
                    segments: Vec::new(),
                });
            }
        }
        if seen.insert(self.raw_buffer.clone()) {
            self.candidates.push(CandidateItem {
                display: self.raw_buffer.clone(),
                raw_simplified: self.raw_buffer.clone(),
                comment: String::new(),
                source: CandidateSource::EnglishWord,
                consume_end: self.raw_buffer.len() as u16,
                syllables: SmallVec::new(),
                is_user_word: false,
                score_q1000: 0,
                segments: Vec::new(),
            });
        }
        for w in completions {
            if seen.insert(w.clone()) {
                self.candidates.push(CandidateItem {
                    display: w.clone(),
                    raw_simplified: w,
                    comment: String::new(),
                    source: CandidateSource::EnglishWord,
                    consume_end: self.raw_buffer.len() as u16,
                    syllables: SmallVec::new(),
                    is_user_word: false,
                    score_q1000: 0,
                    segments: Vec::new(),
                });
            }
        }
        self.rebuild_display_order();
    }

    fn populate_english_predictions(&mut self, prev_word: &str) {
        self.candidates.clear();
        self.display_order.clear();
        self.cached_tail_state = None;
        self.cached_tail_start = 0;
        let preds = nona_text::english::predict_next_english_word(prev_word, 6);
        for w in preds {
            self.candidates.push(CandidateItem {
                display: w.to_string(),
                raw_simplified: w.to_string(),
                comment: String::new(),
                source: CandidateSource::Prediction,
                consume_end: 0,
                syllables: SmallVec::new(),
                is_user_word: false,
                score_q1000: 0,
                segments: Vec::new(),
            });
        }
        self.rebuild_display_order();
    }

    fn populate_predictions(&mut self) {
        self.candidates.clear();
        self.display_order.clear();
        self.cached_tail_state = None;
        self.cached_tail_start = 0;
        let Some(prev) = self.surrounding_word.clone() else {
            return;
        };
        const MAX_PREDICTIONS: usize = 12;
        let mut seen: FxHashSet<String> = FxHashSet::default();
        let mut push_pred = |w: String, candidates: &mut Vec<CandidateItem>, occ: &Option<Arc<OpenCcTable>>, mode: OpenCcMode| {
            if candidates.len() >= MAX_PREDICTIONS {
                return;
            }
            if !is_predictable_word(&w) || !seen.insert(w.clone()) {
                return;
            }
            let display = if mode == OpenCcMode::Off {
                w.clone()
            } else if let Some(ref table) = occ {
                table.convert(&w, mode)
            } else {
                w.clone()
            };
            candidates.push(CandidateItem {
                display,
                raw_simplified: w,
                comment: String::new(),
                source: CandidateSource::Prediction,
                consume_end: 0,
                syllables: SmallVec::new(),
                is_user_word: false,
                score_q1000: 0,
                segments: Vec::new(),
            });
        };

        // Build suffix backoff sequence: [prev, last-2-chars, last-1-char] (deduplicated)
        let chars: Vec<char> = prev.chars().collect();
        let mut queries: Vec<String> = Vec::with_capacity(3);
        queries.push(prev.clone());
        if chars.len() > 2 {
            queries.push(chars[chars.len() - 2..].iter().collect());
        }
        if chars.len() > 1 {
            queries.push(chars[chars.len() - 1..].iter().collect());
        }

        let occ = self.resources.opencc.clone();
        let occ_mode = self.config.opencc_mode;

        for (qi, q) in queries.iter().enumerate() {
            if self.candidates.len() >= MAX_PREDICTIONS {
                break;
            }
            // Only apply suffix backoff when primary query produced fewer than 4 predictions
            if qi > 0 && self.candidates.len() >= 4 {
                break;
            }
            if self.config.enable_learning {
                let user_limit = if qi == 0 { 6 } else { 3 };
                for w in self.user.predict_next_words(q, user_limit) {
                    push_pred(w, &mut self.candidates, &occ, occ_mode);
                }
            }
            for w in self.resources.lm.predict_next(q, MAX_PREDICTIONS) {
                push_pred(w.to_string(), &mut self.candidates, &occ, occ_mode);
            }
        }
        self.rebuild_display_order();
    }

    fn rebuild_preedit_from_segments(&mut self, segments: &[DecodedSegment]) {
        self.preedit_spans.clear();
        for (w, _, _) in &self.committed_prefix {
            self.preedit_spans.push(PreeditSpan {
                text: self.apply_opencc(w),
                locked: true,
            });
        }
        let input = self.decoder.input();
        if input.is_empty() {
            return;
        }
        if segments.is_empty() {
            self.preedit_spans.push(PreeditSpan {
                text: input.to_string(),
                locked: false,
            });
            return;
        }
        let locks = self.decoder.locks();
        let bytes = input.as_bytes();
        let is_shuangpin = self.config.input_mode == InputMode::ChineseShuangpin;
        let is_qwerty = self.config.input_mode == InputMode::ChineseQwerty;
        let is_t9 = self.config.input_mode == InputMode::ChineseT9;
        let mut covered_end = 0usize;
        for seg in segments {
            let mut cur_byte = seg.start as usize;
            for (si, &syl) in seg.syllables.iter().enumerate() {
                while cur_byte < seg.end as usize
                    && (bytes[cur_byte] == b'\'' || (is_t9 && bytes[cur_byte] == b'1'))
                {
                    cur_byte += 1;
                }
                let raw_py = syl.to_pinyin_string();
                let consumed = seg
                    .syl_lens
                    .get(si)
                    .copied()
                    .map(|v| v as usize)
                    .unwrap_or(raw_py.len());
                let next_byte = (cur_byte + consumed).min(seg.end as usize);
                let display = if is_shuangpin {
                    if consumed == 1 {
                        let init = syl.initial().as_str();
                        if !init.is_empty() {
                            init.to_string()
                        } else if next_byte > cur_byte {
                            input[cur_byte..next_byte].to_string()
                        } else {
                            raw_py
                        }
                    } else {
                        raw_py
                    }
                } else if is_qwerty && next_byte > cur_byte {
                    let typed = &input[cur_byte..next_byte];
                    if self.decoder.has_spatial_alts_in(cur_byte, next_byte)
                        && !typed.eq_ignore_ascii_case(&raw_py)
                        && raw_py.len() == typed.len()
                    {
                        raw_py
                    } else {
                        typed.to_string()
                    }
                } else {
                    let clamp = raw_py.len().min(consumed);
                    raw_py[..clamp].to_string()
                };
                let is_locked = locks
                    .iter()
                    .any(|lk| lk.begin as usize == cur_byte && lk.end as usize == next_byte);
                if !display.is_empty() {
                    self.preedit_spans.push(PreeditSpan {
                        text: display,
                        locked: is_locked,
                    });
                }
                cur_byte = next_byte;
            }
            covered_end = covered_end.max(seg.end as usize);
        }
        if covered_end < input.len() {
            self.preedit_spans.push(PreeditSpan {
                text: input[covered_end..].to_string(),
                locked: false,
            });
        }
    }

    /// Extract a lock-free neural rescoring job for the current composing state if eligible.
    pub fn prepare_neural_rescore(&self, expected_rev: u64) -> Option<RescoreJob> {
        if expected_rev != 0 && self.revision != expected_rev {
            return None;
        }
        if self.neural_gate_reason() != "none" {
            return None;
        }
        let nnlm = self.resources.nnlm.clone()?;
        let indices = self.neural_sentence_indices();
        let texts = indices.iter().map(|&i| self.candidates[i].raw_simplified.clone()).collect();
        let context = self.neural_context();
        Some(RescoreJob {
            revision: self.revision,
            nnlm,
            context,
            indices,
            texts,
        })
    }

    /// Apply neural log10 probabilities to the candidate slots captured in `RescoreJob`,
    /// rejecting stale revisions cleanly so rapid typing is never overwritten by old results.
    /// Returns `true` only when candidate order actually changed.
    pub fn apply_neural_rescore(
        &mut self,
        revision: u64,
        indices: &[usize],
        nn_scores: &[f32],
    ) -> bool {
        if self.revision != revision || indices.len() < 2 || indices.len() != nn_scores.len() {
            return false;
        }
        if indices.iter().any(|&idx| idx >= self.candidates.len()) {
            return false;
        }
        let old_top_text = self.candidates[indices[0]].raw_simplified.clone();
        let mut scored: Vec<(f64, usize, CandidateItem)> = Vec::with_capacity(indices.len());
        for (&idx, &nn_lp) in indices.iter().zip(nn_scores.iter()) {
            let item = self.candidates[idx].clone();
            let char_count = item.raw_simplified.chars().count() as f64;
            let fused = item.score_q1000 as f64
                + self.config.neural_beta_q1000 * nn_lp as f64
                + self.config.neural_len_bonus_q1000 * char_count;
            scored.push((fused, idx, item));
        }
        scored.sort_by(|a, b| b.0.total_cmp(&a.0).then_with(|| a.1.cmp(&b.1)));
        let changed = indices
            .iter()
            .zip(scored.iter())
            .any(|(&slot_idx, &(_, orig_idx, _))| slot_idx != orig_idx);
        if !changed {
            return false;
        }
        for (&slot_idx, (_, _, item)) in indices.iter().zip(scored.into_iter()) {
            self.candidates[slot_idx] = item;
        }
        if indices[0] == 0 && self.candidates[0].raw_simplified != old_top_text {
            let segs = self.candidates[0].segments.clone();
            self.rebuild_preedit_from_segments(&segs);
        }
        self.rebuild_display_order();
        true
    }

    fn neural_context(&self) -> String {
        let mut context = String::new();
        if !self.surrounding_text.is_empty() {
            context.push_str(&self.surrounding_text);
        } else if let Some(ref sw) = self.surrounding_word {
            context.push_str(sw);
        }
        for (w, _, _) in &self.committed_prefix {
            context.push_str(w);
        }
        context
    }

    pub fn neural_batch_counts(&self) -> Option<(usize, usize, usize, usize)> {
        self.kv_tree.as_ref().map(|(_, tree)| tree.batch_counts())
    }

    fn neural_sentence_indices(&self) -> Vec<usize> {
        let end = self.candidates[0].consume_end;
        self.candidates
            .iter()
            .enumerate()
            .filter(|(_, c)| c.source == CandidateSource::Sentence && c.consume_end == end)
            .take(self.config.neural_topk.max(2))
            .map(|(i, _)| i)
            .collect()
    }

    pub fn prepare_neural_beam_rescore(&self, expected_rev: u64) -> Option<BeamRescoreJob> {
        if self.config.neural_beam_size == 0
            || (expected_rev != 0 && self.revision != expected_rev)
            || self.neural_gate_reason() != "none"
        {
            return None;
        }
        let nnlm = self.resources.nnlm.as_ref()?;
        if !nnlm.header().is_char_tokenizer() {
            return None;
        }
        let indices = self.neural_sentence_indices();
        Some(BeamRescoreJob {
            revision: self.revision,
            nnlm: nnlm.clone(),
            lm: self.resources.lm.clone(),
            opencc: self.resources.opencc.clone().filter(|_| self.config.opencc_mode != OpenCcMode::Off),
            lattice: self.decoder.beam_snapshot(&self.resources.lm, &self.user),
            context: self.neural_context(),
            config: self.config.clone(),
            first_pass: indices.iter().map(|&i| self.candidates[i].clone()).collect(),
            indices,
        })
    }

    pub fn apply_neural_beam_rescore(&mut self, result: BeamRescoreResult) -> bool {
        let BeamRescoreResult { revision, indices, items, displays } = result;
        if self.revision != revision
            || indices.iter().any(|&i| i >= self.candidates.len())
            || items.len() < indices.len()
        {
            return false;
        }
        let end = self.candidates[0].consume_end;
        let changed = !indices
            .iter()
            .map(|&i| &self.candidates[i].raw_simplified)
            .eq(items.iter().map(|c| &c.raw_simplified));
        let old_top = self.candidates[0].raw_simplified.clone();
        let old_score = self.candidates[0].score_q1000;
        // Fill only the selected slots, preserving interleaved prefixes.
        let mut items = items.into_iter();
        let insert = indices.last().copied().unwrap() + 1;
        for i in indices {
            self.candidates[i] = items.next().unwrap();
        }
        if changed {
            self.cached_tail_state = None;
            self.cached_tail_start = 0;
            self.candidates.splice(insert..insert, items);
            // Prefer the ranked copy even over an earlier interleaved prefix.
            let mut ranked = displays.len();
            self.candidates.retain(|c| {
                if ranked > 0 && c.source == CandidateSource::Sentence && c.consume_end == end {
                    ranked -= 1;
                    true
                } else {
                    !displays.contains(&c.display)
                }
            });
        }
        if self.candidates[0].raw_simplified != old_top || self.candidates[0].score_q1000 != old_score {
            let segs = self.candidates[0].segments.clone();
            self.rebuild_preedit_from_segments(&segs);
        }
        self.rebuild_display_order();
        changed
    }

    /// Synchronous neural rescore helper (used by CLI benchmark and tests).
    pub fn rescore_sync(&mut self) -> bool {
        if let Some(job) = self.prepare_neural_beam_rescore(0) {
            if !self.kv_tree.as_ref().is_some_and(|(model, _)| Arc::ptr_eq(model, &job.nnlm)) {
                self.kv_tree = Some((job.nnlm.clone(), Box::new(KvTreeSession::new(&job.nnlm))));
            }
            let result = job.execute(&mut self.kv_tree.as_mut().unwrap().1);
            return self.apply_neural_beam_rescore(result);
        }
        let Some(job) = self.prepare_neural_rescore(0) else {
            return false;
        };
        let refs: Vec<&str> = job.texts.iter().map(|s| s.as_str()).collect();
        let scores = job.nnlm.score_candidates_for_ranking(&job.context, &refs);
        self.apply_neural_rescore(job.revision, &job.indices, &scores)
    }

    fn refresh_outputs(&mut self) {
        self.preedit_spans.clear();
        self.t9_options.clear();

        let input = self.decoder.input().to_string();
        if input.is_empty() {
            self.candidates.clear();
            self.display_order.clear();
            self.cached_tail_state = None;
            self.cached_tail_start = 0;
            return;
        }
        let has_committed_prefix = !self.committed_prefix.is_empty();
        let use_opencc = self.config.opencc_mode != OpenCcMode::Off && self.resources.opencc.is_some();

        let nbest = self
            .decoder
            .nbest_sentences(&self.resources.lm, &self.user, self.config.decode.nbest);
        let mut seen: FxHashSet<String> = FxHashSet::default();
        let mut seen_display: FxHashSet<String> = FxHashSet::default();
        let mut head: Vec<CandidateItem> = Vec::with_capacity(nbest.len() + 16);

        // 1. Build preedit spans (committed prefix + locked syllables + best-path pinyin segments)
        if let Some(best) = nbest.first() {
            self.rebuild_preedit_from_segments(&best.segments);
        } else {
            self.rebuild_preedit_from_segments(&[]);
        }

        // 2. Custom phrases matching full input (only when no partial prefix has been committed)
        if !has_committed_prefix {
            let custom_hits = if self.config.input_mode == InputMode::ChineseT9 {
                self.user.lookup_custom_phrase_t9(&input)
            } else {
                self.user
                    .lookup_custom_phrase_qwerty(&input)
                    .into_iter()
                    .cloned()
                    .collect()
            };
            for cp in custom_hits {
                let display = self.apply_opencc(&cp.value);
                let ok = if use_opencc {
                    seen.insert(cp.value.clone()) && seen_display.insert(display.clone())
                } else {
                    seen.insert(cp.value.clone())
                };
                if ok {
                    head.push(CandidateItem {
                        display,
                        raw_simplified: cp.value,
                        comment: String::new(),
                        source: CandidateSource::CustomPhrase,
                        consume_end: input.len() as u16,
                        syllables: SmallVec::new(),
                        is_user_word: true,
                        score_q1000: 0,
                        segments: Vec::new(),
                    });
                }
            }
        }

        // 3. Full N-best sentence candidates with Mozc-style Multi-Channel Rewriter
        let mut sentence_items: Vec<CandidateItem> = Vec::with_capacity(nbest.len());
        for path in &nbest {
            if !path.sentence.is_empty() {
                let display = self.apply_opencc(&path.sentence);
                let ok = if use_opencc {
                    seen.insert(path.sentence.clone()) && seen_display.insert(display.clone())
                } else {
                    seen.insert(path.sentence.clone())
                };
                if ok {
                    let mut rem_syls = SmallVec::new();
                    for seg in &path.segments {
                        rem_syls.extend_from_slice(&seg.syllables);
                    }
                    let is_user = path.segments.len() == 1 && path.segments[0].is_user_word;
                    sentence_items.push(CandidateItem {
                        display,
                        raw_simplified: path.sentence.clone(),
                        comment: String::new(),
                        source: CandidateSource::Sentence,
                        consume_end: path.end_col,
                        syllables: rem_syls,
                        is_user_word: is_user,
                        score_q1000: path.score,
                        segments: path.segments.clone(),
                    });
                }
            }
        }
        let is_short_t9_unlocked = self.config.input_mode == InputMode::ChineseT9
            && !has_committed_prefix
            && self.decoder.locks().is_empty()
            && (2..=4).contains(&input.len());
        if is_short_t9_unlocked {
            for path in self.decoder.top_t9_pure_abbrevs(&self.resources.lm, &self.user, 4) {
                if !path.sentence.is_empty() {
                    let display = self.apply_opencc(&path.sentence);
                    let ok = if use_opencc {
                        seen.insert(path.sentence.clone()) && seen_display.insert(display.clone())
                    } else {
                        seen.insert(path.sentence.clone())
                    };
                    if ok {
                        let mut rem_syls = SmallVec::new();
                        for seg in &path.segments {
                            rem_syls.extend_from_slice(&seg.syllables);
                        }
                        let is_user = path.segments.len() == 1 && path.segments[0].is_user_word;
                        sentence_items.push(CandidateItem {
                            display,
                            raw_simplified: path.sentence,
                            comment: String::new(),
                            source: CandidateSource::Sentence,
                            consume_end: path.end_col,
                            syllables: rem_syls,
                            is_user_word: is_user,
                            score_q1000: path.score,
                            segments: path.segments,
                        });
                    }
                }
            }
        }
        rewrite_sentence_candidates(&mut sentence_items, is_short_t9_unlocked);
        let first = head.len();
        head.extend(sentence_items);
        if let Some(top) = head.get(first).filter(|c| self.long_sentence(c)) {
            let end = top.consume_end;
            let mut prefixes = Vec::new();
            for path in head[first..].iter().take(4) {
                for (word, consume_end, count) in self.boundaries(path, end) {
                    let display = self.apply_opencc(&word);
                    if seen.insert(word.clone()) && (!use_opencc || seen_display.insert(display.clone())) {
                        prefixes.push(CandidateItem {
                            display,
                            raw_simplified: word,
                            comment: String::new(),
                            source: CandidateSource::PrefixWord,
                            consume_end,
                            syllables: SmallVec::from_slice(&path.syllables[..count]),
                            is_user_word: path.segments[0].is_user_word && path.segments[0].end == consume_end,
                            score_q1000: path.score_q1000,
                            segments: Vec::new(),
                        });
                    }
                }
            }
            head.extend(prefixes);
        }

        // 4. Prefix words & ALL single characters from decoder start (0) without frame_size truncation.
        //    Split into long prefixes (`end_col > 6`, only a few lattice words) and short prefixes (`1..=min(n, 6)`,
        //    containing all uncapped single-syllable characters), reusing `self.candidates[cached_tail_start..]`
        //    in-place across keystrokes 7..=N and backspaces N..=7 with zero allocations or dict rescans!
        const SHORT_PREFIX_MAX: usize = 6;
        let dicts = self.resources.active_dicts_for(self.config.opencc_mode);

        // 4a. Long multi-char prefixes (`end_col = 7..=n`)
        if input.len() > SHORT_PREFIX_MAX {
            let long_prefixes = self.decoder.prefix_candidates_range(
                0,
                SHORT_PREFIX_MAX + 1,
                input.len(),
                &dicts,
                &self.resources.lm,
                &self.user,
                usize::MAX,
            );
            for (word, end_pos, p_score, syls, is_user) in long_prefixes {
                let display = self.apply_opencc(&word);
                let ok = if use_opencc {
                    seen.insert(word.clone()) && seen_display.insert(display.clone())
                } else {
                    seen.insert(word.clone())
                };
                if ok {
                    head.push(CandidateItem {
                        display,
                        raw_simplified: word,
                        comment: String::new(),
                        source: CandidateSource::PrefixWord,
                        consume_end: end_pos,
                        syllables: syls,
                        is_user_word: is_user,
                        score_q1000: p_score,
                        segments: Vec::new(),
                    });
                }
            }
        }

        // Compute exact per-column keys for `end_col = 1..=min(n, 6)`
        let mut dicts_sig = 0xcbf29ce484222325u64;
        for d in &dicts {
            dicts_sig ^= (d.header_crc32() as u64) | ((d.entry_count() as u64) << 32);
            dicts_sig = dicts_sig.wrapping_mul(0x100000001b3);
        }
        let short_end = input.len().min(SHORT_PREFIX_MAX);
        let prev_word_for_key: Option<SmallVec<[u8; 16]>> = self
            .committed_prefix
            .last()
            .map(|(w, _, _)| w.as_str())
            .or(self.surrounding_word.as_deref())
            .map(|s| SmallVec::from_slice(s.as_bytes()));
        let dec_locks = self.decoder.locks();
        let input_bytes = input.as_bytes();
        let dec_alts = self.decoder.key_alts();

        let mut col_keys: SmallVec<[ShortColKey; 6]> = SmallVec::with_capacity(short_end);
        let mut running_alts_sig = 0u64;
        for k in 1..=short_end {
            if let Some(&ka) = dec_alts.get(k - 1) {
                running_alts_sig = running_alts_sig.wrapping_mul(0x100000001b3) ^ ka.pack_u64();
            }
            let mut locks_sig = 0xcbf29ce484222325u64;
            for lk in dec_locks {
                if (lk.begin as usize) < k {
                    let packed = ((lk.begin as u64) << 32)
                        | ((lk.end as u64) << 16)
                        | (lk.syllable.0 as u64);
                    locks_sig ^= packed;
                    locks_sig = locks_sig.wrapping_mul(0x100000001b3);
                }
            }
            col_keys.push(ShortColKey {
                prefix: SmallVec::from_slice(&input_bytes[..k]),
                mode: self.config.input_mode,
                shuangpin: self.config.shuangpin_scheme,
                opencc: self.config.opencc_mode,
                fuzzy_bits: self.config.fuzzy.bits(),
                locks_sig,
                dicts_sig,
                user_rev: self.user.revision(),
                prev_word: prev_word_for_key.clone(),
                col_from0_sig: self.decoder.col_from0_sig(k),
                alts_sig: running_alts_sig,
            });
        }

        // Fast collision-tolerant in-place tail reuse: works across ALL lengths `1..=96` and even
        // when words in `head` (e.g. QWERTY full-pinyin word matching an earlier abbrev) shadow
        // entries in the `1..=6` tail, as long as the shadowed subset is unchanged!
        let mut can_reuse_tail = false;
        if self.stroke_filter.is_empty() && self.cached_tail_start <= self.candidates.len() {
            if let Some(ref prev_state) = self.cached_tail_state {
                if prev_state.short_max_end == short_end && prev_state.col_keys == col_keys {
                    let mut cur_ex_raw: Vec<&str> = Vec::new();
                    let mut cur_ex_disp: Vec<&str> = Vec::new();
                    for h in &head {
                        if self.cached_tail_raw.contains(&h.raw_simplified) {
                            cur_ex_raw.push(h.raw_simplified.as_str());
                        }
                        if use_opencc && self.cached_tail_disp.contains(&h.display) {
                            cur_ex_disp.push(h.display.as_str());
                        }
                    }
                    cur_ex_raw.sort_unstable();
                    cur_ex_raw.dedup();
                    if use_opencc {
                        cur_ex_disp.sort_unstable();
                        cur_ex_disp.dedup();
                    }
                    let raw_same = cur_ex_raw.len() == prev_state.excluded_raw.len()
                        && cur_ex_raw
                            .iter()
                            .zip(prev_state.excluded_raw.iter())
                            .all(|(a, b)| *a == b.as_str());
                    let disp_same = !use_opencc
                        || (cur_ex_disp.len() == prev_state.excluded_disp.len()
                            && cur_ex_disp
                                .iter()
                                .zip(prev_state.excluded_disp.iter())
                                .all(|(a, b)| *a == b.as_str()));
                    can_reuse_tail = raw_same && disp_same;
                }
            }
        }

        if can_reuse_tail {
            let new_head_len = head.len();
            self.candidates.splice(0..self.cached_tail_start, head);
            self.cached_tail_start = new_head_len;
        } else {
            // Populate only missing `end_col` buckets in `short_col_cache[0..short_end]`
            for k in 1..=short_end {
                let key_k = &col_keys[k - 1];
                let hit = self.short_col_cache[k - 1]
                    .as_ref()
                    .map(|(ck, _)| ck == key_k)
                    .unwrap_or(false);
                if !hit {
                    let raw_items = self.decoder.prefix_candidates_range(
                        0,
                        k,
                        k,
                        &dicts,
                        &self.resources.lm,
                        &self.user,
                        usize::MAX,
                    );
                    let mut bucket = Vec::with_capacity(raw_items.len());
                    for (word, end_pos, p_score, syls, is_user) in raw_items {
                        let display = if use_opencc {
                            self.apply_opencc(&word)
                        } else {
                            word.clone()
                        };
                        bucket.push(CandidateItem {
                            display,
                            raw_simplified: word,
                            comment: String::new(),
                            source: CandidateSource::PrefixWord,
                            consume_end: end_pos,
                            syllables: syls,
                            is_user_word: is_user,
                            score_q1000: p_score,
                            segments: Vec::new(),
                        });
                    }
                    self.short_col_cache[k - 1] = Some((key_k.clone(), bucket));
                }
            }

            let tail_start = head.len();
            let track_cache = self.stroke_filter.is_empty();
            if track_cache {
                self.cached_tail_raw.clear();
                self.cached_tail_disp.clear();
            }
            let mut ex_raw: Vec<String> = Vec::new();
            let mut ex_disp: Vec<String> = Vec::new();
            let mut seen_short_raw: FxHashSet<&str> = FxHashSet::default();
            let mut seen_short_disp: FxHashSet<&str> = FxHashSet::default();
            let mut head_raw_set: FxHashSet<&str> = FxHashSet::default();
            let mut head_disp_set: FxHashSet<&str> = FxHashSet::default();
            for h in &head {
                head_raw_set.insert(h.raw_simplified.as_str());
                if use_opencc {
                    head_disp_set.insert(h.display.as_str());
                }
            }

            // Assemble descending `end_col = short_end..=1` from per-column cache
            let mut tail_items: Vec<CandidateItem> = Vec::new();
            for k in (1..=short_end).rev() {
                if let Some((_, ref bucket)) = self.short_col_cache[k - 1] {
                    for item in bucket {
                        let first_in_short = if use_opencc {
                            seen_short_raw.insert(item.raw_simplified.as_str())
                                && seen_short_disp.insert(item.display.as_str())
                        } else {
                            seen_short_raw.insert(item.raw_simplified.as_str())
                        };
                        if !first_in_short {
                            continue;
                        }
                        if track_cache {
                            self.cached_tail_raw.insert(item.raw_simplified.clone());
                            if use_opencc {
                                self.cached_tail_disp.insert(item.display.clone());
                            }
                        }
                        let shadowed_raw = head_raw_set.contains(item.raw_simplified.as_str());
                        let shadowed_disp =
                            use_opencc && head_disp_set.contains(item.display.as_str());
                        if shadowed_raw || shadowed_disp {
                            if track_cache {
                                if shadowed_raw {
                                    ex_raw.push(item.raw_simplified.clone());
                                }
                                if shadowed_disp {
                                    ex_disp.push(item.display.clone());
                                }
                            }
                            continue;
                        }
                        tail_items.push(item.clone());
                    }
                }
            }

            // Re-sync `seen` only if T9 or 26-key mixed English runs next
            if matches!(self.config.input_mode, InputMode::ChineseT9 | InputMode::ChineseQwerty)
                && self.config.enable_t9_mixed_english
                && !has_committed_prefix
            {
                if !track_cache {
                    for item in &tail_items {
                        seen.insert(item.raw_simplified.clone());
                    }
                }
            }

            head.extend(tail_items);
            self.candidates = head;
            if track_cache {
                ex_raw.sort_unstable();
                ex_raw.dedup();
                if use_opencc {
                    ex_disp.sort_unstable();
                    ex_disp.dedup();
                }
                self.cached_tail_state = Some(ShortTailState {
                    short_max_end: short_end,
                    col_keys,
                    excluded_raw: ex_raw,
                    excluded_disp: ex_disp,
                });
                self.cached_tail_start = tail_start;
            } else {
                self.cached_tail_state = None;
                self.cached_tail_start = 0;
            }
        }

        // 5. Chinese-English mixed candidates:
        //    - T9: non-preemptive curated T9 mixed lexicon after top-4 Chinese candidates
        //    - 26-key QWERTY: if input has no contiguous full-pinyin decode (e.g. `wifi`/`python`/`ok`),
        //      promote English hits to rank 0; if input is valid Chinese pinyin (`ai`/`he`/`can`),
        //      insert exact English matches non-preemptively after top-4 Chinese candidates.
        if self.config.input_mode == InputMode::ChineseT9
            && self.config.enable_t9_mixed_english
            && !has_committed_prefix
        {
            if let Some(ref en) = self.resources.english {
                let mixed = en.lookup_t9_mixed(&input, 3);
                if !mixed.is_empty() {
                    let insert_pos = self.candidates.len().min(4);
                    let mut inserted = 0usize;
                    for w in mixed {
                        let dup = seen.contains(w)
                            || (self.cached_tail_state.is_some() && self.cached_tail_raw.contains(w));
                        if !dup && seen.insert(w.to_string()) {
                            let target = (insert_pos + inserted).min(self.candidates.len());
                            self.candidates.insert(
                                target,
                                CandidateItem {
                                    display: w.to_string(),
                                    raw_simplified: w.to_string(),
                                    comment: String::new(),
                                    source: CandidateSource::MixedEnglish,
                                    consume_end: input.len() as u16,
                                    syllables: SmallVec::new(),
                                    is_user_word: false,
                                    score_q1000: 0,
                                    segments: Vec::new(),
                                },
                            );
                            inserted += 1;
                        }
                    }
                    if inserted > 0 && self.cached_tail_state.is_some() {
                        if insert_pos <= self.cached_tail_start {
                            self.cached_tail_start += inserted;
                        } else {
                            self.cached_tail_state = None;
                            self.cached_tail_start = 0;
                        }
                    }
                }
            }
        } else if self.config.input_mode == InputMode::ChineseQwerty
            && self.config.enable_t9_mixed_english
            && !has_committed_prefix
            && input.len() >= 2
            && input.bytes().all(|b| b.is_ascii_alphabetic())
        {
            if let Some(ref en) = self.resources.english {
                // Only promote mixed English to Rank #0 when Chinese decoding does not form a strong
                // full-span match (e.g. `wifi`, `python`, `github`, `ok`). Keep full-pinyin (`ai`, `he`)
                // and real whole-phrase abbreviations (`wom` -> `我们`, `my` -> `没有`, `key` -> `可以`)
                // at Rank #0 while placing exact English words non-preemptively at slot 4.
                let strong_chinese = nbest.first().map(|p| {
                    if (p.end_col as usize) != input.len() || p.segments.is_empty() {
                        return false;
                    }
                    let mut expected_pos = 0u16;
                    let mut all_full = true;
                    let mut all_abbrev_in_phrases = true;
                    for seg in &p.segments {
                        if seg.start != expected_pos || seg.syllables.is_empty() {
                            return false;
                        }
                        let seg_has_abbrev = seg.syllables.iter().any(|s| s.is_abbrev());
                        if seg_has_abbrev {
                            all_full = false;
                            if seg.word.chars().count() < 2 {
                                all_abbrev_in_phrases = false;
                            }
                        }
                        expected_pos = seg.end;
                    }
                    expected_pos as usize == input.len()
                        && (all_full || p.segments.len() == 1 || all_abbrev_in_phrases)
                }).unwrap_or(false);

                let raw_mixed = en.lookup_qwerty_mixed(&input, 3);
                let filtered: Vec<String> = if strong_chinese {
                    raw_mixed
                        .into_iter()
                        .filter(|w| w.eq_ignore_ascii_case(&input))
                        .collect()
                } else {
                    raw_mixed
                };
                if !filtered.is_empty() {
                    let insert_pos = if strong_chinese {
                        self.candidates.len().min(4)
                    } else {
                        0
                    };
                    let mut inserted = 0usize;
                    for w in filtered {
                        let dup = seen.contains(w.as_str())
                            || (self.cached_tail_state.is_some()
                                && self.cached_tail_raw.contains(w.as_str()));
                        if !dup && seen.insert(w.clone()) {
                            let target = (insert_pos + inserted).min(self.candidates.len());
                            self.candidates.insert(
                                target,
                                CandidateItem {
                                    display: w.clone(),
                                    raw_simplified: w,
                                    comment: String::new(),
                                    source: CandidateSource::MixedEnglish,
                                    consume_end: input.len() as u16,
                                    syllables: SmallVec::new(),
                                    is_user_word: false,
                                    score_q1000: 0,
                                    segments: Vec::new(),
                                },
                            );
                            inserted += 1;
                        }
                    }
                    if inserted > 0 && self.cached_tail_state.is_some() {
                        if insert_pos <= self.cached_tail_start {
                            self.cached_tail_start += inserted;
                        } else {
                            self.cached_tail_state = None;
                            self.cached_tail_start = 0;
                        }
                    }
                }
            }
        }

        // 6. Apply active stroke filter to candidate first character
        if !self.stroke_filter.is_empty() {
            self.cached_tail_state = None;
            self.cached_tail_start = 0;
            if let Some(ref stroke_tbl) = self.resources.stroke {
                let filt = &self.stroke_filter;
                self.candidates.retain(|c| {
                    c.display
                        .chars()
                        .next()
                        .map(|ch| stroke_tbl.matches_prefix(ch, filt))
                        .unwrap_or(false)
                });
            }
        }

        // 7. Left-panel T9 syllable options starting at first unlocked frontier (skipping separators)
        if self.config.input_mode == InputMode::ChineseT9 {
            let bytes = input.as_bytes();
            let mut lock_frontier = self
                .decoder
                .locks()
                .last()
                .map(|lk| lk.end as usize)
                .unwrap_or(0);
            while lock_frontier < bytes.len()
                && (bytes[lock_frontier] == b'\'' || bytes[lock_frontier] == b'1')
            {
                lock_frontier += 1;
            }
            // Prioritize syllables used at `lock_frontier` by top decoded candidates (matching v0.1 libime)
            let mut priority_syls: Vec<(u16, u16, SyllableId)> = Vec::new();
            for path in &nbest {
                for seg in &path.segments {
                    if (seg.end as usize) <= lock_frontier {
                        continue;
                    }
                    let mut cur = seg.start as usize;
                    for (si, &syl) in seg.syllables.iter().enumerate() {
                        while cur < seg.end as usize
                            && (bytes[cur] == b'\'' || bytes[cur] == b'1')
                        {
                            cur += 1;
                        }
                        let consumed = seg
                            .syl_lens
                            .get(si)
                            .copied()
                            .map(|v| v as usize)
                            .unwrap_or_else(|| syl.to_pinyin_string().len());
                        let next = (cur + consumed).min(seg.end as usize);
                        if cur == lock_frontier && next > cur {
                            priority_syls.push((cur as u16, next as u16, syl));
                            break;
                        }
                        cur = next;
                        if cur > lock_frontier {
                            break;
                        }
                    }
                    if (seg.start as usize) >= lock_frontier {
                        break;
                    }
                }
            }
            for (begin, end, syl, label) in self.decoder.t9_options_at(lock_frontier, &priority_syls) {
                self.t9_options.push(T9SideOption {
                    begin,
                    end,
                    syllable: syl,
                    label,
                });
            }
        }
        self.rebuild_display_order();
    }
}

fn is_whole_pure_abbrev(c: &CandidateItem) -> bool {
    matches!(c.segments.as_slice(), [seg] if seg.syl_lens.len() >= 2
        && seg.syl_lens.iter().all(|&l| l == 1))
}

/// Multi-channel candidate rewriter applied to N-best full-span sentence hypotheses:
/// 1. On full sentences (`!is_short_t9_unlocked`), keeps exact N-best order untouched (preserves Sent@1 & Sent@5);
/// 2. On short unlocked T9 queries (2-4 digits):
///    (a) Preserves `#1` unchanged;
///    (b) Caps repeated leading-character variants (`你要/你在/你想/你也/你有`, `持续/持有/吃完/吃药`)
///        to at most 2 inside Top-5 so diverse words enter Top-5;
///    (c) Guarantees up to 2 top whole-word pure-initial abbreviations (`不好意思`, `没关系`, `对不起`,
///        `什么时候`, `中国人`, `你好`, `现在`) within slots #2..#4 when `#1` is not already one.
fn rewrite_sentence_candidates(items: &mut Vec<CandidateItem>, is_short_t9_unlocked: bool) {
    if !is_short_t9_unlocked || items.len() <= 2 {
        return;
    }
    // Pass 1: Leading-character diversity inside Top-5 on short T9 queries (never demote #1)
    let mut top: Vec<CandidateItem> = Vec::with_capacity(5);
    let mut deferred: Vec<CandidateItem> = Vec::with_capacity(items.len());
    let mut lead_counts: rustc_hash::FxHashMap<char, usize> = rustc_hash::FxHashMap::default();
    let drained: Vec<CandidateItem> = std::mem::take(items);
    for (idx, item) in drained.into_iter().enumerate() {
        let lead = item.raw_simplified.chars().next();
        if idx == 0 {
            if let Some(ch) = lead {
                *lead_counts.entry(ch).or_insert(0) += 1;
            }
            top.push(item);
            continue;
        }
        if top.len() < 5 {
            if let Some(ch) = lead {
                let cnt = lead_counts.get(&ch).copied().unwrap_or(0);
                if cnt >= 2 && !is_whole_pure_abbrev(&item) {
                    deferred.push(item);
                    continue;
                }
                *lead_counts.entry(ch).or_insert(0) += 1;
            }
            top.push(item);
        } else {
            deferred.push(item);
        }
    }
    top.extend(deferred);

    // Pass 2: Short unlocked T9 whole-word pure-abbrev slot guarantee (slots #2..#4)
    if top.len() > 2 && !is_whole_pure_abbrev(&top[0]) {
        let mut promoted = 0usize;
        let mut insert_at = 2usize.min(top.len());
        let mut i = 1usize;
        while i < top.len() && promoted < 2 {
            if is_whole_pure_abbrev(&top[i]) {
                if i >= insert_at {
                    let cand = top.remove(i);
                    top.insert(insert_at, cand);
                    insert_at += 1;
                } else {
                    insert_at = insert_at.max(i + 1);
                }
                promoted += 1;
            }
            i += 1;
        }
    }

    *items = top;
}

// Lower bound allowing all fuzzy contractions, including zh/ch/sh and nasal finals.
fn min_t9_full_digits(s: nona_pinyin::SyllableId) -> usize {
    use nona_pinyin::{Final, Initial};
    if s.is_abbrev() {
        return usize::MAX / 8;
    }
    if s.initial() == Initial::Zero {
        return s.pinyin_len().min(2);
    }
    let mut len = s.pinyin_len();
    if matches!(s.initial(), Initial::ZH | Initial::CH | Initial::SH) {
        len = len.saturating_sub(1);
    }
    if matches!(
        s.fin(),
        Final::ANG | Final::ENG | Final::ING | Final::IANG | Final::UANG | Final::OU
    ) {
        len = len.saturating_sub(1);
    }
    len.max(2)
}

fn decoder_mode_for(cfg: &EngineConfig) -> DecoderMode {
    match cfg.input_mode {
        InputMode::ChineseT9 => DecoderMode::T9,
        InputMode::ChineseQwerty => DecoderMode::Qwerty,
        InputMode::ChineseShuangpin => DecoderMode::Shuangpin(cfg.shuangpin_scheme),
        InputMode::EnglishQwerty => DecoderMode::Qwerty,
    }
}

#[inline]
fn is_cjk(c: char) -> bool {
    matches!(
        c as u32,
        0x4E00..=0x9FFF | 0x3400..=0x4DBF | 0x20000..=0x2A6DF
    )
}

#[inline]
fn is_predictable_word(s: &str) -> bool {
    !s.is_empty()
        && s != "<s>"
        && s != "</s>"
        && s != "<unk>"
        && s.chars().any(|c| is_cjk(c) || c.is_ascii_alphanumeric())
}

#[cfg(test)]
mod tests {
    use super::*;
    use nona_dict::{compile_entries_to_bytes, DictEntryInput};
    use nona_lm::{compile_arpa_to_bytes, ArpaCompileOptions};
    use nona_pinyin::syllable::encode_pinyin_sequence;

    #[test]
    fn reference_partition_on_homophones() {
        let mut resources = make_mini_resources();
        let entries = [
            ("乐色", "le'se"),
            ("垃圾", "le'se"),
            ("乐", "le"),
            ("色", "se"),
        ]
        .map(|(word, py)| DictEntryInput {
            word: word.into(),
            syllables: encode_pinyin_sequence(py).unwrap(),
            log10_prob: 0.0,
        });
        resources.base_dict =
            Arc::new(NdictView::from_bytes(compile_entries_to_bytes(&entries).unwrap()).unwrap());
        let mut s = NonaSession::new(
            resources,
            UserStore::new_in_memory(),
            EngineConfig {
                input_mode: InputMode::ChineseQwerty,
                ..Default::default()
            },
        );
        let lex = s.reference_lexicon(["乐色", "垃圾", "乐乐", "A"].into_iter());
        let mut counts = std::collections::BTreeMap::new();
        for (beam_size, nbest, input, target, expected) in [
            (24, 16, "lese", "垃圾", "hit"),
            (24, 16, "lese", "乐色", "E_ranking_in_top8"),
            (24, 1, "lese", "乐色", "E_extraction"),
            (1, 1, "lese", "乐色", "E_beam"),
            (24, 16, "l", "乐色", "E_alignment"),
            (24, 16, "lese", "乐乐", "E_proposal"),
            (24, 16, "lese", "A", "E_alignment"),
        ] {
            s.set_decode_config(DecodeConfig {
                beam_size,
                nbest,
                ..Default::default()
            });
            for ch in input.chars() {
                s.push_char(ch);
            }
            let d = s.diagnose_reference(target, "le'se", &lex, s.neural_gate_reason());
            assert_eq!(d.stage, expected, "{d:?}");
            if expected == "E_beam" {
                assert_eq!(d.first_loss_col, Some(3));
            }
            *counts.entry(d.stage).or_insert(0usize) += 1;
        }
        // Force a ninth slot independently of the mini LM's vocabulary size.
        let mut extra = s.internal_sentence_candidates()[0].clone();
        extra.display = "异".into();
        extra.raw_simplified = "异".into();
        s.candidates = vec![extra; 8];
        let mut ninth = s.candidates[0].clone();
        ninth.display = "乐色".into();
        ninth.raw_simplified = "乐色".into();
        s.candidates.push(ninth);
        s.rebuild_display_order();
        let d = s.diagnose_reference("乐色", "le'se", &lex, s.neural_gate_reason());
        assert_eq!(d.stage, "E_ranking_9_to_nbest");
        assert_eq!(d.rank, Some(9));
        *counts.entry(d.stage).or_insert(0) += 1;
        assert_eq!(counts.len(), 7);
        assert_eq!(counts.values().sum::<usize>(), 8);
    }

    #[test]
    fn long_t9_initials_match_spelling_but_not_graph() {
        let mut s = NonaSession::new(
            make_mini_resources(),
            UserStore::new_in_memory(),
            EngineConfig {
                input_mode: InputMode::ChineseT9,
                ..Default::default()
            },
        );
        let target = "巴巴巴巴巴巴巴";
        let lex = s.reference_lexicon([target].into_iter());
        for ch in "2222222".chars() {
            s.push_char(ch);
        }
        let d = s.diagnose_reference(target, "ba'ba'ba'ba'ba'ba'ba", &lex, s.neural_gate_reason());
        assert_eq!(d.stage, "E_graph", "{d:?}");
    }

    fn make_mini_resources() -> EngineResources {
        mini_resources_with_eos(true)
    }

    fn mini_resources_with_eos(with_eos: bool) -> EngineResources {
        let base_entries = vec![
            DictEntryInput {
                word: "乐".into(),
                syllables: encode_pinyin_sequence("le").unwrap(),
                log10_prob: 0.0,
            },
            DictEntryInput {
                word: "色".into(),
                syllables: encode_pinyin_sequence("se").unwrap(),
                log10_prob: 0.0,
            },
            DictEntryInput {
                word: "巴".into(),
                syllables: encode_pinyin_sequence("ba").unwrap(),
                log10_prob: 0.0,
            },
            DictEntryInput {
                word: "达".into(),
                syllables: encode_pinyin_sequence("da").unwrap(),
                log10_prob: 0.0,
            },
            DictEntryInput {
                word: "通".into(),
                syllables: encode_pinyin_sequence("tong").unwrap(),
                log10_prob: 0.0,
            },
            DictEntryInput {
                word: "乐色".into(),
                syllables: encode_pinyin_sequence("le'se").unwrap(),
                log10_prob: 0.0,
            },
            DictEntryInput {
                word: "软体".into(),
                syllables: encode_pinyin_sequence("ruan'ti").unwrap(),
                log10_prob: 0.0,
            },
            DictEntryInput {
                word: "软件".into(),
                syllables: encode_pinyin_sequence("ruan'jian").unwrap(),
                log10_prob: 0.0,
            },
            DictEntryInput {
                word: "巴达通".into(),
                syllables: encode_pinyin_sequence("ba'da'tong").unwrap(),
                log10_prob: 0.0,
            },
        ];
        let tw_entries = vec![
            DictEntryInput {
                word: "垃圾".into(),
                syllables: encode_pinyin_sequence("le'se").unwrap(),
                log10_prob: 2.8,
            },
            DictEntryInput {
                word: "软体".into(),
                syllables: encode_pinyin_sequence("ruan'ti").unwrap(),
                log10_prob: 2.4,
            },
        ];
        let hk_entries = vec![DictEntryInput {
            word: "八达通".into(),
            syllables: encode_pinyin_sequence("ba'da'tong").unwrap(),
            log10_prob: 2.8,
        }];
        let base_dict = Arc::new(NdictView::from_bytes(compile_entries_to_bytes(&base_entries).unwrap()).unwrap());
        let tw_dict = Some(Arc::new(NdictView::from_bytes(compile_entries_to_bytes(&tw_entries).unwrap()).unwrap()));
        let hk_dict = Some(Arc::new(NdictView::from_bytes(compile_entries_to_bytes(&hk_entries).unwrap()).unwrap()));

        let arpa = "\
\\data\\
ngram 1=7
ngram 2=0
ngram 3=0

\\1-grams:
-6.0\t<unk>\t0
-1.0\t<s>\t0
-1.5\t</s>\t0
-4.0\t乐色\t0
-3.0\t垃圾\t0
-5.5\t软体\t0
-4.5\t巴达通\t0

\\end\\
";
        static TMP_SEQ: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
        let seq = TMP_SEQ.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        let tmp = std::env::temp_dir().join(format!(
            "nona_engine_regional_test_{}_{}.arpa",
            std::process::id(),
            seq
        ));
        let arpa = if with_eos {
            arpa.to_owned()
        } else {
            arpa.replace("</s>", "未使用")
        };
        std::fs::write(&tmp, arpa).unwrap();
        let lm_bytes = compile_arpa_to_bytes(&tmp, &ArpaCompileOptions::default()).unwrap();
        let _ = std::fs::remove_file(&tmp);
        let lm = Arc::new(NlmView::from_bytes(lm_bytes).unwrap());

        EngineResources {
            base_dict,
            tw_dict,
            hk_dict,
            extra_dicts: Vec::new(),
            lm,
            nnlm: None,
            opencc: None,
            chaizi: None,
            stroke: None,
            english: None,
        }
    }

    fn fuzzy_t9_session() -> NonaSession {
        let mut resources = make_mini_resources();
        let entries = [
            ("饱读诗书", "bao'du'shi'shu"), ("饱读", "bao'du"),
            ("测试", "ce'shi"), ("车市", "che'shi"), ("测", "ce"),
            ("输入", "shu'ru"), ("延迟", "yan'chi"),
            ("时", "shi"), ("输", "shu"), ("入", "ru"),
            ("延", "yan"), ("迟", "chi"),
        ].map(|(word, py)| DictEntryInput {
            word: word.into(),
            syllables: encode_pinyin_sequence(py).unwrap(),
            log10_prob: 0.0,
        });
        resources.base_dict =
            Arc::new(NdictView::from_bytes(compile_entries_to_bytes(&entries).unwrap()).unwrap());
        NonaSession::new(resources, UserStore::new_in_memory(), EngineConfig {
            fuzzy: FuzzyFlags::C_CH | FuzzyFlags::S_SH | FuzzyFlags::Z_ZH,
            ..Default::default()
        })
    }

    #[test]
    fn fuzzy_t9_abbrev_boundary_matches_fresh_and_backspace() {
        let mut s = fuzzy_t9_session();
        let snapshot = |s: &NonaSession| {
            let cols = (1..=s.decoder.input().len())
                .map(|k| s.decoder.col_from0_sig(k)).collect::<Vec<_>>();
            (cols, format!("{:?}", s.candidates), s.display_order.clone())
        };
        let mut forward = Vec::new();
        for ch in "2374474878926244".chars() {
            s.push_char(ch);
            let mut fresh = NonaSession::new(s.resources.clone(), UserStore::new_in_memory(), s.config.clone());
            fresh.full_input = s.full_input.clone();
            fresh.rebuild_decoder_from_frontier(Vec::new());
            fresh.refresh_outputs();
            let state = snapshot(&s);
            assert_eq!(state, snapshot(&fresh), "{}", s.full_input);
            if s.full_input.len() >= 7 {
                assert!(!s.candidates.iter().any(|c| c.display.starts_with("饱读")));
            }
            forward.push(state);
        }
        assert!(s.candidates.iter().any(|c| c.display == "测试输入延迟"));
        for expected in forward.iter().rev().skip(1) {
            assert!(s.backspace());
            assert_eq!(&snapshot(&s), expected, "{}", s.full_input);
        }
    }

    #[test]
    fn incomplete_final_syllable_keeps_a_valid_cut() {
        let mut s = fuzzy_t9_session();
        s.push_query("237449466");
        assert!(s.decoder.graph().edges_starting_at[5].iter()
            .any(|edge| edge.is_tail_only && edge.end == 9));
        assert!(s.decoder.full_reachable_to_end()[5]);
    }

    #[test]
    fn long_t9_bands_prefer_parseable_suffixes() {
        let mut s = fuzzy_t9_session();
        s.push_query("2374474878926244");
        let mut top = s.candidates[0].clone();
        top.segments.clear();
        top.source = CandidateSource::Sentence;
        top.display = "测试输入延迟".into();
        s.candidates = vec![top.clone(), top.clone()];
        for (word, end) in [("测试器", 7), ("测", 2), ("测试输入", 10), ("测试期", 7),
                            ("车市", 5), ("策骑", 4), ("测试输", 8), ("车屁股", 5)] {
            let mut c = top.clone();
            c.source = CandidateSource::PrefixWord;
            c.display = word.into();
            c.consume_end = end;
            c.syllables.clear();
            if word == "车屁股" {
                c.syllables = encode_pinyin_sequence("che'pi'gu").unwrap().into();
            }
            s.candidates.push(c);
        }
        s.rebuild_display_order();
        assert_eq!(s.display_order(), &[0, 6, 8, 4, 3, 2, 5, 7, 9, 1]);
    }

    #[test]
    fn eight_chars_show_short_choices_before_secondary_sentences() {
        let mut s = beam_session(true);
        let display = |s: &NonaSession| {
            s.display_candidates().map(|c| c.display.clone()).collect::<Vec<_>>()
        };
        for ch in "leseleseleseles".chars() {
            s.push_char(ch);
        }
        let before = display(&s);
        s.push_char('e');
        let top = s.candidates[0].clone();
        assert_eq!(top.display.chars().count(), 8);
        s.candidates.retain(|c| c.source == CandidateSource::PrefixWord);
        for i in 0..16 {
            let mut c = top.clone();
            c.display = format!("问题还是没有解{i}");
            s.candidates.insert(i, c);
        }
        for word in ["长词放在后", "文体", "真题", "问替", "问", "文", "稳", "温", "纹", "闻", "吻", "蚊", "雯", "韦", "我", "无"] {
            let mut c = top.clone();
            c.source = CandidateSource::PrefixWord;
            c.display = word.into();
            c.raw_simplified = word.into();
            s.candidates.push(c);
        }
        let sentences = |s: &NonaSession| {
            s.internal_sentence_candidates().iter().map(|c| c.display.clone()).collect::<Vec<_>>()
        };
        let expected = sentences(&s);
        s.cached_tail_state = None;
        s.rebuild_display_order();
        assert_eq!(sentences(&s), expected);
        assert_eq!(expected.len(), 16);
        let mut indices = s.display_order().to_vec();
        indices.sort_unstable();
        assert_eq!(indices, (0..s.candidates.len()).collect::<Vec<_>>());
        let visible: Vec<_> = s.display_candidates().take(16).collect();
        assert_eq!(visible[0].display, expected[0]);
        assert_eq!(visible.len(), 16);
        let mut singles = false;
        for c in &visible[1..] {
            assert_eq!(c.source, CandidateSource::PrefixWord);
            let len = c.display.chars().count();
            assert!((1..=4).contains(&len));
            if singles {
                assert_eq!(len, 1);
            }
            singles |= len == 1;
        }
        assert!(singles);
        assert!((2..=3).contains(&visible[1].display.chars().count()));
        assert!(s.backspace());
        assert_eq!(display(&s), before);
    }

    #[test]
    fn four_chars_keep_custom_and_two_sentences_before_prefix() {
        let cfg = EngineConfig {
            input_mode: InputMode::ChineseQwerty,
            ..Default::default()
        };
        let mut s = NonaSession::new(make_mini_resources(), UserStore::new_in_memory(), cfg);
        for ch in "leselese".chars() {
            s.push_char(ch);
        }
        let mut custom = s.candidates[0].clone();
        custom.source = CandidateSource::CustomPhrase;
        custom.display = "自定义".into();
        s.candidates.insert(0, custom);
        for text in ["其他选择", "其他候选"] {
            let mut item = s.candidates[1].clone();
            item.display = text.into();
            item.raw_simplified = text.into();
            item.segments.clear();
            s.candidates.insert(2, item);
        }
        s.cached_tail_state = None;
        s.rebuild_display_order();
        let labels: Vec<_> = s.display_candidates().take(5).map(|c| c.display.as_str()).collect();
        assert_eq!(labels, ["自定义", "乐色乐色", "其他候选", "乐色", "乐"]);
        s.user.learn_bigram("测试", "乐色", 1000);
        assert!(s.forget_candidate(3));
        assert!(s.user.predict_next_words("测试", 4).is_empty());
    }

    fn beam_session(with_eos: bool) -> NonaSession {
        let mut res = mini_resources_with_eos(with_eos);
        // Both prefixes end in the same pair of LM IDs after 巴 and 达.
        let entries = [
            ("乐色", "le'se"),
            ("垃圾", "le'se"),
            ("巴", "ba"),
            ("达", "da"),
            ("通", "tong"),
            ("乐", "le"),
            ("色", "se"),
        ]
        .map(|(word, py)| DictEntryInput {
            word: word.into(),
            syllables: encode_pinyin_sequence(py).unwrap(),
            log10_prob: 0.0,
        });
        res.base_dict = Arc::new(NdictView::from_bytes(compile_entries_to_bytes(&entries).unwrap()).unwrap());
        // A uniform character model deliberately maps every scalar to UNK.
        let mut bytes = vec![0u8; 9216];
        bytes[..4].copy_from_slice(b"NNLM");
        bytes[128..132].copy_from_slice(b"CTOK");
        for (slot, value) in bytes[4..52].chunks_exact_mut(4).zip([
            1u32,
            2,
            32,
            32,
            1,
            1,
            1,
            32,
            0,
            nona_nn::FLAG_CHAR_TOKENIZER,
            1e-6f32.to_bits(),
            10000f32.to_bits(),
        ]) {
            slot.copy_from_slice(&value.to_le_bytes());
        }
        for (slot, value) in bytes[52..100].chunks_exact_mut(8).zip([128u64, 12, 704, 832, 8192, 9024]) {
            slot.copy_from_slice(&value.to_le_bytes());
        }
        let model = Arc::new(NnlmView::from_bytes(bytes).unwrap());
        res.nnlm = Some(model.clone());
        NonaSession::new(
            res,
            UserStore::new_in_memory(),
            EngineConfig {
                input_mode: InputMode::ChineseQwerty,
                neural_beam_size: 8,
                neural_gate_mode: NeuralGateMode::All,
                ..Default::default()
            },
        )
    }

    #[test]
    fn beam_job_matches_sync_and_rejects_stale_revision() {
        let make = || {
            let mut s = beam_session(true);
            s.config.neural_beam_size = 4;
            s.user.learn_sentence(
                &[("垃圾".into(), "le'se".into(), false), ("巴达通".into(), "ba'da'tong".into(), false)],
                1000,
            );
            for ch in "lesebadatong".chars() {
                s.push_char(ch);
            }
            s
        };
        let snapshot = |s: &NonaSession| format!("{:?}{:?}", s.candidates, s.preedit_spans());
        let mut sync = make();
        let mut s = make();
        let job = s.prepare_neural_beam_rescore(s.revision).unwrap();
        let mut tree = KvTreeSession::new(&job.nnlm);
        assert_eq!(s.apply_neural_beam_rescore(job.execute(&mut tree)), sync.rescore_sync());
        assert_eq!(snapshot(&s), snapshot(&sync));
        let stale = job.execute(&mut tree);
        s.push_char('a');
        let before = snapshot(&s);
        assert!(s.prepare_neural_beam_rescore(job.revision).is_none());
        assert!(!s.apply_neural_beam_rescore(stale));
        assert_eq!(snapshot(&s), before);
    }

    #[test]
    fn neural_beam_matches_nbest_score_without_eos() {
        let mut s = beam_session(false);
        for ch in "lese".chars() {
            s.push_char(ch);
        }
        let lm = &s.resources.lm;
        assert_eq!(lm.eos_id(), u32::MAX);
        let model = s.resources.nnlm.as_ref().unwrap();
        let mut tree = KvTreeSession::new(model);
        let root = tree.reset_for_context(model, "");
        let paths =
            s.decoder.beam_snapshot(lm, &s.user).neural_guided_decode(lm, model, &mut tree, root, &s.config);
        let nbest = s.decoder.nbest_sentences(lm, &s.user, 8);
        let expected = nbest.iter().find(|p| p.sentence == "垃圾").unwrap();
        let (actual, _) = paths.iter().find(|(p, _)| p.sentence == expected.sentence).unwrap();
        assert_eq!(actual.score, expected.score);
    }

    #[test]
    fn neural_beam_limits_first_pass_and_promotes_tail_once() {
        let mut s = beam_session(true);
        s.config.neural_topk = 2;
        for ch in "lese".chars() {
            s.push_char(ch);
        }
        let item = |text: &str, score| CandidateItem {
            display: text.into(),
            raw_simplified: text.into(),
            score_q1000: score,
            ..s.candidates[0].clone()
        };
        // Only 垃圾 is reachable among the first-pass sentences.
        s.candidates = vec![
            item("甲乙", -20000),
            CandidateItem { source: CandidateSource::PrefixWord, ..item("乐色", 0) },
            item("乙丙", -21000),
            item("丙丁", 0),
            item("垃圾", -30000),
        ];
        assert!(s.rescore_sync());
        let texts: Vec<_> = s.candidates.iter().map(|c| c.display.as_str()).collect();
        assert_eq!(texts[0], "垃圾");
        assert_eq!(texts.iter().filter(|&&t| t == "垃圾").count(), 1);
        assert!(s.candidates.iter().all(|c| c.source == CandidateSource::Sentence));
        assert_eq!(texts.last(), Some(&"丙丁"));
    }

    #[test]
    fn neural_beam_recovers_recombined_text_and_rewinds_exactly() {
        let mut s = beam_session(true);
        let model = s.resources.nnlm.clone().unwrap();
        let snapshot = |s: &NonaSession| {
            s.display_candidates()
                .map(|c| (c.display.clone(), c.consume_end, c.score_q1000))
                .collect::<Vec<_>>()
        };
        let mut history = Vec::new();
        for ch in "lesebadatong".chars() {
            history.push(snapshot(&s));
            s.push_char(ch);
        }
        let target = "乐色巴达通";
        let (proposed, survived, _) = s.decoder.reference_trace(target);
        assert!(proposed && !survived, "{proposed} {survived} {:?}", snapshot(&s));
        assert!(s.decoder.reference_trace("垃圾巴达通").1);
        let mut tree = KvTreeSession::new(&model);
        let root = tree.reset_for_context(&model, "");
        let paths = s.decoder.beam_snapshot(&s.resources.lm, &s.user).neural_guided_decode(
            &s.resources.lm,
            &model,
            &mut tree,
            root,
            &s.config,
        );
        for text in [target, "垃圾巴达通"] {
            assert!(paths.iter().any(|(p, _)| p.sentence == text));
        }
        let mut invoked = false;
        for expected in history.into_iter().rev() {
            s.rescore_sync();
            invoked |= s.neural_batch_counts().is_some();
            s.backspace();
            assert_eq!(snapshot(&s), expected);
        }
        assert!(invoked);
    }

    #[test]
    fn snapshot_neural_eligibility_rejects_one_key_even_with_context() {
        let mut s = beam_session(true);
        s.config.neural_gate_mode = NeuralGateMode::Contextual;
        s.set_surrounding_text("前文");
        let eligible = |s: &mut NonaSession| {
            let mut buf = [0u8; 4096];
            assert!(crate::encode_snapshot_to_buf(s, 8, &mut buf) >= 32);
            let flags = u32::from_le_bytes(buf[4..8].try_into().unwrap());
            flags & crate::snapshot::FLAG_NEURAL_ELIGIBLE != 0
        };
        s.push_char('l');
        assert_eq!(s.neural_gate_reason(), "input_lt_2");
        assert!(!eligible(&mut s));
        assert!(s.prepare_neural_rescore(s.revision).is_none());
        for ch in "ese".chars() {
            s.push_char(ch);
        }
        assert_eq!(s.neural_gate_reason(), "none");
        assert!(eligible(&mut s));
        s.config.enable_neural_rescore = false;
        assert!(!eligible(&mut s));
    }

    #[test]
    fn neural_modes_match_job_eligibility() {
        // Minimal zero-weight NNLM with a byte table and one 32-wide layer.
        let mut bytes = vec![0u8; 9216];
        bytes[..4].copy_from_slice(b"NNLM");
        for (slot, value) in bytes[4..52].chunks_exact_mut(4).zip([
            1u32, 2, 32, 32, 1, 1, 1, 32, 0, 0, 1e-6f32.to_bits(), 10000f32.to_bits(),
        ]) {
            slot.copy_from_slice(&value.to_le_bytes());
        }
        for (slot, value) in bytes[52..100].chunks_exact_mut(8).zip([
            128u64, 516, 704, 832, 8192, 9024,
        ]) {
            slot.copy_from_slice(&value.to_le_bytes());
        }
        let mut res = make_mini_resources();
        res.nnlm = Some(Arc::new(NnlmView::from_bytes(bytes).unwrap()));
        let mut s = NonaSession::new(res, UserStore::new_in_memory(), EngineConfig {
            input_mode: InputMode::ChineseQwerty,
            ..Default::default()
        });
        for ch in "lese".chars() {
            s.push_char(ch);
        }
        let first = s.candidates[0].clone();
        s.candidates = vec![first; 3];
        let check = |s: &NonaSession, reason: &str| {
            assert_eq!(s.neural_gate_reason(), reason);
            assert_eq!(s.prepare_neural_rescore(0).is_some(), reason == "none");
        };
        for (mode, reason) in [
            (InputMode::ChineseQwerty, "single_seg_qwerty"),
            (InputMode::ChineseT9, "len_lt_5"),
        ] {
            s.config.input_mode = mode;
            s.surrounding_text = "前文".into();
            s.config.neural_gate_mode = NeuralGateMode::Legacy;
            check(&s, reason);
            s.config.neural_gate_mode = NeuralGateMode::Contextual;
            check(&s, "none");
            s.surrounding_text.clear();
            check(&s, reason);
            s.config.neural_gate_mode = NeuralGateMode::All;
            check(&s, "none");
        }
        s.config.neural_gate_mode = NeuralGateMode::Contextual;
        assert_eq!(s.config.neural_min_chars, 5);
        assert!(!s.config.neural_rescore_single_seg);
        check(&s, "len_lt_5");
        for min in [3, 4] {
            s.config.neural_min_chars = min;
            for len in 1..=4 {
                s.candidates[0].raw_simplified = "字".repeat(len);
                let expected = if len < min { "len_lt_min" } else { "none" };
                s.config.input_mode = InputMode::ChineseT9;
                check(&s, expected);
                s.config.input_mode = InputMode::ChineseQwerty;
                check(&s, "single_seg_qwerty");
                s.config.neural_rescore_single_seg = true;
                check(&s, expected);
                s.config.neural_rescore_single_seg = false;
            }
        }
        s.config.neural_gate_mode = NeuralGateMode::All;
        s.config.neural_topk = 1;
        assert_eq!(s.prepare_neural_rescore(0).unwrap().indices, [0, 1]);
        s.candidates[0].is_user_word = true;
        check(&s, "disabled");
        s.candidates[0].is_user_word = false;
        s.candidates[0].consume_end += 1;
        check(&s, "less_than_2_sents");
    }

    #[test]
    fn offline_query_matches_incremental_sentence_scores() {
        let resources = make_mini_resources();
        for (input_mode, input) in [
            (InputMode::ChineseT9, "5373"),
            (InputMode::ChineseQwerty, "lese"),
        ] {
            let decode = |batch: bool| {
                let cfg = EngineConfig {
                    input_mode,
                    enable_learning: false,
                    enable_prediction: false,
                    enable_neural_rescore: false,
                    ..Default::default()
                };
                let mut s = NonaSession::new(resources.clone(), UserStore::new_in_memory(), cfg);
                s.set_surrounding_context("乐色");
                assert!(s.surrounding_text().is_empty());
                s.set_surrounding_text("乐色");
                s.reset();
                assert_eq!(s.surrounding_word.as_deref(), Some("乐色"));
                if batch {
                    s.push_query(input);
                } else {
                    for ch in input.chars() {
                        s.push_char(ch);
                    }
                }
                s.internal_sentence_candidates()
                    .into_iter()
                    .map(|c| (c.raw_simplified.clone(), c.score_q1000, c.consume_end))
                    .collect::<Vec<_>>()
            };
            let expected = decode(false);
            assert!(!expected.is_empty());
            assert_eq!(decode(true), expected);
        }
    }

    #[test]
    fn length_bonus_changes_cross_length_order_without_changing_decoder_scores() {
        let mut s = NonaSession::new(make_mini_resources(), UserStore::new_in_memory(), EngineConfig {
            input_mode: InputMode::ChineseQwerty,
            ..Default::default()
        });
        for ch in "lese".chars() {
            s.push_char(ch);
        }
        s.candidates = vec![s.candidates[0].clone(); 2];
        s.candidates[0].raw_simplified = "小".into();
        s.candidates[0].score_q1000 = -100;
        s.candidates[1].raw_simplified = "西安".into();
        s.candidates[1].score_q1000 = -200;
        s.rebuild_display_order();
        assert_eq!(s.config.neural_len_bonus_q1000, 0.0);
        let score = |s: &mut NonaSession| s.apply_neural_rescore(s.revision, &[0, 1], &[-1., -1.]);
        assert!(!score(&mut s));
        s.config.neural_len_bonus_q1000 = 100.0;
        assert!(!score(&mut s)); // Stable tie.
        s.config.neural_len_bonus_q1000 = 150.0;
        assert!(score(&mut s));
        assert_eq!(s.candidates[0].raw_simplified, "西安");
        assert_eq!(s.candidates[0].score_q1000, -200);
        s.config.neural_len_bonus_q1000 = 0.0;
        assert!(score(&mut s));
        assert_eq!(s.candidates[0].raw_simplified, "小");
    }

    #[test]
    fn projection_survives_rescore_snapshot_selection_and_backspace() {
        let cfg = EngineConfig {
            input_mode: InputMode::ChineseQwerty,
            ..Default::default()
        };
        let mut s = NonaSession::new(make_mini_resources(), UserStore::new_in_memory(), cfg);
        for ch in "leseleselese".chars() {
            s.push_char(ch);
        }
        let mut second = s.candidates[0].clone();
        second.display = "乐色乐色其他".into();
        second.raw_simplified = second.display.clone();
        s.candidates.insert(1, second);
        s.cached_tail_state = None;
        s.rebuild_display_order();
        let mut indices = s.display_order().to_vec();
        indices.sort_unstable();
        assert_eq!(indices, (0..s.candidates.len()).collect::<Vec<_>>());
        assert_eq!(s.display_candidate(1).unwrap().display, "乐色");
        assert_eq!(s.display_candidate(2).unwrap().display, "乐色乐色");
        assert_eq!(s.display_candidate(3).unwrap().display, "乐");
        let second_slot = s.display_order().iter().position(|&i| i == 1).unwrap();
        assert!(second_slot > 3);
        assert!(s.apply_neural_rescore(s.revision, &[0, 1], &[-10.0, 0.0]));
        assert_eq!(s.internal_sentence_candidates()[0].display, "乐色乐色其他");
        assert_eq!(s.display_candidate(second_slot).unwrap().display, "乐色乐色乐色");
        let mut buf = [0; 1024];
        let n = crate::encode_snapshot_to_buf(&mut s, 2, &mut buf);
        assert!(buf[..n].ends_with("乐色".as_bytes()));
        assert_eq!(s.select_candidate(1, 0), None);
        assert_eq!(s.selected_prefix(), "乐色");
        assert_eq!(s.remaining_keys(), "leselese");
        for _ in 0..8 {
            assert!(s.backspace());
        }
        assert_eq!(s.remaining_keys(), "lese");
        assert_eq!(s.selected_prefix(), "");
        assert!(!s.forget_candidate(usize::MAX));
        s.reset();
        assert!(s.display_order().is_empty());
    }

    #[test]
    fn test_regional_dict_auto_mount_isolation() {
        let res = make_mini_resources();
        let mut cfg = EngineConfig::default();
        cfg.input_mode = InputMode::ChineseQwerty;
        cfg.opencc_mode = OpenCcMode::Off;
        let mut session = NonaSession::new(res, UserStore::new_in_memory(), cfg.clone());

        // Simplified Off: TW reading `lese -> 垃圾` must NOT appear; HK `badatong -> 八达通` must NOT appear
        for ch in "lese".chars() {
            session.push_char(ch);
        }
        assert_eq!(session.candidates().first().map(|c| c.display.as_str()), Some("乐色"));
        assert!(!session.candidates().iter().any(|c| c.display == "垃圾"));

        // Switch mid-composing to S2TW -> rebuilds decoder & mounts tw_dict immediately
        cfg.opencc_mode = OpenCcMode::S2TW;
        session.set_config(cfg.clone());
        assert_eq!(session.candidates().first().map(|c| c.display.as_str()), Some("垃圾"));

        // Switch to S2HK -> unmounts tw_dict and mounts hk_dict
        cfg.opencc_mode = OpenCcMode::S2HK;
        session.set_config(cfg.clone());
        assert_eq!(session.candidates().first().map(|c| c.display.as_str()), Some("乐色"));
        session.reset();
        for ch in "badatong".chars() {
            session.push_char(ch);
        }
        assert_eq!(session.candidates().first().map(|c| c.display.as_str()), Some("八达通"));

        // Switch back to Off -> unmounts hk_dict
        cfg.opencc_mode = OpenCcMode::Off;
        session.set_config(cfg);
        assert_eq!(session.candidates().first().map(|c| c.display.as_str()), Some("巴达通"));
    }

    #[test]
    fn test_deferred_learning_cancels_on_immediate_delete_and_commits_on_forward_input() {
        let res = make_mini_resources();
        let mut cfg = EngineConfig::default();
        cfg.input_mode = InputMode::ChineseQwerty;
        cfg.enable_learning = true;
        let mut session = NonaSession::new(res, UserStore::new_in_memory(), cfg);

        // 1. Commit `乐色`, then simulate immediate delete (reset for prediction dismiss + cancel_pending_learning)
        for ch in "lese".chars() {
            session.push_char(ch);
        }
        assert_eq!(session.select_candidate(0, 10_000).as_deref(), Some("乐色"));
        assert!(session.has_pending_learning());
        // Not yet persisted into UserStore before confirmation
        assert!(session.user.snapshot(&session.resources.lm, 10_000).entries.is_empty());

        // First Backspace dismissing predictions calls reset() — must NOT prematurely flush or lose pending_learning
        session.reset();
        assert!(session.has_pending_learning());
        assert!(session.user.snapshot(&session.resources.lm, 10_000).entries.is_empty());

        // Second Backspace deleting committed text cancels pending learning -> UserStore stays empty
        assert!(session.cancel_pending_learning());
        assert!(!session.has_pending_learning());
        assert!(session.user.snapshot(&session.resources.lm, 10_000).entries.is_empty());

        // 2. Commit `乐色` again and start typing the next word -> automatically confirms learning into UserStore
        for ch in "lese".chars() {
            session.push_char(ch);
        }
        assert_eq!(session.select_candidate(0, 20_000).as_deref(), Some("乐色"));
        assert!(session.has_pending_learning());
        session.push_char('r');
        assert!(!session.has_pending_learning());
        let snap = session.user.snapshot(&session.resources.lm, 20_000);
        assert!(
            snap.entries.iter().any(|e| e.word == "乐色"),
            "Confirmed commit must be recorded in UserStore, got {:?}",
            snap.entries
        );
    }

    #[test]
    fn test_rich_surrounding_context_preserves_clause_for_neural_and_tail_word_for_lm() {
        let res = make_mini_resources();
        let mut cfg = EngineConfig::default();
        cfg.input_mode = InputMode::ChineseQwerty;
        let mut session = NonaSession::new(res, UserStore::new_in_memory(), cfg);

        // Newline isolates previous paragraph; punctuation and digits stay in `surrounding_text`
        session.set_surrounding_context("上一行内容\n今天买了3个，乐色");
        assert_eq!(session.surrounding_text(), "今天买了3个，乐色");
        assert_eq!(session.surrounding_word.as_deref(), Some("乐色"));

        // Trailing comma keeps rich clause for neural rescorer while clearing 3-gram word boundary
        session.set_surrounding_context("今天天气很好，");
        assert_eq!(session.surrounding_text(), "今天天气很好，");
        assert_eq!(session.surrounding_word, None);
    }

    #[test]
    fn test_push_pop_full_candidate_list_parity_with_tail_and_abbrev_collisions() {
        let entries = vec![
            DictEntryInput { word: "中".into(), syllables: encode_pinyin_sequence("zhong").unwrap(), log10_prob: -0.5 },
            DictEntryInput { word: "重".into(), syllables: encode_pinyin_sequence("zhong").unwrap(), log10_prob: -0.9 },
            DictEntryInput { word: "国".into(), syllables: encode_pinyin_sequence("guo").unwrap(), log10_prob: -0.6 },
            DictEntryInput { word: "人".into(), syllables: encode_pinyin_sequence("ren").unwrap(), log10_prob: -0.5 },
            DictEntryInput { word: "中国".into(), syllables: encode_pinyin_sequence("zhong'guo").unwrap(), log10_prob: -0.3 },
            DictEntryInput { word: "中国人".into(), syllables: encode_pinyin_sequence("zhong'guo'ren").unwrap(), log10_prob: -0.2 },
            DictEntryInput { word: "你".into(), syllables: encode_pinyin_sequence("ni").unwrap(), log10_prob: -0.5 },
            DictEntryInput { word: "好".into(), syllables: encode_pinyin_sequence("hao").unwrap(), log10_prob: -0.5 },
            DictEntryInput { word: "你好".into(), syllables: encode_pinyin_sequence("ni'hao").unwrap(), log10_prob: -0.3 },
        ];
        let arpa = "\
\\data\\
ngram 1=11
ngram 2=2

\\1-grams:
-6.0\t<unk>\t0
-1.0\t<s>\t-0.1
-1.5\t</s>\t0
-2.0\t中\t-0.1
-2.8\t重\t-0.1
-2.2\t国\t-0.1
-2.1\t人\t-0.1
-1.4\t中国\t-0.1
-1.2\t中国人\t0
-2.0\t你\t-0.1
-2.1\t好\t-0.1

\\2-grams:
-0.3\t中国 人\t0
-0.4\t你 好\t0

\\end\\
";
        let tmp = std::env::temp_dir().join(format!(
            "nona_session_cache_parity_{}.arpa",
            std::process::id()
        ));
        std::fs::write(&tmp, arpa).unwrap();
        let lm_bytes = compile_arpa_to_bytes(&tmp, &ArpaCompileOptions::default()).unwrap();
        let _ = std::fs::remove_file(&tmp);
        let lm = Arc::new(NlmView::from_bytes(lm_bytes).unwrap());
        let wid_fn = |w: &str| lm.word_id_or_unk(w);
        let rank_fn = |_w: &str, wid: u32| lm.unigram_score(wid);
        let dict = Arc::new(
            NdictView::from_bytes(
                nona_dict::compile_entries_to_bytes_with_lm(
                    &entries,
                    lm.header_crc32(),
                    lm.vocab_count(),
                    &wid_fn,
                    &rank_fn,
                )
                .unwrap(),
            )
            .unwrap(),
        );
        // 1. QWERTY: `zhongguoren` exercises `zhong'g` (end_col=6) colliding with `zhong'guo` (end_col=8)
        //    plus stray `i`/`u` invariant edges (`niuvzhongguoren`)
        for &(mode, seq) in &[
            (InputMode::ChineseQwerty, "zhongguoren"),
            (InputMode::ChineseQwerty, "niuvzhongguoren"),
            (InputMode::ChineseT9, "94664486736"),
        ] {
            let res = EngineResources {
                base_dict: dict.clone(),
                tw_dict: None,
                hk_dict: None,
                extra_dicts: Vec::new(),
                lm: lm.clone(),
                opencc: None,
                chaizi: None,
                stroke: None,
                english: None,
                nnlm: None,
            };
            let mut cfg = EngineConfig::default();
            cfg.input_mode = mode;
            cfg.enable_learning = false;
            let mut session = NonaSession::new(res, UserStore::new_in_memory(), cfg);
            let mut snaps: Vec<Vec<(String, u16)>> = Vec::new();
            for ch in seq.chars() {
                session.push_char(ch);
                snaps.push(
                    session
                        .display_candidates()
                        .map(|c| (c.display.clone(), c.consume_end))
                        .collect(),
                );
            }
            for step in (0..seq.len() - 1).rev() {
                assert!(session.backspace());
                let cur: Vec<(String, u16)> = session
                    .display_candidates()
                    .map(|c| (c.display.clone(), c.consume_end))
                    .collect();
                assert_eq!(
                    cur, snaps[step],
                    "full candidate list mismatch on backspace for mode={mode:?} seq={seq} step={}",
                    step + 1
                );
            }
        }
    }

    #[test]
    fn test_incognito_isolation_and_forget_scrubs_pending_learning() {
        let res = make_mini_resources();
        let mut cfg = EngineConfig::default();
        cfg.input_mode = InputMode::ChineseQwerty;
        cfg.enable_learning = false;
        cfg.enable_prediction = true;
        let mut session = NonaSession::new(res, UserStore::new_in_memory(), cfg.clone());

        // 1. Commit in no-learning mode -> surrounding_word is NOT learnable; re-enabling learning must clear/ignore it
        for ch in "lese".chars() {
            session.push_char(ch);
        }
        assert_eq!(session.select_candidate(0, 10_000).as_deref(), Some("乐色"));
        assert!(!session.has_pending_learning());

        cfg.enable_learning = true;
        session.set_config(cfg.clone());
        assert_eq!(session.surrounding_text(), "");
        assert_eq!(session.surrounding_word, None);

        for ch in "badatong".chars() {
            session.push_char(ch);
        }
        assert_eq!(session.select_candidate(0, 20_000).as_deref(), Some("巴达通"));
        assert!(session.confirm_pending_learning());
        assert!(
            session.user.predict_next_words("乐色", 4).is_empty(),
            "Incognito surrounding word must never leak into user bigrams"
        );

        // 2. Sensitive mode with both learning & prediction disabled retains zero surrounding text
        cfg.enable_learning = false;
        cfg.enable_prediction = false;
        session.set_config(cfg.clone());
        for ch in "lese".chars() {
            session.push_char(ch);
        }
        assert_eq!(session.select_candidate(0, 30_000).as_deref(), Some("乐色"));
        assert_eq!(session.surrounding_text(), "");
        assert_eq!(session.surrounding_word, None);

        // 3. forget_candidate scrubs matching word from unconfirmed pending_learning
        cfg.enable_learning = true;
        cfg.enable_prediction = true;
        session.set_config(cfg);
        for ch in "lese".chars() {
            session.push_char(ch);
        }
        assert_eq!(session.select_candidate(0, 40_000).as_deref(), Some("乐色"));
        assert!(session.has_pending_learning());
        // Stage a synthetic candidate matching the just-committed word and forget it before confirmation
        session.candidates.insert(
            0,
            CandidateItem {
                display: "乐色".into(),
                raw_simplified: "乐色".into(),
                comment: String::new(),
                source: CandidateSource::Prediction,
                consume_end: 0,
                syllables: SmallVec::new(),
                is_user_word: false,
                score_q1000: 0,
                segments: Vec::new(),
            },
        );
        session.rebuild_display_order();
        assert!(session.forget_candidate(0));
        session.confirm_pending_learning();
        let snap = session.user.snapshot(&session.resources.lm, 40_000);
        assert!(
            !snap.entries.iter().any(|e| e.word == "乐色"),
            "Forgotten word must not be re-persisted from pending_learning"
        );
    }

    #[test]
    fn test_qwerty_mixed_english_and_english_autocorrect_prediction() {
        let mut res = make_mini_resources();
        let dir = std::env::temp_dir().join(format!("nona_session_en_mix_{}", std::process::id()));
        let _ = std::fs::create_dir_all(&dir);
        let en_txt = dir.join("en.txt");
        let t9_txt = dir.join("t9.txt");
        let en_out = dir.join("en.ntab");
        std::fs::write(
            &en_txt,
            "60000 the\n50000 thank\n40000 wifi\n35000 python\n30000 ok\n25000 hello\n20000 less\n18000 ask\n500 elm\n",
        )
        .unwrap();
        std::fs::write(&t9_txt, "PPT\n").unwrap();
        nona_text::EnglishTable::compile(&en_txt, &t9_txt, &en_out, 1000).unwrap();
        res.english = Some(Arc::new(nona_text::EnglishTable::from_file(&en_out).unwrap()));

        // 1. 26-key Chinese mode: non-pinyin `wifi` promotes `WiFi` to top-1;
        //    real Chinese phrase with trailing initial (`les` -> `乐色`) stays #0 and is NOT hijacked by `less`.
        let mut cfg = EngineConfig::default();
        cfg.input_mode = InputMode::ChineseQwerty;
        cfg.enable_t9_mixed_english = true;
        cfg.enable_english_completion = true;
        let mut session = NonaSession::new(res, UserStore::new_in_memory(), cfg.clone());
        for ch in "wifi".chars() {
            session.push_char(ch);
        }
        assert_eq!(session.candidates().first().map(|c| c.display.as_str()), Some("WiFi"));

        session.reset();
        for ch in "les".chars() {
            session.push_char(ch);
        }
        assert_eq!(session.candidates().first().map(|c| c.display.as_str()), Some("乐色"));

        // 2. English mode: high-confidence typo `teh` promotes `the` at #0 and keeps literal `teh` at #1;
        //    OOV acronyms (`apk`, `llm`) are NOT auto-corrected to low-confidence DL-1 neighbors (`ask`, `elm`).
        cfg.input_mode = InputMode::EnglishQwerty;
        session.set_config(cfg.clone());
        for ch in "teh".chars() {
            session.push_char(ch);
        }
        assert_eq!(session.candidates().first().map(|c| c.display.as_str()), Some("the"));
        assert_eq!(session.candidates().get(1).map(|c| c.display.as_str()), Some("teh"));

        for oov in ["apk", "llm"] {
            session.reset();
            for ch in oov.chars() {
                session.push_char(ch);
            }
            assert_eq!(
                session.candidates().first().map(|c| c.display.as_str()),
                Some(oov),
                "OOV token `{}` must stay at #0 without false autocorrect",
                oov
            );
        }

        // 3. Selecting `thank` in English mode populates next-word prediction `you`,
        //    and calling set_config without changing mode preserves English predictions.
        session.reset();
        for ch in "thank".chars() {
            session.push_char(ch);
        }
        assert_eq!(session.select_candidate(0, 1000).as_deref(), Some("thank"));
        assert_eq!(session.candidates().first().map(|c| c.display.as_str()), Some("you"));
        session.set_config(cfg);
        assert_eq!(session.candidates().first().map(|c| c.display.as_str()), Some("you"));

        let _ = std::fs::remove_dir_all(&dir);
    }
}

/// Reverse lookup restricted to substrings of the evaluation references.
#[derive(Default)]
pub struct ReferenceLexicon {
    readings: rustc_hash::FxHashMap<String, Vec<Vec<SyllableId>>>,
    base: FxHashSet<String>,
}

#[derive(Debug)]
pub struct ReferenceDiagnosis {
    pub stage: &'static str,
    pub rank: Option<usize>,
    pub first_loss_col: Option<usize>,
    pub proposed: bool,
    pub survived: bool,
    pub graph_path: bool,
    pub uncapped_path: bool,
    pub proposal_reason: Option<&'static str>,
    pub whole_phrase_in_lexicon: bool,
    pub neural_gated_off_reason: &'static str,
}

impl NonaSession {
    /// Start a new diagnostic composition with these search limits.
    pub fn set_decode_config(&mut self, cfg: DecodeConfig) {
        self.config.decode = cfg;
        self.reset();
    }

    pub fn reference_lexicon<'a>(
        &self,
        targets: impl Iterator<Item = &'a str>,
    ) -> ReferenceLexicon {
        let mut wanted = FxHashSet::default();
        for t in targets {
            for (i, _) in t.char_indices() {
                for (j, c) in t[i..].char_indices() {
                    wanted.insert(&t[i..i + j + c.len_utf8()]);
                }
            }
        }
        let mut lex = ReferenceLexicon::default();
        for (idx, d) in self
            .resources
            .active_dicts_for(self.config.opencc_mode)
            .iter()
            .enumerate()
        {
            // Packed trie nodes are contiguous, starting at root 0.
            let mut count = 1;
            let mut node = 0;
            while node < count {
                count += u32::from(d.syl_child_count(node));
                d.for_each_syl_posting(node, |entry| {
                    if wanted.contains(entry.word) {
                        if idx == 0 {
                            lex.base.insert(entry.word.into());
                        }
                        let mut ids = Vec::new();
                        d.read_syllables(entry.syl_seq_off, &mut ids);
                        lex.readings.entry(entry.word.into()).or_default().push(ids);
                    }
                    true
                });
                node += 1;
            }
        }
        lex
    }

    /// Capture before rescore: the winning candidate may change.
    pub fn neural_gate_reason(&self) -> &'static str {
        if !self.config.enable_neural_rescore
            || self.resources.nnlm.is_none()
            || !self.is_composing()
            || !self.raw_buffer.is_empty()
            || !self.stroke_filter.is_empty()
        {
            return "disabled";
        }
        if self.decoder.input().len() < 2 {
            return "input_lt_2";
        }
        let Some(first) = self.candidates.first() else {
            return "less_than_2_sents";
        };
        if first.source != CandidateSource::Sentence || first.is_user_word {
            return "disabled";
        }
        let has_context = !self.surrounding_text.is_empty()
            || self.surrounding_word.is_some()
            || !self.committed_prefix.is_empty();
        let bypass_short_gates = match self.config.neural_gate_mode {
            NeuralGateMode::Legacy => false,
            NeuralGateMode::Contextual => has_context,
            NeuralGateMode::All => true,
        };
        if !bypass_short_gates {
            if !self.config.neural_rescore_single_seg
                && self.config.input_mode != InputMode::ChineseT9
                && first.segments.len() <= 1
            {
                return "single_seg_qwerty";
            }
            if first.raw_simplified.chars().count() < self.config.neural_min_chars {
                return if self.config.neural_min_chars == 5 {
                    "len_lt_5"
                } else {
                    "len_lt_min"
                };
            }
        }
        if !self.candidates.iter().skip(1).any(|c| {
            c.source == CandidateSource::Sentence && c.consume_end == first.consume_end
        }) {
            return "less_than_2_sents";
        }
        "none"
    }

    /// Match any dictionary segmentation and reading against actual graph arcs.
    /// Also try the annotated reading independently of dictionary coverage.
    fn reference_graph(
        &self,
        target: &str,
        annotation: &[SyllableId],
        lex: &ReferenceLexicon,
    ) -> (bool, bool) {
        use nona_pinyin::graph::SegEdgeKind;
        let graph = self.decoder.graph();
        let n = self.decoder.input().len();
        if n == 0 {
            return (false, false);
        }
        let advance =
            |mut positions: Vec<bool>, ids: &[SyllableId]| {
                for id in ids {
                    let mut next = vec![false; n + 1];
                    for i in 0..n {
                        if !positions[i] {
                            continue;
                        }
                        for edge in &graph.edges_starting_at[i] {
                            if edge.kind == SegEdgeKind::Separator {
                                positions[edge.end as usize] = true;
                            } else if edge.syllables.iter().any(|(s, _)| {
                                s == id || (s.is_abbrev() && s.initial() == id.initial())
                            }) {
                                next[edge.end as usize] = true;
                            }
                        }
                    }
                    positions = next;
                }
                for i in 0..n {
                    if positions[i] {
                        for edge in &graph.edges_starting_at[i] {
                            if edge.kind == SegEdgeKind::Separator {
                                positions[edge.end as usize] = true;
                            }
                        }
                    }
                }
                positions
            };
        let mut dp = vec![vec![false; n + 1]; target.len() + 1];
        dp[0][0] = true;
        let annotated =
            annotation.len() == target.chars().count() && advance(dp[0].clone(), annotation)[n];
        for (i, _) in target.char_indices() {
            if !dp[i].contains(&true) {
                continue;
            }
            for (j, c) in target[i..].char_indices() {
                let end = i + j + c.len_utf8();
                if let Some(readings) = lex.readings.get(&target[i..end]) {
                    for ids in readings {
                        let next = advance(dp[i].clone(), ids);
                        for (a, b) in dp[end].iter_mut().zip(next) {
                            *a |= b;
                        }
                    }
                }
            }
        }
        let uncapped = dp[target.len()][n];
        (annotated || uncapped, uncapped)
    }

    // Check benchmark spellings independently of the graph's abbreviation limits.
    // Each syllable may be typed in full or by its first letter (including hybrids).
    fn spelling_matches(&self, pinyin: &str, chars: usize) -> bool {
        let t9 = self.config.input_mode == InputMode::ChineseT9;
        let keys = self.decoder.input().replace(['\'', '1'], "");
        let mut positions = vec![false; keys.len() + 1];
        positions[0] = true;
        if pinyin.split('\'').count() != chars {
            return false;
        }
        for syl in pinyin.split('\'') {
            let spelling = if t9 {
                nona_pinyin::t9::pinyin_to_t9_digits(syl)
            } else {
                syl.to_owned()
            };
            if spelling.is_empty() || !spelling.is_ascii() {
                return false;
            }
            let mut next = vec![false; keys.len() + 1];
            for (i, &ok) in positions.iter().enumerate() {
                if ok {
                    for key in [&spelling[..1], spelling.as_str()] {
                        if keys[i..].starts_with(key) {
                            next[i + key.len()] = true;
                        }
                    }
                }
            }
            positions = next;
        }
        positions[keys.len()]
    }


    pub fn diagnose_reference(
        &self,
        target: &str,
        pinyin: &str,
        lex: &ReferenceLexicon,
        gate: &'static str,
    ) -> ReferenceDiagnosis {
        let rank = self
            .internal_sentence_candidates()
            .iter()
            .position(|c| c.display == target)
            .map(|i| i + 1);
        let (proposed, survived, loss) = self.decoder.reference_trace(target);
        let ids = nona_pinyin::syllable::encode_pinyin_sequence(pinyin).unwrap_or_default();
        let (graph_path, uncapped_path) = self.reference_graph(target, &ids, lex);
        let stage = if self
            .display_candidate(0)
            .is_some_and(|c| c.display == target)
        {
            "hit"
        } else if let Some(r) = rank {
            if r <= 8 {
                "E_ranking_in_top8"
            } else {
                "E_ranking_9_to_nbest"
            }
        } else if survived {
            "E_extraction"
        } else if proposed {
            "E_beam"
        } else if !target.chars().all(is_cjk) {
            "E_alignment"
        } else if !graph_path && !self.spelling_matches(pinyin, target.chars().count()) {
            "E_alignment"
        } else if graph_path {
            "E_proposal"
        } else {
            "E_graph"
        };
        ReferenceDiagnosis {
            stage,
            rank,
            proposed,
            survived,
            graph_path,
            uncapped_path,
            first_loss_col: if stage == "E_beam" { loss } else { None },
            proposal_reason: (stage == "E_proposal").then_some(if uncapped_path {
                "proposal_capped"
            } else {
                "char_missing"
            }),
            whole_phrase_in_lexicon: lex.base.contains(target),
            neural_gated_off_reason: gate,
        }
    }
}
