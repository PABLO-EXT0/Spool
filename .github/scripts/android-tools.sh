#!/usr/bin/env bash
# Installs Gradle 8.9 (pinned by checksum when no wrapper is present) and the Android SDK parts.
set -euo pipefail

GRADLE_VERSION="8.9"
GRADLE_ZIP="${RUNNER_TEMP}/gradle-${GRADLE_VERSION}-bin.zip"
# Official Gradle 8.9 binary distribution SHA-256
GRADLE_SHA256="d725d707bfabd4dfdc958c624003b3c80accc03f7037b5122c4b1d0ef15cecab"

curl -sSfL -o "$GRADLE_ZIP" "https://services.gradle.org/distributions/gradle-${GRADLE_VERSION}-bin.zip"
echo "${GRADLE_SHA256}  ${GRADLE_ZIP}" | sha256sum -c -
unzip -qo "$GRADLE_ZIP" -d "$RUNNER_TEMP"
echo "${RUNNER_TEMP}/gradle-${GRADLE_VERSION}/bin" >>"$GITHUB_PATH"

SDKMANAGER=$(find "${ANDROID_HOME}/cmdline-tools" -name sdkmanager -type f | sort -V | tail -n 1)
yes | "$SDKMANAGER" --licenses >/dev/null 2>&1 || true
"$SDKMANAGER" "platforms;android-36" "build-tools;36.0.0" >/dev/null
