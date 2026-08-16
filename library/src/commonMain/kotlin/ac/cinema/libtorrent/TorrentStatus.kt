package ac.cinema.libtorrent

import ac.cinema.libtorrent.internal.LibtorrentInternalApi
import ac.cinema.libtorrent.internal.Native

/**
 * An immutable snapshot of a torrent's progress.
 *
 * Obtained from [TorrentHandle.status] or from [Alert.StateUpdate]. Nothing here
 * points at native memory, so a status can be held, compared and passed between
 * threads freely.
 */
public class TorrentStatus internal constructor(
    public val name: String,
    public val savePath: String,
    /** The tracker most recently announced to, or empty. */
    public val currentTracker: String,
    public val infoHash: InfoHash?,
    public val state: TorrentState,
    /** Fraction of the wanted data that is present, 0.0 to 1.0. */
    public val progress: Float,
    /** [progress] in parts per million, avoiding float rounding. */
    public val progressPpm: Int,

    public val downloadRate: Int,
    public val uploadRate: Int,
    public val downloadPayloadRate: Int,
    public val uploadPayloadRate: Int,

    public val totalDownload: Long,
    public val totalUpload: Long,
    public val totalPayloadDownload: Long,
    public val totalPayloadUpload: Long,
    /** Bytes of the whole torrent that are present and verified. */
    public val totalDone: Long,
    /** Size of the whole torrent in bytes. */
    public val total: Long,
    /** Bytes present among the files that are actually selected. */
    public val totalWantedDone: Long,
    /** Total size of the selected files. */
    public val totalWanted: Long,
    public val allTimeUpload: Long,
    public val allTimeDownload: Long,
    /** Bytes that failed the piece hash check and had to be discarded. */
    public val totalFailedBytes: Long,
    /** Bytes received that were already present. */
    public val totalRedundantBytes: Long,

    public val numPeers: Int,
    public val numSeeds: Int,
    /** Seeds in the swarm as reported by the tracker, or -1 if unknown. */
    public val numComplete: Int,
    /** Downloaders in the swarm as reported by the tracker, or -1 if unknown. */
    public val numIncomplete: Int,
    public val listSeeds: Int,
    public val listPeers: Int,
    public val connectCandidates: Int,
    /** Pieces present out of the torrent's total. */
    public val numPieces: Int,
    public val numUploads: Int,
    public val numConnections: Int,
    public val uploadsLimit: Int,
    public val connectionsLimit: Int,
    public val blockSize: Int,
    public val queuePosition: Int,

    /** Unix seconds when the torrent was added, or 0. */
    public val addedTime: Long,
    /** Unix seconds when the download completed, or 0. */
    public val completedTime: Long,
    /** Unix seconds when a seed was last seen, or 0. */
    public val lastSeenComplete: Long,
    /** Seconds this torrent has been active. */
    public val activeDuration: Long,
    /** Seconds spent in the finished state. */
    public val finishedDuration: Long,
    /** Seconds spent seeding. */
    public val seedingDuration: Long,

    public val storageMode: StorageMode,
    /** Copies of the torrent available in the swarm, or -1 when unknown. */
    public val distributedCopies: Float,
    public val flags: TorrentFlags,

    /** libtorrent error code for this torrent, or 0 when healthy. */
    public val errorCode: Int,
    /** Human-readable form of [errorCode], or empty. */
    public val error: String,
    /** File the error relates to, or -1. */
    public val errorFileIndex: Int,

    public val isSeeding: Boolean,
    public val isFinished: Boolean,
    public val hasMetadata: Boolean,
    public val hasIncoming: Boolean,
    public val movingStorage: Boolean,
    /** There is state worth persisting via [TorrentHandle.saveResumeData]. */
    public val needSaveResume: Boolean,
    public val announcingToTrackers: Boolean,
    public val announcingToLsd: Boolean,
    public val announcingToDht: Boolean,
) {
    /** True when this torrent is paused (as opposed to merely idle). */
    public val isPaused: Boolean get() = TorrentFlags.Paused in flags

    /** True when libtorrent's queueing logic controls this torrent. */
    public val isAutoManaged: Boolean get() = TorrentFlags.AutoManaged in flags

    /** True when the torrent reported an error. */
    public val hasError: Boolean get() = errorCode != 0

    override fun toString(): String = buildString {
        append("TorrentStatus(")
        append(name.ifEmpty { infoHash?.toString() ?: "?" })
        append(", ").append(state)
        append(", ").append(progressPpm / 10000).append('.')
        append(((progressPpm / 100) % 100).toString().padStart(2, '0')).append('%')
        append(", down=").append(downloadRate).append("B/s")
        append(", up=").append(uploadRate).append("B/s")
        append(", peers=").append(numPeers)
        if (hasError) append(", error=").append(error)
        append(')')
    }

    internal companion object {
        // Must match the lt_status_field enum in native/c/include/libtorrent_c.h.
        private const val STATE = 0
        private const val PROGRESS_PPM = 1
        private const val DOWNLOAD_RATE = 2
        private const val UPLOAD_RATE = 3
        private const val DOWNLOAD_PAYLOAD_RATE = 4
        private const val UPLOAD_PAYLOAD_RATE = 5
        private const val TOTAL_DOWNLOAD = 6
        private const val TOTAL_UPLOAD = 7
        private const val TOTAL_PAYLOAD_DOWNLOAD = 8
        private const val TOTAL_PAYLOAD_UPLOAD = 9
        private const val TOTAL_DONE = 10
        private const val TOTAL = 11
        private const val TOTAL_WANTED_DONE = 12
        private const val TOTAL_WANTED = 13
        private const val ALL_TIME_UPLOAD = 14
        private const val ALL_TIME_DOWNLOAD = 15
        private const val TOTAL_FAILED_BYTES = 16
        private const val TOTAL_REDUNDANT_BYTES = 17
        private const val NUM_PEERS = 18
        private const val NUM_SEEDS = 19
        private const val NUM_COMPLETE = 20
        private const val NUM_INCOMPLETE = 21
        private const val LIST_SEEDS = 22
        private const val LIST_PEERS = 23
        private const val CONNECT_CANDIDATES = 24
        private const val NUM_PIECES = 25
        private const val NUM_UPLOADS = 26
        private const val NUM_CONNECTIONS = 27
        private const val UPLOADS_LIMIT = 28
        private const val CONNECTIONS_LIMIT = 29
        private const val BLOCK_SIZE = 30
        private const val QUEUE_POSITION = 31
        private const val ADDED_TIME = 32
        private const val COMPLETED_TIME = 33
        private const val LAST_SEEN_COMPLETE = 34
        private const val ACTIVE_DURATION = 35
        private const val FINISHED_DURATION = 36
        private const val SEEDING_DURATION = 37
        private const val STORAGE_MODE = 38
        private const val DISTRIBUTED_COPIES_PPM = 39
        private const val FLAGS = 40
        private const val ERROR_CODE = 41
        private const val ERROR_FILE_INDEX = 42
        private const val IS_SEEDING = 43
        private const val IS_FINISHED = 44
        private const val HAS_METADATA = 45
        private const val HAS_INCOMING = 46
        private const val MOVING_STORAGE = 47
        private const val NEED_SAVE_RESUME = 48
        private const val ANNOUNCING_TO_TRACKERS = 49
        private const val ANNOUNCING_TO_LSD = 50
        private const val ANNOUNCING_TO_DHT = 51

        /** The number of fields the shim promises; a mismatch is a build error. */
        internal const val FIELD_COUNT = 52

        private const val STR_NAME = 0
        private const val STR_SAVE_PATH = 1
        private const val STR_CURRENT_TRACKER = 2
        private const val STR_ERROR = 3

        /**
         * Reads a `lt_status*` into an immutable snapshot.
         *
         * Does not take ownership: the caller still has to release [ptr].
         */
        @OptIn(LibtorrentInternalApi::class)
        fun read(ptr: Long): TorrentStatus {
            val f = Native.statusGetFields(ptr)
            check(f.size >= FIELD_COUNT) {
                "native status has ${f.size} fields, expected at least $FIELD_COUNT -- " +
                    "the shim and TorrentStatus.kt are out of sync"
            }
            val v1 = Native.statusInfoHashV1(ptr)
            val v2 = Native.statusInfoHashV2(ptr)
            return TorrentStatus(
                name = Native.statusGetString(ptr, STR_NAME).orEmpty(),
                savePath = Native.statusGetString(ptr, STR_SAVE_PATH).orEmpty(),
                currentTracker = Native.statusGetString(ptr, STR_CURRENT_TRACKER).orEmpty(),
                infoHash = if (v1 == null && v2 == null) null else InfoHash(v1, v2),
                state = TorrentState.fromNative(f[STATE].toInt()),
                progress = f[PROGRESS_PPM].toFloat() / 1_000_000f,
                progressPpm = f[PROGRESS_PPM].toInt(),
                downloadRate = f[DOWNLOAD_RATE].toInt(),
                uploadRate = f[UPLOAD_RATE].toInt(),
                downloadPayloadRate = f[DOWNLOAD_PAYLOAD_RATE].toInt(),
                uploadPayloadRate = f[UPLOAD_PAYLOAD_RATE].toInt(),
                totalDownload = f[TOTAL_DOWNLOAD],
                totalUpload = f[TOTAL_UPLOAD],
                totalPayloadDownload = f[TOTAL_PAYLOAD_DOWNLOAD],
                totalPayloadUpload = f[TOTAL_PAYLOAD_UPLOAD],
                totalDone = f[TOTAL_DONE],
                total = f[TOTAL],
                totalWantedDone = f[TOTAL_WANTED_DONE],
                totalWanted = f[TOTAL_WANTED],
                allTimeUpload = f[ALL_TIME_UPLOAD],
                allTimeDownload = f[ALL_TIME_DOWNLOAD],
                totalFailedBytes = f[TOTAL_FAILED_BYTES],
                totalRedundantBytes = f[TOTAL_REDUNDANT_BYTES],
                numPeers = f[NUM_PEERS].toInt(),
                numSeeds = f[NUM_SEEDS].toInt(),
                numComplete = f[NUM_COMPLETE].toInt(),
                numIncomplete = f[NUM_INCOMPLETE].toInt(),
                listSeeds = f[LIST_SEEDS].toInt(),
                listPeers = f[LIST_PEERS].toInt(),
                connectCandidates = f[CONNECT_CANDIDATES].toInt(),
                numPieces = f[NUM_PIECES].toInt(),
                numUploads = f[NUM_UPLOADS].toInt(),
                numConnections = f[NUM_CONNECTIONS].toInt(),
                uploadsLimit = f[UPLOADS_LIMIT].toInt(),
                connectionsLimit = f[CONNECTIONS_LIMIT].toInt(),
                blockSize = f[BLOCK_SIZE].toInt(),
                queuePosition = f[QUEUE_POSITION].toInt(),
                addedTime = f[ADDED_TIME],
                completedTime = f[COMPLETED_TIME],
                lastSeenComplete = f[LAST_SEEN_COMPLETE],
                activeDuration = f[ACTIVE_DURATION],
                finishedDuration = f[FINISHED_DURATION],
                seedingDuration = f[SEEDING_DURATION],
                storageMode = StorageMode.fromNative(f[STORAGE_MODE].toInt()),
                distributedCopies = f[DISTRIBUTED_COPIES_PPM].toFloat() / 1_000_000f,
                flags = TorrentFlags(f[FLAGS]),
                errorCode = f[ERROR_CODE].toInt(),
                error = Native.statusGetString(ptr, STR_ERROR).orEmpty(),
                errorFileIndex = f[ERROR_FILE_INDEX].toInt(),
                isSeeding = f[IS_SEEDING] != 0L,
                isFinished = f[IS_FINISHED] != 0L,
                hasMetadata = f[HAS_METADATA] != 0L,
                hasIncoming = f[HAS_INCOMING] != 0L,
                movingStorage = f[MOVING_STORAGE] != 0L,
                needSaveResume = f[NEED_SAVE_RESUME] != 0L,
                announcingToTrackers = f[ANNOUNCING_TO_TRACKERS] != 0L,
                announcingToLsd = f[ANNOUNCING_TO_LSD] != 0L,
                announcingToDht = f[ANNOUNCING_TO_DHT] != 0L,
            )
        }
    }
}
