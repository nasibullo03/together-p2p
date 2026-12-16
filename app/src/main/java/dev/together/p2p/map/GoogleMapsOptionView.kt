package dev.together.p2p.map

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.together.p2p.BuildConfig

object GoogleMapsOption {
    fun isAvailableInBuild(): Boolean = BuildConfig.ENABLE_GOOGLE_MAPS
}

@Composable
fun GoogleMapsOptionView(
    selfMarker: MapMarkerData?,
    partnerMarker: MapMarkerData?,
    cameraTarget: MapCameraTarget,
    cameraTrigger: Int,
    modifier: Modifier = Modifier,
    historyOverlay: HistoryRouteOverlay = HistoryRouteOverlay(),
) {
    // When built without -PenableGoogleMaps=true, fallback cleanly to MapLibre
    if (!GoogleMapsOption.isAvailableInBuild()) {
        MapLibreMapView(
            provider = MapProvider.MAPLIBRE_OPENFREEMAP_LIGHT,
            customStyleUrl = "",
            tilesOverTor = false,
            torSocksPort = null,
            selfMarker = selfMarker,
            partnerMarker = partnerMarker,
            cameraTarget = cameraTarget,
            cameraTrigger = cameraTrigger,
            onTileBlockedOverTor = {},
            modifier = modifier,
            historyOverlay = historyOverlay,
        )
        return
    }
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(
            text = "Google Maps SDK активен (требуется ключ сборки MAPS_API_KEY)",
            modifier = Modifier.padding(16.dp),
        )
    }
}
