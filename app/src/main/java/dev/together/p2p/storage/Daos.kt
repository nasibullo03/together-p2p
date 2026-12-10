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
