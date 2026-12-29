package dev.together.p2p.updater

import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import dev.together.p2p.BuildConfig
import dev.together.p2p.diagnostics.DiagnosticComponent
import dev.together.p2p.diagnostics.DiagnosticEventId
import dev.together.p2p.diagnostics.DiagnosticLevel
import dev.together.p2p.diagnostics.DiagnosticLogger
import dev.together.p2p.diagnostics.DiagnosticPrivacyFilter
import dev.together.p2p.diagnostics.DiagnosticResult
import dev.together.p2p.tor.TorHttpProxyConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

data class GitHubEndpoints(
    val repo: String = BuildConfig.GITHUB_REPO,
    val latestReleaseApiUrl: String = "https://api.github.com/repos/$repo/releases/latest",
    val releasesListApiUrl: String = "https://api.github.com/repos/$repo/releases?per_page=8",
    val webLatestReleaseUrl: String = "https://github.com/$repo/releases/latest",
    val webExpandedAssetsTemplate: String = "https://github.com/$repo/releases/expanded_assets/{tag}",
)

class GitHubSelfUpdater(
    private val context: Context,
    private val endpoints: GitHubEndpoints = GitHubEndpoints(),
    private val currentVersion: String = BuildConfig.VERSION_NAME,
    private val enabled: Boolean = BuildConfig.ENABLE_SELF_UPDATE,
    private val downloader: ParallelApkDownloader? = null,
    private val requireChecksum: Boolean = true,
    private val torProxyProvider: () -> TorHttpProxyConfig? = { null },
    private val useTorProvider: () -> Boolean = { false },
    private val diagnosticLogger: DiagnosticLogger? = null,
) : AppUpdater {
    private val activeDownloader: ParallelApkDownloader by lazy {
        downloader ?: ParallelApkDownloader(
            torProxyProvider = torProxyProvider,
            useTorProvider = useTorProvider,
        )
    }

    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    override val state: StateFlow<UpdateState> = _state.asStateFlow()
    private val checkMutex = kotlinx.coroutines.sync.Mutex()
    private val downloadMutex = kotlinx.coroutines.sync.Mutex()

    private data class VerifiedArtifact(
        val release: GitHubReleaseInfo,
        val apkPath: String,
        val expectedSha256: String?,
    )

    @Volatile
    private var lastVerifiedArtifact: VerifiedArtifact? = null

    @Volatile
    private var lastSuccessfulCheckAtMs: Long = 0L

    private val directClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val torClientLock = Any()
    private var cachedTorClientPair: Pair<TorHttpProxyConfig, OkHttpClient>? = null

    private fun resolveHttpClient(): OkHttpClient {
        if (!useTorProvider()) return directClient
        val proxy = torProxyProvider()
            ?: throw IOException("Tor ещё не подключён: проверка обновлений через Tor невозможна")
        return synchronized(torClientLock) {
            val existing = cachedTorClientPair
            if (existing != null && existing.first == proxy) {
                existing.second
            } else {
                val built = OkHttpClient.Builder()
                    .dns(
                        object : Dns {
                            override fun lookup(hostname: String): List<InetAddress> {
                                if (hostname == "127.0.0.1" || hostname.equals("localhost", ignoreCase = true)) {
                                    return Dns.SYSTEM.lookup(hostname)
                                }
                                throw UnknownHostException("Clearnet DNS disabled under Tor updates")
                            }
                        }
                    )
                    .connectTimeout(25, TimeUnit.SECONDS)
                    .readTimeout(60, TimeUnit.SECONDS)
                    .followRedirects(true)
                    .followSslRedirects(true)
                    .let { proxy.applyTo(it) }
                    .build()
                cachedTorClientPair = proxy to built
                built
            }
        }
    }

    override fun isSupported(): Boolean = enabled

    override suspend fun checkForUpdatesIfNeeded(maxAgeMs: Long) {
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

    override suspend fun checkForUpdates(silentIfUpToDate: Boolean) = withContext(Dispatchers.IO) {
        if (!enabled) {
            _state.value = UpdateState.Idle
            return@withContext
        }
        if (silentIfUpToDate) {
            if (!checkMutex.tryLock()) return@withContext
            try {
                checkForUpdatesLocked(silentIfUpToDate = true)
            } finally {
                checkMutex.unlock()
            }
        } else {
            checkMutex.withLock {
                checkForUpdatesLocked(silentIfUpToDate = false)
            }
        }
    }

    private suspend fun checkForUpdatesLocked(silentIfUpToDate: Boolean) {
        val pre = _state.value
        if (pre is UpdateState.Downloading ||
            pre is UpdateState.ReadyToInstall ||
            pre is UpdateState.NeedsInstallPermission
        ) {
            return
        }
        if (silentIfUpToDate && lastSuccessfulCheckAtMs > 0L &&
            System.currentTimeMillis() - lastSuccessfulCheckAtMs < AUTO_CHECK_INTERVAL_MS
        ) {
            return
        }
        _state.value = UpdateState.Checking

        val resolved = resolveLatestReleaseWithFallback()
        if (resolved.isFailure) {
            val message = resolved.exceptionOrNull()?.localizedMessage ?: "Не удалось проверить обновления"
            _state.value = if (silentIfUpToDate) UpdateState.Idle else UpdateState.Error(message)
            return
        }

        val latest = resolved.getOrNull()
        if (latest == null) {
            _state.value = if (silentIfUpToDate) {
                UpdateState.Idle
            } else {
                UpdateState.Error("На GitHub не найден релиз с APK-файлом")
            }
            return
        }

        lastSuccessfulCheckAtMs = System.currentTimeMillis()
        if (GitHubReleaseParser.isNewerVersion(currentVersion, latest.tagName)) {
            _state.value = UpdateState.Available(latest)
        } else {
            if (!downloadMutex.isLocked && lastVerifiedArtifact == null) {
                runCatching { File(context.cacheDir, "updates").deleteRecursively() }
            }
            _state.value = if (silentIfUpToDate) UpdateState.Idle else UpdateState.UpToDate(currentVersion)
        }
    }

    private suspend fun resolveLatestReleaseWithFallback(): Result<GitHubReleaseInfo?> {
        var primaryError: Throwable? = null

        // 1. Primary: GitHub REST API /releases/latest (cache-busted)
        val latestApiResult = executeStringGet(endpoints.latestReleaseApiUrl, acceptJson = true)
        latestApiResult.onSuccess { body ->
            val parsed = GitHubReleaseParser.parseLatestRelease(body)
            if (parsed != null) return Result.success(parsed)
            primaryError = IllegalStateException("Некорректный ответ API релизов")
        }.onFailure { err ->
            primaryError = err
        }

        // 2. Fallback A: GitHub REST API /releases list (finds highest valid APK release even if latest flag missed or pending assets)
        val listApiResult = executeStringGet(endpoints.releasesListApiUrl, acceptJson = true)
        listApiResult.onSuccess { body ->
            val parsed = GitHubReleaseParser.parseHighestValidReleaseFromList(body)
            if (parsed != null) return Result.success(parsed)
        }.onFailure { err ->
            primaryError = err
        }

        // 3. Fallback B: Rate-limit-free GitHub Web redirect + expanded_assets HTML fragment
        val webResult = resolveViaWebFallback()
        if (webResult.isSuccess) {
            return webResult
        }

        val combinedError = webResult.exceptionOrNull() ?: primaryError ?: IllegalStateException("GitHub недоступен")
        return Result.failure(combinedError)
    }

    private suspend fun resolveViaWebFallback(): Result<GitHubReleaseInfo?> {
        return try {
            val redirectReq = Request.Builder()
                .url(endpoints.webLatestReleaseUrl)
                .cacheControl(CacheControl.FORCE_NETWORK)
                .header("User-Agent", NEUTRAL_USER_AGENT)
                .build()

            val tagName = withCancellableCall(resolveHttpClient(), redirectReq) { resp ->
                if (!resp.isSuccessful) error("GitHub web HTTP ${resp.code}")
                val finalPath = resp.request.url.encodedPath
                val tagMarker = "/releases/tag/"
                val idx = finalPath.indexOf(tagMarker)
                if (idx < 0) error("Релиз не найден на странице GitHub")
                finalPath.substring(idx + tagMarker.length).substringBefore('/').substringBefore('?').trim()
            }
            if (tagName.isBlank()) error("Пустой тег релиза")

            val expandedUrl = endpoints.webExpandedAssetsTemplate.replace("{tag}", tagName)
            val expandedHtml = executeStringGet(expandedUrl, acceptJson = false).getOrNull()
            val parsedLatest = expandedHtml?.let {
                GitHubReleaseParser.parseWebExpandedAssets(
                    repo = endpoints.repo,
                    tagName = tagName,
                    expandedAssetsHtml = it,
                )
            }
            if (parsedLatest != null) return Result.success(parsedLatest)

            // Fallback if /releases/latest tag had no valid non-Play APK for this ABI
            val releasesHtml = executeStringGet("https://github.com/${endpoints.repo}/releases", acceptJson = false).getOrThrow()
            val candidateTags = Regex("""/releases/tag/([A-Za-z0-9._+-]+)""")
                .findAll(releasesHtml)
                .map { it.groupValues[1] }
                .distinct()
                .filter { it != tagName && !it.contains('-') }
                .take(5)
                .toList()
            for (candidate in candidateTags) {
                currentCoroutineContext().ensureActive()
                val html = executeStringGet(
                    endpoints.webExpandedAssetsTemplate.replace("{tag}", candidate),
                    acceptJson = false,
                ).getOrNull() ?: continue
                val parsed = GitHubReleaseParser.parseWebExpandedAssets(
                    repo = endpoints.repo,
                    tagName = candidate,
                    expandedAssetsHtml = html,
                )
                if (parsed != null) return Result.success(parsed)
            }
            error("APK не найден в релизе $tagName")
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Throwable) {
            Result.failure(err)
        }
    }

    private suspend fun executeStringGet(url: String, acceptJson: Boolean): Result<String> {
        return try {
            val builder = Request.Builder()
                .url(url)
                .cacheControl(CacheControl.FORCE_NETWORK)
                .header("User-Agent", NEUTRAL_USER_AGENT)
            if (acceptJson) {
                builder.header("Accept", "application/vnd.github+json")
            }
            val body = withCancellableCall(resolveHttpClient(), builder.build()) { resp ->
                if (!resp.isSuccessful) {
                    error("GitHub HTTP ${resp.code}")
                }
                resp.body?.string().orEmpty()
            }
            Result.success(body)
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Throwable) {
            Result.failure(err)
        }
    }

    private suspend inline fun <T> withCancellableCall(
        httpClient: OkHttpClient,
        request: Request,
        crossinline block: suspend (Response) -> T,
    ): T {
        val call = httpClient.newCall(request)
        val job = currentCoroutineContext()[Job]
        val handle = job?.invokeOnCompletion { cause ->
            if (cause != null) runCatching { call.cancel() }
        }
        return try {
            val resp = suspendCancellableCoroutine<Response> { cont ->
                cont.invokeOnCancellation { runCatching { call.cancel() } }
                call.enqueue(
                    object : Callback {
                        override fun onFailure(call: Call, e: IOException) {
                            if (cont.isCancelled) return
                            cont.resumeWith(Result.failure(e))
                        }

                        override fun onResponse(call: Call, response: Response) {
                            if (!cont.isActive) {
                                runCatching { response.close() }
                                return
                            }
                            cont.resumeWith(Result.success(response))
                        }
                    }
                )
            }
            resp.use { r ->
                currentCoroutineContext().ensureActive()
                block(r)
            }
        } finally {
            handle?.dispose()
        }
    }

    override suspend fun downloadAndVerify(release: GitHubReleaseInfo) = withContext(Dispatchers.IO) {
        if (!enabled) return@withContext
        downloadMutex.lock()
        try {
            downloadAndVerifyLocked(release)
        } finally {
            downloadMutex.unlock()
        }
    }

    private suspend fun downloadAndVerifyLocked(release: GitHubReleaseInfo) {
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
            val checksumUrl = release.checksumAssetUrl
            if (requireChecksum && checksumUrl.isNullOrBlank()) {
                _state.value = UpdateState.Error("Релиз не содержит обязательный файл контрольных сумм SHA256SUMS.txt")
                diagnosticLogger?.record(
                    level = DiagnosticLevel.ERROR,
                    component = DiagnosticComponent.NETWORK,
                    eventId = DiagnosticEventId.NETWORK_IO_ERROR,
                    operation = "UPDATE_CHECKSUM_MISSING",
                    result = DiagnosticResult.FAILURE,
                    errorCode = "MISSING_SHA256SUMS",
                )
                return
            }
            val expectedSha = if (checksumUrl != null) {
                val sumRes = executeStringGet(checksumUrl, acceptJson = false)
                currentCoroutineContext().ensureActive()
                if (sumRes.isFailure) {
                    _state.value = UpdateState.Error("Не удалось загрузить контрольную сумму SHA256SUMS.txt")
                    return
                }
                GitHubReleaseParser.extractExpectedSha256(sumRes.getOrThrow(), release.apkAssetName)
                    ?: run {
                        _state.value = UpdateState.Error("Хэш ${release.apkAssetName} отсутствует в SHA256SUMS.txt")
                        return
                    }
            } else {
                null
            }

            activeDownloader.downloadFile(
                url = release.apkDownloadUrl,
                expectedSizeHint = release.apkSizeBytes,
                userAgent = NEUTRAL_USER_AGENT,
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
            currentCoroutineContext().ensureActive()
            Result.failure(err)
        } finally {
            runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
        }

        if (downloaded.isFailure) {
            runCatching { targetApk.delete() }
            val err = downloaded.exceptionOrNull()
            diagnosticLogger?.record(
                level = DiagnosticLevel.WARN,
                component = DiagnosticComponent.NETWORK,
                eventId = DiagnosticEventId.NETWORK_IO_ERROR,
                operation = "DOWNLOAD_UPDATE_APK",
                result = DiagnosticResult.FAILURE,
                errorCode = DiagnosticPrivacyFilter.sanitizeToken(err?.javaClass?.simpleName ?: "DownloadError"),
            )
            _state.value = UpdateState.Error(err?.localizedMessage ?: "Ошибка загрузки обновления")
            return
        }

        val expectedSha = downloaded.getOrNull()
        when (val verify = ApkSignatureVerifier.verifyApkFile(context, targetApk, expectedSha, requireChecksum = requireChecksum)) {
            is ApkVerificationResult.Rejected -> {
                lastVerifiedArtifact = null
                runCatching { targetApk.delete() }
                _state.value = UpdateState.Error(verify.reason)
            }
            is ApkVerificationResult.Verified -> {
                lastVerifiedArtifact = VerifiedArtifact(release, targetApk.absolutePath, expectedSha)
                if (canInstallPackages()) {
                    _state.value = UpdateState.ReadyToInstall(release, targetApk)
                } else {
                    _state.value = UpdateState.NeedsInstallPermission(release, targetApk)
                }
            }
        }
    }

    fun canInstallPackages(): Boolean =
        context.packageManager.canRequestPackageInstalls()

    override fun openInstallPermissionSettings(hostContext: Context): Boolean = runCatching {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            "package:${context.packageName}".toUri(),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        hostContext.startActivity(intent)
        true
    }.getOrDefault(false)

    override fun refreshInstallPermissionIfReady() {
        val current = _state.value
        if (current is UpdateState.NeedsInstallPermission && canInstallPackages()) {
            val expectedSha = lastVerifiedArtifact?.takeIf { it.apkPath == current.apkFile.absolutePath }?.expectedSha256
            when (val verify = ApkSignatureVerifier.verifyApkFile(context, current.apkFile, expectedSha, requireChecksum = requireChecksum)) {
                is ApkVerificationResult.Verified -> {
                    _state.value = UpdateState.ReadyToInstall(current.release, current.apkFile)
                }
                is ApkVerificationResult.Rejected -> {
                    lastVerifiedArtifact = null
                    runCatching { current.apkFile.delete() }
                    _state.value = UpdateState.Error(verify.reason)
                }
            }
        }
    }

    override fun installApk(hostContext: Context, apkFile: File): Boolean {
        val expectedSha = lastVerifiedArtifact?.takeIf { it.apkPath == apkFile.absolutePath }?.expectedSha256
        if (requireChecksum && expectedSha.isNullOrBlank()) {
            runCatching { apkFile.delete() }
            lastVerifiedArtifact = null
            _state.value = UpdateState.Error("Контрольная сумма APK не подтверждена — повторите загрузку")
            return false
        }
        // Re-verify right before launching PackageInstaller to close local cache TOCTOU.
        when (val verify = ApkSignatureVerifier.verifyApkFile(context, apkFile, expectedSha, requireChecksum = requireChecksum)) {
            is ApkVerificationResult.Rejected -> {
                lastVerifiedArtifact = null
                runCatching { apkFile.delete() }
                _state.value = UpdateState.Error(verify.reason)
                return false
            }
            is ApkVerificationResult.Verified -> Unit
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

    override fun dismissPrompt() {
        lastVerifiedArtifact = null
        _state.value = UpdateState.Idle
    }

    companion object {
        private const val AUTO_CHECK_INTERVAL_MS = 6L * 3_600_000L
        private const val NEUTRAL_USER_AGENT = "Mozilla/5.0 (Android; Mobile)"
    }
}
