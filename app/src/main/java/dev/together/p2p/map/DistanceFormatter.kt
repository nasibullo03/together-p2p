package dev.together.p2p.map

import java.util.Locale
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

object DistanceFormatter {
    private const val EARTH_RADIUS_M = 6_371_000.0

    fun haversineMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLng = Math.toRadians(lng2 - lng1)
        val a = sin(dLat / 2).pow(2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLng / 2).pow(2)
        val c = 2 * atan2(sqrt(a), sqrt(1 - a))
        return EARTH_RADIUS_M * c
    }

    fun formatDistance(meters: Double): String {
        if (meters < 1_000.0) {
            return "${meters.roundToInt()} м"
        }
        val km = meters / 1_000.0
        return String.format(Locale.US, "%.1f км", km)
    }

    fun formatRelativeAge(lastSeenUtcMs: Long, nowUtcMs: Long = System.currentTimeMillis()): String {
        if (lastSeenUtcMs <= 0L) return "нет данных"
        val diffSec = ((nowUtcMs - lastSeenUtcMs) / 1000L).coerceAtLeast(0L)
        return when {
            diffSec < 45L -> "только что"
            diffSec < 3600L -> "${diffSec / 60L} мин назад"
            diffSec < 86_400L -> "${diffSec / 3600L} ч назад"
            else -> "${diffSec / 86_400L} дн назад"
        }
    }
}
