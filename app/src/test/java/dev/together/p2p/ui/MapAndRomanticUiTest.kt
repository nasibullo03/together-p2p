package dev.together.p2p.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.together.p2p.crypto.CryptoEngine
import dev.together.p2p.crypto.MasterCipher
import dev.together.p2p.crypto.PairBundle
import dev.together.p2p.crypto.PairingCodec
import dev.together.p2p.location.PulseNotificationHelper
import dev.together.p2p.location.TrackingMode
import dev.together.p2p.protocol.PeerMessage
import dev.together.p2p.protocol.PulseType
import dev.together.p2p.map.MapMarkerBitmapRenderer
import dev.together.p2p.map.MapMarkerData
import dev.together.p2p.map.MapProximityPolicy
import dev.together.p2p.storage.AppDatabase
import dev.together.p2p.storage.HistoryOwner
import dev.together.p2p.storage.HistorySyncState
import dev.together.p2p.storage.MovementPointEntity
import dev.together.p2p.storage.OutboxRepository
import dev.together.p2p.storage.SecurePrefsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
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
class MapAndRomanticUiTest {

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
        val prefs = SecurePrefsStore(ctx, TestCipher(), fileName = "romantic_ui_test_${System.nanoTime()}.enc")
        return AppStateCoordinator(prefs, { OutboxRepository(db.outboxDao()) }) to db
    }

    @Test
    fun togetherHeartClusterActivatesWithin50MetersUnlessPartnerPaused() {
        val self = MapMarkerData(40.2800, 69.6200, 5f, "Макс", null, true, 90)
        val closePartner = MapMarkerData(40.28015, 69.62015, 5f, "Аня", null, true, 85, isPaused = false)
        val pausedPartner = closePartner.copy(isPaused = true)
        val farPartner = MapMarkerData(40.2815, 69.6200, 5f, "Аня", null, true, 85, isPaused = false)

        assertTrue(MapProximityPolicy.isTogether(self, closePartner))
        assertFalse(MapProximityPolicy.isTogether(self, pausedPartner))
        assertFalse(MapProximityPolicy.isTogether(self, farPartner))
    }

    @Test
    fun routePolylineSplitsOnGapBreakAndLongPause() {
        val t0 = 1_700_000_000_000L
        val pts = listOf(
            MovementPointEntity(1, HistoryOwner.SELF, 1, 40.280, 69.620, 6f, timestampUtcMs = t0, receivedAtUtcMs = t0),
            MovementPointEntity(2, HistoryOwner.SELF, 2, 40.281, 69.621, 6f, timestampUtcMs = t0 + 30_000L, receivedAtUtcMs = t0 + 30_000L),
            MovementPointEntity(3, HistoryOwner.SELF, 3, 40.290, 69.630, 6f, timestampUtcMs = t0 + 60_000L, receivedAtUtcMs = t0 + 60_000L, isGapBreak = true),
            MovementPointEntity(4, HistoryOwner.SELF, 4, 40.291, 69.631, 6f, timestampUtcMs = t0 + 90_000L, receivedAtUtcMs = t0 + 90_000L),
            MovementPointEntity(5, HistoryOwner.SELF, 5, 40.300, 69.640, 6f, timestampUtcMs = t0 + 25 * 60_000L, receivedAtUtcMs = t0 + 25 * 60_000L),
        )
        val polylines = MapProximityPolicy.splitRoutePolylines(pts)
        assertEquals(3, polylines.size)
        assertEquals(2, polylines[0].size)
        assertEquals(2, polylines[1].size)
        assertEquals(1, polylines[2].size)
    }

    @Test
    fun bitmapRendererProducesAndCachesIndividualAndTogetherHeartPins() {
        val renderer = MapMarkerBitmapRenderer(density = 2.0f)
        val p1 = renderer.renderIndividualPin(
            cacheKey = "partner|Аня|null|true|false|85",
            displayName = "Аня",
            avatarPath = null,
            isSelf = false,
            isOnline = true,
            isPaused = false,
            batteryPct = 85,
        )
        val p1Cached = renderer.renderIndividualPin(
            cacheKey = "partner|Аня|null|true|false|85",
            displayName = "Аня",
            avatarPath = null,
            isSelf = false,
            isOnline = true,
            isPaused = false,
            batteryPct = 85,
        )
        assertSame(p1, p1Cached)
        assertTrue(p1.width > 40 && p1.height > 40)

        val togetherBmp = renderer.renderTogetherHeartPin(
            selfName = "Макс",
            selfAvatarPath = null,
            partnerName = "Аня",
            partnerAvatarPath = null,
        )
        assertTrue(togetherBmp.width >= p1.width)

        val pill = renderer.renderDistancePill(distanceText = "♥ 340 м", isTogether = false)
        assertNotNull(pill)
        assertTrue(pill.width > 20 && pill.height > 10)
    }

    @Test
    fun trackingModeToolboxIsStrictlyMutuallyExclusive() {
        val (coord, db) = createCoordinator()
        assertEquals(TrackingMode.BALANCED_BACKGROUND, coord.state.value.settings.activeTrackingMode)

        coord.setTrackingMode(TrackingMode.LIVE)
        assertEquals(TrackingMode.LIVE, coord.state.value.settings.activeTrackingMode)
        assertTrue(coord.state.value.settings.appSettings.liveModeEnabled)
        assertFalse(coord.state.value.settings.appSettings.isInvisiblePaused)

        // Switching to Invisible MUST automatically disable Live
        coord.setTrackingMode(TrackingMode.PAUSED)
        assertEquals(TrackingMode.PAUSED, coord.state.value.settings.activeTrackingMode)
        assertFalse(coord.state.value.settings.appSettings.liveModeEnabled)
        assertTrue(coord.state.value.settings.appSettings.isInvisiblePaused)

        // Switching back to Live from Invisible MUST clear Invisible
        coord.setTrackingMode(TrackingMode.LIVE)
        assertEquals(TrackingMode.LIVE, coord.state.value.settings.activeTrackingMode)
        assertTrue(coord.state.value.settings.appSettings.liveModeEnabled)
        assertFalse(coord.state.value.settings.appSettings.isInvisiblePaused)

        coord.setTrackingMode(TrackingMode.BALANCED_BACKGROUND)
        assertEquals(TrackingMode.BALANCED_BACKGROUND, coord.state.value.settings.activeTrackingMode)
        assertFalse(coord.state.value.settings.appSettings.liveModeEnabled)
        assertFalse(coord.state.value.settings.appSettings.isInvisiblePaused)
        db.close()
    }

    @Test
    fun confirmSasMatchEnablesAutostartByDefault() {
        val (coord, db) = createCoordinator()
        coord.ensureIdentityKeys()

        val pId = CryptoEngine.generateIdentityKeys()
        val pCa = CryptoEngine.generateClientAuthKeyPair()
        val uri = PairingCodec.encode(
            PairBundle(
                version = PairingCodec.CURRENT_VERSION,
                identityX25519Pub = pId.x25519Public,
                identityEd25519Pub = pId.ed25519Public,
                clientAuthX25519Pub = pCa.publicKey,
                onionAddress = CryptoEngine.ed25519SeedToTorV3Address(pId.ed25519PrivateSeed),
                pairingNonce = ByteArray(16) { 5 },
            ),
        )
        coord.importPartnerCode(uri)
        coord.markSelfCodeShared()
        coord.finalizeMutualExchange()
        coord.confirmSasMatch()

        assertEquals(PairingStep.PAIRED, coord.state.value.pairingStep)
        assertTrue(coord.state.value.settings.appSettings.autostartEnabled)
        db.close()
    }

    @Test
    fun incomingMissYouAndWavePulsesPostSystemNotificationsWhilePingNowStaysSilent() {
        val ctx = ApplicationProvider.getApplicationContext<android.app.Application>()
        org.robolectric.Shadows.shadowOf(ctx).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val helper = PulseNotificationHelper(ctx)
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        val shadowNm = org.robolectric.Shadows.shadowOf(nm)

        helper.notifyIncomingPulse(
            PeerMessage.PulsePacket(seqId = 10L, pulseType = PulseType.PING_NOW, timestampUtcMs = 1_000L),
            "Аня",
        )
        assertEquals(0, shadowNm.allNotifications.size)

        helper.notifyIncomingPulse(
            PeerMessage.PulsePacket(seqId = 11L, pulseType = PulseType.MISS_YOU, timestampUtcMs = 2_000L),
            "Аня",
        )
        assertEquals(1, shadowNm.allNotifications.size)
        val title = shadowNm.allNotifications.first().extras.getString(android.app.Notification.EXTRA_TITLE) ?: ""
        assertTrue(title.contains("Аня"))
        assertTrue(title.contains("скучает"))

        helper.notifyIncomingPulse(
            PeerMessage.PulsePacket(seqId = 12L, pulseType = PulseType.WAVE, timestampUtcMs = 3_000L),
            "Аня",
        )
        assertEquals(2, shadowNm.allNotifications.size)
    }
}
