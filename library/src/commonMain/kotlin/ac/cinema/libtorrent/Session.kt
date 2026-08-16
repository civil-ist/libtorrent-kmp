package ac.cinema.libtorrent

import ac.cinema.libtorrent.internal.LibtorrentInternalApi
import ac.cinema.libtorrent.internal.Native

/**
 * A running libtorrent session: the object that owns the network threads, the
 * DHT, the listen sockets and every torrent.
 *
 * Create one, add torrents, and pump [popAlerts] to learn what happens:
 *
 * ```
 * Session.open().use { session ->
 *     AddTorrentParams.fromMagnet(uri).use { params ->
 *         params.savePath = "/downloads"
 *         session.addTorrent(params).use { torrent ->
 *             while (!torrent.status().isFinished) {
 *                 session.waitForAlert(timeoutMillis = 1000)
 *                 for (alert in session.popAlerts()) println(alert)
 *             }
 *         }
 *     }
 * }
 * ```
 *
 * A session owns real OS resources and must be closed. Closing blocks while
 * libtorrent shuts its threads down, which can take a moment if trackers are
 * mid-announce.
 *
 * The underlying libtorrent session is thread-safe, and so is this wrapper --
 * except for [close], which must not race with other calls.
 */
@OptIn(LibtorrentInternalApi::class)
public class Session private constructor(ptr: Long) : AutoCloseable {

    private var handle: Long = ptr

    private val nativeHandle: Long
        get() = if (handle != 0L) handle else throw ClosedHandleException("Session")

    /** False once the session has been closed or failed to start. */
    public val isValid: Boolean
        get() = handle != 0L && Native.sessionIsValid(handle)

    // ---- lifecycle -------------------------------------------------------

    /** Stops all torrent activity without forgetting any torrents. */
    public fun pause() {
        Native.sessionPause(nativeHandle)
    }

    /** Resumes a paused session. */
    public fun resume() {
        Native.sessionResume(nativeHandle)
    }

    /** True when the whole session is paused. */
    public fun isPaused(): Boolean = Native.sessionIsPaused(nativeHandle)

    /** Applies new settings to the running session. */
    public fun applySettings(settings: SessionSettings) {
        Native.sessionApplySettings(nativeHandle, settings.nativeHandle)
    }

    /**
     * The session's current settings.
     *
     * Returns a fresh copy that the caller must close; changing it has no
     * effect until it is passed back to [applySettings].
     */
    public fun settings(): SessionSettings {
        val ptr = requireHandle(Native.sessionGetSettings(nativeHandle), "session settings")
        return SessionSettings.adopt(ptr)
    }

    /** The port libtorrent is actually listening on, or 0 if not listening. */
    public fun listenPort(): Int = Native.sessionListenPort(nativeHandle)

    /** True once at least one listen socket is open. */
    public fun isListening(): Boolean = Native.sessionIsListening(nativeHandle)

    /** The SSL listen port, or 0 when SSL is unavailable. */
    public fun sslListenPort(): Int = Native.sessionSslListenPort(nativeHandle)

    // ---- torrents --------------------------------------------------------

    /**
     * Adds a torrent and waits for libtorrent to accept it.
     *
     * The returned handle is the caller's to close. [params] is *not* closed.
     *
     * @throws LibtorrentException if the torrent is rejected -- most often
     *   because [AddTorrentParams.savePath] was never set.
     */
    public fun addTorrent(params: AddTorrentParams): TorrentHandle {
        val ptr = Native.sessionAddTorrent(nativeHandle, params.nativeHandle)
        if (ptr == 0L) throw lastError("failed to add torrent")
        return TorrentHandle(ptr)
    }

    /**
     * Adds a torrent without waiting.
     *
     * Completion arrives as [Alert.TorrentAdded]. Prefer this when adding many
     * torrents at once, since [addTorrent] blocks on libtorrent's thread each
     * time.
     */
    public fun addTorrentAsync(params: AddTorrentParams) {
        Native.sessionAsyncAddTorrent(nativeHandle, params.nativeHandle)
    }

    /**
     * Removes a torrent from the session.
     *
     * @param deleteFiles also delete the downloaded data. Completion arrives as
     *   [Alert.TorrentDeleted] or [Alert.TorrentDeleteFailed].
     */
    public fun removeTorrent(torrent: TorrentHandle, deleteFiles: Boolean = false) {
        Native.sessionRemoveTorrent(nativeHandle, torrent.nativeHandle, deleteFiles)
    }

    /**
     * Finds a torrent by info-hash, or returns `null`.
     *
     * Only the v1 hash can be looked up; for a v2-only torrent this always
     * returns `null`. The returned handle is the caller's to close.
     */
    public fun findTorrent(infoHash: InfoHash): TorrentHandle? {
        val v1 = infoHash.v1 ?: return null
        val ptr = Native.sessionFindTorrent(nativeHandle, v1)
        return if (ptr == 0L) null else TorrentHandle(ptr)
    }

    /**
     * Every torrent in the session.
     *
     * Each handle is the caller's to close; [forEachTorrent] does that for you.
     */
    public fun torrents(): List<TorrentHandle> {
        val list = Native.sessionGetTorrents(nativeHandle)
        if (list == 0L) return emptyList()
        try {
            val out = ArrayList<TorrentHandle>(Native.torrentListSize(list))
            for (i in 0 until Native.torrentListSize(list)) {
                val t = Native.torrentListAt(list, i)
                if (t != 0L) out.add(TorrentHandle(t))
            }
            return out
        } finally {
            Native.torrentListDestroy(list)
        }
    }

    /** Runs [block] for every torrent, closing each handle afterwards. */
    public inline fun forEachTorrent(block: (TorrentHandle) -> Unit) {
        val all = torrents()
        try {
            all.forEach(block)
        } finally {
            all.forEach { it.close() }
        }
    }

    // ---- alerts ----------------------------------------------------------

    /**
     * Takes every alert libtorrent has queued.
     *
     * Returns an empty list when there is nothing waiting -- this never blocks.
     * Pair it with [waitForAlert] to avoid spinning.
     *
     * The returned alerts are plain values; nothing has to be released.
     */
    public fun popAlerts(): List<Alert> {
        val q = Native.sessionPopAlerts(nativeHandle)
        if (q == 0L) return emptyList()
        try {
            val n = Native.alertQueueSize(q)
            if (n == 0) return emptyList()
            val out = ArrayList<Alert>(n)
            for (i in 0 until n) {
                val a = Native.alertQueueAt(q, i)
                if (a != 0L) out.add(Alert.read(a))
            }
            return out
        } finally {
            Native.alertQueueDestroy(q)
        }
    }

    /**
     * Blocks until an alert is available or [timeoutMillis] elapses.
     *
     * Returning does not guarantee [popAlerts] will be non-empty, so treat this
     * purely as a way to idle without burning CPU.
     */
    public fun waitForAlert(timeoutMillis: Int) {
        Native.sessionWaitForAlert(nativeHandle, timeoutMillis)
    }

    /**
     * Asks libtorrent to post an [Alert.StateUpdate] with the status of every
     * torrent that has changed.
     *
     * This is much cheaper than calling [TorrentHandle.status] per torrent, and
     * is how a UI should poll.
     *
     * Two things surprise people here. Only torrents carrying
     * [TorrentFlags.UpdateSubscribe] are reported -- it is part of
     * [TorrentFlags.Default], so a torrent added with custom flags that omit it
     * will never appear. And only torrents whose status actually *changed*
     * since the last call are included, so an idle torrent yields nothing. Use
     * [TorrentHandle.status] when you need an unconditional reading.
     */
    public fun postTorrentUpdates() {
        Native.sessionPostTorrentUpdates(nativeHandle)
    }

    /** Asks for an [Alert.SessionStats] carrying the session-wide counters. */
    public fun postSessionStats() {
        Native.sessionPostSessionStats(nativeHandle)
    }

    /** Asks for an [Alert.DhtStats]. */
    public fun postDhtStats() {
        Native.sessionPostDhtStats(nativeHandle)
    }

    // ---- DHT -------------------------------------------------------------

    /** True once the DHT is running. */
    public fun isDhtRunning(): Boolean = Native.sessionIsDhtRunning(nativeHandle)

    /**
     * Adds a DHT bootstrap node.
     *
     * libtorrent ships with sensible defaults, so this is only needed on
     * networks where those hosts are unreachable.
     */
    public fun addDhtNode(host: String, port: Int) {
        Native.sessionAddDhtNode(nativeHandle, host, port)
    }

    // ---- persistence -----------------------------------------------------

    /**
     * Serialises the session's state -- settings, DHT routing table and all.
     *
     * Persist this and pass it to [Session.Companion.restore] on the next run so
     * the DHT does not have to bootstrap from scratch.
     */
    public fun saveState(): ByteArray =
        Native.sessionSaveState(nativeHandle) ?: throw lastError("failed to save session state")

    override fun close() {
        if (handle != 0L) {
            val h = handle
            handle = 0L
            Native.sessionDestroy(h)
        }
    }

    override fun toString(): String =
        if (handle == 0L) "Session(closed)" else "Session(port=${listenPort()})"

    public companion object {
        /**
         * Starts a session.
         *
         * @param settings configuration to start with. The session takes
         *   ownership: do not use or close it afterwards. Pass `null` for
         *   libtorrent's defaults.
         */
        public fun open(settings: SessionSettings? = null): Session {
            val settingsPtr = settings?.release() ?: 0L
            try {
                val ptr = Native.sessionCreate(settingsPtr)
                if (ptr == 0L) throw lastError("failed to start session")
                return Session(ptr)
            } finally {
                if (settingsPtr != 0L) Native.settingsDestroy(settingsPtr)
            }
        }

        /**
         * Starts a session from state saved by [saveState].
         *
         * @param overrides when given, its settings pack **replaces** the
         *   settings persisted in [state] wholesale — settings packs carry no
         *   record of which values were explicitly set, so a partial overlay
         *   is not possible. The session takes ownership.
         * @throws LibtorrentException if [state] is malformed.
         */
        public fun restore(state: ByteArray, overrides: SessionSettings? = null): Session {
            val settingsPtr = overrides?.release() ?: 0L
            try {
                val ptr = Native.sessionCreateFromState(state, settingsPtr)
                if (ptr == 0L) throw lastError("failed to restore session")
                return Session(ptr)
            } finally {
                if (settingsPtr != 0L) Native.settingsDestroy(settingsPtr)
            }
        }

        /** How many counters an [Alert.SessionStats] carries. */
        public fun statsCount(): Int = Native.sessionStatsCount()

        /** The name of counter [index] in an [Alert.SessionStats]. */
        public fun statsName(index: Int): String? = Native.sessionStatsName(index)

        /**
         * The index of a named counter, or -1 if unknown.
         *
         * Look this up once and reuse it; the value is stable for the lifetime
         * of the process.
         */
        public fun statsIndexByName(name: String): Int = Native.sessionStatsIndexByName(name)
    }
}
