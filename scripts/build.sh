#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

export JAVA_HOME="${JAVA_HOME:-$(/usr/libexec/java_home -v 21 2>/dev/null || /usr/libexec/java_home)}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"

"$ROOT_DIR/scripts/ensure-keystore.sh"
./gradlew assembleRelease

APK_PATH="$ROOT_DIR/app/build/outputs/apk/release/app-release.apk"
ls -lh "$APK_PATH"
