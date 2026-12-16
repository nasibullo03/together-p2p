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
import dev.together.p2p.location.TrackingMode
import dev.together.p2p.map.HistoryOwnerFilter
import dev.together.p2p.permissions.OemAutostartNavigator
import dev.together.p2p.permissions.PermissionStateChecker
import dev.together.p2p.protocol.PeerMessage
import dev.together.p2p.protocol.PulseType
import dev.together.p2p.storage.AppSettings
import dev.together.p2p.storage.AvatarProcessor
import dev.together.p2p.storage.HistoryOwner
import dev.together.p2p.updater.GitHubReleaseInfo
import dev.together.p2p.updater.UpdateState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val container = TogetherApp.from(application).container
    private val prefsStore = container.prefsStore
    private val torManager = container.torManager
    private val channelManager = container.peerChannelManager
    private val updater = container.updater
    private val locationEngine = container.locationEngine

    val coordinator = AppStateCoordinator(prefsStore) { container.outboxRepository() }
    val state: StateFlow<AppUiState> = coordinator.state

    private val historyQuery = MutableStateFlow(HistoryOwnerFilter.BOTH to 24)

    init {
        coordinator.ensureIdentityKeys()
        refreshPermissions()

        viewModelScope.launch {
            container.observePartnerState().collect { partner ->
                coordinator.updatePartnerState(partner)
            }
        }

        viewModelScope.launch {
            locationEngine.latestFix.collect { fix ->
                if (fix != null) {
                    coordinator.updateSelfLocation(fix.lat, fix.lng, fix.accuracyMeters)
                    val battery = locationEngine.readBatterySnapshot()
                    coordinator.updateSelfTelemetry(
                        batteryPct = battery.levelPct,
                        activityState = fix.activityState,
                    )
                }
            }
        }

        viewModelScope.launch {
            channelManager.presenceStatus.collect { presence ->
                coordinator.updatePresenceTelemetry(
                    online = presence?.isOnline == true,
                    rttMs = presence?.rttMs,
                    measuredAtMs = presence?.measuredAtUtcMs,
                )
            }
        }

        viewModelScope.launch {
            container.incomingPulses.collect { pulse ->
                val partnerName = coordinator.state.value.partnerState?.displayName
                    ?.ifBlank { "Партнёр" } ?: "Партнёр"
                val text = when (pulse.pulseType) {
                    PulseType.MISS_YOU -> "❤️ $partnerName скучает по вам!"
                    PulseType.WAVE -> "👋 $partnerName машет вам!"
                    PulseType.WHERE_ARE_YOU -> "📍 $partnerName спрашивает, как вы!"
                    PulseType.PING_NOW -> null
                }
                if (text != null) {
                    coordinator.updateIncomingLoveBanner(text)
                }
            }
        }

        viewModelScope.launch {
            historyQuery
                .flatMapLatest { (filter, hours) ->
                    val ownerArg = when (filter) {
                        HistoryOwnerFilter.BOTH -> null
                        HistoryOwnerFilter.SELF_ONLY -> HistoryOwner.SELF
                        HistoryOwnerFilter.PARTNER_ONLY -> HistoryOwner.PARTNER
                    }
                    container.observeMovementHistory(ownerArg, hours)
                }
                .collect { points ->
                    coordinator.setHistoryPoints(points)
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

    private var downloadJob: Job? = null

    fun downloadUpdate(release: GitHubReleaseInfo) {
        downloadJob?.cancel()
        downloadJob = viewModelScope.launch {
            updater.downloadAndVerify(release)
        }
    }

    fun cancelUpdateDownload() {
        downloadJob?.cancel()
        downloadJob = null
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
            locationEngine.seedFromLastKnownIfEmpty()
        }
    }

    fun onActivityStarted() {
        refreshPermissions()
        val st = coordinator.state.value
        if (!st.settings.appSettings.isInvisiblePaused &&
            (st.permissions.fineLocation || st.permissions.coarseLocation)
        ) {
            locationEngine.ensureStarted(5_000L, 5f)
            locationEngine.requestFreshFix()
        }
        if (st.pairingStep == PairingStep.PAIRED && !st.settings.appSettings.isInvisiblePaused) {
            viewModelScope.launch(Dispatchers.IO) {
                channelManager.forceDialNow()
                channelManager.probePartnerPresenceNow()
            }
        }
        if (prefsStore.loadSettings().autoCheckUpdates) {
            viewModelScope.launch {
                updater.checkForUpdatesIfNeeded()
            }
        }
    }

    fun onActivityStopped() {
        val st = coordinator.state.value
        // Only stop location tracking in UI if not actively paired in foreground service
        if (st.pairingStep != PairingStep.PAIRED || st.settings.appSettings.isInvisiblePaused) {
            locationEngine.stopTracking()
        }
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
            locationEngine.ensureStarted(10_000L, 8f)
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
        val packets = if (avatarBytes.isEmpty()) {
            listOf(
                PeerMessage.ProfilePacket(
                    seqId = prefsStore.nextSeqId(),
                    displayName = name,
                    avatarSha256 = sha256,
                    chunkIndex = 0,
                    totalChunks = 1,
                    avatarChunk = ByteArray(0),
                    protocolCaps = PeerMessage.CAP_V2_FEATURES,
                ),
            )
        } else {
            val total = (avatarBytes.size + chunkSize - 1) / chunkSize
            (0 until total).map { i ->
                val start = i * chunkSize
                val end = minOf(start + chunkSize, avatarBytes.size)
                PeerMessage.ProfilePacket(
                    seqId = prefsStore.nextSeqId(),
                    displayName = name,
                    avatarSha256 = sha256,
                    chunkIndex = i,
                    totalChunks = total,
                    avatarChunk = avatarBytes.copyOfRange(start, end),
                    protocolCaps = PeerMessage.CAP_V2_FEATURES,
                )
            }
        }
        channelManager.replaceAndSendProfile(packets)
    }

    fun pingPartner() {
        viewModelScope.launch(Dispatchers.IO) {
            channelManager.forceDialNow()
            channelManager.probePartnerPresenceNow()
            coordinator.onPingPartnerClicked(
                isPeerConnected = channelManager.peerConnected.value || coordinator.state.value.peerConnected,
                sendNow = { channelManager.sendOrQueue(it) },
            )
            channelManager.flushOutboxNow()
        }
    }

    fun sendPulse(pulseType: PulseType) {
        viewModelScope.launch(Dispatchers.IO) {
            channelManager.forceDialNow()
            coordinator.onPulseClicked(
                isPeerConnected = channelManager.peerConnected.value || coordinator.state.value.peerConnected,
                pulseType = pulseType,
                sendDirect = { channelManager.sendOrQueue(it) },
            )
            channelManager.flushOutboxNow()
        }
    }

    fun probePartnerPresenceNow() {
        viewModelScope.launch(Dispatchers.IO) {
            channelManager.forceDialNow()
            val ok = channelManager.probePartnerPresenceNow()
            if (!ok && !coordinator.state.value.peerConnected) {
                coordinator.onPingPartnerClicked(
                    isPeerConnected = false,
                    sendNow = { channelManager.sendOrQueue(it) },
                )
            }
        }
    }

    fun dismissLoveBanner() {
        coordinator.updateIncomingLoveBanner(null)
    }

    fun setTrackingMode(mode: TrackingMode) {
        coordinator.setTrackingMode(mode)
        val ctx = getApplication<Application>()
        val st = coordinator.state.value
        val hasLocPerm = st.permissions.fineLocation || st.permissions.coarseLocation

        when (mode) {
            TrackingMode.PAUSED -> {
                locationEngine.stopTracking()
                runCatching {
                    ContextCompat.startForegroundService(
                        ctx,
                        Intent(ctx, LocationForegroundService::class.java).apply {
                            action = LocationForegroundService.ACTION_PAUSE
                        },
                    )
                }
            }
            TrackingMode.LIVE -> {
                startPeerAndTrackingIfReady()
                if (hasLocPerm) {
                    runCatching {
                        ContextCompat.startForegroundService(
                            ctx,
                            Intent(ctx, LocationForegroundService::class.java).apply {
                                action = LocationForegroundService.ACTION_LIVE
                            },
                        )
                    }
                }
            }
            TrackingMode.BALANCED_BACKGROUND -> {
                startPeerAndTrackingIfReady()
                if (hasLocPerm) {
                    runCatching {
                        ContextCompat.startForegroundService(
                            ctx,
                            Intent(ctx, LocationForegroundService::class.java).apply {
                                action = LocationForegroundService.ACTION_BALANCED
                            },
                        )
                    }
                }
            }
        }
    }

    fun toggleInvisiblePause() {
        val current = coordinator.state.value.settings.activeTrackingMode
        val next = if (current == TrackingMode.PAUSED) TrackingMode.BALANCED_BACKGROUND else TrackingMode.PAUSED
        setTrackingMode(next)
    }

    fun toggleLiveMode() {
        val current = coordinator.state.value.settings.activeTrackingMode
        val next = if (current == TrackingMode.LIVE) TrackingMode.BALANCED_BACKGROUND else TrackingMode.LIVE
        setTrackingMode(next)
    }

    fun setHistoryFilter(filter: HistoryOwnerFilter) {
        coordinator.setHistoryFilter(filter)
        historyQuery.value = filter to coordinator.state.value.historyWindowHours
    }

    fun setHistoryWindowHours(hours: Int) {
        coordinator.setHistoryWindowHours(hours)
        historyQuery.value = coordinator.state.value.historyFilter to hours
    }

    fun setHistoryReplayProgress(progress: Float?) {
        coordinator.setHistoryReplayProgress(progress)
    }

    fun setHistoryExpanded(expanded: Boolean) {
        coordinator.setHistoryExpanded(expanded)
    }

    fun wipeHistoryNow() {
        viewModelScope.launch(Dispatchers.IO) {
            container.movementHistoryRecorder().wipeAllHistory()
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
