package dev.together.p2p.map

import android.graphics.Color
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.together.p2p.tor.Socks5Connector
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.module.http.HttpRequestUtil
import org.maplibre.android.offline.OfflineManager
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.Point
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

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
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var mapLibreMap by remember { mutableStateOf<MapLibreMap?>(null) }
    val mapView = remember(context) {
        // MapLibre.getInstance MUST run synchronously before constructing MapView(context)
        MapLibre.getInstance(context.applicationContext)
        runCatching {
            OfflineManager.getInstance(context.applicationContext)
                .setMaximumAmbientCacheSize(MapTilePolicy.OPENFREEMAP_MAX_BYTES, null)
        }
        HttpRequestUtil.setOkHttpClient(
            buildMapTilesHttpClient(
                tilesOverTor = tilesOverTor,
                torSocksPort = torSocksPort,
                onTileBlockedOverTor = onTileBlockedOverTor,
            )
        )
        MapView(context).apply { onCreate(null) }
    }

    LaunchedEffect(tilesOverTor, torSocksPort) {
        HttpRequestUtil.setOkHttpClient(
            buildMapTilesHttpClient(
                tilesOverTor = tilesOverTor,
                torSocksPort = torSocksPort,
                onTileBlockedOverTor = onTileBlockedOverTor,
            )
        )
    }

    DisposableEffect(lifecycleOwner, mapView) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> mapView.onStart()
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                Lifecycle.Event.ON_STOP -> mapView.onStop()
                Lifecycle.Event.ON_DESTROY -> mapView.onDestroy()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            runCatching { mapView.onPause() }
            runCatching { mapView.onStop() }
            runCatching { mapView.onDestroy() }
        }
    }

    LaunchedEffect(mapLibreMap, provider, customStyleUrl) {
        val map = mapLibreMap ?: return@LaunchedEffect
        val resolved = MapTilePolicy.resolveStyleSource(provider, customStyleUrl)
        val builder = when (resolved) {
            is ResolvedMapStyle.Uri -> Style.Builder().fromUri(resolved.styleUri)
            is ResolvedMapStyle.Json -> Style.Builder().fromJson(resolved.styleJson)
        }
        map.setStyle(builder) { style ->
            ensureMarkerLayers(style)
            updateMarkers(style, selfMarker, partnerMarker)
        }
    }

    LaunchedEffect(mapLibreMap, selfMarker, partnerMarker) {
        val style = mapLibreMap?.style ?: return@LaunchedEffect
        if (style.isFullyLoaded) {
            ensureMarkerLayers(style)
            updateMarkers(style, selfMarker, partnerMarker)
        }
    }

    LaunchedEffect(mapLibreMap, cameraTarget, cameraTrigger) {
        val map = mapLibreMap ?: return@LaunchedEffect
        moveCamera(map, selfMarker, partnerMarker, cameraTarget)
    }

    AndroidView(
        factory = {
            mapView.apply {
                getMapAsync { map ->
                    mapLibreMap = map
                }
            }
        },
        modifier = modifier,
    )
}

private fun buildMapTilesHttpClient(
    tilesOverTor: Boolean,
    torSocksPort: Int?,
    onTileBlockedOverTor: (TileFallbackAction.ShowTorBlockedBanner) -> Unit,
): OkHttpClient {
    val dispatcher = Dispatcher().apply {
        maxRequests = MapTilePolicy.OPENFREEMAP_MAX_CONCURRENT_REQUESTS
        maxRequestsPerHost = MapTilePolicy.OPENFREEMAP_MAX_CONCURRENT_REQUESTS
    }
    val builder = OkHttpClient.Builder()
        .dispatcher(dispatcher)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)

    if (MapTilePolicy.shouldBlockClearnetTiles(tilesOverTor, torSocksPort)) {
        // Fail closed when Tiles-over-Tor is enabled before Tor SOCKS5 finishes bootstrapping.
        builder.addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(503)
                .message("Waiting for Tor SOCKS5")
                .body(ByteArray(0).toResponseBody("application/octet-stream".toMediaType()))
                .build()
        }
        return builder.build()
    }

    builder.addInterceptor { chain ->
        val resp = chain.proceed(chain.request())
        val action = MapTilePolicy.handleTileHttpError(resp.code, tilesOverTor)
        if (action is TileFallbackAction.ShowTorBlockedBanner) {
            onTileBlockedOverTor(action)
        }
        resp
    }

    if (tilesOverTor && torSocksPort != null && torSocksPort > 0) {
        val socksAddr = InetSocketAddress(Socks5Connector.ipv4Loopback(), torSocksPort)
        val proxy = Proxy(Proxy.Type.SOCKS, socksAddr)
        // Prevent local clearnet DNS lookup by resolving to placeholder address + dialing unresolved host over SOCKS5h.
        builder.dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                listOf(InetAddress.getByAddress(hostname, byteArrayOf(127, 0, 0, 1)))
        })
        builder.socketFactory(Socks5hSocketFactory(proxy))
    }
    return builder.build()
}

private class Socks5hSocketFactory(
    private val socksProxy: Proxy,
) : SocketFactory() {
    override fun createSocket(): Socket = UnresolvedHostProxySocket(socksProxy)

    override fun createSocket(host: String, port: Int): Socket =
        createSocket().apply { connect(InetSocketAddress.createUnresolved(host, port)) }

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        createSocket().apply { connect(InetSocketAddress.createUnresolved(host, port)) }

    override fun createSocket(host: InetAddress, port: Int): Socket =
        createSocket().apply { connect(InetSocketAddress.createUnresolved(host.hostName, port)) }

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        createSocket().apply { connect(InetSocketAddress.createUnresolved(address.hostName, port)) }
}

private class UnresolvedHostProxySocket(proxy: Proxy) : Socket(proxy) {
    override fun connect(endpoint: SocketAddress?) {
        connect(endpoint, 0)
    }

    override fun connect(endpoint: SocketAddress?, timeout: Int) {
        val inet = endpoint as? InetSocketAddress ?: throw IOException("Unsupported endpoint: $endpoint")
        val target = if (inet.isUnresolved) inet else InetSocketAddress.createUnresolved(inet.hostString, inet.port)
        super.connect(target, timeout)
    }
}

private fun ensureMarkerLayers(style: Style) {
    if (style.getSource("self-source") == null) {
        style.addSource(GeoJsonSource("self-source"))
        style.addLayer(
            CircleLayer("self-accuracy", "self-source").withProperties(
                PropertyFactory.circleRadius(Expression.get("accRadius")),
                PropertyFactory.circleColor(Color.parseColor("#2563EB")),
                PropertyFactory.circleOpacity(0.16f),
            )
        )
        style.addLayer(
            CircleLayer("self-circle", "self-source").withProperties(
                PropertyFactory.circleRadius(10f),
                PropertyFactory.circleColor(Color.parseColor("#2563EB")),
                PropertyFactory.circleStrokeWidth(3f),
                PropertyFactory.circleStrokeColor(Color.WHITE),
            )
        )
        style.addLayer(
            SymbolLayer("self-label", "self-source").withProperties(
                PropertyFactory.textField("{label}"),
                PropertyFactory.textSize(12f),
                PropertyFactory.textOffset(arrayOf(0f, 1.6f)),
                PropertyFactory.textColor(Color.parseColor("#1E3A8A")),
                PropertyFactory.textHaloColor(Color.WHITE),
                PropertyFactory.textHaloWidth(1.5f),
            )
        )
    }
    if (style.getSource("partner-source") == null) {
        style.addSource(GeoJsonSource("partner-source"))
        style.addLayer(
            CircleLayer("partner-accuracy", "partner-source").withProperties(
                PropertyFactory.circleRadius(Expression.get("accRadius")),
                PropertyFactory.circleColor(Color.parseColor("#E11D48")),
                PropertyFactory.circleOpacity(0.16f),
            )
        )
        style.addLayer(
            CircleLayer("partner-circle", "partner-source").withProperties(
                PropertyFactory.circleRadius(11f),
                PropertyFactory.circleColor(Expression.get("markerColor")),
                PropertyFactory.circleStrokeWidth(3f),
                PropertyFactory.circleStrokeColor(Color.WHITE),
            )
        )
        style.addLayer(
            SymbolLayer("partner-label", "partner-source").withProperties(
                PropertyFactory.textField("{label}"),
                PropertyFactory.textSize(12f),
                PropertyFactory.textOffset(arrayOf(0f, 1.6f)),
                PropertyFactory.textColor(Color.parseColor("#881337")),
                PropertyFactory.textHaloColor(Color.WHITE),
                PropertyFactory.textHaloWidth(1.5f),
            )
        )
    }
}

private fun updateMarkers(style: Style, selfMarker: MapMarkerData?, partnerMarker: MapMarkerData?) {
    val selfSrc = style.getSourceAs<GeoJsonSource>("self-source")
    selfSrc?.setGeoJson(
        if (selfMarker != null) {
            FeatureCollection.fromFeature(
                Feature.fromGeometry(Point.fromLngLat(selfMarker.lng, selfMarker.lat)).apply {
                    addStringProperty("label", selfMarker.label)
                    addNumberProperty("accRadius", (selfMarker.accuracyMeters / 2.5f).coerceIn(14f, 44f))
                }
            )
        } else {
            FeatureCollection.fromFeatures(emptyArray())
        }
    )

    val partnerSrc = style.getSourceAs<GeoJsonSource>("partner-source")
    partnerSrc?.setGeoJson(
        if (partnerMarker != null) {
            val caption = buildString {
                append(partnerMarker.label)
                partnerMarker.batteryPct?.let { append(" · $it%") }
            }
            val colorHex = if (partnerMarker.isOnline) "#E11D48" else "#64748B"
            FeatureCollection.fromFeature(
                Feature.fromGeometry(Point.fromLngLat(partnerMarker.lng, partnerMarker.lat)).apply {
                    addStringProperty("label", caption)
                    addStringProperty("markerColor", colorHex)
                    addNumberProperty("accRadius", (partnerMarker.accuracyMeters / 2.5f).coerceIn(14f, 44f))
                }
            )
        } else {
            FeatureCollection.fromFeatures(emptyArray())
        }
    )
}

private fun moveCamera(
    map: MapLibreMap,
    selfMarker: MapMarkerData?,
    partnerMarker: MapMarkerData?,
    target: MapCameraTarget,
) {
    when (target) {
        MapCameraTarget.SELF -> if (selfMarker != null) {
            map.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(selfMarker.lat, selfMarker.lng), 15.0))
        }
        MapCameraTarget.PARTNER -> if (partnerMarker != null) {
            map.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(partnerMarker.lat, partnerMarker.lng), 15.0))
        }
        MapCameraTarget.BOTH -> {
            if (selfMarker != null && partnerMarker != null) {
                val bounds = LatLngBounds.Builder()
                    .include(LatLng(selfMarker.lat, selfMarker.lng))
                    .include(LatLng(partnerMarker.lat, partnerMarker.lng))
                    .build()
                map.animateCamera(CameraUpdateFactory.newLatLngBounds(bounds, 120))
            } else if (partnerMarker != null) {
                map.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(partnerMarker.lat, partnerMarker.lng), 14.0))
            } else if (selfMarker != null) {
                map.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(selfMarker.lat, selfMarker.lng), 14.0))
            }
        }
    }
}
