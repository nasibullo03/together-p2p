package dev.together.p2p.storage

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.os.Build
import java.io.ByteArrayInputStream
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
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(inputBytes, 0, inputBytes.size, boundsOpts)
        if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) {
            throw IllegalArgumentException("Unable to decode avatar image bounds")
        }

        val decodeTarget = maxDimPx * 2
        var sampleSize = 1
        while (boundsOpts.outWidth / (sampleSize * 2) >= decodeTarget &&
            boundsOpts.outHeight / (sampleSize * 2) >= decodeTarget
        ) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val rawDecoded = BitmapFactory.decodeByteArray(inputBytes, 0, inputBytes.size, decodeOpts)
            ?: throw IllegalArgumentException("Unable to decode avatar image")

        val decoded = applyExifOrientation(rawDecoded, inputBytes)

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
        if (decoded !== rawDecoded) rawDecoded.recycle()
        decoded.recycle()

        val shaHex = computeSha256Hex(resultBytes)
        return ProcessedAvatar(bytes = resultBytes, sha256Hex = shaHex)
    }

    fun verifySha256(bytes: ByteArray, expectedHex: String): Boolean {
        val normalized = expectedHex.trim().lowercase()
        if (normalized.length != 64) return false
        val actual = computeSha256Hex(bytes)
        return MessageDigest.isEqual(actual.toByteArray(), normalized.toByteArray())
    }

    fun isDecodableImage(bytes: ByteArray): Boolean {
        if (bytes.isEmpty() || bytes.size > 262_144) return false
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        return opts.outWidth in 1..2048 && opts.outHeight in 1..2048
    }

    private fun computeSha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun applyExifOrientation(bitmap: Bitmap, inputBytes: ByteArray): Bitmap {
        val orientation = runCatching {
            ExifInterface(ByteArrayInputStream(inputBytes))
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            else -> return bitmap
        }
        return runCatching {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        }.getOrDefault(bitmap)
    }
}
