# Nona IME

[![Build & Privacy Gate](https://github.com/Rui-Fang/nona-ime/actions/workflows/ci.yml/badge.svg)](https://github.com/Rui-Fang/nona-ime/actions/workflows/ci.yml)

[中文文档](README_zh.md)

**Nona IME** (`online.rayf.nonaime`) is an offline Android Chinese input method built around a pure-Rust zero-copy `mmap` decoding and neural-rescoring engine, focused on native 9-key (T9) typing alongside 26-key and Shuangpin Pinyin, optional on-device voice recognition, and strict zero-network privacy.

The Android shell and settings architecture originate from [fcitx5-android](https://github.com/fcitx5-android/fcitx5-android) (`0.1.3`), while the C++ `fcitx5` / `libime` backend has been replaced by the standalone Rust workspace under [`rust/`](rust/) (`nona-pinyin`, `nona-dict`, `nona-lm`, `nona-text`, `nona-user`, `nona-nn`, `nona-engine`, `nona-jni`, `nona-cli`). All layouts share the same zero-copy binary dictionary (`.ndict`), 3-gram Kneser-Ney language model (`.nlm`), quantized character-level neural rescorer (`.nnlm`), OpenCC/English/Chaizi lookup tables (`.ntab`), and append-only local user-learning WAL.

## Preview

<table>
  <tr>
    <td align="center" width="33%">
      <img src="docs/media/nona_demo.gif" alt="Nona IME interactive demo" width="270" /><br />
      <sub>Live interaction: T9 composing, 2-row popup, expanded single-char grid, quick settings</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/media/t9_light.png" alt="T9 9-key composing in Nona Light" width="270" /><br />
      <sub>T9 9-Key Composing (Nona Light)</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/media/t9_popup.png" alt="2-row directional long-press popup with case toggle" width="270" /><br />
      <sub>2-Row Long-Press Popup &amp; Swipe-Down Case Toggle</sub>
    </td>
  </tr>
  <tr>
    <td align="center" width="33%">
      <img src="docs/media/t9_dark.png" alt="T9 9-key composing in Nona Dark" width="270" /><br />
      <sub>T9 9-Key Composing (Nona Dark)</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/media/expanded_candidates.png" alt="3-column expanded candidate panel" width="270" /><br />
      <sub>3-Column Expanded Candidates &amp; Single-Char Filter</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/media/quick_settings.png" alt="5x3 quick settings panel" width="270" /><br />
      <sub>5×3 Quick Settings Panel</sub>
    </td>
  </tr>
</table>

<table>
  <tr>
    <td align="center" width="50%">
      <img src="docs/media/settings_home.png" alt="Material 3 settings home" width="250" /><br />
      <sub>Material 3 Settings Home</sub>
    </td>
    <td align="center" width="50%">
      <img src="docs/media/theme_gallery.png" alt="Theme gallery with live T9 preview" width="250" /><br />
      <sub>Theme Gallery &amp; Live Keyboard Preview</sub>
    </td>
  </tr>
</table>

## Key Features

- **Pure-Rust Zero-Copy `mmap` Decoder & Modern 3-Gram LM (`rust/`)**
  - Direct `mmap` loading with `MADV_RANDOM` hint and `NDICT002` dictionaries compiled directly against the bundled language model (`matches_lm() == true`, pre-sorted LM top-K indices): `base.ndict` (~1.31M entries combining `libime`, `rime-ice` 雾凇拼音, and `rime-wanxiang-data` 万象词库) paired with `base.nlm` (`modern_kb_040.nlm`, 524k unigrams / 7.84M bigrams / 1.54M trigrams, a modern Modified Kneser-Ney 3-gram model blended with `libime`).
  - O(1) popcount T9 digit-trie stepping, syllable CSR trie for 26-key/Shuangpin/fuzzy/abbreviation matching, multi-channel abbreviation decoding, and exact incremental forward/backspace state consistency.
  - Long-sentence (`≥ 5` characters) candidate slotting keeps only the primary full sentence at slot `0` and surfaces 2–4 character prefix cuts, alternative short words, and single characters immediately afterward, preventing truncated full-sentence variants from crowding the candidate strip or expanded panel.
- **On-Device Character-Level Neural Rescoring (`nona-nn`)**
  - Pure-Rust zero-copy `mmap` inference of `base.nnlm` (`nona_char_15m_s2.nnlm`, 10.5 MB, 15M-parameter 8-layer GQA character-level causal Transformer with 8,192-char vocabulary, Q4_0 weights + Q8_0 embeddings, fine-tuned with Candidate-Balanced DPO for T9/Pinyin reranking).
  - SIMD kernels for ARMv8.6 `i8mm` (`smmla`), ARMv8.2 `dotprod`, ARM64 NEON, and x86_64 AVX2, plus prefix-tree batching, persistent KV-tree caching, and opt-in neural-guided lattice beam search.
  - Runs asynchronously on an Android `THREAD_PRIORITY_BACKGROUND` (`SP_BACKGROUND`) worker with cadence-adaptive debounce (`115–195 ms`), single-key gating, and active-tap / scroll preservation so keystrokes remain responsive and candidate taps are not dropped.
- **Input Modes, Mixed Languages & Offline Typing Aids**
  - T9 (single-digit `zh/ch/sh` abbrev, full+abbrev mixing, tail-prefix completion, scrollable left-rail syllable locking), 26-key Pinyin, optional Shuangpin (Xiaohe, Ziranma, Microsoft, ABC, Ziguang, Pinyin++; can be disabled in Settings), 14 fuzzy-pinyin pairs, uncapped single-character candidates, and `u`-mode Chaizi reverse lookup.
  - Chinese-English mixed candidates on T9 and 26-key, plus toggleable 26-key English word completion with Space auto-correction (tap Backspace once to revert), auto-capitalization, and double-space period.
  - Persistent offline per-key 2D touch-coordinate drift correction with strict T9 seam guards (toggleable and resettable in Settings).
  - Surrounding-text context modeling (40-char local tail mirror + editor context), PMI next-word prediction, deferred learning (commits immediately deleted are not learned), smart half-width `.` / `:` after ASCII digits or letters, dynamic local date/time/weekday candidates (`今天` / `日期` / `时间`), offline Emoji search (Chinese, Pinyin, or English) & inline emoji candidates, and one-tap Undo after slide-delete.
  - Built-in OpenCC Simplified/Traditional conversion (`S2T`, `S2TW`, `S2TWP`, `S2HK`, `T2S`) with automatic zero-copy mounting of Taiwan (`tw_extra.ndict`, built from `libchewing-data` + OpenCC) and Hong Kong (`hk_extra.ndict`) overlays whenever `S2TW`/`S2TWP` or `S2HK` is active.
- **On-Device Dictionary Compilation & Personal Learning**
  - Imports and compiles Rime `.dict.yaml` / `.zip`, Sogou `.scel`, `.dict`, and TSV dictionaries directly on device into `.ndict` files without external scripts.
  - Personal Dictionary manager with **Learned Words** and **Custom Phrases** tabs, source filtering, sorting (boost / frequency / recent), editing, per-entry weight reset, recency decay, and time-window cleanup (`1h` / `24h` / `7d`).
- **Single-Canvas Keyboard & Native Material 3 Interface**
  - Single-pass `KeyboardCanvasView` renderer, customizable top toolbar (including Hide Keyboard action and normalized icon sizing), 5×3 quick settings grid (aligned with borderless key mode), Gboard-style 2-row T9 long-press directional popup with swipe-down case toggle, flick-up gesture for secondary symbols, 26-key key pop-up preview, optional Top-1 candidate highlight/bold toggles, Android 11+ inline autofill suggestions (password manager & SMS OTP chips), expanded candidate panel, clipboard history with sensitive-item masking, and Emoji/Symbol/Emoticon picker.
  - 36 built-in themes + Material You dynamic wallpaper themes, custom font import, and live keyboard preview.
- **Optional On-Device Offline Voice Input (`sherpa-onnx`)**
  - Gboard-style inline top-bar dictation with hold-to-talk on Space or tap-to-toggle from the toolbar.
  - Two-pass local ASR: streaming Zipformer transducer for live partial text + optional SenseVoiceSmall refinement on release, with personal dictionary & custom phrase hotword boosting and automatic OpenCC Simplified/Traditional conversion matching the active keyboard mode.
  - **One-tap default dual-model setup** provides direct browser download links for Pass 1 (Zipformer INT8) and Pass 2 (SenseVoiceSmall INT8) plus batch offline import via Android SAF (`.zip`, `.tar.bz2`, `.tar.gz`, `.tar`, with no storage or network permissions).

## Privacy Boundary

Every APK built by CI or local scripts is checked by [`scripts/check_apk_privacy.sh`](scripts/check_apk_privacy.sh):

- **No network permissions**: `INTERNET` and `ACCESS_NETWORK_STATE` are not declared.
- **Strict permission & export allowlists**: only `VIBRATE`, `POST_NOTIFICATIONS`, and `RECORD_AUDIO` (local offline ASR only) permissions and 2 exported components (`MainActivity`, `NonaInputMethodService`) are permitted.
- **Cloud backup disabled**: `android:allowBackup="false"` is enforced on the compiled manifest.
- **Sensitive fields guarded**: Password, email, URI, and `IME_FLAG_NO_PERSONALIZED_LEARNING` editors bypass user-dictionary learning and surrounding-text context extraction; password fields also disable 26-key pop-up preview, voice input, and clipboard suggestions.

## Building from Source

### Prerequisites

- JDK 17
- Android SDK with Build-Tools `36.1.0`, NDK `28.0.13004108`
- Rust stable toolchain with Android targets (`aarch64-linux-android`, `armv7-linux-androideabi`, `x86_64-linux-android`) and `cargo-ndk`
- `zstd` (for extracting upstream linguistic data tarballs)

### Steps

```bash
git clone https://github.com/Rui-Fang/nona-ime.git
cd nona-ime

# 1. Fetch SHA-256-verified linguistic data & prebuilt v3 models (models-v3-r1),
#    compile matched NDICT002 assets (.ndict / .nlm / .nnlm / .ntab), run smoke check,
#    and build Rust JNI libraries
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/28.0.13004108"
bash scripts/build_v2_rust_and_assets.sh --abis arm64-v8a

# 2. Download and verify sherpa-onnx AAR (2.0.4)
mkdir -p app/libs
curl -fL -o app/libs/sherpa-onnx-static-link-onnxruntime-2.0.4.aar \
  https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.4/sherpa-onnx-static-link-onnxruntime-2.0.4.aar
echo "0a8a733aeec4da28f0a22375606ee1c7d8b9c7125babd707a9a0d4e3a3975087  app/libs/sherpa-onnx-static-link-onnxruntime-2.0.4.aar" | sha256sum -c -

# 3. Build APKs
./gradlew :app:assembleDebug :app:assembleRelease -PbuildABI=arm64-v8a

# 4. Run privacy & package gate
bash scripts/check_apk_privacy.sh app/build/outputs/apk/release/*arm64-v8a-release*.apk online.rayf.nonaime
```

### Offline Voice Models (Optional)

Voice models are excluded from the APK to keep the base package compact. To enable local voice input:

1. Open **Nona IME → Keyboard & Candidates → One-tap default dual-model setup** to open direct browser download links for Pass 1 (Streaming Zipformer INT8) and/or Pass 2 (SenseVoiceSmall INT8).
2. Return to the same dialog and tap **Import downloaded archive(s)** to select one or both `.tar.bz2` / `.zip` archives via the system file picker (or push extracted directories via `scripts/push_voice_models.ps1` / `scripts/push_voice_models_wsl.sh`).

## Automated Builds & Releases (GitHub Actions)

- **Continuous Integration & `nightly` Pre-release ([`.github/workflows/ci.yml`](.github/workflows/ci.yml))**: every push to `main` runs `cargo test --workspace`, `nona-cli smoke`, `:app:testDebugUnitTest`, and `:app:lintRelease`, builds signed `arm64-v8a` APKs, verifies `scripts/check_apk_privacy.sh` + `apksigner verify`, and updates the rolling `nightly` pre-release on [GitHub Releases](https://github.com/Rui-Fang/nona-ime/releases).
- **Tagged Releases ([`.github/workflows/release.yml`](.github/workflows/release.yml))**: pushing a `v*` tag builds signed `arm64-v8a` and `armeabi-v7a` APKs and publishes them with `SHA256SUMS.txt`.
- **Prebuilt Model Assets (`models-v3-r1`)**: `modern_kb_040.nlm` and `nona_char_15m_s2.nnlm` are hosted on the dedicated [`models-v3-r1`](https://github.com/Rui-Fang/nona-ime/releases/tag/models-v3-r1) asset release and pinned by SHA-256 in [`scripts/fetch_v2_data.sh`](scripts/fetch_v2_data.sh).
- **Release Signing Certificate SHA-256**: `30:C3:5B:A1:6D:2D:63:51:31:5B:49:15:24:BE:1A:BA:9C:4D:C9:CA:59:EF:D0:41:42:2B:53:12:A4:38:27:8C`.

## Testing & Benchmarks

- **Rust workspace tests**: `(cd rust && cargo test --workspace)`
- **JVM unit tests & Release lint**: `./gradlew :app:testDebugUnitTest :app:lintRelease -PbuildABI=arm64-v8a`
- **Rust T9 smoke & offline v3 benchmark (`benchmark/datasets/zh_ime_bench_v3.jsonl`)**:
  ```bash
  (cd rust && cargo run --release -p nona-cli -- smoke ../app/src/main/assets/nona)
  (cd rust && cargo run --release -p nona-cli -- eval-v3 ../app/src/main/assets/nona ../benchmark/datasets/zh_ime_bench_v3.jsonl --split test --mode t9 --neural --neural-gate contextual --neural-min-chars 3 --neural-topk 16 --neural-beta 700 --neural-beam 0)
  ```

### Frozen T9 Offline Benchmark (`zh_ime_bench_v3` `test` split, `N = 1,236`, desktop x86_64)

| Release / Stack | `base.nnlm` Size | Sent@1 | Recall@5 | PrefixHit@3 | Type P50 / P95 | NN P50 / P95 | Backspace Mismatches |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `v0.5.2` (`libime` LM + `MiniMind3`, `legacy k=8`) | 37.0 MB | 49.76% | 64.56% | 78.41% | 0.18 / 1.42 ms | 13.61 / 27.43 ms | 0 |
| `v0.6.1` (`modern_kb_040.nlm` + matched `NDICT002` + `nona_char_15m_s2.nnlm`, `B=0`) | 10.5 MB | **58.01%** | **70.87%** | **82.70%** | **0.18 / 1.17 ms** | **5.25 / 13.84 ms** | **0** |

## Upstream Attribution & License

Nona IME is licensed under **GPL-3.0-or-later** (see [`LICENSE`](LICENSE)).

- Android IME shell, themes, and Gradle conventions derived from [fcitx5-android](https://github.com/fcitx5-android/fcitx5-android) (`0.1.3`, **LGPL-2.1-or-later**).
- Base linguistic dictionaries & language model compiled from upstream [libime](https://github.com/fcitx/libime) data releases (**LGPL-2.1-or-later**), [rime-ice](https://github.com/iDvel/rime-ice) (**GPL-3.0-or-later**), [rime-wanxiang-data](https://github.com/amzxyz/rime-wanxiang-data) (**CC-BY-4.0**), [libchewing-data](https://github.com/chewing/libchewing-data) (**LGPL-2.1-or-later**), and [OpenCC](https://github.com/BYVoid/OpenCC) (`1.4.2`, **Apache-2.0**).
- Offline speech recognition runtime powered by [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) (`2.0.4`, **Apache-2.0**).

See [`NOTICE.md`](NOTICE.md) and the in-app **About → Open Source Licenses** screen for full third-party component details.
