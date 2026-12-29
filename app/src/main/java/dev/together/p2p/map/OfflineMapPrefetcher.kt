package dev.together.p2p.map

import android.content.Context
import android.net.Uri
import dev.together.p2p.tor.TorHttpProxyConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Cache
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.asinh
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.tan

data class TileCoord(val z: Int, val x: Int, val y: Int)

data class OfflinePrefetchResult(
    val downloadedTiles: Int,
    val totalTiles: Int,
    val failedTiles: Int,
    val message: String,
)

/**
 * Prefetches OpenFreeMap vector tiles, sprites, and Latin/Cyrillic glyph blocks into the shared
 * [MapTileCacheProvider] OkHttp cache strictly bounded by [MapTilePolicy.OPENFREEMAP_MAX_TILES] and
 * [MapTilePolicy.OPENFREEMAP_MAX_BYTES], honoring Tor proxy & DNS-blocking rules when [tilesOverTor] is enabled.
 */
object OfflineMapPrefetcher {
    private const val ESTIMATED_BYTES_PER_VECTOR_TILE = 16_000L
    private val OFFLINE_GLYPH_RANGES = listOf("0-255", "256-511", "1024-1279")

    fun estimateTilesForCity(
        centerLat: Double,
        centerLng: Double,
        radiusKm: Double = 3.0,
        minZoom: Int = 11,
        maxZoom: Int = 15,
    ): List<TileCoord> {
        if (!centerLat.isFinite() || !centerLng.isFinite() ||
            centerLat !in -85.0..85.0 || centerLng !in -180.0..180.0
        ) {
            return emptyList()
        }
        val clampedRadiusKm = radiusKm.coerceIn(0.5, 10.0)
        val latDelta = clampedRadiusKm / 111.0
        val lngDelta = clampedRadiusKm / (111.0 * cos(Math.toRadians(centerLat)).coerceAtLeast(0.2))
        val north = (centerLat + latDelta).coerceIn(-85.0, 85.0)
        val south = (centerLat - latDelta).coerceIn(-85.0, 85.0)
        val west = (centerLng - lngDelta).coerceIn(-180.0, 180.0)
        val east = (centerLng + lngDelta).coerceIn(-180.0, 180.0)

        val result = mutableListOf<TileCoord>()
        for (z in minZoom.coerceIn(8, 16)..maxZoom.coerceIn(minZoom, 15)) {
            val minX = lonToTileX(west, z)
            val maxX = lonToTileX(east, z)
            val minY = latToTileY(north, z)
            val maxY = latToTileY(south, z)
            for (x in minX..maxX) {
                for (y in minY..maxY) {
                    result += TileCoord(z, x, y)
                    if (result.size > MapTilePolicy.OPENFREEMAP_MAX_TILES) {
                        return result
                    }
                }
            }
        }
        return result
    }

    fun checkTileBudget(tileCount: Int): OfflineCheckResult =
        MapTilePolicy.validateOfflineRequest(
            estimatedTiles = tileCount,
            estimatedBytes = tileCount.toLong() * ESTIMATED_BYTES_PER_VECTOR_TILE,
        )

    fun extractAuxiliaryAssetUrls(styleJson: String): List<String> = runCatching {
        val root = JSONObject(styleJson)
        val urls = linkedSetOf<String>()

        when (val spriteRaw = root.opt("sprite")) {
            is String -> addSpriteUrls(spriteRaw.trim(), urls)
            is JSONArray -> {
                for (i in 0 until spriteRaw.length()) {
                    val obj = spriteRaw.optJSONObject(i)
                    val sUrl = obj?.optString("url")?.trim().orEmpty()
                    addSpriteUrls(sUrl, urls)
                }
            }
        }

        val glyphsTemplate = root.optString("glyphs").trim()
        if ((glyphsTemplate.startsWith("https://") || glyphsTemplate.startsWith("http://")) &&
            glyphsTemplate.contains("{fontstack}") &&
            glyphsTemplate.contains("{range}")
        ) {
            val fontStacks = linkedSetOf<String>()
            val layers = root.optJSONArray("layers") ?: JSONArray()
            for (i in 0 until layers.length()) {
                val layout = layers.optJSONObject(i)?.optJSONObject("layout") ?: continue
                extractFontStacksFromJson(layout.opt("text-font"), fontStacks)
            }
            if (fontStacks.isEmpty()) {
                fontStacks += "Noto Sans Regular"
                fontStacks += "Noto Sans Bold"
            }
            for (stack in fontStacks.take(8)) {
                val encodedStack = runCatching { Uri.encode(stack, ",") }.getOrDefault(stack.replace(" ", "%20"))
                for (range in OFFLINE_GLYPH_RANGES) {
                    urls += glyphsTemplate
                        .replace("{fontstack}", encodedStack)
                        .replace("{range}", range)
                }
            }
        }
        urls.toList()
    }.getOrDefault(emptyList())

    private fun addSpriteUrls(sprite: String, urls: MutableSet<String>) {
        if (sprite.startsWith("https://") || sprite.startsWith("http://")) {
            urls += "$sprite.json"
            urls += "$sprite.png"
            urls += "$sprite@2x.json"
            urls += "$sprite@2x.png"
        }
    }

    private fun extractFontStacksFromJson(node: Any?, out: MutableSet<String>) {
        if (node !is JSONArray || node.length() == 0) return
        val firstStr = (node.opt(0) as? String)?.trim()
        if (firstStr == "literal") {
            val inner = node.opt(1)
            if (inner is JSONArray) {
                collectPureStringStack(inner, out)
            } else if (inner is String && inner.isNotBlank()) {
                out += inner.trim()
            }
            return
        }
        val expressionOps = setOf(
            "case", "match", "step", "interpolate", "interpolate-hcl", "interpolate-lab",
            "coalesce", "let", "var", "get", "has", "at", "in", "==", "!=", "<", "<=",
            ">", ">=", "!", "all", "any", "to-string", "concat", "format", "switch",
        )
        if (firstStr != null && firstStr.lowercase() in expressionOps) {
            for (i in 1 until node.length()) {
                extractFontStacksFromJson(node.opt(i), out)
            }
            return
        }
        var hasNestedArray = false
        for (i in 0 until node.length()) {
            if (node.opt(i) is JSONArray) {
                hasNestedArray = true
                extractFontStacksFromJson(node.opt(i), out)
            }
        }
        if (!hasNestedArray) {
            collectPureStringStack(node, out)
        }
    }

    private fun collectPureStringStack(arr: JSONArray, out: MutableSet<String>) {
        val stack = (0 until arr.length())
            .mapNotNull { idx -> (arr.opt(idx) as? String)?.trim()?.takeIf { it.isNotEmpty() } }
        if (stack.isNotEmpty() && stack.size == arr.length()) {
            out += stack.joinToString(",")
        }
    }

    suspend fun prefetchAround(
        context: Context,
        styleUrl: String,
        centerLat: Double,
        centerLng: Double,
        radiusKm: Double = 3.0,
        tilesOverTor: Boolean,
        torProxyConfig: TorHttpProxyConfig?,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): OfflinePrefetchResult = withContext(Dispatchers.IO) {
        val trimmedStyleUrl = styleUrl.trim()
        val isHttpStyle = trimmedStyleUrl.startsWith("https://") || trimmedStyleUrl.startsWith("http://")
        val isFileStyle = trimmedStyleUrl.startsWith("file://")
        if (!isHttpStyle && !isFileStyle) {
            return@withContext OfflinePrefetchResult(
                0,
                0,
                0,
                "Поддерживаются только URL стиля https://, http:// или локальные file://.",
            )
        }
        if (tilesOverTor && isHttpStyle && torProxyConfig == null) {
            return@withContext OfflinePrefetchResult(
                downloadedTiles = 0,
                totalTiles = 0,
                failedTiles = 0,
                message = "Дождитесь подключения Tor или отключите загрузку тайлов через Tor.",
            )
        }
        val tiles = estimateTilesForCity(centerLat, centerLng, radiusKm = radiusKm)
        if (tiles.isEmpty()) {
            return@withContext OfflinePrefetchResult(0, 0, 0, "Недоступны корректные координаты центра карты.")
        }
        when (val check = checkTileBudget(tiles.size)) {
            is OfflineCheckResult.RejectedTileLimit ->
                return@withContext OfflinePrefetchResult(0, tiles.size, 0, "Область превышает лимит ${check.maxTiles} тайлов.")
            is OfflineCheckResult.RejectedSizeLimit ->
                return@withContext OfflinePrefetchResult(0, tiles.size, 0, "Оценка кэша превышает лимит 50 МБ.")
            OfflineCheckResult.Allowed -> Unit
        }

        // Reuse the single process-wide MapLibre cache — never open/close a second Cache on the same directory.
        val cache: Cache = MapTileCacheProvider.get(context)
        val client = buildClient(cache, tilesOverTor, torProxyConfig)
        try {
            val styleJsonText = if (isFileStyle) {
                val localPath = Uri.parse(trimmedStyleUrl).path.orEmpty()
                val f = File(localPath)
                if (!f.exists() || !f.isFile || !f.canRead()) {
                    return@withContext OfflinePrefetchResult(
                        0,
                        tiles.size,
                        tiles.size,
                        "Локальный файл стиля не найден или недоступен.",
                    )
                }
                f.readText(Charsets.UTF_8)
            } else {
                val styleReq = Request.Builder().url(trimmedStyleUrl).build()
                executeCancellable(client, styleReq).use { resp ->
                    if (!resp.isSuccessful) {
                        return@withContext OfflinePrefetchResult(
                            0,
                            tiles.size,
                            tiles.size,
                            "Не удалось загрузить стиль карты (HTTP ${resp.code}).",
                        )
                    }
                    resp.body?.string().orEmpty()
                }
            }

            val auxUrls = extractAuxiliaryAssetUrls(styleJsonText)
            val templateUrl = resolveVectorTileTemplate(client, styleJsonText)
            val semaphore = Semaphore(MapTilePolicy.OPENFREEMAP_MAX_CONCURRENT_REQUESTS)
            val tileUrls = if (templateUrl != null) {
                tiles.map { tile ->
                    templateUrl
                        .replace("{z}", tile.z.toString())
                        .replace("{x}", tile.x.toString())
                        .replace("{y}", tile.y.toString())
                }
            } else emptyList()

            val totalWork = auxUrls.size + tileUrls.size
            val doneCount = AtomicInteger(0)
            val auxOk = AtomicInteger(0)
            val auxFailed = AtomicInteger(0)

            // Prefetch sprites and Latin/Cyrillic glyphs cleanly with bounded parallelism.
            coroutineScope {
                auxUrls.map { assetUrl ->
                    async {
                        semaphore.withPermit {
                            currentCoroutineContext().ensureActive()
                            val okAsset = try {
                                executeCancellable(client, Request.Builder().url(assetUrl).build()).use { resp ->
                                    resp.body?.bytes()
                                    resp.isSuccessful
                                }
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Throwable) {
                                false
                            }
                            if (okAsset) auxOk.incrementAndGet() else auxFailed.incrementAndGet()
                            currentCoroutineContext().ensureActive()
                            val done = doneCount.incrementAndGet()
                            if (done % 4 == 0 || done == totalWork) {
                                onProgress(done, totalWork.coerceAtLeast(1))
                            }
                        }
                    }
                }.awaitAll()
            }

            if (templateUrl == null) {
                val auxSummary = if (auxFailed.get() > 0) {
                    " (ресурсов: ${auxOk.get()} загружено, ${auxFailed.get()} с ошибкой)"
                } else ""
                return@withContext OfflinePrefetchResult(
                    0,
                    tiles.size,
                    auxFailed.get(),
                    "Стиль и шрифты сохранены$auxSummary; URL шаблона тайлов не найден в этом провайдере.",
                )
            }

            val ok = AtomicInteger(0)
            val failed = AtomicInteger(0)
            coroutineScope {
                tileUrls.map { tileUrl ->
                    async {
                        semaphore.withPermit {
                            currentCoroutineContext().ensureActive()
                            val fetched = try {
                                executeCancellable(client, Request.Builder().url(tileUrl).build()).use { resp ->
                                    resp.body?.bytes()
                                    resp.isSuccessful
                                }
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Throwable) {
                                false
                            }
                            if (fetched) ok.incrementAndGet() else failed.incrementAndGet()
                            currentCoroutineContext().ensureActive()
                            val done = doneCount.incrementAndGet()
                            if (done % 5 == 0 || done == totalWork) {
                                onProgress(done, totalWork)
                            }
                        }
                    }
                }.awaitAll()
            }

            val okCnt = ok.get()
            val failCnt = failed.get()
            val auxFailCnt = auxFailed.get()
            OfflinePrefetchResult(
                downloadedTiles = okCnt,
                totalTiles = tiles.size,
                failedTiles = failCnt + auxFailCnt,
                message = when {
                    failCnt == 0 && auxFailCnt == 0 ->
                        "Кэш готов: сохранено $okCnt тайлов и шрифты (зумы 11–15) для работы без сети."
                    auxFailCnt > 0 ->
                        "Сохранено $okCnt из ${tiles.size} тайлов (пропущено тайлов: $failCnt, шрифтов/иконок: $auxFailCnt)."
                    else ->
                        "Сохранено $okCnt из ${tiles.size} тайлов (пропущено: $failCnt)."
                },
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Throwable) {
            OfflinePrefetchResult(
                downloadedTiles = 0,
                totalTiles = tiles.size,
                failedTiles = tiles.size,
                message = "Ошибка загрузки оффлайн-кэша: ${err.localizedMessage ?: err.javaClass.simpleName}",
            )
        }
    }

    private suspend fun executeCancellable(client: OkHttpClient, request: Request): Response =
        suspendCancellableCoroutine { cont ->
            val call = client.newCall(request)
            cont.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isCancelled) return
                        cont.resumeWith(Result.failure(e))
                    }

                    override fun onResponse(call: Call, response: Response) {
                        if (!cont.isActive) {
                            runCatching { response.close() }
                            return
                        }
                        cont.resumeWith(Result.success(response))
                    }
                }
            )
        }

    private fun buildClient(
        cache: Cache,
        tilesOverTor: Boolean,
        torProxyConfig: TorHttpProxyConfig?,
    ): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .cache(cache)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
        if (tilesOverTor) {
            builder.dns(
                object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        if (hostname == "127.0.0.1" || hostname.equals("localhost", ignoreCase = true)) {
                            return Dns.SYSTEM.lookup(hostname)
                        }
                        throw UnknownHostException("Clearnet DNS disabled during offline map prefetch")
                    }
                }
            )
            torProxyConfig?.applyTo(builder)
        }
        return builder.build()
    }

    private suspend fun resolveVectorTileTemplate(client: OkHttpClient, styleJson: String): String? {
        return try {
            val sources = JSONObject(styleJson).optJSONObject("sources") ?: return null
            val keys = sources.keys()
            while (keys.hasNext()) {
                val src = sources.optJSONObject(keys.next()) ?: continue
                val directTiles = src.optJSONArray("tiles")
                if (directTiles != null && directTiles.length() > 0) {
                    return directTiles.optString(0).takeIf { it.contains("{z}") }
                }
                val tileJsonUrl = src.optString("url").takeIf {
                    it.startsWith("https://") || it.startsWith("http://")
                } ?: continue
                val remote = try {
                    executeCancellable(client, Request.Builder().url(tileJsonUrl).build()).use { resp ->
                        if (!resp.isSuccessful) null else resp.body?.string()
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                } ?: continue
                val remoteTiles = JSONObject(remote).optJSONArray("tiles")
                if (remoteTiles != null && remoteTiles.length() > 0) {
                    return remoteTiles.optString(0).takeIf { it.contains("{z}") }
                }
            }
            null
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    private fun lonToTileX(lon: Double, zoom: Int): Int {
        val n = 2.0.pow(zoom.toDouble())
        return floor(((lon + 180.0) / 360.0) * n).toInt().coerceIn(0, (n - 1).toInt())
    }

    private fun latToTileY(lat: Double, zoom: Int): Int {
        val rad = Math.toRadians(lat.coerceIn(-85.0511, 85.0511))
        val n = 2.0.pow(zoom.toDouble())
        return floor(((1.0 - asinh(tan(rad)) / PI) / 2.0) * n).toInt().coerceIn(0, (n - 1).toInt())
    }
}
