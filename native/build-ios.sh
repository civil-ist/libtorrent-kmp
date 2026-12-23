#!/usr/bin/env bash
#
# Builds libtorrent + the C shim for one iOS slice.
#
# Uses CMake's built-in iOS support (CMAKE_SYSTEM_NAME=iOS, CMake >= 3.14)
# rather than vendoring a third-party toolchain file. Only static libraries are
# produced, so no code signing is involved.
#
# Required env:
#   VARIANT  ios | iosSimulatorArm64 | iosX64
#
# Outputs native/build/$VARIANT/libtorrent_kmp.a
set -euo pipefail

[[ -z "${VARIANT:-}" ]] && echo "Please set the VARIANT variable" && exit 1
[[ "$(uname -s)" == "Darwin" ]] || { echo "iOS slices can only be built on macOS"; exit 1; }

cd "$(dirname "$0")"
HERE="$(pwd)"

BOOST_ROOT="$(bash ./fetch-boost.sh)"
export BOOST_ROOT

IOS_DEPLOYMENT_TARGET="${IOS_DEPLOYMENT_TARGET:-13.0}"
export IOS_DEPLOYMENT_TARGET

USE_OPENSSL="${LTKMP_USE_OPENSSL:-ON}"

case "$VARIANT" in
  ios)
    SYSROOT=iphoneos
    ARCHS=arm64
    ;;
  iosSimulatorArm64)
    SYSROOT=iphonesimulator
    ARCHS=arm64
    ;;
  iosX64)
    SYSROOT=iphonesimulator
    ARCHS=x86_64
    ;;
  *)
    echo "Unknown VARIANT=$VARIANT"
    exit 1
    ;;
esac

# iOS ships Security.framework rather than OpenSSL, so it is built per slice.
OPENSSL_OPT=()
OPENSSL_LIBS=()
if [[ "$USE_OPENSSL" != "OFF" ]]; then
  TARGET="$VARIANT" bash ./build-openssl.sh
  OPENSSL_OPT=("-DLTKMP_OPENSSL_ROOT=$HERE/openssl/$VARIANT")
  OPENSSL_LIBS=("$HERE/openssl/$VARIANT/lib/libssl.a" "$HERE/openssl/$VARIANT/lib/libcrypto.a")
fi

BUILD_DIR="$HERE/build_$VARIANT"
OUT_DIR="$HERE/build/$VARIANT"

cmake -B "$BUILD_DIR" -S "$HERE" \
  -DCMAKE_SYSTEM_NAME=iOS \
  -DCMAKE_OSX_SYSROOT="$SYSROOT" \
  -DCMAKE_OSX_ARCHITECTURES="$ARCHS" \
  -DCMAKE_OSX_DEPLOYMENT_TARGET="$IOS_DEPLOYMENT_TARGET" \
  -DCMAKE_BUILD_TYPE=Release \
  -DLTKMP_BUILD_JNI=OFF \
  -DLTKMP_USE_OPENSSL="$USE_OPENSSL" \
  -DBOOST_ROOT="$BOOST_ROOT" \
  "${OPENSSL_OPT[@]}"

cmake --build "$BUILD_DIR" --config Release --parallel "$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 4)"

mkdir -p "$OUT_DIR"

LT_A="$(find "$BUILD_DIR" -name 'libtorrent-rasterbar*.a' | head -1)"
SHIM_A="$(find "$BUILD_DIR" -name 'libtorrent_c.a' | head -1)"
[[ -f "$LT_A"   ]] || { echo "libtorrent static library not found in $BUILD_DIR"; exit 1; }
[[ -f "$SHIM_A" ]] || { echo "libtorrent_c static library not found in $BUILD_DIR"; exit 1; }

# cinterop links exactly one archive, so OpenSSL is folded in here.
# WebTorrent (libtorrent >= 2.1) links libdatachannel and the ICE and SCTP
# libraries under it. Kotlin/Native links this one archive, so they go in too.
RTC_LIBS=()
for name in libdatachannel-static.a libjuice-static.a libusrsctp.a; do
  found="$(find "$BUILD_DIR" -name "$name" | head -1)"
  [[ -n "$found" ]] || { echo "$name not found in $BUILD_DIR: libtorrent was built without WebTorrent"; exit 1; }
  RTC_LIBS+=("$found")
done

bash ./merge-archives.sh "$OUT_DIR/libtorrent_kmp.a" "$SHIM_A" "$LT_A" "${RTC_LIBS[@]}" "${OPENSSL_LIBS[@]}"

echo "Build done for $VARIANT -> $OUT_DIR"
