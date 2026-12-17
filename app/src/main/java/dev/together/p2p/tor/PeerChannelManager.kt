package dev.together.p2p.tor

import android.content.Context
import android.util.Log
import dev.together.p2p.crypto.CryptoEngine
import dev.together.p2p.protocol.ActivityState
import dev.together.p2p.protocol.FrameCodec
import dev.together.p2p.protocol.NoiseSession
import dev.together.p2p.protocol.PeerMessage
import dev.together.p2p.protocol.PulseType
import dev.together.p2p.storage.AvatarProcessor
import dev.together.p2p.storage.OutboxRepository
import dev.together.p2p.storage.PartnerDao
import dev.together.p2p.storage.PartnerStateEntity
import dev.together.p2p.storage.SecurePrefsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class PresenceSnapshot(
    val isOnline: Boolean,
    val rttMs: Long,
    val responderTimestampMs: Long,
    val isPaused: Boolean,
    val measuredAtUtcMs: Long,
)

class PeerChannelManager(
    private val context: Context,
    private val scope: CoroutineScope,
    private val prefsStore: SecurePrefsStore,
    private val outboxProvider: () -> OutboxRepository,
    private val partnerDaoProvider: () -> PartnerDao,
    val torManager: TorTransportManager,
    private val dialRetryInitialDelayMs: Long = 3_000L,
    private val dialRetryMaxDelayMs: Long = 20_000L,
    private val dialOverride: (suspend (String) -> Socket)? = null,
) {
    constructor(
        context: Context,
        scope: CoroutineScope,
        prefsStore: SecurePrefsStore,
        outboxRepository: OutboxRepository,
        partnerDao: PartnerDao,
        torManager: TorTransportManager,
    ) : this(
        context = context,
        scope = scope,
        prefsStore = prefsStore,
        outboxProvider = { outboxRepository },
        partnerDaoProvider = { partnerDao },
        torManager = torManager,
    )

    private val sessionMutex = Mutex()
    private val writeMutex = Mutex()
    private val inboundSemaphore = Semaphore(MAX_CONCURRENT_INBOUND_HANDSHAKES)
    private val inFlightSentAtMs = ConcurrentHashMap<Long, Long>()
    private val forceDialRequested = AtomicBoolean(false)
    private val nextProbeCounter = AtomicLong(1L)
    private val dialGeneration = AtomicLong(0L)

    private var activeSocket: Socket? = null
    private var activeSession: NoiseSession? = null
    private var activeOutput: OutputStream? = null
    private var activeSessionIsOutbound = false
    private var activeSessionSupportsV2 = false
    private var activeSessionSupportsV3 = false
    private var v2ReadyFiredForSession = false
    private var v3ReadyFiredForSession = false
    private var collectorsJob: Job? = null
    private var inboundJob: Job? = null
    private var heartbeatJob: Job? = null
    private var outboundDialJob: Job? = null
    private var networkObserver: NetworkChangeObserver? = null
    private var startedPairSignature: String? = null
    @Volatile private var dutySleeping = false

    private val _sessionFingerprint = MutableStateFlow<String?>(null)
    val sessionFingerprint: StateFlow<String?> = _sessionFingerprint.asStateFlow()

    private val _sessionCreatedAtMs = MutableStateFlow<Long?>(null)
    val sessionCreatedAtMs: StateFlow<Long?> = _sessionCreatedAtMs.asStateFlow()

    private val _peerConnected = MutableStateFlow(false)
    val peerConnected: StateFlow<Boolean> = _peerConnected.asStateFlow()

    private val _partnerSupportsV2 = MutableStateFlow(false)
    val partnerSupportsV2: StateFlow<Boolean> = _partnerSupportsV2.asStateFlow()

    private val _partnerProtocolCaps = MutableStateFlow(0)
    val partnerProtocolCaps: StateFlow<Int> = _partnerProtocolCaps.asStateFlow()

    val partnerSupportsV3: Boolean
        get() = (_partnerProtocolCaps.value and PeerMessage.CAP_V3_ROMANTIC) != 0

    data class PartnerPlaceAssignment(
        val placeId: String?,
        val placeName: String?,
        val placeEmoji: String?,
    )

    private val _lastDialStatus = MutableStateFlow<String?>(null)
    val lastDialStatus: StateFlow<String?> = _lastDialStatus.asStateFlow()

    private val _presenceStatus = MutableStateFlow<PresenceSnapshot?>(null)
    val presenceStatus: StateFlow<PresenceSnapshot?> = _presenceStatus.asStateFlow()

    private val _incomingMessages = MutableSharedFlow<PeerMessage>(extraBufferCapacity = 32)
    val incomingMessages: SharedFlow<PeerMessage> = _incomingMessages.asSharedFlow()

    private val avatarChunks = mutableMapOf<String, MutableMap<Int, ByteArray>>()

    var onPingNowReceived: (() -> Unit)? = null
    var onPeerConnected: (() -> Unit)? = null
    var onPulseReceived: ((PeerMessage.PulsePacket) -> Unit)? = null
    var onMoodNoteReceived: (suspend (PeerMessage.MoodNotePacket) -> Unit)? = null
    var onSharedPlaceSyncReceived: (suspend (PeerMessage.SharedPlaceSyncPacket) -> Unit)? = null
    var evaluatePartnerPlace: (suspend (Double, Double, Boolean) -> PartnerPlaceAssignment?)? = null
    var onHistoryMessageReceived: (suspend (PeerMessage) -> Unit)? = null
    var onV2SessionReady: (suspend () -> Unit)? = null
    var onV3SessionReady: (suspend () -> Unit)? = null
    var batterySnapshotProvider: (() -> Pair<Int?, Boolean>)? = null
    var activityStateProvider: (() -> ActivityState)? = null

    fun startIfPaired() {
        val (id, ca) = prefsStore.loadIdentityKeys() ?: return
        val pair = prefsStore.loadPairConfig() ?: return
        if (!pair.sasVerified) return
        val settings = prefsStore.loadSettings()
        dutySleeping = false

        val nextSignature = "${id.ed25519PrivateSeed.contentHashCode()}|${pair.partnerOnionAddress}|" +
            "${settings.onionRotationEnabled}|${settings.bridgeMode.name}|${settings.customBridgeLines}"

        networkObserver = (networkObserver ?: NetworkChangeObserver(context, scope) {
            closeDeadSessionForNetworkSwitch()
            torManager.onNetworkChanged()
        }).also { it.start() }

        torManager.start(
            selfIdentity = id,
            selfClientAuth = ca,
            pairConfig = pair,
            onionRotationEnabled = settings.onionRotationEnabled,
            bridgeMode = settings.bridgeMode,
            customBridges = settings.customBridgeLines.lines(),
        )

        if (collectorsJob?.isActive == true && startedPairSignature == nextSignature) {
            if (!_peerConnected.value && isTorConnected(torManager.status.value)) {
                scheduleOutboundDial()
            }
            return
        }
        startedPairSignature = nextSignature

        collectorsJob?.cancel()
        val parent = SupervisorJob(scope.coroutineContext[Job])
        collectorsJob = parent
        val collectorScope = CoroutineScope(scope.coroutineContext + parent)

        collectorScope.launch(Dispatchers.IO) {
            torManager.incomingSockets.collect { sock ->
                if (!dutySleeping && inboundSemaphore.tryAcquire()) {
                    launch(Dispatchers.IO) {
                        try {
                            handleIncomingSocket(sock)
                        } finally {
                            inboundSemaphore.release()
                        }
                    }
                } else {
                    runCatching { sock.close() }
                }
            }
        }
        collectorScope.launch(Dispatchers.IO) {
            torManager.status.collect { st ->
                if (!dutySleeping && isTorConnected(st)) {
                    scheduleOutboundDial()
                }
            }
        }
    }

    fun stopAll() {
        dutySleeping = false
        startedPairSignature = null
        collectorsJob?.cancel()
        collectorsJob = null
        outboundDialJob?.cancel()
        heartbeatJob?.cancel()
        inboundJob?.cancel()
        networkObserver?.stop()
        closeActiveSessionObjects()
        _peerConnected.value = false
        _sessionFingerprint.value = null
        _sessionCreatedAtMs.value = null
        _lastDialStatus.value = null
        _presenceStatus.value = null
        torManager.stop()
    }

    fun nudgeDialIfNeeded() {
        if (dutySleeping || _peerConnected.value) return
        if (isTorConnected(torManager.status.value)) {
            if (outboundDialJob?.isActive != true) {
                scheduleOutboundDial()
            }
        } else {
            scope.launch(Dispatchers.IO) { torManager.forceWakeActiveSignal() }
        }
    }

    suspend fun forceDialNow() = withContext(Dispatchers.IO) {
        dutySleeping = false
        forceDialRequested.set(true)
        if (_peerConnected.value) return@withContext
        val st = torManager.status.value
        if (st == TorStatus.SLEEPING || st == TorStatus.STOPPED || st == TorStatus.ERROR) {
            torManager.wakeNetwork()
            return@withContext
        }
        torManager.forceWakeActiveSignal()
        if (isTorConnected(st)) {
            dialGeneration.incrementAndGet()
            outboundDialJob?.cancel()
            outboundDialJob = null
            scheduleOutboundDial()
        }
    }

    suspend fun probePartnerPresenceNow(probeIdOverride: Long? = null): Boolean = withContext(Dispatchers.IO) {
        if (dutySleeping) {
            forceDialNow()
            return@withContext false
        }
        val probeId = probeIdOverride ?: nextProbeCounter.getAndIncrement()
        val hasSession = sessionMutex.withLock { activeSession != null }
        if (!hasSession) {
            forceDialNow()
            return@withContext false
        }
        val probe = PeerMessage.PresenceProbePacket(
            probeId = probeId,
            timestampUtcMs = System.currentTimeMillis(),
        )
        sendDirectControlPacket(probe)
    }

    internal fun nudgeOutboundDialForTest() {
        forceDialRequested.set(true)
        scheduleOutboundDial(bypassTorStatusCheck = true)
    }

    private fun isTorConnected(st: TorStatus): Boolean =
        st == TorStatus.CONNECTED_DIRECT ||
            st == TorStatus.CONNECTED_SNOWFLAKE ||
            st == TorStatus.CONNECTED_OBFS4

    suspend fun sleepForDutyCycle() = withContext(Dispatchers.IO) {
        dutySleeping = true
        dialGeneration.incrementAndGet()
        outboundDialJob?.cancel()
        heartbeatJob?.cancel()
        inboundJob?.cancel()
        sessionMutex.withLock {
            closeActiveSessionObjects()
        }
        _presenceStatus.value = null
        _peerConnected.value = false
        torManager.sleepNetwork()
    }

    suspend fun wakeFromDutyCycle() = withContext(Dispatchers.IO) {
        dutySleeping = false
        torManager.wakeNetwork()
    }

    suspend fun sendOrQueue(message: PeerMessage): Boolean = withContext(Dispatchers.IO) {
        val outbox = outboxProvider()
        when (message) {
            is PeerMessage.LocationPacket -> outbox.enqueueLatestLocation(message)
            is PeerMessage.PulsePacket -> {
                val safePulse = if (message.pulseType.isV3Only && activeSessionSupportsV2 && !partnerSupportsV3) {
                    message.copy(pulseType = message.pulseType.toLegacyCompat())
                } else {
                    message
                }
                outbox.enqueuePulse(safePulse)
            }
            is PeerMessage.ProfilePacket -> outbox.enqueueProfile(message)
            is PeerMessage.MoodNotePacket -> outbox.replaceMoodNote(message)
            is PeerMessage.SharedPlaceSyncPacket -> outbox.replaceSharedPlacesSync(message)
            else -> Unit
        }
        flushOutboxNow()
    }

    suspend fun replaceAndSendProfile(packets: List<PeerMessage.ProfilePacket>): Boolean = withContext(Dispatchers.IO) {
        if (packets.isEmpty()) return@withContext false
        outboxProvider().replaceProfileBatch(packets)
        flushOutboxNow()
    }

    suspend fun sendDirectControlPacket(message: PeerMessage): Boolean = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            val (session, out) = sessionMutex.withLock { activeSession to activeOutput }
            if (session == null || out == null) return@withLock false
            runCatching {
                val frame = session.encryptMessage(message)
                FrameCodec.writeFrame(out, frame)
                true
            }.getOrElse { false }
        }
    }

    suspend fun flushOutboxNow(): Boolean = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            val (session, out) = sessionMutex.withLock {
                activeSession to activeOutput
            }
            if (session == null || out == null) return@withLock false
            val now = System.currentTimeMillis()
            val outbox = outboxProvider()
            outbox.purgeExpired(now)
            val pending = outbox.pendingMessages(now)
            var sent = 0
            for (item in pending) {
                val prevSentAt = inFlightSentAtMs[item.seqId]
                if (prevSentAt != null && now - prevSentAt < OUTBOX_RETRY_DEBOUNCE_MS) {
                    continue
                }
                // Protect unpatched pre-V3 peers from receiving V3-only CBOR packets
                val wireMessage = when (val m = item.message) {
                    is PeerMessage.MoodNotePacket,
                    is PeerMessage.SharedPlaceSyncPacket,
                    -> {
                        if (!activeSessionSupportsV3) continue
                        m
                    }
                    is PeerMessage.PulsePacket -> {
                        if (m.pulseType.isV3Only && !activeSessionSupportsV3) {
                            if (activeSessionSupportsV2) m.copy(pulseType = m.pulseType.toLegacyCompat()) else continue
                        } else {
                            m
                        }
                    }
                    else -> m
                }
                val ok = runCatching {
                    val frame = session.encryptMessage(wireMessage)
                    FrameCodec.writeFrame(out, frame)
                    true
                }.getOrDefault(false)
                if (ok) {
                    inFlightSentAtMs[item.seqId] = now
                    sent++
                } else {
                    break
                }
            }
            sent > 0
        }
    }

    internal suspend fun attachTestSession(socket: Socket, session: NoiseSession) {
        installTestSessionWithDirection(socket, session, isOutbound = true)
    }

    internal suspend fun installTestSessionWithDirection(
        socket: Socket,
        session: NoiseSession,
        isOutbound: Boolean,
    ) {
        val (id, _) = prefsStore.loadIdentityKeys() ?: run {
            dutySleeping = false
            sessionMutex.withLock {
                closeActiveSessionObjects()
                activeSocket = socket
                activeSession = session
                activeOutput = socket.getOutputStream()
                activeSessionIsOutbound = isOutbound
                activeSessionSupportsV2 = false
                activeSessionSupportsV3 = false
                _partnerSupportsV2.value = false
                _partnerProtocolCaps.value = 0
                v2ReadyFiredForSession = false
                v3ReadyFiredForSession = false
                inFlightSentAtMs.clear()
                _sessionFingerprint.value = session.keyFingerprint()
                _sessionCreatedAtMs.value = System.currentTimeMillis()
                _peerConnected.value = true
            }
            startReadLoop(socket, socket.getInputStream(), socket.getOutputStream(), session)
            return
        }
        val pair = prefsStore.loadPairConfig()
        val selfPrimary = pair?.let {
            ConnectionArbiter.shouldInitiatePrimary(id.x25519Public, it.partnerIdentityX25519Pub)
        } ?: true
        dutySleeping = false
        installSession(
            socket = socket,
            session = session,
            isOutbound = isOutbound,
            selfPrimary = selfPrimary,
            ephCreatedAt = System.currentTimeMillis(),
        )
    }

    private fun closeActiveSessionObjects() {
        runCatching { activeSession?.close() }
        runCatching { activeSocket?.close() }
        activeSession = null
        activeSocket = null
        activeOutput = null
        activeSessionIsOutbound = false
        activeSessionSupportsV2 = false
        activeSessionSupportsV3 = false
        _partnerSupportsV2.value = false
        _partnerProtocolCaps.value = 0
        v2ReadyFiredForSession = false
        v3ReadyFiredForSession = false
        inFlightSentAtMs.clear()
        _presenceStatus.value = null
    }

    private suspend fun closeDeadSessionForNetworkSwitch() {
        heartbeatJob?.cancel()
        sessionMutex.withLock {
            closeActiveSessionObjects()
            _peerConnected.value = false
        }
    }

    private fun scheduleOutboundDial(bypassTorStatusCheck: Boolean = false) {
        if (dutySleeping || _peerConnected.value) return
        if (outboundDialJob?.isActive == true) return
        val myGeneration = dialGeneration.incrementAndGet()
        outboundDialJob = scope.launch(Dispatchers.IO) {
            var backoffMs = dialRetryInitialDelayMs
            var attempt = 0
            while (isActive && dialGeneration.get() == myGeneration && !dutySleeping && !_peerConnected.value &&
                (bypassTorStatusCheck || isTorConnected(torManager.status.value))
            ) {
                attempt++
                torManager.ensureEpochUpToDate()
                val (id, _) = prefsStore.loadIdentityKeys() ?: return@launch
                val pair = prefsStore.loadPairConfig() ?: return@launch
                val settings = prefsStore.loadSettings()
                val selfPrimary = ConnectionArbiter.shouldInitiatePrimary(
                    id.x25519Public,
                    pair.partnerIdentityX25519Pub,
                )
                val forced = forceDialRequested.getAndSet(false)
                if (attempt == 1 && !forced && !selfPrimary && !bypassTorStatusCheck) {
                    delay(SECONDARY_INITIATOR_STAGGER_MS)
                    if (!isActive || dialGeneration.get() != myGeneration || dutySleeping || _peerConnected.value) return@launch
                }

                val plan = HiddenServicePlanner.plan(id, pair, settings.onionRotationEnabled)
                val targets = (plan.partnerAddresses + pair.partnerOnionAddress).distinct()

                for (addr in targets) {
                    if (!isActive || dialGeneration.get() != myGeneration || dutySleeping || _peerConnected.value) return@launch
                    _lastDialStatus.value = "Попытка #$attempt: подключение к партнёру…"
                    val socketResult = runCatching {
                        dialOverride?.invoke(addr) ?: torManager.dialPartner(addr)
                    }
                    val socket = socketResult.getOrElse { err ->
                        val reason = err.message ?: err.javaClass.simpleName
                        Log.w(TAG, "Outbound dial #$attempt to ${addr.take(6)}... failed: $reason")
                        _lastDialStatus.value = "Попытка #$attempt: $reason"
                        continue
                    }
                    if (!isActive || dialGeneration.get() != myGeneration || dutySleeping) {
                        runCatching { socket.close() }
                        return@launch
                    }
                    runCatching { socket.soTimeout = INBOUND_HANDSHAKE_TIMEOUT_MS }
                    val eph = CryptoEngine.generateEphemeralSessionKey()
                    val sessionResult = try {
                        runCatching {
                            NoiseSession.performInitiatorHandshake(
                                input = socket.getInputStream(),
                                output = socket.getOutputStream(),
                                selfIdentity = id,
                                partnerIdentityX25519Pub = pair.partnerIdentityX25519Pub,
                                pairRootSecret = pair.pairRootSecret,
                                ephemeralKey = eph,
                            )
                        }
                    } finally {
                        eph.zeroize()
                    }
                    val session = sessionResult.getOrNull()
                    if (session != null) {
                        if (!isActive || dialGeneration.get() != myGeneration || dutySleeping) {
                            runCatching { session.close() }
                            runCatching { socket.close() }
                            return@launch
                        }
                        runCatching { socket.soTimeout = TorTransportManager.SESSION_IDLE_READ_TIMEOUT_MS }
                        installSession(
                            socket = socket,
                            session = session,
                            isOutbound = true,
                            selfPrimary = selfPrimary,
                            ephCreatedAt = eph.createdAtUtcMs,
                        )
                        return@launch
                    } else {
                        val hsErr = sessionResult.exceptionOrNull()?.message ?: "handshake failed"
                        Log.w(TAG, "Noise initiator handshake #$attempt failed: $hsErr")
                        _lastDialStatus.value = "Попытка #$attempt: ошибка рукопожатия ($hsErr)"
                        runCatching { socket.close() }
                    }
                }

                if (!isActive || dutySleeping || _peerConnected.value) return@launch
                delay(backoffMs)
                backoffMs = (backoffMs * 2L).coerceAtMost(dialRetryMaxDelayMs)
            }
        }
    }

    private suspend fun handleIncomingSocket(socket: Socket) {
        val (id, _) = prefsStore.loadIdentityKeys() ?: run {
            runCatching { socket.close() }
            return
        }
        val pair = prefsStore.loadPairConfig() ?: run {
            runCatching { socket.close() }
            return
        }
        runCatching { socket.soTimeout = INBOUND_HANDSHAKE_TIMEOUT_MS }
        val eph = CryptoEngine.generateEphemeralSessionKey()
        val sessionResult = try {
            runCatching {
                NoiseSession.performResponderHandshake(
                    input = socket.getInputStream(),
                    output = socket.getOutputStream(),
                    selfIdentity = id,
                    partnerIdentityX25519Pub = pair.partnerIdentityX25519Pub,
                    pairRootSecret = pair.pairRootSecret,
                    ephemeralKey = eph,
                )
            }
        } finally {
            eph.zeroize()
        }
        val session = sessionResult.getOrNull()
        if (session == null) {
            val err = sessionResult.exceptionOrNull()?.message ?: "responder handshake failed"
            Log.w(TAG, "Incoming Noise handshake failed: $err")
            runCatching { socket.close() }
            return
        }
        runCatching { socket.soTimeout = TorTransportManager.SESSION_IDLE_READ_TIMEOUT_MS }

        val selfPrimary = ConnectionArbiter.shouldInitiatePrimary(
            id.x25519Public,
            pair.partnerIdentityX25519Pub,
        )
        installSession(socket, session, isOutbound = false, selfPrimary = selfPrimary, ephCreatedAt = eph.createdAtUtcMs)
    }

    private suspend fun installSession(
        socket: Socket,
        session: NoiseSession,
        isOutbound: Boolean,
        selfPrimary: Boolean,
        ephCreatedAt: Long,
    ) {
        val keepNew = sessionMutex.withLock {
            val hadExisting = activeSession != null
            if (!hadExisting) {
                activeSocket = socket
                activeSession = session
                activeOutput = socket.getOutputStream()
                activeSessionIsOutbound = isOutbound
                activeSessionSupportsV2 = false
                activeSessionSupportsV3 = false
                _partnerSupportsV2.value = false
                _partnerProtocolCaps.value = 0
                v2ReadyFiredForSession = false
                v3ReadyFiredForSession = false
                inFlightSentAtMs.clear()
                _sessionFingerprint.value = session.keyFingerprint()
                _sessionCreatedAtMs.value = ephCreatedAt
                _peerConnected.value = true
                _lastDialStatus.value = "P2P Noise-канал активен"
                true
            } else {
                val replaceWithNew = if (isOutbound == activeSessionIsOutbound) {
                    // Fresh reconnect along the same direction replaces stale/zombie socket cleanly.
                    true
                } else {
                    val action = ConnectionArbiter.resolveSimultaneousOpen(
                        hasInbound = true,
                        hasOutbound = true,
                        selfIsPrimaryInitiator = selfPrimary,
                    )
                    (isOutbound && action == ArbitrationAction.KEEP_OUTBOUND_CLOSE_INBOUND) ||
                        (!isOutbound && action == ArbitrationAction.KEEP_INBOUND_CLOSE_OUTBOUND)
                }
                if (replaceWithNew) {
                    closeActiveSessionObjects()
                    activeSocket = socket
                    activeSession = session
                    activeOutput = socket.getOutputStream()
                    activeSessionIsOutbound = isOutbound
                    _sessionFingerprint.value = session.keyFingerprint()
                    _sessionCreatedAtMs.value = ephCreatedAt
                    _peerConnected.value = true
                    _lastDialStatus.value = "P2P Noise-канал активен"
                    true
                } else {
                    false
                }
            }
        }

        if (!keepNew) {
            runCatching { session.close() }
            runCatching { socket.close() }
            return
        }

        if (!isOutbound) {
            outboundDialJob?.cancel()
        }
        startReadLoop(socket, socket.getInputStream(), socket.getOutputStream(), session)
        sendProfileManifestSilently()
        onPeerConnected?.invoke()
        flushOutboxNow()
    }

    private suspend fun sendProfileManifestSilently() {
        val profile = prefsStore.loadProfile()
        val manifest = PeerMessage.ProfilePacket(
            seqId = prefsStore.nextSeqId(),
            displayName = profile.displayName,
            avatarSha256 = profile.avatarSha256,
            chunkIndex = 0,
            totalChunks = 1,
            avatarChunk = ByteArray(0),
            protocolCaps = PeerMessage.CAP_V2_FEATURES or PeerMessage.CAP_V3_ROMANTIC,
        )
        sendDirectControlPacket(manifest)
    }

    private fun startHeartbeatLoop(session: NoiseSession) {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch(Dispatchers.IO) {
            while (isActive && !dutySleeping) {
                delay(HEARTBEAT_INTERVAL_MS)
                val stillActive = sessionMutex.withLock { activeSession === session }
                if (!stillActive) return@launch
                val sent = sendDirectControlPacket(
                    PeerMessage.HeartbeatPacket(
                        seqId = prefsStore.nextSeqId(),
                        timestampUtcMs = System.currentTimeMillis(),
                    )
                )
                if (!sent) {
                    runCatching { sessionMutex.withLock { if (activeSession === session) activeSocket?.close() } }
                    return@launch
                }
            }
        }
    }

    private fun startReadLoop(
        socket: Socket,
        input: InputStream,
        output: OutputStream,
        session: NoiseSession,
    ) {
        inboundJob?.cancel()
        inboundJob = scope.launch(Dispatchers.IO) {
            try {
                while (isActive) {
                    val frame = FrameCodec.readFrame(input)
                    val msg = try {
                        session.decryptMessage(frame)
                    } catch (se: SerializationException) {
                        Log.w(TAG, "Ignoring unsupported peer message subtype: ${se.message}")
                        continue
                    }
                    handleInboundMessage(msg, output, session)
                }
            } catch (t: Exception) {
                if (t !is CancellationException) {
                    Log.w(TAG, "Peer read loop ended: ${t.message}")
                }
            } finally {
                val wasActive = sessionMutex.withLock {
                    if (activeSession === session) {
                        heartbeatJob?.cancel()
                        closeActiveSessionObjects()
                        _peerConnected.value = false
                        _lastDialStatus.value = "Связь прервана, переподключение…"
                        true
                    } else {
                        false
                    }
                }
                if (!wasActive) {
                    runCatching { session.close() }
                    runCatching { socket.close() }
                }
                if (!dutySleeping && isActive && isTorConnected(torManager.status.value)) {
                    delay(2_000L)
                    if (!dutySleeping && !_peerConnected.value) {
                        scheduleOutboundDial()
                    }
                }
            }
        }
    }

    private suspend fun markPartnerCaps(session: NoiseSession, caps: Int) {
        val isV3 = (caps and PeerMessage.CAP_V3_ROMANTIC) != 0
        val (shouldStartHeartbeat, shouldNotifyV2, shouldNotifyV3) = sessionMutex.withLock {
            if (activeSession !== session) return@withLock Triple(false, false, false)
            val needHeartbeat = !activeSessionSupportsV2
            activeSessionSupportsV2 = true
            _partnerSupportsV2.value = true
            if (isV3) activeSessionSupportsV3 = true
            _partnerProtocolCaps.value = _partnerProtocolCaps.value or PeerMessage.CAP_V2_FEATURES or caps
            val notifyV2 = if (!v2ReadyFiredForSession) {
                v2ReadyFiredForSession = true
                true
            } else {
                false
            }
            val notifyV3 = if (activeSessionSupportsV3 && !v3ReadyFiredForSession) {
                v3ReadyFiredForSession = true
                true
            } else {
                false
            }
            Triple(needHeartbeat, notifyV2, notifyV3)
        }
        if (shouldStartHeartbeat) {
            startHeartbeatLoop(session)
        }
        if (shouldNotifyV2) {
            onV2SessionReady?.invoke()
        }
        if (shouldNotifyV3) {
            onV3SessionReady?.invoke()
            scope.launch(Dispatchers.IO) { flushOutboxNow() }
        }
    }

    private suspend fun markPartnerSupportsV2(session: NoiseSession) =
        markPartnerCaps(session, PeerMessage.CAP_V2_FEATURES)

    private suspend fun maybeRequestAvatarIfMismatch(partnerSha256: String?, session: NoiseSession) {
        val expectedSha = partnerSha256?.takeIf { it.isNotBlank() } ?: return
        val prev = partnerDaoProvider().getPartnerState()
        val existingPath = prev?.avatarPath
        val avatarMissing = existingPath.isNullOrBlank() || !File(existingPath).exists()
        if (prev?.avatarSha256 != expectedSha || avatarMissing) {
            val isV2 = sessionMutex.withLock { activeSession === session && activeSessionSupportsV2 }
            if (isV2) {
                sendDirectControlPacket(PeerMessage.ProfileRequestPacket(requestedSha256 = expectedSha))
            }
        }
    }

    private suspend fun sendFullAvatarChunksToPartner() {
        val profile = prefsStore.loadProfile()
        val avatarBytes = profile.avatarPath
            ?.let { path -> runCatching { File(path).takeIf { it.exists() }?.readBytes() }.getOrNull() }
            ?: ByteArray(0)
        val chunkSize = 12_288
        if (avatarBytes.isEmpty()) {
            val pkt = PeerMessage.ProfilePacket(
                seqId = prefsStore.nextSeqId(),
                displayName = profile.displayName,
                avatarSha256 = profile.avatarSha256,
                chunkIndex = 0,
                totalChunks = 1,
                avatarChunk = ByteArray(0),
                protocolCaps = PeerMessage.CAP_V2_FEATURES or PeerMessage.CAP_V3_ROMANTIC,
            )
            replaceAndSendProfile(listOf(pkt))
            return
        }
        val total = (avatarBytes.size + chunkSize - 1) / chunkSize
        val batch = (0 until total).map { i ->
            val start = i * chunkSize
            val end = minOf(start + chunkSize, avatarBytes.size)
            PeerMessage.ProfilePacket(
                seqId = prefsStore.nextSeqId(),
                displayName = profile.displayName,
                avatarSha256 = profile.avatarSha256,
                chunkIndex = i,
                totalChunks = total,
                avatarChunk = avatarBytes.copyOfRange(start, end),
                protocolCaps = PeerMessage.CAP_V2_FEATURES or PeerMessage.CAP_V3_ROMANTIC,
            )
        }
        replaceAndSendProfile(batch)
    }

    private suspend fun handleInboundMessage(
        msg: PeerMessage,
        output: OutputStream,
        session: NoiseSession,
    ) {
        _incomingMessages.tryEmit(msg)
        val outbox = outboxProvider()
        val partnerDao = partnerDaoProvider()
        when (msg) {
            is PeerMessage.AckPacket -> {
                inFlightSentAtMs.remove(msg.ackSeqId)
                outbox.markAcked(msg.ackSeqId)
            }
            is PeerMessage.HeartbeatPacket -> {
                markPartnerSupportsV2(session)
            }
            is PeerMessage.PresenceProbePacket -> {
                markPartnerSupportsV2(session)
                val profile = prefsStore.loadProfile()
                val settings = prefsStore.loadSettings()
                val (batPct, isChg) = batterySnapshotProvider?.invoke() ?: (null to false)
                val act = activityStateProvider?.invoke() ?: ActivityState.STILL
                val pong = PeerMessage.PresencePongPacket(
                    probeId = msg.probeId,
                    clientTimestampMs = msg.timestampUtcMs,
                    responderTimestampMs = System.currentTimeMillis(),
                    displayName = profile.displayName,
                    avatarSha256 = profile.avatarSha256,
                    batteryPct = if (settings.shareBatteryLevel) batPct else null,
                    isCharging = if (settings.shareBatteryLevel) isChg else false,
                    activityState = act,
                    isPaused = settings.isInvisiblePaused,
                )
                sendDirectControlPacket(pong)
            }
            is PeerMessage.PresencePongPacket -> {
                markPartnerSupportsV2(session)
                val now = System.currentTimeMillis()
                val rtt = (now - msg.clientTimestampMs).coerceAtLeast(0L)
                _presenceStatus.value = PresenceSnapshot(
                    isOnline = true,
                    rttMs = rtt,
                    responderTimestampMs = msg.responderTimestampMs,
                    isPaused = msg.isPaused,
                    measuredAtUtcMs = now,
                )
                val prev = partnerDao.getPartnerState()
                val updated = (prev ?: PartnerStateEntity(
                    displayName = "Партнёр",
                    lat = null,
                    lng = null,
                    accuracyMeters = null,
                    batteryPct = null,
                    isCharging = false,
                    isPaused = msg.isPaused,
                    lastSeenUtcMs = msg.responderTimestampMs,
                    avatarSha256 = null,
                    avatarPath = null,
                )).copy(
                    displayName = msg.displayName.ifBlank { prev?.displayName ?: "Партнёр" }.take(32),
                    batteryPct = msg.batteryPct ?: prev?.batteryPct,
                    isCharging = msg.isCharging,
                    isPaused = msg.isPaused,
                    lastSeenUtcMs = maxOf(prev?.lastSeenUtcMs ?: 0L, msg.responderTimestampMs),
                    activityState = msg.activityState.name,
                )
                partnerDao.upsert(updated)
                maybeRequestAvatarIfMismatch(msg.avatarSha256, session)
            }
            is PeerMessage.ProfileRequestPacket -> {
                markPartnerSupportsV2(session)
                sendFullAvatarChunksToPartner()
            }
            is PeerMessage.LocationPacket -> {
                if ((msg.protocolCaps and (PeerMessage.CAP_V2_FEATURES or PeerMessage.CAP_V3_ROMANTIC)) != 0) {
                    markPartnerCaps(session, msg.protocolCaps)
                }
                val prev = partnerDao.getPartnerState()
                val prevLocationTs = when {
                    prev == null -> 0L
                    prev.lastLocationUtcMs > 0L -> prev.lastLocationUtcMs
                    prev.lat != null -> prev.lastSeenUtcMs
                    else -> 0L
                }
                val isNewer = prev == null || msg.timestampUtcMs >= prevLocationTs
                if (isNewer) {
                    val nextLat = if (msg.isPaused) prev?.lat else msg.lat
                    val nextLng = if (msg.isPaused) prev?.lng else msg.lng
                    val placeAssignment = if (nextLat != null && nextLng != null) {
                        evaluatePartnerPlace?.invoke(nextLat, nextLng, msg.isPaused)
                    } else null
                    val base = prev ?: PartnerStateEntity(
                        displayName = "Партнёр",
                        lat = null,
                        lng = null,
                        accuracyMeters = null,
                        batteryPct = null,
                        isCharging = false,
                        isPaused = msg.isPaused,
                        lastSeenUtcMs = msg.timestampUtcMs,
                        avatarSha256 = null,
                        avatarPath = null,
                    )
                    partnerDao.upsert(
                        base.copy(
                            lat = nextLat,
                            lng = nextLng,
                            accuracyMeters = if (msg.isPaused) prev?.accuracyMeters else msg.accuracyMeters,
                            batteryPct = msg.batteryPct,
                            isCharging = msg.isCharging,
                            isPaused = msg.isPaused,
                            lastSeenUtcMs = maxOf(prev?.lastSeenUtcMs ?: 0L, msg.timestampUtcMs),
                            speedMps = if (msg.isPaused) 0f else msg.speedMps,
                            bearingDeg = if (msg.isPaused) (prev?.bearingDeg ?: 0f) else msg.bearing,
                            activityState = if (msg.isPaused) ActivityState.STILL.name else msg.activityState.name,
                            lastLocationUtcMs = msg.timestampUtcMs,
                            currentPlaceId = placeAssignment?.placeId ?: if (msg.isPaused) null else base.currentPlaceId,
                            currentPlaceName = placeAssignment?.placeName ?: if (msg.isPaused) null else base.currentPlaceName,
                            currentPlaceEmoji = placeAssignment?.placeEmoji ?: if (msg.isPaused) null else base.currentPlaceEmoji,
                        )
                    )
                }
                onHistoryMessageReceived?.invoke(msg)
                sendAck(output, session, msg.seqId)
            }
            is PeerMessage.ProfilePacket -> {
                if ((msg.protocolCaps and (PeerMessage.CAP_V2_FEATURES or PeerMessage.CAP_V3_ROMANTIC)) != 0) {
                    markPartnerCaps(session, msg.protocolCaps)
                }
                val prev = partnerDao.getPartnerState()
                var savedAvatarPath = prev?.avatarPath
                var verifiedSha = prev?.avatarSha256
                val sha = msg.avatarSha256
                if (sha == null && msg.avatarChunk.isEmpty() && msg.totalChunks == 1) {
                    savedAvatarPath?.let { runCatching { File(it).delete() } }
                    savedAvatarPath = null
                    verifiedSha = null
                } else if (sha != null && msg.avatarChunk.isNotEmpty() &&
                    msg.totalChunks in 1..32 &&
                    msg.chunkIndex in 0 until msg.totalChunks &&
                    msg.avatarChunk.size <= 32_768
                ) {
                    if (avatarChunks.size > 4 && !avatarChunks.containsKey(sha)) {
                        avatarChunks.clear()
                    }
                    val bucket = avatarChunks.getOrPut(sha) { mutableMapOf() }
                    bucket[msg.chunkIndex] = msg.avatarChunk
                    if (bucket.size == msg.totalChunks) {
                        val totalBytes = bucket.values.sumOf { it.size }
                        if (totalBytes in 1..262_144) {
                            val combined = ByteArray(totalBytes)
                            var offset = 0
                            for (i in 0 until msg.totalChunks) {
                                val chunk = bucket[i] ?: ByteArray(0)
                                System.arraycopy(chunk, 0, combined, offset, chunk.size)
                                offset += chunk.size
                            }
                            if (AvatarProcessor.verifySha256(combined, sha) &&
                                AvatarProcessor.isDecodableImage(combined)
                            ) {
                                val file = File(context.filesDir, "partner_avatar.webp")
                                file.writeBytes(combined)
                                savedAvatarPath = file.absolutePath
                                verifiedSha = sha
                            }
                        }
                        avatarChunks.remove(sha)
                    }
                }
                val base = prev ?: PartnerStateEntity(
                    displayName = msg.displayName.take(32),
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
                partnerDao.upsert(
                    base.copy(
                        displayName = msg.displayName.take(32),
                        avatarSha256 = verifiedSha,
                        avatarPath = savedAvatarPath,
                    )
                )
                if (msg.avatarChunk.isEmpty()) {
                    maybeRequestAvatarIfMismatch(msg.avatarSha256, session)
                }
                if (msg.seqId > 0L) {
                    sendAck(output, session, msg.seqId)
                }
            }
            is PeerMessage.PulsePacket -> {
                if ((msg.protocolCaps and (PeerMessage.CAP_V2_FEATURES or PeerMessage.CAP_V3_ROMANTIC)) != 0) {
                    markPartnerCaps(session, msg.protocolCaps)
                }
                if (msg.pulseType == PulseType.PING_NOW) {
                    onPingNowReceived?.invoke()
                }
                onPulseReceived?.invoke(msg)
                sendAck(output, session, msg.seqId)
            }
            is PeerMessage.MoodNotePacket -> {
                markPartnerCaps(session, msg.protocolCaps)
                onMoodNoteReceived?.invoke(msg)
                sendAck(output, session, msg.seqId)
            }
            is PeerMessage.SharedPlaceSyncPacket -> {
                markPartnerCaps(session, msg.protocolCaps)
                onSharedPlaceSyncReceived?.invoke(msg)
                sendAck(output, session, msg.seqId)
            }
            is PeerMessage.HistorySyncCursor,
            is PeerMessage.HistoryBatchPacket,
            is PeerMessage.HistoryBatchAck,
            -> {
                markPartnerSupportsV2(session)
                onHistoryMessageReceived?.invoke(msg)
            }
            is PeerMessage.HandshakeAuth -> Unit
        }
    }

    private suspend fun sendAck(output: OutputStream, session: NoiseSession, seqId: Long) {
        writeMutex.withLock {
            runCatching {
                val frame = session.encryptMessage(PeerMessage.AckPacket(seqId))
                FrameCodec.writeFrame(output, frame)
            }
        }
    }

    companion object {
        private const val TAG = "PeerChannelManager"
        private const val MAX_CONCURRENT_INBOUND_HANDSHAKES = 4
        const val INBOUND_HANDSHAKE_TIMEOUT_MS = 20_000
        const val HEARTBEAT_INTERVAL_MS = 40_000L
        const val OUTBOX_RETRY_DEBOUNCE_MS = 10_000L
        const val SECONDARY_INITIATOR_STAGGER_MS = 2_000L
    }
}
