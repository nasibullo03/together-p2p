package dev.together.p2p.storage

import dev.together.p2p.protocol.PeerMessage

data class QueuedMessage(
    val seqId: Long,
    val message: PeerMessage,
)

class OutboxRepository(
    private val outboxDao: OutboxDao,
) {
    suspend fun enqueueLatestLocation(
        packet: PeerMessage.LocationPacket,
        createdAtMs: Long = System.currentTimeMillis(),
        ttlMs: Long = DEFAULT_LOCATION_TTL_MS,
    ) {
        outboxDao.deleteByKind(KIND_LOCATION)
        outboxDao.insert(
            OutboxEntity(
                seqId = packet.seqId,
                kind = KIND_LOCATION,
                payloadBytes = PeerMessage.encode(packet),
                createdAtMs = createdAtMs,
                expiresAtMs = createdAtMs + ttlMs,
            )
        )
    }

    suspend fun enqueuePulse(
        packet: PeerMessage.PulsePacket,
        createdAtMs: Long = System.currentTimeMillis(),
        ttlMs: Long = DEFAULT_PULSE_TTL_MS,
    ) {
        outboxDao.insert(
            OutboxEntity(
                seqId = packet.seqId,
                kind = KIND_PULSE,
                payloadBytes = PeerMessage.encode(packet),
                createdAtMs = createdAtMs,
                expiresAtMs = createdAtMs + ttlMs,
            )
        )
    }

    suspend fun enqueueProfile(
        packet: PeerMessage.ProfilePacket,
        createdAtMs: Long = System.currentTimeMillis(),
        ttlMs: Long = DEFAULT_PROFILE_TTL_MS,
    ) {
        outboxDao.insert(
            OutboxEntity(
                seqId = packet.seqId,
                kind = KIND_PROFILE,
                payloadBytes = PeerMessage.encode(packet),
                createdAtMs = createdAtMs,
                expiresAtMs = createdAtMs + ttlMs,
            )
        )
    }

    suspend fun replaceProfileBatch(
        packets: List<PeerMessage.ProfilePacket>,
        createdAtMs: Long = System.currentTimeMillis(),
        ttlMs: Long = DEFAULT_PROFILE_TTL_MS,
    ) {
        outboxDao.deleteByKind(KIND_PROFILE)
        packets.forEach { packet ->
            outboxDao.insert(
                OutboxEntity(
                    seqId = packet.seqId,
                    kind = KIND_PROFILE,
                    payloadBytes = PeerMessage.encode(packet),
                    createdAtMs = createdAtMs,
                    expiresAtMs = createdAtMs + ttlMs,
                )
            )
        }
    }

    suspend fun pendingMessages(nowUtcMs: Long = System.currentTimeMillis()): List<QueuedMessage> =
        outboxDao.listActive(nowUtcMs).map {
            QueuedMessage(seqId = it.seqId, message = PeerMessage.decode(it.payloadBytes))
        }

    suspend fun markAcked(seqId: Long) {
        outboxDao.deleteBySeqId(seqId)
    }

    suspend fun purgeExpired(nowUtcMs: Long = System.currentTimeMillis()) {
        outboxDao.deleteExpired(nowUtcMs)
    }

    private companion object {
        const val KIND_LOCATION = "LOCATION"
        const val KIND_PULSE = "PULSE"
        const val KIND_PROFILE = "PROFILE"
        const val DEFAULT_LOCATION_TTL_MS = 12L * 3600L * 1000L
        const val DEFAULT_PULSE_TTL_MS = 6L * 3600L * 1000L
        const val DEFAULT_PROFILE_TTL_MS = 24L * 3600L * 1000L
    }
}
