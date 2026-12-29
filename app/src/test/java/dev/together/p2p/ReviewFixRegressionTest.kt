package dev.together.p2p

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.together.p2p.crypto.CryptoEngine
import dev.together.p2p.crypto.MasterCipher
import dev.together.p2p.crypto.PairBundle
import dev.together.p2p.crypto.PairingCodec
import dev.together.p2p.location.LocationForegroundService
import dev.together.p2p.map.MapProvider
import dev.together.p2p.map.MapTilePolicy
import dev.together.p2p.map.ResolvedMapStyle
import dev.together.p2p.protocol.ActivityState
import dev.together.p2p.protocol.FrameCodec
import dev.together.p2p.protocol.NoiseSession
import dev.together.p2p.protocol.PeerMessage
import dev.together.p2p.protocol.PulseType
import dev.together.p2p.storage.AppDatabase
import dev.together.p2p.storage.AvatarProcessor
import dev.together.p2p.storage.OutboxRepository
import dev.together.p2p.storage.SecurePrefsStore
import dev.together.p2p.tor.PeerChannelManager
import dev.together.p2p.tor.TorTransportManager
import dev.together.p2p.ui.AppStateCoordinator
import dev.together.p2p.ui.PairingStep
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import net.freehaven.tor.control.TorControlConnection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReviewFixRegressionTest {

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

    private fun testDbFactory(): (Context, ByteArray) -> AppDatabase = { ctx, _ ->
        Room.databaseBuilder(ctx.applicationContext, AppDatabase::class.java, AppDatabase.DB_NAME)
            .allowMainThreadQueries()
            .build()
    }

    @Before
    fun setupTestContainer() {
        val app = ApplicationProvider.getApplicationContext<TogetherApp>()
        app.installTestContainer(
            AppContainer(
                application = app,
                masterCipher = TestCipher(),
                dbFactory = testDbFactory(),
            )
        )
    }

    @Test(timeout = 15_000L)
    fun appContainerProvidesProcessWideSingletons() {
        val app = ApplicationProvider.getApplicationContext<TogetherApp>()
        val c1 = app.container
        val c2 = app.container
        assertSame(c1, c2)
        assertSame(c1.prefsStore, c2.prefsStore)
        assertSame(c1.database, c2.database)
        assertSame(c1.torManager, c2.torManager)
        assertSame(c1.peerChannelManager, c2.peerChannelManager)
    }

    @Test(timeout = 15_000L)
    fun torControlSetConfAppliesBridgeLinesWithoutStringIndexCrash() {
        val receivedCommands = CopyOnWriteArrayList<String>()
        val server = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
        val serverThread = Thread {
            server.accept().use { client ->
                val reader = BufferedReader(InputStreamReader(client.getInputStream()))
                val writer = OutputStreamWriter(client.getOutputStream())
                while (true) {
                    val line = reader.readLine() ?: break
                    receivedCommands.add(line)
                    writer.write("250 OK\r\n")
                    writer.flush()
                    if (line.startsWith("QUIT")) break
                }
            }
        }
        serverThread.start()

        val clientSock = Socket(InetAddress.getLoopbackAddress(), server.localPort)
        val ctrl = TorControlConnection(clientSock)
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val tm = TorTransportManager(ctx, scope)

        val result = tm.applyTransportStepWithLines(
            ctrl = ctrl,
            lines = listOf(
                "UseBridges 1",
                "ClientTransportPlugin snowflake socks5 127.0.0.1:43210",
                "Bridge snowflake 192.0.2.3:80 2B280B23E1107BB62ABFC40DDCC8824814F80A72",
            ),
        )

        runCatching { clientSock.close() }
        runCatching { server.close() }
        serverThread.join(2_000)
        scope.cancel()

        assertTrue("Expected SETCONF to succeed without swallowing StringIndexOutOfBoundsException", result.isSuccess)
        assertTrue(receivedCommands.any { it.contains("SETCONF") && it.contains("UseBridges") && it.contains("ClientTransportPlugin") })
    }

    @Test(timeout = 15_000L)
    fun wipeAllDeletesDatabaseAndTorDirsAndAllowsCleanReopen(): Unit = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val prefs = SecurePrefsStore(ctx, TestCipher(), fileName = "wipe_test_${System.nanoTime()}.enc")
        val dbFactory = testDbFactory()
        val pass1 = prefs.getOrCreateDbPassphrase()
        val db1 = dbFactory(ctx, pass1)
        db1.outboxDao().clear()
        assertTrue(ctx.getDatabasePath(AppDatabase.DB_NAME).exists())

        val hsDir = File(ctx.filesDir, "hs_v3/epoch_0").apply { mkdirs() }
        File(hsDir, "hs_ed25519_secret_key").writeText("secret")
        val ptDir = File(ctx.filesDir, "pt_state").apply { mkdirs() }
        File(ptDir, "state.json").writeText("state")

        prefs.wipeAll(db1, ctx)

        assertFalse(ctx.getDatabasePath(AppDatabase.DB_NAME).exists())
        assertFalse(File(ctx.filesDir, "hs_v3").exists())
        assertFalse(File(ctx.filesDir, "pt_state").exists())

        val pass2 = prefs.getOrCreateDbPassphrase()
        val db2 = dbFactory(ctx, pass2)
        assertTrue(db2.outboxDao().listActive(System.currentTimeMillis()).isEmpty())
        db2.close()
        ctx.deleteDatabase(AppDatabase.DB_NAME)
    }

    @Test(timeout = 15_000L)
    fun concurrentNoiseSessionWritesAndInboundAcksNeverDesync(): Unit = runBlocking {
        val idA = CryptoEngine.generateIdentityKeys()
        val idB = CryptoEngine.generateIdentityKeys()
        val root = CryptoEngine.derivePairRootSecret(
            idA.x25519Private,
            idA.x25519Public,
            idB.x25519Public,
            ByteArray(16) { 1 },
            ByteArray(16) { 2 },
        )
        val ephA = CryptoEngine.generateEphemeralSessionKey()
        val ephB = CryptoEngine.generateEphemeralSessionKey()

        val listener = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
        var sockB: Socket? = null
        val acceptThread = Thread { sockB = listener.accept() }
        acceptThread.start()
        val sockA = Socket(InetAddress.getLoopbackAddress(), listener.localPort)
        acceptThread.join(2_000)
        listener.close()

        var sessA: NoiseSession? = null
        var sessB: NoiseSession? = null
        val tA = Thread {
            sessA = NoiseSession.performInitiatorHandshake(
                sockA.getInputStream(),
                sockA.getOutputStream(),
                idA,
                idB.x25519Public,
                root,
                ephA,
            )
        }
        val tB = Thread {
            val b = sockB!!
            sessB = NoiseSession.performResponderHandshake(
                b.getInputStream(),
                b.getOutputStream(),
                idB,
                idA.x25519Public,
                root,
                ephB,
            )
        }
        tA.start()
        tB.start()
        tA.join(3_000)
        tB.join(3_000)

        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefs = SecurePrefsStore(ctx, TestCipher(), fileName = "chan_${System.nanoTime()}.enc")
        val db = AppDatabase.createInMemory(ctx)
        val mgr = PeerChannelManager(
            context = ctx,
            scope = scope,
            prefsStore = prefs,
            outboxRepository = OutboxRepository(db.outboxDao()),
            partnerDao = db.partnerDao(),
            torManager = TorTransportManager(ctx, scope),
        )

        mgr.attachTestSession(sockA, sessA!!)

        val receiverErrors = CopyOnWriteArrayList<Throwable>()
        val ackSeqsSeen = mutableSetOf<Long>()
        val pulseSeqsSeen = mutableSetOf<Long>()
        val seenLock = Any()

        val readerThread = Thread {
            try {
                while (true) {
                    val frame = FrameCodec.readFrame(sockB!!.getInputStream())
                    when (val msg = sessB!!.decryptMessage(frame)) {
                        is PeerMessage.AckPacket -> synchronized(seenLock) { ackSeqsSeen.add(msg.ackSeqId) }
                        is PeerMessage.PulsePacket -> synchronized(seenLock) { pulseSeqsSeen.add(msg.seqId) }
                        else -> Unit
                    }
                    synchronized(seenLock) {
                        if (ackSeqsSeen.size == 25 && pulseSeqsSeen.size == 25) return@Thread
                    }
                }
            } catch (t: Throwable) {
                receiverErrors.add(t)
            }
        }
        readerThread.start()

        val sendPulseJobs = (1L..25L).map { idx ->
            launch(Dispatchers.IO) {
                mgr.sendOrQueue(
                    PeerMessage.PulsePacket(
                        seqId = idx,
                        pulseType = PulseType.PING_NOW,
                        timestampUtcMs = System.currentTimeMillis(),
                    )
                )
            }
        }
        val incomingToMgrJob = launch(Dispatchers.IO) {
            for (ackSeq in 1001L..1025L) {
                val frame = sessB!!.encryptMessage(
                    PeerMessage.LocationPacket(
                        seqId = ackSeq,
                        lat = 55.76,
                        lng = 37.62,
                        accuracyMeters = 10f,
                        speedMps = 0f,
                        bearing = 0f,
                        batteryPct = 70,
                        isCharging = true,
                        activityState = ActivityState.STILL,
                        timestampUtcMs = System.currentTimeMillis(),
                        isPaused = false,
                    )
                )
                FrameCodec.writeFrame(sockB!!.getOutputStream(), frame)
            }
        }

        sendPulseJobs.joinAll()
        incomingToMgrJob.join()
        readerThread.join(5_000)

        mgr.stopAll()
        runCatching { sockB?.close() }
        db.close()
        scope.cancel()

        assertTrue("Expected zero receiver AEAD errors, got: $receiverErrors", receiverErrors.isEmpty())
        assertEquals(25, ackSeqsSeen.size)
        assertEquals(25, pulseSeqsSeen.size)
    }

    @Test(timeout = 15_000L)
    fun selfPairingNoncePersistsAcrossCoordinatorRecreation() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = AppDatabase.createInMemory(ctx)
        val prefs = SecurePrefsStore(ctx, TestCipher(), fileName = "nonce_test_${System.nanoTime()}.enc")

        val coord1 = AppStateCoordinator(prefs, OutboxRepository(db.outboxDao()), db.partnerDao())
        coord1.ensureIdentityKeys()
        val exportedUri = coord1.state.value.selfPairUri

        val partnerId = CryptoEngine.generateIdentityKeys()
        val partnerCa = CryptoEngine.generateClientAuthKeyPair()
        val partnerNonce = ByteArray(16) { 0x44 }
        val partnerBundle = PairBundle(
            version = PairingCodec.CURRENT_VERSION,
            identityX25519Pub = partnerId.x25519Public,
            identityEd25519Pub = partnerId.ed25519Public,
            clientAuthX25519Pub = partnerCa.publicKey,
            onionAddress = CryptoEngine.ed25519SeedToTorV3Address(partnerId.ed25519PrivateSeed),
            pairingNonce = partnerNonce,
        )
        val exportedParsed = PairingCodec.decode(exportedUri).getOrThrow()
        val partnerDerivedSecret = CryptoEngine.derivePairRootSecretV2(
            selfX25519Priv = partnerId.x25519Private,
            selfX25519Pub = partnerId.x25519Public,
            partnerX25519Pub = exportedParsed.identityX25519Pub,
            selfEd25519Pub = partnerId.ed25519Public,
            partnerEd25519Pub = exportedParsed.identityEd25519Pub,
            selfClientAuthPub = partnerCa.publicKey,
            partnerClientAuthPub = exportedParsed.clientAuthX25519Pub,
            selfOnionAddress = partnerBundle.onionAddress,
            partnerOnionAddress = exportedParsed.onionAddress,
            selfNonce = partnerNonce,
            partnerNonce = exportedParsed.pairingNonce,
        )

        val coord2 = AppStateCoordinator(prefs, OutboxRepository(db.outboxDao()), db.partnerDao())
        coord2.ensureIdentityKeys()
        coord2.markSelfCodeShared()
        coord2.importPartnerCode(PairingCodec.encode(partnerBundle))
        coord2.finalizeMutualExchange()

        val storedPair = prefs.loadPairConfig()!!
        assertTrue(storedPair.pairRootSecret.contentEquals(partnerDerivedSecret))
        db.close()
    }

    @Test(timeout = 15_000L)
    fun sasMismatchResetReturnsToMutualExchangeAndAllowsRePairing() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = AppDatabase.createInMemory(ctx)
        val prefs = SecurePrefsStore(ctx, TestCipher(), fileName = "sas_reset_${System.nanoTime()}.enc")
        val coord = AppStateCoordinator(prefs, OutboxRepository(db.outboxDao()), db.partnerDao())
        coord.ensureIdentityKeys()

        val partnerId = CryptoEngine.generateIdentityKeys()
        val partnerCa = CryptoEngine.generateClientAuthKeyPair()
        val partnerUri = PairingCodec.encode(
            PairBundle(
                version = PairingCodec.CURRENT_VERSION,
                identityX25519Pub = partnerId.x25519Public,
                identityEd25519Pub = partnerId.ed25519Public,
                clientAuthX25519Pub = partnerCa.publicKey,
                onionAddress = CryptoEngine.ed25519SeedToTorV3Address(partnerId.ed25519PrivateSeed),
                pairingNonce = ByteArray(16) { 5 },
            )
        )
        coord.markSelfCodeShared()
        coord.importPartnerCode(partnerUri)
        coord.finalizeMutualExchange()
        assertEquals(PairingStep.SAS_VERIFY, coord.state.value.pairingStep)

        coord.resetPairing()

        assertEquals(PairingStep.MUTUAL_EXCHANGE, coord.state.value.pairingStep)
        assertNull(prefs.loadPairConfig())
        assertNull(coord.state.value.sasDigits)
        db.close()
    }

    @Test(timeout = 15_000L)
    fun locationForegroundServiceActionLiveAndPauseDoNotThrowMissingForeground() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val controller = Robolectric.buildService(
            LocationForegroundService::class.java,
            Intent(ctx, LocationForegroundService::class.java).apply {
                action = LocationForegroundService.ACTION_LIVE
            }
        ).create().startCommand(0, 1)

        val shadowService = Shadows.shadowOf(controller.get())
        assertNotNull("ACTION_LIVE must call startForeground()", shadowService.lastForegroundNotification)

        controller.get().onStartCommand(
            Intent(ctx, LocationForegroundService::class.java).apply {
                action = LocationForegroundService.ACTION_BALANCED
            },
            0,
            2,
        )

        controller.get().onStartCommand(
            Intent(ctx, LocationForegroundService::class.java).apply {
                action = LocationForegroundService.ACTION_PAUSE
            },
            0,
            3,
        )

        controller.destroy()
    }

    @Test(timeout = 15_000L)
    fun x25519AgreeRejectsAllZeroLowOrderSecret() {
        val id = CryptoEngine.generateIdentityKeys()
        val smallOrderPub = ByteArray(32).apply { this[0] = 1 }
        try {
            CryptoEngine.x25519Agree(id.x25519Private, smallOrderPub)
            fail("Expected exception for all-zero X25519 agreement output")
        } catch (e: RuntimeException) {
            assertTrue(e is IllegalArgumentException || e is IllegalStateException)
        }
    }

    @Test(timeout = 15_000L)
    fun mapTilePolicyFailsClosedWhenTilesOverTorLacksSocksPortAndUsesDarkStyle() {
        val light = (MapTilePolicy.resolveStyleSource(MapProvider.MAPLIBRE_OPENFREEMAP_LIGHT, "") as ResolvedMapStyle.Uri).styleUri
        val dark = (MapTilePolicy.resolveStyleSource(MapProvider.MAPLIBRE_OPENFREEMAP_DARK, "") as ResolvedMapStyle.Uri).styleUri
        assertNotEquals("Dark style must not share identical URL with light style", light, dark)

        assertTrue(MapTilePolicy.shouldBlockClearnetTiles(tilesOverTor = true, torSocksPort = null))
        assertFalse(MapTilePolicy.shouldBlockClearnetTiles(tilesOverTor = true, torSocksPort = 9050))
        assertFalse(MapTilePolicy.shouldBlockClearnetTiles(tilesOverTor = false, torSocksPort = null))
    }

    @Test(timeout = 15_000L)
    fun avatarProcessorVerifiesSha256AndBounds() {
        val bmp = Bitmap.createBitmap(400, 300, Bitmap.Config.ARGB_8888)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        val processed = AvatarProcessor.processToWebpCleanExif(out.toByteArray())
        assertTrue(AvatarProcessor.verifySha256(processed.bytes, processed.sha256Hex))
        assertFalse(AvatarProcessor.verifySha256(processed.bytes, "deadbeef"))
        assertTrue(AvatarProcessor.isDecodableImage(processed.bytes))
    }

    @Test(timeout = 15_000L)
    fun activePairRequiresConfirmationBeforeOverwriteFromDeepLink() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = AppDatabase.createInMemory(ctx)
        val prefs = SecurePrefsStore(ctx, TestCipher(), fileName = "overwrite_${System.nanoTime()}.enc")
        val coord = AppStateCoordinator(prefs, OutboxRepository(db.outboxDao()), db.partnerDao())
        coord.ensureIdentityKeys()

        val p1 = CryptoEngine.generateIdentityKeys()
        val p1Uri = PairingCodec.encode(
            PairBundle(PairingCodec.CURRENT_VERSION, p1.x25519Public, p1.ed25519Public, CryptoEngine.generateClientAuthKeyPair().publicKey, CryptoEngine.ed25519SeedToTorV3Address(p1.ed25519PrivateSeed), ByteArray(16) { 1 })
        )
        coord.markSelfCodeShared()
        coord.importPartnerCode(p1Uri)
        coord.finalizeMutualExchange()
        coord.confirmSasMatch()
        assertEquals(PairingStep.PAIRED, coord.state.value.pairingStep)

        val p2 = CryptoEngine.generateIdentityKeys()
        val p2Uri = PairingCodec.encode(
            PairBundle(PairingCodec.CURRENT_VERSION, p2.x25519Public, p2.ed25519Public, CryptoEngine.generateClientAuthKeyPair().publicKey, CryptoEngine.ed25519SeedToTorV3Address(p2.ed25519PrivateSeed), ByteArray(16) { 2 })
        )
        coord.requestOverwriteWithUri(p2Uri)
        assertNotNull(coord.state.value.pendingOverwriteUri)
        assertEquals(PairingStep.PAIRED, coord.state.value.pairingStep)

        coord.dismissOverwritePairing()
        assertNull(coord.state.value.pendingOverwriteUri)
        assertEquals(PairingStep.PAIRED, coord.state.value.pairingStep)

        coord.requestOverwriteWithUri(p2Uri)
        coord.confirmOverwritePairing()
        assertEquals(PairingStep.MUTUAL_EXCHANGE, coord.state.value.pairingStep)
        assertNotNull(coord.state.value.importedPartnerBundle)
        db.close()
    }
}
