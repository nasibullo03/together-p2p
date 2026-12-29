package dev.together.p2p.location

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.widget.Toast
import dev.together.p2p.QuickPulseOutcome
import dev.together.p2p.TogetherApp
import dev.together.p2p.protocol.PulseType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Handles one-tap "Ответить ❤️" action directly from Android notification shade
 * without bringing the app UI to the foreground.
 */
class PulseReplyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_QUICK_REPLY) return
        val notifId = intent.getIntExtra(EXTRA_NOTIF_ID, -1)
        if (notifId >= 0) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            runCatching { nm?.cancel(notifId) }
        }

        val selectedPulse = intent.getStringExtra(EXTRA_PULSE_TYPE)
            ?.let { raw -> runCatching { PulseType.valueOf(raw) }.getOrNull() }
            ?: PulseType.MISS_YOU

        val pending = goAsync()
        val appContext = context.applicationContext
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TogetherP2P:PulseReply")?.apply {
            setReferenceCounted(false)
            runCatching { acquire(10_000L) }
        }
        receiverScope.launch {
            try {
                val container = TogetherApp.from(appContext).container
                val outcome = container.sendQuickLovePulseFromBackground(selectedPulse)
                val label = when (selectedPulse) {
                    PulseType.WAVE -> "👋 Привет"
                    PulseType.WHERE_ARE_YOU -> "📍 Запрос"
                    else -> "❤️ Ответ"
                }
                Handler(Looper.getMainLooper()).post {
                    val msg = when (outcome) {
                        QuickPulseOutcome.SENT_NOW -> "$label отправлен"
                        QuickPulseOutcome.QUEUED_OFFLINE -> "$label поставлен в очередь"
                        QuickPulseOutcome.QUEUED_PAUSED -> "$label в очереди (активна Невидимка)"
                        QuickPulseOutcome.NOT_PAIRED -> "Сначала создайте пару с партнёром"
                    }
                    Toast.makeText(appContext, msg, Toast.LENGTH_SHORT).show()
                }
            } finally {
                if (wakeLock?.isHeld == true) runCatching { wakeLock.release() }
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_QUICK_REPLY = "dev.together.p2p.action.QUICK_LOVE_REPLY"
        const val EXTRA_NOTIF_ID = "extra_notif_id"
        const val EXTRA_PULSE_TYPE = "extra_pulse_type"
        private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
