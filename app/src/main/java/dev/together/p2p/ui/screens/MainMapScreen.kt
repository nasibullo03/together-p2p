package dev.together.p2p.ui.screens

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CenterFocusStrong
import androidx.compose.material.icons.outlined.MyLocation
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PersonPinCircle
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Replay
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.together.p2p.location.HistoryTimelineSummarizer
import dev.together.p2p.location.TrackingMode
import dev.together.p2p.map.HistoryOwnerFilter
import dev.together.p2p.map.LatLngPair
import dev.together.p2p.map.MapCameraTarget
import dev.together.p2p.map.MapMarkerData
import dev.together.p2p.map.MapPlacePin
import dev.together.p2p.map.MapProvider
import dev.together.p2p.map.MapProximityPolicy
import dev.together.p2p.map.PartnerMapView
import dev.together.p2p.map.TileFallbackAction
import dev.together.p2p.protocol.PulseType
import dev.together.p2p.storage.HistoryOwner
import dev.together.p2p.ui.AppUiState
import dev.together.p2p.ui.PairingStep
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun MainMapScreen(
    state: AppUiState,
    onSelectMapProvider: (MapProvider) -> Unit,
    onToggleTilesOverTor: (Boolean) -> Unit,
    onRotateTorExit: () -> Unit,
    onDismissTorBlockedBanner: () -> Unit,
    onTileBlockedOverTor: (TileFallbackAction.ShowTorBlockedBanner) -> Unit,
    onPingPartner: () -> Unit,
    onSendPulse: (PulseType) -> Unit,
    onProbePresence: () -> Unit,
    onDismissPingBanner: () -> Unit,
    onDismissLoveBanner: () -> Unit,
    onSelectTrackingMode: (TrackingMode, Long?) -> Unit,
    onSelectHistoryFilter: (HistoryOwnerFilter) -> Unit,
    onSelectHistoryWindowHours: (Int) -> Unit,
    onChangeHistoryReplay: (Float?) -> Unit,
    onToggleHistoryReplayPlay: () -> Unit = {},
    onCycleHistoryReplaySpeed: () -> Unit = {},
    onWipeHistory: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenPairing: () -> Unit,
    modifier: Modifier = Modifier,
    onEnableHistoryRecording: () -> Unit = {},
    onOpenHistoryRetentionSettings: () -> Unit = onOpenSettings,
    onUpdateHistoryRetentionHours: ((Int) -> Unit)? = null,
    onUpdateSelfMoodNote: (emoji: String, text: String, ttlHours: Int) -> Unit = { _, _, _ -> },
    onClearSelfMoodNote: () -> Unit = {},
    onSaveSharedPlace: (name: String, emoji: String, lat: Double, lng: Double, radiusMeters: Float) -> Unit = { _, _, _, _, _ -> },
    onUpdateSharedPlace: (placeId: String, name: String, emoji: String, radiusMeters: Float) -> Unit = { _, _, _, _ -> },
    onDeleteSharedPlace: (String) -> Unit = {},
) {
    var showFingerprintDialog by remember { mutableStateOf(false) }
    var showMoodDialog by remember { mutableStateOf(false) }
    var showPlacesDialog by remember { mutableStateOf(false) }
    var draftPlaceLatLng by remember { mutableStateOf<Pair<Double, Double>?>(null) }
    var showRoutesOnMap by remember { mutableStateOf(false) }
    var routesAutoEnabledByReplay by remember { mutableStateOf(false) }
    var cameraTarget by remember { mutableStateOf(MapCameraTarget.BOTH) }
    var cameraFocusPoint by remember { mutableStateOf<LatLngPair?>(null) }
    var cameraTrigger by remember { mutableIntStateOf(0) }
    var sheetAnchor by remember { mutableStateOf(PartnerSheetAnchor.HALF) }

    val selfMarker = remember(state.selfLat, state.selfLng, state.selfAccuracy, state.profile, state.selfBatteryPct, state.settings.activeTrackingMode) {
        val lat = state.selfLat
        val lng = state.selfLng
        if (lat != null && lng != null) {
            MapMarkerData(
                lat = lat,
                lng = lng,
                accuracyMeters = state.selfAccuracy,
                label = state.profile.displayName.ifBlank { "Я" },
                avatarPath = state.profile.avatarPath,
                isOnline = !state.settings.appSettings.isInvisiblePaused,
                batteryPct = state.selfBatteryPct,
                isPaused = state.settings.appSettings.isInvisiblePaused,
                avatarSha256 = state.profile.avatarSha256,
            )
        } else null
    }

    val partnerMarker = remember(state.partnerState, state.peerConnected, state.presenceOnline) {
        val p = state.partnerState
        if (p?.lat != null && p.lng != null) {
            MapMarkerData(
                lat = p.lat,
                lng = p.lng,
                accuracyMeters = p.accuracyMeters ?: 30f,
                label = p.displayName.ifBlank { "Партнёр" },
                avatarPath = p.avatarPath,
                isOnline = state.peerConnected || state.presenceOnline,
                batteryPct = p.batteryPct,
                isPaused = p.isPaused,
                avatarSha256 = p.avatarSha256,
            )
        } else null
    }

    val partnerBitmap by produceState<Bitmap?>(initialValue = null, state.partnerState?.avatarPath, state.partnerState?.avatarSha256) {
        value = withContext(Dispatchers.IO) {
            decodeUiAvatarDownsampled(state.partnerState?.avatarPath)
        }
    }

    LaunchedEffect(state.historyReplayProgress) {
        if (state.historyReplayProgress == null && routesAutoEnabledByReplay) {
            routesAutoEnabledByReplay = false
            showRoutesOnMap = false
        }
    }

    val activeReplayPoints = state.historyPlaybackSnapshot ?: state.historyPoints
    val historyOverlay by produceState(
        initialValue = dev.together.p2p.map.HistoryRouteOverlay(),
        activeReplayPoints,
        showRoutesOnMap,
        state.historyReplayProgress,
    ) {
        value = if (!showRoutesOnMap && state.historyReplayProgress == null) {
            dev.together.p2p.map.HistoryRouteOverlay()
        } else {
            withContext(Dispatchers.Default) {
                val sortedAll = activeReplayPoints.sortedBy { it.timestampUtcMs }
                val replayTs = state.historyReplayProgress?.let { prog ->
                    if (sortedAll.isNotEmpty()) {
                        HistoryTimelineSummarizer.progressToTimestampMs(sortedAll, prog)
                    } else null
                }
                val visiblePts = if (replayTs != null) {
                    sortedAll.filter { it.timestampUtcMs <= replayTs }
                } else {
                    sortedAll
                }
                val selfPts = visiblePts.filter { it.owner == HistoryOwner.SELF }
                val partnerPts = visiblePts.filter { it.owner == HistoryOwner.PARTNER }
                dev.together.p2p.map.HistoryRouteOverlay(
                    selfSegments = MapProximityPolicy.splitRoutePolylines(selfPts),
                    partnerSegments = MapProximityPolicy.splitRoutePolylines(partnerPts),
                    replaySelfPoint = replayTs?.let { selfPts.lastOrNull()?.let { LatLngPair(it.lat, it.lng) } },
                    replayPartnerPoint = replayTs?.let { partnerPts.lastOrNull()?.let { LatLngPair(it.lat, it.lng) } },
                )
            }
        }
    }

    if (showMoodDialog) {
        val cur = state.settings.appSettings
        val activeSelfText = cur.selfMoodText.takeIf {
            cur.selfMoodExpiresAtUtcMs == 0L || cur.selfMoodExpiresAtUtcMs > System.currentTimeMillis()
        }.orEmpty()
        MoodNoteDialog(
            initialEmoji = cur.selfMoodEmoji,
            initialText = activeSelfText,
            onSave = onUpdateSelfMoodNote,
            onClear = onClearSelfMoodNote,
            onDismiss = { showMoodDialog = false },
            partnerSupportsV3 = state.partnerSupportsV3 || !state.peerConnected,
        )
    }

    if (showPlacesDialog) {
        val partnerCoord = state.partnerState?.let {
            if (it.lat != null && it.lng != null) it.lat to it.lng else null
        }
        val selfCoord = if (state.selfLat != null && state.selfLng != null) state.selfLat to state.selfLng else null
        SharedPlacesDialog(
            places = state.sharedPlaces,
            draftLatLng = draftPlaceLatLng,
            selfLatLng = selfCoord,
            partnerLatLng = partnerCoord,
            onAddPlace = { n, e, lat, lng, r ->
                onSaveSharedPlace(n, e, lat, lng, r)
                draftPlaceLatLng = null
            },
            onUpdatePlace = onUpdateSharedPlace,
            onDeletePlace = onDeleteSharedPlace,
            onFocusPlace = { place ->
                cameraFocusPoint = LatLngPair(place.lat, place.lng)
                cameraTrigger++
            },
            onDismiss = {
                draftPlaceLatLng = null
                showPlacesDialog = false
            },
            partnerSupportsV3 = state.partnerSupportsV3 || !state.peerConnected,
        )
    }

    if (showFingerprintDialog) {
        TorStatusDialog(
            state = state,
            onProbePresence = onProbePresence,
            onRotateTorExit = onRotateTorExit,
            onDismiss = { showFingerprintDialog = false },
        )
    }

    Column(modifier = modifier.fillMaxSize()) {
        val sharedPlacePins = remember(state.sharedPlaces) {
            state.sharedPlaces.map { p ->
                MapPlacePin(
                    placeId = p.placeId,
                    name = p.name,
                    emoji = p.emoji,
                    lat = p.lat,
                    lng = p.lng,
                    radiusMeters = p.radiusMeters,
                )
            }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            PartnerMapView(
                provider = state.settings.mapProvider,
                customStyleUrl = state.settings.customMapStyleUrl,
                tilesOverTor = state.settings.tilesOverTor,
                torSocksPort = state.torSocksPort,
                selfMarker = selfMarker,
                partnerMarker = partnerMarker,
                cameraTarget = cameraTarget,
                cameraTrigger = cameraTrigger,
                onTileBlockedOverTor = onTileBlockedOverTor,
                historyOverlay = historyOverlay,
                sharedPlaces = sharedPlacePins,
                tileReloadTrigger = state.tileReloadTrigger,
                cameraFocusPoint = cameraFocusPoint,
                torHttpProxyConfig = state.torHttpProxyConfig,
                onMapLongClick = { lat, lng ->
                    if (state.pairingStep == PairingStep.PAIRED) {
                        draftPlaceLatLng = lat to lng
                        showPlacesDialog = true
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )

            MapTopHeaderAndBanners(
                state = state,
                onSelectMapProvider = onSelectMapProvider,
                onToggleTilesOverTor = onToggleTilesOverTor,
                onRotateTorExit = onRotateTorExit,
                onDismissTorBlockedBanner = onDismissTorBlockedBanner,
                onOpenSettings = onOpenSettings,
                onOpenTorDialog = { showFingerprintDialog = true },
                onDismissPingBanner = onDismissPingBanner,
                onDismissLoveBanner = onDismissLoveBanner,
                onSendPulse = onSendPulse,
                modifier = Modifier.align(Alignment.TopCenter),
            )

            // Compact mini replay control over the map when sheet is collapsed during replay
            val replayProg = state.historyReplayProgress
            if (replayProg != null && sheetAnchor != PartnerSheetAnchor.EXPANDED) {
                val sortedSnap = remember(activeReplayPoints) { activeReplayPoints.sortedBy { it.timestampUtcMs } }
                val tsMs = remember(sortedSnap, replayProg) {
                    HistoryTimelineSummarizer.progressToTimestampMs(sortedSnap, replayProg)
                }
                val timeFmt = remember { SimpleDateFormat("dd MMM, HH:mm", Locale.getDefault()) }
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
                    shadowElevation = 6.dp,
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(start = 12.dp, bottom = 14.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        IconButton(
                            onClick = onToggleHistoryReplayPlay,
                            modifier = Modifier.size(48.dp),
                        ) {
                            Icon(
                                imageVector = if (state.historyReplayPlaying) Icons.Outlined.Pause else Icons.Outlined.PlayArrow,
                                contentDescription = if (state.historyReplayPlaying) "Пауза маршрута" else "Продолжить маршрут",
                            )
                        }
                        if (tsMs != null) {
                            Text(
                                text = timeFmt.format(Date(tsMs)),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        FilterChip(
                            selected = false,
                            onClick = onCycleHistoryReplaySpeed,
                            label = { Text("${state.historyReplaySpeed.toInt()}×", fontSize = 11.sp) },
                        )
                        IconButton(
                            onClick = { onChangeHistoryReplay(null) },
                            modifier = Modifier.size(48.dp),
                        ) {
                            Icon(Icons.Outlined.Replay, contentDescription = "Закрыть повтор маршрута")
                        }
                    }
                }
            }

            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 12.dp, bottom = 14.dp),
            ) {
                androidx.compose.animation.AnimatedVisibility(
                    visible = sheetAnchor != PartnerSheetAnchor.EXPANDED,
                    enter = fadeIn(),
                    exit = fadeOut(),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SmallFloatingActionButton(
                        onClick = {
                            cameraFocusPoint = null
                            cameraTarget = MapCameraTarget.SELF
                            cameraTrigger++
                        },
                        containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.95f),
                    ) {
                        Icon(Icons.Outlined.MyLocation, contentDescription = "Моя позиция")
                    }
                    SmallFloatingActionButton(
                        onClick = {
                            cameraFocusPoint = null
                            cameraTarget = MapCameraTarget.PARTNER
                            cameraTrigger++
                        },
                        containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.95f),
                    ) {
                        Icon(Icons.Outlined.PersonPinCircle, contentDescription = "Партнёр")
                    }
                    SmallFloatingActionButton(
                        onClick = {
                            cameraFocusPoint = null
                            cameraTarget = MapCameraTarget.BOTH
                            cameraTrigger++
                        },
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                    ) {
                        Icon(Icons.Outlined.CenterFocusStrong, contentDescription = "Найти обоих")
                    }
                }
            }
            }
        }

        PartnerBottomSheet(
            state = state,
            sheetAnchor = sheetAnchor,
            onChangeSheetAnchor = { sheetAnchor = it },
            partnerBitmap = partnerBitmap,
            showRoutesOnMap = showRoutesOnMap,
            onToggleRoutesOnMap = { enabled ->
                routesAutoEnabledByReplay = false
                showRoutesOnMap = enabled
            },
            onPingPartner = onPingPartner,
            onSendPulse = onSendPulse,
            onSelectTrackingMode = onSelectTrackingMode,
            onSelectHistoryFilter = onSelectHistoryFilter,
            onSelectHistoryWindowHours = onSelectHistoryWindowHours,
            onChangeHistoryReplay = { prog ->
                if (prog != null && !showRoutesOnMap) {
                    routesAutoEnabledByReplay = true
                    showRoutesOnMap = true
                } else if (prog == null && routesAutoEnabledByReplay) {
                    routesAutoEnabledByReplay = false
                    showRoutesOnMap = false
                }
                onChangeHistoryReplay(prog)
            },
            useExternalReplayControls = true,
            onToggleHistoryReplayPlay = onToggleHistoryReplayPlay,
            onCycleHistoryReplaySpeed = onCycleHistoryReplaySpeed,
            onWipeHistory = onWipeHistory,
            onEnableHistoryRecording = onEnableHistoryRecording,
            onOpenSettings = onOpenHistoryRetentionSettings,
            onOpenPairing = onOpenPairing,
            onOpenMoodDialog = { showMoodDialog = true },
            onOpenPlacesDialog = {
                draftPlaceLatLng = null
                showPlacesDialog = true
            },
            onUpdateHistoryRetentionHours = onUpdateHistoryRetentionHours,
        )
    }
}

private fun decodeUiAvatarDownsampled(path: String?, targetPx: Int = 144): Bitmap? =
    dev.together.p2p.storage.AvatarProcessor.decodeAvatarBitmap(path, targetPx)
