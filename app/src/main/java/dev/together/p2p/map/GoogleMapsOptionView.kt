package dev.together.p2p.map

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.together.p2p.BuildConfig
import dev.together.p2p.tor.TorHttpProxyConfig

object GoogleMapsOption {
    private val hasMapsSdk: Boolean = runCatching {
        Class.forName("com.google.android.gms.maps.GoogleMap")
        true
    }.getOrDefault(false)

    fun isAvailableInBuild(): Boolean = BuildConfig.ENABLE_GOOGLE_MAPS && hasMapsSdk
}

@Composable
fun GoogleMapsOptionView(
    selfMarker: MapMarkerData?,
    partnerMarker: MapMarkerData?,
    cameraTarget: MapCameraTarget,
    cameraTrigger: Int,
    modifier: Modifier = Modifier,
    tilesOverTor: Boolean = true,
    torSocksPort: Int? = null,
    torHttpProxyConfig: TorHttpProxyConfig? = null,
    onTileBlockedOverTor: (TileFallbackAction.ShowTorBlockedBanner) -> Unit = {},
    historyOverlay: HistoryRouteOverlay = HistoryRouteOverlay(),
    sharedPlaces: List<MapPlacePin> = emptyList(),
    tileReloadTrigger: Int = 0,
    cameraFocusPoint: LatLngPair? = null,
    onMapLongClick: (Double, Double) -> Unit = { _, _ -> },
) {
    // Fallback cleanly to MapLibre preserving full Tor privacy & map interactions when SDK is absent.
    Box(modifier = modifier.fillMaxSize()) {
        MapLibreMapView(
            provider = MapProvider.MAPLIBRE_OPENFREEMAP_LIGHT,
            customStyleUrl = "",
            tilesOverTor = tilesOverTor,
            torSocksPort = torSocksPort,
            selfMarker = selfMarker,
            partnerMarker = partnerMarker,
            cameraTarget = cameraTarget,
            cameraTrigger = cameraTrigger,
            onTileBlockedOverTor = onTileBlockedOverTor,
            modifier = Modifier.fillMaxSize(),
            historyOverlay = historyOverlay,
            sharedPlaces = sharedPlaces,
            tileReloadTrigger = tileReloadTrigger,
            cameraFocusPoint = cameraFocusPoint,
            torHttpProxyConfig = torHttpProxyConfig,
            onMapLongClick = onMapLongClick,
        )
        if (BuildConfig.ENABLE_GOOGLE_MAPS && !GoogleMapsOption.isAvailableInBuild()) {
            Surface(
                tonalElevation = 3.dp,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(12.dp),
            ) {
                Text(
                    text = "Модуль Google Maps SDK не подключён в этой сборке — показана карта MapLibre.",
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
        }
    }
}
