package dev.together.p2p.protocol

import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

data class HistoryPointWire(
    val lat: Double,
    val lng: Double,
    val timestampUtcMs: Long,
    val accuracyMeters: Float,
    val speedMps: Float,
    val bearingDeg: Float,
    val activityState: ActivityState,
    val isGapBreak: Boolean,
    val seqId: Long,
)

/**
 * Encodes movement history points using delta + zigzag + unsigned LEB128 varints
 * anchored on `HistoryBatchPacket(baseLatE6, baseLngE6, baseTsMs)` for compact P2P sync.
 */
object HistoryBatchCodec {
    fun encodeBatch(batchId: Long, points: List<HistoryPointWire>): PeerMessage.HistoryBatchPacket {
        if (points.isEmpty()) {
            return PeerMessage.HistoryBatchPacket(
                batchId = batchId,
                baseLatE6 = 0,
                baseLngE6 = 0,
                baseTsMs = 0L,
                count = 0,
                packedDeltas = ByteArray(0),
            )
        }
        val first = points.first()
        val baseLatE6 = (first.lat * 1_000_000.0).roundToInt()
        val baseLngE6 = (first.lng * 1_000_000.0).roundToInt()
        val baseTsMs = first.timestampUtcMs

        val out = ByteArrayOutputStream(points.size * 10 + 12)
        var prevLatE6 = baseLatE6
        var prevLngE6 = baseLngE6
        var prevTsMs = baseTsMs
        var prevSeqId = 0L

        for (pt in points) {
            val latE6 = (pt.lat * 1_000_000.0).roundToInt()
            val lngE6 = (pt.lng * 1_000_000.0).roundToInt()
            writeZigZagVarLong(out, (latE6 - prevLatE6).toLong())
            writeZigZagVarLong(out, (lngE6 - prevLngE6).toLong())
            writeZigZagVarLong(out, pt.timestampUtcMs - prevTsMs)
            writeZigZagVarLong(out, pt.seqId - prevSeqId)

            val accByte = pt.accuracyMeters.roundToInt().coerceIn(0, 1020) / 4
            val speedDm = (pt.speedMps * 10f).roundToInt().coerceIn(0, 1000)
            val bearingHalf = (((pt.bearingDeg % 360f) + 360f) % 360f / 2f).roundToInt().coerceIn(0, 179)
            val flags = (pt.activityState.ordinal and 0x07) shl 1 or (if (pt.isGapBreak) 1 else 0)

            writeVarInt(out, accByte)
            writeVarInt(out, speedDm)
            out.write(bearingHalf)
            out.write(flags)

            prevLatE6 = latE6
            prevLngE6 = lngE6
            prevTsMs = pt.timestampUtcMs
            prevSeqId = pt.seqId
        }

        return PeerMessage.HistoryBatchPacket(
            batchId = batchId,
            baseLatE6 = baseLatE6,
            baseLngE6 = baseLngE6,
            baseTsMs = baseTsMs,
            count = points.size,
            packedDeltas = out.toByteArray(),
        )
    }

    fun decodeBatch(packet: PeerMessage.HistoryBatchPacket): List<HistoryPointWire> {
        if (packet.count <= 0 || packet.packedDeltas.isEmpty()) return emptyList()
        val data = packet.packedDeltas
        val reader = ByteReader(data)
        val result = ArrayList<HistoryPointWire>(packet.count)

        var prevLatE6 = packet.baseLatE6
        var prevLngE6 = packet.baseLngE6
        var prevTsMs = packet.baseTsMs
        var prevSeqId = 0L

        val activities = ActivityState.entries
        for (i in 0 until packet.count) {
            if (!reader.hasRemaining()) break
            val dLat = reader.readZigZagVarLong().toInt()
            val dLng = reader.readZigZagVarLong().toInt()
            val dTs = reader.readZigZagVarLong()
            val dSeq = reader.readZigZagVarLong()

            val accMeters = (reader.readVarInt() * 4).toFloat()
            val speedMps = reader.readVarInt() / 10f
            val bearingDeg = (reader.readUnsignedByte() * 2).toFloat()
            val flags = reader.readUnsignedByte()

            val latE6 = prevLatE6 + dLat
            val lngE6 = prevLngE6 + dLng
            val tsMs = prevTsMs + dTs
            val seqId = prevSeqId + dSeq

            val actOrd = (flags ushr 1) and 0x07
            val activity = activities.getOrElse(actOrd) { ActivityState.STILL }
            val isGapBreak = (flags and 0x01) != 0

            result.add(
                HistoryPointWire(
                    lat = latE6 / 1_000_000.0,
                    lng = lngE6 / 1_000_000.0,
                    timestampUtcMs = tsMs,
                    accuracyMeters = accMeters,
                    speedMps = speedMps,
                    bearingDeg = bearingDeg,
                    activityState = activity,
                    isGapBreak = isGapBreak,
                    seqId = seqId,
                ),
            )

            prevLatE6 = latE6
            prevLngE6 = lngE6
            prevTsMs = tsMs
            prevSeqId = seqId
        }
        return result
    }

    private fun writeZigZagVarLong(out: ByteArrayOutputStream, value: Long) {
        val zz = (value shl 1) xor (value shr 63)
        var v = zz
        while ((v and 0x7FL.inv()) != 0L) {
            out.write(((v and 0x7FL) or 0x80L).toInt())
            v = v ushr 7
        }
        out.write((v and 0x7FL).toInt())
    }

    private fun writeVarInt(out: ByteArrayOutputStream, value: Int) {
        var v = value.coerceAtLeast(0)
        while ((v and 0x7F.inv()) != 0) {
            out.write((v and 0x7F) or 0x80)
            v = v ushr 7
        }
        out.write(v and 0x7F)
    }

    private class ByteReader(private val buf: ByteArray) {
        private var pos = 0

        fun hasRemaining(): Boolean = pos < buf.size

        fun readUnsignedByte(): Int {
            if (pos >= buf.size) return 0
            return buf[pos++].toInt() and 0xFF
        }

        fun readVarInt(): Int {
            var shift = 0
            var acc = 0
            while (pos < buf.size && shift < 35) {
                val b = buf[pos++].toInt() and 0xFF
                acc = acc or ((b and 0x7F) shl shift)
                if ((b and 0x80) == 0) break
                shift += 7
            }
            return acc
        }

        fun readZigZagVarLong(): Long {
            var shift = 0
            var acc = 0L
            while (pos < buf.size && shift < 70) {
                val b = (buf[pos++].toLong() and 0xFFL)
                acc = acc or ((b and 0x7FL) shl shift)
                if ((b and 0x80L) == 0L) break
                shift += 7
            }
            return (acc ushr 1) xor -(acc and 1L)
        }
    }
}
