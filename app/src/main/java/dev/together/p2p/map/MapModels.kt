package dev.together.p2p.map

import dev.together.p2p.location.GeoMath
import dev.together.p2p.storage.MovementPointEntity
import kotlin.math.cos

enum class MapProvider(val titleRu: String) {
    MAPLIBRE_OPENFREEMAP_LIGHT("OpenFreeMap (Светлая, приватно)"),
    MAPLIBRE_OPENFREEMAP_DARK("OpenFreeMap (Тёмная, приватно)"),
    MAPLIBRE_SATELLITE("Открытый спутник (MapLibre)"),
    MAPLIBRE_CUSTOM("Свой стиль / .pmtiles (MapLibre)"),
    GOOGLE_MAPS("Google Maps (опционально)"),
}

data class MapMarkerData(
    val lat: Double,
    val lng: Double,
    val accuracyMeters: Float,
    val label: String,
    val avatarPath: String?,
    val isOnline: Boolean,
    val batteryPct: Int?,
    val isPaused: Boolean = false,
    val avatarSha256: String? = null,
)

enum class MapCameraTarget {
    SELF,
    PARTNER,
    BOTH,
}

enum class HistoryOwnerFilter(val labelRu: String) {
    BOTH("Оба"),
    SELF_ONLY("Я"),
    PARTNER_ONLY("Партнёр"),
}

data class LatLngPair(
    val lat: Double,
    val lng: Double,
)

data class MapPlacePin(
    val placeId: String,
    val name: String,
    val emoji: String,
    val lat: Double,
    val lng: Double,
    val radiusMeters: Float,
)

data class HistoryRouteOverlay(
    val selfSegments: List<List<LatLngPair>> = emptyList(),
    val partnerSegments: List<List<LatLngPair>> = emptyList(),
    val replaySelfPoint: LatLngPair? = null,
    val replayPartnerPoint: LatLngPair? = null,
)

object MapProximityPolicy {
    const val TOGETHER_DISTANCE_METERS = 50.0
    const val OVERLAP_THRESHOLD_DP = 68f
    private const val GAP_SPLIT_MS = 15 * 60_000L

    fun isTogether(self: MapMarkerData?, partner: MapMarkerData?): Boolean {
        if (self == null || partner == null || self.isPaused || partner.isPaused) return false
        return GeoMath.distanceMeters(self.lat, self.lng, partner.lat, partner.lng) <= TOGETHER_DISTANCE_METERS
    }

    /**
     * Generates a gentle quadratic Bezier connecting curve between two points.
     */
    fun curvedArcPoints(
        lat1: Double,
        lng1: Double,
        lat2: Double,
        lng2: Double,
        steps: Int = 24,
    ): List<LatLngPair> {
        val dLat = lat2 - lat1
        val dLng = lng2 - lng1
        val distApproxDeg = kotlin.math.sqrt(dLat * dLat + dLng * dLng)
        if (distApproxDeg < 1e-6) {
            return listOf(LatLngPair(lat1, lng1), LatLngPair(lat2, lng2))
        }
        val midLat = (lat1 + lat2) / 2.0
        val midLng = (lng1 + lng2) / 2.0
        val arch = distApproxDeg * 0.14
        val cosLat = cos(Math.toRadians(midLat)).coerceAtLeast(0.25)
        // Normal offset proportional to span for an airy arc
        val ctrlLat = midLat + (-dLng * cosLat / distApproxDeg) * arch
        val ctrlLng = midLng + (dLat / cosLat / distApproxDeg) * arch

        return (0..steps).map { i ->
            val t = i.toDouble() / steps
            val omt = 1.0 - t
            val lat = omt * omt * lat1 + 2.0 * omt * t * ctrlLat + t * t * lat2
            val lng = omt * omt * lng1 + 2.0 * omt * t * ctrlLng + t * t * lng2
            LatLngPair(lat, lng)
        }
    }

    /**
     * Splits chronological track points into gap-free polyline segments wherever
     * `isGapBreak` is true or time between fixes exceeds 15 minutes.
     */
    fun splitRoutePolylines(points: List<MovementPointEntity>): List<List<LatLngPair>> {
        if (points.isEmpty()) return emptyList()
        val sorted = points.sortedBy { it.timestampUtcMs }
        val result = mutableListOf<List<LatLngPair>>()
        var current = mutableListOf<LatLngPair>()
        var prevTs: Long? = null

        for (pt in sorted) {
            val needSplit = current.isNotEmpty() && (
                pt.isGapBreak || (prevTs != null && (pt.timestampUtcMs - prevTs) > GAP_SPLIT_MS)
                )
            if (needSplit) {
                result.add(current)
                current = mutableListOf()
            }
            current.add(LatLngPair(pt.lat, pt.lng))
            prevTs = pt.timestampUtcMs
        }
        if (current.isNotEmpty()) {
            result.add(current)
        }
        return result
    }
}
