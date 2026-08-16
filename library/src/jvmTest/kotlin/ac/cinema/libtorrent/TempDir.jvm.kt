package ac.cinema.libtorrent

import java.nio.file.Files

private val dir: String by lazy {
    Files.createTempDirectory("libtorrent-kmp-test").toFile().also { it.deleteOnExit() }.absolutePath
}

internal actual fun tempDir(): String = dir

internal actual fun platformSleepMillis(millis: Long): Unit = Thread.sleep(millis)
