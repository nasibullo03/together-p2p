package dev.together.p2p.location

import android.content.Context
import android.location.Location
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Single process-wide location engine shared by the foreground service, UI map,
 * and offline history recorder. Deduplicates LocationManager registrations and
 * applies accuracy/teleport arbitration plus Kalman smoothing.
 */
class SharedLocationEngine(context: Context) {
    private val appContext = context.applicationContext
    private val arbitrator = LocationArbitrator()
    private val kalman = LocationKalmanFilter()
    private val listeners = CopyOnWriteArrayList<(SmoothedFix) -> Unit>()

    private val _latestFix = MutableStateFlow<SmoothedFix?>(null)
    val latestFix: StateFlow<SmoothedFix?> = _latestFix.asStateFlow()

    private val tracker = SystemLocationTracker(appContext) { rawLoc ->
        processLocation(rawLoc)
    }

    fun addFixListener(listener: (SmoothedFix) -> Unit): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener) }
    }

    fun ensureStarted(intervalMs: Long, minDistanceM: Float) {
        seedFromLastKnownIfEmpty()
        tracker.start(intervalMs, minDistanceM)
    }

    fun setPollProfile(intervalMs: Long, minDistanceM: Float) {
        tracker.start(intervalMs, minDistanceM)
    }

    fun stopTracking() {
        tracker.stop()
    }

    fun requestFreshFix(
        notifyListeners: Boolean = true,
        onReady: ((SmoothedFix) -> Unit)? = null,
    ) {
        tracker.requestFreshFix { rawLoc ->
            val smoothed = processLocation(rawLoc, notifyListeners = notifyListeners)
            if (smoothed != null) {
                onReady?.invoke(smoothed)
            }
        }
    }

    fun seedFromLastKnownIfEmpty(): SmoothedFix? {
        val current = _latestFix.value
        if (current != null) return current
        val cached = tracker.getBestLastKnownLocation() ?: return null
        return processLocation(cached)
    }

    fun processLocation(location: Location, notifyListeners: Boolean = true): SmoothedFix? {
        val sample = location.toRawSample()
        val accepted = arbitrator.evaluate(sample) ?: return null
        val smoothed = kalman.update(accepted)
        _latestFix.value = smoothed
        if (notifyListeners) {
            listeners.forEach { cb -> runCatching { cb(smoothed) } }
        }
        return smoothed
    }

    fun readBatterySnapshot(): BatterySnapshot = tracker.readBatterySnapshot()

    fun reset() {
        stopTracking()
        arbitrator.reset()
        kalman.reset()
        _latestFix.value = null
    }

    companion object {
        fun Location.toRawSample(): RawLocationSample = RawLocationSample(
            lat = latitude,
            lng = longitude,
            accuracyMeters = if (hasAccuracy()) accuracy else 50f,
            speedMps = if (hasSpeed()) speed else 0f,
            bearingDeg = if (hasBearing()) bearing else 0f,
            elapsedRealtimeNanos = elapsedRealtimeNanos,
            timeUtcMs = time,
            provider = provider ?: "unknown",
        )
    }
}
