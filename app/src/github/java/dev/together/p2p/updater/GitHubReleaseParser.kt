package dev.together.p2p.updater

import android.net.Uri
import android.os.Build
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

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
    private val versionTokenRegex = Regex("(\\d+(?:\\.\\d+)*)")
    private val hrefRegex = Regex("""href=["']([^"']+/releases/download/[^"']+)["']""")

    private val knownAbiTokens = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")

    fun defaultSupportedAbis(): List<String> =
        runCatching { Build.SUPPORTED_ABIS?.toList() }.getOrNull().orEmpty()

    fun parseLatestRelease(
        rawJson: String,
        preferredAbis: List<String> = defaultSupportedAbis(),
    ): GitHubReleaseInfo? {
        val dto = runCatching {
            json.decodeFromString(RawReleaseDto.serializer(), rawJson)
        }.getOrNull() ?: return null
        return toReleaseInfo(dto, preferredAbis)
    }

    fun parseHighestValidReleaseFromList(
        rawJson: String,
        preferredAbis: List<String> = defaultSupportedAbis(),
    ): GitHubReleaseInfo? {
        val list = runCatching {
            json.decodeFromString(ListSerializer(RawReleaseDto.serializer()), rawJson)
        }.getOrNull() ?: return null
        return list
            .asSequence()
            .filter { !it.draft && !it.prerelease && !isPreReleaseTag(it.tagName) }
            .mapNotNull { toReleaseInfo(it, preferredAbis) }
            .maxWithOrNull { a, b -> compareVersions(a.tagName, b.tagName) }
    }

    fun parseWebExpandedAssets(
        repo: String,
        tagName: String,
        expandedAssetsHtml: String,
        preferredAbis: List<String> = defaultSupportedAbis(),
    ): GitHubReleaseInfo? {
        val cleanTag = tagName.trim()
        if (cleanTag.isBlank() || isPreReleaseTag(cleanTag)) return null
        val urls = hrefRegex.findAll(expandedAssetsHtml)
            .map { match ->
                val rawHref = match.groupValues[1]
                when {
                    rawHref.startsWith("https://") -> rawHref
                    rawHref.startsWith("/") -> "https://github.com$rawHref"
                    else -> "https://github.com/$rawHref"
                }
            }
            .distinct()
            .toList()

        val candidates = urls.map { url ->
            RawAssetDto(
                name = url.substringAfterLast('/'),
                size = 0L,
                downloadUrl = url,
            )
        }
        val preferredApk = selectPreferredApk(candidates, preferredAbis) ?: return null
        val checksumUrl = selectChecksumUrl(candidates, preferredApk.name)
        return GitHubReleaseInfo(
            tagName = cleanTag,
            title = cleanTag,
            notes = "",
            htmlUrl = "https://github.com/$repo/releases/tag/$cleanTag",
            apkAssetName = preferredApk.name,
            apkDownloadUrl = preferredApk.downloadUrl,
            apkSizeBytes = preferredApk.size,
            checksumAssetUrl = checksumUrl,
        )
    }

    fun isNewerVersion(currentVersion: String, latestTag: String): Boolean {
        if (isPreReleaseTag(latestTag)) return false
        return compareVersions(currentVersion, latestTag) < 0
    }

    fun compareVersions(a: String, b: String): Int {
        val partsA = parseVersionNumbers(a)
        val partsB = parseVersionNumbers(b)
        val maxLen = maxOf(partsA.size, partsB.size)
        for (i in 0 until maxLen) {
            val va = partsA.getOrElse(i) { 0 }
            val vb = partsB.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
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

    private fun toReleaseInfo(dto: RawReleaseDto, preferredAbis: List<String>): GitHubReleaseInfo? {
        if (dto.draft || dto.prerelease || dto.tagName.isBlank()) return null
        val preferredApk = selectPreferredApk(dto.assets, preferredAbis) ?: return null
        val checksumUrl = selectChecksumUrl(dto.assets, preferredApk.name)
        return GitHubReleaseInfo(
            tagName = dto.tagName.trim(),
            title = dto.name.ifBlank { dto.tagName }.trim(),
            notes = dto.body.trim(),
            htmlUrl = dto.htmlUrl.trim(),
            apkAssetName = preferredApk.name,
            apkDownloadUrl = preferredApk.downloadUrl,
            apkSizeBytes = preferredApk.size,
            checksumAssetUrl = checksumUrl,
        )
    }

    private fun selectPreferredApk(assets: List<RawAssetDto>, preferredAbis: List<String>): RawAssetDto? {
        val validApks = assets.filter {
            it.name.endsWith(".apk", ignoreCase = true) &&
                isTrustedGitHubAssetUrl(it.downloadUrl) &&
                !it.name.contains("debug", ignoreCase = true) &&
                !it.name.contains("unsigned", ignoreCase = true)
        }
        val nonPlay = validApks.filter { !it.name.contains("play", ignoreCase = true) }
        if (nonPlay.isEmpty()) return null
        val githubPool = nonPlay.filter { it.name.contains("github", ignoreCase = true) }.ifEmpty { nonPlay }

        for (abi in preferredAbis) {
            val abiMatch = githubPool.firstOrNull { matchesAbiToken(it.name, abi) }
            if (abiMatch != null) return abiMatch
        }

        // Universal APK excludes lib/x86/**; never offer it to 32-bit x86-only devices.
        if (preferredAbis.isNotEmpty() && preferredAbis.all { it.equals("x86", ignoreCase = true) }) {
            return null
        }

        return githubPool.firstOrNull { it.name.contains("universal", ignoreCase = true) }
            ?: githubPool.firstOrNull { asset -> knownAbiTokens.none { abi -> matchesAbiToken(asset.name, abi) } }
            ?: if (preferredAbis.isEmpty()) githubPool.firstOrNull() else null
    }

    private fun matchesAbiToken(assetName: String, abi: String): Boolean {
        if (abi.isBlank()) return false
        val pattern = Regex("(^|[-_. ])${Regex.escape(abi)}(?!_?64)($|[-_. ])", RegexOption.IGNORE_CASE)
        return pattern.containsMatchIn(assetName)
    }

    private fun selectChecksumUrl(assets: List<RawAssetDto>, targetApkName: String): String? {
        val httpsAssets = assets.filter { isTrustedGitHubAssetUrl(it.downloadUrl) }
        return httpsAssets.firstOrNull { it.name.equals("SHA256SUMS.txt", ignoreCase = true) }?.downloadUrl
            ?: httpsAssets.firstOrNull { it.name.equals("$targetApkName.sha256", ignoreCase = true) }?.downloadUrl
            ?: httpsAssets.firstOrNull { it.name.endsWith(".sha256", ignoreCase = true) }?.downloadUrl
    }

    private fun isTrustedGitHubAssetUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (!trimmed.startsWith("https://", ignoreCase = true)) return false
        val host = runCatching { Uri.parse(trimmed).host?.lowercase() }.getOrNull().orEmpty()
        return host == "github.com" ||
            host == "api.github.com" ||
            host == "githubusercontent.com" ||
            host.endsWith(".githubusercontent.com")
    }

    private fun isPreReleaseTag(tag: String): Boolean {
        val clean = tag.trim().removePrefix("v").removePrefix("V")
        return clean.contains('-')
    }

    private fun parseVersionNumbers(version: String): List<Int> {
        val clean = version.trim().substringBefore('-')
        val match = versionTokenRegex.find(clean) ?: return emptyList()
        return match.groupValues[1]
            .split('.')
            .map { seg -> seg.toIntOrNull() ?: 0 }
    }
}
