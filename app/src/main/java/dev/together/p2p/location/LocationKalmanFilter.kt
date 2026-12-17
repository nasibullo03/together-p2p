package dev.together.p2p.location

import dev.together.p2p.protocol.ActivityState
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

data class SmoothedFix(
    val lat: Double,
    val lng: Double,
    val accuracyMeters: Float,
    val speedMps: Float,
    val bearingDeg: Float,
    val activityState: ActivityState,
    val timestampUtcMs: Long,
    val elapsedRealtimeNanos: Long,
)

/**
 * 2D accuracy-weighted Kalman smoother in coordinate space with motion-adaptive
 * process variance and circular EMA bearing smoothing. Preserves original fix
 * timestamps rather than stamping cached locations with wall-clock `now`.
 */
class LocationKalmanFilter {
    private var initialized = false
    private var lat = 0.0
    private var lng = 0.0
    private var varianceM2 = 0.0
    private var lastElapsedNanos = 0L
    private var lastFixUtcMs = 0L
    private var smoothedSpeedMps = 0f
    private var bearSin = 0.0
    private var bearCos = 1.0
    private var hasBearing = false

    @Synchronized
    fun reset() {
        initialized = false
        varianceM2 = 0.0
        lastElapsedNanos = 0L
        lastFixUtcMs = 0L
        smoothedSpeedMps = 0f
        hasBearing = false
    }

    @Synchronized
    fun update(sample: RawLocationSample, nowUtcMs: Long = System.currentTimeMillis()): SmoothedFix {
        val fixUtcMs = resolveFixTimestamp(sample.timeUtcMs, nowUtcMs)
        val clampedAcc = sample.accuracyMeters.coerceIn(3f, 500f)

        if (!initialized) {
            initializeState(sample, clampedAcc, fixUtcMs)
            return currentSnapshot(sample, fixUtcMs)
        }

        val dtSec = resolveDtSeconds(sample, fixUtcMs)
        if (dtSec > 300.0) {
            initializeState(sample, clampedAcc, fixUtcMs)
            return currentSnapshot(sample, fixUtcMs)
        }

        val distFromEstimate = GeoMath.distanceMeters(lat, lng, sample.lat, sample.lng)
        val impliedSpeed = (distFromEstimate / max(0.5, dtSec)).toFloat().coerceAtMost(45f)
        val observedSpeed = if (sample.speedMps > 0.25f) sample.speedMps.coerceAtMost(50f) else impliedSpeed

        // Boost process noise when user genuinely accelerates past current uncertainty radius
        val baseNoiseMps = when {
            observedSpeed >= 4.0f -> observedSpeed.coerceAtMost(28f)
            observedSpeed >= 0.9f -> 2.2f
            distFromEstimate > max(20.0, 2.5 * sqrt(varianceM2)) && clampedAcc <= 20f -> 3.0f
            else -> 0.5f
        }
        val predictedVariance = varianceM2 + dtSec * baseNoiseMps * baseNoiseMps
        val measurementVariance = clampedAcc.toDouble() * clampedAcc.toDouble()
        val gain = (predictedVariance / (predictedVariance + measurementVariance)).coerceIn(0.05, 1.0)

        val prevLat = lat
        val prevLng = lng
        lat = prevLat + gain * (sample.lat - prevLat)
        lng = prevLng + gain * (sample.lng - prevLng)
        varianceM2 = ((1.0 - gain) * predictedVariance).coerceAtLeast(9.0)

        val prevElapsedNanos = lastElapsedNanos
        if (sample.elapsedRealtimeNanos > prevElapsedNanos || prevElapsedNanos <= 0L) {
            lastElapsedNanos = sample.elapsedRealtimeNanos
        }
        if (fixUtcMs >= lastFixUtcMs) {
            lastFixUtcMs = fixUtcMs
        }

        val smoothedStepSpeed = (GeoMath.distanceMeters(prevLat, prevLng, lat, lng) / max(0.5, dtSec)).toFloat()
        val rawSpeed = if (sample.speedMps > 0.2f) sample.speedMps else smoothedStepSpeed
        smoothedSpeedMps = smoothedSpeedMps * 0.55f + rawSpeed.coerceAtMost(50f) * 0.45f

        val candidateBearing = when {
            sample.bearingDeg != 0f && observedSpeed >= 0.6f -> sample.bearingDeg
            GeoMath.distanceMeters(prevLat, prevLng, lat, lng) >= 4.0 ->
                GeoMath.bearingDegrees(prevLat, prevLng, lat, lng)
            else -> null
        }
        if (candidateBearing != null) {
            val rad = Math.toRadians(candidateBearing.toDouble())
            if (!hasBearing) {
                bearSin = sin(rad)
                bearCos = cos(rad)
                hasBearing = true
            } else {
                bearSin = bearSin * 0.65 + sin(rad) * 0.35
                bearCos = bearCos * 0.65 + cos(rad) * 0.35
            }
        }

        return currentSnapshot(sample, fixUtcMs)
    }

    private fun initializeState(sample: RawLocationSample, clampedAcc: Float, fixUtcMs: Long) {
        initialized = true
        lat = sample.lat
        lng = sample.lng
        varianceM2 = clampedAcc.toDouble() * clampedAcc.toDouble()
        val prevElapsedNanos = lastElapsedNanos
        if (sample.elapsedRealtimeNanos > prevElapsedNanos || prevElapsedNanos <= 0L) {
            lastElapsedNanos = sample.elapsedRealtimeNanos
        }
        if (fixUtcMs >= lastFixUtcMs) {
            lastFixUtcMs = fixUtcMs
        }
        smoothedSpeedMps = if (fixUtcMs < System.currentTimeMillis() - 60_000L) 0f else sample.speedMps.coerceIn(0f, 50f)
        if (sample.bearingDeg != 0f) {
            val rad = Math.toRadians(sample.bearingDeg.toDouble())
            bearSin = sin(rad)
            bearCos = cos(rad)
            hasBearing = true
        } else {
            bearSin = 0.0
            bearCos = 1.0
            hasBearing = false
        }
    }

    private fun currentSnapshot(sample: RawLocationSample, fixUtcMs: Long): SmoothedFix {
        val bearingOut = if (hasBearing) {
            GeoMath.normalizeAngleDeg(Math.toDegrees(atan2(bearSin, bearCos)))
        } else {
            sample.bearingDeg
        }
        val state = when {
            smoothedSpeedMps >= 3.3f -> ActivityState.MOVING
            smoothedSpeedMps >= 0.65f -> ActivityState.WALKING
            else -> ActivityState.STILL
        }
        val estAccuracy = sqrt(varianceM2).toFloat().coerceIn(3f, 500f)
        return SmoothedFix(
            lat = lat,
            lng = lng,
            accuracyMeters = estAccuracy,
            speedMps = smoothedSpeedMps,
            bearingDeg = bearingOut,
            activityState = state,
            timestampUtcMs = fixUtcMs,
            elapsedRealtimeNanos = sample.elapsedRealtimeNanos,
        )
    }

    private fun resolveDtSeconds(sample: RawLocationSample, fixUtcMs: Long): Double {
        if (sample.elapsedRealtimeNanos > 0L && lastElapsedNanos > 0L && sample.elapsedRealtimeNanos > lastElapsedNanos) {
            return (sample.elapsedRealtimeNanos - lastElapsedNanos) / 1_000_000_000.0
        }
        return ((fixUtcMs - lastFixUtcMs) / 1_000.0).coerceAtLeast(0.1)
    }

    private fun resolveFixTimestamp(fixTimeUtcMs: Long, nowUtcMs: Long): Long {
        if (fixTimeUtcMs <= 0L) return nowUtcMs
        if (fixTimeUtcMs > nowUtcMs + 60_000L) return nowUtcMs
        return fixTimeUtcMs
    }
}
