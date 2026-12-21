#!/usr/bin/env bash
set -euo pipefail

# Push minimal INT8 two-pass ASR models (Pass 1 streaming Zipformer + Pass 2 SenseVoiceSmall)
# to an ADB-connected Android device or emulator.
# Note: On Android 15+ release builds, prefer in-app archive import (.zip / .tar.bz2) to avoid FUSE restrictions.
SDK_ROOT="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/root/android-sdk}}"
ADB="${ADB:-$(command -v adb || echo "$SDK_ROOT/platform-tools/adb")}"
SERIAL="${1:-}"
PKG="${2:-online.rayf.nonaime.debug}"
MODEL_ROOT="${MODEL_ROOT:-${3:-/root/external/sherpa-onnx}}"

if [ -d "$MODEL_ROOT/streaming" ] && [ -d "$MODEL_ROOT/refine" ]; then
  P1_DIR="$MODEL_ROOT/streaming"
  P2_DIR="$MODEL_ROOT/refine"
else
  P1_DIR="$MODEL_ROOT/pass1/sherpa-onnx-x-asr-480ms-streaming-zipformer-transducer-zh-en-punct-int8-2026-06-05"
  P2_DIR="$MODEL_ROOT/pass2_std/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17"
fi

if [ ! -x "$ADB" ]; then
  echo "ERROR: adb not found (set ADB or ANDROID_HOME)" >&2
  exit 1
fi

ADB_ARGS=()
if [ -n "$SERIAL" ]; then
  ADB_ARGS=(-s "$SERIAL")
fi

if [ ! -f "$P1_DIR/encoder.int8.onnx" ] || [ ! -f "$P2_DIR/model.int8.onnx" ]; then
  echo "ERROR: Models not found under $MODEL_ROOT (expected streaming/ + refine/ or extracted pass1/pass2_std)." >&2
  exit 1
fi

TARGET_BASE="/sdcard/Android/data/$PKG/files/asr"
echo "=== Pushing Two-Pass Offline ASR models to $TARGET_BASE ==="
"$ADB" "${ADB_ARGS[@]}" shell "mkdir -p '$TARGET_BASE/streaming' '$TARGET_BASE/refine'"

P1_FILES=(
  "$P1_DIR/encoder.int8.onnx"
  "$P1_DIR/decoder.onnx"
  "$P1_DIR/joiner.int8.onnx"
  "$P1_DIR/tokens.txt"
)
if [ -f "$P1_DIR/bpe.model" ]; then
  P1_FILES+=("$P1_DIR/bpe.model")
fi
"$ADB" "${ADB_ARGS[@]}" push "${P1_FILES[@]}" "$TARGET_BASE/streaming/"

"$ADB" "${ADB_ARGS[@]}" push \
  "$P2_DIR/model.int8.onnx" \
  "$P2_DIR/tokens.txt" \
  "$TARGET_BASE/refine/"

"$ADB" "${ADB_ARGS[@]}" shell "ls -lh '$TARGET_BASE/streaming' '$TARGET_BASE/refine'"
