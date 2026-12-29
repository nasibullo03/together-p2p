package dev.together.p2p.location

import dev.together.p2p.map.MapProximityPolicy
import dev.together.p2p.storage.HistoryOwner
import dev.together.p2p.storage.MovementPointEntity
import kotlin.math.roundToInt

enum class HistoryMomentKind {
    TOGETHER,
    MOVING,
    GAP_OFFLINE,
}

data class HistoryMoment(
    val kind: HistoryMomentKind,
    val startTsMs: Long,
    val endTsMs: Long,
    val durationMinutes: Int,
    val labelRu: String,
    val progressAtStart: Float,
)

/**
 * Pure time-based timeline math and key-moment grouping for the redesigned History panel.
 * Ensures replay slider moves linearly in wall-clock time instead of array index.
 */
object HistoryTimelineSummarizer {
    private const val GAP_THRESHOLD_MS = 20 * 60_000L
    private const val MIN_TOGETHER_MOMENT_MS = 5 * 60_000L
    private const val MAX_MOMENTS = 12

    fun timeWindowBounds(sortedPoints: List<MovementPointEntity>): Pair<Long, Long>? {
        if (sortedPoints.isEmpty()) return null
        val start = sortedPoints.first().timestampUtcMs
        val end = sortedPoints.last().timestampUtcMs
        return start to maxOf(end, start + 1_000L)
    }

    fun progressToTimestampMs(sortedPoints: List<MovementPointEntity>, progress: Float): Long? {
        val (start, end) = timeWindowBounds(sortedPoints) ?: return null
        val clamped = progress.coerceIn(0f, 1f)
        return start + ((end - start) * clamped.toDouble()).toLong()
    }

    fun timestampToProgress(sortedPoints: List<MovementPointEntity>, timestampUtcMs: Long): Float {
        val (start, end) = timeWindowBounds(sortedPoints) ?: return 1f
        val span = (end - start).coerceAtLeast(1L).toDouble()
        return ((timestampUtcMs - start).toDouble() / span).toFloat().coerceIn(0f, 1f)
    }

    fun pluralPointsRu(count: Int): String {
        val mod100 = count % 100
        val mod10 = count % 10
        val word = when {
            mod100 in 11..14 -> "точек"
            mod10 == 1 -> "точка"
            mod10 in 2..4 -> "точки"
            else -> "точек"
        }
        return "$count $word"
    }

    fun buildKeyMoments(sortedPoints: List<MovementPointEntity>): List<HistoryMoment> {
        if (sortedPoints.size < 2) return emptyList()
        val moments = mutableListOf<HistoryMoment>()

        // 1. Detect partner+self togetherness spans
        var lastSelf: MovementPointEntity? = null
        var lastPartner: MovementPointEntity? = null
        var togetherStart: Long? = null
        var togetherEnd: Long = 0L

        fun flushTogether() {
            val s = togetherStart ?: return
            val durMs = togetherEnd - s
            if (durMs >= MIN_TOGETHER_MOMENT_MS) {
                val mins = (durMs / 60_000L).toInt().coerceAtLeast(1)
                moments += HistoryMoment(
                    kind = HistoryMomentKind.TOGETHER,
                    startTsMs = s,
                    endTsMs = togetherEnd,
                    durationMinutes = mins,
                    labelRu = "Вместе · ${RomanticStatsCalculator.formatDurationRu(mins)}",
                    progressAtStart = timestampToProgress(sortedPoints, s),
                )
            }
            togetherStart = null
        }

        for (i in sortedPoints.indices) {
            val pt = sortedPoints[i]
            val prevOfSameOwner = if (pt.owner == HistoryOwner.SELF) lastSelf else lastPartner
            if (pt.isGapBreak && prevOfSameOwner != null) {
                val ownerDt = pt.timestampUtcMs - prevOfSameOwner.timestampUtcMs
                val movedFar = GeoMath.distanceMeters(prevOfSameOwner.lat, prevOfSameOwner.lng, pt.lat, pt.lng) >
                    MapProximityPolicy.TOGETHER_DISTANCE_METERS
                if (ownerDt >= GAP_THRESHOLD_MS || movedFar) {
                    flushTogether()
                }
            }
            if (pt.owner == HistoryOwner.SELF) lastSelf = pt else lastPartner = pt
            val s = lastSelf
            val p = lastPartner
            if (s != null && p != null) {
                val tsDiff = kotlin.math.abs(s.timestampUtcMs - p.timestampUtcMs)
                if (tsDiff <= 10 * 60_000L) {
                    val d = GeoMath.distanceMeters(s.lat, s.lng, p.lat, p.lng)
                    if (d <= MapProximityPolicy.TOGETHER_DISTANCE_METERS) {
                        val ts = maxOf(s.timestampUtcMs, p.timestampUtcMs)
                        if (togetherStart == null) {
                            togetherStart = ts
                        }
                        togetherEnd = ts
                    } else {
                        flushTogether()
                    }
                } else {
                    // Defer flush only if the immediate next sample from the other owner pairs with this cluster
                    val nextPt = sortedPoints.getOrNull(i + 1)
                    val nextPairsCluster = nextPt != null &&
                        nextPt.owner != pt.owner &&
                        kotlin.math.abs(nextPt.timestampUtcMs - pt.timestampUtcMs) <= 10 * 60_000L
                    if (!nextPairsCluster) {
                        flushTogether()
                    }
                }
            }
        }
        flushTogether()

        // 2. Detect notable gaps / offline pauses
        var prevTs = sortedPoints.first().timestampUtcMs
        for (i in 1 until sortedPoints.size) {
            val cur = sortedPoints[i]
            val dt = cur.timestampUtcMs - prevTs
            if (cur.isGapBreak || dt >= GAP_THRESHOLD_MS) {
                val mins = (dt / 60_000L).coerceAtLeast(1L).toInt()
                moments += HistoryMoment(
                    kind = HistoryMomentKind.GAP_OFFLINE,
                    startTsMs = prevTs,
                    endTsMs = cur.timestampUtcMs,
                    durationMinutes = mins,
                    labelRu = if (dt >= GAP_THRESHOLD_MS) {
                        "Оффлайн / пауза · ${RomanticStatsCalculator.formatDurationRu(mins)}"
                    } else {
                        "Пауза записи"
                    },
                    progressAtStart = timestampToProgress(sortedPoints, prevTs),
                )
            }
            prevTs = cur.timestampUtcMs
        }

        // 3. Detect longest movement segment if room remains
        var movingStart: MovementPointEntity? = null
        var movingDist = 0.0
        var prevSelf: MovementPointEntity? = null
        fun flushMoving(endPt: MovementPointEntity?) {
            val startPt = movingStart
            if (startPt != null && endPt != null && movingDist >= 300.0) {
                val mins = ((endPt.timestampUtcMs - startPt.timestampUtcMs) / 60_000L).coerceAtLeast(1L).toInt()
                val kmText = if (movingDist >= 1000.0) {
                    String.format(java.util.Locale.US, "%.1f км", movingDist / 1000.0)
                } else {
                    "${movingDist.roundToInt()} м"
                }
                moments += HistoryMoment(
                    kind = HistoryMomentKind.MOVING,
                    startTsMs = startPt.timestampUtcMs,
                    endTsMs = endPt.timestampUtcMs,
                    durationMinutes = mins,
                    labelRu = "В пути · $kmText",
                    progressAtStart = timestampToProgress(sortedPoints, startPt.timestampUtcMs),
                )
            }
            movingStart = null
            movingDist = 0.0
        }

        for (pt in sortedPoints) {
            if (pt.owner != HistoryOwner.SELF) continue
            val prev = prevSelf
            if (prev != null && !pt.isGapBreak && (pt.timestampUtcMs - prev.timestampUtcMs) < GAP_THRESHOLD_MS) {
                val d = GeoMath.distanceMeters(prev.lat, prev.lng, pt.lat, pt.lng)
                if (d >= 40.0) {
                    if (movingStart == null) movingStart = prev
                    movingDist += d
                } else {
                    flushMoving(prev)
                }
            } else {
                flushMoving(prev)
            }
            prevSelf = pt
        }
        flushMoving(prevSelf)

        return moments
            .sortedByDescending { it.startTsMs }
            .take(MAX_MOMENTS)
    }
}
