package dev.together.p2p.widget

import android.Manifest
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Shader
import android.view.View
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import androidx.core.graphics.toColorInt
import androidx.core.graphics.withTranslation
import dev.together.p2p.MainActivity
import dev.together.p2p.R
import dev.together.p2p.TogetherApp
import dev.together.p2p.location.GeoMath
import dev.together.p2p.location.RomanticStatsCalculator
import dev.together.p2p.map.DistanceFormatter
import dev.together.p2p.map.MapProximityPolicy
import dev.together.p2p.storage.PartnerStateEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.time.LocalDate
import kotlin.math.min

/**
 * Privacy-preserving native AppWidget showing the partner's live distance/status,
 * optional mood note or shared place, days together, and a one-tap ❤️ pulse button.
 */
class TogetherWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        val pending = goAsync()
        val appContext = context.applicationContext
        widgetScope.launch {
            try {
                refreshWidgetsBlocking(appContext, appWidgetManager, appWidgetIds)
            } finally {
                pending.finish()
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val act = intent.action
        if (act == Intent.ACTION_DATE_CHANGED || act == Intent.ACTION_TIMEZONE_CHANGED) {
            val pending = goAsync()
            val appContext = context.applicationContext
            widgetScope.launch {
                try {
                    refreshAllBlocking(appContext)
                } finally {
                    pending.finish()
                }
            }
        }
    }

    companion object {
        const val ACTION_WIDGET_SEND_LOVE = "dev.together.p2p.action.WIDGET_SEND_LOVE"
        private const val AVATAR_TARGET_PX = 144
        private val widgetScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        fun refreshAll(context: Context) {
            val appContext = context.applicationContext
            widgetScope.launch {
                refreshAllBlocking(appContext)
            }
        }

        suspend fun refreshAllBlocking(context: Context) {
            val appContext = context.applicationContext
            val mgr = runCatching { AppWidgetManager.getInstance(appContext) }.getOrNull() ?: return
            val ids = runCatching {
                mgr.getAppWidgetIds(ComponentName(appContext, TogetherWidgetProvider::class.java))
            }.getOrNull() ?: return
            if (ids.isEmpty()) return
            refreshWidgetsBlocking(appContext, mgr, ids)
        }

        private suspend fun refreshWidgetsBlocking(
            context: Context,
            manager: AppWidgetManager,
            appWidgetIds: IntArray,
        ) {
            val container = runCatching { TogetherApp.from(context).container }.getOrNull() ?: return
            if (container.isWiping) return
            val pair = container.prefsStore.loadPairConfig()
            val settings = container.prefsStore.loadSettings()
            val partner = if (pair != null && pair.sasVerified) {
                runCatching { container.partnerDao().getPartnerState() }.getOrNull()
            } else null

            val hasLocPerm = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_FINE_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED || ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED

            val fix = container.locationEngine.latestFix.value
                ?: if (hasLocPerm) {
                    runCatching { container.locationEngine.seedFromLastKnownIfEmpty(notifyListeners = false) }.getOrNull()
                } else null

            val days = RomanticStatsCalculator.calculateRelationshipDays(
                startEpochDay = settings.relationshipStartEpochDay,
                todayEpochDay = LocalDate.now().toEpochDay(),
            )
            val now = System.currentTimeMillis()
            val partnerName = partner?.displayName?.takeIf { it.isNotBlank() } ?: "Для двоих"
            val sharedAvatarBitmap = renderAvatarBitmap(
                avatarPath = if (settings.appLockEnabled) null else partner?.avatarPath,
                name = partnerName,
            )

            for (id in appWidgetIds) {
                val rv = buildRemoteViews(
                    context = context,
                    widgetId = id,
                    partner = partner,
                    selfLat = fix?.lat,
                    selfLng = fix?.lng,
                    selfPaused = settings.isInvisiblePaused,
                    relationshipDays = days,
                    nowUtcMs = now,
                    hideSensitiveDetails = settings.appLockEnabled,
                    preRenderedAvatar = sharedAvatarBitmap,
                )
                runCatching { manager.updateAppWidget(id, rv) }
            }
        }

        fun buildRemoteViews(
            context: Context,
            widgetId: Int,
            partner: PartnerStateEntity?,
            selfLat: Double?,
            selfLng: Double?,
            selfPaused: Boolean,
            relationshipDays: Long?,
            nowUtcMs: Long = System.currentTimeMillis(),
            hideSensitiveDetails: Boolean = false,
            preRenderedAvatar: Bitmap? = null,
        ): RemoteViews {
            val rv = RemoteViews(context.packageName, R.layout.widget_together)

            val partnerName = if (hideSensitiveDetails && partner != null) {
                "Заблокировано 🔒"
            } else {
                partner?.displayName?.takeIf { it.isNotBlank() } ?: "Для двоих"
            }
            rv.setTextViewText(R.id.widget_name, partnerName)

            if (!hideSensitiveDetails && partner != null && relationshipDays != null && relationshipDays > 0L) {
                rv.setViewVisibility(R.id.widget_days, View.VISIBLE)
                rv.setTextViewText(R.id.widget_days, "💞 $relationshipDays дн.")
            } else {
                rv.setViewVisibility(R.id.widget_days, View.GONE)
            }

            val distanceMeters = if (partner?.lat != null && partner.lng != null && selfLat != null && selfLng != null) {
                GeoMath.distanceMeters(selfLat, selfLng, partner.lat, partner.lng)
            } else null
            val isTogether = !selfPaused && partner?.isPaused == false && distanceMeters != null &&
                distanceMeters <= MapProximityPolicy.TOGETHER_DISTANCE_METERS

            val distText = when {
                partner == null -> "Нет активной пары"
                hideSensitiveDetails -> "Откройте приложение для просмотра"
                selfPaused -> "Вы в Невидимке"
                partner.isPaused -> "Партнёр в Невидимке"
                isTogether -> "Вместе ❤️ (${DistanceFormatter.formatDistance(distanceMeters)})"
                distanceMeters != null -> "${DistanceFormatter.formatDistance(distanceMeters)} • ${
                    DistanceFormatter.formatRelativeAge(partner.lastSeenUtcMs, nowUtcMs)
                }"
                partner.lastSeenUtcMs > 0L -> DistanceFormatter.formatRelativeAge(partner.lastSeenUtcMs, nowUtcMs)
                else -> "Ожидание координат…"
            }
            rv.setTextViewText(R.id.widget_distance, distText)

            val suppressPrivateDetails = partner == null || selfPaused || partner.isPaused || hideSensitiveDetails
            val activeMood = if (!suppressPrivateDetails) {
                partner.moodText?.takeIf {
                    it.isNotBlank() && (partner.moodExpiresAtUtcMs == 0L || partner.moodExpiresAtUtcMs > nowUtcMs)
                }
            } else null
            val subLine = when {
                suppressPrivateDetails -> null
                activeMood != null -> "${partner.moodEmoji.orEmpty().ifBlank { "💭" }} $activeMood".trim()
                !partner.currentPlaceName.isNullOrBlank() ->
                    "${partner.currentPlaceEmoji.orEmpty().ifBlank { "📍" }} ${partner.currentPlaceName}"
                else -> null
            }
            if (!subLine.isNullOrBlank()) {
                rv.setViewVisibility(R.id.widget_mood_or_place, View.VISIBLE)
                rv.setTextViewText(R.id.widget_mood_or_place, subLine)
            } else {
                rv.setViewVisibility(R.id.widget_mood_or_place, View.GONE)
            }

            val batteryPct = if (!suppressPrivateDetails) partner.batteryPct else null
            if (batteryPct != null) {
                val bolt = if (partner?.isCharging == true) "⚡ " else ""
                rv.setViewVisibility(R.id.widget_battery, View.VISIBLE)
                rv.setTextViewText(R.id.widget_battery, "🔋 $bolt$batteryPct%")
            } else {
                rv.setViewVisibility(R.id.widget_battery, View.GONE)
            }

            val avatar = preRenderedAvatar ?: renderAvatarBitmap(
                avatarPath = if (hideSensitiveDetails || partner == null) null else partner.avatarPath,
                name = partnerName,
            )
            rv.setImageViewBitmap(R.id.widget_avatar, avatar)

            val openIntent = PendingIntent.getActivity(
                context,
                10_000 + widgetId,
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            rv.setOnClickPendingIntent(R.id.widget_root, openIntent)

            if (partner != null && !hideSensitiveDetails) {
                rv.setViewVisibility(R.id.widget_love_btn, View.VISIBLE)
                val loveIntent = PendingIntent.getBroadcast(
                    context,
                    20_000 + widgetId,
                    Intent(context, WidgetActionReceiver::class.java).apply {
                        action = ACTION_WIDGET_SEND_LOVE
                    },
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                rv.setOnClickPendingIntent(R.id.widget_love_btn, loveIntent)
            } else {
                rv.setViewVisibility(R.id.widget_love_btn, View.GONE)
            }
            return rv
        }

        private fun renderAvatarBitmap(avatarPath: String?, name: String): Bitmap {
            val size = AVATAR_TARGET_PX
            val out = createBitmap(size, size)
            val canvas = Canvas(out)
            val r = size / 2f
            val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = "#E11D48".toColorInt() }
            canvas.drawCircle(r, r, r, ringPaint)

            val whitePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
            canvas.drawCircle(r, r, r - 6f, whitePaint)

            val innerR = r - 10f
            val src = decodeDownsampledAvatar(avatarPath, (innerR * 2f).toInt())
            if (src != null && src.width > 0 && src.height > 0) {
                val side = min(src.width, src.height)
                val crop = Bitmap.createBitmap(
                    src,
                    (src.width - side) / 2,
                    (src.height - side) / 2,
                    side,
                    side,
                )
                val scaled = crop.scale((innerR * 2f).toInt(), (innerR * 2f).toInt())
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    shader = BitmapShader(scaled, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                }
                canvas.withTranslation(r - innerR, r - innerR) {
                    drawCircle(innerR, innerR, innerR, paint)
                }
                if (crop !== src) crop.recycle()
                if (scaled !== crop) scaled.recycle()
                src.recycle()
            } else {
                val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = "#FFE4EC".toColorInt() }
                canvas.drawCircle(r, r, innerR, bg)
                val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = "#BE123C".toColorInt()
                    textSize = size * 0.36f
                    textAlign = Paint.Align.CENTER
                    isFakeBoldText = true
                }
                val ch = name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "♥"
                val fm = text.fontMetrics
                canvas.drawText(ch, r, r - (fm.ascent + fm.descent) / 2f, text)
            }
            return out
        }

        private fun decodeDownsampledAvatar(avatarPath: String?, reqSize: Int): Bitmap? =
            dev.together.p2p.storage.AvatarProcessor.decodeAvatarBitmap(avatarPath, reqSize)
    }
}
