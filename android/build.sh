#!/usr/bin/env bash
# Dash Phone v1.1 — Gradle + Jetpack Compose build.
# Same signing keystore as v1 (~/.dash-phone/, never committed) so the APK
# installs as an update over v1: no uninstall, no re-pair.
set -euo pipefail

export TMPDIR="${TMPDIR:-$HOME/.cache/tmpdir}"
mkdir -p "$TMPDIR"
export JAVA_HOME="${JAVA_HOME:-$HOME/.local/jdk}"
export PATH="$JAVA_HOME/bin:$PATH"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/.local/android-sdk}"
export ANDROID_SDK_ROOT="$ANDROID_HOME"

HERE="$(cd "$(dirname "$0")" && pwd)"
OUT_APK="$HERE/../dash-phone-v1.1.apk"
BT="$ANDROID_HOME/build-tools/34.0.0"

cd "$HERE"
if [ -x ./gradlew ]; then
  ./gradlew :app:assembleRelease --console=plain
else
  "$HOME/.local/gradle-8.7/bin/gradle" :app:assembleRelease --console=plain
fi

cp app/build/outputs/apk/release/app-release.apk "$OUT_APK"

echo "== apksigner verify =="
"$BT/apksigner" verify --verbose --print-certs "$OUT_APK" | grep -E "Verifies|v2 scheme|v3 scheme|SHA-256 digest"
echo "== badging / permissions =="
"$BT/aapt" dump badging "$OUT_APK" | head -n 4
"$BT/aapt" dump permissions "$OUT_APK"
ls -l "$OUT_APK"
sha256sum "$OUT_APK"
echo "Built: $OUT_APK"
