package dev.together.p2p.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.together.p2p.BuildConfig
import dev.together.p2p.TogetherApp
import dev.together.p2p.location.LocationForegroundService
import dev.together.p2p.location.SystemLocationTracker
import dev.together.p2p.permissions.OemAutostartNavigator
import dev.together.p2p.permissions.PermissionStateChecker
import dev.together.p2p.protocol.PeerMessage
import dev.together.p2p.storage.AppSettings
import dev.together.p2p.storage.AvatarProcessor
import dev.together.p2p.updater.GitHubReleaseInfo
import dev.together.p2p.updater.UpdateState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val container = TogetherApp.from(application).container
    private val prefsStore = container.prefsStore
    private val torManager = container.torManager
    private val channelManager = container.peerChannelManager
    private val updater = container.updater

    private val locationTracker = SystemLocationTracker(application) { loc ->
        coordinator.updateSelfLocation(loc.latitude, loc.longitude, if (loc.hasAccuracy()) loc.accuracy else 20f)
    }

    val coordinator = AppStateCoordinator(prefsStore) { container.outboxRepository() }
    val state: StateFlow<AppUiState> = coordinator.state

    init {
        coordinator.ensureIdentityKeys()
        refreshPermissions()

        viewModelScope.launch {
            container.observePartnerState().collect { partner ->
                coordinator.updatePartnerState(partner)
            }
        }

        viewModelScope.launch {
            val coreFlow = combine(
                torManager.status,
                torManager.socksPort,
                channelManager.peerConnected,
                channelManager.sessionFingerprint,
                channelManager.sessionCreatedAtMs,
            ) { st, sp, conn, fp, ts ->
                ChannelTelemetryTuple(st, sp, conn, fp, ts)
            }
            combine(
                coreFlow,
                channelManager.lastDialStatus,
                torManager.lastTorDiagnostic,
            ) { core, dialStatus, torDiag ->
                coordinator.updateChannelTelemetry(
                    torStatus = core.status,
                    socksPort = core.socksPort,
                    peerConnected = core.peerConnected,
                    fingerprint = core.fingerprint,
                    createdAtMs = core.createdAtMs,
                    lastDialStatus = dialStatus,
                    lastTorDiagnostic = torDiag,
                )
            }.collect {}
        }

        viewModelScope.launch(Dispatchers.IO) {
            channelManager.peerConnected.collect { connected ->
                if (connected) {
                    syncCurrentProfileToPartner()
                }
            }
        }

        if (prefsStore.loadPairConfig()?.sasVerified == true) {
            startPeerAndTrackingIfReady()
        }

        if (BuildConfig.ENABLE_SELF_UPDATE) {
            viewModelScope.launch {
                updater.state.collect { st ->
                    coordinator.updateUpdaterState(st)
                }
            }
            if (prefsStore.loadSettings().autoCheckUpdates) {
                viewModelScope.launch {
                    updater.checkForUpdates(silentIfUpToDate = true)
                }
            }
        }
    }

    fun checkForUpdatesNow() {
        viewModelScope.launch {
            updater.checkForUpdates(silentIfUpToDate = false)
        }
    }

    fun downloadUpdate(release: GitHubReleaseInfo) {
        viewModelScope.launch {
            updater.downloadAndVerify(release)
        }
    }

    fun installReadyUpdate(context: Context) {
        val current = updater.state.value
        if (current is UpdateState.ReadyToInstall) {
            updater.installApk(context, current.apkFile)
        } else if (current is UpdateState.NeedsInstallPermission) {
            updater.openInstallPermissionSettings(context)
        }
    }

    fun openInstallPermissionSettings(context: Context) {
        updater.openInstallPermissionSettings(context)
    }

    fun dismissUpdatePrompt() {
        updater.dismissPrompt()
    }

    fun refreshPermissions() {
        updater.refreshInstallPermissionIfReady()
        val status = PermissionStateChecker.check(getApplication())
        coordinator.updatePermissions(status)
        if (status.fineLocation || status.coarseLocation) {
            locationTracker.getBestLastKnownLocation()?.let { loc ->
                coordinator.updateSelfLocation(loc.latitude, loc.longitude, if (loc.hasAccuracy()) loc.accuracy else 20f)
            }
        }
    }

    fun onActivityStarted() {
        refreshPermissions()
        val st = coordinator.state.value
        if (!st.settings.appSettings.isInvisiblePaused &&
            (st.permissions.fineLocation || st.permissions.coarseLocation)
        ) {
            locationTracker.start(15_000L, 10f)
        }
    }

    fun onActivityStopped() {
        locationTracker.stop()
    }

    fun startPeerAndTrackingIfReady() {
        val ctx = getApplication<Application>()
        val status = PermissionStateChecker.check(ctx)
        coordinator.updatePermissions(status)
        if (!coordinator.state.value.settings.appSettings.isInvisiblePaused &&
            (status.fineLocation || status.coarseLocation)
        ) {
            runCatching {
                ContextCompat.startForegroundService(ctx, LocationForegroundService.startIntent(ctx))
            }
            locationTracker.start(15_000L, 10f)
        }
        channelManager.startIfPaired()
    }

    fun handleAvatarPicked(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val ctx = getApplication<Application>()
            val raw = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@launch
            val processed = AvatarProcessor.processToWebpCleanExif(raw)
            val dest = File(ctx.filesDir, "self_avatar.webp")
            dest.writeBytes(processed.bytes)
            coordinator.saveProfile(
                name = coordinator.state.value.profile.displayName,
                avatarSha256 = processed.sha256Hex,
                avatarPath = dest.absolutePath,
            )
            sendProfileToPartner(processed.bytes, processed.sha256Hex)
        }
    }

    fun saveDisplayNameAndSync(name: String) {
        coordinator.saveProfile(name, null, null)
        viewModelScope.launch(Dispatchers.IO) {
            syncCurrentProfileToPartner()
        }
    }

    private suspend fun syncCurrentProfileToPartner() {
        val profile = coordinator.state.value.profile
        val avatarBytes = profile.avatarPath
            ?.let { path -> runCatching { File(path).takeIf { it.exists() }?.readBytes() }.getOrNull() }
            ?: ByteArray(0)
        sendProfileToPartner(avatarBytes, profile.avatarSha256)
    }

    private suspend fun sendProfileToPartner(avatarBytes: ByteArray, sha256: String?) {
        val name = coordinator.state.value.profile.displayName
        val chunkSize = 16_384
        if (avatarBytes.isEmpty()) {
            channelManager.sendOrQueue(
                PeerMessage.ProfilePacket(
                    seqId = prefsStore.nextSeqId(),
                    displayName = name,
                    avatarSha256 = sha256,
                    chunkIndex = 0,
                    totalChunks = 1,
                    avatarChunk = ByteArray(0),
                )
            )
            return
        }
        val total = (avatarBytes.size + chunkSize - 1) / chunkSize
        for (i in 0 until total) {
            val start = i * chunkSize
            val end = minOf(start + chunkSize, avatarBytes.size)
            channelManager.sendOrQueue(
                PeerMessage.ProfilePacket(
                    seqId = prefsStore.nextSeqId(),
                    displayName = name,
                    avatarSha256 = sha256,
                    chunkIndex = i,
                    totalChunks = total,
                    avatarChunk = avatarBytes.copyOfRange(start, end),
                )
            )
        }
    }

    fun pingPartner() {
        channelManager.nudgeDialIfNeeded()
        viewModelScope.launch {
            coordinator.onPingPartnerClicked(
                isPeerConnected = coordinator.state.value.peerConnected,
                sendNow = { channelManager.sendOrQueue(it) },
            )
        }
    }

    fun toggleInvisiblePause() {
        val currentlyPaused = coordinator.state.value.settings.appSettings.isInvisiblePaused
        val nextPaused = !currentlyPaused
        coordinator.updateAppSettings { it.copy(isInvisiblePaused = nextPaused) }
        val ctx = getApplication<Application>()
        if (nextPaused) {
            locationTracker.stop()
            runCatching {
                ContextCompat.startForegroundService(
                    ctx,
                    Intent(ctx, LocationForegroundService::class.java).apply {
                        action = LocationForegroundService.ACTION_PAUSE
                    }
                )
            }
        } else {
            startPeerAndTrackingIfReady()
        }
    }

    fun toggleLiveMode() {
        val nextLive = !coordinator.state.value.settings.appSettings.liveModeEnabled
        coordinator.updateAppSettings { it.copy(liveModeEnabled = nextLive) }
        val ctx = getApplication<Application>()
        val st = coordinator.state.value
        if (!st.settings.appSettings.isInvisiblePaused &&
            (st.permissions.fineLocation || st.permissions.coarseLocation)
        ) {
            val serviceAction = if (nextLive) {
                LocationForegroundService.ACTION_LIVE
            } else {
                LocationForegroundService.ACTION_BALANCED
            }
            runCatching {
                ContextCompat.startForegroundService(
                    ctx,
                    Intent(ctx, LocationForegroundService::class.java).apply {
                        action = serviceAction
                    }
                )
            }
        }
    }

    fun updateSettingsAndApply(transform: (AppSettings) -> AppSettings) {
        val prev = coordinator.state.value.settings.appSettings
        coordinator.updateAppSettings(transform)
        val next = coordinator.state.value.settings.appSettings
        val torChanged = prev.bridgeMode != next.bridgeMode ||
            prev.customBridgeLines != next.customBridgeLines ||
            prev.onionRotationEnabled != next.onionRotationEnabled
        if (torChanged) {
            container.reconfigureTorIfActive()
        }
    }

    fun rotateTorExitForMaps() {
        viewModelScope.launch {
            torManager.rotateExitCircuit()
            coordinator.updateTorTileBlockedBanner(null)
        }
    }

    fun openOemBatteryAndAutostart(context: Context) {
        OemAutostartNavigator.launchBestSettingsScreen(context)
    }

    fun handleIncomingPairingUri(rawUri: String?) {
        if (rawUri.isNullOrBlank()) return
        if (rawUri.startsWith("tg2p://pair")) {
            if (coordinator.state.value.pairingStep == PairingStep.PAIRED) {
                coordinator.requestOverwriteWithUri(rawUri)
            } else {
                coordinator.importPartnerCode(rawUri)
            }
        }
    }

    fun resetPairingAndRestartTor() {
        coordinator.resetPairing()
        container.torManager.stop()
    }

    fun wipeAllData() {
        viewModelScope.launch {
            locationTracker.stop()
            val ctx = getApplication<Application>()
            runCatching { ctx.stopService(LocationForegroundService.startIntent(ctx)) }
            withContext(Dispatchers.IO) {
                container.wipeAllData()
                coordinator.resetAfterWipe()
            }
            coordinator.ensureIdentityKeys()
        }
    }

    override fun onCleared() {
        locationTracker.stop()
        // Shared TorTransportManager, PeerChannelManager, and AppDatabase remain managed by AppContainer
        super.onCleared()
    }

    private data class ChannelTelemetryTuple(
        val status: dev.together.p2p.tor.TorStatus,
        val socksPort: Int?,
        val peerConnected: Boolean,
        val fingerprint: String?,
        val createdAtMs: Long?,
    )
}
