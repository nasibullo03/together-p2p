package dev.together.p2p

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import dev.together.p2p.crypto.CryptoEngine
import dev.together.p2p.crypto.MasterCipher
import dev.together.p2p.crypto.NoiseTestSupport
import dev.together.p2p.crypto.PairingCodec
import dev.together.p2p.crypto.PairBundle
import dev.together.p2p.location.LocationForegroundService
import dev.together.p2p.map.MapMarkerData
import dev.together.p2p.map.MapProximityPolicy
import dev.together.p2p.permissions.BootRestoreCoordinator
import dev.together.p2p.permissions.BootRestoreOutcome
import dev.together.p2p.permissions.PermissionStatus
import dev.together.p2p.protocol.ActivityState
import dev.together.p2p.protocol.NoiseSession
import dev.together.p2p.protocol.PeerMessage
import dev.together.p2p.storage.AppDatabase
import dev.together.p2p.storage.HistorySyncState
import dev.together.p2p.storage.MovementHistoryRecorder
import dev.together.p2p.storage.OutboxRepository
import dev.together.p2p.storage.PairConfig
import dev.together.p2p.storage.PartnerStateEntity
import dev.together.p2p.storage.SecurePrefsStore
import dev.together.p2p.storage.StoredBridgeMode
import dev.together.p2p.tor.PeerChannelManager
import dev.together.p2p.tor.TorBootstrapCascadePolicy
import dev.together.p2p.tor.TorStatus
import dev.together.p2p.tor.TorTransportManager
import dev.together.p2p.tor.TransportStep
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AuditFixRegressionTest {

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
    fun torWarmWakePolicyDoesNotResetActiveOrBootstrappingTorAndClearsDeadAutoBridge() {
        assertFalse(TorTransportManager.shouldRestartBootstrapOnWake(TorStatus.CONNECTED_DIRECT, isSleeping = false))
        assertFalse(TorTransportManager.shouldRestartBootstrapOnWake(TorStatus.CONNECTED_SNOWFLAKE, isSleeping = false))
        assertFalse(TorTransportManager.shouldRestartBootstrapOnWake(TorStatus.BOOTSTRAPPING, isSleeping = false))
        assertTrue(TorTransportManager.shouldRestartBootstrapOnWake(TorStatus.SLEEPING, isSleeping = true))
        assertTrue(TorTransportManager.shouldRestartBootstrapOnWake(TorStatus.ERROR, isSleeping = false))

        // After ERROR in AUTO mode, resume transport should allow falling back away from a failed last step
        val next = TorBootstrapCascadePolicy.selectResumeTransport(
            mode = StoredBridgeMode.AUTO,
            lastWorkingStep = null,
            customBridges = emptyList(),
        )
        assertEquals(TransportStep.DIRECT, next)
    }

    @Test(timeout = 15_000L)
    fun firstTimePairingTriggersObservePartnerStateWithoutAppRestart(): Unit = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val db = AppDatabase.createInMemory(ctx)
        val container = AppContainer(
            application = ctx,
            masterCipher = TestCipher(),
            dbFactory = { _, _ -> db },
        )

        // Start unpaired: observePartnerState emits null initially
        val before = container.observePartnerState().first()
        assertEquals(null, before)

        // Simulate pairing completing without app restart
        val idA = CryptoEngine.generateIdentityKeys()
        val idB = CryptoEngine.generateIdentityKeys()
        val ca = CryptoEngine.generateClientAuthKeyPair()
        val root = CryptoEngine.derivePairRootSecret(
            idA.x25519Private, idA.x25519Public, idB.x25519Public, ByteArray(16) { 1 }, ByteArray(16) { 2 }
        )
        container.prefsStore.saveIdentityKeys(idA, ca)
        container.prefsStore.savePairConfig(
            PairConfig(
                idB.x25519Public, idB.ed25519Public, ca.publicKey,
                CryptoEngine.ed25519SeedToTorV3Address(idB.ed25519PrivateSeed), root, "roleA", sasVerified = true,
            )
        )
        container.notifyPairOrDatabaseReady()

        db.partnerDao().upsert(
            PartnerStateEntity(
                displayName = "Аня",
                lat = 40.28,
                lng = 69.62,
                accuracyMeters = 10f,
                batteryPct = 85,
                isCharging = false,
                isPaused = false,
                lastSeenUtcMs = System.currentTimeMillis(),
                avatarSha256 = null,
                avatarPath = null,
            )
        )

        val after = container.observePartnerState().first { it != null }
        assertEquals("Аня", after?.displayName)
        container.wipeAllData()
    }

    @Test(timeout = 15_000L)
    fun livePacketAfterOfflineGapDoesNotWipeUnsyncedHistoryAndBatchPaginationAdvancesCursor(): Unit = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = AppDatabase.createInMemory(ctx)
        val recorder = MovementHistoryRecorder(db.movementHistoryDao(), db.historySyncDao())

        val now = System.currentTimeMillis()
        val initialTs = now - 3 * 3_600_000L
        // Partner B had history points recorded ~3 hours ago before offline gap
        recorder.recordPartnerLivePoint(
            PeerMessage.LocationPacket(
                seqId = 1, lat = 40.28, lng = 69.62, accuracyMeters = 10f,
                speedMps = 0f, bearing = 0f, batteryPct = 90, isCharging = false,
                activityState = ActivityState.STILL, timestampUtcMs = initialTs,
                isPaused = false, protocolCaps = PeerMessage.CAP_V2_FEATURES,
            ),
            enabled = true,
        )
        // Partner reconnects ~30 min ago and sends a live fix BEFORE offline history backfill completes
        val reconnectTs = now - 30 * 60_000L
        recorder.recordPartnerLivePoint(
            PeerMessage.LocationPacket(
                seqId = 99, lat = 40.29, lng = 69.63, accuracyMeters = 10f,
                speedMps = 0f, bearing = 0f, batteryPct = 85, isCharging = false,
                activityState = ActivityState.STILL, timestampUtcMs = reconnectTs,
                isPaused = false, protocolCaps = PeerMessage.CAP_V2_FEATURES,
            ),
            enabled = true,
        )

        // Partner A's cursor must NOT skip the ~2.5-hour offline gap!
        val cursor = recorder.buildCursorForPartner(windowHours = 24)
        assertTrue(
            "Expected cursor < reconnectTs so offline gap points are still backfilled, got ${cursor.afterTimestampUtcMs}",
            cursor.afterTimestampUtcMs < reconnectTs,
        )

        // Batch pagination: > 5 pending self points with maxPoints = 3 must produce batch 1 AND batch 2 without repeating
        val batchStart = now - 10 * 60_000L
        for (i in 1..7) {
            recorder.recordSelfPoint(
                lat = 40.28 + i * 0.001,
                lng = 69.62 + i * 0.001,
                accuracyMeters = 8f,
                speedMps = 1.5f,
                bearingDeg = 0f,
                activityState = ActivityState.WALKING,
                timestampUtcMs = batchStart + i * 30_000L,
                seqId = 10L + i,
                isPaused = false,
                enabled = true,
                shareWithPartner = true,
            )
        }
        val b1 = recorder.buildNextPendingBatch(maxPoints = 3, minAfterTsMs = null)!!
        val b2 = recorder.buildNextPendingBatch(maxPoints = 3, minAfterTsMs = b1.batchId)!!
        assertTrue("Second batch must advance past first batch (${b1.batchId}), got ${b2.baseTsMs}", b2.baseTsMs > b1.batchId)

        db.close()
    }

    @Test(timeout = 15_000L)
    fun coldActionPauseEntersForegroundBeforeStoppingToAvoidCrash() {
        val app = ApplicationProvider.getApplicationContext<TogetherApp>()
        val db = AppDatabase.createInMemory(app)
        val container = AppContainer(
            application = app,
            masterCipher = TestCipher(),
            dbFactory = { _, _ -> db },
        )
        app.installTestContainer(container)
        val controller = Robolectric.buildService(
            LocationForegroundService::class.java,
            Intent(app, LocationForegroundService::class.java).apply {
                action = LocationForegroundService.ACTION_PAUSE
            },
        ).create().startCommand(0, 1)

        try {
            val shadowService = Shadows.shadowOf(controller.get())
            assertNotNull("Cold ACTION_PAUSE must call startForeground() first on Android 8+", shadowService.lastForegroundNotification)
        } finally {
            controller.destroy()
            db.close()
        }
    }

    @Test(timeout = 15_000L)
    fun disconnectClearsPresenceAndQueuedLocationAppliesAfterProfilePacket(): Unit = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefs = SecurePrefsStore(ctx, TestCipher(), fileName = "audit_peer_${System.nanoTime()}.enc")
        val idA = CryptoEngine.generateIdentityKeys()
        val idB = CryptoEngine.generateIdentityKeys()
        val root = CryptoEngine.derivePairRootSecret(
            idA.x25519Private, idA.x25519Public, idB.x25519Public, ByteArray(16) { 3 }, ByteArray(16) { 4 }
        )
        prefs.saveIdentityKeys(idA, CryptoEngine.generateClientAuthKeyPair())
        prefs.savePairConfig(
            PairConfig(
                idB.x25519Public, idB.ed25519Public, CryptoEngine.generateClientAuthKeyPair().publicKey,
                CryptoEngine.ed25519SeedToTorV3Address(idB.ed25519PrivateSeed), root, "roleB", sasVerified = true,
            )
        )
        val db = AppDatabase.createInMemory(ctx)
        val mgr = PeerChannelManager(
            context = ctx,
            scope = scope,
            prefsStore = prefs,
            outboxProvider = { OutboxRepository(db.outboxDao()) },
            partnerDaoProvider = { db.partnerDao() },
            torManager = TorTransportManager(ctx, scope),
        )

        val ss = ServerSocket(0, 2, InetAddress.getLoopbackAddress())
        var sockB: Socket? = null
        val t = Thread { sockB = ss.accept() }
        t.start()
        val sockA = Socket(InetAddress.getLoopbackAddress(), ss.localPort)
        t.join(2_000)
        ss.close()
        val acceptedB = requireNotNull(sockB)
        val ephA = CryptoEngine.generateEphemeralSessionKey()
        val ephB = CryptoEngine.generateEphemeralSessionKey()
        var sessA: NoiseSession? = null
        var sessB: NoiseSession? = null
        val t1 = Thread { sessA = NoiseSession.performInitiatorHandshake(sockA.getInputStream(), sockA.getOutputStream(), idA, idB.x25519Public, root, ephA) }
        val t2 = Thread { sessB = NoiseTestSupport.performResponder(acceptedB, idB, idA.x25519Public, root, ephB) }
        t1.start(); t2.start(); t1.join(3_000); t2.join(3_000)

        val sessionA = requireNotNull(sessA)
        val sessionB = requireNotNull(sessB)
        mgr.installTestSessionWithDirection(sockA, sessionA, isOutbound = true)
        mgr.probePartnerPresenceNow(probeIdOverride = 1L)

        val outB = acceptedB.getOutputStream()
        // Send ProfilePacket (wall clock now) followed by delayed queued LocationPacket from 60s earlier!
        dev.together.p2p.protocol.FrameCodec.writeFrame(
            outB,
            sessionB.encryptMessage(
                PeerMessage.ProfilePacket(
                    seqId = 1, displayName = "Аня", avatarSha256 = null,
                    chunkIndex = 0, totalChunks = 1, avatarChunk = ByteArray(0),
                )
            ),
        )
        dev.together.p2p.protocol.FrameCodec.writeFrame(
            outB,
            sessionB.encryptMessage(
                PeerMessage.PresencePongPacket(
                    probeId = 1,
                    clientTimestampMs = System.currentTimeMillis() - 100L,
                    responderTimestampMs = System.currentTimeMillis(),
                    displayName = "Аня",
                    avatarSha256 = null,
                    batteryPct = 80,
                    isCharging = false,
                    activityState = ActivityState.STILL,
                    isPaused = false,
                )
            ),
        )
        val queuedFixTs = System.currentTimeMillis() - 60_000L
        dev.together.p2p.protocol.FrameCodec.writeFrame(
            outB,
            sessionB.encryptMessage(
                PeerMessage.LocationPacket(
                    seqId = 2, lat = 40.281, lng = 69.622, accuracyMeters = 12f,
                    speedMps = 0f, bearing = 0f, batteryPct = 80, isCharging = false,
                    activityState = ActivityState.STILL, timestampUtcMs = queuedFixTs,
                    isPaused = false, protocolCaps = PeerMessage.CAP_V2_FEATURES,
                )
            ),
        )

        val deadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < deadline &&
            (db.partnerDao().getPartnerState()?.lat == null || mgr.presenceStatus.value?.isOnline != true)
        ) {
            delay(25L)
        }

        assertNotNull("Queued LocationPacket arriving after Profile/Presence must update coordinates", db.partnerDao().getPartnerState()?.lat)
        assertTrue(mgr.presenceStatus.value?.isOnline == true)

        // Closing peer socket / going to sleep must clear presenceStatus
        mgr.sleepForDutyCycle()
        assertFalse("Presence must clear when sleeping/disconnected", mgr.presenceStatus.value?.isOnline == true)

        runCatching { acceptedB.close(); sockA.close() }
        mgr.stopAll()
        db.close()
        scope.cancel()
    }

    @Test
    fun pairingCodecRejectsForgedEd25519KeyMismatchAndTogetherRespectsSelfPaused() {
        val idA = CryptoEngine.generateIdentityKeys()
        val idB = CryptoEngine.generateIdentityKeys()
        val ca = CryptoEngine.generateClientAuthKeyPair()
        val forged = PairingCodec.encode(
            PairBundle(
                version = PairingCodec.CURRENT_VERSION,
                identityX25519Pub = idA.x25519Public,
                identityEd25519Pub = idB.ed25519Public, // mismatch with onion!
                clientAuthX25519Pub = ca.publicKey,
                onionAddress = CryptoEngine.ed25519SeedToTorV3Address(idA.ed25519PrivateSeed),
                pairingNonce = ByteArray(16) { 9 },
            )
        )
        assertTrue("Forged mismatch between Ed25519 pubkey and .onion must be rejected", PairingCodec.decode(forged).isFailure)

        val mSelfPaused = MapMarkerData(40.0, 69.0, 10f, "Me", null, isOnline = false, batteryPct = 90, isPaused = true)
        val mPartner = MapMarkerData(40.0, 69.0, 10f, "You", null, isOnline = true, batteryPct = 90, isPaused = false)
        assertFalse("Must not report Together ❤️ while self is in Invisible pause", MapProximityPolicy.isTogether(mSelfPaused, mPartner))

        val coarseResult = BootRestoreCoordinator.restoreOnBoot(
            autostartEnabled = true,
            isPaired = true,
            isPaused = false,
            permissions = PermissionStatus(
                fineLocation = false,
                coarseLocation = true,
                backgroundLocation = true,
                notifications = true,
                activityRecognition = false,
                batteryOptimizationIgnored = true,
            ),
            startForegroundLocationService = {},
            postResumeNotification = {},
        )
        assertEquals(BootRestoreOutcome.STARTED_SERVICE, coarseResult)
    }

    @Test
    fun securePrefsStoreSettingsFlowUpdatesReactivelyAndSurvivesCorruptedVaultFile() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val name = "corrupt_vault_${System.nanoTime()}.enc"
        val prefs = SecurePrefsStore(ctx, TestCipher(), fileName = name)

        // Reactive settingsFlow updates without manual polling
        val initial = prefs.settingsFlow.value
        prefs.saveSettings(initial.copy(appLockEnabled = true, themeMode = "DARK"))
        assertTrue(prefs.settingsFlow.value.appLockEnabled)
        assertEquals("DARK", prefs.settingsFlow.value.themeMode)

        // Corrupt underlying vault file and verify graceful recovery instead of AEADBadTag crash
        java.io.File(ctx.filesDir, name).writeBytes(byteArrayOf(12, 1, 2, 3, 4, 5, 6, 7))
        val recoveredPrefs = SecurePrefsStore(ctx, TestCipher(), fileName = name)
        assertEquals(null, recoveredPrefs.loadPairConfig())
        assertFalse(recoveredPrefs.loadSettings().appLockEnabled)
        recoveredPrefs.wipeAll(db = null)
    }
}
