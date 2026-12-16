package dev.together.p2p

import android.app.Application
import android.content.Context
import dev.together.p2p.crypto.KeyStoreWrapper
import dev.together.p2p.crypto.MasterCipher
import dev.together.p2p.storage.AppDatabase
import dev.together.p2p.storage.OutboxRepository
import dev.together.p2p.storage.PartnerDao
import dev.together.p2p.storage.PartnerStateEntity
import dev.together.p2p.storage.SecurePrefsStore
import dev.together.p2p.tor.PeerChannelManager
import dev.together.p2p.tor.TorStatus
import dev.together.p2p.tor.TorTransportManager
import dev.together.p2p.updater.GitHubSelfUpdater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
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
        get() = synchronized(dbLock) {
            val existing = _database
            if (existing != null) {
                existing
            } else {
                dbFactory(application, prefsStore.getOrCreateDbPassphrase()).also {
                    _database = it
                }
            }
        }

    fun outboxRepository(): OutboxRepository = OutboxRepository(database.outboxDao())

    fun partnerDao(): PartnerDao = database.partnerDao()

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observePartnerState(): Flow<PartnerStateEntity?> = dbGeneration.flatMapLatest {
        if (prefsStore.loadPairConfig() == null && _database == null) {
            flowOf(null)
        } else {
            database.partnerDao().observePartnerState()
        }
    }

    val torManager = TorTransportManager(application, appScope)
    val updater = GitHubSelfUpdater(application)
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

    fun onDozeKeepaliveTick() {
        val settings = prefsStore.loadSettings()
        if (settings.isInvisiblePaused || prefsStore.loadPairConfig() == null) {
            wakeScheduler.cancel()
            return
        }
        appScope.launch {
            torManager.forceWakeActiveSignal()
            peerChannelManager.forceDialNow()
        }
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
            while (sentBatches < 20) {
                val batch = recorder.buildNextPendingBatch(maxPoints = 120) ?: break
                val ok = peerChannelManager.sendDirectControlPacket(batch)
                if (!ok) break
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
