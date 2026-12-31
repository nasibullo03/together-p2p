package dev.together.p2p.tor

import android.content.Context
import android.util.Log
import dev.together.p2p.crypto.CryptoEngine
import dev.together.p2p.diagnostics.DiagnosticComponent
import dev.together.p2p.diagnostics.DiagnosticEventId
import dev.together.p2p.diagnostics.DiagnosticLevel
import dev.together.p2p.diagnostics.DiagnosticLogger
import dev.together.p2p.diagnostics.DiagnosticPrivacyFilter
import dev.together.p2p.diagnostics.DiagnosticResult
import dev.together.p2p.location.LocationArbitrator
import dev.together.p2p.location.RawLocationSample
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
    private val diagnosticLogger: DiagnosticLogger? = null,
) {
    constructor(
        context: Context,
        scope: CoroutineScope,
        prefsStore: SecurePrefsStore,
        outboxRepository: OutboxRepository,
        partnerDao: PartnerDao,
        torManager: TorTransportManager,
        diagnosticLogger: DiagnosticLogger? = null,
    ) : this(
        context = context,
        scope = scope,
        prefsStore = prefsStore,
        outboxProvider = { outboxRepository },
        partnerDaoProvider = { partnerDao },
        torManager = torManager,
        diagnosticLogger = diagnosticLogger,
    )

    private val sessionLock = Any()
    private val writeMutex = Mutex()
    private val inboundSemaphore = Semaphore(MAX_CONCURRENT_INBOUND_HANDSHAKES)
    private val inFlightSentAtMs = ConcurrentHashMap<Long, Long>()
    private val pendingProbeTimestamps = ConcurrentHashMap<Long, Long>()
    private val forceDialRequested = AtomicBoolean(false)
    private val nextProbeCounter = AtomicLong(1L)
    private val dialGeneration = AtomicLong(0L)
    private val sessionGeneration = AtomicLong(0L)

    private var activeSocket: Socket? = null
    @Volatile private var activeHandshakeSocket: Socket? = null
    private var activeSession: NoiseSession? = null
    private var activeSessionGen: Long = 0L
    private val historyDispatchChannel = kotlinx.coroutines.channels.Channel<PeerMessage>(kotlinx.coroutines.channels.Channel.UNLIMITED)
    private var historyDispatchJob: Job? = null
    private var activeOutput: OutputStream? = null
    private var activeSessionIsOutbound = false
    private var activeSessionSupportsV2 = false
    private var activeSessionSupportsV3 = false
    private var activeSessionSupportsV4Rekey = false
    private var lastRekeyAtMs = 0L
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
    private val partnerLocationArbitrator = LocationArbitrator()

    var onPingNowReceived: (() -> Unit)? = null
    var onPeerConnected: (() -> Unit)? = null
    var onPulseReceived: ((PeerMessage.PulsePacket) -> Unit)? = null
    var onMoodNoteReceived: (suspend (PeerMessage.MoodNotePacket) -> Unit)? = null
    var onSharedPlaceSyncReceived: (suspend (PeerMessage.SharedPlaceSyncPacket) -> Unit)? = null
    var evaluatePartnerPlace: (suspend (Double, Double, Boolean) -> PartnerPlaceAssignment?)? = null
    var evaluatePartnerPlaceDetailed: (suspend (lat: Double, lng: Double, isPaused: Boolean, accuracyMeters: Float, timestampUtcMs: Long) -> PartnerPlaceAssignment?)? = null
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
        pairActive = true

        val nextSignature = "${id.ed25519PrivateSeed.contentHashCode()}|${pair.partnerOnionAddress}|" +
            "${settings.onionRotationEnabled}|${settings.bridgeMode.name}|${settings.customBridgeLines}"

        networkObserver = (networkObserver ?: NetworkChangeObserver(
            context = context,
            scope = scope,
            onNetworkChanged = {
                closeDeadSessionForNetworkSwitch()
                torManager.onNetworkChanged()
            },
            diagnosticLogger = diagnosticLogger,
        )).also { it.start() }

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

        ensureHistoryDispatcherStarted()
        collectorsJob?.cancel()
        val parent = SupervisorJob(scope.coroutineContext[Job])
        collectorsJob = parent
        val collectorScope = CoroutineScope(scope.coroutineContext + parent)

        collectorScope.launch(Dispatchers.IO) {
            torManager.incomingSockets.collect { sock ->
                if (!dutySleeping && inboundSemaphore.tryAcquire()) {
                    try {
                        launch(Dispatchers.IO) {
                            try {
                                handleIncomingSocket(sock)
                            } finally {
                                inboundSemaphore.release()
                            }
                        }
                    } catch (t: Throwable) {
                        inboundSemaphore.release()
                        runCatching { sock.close() }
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

    @Volatile private var pairActive = false

    fun stopAll() {
        dutySleeping = false
        pairActive = false
        startedPairSignature = null
        dialGeneration.incrementAndGet()
        sessionGeneration.incrementAndGet()
        collectorsJob?.cancel()
        collectorsJob = null
        outboundDialJob?.cancel()
        networkObserver?.stop()
        synchronized(sessionLock) {
            heartbeatJob?.cancel()
            heartbeatJob = null
            inboundJob?.cancel()
            inboundJob = null
            closeActiveSessionObjects()
        }
        pendingProbeTimestamps.clear()
        _peerConnected.value = false
        _sessionFingerprint.value = null
        _sessionCreatedAtMs.value = null
        _lastDialStatus.value = null
        _presenceStatus.value = null
        diagnosticLogger?.updateStates(p2pState = "DISCONNECTED", cryptoSessionState = "IDLE")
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
        val hasSession = synchronized(sessionLock) { activeSession != null }
        if (!hasSession) {
            forceDialNow()
            return@withContext false
        }
        val sentAt = System.currentTimeMillis()
        if (pendingProbeTimestamps.size > 64) {
            pendingProbeTimestamps.clear()
        }
        pendingProbeTimestamps[probeId] = sentAt
        val probe = PeerMessage.PresenceProbePacket(
            probeId = probeId,
            timestampUtcMs = sentAt,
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
        sessionGeneration.incrementAndGet()
        outboundDialJob?.cancel()
        networkObserver?.stop()
        runCatching { activeHandshakeSocket?.close() }
        activeHandshakeSocket = null
        synchronized(sessionLock) {
            heartbeatJob?.cancel()
            heartbeatJob = null
            inboundJob?.cancel()
            inboundJob = null
            closeActiveSessionObjects()
        }
        pendingProbeTimestamps.clear()
        _presenceStatus.value = null
        _peerConnected.value = false
        diagnosticLogger?.updateStates(p2pState = "DISCONNECTED", cryptoSessionState = "IDLE")
        diagnosticLogger?.record(
            level = DiagnosticLevel.INFO,
            component = DiagnosticComponent.NETWORK,
            eventId = DiagnosticEventId.P2P_STATE_CHANGED,
            operation = "SLEEP_FOR_DUTY_CYCLE",
            result = DiagnosticResult.STATE,
        )
        torManager.sleepNetwork()
    }

    suspend fun wakeFromDutyCycle() = withContext(Dispatchers.IO) {
        dutySleeping = false
        if (pairActive) {
            networkObserver?.start()
        }
        diagnosticLogger?.record(
            level = DiagnosticLevel.INFO,
            component = DiagnosticComponent.NETWORK,
            eventId = DiagnosticEventId.P2P_STATE_CHANGED,
            operation = "WAKE_FROM_DUTY_CYCLE",
            result = DiagnosticResult.STATE,
        )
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

    private suspend fun writeEncryptedFrameLocked(
        session: NoiseSession,
        output: OutputStream,
        message: PeerMessage,
    ): Boolean {
        return try {
            val frame = session.encryptMessage(message)
            FrameCodec.writeFrame(output, frame)
            true
        } catch (err: Throwable) {
            // If frame write fails after encryptMessage incremented Noise nonce, invalidate the session immediately.
            diagnosticLogger?.record(
                level = DiagnosticLevel.WARN,
                component = DiagnosticComponent.CRYPTO,
                eventId = DiagnosticEventId.CRYPTO_AEAD_ERROR,
                operation = "WRITE_ENCRYPTED_FRAME",
                result = DiagnosticResult.FAILURE,
                errorCode = DiagnosticPrivacyFilter.sanitizeToken(err.javaClass.simpleName),
            )
            synchronized(sessionLock) {
                if (activeSession === session) {
                    heartbeatJob?.cancel()
                    heartbeatJob = null
                    closeActiveSessionObjects()
                    _peerConnected.value = false
                    _lastDialStatus.value = "Соединение разорвано, переподключение…"
                }
            }
            diagnosticLogger?.updateStates(p2pState = "DISCONNECTED", cryptoSessionState = "IDLE")
            false
        }
    }

    suspend fun sendDirectControlPacket(message: PeerMessage): Boolean = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            val (session, out) = synchronized(sessionLock) { activeSession to activeOutput }
            if (session == null || out == null) return@withLock false
            writeEncryptedFrameLocked(session, out, message)
        }
    }

    suspend fun flushOutboxNow(): Boolean = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            val (session, out) = synchronized(sessionLock) {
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
                val ok = writeEncryptedFrameLocked(session, out, wireMessage)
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
            synchronized(sessionLock) {
                heartbeatJob?.cancel()
                heartbeatJob = null
                inboundJob?.cancel()
                inboundJob = null
                closeActiveSessionObjects()
                val myGen = sessionGeneration.incrementAndGet()
                activeSocket = socket
                activeSession = session
                activeSessionGen = myGen
                activeOutput = socket.getOutputStream()
                activeSessionIsOutbound = isOutbound
                activeSessionSupportsV2 = false
                activeSessionSupportsV3 = false
                activeSessionSupportsV4Rekey = false
                lastRekeyAtMs = System.currentTimeMillis()
                _partnerSupportsV2.value = false
                _partnerProtocolCaps.value = 0
                v2ReadyFiredForSession = false
                v3ReadyFiredForSession = false
                inFlightSentAtMs.clear()
                _sessionFingerprint.value = session.keyFingerprint()
                _sessionCreatedAtMs.value = System.currentTimeMillis()
                _peerConnected.value = true
                inboundJob = startReadLoopLocked(socket, socket.getInputStream(), socket.getOutputStream(), session, myGen, null)
            }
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
        runCatching { activeHandshakeSocket?.close() }
        activeHandshakeSocket = null
        runCatching { activeSession?.close() }
        runCatching { activeSocket?.close() }
        activeSession = null
        activeSessionGen = 0L
        activeSocket = null
        activeOutput = null
        activeSessionIsOutbound = false
        activeSessionSupportsV2 = false
        activeSessionSupportsV3 = false
        activeSessionSupportsV4Rekey = false
        lastRekeyAtMs = 0L
        _partnerSupportsV2.value = false
        _partnerProtocolCaps.value = 0
        v2ReadyFiredForSession = false
        v3ReadyFiredForSession = false
        inFlightSentAtMs.clear()
        _presenceStatus.value = null
    }

    private suspend fun closeDeadSessionForNetworkSwitch() {
        sessionGeneration.incrementAndGet()
        synchronized(sessionLock) {
            heartbeatJob?.cancel()
            heartbeatJob = null
            inboundJob?.cancel()
            inboundJob = null
            closeActiveSessionObjects()
            _peerConnected.value = false
        }
        diagnosticLogger?.updateStates(p2pState = "DISCONNECTED", cryptoSessionState = "IDLE")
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
                val targets = plan.partnerAddresses.distinct()
                diagnosticLogger?.record(
                    level = DiagnosticLevel.INFO,
                    component = DiagnosticComponent.NETWORK,
                    eventId = DiagnosticEventId.P2P_DIAL_ATTEMPTED,
                    operation = "OUTBOUND_DIAL_ATTEMPT",
                    result = DiagnosticResult.STATE,
                    safeDetail = "attempt=$attempt targets=${targets.size}",
                )

                for (addr in targets) {
                    if (!isActive || dialGeneration.get() != myGeneration || dutySleeping || _peerConnected.value) return@launch
                    _lastDialStatus.value = "Попытка #$attempt: подключение к партнёру…"
                    val socketResult = runCatching {
                        dialOverride?.invoke(addr) ?: torManager.dialPartner(addr)
                    }
                    val socket = socketResult.getOrElse { err ->
                        val reason = DiagnosticPrivacyFilter.sanitizeText(err.message ?: err.javaClass.simpleName)
                        Log.w(TAG, "Outbound dial #$attempt failed: $reason")
                        diagnosticLogger?.record(
                            level = DiagnosticLevel.WARN,
                            component = DiagnosticComponent.NETWORK,
                            eventId = DiagnosticEventId.P2P_CONNECTION_LOST,
                            operation = "OUTBOUND_DIAL",
                            result = DiagnosticResult.FAILURE,
                            errorCode = DiagnosticPrivacyFilter.sanitizeToken(err.javaClass.simpleName),
                            safeDetail = reason,
                        )
                        _lastDialStatus.value = "Попытка #$attempt: $reason"
                        continue
                    }
                    if (!isActive || dialGeneration.get() != myGeneration || dutySleeping) {
                        runCatching { socket.close() }
                        return@launch
                    }
                    runCatching { socket.soTimeout = INBOUND_HANDSHAKE_TIMEOUT_MS }
                    activeHandshakeSocket = socket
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
                        if (activeHandshakeSocket === socket) activeHandshakeSocket = null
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
                        val hsErr = DiagnosticPrivacyFilter.sanitizeText(
                            sessionResult.exceptionOrNull()?.message ?: "handshake failed"
                        )
                        Log.w(TAG, "Noise initiator handshake #$attempt failed: $hsErr")
                        diagnosticLogger?.record(
                            level = DiagnosticLevel.ERROR,
                            component = DiagnosticComponent.CRYPTO,
                            eventId = DiagnosticEventId.CRYPTO_AUTH_FAILED,
                            operation = "INITIATOR_HANDSHAKE",
                            result = DiagnosticResult.FAILURE,
                            errorCode = DiagnosticPrivacyFilter.sanitizeToken(
                                sessionResult.exceptionOrNull()?.javaClass?.simpleName ?: "HandshakeException"
                            ),
                            safeDetail = hsErr,
                        )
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
        runCatching { socket.soTimeout = INBOUND_PREAUTH_TIMEOUT_MS }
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
            val err = DiagnosticPrivacyFilter.sanitizeText(
                sessionResult.exceptionOrNull()?.message ?: "responder handshake failed"
            )
            Log.w(TAG, "Incoming Noise handshake failed: $err")
            diagnosticLogger?.record(
                level = DiagnosticLevel.ERROR,
                component = DiagnosticComponent.CRYPTO,
                eventId = DiagnosticEventId.CRYPTO_AUTH_FAILED,
                operation = "RESPONDER_HANDSHAKE",
                result = DiagnosticResult.FAILURE,
                errorCode = DiagnosticPrivacyFilter.sanitizeToken(
                    sessionResult.exceptionOrNull()?.javaClass?.simpleName ?: "HandshakeException"
                ),
                safeDetail = err,
            )
            runCatching { socket.close() }
            return
        }

        // Require every inbound responder session to prove possession of ephPrivA via one authenticated
        // AEAD frame before installing or replacing any session, blocking replayed msgA attacks.
        runCatching { socket.soTimeout = INBOUND_KEY_CONFIRM_TIMEOUT_MS }
        val confirmed = runCatching {
            val frame = FrameCodec.readFrame(socket.getInputStream())
            session.decryptMessage(frame)
        }
        if (confirmed.isFailure) {
            Log.w(TAG, "Inbound session rejected: missing key confirmation AEAD frame")
            runCatching { session.close() }
            runCatching { socket.close() }
            return
        }
        val firstConfirmedMessage = confirmed.getOrNull()
        runCatching { socket.soTimeout = TorTransportManager.SESSION_IDLE_READ_TIMEOUT_MS }

        val selfPrimary = ConnectionArbiter.shouldInitiatePrimary(
            id.x25519Public,
            pair.partnerIdentityX25519Pub,
        )
        installSession(
            socket = socket,
            session = session,
            isOutbound = false,
            selfPrimary = selfPrimary,
            ephCreatedAt = eph.createdAtUtcMs,
            initialConfirmedMessage = firstConfirmedMessage,
        )
    }

    private suspend fun installSession(
        socket: Socket,
        session: NoiseSession,
        isOutbound: Boolean,
        selfPrimary: Boolean,
        ephCreatedAt: Long,
        initialConfirmedMessage: PeerMessage? = null,
    ) {
        val nowMs = System.currentTimeMillis()
        val (keepNew, installedGen) = synchronized(sessionLock) {
            val hadExisting = activeSession != null
            val accept = if (!hadExisting) {
                true
            } else if (isOutbound == activeSessionIsOutbound) {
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
            if (!accept) {
                false to 0L
            } else {
                heartbeatJob?.cancel()
                heartbeatJob = null
                inboundJob?.cancel()
                inboundJob = null
                if (hadExisting) {
                    closeActiveSessionObjects()
                }
                val myGen = sessionGeneration.incrementAndGet()
                activeSocket = socket
                activeSession = session
                activeSessionGen = myGen
                activeOutput = socket.getOutputStream()
                activeSessionIsOutbound = isOutbound
                activeSessionSupportsV2 = false
                activeSessionSupportsV3 = false
                activeSessionSupportsV4Rekey = false
                lastRekeyAtMs = nowMs
                _partnerSupportsV2.value = false
                _partnerProtocolCaps.value = 0
                v2ReadyFiredForSession = false
                v3ReadyFiredForSession = false
                inFlightSentAtMs.clear()
                _sessionFingerprint.value = session.keyFingerprint()
                _sessionCreatedAtMs.value = ephCreatedAt
                _peerConnected.value = true
                _lastDialStatus.value = "P2P Noise-канал активен"
                inboundJob = startReadLoopLocked(
                    socket = socket,
                    input = socket.getInputStream(),
                    output = socket.getOutputStream(),
                    session = session,
                    sessionGen = myGen,
                    initialConfirmedMessage = initialConfirmedMessage,
                )
                true to myGen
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
        val dir = if (isOutbound) "outbound" else "inbound"
        diagnosticLogger?.updateStates(
            p2pState = "CONNECTED",
            cryptoSessionState = "NOISE_ACTIVE",
        )
        diagnosticLogger?.record(
            level = DiagnosticLevel.INFO,
            component = DiagnosticComponent.CRYPTO,
            eventId = DiagnosticEventId.CRYPTO_AUTH_SUCCEEDED,
            operation = "NOISE_HANDSHAKE",
            result = DiagnosticResult.SUCCESS,
            safeDetail = "direction=$dir",
        )
        diagnosticLogger?.record(
            level = DiagnosticLevel.INFO,
            component = DiagnosticComponent.NETWORK,
            eventId = DiagnosticEventId.P2P_CONNECTION_ESTABLISHED,
            operation = "SESSION_INSTALLED",
            result = DiagnosticResult.SUCCESS,
            safeDetail = "direction=$dir",
        )
        if (synchronized(sessionLock) { activeSessionGen == installedGen && activeSession === session }) {
            sendProfileManifestSilently()
            onPeerConnected?.invoke()
            flushOutboxNow()
        }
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
            protocolCaps = PeerMessage.CURRENT_PROTOCOL_CAPS,
        )
        sendDirectControlPacket(manifest)
    }

    private fun startHeartbeatLoop(session: NoiseSession, sessionGen: Long) {
        synchronized(sessionLock) {
            if (activeSession !== session || activeSessionGen != sessionGen) return
            heartbeatJob?.cancel()
            heartbeatJob = scope.launch(Dispatchers.IO) {
                while (isActive && !dutySleeping) {
                    delay(HEARTBEAT_INTERVAL_MS)
                    val (stillActive, shouldRekey) = synchronized(sessionLock) {
                        val same = activeSession === session && activeSessionGen == sessionGen
                        val needRekey = same && activeSessionSupportsV4Rekey && (
                            session.sendMessageCount() >= REKEY_MESSAGE_INTERVAL ||
                                System.currentTimeMillis() - lastRekeyAtMs >= REKEY_TIME_INTERVAL_MS
                            )
                        same to needRekey
                    }
                    if (!stillActive) return@launch
                    if (shouldRekey) {
                        var sentEpoch = 0L
                        val rekeySent = writeMutex.withLock {
                            val (curSess, curOut) = synchronized(sessionLock) { activeSession to activeOutput }
                            if (curSess !== session || curOut == null) return@withLock false
                            runCatching {
                                val (nextEpoch, frame) = curSess.encryptRekeyAndRotateSendKey()
                                sentEpoch = nextEpoch
                                FrameCodec.writeFrame(curOut, frame)
                                true
                            }.getOrElse {
                                synchronized(sessionLock) {
                                    if (activeSession === session && activeSessionGen == sessionGen) {
                                        closeActiveSessionObjects()
                                        _peerConnected.value = false
                                    }
                                }
                                diagnosticLogger?.updateStates(p2pState = "DISCONNECTED", cryptoSessionState = "IDLE")
                                false
                            }
                        }
                        if (!rekeySent) return@launch
                        lastRekeyAtMs = System.currentTimeMillis()
                        _sessionCreatedAtMs.value = lastRekeyAtMs
                        diagnosticLogger?.record(
                            level = DiagnosticLevel.INFO,
                            component = DiagnosticComponent.CRYPTO,
                            eventId = DiagnosticEventId.CRYPTO_SESSION_STATE_CHANGED,
                            operation = "SEND_REKEY",
                            result = DiagnosticResult.SUCCESS,
                            safeDetail = "epoch=$sentEpoch",
                        )
                    }
                    val sent = sendDirectControlPacket(
                        PeerMessage.HeartbeatPacket(
                            seqId = prefsStore.nextSeqId(),
                            timestampUtcMs = System.currentTimeMillis(),
                        )
                    )
                    if (!sent) {
                        runCatching { synchronized(sessionLock) { if (activeSession === session) activeSocket?.close() } }
                        return@launch
                    }
                    // Periodically retry unacked outbox items even on otherwise idle connections
                    flushOutboxNow()
                }
            }
        }
    }

    private fun startReadLoopLocked(
        socket: Socket,
        input: InputStream,
        output: OutputStream,
        session: NoiseSession,
        sessionGen: Long,
        initialConfirmedMessage: PeerMessage?,
    ): Job {
        return scope.launch(Dispatchers.IO) {
            try {
                if (initialConfirmedMessage != null) {
                    handleInboundMessage(initialConfirmedMessage, output, session, sessionGen)
                }
                while (isActive) {
                    val frame = FrameCodec.readFrame(input)
                    val msg = try {
                        session.decryptMessage(frame)
                    } catch (se: SerializationException) {
                        val safeErr = DiagnosticPrivacyFilter.sanitizeText(se.message ?: "SerializationException")
                        Log.w(TAG, "Ignoring unsupported peer message subtype: $safeErr")
                        diagnosticLogger?.record(
                            level = DiagnosticLevel.WARN,
                            component = DiagnosticComponent.CRYPTO,
                            eventId = DiagnosticEventId.CRYPTO_INTEGRITY_ERROR,
                            operation = "DECODE_PEER_MESSAGE",
                            result = DiagnosticResult.FAILURE,
                            errorCode = "UNSUPPORTED_SUBTYPE",
                        )
                        continue
                    }
                    handleInboundMessage(msg, output, session, sessionGen)
                }
            } catch (t: Exception) {
                if (t !is CancellationException) {
                    val safeMsg = DiagnosticPrivacyFilter.sanitizeText(t.message ?: t.javaClass.simpleName)
                    Log.w(TAG, "Peer read loop ended: $safeMsg")
                    val isCrypto = t is javax.crypto.AEADBadTagException ||
                        t is java.security.GeneralSecurityException ||
                        t is SecurityException
                    val eventId = if (isCrypto) {
                        DiagnosticEventId.CRYPTO_INTEGRITY_ERROR
                    } else {
                        DiagnosticEventId.P2P_CONNECTION_LOST
                    }
                    diagnosticLogger?.record(
                        level = DiagnosticLevel.WARN,
                        component = if (isCrypto) DiagnosticComponent.CRYPTO else DiagnosticComponent.NETWORK,
                        eventId = eventId,
                        operation = "PEER_READ_LOOP",
                        result = DiagnosticResult.FAILURE,
                        errorCode = DiagnosticPrivacyFilter.sanitizeToken(t.javaClass.simpleName),
                        safeDetail = safeMsg,
                    )
                }
            } finally {
                val wasActive = synchronized(sessionLock) {
                    if (activeSession === session && activeSessionGen == sessionGen) {
                        heartbeatJob?.cancel()
                        heartbeatJob = null
                        closeActiveSessionObjects()
                        _peerConnected.value = false
                        _lastDialStatus.value = "Связь прервана, переподключение…"
                        true
                    } else {
                        false
                    }
                }
                if (wasActive) {
                    diagnosticLogger?.updateStates(p2pState = "DISCONNECTED", cryptoSessionState = "IDLE")
                    diagnosticLogger?.record(
                        level = DiagnosticLevel.INFO,
                        component = DiagnosticComponent.NETWORK,
                        eventId = DiagnosticEventId.P2P_RECONNECT_SCHEDULED,
                        operation = "RECONNECT_SCHEDULED",
                        result = DiagnosticResult.STATE,
                    )
                } else {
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

    private fun ensureHistoryDispatcherStarted() {
        if (historyDispatchJob?.isActive == true) return
        historyDispatchJob = scope.launch(Dispatchers.IO) {
            for (msg in historyDispatchChannel) {
                runCatching { onHistoryMessageReceived?.invoke(msg) }
                    .onFailure {
                        Log.w(
                            TAG,
                            "History handler error: ${DiagnosticPrivacyFilter.sanitizeText(it.message ?: it.javaClass.simpleName)}",
                        )
                    }
            }
        }
    }

    private suspend fun markPartnerCaps(session: NoiseSession, sessionGen: Long, caps: Int) {
        val isV3 = (caps and PeerMessage.CAP_V3_ROMANTIC) != 0
        val isV4Rekey = (caps and PeerMessage.CAP_V4_NOISE_REKEY) != 0
        val (shouldStartHeartbeat, shouldNotifyV2, shouldNotifyV3) = synchronized(sessionLock) {
            if (activeSession !== session || activeSessionGen != sessionGen) return@synchronized Triple(false, false, false)
            val needHeartbeat = !activeSessionSupportsV2
            activeSessionSupportsV2 = true
            _partnerSupportsV2.value = true
            if (isV3) activeSessionSupportsV3 = true
            if (isV4Rekey) activeSessionSupportsV4Rekey = true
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
        if (isV3 && !prefsStore.loadSettings().partnerSupportsV3) {
            prefsStore.saveSettings(prefsStore.loadSettings().copy(partnerSupportsV3 = true))
        }
        if (shouldStartHeartbeat) {
            startHeartbeatLoop(session, sessionGen)
        }
        if (shouldNotifyV2) {
            onV2SessionReady?.invoke()
        }
        if (shouldNotifyV3) {
            onV3SessionReady?.invoke()
        }
        if (shouldNotifyV2 || shouldNotifyV3) {
            scope.launch(Dispatchers.IO) { flushOutboxNow() }
        }
    }

    private suspend fun markPartnerSupportsV2(session: NoiseSession, sessionGen: Long) =
        markPartnerCaps(session, sessionGen, PeerMessage.CAP_V2_FEATURES)

    private suspend fun maybeRequestAvatarIfMismatch(partnerSha256: String?, session: NoiseSession) {
        val expectedSha = partnerSha256?.takeIf { it.isNotBlank() } ?: return
        val prev = partnerDaoProvider().getPartnerState()
        val existingPath = prev?.avatarPath
        val avatarMissing = existingPath.isNullOrBlank() || !File(existingPath).exists()
        if (prev?.avatarSha256 != expectedSha || avatarMissing) {
            val isV2 = synchronized(sessionLock) { activeSession === session && activeSessionSupportsV2 }
            if (isV2) {
                sendDirectControlPacket(PeerMessage.ProfileRequestPacket(requestedSha256 = expectedSha))
            }
        }
    }

    private suspend fun sendFullAvatarChunksToPartner() {
        val profile = prefsStore.loadProfile()
        val avatarBytes = profile.avatarPath
            ?.let { path -> AvatarProcessor.readAvatarPlainBytes(File(path), prefsStore::decryptAuxiliaryBytes) }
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
                protocolCaps = PeerMessage.CURRENT_PROTOCOL_CAPS,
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
                protocolCaps = PeerMessage.CURRENT_PROTOCOL_CAPS,
            )
        }
        replaceAndSendProfile(batch)
    }

    private suspend fun handleInboundMessage(
        msg: PeerMessage,
        output: OutputStream,
        session: NoiseSession,
        sessionGen: Long,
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
                markPartnerSupportsV2(session, sessionGen)
            }
            is PeerMessage.PresenceProbePacket -> {
                markPartnerSupportsV2(session, sessionGen)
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
                val trackedSentAt = pendingProbeTimestamps.remove(msg.probeId)
                if (trackedSentAt == null || msg.responderTimestampMs <= 0L) {
                    return
                }
                markPartnerSupportsV2(session, sessionGen)
                val now = System.currentTimeMillis()
                val clampedResponderTs = msg.responderTimestampMs
                    .coerceAtMost(now + MAX_PARTNER_CLOCK_SKEW_MS)
                val rtt = (now - trackedSentAt).coerceIn(0L, 600_000L)
                val validBat = msg.batteryPct?.takeIf { it in 0..100 }
                val safeDisplayName = msg.displayName.replace(CNTRL_REGEX, "").take(32)
                _presenceStatus.value = PresenceSnapshot(
                    isOnline = true,
                    rttMs = rtt,
                    responderTimestampMs = clampedResponderTs,
                    isPaused = msg.isPaused,
                    measuredAtUtcMs = now,
                )
                partnerDao.updateSafely { prev ->
                    val base = prev ?: PartnerStateEntity(
                        displayName = "Партнёр",
                        lat = null,
                        lng = null,
                        accuracyMeters = null,
                        batteryPct = null,
                        isCharging = false,
                        isPaused = msg.isPaused,
                        lastSeenUtcMs = clampedResponderTs,
                        avatarSha256 = null,
                        avatarPath = null,
                    )
                    base.copy(
                        displayName = safeDisplayName.ifBlank { base.displayName },
                        // Explicitly honor null so disabling shareBatteryLevel clears any previously cached percentage.
                        batteryPct = validBat,
                        isCharging = validBat != null && msg.isCharging,
                        isPaused = msg.isPaused,
                        lastSeenUtcMs = maxOf(base.lastSeenUtcMs, clampedResponderTs),
                        activityState = msg.activityState.name,
                    )
                }
                maybeRequestAvatarIfMismatch(msg.avatarSha256, session)
            }
            is PeerMessage.ProfileRequestPacket -> {
                markPartnerSupportsV2(session, sessionGen)
                sendFullAvatarChunksToPartner()
            }
            is PeerMessage.LocationPacket -> {
                if ((msg.protocolCaps and PeerMessage.CURRENT_PROTOCOL_CAPS) != 0) {
                    markPartnerCaps(session, sessionGen, msg.protocolCaps)
                }
                val invalidCommon = msg.timestampUtcMs <= 0L ||
                    (!msg.isPaused && (
                        !msg.lat.isFinite() ||
                            !msg.lng.isFinite() ||
                            msg.lat !in -90.0..90.0 ||
                            msg.lng !in -180.0..180.0 ||
                            !msg.accuracyMeters.isFinite() ||
                            msg.accuracyMeters < 0f ||
                            msg.accuracyMeters > 100_000f ||
                            !msg.speedMps.isFinite() ||
                            msg.speedMps < 0f ||
                            !msg.bearing.isFinite()
                        ))
                if (invalidCommon) {
                    Log.w(TAG, "Dropped invalid out-of-bounds LocationPacket")
                    diagnosticLogger?.record(
                        level = DiagnosticLevel.WARN,
                        component = DiagnosticComponent.NETWORK,
                        eventId = DiagnosticEventId.CRYPTO_INTEGRITY_ERROR,
                        operation = "VALIDATE_LOCATION_BOUNDS",
                        result = DiagnosticResult.FAILURE,
                        errorCode = "INVALID_COORDS",
                    )
                    return
                }
                val safeBattery = msg.batteryPct?.takeIf { it in 0..100 }
                val now = System.currentTimeMillis()
                val clampedTs = msg.timestampUtcMs.coerceAtMost(now + MAX_PARTNER_CLOCK_SKEW_MS)
                val prevBefore = partnerDao.getPartnerState()
                val isOutlierSpike = if (!msg.isPaused && prevBefore != null) {
                    val partnerProvider = if (msg.accuracyMeters <= 22f) "gps" else "fused"
                    val candidate = RawLocationSample(
                        lat = msg.lat,
                        lng = msg.lng,
                        accuracyMeters = msg.accuracyMeters.coerceAtLeast(3f),
                        speedMps = msg.speedMps,
                        bearingDeg = msg.bearing,
                        elapsedRealtimeNanos = clampedTs.coerceAtLeast(0L) * 1_000_000L,
                        timeUtcMs = clampedTs,
                        provider = partnerProvider,
                    )
                    partnerLocationArbitrator.evaluate(candidate, nowUtcMs = now) == null
                } else {
                    if (!msg.isPaused && prevBefore == null) {
                        val partnerProvider = if (msg.accuracyMeters <= 22f) "gps" else "fused"
                        partnerLocationArbitrator.evaluate(
                            RawLocationSample(
                                lat = msg.lat,
                                lng = msg.lng,
                                accuracyMeters = msg.accuracyMeters.coerceAtLeast(3f),
                                speedMps = msg.speedMps,
                                bearingDeg = msg.bearing,
                                elapsedRealtimeNanos = clampedTs.coerceAtLeast(0L) * 1_000_000L,
                                timeUtcMs = clampedTs,
                                provider = partnerProvider,
                            ),
                            nowUtcMs = now,
                        )
                    }
                    false
                }
                val evalLat = when {
                    msg.isPaused -> prevBefore?.lat
                    isOutlierSpike -> prevBefore?.lat
                    else -> msg.lat
                }
                val evalLng = when {
                    msg.isPaused -> prevBefore?.lng
                    isOutlierSpike -> prevBefore?.lng
                    else -> msg.lng
                }
                val placeAssignment = if (evalLat != null && evalLng != null && (!isOutlierSpike || msg.isPaused)) {
                    evaluatePartnerPlaceDetailed?.invoke(
                        evalLat,
                        evalLng,
                        msg.isPaused,
                        msg.accuracyMeters,
                        clampedTs,
                    ) ?: evaluatePartnerPlace?.invoke(evalLat, evalLng, msg.isPaused)
                } else {
                    null
                }
                partnerDao.updateSafely { prev ->
                    val prevLocationTs = when {
                        prev == null -> 0L
                        prev.lastLocationUtcMs > 0L -> prev.lastLocationUtcMs
                        prev.lat != null -> prev.lastSeenUtcMs
                        else -> 0L
                    }
                    if (prev != null && clampedTs < prevLocationTs) {
                        return@updateSafely null
                    }
                    val base = prev ?: PartnerStateEntity(
                        displayName = "Партнёр",
                        lat = null,
                        lng = null,
                        accuracyMeters = null,
                        batteryPct = null,
                        isCharging = false,
                        isPaused = msg.isPaused,
                        lastSeenUtcMs = clampedTs,
                        avatarSha256 = null,
                        avatarPath = null,
                    )
                    val keepPrevCoords = msg.isPaused || (isOutlierSpike && prev?.lat != null && prev.lng != null)
                    val nextLat = if (keepPrevCoords) prev?.lat else msg.lat
                    val nextLng = if (keepPrevCoords) prev?.lng else msg.lng
                    val nextPlaceId = if (placeAssignment != null) placeAssignment.placeId else if (msg.isPaused) null else base.currentPlaceId
                    val nextPlaceName = if (placeAssignment != null) placeAssignment.placeName else if (msg.isPaused) null else base.currentPlaceName
                    val nextPlaceEmoji = if (placeAssignment != null) placeAssignment.placeEmoji else if (msg.isPaused) null else base.currentPlaceEmoji
                    base.copy(
                        lat = nextLat,
                        lng = nextLng,
                        accuracyMeters = if (keepPrevCoords) prev?.accuracyMeters else msg.accuracyMeters,
                        batteryPct = safeBattery,
                        isCharging = safeBattery != null && msg.isCharging,
                        isPaused = msg.isPaused,
                        lastSeenUtcMs = maxOf(prev?.lastSeenUtcMs ?: 0L, clampedTs),
                        speedMps = if (keepPrevCoords) 0f else msg.speedMps.coerceIn(0f, 150f),
                        bearingDeg = if (keepPrevCoords) (prev?.bearingDeg ?: 0f) else ((msg.bearing % 360f) + 360f) % 360f,
                        activityState = if (keepPrevCoords) (prev?.activityState ?: ActivityState.STILL.name) else msg.activityState.name,
                        lastLocationUtcMs = clampedTs,
                        currentPlaceId = nextPlaceId,
                        currentPlaceName = nextPlaceName,
                        currentPlaceEmoji = nextPlaceEmoji,
                    )
                }
                if (!isOutlierSpike) {
                    ensureHistoryDispatcherStarted()
                    historyDispatchChannel.trySend(msg)
                }
                sendAck(output, session, msg.seqId)
            }
            is PeerMessage.ProfilePacket -> {
                if ((msg.protocolCaps and PeerMessage.CURRENT_PROTOCOL_CAPS) != 0) {
                    markPartnerCaps(session, sessionGen, msg.protocolCaps)
                }
                val safeDisplayName = msg.displayName.replace(CNTRL_REGEX, "").take(32)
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
                            if (AvatarProcessor.verifySha256(combined, sha)) {
                                val sanitizedBytes = AvatarProcessor.sanitizeIncomingToCleanWebp(combined)
                                if (sanitizedBytes != null) {
                                    val file = File(context.filesDir, "partner_avatar.enc")
                                    val wrote = runCatching {
                                        AvatarProcessor.writeEncryptedAvatar(
                                            file,
                                            sanitizedBytes,
                                            prefsStore::encryptAuxiliaryBytes,
                                        )
                                    }.isSuccess
                                    if (wrote) {
                                        runCatching { File(context.filesDir, "partner_avatar.webp").delete() }
                                        savedAvatarPath = file.absolutePath
                                        verifiedSha = sha
                                    }
                                }
                            }
                        }
                        avatarChunks.remove(sha)
                    }
                }
                partnerDao.updateSafely { current ->
                    val base = current ?: PartnerStateEntity(
                        displayName = safeDisplayName,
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
                    base.copy(
                        displayName = safeDisplayName.ifBlank { base.displayName },
                        avatarSha256 = verifiedSha,
                        avatarPath = savedAvatarPath,
                    )
                }
                if (msg.avatarChunk.isEmpty()) {
                    maybeRequestAvatarIfMismatch(msg.avatarSha256, session)
                }
                if (msg.seqId > 0L) {
                    sendAck(output, session, msg.seqId)
                }
            }
            is PeerMessage.PulsePacket -> {
                if ((msg.protocolCaps and PeerMessage.CURRENT_PROTOCOL_CAPS) != 0) {
                    markPartnerCaps(session, sessionGen, msg.protocolCaps)
                }
                if (msg.pulseType == PulseType.PING_NOW) {
                    onPingNowReceived?.invoke()
                }
                onPulseReceived?.invoke(msg)
                sendAck(output, session, msg.seqId)
            }
            is PeerMessage.MoodNotePacket -> {
                markPartnerCaps(session, sessionGen, msg.protocolCaps)
                onMoodNoteReceived?.invoke(msg)
                sendAck(output, session, msg.seqId)
            }
            is PeerMessage.SharedPlaceSyncPacket -> {
                markPartnerCaps(session, sessionGen, msg.protocolCaps)
                onSharedPlaceSyncReceived?.invoke(msg)
                sendAck(output, session, msg.seqId)
            }
            is PeerMessage.SessionRekeyPacket -> {
                if (msg.rekeyEpoch > 0L) {
                    session.rotateRecvKey(msg.rekeyEpoch)
                    _sessionCreatedAtMs.value = System.currentTimeMillis()
                    diagnosticLogger?.record(
                        level = DiagnosticLevel.INFO,
                        component = DiagnosticComponent.CRYPTO,
                        eventId = DiagnosticEventId.CRYPTO_SESSION_STATE_CHANGED,
                        operation = "RECV_REKEY",
                        result = DiagnosticResult.SUCCESS,
                        safeDetail = "epoch=${msg.rekeyEpoch}",
                    )
                }
            }
            is PeerMessage.HistorySyncCursor,
            is PeerMessage.HistoryBatchPacket,
            is PeerMessage.HistoryBatchAck,
            -> {
                markPartnerSupportsV2(session, sessionGen)
                ensureHistoryDispatcherStarted()
                historyDispatchChannel.trySend(msg)
            }
            is PeerMessage.HandshakeAuth -> Unit
        }
    }

    private suspend fun sendAck(output: OutputStream, session: NoiseSession, seqId: Long) {
        writeMutex.withLock {
            writeEncryptedFrameLocked(session, output, PeerMessage.AckPacket(seqId))
        }
    }

    companion object {
        private const val TAG = "PeerChannelManager"
        private const val MAX_CONCURRENT_INBOUND_HANDSHAKES = 32
        private const val MAX_PARTNER_CLOCK_SKEW_MS = 5 * 60_000L
        const val INBOUND_PREAUTH_TIMEOUT_MS = 3_500
        const val INBOUND_KEY_CONFIRM_TIMEOUT_MS = 5_000
        const val INBOUND_HANDSHAKE_TIMEOUT_MS = 10_000
        const val HEARTBEAT_INTERVAL_MS = 40_000L
        const val REKEY_MESSAGE_INTERVAL = 1_000L
        const val REKEY_TIME_INTERVAL_MS = 30 * 60_000L
        const val OUTBOX_RETRY_DEBOUNCE_MS = 10_000L
        const val SECONDARY_INITIATOR_STAGGER_MS = 2_000L
        private val CNTRL_REGEX = Regex("[\\p{Cntrl}]")
    }
}
