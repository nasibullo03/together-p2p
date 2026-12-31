package dev.together.p2p.location

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Shared spherical earth distance and bearing utilities. */
object GeoMath {
    private const val EARTH_RADIUS_METERS = 6_371_000.0

    fun distanceMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLng = Math.toRadians(lng2 - lng1)
        val rLat1 = Math.toRadians(lat1)
        val rLat2 = Math.toRadians(lat2)
        val a = sin(dLat / 2.0).pow(2.0) +
            cos(rLat1) * cos(rLat2) * sin(dLng / 2.0).pow(2.0)
        return 2.0 * EARTH_RADIUS_METERS * atan2(sqrt(a), sqrt(max(0.0, 1.0 - a)))
    }

    fun bearingDegrees(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Float {
        val rLat1 = Math.toRadians(lat1)
        val rLat2 = Math.toRadians(lat2)
        val dLng = Math.toRadians(lng2 - lng1)
        val y = sin(dLng) * cos(rLat2)
        val x = cos(rLat1) * sin(rLat2) - sin(rLat1) * cos(rLat2) * cos(dLng)
        val deg = Math.toDegrees(atan2(y, x)).toFloat()
        return ((deg % 360f) + 360f) % 360f
    }

    fun angularDiffDegrees(a: Float, b: Float): Float {
        val diff = ((b - a + 540f) % 360f) - 180f
        return kotlin.math.abs(diff)
    }

    fun normalizeAngleDeg(deg: Double): Float = (((deg % 360.0) + 360.0) % 360.0).toFloat()
}

data class RawLocationSample(
    val lat: Double,
    val lng: Double,
    val accuracyMeters: Float,
    val speedMps: Float,
    val bearingDeg: Float,
    val elapsedRealtimeNanos: Long,
    val timeUtcMs: Long,
    val provider: String,
)

/**
 * Filters raw Android Location samples across GPS and Network providers:
 * rejects malformed coordinates, prevents coarse cell/Wi-Fi fixes from overriding
 * fresh accurate GPS fixes, and requires two consistent samples before accepting
 * impossible teleport speeds.
 */
class LocationArbitrator {
    private var lastAccepted: RawLocationSample? = null
    private var pendingOutlier: RawLocationSample? = null

    @Synchronized
    fun reset() {
        lastAccepted = null
        pendingOutlier = null
    }

    @Synchronized
    fun evaluate(candidate: RawLocationSample, nowUtcMs: Long = System.currentTimeMillis()): RawLocationSample? {
        if (!isValidSample(candidate)) return null
        val prev = lastAccepted
        if (prev == null) {
            if (candidate.accuracyMeters > minOf(MAX_INITIAL_ACCURACY_METERS, 250f)) return null
            lastAccepted = candidate
            pendingOutlier = null
            return candidate
        }

        val dtSec = elapsedSecondsBetween(prev, candidate)
        // Reject seriously out-of-order fixes or stale cached fixes when we already hold a fresh fix
        if (dtSec < -5.0) return null
        if (nowUtcMs - candidate.timeUtcMs > 300_000L && nowUtcMs - prev.timeUtcMs < 60_000L) return null

        val isGps = candidate.provider.equals("gps", ignoreCase = true)
        val isCoarse = !isGps

        // Allow a fresh crisp GPS lock to cleanly replace a noisy initial/coarse seed
        if (prev.accuracyMeters >= 45f && candidate.accuracyMeters <= 25f &&
            (isGps || candidate.accuracyMeters * 2.5f <= prev.accuracyMeters)
        ) {
            val jumpDist = GeoMath.distanceMeters(prev.lat, prev.lng, candidate.lat, candidate.lng)
            if (jumpDist <= max(1_500.0, prev.accuracyMeters * 3.0) || dtSec >= 5.0) {
                lastAccepted = candidate
                pendingOutlier = null
                return candidate
            }
        }

        // Do not allow coarse network/fused jumps to contaminate a recent accurate fix
        if (prev.provider.equals("gps", ignoreCase = true) && dtSec < 180.0) {
            if (isCoarse && candidate.accuracyMeters > max(35f, prev.accuracyMeters * 2.5f)) {
                return null
            }
        } else if (prev.accuracyMeters <= 35f && dtSec < 180.0) {
            if (isCoarse && candidate.accuracyMeters > max(50f, prev.accuracyMeters * 2.5f)) {
                return null
            }
        }
        if (candidate.accuracyMeters > max(120f, prev.accuracyMeters * 3.5f) && dtSec < 300.0) {
            return null
        }

        val distMeters = GeoMath.distanceMeters(prev.lat, prev.lng, candidate.lat, candidate.lng)
        val effectiveDt = max(0.5, dtSec)
        val maxReasonableSlack = minOf(120f, candidate.accuracyMeters + prev.accuracyMeters)
        val impliedSpeed = max(0.0, distMeters - maxReasonableSlack) / effectiveDt

        val isFastTeleport = distMeters > 200.0 && impliedSpeed > MAX_PLAUSIBLE_SPEED_MPS
        val hasTrustedGpsMotion = isGps && candidate.accuracyMeters <= 18f &&
            dtSec >= 10.0 && impliedSpeed <= 18.0 && (candidate.speedMps > 0.5f || distMeters > 250.0)
        val isMediumSuspiciousJump = !hasTrustedGpsMotion &&
            distMeters > max(45.0, (prev.accuracyMeters + candidate.accuracyMeters) * 1.15) &&
            (isCoarse || candidate.accuracyMeters > 24f || (distMeters <= 250.0 && dtSec < 25.0 && impliedSpeed > 6.0 && candidate.speedMps <= 0.3f))

        if (isFastTeleport || isMediumSuspiciousJump) {
            val pending = pendingOutlier
            val rawPendingDt = pending?.let { elapsedSecondsBetween(it, candidate) } ?: -1.0
            if (pending != null && rawPendingDt in 0.25..120.0) {
                val distFromPending = GeoMath.distanceMeters(pending.lat, pending.lng, candidate.lat, candidate.lng)
                val speedBound = if (isFastTeleport) MAX_PLAUSIBLE_SPEED_MPS else 18.0
                val slackBound = minOf(90f, candidate.accuracyMeters + pending.accuracyMeters) + 45.0
                val maxMoveFromPending = rawPendingDt * speedBound + slackBound
                if (distFromPending <= maxMoveFromPending) {
                    lastAccepted = candidate
                    pendingOutlier = null
                    return candidate
                }
            }
            pendingOutlier = candidate
            return null
        }

        pendingOutlier = null
        lastAccepted = candidate
        return candidate
    }

    private fun elapsedSecondsBetween(older: RawLocationSample, newer: RawLocationSample): Double {
        if (older.elapsedRealtimeNanos > 0L && newer.elapsedRealtimeNanos > 0L) {
            return (newer.elapsedRealtimeNanos - older.elapsedRealtimeNanos) / 1_000_000_000.0
        }
        return (newer.timeUtcMs - older.timeUtcMs) / 1_000.0
    }

    companion object {
        private const val MAX_INITIAL_ACCURACY_METERS = 1500f
        private const val MAX_PLAUSIBLE_SPEED_MPS = 65.0

        fun isValidSample(sample: RawLocationSample): Boolean {
            if (sample.lat.isNaN() || sample.lng.isNaN()) return false
            if (sample.lat !in -90.0..90.0 || sample.lng !in -180.0..180.0) return false
            if (sample.lat == 0.0 && sample.lng == 0.0) return false
            if (!sample.accuracyMeters.isFinite() || sample.accuracyMeters <= 0f || sample.accuracyMeters > MAX_INITIAL_ACCURACY_METERS) {
                return false
            }
            if (!sample.speedMps.isFinite() || !sample.bearingDeg.isFinite()) {
                return false
            }
            return true
        }

        fun pickBest(
            samples: List<RawLocationSample>,
            nowElapsedNanos: Long,
            nowUtcMs: Long,
        ): RawLocationSample? {
            return samples
                .asSequence()
                .filter(::isValidSample)
                .minByOrNull { sample ->
                    val ageMs = when {
                        sample.elapsedRealtimeNanos > 0L && nowElapsedNanos >= sample.elapsedRealtimeNanos ->
                            (nowElapsedNanos - sample.elapsedRealtimeNanos) / 1_000_000L
                        sample.timeUtcMs > 0L && nowUtcMs >= sample.timeUtcMs ->
                            nowUtcMs - sample.timeUtcMs
                        else -> 0L
                    }.coerceAtMost(24L * 3600_000L)
                    val agePenalty = (ageMs / 1_000.0) * 1.8
                    val providerPenalty = if (sample.provider.equals("gps", ignoreCase = true)) 0.0 else 25.0
                    sample.accuracyMeters.toDouble() + agePenalty + providerPenalty
                }
        }
    }
}
