package dev.together.p2p

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.view.View
import androidx.test.core.app.ApplicationProvider
import dev.together.p2p.crypto.CryptoEngine
import dev.together.p2p.crypto.MasterCipher
import dev.together.p2p.crypto.NoiseTestSupport
import dev.together.p2p.location.PulseNotificationHelper
import dev.together.p2p.location.RomanticStatsCalculator
import dev.together.p2p.location.SharedPlaceMonitor
import dev.together.p2p.protocol.ActivityState
import dev.together.p2p.protocol.FrameCodec
import dev.together.p2p.protocol.NoiseSession
import dev.together.p2p.protocol.PeerMessage
import dev.together.p2p.protocol.PulseType
import dev.together.p2p.storage.AppDatabase
import dev.together.p2p.storage.HistoryOwner
import dev.together.p2p.storage.MovementHistoryRecorder
import dev.together.p2p.storage.MovementPointEntity
import dev.together.p2p.storage.OutboxRepository
import dev.together.p2p.storage.PartnerStateEntity
import dev.together.p2p.storage.SecurePrefsStore
import dev.together.p2p.storage.SharedPlaceEntity
import dev.together.p2p.tor.PeerChannelManager
import dev.together.p2p.tor.TorTransportManager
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
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AuditV151RegressionTest {

    private val compatJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

    private class FlakyCipher : MasterCipher {
        private var key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        var failDecrypt = false

        override fun encrypt(plaintext: ByteArray): ByteArray {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key)
            return byteArrayOf(c.iv.size.toByte()) + c.iv + c.doFinal(plaintext)
        }

        override fun decrypt(blob: ByteArray): ByteArray {
            if (failDecrypt) throw IllegalStateException("Transient AndroidKeyStore IPC failure")
            val n = blob[0].toInt() and 0xFF
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob.copyOfRange(1, 1 + n)))
            return c.doFinal(blob.copyOfRange(1 + n, blob.size))
        }

        override fun deleteKey() {
            key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        }
    }

    @Test(timeout = 15_000L)
    fun leavingSharedPlaceClearsPartnerCurrentPlaceAndAllowsReEntryNotification(): Unit = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val cipher = FlakyCipher()
        val prefs = SecurePrefsStore(ctx, cipher, fileName = "v151_place_${System.nanoTime()}.enc")
        val idA = CryptoEngine.generateIdentityKeys()
        val idB = CryptoEngine.generateIdentityKeys()
        val root = CryptoEngine.derivePairRootSecret(
            idA.x25519Private, idA.x25519Public, idB.x25519Public, ByteArray(16) { 1 }, ByteArray(16) { 2 },
        )
        prefs.saveIdentityKeys(idA, CryptoEngine.generateClientAuthKeyPair())
        val db = AppDatabase.createInMemory(ctx)
        val arrivals = mutableListOf<String>()
        val places = listOf(
            SharedPlaceEntity("home", "Дом", "🏠", 40.2800, 69.6200, 100f, 1_000L, isDeleted = false),
        )
        db.sharedPlaceDao().upsertAll(places)

        val mgr = PeerChannelManager(
            context = ctx,
            scope = scope,
            prefsStore = prefs,
            outboxRepository = OutboxRepository(db.outboxDao()),
            partnerDao = db.partnerDao(),
            torManager = TorTransportManager(ctx, scope),
        )
        mgr.evaluatePartnerPlace = { lat, lng, paused ->
            val prev = db.partnerDao().getPartnerState()
            val eval = SharedPlaceMonitor.evaluatePartnerPlace(lat, lng, paused, places, prev?.currentPlaceId)
            eval.newlyArrivedPlace?.let { arrivals += it.placeId }
            PeerChannelManager.PartnerPlaceAssignment(
                eval.currentPlace?.placeId,
                eval.currentPlace?.name,
                eval.currentPlace?.emoji,
            )
        }

        val ss = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        var sockB: Socket? = null
        val t = Thread { sockB = ss.accept() }
        t.start()
        val sockA = Socket(InetAddress.getLoopbackAddress(), ss.localPort)
        t.join(2_000)
        ss.close()
        val acceptedB = requireNotNull(sockB)

        var sessA: NoiseSession? = null
        var sessB: NoiseSession? = null
        val t1 = Thread { sessA = NoiseSession.performInitiatorHandshake(sockA.getInputStream(), sockA.getOutputStream(), idA, idB.x25519Public, root, CryptoEngine.generateEphemeralSessionKey()) }
        val t2 = Thread { sessB = NoiseTestSupport.performResponder(acceptedB, idB, idA.x25519Public, root, CryptoEngine.generateEphemeralSessionKey()) }
        t1.start(); t2.start(); t1.join(3_000); t2.join(3_000)
        mgr.installTestSessionWithDirection(sockA, requireNotNull(sessA), isOutbound = true)
        mgr.probePartnerPresenceNow(probeIdOverride = 1L)
        val sb = requireNotNull(sessB)

        val now = System.currentTimeMillis()
        // 1. Arrive inside Home
        FrameCodec.writeFrame(
            acceptedB.getOutputStream(),
            sb.encryptMessage(
                PeerMessage.LocationPacket(1L, 40.2801, 69.6201, 10f, 0f, 0f, 90, false, ActivityState.STILL, now, false, PeerMessage.CAP_V2_FEATURES or PeerMessage.CAP_V3_ROMANTIC),
            ),
        )
        delay(200L)
        assertEquals("home", db.partnerDao().getPartnerState()?.currentPlaceId)
        assertEquals(listOf("home"), arrivals)

        // 2. Walk 500m away -> MUST clear currentPlaceId to null!
        FrameCodec.writeFrame(
            acceptedB.getOutputStream(),
            sb.encryptMessage(
                PeerMessage.LocationPacket(2L, 40.2850, 69.6200, 10f, 1.5f, 0f, 89, false, ActivityState.WALKING, now + 30_000L, false, PeerMessage.CAP_V2_FEATURES or PeerMessage.CAP_V3_ROMANTIC),
            ),
        )
        delay(200L)
        assertNull("Partner leaving place must clear currentPlaceId", db.partnerDao().getPartnerState()?.currentPlaceId)

        // 3. Return home -> MUST trigger second arrival!
        FrameCodec.writeFrame(
            acceptedB.getOutputStream(),
            sb.encryptMessage(
                PeerMessage.LocationPacket(3L, 40.2801, 69.6201, 10f, 0f, 0f, 88, false, ActivityState.STILL, now + 60_000L, false, PeerMessage.CAP_V2_FEATURES or PeerMessage.CAP_V3_ROMANTIC),
            ),
        )
        delay(200L)
        assertEquals("home", db.partnerDao().getPartnerState()?.currentPlaceId)
        assertEquals(listOf("home", "home"), arrivals)

        runCatching { acceptedB.close(); sockA.close() }
        mgr.stopAll()
        db.close()
        scope.cancel()
    }

    @Test
    fun transientKeystoreFailureDoesNotOverwriteValidVaultAndWipeClearsSharedPlaces(): Unit = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val cipher = FlakyCipher()
        val vaultName = "v151_failclosed_${System.nanoTime()}.enc"
        val prefs = SecurePrefsStore(ctx, cipher, fileName = vaultName)
        val id = CryptoEngine.generateIdentityKeys()
        prefs.saveIdentityKeys(id, CryptoEngine.generateClientAuthKeyPair())

        // Simulate transient Keystore outage on fresh cold process start
        cipher.failDecrypt = true
        val restarted = SecurePrefsStore(ctx, cipher, fileName = vaultName)
        assertNull(restarted.loadIdentityKeys())
        // Saving a setting while Keystore is temporarily unavailable must NOT destroy encrypted vault on disk!
        restarted.saveSettings(restarted.loadSettings().copy(liveModeEnabled = true))

        cipher.failDecrypt = false
        val recovered = SecurePrefsStore(ctx, cipher, fileName = vaultName)
        assertNotNull("Vault keys on disk must survive transient Keystore outage", recovered.loadIdentityKeys())

        // wipeAll must clear shared_places too
        val db = AppDatabase.createInMemory(ctx)
        db.sharedPlaceDao().upsertAll(
            listOf(SharedPlaceEntity("p1", "Дом", "🏠", 40.28, 69.62, 100f, 1000L, isDeleted = false)),
        )
        recovered.wipeAll(db, ctx)
        val db2 = AppDatabase.createInMemory(ctx)
        assertTrue(db2.sharedPlaceDao().listAllOnce().isEmpty())
        db2.close()
    }

    @Test(timeout = 15_000L)
    fun queuedV3PulseFlushesDowngradedImmediatelyWhenV2PeerConnectsAndClearsStaleBattery(): Unit = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefs = SecurePrefsStore(ctx, FlakyCipher(), fileName = "v151_v2flush_${System.nanoTime()}.enc")
        val idA = CryptoEngine.generateIdentityKeys()
        val idB = CryptoEngine.generateIdentityKeys()
        val root = CryptoEngine.derivePairRootSecret(
            idA.x25519Private, idA.x25519Public, idB.x25519Public, ByteArray(16) { 3 }, ByteArray(16) { 4 },
        )
        prefs.saveIdentityKeys(idA, CryptoEngine.generateClientAuthKeyPair())
        val db = AppDatabase.createInMemory(ctx)
        db.partnerDao().upsert(
            PartnerStateEntity(displayName = "Аня", lat = 40.28, lng = 69.62, accuracyMeters = 10f, batteryPct = 77, isCharging = false, isPaused = false, lastSeenUtcMs = 1000L, avatarSha256 = null, avatarPath = null),
        )
        val outbox = OutboxRepository(db.outboxDao())
        // Queue HUG before socket is even connected or peer caps known
        outbox.enqueuePulse(
            PeerMessage.PulsePacket(
                seqId = 55L,
                pulseType = PulseType.HUG,
                timestampUtcMs = System.currentTimeMillis(),
                protocolCaps = PeerMessage.CAP_V2_FEATURES or PeerMessage.CAP_V3_ROMANTIC,
            ),
        )

        val mgr = PeerChannelManager(ctx, scope, prefs, outbox, db.partnerDao(), TorTransportManager(ctx, scope))
        val ss = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        var sockB: Socket? = null
        val t = Thread { sockB = ss.accept() }
        t.start()
        val sockA = Socket(InetAddress.getLoopbackAddress(), ss.localPort)
        t.join(2_000)
        ss.close()
        val acceptedB = requireNotNull(sockB)

        var sessA: NoiseSession? = null
        var sessB: NoiseSession? = null
        val t1 = Thread { sessA = NoiseSession.performInitiatorHandshake(sockA.getInputStream(), sockA.getOutputStream(), idA, idB.x25519Public, root, CryptoEngine.generateEphemeralSessionKey()) }
        val t2 = Thread { sessB = NoiseTestSupport.performResponder(acceptedB, idB, idA.x25519Public, root, CryptoEngine.generateEphemeralSessionKey()) }
        t1.start(); t2.start(); t1.join(3_000); t2.join(3_000)

        val receivedOnB = java.util.Collections.synchronizedList(mutableListOf<PeerMessage>())
        val sb = requireNotNull(sessB)
        Thread {
            val inp = acceptedB.getInputStream()
            while (!acceptedB.isClosed) {
                val msg = runCatching { sb.decryptMessage(FrameCodec.readFrame(inp)) }.getOrNull() ?: break
                receivedOnB += msg
            }
        }.start()

        mgr.installTestSessionWithDirection(sockA, requireNotNull(sessA), isOutbound = true)
        mgr.probePartnerPresenceNow(probeIdOverride = 1L)

        // Legacy V2-only peer sends ProfilePacket + PresencePong with batteryPct = null (disabled battery sharing)
        FrameCodec.writeFrame(
            acceptedB.getOutputStream(),
            sb.encryptMessage(
                PeerMessage.ProfilePacket(1L, "Аня", null, 0, 1, ByteArray(0), PeerMessage.CAP_V2_FEATURES),
            ),
        )
        FrameCodec.writeFrame(
            acceptedB.getOutputStream(),
            sb.encryptMessage(
                PeerMessage.PresencePongPacket(1L, System.currentTimeMillis() - 20L, System.currentTimeMillis(), "Аня", null, null, false, ActivityState.STILL, false),
            ),
        )

        val deadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < deadline && receivedOnB.none { it is PeerMessage.PulsePacket }) {
            delay(30L)
        }
        val sentPulse = receivedOnB.filterIsInstance<PeerMessage.PulsePacket>().firstOrNull()
        assertNotNull("Queued HUG must flush promptly upon V2 profile exchange", sentPulse)
        assertEquals(PulseType.MISS_YOU, sentPulse?.pulseType)
        assertNull("Disabling shareBatteryLevel must clear stale batteryPct", db.partnerDao().getPartnerState()?.batteryPct)

        runCatching { acceptedB.close(); sockA.close() }
        mgr.stopAll()
        db.close()
        scope.cancel()
    }

    @Test
    fun romanticStatsCalculatorHandlesWalkingTogetherStationaryDwellAndGapBreakResumption() {
        val t0 = 1_700_000_000_000L
        val walkingPoints = listOf(
            // Both walk together 400m north with asynchronous staggered updates (every 2 min)
            MovementPointEntity(1, HistoryOwner.SELF, 1, 40.2800, 69.6200, 5f, timestampUtcMs = t0, receivedAtUtcMs = t0),
            MovementPointEntity(2, HistoryOwner.PARTNER, 1, 40.2801, 69.6200, 5f, timestampUtcMs = t0 + 10_000L, receivedAtUtcMs = t0),
            MovementPointEntity(3, HistoryOwner.SELF, 2, 40.2815, 69.6200, 5f, timestampUtcMs = t0 + 4 * 60_000L, receivedAtUtcMs = t0),
            MovementPointEntity(4, HistoryOwner.PARTNER, 2, 40.2816, 69.6200, 5f, timestampUtcMs = t0 + 4 * 60_000L + 20_000L, receivedAtUtcMs = t0),
            MovementPointEntity(5, HistoryOwner.SELF, 3, 40.2830, 69.6200, 5f, timestampUtcMs = t0 + 8 * 60_000L, receivedAtUtcMs = t0),
            MovementPointEntity(6, HistoryOwner.PARTNER, 3, 40.2831, 69.6200, 5f, timestampUtcMs = t0 + 8 * 60_000L + 15_000L, receivedAtUtcMs = t0),
        )
        val walkSummary = RomanticStatsCalculator.calculateSummary(walkingPoints)
        assertTrue("Expected ~8 minutes walking together, got ${walkSummary.togetherMinutes}", walkSummary.togetherMinutes in 6..9)

        // Stationary sit at home for 45 min with no intermediate movement -> must still count!
        val dwellPoints = listOf(
            MovementPointEntity(1, HistoryOwner.SELF, 1, 40.2800, 69.6200, 5f, timestampUtcMs = t0, receivedAtUtcMs = t0),
            MovementPointEntity(2, HistoryOwner.PARTNER, 1, 40.2801, 69.6201, 5f, timestampUtcMs = t0 + 5_000L, receivedAtUtcMs = t0),
            MovementPointEntity(3, HistoryOwner.SELF, 2, 40.2800, 69.6200, 5f, timestampUtcMs = t0 + 45 * 60_000L, receivedAtUtcMs = t0),
            MovementPointEntity(4, HistoryOwner.PARTNER, 2, 40.2801, 69.6201, 5f, timestampUtcMs = t0 + 45 * 60_000L + 5_000L, receivedAtUtcMs = t0),
        )
        val dwellSummary = RomanticStatsCalculator.calculateSummary(dwellPoints)
        assertTrue("Expected ~45 minutes stationary together, got ${dwellSummary.togetherMinutes}", dwellSummary.togetherMinutes in 40..46)

        // Gap break stops accumulation across missing pause span and resumes cleanly afterwards
        val gapResumptionPoints = listOf(
            MovementPointEntity(1, HistoryOwner.SELF, 1, 40.2800, 69.6200, 5f, timestampUtcMs = t0, receivedAtUtcMs = t0),
            MovementPointEntity(2, HistoryOwner.PARTNER, 1, 40.2801, 69.6200, 5f, timestampUtcMs = t0, receivedAtUtcMs = t0),
            MovementPointEntity(3, HistoryOwner.SELF, 2, 40.2800, 69.6200, 5f, timestampUtcMs = t0 + 10 * 60_000L, receivedAtUtcMs = t0),
            MovementPointEntity(4, HistoryOwner.PARTNER, 2, 40.2801, 69.6200, 5f, timestampUtcMs = t0 + 10 * 60_000L, receivedAtUtcMs = t0),
            MovementPointEntity(5, HistoryOwner.SELF, 3, 40.2800, 69.6200, 5f, timestampUtcMs = t0 + 30 * 60_000L, receivedAtUtcMs = t0, isGapBreak = true),
            MovementPointEntity(6, HistoryOwner.PARTNER, 3, 40.2801, 69.6200, 5f, timestampUtcMs = t0 + 30 * 60_000L, receivedAtUtcMs = t0, isGapBreak = true),
            MovementPointEntity(7, HistoryOwner.SELF, 4, 40.2800, 69.6200, 5f, timestampUtcMs = t0 + 40 * 60_000L, receivedAtUtcMs = t0),
            MovementPointEntity(8, HistoryOwner.PARTNER, 4, 40.2801, 69.6200, 5f, timestampUtcMs = t0 + 40 * 60_000L, receivedAtUtcMs = t0),
        )
        val gapSummary = RomanticStatsCalculator.calculateSummary(gapResumptionPoints)
        assertEquals("10 min before gap + 10 min after gap = 20 min", 20, gapSummary.togetherMinutes)
    }

    @Test
    fun quietHoursWrapAndV14AppSettingsJsonCompatibilityWorkCleanly() {
        assertTrue(PulseNotificationHelper.isWithinQuietHours(23, 8, nowHour = 23))
        assertTrue(PulseNotificationHelper.isWithinQuietHours(23, 8, nowHour = 3))
        assertFalse(PulseNotificationHelper.isWithinQuietHours(23, 8, nowHour = 8))
        assertFalse(PulseNotificationHelper.isWithinQuietHours(23, 8, nowHour = 14))
        assertTrue(PulseNotificationHelper.isWithinQuietHours(13, 15, nowHour = 14))
        assertFalse(PulseNotificationHelper.isWithinQuietHours(23, 23, nowHour = 23))

        val legacyV14SettingsJson = """{"disclosureAccepted":true,"liveModeEnabled":true,"historyRetentionHours":72}"""
        val decoded = compatJson
            .decodeFromString(dev.together.p2p.storage.AppSettings.serializer(), legacyV14SettingsJson)
        assertTrue(decoded.disclosureAccepted)
        assertTrue(decoded.liveModeEnabled)
        assertEquals(72, decoded.historyRetentionHours)
        assertTrue(decoded.pulseSoundEnabled)
        assertFalse(decoded.quietHoursEnabled)
        assertFalse(decoded.partnerSupportsV3)
    }

    @Test
    fun notificationPrivacyRespectsAppLockAndWidgetHidesPrivateDataWhenPausedOrUnpaired() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        Shadows.shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val shadowNm = Shadows.shadowOf(nm)

        val helper = PulseNotificationHelper(app)
        helper.notifyIncomingPulse(
            pulse = PeerMessage.PulsePacket(1L, PulseType.MISS_YOU, 1_700_000_000_000L),
            partnerDisplayName = "Аня",
            appLockEnabled = true,
        )
        val n = shadowNm.allNotifications.single()
        assertEquals(Notification.VISIBILITY_PRIVATE, n.visibility)

        val pausedPartner = PartnerStateEntity(
            displayName = "Аня", lat = 40.281, lng = 69.622, accuracyMeters = 10f, batteryPct = 88, isCharging = false, isPaused = false,
            lastSeenUtcMs = System.currentTimeMillis(), avatarSha256 = null, avatarPath = null,
            moodEmoji = "💕", moodText = "Секретная заметка", moodExpiresAtUtcMs = System.currentTimeMillis() + 60_000L,
            currentPlaceId = "home", currentPlaceName = "Дом", currentPlaceEmoji = "🏠",
        )
        val pausedRv = TogetherWidgetProvider.buildRemoteViews(
            context = app, widgetId = 1, partner = pausedPartner,
            selfLat = 40.280, selfLng = 69.620, selfPaused = true, relationshipDays = 10L,
        )
        val appliedPaused = pausedRv.apply(app, android.widget.FrameLayout(app))
        assertEquals(View.GONE, appliedPaused.findViewById<View>(R.id.widget_mood_or_place).visibility)
        assertEquals(View.GONE, appliedPaused.findViewById<View>(R.id.widget_battery).visibility)

        val unpairedRv = TogetherWidgetProvider.buildRemoteViews(
            context = app, widgetId = 2, partner = null,
            selfLat = null, selfLng = null, selfPaused = false, relationshipDays = null,
        )
        val appliedUnpaired = unpairedRv.apply(app, android.widget.FrameLayout(app))
        assertEquals(View.GONE, appliedUnpaired.findViewById<View>(R.id.widget_love_btn).visibility)
    }

    @Test
    fun equalTimestampPointsDoNotSkipAcrossPaginationBatchBoundary(): Unit = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = AppDatabase.createInMemory(ctx)
        val recorder = MovementHistoryRecorder(db.movementHistoryDao(), db.historySyncDao())
        val ts = System.currentTimeMillis() - 60_000L
        db.movementHistoryDao().insertAllIgnore(
            listOf(
                MovementPointEntity(0, HistoryOwner.SELF, 101L, 40.280, 69.620, 5f, timestampUtcMs = ts, receivedAtUtcMs = ts),
                MovementPointEntity(0, HistoryOwner.SELF, 102L, 40.281, 69.621, 5f, timestampUtcMs = ts, receivedAtUtcMs = ts),
            )
        )
        val b1 = recorder.buildNextPendingBatch(maxPoints = 1, minAfterTsMs = null)
        assertNotNull(b1)
        val nextBatch = recorder.buildNextPendingBatch(maxPoints = 1, afterBatch = b1)
        assertNotNull("Second equal-timestamp point must NOT be skipped at batch boundary", nextBatch)
        db.close()
    }
}
