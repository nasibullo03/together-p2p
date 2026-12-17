package dev.together.p2p.tor

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import dev.together.p2p.TogetherApp
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Schedules Play-compliant Doze keepalive alarms (`setAndAllowWhileIdle`)
 * and acquires bounded `PARTIAL_WAKE_LOCK` bursts during Tor wakeups and
 * active-ping ticks so P2P connectivity survives deep Doze maintenance windows.
 */
class WakeScheduler(private val context: Context) {
    private val alarmManager: AlarmManager? =
        context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager

    fun scheduleKeepalive(delayMs: Long = DEFAULT_KEEPALIVE_INTERVAL_MS) {
        val am = alarmManager ?: return
        val pi = keepalivePendingIntent(context)
        val triggerAt = SystemClock.elapsedRealtime() + delayMs.coerceAtLeast(MIN_KEEPALIVE_INTERVAL_MS)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            } else {
                am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }
        }.onFailure { err ->
            Log.w(TAG, "Failed to schedule keepalive alarm: ${err.message}")
        }
    }

    fun cancel() {
        val am = alarmManager ?: return
        runCatching { am.cancel(keepalivePendingIntent(context)) }
    }

    companion object {
        private const val TAG = "WakeScheduler"
        const val ACTION_KEEPALIVE_TICK = "dev.together.p2p.action.KEEPALIVE_TICK"
        const val DEFAULT_KEEPALIVE_INTERVAL_MS = 180_000L
        private const val MIN_KEEPALIVE_INTERVAL_MS = 60_000L
        private const val REQUEST_CODE = 4201

        private fun keepalivePendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, DozeKeepaliveReceiver::class.java).apply {
                action = ACTION_KEEPALIVE_TICK
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            return PendingIntent.getBroadcast(context, REQUEST_CODE, intent, flags)
        }

        @SuppressLint("WakelockTimeout")
        inline fun <T> withBoundedWakeLock(
            context: Context,
            tag: String,
            timeoutMs: Long = 15_000L,
            block: () -> T,
        ): T {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val wl = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TogetherP2P:$tag")?.apply {
                setReferenceCounted(false)
                runCatching { acquire(timeoutMs.coerceIn(1_000L, 30_000L)) }
            }
            return try {
                block()
            } finally {
                if (wl?.isHeld == true) {
                    runCatching { wl.release() }
                }
            }
        }
    }
}

class DozeKeepaliveReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != WakeScheduler.ACTION_KEEPALIVE_TICK) return
        val app = context.applicationContext as? TogetherApp ?: return
        val pendingResult = goAsync()
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TogetherP2P:KeepaliveTick")?.apply {
            setReferenceCounted(false)
            runCatching { acquire(15_000L) }
        }
        app.container.appScope.launch {
            try {
                withTimeoutOrNull(12_000L) {
                    runCatching { app.container.onDozeKeepaliveTick() }
                }
            } finally {
                if (wakeLock?.isHeld == true) {
                    runCatching { wakeLock.release() }
                }
                pendingResult.finish()
            }
        }
    }
}
