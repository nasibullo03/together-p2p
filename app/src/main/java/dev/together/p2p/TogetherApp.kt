package dev.together.p2p

import android.app.Application
import android.content.Context
import dev.together.p2p.crypto.KeyStoreWrapper
import dev.together.p2p.crypto.MasterCipher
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
import dev.together.p2p.updater.GitHubSelfUpdater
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

class AppContainer internal constructor(
    private val application: Application,
    masterCipher: MasterCipher = KeyStoreWrapper(),
    private val dbFactory: (Context, ByteArray) -> AppDatabase = { ctx, pass ->
        AppDatabase.createEncrypted(ctx, pass)
    },
) {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val prefsStore = SecurePrefsStore(application, masterCipher)

    private val dbLock = Any()
    @Volatile private var _database: AppDatabase? = null
    private val dbGeneration = MutableStateFlow(0)

    val database: AppDatabase
        get() {
            var initialized = false
            val db = synchronized(dbLock) {
                val existing = _database
                if (existing != null) {
                    existing
                } else {
                    initialized = true
                    dbFactory(application, prefsStore.getOrCreateDbPassphrase()).also {
                        _database = it
                    }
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

    fun outboxRepository(): OutboxRepository = OutboxRepository(database.outboxDao())

    fun partnerDao(): PartnerDao = database.partnerDao()

    fun sharedPlaceDao(): SharedPlaceDao = database.sharedPlaceDao()

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observePartnerState(): Flow<PartnerStateEntity?> = dbGeneration.flatMapLatest {
        if (prefsStore.loadPairConfig() == null && _database == null) {
            flowOf(null)
        } else {
            database.partnerDao().observePartnerState()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeSharedPlaces(): Flow<List<SharedPlaceEntity>> = dbGeneration.flatMapLatest {
        if (prefsStore.loadPairConfig() == null && _database == null) {
            flowOf(emptyList())
        } else {
            database.sharedPlaceDao().observeActive()
        }
    }

    val torManager = TorTransportManager(application, appScope)
    val updater: GitHubSelfUpdater by lazy { GitHubSelfUpdater(application) }
    val wakeScheduler = dev.together.p2p.tor.WakeScheduler(application)
    val locationEngine = dev.together.p2p.location.SharedLocationEngine(application)
    val pulseNotifications = dev.together.p2p.location.PulseNotificationHelper(application)

    val peerChannelManager = PeerChannelManager(
        context = application,
        scope = appScope,
        prefsStore = prefsStore,
        outboxProvider = { outboxRepository() },
        partnerDaoProvider = { partnerDao() },
        torManager = torManager,
    )

    private val historySyncMutex = kotlinx.coroutines.sync.Mutex()
    private val _incomingPulses = kotlinx.coroutines.flow.MutableSharedFlow<dev.together.p2p.protocol.PeerMessage.PulsePacket>(extraBufferCapacity = 16)
    val incomingPulses: kotlinx.coroutines.flow.SharedFlow<dev.together.p2p.protocol.PeerMessage.PulsePacket> = _incomingPulses

    @Volatile
    private var cachedHistoryRecorder: dev.together.p2p.storage.MovementHistoryRecorder? = null

    @Volatile
    private var cachedRecorderDb: AppDatabase? = null

    init {
        wirePeerChannelCallbacks()
        observeWidgetUpdates()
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
                        TogetherWidgetProvider.refreshAll(application)
                    }
            }
        }
    }

    suspend fun sendQuickLovePulseFromBackground(pulseType: PulseType): Boolean {
        val pair = prefsStore.loadPairConfig() ?: return false
        if (!pair.sasVerified) return false
        val settings = prefsStore.loadSettings()
        val pkt = PeerMessage.PulsePacket(
            seqId = prefsStore.nextSeqId(),
            pulseType = pulseType,
            timestampUtcMs = System.currentTimeMillis(),
            protocolCaps = PeerMessage.CAP_V2_FEATURES or PeerMessage.CAP_V3_ROMANTIC,
        )
        if (settings.isInvisiblePaused) {
            outboxRepository().enqueuePulse(pkt)
            return false
        }
        peerChannelManager.startIfPaired()
        peerChannelManager.forceDialNow()
        return peerChannelManager.sendOrQueue(pkt)
    }

    suspend fun syncSelfMoodNoteNow() {
        if (prefsStore.loadPairConfig()?.sasVerified != true) return
        val s = prefsStore.loadSettings()
        val pkt = PeerMessage.MoodNotePacket(
            seqId = prefsStore.nextSeqId(),
            emoji = s.selfMoodEmoji.take(8),
            text = s.selfMoodText.take(64),
            updatedAtUtcMs = s.selfMoodUpdatedAtUtcMs.coerceAtLeast(System.currentTimeMillis()),
            expiresAtUtcMs = s.selfMoodExpiresAtUtcMs,
        )
        peerChannelManager.sendOrQueue(pkt)
    }

    suspend fun syncSharedPlacesNow() {
        if (prefsStore.loadPairConfig()?.sasVerified != true) return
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
        val dao = database.movementHistoryDao()
        if (ownerFilter.isNullOrBlank()) {
            dao.observeRange(fromTsMs = fromTs, toTsMs = Long.MAX_VALUE)
        } else {
            dao.observeRangeForOwner(owner = ownerFilter, fromTsMs = fromTs, toTsMs = Long.MAX_VALUE)
        }
    }

    suspend fun onDozeKeepaliveTick() {
        val settings = prefsStore.loadSettings()
        val pair = prefsStore.loadPairConfig()
        if (settings.isInvisiblePaused || pair == null || !pair.sasVerified) {
            wakeScheduler.cancel()
            return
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
            var afterTsCursor: Long? = null
            while (sentBatches < 20) {
                val batch = recorder.buildNextPendingBatch(maxPoints = 120, minAfterTsMs = afterTsCursor) ?: break
                val ok = peerChannelManager.sendDirectControlPacket(batch)
                if (!ok) break
                afterTsCursor = batch.batchId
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
        peerChannelManager.evaluatePartnerPlace = { lat, lng, isPaused ->
            val prev = partnerDao().getPartnerState()
            val places = sharedPlaceDao().listActiveOnce()
            val res = SharedPlaceMonitor.evaluatePartnerPlace(
                lat = lat,
                lng = lng,
                isPaused = isPaused,
                places = places,
                previousPlaceId = prev?.currentPlaceId,
            )
            if (res.newlyArrivedPlace != null && prefsStore.loadSettings().placeArrivalNotificationsEnabled) {
                pulseNotifications.notifyPartnerArrivedAtPlace(
                    placeName = res.newlyArrivedPlace.name,
                    placeEmoji = res.newlyArrivedPlace.emoji,
                    partnerDisplayName = prev?.displayName,
                )
            }
            PeerChannelManager.PartnerPlaceAssignment(
                placeId = res.currentPlace?.placeId,
                placeName = res.currentPlace?.name,
                placeEmoji = res.currentPlace?.emoji,
            )
        }
        peerChannelManager.onMoodNoteReceived = { note ->
            val prev = partnerDao().getPartnerState()
            if (prev == null || note.updatedAtUtcMs >= prev.moodUpdatedAtUtcMs) {
                val base = prev ?: PartnerStateEntity(
                    displayName = "Партнёр",
                    lat = null,
                    lng = null,
                    accuracyMeters = null,
                    batteryPct = null,
                    isCharging = false,
                    isPaused = false,
                    lastSeenUtcMs = System.currentTimeMillis(),
                    avatarSha256 = null,
                    avatarPath = null,
                )
                partnerDao().upsert(
                    base.copy(
                        moodEmoji = note.emoji.take(8).ifBlank { null },
                        moodText = note.text.take(64).ifBlank { null },
                        moodUpdatedAtUtcMs = note.updatedAtUtcMs,
                        moodExpiresAtUtcMs = note.expiresAtUtcMs,
                    )
                )
                TogetherWidgetProvider.refreshAll(application)
            }
        }
        peerChannelManager.onSharedPlaceSyncReceived = { sync ->
            val existingById = sharedPlaceDao().listAllOnce().associateBy { it.placeId }
            val merged = sync.places.mapNotNull { incoming ->
                val cur = existingById[incoming.placeId]
                if (cur == null || incoming.updatedAtUtcMs > cur.updatedAtUtcMs) {
                    SharedPlaceEntity(
                        placeId = incoming.placeId.take(64),
                        name = incoming.name.trim().take(32).ifBlank { "Место" },
                        emoji = incoming.emoji.trim().take(8).ifBlank { "📍" },
                        lat = incoming.lat,
                        lng = incoming.lng,
                        radiusMeters = incoming.radiusMeters.coerceIn(50f, 500f),
                        updatedAtUtcMs = incoming.updatedAtUtcMs,
                        isDeleted = incoming.isDeleted,
                    )
                } else null
            }
            if (merged.isNotEmpty()) {
                sharedPlaceDao().upsertAll(merged)
                val prev = partnerDao().getPartnerState()
                if (prev?.lat != null && prev.lng != null) {
                    val active = sharedPlaceDao().listActiveOnce()
                    val eval = SharedPlaceMonitor.evaluatePartnerPlace(
                        lat = prev.lat,
                        lng = prev.lng,
                        isPaused = prev.isPaused,
                        places = active,
                        previousPlaceId = prev.currentPlaceId,
                    )
                    partnerDao().upsert(
                        prev.copy(
                            currentPlaceId = eval.currentPlace?.placeId,
                            currentPlaceName = eval.currentPlace?.name,
                            currentPlaceEmoji = eval.currentPlace?.emoji,
                        )
                    )
                }
                TogetherWidgetProvider.refreshAll(application)
            }
        }
        peerChannelManager.onPulseReceived = { pulse ->
            _incomingPulses.tryEmit(pulse)
            appScope.launch(Dispatchers.IO) {
                val partnerName = runCatching { partnerDao().getPartnerState()?.displayName }.getOrNull()
                pulseNotifications.notifyIncomingPulse(pulse, partnerName)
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
                if (s.selfMoodText.isNotBlank() && (s.selfMoodExpiresAtUtcMs == 0L || s.selfMoodExpiresAtUtcMs > now)) {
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

    suspend fun wipeAllData() {
        wakeScheduler.cancel()
        locationEngine.reset()
        cachedHistoryRecorder = null
        cachedRecorderDb = null
        peerChannelManager.stopAll()
        val oldDb = synchronized(dbLock) {
            _database.also { _database = null }
        }
        prefsStore.wipeAll(oldDb, application)
        dbGeneration.value = dbGeneration.value + 1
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
