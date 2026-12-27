#!/usr/bin/env bash
# Signs the Spool release packages in one folder. Run only by the approved
# release job: it needs the signing secrets in the environment. Run from the
# repository root.
# Usage: RELEASE_VERSION=1.2.3 .github/scripts/sign-release.sh <folder>
set -euo pipefail

DIR=$1
for name in RELEASE_VERSION TAURI_SIGNING_PRIVATE_KEY ANDROID_KEYSTORE_BASE64 \
  ANDROID_KEYSTORE_PASSWORD ANDROID_KEY_ALIAS ANDROID_KEY_PASSWORD; do
  test -n "${!name:-}" || { echo "Missing $name" >&2; exit 1; }
done
# The signer reads the key and its password from the environment. An unset
# password would make it prompt, so an empty one is set explicitly.
export TAURI_SIGNING_PRIVATE_KEY_PASSWORD="${TAURI_SIGNING_PRIVATE_KEY_PASSWORD:-}"

LINUX_APPIMAGE="$DIR/Spool-${RELEASE_VERSION}-linux-x86_64.AppImage"
WINDOWS_SETUP="$DIR/Spool-${RELEASE_VERSION}-windows-x86_64-setup.exe"
APK="$DIR/Spool-${RELEASE_VERSION}-android-arm64.apk"
LINUX_DEB="$DIR/Spool-${RELEASE_VERSION}-linux-x86_64.deb"

for file in "$LINUX_APPIMAGE" "$WINDOWS_SETUP" "$APK"; do
  test -s "$file" || { echo "Refusing to sign: $file is missing" >&2; exit 1; }
done

# 1) Android: sign the APK first, because APK signing modifies the file bytes.
TOOLS="${ANDROID_HOME}/build-tools/36.0.0"
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
(umask 077 && printf '%s' "$ANDROID_KEYSTORE_BASE64" | base64 --decode >"$WORK/release.p12")
"$TOOLS/zipalign" -f -p 4 "$APK" "$WORK/aligned.apk"
"$TOOLS/apksigner" sign \
  --ks "$WORK/release.p12" \
  --ks-key-alias "$ANDROID_KEY_ALIAS" \
  --ks-pass env:ANDROID_KEYSTORE_PASSWORD \
  --key-pass env:ANDROID_KEY_PASSWORD \
  --out "$WORK/signed.apk" \
  "$WORK/aligned.apk"
rm "$WORK/release.p12"
"$TOOLS/apksigner" verify "$WORK/signed.apk"

# Android only accepts updates signed with the pinned certificate already on device.
PIN="71ac32604d7846238a73e9bd0ecfec3c11593068e27395484602bc2c029ce891"
CERT=$("$TOOLS/apksigner" verify --print-certs "$WORK/signed.apk" | grep -F "certificate SHA-256 digest:")
echo "$CERT"
if [ "$(sed 's/.*digest: *//' <<<"$CERT" | sort -u)" != "$PIN" ]; then
  echo "Refusing to sign: the APK certificate is not the pinned $PIN" >&2
  exit 1
fi
mv "$WORK/signed.apk" "$APK"
if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
  printf 'APK signing certificate:\n\n    %s\n' "$CERT" >>"$GITHUB_STEP_SUMMARY"
fi
"$TOOLS/aapt2" dump badging "$APK" >"$WORK/badging.txt"
grep -F "package: name='dev.pabloext0.spool' " "$WORK/badging.txt"
grep -F "versionName='$RELEASE_VERSION'" "$WORK/badging.txt"

# 2) SHA-256 checksums for all release artifacts.
SIGNED_FILES=("$LINUX_APPIMAGE" "$WINDOWS_SETUP" "$APK")
if [ -s "$LINUX_DEB" ]; then
  SIGNED_FILES+=("$LINUX_DEB")
fi
for file in "${SIGNED_FILES[@]}"; do
  (cd "$DIR" && sha256sum "$(basename "$file")" >"$(basename "$file").sha256")
done

# 3) Tauri Ed25519 updater signatures for feed artifacts (AppImage, Windows setup, APK).
SIGNER="$(dirname "$0")/../release"
for file in "$LINUX_APPIMAGE" "$WINDOWS_SETUP" "$APK"; do
  file=$(realpath "$file")
  rm -f "$file.sig"
  npm exec --prefix "$SIGNER" --no -- tauri signer sign --app-version "$RELEASE_VERSION" "$file"
  test -s "$file.sig"
done
node "$(dirname "$0")/verify-signature.mjs" .github/release/updater.json \
  "$LINUX_APPIMAGE" "$WINDOWS_SETUP" "$APK"
