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
import dev.together.p2p.location.SharedPlaceMonitor
import dev.together.p2p.location.TrackingMode
import dev.together.p2p.map.HistoryOwnerFilter
import dev.together.p2p.permissions.OemAutostartNavigator
import dev.together.p2p.permissions.PermissionStateChecker
import dev.together.p2p.protocol.PeerMessage
import dev.together.p2p.protocol.PulseType
import dev.together.p2p.storage.AppSettings
import dev.together.p2p.storage.AvatarProcessor
import dev.together.p2p.storage.HistoryOwner
import dev.together.p2p.storage.SharedPlaceEntity
import dev.together.p2p.updater.GitHubReleaseInfo
import dev.together.p2p.updater.UpdateState
import java.util.UUID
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
            container.observeSharedPlaces().collect { places ->
                coordinator.setSharedPlaces(places)
            }
        }

        viewModelScope.launch {
            channelManager.partnerProtocolCaps.collect { caps ->
                coordinator.updatePartnerSupportsV3((caps and PeerMessage.CAP_V3_ROMANTIC) != 0)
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
                    PulseType.HUG -> "🫂 $partnerName обнимает вас!"
                    PulseType.THINKING_OF_YOU -> "✨ $partnerName думает о вас!"
                    PulseType.GOOD_NIGHT -> "🌙 $partnerName желает спокойной ночи!"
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

        viewModelScope.launch {
            prefsStore.settingsFlow.collect { external ->
                if (external != coordinator.state.value.settings.appSettings) {
                    coordinator.syncExternalSettings(external)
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
        } else {
            val ctx = getApplication<Application>()
            runCatching {
                ctx.startService(
                    Intent(ctx, LocationForegroundService::class.java).apply {
                        action = LocationForegroundService.ACTION_RESTORE_PROFILE
                    }
                )
            }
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
            val readResult = runCatching {
                val maxBytes = 12 * 1024 * 1024
                ctx.contentResolver.openInputStream(uri)?.use { input ->
                    val buf = ByteArray(16_384)
                    val out = java.io.ByteArrayOutputStream()
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        if (out.size() + n > maxBytes) {
                            error("Файл слишком большой (максимум 12 МБ)")
                        }
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                } ?: error("Не удалось открыть выбранное изображение")
            }
            if (readResult.isFailure) {
                coordinator.showStatusBanner(readResult.exceptionOrNull()?.localizedMessage ?: "Ошибка чтения изображения")
                return@launch
            }
            val raw = readResult.getOrThrow()
            val processed = runCatching { AvatarProcessor.processToWebpCleanExif(raw) }.getOrElse { err ->
                coordinator.showStatusBanner(err.localizedMessage ?: "Не удалось обработать изображение")
                return@launch
            }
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

    fun removeSelfAvatar() {
        viewModelScope.launch(Dispatchers.IO) {
            val ctx = getApplication<Application>()
            runCatching { File(ctx.filesDir, "self_avatar.webp").delete() }
            coordinator.saveProfile(
                name = coordinator.state.value.profile.displayName,
                avatarSha256 = null,
                avatarPath = null,
                clearAvatar = true,
            )
            sendProfileToPartner(ByteArray(0), null)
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
        val chunkSize = 12_288
        val packets = if (avatarBytes.isEmpty()) {
            listOf(
                PeerMessage.ProfilePacket(
                    seqId = prefsStore.nextSeqId(),
                    displayName = name,
                    avatarSha256 = sha256,
                    chunkIndex = 0,
                    totalChunks = 1,
                    avatarChunk = ByteArray(0),
                    protocolCaps = PeerMessage.CAP_V2_FEATURES or PeerMessage.CAP_V3_ROMANTIC,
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
                    protocolCaps = PeerMessage.CAP_V2_FEATURES or PeerMessage.CAP_V3_ROMANTIC,
                )
            }
        }
        channelManager.replaceAndSendProfile(packets)
    }

    fun pingPartner() {
        viewModelScope.launch(Dispatchers.IO) {
            val isPaused = coordinator.state.value.settings.appSettings.isInvisiblePaused
            if (isPaused) {
                coordinator.onPingPartnerClicked(
                    isPeerConnected = false,
                    sendNow = { channelManager.sendOrQueue(it) },
                )
                coordinator.showStatusBanner("Невидимка активна: запрос в очереди до выхода из паузы")
                return@launch
            }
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
            val isPaused = coordinator.state.value.settings.appSettings.isInvisiblePaused
            if (isPaused) {
                coordinator.onPulseClicked(
                    isPeerConnected = false,
                    pulseType = pulseType,
                    sendDirect = { channelManager.sendOrQueue(it) },
                )
                coordinator.showStatusBanner("Невидимка активна: сигнал в очереди до выхода из паузы")
                return@launch
            }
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
            val isPaused = coordinator.state.value.settings.appSettings.isInvisiblePaused
            if (isPaused) {
                coordinator.showStatusBanner("В режиме невидимки соединение приостановлено")
                return@launch
            }
            channelManager.forceDialNow()
            val ok = channelManager.probePartnerPresenceNow()
            if (ok) {
                val rtt = coordinator.state.value.presenceRttMs?.let { " · $it мс" }.orEmpty()
                coordinator.showStatusBanner("Связь с партнёром активна$rtt")
            } else if (!coordinator.state.value.peerConnected) {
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

    fun updateSelfMoodNote(emoji: String, text: String, ttlHours: Int = 8) {
        coordinator.updateSelfMoodNote(emoji, text, ttlHours)
        viewModelScope.launch(Dispatchers.IO) {
            if (!coordinator.state.value.settings.appSettings.isInvisiblePaused) {
                channelManager.forceDialNow()
            }
            container.syncSelfMoodNoteNow()
            if (coordinator.state.value.settings.appSettings.selfMoodText.isNotBlank()) {
                val hint = if (coordinator.state.value.partnerSupportsV3 || !coordinator.state.value.peerConnected) {
                    "Настроение сохранено и будет передано партнёру"
                } else {
                    "Сохранено (партнёру нужно обновиться до v1.5.0)"
                }
                coordinator.showStatusBanner(hint)
            }
        }
    }

    fun clearSelfMoodNote() {
        coordinator.clearSelfMoodNote()
        viewModelScope.launch(Dispatchers.IO) {
            container.syncSelfMoodNoteNow()
        }
    }

    fun saveSharedPlace(
        name: String,
        emoji: String,
        lat: Double,
        lng: Double,
        radiusMeters: Float = 120f,
    ) {
        val cleanName = name.trim().take(32).ifBlank { "Наше место" }
        val cleanEmoji = emoji.trim().take(8).ifBlank { "❤️" }
        val now = System.currentTimeMillis()
        val entity = SharedPlaceEntity(
            placeId = UUID.randomUUID().toString(),
            name = cleanName,
            emoji = cleanEmoji,
            lat = lat,
            lng = lng,
            radiusMeters = radiusMeters.coerceIn(50f, 500f),
            updatedAtUtcMs = now,
            isDeleted = false,
        )
        viewModelScope.launch(Dispatchers.IO) {
            container.sharedPlaceDao().upsertAll(listOf(entity))
            val partner = container.partnerDao().getPartnerState()
            if (partner?.lat != null && partner.lng != null) {
                val eval = SharedPlaceMonitor.evaluatePartnerPlace(
                    lat = partner.lat,
                    lng = partner.lng,
                    isPaused = partner.isPaused,
                    places = container.sharedPlaceDao().listActiveOnce(),
                    previousPlaceId = partner.currentPlaceId,
                )
                container.partnerDao().upsert(
                    partner.copy(
                        currentPlaceId = eval.currentPlace?.placeId,
                        currentPlaceName = eval.currentPlace?.name,
                        currentPlaceEmoji = eval.currentPlace?.emoji,
                    )
                )
            }
            if (!coordinator.state.value.settings.appSettings.isInvisiblePaused) {
                channelManager.forceDialNow()
            }
            container.syncSharedPlacesNow()
            coordinator.showStatusBanner("Место «$cleanName» добавлено $cleanEmoji")
        }
    }

    fun deleteSharedPlace(placeId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            container.sharedPlaceDao().softDelete(placeId, System.currentTimeMillis())
            val partner = container.partnerDao().getPartnerState()
            if (partner != null && partner.currentPlaceId == placeId) {
                container.partnerDao().upsert(
                    partner.copy(currentPlaceId = null, currentPlaceName = null, currentPlaceEmoji = null)
                )
            }
            container.syncSharedPlacesNow()
        }
    }

    fun setRelationshipStartDate(epochDay: Long?) {
        coordinator.setRelationshipStartDate(epochDay)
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
            coordinator.incrementTileReloadTrigger()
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
                val err = coordinator.state.value.pairingError
                if (err == null) {
                    coordinator.showStatusBanner("Код партнёра загружен — завершите связывание на экране пары")
                } else {
                    coordinator.showStatusBanner(err)
                }
            }
        }
    }

    fun confirmSasMatchAndStart() {
        coordinator.confirmSasMatch()
        container.notifyPairOrDatabaseReady()
        startPeerAndTrackingIfReady()
    }

    fun confirmOverwritePairingAndStop() {
        val ctx = getApplication<Application>()
        runCatching { ctx.stopService(LocationForegroundService.startIntent(ctx)) }
        container.wakeScheduler.cancel()
        channelManager.stopAll()
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                container.partnerDao().clear()
                container.outboxRepository().let { container.database.outboxDao().clear() }
                container.movementHistoryRecorder().wipeAllHistory()
                File(ctx.filesDir, "partner_avatar.webp").delete()
            }
        }
        coordinator.confirmOverwritePairing()
    }

    fun resetPairingAndRestartTor() {
        val ctx = getApplication<Application>()
        runCatching { ctx.stopService(LocationForegroundService.startIntent(ctx)) }
        container.wakeScheduler.cancel()
        channelManager.stopAll()
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                container.partnerDao().clear()
                container.database.outboxDao().clear()
                container.movementHistoryRecorder().wipeAllHistory()
                File(ctx.filesDir, "partner_avatar.webp").delete()
            }
        }
        coordinator.resetPairing()
    }

    fun wipeAllData() {
        viewModelScope.launch {
            val ctx = getApplication<Application>()
            runCatching { ctx.stopService(LocationForegroundService.startIntent(ctx)) }
            kotlinx.coroutines.delay(150L)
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
