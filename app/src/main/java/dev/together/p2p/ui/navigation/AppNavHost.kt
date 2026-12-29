package dev.together.p2p.ui.navigation

import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.together.p2p.ui.components.UpdateDownloadProgress
import dev.together.p2p.BuildConfig
import dev.together.p2p.ui.AppDestination
import dev.together.p2p.ui.AppStrings
import dev.together.p2p.ui.AppUiState
import dev.together.p2p.ui.MainViewModel
import dev.together.p2p.ui.PairingStep
import dev.together.p2p.ui.screens.DiagnosticScreen
import dev.together.p2p.ui.screens.DisclosureScreen
import dev.together.p2p.ui.screens.MainMapScreen
import dev.together.p2p.ui.screens.PairingScreen
import dev.together.p2p.ui.screens.PermissionsScreen
import dev.together.p2p.ui.screens.ProfileScreen
import dev.together.p2p.ui.screens.SettingsScreen
import dev.together.p2p.ui.screens.WelcomeScreen
import dev.together.p2p.updater.UpdateState

@Composable
fun AppNavHost(
    viewModel: MainViewModel,
    state: AppUiState,
) {
    val context = LocalContext.current
    val coordinator = viewModel.coordinator
    val diagSnapshot by viewModel.diagnosticSnapshot.collectAsStateWithLifecycle()

    BackHandler(enabled = state.destination != AppDestination.WELCOME && state.destination != AppDestination.MAIN_MAP) {
        val backTarget = when (state.destination) {
            AppDestination.DISCLOSURE -> if (state.pairingStep == PairingStep.PAIRED) AppDestination.PERMISSIONS else AppDestination.WELCOME
            AppDestination.PERMISSIONS -> if (state.pairingStep == PairingStep.PAIRED) AppDestination.SETTINGS else AppDestination.DISCLOSURE
            AppDestination.PROFILE -> when {
                state.pairingStep == PairingStep.PAIRED -> AppDestination.SETTINGS
                state.settings.appSettings.disclosureAccepted -> AppDestination.PERMISSIONS
                else -> AppDestination.DISCLOSURE
            }
            AppDestination.PAIRING -> if (state.pairingStep == PairingStep.PAIRED) AppDestination.SETTINGS else AppDestination.PROFILE
            AppDestination.SETTINGS -> AppDestination.MAIN_MAP
            AppDestination.DIAGNOSTIC -> AppDestination.SETTINGS
            else -> null
        }
        if (backTarget != null) {
            coordinator.navigate(backTarget)
        }
    }

    if (state.pendingGoogleMapsConsent) {
        AlertDialog(
            onDismissRequest = { coordinator.dismissGoogleMapsConsent() },
            title = { Text("Переключиться на Google Maps?") },
            text = { Text(AppStrings.GOOGLE_MAPS_WARNING) },
            confirmButton = {
                TextButton(onClick = { coordinator.confirmGoogleMapsConsent() }) {
                    Text("Переключиться")
                }
            },
            dismissButton = {
                TextButton(onClick = { coordinator.dismissGoogleMapsConsent() }) {
                    Text("Остаться на OpenFreeMap")
                }
            },
        )
    }

    if (state.pendingOverwriteUri != null) {
        AlertDialog(
            onDismissRequest = { coordinator.dismissOverwritePairing() },
            title = { Text("Заменить текущую пару?") },
            text = { Text("У вас уже настроен партнёр. Сбросить текущую связь и перейти к настройке новой пары по этой ссылке?") },
            confirmButton = {
                TextButton(onClick = { viewModel.confirmOverwritePairingAndStop() }) {
                    Text("Заменить пару")
                }
            },
            dismissButton = {
                TextButton(onClick = { coordinator.dismissOverwritePairing() }) {
                    Text("Отмена")
                }
            },
        )
    }

    if (BuildConfig.ENABLE_SELF_UPDATE) {
        var downloadDialogMinimized by remember(state.updateState is UpdateState.Downloading) {
            mutableStateOf(false)
        }
        when (val up = state.updateState) {
            is UpdateState.Available -> if (state.destination != AppDestination.SETTINGS) {
                AlertDialog(
                    onDismissRequest = { viewModel.dismissUpdatePrompt() },
                    title = { Text("Доступно обновление ${up.release.tagName}") },
                    text = {
                        Text(
                            up.release.notes.take(400).ifBlank {
                                "Вышел новый релиз Together P2P на GitHub. Подпись и хэш APK будут проверены перед установкой."
                            }
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = { viewModel.downloadUpdate(up.release) }) {
                            Text("Обновить")
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { viewModel.dismissUpdatePrompt() }) {
                            Text("Позже")
                        }
                    },
                )
            }
            is UpdateState.Downloading -> if (state.destination != AppDestination.SETTINGS && !downloadDialogMinimized) {
                AlertDialog(
                    onDismissRequest = { downloadDialogMinimized = true },
                    title = { Text("Обновление ${up.release.tagName}") },
                    text = { UpdateDownloadProgress(state = up) },
                    confirmButton = {
                        TextButton(onClick = { downloadDialogMinimized = true }) {
                            Text("Свернуть")
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { viewModel.cancelUpdateDownload() }) {
                            Text("Отмена")
                        }
                    },
                )
            }
            is UpdateState.ReadyToInstall -> if (state.destination != AppDestination.SETTINGS) {
                AlertDialog(
                    onDismissRequest = { viewModel.dismissUpdatePrompt() },
                    title = { Text("Обновление ${up.release.tagName} готово") },
                    text = {
                        val verifyMsg = "Цифровая подпись и SHA-256 проверены. Установить обновление сейчас?"
                        Text(verifyMsg)
                    },
                    confirmButton = {
                        TextButton(onClick = { viewModel.installReadyUpdate(context) }) {
                            Text("Установить")
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { viewModel.dismissUpdatePrompt() }) {
                            Text("Позже")
                        }
                    },
                )
            }
            is UpdateState.NeedsInstallPermission -> if (state.destination != AppDestination.SETTINGS) {
                AlertDialog(
                    onDismissRequest = { viewModel.dismissUpdatePrompt() },
                    title = { Text("Разрешение на установку") },
                    text = { Text("Чтобы Together P2P мог устанавливать обновления с GitHub, разрешите установку из этого источника в настройках Android.") },
                    confirmButton = {
                        TextButton(onClick = { viewModel.openInstallPermissionSettings(context) }) {
                            Text("Открыть настройки")
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { viewModel.dismissUpdatePrompt() }) {
                            Text("Позже")
                        }
                    },
                )
            }
            else -> Unit
        }
    }

    Crossfade(targetState = state.destination, label = "AppNav") { dest ->
        when (dest) {
            AppDestination.WELCOME -> WelcomeScreen(
                onStartClick = { coordinator.navigate(AppDestination.DISCLOSURE) },
            )

            AppDestination.DISCLOSURE -> DisclosureScreen(
                onAccept = { coordinator.acceptProminentDisclosure() },
                onLater = { coordinator.navigate(AppDestination.PROFILE) },
            )

            AppDestination.PERMISSIONS -> PermissionsScreen(
                permissions = state.permissions,
                onRequestLocationPermission = { launch ->
                    coordinator.requestLocationPermissionIfAllowed(launch)
                },
                onRequireDisclosure = { coordinator.navigate(AppDestination.DISCLOSURE) },
                onRefreshPermissions = { viewModel.refreshPermissions() },
                onOpenOemAutostart = {
                    viewModel.updateSettingsAndApply { it.copy(autostartEnabled = true) }
                    viewModel.openOemBatteryAndAutostart(context)
                },
                oemAutostartReviewed = state.settings.appSettings.oemAutostartReviewed,
                onContinue = {
                    if (state.pairingStep == PairingStep.PAIRED) {
                        coordinator.navigate(AppDestination.MAIN_MAP)
                        viewModel.startPeerAndTrackingIfReady()
                    } else {
                        coordinator.navigate(AppDestination.PROFILE)
                    }
                },
            )

            AppDestination.PROFILE -> ProfileScreen(
                profile = state.profile,
                stableIdentityBadge = state.stableIdentityBadge,
                canNavigateBack = state.pairingStep == PairingStep.PAIRED,
                onBack = { coordinator.navigate(AppDestination.SETTINGS) },
                onPickAvatar = { uri -> viewModel.handleAvatarPicked(uri) },
                onRemoveAvatar = { viewModel.removeSelfAvatar() },
                onClearStatusBanner = { viewModel.clearProfileStatusBanner() },
                statusMessage = state.profileStatusMessage,
                statusIsError = state.profileStatusIsError,
                isProcessingAvatar = state.avatarProcessing,
                onSaveAndContinue = { name ->
                    viewModel.saveDisplayNameAndSync(name)
                    val target = if (state.pairingStep == PairingStep.PAIRED) {
                        AppDestination.SETTINGS
                    } else {
                        AppDestination.PAIRING
                    }
                    coordinator.navigate(target)
                },
            )

            AppDestination.PAIRING -> PairingScreen(
                state = state,
                canNavigateBack = state.pairingStep == PairingStep.PAIRED,
                onBack = { coordinator.navigate(AppDestination.SETTINGS) },
                onMarkSelfCodeShared = { coordinator.markSelfCodeShared() },
                onImportPartnerCode = { raw -> coordinator.importPartnerCode(raw) },
                onFinalizeMutualExchange = { coordinator.finalizeMutualExchange() },
                onConfirmSasMatch = { viewModel.confirmSasMatchAndStart() },
                onResetPairing = { viewModel.resetPairingAndRestartTor() },
                onScheduleClipboardClear = { uri -> viewModel.schedulePairingClipboardClear(uri) },
            )

            AppDestination.MAIN_MAP -> MainMapScreen(
                state = state,
                onSelectMapProvider = { provider -> coordinator.onRequestMapProvider(provider) },
                onToggleTilesOverTor = { enabled ->
                    viewModel.updateSettingsAndApply { it.copy(tilesOverTor = enabled) }
                },
                onRotateTorExit = { viewModel.rotateTorExitForMaps() },
                onDismissTorBlockedBanner = { coordinator.updateTorTileBlockedBanner(null) },
                onTileBlockedOverTor = { banner -> coordinator.updateTorTileBlockedBanner(banner) },
                onPingPartner = { viewModel.pingPartner() },
                onSendPulse = { kind -> viewModel.sendPulse(kind) },
                onProbePresence = { viewModel.probePartnerPresenceNow() },
                onDismissPingBanner = { coordinator.clearPingBanner() },
                onDismissLoveBanner = { viewModel.dismissLoveBanner() },
                onSelectTrackingMode = { mode, pauseDurMs -> viewModel.setTrackingMode(mode, pauseDurMs) },
                onSelectHistoryFilter = { f -> viewModel.setHistoryFilter(f) },
                onSelectHistoryWindowHours = { hrs -> viewModel.setHistoryWindowHours(hrs) },
                onChangeHistoryReplay = { prog -> viewModel.setHistoryReplayProgress(prog) },
                onToggleHistoryReplayPlay = { viewModel.toggleHistoryReplayPlayback() },
                onCycleHistoryReplaySpeed = { viewModel.cycleHistoryReplaySpeed() },
                onWipeHistory = { viewModel.wipeHistoryNow() },
                onOpenSettings = { coordinator.navigate(AppDestination.SETTINGS) },
                onOpenHistoryRetentionSettings = { coordinator.openSettingsHistoryRetention() },
                onUpdateHistoryRetentionHours = { hrs ->
                    viewModel.updateSettingsAndApply { it.copy(historyRetentionHours = hrs) }
                },
                onOpenPairing = { coordinator.navigate(AppDestination.PAIRING) },
                onEnableHistoryRecording = {
                    viewModel.updateSettingsAndApply { it.copy(movementHistoryEnabled = true) }
                },
                onUpdateSelfMoodNote = { emoji, text, ttlHours -> viewModel.updateSelfMoodNote(emoji, text, ttlHours) },
                onClearSelfMoodNote = { viewModel.clearSelfMoodNote() },
                onSaveSharedPlace = { name, emoji, lat, lng, radius ->
                    viewModel.saveSharedPlace(name, emoji, lat, lng, radius)
                },
                onUpdateSharedPlace = { placeId, name, emoji, radius ->
                    viewModel.updateSharedPlace(placeId, name, emoji, radius)
                },
                onDeleteSharedPlace = { placeId -> viewModel.deleteSharedPlace(placeId) },
            )

            AppDestination.SETTINGS -> SettingsScreen(
                state = state,
                onBack = { coordinator.navigate(AppDestination.MAIN_MAP) },
                onSelectMapProvider = { provider -> coordinator.onRequestMapProvider(provider) },
                onUpdateSettings = { transform -> viewModel.updateSettingsAndApply(transform) },
                onNavigate = { target -> coordinator.navigate(target) },
                onCheckUpdates = { viewModel.checkForUpdatesNow() },
                onDownloadUpdate = { rel -> viewModel.downloadUpdate(rel) },
                onCancelDownload = { viewModel.cancelUpdateDownload() },
                onInstallReadyUpdate = { viewModel.installReadyUpdate(context) },
                onOpenInstallSettings = { viewModel.openInstallPermissionSettings(context) },
                onWipeHistory = { viewModel.wipeHistoryNow() },
                onWipeAllData = { viewModel.wipeAllData() },
                onRotateTorExit = { viewModel.rotateTorExitForMaps() },
                onPrefetchOfflineMap = { viewModel.prefetchOfflineCityMap(radiusKm = 3.0) },
                onCancelOfflinePrefetch = { viewModel.cancelOfflinePrefetch() },
                onPrepareDiagnosticPreview = { cb -> viewModel.prepareDiagnosticExportPreview(cb) },
                onShareDiagnosticLogs = { cb -> viewModel.exportDiagnosticReport(context, cb) },
                onSaveDiagnosticLogs = { uri, cb -> viewModel.saveDiagnosticZipToUri(uri, cb) },
                onConsumeHistoryRetentionFocus = { coordinator.consumeOpenHistoryRetentionPicker() },
            )

            AppDestination.DIAGNOSTIC -> DiagnosticScreen(
                snapshot = diagSnapshot,
                onBack = { coordinator.navigate(AppDestination.SETTINGS) },
                onToggleLogging = { enabled -> viewModel.setDiagnosticModeEnabled(enabled) },
                onPrepareExportPreview = { cb -> viewModel.prepareDiagnosticExportPreview(cb) },
                onConfirmExportZip = { cb -> viewModel.exportDiagnosticReport(context, cb) },
                onSaveZipToUri = { uri, cb -> viewModel.saveDiagnosticZipToUri(uri, cb) },
                onClearLogs = { viewModel.clearDiagnosticLogs() },
            )
        }
    }
}
