package dev.together.p2p.updater

import android.content.Context
import android.content.pm.PackageInfo
import androidx.test.core.app.ApplicationProvider
import dev.together.p2p.BuildConfig
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GithubFlavorUpdaterSecurityTest {

    @Test
    fun updaterFailsClosedWithoutSha256SumsAndVerifierRejectsMissingChecksum(): Unit = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val tmpApk = File(ctx.cacheDir, "audit_missing_sha.apk").apply { writeBytes(ByteArray(2048) { 7 }) }
        try {
            val verifyRes = ApkSignatureVerifier.verifyApkFile(
                context = ctx,
                apkFile = tmpApk,
                expectedSha256Hex = null,
                requireChecksum = true,
            )
            assertTrue("Expected Verifier to reject missing SHA-256 when required", verifyRes is ApkVerificationResult.Rejected)

            val malformedShaRes = ApkSignatureVerifier.verifyApkFile(
                context = ctx,
                apkFile = tmpApk,
                expectedSha256Hex = "not-valid-hex",
                requireChecksum = true,
            )
            assertTrue("Expected Verifier to reject malformed SHA-256", malformedShaRes is ApkVerificationResult.Rejected)
        } finally {
            tmpApk.delete()
        }

        val updater = GitHubSelfUpdater(
            context = ctx,
            endpoints = GitHubEndpoints(repo = "nasibullo03/together-p2p"),
            currentVersion = "1.5.1",
            enabled = true,
            requireChecksum = true,
        )
        val releaseWithoutSums = GitHubReleaseInfo(
            tagName = "v1.6.0",
            title = "v1.6.0",
            notes = "",
            htmlUrl = "https://github.com/nasibullo03/together-p2p/releases/tag/v1.6.0",
            apkAssetName = "together-p2p-github-release.apk",
            apkDownloadUrl = "https://github.com/nasibullo03/together-p2p/releases/download/v1.6.0/together-p2p-github-release.apk",
            apkSizeBytes = 10_000_000L,
            checksumAssetUrl = null,
        )
        updater.downloadAndVerify(releaseWithoutSums)
        assertTrue("Expected updater to reject release without SHA256SUMS.txt", updater.state.value is UpdateState.Error)
    }

    @Test
    fun gitHubParserNeverPicksPlayApkOrForeignAbiAndVerifierRejectsBadSha(): Unit = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val onlyPlayOrWrongAbiJson = """
            {
              "tag_name": "v1.6.0",
              "name": "v1.6.0",
              "draft": false,
              "prerelease": false,
              "assets": [
                { "name": "together-p2p-play-release.apk", "size": 50000000, "browser_download_url": "https://github.com/nasibullo03/together-p2p/releases/download/v1.6.0/together-p2p-play-release.apk" },
                { "name": "together-p2p-github-x86_64-release.apk", "size": 60000000, "browser_download_url": "https://github.com/nasibullo03/together-p2p/releases/download/v1.6.0/together-p2p-github-x86_64-release.apk" }
              ]
            }
        """.trimIndent()
        val parsed = GitHubReleaseParser.parseLatestRelease(onlyPlayOrWrongAbiJson, preferredAbis = listOf("arm64-v8a"))
        assertNull("Updater must never select play APK or foreign x86_64 ABI for arm64-v8a device", parsed)

        val tmpApk = File(ctx.cacheDir, "fake_test.apk").apply { writeBytes(ByteArray(2048) { 42 }) }
        try {
            val res = ApkSignatureVerifier.verifyApkFile(ctx, tmpApk, expectedSha256Hex = "0".repeat(64))
            assertTrue(res is ApkVerificationResult.Rejected)
        } finally {
            tmpApk.delete()
        }
    }

    @Test
    fun githubFlavorEnablesSelfUpdateAndVerifierChecksSigningCertsPastSha256() {
        assertTrue(BuildConfig.ENABLE_SELF_UPDATE)
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val updater = AppUpdaterFactory.create(
            context = ctx,
            torProxyProvider = { null },
            useTorProvider = { false },
            diagnosticLogger = null,
        )
        assertTrue("github flavor must instantiate GitHubSelfUpdater", updater is GitHubSelfUpdater)
        assertTrue(updater.isSupported())

        val apkBytes = "dummy_apk_payload_for_cert_check".toByteArray()
        val shaHex = MessageDigest.getInstance("SHA-256").digest(apkBytes).joinToString("") { "%02x".format(it) }
        val tmpApk = File(ctx.cacheDir, "cert_check.apk").apply { writeBytes(apkBytes) }
        try {
            val shadowPm = Shadows.shadowOf(ctx.packageManager)
            val installedInfo = PackageInfo().apply {
                packageName = ctx.packageName
                longVersionCode = 8L
            }
            val archiveInfoMismatch = PackageInfo().apply {
                packageName = "com.evil.spoof"
                longVersionCode = 99L
            }
            shadowPm.installPackage(installedInfo)
            shadowPm.setPackageArchiveInfo(tmpApk.absolutePath, archiveInfoMismatch)
            val pkgMismatch = ApkSignatureVerifier.verifyApkFile(ctx, tmpApk, expectedSha256Hex = shaHex, requireChecksum = true)
            assertTrue("Mismatched archive packageName must be rejected past SHA-256", pkgMismatch is ApkVerificationResult.Rejected)

            val downgradeArchive = PackageInfo().apply {
                packageName = ctx.packageName
                longVersionCode = 8L
            }
            shadowPm.setPackageArchiveInfo(tmpApk.absolutePath, downgradeArchive)
            val verReject = ApkSignatureVerifier.verifyApkFile(ctx, tmpApk, expectedSha256Hex = shaHex, requireChecksum = true)
            assertTrue("Same/lower versionCode must be rejected past SHA-256", verReject is ApkVerificationResult.Rejected)
        } finally {
            tmpApk.delete()
        }
    }
}
