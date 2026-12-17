package dev.together.p2p.location

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import dev.together.p2p.TogetherApp
import dev.together.p2p.protocol.PulseType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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

        val pending = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val container = TogetherApp.from(appContext).container
                val sentNow = container.sendQuickLovePulseFromBackground(PulseType.MISS_YOU)
                Handler(Looper.getMainLooper()).post {
                    val msg = if (sentNow) "❤️ Ответ отправлен" else "❤️ Ответ поставлен в очередь"
                    Toast.makeText(appContext, msg, Toast.LENGTH_SHORT).show()
                }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_QUICK_REPLY = "dev.together.p2p.action.QUICK_LOVE_REPLY"
        const val EXTRA_NOTIF_ID = "extra_notif_id"
    }
}
