package dev.together.p2p.location

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import dev.together.p2p.diagnostics.DiagnosticPrivacyFilter
import dev.together.p2p.location.SharedLocationEngine.Companion.toRawSample
import dev.together.p2p.protocol.ActivityState
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class BatterySnapshot(
    val levelPct: Int?,
    val isCharging: Boolean,
)

/**
 * Wraps Android's framework LocationManager (no Google Play Services).
 * Supports multi-provider updates, API 29 single-update fallback,
 * CancellationSignal cancellation of overlapping active pings, and
 * accuracy/freshness-ranked last-known lookup via `LocationArbitrator`.
 */
class SystemLocationTracker(
    private val context: Context,
    private val onLocation: (Location) -> Unit,
    private val onProviderError: ((provider: String, sanitizedReason: String) -> Unit)? = null,
) {
    private val locationManager =
        context.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    private val trackerLock = Any()

    @Volatile
    private var listening = false

    @Volatile
    private var activeIntervalMs = -1L

    @Volatile
    private var activeDistanceM = -1f

    @Volatile
    private var lastReportedLocation: Location? = null

    private val activeFreshCancel = AtomicReference<CancellationSignal?>(null)
    private val mainHandler = Handler(Looper.getMainLooper())

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            if (!LocationArbitrator.isValidSample(location.toRawSample())) return
            val prev = lastReportedLocation
            val prevIsRecentGps = prev != null &&
                prev.provider == LocationManager.GPS_PROVIDER &&
                (SystemClock.elapsedRealtimeNanos() - prev.elapsedRealtimeNanos) < 60_000_000_000L &&
                (!prev.hasAccuracy() || prev.accuracy <= 35f)
            if (location.provider == LocationManager.GPS_PROVIDER || !prevIsRecentGps) {
                lastReportedLocation = location
            }
            onLocation(location)
        }

        @Deprecated("Deprecated in Android API")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
        override fun onProviderEnabled(provider: String) {
            val (shouldRestart, interval, dist) = synchronized(trackerLock) {
                Triple(listening && activeIntervalMs > 0L && activeDistanceM >= 0f, activeIntervalMs, activeDistanceM)
            }
            if (shouldRestart) {
                start(interval, dist, forceRestart = true)
            }
        }
        override fun onProviderDisabled(provider: String) = Unit
    }

    @SuppressLint("MissingPermission")
    fun start(intervalMs: Long, minDistanceMeters: Float, forceRestart: Boolean = false) {
        synchronized(trackerLock) {
            if (!forceRestart && listening && activeIntervalMs == intervalMs && activeDistanceM == minDistanceMeters) {
                return
            }
            stopLocked()
            val providers = selectProviders()
            if (providers.isEmpty()) {
                Log.w(TAG, "No enabled location providers")
                onProviderError?.invoke("none", "NO_ENABLED_PROVIDERS")
                return
            }
            var subscribed = 0
            val safeIntervalMs = intervalMs.coerceAtLeast(3_000L)
            val safeMinDistance = minDistanceMeters.coerceAtLeast(0f)
            for (provider in providers) {
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        val quality = if (provider == LocationManager.GPS_PROVIDER || safeIntervalMs <= 15_000L) {
                            android.location.LocationRequest.QUALITY_HIGH_ACCURACY
                        } else {
                            android.location.LocationRequest.QUALITY_BALANCED_POWER_ACCURACY
                        }
                        val req = android.location.LocationRequest.Builder(safeIntervalMs)
                            .setMinUpdateDistanceMeters(safeMinDistance)
                            .setQuality(quality)
                            .build()
                        locationManager.requestLocationUpdates(
                            provider,
                            req,
                            context.mainExecutor,
                            listener,
                        )
                    } else {
                        @Suppress("DEPRECATION")
                        locationManager.requestLocationUpdates(
                            provider,
                            safeIntervalMs,
                            safeMinDistance,
                            listener,
                            Looper.getMainLooper(),
                        )
                    }
                }.onSuccess {
                    subscribed++
                }.onFailure { err ->
                    val safeErr = DiagnosticPrivacyFilter.sanitizeText(err.message ?: err.javaClass.simpleName)
                    Log.w(TAG, "Failed requesting updates from $provider: $safeErr")
                    onProviderError?.invoke(provider, safeErr)
                }
            }
            if (subscribed > 0) {
                activeIntervalMs = intervalMs
                activeDistanceM = minDistanceMeters
                listening = true
            } else {
                activeIntervalMs = -1L
                activeDistanceM = -1f
                listening = false
            }
        }
    }

    fun stop() {
        synchronized(trackerLock) {
            stopLocked()
        }
    }

    private fun stopLocked() {
        if (!listening) return
        runCatching { locationManager.removeUpdates(listener) }
        listening = false
        activeIntervalMs = -1L
        activeDistanceM = -1f
    }

    @SuppressLint("MissingPermission")
    fun requestFreshFix(onFix: (Location) -> Unit) {
        val providers = selectProviders(includeAllEnabled = true)
        if (providers.isEmpty()) return

        val cancelSignal = CancellationSignal()
        activeFreshCancel.getAndSet(cancelSignal)?.cancel()

        val primary = when {
            LocationManager.GPS_PROVIDER in providers -> LocationManager.GPS_PROVIDER
            else -> providers.first()
        }
        val fallback = providers.firstOrNull { it != primary }

        val perProviderSignals = mutableListOf<CancellationSignal>()
        val primarySignal = CancellationSignal().also { perProviderSignals += it }
        requestSingleFromProvider(primary, primarySignal) { loc ->
            lastReportedLocation = loc
            onFix(loc)
        }
        if (fallback != null) {
            val fallbackSignal = CancellationSignal().also { perProviderSignals += it }
            requestSingleFromProvider(fallback, fallbackSignal) { loc ->
                val current = lastReportedLocation
                val recentGps = current != null &&
                    current.provider == LocationManager.GPS_PROVIDER &&
                    (SystemClock.elapsedRealtimeNanos() - current.elapsedRealtimeNanos) < 60_000_000_000L &&
                    (!current.hasAccuracy() || current.accuracy <= 35f)
                val recentPrimary = current != null &&
                    current.provider == primary &&
                    (SystemClock.elapsedRealtimeNanos() - current.elapsedRealtimeNanos) < 30_000_000_000L &&
                    (!current.hasAccuracy() || current.accuracy <= 35f)
                // Never overwrite a fresh GPS fix with a fallback provider (network/fused often reports false <=25m indoor fixes)
                val incomingIsGps = loc.provider == LocationManager.GPS_PROVIDER
                if ((!recentGps && !recentPrimary) || incomingIsGps) {
                    lastReportedLocation = loc
                    onFix(loc)
                }
            }
        }
        cancelSignal.setOnCancelListener {
            perProviderSignals.forEach { it.cancel() }
        }
    }

    /**
     * Isolated one-shot fix request that cannot be cancelled by foreground/dutyLoop refreshes
     * and guarantees invoking [onComplete] exactly once even on failure or timeout.
     */
    @SuppressLint("MissingPermission")
    fun requestOneShotFix(timeoutMs: Long = 10_000L, onComplete: (Location?) -> Unit) {
        val providers = selectProviders(includeAllEnabled = true)
        if (providers.isEmpty()) {
            onComplete(null)
            return
        }
        val completed = AtomicBoolean(false)
        val perProviderSignals = mutableListOf<CancellationSignal>()
        lateinit var timeoutRunnable: Runnable

        fun finish(loc: Location?) {
            if (completed.compareAndSet(false, true)) {
                mainHandler.removeCallbacks(timeoutRunnable)
                perProviderSignals.forEach { it.cancel() }
                onComplete(loc)
            }
        }

        timeoutRunnable = Runnable { finish(null) }
        mainHandler.postDelayed(timeoutRunnable, timeoutMs.coerceIn(1_000L, 15_000L))

        val primary = when {
            LocationManager.GPS_PROVIDER in providers -> LocationManager.GPS_PROVIDER
            else -> providers.first()
        }
        val primarySignal = CancellationSignal().also { perProviderSignals += it }
        requestSingleFromProvider(primary, primarySignal) { loc ->
            lastReportedLocation = loc
            finish(loc)
        }
        val fallback = providers.firstOrNull { it != primary }
        if (fallback != null) {
            val fallbackSignal = CancellationSignal().also { perProviderSignals += it }
            requestSingleFromProvider(fallback, fallbackSignal) { loc ->
                if (!completed.get()) {
                    lastReportedLocation = loc
                    finish(loc)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun requestSingleFromProvider(
        provider: String,
        cancelSignal: CancellationSignal,
        deliver: (Location) -> Unit,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                locationManager.getCurrentLocation(
                    provider,
                    cancelSignal,
                    context.mainExecutor,
                ) { loc ->
                    if (loc != null && LocationArbitrator.isValidSample(loc.toRawSample())) {
                        deliver(loc)
                    }
                }
            }.onFailure { err ->
                val safeErr = DiagnosticPrivacyFilter.sanitizeText(err.message ?: err.javaClass.simpleName)
                Log.w(TAG, "getCurrentLocation($provider) failed: $safeErr")
                onProviderError?.invoke(provider, safeErr)
            }
        } else {
            val singleListener = object : LocationListener {
                override fun onLocationChanged(location: Location) {
                    runCatching { locationManager.removeUpdates(this) }
                    if (!cancelSignal.isCanceled && LocationArbitrator.isValidSample(location.toRawSample())) {
                        deliver(location)
                    }
                }

                @Deprecated("Deprecated in Android API")
                override fun onStatusChanged(p: String?, s: Int, e: Bundle?) = Unit
                override fun onProviderEnabled(p: String) = Unit
                override fun onProviderDisabled(p: String) = Unit
            }
            cancelSignal.setOnCancelListener {
                runCatching { locationManager.removeUpdates(singleListener) }
            }
            runCatching {
                @Suppress("DEPRECATION")
                locationManager.requestSingleUpdate(provider, singleListener, Looper.getMainLooper())
            }.onFailure { err ->
                val safeErr = DiagnosticPrivacyFilter.sanitizeText(err.message ?: err.javaClass.simpleName)
                Log.w(TAG, "requestSingleUpdate($provider) failed: $safeErr")
                onProviderError?.invoke(provider, safeErr)
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun getBestLastKnownLocation(): Location? {
        val candidates = selectProviders(includeAllEnabled = true)
            .mapNotNull { runCatching { locationManager.getLastKnownLocation(it) }.getOrNull() }
        if (candidates.isEmpty()) return null
        val samples = candidates.map { it.toRawSample() }
        val winner = LocationArbitrator.pickBest(
            samples = samples,
            nowElapsedNanos = SystemClock.elapsedRealtimeNanos(),
            nowUtcMs = System.currentTimeMillis(),
        ) ?: return null
        return candidates.firstOrNull {
            it.latitude == winner.lat &&
                it.longitude == winner.lng &&
                it.elapsedRealtimeNanos == winner.elapsedRealtimeNanos
        } ?: candidates.first()
    }

    fun readBatterySnapshot(): BatterySnapshot {
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        val status = runCatching { context.registerReceiver(null, filter) }.getOrNull()
        val level = status?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = status?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val pct = if (level >= 0 && scale > 0) ((level * 100f) / scale).toInt().coerceIn(0, 100) else null
        val plugged = status?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val charging = plugged != 0
        return BatterySnapshot(pct, charging)
    }

    fun inferActivityState(location: Location, isStationaryHint: Boolean): ActivityState {
        val speed = if (location.hasSpeed()) location.speed else 0f
        return when {
            speed >= 3.3f -> ActivityState.MOVING
            speed >= 0.65f -> ActivityState.WALKING
            isStationaryHint -> ActivityState.STILL
            else -> ActivityState.STILL
        }
    }

    private fun selectProviders(includeAllEnabled: Boolean = false): List<String> {
        val list = mutableListOf<String>()
        runCatching {
            if (locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                list.add(LocationManager.GPS_PROVIDER)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val hasFused = runCatching {
                locationManager.isProviderEnabled(LocationManager.FUSED_PROVIDER)
            }.getOrDefault(false)
            if (hasFused) {
                list.add(LocationManager.FUSED_PROVIDER)
            }
        }
        if (includeAllEnabled || list.isEmpty()) {
            runCatching {
                if (locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                    list.add(LocationManager.NETWORK_PROVIDER)
                }
            }
        }
        return list
    }

    companion object {
        private const val TAG = "SystemLocationTracker"
    }
}
