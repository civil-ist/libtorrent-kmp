package ac.cinema.libtorrent

import ac.cinema.libtorrent.internal.LibtorrentInternalApi
import ac.cinema.libtorrent.internal.Native

/** Thrown when libtorrent rejects an operation. */
public class LibtorrentException(
    /** libtorrent's own error code, or -1 for failures raised by the binding. */
    public val code: Int,
    message: String,
) : RuntimeException(message) {
    override fun toString(): String = "LibtorrentException(code=$code): $message"
}

/** Thrown when a handle is used after [AutoCloseable.close]. */
public class ClosedHandleException(what: String) :
    IllegalStateException("$what has already been closed")

@OptIn(LibtorrentInternalApi::class)
internal fun lastError(fallback: String): LibtorrentException {
    val code = Native.lastErrorCode()
    val message = Native.lastErrorMessage()?.takeIf { it.isNotEmpty() } ?: fallback
    return LibtorrentException(if (code != 0) code else -1, message)
}

/** Throws if [ptr] is null, using whatever the shim recorded as the reason. */
@OptIn(LibtorrentInternalApi::class)
internal fun requireHandle(ptr: Long, what: String): Long {
    if (ptr == 0L) throw lastError("failed to create $what")
    return ptr
}
