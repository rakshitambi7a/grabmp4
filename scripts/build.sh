#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

source "$ROOT_DIR/scripts/env.sh"

"$ROOT_DIR/scripts/ensure-keystore.sh"
./gradlew assembleRelease

APK_PATH="$ROOT_DIR/app/build/outputs/apk/release/app-release.apk"
ls -lh "$APK_PATH"
