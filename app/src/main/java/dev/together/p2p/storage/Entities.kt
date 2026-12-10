package dev.together.p2p.storage

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "partner_state")
data class PartnerStateEntity(
    @PrimaryKey val id: Int = 1,
    val displayName: String,
    val lat: Double?,
    val lng: Double?,
    val accuracyMeters: Float?,
    val batteryPct: Int?,
    val isCharging: Boolean,
    val isPaused: Boolean,
    val lastSeenUtcMs: Long,
    val avatarSha256: String?,
    val avatarPath: String?,
)

@Entity(tableName = "outbox_queue")
data class OutboxEntity(
    @PrimaryKey val seqId: Long,
    val kind: String,
    val payloadBytes: ByteArray,
    val createdAtMs: Long,
    val expiresAtMs: Long,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is OutboxEntity) return false
        return seqId == other.seqId &&
            kind == other.kind &&
            payloadBytes.contentEquals(other.payloadBytes) &&
            createdAtMs == other.createdAtMs &&
            expiresAtMs == other.expiresAtMs
    }

    override fun hashCode(): Int {
        var result = seqId.hashCode()
        result = 31 * result + kind.hashCode()
        result = 31 * result + payloadBytes.contentHashCode()
        result = 31 * result + createdAtMs.hashCode()
        result = 31 * result + expiresAtMs.hashCode()
        return result
    }
}
