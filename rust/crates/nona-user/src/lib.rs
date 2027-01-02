//! Mutable personal dictionary, bounded HistoryBigram with symmetric BOS/EOS accounting,
//! custom phrases with lazy T9 indexing, 30-day learning log, and append-only WAL persistence.

use std::collections::VecDeque;
use std::fs::{File, OpenOptions};
use std::io::{BufRead, BufReader, Write};
use std::sync::mpsc;
use std::thread;
use std::path::{Path, PathBuf};
use nona_lm::NlmView;
use nona_pinyin::syllable::encode_pinyin_sequence;
use nona_pinyin::{pinyin_to_t9_digits, SyllableId};
use rustc_hash::{FxHashMap, FxHashSet};
use thiserror::Error;

const MAX_HISTORY_SENTENCES: usize = 16_384;
const THIRTY_DAYS_MS: i64 = 30 * 24 * 3600 * 1000;
const WAL_COMPACT_THRESHOLD: usize = 512;
const UNIT_SEP: char = '\x1f';

/// Lossless TSV field escaping (`\` -> `\\`, `\n` -> `\n`, `\r` -> `\r`, `\t` -> `\t`).
pub fn escape_tsv_field(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    for ch in raw.chars() {
        match ch {
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            other => out.push(other),
        }
    }
    out
}

/// Symmetric single-pass TSV unescaping (backward-compatible with legacy `\n` fields).
pub fn unescape_tsv_field(escaped: &str) -> String {
    let mut out = String::with_capacity(escaped.len());
    let mut chars = escaped.chars();
    while let Some(ch) = chars.next() {
        if ch == '\\' {
            match chars.next() {
                Some('n') => out.push('\n'),
                Some('r') => out.push('\r'),
                Some('t') => out.push('\t'),
                Some('\\') => out.push('\\'),
                Some(other) => {
                    out.push('\\');
                    out.push(other);
                }
                None => out.push('\\'),
            }
        } else {
            out.push(ch);
        }
    }
    out
}

fn split_sentence_tokens(s: &str) -> Vec<String> {
    let sep = if s.contains(UNIT_SEP) { UNIT_SEP } else { ' ' };
    s.split(sep)
        .filter(|x| !x.is_empty())
        .map(|x| x.to_string())
        .collect()
}

fn split_pinyin_tokens(s: &str) -> Vec<&str> {
    let sep = if s.contains(UNIT_SEP) { UNIT_SEP } else { ' ' };
    s.split(sep).collect()
}

fn is_valid_token(w: &str) -> bool {
    !w.is_empty() && !w.chars().any(|c| c == '\t' || c == '\n' || c == '\r' || c == UNIT_SEP)
}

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

enum WalCmd {
    Append(String),
    Flush(mpsc::SyncSender<()>),
    Shutdown,
}

struct WalWriter {
    tx: mpsc::Sender<WalCmd>,
    thread: thread::JoinHandle<()>,
}

impl WalWriter {
    fn start(path: PathBuf) -> std::io::Result<Self> {
        let (tx, rx) = mpsc::channel::<WalCmd>();
        let thread = thread::Builder::new().name("nona-user-wal".into()).spawn(move || {
            let mut file: Option<File> = None;
            let mut opts = OpenOptions::new();
            opts.create(true).append(true);
            #[cfg(unix)]
            {
                use std::os::unix::fs::OpenOptionsExt;
                opts.mode(0o600);
            }
            while let Ok(cmd) = rx.recv() {
                match cmd {
                    WalCmd::Append(line) => {
                        if file.is_none() {
                            file = opts.open(&path).ok();
                        }
                        if !file.as_mut().is_some_and(|f| f.write_all(line.as_bytes()).is_ok()) {
                            // Retry opening on the next append. The snapshot still contains
                            // all mutations, including any that could not reach the WAL.
                            file = None;
                        }
                    }
                    WalCmd::Flush(ack) => {
                        drop(file.take());
                        let _ = ack.send(());
                    }
                    WalCmd::Shutdown => break,
                }
            }
        })?;
        Ok(Self { tx, thread })
    }

    fn send(&self, cmd: WalCmd) -> std::io::Result<()> {
        self.tx.send(cmd).map_err(|_| std::io::ErrorKind::BrokenPipe.into())
    }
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
    /// Bounded FIFO of standalone cross-utterance / prediction bigrams persisted across snapshots.
    direct_bigrams: VecDeque<(String, String)>,
    /// Unigram counts (includes `"<s>"` and `"</s>"`, always symmetrically decremented).
    unigram_freq: FxHashMap<String, u32>,
    unigram_total: u64,
    /// Bigram counts `w1 -> (w2 -> freq)` for zero-allocation O(1) lookup and O(degree) prediction.
    bigram_freq: FxHashMap<String, FxHashMap<String, u32>>,
    /// Last known pinyin for boosted system words.
    word_pinyin_hint: FxHashMap<String, String>,
    /// Most recent usage timestamp (ms) per word for exponential recency decay.
    word_last_ms: FxHashMap<String, i64>,
    /// Maximum timestamp observed across all learning events (deterministic reference clock).
    latest_ms: i64,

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
    snap_gen: u64,
    wal_gen_written: bool,
    writer: Option<WalWriter>,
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
            direct_bigrams: VecDeque::new(),
            unigram_freq: FxHashMap::default(),
            unigram_total: 0,
            bigram_freq: FxHashMap::default(),
            word_pinyin_hint: FxHashMap::default(),
            word_last_ms: FxHashMap::default(),
            latest_ms: 0,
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
            snap_gen: 0,
            wal_gen_written: false,
            writer: None,
        }
    }

    pub fn open(dir: impl AsRef<Path>) -> Result<Self, UserError> {
        let dir = dir.as_ref().to_path_buf();
        std::fs::create_dir_all(&dir)?;
        let mut store = Self::new_in_memory();
        store.dir = Some(dir.clone());
        store.load_snapshot()?;
        store.replay_wal()?;
        let wal = dir.join("user.wal");
        store.wal_gen_written = wal.metadata().is_ok_and(|m| m.len() != 0);
        // Never append new records behind a stale generation or a torn tail.
        if store.needs_compact {
            store.compact_snapshot()?;
        }
        store.writer = Some(WalWriter::start(wal)?);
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
        if !is_valid_token(word) {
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
            if !is_valid_token(word) {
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
        let sep_str = UNIT_SEP.to_string();
        let joined = words.join(&sep_str);
        let py_joined: String = segments
            .iter()
            .filter(|(w, _, _)| is_valid_token(w))
            .map(|(_, py, _)| py.as_str())
            .collect::<Vec<_>>()
            .join(&sep_str);
        let _ = self.append_wal_line(&format!("L\t{now_ms}\t{joined}\t{py_joined}"));
        self.bump_rev();
    }

    fn touch_word_ts(&mut self, word: &str, ts_ms: i64) {
        if ts_ms <= 0 {
            return;
        }
        if ts_ms > self.latest_ms {
            self.latest_ms = ts_ms;
        }
        self.word_last_ms
            .entry(word.to_string())
            .and_modify(|cur| {
                if ts_ms > *cur {
                    *cur = ts_ms;
                }
            })
            .or_insert(ts_ms);
    }

    /// Record a direct cross-utterance or prediction bigram transition `(prev -> next)`
    /// without double-counting `prev`'s unigram or polluting `learning_log` with empty pinyin.
    pub fn learn_bigram(&mut self, prev: &str, next: &str, now_ms: i64) {
        if !is_valid_token(prev) || !is_valid_token(next) || prev == "<s>" || next == "</s>" {
            return;
        }
        self.add_direct_bigram_mem(prev.to_string(), next.to_string());
        self.touch_word_ts(next, now_ms);
        let _ = self.append_wal_line(&format!("B\t{prev}\t{next}"));
        self.bump_rev();
    }

    fn add_direct_bigram_mem(&mut self, prev: String, next: String) {
        if self.direct_bigrams.len() >= MAX_HISTORY_SENTENCES {
            if let Some((old_prev, old_next)) = self.direct_bigrams.pop_front() {
                self.decrement_direct_bigram(&old_prev, &old_next);
            }
        }
        *self.unigram_freq.entry(next.clone()).or_insert(0) += 1;
        self.unigram_total += 1;
        *self
            .bigram_freq
            .entry(prev.clone())
            .or_default()
            .entry(next.clone())
            .or_insert(0) += 1;
        self.direct_bigrams.push_back((prev, next));
    }

    fn decrement_direct_bigram(&mut self, prev: &str, next: &str) {
        if let Some(c) = self.unigram_freq.get_mut(next) {
            if *c > 1 {
                *c -= 1;
            } else {
                self.unigram_freq.remove(next);
            }
            self.unigram_total = self.unigram_total.saturating_sub(1);
        }
        let mut remove_outer = false;
        if let Some(inner) = self.bigram_freq.get_mut(prev) {
            if let Some(c) = inner.get_mut(next) {
                if *c > 1 {
                    *c -= 1;
                } else {
                    inner.remove(next);
                }
            }
            remove_outer = inner.is_empty();
        }
        if remove_outer {
            self.bigram_freq.remove(prev);
        }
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
        self.touch_word_ts(word, now_ms);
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

    /// Predict next words following `prev` from user bigram history (highest count first, O(degree)).
    pub fn predict_next_words(&self, prev: &str, limit: usize) -> Vec<String> {
        if prev.is_empty() || limit == 0 {
            return Vec::new();
        }
        let Some(nexts) = self.bigram_freq.get(prev) else {
            return Vec::new();
        };
        let mut hits: Vec<(&str, u32)> = nexts
            .iter()
            .filter_map(|(next, &cnt)| {
                if next != "</s>" && next != "<s>" && cnt > 0 {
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
            *self
                .bigram_freq
                .entry(prev)
                .or_default()
                .entry(w.clone())
                .or_insert(0) += 1;
            prev = w.clone();
        }
        *self
            .bigram_freq
            .entry(prev)
            .or_default()
            .entry("</s>".to_string())
            .or_insert(0) += 1;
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
        let dec_bi = |map: &mut FxHashMap<String, FxHashMap<String, u32>>, a: &str, b: &str| {
            let mut remove_outer = false;
            if let Some(inner) = map.get_mut(a) {
                if let Some(c) = inner.get_mut(b) {
                    if *c > 1 {
                        *c -= 1;
                    } else {
                        inner.remove(b);
                    }
                }
                remove_outer = inner.is_empty();
            }
            if remove_outer {
                map.remove(a);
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
        let mut kept_bi = VecDeque::with_capacity(self.direct_bigrams.len());
        while let Some((p, n)) = self.direct_bigrams.pop_front() {
            if p == word || n == word {
                self.decrement_direct_bigram(&p, &n);
                removed_any = true;
            } else {
                kept_bi.push_back((p, n));
            }
        }
        self.direct_bigrams = kept_bi;
        // Also clear any standalone cross-utterance bigrams involving `word`
        if self.bigram_freq.remove(word).is_some() {
            removed_any = true;
        }
        for inner in self.bigram_freq.values_mut() {
            if inner.remove(word).is_some() {
                removed_any = true;
            }
        }
        self.bigram_freq.retain(|_, inner| !inner.is_empty());
        if let Some(rem) = self.unigram_freq.remove(word) {
            self.unigram_total = self.unigram_total.saturating_sub(rem as u64);
            removed_any = true;
        }
        self.learning_log.retain(|(_, w), _| w != word);
        self.word_last_ms.remove(word);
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
        self.direct_bigrams.clear();
        self.unigram_freq.clear();
        self.unigram_total = 0;
        self.bigram_freq.clear();
        self.word_pinyin_hint.clear();
        self.word_last_ms.clear();
        self.latest_ms = 0;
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
        let word_id = lm.word_id_or_unk(word);
        self.score_boost_q1000_with_id(lm, prev_word, word, word_id)
    }

    /// Zero-allocation variant accepting a pre-resolved `word_id` from `WordEdge` (unigram baseline).
    #[inline]
    pub fn score_boost_q1000_with_id(
        &self,
        lm: &NlmView,
        prev_word: Option<&str>,
        word: &str,
        word_id: u32,
    ) -> i32 {
        let base_q1000 = if word_id != lm.unk_id() {
            lm.unigram_score(word_id)
        } else {
            -6200
        };
        self.score_boost_q1000_from_base(prev_word, word, base_q1000)
    }

    /// Compute interpolated user-model log10*1000 score boost relative to a known baseline score
    /// `base_score_q1000` (e.g., conditional `lm_p` during Viterbi search or `unigram_score` for prefix display).
    ///
    /// Uses conservative cold-start smoothing (`unigram_total + 1500`, `prev_c + 25`) and evidence-weighted
    /// bigram blending so a single accidental occurrence of a common character cannot overpower multi-char words,
    /// while genuinely coined OOV personal words and chosen homophones still lift decisively on first use.
    #[inline]
    pub fn score_boost_q1000_from_base(
        &self,
        prev_word: Option<&str>,
        word: &str,
        base_score_q1000: i32,
    ) -> i32 {
        self.effective_user_prob(prev_word, word)
            .map_or(0, |p| Self::score_boost_from_user_prob(p, base_score_q1000))
    }

    pub fn bigram_targets(&self, prev: &str) -> impl Iterator<Item = &str> {
        self.bigram_freq.get(prev).into_iter().flat_map(|row| row.keys().map(String::as_str))
    }

    pub fn effective_user_prob(&self, prev_word: Option<&str>, word: &str) -> Option<f64> {
        let uni_c = self.unigram_freq.get(word).copied().unwrap_or(0);
        if uni_c == 0 || self.unigram_total == 0 {
            return None;
        }
        // Exponential recency decay (7-day half-life with 0.35 long-term floor) relative to `latest_ms`
        let recency = if self.latest_ms > 0 {
            match self.word_last_ms.get(word).copied() {
                Some(last_ms) if last_ms > 0 => {
                    let age_days = ((self.latest_ms - last_ms).max(0) as f64) / 86_400_000.0;
                    0.35 + 0.65 * 0.5f64.powf(age_days / 7.0)
                }
                _ => 0.65,
            }
        } else {
            1.0
        };

        // Smoothed user unigram + evidence-weighted bigram interpolation (lambda = 0.15)
        let eff_uni = (uni_c as f64) * recency;
        let user_uni = eff_uni / (self.unigram_total as f64 + 1500.0);
        let mut user_prob = user_uni;
        if let Some(prev) = prev_word {
            let prev_c = self.unigram_freq.get(prev).copied().unwrap_or(0);
            if prev_c > 0 {
                let bi_c = self
                    .bigram_freq
                    .get(prev)
                    .and_then(|inner| inner.get(word))
                    .copied()
                    .unwrap_or(0);
                if bi_c > 0 {
                    let eff_bi = (bi_c as f64) * recency;
                    let user_bi = eff_bi / (prev_c as f64 + 25.0);
                    let bi_weight = 0.5 * (eff_bi / (eff_bi + 3.0));
                    user_prob = bi_weight * user_bi + (1.0 - bi_weight) * user_uni;
                }
            }
        }
        Some(user_prob)
    }

    pub fn score_boost_from_user_prob(user_prob: f64, base_score_q1000: i32) -> i32 {
        let base_p = (base_score_q1000 as f64 / 1000.0).clamp(-6.5, -0.01);
        let base_prob = 10f64.powf(base_p);

        let interp = 0.85 * base_prob + 0.15 * user_prob;
        let delta = (interp.log10() - base_p) * 1000.0;
        (delta.round() as i32).clamp(0, 2800)
    }

    /// Check whether any personal word exists.
    #[inline]
    pub fn has_user_words(&self) -> bool {
        !self.user_words.is_empty()
    }

    /// Check whether any user history unigram/bigram exists (O(1) fast path for cold/disabled learning).
    #[inline]
    pub fn has_history(&self) -> bool {
        self.unigram_total > 0
    }

    /// Fast O(1) check whether `word` has any user unigram frequency before entering inner beam loop.
    #[inline]
    pub fn has_unigram(&self, word: &str) -> bool {
        self.unigram_total > 0 && self.unigram_freq.contains_key(word)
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
        let Some(writer) = &self.writer else { return Ok(()) };
        let record = if self.wal_gen_written {
            format!("{line}\n")
        } else {
            format!("G\t{}\n{line}\n", self.snap_gen)
        };
        writer.send(WalCmd::Append(record))?;
        self.wal_gen_written = true;
        self.wal_ops_since_compact += 1;
        // Defer compaction to off-UI-thread `flushUserStore` (`onFinishInputView`) instead of fsyncing on keystroke
        if self.wal_ops_since_compact >= WAL_COMPACT_THRESHOLD {
            self.needs_compact = true;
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
        // Exclusive &mut self prevents any enqueue between the barrier and truncation.
        if let Some(writer) = &self.writer {
            let (ack, done) = mpsc::sync_channel(0);
            writer.send(WalCmd::Flush(ack))?;
            done.recv().map_err(|_| std::io::Error::from(std::io::ErrorKind::BrokenPipe))?;
        }
        let next_gen = self.snap_gen.wrapping_add(1);
        let snap_tmp = dir.join("user.snap.tmp");
        let snap_final = dir.join("user.snap");
        let mut opts = OpenOptions::new();
        opts.create(true).write(true).truncate(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            opts.mode(0o600);
        }
        let sep_str = UNIT_SEP.to_string();
        let max_last = self.learning_log.values().map(|r| r.last_ms).max().unwrap_or(0);
        let prune_cutoff = max_last - THIRTY_DAYS_MS;
        self.learning_log.retain(|_, rec| rec.last_ms >= prune_cutoff);
        {
            let mut f = opts.open(&snap_tmp)?;
            writeln!(f, "G\t{next_gen}")?;
            for ((_, word), py) in &self.user_words {
                writeln!(f, "U\t{py}\t{word}")?;
            }
            for sent in &self.history_ring {
                writeln!(f, "H\t{}", sent.join(&sep_str))?;
            }
            for (prev, next) in &self.direct_bigrams {
                writeln!(f, "B\t{prev}\t{next}")?;
            }
            for rec in self.learning_log.values() {
                writeln!(f, "T\t{}\t{}\t{}\t{}", rec.pinyin, rec.word, rec.first_ms, rec.last_ms)?;
            }
            f.sync_all()?;
        }
        std::fs::rename(&snap_tmp, &snap_final)?;
        self.snap_gen = next_gen;
        let wal_path = dir.join("user.wal");
        if wal_path.exists() {
            opts.open(&wal_path)?.sync_all()?;
        }
        self.wal_ops_since_compact = 0;
        self.needs_compact = false;
        self.wal_gen_written = false;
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
                let val = escape_tsv_field(&p.value);
                writeln!(f, "{}\t{}\t{}\t{}", p.key, p.order, en, val)?;
            }
            f.sync_all()?;
        }
        std::fs::rename(&tmp, &final_p)?;
        Ok(())
    }

    fn for_each_lossy_line(path: &Path, mut cb: impl FnMut(&str)) -> Result<bool, UserError> {
        let f = File::open(path)?;
        let mut reader = BufReader::new(f);
        let mut buf = Vec::with_capacity(256);
        let mut saw_corruption = false;
        loop {
            buf.clear();
            let n = reader.read_until(b'\n', &mut buf)?;
            if n == 0 {
                break;
            }
            let had_newline = buf.ends_with(b"\n");
            while buf.ends_with(b"\n") || buf.ends_with(b"\r") {
                buf.pop();
            }
            match std::str::from_utf8(&buf) {
                Ok(line) => {
                    cb(line);
                    if !had_newline {
                        saw_corruption = true;
                    }
                }
                Err(_) => {
                    saw_corruption = true;
                }
            }
        }
        Ok(saw_corruption)
    }

    fn load_snapshot(&mut self) -> Result<(), UserError> {
        let Some(dir) = self.dir.clone() else {
            return Ok(());
        };
        let snap = dir.join("user.snap");
        if snap.is_file() {
            let corrupted = Self::for_each_lossy_line(&snap, |line| {
                let mut cols = line.split('\t');
                match cols.next() {
                    Some("G") => {
                        if let Some(g) = cols.next().and_then(|s| s.parse::<u64>().ok()) {
                            self.snap_gen = g;
                        }
                    }
                    Some("U") => {
                        if let (Some(py), Some(w)) = (cols.next(), cols.next()) {
                            if let Some(syls) = encode_pinyin_sequence(py) {
                                self.insert_user_word_mem(syls, py.to_string(), w.to_string());
                            }
                        }
                    }
                    Some("H") => {
                        if let Some(s) = cols.next() {
                            let words = split_sentence_tokens(s);
                            if !words.is_empty() {
                                self.add_history_sentence_mem(words);
                            }
                        }
                    }
                    Some("B") => {
                        if let (Some(prev), Some(next)) = (cols.next(), cols.next()) {
                            if is_valid_token(prev) && is_valid_token(next) {
                                self.add_direct_bigram_mem(prev.to_string(), next.to_string());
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
                                self.touch_word_ts(w, last_ms);
                            }
                        }
                    }
                    _ => {}
                }
            })?;
            if corrupted {
                self.needs_compact = true;
            }
        }
        let cp_path = dir.join("custom_phrases.tsv");
        if cp_path.is_file() {
            let mut phrases = Vec::new();
            let _ = Self::for_each_lossy_line(&cp_path, |line| {
                let mut cols = line.split('\t');
                if let (Some(key), Some(ord), Some(en), Some(val)) =
                    (cols.next(), cols.next(), cols.next(), cols.next())
                {
                    phrases.push(CustomPhrase {
                        key: key.to_string(),
                        order: ord.parse().unwrap_or(1),
                        enabled: en != "0",
                        value: unescape_tsv_field(val),
                    });
                }
            });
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
        let mut stale_wal = false;
        let mut first_line = true;
        let corrupted = Self::for_each_lossy_line(&wal, |line| {
            let mut cols = line.split('\t');
            let tag = cols.next();
            if first_line {
                first_line = false;
                if tag == Some("G") {
                    if let Some(wal_gen) = cols.next().and_then(|s| s.parse::<u64>().ok()) {
                        if wal_gen < self.snap_gen {
                            stale_wal = true;
                            self.needs_compact = true;
                        }
                    }
                    return;
                }
            }
            if stale_wal {
                return;
            }
            self.wal_ops_since_compact += 1;
            match tag {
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
                        let words = split_sentence_tokens(s);
                        let pinyins = split_pinyin_tokens(py_col);
                        let now_ms = ts.parse::<i64>().unwrap_or(0);
                        if !words.is_empty() {
                            if now_ms > 0 {
                                for (i, w) in words.iter().enumerate() {
                                    let py = pinyins.get(i).copied().unwrap_or("");
                                    let existed = self.unigram_freq.get(w).copied().unwrap_or(0) > 0;
                                    if !py.is_empty() {
                                        self.word_pinyin_hint.entry(w.clone()).or_insert_with(|| py.to_string());
                                        self.record_learning_timestamp(py, w, now_ms, existed);
                                    }
                                }
                            }
                            self.add_history_sentence_mem(words);
                        }
                    }
                }
                Some("B") => {
                    if let (Some(prev), Some(next)) = (cols.next(), cols.next()) {
                        if is_valid_token(prev) && is_valid_token(next) {
                            self.add_direct_bigram_mem(prev.to_string(), next.to_string());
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
        })?;
        if corrupted || stale_wal {
            self.needs_compact = true;
        }
        Ok(())
    }
}

impl Drop for UserStore {
    fn drop(&mut self) {
        if let Some(writer) = self.writer.take() {
            let _ = writer.send(WalCmd::Shutdown);
            let _ = writer.thread.join();
        }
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
    fn async_wal_flush_reopen() {
        let mut memory = UserStore::new_in_memory();
        memory.learn_bigram("一", "二", 1);
        assert!(memory.writer.is_none());
        memory.compact_snapshot().unwrap();

        let dir = std::env::temp_dir().join(format!("nona_async_wal_{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        {
            let mut store = UserStore::open(&dir).unwrap();
            store.add_user_word("ni'hao", "你好", 1).unwrap();
            store.learn_bigram("忘", "记", 2);
            for i in 0..600 {
                store.learn_bigram("你好", "世界", i + 3);
            }
            assert!(store.forget_history_word("忘"));
            store.compact_snapshot().unwrap();
            assert_eq!(dir.join("user.wal").metadata().unwrap().len(), 0);
            // Reopening the writer after compaction must use the new generation.
            store.learn_bigram("你好", "世界", 700);
            store.learn_bigram("删", "除", 701);
            assert!(store.forget_history_word("删"));
        }
        {
            let store = UserStore::open(&dir).unwrap();
            assert_eq!(store.user_words.len(), 1);
            assert_eq!(store.bigram_freq["你好"]["世界"], 601);
            assert_eq!(store.direct_bigrams.len(), 601);
            assert!(!store.bigram_freq.contains_key("忘"));
            assert!(!store.bigram_freq.contains_key("删"));
        }
        std::fs::remove_dir_all(dir).unwrap();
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

    #[test]
    fn test_tsv_escape_torn_utf8_wal_and_stale_gen() {
        // Lossless TSV escaping preserves literal backslashes like Windows paths
        let raw = "C:\\new\\test\tline1\nline2\r";
        let esc = escape_tsv_field(raw);
        assert_eq!(unescape_tsv_field(&esc), raw);

        // Torn multi-byte UTF-8 at tail of user.wal must not degrade UserStore to in-memory
        let dir = std::env::temp_dir().join("nona_user_torn_wal_test");
        let _ = std::fs::remove_dir_all(&dir);
        {
            let mut store = UserStore::open(&dir).unwrap();
            store.add_user_word("ni'hao", "你好", 1_000).unwrap();
            store.learn_bigram("你好", "世界", 1_000);
        }
        // Append invalid UTF-8 bytes at tail of user.wal
        {
            let mut f = OpenOptions::new().append(true).open(dir.join("user.wal")).unwrap();
            f.write_all(b"U\tce'shi\t\xe4\xb8").unwrap();
        }
        {
            let mut reopened = UserStore::open(&dir).unwrap();
            assert!(reopened.dir.is_some(), "must remain disk-backed after torn WAL");
            assert!(reopened.lookup_user_t9("64426").iter().any(|(_, w)| w == "你好"));
            assert!(reopened.predict_next_words("你好", 4).iter().any(|w| w == "世界"));
            // Compact bumps snap_gen; simulate stale WAL leftover with older gen
            reopened.compact_snapshot().unwrap();
        }
        std::fs::write(dir.join("user.wal"), "G\t0\nB\t你好\t世界\n").unwrap();
        let after_stale = UserStore::open(&dir).unwrap();
        let count = after_stale
            .bigram_freq
            .get("你好")
            .and_then(|m| m.get("世界"))
            .copied()
            .unwrap_or(0);
        assert_eq!(count, 1, "stale WAL must not double-count compacted bigram");
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_cold_start_boost_prevents_single_char_runaway_while_lifting_oov_words() {
        let mut store = UserStore::new_in_memory();
        // Small fresh history (~80 tokens) with one accidental [花, 花] pair and one coined OOV word
        for i in 0..20 {
            store.learn_sentence(
                &[("我".into(), "wo".into(), false), ("的".into(), "de".into(), false)],
                1000 + i,
            );
        }
        store.learn_sentence(
            &[("花".into(), "hua".into(), false), ("花".into(), "hua".into(), false)],
            2000,
        );
        store.learn_sentence(&[("林彦祖".into(), "lin'yan'zu".into(), true)], 2001);

        // A single [花, 花] occurrence must NOT give runaway > +1000 per-step boost to `花` (-3729)
        let hua_uni = store.score_boost_q1000_from_base(None, "花", -3729);
        let hua_bi = store.score_boost_q1000_from_base(Some("花"), "花", -3729);
        assert!(hua_uni < 400, "cold-start single-char unigram boost too large: {hua_uni}");
        assert!(hua_bi < 900, "cold-start 1-count bigram boost too large: {hua_bi}");

        // Coined OOV word (-6200) must still lift decisively (> +1800) on first use
        let oov_boost = store.score_boost_q1000_from_base(None, "林彦祖", -6200);
        assert!(oov_boost >= 1800, "OOV personal word boost too small: {oov_boost}");
    }

    #[test]
    fn test_recency_decay_favors_recent_homophone_over_stale_entry() {
        let mut store = UserStore::new_in_memory();
        let day_ms: i64 = 86_400_000;
        let t0 = 1_700_000_000_000i64;
        // Two equal-frequency homophones separated by 14 days
        store.learn_sentence(&[("花花".into(), "hua'hua".into(), false)], t0);
        store.learn_sentence(&[("画画".into(), "hua'hua".into(), false)], t0 + 14 * day_ms);

        let stale_boost = store.score_boost_q1000_from_base(None, "花花", -5500);
        let fresh_boost = store.score_boost_q1000_from_base(None, "画画", -5500);
        assert!(
            fresh_boost > stale_boost + 150,
            "fresh homophone ({fresh_boost}) should beat 14-day stale homophone ({stale_boost})"
        );
    }
}
