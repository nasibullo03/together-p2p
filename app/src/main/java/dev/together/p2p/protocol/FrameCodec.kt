package dev.together.p2p.protocol

import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.SecureRandom

object FrameCodec {

    private val random = SecureRandom()
    private val BUCKETS = intArrayOf(512, 2048, 16384)
    const val DEFAULT_MAX_FRAME_BYTES = 1_048_576
    const val NOISE_FRAME_OVERHEAD_BYTES = 24
    const val MAX_PLAINTEXT_PAYLOAD_BYTES = DEFAULT_MAX_FRAME_BYTES - 16_384 - 4

    fun padToBucket(payload: ByteArray): ByteArray {
        require(payload.size <= MAX_PLAINTEXT_PAYLOAD_BYTES) {
            "Plaintext payload ${payload.size} exceeds max ${MAX_PLAINTEXT_PAYLOAD_BYTES}"
        }
        val needed = 4 + payload.size
        val bucketSize = BUCKETS.firstOrNull { it >= needed }
            ?: (((needed + 16383) / 16384) * 16384)
        val out = ByteArray(bucketSize)
        ByteBuffer.wrap(out).putInt(payload.size)
        System.arraycopy(payload, 0, out, 4, payload.size)
        if (bucketSize > needed) {
            val pad = ByteArray(bucketSize - needed)
            random.nextBytes(pad)
            System.arraycopy(pad, 0, out, needed, pad.size)
        }
        return out
    }

    fun unpad(padded: ByteArray): ByteArray {
        if (padded.size < 4) throw IOException("Truncated padded frame")
        val len = ByteBuffer.wrap(padded, 0, 4).int
        if (len < 0 || len > padded.size - 4) {
            throw IOException("Invalid padded payload length: $len for bucket ${padded.size}")
        }
        return padded.copyOfRange(4, 4 + len)
    }

    fun writeFrame(out: OutputStream, bytes: ByteArray) {
        require(bytes.size <= DEFAULT_MAX_FRAME_BYTES) { "Frame exceeds maximum allowed size" }
        val header = ByteBuffer.allocate(4).putInt(bytes.size).array()
        out.write(header)
        out.write(bytes)
        out.flush()
    }

    fun readFrame(input: InputStream, maxBytes: Int = DEFAULT_MAX_FRAME_BYTES): ByteArray {
        val dataIn = DataInputStream(input)
        val len = dataIn.readInt()
        if (len <= 0 || len > maxBytes) {
            throw IOException("Invalid frame length: $len (max $maxBytes)")
        }
        val buf = ByteArray(len)
        dataIn.readFully(buf)
        return buf
    }
}
