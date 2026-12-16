package dev.together.p2p.tor

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.together.p2p.crypto.CryptoEngine
import dev.together.p2p.crypto.MasterCipher
import dev.together.p2p.crypto.NoiseTestSupport
import dev.together.p2p.storage.AppDatabase
import dev.together.p2p.storage.OutboxRepository
import dev.together.p2p.storage.PairConfig
import dev.together.p2p.storage.SecurePrefsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TorConnectionRegressionTest {

    private class TestCipher : MasterCipher {
        private var key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        override fun encrypt(plaintext: ByteArray): ByteArray {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key)
            return byteArrayOf(c.iv.size.toByte()) + c.iv + c.doFinal(plaintext)
        }

        override fun decrypt(blob: ByteArray): ByteArray {
            val n = blob[0].toInt() and 0xFF
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob.copyOfRange(1, 1 + n)))
            return c.doFinal(blob.copyOfRange(1 + n, blob.size))
        }

        override fun deleteKey() {
            key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        }
    }

    @Test
    fun parseSocksPortFromGetInfoExtractsUpdatedPortAcrossListeners() {
        assertEquals(9050, TorTransportManager.parseSocksPortFromGetInfo("127.0.0.1:9050"))
        assertEquals(44843, TorTransportManager.parseSocksPortFromGetInfo("\"127.0.0.1:9050\" \"127.0.0.1:44843\""))
        assertEquals(36523, TorTransportManager.parseSocksPortFromGetInfo("127.0.0.1:36523\r\n"))
        assertEquals(null, TorTransportManager.parseSocksPortFromGetInfo(""))
        assertEquals(null, TorTransportManager.parseSocksPortFromGetInfo(null))
    }

    @Test
    fun pluggableTransportNormalizesHostPortWhenLocalAddressIncludesPort() {
        assertEquals("127.0.0.1" to 44193, PluggableTransportController.normalizeHostPort("127.0.0.1:44193", 44193))
        assertEquals("127.0.0.1" to 44193, PluggableTransportController.normalizeHostPort("127.0.0.1", 44193))
        assertEquals("127.0.0.1" to 44193, PluggableTransportController.normalizeHostPort("", 44193))
        assertEquals("[::1]" to 44193, PluggableTransportController.normalizeHostPort("[::1]:44193", 0))
        assertEquals(null, PluggableTransportController.normalizeHostPort("", 0))
    }

    @Test
    fun torTransportBindsLocalHiddenServiceSocketToIpv4Loopback() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val tm = TorTransportManager(ctx, scope)
        try {
            assertEquals("127.0.0.1", tm.ensureAndGetLocalServerHostForTest())
        } finally {
            tm.stop()
            scope.cancel()
        }
    }

    @Test
    fun socks5ConnectorSendsDomainWithoutDnsAndSurfacesTorExtendedErrorCode() {
        val onionHost = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa.onion"
        val proxy = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
        var capturedRequest: ByteArray? = null

        val serverThread = Thread {
            proxy.accept().use { s ->
                val inp = DataInputStream(s.getInputStream())
                val out = s.getOutputStream()
                val ver = inp.readByte().toInt()
                val nMethods = inp.readByte().toInt() and 0xFF
                val methods = ByteArray(nMethods).also { inp.readFully(it) }
                assertEquals(5, ver)
                assertEquals(byteArrayOf(0x00).toList(), methods.toList())
                out.write(byteArrayOf(0x05, 0x00))
                out.flush()

                val hdr = ByteArray(5).also { inp.readFully(it) }
                val addrLen = hdr[4].toInt() and 0xFF
                val rest = ByteArray(addrLen + 2).also { inp.readFully(it) }
                capturedRequest = hdr + rest
                // Reply with success + IPv4 0.0.0.0:0
                out.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
                out.flush()
            }

            // Second connection returns Tor 0xF0 (HS descriptor not found)
            proxy.accept().use { s ->
                val inp = DataInputStream(s.getInputStream())
                val out = s.getOutputStream()
                val ver = inp.readByte().toInt()
                val nMethods = inp.readByte().toInt() and 0xFF
                ByteArray(nMethods).also { inp.readFully(it) }
                assertEquals(5, ver)
                out.write(byteArrayOf(0x05, 0x00))
                out.flush()
                val hdr = ByteArray(5).also { inp.readFully(it) }
                val addrLen = hdr[4].toInt() and 0xFF
                ByteArray(addrLen + 2).also { inp.readFully(it) }
                out.write(byteArrayOf(0x05, 0xF0.toByte(), 0x00, 0x01, 0, 0, 0, 0, 0, 0))
                out.flush()
            }
        }
        serverThread.start()

        Socks5Connector.connect(
            socksHost = "127.0.0.1",
            socksPort = proxy.localPort,
            targetHost = onionHost,
            targetPort = 80,
            timeoutMs = 5_000,
        ).use { sock ->
            assertTrue(sock.isConnected)
        }
        val req = capturedRequest!!
        assertEquals(0x05.toByte(), req[0])
        assertEquals(0x01.toByte(), req[1])
        assertEquals(0x03.toByte(), req[3]) // ATYP_DOMAINNAME
        assertEquals(onionHost.length.toByte(), req[4])
        assertArrayEquals(onionHost.toByteArray(Charsets.US_ASCII), req.copyOfRange(5, 5 + onionHost.length))

        try {
            Socks5Connector.connect(
                socksHost = "127.0.0.1",
                socksPort = proxy.localPort,
                targetHost = onionHost,
                targetPort = 80,
                timeoutMs = 5_000,
            ).close()
            fail("Expected Socks5ConnectException for 0xF0")
        } catch (e: Socks5ConnectException) {
            assertEquals(0xF0, e.replyCode)
        } finally {
            proxy.close()
            serverThread.join(2_000)
        }
    }

    @Test
    fun clientAuthFilesWriteValidTorAuthPrivateEntries() {
        val dir = Files.createTempDirectory("client_auth_test").toFile()
        try {
            val ca = CryptoEngine.generateClientAuthKeyPair()
            val onion = CryptoEngine.ed25519SeedToTorV3Address(CryptoEngine.generateIdentityKeys().ed25519PrivateSeed)
            TorClientAuthFiles.prepareDirectory(
                authDir = dir,
                partnerOnionAddresses = listOf(onion),
                selfClientAuthPrivateKey32 = ca.privateKey,
            )
            val files = dir.listFiles()?.filter { it.name.endsWith(".auth_private") }.orEmpty()
            assertEquals(1, files.size)
            val content = files.first().readText(Charsets.US_ASCII).trim()
            val host56 = onion.removeSuffix(".onion")
            val b32Priv = CryptoEngine.x25519KeyToTorBase32(ca.privateKey)
            assertEquals("$host56:descriptor:x25519:$b32Priv", content)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test(timeout = 15_000L)
    fun peerChannelManagerRetriesOutboundDialUntilPartnerConnects(): Unit = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefs = SecurePrefsStore(ctx, TestCipher(), fileName = "retry_test_${System.nanoTime()}.enc")
        val idA = CryptoEngine.generateIdentityKeys()
        val caA = CryptoEngine.generateClientAuthKeyPair()
        val idB = CryptoEngine.generateIdentityKeys()
        val root = CryptoEngine.derivePairRootSecret(
            idA.x25519Private,
            idA.x25519Public,
            idB.x25519Public,
            ByteArray(16) { 3 },
            ByteArray(16) { 4 },
        )
        prefs.saveIdentityKeys(idA, caA)
        prefs.savePairConfig(
            PairConfig(
                partnerIdentityX25519Pub = idB.x25519Public,
                partnerIdentityEd25519Pub = idB.ed25519Public,
                partnerClientAuthX25519Pub = CryptoEngine.generateClientAuthKeyPair().publicKey,
                partnerOnionAddress = CryptoEngine.ed25519SeedToTorV3Address(idB.ed25519PrivateSeed),
                pairRootSecret = root,
                roleTag = "roleA",
                sasVerified = true,
            )
        )
        val db = AppDatabase.createInMemory(ctx)
        val torManager = TorTransportManager(ctx, scope)
        val responderServer = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
        val responderThread = Thread {
            val accepted = responderServer.accept()
            val ephB = CryptoEngine.generateEphemeralSessionKey()
            val sessB = NoiseTestSupport.performResponder(accepted, idB, idA.x25519Public, root, ephB)
            // Keep stream open briefly
            runCatching { Thread.sleep(1_500L) }
            runCatching { sessB.close() }
            runCatching { accepted.close() }
        }
        responderThread.start()

        val attempts = AtomicInteger(0)
        val mgr = PeerChannelManager(
            context = ctx,
            scope = scope,
            prefsStore = prefs,
            outboxProvider = { OutboxRepository(db.outboxDao()) },
            partnerDaoProvider = { db.partnerDao() },
            torManager = torManager,
            dialRetryInitialDelayMs = 100L,
            dialRetryMaxDelayMs = 150L,
            dialOverride = { _ ->
                val count = attempts.incrementAndGet()
                if (count < 3) {
                    throw Socks5ConnectException(0xF0, "HS descriptor not found yet")
                }
                Socket(InetAddress.getLoopbackAddress(), responderServer.localPort)
            },
        )

        mgr.nudgeOutboundDialForTest()
        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline && !mgr.peerConnected.value) {
            delay(50L)
        }

        assertTrue("Expected PeerChannelManager to retry outbound dial until connected", mgr.peerConnected.value)
        assertTrue("Expected at least 3 dial attempts, was ${attempts.get()}", attempts.get() >= 3)

        mgr.stopAll()
        runCatching { responderServer.close() }
        responderThread.join(2_000)
        db.close()
        scope.cancel()
    }

    @Test
    fun networkChangeObserverIgnoresBaselineAndDuplicateCapabilities(): Unit = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val changes = AtomicInteger(0)
        val observer = NetworkChangeObserver(ctx, scope) {
            changes.incrementAndGet()
        }
        observer.processNetworkSignalForTest(networkKey = "100:WIFI", isLoss = false)
        observer.processNetworkSignalForTest(networkKey = "100:WIFI", isLoss = false)
        assertEquals(0, changes.get())

        observer.processNetworkSignalForTest(networkKey = "101:CELLULAR", isLoss = false)
        delay(950L)
        assertEquals(1, changes.get())
        scope.cancel()
    }
}
