package dev.together.p2p.storage

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface PartnerDao {
    @Query("SELECT * FROM partner_state WHERE id = 1")
    fun observePartnerState(): Flow<PartnerStateEntity?>

    @Query("SELECT * FROM partner_state WHERE id = 1")
    suspend fun getPartnerState(): PartnerStateEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(state: PartnerStateEntity)

    @Transaction
    suspend fun updateSafely(transform: (PartnerStateEntity?) -> PartnerStateEntity?) {
        val updated = transform(getPartnerState())
        if (updated != null) {
            upsert(updated)
        }
    }

    @Query("DELETE FROM partner_state")
    suspend fun clear()
}

@Dao
interface OutboxDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(item: OutboxEntity)

    @Query("DELETE FROM outbox_queue WHERE kind = :kind")
    suspend fun deleteByKind(kind: String)

    @Transaction
    suspend fun replaceByKind(kind: String, items: List<OutboxEntity>) {
        deleteByKind(kind)
        items.forEach { insert(it) }
    }

    @Query("SELECT * FROM outbox_queue WHERE expiresAtMs > :nowUtcMs ORDER BY createdAtMs ASC, seqId ASC")
    suspend fun listActive(nowUtcMs: Long): List<OutboxEntity>

    @Query("DELETE FROM outbox_queue WHERE seqId = :seqId")
    suspend fun deleteBySeqId(seqId: Long)

    @Query("DELETE FROM outbox_queue WHERE expiresAtMs <= :nowUtcMs")
    suspend fun deleteExpired(nowUtcMs: Long)

    @Query("DELETE FROM outbox_queue")
    suspend fun clear()
}

@Dao
interface MovementHistoryDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(point: MovementPointEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAllIgnore(points: List<MovementPointEntity>)

    @Query("SELECT * FROM movement_points WHERE owner = :owner ORDER BY timestampUtcMs DESC, id DESC LIMIT 1")
    suspend fun getLatestForOwner(owner: String): MovementPointEntity?

    @Query("SELECT * FROM movement_points WHERE timestampUtcMs BETWEEN :fromTsMs AND :toTsMs ORDER BY timestampUtcMs ASC, id ASC")
    fun observeRange(fromTsMs: Long, toTsMs: Long): Flow<List<MovementPointEntity>>

    @Query("SELECT * FROM movement_points WHERE owner = :owner AND timestampUtcMs BETWEEN :fromTsMs AND :toTsMs ORDER BY timestampUtcMs ASC, id ASC")
    fun observeRangeForOwner(owner: String, fromTsMs: Long, toTsMs: Long): Flow<List<MovementPointEntity>>

    @Query("SELECT * FROM movement_points WHERE owner = :owner AND syncState = :pendingState AND timestampUtcMs > :afterTsMs ORDER BY timestampUtcMs ASC, id ASC LIMIT :limit")
    suspend fun listPendingSync(
        owner: String = HistoryOwner.SELF,
        afterTsMs: Long = 0L,
        limit: Int = 120,
        pendingState: Int = HistorySyncState.PENDING_SYNC,
    ): List<MovementPointEntity>

    @Query(
        """
        SELECT * FROM movement_points
        WHERE owner = :owner
          AND syncState = :pendingState
          AND (
            timestampUtcMs > :afterTsMs
            OR (timestampUtcMs = :afterTsMs AND sourceSeqId > :afterSeqId)
          )
        ORDER BY timestampUtcMs ASC, sourceSeqId ASC, id ASC
        LIMIT :limit
        """
    )
    suspend fun listPendingSyncFromCursor(
        owner: String = HistoryOwner.SELF,
        afterTsMs: Long = 0L,
        afterSeqId: Long = Long.MIN_VALUE,
        limit: Int = 120,
        pendingState: Int = HistorySyncState.PENDING_SYNC,
    ): List<MovementPointEntity>

    @Query("SELECT * FROM movement_points WHERE owner = :owner AND timestampUtcMs > :afterTsMs ORDER BY timestampUtcMs ASC, id ASC LIMIT 1")
    suspend fun getSuccessor(owner: String, afterTsMs: Long): MovementPointEntity?

    @Query("UPDATE movement_points SET isGapBreak = 0 WHERE id = :id")
    suspend fun clearGapBreak(id: Long)

    @Query("UPDATE movement_points SET syncState = :syncedState WHERE owner = :owner AND timestampUtcMs <= :upToTsMs AND syncState = :pendingState")
    suspend fun markSyncedUpTo(
        owner: String = HistoryOwner.SELF,
        upToTsMs: Long,
        syncedState: Int = HistorySyncState.SYNCED,
        pendingState: Int = HistorySyncState.PENDING_SYNC,
    )

    @Query("DELETE FROM movement_points WHERE timestampUtcMs < :cutoffTsMs")
    suspend fun deleteOlderThan(cutoffTsMs: Long): Int

    @Query("DELETE FROM movement_points")
    suspend fun clearAll()
}

@Dao
interface HistorySyncDao {
    @Query("SELECT * FROM history_sync_state WHERE id = 1")
    suspend fun getState(): HistorySyncStateEntity?

    @Query("SELECT * FROM history_sync_state WHERE id = 1")
    fun observeState(): Flow<HistorySyncStateEntity?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(state: HistorySyncStateEntity)

    @Query("DELETE FROM history_sync_state")
    suspend fun clear()
}

@Dao
interface SharedPlaceDao {
    @Query("SELECT * FROM shared_places WHERE isDeleted = 0 ORDER BY updatedAtUtcMs ASC")
    fun observeActive(): Flow<List<SharedPlaceEntity>>

    @Query("SELECT * FROM shared_places WHERE isDeleted = 0 ORDER BY updatedAtUtcMs ASC")
    suspend fun listActiveOnce(): List<SharedPlaceEntity>

    @Query("SELECT * FROM shared_places ORDER BY updatedAtUtcMs ASC")
    suspend fun listAllOnce(): List<SharedPlaceEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(places: List<SharedPlaceEntity>)

    @Query("UPDATE shared_places SET isDeleted = 1, updatedAtUtcMs = :deletedAtUtcMs WHERE placeId = :placeId")
    suspend fun softDelete(placeId: String, deletedAtUtcMs: Long)

    @Query("SELECT COALESCE(MAX(updatedAtUtcMs), 0) FROM shared_places")
    suspend fun maxUpdatedAt(): Long

    @Query("DELETE FROM shared_places WHERE isDeleted = 1 AND updatedAtUtcMs < :olderThanUtcMs")
    suspend fun pruneOldTombstones(olderThanUtcMs: Long): Int

    @Query("DELETE FROM shared_places")
    suspend fun clear()
}
