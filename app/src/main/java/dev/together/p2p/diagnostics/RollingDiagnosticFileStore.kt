package dev.together.p2p.diagnostics

import android.content.Context
import dev.together.p2p.tor.TorFilePermissions
import java.io.File
import java.time.Instant

data class DiagnosticFileEntry(
    val fileName: String,
    val file: File,
    val sizeBytes: Long,
)

class RollingDiagnosticFileStore(
    private val context: Context,
    private val maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES,
    private val retentionMs: Long = DEFAULT_RETENTION_MS,
) {
    private val fileLock = Any()

    fun diagnosticsDir(): File = File(context.filesDir, DIR_NAME).apply {
        if (!exists()) mkdirs()
        TorFilePermissions.restrictOwnerOnly(this, isDir = true)
    }

    fun appendLine(fileName: String, sanitizedLine: String, nowUtcMs: Long = System.currentTimeMillis()) {
        require(fileName in ALLOWED_FILES) { "Unexpected diagnostic file: $fileName" }
        val cleanLine = sanitizedLine.replace('\r', ' ').replace('\n', ' ').trimEnd()
        if (cleanLine.isBlank()) return
        synchronized(fileLock) {
            val dir = diagnosticsDir()
            pruneOldFilesLocked(dir, nowUtcMs)
            val target = File(dir, fileName)
            if (target.exists() && target.length() >= maxFileBytes) {
                val backup = File(dir, "$fileName.1")
                if (backup.exists()) backup.delete()
                if (!target.renameTo(backup)) {
                    runCatching { target.copyTo(backup, overwrite = true) }
                    runCatching { target.writeText("", Charsets.UTF_8) }
                }
                if (backup.exists()) {
                    TorFilePermissions.restrictOwnerOnly(backup, isDir = false)
                }
            }
            target.appendText(cleanLine + "\n", Charsets.UTF_8)
            TorFilePermissions.restrictOwnerOnly(target, isDir = false)
        }
    }

    fun writeOverwrite(fileName: String, sanitizedContent: String) {
        require(fileName in ALLOWED_FILES) { "Unexpected diagnostic file: $fileName" }
        synchronized(fileLock) {
            val dir = diagnosticsDir()
            val target = File(dir, fileName)
            target.writeText(sanitizedContent, Charsets.UTF_8)
            TorFilePermissions.restrictOwnerOnly(target, isDir = false)
        }
    }

    fun listExportEntries(nowUtcMs: Long = System.currentTimeMillis()): List<DiagnosticFileEntry> {
        return synchronized(fileLock) {
            val dir = diagnosticsDir()
            pruneOldFilesLocked(dir, nowUtcMs)
            DiagnosticLogFiles.ALL_EXPORT_NAMES.mapNotNull { name ->
                val active = File(dir, name)
                val backup = File(dir, "$name.1")
                val totalLen = (if (active.exists() && active.isFile) active.length() else 0L) +
                    (if (backup.exists() && backup.isFile) backup.length() else 0L)
                if (totalLen > 0L) {
                    val primaryFile = if (active.exists() && active.isFile) active else backup
                    DiagnosticFileEntry(fileName = name, file = primaryFile, sizeBytes = totalLen)
                } else {
                    null
                }
            }
        }
    }

    fun readFileSafely(fileName: String, nowUtcMs: Long = System.currentTimeMillis()): String {
        require(fileName in ALLOWED_FILES) { "Unexpected diagnostic file: $fileName" }
        return synchronized(fileLock) {
            val dir = diagnosticsDir()
            pruneOldFilesLocked(dir, nowUtcMs)
            val backup = File(dir, "$fileName.1")
            val active = File(dir, fileName)
            buildString {
                if (backup.exists() && backup.isFile) {
                    val text = runCatching { backup.readText(Charsets.UTF_8) }.getOrDefault("")
                    if (text.isNotEmpty()) append(text)
                    if (text.isNotEmpty() && !text.endsWith('\n')) append('\n')
                }
                if (active.exists() && active.isFile) {
                    val text = runCatching { active.readText(Charsets.UTF_8) }.getOrDefault("")
                    append(text)
                }
            }
        }
    }

    fun totalSizeBytes(): Long = synchronized(fileLock) {
        val dir = diagnosticsDir()
        dir.listFiles()?.sumOf { if (it.isFile) it.length() else 0L } ?: 0L
    }

    fun clearAll() {
        synchronized(fileLock) {
            val dir = File(context.filesDir, DIR_NAME)
            if (dir.exists()) {
                dir.listFiles()?.forEach { runCatching { it.deleteRecursively() } }
            }
            val exportDir = File(context.cacheDir, "diag_export")
            if (exportDir.exists()) {
                exportDir.listFiles()?.forEach { runCatching { it.deleteRecursively() } }
            }
        }
    }

    private fun pruneOldFilesLocked(dir: File, nowUtcMs: Long) {
        val cutoff = nowUtcMs - retentionMs
        dir.listFiles()?.forEach { f ->
            if (!f.isFile) return@forEach
            if (f.lastModified() > 0L && f.lastModified() < cutoff) {
                runCatching { f.delete() }
                return@forEach
            }
            if (f.name == DiagnosticLogFiles.SYSTEM_STATE) return@forEach
            val firstLine = runCatching { f.bufferedReader(Charsets.UTF_8).use { it.readLine() } }.getOrNull()
                ?: return@forEach
            val firstTs = parseTimestampUtcMs(firstLine)
            if (firstTs != null && firstTs < cutoff) {
                val retained = runCatching {
                    f.readLines(Charsets.UTF_8).filter { line ->
                        val ts = parseTimestampUtcMs(line)
                        ts == null || ts >= cutoff
                    }
                }.getOrNull() ?: return@forEach
                if (retained.isEmpty()) {
                    runCatching { f.delete() }
                } else {
                    runCatching {
                        f.writeText(retained.joinToString("\n") + "\n", Charsets.UTF_8)
                        TorFilePermissions.restrictOwnerOnly(f, isDir = false)
                    }
                }
            }
        }
    }

    private fun parseTimestampUtcMs(line: String): Long? {
        val token = line.substringBefore(" | ", "").trim()
        if (token.isEmpty()) return null
        return runCatching { Instant.parse(token).toEpochMilli() }.getOrNull()
    }

    companion object {
        const val DIR_NAME = "diagnostics"
        const val DEFAULT_MAX_FILE_BYTES = 2L * 1024L * 1024L
        const val DEFAULT_RETENTION_MS = 7L * 24L * 3_600_000L
        private val ALLOWED_FILES = DiagnosticLogFiles.ALL_EXPORT_NAMES.toSet()
    }
}
