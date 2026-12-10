package dev.together.p2p.updater

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import dev.together.p2p.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data class UpToDate(val currentVersion: String) : UpdateState
    data class Available(val release: GitHubReleaseInfo) : UpdateState
    data class Downloading(val progressPct: Int, val release: GitHubReleaseInfo) : UpdateState
    data class ReadyToInstall(val release: GitHubReleaseInfo, val apkFile: File) : UpdateState
    data class NeedsInstallPermission(val release: GitHubReleaseInfo, val apkFile: File) : UpdateState
    data class Error(val message: String) : UpdateState
}

class GitHubSelfUpdater(
    private val context: Context,
) {
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    fun isSupported(): Boolean = BuildConfig.ENABLE_SELF_UPDATE

    suspend fun checkForUpdates(silentIfUpToDate: Boolean = false) = withContext(Dispatchers.IO) {
        if (!BuildConfig.ENABLE_SELF_UPDATE) {
            _state.value = UpdateState.Idle
            return@withContext
        }
        _state.value = UpdateState.Checking
        val url = "https://api.github.com/repos/${BuildConfig.GITHUB_REPO}/releases/latest"
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "TogetherP2P/${BuildConfig.VERSION_NAME}")
            .build()

        val body = runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    if (!silentIfUpToDate) {
                        _state.value = UpdateState.Error("GitHub HTTP ${resp.code}")
                    } else {
                        _state.value = UpdateState.Idle
                    }
                    return@withContext
                }
                resp.body?.string().orEmpty()
            }
        }.getOrElse { err ->
            if (!silentIfUpToDate) {
                _state.value = UpdateState.Error(err.localizedMessage ?: "Не удалось проверить обновления")
            } else {
                _state.value = UpdateState.Idle
            }
            return@withContext
        }

        val latest = GitHubReleaseParser.parseLatestRelease(body)
        if (latest == null) {
            _state.value = if (silentIfUpToDate) UpdateState.Idle else UpdateState.UpToDate(BuildConfig.VERSION_NAME)
            return@withContext
        }

        if (GitHubReleaseParser.isNewerVersion(BuildConfig.VERSION_NAME, latest.tagName)) {
            _state.value = UpdateState.Available(latest)
        } else {
            _state.value = if (silentIfUpToDate) UpdateState.Idle else UpdateState.UpToDate(BuildConfig.VERSION_NAME)
        }
    }

    suspend fun downloadAndVerify(release: GitHubReleaseInfo) = withContext(Dispatchers.IO) {
        if (!BuildConfig.ENABLE_SELF_UPDATE) return@withContext
        _state.value = UpdateState.Downloading(0, release)

        val expectedSha = release.checksumAssetUrl?.let { sumUrl ->
            runCatching {
                val sumReq = Request.Builder()
                    .url(sumUrl)
                    .header("User-Agent", "TogetherP2P/${BuildConfig.VERSION_NAME}")
                    .build()
                client.newCall(sumReq).execute().use { r ->
                    if (r.isSuccessful) {
                        GitHubReleaseParser.extractExpectedSha256(r.body?.string().orEmpty(), release.apkAssetName)
                    } else null
                }
            }.getOrNull()
        }

        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        updatesDir.listFiles()?.forEach { runCatching { it.delete() } }
        val targetApk = File(updatesDir, "together-update.apk")

        val downloadReq = Request.Builder()
            .url(release.apkDownloadUrl)
            .header("User-Agent", "TogetherP2P/${BuildConfig.VERSION_NAME}")
            .build()

        val downloaded = runCatching {
            client.newCall(downloadReq).execute().use { resp ->
                if (!resp.isSuccessful) {
                    error("Ошибка загрузки APK: HTTP ${resp.code}")
                }
                val body = resp.body ?: error("Пустой ответ от сервера релизов")
                val total = body.contentLength().coerceAtLeast(release.apkSizeBytes).coerceAtLeast(1L)
                body.byteStream().use { input ->
                    FileOutputStream(targetApk).use { out ->
                        val buf = ByteArray(16_384)
                        var copied = 0L
                        var lastPct = -1
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            copied += n
                            val pct = ((copied * 100L) / total).toInt().coerceIn(0, 100)
                            if (pct != lastPct && pct % 5 == 0) {
                                lastPct = pct
                                _state.value = UpdateState.Downloading(pct, release)
                            }
                        }
                    }
                }
                true
            }
        }

        if (downloaded.isFailure) {
            runCatching { targetApk.delete() }
            _state.value = UpdateState.Error(downloaded.exceptionOrNull()?.localizedMessage ?: "Ошибка загрузки обновления")
            return@withContext
        }

        when (val verify = ApkSignatureVerifier.verifyApkFile(context, targetApk, expectedSha)) {
            is ApkVerificationResult.Rejected -> {
                runCatching { targetApk.delete() }
                _state.value = UpdateState.Error(verify.reason)
            }
            is ApkVerificationResult.Verified -> {
                if (canInstallPackages()) {
                    _state.value = UpdateState.ReadyToInstall(release, targetApk)
                } else {
                    _state.value = UpdateState.NeedsInstallPermission(release, targetApk)
                }
            }
        }
    }

    fun canInstallPackages(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()

    fun openInstallPermissionSettings(hostContext: Context): Boolean = runCatching {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        hostContext.startActivity(intent)
        true
    }.getOrDefault(false)

    fun refreshInstallPermissionIfReady() {
        val current = _state.value
        if (current is UpdateState.NeedsInstallPermission && canInstallPackages()) {
            _state.value = UpdateState.ReadyToInstall(current.release, current.apkFile)
        }
    }

    fun installApk(hostContext: Context, apkFile: File): Boolean = runCatching {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        hostContext.startActivity(intent)
        true
    }.getOrDefault(false)

    fun dismissPrompt() {
        _state.value = UpdateState.Idle
    }
}
