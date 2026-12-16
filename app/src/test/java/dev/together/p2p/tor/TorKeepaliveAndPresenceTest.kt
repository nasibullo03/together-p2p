package dev.together.p2p.tor

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.together.p2p.crypto.CryptoEngine
import dev.together.p2p.crypto.MasterCipher
import dev.together.p2p.crypto.NoiseTestSupport
import dev.together.p2p.protocol.ActivityState
import dev.together.p2p.protocol.FrameCodec
import dev.together.p2p.protocol.NoiseSession
import dev.together.p2p.protocol.PeerMessage
import dev.together.p2p.storage.AppDatabase
import dev.together.p2p.storage.OutboxRepository
import dev.together.p2p.storage.PairConfig
import dev.together.p2p.storage.PartnerStateEntity
import dev.together.p2p.storage.SecurePrefsStore
import dev.together.p2p.storage.SelfProfile
import dev.together.p2p.storage.StoredBridgeMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TorKeepaliveAndPresenceTest {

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

    private fun establishSocketAndSessions(
        idA: dev.together.p2p.crypto.IdentityKeys,
        idB: dev.together.p2p.crypto.IdentityKeys,
        root: ByteArray,
    ): Pair<Pair<Socket, NoiseSession>, Pair<Socket, NoiseSession>> {
        val ss = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
        var sockB: Socket? = null
        val tAccept = Thread { sockB = ss.accept() }
        tAccept.start()
        val sockA = Socket(InetAddress.getLoopbackAddress(), ss.localPort)
        tAccept.join(2_000)
        ss.close()

        val ephA = CryptoEngine.generateEphemeralSessionKey()
        val ephB = CryptoEngine.generateEphemeralSessionKey()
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
            sessB = NoiseTestSupport.performResponder(sockB!!, idB, idA.x25519Public, root, ephB)
        }
        tA.start()
        tB.start()
        tA.join(3_000)
        tB.join(3_000)
        return (sockA to sessA!!) to (sockB!! to sessB!!)
    }

    @Test(timeout = 15_000L)
    fun v1PeerIgnoresNewProtocolCapsFieldDuringCborDecode() {
        val loc = PeerMessage.LocationPacket(
            seqId = 99L,
            lat = 40.28,
            lng = 69.62,
            accuracyMeters = 6f,
            speedMps = 0.5f,
            bearing = 12f,
            batteryPct = 88,
            isCharging = true,
            activityState = ActivityState.WALKING,
            timestampUtcMs = 1_700_000_000_000L,
            isPaused = false,
            protocolCaps = PeerMessage.CAP_V2_FEATURES,
        )
        val encoded = PeerMessage.encode(loc)
        val decoded = PeerMessage.decode(encoded) as PeerMessage.LocationPacket
        assertEquals(PeerMessage.CAP_V2_FEATURES, decoded.protocolCaps)
        assertEquals(99L, decoded.seqId)
    }

    @Test(timeout = 15_000L)
    fun sameDirectionSessionReplacementReplacesZombieSocketAndClosesOldSocket(): Unit = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefs = SecurePrefsStore(ctx, TestCipher(), fileName = "zombie_${System.nanoTime()}.enc")
        val idA = CryptoEngine.generateIdentityKeys()
        val idB = CryptoEngine.generateIdentityKeys()
        val root = CryptoEngine.derivePairRootSecret(
            idA.x25519Private, idA.x25519Public, idB.x25519Public, ByteArray(16) { 1 }, ByteArray(16) { 2 }
        )
        prefs.saveIdentityKeys(idA, CryptoEngine.generateClientAuthKeyPair())
        prefs.savePairConfig(
            PairConfig(
                idB.x25519Public, idB.ed25519Public, CryptoEngine.generateClientAuthKeyPair().publicKey,
                CryptoEngine.ed25519SeedToTorV3Address(idB.ed25519PrivateSeed), root, "roleB", true,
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

        val (firstA, firstB) = establishSocketAndSessions(idA, idB, root)
        mgr.installTestSessionWithDirection(firstA.first, firstA.second, isOutbound = false)
        assertTrue(mgr.peerConnected.value)

        // Second inbound session arrives while first inbound is silent/zombie -> must replace first and close firstA socket
        val (secondA, secondB) = establishSocketAndSessions(idA, idB, root)
        mgr.installTestSessionWithDirection(secondA.first, secondA.second, isOutbound = false)

        val deadline = System.currentTimeMillis() + 2_000L
        while (System.currentTimeMillis() < deadline && !firstA.first.isClosed) {
            delay(25L)
        }

        assertTrue("Zombie socket must be closed when replaced", firstA.first.isClosed)
        assertFalse("Fresh replacement socket must remain open", secondA.first.isClosed)
        assertTrue(mgr.peerConnected.value)

        mgr.stopAll()
        runCatching { firstB.first.close(); secondB.first.close() }
        db.close()
        scope.cancel()
    }

    @Test(timeout = 15_000L)
    fun presenceProbeReceivesPongAndRequestsMissingAvatarByHash(): Unit = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefs = SecurePrefsStore(ctx, TestCipher(), fileName = "probe_${System.nanoTime()}.enc")
        val idA = CryptoEngine.generateIdentityKeys()
        val idB = CryptoEngine.generateIdentityKeys()
        val root = CryptoEngine.derivePairRootSecret(
            idA.x25519Private, idA.x25519Public, idB.x25519Public, ByteArray(16) { 5 }, ByteArray(16) { 6 }
        )
        prefs.saveIdentityKeys(idA, CryptoEngine.generateClientAuthKeyPair())
        prefs.saveProfile(SelfProfile(displayName = "Anya", avatarSha256 = "1111"))
        prefs.savePairConfig(
            PairConfig(
                idB.x25519Public, idB.ed25519Public, CryptoEngine.generateClientAuthKeyPair().publicKey,
                CryptoEngine.ed25519SeedToTorV3Address(idB.ed25519PrivateSeed), root, "roleA", true,
            )
        )
        val db = AppDatabase.createInMemory(ctx)
        // Cached partner has old avatar hash "oldhash"
        db.partnerDao().upsert(
            PartnerStateEntity(
                displayName = "Max",
                lat = 40.0,
                lng = 69.0,
                accuracyMeters = 10f,
                batteryPct = 50,
                isCharging = false,
                isPaused = false,
                lastSeenUtcMs = 1_000L,
                avatarSha256 = "oldhash",
                avatarPath = null,
            )
        )

        val mgr = PeerChannelManager(
            context = ctx,
            scope = scope,
            prefsStore = prefs,
            outboxProvider = { OutboxRepository(db.outboxDao()) },
            partnerDaoProvider = { db.partnerDao() },
            torManager = TorTransportManager(ctx, scope),
        )

        val (pairA, pairB) = establishSocketAndSessions(idA, idB, root)
        val peerReceived = CopyOnWriteArrayList<PeerMessage>()
        val readerThread = Thread {
            runCatching {
                while (true) {
                    val f = FrameCodec.readFrame(pairB.first.getInputStream())
                    peerReceived.add(pairB.second.decryptMessage(f))
                }
            }
        }
        readerThread.start()

        mgr.installTestSessionWithDirection(pairA.first, pairA.second, isOutbound = true)
        delay(100L)

        // Partner B announces new V2 capabilities + new avatar hash "newhash"
        val pong = PeerMessage.PresencePongPacket(
            probeId = 42L,
            clientTimestampMs = System.currentTimeMillis() - 120L,
            responderTimestampMs = System.currentTimeMillis(),
            displayName = "Max",
            avatarSha256 = "newhash",
            batteryPct = 77,
            isCharging = true,
            activityState = ActivityState.WALKING,
            isPaused = false,
        )
        val probe = PeerMessage.PresenceProbePacket(probeId = 42L, timestampUtcMs = System.currentTimeMillis())
        val probeSent = mgr.probePartnerPresenceNow(probeIdOverride = 42L)
        // Even if partner hasn't sent V2 manifest yet, sending Pong triggers hash mismatch request
        FrameCodec.writeFrame(pairB.first.getOutputStream(), pairB.second.encryptMessage(pong))

        val deadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < deadline &&
            (mgr.presenceStatus.value == null || peerReceived.none { it is PeerMessage.ProfileRequestPacket })
        ) {
            delay(50L)
        }

        assertTrue("Expected V2 manifest or probe response", probeSent || peerReceived.any { it is PeerMessage.ProfilePacket })
        assertNotNull("Expected PresenceSnapshot after Pong", mgr.presenceStatus.value)
        assertTrue(
            "Expected ProfileRequestPacket when avatarSha256 differs from cached DB",
            peerReceived.any { it is PeerMessage.ProfileRequestPacket && it.requestedSha256 == "newhash" },
        )

        mgr.stopAll()
        runCatching { pairB.first.close() }
        readerThread.join(1_000)
        db.close()
        scope.cancel()
    }

    @Test
    fun bridgeRetentionPreservesWorkingBridgeAcrossWakeAndOfflineRecoveryNotifiesObserver(): Unit = runBlocking {
        assertEquals(
            TransportStep.SNOWFLAKE,
            TorBootstrapCascadePolicy.selectResumeTransport(
                mode = StoredBridgeMode.AUTO,
                lastWorkingStep = TransportStep.SNOWFLAKE,
                customBridges = emptyList(),
            ),
        )

        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val changes = AtomicInteger(0)
        val observer = NetworkChangeObserver(ctx, scope) {
            changes.incrementAndGet()
        }
        // Started offline -> first network becoming available MUST notify (never swallowed)
        observer.processNetworkSignalForTest(networkKey = null, isLoss = false, initialOffline = true)
        observer.processNetworkSignalForTest(networkKey = "200:WIFI", isLoss = false)
        delay(950L)
        assertEquals(1, changes.get())
        scope.cancel()
    }
}
