#!/usr/bin/env bash
#
# usage: merge-archives.sh <output.a> <input1.a> [input2.a ...]
#
# Kotlin/Native's cinterop links a single static library per `staticLibraries`
# entry, so libtorrent and the C shim have to be flattened into one archive.
# Object files from different archives can share a basename (libtorrent has
# several), so each input is unpacked into its own directory before repacking.
set -euo pipefail

OUT="$1"; shift
[[ $# -ge 1 ]] || { echo "merge-archives.sh: need at least one input archive" >&2; exit 1; }

OUT="$(cd "$(dirname "$OUT")" && pwd)/$(basename "$OUT")"

# macOS/iOS: libtool handles this natively and preserves fat (multi-arch) inputs.
if [[ "$(uname -s)" == "Darwin" ]]; then
  rm -f "$OUT"
  libtool -static -o "$OUT" "$@"
  echo "[merge-archives] wrote $OUT"
  exit 0
fi

AR="${AR:-ar}"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

i=0
for archive in "$@"; do
  [[ -f "$archive" ]] || { echo "merge-archives.sh: missing $archive" >&2; exit 1; }
  archive="$(cd "$(dirname "$archive")" && pwd)/$(basename "$archive")"
  i=$((i + 1))
  mkdir -p "$WORK/$i"
  if [[ -z "$("$AR" t "$archive" | sort | uniq -d)" ]]; then
    ( cd "$WORK/$i" && "$AR" x "$archive" )
  else
    # One archive can hold two members with the same name -- libdatachannel has
    # src/channel.cpp and src/impl/channel.cpp, among others -- and a plain
    # `ar x` keeps only the last. Extract each occurrence by its count (GNU ar's
    # N modifier) under a name of its own.
    (
      cd "$WORK/$i"
      declare -A seen=()
      while IFS= read -r member; do
        n=$(( ${seen[$member]:-0} + 1 ))
        seen[$member]=$n
        "$AR" xN "$n" "$archive" "$member"
        mv "$member" "$n-$member"
      done < <("$AR" t "$archive")
    )
  fi
done

rm -f "$OUT"
# Repack in chunks: libtorrent alone is ~400 objects and a single argv can
# exceed the limit on some systems.
find "$WORK" -name '*.o' -print0 | xargs -0 -n 100 "$AR" qc "$OUT"
"${RANLIB:-ranlib}" "$OUT"

echo "[merge-archives] wrote $OUT ($("$AR" t "$OUT" | wc -l) objects)"
