#!/usr/bin/env bash
#
# Builds libtorrent + the C shim + the JNI bridge for the *host* platform.
#
# Required env:
#   TARGET  linux | darwin
#
# Outputs into native/build/$TARGET/:
#   libtorrent_kmp.a            libtorrent + shim, merged (for cinterop)
#   libtorrent_kmp_jni.so|dylib the JNI bridge (for the JVM jar)
set -euo pipefail

[[ -z "${TARGET:-}" ]] && echo "Please set the TARGET variable" && exit 1

cd "$(dirname "$0")"
HERE="$(pwd)"

BOOST_ROOT="$(bash ./fetch-boost.sh)"
export BOOST_ROOT

CMAKE_OPTS=(
  "-DCMAKE_BUILD_TYPE=Release"
  "-DLTKMP_BUILD_JNI=ON"
  "-DBOOST_ROOT=$BOOST_ROOT"
)

case "$TARGET" in
  linux)
    JNI_LIB="libtorrent_kmp_jni.so"
    ;;
  darwin)
    # A universal binary so one jar covers both Intel and Apple Silicon Macs.
    CMAKE_OPTS+=("-DCMAKE_OSX_ARCHITECTURES=x86_64;arm64")
    JNI_LIB="libtorrent_kmp_jni.dylib"
    ;;
  linuxKonan)
    # Kotlin/Native links linuxX64 against its own bundled sysroot rather than
    # the host's, so the static archive it consumes has to be built with the
    # same compiler and standard library. See cmake/konan-linux-x64.toolchain.cmake.
    KONAN_DIR="${KONAN_DATA_DIR:-$HOME/.konan}/dependencies"
    [[ -d "$KONAN_DIR" ]] || {
      echo "No Kotlin/Native toolchain at $KONAN_DIR."
      echo "Run a Gradle Kotlin/Native task once so it downloads, then retry."
      exit 1
    }

    # Pick the newest of each; several versions accumulate over time.
    KONAN_LLVM_HOME="${KONAN_LLVM_HOME:-$(find "$KONAN_DIR" -maxdepth 1 -type d \
      -name 'llvm-*-x86_64-linux-essentials-*' | sort -V | tail -1)}"
    KONAN_GCC_TOOLCHAIN="${KONAN_GCC_TOOLCHAIN:-$(find "$KONAN_DIR" -maxdepth 1 -type d \
      -name 'x86_64-unknown-linux-gnu-gcc-*' | sort -V | tail -1)}"

    [[ -x "$KONAN_LLVM_HOME/bin/clang++" ]] || {
      echo "No clang++ under KONAN_LLVM_HOME=$KONAN_LLVM_HOME"; exit 1;
    }
    [[ -d "$KONAN_GCC_TOOLCHAIN/x86_64-unknown-linux-gnu/sysroot" ]] || {
      echo "No sysroot under KONAN_GCC_TOOLCHAIN=$KONAN_GCC_TOOLCHAIN"; exit 1;
    }
    export KONAN_LLVM_HOME KONAN_GCC_TOOLCHAIN
    echo "[build] Kotlin/Native toolchain: $(basename "$KONAN_LLVM_HOME"), $(basename "$KONAN_GCC_TOOLCHAIN")"

    CMAKE_OPTS+=("-DCMAKE_TOOLCHAIN_FILE=$HERE/cmake/konan-linux-x64.toolchain.cmake")
    # cinterop only needs the static archive.
    CMAKE_OPTS=("${CMAKE_OPTS[@]/-DLTKMP_BUILD_JNI=ON/-DLTKMP_BUILD_JNI=OFF}")
    JNI_LIB=""
    ;;
  *)
    echo "Unknown TARGET=$TARGET"
    exit 1
    ;;
esac

if [[ -n "${LTKMP_USE_OPENSSL:-}" ]]; then
  CMAKE_OPTS+=("-DLTKMP_USE_OPENSSL=$LTKMP_USE_OPENSSL")
fi

BUILD_DIR="$HERE/build_$TARGET"
OUT_DIR="$HERE/build/$TARGET"

# A CMake cache remembers the compiler it was configured with, so a change of
# toolchain has to start from scratch.
TOOLCHAIN_STAMP="$BUILD_DIR/.ltkmp-toolchain"
if [[ -f "$BUILD_DIR/CMakeCache.txt" && "$(cat "$TOOLCHAIN_STAMP" 2>/dev/null)" != "$TARGET" ]]; then
  echo "[build] toolchain changed; reconfiguring $BUILD_DIR from scratch"
  rm -rf "$BUILD_DIR"
fi

cmake -B "$BUILD_DIR" -S "$HERE" "${CMAKE_OPTS[@]}"
mkdir -p "$BUILD_DIR" && echo "$TARGET" > "$TOOLCHAIN_STAMP"
cmake --build "$BUILD_DIR" --config Release --parallel "$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 4)"

mkdir -p "$OUT_DIR"

LT_A="$(find "$BUILD_DIR" -name 'libtorrent-rasterbar.a' -o -name 'libtorrent-rasterbar*.a' | head -1)"
SHIM_A="$(find "$BUILD_DIR" -name 'libtorrent_c.a' | head -1)"
[[ -f "$LT_A"   ]] || { echo "libtorrent static library not found in $BUILD_DIR"; exit 1; }
[[ -f "$SHIM_A" ]] || { echo "libtorrent_c static library not found in $BUILD_DIR"; exit 1; }

bash ./merge-archives.sh "$OUT_DIR/libtorrent_kmp.a" "$SHIM_A" "$LT_A"

if [[ -n "$JNI_LIB" ]]; then
  JNI_BUILT="$(find "$BUILD_DIR" -name "$JNI_LIB" | head -1)"
  [[ -f "$JNI_BUILT" ]] || { echo "$JNI_LIB not found in $BUILD_DIR"; exit 1; }
  cp -v "$JNI_BUILT" "$OUT_DIR/"
fi

echo "Build done for $TARGET -> $OUT_DIR"
