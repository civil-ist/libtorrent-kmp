@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package ac.cinema.libtorrent

import kotlinx.cinterop.toKString
import platform.posix.getenv
import platform.posix.mkdir

private val dir: String by lazy {
    val base = getenv("TMPDIR")?.toKString()?.trimEnd('/') ?: "/tmp"
    val path = "$base/libtorrent-kmp-test"
    // 0o755; already-exists is fine, which is why the result is ignored.
    mkdir(path, 493u)
    path
}

internal actual fun tempDir(): String = dir

internal actual fun platformSleepMillis(millis: Long) {
    platform.posix.usleep((millis * 1000u.toLong()).toUInt())
}
