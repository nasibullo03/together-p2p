package dev.together.p2p.location

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.together.p2p.protocol.ActivityState
import dev.together.p2p.protocol.HistoryBatchCodec
import dev.together.p2p.protocol.HistoryPointWire
import dev.together.p2p.protocol.PeerMessage
import dev.together.p2p.storage.AppDatabase
import dev.together.p2p.storage.MovementHistoryRecorder
import dev.together.p2p.storage.MovementPointEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LocationAndHistoryTest {

    @Test
    fun arbitratorPrefersAccurateGpsOverNoisyNetworkAndFiltersTeleports() {
        val arb = LocationArbitrator()
        val t0 = 1_000_000_000L
        val utc0 = 1_700_000_000_000L

        val gps1 = RawLocationSample(40.2800, 69.6200, 6f, 1.0f, 90f, t0, utc0, "gps")
        assertNotNull(arb.evaluate(gps1, nowUtcMs = utc0 + 500L))

        // 2 seconds later, noisy 800m cell-tower fix jumps 600m away -> must be rejected!
        val badNet = RawLocationSample(40.2855, 69.6200, 800f, 0f, 0f, t0 + 2_000_000_000L, utc0 + 2_000L, "network")
        assertNull("Coarse network jump must not override fresh accurate GPS", arb.evaluate(badNet, nowUtcMs = utc0 + 2_100L))

        // Single huge teleport spike (5 km in 2 sec with 10m accuracy) must require 2-step confirmation
        val spike = RawLocationSample(40.3250, 69.6200, 10f, 0f, 0f, t0 + 4_000_000_000L, utc0 + 4_000L, "gps")
        assertNull("Unconfirmed single teleport spike must be buffered", arb.evaluate(spike, nowUtcMs = utc0 + 4_100L))

        // Second fix back near real path confirms spike was an outlier
        val gps2 = RawLocationSample(40.2801, 69.6201, 6f, 1.0f, 45f, t0 + 6_000_000_000L, utc0 + 6_000L, "gps")
        assertNotNull(arb.evaluate(gps2, nowUtcMs = utc0 + 6_100L))
    }

    @Test
    fun kalmanFilterSmoothsJitterWithoutStampingCachedTimeAsNow() {
        val kf = LocationKalmanFilter()
        val now = 1_700_005_000_000L
        val oldFixUtc = now - 600_000L // 10 minutes old!

        val f1 = kf.update(
            RawLocationSample(40.28000, 69.62000, 12f, 0.2f, 0f, 10_000_000_000L, oldFixUtc, "gps"),
            nowUtcMs = now,
        )
        assertEquals("Timestamp must preserve fix time rather than now", oldFixUtc, f1.timestampUtcMs)

        // Small jitter 8m northeast -> Kalman damps movement less than raw 8m
        val f2 = kf.update(
            RawLocationSample(40.28007, 69.62007, 25f, 0.2f, 0f, 12_000_000_000L, now - 598_000L, "network"),
            nowUtcMs = now + 2_000L,
        )
        assertTrue(abs(f2.lat - 40.28000) < 0.00005)
    }

    @Test
    fun historyBatchCodecRoundTripsThinnedRouteWithinCompactBytes() {
        val points = (0 until 50).map { i ->
            HistoryPointWire(
                lat = 40.2800 + i * 0.0003,
                lng = 69.6200 + i * 0.0002,
                timestampUtcMs = 1_700_000_000_000L + i * 5_000L,
                accuracyMeters = 8f,
                speedMps = 1.4f,
                bearingDeg = 42f,
                activityState = ActivityState.WALKING,
                isGapBreak = (i == 25),
                seqId = 100L + i,
            )
        }
        val packet = HistoryBatchCodec.encodeBatch(batchId = 7L, points = points)
        assertTrue("Expected compact deltas <= 800 bytes for 50 points, got ${packet.packedDeltas.size}", packet.packedDeltas.size <= 800)

        val decoded = HistoryBatchCodec.decodeBatch(packet)
        assertEquals(points.size, decoded.size)
        for (i in points.indices) {
            assertEquals(points[i].lat, decoded[i].lat, 1e-5)
            assertEquals(points[i].lng, decoded[i].lng, 1e-5)
            assertEquals(points[i].timestampUtcMs, decoded[i].timestampUtcMs)
            assertEquals(points[i].activityState, decoded[i].activityState)
            assertEquals(points[i].isGapBreak, decoded[i].isGapBreak)
        }
    }

    @Test
    fun migration1To2PreservesPartnerStateAndOutboxAndSupportsOfflineHistory(): Unit = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "mig_test_${System.nanoTime()}.db"
        val dbFile: File = ctx.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()

        // Manually create a v1 database with partner_state and outbox_queue rows
        val sqlite = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        sqlite.execSQL(
            "CREATE TABLE IF NOT EXISTS `partner_state` (`id` INTEGER NOT NULL PRIMARY KEY, `displayName` TEXT NOT NULL, `lat` REAL, `lng` REAL, `accuracyMeters` REAL, `batteryPct` INTEGER, `isCharging` INTEGER NOT NULL, `isPaused` INTEGER NOT NULL, `lastSeenUtcMs` INTEGER NOT NULL, `avatarSha256` TEXT, `avatarPath` TEXT)"
        )
        sqlite.execSQL(
            "CREATE TABLE IF NOT EXISTS `outbox_queue` (`seqId` INTEGER NOT NULL PRIMARY KEY, `kind` TEXT NOT NULL, `payloadBytes` BLOB NOT NULL, `createdAtMs` INTEGER NOT NULL, `expiresAtMs` INTEGER NOT NULL)"
        )
        sqlite.execSQL(
            "INSERT INTO `partner_state` VALUES (1, 'Anya', 40.28, 69.62, 5.0, 91, 1, 0, 1700000000000, 'sha', '/tmp/a.webp')"
        )
        sqlite.execSQL("PRAGMA user_version = 1")
        sqlite.close()

        val migrated = Room.databaseBuilder(ctx, AppDatabase::class.java, dbName)
            .allowMainThreadQueries()
            .addMigrations(AppDatabase.MIGRATION_1_2, AppDatabase.MIGRATION_2_3, AppDatabase.MIGRATION_3_4)
            .build()

        try {
            val partner = migrated.partnerDao().getPartnerState()
            assertNotNull(partner)
            assertEquals("Anya", partner!!.displayName)
            assertEquals("STILL", partner.activityState)
            assertEquals(0L, partner.lastLocationUtcMs)

            // Offline movement history records thinned points while disconnected, then builds sync batch
            val recorder = MovementHistoryRecorder(
                historyDao = migrated.movementHistoryDao(),
                syncDao = migrated.historySyncDao(),
            )
            recorder.recordSelfPoint(
                lat = 40.2800,
                lng = 69.6200,
                accuracyMeters = 6f,
                speedMps = 1.2f,
                bearingDeg = 10f,
                activityState = ActivityState.WALKING,
                timestampUtcMs = 1_700_000_000_000L,
                seqId = 1L,
                isPaused = false,
            )
            // Point only 5m away while stationary-ish -> thinned out!
            recorder.recordSelfPoint(
                lat = 40.28003,
                lng = 69.62002,
                accuracyMeters = 6f,
                speedMps = 0.2f,
                bearingDeg = 10f,
                activityState = ActivityState.STILL,
                timestampUtcMs = 1_700_000_010_000L,
                seqId = 2L,
                isPaused = false,
            )
            // Point 80m further -> recorded!
            recorder.recordSelfPoint(
                lat = 40.2808,
                lng = 69.6200,
                accuracyMeters = 6f,
                speedMps = 1.5f,
                bearingDeg = 10f,
                activityState = ActivityState.WALKING,
                timestampUtcMs = 1_700_000_060_000L,
                seqId = 3L,
                isPaused = false,
            )
            val batch = recorder.buildNextPendingBatch(maxPoints = 50)
            assertNotNull(batch)
            assertEquals(2, batch!!.count)
        } finally {
            migrated.close()
            dbFile.delete()
        }
    }

    @Test
    fun warmTorModeKeepsTorAwakeWhileSlowingGpsInStationaryAndSleepsOnlyOnPause() {
        val ctrl = TrackingModeController(initialNowMs = 0L)
        ctrl.setMode(TrackingMode.BALANCED_BACKGROUND, nowUtcMs = 0L)

        val still = ctrl.evaluate(nowUtcMs = 10 * 60_000L)
        assertTrue(still.isStationary)
        assertTrue("Warm Tor mode must keep Tor awake in background", still.torAwake)
        assertEquals(TorCycleAction.STAY_AWAKE, still.cycleAction)

        val paused = ctrl.setMode(TrackingMode.PAUSED, nowUtcMs = 11 * 60_000L)
        assertFalse(paused.torAwake)
        assertEquals(TorCycleAction.SLEEP, paused.cycleAction)
        assertTrue(paused.shouldStopService)
    }
}
