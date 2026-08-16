package ac.cinema.libtorrent

import kotlin.jvm.JvmInline

/**
 * A BitTorrent info-hash.
 *
 * v2 torrents carry a 32-byte SHA-256 hash; v1 torrents a 20-byte SHA-1. A
 * hybrid torrent has both, and either can be used to identify it.
 */
public class InfoHash internal constructor(
    /** SHA-1 (20 bytes), or `null` for a v2-only torrent. */
    public val v1: ByteArray?,
    /** SHA-256 (32 bytes), or `null` for a v1-only torrent. */
    public val v2: ByteArray?,
) {
    init {
        require(v1 != null || v2 != null) { "an info-hash must have a v1 or a v2 component" }
        require(v1 == null || v1.size == 20) { "v1 info-hash must be 20 bytes, was ${v1?.size}" }
        require(v2 == null || v2.size == 32) { "v2 info-hash must be 32 bytes, was ${v2?.size}" }
    }

    /** The v2 hash when present, otherwise v1 -- matching libtorrent's `get_best()`. */
    public val best: ByteArray get() = v2 ?: v1!!

    /** Lower-case hex of [best]. */
    public override fun toString(): String = best.toHex()

    /** Lower-case hex of [v1], or `null`. */
    public fun v1Hex(): String? = v1?.toHex()

    /** Lower-case hex of [v2], or `null`. */
    public fun v2Hex(): String? = v2?.toHex()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is InfoHash) return false
        // Torrents are the same when either component matches: a hybrid torrent
        // and its v1-only form refer to the same content.
        if (v1 != null && other.v1 != null) return v1.contentEquals(other.v1)
        if (v2 != null && other.v2 != null) return v2.contentEquals(other.v2)
        return false
    }

    override fun hashCode(): Int {
        // Must agree with equals() for hybrid/v1 pairs, so key off v1 when there
        // is one and fall back to v2 only for v2-only torrents.
        val basis = v1 ?: v2!!
        return basis.take(4).fold(0) { acc, b -> acc * 31 + b }
    }

    public companion object {
        /** Parses a 40-character (v1) or 64-character (v2) hex string. */
        public fun fromHex(hex: String): InfoHash {
            val bytes = hex.hexToBytes()
            return when (bytes.size) {
                20 -> InfoHash(bytes, null)
                32 -> InfoHash(null, bytes)
                else -> throw IllegalArgumentException(
                    "expected 40 or 64 hex characters, got ${hex.length}"
                )
            }
        }
    }
}

private const val HEX = "0123456789abcdef"

internal fun ByteArray.toHex(): String {
    val sb = StringBuilder(size * 2)
    for (b in this) {
        val v = b.toInt() and 0xff
        sb.append(HEX[v ushr 4]).append(HEX[v and 0x0f])
    }
    return sb.toString()
}

internal fun String.hexToBytes(): ByteArray {
    require(length % 2 == 0) { "hex string must have an even length" }
    return ByteArray(length / 2) { i ->
        val hi = HEX.indexOf(this[i * 2].lowercaseChar())
        val lo = HEX.indexOf(this[i * 2 + 1].lowercaseChar())
        require(hi >= 0 && lo >= 0) { "invalid hex character in \"$this\"" }
        ((hi shl 4) or lo).toByte()
    }
}

/** What a torrent is currently doing. Mirrors libtorrent's `torrent_status::state_t`. */
public enum class TorrentState {
    /** Verifying files already on disk against the torrent's piece hashes. */
    CheckingFiles,

    /** Fetching metadata from peers; only happens for magnet links. */
    DownloadingMetadata,

    /** The normal downloading state. */
    Downloading,

    /** Everything wanted has been downloaded, but some files are deselected. */
    Finished,

    /** The whole torrent is present and being uploaded. */
    Seeding,

    /** Checking the fast-resume data before starting. */
    CheckingResumeData,

    /** A state this binding does not recognise. */
    Unknown,
    ;

    internal companion object {
        fun fromNative(value: Int): TorrentState =
            entries.getOrElse(value) { Unknown }
    }
}

/** How storage is allocated on disk. */
public enum class StorageMode {
    /** Pre-allocate the full size up front. */
    Allocate,

    /** Use sparse files; the default and usually the right choice. */
    Sparse,
    ;

    internal val nativeValue: Int get() = ordinal

    internal companion object {
        fun fromNative(value: Int): StorageMode = entries.getOrElse(value) { Sparse }
    }
}

/**
 * Download priority for a file or piece.
 *
 * libtorrent accepts 0..7; the named values are the common choices. Use
 * [of] for a value in between.
 */
public class Priority private constructor(public val value: Int) {
    init {
        require(value in 0..7) { "priority must be in 0..7, was $value" }
    }

    override fun equals(other: Any?): Boolean = other is Priority && other.value == value
    override fun hashCode(): Int = value
    override fun toString(): String = when (value) {
        0 -> "DontDownload"
        1 -> "Low"
        4 -> "Default"
        7 -> "Top"
        else -> "Priority($value)"
    }

    public companion object {
        /** Do not download this file or piece at all. */
        public val DontDownload: Priority = Priority(0)

        /** Download, but after everything of normal priority. */
        public val Low: Priority = Priority(1)

        /** The normal priority every file starts at. */
        public val Default: Priority = Priority(4)

        /** Download ahead of everything else. */
        public val Top: Priority = Priority(7)

        public fun of(value: Int): Priority = Priority(value)
    }
}

/**
 * Per-torrent flags. Combine with [or] and test with [contains].
 *
 * Values match libtorrent's `torrent_flags_t` bit positions.
 */
@JvmInline
public value class TorrentFlags(public val bits: Long) {
    public infix fun or(other: TorrentFlags): TorrentFlags = TorrentFlags(bits or other.bits)
    public infix fun and(other: TorrentFlags): TorrentFlags = TorrentFlags(bits and other.bits)
    public operator fun contains(other: TorrentFlags): Boolean = (bits and other.bits) == other.bits
    public fun without(other: TorrentFlags): TorrentFlags = TorrentFlags(bits and other.bits.inv())

    override fun toString(): String {
        val names = NAMES.filter { (flag, _) -> (bits and flag) != 0L }.map { it.second }
        return if (names.isEmpty()) "TorrentFlags(none)" else "TorrentFlags(${names.joinToString("|")})"
    }

    public companion object {
        public val None: TorrentFlags = TorrentFlags(0)

        /** Assume the files on disk are complete and skip checking. */
        public val SeedMode: TorrentFlags = TorrentFlags(1L shl 0)

        /** Upload only; do not request anything from peers. */
        public val UploadMode: TorrentFlags = TorrentFlags(1L shl 1)

        /** Only download pieces that can be traded for uploads. */
        public val ShareMode: TorrentFlags = TorrentFlags(1L shl 2)

        /** Apply the session IP filter to this torrent. */
        public val ApplyIpFilter: TorrentFlags = TorrentFlags(1L shl 3)

        /** Start the torrent paused. */
        public val Paused: TorrentFlags = TorrentFlags(1L shl 4)

        /** Let libtorrent's queueing logic start and stop this torrent. */
        public val AutoManaged: TorrentFlags = TorrentFlags(1L shl 5)

        /** Fail `addTorrent` instead of returning the existing handle. */
        public val DuplicateIsError: TorrentFlags = TorrentFlags(1L shl 6)

        /** Post a state-update alert whenever this torrent changes. */
        public val UpdateSubscribe: TorrentFlags = TorrentFlags(1L shl 7)

        /** Distribute pieces one at a time to seed a swarm efficiently. */
        public val SuperSeeding: TorrentFlags = TorrentFlags(1L shl 8)

        /** Request pieces in order, for streaming. */
        public val SequentialDownload: TorrentFlags = TorrentFlags(1L shl 9)

        /** Pause again as soon as checking finishes. */
        public val StopWhenReady: TorrentFlags = TorrentFlags(1L shl 10)

        /** Replace the torrent's trackers rather than merging with them. */
        public val OverrideTrackers: TorrentFlags = TorrentFlags(1L shl 11)

        /** Replace the torrent's web seeds rather than merging with them. */
        public val OverrideWebSeeds: TorrentFlags = TorrentFlags(1L shl 12)

        /** Set when there is state worth saving via `saveResumeData`. */
        public val NeedSaveResume: TorrentFlags = TorrentFlags(1L shl 13)

        /** Do not announce this torrent to the DHT. */
        public val DisableDht: TorrentFlags = TorrentFlags(1L shl 19)

        /** Do not announce this torrent over local service discovery. */
        public val DisableLsd: TorrentFlags = TorrentFlags(1L shl 20)

        /** Do not exchange peers for this torrent. */
        public val DisablePex: TorrentFlags = TorrentFlags(1L shl 21)

        /** Trust the resume data and skip re-hashing. */
        public val NoVerifyFiles: TorrentFlags = TorrentFlags(1L shl 22)

        /** New files default to [Priority.DontDownload]. */
        public val DefaultDontDownload: TorrentFlags = TorrentFlags(1L shl 23)

        /** libtorrent's default set: auto-managed with the IP filter applied. */
        public val Default: TorrentFlags = UpdateSubscribe or AutoManaged or ApplyIpFilter

        /** Mask covering every flag libtorrent defines, for wholesale replacement. */
        internal const val ALL_MASK: Long = 0xffffffffL

        private val NAMES: List<Pair<Long, String>> = listOf(
            SeedMode.bits to "SeedMode",
            UploadMode.bits to "UploadMode",
            ShareMode.bits to "ShareMode",
            ApplyIpFilter.bits to "ApplyIpFilter",
            Paused.bits to "Paused",
            AutoManaged.bits to "AutoManaged",
            DuplicateIsError.bits to "DuplicateIsError",
            UpdateSubscribe.bits to "UpdateSubscribe",
            SuperSeeding.bits to "SuperSeeding",
            SequentialDownload.bits to "SequentialDownload",
            StopWhenReady.bits to "StopWhenReady",
            OverrideTrackers.bits to "OverrideTrackers",
            OverrideWebSeeds.bits to "OverrideWebSeeds",
            NeedSaveResume.bits to "NeedSaveResume",
            DisableDht.bits to "DisableDht",
            DisableLsd.bits to "DisableLsd",
            DisablePex.bits to "DisablePex",
            NoVerifyFiles.bits to "NoVerifyFiles",
            DefaultDontDownload.bits to "DefaultDontDownload",
        )
    }
}

/**
 * Which alerts libtorrent should post.
 *
 * The default is [Status] plus [Error]; the log categories are very chatty and
 * should only be enabled while debugging.
 */
@JvmInline
public value class AlertCategory(public val bits: Int) {
    public infix fun or(other: AlertCategory): AlertCategory = AlertCategory(bits or other.bits)
    public operator fun contains(other: AlertCategory): Boolean =
        (bits and other.bits) == other.bits

    public companion object {
        public val Error: AlertCategory = AlertCategory(1 shl 0)
        public val Peer: AlertCategory = AlertCategory(1 shl 1)
        public val PortMapping: AlertCategory = AlertCategory(1 shl 2)
        public val Storage: AlertCategory = AlertCategory(1 shl 3)
        public val Tracker: AlertCategory = AlertCategory(1 shl 4)
        public val Connect: AlertCategory = AlertCategory(1 shl 5)
        public val Status: AlertCategory = AlertCategory(1 shl 6)
        public val IpBlock: AlertCategory = AlertCategory(1 shl 8)
        public val PerformanceWarning: AlertCategory = AlertCategory(1 shl 9)
        public val Dht: AlertCategory = AlertCategory(1 shl 10)
        public val Stats: AlertCategory = AlertCategory(1 shl 11)
        public val SessionLog: AlertCategory = AlertCategory(1 shl 13)
        public val TorrentLog: AlertCategory = AlertCategory(1 shl 14)
        public val PeerLog: AlertCategory = AlertCategory(1 shl 15)
        public val IncomingRequest: AlertCategory = AlertCategory(1 shl 16)
        public val DhtLog: AlertCategory = AlertCategory(1 shl 17)
        public val DhtOperation: AlertCategory = AlertCategory(1 shl 18)
        public val PortMappingLog: AlertCategory = AlertCategory(1 shl 19)
        public val PickerLog: AlertCategory = AlertCategory(1 shl 20)
        public val FileProgress: AlertCategory = AlertCategory(1 shl 21)
        public val PieceProgress: AlertCategory = AlertCategory(1 shl 22)
        public val Upload: AlertCategory = AlertCategory(1 shl 23)
        public val BlockProgress: AlertCategory = AlertCategory(1 shl 24)

        /** Everything, including the log categories. Expect a lot of traffic. */
        public val All: AlertCategory = AlertCategory(-1)

        /** libtorrent's default: errors and status changes. */
        public val Default: AlertCategory = Error or Status
    }
}

/** One file inside a torrent. */
public class FileEntry internal constructor(
    /** Index of this file, as used by [TorrentHandle.setFilePriority]. */
    public val index: Int,
    /** Path relative to the torrent's save path, using `/` separators. */
    public val path: String,
    /** The final path component. */
    public val name: String,
    /** Size in bytes. */
    public val size: Long,
    /** Byte offset of this file within the torrent's flat byte stream. */
    public val offset: Long,
) {
    override fun toString(): String = "FileEntry(#$index $path, $size bytes)"
}

/** A tracker announced for a torrent. */
public class TrackerEntry internal constructor(
    public val url: String,
    /** Trackers in a lower tier are tried first. */
    public val tier: Int,
) {
    override fun toString(): String = "TrackerEntry($url, tier=$tier)"
}

/** A snapshot of one connected peer. */
public class PeerInfo internal constructor(
    /** Numeric IP address. */
    public val address: String,
    public val port: Int,
    /** The peer's self-reported client name, e.g. "libtorrent/2.0.11". */
    public val client: String,
    public val downloadRate: Int,
    public val uploadRate: Int,
    public val payloadDownloadRate: Int,
    public val payloadUploadRate: Int,
    public val totalDownload: Long,
    public val totalUpload: Long,
    /** How much of the torrent this peer has, 0.0 to 1.0. */
    public val progress: Float,
    /** Round-trip time in milliseconds, or 0 when not yet measured. */
    public val rtt: Int,
    public val numPieces: Int,
    public val downloadQueueLength: Int,
    public val uploadQueueLength: Int,
    /** Raw `peer_info::flags` bits, for callers that need the detail. */
    public val flags: Long,
    /** Raw `peer_info::source` bits: how this peer was discovered. */
    public val source: Long,
) {
    override fun toString(): String = "PeerInfo($address:$port, $client, ${(progress * 100).toInt()}%)"
}
