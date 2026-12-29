package dev.together.p2p.location

import android.content.Context
import android.location.Location
import dev.together.p2p.diagnostics.DiagnosticComponent
import dev.together.p2p.diagnostics.DiagnosticEventId
import dev.together.p2p.diagnostics.DiagnosticLevel
import dev.together.p2p.diagnostics.DiagnosticLogger
import dev.together.p2p.diagnostics.DiagnosticPrivacyFilter
import dev.together.p2p.diagnostics.DiagnosticResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Single process-wide location engine shared by the foreground service, UI map,
 * and offline history recorder. Deduplicates LocationManager registrations and
 * applies accuracy/teleport arbitration plus Kalman smoothing.
 */
class SharedLocationEngine(
    context: Context,
    private val diagnosticLogger: DiagnosticLogger? = null,
) {
    private val appContext = context.applicationContext
    private val arbitrator = LocationArbitrator()
    private val kalman = LocationKalmanFilter()
    private val listeners = CopyOnWriteArrayList<(SmoothedFix) -> Unit>()

    @Volatile
    private var activeLocationStateLabel: String = "TRACKING"

    private val _latestFix = MutableStateFlow<SmoothedFix?>(null)
    val latestFix: StateFlow<SmoothedFix?> = _latestFix.asStateFlow()

    private val tracker = SystemLocationTracker(
        context = appContext,
        onLocation = { rawLoc -> processLocation(rawLoc) },
        onProviderError = { provider, reason ->
            diagnosticLogger?.record(
                level = DiagnosticLevel.WARN,
                component = DiagnosticComponent.LOCATION,
                eventId = DiagnosticEventId.LOCATION_PROVIDER_ERROR,
                operation = "PROVIDER_REQUEST",
                result = DiagnosticResult.FAILURE,
                errorCode = DiagnosticPrivacyFilter.sanitizeToken(provider),
                safeDetail = reason,
            )
        },
    )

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

    fun setTrackingModeLabel(label: String) {
        activeLocationStateLabel = label
        diagnosticLogger?.updateStates(locationState = label)
    }

    fun stopTracking() {
        tracker.stop()
        if (activeLocationStateLabel != "PAUSED") {
            diagnosticLogger?.updateStates(locationState = "STOPPED")
        }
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

    fun requestOneShotFreshFix(
        timeoutMs: Long = 10_000L,
        notifyListeners: Boolean = false,
        onComplete: (SmoothedFix?) -> Unit,
    ) {
        tracker.requestOneShotFix(timeoutMs = timeoutMs) { rawLoc ->
            val smoothed = rawLoc?.let { processLocation(it, notifyListeners = notifyListeners) }
            onComplete(smoothed)
        }
    }

    fun seedFromLastKnownIfEmpty(notifyListeners: Boolean = true): SmoothedFix? {
        val current = _latestFix.value
        if (current != null) return current
        val cached = tracker.getBestLastKnownLocation() ?: return null
        return processLocation(cached, notifyListeners = notifyListeners)
    }

    fun processLocation(location: Location, notifyListeners: Boolean = true): SmoothedFix? {
        val sample = location.toRawSample()
        val accepted = arbitrator.evaluate(sample) ?: return null
        val smoothed = kalman.update(accepted)
        _latestFix.value = smoothed
        diagnosticLogger?.updateStates(
            locationState = activeLocationStateLabel,
        )
        diagnosticLogger?.record(
            level = DiagnosticLevel.INFO,
            component = DiagnosticComponent.LOCATION,
            eventId = DiagnosticEventId.LOCATION_FIX_UPDATED,
            operation = "KALMAN_SMOOTH",
            result = DiagnosticResult.SUCCESS,
            safeDetail = "provider=${DiagnosticPrivacyFilter.sanitizeToken(accepted.provider)} accuracy=${DiagnosticPrivacyFilter.formatAccuracyBand(smoothed.accuracyMeters)}",
        )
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
            accuracyMeters = if (hasAccuracy() && accuracy.isFinite()) accuracy else 50f,
            speedMps = if (hasSpeed() && speed.isFinite()) speed else 0f,
            bearingDeg = if (hasBearing() && bearing.isFinite()) bearing else 0f,
            elapsedRealtimeNanos = elapsedRealtimeNanos,
            timeUtcMs = time,
            provider = provider ?: "unknown",
        )
    }
}
