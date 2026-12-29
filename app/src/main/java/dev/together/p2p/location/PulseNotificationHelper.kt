package dev.together.p2p.location

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.toColorInt
import dev.together.p2p.MainActivity
import dev.together.p2p.R
import dev.together.p2p.protocol.PeerMessage
import dev.together.p2p.protocol.PulseType
import dev.together.p2p.storage.AppSettings
import java.util.Calendar

/**
 * Posts high-priority system notifications when the partner sends
 * "Скучаю ❤️", "Привет 👋", or "Как ты 📍", ensuring alerts arrive even
 * when the app is minimized or the screen is locked.
 */
class PulseNotificationHelper(private val context: Context) {
    private val appContext = context.applicationContext
    private val recentSeqIds = ArrayDeque<Long>(MAX_DEDUPE_SEQ_CACHE)
    private val lastPlaceEventAtMs = mutableMapOf<String, Long>()
    @Volatile private var lowBatteryNotified = false
    private var nextSlot = 0
    private var nextPlaceSlot = 0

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
            lightColor = "#E11D48".toColorInt()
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
    fun resetAndCancelAll() {
        recentSeqIds.clear()
        lastPlaceEventAtMs.clear()
        lowBatteryNotified = false
        nextSlot = 0
        nextPlaceSlot = 0
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        runCatching { nm?.cancelAll() }
    }

    @Synchronized
    fun notifyIncomingPulse(
        pulse: PeerMessage.PulsePacket,
        partnerDisplayName: String?,
        appLockEnabled: Boolean = false,
        settings: AppSettings? = null,
        appInForeground: Boolean = false,
    ) {
        if (pulse.pulseType == PulseType.PING_NOW) return
        if (pulse.seqId > 0L && pulse.seqId in recentSeqIds) return
        if (settings?.suppressAlertsInForeground == true && appInForeground) return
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

        val slot = nextSlot
        val notifId = NOTIFICATION_BASE_ID + slot
        nextSlot = (nextSlot + 1) % MAX_CONCURRENT_PULSE_NOTIFS

        val openIntent = PendingIntent.getActivity(
            appContext,
            OPEN_REQ_BASE + slot,
            Intent(appContext, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val replyLoveIntent = PendingIntent.getBroadcast(
            appContext,
            REPLY_REQ_BASE + slot,
            Intent(appContext, PulseReplyReceiver::class.java).apply {
                action = PulseReplyReceiver.ACTION_QUICK_REPLY
                putExtra(PulseReplyReceiver.EXTRA_NOTIF_ID, notifId)
                putExtra(PulseReplyReceiver.EXTRA_PULSE_TYPE, PulseType.MISS_YOU.name)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val replyWaveIntent = PendingIntent.getBroadcast(
            appContext,
            REPLY_WAVE_REQ_BASE + slot,
            Intent(appContext, PulseReplyReceiver::class.java).apply {
                action = PulseReplyReceiver.ACTION_QUICK_REPLY
                putExtra(PulseReplyReceiver.EXTRA_NOTIF_ID, notifId)
                putExtra(PulseReplyReceiver.EXTRA_PULSE_TYPE, PulseType.WAVE.name)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val replyAskIntent = PendingIntent.getBroadcast(
            appContext,
            REPLY_ASK_REQ_BASE + slot,
            Intent(appContext, PulseReplyReceiver::class.java).apply {
                action = PulseReplyReceiver.ACTION_QUICK_REPLY
                putExtra(PulseReplyReceiver.EXTRA_NOTIF_ID, notifId)
                putExtra(PulseReplyReceiver.EXTRA_PULSE_TYPE, PulseType.WHERE_ARE_YOU.name)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val silent = settings != null && (
            !settings.pulseSoundEnabled ||
                (settings.quietHoursEnabled && isWithinQuietHours(settings.quietHoursStartHour, settings.quietHoursEndHour))
            )

        val replyAction = NotificationCompat.Action.Builder(
            R.drawable.ic_notification,
            "Скучаю ❤️",
            replyLoveIntent,
        )
            .setAuthenticationRequired(appLockEnabled)
            .build()
        val waveAction = NotificationCompat.Action.Builder(
            R.drawable.ic_notification,
            "Привет 👋",
            replyWaveIntent,
        )
            .setAuthenticationRequired(appLockEnabled)
            .build()
        val askAction = NotificationCompat.Action.Builder(
            R.drawable.ic_notification,
            "Как ты?",
            replyAskIntent,
        )
            .setAuthenticationRequired(appLockEnabled)
            .build()

        val builder = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor("#E11D48".toColorInt())
            .setContentTitle(title)
            .setContentText(body)
            .setPriority(if (silent) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setSilent(silent)
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .addAction(replyAction)
            .addAction(waveAction)
            .addAction(askAction)

        if (!silent) {
            builder.setDefaults(NotificationCompat.DEFAULT_ALL)
        }
        val publicVersion = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor("#E11D48".toColorInt())
            .setContentTitle("Together P2P")
            .setContentText("Новое уведомление")
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSilent(true)
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .build()
        builder.setPublicVersion(publicVersion)

        if (pulse.seqId > 0L) {
            if (recentSeqIds.size >= MAX_DEDUPE_SEQ_CACHE) {
                recentSeqIds.removeFirst()
            }
            recentSeqIds.addLast(pulse.seqId)
        }
        runCatching { nm.notify(notifId, builder.build()) }
    }

    @Synchronized
    fun notifyPartnerArrivedAtPlace(
        placeName: String,
        placeEmoji: String,
        partnerDisplayName: String?,
        appLockEnabled: Boolean = false,
        settings: AppSettings? = null,
    ) {
        if (!canPostNotifications()) return
        if (!allowPlaceEvent("arrive:$placeName")) return
        postPlaceNotification(
            title = "${placeEmoji.ifBlank { "📍" }} ${partnerDisplayName?.takeIf { it.isNotBlank() } ?: "Партнёр"} рядом с «$placeName»",
            body = "Локальная геометка • Без серверов",
            settings = settings,
        )
    }

    @Synchronized
    fun notifyPartnerDepartedPlace(
        placeName: String,
        placeEmoji: String,
        partnerDisplayName: String?,
        settings: AppSettings? = null,
    ) {
        if (!canPostNotifications()) return
        if (!allowPlaceEvent("depart:$placeName")) return
        postPlaceNotification(
            title = "${placeEmoji.ifBlank { "📍" }} ${partnerDisplayName?.takeIf { it.isNotBlank() } ?: "Партнёр"} покинул(а) «$placeName»",
            body = "Локальная геометка • Без серверов",
            settings = settings,
        )
    }

    @Synchronized
    fun checkAndNotifyLowBattery(
        batteryPct: Int?,
        isCharging: Boolean,
        isPaused: Boolean,
        partnerDisplayName: String?,
        settings: AppSettings,
    ) {
        if (!settings.lowBatteryAlertEnabled || isPaused || batteryPct == null) {
            if (isCharging || (batteryPct != null && batteryPct >= LOW_BATTERY_RESET_PCT)) {
                lowBatteryNotified = false
            }
            return
        }
        if (isCharging || batteryPct >= LOW_BATTERY_RESET_PCT) {
            lowBatteryNotified = false
            return
        }
        if (batteryPct <= LOW_BATTERY_ALERT_PCT && !lowBatteryNotified) {
            lowBatteryNotified = true
            if (!canPostNotifications()) return
            ensurePlacesChannel()
            val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val safeName = partnerDisplayName?.takeIf { it.isNotBlank() } ?: "Партнёр"
            val openIntent = PendingIntent.getActivity(
                appContext,
                LOW_BATTERY_REQ_CODE,
                Intent(appContext, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val silent = settings.quietHoursEnabled &&
                isWithinQuietHours(settings.quietHoursStartHour, settings.quietHoursEndHour)
            val publicVersion = NotificationCompat.Builder(appContext, PLACES_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setColor("#E11D48".toColorInt())
                .setContentTitle("Together P2P")
                .setContentText("Системное уведомление")
                .setSilent(true)
                .build()
            val notif = NotificationCompat.Builder(appContext, PLACES_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setColor("#D97706".toColorInt())
                .setContentTitle("🔋 У $safeName низкий заряд ($batteryPct%)")
                .setContentText("Телефон может скоро разрядиться")
                .setPriority(if (silent) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_DEFAULT)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(publicVersion)
                .setSilent(silent)
                .setAutoCancel(true)
                .setContentIntent(openIntent)
                .build()
            runCatching { nm.notify(LOW_BATTERY_NOTIF_ID, notif) }
        }
    }

    fun notifyTimedPauseExpired(settings: AppSettings? = null) {
        if (!canPostNotifications()) return
        ensurePlacesChannel()
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val openIntent = PendingIntent.getActivity(
            appContext,
            TIMED_PAUSE_REQ_CODE,
            Intent(appContext, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val silent = settings != null &&
            settings.quietHoursEnabled &&
            isWithinQuietHours(settings.quietHoursStartHour, settings.quietHoursEndHour)
        val publicVersion = NotificationCompat.Builder(appContext, PLACES_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor("#E11D48".toColorInt())
            .setContentTitle("Together P2P")
            .setContentText("Системное уведомление")
            .setSilent(true)
            .build()
        val notif = NotificationCompat.Builder(appContext, PLACES_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor("#E11D48".toColorInt())
            .setContentTitle("⏱️ Время Невидимки истекло")
            .setContentText("Нажмите, чтобы возобновить фоновую геопозицию")
            .setPriority(if (silent) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setSilent(silent)
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .build()
        runCatching { nm.notify(TIMED_PAUSE_NOTIF_ID, notif) }
    }

    private fun allowPlaceEvent(key: String): Boolean {
        val now = System.currentTimeMillis()
        val prev = lastPlaceEventAtMs[key]
        if (prev != null && now - prev < PLACE_ALERT_COOLDOWN_MS) return false
        lastPlaceEventAtMs[key] = now
        return true
    }

    private fun postPlaceNotification(
        title: String,
        body: String,
        settings: AppSettings?,
    ) {
        ensurePlacesChannel()
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val slot = nextPlaceSlot
        nextPlaceSlot = (nextPlaceSlot + 1) % MAX_CONCURRENT_PLACE_NOTIFS
        val notifId = PLACE_NOTIF_ID + slot
        val openIntent = PendingIntent.getActivity(
            appContext,
            PLACE_OPEN_REQ_BASE + slot,
            Intent(appContext, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val silent = settings != null &&
            settings.quietHoursEnabled &&
            isWithinQuietHours(settings.quietHoursStartHour, settings.quietHoursEndHour)
        val builder = NotificationCompat.Builder(appContext, PLACES_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor("#E11D48".toColorInt())
            .setContentTitle(title)
            .setContentText(body)
            .setPriority(if (silent) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setSilent(silent)
            .setAutoCancel(true)
            .setContentIntent(openIntent)
        val publicVersion = NotificationCompat.Builder(appContext, PLACES_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor("#E11D48".toColorInt())
            .setContentTitle("Together P2P")
            .setContentText("Обновление места")
            .setSilent(true)
            .build()
        builder.setPublicVersion(publicVersion)
        runCatching { nm.notify(notifId, builder.build()) }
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
            lightColor = "#E11D48".toColorInt()
        }
        nm.createNotificationChannel(channel)
    }

    companion object {
        const val CHANNEL_ID = "together_love_pulses"
        const val PLACES_CHANNEL_ID = "together_shared_places"
        const val NOTIFICATION_BASE_ID = 2001
        const val PLACE_NOTIF_ID = 2100
        const val LOW_BATTERY_NOTIF_ID = 2200
        const val TIMED_PAUSE_NOTIF_ID = 2300
        const val LOW_BATTERY_ALERT_PCT = 15
        private const val LOW_BATTERY_RESET_PCT = 25
        private const val PLACE_ALERT_COOLDOWN_MS = 3 * 60_000L
        private const val OPEN_REQ_BASE = 12_000
        private const val REPLY_REQ_BASE = 13_000
        private const val REPLY_WAVE_REQ_BASE = 13_200
        private const val REPLY_ASK_REQ_BASE = 13_400
        private const val PLACE_OPEN_REQ_BASE = 14_000
        private const val LOW_BATTERY_REQ_CODE = 14_500
        private const val TIMED_PAUSE_REQ_CODE = 14_600
        private const val MAX_DEDUPE_SEQ_CACHE = 32
        private const val MAX_CONCURRENT_PULSE_NOTIFS = 16
        private const val MAX_CONCURRENT_PLACE_NOTIFS = 4

        fun isWithinQuietHours(
            startHour: Int,
            endHour: Int,
            nowHour: Int = Calendar.getInstance().get(Calendar.HOUR_OF_DAY),
        ): Boolean {
            val s = startHour.coerceIn(0, 23)
            val e = endHour.coerceIn(0, 23)
            if (s == e) return false
            return if (s < e) {
                nowHour in s until e
            } else {
                nowHour >= s || nowHour < e
            }
        }
    }
}
