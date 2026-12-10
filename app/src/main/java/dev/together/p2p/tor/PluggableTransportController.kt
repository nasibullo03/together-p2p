package dev.together.p2p.tor

import IPtProxy.Controller
import IPtProxy.IPtProxy
import IPtProxy.OnTransportEvents
import android.content.Context
import java.io.File

class PluggableTransportController(
    private val context: Context,
) {
    private var controller: Controller? = null
    private val activeTransports = mutableSetOf<String>()

    fun startTransport(transportName: String): Pair<String, Int>? {
        val stateDir = File(context.filesDir, "pt_state").apply { mkdirs() }
        val ctrl = controller ?: IPtProxy.newController(
            stateDir.absolutePath,
            false,
            false,
            "ERROR",
            object : OnTransportEvents {
                override fun connected(name: String?) {}
                override fun error(name: String?, err: Exception?) {}
                override fun stopped(name: String?, err: Exception?) {
                    if (name != null) activeTransports.remove(name)
                }
            },
        ).also {
            it.snowflakeBrokerUrl = BuiltInBridges.SNOWFLAKE_BROKER_URL
            it.snowflakeFrontDomains = BuiltInBridges.SNOWFLAKE_FRONT_DOMAINS
            it.snowflakeIceServers = BuiltInBridges.SNOWFLAKE_ICE_SERVERS
            controller = it
        }

        if (transportName !in activeTransports) {
            ctrl.start(transportName, "")
            activeTransports += transportName
        }
        val port = ctrl.port(transportName).toInt()
        val host = ctrl.localAddress(transportName).ifBlank { "127.0.0.1" }
        return if (port > 0) host to port else null
    }

    fun stopAll() {
        val ctrl = controller ?: return
        activeTransports.toList().forEach { name ->
            runCatching { ctrl.stop(name) }
        }
        activeTransports.clear()
    }
}
