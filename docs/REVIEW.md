# Code Review — libtorrent-kmp

- **Date:** 2026-08-16
- **Scope:** full repository — Kotlin layer (`library/src/`), C ABI shim + JNI bridge + generator (`native/c/`, `tools/gen_bindings.py`), build/packaging/CI (`*.gradle.kts`, `native/*.sh`, `native/CMakeLists.txt`, `.github/workflows/`)
- **libtorrent submodule:** pinned at `v2.0.11` (`9d7443f4`)
- **Method:** three parallel deep-dives (Kotlin layer; C shim/JNI/generator; build/supply-chain/CI), with key findings independently re-verified against the sources before inclusion. Enum tables were diffed against the libtorrent submodule headers; the checked-in generated bindings were confirmed byte-identical to a fresh generator run; pinned Boost/OpenSSL tarballs were confirmed to match their pinned SHA-256s.

## Verdict

The library is well engineered. The central design decisions — a hand-written C ABI shim as the single source of truth, generated bindings that cannot drift, alerts deep-copied at pop time, and a pull-only (no callback) threading model — are sound and correctly implemented. Exception containment at the C/C++ boundary is complete, ownership discipline is consistent across all three platforms, and the build supply chain verifies its downloads properly.

**No memory-corruption, crash, or leak reachable through correct consumer usage was found.** There is, however, **one release-blocking finding** (shipped binaries contain an OpenSSL with known, client-reachable CVEs) and a cluster of major findings around string encoding on JVM/Android, misleading defaults, and build-cache invalidation gaps that can silently keep vulnerable or stale native code in published artifacts.

---

## Blocking findings

### B1. Shipped binaries statically link OpenSSL 3.5.4, which has known, client-reachable CVEs

`native/fetch-openssl.sh:16` pins `OPENSSL_VERSION=3.5.4` (released 2025-09-30). Since then, 3.5.5 (2026-01-27), 3.5.6 (2026-04-07) and 3.5.7 (2026-06-09) shipped with security advisories — including CVE-2025-66199 (TLS 1.3 CompressedCertificate excessive memory allocation, triggerable by a malicious **server** against a **client**, which is exactly libtorrent's HTTPS-tracker usage), CVE-2025-15467 (CMS stack buffer overflow) and CVE-2026-28387 (DANE client UAF). OpenSSL is statically linked into every shipped `.so`/klib/AAR, so every consumer inherits these vulnerabilities. The 3.5 line is LTS until 2030, so the fix is a patch bump to 3.5.7+, not a major upgrade.

**This blocks the next release.** Note it interacts badly with findings M7/M8 below: with the current Gradle input declarations and the OpenSSL "already built" short-circuit, bumping the version alone may not actually rebuild the library in a warm checkout — the fix must land together with the cache-invalidation fixes.

---

## Major findings

### Kotlin layer

**M1. JNI string marshalling uses modified UTF-8 — data corruption on JVM/Android, divergence from K/N.**
`native/c/src/libtorrent_jni.cpp:25` (`NewStringUTF`) and `:68` (`GetStringUTFChars`) use modified UTF-8 (CESU-8), while libtorrent hands the shim ordinary UTF-8 (`std::string` names, paths, comments). Incoming: any non-BMP character (emoji in torrent names are common) is invalid MUTF-8 and is silently mangled; under Android's CheckJNI it can abort the process; embedded `U+0000` truncates. Outgoing is worse: a `savePath` or `renameFile` name containing non-BMP characters is written to disk in corrupted CESU-8 form. The K/N side (`Native.native.kt:16`) decodes proper UTF-8, so the same torrent reports different names per platform. Fix: transfer bytes and convert to/from real UTF-8 explicitly. No test exercises non-ASCII strings.

**M2. `SessionSettings.announceInterval` reads/writes the wrong setting.**
`library/src/commonMain/kotlin/ac/cinema/libtorrent/SessionSettings.kt:144-146` maps the property documented as "how often libtorrent re-announces to trackers" to `"tracker_completion_timeout"` — the timeout for a tracker *request to complete*, not an announce interval (which is dictated by tracker replies). Verified against the shim and libtorrent. Every consumer who sets it changes tracker failure timing instead. Rename/re-document or remove.

**M3. Documented "defaults" don't match libtorrent's actual defaults — naïve usage adds paused torrents and a near-silent alert stream.**
Verified against the submodule:

- `Types.kt:250` declares `TorrentFlags.Default = UpdateSubscribe or AutoManaged or ApplyIpFilter` with a comment calling it libtorrent's default set. The real `torrent_flags::default_flags` (`native/libtorrent/include/libtorrent/torrent_flags.hpp:313`) additionally includes `paused` and `need_save_resume`. The shim only calls `lt_add_params_set_flags` if the caller sets `flags` (`libtorrent_c.cpp:619-622`), so a consumer who follows the README quickstart (`AddTorrentParams.fromMagnet(uri)` → `addTorrent`) and never touches `flags` gets a **paused torrent that never downloads**. The tests never catch this because they always set flags explicitly.
- `Types.kt:320` declares `AlertCategory.Default = Error or Status` as "libtorrent's default". The real default is `error_notification` only (`native/libtorrent/src/settings_pack.cpp:365`). A consumer pumping `popAlerts()` per the `Session` KDoc example with default settings never sees `TorrentAdded`/`TorrentFinished`/`StateUpdate`.

Either align the constants and KDoc with reality, or have the shim/session apply the Kotlin-documented defaults explicitly.

### C shim / JNI

**M4. `lt_session_create_from_state` contradicts its contract — overrides discard restored settings.**
`libtorrent_c.h:181-182` says override values "are applied on top of the restored state"; the implementation (`libtorrent_c.cpp:330-333`) does `params.settings = overrides->pack;`, wholesale replacing the settings restored from the saved state. Since `lt_settings` starts from `default_settings()`, any tuned settings persisted in the session state are silently discarded whenever overrides are passed. Needs merge semantics or a doc fix.

**M5. Unvalidated file index reaches an out-of-bounds write via `rename_file`.**
The shim bounds-checks some lookups (`tracker_url`, `web_seed_url`, `peer_list`, `alert_status_at`) but not `lt_torrent_rename_file` (`libtorrent_c.cpp:1118-1122`). The call chain ends in `file_storage::rename_file` → `m_files[index]`, guarded only by `TORRENT_ASSERT_PRECOND` — compiled out in release builds (`native/libtorrent/src/file_storage.cpp:405-406`). A bad `fileIndex` through the public `TorrentHandle.renameFile` is an OOB vector access in production. The Kotlin layer does not validate the index. Add bounds checks in the shim for all index-taking entry points (`rename_file`, `set_piece_deadline`, `have_piece`, …).

**M6. `publish.yml`'s pre-publish verification checks that directories exist, not binaries.**
`.github/workflows/publish.yml:83-93` does `[ ! -d "native/build/$d" ]`. The staging tasks deliberately only *warn* on missing files (`library/build.gradle.kts:188-194, 262-269`), so this workflow step is the sole hard gate before `publishToMavenCentral` — and a partially populated artifact download passes it. Check the actual files (`libtorrent_kmp.a` per klib target, `libtorrent_kmp_jni.so|.dylib` per JVM target, one `.so` per Android ABI).

**M7. `:native` Gradle tasks under-declare inputs → stale native binaries after version/TLS changes.**
`native/build.gradle.kts:72-78` (and the sibling tasks at `:107-113`, `:134-138`, `:175-180`) declare inputs of only `build.sh`, `merge-archives.sh`, `CMakeLists.txt`, the Konan toolchain file, and `c/`. Missing: `native/libtorrent/` (the bulk of the compiled code — a submodule bump leaves every task UP-TO-DATE), `fetch-boost.sh`/`fetch-openssl.sh`/`build-openssl.sh`/`konan-toolchain.sh`, and behavior-changing environment (`LTKMP_USE_OPENSSL`, `BOOST_VERSION`, `OPENSSL_VERSION`, `ANDROID_NDK`). The toolchain/TLS stamp in `native/build.sh:81-89` only helps if the script runs; with unchanged declared inputs Gradle skips the Exec task entirely. Consequence: bump the submodule or flip `LTKMP_USE_OPENSSL` in a warm checkout and you silently ship the previous configuration — contradicting the README's "change has to start from scratch" promise.

**M8. `build-openssl.sh`'s "already built" short-circuit ignores version and Configure options.**
`native/build-openssl.sh:27-30`: if `native/openssl/$TARGET/lib/libssl.a` + `libcrypto.a` exist, it exits 0 — no version/options stamp. Bump `OPENSSL_VERSION` (e.g. to fix B1) and the fetch script unpacks the new source, then the old binary is reused and linked anyway in any warm local/release-adjacent build. Add a stamp file recording `$OPENSSL_VERSION` + configure flags, like `build.sh`'s `.ltkmp-toolchain`.

---

## Minor findings

### Kotlin layer

1. **Empty `ByteArray` inputs crash on K/N only.** `Native.native.kt:83-85, 184-186, 192-194, 525-527`: `pin().addressOf(0)` on an empty array throws `IndexOutOfBoundsException` before reaching native code, so `Session.restore(ByteArray(0))`, `AddParams.fromTorrentBytes(ByteArray(0))`, `setFilePriorities(emptyList())` fail with an unexpected exception type on K/N while JVM produces a proper `LibtorrentException`. Untested (malformed-input tests use 4-byte arrays).
2. **`InfoHash` violates the `equals`/`hashCode` contract.** `Types.kt:35-50`: a hybrid `InfoHash(v1, v2)` and a v2-only `InfoHash(null, v2)` with equal v2 compare equal, but `hashCode()` keys off `v1 ?: v2`, so equal objects land in different buckets; cross-component matching also makes `equals` non-transitive. Breaks `HashMap`/`HashSet` with mixed v1/v2 views of the same torrent.
3. **`close()` is not atomic.** `Session.kt:255-261` (same shape in `TorrentHandle.kt:362-367`, `SessionSettings.kt:148-153`, `AddTorrentParams.kt:162-167`): two threads racing `close()` both call the native destroy on the same pointer → double-free. The KDoc does document that close must not race other calls, but an `AtomicLong`/CAS would remove a genuinely sharp edge for Android-lifecycle consumers. Single-threaded use-after-close and double-close are handled correctly.
4. **Stale `hasSsl` documentation.** `Libtorrent.kt:19-26` still says prebuilt binaries ship without TLS; the build has produced TLS everywhere since `98d240f` and the test suite asserts it.
5. **`distributed_copies` sentinel mangled.** The shim's −1 sentinel for "unknown" (`libtorrent_c.cpp:1420-1422`) is divided by 1e6 in `TorrentStatus.kt:247`, yielding −0.000001 instead of the documented −1.

### C shim / JNI

6. **`lt_session_find_torrent` reads 20 bytes from a length-less buffer.** `libtorrent_c.cpp:482` + `gen_bindings.py:94` (`bytes_noLen`): a shorter buffer is an OOB read. Kotlin validates exactly-20 (`Types.kt:19`), so reachable only via internal-API misuse — but the C header bills itself as the boundary of record; pass the length or document the precondition.
7. **Early-return null-handle checks bypass `guard`.** e.g. `libtorrent_c.cpp:447-449, 1453-1455`: these fail without setting the thread-local error, so `lt_last_error_message()` reports a stale error from an unrelated earlier call — confusing when debugging, given the header promises fallible functions "record the reason".
8. **Unbounded allocation from a caller-supplied index.** `lt_add_params_set_file_priority` (`libtorrent_c.cpp:722-732`) does `prios.resize(file_index + 1)` with no upper bound; a single garbage `int` allocates gigabytes. Kotlin only validates `>= 0`.
9. **Silent `uint8_t` truncation.** `libtorrent_c.cpp:729-730, 1246-1247, 1291-1292, 1340`: priorities and tracker tiers are `static_cast<uint8_t>` with no clamping; tracker tier is a raw `Int` in the public API and wraps modulo 256 (tier 256 → 0, −1 → 255).
10. **Header/doc inaccuracies.** `lt_session_pop_alerts` is documented "never returns NULL" but uses `new (std::nothrow)` and can (`libtorrent_c.cpp:1970-1971` vs `libtorrent_c.h:593-594`; the Kotlin caller handles 0, so doc-only). `LT_AL_TIMESTAMP_US` is documented as "microseconds since the session started" but is `time_since_epoch()` on a steady clock — an arbitrary epoch, fine for deltas only (`libtorrent_c.h:569`; `Alert.kt:30` describes it correctly).

### Build / CI / release

11. **The publish job rebuilds all four Android ABIs on the macOS host, overwriting the Linux-built artifacts it just downloaded.** `publish.yml:97` → `publishToMavenCentral` → `stageAndroidJniLibs` (`library/build.gradle.kts:277`) → `dependsOn(":native:buildAndroid")`; on a fresh runner nothing is up-to-date, so `build-android.sh` recompiles and `cp`s over `native/build/android-*/`. The published AAR then contains macOS-NDK binaries that were never exercised by the Linux job's tests, plus ~30 wasted minutes.
12. **Android NDK version is pinned nowhere.** `native/build.gradle.kts:33-54` picks the newest NDK found on the machine; neither workflow sets `ANDROID_NDK_HOME`. Toolchain version is part of the binaries' provenance.
13. **libtorrent is one patch release behind upstream.** Pinned at `v2.0.11` (2025-01-28); `2.0.12` (2026-03-14) carries bug fixes. Roll together with the OpenSSL bump.
14. **The publish pipeline never runs tests and never checks tag↔version consistency.** `publish.yml` relies on `build.yml` having been green for the same commit, which nothing enforces (`workflow_dispatch` accepts any ref). The version is hardcoded at `library/build.gradle.kts:12` (`0.1.0`) and not validated against the release tag — a `v0.2.0` tag with an unbumped build file would attempt to republish `0.1.0`.
15. **minSdk is duplicated in three places that can drift.** `gradle/libs.versions.toml:4` (`24`), `native/build-android.sh:37` (`android-24`), `native/build-openssl.sh:136` (`__ANDROID_API__=24`). A minSdk bump in the catalog silently leaves native binaries targeting API 24.
16. **Desktop JVM JNI library ships unstripped with full debug info.** `native/build/linux/libtorrent_kmp_jni.so` is 10.5 MB, `not stripped, with debug_info`; `CMakeLists.txt:178-190` strips only Android. That's 10.5 MB per platform inside every consumer's jar.
17. **GitHub Actions are tag-pinned, not SHA-pinned, and workflows have no `permissions:` block.** Standard practice, but SHA-pinning plus `permissions: contents: read` is the usual hardening for a repo handling signing secrets. No `pull_request_target` or PR-input script injection — the workflows are clean on that front; secrets are confined to the publish job using in-memory keys.

---

## Nits

- `static_cast<long>(len)` for `lt::span` (`libtorrent_c.cpp:328, 564, 581, 825`) and `static_cast<jsize>(len)` in `take_buffer` (`libtorrent_jni.cpp:39-41`) truncate buffers >2 GB — latent on LP64-only targets; the header still carries the `_WIN32` export path.
- `LT_ALERT_CAT_ALL = 0xffffffffU` (`libtorrent_c.h:144`) while libtorrent's `alert_category_t` is signed and `all()` is −1 — unreachable, no real alert has category `all`.
- `Native.native.kt:23` truncates buffers >2 GB via `ByteArray(len.toInt())`; `:137-139` reads `len.value` even when the shim returned null (unused, but sloppy). All `String?` → `const char*` conversions silently truncate at the first embedded NUL — undocumented.
- `Alert.kt:710-718`: a (currently impossible) 0-return from `alertStatusAt` surfaces as the misleading "shim out of sync" error instead of being skipped.
- JVM `LibtorrentLoader.kt`: on `UnsatisfiedLinkError` from `System.load` the temp file lingers until JVM exit; the `windows-$arch` branch can never resolve since only linux/darwin binaries are staged — harmless but misleading. `Session.waitForAlert` accepts negative timeouts unchecked.
- `fetch-boost.sh`/`fetch-openssl.sh`: concurrent invocations would race on shared `.part`/`.tmp` paths (safe today — `org.gradle.parallel` is off); checksum failure requires a manual re-run. Positively, a partial download can never be cached as good.
- `native/boringssl-build/` is untracked and not matched by `.gitignore`'s `native/build_*/` pattern — a leftover experiment that could be committed accidentally; delete or ignore it.
- `LTKMP_ALLOW_SYSTEM_BOOST=1` (`fetch-boost.sh:41-46`) bypasses all version pinning; nothing prevents it being set in a CI/release environment.

---

## What is well done

- **The alert deep-copy design eliminates the classic `pop_alerts` use-after-free by construction** (`libtorrent_c.cpp:1-15, 1687-1962`), and stored `torrent_handle`s are weak, so they survive session destruction. Per-alert `try/catch` in `pop_alerts` means one bad alert can't sink a batch.
- **Exception containment is complete**: every shim entry point touching C++ goes through `guard`/`guard_void` (verified across all ~150 functions); no C++ exception can escape into C or JNI.
- **Ownership discipline is consistent and honored by all three consumers**: every `char*`/`uint8_t*` return is malloc'd by the shim and freed via `lt_free_string`/`lt_free_buffer` on *all* paths including JNI allocation failure; the K/N side pins/unpins correctly in `finally` and never escapes a `memScoped` pointer. No leak or double-free path found. `Session.open`/`restore` ownership transfer is exception-safe.
- **No callbacks cross the boundary** — alerts are pulled — so there are no JNI thread-attach or K/N `StableRef`/freezing hazards at all.
- **Generator fidelity is excellent**: the five checked-in generated files are byte-identical to a fresh run of `tools/gen_bindings.py`; handle types are parsed from the header rather than restated; unknown types hard-fail. CI re-runs it and fails on drift.
- **Enum mirrors verified against the submodule**: all 52 `lt_status_field`s, 15 `lt_peer_field`s (including the deliberate gap at index 9), 59 `lt_alert_kind`s, torrent flags (including sparse bits 19–23), alert categories (including skipped bits 7 and 12) and settings-pack type bases all match. `torrent_state`/`storage_mode` are mapped by name, immune to libtorrent renumbering. The session-stats table keyed by `value_index` is the correct, non-obvious approach.
- **Build supply chain**: downloads staged atomically (`.part` → verify pinned SHA-256 → rename), tarballs on disk confirmed to match their pins, OpenSSL root forced into the CMake cache so a host OpenSSL can never leak in (`CMakeLists.txt:95-99`), fatal error when the OpenSSL root is missing rather than silent degradation. The Konan sysroot problem is correctly diagnosed and solved, and the stale-klib cinterop trap is explicitly handled with a declared input (`library/build.gradle.kts:71-81`). Shell scripts have `set -euo pipefail` and clean quoting throughout.
- **Tests are genuinely end-to-end** (real session, real listen socket, resume-data round-trips) and shared across platforms via `commonTest`: 31/31 passing on `jvmTest` and `linuxX64Test`, including a check that the build really is TLS-enabled.
- **Release topology is sound in design**: two hosts, artifact handoff with `if-no-files-found: error`, complete POM metadata and signing config, Gradle pinned with `distributionSha256Sum`.

## Test gaps worth closing

Nothing exercises: non-ASCII strings (would have caught M1), empty buffers, default flags/alert-mask behavior (would have caught M3), `InfoHash` hybrid equality, concurrent close, `Session.settings()`/`applySettings` round-trip, `peers()`, `moveStorage`, `renameFile`, piece deadlines, or `forEachTorrent`. The JNI `LibtorrentLoader` extraction path is untested by construction, and no Android instrumented run exists in CI (needs a device/emulator).

## Recommended order of action

1. **(B1 + M7 + M8 together)** Bump OpenSSL to 3.5.7+ and libtorrent to 2.0.12; add version/option stamps to `build-openssl.sh` and declare the submodule, fetch/build scripts and env vars as Gradle task inputs — otherwise the version bump may not reach the shipped binaries.
2. **(M1)** Replace JNI string marshalling with byte-array transfer + explicit UTF-8 conversion; add non-ASCII tests.
3. **(M3)** Reconcile `TorrentFlags.Default`/`AlertCategory.Default` with libtorrent's real defaults — either apply the Kotlin-documented defaults in the shim or fix the docs; the README quickstart currently adds a paused torrent.
4. **(M5)** Add index bounds checks in the shim for all index-taking entry points.
5. **(M2, M4)** Fix `announceInterval`; fix or re-document settings-restore merge semantics.
6. **(M6, #11, #14)** Verify files (not directories) in `publish.yml`; stop the publish job from rebuilding Android binaries; run tests and validate tag↔version in the publish workflow.
