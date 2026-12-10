package dev.together.p2p.protocol

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray

@Serializable
enum class ActivityState {
    STILL,
    WALKING,
    MOVING,
}

@Serializable
enum class PulseType {
    WAVE,
    WHERE_ARE_YOU,
    MISS_YOU,
    PING_NOW,
}

@Serializable
sealed interface PeerMessage {

    @Serializable
    data class HandshakeAuth(
        val identityPubHex: String,
        val pairingNonceHex: String,
        val epochIndex: Long,
    ) : PeerMessage

    @Serializable
    data class LocationPacket(
        val seqId: Long,
        val lat: Double,
        val lng: Double,
        val accuracyMeters: Float,
        val speedMps: Float,
        val bearing: Float,
        val batteryPct: Int?,
        val isCharging: Boolean,
        val activityState: ActivityState,
        val timestampUtcMs: Long,
        val isPaused: Boolean,
    ) : PeerMessage

    @Serializable
    data class ProfilePacket(
        val seqId: Long,
        val displayName: String,
        val avatarSha256: String?,
        val chunkIndex: Int,
        val totalChunks: Int,
        val avatarChunk: ByteArray,
    ) : PeerMessage {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ProfilePacket) return false
            return seqId == other.seqId &&
                displayName == other.displayName &&
                avatarSha256 == other.avatarSha256 &&
                chunkIndex == other.chunkIndex &&
                totalChunks == other.totalChunks &&
                avatarChunk.contentEquals(other.avatarChunk)
        }

        override fun hashCode(): Int {
            var result = seqId.hashCode()
            result = 31 * result + displayName.hashCode()
            result = 31 * result + (avatarSha256?.hashCode() ?: 0)
            result = 31 * result + chunkIndex
            result = 31 * result + totalChunks
            result = 31 * result + avatarChunk.contentHashCode()
            return result
        }
    }

    @Serializable
    data class PulsePacket(
        val seqId: Long,
        val pulseType: PulseType,
        val timestampUtcMs: Long,
    ) : PeerMessage

    @Serializable
    data class AckPacket(
        val ackSeqId: Long,
    ) : PeerMessage

    companion object {
        @OptIn(ExperimentalSerializationApi::class)
        private val cbor = Cbor { ignoreUnknownKeys = true }

        @OptIn(ExperimentalSerializationApi::class)
        fun encode(message: PeerMessage): ByteArray = cbor.encodeToByteArray(message)

        @OptIn(ExperimentalSerializationApi::class)
        fun decode(bytes: ByteArray): PeerMessage = cbor.decodeFromByteArray(bytes)
    }
}
