#!/usr/bin/env bash
#
# Builds OpenSSL + libtorrent + the C shim (+ the JNI bridge) for one target.
#
# Required env:
#   TARGET  linux | darwin | linuxKonan
#
# `linux` and `darwin` produce the JNI library the JVM loads, built against the
# host's own libc. `linuxKonan` produces only the static archive that the
# linuxX64 klib links, built against Kotlin/Native's bundled sysroot instead.
#
# Optional env:
#   LTKMP_USE_OPENSSL=OFF   build without TLS (no HTTPS trackers or SSL torrents)
#
# Outputs into native/build/$TARGET/:
#   libtorrent_kmp.a            OpenSSL + libtorrent + shim, merged (for cinterop)
#   libtorrent_kmp_jni.so|dylib the JNI bridge (for the JVM jar)
set -euo pipefail

[[ -z "${TARGET:-}" ]] && echo "Please set the TARGET variable" && exit 1

cd "$(dirname "$0")"
HERE="$(pwd)"

BOOST_ROOT="$(bash ./fetch-boost.sh)"
export BOOST_ROOT

USE_OPENSSL="${LTKMP_USE_OPENSSL:-ON}"

CMAKE_OPTS=(
  "-DCMAKE_BUILD_TYPE=Release"
  "-DLTKMP_BUILD_JNI=ON"
  "-DBOOST_ROOT=$BOOST_ROOT"
  "-DLTKMP_USE_OPENSSL=$USE_OPENSSL"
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
    # shellcheck source=konan-toolchain.sh
    source "$HERE/konan-toolchain.sh"
    konan_toolchain_init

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

# ---------------------------------------------------------------------------
# OpenSSL, built from source for this exact target
# ---------------------------------------------------------------------------
OPENSSL_LIBS=()
if [[ "$USE_OPENSSL" != "OFF" ]]; then
  TARGET="$TARGET" bash ./build-openssl.sh
  OPENSSL_ROOT="$HERE/openssl/$TARGET"
  CMAKE_OPTS+=("-DLTKMP_OPENSSL_ROOT=$OPENSSL_ROOT")
  OPENSSL_LIBS=("$OPENSSL_ROOT/lib/libssl.a" "$OPENSSL_ROOT/lib/libcrypto.a")
fi

BUILD_DIR="$HERE/build_$TARGET"
OUT_DIR="$HERE/build/$TARGET"

# A CMake cache remembers the compiler and the TLS choice it was configured
# with, so a change to either has to start from scratch.
STAMP_VALUE="$TARGET:$USE_OPENSSL"
TOOLCHAIN_STAMP="$BUILD_DIR/.ltkmp-toolchain"
if [[ -f "$BUILD_DIR/CMakeCache.txt" && "$(cat "$TOOLCHAIN_STAMP" 2>/dev/null)" != "$STAMP_VALUE" ]]; then
  echo "[build] toolchain or TLS setting changed; reconfiguring $BUILD_DIR from scratch"
  rm -rf "$BUILD_DIR"
fi

cmake -B "$BUILD_DIR" -S "$HERE" "${CMAKE_OPTS[@]}"
mkdir -p "$BUILD_DIR" && echo "$STAMP_VALUE" > "$TOOLCHAIN_STAMP"
cmake --build "$BUILD_DIR" --config Release --parallel "$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 4)"

mkdir -p "$OUT_DIR"

LT_A="$(find "$BUILD_DIR" -name 'libtorrent-rasterbar.a' -o -name 'libtorrent-rasterbar*.a' | head -1)"
SHIM_A="$(find "$BUILD_DIR" -name 'libtorrent_c.a' | head -1)"
[[ -f "$LT_A"   ]] || { echo "libtorrent static library not found in $BUILD_DIR"; exit 1; }
[[ -f "$SHIM_A" ]] || { echo "libtorrent_c static library not found in $BUILD_DIR"; exit 1; }

# cinterop links exactly one archive per `staticLibraries` entry, so OpenSSL has
# to be folded in here rather than carried as a separate dependency.
# WebTorrent (libtorrent >= 2.1) links libdatachannel and the ICE and SCTP
# libraries under it. Kotlin/Native links this one archive, so they go in too.
RTC_LIBS=()
for name in libdatachannel-static.a libjuice-static.a libusrsctp.a; do
  found="$(find "$BUILD_DIR" -name "$name" | head -1)"
  [[ -n "$found" ]] || { echo "$name not found in $BUILD_DIR: libtorrent was built without WebTorrent"; exit 1; }
  RTC_LIBS+=("$found")
done

bash ./merge-archives.sh "$OUT_DIR/libtorrent_kmp.a" "$SHIM_A" "$LT_A" "${RTC_LIBS[@]}" "${OPENSSL_LIBS[@]}"

if [[ -n "$JNI_LIB" ]]; then
  JNI_BUILT="$(find "$BUILD_DIR" -name "$JNI_LIB" | head -1)"
  [[ -f "$JNI_BUILT" ]] || { echo "$JNI_LIB not found in $BUILD_DIR"; exit 1; }
  cp -v "$JNI_BUILT" "$OUT_DIR/"
fi

echo "Build done for $TARGET -> $OUT_DIR"
