package dev.together.p2p.crypto

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64

object PairingCodec {

    private const val URI_PREFIX = "tg2p://pair?d="
    const val CURRENT_VERSION = 2
    private const val MIN_SUPPORTED_VERSION = CURRENT_VERSION
    private const val ONION_LEN = 62
    private const val BODY_LEN = 1 + 32 + 32 + 32 + 16 + ONION_LEN
    private const val TOTAL_LEN = BODY_LEN + 4

    fun encode(bundle: PairBundle): String {
        require(bundle.version in MIN_SUPPORTED_VERSION..CURRENT_VERSION) { "Unsupported bundle version" }
        require(bundle.identityX25519Pub.size == 32 && !bundle.identityX25519Pub.all { it == 0.toByte() })
        require(bundle.identityEd25519Pub.size == 32 && !bundle.identityEd25519Pub.all { it == 0.toByte() })
        require(bundle.clientAuthX25519Pub.size == 32 && !bundle.clientAuthX25519Pub.all { it == 0.toByte() }) {
            "Invalid zero client-auth key"
        }
        require(bundle.pairingNonce.size == 16)
        require(CryptoEngine.isValidTorV3Address(bundle.onionAddress)) { "Invalid Tor v3 onion" }

        val onionBytes = bundle.onionAddress.lowercase().toByteArray(Charsets.US_ASCII)
        val body = ByteBuffer.allocate(BODY_LEN)
            .put(bundle.version.toByte())
            .put(bundle.identityX25519Pub)
            .put(bundle.identityEd25519Pub)
            .put(bundle.clientAuthX25519Pub)
            .put(bundle.pairingNonce)
            .put(onionBytes)
            .array()

        val tag = checksum4(body)
        val full = body + tag
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(full)
        return URI_PREFIX + encoded
    }

    fun decode(raw: String): Result<PairBundle> = runCatching {
        val trimmed = raw.trim()
        require(trimmed.startsWith(URI_PREFIX)) { "Invalid pairing link prefix" }
        val payloadB64 = trimmed.removePrefix(URI_PREFIX)
        val bytes = Base64.getUrlDecoder().decode(payloadB64)
        require(bytes.size == TOTAL_LEN) { "Invalid pairing payload size: ${bytes.size}" }

        val body = bytes.copyOfRange(0, BODY_LEN)
        val tag = bytes.copyOfRange(BODY_LEN, TOTAL_LEN)
        require(MessageDigest.isEqual(checksum4(body), tag)) { "Pairing code checksum mismatch" }

        val buf = ByteBuffer.wrap(body)
        val version = buf.get().toInt() and 0xFF
        require(version in MIN_SUPPORTED_VERSION..CURRENT_VERSION) { "Unsupported pairing version: $version" }

        val idX = ByteArray(32).also { buf.get(it) }
        val idEd = ByteArray(32).also { buf.get(it) }
        val clientAuth = ByteArray(32).also { buf.get(it) }
        val nonce = ByteArray(16).also { buf.get(it) }
        require(!idX.all { it == 0.toByte() }) { "Invalid zero X25519 key" }
        require(!idEd.all { it == 0.toByte() }) { "Invalid zero Ed25519 key" }
        require(!clientAuth.all { it == 0.toByte() }) { "Invalid zero client-auth X25519 key" }
        val onionBytes = ByteArray(ONION_LEN).also { buf.get(it) }
        val onion = String(onionBytes, Charsets.US_ASCII).lowercase()
        require(CryptoEngine.isValidTorV3Address(onion)) { "Invalid Tor v3 address" }
        val derivedOnion = CryptoEngine.ed25519PublicToTorV3Address(idEd)
        require(derivedOnion.equals(onion, ignoreCase = true)) { "Ed25519 key does not match onion address" }

        PairBundle(
            version = version,
            identityX25519Pub = idX,
            identityEd25519Pub = idEd,
            clientAuthX25519Pub = clientAuth,
            onionAddress = onion,
            pairingNonce = nonce,
        )
    }

    private fun checksum4(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data).copyOfRange(0, 4)
}
