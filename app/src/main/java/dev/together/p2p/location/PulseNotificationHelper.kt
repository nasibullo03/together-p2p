package dev.together.p2p.location

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.together.p2p.MainActivity
import dev.together.p2p.R
import dev.together.p2p.protocol.PeerMessage
import dev.together.p2p.protocol.PulseType

/**
 * Posts high-priority system notifications when the partner sends
 * "Скучаю ❤️", "Привет 👋", or "Как ты 📍", ensuring alerts arrive even
 * when the app is minimized or the screen is locked.
 */
class PulseNotificationHelper(private val context: Context) {
    private val appContext = context.applicationContext
    private var lastNotifiedSeqId = -1L

    fun ensureChannel() {
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        val audioAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Знаки внимания партнёра",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "Мгновенные уведомления «Скучаю ❤️» и «Привет 👋» от партнёра"
            enableVibration(true)
            vibrationPattern = longArrayOf(0L, 180L, 90L, 260L)
            enableLights(true)
            lightColor = Color.parseColor("#E11D48")
            setSound(soundUri, audioAttrs)
        }
        nm.createNotificationChannel(channel)
    }

    @Synchronized
    fun notifyIncomingPulse(pulse: PeerMessage.PulsePacket, partnerDisplayName: String?) {
        if (pulse.pulseType == PulseType.PING_NOW) return
        if (pulse.seqId > 0L && pulse.seqId == lastNotifiedSeqId) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }

        ensureChannel()
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val safeName = partnerDisplayName?.takeIf { it.isNotBlank() } ?: "Партнёр"
        val (title, body) = when (pulse.pulseType) {
            PulseType.MISS_YOU -> "❤️ $safeName скучает по вам" to "Нажмите, чтобы открыть карту и ответить"
            PulseType.WAVE -> "👋 $safeName машет вам" to "Передал(а) тёплый привет прямо сейчас"
            PulseType.WHERE_ARE_YOU -> "📍 $safeName спрашивает, как вы" to "Откройте карту, чтобы увидеть позицию"
            PulseType.PING_NOW -> return
        }

        val openIntent = PendingIntent.getActivity(
            appContext,
            pulse.seqId.toInt(),
            Intent(appContext, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(Color.parseColor("#E11D48"))
            .setContentTitle(title)
            .setContentText(body)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .build()

        lastNotifiedSeqId = pulse.seqId
        val id = NOTIFICATION_BASE_ID + ((pulse.seqId.toInt() and 0x07))
        runCatching { nm.notify(id, notification) }
    }

    companion object {
        const val CHANNEL_ID = "together_love_pulses"
        const val NOTIFICATION_BASE_ID = 2001
    }
}
