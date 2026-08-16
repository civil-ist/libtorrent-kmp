package ac.cinema.libtorrent

import ac.cinema.libtorrent.internal.LibtorrentInternalApi
import ac.cinema.libtorrent.internal.Native

/**
 * libtorrent's `settings_pack`, addressed by name.
 *
 * Starts from libtorrent's defaults, so every setting already has a value.
 * The named properties below cover the settings most clients touch; anything
 * else is reachable through [getInt], [getBool] and [getString] using the names
 * from libtorrent's own documentation, for example:
 *
 * ```
 * settings.setInt("active_downloads", 5)
 * settings.setBool("enable_upnp", false)
 * ```
 *
 * Wraps native memory and must be closed, unless you hand it to
 * [Session.Companion.open], which takes ownership.
 */
@OptIn(LibtorrentInternalApi::class)
public class SessionSettings private constructor(ptr: Long) : AutoCloseable {

    private var handle: Long = ptr

    internal val nativeHandle: Long
        get() = if (handle != 0L) handle else throw ClosedHandleException("SessionSettings")

    // ---- name-addressed access -------------------------------------------

    /**
     * Sets an integer setting.
     *
     * @throws IllegalArgumentException if [name] is not an int setting.
     */
    public fun setInt(name: String, value: Int) {
        Native.settingsSetInt(nativeHandle, resolve(name, TYPE_INT), value)
    }

    /**
     * Sets a boolean setting.
     *
     * @throws IllegalArgumentException if [name] is not a bool setting.
     */
    public fun setBool(name: String, value: Boolean) {
        Native.settingsSetBool(nativeHandle, resolve(name, TYPE_BOOL), value)
    }

    /**
     * Sets a string setting.
     *
     * @throws IllegalArgumentException if [name] is not a string setting.
     */
    public fun setString(name: String, value: String) {
        Native.settingsSetStr(nativeHandle, resolve(name, TYPE_STRING), value)
    }

    /** Reads an integer setting. */
    public fun getInt(name: String): Int =
        Native.settingsGetInt(nativeHandle, resolve(name, TYPE_INT))

    /** Reads a boolean setting. */
    public fun getBool(name: String): Boolean =
        Native.settingsGetBool(nativeHandle, resolve(name, TYPE_BOOL))

    /** Reads a string setting. */
    public fun getString(name: String): String =
        Native.settingsGetStr(nativeHandle, resolve(name, TYPE_STRING)).orEmpty()

    // ---- the settings most clients need ----------------------------------

    /**
     * Which alerts libtorrent posts. Defaults to [AlertCategory.Default].
     *
     * Enabling the log categories produces a great deal of traffic; leave them
     * off outside of debugging.
     */
    public var alertMask: AlertCategory
        get() = AlertCategory(getInt("alert_mask"))
        set(value) = setInt("alert_mask", value.bits)

    /**
     * Interfaces and ports to listen on, e.g. `"0.0.0.0:6881,[::]:6881"`.
     *
     * Use port 0 to let the OS choose. On Android and iOS a fixed low port is
     * often unavailable, so 0 or a high port is the safe choice.
     */
    public var listenInterfaces: String
        get() = getString("listen_interfaces")
        set(value) = setString("listen_interfaces", value)

    /** Session-wide download cap in bytes/second; 0 for unlimited. */
    public var downloadRateLimit: Int
        get() = getInt("download_rate_limit")
        set(value) = setInt("download_rate_limit", value)

    /** Session-wide upload cap in bytes/second; 0 for unlimited. */
    public var uploadRateLimit: Int
        get() = getInt("upload_rate_limit")
        set(value) = setInt("upload_rate_limit", value)

    /** Maximum peer connections across the whole session. */
    public var connectionsLimit: Int
        get() = getInt("connections_limit")
        set(value) = setInt("connections_limit", value)

    /** Number of torrents allowed to download at once when auto-managed. */
    public var activeDownloads: Int
        get() = getInt("active_downloads")
        set(value) = setInt("active_downloads", value)

    /** Number of torrents allowed to seed at once when auto-managed. */
    public var activeSeeds: Int
        get() = getInt("active_seeds")
        set(value) = setInt("active_seeds", value)

    /** Client identity sent to trackers and peers. */
    public var userAgent: String
        get() = getString("user_agent")
        set(value) = setString("user_agent", value)

    /** Take part in the BitTorrent DHT. */
    public var enableDht: Boolean
        get() = getBool("enable_dht")
        set(value) = setBool("enable_dht", value)

    /** Find peers on the local network via local service discovery. */
    public var enableLsd: Boolean
        get() = getBool("enable_lsd")
        set(value) = setBool("enable_lsd", value)

    /** Ask the router to forward the listen port over UPnP. */
    public var enableUpnp: Boolean
        get() = getBool("enable_upnp")
        set(value) = setBool("enable_upnp", value)

    /** Ask the router to forward the listen port over NAT-PMP. */
    public var enableNatPmp: Boolean
        get() = getBool("enable_natpmp")
        set(value) = setBool("enable_natpmp", value)

    /**
     * Seconds a tracker connection waits, after sending a request, before it
     * considers the tracker to have timed out. (libtorrent has no
     * announce-interval setting; the tracker dictates that.)
     */
    public var trackerCompletionTimeout: Int
        get() = getInt("tracker_completion_timeout")
        set(value) = setInt("tracker_completion_timeout", value)

    override fun close() {
        if (handle != 0L) {
            Native.settingsDestroy(handle)
            handle = 0L
        }
    }

    /** Hands the native pointer to a caller that takes over ownership. */
    internal fun release(): Long {
        val h = nativeHandle
        handle = 0L
        return h
    }

    private fun resolve(name: String, expectedType: Int): Int {
        val id = Native.settingByName(name)
        require(id >= 0) { "unknown libtorrent setting \"$name\"" }
        val actual = Native.settingType(id)
        require(actual == expectedType) {
            "libtorrent setting \"$name\" is ${typeName(actual)}, not ${typeName(expectedType)}"
        }
        return id
    }

    public companion object {
        private const val TYPE_STRING = 0
        private const val TYPE_INT = 1
        private const val TYPE_BOOL = 2

        private fun typeName(type: Int): String = when (type) {
            TYPE_STRING -> "a string"
            TYPE_INT -> "an int"
            TYPE_BOOL -> "a bool"
            else -> "of unknown type"
        }

        /** A settings pack holding libtorrent's defaults. */
        public fun create(): SessionSettings =
            SessionSettings(requireHandle(Native.settingsCreate(), "session settings"))

        /** Wraps an `lt_settings*` the caller is handing over. */
        internal fun adopt(ptr: Long): SessionSettings = SessionSettings(ptr)

        /** Creates a settings pack and applies [block] to it. */
        public inline fun build(block: SessionSettings.() -> Unit): SessionSettings {
            val s = create()
            try {
                s.block()
            } catch (t: Throwable) {
                s.close()
                throw t
            }
            return s
        }

        /** True when [name] is a setting libtorrent recognises. */
        public fun isKnownSetting(name: String): Boolean = Native.settingByName(name) >= 0
    }
}
