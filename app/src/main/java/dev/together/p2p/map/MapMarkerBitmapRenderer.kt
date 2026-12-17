package dev.together.p2p.map

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.LruCache
import java.io.File
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Renders hardware-crisp Bitmap markers (circular profile portraits, initial monograms,
 * battery/online badges, "Together Heart" paired badges, and connecting arc distance pills)
 * so MapLibre never depends on remote font PBF glyphs.
 */
class MapMarkerBitmapRenderer(private val density: Float) {
    private val cache = object : LruCache<String, Bitmap>(32) {
        override fun entryRemoved(evicted: Boolean, key: String?, oldValue: Bitmap?, newValue: Bitmap?) {
            // Leave bitmaps to GC safely so MapLibre native Style doesn't sample recycled pixels
        }
    }

    private fun dp(v: Float): Float = (v * density).coerceAtLeast(1f)
    private fun dpInt(v: Float): Int = dp(v).roundToInt().coerceAtLeast(2)

    fun renderIndividualPin(
        cacheKey: String,
        displayName: String,
        avatarPath: String?,
        isSelf: Boolean,
        isOnline: Boolean,
        isPaused: Boolean,
        batteryPct: Int?,
    ): Bitmap {
        cache.get(cacheKey)?.let { return it }

        val avatarDiameter = dp(48f)
        val borderWidth = dp(3f)
        val pointerH = dp(8f)
        val pillH = dp(20f)
        val topPad = dp(6f)
        val sidePad = dp(10f)

        val cleanName = displayName.ifBlank { if (isSelf) "Я" else "Партнёр" }.take(12)
        val pillLabel = buildString {
            append(cleanName)
            if (batteryPct != null && !isPaused) {
                append(" · ")
                append(batteryPct)
                append('%')
            }
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#2A1520")
            textSize = dp(11f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        val pillTextW = textPaint.measureText(pillLabel)
        val pillW = (pillTextW + dp(16f)).coerceAtLeast(avatarDiameter + dp(12f))
        val totalW = (maxOf(avatarDiameter, pillW) + sidePad * 2f).roundToInt()
        val totalH = (topPad + avatarDiameter + pointerH + dp(4f) + pillH + dp(4f)).roundToInt()

        val bmp = Bitmap.createBitmap(totalW, totalH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val cx = totalW / 2f
        val cy = topPad + avatarDiameter / 2f
        val r = avatarDiameter / 2f

        val ringColor = when {
            isPaused -> Color.parseColor("#9E8E96")
            isSelf -> Color.parseColor("#2563EB")
            else -> Color.parseColor("#E11D48")
        }

        // Shadow + outer white halo + colored ring
        val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(60, 20, 10, 15)
        }
        canvas.drawCircle(cx, cy + dp(2f), r + dp(1.5f), shadowPaint)

        // Bottom pointer triangle anchored behind circle
        val tipY = topPad + avatarDiameter + pointerH
        val triPath = Path().apply {
            moveTo(cx - dp(8f), cy + r - dp(5f))
            lineTo(cx, tipY)
            lineTo(cx + dp(8f), cy + r - dp(5f))
            close()
        }
        val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ringColor }
        canvas.drawPath(triPath, ringPaint)

        val whitePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        canvas.drawCircle(cx, cy, r + borderWidth, whitePaint)
        canvas.drawCircle(cx, cy, r + dp(1.5f), ringPaint)

        drawAvatarOrMonogram(
            canvas = canvas,
            cx = cx,
            cy = cy,
            radius = r - dp(1.5f),
            avatarPath = avatarPath,
            label = cleanName,
            isSelf = isSelf,
            isPaused = isPaused,
        )

        // Online / Paused badge at bottom-right of portrait
        val dotR = dp(6f)
        val dotX = cx + r * 0.72f
        val dotY = cy + r * 0.72f
        canvas.drawCircle(dotX, dotY, dotR + dp(1.5f), whitePaint)
        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = when {
                isPaused -> Color.parseColor("#9CA3AF")
                isOnline -> Color.parseColor("#16A34A")
                else -> Color.parseColor("#F59E0B")
            }
        }
        canvas.drawCircle(dotX, dotY, dotR, dotPaint)

        // Frosted name capsule below pin tip
        val pillTop = tipY + dp(2f)
        val pillRect = RectF(cx - pillW / 2f, pillTop, cx + pillW / 2f, pillTop + pillH)
        val pillBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(242, 255, 250, 251)
        }
        val pillBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1f)
            color = Color.argb(90, Color.red(ringColor), Color.green(ringColor), Color.blue(ringColor))
        }
        canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, shadowPaint)
        canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, pillBg)
        canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, pillBorder)

        val fm = textPaint.fontMetrics
        val baseline = pillRect.centerY() - (fm.ascent + fm.descent) / 2f
        canvas.drawText(pillLabel, cx, baseline, textPaint)

        cache.put(cacheKey, bmp)
        return bmp
    }

    fun renderTogetherHeartPin(
        selfName: String,
        selfAvatarPath: String?,
        partnerName: String,
        partnerAvatarPath: String?,
        selfAvatarSha256: String? = null,
        partnerAvatarSha256: String? = null,
    ): Bitmap {
        val key = "together|$selfName|$selfAvatarSha256|$selfAvatarPath|$partnerName|$partnerAvatarSha256|$partnerAvatarPath"
        cache.get(key)?.let { return it }

        val sName = selfName.ifBlank { "Я" }.take(10)
        val pName = partnerName.ifBlank { "Партнёр" }.take(10)
        val caption = "$sName ♥ $pName"

        val avatarD = dp(44f)
        val r = avatarD / 2f
        val sep = dp(34f)
        val pillH = dp(22f)
        val topPad = dp(8f)

        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#4C0519")
            textSize = dp(11.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        val pillW = maxOf(dp(116f), textPaint.measureText(caption) + dp(20f))
        val width = maxOf(pillW + dp(16f), sep + avatarD + dp(24f)).roundToInt()
        val height = (topPad + avatarD + dp(14f) + pillH + dp(6f)).roundToInt()

        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val cx = width / 2f
        val cy = topPad + r

        // Warm romantic glow behind cluster
        val auraPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(55, 225, 29, 72)
        }
        canvas.drawOval(
            cx - sep / 2f - r - dp(8f),
            cy - r - dp(6f),
            cx + sep / 2f + r + dp(8f),
            cy + r + dp(6f),
            auraPaint,
        )

        val whitePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        val rosePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#E11D48") }
        val leftX = cx - sep / 2f
        val rightX = cx + sep / 2f

        // Self circle (left)
        canvas.drawCircle(leftX, cy, r + dp(3f), whitePaint)
        canvas.drawCircle(leftX, cy, r + dp(1.2f), Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#2563EB") })
        drawAvatarOrMonogram(canvas, leftX, cy, r - dp(1.5f), selfAvatarPath, sName, isSelf = true, isPaused = false)

        // Partner circle (right)
        canvas.drawCircle(rightX, cy, r + dp(3f), whitePaint)
        canvas.drawCircle(rightX, cy, r + dp(1.2f), rosePaint)
        drawAvatarOrMonogram(canvas, rightX, cy, r - dp(1.5f), partnerAvatarPath, pName, isSelf = false, isPaused = false)

        // Central Ruby Heart medallion joining both
        val heartR = dp(12f)
        canvas.drawCircle(cx, cy + dp(6f), heartR + dp(2f), whitePaint)
        canvas.drawCircle(cx, cy + dp(6f), heartR, rosePaint)
        drawHeartShape(canvas, cx, cy + dp(6.5f), dp(7f), Color.WHITE)

        // Capsule label below
        val pillTop = topPad + avatarD + dp(10f)
        val pillRect = RectF(cx - pillW / 2f, pillTop, cx + pillW / 2f, pillTop + pillH)
        val pillBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FFF1F2") }
        val pillStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1.2f)
            color = Color.parseColor("#FDA4AF")
        }
        canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, pillBg)
        canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, pillStroke)

        val fm = textPaint.fontMetrics
        canvas.drawText(caption, cx, pillRect.centerY() - (fm.ascent + fm.descent) / 2f, textPaint)

        cache.put(key, bmp)
        return bmp
    }

    fun renderDistancePill(distanceText: String, isTogether: Boolean): Bitmap {
        val label = if (isTogether) "♥ Рядом" else "♥ $distanceText"
        val key = "dist|$label"
        cache.get(key)?.let { return it }

        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isTogether) Color.WHITE else Color.parseColor("#9F1239")
            textSize = dp(11.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        val w = (textPaint.measureText(label) + dp(20f)).roundToInt().coerceAtLeast(dpInt(54f))
        val h = dpInt(24f)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val rect = RectF(dp(1f), dp(1f), w - dp(1f), h - dp(1f))

        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isTogether) Color.parseColor("#E11D48") else Color.argb(242, 255, 241, 242)
        }
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1f)
            color = if (isTogether) Color.WHITE else Color.parseColor("#FB7185")
        }
        canvas.drawRoundRect(rect, rect.height() / 2f, rect.height() / 2f, bg)
        canvas.drawRoundRect(rect, rect.height() / 2f, rect.height() / 2f, stroke)

        val fm = textPaint.fontMetrics
        canvas.drawText(label, w / 2f, rect.centerY() - (fm.ascent + fm.descent) / 2f, textPaint)

        cache.put(key, bmp)
        return bmp
    }

    private fun drawAvatarOrMonogram(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        avatarPath: String?,
        label: String,
        isSelf: Boolean,
        isPaused: Boolean,
    ) {
        val decoded = decodeAvatarSafely(avatarPath, (radius * 2.2f).roundToInt().coerceAtLeast(64))
        if (decoded != null) {
            val size = min(decoded.width, decoded.height)
            val xOff = (decoded.width - size) / 2
            val yOff = (decoded.height - size) / 2
            val square = Bitmap.createBitmap(decoded, xOff, yOff, size, size)
            val scaled = Bitmap.createScaledBitmap(square, (radius * 2f).roundToInt().coerceAtLeast(16), (radius * 2f).roundToInt().coerceAtLeast(16), true)
            val shader = BitmapShader(scaled, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            val matrix = android.graphics.Matrix().apply {
                setTranslate(cx - radius, cy - radius)
            }
            shader.setLocalMatrix(matrix)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.shader = shader
                if (isPaused) alpha = 150
            }
            canvas.drawCircle(cx, cy, radius, paint)
            if (square !== decoded) square.recycle()
            if (scaled !== square) scaled.recycle()
            decoded.recycle()
            return
        }

        val cStart = when {
            isPaused -> Color.parseColor("#CBD5E1")
            isSelf -> Color.parseColor("#3B82F6")
            else -> Color.parseColor("#FB7185")
        }
        val cEnd = when {
            isPaused -> Color.parseColor("#94A3B8")
            isSelf -> Color.parseColor("#1D4ED8")
            else -> Color.parseColor("#E11D48")
        }
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(cx, cy - radius, cx, cy + radius, cStart, cEnd, Shader.TileMode.CLAMP)
        }
        canvas.drawCircle(cx, cy, radius, bgPaint)

        val initial = label.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"
        val initPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = radius * 0.95f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        val fm = initPaint.fontMetrics
        canvas.drawText(initial, cx, cy - (fm.ascent + fm.descent) / 2f, initPaint)
    }

    private fun drawHeartShape(canvas: Canvas, cx: Float, cy: Float, size: Float, color: Int) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
        val p = Path().apply {
            moveTo(cx, cy + size * 0.72f)
            cubicTo(
                cx - size * 1.15f, cy - size * 0.05f,
                cx - size * 0.65f, cy - size * 0.95f,
                cx, cy - size * 0.35f,
            )
            cubicTo(
                cx + size * 0.65f, cy - size * 0.95f,
                cx + size * 1.15f, cy - size * 0.05f,
                cx, cy + size * 0.72f,
            )
            close()
        }
        canvas.drawPath(p, paint)
    }

    private fun decodeAvatarSafely(path: String?, targetPx: Int): Bitmap? {
        if (path.isNullOrBlank()) return null
        val f = File(path)
        if (!f.exists() || f.length() <= 0L) return null
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(f.absolutePath, bounds)
            val minDim = min(bounds.outWidth, bounds.outHeight).coerceAtLeast(1)
            var sample = 1
            while ((minDim / (sample * 2)) >= targetPx) {
                sample *= 2
            }
            BitmapFactory.Options().apply { inSampleSize = sample }.let {
                BitmapFactory.decodeFile(f.absolutePath, it)
            }
        }.getOrNull()
    }

    fun renderSharedPlacePin(
        cacheKey: String,
        name: String,
        emoji: String,
    ): Bitmap {
        cache.get(cacheKey)?.let { return it }
        val cleanEmoji = emoji.trim().ifBlank { "📍" }.take(4)
        val cleanName = name.trim().ifBlank { "Место" }.take(14)
        val label = "$cleanEmoji $cleanName"

        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#881337")
            textSize = dp(11f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        val textW = textPaint.measureText(label)
        val pillH = dp(24f)
        val pillW = (textW + dp(18f)).coerceAtLeast(dp(44f))
        val pad = dp(4f)
        val totalW = (pillW + pad * 2f).roundToInt()
        val totalH = (pillH + pad * 2f).roundToInt()

        val bmp = Bitmap.createBitmap(totalW, totalH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val rect = RectF(pad, pad, pad + pillW, pad + pillH)
        val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(45, 30, 10, 20) }
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(238, 255, 241, 246) }
        val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1.2f)
            color = Color.parseColor("#FDA4AF")
        }
        canvas.drawRoundRect(RectF(rect.left, rect.top + dp(1f), rect.right, rect.bottom + dp(1f)), pillH / 2f, pillH / 2f, shadow)
        canvas.drawRoundRect(rect, pillH / 2f, pillH / 2f, bg)
        canvas.drawRoundRect(rect, pillH / 2f, pillH / 2f, border)

        val fm = textPaint.fontMetrics
        canvas.drawText(label, rect.centerX(), rect.centerY() - (fm.ascent + fm.descent) / 2f, textPaint)
        cache.put(cacheKey, bmp)
        return bmp
    }

    fun clear() {
        cache.evictAll()
    }
}
