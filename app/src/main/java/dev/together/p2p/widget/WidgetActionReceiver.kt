package dev.together.p2p.widget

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
 * Internal non-exported receiver for AppWidget quick-action clicks so third-party apps
 * cannot spoof love-pulse broadcasts through the exported AppWidgetProvider.
 */
class WidgetActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != TogetherWidgetProvider.ACTION_WIDGET_SEND_LOVE) return
        val pending = goAsync()
        val appContext = context.applicationContext
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TogetherP2P:WidgetPulse")?.apply {
            setReferenceCounted(false)
            runCatching { acquire(10_000L) }
        }
        actionScope.launch {
            try {
                val container = TogetherApp.from(appContext).container
                if (container.prefsStore.loadSettings().appLockEnabled) {
                    Handler(Looper.getMainLooper()).post {
                        Toast.makeText(appContext, "Откройте приложение для подтверждения", Toast.LENGTH_SHORT).show()
                    }
                    return@launch
                }
                val outcome = container.sendQuickLovePulseFromBackground(PulseType.MISS_YOU)
                Handler(Looper.getMainLooper()).post {
                    val msg = when (outcome) {
                        QuickPulseOutcome.SENT_NOW -> "❤️ Сигнал «Скучаю» отправлен"
                        QuickPulseOutcome.QUEUED_OFFLINE -> "❤️ Сигнал в очереди — доставится на связи"
                        QuickPulseOutcome.QUEUED_PAUSED -> "❤️ Сигнал в очереди (вы в Невидимке)"
                        QuickPulseOutcome.NOT_PAIRED -> "Сначала создайте пару с партнёром"
                    }
                    Toast.makeText(appContext, msg, Toast.LENGTH_SHORT).show()
                }
                TogetherWidgetProvider.refreshAllBlocking(appContext)
            } finally {
                if (wakeLock?.isHeld == true) runCatching { wakeLock.release() }
                pending.finish()
            }
        }
    }

    companion object {
        private val actionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
