package dev.together.p2p

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.together.p2p.crypto.CryptoEngine
import dev.together.p2p.crypto.MasterCipher
import dev.together.p2p.crypto.NoiseTestSupport
import dev.together.p2p.location.PulseNotificationHelper
import dev.together.p2p.location.RomanticStatsCalculator
import dev.together.p2p.location.SharedPlaceMonitor
import dev.together.p2p.protocol.FrameCodec
import dev.together.p2p.protocol.NoiseSession
import dev.together.p2p.protocol.PeerMessage
import dev.together.p2p.protocol.PulseType
import dev.together.p2p.protocol.SharedPlacePayload
import dev.together.p2p.storage.AppDatabase
import dev.together.p2p.storage.HistoryOwner
import dev.together.p2p.storage.MovementPointEntity
import dev.together.p2p.storage.OutboxRepository
import dev.together.p2p.storage.PartnerStateEntity
import dev.together.p2p.storage.SecurePrefsStore
import dev.together.p2p.storage.SharedPlaceEntity
import dev.together.p2p.tor.PeerChannelManager
import dev.together.p2p.tor.TorTransportManager
import dev.together.p2p.ui.AppStateCoordinator
import dev.together.p2p.widget.TogetherWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Stage3RomanticFeaturesTest {

    private class TestCipher : MasterCipher {
        private var key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        override fun encrypt(plaintext: ByteArray): ByteArray {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key)
            return byteArrayOf(c.iv.size.toByte()) + c.iv + c.doFinal(plaintext)
        }

        override fun decrypt(blob: ByteArray): ByteArray {
            val n = blob[0].toInt() and 0xFF
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob.copyOfRange(1, 1 + n)))
            return c.doFinal(blob.copyOfRange(1 + n, blob.size))
        }

        override fun deleteKey() {
            key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        }
    }

    @Test
    fun protocolV3PacketsRoundTripAndLegacyPulseCompatDowngradesSafely() {
        assertEquals(PulseType.MISS_YOU, PulseType.HUG.toLegacyCompat())
        assertEquals(PulseType.MISS_YOU, PulseType.THINKING_OF_YOU.toLegacyCompat())
        assertEquals(PulseType.WAVE, PulseType.GOOD_NIGHT.toLegacyCompat())
        assertEquals(PulseType.WAVE, PulseType.WAVE.toLegacyCompat())

        val mood = PeerMessage.MoodNotePacket(
            seqId = 41L,
            emoji = "☕",
            text = "Пью кофе и думаю о тебе",
            updatedAtUtcMs = 1_700_000_000_000L,
            expiresAtUtcMs = 1_700_007_200_000L,
        )
        val decodedMood = PeerMessage.decode(PeerMessage.encode(mood)) as PeerMessage.MoodNotePacket
        assertEquals(mood, decodedMood)
        assertTrue((decodedMood.protocolCaps and PeerMessage.CAP_V3_ROMANTIC) != 0)

        val places = PeerMessage.SharedPlaceSyncPacket(
            seqId = 42L,
            places = listOf(
                SharedPlacePayload(
                    placeId = "home-1",
                    name = "Наш дом",
                    emoji = "🏠",
                    lat = 40.281,
                    lng = 69.622,
                    radiusMeters = 120f,
                    updatedAtUtcMs = 1_700_000_100_000L,
                    isDeleted = false,
                ),
            ),
            syncTimestampUtcMs = 1_700_000_100_000L,
        )
        val decodedPlaces = PeerMessage.decode(PeerMessage.encode(places)) as PeerMessage.SharedPlaceSyncPacket
        assertEquals(places, decodedPlaces)
    }

    @Test
    fun migration3To4PreservesPartnerStateAndCreatesSharedPlacesTable(): Unit = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "mig_v3_v4_${System.nanoTime()}.db"
        val dbFile: File = ctx.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()

        val sqlite = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        sqlite.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `partner_state` (
                `id` INTEGER NOT NULL PRIMARY KEY,
                `displayName` TEXT NOT NULL,
                `lat` REAL,
                `lng` REAL,
                `accuracyMeters` REAL,
                `batteryPct` INTEGER,
                `isCharging` INTEGER NOT NULL,
                `isPaused` INTEGER NOT NULL,
                `lastSeenUtcMs` INTEGER NOT NULL,
                `avatarSha256` TEXT,
                `avatarPath` TEXT,
                `speedMps` REAL NOT NULL DEFAULT 0,
                `bearingDeg` REAL NOT NULL DEFAULT 0,
                `activityState` TEXT NOT NULL DEFAULT 'STILL',
                `lastLocationUtcMs` INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
        )
        sqlite.execSQL(
            "CREATE TABLE IF NOT EXISTS `outbox_queue` (`seqId` INTEGER NOT NULL PRIMARY KEY, `kind` TEXT NOT NULL, `payloadBytes` BLOB NOT NULL, `createdAtMs` INTEGER NOT NULL, `expiresAtMs` INTEGER NOT NULL)",
        )
        sqlite.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `movement_points` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `owner` TEXT NOT NULL,
                `sourceSeqId` INTEGER NOT NULL,
                `lat` REAL NOT NULL,
                `lng` REAL NOT NULL,
                `accuracyMeters` REAL NOT NULL,
                `speedMps` REAL NOT NULL,
                `bearingDeg` REAL NOT NULL,
                `activityState` TEXT NOT NULL,
                `timestampUtcMs` INTEGER NOT NULL,
                `receivedAtUtcMs` INTEGER NOT NULL,
                `isGapBreak` INTEGER NOT NULL,
                `syncState` INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_movement_points_owner_timestampUtcMs` ON `movement_points` (`owner`, `timestampUtcMs`)")
        sqlite.execSQL("CREATE INDEX IF NOT EXISTS `index_movement_points_owner_syncState_timestampUtcMs` ON `movement_points` (`owner`, `syncState`, `timestampUtcMs`)")
        sqlite.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_movement_points_owner_timestampUtcMs_sourceSeqId` ON `movement_points` (`owner`, `timestampUtcMs`, `sourceSeqId`)")
        sqlite.execSQL(
            "CREATE TABLE IF NOT EXISTS `history_sync_state` (`id` INTEGER NOT NULL PRIMARY KEY, `ackedByPartnerUpToTsMs` INTEGER NOT NULL, `partnerLastSyncedTsMs` INTEGER NOT NULL, `lastPrunedAtMs` INTEGER NOT NULL)",
        )
        sqlite.execSQL(
            "INSERT INTO `partner_state` VALUES (1, 'Аня', 40.28, 69.62, 5.0, 90, 0, 0, 1700000000000, NULL, NULL, 0, 0, 'STILL', 1700000000000)",
        )
        sqlite.execSQL("PRAGMA user_version = 3")
        sqlite.close()

        val migrated = Room.databaseBuilder(ctx, AppDatabase::class.java, dbName)
            .allowMainThreadQueries()
            .addMigrations(AppDatabase.MIGRATION_1_2, AppDatabase.MIGRATION_2_3, AppDatabase.MIGRATION_3_4)
            .build()

        try {
            val partner = migrated.partnerDao().getPartnerState()
            assertNotNull(partner)
            assertEquals("Аня", partner!!.displayName)
            assertNull(partner.moodText)
            assertNull(partner.currentPlaceId)

            val place = SharedPlaceEntity(
                placeId = "cafe-1",
                name = "Наше кафе",
                emoji = "☕",
                lat = 40.281,
                lng = 69.622,
                radiusMeters = 100f,
                updatedAtUtcMs = 1_700_000_000_000L,
                isDeleted = false,
            )
            migrated.sharedPlaceDao().upsertAll(listOf(place))
            val active = migrated.sharedPlaceDao().listActiveOnce()
            assertEquals(1, active.size)
            assertEquals("Наше кафе", active[0].name)
        } finally {
            migrated.close()
            dbFile.delete()
        }
    }

    @Test
    fun romanticStatsCalculatorComputesTogetherMinutesWalkedDistanceAndRelationshipDays() {
        assertEquals(1L, RomanticStatsCalculator.calculateRelationshipDays(20_000L, 20_000L))
        assertEquals(101L, RomanticStatsCalculator.calculateRelationshipDays(20_000L, 20_100L))
        assertNull(RomanticStatsCalculator.calculateRelationshipDays(null, 20_100L))
        assertNull(RomanticStatsCalculator.calculateRelationshipDays(20_200L, 20_100L))

        val t0 = 1_700_000_000_000L
        val points = listOf(
            // Both together for 20 minutes (5-minute intervals within <= 50m)
            MovementPointEntity(1, HistoryOwner.SELF, 1, 40.2800, 69.6200, 5f, timestampUtcMs = t0, receivedAtUtcMs = t0),
            MovementPointEntity(2, HistoryOwner.PARTNER, 1, 40.2801, 69.6201, 5f, timestampUtcMs = t0 + 10_000L, receivedAtUtcMs = t0),
            MovementPointEntity(3, HistoryOwner.SELF, 2, 40.2800, 69.6200, 5f, timestampUtcMs = t0 + 10 * 60_000L, receivedAtUtcMs = t0),
            MovementPointEntity(4, HistoryOwner.PARTNER, 2, 40.2801, 69.6201, 5f, timestampUtcMs = t0 + 10 * 60_000L, receivedAtUtcMs = t0),
            MovementPointEntity(5, HistoryOwner.SELF, 3, 40.2800, 69.6200, 5f, timestampUtcMs = t0 + 20 * 60_000L, receivedAtUtcMs = t0),
            MovementPointEntity(6, HistoryOwner.PARTNER, 3, 40.2801, 69.6201, 5f, timestampUtcMs = t0 + 20 * 60_000L, receivedAtUtcMs = t0),
            // Self walks ~111m north later while partner stays behind (gap break at index 7 resets leg)
            MovementPointEntity(7, HistoryOwner.SELF, 4, 40.2810, 69.6200, 5f, timestampUtcMs = t0 + 30 * 60_000L, receivedAtUtcMs = t0),
            // Tiny 2m stationary jitter must be ignored
            MovementPointEntity(8, HistoryOwner.SELF, 5, 40.28101, 69.62001, 5f, timestampUtcMs = t0 + 31 * 60_000L, receivedAtUtcMs = t0),
        )

        val summary = RomanticStatsCalculator.calculateSummary(points)
        assertTrue("Expected ~20 minutes together, got ${summary.togetherMinutes}", summary.togetherMinutes in 18..22)
        assertTrue("Expected ~111m self walk distance, got ${summary.selfDistanceMeters}", summary.selfDistanceMeters in 90.0..140.0)
    }

    @Test
    fun sharedPlaceMonitorDetectsEntryWithHysteresisAndIgnoresPausedOrDeleted() {
        val home = SharedPlaceEntity("p1", "Дом", "🏠", 40.2800, 69.6200, 100f, 1000L, isDeleted = false)
        val deletedWork = SharedPlaceEntity("p2", "Старая работа", "💼", 40.2800, 69.6200, 150f, 1000L, isDeleted = true)
        val places = listOf(home, deletedWork)

        // Enters within 100m
        val enterRes = SharedPlaceMonitor.evaluatePartnerPlace(
            lat = 40.2803,
            lng = 69.6200,
            isPaused = false,
            places = places,
            previousPlaceId = null,
        )
        assertEquals("p1", enterRes.currentPlace?.placeId)
        assertEquals("p1", enterRes.newlyArrivedPlace?.placeId)

        // Moves to 118m (outside 100m, inside 100+35m hysteresis): stays in place, NO duplicate arrival
        val stayRes = SharedPlaceMonitor.evaluatePartnerPlace(
            lat = 40.28106,
            lng = 69.6200,
            isPaused = false,
            places = places,
            previousPlaceId = "p1",
        )
        assertEquals("p1", stayRes.currentPlace?.placeId)
        assertNull(stayRes.newlyArrivedPlace)

        // Paused user hides place presence
        val pausedRes = SharedPlaceMonitor.evaluatePartnerPlace(
            lat = 40.2800,
            lng = 69.6200,
            isPaused = true,
            places = places,
            previousPlaceId = "p1",
        )
        assertNull(pausedRes.currentPlace)
        assertNull(pausedRes.newlyArrivedPlace)
    }

    @Test
    fun pulseNotificationIncludesQuickReplyActionAndPostsArrivalNotification() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        Shadows.shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val shadowNm = Shadows.shadowOf(nm)

        val helper = PulseNotificationHelper(app)
        helper.notifyIncomingPulse(
            PeerMessage.PulsePacket(seqId = 701L, pulseType = PulseType.HUG, timestampUtcMs = 1_700_000_000_000L),
            partnerDisplayName = "Аня",
        )
        helper.notifyPartnerArrivedAtPlace(placeName = "Дом", placeEmoji = "🏠", partnerDisplayName = "Аня")

        val posted = shadowNm.allNotifications
        assertEquals(2, posted.size)
        val pulseNotif = posted.first { it.actions?.isNotEmpty() == true }
        assertEquals(3, pulseNotif.actions.size)
        assertTrue(pulseNotif.actions.any { it.title.toString().contains("Скучаю") })
        assertTrue(pulseNotif.actions.any { it.title.toString().contains("Привет") })
        assertTrue(pulseNotif.actions.any { it.title.toString().contains("Как ты") })
    }

    @Test
    fun widgetProviderBuildsRemoteViewsCleanlyAndMoodNoteClampsAndExpires() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val db = AppDatabase.createInMemory(ctx)
        val prefs = SecurePrefsStore(ctx, TestCipher(), fileName = "stage3_ui_${System.nanoTime()}.enc")
        val coord = AppStateCoordinator(prefs) { OutboxRepository(db.outboxDao()) }

        coord.setRelationshipStartDate(java.time.LocalDate.now().minusDays(99).toEpochDay())
        assertEquals(100L, RomanticStatsCalculator.calculateRelationshipDays(coord.state.value.settings.appSettings.relationshipStartEpochDay))

        val longNote = "Очень длинная любовная заметка о том как проходит день и что мы идём гулять в парк вечером"
        coord.updateSelfMoodNote(emoji = "☕", text = longNote, ttlHours = 2)
        assertEquals("☕", coord.state.value.settings.appSettings.selfMoodEmoji)
        assertTrue(coord.state.value.settings.appSettings.selfMoodText.length <= 64)

        val partner = PartnerStateEntity(
            displayName = "Аня",
            lat = 40.281,
            lng = 69.622,
            accuracyMeters = 10f,
            batteryPct = 88,
            isCharging = false,
            isPaused = false,
            lastSeenUtcMs = System.currentTimeMillis(),
            avatarSha256 = null,
            avatarPath = null,
            moodEmoji = "💕",
            moodText = "Скучаю",
            moodExpiresAtUtcMs = System.currentTimeMillis() + 60_000L,
            currentPlaceId = "p1",
            currentPlaceName = "Дом",
            currentPlaceEmoji = "🏠",
        )
        val rv = TogetherWidgetProvider.buildRemoteViews(
            context = ctx,
            widgetId = 1,
            partner = partner,
            selfLat = 40.280,
            selfLng = 69.620,
            selfPaused = false,
            relationshipDays = 100L,
            nowUtcMs = System.currentTimeMillis(),
        )
        assertNotNull(rv)
        db.close()
    }

    @Test(timeout = 15_000L)
    fun peerChannelManagerGatesV3PacketsUntilPeerAdvertisesV3Capability(): Unit = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefs = SecurePrefsStore(ctx, TestCipher(), fileName = "v3_caps_${System.nanoTime()}.enc")
        val idA = CryptoEngine.generateIdentityKeys()
        val idB = CryptoEngine.generateIdentityKeys()
        val root = CryptoEngine.derivePairRootSecret(
            idA.x25519Private, idA.x25519Public, idB.x25519Public, ByteArray(16) { 5 }, ByteArray(16) { 6 },
        )
        prefs.saveIdentityKeys(idA, CryptoEngine.generateClientAuthKeyPair())
        val db = AppDatabase.createInMemory(ctx)
        val mgr = PeerChannelManager(
            context = ctx,
            scope = scope,
            prefsStore = prefs,
            outboxRepository = OutboxRepository(db.outboxDao()),
            partnerDao = db.partnerDao(),
            torManager = TorTransportManager(ctx, scope),
        )

        val ss = java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())
        var sockB: java.net.Socket? = null
        val t = Thread { sockB = ss.accept() }
        t.start()
        val sockA = java.net.Socket(java.net.InetAddress.getLoopbackAddress(), ss.localPort)
        t.join(2_000)
        ss.close()
        val acceptedB = requireNotNull(sockB)

        var sessA: NoiseSession? = null
        var sessB: NoiseSession? = null
        val t1 = Thread { sessA = NoiseSession.performInitiatorHandshake(sockA.getInputStream(), sockA.getOutputStream(), idA, idB.x25519Public, root, CryptoEngine.generateEphemeralSessionKey()) }
        val t2 = Thread { sessB = NoiseTestSupport.performResponder(acceptedB, idB, idA.x25519Public, root, CryptoEngine.generateEphemeralSessionKey()) }
        t1.start(); t2.start(); t1.join(3_000); t2.join(3_000)
        val sessionA = requireNotNull(sessA)
        val sessionB = requireNotNull(sessB)

        val receivedOnB = java.util.Collections.synchronizedList(mutableListOf<PeerMessage>())
        val readerThread = Thread {
            val inp = acceptedB.getInputStream()
            while (!acceptedB.isClosed) {
                val msg = runCatching { sessionB.decryptMessage(FrameCodec.readFrame(inp)) }.getOrNull() ?: break
                receivedOnB += msg
            }
        }
        readerThread.start()

        mgr.installTestSessionWithDirection(sockA, sessionA, isOutbound = true)

        // Legacy v1.4.0 peer advertises ONLY CAP_V2_FEATURES
        FrameCodec.writeFrame(
            acceptedB.getOutputStream(),
            sessionB.encryptMessage(
                PeerMessage.ProfilePacket(
                    seqId = 1L, displayName = "Аня", avatarSha256 = null, chunkIndex = 0, totalChunks = 1,
                    avatarChunk = ByteArray(0), protocolCaps = PeerMessage.CAP_V2_FEATURES,
                )
            ),
        )
        delay(200L)
        assertFalse(mgr.partnerSupportsV3)

        // Sending MoodNote + HUG to a V2-only peer must hold MoodNote and downgrade HUG -> MISS_YOU
        mgr.sendOrQueue(
            PeerMessage.MoodNotePacket(
                seqId = 10L, emoji = "☕", text = "Кофе", updatedAtUtcMs = 1_700_000_000_000L, expiresAtUtcMs = 0L,
            )
        )
        mgr.sendOrQueue(
            PeerMessage.PulsePacket(
                seqId = 11L, pulseType = PulseType.HUG, timestampUtcMs = 1_700_000_001_000L,
                protocolCaps = PeerMessage.CAP_V2_FEATURES or PeerMessage.CAP_V3_ROMANTIC,
            )
        )
        delay(250L)
        assertFalse("MoodNotePacket must NOT be sent to pre-V3 peer", receivedOnB.any { it is PeerMessage.MoodNotePacket })
        val pulseMsg = receivedOnB.filterIsInstance<PeerMessage.PulsePacket>().firstOrNull()
        assertNotNull(pulseMsg)
        assertEquals(PulseType.MISS_YOU, pulseMsg?.pulseType)

        // Once peer upgrades & sends CAP_V3_ROMANTIC, held MoodNote flushes automatically!
        FrameCodec.writeFrame(
            acceptedB.getOutputStream(),
            sessionB.encryptMessage(
                PeerMessage.ProfilePacket(
                    seqId = 2L, displayName = "Аня", avatarSha256 = null, chunkIndex = 0, totalChunks = 1,
                    avatarChunk = ByteArray(0), protocolCaps = PeerMessage.CAP_V2_FEATURES or PeerMessage.CAP_V3_ROMANTIC,
                )
            ),
        )
        val deadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < deadline && receivedOnB.none { it is PeerMessage.MoodNotePacket }) {
            delay(30L)
        }
        assertTrue(mgr.partnerSupportsV3)
        assertTrue("Queued MoodNote must flush after V3 negotiation", receivedOnB.any { it is PeerMessage.MoodNotePacket })

        runCatching { acceptedB.close(); sockA.close() }
        mgr.stopAll()
        db.close()
        scope.cancel()
    }
}
