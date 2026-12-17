package dev.together.p2p.storage

import androidx.room.Entity
import androidx.room.Index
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
    val speedMps: Float = 0f,
    val bearingDeg: Float = 0f,
    val activityState: String = "STILL",
    val lastLocationUtcMs: Long = 0L,
    val moodEmoji: String? = null,
    val moodText: String? = null,
    val moodUpdatedAtUtcMs: Long = 0L,
    val moodExpiresAtUtcMs: Long = 0L,
    val currentPlaceId: String? = null,
    val currentPlaceName: String? = null,
    val currentPlaceEmoji: String? = null,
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

object HistoryOwner {
    const val SELF = "SELF"
    const val PARTNER = "PARTNER"
}

object HistorySyncState {
    const val LOCAL_ONLY = 0
    const val PENDING_SYNC = 1
    const val SYNCED = 2
    const val RECEIVED = 3
}

@Entity(
    tableName = "movement_points",
    indices = [
        Index(value = ["owner", "timestampUtcMs"]),
        Index(value = ["owner", "syncState", "timestampUtcMs"]),
        Index(value = ["owner", "timestampUtcMs", "sourceSeqId"], unique = true),
    ],
)
data class MovementPointEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val owner: String,
    val sourceSeqId: Long = 0,
    val lat: Double,
    val lng: Double,
    val accuracyMeters: Float,
    val speedMps: Float = 0f,
    val bearingDeg: Float = 0f,
    val activityState: String = "STILL",
    val timestampUtcMs: Long,
    val receivedAtUtcMs: Long,
    val isGapBreak: Boolean = false,
    val syncState: Int = HistorySyncState.PENDING_SYNC,
)

@Entity(tableName = "history_sync_state")
data class HistorySyncStateEntity(
    @PrimaryKey val id: Int = 1,
    val ackedByPartnerUpToTsMs: Long = 0L,
    val partnerLastSyncedTsMs: Long = 0L,
    val lastPrunedAtMs: Long = 0L,
)

@Entity(tableName = "shared_places")
data class SharedPlaceEntity(
    @PrimaryKey val placeId: String,
    val name: String,
    val emoji: String,
    val lat: Double,
    val lng: Double,
    val radiusMeters: Float,
    val updatedAtUtcMs: Long,
    val isDeleted: Boolean = false,
)
