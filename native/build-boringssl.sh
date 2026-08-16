#!/usr/bin/env bash
#
# Cross-builds a static BoringSSL for one target.
#
# libtorrent needs a TLS library for HTTPS trackers, HTTPS web seeds and SSL
# torrents. Neither Android nor iOS offers a linkable system one -- Android's
# libssl.so has been outside the public NDK surface since API 24, and iOS ships
# Security.framework instead -- so it is built from source for every target
# rather than being enabled only where a system copy happens to exist.
#
# BoringSSL rather than OpenSSL because it is CMake-native: the same toolchain
# files that cross-compile libtorrent drive it unchanged, where OpenSSL needs a
# hand-written Configure invocation per platform. It also installs an
# OpenSSL-shaped prefix (lib/libssl.a, lib/libcrypto.a, include/openssl/), so
# libtorrent's find_package(OpenSSL) resolves it with no patching.
#
# Required env:
#   TARGET  linux | linuxKonan | darwin | android-<abi> | ios | iosSimulatorArm64 | iosX64
#   ANDROID_NDK   (android targets only)
#
# Outputs native/boringssl-build/$TARGET/{lib/lib{ssl,crypto}.a,include/openssl/*}
set -euo pipefail

[[ -z "${TARGET:-}" ]] && echo "Please set the TARGET variable" && exit 1

cd "$(dirname "$0")"
HERE="$(pwd)"

SRC="$HERE/boringssl"
[[ -f "$SRC/CMakeLists.txt" ]] || {
  echo "BoringSSL submodule missing. Run: git submodule update --init --recursive"
  exit 1
}

OUT="$HERE/boringssl-build/$TARGET"

# Building this six or more times per release is slow, so a completed build is
# reused -- but only if it was built from the currently pinned submodule
# commit. Without this check, `git submodule update` (e.g. a TLS security
# fix) would silently keep shipping the old code.
PINNED_COMMIT="$(git -C "$HERE/.." ls-tree HEAD native/boringssl 2>/dev/null | awk '{print $3}')"
STAMP_FILE="$OUT/.pinned-commit"
if [[ -f "$OUT/lib/libssl.a" && -f "$OUT/lib/libcrypto.a" ]]; then
  if [[ -z "$PINNED_COMMIT" || "$(cat "$STAMP_FILE" 2>/dev/null || true)" == "$PINNED_COMMIT" ]]; then
    echo "[boringssl] $TARGET already built at $OUT"
    exit 0
  fi
  echo "[boringssl] pinned commit changed: $(cat "$STAMP_FILE" 2>/dev/null || echo none) -> $PINNED_COMMIT; rebuilding $TARGET"
  rm -rf "$OUT"
fi

JOBS="$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 4)"

COMMON_OPTS=(
  "-DCMAKE_BUILD_TYPE=Release"
  "-DBUILD_SHARED_LIBS=OFF"
  "-DBUILD_TESTING=OFF"
  "-DCMAKE_POSITION_INDEPENDENT_CODE=ON"
  # Everything extra goes in the per-config flags, never in CMAKE_C_FLAGS:
  #
  #  - Setting CMAKE_C_FLAGS/CMAKE_CXX_FLAGS on the command line overrides a
  #    toolchain file's CMAKE_*_FLAGS_INIT, which for the Kotlin/Native
  #    toolchain would silently drop --target/--sysroot/--gcc-toolchain and
  #    fail with "'memory' file not found".
  #  - BoringSSL appends -ggdb to CMAKE_C_FLAGS unconditionally whatever the
  #    build type, tripling the size of the static archives. Per-config flags
  #    are applied after CMAKE_C_FLAGS, so -g0 here wins.
  #  - -ffunction-sections/-fdata-sections let --gc-sections drop what
  #    libtorrent never reaches.
  "-DCMAKE_C_FLAGS_RELEASE=-O3 -DNDEBUG -g0 -ffunction-sections -fdata-sections"
  "-DCMAKE_CXX_FLAGS_RELEASE=-O3 -DNDEBUG -g0 -ffunction-sections -fdata-sections"
)

# Configures, builds and installs one architecture into $1.
build_one() {
  local prefix="$1"; shift
  local builddir="$HERE/build_boringssl_$(basename "$prefix")"

  rm -rf "$builddir" "$prefix"

  echo "[boringssl] configuring -> $prefix"
  cmake -S "$SRC" -B "$builddir" -GNinja \
    "${COMMON_OPTS[@]}" \
    "$@"

  # Only the two static libraries are built, never `cmake --install`.
  # BoringSSL's install rule also covers the bssl command-line tool, which is
  # of no use here and fails to link against Kotlin/Native's glibc 2.19 sysroot
  # (pthread_setspecific lived in libpthread until glibc 2.34, and the tool
  # does not link Threads::Threads). Skipping it also saves building it six
  # times over.
  cmake --build "$builddir" --target crypto ssl --parallel "$JOBS" || {
    echo "[boringssl] build failed for $prefix; leaving $builddir for inspection" >&2
    return 1
  }

  # BoringSSL generates no headers, so the source tree's include/ is the whole
  # public interface. Laying it out as lib/ + include/ makes the prefix look
  # exactly like an OpenSSL install to find_package(OpenSSL).
  mkdir -p "$prefix/lib"
  cp "$builddir/libcrypto.a" "$builddir/libssl.a" "$prefix/lib/"
  cp -R "$SRC/include" "$prefix/include"

  rm -rf "$builddir"
}

case "$TARGET" in
  linux)
    build_one "$OUT"
    ;;

  linuxKonan)
    # Must match the compiler and sysroot Kotlin/Native links linuxX64 with,
    # for exactly the same reason libtorrent does.
    # shellcheck source=konan-toolchain.sh
    source "$HERE/konan-toolchain.sh"
    konan_toolchain_init

    build_one "$OUT" \
      "-DCMAKE_TOOLCHAIN_FILE=$HERE/cmake/konan-linux-x64.toolchain.cmake"
    ;;

  darwin)
    # Built one architecture at a time and lipo'd afterwards: BoringSSL selects
    # per-architecture assembly at configure time, so a single pass with two
    # values in CMAKE_OSX_ARCHITECTURES does not work.
    build_one "$OUT.x86_64" "-DCMAKE_OSX_ARCHITECTURES=x86_64"
    build_one "$OUT.arm64"  "-DCMAKE_OSX_ARCHITECTURES=arm64"

    mkdir -p "$OUT/lib"
    for lib in libssl libcrypto; do
      lipo -create "$OUT.x86_64/lib/$lib.a" "$OUT.arm64/lib/$lib.a" \
        -output "$OUT/lib/$lib.a"
    done
    cp -R "$OUT.arm64/include" "$OUT/include"
    rm -rf "$OUT.x86_64" "$OUT.arm64"
    ;;

  android-*)
    [[ -z "${ANDROID_NDK:-}" ]] && echo "Please set the ANDROID_NDK variable" && exit 1
    ABI="${TARGET#android-}"

    # The NDK's own toolchain file, exactly as for libtorrent -- the advantage
    # of a CMake-native dependency.
    build_one "$OUT" \
      "-DCMAKE_TOOLCHAIN_FILE=$ANDROID_NDK/build/cmake/android.toolchain.cmake" \
      "-DANDROID_ABI=$ABI" \
      "-DANDROID_PLATFORM=android-24"
    ;;

  ios|iosSimulatorArm64|iosX64)
    [[ "$(uname -s)" == "Darwin" ]] || { echo "iOS builds require macOS"; exit 1; }

    case "$TARGET" in
      ios)               SYSROOT=iphoneos;        ARCHS=arm64 ;;
      iosSimulatorArm64) SYSROOT=iphonesimulator; ARCHS=arm64 ;;
      iosX64)            SYSROOT=iphonesimulator; ARCHS=x86_64 ;;
    esac

    build_one "$OUT" \
      "-DCMAKE_SYSTEM_NAME=iOS" \
      "-DCMAKE_OSX_SYSROOT=$SYSROOT" \
      "-DCMAKE_OSX_ARCHITECTURES=$ARCHS" \
      "-DCMAKE_OSX_DEPLOYMENT_TARGET=${IOS_DEPLOYMENT_TARGET:-13.0}"
    ;;

  *)
    echo "Unknown TARGET=$TARGET"
    exit 1
    ;;
esac

[[ -f "$OUT/lib/libssl.a" && -f "$OUT/lib/libcrypto.a" ]] || {
  echo "[boringssl] build produced no static libraries in $OUT/lib"; exit 1;
}

# Remember which submodule commit this build came from (see the reuse check
# at the top).
[[ -n "$PINNED_COMMIT" ]] && echo "$PINNED_COMMIT" > "$STAMP_FILE"

echo "[boringssl] built $TARGET -> $OUT"
ls -la "$OUT/lib/"*.a
