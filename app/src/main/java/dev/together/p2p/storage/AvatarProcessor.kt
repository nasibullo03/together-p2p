package dev.together.p2p.storage

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

data class ProcessedAvatar(
    val bytes: ByteArray,
    val sha256Hex: String,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ProcessedAvatar) return false
        return bytes.contentEquals(other.bytes) && sha256Hex == other.sha256Hex
    }

    override fun hashCode(): Int = 31 * bytes.contentHashCode() + sha256Hex.hashCode()
}

object AvatarProcessor {

    fun processToWebpCleanExif(
        inputBytes: ByteArray,
        maxDimPx: Int = 256,
        maxBytes: Int = 65_536,
    ): ProcessedAvatar {
        val decoded = BitmapFactory.decodeByteArray(inputBytes, 0, inputBytes.size)
            ?: throw IllegalArgumentException("Unable to decode avatar image")

        val side = minOf(decoded.width, decoded.height)
        val xOffset = (decoded.width - side) / 2
        val yOffset = (decoded.height - side) / 2
        val cropped = Bitmap.createBitmap(decoded, xOffset, yOffset, side, side)
        val scaled = if (side > maxDimPx) {
            Bitmap.createScaledBitmap(cropped, maxDimPx, maxDimPx, true)
        } else {
            cropped
        }

        val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }

        var resultBytes = ByteArray(0)
        for (quality in listOf(85, 70, 55, 40, 25)) {
            val out = ByteArrayOutputStream()
            scaled.compress(format, quality, out)
            resultBytes = out.toByteArray()
            if (resultBytes.size <= maxBytes) break
        }

        if (scaled !== cropped) scaled.recycle()
        if (cropped !== decoded) cropped.recycle()
        decoded.recycle()

        val shaHex = MessageDigest.getInstance("SHA-256")
            .digest(resultBytes)
            .joinToString("") { "%02x".format(it) }
        return ProcessedAvatar(bytes = resultBytes, sha256Hex = shaHex)
    }
}
