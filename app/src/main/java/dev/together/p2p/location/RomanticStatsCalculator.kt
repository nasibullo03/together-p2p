package dev.together.p2p.location

import dev.together.p2p.map.MapProximityPolicy
import dev.together.p2p.storage.HistoryOwner
import dev.together.p2p.storage.MovementPointEntity
import java.time.LocalDate
import kotlin.math.roundToLong

data class RomanticDaySummary(
    val togetherMinutes: Int,
    val selfDistanceMeters: Double,
    val partnerDistanceMeters: Double,
)

/**
 * Pure local domain calculations for romantic milestones ("Together N days") and
 * daily time-together / distance-walked stats computed strictly from local Room history.
 */
object RomanticStatsCalculator {
    private const val MIN_LEG_METERS = 5.0
    private const val MAX_LEG_METERS = 15_000.0
    private const val MAX_STEP_GAP_MS = 20 * 60_000L
    private const val MAX_STATIONARY_DWELL_METERS = 150.0
    private const val MAX_STATIONARY_DWELL_MS = 4 * 3_600_000L

    fun calculateRelationshipDays(
        startEpochDay: Long?,
        todayEpochDay: Long = LocalDate.now().toEpochDay(),
    ): Long? {
        if (startEpochDay == null || startEpochDay > todayEpochDay) return null
        return (todayEpochDay - startEpochDay) + 1L
    }

    fun calculateSummary(points: List<MovementPointEntity>): RomanticDaySummary {
        if (points.isEmpty()) {
            return RomanticDaySummary(0, 0.0, 0.0)
        }
        val selfPts = points.filter { it.owner == HistoryOwner.SELF }.sortedBy { it.timestampUtcMs }
        val partnerPts = points.filter { it.owner == HistoryOwner.PARTNER }.sortedBy { it.timestampUtcMs }

        val selfDist = computeWalkDistanceMeters(selfPts)
        val partnerDist = computeWalkDistanceMeters(partnerPts)
        val togetherMin = computeTogetherMinutes(selfPts, partnerPts)

        return RomanticDaySummary(
            togetherMinutes = togetherMin,
            selfDistanceMeters = selfDist,
            partnerDistanceMeters = partnerDist,
        )
    }

    private fun computeWalkDistanceMeters(sorted: List<MovementPointEntity>): Double {
        if (sorted.size < 2) return 0.0
        var total = 0.0
        for (i in 1 until sorted.size) {
            val prev = sorted[i - 1]
            val cur = sorted[i]
            if (cur.isGapBreak) continue
            val dt = cur.timestampUtcMs - prev.timestampUtcMs
            if (dt <= 0L || dt > MAX_STEP_GAP_MS) continue
            val d = GeoMath.distanceMeters(prev.lat, prev.lng, cur.lat, cur.lng)
            if (d in MIN_LEG_METERS..MAX_LEG_METERS) {
                total += d
            }
        }
        return total
    }

    private fun computeTogetherMinutes(
        selfPts: List<MovementPointEntity>,
        partnerPts: List<MovementPointEntity>,
    ): Int {
        if (selfPts.isEmpty() || partnerPts.isEmpty()) return 0
        val timeline = (selfPts.map { it.timestampUtcMs } + partnerPts.map { it.timestampUtcMs })
            .distinct()
            .sorted()
        if (timeline.size < 2) return 0

        var sIdx = 0
        var pIdx = 0
        var totalTogetherMs = 0.0

        for (i in 0 until timeline.lastIndex) {
            val tA = timeline[i]
            val tB = timeline[i + 1]
            val dt = tB - tA
            while (sIdx + 1 < selfPts.size && selfPts[sIdx + 1].timestampUtcMs <= tA) sIdx++
            while (pIdx + 1 < partnerPts.size && partnerPts[pIdx + 1].timestampUtcMs <= tA) pIdx++

            if (dt <= 0L || dt > MAX_STATIONARY_DWELL_MS) continue
            if (!hasContinuousSegment(selfPts, sIdx, tA, tB) || !hasContinuousSegment(partnerPts, pIdx, tA, tB)) {
                continue
            }

            val s0 = selfPts[sIdx]
            val s1 = selfPts[sIdx + 1]
            val p0 = partnerPts[pIdx]
            val p1 = partnerPts[pIdx + 1]

            // Subdivide longer intervals so synchronous/asynchronous walks or mid-segment departures integrate smoothly.
            val steps = ((dt / 60_000L).toInt()).coerceIn(1, 12)
            val sliceMs = dt.toDouble() / steps.toDouble()
            for (step in 0 until steps) {
                val tSample = tA + (step + 0.5) * sliceMs
                val (sLat, sLng) = interpolateAt(s0, s1, tSample)
                val (pLat, pLng) = interpolateAt(p0, p1, tSample)
                if (GeoMath.distanceMeters(sLat, sLng, pLat, pLng) <= MapProximityPolicy.TOGETHER_DISTANCE_METERS) {
                    totalTogetherMs += sliceMs
                }
            }
        }
        return (totalTogetherMs / 60_000.0).roundToLong().toInt()
    }

    private fun hasContinuousSegment(
        pts: List<MovementPointEntity>,
        idx: Int,
        tA: Long,
        tB: Long,
    ): Boolean {
        if (idx !in pts.indices || idx + 1 >= pts.size) return false
        val a = pts[idx]
        val b = pts[idx + 1]
        if (a.timestampUtcMs > tA || b.timestampUtcMs < tB) return false
        if (b.isGapBreak) return false
        val segDt = b.timestampUtcMs - a.timestampUtcMs
        if (segDt <= 0L) return false
        if (segDt <= MAX_STEP_GAP_MS) return true
        val segDist = GeoMath.distanceMeters(a.lat, a.lng, b.lat, b.lng)
        return segDist <= MAX_STATIONARY_DWELL_METERS && segDt <= MAX_STATIONARY_DWELL_MS
    }

    private fun interpolateAt(
        a: MovementPointEntity,
        b: MovementPointEntity,
        tSample: Double,
    ): Pair<Double, Double> {
        val dt = (b.timestampUtcMs - a.timestampUtcMs).toDouble()
        if (dt <= 0.0) return a.lat to a.lng
        val alpha = ((tSample - a.timestampUtcMs.toDouble()) / dt).coerceIn(0.0, 1.0)
        return (a.lat + (b.lat - a.lat) * alpha) to (a.lng + (b.lng - a.lng) * alpha)
    }

    fun formatDurationRu(minutes: Int): String = when {
        minutes <= 0 -> "0 мин"
        minutes < 60 -> "$minutes мин"
        else -> {
            val h = minutes / 60
            val m = minutes % 60
            if (m == 0) "$h ч" else "$h ч $m мин"
        }
    }
}
