package dev.together.p2p.map

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MapTilePolicyTest {

    @Test
    fun enforcesOpenFreeMapBounds() {
        assertEquals(
            OfflineCheckResult.Allowed,
            MapTilePolicy.validateOfflineRequest(estimatedTiles = 3_000, estimatedBytes = 50L * 1024 * 1024),
        )
        assertEquals(
            OfflineCheckResult.RejectedTileLimit(maxTiles = 3_000),
            MapTilePolicy.validateOfflineRequest(estimatedTiles = 3_001, estimatedBytes = 10_000_000L),
        )
        assertEquals(
            OfflineCheckResult.RejectedSizeLimit(maxBytes = 52_428_800L),
            MapTilePolicy.validateOfflineRequest(estimatedTiles = 1_000, estimatedBytes = 53_000_000L),
        )
    }

    @Test
    fun surfacesTorBlockFallbackOn403And429() {
        assertEquals(
            TileFallbackAction.ShowTorBlockedBanner(canRotateExit = true, canSwitchDirect = true),
            MapTilePolicy.handleTileHttpError(httpCode = 403, tilesOverTor = true),
        )
        assertEquals(
            TileFallbackAction.ShowTorBlockedBanner(canRotateExit = true, canSwitchDirect = true),
            MapTilePolicy.handleTileHttpError(httpCode = 429, tilesOverTor = true),
        )
        assertEquals(
            TileFallbackAction.None,
            MapTilePolicy.handleTileHttpError(httpCode = 403, tilesOverTor = false),
        )
    }

    @Test
    fun distanceFormatterComputesAccurateHaversine() {
        // Kyiv (50.4501, 30.5234) -> Warsaw (52.2297, 21.0122) ~ 689 km
        val kmMeters = DistanceFormatter.haversineMeters(50.4501, 30.5234, 52.2297, 21.0122)
        assertTrue("Expected ~689 km, got $kmMeters", kmMeters in 680_000.0..700_000.0)

        assertEquals("150 м", DistanceFormatter.formatDistance(150.0))
        assertEquals("2.4 км", DistanceFormatter.formatDistance(2_440.0))
    }
}
