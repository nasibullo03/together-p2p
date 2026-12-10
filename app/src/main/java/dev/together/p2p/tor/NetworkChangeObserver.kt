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
    private var debounceJob: Job? = null
    private var registered = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            triggerDebounced()
        }

        override fun onLost(network: Network) {
            triggerDebounced()
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            if (networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                triggerDebounced()
            }
        }
    }

    fun start() {
        if (registered) return
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        cm.registerNetworkCallback(req, callback)
        registered = true
    }

    fun stop() {
        if (!registered) return
        debounceJob?.cancel()
        runCatching { cm.unregisterNetworkCallback(callback) }
        registered = false
    }

    private fun triggerDebounced() {
        debounceJob?.cancel()
        debounceJob = scope.launch {
            delay(800L)
            onNetworkChanged()
        }
    }
}
