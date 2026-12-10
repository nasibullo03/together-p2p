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
import android.os.Looper
import dev.together.p2p.protocol.ActivityState

data class BatterySnapshot(
    val levelPct: Int?,
    val isCharging: Boolean,
)

class SystemLocationTracker(
    private val context: Context,
    private val onLocation: (Location) -> Unit,
) {
    private val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    @Volatile private var listening = false
    @Volatile private var activeIntervalMs: Long = -1L
    @Volatile private var activeDistanceM: Float = -1f
    private var lastReportedLocation: Location? = null

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            lastReportedLocation = location
            onLocation(location)
        }

        @Deprecated("Deprecated in API 29")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    @SuppressLint("MissingPermission")
    fun start(minTimeMs: Long, minDistanceMeters: Float) {
        if (listening && activeIntervalMs == minTimeMs && activeDistanceM == minDistanceMeters) {
            return
        }
        stop()
        val providers = selectProviders()
        if (providers.isEmpty()) return
        for (p in providers) {
            runCatching {
                locationManager.requestLocationUpdates(
                    p,
                    minTimeMs,
                    minDistanceMeters,
                    listener,
                    Looper.getMainLooper(),
                )
            }
        }
        activeIntervalMs = minTimeMs
        activeDistanceM = minDistanceMeters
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
    fun requestFreshFix(onFix: (Location?) -> Unit) {
        val providers = selectProviders()
        val provider = providers.firstOrNull()
        if (provider != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val handled = runCatching {
                locationManager.getCurrentLocation(
                    provider,
                    null,
                    context.mainExecutor,
                ) { loc ->
                    if (loc != null) lastReportedLocation = loc
                    onFix(loc ?: getBestLastKnownLocation())
                }
                true
            }.getOrDefault(false)
            if (handled) return
        }
        onFix(getBestLastKnownLocation())
    }

    @SuppressLint("MissingPermission")
    fun getBestLastKnownLocation(): Location? {
        val candidates = selectProviders().mapNotNull { provider ->
            runCatching { locationManager.getLastKnownLocation(provider) }.getOrNull()
        }
        return candidates.maxByOrNull { it.time } ?: lastReportedLocation
    }

    fun readBatterySnapshot(): BatterySnapshot {
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        val status = context.registerReceiver(null, filter) ?: return BatterySnapshot(null, false)
        val level = status.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = status.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val pct = if (level >= 0 && scale > 0) ((level * 100f) / scale).toInt() else null
        val plugged = status.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        return BatterySnapshot(levelPct = pct, isCharging = plugged > 0)
    }

    fun inferActivityState(location: Location, isStationary: Boolean): ActivityState {
        if (isStationary) return ActivityState.STILL
        val speed = if (location.hasSpeed()) location.speed else 0f
        return when {
            speed >= 2.5f -> ActivityState.MOVING
            speed >= 0.4f -> ActivityState.WALKING
            else -> ActivityState.STILL
        }
    }

    private fun selectProviders(): List<String> {
        val enabled = runCatching { locationManager.getProviders(true) }.getOrDefault(emptyList())
        return buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                LocationManager.FUSED_PROVIDER in enabled
            ) {
                add(LocationManager.FUSED_PROVIDER)
            } else {
                if (LocationManager.GPS_PROVIDER in enabled) add(LocationManager.GPS_PROVIDER)
                if (LocationManager.NETWORK_PROVIDER in enabled) add(LocationManager.NETWORK_PROVIDER)
            }
        }
    }
}
