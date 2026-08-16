package ac.cinema.libtorrent.internal

/**
 * Loads the JNI library on Android.
 *
 * Unlike desktop, nothing has to be extracted: the `.so` for each ABI is
 * packaged in the AAR under `jni/<abi>/` and the platform linker finds it by
 * name.
 */
internal object LibtorrentLoader {

    private const val LIB_NAME = "torrent_kmp_jni"

    @Volatile
    private var loaded = false

    @Synchronized
    fun load() {
        if (loaded) return
        try {
            System.loadLibrary(LIB_NAME)
            loaded = true
        } catch (e: UnsatisfiedLinkError) {
            throw UnsatisfiedLinkError(
                "failed to load lib$LIB_NAME.so for ${android.os.Build.SUPPORTED_ABIS.firstOrNull()}. " +
                    "libtorrent-kmp ships arm64-v8a, armeabi-v7a, x86_64 and x86; " +
                    "check that your app's abiFilters keep at least one of them. " +
                    "Cause: ${e.message}"
            )
        }
    }
}
