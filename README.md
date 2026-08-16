# libtorrent-kmp

Kotlin Multiplatform bindings for [libtorrent](https://github.com/arvidn/libtorrent),
targeting **JVM, Android, iOS and Linux**.

libtorrent is built from a git submodule by scripts in `native/`, in the same
shape as [secp256k1-kmp](https://github.com/ACINQ/secp256k1-kmp) — no system
libtorrent is required, and nothing is downloaded at runtime.

```kotlin
Session.open().use { session ->
    AddTorrentParams.fromMagnet(magnetUri).use { params ->
        params.savePath = "/downloads"
        session.addTorrent(params)
    }

    while (true) {
        session.waitForAlert(timeoutMillis = 1000)
        for (alert in session.popAlerts()) {
            when (alert) {
                is Alert.MetadataReceived -> println("got metadata for ${alert.torrentName}")
                is Alert.TorrentFinished  -> println("finished: ${alert.torrentName}")
                is Alert.ErrorAlert       -> println("error: ${alert.error}")
                else -> {}
            }
        }
    }
}
```

## Architecture

The interesting problem here is that **libtorrent is C++**, and Kotlin/Native's
`cinterop` can only parse C headers. secp256k1 is a C library, so the reference
project can point cinterop straight at the upstream headers; that is not an
option here.

So the binding is built on a hand-written **C ABI shim**, which is the single
source of truth that both platform bridges consume:

```
                      libtorrent (C++ submodule, Boost headers)
                                       │
                      native/c/include/libtorrent_c.h   ← pure C ABI shim
                      native/c/src/libtorrent_c.cpp        (compiled as C++,
                                       │                    exposed as C)
                    ┌──────────────────┴──────────────────┐
                    │                                     │
        native/c/src/libtorrent_jni.cpp            cinterop (libtorrent.def)
                    │                                     │
        Native.jvm.kt / Native.android.kt          Native.native.kt
                    │                                     │
                    └──────────────────┬──────────────────┘
                                       │
                      commonMain: Session, TorrentHandle, TorrentInfo,
                                  TorrentStatus, Alert, SessionSettings
```

Three consequences worth knowing:

- **The public API is written once**, in `commonMain`, on top of an internal
  `expect object Native` whose surface is only primitives, `String` and
  `ByteArray`. There is no per-platform reimplementation of the API to keep in
  sync.
- **The binding layer is generated** by `tools/gen_bindings.py` from one
  specification, so the JNI functions, the cinterop calls and the Kotlin
  declarations cannot drift apart. CI fails if the checked-in output is stale.
- **Alerts are copied out of libtorrent at pop time.** libtorrent only
  guarantees an alert stays alive until the next `pop_alerts()`, which is an
  easy way for a garbage-collected caller to read freed memory. `Alert` values
  are plain data and safe to hold, queue or pass between threads.

## Supported targets

| Target | Artifact | Native binary | Status |
|---|---|---|---|
| JVM (Linux x86_64) | jar with embedded `.so` | `libtorrent_kmp_jni.so` | Built and tested |
| JVM (macOS x86_64 + arm64) | jar with embedded universal `.dylib` | `libtorrent_kmp_jni.dylib` | Built in CI |
| Android (`arm64-v8a`, `armeabi-v7a`, `x86_64`, `x86`) | AAR with `jni/<abi>/` | `libtorrent_kmp_jni.so` | Built; tested via instrumented tests |
| `linuxX64` | klib | static `libtorrent_kmp.a` | Built and tested |
| `iosArm64`, `iosSimulatorArm64` | klib | static `libtorrent_kmp.a` | Built in CI on macOS |

The JVM artifact runs on Android too, but the AAR is what supplies the `.so`, so
Android consumers should depend on the Android target.

**On this repository's own verification:** the JVM and `linuxX64` targets were
built and their test suites run (26 tests each, all passing). The Android
binaries were built for all four ABIs and confirmed present in the AAR, but the
instrumented tests need a device. The iOS slices can only be compiled on macOS
and are covered by the `macos` job in `.github/workflows/build.yml`.

## Using it

```kotlin
dependencies {
    implementation("ac.cinema.libtorrent:libtorrent-kmp:0.1.0")
}
```

### Resource management

Anything holding native memory implements `AutoCloseable` and must be closed:
`Session`, `TorrentHandle`, `AddTorrentParams` and `SessionSettings`. Use
`use { }`.

Everything you *read* is a plain value — `TorrentStatus`, `TorrentInfo`,
`PeerInfo`, `Alert` — so status snapshots and alerts need no cleanup and can be
kept as long as you like.

```kotlin
session.forEachTorrent { torrent ->        // handles closed for you
    println(torrent.status())              // a snapshot, safe to keep
}
```

### Driving a UI

Polling `TorrentHandle.status()` per torrent gets expensive. Ask libtorrent for
a batch instead:

```kotlin
session.postTorrentUpdates()
for (alert in session.popAlerts()) {
    if (alert is Alert.StateUpdate) render(alert.statuses)
}
```

Two things routinely catch people out, both libtorrent behaviours rather than
binding quirks: only torrents carrying `TorrentFlags.UpdateSubscribe` (part of
`TorrentFlags.Default`) appear in a state update, and only those whose status
actually changed. If you set custom flags, keep `UpdateSubscribe`.

### Resuming without re-checking

```kotlin
torrent.saveResumeData()
// ... later, from the alert loop:
if (alert is Alert.SaveResumeData) persist(alert.data)

// next run:
AddTorrentParams.fromResumeData(persisted).use { session.addTorrent(it) }
```

### Settings

The named properties cover the common cases; anything else in libtorrent's
settings pack is reachable by name.

```kotlin
val settings = SessionSettings.build {
    listenInterfaces = "0.0.0.0:6881,[::]:6881"
    downloadRateLimit = 5 * 1024 * 1024
    alertMask = AlertCategory.Status or AlertCategory.Error
    setInt("active_downloads", 5)        // any libtorrent setting, by name
    setBool("enable_upnp", false)
}
Session.open(settings).use { /* ... */ }  // takes ownership of `settings`
```

Unknown names and type mismatches throw `IllegalArgumentException` rather than
failing silently.

## API coverage

Wrapped: session lifecycle and settings, adding torrents (magnet, `.torrent`
file or bytes, resume data), the torrent handle (pause/resume, flags, recheck,
reannounce, queue position, limits, storage moves, renames), file and piece
priorities, piece deadlines and `readPiece` for streaming, torrent metadata,
torrent status, peer lists, session statistics, DHT control, session state
save/restore, and the alert queue.

Not wrapped: plugins and extensions, the IP filter, `create_torrent`, SSL
torrent certificates, i2p, and the parts of libtorrent's alert set that are
purely diagnostic. Unmodelled alerts still arrive as `Alert.Other` with their
message and libtorrent type intact, so nothing is invisible.

## Building from source

Prerequisites: JDK 17+, CMake 3.16+, a C++17 compiler, Python 3, and `git`.
Android additionally needs the NDK (found automatically from `local.properties`
or `ANDROID_NDK_HOME`); iOS needs macOS with Xcode.

```bash
git clone --recurse-submodules <this repo>
cd libtorrent-kmp
./gradlew build
```

The first build downloads Boost's headers (~140MB, verified against a pinned
SHA-256) into `native/deps/`, then compiles libtorrent. Expect several minutes;
subsequent builds reuse both.

Useful tasks:

```bash
./gradlew :native:buildHost          # libtorrent + shim + JNI for this machine
./gradlew :native:buildLinuxKonan    # the archive the linuxX64 klib links
./gradlew :native:buildAndroid       # all four Android ABIs
./gradlew :native:buildIos           # iOS slices (macOS only)
./gradlew :library:jvmTest :library:linuxX64Test
```

### Why there are two Linux builds

Kotlin/Native does not link `linuxX64` against the host's glibc; it ships its
own sysroot (GCC 8.3 / glibc 2.19). libtorrent compiled by a modern host
compiler fails to link into it with undefined symbols like `__isoc23_strtol` and
`std::__throw_bad_array_new_length`. So `buildLinuxKonan` rebuilds the same
sources with Kotlin/Native's own clang and sysroot
(`native/cmake/konan-linux-x64.toolchain.cmake`), while `buildHost` keeps
producing the JNI library that the JVM loads against the system glibc.

### OpenSSL

The bundled builds do **not** link OpenSSL, so one configuration works
identically on every platform without shipping an OpenSSL build for Android and
iOS. libtorrent falls back to its built-in SHA-1 and RC4; the cost is that
**HTTPS trackers and SSL torrents are unavailable**. `Libtorrent.hasSsl` reports
which way the binary was built.

To opt in on a platform where OpenSSL is available:

```bash
LTKMP_USE_OPENSSL=ON ./gradlew :native:buildHost
```

## Working on the binding

The layer between Kotlin and the C shim is generated. After changing
`native/c/include/libtorrent_c.h`, add the entry point to `SPEC` in
`tools/gen_bindings.py` and regenerate:

```bash
python3 tools/gen_bindings.py
```

That rewrites the JNI bridge and all three Kotlin `Native` files. The generator
reads the real parameter types out of the header, so a signature change cannot
silently desynchronise the sides. CI re-runs it and fails if the committed
output differs.

Field-index enums (`lt_status_field`, `lt_alert_field`, `lt_peer_field`) are
mirrored by hand in `TorrentStatus.kt`, `Alert.kt` and `TorrentHandle.kt`; each
has a comment pointing at its counterpart, and `TorrentStatus` asserts the count
at runtime.

## Releasing

A complete release needs binaries from two hosts — Linux for the Android and
Linux libraries, macOS for the iOS slices and the universal macOS dylib.
`.github/workflows/publish.yml` runs the Linux job first, hands its output to
the macOS job, verifies every target's binaries are present, and publishes one
complete set. Building on a single host produces a jar that only runs on that
platform; the build says so out loud rather than shipping it quietly.

## Licence

This wrapper is Apache 2.0 (see `LICENSE`). libtorrent itself is BSD-3-Clause
and is compiled into the distributed binaries; Boost is used under the Boost
Software License for its headers.
