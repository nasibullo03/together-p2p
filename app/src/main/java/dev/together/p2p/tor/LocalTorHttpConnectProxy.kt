package dev.together.p2p.tor

import okhttp3.OkHttpClient
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

data class TorHttpProxyConfig(
    val port: Int,
    val expectedAuthHeaderValue: String,
) {
    fun applyTo(builder: OkHttpClient.Builder): OkHttpClient.Builder = builder
        .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port)))
        .proxyAuthenticator { _, response ->
            if (response.request.header("Proxy-Authorization") == expectedAuthHeaderValue) {
                return@proxyAuthenticator null
            }
            response.request.newBuilder()
                .header("Proxy-Authorization", expectedAuthHeaderValue)
                .build()
        }
}

/**
 * Authenticated local HTTP CONNECT relay backed by Tor SOCKS5 ([upstreamDialer]).
 * Eliminates unauthenticated localhost SOCKS5 exposure to third-party apps on the device
 * while keeping Conscrypt TLS compatibility intact for OkHttp clients.
 */
class LocalTorHttpConnectProxy(
    private val upstreamDialer: (host: String, port: Int) -> Socket,
) {
    private val lock = Any()
    private val secretTokenHeader: String = generateAuthHeader()
    private var executor: ExecutorService? = null
    private val tunnelSlots = Semaphore(MAX_ACTIVE_TUNNELS)
    private val activeClientSockets = ConcurrentHashMap.newKeySet<Socket>()
    private val activeUpstreamSockets = ConcurrentHashMap.newKeySet<Socket>()

    @Volatile
    private var serverSocket: ServerSocket? = null

    fun start(): TorHttpProxyConfig {
        synchronized(lock) {
            val existing = serverSocket
            if (existing != null && !existing.isClosed) {
                return TorHttpProxyConfig(existing.localPort, secretTokenHeader)
            }
            val exec = executor?.takeUnless { it.isShutdown }
                ?: Executors.newCachedThreadPool().also { executor = it }
            val ss = ServerSocket(0, 24, Socks5Connector.ipv4Loopback())
            serverSocket = ss
            val port = ss.localPort
            exec.submit { acceptLoop(ss, exec) }
            return TorHttpProxyConfig(port, secretTokenHeader)
        }
    }

    fun stop() {
        synchronized(lock) {
            runCatching { serverSocket?.close() }
            serverSocket = null
            activeClientSockets.toList().forEach { runCatching { it.close() } }
            activeClientSockets.clear()
            activeUpstreamSockets.toList().forEach { runCatching { it.close() } }
            activeUpstreamSockets.clear()
            executor?.shutdownNow()
            executor = null
        }
    }

    private fun acceptLoop(ss: ServerSocket, exec: ExecutorService) {
        while (!ss.isClosed) {
            val client = runCatching { ss.accept() }.getOrNull() ?: break
            if (!tunnelSlots.tryAcquire()) {
                runCatching { client.close() }
                continue
            }
            activeClientSockets.add(client)
            val submitted = runCatching {
                exec.submit {
                    try {
                        handleClient(client, exec)
                    } finally {
                        activeClientSockets.remove(client)
                        runCatching { client.close() }
                        tunnelSlots.release()
                    }
                }
            }
            if (submitted.isFailure) {
                activeClientSockets.remove(client)
                runCatching { client.close() }
                tunnelSlots.release()
            }
        }
    }

    private fun handleClient(client: Socket, exec: ExecutorService) {
        var upstream: Socket? = null
        try {
            client.soTimeout = HEADER_READ_TIMEOUT_MS
            val inp = BufferedInputStream(client.getInputStream())
            val out = client.getOutputStream()

            val headerBlock = readHttpHeaderBlock(inp) ?: run {
                client.close()
                return
            }
            val lines = headerBlock.split("\r\n")
            val requestLine = lines.firstOrNull().orEmpty()
            val parts = requestLine.split(' ')
            if (parts.size < 2 || !parts[0].equals("CONNECT", ignoreCase = true)) {
                writeResponseAndClose(out, client, "HTTP/1.1 405 Method Not Allowed\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                return
            }

            val authHeader = lines.drop(1)
                .firstOrNull { it.startsWith("Proxy-Authorization:", ignoreCase = true) }
                ?.substringAfter(':')
                ?.trim()
                .orEmpty()

            if (!MessageDigest.isEqual(
                    authHeader.toByteArray(Charsets.UTF_8),
                    secretTokenHeader.toByteArray(Charsets.UTF_8),
                )
            ) {
                writeResponseAndClose(
                    out,
                    client,
                    "HTTP/1.1 407 Proxy Authentication Required\r\n" +
                        "Proxy-Authenticate: Basic realm=\"TogetherTor\"\r\n" +
                        "Content-Length: 0\r\n" +
                        "Connection: close\r\n\r\n",
                )
                return
            }

            val (host, port) = parseHostPort(parts[1].trim()) ?: run {
                writeResponseAndClose(out, client, "HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                return
            }

            upstream = upstreamDialer(host, port).also { activeUpstreamSockets.add(it) }
            client.soTimeout = TUNNEL_IDLE_TIMEOUT_MS
            upstream.soTimeout = TUNNEL_IDLE_TIMEOUT_MS

            out.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.US_ASCII))
            out.flush()

            val upstreamIn = upstream.getInputStream()
            val upstreamOut = upstream.getOutputStream()
            val targetUpstream = upstream
            val upstreamDone = java.util.concurrent.CountDownLatch(1)
            val f1 = exec.submit {
                var cleanEof = false
                try {
                    cleanEof = pumpStream(inp, upstreamOut)
                    if (cleanEof) {
                        runCatching { targetUpstream.shutdownOutput() }
                    }
                } catch (_: Throwable) {
                    cleanEof = false
                } finally {
                    if (!cleanEof || !upstreamDone.await(HALF_CLOSE_GRACE_MS, TimeUnit.MILLISECONDS)) {
                        runCatching { client.close() }
                        runCatching { targetUpstream.close() }
                    }
                }
            }
            try {
                pumpStream(upstreamIn, out)
            } finally {
                upstreamDone.countDown()
            }
            // Once server->client finishes, close sockets immediately to wake any half-open client read
            runCatching { client.close() }
            runCatching { upstream.close() }
            runCatching { f1.get(1_000L, TimeUnit.MILLISECONDS) }
            runCatching { f1.cancel(true) }
        } catch (_: Throwable) {
            runCatching { client.close() }
        } finally {
            upstream?.let {
                activeUpstreamSockets.remove(it)
                runCatching { it.close() }
            }
            activeClientSockets.remove(client)
            runCatching { client.close() }
        }
    }

    internal fun parseHostPort(rawHostPort: String): Pair<String, Int>? {
        if (rawHostPort.isEmpty()) return null
        if (rawHostPort.startsWith("[")) {
            val closeBracket = rawHostPort.indexOf(']')
            if (closeBracket <= 1 || rawHostPort.getOrNull(closeBracket + 1) != ':') return null
            val host = rawHostPort.substring(1, closeBracket).trim()
            val port = rawHostPort.substring(closeBracket + 2).toIntOrNull()
            if (host.isEmpty() || port == null || port !in 1..65535) return null
            return host to port
        }
        if ('[' in rawHostPort || ']' in rawHostPort || rawHostPort.count { it == ':' } != 1) return null
        val colonIdx = rawHostPort.indexOf(':')
        val host = rawHostPort.substring(0, colonIdx).trim()
        val port = rawHostPort.substring(colonIdx + 1).toIntOrNull()
        if (host.isEmpty() || port == null || port !in 1..65535) return null
        return host to port
    }

    private fun readHttpHeaderBlock(inp: InputStream): String? {
        val buf = ByteArrayOutputStream(512)
        var state = 0
        while (buf.size() < MAX_HEADER_BYTES) {
            val b = inp.read()
            if (b < 0) return null
            buf.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> return buf.toString(Charsets.US_ASCII.name())
                b == '\r'.code -> 1
                else -> 0
            }
        }
        return null
    }

    private fun pumpStream(src: InputStream, dst: OutputStream): Boolean {
        val buf = ByteArray(16_384)
        var cleanEof = false
        try {
            while (true) {
                val n = src.read(buf)
                if (n <= 0) {
                    cleanEof = true
                    break
                }
                dst.write(buf, 0, n)
                dst.flush()
            }
        } catch (_: Throwable) {
            cleanEof = false
        } finally {
            runCatching { dst.flush() }
        }
        return cleanEof
    }

    private fun writeResponseAndClose(out: OutputStream, client: Socket, text: String) {
        runCatching {
            out.write(text.toByteArray(Charsets.US_ASCII))
            out.flush()
        }
        runCatching { client.close() }
    }

    private companion object {
        const val HEADER_READ_TIMEOUT_MS = 5_000
        const val TUNNEL_IDLE_TIMEOUT_MS = 60_000
        const val HALF_CLOSE_GRACE_MS = 3_000L
        const val MAX_HEADER_BYTES = 4_096
        const val MAX_ACTIVE_TUNNELS = 24

        fun generateAuthHeader(): String {
            val raw = ByteArray(32)
            SecureRandom().nextBytes(raw)
            val hex = raw.joinToString("") { "%02x".format(it) }
            val creds = Base64.getEncoder().encodeToString("together:$hex".toByteArray(Charsets.US_ASCII))
            return "Basic $creds"
        }
    }
}
