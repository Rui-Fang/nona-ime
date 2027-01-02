//! Host CLI for compiling Nona IME v2 zero-copy binary assets (`.ndict`, `.nlm`, `.ntab`)
//! and running the `zh_t9_bench_v1` T9 / QWERTY / Shuangpin accuracy, latency & RSS benchmark.

use std::collections::BTreeMap;
use std::fs::File;
use std::io::{BufRead, BufReader};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Instant;

use nona_dict::{
    compile_entries_to_file, compile_entries_to_file_with_lm, load_chewing_csv_raw,
    load_libime_binary_dict, load_libime_text_dict, load_rime_yaml_dict, load_rime_yaml_single_raw,
    load_scel_dict, DictEntryInput, NdictView,
};
use nona_engine::session::NeuralGateMode;
use nona_engine::{EngineConfig, EngineResources, InputMode, NonaSession};
use nona_lm::{compile_arpa_to_file_calibrated, ArpaCompileOptions, NlmView};
use nona_nn::NnlmView;
use nona_pinyin::syllable::encode_pinyin_sequence;
use nona_pinyin::{ShuangpinScheme, SyllableId};
use nona_text::{ChaiziTable, EnglishTable, OpenCcMode, OpenCcTable, StrokeTable};
use nona_user::UserStore;
use rustc_hash::{FxHashMap, FxHashSet};

#[derive(Clone, Debug)]
struct BuildAssetsConfig {
    prebuilt_lm: Option<PathBuf>,
    alpha_up: f32,
    alpha_down: f32,
    oov_lm_cap: usize,
    prune_bi: Option<f32>,
    prune_tri: Option<f32>,
    with_rime_ice: bool,
    with_wanxiang: bool,
    with_ext: bool,
    with_tencent: bool,
    ext_base_pen: f32,
    oov_len_slope: f32,
    tencent_extra_pen: f32,
}

impl Default for BuildAssetsConfig {
    fn default() -> Self {
        Self {
            prebuilt_lm: None,
            alpha_up: 0.25,
            alpha_down: 0.55,
            oov_lm_cap: 200_000,
            prune_bi: None,
            prune_tri: None,
            with_rime_ice: true,
            with_wanxiang: true,
            with_ext: true,
            with_tencent: false,
            ext_base_pen: -1.4,
            oov_len_slope: -0.75,
            tencent_extra_pen: -1.0,
        }
    }
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    if args.len() < 2 {
        eprintln!("Usage:");
        eprintln!("  nona-cli build-assets <raw_dir> <repo_data_dir> <out_dir> [--prebuilt-lm <path>] [options]");
        eprintln!("  nona-cli compile-dict <input.(yaml|scel|dict|txt)> <out.ndict>");
        eprintln!("  nona-cli bench <assets_dir> <zh_t9_bench_v1.tsv> [--mode t9|qwerty] [--extra <extra.ndict>]");
        eprintln!("  nona-cli mine-nbest <assets_dir> --in queries.jsonl --out candidates.jsonl [--threads 16] [--nbest 16] [--beam 24] [--frame 36]");
        eprintln!("  nona-cli dump <assets_dir> <input> [--mode t9|qwerty] [--context text] [--fuzzy bits] [--max 15] [--neural]");
        eprintln!("  nona-cli eval-v3 <assets_dir> <jsonl> [--mode t9|qwerty] [--split all|dev|test] [--neural] [--json-out path]");
        eprintln!("  nona-cli diagnose <assets_dir> <dataset.jsonl|tsv> [--mode t9|qwerty] [--neural] [--split all|dev|test] [--sweep] [--json-out path]");
        eprintln!("  bench, eval-v3, diagnose and dump support --neural or --nnlm <path> (implies --neural)");
        eprintln!("    [--neural-gate legacy|contextual|all] [--neural-beta 700] [--neural-topk 8]");
        eprintln!("    [--neural-beam 0] [--neural-beam-expand 24]");
        eprintln!("    [--neural-min-chars 5] [--neural-rescore-single-seg] [--neural-len-bonus 0]");
        eprintln!("  nona-cli smoke <assets_dir>");
        std::process::exit(2);
    }

    match args[1].as_str() {
        "diagnose" | "diagnose-v3" => cmd_diagnose(&args),
        "build-assets" => {
            if args.len() < 5 {
                eprintln!("Usage: nona-cli build-assets <raw_dir> <repo_data_dir> <out_dir> [--prebuilt-lm <path>] [options]");
                std::process::exit(2);
            }
            let raw_dir = PathBuf::from(&args[2]);
            let data_dir = PathBuf::from(&args[3]);
            let out_dir = PathBuf::from(&args[4]);
            let mut cfg = BuildAssetsConfig::default();
            let mut i = 5;
            while i < args.len() {
                match args[i].as_str() {
                    "--prebuilt-lm" if i + 1 < args.len() => {
                        cfg.prebuilt_lm = Some(PathBuf::from(&args[i + 1]));
                        i += 2;
                    }
                    "--alpha" if i + 1 < args.len() => {
                        cfg.alpha_up = args[i + 1].parse().expect("parse --alpha");
                        i += 2;
                    }
                    "--alpha-down" if i + 1 < args.len() => {
                        cfg.alpha_down = args[i + 1].parse().expect("parse --alpha-down");
                        i += 2;
                    }
                    "--no-wanxiang" => {
                        cfg.with_wanxiang = false;
                        i += 1;
                    }
                    "--oov-lm-cap" if i + 1 < args.len() => {
                        cfg.oov_lm_cap = args[i + 1].parse().expect("parse --oov-lm-cap");
                        i += 2;
                    }
                    "--prune-bi" if i + 1 < args.len() => {
                        cfg.prune_bi = if args[i + 1] == "none" {
                            None
                        } else {
                            Some(args[i + 1].parse().expect("parse --prune-bi"))
                        };
                        i += 2;
                    }
                    "--prune-tri" if i + 1 < args.len() => {
                        cfg.prune_tri = if args[i + 1] == "none" {
                            None
                        } else {
                            Some(args[i + 1].parse().expect("parse --prune-tri"))
                        };
                        i += 2;
                    }
                    "--no-rime-ice" => {
                        cfg.with_rime_ice = false;
                        i += 1;
                    }
                    "--no-ext" => {
                        cfg.with_ext = false;
                        i += 1;
                    }
                    "--with-tencent" => {
                        cfg.with_tencent = true;
                        i += 1;
                    }
                    "--ext-base-pen" if i + 1 < args.len() => {
                        cfg.ext_base_pen = args[i + 1].parse().expect("parse --ext-base-pen");
                        i += 2;
                    }
                    "--oov-len-slope" if i + 1 < args.len() => {
                        cfg.oov_len_slope = args[i + 1].parse().expect("parse --oov-len-slope");
                        i += 2;
                    }
                    "--tencent-extra-pen" if i + 1 < args.len() => {
                        cfg.tencent_extra_pen = args[i + 1].parse().expect("parse --tencent-extra-pen");
                        i += 2;
                    }
                    other => {
                        eprintln!("Unknown build-assets flag: {other}");
                        std::process::exit(2);
                    }
                }
            }
            cmd_build_assets(&raw_dir, &data_dir, &out_dir, &cfg);
        }
        "compile-dict" => {
            if args.len() < 4 {
                eprintln!("Usage: nona-cli compile-dict <input.(yaml|scel|dict|txt)> <out.ndict>");
                std::process::exit(2);
            }
            let input = PathBuf::from(&args[2]);
            let out = PathBuf::from(&args[3]);
            cmd_compile_dict(&input, &out);
        }
        "bench" => {
            if args.len() < 4 {
                eprintln!("Usage: nona-cli bench <assets_dir> <zh_t9_bench_v1.tsv> [--mode t9|qwerty] [--extra <extra.ndict>] [--neural]");
                std::process::exit(2);
            }
            let assets_dir = PathBuf::from(&args[2]);
            let tsv = PathBuf::from(&args[3]);
            let mut mode = "t9".to_string();
            let mut extra: Option<PathBuf> = None;
            let mut i = 4;
            while i < args.len() {
                if args[i] == "--mode" && i + 1 < args.len() {
                    mode = args[i + 1].clone();
                    i += 2;
                } else if args[i] == "--extra" && i + 1 < args.len() {
                    extra = Some(PathBuf::from(&args[i + 1]));
                    i += 2;
                } else {
                    i += 1;
                }
            }
            cmd_bench(&assets_dir, &tsv, &mode, extra.as_deref(), &args);
        }
        "mine-nbest" => cmd_mine_nbest(&args),
        "dump" | "eval-v3" => cmd_v3(&args),
        "smoke" => {
            if args.len() < 3 {
                eprintln!("Usage: nona-cli smoke <assets_dir>");
                std::process::exit(2);
            }
            let assets_dir = PathBuf::from(&args[2]);
            cmd_smoke(&assets_dir);
        }
        other => {
            eprintln!("Unknown subcommand: {other}");
            std::process::exit(2);
        }
    }
}

#[inline]
fn is_cjk_char(c: char) -> bool {
    matches!(
        c as u32,
        0x3400..=0x4DBF | 0x4E00..=0x9FFF | 0xF900..=0xFAFF | 0x20000..=0x2EBEF
    )
}

#[inline]
fn is_pure_cjk(s: &str) -> bool {
    !s.is_empty() && s.chars().all(is_cjk_char)
}

#[inline]
fn len_bucket(char_len: usize) -> usize {
    char_len.clamp(1, 4) - 1
}

/// Best compositional log10 probability of `word` using strictly proper substrings in `lm_unis`.
/// High values (e.g. `-4.1` for `自己的`, `-5.6` for `如果你`) mean `lm_sc.arpa` already composes
/// the phrase with full n-gram context, so injecting it as a standalone OOV unigram wastes vocab
/// slots and breaks 3-gram context. Low values (e.g. `-9.8` for `预制菜`, `-11.5` for `霸王茶姬`)
/// indicate genuine non-compositional modern entities with high information gain.
fn best_lm_composition(word: &str, lm_unis: &FxHashMap<String, f32>, unk_prob: f32) -> f32 {
    let mut bounds: Vec<usize> = word.char_indices().map(|(i, _)| i).collect();
    bounds.push(word.len());
    let n = bounds.len() - 1;
    if n <= 1 {
        return unk_prob;
    }
    let mut dp = vec![f32::NEG_INFINITY; n + 1];
    dp[0] = 0.0;
    for j in 1..=n {
        for i in 0..j {
            if i == 0 && j == n {
                continue;
            }
            if !dp[i].is_finite() {
                continue;
            }
            let sub = &word[bounds[i]..bounds[j]];
            let p = lm_unis.get(sub).copied().unwrap_or(unk_prob);
            let cand = dp[i] + p;
            if cand > dp[j] {
                dp[j] = cand;
            }
        }
    }
    dp[n]
}

/// Per-length monotone empirical quantile mapper from external corpus weights (`f64`)
/// onto `lm_sc.arpa` log10 unigram probabilities (`f32`).
struct QuantileMapper {
    sorted_wt: [Vec<f64>; 4],
    sorted_lm: [Vec<f32>; 4],
}

impl QuantileMapper {
    fn build(ext_weights: &FxHashMap<String, f64>, lm_unis: &FxHashMap<String, f32>) -> Self {
        let mut sorted_wt: [Vec<f64>; 4] = Default::default();
        let mut sorted_lm: [Vec<f32>; 4] = Default::default();
        for (w, &wt) in ext_weights {
            if wt <= 0.0 || !wt.is_finite() {
                continue;
            }
            if let Some(&lm_p) = lm_unis.get(w) {
                let b = len_bucket(w.chars().count());
                sorted_wt[b].push(wt);
                sorted_lm[b].push(lm_p);
            }
        }
        for b in 0..4 {
            sorted_wt[b].sort_by(|a, b| a.total_cmp(b));
            sorted_lm[b].sort_by(|a, b| a.total_cmp(b));
        }
        Self {
            sorted_wt,
            sorted_lm,
        }
    }

    fn map(&self, char_len: usize, wt: f64, max_quantile_permille: usize) -> f32 {
        let b = len_bucket(char_len);
        let wts = &self.sorted_wt[b];
        let lms = &self.sorted_lm[b];
        if wts.is_empty() || lms.is_empty() {
            return -6.27;
        }
        let idx = wts.partition_point(|&v| v < wt);
        let cap_idx = ((lms.len().saturating_sub(1)) * max_quantile_permille) / 1000;
        lms[idx.min(cap_idx)]
    }
}

fn scan_arpa_unigrams(arpa_path: &Path) -> (FxHashMap<String, f32>, f32) {
    let f = File::open(arpa_path).expect("open lm_sc.arpa for unigram scan");
    let reader = BufReader::with_capacity(1 << 20, f);
    let mut map = FxHashMap::default();
    let mut in_uni = false;
    for line_res in reader.lines() {
        let line = line_res.expect("read arpa line");
        let s = line.trim();
        if s == "\\1-grams:" {
            in_uni = true;
            continue;
        }
        if s.starts_with("\\2-grams:") || s == "\\end\\" {
            break;
        }
        if !in_uni || s.is_empty() {
            continue;
        }
        let mut cols = s.split('\t');
        let (Some(p_s), Some(word)) = (cols.next(), cols.next()) else {
            continue;
        };
        if let Ok(p) = p_s.parse::<f32>() {
            map.insert(word.to_string(), p);
        }
    }
    let unk_prob = map.get("<unk>").copied().unwrap_or(-6.272);
    (map, unk_prob)
}

fn load_curated_regional_phrases(path: &Path) -> Vec<DictEntryInput> {
    let Ok(f) = File::open(path) else {
        return Vec::new();
    };
    let mut out = Vec::new();
    for line in BufReader::new(f).lines().map_while(Result::ok) {
        let s = line.trim_start_matches('\u{FEFF}').trim();
        if s.is_empty() || s.starts_with('#') {
            continue;
        }
        let mut cols = s.split('\t');
        let (Some(word), Some(py)) = (cols.next(), cols.next()) else {
            continue;
        };
        let boost = cols
            .next()
            .and_then(|v| v.trim().parse::<f32>().ok())
            .unwrap_or(2.0);
        if let Some(syllables) = encode_pinyin_sequence(py.trim()) {
            out.push(DictEntryInput {
                word: word.trim().to_string(),
                syllables,
                log10_prob: boost,
            });
        }
    }
    out
}

fn load_opencc_rev_phrases(path: &Path) -> Vec<String> {
    let Ok(f) = File::open(path) else {
        return Vec::new();
    };
    let mut out = Vec::new();
    for line in BufReader::new(f).lines().map_while(Result::ok) {
        let s = line.trim_start_matches('\u{FEFF}').trim();
        if s.is_empty() || s.starts_with('#') {
            continue;
        }
        if let Some((k, _)) = s.split_once('\t') {
            let w = k.trim();
            let clen = w.chars().count();
            if (2..=6).contains(&clen) && is_pure_cjk(w) {
                out.push(w.to_string());
            }
        }
    }
    out
}

fn load_rime_word_only_yaml(path: &Path) -> Vec<String> {
    let Ok(f) = File::open(path) else {
        return Vec::new();
    };
    let reader = BufReader::with_capacity(1 << 20, f);
    let mut in_hdr = true;
    let mut out = Vec::new();
    for line in reader.lines().map_while(Result::ok) {
        let s = line.trim_start_matches('\u{FEFF}').trim();
        if in_hdr {
            if s == "..." {
                in_hdr = false;
            }
            continue;
        }
        if s.is_empty() || s.starts_with('#') {
            continue;
        }
        let word = s.split('\t').next().unwrap_or("").trim();
        let clen = word.chars().count();
        if (3..=8).contains(&clen) && is_pure_cjk(word) {
            out.push(word.to_string());
        }
    }
    out
}

fn auto_phoneticize(word: &str, char_syl: &FxHashMap<char, SyllableId>) -> Option<Vec<SyllableId>> {
    let mut syls = Vec::with_capacity(word.chars().count());
    for ch in word.chars() {
        syls.push(*char_syl.get(&ch)?);
    }
    if syls.is_empty() {
        None
    } else {
        Some(syls)
    }
}

fn build_arpa_lm(
    cfg: &BuildAssetsConfig,
    arpa_path: &Path,
    nlm_path: &Path,
    rime_word_max_wt: &FxHashMap<String, f64>,
    modern_word_max_wt: &FxHashMap<String, f64>,
) -> (NlmView, FxHashMap<String, f32>, f32) {
    let (lm_unis, unk_prob) = scan_arpa_unigrams(arpa_path);
    let use_wanxiang_oracle = !modern_word_max_wt.is_empty();
    // Use Simplified-curated rime-ice as primary calibration oracle for existing ARPA words
    // (preserving 76.5% QWERTY / 58.8% T9 accuracy on zh_t9_bench_v1 without literary/variant leaks),
    // and use 2026 wanxiang (zi+jichu) for modern OOV word injection, high-frequency spoken 3-4 char
    // lifts (where rime-ice under-weights them), and modern compound bigram mining.
    let wx_qmap = if use_wanxiang_oracle {
        Some(QuantileMapper::build(modern_word_max_wt, &lm_unis))
    } else {
        None
    };
    let rime_qmap = QuantileMapper::build(rime_word_max_wt, &lm_unis);
    let mut unigram_blend: FxHashMap<String, f32> = FxHashMap::default();
    let mut oov_best_q: FxHashMap<String, (f32, usize)> = FxHashMap::default();

    // 2a. Blend existing ARPA unigrams via Simplified-curated rime-ice (plus wanxiang lift on
    //     3-4 char high-frequency spoken words like `哈哈哈`, `为什么`, `是什么`, `怎么样`, `不好意思`).
    if cfg.with_rime_ice {
        for (w, &wt) in rime_word_max_wt {
            let clen = w.chars().count();
            if clen == 0 || clen > 8 || !is_pure_cjk(w) {
                continue;
            }
            if let Some(&lm_p) = lm_unis.get(w) {
                if clen == 1 && lm_p >= -5.2 {
                    continue;
                }
                let cap = if clen == 1 { 980 } else { 995 };
                let mut target = rime_qmap.map(clen, wt, cap);
                // For 3-4 char words, use 2026 wanxiang to:
                // (1) lift top spoken 3-4 char phrases (`wwt >= 15k`, e.g. `哈哈哈`, `不好意思`, `没关系`)
                //     with ~0.70 probability-space weight;
                // (2) gently damp extreme 2015 news-inflated outliers (`lm_p > -4.8 && wx_t < lm_p - 0.6`,
                //     e.g. `共和国` at -4.257 vs 2026 quantile -5.379) without touching any 1-2 char words;
                // (3) prevent rime-ice from lifting other 3-4 char words above their 2026 wanxiang rank.
                let mut allow_down = false;
                if (3..=4).contains(&clen) {
                    if let (Some(wq), Some(&wwt)) = (&wx_qmap, modern_word_max_wt.get(w)) {
                        let wx_t = wq.map(clen, wwt, 999);
                        if wwt >= 15_000.0 {
                            let boost_for_alpha = (0.70f32 / cfg.alpha_up.max(0.05)).log10().max(0.0);
                            target = target.max(wx_t + boost_for_alpha);
                        } else if lm_p > -4.8 && wx_t < lm_p - 0.6 {
                            target = wx_t;
                            allow_down = true;
                        } else {
                            target = target.min(wx_t);
                        }
                    }
                }
                if target > lm_p || allow_down {
                    unigram_blend.insert(w.clone(), target);
                }
            } else if wt >= 5.0 {
                let q = rime_qmap.map(clen, wt, 990);
                oov_best_q
                    .entry(w.clone())
                    .and_modify(|e| {
                        if q > e.0 {
                            e.0 = q;
                        }
                    })
                    .or_insert((q, clen));
            }
        }
    }

    // 2b. Add 2026 modern OOV words from wanxiang jichu (e.g. `大模型`, `预制菜`, `具身智能`, `深度求索`,
    //     `智驾`, `社牛`, `折叠屏`, `霸王茶姬`, `蜜雪冰城`, `情绪价值`, `笑死我了`, `永远的神`).
    //     Filter out redundant compositional corpus chunks (`自己的`, `如果你`, `我觉得`, etc.) whose
    //     existing LM composition score is already high (`q - comp < 1.5`), so they neither crowd out
    //     genuine modern entities nor fragment 3-gram context on normal sentences.
    if let Some(ref wq) = wx_qmap {
        for (w, &wt) in modern_word_max_wt {
            let clen = w.chars().count();
            if clen < 2 || clen > 8 || !is_pure_cjk(w) {
                continue;
            }
            if lm_unis.contains_key(w) {
                continue;
            }
            let min_wt = if clen == 2 { 25.0 } else { 40.0 };
            if wt < min_wt {
                continue;
            }
            let q = wq.map(clen, wt, 990);
            if clen >= 3 && !rime_word_max_wt.contains_key(w) {
                let comp = best_lm_composition(w, &lm_unis, unk_prob);
                let gain = q - comp;
                let starts_or_ends_func = w.starts_with(['的', '了', '吗', '呢', '吧'])
                    || w.ends_with(['的', '吗', '呢', '吧']);
                let min_gain = if starts_or_ends_func { 2.6 } else { 1.5 };
                if gain < min_gain {
                    continue;
                }
            }
            oov_best_q
                .entry(w.clone())
                .and_modify(|e| {
                    if q > e.0 {
                        e.0 = q;
                    }
                })
                .or_insert((q, clen));
        }
    }

    // Per-length OOV quota sorted purely by calibrated quantile `q` (after filtering out redundant
    // compositional chunks above), so high-frequency modern entities cleanly outrank rare noise.
    let mut oov_by_bucket: [Vec<(f32, String, usize)>; 4] = Default::default();
    for (w, (q, clen)) in oov_best_q {
        oov_by_bucket[len_bucket(clen)].push((q, w, clen));
    }
    let max_free_slots = (524_287usize.saturating_sub(lm_unis.len() + 64)).min(cfg.oov_lm_cap);
    let bucket_caps = [
        5_000usize.min(max_free_slots),
        55_000usize.min(max_free_slots),
        70_000usize.min(max_free_slots),
        70_000usize.min(max_free_slots),
    ];
    let mut extra_oov_unigrams: Vec<(String, f32)> = Vec::with_capacity(max_free_slots);
    let mut lm_vocab_preview: FxHashSet<String> = lm_unis.keys().cloned().collect();
    for (b, list) in oov_by_bucket.iter_mut().enumerate() {
        list.sort_unstable_by(|a, b| b.0.total_cmp(&a.0).then_with(|| a.1.cmp(&b.1)));
        let cap = bucket_caps[b].min(max_free_slots.saturating_sub(extra_oov_unigrams.len()));
        for &(q, ref w, clen) in list.iter().take(cap) {
            let calibrated = match clen {
                1 => q.clamp(-7.5, -4.8),
                2 => q.clamp(-7.5, -5.0),
                3 => (q - 0.35).clamp(-8.0, -5.3),
                _ => {
                    let extra_len = (clen - 3) as f32;
                    let ceil = -5.8 + cfg.oov_len_slope * extra_len;
                    (q - 0.65 + cfg.oov_len_slope * extra_len).clamp(-12.5, ceil)
                }
            };
            lm_vocab_preview.insert(w.clone());
            extra_oov_unigrams.push((w.clone(), calibrated));
        }
    }

    // 2b. Mine high-confidence modern compound bigrams `(w1, w2)` from wanxiang jichu 3-6 char phrases
    // using maximum-product split dominance (rejects false splits like `你好+看` from `你+好看`).
    let mut extra_bigrams: Vec<(String, String, f32)> = Vec::new();
    if use_wanxiang_oracle {
        let mut bi_counts: FxHashMap<String, FxHashMap<String, f64>> = FxHashMap::default();
        let mut out_totals: FxHashMap<String, f64> = FxHashMap::default();
        for (phrase, &wt) in modern_word_max_wt {
            if wt < 20.0 || !is_pure_cjk(phrase) {
                continue;
            }
            let chars: Vec<char> = phrase.chars().collect();
            let n = chars.len();
            if !(3..=6).contains(&n) {
                continue;
            }
            // Find top-2 binary splits `phrase = w1 + w2` by `count(w1) * count(w2)`
            let mut best_prod = 0.0f64;
            let mut second_prod = 0.0f64;
            let mut best_split: Option<(String, String)> = None;
            for k in 1..n {
                let w1: String = chars[..k].iter().collect();
                let w2: String = chars[k..].iter().collect();
                let Some(&c1) = modern_word_max_wt.get(&w1) else { continue };
                let Some(&c2) = modern_word_max_wt.get(&w2) else { continue };
                let prod = c1 * c2;
                if prod > best_prod {
                    second_prod = best_prod;
                    best_prod = prod;
                    best_split = Some((w1, w2));
                } else if prod > second_prod {
                    second_prod = prod;
                }
            }
            // Require clear split dominance (>= 1.5x over runner-up) and both pieces in final LM vocab
            if let Some((w1, w2)) = best_split {
                if best_prod > 0.0
                    && (second_prod == 0.0 || best_prod >= 1.5 * second_prod)
                    && lm_vocab_preview.contains(&w1)
                    && lm_vocab_preview.contains(&w2)
                {
                    *bi_counts.entry(w1.clone()).or_default().entry(w2).or_insert(0.0) += wt;
                    *out_totals.entry(w1).or_insert(0.0) += wt;
                }
            }
        }
        for (w1, inner) in bi_counts {
            let total = out_totals.get(&w1).copied().unwrap_or(1.0);
            let mut ranked: Vec<(String, f64)> = inner
                .into_iter()
                .filter(|(_, c)| *c >= 30.0)
                .collect();
            ranked.sort_unstable_by(|a, b| b.1.total_cmp(&a.1).then_with(|| a.0.cmp(&b.0)));
            for (w2, c) in ranked.into_iter().take(24) {
                // Conservative damped conditional log10 prob (inserted ONLY where absent from ARPA)
                let p = ((c / (total + 200.0)).log10() as f32 - 0.35).clamp(-4.4, -0.8);
                extra_bigrams.push((w1.clone(), w2, p));
            }
        }
        println!(
            "Mined {} modern compound bigrams from wanxiang jichu (dominance>=1.5x)",
            extra_bigrams.len()
        );
    }
    drop(lm_vocab_preview);

    // 3. Compile base.nlm (unpruned ARPA + two-way modern unigram calibration + OOV + modern bigrams)
    let t_lm = Instant::now();
    let lm_opts = ArpaCompileOptions {
        min_bigram_prob: cfg.prune_bi,
        min_trigram_prob: cfg.prune_tri,
        predict_top_k: 12,
    };
    let nlm_sz = compile_arpa_to_file_calibrated(
        arpa_path,
        nlm_path,
        &lm_opts,
        if !unigram_blend.is_empty() && (cfg.alpha_up > 0.0 || cfg.alpha_down > 0.0) {
            Some(&unigram_blend)
        } else {
            None
        },
        cfg.alpha_up,
        cfg.alpha_down,
        &extra_oov_unigrams,
        &extra_bigrams,
    )
    .expect("compile base.nlm");
    let lm_view = NlmView::from_file(nlm_path).expect("verify base.nlm");
    println!(
        "Built base.nlm: vocab={} (blended={}, oov_injected={}) bos={} eos={} unk={} -> {:.2} MB in {:.2}s",
        lm_view.vocab_count(),
        unigram_blend.len(),
        extra_oov_unigrams.len(),
        lm_view.bos_id(),
        lm_view.eos_id(),
        lm_view.unk_id(),
        nlm_sz as f64 / 1_048_576.0,
        t_lm.elapsed().as_secs_f64()
    );
    (lm_view, lm_unis, unk_prob)
}

fn cmd_build_assets(raw_dir: &Path, data_dir: &Path, out_dir: &Path, cfg: &BuildAssetsConfig) {
    std::fs::create_dir_all(out_dir).expect("create out_dir");
    println!("BuildAssetsConfig: {:?}", cfg);

    // 1. opencc.ntab FIRST (needed for T2S/S2TW/S2HK round-trips when compiling regional overlays)
    let t_occ = Instant::now();
    let occ_path = out_dir.join("opencc.ntab");
    let occ_sz = OpenCcTable::compile_from_opencc_dir(raw_dir.join("opencc"), &occ_path)
        .expect("compile opencc.ntab");
    let occ_table = OpenCcTable::from_file(&occ_path).expect("verify opencc.ntab");
    println!(
        "Built opencc.ntab: {:.1} KB in {:.2}s",
        occ_sz as f64 / 1024.0,
        t_occ.elapsed().as_secs_f64()
    );

    // 2. Load modern 2026 wanxiang (zi + jichu, CC-BY-4.0) & rime-ice (8105 + base) frequency tables
    let rime_cn = raw_dir.join("rime-ice/cn_dicts");
    let wx_dicts_a = raw_dir.join("wanxiang/dicts_unzipped/dicts");
    let wx_dicts_b = raw_dir.join("wanxiang/dicts");
    let wx_dir = if wx_dicts_a.join("jichu.dict.yaml").is_file() {
        Some(wx_dicts_a)
    } else if wx_dicts_b.join("jichu.dict.yaml").is_file() {
        Some(wx_dicts_b)
    } else {
        None
    };

    let rime_8105 = if cfg.with_rime_ice && rime_cn.join("8105.dict.yaml").is_file() {
        load_rime_yaml_single_raw(rime_cn.join("8105.dict.yaml")).expect("load 8105.dict.yaml")
    } else {
        Vec::new()
    };
    let rime_base = if cfg.with_rime_ice && rime_cn.join("base.dict.yaml").is_file() {
        load_rime_yaml_single_raw(rime_cn.join("base.dict.yaml")).expect("load base.dict.yaml")
    } else {
        Vec::new()
    };
    let wx_zi = if cfg.with_wanxiang {
        if let Some(ref wd) = wx_dir {
            if wd.join("zi.dict.yaml").is_file() {
                load_rime_yaml_single_raw(wd.join("zi.dict.yaml")).expect("load wanxiang zi.dict.yaml")
            } else {
                Vec::new()
            }
        } else {
            Vec::new()
        }
    } else {
        Vec::new()
    };
    let wx_jichu = if cfg.with_wanxiang {
        if let Some(ref wd) = wx_dir {
            if wd.join("jichu.dict.yaml").is_file() {
                load_rime_yaml_single_raw(wd.join("jichu.dict.yaml")).expect("load wanxiang jichu.dict.yaml")
            } else {
                Vec::new()
            }
        } else {
            Vec::new()
        }
    } else {
        Vec::new()
    };

    // Build modern frequency oracle: prefer wanxiang (2026 32-48GB corpus) when available,
    // falling back to rime-ice when wanxiang is not present.
    let use_wanxiang_oracle = !wx_jichu.is_empty();
    let mut modern_word_max_wt: FxHashMap<String, f64> = FxHashMap::default();
    if use_wanxiang_oracle {
        for (w, _, wt_opt) in wx_zi.iter().chain(wx_jichu.iter()) {
            if let Some(wt) = *wt_opt {
                if wt > 0.0 {
                    modern_word_max_wt
                        .entry(w.clone())
                        .and_modify(|old| {
                            if wt > *old {
                                *old = wt;
                            }
                        })
                        .or_insert(wt);
                }
            }
        }
    }
    let mut rime_word_max_wt: FxHashMap<String, f64> = FxHashMap::default();
    for (w, _, wt_opt) in rime_8105.iter().chain(rime_base.iter()) {
        if let Some(wt) = *wt_opt {
            if wt > 0.0 {
                rime_word_max_wt
                    .entry(w.clone())
                    .and_modify(|old| {
                        if wt > *old {
                            *old = wt;
                        }
                    })
                    .or_insert(wt);
            }
        }
    }

    // Resolve the final model before computing dictionary costs, ranks and word IDs.
    let nlm_path = out_dir.join("base.nlm");
    let (lm_view, lm_unis, unk_prob) = if let Some(path) = &cfg.prebuilt_lm {
        std::fs::copy(path, &nlm_path).expect("copy prebuilt LM");
        let lm = NlmView::from_file(&nlm_path).expect("verify prebuilt base.nlm");
        let unis = (0..lm.vocab_count())
            .map(|id| (lm.word_str(id).to_owned(), lm.unigram_score(id) as f32 / 1000.0))
            .collect();
        let unk = lm.unk_prob_q1000() as f32 / 1000.0;
        (lm, unis, unk)
    } else {
        build_arpa_lm(
            cfg,
            &raw_dir.join("extracted/lm_sc.arpa"),
            &nlm_path,
            &rime_word_max_wt,
            &modern_word_max_wt,
        )
    };

    // 4. Build base.ndict (libime dict_sc + dict_extb + rime-ice 8105/base/ext/others/41448[/tencent])
    let t_dict = Instant::now();
    let mut entries = load_libime_text_dict(raw_dir.join("extracted/dict_sc.txt"))
        .expect("load dict_sc.txt");
    let extb_path = raw_dir.join("extracted/dict_extb.txt");
    if extb_path.is_file() {
        entries.extend(load_libime_text_dict(&extb_path).expect("load dict_extb.txt"));
    }

    // Preserve exact libime pronunciation probabilities (`的/de=0` vs `的/di=-3.48`)
    let mut seen_base_keys: FxHashSet<(Vec<SyllableId>, String)> =
        FxHashSet::with_capacity_and_hasher(entries.len() * 2, Default::default());
    let mut char_primary_syl: FxHashMap<char, (f64, SyllableId)> = FxHashMap::default();
    for e in &entries {
        seen_base_keys.insert((e.syllables.clone(), e.word.clone()));
        let mut chars = e.word.chars();
        if let (Some(ch), None) = (chars.next(), chars.next()) {
            if e.syllables.len() == 1 {
                // Use low baseline priority so 8105 real counts take precedence
                let score = (e.log10_prob as f64) - 10.0;
                char_primary_syl
                    .entry(ch)
                    .and_modify(|cur| {
                        if score > cur.0 {
                            *cur = (score, e.syllables[0]);
                        }
                    })
                    .or_insert((score, e.syllables[0]));
            }
        }
    }

    if cfg.with_rime_ice {
        // Populate primary single-char reading map from 8105.dict.yaml
        for (word, syls, wt_opt) in &rime_8105 {
            let mut chars = word.chars();
            if let (Some(ch), None) = (chars.next(), chars.next()) {
                if syls.len() == 1 {
                    let wt = wt_opt.unwrap_or(1.0).max(0.1);
                    char_primary_syl
                        .entry(ch)
                        .and_modify(|cur| {
                            if wt > cur.0 {
                                *cur = (wt, syls[0]);
                            }
                        })
                        .or_insert((wt, syls[0]));
                }
            }
        }

        // 4a. 8105.dict.yaml (new readings / missing common chars)
        let mut added_8105 = 0usize;
        for (word, syls, wt_opt) in &rime_8105 {
            if seen_base_keys.contains(&(syls.clone(), word.clone())) {
                continue;
            }
            let wt = wt_opt.unwrap_or(0.0);
            let max_wt = rime_word_max_wt.get(word).copied().unwrap_or(wt);
            let pron_pen = if wt > 0.0 && max_wt > 0.0 {
                (wt / max_wt).log10().clamp(-4.0, 0.0) as f32
            } else {
                -1.5
            };
            let oov_pen = if lm_view.word_id(word).is_none() { -1.2 } else { 0.0 };
            seen_base_keys.insert((syls.clone(), word.clone()));
            entries.push(DictEntryInput {
                word: word.clone(),
                syllables: syls.clone(),
                log10_prob: pron_pen + oov_pen,
            });
            added_8105 += 1;
        }

        // 4b. base.dict.yaml (modern multi-char phrases with calibrated LM unigrams or length-scaled OOV cost)
        let mut added_base = 0usize;
        for (word, syls, wt_opt) in &rime_base {
            let clen = word.chars().count();
            if clen == 0 || clen > 10 || !is_pure_cjk(word) {
                continue;
            }
            if seen_base_keys.contains(&(syls.clone(), word.clone())) {
                continue;
            }
            let wt = wt_opt.unwrap_or(0.0);
            let max_wt = rime_word_max_wt.get(word).copied().unwrap_or(wt);
            let pron_pen = if wt > 0.0 && max_wt > 0.0 {
                (wt / max_wt).log10().clamp(-3.5, 0.0) as f32
            } else {
                -0.6
            };
            let oov_pen = if lm_view.word_id(word).is_some() {
                0.0
            } else if clen <= 2 {
                -1.0
            } else {
                -1.0 + cfg.oov_len_slope * ((clen - 2) as f32)
            };
            seen_base_keys.insert((syls.clone(), word.clone()));
            entries.push(DictEntryInput {
                word: word.clone(),
                syllables: syls.clone(),
                log10_prob: pron_pen + oov_pen,
            });
            added_base += 1;
        }

        // 4c. ext.dict.yaml (modern curated 3+ char phrases: 你好世界, 大模型, 拼多多, 新能源汽车, ...)
        let mut added_ext = 0usize;
        if cfg.with_ext && rime_cn.join("ext.dict.yaml").is_file() {
            let ext_rows = load_rime_yaml_single_raw(rime_cn.join("ext.dict.yaml"))
                .expect("load ext.dict.yaml");
            for (word, syls, _) in ext_rows {
                let clen = word.chars().count();
                if clen == 0 || clen > 10 || !is_pure_cjk(&word) {
                    continue;
                }
                if seen_base_keys.contains(&(syls.clone(), word.clone())) {
                    continue;
                }
                let cost = if lm_view.word_id(&word).is_some() {
                    0.0
                } else if clen <= 2 {
                    -0.8
                } else {
                    cfg.ext_base_pen + cfg.oov_len_slope * ((clen - 3) as f32)
                };
                seen_base_keys.insert((syls.clone(), word.clone()));
                entries.push(DictEntryInput {
                    word,
                    syllables: syls,
                    log10_prob: cost,
                });
                added_ext += 1;
            }
        }

        // 4d. others.dict.yaml (colloquial/tolerance readings with explicit pinyin)
        let mut added_others = 0usize;
        if rime_cn.join("others.dict.yaml").is_file() {
            let other_rows = load_rime_yaml_single_raw(rime_cn.join("others.dict.yaml"))
                .expect("load others.dict.yaml");
            for (word, syls, _) in other_rows {
                let clen = word.chars().count();
                if clen == 0 || clen > 10 || !is_pure_cjk(&word) {
                    continue;
                }
                if seen_base_keys.contains(&(syls.clone(), word.clone())) {
                    continue;
                }
                let cost = if lm_view.word_id(&word).is_some() {
                    -0.8
                } else if clen <= 2 {
                    -1.1
                } else {
                    (cfg.ext_base_pen - 0.3) + cfg.oov_len_slope * ((clen - 3) as f32)
                };
                seen_base_keys.insert((syls.clone(), word.clone()));
                entries.push(DictEntryInput {
                    word,
                    syllables: syls,
                    log10_prob: cost,
                });
                added_others += 1;
            }
        }

        // 4e. 41448.dict.yaml (Unihan 16.0.0 + zdic rare single characters, ranked after common 8105 chars)
        let mut added_41448 = 0usize;
        if rime_cn.join("41448.dict.yaml").is_file() {
            let big_chars = load_rime_yaml_single_raw(rime_cn.join("41448.dict.yaml"))
                .expect("load 41448.dict.yaml");
            for (word, syls, _) in big_chars {
                let mut chars = word.chars();
                if let (Some(ch), None) = (chars.next(), chars.next()) {
                    if syls.len() == 1 {
                        char_primary_syl.entry(ch).or_insert((-100.0, syls[0]));
                    }
                }
                if seen_base_keys.contains(&(syls.clone(), word.clone())) {
                    continue;
                }
                let cost = if lm_view.word_id(&word).is_some() {
                    -1.5
                } else {
                    -2.2
                };
                seen_base_keys.insert((syls.clone(), word.clone()));
                entries.push(DictEntryInput {
                    word,
                    syllables: syls,
                    log10_prob: cost,
                });
                added_41448 += 1;
            }
        }

        // 4f. Optional tencent.dict.yaml (~981k auto-phoneticized 3+ char phrases with stricter OOV penalty)
        let mut added_tencent = 0usize;
        if cfg.with_tencent && rime_cn.join("tencent.dict.yaml").is_file() {
            let char_syl_flat: FxHashMap<char, SyllableId> =
                char_primary_syl.iter().map(|(&c, &(_, s))| (c, s)).collect();
            let tc_words = load_rime_word_only_yaml(&rime_cn.join("tencent.dict.yaml"));
            for word in tc_words {
                let Some(syls) = auto_phoneticize(&word, &char_syl_flat) else {
                    continue;
                };
                if seen_base_keys.contains(&(syls.clone(), word.clone())) {
                    continue;
                }
                let clen = word.chars().count();
                let cost = if lm_view.word_id(&word).is_some() {
                    -1.5
                } else {
                    cfg.ext_base_pen
                        + cfg.tencent_extra_pen
                        + cfg.oov_len_slope * ((clen.saturating_sub(3)) as f32)
                };
                seen_base_keys.insert((syls.clone(), word.clone()));
                entries.push(DictEntryInput {
                    word,
                    syllables: syls,
                    log10_prob: cost,
                });
                added_tencent += 1;
            }
        }

        println!(
            "Merged rime-ice into base.ndict: +8105={} +base={} +ext={} +others={} +41448={} +tencent={}",
            added_8105, added_base, added_ext, added_others, added_41448, added_tencent
        );
    }

    // 4g. Merge modern entries from wanxiang jichu.dict.yaml (CC-BY-4.0):
    //     - all entries present in `base.nlm`, plus
    //     - high-confidence non-compositional modern 3-5 char entities (`wt >= 300`, `comp <= -8.5`,
    //       e.g. `预制菜`, `低空经济`, `折叠屏`, `知识图谱`) with `ext_base_pen` so they decode cleanly
    //       while keeping `base.ndict` compact (~100 MB) and free of compositional chunks.
    if use_wanxiang_oracle {
        let mut added_wx_lm = 0usize;
        let mut added_wx_oov = 0usize;
        for (word, syls, wt_opt) in &wx_jichu {
            let clen = word.chars().count();
            if clen < 2 || clen > 8 || !is_pure_cjk(word) {
                continue;
            }
            if seen_base_keys.contains(&(syls.clone(), word.clone())) {
                continue;
            }
            let wt = wt_opt.unwrap_or(0.0);
            let in_lm = lm_view.word_id(word).is_some();
            let cost = if in_lm {
                let max_wt = modern_word_max_wt.get(word).copied().unwrap_or(wt);
                if wt > 0.0 && max_wt > 0.0 {
                    (wt / max_wt).log10().clamp(-3.5, 0.0) as f32
                } else {
                    -0.6
                }
            } else if (3..=5).contains(&clen) && wt >= 300.0 {
                let starts_or_ends_func = word.starts_with(['的', '了', '吗', '呢', '吧'])
                    || word.ends_with(['的', '了', '吗', '呢', '吧']);
                if starts_or_ends_func {
                    continue;
                }
                if best_lm_composition(word, &lm_unis, unk_prob) > -8.5 {
                    continue;
                }
                cfg.ext_base_pen + cfg.oov_len_slope * ((clen.saturating_sub(3)) as f32)
            } else {
                continue;
            };
            seen_base_keys.insert((syls.clone(), word.clone()));
            entries.push(DictEntryInput {
                word: word.clone(),
                syllables: syls.clone(),
                log10_prob: cost,
            });
            if in_lm {
                added_wx_lm += 1;
            } else {
                added_wx_oov += 1;
            }
        }
        println!(
            "Merged wanxiang jichu into base.ndict: +in_lm={} +modern_oov={}",
            added_wx_lm, added_wx_oov
        );
    }

    let ndict_sz = compile_entries_to_file_with_lm(
        &entries,
        out_dir.join("base.ndict"),
        lm_view.header_crc32(),
        lm_view.vocab_count(),
        |word| lm_view.word_id_or_unk(word),
        |_word, wid| lm_view.unigram_score(wid),
    )
    .expect("compile base.ndict");
    println!(
        "Built base.ndict (v2 LM-presorted + pre-resolved IDs): {} entries -> {:.2} MB in {:.2}s",
        entries.len(),
        ndict_sz as f64 / 1_048_576.0,
        t_dict.elapsed().as_secs_f64()
    );

    // Flatten primary char -> syllable map (including Traditional -> Simplified fallback via OpenCC T2S)
    let char_syl_flat: FxHashMap<char, SyllableId> =
        char_primary_syl.iter().map(|(&c, &(_, s))| (c, s)).collect();

    // 5. Build tw_extra.ndict (auto-mounted ONLY in OpenCcMode::S2TW / S2TWP)
    let t_tw = Instant::now();
    let tw_entries = build_tw_overlay(
        raw_dir,
        data_dir,
        &occ_table,
        &lm_view,
        &lm_unis,
        unk_prob,
        &seen_base_keys,
        &char_syl_flat,
    );
    let tw_sz = compile_entries_to_file_with_lm(
        &tw_entries,
        out_dir.join("tw_extra.ndict"),
        lm_view.header_crc32(),
        lm_view.vocab_count(),
        |word| lm_view.word_id_or_unk(word),
        |_word, wid| lm_view.unigram_score(wid),
    )
    .expect("compile tw_extra.ndict");
    println!(
        "Built tw_extra.ndict: {} entries -> {:.2} MB in {:.2}s",
        tw_entries.len(),
        tw_sz as f64 / 1_048_576.0,
        t_tw.elapsed().as_secs_f64()
    );

    // 6. Build hk_extra.ndict (auto-mounted ONLY in OpenCcMode::S2HK)
    let t_hk = Instant::now();
    let hk_entries = build_hk_overlay(
        raw_dir,
        data_dir,
        &occ_table,
        &lm_view,
        &char_syl_flat,
    );
    let hk_sz = compile_entries_to_file_with_lm(
        &hk_entries,
        out_dir.join("hk_extra.ndict"),
        lm_view.header_crc32(),
        lm_view.vocab_count(),
        |word| lm_view.word_id_or_unk(word),
        |_word, wid| lm_view.unigram_score(wid),
    )
    .expect("compile hk_extra.ndict");
    println!(
        "Built hk_extra.ndict: {} entries -> {:.1} KB in {:.2}s",
        hk_entries.len(),
        hk_sz as f64 / 1024.0,
        t_hk.elapsed().as_secs_f64()
    );

    // 7. chaizi.ntab
    let cz_sz = ChaiziTable::compile_from_text(
        data_dir.join("chaizi.txt"),
        out_dir.join("chaizi.ntab"),
    )
    .expect("compile chaizi.ntab");
    println!("Built chaizi.ntab: {:.1} KB", cz_sz as f64 / 1024.0);

    // 8. stroke.ntab
    let st_sz = StrokeTable::compile_from_mb(
        raw_dir.join("extracted/py_stroke.mb"),
        out_dir.join("stroke.ntab"),
    )
    .expect("compile stroke.ntab");
    println!("Built stroke.ntab: {:.1} KB", st_sz as f64 / 1024.0);

    // 9. en_words.ntab
    let en_sz = EnglishTable::compile(
        raw_dir.join("extracted/en_dict.txt"),
        data_dir.join("t9_english.txt"),
        out_dir.join("en_words.ntab"),
        35_000,
    )
    .expect("compile en_words.ntab");
    println!("Built en_words.ntab: {:.1} KB", en_sz as f64 / 1024.0);
}

#[allow(clippy::too_many_arguments)]
fn build_tw_overlay(
    raw_dir: &Path,
    data_dir: &Path,
    occ: &OpenCcTable,
    lm_view: &NlmView,
    lm_unis: &FxHashMap<String, f32>,
    unk_prob: f32,
    base_keys: &FxHashSet<(Vec<SyllableId>, String)>,
    char_syl: &FxHashMap<char, SyllableId>,
) -> Vec<DictEntryInput> {
    let mut out: Vec<DictEntryInput> = Vec::new();
    let chewing_csv = raw_dir.join("chewing-data/dict/chewing/tsi.csv");
    if chewing_csv.is_file() {
        let raw_rows = load_chewing_csv_raw(&chewing_csv).expect("load chewing tsi.csv");

        // Build Taiwan empirical quantile mapper from chewing phrases overlapping the selected LM
        let mut tw_max_freq: FxHashMap<String, f64> = FxHashMap::default();
        let mut resolved_rows: Vec<(String, Vec<SyllableId>, u64, usize)> =
            Vec::with_capacity(raw_rows.len());
        for (trad_word, syls, freq) in raw_rows {
            let clen = trad_word.chars().count();
            if !(2..=8).contains(&clen) || !is_pure_cjk(&trad_word) {
                continue;
            }
            let simp = occ.convert(&trad_word, OpenCcMode::T2S);
            // Store Simplified internal key when round-trip to S2TW matches exact Traditional form;
            // otherwise store Traditional form directly to preserve authentic TW glyph.
            let key_word = if occ.convert(&simp, OpenCcMode::S2TW) == trad_word {
                simp
            } else {
                trad_word
            };
            if freq > 0 {
                tw_max_freq
                    .entry(key_word.clone())
                    .and_modify(|old| {
                        if (freq as f64) > *old {
                            *old = freq as f64;
                        }
                    })
                    .or_insert(freq as f64);
            }
            resolved_rows.push((key_word, syls, freq, clen));
        }
        let tw_qmap = QuantileMapper::build(&tw_max_freq, lm_unis);

        for (key_word, syls, freq, clen) in resolved_rows {
            let in_base = base_keys.contains(&(syls.clone(), key_word.clone()));
            let lm_id = lm_view.word_id(&key_word);
            let lm_p = lm_id
                .map(|id| lm_view.unigram_score(id) as f32 / 1000.0)
                .unwrap_or(unk_prob);
            let tw_q = if freq > 0 {
                tw_qmap.map(clen, freq as f64, 995)
            } else {
                unk_prob
            };

            if !in_base {
                // Missing Taiwan phrase OR Taiwan-specific pronunciation (e.g. `垃圾 = le'se`)
                let cost = if lm_id.is_some() {
                    if freq >= 500 {
                        0.8
                    } else if freq >= 50 {
                        0.3
                    } else {
                        -0.4
                    }
                } else if freq >= 100 {
                    let delta = (tw_q - unk_prob).max(0.0);
                    match clen {
                        2 => (delta * 0.85).clamp(0.5, 2.6),
                        3 => (delta * 0.70).clamp(0.2, 2.0),
                        _ => (delta * 0.60 - 0.35 * ((clen - 3) as f32)).clamp(-1.4, 1.6),
                    }
                } else {
                    // Long tail of tsi.csv: keep typable without hijacking normal sentences
                    -0.65 - 0.55 * ((clen.saturating_sub(2)) as f32)
                };
                out.push(DictEntryInput {
                    word: key_word,
                    syllables: syls,
                    log10_prob: cost,
                });
            } else if freq >= 100 && tw_q > lm_p + 0.5 {
                // Shared key whose Taiwan corpus frequency significantly exceeds mainland LM
                // (e.g. `軟體`, `網路`, `資料庫`, `滑鼠`, `硬碟`, `專案`, `捷運`, `伺服器`)
                let boost = ((tw_q - lm_p) * 0.75).clamp(0.35, 2.5);
                out.push(DictEntryInput {
                    word: key_word,
                    syllables: syls,
                    log10_prob: boost,
                });
            }
        }
    }

    // Add pure-CJK phrases from OpenCC TWPhrasesRev.txt
    for trad_word in load_opencc_rev_phrases(&raw_dir.join("opencc/TWPhrasesRev.txt")) {
        let simp = occ.convert(&trad_word, OpenCcMode::T2S);
        let Some(syls) = auto_phoneticize(&simp, char_syl) else {
            continue;
        };
        let key_word = if occ.convert(&simp, OpenCcMode::S2TW) == trad_word {
            simp
        } else {
            trad_word
        };
        let cost = if lm_view.word_id(&key_word).is_none() {
            1.2
        } else {
            0.7
        };
        out.push(DictEntryInput {
            word: key_word,
            syllables: syls,
            log10_prob: cost,
        });
    }

    // Overlay curated modern Taiwan phrases (highest priority via dedup max-score)
    out.extend(load_curated_regional_phrases(&data_dir.join("tw_phrases.txt")));
    out
}

fn build_hk_overlay(
    raw_dir: &Path,
    data_dir: &Path,
    occ: &OpenCcTable,
    lm_view: &NlmView,
    char_syl: &FxHashMap<char, SyllableId>,
) -> Vec<DictEntryInput> {
    let mut out: Vec<DictEntryInput> = Vec::new();
    for trad_word in load_opencc_rev_phrases(&raw_dir.join("opencc/HKPhrasesRev.txt")) {
        let simp = occ.convert(&trad_word, OpenCcMode::T2S);
        let Some(syls) = auto_phoneticize(&simp, char_syl) else {
            continue;
        };
        let key_word = if occ.convert(&simp, OpenCcMode::S2HK) == trad_word {
            simp
        } else {
            trad_word
        };
        let cost = if lm_view.word_id(&key_word).is_none() {
            1.4
        } else {
            0.9
        };
        out.push(DictEntryInput {
            word: key_word,
            syllables: syls,
            log10_prob: cost,
        });
    }
    out.extend(load_curated_regional_phrases(&data_dir.join("hk_phrases.txt")));
    out
}

fn cmd_compile_dict(input: &Path, out: &Path) {
    let t0 = Instant::now();
    let name = input.file_name().and_then(|s| s.to_str()).unwrap_or("");
    let entries = if name.ends_with(".yaml") || name.ends_with(".yml") {
        load_rime_yaml_dict(input).expect("load rime yaml")
    } else if name.ends_with(".scel") {
        load_scel_dict(input).expect("load scel")
    } else if name.ends_with(".dict") {
        load_libime_binary_dict(input).expect("load libime binary dict")
    } else {
        load_libime_text_dict(input).expect("load text dict")
    };
    let sz = compile_entries_to_file(&entries, out).expect("compile ndict");
    println!(
        "Compiled {} -> {} ({} entries, {:.2} MB, {:.2}s)",
        input.display(),
        out.display(),
        entries.len(),
        sz as f64 / 1_048_576.0,
        t0.elapsed().as_secs_f64()
    );
}

fn load_resources(assets_dir: &Path, extra_dict: Option<&Path>, model: Option<&str>) -> EngineResources {
    let mut resources = load_first_pass(assets_dir, extra_dict);
    resources.nnlm = match model {
        Some(path) => Some(Arc::new(NnlmView::from_file(path)
            .unwrap_or_else(|e| panic!("cannot load {path}: {e:?}")))),
        None => NnlmView::from_file(assets_dir.join("base.nnlm")).ok().map(Arc::new),
    };
    resources
}

fn load_first_pass(assets_dir: &Path, extra_dict: Option<&Path>) -> EngineResources {
    let base_dict = Arc::new(NdictView::from_file(assets_dir.join("base.ndict")).expect("base.ndict"));
    let tw_dict = NdictView::from_file(assets_dir.join("tw_extra.ndict")).ok().map(Arc::new);
    let hk_dict = NdictView::from_file(assets_dir.join("hk_extra.ndict")).ok().map(Arc::new);
    let mut extra_dicts = Vec::new();
    if let Some(ep) = extra_dict {
        let ed = Arc::new(NdictView::from_file(ep).expect("extra.ndict"));
        extra_dicts.push(("extra".to_string(), ed, true));
    }
    let lm = Arc::new(NlmView::from_file(assets_dir.join("base.nlm")).expect("base.nlm"));
    let opencc = OpenCcTable::from_file(assets_dir.join("opencc.ntab")).ok().map(Arc::new);
    let chaizi = ChaiziTable::from_file(assets_dir.join("chaizi.ntab")).ok().map(Arc::new);
    let stroke = StrokeTable::from_file(assets_dir.join("stroke.ntab")).ok().map(Arc::new);
    let english = EnglishTable::from_file(assets_dir.join("en_words.ntab")).ok().map(Arc::new);
    EngineResources {
        base_dict,
        tw_dict,
        hk_dict,
        extra_dicts,
        lm,
        nnlm: None,
        opencc,
        chaizi,
        stroke,
        english,
    }
}

fn query_top5(session: &mut NonaSession, input: &str) -> Vec<String> {
    session.reset();
    for ch in input.chars() {
        session.push_char(ch);
    }
    let out = session
        .display_candidates()
        .take(5)
        .map(|c| c.display.clone())
        .collect();
    session.reset();
    out
}

fn cmd_smoke(assets_dir: &Path) {
    let t0 = Instant::now();
    let res = load_resources(assets_dir, None, None);
    println!(
        "mmap load time: {:.3} ms (tw_dict={}, hk_dict={})",
        t0.elapsed().as_secs_f64() * 1000.0,
        res.tw_dict.is_some(),
        res.hk_dict.is_some()
    );
    for (name, dict) in [
        ("base_dict", Some(res.base_dict.as_ref())),
        ("tw_dict", res.tw_dict.as_deref()),
        ("hk_dict", res.hk_dict.as_deref()),
    ] {
        if let Some(dict) = dict {
            let matched = dict.matches_lm(res.lm.header_crc32(), res.lm.vocab_count());
            println!("{name}.matches_lm() == {matched}");
            if res.base_dict.has_lm_ids() {
                assert!(dict.is_lm_presorted() && dict.has_lm_ids() && matched, "{name} LM mismatch");
            }
        }
    }
    let mut session = NonaSession::new(res, UserStore::new_in_memory(), EngineConfig::default());

    // 1. T9 Chinese + modern rime-ice phrases + mixed English
    let nh = query_top5(&mut session, "64426");
    println!("T9 64426 top5: {:?}", nh);
    let nhsj = query_top5(&mut session, "64426744543");
    println!("T9 64426744543 (你好世界) top5: {:?}", nhsj);
    assert_eq!(
        nhsj.first().map(|s| s.as_str()),
        Some("你好世界"),
        "T9 64426744543 top1 must be 你好世界"
    );

    for (label, t9) in [
        ("哈哈哈", "444"),
        ("大模型", "32669464"),
        ("拼多多", "746386386"),
        ("微信支付", "93494694438"),
        ("小红书", "94264664748"),
        ("新能源汽车", "9466364982674243"),
        ("奶茶", "624242"),
        ("怎么样", "969"),
    ] {
        let top5 = query_top5(&mut session, t9);
        println!("T9 {t9} ({label}) top5: {:?}", top5);
    }
    let t9_444 = query_top5(&mut session, "444");
    assert_eq!(
        t9_444.first().map(|s| s.as_str()),
        Some("哈哈哈"),
        "T9 444 top1 must be 哈哈哈"
    );

    for ch in "778".chars() {
        session.push_char(ch);
    }
    println!(
        "T9 778 top6 (with mixed PPT): {:?}",
        session.display_candidates().take(6).map(|c| &c.display).collect::<Vec<_>>()
    );
    session.reset();

    // 2. OpenCC phrase disambiguation + convert_opencc (voice output sync)
    if let Some(ref occ) = session.resources.opencc {
        println!("OpenCC S2T 头发发现: {}", occ.convert("头发发现", OpenCcMode::S2T));
        println!("OpenCC S2T 皇后后面: {}", occ.convert("皇后后面", OpenCcMode::S2T));
        println!("OpenCC S2TW 这里软件: {}", occ.convert("这里软件", OpenCcMode::S2TW));
        println!("OpenCC S2TWP 这里软件: {}", occ.convert("这里软件", OpenCcMode::S2TWP));
    }

    // 3. Regional auto-mount verification: Off vs S2TW vs S2TWP vs S2HK
    let mut qw_cfg = EngineConfig::default();
    qw_cfg.input_mode = InputMode::ChineseQwerty;
    qw_cfg.opencc_mode = OpenCcMode::Off;
    session.set_config(qw_cfg.clone());
    let lese_off = query_top5(&mut session, "lese");
    println!("QWERTY Off lese top5 (must NOT expose 垃圾): {:?}", lese_off);
    assert!(
        !lese_off.iter().any(|w| w == "垃圾"),
        "Simplified mode must not expose TW reading lese -> 垃圾"
    );
    for (py, expect) in [("wsm", "为什么"), ("ssm", "是什么")] {
        let top5 = query_top5(&mut session, py);
        println!("QWERTY Off {py} top5: {:?}", top5);
        assert_eq!(
            top5.first().map(|s| s.as_str()),
            Some(expect),
            "QWERTY Off {py} top1 must be {expect}"
        );
    }
    let yzc = query_top5(&mut session, "yuzhicai");
    println!("QWERTY Off yuzhicai top5: {:?}", yzc);
    assert!(
        yzc.iter().any(|w| w == "预制菜"),
        "QWERTY Off yuzhicai top5 must contain 预制菜"
    );

    // Switch to S2TW -> tw_extra.ndict auto-mounts
    qw_cfg.opencc_mode = OpenCcMode::S2TW;
    session.set_config(qw_cfg.clone());
    for (py, expect) in [
        ("hhh", "哈哈哈"),
        ("ruanti", "軟體"),
        ("yingmu", "螢幕"),
        ("lieyin", "列印"),
        ("lese", "垃圾"),
        ("youyouka", "悠遊卡"),
        ("rengongzhihui", "人工智慧"),
        ("zuoyexitong", "作業系統"),
        ("suishendie", "隨身碟"),
        ("huashu", "滑鼠"),
        ("jiyiti", "記憶體"),
        ("ziliaoku", "資料庫"),
    ] {
        let top5 = query_top5(&mut session, py);
        println!("QWERTY S2TW {py} top5: {:?}", top5);
        assert_eq!(
            top5.first().map(|s| s.as_str()),
            Some(expect),
            "S2TW {py} expected top1={expect}, got {:?}",
            top5
        );
    }
    let voice_tw = session.convert_opencc("你好世界，今天测试离线语音软件");
    println!("Voice convert_opencc S2TW: {voice_tw}");
    assert_eq!(voice_tw, "你好世界，今天測試離線語音軟件");

    qw_cfg.opencc_mode = OpenCcMode::S2TWP;
    session.set_config(qw_cfg.clone());
    let voice_twp = session.convert_opencc("这里软件和服务器");
    println!("Voice convert_opencc S2TWP: {voice_twp}");
    assert_eq!(voice_twp, "這裡軟體和伺服器");

    // Switch to S2HK -> hk_extra.ndict auto-mounts
    qw_cfg.opencc_mode = OpenCcMode::S2HK;
    session.set_config(qw_cfg.clone());
    for (py, expect) in [
        ("badatong", "八達通"),
        ("gangtie", "港鐵"),
        ("chacanting", "茶餐廳"),
        ("dishi", "的士"),
        ("shenshuibu", "深水埗"),
        ("wucun", "屋邨"),
    ] {
        let top5 = query_top5(&mut session, py);
        println!("QWERTY S2HK {py} top5: {:?}", top5);
        assert_eq!(
            top5.first().map(|s| s.as_str()),
            Some(expect),
            "S2HK {py} expected top1={expect}, got {:?}",
            top5
        );
    }
    let voice_hk = session.convert_opencc("明天坐港铁去茶餐厅");
    println!("Voice convert_opencc S2HK: {voice_hk}");
    assert_eq!(voice_hk, "明天坐港鐵去茶餐廳");

    // 4. Shuangpin (Xiaohe: ni hc -> 你好)
    let mut sp_cfg = EngineConfig::default();
    sp_cfg.input_mode = InputMode::ChineseShuangpin;
    sp_cfg.shuangpin_scheme = ShuangpinScheme::Xiaohe;
    session.set_config(sp_cfg);
    println!("Shuangpin(Xiaohe) nihc top5: {:?}", query_top5(&mut session, "nihc"));

    // 5. Uncapped single-char yan -> 彦 + u-mode Chaizi
    let mut cz_cfg = EngineConfig::default();
    cz_cfg.input_mode = InputMode::ChineseQwerty;
    session.set_config(cz_cfg);
    for ch in "yan".chars() {
        session.push_char(ch);
    }
    let yan_pos = session.display_candidates().position(|c| c.display == "彦");
    println!(
        "QWERTY yan total_cands={} 彦_rank={:?}",
        session.candidates().len(),
        yan_pos.map(|p| p + 1)
    );
    assert!(yan_pos.is_some(), "QWERTY 'yan' must include '彦'");
    session.reset();

    println!("Chaizi uhuohuo top5: {:?}", query_top5(&mut session, "uhuohuo"));

    // 6. English 26-key completion
    let mut en_cfg = EngineConfig::default();
    en_cfg.input_mode = InputMode::EnglishQwerty;
    session.set_config(en_cfg);
    println!("English App top5: {:?}", query_top5(&mut session, "App"));
}

fn edit_distance(a: &str, b: &str) -> usize {
    let ca: Vec<char> = a.chars().collect();
    let cb: Vec<char> = b.chars().collect();
    let mut prev: Vec<usize> = (0..=cb.len()).collect();
    let mut curr = vec![0usize; cb.len() + 1];
    for (i, &ac) in ca.iter().enumerate() {
        curr[0] = i + 1;
        for (j, &bc) in cb.iter().enumerate() {
            let cost = if ac == bc { 0 } else { 1 };
            curr[j + 1] = (prev[j + 1] + 1).min(curr[j] + 1).min(prev[j] + cost);
        }
        std::mem::swap(&mut prev, &mut curr);
    }
    prev[cb.len()]
}

fn percentile(sorted: &[f64], p: f64) -> f64 {
    if sorted.is_empty() {
        return 0.0;
    }
    let idx = ((sorted.len() as f64 - 1.0) * p).round() as usize;
    sorted[idx.min(sorted.len() - 1)]
}

fn option<'a>(args: &'a [String], key: &str, default: &'a str) -> &'a str {
    args.windows(2)
        .find(|p| p[0] == key)
        .map_or(default, |p| &p[1])
}

fn evaluation_setup(
    assets_dir: &Path,
    extra_dict: Option<&Path>,
    mode: &str,
    args: &[String],
) -> (EngineResources, EngineConfig) {
    let options = &args[4..];
    let value = |key: &str| {
        options.iter().position(|a| a == key).map(|i| {
            options.get(i + 1).expect("missing option value").as_str()
        })
    };
    let model = value("--nnlm");
    let neural = model.is_some() || options.iter().any(|a| a == "--neural");
    let mut cfg = EngineConfig {
        input_mode: match mode {
            "t9" => InputMode::ChineseT9,
            "qwerty" => InputMode::ChineseQwerty,
            _ => panic!("invalid mode {mode}"),
        },
        enable_learning: false,
        enable_prediction: true,
        enable_neural_rescore: neural,
        enable_t9_mixed_english: false,
        ..Default::default()
    };
    if let Some(gate) = value("--neural-gate") {
        cfg.neural_gate_mode = match gate {
            "legacy" => NeuralGateMode::Legacy,
            "contextual" => NeuralGateMode::Contextual,
            "all" => NeuralGateMode::All,
            _ => panic!("invalid --neural-gate {gate}"),
        };
    }
    if let Some(beta) = value("--neural-beta") {
        cfg.neural_beta_q1000 = beta.parse().expect("invalid --neural-beta");
        assert!(cfg.neural_beta_q1000.is_finite(), "non-finite --neural-beta");
    }
    if let Some(min) = value("--neural-min-chars") {
        cfg.neural_min_chars = min.parse().expect("invalid --neural-min-chars");
    }
    cfg.neural_rescore_single_seg = options.iter().any(|a| a == "--neural-rescore-single-seg");
    if let Some(bonus) = value("--neural-len-bonus") {
        cfg.neural_len_bonus_q1000 = bonus.parse().expect("invalid --neural-len-bonus");
        assert!(cfg.neural_len_bonus_q1000.is_finite(), "non-finite --neural-len-bonus");
    }
    if let Some(b) = value("--neural-beam") {
        cfg.neural_beam_size = b.parse().expect("invalid --neural-beam");
    }
    if let Some(m) = value("--neural-beam-expand") {
        cfg.neural_beam_expand = m.parse().expect("invalid --neural-beam-expand");
        assert!(cfg.neural_beam_expand > 0);
    }
    if let Some(k) = value("--neural-topk") {
        cfg.neural_topk = k.parse().expect("invalid --neural-topk");
    }
    let res = load_resources(assets_dir, extra_dict, model);
    assert!(!neural || res.nnlm.is_some(), "missing neural model");
    (res, cfg)
}

fn mine_row(session: &mut NonaSession, line: &str) -> String {
    use std::fmt::Write;

    let mut reader = Reader(line);
    let row = reader.value();
    assert!(reader.0.trim().is_empty(), "trailing JSON data");
    let mode = row.field("mode");
    let context = row.get("context").map_or("", |_| row.field("context"));
    let input = row.field("input");
    let reference = row.field("reference");
    session.config.input_mode = match mode {
        "t9" => InputMode::ChineseT9,
        "qwerty" => InputMode::ChineseQwerty,
        _ => panic!("invalid mode {mode}"),
    };
    session.set_surrounding_text(context);
    session.reset(); // Seed the decoder with this row's mode and LM context.
    session.push_query(input);

    let mut candidates = String::new();
    let mut rank = None;
    for (i, item) in session
        .internal_sentence_candidates()
        .into_iter()
        .filter(|item| usize::from(item.consume_end) == input.len())
        .take(session.config.decode.nbest)
        .enumerate()
    {
        if rank.is_none() && item.raw_simplified == reference {
            rank = Some(i + 1);
        }
        if i > 0 {
            candidates.push(',');
        }
        write!(
            candidates,
            r#"{{"text":{},"score_q1000":{}}}"#,
            quoted(&item.raw_simplified),
            item.score_q1000
        ).unwrap();
    }
    format!(
        r#"{{"id":{},"mode":"{mode}","context":{},"input":{},"reference":{},"ref_rank":{},"candidates":[{candidates}]}}"#,
        quoted(row.field("id")),
        quoted(context),
        quoted(input),
        quoted(reference),
        rank.map_or_else(|| "null".into(), |r| r.to_string())
    )
}

fn cmd_mine_nbest(args: &[String]) {
    use std::io::{BufWriter, Write};

    let start = Instant::now();
    let size = |key, default| {
        let n: usize = option(args, key, default).parse().expect("invalid size");
        assert!(n > 0, "{key} must be positive");
        n
    };
    let threads = size("--threads", "16");
    let cfg = EngineConfig {
        enable_learning: false,
        enable_prediction: false,
        enable_neural_rescore: false,
        enable_t9_mixed_english: false,
        decode: nona_engine::DecodeConfig {
            beam_size: size("--beam", "24"),
            frame_size: size("--frame", "36"),
            nbest: size("--nbest", "16"),
            ..Default::default()
        },
        ..Default::default()
    };
    let resources = Arc::new(load_first_pass(Path::new(&args[2]), None));
    let input = File::open(option(args, "--in", "")).expect("open --in");
    let mut out = BufWriter::new(File::create(option(args, "--out", "")).expect("create --out"));
    let mut lines = BufReader::new(input)
        .lines()
        .map(|line| line.expect("read query"))
        .filter(|line| !line.trim().is_empty());
    let mut count = 0;
    // Bound output memory and interleave rows to balance short and long queries.
    loop {
        let batch: Vec<_> = lines.by_ref().take(8192).collect();
        if batch.is_empty() {
            break;
        }
        let workers = threads.min(batch.len());
        let results = std::thread::scope(|scope| {
            let handles: Vec<_> = (0..workers)
                .map(|offset| {
                    let rows = batch.iter().skip(offset).step_by(workers);
                    let resources = Arc::clone(&resources);
                    let cfg = cfg.clone();
                    scope.spawn(move || {
                        rows.map(|line| {
                            // Fresh decoder scratch space keeps tied scores independent of prior rows.
                            let mut session = NonaSession::new(
                                (*resources).clone(),
                                UserStore::new_in_memory(),
                                cfg.clone(),
                            );
                            mine_row(&mut session, line)
                        })
                        .collect::<Vec<_>>()
                    })
                })
                .collect();
            handles.into_iter().map(|h| h.join().unwrap()).collect::<Vec<_>>()
        });
        for i in 0..batch.len() {
            writeln!(out, "{}", results[i % workers][i / workers]).unwrap();
        }
        count += batch.len();
    }
    out.flush().unwrap();
    let secs = start.elapsed().as_secs_f64();
    eprintln!("mine-nbest: {count} rows in {secs:.3}s ({:.1} rows/s)", count as f64 / secs);
}

fn cmd_v3(args: &[String]) {
    assert!(args.len() >= 4, "dump/eval-v3 requires assets and input");
    let mode = option(args, "--mode", "t9");
    let (res, mut cfg) = evaluation_setup(Path::new(&args[2]), None, mode, args);
    let neural = cfg.enable_neural_rescore;
    cfg.enable_t9_mixed_english = args[1] == "dump";
    if args[1] == "dump" {
        cfg.fuzzy = nona_pinyin::FuzzyFlags::from_bits(
            option(args, "--fuzzy", "0").parse().expect("expected fuzzy bits"),
        ).expect("unknown fuzzy bits");
    }
    let mut session = NonaSession::new(res, UserStore::new_in_memory(), cfg);
    if args[1] == "dump" {
        session.set_surrounding_context(option(args, "--context", ""));
        session.reset();
        for ch in args[3].chars() {
            session.push_char(ch);
        }
        if neural {
            session.rescore_sync();
        }
        for (i, c) in session
            .display_candidates()
            .take(option(args, "--max", "15").parse().unwrap())
            .enumerate()
        {
            println!(
                "[{i}] {} ({:?}, consume={})",
                c.display, c.source, c.consume_end
            );
        }
        println!(
            "internal top-8: {}",
            session
                .internal_sentence_candidates()
                .iter()
                .take(8)
                .map(|c| c.display.as_str())
                .collect::<Vec<_>>()
                .join(" | ")
        );
        return;
    }
    eval_v3(&mut session, args, mode, neural);
}

#[derive(Default)]
struct Timing {
    typing: Vec<f64>,
    back: Vec<f64>,
    nn: Vec<f64>,
    batches: [usize; 4],
    reordered: usize,
    checks: usize,
    mismatches: usize,
}

fn top(s: &NonaSession) -> &str {
    s.display_candidate(0).map_or("", |c| &c.display)
}
fn latency(v: &mut [f64]) -> String {
    v.sort_by(f64::total_cmp);
    format!(
        r#"{{"n":{},"P50":{:.6},"P95":{:.6},"P99":{:.6},"Max":{:.6}}}"#,
        v.len(),
        percentile(v, 0.5),
        percentile(v, 0.95),
        percentile(v, 0.99),
        percentile(v, 1.0)
    )
}
impl Timing {
    fn type_keys(&mut self, s: &mut NonaSession, input: &str) -> Vec<String> {
        input
            .chars()
            .map(|ch| {
                let start = Instant::now();
                s.push_char(ch);
                self.typing.push(start.elapsed().as_secs_f64() * 1000.);
                top(s).to_owned()
            })
            .collect()
    }
    fn score(&mut self, s: &mut NonaSession) {
        if s.config.neural_beam_size > 0 {
            if s.neural_gate_reason() != "none" { return; }
            let start = Instant::now();
            self.reordered += s.rescore_sync() as usize;
            self.nn.push(start.elapsed().as_secs_f64() * 1000.);
            if let Some((f, fr, h, hr)) = s.neural_batch_counts() {
                for (total, count) in self.batches.iter_mut().zip([f, fr, h, hr]) {
                    *total += count;
                }
            }
        } else if let Some(job) = s.prepare_neural_rescore(0) {
            let texts: Vec<_> = job.texts.iter().map(String::as_str).collect();
            let start = Instant::now();
            let scores = job.nnlm.score_candidates_for_ranking(&job.context, &texts);
            self.reordered += s.apply_neural_rescore(job.revision, &job.indices, &scores) as usize;
            self.nn.push(start.elapsed().as_secs_f64() * 1000.);
        }
    }
    fn rewind(&mut self, s: &mut NonaSession, history: &[String]) {
        for i in (0..history.len()).rev() {
            let start = Instant::now();
            s.backspace();
            self.back.push(start.elapsed().as_secs_f64() * 1000.);
            self.checks += 1;
            self.mismatches += (top(s) != if i == 0 { "" } else { &history[i - 1] }) as usize;
        }
    }
    fn json(&mut self) -> String {
        format!(
            r#"{{"type_ms":{},"back_ms":{},"neural_invoked":{},"neural_reordered":{},"neural_ms":{},"backspace_checks":{},"backspace_mismatches":{}{}}}"#,
            latency(&mut self.typing),
            latency(&mut self.back),
            self.nn.len(),
            self.reordered,
            latency(&mut self.nn),
            self.checks,
            self.mismatches,
            if self.batches[0] > 0 {
                format!(r#","forward_calls":{},"forward_rows":{},"head_calls":{},"head_rows":{}"#,
                    self.batches[0], self.batches[1], self.batches[2], self.batches[3])
            } else { String::new() }
        )
    }
}

#[derive(Default)]
struct Metrics {
    n: usize,
    first: usize,
    recall: [usize; 3],
    display: usize,
    long: usize,
    prefix: usize,
    ed: usize,
    chars: usize,
}
fn pct(n: usize, total: usize) -> f64 {
    100. * n as f64 / total.max(1) as f64
}
impl Metrics {
    fn record(&mut self, s: &NonaSession, target: &str) {
        self.n += 1;
        self.first += (top(s) == target) as usize;
        let rank = s
            .internal_sentence_candidates()
            .iter()
            .position(|c| c.display == target)
            .unwrap_or(usize::MAX);
        for (count, k) in self.recall.iter_mut().zip([5, 8, 16]) {
            *count += (rank < k) as usize;
        }
        self.display += s.display_candidates().take(5).any(|c| c.display == target) as usize;
        let len = target.chars().count();
        self.chars += len;
        self.ed += edit_distance(top(s), target);
        if len >= 5 {
            self.long += 1;
            self.prefix += s.display_candidates().skip(1).take(2).any(|c| {
                (2..=4).contains(&c.display.chars().count()) && target.starts_with(&c.display)
            }) as usize;
        }
    }
    fn json(&self) -> String {
        let [a, b, c] = self.recall.map(|x| pct(x, self.n));
        format!(
            r#"{{"n":{},"Sent@1":{:.2},"SentenceRecall@5":{a:.2},"SentenceRecall@8":{b:.2},"SentenceRecall@16":{c:.2},"DisplayExact@5":{:.2},"CharAcc@1":{:.2},"prefix_rows":{},"PrefixHit@3":{:.2}}}"#,
            self.n,
            pct(self.first, self.n),
            pct(self.display, self.n),
            100. - pct(self.ed, self.chars),
            self.long,
            pct(self.prefix, self.long)
        )
    }
}
fn cmd_bench(assets_dir: &Path, tsv: &Path, mode: &str, extra_dict: Option<&Path>, args: &[String]) {
    let start = Instant::now();
    let (res, cfg) = evaluation_setup(assets_dir, extra_dict, mode, args);
    let neural = cfg.enable_neural_rescore;
    println!(
        "mode={mode} neural={neural} nnlm_loaded={} simd={} load_ms={:.3}",
        res.nnlm.is_some(),
        nona_nn::kernels::active_simd_backend(),
        start.elapsed().as_secs_f64() * 1000.
    );
    let mut session = NonaSession::new(res, UserStore::new_in_memory(), cfg);
    let mut timing = Timing::default();
    let mut metrics = Metrics::default();
    for line in BufReader::new(File::open(tsv).unwrap()).lines().skip(1) {
        let line = line.unwrap();
        let cols: Vec<_> = line.split('\t').collect();
        if cols.len() < 6 {
            continue;
        }
        let input = cols[if mode == "t9" { 5 } else { 4 }].trim();
        if input.is_empty() {
            continue;
        }
        session.reset();
        let history = timing.type_keys(&mut session, input);
        if !cols[2].is_empty() && cols[1] != "stress" {
            timing.score(&mut session);
            metrics.record(&session, cols[2]);
        }
        timing.rewind(&mut session, &history);
    }
    println!("accuracy (percent): {}\n{}", metrics.json(), timing.json());
    if let Ok(status) = std::fs::read_to_string("/proc/self/status") {
        println!(
            "memory: {}",
            status
                .lines()
                .filter(|l| l.starts_with("VmRSS:")
                    || l.starts_with("RssAnon:")
                    || l.starts_with("RssFile:"))
                .collect::<Vec<_>>()
                .join(" | ")
        );
    }
}

// The v3 generator emits UTF-8 JSON with strings, arrays, objects, booleans and integers.
#[derive(Debug)]
enum Json {
    Scalar(String),
    Array(Vec<Json>),
    Object(BTreeMap<String, Json>),
}
impl Json {
    fn get(&self, k: &str) -> Option<&Self> {
        match self {
            Self::Object(m) => m.get(k),
            _ => None,
        }
    }
    fn field(&self, k: &str) -> &str {
        match self.get(k) {
            Some(Self::Scalar(s)) => s,
            _ => panic!("missing scalar {k}"),
        }
    }
    fn array(&self, k: &str) -> &[Self] {
        match self.get(k) {
            Some(Self::Array(v)) => v,
            _ => panic!("missing array {k}"),
        }
    }
}
struct Reader<'a>(&'a str);
impl Reader<'_> {
    fn eat(&mut self, ch: char) -> bool {
        self.0 = self.0.trim_start();
        if let Some(rest) = self.0.strip_prefix(ch) {
            self.0 = rest;
            true
        } else {
            false
        }
    }
    fn string(&mut self) -> String {
        assert!(self.eat('"'));
        let mut out = String::new();
        loop {
            let n = self.0.find(['"', '\\']).expect("unterminated string");
            out.push_str(&self.0[..n]);
            self.0 = &self.0[n..];
            if self.eat('"') {
                return out;
            }
            let esc = self.0.as_bytes()[1];
            self.0 = &self.0[2..];
            out.push(match esc {
                b'n' => '\n',
                b't' => '\t',
                b'r' => '\r',
                b'b' => '\x08',
                b'f' => '\x0c',
                b'/' | b'"' | b'\\' => esc as char,
                b'u' => {
                    let code = u32::from_str_radix(&self.0[..4], 16).unwrap();
                    self.0 = &self.0[4..];
                    char::from_u32(code).unwrap()
                }
                _ => panic!("invalid JSON escape"),
            });
        }
    }
    fn value(&mut self) -> Json {
        if self.eat('{') {
            let mut m = BTreeMap::new();
            if !self.eat('}') {
                loop {
                    let key = self.string();
                    assert!(self.eat(':'));
                    m.insert(key, self.value());
                    if self.eat('}') {
                        break;
                    }
                    assert!(self.eat(','));
                }
            }
            Json::Object(m)
        } else if self.eat('[') {
            let mut a = vec![];
            if !self.eat(']') {
                loop {
                    a.push(self.value());
                    if self.eat(']') {
                        break;
                    }
                    assert!(self.eat(','));
                }
            }
            Json::Array(a)
        } else if self.0.starts_with('"') {
            Json::Scalar(self.string())
        } else {
            let n = self.0.find([',', ']', '}']).unwrap_or(self.0.len());
            let v = self.0[..n].trim();
            assert!(matches!(v, "true" | "false" | "null") || v.parse::<i64>().is_ok());
            self.0 = &self.0[n..];
            Json::Scalar(v.into())
        }
    }
}

#[derive(Default)]
struct Interaction {
    n: usize,
    hit: usize,
    selected: usize,
    exact: usize,
}
impl Interaction {
    fn run(&mut self, s: &mut NonaSession, t: &mut Timing, row: &Json, mode: &str, input: &str) {
        self.n += 1;
        let mut history = Vec::new();
        let mut selected = None;
        let prefixes = row.array("preferred_prefixes");
        for event in row.array("events") {
            match event.field("type") {
                "type" => {
                    history = t.type_keys(s, input);
                    t.score(s);
                }
                "checkpoint" if event.field("stage") == "before" => {
                    self.hit += s
                        .display_candidates()
                        .take(3)
                        .any(|c| prefixes.iter().any(|p| p.field("text") == c.display))
                        as usize;
                }
                action @ ("select_text" | "select_best_prefix") => {
                    let choice = s.display_candidates().enumerate().find_map(|(i, c)| {
                        prefixes
                            .iter()
                            .find(|p| {
                                p.field("text") == c.display
                                    && (action == "select_best_prefix"
                                        || event.field("text") == c.display)
                            })
                            .map(|p| (i, p))
                    });
                    if let Some((i, p)) = choice {
                        s.select_candidate(i, 0);
                        self.selected += 1;
                        selected = Some(p);
                    }
                }
                "checkpoint" => {
                    if let Some(p) = selected {
                        let end: usize = p.field(&format!("consume_end_{mode}")).parse().unwrap();
                        self.exact += (s.selected_prefix() == p.field("text")
                            && s.remaining_keys() == &input[end..])
                            as usize;
                    }
                }
                other => panic!("unsupported event {other}"),
            }
        }
        // Once the suffix is erased the engine restores the original, unselected input.
        let prefix = s.selected_prefix();
        let end = input.len() - s.remaining_keys().len();
        for i in (0..history.len()).rev() {
            let start = Instant::now();
            s.backspace();
            t.back.push(start.elapsed().as_secs_f64() * 1000.);
            let ok = if i > end {
                s.selected_prefix() == prefix && s.remaining_keys() == &input[end..i]
            } else {
                s.selected_prefix().is_empty()
                    && s.remaining_keys() == &input[..i]
                    && top(s) == if i == 0 { "" } else { &history[i - 1] }
            };
            t.checks += 1;
            t.mismatches += (!ok) as usize;
        }
    }
    fn json(&self) -> String {
        format!(
            r#"{{"n":{},"preferred_top3":{},"selected":{},"exact_checkpoint":{},"PrefixHit@3":{:.2}}}"#,
            self.n,
            self.hit,
            self.selected,
            self.exact,
            pct(self.hit, self.n)
        )
    }
}

fn breakdown(map: &BTreeMap<String, Metrics>) -> String {
    map.iter()
        .map(|(k, v)| format!("{k:?}:{}", v.json()))
        .collect::<Vec<_>>()
        .join(",")
}
fn eval_v3(s: &mut NonaSession, args: &[String], mode: &str, neural: bool) {
    let split = option(args, "--split", "all");
    assert!(matches!(split, "all" | "dev" | "test"));
    let mut timing = Timing::default();
    let mut noisy_time = Timing::default();
    let mut interaction_time = Timing::default();
    let mut overall = Metrics::default();
    let mut noise = Metrics::default();
    let mut interactive = Interaction::default();
    let mut buckets = BTreeMap::<String, Metrics>::new();
    let mut domains = BTreeMap::<String, Metrics>::new();
    let mut pairs = BTreeMap::<String, (usize, bool)>::new();
    for line in BufReader::new(File::open(&args[3]).unwrap()).lines() {
        let line = line.unwrap();
        if line.trim().is_empty() {
            continue;
        }
        let mut reader = Reader(&line);
        let row = reader.value();
        assert!(reader.0.trim().is_empty() && row.field("schema_version") == "3");
        if split != "all" && row.field("split") != split {
            continue;
        }
        let Some(keys) = row
            .array("inputs")
            .iter()
            .find(|v| v.field("layout") == mode)
        else {
            continue;
        };
        let input = keys.field("keys");
        if input.is_empty() {
            continue;
        }
        let domain = row.field("domain");
        let target = row.field("reference");
        let mut cfg = s.config.clone();
        cfg.enable_t9_mixed_english = domain == "mixed_zh_en";
        s.set_config(cfg);
        s.set_surrounding_context(row.get("context").map_or("", |ctx| ctx.field("left")));
        s.reset();
        if row.get("events").is_some() {
            interactive.run(s, &mut interaction_time, &row, mode, input);
            continue;
        }
        let noisy = row.field("is_noise") == "true";
        let t = if noisy { &mut noisy_time } else { &mut timing };
        let history = t.type_keys(s, input);
        t.score(s);
        if noisy {
            noise.record(s, target)
        } else {
            overall.record(s, target);
            buckets
                .entry(row.field("bucket").into())
                .or_default()
                .record(s, target);
            domains.entry(domain.into()).or_default().record(s, target);
            if domain == "contextual" {
                let pair = pairs
                    .entry(row.field("group_id").to_owned())
                    .or_insert((0, true));
                pair.0 += 1;
                pair.1 &= top(s) == target;
            }
        }
        t.rewind(s, &history);
    }
    let groups = pairs.values().filter(|v| v.0 >= 2).count();
    let hits = pairs.values().filter(|v| v.0 >= 2 && v.1).count();
    let mismatches = timing.mismatches + noisy_time.mismatches + interaction_time.mismatches;
    let report = format!(
        r#"{{
"schema_version":3,"mode":"{mode}","neural":{neural},"split":"{split}","units":"percent",
"overall":{},"buckets":{{{}}},"domains":{{{}}},
"ContextPairAcc":{:.2},"context_hits":{hits},"context_groups":{groups},
"interactive":{},"noise_track":{},
"timing":{},"interaction_timing":{},"noise_timing":{},"backspace_mismatches":{mismatches}
}}"#,
        overall.json(),
        breakdown(&buckets),
        breakdown(&domains),
        pct(hits, groups),
        interactive.json(),
        noise.json(),
        timing.json(),
        interaction_time.json(),
        noisy_time.json()
    );
    println!("{report}");
    let path = option(args, "--json-out", "");
    if !path.is_empty() {
        std::fs::write(path, report + "\n").unwrap();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn read_nested_events_and_escaped_context() {
        let mut reader = Reader(
            r#"{"context":{"left":"他写了\"\\\u4f60"},"events":[{"type":"checkpoint"}],"is_noise":false}"#,
        );
        let row = reader.value();
        assert_eq!(row.get("context").unwrap().field("left"), "他写了\"\\你");
        assert_eq!(row.array("events")[0].field("type"), "checkpoint");
        assert_eq!(row.field("is_noise"), "false");
        assert!(reader.0.is_empty());
    }
}

struct DiagnosticRow {
    id: String,
    domain: String,
    bucket: String,
    input: String,
    target: String,
    context: String,
    pinyin: String,
    noise: bool,
}

fn diagnostic_rows(path: &str, mode: &str, split: &str) -> Vec<DiagnosticRow> {
    let json = path.ends_with(".jsonl");
    let mut rows = vec![];
    for line in std::fs::read_to_string(path)
        .unwrap()
        .lines()
        .skip((!json) as usize)
        .filter(|s| !s.trim().is_empty())
    {
        let row = if json {
            let r = Reader(line).value();
            if r.get("events").is_some() || (split != "all" && r.field("split") != split) {
                continue;
            }
            let Some(keys) = r.array("inputs").iter().find(|k| k.field("layout") == mode) else {
                continue;
            };
            DiagnosticRow {
                id: r.field("id").into(),
                domain: r.field("domain").into(),
                bucket: r.field("bucket").into(),
                input: keys.field("keys").into(),
                target: r.field("reference").into(),
                context: r.get("context").map_or("", |c| c.field("left")).into(),
                pinyin: r
                    .array("syllables")
                    .iter()
                    .map(|s| match s {
                        Json::Scalar(v) => v.as_str(),
                        _ => panic!("invalid syllable"),
                    })
                    .collect::<Vec<_>>()
                    .join("'"),
                noise: r.field("is_noise") == "true",
            }
        } else {
            let c: Vec<_> = line.split('\t').collect();
            if c.len() < 6 || c[1] == "stress" || c[2].is_empty() {
                continue;
            }
            DiagnosticRow {
                id: c[0].into(),
                domain: c[1].into(),
                bucket: String::new(),
                input: c[if mode == "t9" { 5 } else { 4 }].trim().into(),
                target: c[2].into(),
                context: String::new(),
                pinyin: c[3].into(),
                noise: false,
            }
        };
        if !row.input.is_empty() {
            rows.push(row)
        }
    }
    rows
}

const STAGES: [&str; 8] = [
    "hit",
    "E_ranking_in_top8",
    "E_ranking_9_to_nbest",
    "E_extraction",
    "E_beam",
    "E_proposal",
    "E_graph",
    "E_alignment",
];
#[derive(Default)]
struct DiagnosisCounts {
    n: usize,
    stages: [usize; 8],
    recall: [usize; 4],
    gates: BTreeMap<&'static str, usize>,
    proposals: BTreeMap<&'static str, usize>,
    whole: usize,
}
impl DiagnosisCounts {
    fn record(&mut self, d: &nona_engine::session::ReferenceDiagnosis) {
        self.n += 1;
        self.stages[STAGES.iter().position(|&k| k == d.stage).unwrap()] += 1;
        for (x, k) in self.recall.iter_mut().zip([5, 8, 16, 32]) {
            *x += d.rank.is_some_and(|r| r <= k) as usize;
        }
        *self.gates.entry(d.neural_gated_off_reason).or_default() += 1;
        if let Some(reason) = d.proposal_reason {
            *self.proposals.entry(reason).or_default() += 1;
        }
        self.whole += d.whole_phrase_in_lexicon as usize;
    }
    fn json(&self) -> String {
        assert_eq!(self.stages.iter().sum::<usize>(), self.n);
        let stages: BTreeMap<_, _> = STAGES.into_iter().zip(self.stages).collect();
        let recall = self.recall.map(|x| pct(x, self.n));
        format!(
            r#"{{"total":{},"stages":{stages:?},"E_ranking":{},"Sent@1":{:.4},"SentenceRecall@5":{:.4},"SentenceRecall@8":{:.4},"SentenceRecall@16":{:.4},"SentenceRecall@32":{:.4},"neural_gated_off_reason":{:?},"proposal_reason":{:?},"whole_phrase_in_lexicon":{}}}"#,
            self.n,
            self.stages[1] + self.stages[2],
            pct(self.stages[0], self.n),
            recall[0],
            recall[1],
            recall[2],
            recall[3],
            self.gates,
            self.proposals,
            self.whole
        )
    }
}

fn quoted(s: &str) -> String {
    let mut out = String::from("\"");
    for c in s.chars() {
        match c {
            '"' | '\\' => {
                out.push('\\');
                out.push(c)
            }
            '\0'..='\u{1f}' => out.push_str(&format!("\\u{:04x}", c as u32)),
            _ => out.push(c),
        }
    }
    out.push('"');
    out
}
fn diagnostic_groups(groups: &BTreeMap<&str, DiagnosisCounts>) -> String {
    groups
        .iter()
        .map(|(k, v)| format!("{}:{}", quoted(k), v.json()))
        .collect::<Vec<_>>()
        .join(",")
}

fn cmd_diagnose(args: &[String]) {
    assert!(args.len() >= 4, "diagnose requires assets and a JSONL or TSV dataset");
    let mode = option(args, "--mode", "t9");
    let split = option(args, "--split", "all");
    assert!(split == "all" || (args[3].ends_with(".jsonl") && matches!(split, "dev" | "test")));
    let rows = diagnostic_rows(&args[3], mode, split);
    let measure_beam = args.iter().any(|arg| arg == "--neural-beam");
    let (res, cfg) = evaluation_setup(Path::new(&args[2]), None, mode, args);
    let neural = cfg.enable_neural_rescore;
    let mut s = NonaSession::new(res, UserStore::new_in_memory(), cfg);
    let lex = s.reference_lexicon(rows.iter().map(|r| r.target.as_str()));
    let mut runs = vec![];
    for (beam_size, frame_size, nbest) in [
        (24, 36, 16),
        (48, 36, 16),
        (96, 36, 32),
        (192, 36, 32),
        (192, 128, 32),
    ] {
        let mut cfg = s.config.clone();
        cfg.decode = nona_engine::DecodeConfig {
            beam_size,
            frame_size,
            nbest,
            ..Default::default()
        };
        s.set_decode_config(cfg.decode);
        let mut timing = Timing::default();
        let mut noisy = Timing::default();
        let mut overall = DiagnosisCounts::default();
        let mut noise = DiagnosisCounts::default();
        let mut domains = BTreeMap::<&str, DiagnosisCounts>::new();
        let mut buckets = BTreeMap::<&str, DiagnosisCounts>::new();
        let mut cases = vec![];
        let mut samples = BTreeMap::<&str, Vec<String>>::new();
        for r in &rows {
            s.reset();
            cfg.enable_t9_mixed_english = r.domain == "mixed_zh_en";
            s.set_config(cfg.clone());
            s.set_surrounding_context(&r.context);
            s.reset();
            let t = if r.noise { &mut noisy } else { &mut timing };
            let history = t.type_keys(&mut s, &r.input);
            let gate = s.neural_gate_reason();
            t.score(&mut s);
            let d = s.diagnose_reference(&r.target, &r.pinyin, &lex, gate);
            if r.noise {
                noise.record(&d)
            } else {
                overall.record(&d);
                domains.entry(&r.domain).or_default().record(&d);
                if !r.bucket.is_empty() {
                    buckets.entry(&r.bucket).or_default().record(&d)
                }
            }
            let number = |x: Option<usize>| x.map_or("null".into(), |n| n.to_string());
            let case = format!(
                r#"{{"id":{},"domain":{},"bucket":{},"input":{},"reference":{},"top":{},"stage":"{}","rank":{},"first_loss_col":{},"proposed":{},"survived":{},"graph_path":{},"uncapped_path":{},"proposal_reason":{},"whole_phrase_in_lexicon":{},"neural_gated_off_reason":"{}","is_noise":{}}}"#,
                quoted(&r.id),
                quoted(&r.domain),
                quoted(&r.bucket),
                quoted(&r.input),
                quoted(&r.target),
                quoted(top(&s)),
                d.stage,
                number(d.rank),
                number(d.first_loss_col),
                d.proposed,
                d.survived,
                d.graph_path,
                d.uncapped_path,
                d.proposal_reason.map_or("null".into(), quoted),
                d.whole_phrase_in_lexicon,
                gate,
                r.noise
            );
            if !r.noise && d.stage != "hit" {
                let list = samples.entry(d.stage).or_default();
                if list.len() < 10 {
                    list.push(case.clone())
                }
            }
            cases.push(case);
            if measure_beam {
                t.rewind(&mut s, &history);
            }
        }
        timing.typing.sort_by(f64::total_cmp);
        let [p50, p95, p99] = [0.50, 0.95, 0.99].map(|p| percentile(&timing.typing, p));
        let beam_timing = if measure_beam {
            format!(r#","timing":{},"noise_timing":{}"#, timing.json(), noisy.json())
        } else {
            String::new()
        };
        let header = format!(
            r#""beam_size":{beam_size},"frame_size":{frame_size},"nbest":{nbest},"type_ms":{{"p50":{p50:.6},"p95":{p95:.6},"p99":{p99:.6}}}{beam_timing},"overall":{}"#,
            overall.json()
        );
        let samples = samples
            .iter()
            .map(|(k, v)| format!("\"{k}\":[{}]", v.join(",")))
            .collect::<Vec<_>>()
            .join(",");
        let details = format!(
            r#""domains":{{{}}},"buckets":{{{}}},"noise":{},"samples":{{{samples}}}"#,
            diagnostic_groups(&domains),
            diagnostic_groups(&buckets),
            noise.json()
        );
        if runs.is_empty() {
            println!("{{{header},{details}}}")
        } else {
            println!("{{{header}}}")
        }
        runs.push(format!(
            r#"{{{header},{details},"cases":[{}]}}"#,
            cases.join(",")
        ));
        if !args.iter().any(|a| a == "--sweep") {
            break;
        }
    }
    let out = option(args, "--json-out", "");
    if !out.is_empty() {
        std::fs::write(
            out,
            format!(
                r#"{{"dataset":{},"mode":"{mode}","neural":{neural},"runs":[{}]}}"#,
                quoted(&args[3]),
                runs.join(",")
            ),
        )
        .unwrap();
    }
}
