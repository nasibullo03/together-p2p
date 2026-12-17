package dev.together.p2p.ui.screens

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BatteryChargingFull
import androidx.compose.material.icons.outlined.BatteryStd
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.CenterFocusStrong
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Favorite
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.MyLocation
import androidx.compose.material.icons.outlined.NetworkCheck
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.PersonPinCircle
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Timeline
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.outlined.WavingHand
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.together.p2p.location.GeoMath
import dev.together.p2p.location.RomanticStatsCalculator
import dev.together.p2p.location.TrackingMode
import dev.together.p2p.map.DistanceFormatter
import dev.together.p2p.map.GoogleMapsOption
import dev.together.p2p.map.HistoryOwnerFilter
import dev.together.p2p.map.HistoryRouteOverlay
import dev.together.p2p.map.LatLngPair
import dev.together.p2p.map.MapCameraTarget
import dev.together.p2p.map.MapMarkerData
import dev.together.p2p.map.MapPlacePin
import dev.together.p2p.map.MapProvider
import dev.together.p2p.map.MapProximityPolicy
import dev.together.p2p.map.PartnerMapView
import dev.together.p2p.map.TileFallbackAction
import dev.together.p2p.protocol.ActivityState
import dev.together.p2p.protocol.PulseType
import dev.together.p2p.storage.HistoryOwner
import dev.together.p2p.tor.TorStatus
import dev.together.p2p.ui.AppUiState
import dev.together.p2p.ui.PairingStep
import dev.together.p2p.ui.theme.EmeraldOnline
import dev.together.p2p.ui.theme.SapphireSelf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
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
    onSelectTrackingMode: (TrackingMode) -> Unit,
    onSelectHistoryFilter: (HistoryOwnerFilter) -> Unit,
    onSelectHistoryWindowHours: (Int) -> Unit,
    onChangeHistoryReplay: (Float?) -> Unit,
    onWipeHistory: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenPairing: () -> Unit,
    modifier: Modifier = Modifier,
    onToggleHistoryExpanded: () -> Unit = {},
    onUpdateSelfMoodNote: (emoji: String, text: String, ttlHours: Int) -> Unit = { _, _, _ -> },
    onClearSelfMoodNote: () -> Unit = {},
    onSaveSharedPlace: (name: String, emoji: String, lat: Double, lng: Double, radiusMeters: Float) -> Unit = { _, _, _, _, _ -> },
    onDeleteSharedPlace: (String) -> Unit = {},
) {
    var layerMenuExpanded by remember { mutableStateOf(false) }
    var showFingerprintDialog by remember { mutableStateOf(false) }
    var showMoodDialog by remember { mutableStateOf(false) }
    var showPlacesDialog by remember { mutableStateOf(false) }
    var draftPlaceLatLng by remember { mutableStateOf<Pair<Double, Double>?>(null) }
    var showRoutesOnMap by remember { mutableStateOf(false) }
    var cameraTarget by remember { mutableStateOf(MapCameraTarget.BOTH) }
    var cameraFocusPoint by remember { mutableStateOf<LatLngPair?>(null) }
    var cameraTrigger by remember { mutableIntStateOf(0) }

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

    val historyOverlay = remember(state.historyPoints, showRoutesOnMap, state.historyReplayProgress) {
        if (!showRoutesOnMap && state.historyReplayProgress == null) {
            HistoryRouteOverlay()
        } else {
            val sortedAll = state.historyPoints.sortedBy { it.timestampUtcMs }
            val replayTs = state.historyReplayProgress?.let { prog ->
                if (sortedAll.isNotEmpty()) {
                    val idx = ((sortedAll.size - 1) * prog).roundToInt().coerceIn(0, sortedAll.lastIndex)
                    sortedAll[idx].timestampUtcMs
                } else null
            }
            val visiblePts = if (replayTs != null) {
                sortedAll.filter { it.timestampUtcMs <= replayTs }
            } else {
                sortedAll
            }
            val selfPts = visiblePts.filter { it.owner == HistoryOwner.SELF }
            val partnerPts = visiblePts.filter { it.owner == HistoryOwner.PARTNER }
            HistoryRouteOverlay(
                selfSegments = MapProximityPolicy.splitRoutePolylines(selfPts),
                partnerSegments = MapProximityPolicy.splitRoutePolylines(partnerPts),
                replaySelfPoint = replayTs?.let { selfPts.lastOrNull()?.let { LatLngPair(it.lat, it.lng) } },
                replayPartnerPoint = replayTs?.let { partnerPts.lastOrNull()?.let { LatLngPair(it.lat, it.lng) } },
            )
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
            onDeletePlace = onDeleteSharedPlace,
            onFocusPlace = { place ->
                cameraFocusPoint = LatLngPair(place.lat, place.lng)
                cameraTrigger++
            },
            onDismiss = {
                draftPlaceLatLng = null
                showPlacesDialog = false
            },
        )
    }

    if (showFingerprintDialog) {
        val createdStr = remember(state.sessionCreatedAtMs) {
            state.sessionCreatedAtMs?.let {
                SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(it))
            } ?: "—"
        }
        AlertDialog(
            onDismissRequest = { showFingerprintDialog = false },
            title = { Text("Шифрованный канал Tor") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = if (state.peerConnected) {
                            "Сквозная Noise-сессия активна"
                        } else {
                            "Ожидание активного соединения"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "Отпечаток ключа: ${state.sessionFingerprint ?: "не создан"}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                    Text("Сеанс с: $createdStr", style = MaterialTheme.typography.bodySmall)
                    Text("Сокет: ${state.lastDialStatus ?: "—"}", style = MaterialTheme.typography.bodySmall)
                    if (state.presenceOnline && state.presenceRttMs != null) {
                        Text("Отклик присутствия: ${state.presenceRttMs} мс", style = MaterialTheme.typography.bodySmall)
                    }
                    state.lastTorDiagnostic?.let { diag ->
                        Text(
                            text = "Tor: $diag",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showFingerprintDialog = false }) { Text("Закрыть") }
            },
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
        // Full-bleed responsive map pane taking remaining space smoothly above bottom card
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
                onMapLongClick = { lat, lng ->
                    if (state.pairingStep == PairingStep.PAIRED) {
                        draftPlaceLatLng = lat to lng
                        showPlacesDialog = true
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )

            // Floating translucent top header + notification banners
            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TorStatusPill(
                        status = state.torStatus,
                        peerConnected = state.peerConnected,
                        presenceRttMs = if (state.presenceOnline) state.presenceRttMs else null,
                        isPaused = state.settings.appSettings.isInvisiblePaused,
                        onClick = { showFingerprintDialog = true },
                    )

                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                        shadowElevation = 4.dp,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 4.dp),
                        ) {
                            IconButton(onClick = onProbePresence) {
                                Icon(Icons.Outlined.NetworkCheck, contentDescription = "Проверить связь")
                            }
                            IconButton(onClick = { showFingerprintDialog = true }) {
                                Icon(Icons.Outlined.Key, contentDescription = "Шифрование Tor")
                            }
                            Box {
                                IconButton(onClick = { layerMenuExpanded = true }) {
                                    Icon(Icons.Outlined.Layers, contentDescription = "Выбор карты")
                                }
                                DropdownMenu(
                                    expanded = layerMenuExpanded,
                                    onDismissRequest = { layerMenuExpanded = false },
                                ) {
                                    MapProvider.entries
                                        .filter { it != MapProvider.GOOGLE_MAPS || GoogleMapsOption.isAvailableInBuild() }
                                        .forEach { provider ->
                                            val selected = state.settings.mapProvider == provider
                                            DropdownMenuItem(
                                                text = {
                                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                                        RadioButton(selected = selected, onClick = null)
                                                        Spacer(modifier = Modifier.width(6.dp))
                                                        Text(provider.titleRu)
                                                    }
                                                },
                                                onClick = {
                                                    layerMenuExpanded = false
                                                    onSelectMapProvider(provider)
                                                },
                                            )
                                        }
                                    HorizontalDivider()
                                    DropdownMenuItem(
                                        text = {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                modifier = Modifier.fillMaxWidth(),
                                            ) {
                                                Text("Тайлы через Tor")
                                                Spacer(modifier = Modifier.width(12.dp))
                                                Switch(
                                                    checked = state.settings.tilesOverTor,
                                                    onCheckedChange = null,
                                                )
                                            }
                                        },
                                        onClick = { onToggleTilesOverTor(!state.settings.tilesOverTor) },
                                    )
                                }
                            }
                            IconButton(onClick = onOpenSettings) {
                                Icon(Icons.Outlined.Settings, contentDescription = "Настройки")
                            }
                        }
                    }
                }

                AnimatedVisibility(
                    visible = state.incomingLoveBanner != null,
                    enter = fadeIn(),
                    exit = fadeOut(),
                ) {
                    state.incomingLoveBanner?.let { msg ->
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primary),
                            shape = RoundedCornerShape(18.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = msg,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                    style = MaterialTheme.typography.titleSmall,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(
                                    onClick = {
                                        onSendPulse(PulseType.MISS_YOU)
                                        onDismissLoveBanner()
                                    },
                                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onPrimary),
                                ) {
                                    Text("Ответить ❤️", maxLines = 1, softWrap = false, fontSize = 12.sp)
                                }
                                IconButton(onClick = onDismissLoveBanner, modifier = Modifier.size(28.dp)) {
                                    Icon(
                                        Icons.Outlined.Close,
                                        contentDescription = "Закрыть",
                                        tint = MaterialTheme.colorScheme.onPrimary,
                                    )
                                }
                            }
                        }
                    }
                }

                state.torTileBlockedBanner?.let {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = "Сервер тайлов ограничил выходной узел Tor (403/429).",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = onRotateTorExit) { Text("Сменить узел") }
                                Button(
                                    onClick = {
                                        onToggleTilesOverTor(false)
                                        onDismissTorBlockedBanner()
                                    },
                                ) {
                                    Text("Прямые тайлы")
                                }
                            }
                        }
                    }
                }

                state.pingStatusBanner?.let { banner ->
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.96f),
                        shadowElevation = 4.dp,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = banner,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = onDismissPingBanner) { Text("ОК") }
                        }
                    }
                }
            }

            // Camera FAB stack cleanly anchored at bottom-right of map area
            Column(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 12.dp, bottom = 14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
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

        // Docked romantic bottom card (compact by default, smoothly expandable for History & Timeline)
        Surface(
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
            shadowElevation = 14.dp,
            modifier = Modifier
                .fillMaxWidth()
                .animateContentSize(animationSpec = spring(stiffness = Spring.StiffnessMediumLow)),
        ) {
            DockedRomanticPanel(
                state = state,
                historyExpanded = state.historyExpanded,
                onToggleHistoryExpanded = onToggleHistoryExpanded,
                showRoutesOnMap = showRoutesOnMap,
                onToggleRoutesOnMap = { enabled -> showRoutesOnMap = enabled },
                onPingPartner = onPingPartner,
                onSendPulse = onSendPulse,
                onSelectTrackingMode = onSelectTrackingMode,
                onSelectHistoryFilter = onSelectHistoryFilter,
                onSelectHistoryWindowHours = onSelectHistoryWindowHours,
                onChangeHistoryReplay = { prog ->
                    if (prog != null) showRoutesOnMap = true
                    onChangeHistoryReplay(prog)
                },
                onWipeHistory = onWipeHistory,
                onOpenPairing = onOpenPairing,
                onOpenMoodDialog = { showMoodDialog = true },
                onOpenPlacesDialog = {
                    draftPlaceLatLng = null
                    showPlacesDialog = true
                },
            )
        }
    }
}

@Composable
private fun TorStatusPill(
    status: TorStatus,
    peerConnected: Boolean,
    presenceRttMs: Long?,
    isPaused: Boolean,
    onClick: () -> Unit,
) {
    val (label, dotColor) = when {
        isPaused -> "Невидимка" to Color(0xFF6B7280)
        peerConnected && presenceRttMs != null -> "Связь защищена ❤️ · ${presenceRttMs} мс" to EmeraldOnline
        peerConnected -> "Связь защищена ❤️" to EmeraldOnline
        status == TorStatus.CONNECTED_DIRECT ||
            status == TorStatus.CONNECTED_SNOWFLAKE ||
            status == TorStatus.CONNECTED_OBFS4 -> "В сети · ждём пару" to SapphireSelf
        status == TorStatus.BOOTSTRAPPING -> "Соединяемся…" to Color(0xFFD97706)
        status == TorStatus.SLEEPING -> "Пауза" to Color(0xFF6B7280)
        status == TorStatus.ERROR -> "Переподключение…" to Color(0xFFDC2626)
        else -> "Соединяемся…" to Color(0xFF6B7280)
    }

    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
        shadowElevation = 4.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DockedRomanticPanel(
    state: AppUiState,
    historyExpanded: Boolean,
    onToggleHistoryExpanded: () -> Unit,
    showRoutesOnMap: Boolean,
    onToggleRoutesOnMap: (Boolean) -> Unit,
    onPingPartner: () -> Unit,
    onSendPulse: (PulseType) -> Unit,
    onSelectTrackingMode: (TrackingMode) -> Unit,
    onSelectHistoryFilter: (HistoryOwnerFilter) -> Unit,
    onSelectHistoryWindowHours: (Int) -> Unit,
    onChangeHistoryReplay: (Float?) -> Unit,
    onWipeHistory: () -> Unit,
    onOpenPairing: () -> Unit,
    onOpenMoodDialog: () -> Unit,
    onOpenPlacesDialog: () -> Unit,
) {
    var emotionsExpanded by remember { mutableStateOf(false) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (state.pairingStep != PairingStep.PAIRED) {
            Button(
                onClick = onOpenPairing,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Завершить сопряжение пары")
            }
            return@Column
        }

        val partner = state.partnerState
        var nowTickMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
        LaunchedEffect(partner?.lastSeenUtcMs) {
            while (true) {
                nowTickMs = System.currentTimeMillis()
                delay(15_000L)
            }
        }

        val partnerBitmap by produceState<Bitmap?>(initialValue = null, partner?.avatarPath, partner?.avatarSha256) {
            value = withContext(Dispatchers.IO) {
                partner?.avatarPath?.let { path ->
                    val f = File(path)
                    if (f.exists()) BitmapFactory.decodeFile(f.absolutePath) else null
                }
            }
        }
        val selfBitmap by produceState<Bitmap?>(initialValue = null, state.profile.avatarPath, state.profile.avatarSha256) {
            value = withContext(Dispatchers.IO) {
                state.profile.avatarPath?.let { path ->
                    val f = File(path)
                    if (f.exists()) BitmapFactory.decodeFile(f.absolutePath) else null
                }
            }
        }

        val distanceMeters = remember(state.selfLat, state.selfLng, partner?.lat, partner?.lng) {
            val sLat = state.selfLat
            val sLng = state.selfLng
            val pLat = partner?.lat
            val pLng = partner?.lng
            if (sLat != null && sLng != null && pLat != null && pLng != null) {
                GeoMath.distanceMeters(sLat, sLng, pLat, pLng)
            } else null
        }
        val isTogether = partner?.isPaused == false && distanceMeters != null &&
            distanceMeters <= MapProximityPolicy.TOGETHER_DISTANCE_METERS

        // Compact grab bar & expand toggle
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .clickable(onClick = onToggleHistoryExpanded)
                .padding(vertical = 2.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .width(38.dp)
                    .size(width = 38.dp, height = 4.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.outlineVariant),
            )
        }

        // Hero Row: Dual Overlapping Portraits + Distance + Partner Activity + Battery
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(modifier = Modifier.width(72.dp), contentAlignment = Alignment.CenterStart) {
                AvatarCircle(
                    bitmap = selfBitmap,
                    ringColor = SapphireSelf,
                    fallback = state.profile.displayName,
                    modifier = Modifier.size(42.dp),
                )
                AvatarCircle(
                    bitmap = partnerBitmap,
                    ringColor = MaterialTheme.colorScheme.primary,
                    fallback = partner?.displayName ?: "П",
                    modifier = Modifier
                        .offset(x = 26.dp)
                        .size(46.dp),
                )
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                val pName = partner?.displayName?.ifBlank { "Партнёр" } ?: "Ожидание партнёра…"
                val daysTogether = remember(state.settings.appSettings.relationshipStartEpochDay) {
                    RomanticStatsCalculator.calculateRelationshipDays(state.settings.appSettings.relationshipStartEpochDay)
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = if (isTogether) "Вы и $pName рядом ❤️" else pName,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (daysTogether != null) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primaryContainer,
                        ) {
                            Text(
                                text = "💞 $daysTogether дн.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                maxLines = 1,
                            )
                        }
                    }
                }
                val distLabel = when {
                    partner?.isPaused == true -> "Режим невидимки"
                    distanceMeters == null -> "Нет координат"
                    isTogether -> "♥ Вместе (${DistanceFormatter.formatDistance(distanceMeters)})"
                    else -> "${DistanceFormatter.formatDistance(distanceMeters)} • ${
                        DistanceFormatter.formatRelativeAge(partner?.lastSeenUtcMs ?: 0L, nowTickMs)
                    }"
                }
                val activityLabel = when (partner?.activityState) {
                    ActivityState.WALKING.name -> " · Пешком"
                    ActivityState.MOVING.name -> " · В пути"
                    else -> ""
                }
                val placeSuffix = partner?.takeIf { !it.isPaused && !it.currentPlaceName.isNullOrBlank() }?.let {
                    " · ${it.currentPlaceEmoji.orEmpty().ifBlank { "📍" }} ${it.currentPlaceName}"
                }.orEmpty()
                Text(
                    text = "$distLabel$activityLabel$placeSuffix",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isTogether) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = if (isTogether) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val activeMood = partner?.moodText?.takeIf {
                    it.isNotBlank() && (partner.moodExpiresAtUtcMs == 0L || partner.moodExpiresAtUtcMs > nowTickMs)
                }
                if (activeMood != null) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.72f),
                        modifier = Modifier.padding(top = 3.dp),
                    ) {
                        Text(
                            text = "${partner.moodEmoji.orEmpty().ifBlank { "💭" }} $activeMood",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                    }
                }
            }

            partner?.batteryPct?.let { pct ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Icon(
                        imageVector = if (partner.isCharging) Icons.Outlined.BatteryChargingFull else Icons.Outlined.BatteryStd,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Text(text = "$pct%", style = MaterialTheme.typography.labelMedium)
                }
            }
        }

        // Romantic Pulses + Quick Geo Ping Row (compact horizontal padding so text never wraps)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = { onSendPulse(PulseType.MISS_YOU) },
                modifier = Modifier.weight(1.1f),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
            ) {
                Icon(Icons.Outlined.Favorite, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(5.dp))
                Text("Скучаю", maxLines = 1, softWrap = false, fontSize = 13.sp)
            }
            FilledTonalButton(
                onClick = { onSendPulse(PulseType.WAVE) },
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
            ) {
                Icon(Icons.Outlined.WavingHand, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(5.dp))
                Text("Привет", maxLines = 1, softWrap = false, fontSize = 13.sp)
            }
            OutlinedButton(
                onClick = onPingPartner,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
            ) {
                Icon(Icons.Outlined.Refresh, contentDescription = "Пинг гео", modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(4.dp))
                Text("Пинг", maxLines = 1, softWrap = false, fontSize = 13.sp)
            }
        }

        // Compact utility + romantic action row (Mood, Places, More pulses)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val hasSelfMood = state.settings.appSettings.selfMoodText.isNotBlank() &&
                (state.settings.appSettings.selfMoodExpiresAtUtcMs == 0L ||
                    state.settings.appSettings.selfMoodExpiresAtUtcMs > nowTickMs)
            FilterChip(
                selected = hasSelfMood,
                onClick = onOpenMoodDialog,
                label = {
                    Text(
                        if (hasSelfMood) "${state.settings.appSettings.selfMoodEmoji.ifBlank { "💭" }} Настроение"
                        else "Настроение 💭",
                        maxLines = 1,
                        softWrap = false,
                        fontSize = 11.sp,
                    )
                },
            )
            FilterChip(
                selected = state.sharedPlaces.isNotEmpty(),
                onClick = onOpenPlacesDialog,
                label = {
                    val count = state.sharedPlaces.size
                    Text(
                        if (count > 0) "Места ($count)" else "Места 📌",
                        maxLines = 1,
                        softWrap = false,
                        fontSize = 11.sp,
                    )
                },
            )
            FilterChip(
                selected = emotionsExpanded,
                onClick = { emotionsExpanded = !emotionsExpanded },
                label = { Text("Ещё ✨", maxLines = 1, softWrap = false, fontSize = 11.sp) },
            )
        }

        AnimatedVisibility(
            visible = emotionsExpanded,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedButton(
                    onClick = { onSendPulse(PulseType.HUG); emotionsExpanded = false },
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                ) {
                    Text("Обнять 🫂", maxLines = 1, softWrap = false, fontSize = 11.sp)
                }
                OutlinedButton(
                    onClick = { onSendPulse(PulseType.THINKING_OF_YOU); emotionsExpanded = false },
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                ) {
                    Text("Думаю ✨", maxLines = 1, softWrap = false, fontSize = 11.sp)
                }
                OutlinedButton(
                    onClick = { onSendPulse(PulseType.GOOD_NIGHT); emotionsExpanded = false },
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                ) {
                    Text("Ночи 🌙", maxLines = 1, softWrap = false, fontSize = 11.sp)
                }
            }
        }

        // Mutually Exclusive 3-Mode Toolbox ("Обычный | Лайв | Невидимка")
        val currentMode = state.settings.activeTrackingMode
        val modeOptions = listOf(
            Triple(TrackingMode.BALANCED_BACKGROUND, "Обычный", Icons.Outlined.Schedule),
            Triple(TrackingMode.LIVE, "Лайв", Icons.Outlined.Bolt),
            Triple(TrackingMode.PAUSED, "Невидимка", Icons.Outlined.VisibilityOff),
        )
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            modeOptions.forEachIndexed { idx, (mode, title, icon) ->
                SegmentedButton(
                    selected = currentMode == mode,
                    onClick = { onSelectTrackingMode(mode) },
                    shape = SegmentedButtonDefaults.itemShape(index = idx, count = modeOptions.size),
                    icon = { Icon(icon, contentDescription = null, modifier = Modifier.size(15.dp)) },
                ) {
                    Text(title, maxLines = 1, softWrap = false, fontSize = 12.sp)
                }
            }
        }

        // Compact footer bar to toggle routes or expand History Panel
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilterChip(
                selected = showRoutesOnMap,
                onClick = { onToggleRoutesOnMap(!showRoutesOnMap) },
                label = { Text("Маршруты", maxLines = 1, softWrap = false) },
                leadingIcon = { Icon(Icons.Outlined.Timeline, contentDescription = null, modifier = Modifier.size(17.dp)) },
            )
            TextButton(onClick = { onSendPulse(PulseType.WHERE_ARE_YOU) }) {
                Text("Как ты? 📍", maxLines = 1, softWrap = false, fontSize = 13.sp)
            }
            TextButton(onClick = onToggleHistoryExpanded) {
                Text("История (${state.historyPoints.size})", maxLines = 1, softWrap = false)
                Spacer(modifier = Modifier.width(4.dp))
                Icon(
                    imageVector = if (historyExpanded) Icons.Outlined.ExpandMore else Icons.Outlined.ExpandLess,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        AnimatedVisibility(
            visible = historyExpanded,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 320.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                HistoryPanel(
                    points = state.historyPoints,
                    filter = state.historyFilter,
                    windowHours = state.historyWindowHours,
                    replayProgress = state.historyReplayProgress,
                    onSelectFilter = onSelectHistoryFilter,
                    onSelectWindowHours = onSelectHistoryWindowHours,
                    onChangeReplayProgress = onChangeHistoryReplay,
                    onWipeHistory = onWipeHistory,
                )
            }
        }
    }
}

@Composable
private fun AvatarCircle(
    bitmap: Bitmap?,
    ringColor: Color,
    fallback: String,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .border(2.dp, ringColor, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = fallback,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            val ch = fallback.trim().firstOrNull()?.uppercaseChar()?.toString()
            if (ch != null) {
                Text(
                    text = ch,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = ringColor,
                )
            } else {
                Icon(Icons.Outlined.Person, contentDescription = null, tint = ringColor)
            }
        }
    }
}
