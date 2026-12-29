package dev.together.p2p.ui

import dev.together.p2p.BuildConfig
import dev.together.p2p.PulseLogEntry
import dev.together.p2p.crypto.ClientAuthKeyPair
import dev.together.p2p.crypto.CryptoEngine
import dev.together.p2p.crypto.IdentityKeys
import dev.together.p2p.crypto.PairBundle
import dev.together.p2p.crypto.PairingCodec
import dev.together.p2p.crypto.SasVerifier
import dev.together.p2p.location.RomanticDaySummary
import dev.together.p2p.location.RomanticStatsCalculator
import dev.together.p2p.location.TrackingMode
import dev.together.p2p.map.HistoryOwnerFilter
import dev.together.p2p.map.MapProvider
import dev.together.p2p.map.TileFallbackAction
import dev.together.p2p.permissions.PermissionStatus
import dev.together.p2p.protocol.ActivityState
import dev.together.p2p.protocol.PeerMessage
import dev.together.p2p.protocol.PulseType
import dev.together.p2p.storage.AppDatabase
import dev.together.p2p.storage.AppSettings
import dev.together.p2p.storage.MovementPointEntity
import dev.together.p2p.storage.OutboxRepository
import dev.together.p2p.storage.PairConfig
import dev.together.p2p.storage.PartnerDao
import dev.together.p2p.storage.PartnerStateEntity
import dev.together.p2p.storage.SecurePrefsStore
import dev.together.p2p.storage.SelfProfile
import dev.together.p2p.storage.SharedPlaceEntity
import dev.together.p2p.storage.StoredMapProvider
import dev.together.p2p.tor.TorHttpProxyConfig
import dev.together.p2p.tor.TorStatus
import dev.together.p2p.updater.UpdateState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.security.SecureRandom

enum class AppDestination {
    WELCOME,
    DISCLOSURE,
    PERMISSIONS,
    PROFILE,
    PAIRING,
    MAIN_MAP,
    SETTINGS,
    DIAGNOSTIC,
}

enum class PairingStep {
    MUTUAL_EXCHANGE,
    SAS_VERIFY,
    PAIRED,
}

data class UiSettingsModel(
    val disclosureAccepted: Boolean = false,
    val mapProvider: MapProvider = MapProvider.MAPLIBRE_OPENFREEMAP_LIGHT,
    val tilesOverTor: Boolean = true,
    val customMapStyleUrl: String = "",
    val appSettings: AppSettings = AppSettings(),
) {
    val activeTrackingMode: TrackingMode
        get() = when {
            appSettings.isInvisiblePaused -> TrackingMode.PAUSED
            appSettings.liveModeEnabled -> TrackingMode.LIVE
            else -> TrackingMode.BALANCED_BACKGROUND
        }
}

data class AppUiState(
    val destination: AppDestination = AppDestination.WELCOME,
    val pairingStep: PairingStep = PairingStep.MUTUAL_EXCHANGE,
    val selfPairUri: String = "",
    val stableIdentityBadge: String = "—",
    val importedPartnerBundle: PairBundle? = null,
    val selfCodeShared: Boolean = false,
    val sasDigits: String? = null,
    val sasEmojis: List<String> = emptyList(),
    val pairingError: String? = null,
    val profile: SelfProfile = SelfProfile(),
    val settings: UiSettingsModel = UiSettingsModel(),
    val partnerState: PartnerStateEntity? = null,
    val selfLat: Double? = null,
    val selfLng: Double? = null,
    val selfAccuracy: Float = 20f,
    val torStatus: TorStatus = TorStatus.STOPPED,
    val torSocksPort: Int? = null,
    val torHttpProxyConfig: TorHttpProxyConfig? = null,
    val peerConnected: Boolean = false,
    val sessionFingerprint: String? = null,
    val sessionCreatedAtMs: Long? = null,
    val lastDialStatus: String? = null,
    val lastTorDiagnostic: String? = null,
    val pingStatusBanner: String? = null,
    val pendingGoogleMapsConsent: Boolean = false,
    val pendingOverwriteUri: String? = null,
    val torTileBlockedBanner: TileFallbackAction.ShowTorBlockedBanner? = null,
    val permissions: PermissionStatus = PermissionStatus(false, false, false, false, false, false),
    val updateState: UpdateState = UpdateState.Idle,
    val presenceOnline: Boolean = false,
    val presenceRttMs: Long? = null,
    val presenceMeasuredAtMs: Long? = null,
    val incomingLoveBanner: String? = null,
    val selfBatteryPct: Int? = null,
    val selfActivityState: ActivityState = ActivityState.STILL,
    val historyPoints: List<MovementPointEntity> = emptyList(),
    val historySummary: RomanticDaySummary = RomanticDaySummary(0, 0.0, 0.0),
    val historyFilter: HistoryOwnerFilter = HistoryOwnerFilter.BOTH,
    val historyWindowHours: Int = 24,
    val historyReplayProgress: Float? = null,
    val historyReplayPlaying: Boolean = false,
    val historyReplaySpeed: Float = 1f,
    val historyPlaybackSnapshot: List<MovementPointEntity>? = null,
    val historyExpanded: Boolean = false,
    val tileReloadTrigger: Int = 0,
    val sharedPlaces: List<SharedPlaceEntity> = emptyList(),
    val partnerSupportsV3: Boolean = false,
    val profileStatusMessage: String? = null,
    val profileStatusIsError: Boolean = false,
    val avatarProcessing: Boolean = false,
    val recentPulses: List<PulseLogEntry> = emptyList(),
    val offlineCacheStatus: String? = null,
    val offlineCacheProgress: Float? = null,
    val openHistoryRetentionPicker: Boolean = false,
) {
    val canFinalizeMutualExchange: Boolean
        get() = importedPartnerBundle != null && selfCodeShared
}

class AppStateCoordinator(
    private val prefsStore: SecurePrefsStore,
    private val outboxProvider: () -> OutboxRepository,
) {
    constructor(
        prefsStore: SecurePrefsStore,
        outboxRepository: OutboxRepository,
        @Suppress("UNUSED_PARAMETER") partnerDao: PartnerDao,
    ) : this(prefsStore, { outboxRepository })

    private val _state = MutableStateFlow(loadInitialState())
    val state: StateFlow<AppUiState> = _state.asStateFlow()

    private var pendingDerivedConfig: PairConfig? = null

    private fun loadInitialState(): AppUiState {
        val settings = prefsStore.loadSettings()
        val profile = prefsStore.loadProfile()
        val pair = prefsStore.loadPairConfig()
        val startDest = when {
            pair != null && pair.sasVerified -> AppDestination.MAIN_MAP
            !settings.disclosureAccepted -> AppDestination.WELCOME
            else -> AppDestination.PAIRING
        }
        val pairingStep = when {
            pair == null -> PairingStep.MUTUAL_EXCHANGE
            !pair.sasVerified -> PairingStep.SAS_VERIFY
            else -> PairingStep.PAIRED
        }
        return AppUiState(
            destination = startDest,
            pairingStep = pairingStep,
            sasDigits = pair?.let { SasVerifier.computeSasDigits(it.pairRootSecret) },
            sasEmojis = pair?.let { SasVerifier.computeSasEmojis(it.pairRootSecret) }.orEmpty(),
            profile = profile,
            settings = settings.toUiModel(),
        )
    }

    fun navigate(dest: AppDestination) {
        _state.update { it.copy(destination = dest) }
    }

    fun openSettingsHistoryRetention() {
        _state.update { it.copy(destination = AppDestination.SETTINGS, openHistoryRetentionPicker = true) }
    }

    fun consumeOpenHistoryRetentionPicker() {
        _state.update { it.copy(openHistoryRetentionPicker = false) }
    }

    fun ensureIdentityKeys(): Pair<IdentityKeys, ClientAuthKeyPair> {
        if (prefsStore.isVaultLoadFailed) {
            val fallbackId = CryptoEngine.generateIdentityKeys()
            val fallbackCa = CryptoEngine.generateClientAuthKeyPair()
            _state.update {
                it.copy(
                    selfPairUri = "",
                    pairingError = "Хранилище ключей Android Keystore недоступно — повторите попытку разблокировки",
                )
            }
            return fallbackId to fallbackCa
        }
        val existing = prefsStore.loadIdentityKeys()
        val pair = existing ?: (CryptoEngine.generateIdentityKeys() to CryptoEngine.generateClientAuthKeyPair()).also {
            if (!prefsStore.saveIdentityKeysSafely(it.first, it.second)) {
                _state.update { st ->
                    st.copy(
                        selfPairUri = "",
                        pairingError = "Не удалось сохранить ключи в Android Keystore",
                    )
                }
                return it
            }
        }
        val onion = CryptoEngine.ed25519SeedToTorV3Address(pair.first.ed25519PrivateSeed)
        val selfNonce = prefsStore.getOrCreatePendingSelfNonce()
        val bundle = PairBundle(
            version = PairingCodec.CURRENT_VERSION,
            identityX25519Pub = pair.first.x25519Public,
            identityEd25519Pub = pair.first.ed25519Public,
            clientAuthX25519Pub = pair.second.publicKey,
            onionAddress = onion,
            pairingNonce = selfNonce,
        )
        val badgeDigest = java.security.MessageDigest.getInstance("SHA-256").digest(pair.first.ed25519Public)
        val badge = badgeDigest.take(8).joinToString("") { "%02X".format(it) }.chunked(4).joinToString("-")
        _state.update { it.copy(selfPairUri = PairingCodec.encode(bundle), stableIdentityBadge = badge) }
        return pair
    }

    fun acceptProminentDisclosure() {
        val updated = prefsStore.loadSettings().copy(disclosureAccepted = true)
        if (!prefsStore.saveSettings(updated)) {
            _state.update { it.copy(pairingError = "Хранилище ключей недоступно") }
            return
        }
        _state.update { it.copy(settings = updated.toUiModel(), destination = AppDestination.PERMISSIONS) }
    }

    fun requestLocationPermissionIfAllowed(launchSystemDialog: () -> Unit): Boolean {
        if (!_state.value.settings.disclosureAccepted) {
            return false
        }
        launchSystemDialog()
        return true
    }

    fun updatePermissions(status: PermissionStatus) {
        _state.update { it.copy(permissions = status) }
    }

    fun saveProfile(name: String, avatarSha256: String?, avatarPath: String?, clearAvatar: Boolean = false) {
        val cleanName = name.trim().take(32)
        val profile = SelfProfile(
            displayName = cleanName.ifBlank { "Я" },
            avatarSha256 = if (clearAvatar) null else (avatarSha256 ?: _state.value.profile.avatarSha256),
            avatarPath = if (clearAvatar) null else (avatarPath ?: _state.value.profile.avatarPath),
        )
        if (!prefsStore.saveProfile(profile)) {
            _state.update {
                it.copy(
                    profileStatusMessage = "Хранилище заблокировано — профиль не сохранён",
                    profileStatusIsError = true,
                    avatarProcessing = false,
                )
            }
            return
        }
        _state.update { it.copy(profile = profile) }
    }

    fun importPartnerCode(raw: String) {
        val decoded = PairingCodec.decode(raw)
        if (decoded.isFailure) {
            _state.update { it.copy(pairingError = "Неверный или повреждённый код пары") }
            return
        }
        val bundle = decoded.getOrThrow()
        val (selfId, _) = ensureIdentityKeys()
        if (bundle.identityX25519Pub.contentEquals(selfId.x25519Public)) {
            _state.update { it.copy(pairingError = "Нельзя отсканировать свой собственный код") }
            return
        }
        _state.update { it.copy(importedPartnerBundle = bundle, pairingError = null) }
    }

    fun markSelfCodeShared() {
        _state.update { it.copy(selfCodeShared = true) }
    }

    fun finalizeMutualExchange() {
        val bundle = _state.value.importedPartnerBundle ?: return
        if (!_state.value.selfCodeShared) return
        if (prefsStore.isVaultLoadFailed) {
            _state.update { it.copy(pairingError = "Хранилище ключей недоступно — сопряжение невозможно") }
            return
        }
        val (selfId, selfCa) = ensureIdentityKeys()
        val selfNonce = prefsStore.getOrCreatePendingSelfNonce()
        val selfOnion = CryptoEngine.ed25519SeedToTorV3Address(selfId.ed25519PrivateSeed)
        val rootSecret = runCatching {
            require(bundle.version >= PairingCodec.CURRENT_VERSION) {
                "Outdated or downgraded pairing bundle version: ${bundle.version}"
            }
            CryptoEngine.derivePairRootSecretV2(
                selfX25519Priv = selfId.x25519Private,
                selfX25519Pub = selfId.x25519Public,
                partnerX25519Pub = bundle.identityX25519Pub,
                selfEd25519Pub = selfId.ed25519Public,
                partnerEd25519Pub = bundle.identityEd25519Pub,
                selfClientAuthPub = selfCa.publicKey,
                partnerClientAuthPub = bundle.clientAuthX25519Pub,
                selfOnionAddress = selfOnion,
                partnerOnionAddress = bundle.onionAddress,
                selfNonce = selfNonce,
                partnerNonce = bundle.pairingNonce,
            )
        }.getOrElse {
            _state.update { it.copy(pairingError = "Устаревший, пониженный или повреждённый код партнёра") }
            return
        }
        val roleTag = if (CryptoEngine.compareBytes(selfId.x25519Public, bundle.identityX25519Pub) < 0) {
            "roleA"
        } else {
            "roleB"
        }
        val cfg = PairConfig(
            partnerIdentityX25519Pub = bundle.identityX25519Pub,
            partnerIdentityEd25519Pub = bundle.identityEd25519Pub,
            partnerClientAuthX25519Pub = bundle.clientAuthX25519Pub,
            partnerOnionAddress = bundle.onionAddress,
            pairRootSecret = rootSecret,
            roleTag = roleTag,
            sasVerified = false,
        )
        pendingDerivedConfig = cfg
        prefsStore.savePairConfig(cfg)
        _state.update {
            it.copy(
                pairingStep = PairingStep.SAS_VERIFY,
                sasDigits = SasVerifier.computeSasDigits(rootSecret),
                sasEmojis = SasVerifier.computeSasEmojis(rootSecret),
                pairingError = null,
            )
        }
    }

    fun confirmSasMatch() {
        val cfg = (pendingDerivedConfig ?: prefsStore.loadPairConfig())?.copy(sasVerified = true) ?: return
        prefsStore.savePairConfig(cfg)
        prefsStore.clearPendingSelfNonce()
        pendingDerivedConfig = cfg
        val updatedSettings = prefsStore.loadSettings().copy(autostartEnabled = true)
        prefsStore.saveSettings(updatedSettings)
        _state.update {
            it.copy(
                pairingStep = PairingStep.PAIRED,
                destination = AppDestination.MAIN_MAP,
                settings = updatedSettings.toUiModel(),
            )
        }
    }

    fun resetPairing() {
        prefsStore.clearPairConfig()
        prefsStore.rotatePendingSelfNonce()
        updateAppSettings { cur ->
            cur.copy(
                isInvisiblePaused = false,
                invisibleUntilUtcMs = 0L,
                partnerSupportsV3 = false,
            )
        }
        pendingDerivedConfig = null
        _state.update {
            it.copy(
                pairingStep = PairingStep.MUTUAL_EXCHANGE,
                importedPartnerBundle = null,
                selfCodeShared = false,
                sasDigits = null,
                sasEmojis = emptyList(),
                pairingError = null,
                pingStatusBanner = null,
            )
        }
        ensureIdentityKeys()
    }

    fun requestOverwriteWithUri(rawUri: String) {
        _state.update { it.copy(pendingOverwriteUri = rawUri) }
    }

    fun confirmOverwritePairing() {
        val uri = _state.value.pendingOverwriteUri ?: return
        _state.update { it.copy(pendingOverwriteUri = null, destination = AppDestination.PAIRING) }
        resetPairing()
        importPartnerCode(uri)
    }

    fun dismissOverwritePairing() {
        _state.update { it.copy(pendingOverwriteUri = null) }
    }

    suspend fun onPingPartnerClicked(
        isPeerConnected: Boolean,
        sendNow: suspend (PeerMessage.PulsePacket) -> Boolean,
    ) {
        val pulse = PeerMessage.PulsePacket(
            seqId = prefsStore.nextSeqId(),
            pulseType = PulseType.PING_NOW,
            timestampUtcMs = System.currentTimeMillis(),
            protocolCaps = PeerMessage.CURRENT_PROTOCOL_CAPS,
        )
        outboxProvider().enqueuePulse(pulse)
        val deliveredImmediately = if (isPeerConnected) sendNow(pulse) else false
        val msg = if (deliveredImmediately) {
            "Запрос отправлен партнёру"
        } else {
            AppStrings.QUEUED_PING_BANNER
        }
        _state.update { it.copy(pingStatusBanner = msg) }
    }

    fun setTrackingMode(mode: TrackingMode, pauseDurationMs: Long? = null) {
        updateAppSettings { cur ->
            when (mode) {
                TrackingMode.LIVE -> cur.copy(liveModeEnabled = true, isInvisiblePaused = false, invisibleUntilUtcMs = 0L)
                TrackingMode.PAUSED -> {
                    val resumeAt = pauseDurationMs?.takeIf { it > 0L }?.let { System.currentTimeMillis() + it } ?: 0L
                    cur.copy(liveModeEnabled = false, isInvisiblePaused = true, invisibleUntilUtcMs = resumeAt)
                }
                TrackingMode.BALANCED_BACKGROUND -> cur.copy(liveModeEnabled = false, isInvisiblePaused = false, invisibleUntilUtcMs = 0L)
            }
        }
    }

    fun setProfileStatus(message: String?, isError: Boolean = false, processing: Boolean = false) {
        _state.update {
            it.copy(
                profileStatusMessage = message,
                profileStatusIsError = isError,
                avatarProcessing = processing,
            )
        }
    }

    fun setRecentPulses(entries: List<PulseLogEntry>) {
        _state.update { it.copy(recentPulses = entries) }
    }

    fun setOfflineCacheState(status: String?, progress: Float?) {
        _state.update { it.copy(offlineCacheStatus = status, offlineCacheProgress = progress) }
    }

    fun updatePresenceTelemetry(online: Boolean, rttMs: Long?, measuredAtMs: Long?) {
        _state.update {
            it.copy(
                presenceOnline = online,
                presenceRttMs = rttMs,
                presenceMeasuredAtMs = measuredAtMs,
            )
        }
    }

    fun updateSelfTelemetry(batteryPct: Int?, activityState: ActivityState) {
        _state.update { it.copy(selfBatteryPct = batteryPct, selfActivityState = activityState) }
    }

    fun updateIncomingLoveBanner(banner: String?) {
        _state.update { it.copy(incomingLoveBanner = banner) }
    }

    fun setHistoryPoints(
        points: List<MovementPointEntity>,
        summary: RomanticDaySummary = RomanticStatsCalculator.calculateSummary(points),
    ) {
        _state.update { it.copy(historyPoints = points, historySummary = summary) }
    }

    fun setHistoryFilter(filter: HistoryOwnerFilter) {
        _state.update {
            it.copy(
                historyFilter = filter,
                historyReplayProgress = null,
                historyReplayPlaying = false,
                historyPlaybackSnapshot = null,
            )
        }
    }

    fun setHistoryWindowHours(hours: Int) {
        _state.update {
            it.copy(
                historyWindowHours = hours,
                historyReplayProgress = null,
                historyReplayPlaying = false,
                historyPlaybackSnapshot = null,
            )
        }
    }

    fun setHistoryReplayProgress(progress: Float?) {
        _state.update { cur ->
            cur.copy(
                historyReplayProgress = progress,
                historyReplayPlaying = if (progress == null) false else cur.historyReplayPlaying,
                historyPlaybackSnapshot = if (progress == null) null else cur.historyPlaybackSnapshot,
            )
        }
    }

    fun setHistoryReplayPlayback(playing: Boolean, snapshot: List<MovementPointEntity>? = _state.value.historyPlaybackSnapshot) {
        _state.update {
            it.copy(
                historyReplayPlaying = playing,
                historyPlaybackSnapshot = if (playing) snapshot else null,
            )
        }
    }

    fun setHistoryReplaySpeed(speed: Float) {
        _state.update { it.copy(historyReplaySpeed = speed) }
    }

    fun setHistoryExpanded(expanded: Boolean) {
        _state.update { it.copy(historyExpanded = expanded) }
    }

    fun setSharedPlaces(places: List<SharedPlaceEntity>) {
        _state.update { it.copy(sharedPlaces = places) }
    }

    fun updatePartnerSupportsV3(supported: Boolean) {
        _state.update { it.copy(partnerSupportsV3 = supported) }
    }

    fun setRelationshipStartDate(epochDay: Long?) {
        updateAppSettings { cur -> cur.copy(relationshipStartEpochDay = epochDay) }
    }

    fun updateSelfMoodNote(emoji: String, text: String, ttlHours: Int = 8) {
        val now = System.currentTimeMillis()
        val cleanText = text.trim().take(64)
        val cleanEmoji = emoji.trim().take(8).ifBlank { if (cleanText.isNotBlank()) "💭" else "" }
        val expiresAt = if (cleanText.isBlank()) 0L else now + ttlHours.coerceIn(1, 24) * 3_600_000L
        updateAppSettings { cur ->
            cur.copy(
                selfMoodEmoji = cleanEmoji,
                selfMoodText = cleanText,
                selfMoodUpdatedAtUtcMs = now,
                selfMoodExpiresAtUtcMs = expiresAt,
            )
        }
    }

    fun clearSelfMoodNote() {
        updateAppSettings { cur ->
            cur.copy(
                selfMoodEmoji = "",
                selfMoodText = "",
                selfMoodUpdatedAtUtcMs = System.currentTimeMillis(),
                selfMoodExpiresAtUtcMs = 0L,
            )
        }
    }

    suspend fun onPulseClicked(
        isPeerConnected: Boolean,
        pulseType: PulseType,
        sendDirect: suspend (PeerMessage.PulsePacket) -> Boolean,
    ) {
        val supportsV3 = _state.value.partnerSupportsV3
        val effectiveType = if (pulseType.isV3Only && !supportsV3) {
            pulseType.toLegacyCompat()
        } else {
            pulseType
        }
        val pkt = PeerMessage.PulsePacket(
            seqId = prefsStore.nextSeqId(),
            pulseType = effectiveType,
            timestampUtcMs = System.currentTimeMillis(),
            protocolCaps = PeerMessage.CURRENT_PROTOCOL_CAPS,
        )
        outboxProvider().enqueuePulse(pkt)
        val sentNow = isPeerConnected && sendDirect(pkt)
        if (sentNow) {
            val downgradedSuffix = if (effectiveType != pulseType) " (совместимый режим)" else ""
            val msg = when (effectiveType) {
                PulseType.MISS_YOU -> "Отправлено партнёру: «Скучаю ❤️»$downgradedSuffix"
                PulseType.WAVE -> "Отправлено партнёру: «Привет 👋»$downgradedSuffix"
                PulseType.HUG -> "Отправлено партнёру: «Обнимаю 🫂»"
                PulseType.THINKING_OF_YOU -> "Отправлено партнёру: «Думаю о тебе ✨»"
                PulseType.GOOD_NIGHT -> "Отправлено партнёру: «Спокойной ночи 🌙»"
                else -> "Запрос геопозиции отправлен в реальном времени"
            }
            _state.update { it.copy(pingStatusBanner = msg) }
        } else {
            _state.update { it.copy(pingStatusBanner = AppStrings.QUEUED_PING_BANNER) }
        }
    }

    fun clearPingBanner() {
        _state.update { it.copy(pingStatusBanner = null) }
    }

    fun showStatusBanner(message: String) {
        _state.update { it.copy(pingStatusBanner = message) }
    }

    fun incrementTileReloadTrigger() {
        _state.update { it.copy(tileReloadTrigger = it.tileReloadTrigger + 1) }
    }

    fun syncExternalSettings(appSettings: AppSettings) {
        _state.update { it.copy(settings = appSettings.toUiModel()) }
    }

    fun onRequestMapProvider(provider: MapProvider) {
        if (provider == MapProvider.GOOGLE_MAPS && _state.value.settings.mapProvider != MapProvider.GOOGLE_MAPS) {
            _state.update { it.copy(pendingGoogleMapsConsent = true) }
            return
        }
        applyMapProvider(provider)
    }

    fun confirmGoogleMapsConsent() {
        _state.update { it.copy(pendingGoogleMapsConsent = false) }
        applyMapProvider(MapProvider.GOOGLE_MAPS)
    }

    fun dismissGoogleMapsConsent() {
        _state.update { it.copy(pendingGoogleMapsConsent = false) }
    }

    private fun applyMapProvider(provider: MapProvider) {
        val stored = when (provider) {
            MapProvider.MAPLIBRE_OPENFREEMAP_LIGHT -> StoredMapProvider.MAPLIBRE_OPENFREEMAP_LIGHT
            MapProvider.MAPLIBRE_OPENFREEMAP_DARK -> StoredMapProvider.MAPLIBRE_OPENFREEMAP_DARK
            MapProvider.MAPLIBRE_SATELLITE -> StoredMapProvider.MAPLIBRE_SATELLITE
            MapProvider.MAPLIBRE_CUSTOM -> StoredMapProvider.MAPLIBRE_CUSTOM
            MapProvider.GOOGLE_MAPS -> StoredMapProvider.GOOGLE_MAPS
        }
        updateAppSettings { it.copy(mapProvider = stored) }
    }

    fun updateAppSettings(transform: (AppSettings) -> AppSettings) {
        val next = transform(prefsStore.loadSettings())
        prefsStore.saveSettings(next)
        _state.update { cur ->
            cur.copy(
                settings = next.toUiModel(),
                torTileBlockedBanner = if (!next.tilesOverTor) null else cur.torTileBlockedBanner,
            )
        }
    }

    fun updateTorTileBlockedBanner(banner: TileFallbackAction.ShowTorBlockedBanner?) {
        _state.update { it.copy(torTileBlockedBanner = banner) }
    }

    fun updatePartnerState(entity: PartnerStateEntity?) {
        _state.update { it.copy(partnerState = entity) }
    }

    fun updateSelfLocation(lat: Double, lng: Double, accuracy: Float) {
        _state.update { it.copy(selfLat = lat, selfLng = lng, selfAccuracy = accuracy) }
    }

    fun updateChannelTelemetry(
        torStatus: TorStatus,
        socksPort: Int?,
        httpProxyConfig: TorHttpProxyConfig? = null,
        peerConnected: Boolean,
        fingerprint: String?,
        createdAtMs: Long?,
        lastDialStatus: String? = null,
        lastTorDiagnostic: String? = null,
    ) {
        _state.update {
            it.copy(
                torStatus = torStatus,
                torSocksPort = socksPort,
                torHttpProxyConfig = httpProxyConfig,
                peerConnected = peerConnected,
                sessionFingerprint = fingerprint,
                sessionCreatedAtMs = createdAtMs,
                lastDialStatus = lastDialStatus,
                lastTorDiagnostic = lastTorDiagnostic,
            )
        }
    }

    fun updateUpdaterState(updateState: UpdateState) {
        _state.update { it.copy(updateState = updateState) }
    }

    suspend fun wipeAll(db: AppDatabase?) {
        prefsStore.wipeAll(db)
        resetAfterWipe()
    }

    fun resetAfterWipe() {
        pendingDerivedConfig = null
        _state.value = AppUiState(destination = AppDestination.WELCOME)
    }

    private fun AppSettings.toUiModel(): UiSettingsModel = UiSettingsModel(
        disclosureAccepted = disclosureAccepted,
        mapProvider = when (mapProvider) {
            StoredMapProvider.MAPLIBRE_OPENFREEMAP_LIGHT -> MapProvider.MAPLIBRE_OPENFREEMAP_LIGHT
            StoredMapProvider.MAPLIBRE_OPENFREEMAP_DARK -> MapProvider.MAPLIBRE_OPENFREEMAP_DARK
            StoredMapProvider.MAPLIBRE_SATELLITE -> MapProvider.MAPLIBRE_SATELLITE
            StoredMapProvider.MAPLIBRE_CUSTOM -> MapProvider.MAPLIBRE_CUSTOM
            StoredMapProvider.GOOGLE_MAPS -> MapProvider.GOOGLE_MAPS
        },
        tilesOverTor = tilesOverTor,
        customMapStyleUrl = customMapStyleUrl,
        appSettings = this,
    )
}
