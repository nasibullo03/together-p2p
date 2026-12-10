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

    val peerChannelManager = PeerChannelManager(
        context = application,
        scope = appScope,
        prefsStore = prefsStore,
        outboxProvider = { outboxRepository() },
        partnerDaoProvider = { partnerDao() },
        torManager = torManager,
    )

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
