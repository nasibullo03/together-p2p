package dev.together.p2p.storage

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface PartnerDao {
    @Query("SELECT * FROM partner_state WHERE id = 1")
    fun observePartnerState(): Flow<PartnerStateEntity?>

    @Query("SELECT * FROM partner_state WHERE id = 1")
    suspend fun getPartnerState(): PartnerStateEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(state: PartnerStateEntity)

    @Query("DELETE FROM partner_state")
    suspend fun clear()
}

@Dao
interface OutboxDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(item: OutboxEntity)

    @Query("DELETE FROM outbox_queue WHERE kind = :kind")
    suspend fun deleteByKind(kind: String)

    @Query("SELECT * FROM outbox_queue WHERE expiresAtMs > :nowUtcMs ORDER BY createdAtMs ASC")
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

    @Query("UPDATE movement_points SET syncState = :syncedState WHERE owner = :owner AND timestampUtcMs <= :upToTsMs AND syncState = :pendingState")
    suspend fun markSyncedUpTo(
        owner: String = HistoryOwner.SELF,
        upToTsMs: Long,
        syncedState: Int = HistorySyncState.SYNCED,
        pendingState: Int = HistorySyncState.PENDING_SYNC,
    )

    @Query("DELETE FROM movement_points WHERE timestampUtcMs < :cutoffTsMs")
    suspend fun deleteOlderThan(cutoffTsMs: Long)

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
