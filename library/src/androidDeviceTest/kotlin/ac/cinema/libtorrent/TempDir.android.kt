package ac.cinema.libtorrent

import androidx.test.platform.app.InstrumentationRegistry

private val dir: String by lazy {
    // The app's own cache directory: the only reliably writable location for an
    // instrumented test.
    InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        .resolve("libtorrent-kmp-test")
        .apply { mkdirs() }
        .absolutePath
}

internal actual fun tempDir(): String = dir

internal actual fun platformSleepMillis(millis: Long): Unit = Thread.sleep(millis)
