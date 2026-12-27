#!/usr/bin/env bash
# Checks that a release APK contains every referenced androidx class.
# Missing transitive classes can compile cleanly yet crash at runtime.
set -euo pipefail

apk=$1
if [ ! -f "$apk" ]; then
  echo "APK not found: $apk" >&2
  exit 1
fi

dexdump=$(find "${ANDROID_HOME}/build-tools" -name dexdump -type f | sort -V | tail -n 1)
out=$(mktemp)
trap 'rm -f "$out"' EXIT
"$dexdump" -d "$apk" >"$out"
missing=$(comm -23 \
  <(grep -o 'Landroidx/[A-Za-z0-9/_$]*;' "$out" | sort -u) \
  <(sed -n "s/.*Class descriptor *: '\(.*\)'.*/\1/p" "$out" | sort -u))
if [ -n "$missing" ]; then
  printf 'The APK references androidx classes that are not bundled:\n%s\n' "$missing" >&2
  exit 1
fi
echo "APK class check OK: $apk"
