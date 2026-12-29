package dev.together.p2p.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.NetworkCheck
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.content.Intent
import android.os.Build
import android.provider.Settings
import dev.together.p2p.map.GoogleMapsOption
import dev.together.p2p.map.MapProvider
import dev.together.p2p.protocol.PulseType
import dev.together.p2p.tor.TorStatus
import dev.together.p2p.ui.AppUiState
import dev.together.p2p.ui.PairingStep
import dev.together.p2p.ui.theme.AmberConnecting
import dev.together.p2p.ui.theme.EmeraldOnline
import dev.together.p2p.ui.theme.SapphireSelf
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun MapTopHeaderAndBanners(
    state: AppUiState,
    onSelectMapProvider: (MapProvider) -> Unit,
    onToggleTilesOverTor: (Boolean) -> Unit,
    onRotateTorExit: () -> Unit,
    onDismissTorBlockedBanner: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenTorDialog: () -> Unit,
    onDismissPingBanner: () -> Unit,
    onDismissLoveBanner: () -> Unit,
    onSendPulse: (PulseType) -> Unit,
    modifier: Modifier = Modifier,
) {
    var layerMenuExpanded by remember { mutableStateOf(false) }
    var notifBannerDismissed by remember { mutableStateOf(false) }
    val context = LocalContext.current

    // Auto-dismiss transient incoming love toast after 6 seconds so map stays clear
    LaunchedEffect(state.incomingLoveBanner) {
        if (state.incomingLoveBanner != null) {
            delay(6_000L)
            onDismissLoveBanner()
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier.weight(1f),
                contentAlignment = Alignment.CenterStart,
            ) {
                TorStatusPill(
                    status = state.torStatus,
                    pairingStep = state.pairingStep,
                    peerConnected = state.peerConnected,
                    presenceRttMs = if (state.presenceOnline) state.presenceRttMs else null,
                    isPaused = state.settings.appSettings.isInvisiblePaused,
                    onClick = onOpenTorDialog,
                )
            }
            // Only 2 right-side controls so Settings stays pinned flush right without clipping.
            // Key/fingerprint & presence check live inside the dialog opened by tapping TorStatusPill.
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                shadowElevation = 4.dp,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 2.dp),
                ) {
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

        // Transient incoming love toast (highest personal priority)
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
                        IconButton(onClick = onDismissLoveBanner, modifier = Modifier.size(48.dp)) {
                            Icon(
                                Icons.Outlined.Close,
                                contentDescription = "Закрыть",
                                tint = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }
        }

        // Priority queue: render at most ONE system banner at a time so map stays unobstructed.
        when {
            state.torTileBlockedBanner != null -> {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "Сервер тайлов ограничил выходной узел Tor (403/429).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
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
            state.settings.tilesOverTor && (state.torSocksPort == null || state.torSocksPort <= 0) -> {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.96f),
                    shadowElevation = 3.dp,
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
                            text = "Карта ждёт Tor-канала",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { onToggleTilesOverTor(false) }) {
                            Text("Прямые", maxLines = 1)
                        }
                    }
                }
            }
            state.pingStatusBanner != null -> {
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
                            text = state.pingStatusBanner,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = onDismissPingBanner) { Text("ОК") }
                    }
                }
            }
            state.pairingStep == PairingStep.PAIRED &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !state.permissions.notifications &&
                !notifBannerDismissed -> {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.96f),
                    shadowElevation = 3.dp,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = "Уведомления отключены — знаки приходят бесшумно",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = {
                                runCatching {
                                    val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                                        putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    }
                                    context.startActivity(intent)
                                }
                            },
                        ) {
                            Text("Включить", maxLines = 1)
                        }
                        IconButton(onClick = { notifBannerDismissed = true }, modifier = Modifier.size(48.dp)) {
                            Icon(Icons.Outlined.Close, contentDescription = "Скрыть", modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TorStatusPill(
    status: TorStatus,
    pairingStep: PairingStep,
    peerConnected: Boolean,
    presenceRttMs: Long?,
    isPaused: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val mutedColor = MaterialTheme.colorScheme.onSurfaceVariant
    val errorColor = MaterialTheme.colorScheme.error
    val (label, dotColor) = when {
        pairingStep != PairingStep.PAIRED -> "Нет пары" to mutedColor
        isPaused -> "Невидимка" to mutedColor
        peerConnected && presenceRttMs != null -> "Защищено · ${presenceRttMs} мс" to EmeraldOnline
        peerConnected -> "Защищено" to EmeraldOnline
        status == TorStatus.CONNECTED_DIRECT ||
            status == TorStatus.CONNECTED_SNOWFLAKE ||
            status == TorStatus.CONNECTED_OBFS4 -> "Ждём пару" to SapphireSelf
        status == TorStatus.BOOTSTRAPPING -> "Соединяемся…" to AmberConnecting
        status == TorStatus.SLEEPING -> "Пауза" to mutedColor
        status == TorStatus.ERROR -> "Переподключение…" to errorColor
        else -> "Соединяемся…" to mutedColor
    }

    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
        shadowElevation = 4.dp,
        modifier = modifier.semantics {
            contentDescription = "Состояние защищённого канала Tor: $label"
        },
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

@Composable
fun TorStatusDialog(
    state: AppUiState,
    onProbePresence: () -> Unit,
    onRotateTorExit: () -> Unit,
    onDismiss: () -> Unit,
) {
    val torReady = state.torStatus == TorStatus.CONNECTED_DIRECT ||
        state.torStatus == TorStatus.CONNECTED_SNOWFLAKE ||
        state.torStatus == TorStatus.CONNECTED_OBFS4
    val peerReady = state.peerConnected
    val noiseReady = state.peerConnected && !state.sessionFingerprint.isNullOrBlank()
    val createdStr = remember(state.sessionCreatedAtMs) {
        state.sessionCreatedAtMs?.let {
            SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(it))
        } ?: "—"
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Шифрованный канал Tor") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                // FEAT-07: clear 3-step connection pipeline indicator
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        ConnectionStepRow(label = "1. Сеть Tor", done = torReady, active = state.torStatus == TorStatus.BOOTSTRAPPING)
                        ConnectionStepRow(label = "2. Связь с партнёром", done = peerReady, active = torReady && !peerReady)
                        ConnectionStepRow(label = "3. Шифрование Noise", done = noiseReady, active = false)
                    }
                }
                Text(
                    text = "Отпечаток ключа: ${state.sessionFingerprint ?: "не создан"}",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                )
                Text("Сеанс с: $createdStr", style = MaterialTheme.typography.bodySmall)
                Text("Статус: ${state.lastDialStatus ?: "—"}", style = MaterialTheme.typography.bodySmall)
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
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = onProbePresence,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Outlined.NetworkCheck, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Проверить", maxLines = 1, fontSize = 12.sp)
                    }
                    OutlinedButton(
                        onClick = onRotateTorExit,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Новый узел", maxLines = 1, fontSize = 12.sp)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Закрыть") }
        },
    )
}

@Composable
private fun ConnectionStepRow(label: String, done: Boolean, active: Boolean) {
    val color = when {
        done -> EmeraldOnline
        active -> AmberConnecting
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = if (done) Icons.Outlined.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
            contentDescription = null,
            tint = color,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = if (active) "$label…" else label,
            style = MaterialTheme.typography.bodySmall,
            color = color,
            fontWeight = if (done || active) FontWeight.SemiBold else FontWeight.Normal,
        )
    }
}
