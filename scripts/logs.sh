#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source "$ROOT_DIR/scripts/env.sh"
ADB="${ADB:-$ANDROID_HOME/platform-tools/adb}"

"$ADB" logcat -v time -s ReelGrab:V AndroidRuntime:E
