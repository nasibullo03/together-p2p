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
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import dev.together.p2p.location.SharedLocationEngine.Companion.toRawSample
import dev.together.p2p.protocol.ActivityState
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
) {
    private val locationManager =
        context.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    @Volatile
    private var listening = false

    @Volatile
    private var activeIntervalMs = -1L

    @Volatile
    private var activeDistanceM = -1f

    @Volatile
    private var lastReportedLocation: Location? = null

    private val activeFreshCancel = AtomicReference<CancellationSignal?>(null)

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            if (!LocationArbitrator.isValidSample(location.toRawSample())) return
            lastReportedLocation = location
            onLocation(location)
        }

        @Deprecated("Deprecated in Android API")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
        override fun onProviderEnabled(provider: String) {
            if (listening && activeIntervalMs > 0L && activeDistanceM >= 0f) {
                val interval = activeIntervalMs
                val dist = activeDistanceM
                listening = false
                start(interval, dist)
            }
        }
        override fun onProviderDisabled(provider: String) = Unit
    }

    @SuppressLint("MissingPermission")
    fun start(intervalMs: Long, minDistanceMeters: Float) {
        if (listening && activeIntervalMs == intervalMs && activeDistanceM == minDistanceMeters) {
            return
        }
        stop()
        activeIntervalMs = intervalMs
        activeDistanceM = minDistanceMeters
        val providers = selectProviders()
        if (providers.isEmpty()) {
            Log.w(TAG, "No enabled location providers")
            return
        }
        for (provider in providers) {
            runCatching {
                locationManager.requestLocationUpdates(
                    provider,
                    intervalMs.coerceAtLeast(3_000L),
                    minDistanceMeters.coerceAtLeast(0f),
                    listener,
                    Looper.getMainLooper(),
                )
            }.onFailure { err ->
                Log.w(TAG, "Failed requesting updates from $provider: ${err.message}")
            }
        }
        listening = true
    }

    fun stop() {
        if (!listening) return
        runCatching { locationManager.removeUpdates(listener) }
        listening = false
        activeIntervalMs = -1L
        activeDistanceM = -1f
    }

    @SuppressLint("MissingPermission")
    fun requestFreshFix(onFix: (Location) -> Unit) {
        val providers = selectProviders()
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
                    (SystemClock.elapsedRealtimeNanos() - current.elapsedRealtimeNanos) < 15_000_000_000L
                if (!recentGps || (loc.hasAccuracy() && loc.accuracy <= 25f)) {
                    lastReportedLocation = loc
                    onFix(loc)
                }
            }
        }
        cancelSignal.setOnCancelListener {
            perProviderSignals.forEach { it.cancel() }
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
                Log.w(TAG, "getCurrentLocation($provider) failed: ${err.message}")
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
                Log.w(TAG, "requestSingleUpdate($provider) failed: ${err.message}")
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun getBestLastKnownLocation(): Location? {
        val candidates = selectProviders()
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

    private fun selectProviders(): List<String> {
        val list = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                if (locationManager.isProviderEnabled(LocationManager.FUSED_PROVIDER)) {
                    list.add(LocationManager.FUSED_PROVIDER)
                }
            }
        }
        runCatching {
            if (locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                list.add(LocationManager.GPS_PROVIDER)
            }
        }
        runCatching {
            if (locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                list.add(LocationManager.NETWORK_PROVIDER)
            }
        }
        return list
    }

    companion object {
        private const val TAG = "SystemLocationTracker"
    }
}
