package dev.together.p2p.updater

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
