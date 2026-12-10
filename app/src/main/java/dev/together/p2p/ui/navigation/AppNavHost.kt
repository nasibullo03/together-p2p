package dev.together.p2p.ui.navigation

import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import dev.together.p2p.ui.AppDestination
import dev.together.p2p.ui.AppStrings
import dev.together.p2p.ui.AppUiState
import dev.together.p2p.ui.MainViewModel
import dev.together.p2p.ui.PairingStep
import dev.together.p2p.ui.screens.DisclosureScreen
import dev.together.p2p.ui.screens.MainMapScreen
import dev.together.p2p.ui.screens.PairingScreen
import dev.together.p2p.ui.screens.PermissionsScreen
import dev.together.p2p.ui.screens.ProfileScreen
import dev.together.p2p.ui.screens.SettingsScreen
import dev.together.p2p.ui.screens.WelcomeScreen

@Composable
fun AppNavHost(
    viewModel: MainViewModel,
    state: AppUiState,
) {
    val context = LocalContext.current
    val coordinator = viewModel.coordinator

    BackHandler(enabled = state.destination != AppDestination.WELCOME && state.destination != AppDestination.MAIN_MAP) {
        val backTarget = when (state.destination) {
            AppDestination.DISCLOSURE -> AppDestination.WELCOME
            AppDestination.PERMISSIONS -> if (state.pairingStep == PairingStep.PAIRED) AppDestination.SETTINGS else AppDestination.DISCLOSURE
            AppDestination.PROFILE -> if (state.pairingStep == PairingStep.PAIRED) AppDestination.SETTINGS else AppDestination.PERMISSIONS
            AppDestination.PAIRING -> if (state.pairingStep == PairingStep.PAIRED) AppDestination.SETTINGS else AppDestination.PROFILE
            AppDestination.SETTINGS -> AppDestination.MAIN_MAP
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
                TextButton(onClick = { coordinator.confirmOverwritePairing() }) {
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
                selfPairUri = state.selfPairUri,
                canNavigateBack = state.pairingStep == PairingStep.PAIRED,
                onBack = { coordinator.navigate(AppDestination.SETTINGS) },
                onPickAvatar = { uri -> viewModel.handleAvatarPicked(uri) },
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
                onConfirmSasMatch = {
                    coordinator.confirmSasMatch()
                    viewModel.startPeerAndTrackingIfReady()
                },
                onResetPairing = { viewModel.resetPairingAndRestartTor() },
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
                onDismissPingBanner = { coordinator.clearPingBanner() },
                onToggleInvisible = { viewModel.toggleInvisiblePause() },
                onToggleLive = { viewModel.toggleLiveMode() },
                onOpenSettings = { coordinator.navigate(AppDestination.SETTINGS) },
                onOpenPairing = { coordinator.navigate(AppDestination.PAIRING) },
            )

            AppDestination.SETTINGS -> SettingsScreen(
                state = state,
                onBack = { coordinator.navigate(AppDestination.MAIN_MAP) },
                onSelectMapProvider = { provider -> coordinator.onRequestMapProvider(provider) },
                onUpdateSettings = { transform -> viewModel.updateSettingsAndApply(transform) },
                onNavigate = { target -> coordinator.navigate(target) },
                onWipeAllData = { viewModel.wipeAllData() },
            )
        }
    }
}
