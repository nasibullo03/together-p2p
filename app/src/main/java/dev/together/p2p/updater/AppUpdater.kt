package dev.together.p2p.updater

import android.content.Context
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.util.Locale

data class GitHubReleaseInfo(
    val tagName: String,
    val title: String,
    val notes: String,
    val htmlUrl: String,
    val apkAssetName: String,
    val apkDownloadUrl: String,
    val apkSizeBytes: Long,
    val checksumAssetUrl: String?,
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

interface AppUpdater {
    val state: StateFlow<UpdateState>
    fun isSupported(): Boolean
    suspend fun checkForUpdatesIfNeeded(maxAgeMs: Long = AUTO_CHECK_INTERVAL_MS)
    suspend fun checkForUpdates(silentIfUpToDate: Boolean = false)
    suspend fun downloadAndVerify(release: GitHubReleaseInfo)
    fun refreshInstallPermissionIfReady()
    fun installApk(hostContext: Context, apkFile: File): Boolean
    fun openInstallPermissionSettings(hostContext: Context): Boolean
    fun dismissPrompt()

    companion object {
        const val AUTO_CHECK_INTERVAL_MS = 6L * 3_600_000L
    }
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
