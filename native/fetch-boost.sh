#!/usr/bin/env bash
#
# Resolves a Boost headers tree and prints its path on stdout.
#
# libtorrent >= 1.69 only needs Boost *headers*, so one tree serves every
# target, cross-compiles included.
#
# Resolution order:
#   1. $BOOST_ROOT, if it already points at a tree containing boost/version.hpp
#   2. a previously downloaded tree under native/deps/
#   3. a fresh download from archives.boost.io, verified against BOOST_SHA256
#
# Set LTKMP_ALLOW_SYSTEM_BOOST=1 to fall back to the system headers
# (/usr/include) instead of downloading. Faster, but less reproducible.
set -euo pipefail

BOOST_VERSION="${BOOST_VERSION:-1.85.0}"
BOOST_SHA256="${BOOST_SHA256:-be0d91732d5b0cc6fbb275c7939974457e79b54d6f07ce2e3dfdd68bef883b0b}"

BOOST_UNDERSCORE="${BOOST_VERSION//./_}"
DEPS_DIR="$(cd "$(dirname "$0")" && pwd)/deps"
TARBALL="$DEPS_DIR/boost_${BOOST_UNDERSCORE}.tar.gz"
EXTRACTED="$DEPS_DIR/boost_${BOOST_UNDERSCORE}"

log() { echo "[fetch-boost] $*" >&2; }

# 1. Caller-provided tree.
if [[ -n "${BOOST_ROOT:-}" && -f "$BOOST_ROOT/boost/version.hpp" ]]; then
  log "using BOOST_ROOT=$BOOST_ROOT"
  echo "$BOOST_ROOT"
  exit 0
fi

# 2. Previously extracted tree.
if [[ -f "$EXTRACTED/boost/version.hpp" ]]; then
  log "using cached $EXTRACTED"
  echo "$EXTRACTED"
  exit 0
fi

# 2b. Opt-in system headers.
if [[ "${LTKMP_ALLOW_SYSTEM_BOOST:-0}" == "1" && -f /usr/include/boost/version.hpp ]]; then
  log "using system Boost headers in /usr/include"
  echo "/usr/include"
  exit 0
fi

# 3. Download.
mkdir -p "$DEPS_DIR"
if [[ ! -f "$TARBALL" ]]; then
  URL="https://archives.boost.io/release/${BOOST_VERSION}/source/boost_${BOOST_UNDERSCORE}.tar.gz"
  log "downloading $URL"
  curl -fL --retry 3 -o "$TARBALL.part" "$URL"
  mv "$TARBALL.part" "$TARBALL"
fi

log "verifying checksum"
if command -v sha256sum >/dev/null 2>&1; then
  ACTUAL="$(sha256sum "$TARBALL" | cut -d' ' -f1)"
else
  ACTUAL="$(shasum -a 256 "$TARBALL" | cut -d' ' -f1)"
fi
if [[ "$ACTUAL" != "$BOOST_SHA256" ]]; then
  log "CHECKSUM MISMATCH for $TARBALL"
  log "  expected $BOOST_SHA256"
  log "  actual   $ACTUAL"
  rm -f "$TARBALL"
  exit 1
fi

log "extracting (headers only)"
rm -rf "$EXTRACTED.tmp"
mkdir -p "$EXTRACTED.tmp"
# Only the boost/ header tree is needed; skipping the rest saves ~1GB on disk.
tar -xzf "$TARBALL" -C "$EXTRACTED.tmp" --strip-components=1 "boost_${BOOST_UNDERSCORE}/boost"
mv "$EXTRACTED.tmp" "$EXTRACTED"

log "boost headers ready at $EXTRACTED"
echo "$EXTRACTED"
