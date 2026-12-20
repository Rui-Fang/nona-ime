//! High-level IME session state machine coordinating decoding, candidate assembly,
//! `u`-mode Chaizi, English 26-key completion, OpenCC S2T/T2S, stroke filter, and learning.

use std::sync::Arc;
use nona_dict::NdictView;
use nona_lm::{LmState, NlmView};
use nona_pinyin::graph::SyllableLock;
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
            decode: DecodeConfig::default(),
        }
    }
}

/// Shared read-only mmap resources mounted into the engine.
pub struct EngineResources {
    pub base_dict: Arc<NdictView>,
    pub extra_dicts: Vec<(String, Arc<NdictView>, bool)>, // (id, view, enabled)
    pub lm: Arc<NlmView>,
    pub opencc: Option<Arc<OpenCcTable>>,
    pub chaizi: Option<Arc<ChaiziTable>>,
    pub stroke: Option<Arc<StrokeTable>>,
    pub english: Option<Arc<EnglishTable>>,
}

impl EngineResources {
    pub fn active_dicts(&self) -> Vec<&NdictView> {
        let mut v = Vec::with_capacity(1 + self.extra_dicts.len());
        v.push(self.base_dict.as_ref());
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
    /// Selected prefix segments within the current utterance (partial selection).
    committed_prefix: Vec<(String, SmallVec<[SyllableId; 6]>, u16)>, // (word, syls, input_end)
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
        !self.decoder.input().is_empty() || !self.raw_buffer.is_empty()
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
        let learning_disabled = !cfg.enable_learning;
        self.config = cfg;
        if learning_disabled {
            self.surrounding_word = None;
        }
        if mode_changed {
            self.reset();
        } else {
            self.refresh_outputs();
        }
    }

    pub fn set_surrounding_context(&mut self, text_before_cursor: &str) {
        if !self.config.enable_learning || text_before_cursor.is_empty() {
            self.surrounding_word = None;
            return;
        }
        // Extract trailing 1-3 CJK characters as transient LM prefix context
        let tail: String = text_before_cursor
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
        // Longest suffix present in LM vocab
        let chars: Vec<char> = tail.chars().collect();
        for start in 0..chars.len() {
            let slice: String = chars[start..].iter().collect();
            if self.resources.lm.word_id(&slice).is_some() {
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
        self.committed_prefix.clear();
        self.raw_buffer.clear();
        self.stroke_filter.clear();
        self.candidates.clear();
        self.preedit_spans.clear();
        self.t9_options.clear();
        self.revision = self.revision.wrapping_add(1);
    }

    fn initial_lm_state(&self) -> LmState {
        if let Some(ref w) = self.surrounding_word {
            if let Some(id) = self.resources.lm.word_id(w) {
                return LmState {
                    prev2: self.resources.lm.bos_id(),
                    prev1: id,
                };
            }
        }
        self.resources.lm.bos_state()
    }

    /// Handle a character input (T9 `'1'..='9'`, QWERTY/Shuangpin/English ASCII letter or `'`).
    pub fn push_char(&mut self, ch: char) {
        self.stroke_filter.clear();
        self.revision = self.revision.wrapping_add(1);

        // 1. English 26-key mode
        if self.config.input_mode == InputMode::EnglishQwerty {
            if ch.is_ascii_alphabetic() || ch == '\'' {
                self.raw_buffer.push(ch);
                self.refresh_english_outputs();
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
            if self.decoder.input().is_empty() && self.raw_buffer.is_empty() && ch == 'u' {
                self.raw_buffer.push('u');
                self.refresh_chaizi_outputs();
                return;
            }
            if self.raw_buffer.starts_with('u') {
                if ch.is_ascii_alphabetic() {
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

        if self.decoder.input().is_empty() {
            let bos = self.initial_lm_state();
            self.decoder
                .reset(decoder_mode_for(&self.config), bos, self.surrounding_word.clone());
        }
        let dicts = self.resources.active_dicts();
        let mut dcfg = self.config.decode;
        dcfg.fuzzy = self.config.fuzzy;
        self.decoder
            .push_char(norm_ch, &dicts, &self.resources.lm, &self.user, &dcfg);
        self.refresh_outputs();
    }

    /// Backspace one key (or one stroke digit if stroke filter active).
    pub fn backspace(&mut self) -> bool {
        if !self.stroke_filter.is_empty() {
            self.stroke_filter.pop();
            self.refresh_outputs();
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
        if !self.committed_prefix.is_empty() {
            self.committed_prefix.pop();
            self.revision = self.revision.wrapping_add(1);
            self.refresh_outputs();
            return true;
        }
        if self.decoder.input().is_empty() {
            return false;
        }
        let dicts = self.resources.active_dicts();
        let mut dcfg = self.config.decode;
        dcfg.fuzzy = self.config.fuzzy;
        let ok = self
            .decoder
            .pop_char(&dicts, &self.resources.lm, &self.user, &dcfg);
        self.revision = self.revision.wrapping_add(1);
        if self.decoder.input().is_empty() {
            self.reset();
        } else {
            self.refresh_outputs();
        }
        ok
    }

    pub fn push_stroke_filter(&mut self, stroke_digit: u8) {
        if (b'1'..=b'5').contains(&stroke_digit) && self.stroke_filter.len() < 12 {
            self.stroke_filter.push(stroke_digit);
            self.refresh_outputs();
        }
    }

    pub fn clear_stroke_filter(&mut self) {
        if !self.stroke_filter.is_empty() {
            self.stroke_filter.clear();
            self.refresh_outputs();
        }
    }

    pub fn lock_t9_syllable(&mut self, expected_rev: u64, begin: u16, end: u16, syl: SyllableId) -> bool {
        if expected_rev != 0 && expected_rev != self.revision {
            return false;
        }
        let dicts = self.resources.active_dicts();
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
        let dicts = self.resources.active_dicts();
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

        // Predictions or English or Chaizi or CustomPhrase/MixedEnglish commit immediately
        match item.source {
            CandidateSource::Prediction
            | CandidateSource::EnglishWord
            | CandidateSource::Chaizi
            | CandidateSource::CustomPhrase
            | CandidateSource::MixedEnglish => {
                let committed = item.display.clone();
                if self.config.enable_learning
                    && (item.source == CandidateSource::Chaizi || item.source == CandidateSource::Prediction)
                {
                    self.surrounding_word = Some(item.raw_simplified.clone());
                }
                self.reset();
                if self.config.enable_prediction && matches!(item.source, CandidateSource::Prediction | CandidateSource::Chaizi) {
                    self.populate_predictions();
                }
                self.pending_commit = Some(committed.clone());
                return Some(committed);
            }
            CandidateSource::Sentence | CandidateSource::PrefixWord => {}
        }

        let input_len = self.decoder.input().len() as u16;
        if item.consume_end >= input_len || item.source == CandidateSource::Sentence {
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
                self.surrounding_word = if last_word.is_empty() { None } else { Some(last_word) };
            } else {
                self.surrounding_word = None;
            }
            self.reset();
            if self.config.enable_prediction {
                self.populate_predictions();
            }
            self.pending_commit = Some(display.clone());
            Some(display)
        } else {
            // Partial selection: append to `committed_prefix` and refresh candidates from new frontier
            self.committed_prefix
                .push((item.raw_simplified, item.syllables, item.consume_end));
            self.stroke_filter.clear();
            self.revision = self.revision.wrapping_add(1);
            self.refresh_outputs();
            None
        }
    }

    /// Forget a candidate (by index) using its underlying Simplified text, removing personal words if applicable.
    pub fn forget_candidate(&mut self, idx: usize) -> bool {
        let Some(item) = self.candidates.get(idx).cloned() else {
            return false;
        };
        let py = item
            .syllables
            .iter()
            .map(|s| s.to_pinyin_string())
            .collect::<Vec<_>>()
            .join("'");
        let changed = if item.is_user_word {
            self.user.remove_user_word(&py, &item.raw_simplified)
        } else {
            self.user.forget_history_word(&item.raw_simplified)
        };
        if changed {
            self.revision = self.revision.wrapping_add(1);
            if self.is_composing() {
                self.refresh_outputs();
            } else if self.config.enable_prediction {
                self.populate_predictions();
            }
        }
        changed
    }

    pub fn commit_raw_input(&mut self) -> Option<String> {
        let raw = if !self.raw_buffer.is_empty() {
            self.raw_buffer.clone()
        } else if !self.decoder.input().is_empty() {
            self.decoder.input().to_string()
        } else {
            return None;
        };
        self.reset();
        self.pending_commit = Some(raw.clone());
        Some(raw)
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
                self.candidates.push(CandidateItem {
                    display,
                    raw_simplified: word.to_string(),
                    comment: code.to_string(),
                    source: CandidateSource::Chaizi,
                    consume_end: self.raw_buffer.len() as u16,
                    syllables: SmallVec::new(),
                    is_user_word: false,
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
                        segments: Vec::new(),
                    });
                }
            }
        }
    }

    fn populate_predictions(&mut self) {
        self.candidates.clear();
        let Some(ref prev) = self.surrounding_word else {
            return;
        };
        for w in self.resources.lm.predict_next(prev, 12) {
            let display = self.apply_opencc(w);
            self.candidates.push(CandidateItem {
                display,
                raw_simplified: w.to_string(),
                comment: String::new(),
                source: CandidateSource::Prediction,
                consume_end: 0,
                syllables: SmallVec::new(),
                is_user_word: false,
                segments: Vec::new(),
            });
        }
    }

    fn refresh_outputs(&mut self) {
        self.candidates.clear();
        self.preedit_spans.clear();
        self.t9_options.clear();

        let input = self.decoder.input().to_string();
        if input.is_empty() {
            return;
        }

        let frontier = self
            .committed_prefix
            .last()
            .map(|(_, _, end)| *end as usize)
            .unwrap_or(0);

        let nbest = self.decoder.nbest_sentences(&self.resources.lm, self.config.decode.nbest);
        let mut seen: FxHashSet<String> = FxHashSet::default();

        // 1. Build preedit spans (committed prefix + locked syllables + best-path pinyin segments)
        for (w, _, _) in &self.committed_prefix {
            self.preedit_spans.push(PreeditSpan {
                text: self.apply_opencc(w),
                locked: true,
            });
        }
        if let Some(best) = nbest.first() {
            let locks = self.decoder.locks();
            let bytes = input.as_bytes();
            let is_shuangpin = self.config.input_mode == InputMode::ChineseShuangpin;
            let is_t9 = self.config.input_mode == InputMode::ChineseT9;
            let mut covered_end = frontier;
            for seg in &best.segments {
                if (seg.start as usize) < frontier {
                    continue;
                }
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
                    let display = if is_shuangpin {
                        raw_py
                    } else {
                        let clamp = raw_py.len().min(consumed);
                        raw_py[..clamp].to_string()
                    };
                    let next_byte = (cur_byte + consumed).min(seg.end as usize);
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
        } else if frontier < input.len() {
            self.preedit_spans.push(PreeditSpan {
                text: input[frontier..].to_string(),
                locked: false,
            });
        }

        // 2. Custom phrases matching full input (only when no partial prefix has been committed)
        if frontier == 0 {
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
                if seen.insert(cp.value.clone()) {
                    self.candidates.push(CandidateItem {
                        display: cp.value.clone(),
                        raw_simplified: cp.value,
                        comment: String::new(),
                        source: CandidateSource::CustomPhrase,
                        consume_end: input.len() as u16,
                        syllables: SmallVec::new(),
                        is_user_word: true,
                        segments: Vec::new(),
                    });
                }
            }
        }

        // 3. Full N-best sentence candidates (only segments aligned at or after `frontier`)
        for path in &nbest {
            let mut rem_raw = String::new();
            let mut rem_syls = SmallVec::new();
            let mut rem_segs: Vec<DecodedSegment> = Vec::new();
            let mut expected_pos = frontier;
            let mut aligned = true;
            for seg in &path.segments {
                if (seg.end as usize) <= frontier {
                    continue;
                }
                if (seg.start as usize) < expected_pos {
                    aligned = false;
                    break;
                }
                rem_raw.push_str(&seg.word);
                rem_syls.extend_from_slice(&seg.syllables);
                rem_segs.push(seg.clone());
                expected_pos = seg.end as usize;
            }
            if aligned && !rem_raw.is_empty() && seen.insert(rem_raw.clone()) {
                let display = self.apply_opencc(&rem_raw);
                self.candidates.push(CandidateItem {
                    display,
                    raw_simplified: rem_raw,
                    comment: String::new(),
                    source: CandidateSource::Sentence,
                    consume_end: input.len() as u16,
                    syllables: rem_syls,
                    is_user_word: false,
                    segments: rem_segs,
                });
            }
        }

        // 4. Prefix words & single characters from `frontier` (frontier-aligned for expanded view & stroke filter)
        let prefix_cands = self
            .decoder
            .prefix_candidates_from(frontier, &self.resources.lm, 120);
        for (word, end_pos, _, syls, is_user) in prefix_cands {
            if seen.insert(word.clone()) {
                let display = self.apply_opencc(&word);
                self.candidates.push(CandidateItem {
                    display,
                    raw_simplified: word,
                    comment: String::new(),
                    source: CandidateSource::PrefixWord,
                    consume_end: end_pos,
                    syllables: syls,
                    is_user_word: is_user,
                    segments: Vec::new(),
                });
            }
        }

        // 5. Non-preemptive T9 Chinese-English mixed candidates (inserted after top-4 Chinese candidates)
        if self.config.input_mode == InputMode::ChineseT9
            && self.config.enable_t9_mixed_english
            && frontier == 0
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
                .unwrap_or(0)
                .max(frontier);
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
