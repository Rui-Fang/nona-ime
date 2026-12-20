//! Host CLI for compiling Nona IME v2 zero-copy binary assets (`.ndict`, `.nlm`, `.ntab`)
//! and running the `zh_t9_bench_v1` T9 / QWERTY / Shuangpin accuracy, latency & RSS benchmark.

use std::fs::File;
use std::io::{BufRead, BufReader};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Instant;

use nona_dict::{
    compile_entries_to_file, compile_entries_to_file_ranked, load_libime_binary_dict,
    load_libime_text_dict, load_rime_yaml_dict, load_scel_dict, NdictView,
};
use nona_engine::{EngineConfig, EngineResources, InputMode, NonaSession};
use nona_lm::{compile_arpa_to_file, ArpaCompileOptions, NlmView};
use nona_pinyin::ShuangpinScheme;
use nona_text::{ChaiziTable, EnglishTable, OpenCcMode, OpenCcTable, StrokeTable};
use nona_user::UserStore;

fn main() {
    let args: Vec<String> = std::env::args().collect();
    if args.len() < 2 {
        eprintln!("Usage:");
        eprintln!("  nona-cli build-assets <raw_dir> <repo_data_dir> <out_dir>");
        eprintln!("  nona-cli compile-dict <input.(yaml|scel|dict|txt)> <out.ndict>");
        eprintln!("  nona-cli bench <assets_dir> <zh_t9_bench_v1.tsv> [--mode t9|qwerty] [--extra <extra.ndict>]");
        eprintln!("  nona-cli smoke <assets_dir>");
        std::process::exit(2);
    }

    match args[1].as_str() {
        "build-assets" => {
            let raw_dir = PathBuf::from(&args[2]);
            let data_dir = PathBuf::from(&args[3]);
            let out_dir = PathBuf::from(&args[4]);
            cmd_build_assets(&raw_dir, &data_dir, &out_dir);
        }
        "compile-dict" => {
            let input = PathBuf::from(&args[2]);
            let out = PathBuf::from(&args[3]);
            cmd_compile_dict(&input, &out);
        }
        "bench" => {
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
            cmd_bench(&assets_dir, &tsv, &mode, extra.as_deref());
        }
        "smoke" => {
            let assets_dir = PathBuf::from(&args[2]);
            cmd_smoke(&assets_dir);
        }
        other => {
            eprintln!("Unknown subcommand: {other}");
            std::process::exit(2);
        }
    }
}

fn cmd_build_assets(raw_dir: &Path, data_dir: &Path, out_dir: &Path) {
    std::fs::create_dir_all(out_dir).expect("create out_dir");

    // 1. base.nlm FIRST (from lm_sc.arpa) so base.ndict can be LM-unigram presorted!
    // Mild tail pruning keeps Sent@1/Sent@5 well above v0.1.0 while halving .nlm footprint.
    let t1 = Instant::now();
    let lm_opts = ArpaCompileOptions {
        min_bigram_prob: Some(-3.8),
        min_trigram_prob: Some(-2.6),
        predict_top_k: 6,
    };
    let nlm_path = out_dir.join("base.nlm");
    let nlm_sz = compile_arpa_to_file(
        raw_dir.join("extracted/lm_sc.arpa"),
        &nlm_path,
        &lm_opts,
    )
    .expect("compile base.nlm");
    let lm_view = NlmView::from_file(&nlm_path).expect("verify base.nlm");
    println!(
        "Built base.nlm: vocab={} bos={} eos={} unk={} -> {:.2} MB in {:.2}s",
        lm_view.vocab_count(),
        lm_view.bos_id(),
        lm_view.eos_id(),
        lm_view.unk_id(),
        nlm_sz as f64 / 1_048_576.0,
        t1.elapsed().as_secs_f64()
    );

    // 2. base.ndict (dict_sc.txt + dict_extb.txt), pre-sorted by `(dict_cost + lm_unigram)`
    let t0 = Instant::now();
    let mut entries = load_libime_text_dict(raw_dir.join("extracted/dict_sc.txt"))
        .expect("load dict_sc.txt");
    let extb_path = raw_dir.join("extracted/dict_extb.txt");
    if extb_path.is_file() {
        let extb = load_libime_text_dict(&extb_path).expect("load dict_extb.txt");
        entries.extend(extb);
    }
    let ndict_sz = compile_entries_to_file_ranked(
        &entries,
        out_dir.join("base.ndict"),
        |word| lm_view.unigram_score(lm_view.word_id_or_unk(word)),
    )
    .expect("compile base.ndict");
    println!(
        "Built base.ndict (LM-presorted): {} entries -> {:.2} MB in {:.2}s",
        entries.len(),
        ndict_sz as f64 / 1_048_576.0,
        t0.elapsed().as_secs_f64()
    );

    // 3. opencc.ntab
    let t2 = Instant::now();
    let occ_sz = OpenCcTable::compile_from_opencc_dir(
        raw_dir.join("opencc"),
        out_dir.join("opencc.ntab"),
    )
    .expect("compile opencc.ntab");
    println!(
        "Built opencc.ntab: {:.1} KB in {:.2}s",
        occ_sz as f64 / 1024.0,
        t2.elapsed().as_secs_f64()
    );

    // 4. chaizi.ntab
    let cz_sz = ChaiziTable::compile_from_text(
        data_dir.join("chaizi.txt"),
        out_dir.join("chaizi.ntab"),
    )
    .expect("compile chaizi.ntab");
    println!("Built chaizi.ntab: {:.1} KB", cz_sz as f64 / 1024.0);

    // 5. stroke.ntab
    let st_sz = StrokeTable::compile_from_mb(
        raw_dir.join("extracted/py_stroke.mb"),
        out_dir.join("stroke.ntab"),
    )
    .expect("compile stroke.ntab");
    println!("Built stroke.ntab: {:.1} KB", st_sz as f64 / 1024.0);

    // 6. en_words.ntab
    let en_sz = EnglishTable::compile(
        raw_dir.join("extracted/en_dict.txt"),
        data_dir.join("t9_english.txt"),
        out_dir.join("en_words.ntab"),
        35_000,
    )
    .expect("compile en_words.ntab");
    println!("Built en_words.ntab: {:.1} KB", en_sz as f64 / 1024.0);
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

fn load_resources(assets_dir: &Path, extra_dict: Option<&Path>) -> EngineResources {
    let base_dict = Arc::new(NdictView::from_file(assets_dir.join("base.ndict")).expect("base.ndict"));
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
        extra_dicts,
        lm,
        opencc,
        chaizi,
        stroke,
        english,
    }
}

fn cmd_smoke(assets_dir: &Path) {
    let t0 = Instant::now();
    let res = load_resources(assets_dir, None);
    println!("mmap load time: {:.3} ms", t0.elapsed().as_secs_f64() * 1000.0);
    let mut session = NonaSession::new(res, UserStore::new_in_memory(), EngineConfig::default());

    // 1. T9 Chinese + mixed English
    for ch in "64426".chars() {
        session.push_char(ch);
    }
    println!(
        "T9 64426 top5: {:?}",
        session.candidates().iter().take(5).map(|c| &c.display).collect::<Vec<_>>()
    );
    session.reset();

    for ch in "778".chars() {
        session.push_char(ch);
    }
    println!(
        "T9 778 top6 (with mixed PPT): {:?}",
        session.candidates().iter().take(6).map(|c| &c.display).collect::<Vec<_>>()
    );
    session.reset();

    // 2. OpenCC phrase disambiguation + TW variants
    if let Some(ref occ) = session.resources.opencc {
        println!("OpenCC S2T 头发发现: {}", occ.convert("头发发现", OpenCcMode::S2T));
        println!("OpenCC S2T 皇后后面: {}", occ.convert("皇后后面", OpenCcMode::S2T));
        println!("OpenCC S2TW 这里软件: {}", occ.convert("这里软件", OpenCcMode::S2TW));
        println!("OpenCC S2TWP 这里软件: {}", occ.convert("这里软件", OpenCcMode::S2TWP));
    }

    // 3. Shuangpin (Xiaohe: ni hc -> 你好)
    let mut sp_cfg = session.config.clone();
    sp_cfg.input_mode = InputMode::ChineseShuangpin;
    sp_cfg.shuangpin_scheme = ShuangpinScheme::Xiaohe;
    session.set_config(sp_cfg);
    for ch in "nihc".chars() {
        session.push_char(ch);
    }
    println!(
        "Shuangpin(Xiaohe) nihc top5: {:?}",
        session.candidates().iter().take(5).map(|c| &c.display).collect::<Vec<_>>()
    );
    session.reset();

    // 4. u-mode Chaizi (switch back to 26-key ChineseQwerty; uhuohuo -> 炏/焱)
    let mut cz_cfg = session.config.clone();
    cz_cfg.input_mode = InputMode::ChineseQwerty;
    session.set_config(cz_cfg);
    for ch in "uhuohuo".chars() {
        session.push_char(ch);
    }
    println!(
        "Chaizi uhuohuo top5: {:?}",
        session.candidates().iter().take(5).map(|c| &c.display).collect::<Vec<_>>()
    );
    session.reset();

    // 5. English 26-key completion
    let mut en_cfg = session.config.clone();
    en_cfg.input_mode = InputMode::EnglishQwerty;
    session.set_config(en_cfg);
    for ch in "App".chars() {
        session.push_char(ch);
    }
    println!(
        "English App top5: {:?}",
        session.candidates().iter().take(5).map(|c| &c.display).collect::<Vec<_>>()
    );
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

fn cmd_bench(assets_dir: &Path, tsv: &Path, mode: &str, extra_dict: Option<&Path>) {
    let t_load = Instant::now();
    let res = load_resources(assets_dir, extra_dict);
    let load_ms = t_load.elapsed().as_secs_f64() * 1000.0;

    let mut cfg = EngineConfig::default();
    cfg.input_mode = if mode == "qwerty" {
        InputMode::ChineseQwerty
    } else {
        InputMode::ChineseT9
    };
    cfg.enable_learning = false;
    cfg.enable_t9_mixed_english = false;
    let mut session = NonaSession::new(res, UserStore::new_in_memory(), cfg);

    struct Row {
        id: String,
        domain: String,
        input: String,
        reference: String,
    }
    let mut rows = Vec::new();
    let f = File::open(tsv).expect("open tsv");
    for (li, line) in BufReader::new(f).lines().enumerate() {
        let line = line.expect("read line");
        if li == 0 {
            continue;
        }
        let cols: Vec<&str> = line.split('\t').collect();
        if cols.len() < 6 {
            continue;
        }
        let input = if mode == "qwerty" {
            cols[4].to_string()
        } else {
            cols[5].to_string()
        };
        rows.push(Row {
            id: cols[0].to_string(),
            domain: cols[1].to_string(),
            input,
            reference: cols[2].to_string(),
        });
    }

    let mut eval_count = 0usize;
    let mut sent1_hits = 0usize;
    let mut sent5_hits = 0usize;
    let mut total_ed = 0usize;
    let mut total_ref_chars = 0usize;
    let mut type_ms: Vec<f64> = Vec::with_capacity(10_000);
    let mut back_ms: Vec<f64> = Vec::with_capacity(10_000);
    let mut bs_checks = 0usize;
    let mut bs_mismatches = 0usize;

    for row in &rows {
        session.reset();
        let mut forward_top1: Vec<String> = Vec::with_capacity(row.input.len());
        for ch in row.input.chars() {
            let t0 = Instant::now();
            session.push_char(ch);
            type_ms.push(t0.elapsed().as_secs_f64() * 1000.0);
            let top = session
                .candidates()
                .first()
                .map(|c| c.display.clone())
                .unwrap_or_default();
            forward_top1.push(top);
        }

        if !row.reference.is_empty() && row.domain != "stress" {
            eval_count += 1;
            let cands: Vec<&str> = session
                .candidates()
                .iter()
                .take(5)
                .map(|c| c.display.as_str())
                .collect();
            let top1 = cands.first().copied().unwrap_or("");
            if top1 == row.reference {
                sent1_hits += 1;
            }
            if cands.iter().any(|&c| c == row.reference) {
                sent5_hits += 1;
            }
            total_ed += edit_distance(top1, &row.reference);
            total_ref_chars += row.reference.chars().count();
        }

        // Backspace consistency check
        for step in (0..row.input.len()).rev() {
            let t0 = Instant::now();
            session.backspace();
            back_ms.push(t0.elapsed().as_secs_f64() * 1000.0);
            if step > 0 {
                bs_checks += 1;
                let top = session
                    .candidates()
                    .first()
                    .map(|c| c.display.as_str())
                    .unwrap_or("");
                if top != forward_top1[step - 1] {
                    bs_mismatches += 1;
                }
            }
        }
    }

    type_ms.sort_by(|a, b| a.total_cmp(b));
    back_ms.sort_by(|a, b| a.total_cmp(b));

    let sent1_pct = sent1_hits as f64 * 100.0 / eval_count.max(1) as f64;
    let sent5_pct = sent5_hits as f64 * 100.0 / eval_count.max(1) as f64;
    let char_acc = (1.0 - total_ed as f64 / total_ref_chars.max(1) as f64) * 100.0;

    // Read Linux VmRSS / RssAnon if available
    let rss_info = std::fs::read_to_string("/proc/self/status")
        .ok()
        .map(|s| {
            s.lines()
                .filter(|l| {
                    l.starts_with("VmRSS:")
                        || l.starts_with("RssAnon:")
                        || l.starts_with("RssFile:")
                })
                .collect::<Vec<_>>()
                .join(" | ")
        })
        .unwrap_or_default();

    println!("=== Nona v2 Rust Benchmark (mode={mode}) ===");
    println!("load_ms:     {load_ms:.3} ms");
    println!("accuracy:    eval={eval_count}  Sent@1={sent1_pct:.2}% ({sent1_hits}/{eval_count})  Sent@5={sent5_pct:.2}% ({sent5_hits}/{eval_count})  CharAcc@1={char_acc:.2}% (ed={total_ed}/{total_ref_chars})");
    println!(
        "type_ms:     n={}  P50={:.4}  P95={:.4}  P99={:.4}  Max={:.4}",
        type_ms.len(),
        percentile(&type_ms, 0.50),
        percentile(&type_ms, 0.95),
        percentile(&type_ms, 0.99),
        type_ms.last().copied().unwrap_or(0.0)
    );
    println!(
        "back_ms:     n={}  P50={:.4}  P95={:.4}  P99={:.4}  Max={:.4}",
        back_ms.len(),
        percentile(&back_ms, 0.50),
        percentile(&back_ms, 0.95),
        percentile(&back_ms, 0.99),
        back_ms.last().copied().unwrap_or(0.0)
    );
    println!("backspace:   checks={bs_checks}  mismatches={bs_mismatches}");
    if !rss_info.is_empty() {
        println!("memory:      {rss_info}");
    }
    let _ = rows.first().map(|r| &r.id);
}
