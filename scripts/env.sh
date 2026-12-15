#!/usr/bin/env bash
# Shared Java and Android SDK environment detection for ReelGrab scripts.

if [[ -z "${JAVA_HOME:-}" ]]; then
  if [[ -x /usr/libexec/java_home ]]; then
    JAVA_HOME="$(/usr/libexec/java_home -v 21 2>/dev/null || /usr/libexec/java_home 2>/dev/null || true)"
  elif command -v java >/dev/null 2>&1; then
    JAVA_HOME="$(dirname "$(dirname "$(readlink -f "$(command -v java)")")")"
  fi
  if [[ -n "${JAVA_HOME:-}" ]]; then
    export JAVA_HOME
  fi
fi

if [[ -z "${ANDROID_HOME:-}" ]]; then
  if [[ -n "${ANDROID_SDK_ROOT:-}" && -d "${ANDROID_SDK_ROOT}" ]]; then
    ANDROID_HOME="$ANDROID_SDK_ROOT"
  elif [[ -d "$HOME/Android/Sdk" ]]; then
    ANDROID_HOME="$HOME/Android/Sdk"
  elif [[ -d "$HOME/Library/Android/sdk" ]]; then
    ANDROID_HOME="$HOME/Library/Android/sdk"
  elif [[ -n "${ROOT_DIR:-}" && -f "$ROOT_DIR/local.properties" ]]; then
    sdk_dir_line="$(grep -E '^sdk\.dir=' "$ROOT_DIR/local.properties" | head -n1 || true)"
    if [[ -n "$sdk_dir_line" ]]; then
      ANDROID_HOME="${sdk_dir_line#sdk.dir=}"
    fi
  fi
  if [[ -n "${ANDROID_HOME:-}" ]]; then
    export ANDROID_HOME
  fi
fi
