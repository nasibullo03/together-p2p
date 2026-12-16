package dev.together.p2p.ui.screens

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BatteryChargingFull
import androidx.compose.material.icons.outlined.BatteryStd
import androidx.compose.material.icons.outlined.CenterFocusStrong
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.MyLocation
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.PersonPinCircle
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.together.p2p.map.DistanceFormatter
import dev.together.p2p.map.GoogleMapsOption
import dev.together.p2p.map.MapCameraTarget
import dev.together.p2p.map.MapMarkerData
import dev.together.p2p.map.MapProvider
import dev.together.p2p.map.PartnerMapView
import dev.together.p2p.map.TileFallbackAction
import dev.together.p2p.tor.TorStatus
import dev.together.p2p.ui.AppUiState
import dev.together.p2p.ui.PairingStep
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
    onDismissPingBanner: () -> Unit,
    onToggleInvisible: () -> Unit,
    onToggleLive: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenPairing: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var cameraTarget by remember { mutableStateOf(MapCameraTarget.BOTH) }
    var cameraTrigger by remember { mutableIntStateOf(0) }
    var showLayerMenu by remember { mutableStateOf(false) }
    var showSessionDialog by remember { mutableStateOf(false) }

    val selfMarker = remember(state.selfLat, state.selfLng, state.selfAccuracy, state.profile) {
        val lat = state.selfLat
        val lng = state.selfLng
        if (lat != null && lng != null) {
            MapMarkerData(
                lat = lat,
                lng = lng,
                accuracyMeters = state.selfAccuracy,
                label = state.profile.displayName.ifBlank { "Я" },
                avatarPath = state.profile.avatarPath,
                isOnline = true,
                batteryPct = null,
            )
        } else {
            null
        }
    }

    val partnerMarker = remember(state.partnerState, state.peerConnected) {
        val partner = state.partnerState
        val lat = partner?.lat
        val lng = partner?.lng
        if (partner != null && lat != null && lng != null) {
            MapMarkerData(
                lat = lat,
                lng = lng,
                accuracyMeters = partner.accuracyMeters ?: 25f,
                label = partner.displayName.ifBlank { "Партнёр" },
                avatarPath = partner.avatarPath,
                isOnline = state.peerConnected,
                batteryPct = partner.batteryPct,
            )
        } else {
            null
        }
    }

    if (showSessionDialog) {
        SessionKeyDialog(
            state = state,
            onDismiss = { showSessionDialog = false },
        )
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = {
                    TorStatusChip(
                        status = state.torStatus,
                        peerConnected = state.peerConnected,
                        onClick = { showSessionDialog = true },
                    )
                },
                actions = {
                    IconButton(onClick = { showSessionDialog = true }) {
                        Icon(Icons.Outlined.Key, contentDescription = "Ключ сеанса")
                    }
                    Box {
                        IconButton(onClick = { showLayerMenu = true }) {
                            Icon(Icons.Outlined.Layers, contentDescription = "Выбор карты")
                        }
                        DropdownMenu(
                            expanded = showLayerMenu,
                            onDismissRequest = { showLayerMenu = false },
                        ) {
                            Text(
                                text = "Слой карты",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            )
                            MapProvider.entries.forEach { provider ->
                                val selected = state.settings.mapProvider == provider
                                val label = if (provider == MapProvider.GOOGLE_MAPS && !GoogleMapsOption.isAvailableInBuild()) {
                                    "${provider.titleRu} (резерв MapLibre)"
                                } else {
                                    provider.titleRu
                                }
                                DropdownMenuItem(
                                    text = {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Checkbox(
                                                checked = selected,
                                                onCheckedChange = null,
                                            )
                                            Spacer(modifier = Modifier.width(8.dp))
                                            Text(label)
                                        }
                                    },
                                    onClick = {
                                        showLayerMenu = false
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
                                onClick = {
                                    onToggleTilesOverTor(!state.settings.tilesOverTor)
                                },
                            )
                        }
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Outlined.Settings, contentDescription = "Настройки")
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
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
                    modifier = Modifier.fillMaxSize(),
                )

                Column(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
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
                                    OutlinedButton(onClick = onRotateTorExit) {
                                        Text("Сменить узел Tor")
                                    }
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
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = banner,
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = onDismissPingBanner) {
                                    Text("ОК")
                                }
                            }
                        }
                    }
                }

                Column(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SmallFloatingActionButton(
                        onClick = {
                            cameraTarget = MapCameraTarget.SELF
                            cameraTrigger++
                        },
                    ) {
                        Icon(Icons.Outlined.MyLocation, contentDescription = "Моя позиция")
                    }
                    SmallFloatingActionButton(
                        onClick = {
                            cameraTarget = MapCameraTarget.PARTNER
                            cameraTrigger++
                        },
                    ) {
                        Icon(Icons.Outlined.PersonPinCircle, contentDescription = "Партнёр")
                    }
                    SmallFloatingActionButton(
                        onClick = {
                            cameraTarget = MapCameraTarget.BOTH
                            cameraTrigger++
                        },
                    ) {
                        Icon(Icons.Outlined.CenterFocusStrong, contentDescription = "Найти обоих")
                    }
                }
            }

            PartnerBottomPanel(
                state = state,
                onPingPartner = onPingPartner,
                onToggleInvisible = onToggleInvisible,
                onToggleLive = onToggleLive,
                onOpenPairing = onOpenPairing,
            )
        }
    }
}

@Composable
private fun TorStatusChip(
    status: TorStatus,
    peerConnected: Boolean,
    onClick: () -> Unit,
) {
    val (label, dotColor) = when {
        peerConnected -> "P2P Tor активен" to Color(0xFF16A34A)
        status == TorStatus.CONNECTED_DIRECT -> "Tor (прямой)" to Color(0xFF2563EB)
        status == TorStatus.CONNECTED_SNOWFLAKE -> "Tor (Snowflake)" to Color(0xFF2563EB)
        status == TorStatus.CONNECTED_OBFS4 -> "Tor (obfs4)" to Color(0xFF2563EB)
        status == TorStatus.BOOTSTRAPPING -> "Tor запуск…" to Color(0xFFD97706)
        status == TorStatus.SLEEPING -> "Режим экономии" to Color(0xFF6B7280)
        status == TorStatus.ERROR -> "Ошибка Tor" to Color(0xFFDC2626)
        else -> "Tor остановлен" to Color(0xFF6B7280)
    }

    AssistChip(
        onClick = onClick,
        label = { Text(label, maxLines = 1) },
        leadingIcon = {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
        },
    )
}

@Composable
private fun PartnerBottomPanel(
    state: AppUiState,
    onPingPartner: () -> Unit,
    onToggleInvisible: () -> Unit,
    onToggleLive: () -> Unit,
    onOpenPairing: () -> Unit,
) {
    Surface(
        tonalElevation = 4.dp,
        shadowElevation = 6.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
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
            val avatarBitmap = remember(partner?.avatarPath, partner?.avatarSha256) {
                partner?.avatarPath?.let { path ->
                    val f = File(path)
                    if (f.exists()) BitmapFactory.decodeFile(f.absolutePath) else null
                }
            }

            val distanceText = remember(state.selfLat, state.selfLng, partner?.lat, partner?.lng) {
                val sLat = state.selfLat
                val sLng = state.selfLng
                val pLat = partner?.lat
                val pLng = partner?.lng
                if (sLat != null && sLng != null && pLat != null && pLng != null) {
                    DistanceFormatter.formatDistance(
                        DistanceFormatter.haversineMeters(sLat, sLng, pLat, pLng)
                    )
                } else {
                    "—"
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center,
                ) {
                    if (avatarBitmap != null) {
                        Image(
                            bitmap = avatarBitmap.asImageBitmap(),
                            contentDescription = "Аватар партнёра",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Icon(Icons.Outlined.Person, contentDescription = null)
                    }
                }

                Spacer(modifier = Modifier.width(12.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = partner?.displayName?.ifBlank { "Партнёр" } ?: "Ожидание партнёра…",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    val subtitle = buildString {
                        append("Расстояние: ")
                        append(distanceText)
                        if (partner != null) {
                            append(" • ")
                            append(DistanceFormatter.formatRelativeAge(partner.lastSeenUtcMs, nowTickMs))
                            if (partner.isPaused) append(" • Невидимка")
                        }
                    }
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                partner?.batteryPct?.let { pct ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = if (partner.isCharging) Icons.Outlined.BatteryChargingFull else Icons.Outlined.BatteryStd,
                            contentDescription = "Заряд партнёра",
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = "$pct%",
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    onClick = onPingPartner,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Text(" Пинг гео")
                }

                FilterChip(
                    selected = state.settings.appSettings.isInvisiblePaused,
                    onClick = onToggleInvisible,
                    label = { Text("Невидимка") },
                )

                FilterChip(
                    selected = state.settings.appSettings.liveModeEnabled,
                    onClick = onToggleLive,
                    label = { Text("Лайв") },
                )
            }
        }
    }
}

@Composable
private fun SessionKeyDialog(
    state: AppUiState,
    onDismiss: () -> Unit,
) {
    val createdText = remember(state.sessionCreatedAtMs) {
        val ts = state.sessionCreatedAtMs
        if (ts != null) {
            SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(ts))
        } else {
            "ожидает подключения"
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Сеансовый ключ безопасности") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Каждое соединение использует одноразовый эфемерный ключ прямой секретности (X25519 + ChaCha20-Poly1305) и взаимную авторизацию Tor v3 Client Auth.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    text = "Отпечаток сеанса:",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = state.sessionFingerprint ?: "Создаётся после запуска сессии",
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = FontFamily.Monospace,
                )
                Text(
                    text = "Создан: $createdText",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    text = "SOCKS5 Tor порт: ${state.torSocksPort ?: "—"}",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                )
                state.lastDialStatus?.let { dial ->
                    Text(
                        text = "Канал P2P: $dial",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                state.lastTorDiagnostic?.let { diag ->
                    Text(
                        text = "Tor: $diag",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Закрыть")
            }
        },
    )
}
