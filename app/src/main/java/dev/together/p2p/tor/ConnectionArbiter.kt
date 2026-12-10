package dev.together.p2p.tor

import dev.together.p2p.crypto.CryptoEngine
import dev.together.p2p.protocol.PeerMessage
import dev.together.p2p.storage.OutboxRepository

enum class ArbitrationAction {
    KEEP_INBOUND,
    KEEP_OUTBOUND,
    KEEP_OUTBOUND_CLOSE_INBOUND,
    KEEP_INBOUND_CLOSE_OUTBOUND,
    NONE,
}

object ConnectionArbiter {
    fun shouldInitiatePrimary(
        selfIdentityX25519Pub: ByteArray,
        partnerIdentityX25519Pub: ByteArray,
    ): Boolean = CryptoEngine.compareBytes(selfIdentityX25519Pub, partnerIdentityX25519Pub) < 0

    fun resolveSimultaneousOpen(
        hasInbound: Boolean,
        hasOutbound: Boolean,
        selfIsPrimaryInitiator: Boolean,
    ): ArbitrationAction = when {
        hasInbound && hasOutbound -> {
            if (selfIsPrimaryInitiator) ArbitrationAction.KEEP_OUTBOUND_CLOSE_INBOUND
            else ArbitrationAction.KEEP_INBOUND_CLOSE_OUTBOUND
        }
        hasOutbound -> ArbitrationAction.KEEP_OUTBOUND
        hasInbound -> ArbitrationAction.KEEP_INBOUND
        else -> ArbitrationAction.NONE
    }
}

object OutboxFlusher {
    suspend fun flushPending(
        outbox: OutboxRepository,
        nowUtcMs: Long = System.currentTimeMillis(),
        sendFrame: suspend (PeerMessage) -> Boolean,
    ): Int {
        outbox.purgeExpired(nowUtcMs)
        val items = outbox.pendingMessages(nowUtcMs)
        var sent = 0
        for (item in items) {
            if (sendFrame(item.message)) {
                sent++
            } else {
                break
            }
        }
        return sent
    }
}
