#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
ADB="${ADB:-$ANDROID_HOME/platform-tools/adb}"
APK_PATH="$ROOT_DIR/app/build/outputs/apk/release/app-release.apk"
PKG="com.reelgrab.app"

if [[ ! -f "$APK_PATH" ]]; then
  "$ROOT_DIR/scripts/build.sh"
fi

"$ADB" install -r "$APK_PATH"
"$ADB" shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS || true
echo "Installed $PKG and granted POST_NOTIFICATIONS"
