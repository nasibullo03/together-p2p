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
    private val recentSeqIds = ArrayDeque<Long>(MAX_DEDUPE_SEQ_CACHE)
    private var nextSlot = 0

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

    private fun canPostNotifications(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        }
        return true
    }

    @Synchronized
    fun notifyIncomingPulse(pulse: PeerMessage.PulsePacket, partnerDisplayName: String?) {
        if (pulse.pulseType == PulseType.PING_NOW) return
        if (pulse.seqId > 0L && pulse.seqId in recentSeqIds) return
        if (!canPostNotifications()) return

        ensureChannel()
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val safeName = partnerDisplayName?.takeIf { it.isNotBlank() } ?: "Партнёр"
        val (title, body) = when (pulse.pulseType) {
            PulseType.MISS_YOU -> "❤️ $safeName скучает по вам" to "Нажмите, чтобы открыть карту и ответить"
            PulseType.WAVE -> "👋 $safeName машет вам" to "Передал(а) тёплый привет прямо сейчас"
            PulseType.WHERE_ARE_YOU -> "📍 $safeName спрашивает, как вы" to "Откройте карту, чтобы увидеть позицию"
            PulseType.HUG -> "🫂 $safeName обнимает вас" to "Крепкие объятия прямо сейчас"
            PulseType.THINKING_OF_YOU -> "✨ $safeName думает о вас" to "Нежный знак внимания"
            PulseType.GOOD_NIGHT -> "🌙 $safeName желает спокойной ночи" to "Сладких снов"
            PulseType.PING_NOW -> return
        }

        val notifId = NOTIFICATION_BASE_ID + nextSlot
        nextSlot = (nextSlot + 1) % MAX_CONCURRENT_PULSE_NOTIFS

        val openIntent = PendingIntent.getActivity(
            appContext,
            pulse.seqId.toInt(),
            Intent(appContext, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val replyIntent = PendingIntent.getBroadcast(
            appContext,
            notifId,
            Intent(appContext, PulseReplyReceiver::class.java).apply {
                action = PulseReplyReceiver.ACTION_QUICK_REPLY
                putExtra(PulseReplyReceiver.EXTRA_NOTIF_ID, notifId)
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
            .addAction(R.drawable.ic_notification, "Ответить ❤️", replyIntent)
            .build()

        if (pulse.seqId > 0L) {
            if (recentSeqIds.size >= MAX_DEDUPE_SEQ_CACHE) {
                recentSeqIds.removeFirst()
            }
            recentSeqIds.addLast(pulse.seqId)
        }
        runCatching { nm.notify(notifId, notification) }
    }

    @Synchronized
    fun notifyPartnerArrivedAtPlace(
        placeName: String,
        placeEmoji: String,
        partnerDisplayName: String?,
    ) {
        if (!canPostNotifications()) return
        ensurePlacesChannel()
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val safeName = partnerDisplayName?.takeIf { it.isNotBlank() } ?: "Партнёр"
        val cleanEmoji = placeEmoji.ifBlank { "📍" }
        val openIntent = PendingIntent.getActivity(
            appContext,
            PLACE_NOTIF_ID,
            Intent(appContext, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(appContext, PLACES_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(Color.parseColor("#E11D48"))
            .setContentTitle("$cleanEmoji $safeName рядом с местом «$placeName»")
            .setContentText("Локальная геометка • Без серверов")
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .build()
        runCatching { nm.notify(PLACE_NOTIF_ID, notification) }
    }

    private fun ensurePlacesChannel() {
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(PLACES_CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            PLACES_CHANNEL_ID,
            "Наши места",
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = "Тихие локальные уведомления о прибытии в выбранные места"
            enableLights(true)
            lightColor = Color.parseColor("#E11D48")
        }
        nm.createNotificationChannel(channel)
    }

    companion object {
        const val CHANNEL_ID = "together_love_pulses"
        const val PLACES_CHANNEL_ID = "together_shared_places"
        const val NOTIFICATION_BASE_ID = 2001
        const val PLACE_NOTIF_ID = 2100
        private const val MAX_DEDUPE_SEQ_CACHE = 32
        private const val MAX_CONCURRENT_PULSE_NOTIFS = 16
    }
}
