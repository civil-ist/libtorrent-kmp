package ac.cinema.libtorrent

import ac.cinema.libtorrent.internal.LibtorrentInternalApi
import ac.cinema.libtorrent.internal.Native

/** Facts about the bundled libtorrent build. */
public object Libtorrent {

    /** The libtorrent version this was built against, e.g. `"2.0.11"`. */
    @OptIn(LibtorrentInternalApi::class)
    public val version: String
        get() = Native.versionString().orEmpty()

    /** The same version as libtorrent's packed integer form. */
    @OptIn(LibtorrentInternalApi::class)
    public val versionNumber: Int
        get() = Native.versionNum()

    /**
     * True when libtorrent was built against OpenSSL.
     *
     * When false, HTTPS trackers and SSL torrents are unavailable and
     * libtorrent falls back to its built-in SHA-1 and RC4. The prebuilt
     * binaries ship with this off so one build works on every platform; see the
     * README for how to turn it on.
     */
    @OptIn(LibtorrentInternalApi::class)
    public val hasSsl: Boolean
        get() = Native.hasSsl()

    /**
     * Parses a magnet link into an [InfoHash] without starting a session.
     *
     * @throws LibtorrentException if the URI is not a valid magnet link.
     */
    public fun parseMagnetUri(uri: String): InfoHash =
        AddTorrentParams.fromMagnet(uri).use { params ->
            params.infoHash ?: throw LibtorrentException(-1, "magnet URI carries no info-hash")
        }
}
