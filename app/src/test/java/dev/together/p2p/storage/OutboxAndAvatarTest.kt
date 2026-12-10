package dev.together.p2p.storage

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import dev.together.p2p.crypto.CryptoEngine
import dev.together.p2p.crypto.MasterCipher
import dev.together.p2p.protocol.ActivityState
import dev.together.p2p.protocol.PeerMessage
import dev.together.p2p.protocol.PulseType
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OutboxAndAvatarTest {

    private class InMemoryAesCipher : MasterCipher {
        private var key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        override fun encrypt(plaintext: ByteArray): ByteArray {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key)
            val iv = c.iv
            val ct = c.doFinal(plaintext)
            return byteArrayOf(iv.size.toByte()) + iv + ct
        }
        override fun decrypt(blob: ByteArray): ByteArray {
            val ivLen = blob[0].toInt() and 0xFF
            val iv = blob.copyOfRange(1, 1 + ivLen)
            val ct = blob.copyOfRange(1 + ivLen, blob.size)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            return c.doFinal(ct)
        }
        override fun deleteKey() {
            key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        }
    }

    @Test
    fun outboxReplacesStaleLocationAndPreservesPulses() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = AppDatabase.createInMemory(ctx)
        val repo = OutboxRepository(db.outboxDao())

        val loc1 = PeerMessage.LocationPacket(1L, 10.0, 20.0, 5f, 0f, 0f, 90, false, ActivityState.STILL, 1_000L, false)
        val loc2 = PeerMessage.LocationPacket(2L, 11.0, 21.0, 5f, 1f, 0f, 89, false, ActivityState.WALKING, 2_000L, false)
        val pulse = PeerMessage.PulsePacket(3L, PulseType.PING_NOW, 3_000L)

        repo.enqueueLatestLocation(loc1, createdAtMs = 1_000L)
        repo.enqueueLatestLocation(loc2, createdAtMs = 2_000L)
        repo.enqueuePulse(pulse, createdAtMs = 3_000L)

        val pending = repo.pendingMessages(nowUtcMs = 4_000L)
        assertEquals(2, pending.size)
        assertTrue(pending.any { it.seqId == 2L })
        assertTrue(pending.any { it.seqId == 3L })

        repo.markAcked(2L)
        val afterAck = repo.pendingMessages(nowUtcMs = 4_000L)
        assertEquals(1, afterAck.size)
        assertEquals(3L, afterAck.first().seqId)

        // TTL expiry purges stale entries
        repo.purgeExpired(nowUtcMs = 1_000_000_000L)
        assertTrue(repo.pendingMessages(nowUtcMs = 1_000_000_000L).isEmpty())
        db.close()
    }

    @Test
    fun avatarProcessorProducesSquareWebpUnder64KbWithoutExif() {
        val srcBitmap = Bitmap.createBitmap(800, 600, Bitmap.Config.ARGB_8888)
        Canvas(srcBitmap).drawColor(Color.CYAN)
        val jpegOut = ByteArrayOutputStream()
        srcBitmap.compress(Bitmap.CompressFormat.JPEG, 95, jpegOut)
        val rawJpeg = jpegOut.toByteArray()

        val processed = AvatarProcessor.processToWebpCleanExif(rawJpeg, maxDimPx = 256, maxBytes = 65_536)
        assertTrue("Expected <= 65536 bytes, got ${processed.bytes.size}", processed.bytes.size <= 65_536)
        assertTrue(processed.bytes.isNotEmpty())
        assertEquals(64, processed.sha256Hex.length)
        // Must not carry EXIF header marker
        val hasExifMarker = processed.bytes.toList().windowed(4).any {
            it[0] == 'E'.code.toByte() && it[1] == 'x'.code.toByte() && it[2] == 'i'.code.toByte() && it[3] == 'f'.code.toByte()
        }
        assertTrue("Avatar output must not retain Exif metadata", !hasExifMarker)
    }

    @Test
    fun wipeAllClearsKeysAndPartnerData() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = AppDatabase.createInMemory(ctx)
        val cipher = InMemoryAesCipher()
        val store = SecurePrefsStore(ctx, cipher, fileName = "test_prefs_${System.nanoTime()}.bin")

        val id = CryptoEngine.generateIdentityKeys()
        val clientAuth = CryptoEngine.generateClientAuthKeyPair()
        store.saveIdentityKeys(id, clientAuth)
        store.savePairConfig(
            PairConfig(
                partnerIdentityX25519Pub = ByteArray(32) { 5 },
                partnerIdentityEd25519Pub = ByteArray(32) { 6 },
                partnerClientAuthX25519Pub = ByteArray(32) { 7 },
                partnerOnionAddress = CryptoEngine.ed25519SeedToTorV3Address(id.ed25519PrivateSeed),
                pairRootSecret = ByteArray(32) { 8 },
                roleTag = "roleA",
                sasVerified = true,
            )
        )
        assertNotNull(store.loadIdentityKeys())
        assertNotNull(store.loadPairConfig())

        store.wipeAll(db)

        assertNull(store.loadIdentityKeys())
        assertNull(store.loadPairConfig())
        db.close()
    }
}
