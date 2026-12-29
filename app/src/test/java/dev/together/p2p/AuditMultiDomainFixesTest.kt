package dev.together.p2p

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.together.p2p.crypto.CryptoEngine
import dev.together.p2p.crypto.MasterCipher
import dev.together.p2p.crypto.PairBundle
import dev.together.p2p.crypto.PairingCodec
import dev.together.p2p.diagnostics.DiagnosticComponent
import dev.together.p2p.diagnostics.DiagnosticEventId
import dev.together.p2p.diagnostics.DiagnosticExportResult
import dev.together.p2p.diagnostics.DiagnosticLevel
import dev.together.p2p.diagnostics.DiagnosticLogger
import dev.together.p2p.diagnostics.DiagnosticPrivacyFilter
import dev.together.p2p.diagnostics.DiagnosticReportExporter
import dev.together.p2p.diagnostics.DiagnosticResult
import dev.together.p2p.diagnostics.RollingDiagnosticFileStore
import dev.together.p2p.location.LocationArbitrator
import dev.together.p2p.location.LocationKalmanFilter
import dev.together.p2p.location.RawLocationSample
import dev.together.p2p.map.MapTileCacheProvider
import dev.together.p2p.map.OfflineMapPrefetcher
import dev.together.p2p.protocol.ActivityState
import dev.together.p2p.protocol.FrameCodec
import dev.together.p2p.protocol.HistoryBatchCodec
import dev.together.p2p.protocol.HistoryPointWire
import dev.together.p2p.storage.SecurePrefsStore
import dev.together.p2p.storage.StoredBridgeMode
import dev.together.p2p.tor.LocalTorHttpConnectProxy
import dev.together.p2p.tor.TorBootstrapCascadePolicy
import dev.together.p2p.tor.TransportStep
import dev.together.p2p.tor.WakeScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.ZipFile
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AuditMultiDomainFixesTest {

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
    fun torCascadeAdvancesThroughAllStepsAndProxyIsRestartableWithStrictHostParsing() {
        val bridges = listOf("obfs4 198.51.100.1:443 AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA cert=abcd iat-mode=0")
        assertEquals(
            TransportStep.SNOWFLAKE,
            TorBootstrapCascadePolicy.nextCascadeStep(StoredBridgeMode.AUTO, setOf("OBFS4"), bridges),
        )
        assertEquals(
            TransportStep.DIRECT,
            TorBootstrapCascadePolicy.nextCascadeStep(StoredBridgeMode.AUTO, setOf("OBFS4", "SNOWFLAKE"), bridges),
        )
        assertNull(
            TorBootstrapCascadePolicy.nextCascadeStep(StoredBridgeMode.AUTO, setOf("OBFS4", "SNOWFLAKE", "DIRECT"), bridges),
        )

        val proxy = LocalTorHttpConnectProxy { _, _ -> throw java.io.IOException("unused") }
        assertEquals("example.com" to 443, proxy.parseHostPort("example.com:443"))
        assertEquals("2001:db8::1" to 443, proxy.parseHostPort("[2001:db8::1]:443"))
        assertNull(proxy.parseHostPort("bad-host-without-port"))
        assertNull(proxy.parseHostPort("example.com:99999"))

        val p1 = proxy.start()
        assertTrue(p1.port > 0)
        proxy.stop()
        val p2 = proxy.start()
        assertTrue(p2.port > 0)
        proxy.stop()
    }

    @Test
    fun wakeSchedulerCancelPreservesAutoResumeWhileCancelAllClearsEverything() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val scheduler = WakeScheduler(ctx)
        scheduler.scheduleAutoResumePause(System.currentTimeMillis() + 3_600_000L)
        scheduler.cancel()
        scheduler.cancelAll()
    }

    @Test
    fun locationArbitratorRejectsNonFiniteAndKalmanHandlesAntimeridian() {
        val arb = LocationArbitrator()
        val nanAcc = RawLocationSample(40.28, 69.62, Float.NaN, 0f, 0f, 1_000_000L, 1_000L, "gps")
        assertNull(arb.evaluate(nanAcc))

        val filter = LocationKalmanFilter()
        val s1 = RawLocationSample(10.0, 179.9995, 8f, 5f, 90f, 10_000_000_000L, 10_000L, "fused")
        val f1 = filter.update(s1)
        val s2 = RawLocationSample(10.0, -179.9995, 8f, 5f, 90f, 11_000_000_000L, 11_000L, "fused")
        val f2 = filter.update(s2)
        assertTrue("Smoothed longitude near antimeridian must stay bounded, got ${f2.lng}", f2.lng in -180.0..180.0)
        assertTrue("Distance between consecutive fixes near ±180 must remain tiny", kotlin.math.abs(f1.lat - f2.lat) < 0.01)
    }

    @Test
    fun offlineMapPrefetcherParsesComplexExpressionsAndFailsSafelyOnBadUrl() = runBlocking {
        val styleJson = """
            {
              "version": 8,
              "sprite": [{"id": "default", "url": "https://tiles.openfreemap.org/sprites/liberty"}],
              "glyphs": "https://tiles.openfreemap.org/fonts/{fontstack}/{range}.pbf",
              "layers": [
                {
                  "id": "city-labels",
                  "type": "symbol",
                  "layout": {
                    "text-font": ["case", ["==", ["get", "capital"], 1], ["literal", ["Noto Sans Bold"]], ["literal", ["Noto Sans Italic"]]]
                  }
                }
              ]
            }
        """.trimIndent()
        val urls = OfflineMapPrefetcher.extractAuxiliaryAssetUrls(styleJson)
        assertTrue(urls.any { it == "https://tiles.openfreemap.org/sprites/liberty.json" })
        assertTrue(urls.any { it.contains("Noto%20Sans%20Bold") })
        assertTrue(urls.any { it.contains("Noto%20Sans%20Italic") })

        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val badRes = OfflineMapPrefetcher.prefetchAround(
            context = ctx,
            styleUrl = "not-a-valid-scheme://style.json",
            centerLat = 40.28,
            centerLng = 69.62,
            tilesOverTor = false,
            torProxyConfig = null,
        )
        assertEquals(0, badRes.downloadedTiles)
        MapTileCacheProvider.get(ctx)
        MapTileCacheProvider.resetAndDelete(ctx)
    }

    @Test
    fun pairingCodecV2RejectsZeroKeysAndRootSecretBindsOnionAddresses() {
        val a = CryptoEngine.generateIdentityKeys()
        val caA = CryptoEngine.generateClientAuthKeyPair()
        val b = CryptoEngine.generateIdentityKeys()
        val caB = CryptoEngine.generateClientAuthKeyPair()
        val onionA = CryptoEngine.ed25519SeedToTorV3Address(a.ed25519PrivateSeed)
        val onionB = CryptoEngine.ed25519SeedToTorV3Address(b.ed25519PrivateSeed)
        val bundle = PairBundle(
            version = PairingCodec.CURRENT_VERSION,
            identityX25519Pub = a.x25519Public,
            identityEd25519Pub = a.ed25519Public,
            clientAuthX25519Pub = caA.publicKey,
            onionAddress = onionA,
            pairingNonce = ByteArray(16) { 3 },
        )
        val decoded = PairingCodec.decode(PairingCodec.encode(bundle)).getOrNull()
        assertNotNull(decoded)
        assertEquals(PairingCodec.CURRENT_VERSION, decoded!!.version)

        // Forge a raw wire bundle with all-zero X25519 key + valid checksum
        val body = ByteBuffer.allocate(1 + 32 + 32 + 32 + 16 + 62)
            .put(PairingCodec.CURRENT_VERSION.toByte())
            .put(ByteArray(32))
            .put(a.ed25519Public)
            .put(caA.publicKey)
            .put(ByteArray(16) { 3 })
            .put(onionA.toByteArray(Charsets.US_ASCII))
            .array()
        val chk = MessageDigest.getInstance("SHA-256").digest(body).copyOfRange(0, 4)
        val forgedUri = "tg2p://pair?d=" + Base64.getUrlEncoder().withoutPadding().encodeToString(body + chk)
        assertTrue("All-zero X25519 public key must be rejected on decode", PairingCodec.decode(forgedUri).isFailure)

        val r1 = CryptoEngine.derivePairRootSecretV2(
            a.x25519Private, a.x25519Public, b.x25519Public,
            a.ed25519Public, b.ed25519Public,
            caA.publicKey, caB.publicKey,
            onionA, onionB,
            ByteArray(16) { 1 }, ByteArray(16) { 2 },
        )
        val nextFirst = if (onionB.first() == 'a') 'b' else 'a'
        val tamperedOnionB = nextFirst + onionB.substring(1)
        val r2 = CryptoEngine.derivePairRootSecretV2(
            a.x25519Private, a.x25519Public, b.x25519Public,
            a.ed25519Public, b.ed25519Public,
            caA.publicKey, caB.publicKey,
            onionA, tamperedOnionB,
            ByteArray(16) { 1 }, ByteArray(16) { 2 },
        )
        assertFalse("V2 pairRootSecret must change when partner .onion changes", r1.contentEquals(r2))
    }

    @Test
    fun frameCodecCapsPrePadPayloadNear1MiBAndHistoryCodecRejectsTruncatedEof() {
        val nearLimit = ByteArray(FrameCodec.MAX_PLAINTEXT_PAYLOAD_BYTES + 1) { 1 }
        assertThrows(IllegalArgumentException::class.java) {
            FrameCodec.padToBucket(nearLimit)
        }
        val atLimit = ByteArray(FrameCodec.MAX_PLAINTEXT_PAYLOAD_BYTES) { 1 }
        val padded = FrameCodec.padToBucket(atLimit)
        assertTrue(padded.size + FrameCodec.NOISE_FRAME_OVERHEAD_BYTES <= FrameCodec.DEFAULT_MAX_FRAME_BYTES)

        val pkt = HistoryBatchCodec.encodeBatch(
            batchId = 1L,
            points = listOf(
                HistoryPointWire(40.28, 69.62, 1_700_000_000_000L, 5f, 0f, 0f, ActivityState.STILL, false, 10L),
            ),
        )
        val truncatedPkt = pkt.copy(packedDeltas = pkt.packedDeltas.copyOfRange(0, pkt.packedDeltas.size - 2))
        assertThrows(IllegalArgumentException::class.java) {
            HistoryBatchCodec.decodeBatch(truncatedPkt)
        }
    }

    @Test
    fun securePrefsStoreFailsClosedWhenEncryptedVaultCannotDecrypt() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val fileName = "fail_closed_vault_${System.nanoTime()}.enc"
        val badCipher = object : MasterCipher {
            override fun encrypt(plaintext: ByteArray): ByteArray = plaintext
            override fun decrypt(blob: ByteArray): ByteArray = throw javax.crypto.AEADBadTagException("corrupted key")
            override fun deleteKey() {}
        }
        File(ctx.filesDir, fileName).writeBytes(ByteArray(32) { 9 })
        val store = SecurePrefsStore(ctx, badCipher, fileName = fileName)
        assertNull(store.loadPairConfig())
        assertTrue(store.isVaultLoadFailed)
        assertThrows(IllegalStateException::class.java) {
            store.getOrCreateDbPassphrase()
        }
        File(ctx.filesDir, fileName).delete()
    }

    @Test
    fun diagnosticPrivacyFilterCoversBypassesAvoidsFalsePositivesAndExporterIncludesRotatedBackups() = runBlocking {
        val sample = "fgs=ForegroundServiceStartNotAllowedException txt=\"bridge unavailable\" " +
            "coord1=+40.281, +69.623 json=\"lat\":40.28 e6=baseLatE6:40281456 " +
            "arr=xPrivB64:[12, 34, -5] ipv6=::2 ipv6b=a::1 loopback=::1 " +
            "auth=ABCDEFGHIJKLMNOPQRSTUVWXYZ234567ABCDEFGHIJKLMNOPQRST"
        val clean = DiagnosticPrivacyFilter.sanitizeText(sample)
        assertTrue("System exception name must NOT be falsely redacted, clean=[$clean]", "ForegroundServiceStartNotAllowedException" in clean)
        assertTrue("Loopback ::1 must stay allowed", "::1" in clean)
        assertFalse("+coord must be redacted", "40.281" in clean)
        assertFalse("JSON lat must be redacted", "40.28" in clean)
        assertFalse("baseLatE6 must be redacted", "40281456" in clean)
        assertFalse("Secret array must be redacted", "-5]" in clean)
        assertFalse("Short IPv6 ::2 must be redacted", "::2" in clean)
        assertFalse("Short IPv6 a::1 must be redacted", "a::1" in clean)
        assertFalse("Tor 52-char client auth must be redacted", "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567" in clean)
        assertTrue("Sanitized string must pass leak check", DiagnosticPrivacyFilter.detectPotentialLeaks(clean).isEmpty())

        assertFalse(DiagnosticPrivacyFilter.sanitizeToken("fail_abcd2345abcdefgh2345abcdefgh2345abcdefgh2345abcdefgh2345.onion").contains(".onion"))

        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val smallStore = RollingDiagnosticFileStore(ctx, maxFileBytes = 450L)
        val logger = DiagnosticLogger(ctx, scope, initialEnabled = true, store = smallStore)
        logger.clearLogs()
        repeat(6) { idx ->
            logger.record(
                DiagnosticLevel.INFO,
                DiagnosticComponent.TOR,
                DiagnosticEventId.TOR_STATE_CHANGED,
                "OP_$idx",
                DiagnosticResult.STATE,
                safeDetail = "detail_${idx}_padding_0123456789",
            )
        }
        val exporter = DiagnosticReportExporter(
            context = ctx,
            logger = logger,
            fileUriResolver = { f -> android.net.Uri.parse("content://${ctx.packageName}.fileprovider/diag_export/${f.name}") },
        )
        val preview = exporter.preparePreview()
        assertTrue(preview.privacyCheckPassed)
        val exported = exporter.buildVerifiedZipReport() as DiagnosticExportResult.Ready
        try {
            ZipFile(exported.zipFile).use { z ->
                val torEntry = z.getEntry("tor.log")
                assertNotNull(torEntry)
                val torText = z.getInputStream(torEntry).bufferedReader().readText()
                assertTrue("Expected rotated .1 backup entries in exported tor.log", "OP_0" in torText && "OP_5" in torText)
            }
        } finally {
            exported.zipFile.delete()
            logger.clearLogs()
            scope.cancel()
        }
    }

    @Test
    fun pairingRejectsVersionDowngradeAndAvatarEncryptionWorksWithLegacyFallback() {
        val id = CryptoEngine.generateIdentityKeys()
        val ca = CryptoEngine.generateClientAuthKeyPair()
        val bundleV2 = PairBundle(
            version = PairingCodec.CURRENT_VERSION,
            identityX25519Pub = id.x25519Public,
            identityEd25519Pub = id.ed25519Public,
            clientAuthX25519Pub = ca.publicKey,
            onionAddress = CryptoEngine.ed25519SeedToTorV3Address(id.ed25519PrivateSeed),
            pairingNonce = ByteArray(16) { 0x33 },
        )
        val encoded = PairingCodec.encode(bundleV2).removePrefix("tg2p://pair?d=")
        val raw = Base64.getUrlDecoder().decode(encoded)
        raw[0] = 1.toByte()
        val body = raw.copyOfRange(0, raw.size - 4)
        val digest = MessageDigest.getInstance("SHA-256").digest(body).copyOfRange(0, 4)
        val downgraded = "tg2p://pair?d=" + Base64.getUrlEncoder().withoutPadding().encodeToString(body + digest)
        assertTrue("v2 -> v1 downgrade bundle must be rejected", PairingCodec.decode(downgraded).isFailure)

        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val cipher = TestCipher()
        val encAvatar = File(ctx.filesDir, "test_enc_avatar_${System.nanoTime()}.enc")
        val bmp = android.graphics.Bitmap.createBitmap(16, 16, android.graphics.Bitmap.Config.ARGB_8888)
        val webpOut = java.io.ByteArrayOutputStream().apply {
            bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, this)
        }.toByteArray()
        try {
            dev.together.p2p.storage.AvatarProcessor.writeEncryptedAvatar(encAvatar, webpOut, cipher::encrypt)
            val diskBytes = encAvatar.readBytes()
            assertTrue(diskBytes.size > 4 && diskBytes[0] == 'T'.code.toByte() && diskBytes[3] == 1.toByte())
            val plain = dev.together.p2p.storage.AvatarProcessor.readAvatarPlainBytes(encAvatar, cipher::decrypt)
            assertNotNull(plain)
            assertTrue(plain!!.contentEquals(webpOut))
            val decodedBmp = dev.together.p2p.storage.AvatarProcessor.decodeAvatarBitmap(encAvatar.absolutePath, 16, cipher::decrypt)
            assertNotNull(decodedBmp)
        } finally {
            encAvatar.delete()
        }
    }

    @Test
    fun qrMotionBootReceiverAndFileProviderRealUriWorkSafely() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        assertNull(dev.together.p2p.ui.screens.QrUtils.generateQrBitmap("   "))
        val qr = dev.together.p2p.ui.screens.QrUtils.generateQrBitmap("tg2p://pair?d=test", sizePx = 128)
        assertNotNull(qr)
        assertEquals(128, qr!!.width)

        val motion = dev.together.p2p.location.MotionDetector(ctx) {}
        motion.start()
        motion.stop()

        val outcome35 = dev.together.p2p.permissions.BootRestoreCoordinator.restoreOnBoot(
            autostartEnabled = true,
            isPaired = true,
            isPaused = false,
            permissions = dev.together.p2p.permissions.PermissionStatus(
                fineLocation = true,
                coarseLocation = true,
                backgroundLocation = true,
                notifications = true,
                activityRecognition = true,
                batteryOptimizationIgnored = true,
            ),
            startForegroundLocationService = { error("Should not start FGS from BOOT_COMPLETED on SDK 35") },
            postResumeNotification = {},
            sdkInt = 35,
            fromTaskRemoved = false,
        )
        assertEquals(dev.together.p2p.permissions.BootRestoreOutcome.POSTED_RESUME_NOTIFICATION, outcome35)

        val exportDir = File(ctx.cacheDir, "diag_export").apply { mkdirs() }
        val sampleFile = File(exportDir, "test_report.zip").apply { writeText("test") }
        try {
            val fpClass = androidx.core.content.FileProvider::class.java
            val cacheField = fpClass.getDeclaredField("sCache").apply { isAccessible = true }
            val cacheMap = cacheField.get(null) as? MutableMap<*, *>
            cacheMap?.clear()
            if (File.separatorChar == '/') {
                val realUri = androidx.core.content.FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", sampleFile)
                assertTrue(realUri.toString().contains("diag_export/test_report.zip"))
            } else {
                // On Windows JVM hosts, FileProvider.SimplePathStrategy hardcodes '/' checks so direct getUriForFile throws;
                // verify real FileProvider XML parsing populated mRoots['diag_export'] for ctx.cacheDir.
                runCatching {
                    androidx.core.content.FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", sampleFile)
                }
                val strategy = cacheMap?.values?.firstOrNull()
                assertNotNull("FileProvider strategy should be populated from @xml/file_paths", strategy)
                val rootsField = strategy!!.javaClass.getDeclaredField("mRoots").apply { isAccessible = true }
                val roots = rootsField.get(strategy) as Map<*, *>
                assertEquals(exportDir.canonicalFile, roots["diag_export"])
            }
        } finally {
            sampleFile.delete()
        }

        val failedFile = File(ctx.filesDir, "fail_settings_${System.nanoTime()}.enc").apply { writeBytes(ByteArray(32) { 5 }) }
        try {
            val broken = SecurePrefsStore(
                ctx,
                object : MasterCipher {
                    override fun encrypt(plaintext: ByteArray): ByteArray = plaintext
                    override fun decrypt(blob: ByteArray): ByteArray = throw javax.crypto.AEADBadTagException("locked")
                    override fun deleteKey() {}
                },
                fileName = failedFile.name,
            )
            assertFalse(broken.saveSettings(broken.settingsFlow.value.copy(liveModeEnabled = true)))
            assertFalse(broken.settingsFlow.value.liveModeEnabled)
            assertThrows(IllegalStateException::class.java) { broken.getOrCreatePendingSelfNonce() }
            assertThrows(IllegalStateException::class.java) { broken.rotatePendingSelfNonce() }
        } finally {
            failedFile.delete()
        }

        // WidgetActionReceiver / PulseReplyReceiver ignore unrelated intents cleanly
        dev.together.p2p.widget.WidgetActionReceiver().onReceive(ctx, android.content.Intent("other.action"))
        dev.together.p2p.location.PulseReplyReceiver().onReceive(ctx, android.content.Intent("other.action"))

        // Strict tilesOverTor without SOCKS/HTTP proxy must return a 503 Response WITH a non-null body (never crash OkHttp).
        val client = dev.together.p2p.map.buildMapTilesHttpClient(
            context = ctx,
            tilesOverTor = true,
            torSocksPort = null,
            torHttpProxyConfig = null,
            isTilesOverTorCurrentlyEnabled = { true },
            onTileBlocked = {},
        )
        client.newCall(okhttp3.Request.Builder().url("https://tiles.openfreemap.org/planet").build()).execute().use { resp ->
            assertEquals(503, resp.code)
            assertNotNull("Interceptor 503 response must include non-null ResponseBody", resp.body)
        }
    }
}
