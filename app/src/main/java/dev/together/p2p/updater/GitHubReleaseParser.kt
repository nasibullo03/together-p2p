package dev.together.p2p.updater

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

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

@Serializable
private data class RawReleaseDto(
    @SerialName("tag_name") val tagName: String = "",
    val name: String = "",
    val body: String = "",
    @SerialName("html_url") val htmlUrl: String = "",
    val draft: Boolean = false,
    val prerelease: Boolean = false,
    val assets: List<RawAssetDto> = emptyList(),
)

@Serializable
private data class RawAssetDto(
    val name: String = "",
    val size: Long = 0L,
    @SerialName("browser_download_url") val downloadUrl: String = "",
)

object GitHubReleaseParser {

    private val json = Json { ignoreUnknownKeys = true }

    fun parseLatestRelease(rawJson: String): GitHubReleaseInfo? {
        val dto = runCatching { json.decodeFromString<RawReleaseDto>(rawJson) }.getOrNull() ?: return null
        if (dto.draft || dto.prerelease || dto.tagName.isBlank()) return null

        val apkCandidates = dto.assets.filter {
            it.name.endsWith(".apk", ignoreCase = true) && it.downloadUrl.startsWith("https://")
        }
        val preferredApk = apkCandidates.firstOrNull { it.name.contains("github", ignoreCase = true) }
            ?: apkCandidates.firstOrNull { !it.name.contains("play", ignoreCase = true) }
            ?: apkCandidates.firstOrNull()
            ?: return null

        val checksumAsset = dto.assets.firstOrNull {
            (it.name.equals("SHA256SUMS.txt", ignoreCase = true) || it.name.endsWith(".sha256", ignoreCase = true)) &&
                it.downloadUrl.startsWith("https://")
        }

        return GitHubReleaseInfo(
            tagName = dto.tagName.trim(),
            title = dto.name.ifBlank { dto.tagName }.trim(),
            notes = dto.body.trim(),
            htmlUrl = dto.htmlUrl.trim(),
            apkAssetName = preferredApk.name,
            apkDownloadUrl = preferredApk.downloadUrl,
            apkSizeBytes = preferredApk.size,
            checksumAssetUrl = checksumAsset?.downloadUrl,
        )
    }

    fun isNewerVersion(currentVersion: String, latestTag: String): Boolean {
        val cleanLatest = latestTag.trim().removePrefix("v").removePrefix("V")
        if (cleanLatest.contains('-')) {
            // Skip pre-release suffixes (e.g., 1.0.0-beta) for automatic updates
            return false
        }
        val curParts = parseVersionNumbers(currentVersion)
        val newParts = parseVersionNumbers(cleanLatest)
        val maxLen = maxOf(curParts.size, newParts.size)
        for (i in 0 until maxLen) {
            val c = curParts.getOrElse(i) { 0 }
            val n = newParts.getOrElse(i) { 0 }
            if (n > c) return true
            if (n < c) return false
        }
        return false
    }

    fun extractExpectedSha256(checksumContent: String, targetFileName: String): String? {
        checksumContent.lineSequence().forEach { line ->
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size >= 2) {
                val hash = parts[0].lowercase()
                val file = parts[1].removePrefix("*").substringAfterLast('/')
                if (file.equals(targetFileName, ignoreCase = true) && hash.matches(Regex("[0-9a-f]{64}"))) {
                    return hash
                }
            }
        }
        return null
    }

    private fun parseVersionNumbers(version: String): List<Int> =
        version.trim()
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore('-')
            .split('.')
            .map { seg -> seg.filter { it.isDigit() }.toIntOrNull() ?: 0 }
}
