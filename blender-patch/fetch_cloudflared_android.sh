#!/usr/bin/env bash
# Build an Android-compatible PIE cloudflared arm64 binary (`libcloudflared.so`)
# with an embedded DNS resolver fallback (1.1.1.1 / 8.8.8.8) because non-rooted
# Android lacks /etc/resolv.conf and standard Linux Go binaries fail querying [::1]:53.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
JNILIBS_DIR="$PROJECT_ROOT/android-app/app/src/main/jniLibs/arm64-v8a"
mkdir -p "$JNILIBS_DIR"
OUT="$JNILIBS_DIR/libcloudflared.so"

ANDROID_HOME="${ANDROID_HOME:-$HOME/android-sdk}"
NDK_DIR="${ANDROID_NDK_ROOT:-$(ls -d "$ANDROID_HOME/ndk/"* 2>/dev/null | sort -V | tail -n 1 || true)}"
LLVM_BIN="$NDK_DIR/toolchains/llvm/prebuilt/linux-x86_64/bin"
NDK_CLANG="$LLVM_BIN/aarch64-linux-android31-clang"

if command -v go >/dev/null 2>&1 && [ -x "$NDK_CLANG" ]; then
  echo "Building cloudflared from source for Android arm64 (PIE + DNS fallback)..."
  SRC_TMP="$(mktemp -d)"
  trap 'rm -rf "$SRC_TMP"' EXIT

  git clone --depth 1 --branch 2026.12.0 https://github.com/cloudflare/cloudflared.git "$SRC_TMP/src" || \
    git clone --depth 1 https://github.com/cloudflare/cloudflared.git "$SRC_TMP/src"

  cat > "$SRC_TMP/src/cmd/cloudflared/android_dns_fix.go" <<'EOF'
package main

import (
	"context"
	"net"
	"time"
)

func init() {
	dialer := &net.Dialer{Timeout: 5 * time.Second}
	net.DefaultResolver.PreferGo = true
	net.DefaultResolver.Dial = func(ctx context.Context, network, address string) (net.Conn, error) {
		if address == "127.0.0.1:53" || address == "[::1]:53" || address == "" {
			if c, err := dialer.DialContext(ctx, network, "1.1.1.1:53"); err == nil {
				return c, nil
			}
			if c, err := dialer.DialContext(ctx, network, "8.8.8.8:53"); err == nil {
				return c, nil
			}
			return dialer.DialContext(ctx, "tcp", "1.1.1.1:53")
		}
		return dialer.DialContext(ctx, network, address)
	}
}
EOF

  (
    cd "$SRC_TMP/src"
    export GOTOOLCHAIN=auto
    export GOOS=android
    export GOARCH=arm64
    export CGO_ENABLED=1
    export CC="$NDK_CLANG"
    go build -v -buildmode=pie -trimpath -ldflags "-s -w" -o "$OUT" ./cmd/cloudflared
  )
  chmod +x "$OUT"
  "$LLVM_BIN/llvm-readelf" -h "$OUT" | grep -E "Type:|Machine:"
  if ! "$LLVM_BIN/llvm-readelf" -h "$OUT" | grep -qE "Type:[[:space:]]+DYN"; then
    echo "ERROR: libcloudflared.so is not ET_DYN (PIE)!"
    exit 1
  fi
  echo "Built Android PIE libcloudflared.so successfully."
else
  URL="https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-linux-arm64"
  echo "WARNING: Go/NDK not found; falling back to upstream $URL -> $OUT"
  curl -fL "$URL" -o "$OUT"
  chmod +x "$OUT"
fi

file "$OUT" || true
