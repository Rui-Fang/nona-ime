#!/usr/bin/env bash
set -euo pipefail

if [ "$#" -lt 1 ]; then
  echo "Usage: $0 <apk-path> [expected-package-prefix]" >&2
  exit 2
fi

APK="$1"
EXPECTED_PKG_PREFIX="${2:-online.rayf.nonaime}"
SDK_ROOT="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/root/android-sdk}}"
AAPT2="${AAPT2:-$SDK_ROOT/build-tools/36.1.0/aapt2}"
ZIPALIGN="${ZIPALIGN:-$SDK_ROOT/build-tools/36.1.0/zipalign}"

if [ ! -f "$APK" ]; then
  echo "ERROR: APK not found: $APK" >&2
  exit 1
fi

if [ ! -x "$AAPT2" ]; then
  AAPT2="$(find "$SDK_ROOT/build-tools" -maxdepth 2 -name aapt2 -type f -executable 2>/dev/null | sort -V | tail -n 1 || true)"
fi
if [ -z "$AAPT2" ] || [ ! -x "$AAPT2" ]; then
  AAPT2="$(command -v aapt2 || true)"
fi
if [ -z "$AAPT2" ]; then
  echo "ERROR: aapt2 not found" >&2
  exit 1
fi

if [ ! -x "$ZIPALIGN" ]; then
  ZIPALIGN="$(find "$SDK_ROOT/build-tools" -maxdepth 2 -name zipalign -type f -executable 2>/dev/null | sort -V | tail -n 1 || true)"
fi
if [ -z "$ZIPALIGN" ] || [ ! -x "$ZIPALIGN" ]; then
  ZIPALIGN="$(command -v zipalign || true)"
fi

echo "=== Privacy, Manifest & Packaging Gate: $APK ==="
PERMS="$("$AAPT2" dump permissions "$APK")"
echo "$PERMS"

PKG="$(echo "$PERMS" | awk '/^package:/ {print $2}')"
if [[ "$PKG" != "${EXPECTED_PKG_PREFIX}"* ]]; then
  echo "FAIL: package '$PKG' does not start with '$EXPECTED_PKG_PREFIX'" >&2
  exit 1
fi

# Strict allowlist: strictly zero network permissions, zero removed legacy permissions
ALLOWED_PERMS=(
  "android.permission.VIBRATE"
  "android.permission.POST_NOTIFICATIONS"
  "android.permission.RECORD_AUDIO"
)

FAILED=0
while IFS= read -r perm; do
  [ -z "$perm" ] && continue
  allowed=0
  for ok in "${ALLOWED_PERMS[@]}"; do
    if [ "$perm" = "$ok" ]; then
      allowed=1
      break
    fi
  done
  if [ "$allowed" -ne 1 ]; then
    echo "FAIL: non-allowlisted permission present: $perm" >&2
    FAILED=1
  fi
done < <(echo "$PERMS" | sed -nE "s/^uses-permission(-sdk-23)?: name='([^']+)'.*/\2/p")

MANIFEST_TREE="$("$AAPT2" dump xmltree "$APK" --file AndroidManifest.xml)"

if ! echo "$MANIFEST_TREE" | grep -q "allowBackup(.*)=false"; then
  echo "FAIL: android:allowBackup is not false in compiled AndroidManifest.xml" >&2
  FAILED=1
fi

# Verify exported=true component allowlist (only MainActivity and NonaInputMethodService)
EXPORTED_COMPS="$(echo "$MANIFEST_TREE" | awk '
  /E: (activity|service|receiver|provider) / { comp=""; is_exp=0 }
  /A: android:name\(/ {
    if (match($0, /"[^"]+"/)) {
      comp = substr($0, RSTART+1, RLENGTH-2)
    }
  }
  /A: android:exported\([^)]*\)=true/ { is_exp=1 }
  is_exp == 1 && comp != "" { print comp; is_exp=0 }
')"
ALLOWED_EXPORTED=(
  "online.rayf.nonaime.ui.main.MainActivity"
  "online.rayf.nonaime.input.NonaInputMethodService"
)
while IFS= read -r comp; do
  [ -z "$comp" ] && continue
  ok_comp=0
  for allow in "${ALLOWED_EXPORTED[@]}"; do
    if [ "$comp" = "$allow" ]; then
      ok_comp=1
      break
    fi
  done
  if [ "$ok_comp" -ne 1 ]; then
    echo "FAIL: unexpected exported=true component in manifest: $comp" >&2
    FAILED=1
  fi
done <<< "$EXPORTED_COMPS"

# Enforce non-debuggable on Release APKs
if [[ "$(basename "$APK")" == *release*.apk ]]; then
  if echo "$MANIFEST_TREE" | grep -q "debuggable(.*)=true"; then
    echo "FAIL: Release APK must not have android:debuggable=true" >&2
    FAILED=1
  fi
fi

# Verify all zero-copy mmap assets under assets/nona/ are Stored (uncompressed)
if command -v unzip >/dev/null 2>&1; then
  NONA_ASSETS="$(unzip -v "$APK" 'assets/nona/*' 2>/dev/null | awk '$8 ~ /^assets\/nona\// {print $2, $8}')"
  if [ -z "$NONA_ASSETS" ]; then
    echo "FAIL: no assets/nona/* files found in APK" >&2
    FAILED=1
  else
    while IFS= read -r line; do
      [ -z "$line" ] && continue
      method="$(echo "$line" | awk '{print $1}')"
      path="$(echo "$line" | awk '{print $2}')"
      if [ "$method" != "Stored" ]; then
        echo "FAIL: mmap asset must be Stored (uncompressed), found $method: $path" >&2
        FAILED=1
      fi
    done <<< "$NONA_ASSETS"
  fi
fi

# Verify 16KB page alignment via zipalign -c -P 16 4 (required for Android 15+ 16KB devices)
if [ -n "$ZIPALIGN" ] && [ -x "$ZIPALIGN" ]; then
  if ! "$ZIPALIGN" -c -P 16 4 "$APK" >/dev/null 2>&1; then
    echo "FAIL: APK failed 16KB zipalign check (zipalign -c -P 16 4)" >&2
    FAILED=1
  fi
fi

# Verify 64-bit libnona_engine.so ELF LOAD segments are 16KB aligned (p_align >= 0x4000)
if command -v readelf >/dev/null 2>&1 && command -v unzip >/dev/null 2>&1; then
  TMPDIR_GATE="$(mktemp -d)"
  trap 'rm -rf "$TMPDIR_GATE"' EXIT
  for abi in arm64-v8a x86_64; do
    so_entry="lib/${abi}/libnona_engine.so"
    if unzip -l "$APK" "$so_entry" >/dev/null 2>&1; then
      unzip -q -o "$APK" "$so_entry" -d "$TMPDIR_GATE"
      bad_align=""
      while IFS= read -r align_tok; do
        [ -z "$align_tok" ] && continue
        if (( align_tok < 16384 )); then
          bad_align="${bad_align:+$bad_align }$align_tok"
        fi
      done < <(readelf -lW "$TMPDIR_GATE/$so_entry" | awk '$1=="LOAD" {print $NF}')
      if [ -n "$bad_align" ]; then
        echo "FAIL: $so_entry has LOAD segment alignment < 16KB: $bad_align" >&2
        FAILED=1
      fi
    fi
  done
fi

if [ "$FAILED" -ne 0 ]; then
  exit 1
fi

echo "PASS: package=$PKG, allowlisted permissions & exports only, allowBackup=false, mmap Stored, 16KB aligned"
