#!/usr/bin/env bash
# Usage: ./build.sh            build debug + release APKs
#        ./build.sh install    ... and install the release APK via adb
# Kept compatible with the bash 3.2 that ships with macOS.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")" && pwd)"
ANDROID_DIR="$ROOT_DIR/android"
ABIS=(arm64-v8a x86_64)
RUST_TARGETS=(aarch64-linux-android x86_64-linux-android)
MIN_JDK=21

die() {
  echo "error: $1" >&2
  shift
  if [[ $# -gt 0 ]]; then printf '       %s\n' "$@" >&2; fi
  exit 1
}

jdk_major() { # prints the major version of the JDK in $1, or nothing if it is not a usable JDK
  [[ -x "$1/bin/java" && -x "$1/bin/javac" ]] || return 0
  "$1/bin/java" -XshowSettings:properties -version 2>&1 \
    | sed -n 's/^ *java\.specification\.version = \([0-9][0-9]*\).*/\1/p' || true
}

find_java_home() {
  local dir major
  if [[ -n "${JAVA_HOME:-}" ]]; then
    major="$(jdk_major "$JAVA_HOME")"
    [[ -n "$major" ]] || die "JAVA_HOME is set to '$JAVA_HOME', which is not a JDK."
    [[ "$major" -ge "$MIN_JDK" ]] \
      || die "JAVA_HOME is JDK $major; JDK $MIN_JDK or newer is required." "JAVA_HOME=$JAVA_HOME"
    return
  fi
  local candidates=()
  if [[ -x /usr/libexec/java_home ]]; then
    dir="$(/usr/libexec/java_home -v "$MIN_JDK" 2>/dev/null || true)"
    if [[ -n "$dir" ]]; then candidates+=("$dir"); fi
  fi
  if command -v javac >/dev/null 2>&1; then
    dir="$(java -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java\.home = //p' || true)"
    if [[ -n "$dir" ]]; then candidates+=("$dir"); fi
  fi
  candidates+=(
    "/opt/homebrew/opt/openjdk@$MIN_JDK/libexec/openjdk.jdk/Contents/Home"
    "/usr/local/opt/openjdk@$MIN_JDK/libexec/openjdk.jdk/Contents/Home"
    "/Applications/Android Studio.app/Contents/jbr/Contents/Home"
    /usr/lib/jvm/*"$MIN_JDK"*
    "$HOME/android-studio/jbr"
    /opt/android-studio/jbr
  )
  for dir in "${candidates[@]}"; do
    major="$(jdk_major "$dir")"
    if [[ -n "$major" && "$major" -ge "$MIN_JDK" ]]; then
      export JAVA_HOME="$dir"
      return
    fi
  done
  die "No JDK $MIN_JDK or newer found." "Install one and/or set JAVA_HOME."
}

find_android_home() {
  local dir from_env="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
  if [[ -n "$from_env" ]]; then
    [[ -d "$from_env" ]] || die "ANDROID_HOME is set to '$from_env', which does not exist."
    export ANDROID_HOME="$from_env"
    return
  fi
  dir=""
  if [[ -f "$ANDROID_DIR/local.properties" ]]; then
    dir="$(sed -n 's/^sdk\.dir=//p' "$ANDROID_DIR/local.properties" | tail -n 1)"
  fi
  for dir in "$dir" \
    "$HOME/Library/Android/sdk" "$HOME/Android/Sdk" "$HOME/Android/sdk" \
    /opt/homebrew/share/android-commandlinetools /usr/local/share/android-commandlinetools \
    /usr/local/lib/android/sdk /opt/android-sdk /usr/lib/android-sdk; do
    if [[ -n "$dir" && -d "$dir" ]]; then
      export ANDROID_HOME="$dir"
      return
    fi
  done
  die "Android SDK not found." \
    "Install it with Android Studio or the command-line tools, then set ANDROID_HOME."
}

ndk_revision() { sed -n 's/^Pkg\.Revision *= *//p' "$1/source.properties" 2>/dev/null || true; }

# Gradle and cargo must use the same NDK, so build.gradle.kts is the single source of the version
# and an ANDROID_NDK_HOME pointing at some other release is ignored.
find_ndk() {
  local version
  version="$(sed -n 's/^ *ndkVersion *= *"\([^"]*\)".*/\1/p' "$ANDROID_DIR/app/build.gradle.kts")"
  [[ -n "$version" ]] || die "Could not read ndkVersion from android/app/build.gradle.kts."
  if [[ -n "${ANDROID_NDK_HOME:-}" ]]; then
    if [[ "$(ndk_revision "$ANDROID_NDK_HOME")" == "$version" ]]; then return; fi
    echo "note: ignoring ANDROID_NDK_HOME ($ANDROID_NDK_HOME): not NDK $version" >&2
  fi
  export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/$version"
  [[ "$(ndk_revision "$ANDROID_NDK_HOME")" == "$version" ]] \
    || die "Android NDK $version not found in $ANDROID_HOME/ndk." \
      "Install it with: sdkmanager --sdk_root=\"$ANDROID_HOME\" \"ndk;$version\""
}

check_rust() {
  local target libdir missing=()
  command -v cargo >/dev/null 2>&1 || die "cargo not found." "Install Rust from https://rustup.rs"
  cargo ndk --version >/dev/null 2>&1 \
    || die "cargo-ndk not found." "Install it with: cargo install --locked cargo-ndk"
  for target in "${RUST_TARGETS[@]}"; do
    libdir="$(rustc --print target-libdir --target "$target" 2>/dev/null || true)"
    if [[ -z "$libdir" || ! -d "$libdir" ]]; then missing+=("$target"); fi
  done
  if [[ ${#missing[@]} -gt 0 ]]; then
    die "Missing Rust target(s): ${missing[*]}" "Install with: rustup target add ${missing[*]}"
  fi
}

INSTALL=0
case "${1:-}" in
  "") ;;
  install) INSTALL=1 ;;
  *) die "Unknown argument '$1'." "Usage: ./build.sh [install]" ;;
esac

find_java_home
find_android_home
find_ndk
cd "$ROOT_DIR/core" # rustup overrides are per directory
check_rust
if [[ $INSTALL -eq 1 ]]; then
  ADB="$ANDROID_HOME/platform-tools/adb"
  if [[ ! -x "$ADB" ]]; then ADB="$(command -v adb || true)"; fi
  [[ -n "$ADB" ]] || die "adb not found." "Install it with: sdkmanager \"platform-tools\""
fi

echo "JDK: $JAVA_HOME"
echo "SDK: $ANDROID_HOME"
echo "NDK: $ANDROID_NDK_HOME"

echo "[1/2] Cross-compiling Rust core (${ABIS[*]})..."
NDK_TARGET_ARGS=()
for abi in "${ABIS[@]}"; do NDK_TARGET_ARGS+=(-t "$abi"); done
# With symbols first: they go into symbols/, and the APK gets the library without them.
export CARGO_PROFILE_RELEASE_STRIP=none CARGO_PROFILE_RELEASE_DEBUG=line-tables-only
cargo ndk "${NDK_TARGET_ARGS[@]}" -o "$ANDROID_DIR/app/src/main/jniLibs" build --release -p fluxkey-ffi
VERSION="$(sed -n 's/^ *versionName *= *"\([^"]*\)".*/\1/p' "$ANDROID_DIR/app/build.gradle.kts")"
SYMBOLS="$ROOT_DIR/symbols/$VERSION"
for abi in "${ABIS[@]}"; do
  lib="$ANDROID_DIR/app/src/main/jniLibs/$abi/libfluxkey.so"
  mkdir -p "$SYMBOLS/$abi"
  cp "$lib" "$SYMBOLS/$abi/"
  "$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/*/bin/llvm-strip --strip-all "$lib"
done

echo "[2/2] Assembling Android APKs..."
(cd "$ANDROID_DIR" && ./gradlew assembleDebug assembleRelease)

DEBUG_APK="$ANDROID_DIR/app/build/outputs/apk/debug/app-debug.apk"
RELEASE_APK="$ANDROID_DIR/app/build/outputs/apk/release/app-release.apk"
cp "$ANDROID_DIR/app/build/outputs/mapping/release/mapping.txt" "$SYMBOLS/"
ls -lh "$DEBUG_APK" "$RELEASE_APK"
echo "Keep $SYMBOLS with this release: a crash report cannot be read without it."

if [[ $INSTALL -eq 1 ]]; then
  echo "Installing release APK via adb..."
  "$ADB" install -r "$RELEASE_APK" || die "adb install failed." \
    "If the signature does not match the installed app, do not just uninstall it: that deletes" \
    "everything the keyboard has learned. Export a brain backup from FluxKey Settings first."
fi
