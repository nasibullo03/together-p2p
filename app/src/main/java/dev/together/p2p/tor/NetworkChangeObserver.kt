package dev.together.p2p.tor

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import dev.together.p2p.diagnostics.DiagnosticComponent
import dev.together.p2p.diagnostics.DiagnosticEventId
import dev.together.p2p.diagnostics.DiagnosticLevel
import dev.together.p2p.diagnostics.DiagnosticLogger
import dev.together.p2p.diagnostics.DiagnosticResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class NetworkChangeObserver(
    private val context: Context,
    private val scope: CoroutineScope,
    private val diagnosticLogger: DiagnosticLogger? = null,
    private val onNetworkChanged: suspend () -> Unit,
) {
    private val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val stateLock = Any()
    private var debounceJob: Job? = null
    private var registered = false
    private var baselineRecorded = false
    private var lastNetworkKey: String? = null
    private var lastNetworkHandle: Long? = null
    private var hadLossSinceChange = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (!synchronized(stateLock) { registered }) return
            val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
            if (caps == null || caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                processNetworkSignal(buildKey(network, caps), isLoss = false, networkHandle = network.networkHandle, capsWasNull = caps == null)
            }
        }

        override fun onLost(network: Network) {
            val shouldForward = synchronized(stateLock) {
                if (!registered) return@synchronized false
                val lostHandle = network.networkHandle
                val activeHandle = runCatching { cm.activeNetwork?.networkHandle }.getOrNull()
                // Ignore loss of a superseded interface during make-before-break handoff
                lastNetworkHandle == null || lostHandle == lastNetworkHandle || activeHandle == null
            }
            if (shouldForward) {
                processNetworkSignal(null, isLoss = true)
            }
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            if (!synchronized(stateLock) { registered }) return
            if (networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                processNetworkSignal(buildKey(network, networkCapabilities), isLoss = false, networkHandle = network.networkHandle)
            }
        }
    }

    fun start() {
        val shouldRegister = synchronized(stateLock) {
            if (registered) return@synchronized false
            registered = true
            val activeNet = runCatching { cm.activeNetwork }.getOrNull()
            val activeCaps = activeNet?.let { runCatching { cm.getNetworkCapabilities(it) }.getOrNull() }
            val activeUsable = activeCaps == null || activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            if (activeNet != null && activeUsable) {
                baselineRecorded = true
                lastNetworkKey = buildKey(activeNet, activeCaps)
                lastNetworkHandle = activeNet.networkHandle
                hadLossSinceChange = false
            } else {
                baselineRecorded = true
                lastNetworkKey = null
                lastNetworkHandle = null
                hadLossSinceChange = true
            }
            true
        }
        if (!shouldRegister) return
        val registeredDefault = runCatching {
            cm.registerDefaultNetworkCallback(callback)
            true
        }.getOrDefault(false)
        if (!registeredDefault) {
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            runCatching { cm.registerNetworkCallback(req, callback) }
        }
    }

    fun stop() {
        val wasRegistered = synchronized(stateLock) {
            if (!registered) return@synchronized false
            registered = false
            debounceJob?.cancel()
            debounceJob = null
            baselineRecorded = false
            lastNetworkKey = null
            lastNetworkHandle = null
            hadLossSinceChange = false
            true
        }
        if (wasRegistered) {
            runCatching { cm.unregisterNetworkCallback(callback) }
        }
    }

    internal fun processNetworkSignalForTest(
        networkKey: String?,
        isLoss: Boolean,
        initialOffline: Boolean = false,
    ) {
        if (initialOffline) {
            synchronized(stateLock) {
                baselineRecorded = true
                lastNetworkKey = null
                hadLossSinceChange = true
            }
            if (networkKey == null && !isLoss) return
        }
        processNetworkSignal(networkKey, isLoss)
    }

    private fun processNetworkSignal(
        networkKey: String?,
        isLoss: Boolean,
        networkHandle: Long? = null,
        capsWasNull: Boolean = false,
    ) {
        val shouldNotify = synchronized(stateLock) {
            if (isLoss) {
                hadLossSinceChange = true
                diagnosticLogger?.record(
                    level = DiagnosticLevel.INFO,
                    component = DiagnosticComponent.NETWORK,
                    eventId = DiagnosticEventId.NETWORK_INTERFACE_CHANGED,
                    operation = "NETWORK_LOST",
                    result = DiagnosticResult.STATE,
                )
                return@synchronized false
            }
            if (networkKey == null) return@synchronized false
            if (capsWasNull && networkHandle != null && networkHandle == lastNetworkHandle && lastNetworkKey != null) {
                return@synchronized false
            }
            if (!baselineRecorded) {
                baselineRecorded = true
                lastNetworkKey = networkKey
                lastNetworkHandle = networkHandle
                hadLossSinceChange = false
                return@synchronized false
            }
            if (!hadLossSinceChange && networkKey == lastNetworkKey) {
                return@synchronized false
            }
            lastNetworkKey = networkKey
            lastNetworkHandle = networkHandle
            hadLossSinceChange = false
            true
        }
        if (shouldNotify) {
            val transportType = networkKey?.substringAfter(':', "NET") ?: "NET"
            diagnosticLogger?.record(
                level = DiagnosticLevel.INFO,
                component = DiagnosticComponent.NETWORK,
                eventId = DiagnosticEventId.NETWORK_TRANSPORT_SWITCHED,
                operation = "NETWORK_SWITCH",
                result = DiagnosticResult.SUCCESS,
                safeDetail = "transport=$transportType",
            )
            triggerDebounced()
        }
    }

    private fun buildKey(network: Network, caps: NetworkCapabilities?): String {
        val transport = when {
            caps == null -> "NET"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WIFI"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "CELL"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ETH"
            else -> "OTHER"
        }
        return "${network.networkHandle}:$transport"
    }

    private fun triggerDebounced() {
        synchronized(stateLock) {
            debounceJob?.cancel()
            debounceJob = scope.launch {
                delay(800L)
                onNetworkChanged()
            }
        }
    }
}
