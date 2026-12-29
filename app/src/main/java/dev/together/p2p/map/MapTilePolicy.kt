package dev.together.p2p.map

sealed interface OfflineCheckResult {
    data object Allowed : OfflineCheckResult
    data class RejectedTileLimit(val maxTiles: Int) : OfflineCheckResult
    data class RejectedSizeLimit(val maxBytes: Long) : OfflineCheckResult
}

sealed interface TileFallbackAction {
    data object None : TileFallbackAction
    data class ShowTorBlockedBanner(
        val canRotateExit: Boolean,
        val canSwitchDirect: Boolean,
    ) : TileFallbackAction
}

sealed interface ResolvedMapStyle {
    data class Uri(val styleUri: String) : ResolvedMapStyle
    data class Json(val styleJson: String) : ResolvedMapStyle
}

object MapTilePolicy {
    const val OPENFREEMAP_MAX_TILES = 3_000
    const val OPENFREEMAP_MAX_BYTES = 50L * 1024L * 1024L // 52_428_800
    const val OPENFREEMAP_MAX_CONCURRENT_REQUESTS = 4

    const val STYLE_LIBERTY = "https://tiles.openfreemap.org/styles/liberty"
    const val STYLE_DARK = "https://tiles.openfreemap.org/styles/dark"
    const val STYLE_POSITRON = "https://tiles.openfreemap.org/styles/positron"

    private val SATELLITE_RASTER_JSON = """
        {
          "version": 8,
          "sources": {
            "sat": {
              "type": "raster",
              "tiles": ["https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/{z}/{y}/{x}"],
              "tileSize": 256,
              "maxzoom": 19
            }
          },
          "layers": [
            { "id": "sat-layer", "type": "raster", "source": "sat" }
          ]
        }
    """.trimIndent()

    fun validateOfflineRequest(estimatedTiles: Int, estimatedBytes: Long): OfflineCheckResult {
        if (estimatedTiles > OPENFREEMAP_MAX_TILES) {
            return OfflineCheckResult.RejectedTileLimit(OPENFREEMAP_MAX_TILES)
        }
        if (estimatedBytes > OPENFREEMAP_MAX_BYTES) {
            return OfflineCheckResult.RejectedSizeLimit(OPENFREEMAP_MAX_BYTES)
        }
        return OfflineCheckResult.Allowed
    }

    fun shouldBlockClearnetTiles(tilesOverTor: Boolean, torSocksPort: Int?): Boolean =
        tilesOverTor && (torSocksPort == null || torSocksPort <= 0)

    fun handleTileHttpError(httpCode: Int, tilesOverTor: Boolean): TileFallbackAction {
        if (tilesOverTor && (httpCode == 403 || httpCode == 429)) {
            return TileFallbackAction.ShowTorBlockedBanner(
                canRotateExit = true,
                canSwitchDirect = true,
            )
        }
        return TileFallbackAction.None
    }

    fun resolveStyleSource(provider: MapProvider, customStyleUrl: String): ResolvedMapStyle = when (provider) {
        MapProvider.MAPLIBRE_OPENFREEMAP_LIGHT -> ResolvedMapStyle.Uri(STYLE_LIBERTY)
        MapProvider.MAPLIBRE_OPENFREEMAP_DARK -> ResolvedMapStyle.Uri(STYLE_DARK)
        MapProvider.MAPLIBRE_SATELLITE -> ResolvedMapStyle.Json(SATELLITE_RASTER_JSON)
        MapProvider.MAPLIBRE_CUSTOM -> {
            val trimmed = customStyleUrl.trim()
            if (trimmed.isNotEmpty()) ResolvedMapStyle.Uri(trimmed) else ResolvedMapStyle.Uri(STYLE_LIBERTY)
        }
        MapProvider.GOOGLE_MAPS -> ResolvedMapStyle.Uri(STYLE_LIBERTY)
    }
}

/**
 * Single process-wide OkHttp disk cache shared between live MapLibre tile loading
 * and manual offline prefetching so two DiskLruCache instances never corrupt the journal.
 */
object MapTileCacheProvider {
    private val lock = Any()

    @Volatile
    private var sharedCache: okhttp3.Cache? = null

    fun get(context: android.content.Context): okhttp3.Cache {
        sharedCache?.let { return it }
        return synchronized(lock) {
            sharedCache ?: okhttp3.Cache(
                java.io.File(context.applicationContext.cacheDir, "map_tiles_http_cache"),
                MapTilePolicy.OPENFREEMAP_MAX_BYTES,
            ).also { sharedCache = it }
        }
    }

    fun clear(context: android.content.Context) {
        synchronized(lock) {
            val existing = sharedCache
            if (existing != null) {
                runCatching { existing.evictAll() }
            } else {
                runCatching {
                    java.io.File(context.applicationContext.cacheDir, "map_tiles_http_cache").deleteRecursively()
                }
            }
        }
    }

    fun resetAndDelete(context: android.content.Context) {
        synchronized(lock) {
            val existing = sharedCache
            sharedCache = null
            if (existing != null) {
                runCatching { existing.close() }
            }
            runCatching {
                java.io.File(context.applicationContext.cacheDir, "map_tiles_http_cache").deleteRecursively()
            }
        }
    }
}
