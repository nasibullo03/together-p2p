package dev.together.p2p.storage

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.core.graphics.scale
import androidx.exifinterface.media.ExifInterface
import android.os.Build
import dev.together.p2p.crypto.KeyStoreWrapper
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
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
            cropped.scale(maxDimPx, maxDimPx)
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

    /**
     * Fully decodes an incoming partner avatar's pixels (not bounds-only) and re-encodes
     * into a stripped WebP image so embedded EXIF or trailing polyglot bytes are dropped.
     */
    fun sanitizeIncomingToCleanWebp(bytes: ByteArray, maxDimPx: Int = 256, maxBytes: Int = 262_144): ByteArray? {
        if (!isDecodableImage(bytes)) return null
        return runCatching {
            processToWebpCleanExif(bytes, maxDimPx = maxDimPx, maxBytes = maxBytes).bytes
        }.getOrNull()
    }

    private val ENCRYPTED_MAGIC = byteArrayOf('T'.code.toByte(), 'G'.code.toByte(), 'A'.code.toByte(), 1)

    fun writeEncryptedAvatar(
        target: File,
        cleanWebpBytes: ByteArray,
        encrypt: (ByteArray) -> ByteArray = KeyStoreWrapper::encrypt,
    ) {
        val cipherBlob = encrypt(cleanWebpBytes)
        val payload = ByteArray(ENCRYPTED_MAGIC.size + cipherBlob.size)
        System.arraycopy(ENCRYPTED_MAGIC, 0, payload, 0, ENCRYPTED_MAGIC.size)
        System.arraycopy(cipherBlob, 0, payload, ENCRYPTED_MAGIC.size, cipherBlob.size)
        writeAtomicOwnerOnly(target, payload)
        cipherBlob.fill(0)
        payload.fill(0)
    }

    fun readAvatarPlainBytes(
        file: File,
        decrypt: (ByteArray) -> ByteArray = KeyStoreWrapper::decrypt,
    ): ByteArray? {
        if (!file.exists() || file.length() <= 0L) return null
        val raw = runCatching { file.readBytes() }.getOrNull() ?: return null
        if (raw.size > ENCRYPTED_MAGIC.size &&
            raw[0] == ENCRYPTED_MAGIC[0] &&
            raw[1] == ENCRYPTED_MAGIC[1] &&
            raw[2] == ENCRYPTED_MAGIC[2] &&
            raw[3] == ENCRYPTED_MAGIC[3]
        ) {
            return runCatching { decrypt(raw.copyOfRange(ENCRYPTED_MAGIC.size, raw.size)) }.getOrNull()
        }
        return raw
    }

    fun decodeAvatarBitmap(
        path: String?,
        reqSize: Int? = null,
        decrypt: (ByteArray) -> ByteArray = KeyStoreWrapper::decrypt,
    ): Bitmap? {
        if (path.isNullOrBlank()) return null
        val plain = readAvatarPlainBytes(File(path), decrypt) ?: return null
        return runCatching {
            if (reqSize == null || reqSize <= 0) {
                BitmapFactory.decodeByteArray(plain, 0, plain.size)
            } else {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(plain, 0, plain.size, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
                val minDim = minOf(bounds.outWidth, bounds.outHeight).coerceAtLeast(1)
                var sample = 1
                while ((minDim / (sample * 2)) >= reqSize) {
                    sample *= 2
                }
                BitmapFactory.Options().apply { inSampleSize = sample }.let { opts ->
                    BitmapFactory.decodeByteArray(plain, 0, plain.size, opts)
                }
            }
        }.getOrNull()
    }

    fun writeAtomicOwnerOnly(target: File, bytes: ByteArray) {
        target.parentFile?.let { parent ->
            if (!parent.exists()) parent.mkdirs()
            runCatching {
                parent.setReadable(false, false)
                parent.setReadable(true, true)
                parent.setWritable(false, false)
                parent.setWritable(true, true)
                parent.setExecutable(false, false)
                parent.setExecutable(true, true)
            }
        }
        val tmp = File(target.parentFile, "${target.name}.tmp")
        if (tmp.exists()) tmp.delete()
        tmp.createNewFile()
        restrictFileOwnerOnly(tmp)
        tmp.writeBytes(bytes)
        restrictFileOwnerOnly(tmp)
        if (!tmp.renameTo(target)) {
            if (!target.exists()) target.createNewFile()
            restrictFileOwnerOnly(target)
            target.writeBytes(bytes)
            tmp.delete()
        }
        restrictFileOwnerOnly(target)
    }

    private fun restrictFileOwnerOnly(file: File) {
        runCatching {
            file.setReadable(false, false)
            file.setReadable(true, true)
            file.setWritable(false, false)
            file.setWritable(true, true)
            file.setExecutable(false, false)
        }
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
