#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$REPO_ROOT"

MUSL_TARGET="x86_64-unknown-linux-musl"

if command -v rustup >/dev/null 2>&1 \
  && rustup target list --installed | grep -qx "$MUSL_TARGET" \
  && (command -v rust-lld >/dev/null 2>&1 || command -v musl-gcc >/dev/null 2>&1); then
  echo "Building static spool-relay for $MUSL_TARGET..."
  cargo build --release -p spool-relay --target "$MUSL_TARGET"
  BIN="$REPO_ROOT/target/$MUSL_TARGET/release/spool-relay"
else
  echo "Building native release spool-relay..."
  cargo build --release -p spool-relay
  BIN="$REPO_ROOT/target/release/spool-relay"
fi

echo "Built: $BIN"
ls -lh "$BIN"
