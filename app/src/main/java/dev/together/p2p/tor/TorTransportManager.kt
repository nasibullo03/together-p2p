package dev.together.p2p.tor

import IPtProxy.IPtProxy
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import dev.together.p2p.crypto.ClientAuthKeyPair
import dev.together.p2p.crypto.CryptoEngine
import dev.together.p2p.crypto.IdentityKeys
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
import kotlinx.coroutines.withContext
import net.freehaven.tor.control.TorControlConnection
import org.torproject.jni.TorService
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket

class TorTransportManager(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    private val ptController = PluggableTransportController(context)

    private val _status = MutableStateFlow(TorStatus.STOPPED)
    val status: StateFlow<TorStatus> = _status.asStateFlow()

    private val _socksPort = MutableStateFlow<Int?>(null)
    val socksPort: StateFlow<Int?> = _socksPort.asStateFlow()

    private val _incomingSockets = MutableSharedFlow<Socket>(extraBufferCapacity = 8)
    val incomingSockets: SharedFlow<Socket> = _incomingSockets.asSharedFlow()

    @Volatile private var torService: TorService? = null
    @Volatile private var bound = false
    @Volatile private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    private var bootstrapJob: Job? = null

    private var currentPlan: HiddenServicePlan? = null
    private var currentClientAuth: ClientAuthKeyPair? = null
    private var currentBridgeMode: StoredBridgeMode = StoredBridgeMode.AUTO
    private var currentCustomBridges: List<String> = emptyList()

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? TorService.LocalBinder ?: return
            torService = binder.service
            scope.launch(Dispatchers.IO) {
                configureAndBootstrap()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            torService = null
            _socksPort.value = null
            if (_status.value != TorStatus.STOPPED && _status.value != TorStatus.SLEEPING) {
                _status.value = TorStatus.ERROR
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
        currentClientAuth = selfClientAuth
        currentBridgeMode = bridgeMode
        currentCustomBridges = customBridges

        ensureServerSocket()
        if (pairConfig != null) {
            currentPlan = HiddenServicePlanner.plan(
                selfIdentity = selfIdentity,
                pairConfig = pairConfig,
                onionRotationEnabled = onionRotationEnabled,
            )
            prepareHiddenServiceDirs(currentPlan!!)
        }

        writeBaseTorrc(bridgeMode, customBridges)

        if (!bound) {
            _status.value = TorStatus.BOOTSTRAPPING
            val intent = Intent(context, TorService::class.java).apply {
                action = TorService.ACTION_START
            }
            context.startService(intent)
            bound = context.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        } else {
            scope.launch(Dispatchers.IO) {
                configureAndBootstrap()
            }
        }
    }

    fun stop() {
        bootstrapJob?.cancel()
        acceptJob?.cancel()
        runCatching { serverSocket?.close() }
        serverSocket = null
        ptController.stopAll()
        if (bound) {
            runCatching { context.unbindService(serviceConnection) }
            bound = false
        }
        runCatching { context.stopService(Intent(context, TorService::class.java)) }
        torService = null
        _socksPort.value = null
        _status.value = TorStatus.STOPPED
    }

    suspend fun sleepNetwork() = withContext(Dispatchers.IO) {
        val ctrl = torService?.torControlConnection ?: return@withContext
        runCatching {
            ctrl.setConf("DisableNetwork", "1")
            ptController.stopAll()
            _status.value = TorStatus.SLEEPING
        }
    }

    suspend fun wakeNetwork() = withContext(Dispatchers.IO) {
        val ctrl = torService?.torControlConnection ?: return@withContext
        _status.value = TorStatus.BOOTSTRAPPING
        applyTransportStep(ctrl, selectInitialStep())
        runCatching { ctrl.setConf("DisableNetwork", "0") }
        monitorBootstrap(ctrl)
    }

    suspend fun onNetworkChanged() = withContext(Dispatchers.IO) {
        val ctrl = torService?.torControlConnection ?: return@withContext
        if (_status.value == TorStatus.SLEEPING || _status.value == TorStatus.STOPPED) return@withContext
        runCatching {
            ctrl.signal("NEWNYM")
        }
    }

    suspend fun rotateExitCircuit() = withContext(Dispatchers.IO) {
        runCatching { torService?.torControlConnection?.signal("NEWNYM") }
    }

    fun dialPartner(onionAddress: String, port: Int = 80, connectTimeoutMs: Int = 25_000): Socket {
        val sp = _socksPort.value ?: error("Tor SOCKS port unavailable")
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress(InetAddress.getLoopbackAddress(), sp))
        val socket = Socket(proxy)
        socket.soTimeout = 30_000
        socket.connect(InetSocketAddress.createUnresolved(onionAddress, port), connectTimeoutMs)
        return socket
    }

    private fun ensureServerSocket() {
        if (serverSocket != null && !serverSocket!!.isClosed) return
        val ss = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        serverSocket = ss
        acceptJob?.cancel()
        acceptJob = scope.launch(Dispatchers.IO) {
            while (isActive && !ss.isClosed) {
                val client = runCatching { ss.accept() }.getOrNull() ?: break
                _incomingSockets.tryEmit(client)
            }
        }
    }

    private fun prepareHiddenServiceDirs(plan: HiddenServicePlan) {
        val root = File(context.filesDir, "hs_v3").apply { mkdirs() }
        plan.selfServices.forEach { spec ->
            val dir = File(root, "epoch_${spec.epochIndex}")
            TorHiddenServiceFiles.prepareDirectory(dir, spec)
        }
    }

    private fun writeBaseTorrc(mode: StoredBridgeMode, customBridges: List<String>) {
        val localPort = serverSocket?.localPort ?: return
        val torrcFile = TorService.getTorrc(context)
        torrcFile.parentFile?.mkdirs()

        val sb = StringBuilder()
        sb.appendLine("SOCKSPort auto")
        sb.appendLine("AvoidDiskWrites 1")
        sb.appendLine("DisableNetwork 0")

        currentPlan?.selfServices?.forEach { spec ->
            val dir = File(context.filesDir, "hs_v3/epoch_${spec.epochIndex}")
            sb.appendLine("HiddenServiceDir ${dir.absolutePath}")
            sb.appendLine("HiddenServiceVersion 3")
            sb.appendLine("HiddenServicePort 80 127.0.0.1:$localPort")
        }

        val initial = TorBootstrapCascadePolicy.selectTransport(mode, 0L, customBridges = customBridges)
        if (initial !is TransportStep.DIRECT) {
            val ptLine = buildBridgeConfigLines(initial)
            ptLine.forEach { sb.appendLine(it) }
        }
        torrcFile.writeText(sb.toString(), Charsets.UTF_8)
    }

    private suspend fun configureAndBootstrap() {
        val svc = torService ?: return
        var attempts = 0
        while (svc.torControlConnection == null && attempts < 40) {
            delay(250L)
            attempts++
        }
        val ctrl = svc.torControlConnection ?: run {
            _status.value = TorStatus.ERROR
            return
        }

        val socks = svc.socksPort
        if (socks > 0) _socksPort.value = socks

        registerPartnerClientAuth(ctrl)
        val step = selectInitialStep()
        applyTransportStep(ctrl, step)
        monitorBootstrap(ctrl)
    }

    private fun registerPartnerClientAuth(ctrl: TorControlConnection) {
        val plan = currentPlan ?: return
        val ca = currentClientAuth ?: return
        val b64Priv = CryptoEngine.x25519KeyToTorBase64(ca.privateKey)
        plan.partnerAddresses.forEach { onion ->
            val host56 = onion.removeSuffix(".onion")
            runCatching {
                ctrl.onionClientAuthAdd(host56, b64Priv, "partner")
            }
        }
    }

    private fun selectInitialStep(): TransportStep =
        TorBootstrapCascadePolicy.selectTransport(
            mode = currentBridgeMode,
            directElapsedMs = 0L,
            customBridges = currentCustomBridges,
        )

    private fun buildBridgeConfigLines(step: TransportStep): List<String> = when (step) {
        TransportStep.DIRECT -> listOf("UseBridges 0")
        TransportStep.SNOWFLAKE -> {
            val ep = ptController.startTransport(IPtProxy.Snowflake)
            if (ep != null) {
                listOf(
                    "UseBridges 1",
                    "ClientTransportPlugin snowflake socks5 ${ep.first}:${ep.second}",
                    "Bridge ${BuiltInBridges.SNOWFLAKE_BRIDGE_LINE}",
                )
            } else {
                listOf("UseBridges 0")
            }
        }
        is TransportStep.OBFS4 -> {
            val ep = ptController.startTransport(IPtProxy.Obfs4)
            if (ep != null) {
                buildList {
                    add("UseBridges 1")
                    add("ClientTransportPlugin obfs4 socks5 ${ep.first}:${ep.second}")
                    step.bridgeLines.forEach { add("Bridge $it") }
                }
            } else {
                listOf("UseBridges 0")
            }
        }
    }

    private fun applyTransportStep(ctrl: TorControlConnection, step: TransportStep) {
        runCatching {
            when (step) {
                TransportStep.DIRECT -> ctrl.setConf("UseBridges", "0")
                TransportStep.SNOWFLAKE -> {
                    val lines = buildBridgeConfigLines(step)
                    ctrl.setConf(lines.map { it.replaceFirst(' ', '=') })
                }
                is TransportStep.OBFS4 -> {
                    val lines = buildBridgeConfigLines(step)
                    ctrl.setConf(lines.map { it.replaceFirst(' ', '=') })
                }
            }
        }
    }

    private fun monitorBootstrap(ctrl: TorControlConnection) {
        bootstrapJob?.cancel()
        bootstrapJob = scope.launch(Dispatchers.IO) {
            val startedAt = System.currentTimeMillis()
            var switchedToBridge = false
            while (isActive) {
                val info = runCatching { ctrl.getInfo("status/bootstrap-phase") }.getOrNull().orEmpty()
                val sp = torService?.socksPort ?: 0
                if (sp > 0) _socksPort.value = sp

                if ("PROGRESS=100" in info) {
                    val step = if (switchedToBridge) {
                        TorBootstrapCascadePolicy.selectTransport(
                            currentBridgeMode,
                            TorBootstrapCascadePolicy.DEFAULT_DIRECT_TIMEOUT_MS + 1L,
                            customBridges = currentCustomBridges,
                        )
                    } else {
                        selectInitialStep()
                    }
                    _status.value = when (step) {
                        TransportStep.DIRECT -> TorStatus.CONNECTED_DIRECT
                        TransportStep.SNOWFLAKE -> TorStatus.CONNECTED_SNOWFLAKE
                        is TransportStep.OBFS4 -> TorStatus.CONNECTED_OBFS4
                    }
                    return@launch
                }

                val elapsed = System.currentTimeMillis() - startedAt
                if (!switchedToBridge && currentBridgeMode == StoredBridgeMode.AUTO &&
                    elapsed > TorBootstrapCascadePolicy.DEFAULT_DIRECT_TIMEOUT_MS
                ) {
                    switchedToBridge = true
                    val next = TorBootstrapCascadePolicy.selectTransport(
                        mode = StoredBridgeMode.AUTO,
                        directElapsedMs = elapsed,
                        customBridges = currentCustomBridges,
                    )
                    applyTransportStep(ctrl, next)
                }

                if (elapsed > 90_000L) {
                    _status.value = TorStatus.ERROR
                    return@launch
                }
                delay(1_000L)
            }
        }
    }
}
