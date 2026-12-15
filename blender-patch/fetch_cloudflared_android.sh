#!/usr/bin/env bash
# Download official cloudflared arm64 binary and stage it as libcloudflared.so
# inside android-app/app/src/main/jniLibs/arm64-v8a/ for Android W^X execution.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
JNILIBS_DIR="$PROJECT_ROOT/android-app/app/src/main/jniLibs/arm64-v8a"
mkdir -p "$JNILIBS_DIR"

URL="https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-linux-arm64"
OUT="$JNILIBS_DIR/libcloudflared.so"

echo "Downloading cloudflared-linux-arm64 -> $OUT"
curl -fL "$URL" -o "$OUT"
chmod +x "$OUT"
file "$OUT" || true
echo "Staged libcloudflared.so successfully."
