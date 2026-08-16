package ac.cinema.libtorrent

import ac.cinema.libtorrent.internal.LibtorrentInternalApi
import ac.cinema.libtorrent.internal.Native

/**
 * Something libtorrent wants to tell you about.
 *
 * Alerts are how libtorrent reports everything asynchronous: torrents finishing,
 * metadata arriving, errors, tracker replies, resume data being ready. Collect
 * them with [Session.popAlerts].
 *
 * Which alerts are delivered depends on [SessionSettings.alertMask]. libtorrent
 * defines more alert types than are modelled here; anything not covered arrives
 * as [Other], still carrying its [message] and [nativeType].
 *
 * Alerts are plain values -- fully copied out of libtorrent at pop time -- so
 * they can be held, queued or handed to another thread safely.
 */
public sealed class Alert(internal val c: Common) {
    /** Human-readable description, produced by libtorrent. */
    public val message: String get() = c.message

    /** libtorrent's own name for this alert type, e.g. "torrent_finished". */
    public val what: String get() = c.what

    /** Which [AlertCategory] bits this alert belongs to. */
    public val category: AlertCategory get() = c.category

    /** Microseconds since libtorrent's clock epoch. Useful for ordering. */
    public val timestampMicros: Long get() = c.timestampMicros

    /** The torrent this alert concerns, or `null` for session-wide alerts. */
    public val torrentInfoHash: InfoHash? get() = c.torrentInfoHash

    /** The torrent's name, when the alert carries one. */
    public val torrentName: String? get() = c.torrentName

    override fun toString(): String = "${this::class.simpleName ?: what}($message)"

    // -- fields shared by every alert, carried in one place ----------------
    internal class Common(
        val message: String,
        val what: String,
        val category: AlertCategory,
        val timestampMicros: Long,
        val torrentInfoHash: InfoHash?,
        val torrentName: String?,
        val error: String,
        val errorCode: Int,
        val path: String,
        val url: String,
        val endpoint: String,
        val pieceIndex: Int,
        val fileIndex: Int,
        val int1: Long,
        val int2: Long,
        val int3: Long,
    )

    /** Base for alerts that report a failure. */
    public sealed class ErrorAlert(c: Common) : Alert(c) {
        /** libtorrent's error code; 0 when the failure has no code. */
        public val errorCode: Int get() = c.errorCode

        /** Human-readable form of the failure. */
        public val error: String get() = c.error
    }

    // ---- torrent lifecycle ----------------------------------------------

    /** A torrent finished being added; check [error] before using it. */
    public class TorrentAdded internal constructor(
        c: Common,
    ) : ErrorAlert(c) {
        /** True when the torrent was added successfully. */
        public val succeeded: Boolean get() = c.errorCode == 0
    }

    /** A torrent was removed from the session. */
    public class TorrentRemoved internal constructor(
        c: Common,
    ) : Alert(c)

    /** Every wanted piece has been downloaded. */
    public class TorrentFinished internal constructor(
        c: Common,
    ) : Alert(c)

    /** A torrent was paused. */
    public class TorrentPaused internal constructor(
        c: Common,
    ) : Alert(c)

    /** A torrent was resumed. */
    public class TorrentResumed internal constructor(
        c: Common,
    ) : Alert(c)

    /** Files finished being re-hashed. */
    public class TorrentChecked internal constructor(
        c: Common,
    ) : Alert(c)

    /** A torrent hit an error and has stopped. */
    public class TorrentError internal constructor(
        c: Common,
    ) : ErrorAlert(c) {
        /** The file involved, when the error is file-specific. */
        public val filePath: String get() = c.path
    }

    /** A torrent's files were deleted after `removeTorrent(deleteFiles = true)`. */
    public class TorrentDeleted internal constructor(
        c: Common,
    ) : Alert(c)

    /** Deleting a torrent's files failed. */
    public class TorrentDeleteFailed internal constructor(
        c: Common,
    ) : ErrorAlert(c)

    /** An SSL torrent needs a client certificate before it can start. */
    public class TorrentNeedCert internal constructor(
        c: Common,
    ) : Alert(c)

    /** A torrent changed state, e.g. from checking to downloading. */
    public class StateChanged internal constructor(
        c: Common,
    ) : Alert(c) {
        public val state: TorrentState get() = TorrentState.fromNative(c.int1.toInt())
        public val previousState: TorrentState get() = TorrentState.fromNative(c.int2.toInt())
    }

    /**
     * A batch of torrent statuses, in reply to [Session.postTorrentUpdates].
     *
     * This is the efficient way to drive a UI: ask once per second and read
     * every torrent's progress from one alert.
     */
    public class StateUpdate internal constructor(
        c: Common,
        /** One entry per torrent whose status changed. */
        public val statuses: List<TorrentStatus>,
    ) : Alert(c)

    // ---- metadata --------------------------------------------------------

    /**
     * A magnet link finished fetching its metadata.
     *
     * [TorrentHandle.torrentInfo] returns real data from this point on.
     */
    public class MetadataReceived internal constructor(
        c: Common,
    ) : Alert(c)

    /** Fetching metadata for a magnet link failed. */
    public class MetadataFailed internal constructor(
        c: Common,
    ) : ErrorAlert(c)

    // ---- resume data -----------------------------------------------------

    /**
     * Resume data is ready, in reply to [TorrentHandle.saveResumeData].
     *
     * Persist [data] and restore it later with [AddTorrentParams.fromResumeData]
     * so the torrent does not have to be re-checked.
     */
    public class SaveResumeData internal constructor(
        c: Common,
        /** Bencoded resume data, ready to write to disk. */
        public val data: ByteArray,
    ) : Alert(c)

    /** Producing resume data failed; usually the torrent had no metadata. */
    public class SaveResumeDataFailed internal constructor(
        c: Common,
    ) : ErrorAlert(c)

    /** Resume data was rejected; the torrent will be re-checked instead. */
    public class FastresumeRejected internal constructor(
        c: Common,
    ) : ErrorAlert(c) {
        public val filePath: String get() = c.path
    }

    // ---- storage ---------------------------------------------------------

    /** [TorrentHandle.moveStorage] finished. */
    public class StorageMoved internal constructor(
        c: Common,
    ) : Alert(c) {
        /** Where the files now live. */
        public val newPath: String get() = c.path
    }

    /** [TorrentHandle.moveStorage] failed. */
    public class StorageMovedFailed internal constructor(
        c: Common,
    ) : ErrorAlert(c) {
        public val filePath: String get() = c.path
    }

    /** [TorrentHandle.renameFile] finished. */
    public class FileRenamed internal constructor(
        c: Common,
    ) : Alert(c) {
        public val fileIndex: Int get() = c.fileIndex
        public val newName: String get() = c.path
    }

    /** [TorrentHandle.renameFile] failed. */
    public class FileRenameFailed internal constructor(
        c: Common,
    ) : ErrorAlert(c) {
        public val fileIndex: Int get() = c.fileIndex
    }

    /** One file within the torrent is now complete. */
    public class FileCompleted internal constructor(
        c: Common,
    ) : Alert(c) {
        public val fileIndex: Int get() = c.fileIndex
    }

    /** A disk operation failed. */
    public class FileError internal constructor(
        c: Common,
    ) : ErrorAlert(c) {
        public val filePath: String get() = c.path
    }

    /** Written pieces have been flushed to disk. */
    public class CacheFlushed internal constructor(
        c: Common,
    ) : Alert(c)

    // ---- pieces ----------------------------------------------------------

    /** A piece finished downloading and passed its hash check. */
    public class PieceFinished internal constructor(
        c: Common,
    ) : Alert(c) {
        public val pieceIndex: Int get() = c.pieceIndex
    }

    /**
     * A piece was read from disk, in reply to [TorrentHandle.readPiece] or a
     * deadline set with `alertWhenAvailable = true`.
     */
    public class ReadPiece internal constructor(
        c: Common,
        /** The piece contents, or `null` when the read failed. */
        public val data: ByteArray?,
    ) : ErrorAlert(c) {
        public val pieceIndex: Int get() = c.pieceIndex
        public val size: Int get() = c.int1.toInt()
    }

    /** A piece failed its hash check and will be downloaded again. */
    public class HashFailed internal constructor(
        c: Common,
    ) : Alert(c) {
        public val pieceIndex: Int get() = c.pieceIndex
    }

    /** A block finished downloading. Requires [AlertCategory.BlockProgress]. */
    public class BlockFinished internal constructor(
        c: Common,
    ) : Alert(c) {
        public val pieceIndex: Int get() = c.pieceIndex
        public val blockIndex: Int get() = c.int1.toInt()
    }

    /** A block started downloading. Requires [AlertCategory.BlockProgress]. */
    public class BlockDownloading internal constructor(
        c: Common,
    ) : Alert(c) {
        public val pieceIndex: Int get() = c.pieceIndex
        public val blockIndex: Int get() = c.int1.toInt()
    }

    // ---- peers -----------------------------------------------------------

    /** A peer connection was established. Requires [AlertCategory.Connect]. */
    public class PeerConnect internal constructor(
        c: Common,
    ) : Alert(c) {
        /** The peer's `address:port`. */
        public val endpoint: String get() = c.endpoint
    }

    /** A peer disconnected. */
    public class PeerDisconnected internal constructor(
        c: Common,
    ) : ErrorAlert(c) {
        public val endpoint: String get() = c.endpoint
    }

    /** A peer was blocked by the IP filter. */
    public class PeerBlocked internal constructor(
        c: Common,
    ) : Alert(c) {
        public val endpoint: String get() = c.endpoint

        /** libtorrent's raw `peer_blocked_alert::reason` value. */
        public val reason: Int get() = c.int1.toInt()
    }

    /** A peer was banned after too many failures. */
    public class PeerBan internal constructor(
        c: Common,
    ) : Alert(c) {
        public val endpoint: String get() = c.endpoint
    }

    /** A peer connection errored. */
    public class PeerError internal constructor(
        c: Common,
    ) : ErrorAlert(c) {
        public val endpoint: String get() = c.endpoint
    }

    /** A peer asked for something it should not have. */
    public class InvalidRequest internal constructor(
        c: Common,
    ) : Alert(c) {
        public val endpoint: String get() = c.endpoint
    }

    // ---- trackers --------------------------------------------------------

    /** An announce was sent to a tracker. Requires [AlertCategory.Tracker]. */
    public class TrackerAnnounce internal constructor(
        c: Common,
    ) : Alert(c) {
        public val trackerUrl: String get() = c.url
    }

    /** A tracker answered an announce. */
    public class TrackerReply internal constructor(
        c: Common,
    ) : Alert(c) {
        public val trackerUrl: String get() = c.url

        /** How many peers the tracker returned. */
        public val numPeers: Int get() = c.int1.toInt()
    }

    /** A tracker returned a warning alongside a successful announce. */
    public class TrackerWarning internal constructor(
        c: Common,
    ) : Alert(c) {
        public val trackerUrl: String get() = c.url
        public val warning: String get() = c.error
    }

    /** An announce to a tracker failed. */
    public class TrackerError internal constructor(
        c: Common,
    ) : ErrorAlert(c) {
        public val trackerUrl: String get() = c.url

        /** Consecutive failures for this tracker. */
        public val timesInRow: Int get() = c.int1.toInt()
    }

    /** A tracker answered a scrape. */
    public class ScrapeReply internal constructor(
        c: Common,
    ) : Alert(c) {
        public val trackerUrl: String get() = c.url

        /** Seeds reported by the tracker. */
        public val complete: Int get() = c.int1.toInt()

        /** Downloaders reported by the tracker. */
        public val incomplete: Int get() = c.int2.toInt()
    }

    /** A scrape failed. */
    public class ScrapeFailed internal constructor(
        c: Common,
    ) : ErrorAlert(c) {
        public val trackerUrl: String get() = c.url
    }

    /** A tracker supplied a tracker id to echo on later announces. */
    public class TrackerId internal constructor(
        c: Common,
    ) : Alert(c) {
        public val trackerId: String get() = c.path
    }

    /** A web seed failed. */
    public class UrlSeedError internal constructor(
        c: Common,
    ) : ErrorAlert(c) {
        public val url: String get() = c.url
    }

    // ---- DHT and network -------------------------------------------------

    /** The DHT returned peers for a torrent. */
    public class DhtReply internal constructor(
        c: Common,
    ) : Alert(c) {
        public val numPeers: Int get() = c.int1.toInt()
    }

    /** The DHT finished bootstrapping and is usable. */
    public class DhtBootstrap internal constructor(
        c: Common,
    ) : Alert(c)

    /** A DHT operation failed. */
    public class DhtError internal constructor(
        c: Common,
    ) : ErrorAlert(c)

    /** DHT statistics, in reply to [Session.postDhtStats]. */
    public class DhtStats internal constructor(
        c: Common,
    ) : Alert(c)

    /** Peers agree on our external IP address. */
    public class ExternalIp internal constructor(
        c: Common,
    ) : Alert(c) {
        public val address: String get() = c.endpoint
    }

    /** A listen socket was opened. */
    public class ListenSucceeded internal constructor(
        c: Common,
    ) : Alert(c) {
        public val address: String get() = c.endpoint
        public val port: Int get() = c.int1.toInt()
    }

    /** Opening a listen socket failed; usually the port is in use. */
    public class ListenFailed internal constructor(
        c: Common,
    ) : ErrorAlert(c) {
        public val address: String get() = c.endpoint
        public val port: Int get() = c.int1.toInt()

        /** The network interface that failed, when known. */
        public val listenInterface: String get() = c.torrentName.orEmpty()
    }

    /** A UPnP or NAT-PMP port mapping was established. */
    public class PortMap internal constructor(
        c: Common,
    ) : Alert(c) {
        public val externalPort: Int get() = c.int1.toInt()
    }

    /** Establishing a port mapping failed. */
    public class PortMapError internal constructor(
        c: Common,
    ) : ErrorAlert(c)

    // ---- session ---------------------------------------------------------

    /**
     * Session-wide counters, in reply to [Session.postSessionStats].
     *
     * Look values up by name with [Session.statsIndexByName]; the index is
     * stable for the lifetime of the process.
     */
    public class SessionStats internal constructor(
        c: Common,
        /** One counter per metric, in libtorrent's canonical order. */
        public val counters: LongArray,
    ) : Alert(c)

    /** The session hit a fatal error. */
    public class SessionError internal constructor(
        c: Common,
    ) : ErrorAlert(c)

    /** libtorrent noticed a configuration problem hurting performance. */
    public class PerformanceWarning internal constructor(
        c: Common,
    ) : Alert(c) {
        /** libtorrent's raw `performance_alert::warning_code`. */
        public val warningCode: Int get() = c.int1.toInt()
    }

    /** A session log line. Requires [AlertCategory.SessionLog]. */
    public class Log internal constructor(
        c: Common,
    ) : Alert(c)

    /** A per-torrent log line. Requires [AlertCategory.TorrentLog]. */
    public class TorrentLog internal constructor(
        c: Common,
    ) : Alert(c)

    /** A per-peer log line. Requires [AlertCategory.PeerLog]. */
    public class PeerLog internal constructor(
        c: Common,
    ) : Alert(c)

    /**
     * An alert type this binding does not model.
     *
     * [message] and [what] still describe it, and [nativeType] is libtorrent's
     * own alert id for callers that want to switch on it.
     */
    public class Other internal constructor(
        c: Common,
        /** libtorrent's `alert::type()` value. */
        public val nativeType: Int,
    ) : Alert(c)

    public companion object {
        // Must match the lt_alert_field enum in native/c/include/libtorrent_c.h.
        private const val F_KIND = 0
        private const val F_NATIVE_TYPE = 1
        private const val F_CATEGORY = 2
        private const val F_TIMESTAMP_US = 3
        private const val F_HAS_TORRENT = 4
        private const val F_ERROR_CODE = 5
        private const val F_PIECE_INDEX = 6
        private const val F_FILE_INDEX = 7
        private const val F_INT1 = 8
        private const val F_INT2 = 9
        private const val F_INT3 = 10

        // Must match the lt_alert_string enum.
        private const val S_MESSAGE = 0
        private const val S_WHAT = 1
        private const val S_ERROR = 2
        private const val S_NAME = 3
        private const val S_PATH = 4
        private const val S_URL = 5
        private const val S_ENDPOINT = 6

        // Must match the lt_alert_kind enum.
        private const val K_OTHER = 0
        private const val K_TORRENT_REMOVED = 1
        private const val K_TORRENT_FINISHED = 2
        private const val K_TORRENT_PAUSED = 3
        private const val K_TORRENT_RESUMED = 4
        private const val K_TORRENT_CHECKED = 5
        private const val K_TORRENT_ERROR = 6
        private const val K_TORRENT_DELETED = 7
        private const val K_TORRENT_DELETE_FAILED = 8
        private const val K_TORRENT_NEED_CERT = 9
        private const val K_ADD_TORRENT = 10
        private const val K_STATE_CHANGED = 11
        private const val K_STATE_UPDATE = 12
        private const val K_METADATA_RECEIVED = 13
        private const val K_METADATA_FAILED = 14
        private const val K_SAVE_RESUME_DATA = 15
        private const val K_SAVE_RESUME_DATA_FAILED = 16
        private const val K_FASTRESUME_REJECTED = 17
        private const val K_STORAGE_MOVED = 18
        private const val K_STORAGE_MOVED_FAILED = 19
        private const val K_FILE_RENAMED = 20
        private const val K_FILE_RENAME_FAILED = 21
        private const val K_FILE_COMPLETED = 22
        private const val K_FILE_ERROR = 23
        private const val K_PIECE_FINISHED = 24
        private const val K_READ_PIECE = 25
        private const val K_HASH_FAILED = 26
        private const val K_BLOCK_FINISHED = 27
        private const val K_BLOCK_DOWNLOADING = 28
        private const val K_PEER_CONNECT = 29
        private const val K_PEER_DISCONNECTED = 30
        private const val K_PEER_BLOCKED = 31
        private const val K_PEER_BAN = 32
        private const val K_PEER_ERROR = 33
        private const val K_INVALID_REQUEST = 34
        private const val K_TRACKER_ANNOUNCE = 35
        private const val K_TRACKER_REPLY = 36
        private const val K_TRACKER_WARNING = 37
        private const val K_TRACKER_ERROR = 38
        private const val K_SCRAPE_REPLY = 39
        private const val K_SCRAPE_FAILED = 40
        private const val K_DHT_REPLY = 41
        private const val K_DHT_BOOTSTRAP = 42
        private const val K_DHT_ERROR = 43
        private const val K_DHT_STATS = 44
        private const val K_EXTERNAL_IP = 45
        private const val K_LISTEN_SUCCEEDED = 46
        private const val K_LISTEN_FAILED = 47
        private const val K_PORTMAP = 48
        private const val K_PORTMAP_ERROR = 49
        private const val K_SESSION_STATS = 50
        private const val K_SESSION_ERROR = 51
        private const val K_PERFORMANCE_WARNING = 52
        private const val K_LOG = 53
        private const val K_TORRENT_LOG = 54
        private const val K_PEER_LOG = 55
        private const val K_URL_SEED_ERROR = 56
        private const val K_TRACKERID = 57
        private const val K_CACHE_FLUSHED = 58

        /** Reads one `lt_alert*` into a Kotlin value. Does not take ownership. */
        @OptIn(LibtorrentInternalApi::class)
        internal fun read(ptr: Long): Alert {
            val f = Native.alertGetFields(ptr)

            // The alert holds a torrent_handle; take the info-hash from it and
            // release the handle immediately so callers never have to.
            var infoHash: InfoHash? = null
            if (f[F_HAS_TORRENT] != 0L) {
                val t = Native.alertGetTorrent(ptr)
                if (t != 0L) {
                    try {
                        val v1 = Native.torrentInfoHashV1(t)
                        val v2 = Native.torrentInfoHashV2(t)
                        if (v1 != null || v2 != null) infoHash = InfoHash(v1, v2)
                    } finally {
                        Native.torrentDestroy(t)
                    }
                }
            }

            val c = Common(
                message = Native.alertGetString(ptr, S_MESSAGE).orEmpty(),
                what = Native.alertGetString(ptr, S_WHAT).orEmpty(),
                category = AlertCategory(f[F_CATEGORY].toInt()),
                timestampMicros = f[F_TIMESTAMP_US],
                torrentInfoHash = infoHash,
                torrentName = Native.alertGetString(ptr, S_NAME)?.takeIf { it.isNotEmpty() },
                error = Native.alertGetString(ptr, S_ERROR).orEmpty(),
                errorCode = f[F_ERROR_CODE].toInt(),
                path = Native.alertGetString(ptr, S_PATH).orEmpty(),
                url = Native.alertGetString(ptr, S_URL).orEmpty(),
                endpoint = Native.alertGetString(ptr, S_ENDPOINT).orEmpty(),
                pieceIndex = f[F_PIECE_INDEX].toInt(),
                fileIndex = f[F_FILE_INDEX].toInt(),
                int1 = f[F_INT1],
                int2 = f[F_INT2],
                int3 = f[F_INT3],
            )

            return when (f[F_KIND].toInt()) {
                K_ADD_TORRENT -> TorrentAdded(c)
                K_TORRENT_REMOVED -> TorrentRemoved(c)
                K_TORRENT_FINISHED -> TorrentFinished(c)
                K_TORRENT_PAUSED -> TorrentPaused(c)
                K_TORRENT_RESUMED -> TorrentResumed(c)
                K_TORRENT_CHECKED -> TorrentChecked(c)
                K_TORRENT_ERROR -> TorrentError(c)
                K_TORRENT_DELETED -> TorrentDeleted(c)
                K_TORRENT_DELETE_FAILED -> TorrentDeleteFailed(c)
                K_TORRENT_NEED_CERT -> TorrentNeedCert(c)
                K_STATE_CHANGED -> StateChanged(c)
                K_STATE_UPDATE -> StateUpdate(c, readStatuses(ptr))
                K_METADATA_RECEIVED -> MetadataReceived(c)
                K_METADATA_FAILED -> MetadataFailed(c)
                K_SAVE_RESUME_DATA -> SaveResumeData(c, Native.alertResumeData(ptr) ?: ByteArray(0))
                K_SAVE_RESUME_DATA_FAILED -> SaveResumeDataFailed(c)
                K_FASTRESUME_REJECTED -> FastresumeRejected(c)
                K_STORAGE_MOVED -> StorageMoved(c)
                K_STORAGE_MOVED_FAILED -> StorageMovedFailed(c)
                K_FILE_RENAMED -> FileRenamed(c)
                K_FILE_RENAME_FAILED -> FileRenameFailed(c)
                K_FILE_COMPLETED -> FileCompleted(c)
                K_FILE_ERROR -> FileError(c)
                K_PIECE_FINISHED -> PieceFinished(c)
                K_READ_PIECE -> ReadPiece(c, if (c.errorCode != 0) null else Native.alertPieceData(ptr))
                K_HASH_FAILED -> HashFailed(c)
                K_BLOCK_FINISHED -> BlockFinished(c)
                K_BLOCK_DOWNLOADING -> BlockDownloading(c)
                K_PEER_CONNECT -> PeerConnect(c)
                K_PEER_DISCONNECTED -> PeerDisconnected(c)
                K_PEER_BLOCKED -> PeerBlocked(c)
                K_PEER_BAN -> PeerBan(c)
                K_PEER_ERROR -> PeerError(c)
                K_INVALID_REQUEST -> InvalidRequest(c)
                K_TRACKER_ANNOUNCE -> TrackerAnnounce(c)
                K_TRACKER_REPLY -> TrackerReply(c)
                K_TRACKER_WARNING -> TrackerWarning(c)
                K_TRACKER_ERROR -> TrackerError(c)
                K_SCRAPE_REPLY -> ScrapeReply(c)
                K_SCRAPE_FAILED -> ScrapeFailed(c)
                K_DHT_REPLY -> DhtReply(c)
                K_DHT_BOOTSTRAP -> DhtBootstrap(c)
                K_DHT_ERROR -> DhtError(c)
                K_DHT_STATS -> DhtStats(c)
                K_EXTERNAL_IP -> ExternalIp(c)
                K_LISTEN_SUCCEEDED -> ListenSucceeded(c)
                K_LISTEN_FAILED -> ListenFailed(c)
                K_PORTMAP -> PortMap(c)
                K_PORTMAP_ERROR -> PortMapError(c)
                K_SESSION_STATS -> SessionStats(c, Native.alertStatsCounters(ptr))
                K_SESSION_ERROR -> SessionError(c)
                K_PERFORMANCE_WARNING -> PerformanceWarning(c)
                K_LOG -> Log(c)
                K_TORRENT_LOG -> TorrentLog(c)
                K_PEER_LOG -> PeerLog(c)
                K_URL_SEED_ERROR -> UrlSeedError(c)
                K_TRACKERID -> TrackerId(c)
                K_CACHE_FLUSHED -> CacheFlushed(c)
                K_OTHER -> Other(c, f[F_NATIVE_TYPE].toInt())
                else -> Other(c, f[F_NATIVE_TYPE].toInt())
            }
        }

        @OptIn(LibtorrentInternalApi::class)
        private fun readStatuses(ptr: Long): List<TorrentStatus> =
            List(Native.alertNumStatuses(ptr)) { i ->
                val st = Native.alertStatusAt(ptr, i)
                try {
                    TorrentStatus.read(st)
                } finally {
                    if (st != 0L) Native.statusDestroy(st)
                }
            }
    }
}
