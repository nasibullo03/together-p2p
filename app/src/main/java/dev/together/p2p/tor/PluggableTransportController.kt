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
    private val activeTransports = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    @Synchronized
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
        }
        val port = ctrl.port(transportName).toInt()
        val resolved = normalizeHostPort(ctrl.localAddress(transportName), port)
        if (resolved != null) {
            activeTransports += transportName
        } else {
            runCatching { ctrl.stop(transportName) }
            activeTransports.remove(transportName)
        }
        return resolved
    }

    @Synchronized
    fun stopAll() {
        val ctrl = controller ?: return
        activeTransports.toList().forEach { name ->
            runCatching { ctrl.stop(name) }
        }
        activeTransports.clear()
    }

    companion object {
        internal fun normalizeHostPort(rawLocalAddress: String?, fallbackPort: Int): Pair<String, Int>? {
            val raw = rawLocalAddress?.trim().orEmpty()
            val colonIdx = raw.lastIndexOf(':')
            if (colonIdx > 0 && ']' !in raw.substring(colonIdx + 1)) {
                val parsedPort = raw.substring(colonIdx + 1).toIntOrNull()
                val host = raw.substring(0, colonIdx).ifBlank { "127.0.0.1" }
                val effectivePort = parsedPort?.takeIf { it in 1..65535 } ?: fallbackPort
                return if (effectivePort in 1..65535) host to effectivePort else null
            }
            val host = raw.ifBlank { "127.0.0.1" }
            return if (fallbackPort in 1..65535) host to fallbackPort else null
        }
    }
}
