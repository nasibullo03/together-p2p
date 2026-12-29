package dev.together.p2p.crypto

import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.digests.SHA3Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Base64

object CryptoEngine {

    private val secureRandom = SecureRandom()
    private val ONION_CHECKSUM_PREFIX = ".onion checksum".toByteArray(Charsets.US_ASCII)
    private const val ONION_VERSION_V3: Byte = 0x03
    private const val OVERLAP_WINDOW_SECONDS = 12L * 3600L
    private const val BASE32_ALPHABET = "abcdefghijklmnopqrstuvwxyz234567"

    fun generateIdentityKeys(): IdentityKeys {
        val edPriv = Ed25519PrivateKeyParameters(secureRandom)
        val xPriv = X25519PrivateKeyParameters(secureRandom)
        return IdentityKeys(
            ed25519PrivateSeed = edPriv.encoded,
            ed25519Public = edPriv.generatePublicKey().encoded,
            x25519Private = xPriv.encoded,
            x25519Public = xPriv.generatePublicKey().encoded,
        )
    }

    fun generateClientAuthKeyPair(): ClientAuthKeyPair {
        val xPriv = X25519PrivateKeyParameters(secureRandom)
        return ClientAuthKeyPair(
            privateKey = xPriv.encoded,
            publicKey = xPriv.generatePublicKey().encoded,
        )
    }

    fun generateEphemeralSessionKey(nowUtcMs: Long = System.currentTimeMillis()): EphemeralSessionKey {
        val xPriv = X25519PrivateKeyParameters(secureRandom)
        val nonce = ByteArray(32).also { secureRandom.nextBytes(it) }
        return EphemeralSessionKey(
            x25519Private = xPriv.encoded,
            x25519Public = xPriv.generatePublicKey().encoded,
            sessionNonce = nonce,
            createdAtUtcMs = nowUtcMs,
        )
    }

    fun x25519Agree(selfPriv: ByteArray, partnerPub: ByteArray): ByteArray {
        require(selfPriv.size == 32) { "Expected 32-byte X25519 private key" }
        require(partnerPub.size == 32) { "Expected 32-byte X25519 public key" }
        val agreement = X25519Agreement()
        agreement.init(X25519PrivateKeyParameters(selfPriv, 0))
        val out = ByteArray(agreement.agreementSize)
        agreement.calculateAgreement(X25519PublicKeyParameters(partnerPub, 0), out, 0)
        if (out.all { it == 0.toByte() }) {
            out.fill(0)
            throw IllegalArgumentException("Invalid X25519 peer public key (low-order / all-zero secret)")
        }
        return out
    }

    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int = 32): ByteArray {
        val hkdf = HKDFBytesGenerator(SHA256Digest())
        hkdf.init(HKDFParameters(ikm, salt, info))
        return ByteArray(length).also { hkdf.generateBytes(it, 0, length) }
    }

    fun derivePairRootSecret(
        selfX25519Priv: ByteArray,
        selfX25519Pub: ByteArray,
        partnerX25519Pub: ByteArray,
        selfNonce: ByteArray,
        partnerNonce: ByteArray,
    ): ByteArray {
        val shared = x25519Agree(selfX25519Priv, partnerX25519Pub)
        val selfFirst = compareBytes(selfX25519Pub, partnerX25519Pub) <= 0
        val salt = if (selfFirst) {
            selfNonce + partnerNonce + selfX25519Pub + partnerX25519Pub
        } else {
            partnerNonce + selfNonce + partnerX25519Pub + selfX25519Pub
        }
        return hkdfSha256(
            ikm = shared,
            salt = salt,
            info = "together-p2p-pair-root-v1".toByteArray(Charsets.UTF_8),
            length = 32,
        ).also { shared.fill(0) }
    }

    /**
     * Binds all public pairing identities (X25519, Ed25519, client-auth X25519, and .onion)
     * plus pairing nonces into `pairRootSecret` so SAS verification detects MITM swaps of
     * Tor routing or client-auth keys inside `tg2p://pair` bundles.
     */
    fun derivePairRootSecretV2(
        selfX25519Priv: ByteArray,
        selfX25519Pub: ByteArray,
        partnerX25519Pub: ByteArray,
        selfEd25519Pub: ByteArray,
        partnerEd25519Pub: ByteArray,
        selfClientAuthPub: ByteArray,
        partnerClientAuthPub: ByteArray,
        selfOnionAddress: String,
        partnerOnionAddress: String,
        selfNonce: ByteArray,
        partnerNonce: ByteArray,
    ): ByteArray {
        val shared = x25519Agree(selfX25519Priv, partnerX25519Pub)
        val selfFirst = compareBytes(selfX25519Pub, partnerX25519Pub) <= 0
        val selfBlock = selfNonce + selfX25519Pub + selfEd25519Pub + selfClientAuthPub +
            selfOnionAddress.lowercase().toByteArray(Charsets.US_ASCII)
        val partnerBlock = partnerNonce + partnerX25519Pub + partnerEd25519Pub + partnerClientAuthPub +
            partnerOnionAddress.lowercase().toByteArray(Charsets.US_ASCII)
        val salt = if (selfFirst) selfBlock + partnerBlock else partnerBlock + selfBlock
        return hkdfSha256(
            ikm = shared,
            salt = salt,
            info = "together-p2p-pair-root-v2".toByteArray(Charsets.UTF_8),
            length = 32,
        ).also { shared.fill(0) }
    }

    fun deriveEpochOnionSeed(
        pairRootSecret: ByteArray,
        epochIndex: Long,
        roleTag: String,
    ): ByteArray {
        require(pairRootSecret.size == 32) { "Expected 32-byte pair root secret" }
        val info = ByteBuffer.allocate(32 + roleTag.length)
            .put("onion-v3|".toByteArray(Charsets.US_ASCII))
            .putLong(epochIndex)
            .put('|'.code.toByte())
            .put(roleTag.toByteArray(Charsets.UTF_8))
            .array()
        return hkdfSha256(
            ikm = pairRootSecret,
            salt = "together-epoch-salt-v1".toByteArray(Charsets.US_ASCII),
            info = info,
            length = 32,
        )
    }

    fun activeEpochIndices(nowUtcMs: Long, periodSeconds: Long = 86_400L): List<Long> {
        require(periodSeconds > 0L) { "periodSeconds must be positive" }
        val nowSec = (nowUtcMs / 1000L).coerceAtLeast(0L)
        val epoch = nowSec / periodSeconds
        val offsetInEpoch = nowSec % periodSeconds
        val overlap = minOf(OVERLAP_WINDOW_SECONDS, periodSeconds / 2L)
        return if (epoch > 0L && offsetInEpoch < overlap) {
            listOf(epoch, epoch - 1L)
        } else {
            listOf(epoch)
        }
    }

    fun ed25519SeedToTorV3Address(seed32: ByteArray): String {
        require(seed32.size == 32) { "Expected 32-byte Ed25519 seed" }
        val pubKey = Ed25519PrivateKeyParameters(seed32, 0).generatePublicKey().encoded
        return ed25519PublicToTorV3Address(pubKey)
    }

    fun ed25519PublicToTorV3Address(pubKey32: ByteArray): String {
        require(pubKey32.size == 32) { "Expected 32-byte Ed25519 public key" }
        val checksum = torV3Checksum(pubKey32)
        val raw = ByteArray(35)
        System.arraycopy(pubKey32, 0, raw, 0, 32)
        raw[32] = checksum[0]
        raw[33] = checksum[1]
        raw[34] = ONION_VERSION_V3
        return base32Encode(raw) + ".onion"
    }

    fun isValidTorV3Address(onionAddress: String): Boolean {
        val lower = onionAddress.lowercase()
        if (!lower.endsWith(".onion") || lower.length != 62) return false
        val body = lower.removeSuffix(".onion")
        val decoded = base32Decode(body) ?: return false
        if (decoded.size != 35) return false
        if (decoded[34] != ONION_VERSION_V3) return false
        val pub = decoded.copyOfRange(0, 32)
        val expectedChecksum = torV3Checksum(pub)
        return decoded[32] == expectedChecksum[0] && decoded[33] == expectedChecksum[1]
    }

    fun x25519KeyToTorBase32(key32: ByteArray): String {
        require(key32.size == 32) { "Expected 32-byte X25519 key" }
        return base32Encode(key32)
    }

    fun x25519KeyToTorBase64(key32: ByteArray): String {
        require(key32.size == 32) { "Expected 32-byte X25519 key" }
        return Base64.getEncoder().encodeToString(key32)
    }

    private fun torV3Checksum(pubKey32: ByteArray): ByteArray {
        val digest = SHA3Digest(256)
        digest.update(ONION_CHECKSUM_PREFIX, 0, ONION_CHECKSUM_PREFIX.size)
        digest.update(pubKey32, 0, pubKey32.size)
        digest.update(ONION_VERSION_V3)
        val full = ByteArray(32)
        digest.doFinal(full, 0)
        return byteArrayOf(full[0], full[1])
    }

    fun compareBytes(a: ByteArray, b: ByteArray): Int {
        val minLen = minOf(a.size, b.size)
        for (i in 0 until minLen) {
            val ai = a[i].toInt() and 0xFF
            val bi = b[i].toInt() and 0xFF
            if (ai != bi) return ai - bi
        }
        return a.size - b.size
    }

    fun base32Encode(data: ByteArray): String {
        val out = StringBuilder((data.size * 8 + 4) / 5)
        var buffer = 0
        var bitsLeft = 0
        for (byte in data) {
            buffer = (buffer shl 8) or (byte.toInt() and 0xFF)
            bitsLeft += 8
            while (bitsLeft >= 5) {
                val index = (buffer ushr (bitsLeft - 5)) and 0x1F
                bitsLeft -= 5
                out.append(BASE32_ALPHABET[index])
            }
        }
        if (bitsLeft > 0) {
            val index = (buffer shl (5 - bitsLeft)) and 0x1F
            out.append(BASE32_ALPHABET[index])
        }
        return out.toString()
    }

    fun base32Decode(input: String): ByteArray? {
        val clean = input.lowercase().trimEnd('=')
        if (clean.isEmpty()) return null
        val out = ByteArray((clean.length * 5) / 8)
        var buffer = 0
        var bitsLeft = 0
        var outIndex = 0
        for (ch in clean) {
            val val5 = when (ch) {
                in 'a'..'z' -> ch - 'a'
                in '2'..'7' -> ch - '2' + 26
                else -> return null
            }
            buffer = (buffer shl 5) or val5
            bitsLeft += 5
            if (bitsLeft >= 8) {
                out[outIndex++] = ((buffer ushr (bitsLeft - 8)) and 0xFF).toByte()
                bitsLeft -= 8
            }
        }
        return if (outIndex == out.size) out else out.copyOf(outIndex)
    }
}
