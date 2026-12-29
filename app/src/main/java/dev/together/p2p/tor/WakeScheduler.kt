package dev.together.p2p.tor

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import dev.together.p2p.TogetherApp
import dev.together.p2p.diagnostics.DiagnosticPrivacyFilter
import kotlinx.coroutines.delay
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
        scheduleIdleWakeCompat(am, triggerAt, pi)
    }

    fun cancel() {
        val am = alarmManager ?: return
        runCatching { am.cancel(keepalivePendingIntent(context)) }
    }

    fun cancelAll() {
        cancel()
        cancelAutoResumePause()
    }

    fun scheduleAutoResumePause(resumeAtUtcMs: Long) {
        val am = alarmManager ?: return
        val delayMs = (resumeAtUtcMs - System.currentTimeMillis()).coerceAtLeast(60_000L)
        val triggerAt = SystemClock.elapsedRealtime() + delayMs
        val pi = resumePausePendingIntent(context)
        scheduleIdleWakeCompat(am, triggerAt, pi)
    }

    private fun scheduleIdleWakeCompat(
        am: AlarmManager,
        triggerAtElapsedMs: Long,
        pi: PendingIntent,
    ) {
        runCatching {
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtElapsedMs, pi)
        }.onFailure { err ->
            Log.w(TAG, "Failed to schedule wakeup alarm: ${DiagnosticPrivacyFilter.sanitizeText(err.message ?: err.javaClass.simpleName)}")
        }
    }

    fun cancelAutoResumePause() {
        val am = alarmManager ?: return
        runCatching { am.cancel(resumePausePendingIntent(context)) }
    }

    companion object {
        private const val TAG = "WakeScheduler"
        const val ACTION_KEEPALIVE_TICK = "dev.together.p2p.action.KEEPALIVE_TICK"
        const val ACTION_AUTO_RESUME_PAUSE = "dev.together.p2p.action.AUTO_RESUME_PAUSE"
        const val DEFAULT_KEEPALIVE_INTERVAL_MS = 180_000L
        private const val MIN_KEEPALIVE_INTERVAL_MS = 60_000L
        private const val REQUEST_CODE = 4201
        private const val RESUME_REQUEST_CODE = 4202

        private fun keepalivePendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, DozeKeepaliveReceiver::class.java).apply {
                action = ACTION_KEEPALIVE_TICK
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            return PendingIntent.getBroadcast(context, REQUEST_CODE, intent, flags)
        }

        private fun resumePausePendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, DozeKeepaliveReceiver::class.java).apply {
                action = ACTION_AUTO_RESUME_PAUSE
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            return PendingIntent.getBroadcast(context, RESUME_REQUEST_CODE, intent, flags)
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
        val action = intent?.action ?: return
        if (action != WakeScheduler.ACTION_KEEPALIVE_TICK && action != WakeScheduler.ACTION_AUTO_RESUME_PAUSE) return
        val app = context.applicationContext as? TogetherApp ?: return
        val pendingResult = goAsync()
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TogetherP2P:KeepaliveTick")?.apply {
            setReferenceCounted(false)
            runCatching { acquire(10_000L) }
        }
        app.container.appScope.launch {
            try {
                withTimeoutOrNull(8_500L) {
                    if (action == WakeScheduler.ACTION_AUTO_RESUME_PAUSE) {
                        val resumed = runCatching { app.container.resumeFromTimedPauseIfDue() }.getOrDefault(false)
                        if (!resumed) {
                            val st = app.container.prefsStore.loadSettings()
                            if (st.isInvisiblePaused && st.invisibleUntilUtcMs > System.currentTimeMillis()) {
                                app.container.wakeScheduler.scheduleAutoResumePause(st.invisibleUntilUtcMs)
                            }
                        }
                    } else {
                        runCatching {
                            app.container.onDozeKeepaliveTick()
                            // Hold WakeLock/goAsync briefly so async Tor dial can begin inside Doze window
                            val deadline = SystemClock.elapsedRealtime() + 5_000L
                            while (!app.container.peerChannelManager.peerConnected.value &&
                                SystemClock.elapsedRealtime() < deadline
                            ) {
                                val st = app.container.prefsStore.loadSettings()
                                if (st.isInvisiblePaused) break
                                delay(250L)
                            }
                        }
                    }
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
