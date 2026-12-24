//! High-level IME session state machine coordinating decoding, candidate assembly,
//! `u`-mode Chaizi, English 26-key completion, OpenCC S2T/T2S, stroke filter, and learning.

use std::sync::Arc;
use nona_dict::NdictView;
use nona_lm::{LmState, NlmView};
use nona_nn::NnlmView;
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
            decode: DecodeConfig::default(),
        }
    }
}

/// Shared read-only mmap resources mounted into the engine.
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

pub struct NonaSession {
    pub resources: EngineResources,
    pub user: UserStore,
    pub config: EngineConfig,
    decoder: IncrementalDecoder,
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
    /// Transient surrounding context word before cursor (cleared in sensitive fields).
    surrounding_word: Option<String>,
    /// Cached candidates for the current state.
    candidates: Vec<CandidateItem>,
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
            decoder: IncrementalDecoder::new(dmode, bos),
            full_input: String::new(),
            full_alts: Vec::new(),
            committed_prefix: Vec::new(),
            raw_buffer: String::new(),
            stroke_filter: Vec::new(),
            surrounding_word: None,
            candidates: Vec::new(),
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

    pub fn candidates(&self) -> &[CandidateItem] {
        &self.candidates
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
        let opencc_changed = cfg.opencc_mode != self.config.opencc_mode;
        let had_predictions = !self.is_composing() && !self.candidates.is_empty();
        self.config = cfg;
        if mode_changed {
            self.reset();
        } else if self.is_composing() {
            if (fuzzy_changed || opencc_changed) && !self.decoder.input().is_empty() {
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
            if self.config.enable_prediction {
                self.populate_predictions();
            } else {
                self.candidates.clear();
            }
        }
    }

    pub fn set_surrounding_context(&mut self, text_before_cursor: &str) {
        if text_before_cursor.is_empty() {
            self.surrounding_word = None;
            return;
        }
        // Extract trailing 1-4 CJK characters as transient LM prefix context (works even when learning is off;
        // convert Traditional surrounding context to Simplified via OpenCC T2S before looking up base.nlm).
        let raw_tail: String = text_before_cursor
            .chars()
            .rev()
            .take_while(|c| is_cjk(*c))
            .take(4)
            .collect::<Vec<_>>()
            .into_iter()
            .rev()
            .collect();
        if raw_tail.is_empty() {
            self.surrounding_word = None;
            return;
        }
        let tail = if let Some(ref occ) = self.resources.opencc {
            occ.convert(&raw_tail, OpenCcMode::T2S)
        } else {
            raw_tail
        };
        // Longest suffix present in LM vocab (or user bigram history)
        let chars: Vec<char> = tail.chars().collect();
        for start in 0..chars.len() {
            let slice: String = chars[start..].iter().collect();
            if self.resources.lm.word_id(&slice).is_some()
                || !self.user.predict_next_words(&slice, 1).is_empty()
            {
                self.surrounding_word = Some(slice);
                return;
            }
        }
        self.surrounding_word = None;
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
                self.pending_commit = Some(out);
                self.candidates.clear();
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
        self.refresh_outputs();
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
        let item = self.candidates.get(idx)?.clone();

        // Predictions, English, Chaizi, CustomPhrase, MixedEnglish commit immediately
        match item.source {
            CandidateSource::Prediction
            | CandidateSource::EnglishWord
            | CandidateSource::Chaizi
            | CandidateSource::CustomPhrase
            | CandidateSource::MixedEnglish => {
                let committed = item.display.clone();
                let triggers_predict = matches!(
                    item.source,
                    CandidateSource::Prediction | CandidateSource::Chaizi | CandidateSource::CustomPhrase
                );
                if item.source == CandidateSource::Prediction && self.config.enable_learning {
                    if let Some(prev) = self.surrounding_word.clone() {
                        if !prev.is_empty() && !item.raw_simplified.is_empty() {
                            self.user.learn_bigram(&prev, &item.raw_simplified, now_ms);
                        }
                    }
                }
                if triggers_predict {
                    self.set_surrounding_context(&item.raw_simplified);
                }
                self.reset();
                if self.config.enable_prediction && triggers_predict {
                    self.populate_predictions();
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
            if self.config.enable_learning {
                if let (Some(prev), Some((first_w, _, _))) =
                    (self.surrounding_word.clone(), learn_segs.first())
                {
                    if !prev.is_empty() && !first_w.is_empty() {
                        self.user.learn_bigram(&prev, first_w, now_ms);
                    }
                }
                self.user.learn_sentence(&learn_segs, now_ms);
                // Coin manually assembled multi-part phrases (2..=8 chars) into UserDict
                let char_cnt = full_raw.chars().count();
                if had_prefix && (2..=8).contains(&char_cnt) && !full_syls.is_empty() {
                    let full_py = full_syls
                        .iter()
                        .map(|s| s.to_pinyin_string())
                        .collect::<Vec<_>>()
                        .join("'");
                    let _ = self.user.add_user_word(&full_py, &full_raw, now_ms);
                }
            }
            // Prefer full committed phrase (<=4 chars) as surrounding context if known to LM/user,
            // falling back to the final segment so next-word prediction sees "你好" instead of just "好".
            let next_ctx = if (2..=4).contains(&full_raw.chars().count())
                && (self.resources.lm.word_id(&full_raw).is_some()
                    || !self.user.predict_next_words(&full_raw, 1).is_empty())
            {
                full_raw.clone()
            } else {
                last_word
            };
            // Keep transient surrounding word for static LM next-word prediction even if learning is disabled
            self.surrounding_word = if next_ctx.is_empty() { None } else { Some(next_ctx) };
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
        let Some(item) = self.candidates.get(idx).cloned() else {
            return false;
        };
        let mut changed = false;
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
    }

    fn refresh_english_outputs(&mut self) {
        self.candidates.clear();
        self.t9_options.clear();
        self.preedit_spans = vec![PreeditSpan {
            text: self.raw_buffer.clone(),
            locked: false,
        }];
        if !self.config.enable_english_completion || self.raw_buffer.is_empty() {
            return;
        }
        // Always offer literal typed word first
        let mut seen = FxHashSet::default();
        seen.insert(self.raw_buffer.clone());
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
        if let Some(ref en) = self.resources.english {
            for w in en.complete_prefix(&self.raw_buffer, 24) {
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
        }
    }

    fn populate_predictions(&mut self) {
        self.candidates.clear();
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
    /// Gated strictly to multi-char sentences (`char_len >= 5`, >= 2 full-span sentence hypotheses)
    /// so short 1-4 char words, standalone OOV terms, custom phrases, and short T9 abbreviations
    /// keep instant zero-latency Phase 1 ranking untouched.
    pub fn prepare_neural_rescore(&self, expected_rev: u64) -> Option<RescoreJob> {
        if !self.config.enable_neural_rescore {
            return None;
        }
        let nnlm = self.resources.nnlm.as_ref()?.clone();
        if expected_rev != 0 && self.revision != expected_rev {
            return None;
        }
        if !self.is_composing() || !self.raw_buffer.is_empty() || !self.stroke_filter.is_empty() {
            return None;
        }
        let first = self.candidates.first()?;
        if first.source != CandidateSource::Sentence || first.is_user_word {
            return None;
        }
        // On exact-syllable QWERTY/Shuangpin, preserve single whole-phrase lexical entries (e.g. OOV entities/idioms)
        if self.config.input_mode != InputMode::ChineseT9 && first.segments.len() <= 1 {
            return None;
        }
        if first.raw_simplified.chars().count() < 5 {
            return None;
        }
        let target_end = first.consume_end;
        let mut indices = Vec::with_capacity(8);
        let mut texts = Vec::with_capacity(8);
        for (i, c) in self.candidates.iter().enumerate() {
            if c.source == CandidateSource::Sentence && c.consume_end == target_end {
                indices.push(i);
                texts.push(c.raw_simplified.clone());
                if indices.len() >= 8 {
                    break;
                }
            }
        }
        if indices.len() < 2 {
            return None;
        }
        let mut context = String::new();
        if let Some(ref sw) = self.surrounding_word {
            context.push_str(sw);
        }
        for (w, _, _) in &self.committed_prefix {
            context.push_str(w);
        }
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
        const NEURAL_BETA_Q1000: f64 = 700.0; // 0.70 unified fusion weight on log10 scale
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
            let fused = (item.score_q1000 as f64) + NEURAL_BETA_Q1000 * (nn_lp as f64);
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
        true
    }

    /// Synchronous neural rescore helper (used by CLI benchmark and tests).
    pub fn rescore_sync(&mut self) -> bool {
        let Some(job) = self.prepare_neural_rescore(0) else {
            return false;
        };
        let refs: Vec<&str> = job.texts.iter().map(|s| s.as_str()).collect();
        let scores = job.nnlm.score_candidates(&job.context, &refs);
        self.apply_neural_rescore(job.revision, &job.indices, &scores)
    }

    fn refresh_outputs(&mut self) {
        self.candidates.clear();
        self.preedit_spans.clear();
        self.t9_options.clear();

        let input = self.decoder.input().to_string();
        if input.is_empty() {
            return;
        }
        let has_committed_prefix = !self.committed_prefix.is_empty();

        let nbest = self
            .decoder
            .nbest_sentences(&self.resources.lm, &self.user, self.config.decode.nbest);
        let mut seen: FxHashSet<String> = FxHashSet::default();
        let mut seen_display: FxHashSet<String> = FxHashSet::default();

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
                if seen.insert(cp.value.clone()) && seen_display.insert(display.clone()) {
                    self.candidates.push(CandidateItem {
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

        // 3. Full N-best sentence candidates with Mozc-style Multi-Channel Rewriter:
        //    (a) Prefix diversity cap inside Top-5: prevent 3+ multi-segment variants with identical
        //        first word (e.g. `我也/我在/我想/我要/我有`) from crowding out distinct words/segmentations;
        //    (b) T9 2-4 digit unlocked short-input channel: when exact single-char homophones dominate
        //        the top slots (`你/米/拟/密/谜`), surface top 2 whole-word pure-abbrev words (`你好`, `现在`)
        //        within slots #2..#4 while preserving #1 unchanged.
        let mut sentence_items: Vec<CandidateItem> = Vec::with_capacity(nbest.len());
        for path in &nbest {
            if !path.sentence.is_empty() {
                let display = self.apply_opencc(&path.sentence);
                if seen.insert(path.sentence.clone()) && seen_display.insert(display.clone()) {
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
                    if seen.insert(path.sentence.clone()) && seen_display.insert(display.clone()) {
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
        self.candidates.extend(sentence_items);

        // 4. Prefix words & ALL single characters from decoder start (0) without frame_size truncation
        let dicts = self.resources.active_dicts_for(self.config.opencc_mode);
        let prefix_cands = self.decoder.prefix_candidates_from(
            0,
            &dicts,
            &self.resources.lm,
            &self.user,
            usize::MAX,
        );
        for (word, end_pos, p_score, syls, is_user) in prefix_cands {
            let display = self.apply_opencc(&word);
            if seen.insert(word.clone()) && seen_display.insert(display.clone()) {
                self.candidates.push(CandidateItem {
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

        // 5. Non-preemptive T9 Chinese-English mixed candidates (inserted after top-4 Chinese candidates)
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
                        if seen.insert(w.to_string()) {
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
                }
            }
        }

        // 6. Apply active stroke filter to candidate first character
        if !self.stroke_filter.is_empty() {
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
    }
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
    let is_whole_pure_abbrev = |c: &CandidateItem| -> bool {
        c.segments.len() == 1
            && c.segments[0].syl_lens.len() >= 2
            && c.segments[0].syl_lens.iter().all(|&l| l == 1)
    };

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

    fn make_mini_resources() -> EngineResources {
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
        let tmp = std::env::temp_dir().join("nona_engine_regional_test.arpa");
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
}
