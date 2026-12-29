package dev.together.p2p.map

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.together.p2p.tor.TorHttpProxyConfig

@Composable
fun PartnerMapView(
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
    torHttpProxyConfig: TorHttpProxyConfig? = null,
    onMapLongClick: (Double, Double) -> Unit = { _, _ -> },
) {
    if (provider == MapProvider.GOOGLE_MAPS && GoogleMapsOption.isAvailableInBuild()) {
        GoogleMapsOptionView(
            selfMarker = selfMarker,
            partnerMarker = partnerMarker,
            cameraTarget = cameraTarget,
            cameraTrigger = cameraTrigger,
            modifier = modifier,
            tilesOverTor = tilesOverTor,
            torSocksPort = torSocksPort,
            torHttpProxyConfig = torHttpProxyConfig,
            onTileBlockedOverTor = onTileBlockedOverTor,
            historyOverlay = historyOverlay,
            sharedPlaces = sharedPlaces,
            tileReloadTrigger = tileReloadTrigger,
            cameraFocusPoint = cameraFocusPoint,
            onMapLongClick = onMapLongClick,
        )
    } else {
        MapLibreMapView(
            provider = provider,
            customStyleUrl = customStyleUrl,
            tilesOverTor = tilesOverTor,
            torSocksPort = torSocksPort,
            selfMarker = selfMarker,
            partnerMarker = partnerMarker,
            cameraTarget = cameraTarget,
            cameraTrigger = cameraTrigger,
            onTileBlockedOverTor = onTileBlockedOverTor,
            modifier = modifier,
            historyOverlay = historyOverlay,
            sharedPlaces = sharedPlaces,
            tileReloadTrigger = tileReloadTrigger,
            cameraFocusPoint = cameraFocusPoint,
            torHttpProxyConfig = torHttpProxyConfig,
            onMapLongClick = onMapLongClick,
        )
    }
}
