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
        val timeline = (selfPts + partnerPts).sortedBy { it.timestampUtcMs }
        var lastSelf: MovementPointEntity? = null
        var lastPartner: MovementPointEntity? = null
        var prevTs: Long? = null
        var totalTogetherMs = 0L

        for (pt in timeline) {
            val sBefore = lastSelf
            val pBefore = lastPartner
            val dt = prevTs?.let { pt.timestampUtcMs - it } ?: 0L

            if (pt.owner == HistoryOwner.SELF) {
                lastSelf = if (pt.isGapBreak) null else pt
            } else {
                lastPartner = if (pt.isGapBreak) null else pt
            }

            val sAfter = lastSelf
            val pAfter = lastPartner
            val wereBothNearBefore = sBefore != null && pBefore != null &&
                prevTs != null &&
                (prevTs - sBefore.timestampUtcMs) <= MAX_STEP_GAP_MS &&
                (prevTs - pBefore.timestampUtcMs) <= MAX_STEP_GAP_MS &&
                GeoMath.distanceMeters(sBefore.lat, sBefore.lng, pBefore.lat, pBefore.lng) <= MapProximityPolicy.TOGETHER_DISTANCE_METERS

            val stillNearAfter = sAfter != null && pAfter != null &&
                GeoMath.distanceMeters(sAfter.lat, sAfter.lng, pAfter.lat, pAfter.lng) <= MapProximityPolicy.TOGETHER_DISTANCE_METERS

            if (wereBothNearBefore && stillNearAfter && dt in 1L..MAX_STEP_GAP_MS) {
                totalTogetherMs += dt
            }
            prevTs = if (pt.isGapBreak) null else pt.timestampUtcMs
        }
        return (totalTogetherMs / 60_000.0).roundToLong().toInt()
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
