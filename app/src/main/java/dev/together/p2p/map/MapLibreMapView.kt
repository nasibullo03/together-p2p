package dev.together.p2p.map

import android.graphics.PointF
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.together.p2p.location.GeoMath
import kotlinx.coroutines.delay
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Response
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.module.http.HttpRequestUtil
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlin.math.abs

private const val SRC_HISTORY_SELF = "history-self-src"
private const val SRC_HISTORY_PARTNER = "history-partner-src"
private const val SRC_REPLAY = "history-replay-src"
private const val SRC_CONNECT_ARC = "connect-arc-src"
private const val SRC_DISTANCE_PILL = "distance-pill-src"
private const val SRC_TOGETHER_HALO = "together-halo-src"
private const val SRC_SHARED_PLACES = "shared-places-src"
private const val SRC_AVATARS = "avatar-pins-src"

private const val LAYER_HISTORY_SELF = "history-self-layer"
private const val LAYER_HISTORY_PARTNER = "history-partner-layer"
private const val LAYER_REPLAY = "history-replay-layer"
private const val LAYER_CONNECT_ARC = "connect-arc-layer"
private const val LAYER_DISTANCE_PILL = "distance-pill-layer"
private const val LAYER_TOGETHER_HALO = "together-halo-layer"
private const val LAYER_SHARED_PLACES = "shared-places-layer"
private const val LAYER_AVATARS = "avatar-pins-layer"

@Composable
fun MapLibreMapView(
    provider: MapProvider,
    customStyleUrl: String,
    tilesOverTor: Boolean,
    torSocksPort: Int?,
    selfMarker: MapMarkerData?,
    partnerMarker: MapMarkerData?,
    cameraTarget: MapCameraTarget,
    cameraTrigger: Int,
    onTileBlockedOverTor: (TileFallbackAction.ShowTorBlockedBanner) -> Unit,
    modifier: Modifier = Modifier,
    historyOverlay: HistoryRouteOverlay = HistoryRouteOverlay(),
    sharedPlaces: List<MapPlacePin> = emptyList(),
    tileReloadTrigger: Int = 0,
    cameraFocusPoint: LatLngPair? = null,
    onMapLongClick: (Double, Double) -> Unit = { _, _ -> },
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val density = LocalDensity.current.density
    val latestLongClick by rememberUpdatedState(onMapLongClick)

    val bitmapRenderer = remember(density) { MapMarkerBitmapRenderer(density) }
    val activeStyleImages = remember { mutableMapOf<String, String>() }

    val mapView = remember {
        MapLibre.getInstance(context.applicationContext)
        MapView(context).apply { onCreate(null) }
    }
    var mapLibreMap by remember { mutableStateOf<MapLibreMap?>(null) }
    var styleReady by remember { mutableStateOf(false) }
    var styleRetryNonce by remember { mutableStateOf(0) }
    var framedSingle by remember { mutableStateOf(false) }
    var framedBoth by remember { mutableStateOf(false) }

    // Smoothed 60fps interpolated positions for both people
    var animSelfLatLng by remember { mutableStateOf<LatLngPair?>(null) }
    var animPartnerLatLng by remember { mutableStateOf<LatLngPair?>(null) }

    LaunchedEffect(selfMarker?.lat, selfMarker?.lng) {
        if (selfMarker == null) {
            animSelfLatLng = null
            return@LaunchedEffect
        }
        val target = LatLngPair(selfMarker.lat, selfMarker.lng)
        val start = animSelfLatLng
        if (start == null || GeoMath.distanceMeters(start.lat, start.lng, target.lat, target.lng) > 5_000.0) {
            animSelfLatLng = target
            return@LaunchedEffect
        }
        val durationNs = 600_000_000L
        val t0 = withFrameNanos { it }
        while (true) {
            val fraction = withFrameNanos { now ->
                ((now - t0).toFloat() / durationNs).coerceIn(0f, 1f)
            }
            val eased = 1f - (1f - fraction) * (1f - fraction) * (1f - fraction)
            animSelfLatLng = LatLngPair(
                lat = start.lat + (target.lat - start.lat) * eased,
                lng = start.lng + (target.lng - start.lng) * eased,
            )
            if (fraction >= 1f) break
        }
    }

    LaunchedEffect(partnerMarker?.lat, partnerMarker?.lng) {
        if (partnerMarker == null) {
            animPartnerLatLng = null
            return@LaunchedEffect
        }
        val target = LatLngPair(partnerMarker.lat, partnerMarker.lng)
        val start = animPartnerLatLng
        if (start == null || GeoMath.distanceMeters(start.lat, start.lng, target.lat, target.lng) > 5_000.0) {
            animPartnerLatLng = target
            return@LaunchedEffect
        }
        val durationNs = 650_000_000L
        val t0 = withFrameNanos { it }
        while (true) {
            val fraction = withFrameNanos { now ->
                ((now - t0).toFloat() / durationNs).coerceIn(0f, 1f)
            }
            val eased = 1f - (1f - fraction) * (1f - fraction) * (1f - fraction)
            animPartnerLatLng = LatLngPair(
                lat = start.lat + (target.lat - start.lat) * eased,
                lng = start.lng + (target.lng - start.lng) * eased,
            )
            if (fraction >= 1f) break
        }
    }

    // Lifecycle synchronization + guaranteed native teardown when leaving navigation destination
    DisposableEffect(lifecycleOwner, mapView) {
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            runCatching { mapView.onStart() }
        }
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            runCatching { mapView.onResume() }
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> runCatching { mapView.onStart() }
                Lifecycle.Event.ON_RESUME -> runCatching { mapView.onResume() }
                Lifecycle.Event.ON_PAUSE -> runCatching { mapView.onPause() }
                Lifecycle.Event.ON_STOP -> runCatching { mapView.onStop() }
                Lifecycle.Event.ON_DESTROY -> {
                    bitmapRenderer.clear()
                    runCatching { mapView.onDestroy() }
                }
                else -> Unit
            }
        }
        val failListener = MapView.OnDidFailLoadingMapListener {
            styleReady = false
        }
        mapView.addOnDidFailLoadingMapListener(failListener)
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            mapView.removeOnDidFailLoadingMapListener(failListener)
            lifecycleOwner.lifecycle.removeObserver(observer)
            activeStyleImages.clear()
            bitmapRenderer.clear()
            runCatching { mapView.onPause() }
            runCatching { mapView.onStop() }
            runCatching { mapView.onDestroy() }
        }
    }

    // Configure OkHttpClient strictly BEFORE MapLibre sets/reloads style so no DNS/proxy race occurs
    val resolvedStyle = remember(provider, customStyleUrl) {
        MapTilePolicy.resolveStyleSource(provider, customStyleUrl)
    }
    LaunchedEffect(mapLibreMap, resolvedStyle, tilesOverTor, torSocksPort, tileReloadTrigger, styleRetryNonce) {
        HttpRequestUtil.setOkHttpClient(buildMapTilesHttpClient(tilesOverTor, torSocksPort, onTileBlockedOverTor))
        val map = mapLibreMap ?: return@LaunchedEffect
        styleReady = false
        activeStyleImages.clear()
        val builder = when (resolvedStyle) {
            is ResolvedMapStyle.Uri -> Style.Builder().fromUri(resolvedStyle.styleUri)
            is ResolvedMapStyle.Json -> Style.Builder().fromJson(resolvedStyle.styleJson)
        }
        map.setStyle(builder) { style ->
            ensureCoupleLayers(style)
            styleReady = true
            renderHistoryOverlay(style, historyOverlay)
            renderSharedPlacesOverlay(style, bitmapRenderer, activeStyleImages, sharedPlaces)
            renderMarkersScene(
                map = map,
                style = style,
                renderer = bitmapRenderer,
                activeImages = activeStyleImages,
                density = density,
                selfMarker = selfMarker,
                partnerMarker = partnerMarker,
                selfPos = animSelfLatLng,
                partnerPos = animPartnerLatLng,
            )
        }
    }

    LaunchedEffect(mapLibreMap, styleReady, sharedPlaces) {
        val map = mapLibreMap ?: return@LaunchedEffect
        if (!styleReady) return@LaunchedEffect
        val style = map.style ?: return@LaunchedEffect
        renderSharedPlacesOverlay(style, bitmapRenderer, activeStyleImages, sharedPlaces)
    }

    val isTogetherNow = remember(selfMarker, partnerMarker) {
        MapProximityPolicy.isTogether(selfMarker, partnerMarker)
    }
    LaunchedEffect(mapLibreMap, styleReady, isTogetherNow) {
        val map = mapLibreMap ?: return@LaunchedEffect
        if (!styleReady || !isTogetherNow) return@LaunchedEffect
        var phase = 0f
        while (true) {
            val style = map.style ?: break
            val layer = style.getLayerAs<CircleLayer>(LAYER_TOGETHER_HALO) ?: break
            val wave = (kotlin.math.sin(phase.toDouble()) * 0.5 + 0.5).toFloat()
            layer.setProperties(
                PropertyFactory.circleRadius(36f + wave * 18f),
                PropertyFactory.circleOpacity(0.12f + wave * 0.16f),
                PropertyFactory.circleStrokeOpacity(0.28f + wave * 0.35f),
            )
            phase += 0.18f
            delay(45L)
        }
    }

    // Retry loading style automatically if initial style fetch failed
    LaunchedEffect(mapLibreMap, styleReady, tilesOverTor, torSocksPort) {
        if (mapLibreMap != null && !styleReady) {
            delay(5_000L)
            if (!styleReady) {
                styleRetryNonce++
            }
        }
    }

    // History polyline updates only when history changes (not at 60fps animation cadence)
    LaunchedEffect(mapLibreMap, styleReady, historyOverlay) {
        val map = mapLibreMap ?: return@LaunchedEffect
        if (!styleReady) return@LaunchedEffect
        val style = map.style ?: return@LaunchedEffect
        renderHistoryOverlay(style, historyOverlay)
    }

    // Redraw animated markers smoothly on 60fps interpolated positions or state updates
    LaunchedEffect(
        mapLibreMap,
        styleReady,
        selfMarker,
        partnerMarker,
        animSelfLatLng,
        animPartnerLatLng,
    ) {
        val map = mapLibreMap ?: return@LaunchedEffect
        if (!styleReady) return@LaunchedEffect
        val style = map.style ?: return@LaunchedEffect
        renderMarkersScene(
            map = map,
            style = style,
            renderer = bitmapRenderer,
            activeImages = activeStyleImages,
            density = density,
            selfMarker = selfMarker,
            partnerMarker = partnerMarker,
            selfPos = animSelfLatLng,
            partnerPos = animPartnerLatLng,
        )
    }

    // Initial auto-frame on first coordinate + re-frame when partner arrives + manual camera trigger
    val hasAnyCoord = selfMarker != null || partnerMarker != null
    val hasBothCoords = selfMarker != null && partnerMarker != null
    LaunchedEffect(mapLibreMap, hasAnyCoord, hasBothCoords) {
        val map = mapLibreMap ?: return@LaunchedEffect
        if (!framedBoth && hasBothCoords) {
            framedSingle = true
            framedBoth = true
            moveCameraSafely(mapView, map, selfMarker, partnerMarker, MapCameraTarget.BOTH)
        } else if (!framedSingle && hasAnyCoord) {
            framedSingle = true
            moveCameraSafely(mapView, map, selfMarker, partnerMarker, MapCameraTarget.BOTH)
        }
    }
    LaunchedEffect(mapLibreMap, cameraTarget, cameraTrigger, cameraFocusPoint) {
        if (cameraTrigger > 0) {
            val map = mapLibreMap ?: return@LaunchedEffect
            if (cameraFocusPoint != null) {
                map.animateCamera(
                    CameraUpdateFactory.newLatLngZoom(LatLng(cameraFocusPoint.lat, cameraFocusPoint.lng), 16.0),
                    650,
                )
            } else {
                moveCameraSafely(mapView, map, selfMarker, partnerMarker, cameraTarget)
            }
        }
    }

    AndroidView(
        factory = {
            mapView.apply {
                getMapAsync { map ->
                    mapLibreMap = map
                    map.uiSettings.isCompassEnabled = false
                    map.uiSettings.isRotateGesturesEnabled = true
                    map.addOnMapLongClickListener { latLng ->
                        latestLongClick(latLng.latitude, latLng.longitude)
                        true
                    }
                }
            }
        },
        modifier = modifier,
    )
}

private fun buildMapTilesHttpClient(
    tilesOverTor: Boolean,
    torSocksPort: Int?,
    onTileBlocked: (TileFallbackAction.ShowTorBlockedBanner) -> Unit,
): OkHttpClient {
    val mainHandler = Handler(Looper.getMainLooper())
    val builder = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)

    if (tilesOverTor) {
        builder.dns(
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    if (hostname == "127.0.0.1" || hostname.equals("localhost", ignoreCase = true)) {
                        return Dns.SYSTEM.lookup(hostname)
                    }
                    throw UnknownHostException("Clearnet DNS disabled under tilesOverTor")
                }
            }
        )
        if (torSocksPort != null && torSocksPort > 0) {
            builder.proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", torSocksPort)))
        } else {
            builder.addInterceptor { chain ->
                val url = chain.request().url.toString()
                if (url.startsWith("http://127.0.0.1") || url.startsWith("file://")) {
                    chain.proceed(chain.request())
                } else {
                    Response.Builder()
                        .request(chain.request())
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(503)
                        .message("Tor SOCKS not ready (strict tilesOverTor)")
                        .build()
                }
            }
        }
    }

    builder.addInterceptor { chain ->
        val response = chain.proceed(chain.request())
        val fallback = MapTilePolicy.handleTileHttpError(response.code, tilesOverTor)
        if (fallback is TileFallbackAction.ShowTorBlockedBanner) {
            mainHandler.post { onTileBlocked(fallback) }
        }
        response
    }
    return builder.build()
}

private fun ensureCoupleLayers(style: Style) {
    fun addSource(id: String) {
        if (style.getSource(id) == null) style.addSource(GeoJsonSource(id))
    }
    addSource(SRC_HISTORY_SELF)
    addSource(SRC_HISTORY_PARTNER)
    addSource(SRC_REPLAY)
    addSource(SRC_CONNECT_ARC)
    addSource(SRC_TOGETHER_HALO)
    addSource(SRC_SHARED_PLACES)
    addSource(SRC_DISTANCE_PILL)
    addSource(SRC_AVATARS)

    if (style.getLayer(LAYER_HISTORY_SELF) == null) {
        style.addLayer(
            LineLayer(LAYER_HISTORY_SELF, SRC_HISTORY_SELF).withProperties(
                PropertyFactory.lineColor("#60A5FA"),
                PropertyFactory.lineWidth(4.5f),
                PropertyFactory.lineOpacity(0.72f),
                PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
            ),
        )
    }
    if (style.getLayer(LAYER_HISTORY_PARTNER) == null) {
        style.addLayer(
            LineLayer(LAYER_HISTORY_PARTNER, SRC_HISTORY_PARTNER).withProperties(
                PropertyFactory.lineColor("#FB7185"),
                PropertyFactory.lineWidth(4.5f),
                PropertyFactory.lineOpacity(0.80f),
                PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
            ),
        )
    }
    if (style.getLayer(LAYER_CONNECT_ARC) == null) {
        style.addLayer(
            LineLayer(LAYER_CONNECT_ARC, SRC_CONNECT_ARC).withProperties(
                PropertyFactory.lineColor("#E11D48"),
                PropertyFactory.lineWidth(3.0f),
                PropertyFactory.lineOpacity(0.88f),
                PropertyFactory.lineDasharray(arrayOf(2.4f, 1.5f)),
                PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
            ),
        )
    }
    if (style.getLayer(LAYER_REPLAY) == null) {
        style.addLayer(
            CircleLayer(LAYER_REPLAY, SRC_REPLAY).withProperties(
                PropertyFactory.circleRadius(8f),
                PropertyFactory.circleColor("#F59E0B"),
                PropertyFactory.circleStrokeColor("#FFFFFF"),
                PropertyFactory.circleStrokeWidth(2.5f),
            ),
        )
    }
    if (style.getLayer(LAYER_TOGETHER_HALO) == null) {
        style.addLayer(
            CircleLayer(LAYER_TOGETHER_HALO, SRC_TOGETHER_HALO).withProperties(
                PropertyFactory.circleRadius(42f),
                PropertyFactory.circleColor("#E11D48"),
                PropertyFactory.circleOpacity(0.18f),
                PropertyFactory.circleStrokeWidth(2f),
                PropertyFactory.circleStrokeColor("#FDA4AF"),
                PropertyFactory.circleStrokeOpacity(0.45f),
            ),
        )
    }
    if (style.getLayer(LAYER_SHARED_PLACES) == null) {
        style.addLayer(
            SymbolLayer(LAYER_SHARED_PLACES, SRC_SHARED_PLACES).withProperties(
                PropertyFactory.iconImage(Expression.get("img")),
                PropertyFactory.iconAllowOverlap(true),
                PropertyFactory.iconIgnorePlacement(true),
                PropertyFactory.iconAnchor(Property.ICON_ANCHOR_CENTER),
            ),
        )
    }
    if (style.getLayer(LAYER_DISTANCE_PILL) == null) {
        style.addLayer(
            SymbolLayer(LAYER_DISTANCE_PILL, SRC_DISTANCE_PILL).withProperties(
                PropertyFactory.iconImage(Expression.get("img")),
                PropertyFactory.iconAllowOverlap(true),
                PropertyFactory.iconIgnorePlacement(true),
            ),
        )
    }
    if (style.getLayer(LAYER_AVATARS) == null) {
        style.addLayer(
            SymbolLayer(LAYER_AVATARS, SRC_AVATARS).withProperties(
                PropertyFactory.iconImage(Expression.get("img")),
                PropertyFactory.iconAllowOverlap(true),
                PropertyFactory.iconIgnorePlacement(true),
                PropertyFactory.iconAnchor(Property.ICON_ANCHOR_CENTER),
            ),
        )
    }
}

private fun renderSharedPlacesOverlay(
    style: Style,
    renderer: MapMarkerBitmapRenderer,
    activeImages: MutableMap<String, String>,
    places: List<MapPlacePin>,
) {
    val activeKeys = mutableSetOf<String>()
    val features = places.map { place ->
        val slot = "place_${place.placeId}"
        val imgId = "place_pin_${place.placeId}_${place.emoji}_${place.name}"
        activeKeys += slot
        ensureStyleSlotImage(style, activeImages, slot, imgId) {
            renderer.renderSharedPlacePin(cacheKey = imgId, name = place.name, emoji = place.emoji)
        }
        Feature.fromGeometry(Point.fromLngLat(place.lng, place.lat)).apply {
            addStringProperty("img", imgId)
        }
    }
    activeImages.keys.filter { it.startsWith("place_") && it !in activeKeys }.forEach { staleSlot ->
        clearStyleSlotImage(style, activeImages, staleSlot)
    }
    style.getSourceAs<GeoJsonSource>(SRC_SHARED_PLACES)?.setGeoJson(FeatureCollection.fromFeatures(features))
}

private fun renderHistoryOverlay(
    style: Style,
    historyOverlay: HistoryRouteOverlay,
) {
    style.getSourceAs<GeoJsonSource>(SRC_HISTORY_SELF)?.setGeoJson(
        buildLinesFeatureCollection(historyOverlay.selfSegments),
    )
    style.getSourceAs<GeoJsonSource>(SRC_HISTORY_PARTNER)?.setGeoJson(
        buildLinesFeatureCollection(historyOverlay.partnerSegments),
    )
    val replayFeatures = listOfNotNull(
        historyOverlay.replaySelfPoint?.let { Feature.fromGeometry(Point.fromLngLat(it.lng, it.lat)) },
        historyOverlay.replayPartnerPoint?.let { Feature.fromGeometry(Point.fromLngLat(it.lng, it.lat)) },
    )
    style.getSourceAs<GeoJsonSource>(SRC_REPLAY)?.setGeoJson(FeatureCollection.fromFeatures(replayFeatures))
}

private fun ensureStyleSlotImage(
    style: Style,
    activeImages: MutableMap<String, String>,
    slot: String,
    newId: String,
    bitmapProvider: () -> android.graphics.Bitmap,
) {
    val prevId = activeImages[slot]
    if (prevId != null && prevId != newId) {
        runCatching { style.removeImage(prevId) }
    }
    if (style.getImage(newId) == null) {
        style.addImage(newId, bitmapProvider())
    }
    activeImages[slot] = newId
}

private fun clearStyleSlotImage(
    style: Style,
    activeImages: MutableMap<String, String>,
    slot: String,
) {
    activeImages.remove(slot)?.let { prevId ->
        runCatching { style.removeImage(prevId) }
    }
}

private fun renderMarkersScene(
    map: MapLibreMap,
    style: Style,
    renderer: MapMarkerBitmapRenderer,
    activeImages: MutableMap<String, String>,
    density: Float,
    selfMarker: MapMarkerData?,
    partnerMarker: MapMarkerData?,
    selfPos: LatLngPair?,
    partnerPos: LatLngPair?,
) {
    // Effective live interpolated positions
    val effSelf = if (selfMarker != null) {
        val pos = selfPos ?: LatLngPair(selfMarker.lat, selfMarker.lng)
        selfMarker.copy(lat = pos.lat, lng = pos.lng)
    } else null

    val effPartner = if (partnerMarker != null) {
        val pos = partnerPos ?: LatLngPair(partnerMarker.lat, partnerMarker.lng)
        partnerMarker.copy(lat = pos.lat, lng = pos.lng)
    } else null

    val together = MapProximityPolicy.isTogether(effSelf, effPartner)

    if (together && effSelf != null && effPartner != null) {
        val midLat = (effSelf.lat + effPartner.lat) / 2.0
        val midLng = (effSelf.lng + effPartner.lng) / 2.0
        val midPt = Point.fromLngLat(midLng, midLat)

        style.getSourceAs<GeoJsonSource>(SRC_CONNECT_ARC)?.setGeoJson(FeatureCollection.fromFeatures(emptyList()))
        style.getSourceAs<GeoJsonSource>(SRC_DISTANCE_PILL)?.setGeoJson(FeatureCollection.fromFeatures(emptyList()))
        clearStyleSlotImage(style, activeImages, "pill")
        clearStyleSlotImage(style, activeImages, "self")
        clearStyleSlotImage(style, activeImages, "partner")
        style.getSourceAs<GeoJsonSource>(SRC_TOGETHER_HALO)?.setGeoJson(
            FeatureCollection.fromFeature(Feature.fromGeometry(midPt)),
        )

        val imgId = "pin_together_${effSelf.label}_${effSelf.avatarSha256}_${effPartner.label}_${effPartner.avatarSha256}_${effSelf.avatarPath}_${effPartner.avatarPath}"
        ensureStyleSlotImage(style, activeImages, "together", imgId) {
            renderer.renderTogetherHeartPin(
                selfName = effSelf.label,
                selfAvatarPath = effSelf.avatarPath,
                partnerName = effPartner.label,
                partnerAvatarPath = effPartner.avatarPath,
                selfAvatarSha256 = effSelf.avatarSha256,
                partnerAvatarSha256 = effPartner.avatarSha256,
            )
        }
        val feat = Feature.fromGeometry(midPt).apply { addStringProperty("img", imgId) }
        style.getSourceAs<GeoJsonSource>(SRC_AVATARS)?.setGeoJson(FeatureCollection.fromFeature(feat))
        return
    }

    style.getSourceAs<GeoJsonSource>(SRC_TOGETHER_HALO)?.setGeoJson(FeatureCollection.fromFeatures(emptyList()))
    clearStyleSlotImage(style, activeImages, "together")

    // 2. Curved arc + Distance pill when both exist and partner isn't paused
    if (effSelf != null && effPartner != null && !effSelf.isPaused && !effPartner.isPaused) {
        val arcPts = MapProximityPolicy.curvedArcPoints(effSelf.lat, effSelf.lng, effPartner.lat, effPartner.lng)
        val lineStr = LineString.fromLngLats(arcPts.map { Point.fromLngLat(it.lng, it.lat) })
        style.getSourceAs<GeoJsonSource>(SRC_CONNECT_ARC)?.setGeoJson(
            FeatureCollection.fromFeature(Feature.fromGeometry(lineStr)),
        )

        val midArc = arcPts[arcPts.size / 2]
        val distStr = DistanceFormatter.formatDistance(
            GeoMath.distanceMeters(effSelf.lat, effSelf.lng, effPartner.lat, effPartner.lng),
        )
        val pillImgId = "pill_$distStr"
        ensureStyleSlotImage(style, activeImages, "pill", pillImgId) {
            renderer.renderDistancePill(distStr, isTogether = false)
        }
        val pillFeat = Feature.fromGeometry(Point.fromLngLat(midArc.lng, midArc.lat)).apply {
            addStringProperty("img", pillImgId)
        }
        style.getSourceAs<GeoJsonSource>(SRC_DISTANCE_PILL)?.setGeoJson(FeatureCollection.fromFeature(pillFeat))
    } else {
        style.getSourceAs<GeoJsonSource>(SRC_CONNECT_ARC)?.setGeoJson(FeatureCollection.fromFeatures(emptyList()))
        style.getSourceAs<GeoJsonSource>(SRC_DISTANCE_PILL)?.setGeoJson(FeatureCollection.fromFeatures(emptyList()))
        clearStyleSlotImage(style, activeImages, "pill")
    }

    // 3. Individual portrait pins with automatic screen-space fan-out if zoomed far out
    var renderSelfPos = effSelf?.let { LatLngPair(it.lat, it.lng) }
    var renderPartnerPos = effPartner?.let { LatLngPair(it.lat, it.lng) }
    val curSelfPos = renderSelfPos
    val curPartnerPos = renderPartnerPos
    if (curSelfPos != null && curPartnerPos != null) {
        runCatching {
            val sPt = map.projection.toScreenLocation(LatLng(curSelfPos.lat, curSelfPos.lng))
            val pPt = map.projection.toScreenLocation(LatLng(curPartnerPos.lat, curPartnerPos.lng))
            val dx = pPt.x - sPt.x
            val dy = pPt.y - sPt.y
            val distPx = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
            val minPx = MapProximityPolicy.OVERLAP_THRESHOLD_DP * density
            if (distPx < minPx) {
                val (ux, uy) = if (distPx >= 0.1f) (dx / distPx) to (dy / distPx) else (1f to 0f)
                val push = (minPx - distPx) / 2f
                val newS = map.projection.fromScreenLocation(PointF(sPt.x - ux * push, sPt.y - uy * push))
                val newP = map.projection.fromScreenLocation(PointF(pPt.x + ux * push, pPt.y + uy * push))
                renderSelfPos = LatLngPair(newS.latitude, newS.longitude)
                renderPartnerPos = LatLngPair(newP.latitude, newP.longitude)
            }
        }
    }

    val pinFeatures = mutableListOf<Feature>()
    if (effSelf != null && renderSelfPos != null) {
        val imgId = "pin_self_${effSelf.label}_${effSelf.avatarSha256}_${effSelf.avatarPath}_${effSelf.isOnline}_${effSelf.isPaused}_${effSelf.batteryPct}"
        ensureStyleSlotImage(style, activeImages, "self", imgId) {
            renderer.renderIndividualPin(
                cacheKey = imgId,
                displayName = effSelf.label,
                avatarPath = effSelf.avatarPath,
                isSelf = true,
                isOnline = effSelf.isOnline,
                isPaused = effSelf.isPaused,
                batteryPct = effSelf.batteryPct,
            )
        }
        pinFeatures.add(
            Feature.fromGeometry(Point.fromLngLat(renderSelfPos.lng, renderSelfPos.lat)).apply {
                addStringProperty("img", imgId)
            },
        )
    }
    if (effPartner != null && renderPartnerPos != null) {
        val imgId = "pin_partner_${effPartner.label}_${effPartner.avatarSha256}_${effPartner.avatarPath}_${effPartner.isOnline}_${effPartner.isPaused}_${effPartner.batteryPct}"
        ensureStyleSlotImage(style, activeImages, "partner", imgId) {
            renderer.renderIndividualPin(
                cacheKey = imgId,
                displayName = effPartner.label,
                avatarPath = effPartner.avatarPath,
                isSelf = false,
                isOnline = effPartner.isOnline,
                isPaused = effPartner.isPaused,
                batteryPct = effPartner.batteryPct,
            )
        }
        pinFeatures.add(
            Feature.fromGeometry(Point.fromLngLat(renderPartnerPos.lng, renderPartnerPos.lat)).apply {
                addStringProperty("img", imgId)
            },
        )
    }
    style.getSourceAs<GeoJsonSource>(SRC_AVATARS)?.setGeoJson(FeatureCollection.fromFeatures(pinFeatures))
}

private fun buildLinesFeatureCollection(segments: List<List<LatLngPair>>): FeatureCollection {
    val features = segments
        .filter { it.size >= 2 }
        .map { seg ->
            val pts = seg.map { Point.fromLngLat(it.lng, it.lat) }
            Feature.fromGeometry(LineString.fromLngLats(pts))
        }
    return FeatureCollection.fromFeatures(features)
}

private fun moveCameraSafely(
    mapView: MapView,
    map: MapLibreMap,
    self: MapMarkerData?,
    partner: MapMarkerData?,
    target: MapCameraTarget,
) {
    when (target) {
        MapCameraTarget.SELF -> {
            self ?: return
            map.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(self.lat, self.lng), 15.8), 650)
        }
        MapCameraTarget.PARTNER -> {
            val pt = partner ?: self ?: return
            map.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(pt.lat, pt.lng), 15.8), 650)
        }
        MapCameraTarget.BOTH -> {
            if (self != null && partner != null) {
                val dist = GeoMath.distanceMeters(self.lat, self.lng, partner.lat, partner.lng)
                if (dist <= 25.0 || (abs(self.lat - partner.lat) < 1e-4 && abs(self.lng - partner.lng) < 1e-4)) {
                    val mid = LatLng((self.lat + partner.lat) / 2.0, (self.lng + partner.lng) / 2.0)
                    map.animateCamera(CameraUpdateFactory.newLatLngZoom(mid, 16.5), 650)
                } else {
                    val bounds = LatLngBounds.Builder()
                        .include(LatLng(self.lat, self.lng))
                        .include(LatLng(partner.lat, partner.lng))
                        .build()
                    val minDim = minOf(mapView.width, mapView.height)
                    val safePad = if (minDim > 0) (minDim / 5).coerceIn(24, 150) else 120
                    runCatching {
                        map.animateCamera(CameraUpdateFactory.newLatLngBounds(bounds, safePad), 750)
                    }.onFailure {
                        val mid = LatLng((self.lat + partner.lat) / 2.0, (self.lng + partner.lng) / 2.0)
                        map.animateCamera(CameraUpdateFactory.newLatLngZoom(mid, 13.5), 650)
                    }
                }
            } else {
                val only = partner ?: self ?: return
                map.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(only.lat, only.lng), 15.2), 650)
            }
        }
    }
}
