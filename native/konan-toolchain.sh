#!/usr/bin/env bash
#
# Locates Kotlin/Native's bundled Linux toolchain and exports:
#
#   KONAN_LLVM_HOME       the LLVM bundle (clang, lld)
#   KONAN_GCC_TOOLCHAIN   the GCC/glibc tree providing the sysroot
#   KONAN_SYSROOT         that tree's sysroot
#
# Meant to be sourced, not executed. Both build.sh and build-boringssl.sh need
# this: anything that ends up inside a linuxX64 klib has to be compiled against
# Kotlin/Native's own sysroot rather than the host's -- see
# cmake/konan-linux-x64.toolchain.cmake for why.

konan_toolchain_init() {
  local konan_dir="${KONAN_DATA_DIR:-$HOME/.konan}/dependencies"

  if [[ ! -d "$konan_dir" ]]; then
    echo "No Kotlin/Native toolchain at $konan_dir." >&2
    echo "Run any Gradle Kotlin/Native task once so it downloads, then retry." >&2
    return 1
  fi

  # Several versions accumulate over time; take the newest of each.
  KONAN_LLVM_HOME="${KONAN_LLVM_HOME:-$(find "$konan_dir" -maxdepth 1 -type d \
    -name 'llvm-*-x86_64-linux-essentials-*' | sort -V | tail -1)}"
  KONAN_GCC_TOOLCHAIN="${KONAN_GCC_TOOLCHAIN:-$(find "$konan_dir" -maxdepth 1 -type d \
    -name 'x86_64-unknown-linux-gnu-gcc-*' | sort -V | tail -1)}"

  if [[ ! -x "$KONAN_LLVM_HOME/bin/clang" ]]; then
    echo "No clang under KONAN_LLVM_HOME=$KONAN_LLVM_HOME" >&2
    return 1
  fi

  KONAN_SYSROOT="$KONAN_GCC_TOOLCHAIN/x86_64-unknown-linux-gnu/sysroot"
  if [[ ! -d "$KONAN_SYSROOT" ]]; then
    echo "No sysroot at $KONAN_SYSROOT" >&2
    return 1
  fi

  export KONAN_LLVM_HOME KONAN_GCC_TOOLCHAIN KONAN_SYSROOT
  echo "[konan] $(basename "$KONAN_LLVM_HOME"), $(basename "$KONAN_GCC_TOOLCHAIN")" >&2
}
