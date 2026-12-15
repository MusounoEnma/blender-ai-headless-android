#!/usr/bin/env bash
# Build Headless Blender (arm64-v8a CLI binary) from simfeo/blender (branch: android)
# and stage it into ../android-app/app/src/main/jniLibs/arm64-v8a/libblender_cli.so
#
# Prerequisites (Linux / WSL2 Ubuntu 24.04 or macOS):
#   - git, git-lfs, cmake >= 3.26, ninja, patchelf, zip, unzip, python3
#   - Host compiler: gcc-14+ or clang-17+
#   - Android NDK r30 (matches simfeo/blender lib/android_arm64)
#
# Usage:
#   ./build_headless_android.sh /path/to/simfeo-blender-checkout

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
BLENDER_REPO="${1:-$PROJECT_ROOT/../blender-android-src}"

if [ ! -d "$BLENDER_REPO" ]; then
  echo "[1/5] Cloning simfeo/blender (branch: android) into $BLENDER_REPO ..."
  git clone --branch android --depth 1 https://github.com/simfeo/blender.git "$BLENDER_REPO"
fi

cd "$BLENDER_REPO"

echo "[2/5] Initializing Android prebuilt libs (lib/android_arm64)..."
git submodule update --init --depth 1 lib/android_arm64

echo "[3/5] Applying Headless Android patch & feature profile..."
cp "$SCRIPT_DIR/cmake/android_features_headless.cmake" \
   "$BLENDER_REPO/build_files/android/android_features_headless.cmake"

python3 "$SCRIPT_DIR/apply_headless_patch.py" "$BLENDER_REPO"

# shellcheck source=/dev/null
source "$BLENDER_REPO/build_files/android/env.sh"

BUILD_BASE="${BUILD_BASE:-$(cd "$BLENDER_REPO/.." && pwd)/blender_build_android}"
HOST="$BUILD_BASE/build_host_tools_headless"
BUILD="$BUILD_BASE/build_android_headless"
STAGE="$BUILD_BASE/headless_stage"
FEATURES="build_files/android/android_features_headless.cmake"

echo "[4/5] Building host codegen tools (makesdna, makesrna, datatoc, msgfmt, shader_tool)..."
if [ ! -x "$HOST/bin/makesdna" ]; then
  cmake -S . -B "$HOST" -G Ninja -C "$FEATURES" -DWITH_CROSSCOMPILED_TOOLS=OFF \
    -DCMAKE_C_COMPILER="$ANDROID_HOST_CC" -DCMAKE_CXX_COMPILER="$ANDROID_HOST_CXX" \
    -DWITH_HEADLESS=ON -DWITH_X11_XINPUT=OFF -DWITH_AUDASPACE=OFF \
    -DCMAKE_BUILD_RPATH="$BLENDER_REPO/lib/linux_x64/tbb/lib"
  ninja -C "$HOST" makesdna makesrna datatoc msgfmt shader_tool
fi

echo "[5/5] Cross-compiling Headless Blender CLI for Android arm64-v8a..."
cmake -S . -B "$BUILD" -G Ninja \
  -DCMAKE_TOOLCHAIN_FILE="$ANDROID_TOOLCHAIN_FILE" \
  -DANDROID_ABI="$ANDROID_ABI" \
  -DANDROID_PLATFORM="android-$ANDROID_API" \
  -DHOST_C_COMPILER="$ANDROID_HOST_CC" \
  -DHOST_CXX_COMPILER="$ANDROID_HOST_CXX" \
  -DBLENDER_ANDROID_CONFIG=headless \
  -DWITH_HEADLESS=ON \
  -DWITH_GHOST_ANDROID=OFF \
  -DWITH_GHOST_SDL=OFF \
  -DWITH_VULKAN_BACKEND=OFF

ninja -C "$BUILD" blender

# Install runtime payload + executable into staging dir
rm -rf "$STAGE"
DESTDIR="$STAGE" cmake --install "$BUILD" --prefix /blender

JNILIBS_DIR="$PROJECT_ROOT/android-app/app/src/main/jniLibs/arm64-v8a"
ASSETS_DIR="$PROJECT_ROOT/android-app/app/src/main/assets"
mkdir -p "$JNILIBS_DIR" "$ASSETS_DIR"

# Copy ELF executable as libblender_cli.so so Android extracts it with +x permissions
cp "$BUILD/bin/blender" "$JNILIBS_DIR/libblender_cli.so"
"$ANDROID_LLVM_BIN/llvm-strip" --strip-unneeded "$JNILIBS_DIR/libblender_cli.so" || true

# Copy shared libs needed by headless blender (if any) into jniLibs
find "$STAGE/blender" -name "*.so" -exec cp {} "$JNILIBS_DIR/" \; || true

# Package Python scripts/datafiles for extraction on first app launch
(cd "$STAGE/blender" && zip -qr "$ASSETS_DIR/blender_runtime.zip" . -x "blender")

echo "Done!"
echo "  Binary : $JNILIBS_DIR/libblender_cli.so"
echo "  Runtime: $ASSETS_DIR/blender_runtime.zip"
