package dev.together.p2p.crypto

data class IdentityKeys(
    val ed25519PrivateSeed: ByteArray,
    val ed25519Public: ByteArray,
    val x25519Private: ByteArray,
    val x25519Public: ByteArray,
) {
    fun zeroize() {
        ed25519PrivateSeed.fill(0)
        x25519Private.fill(0)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is IdentityKeys) return false
        return ed25519PrivateSeed.contentEquals(other.ed25519PrivateSeed) &&
            ed25519Public.contentEquals(other.ed25519Public) &&
            x25519Private.contentEquals(other.x25519Private) &&
            x25519Public.contentEquals(other.x25519Public)
    }

    override fun hashCode(): Int {
        var result = ed25519PrivateSeed.contentHashCode()
        result = 31 * result + ed25519Public.contentHashCode()
        result = 31 * result + x25519Private.contentHashCode()
        result = 31 * result + x25519Public.contentHashCode()
        return result
    }
}

data class ClientAuthKeyPair(
    val privateKey: ByteArray,
    val publicKey: ByteArray,
) {
    fun zeroize() {
        privateKey.fill(0)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ClientAuthKeyPair) return false
        return privateKey.contentEquals(other.privateKey) &&
            publicKey.contentEquals(other.publicKey)
    }

    override fun hashCode(): Int = 31 * privateKey.contentHashCode() + publicKey.contentHashCode()
}

data class PairBundle(
    val version: Int,
    val identityX25519Pub: ByteArray,
    val identityEd25519Pub: ByteArray,
    val clientAuthX25519Pub: ByteArray,
    val onionAddress: String,
    val pairingNonce: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PairBundle) return false
        return version == other.version &&
            identityX25519Pub.contentEquals(other.identityX25519Pub) &&
            identityEd25519Pub.contentEquals(other.identityEd25519Pub) &&
            clientAuthX25519Pub.contentEquals(other.clientAuthX25519Pub) &&
            onionAddress == other.onionAddress &&
            pairingNonce.contentEquals(other.pairingNonce)
    }

    override fun hashCode(): Int {
        var result = version
        result = 31 * result + identityX25519Pub.contentHashCode()
        result = 31 * result + identityEd25519Pub.contentHashCode()
        result = 31 * result + clientAuthX25519Pub.contentHashCode()
        result = 31 * result + onionAddress.hashCode()
        result = 31 * result + pairingNonce.contentHashCode()
        return result
    }
}

data class EphemeralSessionKey(
    val x25519Private: ByteArray,
    val x25519Public: ByteArray,
    val sessionNonce: ByteArray,
    val createdAtUtcMs: Long,
) {
    fun zeroize() {
        x25519Private.fill(0)
        sessionNonce.fill(0)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EphemeralSessionKey) return false
        return createdAtUtcMs == other.createdAtUtcMs &&
            x25519Private.contentEquals(other.x25519Private) &&
            x25519Public.contentEquals(other.x25519Public) &&
            sessionNonce.contentEquals(other.sessionNonce)
    }

    override fun hashCode(): Int {
        var result = x25519Private.contentHashCode()
        result = 31 * result + x25519Public.contentHashCode()
        result = 31 * result + sessionNonce.contentHashCode()
        result = 31 * result + createdAtUtcMs.hashCode()
        return result
    }
}
