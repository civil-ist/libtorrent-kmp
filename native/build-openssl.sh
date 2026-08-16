#!/usr/bin/env bash
#
# Cross-builds a static OpenSSL for one target.
#
# libtorrent needs OpenSSL for HTTPS trackers, HTTPS web seeds and SSL torrents.
# Neither Android nor iOS offers a linkable one -- Android's libssl.so has been
# outside the public NDK surface since API 24, and iOS ships Security.framework
# instead -- so it is built from source for every target rather than being
# enabled only where a system copy happens to exist.
#
# Required env:
#   TARGET  linux | linuxKonan | darwin | android-<abi> | ios | iosSimulatorArm64 | iosX64
#   ANDROID_NDK   (android targets only)
#
# Outputs native/openssl/$TARGET/{lib/libssl.a,lib/libcrypto.a,include/openssl/*}
set -euo pipefail

[[ -z "${TARGET:-}" ]] && echo "Please set the TARGET variable" && exit 1

cd "$(dirname "$0")"
HERE="$(pwd)"

OUT="$HERE/openssl/$TARGET"
STAMP_FILE="$OUT/.ltkmp-openssl"

SRC="$(bash ./fetch-openssl.sh)"

# A completed build is only reused for the exact source version and Configure
# invocation that produced it. Without this stamp, bumping OPENSSL_VERSION (or
# changing an option below) would silently keep linking the old binaries.
OSSL_MAJOR="$(sed -n 's/^MAJOR=//p' "$SRC/VERSION.dat" 2>/dev/null || true)"
OSSL_MINOR="$(sed -n 's/^MINOR=//p' "$SRC/VERSION.dat" 2>/dev/null || true)"
OSSL_PATCH="$(sed -n 's/^PATCH=//p' "$SRC/VERSION.dat" 2>/dev/null || true)"
if [[ -n "$OSSL_MAJOR" && -n "$OSSL_MINOR" && -n "$OSSL_PATCH" ]]; then
  OSSL_VER="$OSSL_MAJOR.$OSSL_MINOR.$OSSL_PATCH"
else
  # A caller-provided OPENSSL_SRC may not be a release tree; key the stamp on
  # its path so a different tree never reuses the cache.
  OSSL_VER="custom:$SRC"
fi

# $*: the Configure arguments that identify this build (target + options).
already_built() {
  [[ -f "$OUT/lib/libssl.a" && -f "$OUT/lib/libcrypto.a" ]] || return 1
  [[ "$(cat "$STAMP_FILE" 2>/dev/null)" == "$OSSL_VER $*" ]] || return 1
  echo "[openssl] $TARGET already built at $OUT ($OSSL_VER)"
}

record_stamp() { mkdir -p "$OUT" && echo "$OSSL_VER $*" > "$STAMP_FILE"; }

JOBS="$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 4)"

# no-shared    only static archives are linked into our artifacts
# no-apps      the openssl(1) command is not needed and dominates build time
# no-tests     likewise
# no-docs      avoids a perl/pod dependency for manpages we never install
# --libdir=lib keeps the layout identical everywhere (Linux defaults to lib64)
# The section flags let --gc-sections drop the large parts of libcrypto that
# libtorrent never reaches.
COMMON_OPTS=(no-shared no-apps no-tests no-docs --libdir=lib
             -ffunction-sections -fdata-sections)

# Builds one architecture into $1; remaining args go to Configure.
build_one() {
  local prefix="$1"; shift
  local builddir
  builddir="$HERE/build_openssl_$(basename "$prefix")_$$"

  rm -rf "$builddir" "$prefix"
  mkdir -p "$builddir"

  echo "[openssl] configuring $* -> $prefix"
  (
    cd "$builddir"
    perl "$SRC/Configure" "$@" \
      --prefix="$prefix" \
      --openssldir="$prefix/ssl" \
      "${COMMON_OPTS[@]}"

    # build_libs stops after libcrypto.a and libssl.a; install_dev then lays
    # down those plus the headers, including the ones Configure generates.
    make -j"$JOBS" build_libs
    make install_dev
  )

  rm -rf "$builddir"
}

case "$TARGET" in
  linux)
    if ! already_built linux-x86_64 "${COMMON_OPTS[@]}"; then
      build_one "$OUT" linux-x86_64
      record_stamp linux-x86_64 "${COMMON_OPTS[@]}"
    fi
    ;;

  linuxKonan)
    # Must match the compiler and sysroot Kotlin/Native links linuxX64 with,
    # for exactly the same reason libtorrent does.
    # shellcheck source=konan-toolchain.sh
    source "$HERE/konan-toolchain.sh"
    konan_toolchain_init

    # Configure treats any argument starting with '-' as a compiler flag and
    # appends it, which is how the sysroot reaches both compile and link steps.
    # The toolchain paths embed the K/N toolchain version, so a Kotlin/Native
    # upgrade changes the stamp and forces a rebuild.
    KONAN_ARGS=(linux-x86_64
      CC="$KONAN_LLVM_HOME/bin/clang"
      --target=x86_64-unknown-linux-gnu
      --sysroot="$KONAN_SYSROOT"
      --gcc-toolchain="$KONAN_GCC_TOOLCHAIN")
    if ! already_built "${KONAN_ARGS[@]}" "${COMMON_OPTS[@]}"; then
      build_one "$OUT" "${KONAN_ARGS[@]}"
      record_stamp "${KONAN_ARGS[@]}" "${COMMON_OPTS[@]}"
    fi
    ;;

  darwin)
    # OpenSSL builds one architecture at a time, so the universal archive that
    # goes in the JVM jar is assembled with lipo afterwards.
    if ! already_built darwin64-x86_64-cc darwin64-arm64-cc "${COMMON_OPTS[@]}"; then
      build_one "$OUT.x86_64" darwin64-x86_64-cc
      build_one "$OUT.arm64"  darwin64-arm64-cc

      mkdir -p "$OUT/lib"
      for lib in libssl libcrypto; do
        lipo -create \
          "$OUT.x86_64/lib/$lib.a" \
          "$OUT.arm64/lib/$lib.a" \
          -output "$OUT/lib/$lib.a"
      done
      # The headers are architecture-independent apart from a handful of sizes,
      # which match between the two 64-bit Apple targets.
      cp -R "$OUT.arm64/include" "$OUT/include"
      rm -rf "$OUT.x86_64" "$OUT.arm64"
      record_stamp darwin64-x86_64-cc darwin64-arm64-cc "${COMMON_OPTS[@]}"
    fi
    ;;

  android-*)
    ABI="${TARGET#android-}"

    case "$ABI" in
      arm64-v8a)   OSSL_TARGET=android-arm64 ;;
      armeabi-v7a) OSSL_TARGET=android-arm ;;
      x86_64)      OSSL_TARGET=android-x86_64 ;;
      x86)         OSSL_TARGET=android-x86 ;;
      *) echo "Unknown Android ABI $ABI"; exit 1 ;;
    esac

    # Must match ANDROID_PLATFORM in build-android.sh.
    ANDROID_ARGS=("$OSSL_TARGET" -D__ANDROID_API__=24)
    if ! already_built "${ANDROID_ARGS[@]}" "${COMMON_OPTS[@]}"; then
      [[ -z "${ANDROID_NDK:-}" ]] && echo "Please set the ANDROID_NDK variable" && exit 1

      case "$(uname -s)" in
        Linux)  HOST_TAG=linux-x86_64 ;;
        Darwin) HOST_TAG=darwin-x86_64 ;;
        *) echo "Unsupported host $(uname -s)"; exit 1 ;;
      esac

      # OpenSSL's android-* targets find the compilers by looking for the NDK's
      # llvm toolchain on PATH, with ANDROID_NDK_ROOT naming the NDK.
      export ANDROID_NDK_ROOT="$ANDROID_NDK"
      export PATH="$ANDROID_NDK/toolchains/llvm/prebuilt/$HOST_TAG/bin:$PATH"

      build_one "$OUT" "${ANDROID_ARGS[@]}"
      record_stamp "${ANDROID_ARGS[@]}" "${COMMON_OPTS[@]}"
    fi
    ;;

  ios)
    [[ "$(uname -s)" == "Darwin" ]] || { echo "iOS builds require macOS"; exit 1; }
    IOS_ARGS=(ios64-xcrun -mios-version-min="${IOS_DEPLOYMENT_TARGET:-13.0}")
    if ! already_built "${IOS_ARGS[@]}" "${COMMON_OPTS[@]}"; then
      build_one "$OUT" "${IOS_ARGS[@]}"
      record_stamp "${IOS_ARGS[@]}" "${COMMON_OPTS[@]}"
    fi
    ;;

  iosSimulatorArm64)
    [[ "$(uname -s)" == "Darwin" ]] || { echo "iOS builds require macOS"; exit 1; }
    IOS_ARGS=(iossimulator-xcrun -arch arm64
      -mios-simulator-version-min="${IOS_DEPLOYMENT_TARGET:-13.0}")
    if ! already_built "${IOS_ARGS[@]}" "${COMMON_OPTS[@]}"; then
      build_one "$OUT" "${IOS_ARGS[@]}"
      record_stamp "${IOS_ARGS[@]}" "${COMMON_OPTS[@]}"
    fi
    ;;

  iosX64)
    [[ "$(uname -s)" == "Darwin" ]] || { echo "iOS builds require macOS"; exit 1; }
    IOS_ARGS=(iossimulator-xcrun -arch x86_64
      -mios-simulator-version-min="${IOS_DEPLOYMENT_TARGET:-13.0}")
    if ! already_built "${IOS_ARGS[@]}" "${COMMON_OPTS[@]}"; then
      build_one "$OUT" "${IOS_ARGS[@]}"
      record_stamp "${IOS_ARGS[@]}" "${COMMON_OPTS[@]}"
    fi
    ;;

  *)
    echo "Unknown TARGET=$TARGET"
    exit 1
    ;;
esac

[[ -f "$OUT/lib/libssl.a" && -f "$OUT/lib/libcrypto.a" ]] || {
  echo "[openssl] build produced no static libraries in $OUT/lib"; exit 1;
}

echo "[openssl] $TARGET ready at $OUT ($OSSL_VER)"
ls -la "$OUT/lib/"*.a
