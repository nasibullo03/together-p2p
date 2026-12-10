package dev.together.p2p.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.together.p2p.crypto.CryptoEngine
import dev.together.p2p.crypto.MasterCipher
import dev.together.p2p.crypto.PairBundle
import dev.together.p2p.crypto.PairingCodec
import dev.together.p2p.map.MapProvider
import dev.together.p2p.storage.AppDatabase
import dev.together.p2p.storage.OutboxRepository
import dev.together.p2p.storage.SecurePrefsStore
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DisclosureAndPairingUiTest {

    private class TestCipher : MasterCipher {
        private var key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        override fun encrypt(plaintext: ByteArray): ByteArray {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key)
            return byteArrayOf(c.iv.size.toByte()) + c.iv + c.doFinal(plaintext)
        }
        override fun decrypt(blob: ByteArray): ByteArray {
            val n = blob[0].toInt() and 0xFF
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob.copyOfRange(1, 1 + n)))
            return c.doFinal(blob.copyOfRange(1 + n, blob.size))
        }
        override fun deleteKey() {
            key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        }
    }

    private fun createCoordinator(): Pair<AppStateCoordinator, AppDatabase> {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = AppDatabase.createInMemory(ctx)
        val prefs = SecurePrefsStore(ctx, TestCipher(), fileName = "ui_test_${System.nanoTime()}.enc")
        val outbox = OutboxRepository(db.outboxDao())
        return AppStateCoordinator(prefs, outbox, db.partnerDao()) to db
    }

    @Test
    fun disclosureScreenMustBeAcceptedBeforeLocationRequest() {
        val (coord, db) = createCoordinator()
        assertTrue(AppStrings.DISCLOSURE_BODY.contains("местоположен", ignoreCase = true))
        assertTrue(AppStrings.DISCLOSURE_BODY.contains("когда приложение закрыто или не используется", ignoreCase = true))

        var launcherCalled = 0
        val allowedBefore = coord.requestLocationPermissionIfAllowed { launcherCalled++ }
        assertFalse(allowedBefore)
        assertEquals(0, launcherCalled)

        coord.acceptProminentDisclosure()
        val allowedAfter = coord.requestLocationPermissionIfAllowed { launcherCalled++ }
        assertTrue(allowedAfter)
        assertEquals(1, launcherCalled)
        db.close()
    }

    @Test
    fun mutualPairingTransitionsToSasVerificationOnlyAfterBothCodes() {
        val (coord, db) = createCoordinator()
        coord.ensureIdentityKeys()

        val partnerId = CryptoEngine.generateIdentityKeys()
        val partnerCa = CryptoEngine.generateClientAuthKeyPair()
        val partnerBundle = PairBundle(
            version = 1,
            identityX25519Pub = partnerId.x25519Public,
            identityEd25519Pub = partnerId.ed25519Public,
            clientAuthX25519Pub = partnerCa.publicKey,
            onionAddress = CryptoEngine.ed25519SeedToTorV3Address(partnerId.ed25519PrivateSeed),
            pairingNonce = ByteArray(16) { 9 },
        )
        val partnerUri = PairingCodec.encode(partnerBundle)

        // Importing partner code alone before sharing own code must stay in MUTUAL_EXCHANGE
        coord.importPartnerCode(partnerUri)
        assertEquals(PairingStep.MUTUAL_EXCHANGE, coord.state.value.pairingStep)
        assertFalse(coord.state.value.canFinalizeMutualExchange)

        // After user shares/shows own QR or copies own code -> can proceed to SAS verification
        coord.markSelfCodeShared()
        assertTrue(coord.state.value.canFinalizeMutualExchange)
        coord.finalizeMutualExchange()
        assertEquals(PairingStep.SAS_VERIFY, coord.state.value.pairingStep)
        assertNotNull(coord.state.value.sasDigits)
        assertEquals(4, coord.state.value.sasEmojis.size)
        db.close()
    }

    @Test
    fun queuedPingNowShowsNextWakeupMessageWhenPartnerSleeping() = runTest {
        val (coord, db) = createCoordinator()
        coord.ensureIdentityKeys()

        coord.onPingPartnerClicked(isPeerConnected = false) { _ -> false }

        assertEquals(
            "Запрос отправлен — обновится при следующем выходе на связь (≤ 10 мин)",
            coord.state.value.pingStatusBanner,
        )
        assertEquals(1, OutboxRepository(db.outboxDao()).pendingMessages(System.currentTimeMillis()).size)
        db.close()
    }

    @Test
    fun selectingGoogleMapsShowsPrivacyNoticeBeforeSwitching() {
        val (coord, db) = createCoordinator()
        assertEquals(MapProvider.MAPLIBRE_OPENFREEMAP_LIGHT, coord.state.value.settings.mapProvider)

        coord.onRequestMapProvider(MapProvider.GOOGLE_MAPS)
        assertTrue(coord.state.value.pendingGoogleMapsConsent)
        assertEquals(MapProvider.MAPLIBRE_OPENFREEMAP_LIGHT, coord.state.value.settings.mapProvider)

        coord.confirmGoogleMapsConsent()
        assertFalse(coord.state.value.pendingGoogleMapsConsent)
        assertEquals(MapProvider.GOOGLE_MAPS, coord.state.value.settings.mapProvider)
        db.close()
    }
}
