//! Android JNI cdylib (`libnona_engine.so`):
//! - Zero-copy mmap loading directly from uncompressed APK asset FDs (offset + length) or files
//! - Single-call `DirectByteBuffer` flat snapshot event bridge
//! - On-device LM-ranked `.ndict` compiler (`.dict.yaml`, `.scel`, `.dict`, TSV) + dynamic mount/unmount
//! - Personal dictionary snapshot, WAL compaction, custom phrases, and voice hotword export

use std::collections::HashMap;
#[cfg(unix)]
use std::fs::File;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::Path;
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, OnceLock};

use jni::objects::{JByteBuffer, JClass, JObjectArray, JString};
use jni::sys::{jboolean, jint, jlong, jobjectArray, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;

use nona_dict::{
    compile_entries_to_file, compile_entries_to_file_with_lm, load_libime_binary_dict,
    load_libime_text_dict, load_rime_yaml_dict, load_scel_dict, NdictView,
};
use nona_engine::session::{BeamRescoreResult, NeuralGateMode};
use nona_engine::{
    encode_snapshot_to_buf, EngineConfig, EngineResources, InputMode, NonaSession,
};
use nona_lm::NlmView;
use nona_nn::{KvTreeSession, NnlmView};
use nona_pinyin::graph::KeyAlts;
use nona_pinyin::{FuzzyFlags, ShuangpinScheme, SyllableId};
use nona_text::{ChaiziTable, EnglishTable, OpenCcMode, OpenCcTable, StrokeTable};
use nona_user::{escape_tsv_field, unescape_tsv_field, CustomPhrase, UserStore};

#[cfg(unix)]
use std::os::unix::io::FromRawFd;

enum PendingRescore {
    Beam(BeamRescoreResult),
    Scores(Vec<usize>, Vec<f32>),
}

pub struct EngineHandle {
    warmup_base_dict: Arc<NdictView>,
    warmup_lm: Arc<NlmView>,
    warmup_nnlm: Option<Arc<NnlmView>>,
    pending_rescore: Mutex<Option<(u64, PendingRescore)>>,
    session: Mutex<NonaSession>,
    kv_tree: Mutex<Option<(Arc<NnlmView>, Box<KvTreeSession>)>>,
}

fn apply_recommended_neural_profile(cfg: &mut EngineConfig, has_char_nnlm: bool) {
    cfg.neural_gate_mode = if has_char_nnlm { NeuralGateMode::Contextual } else { NeuralGateMode::Legacy };
    cfg.neural_beta_q1000 = 700.0;
    cfg.neural_beam_size = 0;
    if has_char_nnlm && cfg.input_mode == InputMode::ChineseT9 {
        cfg.neural_min_chars = 3;
        cfg.neural_topk = 16;
        cfg.neural_beam_expand = 16;
    } else {
        cfg.neural_min_chars = 5;
        cfg.neural_topk = 8;
        cfg.neural_beam_expand = EngineConfig::default().neural_beam_expand;
    }
}

fn has_char_model(res: &EngineResources) -> bool {
    res.nnlm.as_ref().is_some_and(|model| model.header().is_char_tokenizer())
}

static NEXT_HANDLE_ID: AtomicI64 = AtomicI64::new(1);
static HANDLE_REGISTRY: OnceLock<Mutex<HashMap<jlong, Arc<EngineHandle>>>> = OnceLock::new();

fn handle_registry() -> &'static Mutex<HashMap<jlong, Arc<EngineHandle>>> {
    HANDLE_REGISTRY.get_or_init(|| Mutex::new(HashMap::new()))
}

fn register_handle(session: NonaSession) -> jlong {
    let id = NEXT_HANDLE_ID.fetch_add(1, Ordering::Relaxed);
    let arc = Arc::new(EngineHandle {
        warmup_base_dict: session.resources.base_dict.clone(),
        warmup_lm: session.resources.lm.clone(),
        warmup_nnlm: session.resources.nnlm.clone(),
        session: Mutex::new(session),
        kv_tree: Mutex::new(None),
        pending_rescore: Mutex::new(None),
    });
    let mut reg = handle_registry().lock().unwrap_or_else(|e| e.into_inner());
    reg.insert(id, arc);
    id
}

fn handle_arc(id: jlong) -> Option<Arc<EngineHandle>> {
    if id <= 0 {
        return None;
    }
    let reg = handle_registry().lock().unwrap_or_else(|e| e.into_inner());
    reg.get(&id).cloned()
}

fn remove_handle(id: jlong) -> Option<Arc<EngineHandle>> {
    if id <= 0 {
        return None;
    }
    let mut reg = handle_registry().lock().unwrap_or_else(|e| e.into_inner());
    reg.remove(&id)
}

fn lock_session(h: &EngineHandle) -> MutexGuard<'_, NonaSession> {
    h.session.lock().unwrap_or_else(|e| {
        let mut g = e.into_inner();
        g.reset();
        g
    })
}

fn clear_exc(env: &mut JNIEnv) {
    if env.exception_check().unwrap_or(false) {
        let _ = env.exception_clear();
    }
}

fn jstr(env: &mut JNIEnv, s: &JString) -> String {
    if s.is_null() {
        return String::new();
    }
    match env.get_string(s) {
        Ok(v) => v.into(),
        Err(_) => {
            clear_exc(env);
            String::new()
        }
    }
}

#[cfg(unix)]
fn checked_slice_args(off: jlong, len: jlong) -> Option<(u64, usize)> {
    if off < 0 || len <= 0 {
        return None;
    }
    let u_off = u64::try_from(off).ok()?;
    let u_len = usize::try_from(len).ok()?;
    Some((u_off, u_len))
}

/// Create engine from file paths (used for unit tests or extracted assets).
#[no_mangle]
pub extern "system" fn Java_online_rayf_nonaime_engine_NonaEngineBridge_nativeCreateFromPaths(
    mut env: JNIEnv,
    _cls: JClass,
    base_dict_path: JString,
    lm_path: JString,
    opencc_path: JString,
    chaizi_path: JString,
    stroke_path: JString,
    english_path: JString,
    user_dir: JString,
) -> jlong {
    catch_unwind(AssertUnwindSafe(move || {
        let bd_p = jstr(&mut env, &base_dict_path);
        let lm_p = jstr(&mut env, &lm_path);
        let occ_p = jstr(&mut env, &opencc_path);
        let cz_p = jstr(&mut env, &chaizi_path);
        let st_p = jstr(&mut env, &stroke_path);
        let en_p = jstr(&mut env, &english_path);
        let ud_p = jstr(&mut env, &user_dir);

        let Ok(base_dict) = NdictView::from_file(&bd_p) else { return 0 };
        let Ok(lm) = NlmView::from_file(&lm_p) else { return 0 };
        let opencc = if !occ_p.is_empty() { OpenCcTable::from_file(&occ_p).ok().map(Arc::new) } else { None };
        let chaizi = if !cz_p.is_empty() { ChaiziTable::from_file(&cz_p).ok().map(Arc::new) } else { None };
        let stroke = if !st_p.is_empty() { StrokeTable::from_file(&st_p).ok().map(Arc::new) } else { None };
        let english = if !en_p.is_empty() { EnglishTable::from_file(&en_p).ok().map(Arc::new) } else { None };
        let user = if !ud_p.is_empty() {
            UserStore::open(&ud_p).unwrap_or_else(|_| UserStore::new_in_memory())
        } else {
            UserStore::new_in_memory()
        };

        let res = EngineResources {
            base_dict: Arc::new(base_dict),
            tw_dict: None,
            hk_dict: None,
            extra_dicts: Vec::new(),
            lm: Arc::new(lm),
            nnlm: None,
            opencc,
            chaizi,
            stroke,
            english,
        };
        let mut cfg = EngineConfig::default();
        apply_recommended_neural_profile(&mut cfg, has_char_model(&res));
        let session = NonaSession::new(res, user, cfg);
        register_handle(session)
    }))
    .unwrap_or(0)
}

/// Zero-extraction APK asset mmap creator!
/// Takes duplicated FDs + (offset, length) from `AssetManager.openFd(...)` and maps read-only directly out of `base.apk`.
#[cfg(unix)]
#[no_mangle]
pub extern "system" fn Java_online_rayf_nonaime_engine_NonaEngineBridge_nativeCreateFromAssetFds(
    mut env: JNIEnv,
    _cls: JClass,
    bd_fd: jint, bd_off: jlong, bd_len: jlong,
    lm_fd: jint, lm_off: jlong, lm_len: jlong,
    occ_fd: jint, occ_off: jlong, occ_len: jlong,
    cz_fd: jint, cz_off: jlong, cz_len: jlong,
    st_fd: jint, st_off: jlong, st_len: jlong,
    en_fd: jint, en_off: jlong, en_len: jlong,
    tw_fd: jint, tw_off: jlong, tw_len: jlong,
    hk_fd: jint, hk_off: jlong, hk_len: jlong,
    nn_fd: jint, nn_off: jlong, nn_len: jlong,
    user_dir: JString,
) -> jlong {
    let map_fd = |fd: jint| -> Option<File> {
        if fd < 0 {
            None
        } else {
            // SAFETY: Caller passes detached/owned dup FD via ParcelFileDescriptor.detachFd().
            Some(unsafe { File::from_raw_fd(fd) })
        }
    };

    // Take ownership of all 9 FDs immediately so early returns never leak any FD.
    let bd_f = map_fd(bd_fd);
    let lm_f = map_fd(lm_fd);
    let occ_f = map_fd(occ_fd);
    let cz_f = map_fd(cz_fd);
    let st_f = map_fd(st_fd);
    let en_f = map_fd(en_fd);
    let tw_f = map_fd(tw_fd);
    let hk_f = map_fd(hk_fd);
    let nn_f = map_fd(nn_fd);

    catch_unwind(AssertUnwindSafe(move || {
        let Some(bd_f) = bd_f else { return 0 };
        let Some(lm_f) = lm_f else { return 0 };
        let Some((bd_o, bd_l)) = checked_slice_args(bd_off, bd_len) else { return 0 };
        let Some((lm_o, lm_l)) = checked_slice_args(lm_off, lm_len) else { return 0 };
        let Ok(base_dict) = (unsafe { NdictView::from_file_slice(&bd_f, bd_o, bd_l) }) else {
            return 0;
        };
        let Ok(lm) = (unsafe { NlmView::from_file_slice(&lm_f, lm_o, lm_l) }) else {
            return 0;
        };

        let opencc = occ_f.and_then(|f| {
            let (o, l) = checked_slice_args(occ_off, occ_len)?;
            unsafe { OpenCcTable::from_file_slice(&f, o, l) }.ok().map(Arc::new)
        });
        let chaizi = cz_f.and_then(|f| {
            let (o, l) = checked_slice_args(cz_off, cz_len)?;
            unsafe { ChaiziTable::from_file_slice(&f, o, l) }.ok().map(Arc::new)
        });
        let stroke = st_f.and_then(|f| {
            let (o, l) = checked_slice_args(st_off, st_len)?;
            unsafe { StrokeTable::from_file_slice(&f, o, l) }.ok().map(Arc::new)
        });
        let english = en_f.and_then(|f| {
            let (o, l) = checked_slice_args(en_off, en_len)?;
            unsafe { EnglishTable::from_file_slice(&f, o, l) }.ok().map(Arc::new)
        });
        let tw_dict = tw_f.and_then(|f| {
            let (o, l) = checked_slice_args(tw_off, tw_len)?;
            unsafe { NdictView::from_file_slice(&f, o, l) }.ok().map(Arc::new)
        });
        let hk_dict = hk_f.and_then(|f| {
            let (o, l) = checked_slice_args(hk_off, hk_len)?;
            unsafe { NdictView::from_file_slice(&f, o, l) }.ok().map(Arc::new)
        });
        let nnlm = nn_f.and_then(|f| {
            let (o, l) = checked_slice_args(nn_off, nn_len)?;
            unsafe { NnlmView::from_file_slice(&f, o, l) }.ok().map(Arc::new)
        });

        let ud_p = jstr(&mut env, &user_dir);
        let user = if !ud_p.is_empty() {
            UserStore::open(&ud_p).unwrap_or_else(|_| UserStore::new_in_memory())
        } else {
            UserStore::new_in_memory()
        };

        let res = EngineResources {
            base_dict: Arc::new(base_dict),
            tw_dict,
            hk_dict,
            extra_dicts: Vec::new(),
            lm: Arc::new(lm),
            nnlm,
            opencc,
            chaizi,
            stroke,
            english,
        };
        let mut cfg = EngineConfig::default();
        apply_recommended_neural_profile(&mut cfg, has_char_model(&res));
        let session = NonaSession::new(res, user, cfg);
        register_handle(session)
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_online_rayf_nonaime_engine_NonaEngineBridge_nativeDestroy(
    _env: JNIEnv,
    _cls: JClass,
    handle: jlong,
    flush_before_destroy: jboolean,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if let Some(arc) = remove_handle(handle) {
            if flush_before_destroy != 0 {
                let mut s = lock_session(&arc);
                s.confirm_pending_learning();
                let _ = s.user.compact_snapshot();
            }
        }
    }));
}

#[no_mangle]
pub extern "system" fn Java_online_rayf_nonaime_engine_NonaEngineBridge_nativeProcessEvent(
    mut env: JNIEnv,
    _cls: JClass,
    handle: jlong,
    event_code: jint,
    arg0: jlong,
    arg1: jlong,
    max_cands: jint,
    out_buf: JByteBuffer,
) -> jint {
    catch_unwind(AssertUnwindSafe(move || {
        let Some(h) = handle_arc(handle) else { return 0 };
        let ptr = match env.get_direct_buffer_address(&out_buf) {
            Ok(p) => p,
            Err(_) => {
                clear_exc(&mut env);
                return 0;
            }
        };
        let cap = match env.get_direct_buffer_capacity(&out_buf) {
            Ok(c) => c,
            Err(_) => {
                clear_exc(&mut env);
                return 0;
            }
        };
        if ptr.is_null() || cap < 32 {
            return 0;
        }

        let mut s = lock_session(&h);

        match event_code {
            1 => {
                if let Some(ch) = u32::try_from(arg0).ok().and_then(char::from_u32) {
                    let alts = KeyAlts::unpack_u64(arg1 as u64);
                    if alts.is_empty() {
                        s.push_char(ch);
                    } else {
                        s.push_char_with_alts(ch, alts);
                    }
                }
            }
            2 => {
                s.backspace();
            }
            3 => {
                if let Ok(idx) = usize::try_from(arg0) {
                    s.select_candidate(idx, arg1);
                }
            }
            4 => {
                s.reset();
            }
            5 => {
                s.commit_raw_input();
            }
            6 => {
                let begin = ((arg0 >> 16) & 0xFFFF) as u16;
                let end = (arg0 & 0xFFFF) as u16;
                let syl = SyllableId((arg1 & 0xFFFF) as u16);
                let expected_rev = ((arg1 as u64) >> 16) & 0xFFFF_FFFF_FFFF;
                s.lock_t9_syllable(expected_rev, begin, end, syl);
            }
            7 => {
                s.unlock_last_t9_syllable();
            }
            8 => {
                if let Ok(digit) = u8::try_from(arg0) {
                    s.push_stroke_filter(digit);
                }
            }
            9 => {
                s.clear_stroke_filter();
            }
            10 => {}
            11 => {
                if let Ok(idx) = usize::try_from(arg0) {
                    s.forget_candidate(idx);
                }
            }
            // The UI has checked the active gesture and can publish new slots now.
            12 => {
                let pending = h.pending_rescore.lock().unwrap_or_else(|e| e.into_inner()).take();
                let Some((rev, result)) = pending else { return 0 };
                if rev != arg0 as u64 || rev != s.revision {
                    return 0;
                }
                let changed = match result {
                    PendingRescore::Beam(result) => s.apply_neural_beam_rescore(result),
                    PendingRescore::Scores(indices, scores) => s.apply_neural_rescore(rev, &indices, &scores),
                };
                if !changed {
                    return 0;
                }
            }
            _ => return 0,
        }

        // SAFETY: Caller provides a valid writable DirectByteBuffer for the duration of this JNI call.
        let slice = unsafe { std::slice::from_raw_parts_mut(ptr, cap) };
        encode_snapshot_to_buf(&mut s, max_cands.max(1) as usize, slice) as jint
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_online_rayf_nonaime_engine_NonaEngineBridge_nativeRescoreAsync(
    _env: JNIEnv,
    _cls: JClass,
    handle: jlong,
    expected_rev: jlong,
) -> jint {
    catch_unwind(AssertUnwindSafe(move || {
        let Some(h) = handle_arc(handle) else { return 0 };
        if expected_rev < 0 {
            return 0;
        }
        // Inference never changes the mapping of visible slots under a user's finger.
        let s = lock_session(&h);
        let result = if let Some(job) = s.prepare_neural_beam_rescore(expected_rev as u64) {
            drop(s);
            let result = {
                let mut cache = h.kv_tree.lock().unwrap_or_else(|e| e.into_inner());
                if !cache.as_ref().is_some_and(|(model, _)| Arc::ptr_eq(model, &job.nnlm)) {
                    *cache = Some((job.nnlm.clone(), Box::new(KvTreeSession::new(&job.nnlm))));
                }
                job.execute(&mut cache.as_mut().unwrap().1)
            };
            PendingRescore::Beam(result)
        } else {
            let Some(job) = s.prepare_neural_rescore(expected_rev as u64) else { return 0 };
            drop(s);
            let refs: Vec<&str> = job.texts.iter().map(|t| t.as_str()).collect();
            let scores = job.nnlm.score_candidates_for_ranking(&job.context, &refs);
            PendingRescore::Scores(job.indices, scores)
        };
        *h.pending_rescore.lock().unwrap_or_else(|e| e.into_inner()) =
            Some((expected_rev as u64, result));
        1
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_online_rayf_nonaime_engine_NonaEngineBridge_nativeUpdateConfig(
    _env: JNIEnv,
    _cls: JClass,
    handle: jlong,
    input_mode: jint,
    shuangpin_scheme: jint,
    opencc_mode: jint,
    fuzzy_bits: jint,
    enable_prediction: jboolean,
    enable_t9_mixed: jboolean,
    enable_en_comp: jboolean,
    enable_learning: jboolean,
    enable_neural_rescore: jboolean,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        let Some(h) = handle_arc(handle) else { return };
        let mut s = lock_session(&h);
        let mut cfg = s.config.clone();
        cfg.input_mode = InputMode::from_u8(input_mode as u8);
        cfg.shuangpin_scheme = ShuangpinScheme::from_u8(shuangpin_scheme as u8);
        cfg.opencc_mode = OpenCcMode::from_u8(opencc_mode as u8);
        cfg.fuzzy = FuzzyFlags::from_bits_truncate(fuzzy_bits as u32);
        cfg.enable_prediction = enable_prediction != 0;
        cfg.enable_t9_mixed_english = enable_t9_mixed != 0;
        cfg.enable_english_completion = enable_en_comp != 0;
        cfg.enable_learning = enable_learning != 0;
        cfg.enable_neural_rescore = enable_neural_rescore != 0;
        apply_recommended_neural_profile(&mut cfg, has_char_model(&s.resources));
        s.set_config(cfg);
    }));
}

#[no_mangle]
pub extern "system" fn Java_online_rayf_nonaime_engine_NonaEngineBridge_nativeSetSurroundingContext(
    mut env: JNIEnv,
    _cls: JClass,
    handle: jlong,
    text_before: JString,
) {
    let _ = catch_unwind(AssertUnwindSafe(move || {
        let Some(h) = handle_arc(handle) else { return };
        let text = jstr(&mut env, &text_before);
        let mut s = lock_session(&h);
        s.set_surrounding_context(&text);
    }));
}

#[no_mangle]
pub extern "system" fn Java_online_rayf_nonaime_engine_NonaEngineBridge_nativeConvertOpenCc(
    mut env: JNIEnv,
    _cls: JClass,
    handle: jlong,
    text: JString,
) -> jstring {
    catch_unwind(AssertUnwindSafe(move || {
        let Some(h) = handle_arc(handle) else { return std::ptr::null_mut() };
        let raw = jstr(&mut env, &text);
        let converted = {
            let s = lock_session(&h);
            s.convert_opencc(&raw)
        };
        match env.new_string(&converted) {
            Ok(js) => js.into_raw(),
            Err(_) => {
                clear_exc(&mut env);
                std::ptr::null_mut()
            }
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_online_rayf_nonaime_engine_NonaEngineBridge_nativeResolvePendingLearning(
    _env: JNIEnv,
    _cls: JClass,
    handle: jlong,
    confirm: jboolean,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        let Some(h) = handle_arc(handle) else { return };
        let mut s = lock_session(&h);
        if confirm != 0 {
            s.confirm_pending_learning();
        } else {
            s.cancel_pending_learning();
        }
    }));
}

#[no_mangle]
pub extern "system" fn Java_online_rayf_nonaime_engine_NonaEngineBridge_nativeWarmupPages(
    _env: JNIEnv,
    _cls: JClass,
    handle: jlong,
) -> jlong {
    catch_unwind(|| {
        let Some(h) = handle_arc(handle) else { return 0 };
        (h.warmup_base_dict.warm_hot_pages()
            + h.warmup_lm.warm_hot_pages()
            + h.warmup_nnlm.as_ref().map_or(0, |nn| nn.warm_hot_pages())) as jlong
    }).unwrap_or(0)
}

#[cfg(all(test, unix))]
#[test]
#[ignore = "requires NONA_ASSETS pointing to release assets"]
fn warm_hot_pages_release_assets() {
    let dir = std::path::PathBuf::from(std::env::var_os("NONA_ASSETS").unwrap());
    let dict = NdictView::from_file(dir.join("base.ndict")).unwrap().warm_hot_pages();
    let lm = NlmView::from_file(dir.join("base.nlm")).unwrap().warm_hot_pages();
    let nn = NnlmView::from_file(dir.join("base.nnlm")).unwrap().warm_hot_pages();
    println!("advised bytes: ndict={dict} nlm={lm} nnlm={nn} total={}", dict + lm + nn);
    assert!(dict > 0 && lm > 0 && nn > 0);
}

#[no_mangle]
pub extern "system" fn Java_online_rayf_nonaime_engine_NonaEngineBridge_nativeFlushUserStore(
    _env: JNIEnv,
    _cls: JClass,
    handle: jlong,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        let Some(h) = handle_arc(handle) else { return };
        let mut s = lock_session(&h);
        s.confirm_pending_learning();
        let _ = s.user.compact_snapshot();
    }));
}

/// On-device dictionary compiler (`.dict.yaml`, `.scel`, `.dict`, TSV -> LM-presorted `.ndict`).
#[no_mangle]
pub extern "system" fn Java_online_rayf_nonaime_engine_NonaEngineBridge_nativeCompileDict(
    mut env: JNIEnv,
    _cls: JClass,
    handle: jlong,
    input_path: JString,
    output_path: JString,
) -> jint {
    catch_unwind(AssertUnwindSafe(move || {
        let inp = jstr(&mut env, &input_path);
        let out = jstr(&mut env, &output_path);
        let lm_arc: Option<Arc<NlmView>> = handle_arc(handle).map(|h| {
            let s = lock_session(&h);
            Arc::clone(&s.resources.lm)
        });
        let p = Path::new(&inp);
        let lower = inp.to_ascii_lowercase();
        let res = if lower.ends_with(".yaml") || lower.ends_with(".yml") {
            load_rime_yaml_dict(p)
        } else if lower.ends_with(".scel") {
            load_scel_dict(p)
        } else if lower.ends_with(".dict") {
            load_libime_binary_dict(p)
        } else {
            load_libime_text_dict(p)
        };
        match res.and_then(|e| {
            if let Some(ref lm) = lm_arc {
                let unk = lm.unk_id();
                compile_entries_to_file_with_lm(
                    &e,
                    Path::new(&out),
                    lm.header_crc32(),
                    lm.vocab_count(),
                    |w| lm.word_id_or_unk(w),
                    |_w, wid| if wid != unk { lm.unigram_score(wid) } else { -6200 },
                )
                .map(|n| n as jint)
            } else {
                compile_entries_to_file(&e, Path::new(&out)).map(|n| n as jint)
            }
        }) {
            Ok(n) => n,
            Err(_) => -1,
        }
    }))
    .unwrap_or(-1)
}

/// Validate a prebuilt `.ndict` file (CRC32 + internal index bounds) and return its entry count, or -1 if invalid.
#[no_mangle]
pub extern "system" fn Java_online_rayf_nonaime_engine_NonaEngineBridge_nativeInspectNdict(
    mut env: JNIEnv,
    _cls: JClass,
    path: JString,
) -> jint {
    catch_unwind(AssertUnwindSafe(move || {
        let p = jstr(&mut env, &path);
        NdictView::from_file_verified(&p)
            .map(|v| v.entry_count() as jint)
            .unwrap_or(-1)
    }))
    .unwrap_or(-1)
}

/// Mount or replace external `.ndict` slices (hot-reload, zero Private Dirty heap).
#[no_mangle]
pub extern "system" fn Java_online_rayf_nonaime_engine_NonaEngineBridge_nativeMountExtraDicts(
    mut env: JNIEnv,
    _cls: JClass,
    handle: jlong,
    ids: JObjectArray,
    paths: JObjectArray,
) -> jint {
    catch_unwind(AssertUnwindSafe(move || {
        let Some(h) = handle_arc(handle) else { return 0 };
        let paths_len = match env.get_array_length(&paths) {
            Ok(n) => n,
            Err(_) => {
                clear_exc(&mut env);
                return 0;
            }
        };
        let ids_len = match env.get_array_length(&ids) {
            Ok(n) => n,
            Err(_) => {
                clear_exc(&mut env);
                return 0;
            }
        };
        let len = paths_len.min(ids_len).max(0);
        let mut pairs = Vec::with_capacity(len as usize);
        for i in 0..len {
            let id_s = match env.get_object_array_element(&ids, i) {
                Ok(o) => {
                    let js = JString::from(o);
                    let s = jstr(&mut env, &js);
                    let _ = env.delete_local_ref(js);
                    s
                }
                Err(_) => {
                    clear_exc(&mut env);
                    String::new()
                }
            };
            let path_s = match env.get_object_array_element(&paths, i) {
                Ok(o) => {
                    let js = JString::from(o);
                    let s = jstr(&mut env, &js);
                    let _ = env.delete_local_ref(js);
                    s
                }
                Err(_) => {
                    clear_exc(&mut env);
                    String::new()
                }
            };
            pairs.push((id_s, path_s));
        }

        // Open and CRC32-verify `.ndict` files BEFORE acquiring session mutex
        let mut mounted = Vec::with_capacity(pairs.len());
        for (id_s, path_s) in pairs {
            if let Ok(view) = NdictView::from_file_verified(&path_s) {
                mounted.push((id_s, Arc::new(view), true));
            }
        }
        let count = mounted.len() as jint;
        let mut s = lock_session(&h);
        s.resources.extra_dicts = mounted;
        s.reset();
        count
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_online_rayf_nonaime_engine_NonaEngineBridge_nativeUserDictOp(
    mut env: JNIEnv,
    _cls: JClass,
    handle: jlong,
    op: jint,
    arg_a: JString,
    arg_b: JString,
    ts_ms: jlong,
) -> jint {
    catch_unwind(AssertUnwindSafe(move || {
        let Some(h) = handle_arc(handle) else { return -1 };
        let a = jstr(&mut env, &arg_a);
        let b = jstr(&mut env, &arg_b);
        let mut s = lock_session(&h);
        match op {
            // 1: add_user_word(pinyin, word, now_ms)
            1 => if s.user.add_user_word(&a, &b, ts_ms).is_ok() { 1 } else { 0 },
            // 2: remove_user_word(pinyin, word)
            2 => if s.user.remove_user_word(&a, &b) { 1 } else { 0 },
            // 3: forget_history_word(word)
            3 => if s.user.forget_history_word(&b) { 1 } else { 0 },
            // 4: clear_recent_learning(cutoff_ms)
            4 => s.user.clear_recent_learning(ts_ms) as jint,
            // 5: clear_user_dict
            5 => {
                let lm = s.resources.lm.clone();
                s.user.clear_user_dict(|w| lm.word_id(w).is_some());
                1
            }
            // 6: clear_user_history
            6 => {
                s.user.clear_user_history();
                1
            }
            _ => -1,
        }
    }))
    .unwrap_or(-1)
}

/// Export personal dictionary snapshot as compact TSV string (`STATS\t...` followed by `E\t...` lines).
#[no_mangle]
pub extern "system" fn Java_online_rayf_nonaime_engine_NonaEngineBridge_nativeGetUserDictSnapshotTsv(
    mut env: JNIEnv,
    _cls: JClass,
    handle: jlong,
    now_ms: jlong,
) -> jstring {
    catch_unwind(AssertUnwindSafe(move || {
        let Some(h) = handle_arc(handle) else { return std::ptr::null_mut() };
        let mut s = lock_session(&h);
        s.confirm_pending_learning();
        let snap = s.user.snapshot(&s.resources.lm, now_ms);
        let mut out = String::with_capacity(snap.entries.len() * 48 + 64);
        out.push_str(&format!(
            "STATS\t{}\t{}\t{}\t{}\t{}\n",
            snap.stats.total_user_words,
            snap.stats.total_boosted_words,
            snap.stats.count_1h,
            snap.stats.count_24h,
            snap.stats.count_7d
        ));
        for e in &snap.entries {
            out.push_str(&format!(
                "E\t{}\t{}\t{}\t{}\t{}\t{}\n",
                e.word,
                e.pinyin,
                e.frequency,
                if e.is_user_word { 1 } else { 0 },
                e.score_boost_q1000,
                e.last_used_ms
            ));
        }
        match env.new_string(&out) {
            Ok(js) => js.into_raw(),
            Err(_) => {
                clear_exc(&mut env);
                std::ptr::null_mut()
            }
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_online_rayf_nonaime_engine_NonaEngineBridge_nativeSetCustomPhrasesTsv(
    mut env: JNIEnv,
    _cls: JClass,
    handle: jlong,
    tsv: JString,
) -> jboolean {
    catch_unwind(AssertUnwindSafe(move || {
        let Some(h) = handle_arc(handle) else { return JNI_FALSE };
        let raw = jstr(&mut env, &tsv);
        let mut phrases = Vec::new();
        for line in raw.lines() {
            let mut cols = line.split('\t');
            if let (Some(key), Some(ord), Some(en), Some(val)) =
                (cols.next(), cols.next(), cols.next(), cols.next())
            {
                if !key.is_empty() && !val.is_empty() {
                    phrases.push(CustomPhrase {
                        key: key.to_string(),
                        order: ord.parse().unwrap_or(1),
                        enabled: en != "0",
                        value: unescape_tsv_field(val),
                    });
                }
            }
        }
        let mut s = lock_session(&h);
        s.user.set_custom_phrases(phrases);
        JNI_TRUE
    }))
    .unwrap_or(JNI_FALSE)
}

#[no_mangle]
pub extern "system" fn Java_online_rayf_nonaime_engine_NonaEngineBridge_nativeGetCustomPhrasesTsv(
    mut env: JNIEnv,
    _cls: JClass,
    handle: jlong,
) -> jstring {
    catch_unwind(AssertUnwindSafe(move || {
        let Some(h) = handle_arc(handle) else { return std::ptr::null_mut() };
        let s = lock_session(&h);
        let mut out = String::new();
        for p in s.user.custom_phrases() {
            let val = escape_tsv_field(&p.value);
            out.push_str(&format!(
                "{}\t{}\t{}\t{}\n",
                p.key,
                p.order,
                if p.enabled { 1 } else { 0 },
                val
            ));
        }
        match env.new_string(&out) {
            Ok(js) => js.into_raw(),
            Err(_) => {
                clear_exc(&mut env);
                std::ptr::null_mut()
            }
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_online_rayf_nonaime_engine_NonaEngineBridge_nativeExportVoiceHotwords(
    mut env: JNIEnv,
    _cls: JClass,
    handle: jlong,
    max_count: jint,
) -> jobjectArray {
    catch_unwind(AssertUnwindSafe(move || {
        let Some(h) = handle_arc(handle) else { return std::ptr::null_mut() };
        let mut s = lock_session(&h);
        let words: Vec<String> = s.user.export_voice_hotwords(max_count.max(0) as usize).to_vec();
        let str_cls = match env.find_class("java/lang/String") {
            Ok(c) => c,
            Err(_) => {
                clear_exc(&mut env);
                return std::ptr::null_mut();
            }
        };
        let arr = match env.new_object_array(words.len() as i32, str_cls, JString::default()) {
            Ok(a) => a,
            Err(_) => {
                clear_exc(&mut env);
                return std::ptr::null_mut();
            }
        };
        for (i, w) in words.iter().enumerate() {
            match env.new_string(w) {
                Ok(js) => {
                    if env.set_object_array_element(&arr, i as i32, &js).is_err() {
                        clear_exc(&mut env);
                    }
                    let _ = env.delete_local_ref(js);
                }
                Err(_) => clear_exc(&mut env),
            }
        }
        arr.into_raw()
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[test]
fn neural_profile_tracks_model_and_input_mode() {
    let mut cfg = EngineConfig { input_mode: InputMode::ChineseT9, ..Default::default() };
    apply_recommended_neural_profile(&mut cfg, true);
    assert_eq!(cfg.neural_gate_mode, NeuralGateMode::Contextual);
    assert_eq!(cfg.neural_beta_q1000, 700.0);
    assert_eq!(
        (cfg.neural_min_chars, cfg.neural_topk, cfg.neural_beam_size, cfg.neural_beam_expand),
        (3, 16, 0, 16)
    );

    cfg.input_mode = InputMode::ChineseQwerty;
    apply_recommended_neural_profile(&mut cfg, true);
    assert_eq!(cfg.neural_gate_mode, NeuralGateMode::Contextual);
    assert_eq!((cfg.neural_min_chars, cfg.neural_topk, cfg.neural_beam_size), (5, 8, 0));

    cfg.input_mode = InputMode::ChineseT9;
    apply_recommended_neural_profile(&mut cfg, false);
    assert_eq!(cfg.neural_gate_mode, NeuralGateMode::Legacy);
    assert_eq!((cfg.neural_min_chars, cfg.neural_topk, cfg.neural_beam_size), (5, 8, 0));
}
