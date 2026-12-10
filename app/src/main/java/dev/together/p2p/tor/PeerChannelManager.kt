package dev.together.p2p.tor

import android.content.Context
import dev.together.p2p.crypto.CryptoEngine
import dev.together.p2p.protocol.FrameCodec
import dev.together.p2p.protocol.NoiseSession
import dev.together.p2p.protocol.PeerMessage
import dev.together.p2p.protocol.PulseType
import dev.together.p2p.storage.AvatarProcessor
import dev.together.p2p.storage.OutboxRepository
import dev.together.p2p.storage.PartnerDao
import dev.together.p2p.storage.PartnerStateEntity
import dev.together.p2p.storage.SecurePrefsStore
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
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket

class PeerChannelManager(
    private val context: Context,
    private val scope: CoroutineScope,
    private val prefsStore: SecurePrefsStore,
    private val outboxProvider: () -> OutboxRepository,
    private val partnerDaoProvider: () -> PartnerDao,
    val torManager: TorTransportManager,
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
    private var activeSocket: Socket? = null
    private var activeSession: NoiseSession? = null
    private var activeOutput: OutputStream? = null
    private var collectorsJob: Job? = null
    private var inboundJob: Job? = null
    private var outboundDialJob: Job? = null
    private var networkObserver: NetworkChangeObserver? = null
    @Volatile private var dutySleeping = false

    private val _sessionFingerprint = MutableStateFlow<String?>(null)
    val sessionFingerprint: StateFlow<String?> = _sessionFingerprint.asStateFlow()

    private val _sessionCreatedAtMs = MutableStateFlow<Long?>(null)
    val sessionCreatedAtMs: StateFlow<Long?> = _sessionCreatedAtMs.asStateFlow()

    private val _peerConnected = MutableStateFlow(false)
    val peerConnected: StateFlow<Boolean> = _peerConnected.asStateFlow()

    private val _incomingMessages = MutableSharedFlow<PeerMessage>(extraBufferCapacity = 32)
    val incomingMessages: SharedFlow<PeerMessage> = _incomingMessages.asSharedFlow()

    private val avatarChunks = mutableMapOf<String, MutableMap<Int, ByteArray>>()

    var onPingNowReceived: (() -> Unit)? = null

    fun startIfPaired() {
        val (id, ca) = prefsStore.loadIdentityKeys() ?: return
        val pair = prefsStore.loadPairConfig() ?: return
        val settings = prefsStore.loadSettings()
        dutySleeping = false

        networkObserver = (networkObserver ?: NetworkChangeObserver(context, scope) {
            closeDeadSessionForNetworkSwitch()
            torManager.onNetworkChanged()
            if (!dutySleeping) {
                scheduleOutboundDial()
            }
        }).also { it.start() }

        torManager.start(
            selfIdentity = id,
            selfClientAuth = ca,
            pairConfig = pair,
            onionRotationEnabled = settings.onionRotationEnabled,
            bridgeMode = settings.bridgeMode,
            customBridges = settings.customBridgeLines.lines(),
        )

        collectorsJob?.cancel()
        val parent = SupervisorJob(scope.coroutineContext[Job])
        collectorsJob = parent
        val collectorScope = CoroutineScope(scope.coroutineContext + parent)

        collectorScope.launch(Dispatchers.IO) {
            torManager.incomingSockets.collect { sock ->
                if (!dutySleeping) {
                    handleIncomingSocket(sock)
                } else {
                    runCatching { sock.close() }
                }
            }
        }
        collectorScope.launch(Dispatchers.IO) {
            torManager.status.collect { st ->
                if (!dutySleeping && (
                        st == TorStatus.CONNECTED_DIRECT ||
                            st == TorStatus.CONNECTED_SNOWFLAKE ||
                            st == TorStatus.CONNECTED_OBFS4
                        )
                ) {
                    scheduleOutboundDial()
                }
            }
        }
    }

    fun stopAll() {
        dutySleeping = false
        collectorsJob?.cancel()
        collectorsJob = null
        outboundDialJob?.cancel()
        inboundJob?.cancel()
        networkObserver?.stop()
        closeActiveSessionObjects()
        _peerConnected.value = false
        _sessionFingerprint.value = null
        _sessionCreatedAtMs.value = null
        torManager.stop()
    }

    suspend fun sleepForDutyCycle() {
        dutySleeping = true
        outboundDialJob?.cancel()
        inboundJob?.cancel()
        sessionMutex.withLock {
            closeActiveSessionObjects()
        }
        _peerConnected.value = false
        torManager.sleepNetwork()
    }

    suspend fun wakeFromDutyCycle() {
        dutySleeping = false
        torManager.wakeNetwork()
    }

    suspend fun sendOrQueue(message: PeerMessage): Boolean {
        val outbox = outboxProvider()
        when (message) {
            is PeerMessage.LocationPacket -> outbox.enqueueLatestLocation(message)
            is PeerMessage.PulsePacket -> outbox.enqueuePulse(message)
            is PeerMessage.ProfilePacket -> outbox.enqueueProfile(message)
            else -> Unit
        }
        return flushOutboxNow()
    }

    suspend fun flushOutboxNow(): Boolean = writeMutex.withLock {
        val (session, out) = sessionMutex.withLock {
            activeSession to activeOutput
        }
        if (session == null || out == null) return@withLock false
        val outbox = outboxProvider()
        val sent = OutboxFlusher.flushPending(outbox) { msg ->
            runCatching {
                val frame = session.encryptMessage(msg)
                FrameCodec.writeFrame(out, frame)
                true
            }.getOrDefault(false)
        }
        sent > 0
    }

    internal suspend fun attachTestSession(socket: Socket, session: NoiseSession) {
        dutySleeping = false
        sessionMutex.withLock {
            activeSocket = socket
            activeSession = session
            activeOutput = socket.getOutputStream()
            _sessionFingerprint.value = session.keyFingerprint()
            _sessionCreatedAtMs.value = System.currentTimeMillis()
            _peerConnected.value = true
        }
        startReadLoop(socket.getInputStream(), socket.getOutputStream(), session)
    }

    private fun closeActiveSessionObjects() {
        runCatching { activeSession?.close() }
        runCatching { activeSocket?.close() }
        activeSession = null
        activeSocket = null
        activeOutput = null
    }

    private suspend fun closeDeadSessionForNetworkSwitch() {
        sessionMutex.withLock {
            closeActiveSessionObjects()
            _peerConnected.value = false
        }
    }

    private fun scheduleOutboundDial() {
        if (dutySleeping) return
        if (outboundDialJob?.isActive == true) return
        outboundDialJob = scope.launch(Dispatchers.IO) {
            torManager.ensureEpochUpToDate()
            val (id, _) = prefsStore.loadIdentityKeys() ?: return@launch
            val pair = prefsStore.loadPairConfig() ?: return@launch
            val settings = prefsStore.loadSettings()
            val plan = HiddenServicePlanner.plan(id, pair, settings.onionRotationEnabled)
            val targets = (plan.partnerAddresses + pair.partnerOnionAddress).distinct()

            for (addr in targets) {
                if (dutySleeping) return@launch
                val socket = runCatching { torManager.dialPartner(addr) }.getOrNull() ?: continue
                val eph = CryptoEngine.generateEphemeralSessionKey()
                val session = try {
                    runCatching {
                        NoiseSession.performInitiatorHandshake(
                            input = socket.getInputStream(),
                            output = socket.getOutputStream(),
                            selfIdentity = id,
                            partnerIdentityX25519Pub = pair.partnerIdentityX25519Pub,
                            pairRootSecret = pair.pairRootSecret,
                            ephemeralKey = eph,
                        )
                    }.getOrNull()
                } finally {
                    eph.zeroize()
                }
                if (session != null) {
                    val selfPrimary = ConnectionArbiter.shouldInitiatePrimary(
                        id.x25519Public,
                        pair.partnerIdentityX25519Pub,
                    )
                    installSession(socket, session, isOutbound = true, selfPrimary = selfPrimary, ephCreatedAt = eph.createdAtUtcMs)
                    return@launch
                } else {
                    runCatching { socket.close() }
                }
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
        val eph = CryptoEngine.generateEphemeralSessionKey()
        val session = try {
            runCatching {
                NoiseSession.performResponderHandshake(
                    input = socket.getInputStream(),
                    output = socket.getOutputStream(),
                    selfIdentity = id,
                    partnerIdentityX25519Pub = pair.partnerIdentityX25519Pub,
                    pairRootSecret = pair.pairRootSecret,
                    ephemeralKey = eph,
                )
            }.getOrNull()
        } finally {
            eph.zeroize()
        }
        if (session == null) {
            runCatching { socket.close() }
            return
        }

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
                _sessionFingerprint.value = session.keyFingerprint()
                _sessionCreatedAtMs.value = ephCreatedAt
                _peerConnected.value = true
                true
            } else {
                val action = ConnectionArbiter.resolveSimultaneousOpen(
                    hasInbound = !isOutbound || hadExisting,
                    hasOutbound = isOutbound || hadExisting,
                    selfIsPrimaryInitiator = selfPrimary,
                )
                val replaceWithNew = (isOutbound && action == ArbitrationAction.KEEP_OUTBOUND_CLOSE_INBOUND) ||
                    (!isOutbound && action == ArbitrationAction.KEEP_INBOUND_CLOSE_OUTBOUND)
                if (replaceWithNew) {
                    closeActiveSessionObjects()
                    activeSocket = socket
                    activeSession = session
                    activeOutput = socket.getOutputStream()
                    _sessionFingerprint.value = session.keyFingerprint()
                    _sessionCreatedAtMs.value = ephCreatedAt
                    _peerConnected.value = true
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

        startReadLoop(socket.getInputStream(), socket.getOutputStream(), session)
        flushOutboxNow()
    }

    private fun startReadLoop(input: InputStream, output: OutputStream, session: NoiseSession) {
        inboundJob?.cancel()
        inboundJob = scope.launch(Dispatchers.IO) {
            try {
                while (isActive) {
                    val frame = FrameCodec.readFrame(input)
                    val msg = session.decryptMessage(frame)
                    handleInboundMessage(msg, output, session)
                }
            } catch (_: Exception) {
                sessionMutex.withLock {
                    if (activeSession === session) {
                        activeSession = null
                        activeOutput = null
                        _peerConnected.value = false
                    }
                }
                if (!dutySleeping && isActive) {
                    delay(2_000L)
                    if (!dutySleeping) {
                        scheduleOutboundDial()
                    }
                }
            }
        }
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
            is PeerMessage.AckPacket -> outbox.markAcked(msg.ackSeqId)
            is PeerMessage.LocationPacket -> {
                val prev = partnerDao.getPartnerState()
                partnerDao.upsert(
                    PartnerStateEntity(
                        displayName = prev?.displayName ?: "Партнёр",
                        lat = if (msg.isPaused) prev?.lat else msg.lat,
                        lng = if (msg.isPaused) prev?.lng else msg.lng,
                        accuracyMeters = if (msg.isPaused) prev?.accuracyMeters else msg.accuracyMeters,
                        batteryPct = msg.batteryPct,
                        isCharging = msg.isCharging,
                        isPaused = msg.isPaused,
                        lastSeenUtcMs = msg.timestampUtcMs,
                        avatarSha256 = prev?.avatarSha256,
                        avatarPath = prev?.avatarPath,
                    )
                )
                sendAck(output, session, msg.seqId)
            }
            is PeerMessage.ProfilePacket -> {
                val prev = partnerDao.getPartnerState()
                var savedAvatarPath = prev?.avatarPath
                var verifiedSha = prev?.avatarSha256
                val sha = msg.avatarSha256
                if (sha != null && msg.avatarChunk.isNotEmpty() &&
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
                partnerDao.upsert(
                    PartnerStateEntity(
                        displayName = msg.displayName.take(32),
                        lat = prev?.lat,
                        lng = prev?.lng,
                        accuracyMeters = prev?.accuracyMeters,
                        batteryPct = prev?.batteryPct,
                        isCharging = prev?.isCharging ?: false,
                        isPaused = prev?.isPaused ?: false,
                        lastSeenUtcMs = prev?.lastSeenUtcMs ?: System.currentTimeMillis(),
                        avatarSha256 = verifiedSha,
                        avatarPath = savedAvatarPath,
                    )
                )
                sendAck(output, session, msg.seqId)
            }
            is PeerMessage.PulsePacket -> {
                if (msg.pulseType == PulseType.PING_NOW) {
                    onPingNowReceived?.invoke()
                }
                sendAck(output, session, msg.seqId)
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
}
