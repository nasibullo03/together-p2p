package dev.together.p2p.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.GnssStatus
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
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
    private val locationManager = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
    private val arbitrator = LocationArbitrator()
    private val kalman = LocationKalmanFilter()
    private val listeners = CopyOnWriteArrayList<(SmoothedFix) -> Unit>()

    @Volatile
    private var activeLocationStateLabel: String = "TRACKING"

    @Volatile
    private var hasMotionSensor: Boolean = false

    @Volatile
    private var trackingStartedUtcMs: Long = 0L

    @Volatile
    private var lastMotionUtcMs: Long = 0L

    @Volatile
    private var lastGnssUsedInFixCount: Int = 0

    @Volatile
    private var lastGnssStatusUtcMs: Long = 0L

    @Volatile
    private var gnssRegistered: Boolean = false

    @Volatile
    private var lastAcceptedProvider: String? = null

    private val gnssCallback = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(status: GnssStatus) {
            var used = 0
            for (i in 0 until status.satelliteCount) {
                if (status.usedInFix(i)) used++
            }
            lastGnssUsedInFixCount = used
            lastGnssStatusUtcMs = System.currentTimeMillis()
        }

        override fun onStopped() {
            lastGnssUsedInFixCount = 0
        }
    }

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

    fun setHasMotionSensor(supported: Boolean) {
        hasMotionSensor = supported
    }

    fun notifySignificantMotion(nowUtcMs: Long = System.currentTimeMillis()) {
        hasMotionSensor = true
        lastMotionUtcMs = nowUtcMs
    }

    private fun isStationaryHint(nowUtcMs: Long = System.currentTimeMillis()): Boolean {
        if (!hasMotionSensor || trackingStartedUtcMs <= 0L) return false
        val refMs = if (lastMotionUtcMs > 0L) lastMotionUtcMs else trackingStartedUtcMs
        val currentSpeed = _latestFix.value?.speedMps ?: 0f
        return (nowUtcMs - refMs) > 90_000L && currentSpeed <= 0.35f
    }

    @SuppressLint("MissingPermission")
    private fun ensureGnssRegistered() {
        if (gnssRegistered) return
        val lm = locationManager ?: return
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                lm.registerGnssStatusCallback(appContext.mainExecutor, gnssCallback)
            } else {
                @Suppress("DEPRECATION")
                lm.registerGnssStatusCallback(gnssCallback, Handler(Looper.getMainLooper()))
            }
            gnssRegistered = true
        }
    }

    private fun unregisterGnss() {
        if (!gnssRegistered) return
        val lm = locationManager ?: return
        runCatching { lm.unregisterGnssStatusCallback(gnssCallback) }
        gnssRegistered = false
        lastGnssUsedInFixCount = 0
    }

    fun addFixListener(listener: (SmoothedFix) -> Unit): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener) }
    }

    fun ensureStarted(intervalMs: Long, minDistanceM: Float) {
        if (trackingStartedUtcMs == 0L) {
            trackingStartedUtcMs = System.currentTimeMillis()
        }
        seedFromLastKnownIfEmpty()
        ensureGnssRegistered()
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
        unregisterGnss()
        trackingStartedUtcMs = 0L
        if (activeLocationStateLabel != "PAUSED") {
            diagnosticLogger?.updateStates(locationState = "STOPPED")
        }
    }

    fun requestFreshFix(
        notifyListeners: Boolean = true,
        onReady: ((SmoothedFix) -> Unit)? = null,
    ) {
        val current = _latestFix.value
        val now = System.currentTimeMillis()
        if (current != null &&
            lastAcceptedProvider.equals(LocationManager.GPS_PROVIDER, ignoreCase = true) &&
            current.accuracyMeters <= 25f &&
            (now - current.timestampUtcMs) < 25_000L
        ) {
            onReady?.invoke(current)
            return
        }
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
        val now = System.currentTimeMillis()
        val isGps = location.provider.equals(LocationManager.GPS_PROVIDER, ignoreCase = true)
        val current = _latestFix.value
        val hasGnssLock = (now - lastGnssStatusUtcMs) < 20_000L && lastGnssUsedInFixCount >= 4
        if (!isGps && hasGnssLock && current != null && (now - current.timestampUtcMs) < 45_000L) {
            return null
        }

        val sample = location.toRawSample()
        val accepted = arbitrator.evaluate(sample, nowUtcMs = now) ?: return null
        lastAcceptedProvider = accepted.provider
        val hasRealSpeed = location.hasSpeed() && location.speed.isFinite()
        val smoothed = kalman.update(
            sample = accepted,
            nowUtcMs = now,
            hasRealSpeed = hasRealSpeed,
            stationaryHint = isStationaryHint(now),
        )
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
