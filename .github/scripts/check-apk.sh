#!/usr/bin/env bash
# Verifies an R8-shrunk Jetpack Compose release APK has required entries,
# manifest metadata, and critical Spool runtime class definitions.
set -euo pipefail

apk=$1
if [ ! -s "$apk" ]; then
  echo "APK not found or empty: $apk" >&2
  exit 1
fi

zip_entries=$(mktemp)
badging=$(mktemp)
dex_out=$(mktemp)
dex_defs=$(mktemp)
trap 'rm -f "$zip_entries" "$badging" "$dex_out" "$dex_defs"' EXIT

unzip -Z1 "$apk" >"$zip_entries"
for entry in AndroidManifest.xml resources.arsc; do
  if ! grep -Fxq "$entry" "$zip_entries"; then
    echo "APK is missing required entry: $entry" >&2
    exit 1
  fi
done
if ! grep -Eq '^classes[0-9]*\.dex$' "$zip_entries"; then
  echo "APK is missing classes*.dex" >&2
  exit 1
fi

aapt2=$(find "${ANDROID_HOME}/build-tools" -name aapt2 -type f | sort -V | tail -n 1)
dexdump=$(find "${ANDROID_HOME}/build-tools" -name dexdump -type f | sort -V | tail -n 1)

"$aapt2" dump badging "$apk" >"$badging"
for expected in \
  "package: name='dev.pabloext0.spool'" \
  "launchable-activity: name='dev.pabloext0.spool.MainActivity'"; do
  if ! grep -Fq "$expected" "$badging"; then
    echo "APK badging is missing: $expected" >&2
    exit 1
  fi
done

"$dexdump" -d "$apk" >"$dex_out"
sed -n "s/.*Class descriptor *: '\(.*\)'.*/\1/p" "$dex_out" | sort -u >"$dex_defs"

required_classes=(
  'Ldev/pabloext0/spool/MainActivity;'
  'Ldev/pabloext0/spool/SpoolApp;'
  'Ldev/pabloext0/spool/data/SpoolDatabase_Impl;'
  'Ldev/pabloext0/spool/link/PinnedTlsClient;'
)
for cls in "${required_classes[@]}"; do
  if ! grep -Fxq "$cls" "$dex_defs"; then
    echo "APK dex is missing required class definition: $cls" >&2
    exit 1
  fi
done

echo "APK check OK: $apk"
