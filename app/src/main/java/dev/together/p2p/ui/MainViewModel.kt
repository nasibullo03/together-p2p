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
import dev.together.p2p.diagnostics.DiagnosticComponent
import dev.together.p2p.diagnostics.DiagnosticEventId
import dev.together.p2p.diagnostics.DiagnosticExportPreview
import dev.together.p2p.diagnostics.DiagnosticExportResult
import dev.together.p2p.diagnostics.DiagnosticLevel
import dev.together.p2p.diagnostics.DiagnosticResult
import dev.together.p2p.diagnostics.DiagnosticUiSnapshot
import dev.together.p2p.location.LocationForegroundService
import dev.together.p2p.location.RomanticStatsCalculator
import dev.together.p2p.location.SharedPlaceMonitor
import dev.together.p2p.location.TrackingMode
import dev.together.p2p.map.HistoryOwnerFilter
import dev.together.p2p.map.MapTileCacheProvider
import dev.together.p2p.map.MapTilePolicy
import dev.together.p2p.map.OfflineMapPrefetcher
import dev.together.p2p.map.ResolvedMapStyle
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
    val diagnosticSnapshot: StateFlow<DiagnosticUiSnapshot> = container.diagnosticLogger.snapshot

    private val historyWindowHoursFlow = MutableStateFlow(24)
    private val historyFilterFlow = MutableStateFlow(HistoryOwnerFilter.BOTH)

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
            container.recentPulses.collect { list ->
                coordinator.setRecentPulses(list)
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
            val allWindowPointsFlow = historyWindowHoursFlow.flatMapLatest { hours ->
                container.observeMovementHistory(ownerFilter = null, windowHours = hours)
            }
            combine(allWindowPointsFlow, historyFilterFlow) { allPoints, filter ->
                allPoints to filter
            }.collect { (allPoints, filter) ->
                val (filtered, summary) = withContext(Dispatchers.Default) {
                    val computedSummary = RomanticStatsCalculator.calculateSummary(allPoints)
                    val shown = when (filter) {
                        HistoryOwnerFilter.BOTH -> allPoints
                        HistoryOwnerFilter.SELF_ONLY -> allPoints.filter { it.owner == HistoryOwner.SELF }
                        HistoryOwnerFilter.PARTNER_ONLY -> allPoints.filter { it.owner == HistoryOwner.PARTNER }
                    }
                    shown to computedSummary
                }
                coordinator.setHistoryPoints(filtered, summary)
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
                torManager.httpProxyConfig,
            ) { core, dialStatus, torDiag, httpProxy ->
                coordinator.updateChannelTelemetry(
                    torStatus = core.status,
                    socksPort = core.socksPort,
                    httpProxyConfig = httpProxy,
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
                container.diagnosticLogger.setLoggingEnabled(external.diagnosticModeEnabled)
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
                    if (!prefsStore.loadSettings().updatesOverTor || torManager.httpProxyConfig.value != null) {
                        updater.checkForUpdatesIfNeeded()
                    }
                }
            }
            viewModelScope.launch {
                torManager.httpProxyConfig.collect { proxy ->
                    if (proxy != null && prefsStore.loadSettings().autoCheckUpdates && prefsStore.loadSettings().updatesOverTor) {
                        updater.checkForUpdatesIfNeeded()
                    }
                }
            }
        }
    }

    fun checkForUpdatesNow() {
        if (!BuildConfig.ENABLE_SELF_UPDATE) return
        viewModelScope.launch {
            updater.checkForUpdates(silentIfUpToDate = false)
        }
    }

    private var downloadJob: Job? = null

    fun downloadUpdate(release: GitHubReleaseInfo) {
        if (!BuildConfig.ENABLE_SELF_UPDATE) return
        val previous = downloadJob
        downloadJob = viewModelScope.launch {
            runCatching { previous?.cancel() }
            runCatching { previous?.join() }
            updater.downloadAndVerify(release)
        }
    }

    fun cancelUpdateDownload() {
        downloadJob?.cancel()
        downloadJob = null
    }

    fun installReadyUpdate(context: Context) {
        if (!BuildConfig.ENABLE_SELF_UPDATE) return
        val current = updater.state.value
        if (current is UpdateState.ReadyToInstall) {
            updater.installApk(context, current.apkFile)
        } else if (current is UpdateState.NeedsInstallPermission) {
            updater.openInstallPermissionSettings(context)
        }
    }

    fun openInstallPermissionSettings(context: Context) {
        if (!BuildConfig.ENABLE_SELF_UPDATE) return
        updater.openInstallPermissionSettings(context)
    }

    fun dismissUpdatePrompt() {
        if (!BuildConfig.ENABLE_SELF_UPDATE) return
        updater.dismissPrompt()
    }

    fun retryVaultUnlock(): Boolean {
        val ok = prefsStore.retryLoadVault()
        if (ok) {
            coordinator.syncExternalSettings(prefsStore.loadSettings())
            coordinator.ensureIdentityKeys()
            refreshPermissions()
        }
        return ok
    }

    private var lastPermissionSignature: String? = null

    fun refreshPermissions() {
        if (BuildConfig.ENABLE_SELF_UPDATE) {
            updater.refreshInstallPermissionIfReady()
        }
        val status = PermissionStateChecker.check(getApplication())
        val sig = "${status.fineLocation}|${status.coarseLocation}|${status.backgroundLocation}|${status.notifications}|${status.batteryOptimizationIgnored}"
        if (lastPermissionSignature != null && lastPermissionSignature != sig) {
            container.diagnosticLogger.record(
                level = DiagnosticLevel.INFO,
                component = DiagnosticComponent.PERMISSIONS,
                eventId = DiagnosticEventId.PERMISSION_STATE_CHANGED,
                operation = "PERMISSIONS_UPDATED",
                result = DiagnosticResult.STATE,
                safeDetail = "fine=${status.fineLocation}, bg=${status.backgroundLocation}, notif=${status.notifications}, dozeIgnored=${status.batteryOptimizationIgnored}",
            )
        }
        lastPermissionSignature = sig
        coordinator.updatePermissions(status)
        if (status.fineLocation || status.coarseLocation) {
            locationEngine.seedFromLastKnownIfEmpty()
        }
    }

    fun onActivityStarted() {
        container.resumeFromTimedPauseIfDue()
        refreshPermissions()
        val st = coordinator.state.value
        if (st.pairingStep == PairingStep.PAIRED && !st.settings.appSettings.isInvisiblePaused) {
            if (st.permissions.fineLocation || st.permissions.coarseLocation) {
                startPeerAndTrackingIfReady()
                locationEngine.ensureStarted(5_000L, 5f)
                locationEngine.requestFreshFix()
            }
            viewModelScope.launch(Dispatchers.IO) {
                channelManager.forceDialNow()
                channelManager.probePartnerPresenceNow()
            }
        } else if (!st.settings.appSettings.isInvisiblePaused &&
            (st.permissions.fineLocation || st.permissions.coarseLocation)
        ) {
            locationEngine.ensureStarted(5_000L, 5f)
            locationEngine.requestFreshFix()
        }
        val curSettings = prefsStore.loadSettings()
        if (BuildConfig.ENABLE_SELF_UPDATE &&
            curSettings.autoCheckUpdates &&
            (!curSettings.updatesOverTor || torManager.httpProxyConfig.value != null)
        ) {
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
            // Restore balanced/live profile directly on tracker even if background startService throws
            val isLive = st.settings.appSettings.liveModeEnabled
            locationEngine.ensureStarted(
                intervalMs = if (isLive) 5_000L else 15_000L,
                minDistanceM = if (isLive) 5f else 15f,
            )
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
        coordinator.setProfileStatus("Обработка фото (удаление EXIF)…", isError = false, processing = true)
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
                val msg = readResult.exceptionOrNull()?.localizedMessage ?: "Ошибка чтения изображения"
                coordinator.setProfileStatus(msg, isError = true, processing = false)
                coordinator.showStatusBanner(msg)
                return@launch
            }
            val raw = readResult.getOrThrow()
            val processed = runCatching { AvatarProcessor.processToWebpCleanExif(raw) }.getOrElse { err ->
                val msg = err.localizedMessage ?: "Не удалось обработать изображение"
                coordinator.setProfileStatus(msg, isError = true, processing = false)
                coordinator.showStatusBanner(msg)
                return@launch
            }
            val dest = File(ctx.filesDir, "self_avatar.enc")
            runCatching { AvatarProcessor.writeEncryptedAvatar(dest, processed.bytes, prefsStore::encryptAuxiliaryBytes) }
                .onFailure {
                    val msg = "Не удалось зашифровать и сохранить фото"
                    coordinator.setProfileStatus(msg, isError = true, processing = false)
                    coordinator.showStatusBanner(msg)
                    return@launch
                }
            runCatching { File(ctx.filesDir, "self_avatar.webp").delete() }
            coordinator.saveProfile(
                name = coordinator.state.value.profile.displayName,
                avatarSha256 = processed.sha256Hex,
                avatarPath = dest.absolutePath,
            )
            sendProfileToPartner(processed.bytes, processed.sha256Hex)
            coordinator.setProfileStatus("Фото обновлено (EXIF удалён)", isError = false, processing = false)
        }
    }

    fun removeSelfAvatar() {
        coordinator.setProfileStatus("Удаление фото…", isError = false, processing = true)
        viewModelScope.launch(Dispatchers.IO) {
            val ctx = getApplication<Application>()
            runCatching { File(ctx.filesDir, "self_avatar.enc").delete() }
            runCatching { File(ctx.filesDir, "self_avatar.webp").delete() }
            coordinator.saveProfile(
                name = coordinator.state.value.profile.displayName,
                avatarSha256 = null,
                avatarPath = null,
                clearAvatar = true,
            )
            sendProfileToPartner(ByteArray(0), null)
            coordinator.setProfileStatus("Фото удалено", isError = false, processing = false)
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
            ?.let { path -> AvatarProcessor.readAvatarPlainBytes(File(path), prefsStore::decryptAuxiliaryBytes) }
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
                    protocolCaps = PeerMessage.CURRENT_PROTOCOL_CAPS,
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
                    protocolCaps = PeerMessage.CURRENT_PROTOCOL_CAPS,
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
                    sendNow = { false },
                )
                coordinator.showStatusBanner("Невидимка активна: запрос в очереди до выхода из паузы")
                return@launch
            }
            channelManager.forceDialNow()
            channelManager.probePartnerPresenceNow()
            coordinator.onPingPartnerClicked(
                isPeerConnected = channelManager.peerConnected.value || coordinator.state.value.peerConnected,
                sendNow = { channelManager.flushOutboxNow() },
            )
        }
    }

    fun sendPulse(pulseType: PulseType) {
        container.recordPulseEvent(pulseType, fromPartner = false)
        viewModelScope.launch(Dispatchers.IO) {
            val isPaused = coordinator.state.value.settings.appSettings.isInvisiblePaused
            if (isPaused) {
                coordinator.onPulseClicked(
                    isPeerConnected = false,
                    pulseType = pulseType,
                    sendDirect = { false },
                )
                coordinator.showStatusBanner("Невидимка активна: сигнал в очереди до выхода из паузы")
                return@launch
            }
            channelManager.forceDialNow()
            coordinator.onPulseClicked(
                isPeerConnected = channelManager.peerConnected.value || coordinator.state.value.peerConnected,
                pulseType = pulseType,
                sendDirect = { channelManager.flushOutboxNow() },
            )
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
                coordinator.showStatusBanner("Партнёр пока не в сети — пробуем подключиться через Tor…")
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
                    "Сохранено локально (партнёру нужно обновиться до v1.5+)"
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
            val activePlaces = container.sharedPlaceDao().listActiveOnce()
            container.partnerDao().updateSafely { partner ->
                if (partner?.lat == null || partner.lng == null) return@updateSafely null
                val eval = SharedPlaceMonitor.evaluatePartnerPlace(
                    lat = partner.lat,
                    lng = partner.lng,
                    isPaused = partner.isPaused,
                    places = activePlaces,
                    previousPlaceId = partner.currentPlaceId,
                    accuracyMeters = partner.accuracyMeters,
                )
                partner.copy(
                    currentPlaceId = eval.currentPlace?.placeId,
                    currentPlaceName = eval.currentPlace?.name,
                    currentPlaceEmoji = eval.currentPlace?.emoji,
                )
            }
            if (!coordinator.state.value.settings.appSettings.isInvisiblePaused) {
                channelManager.forceDialNow()
            }
            container.syncSharedPlacesNow()
            coordinator.showStatusBanner("Место «$cleanName» добавлено $cleanEmoji")
        }
    }

    fun updateSharedPlace(
        placeId: String,
        name: String,
        emoji: String,
        radiusMeters: Float,
    ) {
        val cleanName = name.trim().take(32).ifBlank { "Наше место" }
        val cleanEmoji = emoji.trim().take(8).ifBlank { "❤️" }
        viewModelScope.launch(Dispatchers.IO) {
            val existing = container.sharedPlaceDao().listAllOnce().firstOrNull { it.placeId == placeId } ?: return@launch
            val monotonicTs = maxOf(
                System.currentTimeMillis(),
                container.sharedPlaceDao().maxUpdatedAt().coerceAtMost(Long.MAX_VALUE - 1L) + 1L,
            )
            val updated = existing.copy(
                name = cleanName,
                emoji = cleanEmoji,
                radiusMeters = radiusMeters.coerceIn(50f, 500f),
                updatedAtUtcMs = monotonicTs,
                isDeleted = false,
            )
            container.sharedPlaceDao().upsertAll(listOf(updated))
            if (!coordinator.state.value.settings.appSettings.isInvisiblePaused) {
                channelManager.forceDialNow()
            }
            container.syncSharedPlacesNow()
            coordinator.showStatusBanner("Место «$cleanName» обновлено")
        }
    }

    fun deleteSharedPlace(placeId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val monotonicTs = maxOf(
                System.currentTimeMillis(),
                container.sharedPlaceDao().maxUpdatedAt().coerceAtMost(Long.MAX_VALUE - 1L) + 1L,
            )
            container.sharedPlaceDao().softDelete(placeId, monotonicTs)
            val remainingActive = container.sharedPlaceDao().listActiveOnce()
            container.partnerDao().updateSafely { partner ->
                if (partner == null) return@updateSafely null
                val eval = SharedPlaceMonitor.evaluatePartnerPlace(
                    lat = partner.lat,
                    lng = partner.lng,
                    isPaused = partner.isPaused,
                    places = remainingActive,
                    previousPlaceId = if (partner.currentPlaceId == placeId) null else partner.currentPlaceId,
                    accuracyMeters = partner.accuracyMeters,
                )
                partner.copy(
                    currentPlaceId = eval.currentPlace?.placeId,
                    currentPlaceName = eval.currentPlace?.name,
                    currentPlaceEmoji = eval.currentPlace?.emoji,
                )
            }
            container.syncSharedPlacesNow()
        }
    }

    fun setRelationshipStartDate(epochDay: Long?) {
        coordinator.setRelationshipStartDate(epochDay)
    }

    fun setTrackingMode(mode: TrackingMode, pauseDurationMs: Long? = null) {
        coordinator.setTrackingMode(mode, pauseDurationMs = pauseDurationMs)
        val ctx = getApplication<Application>()
        val st = coordinator.state.value
        val livePerms = PermissionStateChecker.check(ctx)
        val hasLocPerm = livePerms.fineLocation || livePerms.coarseLocation

        when (mode) {
            TrackingMode.PAUSED -> {
                val resumeAt = st.settings.appSettings.invisibleUntilUtcMs
                if (resumeAt > 0L) {
                    container.wakeScheduler.scheduleAutoResumePause(resumeAt)
                } else {
                    container.wakeScheduler.cancelAutoResumePause()
                }
                locationEngine.setTrackingModeLabel("PAUSED")
                locationEngine.stopTracking()
                val serviceRunning = LocationForegroundService.isRunning.get()
                if (serviceRunning && hasLocPerm) {
                    val started = runCatching {
                        ContextCompat.startForegroundService(
                            ctx,
                            Intent(ctx, LocationForegroundService::class.java).apply {
                                action = LocationForegroundService.ACTION_PAUSE
                            },
                        )
                    }
                    if (started.isSuccess) return
                }
                if (serviceRunning) {
                    runCatching { ctx.stopService(LocationForegroundService.startIntent(ctx)) }
                }
                viewModelScope.launch(Dispatchers.IO) {
                    val settings = prefsStore.loadSettings()
                    val seqId = prefsStore.nextSeqId()
                    val bat = locationEngine.readBatterySnapshot()
                    val pausedPkt = dev.together.p2p.location.TrackingModeController().buildPausedLocationPacket(
                        seqId = seqId,
                        nowUtcMs = System.currentTimeMillis(),
                        batteryPct = if (settings.shareBatteryLevel) bat.levelPct else null,
                        isCharging = settings.shareBatteryLevel && bat.isCharging,
                    )
                    runCatching {
                        container.movementHistoryRecorder().recordSelfPoint(
                            lat = 0.0,
                            lng = 0.0,
                            accuracyMeters = 0f,
                            speedMps = 0f,
                            bearingDeg = 0f,
                            activityState = dev.together.p2p.protocol.ActivityState.STILL,
                            timestampUtcMs = System.currentTimeMillis(),
                            seqId = seqId,
                            isPaused = true,
                            enabled = settings.movementHistoryEnabled,
                            shareWithPartner = settings.historyShareWithPartner,
                        )
                    }
                    runCatching { channelManager.sendOrQueue(pausedPkt) }
                    runCatching { channelManager.sleepForDutyCycle() }
                }
            }
            TrackingMode.LIVE -> {
                container.wakeScheduler.cancelAutoResumePause()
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
                container.wakeScheduler.cancelAutoResumePause()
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

    private var historyReplayJob: Job? = null

    fun setHistoryFilter(filter: HistoryOwnerFilter) {
        historyReplayJob?.cancel()
        historyReplayJob = null
        coordinator.setHistoryFilter(filter)
        historyFilterFlow.value = filter
    }

    fun setHistoryWindowHours(hours: Int) {
        historyReplayJob?.cancel()
        historyReplayJob = null
        coordinator.setHistoryWindowHours(hours)
        historyWindowHoursFlow.value = hours
    }

    fun setHistoryReplayProgress(progress: Float?, stopPlayback: Boolean = true) {
        if (stopPlayback || progress == null) {
            historyReplayJob?.cancel()
            historyReplayJob = null
            if (progress == null) {
                coordinator.setHistoryReplayPlayback(false, null)
            } else if (stopPlayback) {
                coordinator.setHistoryReplayPlayback(false, null)
            }
        }
        coordinator.setHistoryReplayProgress(progress)
    }

    fun toggleHistoryReplayPlayback() {
        val st = coordinator.state.value
        if (st.historyReplayPlaying) {
            historyReplayJob?.cancel()
            historyReplayJob = null
            coordinator.setHistoryReplayPlayback(false, null)
            return
        }
        val snap = st.historyPoints.sortedBy { it.timestampUtcMs }
        if (snap.size < 2) return
        val startProgress = st.historyReplayProgress?.takeIf { it < 0.99f } ?: 0f
        coordinator.setHistoryReplayPlayback(true, snap)
        coordinator.setHistoryReplayProgress(startProgress)
        historyReplayJob?.cancel()
        historyReplayJob = viewModelScope.launch {
            var p = startProgress
            while (coordinator.state.value.historyReplayPlaying && p < 1f) {
                kotlinx.coroutines.delay(100L)
                val cur = coordinator.state.value
                if (!cur.historyReplayPlaying) break
                p = (p + 0.012f * cur.historyReplaySpeed).coerceAtMost(1f)
                coordinator.setHistoryReplayProgress(p)
                if (p >= 1f) {
                    coordinator.setHistoryReplayPlayback(false, null)
                    break
                }
            }
        }
    }

    fun cycleHistoryReplaySpeed() {
        val cur = coordinator.state.value.historyReplaySpeed
        val next = when (cur) {
            1f -> 2f
            2f -> 4f
            else -> 1f
        }
        coordinator.setHistoryReplaySpeed(next)
    }

    fun clearProfileStatusBanner() {
        coordinator.setProfileStatus(null, isError = false, processing = false)
    }

    fun schedulePairingClipboardClear(expectedUri: String, delayMs: Long = 60_000L) {
        if (expectedUri.isBlank()) return
        container.appScope.launch(Dispatchers.Main) {
            kotlinx.coroutines.delay(delayMs)
            runCatching {
                val cm = getApplication<Application>().getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                val curText = cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
                if (curText == expectedUri) {
                    cm.clearPrimaryClip()
                }
            }
        }
    }

    fun setHistoryExpanded(expanded: Boolean) {
        coordinator.setHistoryExpanded(expanded)
    }

    fun wipeHistoryNow() {
        historyReplayJob?.cancel()
        historyReplayJob = null
        coordinator.setHistoryReplayPlayback(false, null)
        coordinator.setHistoryReplayProgress(null)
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

    private var offlinePrefetchJob: Job? = null

    fun prefetchOfflineCityMap(radiusKm: Double = 3.0) {
        val st = coordinator.state.value
        val centerLat = st.selfLat ?: st.partnerState?.lat
        val centerLng = st.selfLng ?: st.partnerState?.lng
        if (centerLat == null || centerLng == null) {
            coordinator.setOfflineCacheState("Дождитесь GPS-позиции перед загрузкой карты района", null)
            return
        }
        val resolved = MapTilePolicy.resolveStyleSource(st.settings.mapProvider, st.settings.customMapStyleUrl)
        val styleUrl = when (resolved) {
            is ResolvedMapStyle.Uri -> resolved.styleUri
            is ResolvedMapStyle.Json -> {
                coordinator.setOfflineCacheState("Оффлайн-кэш поддерживается только для векторных стилей OpenFreeMap / Custom", null)
                return
            }
        }
        offlinePrefetchJob?.cancel()
        coordinator.setOfflineCacheState("Подготовка кэша карты…", 0f)
        offlinePrefetchJob = viewModelScope.launch {
            val res = OfflineMapPrefetcher.prefetchAround(
                context = getApplication(),
                styleUrl = styleUrl,
                centerLat = centerLat,
                centerLng = centerLng,
                radiusKm = radiusKm,
                tilesOverTor = st.settings.tilesOverTor,
                torProxyConfig = st.torHttpProxyConfig,
                onProgress = { done, total ->
                    val frac = if (total > 0) done.toFloat() / total.toFloat() else 0f
                    coordinator.setOfflineCacheState("Кэш карты: $done / $total ресурсов", frac)
                },
            )
            coordinator.setOfflineCacheState(res.message, null)
            coordinator.incrementTileReloadTrigger()
        }
    }

    fun cancelOfflinePrefetch() {
        offlinePrefetchJob?.cancel()
        offlinePrefetchJob = null
        coordinator.setOfflineCacheState("Загрузка кэша отменена", null)
    }

    fun openOemBatteryAndAutostart(context: Context) {
        if (OemAutostartNavigator.launchBestSettingsScreen(context)) {
            coordinator.updateAppSettings { it.copy(oemAutostartReviewed = true) }
        }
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
                    coordinator.navigate(AppDestination.PAIRING)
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

    private suspend fun clearPairLocalState() {
        val ctx = getApplication<Application>()
        runCatching { ctx.stopService(LocationForegroundService.startIntent(ctx)) }
        container.wakeScheduler.cancelAll()
        container.pulseNotifications.resetAndCancelAll()
        container.clearRecentPulses()
        channelManager.stopAll()
        withContext(Dispatchers.IO) {
            runCatching {
                container.partnerDao().clear()
                container.sharedPlaceDao().clear()
                container.database.outboxDao().clear()
                container.movementHistoryRecorder().wipeAllHistory()
                val writable = container.database.openHelper.writableDatabase
                writable.query("PRAGMA wal_checkpoint(TRUNCATE)").close()
                writable.execSQL("VACUUM")
                File(ctx.filesDir, "partner_avatar.webp").delete()
                File(ctx.filesDir, "partner_avatar.enc").delete()
                listOf("", "-wal", "-shm", "-journal").forEach { suffix ->
                    File(ctx.filesDir, "mbgl-offline.db$suffix").delete()
                }
                MapTileCacheProvider.resetAndDelete(ctx)
            }
        }
    }

    fun setDiagnosticModeEnabled(enabled: Boolean) {
        updateSettingsAndApply { it.copy(diagnosticModeEnabled = enabled) }
        container.diagnosticLogger.setLoggingEnabled(enabled)
    }

    fun prepareDiagnosticExportPreview(onReady: (DiagnosticExportPreview) -> Unit) {
        viewModelScope.launch {
            val preview = withContext(Dispatchers.IO) { container.diagnosticExporter.preparePreview() }
            onReady(preview)
        }
    }

    fun exportDiagnosticReport(hostContext: Context, onResult: (String) -> Unit = {}) {
        viewModelScope.launch {
            val msg = when (val res = withContext(Dispatchers.IO) { container.diagnosticExporter.buildVerifiedZipReport() }) {
                is DiagnosticExportResult.Ready -> {
                    val ok = container.diagnosticExporter.launchShareIntent(hostContext, res)
                    if (ok) {
                        "Архив сформирован (${res.includedFiles.size} файлов). Выберите WhatsApp, Telegram или приложение для сохранения."
                    } else {
                        "Не найдено приложение для отправки ZIP-архива"
                    }
                }
                is DiagnosticExportResult.Failed -> res.reason
            }
            onResult(msg)
        }
    }

    fun saveDiagnosticZipToUri(destinationUri: Uri, onResult: (String) -> Unit = {}) {
        viewModelScope.launch {
            val msg = withContext(Dispatchers.IO) {
                when (val res = container.diagnosticExporter.buildVerifiedZipReport()) {
                    is DiagnosticExportResult.Ready -> {
                        try {
                            getApplication<Application>().contentResolver.openOutputStream(destinationUri)?.use { out ->
                                res.zipFile.inputStream().use { inp -> inp.copyTo(out) }
                            } ?: error("Не удалось открыть выбранный файл")
                            "Отчёт сохранён (${res.includedFiles.size} файлов, проверка приватности пройдена)."
                        } catch (err: Throwable) {
                            "Ошибка сохранения: ${err.localizedMessage ?: err.javaClass.simpleName}"
                        } finally {
                            runCatching { res.zipFile.delete() }
                        }
                    }
                    is DiagnosticExportResult.Failed -> res.reason
                }
            }
            onResult(msg)
        }
    }

    fun clearDiagnosticLogs() {
        container.diagnosticLogger.clearLogs()
    }

    fun confirmOverwritePairingAndStop() {
        viewModelScope.launch {
            clearPairLocalState()
            coordinator.confirmOverwritePairing()
        }
    }

    fun resetPairingAndRestartTor() {
        viewModelScope.launch {
            clearPairLocalState()
            coordinator.resetPairing()
        }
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
