#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
KEYSTORE_DIR="$ROOT_DIR/keystore"
KEYSTORE_FILE="$KEYSTORE_DIR/reelgrab-release.jks"
PROPS_FILE="$ROOT_DIR/keystore.properties"

if [[ -f "$KEYSTORE_FILE" && -f "$PROPS_FILE" ]]; then
  exit 0
fi

mkdir -p "$KEYSTORE_DIR"

STORE_PASS="${REELGRAB_STORE_PASSWORD:-reelgrab-local-release}"
KEY_ALIAS="${REELGRAB_KEY_ALIAS:-reelgrab}"
KEY_PASS="${REELGRAB_KEY_PASSWORD:-$STORE_PASS}"

if [[ ! -f "$KEYSTORE_FILE" ]]; then
  echo "Generating local release keystore at $KEYSTORE_FILE..."
  keytool -genkeypair \
    -v \
    -keystore "$KEYSTORE_FILE" \
    -storetype PKCS12 \
    -alias "$KEY_ALIAS" \
    -keyalg RSA \
    -keysize 2048 \
    -validity 10000 \
    -storepass "$STORE_PASS" \
    -keypass "$KEY_PASS" \
    -dname "CN=ReelGrab Personal, OU=Mobile, O=ReelGrab, L=Local, ST=NA, C=US"
fi

cat > "$PROPS_FILE" <<EOF
storeFile=keystore/reelgrab-release.jks
storePassword=$STORE_PASS
keyAlias=$KEY_ALIAS
keyPassword=$KEY_PASS
EOF

echo "Keystore configured at $PROPS_FILE"
