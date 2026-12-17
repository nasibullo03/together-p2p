package dev.together.p2p.updater

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.FileProvider
import dev.together.p2p.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

data class GitHubEndpoints(
    val repo: String = BuildConfig.GITHUB_REPO,
    val latestReleaseApiUrl: String = "https://api.github.com/repos/$repo/releases/latest",
    val releasesListApiUrl: String = "https://api.github.com/repos/$repo/releases?per_page=8",
    val webLatestReleaseUrl: String = "https://github.com/$repo/releases/latest",
    val webExpandedAssetsTemplate: String = "https://github.com/$repo/releases/expanded_assets/{tag}",
)

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data class UpToDate(val currentVersion: String) : UpdateState
    data class Available(val release: GitHubReleaseInfo) : UpdateState
    data class Downloading(
        val progressPct: Int,
        val release: GitHubReleaseInfo,
        val downloadedBytes: Long = 0L,
        val totalBytes: Long = release.apkSizeBytes.coerceAtLeast(0L),
        val speedBytesPerSec: Long = 0L,
    ) : UpdateState
    data class ReadyToInstall(val release: GitHubReleaseInfo, val apkFile: File) : UpdateState
    data class NeedsInstallPermission(val release: GitHubReleaseInfo, val apkFile: File) : UpdateState
    data class Error(val message: String) : UpdateState
}

fun formatDownloadStatus(state: UpdateState.Downloading): String {
    val tag = state.release.tagName
    val totalMb = state.totalBytes.takeIf { it > 0L }?.let { formatMegabytes(it) }
    if (state.downloadedBytes <= 0L) {
        return if (totalMb != null) {
            "Загрузка $tag: соединение… ($totalMb МБ)"
        } else {
            "Загрузка $tag: соединение…"
        }
    }
    val doneMb = formatMegabytes(state.downloadedBytes)
    val progressPart = if (totalMb != null) {
        "${state.progressPct}% · $doneMb / $totalMb МБ"
    } else {
        "$doneMb МБ"
    }
    val speedPart = formatSpeed(state.speedBytesPerSec)?.let { " · $it" }.orEmpty()
    return "Загрузка $tag: $progressPart$speedPart"
}

private fun formatMegabytes(bytes: Long): String =
    String.format(Locale.US, "%.1f", bytes / (1024.0 * 1024.0))

private fun formatSpeed(bytesPerSec: Long): String? = when {
    bytesPerSec >= 1024L * 1024L -> String.format(Locale.US, "%.1f МБ/с", bytesPerSec / (1024.0 * 1024.0))
    bytesPerSec >= 1024L -> "${bytesPerSec / 1024L} КБ/с"
    else -> null
}

class GitHubSelfUpdater(
    private val context: Context,
    private val endpoints: GitHubEndpoints = GitHubEndpoints(),
    private val currentVersion: String = BuildConfig.VERSION_NAME,
    private val enabled: Boolean = BuildConfig.ENABLE_SELF_UPDATE,
    private val downloader: ParallelApkDownloader = ParallelApkDownloader(),
) {
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    @Volatile
    private var lastSuccessfulCheckAtMs: Long = 0L

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    fun isSupported(): Boolean = enabled

    suspend fun checkForUpdatesIfNeeded(maxAgeMs: Long = AUTO_CHECK_INTERVAL_MS) {
        if (!enabled) return
        val cur = _state.value
        if (cur is UpdateState.Checking || cur is UpdateState.Downloading ||
            cur is UpdateState.ReadyToInstall || cur is UpdateState.NeedsInstallPermission ||
            cur is UpdateState.Available
        ) {
            return
        }
        val elapsed = System.currentTimeMillis() - lastSuccessfulCheckAtMs
        if (lastSuccessfulCheckAtMs == 0L || elapsed >= maxAgeMs) {
            checkForUpdates(silentIfUpToDate = true)
        }
    }

    suspend fun checkForUpdates(silentIfUpToDate: Boolean = false) = withContext(Dispatchers.IO) {
        if (!enabled) {
            _state.value = UpdateState.Idle
            return@withContext
        }
        _state.value = UpdateState.Checking

        val resolved = resolveLatestReleaseWithFallback()
        if (resolved.isFailure) {
            val message = resolved.exceptionOrNull()?.localizedMessage ?: "Не удалось проверить обновления"
            _state.value = if (silentIfUpToDate) UpdateState.Idle else UpdateState.Error(message)
            return@withContext
        }

        val latest = resolved.getOrNull()
        if (latest == null) {
            _state.value = if (silentIfUpToDate) {
                UpdateState.Idle
            } else {
                UpdateState.Error("На GitHub не найден релиз с APK-файлом")
            }
            return@withContext
        }

        lastSuccessfulCheckAtMs = System.currentTimeMillis()
        if (GitHubReleaseParser.isNewerVersion(currentVersion, latest.tagName)) {
            _state.value = UpdateState.Available(latest)
        } else {
            runCatching { File(context.cacheDir, "updates").deleteRecursively() }
            _state.value = if (silentIfUpToDate) UpdateState.Idle else UpdateState.UpToDate(currentVersion)
        }
    }

    private fun resolveLatestReleaseWithFallback(): Result<GitHubReleaseInfo?> {
        var lastError: Throwable? = null

        // 1. Primary: GitHub REST API /releases/latest (cache-busted)
        val latestApiResult = executeStringGet(endpoints.latestReleaseApiUrl, acceptJson = true)
        latestApiResult.onSuccess { body ->
            val parsed = GitHubReleaseParser.parseLatestRelease(body)
            if (parsed != null) return Result.success(parsed)
            lastError = IllegalStateException("Некорректный ответ API релизов")
        }.onFailure { err ->
            lastError = err
        }

        // 2. Fallback A: GitHub REST API /releases list (finds highest valid APK release even if latest flag missed or pending assets)
        val listApiResult = executeStringGet(endpoints.releasesListApiUrl, acceptJson = true)
        listApiResult.onSuccess { body ->
            val parsed = GitHubReleaseParser.parseHighestValidReleaseFromList(body)
            if (parsed != null) return Result.success(parsed)
        }.onFailure { err ->
            lastError = err
        }

        // 3. Fallback B: Rate-limit-free GitHub Web redirect + expanded_assets HTML fragment
        val webResult = resolveViaWebFallback()
        if (webResult.isSuccess) {
            return webResult
        }

        return Result.failure(lastError ?: webResult.exceptionOrNull() ?: IllegalStateException("GitHub недоступен"))
    }

    private fun resolveViaWebFallback(): Result<GitHubReleaseInfo?> = runCatching {
        val redirectReq = Request.Builder()
            .url(endpoints.webLatestReleaseUrl)
            .cacheControl(CacheControl.FORCE_NETWORK)
            .header("User-Agent", "TogetherP2P/$currentVersion")
            .build()

        val tagName = client.newCall(redirectReq).execute().use { resp ->
            if (!resp.isSuccessful) error("GitHub web HTTP ${resp.code}")
            val finalPath = resp.request.url.encodedPath
            val tagMarker = "/releases/tag/"
            val idx = finalPath.indexOf(tagMarker)
            if (idx < 0) error("Релиз не найден на странице GitHub")
            finalPath.substring(idx + tagMarker.length).substringBefore('/').substringBefore('?').trim()
        }
        if (tagName.isBlank()) error("Пустой тег релиза")

        val expandedUrl = endpoints.webExpandedAssetsTemplate.replace("{tag}", tagName)
        val expandedHtml = executeStringGet(expandedUrl, acceptJson = false).getOrThrow()
        GitHubReleaseParser.parseWebExpandedAssets(
            repo = endpoints.repo,
            tagName = tagName,
            expandedAssetsHtml = expandedHtml,
        ) ?: error("APK не найден в релизе $tagName")
    }

    private fun executeStringGet(url: String, acceptJson: Boolean): Result<String> = runCatching {
        val builder = Request.Builder()
            .url(url)
            .cacheControl(CacheControl.FORCE_NETWORK)
            .header("User-Agent", "TogetherP2P/$currentVersion")
        if (acceptJson) {
            builder.header("Accept", "application/vnd.github+json")
        }
        client.newCall(builder.build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                error("GitHub HTTP ${resp.code}")
            }
            resp.body?.string().orEmpty()
        }
    }

    suspend fun downloadAndVerify(release: GitHubReleaseInfo) = withContext(Dispatchers.IO) {
        if (!enabled) return@withContext
        _state.value = UpdateState.Downloading(0, release)

        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        updatesDir.listFiles()?.forEach { runCatching { it.delete() } }
        val targetApk = File(updatesDir, "together-update.apk")

        val wakeLock = runCatching {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Together:ApkUpdate")?.apply {
                setReferenceCounted(false)
                acquire(20L * 60_000L)
            }
        }.getOrNull()

        val downloaded = try {
            val expectedSha = if (release.checksumAssetUrl != null) {
                val sumRes = executeStringGet(release.checksumAssetUrl, acceptJson = false)
                ensureActive()
                if (sumRes.isFailure) {
                    _state.value = UpdateState.Error("Не удалось загрузить контрольную сумму SHA256SUMS.txt")
                    return@withContext
                }
                GitHubReleaseParser.extractExpectedSha256(sumRes.getOrThrow(), release.apkAssetName)
                    ?: run {
                        _state.value = UpdateState.Error("Хэш ${release.apkAssetName} отсутствует в SHA256SUMS.txt")
                        return@withContext
                    }
            } else null

            downloader.downloadFile(
                url = release.apkDownloadUrl,
                expectedSizeHint = release.apkSizeBytes,
                userAgent = "TogetherP2P/$currentVersion",
                targetFile = targetApk,
                onProgress = { progress ->
                    _state.value = UpdateState.Downloading(
                        progressPct = progress.progressPct,
                        release = release,
                        downloadedBytes = progress.downloadedBytes,
                        totalBytes = progress.totalBytes,
                        speedBytesPerSec = progress.speedBytesPerSec,
                    )
                },
            )
            Result.success(expectedSha)
        } catch (cancel: CancellationException) {
            runCatching { targetApk.delete() }
            if (_state.value is UpdateState.Downloading) {
                _state.value = UpdateState.Idle
            }
            throw cancel
        } catch (err: Throwable) {
            ensureActive()
            Result.failure(err)
        } finally {
            runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
        }

        if (downloaded.isFailure) {
            runCatching { targetApk.delete() }
            _state.value = UpdateState.Error(downloaded.exceptionOrNull()?.localizedMessage ?: "Ошибка загрузки обновления")
            return@withContext
        }

        val expectedSha = downloaded.getOrNull()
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
            if (current.apkFile.exists()) {
                _state.value = UpdateState.ReadyToInstall(current.release, current.apkFile)
            } else {
                _state.value = UpdateState.Error("Файл обновления был очищен системой — повторите загрузку")
            }
        }
    }

    fun installApk(hostContext: Context, apkFile: File): Boolean {
        if (!apkFile.exists()) {
            _state.value = UpdateState.Error("Файл обновления не найден — повторите загрузку")
            return false
        }
        val launched = runCatching {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            hostContext.startActivity(intent)
            true
        }.getOrElse { err ->
            _state.value = UpdateState.Error("Не удалось открыть установщик: ${err.localizedMessage ?: "ошибка Intent"}")
            false
        }
        return launched
    }

    fun dismissPrompt() {
        _state.value = UpdateState.Idle
    }

    companion object {
        private const val AUTO_CHECK_INTERVAL_MS = 6L * 3_600_000L
    }
}
