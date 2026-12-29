package dev.together.p2p

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.together.p2p.crypto.CryptoEngine
import dev.together.p2p.crypto.MasterCipher
import dev.together.p2p.crypto.NoiseTestSupport
import dev.together.p2p.diagnostics.DiagnosticComponent
import dev.together.p2p.diagnostics.DiagnosticEventId
import dev.together.p2p.diagnostics.DiagnosticExportResult
import dev.together.p2p.diagnostics.DiagnosticLevel
import dev.together.p2p.diagnostics.DiagnosticLogger
import dev.together.p2p.diagnostics.DiagnosticPrivacyFilter
import dev.together.p2p.diagnostics.DiagnosticReportExporter
import dev.together.p2p.diagnostics.DiagnosticResult
import dev.together.p2p.protocol.ActivityState
import dev.together.p2p.protocol.FrameCodec
import dev.together.p2p.protocol.HistoryBatchCodec
import dev.together.p2p.protocol.HistoryPointWire
import dev.together.p2p.protocol.NoiseSession
import dev.together.p2p.protocol.PeerMessage
import dev.together.p2p.storage.AppDatabase
import dev.together.p2p.storage.HistoryOwner
import dev.together.p2p.storage.MovementHistoryRecorder
import dev.together.p2p.storage.MovementPointEntity
import dev.together.p2p.storage.OutboxRepository
import dev.together.p2p.storage.PairConfig
import dev.together.p2p.storage.PartnerStateEntity
import dev.together.p2p.storage.SecurePrefsStore
import dev.together.p2p.tor.LocalTorHttpConnectProxy
import dev.together.p2p.tor.PeerChannelManager
import dev.together.p2p.tor.TorTransportManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.GeneralSecurityException
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SecurityAuditFixesTest {

    private class AesCipher : MasterCipher {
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
    fun find01_historyBatchCodecRejectsForgedHugeCountAndOutOfBoundsCoords() {
        val malicious = PeerMessage.HistoryBatchPacket(
            batchId = 1L,
            baseLatE6 = 40_280_000,
            baseLngE6 = 69_620_000,
            baseTsMs = 1_700_000_000_000L,
            count = Int.MAX_VALUE,
            packedDeltas = ByteArray(16) { 1 },
        )
        var threwMalformed = false
        try {
            HistoryBatchCodec.decodeBatch(malicious)
        } catch (_: IllegalArgumentException) {
            threwMalformed = true
        }
        assertTrue("Expected HistoryBatchCodec to reject huge count before ArrayList allocation", threwMalformed)

        // Single valid point length >= 8 bytes but coordinate encoded out of [-90..90]
        val badCoordPkt = HistoryBatchCodec.encodeBatch(
            batchId = 2L,
            points = listOf(
                HistoryPointWire(
                    lat = 95.5,
                    lng = 12.0,
                    timestampUtcMs = 1_700_000_000_000L,
                    accuracyMeters = 5f,
                    speedMps = 0f,
                    bearingDeg = 0f,
                    activityState = ActivityState.STILL,
                    isGapBreak = false,
                    seqId = 10L,
                )
            ),
        )
        var threwBounds = false
        try {
            HistoryBatchCodec.decodeBatch(badCoordPkt)
        } catch (_: IllegalArgumentException) {
            threwBounds = true
        }
        assertTrue("Expected out-of-range coordinate to be rejected", threwBounds)
    }

    @Test
    fun find02_onionRotationOmitsPermanentBaseHiddenServiceAndDisablesHttpTunnelPort() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val tm = TorTransportManager(ctx, scope)
        try {
            val idA = CryptoEngine.generateIdentityKeys()
            val caA = CryptoEngine.generateClientAuthKeyPair()
            val idB = CryptoEngine.generateIdentityKeys()
            val caB = CryptoEngine.generateClientAuthKeyPair()
            val root = CryptoEngine.derivePairRootSecret(
                idA.x25519Private,
                idA.x25519Public,
                idB.x25519Public,
                ByteArray(16) { 5 },
                ByteArray(16) { 6 },
            )
            val pair = PairConfig(
                partnerIdentityX25519Pub = idB.x25519Public,
                partnerIdentityEd25519Pub = idB.ed25519Public,
                partnerClientAuthX25519Pub = caB.publicKey,
                partnerOnionAddress = CryptoEngine.ed25519SeedToTorV3Address(idB.ed25519PrivateSeed),
                pairRootSecret = root,
                roleTag = "roleA",
                sasVerified = true,
            )

            val rotatedTorrcFile = File(ctx.cacheDir, "test_rotated.torrc")
            val baseTorrcFile = File(ctx.cacheDir, "test_base.torrc")
            try {
                val rotatedTorrc = tm.prepareTorrcForTest(
                    selfIdentity = idA,
                    selfClientAuth = caA,
                    pairConfig = pair,
                    onionRotationEnabled = true,
                    targetTorrcFile = rotatedTorrcFile,
                )
                val baseDirPattern = Regex("""hs_v3[/\\]base""")
                assertTrue("Expected HTTPTunnelPort 0 in torrc", "HTTPTunnelPort 0" in rotatedTorrc)
                assertTrue("Expected epoch service in rotated torrc", "epoch_" in rotatedTorrc)
                assertFalse("Permanent hs_v3/base MUST NOT be published when rotation is ON", baseDirPattern.containsMatchIn(rotatedTorrc))

                val baseTorrc = tm.prepareTorrcForTest(
                    selfIdentity = idA,
                    selfClientAuth = caA,
                    pairConfig = pair,
                    onionRotationEnabled = false,
                    targetTorrcFile = baseTorrcFile,
                )
                assertTrue("Expected hs_v3/base when rotation is OFF", baseDirPattern.containsMatchIn(baseTorrc))
                assertFalse("Epoch dirs must not appear when rotation is OFF", "epoch_" in baseTorrc)
            } finally {
                rotatedTorrcFile.delete()
                baseTorrcFile.delete()
            }
        } finally {
            tm.stop()
            scope.cancel()
        }
    }

    @Test
    fun find03_authenticatedLocalHttpConnectProxyRejectsUnauthorizedAndTunnelsAuthorized() {
        val echoServer = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
        val echoThread = Thread {
            runCatching {
                echoServer.accept().use { s ->
                    val buf = ByteArray(64)
                    val n = s.getInputStream().read(buf)
                    if (n > 0) {
                        s.getOutputStream().write(buf, 0, n)
                        s.getOutputStream().flush()
                    }
                }
            }
        }
        echoThread.start()

        val proxy = LocalTorHttpConnectProxy { _, _ ->
            Socket(InetAddress.getLoopbackAddress(), echoServer.localPort)
        }
        val cfg = proxy.start()
        try {
            // 1. Unauthorized CONNECT must be rejected with 407
            Socket("127.0.0.1", cfg.port).use { unauth ->
                val out = unauth.getOutputStream()
                out.write("CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n\r\n".toByteArray())
                out.flush()
                val statusLine = BufferedReader(InputStreamReader(unauth.getInputStream())).readLine()
                assertTrue("Expected 407 rejection, got $statusLine", statusLine.contains("407"))
            }

            // 2. Wrong Proxy-Authorization header must also be rejected with 407
            Socket("127.0.0.1", cfg.port).use { wrongAuth ->
                val out = wrongAuth.getOutputStream()
                out.write(
                    (
                        "CONNECT example.com:443 HTTP/1.1\r\n" +
                            "Host: example.com:443\r\n" +
                            "Proxy-Authorization: Basic wrongtoken\r\n\r\n"
                        ).toByteArray()
                )
                out.flush()
                val statusLine = BufferedReader(InputStreamReader(wrongAuth.getInputStream())).readLine()
                assertTrue("Expected 407 rejection for bad auth, got $statusLine", statusLine.contains("407"))
            }

            // 3. Authorized CONNECT establishes tunnel and echoes payload cleanly
            Socket("127.0.0.1", cfg.port).use { authed ->
                val out = authed.getOutputStream()
                out.write(
                    (
                        "CONNECT example.com:443 HTTP/1.1\r\n" +
                            "Host: example.com:443\r\n" +
                            "Proxy-Authorization: ${cfg.expectedAuthHeaderValue}\r\n\r\n"
                        ).toByteArray()
                )
                out.flush()
                val inp = authed.getInputStream()
                val hdrBuf = ByteArray(128)
                var hdrEnd = 0
                while (hdrEnd < hdrBuf.size) {
                    val b = inp.read()
                    if (b < 0) break
                    hdrBuf[hdrEnd++] = b.toByte()
                    if (hdrEnd >= 4 &&
                        hdrBuf[hdrEnd - 4] == '\r'.code.toByte() &&
                        hdrBuf[hdrEnd - 3] == '\n'.code.toByte() &&
                        hdrBuf[hdrEnd - 2] == '\r'.code.toByte() &&
                        hdrBuf[hdrEnd - 1] == '\n'.code.toByte()
                    ) {
                        break
                    }
                }
                val hdrText = String(hdrBuf, 0, hdrEnd)
                assertTrue("Expected 200 Connection Established, got $hdrText", hdrText.contains("200"))

                val payload = "TOGETHER_PROXY_OK".toByteArray()
                out.write(payload)
                out.flush()
                val echoed = ByteArray(payload.size)
                var readTotal = 0
                while (readTotal < payload.size) {
                    val n = inp.read(echoed, readTotal, payload.size - readTotal)
                    if (n <= 0) break
                    readTotal += n
                }
                assertArrayEquals(payload, echoed)
            }
        } finally {
            proxy.stop()
            runCatching { echoServer.close() }
            echoThread.join(1_500)
        }
    }

    @Test
    fun find06_noiseSessionBidirectionalRekeyWorksInLockstepAndRejectsWrongEpoch() {
        val idA = CryptoEngine.generateIdentityKeys()
        val idB = CryptoEngine.generateIdentityKeys()
        val root = CryptoEngine.derivePairRootSecret(
            idA.x25519Private,
            idA.x25519Public,
            idB.x25519Public,
            ByteArray(16) { 1 },
            ByteArray(16) { 2 },
        )
        val ss = ServerSocket(0, 2, InetAddress.getLoopbackAddress())
        var sessA: NoiseSession? = null
        var sessB: NoiseSession? = null
        val accepted = Thread {
            ss.accept().use { b ->
                val ephB = CryptoEngine.generateEphemeralSessionKey()
                sessB = NoiseTestSupport.performResponder(b, idB, idA.x25519Public, root, ephB)
            }
        }
        accepted.start()
        Socket(InetAddress.getLoopbackAddress(), ss.localPort).use { a ->
            val ephA = CryptoEngine.generateEphemeralSessionKey()
            sessA = NoiseSession.performInitiatorHandshake(
                input = a.getInputStream(),
                output = a.getOutputStream(),
                selfIdentity = idA,
                partnerIdentityX25519Pub = idB.x25519Public,
                pairRootSecret = root,
                ephemeralKey = ephA,
            )
        }
        accepted.join(2_000)
        ss.close()

        val alice = sessA!!
        val bob = sessB!!
        try {
            // Normal pre-rekey exchange
            val pingFrame = alice.encryptMessage(PeerMessage.HeartbeatPacket(1L, 1_700_000_000_000L))
            assertTrue(bob.decryptMessage(pingFrame) is PeerMessage.HeartbeatPacket)

            // Alice initiates rekey epoch 1
            val (sentEpoch, rekeyFrame) = alice.encryptRekeyAndRotateSendKey()
            assertEquals(1L, sentEpoch)
            assertEquals(1L, alice.rekeyCount())
            val decodedRekey = bob.decryptMessage(rekeyFrame) as PeerMessage.SessionRekeyPacket
            bob.rotateRecvKey(decodedRekey.rekeyEpoch)

            // Post-rekey ciphertext decrypts cleanly under rotated send/recv keys
            val postFrame = alice.encryptMessage(PeerMessage.HeartbeatPacket(2L, 1_700_000_005_000L))
            val decodedPost = bob.decryptMessage(postFrame) as PeerMessage.HeartbeatPacket
            assertEquals(2L, decodedPost.seqId)

            // Unexpected rekey epoch must fail closed
            var badEpochThrew = false
            try {
                bob.rotateRecvKey(99L)
            } catch (_: SecurityException) {
                badEpochThrew = true
            }
            assertTrue("Expected mismatched rekeyEpoch to fail closed", badEpochThrew)
        } finally {
            alice.close()
            bob.close()
        }
    }

    @Test
    fun find07_invalidLocationCoordinatesDroppedWithoutMutatingPartnerState(): Unit = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val cipher = AesCipher()
        val vaultName = "test_find07_${System.nanoTime()}.enc"
        val prefs = SecurePrefsStore(ctx, cipher, fileName = vaultName)
        val db = AppDatabase.createInMemory(ctx)
        val tor = TorTransportManager(ctx, scope)
        val mgr = PeerChannelManager(ctx, scope, prefs, OutboxRepository(db.outboxDao()), db.partnerDao(), tor)

        val idA = CryptoEngine.generateIdentityKeys()
        val idB = CryptoEngine.generateIdentityKeys()
        val root = CryptoEngine.derivePairRootSecret(
            idA.x25519Private,
            idA.x25519Public,
            idB.x25519Public,
            ByteArray(16) { 9 },
            ByteArray(16) { 10 },
        )
        val ss = ServerSocket(0, 2, InetAddress.getLoopbackAddress())
        var accepted: Socket? = null
        val t = Thread { accepted = ss.accept() }
        t.start()
        val sockA = Socket(InetAddress.getLoopbackAddress(), ss.localPort)
        t.join(2_000)
        ss.close()
        val sockB = accepted!!

        var sA: NoiseSession? = null
        var sB: NoiseSession? = null
        val t1 = Thread {
            sA = NoiseSession.performInitiatorHandshake(
                sockA.getInputStream(),
                sockA.getOutputStream(),
                idA,
                idB.x25519Public,
                root,
                CryptoEngine.generateEphemeralSessionKey(),
            )
        }
        val t2 = Thread {
            sB = NoiseTestSupport.performResponder(
                sockB,
                idB,
                idA.x25519Public,
                root,
                CryptoEngine.generateEphemeralSessionKey(),
            )
        }
        t1.start(); t2.start(); t1.join(3_000); t2.join(3_000)
        val sessB = sB!!

        db.partnerDao().upsert(
            PartnerStateEntity(
                displayName = "Мария",
                lat = 40.281,
                lng = 69.622,
                accuracyMeters = 10f,
                batteryPct = 70,
                isCharging = false,
                isPaused = false,
                lastSeenUtcMs = 1_700_000_000_000L,
                avatarSha256 = null,
                avatarPath = null,
                lastLocationUtcMs = 1_700_000_000_000L,
            )
        )

        mgr.installTestSessionWithDirection(sockA, sA!!, isOutbound = true)

        // Malicious out-of-range + NaN coordinates must be rejected
        FrameCodec.writeFrame(
            sockB.getOutputStream(),
            sessB.encryptMessage(
                PeerMessage.LocationPacket(
                    seqId = 50L,
                    lat = Double.NaN,
                    lng = 250.0,
                    accuracyMeters = 5f,
                    speedMps = 0f,
                    bearing = 0f,
                    batteryPct = 50,
                    isCharging = false,
                    activityState = ActivityState.STILL,
                    timestampUtcMs = 1_700_000_100_000L,
                    isPaused = false,
                )
            ),
        )
        delay(250L)

        val stateAfterBad = db.partnerDao().getPartnerState()!!
        assertEquals(40.281, stateAfterBad.lat!!, 1e-6)
        assertEquals(69.622, stateAfterBad.lng!!, 1e-6)

        runCatching { sockB.close(); sockA.close(); File(ctx.filesDir, vaultName).delete() }
        mgr.stopAll()
        db.close()
        scope.cancel()
    }

    @Test
    fun find08_keystoreOutagePreservesDiskVaultAndSurfacesError() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val vaultName = "test_find08_${System.nanoTime()}.enc"
        val diskFile = File(ctx.filesDir, vaultName)
        val workingCipher = AesCipher()
        val store1 = SecurePrefsStore(ctx, workingCipher, fileName = vaultName)
        val id = CryptoEngine.generateIdentityKeys()
        val ca = CryptoEngine.generateClientAuthKeyPair()
        store1.saveIdentityKeys(id, ca)
        val savedBytes = diskFile.readBytes()

        val failingCipher = object : MasterCipher {
            override fun encrypt(plaintext: ByteArray): ByteArray = throw GeneralSecurityException("Keystore locked")
            override fun decrypt(blob: ByteArray): ByteArray = throw GeneralSecurityException("Keystore locked")
            override fun deleteKey() = Unit
        }
        val brokenStore = SecurePrefsStore(ctx, failingCipher, fileName = vaultName)
        val loaded = brokenStore.loadIdentityKeys()
        assertEquals(null, loaded)
        assertNotNull("Expected vaultErrorFlow to expose Keystore failure", brokenStore.vaultErrorFlow.value)

        // Ensure writes fail closed without clobbering existing encrypted file
        brokenStore.saveSettings(brokenStore.loadSettings().copy(liveModeEnabled = true))
        assertArrayEquals("Encrypted vault on disk MUST NOT be overwritten during Keystore error", savedBytes, diskFile.readBytes())

        // Original cipher can still decrypt the preserved vault intact
        val recoveredStore = SecurePrefsStore(ctx, workingCipher, fileName = vaultName)
        val recoveredKeys = recoveredStore.loadIdentityKeys()
        assertNotNull(recoveredKeys)
        assertArrayEquals(id.x25519Public, recoveredKeys!!.first.x25519Public)
        diskFile.delete()
    }

    @Test
    fun find10_pruneExpiredInvokesWalCheckpointOnlyWhenRowsDeleted(): Unit = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = AppDatabase.createInMemory(ctx)
        val checkpoints = AtomicInteger(0)
        val recorder = MovementHistoryRecorder(
            historyDao = db.movementHistoryDao(),
            syncDao = db.historySyncDao(),
            checkpointDb = { checkpoints.incrementAndGet() },
        )
        val now = 1_700_000_000_000L
        db.movementHistoryDao().insertAllIgnore(
            listOf(
                MovementPointEntity(
                    owner = HistoryOwner.SELF,
                    sourceSeqId = 1L,
                    lat = 40.28,
                    lng = 69.62,
                    accuracyMeters = 5f,
                    timestampUtcMs = now - 48 * 3_600_000L,
                    receivedAtUtcMs = now,
                )
            )
        )
        // Pruning within retention removes 0 rows -> no redundant checkpoint
        recorder.pruneExpired(retentionHours = 72, nowUtcMs = now)
        assertEquals(0, checkpoints.get())

        // Pruning past 24h deletes the old row -> must checkpoint WAL
        recorder.pruneExpired(retentionHours = 24, nowUtcMs = now)
        assertEquals(1, checkpoints.get())
        db.close()
    }

    @Test
    fun diagnostics_privacyFilterRedactsSensitiveDataAndExporterProducesCleanZip() = runBlocking {
        val leaked = "onion=abcdefghij234567abcdefghij234567abcdefghij234567abcdefgh.onion " +
            "uri=tg2p://pair?onion=xyz ip=192.168.43.1 loopback=127.0.0.1 " +
            "coords=40.281456, 69.623412 bridge=obfs4 198.51.100.12:443 cert=ABCDEF123456 " +
            "key=-----BEGIN PRIVATE KEY-----abc-----END PRIVATE KEY-----"
        val clean = DiagnosticPrivacyFilter.sanitizeText(leaked)
        assertFalse(".onion must be redacted", ".onion" in clean)
        assertFalse("tg2p:// must be redacted", "tg2p://" in clean)
        assertFalse("Public/LAN IP must be redacted", "192.168.43.1" in clean)
        assertTrue("Loopback 127.0.0.1 should stay allowed", "127.0.0.1" in clean)
        assertFalse("Bridge line must be redacted", "obfs4" in clean)
        assertFalse("GPS coords must be redacted", "40.281456" in clean)
        assertFalse("PEM key must be redacted", "BEGIN PRIVATE KEY" in clean)
        assertTrue("Accuracy band should be coarse", DiagnosticPrivacyFilter.formatAccuracyBand(12f).isNotEmpty())

        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val logger = DiagnosticLogger(ctx, scope, initialEnabled = true)
        logger.clearLogs()
        logger.record(
            level = DiagnosticLevel.INFO,
            component = DiagnosticComponent.TOR,
            eventId = DiagnosticEventId.TOR_BOOTSTRAP_COMPLETED,
            operation = "BOOTSTRAP_DONE",
            result = DiagnosticResult.SUCCESS,
            durationMs = 4200L,
            safeDetail = "Connected cleanly; never leak abcd2345abcdefgh2345abcdefgh2345abcdefgh2345abcdefgh2345.onion",
        )
        delay(250L)

        val exporter = DiagnosticReportExporter(
            context = ctx,
            logger = logger,
            // AndroidX FileProvider.belongsToRoot hardcodes '/' and rejects Windows backslashes in Robolectric.
            fileUriResolver = { file ->
                android.net.Uri.parse("content://${ctx.packageName}.fileprovider/diag_export/${file.name}")
            },
        )
        val xmlResId = ctx.resources.getIdentifier("file_paths", "xml", ctx.packageName)
        assertTrue("Expected @xml/file_paths resource to exist", xmlResId != 0)
        val preview = exporter.preparePreview()
        assertTrue(preview.privacyCheckPassed)
        val exported = exporter.buildVerifiedZipReport()
        assertTrue("Expected Ready ZIP result, got $exported", exported is DiagnosticExportResult.Ready)
        val ready = exported as DiagnosticExportResult.Ready
        try {
            ZipFile(ready.zipFile).use { zip ->
                val entries = zip.entries().toList()
                assertTrue(entries.isNotEmpty())
                entries.forEach { e ->
                    val content = zip.getInputStream(e).bufferedReader().readText()
                    assertTrue(
                        "Exported log ${e.name} leaked sensitive data",
                        DiagnosticPrivacyFilter.detectPotentialLeaks(content).isEmpty(),
                    )
                }
            }
        } finally {
            ready.zipFile.delete()
            logger.clearLogs()
            scope.cancel()
        }
    }
}
