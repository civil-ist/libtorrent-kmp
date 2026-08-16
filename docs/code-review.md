# Code review — libtorrent-kmp

Review date: 2026-08-16. Scope: the whole wrapper — the C ABI shim and JNI
bridge (`native/c/`), the Kotlin API and its platform actuals (`library/src/`),
the binding generator (`tools/gen_bindings.py`), build scripts, Gradle/CI
wiring, tests, and README claims. Findings were cross-checked on both sides of
every boundary they involve; the ones marked ✔ were additionally re-verified by
hand during consolidation.

## Verdict

**No blocking findings.** No memory-corruption, double-free, or leak path was
found that is reachable from the public API; ownership rules across the C/JNI
boundary are consistent, C++ exceptions are fully contained by the `guard`
wrappers, and alerts really are deep-copied at pop time as the README claims.
The generated JNI/cinterop/Kotlin layers are byte-identical to the generator's
output, and the hand-mirrored field enums match `libtorrent_c.h` exactly.

There are, however, **four MAJOR findings** — semantic bugs and one systemic
build-caching flaw — that should be fixed before the next release.

---

## Major findings

### M1. `InfoHash` equality is non-transitive and inconsistent with `hashCode` ✔

`library/src/commonMain/kotlin/ac/cinema/libtorrent/Types.kt:35-50`

`equals` returns true when *either* component matches, so for a hybrid torrent
`H(v1,v2)`, a v1-only `A(v1)` and a v2-only `B(v2)`: `H == A`, `H == B`, but
`A != B` — equality is not transitive. Worse, `hashCode` keys off `v1 ?: v2`,
so `H` and `A` land in one bucket while `B` lands in another:
`setOf(H).contains(B)` is `false` even though `H == B`. Any `HashMap`/
`HashSet`/`distinct()` keyed by `InfoHash` can silently drop or duplicate
torrents.

Fix: base both `equals` and `hashCode` on the same canonical component (e.g.
`best`, matching libtorrent's `get_best()`), or require all present components
to match.

### M2. `SessionSettings.announceInterval` is wired to the wrong setting ✔

`library/src/commonMain/kotlin/ac/cinema/libtorrent/SessionSettings.kt:143-146`

The property is documented as "How often, in seconds, libtorrent re-announces
to trackers" but reads/writes `"tracker_completion_timeout"` — the timeout for
a tracker *request* to complete, an unrelated knob. (libtorrent has no
announce-interval setting; trackers dictate it.) Callers setting
`announceInterval` silently change an unrelated timeout.

Fix: delete the property, or rename it `trackerCompletionTimeout` and correct
the doc.

### M3. `Session.restore(state, overrides)` discards all persisted settings ✔

`library/src/commonMain/kotlin/ac/cinema/libtorrent/Session.kt:286-301` vs
`native/c/src/libtorrent_c.cpp:330-333`

The Kotlin doc (and the C header comment) promise overrides are "applied on
top of the restored state". The shim actually does
`params.settings = overrides->pack` — wholesale replacement. Since
`SessionSettings` packs start from libtorrent defaults, every persisted
setting (rate limits, listen interfaces, DHT config…) is silently reset to
default whenever `overrides` is passed.

Fix: merge explicitly-set override values onto `params.settings` in the shim,
or change both docs to say settings are fully replaced.

### M4. `Alert.ReadPiece.data` is never `null` on failure, contradicting its contract ✔

`library/src/commonMain/kotlin/ac/cinema/libtorrent/Alert.kt:254-261`,
`native/c/src/libtorrent_c.cpp:124-135`

The doc says "The piece contents, or `null` when the read failed." On failure
the shim leaves the blob empty, and `dup_buffer` deliberately returns a
non-NULL 0-length allocation for empty input (the `malloc(0)` comment), so
both the JNI and Kotlin/Native paths yield an **empty `ByteArray`**, not null.
A caller relying on `data == null` to detect failure proceeds with empty data.
The same dead-null pattern exists in `Alert.SaveResumeData`
(`?: ByteArray(0)`, `Alert.kt:660`).

Fix: return `null` when `errorCode != 0` (or when the blob is empty), or
correct the docs.

### M5. Attacker-controlled, non-UTF-8 metadata is passed to `NewStringUTF` (UB on Android)

`native/c/src/libtorrent_jni.cpp:22-33` (`take_string`/`borrow_string`)

Torrent names, comments, file paths, tracker messages and alert text are
attacker-controlled byte strings; libtorrent does not guarantee valid UTF-8.
`NewStringUTF` on invalid modified UTF-8 is undefined behavior per the JNI
spec — ART aborts under CheckJNI and mangles/rejects input otherwise. Embedded
NULs (preserved by the shim's `dup_string`) silently truncate the string at
`NewStringUTF`. Inbound strings suffer the mirror problem: `GetStringUTFChars`
produces CESU-8, so a `savePath` containing astral characters reaches
libtorrent corrupted. The Kotlin/Native side (`toKString`) does proper UTF-8
and is fine.

Fix: pass metadata as `jbyteArray` and decode in Kotlin with replacement
semantics (or sanitize/validate in `take_string`); encode inbound strings as
real UTF-8.

### M6. Submodule bumps do not invalidate any build — stale libtorrent/BoringSSL shipped silently

- `native/build.gradle.kts:72-78, 108-114, 134-139, 175-180`: every native
  `Exec` task's `inputs` cover the shell scripts, `CMakeLists.txt` and
  `native/c/` only — the `libtorrent/` and `boringssl/` submodule sources are
  not inputs. After `git submodule update`, Gradle can report the build
  UP-TO-DATE and skip it.
- `native/build-boringssl.sh:39-42`: a completed build is reused whenever
  `lib/libssl.a` exists, regardless of the pinned commit.
- `.github/workflows/build.yml:43,54,103,113`: CI cache keys hash
  `.gitmodules`, which contains only URLs — the pinned commit lives in the
  gitlink, so bumping a submodule changes no cache key.

Worst case: a BoringSSL (TLS stack) security update is pinned in the submodule
but the released artifacts still contain the old code, with no signal anywhere.

Fix: record `git submodule status` (or `git ls-tree HEAD native/libtorrent
native/boringssl`) into a stamp file, add it as a Gradle task input and to the
CI cache keys, and have `build-boringssl.sh` store/compare the commit next to
each `boringssl-build/$TARGET`.

---

## Minor findings

Native shim / JNI:

- `sessionFindTorrent` reads 20 bytes from an unchecked array
  (`native/c/src/libtorrent_jni.cpp:308-312` → `libtorrent_c.cpp:482`); the
  `sha1_hash` ctor `memcpy`s unconditionally. Currently unreachable because
  `InfoHash`'s init enforces the size (`Types.kt:19-20`), but the boundary
  itself is fragile — emit `require(infoHash.size == 20)` in the generator.
- Settings setters pass an unchecked id into asserting libtorrent code
  (`libtorrent_c.cpp:268-302`; `TORRENT_ASSERT` in
  `settings_pack.cpp:701-717`): a type-mismatched id is a no-op in release but
  **aborts the process** in assert-enabled builds. Validate against
  `lt_setting_type()` first.
- Out-of-range priorities wrap modulo 256
  (`libtorrent_c.cpp:729-730, 1246-1247, 1267, 1291-1292`); clamp or reject.
- `LT_ALERT_DHT_STATS` is a mapped kind (`libtorrent_c.cpp:1660`) but
  `capture()` has no case for it — its payload is silently dropped.
- Header says `lt_session_pop_alerts` "never returns NULL"
  (`libtorrent_c.h:593-595`) but the `nothrow new` path can
  (`libtorrent_c.cpp:1970-1971`); harmless (Kotlin handles 0) — fix the comment.
- `lt_session_destroy` vs a concurrent `wait_for_alert`/`pop_alerts` is a UAF
  inside libtorrent (`libtorrent_c.cpp:340-346`); document that callers must
  quiesce other threads before destroy.

Kotlin layer:

- `TorrentStatus.distributedCopies`: the shim encodes "unknown" as `-1` in the
  ppm field; Kotlin divides unconditionally, yielding `-0.000001f` instead of
  the documented `-1f` (`TorrentStatus.kt:81-82, 247`).
- Missing field-count guards in `TorrentHandle.peerListGetFields` and
  `Alert.read` (`TorrentHandle.kt:79-97`, `Alert.kt:608-645`) — a failed shim
  call yields `ArrayIndexOutOfBoundsException` instead of a meaningful error.
  `TorrentStatus.read` already has the right `check(f.size >= N)` pattern.
- `Alert.readStatuses` calls `TorrentStatus.read(st)` before null-checking
  `st` (`Alert.kt:710-718`); a NULL from `lt_alert_status_at` would crash the
  VM. Skip zero pointers first.
- No index validation on `TorrentHandle` piece/file APIs (negative indices
  pass into `file_index_t`/`piece_index_t`); release-build libtorrent bounds-
  checks, but assert builds abort, and `AddTorrentParams.setFilePriority` does
  validate — inconsistent.
- `close()` is not race-safe (read-check-zero-destroy on a plain `var` in all
  four handle classes); two racing closes can double-free. The docs disclaim
  racing close, but an atomic/synchronized close would make double-close safe.
- Captured-but-unexposed alert data: `peer_disconnected_alert`'s `op`/`reason`
  are captured by the shim but not surfaced on `Alert.PeerDisconnected`;
  `Alert.ListenFailed.listenInterface` overloads the `name` string field,
  making `Alert.torrentName`'s doc wrong for that alert.
- `LibtorrentLoader` (`jvmMain`): an `UnsatisfiedLinkError` from
  `System.load` skips `extracted.delete()`, leaving multi-MB copies in tmp
  (`LibtorrentLoader.kt:71-76`).
- Generated K/N `bytes` marshalling: an empty non-null `ByteArray` throws
  `IndexOutOfBoundsException` at `addressOf(0)` (`gen_bindings.py:382-385`),
  so e.g. `Session.restore(byteArrayOf())` fails with an unrelated exception
  instead of the shim's error. The JNI side handles empty arrays correctly.

Build / codegen / CI / tests:

- Publish workflow (`publish.yml`) runs **no tests** and never checks the tag
  against the hardcoded `version = "0.1.0"` in `library/build.gradle.kts:12`;
  `workflow_dispatch` allows publishing any unverified ref. Add a
  tag↔version check and a test gate.
- Dead `iosX64` slice built on every macOS run: `native/build.gradle.kts:19`,
  `libtorrent.def:31-32` and `publish.yml:86` all reference it, but
  `library/build.gradle.kts:85-95` declares no `iosX64` target — a full
  BoringSSL+libtorrent compile produces an artifact nothing consumes.
- Toolchain-stamp logic exists only in `build.sh` and ignores the compiler
  identity (`native/build.sh:81-86`); the Android/iOS scripts have none, so an
  NDK change hits CMake's "compiler changed" hard error instead of a
  reconfigure.
- `fetch-boost.sh:35-39` trusts a previously extracted tree without
  re-verifying the hash; the tarball path is verified, but CI caches
  `native/deps` wholesale. Store the verified hash alongside the extraction.
- `gen_bindings.py` has no `--check` mode (CI regenerates and `git diff`s,
  which works); `parse_header` matches params with `([^)]*)` and would
  silently mis-parse a future signature containing `)`; assert every SPEC
  entry resolved with the expected arity.
- `TempDir.native.kt:9-15` uses a fixed shared world-visible path
  (`$TMPDIR/libtorrent-kmp-test`, 0755, never cleaned) where the JVM actual
  uses `createTempDirectory` + `deleteOnExit`; use `mkdtemp`.
- CI cache keys miss `native/cmake/**`; no Gradle wrapper-validation step in
  either workflow; publish artifact verification checks directories, not the
  concrete artifact files, and has no `concurrency` guard against racing
  releases.

---

## Verified clean (checked, no issue found)

- **Ownership**: every `lt_*_create/from/at` pairs with the matching destroy;
  `torrent_info` sharing uses `shared_ptr`/`const_pointer_cast`; no
  double-free or leak path found. `Session.open`/`restore` ownership transfer
  via `release()` is correct and leak-free; the shim copies the settings pack.
- **Exception safety**: every C entry point goes through `guard`/`guard_void`;
  per-alert `capture()` is additionally wrapped so one bad alert can't sink a
  batch.
- **Alerts are deep-copied at pop time** — the README's central safety claim
  is accurate (strings, blobs, statuses, counters all materialized in
  `capture()`; `Session.kt:174-189` copies before destroying the queue).
- **JNI discipline**: `GetStringUTFChars`/`ReleaseStringUTFChars` and
  `GetByteArrayElements`/`ReleaseByteArrayElements(JNI_ABORT)` are RAII-paired
  everywhere; NULL/OOM returns tolerated; no local-ref-table leaks;
  `take_buffer` frees the shim buffer even when `NewByteArray` fails.
- **Hand-mirrored enums**: `lt_status_field` (0..51), `lt_peer_field`
  (incl. the intentional CONNECTION_TYPE=9 skip), `lt_alert_field`,
  `lt_alert_string`, all 59 `lt_alert_kind` values, `TorrentFlags` and
  `AlertCategory` bit positions — all match `libtorrent_c.h` and the vendored
  libtorrent 2.0.11 headers exactly. No drift.
- **Thread-local error state** is cleared at entry of every guarded call and
  read on the same thread; `pop_alerts`/`wait_for_alert` are mutex-protected
  in libtorrent.
- **Codegen**: `tools/gen_bindings.py` output is byte-identical to all five
  committed generated files; the CI drift gate is real and effective.
- **Dependency pinning**: Boost 1.85.0 SHA-256 in `native/fetch-boost.sh:18`
  matches the official boost.org hash and the cached tarball; download is
  HTTPS + pinned hash + atomic rename; no `curl|sh` anywhere.
- **CI runs the tests** (Linux: `jvmTest`+`linuxX64Test` via `build`; macOS:
  `jvmTest` + `iosSimulatorArm64Test`); test→native task wiring is sound;
  README's "31 tests each" claim matches the suite. Publish wiring (two-host
  assembly, in-memory signing, `--no-configuration-cache` scoping) is as
  documented.

## Summary

The library is well above average for a binding of this complexity: the
single-spec generator eliminates binding drift, the C shim is disciplined
about ownership and exceptions, and the safety claims in the README hold up
under scrutiny. Nothing found blocks use as-is. The fixes that matter most
before a wider release are the four semantic bugs (M1–M4), the JNI string
handling (M5), and — most systemically — the submodule/stale-binary
invalidation gap (M6), because that one can silently defeat a future security
update of the vendored TLS stack.
