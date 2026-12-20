# Nona IME

[![Build & Privacy Gate](https://github.com/Rui-Fang/nona-ime/actions/workflows/ci.yml/badge.svg)](https://github.com/Rui-Fang/nona-ime/actions/workflows/ci.yml)

[中文文档](README_zh.md)

**Nona IME** (`online.rayf.nonaime`) is an offline Android Chinese input method focused on native 9-key (T9) Pinyin typing, local on-device voice recognition, and strict zero-network privacy.

It is an independent derivative project built on [fcitx5-android](https://github.com/fcitx5-android/fcitx5-android) (`0.1.3`), [libime](https://github.com/fcitx/libime), [fcitx5-chinese-addons](https://github.com/fcitx/fcitx5-chinese-addons), and [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx). Unlike Rime-plugin-based T9 setups, Nona IME implements Chinese T9 decoding directly inside C++ `libime` so 9-key and 26-key modes share the same Pinyin dictionary, KenLM language model, and local user-learning store.

## Key Features

- **Native C++ T9 Decoding (`libime`)**
  - Direct digit-to-syllable graph construction with deduplication, Trie state merging/budgeting, and exact backspace/cache consistency.
  - Left-column scrollable syllable locking with frontier-aligned expanded candidate tabs and stroke filtering.
  - Right-column dynamic key: `,` / `.` (short/long press, auto-mapped to `，` / `。` in Chinese mode) when unlocked, switching to plain unhighlighted "Unlock" when syllables are locked; left-swipe on Backspace resets composing.
  - Lightweight non-preemptive T9 Chinese-English mixed input (~1,600 common English words and acronyms placed after top-4 Chinese candidates).
  - Transient in-memory KenLM cursor-prefix context biasing (skipped automatically in password, sensitive, email, and URL fields).
- **Optional On-Device Offline Voice Input (`sherpa-onnx`)**
  - Two-pass local ASR pipeline: streaming Zipformer transducer for live partial results + optional SenseVoiceSmall refinement on finish.
  - Personal dictionary & custom phrase hotword boosting (`modified_beam_search` with automatic fallback to `greedy_search`).
  - Fully offline model installation via Android SAF `.zip` picker inside Settings (or `adb push`).
- **Modern Material 3 Interface, Personal Dictionary & Themes**
  - Material 3 dynamic-color segmented settings, customizable top toolbar (pinned Simplified/Traditional switch, voice, clipboard, common phrases), 5×3 quick settings grid, long-press T9 `abc2ABC` popup picker, customizable T9 & number side-panel symbols, paired bracket cursor centering, and adjustable candidate font size.
  - Built-in Personal Dictionary manager with Learned Words and Custom Phrases tabs, showing learned words and boosted system words with frequency, KenLM weight-delta stats, one-tap reset, and recent time-window cleanup (1h / 24h / 7d).
  - 36 built-in themes + Material You dynamic wallpaper themes, with enlarged live keyboard preview and direct Light/Dark slot switching.
- **Dictionary & Calibration Tooling**
  - Supports importing `.dict` / `.scel` dictionaries and calibrating community Rime `.dict.yaml` lexicons (`scripts/rime_to_libime_dict.py`).

## Privacy Boundary

Every APK built by CI or local build scripts is checked by [`scripts/check_apk_privacy.sh`](scripts/check_apk_privacy.sh):

- **No network permissions**: `INTERNET` and `ACCESS_NETWORK_STATE` are not declared.
- **Strict permission allowlist**: only `VIBRATE`, `POST_NOTIFICATIONS`, optional `RECORD_AUDIO` (for local offline ASR only), and app-owned signature permissions are permitted.
- **Cloud backup disabled**: `android:allowBackup="false"` is enforced on the compiled manifest.
- **Sensitive fields guarded**: Password, email, URI, and `IME_FLAG_NO_PERSONALIZED_LEARNING` editors bypass user-dictionary learning, clipboard capture, and surrounding-text context extraction.

## Building from Source

### Prerequisites

- JDK 17
- Android SDK with Build-Tools `36.1.0`, NDK `28.0.13004108`, CMake `3.31.6`
- `extra-cmake-modules` and `gettext` (Linux: `sudo apt install extra-cmake-modules gettext`)

### Steps

```bash
git clone --recursive https://github.com/Rui-Fang/nona-ime.git nona-ime
cd nona-ime

# Download and verify sherpa-onnx AAR (2.0.4)
mkdir -p app/libs
curl -fL -o app/libs/sherpa-onnx-static-link-onnxruntime-2.0.4.aar \
  https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.4/sherpa-onnx-static-link-onnxruntime-2.0.4.aar
echo "0a8a733aeec4da28f0a22375606ee1c7d8b9c7125babd707a9a0d4e3a3975087  app/libs/sherpa-onnx-static-link-onnxruntime-2.0.4.aar" | sha256sum -c -

# Build arm64-v8a Debug or Release APK
./gradlew :app:assembleDebug -PbuildABI=arm64-v8a
./gradlew :app:assembleRelease -PbuildABI=arm64-v8a

# Run privacy & package gate
bash scripts/check_apk_privacy.sh app/build/outputs/apk/debug/*arm64-v8a-debug.apk online.rayf.nonaime
```

### Offline Voice Models (Optional)

Voice models are intentionally excluded from the APK to keep the base package compact and offline-clean. To enable local voice input:

1. Download compatible `sherpa-onnx` INT8 streaming (Zipformer zh-en) and/or refine (SenseVoiceSmall) archives on your computer or device.
2. Open **Nona IME → Keyboard & Candidates → Import offline voice model (.zip)** and select the archive via the system file picker (no storage permission required), or push extracted directories with `scripts/push_voice_models.ps1` / `scripts/push_voice_models_wsl.sh`.

## Automated Builds & Releases (GitHub Actions)

- **Tagged Releases ([`.github/workflows/release.yml`](.github/workflows/release.yml))**: pushing a `v*` tag (e.g. `v0.1.0`) runs all tests and privacy/signature checks, builds signed `arm64-v8a` and `armeabi-v7a` APKs, and publishes them to [GitHub Releases](https://github.com/Rui-Fang/nona-ime/releases) with `SHA256SUMS.txt`.
- **Continuous Integration & Nightly Pre-release ([`.github/workflows/ci.yml`](.github/workflows/ci.yml))**: every push to `main` runs Python & JVM unit tests, builds signed `arm64-v8a` APKs, enforces `scripts/check_apk_privacy.sh` + `apksigner verify`, uploads workflow artifacts, and updates the rolling `nightly` pre-release on GitHub Releases for direct download.
- **Release Signing Certificate SHA-256**: `30:C3:5B:A1:6D:2D:63:51:31:5B:49:15:24:BE:1A:BA:9C:4D:C9:CA:59:EF:D0:41:42:2B:53:12:A4:38:27:8C` (configured via repository secrets `SIGN_KEY_BASE64`, `SIGN_KEY_PWD`, `SIGN_KEY_ALIAS`).

## Testing & Benchmarks

- **JVM unit tests**: `./gradlew :app:testDebugUnitTest`
- **Dictionary converter tests**: `python3 -m unittest scripts/test_rime_to_libime_dict.py`
- **Native C++ T9 tests & benchmark**: see [`native-bench/`](native-bench/) and [`benchmark/README.md`](benchmark/README.md).

## Upstream Attribution & License

Nona IME is licensed under **LGPL-2.1-or-later** (see [`LICENSE`](LICENSE)).

This project is an independent derivative work built upon:
- [fcitx5-android](https://github.com/fcitx5-android/fcitx5-android) (`0.1.3`), [fcitx5](https://github.com/fcitx/fcitx5), [fcitx5-lua](https://github.com/fcitx/fcitx5-lua), [libime](https://github.com/fcitx/libime), and [fcitx5-chinese-addons](https://github.com/fcitx/fcitx5-chinese-addons) — licensed under **LGPL-2.1-or-later**.
- [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) (`2.0.4`) — licensed under **Apache-2.0**.

See [`NOTICE.md`](NOTICE.md) and the in-app **About → Open Source Licenses** screen for full third-party component details.
