package dev.together.p2p

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.together.p2p.crypto.CryptoEngine
import dev.together.p2p.crypto.MasterCipher
import dev.together.p2p.diagnostics.DiagnosticLogFiles
import dev.together.p2p.diagnostics.DiagnosticLogger
import dev.together.p2p.location.HistoryMomentKind
import dev.together.p2p.location.HistoryTimelineSummarizer
import dev.together.p2p.location.PulseNotificationHelper
import dev.together.p2p.location.SharedPlaceMonitor
import dev.together.p2p.location.TrackingMode
import dev.together.p2p.map.MapTileCacheProvider
import dev.together.p2p.map.OfflineCheckResult
import dev.together.p2p.map.OfflineMapPrefetcher
import dev.together.p2p.storage.AppDatabase
import dev.together.p2p.storage.AppSettings
import dev.together.p2p.storage.HistoryOwner
import dev.together.p2p.storage.MovementPointEntity
import dev.together.p2p.storage.OutboxRepository
import dev.together.p2p.storage.PairConfig
import dev.together.p2p.storage.SecurePrefsStore
import dev.together.p2p.storage.SharedPlaceEntity
import dev.together.p2p.ui.AppStateCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertSame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UxAndFeaturesRegressionTest {

    private val testJson = Json { ignoreUnknownKeys = true }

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

    @Test
    fun torAndroidBundledVersionMatchesConfiguredBuildConfig() {
        val ver = BuildConfig.TOR_ANDROID_VERSION.trim()
        assertTrue("Expected supported Tor 0.4.9.x version, got '$ver'", Regex("^0\\.4\\.9(?:\\.\\d+)+$").matches(ver))
    }

    @Test
    fun historyTimelineUsesLinearWallClockTimeAndGroupsKeyMoments() {
        val t0 = 1_700_000_000_000L
        val pts = listOf(
            // Together for 30 minutes at start
            MovementPointEntity(1, HistoryOwner.SELF, 1, 40.2800, 69.6200, 5f, timestampUtcMs = t0, receivedAtUtcMs = t0),
            MovementPointEntity(2, HistoryOwner.PARTNER, 1, 40.2801, 69.6200, 5f, timestampUtcMs = t0, receivedAtUtcMs = t0),
            MovementPointEntity(3, HistoryOwner.SELF, 2, 40.2800, 69.6200, 5f, timestampUtcMs = t0 + 30 * 60_000L, receivedAtUtcMs = t0),
            MovementPointEntity(4, HistoryOwner.PARTNER, 2, 40.2801, 69.6200, 5f, timestampUtcMs = t0 + 30 * 60_000L, receivedAtUtcMs = t0),
            // 90-minute offline gap
            MovementPointEntity(5, HistoryOwner.SELF, 3, 40.2900, 69.6300, 5f, timestampUtcMs = t0 + 120 * 60_000L, receivedAtUtcMs = t0),
        )
        // Progress 0.5 MUST map to wall-clock midpoint (t0 + 60m), not array index 2 (t0 + 30m)
        val midTs = HistoryTimelineSummarizer.progressToTimestampMs(pts, 0.5f)!!
        assertEquals(t0 + 60 * 60_000L, midTs)

        assertEquals("1 точка", HistoryTimelineSummarizer.pluralPointsRu(1))
        assertEquals("2 точки", HistoryTimelineSummarizer.pluralPointsRu(2))
        assertEquals("11 точек", HistoryTimelineSummarizer.pluralPointsRu(11))
        assertEquals("142 точки", HistoryTimelineSummarizer.pluralPointsRu(142))

        val moments = HistoryTimelineSummarizer.buildKeyMoments(pts)
        assertTrue("Expected TOGETHER moment", moments.any { it.kind == HistoryMomentKind.TOGETHER })
        assertTrue("Expected GAP_OFFLINE moment", moments.any { it.kind == HistoryMomentKind.GAP_OFFLINE })
    }

    @Test
    fun sharedPlaceMonitorReportsDepartureOnlyAfterHysteresisBand() {
        val home = SharedPlaceEntity(
            placeId = "home",
            name = "Дом",
            emoji = "🏠",
            lat = 40.2800,
            lng = 69.6200,
            radiusMeters = 100f,
            updatedAtUtcMs = 1_000L,
            isDeleted = false,
        )
        // Just outside 100m (~111m) but inside hysteresis band (100+35=135m) -> no departure yet
        val jitter = SharedPlaceMonitor.evaluatePartnerPlace(
            lat = 40.2810,
            lng = 69.6200,
            isPaused = false,
            places = listOf(home),
            previousPlaceId = "home",
        )
        assertEquals("home", jitter.currentPlace?.placeId)
        assertNull(jitter.departedPlace)

        // Clearly outside hysteresis band (~222m) -> emits departedPlace
        val left = SharedPlaceMonitor.evaluatePartnerPlace(
            lat = 40.2820,
            lng = 69.6200,
            isPaused = false,
            places = listOf(home),
            previousPlaceId = "home",
        )
        assertNull(left.currentPlace)
        assertNotNull(left.departedPlace)
        assertEquals("home", left.departedPlace?.placeId)
    }

    @Test
    fun offlineMapPrefetcherStaysWithinOpenFreeMapBudget() {
        val tiles = OfflineMapPrefetcher.estimateTilesForCity(40.2800, 69.6200, radiusKm = 3.0)
        assertTrue("Expected non-empty tile estimate", tiles.isNotEmpty())
        assertEquals(OfflineCheckResult.Allowed, OfflineMapPrefetcher.checkTileBudget(tiles.size))

        val ctx = ApplicationProvider.getApplicationContext<Context>()
        assertSame(MapTileCacheProvider.get(ctx), MapTileCacheProvider.get(ctx))

        val styleJson = """
            {
              "sprite": "https://tiles.openfreemap.org/sprites/ofm_f384/ofm",
              "glyphs": "https://tiles.openfreemap.org/fonts/{fontstack}/{range}.pbf",
              "layers": [
                { "id": "road", "layout": { "text-font": ["Noto Sans Regular"] } }
              ]
            }
        """.trimIndent()
        val assets = OfflineMapPrefetcher.extractAuxiliaryAssetUrls(styleJson)
        assertTrue(assets.any { it.endsWith("/ofm.png") })
        assertTrue(assets.any { it.contains("1024-1279.pbf") })
    }

    @Test
    fun diagnosticLoggerAlwaysPersistsCrashLogsAndHydratesAcrossRestarts(): Unit = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val origHandler = Thread.getDefaultUncaughtExceptionHandler()
        val logger1 = DiagnosticLogger(ctx, scope, initialEnabled = false)
        logger1.clearLogs()
        val longMsg = "Simulated crash " + ("frame_segment_".repeat(25)) + " at 40.281234,69.621234"
        try {
            Thread.setDefaultUncaughtExceptionHandler(null)
            logger1.installUncaughtExceptionHandler()
            Thread.getDefaultUncaughtExceptionHandler()?.uncaughtException(
                Thread.currentThread(),
                IllegalStateException(longMsg),
            )
            val persisted = logger1.store.readFileSafely(DiagnosticLogFiles.CRASH)
            assertTrue("Crash log must persist even when loggingEnabled=false", persisted.contains("IllegalStateException"))
            assertFalse("GPS coords must be redacted from crash log", persisted.contains("40.281234"))

            val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val restarted = DiagnosticLogger(ctx, scope2, initialEnabled = true)
                delay(250L)
                val restored = restarted.snapshot.value.recentErrors.firstOrNull { it.errorCode == "IllegalStateException" }
                assertNotNull("Restarted logger should load historical crash entries", restored)
                assertTrue(
                    "Full trace >140 chars should survive persistence & reload",
                    (restored?.safeMessage?.length ?: 0) > 160,
                )
            } finally {
                scope2.cancel()
            }

            // clearLogs must remove stale ZIPs from cacheDir/diag_export as well
            val exportDir = File(ctx.cacheDir, "diag_export").apply { mkdirs() }
            val dummyZip = File(exportDir, "old-report.zip").apply { writeText("zip") }
            assertTrue(dummyZip.exists())
            logger1.clearLogs()
            assertFalse(dummyZip.exists())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(origHandler)
            logger1.clearLogs()
            scope.cancel()
        }
    }

    @Test
    fun timedInvisibleResumeWithoutBackgroundPermissionResetsStateAndNotifiesSafely(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        Shadows.shadowOf(app).grantPermissions(
            android.Manifest.permission.ACCESS_FINE_LOCATION,
            android.Manifest.permission.POST_NOTIFICATIONS,
        )
        Shadows.shadowOf(app).denyPermissions(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val shadowNm = Shadows.shadowOf(nm)

        val container = AppContainer(
            application = app,
            masterCipher = TestCipher(),
            dbFactory = { c, _ -> AppDatabase.createInMemory(c) },
        )
        try {
            val id = CryptoEngine.generateIdentityKeys()
            val ca = CryptoEngine.generateClientAuthKeyPair()
            container.prefsStore.saveIdentityKeys(id, ca)
            container.prefsStore.savePairConfig(
                PairConfig(
                    partnerIdentityX25519Pub = ByteArray(32) { 1 },
                    partnerIdentityEd25519Pub = ByteArray(32) { 2 },
                    partnerClientAuthX25519Pub = ByteArray(32) { 3 },
                    partnerOnionAddress = "a".repeat(56) + ".onion",
                    pairRootSecret = ByteArray(32) { 4 },
                    roleTag = "roleA",
                    sasVerified = true,
                ),
            )
            val now = System.currentTimeMillis()
            container.prefsStore.saveSettings(
                AppSettings(
                    isInvisiblePaused = true,
                    invisibleUntilUtcMs = now - 5_000L,
                ),
            )

            assertTrue(container.resumeFromTimedPauseIfDue(nowUtcMs = now))
            val updated = container.prefsStore.loadSettings()
            assertFalse(updated.isInvisiblePaused)
            assertEquals(0L, updated.invisibleUntilUtcMs)
            assertTrue(
                "Expected gentle reminder notification when background FGS is disallowed without Always location",
                shadowNm.allNotifications.any {
                    it.extras.getString(Notification.EXTRA_TITLE)?.contains("Невидимки") == true
                },
            )
        } finally {
            container.wipeAllData()
            container.appScope.cancel()
        }
    }

    @Test
    fun timedInvisiblePauseSetsAndClearsResumeTimestamp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = AppDatabase.createInMemory(ctx)
        val prefs = SecurePrefsStore(ctx, TestCipher(), fileName = "timed_pause_${System.nanoTime()}.enc")
        val coord = AppStateCoordinator(prefs) { OutboxRepository(db.outboxDao()) }

        val before = System.currentTimeMillis()
        coord.setTrackingMode(TrackingMode.PAUSED, pauseDurationMs = 3_600_000L)
        val until = coord.state.value.settings.appSettings.invisibleUntilUtcMs
        assertTrue(coord.state.value.settings.appSettings.isInvisiblePaused)
        assertTrue("Expected invisibleUntilUtcMs roughly +1h", until >= before + 3_590_000L)

        coord.setTrackingMode(TrackingMode.BALANCED_BACKGROUND)
        assertFalse(coord.state.value.settings.appSettings.isInvisiblePaused)
        assertEquals(0L, coord.state.value.settings.appSettings.invisibleUntilUtcMs)
        db.close()
    }

    @Test
    fun lowBatteryAndDepartureNotificationsRespectCooldownAndPrivateVisibility() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        Shadows.shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val shadowNm = Shadows.shadowOf(nm)
        val helper = PulseNotificationHelper(app)
        val settings = AppSettings()

        // Low battery fires once at 12%, not repeated at 11%, resets at 30%
        helper.checkAndNotifyLowBattery(12, isCharging = false, isPaused = false, "Аня", settings)
        helper.checkAndNotifyLowBattery(11, isCharging = false, isPaused = false, "Аня", settings)
        assertEquals(1, shadowNm.allNotifications.size)
        assertEquals(Notification.VISIBILITY_PRIVATE, shadowNm.allNotifications.first().visibility)

        helper.checkAndNotifyLowBattery(30, isCharging = true, isPaused = false, "Аня", settings)
        helper.checkAndNotifyLowBattery(10, isCharging = false, isPaused = false, "Аня", settings)
        assertEquals(1, shadowNm.allNotifications.count { it.visibility == Notification.VISIBILITY_PRIVATE })

        // Departure notification fires once inside cooldown window
        helper.notifyPartnerDepartedPlace("Дом", "🏠", "Аня", settings)
        helper.notifyPartnerDepartedPlace("Дом", "🏠", "Аня", settings)
        assertEquals(2, shadowNm.allNotifications.size)
    }

    @Test
    fun legacySettingsJsonDecodesWithNewDefaultsCleanly() {
        val legacyJson = """{"disclosureAccepted":true,"historyRetentionHours":24}"""
        val decoded = testJson.decodeFromString(AppSettings.serializer(), legacyJson)
        assertTrue(decoded.disclosureAccepted)
        assertEquals(24, decoded.historyRetentionHours)
        assertEquals(0L, decoded.invisibleUntilUtcMs)
        assertTrue(decoded.placeDepartureNotificationsEnabled)
        assertTrue(decoded.lowBatteryAlertEnabled)
        assertFalse(decoded.oemAutostartReviewed)
    }
}
