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

echo "=== Privacy & Package Gate: $APK ==="
PERMS="$("$AAPT2" dump permissions "$APK")"
echo "$PERMS"

PKG="$(echo "$PERMS" | awk '/^package:/ {print $2}')"
if [[ "$PKG" != "${EXPECTED_PKG_PREFIX}"* ]]; then
  echo "FAIL: package '$PKG' does not start with '$EXPECTED_PKG_PREFIX'" >&2
  exit 1
fi

# Strict allowlist for uses-permission entries:
# - VIBRATE, POST_NOTIFICATIONS, RECORD_AUDIO (offline ASR only)
# - app-owned DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION / PLUGIN permission
ALLOWED_PERMS=(
  "android.permission.VIBRATE"
  "android.permission.POST_NOTIFICATIONS"
  "android.permission.RECORD_AUDIO"
  "${PKG}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
  "${PKG}.permission.PLUGIN"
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
    echo "FAIL: non-allowlisted uses-permission present: $perm" >&2
    FAILED=1
  fi
done < <(echo "$PERMS" | sed -n "s/^uses-permission: name='\([^']*\)'.*/\1/p")

MANIFEST_TREE="$("$AAPT2" dump xmltree "$APK" --file AndroidManifest.xml)"
if ! echo "$MANIFEST_TREE" | grep -q "allowBackup(.*)=false"; then
  echo "FAIL: android:allowBackup is not false in compiled AndroidManifest.xml" >&2
  FAILED=1
fi

# Enforce non-debuggable on Release APKs
if [[ "$(basename "$APK")" == *release*.apk ]]; then
  if echo "$MANIFEST_TREE" | grep -q "debuggable(.*)=true"; then
    echo "FAIL: Release APK must not have android:debuggable=true" >&2
    FAILED=1
  fi
fi

if [ "$FAILED" -ne 0 ]; then
  exit 1
fi

echo "PASS: package=$PKG, allowlisted permissions only, allowBackup=false"
