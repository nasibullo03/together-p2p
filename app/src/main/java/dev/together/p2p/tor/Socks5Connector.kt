package dev.together.p2p.tor

import android.net.LocalSocket
import android.net.LocalSocketAddress
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

class Socks5ConnectException(
    val replyCode: Int,
    message: String,
) : IOException(message)

/**
 * Minimal RFC 1928 SOCKS5 client using ATYP=0x03 (domain name) so .onion
 * resolution stays strictly inside Tor with zero host DNS leakage and exposes
 * Tor's extended 0xF0..0xF6 onion error codes.
 *
 * Supports both UID-private Unix domain sockets ([connectUnix]) and TCP loopback ([connect]).
 */
object Socks5Connector {
    private const val SOCKS_VERSION = 0x05
    private const val AUTH_NONE = 0x00
    private const val CMD_CONNECT = 0x01
    private const val ATYP_IPV4 = 0x01
    private const val ATYP_DOMAIN = 0x03
    private const val ATYP_IPV6 = 0x04

    fun connect(
        socksHost: String = "127.0.0.1",
        socksPort: Int,
        targetHost: String,
        targetPort: Int,
        timeoutMs: Int = 25_000,
    ): Socket {
        require(socksPort in 1..65535) { "Invalid SOCKS port: $socksPort" }
        val socket = Socket()
        return try {
            val proxyAddr = if (socksHost == "127.0.0.1") ipv4Loopback() else InetAddress.getByName(socksHost)
            socket.connect(InetSocketAddress(proxyAddr, socksPort), timeoutMs)
            socket.soTimeout = timeoutMs
            negotiateSocks5(
                input = socket.getInputStream(),
                output = socket.getOutputStream(),
                targetHost = targetHost,
                targetPort = targetPort,
            )
            socket
        } catch (t: Throwable) {
            runCatching { socket.close() }
            throw t
        }
    }

    fun connectUnix(
        unixSocketPath: String,
        targetHost: String,
        targetPort: Int,
        timeoutMs: Int = 25_000,
    ): Socket {
        require(unixSocketPath.isNotBlank()) { "Unix SOCKS path must not be blank" }
        val localSocket = LocalSocket(LocalSocket.SOCKET_STREAM)
        return try {
            localSocket.connect(LocalSocketAddress(unixSocketPath, LocalSocketAddress.Namespace.FILESYSTEM))
            localSocket.soTimeout = timeoutMs
            negotiateSocks5(
                input = localSocket.inputStream,
                output = localSocket.outputStream,
                targetHost = targetHost,
                targetPort = targetPort,
            )
            LocalSocketWrapper(localSocket)
        } catch (t: Throwable) {
            runCatching { localSocket.close() }
            throw t
        }
    }

    private fun negotiateSocks5(
        input: InputStream,
        output: OutputStream,
        targetHost: String,
        targetPort: Int,
    ) {
        require(targetPort in 1..65535) { "Invalid target port: $targetPort" }
        val hostBytes = targetHost.trim().toByteArray(Charsets.US_ASCII)
        require(hostBytes.size in 1..255) { "Invalid host length: ${hostBytes.size}" }

        val inp = DataInputStream(input)
        output.write(byteArrayOf(SOCKS_VERSION.toByte(), 0x01, AUTH_NONE.toByte()))
        output.flush()

        val authReply = ByteArray(2).also { inp.readFully(it) }
        if ((authReply[0].toInt() and 0xFF) != SOCKS_VERSION ||
            (authReply[1].toInt() and 0xFF) != AUTH_NONE
        ) {
            throw IOException("SOCKS5 auth negotiation failed: method=${authReply[1].toInt() and 0xFF}")
        }

        val req = ByteArray(4 + 1 + hostBytes.size + 2)
        req[0] = SOCKS_VERSION.toByte()
        req[1] = CMD_CONNECT.toByte()
        req[2] = 0x00
        req[3] = ATYP_DOMAIN.toByte()
        req[4] = hostBytes.size.toByte()
        System.arraycopy(hostBytes, 0, req, 5, hostBytes.size)
        req[5 + hostBytes.size] = ((targetPort ushr 8) and 0xFF).toByte()
        req[6 + hostBytes.size] = (targetPort and 0xFF).toByte()
        output.write(req)
        output.flush()

        val replyHdr = ByteArray(4).also { inp.readFully(it) }
        val replyVer = replyHdr[0].toInt() and 0xFF
        val rep = replyHdr[1].toInt() and 0xFF
        val atyp = replyHdr[3].toInt() and 0xFF
        if (replyVer != SOCKS_VERSION) {
            throw IOException("Unexpected SOCKS reply version: $replyVer")
        }

        when (atyp) {
            ATYP_IPV4 -> inp.readFully(ByteArray(4 + 2))
            ATYP_IPV6 -> inp.readFully(ByteArray(16 + 2))
            ATYP_DOMAIN -> {
                val len = inp.readByte().toInt() and 0xFF
                inp.readFully(ByteArray(len + 2))
            }
            else -> throw IOException("Unsupported SOCKS5 ATYP: $atyp")
        }

        if (rep != 0) {
            throw Socks5ConnectException(rep, describeTorSocksError(rep))
        }
    }

    fun ipv4Loopback(): InetAddress =
        InetAddress.getByAddress("127.0.0.1", byteArrayOf(127, 0, 0, 1))

    fun describeTorSocksError(rep: Int): String = when (rep) {
        0x01 -> "SOCKS general failure (0x01)"
        0x04 -> "Host unreachable (0x04)"
        0x05 -> "Connection refused by peer service (0x05)"
        0x06 -> "TTL expired / Tor circuit timeout (0x06)"
        0xF0 -> "Ожидание публикации .onion у партнёра (0xF0)"
        0xF1 -> "Ошибка дескриптора .onion (0xF1)"
        0xF2 -> "Introduction point не отвечает (0xF2)"
        0xF3 -> "Rendezvous circuit failed (0xF3)"
        0xF4 -> "Отсутствует Client Auth ключ (0xF4)"
        0xF5 -> "Неверный Client Auth ключ (0xF5)"
        0xF6 -> "Некорректный .onion адрес (0xF6)"
        else -> "SOCKS5 error 0x${rep.toString(16)}"
    }

    private class LocalSocketWrapper(private val delegate: LocalSocket) : Socket() {
        @Volatile
        private var closedFlag = false

        override fun getInputStream(): InputStream = delegate.inputStream

        override fun getOutputStream(): OutputStream = delegate.outputStream

        override fun setSoTimeout(timeout: Int) {
            delegate.soTimeout = timeout
        }

        override fun getSoTimeout(): Int = delegate.soTimeout

        override fun isConnected(): Boolean = delegate.isConnected && !closedFlag

        override fun isClosed(): Boolean = closedFlag

        override fun shutdownInput() {
            runCatching { delegate.shutdownInput() }
        }

        override fun shutdownOutput() {
            runCatching { delegate.shutdownOutput() }
        }

        override fun close() {
            closedFlag = true
            runCatching { delegate.shutdownInput() }
            runCatching { delegate.shutdownOutput() }
            delegate.close()
        }
    }
}
