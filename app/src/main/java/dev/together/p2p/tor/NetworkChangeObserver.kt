package dev.together.p2p.tor

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class NetworkChangeObserver(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onNetworkChanged: suspend () -> Unit,
) {
    private val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val stateLock = Any()
    private var debounceJob: Job? = null
    private var registered = false
    private var baselineRecorded = false
    private var lastNetworkKey: String? = null
    private var hadLossSinceChange = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
            val validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
            if (validated) {
                processNetworkSignal(buildKey(network, caps), isLoss = false)
            }
        }

        override fun onLost(network: Network) {
            processNetworkSignal(null, isLoss = true)
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            if (networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                processNetworkSignal(buildKey(network, networkCapabilities), isLoss = false)
            }
        }
    }

    fun start() {
        if (registered) return
        val activeNet = runCatching { cm.activeNetwork }.getOrNull()
        val activeCaps = activeNet?.let { runCatching { cm.getNetworkCapabilities(it) }.getOrNull() }
        val activeValidated = activeCaps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        synchronized(stateLock) {
            if (activeNet != null && activeValidated) {
                baselineRecorded = true
                lastNetworkKey = buildKey(activeNet, activeCaps)
                hadLossSinceChange = false
            } else {
                baselineRecorded = true
                lastNetworkKey = null
                hadLossSinceChange = true
            }
        }
        val registeredDefault = runCatching {
            cm.registerDefaultNetworkCallback(callback)
            true
        }.getOrDefault(false)
        if (!registeredDefault) {
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(req, callback)
        }
        registered = true
    }

    fun stop() {
        if (!registered) return
        debounceJob?.cancel()
        runCatching { cm.unregisterNetworkCallback(callback) }
        registered = false
        synchronized(stateLock) {
            baselineRecorded = false
            lastNetworkKey = null
            hadLossSinceChange = false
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

    private fun processNetworkSignal(networkKey: String?, isLoss: Boolean) {
        val shouldNotify = synchronized(stateLock) {
            if (isLoss) {
                hadLossSinceChange = true
                return@synchronized false
            }
            if (networkKey == null) return@synchronized false
            if (!baselineRecorded) {
                baselineRecorded = true
                lastNetworkKey = networkKey
                hadLossSinceChange = false
                return@synchronized false
            }
            if (!hadLossSinceChange && networkKey == lastNetworkKey) {
                return@synchronized false
            }
            lastNetworkKey = networkKey
            hadLossSinceChange = false
            true
        }
        if (shouldNotify) {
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
        debounceJob?.cancel()
        debounceJob = scope.launch {
            delay(800L)
            onNetworkChanged()
        }
    }
}
