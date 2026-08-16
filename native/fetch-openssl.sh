#!/usr/bin/env bash
#
# Unpacks the OpenSSL source tree and prints its path on stdout.
#
# OpenSSL is fetched as a release tarball rather than added as a submodule: the
# git repository carries ~500MB of history for what is a single pinned release,
# which every contributor would then clone. The tarball is verified against a
# pinned SHA-256, so the result is equally reproducible.
#
# Resolution order:
#   1. $OPENSSL_SRC, if it already points at an unpacked tree
#   2. a previously unpacked tree under native/deps/
#   3. a fresh download from github.com/openssl/openssl, checksum-verified
set -euo pipefail

OPENSSL_VERSION="${OPENSSL_VERSION:-3.5.7}"
OPENSSL_SHA256="${OPENSSL_SHA256:-a8c0d28a529ca480f9f36cf5792e2cd21984552a3c8e4aa11a24aa31aeac98e8}"

DEPS_DIR="$(cd "$(dirname "$0")" && pwd)/deps"
TARBALL="$DEPS_DIR/openssl-${OPENSSL_VERSION}.tar.gz"
EXTRACTED="$DEPS_DIR/openssl-${OPENSSL_VERSION}"

log() { echo "[fetch-openssl] $*" >&2; }

if [[ -n "${OPENSSL_SRC:-}" && -f "$OPENSSL_SRC/Configure" ]]; then
  log "using OPENSSL_SRC=$OPENSSL_SRC"
  echo "$OPENSSL_SRC"
  exit 0
fi

if [[ -f "$EXTRACTED/Configure" ]]; then
  log "using cached $EXTRACTED"
  echo "$EXTRACTED"
  exit 0
fi

mkdir -p "$DEPS_DIR"
if [[ ! -f "$TARBALL" ]]; then
  URL="https://github.com/openssl/openssl/releases/download/openssl-${OPENSSL_VERSION}/openssl-${OPENSSL_VERSION}.tar.gz"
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
if [[ "$ACTUAL" != "$OPENSSL_SHA256" ]]; then
  log "CHECKSUM MISMATCH for $TARBALL"
  log "  expected $OPENSSL_SHA256"
  log "  actual   $ACTUAL"
  rm -f "$TARBALL"
  exit 1
fi

log "extracting"
rm -rf "$EXTRACTED.tmp"
mkdir -p "$EXTRACTED.tmp"
tar -xzf "$TARBALL" -C "$EXTRACTED.tmp" --strip-components=1
mv "$EXTRACTED.tmp" "$EXTRACTED"

log "openssl source ready at $EXTRACTED"
echo "$EXTRACTED"
