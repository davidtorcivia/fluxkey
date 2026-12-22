#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")" && pwd)"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-$ANDROID_HOME/ndk/28.2.13676358}"

GRADLE_BIN="$(find "$HOME/.gradle/wrapper/dists" -name gradle -type f 2>/dev/null | head -n 1 || which gradle)"

echo "[1/2] Cross-compiling Rust core (arm64-v8a + x86_64)..."
(cd "$ROOT_DIR/core" && cargo ndk -t arm64-v8a -t x86_64 -o ../android/app/src/main/jniLibs build --release -p fluxkey-ffi)

echo "[2/2] Assembling Android APKs..."
(cd "$ROOT_DIR/android" && "$GRADLE_BIN" assembleDebug assembleRelease)

DEBUG_APK="$ROOT_DIR/android/app/build/outputs/apk/debug/app-debug.apk"
RELEASE_APK="$ROOT_DIR/android/app/build/outputs/apk/release/app-release.apk"
ls -lh "$DEBUG_APK" "$RELEASE_APK"

if [[ "${1:-}" == "install" ]]; then
  echo "Installing release APK via adb..."
  "$ANDROID_HOME/platform-tools/adb" install -r "$RELEASE_APK"
fi
