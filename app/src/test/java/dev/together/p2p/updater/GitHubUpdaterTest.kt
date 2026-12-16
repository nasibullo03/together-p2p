package dev.together.p2p.updater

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
}
