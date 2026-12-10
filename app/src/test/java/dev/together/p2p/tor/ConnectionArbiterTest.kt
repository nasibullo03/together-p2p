package dev.together.p2p.tor

import dev.together.p2p.crypto.CryptoEngine
import dev.together.p2p.protocol.ActivityState
import dev.together.p2p.protocol.PeerMessage
import dev.together.p2p.protocol.PulseType
import dev.together.p2p.storage.AppDatabase
import dev.together.p2p.storage.OutboxRepository
import dev.together.p2p.storage.PairConfig
import dev.together.p2p.storage.StoredBridgeMode
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ConnectionArbiterTest {

    @Test
    fun simultaneousOpenKeepsLowerKeyInitiatorAndFlushesOutbox() = runTest {
        val kLow = ByteArray(32) { 0x01 }
        val kHigh = ByteArray(32) { 0xFE.toByte() }

        assertTrue(ConnectionArbiter.shouldInitiatePrimary(kLow, kHigh))
        assertFalse(ConnectionArbiter.shouldInitiatePrimary(kHigh, kLow))

        // Both connections present simultaneously: lower key keeps outbound, higher keeps inbound
        assertEquals(
            ArbitrationAction.KEEP_OUTBOUND_CLOSE_INBOUND,
            ConnectionArbiter.resolveSimultaneousOpen(
                hasInbound = true,
                hasOutbound = true,
                selfIsPrimaryInitiator = true,
            ),
        )
        assertEquals(
            ArbitrationAction.KEEP_INBOUND_CLOSE_OUTBOUND,
            ConnectionArbiter.resolveSimultaneousOpen(
                hasInbound = true,
                hasOutbound = true,
                selfIsPrimaryInitiator = false,
            ),
        )

        // Verify outbox flush delivers all pending packets and clears acked ones
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = AppDatabase.createInMemory(ctx)
        val outbox = OutboxRepository(db.outboxDao())
        val loc = PeerMessage.LocationPacket(10L, 55.7, 37.6, 5f, 0f, 0f, 95, true, ActivityState.STILL, 1000L, false)
        val pulse = PeerMessage.PulsePacket(11L, PulseType.PING_NOW, 1001L)
        outbox.enqueueLatestLocation(loc, createdAtMs = 1000L)
        outbox.enqueuePulse(pulse, createdAtMs = 1001L)

        val sent = mutableListOf<PeerMessage>()
        val flushedCount = OutboxFlusher.flushPending(
            outbox = outbox,
            nowUtcMs = 2000L,
            sendFrame = { msg ->
                sent += msg
                true
            },
        )
        assertEquals(2, flushedCount)
        assertEquals(2, sent.size)
        // Acknowledge seqId 10 -> only 11 stays pending until its Ack arrives
        outbox.markAcked(10L)
        assertEquals(listOf(11L), outbox.pendingMessages(2000L).map { it.seqId })
        db.close()
    }

    @Test
    fun bootstrapCascadeTransitionsFromDirectToSnowflakeAfterTimeout() {
        assertEquals(
            TransportStep.DIRECT,
            TorBootstrapCascadePolicy.selectTransport(
                mode = StoredBridgeMode.AUTO,
                directElapsedMs = 5_000L,
                directTimeoutMs = 12_000L,
                customBridges = emptyList(),
            ),
        )
        assertEquals(
            TransportStep.SNOWFLAKE,
            TorBootstrapCascadePolicy.selectTransport(
                mode = StoredBridgeMode.AUTO,
                directElapsedMs = 12_001L,
                directTimeoutMs = 12_000L,
                customBridges = emptyList(),
            ),
        )
        assertEquals(
            TransportStep.OBFS4(listOf("obfs4 1.2.3.4:443 ABC cert=xyz iat-mode=0")),
            TorBootstrapCascadePolicy.selectTransport(
                mode = StoredBridgeMode.CUSTOM_OBFS4,
                directElapsedMs = 0L,
                directTimeoutMs = 12_000L,
                customBridges = listOf("obfs4 1.2.3.4:443 ABC cert=xyz iat-mode=0"),
            ),
        )
    }

    @Test
    fun epochHiddenServiceRegistersCurrentAndPreviousEpochDuringOverlap() {
        val idA = CryptoEngine.generateIdentityKeys()
        val caA = CryptoEngine.generateClientAuthKeyPair()
        val idB = CryptoEngine.generateIdentityKeys()
        val caB = CryptoEngine.generateClientAuthKeyPair()
        val root = CryptoEngine.derivePairRootSecret(
            idA.x25519Private, idA.x25519Public, idB.x25519Public, ByteArray(16) { 1 }, ByteArray(16) { 2 }
        )
        val pairConfig = PairConfig(
            partnerIdentityX25519Pub = idB.x25519Public,
            partnerIdentityEd25519Pub = idB.ed25519Public,
            partnerClientAuthX25519Pub = caB.publicKey,
            partnerOnionAddress = CryptoEngine.ed25519SeedToTorV3Address(idB.ed25519PrivateSeed),
            pairRootSecret = root,
            roleTag = "roleA",
            sasVerified = true,
        )

        val nowOverlap = 20_000L * 86_400L * 1000L + 60_000L
        val plan = HiddenServicePlanner.plan(
            selfIdentity = idA,
            pairConfig = pairConfig,
            onionRotationEnabled = true,
            nowUtcMs = nowOverlap,
        )
        assertEquals(2, plan.selfServices.size)
        assertEquals(listOf(20_000L, 19_999L), plan.selfServices.map { it.epochIndex })
        assertEquals(2, plan.partnerAddresses.size)
        assertTrue(plan.partnerAddresses.all { CryptoEngine.isValidTorV3Address(it) })

        // Verify Tor HiddenServiceDir files on disk (96-byte secret, 64-byte pub, hostname, authorized_clients)
        val tmpDir = Files.createTempDirectory("hs_test").toFile()
        try {
            val spec = plan.selfServices.first()
            TorHiddenServiceFiles.prepareDirectory(tmpDir, spec)
            val sec = File(tmpDir, "hs_ed25519_secret_key").readBytes()
            val pub = File(tmpDir, "hs_ed25519_public_key").readBytes()
            val host = File(tmpDir, "hostname").readText().trim()
            val auth = File(tmpDir, "authorized_clients/partner.auth").readText().trim()

            assertEquals(96, sec.size)
            assertEquals("== ed25519v1-secret: type0 ==", String(sec, 0, 29, Charsets.US_ASCII))
            assertArrayEquals(byteArrayOf(0, 0, 0), sec.copyOfRange(29, 32))
            assertEquals(64, pub.size)
            assertEquals(spec.onionAddress, host)
            assertTrue(auth.startsWith("descriptor:x25519:"))
            assertEquals("descriptor:x25519:" + CryptoEngine.x25519KeyToTorBase32(caB.publicKey), auth)
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
