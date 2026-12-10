package dev.together.p2p.updater

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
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
    ): ApkVerificationResult {
        if (!apkFile.exists() || apkFile.length() < 1024L) {
            return ApkVerificationResult.Rejected("Файл обновления не найден или повреждён")
        }

        if (expectedSha256Hex != null) {
            val actualHash = sha256File(apkFile)
            if (!actualHash.equals(expectedSha256Hex.trim(), ignoreCase = true)) {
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

        val installedVersionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            installedInfo.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            installedInfo.versionCode.toLong()
        }
        val archiveVersionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            archiveInfo.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            archiveInfo.versionCode.toLong()
        }
        if (archiveVersionCode < installedVersionCode) {
            return ApkVerificationResult.Rejected("Загруженная версия устарела (versionCode $archiveVersionCode < $installedVersionCode)")
        }

        val downloadedCerts = extractSignerDigests(archiveInfo)
        if (downloadedCerts.none { it in installedCerts }) {
            return ApkVerificationResult.Rejected("Подпись APK не совпадает с ключом разработчика — установка отклонена")
        }

        return ApkVerificationResult.Verified
    }

    @Suppress("DEPRECATION")
    private fun getInstalledPackageInfo(pm: PackageManager, pkg: String): PackageInfo? =
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES)
            }
        }.getOrNull()

    @Suppress("DEPRECATION")
    private fun getArchivePackageInfo(pm: PackageManager, apkPath: String): PackageInfo? =
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pm.getPackageArchiveInfo(apkPath, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                pm.getPackageArchiveInfo(apkPath, PackageManager.GET_SIGNATURES)
            }
        }.getOrNull()

    @Suppress("DEPRECATION")
    private fun extractSignerDigests(info: PackageInfo): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = info.signingInfo ?: return emptySet()
            if (signingInfo.hasMultipleSigners()) {
                signingInfo.apkContentsSigners
            } else {
                signingInfo.signingCertificateHistory
            }
        } else {
            info.signatures
        } ?: return emptySet()

        return signatures.map { sig ->
            MessageDigest.getInstance("SHA-256")
                .digest(sig.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }.toSet()
    }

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
