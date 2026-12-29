package dev.together.p2p.tor

import IPtProxy.IPtProxy
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.util.Log
import dev.together.p2p.crypto.ClientAuthKeyPair
import dev.together.p2p.crypto.CryptoEngine
import dev.together.p2p.crypto.IdentityKeys
import dev.together.p2p.diagnostics.DiagnosticComponent
import dev.together.p2p.diagnostics.DiagnosticEventId
import dev.together.p2p.diagnostics.DiagnosticLevel
import dev.together.p2p.diagnostics.DiagnosticLogger
import dev.together.p2p.diagnostics.DiagnosticPrivacyFilter
import dev.together.p2p.diagnostics.DiagnosticResult
import dev.together.p2p.storage.PairConfig
import dev.together.p2p.storage.StoredBridgeMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
import net.freehaven.tor.control.RawEventListener
import net.freehaven.tor.control.TorControlConnection
import org.torproject.jni.TorService
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicLong

class TorTransportManager(
    private val context: Context,
    private val scope: CoroutineScope,
    private val diagnosticLogger: DiagnosticLogger? = null,
) {
    private val ptController = PluggableTransportController(context)
    private val torMutex = Mutex()
    private val lastCircBuiltAtMs = AtomicLong(0L)

    private val _status = MutableStateFlow(TorStatus.STOPPED)
    val status: StateFlow<TorStatus> = _status.asStateFlow()

    private val _socksPort = MutableStateFlow<Int?>(null)
    val socksPort: StateFlow<Int?> = _socksPort.asStateFlow()

    private val _socksUnixPath = MutableStateFlow<String?>(null)
    private val _httpProxyConfig = MutableStateFlow<TorHttpProxyConfig?>(null)
    val httpProxyConfig: StateFlow<TorHttpProxyConfig?> = _httpProxyConfig.asStateFlow()

    private var httpConnectProxy: LocalTorHttpConnectProxy? = null

    private val _lastTorDiagnostic = MutableStateFlow<String?>(null)
    val lastTorDiagnostic: StateFlow<String?> = _lastTorDiagnostic.asStateFlow()

    private val _incomingSockets = MutableSharedFlow<Socket>(extraBufferCapacity = 16)
    val incomingSockets: SharedFlow<Socket> = _incomingSockets.asSharedFlow()

    @Volatile private var torService: TorService? = null
    @Volatile private var bound = false
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var isSleeping = false
    @Volatile private var stoppedExplicitly = false
    private val lifecycleLock = Any()
    private var acceptJob: Job? = null
    private var bootstrapJob: Job? = null
    private var recoveryJob: Job? = null
    private var startedConfigFingerprint: String? = null
    private var bridgeSignature: String? = null
    private var listeningControlConnection: TorControlConnection? = null
    @Volatile private var lastWorkingStep: TransportStep? = null

    private var currentIdentity: IdentityKeys? = null
    private var currentPairConfig: PairConfig? = null
    private var currentPlan: HiddenServicePlan? = null
    private var currentBaseSpec: HiddenServiceSpec? = null
    private var currentActiveEpochs: Set<Long> = emptySet()
    private var currentClientAuth: ClientAuthKeyPair? = null
    private var currentOnionRotation: Boolean = false
    private var currentBridgeMode: StoredBridgeMode = StoredBridgeMode.AUTO
    private var currentCustomBridges: List<String> = emptyList()

    @Volatile private var startAttemptSeq = 0L

    private val rawControlListener = RawEventListener { keyword, data ->
        when (keyword) {
            "WARN", "ERR" -> {
                val safeData = sanitizeTorLogText(data)
                Log.w(TAG, "Tor [$keyword]: $safeData")
                _lastTorDiagnostic.value = "$keyword: ${safeData.take(120)}"
                diagnosticLogger?.record(
                    level = if (keyword == "ERR") DiagnosticLevel.ERROR else DiagnosticLevel.WARN,
                    component = DiagnosticComponent.TOR,
                    eventId = DiagnosticEventId.TOR_ERROR_OCCURRED,
                    operation = "tor_event_$keyword",
                    result = DiagnosticResult.FAILURE,
                    errorCode = keyword,
                    safeDetail = safeData,
                )
            }
            "CIRC" -> {
                if ("BUILT" in data) {
                    lastCircBuiltAtMs.set(System.currentTimeMillis())
                }
            }
            "HS_DESC" -> {
                val parts = data.trim().split(Regex("\\s+"))
                val action = parts.getOrNull(0).orEmpty()
                val detail = sanitizeTorLogText(parts.drop(2).joinToString(" ")).take(80)
                Log.w(TAG, "Tor HS_DESC: $action [ONION_REDACTED] $detail")
                if (action == "FAILED") {
                    _lastTorDiagnostic.value = "HS_DESC $action: $detail"
                    diagnosticLogger?.record(
                        level = DiagnosticLevel.WARN,
                        component = DiagnosticComponent.TOR,
                        eventId = DiagnosticEventId.TOR_ERROR_OCCURRED,
                        operation = "hs_desc_$action",
                        result = DiagnosticResult.FAILURE,
                        errorCode = "HS_DESC_FAILED",
                        safeDetail = detail,
                    )
                }
            }
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (stoppedExplicitly) return
            val binder = service as? TorService.LocalBinder ?: return
            torService = binder.service
            recoveryJob?.cancel()
            scope.launch(Dispatchers.IO) {
                configureAndBootstrap()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            torService = null
            bound = false
            listeningControlConnection = null
            rawTcpSocksPort = null
            _socksUnixPath.value = null
            httpConnectProxy?.stop()
            httpConnectProxy = null
            _httpProxyConfig.value = null
            _socksPort.value = null
            ptController.stopAll()
            if (!stoppedExplicitly && _status.value != TorStatus.STOPPED && _status.value != TorStatus.SLEEPING) {
                setTorStatus(TorStatus.ERROR, "service_disconnected")
                scheduleErrorRecovery()
            }
        }
    }

    fun start(
        selfIdentity: IdentityKeys,
        selfClientAuth: ClientAuthKeyPair,
        pairConfig: PairConfig?,
        onionRotationEnabled: Boolean,
        bridgeMode: StoredBridgeMode,
        customBridges: List<String>,
    ) {
        val nextBridgeSig = "${bridgeMode.name}|${customBridges.map { it.trim() }.filter { it.isNotEmpty() }.joinToString(";")}"
        val nextFp = "${selfIdentity.ed25519PrivateSeed.contentHashCode()}|${pairConfig?.partnerOnionAddress.orEmpty()}|$onionRotationEnabled|$nextBridgeSig"
        val activeState = _status.value == TorStatus.BOOTSTRAPPING ||
            _status.value == TorStatus.CONNECTED_DIRECT ||
            _status.value == TorStatus.CONNECTED_SNOWFLAKE ||
            _status.value == TorStatus.CONNECTED_OBFS4
        if (bound && torService != null && startedConfigFingerprint == nextFp && activeState && !isSleeping) {
            return
        }

        if (bridgeSignature != nextBridgeSig) {
            lastWorkingStep = null
            bridgeSignature = nextBridgeSig
        }
        stoppedExplicitly = false
        currentIdentity = selfIdentity
        currentPairConfig = pairConfig
        currentClientAuth = selfClientAuth
        currentOnionRotation = onionRotationEnabled
        currentBridgeMode = bridgeMode
        currentCustomBridges = customBridges
        startedConfigFingerprint = nextFp
        isSleeping = false

        val attemptSeq = ++startAttemptSeq
        setTorStatus(TorStatus.BOOTSTRAPPING, "start_${bridgeMode.name}")
        diagnosticLogger?.record(
            level = DiagnosticLevel.INFO,
            component = DiagnosticComponent.TOR,
            eventId = DiagnosticEventId.TOR_START_INITIATED,
            operation = "start_tor",
            result = DiagnosticResult.STATE,
            safeDetail = "mode=${bridgeMode.name}, rotation=$onionRotationEnabled",
        )
        scope.launch(Dispatchers.IO) {
            torMutex.withLock {
                if (stoppedExplicitly || attemptSeq != startAttemptSeq) return@withLock
                ensureServerSocket()
                rebuildPlanAndDirs(nowUtcMs = System.currentTimeMillis())
                writeBaseTorrc(bridgeMode, customBridges)

                if (!bound) {
                    val intent = Intent(context, TorService::class.java).apply {
                        action = TorService.ACTION_START
                    }
                    runCatching { context.startService(intent) }
                    bound = context.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
                } else {
                    val svc = torService
                    if (svc != null && svc.torControlConnection != null) {
                        configureAndBootstrapLocked(svc, forceReload = true, attemptSeq = attemptSeq)
                    }
                }
            }
        }
    }

    fun stop() {
        synchronized(lifecycleLock) {
            startAttemptSeq++
            stoppedExplicitly = true
            isSleeping = false
            recoveryJob?.cancel()
            bootstrapJob?.cancel()
            acceptJob?.cancel()
            startedConfigFingerprint = null
            listeningControlConnection = null
            lastWorkingStep = null
            currentIdentity?.zeroize()
            currentIdentity = null
            currentClientAuth?.zeroize()
            currentClientAuth = null
            currentPairConfig = null
            currentPlan?.selfServices?.forEach { it.onionSeed32.fill(0) }
            currentPlan = null
            currentBaseSpec = null
            currentActiveEpochs = emptySet()
            rawTcpSocksPort = null
            runCatching { serverSocket?.close() }
            serverSocket = null
            ptController.stopAll()
            httpConnectProxy?.stop()
            httpConnectProxy = null
            _httpProxyConfig.value = null
            _socksUnixPath.value = null
            if (bound) {
                runCatching { context.unbindService(serviceConnection) }
                bound = false
            }
            runCatching { context.stopService(Intent(context, TorService::class.java)) }
            torService = null
            _socksPort.value = null
            _lastTorDiagnostic.value = null
            diagnosticLogger?.updateStates(onionServiceState = "STOPPED")
            setTorStatus(TorStatus.STOPPED, "stop")
        }
    }

    suspend fun sleepNetwork() = withContext(Dispatchers.IO) {
        torMutex.withLock {
            isSleeping = true
            recoveryJob?.cancel()
            bootstrapJob?.cancel()
            val ctrl = torService?.torControlConnection ?: run {
                setTorStatus(TorStatus.SLEEPING, "sleep_no_ctrl")
                return@withContext
            }
            runCatching {
                ctrl.setConf("DisableNetwork", "1")
                ptController.stopAll()
            }
            setTorStatus(TorStatus.SLEEPING, "sleep_network")
        }
    }

    suspend fun wakeNetwork() = withContext(Dispatchers.IO) {
        val id = currentIdentity
        val ca = currentClientAuth
        if (id != null && ca != null && !bound) {
            start(
                selfIdentity = id,
                selfClientAuth = ca,
                pairConfig = currentPairConfig,
                onionRotationEnabled = currentOnionRotation,
                bridgeMode = currentBridgeMode,
                customBridges = currentCustomBridges,
            )
            return@withContext
        }
        if (torService?.torControlConnection == null) {
            return@withContext
        }
        torMutex.withLock {
            val curStatus = _status.value
            val alreadyWarm = !shouldRestartBootstrapOnWake(curStatus, isSleeping)
            isSleeping = false
            recoveryJob?.cancel()
            val ctrl = torService?.torControlConnection ?: return@withContext

            if (alreadyWarm) {
                val reloaded = refreshHiddenServicesIfEpochChanged(ctrl)
                if (!reloaded) {
                    registerPartnerClientAuth(ctrl)
                }
                runCatching { ctrl.signal("ACTIVE") }
                updateTcpSocksPortFromControl(ctrl)
                ensureHttpConnectProxyReady()
                return@withContext
            }

            setTorStatus(TorStatus.BOOTSTRAPPING, "wake_network")
            val reloaded = refreshHiddenServicesIfEpochChanged(ctrl)
            if (!reloaded) {
                registerPartnerClientAuth(ctrl)
            }
            val resumeStep = selectResumeStep()
            applyTransportStep(ctrl, resumeStep)
            runCatching {
                ctrl.setConf("DisableNetwork", "0")
                ctrl.signal("ACTIVE")
            }
            updateTcpSocksPortFromControl(ctrl)
            ensureHttpConnectProxyReady()
            monitorBootstrap(ctrl, requireFreshCircuit = true, initialStep = resumeStep)
        }
    }

    suspend fun forceWakeActiveSignal() = withContext(Dispatchers.IO) {
        val ctrl = torService?.torControlConnection ?: return@withContext
        runCatching {
            if (!isSleeping) {
                ctrl.setConf("DisableNetwork", "0")
            }
            ctrl.signal("ACTIVE")
        }
    }

    suspend fun onNetworkChanged() = withContext(Dispatchers.IO) {
        if (isSleeping || _status.value == TorStatus.SLEEPING || _status.value == TorStatus.STOPPED) {
            return@withContext
        }
        val id = currentIdentity
        val ca = currentClientAuth
        if (id != null && ca != null && !bound) {
            start(
                selfIdentity = id,
                selfClientAuth = ca,
                pairConfig = currentPairConfig,
                onionRotationEnabled = currentOnionRotation,
                bridgeMode = currentBridgeMode,
                customBridges = currentCustomBridges,
            )
            return@withContext
        }
        if (torService?.torControlConnection == null) {
            return@withContext
        }
        torMutex.withLock {
            val ctrl = torService?.torControlConnection ?: run {
                scheduleErrorRecovery()
                return@withContext
            }
            recoveryJob?.cancel()
            setTorStatus(TorStatus.BOOTSTRAPPING, "network_changed")
            val resumeStep = selectResumeStep()
            runCatching {
                ctrl.setConf("DisableNetwork", "1")
                ptController.stopAll()
                delay(300L)
                applyTransportStep(ctrl, resumeStep)
                ctrl.setConf("DisableNetwork", "0")
                ctrl.signal("ACTIVE")
                registerPartnerClientAuth(ctrl)
                ctrl.signal("NEWNYM")
            }
            updateTcpSocksPortFromControl(ctrl)
            switchToPrivateUnixSocksIfSupported(ctrl)
            ensureHttpConnectProxyReady()
            monitorBootstrap(ctrl, requireFreshCircuit = true, initialStep = resumeStep)
        }
    }

    suspend fun rotateExitCircuit() = withContext(Dispatchers.IO) {
        runCatching { torService?.torControlConnection?.signal("NEWNYM") }
    }

    suspend fun ensureEpochUpToDate() = withContext(Dispatchers.IO) {
        if (isSleeping || _status.value == TorStatus.STOPPED) return@withContext
        torMutex.withLock {
            val ctrl = torService?.torControlConnection ?: return@withContext
            refreshHiddenServicesIfEpochChanged(ctrl)
        }
    }

    fun dialPartner(onionAddress: String, port: Int = 80, connectTimeoutMs: Int = 25_000): Socket {
        val socket = dialTorSocks(targetHost = onionAddress, targetPort = port, timeoutMs = connectTimeoutMs)
        socket.soTimeout = SESSION_IDLE_READ_TIMEOUT_MS
        return socket
    }

    private fun dialTorSocks(targetHost: String, targetPort: Int, timeoutMs: Int = 25_000): Socket {
        val unixPath = _socksUnixPath.value
        if (!unixPath.isNullOrBlank()) {
            val sockExists = File(unixPath).exists()
            if (sockExists) {
                val unixResult = runCatching {
                    Socks5Connector.connectUnix(
                        unixSocketPath = unixPath,
                        targetHost = targetHost,
                        targetPort = targetPort,
                        timeoutMs = timeoutMs,
                    )
                }
                if (unixResult.isSuccess) return unixResult.getOrThrow()
                val err = unixResult.exceptionOrNull()!!
                if (err.message?.contains("No such file or directory", ignoreCase = true) != true) {
                    throw err
                }
            }
            // Socket file vanished or Tor did not finish binding unix socket: fall back cleanly to TCP loopback SOCKS.
            _socksUnixPath.value = null
            torService?.torControlConnection?.let { ctrl ->
                if (rawTcpSocksPort == null) {
                    runCatching { ctrl.setConf(listOf("SOCKSPort auto ExtendedErrors")) }
                }
                updateTcpSocksPortFromControl(ctrl)
            }
        }
        val tcpPort = rawTcpSocksPort?.takeIf { it in 1..65535 }
            ?: updateTcpSocksPortFromControl(torService?.torControlConnection)
            ?: rawTcpSocksPort?.takeIf { it in 1..65535 }
            ?: error("Tor SOCKS endpoint unavailable")
        return Socks5Connector.connect(
            socksHost = "127.0.0.1",
            socksPort = tcpPort,
            targetHost = targetHost,
            targetPort = targetPort,
            timeoutMs = timeoutMs,
        )
    }

    @Volatile
    private var rawTcpSocksPort: Int? = null

    private fun ensureServerSocket() {
        if (serverSocket != null && !serverSocket!!.isClosed) return
        val ss = ServerSocket(0, 16, Socks5Connector.ipv4Loopback())
        serverSocket = ss
        acceptJob?.cancel()
        acceptJob = scope.launch(Dispatchers.IO) {
            while (isActive && !ss.isClosed) {
                val client = runCatching { ss.accept() }.getOrNull() ?: break
                if (_incomingSockets.subscriptionCount.value == 0 || !_incomingSockets.tryEmit(client)) {
                    runCatching { client.close() }
                }
            }
        }
    }

    internal fun ensureAndGetLocalServerHostForTest(): String? {
        ensureServerSocket()
        return serverSocket?.inetAddress?.hostAddress
    }

    internal fun prepareTorrcForTest(
        selfIdentity: IdentityKeys,
        selfClientAuth: ClientAuthKeyPair,
        pairConfig: PairConfig,
        onionRotationEnabled: Boolean,
        targetTorrcFile: File,
        nowUtcMs: Long = System.currentTimeMillis(),
    ): String {
        ensureServerSocket()
        currentIdentity = selfIdentity
        currentClientAuth = selfClientAuth
        currentPairConfig = pairConfig
        currentOnionRotation = onionRotationEnabled
        rebuildPlanAndDirs(nowUtcMs)
        writeBaseTorrc(StoredBridgeMode.DIRECT_ONLY, emptyList(), targetTorrcFile)
        return targetTorrcFile.readText(Charsets.UTF_8)
    }

    private fun scheduleErrorRecovery() {
        if (stoppedExplicitly || isSleeping) return
        if (recoveryJob?.isActive == true) return
        recoveryJob = scope.launch(Dispatchers.IO) {
            delay(15_000L)
            if (isActive && !stoppedExplicitly && !isSleeping && _status.value == TorStatus.ERROR) {
                val id = currentIdentity
                val ca = currentClientAuth
                if (id != null && ca != null) {
                    if (bound && torService?.torControlConnection != null) {
                        onNetworkChanged()
                    } else if (!bound) {
                        start(
                            selfIdentity = id,
                            selfClientAuth = ca,
                            pairConfig = currentPairConfig,
                            onionRotationEnabled = currentOnionRotation,
                            bridgeMode = currentBridgeMode,
                            customBridges = currentCustomBridges,
                        )
                    } else {
                        configureAndBootstrap(forceReload = false)
                    }
                }
            }
        }
    }

    private fun rebuildPlanAndDirs(nowUtcMs: Long) {
        val id = currentIdentity ?: return
        val pair = currentPairConfig ?: return
        val plan = HiddenServicePlanner.plan(
            selfIdentity = id,
            pairConfig = pair,
            onionRotationEnabled = currentOnionRotation,
            nowUtcMs = nowUtcMs,
        )
        currentPlan?.selfServices?.forEach { it.onionSeed32.fill(0) }
        currentPlan = plan
        currentActiveEpochs = plan.selfServices.map { it.epochIndex }.toSet()

        // Publish baseline permanent hidden service ONLY when rotation is disabled;
        // when rotation is enabled, publish strictly epoch services for cross-day unlinkability.
        val baseSpec = if (!currentOnionRotation) {
            val baseAddr = CryptoEngine.ed25519SeedToTorV3Address(id.ed25519PrivateSeed)
            HiddenServiceSpec(
                epochIndex = 0L,
                onionSeed32 = id.ed25519PrivateSeed,
                onionAddress = baseAddr,
                partnerClientAuthPub32 = pair.partnerClientAuthX25519Pub,
            )
        } else {
            null
        }
        currentBaseSpec = baseSpec
        prepareHiddenServiceDirs(baseSpec, plan)
    }

    private fun prepareHiddenServiceDirs(baseSpec: HiddenServiceSpec?, plan: HiddenServicePlan) {
        val root = File(context.filesDir, "hs_v3").apply { mkdirs() }
        TorFilePermissions.restrictOwnerOnly(root, isDir = true)
        if (baseSpec != null) {
            TorHiddenServiceFiles.prepareDirectory(File(root, "base"), baseSpec)
        } else {
            runCatching { File(root, "base").deleteRecursively() }
        }
        val activeEpochDirs = if (currentOnionRotation) {
            plan.selfServices.map { "epoch_${it.epochIndex}" }.toSet()
        } else {
            emptySet()
        }
        root.listFiles()?.forEach { child ->
            if (child.isDirectory && child.name.startsWith("epoch_") && child.name !in activeEpochDirs) {
                runCatching { child.deleteRecursively() }
            }
        }
        if (currentOnionRotation) {
            plan.selfServices.forEach { spec ->
                val dir = File(root, "epoch_${spec.epochIndex}")
                TorHiddenServiceFiles.prepareDirectory(dir, spec)
            }
        }
        val ca = currentClientAuth
        val pair = currentPairConfig
        if (ca != null && pair != null) {
            val clientAuthDir = File(context.filesDir, "hs_client_auth")
            val allTargets = if (currentOnionRotation) {
                plan.partnerAddresses.distinct()
            } else {
                listOf(pair.partnerOnionAddress)
            }
            TorClientAuthFiles.prepareDirectory(
                authDir = clientAuthDir,
                partnerOnionAddresses = allTargets,
                selfClientAuthPrivateKey32 = ca.privateKey,
            )
        }
        val hsMode = if (currentOnionRotation) "epoch(${activeEpochDirs.size})" else "base"
        diagnosticLogger?.updateStates(onionServiceState = "$hsMode, clientAuth=${ca != null && pair != null}")
        diagnosticLogger?.record(
            level = DiagnosticLevel.INFO,
            component = DiagnosticComponent.TOR,
            eventId = DiagnosticEventId.ONION_SERVICE_CONFIGURED,
            operation = "configure_hs_$hsMode",
            result = DiagnosticResult.SUCCESS,
            safeDetail = "clientAuth=${ca != null && pair != null}",
        )
    }

    private fun refreshHiddenServicesIfEpochChanged(ctrl: TorControlConnection): Boolean {
        if (!currentOnionRotation || currentIdentity == null || currentPairConfig == null) return false
        val expectedEpochs = CryptoEngine.activeEpochIndices(System.currentTimeMillis()).toSet()
        if (expectedEpochs == currentActiveEpochs) return false

        rebuildPlanAndDirs(System.currentTimeMillis())
        writeBaseTorrc(currentBridgeMode, currentCustomBridges)
        runCatching {
            ctrl.signal("RELOAD")
            registerPartnerClientAuth(ctrl)
        }
        updateTcpSocksPortFromControl(ctrl)
        switchToPrivateUnixSocksIfSupported(ctrl)
        ensureHttpConnectProxyReady()
        return true
    }

    private fun writeBaseTorrc(
        mode: StoredBridgeMode,
        customBridges: List<String>,
        overrideTorrcFile: File? = null,
    ) {
        val localPort = serverSocket?.localPort ?: return
        val torrcFile = overrideTorrcFile ?: TorService.getTorrc(context)
        torrcFile.parentFile?.mkdirs()

        val sb = StringBuilder()
        sb.appendLine("SOCKSPort auto ExtendedErrors")
        sb.appendLine("HTTPTunnelPort 0")
        sb.appendLine("AvoidDiskWrites 1")
        sb.appendLine("DormantCanceledByStartup 1")
        sb.appendLine("DisableNetwork ${if (isSleeping) 1 else 0}")
        val clientAuthDir = File(context.filesDir, "hs_client_auth").apply { mkdirs() }
        TorFilePermissions.restrictOwnerOnly(clientAuthDir, isDir = true)
        sb.appendLine("ClientOnionAuthDir ${clientAuthDir.absolutePath}")

        if (!currentOnionRotation && currentBaseSpec != null) {
            val baseDir = File(context.filesDir, "hs_v3/base")
            sb.appendLine("HiddenServiceDir ${baseDir.absolutePath}")
            sb.appendLine("HiddenServiceVersion 3")
            sb.appendLine("HiddenServicePort 80 127.0.0.1:$localPort")
        }

        if (currentOnionRotation) {
            currentPlan?.selfServices?.forEach { spec ->
                val dir = File(context.filesDir, "hs_v3/epoch_${spec.epochIndex}")
                sb.appendLine("HiddenServiceDir ${dir.absolutePath}")
                sb.appendLine("HiddenServiceVersion 3")
                sb.appendLine("HiddenServicePort 80 127.0.0.1:$localPort")
            }
        }

        val initial = TorBootstrapCascadePolicy.selectResumeTransport(
            mode = mode,
            lastWorkingStep = lastWorkingStep,
            customBridges = customBridges,
        )
        if (initial !is TransportStep.DIRECT) {
            runCatching { buildBridgeConfigLinesOrThrow(initial) }
                .getOrNull()
                ?.forEach { sb.appendLine(it) }
        }
        torrcFile.writeText(sb.toString(), Charsets.UTF_8)
    }

    private suspend fun configureAndBootstrap(
        forceReload: Boolean = false,
        attemptSeq: Long = startAttemptSeq,
    ) {
        val svc = torService ?: return
        var attempts = 0
        while (!stoppedExplicitly && (svc.torControlConnection == null || svc.socksPort <= 0) && attempts < 60) {
            delay(200L)
            attempts++
        }
        torMutex.withLock {
            if (stoppedExplicitly || attemptSeq != startAttemptSeq || torService !== svc) return@withLock
            configureAndBootstrapLocked(svc, forceReload = forceReload, attemptSeq = attemptSeq)
        }
    }

    private suspend fun configureAndBootstrapLocked(
        svc: TorService,
        forceReload: Boolean,
        attemptSeq: Long,
    ) {
        if (stoppedExplicitly || attemptSeq != startAttemptSeq) return
        val ctrl = svc.torControlConnection ?: run {
            setTorStatus(TorStatus.ERROR, "control_connection_timeout")
            _lastTorDiagnostic.value = "Tor ControlConnection timeout"
            scheduleErrorRecovery()
            return
        }

        attachDiagnosticsListener(ctrl)
        updateTcpSocksPortFromControl(ctrl)

        if (forceReload) {
            runCatching { ctrl.signal("RELOAD") }
                .onFailure { Log.w(TAG, "Tor RELOAD failed: ${sanitizeTorLogText(it.message.orEmpty())}") }
            updateTcpSocksPortFromControl(ctrl)
        }
        switchToPrivateUnixSocksIfSupported(ctrl)
        ensureHttpConnectProxyReady()
        registerPartnerClientAuth(ctrl)
        Log.w(
            TAG,
            "Tor control ready: mode=${if (currentOnionRotation) "epoch" else "base"} targets=${currentPlan?.partnerAddresses?.size ?: 0} localPort=${serverSocket?.localPort}",
        )
        val step = selectResumeStep()
        applyTransportStep(ctrl, step)
        runCatching { ctrl.signal("ACTIVE") }
        monitorBootstrap(ctrl, requireFreshCircuit = forceReload, initialStep = step)
    }

    private fun attachDiagnosticsListener(ctrl: TorControlConnection) {
        if (listeningControlConnection === ctrl) return
        listeningControlConnection = ctrl
        runCatching {
            ctrl.addRawEventListener(rawControlListener)
            ctrl.setEvents(listOf("CIRC", "STATUS_CLIENT", "HS_DESC", "WARN", "ERR"))
        }.onFailure {
            Log.w(TAG, "Failed to subscribe Tor diagnostics events: ${sanitizeTorLogText(it.message.orEmpty())}")
        }
    }

    private fun switchToPrivateUnixSocksIfSupported(ctrl: TorControlConnection): Boolean {
        val sockDir = File(context.filesDir, "tor_sock").apply { mkdirs() }
        TorFilePermissions.restrictOwnerOnly(sockDir, isDir = true)
        val sockFile = File(sockDir, "s")
        val path = sockFile.absolutePath
        if (path.toByteArray(Charsets.UTF_8).size > 96 || ' ' in path) {
            _socksUnixPath.value = null
            return false
        }
        val existingListeners = runCatching { ctrl.getInfo("net/listeners/socks").orEmpty() }.getOrDefault("")
        if ("unix:$path" in existingListeners && sockFile.exists()) {
            _socksUnixPath.value = path
            return true
        }
        val configured = runCatching {
            runCatching { sockFile.delete() }
            ctrl.setConf(listOf("SOCKSPort unix:$path ExtendedErrors"))
            val listeners = ctrl.getInfo("net/listeners/socks").orEmpty()
            "unix:" in listeners && sockFile.exists()
        }.getOrDefault(false)
        if (configured) {
            _socksUnixPath.value = path
            return true
        }
        runCatching { ctrl.setConf(listOf("SOCKSPort auto ExtendedErrors")) }
        updateTcpSocksPortFromControl(ctrl)
        _socksUnixPath.value = null
        return false
    }

    private fun updateTcpSocksPortFromControl(ctrl: TorControlConnection?): Int? {
        val rawInfo = runCatching { ctrl?.getInfo("net/listeners/socks") }.getOrNull()
        val fromCtrl = parseSocksPortFromGetInfo(rawInfo)
        val resolved = fromCtrl ?: if (_socksUnixPath.value == null && (rawInfo == null || "unix:" !in rawInfo)) {
            torService?.socksPort?.takeIf { it in 1..65535 }
        } else {
            null
        }
        rawTcpSocksPort = resolved
        return resolved
    }

    private fun ensureHttpConnectProxyReady() {
        val hasUpstream = !_socksUnixPath.value.isNullOrBlank() || (rawTcpSocksPort in 1..65535)
        if (!hasUpstream) {
            _socksPort.value = null
            return
        }
        val relay = httpConnectProxy ?: LocalTorHttpConnectProxy { host, port ->
            dialTorSocks(targetHost = host, targetPort = port)
        }.also { httpConnectProxy = it }
        val cfg = relay.start()
        _httpProxyConfig.value = cfg
        _socksPort.value = rawTcpSocksPort ?: cfg.port
    }

    private fun setTorStatus(next: TorStatus, reason: String) {
        if (_status.value != next) {
            _status.value = next
            diagnosticLogger?.updateStates(torState = next.name)
            diagnosticLogger?.record(
                level = if (next == TorStatus.ERROR) DiagnosticLevel.ERROR else DiagnosticLevel.INFO,
                component = DiagnosticComponent.TOR,
                eventId = DiagnosticEventId.TOR_STATE_CHANGED,
                operation = reason,
                result = if (next == TorStatus.ERROR) DiagnosticResult.FAILURE else DiagnosticResult.STATE,
                safeDetail = "status=${next.name}",
            )
        }
    }

    private fun registerPartnerClientAuth(ctrl: TorControlConnection) {
        val plan = currentPlan ?: return
        val pair = currentPairConfig ?: return
        val ca = currentClientAuth ?: return
        val b64Priv = CryptoEngine.x25519KeyToTorBase64(ca.privateKey)
        val allTargets = if (currentOnionRotation) {
            plan.partnerAddresses.distinct()
        } else {
            listOf(pair.partnerOnionAddress)
        }
        allTargets.forEach { onion ->
            val host56 = onion.lowercase().removeSuffix(".onion")
            runCatching {
                ctrl.onionClientAuthAdd(host56, b64Priv, "partner")
            }.onFailure { err ->
                Log.w(TAG, "onionClientAuthAdd: ${sanitizeTorLogText(err.message.orEmpty())}")
            }
        }
    }

    private fun selectResumeStep(): TransportStep =
        TorBootstrapCascadePolicy.selectResumeTransport(
            mode = currentBridgeMode,
            lastWorkingStep = lastWorkingStep,
            customBridges = currentCustomBridges,
        )

    private fun buildBridgeConfigLinesOrThrow(step: TransportStep): List<String> = when (step) {
        TransportStep.DIRECT -> {
            ptController.stopAll()
            listOf("UseBridges 0")
        }
        TransportStep.SNOWFLAKE -> {
            val ep = ptController.startTransport(IPtProxy.Snowflake)
                ?: error("Snowflake transport failed to bind SOCKS endpoint")
            listOf(
                "UseBridges 1",
                "ClientTransportPlugin snowflake socks5 ${ep.first}:${ep.second}",
                "Bridge ${BuiltInBridges.SNOWFLAKE_BRIDGE_LINE}",
            )
        }
        is TransportStep.OBFS4 -> {
            val ep = ptController.startTransport(IPtProxy.Obfs4)
                ?: error("obfs4 transport failed to bind SOCKS endpoint")
            buildList {
                add("UseBridges 1")
                add("ClientTransportPlugin obfs4 socks5 ${ep.first}:${ep.second}")
                step.bridgeLines.forEach { add("Bridge $it") }
            }
        }
    }

    internal fun buildBridgeConfigLines(step: TransportStep): List<String> =
        runCatching { buildBridgeConfigLinesOrThrow(step) }.getOrElse { listOf("UseBridges 0") }

    internal fun applyTransportStepWithLines(ctrl: TorControlConnection, lines: List<String>): Result<Unit> =
        runCatching {
            require(lines.isNotEmpty()) { "Empty Tor configuration lines" }
            // jtorctl setConf(Collection) splits each string on first ASCII space (' '), NOT '='.
            ctrl.setConf(lines)
        }

    private fun applyTransportStep(ctrl: TorControlConnection, step: TransportStep): Boolean {
        val label = stepSafeLabel(step)
        val result = runCatching {
            val lines = buildBridgeConfigLinesOrThrow(step)
            applyTransportStepWithLines(ctrl, lines).getOrThrow()
        }
        result.onFailure { err ->
            val safeMsg = sanitizeTorLogText(err.message.orEmpty())
            Log.w(TAG, "applyTransportStep($label) failed: $safeMsg")
            _lastTorDiagnostic.value = "Bridge config error ($label): $safeMsg"
        }
        return result.isSuccess
    }

    private fun stepSafeLabel(step: TransportStep): String = when (step) {
        TransportStep.DIRECT -> "DIRECT"
        TransportStep.SNOWFLAKE -> "SNOWFLAKE"
        is TransportStep.OBFS4 -> "OBFS4(${step.bridgeLines.size})"
    }

    private fun monitorBootstrap(
        ctrl: TorControlConnection,
        requireFreshCircuit: Boolean,
        initialStep: TransportStep,
    ) {
        bootstrapJob?.cancel()
        bootstrapJob = scope.launch(Dispatchers.IO) {
            val startedAt = System.currentTimeMillis()
            var activeStep = initialStep
            var lastSwitchAtMs = startedAt
            val triedKeys = mutableSetOf(TorBootstrapCascadePolicy.stepKey(initialStep))
            while (isActive && !isSleeping) {
                val info = runCatching { ctrl.getInfo("status/bootstrap-phase") }.getOrNull().orEmpty()
                updateTcpSocksPortFromControl(ctrl)
                ensureHttpConnectProxyReady()

                val elapsed = System.currentTimeMillis() - startedAt
                val stepElapsed = System.currentTimeMillis() - lastSwitchAtMs
                val ready = if ("PROGRESS=100" in info) {
                    if (!requireFreshCircuit) {
                        true
                    } else {
                        val liveness = runCatching { ctrl.getInfo("network-liveness") }.getOrNull().orEmpty()
                        val circuits = runCatching { ctrl.getInfo("circuit-status") }.getOrNull().orEmpty()
                        val freshBuilt = lastCircBuiltAtMs.get() >= startedAt
                        "up" in liveness.lowercase() && (freshBuilt || ("BUILT" in circuits && elapsed >= 15_000L))
                    }
                } else {
                    false
                }

                if (ready) {
                    lastWorkingStep = activeStep
                    val nextStatus = when (activeStep) {
                        TransportStep.DIRECT -> TorStatus.CONNECTED_DIRECT
                        TransportStep.SNOWFLAKE -> TorStatus.CONNECTED_SNOWFLAKE
                        is TransportStep.OBFS4 -> TorStatus.CONNECTED_OBFS4
                    }
                    setTorStatus(nextStatus, "bootstrap_100")
                    diagnosticLogger?.record(
                        level = DiagnosticLevel.INFO,
                        component = DiagnosticComponent.TOR,
                        eventId = DiagnosticEventId.TOR_BOOTSTRAP_COMPLETED,
                        operation = "bootstrap_${stepSafeLabel(activeStep)}",
                        result = DiagnosticResult.SUCCESS,
                        durationMs = elapsed,
                    )
                    return@launch
                }

                if (currentBridgeMode == StoredBridgeMode.AUTO) {
                    val thresholdMs = if (triedKeys.size == 1) {
                        TorBootstrapCascadePolicy.DEFAULT_DIRECT_TIMEOUT_MS
                    } else {
                        25_000L
                    }
                    if (stepElapsed > thresholdMs) {
                        if (activeStep !is TransportStep.DIRECT && lastWorkingStep != null) {
                            lastWorkingStep = null
                        }
                        var candidate = TorBootstrapCascadePolicy.nextCascadeStep(
                            mode = StoredBridgeMode.AUTO,
                            triedKeys = triedKeys,
                            customBridges = currentCustomBridges,
                        )
                        while (candidate != null) {
                            triedKeys += TorBootstrapCascadePolicy.stepKey(candidate)
                            if (applyTransportStep(ctrl, candidate)) {
                                activeStep = candidate
                                lastSwitchAtMs = System.currentTimeMillis()
                                break
                            }
                            candidate = TorBootstrapCascadePolicy.nextCascadeStep(
                                mode = StoredBridgeMode.AUTO,
                                triedKeys = triedKeys,
                                customBridges = currentCustomBridges,
                            )
                        }
                    }
                }

                val overallTimeoutMs = if (triedKeys.size > 1) 115_000L else 90_000L
                if (elapsed > overallTimeoutMs) {
                    lastWorkingStep = null
                    setTorStatus(TorStatus.ERROR, "bootstrap_timeout")
                    diagnosticLogger?.record(
                        level = DiagnosticLevel.ERROR,
                        component = DiagnosticComponent.TOR,
                        eventId = DiagnosticEventId.TOR_ERROR_OCCURRED,
                        operation = "bootstrap_${stepSafeLabel(activeStep)}",
                        result = DiagnosticResult.TIMEOUT,
                        errorCode = "BOOTSTRAP_TIMEOUT",
                        durationMs = elapsed,
                    )
                    scheduleErrorRecovery()
                    return@launch
                }
                delay(1_000L)
            }
        }
    }

    companion object {
        private const val TAG = "TorTransportManager"
        const val SESSION_IDLE_READ_TIMEOUT_MS = 120_000
        private val LISTENER_PORT_REGEX = Regex(""":(\d+)\b""")
        private val ONION_ADDR_REGEX = Regex("""\b([a-z2-7]{56})(?:\.onion)?\b""", RegexOption.IGNORE_CASE)

        internal fun shouldRestartBootstrapOnWake(status: TorStatus, isSleeping: Boolean): Boolean =
            isSleeping ||
                status == TorStatus.SLEEPING ||
                status == TorStatus.STOPPED ||
                status == TorStatus.ERROR

        internal fun sanitizeTorLogText(raw: String): String =
            DiagnosticPrivacyFilter.sanitizeText(raw)

        internal fun parseSocksPortFromGetInfo(raw: String?): Int? {
            if (raw.isNullOrBlank()) return null
            val ports = LISTENER_PORT_REGEX.findAll(raw)
                .mapNotNull { it.groupValues[1].toIntOrNull() }
                .filter { it in 1..65535 }
                .toList()
            return ports.lastOrNull()
        }
    }
}
