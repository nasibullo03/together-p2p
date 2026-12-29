package dev.together.p2p.storage

import dev.together.p2p.location.GeoMath
import dev.together.p2p.protocol.ActivityState
import dev.together.p2p.protocol.HistoryBatchCodec
import dev.together.p2p.protocol.HistoryPointWire
import dev.together.p2p.protocol.PeerMessage
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Thins and persists movement points locally for offline history capture,
 * manages partner delta batch synchronization, and enforces configurable retention.
 */
class MovementHistoryRecorder(
    private val historyDao: MovementHistoryDao,
    private val syncDao: HistorySyncDao,
    private val checkpointDb: (() -> Unit)? = null,
    private val vacuumDb: (() -> Unit)? = null,
) {
    private val mutex = Mutex()
    private var lastSelfPoint: MovementPointEntity? = null
    private var lastPartnerPoint: MovementPointEntity? = null
    private var nextSelfGapBreak = false
    private var nextPartnerGapBreak = false

    suspend fun recordSelfPoint(
        lat: Double,
        lng: Double,
        accuracyMeters: Float,
        speedMps: Float,
        bearingDeg: Float,
        activityState: ActivityState,
        timestampUtcMs: Long,
        seqId: Long,
        isPaused: Boolean,
        enabled: Boolean = true,
        shareWithPartner: Boolean = true,
    ): Boolean = mutex.withLock {
        if (!enabled) return false
        if (isPaused) {
            nextSelfGapBreak = true
            return false
        }
        if (lat !in -90.0..90.0 || lng !in -180.0..180.0 || (lat == 0.0 && lng == 0.0)) return false
        if (accuracyMeters.isNaN() || accuracyMeters <= 0f || accuracyMeters > MAX_RECORD_ACCURACY_METERS) return false

        val prev = lastSelfPoint ?: historyDao.getLatestForOwner(HistoryOwner.SELF)?.also { lastSelfPoint = it }
        val decision = evaluateThinning(prev, lat, lng, bearingDeg, activityState, timestampUtcMs, nextSelfGapBreak)
        if (!decision.shouldRecord) return false

        val entity = MovementPointEntity(
            owner = HistoryOwner.SELF,
            sourceSeqId = seqId,
            lat = lat,
            lng = lng,
            accuracyMeters = accuracyMeters,
            speedMps = speedMps,
            bearingDeg = bearingDeg,
            activityState = activityState.name,
            timestampUtcMs = timestampUtcMs,
            receivedAtUtcMs = System.currentTimeMillis(),
            isGapBreak = decision.isGapBreak,
            syncState = if (shareWithPartner) HistorySyncState.PENDING_SYNC else HistorySyncState.LOCAL_ONLY,
        )
        val insertedId = historyDao.insertIgnore(entity)
        if (insertedId > 0L) {
            lastSelfPoint = entity.copy(id = insertedId)
            nextSelfGapBreak = false
            return true
        }
        return false
    }

    suspend fun recordPartnerLivePoint(
        packet: PeerMessage.LocationPacket,
        enabled: Boolean = true,
    ): Boolean = mutex.withLock {
        if (!enabled) return false
        if (packet.isPaused) {
            // Do not insert paused anchor coordinates into movement history, and break partner track upon resume
            nextPartnerGapBreak = true
            return false
        }
        if (packet.lat !in -90.0..90.0 || packet.lng !in -180.0..180.0 || (packet.lat == 0.0 && packet.lng == 0.0)) {
            return false
        }
        if (packet.accuracyMeters.isNaN() || packet.accuracyMeters <= 0f || packet.accuracyMeters > MAX_RECORD_ACCURACY_METERS) {
            return false
        }

        val prev = lastPartnerPoint ?: historyDao.getLatestForOwner(HistoryOwner.PARTNER)?.also { lastPartnerPoint = it }
        val decision = evaluateThinning(
            prev = prev,
            lat = packet.lat,
            lng = packet.lng,
            bearingDeg = packet.bearing,
            activityState = packet.activityState,
            timestampUtcMs = packet.timestampUtcMs,
            gapBreakHint = nextPartnerGapBreak,
        )
        if (!decision.shouldRecord) return false

        val entity = MovementPointEntity(
            owner = HistoryOwner.PARTNER,
            sourceSeqId = packet.seqId,
            lat = packet.lat,
            lng = packet.lng,
            accuracyMeters = packet.accuracyMeters,
            speedMps = packet.speedMps,
            bearingDeg = packet.bearing,
            activityState = packet.activityState.name,
            timestampUtcMs = packet.timestampUtcMs,
            receivedAtUtcMs = System.currentTimeMillis(),
            isGapBreak = decision.isGapBreak,
            syncState = HistorySyncState.RECEIVED,
        )
        val insertedId = historyDao.insertIgnore(entity)
        if (insertedId > 0L) {
            lastPartnerPoint = entity.copy(id = insertedId)
            nextPartnerGapBreak = false
            val syncState = syncDao.getState()
            val contiguousLive = prev != null &&
                (packet.timestampUtcMs - prev.timestampUtcMs) in 1L..CONTIGUOUS_LIVE_WINDOW_MS &&
                (syncState?.partnerLastSyncedTsMs ?: 0L) >= prev.timestampUtcMs - CONTIGUOUS_LIVE_WINDOW_MS
            if (contiguousLive) {
                updatePartnerSyncedWatermark(packet.timestampUtcMs)
            }
            return true
        }
        return false
    }

    suspend fun buildNextPendingBatch(
        maxPoints: Int = 120,
        minAfterTsMs: Long? = null,
        afterBatch: PeerMessage.HistoryBatchPacket? = null,
    ): PeerMessage.HistoryBatchPacket? = mutex.withLock {
        val state = syncDao.getState()
        val ackedTs = state?.ackedByPartnerUpToTsMs ?: 0L
        var afterTs = maxOf(ackedTs, minAfterTsMs ?: 0L)
        var afterSeqId = if (afterBatch == null && minAfterTsMs != null && minAfterTsMs >= ackedTs) {
            Long.MAX_VALUE
        } else {
            Long.MIN_VALUE
        }
        if (afterBatch != null) {
            val prevMax = HistoryBatchCodec.decodeBatch(afterBatch)
                .maxWithOrNull(compareBy<HistoryPointWire> { it.timestampUtcMs }.thenBy { it.seqId })
            if (prevMax != null) {
                if (prevMax.timestampUtcMs > afterTs) {
                    afterTs = prevMax.timestampUtcMs
                    afterSeqId = prevMax.seqId
                } else if (prevMax.timestampUtcMs == afterTs && prevMax.seqId > afterSeqId) {
                    afterSeqId = prevMax.seqId
                }
            }
        }
        val pending = historyDao.listPendingSyncFromCursor(
            owner = HistoryOwner.SELF,
            afterTsMs = afterTs,
            afterSeqId = afterSeqId,
            limit = maxPoints.coerceIn(1, 250),
        )
        if (pending.isEmpty()) return null
        val wire = pending.map { pt ->
            HistoryPointWire(
                lat = pt.lat,
                lng = pt.lng,
                timestampUtcMs = pt.timestampUtcMs,
                accuracyMeters = pt.accuracyMeters,
                speedMps = pt.speedMps,
                bearingDeg = pt.bearingDeg,
                activityState = parseActivityState(pt.activityState),
                isGapBreak = pt.isGapBreak,
                seqId = pt.sourceSeqId,
            )
        }
        val batchId = pending.last().timestampUtcMs
        return HistoryBatchCodec.encodeBatch(batchId = batchId, points = wire)
    }

    suspend fun hasPendingSync(): Boolean = mutex.withLock {
        val afterTs = syncDao.getState()?.ackedByPartnerUpToTsMs ?: 0L
        historyDao.listPendingSync(
            owner = HistoryOwner.SELF,
            afterTsMs = afterTs,
            limit = 1,
        ).isNotEmpty()
    }

    suspend fun onHistoryBatchAck(ack: PeerMessage.HistoryBatchAck) = mutex.withLock {
        val current = syncDao.getState() ?: HistorySyncStateEntity()
        val nextAcked = maxOf(current.ackedByPartnerUpToTsMs, ack.upToTimestampMs)
        syncDao.upsert(current.copy(ackedByPartnerUpToTsMs = nextAcked))
        historyDao.markSyncedUpTo(
            owner = HistoryOwner.SELF,
            upToTsMs = nextAcked,
            syncedState = HistorySyncState.SYNCED,
        )
    }

    suspend fun onPartnerHistoryBatch(batch: PeerMessage.HistoryBatchPacket): PeerMessage.HistoryBatchAck = mutex.withLock {
        val decoded = HistoryBatchCodec.decodeBatch(batch).filter { pt ->
            pt.lat.isFinite() &&
                pt.lng.isFinite() &&
                pt.lat in -90.0..90.0 &&
                pt.lng in -180.0..180.0 &&
                !(pt.lat == 0.0 && pt.lng == 0.0) &&
                pt.accuracyMeters.isFinite() &&
                pt.accuracyMeters in 0f..100_000f
        }
        if (decoded.isEmpty()) {
            return PeerMessage.HistoryBatchAck(batchId = batch.batchId, upToTimestampMs = batch.baseTsMs)
        }
        val now = System.currentTimeMillis()
        val entities = decoded.map { pt ->
            MovementPointEntity(
                owner = HistoryOwner.PARTNER,
                sourceSeqId = pt.seqId,
                lat = pt.lat,
                lng = pt.lng,
                accuracyMeters = pt.accuracyMeters,
                speedMps = pt.speedMps,
                bearingDeg = pt.bearingDeg,
                activityState = pt.activityState.name,
                timestampUtcMs = pt.timestampUtcMs,
                receivedAtUtcMs = now,
                isGapBreak = pt.isGapBreak,
                syncState = HistorySyncState.RECEIVED,
            )
        }
        historyDao.insertAllIgnore(entities)
        val latest = historyDao.getLatestForOwner(HistoryOwner.PARTNER)
        if (latest != null) {
            lastPartnerPoint = latest
        }
        val maxTs = decoded.maxOf { it.timestampUtcMs }
        val successor = historyDao.getSuccessor(HistoryOwner.PARTNER, maxTs)
        if (successor != null && successor.isGapBreak && (successor.timestampUtcMs - maxTs) in 1 until GAP_BREAK_MS) {
            historyDao.clearGapBreak(successor.id)
            if (lastPartnerPoint?.id == successor.id) {
                lastPartnerPoint = successor.copy(isGapBreak = false)
            }
        }
        updatePartnerSyncedWatermark(maxTs)
        return PeerMessage.HistoryBatchAck(batchId = batch.batchId, upToTimestampMs = maxTs)
    }

    suspend fun onPartnerCursor(cursor: PeerMessage.HistorySyncCursor) = mutex.withLock {
        val current = syncDao.getState() ?: HistorySyncStateEntity()
        if (cursor.afterTimestampUtcMs > current.ackedByPartnerUpToTsMs) {
            val nextAck = cursor.afterTimestampUtcMs
            syncDao.upsert(current.copy(ackedByPartnerUpToTsMs = nextAck))
            historyDao.markSyncedUpTo(HistoryOwner.SELF, nextAck, HistorySyncState.SYNCED)
        }
    }

    suspend fun buildCursorForPartner(windowHours: Int): PeerMessage.HistorySyncCursor = mutex.withLock {
        val current = syncDao.getState()
        val floorTs = System.currentTimeMillis() - windowHours.coerceIn(1, 24 * 30) * 3_600_000L
        val afterTs = maxOf(floorTs, current?.partnerLastSyncedTsMs ?: 0L)
        return PeerMessage.HistorySyncCursor(afterTimestampUtcMs = afterTs, windowHours = windowHours)
    }

    suspend fun pruneExpired(retentionHours: Int, nowUtcMs: Long = System.currentTimeMillis()) = mutex.withLock {
        val cutoff = nowUtcMs - retentionHours.coerceIn(1, 24 * 30) * 3_600_000L
        val deletedRows = historyDao.deleteOlderThan(cutoff)
        val current = syncDao.getState() ?: HistorySyncStateEntity()
        syncDao.upsert(current.copy(lastPrunedAtMs = nowUtcMs))
        lastSelfPoint = historyDao.getLatestForOwner(HistoryOwner.SELF)
        lastPartnerPoint = historyDao.getLatestForOwner(HistoryOwner.PARTNER)
        if (deletedRows > 0) {
            checkpointDb?.invoke()
            if (deletedRows >= 100) {
                vacuumDb?.invoke()
            }
        }
    }

    suspend fun wipeAllHistory() = mutex.withLock {
        historyDao.clearAll()
        syncDao.clear()
        lastSelfPoint = null
        lastPartnerPoint = null
        nextSelfGapBreak = false
        nextPartnerGapBreak = false
        checkpointDb?.invoke()
        vacuumDb?.invoke()
    }

    private suspend fun updatePartnerSyncedWatermark(tsMs: Long) {
        val current = syncDao.getState() ?: HistorySyncStateEntity()
        if (tsMs > current.partnerLastSyncedTsMs) {
            syncDao.upsert(current.copy(partnerLastSyncedTsMs = tsMs))
        }
    }

    private fun evaluateThinning(
        prev: MovementPointEntity?,
        lat: Double,
        lng: Double,
        bearingDeg: Float,
        activityState: ActivityState,
        timestampUtcMs: Long,
        gapBreakHint: Boolean,
    ): ThinDecision {
        if (prev == null) return ThinDecision(shouldRecord = true, isGapBreak = gapBreakHint)
        val dtMs = timestampUtcMs - prev.timestampUtcMs
        if (dtMs <= 0L) return ThinDecision(shouldRecord = false, isGapBreak = false)

        val distMeters = GeoMath.distanceMeters(prev.lat, prev.lng, lat, lng)
        val gapBreak = gapBreakHint || dtMs >= GAP_BREAK_MS
        if (gapBreak && distMeters >= 15.0) {
            return ThinDecision(shouldRecord = true, isGapBreak = true)
        }

        val dBearing = GeoMath.angularDiffDegrees(prev.bearingDeg, bearingDeg)
        val shouldRecord = when (activityState) {
            ActivityState.STILL -> distMeters >= 25.0 || (dtMs >= GAP_BREAK_MS && distMeters >= 10.0)
            ActivityState.WALKING -> distMeters >= 25.0 ||
                (dBearing >= 25f && distMeters >= 12.0) ||
                (dtMs >= 120_000L && distMeters >= 12.0)
            ActivityState.MOVING -> distMeters >= 50.0 ||
                (dBearing >= 25f && distMeters >= 20.0) ||
                (dtMs >= 120_000L && distMeters >= 20.0)
        }
        return ThinDecision(shouldRecord = shouldRecord, isGapBreak = gapBreak)
    }

    private fun parseActivityState(name: String): ActivityState =
        ActivityState.entries.firstOrNull { it.name == name } ?: ActivityState.STILL

    private data class ThinDecision(val shouldRecord: Boolean, val isGapBreak: Boolean)

    companion object {
        private const val MAX_RECORD_ACCURACY_METERS = 120f
        private const val GAP_BREAK_MS = 15 * 60_000L
        private const val CONTIGUOUS_LIVE_WINDOW_MS = 120_000L
    }
}
