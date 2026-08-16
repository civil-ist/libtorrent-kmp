#!/usr/bin/env bash
#
# Builds the JNI bridge for one Android ABI using the NDK's CMake toolchain.
#
# Required env:
#   ANDROID_NDK  path to the NDK
#   ARCH         arm64-v8a | armeabi-v7a | x86_64 | x86
#
# Outputs native/build/android-$ARCH/libtorrent_kmp_jni.so
set -euo pipefail

[[ -z "${ANDROID_NDK:-}" ]] && echo "Please set the ANDROID_NDK variable" && exit 1
[[ -z "${ARCH:-}" ]] && echo "Please set the ARCH variable" && exit 1

cd "$(dirname "$0")"
HERE="$(pwd)"

BOOST_ROOT="$(bash ./fetch-boost.sh)"
export BOOST_ROOT

USE_TLS="${LTKMP_USE_TLS:-ON}"

# Android has no linkable system TLS library -- libssl.so left the public NDK
# surface at API 24 -- so BoringSSL is cross-built for this ABI first, using
# the NDK's own toolchain file.
TLS_OPT=()
if [[ "$USE_TLS" != "OFF" ]]; then
  TARGET="android-$ARCH" ANDROID_NDK="$ANDROID_NDK" bash ./build-boringssl.sh
  TLS_OPT=("-DLTKMP_TLS_ROOT=$HERE/boringssl-build/android-$ARCH")
fi

BUILD_DIR="$HERE/build_android_$ARCH"
OUT_DIR="$HERE/build/android-$ARCH"

cmake -B "$BUILD_DIR" -S "$HERE" \
  -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI="$ARCH" \
  -DANDROID_PLATFORM=android-24 \
  -DANDROID_STL=c++_static \
  -DCMAKE_BUILD_TYPE=Release \
  -DLTKMP_BUILD_JNI=ON \
  -DLTKMP_USE_TLS="$USE_TLS" \
  -DBOOST_ROOT="$BOOST_ROOT" \
  "${TLS_OPT[@]}"

cmake --build "$BUILD_DIR" --config Release --parallel "$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 4)"

mkdir -p "$OUT_DIR"
JNI_BUILT="$(find "$BUILD_DIR" -name 'libtorrent_kmp_jni.so' | head -1)"
[[ -f "$JNI_BUILT" ]] || { echo "libtorrent_kmp_jni.so not found in $BUILD_DIR"; exit 1; }
cp -v "$JNI_BUILT" "$OUT_DIR/"

echo "Build done for android-$ARCH -> $OUT_DIR"
