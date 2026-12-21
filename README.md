# Nona IME

[![Build & Privacy Gate](https://github.com/Rui-Fang/nona-ime/actions/workflows/ci.yml/badge.svg)](https://github.com/Rui-Fang/nona-ime/actions/workflows/ci.yml)

[中文文档](README_zh.md)

**Nona IME** (`online.rayf.nonaime`) is an offline Android Chinese input method built around a pure-Rust zero-copy `mmap` decoding engine, native 9-key (T9) / 26-key / Shuangpin Pinyin typing, optional on-device voice recognition, and strict zero-network privacy.

The Android shell and settings architecture originate from [fcitx5-android](https://github.com/fcitx5-android/fcitx5-android) (`0.1.3`), while the C++ `fcitx5` / `libime` backend has been replaced by the standalone Rust workspace under [`rust/`](rust/) (`nona-pinyin`, `nona-dict`, `nona-lm`, `nona-text`, `nona-user`, `nona-engine`, `nona-jni`, `nona-cli`). All layouts share the same zero-copy binary dictionary (`.ndict`), quantized Kneser-Ney language model (`.nlm`), OpenCC/English/Chaizi lookup tables (`.ntab`), and append-only local user-learning WAL.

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

- **Pure-Rust Zero-Copy `mmap` Engine (`rust/`)**
  - Direct `mmap` loading (~0.1–0.2 ms startup, ~3.2 MB anonymous RSS) combining `libime`'s full 3-gram Kneser-Ney language model (`base.nlm`, 420k unigrams / 4.79M bigrams / 2.19M trigrams) with quantile-calibrated `rime-ice` (雾凇拼音) lexicons (`base.ndict`, ~933k entries), O(1) popcount T9 digit-trie stepping, syllable CSR trie for 26-key/Shuangpin/fuzzy/abbreviation matching, and exact incremental forward/backspace consistency.
  - Supports T9 (with single-digit `zh/ch/sh` abbrev, full+abbrev mixing, tail-prefix completion, and scrollable left-rail syllable locking), 26-key Pinyin, optional Shuangpin (Xiaohe, Ziranma, Microsoft, ABC, Ziguang, Pinyin++; can be disabled in Settings to keep layout switching between T9 and 26-key), 14 fuzzy-pinyin pairs, uncapped single-character candidates, `u`-mode Chaizi reverse lookup, and English prefix + typo correction.
  - Built-in OpenCC Simplified/Traditional conversion (`S2T`, `S2TW`, `S2TWP`, `S2HK`, `T2S`) with independent quick toggle between Simplified and Traditional, configurable variant selection in Settings, and automatic zero-copy mounting of Taiwan (`tw_extra.ndict`, built from `libchewing-data` + OpenCC) and Hong Kong (`hk_extra.ndict`) regional dictionaries whenever `S2TW`/`S2TWP` or `S2HK` is active.
  - Lightweight non-preemptive T9 Chinese-English mixed candidates (~1,600 common English words and acronyms placed after top Chinese candidates) and in-memory surrounding-text context prediction (automatically disabled in password, email, URI, and `IME_FLAG_NO_PERSONALIZED_LEARNING` editors).
- **On-Device Dictionary Compilation & Personal Learning**
  - Imports and compiles Rime `.dict.yaml` / `.zip`, Sogou `.scel`, `.dict`, and TSV dictionaries directly on device into `.ndict` files without external scripts.
  - Personal Dictionary manager with **Learned Words** and **Custom Phrases** tabs, source filtering (personal vs. frequency-boosted), sorting (boost / frequency / recent), editing, per-entry weight reset, and time-window cleanup (`1h` / `24h` / `7d`).
- **Single-Canvas Keyboard & Native Material 3 Interface**
  - Single-pass `KeyboardCanvasView` renderer with low touch latency, customizable top toolbar, 5×3 quick settings grid, Gboard-style 2-row T9 long-press directional popup with swipe-down case toggle, customizable T9 & number side-panel symbols, expanded candidate panel (left syllable rail + adaptive grid + right action column), clipboard history with sensitive-item masking, and Emoji/Symbol/Emoticon picker.
  - 36 built-in themes + Material You dynamic wallpaper themes, custom font import, and live keyboard preview.
- **Optional On-Device Offline Voice Input (`sherpa-onnx`)**
  - Gboard-style inline top-bar dictation with hold-to-talk on Space or tap-to-toggle from the toolbar.
  - Two-pass local ASR: streaming Zipformer transducer for live partial text + optional SenseVoiceSmall refinement on release, with personal dictionary & custom phrase hotword boosting and automatic OpenCC Simplified/Traditional conversion matching the active keyboard mode.
  - Voice models are imported offline via Android SAF archive picker (`.zip`, `.tar.bz2`, `.tar.gz`, `.tar`, with no storage or network permissions).

## Privacy Boundary

Every APK built by CI or local scripts is checked by [`scripts/check_apk_privacy.sh`](scripts/check_apk_privacy.sh):

- **No network permissions**: `INTERNET` and `ACCESS_NETWORK_STATE` are not declared.
- **Strict permission & export allowlists**: only `VIBRATE`, `POST_NOTIFICATIONS`, and `RECORD_AUDIO` (local offline ASR only) permissions and 2 exported components (`MainActivity`, `NonaInputMethodService`) are permitted.
- **Cloud backup disabled**: `android:allowBackup="false"` is enforced on the compiled manifest.
- **Sensitive fields guarded**: Password, email, URI, and `IME_FLAG_NO_PERSONALIZED_LEARNING` editors bypass user-dictionary learning and surrounding-text context extraction; password fields also disable voice input and clipboard suggestions.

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

# 1. Build Rust JNI libraries and compile zero-copy mmap assets (.ndict / .nlm / .ntab)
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

1. Download compatible `sherpa-onnx` INT8 streaming (Zipformer zh-en) and/or refine (SenseVoiceSmall) archives.
2. Open **Nona IME → Keyboard & Candidates → Import offline voice model archive** (`.zip` / `.tar.bz2` / `.tar.gz`, or **Quick Deploy Default Voice Models**) and import via the system file picker, or push extracted directories using `scripts/push_voice_models.ps1` / `scripts/push_voice_models_wsl.sh`.

## Automated Builds & Releases (GitHub Actions)

- **Continuous Integration & `nightly` Pre-release ([`.github/workflows/ci.yml`](.github/workflows/ci.yml))**: every push to `main` runs `cargo test --workspace` and `:app:testDebugUnitTest`, builds signed `arm64-v8a` APKs, verifies `scripts/check_apk_privacy.sh` + `apksigner verify`, and updates the rolling `nightly` pre-release on [GitHub Releases](https://github.com/Rui-Fang/nona-ime/releases).
- **Tagged Releases ([`.github/workflows/release.yml`](.github/workflows/release.yml))**: pushing a `v*` tag builds signed `arm64-v8a` and `armeabi-v7a` APKs and publishes them with `SHA256SUMS.txt`.
- **Release Signing Certificate SHA-256**: `30:C3:5B:A1:6D:2D:63:51:31:5B:49:15:24:BE:1A:BA:9C:4D:C9:CA:59:EF:D0:41:42:2B:53:12:A4:38:27:8C`.

## Testing & Benchmarks

- **Rust workspace tests**: `(cd rust && cargo test --workspace)`
- **JVM unit tests**: `./gradlew :app:testDebugUnitTest -PbuildABI=arm64-v8a`
- **Rust T9 smoke & benchmark CLI**:
  ```bash
  (cd rust && cargo run --release -p nona-cli -- smoke ../app/src/main/assets/nona)
  (cd rust && cargo run --release -p nona-cli -- bench ../app/src/main/assets/nona /path/to/zh_t9_bench_v1.tsv)
  ```

## Upstream Attribution & License

Nona IME is licensed under **GPL-3.0-or-later** (see [`LICENSE`](LICENSE)).

- Android IME shell, themes, and Gradle conventions derived from [fcitx5-android](https://github.com/fcitx5-android/fcitx5-android) (`0.1.3`, **LGPL-2.1-or-later**).
- Base linguistic dictionaries & language model compiled from upstream [libime](https://github.com/fcitx/libime) data releases (**LGPL-2.1-or-later**), [rime-ice](https://github.com/iDvel/rime-ice) (**GPL-3.0-or-later**), [libchewing-data](https://github.com/chewing/libchewing-data) (**LGPL-2.1-or-later**), and [OpenCC](https://github.com/BYVoid/OpenCC) (`1.4.2`, **Apache-2.0**).
- Offline speech recognition runtime powered by [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) (`2.0.4`, **Apache-2.0**).

See [`NOTICE.md`](NOTICE.md) and the in-app **About → Open Source Licenses** screen for full third-party component details.
