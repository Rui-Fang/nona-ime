//! Mutable personal dictionary, bounded HistoryBigram with symmetric BOS/EOS accounting,
//! custom phrases with lazy T9 indexing, 30-day learning log, and append-only WAL persistence.

use std::collections::VecDeque;
use std::fs::{File, OpenOptions};
use std::io::{BufRead, BufReader, Write};
use std::path::{Path, PathBuf};
use nona_lm::NlmView;
use nona_pinyin::syllable::encode_pinyin_sequence;
use nona_pinyin::{pinyin_to_t9_digits, SyllableId};
use rustc_hash::{FxHashMap, FxHashSet};
use thiserror::Error;

const MAX_HISTORY_SENTENCES: usize = 16_384;
const THIRTY_DAYS_MS: i64 = 30 * 24 * 3600 * 1000;
const WAL_COMPACT_THRESHOLD: usize = 512;

#[derive(Debug, Error)]
pub enum UserError {
    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),
    #[error("invalid pinyin or word")]
    InvalidInput,
}

#[derive(Clone, Debug)]
pub struct UserDictEntry {
    pub word: String,
    pub pinyin: String,
    pub syllables: Vec<SyllableId>,
    pub t9_digits: String,
    pub frequency: u32,
    pub is_user_word: bool,
    pub score_boost_q1000: i32,
    pub last_used_ms: i64,
}

#[derive(Clone, Debug, Default)]
pub struct LearningStats {
    pub total_user_words: u32,
    pub total_boosted_words: u32,
    pub count_1h: u32,
    pub count_24h: u32,
    pub count_7d: u32,
}

#[derive(Clone, Debug, Default)]
pub struct UserDictSnapshot {
    pub entries: Vec<UserDictEntry>,
    pub stats: LearningStats,
}

#[derive(Clone, Debug)]
pub struct CustomPhrase {
    pub key: String,
    pub value: String,
    pub order: i32,
    pub enabled: bool,
}

#[derive(Clone, Debug)]
struct LearningRecord {
    pinyin: String,
    word: String,
    first_ms: i64,
    last_ms: i64,
}

/// Bounded user language model + personal dictionary + custom phrases + append-only WAL.
pub struct UserStore {
    dir: Option<PathBuf>,
    /// Coined / personal words keyed by `(syllables, word)` -> `pinyin_string`.
    user_words: FxHashMap<(Vec<SyllableId>, String), String>,
    /// Index: syllable sequence -> words in `user_words`.
    user_by_syls: FxHashMap<Vec<SyllableId>, Vec<String>>,
    /// Prefix set of syllable sequences in `user_words` (enables fast multi-syllable stepping in all modes).
    user_syl_prefixes: FxHashSet<Vec<SyllableId>>,
    /// Index: T9 digits -> `(syllables, word)` in `user_words`.
    user_by_t9: FxHashMap<String, Vec<(Vec<SyllableId>, String)>>,

    /// Bounded FIFO of learned sentences for HistoryBigram eviction & forget.
    history_ring: VecDeque<Vec<String>>,
    /// Unigram counts (includes `"<s>"` and `"</s>"`, always symmetrically decremented).
    unigram_freq: FxHashMap<String, u32>,
    unigram_total: u64,
    /// Bigram counts `(w1, w2) -> freq`.
    bigram_freq: FxHashMap<(String, String), u32>,
    /// Last known pinyin for boosted system words.
    word_pinyin_hint: FxHashMap<String, String>,

    /// 30-day learning log with O(1) index `(pinyin, word) -> record`.
    learning_log: FxHashMap<(String, String), LearningRecord>,

    /// Custom phrases with lazy T9 index.
    custom_phrases: Vec<CustomPhrase>,
    custom_t9_index: FxHashMap<String, Vec<usize>>,
    custom_t9_dirty: bool,

    /// Revision counter for hotword caching & WAL compaction tracking.
    revision: u64,
    hotwords_cache_rev: u64,
    hotwords_cache_max_req: usize,
    hotwords_cache: Vec<String>,
    wal_ops_since_compact: usize,
    needs_compact: bool,
}

impl Default for UserStore {
    fn default() -> Self {
        Self::new_in_memory()
    }
}

impl UserStore {
    pub fn new_in_memory() -> Self {
        Self {
            dir: None,
            user_words: FxHashMap::default(),
            user_by_syls: FxHashMap::default(),
            user_syl_prefixes: FxHashSet::default(),
            user_by_t9: FxHashMap::default(),
            history_ring: VecDeque::new(),
            unigram_freq: FxHashMap::default(),
            unigram_total: 0,
            bigram_freq: FxHashMap::default(),
            word_pinyin_hint: FxHashMap::default(),
            learning_log: FxHashMap::default(),
            custom_phrases: Vec::new(),
            custom_t9_index: FxHashMap::default(),
            custom_t9_dirty: true,
            revision: 1,
            hotwords_cache_rev: 0,
            hotwords_cache_max_req: 0,
            hotwords_cache: Vec::new(),
            wal_ops_since_compact: 0,
            needs_compact: false,
        }
    }

    pub fn open(dir: impl AsRef<Path>) -> Result<Self, UserError> {
        let dir = dir.as_ref().to_path_buf();
        std::fs::create_dir_all(&dir)?;
        let mut store = Self::new_in_memory();
        store.dir = Some(dir.clone());
        store.load_snapshot()?;
        store.replay_wal()?;
        Ok(store)
    }

    #[inline]
    pub fn revision(&self) -> u64 {
        self.revision
    }

    fn bump_rev(&mut self) {
        self.revision = self.revision.wrapping_add(1);
    }

    /// Add or update a personal word in `UserDict`.
    pub fn add_user_word(
        &mut self,
        pinyin: &str,
        word: &str,
        now_ms: i64,
    ) -> Result<(), UserError> {
        if word.is_empty() || word.chars().any(|c| c == '\t' || c == '\n' || c == '\r') {
            return Err(UserError::InvalidInput);
        }
        let syls = encode_pinyin_sequence(pinyin).ok_or(UserError::InvalidInput)?;
        let canon_py = syls
            .iter()
            .map(|s| s.to_pinyin_string())
            .collect::<Vec<_>>()
            .join("'");
        self.insert_user_word_mem(syls, canon_py.clone(), word.to_string());
        self.record_learning_timestamp(&canon_py, word, now_ms, false);
        self.append_wal_line(&format!("U\t{canon_py}\t{word}\t{now_ms}"))?;
        self.bump_rev();
        Ok(())
    }

    fn insert_user_word_mem(&mut self, syls: Vec<SyllableId>, canon_py: String, word: String) {
        let key = (syls.clone(), word.clone());
        if self.user_words.contains_key(&key) {
            return;
        }
        let mut t9 = String::new();
        for &s in &syls {
            t9.push_str(&pinyin_to_t9_digits(&s.to_pinyin_string()));
        }
        self.user_words.insert(key, canon_py.clone());
        for prefix_len in 1..=syls.len() {
            self.user_syl_prefixes.insert(syls[..prefix_len].to_vec());
        }
        self.user_by_syls.entry(syls.clone()).or_default().push(word.clone());
        self.user_by_t9.entry(t9).or_default().push((syls, word.clone()));
        self.word_pinyin_hint.entry(word).or_insert(canon_py);
    }

    /// Learn a committed sentence (`[(word, pinyin)]`) into `HistoryBigram` (and `UserDict` if `coined`).
    pub fn learn_sentence(
        &mut self,
        segments: &[(String, String, bool)], // (word, pinyin, is_new_coined_word)
        now_ms: i64,
    ) {
        if segments.is_empty() {
            return;
        }
        let mut words = Vec::with_capacity(segments.len());
        let mut coined_wal_lines: Vec<String> = Vec::new();
        for (word, py, is_coined) in segments {
            if word.is_empty() || word.chars().any(|c| c == '\t' || c == '\n' || c == '\r') {
                continue;
            }
            let existed_before = self.unigram_freq.get(word).copied().unwrap_or(0) > 0;
            if *is_coined {
                if let Some(syls) = encode_pinyin_sequence(py) {
                    let canon_py = syls
                        .iter()
                        .map(|s| s.to_pinyin_string())
                        .collect::<Vec<_>>()
                        .join("'");
                    let is_new = !self.user_words.contains_key(&(syls.clone(), word.clone()));
                    self.insert_user_word_mem(syls, canon_py.clone(), word.clone());
                    self.record_learning_timestamp(&canon_py, word, now_ms, existed_before);
                    if is_new {
                        coined_wal_lines.push(format!("U\t{canon_py}\t{word}\t{now_ms}"));
                    }
                }
            } else if !py.is_empty() {
                self.word_pinyin_hint.insert(word.clone(), py.clone());
                self.record_learning_timestamp(py, word, now_ms, existed_before);
            }
            words.push(word.clone());
        }
        if words.is_empty() {
            return;
        }
        for wal_line in coined_wal_lines {
            let _ = self.append_wal_line(&wal_line);
        }
        self.add_history_sentence_mem(words.clone());
        let joined = words.join(" ");
        let py_joined: String = segments
            .iter()
            .filter(|(w, _, _)| !w.is_empty() && !w.chars().any(|c| c == '\t' || c == '\n' || c == '\r'))
            .map(|(_, py, _)| py.as_str())
            .collect::<Vec<_>>()
            .join(" ");
        let _ = self.append_wal_line(&format!("L\t{now_ms}\t{joined}\t{py_joined}"));
        self.bump_rev();
    }

    fn record_learning_timestamp(
        &mut self,
        pinyin: &str,
        word: &str,
        now_ms: i64,
        existed_in_history_before: bool,
    ) {
        let key = (pinyin.to_string(), word.to_string());
        self.learning_log
            .entry(key)
            .and_modify(|r| {
                r.last_ms = now_ms;
            })
            .or_insert_with(|| LearningRecord {
                pinyin: pinyin.to_string(),
                word: word.to_string(),
                // Preserve lifetime words whose original entry aged out of the 30-day rolling log (`first_ms = 0`)
                first_ms: if existed_in_history_before { 0 } else { now_ms },
                last_ms: now_ms,
            });
    }

    fn add_history_sentence_mem(&mut self, sentence: Vec<String>) {
        if self.history_ring.len() >= MAX_HISTORY_SENTENCES {
            if let Some(evicted) = self.history_ring.pop_front() {
                self.decrement_sentence_counts(&evicted);
            }
        }
        self.increment_sentence_counts(&sentence);
        self.history_ring.push_back(sentence);
    }

    /// Predict next words following `prev` from user bigram history (highest count first).
    pub fn predict_next_words(&self, prev: &str, limit: usize) -> Vec<String> {
        if prev.is_empty() || limit == 0 || self.bigram_freq.is_empty() {
            return Vec::new();
        }
        let mut hits: Vec<(&str, u32)> = self
            .bigram_freq
            .iter()
            .filter_map(|((p, next), &cnt)| {
                if p == prev && next != "</s>" && next != "<s>" && cnt > 0 {
                    Some((next.as_str(), cnt))
                } else {
                    None
                }
            })
            .collect();
        hits.sort_unstable_by(|a, b| b.1.cmp(&a.1).then_with(|| a.0.cmp(b.0)));
        hits.into_iter().take(limit).map(|(w, _)| w.to_string()).collect()
    }

    fn increment_sentence_counts(&mut self, sentence: &[String]) {
        if sentence.is_empty() {
            return;
        }
        *self.unigram_freq.entry("<s>".to_string()).or_insert(0) += 1;
        *self.unigram_freq.entry("</s>".to_string()).or_insert(0) += 1;
        self.unigram_total += 2;

        let mut prev = "<s>".to_string();
        for w in sentence {
            *self.unigram_freq.entry(w.clone()).or_insert(0) += 1;
            self.unigram_total += 1;
            *self.bigram_freq.entry((prev, w.clone())).or_insert(0) += 1;
            prev = w.clone();
        }
        *self.bigram_freq.entry((prev, "</s>".to_string())).or_insert(0) += 1;
    }

    fn decrement_sentence_counts(&mut self, sentence: &[String]) {
        if sentence.is_empty() {
            return;
        }
        let dec_uni = |map: &mut FxHashMap<String, u32>, total: &mut u64, key: &str| {
            if let Some(c) = map.get_mut(key) {
                if *c > 1 {
                    *c -= 1;
                } else {
                    map.remove(key);
                }
                *total = total.saturating_sub(1);
            }
        };
        let dec_bi = |map: &mut FxHashMap<(String, String), u32>, a: &str, b: &str| {
            let k = (a.to_string(), b.to_string());
            if let Some(c) = map.get_mut(&k) {
                if *c > 1 {
                    *c -= 1;
                } else {
                    map.remove(&k);
                }
            }
        };

        // Symmetric decrement of BOS/EOS markers (fixes libime P1-2 leak)
        dec_uni(&mut self.unigram_freq, &mut self.unigram_total, "<s>");
        dec_uni(&mut self.unigram_freq, &mut self.unigram_total, "</s>");

        let mut prev = "<s>";
        for w in sentence {
            dec_uni(&mut self.unigram_freq, &mut self.unigram_total, w);
            dec_bi(&mut self.bigram_freq, prev, w);
            prev = w.as_str();
        }
        dec_bi(&mut self.bigram_freq, prev, "</s>");
    }

    /// Forget all occurrences of `word` from `HistoryBigram` and clean matching `learning_log`.
    fn forget_history_word_mem(&mut self, word: &str) -> bool {
        let mut removed_any = false;
        let mut kept = VecDeque::with_capacity(self.history_ring.len());
        while let Some(sent) = self.history_ring.pop_front() {
            if sent.iter().any(|w| w == word) {
                self.decrement_sentence_counts(&sent);
                removed_any = true;
            } else {
                kept.push_back(sent);
            }
        }
        self.history_ring = kept;
        self.learning_log.retain(|(_, w), _| w != word);
        removed_any
    }

    pub fn forget_history_word(&mut self, word: &str) -> bool {
        let removed_any = self.forget_history_word_mem(word);
        if removed_any {
            let _ = self.append_wal_line(&format!("F\t{word}"));
            self.bump_rev();
        }
        removed_any
    }

    fn remove_user_word_mem(&mut self, pinyin: &str, word: &str) -> bool {
        let mut removed = false;
        if let Some(syls) = encode_pinyin_sequence(pinyin) {
            if self.user_words.remove(&(syls.clone(), word.to_string())).is_some() {
                removed = true;
                self.rebuild_user_indices();
            }
        } else {
            let before = self.user_words.len();
            self.user_words.retain(|(_, w), _| w != word);
            if self.user_words.len() != before {
                removed = true;
                self.rebuild_user_indices();
            }
        }
        let forgot = self.forget_history_word_mem(word);
        removed || forgot
    }

    /// Remove a personal word from `UserDict` AND forget its history.
    pub fn remove_user_word(&mut self, pinyin: &str, word: &str) -> bool {
        let changed = self.remove_user_word_mem(pinyin, word);
        if changed {
            let _ = self.append_wal_line(&format!("D\t{pinyin}\t{word}"));
            self.bump_rev();
        }
        changed
    }

    /// Clear recent learning entries whose `first_ms >= cutoff_ms` (preserving pre-existing lifetime words where `first_ms == 0`).
    pub fn clear_recent_learning(&mut self, cutoff_ms: i64) -> usize {
        let mut to_remove: Vec<(String, String)> = Vec::new();
        for (k, rec) in &self.learning_log {
            if rec.first_ms >= cutoff_ms {
                to_remove.push(k.clone());
            }
        }
        let count = to_remove.len();
        for (py, word) in to_remove {
            self.remove_user_word(&py, &word);
        }
        count
    }

    /// Clear all personal words (`UserDict`), forgetting coined words from `HistoryBigram` so they do not reappear as Boosted.
    pub fn clear_user_dict(&mut self, is_in_system_dict: impl Fn(&str) -> bool) {
        let coined: Vec<String> = self
            .user_words
            .keys()
            .map(|(_, w)| w.clone())
            .filter(|w| !is_in_system_dict(w))
            .collect();
        self.user_words.clear();
        self.user_by_syls.clear();
        self.user_syl_prefixes.clear();
        self.user_by_t9.clear();
        for w in coined {
            self.forget_history_word_mem(&w);
        }
        self.needs_compact = true;
        let _ = self.compact_snapshot();
        self.bump_rev();
    }

    pub fn clear_user_history(&mut self) {
        self.history_ring.clear();
        self.unigram_freq.clear();
        self.unigram_total = 0;
        self.bigram_freq.clear();
        self.learning_log.clear();
        self.needs_compact = true;
        let _ = self.compact_snapshot();
        self.bump_rev();
    }

    fn rebuild_user_indices(&mut self) {
        self.user_by_syls.clear();
        self.user_syl_prefixes.clear();
        self.user_by_t9.clear();
        for (syls, word) in self.user_words.keys() {
            for prefix_len in 1..=syls.len() {
                self.user_syl_prefixes.insert(syls[..prefix_len].to_vec());
            }
            self.user_by_syls.entry(syls.clone()).or_default().push(word.clone());
            let mut t9 = String::new();
            for &s in syls {
                t9.push_str(&pinyin_to_t9_digits(&s.to_pinyin_string()));
            }
            self.user_by_t9
                .entry(t9)
                .or_default()
                .push((syls.clone(), word.clone()));
        }
    }

    /// Compute interpolated user-model log10*1000 score boost for `(prev_word, word)` relative to base `NlmView`.
    #[inline]
    pub fn score_boost_q1000(&self, lm: &NlmView, prev_word: Option<&str>, word: &str) -> i32 {
        let uni_c = self.unigram_freq.get(word).copied().unwrap_or(0);
        if uni_c == 0 || self.unigram_total == 0 {
            return 0;
        }
        let base_p = lm
            .word_id(word)
            .map(|id| lm.unigram_score(id) as f64 / 1000.0)
            .unwrap_or(-6.2);
        let base_prob = 10f64.powf(base_p);

        // User smoothed unigram + optional bigram interpolation (lambda = 0.25)
        let mut user_prob = (uni_c as f64) / (self.unigram_total as f64 + 100.0);
        if let Some(prev) = prev_word {
            let prev_c = self.unigram_freq.get(prev).copied().unwrap_or(0);
            if prev_c > 0 {
                let bi_c = self
                    .bigram_freq
                    .get(&(prev.to_string(), word.to_string()))
                    .copied()
                    .unwrap_or(0);
                if bi_c > 0 {
                    user_prob = 0.7 * (bi_c as f64 / (prev_c as f64 + 5.0)) + 0.3 * user_prob;
                }
            }
        }
        let interp = 0.75 * base_prob + 0.25 * user_prob;
        let delta = (interp.log10() - base_p) * 1000.0;
        (delta.round() as i32).clamp(0, 4500)
    }

    /// Check whether any personal word exists.
    #[inline]
    pub fn has_user_words(&self) -> bool {
        !self.user_words.is_empty()
    }

    /// Check whether `prefix` is a valid syllable prefix of at least one personal word.
    #[inline]
    pub fn has_user_syllable_prefix(&self, prefix: &[SyllableId]) -> bool {
        self.user_syl_prefixes.contains(prefix)
    }

    /// Lookup personal words matching exact syllable sequence.
    pub fn lookup_user_syllables(&self, syls: &[SyllableId]) -> &[String] {
        self.user_by_syls.get(syls).map(|v| v.as_slice()).unwrap_or(&[])
    }

    /// Lookup personal words matching exact T9 digit sequence.
    pub fn lookup_user_t9(&self, digits: &str) -> &[(Vec<SyllableId>, String)] {
        self.user_by_t9.get(digits).map(|v| v.as_slice()).unwrap_or(&[])
    }

    /// Custom phrases management (lazy T9 index rebuilt only on T9 query).
    pub fn set_custom_phrases(&mut self, phrases: Vec<CustomPhrase>) {
        self.custom_phrases = phrases
            .into_iter()
            .filter_map(|mut p| {
                p.key = p
                    .key
                    .chars()
                    .filter(|c| !c.is_whitespace() && *c != '\t' && *c != '\n' && *c != '\r')
                    .collect::<String>()
                    .to_ascii_lowercase();
                if p.key.is_empty() || p.value.is_empty() {
                    None
                } else {
                    Some(p)
                }
            })
            .collect();
        self.custom_t9_dirty = true;
        self.bump_rev();
        let _ = self.save_custom_phrases();
    }

    pub fn custom_phrases(&self) -> &[CustomPhrase] {
        &self.custom_phrases
    }

    pub fn lookup_custom_phrase_qwerty(&self, key: &str) -> Vec<&CustomPhrase> {
        let mut out: Vec<&CustomPhrase> = self
            .custom_phrases
            .iter()
            .filter(|p| p.enabled && p.key.eq_ignore_ascii_case(key))
            .collect();
        out.sort_by_key(|p| p.order);
        out
    }

    pub fn lookup_custom_phrase_t9(&mut self, digits: &str) -> Vec<CustomPhrase> {
        if self.custom_t9_dirty {
            self.custom_t9_index.clear();
            for (idx, p) in self.custom_phrases.iter().enumerate() {
                if !p.enabled {
                    continue;
                }
                let d = pinyin_to_t9_digits(&p.key);
                if !d.is_empty() {
                    self.custom_t9_index.entry(d).or_default().push(idx);
                }
            }
            for v in self.custom_t9_index.values_mut() {
                v.sort_by_key(|&i| self.custom_phrases[i].order);
            }
            self.custom_t9_dirty = false;
        }
        self.custom_t9_index
            .get(digits)
            .map(|idxs| idxs.iter().map(|&i| self.custom_phrases[i].clone()).collect())
            .unwrap_or_default()
    }

    /// Single-pass Personal Dictionary snapshot (Personal + Boosted system words + time-window stats).
    pub fn snapshot(&self, lm: &NlmView, now_ms: i64) -> UserDictSnapshot {
        let cutoff_1h = now_ms - 3_600_000;
        let cutoff_24h = now_ms - 86_400_000;
        let cutoff_7d = now_ms - 7 * 86_400_000;

        let mut seen_words: FxHashSet<&str> = FxHashSet::default();
        let mut entries = Vec::with_capacity(self.user_words.len() + self.unigram_freq.len().min(2000));
        let mut stats = LearningStats::default();

        let last_used_for = |py: &str, w: &str| -> i64 {
            self.learning_log
                .get(&(py.to_string(), w.to_string()))
                .map(|r| r.last_ms)
                .unwrap_or(0)
        };

        // 1. Personal words
        for ((syls, word), py) in &self.user_words {
            seen_words.insert(word.as_str());
            let freq = self.unigram_freq.get(word).copied().unwrap_or(0);
            let boost = self.score_boost_q1000(lm, None, word);
            let last_ms = last_used_for(py, word);
            let mut t9 = String::new();
            for &s in syls {
                t9.push_str(&pinyin_to_t9_digits(&s.to_pinyin_string()));
            }
            stats.total_user_words += 1;
            entries.push(UserDictEntry {
                word: word.clone(),
                pinyin: py.clone(),
                syllables: syls.clone(),
                t9_digits: t9,
                frequency: freq,
                is_user_word: true,
                score_boost_q1000: boost,
                last_used_ms: last_ms,
            });
        }

        // 2. Boosted system words from HistoryBigram (not already in UserDict)
        for (word, &freq) in &self.unigram_freq {
            if word == "<s>" || word == "</s>" || seen_words.contains(word.as_str()) {
                continue;
            }
            let boost = self.score_boost_q1000(lm, None, word);
            let py = self.word_pinyin_hint.get(word).cloned().unwrap_or_default();
            let last_ms = last_used_for(&py, word);
            stats.total_boosted_words += 1;
            entries.push(UserDictEntry {
                word: word.clone(),
                pinyin: py,
                syllables: Vec::new(),
                t9_digits: String::new(),
                frequency: freq,
                is_user_word: false,
                score_boost_q1000: boost,
                last_used_ms: last_ms,
            });
        }

        // 3. Time-window stats from learning_log
        for rec in self.learning_log.values() {
            if rec.first_ms > 0 {
                if rec.first_ms >= cutoff_1h {
                    stats.count_1h += 1;
                }
                if rec.first_ms >= cutoff_24h {
                    stats.count_24h += 1;
                }
                if rec.first_ms >= cutoff_7d {
                    stats.count_7d += 1;
                }
            }
        }

        entries.sort_unstable_by(|a, b| {
            b.score_boost_q1000
                .cmp(&a.score_boost_q1000)
                .then_with(|| b.frequency.cmp(&a.frequency))
                .then_with(|| b.last_used_ms.cmp(&a.last_used_ms))
        });
        if entries.len() > 2000 {
            entries.truncate(2000);
        }

        UserDictSnapshot { entries, stats }
    }

    /// Export prioritized hotword phrases for offline ASR (`sherpa-onnx`), cached by `revision`.
    pub fn export_voice_hotwords(&mut self, max_count: usize) -> &[String] {
        if self.hotwords_cache_rev == self.revision && self.hotwords_cache_max_req == max_count {
            return &self.hotwords_cache;
        }
        let mut seen = FxHashSet::default();
        let mut out = Vec::with_capacity(max_count);
        for p in &self.custom_phrases {
            if p.enabled && p.value.chars().count() >= 2 && seen.insert(p.value.clone()) {
                out.push(p.value.clone());
                if out.len() >= max_count {
                    break;
                }
            }
        }
        if out.len() < max_count {
            let mut ranked: Vec<(&String, u32)> = self
                .user_words
                .keys()
                .map(|(_, w)| (w, self.unigram_freq.get(w).copied().unwrap_or(0)))
                .collect();
            ranked.sort_unstable_by(|a, b| b.1.cmp(&a.1));
            for (w, _) in ranked {
                if w.chars().count() >= 2 && seen.insert(w.clone()) {
                    out.push(w.clone());
                    if out.len() >= max_count {
                        break;
                    }
                }
            }
        }
        self.hotwords_cache = out;
        self.hotwords_cache_rev = self.revision;
        self.hotwords_cache_max_req = max_count;
        &self.hotwords_cache
    }

    fn append_wal_line(&mut self, line: &str) -> Result<(), UserError> {
        let Some(ref dir) = self.dir else {
            return Ok(());
        };
        let wal_path = dir.join("user.wal");
        let mut opts = OpenOptions::new();
        opts.create(true).append(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            opts.mode(0o600);
        }
        let mut f = opts.open(&wal_path)?;
        writeln!(f, "{line}")?;
        self.wal_ops_since_compact += 1;
        if self.wal_ops_since_compact >= WAL_COMPACT_THRESHOLD {
            self.compact_snapshot()?;
        }
        Ok(())
    }

    /// Compact in-memory state into atomic snapshot files and truncate `user.wal` (called on `onFinishInputView`).
    /// No-op when no mutations occurred since last compaction.
    pub fn compact_snapshot(&mut self) -> Result<(), UserError> {
        let Some(ref dir) = self.dir else {
            return Ok(());
        };
        if self.wal_ops_since_compact == 0 && !self.needs_compact {
            return Ok(());
        }
        let snap_tmp = dir.join("user.snap.tmp");
        let snap_final = dir.join("user.snap");
        let mut opts = OpenOptions::new();
        opts.create(true).write(true).truncate(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            opts.mode(0o600);
        }
        {
            let mut f = opts.open(&snap_tmp)?;
            for ((_, word), py) in &self.user_words {
                writeln!(f, "U\t{py}\t{word}")?;
            }
            for sent in &self.history_ring {
                writeln!(f, "H\t{}", sent.join(" "))?;
            }
            let max_last = self.learning_log.values().map(|r| r.last_ms).max().unwrap_or(0);
            let prune_cutoff = max_last - THIRTY_DAYS_MS;
            for rec in self.learning_log.values() {
                if rec.last_ms >= prune_cutoff {
                    writeln!(f, "T\t{}\t{}\t{}\t{}", rec.pinyin, rec.word, rec.first_ms, rec.last_ms)?;
                }
            }
            f.sync_all()?;
        }
        std::fs::rename(&snap_tmp, &snap_final)?;
        let wal_path = dir.join("user.wal");
        if wal_path.exists() {
            let _ = std::fs::remove_file(&wal_path);
        }
        self.wal_ops_since_compact = 0;
        self.needs_compact = false;
        self.save_custom_phrases()?;
        Ok(())
    }

    fn save_custom_phrases(&self) -> Result<(), UserError> {
        let Some(ref dir) = self.dir else {
            return Ok(());
        };
        let tmp = dir.join("custom_phrases.tsv.tmp");
        let final_p = dir.join("custom_phrases.tsv");
        let mut opts = OpenOptions::new();
        opts.create(true).write(true).truncate(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            opts.mode(0o600);
        }
        {
            let mut f = opts.open(&tmp)?;
            for p in &self.custom_phrases {
                let en = if p.enabled { 1 } else { 0 };
                let val = p.value.replace('\n', "\\n").replace('\t', " ");
                writeln!(f, "{}\t{}\t{}\t{}", p.key, p.order, en, val)?;
            }
            f.sync_all()?;
        }
        std::fs::rename(&tmp, &final_p)?;
        Ok(())
    }

    fn load_snapshot(&mut self) -> Result<(), UserError> {
        let Some(dir) = self.dir.clone() else {
            return Ok(());
        };
        let snap = dir.join("user.snap");
        if snap.is_file() {
            for line in BufReader::new(File::open(&snap)?).lines() {
                let line = line?;
                let mut cols = line.split('\t');
                match cols.next() {
                    Some("U") => {
                        if let (Some(py), Some(w)) = (cols.next(), cols.next()) {
                            if let Some(syls) = encode_pinyin_sequence(py) {
                                self.insert_user_word_mem(syls, py.to_string(), w.to_string());
                            }
                        }
                    }
                    Some("H") => {
                        if let Some(s) = cols.next() {
                            let words: Vec<String> = s.split(' ').filter(|x| !x.is_empty()).map(|x| x.to_string()).collect();
                            if !words.is_empty() {
                                self.add_history_sentence_mem(words);
                            }
                        }
                    }
                    Some("T") => {
                        if let (Some(py), Some(w), Some(f_ms), Some(l_ms)) =
                            (cols.next(), cols.next(), cols.next(), cols.next())
                        {
                            if let (Ok(first_ms), Ok(last_ms)) = (f_ms.parse(), l_ms.parse()) {
                                if !py.is_empty() {
                                    self.word_pinyin_hint
                                        .entry(w.to_string())
                                        .or_insert_with(|| py.to_string());
                                }
                                self.learning_log.insert(
                                    (py.to_string(), w.to_string()),
                                    LearningRecord {
                                        pinyin: py.to_string(),
                                        word: w.to_string(),
                                        first_ms,
                                        last_ms,
                                    },
                                );
                            }
                        }
                    }
                    _ => {}
                }
            }
        }
        let cp_path = dir.join("custom_phrases.tsv");
        if cp_path.is_file() {
            let mut phrases = Vec::new();
            for line in BufReader::new(File::open(&cp_path)?).lines() {
                let line = line?;
                let mut cols = line.split('\t');
                if let (Some(key), Some(ord), Some(en), Some(val)) =
                    (cols.next(), cols.next(), cols.next(), cols.next())
                {
                    phrases.push(CustomPhrase {
                        key: key.to_string(),
                        order: ord.parse().unwrap_or(1),
                        enabled: en != "0",
                        value: val.replace("\\n", "\n"),
                    });
                }
            }
            self.custom_phrases = phrases;
            self.custom_t9_dirty = true;
        }
        Ok(())
    }

    fn replay_wal(&mut self) -> Result<(), UserError> {
        let Some(dir) = self.dir.clone() else {
            return Ok(());
        };
        let wal = dir.join("user.wal");
        if !wal.is_file() {
            return Ok(());
        }
        for line in BufReader::new(File::open(&wal)?).lines() {
            let line = line?;
            let mut cols = line.split('\t');
            match cols.next() {
                Some("U") => {
                    if let (Some(py), Some(w), Some(ts)) = (cols.next(), cols.next(), cols.next()) {
                        if let Some(syls) = encode_pinyin_sequence(py) {
                            self.insert_user_word_mem(syls, py.to_string(), w.to_string());
                            if let Ok(now_ms) = ts.parse::<i64>() {
                                self.record_learning_timestamp(py, w, now_ms, false);
                            }
                        }
                    }
                }
                Some("L") => {
                    if let (Some(ts), Some(s)) = (cols.next(), cols.next()) {
                        let py_col = cols.next().unwrap_or("");
                        let words: Vec<String> = s.split(' ').filter(|x| !x.is_empty()).map(|x| x.to_string()).collect();
                        let pinyins: Vec<&str> = py_col.split(' ').collect();
                        let now_ms = ts.parse::<i64>().unwrap_or(0);
                        if !words.is_empty() {
                            if now_ms > 0 {
                                for (i, w) in words.iter().enumerate() {
                                    let py = pinyins.get(i).copied().unwrap_or("");
                                    let existed = self.unigram_freq.get(w).copied().unwrap_or(0) > 0;
                                    if !py.is_empty() {
                                        self.word_pinyin_hint.entry(w.clone()).or_insert_with(|| py.to_string());
                                    }
                                    self.record_learning_timestamp(py, w, now_ms, existed);
                                }
                            }
                            self.add_history_sentence_mem(words);
                        }
                    }
                }
                Some("F") => {
                    if let Some(w) = cols.next() {
                        let _ = self.forget_history_word_mem(w);
                    }
                }
                Some("D") => {
                    if let (Some(py), Some(w)) = (cols.next(), cols.next()) {
                        let _ = self.remove_user_word_mem(py, w);
                    }
                }
                _ => {}
            }
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_symmetric_bos_eos_decrement_on_forget() {
        let mut store = UserStore::new_in_memory();
        store.learn_sentence(
            &[("你好".into(), "ni'hao".into(), true), ("世界".into(), "shi'jie".into(), false)],
            1000,
        );
        assert_eq!(store.unigram_freq.get("<s>").copied(), Some(1));
        assert_eq!(store.unigram_freq.get("</s>").copied(), Some(1));
        assert_eq!(store.unigram_total, 4);

        store.forget_history_word("你好");
        assert_eq!(store.unigram_freq.get("<s>").copied(), None);
        assert_eq!(store.unigram_freq.get("</s>").copied(), None);
        assert_eq!(store.unigram_total, 0);
    }

    #[test]
    fn test_wal_roundtrip_and_recent_clear_preserves_old_words() {
        let dir = std::env::temp_dir().join("nona_user_wal_test");
        let _ = std::fs::remove_dir_all(&dir);
        {
            let mut store = UserStore::open(&dir).unwrap();
            store.add_user_word("ce'shi", "测试词", 1_000).unwrap();
            store.add_user_word("xin'ci", "新词", 10_000).unwrap();
            assert_eq!(store.clear_recent_learning(5_000), 1);
            assert!(store.lookup_user_t9("23744").iter().any(|(_, w)| w == "测试词"));
            assert!(store.lookup_user_t9("94624").is_empty());
            store.compact_snapshot().unwrap();
        }
        let reloaded = UserStore::open(&dir).unwrap();
        assert!(reloaded.lookup_user_t9("23744").iter().any(|(_, w)| w == "测试词"));
        let _ = std::fs::remove_dir_all(&dir);
    }
}
