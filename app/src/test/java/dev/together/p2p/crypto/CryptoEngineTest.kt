package dev.together.p2p.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CryptoEngineTest {

    @Test
    fun ephemeralSessionKeysDifferAcrossLaunches() {
        val first = CryptoEngine.generateEphemeralSessionKey(nowUtcMs = 1_700_000_000_000L)
        val second = CryptoEngine.generateEphemeralSessionKey(nowUtcMs = 1_700_000_005_000L)

        assertEquals(32, first.x25519Private.size)
        assertEquals(32, first.x25519Public.size)
        assertEquals(32, first.sessionNonce.size)
        assertFalse(first.x25519Public.contentEquals(second.x25519Public))
        assertFalse(first.x25519Private.contentEquals(second.x25519Private))
        assertFalse(first.sessionNonce.contentEquals(second.sessionNonce))
    }

    @Test
    fun derivePairRootSecretIsSymmetricAndOrderIndependent() {
        val idA = CryptoEngine.generateIdentityKeys()
        val idB = CryptoEngine.generateIdentityKeys()
        val nonceA = ByteArray(16) { (it + 1).toByte() }
        val nonceB = ByteArray(16) { (it + 101).toByte() }

        val rootFromA = CryptoEngine.derivePairRootSecret(
            selfX25519Priv = idA.x25519Private,
            selfX25519Pub = idA.x25519Public,
            partnerX25519Pub = idB.x25519Public,
            selfNonce = nonceA,
            partnerNonce = nonceB,
        )
        val rootFromB = CryptoEngine.derivePairRootSecret(
            selfX25519Priv = idB.x25519Private,
            selfX25519Pub = idB.x25519Public,
            partnerX25519Pub = idA.x25519Public,
            selfNonce = nonceB,
            partnerNonce = nonceA,
        )

        assertEquals(32, rootFromA.size)
        assertArrayEquals(rootFromA, rootFromB)
    }

    @Test
    fun deterministicEpochWindowSupportsPreviousEpoch() {
        val secret = ByteArray(32) { (it * 7 + 3).toByte() }
        val periodSec = 86_400L // 24 hours
        // 5 minutes after midnight UTC on epoch 20000
        val nowMs = 20_000L * periodSec * 1000L + 5 * 60_000L

        val windows = CryptoEngine.activeEpochIndices(nowUtcMs = nowMs, periodSeconds = periodSec)
        assertEquals(listOf(20_000L, 19_999L), windows)

        // 13 hours after midnight UTC -> outside ±12h overlap window
        val laterMs = 20_000L * periodSec * 1000L + 13 * 3_600_000L
        val laterWindows = CryptoEngine.activeEpochIndices(nowUtcMs = laterMs, periodSeconds = periodSec)
        assertEquals(listOf(20_000L), laterWindows)

        val seedA = CryptoEngine.deriveEpochOnionSeed(secret, epochIndex = 20_000L, roleTag = "roleA")
        val seedA2 = CryptoEngine.deriveEpochOnionSeed(secret, epochIndex = 20_000L, roleTag = "roleA")
        val seedB = CryptoEngine.deriveEpochOnionSeed(secret, epochIndex = 20_000L, roleTag = "roleB")

        assertArrayEquals(seedA, seedA2)
        assertFalse(seedA.contentEquals(seedB))

        val onion = CryptoEngine.ed25519SeedToTorV3Address(seedA)
        assertTrue("Expected .onion suffix, got $onion", onion.endsWith(".onion"))
        assertEquals(62, onion.length) // 56 base32 chars + ".onion"
        assertTrue(CryptoEngine.isValidTorV3Address(onion))

        val addOnionKey = CryptoEngine.ed25519SeedToTorAddOnionKey(seedA)
        assertTrue(addOnionKey.startsWith("ED25519-V3:"))
    }

    @Test
    fun pairingCodecRoundTripAndRejectsCorruptInput() {
        val id = CryptoEngine.generateIdentityKeys()
        val clientAuth = CryptoEngine.generateClientAuthKeyPair()
        val onion = CryptoEngine.ed25519SeedToTorV3Address(id.ed25519PrivateSeed)
        val bundle = PairBundle(
            version = 1,
            identityX25519Pub = id.x25519Public,
            identityEd25519Pub = id.ed25519Public,
            clientAuthX25519Pub = clientAuth.publicKey,
            onionAddress = onion,
            pairingNonce = ByteArray(16) { 0x42.toByte() },
        )

        val encoded = PairingCodec.encode(bundle)
        assertTrue(encoded.startsWith("tg2p://pair?"))

        val decoded = PairingCodec.decode(encoded).getOrThrow()
        assertEquals(bundle.version, decoded.version)
        assertArrayEquals(bundle.identityX25519Pub, decoded.identityX25519Pub)
        assertArrayEquals(bundle.identityEd25519Pub, decoded.identityEd25519Pub)
        assertArrayEquals(bundle.clientAuthX25519Pub, decoded.clientAuthX25519Pub)
        assertEquals(bundle.onionAddress, decoded.onionAddress)
        assertArrayEquals(bundle.pairingNonce, decoded.pairingNonce)

        assertTrue(PairingCodec.decode("tg2p://pair?d=corrupted!!!").isFailure)
        assertTrue(PairingCodec.decode("https://example.com").isFailure)
    }

    @Test
    fun sasVerifierIsDeterministicForPair() {
        val root = ByteArray(32) { (it + 11).toByte() }
        val otherRoot = ByteArray(32) { (it + 12).toByte() }

        val digits1 = SasVerifier.computeSasDigits(root)
        val digits2 = SasVerifier.computeSasDigits(root)
        val emojis1 = SasVerifier.computeSasEmojis(root)
        val emojis2 = SasVerifier.computeSasEmojis(root)

        assertEquals(6, digits1.length)
        assertEquals(digits1, digits2)
        assertEquals(4, emojis1.size)
        assertEquals(emojis1, emojis2)
        assertNotEquals(digits1, SasVerifier.computeSasDigits(otherRoot))
    }

    @Test
    fun x25519EncodingsMatchTorFormats() {
        val pair = CryptoEngine.generateClientAuthKeyPair()
        val b32 = CryptoEngine.x25519KeyToTorBase32(pair.publicKey)
        val b64 = CryptoEngine.x25519KeyToTorBase64(pair.privateKey)
        assertEquals(52, b32.length)
        assertTrue(b32.all { it in 'a'..'z' || it in '2'..'7' })
        assertEquals(44, b64.length)
    }
}
