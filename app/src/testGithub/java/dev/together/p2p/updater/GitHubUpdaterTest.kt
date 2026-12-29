package dev.together.p2p.updater

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GitHubUpdaterTest {

    @Test
    fun comparesSemanticVersionsCorrectly() {
        assertTrue(GitHubReleaseParser.isNewerVersion("1.0.0", "v1.0.1"))
        assertTrue(GitHubReleaseParser.isNewerVersion("1.0.0", "1.1.0"))
        assertTrue(GitHubReleaseParser.isNewerVersion("1.9.9", "v2.0.0"))
        assertFalse(GitHubReleaseParser.isNewerVersion("1.0.0", "v1.0.0"))
        assertFalse(GitHubReleaseParser.isNewerVersion("1.0.2", "v1.0.1"))
        assertFalse(GitHubReleaseParser.isNewerVersion("1.0.0", "v1.0.0-beta"))
    }

    @Test
    fun parsesGitHubReleaseJsonPreferringGithubFlavorApk() {
        val sampleJson = """
            {
              "tag_name": "v1.0.2",
              "name": "Together P2P 1.0.2",
              "body": "Улучшена стабильность мостов Snowflake",
              "html_url": "https://github.com/nasibullo03/together-p2p/releases/tag/v1.0.2",
              "draft": false,
              "prerelease": false,
              "assets": [
                {
                  "name": "together-p2p-play-release.apk",
                  "size": 52000000,
                  "browser_download_url": "https://github.com/nasibullo03/together-p2p/releases/download/v1.0.2/together-p2p-play-release.apk"
                },
                {
                  "name": "together-p2p-github-release.apk",
                  "size": 52100000,
                  "browser_download_url": "https://github.com/nasibullo03/together-p2p/releases/download/v1.0.2/together-p2p-github-release.apk"
                },
                {
                  "name": "SHA256SUMS.txt",
                  "size": 256,
                  "browser_download_url": "https://github.com/nasibullo03/together-p2p/releases/download/v1.0.2/SHA256SUMS.txt"
                }
              ]
            }
        """.trimIndent()

        val release = GitHubReleaseParser.parseLatestRelease(sampleJson)
        assertNotNull(release)
        assertEquals("v1.0.2", release!!.tagName)
        assertEquals("together-p2p-github-release.apk", release.apkAssetName)
        assertTrue(release.apkDownloadUrl.endsWith("together-p2p-github-release.apk"))
        assertTrue(release.checksumAssetUrl!!.endsWith("SHA256SUMS.txt"))
    }

    @Test
    fun parsesChecksumFileAndVerifiesDownloadedApkHash() {
        val sampleSums = """
            aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa  together-p2p-play-release.apk
            bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb  together-p2p-github-release.apk
        """.trimIndent()
        val parsed = GitHubReleaseParser.extractExpectedSha256(sampleSums, "together-p2p-github-release.apk")
        assertEquals("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", parsed)
        assertNull(GitHubReleaseParser.extractExpectedSha256(sampleSums, "missing.apk"))
    }

    @Test
    fun parsesReleasesArrayChoosingHighestValidNonPrereleaseWithApk() {
        val releasesJson = """
            [
              {
                "tag_name": "v1.5.0-rc1",
                "name": "v1.5.0-rc1",
                "draft": false,
                "prerelease": true,
                "assets": [
                  { "name": "together-p2p-github-release.apk", "size": 100, "browser_download_url": "https://example.com/rc.apk" }
                ]
              },
              {
                "tag_name": "v1.4.1",
                "name": "v1.4.1",
                "draft": false,
                "prerelease": false,
                "assets": []
              },
              {
                "tag_name": "v1.4.0",
                "name": "Together P2P v1.4.0",
                "body": "Главный релиз",
                "html_url": "https://github.com/nasibullo03/together-p2p/releases/tag/v1.4.0",
                "draft": false,
                "prerelease": false,
                "assets": [
                  { "name": "together-p2p-github-release.apk", "size": 180000000, "browser_download_url": "https://github.com/nasibullo03/together-p2p/releases/download/v1.4.0/together-p2p-github-release.apk" },
                  { "name": "SHA256SUMS.txt", "size": 200, "browser_download_url": "https://github.com/nasibullo03/together-p2p/releases/download/v1.4.0/SHA256SUMS.txt" }
                ]
              }
            ]
        """.trimIndent()

        val chosen = GitHubReleaseParser.parseHighestValidReleaseFromList(releasesJson)
        assertNotNull(chosen)
        assertEquals("v1.4.0", chosen!!.tagName)
        assertEquals("together-p2p-github-release.apk", chosen.apkAssetName)
    }

    @Test
    fun parsesGitHubWebExpandedAssetsHtmlWhenApiRateLimited() {
        val html = """
            <ul>
              <li><a href="/nasibullo03/together-p2p/releases/download/v1.4.0/together-p2p-play-release.apk">together-p2p-play-release.apk</a></li>
              <li><a href="/nasibullo03/together-p2p/releases/download/v1.4.0/together-p2p-github-release.apk">together-p2p-github-release.apk</a></li>
              <li><a href="/nasibullo03/together-p2p/releases/download/v1.4.0/SHA256SUMS.txt">SHA256SUMS.txt</a></li>
            </ul>
        """.trimIndent()

        val parsed = GitHubReleaseParser.parseWebExpandedAssets(
            repo = "nasibullo03/together-p2p",
            tagName = "v1.4.0",
            expandedAssetsHtml = html,
        )
        assertNotNull(parsed)
        assertEquals("v1.4.0", parsed!!.tagName)
        assertEquals(
            "https://github.com/nasibullo03/together-p2p/releases/download/v1.4.0/together-p2p-github-release.apk",
            parsed.apkDownloadUrl,
        )
        assertEquals(
            "https://github.com/nasibullo03/together-p2p/releases/download/v1.4.0/SHA256SUMS.txt",
            parsed.checksumAssetUrl,
        )
    }

    @Test
    fun updaterFallsBackWhenLatestApiReturns403AndDoesNotMaskParseErrorAsUpToDate() = kotlinx.coroutines.test.runTest {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl = "http://127.0.0.1:${server.address.port}"
        var mode = "RATE_LIMITED_API_WITH_WEB_FALLBACK"

        server.createContext("/api/releases/latest") { ex ->
            val (code, body) = when (mode) {
                "RATE_LIMITED_API_WITH_WEB_FALLBACK" -> 403 to """{"message":"API rate limit exceeded"}"""
                else -> 200 to """{"invalid_json_without_tag":true}"""
            }
            val bytes = body.toByteArray()
            ex.sendResponseHeaders(code, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.createContext("/api/releases") { ex ->
            val bytes = """{"message":"rate limit"}""".toByteArray()
            ex.sendResponseHeaders(403, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.createContext("/web/releases/latest") { ex ->
            ex.responseHeaders.add("Location", "$baseUrl/web/releases/tag/v1.4.0")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        server.createContext("/web/releases/tag/v1.4.0") { ex ->
            val bytes = "<html>Release v1.4.0</html>".toByteArray()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.createContext("/web/releases/expanded_assets/v1.4.0") { ex ->
            val bytes = """<a href="/nasibullo03/together-p2p/releases/download/v1.4.0/together-p2p-github-release.apk">apk</a>""".toByteArray()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()

        try {
            val updater = GitHubSelfUpdater(
                context = androidx.test.core.app.ApplicationProvider.getApplicationContext(),
                endpoints = GitHubEndpoints(
                    repo = "nasibullo03/together-p2p",
                    latestReleaseApiUrl = "$baseUrl/api/releases/latest",
                    releasesListApiUrl = "$baseUrl/api/releases",
                    webLatestReleaseUrl = "$baseUrl/web/releases/latest",
                    webExpandedAssetsTemplate = "$baseUrl/web/releases/expanded_assets/{tag}",
                ),
                currentVersion = "1.3.0",
                enabled = true,
            )
            updater.checkForUpdates(silentIfUpToDate = false)
            val st1 = updater.state.value
            assertTrue("Expected UpdateState.Available after 403 API fallback, got $st1", st1 is UpdateState.Available)
            assertEquals("v1.4.0", (st1 as UpdateState.Available).release.tagName)

            mode = "INVALID_BODY"
            // Simulate invalid API + unavailable web fallback to ensure invalid payload is NOT masked as UpToDate
            val brokenUpdater = GitHubSelfUpdater(
                context = androidx.test.core.app.ApplicationProvider.getApplicationContext(),
                endpoints = GitHubEndpoints(
                    repo = "nasibullo03/together-p2p",
                    latestReleaseApiUrl = "$baseUrl/api/releases/latest",
                    releasesListApiUrl = "$baseUrl/api/releases",
                    webLatestReleaseUrl = "$baseUrl/nonexistent",
                    webExpandedAssetsTemplate = "$baseUrl/nonexistent/{tag}",
                ),
                currentVersion = "1.3.0",
                enabled = true,
            )
            brokenUpdater.checkForUpdates(silentIfUpToDate = false)
            val st2 = brokenUpdater.state.value
            assertTrue("Expected UpdateState.Error on invalid payload, got $st2", st2 is UpdateState.Error)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun selectsMatchingDeviceAbiApkWithoutConfusingX86WithX86_64AndFallsBackToUniversal() {
        val multiAbiJson = """
            {
              "tag_name": "v1.4.0",
              "name": "Together P2P 1.4.0",
              "html_url": "https://github.com/nasibullo03/together-p2p/releases/tag/v1.4.0",
              "draft": false,
              "prerelease": false,
              "assets": [
                { "name": "together-p2p-play-release.apk", "size": 52000000, "browser_download_url": "https://github.com/nasibullo03/together-p2p/releases/download/v1.4.0/together-p2p-play-release.apk" },
                { "name": "together-p2p-github-x86_64-release.apk", "size": 62000000, "browser_download_url": "https://github.com/nasibullo03/together-p2p/releases/download/v1.4.0/together-p2p-github-x86_64-release.apk" },
                { "name": "together-p2p-github-armeabi-v7a-release.apk", "size": 51000000, "browser_download_url": "https://github.com/nasibullo03/together-p2p/releases/download/v1.4.0/together-p2p-github-armeabi-v7a-release.apk" },
                { "name": "together-p2p-github-arm64-v8a-release.apk", "size": 58000000, "browser_download_url": "https://github.com/nasibullo03/together-p2p/releases/download/v1.4.0/together-p2p-github-arm64-v8a-release.apk" },
                { "name": "together-p2p-github-release.apk", "size": 183000000, "browser_download_url": "https://github.com/nasibullo03/together-p2p/releases/download/v1.4.0/together-p2p-github-release.apk" }
              ]
            }
        """.trimIndent()

        val arm64 = GitHubReleaseParser.parseLatestRelease(multiAbiJson, preferredAbis = listOf("arm64-v8a", "armeabi-v7a"))
        assertEquals("together-p2p-github-arm64-v8a-release.apk", arm64?.apkAssetName)

        val armv7 = GitHubReleaseParser.parseLatestRelease(multiAbiJson, preferredAbis = listOf("armeabi-v7a"))
        assertEquals("together-p2p-github-armeabi-v7a-release.apk", armv7?.apkAssetName)

        // 32-bit "x86" must NOT match "x86_64" OR universal (which strips lib/x86/**)
        val x86Fallback = GitHubReleaseParser.parseLatestRelease(multiAbiJson, preferredAbis = listOf("x86"))
        assertNull("x86-only devices must not receive universal APK lacking lib/x86", x86Fallback)

        // Non-GitHub CDN domain must be rejected
        val untrustedJson = """
            {
              "tag_name": "v1.4.0",
              "draft": false,
              "prerelease": false,
              "assets": [
                { "name": "together-p2p-github-release.apk", "size": 50000000, "browser_download_url": "https://evil.example.com/app.apk" }
              ]
            }
        """.trimIndent()
        assertNull("Non-GitHub APK host must be rejected", GitHubReleaseParser.parseLatestRelease(untrustedJson))

        val webHtml = """
            <a href="/nasibullo03/together-p2p/releases/download/v1.4.0/together-p2p-github-x86_64-release.apk">x86_64</a>
            <a href="/nasibullo03/together-p2p/releases/download/v1.4.0/together-p2p-github-arm64-v8a-release.apk">arm64</a>
            <a href="/nasibullo03/together-p2p/releases/download/v1.4.0/together-p2p-github-release.apk">universal</a>
        """.trimIndent()
        val webArm64 = GitHubReleaseParser.parseWebExpandedAssets(
            repo = "nasibullo03/together-p2p",
            tagName = "v1.4.0",
            expandedAssetsHtml = webHtml,
            preferredAbis = listOf("arm64-v8a"),
        )
        assertEquals("together-p2p-github-arm64-v8a-release.apk", webArm64?.apkAssetName)
    }

    @Test
    fun parallelDownloaderUsesMultipleRangeRequestsAndRetriesTransientChunkFailure() = kotlinx.coroutines.test.runTest {
        val payload = ByteArray(140 * 1024) { i -> ((i * 31 + 7) and 0xFF).toByte() }
        val rangeCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val injectedChunkFailure = java.util.concurrent.atomic.AtomicBoolean(false)

        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = java.util.concurrent.Executors.newCachedThreadPool()
        val baseUrl = "http://127.0.0.1:${server.address.port}"

        server.createContext("/releases/download/v1.4.0/app.apk") { ex ->
            ex.responseHeaders.add("Location", "$baseUrl/cdn/app.apk")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        server.createContext("/cdn/app.apk") { ex ->
            val rangeHeader = ex.requestHeaders.getFirst("Range")
            if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                val spec = rangeHeader.removePrefix("bytes=").split("-")
                val start = spec[0].toInt()
                val end = (spec.getOrNull(1)?.takeIf { it.isNotBlank() }?.toInt() ?: (payload.size - 1))
                    .coerceAtMost(payload.size - 1)
                if (start > 0 && injectedChunkFailure.compareAndSet(false, true)) {
                    val err = "transient".toByteArray()
                    ex.sendResponseHeaders(500, err.size.toLong())
                    ex.responseBody.use { it.write(err) }
                    return@createContext
                }
                rangeCalls.incrementAndGet()
                val len = end - start + 1
                ex.responseHeaders.add("Content-Range", "bytes $start-$end/${payload.size}")
                ex.responseHeaders.add("Accept-Ranges", "bytes")
                ex.sendResponseHeaders(206, len.toLong())
                ex.responseBody.use { it.write(payload, start, len) }
            } else {
                ex.sendResponseHeaders(200, payload.size.toLong())
                ex.responseBody.use { it.write(payload) }
            }
        }
        server.start()

        val outFile = kotlin.io.path.createTempFile("parallel-test", ".apk").toFile()
        try {
            val downloader = ParallelApkDownloader(
                chunkSizeBytes = 32 * 1024L,
                maxConcurrency = 4,
                minSegmentedBytes = 40 * 1024L,
                maxChunkRetries = 2,
                progressIntervalMs = 0L,
            )
            val snapshots = mutableListOf<DownloadProgress>()
            downloader.downloadFile(
                url = "$baseUrl/releases/download/v1.4.0/app.apk",
                expectedSizeHint = payload.size.toLong(),
                userAgent = "TogetherTest/1.0",
                targetFile = outFile,
                onProgress = { snapshots += it },
            )

            assertTrue("Expected >= 4 range calls, got ${rangeCalls.get()}", rangeCalls.get() >= 4)
            assertTrue("Expected failure injection to trigger and recover", injectedChunkFailure.get())
            assertTrue(snapshots.isNotEmpty())
            assertEquals(payload.size.toLong(), outFile.length())
            assertTrue(payload.contentEquals(outFile.readBytes()))
        } finally {
            outFile.delete()
            server.stop(0)
        }
    }

    @Test
    fun parallelDownloaderFallsBackToSingleStreamWithoutRangeSupport() = kotlinx.coroutines.test.runTest {
        val payload = ByteArray(90 * 1024) { i -> ((i * 17 + 3) and 0xFF).toByte() }
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl = "http://127.0.0.1:${server.address.port}"

        server.createContext("/direct.apk") { ex ->
            ex.sendResponseHeaders(200, payload.size.toLong())
            ex.responseBody.use { it.write(payload) }
        }
        server.start()

        val outFile = kotlin.io.path.createTempFile("single-fallback", ".apk").toFile()
        try {
            val downloader = ParallelApkDownloader(
                chunkSizeBytes = 32 * 1024L,
                maxConcurrency = 4,
                minSegmentedBytes = 40 * 1024L,
                progressIntervalMs = 0L,
            )
            downloader.downloadFile(
                url = "$baseUrl/direct.apk",
                expectedSizeHint = payload.size.toLong(),
                userAgent = "TogetherTest/1.0",
                targetFile = outFile,
                onProgress = {},
            )
            assertEquals(payload.size.toLong(), outFile.length())
            assertTrue(payload.contentEquals(outFile.readBytes()))
        } finally {
            outFile.delete()
            server.stop(0)
        }
    }

    @Test
    fun formatsDownloadStatusWithMegabytesAndSpeedCleanly() {
        val release = GitHubReleaseInfo(
            tagName = "v1.4.0",
            title = "v1.4.0",
            notes = "",
            htmlUrl = "https://example.com",
            apkAssetName = "app.apk",
            apkDownloadUrl = "https://example.com/app.apk",
            apkSizeBytes = 58L * 1024L * 1024L,
            checksumAssetUrl = null,
        )
        val statusFast = formatDownloadStatus(
            UpdateState.Downloading(
                progressPct = 50,
                release = release,
                downloadedBytes = 29L * 1024L * 1024L,
                totalBytes = 58L * 1024L * 1024L,
                speedBytesPerSec = 1_536L * 1024L, // 1.5 MB/s
            )
        )
        assertEquals("Загрузка v1.4.0: 50% · 29.0 / 58.0 МБ · 1.5 МБ/с", statusFast)

        val statusStarting = formatDownloadStatus(
            UpdateState.Downloading(
                progressPct = 0,
                release = release,
                downloadedBytes = 0L,
                totalBytes = 58L * 1024L * 1024L,
                speedBytesPerSec = 0L,
            )
        )
        assertEquals("Загрузка v1.4.0: соединение… (58.0 МБ)", statusStarting)
    }

    @Test(timeout = 10_000L)
    fun cancellingDownloadDuringChecksumFetchResetsStateToIdle() = runBlocking {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val startedLatch = java.util.concurrent.CountDownLatch(1)
        val releaseLatch = java.util.concurrent.CountDownLatch(1)
        server.createContext("/slow/SHA256SUMS.txt") { ex ->
            startedLatch.countDown()
            runCatching { releaseLatch.await(5, java.util.concurrent.TimeUnit.SECONDS) }
            ex.close()
        }
        server.start()
        val baseUrl = "http://127.0.0.1:${server.address.port}"
        try {
            val updater = GitHubSelfUpdater(
                context = androidx.test.core.app.ApplicationProvider.getApplicationContext(),
                endpoints = GitHubEndpoints(repo = "nasibullo03/together-p2p"),
                currentVersion = "1.3.0",
                enabled = true,
            )
            val release = GitHubReleaseInfo(
                tagName = "v1.4.0",
                title = "v1.4.0",
                notes = "",
                htmlUrl = "$baseUrl/tag",
                apkAssetName = "together-p2p-github-release.apk",
                apkDownloadUrl = "$baseUrl/slow/app.apk",
                apkSizeBytes = 1_000_000L,
                checksumAssetUrl = "$baseUrl/slow/SHA256SUMS.txt",
            )
            val job = launch(Dispatchers.IO) {
                updater.downloadAndVerify(release)
            }
            assertTrue(startedLatch.await(3, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(updater.state.value is UpdateState.Downloading)
            job.cancel()
            releaseLatch.countDown()
            job.join()
            assertTrue("Expected UpdateState.Idle after cancellation, got ${updater.state.value}", updater.state.value is UpdateState.Idle)
        } finally {
            releaseLatch.countDown()
            server.stop(0)
        }
    }
}
