#!/usr/bin/env bash
# Build Nona IME v2 Rust JNI libraries (libnona_engine.so) and zero-copy mmap assets (.ndict/.nlm/.ntab).
# Usage:
#   scripts/build_v2_rust_and_assets.sh [--abis "arm64-v8a,armeabi-v7a,x86_64"] [--raw-dir /path/to/raw] [--skip-assets] [--skip-so]
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ABIS="${BUILD_ABI:-arm64-v8a,armeabi-v7a,x86_64}"
RAW_DIR="${NONA_RAW_DIR:-/tmp/nona_v2_raw}"
SKIP_ASSETS=0
SKIP_SO=0

while [[ $# -gt 0 ]]; do
  case "$1" in
    --abis) ABIS="$2"; shift 2 ;;
    --raw-dir) RAW_DIR="$2"; shift 2 ;;
    --skip-assets) SKIP_ASSETS=1; shift ;;
    --skip-so) SKIP_SO=1; shift ;;
    *) echo "Unknown arg: $1" >&2; exit 2 ;;
  esac
done

ASSETS_OUT="$ROOT/app/src/main/assets/nona"
JNILIBS_OUT="$ROOT/app/src/main/jniLibs"

if [[ "$SKIP_ASSETS" -eq 0 ]]; then
  if [[ ! -f "$RAW_DIR/extracted/dict_sc.txt" || ! -f "$RAW_DIR/rime-ice/cn_dicts/base.dict.yaml" || ! -f "$RAW_DIR/chewing-data/dict/chewing/tsi.csv" || ( ! -f "$RAW_DIR/wanxiang/dicts/jichu.dict.yaml" && ! -f "$RAW_DIR/wanxiang/dicts_unzipped/dicts/jichu.dict.yaml" ) || ! -f "$RAW_DIR/nona_v3/modern_kb_040.nlm" || ! -f "$RAW_DIR/nona_v3/nona_char_15m_s2.nnlm" ]]; then
    NONA_SKIP_ARPA=1 bash "$ROOT/scripts/fetch_v2_data.sh" "$RAW_DIR"
  fi
  mkdir -p "$ASSETS_OUT"
  (cd "$ROOT/rust" && cargo run --release -p nona-cli -- build-assets "$RAW_DIR" "$ROOT/data" "$ASSETS_OUT" \
    --prebuilt-lm "$RAW_DIR/nona_v3/modern_kb_040.nlm")
  cp -f "$RAW_DIR/nona_v3/nona_char_15m_s2.nnlm" "$ASSETS_OUT/base.nnlm"
  (cd "$ROOT/rust" && cargo run --release -p nona-cli -- smoke "$ASSETS_OUT")
  ls -lh "$ASSETS_OUT"
fi

if [[ "$SKIP_SO" -eq 0 ]]; then
  mkdir -p "$JNILIBS_OUT"
  ABI_FLAGS=()
  IFS=',' read -ra ABI_ARR <<< "$ABIS"
  for abi in "${ABI_ARR[@]}"; do
    abi="$(echo "$abi" | xargs)"
    [[ -n "$abi" ]] && ABI_FLAGS+=("-t" "$abi")
  done
  (cd "$ROOT/rust" && cargo ndk "${ABI_FLAGS[@]}" --platform 23 -o "$JNILIBS_OUT" build --release -p nona-jni)
  ls -lh "$JNILIBS_OUT"/*/libnona_engine.so
fi
