package dev.together.p2p.crypto

import java.nio.ByteBuffer

object SasVerifier {

    private val EMOJIS = listOf(
        "🦊", "🐼", "🦁", "🦉", "🐢", "🐬", "🦋", "🐝",
        "🌙", "☀️", "⭐", "🌈", "🔥", "❄️", "🍀", "🌸",
        "🍎", "🍓", "🍋", "🥑", "☕", "🧭", "🔑", "🛡️",
        "🎈", "🎁", "🎸", "🚀", "🏔️", "🌊", "🏡", "💎",
    )

    fun computeSasDigits(pairRootSecret: ByteArray): String {
        val bytes = CryptoEngine.hkdfSha256(
            ikm = pairRootSecret,
            salt = "together-sas-v1".toByteArray(Charsets.US_ASCII),
            info = "sas-verify-digits".toByteArray(Charsets.US_ASCII),
            length = 4,
        )
        val raw = ByteBuffer.wrap(bytes).int and 0x7FFF_FFFF
        return (raw % 1_000_000).toString().padStart(6, '0')
    }

    fun computeSasEmojis(pairRootSecret: ByteArray): List<String> {
        val bytes = CryptoEngine.hkdfSha256(
            ikm = pairRootSecret,
            salt = "together-sas-v1".toByteArray(Charsets.US_ASCII),
            info = "sas-verify-emojis".toByteArray(Charsets.US_ASCII),
            length = 4,
        )
        return bytes.map { b -> EMOJIS[(b.toInt() and 0xFF) % EMOJIS.size] }
    }
}
