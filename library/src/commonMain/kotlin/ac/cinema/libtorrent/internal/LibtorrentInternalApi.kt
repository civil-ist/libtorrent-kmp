package ac.cinema.libtorrent.internal

/**
 * Marks the raw binding to the native shim.
 *
 * These declarations have to be public so the JNI symbol names stay predictable
 * (Kotlin mangles `internal` members), but they are not part of the supported
 * surface: they take raw pointers as [Long] and will happily crash the process
 * if misused. Use the `ac.cinema.libtorrent` API instead.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message = "This is the raw libtorrent binding, not a supported API. " +
        "It deals in unmanaged pointers and can crash the process. " +
        "Use the ac.cinema.libtorrent API instead."
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY)
public annotation class LibtorrentInternalApi
