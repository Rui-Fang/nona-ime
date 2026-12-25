//! Compile standard plain-text ARPA 3-gram language models (`lm_sc.arpa`) into zero-copy `.nlm`.

use std::fs::File;
use std::io::{BufRead, BufReader, Write};
use std::path::Path;
use rustc_hash::FxHashMap;
use crate::format::{
    pack_bigram, pack_trigram, NlmHeader, BI_BOW_BINS, BI_PROB_BINS, HEADER_SIZE, NLM_MAGIC,
    TRI_PROB_BINS, WORD_ID_MASK,
};
use crate::LmError;

#[derive(Clone, Debug)]
pub struct ArpaCompileOptions {
    /// Optional pruning threshold for bigrams (e.g. `None` = keep 100%, `Some(-5.5)` prunes rare tail).
    pub min_bigram_prob: Option<f32>,
    /// Optional pruning threshold for trigrams (e.g. `None` = keep 100%, `Some(-4.0)` prunes rare tail).
    pub min_trigram_prob: Option<f32>,
    /// Max next-word predictions stored per unigram.
    pub predict_top_k: usize,
}

impl Default for ArpaCompileOptions {
    fn default() -> Self {
        Self {
            min_bigram_prob: None,
            min_trigram_prob: None,
            predict_top_k: 12,
        }
    }
}

#[inline]
fn to_q1000(v: f32) -> i16 {
    (v * 1000.0).round().clamp(-32000.0, 32000.0) as i16
}

/// Build an equal-frequency (quantile) codebook of `B` sorted centroids from `values`.
fn build_quantile_codebook<const B: usize>(values: &[i16]) -> [i16; B] {
    let mut cb = [0i16; B];
    if values.is_empty() {
        return cb;
    }
    // Sample up to 500,000 entries for fast O(N) quantile estimation
    let step = (values.len() / 500_000).max(1);
    let mut sample: Vec<i16> = values.iter().step_by(step).copied().collect();
    sample.sort_unstable();
    // Always preserve exact 0 in bin if 0 exists (critical for zero backoff!)
    for (i, slot) in cb.iter_mut().enumerate() {
        let idx = ((i * 2 + 1) * sample.len()) / (2 * B);
        *slot = sample[idx.min(sample.len() - 1)];
    }
    cb.sort_unstable();
    // Ensure 0 is represented accurately if present in range
    if cb[0] <= 0 && cb[B - 1] >= 0 {
        if let Some((best_i, _)) = cb
            .iter()
            .enumerate()
            .min_by_key(|&(_, &v)| (v as i32).abs())
        {
            cb[best_i] = 0;
        }
    }
    cb
}

#[inline]
fn quantize<const B: usize>(val: i16, cb: &[i16; B]) -> u8 {
    match cb.binary_search(&val) {
        Ok(i) => i as u8,
        Err(0) => 0,
        Err(i) if i >= B => (B - 1) as u8,
        Err(i) => {
            let d_lo = (val as i32 - cb[i - 1] as i32).abs();
            let d_hi = (cb[i] as i32 - val as i32).abs();
            if d_lo <= d_hi { (i - 1) as u8 } else { i as u8 }
        }
    }
}

/// Smoothed PMI next-word prediction ranking score (shared by compile-time top-K table and runtime fallback).
///
/// Balances conditional transition likelihood `P(w2 | w1)` against word specificity `-0.45 * log10 P(w2)`,
/// giving multi-character content words priority over ultra-generic grammatical glue (`的/了/是/在/就/也`).
#[inline]
pub(crate) fn predict_rank_score(bi_prob_q1000: i16, w2_uni_q1000: i16, w2: &str) -> i32 {
    let bp = bi_prob_q1000 as i32;
    // Clamp unigram floor to -4500 and use moderate PMI weight (0.30) so common content words
    // (`晚上`, `天气`, `屏幕`, `号码`) beat stopwords (`的/是/在`) without elevating rare noise (`小编`, `尊姓`).
    let uni = (w2_uni_q1000 as i32).clamp(-4500, -1000);
    let mut score = bp - (uni * 30) / 100;
    let clen = w2.chars().count();
    if clen >= 2 {
        score += 200;
    } else if is_generic_stopword(w2) {
        score -= 700;
    }
    score
}

#[inline]
fn is_generic_stopword(w: &str) -> bool {
    matches!(
        w,
        "的" | "了" | "是" | "在" | "就" | "也" | "都" | "和" | "与" | "地" | "得" | "着"
            | "过" | "把" | "被" | "而" | "且" | "或" | "之" | "于" | "中" | "上" | "下"
            | "里" | "为" | "以" | "从" | "对" | "向" | "这" | "那" | "个"
    )
}

pub fn compile_arpa_to_file(
    arpa_path: impl AsRef<Path>,
    out_path: impl AsRef<Path>,
    opts: &ArpaCompileOptions,
) -> Result<usize, LmError> {
    compile_arpa_to_file_calibrated(arpa_path, out_path, opts, None, 0.0, 0.0, &[], &[])
}

/// Compile ARPA 3-gram LM with optional two-way probability-space unigram calibration
/// (`blend_alpha_up` when modern corpus frequency exceeds ARPA, `blend_alpha_down` when ARPA is inflated),
/// modern OOV unigram injection, and optional supplemental modern bigrams (added only where absent in ARPA).
#[allow(clippy::too_many_arguments)]
pub fn compile_arpa_to_file_calibrated(
    arpa_path: impl AsRef<Path>,
    out_path: impl AsRef<Path>,
    opts: &ArpaCompileOptions,
    unigram_blend: Option<&FxHashMap<String, f32>>,
    blend_alpha_up: f32,
    blend_alpha_down: f32,
    extra_oov_unigrams: &[(String, f32)],
    extra_bigrams: &[(String, String, f32)],
) -> Result<usize, LmError> {
    let bytes = compile_arpa_to_bytes_calibrated(
        arpa_path,
        opts,
        unigram_blend,
        blend_alpha_up,
        blend_alpha_down,
        extra_oov_unigrams,
        extra_bigrams,
    )?;
    let tmp = out_path.as_ref().with_extension("nlm.tmp");
    {
        let mut f = File::create(&tmp)?;
        f.write_all(&bytes)?;
        f.sync_all()?;
    }
    std::fs::rename(&tmp, out_path)?;
    Ok(bytes.len())
}

pub fn compile_arpa_to_bytes(
    arpa_path: impl AsRef<Path>,
    opts: &ArpaCompileOptions,
) -> Result<Vec<u8>, LmError> {
    compile_arpa_to_bytes_calibrated(arpa_path, opts, None, 0.0, 0.0, &[], &[])
}

#[allow(clippy::too_many_arguments)]
pub fn compile_arpa_to_bytes_calibrated(
    arpa_path: impl AsRef<Path>,
    opts: &ArpaCompileOptions,
    unigram_blend: Option<&FxHashMap<String, f32>>,
    blend_alpha_up: f32,
    blend_alpha_down: f32,
    extra_oov_unigrams: &[(String, f32)],
    extra_bigrams: &[(String, String, f32)],
) -> Result<Vec<u8>, LmError> {
    let f = File::open(arpa_path)?;
    let reader = BufReader::with_capacity(1 << 20, f);

    #[derive(Clone)]
    struct RawUni {
        word: String,
        prob: i16,
        bow: i16,
    }
    struct RawBi {
        w1: u32,
        w2: u32,
        prob: i16,
        bow: i16,
    }
    struct RawTri {
        w1: u32,
        w2: u32,
        w3: u32,
        prob: i16,
    }

    let mut raw_unis: Vec<RawUni> = Vec::with_capacity(280_000);
    let mut vocab_map: FxHashMap<String, u32> = FxHashMap::default();
    let mut raw_bis: Vec<RawBi> = Vec::new();
    let mut raw_tris: Vec<RawTri> = Vec::new();

    let mut section = 0u8; // 1 = 1-grams, 2 = 2-grams, 3 = 3-grams
    let mut vocab_frozen = false;

    let finalize_vocab = |raw_unis: &mut Vec<RawUni>, vocab_map: &mut FxHashMap<String, u32>| -> Result<(), LmError> {
        let a_up = blend_alpha_up.clamp(0.0, 1.0) as f64;
        let a_dn = blend_alpha_down.clamp(0.0, 1.0) as f64;
        if let Some(blend) = unigram_blend {
            if a_up > 0.0 || a_dn > 0.0 {
                for u in raw_unis.iter_mut() {
                    if let Some(&p_ext) = blend.get(&u.word) {
                        let p_lm = (u.prob as f64) / 1000.0;
                        let p_e = p_ext as f64;
                        if p_e > p_lm && a_up > 0.0 {
                            // Probability-space upward mixture (lifts colloquial/modern unigrams)
                            let mixed = ((1.0 - a_up) * 10.0f64.powf(p_lm) + a_up * 10.0f64.powf(p_e))
                                .max(1e-12)
                                .log10() as f32;
                            u.prob = to_q1000(mixed);
                        } else if p_e < p_lm && a_dn > 0.0 {
                            // Geometric (log-space) downward damping for outdated news-inflated words
                            // (e.g. `共和国` vs `哈哈哈`), avoiding harsh probability collapse.
                            let mixed = ((1.0 - a_dn) * p_lm + a_dn * p_e) as f32;
                            u.prob = to_q1000(mixed);
                        }
                    }
                }
            }
        }
        let mut existing: rustc_hash::FxHashSet<String> =
            raw_unis.iter().map(|u| u.word.clone()).collect();
        let max_vocab = (WORD_ID_MASK as usize).saturating_sub(16);
        for (word, prob) in extra_oov_unigrams {
            if raw_unis.len() >= max_vocab {
                break;
            }
            if !word.is_empty() && existing.insert(word.clone()) {
                raw_unis.push(RawUni {
                    word: word.clone(),
                    prob: to_q1000(*prob),
                    bow: 0,
                });
            }
        }
        drop(existing);

        // Sort unigrams lexicographically by UTF-8 bytes so word_id is binary-searchable!
        raw_unis.sort_unstable_by(|a, b| a.word.as_bytes().cmp(b.word.as_bytes()));
        raw_unis.dedup_by(|a, b| a.word == b.word);
        if raw_unis.len() > WORD_ID_MASK as usize {
            return Err(LmError::Parse("vocab exceeds 19-bit word_id limit".into()));
        }
        vocab_map.reserve(raw_unis.len());
        for (i, u) in raw_unis.iter().enumerate() {
            vocab_map.insert(u.word.clone(), i as u32);
        }
        Ok(())
    };

    for line_res in reader.lines() {
        let line = line_res?;
        let trimmed = line.trim();
        if trimmed.is_empty() {
            continue;
        }
        if trimmed.starts_with('\\') {
            match trimmed {
                "\\1-grams:" => section = 1,
                "\\2-grams:" => {
                    if !vocab_frozen {
                        finalize_vocab(&mut raw_unis, &mut vocab_map)?;
                        vocab_frozen = true;
                    }
                    section = 2;
                }
                "\\3-grams:" => section = 3,
                "\\end\\" => break,
                _ => {}
            }
            continue;
        }

        match section {
            1 => {
                let mut cols = trimmed.split('\t');
                let Some(p_str) = cols.next() else { continue };
                let Some(word) = cols.next() else { continue };
                let prob: f32 = p_str.parse().unwrap_or(-6.0);
                let bow: f32 = cols.next().and_then(|s| s.parse().ok()).unwrap_or(0.0);
                raw_unis.push(RawUni {
                    word: word.to_string(),
                    prob: to_q1000(prob),
                    bow: to_q1000(bow),
                });
            }
            2 => {
                let mut cols = trimmed.split('\t');
                let Some(p_str) = cols.next() else { continue };
                let Some(ng) = cols.next() else { continue };
                let prob: f32 = p_str.parse().unwrap_or(-6.0);
                let bow: f32 = cols.next().and_then(|s| s.parse().ok()).unwrap_or(0.0);
                if let Some(min_p) = opts.min_bigram_prob {
                    if prob < min_p && bow == 0.0 {
                        continue;
                    }
                }
                let mut ws = ng.split(' ');
                let (Some(s1), Some(s2)) = (ws.next(), ws.next()) else { continue };
                let (Some(&w1), Some(&w2)) = (vocab_map.get(s1), vocab_map.get(s2)) else { continue };
                raw_bis.push(RawBi {
                    w1,
                    w2,
                    prob: to_q1000(prob),
                    bow: to_q1000(bow),
                });
            }
            3 => {
                let mut cols = trimmed.split('\t');
                let Some(p_str) = cols.next() else { continue };
                let Some(ng) = cols.next() else { continue };
                let prob: f32 = p_str.parse().unwrap_or(-6.0);
                if let Some(min_p) = opts.min_trigram_prob {
                    if prob < min_p {
                        continue;
                    }
                }
                let mut ws = ng.split(' ');
                let (Some(s1), Some(s2), Some(s3)) = (ws.next(), ws.next(), ws.next()) else {
                    continue;
                };
                let (Some(&w1), Some(&w2), Some(&w3)) =
                    (vocab_map.get(s1), vocab_map.get(s2), vocab_map.get(s3))
                else {
                    continue;
                };
                raw_tris.push(RawTri {
                    w1,
                    w2,
                    w3,
                    prob: to_q1000(prob),
                });
            }
            _ => {}
        }
    }

    if !vocab_frozen {
        finalize_vocab(&mut raw_unis, &mut vocab_map)?;
    }

    let vocab_count = raw_unis.len() as u32;
    let unk_id = vocab_map.get("<unk>").copied().unwrap_or(0);
    let bos_id = vocab_map.get("<s>").copied().unwrap_or(u32::MAX);
    let eos_id = vocab_map.get("</s>").copied().unwrap_or(u32::MAX);
    let unk_prob_q1000 = raw_unis.get(unk_id as usize).map(|u| u.prob as i32).unwrap_or(-6272);

    // Inject supplemental modern bigrams ONLY for words `w1` with sparse ARPA bigram coverage (< 12)
    // and where `(w1, w2)` is absent from ARPA, preserving Kneser-Ney transition calibration on core words.
    if !extra_bigrams.is_empty() {
        let mut arpa_out_deg: Vec<u32> = vec![0; vocab_count as usize];
        let mut existing_bis: rustc_hash::FxHashSet<u64> =
            rustc_hash::FxHashSet::with_capacity_and_hasher(raw_bis.len(), Default::default());
        for b in &raw_bis {
            arpa_out_deg[b.w1 as usize] = arpa_out_deg[b.w1 as usize].saturating_add(1);
            existing_bis.insert(((b.w1 as u64) << 32) | (b.w2 as u64));
        }
        for (s1, s2, prob) in extra_bigrams {
            let (Some(&w1), Some(&w2)) = (vocab_map.get(s1), vocab_map.get(s2)) else {
                continue;
            };
            if w1 == unk_id || w2 == unk_id || arpa_out_deg[w1 as usize] >= 12 {
                continue;
            }
            let key = ((w1 as u64) << 32) | (w2 as u64);
            if existing_bis.insert(key) {
                raw_bis.push(RawBi {
                    w1,
                    w2,
                    prob: to_q1000(*prob),
                    bow: 0,
                });
            }
        }
    }

    // Free vocab_map before big sorting passes to minimize peak compile RAM
    drop(vocab_map);

    // Sort bigrams by (w1, w2) and trigrams by (w1, w2, w3)
    raw_bis.sort_unstable_by_key(|b| ((b.w1 as u64) << 32) | (b.w2 as u64));
    raw_bis.dedup_by(|a, b| a.w1 == b.w1 && a.w2 == b.w2);
    raw_tris.sort_unstable_by_key(|t| (t.w1, t.w2, t.w3));
    raw_tris.dedup_by(|a, b| a.w1 == b.w1 && a.w2 == b.w2 && a.w3 == b.w3);

    // Prune weak tail bigrams that have NO surviving trigram children
    if let Some(min_p) = opts.min_bigram_prob {
        let min_q = to_q1000(min_p);
        let mut tri_parents = rustc_hash::FxHashSet::default();
        for t in &raw_tris {
            tri_parents.insert(((t.w1 as u64) << 32) | (t.w2 as u64));
        }
        raw_bis.retain(|b| b.prob >= min_q || tri_parents.contains(&(((b.w1 as u64) << 32) | (b.w2 as u64))));
    }

    // Build quantile codebooks
    let bi_probs: Vec<i16> = raw_bis.iter().map(|b| b.prob).collect();
    let bi_bows: Vec<i16> = raw_bis.iter().map(|b| b.bow).collect();
    let tri_probs: Vec<i16> = raw_tris.iter().map(|t| t.prob).collect();
    let bi_prob_cb = build_quantile_codebook::<BI_PROB_BINS>(&bi_probs);
    let bi_bow_cb = build_quantile_codebook::<BI_BOW_BINS>(&bi_bows);
    let tri_prob_cb = build_quantile_codebook::<TRI_PROB_BINS>(&tri_probs);
    drop(bi_probs);
    drop(bi_bows);
    drop(tri_probs);

    // Build unigram bigram start offsets + PMI-ranked top-K next-word predictions per w1
    let mut uni_bi_starts = vec![0u32; vocab_count as usize + 1];
    let mut bi_cursor = 0usize;
    let mut predict_offsets = Vec::with_capacity(vocab_count as usize + 1);
    let mut predict_targets: Vec<u32> = Vec::new();
    let mut top_buf: Vec<(i32, i16, u32)> = Vec::new();

    for w1 in 0..vocab_count {
        uni_bi_starts[w1 as usize] = bi_cursor as u32;
        predict_offsets.push(predict_targets.len() as u32);
        top_buf.clear();
        let allow_predict = opts.predict_top_k > 0 && raw_unis[w1 as usize].prob >= -6400;
        while bi_cursor < raw_bis.len() && raw_bis[bi_cursor].w1 == w1 {
            let b = &raw_bis[bi_cursor];
            if allow_predict && b.prob >= -4500 && b.w2 != eos_id && b.w2 != bos_id && b.w2 != unk_id {
                let w2_str = &raw_unis[b.w2 as usize].word;
                let has_word_char = w2_str.chars().any(|c| {
                    c.is_ascii_alphanumeric()
                        || matches!(
                            c as u32,
                            0x4E00..=0x9FFF | 0x3400..=0x4DBF | 0x20000..=0x2A6DF
                        )
                });
                if has_word_char {
                    let score = predict_rank_score(b.prob, raw_unis[b.w2 as usize].prob, w2_str);
                    top_buf.push((score, b.prob, b.w2));
                }
            }
            bi_cursor += 1;
        }
        if allow_predict && !top_buf.is_empty() {
            top_buf.sort_unstable_by(|a, b| {
                b.0.cmp(&a.0)
                    .then_with(|| b.1.cmp(&a.1))
                    .then_with(|| a.2.cmp(&b.2))
            });
            for &(_, _, w2) in top_buf.iter().take(opts.predict_top_k) {
                predict_targets.push(w2);
            }
        }
    }
    uni_bi_starts[vocab_count as usize] = raw_bis.len() as u32;
    predict_offsets.push(predict_targets.len() as u32);

    // Link bigrams -> trigrams in a single linear merge pass!
    let bigram_count = raw_bis.len();
    let bm_words = bigram_count.div_ceil(64);
    let mut tri_bitmap = vec![0u64; bm_words];
    let mut tri_starts: Vec<u32> = Vec::new();
    let mut packed_bigrams: Vec<u32> = Vec::with_capacity(bigram_count);
    let mut packed_trigrams: Vec<[u8; 3]> = Vec::with_capacity(raw_tris.len());

    let mut tri_cur = 0usize;
    for (bi_idx, b) in raw_bis.iter().enumerate() {
        // Advance past any orphan trigrams whose (w1, w2) < (b.w1, b.w2)
        while tri_cur < raw_tris.len() && (raw_tris[tri_cur].w1, raw_tris[tri_cur].w2) < (b.w1, b.w2) {
            tri_cur += 1;
        }
        let tri_begin = packed_trigrams.len() as u32;
        let mut has_tri = false;
        while tri_cur < raw_tris.len() && raw_tris[tri_cur].w1 == b.w1 && raw_tris[tri_cur].w2 == b.w2 {
            has_tri = true;
            let p_idx = quantize(raw_tris[tri_cur].prob, &tri_prob_cb);
            packed_trigrams.push(pack_trigram(raw_tris[tri_cur].w3, p_idx));
            tri_cur += 1;
        }
        if has_tri {
            tri_bitmap[bi_idx >> 6] |= 1u64 << (bi_idx & 63);
            tri_starts.push(tri_begin);
        }
        let p_idx = quantize(b.prob, &bi_prob_cb);
        let bow_idx = quantize(b.bow, &bi_bow_cb);
        packed_bigrams.push(pack_bigram(b.w2, p_idx, bow_idx, has_tri));
    }
    let tri_parent_count = tri_starts.len() as u32;
    tri_starts.push(packed_trigrams.len() as u32);

    // Compute O(1) rank prefix sum blocks over tri_bitmap
    let mut tri_rank_blocks = Vec::with_capacity(bm_words + 1);
    let mut acc = 0u32;
    for &w in &tri_bitmap {
        tri_rank_blocks.push(acc);
        acc += w.count_ones();
    }
    tri_rank_blocks.push(acc);
    debug_assert_eq!(acc, tri_parent_count);

    // Build vocab offsets, string pool, and 256-way first-byte jump table
    let mut word_offsets: Vec<u32> = Vec::with_capacity(vocab_count as usize + 1);
    let mut word_bytes: Vec<u8> = Vec::new();
    let mut jump = [0u32; 257];
    let mut cur_b = 0usize;
    for (i, u) in raw_unis.iter().enumerate() {
        let b0 = u.word.as_bytes().first().copied().unwrap_or(0) as usize;
        while cur_b <= b0 {
            jump[cur_b] = i as u32;
            cur_b += 1;
        }
        word_offsets.push(word_bytes.len() as u32);
        word_bytes.extend_from_slice(u.word.as_bytes());
    }
    word_offsets.push(word_bytes.len() as u32);
    while cur_b <= 256 {
        jump[cur_b] = vocab_count;
        cur_b += 1;
    }

    // Serialize aligned `.nlm` file
    let align8 = |v: &mut Vec<u8>| {
        while v.len() % 8 != 0 {
            v.push(0);
        }
    };

    let mut out = vec![0u8; HEADER_SIZE];
    for &v in &bi_prob_cb { out.extend_from_slice(&v.to_le_bytes()); }
    for &v in &bi_bow_cb { out.extend_from_slice(&v.to_le_bytes()); }
    for &v in &tri_prob_cb { out.extend_from_slice(&v.to_le_bytes()); }
    for &v in &jump { out.extend_from_slice(&v.to_le_bytes()); }
    align8(&mut out);

    let word_offsets_off = out.len() as u32;
    for &v in &word_offsets { out.extend_from_slice(&v.to_le_bytes()); }
    align8(&mut out);

    let word_bytes_off = out.len() as u32;
    out.extend_from_slice(&word_bytes);
    align8(&mut out);

    let unigrams_off = out.len() as u32;
    for (i, u) in raw_unis.iter().enumerate() {
        out.extend_from_slice(&u.prob.to_le_bytes());
        out.extend_from_slice(&u.bow.to_le_bytes());
        out.extend_from_slice(&uni_bi_starts[i].to_le_bytes());
    }
    out.extend_from_slice(&uni_bi_starts[vocab_count as usize].to_le_bytes());
    align8(&mut out);

    let bigrams_off = out.len() as u32;
    for &v in &packed_bigrams { out.extend_from_slice(&v.to_le_bytes()); }
    align8(&mut out);

    let tri_bitmap_off = out.len() as u32;
    for &v in &tri_bitmap { out.extend_from_slice(&v.to_le_bytes()); }
    align8(&mut out);

    let tri_rank_off = out.len() as u32;
    for &v in &tri_rank_blocks { out.extend_from_slice(&v.to_le_bytes()); }
    align8(&mut out);

    let tri_starts_off = out.len() as u32;
    for &v in &tri_starts { out.extend_from_slice(&v.to_le_bytes()); }
    align8(&mut out);

    let trigrams_off = out.len() as u32;
    for tri in &packed_trigrams { out.extend_from_slice(tri); }
    align8(&mut out);

    let predict_offsets_off = out.len() as u32;
    for &v in &predict_offsets { out.extend_from_slice(&v.to_le_bytes()); }
    align8(&mut out);

    let predict_targets_off = out.len() as u32;
    for &v in &predict_targets { out.extend_from_slice(&v.to_le_bytes()); }

    let crc = crc32fast::hash(&out[HEADER_SIZE..]);
    let header = NlmHeader {
        magic: NLM_MAGIC,
        crc32: crc,
        flags: 0,
        vocab_count,
        bigram_count: packed_bigrams.len() as u32,
        tri_parent_count,
        trigram_count: packed_trigrams.len() as u32,
        predict_count: predict_targets.len() as u32,
        unk_id,
        bos_id,
        eos_id,
        unk_prob_q1000,
        word_offsets_off,
        word_bytes_off,
        unigrams_off,
        bigrams_off,
        tri_bitmap_off,
        tri_rank_off,
        tri_starts_off,
        trigrams_off,
        predict_offsets_off,
        predict_targets_off,
    };
    out[0..HEADER_SIZE].copy_from_slice(&header.to_bytes());
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::reader::NlmView;

    #[test]
    fn test_arpa_compile_and_kneser_ney_backoff() {
        let arpa = "\
\\data\\
ngram 1=5
ngram 2=3
ngram 3=1

\\1-grams:
-6.0\t<unk>\t0
-1.0\t<s>\t-0.2
-1.5\t</s>\t0
-2.0\t你\t-0.3
-2.5\t好\t-0.1

\\2-grams:
-0.5\t<s> 你\t-0.15
-0.4\t你 好\t0
-1.2\t好 </s>\t0

\\3-grams:
-0.2\t<s> 你 好

\\end\\
";
        let tmp = std::env::temp_dir().join("nona_lm_unit_test.arpa");
        std::fs::write(&tmp, arpa).unwrap();
        let bytes = compile_arpa_to_bytes(&tmp, &ArpaCompileOptions::default()).unwrap();
        let _ = std::fs::remove_file(&tmp);

        let lm = NlmView::from_bytes(bytes).unwrap();
        let ni = lm.word_id("你").unwrap();
        let hao = lm.word_id("好").unwrap();
        let s0 = lm.bos_state();
        let (p1, s1) = lm.score(s0, ni);
        assert!((p1 - (-500)).abs() <= 50, "expected ~-500, got {p1}");
        let (p2, _s2) = lm.score(s1, hao);
        // Should hit 3-gram `<s> 你 好` = -0.2 (-200)
        assert!((p2 - (-200)).abs() <= 50, "expected trigram ~-200, got {p2}");

        let preds = lm.predict_next("你", 5);
        assert_eq!(preds, vec!["好"]);
    }

    #[test]
    fn test_predict_next_filters_punctuation_and_falls_back_to_bigrams() {
        let arpa = "\
\\data\\
ngram 1=9
ngram 2=5
ngram 3=0

\\1-grams:
-6.0\t<unk>\t0
-1.0\t<s>\t-0.1
-1.5\t</s>\t0
-2.0\t软件\t-0.2
-5.5\t输入法\t-0.2
-1.2\t，\t0
-1.3\t。\t0
-2.4\t开发\t0
-2.6\t框架\t0

\\2-grams:
-0.2\t软件 ，\t0
-0.3\t软件 。\t0
-0.5\t软件 开发\t0
-0.4\t输入法 框架\t0
-0.7\t输入法 ，\t0

\\end\\
";
        let tmp = std::env::temp_dir().join("nona_lm_predict_filter_test.arpa");
        std::fs::write(&tmp, arpa).unwrap();
        let bytes = compile_arpa_to_bytes(&tmp, &ArpaCompileOptions::default()).unwrap();
        let _ = std::fs::remove_file(&tmp);

        let lm = NlmView::from_bytes(bytes).unwrap();
        // Pure punctuation tokens are excluded
        assert_eq!(lm.predict_next("软件", 5), vec!["开发"]);
        // Mid/low-frequency words below predict_top_k cutoff still predict via bigram slice fallback
        assert_eq!(lm.predict_next("输入法", 5), vec!["框架"]);
    }

    #[test]
    fn test_predict_next_pmi_prefers_content_words_over_generic_stopwords() {
        let arpa = "\
\\data\\
ngram 1=7
ngram 2=3
ngram 3=0

\\1-grams:
-6.0\t<unk>\t0
-1.0\t<s>\t-0.1
-1.5\t</s>\t0
-3.0\t今天\t-0.2
-1.35\t的\t0
-3.6\t晚上\t0
-3.9\t天气\t0

\\2-grams:
-1.6\t今天 的\t0
-2.0\t今天 晚上\t0
-2.2\t今天 天气\t0

\\end\\
";
        let tmp = std::env::temp_dir().join("nona_lm_predict_pmi_test.arpa");
        std::fs::write(&tmp, arpa).unwrap();
        let bytes = compile_arpa_to_bytes(&tmp, &ArpaCompileOptions::default()).unwrap();
        let _ = std::fs::remove_file(&tmp);

        let lm = NlmView::from_bytes(bytes).unwrap();
        let preds = lm.predict_next("今天", 3);
        assert_eq!(preds[0], "晚上", "content word 晚上 should outrank 的: {preds:?}");
        assert_eq!(preds[1], "天气", "content word 天气 should outrank 的: {preds:?}");
    }

    #[test]
    fn test_prepared_state_monotonic_matches_score_and_max_hit_bound() {
        let arpa = "\
\\data\\
ngram 1=8
ngram 2=6
ngram 3=2

\\1-grams:
-6.0\t<unk>\t0
-1.0\t<s>\t0.15
-1.5\t</s>\t0
-2.0\t我\t-0.25
-2.2\t们\t0.20
-2.5\t去\t-0.10
-2.8\t北\t0.0
-3.0\t京\t0.0

\\2-grams:
-0.5\t<s> 我\t0.10
-0.4\t我 们\t-0.20
-0.6\t我 去\t0.0
-0.3\t们 去\t0.12
-0.2\t去 北\t0.0
-0.1\t北 京\t0.0

\\3-grams:
-0.15\t<s> 我 们
-0.12\t我 们 去

\\end\\
";
        let tmp = std::env::temp_dir().join("nona_lm_prepared_monotonic_test.arpa");
        std::fs::write(&tmp, arpa).unwrap();
        let bytes = compile_arpa_to_bytes(&tmp, &ArpaCompileOptions::default()).unwrap();
        let _ = std::fs::remove_file(&tmp);

        let lm = NlmView::from_bytes(bytes).unwrap();
        let vocab = lm.vocab_count();
        let mut states = vec![crate::LmState::EMPTY, lm.bos_state()];
        for a in 0..vocab {
            states.push(crate::LmState {
                prev2: crate::format::NONE_WORD,
                prev1: a,
            });
            for b in 0..vocab {
                states.push(crate::LmState { prev2: a, prev1: b });
            }
        }
        // Sorted query stream including duplicates, unk_id, and out-of-range word IDs
        let mut queries: Vec<u32> = (0..vocab).flat_map(|w| [w, w]).collect();
        queries.push(vocab);
        queries.push(vocab + 100);

        for st in states {
            let prep = lm.prepare_state(st);
            let mut tri_lo = prep.tri_start;
            let mut bi_lo = prep.bi_start;
            for &w in &queries {
                let uni = lm.unigram_score(w);
                let (exact, _) = lm.score(st, w);
                let mono = lm.score_prepared_monotonic(&prep, w, uni, &mut tri_lo, &mut bi_lo);
                let single = lm.score_prepared(&prep, w, uni);
                assert_eq!(mono, exact, "monotonic mismatch for state={st:?}, w={w}");
                assert_eq!(single, exact, "single mismatch for state={st:?}, w={w}");
                let upper = prep.max_hit_q1000.max(prep.bi_bow_q1000 + uni);
                assert!(
                    exact <= upper,
                    "upper bound violated for state={st:?}, w={w}: exact={exact} > upper={upper}"
                );
            }
        }
    }
}
