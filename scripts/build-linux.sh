#!/usr/bin/env bash
# Builds the Spool background daemon (`spoold`) and the Tauri Linux bundles
# (AppImage and .deb) into an output directory.
# Usage: scripts/build-linux.sh [version] [output-dir]
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
cd "$ROOT"

VERSION="${1:-$(jq -er .version src-tauri/tauri.conf.json)}"
OUT_DIR="${2:-$ROOT/dist-artifacts}"
SIGNER_DIR="$ROOT/.github/release"

mkdir -p "$OUT_DIR"

echo "Building spoold release binary..."
cargo build --release -p spool-daemon --locked

cp target/release/spoold "$OUT_DIR/spoold"
chmod +x "$OUT_DIR/spoold"

echo "Building Tauri Linux bundles (AppImage and .deb) for version ${VERSION}..."
if [ ! -d "$SIGNER_DIR/node_modules" ]; then
  npm ci --ignore-scripts --prefix "$SIGNER_DIR"
fi

# Override version cleanly for the bundle build without mutating tracked files.
OVERRIDE_JSON=$(jq -nc --arg v "$VERSION" '{version: $v}')
npm exec --prefix "$SIGNER_DIR" --no -- tauri build \
  --bundles appimage,deb \
  --config "$OVERRIDE_JSON" \
  -- --locked

APPIMAGE_SRC=$(find target/release/bundle/appimage -maxdepth 1 -name '*.AppImage' | head -n 1)
DEB_SRC=$(find target/release/bundle/deb -maxdepth 1 -name '*.deb' | head -n 1)

if [ -z "$APPIMAGE_SRC" ] || [ ! -s "$APPIMAGE_SRC" ]; then
  echo "Expected AppImage bundle was not produced under target/release/bundle/appimage" >&2
  exit 1
fi
if [ -z "$DEB_SRC" ] || [ ! -s "$DEB_SRC" ]; then
  echo "Expected .deb bundle was not produced under target/release/bundle/deb" >&2
  exit 1
fi

cp -- "$APPIMAGE_SRC" "$OUT_DIR/Spool-${VERSION}-linux-x86_64.AppImage"
cp -- "$DEB_SRC" "$OUT_DIR/Spool-${VERSION}-linux-x86_64.deb"
chmod +x "$OUT_DIR/Spool-${VERSION}-linux-x86_64.AppImage"

echo "Built Linux artifacts in ${OUT_DIR}:"
ls -lh "$OUT_DIR"
