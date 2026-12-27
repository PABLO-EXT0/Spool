#!/usr/bin/env bash
# Copies only the expected release artifacts out of the downloaded artifact
# folders into a fresh output folder.
# Usage: RELEASE_VERSION=1.2.3 .github/scripts/collect-release.sh <downloads> <new folder>
set -euo pipefail

SRC=$1
OUT=$2
VERSION=${RELEASE_VERSION:?}

mkdir "$OUT"
take() {
  local file="$SRC/$1/$2"
  if [ -L "$SRC/$1" ] || [ -L "$file" ] || [ ! -f "$file" ] || [ ! -s "$file" ]; then
    echo "Refusing to release: $1/$2 is missing, empty or not a plain file" >&2
    exit 1
  fi
  cp -- "$file" "$OUT/$2"
}

take linux-artifacts "Spool-${VERSION}-linux-x86_64.AppImage"
take windows-artifacts "Spool-${VERSION}-windows-x86_64-setup.exe"
take android-artifacts "Spool-${VERSION}-android-arm64.apk"

# Include .deb alongside AppImage when present.
if [ -f "$SRC/linux-artifacts/Spool-${VERSION}-linux-x86_64.deb" ] \
  && [ ! -L "$SRC/linux-artifacts/Spool-${VERSION}-linux-x86_64.deb" ] \
  && [ -s "$SRC/linux-artifacts/Spool-${VERSION}-linux-x86_64.deb" ]; then
  cp -- "$SRC/linux-artifacts/Spool-${VERSION}-linux-x86_64.deb" "$OUT/Spool-${VERSION}-linux-x86_64.deb"
fi
