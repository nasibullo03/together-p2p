package dev.together.p2p.diagnostics

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import dev.together.p2p.tor.TorFilePermissions
import kotlinx.coroutines.CancellationException
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class DiagnosticExportPreview(
    val files: List<DiagnosticFileEntry>,
    val totalBytes: Long,
    val privacyCheckPassed: Boolean,
    val redactionAppliedCount: Int,
)

sealed interface DiagnosticExportResult {
    data class Ready(
        val zipFile: File,
        val shareUri: Uri,
        val includedFiles: List<String>,
        val redactionAppliedCount: Int,
    ) : DiagnosticExportResult

    data class Failed(val reason: String) : DiagnosticExportResult
}

class DiagnosticReportExporter(
    private val context: Context,
    private val logger: DiagnosticLogger,
    private val fileUriResolver: (File) -> Uri = { file ->
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    },
) {
    suspend fun preparePreview(): DiagnosticExportPreview {
        logger.flush()
        val sysText = logger.buildSanitizedSystemSnapshotText(persistIfEnabled = false)
        val existing = logger.store.listExportEntries().toMutableList()
        var redactions = 0
        var privacyPassed = DiagnosticPrivacyFilter.detectPotentialLeaks(sysText).isEmpty()
        for (entry in existing) {
            val raw = runCatching { logger.store.readFileSafely(entry.fileName) }.getOrDefault("")
            if (raw.isNotEmpty() && DiagnosticPrivacyFilter.detectPotentialLeaks(raw).isNotEmpty()) {
                redactions++
                val sanitized = sanitizePayloadForExport(raw)
                if (DiagnosticPrivacyFilter.detectPotentialLeaks(sanitized).isNotEmpty()) {
                    privacyPassed = false
                }
            }
        }
        val sysExists = existing.any { it.fileName == DiagnosticLogFiles.SYSTEM_STATE }
        if (!sysExists && sysText.isNotEmpty()) {
            val tmpSys = File(exportDir(), DiagnosticLogFiles.SYSTEM_STATE)
            existing += DiagnosticFileEntry(
                fileName = DiagnosticLogFiles.SYSTEM_STATE,
                file = tmpSys,
                sizeBytes = sysText.toByteArray(Charsets.UTF_8).size.toLong(),
            )
        }
        val total = existing.sumOf { it.sizeBytes }
        return DiagnosticExportPreview(
            files = existing,
            totalBytes = total,
            privacyCheckPassed = privacyPassed,
            redactionAppliedCount = redactions,
        )
    }

    suspend fun buildVerifiedZipReport(): DiagnosticExportResult {
        logger.flush()
        return runCatching {
            val dir = exportDir()
            TorFilePermissions.restrictOwnerOnly(dir, isDir = true)
            val staleCutoffMs = System.currentTimeMillis() - EXPORT_CACHE_TTL_MS
            dir.listFiles()?.forEach { f ->
                if (f.name == DiagnosticLogFiles.SYSTEM_STATE ||
                    (f.name.endsWith(".zip") && f.lastModified() > 0L && f.lastModified() < staleCutoffMs)
                ) {
                    runCatching { f.delete() }
                }
            }
            val sysText = logger.buildSanitizedSystemSnapshotText(persistIfEnabled = true)
            val filePayloads = linkedMapOf<String, String>()
            var redactionCount = 0

            for (name in DiagnosticLogFiles.ALL_EXPORT_NAMES) {
                val stored = logger.store.readFileSafely(name)
                val raw = if (name == DiagnosticLogFiles.SYSTEM_STATE && stored.isBlank()) {
                    sysText
                } else {
                    stored
                }
                if (raw.isEmpty()) continue
                val leaks = DiagnosticPrivacyFilter.detectPotentialLeaks(raw)
                val safeBody = if (leaks.isNotEmpty()) {
                    redactionCount++
                    sanitizePayloadForExport(raw)
                } else {
                    raw
                }
                if (DiagnosticPrivacyFilter.detectPotentialLeaks(safeBody).isNotEmpty()) {
                    return DiagnosticExportResult.Failed("Экспорт заблокирован проверкой приватности в $name")
                }
                filePayloads[name] = safeBody
            }

            if (filePayloads.isEmpty()) {
                if (DiagnosticPrivacyFilter.detectPotentialLeaks(sysText).isNotEmpty()) {
                    return DiagnosticExportResult.Failed("Экспорт заблокирован проверкой приватности в ${DiagnosticLogFiles.SYSTEM_STATE}")
                }
                filePayloads[DiagnosticLogFiles.SYSTEM_STATE] = sysText
            }

            val zipFile = File(dir, "together-diagnostics-${System.currentTimeMillis()}.zip")
            ZipOutputStream(BufferedOutputStream(FileOutputStream(zipFile))).use { zos ->
                for ((name, text) in filePayloads) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(text.toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
            }
            TorFilePermissions.restrictOwnerOnly(zipFile, isDir = false)
            val uri = fileUriResolver(zipFile)
            DiagnosticExportResult.Ready(
                zipFile = zipFile,
                shareUri = uri,
                includedFiles = filePayloads.keys.toList(),
                redactionAppliedCount = redactionCount,
            )
        }.getOrElse { err ->
            if (err is CancellationException) throw err
            DiagnosticExportResult.Failed(err.localizedMessage ?: "Ошибка подготовки диагностического архива")
        }
    }

    private fun sanitizePayloadForExport(raw: String): String {
        val pemSanitized = DiagnosticPrivacyFilter.sanitizeText(raw)
        if (DiagnosticPrivacyFilter.detectPotentialLeaks(pemSanitized).isEmpty()) {
            return pemSanitized
        }
        return pemSanitized.lines().joinToString("\n") { line ->
            if (DiagnosticPrivacyFilter.detectPotentialLeaks(line).isNotEmpty()) {
                DiagnosticPrivacyFilter.sanitizeText(line)
            } else {
                line
            }
        }
    }

    fun launchShareIntent(hostContext: Context, ready: DiagnosticExportResult.Ready): Boolean = runCatching {
        val share = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, ready.shareUri)
            putExtra(Intent.EXTRA_SUBJECT, "Together P2P Diagnostic Report")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(share, "Экспорт диагностического отчёта").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        hostContext.startActivity(chooser)
        true
    }.getOrDefault(false)

    private fun exportDir(): File = File(context.cacheDir, "diag_export").apply {
        if (!exists()) mkdirs()
        TorFilePermissions.restrictOwnerOnly(this, isDir = true)
    }

    private companion object {
        const val EXPORT_CACHE_TTL_MS = 300_000L
    }
}
