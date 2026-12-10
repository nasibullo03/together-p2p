package dev.together.p2p.protocol

import dev.together.p2p.crypto.CryptoEngine
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class NoiseSessionTest {

    private fun establishPair(): Pair<NoiseSession, NoiseSession> {
        val idA = CryptoEngine.generateIdentityKeys()
        val idB = CryptoEngine.generateIdentityKeys()
        val nonceA = ByteArray(16) { (it + 1).toByte() }
        val nonceB = ByteArray(16) { (it + 50).toByte() }
        val root = CryptoEngine.derivePairRootSecret(
            idA.x25519Private, idA.x25519Public, idB.x25519Public, nonceA, nonceB
        )
        val ephA = CryptoEngine.generateEphemeralSessionKey()
        val ephB = CryptoEngine.generateEphemeralSessionKey()

        val aToBOut = PipedOutputStream()
        val aToBIn = PipedInputStream(aToBOut, 65536)
        val bToAOut = PipedOutputStream()
        val bToAIn = PipedInputStream(bToAOut, 65536)

        val exec = Executors.newFixedThreadPool(2)
        try {
            val fA = exec.submit(Callable {
                NoiseSession.performInitiatorHandshake(
                    input = bToAIn,
                    output = aToBOut,
                    selfIdentity = idA,
                    partnerIdentityX25519Pub = idB.x25519Public,
                    pairRootSecret = root,
                    ephemeralKey = ephA,
                )
            })
            val fB = exec.submit(Callable {
                NoiseSession.performResponderHandshake(
                    input = aToBIn,
                    output = bToAOut,
                    selfIdentity = idB,
                    partnerIdentityX25519Pub = idA.x25519Public,
                    pairRootSecret = root,
                    ephemeralKey = ephB,
                )
            })
            return fA.get() to fB.get()
        } finally {
            exec.shutdown()
        }
    }

    @Test
    fun initiatorAndResponderEstablishForwardSecretSessionAndExchangePackets() {
        val (sessionA, sessionB) = establishPair()
        assertEquals(sessionA.keyFingerprint(), sessionB.keyFingerprint())

        val loc = PeerMessage.LocationPacket(
            seqId = 1L,
            lat = 55.7558,
            lng = 37.6173,
            accuracyMeters = 8.5f,
            speedMps = 1.4f,
            bearing = 90.0f,
            batteryPct = 82,
            isCharging = false,
            activityState = ActivityState.WALKING,
            timestampUtcMs = 1_700_000_000_000L,
            isPaused = false,
        )
        val cipherLoc = sessionA.encryptMessage(loc)
        val decodedLoc = sessionB.decryptMessage(cipherLoc)
        assertEquals(loc, decodedLoc)

        val pulse = PeerMessage.PulsePacket(
            seqId = 2L,
            pulseType = PulseType.PING_NOW,
            timestampUtcMs = 1_700_000_001_000L,
        )
        val decodedPulse = sessionA.decryptMessage(sessionB.encryptMessage(pulse))
        assertEquals(pulse, decodedPulse)

        val profile = PeerMessage.ProfilePacket(
            seqId = 3L,
            displayName = "Alex",
            avatarSha256 = "abcd1234",
            chunkIndex = 0,
            totalChunks = 1,
            avatarChunk = byteArrayOf(1, 2, 3, 4),
        )
        val decodedProfile = sessionB.decryptMessage(sessionA.encryptMessage(profile)) as PeerMessage.ProfilePacket
        assertEquals("Alex", decodedProfile.displayName)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), decodedProfile.avatarChunk)

        sessionA.close()
        sessionB.close()
    }

    @Test
    fun twoSessionsGenerateDifferentFingerprintsAndCiphertexts() {
        val idA = CryptoEngine.generateIdentityKeys()
        val idB = CryptoEngine.generateIdentityKeys()
        val root = CryptoEngine.derivePairRootSecret(
            idA.x25519Private, idA.x25519Public, idB.x25519Public, ByteArray(16) { 1 }, ByteArray(16) { 2 }
        )

        fun runSession(): Pair<String, ByteArray> {
            val ephA = CryptoEngine.generateEphemeralSessionKey()
            val ephB = CryptoEngine.generateEphemeralSessionKey()
            val aOut = PipedOutputStream()
            val aIn = PipedInputStream(aOut, 65536)
            val bOut = PipedOutputStream()
            val bIn = PipedInputStream(bOut, 65536)
            val exec = Executors.newFixedThreadPool(2)
            try {
                val fA = exec.submit(Callable {
                    NoiseSession.performInitiatorHandshake(bIn, aOut, idA, idB.x25519Public, root, ephA)
                })
                val fB = exec.submit(Callable {
                    NoiseSession.performResponderHandshake(aIn, bOut, idB, idA.x25519Public, root, ephB)
                })
                val sa = fA.get()
                val sb = fB.get()
                val ct = sa.encryptMessage(PeerMessage.AckPacket(ackSeqId = 9L))
                val fp = sa.keyFingerprint()
                sa.close()
                sb.close()
                return fp to ct
            } finally {
                exec.shutdown()
            }
        }

        val (fp1, ct1) = runSession()
        val (fp2, ct2) = runSession()
        assertNotEquals(fp1, fp2)
        assertFalse(ct1.contentEquals(ct2))
    }

    @Test
    fun padToBucketAlignsSizesTo512_2048_16384() {
        val small = ByteArray(40) { 0x11 }
        val paddedSmall = FrameCodec.padToBucket(small)
        assertEquals(512, paddedSmall.size)
        assertArrayEquals(small, FrameCodec.unpad(paddedSmall))

        val medium = ByteArray(700) { 0x22 }
        val paddedMedium = FrameCodec.padToBucket(medium)
        assertEquals(2048, paddedMedium.size)
        assertArrayEquals(medium, FrameCodec.unpad(paddedMedium))

        val large = ByteArray(3000) { 0x33 }
        val paddedLarge = FrameCodec.padToBucket(large)
        assertEquals(16384, paddedLarge.size)
        assertArrayEquals(large, FrameCodec.unpad(paddedLarge))
    }

    @Test
    fun rejectsTamperedFrameReplayAndOversizedLength() {
        val (sessionA, sessionB) = establishPair()
        val ct = sessionA.encryptMessage(PeerMessage.AckPacket(ackSeqId = 42L))

        val tampered = ct.copyOf()
        tampered[tampered.size - 1] = (tampered[tampered.size - 1].toInt() xor 0xFF).toByte()
        val tamperedRejected = runCatching { sessionB.decryptMessage(tampered) }.isFailure
        assertTrue("Tampered frame must be rejected", tamperedRejected)

        // Valid decrypt advances receive counter to 1
        val ok = sessionB.decryptMessage(ct)
        assertEquals(PeerMessage.AckPacket(42L), ok)

        // Replay exact same frame must be rejected
        val replayRejected = runCatching { sessionB.decryptMessage(ct) }.isFailure
        assertTrue("Replayed frame must be rejected", replayRejected)

        // Oversized length prefix > 1 MiB must throw IOException without allocating 100 MB
        val hugeLen = ByteBuffer.allocate(4).putInt(2_000_000).array()
        val oversizedRejected = try {
            FrameCodec.readFrame(ByteArrayInputStream(hugeLen), maxBytes = 1_048_576)
            false
        } catch (_: IOException) {
            true
        }
        assertTrue("Oversized frame must be rejected", oversizedRejected)

        sessionA.close()
        sessionB.close()
    }
}
