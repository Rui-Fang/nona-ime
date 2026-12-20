#!/usr/bin/env bash
set -euo pipefail

# Push minimal INT8 two-pass ASR models (Pass 1 streaming Zipformer + Pass 2 SenseVoiceSmall)
# to an ADB-connected Android device or emulator.
ADB="${ADB:-/root/android-sdk/platform-tools/adb}"
SERIAL="${1:-}"
PKG="${2:-online.rayf.nonaime.debug}"
CACHE="/root/external/sherpa-onnx"

P1_DIR="$CACHE/pass1/sherpa-onnx-x-asr-480ms-streaming-zipformer-transducer-zh-en-punct-int8-2026-06-05"
P2_DIR="$CACHE/pass2_std/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17"
TARGET_BASE="/sdcard/Android/data/$PKG/files/asr"

ADB_ARGS=()
if [ -n "$SERIAL" ]; then
  ADB_ARGS=(-s "$SERIAL")
fi

if [ ! -f "$P1_DIR/encoder.int8.onnx" ] || [ ! -f "$P2_DIR/model.int8.onnx" ]; then
  echo "ERROR: Models not found under $CACHE. Please extract pass1 and pass2_std first." >&2
  exit 1
fi

echo "=== Pushing Two-Pass Offline ASR models to $TARGET_BASE ==="
"$ADB" "${ADB_ARGS[@]}" shell "mkdir -p '$TARGET_BASE/streaming' '$TARGET_BASE/refine'"

"$ADB" "${ADB_ARGS[@]}" push \
  "$P1_DIR/encoder.int8.onnx" \
  "$P1_DIR/decoder.onnx" \
  "$P1_DIR/joiner.int8.onnx" \
  "$P1_DIR/tokens.txt" \
  "$P1_DIR/bpe.model" \
  "$TARGET_BASE/streaming/"

"$ADB" "${ADB_ARGS[@]}" push \
  "$P2_DIR/model.int8.onnx" \
  "$P2_DIR/tokens.txt" \
  "$TARGET_BASE/refine/"

"$ADB" "${ADB_ARGS[@]}" shell "ls -lh '$TARGET_BASE/streaming' '$TARGET_BASE/refine'"
