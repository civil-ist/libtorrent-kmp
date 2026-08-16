package ac.cinema.libtorrent

import ac.cinema.libtorrent.internal.LibtorrentInternalApi
import ac.cinema.libtorrent.internal.Native

/**
 * Describes a torrent to be added to a [Session].
 *
 * Build one with [fromMagnet], [fromTorrentFile], [fromTorrentBytes] or
 * [fromResumeData], configure it, then hand it to [Session.addTorrent].
 *
 * This wraps native memory and must be closed. [Session.addTorrent] does not
 * close it for you, so prefer the `use` form:
 *
 * ```
 * AddTorrentParams.fromMagnet(uri).use { params ->
 *     params.savePath = "/downloads"
 *     session.addTorrent(params)
 * }
 * ```
 */
@OptIn(LibtorrentInternalApi::class)
public class AddTorrentParams private constructor(ptr: Long) : AutoCloseable {

    private var handle: Long = ptr

    internal val nativeHandle: Long
        get() = if (handle != 0L) handle else throw ClosedHandleException("AddTorrentParams")

    /**
     * Directory the torrent's files are written to.
     *
     * libtorrent requires this before a torrent can start; [Session.addTorrent]
     * rejects params with an empty save path.
     */
    public var savePath: String
        get() = Native.addParamsGetSavePath(nativeHandle).orEmpty()
        set(value) = Native.addParamsSetSavePath(nativeHandle, value)

    /**
     * Display name for the torrent.
     *
     * Only used until real metadata arrives; for a magnet link it is what the
     * torrent is called in the meantime.
     */
    public var name: String
        get() = Native.addParamsGetName(nativeHandle).orEmpty()
        set(value) = Native.addParamsSetName(nativeHandle, value)

    /** Flags the torrent starts with. Defaults to [TorrentFlags.Default]. */
    public var flags: TorrentFlags
        get() = TorrentFlags(Native.addParamsGetFlags(nativeHandle))
        set(value) = Native.addParamsSetFlags(nativeHandle, value.bits)

    // These read straight back out of libtorrent rather than caching what was
    // last assigned, so params restored from resume data report their real
    // values instead of this class's defaults.

    /** How files are allocated on disk. */
    public var storageMode: StorageMode
        get() = StorageMode.fromNative(Native.addParamsGetStorageMode(nativeHandle))
        set(value) = Native.addParamsSetStorageMode(nativeHandle, value.nativeValue)

    /** Per-torrent upload cap in bytes/second; -1 for unlimited. */
    public var uploadLimit: Int
        get() = Native.addParamsGetUploadLimit(nativeHandle)
        set(value) = Native.addParamsSetUploadLimit(nativeHandle, value)

    /** Per-torrent download cap in bytes/second; -1 for unlimited. */
    public var downloadLimit: Int
        get() = Native.addParamsGetDownloadLimit(nativeHandle)
        set(value) = Native.addParamsSetDownloadLimit(nativeHandle, value)

    /** Maximum peer connections for this torrent; -1 for the session default. */
    public var maxConnections: Int
        get() = Native.addParamsGetMaxConnections(nativeHandle)
        set(value) = Native.addParamsSetMaxConnections(nativeHandle, value)

    /** Maximum simultaneous uploads; -1 for the session default. */
    public var maxUploads: Int
        get() = Native.addParamsGetMaxUploads(nativeHandle)
        set(value) = Native.addParamsSetMaxUploads(nativeHandle, value)

    /**
     * Tracker id echoed back on announces.
     *
     * Not persisted by [writeResumeData] -- libtorrent leaves it out of resume
     * data, so it has to be set again each time a torrent is restored.
     */
    public var trackerId: String
        get() = Native.addParamsGetTrackerId(nativeHandle).orEmpty()
        set(value) = Native.addParamsSetTrackerId(nativeHandle, value)

    /** Metadata attached to these params, or `null` for a bare magnet link. */
    public val torrentInfo: TorrentInfo?
        get() {
            val ti = Native.addParamsGetTorrentInfo(nativeHandle)
            if (ti == 0L) return null
            try {
                return TorrentInfo.read(ti)
            } finally {
                Native.torrentInfoDestroy(ti)
            }
        }

    /** The info-hash, once known. */
    public val infoHash: InfoHash?
        get() {
            val v1 = Native.addParamsInfoHashV1(nativeHandle)
            val v2 = Native.addParamsInfoHashV2(nativeHandle)
            return if (v1 == null && v2 == null) null else InfoHash(v1, v2)
        }

    /** Adds a tracker. Lower [tier] values are tried first. */
    public fun addTracker(url: String, tier: Int = 0) {
        Native.addParamsAddTracker(nativeHandle, url, tier)
    }

    /** Adds an HTTP/FTP seed the torrent can fall back to. */
    public fun addUrlSeed(url: String) {
        Native.addParamsAddUrlSeed(nativeHandle, url)
    }

    /** Adds a DHT bootstrap node to try for this torrent. */
    public fun addDhtNode(host: String, port: Int) {
        Native.addParamsAddDhtNode(nativeHandle, host, port)
    }

    /**
     * Sets the download priority of one file before the torrent starts.
     *
     * Use [Priority.DontDownload] to deselect a file. Once the torrent is
     * running use [TorrentHandle.setFilePriority] instead.
     */
    public fun setFilePriority(fileIndex: Int, priority: Priority) {
        require(fileIndex >= 0) { "file index must not be negative" }
        Native.addParamsSetFilePriority(nativeHandle, fileIndex, priority.value)
    }

    /** A magnet link describing this torrent. */
    public fun toMagnetUri(): String = Native.addParamsMakeMagnet(nativeHandle).orEmpty()

    /**
     * Serialises these params as bencoded resume data.
     *
     * Normally you would persist the blob delivered by [Alert.SaveResumeData]
     * instead; this is for saving params you have built by hand.
     */
    public fun writeResumeData(): ByteArray =
        Native.addParamsWriteResumeData(nativeHandle)
            ?: throw lastError("failed to write resume data")

    /**
     * Serialises a complete `.torrent` file.
     *
     * @throws LibtorrentException when there is no metadata to write yet.
     */
    public fun writeTorrentFile(): ByteArray =
        Native.addParamsWriteTorrentFile(nativeHandle)
            ?: throw lastError("failed to write torrent file (metadata may be missing)")

    override fun close() {
        if (handle != 0L) {
            Native.addParamsDestroy(handle)
            handle = 0L
        }
    }

    public companion object {
        /** Empty params; you must supply metadata or an info-hash before adding. */
        public fun create(): AddTorrentParams =
            AddTorrentParams(requireHandle(Native.addParamsCreate(), "add-torrent params"))

        /**
         * Parses a `magnet:?xt=urn:btih:...` link.
         *
         * @throws LibtorrentException if the URI is not a valid magnet link.
         */
        public fun fromMagnet(uri: String): AddTorrentParams =
            AddTorrentParams(requireHandle(Native.addParamsFromMagnet(uri), "params from magnet URI"))

        /**
         * Loads a `.torrent` file from disk.
         *
         * @throws LibtorrentException if the file is missing or malformed.
         */
        public fun fromTorrentFile(path: String): AddTorrentParams =
            AddTorrentParams(
                requireHandle(Native.addParamsFromTorrentFile(path), "params from $path")
            )

        /**
         * Parses the bencoded contents of a `.torrent` file.
         *
         * @throws LibtorrentException if the data is malformed.
         */
        public fun fromTorrentBytes(data: ByteArray): AddTorrentParams =
            AddTorrentParams(
                requireHandle(Native.addParamsFromTorrentBuffer(data), "params from torrent bytes")
            )

        /**
         * Restores params saved earlier from [Alert.SaveResumeData].
         *
         * Resuming this way lets libtorrent skip re-hashing files it already
         * knows about.
         *
         * @throws LibtorrentException if the blob is malformed.
         */
        public fun fromResumeData(data: ByteArray): AddTorrentParams =
            AddTorrentParams(
                requireHandle(Native.addParamsFromResumeData(data), "params from resume data")
            )
    }
}
