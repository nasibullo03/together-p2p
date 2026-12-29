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
    HUG,
    THINKING_OF_YOU,
    GOOD_NIGHT,
    ;

    val isV3Only: Boolean
        get() = this == HUG || this == THINKING_OF_YOU || this == GOOD_NIGHT

    fun toLegacyCompat(): PulseType = when (this) {
        HUG, THINKING_OF_YOU -> MISS_YOU
        GOOD_NIGHT -> WAVE
        else -> this
    }
}

@Serializable
data class SharedPlacePayload(
    val placeId: String,
    val name: String,
    val emoji: String,
    val lat: Double,
    val lng: Double,
    val radiusMeters: Float,
    val updatedAtUtcMs: Long,
    val isDeleted: Boolean = false,
)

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
        val protocolCaps: Int = 0,
    ) : PeerMessage

    @Serializable
    data class ProfilePacket(
        val seqId: Long,
        val displayName: String,
        val avatarSha256: String?,
        val chunkIndex: Int,
        val totalChunks: Int,
        val avatarChunk: ByteArray,
        val protocolCaps: Int = 0,
    ) : PeerMessage {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ProfilePacket) return false
            return seqId == other.seqId &&
                displayName == other.displayName &&
                avatarSha256 == other.avatarSha256 &&
                chunkIndex == other.chunkIndex &&
                totalChunks == other.totalChunks &&
                avatarChunk.contentEquals(other.avatarChunk) &&
                protocolCaps == other.protocolCaps
        }

        override fun hashCode(): Int {
            var result = seqId.hashCode()
            result = 31 * result + displayName.hashCode()
            result = 31 * result + (avatarSha256?.hashCode() ?: 0)
            result = 31 * result + chunkIndex
            result = 31 * result + totalChunks
            result = 31 * result + avatarChunk.contentHashCode()
            result = 31 * result + protocolCaps
            return result
        }
    }

    @Serializable
    data class PulsePacket(
        val seqId: Long,
        val pulseType: PulseType,
        val timestampUtcMs: Long,
        val protocolCaps: Int = 0,
    ) : PeerMessage

    @Serializable
    data class AckPacket(
        val ackSeqId: Long,
    ) : PeerMessage

    @Serializable
    data class HeartbeatPacket(
        val seqId: Long,
        val timestampUtcMs: Long,
    ) : PeerMessage

    @Serializable
    data class PresenceProbePacket(
        val probeId: Long,
        val timestampUtcMs: Long,
    ) : PeerMessage

    @Serializable
    data class PresencePongPacket(
        val probeId: Long,
        val clientTimestampMs: Long,
        val responderTimestampMs: Long,
        val displayName: String,
        val avatarSha256: String?,
        val batteryPct: Int?,
        val isCharging: Boolean,
        val activityState: ActivityState,
        val isPaused: Boolean,
    ) : PeerMessage

    @Serializable
    data class ProfileRequestPacket(
        val requestedSha256: String? = null,
    ) : PeerMessage

    @Serializable
    data class HistorySyncCursor(
        val afterTimestampUtcMs: Long,
        val windowHours: Int,
    ) : PeerMessage

    @Serializable
    data class HistoryBatchPacket(
        val batchId: Long,
        val baseLatE6: Int,
        val baseLngE6: Int,
        val baseTsMs: Long,
        val count: Int,
        val packedDeltas: ByteArray,
    ) : PeerMessage {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is HistoryBatchPacket) return false
            return batchId == other.batchId &&
                baseLatE6 == other.baseLatE6 &&
                baseLngE6 == other.baseLngE6 &&
                baseTsMs == other.baseTsMs &&
                count == other.count &&
                packedDeltas.contentEquals(other.packedDeltas)
        }

        override fun hashCode(): Int {
            var result = batchId.hashCode()
            result = 31 * result + baseLatE6
            result = 31 * result + baseLngE6
            result = 31 * result + baseTsMs.hashCode()
            result = 31 * result + count
            result = 31 * result + packedDeltas.contentHashCode()
            return result
        }
    }

    @Serializable
    data class HistoryBatchAck(
        val batchId: Long,
        val upToTimestampMs: Long,
    ) : PeerMessage

    @Serializable
    data class MoodNotePacket(
        val seqId: Long,
        val emoji: String,
        val text: String,
        val updatedAtUtcMs: Long,
        val expiresAtUtcMs: Long,
        val protocolCaps: Int = CURRENT_PROTOCOL_CAPS,
    ) : PeerMessage

    @Serializable
    data class SharedPlaceSyncPacket(
        val seqId: Long,
        val places: List<SharedPlacePayload>,
        val syncTimestampUtcMs: Long,
        val protocolCaps: Int = CAP_V2_FEATURES or CAP_V3_ROMANTIC or CAP_V4_NOISE_REKEY,
    ) : PeerMessage

    @Serializable
    data class SessionRekeyPacket(
        val rekeyEpoch: Long,
    ) : PeerMessage

    companion object {
        const val CAP_V2_FEATURES = 1 shl 0
        const val CAP_V3_ROMANTIC = 1 shl 1
        const val CAP_V4_NOISE_REKEY = 1 shl 2
        const val CURRENT_PROTOCOL_CAPS = CAP_V2_FEATURES or CAP_V3_ROMANTIC or CAP_V4_NOISE_REKEY

        @OptIn(ExperimentalSerializationApi::class)
        private val cbor = Cbor { ignoreUnknownKeys = true }

        @OptIn(ExperimentalSerializationApi::class)
        fun encode(message: PeerMessage): ByteArray = cbor.encodeToByteArray(message)

        @OptIn(ExperimentalSerializationApi::class)
        fun decode(bytes: ByteArray): PeerMessage = cbor.decodeFromByteArray(bytes)
    }
}
