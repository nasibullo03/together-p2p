package dev.together.p2p.tor

import java.io.DataInputStream
import java.io.IOException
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
        require(targetPort in 1..65535) { "Invalid target port: $targetPort" }
        val hostBytes = targetHost.trim().toByteArray(Charsets.US_ASCII)
        require(hostBytes.size in 1..255) { "Invalid host length: ${hostBytes.size}" }

        val socket = Socket()
        try {
            val proxyAddr = if (socksHost == "127.0.0.1") ipv4Loopback() else InetAddress.getByName(socksHost)
            socket.connect(InetSocketAddress(proxyAddr, socksPort), timeoutMs)
            socket.soTimeout = timeoutMs

            val out = socket.getOutputStream()
            val inp = DataInputStream(socket.getInputStream())

            out.write(byteArrayOf(SOCKS_VERSION.toByte(), 0x01, AUTH_NONE.toByte()))
            out.flush()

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
            out.write(req)
            out.flush()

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
            return socket
        } catch (t: Throwable) {
            runCatching { socket.close() }
            throw t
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
}
