package dev.together.p2p.map

enum class MapProvider(val titleRu: String) {
    MAPLIBRE_OPENFREEMAP_LIGHT("OpenFreeMap (Светлая, приватно)"),
    MAPLIBRE_OPENFREEMAP_DARK("OpenFreeMap (Тёмная, приватно)"),
    MAPLIBRE_SATELLITE("Открытый спутник (MapLibre)"),
    MAPLIBRE_CUSTOM("Свой стиль / .pmtiles (MapLibre)"),
    GOOGLE_MAPS("Google Maps (опционально)"),
}

data class MapMarkerData(
    val lat: Double,
    val lng: Double,
    val accuracyMeters: Float,
    val label: String,
    val avatarPath: String?,
    val isOnline: Boolean,
    val batteryPct: Int?,
)

enum class MapCameraTarget {
    SELF,
    PARTNER,
    BOTH,
}
