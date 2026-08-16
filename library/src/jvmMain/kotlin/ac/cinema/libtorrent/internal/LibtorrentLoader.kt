package ac.cinema.libtorrent.internal

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID

/**
 * Loads the JNI library on desktop JVMs.
 *
 * The `.so`/`.dylib` for each supported platform is packaged inside the jar
 * under `/ac/cinema/libtorrent/native/<platform>/`. The JVM cannot dlopen from
 * a jar, so the right one is extracted to a temporary file and loaded from
 * there -- the same approach sqlite-jdbc and secp256k1-kmp take.
 *
 * Two system properties override the search, which is useful when developing
 * against a locally built library:
 *
 *   -Dac.cinema.libtorrent.lib.path=/path/to/dir
 *   -Dac.cinema.libtorrent.lib.name=libtorrent_kmp_jni.so
 */
internal object LibtorrentLoader {

    private const val LIB_NAME = "torrent_kmp_jni"
    private const val PATH_PROPERTY = "ac.cinema.libtorrent.lib.path"
    private const val NAME_PROPERTY = "ac.cinema.libtorrent.lib.name"
    private const val TMPDIR_PROPERTY = "ac.cinema.libtorrent.tmpdir"

    @Volatile
    private var loaded = false

    @Synchronized
    fun load() {
        if (loaded) return

        val fileName = System.getProperty(NAME_PROPERTY) ?: System.mapLibraryName(LIB_NAME)

        // 1. An explicit directory always wins.
        val explicitDir = System.getProperty(PATH_PROPERTY)
        if (explicitDir != null) {
            val f = File(explicitDir, fileName)
            check(f.exists()) { "$PATH_PROPERTY=$explicitDir does not contain $fileName" }
            System.load(f.absolutePath)
            loaded = true
            return
        }

        // 2. Otherwise extract the packaged binary for this platform.
        val resourceDir = "/ac/cinema/libtorrent/native/${Platform.current()}"
        val resource = "$resourceDir/$fileName"
        val stream = LibtorrentLoader::class.java.getResourceAsStream(resource)
            ?: error(
                "libtorrent-kmp does not ship a native library for " +
                    "${Platform.describeCurrent()} (looked for $resource). " +
                    "Build one and point $PATH_PROPERTY at it, or see the README " +
                    "for the list of supported platforms."
            )

        val tmpDir = File(System.getProperty(TMPDIR_PROPERTY) ?: System.getProperty("java.io.tmpdir"))
        // A unique name per JVM: several may run concurrently, and on some
        // systems a mapped library cannot be replaced while it is in use.
        val extracted = File(tmpDir, "libtorrent-kmp-${UUID.randomUUID()}-$fileName")

        try {
            stream.use { input ->
                FileOutputStream(extracted).use { output -> input.copyTo(output) }
            }
            extracted.setReadable(true)
            extracted.setExecutable(true)
            extracted.deleteOnExit()
            System.load(extracted.absolutePath)
            loaded = true
        } catch (e: IOException) {
            extracted.delete()
            throw IllegalStateException("failed to extract $resource to $extracted", e)
        }
    }

    /** Maps the running JVM onto one of the packaged native directories. */
    private object Platform {
        fun current(): String {
            val os = System.getProperty("os.name").lowercase()
            val arch = normaliseArch(System.getProperty("os.arch").lowercase())
            return when {
                // One universal binary covers both Mac architectures.
                os.contains("mac") || os.contains("darwin") -> "darwin"
                os.contains("win") -> "windows-$arch"
                else -> "linux-$arch"
            }
        }

        fun describeCurrent(): String =
            "${System.getProperty("os.name")} ${System.getProperty("os.arch")}"

        private fun normaliseArch(arch: String): String = when (arch) {
            "amd64", "x86_64", "x64" -> "x86_64"
            "aarch64", "arm64" -> "aarch64"
            "i386", "i486", "i586", "i686", "x86" -> "x86"
            else -> arch
        }
    }
}
