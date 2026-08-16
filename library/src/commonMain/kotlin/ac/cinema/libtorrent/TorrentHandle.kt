package ac.cinema.libtorrent

import ac.cinema.libtorrent.internal.LibtorrentInternalApi
import ac.cinema.libtorrent.internal.Native

/**
 * A live reference to one torrent in a [Session].
 *
 * Handles are cheap copies of libtorrent's `torrent_handle`; several can point
 * at the same torrent. Closing a handle releases the reference only -- the
 * torrent keeps running. To actually stop it, use [Session.removeTorrent].
 *
 * A handle wraps native memory and must be closed. Handles obtained from
 * [Session.torrents] or [Session.findTorrent] are yours to close.
 *
 * Most calls here are asynchronous: they hand a request to libtorrent's thread
 * and return. Results arrive as [Alert]s.
 */
@OptIn(LibtorrentInternalApi::class)
public class TorrentHandle internal constructor(ptr: Long) : AutoCloseable {

    private var handle: Long = ptr

    internal val nativeHandle: Long
        get() = if (handle != 0L) handle else throw ClosedHandleException("TorrentHandle")

    /**
     * False once the torrent has been removed from its session.
     *
     * Calls on an invalid handle are no-ops rather than errors, matching
     * libtorrent's own behaviour.
     */
    public val isValid: Boolean
        get() = handle != 0L && Native.torrentIsValid(handle)

    /** The torrent's info-hash, or `null` if the handle is no longer valid. */
    public val infoHash: InfoHash?
        get() {
            val v1 = Native.torrentInfoHashV1(nativeHandle)
            val v2 = Native.torrentInfoHashV2(nativeHandle)
            return if (v1 == null && v2 == null) null else InfoHash(v1, v2)
        }

    /**
     * Parsed metadata, or `null` while a magnet link is still fetching it.
     *
     * Watch for [Alert.MetadataReceived] to know when this becomes available.
     */
    public val torrentInfo: TorrentInfo?
        get() {
            val ti = Native.torrentGetTorrentInfo(nativeHandle)
            if (ti == 0L) return null
            try {
                return TorrentInfo.read(ti)
            } finally {
                Native.torrentInfoDestroy(ti)
            }
        }

    /** A magnet link for this torrent. */
    public fun toMagnetUri(): String = Native.torrentMakeMagnet(nativeHandle).orEmpty()

    /** An immutable snapshot of the torrent's current progress. */
    public fun status(): TorrentStatus {
        val st = requireHandle(Native.torrentGetStatus(nativeHandle), "torrent status")
        try {
            return TorrentStatus.read(st)
        } finally {
            Native.statusDestroy(st)
        }
    }

    /** Every peer currently connected for this torrent. */
    public fun peers(): List<PeerInfo> {
        val list = Native.torrentGetPeers(nativeHandle)
        if (list == 0L) return emptyList()
        try {
            return List(Native.peerListSize(list)) { i ->
                val f = Native.peerListGetFields(list, i)
                PeerInfo(
                    address = Native.peerListAddress(list, i).orEmpty(),
                    port = f[PEER_PORT].toInt(),
                    client = Native.peerListClient(list, i).orEmpty(),
                    downloadRate = f[PEER_DOWNLOAD_RATE].toInt(),
                    uploadRate = f[PEER_UPLOAD_RATE].toInt(),
                    payloadDownloadRate = f[PEER_PAYLOAD_DOWNLOAD_RATE].toInt(),
                    payloadUploadRate = f[PEER_PAYLOAD_UPLOAD_RATE].toInt(),
                    totalDownload = f[PEER_TOTAL_DOWNLOAD],
                    totalUpload = f[PEER_TOTAL_UPLOAD],
                    progress = f[PEER_PROGRESS_PPM].toFloat() / 1_000_000f,
                    rtt = f[PEER_RTT].toInt(),
                    numPieces = f[PEER_NUM_PIECES].toInt(),
                    downloadQueueLength = f[PEER_DOWNLOAD_QUEUE_LENGTH].toInt(),
                    uploadQueueLength = f[PEER_UPLOAD_QUEUE_LENGTH].toInt(),
                    flags = f[PEER_FLAGS],
                    source = f[PEER_SOURCE],
                )
            }
        } finally {
            Native.peerListDestroy(list)
        }
    }

    // ---- lifecycle -------------------------------------------------------

    /** Stops downloading and uploading. Clears [TorrentFlags.AutoManaged]. */
    public fun pause() {
        Native.torrentPause(nativeHandle)
    }

    /** Resumes a paused torrent. */
    public fun resume() {
        Native.torrentResume(nativeHandle)
    }

    /**
     * The torrent's current flags.
     *
     * Read-only: libtorrent's model is additive, so use [setFlags] and
     * [unsetFlags] rather than assigning a whole new set.
     */
    public val flags: TorrentFlags
        get() = TorrentFlags(Native.torrentGetFlags(nativeHandle))

    /** Turns on the given flags, leaving the rest alone. */
    public fun setFlags(flags: TorrentFlags) {
        Native.torrentSetFlags(nativeHandle, flags.bits, flags.bits)
    }

    /** Turns off the given flags, leaving the rest alone. */
    public fun unsetFlags(flags: TorrentFlags) {
        Native.torrentUnsetFlags(nativeHandle, flags.bits)
    }

    /** Replaces every flag at once. */
    public fun replaceFlags(flags: TorrentFlags) {
        Native.torrentSetFlags(nativeHandle, flags.bits, TorrentFlags.ALL_MASK)
    }

    /** Convenience for [TorrentFlags.SequentialDownload], used for streaming. */
    public var sequentialDownload: Boolean
        get() = TorrentFlags.SequentialDownload in flags
        set(value) {
            if (value) setFlags(TorrentFlags.SequentialDownload)
            else unsetFlags(TorrentFlags.SequentialDownload)
        }

    /** Re-hashes every file on disk. Progress arrives as status updates. */
    public fun forceRecheck() {
        Native.torrentForceRecheck(nativeHandle)
    }

    /** Announces to all trackers immediately, ignoring the announce interval. */
    public fun forceReannounce() {
        Native.torrentForceReannounce(nativeHandle)
    }

    /** Announces to the DHT immediately. */
    public fun forceDhtAnnounce() {
        Native.torrentForceDhtAnnounce(nativeHandle)
    }

    /** Clears the torrent's error state so it can be retried. */
    public fun clearError() {
        Native.torrentClearError(nativeHandle)
    }

    /** Flushes written pieces to disk. Completion arrives as [Alert.CacheFlushed]. */
    public fun flushCache() {
        Native.torrentFlushCache(nativeHandle)
    }

    // ---- resume data -----------------------------------------------------

    /**
     * Asks libtorrent to produce resume data for this torrent.
     *
     * The blob arrives as [Alert.SaveResumeData]; persist it and pass it to
     * [AddTorrentParams.fromResumeData] next time so the torrent does not have
     * to be re-checked. Nothing is delivered if the torrent has no metadata.
     */
    public fun saveResumeData(flags: Int = 0) {
        Native.torrentSaveResumeData(nativeHandle, flags)
    }

    /** True when something has changed since the last save. */
    public fun needSaveResumeData(): Boolean = Native.torrentNeedSaveResumeData(nativeHandle)

    // ---- storage ---------------------------------------------------------

    /**
     * Moves the torrent's files to another directory.
     *
     * Completion arrives as [Alert.StorageMoved] or [Alert.StorageMovedFailed].
     */
    public fun moveStorage(path: String, flags: Int = 0) {
        Native.torrentMoveStorage(nativeHandle, path, flags)
    }

    /** Renames one file. Completion arrives as [Alert.FileRenamed]. */
    public fun renameFile(fileIndex: Int, newName: String) {
        Native.torrentRenameFile(nativeHandle, fileIndex, newName)
    }

    // ---- limits ----------------------------------------------------------

    /** Upload cap in bytes/second; -1 for unlimited. */
    public var uploadLimit: Int
        get() = Native.torrentGetUploadLimit(nativeHandle)
        set(value) = Native.torrentSetUploadLimit(nativeHandle, value)

    /** Download cap in bytes/second; -1 for unlimited. */
    public var downloadLimit: Int
        get() = Native.torrentGetDownloadLimit(nativeHandle)
        set(value) = Native.torrentSetDownloadLimit(nativeHandle, value)

    /** Maximum peer connections for this torrent. */
    public var maxConnections: Int
        get() = Native.torrentGetMaxConnections(nativeHandle)
        set(value) = Native.torrentSetMaxConnections(nativeHandle, value)

    /** Maximum simultaneous uploads for this torrent. */
    public var maxUploads: Int
        get() = Native.torrentGetMaxUploads(nativeHandle)
        set(value) = Native.torrentSetMaxUploads(nativeHandle, value)

    // ---- queue -----------------------------------------------------------

    /** Position in the session's download queue; lower runs first. */
    public var queuePosition: Int
        get() = Native.torrentQueuePosition(nativeHandle)
        set(value) = Native.torrentQueuePositionSet(nativeHandle, value)

    /** Moves one place up the queue. */
    public fun queuePositionUp() {
        Native.torrentQueuePositionUp(nativeHandle)
    }

    /** Moves one place down the queue. */
    public fun queuePositionDown() {
        Native.torrentQueuePositionDown(nativeHandle)
    }

    /** Moves to the front of the queue. */
    public fun queuePositionTop() {
        Native.torrentQueuePositionTop(nativeHandle)
    }

    /** Moves to the back of the queue. */
    public fun queuePositionBottom() {
        Native.torrentQueuePositionBottom(nativeHandle)
    }

    // ---- pieces and files ------------------------------------------------

    /**
     * Asks for [piece] to arrive within [deadlineMs], reordering requests.
     *
     * This is how you stream: set deadlines on the pieces you are about to
     * play, ideally alongside [sequentialDownload].
     *
     * @param alertWhenAvailable also deliver the piece as [Alert.ReadPiece]
     *   once it is complete, saving a separate [readPiece] call.
     */
    public fun setPieceDeadline(piece: Int, deadlineMs: Int, alertWhenAvailable: Boolean = false) {
        Native.torrentSetPieceDeadline(nativeHandle, piece, deadlineMs, alertWhenAvailable)
    }

    /** Drops the deadline previously set on [piece]. */
    public fun resetPieceDeadline(piece: Int) {
        Native.torrentResetPieceDeadline(nativeHandle, piece)
    }

    /** Drops every piece deadline. */
    public fun clearPieceDeadlines() {
        Native.torrentClearPieceDeadlines(nativeHandle)
    }

    /** True when [piece] has been downloaded and verified. */
    public fun havePiece(piece: Int): Boolean = Native.torrentHavePiece(nativeHandle, piece)

    /** Reads a piece from disk. The data arrives as [Alert.ReadPiece]. */
    public fun readPiece(piece: Int) {
        Native.torrentReadPiece(nativeHandle, piece)
    }

    /** One flag per piece: true where the piece is present. */
    public fun pieces(): BooleanArray {
        val raw = Native.torrentGetPieces(nativeHandle)
        return BooleanArray(raw.size) { raw[it] != 0.toByte() }
    }

    /**
     * Sets one file's priority. [Priority.DontDownload] deselects it.
     *
     * Asynchronous, like most of libtorrent's mutators: the change is queued on
     * the session thread, so [filePriority] can still report the old value if
     * read immediately afterwards. Requires metadata to be present.
     *
     * Changing a file priority resets every piece priority to match, so any
     * [setPiecePriority] calls have to be reapplied afterwards.
     */
    public fun setFilePriority(fileIndex: Int, priority: Priority) {
        Native.torrentSetFilePriority(nativeHandle, fileIndex, priority.value)
    }

    /** Reads one file's priority. */
    public fun filePriority(fileIndex: Int): Priority =
        Priority.of(Native.torrentGetFilePriority(nativeHandle, fileIndex))

    /**
     * Replaces every file priority at once.
     *
     * Cheaper than a [setFilePriority] per file, and applied atomically.
     * Asynchronous, with the same caveats as [setFilePriority].
     */
    public fun setFilePriorities(priorities: List<Priority>) {
        val raw = ByteArray(priorities.size) { priorities[it].value.toByte() }
        Native.torrentPrioritizeFiles(nativeHandle, raw)
    }

    /** Every file's priority, indexed the same way as [TorrentInfo.files]. */
    public fun filePriorities(): List<Priority> {
        val raw = Native.torrentGetFilePriorities(nativeHandle)
        return raw.map { Priority.of(it.toInt() and 0xff) }
    }

    /**
     * Sets one piece's priority.
     *
     * Asynchronous, and reset the next time any file priority changes.
     */
    public fun setPiecePriority(piece: Int, priority: Priority) {
        Native.torrentSetPiecePriority(nativeHandle, piece, priority.value)
    }

    /** Reads one piece's priority. */
    public fun piecePriority(piece: Int): Priority =
        Priority.of(Native.torrentGetPiecePriority(nativeHandle, piece))

    /** Bytes downloaded so far per file, indexed like [TorrentInfo.files]. */
    public fun fileProgress(): LongArray = Native.torrentGetFileProgress(nativeHandle)

    // ---- trackers and seeds ----------------------------------------------

    /** Adds a tracker. Lower [tier] values are tried first. */
    public fun addTracker(url: String, tier: Int = 0) {
        Native.torrentAddTracker(nativeHandle, url, tier)
    }

    /** Adds an HTTP/FTP seed. */
    public fun addUrlSeed(url: String) {
        Native.torrentAddUrlSeed(nativeHandle, url)
    }

    /** Removes a previously added web seed. */
    public fun removeUrlSeed(url: String) {
        Native.torrentRemoveUrlSeed(nativeHandle, url)
    }

    /** Releases this reference. The torrent itself is unaffected. */
    override fun close() {
        if (handle != 0L) {
            Native.torrentDestroy(handle)
            handle = 0L
        }
    }

    override fun toString(): String =
        if (handle == 0L) "TorrentHandle(closed)"
        else "TorrentHandle(${infoHash?.toString() ?: "invalid"})"

    private companion object {
        // Must match the lt_peer_field enum in native/c/include/libtorrent_c.h.
        const val PEER_DOWNLOAD_RATE = 0
        const val PEER_UPLOAD_RATE = 1
        const val PEER_PAYLOAD_DOWNLOAD_RATE = 2
        const val PEER_PAYLOAD_UPLOAD_RATE = 3
        const val PEER_TOTAL_DOWNLOAD = 4
        const val PEER_TOTAL_UPLOAD = 5
        const val PEER_PROGRESS_PPM = 6
        const val PEER_FLAGS = 7
        const val PEER_SOURCE = 8
        const val PEER_RTT = 10
        const val PEER_NUM_PIECES = 11
        const val PEER_DOWNLOAD_QUEUE_LENGTH = 12
        const val PEER_UPLOAD_QUEUE_LENGTH = 13
        const val PEER_PORT = 14
    }
}
