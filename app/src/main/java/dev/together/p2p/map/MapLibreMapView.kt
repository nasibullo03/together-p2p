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
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.module.http.HttpRequestUtil
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.Point
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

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

    LaunchedEffect(tilesOverTor, torSocksPort) {
        val dispatcher = Dispatcher().apply {
            maxRequests = MapTilePolicy.OPENFREEMAP_MAX_CONCURRENT_REQUESTS
            maxRequestsPerHost = MapTilePolicy.OPENFREEMAP_MAX_CONCURRENT_REQUESTS
        }
        val builder = OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val resp = chain.proceed(chain.request())
                val action = MapTilePolicy.handleTileHttpError(resp.code, tilesOverTor)
                if (action is TileFallbackAction.ShowTorBlockedBanner) {
                    onTileBlockedOverTor(action)
                }
                resp
            }
        if (tilesOverTor && torSocksPort != null && torSocksPort > 0) {
            builder.proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress(InetAddress.getLoopbackAddress(), torSocksPort)))
        }
        HttpRequestUtil.setOkHttpClient(builder.build())
    }

    remember(context) {
        MapLibre.getInstance(context.applicationContext)
    }

    var mapLibreMap by remember { mutableStateOf<MapLibreMap?>(null) }
    val mapView = remember(context) {
        MapView(context).apply { onCreate(null) }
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

private fun ensureMarkerLayers(style: Style) {
    if (style.getSource("self-source") == null) {
        style.addSource(GeoJsonSource("self-source"))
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
            CircleLayer("partner-circle", "partner-source").withProperties(
                PropertyFactory.circleRadius(11f),
                PropertyFactory.circleColor(Color.parseColor("#E11D48")),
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
                }
            )
        } else {
            FeatureCollection.fromFeatures(emptyArray())
        }
    )

    val partnerSrc = style.getSourceAs<GeoJsonSource>("partner-source")
    partnerSrc?.setGeoJson(
        if (partnerMarker != null) {
            FeatureCollection.fromFeature(
                Feature.fromGeometry(Point.fromLngLat(partnerMarker.lng, partnerMarker.lat)).apply {
                    addStringProperty("label", partnerMarker.label)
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
