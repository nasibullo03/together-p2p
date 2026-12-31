package dev.together.p2p

import android.app.Application
import android.content.Context
import dev.together.p2p.crypto.KeyStoreWrapper
import dev.together.p2p.crypto.MasterCipher
import dev.together.p2p.diagnostics.DiagnosticComponent
import dev.together.p2p.diagnostics.DiagnosticEventId
import dev.together.p2p.diagnostics.DiagnosticLevel
import dev.together.p2p.diagnostics.DiagnosticLogger
import dev.together.p2p.diagnostics.DiagnosticReportExporter
import dev.together.p2p.diagnostics.DiagnosticResult
import dev.together.p2p.location.SharedPlaceMonitor
import dev.together.p2p.protocol.PeerMessage
import dev.together.p2p.protocol.PulseType
import dev.together.p2p.protocol.SharedPlacePayload
import dev.together.p2p.storage.AppDatabase
import dev.together.p2p.storage.OutboxRepository
import dev.together.p2p.storage.PartnerDao
import dev.together.p2p.storage.PartnerStateEntity
import dev.together.p2p.storage.SecurePrefsStore
import dev.together.p2p.storage.SharedPlaceDao
import dev.together.p2p.storage.SharedPlaceEntity
import dev.together.p2p.tor.PeerChannelManager
import dev.together.p2p.tor.TorStatus
import dev.together.p2p.tor.TorTransportManager
import dev.together.p2p.updater.AppUpdater
import dev.together.p2p.updater.AppUpdaterFactory
import dev.together.p2p.widget.TogetherWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock

enum class QuickPulseOutcome {
    SENT_NOW,
    QUEUED_OFFLINE,
    QUEUED_PAUSED,
    NOT_PAIRED,
}

data class PulseLogEntry(
    val pulseType: PulseType,
    val fromPartner: Boolean,
    val timestampUtcMs: Long,
)

class AppContainer internal constructor(
    private val application: Application,
    masterCipher: MasterCipher = KeyStoreWrapper(),
    private val dbFactory: ((Context, ByteArray) -> AppDatabase)? = null,
) {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val diagnosticLogger = DiagnosticLogger(application, appScope, initialEnabled = false)
    val diagnosticExporter = DiagnosticReportExporter(application, diagnosticLogger)
    val prefsStore = SecurePrefsStore(application, masterCipher, diagnosticLogger = diagnosticLogger)

    private val dbLock = Any()
    @Volatile private var _database: AppDatabase? = null
    private val dbGeneration = MutableStateFlow(0)

    val database: AppDatabase
        get() {
            var initialized = false
            val db = synchronized(dbLock) {
                check(!isWiping) { "Database unavailable during wipe" }
                val existing = _database
                if (existing != null) {
                    existing
                } else {
                    initialized = true
                    val pass = prefsStore.getOrCreateDbPassphrase()
                    val created = dbFactory?.invoke(application, pass)
                        ?: AppDatabase.createEncrypted(application, pass, diagnosticLogger)
                    created.also { _database = it }
                }
            }
            if (initialized) {
                dbGeneration.value = dbGeneration.value + 1
            }
            return db
        }

    fun notifyPairOrDatabaseReady() {
        dbGeneration.value = dbGeneration.value + 1
    }

    fun outboxRepository(): OutboxRepository = OutboxRepository(
        outboxDao = database.outboxDao(),
        checkpointDb = {
            runCatching {
                _database?.openHelper?.writableDatabase?.query("PRAGMA wal_checkpoint(TRUNCATE)")?.close()
            }
        },
    )

    fun partnerDao(): PartnerDao = database.partnerDao()

    fun sharedPlaceDao(): SharedPlaceDao = database.sharedPlaceDao()

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observePartnerState(): Flow<PartnerStateEntity?> = dbGeneration.flatMapLatest {
        if (isWiping || (prefsStore.loadPairConfig() == null && _database == null)) {
            flowOf(null)
        } else {
            database.partnerDao().observePartnerState()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeSharedPlaces(): Flow<List<SharedPlaceEntity>> = dbGeneration.flatMapLatest {
        if (isWiping || (prefsStore.loadPairConfig() == null && _database == null)) {
            flowOf(emptyList())
        } else {
            database.sharedPlaceDao().observeActive()
        }
    }

    val torManager = TorTransportManager(application, appScope, diagnosticLogger = diagnosticLogger)
    val updater: AppUpdater by lazy {
        AppUpdaterFactory.create(
            context = application,
            torProxyProvider = { torManager.httpProxyConfig.value },
            useTorProvider = { prefsStore.loadSettings().updatesOverTor },
            diagnosticLogger = diagnosticLogger,
        )
    }
    val wakeScheduler = dev.together.p2p.tor.WakeScheduler(application)
    val locationEngine = dev.together.p2p.location.SharedLocationEngine(application, diagnosticLogger = diagnosticLogger)
    val pulseNotifications = dev.together.p2p.location.PulseNotificationHelper(application)

    val peerChannelManager = PeerChannelManager(
        context = application,
        scope = appScope,
        prefsStore = prefsStore,
        outboxProvider = { outboxRepository() },
        partnerDaoProvider = { partnerDao() },
        torManager = torManager,
        diagnosticLogger = diagnosticLogger,
    )

    private val historySyncMutex = kotlinx.coroutines.sync.Mutex()
    private val wipeMutex = kotlinx.coroutines.sync.Mutex()
    @Volatile var isWiping: Boolean = false
        private set
    @Volatile var isUiInForeground: Boolean = false
    private val _incomingPulses = kotlinx.coroutines.flow.MutableSharedFlow<dev.together.p2p.protocol.PeerMessage.PulsePacket>(extraBufferCapacity = 16)
    val incomingPulses: kotlinx.coroutines.flow.SharedFlow<dev.together.p2p.protocol.PeerMessage.PulsePacket> = _incomingPulses
    private val _recentPulses = MutableStateFlow<List<PulseLogEntry>>(emptyList())
    val recentPulses: kotlinx.coroutines.flow.StateFlow<List<PulseLogEntry>> = _recentPulses

    fun recordPulseEvent(pulseType: PulseType, fromPartner: Boolean, timestampUtcMs: Long = System.currentTimeMillis()) {
        if (pulseType == PulseType.PING_NOW) return
        val entry = PulseLogEntry(pulseType = pulseType, fromPartner = fromPartner, timestampUtcMs = timestampUtcMs)
        _recentPulses.value = (listOf(entry) + _recentPulses.value).take(25)
    }

    @Volatile
    private var cachedHistoryRecorder: dev.together.p2p.storage.MovementHistoryRecorder? = null

    @Volatile
    private var cachedRecorderDb: AppDatabase? = null

    init {
        val initialSettings = prefsStore.loadSettings()
        diagnosticLogger.systemStateSupplier = { buildSafeSystemStateLines() }
        diagnosticLogger.setLoggingEnabled(initialSettings.diagnosticModeEnabled)
        diagnosticLogger.installUncaughtExceptionHandler()
        diagnosticLogger.updateStates(
            appState = "INITIALIZED",
            torState = torManager.status.value.name,
            keystoreVaultState = if (prefsStore.vaultErrorFlow.value == null) "KEYSTORE_OK" else "KEYSTORE_ERROR",
        )
        diagnosticLogger.record(
            level = DiagnosticLevel.INFO,
            component = DiagnosticComponent.APP,
            eventId = DiagnosticEventId.APP_STARTED,
            operation = "APP_CONTAINER_INIT",
            result = DiagnosticResult.SUCCESS,
            safeDetail = "version=${BuildConfig.VERSION_NAME}",
        )
        wirePeerChannelCallbacks()
        observeWidgetUpdates()
        observePartnerLowBattery()
    }

    private fun observePartnerLowBattery() {
        appScope.launch(Dispatchers.IO) {
            runCatching {
                observePartnerState().collect { p ->
                    if (!isWiping && p != null) {
                        pulseNotifications.checkAndNotifyLowBattery(
                            batteryPct = p.batteryPct,
                            isCharging = p.isCharging,
                            isPaused = p.isPaused,
                            partnerDisplayName = p.displayName,
                            settings = prefsStore.loadSettings(),
                        )
                    }
                }
            }
        }
    }

    @OptIn(kotlinx.coroutines.FlowPreview::class)
    private fun observeWidgetUpdates() {
        appScope.launch(Dispatchers.IO) {
            runCatching {
                combine(
                    observePartnerState(),
                    prefsStore.settingsFlow,
                    locationEngine.latestFix,
                    peerChannelManager.peerConnected,
                ) { _, _, _, _ -> Unit }
                    .debounce(250L)
                    .collect {
                        if (!isWiping) {
                            TogetherWidgetProvider.refreshAll(application)
                        }
                    }
            }
        }
    }

    suspend fun sendQuickLovePulseFromBackground(pulseType: PulseType): QuickPulseOutcome {
        val pair = prefsStore.loadPairConfig() ?: return QuickPulseOutcome.NOT_PAIRED
        if (!pair.sasVerified) return QuickPulseOutcome.NOT_PAIRED
        val settings = prefsStore.loadSettings()
        val pkt = PeerMessage.PulsePacket(
            seqId = prefsStore.nextSeqId(),
            pulseType = pulseType,
            timestampUtcMs = System.currentTimeMillis(),
            protocolCaps = PeerMessage.CURRENT_PROTOCOL_CAPS,
        )
        if (settings.isInvisiblePaused) {
            outboxRepository().enqueuePulse(pkt)
            recordPulseEvent(pulseType, fromPartner = false, timestampUtcMs = pkt.timestampUtcMs)
            return QuickPulseOutcome.QUEUED_PAUSED
        }
        peerChannelManager.startIfPaired()
        peerChannelManager.forceDialNow()
        recordPulseEvent(pulseType, fromPartner = false, timestampUtcMs = pkt.timestampUtcMs)
        return if (peerChannelManager.sendOrQueue(pkt)) {
            QuickPulseOutcome.SENT_NOW
        } else {
            QuickPulseOutcome.QUEUED_OFFLINE
        }
    }

    suspend fun syncSelfMoodNoteNow() {
        if (isWiping || prefsStore.loadPairConfig()?.sasVerified != true) return
        val s = prefsStore.loadSettings()
        val pkt = PeerMessage.MoodNotePacket(
            seqId = prefsStore.nextSeqId(),
            emoji = s.selfMoodEmoji.take(8),
            text = s.selfMoodText.take(64),
            updatedAtUtcMs = s.selfMoodUpdatedAtUtcMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
            expiresAtUtcMs = s.selfMoodExpiresAtUtcMs,
        )
        peerChannelManager.sendOrQueue(pkt)
    }

    suspend fun syncSharedPlacesNow() {
        if (isWiping || prefsStore.loadPairConfig()?.sasVerified != true) return
        val cutoff = System.currentTimeMillis() - 30L * 24L * 3_600_000L
        val prunedCount = runCatching { sharedPlaceDao().pruneOldTombstones(cutoff) }.getOrDefault(0)
        if (prunedCount > 0) {
            runCatching {
                _database?.openHelper?.writableDatabase?.query("PRAGMA wal_checkpoint(TRUNCATE)")?.close()
            }
        }
        val all = runCatching { sharedPlaceDao().listAllOnce() }.getOrElse { emptyList() }
        val pkt = PeerMessage.SharedPlaceSyncPacket(
            seqId = prefsStore.nextSeqId(),
            places = all.map {
                SharedPlacePayload(
                    placeId = it.placeId,
                    name = it.name,
                    emoji = it.emoji,
                    lat = it.lat,
                    lng = it.lng,
                    radiusMeters = it.radiusMeters,
                    updatedAtUtcMs = it.updatedAtUtcMs,
                    isDeleted = it.isDeleted,
                )
            },
            syncTimestampUtcMs = System.currentTimeMillis(),
        )
        peerChannelManager.sendOrQueue(pkt)
    }

    fun movementHistoryRecorder(): dev.together.p2p.storage.MovementHistoryRecorder = synchronized(dbLock) {
        val db = database
        val existing = cachedHistoryRecorder
        if (existing != null && cachedRecorderDb === db) return@synchronized existing
        val created = dev.together.p2p.storage.MovementHistoryRecorder(
            historyDao = db.movementHistoryDao(),
            syncDao = db.historySyncDao(),
            checkpointDb = {
                runCatching {
                    db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").close()
                }
            },
            vacuumDb = {
                runCatching {
                    db.openHelper.writableDatabase.execSQL("VACUUM")
                }
            },
        )
        cachedHistoryRecorder = created
        cachedRecorderDb = db
        created
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun observeMovementHistory(
        ownerFilter: String?,
        windowHours: Int,
    ): Flow<List<dev.together.p2p.storage.MovementPointEntity>> = dbGeneration.flatMapLatest {
        if (prefsStore.loadPairConfig() == null && _database == null) {
            return@flatMapLatest flowOf(emptyList())
        }
        val fromTs = System.currentTimeMillis() - windowHours.coerceIn(1, 24 * 30) * 3_600_000L
        if (isWiping) return@flatMapLatest flowOf(emptyList())
        val dao = database.movementHistoryDao()
        if (ownerFilter.isNullOrBlank()) {
            dao.observeRange(fromTsMs = fromTs, toTsMs = Long.MAX_VALUE)
        } else {
            dao.observeRangeForOwner(owner = ownerFilter, fromTsMs = fromTs, toTsMs = Long.MAX_VALUE)
        }
    }

    fun resumeFromTimedPauseIfDue(nowUtcMs: Long = System.currentTimeMillis()): Boolean {
        val settings = prefsStore.loadSettings()
        if (!settings.isInvisiblePaused || settings.invisibleUntilUtcMs <= 0L) return false
        if (nowUtcMs < settings.invisibleUntilUtcMs) return false
        val resumed = settings.copy(isInvisiblePaused = false, invisibleUntilUtcMs = 0L)
        if (runCatching { prefsStore.saveSettings(resumed) }.isFailure) {
            return false
        }
        wakeScheduler.cancelAutoResumePause()
        val pair = prefsStore.loadPairConfig()
        if (pair != null && pair.sasVerified) {
            val perms = dev.together.p2p.permissions.PermissionStateChecker.check(application)
            var startedOrForeground = isUiInForeground
            if (perms.fineLocation || perms.coarseLocation) {
                if (isUiInForeground || perms.backgroundLocation) {
                    val started = runCatching {
                        androidx.core.content.ContextCompat.startForegroundService(
                            application,
                            dev.together.p2p.location.LocationForegroundService.startIntent(application),
                        )
                    }
                    if (started.isSuccess) {
                        startedOrForeground = true
                    } else {
                        val err = started.exceptionOrNull()!!
                        diagnosticLogger.record(
                            level = DiagnosticLevel.WARN,
                            component = DiagnosticComponent.LOCATION,
                            eventId = DiagnosticEventId.FOREGROUND_SERVICE_ERROR,
                            operation = "AUTO_RESUME_TIMED_PAUSE",
                            result = DiagnosticResult.FAILURE,
                            errorCode = dev.together.p2p.diagnostics.DiagnosticPrivacyFilter.sanitizeToken(err.javaClass.simpleName),
                            safeDetail = dev.together.p2p.diagnostics.DiagnosticPrivacyFilter.sanitizeText(err.message.orEmpty()),
                        )
                        pulseNotifications.notifyTimedPauseExpired(resumed)
                    }
                } else {
                    diagnosticLogger.record(
                        level = DiagnosticLevel.INFO,
                        component = DiagnosticComponent.LOCATION,
                        eventId = DiagnosticEventId.FOREGROUND_SERVICE_ERROR,
                        operation = "AUTO_RESUME_NEEDS_FOREGROUND",
                        result = DiagnosticResult.SKIPPED,
                        safeDetail = "background_location_not_granted",
                    )
                    pulseNotifications.notifyTimedPauseExpired(resumed)
                }
            }
            if (startedOrForeground) {
                peerChannelManager.startIfPaired()
            }
            wakeScheduler.scheduleKeepalive()
        }
        return true
    }

    suspend fun onDozeKeepaliveTick() {
        resumeFromTimedPauseIfDue()
        val settings = prefsStore.loadSettings()
        val pair = prefsStore.loadPairConfig()
        if (settings.isInvisiblePaused || pair == null || !pair.sasVerified) {
            if (settings.isInvisiblePaused && settings.invisibleUntilUtcMs > 0L) {
                wakeScheduler.scheduleAutoResumePause(settings.invisibleUntilUtcMs)
            } else {
                wakeScheduler.cancelAll()
            }
            return
        }
        val perms = dev.together.p2p.permissions.PermissionStateChecker.check(application)
        if (!isUiInForeground && !perms.backgroundLocation) {
            wakeScheduler.scheduleKeepalive()
            return
        }
        if ((perms.fineLocation || perms.coarseLocation) &&
            !dev.together.p2p.location.LocationForegroundService.isRunning.get()
        ) {
            runCatching {
                androidx.core.content.ContextCompat.startForegroundService(
                    application,
                    dev.together.p2p.location.LocationForegroundService.startIntent(application),
                )
            }
        }
        peerChannelManager.startIfPaired()
        torManager.forceWakeActiveSignal()
        peerChannelManager.forceDialNow()
        wakeScheduler.scheduleKeepalive()
    }

    suspend fun syncPendingHistoryNow() {
        historySyncMutex.withLock {
            val settings = prefsStore.loadSettings()
            if (!settings.movementHistoryEnabled || !settings.historyShareWithPartner || settings.isInvisiblePaused) {
                return
            }
            if (!peerChannelManager.partnerSupportsV2.value) return
            val recorder = movementHistoryRecorder()
            val cursor = recorder.buildCursorForPartner(settings.historyRetentionHours)
            peerChannelManager.sendDirectControlPacket(cursor)
            var sentBatches = 0
            var lastBatch: PeerMessage.HistoryBatchPacket? = null
            while (sentBatches < 20) {
                val batch = recorder.buildNextPendingBatch(maxPoints = 120, afterBatch = lastBatch) ?: break
                val ok = peerChannelManager.sendDirectControlPacket(batch)
                if (!ok) break
                lastBatch = batch
                sentBatches++
                kotlinx.coroutines.delay(150L)
            }
        }
    }

    private fun wirePeerChannelCallbacks() {
        peerChannelManager.batterySnapshotProvider = {
            locationEngine.readBatterySnapshot().let { it.levelPct to it.isCharging }
        }
        peerChannelManager.activityStateProvider = {
            locationEngine.latestFix.value?.activityState ?: dev.together.p2p.protocol.ActivityState.STILL
        }
        val partnerDepartureGuard = dev.together.p2p.location.PlaceDepartureGuard()
        val evaluatePlaceWithGuard: suspend (Double, Double, Boolean, Float?, Long) -> PeerChannelManager.PartnerPlaceAssignment? = { lat, lng, isPaused, accMeters, tsUtcMs ->
            val prev = partnerDao().getPartnerState()
            val places = sharedPlaceDao().listActiveOnce()
            val rawEval = SharedPlaceMonitor.evaluatePartnerPlace(
                lat = lat,
                lng = lng,
                isPaused = isPaused,
                places = places,
                previousPlaceId = prev?.currentPlaceId,
                accuracyMeters = accMeters,
            )
            val res = partnerDepartureGuard.confirmEvaluation(
                eval = rawEval,
                lat = lat,
                lng = lng,
                accuracyMeters = accMeters,
                previousPlaceId = prev?.currentPlaceId,
                places = places,
                timestampUtcMs = tsUtcMs,
            )
            val settingsNow = prefsStore.loadSettings()
            if (res.newlyArrivedPlace != null && settingsNow.placeArrivalNotificationsEnabled) {
                pulseNotifications.notifyPartnerArrivedAtPlace(
                    placeName = res.newlyArrivedPlace.name,
                    placeEmoji = res.newlyArrivedPlace.emoji,
                    partnerDisplayName = prev?.displayName,
                    appLockEnabled = settingsNow.appLockEnabled,
                    settings = settingsNow,
                )
            }
            if (res.departedPlace != null && settingsNow.placeDepartureNotificationsEnabled) {
                pulseNotifications.notifyPartnerDepartedPlace(
                    placeName = res.departedPlace.name,
                    placeEmoji = res.departedPlace.emoji,
                    partnerDisplayName = prev?.displayName,
                    settings = settingsNow,
                )
            }
            PeerChannelManager.PartnerPlaceAssignment(
                placeId = res.currentPlace?.placeId,
                placeName = res.currentPlace?.name,
                placeEmoji = res.currentPlace?.emoji,
            )
        }
        peerChannelManager.evaluatePartnerPlaceDetailed = { lat, lng, isPaused, accMeters, tsUtcMs ->
            evaluatePlaceWithGuard(lat, lng, isPaused, accMeters, tsUtcMs)
        }
        peerChannelManager.evaluatePartnerPlace = { lat, lng, isPaused ->
            evaluatePlaceWithGuard(lat, lng, isPaused, null, System.currentTimeMillis())
        }
        peerChannelManager.onMoodNoteReceived = { note ->
            val now = System.currentTimeMillis()
            val safeUpdated = minOf(note.updatedAtUtcMs, now + 5 * 60_000L)
            val safeEmoji = sanitizeUserText(note.emoji, maxLen = 8)
            val safeText = sanitizeUserText(note.text, maxLen = 64)
            var updatedAny = false
            partnerDao().updateSafely { prev ->
                if (prev != null && safeUpdated < prev.moodUpdatedAtUtcMs) return@updateSafely null
                updatedAny = true
                val base = prev ?: PartnerStateEntity(
                    displayName = "Партнёр",
                    lat = null,
                    lng = null,
                    accuracyMeters = null,
                    batteryPct = null,
                    isCharging = false,
                    isPaused = false,
                    lastSeenUtcMs = now,
                    avatarSha256 = null,
                    avatarPath = null,
                )
                base.copy(
                    moodEmoji = safeEmoji.ifBlank { null },
                    moodText = safeText.ifBlank { null },
                    moodUpdatedAtUtcMs = safeUpdated,
                    moodExpiresAtUtcMs = note.expiresAtUtcMs,
                )
            }
            if (updatedAny) {
                TogetherWidgetProvider.refreshAll(application)
            }
        }
        peerChannelManager.onSharedPlaceSyncReceived = { sync ->
            val existingById = sharedPlaceDao().listAllOnce().associateBy { it.placeId }
            val merged = sync.places
                .asSequence()
                .take(MAX_SYNCED_PLACES)
                .filter {
                    it.lat.isFinite() &&
                        it.lng.isFinite() &&
                        it.lat in -90.0..90.0 &&
                        it.lng in -180.0..180.0 &&
                        it.radiusMeters.isFinite()
                }
                .mapNotNull { incoming ->
                    val safeId = sanitizeUserText(incoming.placeId, maxLen = 64)
                    if (safeId.isBlank()) return@mapNotNull null
                    val now = System.currentTimeMillis()
                    if (incoming.updatedAtUtcMs <= 0L) return@mapNotNull null
                    val boundedUpdatedAt = incoming.updatedAtUtcMs.coerceAtMost(now + 5 * 60_000L)
                    val cur = existingById[safeId]
                    if (cur == null || boundedUpdatedAt > cur.updatedAtUtcMs) {
                        SharedPlaceEntity(
                            placeId = safeId,
                            name = sanitizeUserText(incoming.name.trim(), maxLen = 32).ifBlank { "Место" },
                            emoji = sanitizeUserText(incoming.emoji.trim(), maxLen = 8).ifBlank { "📍" },
                            lat = incoming.lat,
                            lng = incoming.lng,
                            radiusMeters = incoming.radiusMeters.coerceIn(50f, 500f),
                            updatedAtUtcMs = boundedUpdatedAt,
                            isDeleted = incoming.isDeleted,
                        )
                    } else null
                }
                .toList()
            if (merged.isNotEmpty()) {
                sharedPlaceDao().upsertAll(merged)
                val active = sharedPlaceDao().listActiveOnce()
                partnerDao().updateSafely { prev ->
                    if (prev?.lat == null || prev.lng == null) return@updateSafely null
                    val eval = SharedPlaceMonitor.evaluatePartnerPlace(
                        lat = prev.lat,
                        lng = prev.lng,
                        isPaused = prev.isPaused,
                        places = active,
                        previousPlaceId = prev.currentPlaceId,
                        accuracyMeters = prev.accuracyMeters,
                    )
                    prev.copy(
                        currentPlaceId = eval.currentPlace?.placeId,
                        currentPlaceName = eval.currentPlace?.name,
                        currentPlaceEmoji = eval.currentPlace?.emoji,
                    )
                }
                TogetherWidgetProvider.refreshAll(application)
            }
        }
        peerChannelManager.onPulseReceived = { pulse ->
            recordPulseEvent(pulse.pulseType, fromPartner = true, timestampUtcMs = pulse.timestampUtcMs)
            _incomingPulses.tryEmit(pulse)
            appScope.launch(Dispatchers.IO) {
                val settings = prefsStore.loadSettings()
                val partnerName = runCatching { partnerDao().getPartnerState()?.displayName }.getOrNull()
                pulseNotifications.notifyIncomingPulse(
                    pulse = pulse,
                    partnerDisplayName = partnerName,
                    appLockEnabled = settings.appLockEnabled,
                    settings = settings,
                    appInForeground = isUiInForeground,
                )
            }
        }
        peerChannelManager.onHistoryMessageReceived = { msg ->
            handleHistoryProtocolMessage(msg)
        }
        peerChannelManager.onV2SessionReady = {
            appScope.launch {
                kotlinx.coroutines.delay(2_500L)
                syncPendingHistoryNow()
            }
        }
        peerChannelManager.onV3SessionReady = {
            appScope.launch(Dispatchers.IO) {
                val s = prefsStore.loadSettings()
                val now = System.currentTimeMillis()
                val hasActiveMood = s.selfMoodText.isNotBlank() && (s.selfMoodExpiresAtUtcMs == 0L || s.selfMoodExpiresAtUtcMs > now)
                val hasRecentClear = s.selfMoodText.isBlank() && s.selfMoodUpdatedAtUtcMs > 0L && (now - s.selfMoodUpdatedAtUtcMs) < 24 * 3_600_000L
                if (hasActiveMood || hasRecentClear) {
                    syncSelfMoodNoteNow()
                }
                if (sharedPlaceDao().listAllOnce().isNotEmpty()) {
                    syncSharedPlacesNow()
                }
            }
        }
    }

    private suspend fun handleHistoryProtocolMessage(msg: dev.together.p2p.protocol.PeerMessage) {
        val recorder = movementHistoryRecorder()
        val settings = prefsStore.loadSettings()
        when (msg) {
            is dev.together.p2p.protocol.PeerMessage.LocationPacket -> {
                if (settings.movementHistoryEnabled) {
                    recorder.recordPartnerLivePoint(msg, enabled = true)
                }
            }
            is dev.together.p2p.protocol.PeerMessage.HistorySyncCursor -> {
                recorder.onPartnerCursor(msg)
                syncPendingHistoryNow()
            }
            is dev.together.p2p.protocol.PeerMessage.HistoryBatchPacket -> {
                if (settings.movementHistoryEnabled) {
                    val ack = recorder.onPartnerHistoryBatch(msg)
                    peerChannelManager.sendDirectControlPacket(ack)
                }
            }
            is dev.together.p2p.protocol.PeerMessage.HistoryBatchAck -> {
                recorder.onHistoryBatchAck(msg)
                if (recorder.hasPendingSync()) {
                    appScope.launch { syncPendingHistoryNow() }
                }
            }
            else -> Unit
        }
    }

    fun reconfigureTorIfActive() {
        val st = torManager.status.value
        if (st == TorStatus.STOPPED || st == TorStatus.SLEEPING) return
        val (id, ca) = prefsStore.loadIdentityKeys() ?: return
        val pair = prefsStore.loadPairConfig() ?: return
        val settings = prefsStore.loadSettings()
        torManager.start(
            selfIdentity = id,
            selfClientAuth = ca,
            pairConfig = pair,
            onionRotationEnabled = settings.onionRotationEnabled,
            bridgeMode = settings.bridgeMode,
            customBridges = settings.customBridgeLines.lines(),
        )
    }

    suspend fun wipeAllData() = wipeMutex.withLock {
        isWiping = true
        try {
            wakeScheduler.cancelAll()
            pulseNotifications.resetAndCancelAll()
            locationEngine.reset()
            cachedHistoryRecorder = null
            cachedRecorderDb = null
            peerChannelManager.stopAll()
            _recentPulses.value = emptyList()
            val oldDb = synchronized(dbLock) {
                _database.also { _database = null }
            }
            prefsStore.wipeAll(oldDb, application)
            diagnosticLogger.clearLogs()
            diagnosticLogger.updateStates(
                appState = "INITIALIZED",
                torState = torManager.status.value.name,
                onionServiceState = "STOPPED",
                p2pState = "DISCONNECTED",
                cryptoSessionState = "IDLE",
                databaseState = "WIPED",
                keystoreVaultState = "KEYSTORE_NEW",
                locationState = "STOPPED",
            )
            dbGeneration.value = dbGeneration.value + 1
        } finally {
            isWiping = false
        }
    }

    fun clearRecentPulses() {
        _recentPulses.value = emptyList()
    }

    private fun buildSafeSystemStateLines(): String {
        val s = prefsStore.loadSettings()
        val perm = dev.together.p2p.permissions.PermissionStateChecker.check(application)
        val pairedVerified = prefsStore.loadPairConfig()?.sasVerified == true
        val trackingMode = when {
            s.isInvisiblePaused -> "PAUSED"
            s.liveModeEnabled -> "LIVE"
            else -> "BALANCED"
        }
        return buildString {
            appendLine("BuildFlavor=${if (BuildConfig.ENABLE_SELF_UPDATE) "github" else "play"}")
            appendLine("MapProvider=${s.mapProvider.name}")
            appendLine("BridgeMode=${s.bridgeMode.name}")
            appendLine("TrackingMode=$trackingMode")
            appendLine("PairedVerified=$pairedVerified")
            appendLine("FineLocationPerm=${perm.fineLocation}")
            appendLine("BgLocationPerm=${perm.backgroundLocation}")
            appendLine("NotificationsPerm=${perm.notifications}")
            appendLine("BatteryOptIgnored=${perm.batteryOptimizationIgnored}")
        }
    }

    private companion object {
        const val MAX_SYNCED_PLACES = 100
        private val CNTRL_REGEX = Regex("[\\p{Cntrl}&&[^\\n]]")

        fun sanitizeUserText(raw: String, maxLen: Int): String =
            raw.replace(CNTRL_REGEX, "").take(maxLen)
    }
}

class TogetherApp : Application() {
    @Volatile
    private var overrideContainer: AppContainer? = null

    val container: AppContainer by lazy {
        overrideContainer ?: AppContainer(this)
    }

    internal fun installTestContainer(testContainer: AppContainer) {
        overrideContainer = testContainer
    }

    companion object {
        fun from(context: Context): TogetherApp = context.applicationContext as TogetherApp
    }
}
