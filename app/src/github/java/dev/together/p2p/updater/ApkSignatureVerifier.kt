package dev.together.p2p.updater

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

sealed interface ApkVerificationResult {
    data object Verified : ApkVerificationResult
    data class Rejected(val reason: String) : ApkVerificationResult
}

object ApkSignatureVerifier {

    fun verifyApkFile(
        context: Context,
        apkFile: File,
        expectedSha256Hex: String?,
        requireChecksum: Boolean = true,
    ): ApkVerificationResult {
        if (!apkFile.exists() || apkFile.length() < 1024L) {
            return ApkVerificationResult.Rejected("Файл обновления не найден или повреждён")
        }

        val normalizedSha = expectedSha256Hex?.trim()?.takeIf { it.isNotEmpty() }
        if (requireChecksum && normalizedSha == null) {
            return ApkVerificationResult.Rejected("Контрольная сумма SHA-256 обязательна для установки обновления")
        }
        if (normalizedSha != null) {
            if (!SHA256_HEX_REGEX.matches(normalizedSha)) {
                return ApkVerificationResult.Rejected("Некорректный формат SHA-256")
            }
            val actualHash = sha256File(apkFile)
            if (!actualHash.equals(normalizedSha, ignoreCase = true)) {
                return ApkVerificationResult.Rejected("Несовпадение контрольной суммы SHA-256")
            }
        }

        val pm = context.packageManager
        val installedInfo = getInstalledPackageInfo(pm, context.packageName)
            ?: return ApkVerificationResult.Rejected("Не удалось проверить подпись установленного приложения")

        val installedCerts = extractSignerDigests(installedInfo)
        if (installedCerts.isEmpty()) {
            return ApkVerificationResult.Rejected("Подпись установленного приложения не найдена")
        }

        val archiveInfo = getArchivePackageInfo(pm, apkFile.absolutePath)
            ?: return ApkVerificationResult.Rejected("Повреждённый APK-пакет")

        if (archiveInfo.packageName != context.packageName) {
            return ApkVerificationResult.Rejected("Недопустимый packageName: ${archiveInfo.packageName}")
        }

        val installedVersionCode = installedInfo.longVersionCode
        val archiveVersionCode = archiveInfo.longVersionCode
        if (archiveVersionCode <= installedVersionCode) {
            return ApkVerificationResult.Rejected("Загруженная версия не новее установленной (versionCode $archiveVersionCode <= $installedVersionCode)")
        }

        val downloadedCerts = extractSignerDigests(archiveInfo)
        if (downloadedCerts.isEmpty() || downloadedCerts != installedCerts) {
            return ApkVerificationResult.Rejected("Подпись APK не совпадает с ключом разработчика — установка отклонена")
        }

        return ApkVerificationResult.Verified
    }

    private fun getInstalledPackageInfo(pm: PackageManager, pkg: String): PackageInfo? =
        runCatching {
            pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
        }.getOrNull()

    private fun getArchivePackageInfo(pm: PackageManager, apkPath: String): PackageInfo? =
        runCatching {
            pm.getPackageArchiveInfo(apkPath, PackageManager.GET_SIGNING_CERTIFICATES)
        }.getOrNull()

    private fun extractSignerDigests(info: PackageInfo): Set<String> {
        val signingInfo = info.signingInfo ?: return emptySet()
        // Only accept current active signers; never trust historical/revoked certificates from rotation history.
        val signatures = signingInfo.apkContentsSigners ?: return emptySet()

        return signatures.map { sig ->
            MessageDigest.getInstance("SHA-256")
                .digest(sig.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    private val SHA256_HEX_REGEX = Regex("^[0-9a-fA-F]{64}$")

    private fun sha256File(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(16_384)
        FileInputStream(file).use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
