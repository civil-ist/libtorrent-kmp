package ac.cinema.libtorrent

import ac.cinema.libtorrent.internal.LibtorrentInternalApi
import ac.cinema.libtorrent.internal.Native

/**
 * The parsed contents of a `.torrent` file.
 *
 * Fully materialised: reading it does not touch native memory, so there is
 * nothing to close.
 */
public class TorrentInfo internal constructor(
    public val name: String,
    public val infoHash: InfoHash,
    /** Total size of every file in the torrent, in bytes. */
    public val totalSize: Long,
    public val pieceLength: Int,
    public val numPieces: Int,
    /** Free-text comment from the torrent's creator, or empty. */
    public val comment: String,
    /** The program that created the torrent, or empty. */
    public val creator: String,
    /** Unix seconds when the torrent was created, or 0. */
    public val creationDate: Long,
    /** A private torrent must not use DHT, PEX or LSD to find peers. */
    public val isPrivate: Boolean,
    public val files: List<FileEntry>,
    public val trackers: List<TrackerEntry>,
    public val webSeeds: List<String>,
    /** A magnet link for this torrent. */
    public val magnetUri: String,
) {
    /** True when the torrent holds a single file. */
    public val isSingleFile: Boolean get() = files.size == 1

    override fun toString(): String =
        "TorrentInfo($name, ${files.size} file(s), $totalSize bytes, $infoHash)"

    public companion object {
        /**
         * Parses a `.torrent` file from disk.
         *
         * @throws LibtorrentException if the file is missing or malformed.
         */
        @OptIn(LibtorrentInternalApi::class)
        public fun fromFile(path: String): TorrentInfo {
            val ptr = requireHandle(Native.torrentInfoFromFile(path), "torrent info from $path")
            try {
                return read(ptr)
            } finally {
                Native.torrentInfoDestroy(ptr)
            }
        }

        /**
         * Parses the bencoded contents of a `.torrent` file.
         *
         * @throws LibtorrentException if the data is malformed.
         */
        @OptIn(LibtorrentInternalApi::class)
        public fun fromBytes(data: ByteArray): TorrentInfo {
            val ptr = requireHandle(Native.torrentInfoFromBuffer(data), "torrent info")
            try {
                return read(ptr)
            } finally {
                Native.torrentInfoDestroy(ptr)
            }
        }

        /** Reads an `lt_torrent_info*` without taking ownership of it. */
        @OptIn(LibtorrentInternalApi::class)
        internal fun read(ptr: Long): TorrentInfo {
            val files = List(Native.torrentInfoNumFiles(ptr)) { i ->
                FileEntry(
                    index = i,
                    path = Native.torrentInfoFilePath(ptr, i).orEmpty(),
                    name = Native.torrentInfoFileName(ptr, i).orEmpty(),
                    size = Native.torrentInfoFileSize(ptr, i),
                    offset = Native.torrentInfoFileOffset(ptr, i),
                )
            }
            val trackers = List(Native.torrentInfoNumTrackers(ptr)) { i ->
                TrackerEntry(
                    url = Native.torrentInfoTrackerUrl(ptr, i).orEmpty(),
                    tier = Native.torrentInfoTrackerTier(ptr, i),
                )
            }
            val webSeeds = List(Native.torrentInfoNumWebSeeds(ptr)) { i ->
                Native.torrentInfoWebSeedUrl(ptr, i).orEmpty()
            }
            val v1 = Native.torrentInfoInfoHashV1(ptr)
            val v2 = Native.torrentInfoInfoHashV2(ptr)
            check(v1 != null || v2 != null) { "parsed torrent has no info-hash" }
            return TorrentInfo(
                name = Native.torrentInfoName(ptr).orEmpty(),
                infoHash = InfoHash(v1, v2),
                totalSize = Native.torrentInfoTotalSize(ptr),
                pieceLength = Native.torrentInfoPieceLength(ptr),
                numPieces = Native.torrentInfoNumPieces(ptr),
                comment = Native.torrentInfoComment(ptr).orEmpty(),
                creator = Native.torrentInfoCreator(ptr).orEmpty(),
                creationDate = Native.torrentInfoCreationDate(ptr),
                isPrivate = Native.torrentInfoIsPrivate(ptr),
                files = files,
                trackers = trackers,
                webSeeds = webSeeds,
                magnetUri = Native.torrentInfoMakeMagnet(ptr).orEmpty(),
            )
        }
    }
}
