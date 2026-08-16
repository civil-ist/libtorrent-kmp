package ac.cinema.libtorrent

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * End-to-end tests against the real native library.
 *
 * These exercise the whole stack -- Kotlin, the binding, the C shim and
 * libtorrent -- without touching the network. Anything requiring peers would be
 * flaky, so the coverage here is parsing, configuration and lifecycle.
 */
class LibtorrentTest {

    // A well-known public-domain torrent; used only as a parseable magnet link.
    private val magnet =
        "magnet:?xt=urn:btih:dd8255ecdc7ca55fb0bbf81323d87062db1f6d1c" +
            "&dn=Big+Buck+Bunny" +
            "&tr=udp%3A%2F%2Ftracker.openbittorrent.com%3A80"

    private val magnetHashHex = "dd8255ecdc7ca55fb0bbf81323d87062db1f6d1c"

    @Test
    fun reportsLibtorrentVersion() {
        assertTrue(Libtorrent.version.startsWith("2."), "unexpected version ${Libtorrent.version}")
        assertTrue(Libtorrent.versionNumber > 0)
    }

    @Test
    fun isBuiltWithTls() {
        // BoringSSL is cross-built for every target rather than taken from the
        // host, so this must hold identically everywhere -- a platform where it
        // did not would fail HTTPS tracker announces at runtime instead.
        assertTrue(
            Libtorrent.hasSsl,
            "expected a TLS-enabled build; HTTPS trackers and SSL torrents would be unavailable"
        )
    }

    @Test
    fun opensAnSslListenSocket() {
        // The strongest offline proof that the TLS library actually works
        // rather than merely linking: an "s" port suffix makes libtorrent build
        // an SSL context and bind an SSL listen socket. Without a usable TLS
        // backend the port stays 0.
        val settings = SessionSettings.build {
            listenInterfaces = "127.0.0.1:0,127.0.0.1:0s"
            enableDht = false
            enableLsd = false
            enableUpnp = false
            enableNatPmp = false
            alertMask = AlertCategory.Status or AlertCategory.Error
        }
        Session.open(settings).use { session ->
            val opened = pollUntil { session.sslListenPort() > 0 }
            assertTrue(
                opened,
                "expected an SSL listen socket; TLS backend may be missing or non-functional"
            )
        }
    }

    @Test
    fun acceptsHttpsTrackers() {
        // A torrent whose announce URL is https:// parses and keeps that
        // tracker. Nothing is announced here -- the tests never touch the
        // network -- but combined with isBuiltWithTls this covers the path that
        // silently failed when no TLS library was linked.
        val info = TorrentInfo.fromBytes(
            minimalTorrent(announce = "https://tracker.example.com/announce")
        )
        assertEquals(1, info.trackers.size)
        assertEquals("https://tracker.example.com/announce", info.trackers[0].url)

        withOfflineSession { session ->
            AddTorrentParams.fromTorrentBytes(
                minimalTorrent(announce = "https://tracker.example.com/announce")
            ).use { params ->
                params.savePath = tempDir()
                params.flags = TorrentFlags.Paused or TorrentFlags.UploadMode
                session.addTorrent(params).use { torrent ->
                    assertTrue(torrent.isValid)
                    assertEquals(
                        "https://tracker.example.com/announce",
                        torrent.torrentInfo?.trackers?.firstOrNull()?.url
                    )
                    session.removeTorrent(torrent)
                }
            }
        }
    }

    @Test
    fun parsesMagnetUri() {
        val hash = Libtorrent.parseMagnetUri(magnet)
        assertEquals(magnetHashHex, hash.v1Hex())
        assertNull(hash.v2)
    }

    @Test
    fun rejectsMalformedMagnetUri() {
        assertFailsWith<LibtorrentException> { Libtorrent.parseMagnetUri("not-a-magnet-link") }
    }

    @Test
    fun roundTripsInfoHashHex() {
        val hash = InfoHash.fromHex(magnetHashHex)
        assertEquals(magnetHashHex, hash.toString())
        assertEquals(hash, InfoHash.fromHex(magnetHashHex.uppercase()))
    }

    @Test
    fun readsMagnetParams() {
        AddTorrentParams.fromMagnet(magnet).use { params ->
            assertEquals("Big Buck Bunny", params.name)
            assertEquals(magnetHashHex, params.infoHash?.v1Hex())
            // A bare magnet link has no metadata until peers supply it.
            assertNull(params.torrentInfo)

            params.savePath = "/tmp/libtorrent-kmp-test"
            assertEquals("/tmp/libtorrent-kmp-test", params.savePath)

            assertContains(params.toMagnetUri(), magnetHashHex)
        }
    }

    @Test
    fun readsAndWritesSettingsByName() {
        SessionSettings.create().use { settings ->
            settings.setInt("download_rate_limit", 1024 * 1024)
            assertEquals(1024 * 1024, settings.getInt("download_rate_limit"))

            settings.setBool("enable_dht", false)
            assertEquals(false, settings.getBool("enable_dht"))

            settings.setString("user_agent", "libtorrent-kmp-test/1.0")
            assertEquals("libtorrent-kmp-test/1.0", settings.getString("user_agent"))
        }
    }

    @Test
    fun exposesNamedSettingsShortcuts() {
        SessionSettings.create().use { settings ->
            settings.uploadRateLimit = 4096
            assertEquals(4096, settings.uploadRateLimit)

            settings.alertMask = AlertCategory.Status or AlertCategory.Error
            assertTrue(AlertCategory.Status in settings.alertMask)
            assertTrue(AlertCategory.Error in settings.alertMask)
            assertTrue(AlertCategory.PeerLog !in settings.alertMask)
        }
    }

    @Test
    fun rejectsUnknownSetting() {
        SessionSettings.create().use { settings ->
            assertFailsWith<IllegalArgumentException> { settings.setInt("no_such_setting", 1) }
        }
    }

    @Test
    fun rejectsSettingUsedWithWrongType() {
        SessionSettings.create().use { settings ->
            // download_rate_limit is an int, not a bool.
            assertFailsWith<IllegalArgumentException> { settings.setBool("download_rate_limit", true) }
        }
    }

    @Test
    fun startsAndStopsSession() {
        val settings = SessionSettings.build {
            // Port 0 lets the OS pick, so tests never collide.
            listenInterfaces = "127.0.0.1:0"
            enableDht = false
            enableLsd = false
            enableUpnp = false
            enableNatPmp = false
        }
        Session.open(settings).use { session ->
            assertTrue(session.isValid)
            assertTrue(session.torrents().isEmpty())

            session.pause()
            assertTrue(session.isPaused())
            session.resume()
            assertTrue(!session.isPaused())
        }
    }

    @Test
    fun addsMagnetTorrentAndReadsStatus() {
        withOfflineSession { session ->
            AddTorrentParams.fromMagnet(magnet).use { params ->
                params.savePath = tempDir()
                // Nothing should reach the network during the test.
                params.flags = TorrentFlags.Paused or TorrentFlags.UploadMode

                session.addTorrent(params).use { torrent ->
                    assertTrue(torrent.isValid)
                    assertEquals(magnetHashHex, torrent.infoHash?.v1Hex())

                    val status = torrent.status()
                    assertEquals("Big Buck Bunny", status.name)
                    assertEquals(tempDir(), status.savePath)
                    // No metadata yet, so libtorrent is in the metadata state.
                    assertEquals(TorrentState.DownloadingMetadata, status.state)
                    assertTrue(!status.hasMetadata)
                    assertEquals(0L, status.totalDone)

                    val listed = session.torrents()
                    try {
                        assertEquals(1, listed.size)
                        assertEquals(torrent.infoHash, listed[0].infoHash)
                    } finally {
                        listed.forEach { it.close() }
                    }

                    session.removeTorrent(torrent)
                }
            }
        }
    }

    @Test
    fun findsTorrentByInfoHash() {
        withOfflineSession { session ->
            AddTorrentParams.fromMagnet(magnet).use { params ->
                params.savePath = tempDir()
                params.flags = TorrentFlags.Paused
                session.addTorrent(params).use { added ->
                    val found = session.findTorrent(InfoHash.fromHex(magnetHashHex))
                    assertNotNull(found, "torrent should be findable by its info-hash")
                    found.use { assertEquals(added.infoHash, it.infoHash) }

                    val missing = session.findTorrent(
                        InfoHash.fromHex("0".repeat(40))
                    )
                    assertNull(missing)
                }
            }
        }
    }

    @Test
    fun deliversAlertsForAddedTorrent() {
        val settings = offlineSettings().apply {
            alertMask = AlertCategory.Status or AlertCategory.Error
        }
        Session.open(settings).use { session ->
            AddTorrentParams.fromMagnet(magnet).use { params ->
                params.savePath = tempDir()
                params.flags = TorrentFlags.Paused
                session.addTorrentAsync(params)
            }

            // add_torrent_alert is posted from libtorrent's thread, so give it a
            // few rounds rather than assuming it has already arrived.
            val added = pollForAlert<Alert.TorrentAdded>(session)
            assertNotNull(added, "expected a TorrentAdded alert")
            assertTrue(added.succeeded, "adding failed: ${added.error}")
            assertEquals(magnetHashHex, added.torrentInfoHash?.v1Hex())
            assertTrue(added.message.isNotEmpty())
            assertEquals("add_torrent", added.what)
        }
    }

    @Test
    fun postTorrentUpdatesDeliversStatuses() {
        withOfflineSession(AlertCategory.Status) { session ->
            AddTorrentParams.fromMagnet(magnet).use { params ->
                params.savePath = tempDir()
                // UpdateSubscribe has to survive: without it libtorrent leaves
                // this torrent out of every state_update_alert.
                params.flags = TorrentFlags.Default or TorrentFlags.Paused
                session.addTorrent(params).use {
                    session.postTorrentUpdates()
                    val update = pollForAlert<Alert.StateUpdate>(session)
                    assertNotNull(update, "expected a StateUpdate alert")
                    assertEquals(1, update.statuses.size)
                    assertEquals(magnetHashHex, update.statuses[0].infoHash?.v1Hex())
                }
            }
        }
    }

    @Test
    fun sessionOpensAListenSocket() {
        // Proves the binding starts a real libtorrent session rather than just
        // parsing: libtorrent has to bind a socket and report it back.
        val settings = SessionSettings.build {
            listenInterfaces = "127.0.0.1:0"
            enableDht = false
            enableLsd = false
            enableUpnp = false
            enableNatPmp = false
            alertMask = AlertCategory.Status or AlertCategory.Error
        }
        Session.open(settings).use { session ->
            val listening = pollForAlert<Alert.ListenSucceeded>(session)
            assertNotNull(listening, "expected libtorrent to open a listen socket")
            assertTrue(listening.port > 0, "an ephemeral port should have been assigned")
            assertEquals("127.0.0.1", listening.address)

            assertTrue(session.isListening())
            assertTrue(session.listenPort() > 0)
        }
    }

    @Test
    fun collectsSessionStatsCounters() {
        withOfflineSession(AlertCategory.Stats) { session ->
            session.postSessionStats()
            val stats = pollForAlert<Alert.SessionStats>(session)
            assertNotNull(stats, "expected a SessionStats alert")
            assertEquals(Session.statsCount(), stats.counters.size)

            // The counter index has to line up with the name table, which is
            // exactly what went wrong when the shim indexed the raw metrics
            // vector instead of by value_index.
            val index = Session.statsIndexByName("peer.num_peers_connected")
            assertTrue(index in stats.counters.indices)
            assertEquals(0L, stats.counters[index], "an offline session has no peers")
        }
    }

    @Test
    fun sessionStatsCountersAreNamed() {
        val index = Session.statsIndexByName("peer.num_peers_connected")
        assertTrue(index >= 0, "expected a known session-stats counter")
        assertEquals("peer.num_peers_connected", Session.statsName(index))
        assertTrue(Session.statsCount() > index)
    }

    @Test
    fun savesAndRestoresSessionState() {
        val state = Session.open(offlineSettings()).use { it.saveState() }
        assertTrue(state.isNotEmpty())

        Session.restore(state, offlineSettings()).use { restored ->
            assertTrue(restored.isValid)
        }
    }

    @Test
    fun rejectsMalformedSessionState() {
        assertFailsWith<LibtorrentException> {
            Session.restore(byteArrayOf(1, 2, 3, 4)).close()
        }
    }

    @Test
    fun rejectsMalformedTorrentFile() {
        assertFailsWith<LibtorrentException> {
            TorrentInfo.fromBytes(byteArrayOf(0, 1, 2, 3))
        }
    }

    @Test
    fun usingAClosedHandleThrows() {
        val params = AddTorrentParams.fromMagnet(magnet)
        params.close()
        assertFailsWith<ClosedHandleException> { params.savePath }
    }

    @Test
    fun closingTwiceIsSafe() {
        val params = AddTorrentParams.fromMagnet(magnet)
        params.close()
        params.close()
    }

    @Test
    fun torrentFlagsCombineAndTest() {
        val flags = TorrentFlags.Paused or TorrentFlags.SequentialDownload
        assertTrue(TorrentFlags.Paused in flags)
        assertTrue(TorrentFlags.SequentialDownload in flags)
        assertTrue(TorrentFlags.SeedMode !in flags)
        assertTrue(TorrentFlags.Paused !in flags.without(TorrentFlags.Paused))
    }

    @Test
    fun prioritiesAreBounded() {
        assertEquals(4, Priority.Default.value)
        assertEquals(0, Priority.DontDownload.value)
        assertFailsWith<IllegalArgumentException> { Priority.of(8) }
        assertFailsWith<IllegalArgumentException> { Priority.of(-1) }
    }

    @Test
    fun parsesTorrentFileBytes() {
        val info = TorrentInfo.fromBytes(minimalTorrent())

        assertEquals("test.bin", info.name)
        assertEquals(1024L, info.totalSize)
        assertEquals(16384, info.pieceLength)
        assertEquals(1, info.numPieces)
        assertTrue(info.isSingleFile)

        assertEquals(1, info.files.size)
        val file = info.files[0]
        assertEquals("test.bin", file.name)
        assertEquals(1024L, file.size)
        assertEquals(0L, file.offset)

        assertEquals(1, info.trackers.size)
        assertEquals("http://tracker.example.com/announce", info.trackers[0].url)

        assertNotNull(info.infoHash.v1)
        assertContains(info.magnetUri, info.infoHash.v1Hex()!!)
    }

    @Test
    fun addsTorrentFromParsedTorrentFile() {
        withOfflineSession { session ->
            AddTorrentParams.fromTorrentBytes(minimalTorrent()).use { params ->
                params.savePath = tempDir()
                params.flags = TorrentFlags.Paused or TorrentFlags.UploadMode

                val info = params.torrentInfo
                assertNotNull(info, "params built from a torrent file carry metadata")
                assertEquals("test.bin", info.name)

                session.addTorrent(params).use { torrent ->
                    val status = torrent.status()
                    assertEquals("test.bin", status.name)
                    assertTrue(status.hasMetadata)
                    assertEquals(1024L, status.total)

                    // Priority changes are queued on the session thread, so
                    // this has to wait rather than read straight back.
                    torrent.setFilePriority(0, Priority.Top)
                    val applied = pollUntil { torrent.filePriority(0) == Priority.Top }
                    assertTrue(applied, "file priority should eventually be Top")
                    assertEquals(listOf(Priority.Top), torrent.filePriorities())

                    assertEquals(1, torrent.pieces().size)
                    assertEquals(1, torrent.fileProgress().size)

                    session.removeTorrent(torrent)
                }
            }
        }
    }

    @Test
    fun roundTripsResumeData() {
        // Values set here must survive being written out and read back; before
        // the shim grew getters, these came back as this class's defaults.
        val blob = AddTorrentParams.fromTorrentBytes(minimalTorrent()).use { params ->
            params.savePath = tempDir()
            params.uploadLimit = 4096
            params.downloadLimit = 8192
            params.maxConnections = 17
            params.maxUploads = 3
            params.storageMode = StorageMode.Allocate
            params.writeResumeData()
        }
        assertTrue(blob.isNotEmpty())

        AddTorrentParams.fromResumeData(blob).use { restored ->
            assertEquals(tempDir(), restored.savePath)
            assertEquals(4096, restored.uploadLimit)
            assertEquals(8192, restored.downloadLimit)
            assertEquals(17, restored.maxConnections)
            assertEquals(3, restored.maxUploads)
            assertEquals(StorageMode.Allocate, restored.storageMode)
            // trackerId is deliberately absent: libtorrent does not write it
            // into resume data, so it has to be reapplied on restore.
            assertNotNull(restored.infoHash)
            // Metadata rides along in the resume data, so the torrent does not
            // have to be fetched again.
            assertEquals("test.bin", restored.torrentInfo?.name)
        }
    }

    @Test
    fun deliversResumeDataAlert() {
        withOfflineSession(AlertCategory.Status or AlertCategory.Storage) { session ->
            AddTorrentParams.fromTorrentBytes(minimalTorrent()).use { params ->
                params.savePath = tempDir()
                params.flags = TorrentFlags.Default or TorrentFlags.Paused
                session.addTorrent(params).use { torrent ->
                    torrent.saveResumeData()
                    val alert = pollForAlert<Alert.SaveResumeData>(session)
                    assertNotNull(alert, "expected a SaveResumeData alert")
                    assertTrue(alert.data.isNotEmpty())

                    // The delivered blob must be usable as-is.
                    AddTorrentParams.fromResumeData(alert.data).use { restored ->
                        assertEquals(tempDir(), restored.savePath)
                    }
                }
            }
        }
    }

    // ---- helpers ---------------------------------------------------------

    /**
     * A minimal but valid single-file v1 torrent, built by hand.
     *
     * Avoids checking a binary fixture into the repository and keeps the test
     * independent of any external file.
     */
    private fun minimalTorrent(announce: String = "http://tracker.example.com/announce"): ByteArray {
        val out = mutableListOf<Byte>()
        fun raw(s: String) = s.encodeToByteArray().forEach { out.add(it) }
        fun str(s: String) {
            val b = s.encodeToByteArray()
            raw("${b.size}:")
            b.forEach { out.add(it) }
        }

        raw("d")
        str("announce"); str(announce)
        str("info")
        raw("d")
        str("length"); raw("i1024e")
        str("name"); str("test.bin")
        str("piece length"); raw("i16384e")
        // One piece, so exactly one 20-byte SHA-1. The content never gets
        // verified here, so any 20 bytes will do.
        str("pieces"); raw("20:"); repeat(20) { out.add(0xAB.toByte()) }
        raw("e")
        raw("e")
        return out.toByteArray()
    }

    /** Settings that keep a test session entirely off the network. */
    private fun offlineSettings(): SessionSettings = SessionSettings.build {
        listenInterfaces = "127.0.0.1:0"
        enableDht = false
        enableLsd = false
        enableUpnp = false
        enableNatPmp = false
    }

    private inline fun withOfflineSession(
        alerts: AlertCategory? = null,
        block: (Session) -> Unit,
    ) {
        val settings = offlineSettings()
        if (alerts != null) settings.alertMask = alerts
        Session.open(settings).use(block)
    }

    /** Polls [condition] for a bounded time; true if it became true. */
    private fun pollUntil(rounds: Int = 100, condition: () -> Boolean): Boolean {
        repeat(rounds) {
            if (condition()) return true
            platformSleepMillis(10)
        }
        return condition()
    }

    /** Waits a bounded number of rounds for an alert of type [T]. */
    private inline fun <reified T : Alert> pollForAlert(session: Session, rounds: Int = 50): T? {
        repeat(rounds) {
            session.waitForAlert(timeoutMillis = 100)
            for (alert in session.popAlerts()) {
                if (alert is T) return alert
            }
        }
        return null
    }
}

/** A writable directory for test downloads. */
internal expect fun tempDir(): String

/** Sleeps the current thread; tests poll rather than assume instant effects. */
internal expect fun platformSleepMillis(millis: Long)
