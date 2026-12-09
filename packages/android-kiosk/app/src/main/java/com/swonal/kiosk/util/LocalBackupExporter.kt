package com.swonal.kiosk.util

import android.content.Context
import com.swonal.kiosk.engine.LocalWorkoutEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Native on-device exporter for SQLite DB backups, CSV/JSON workout exports,
 * and GeckoView external download responses (`Content-Disposition: attachment`).
 *
 * Strictly Android 6.0 (API 23) compatible — uses [SimpleDateFormat] with [Locale.US]
 * instead of `java.time.*`.
 */
object LocalBackupExporter {

    const val DEFAULT_MAX_EXTERNAL_BYTES: Long = 256L * 1024L * 1024L
    private const val BACKUPS_DIR_NAME = "backups"
    private const val MAX_FILENAME_LENGTH = 128

    /**
     * Returns a persistent writable directory for exported backups:
     * prefers app-scoped external storage (`getExternalFilesDir("backups")`),
     * falling back to internal `filesDir/backups`.
     */
    fun resolveExportDir(context: Context): File {
        val externalDir = runCatching { context.getExternalFilesDir(BACKUPS_DIR_NAME) }.getOrNull()
        if (externalDir != null && ensureWritableDir(externalDir)) {
            return externalDir
        }
        return File(context.filesDir, BACKUPS_DIR_NAME).apply { mkdirs() }
    }

    private fun ensureWritableDir(dir: File): Boolean {
        return try {
            (dir.exists() || dir.mkdirs()) && dir.isDirectory && dir.canWrite()
        } catch (_: SecurityException) {
            false
        }
    }

    /**
     * Strips path separators, `..` traversal sequences, control characters, and
     * filesystem-unsafe characters from [raw], returning [fallback] if nothing safe remains.
     */
    fun sanitizeFilename(raw: String?, fallback: String): String {
        val safeFallback = sanitizeCore(fallback).ifEmpty { "swonal-export.bin" }
        val cleaned = sanitizeCore(raw)
        return cleaned.ifEmpty { safeFallback }
    }

    private fun sanitizeCore(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val sb = StringBuilder(raw.length)
        for (ch in raw.trim()) {
            when {
                ch.code < 0x20 || ch.code == 0x7F -> continue
                ch == '/' || ch == '\\' || ch == ':' || ch == '*' ||
                    ch == '?' || ch == '"' || ch == '<' || ch == '>' || ch == '|' -> sb.append('_')
                else -> sb.append(ch)
            }
        }
        var s = sb.toString()
        while (s.contains("..")) {
            s = s.replace("..", "_")
        }
        s = s.replace(Regex("_+"), "_")
            .trim(' ', '.', '_')
        if (s.isEmpty()) return ""
        if (s.length > MAX_FILENAME_LENGTH) {
            val dotIdx = s.lastIndexOf('.')
            s = if (dotIdx in 1 until s.length - 1 && (s.length - dotIdx) <= 16) {
                val ext = s.substring(dotIdx)
                val base = s.substring(0, (MAX_FILENAME_LENGTH - ext.length).coerceAtLeast(1))
                base + ext
            } else {
                s.substring(0, MAX_FILENAME_LENGTH)
            }
        }
        return s.trim(' ', '.', '_')
    }

    /**
     * Builds a timestamped filename like `swonal-backup-20261207-085500.db`.
     */
    fun timestampedFilename(
        prefix: String,
        ext: String,
        nowMs: Long = System.currentTimeMillis()
    ): String {
        val safePrefix = sanitizeFilename(prefix, "swonal-export").trimEnd('.')
        val safeExt = sanitizeCore(ext.trim().trimStart('.')).trim('.')
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(nowMs))
        return if (safeExt.isEmpty()) {
            "$safePrefix-$stamp"
        } else {
            "$safePrefix-$stamp.$safeExt"
        }
    }

    /**
     * Formats byte counts into a compact human-readable string (e.g. `"412 KB"`, `"2.4 MB"`).
     */
    fun formatFileSize(bytes: Long): String {
        val clamped = bytes.coerceAtLeast(0L)
        return when {
            clamped < 1024L -> "$clamped B"
            clamped < 1024L * 1024L -> "${((clamped + 512L) / 1024L).coerceAtLeast(1L)} KB"
            else -> String.format(Locale.US, "%.1f MB", clamped / (1024.0 * 1024.0))
        }
    }

    /**
     * Extracts a suggested download filename from HTTP `Content-Disposition` headers or request URI.
     */
    fun extractFilenameFromHeaders(headers: Map<String, String>?, uri: String?): String? {
        val disposition = headers?.entries
            ?.firstOrNull { it.key.equals("content-disposition", ignoreCase = true) }
            ?.value

        if (!disposition.isNullOrBlank()) {
            // RFC 5987: filename*=UTF-8''encoded-name.ext
            val extMatch = Regex("""filename\*\s*=\s*(?:[^']*)'[^']*'([^;\r\n]+)""", RegexOption.IGNORE_CASE)
                .find(disposition)
            if (extMatch != null) {
                val decoded = runCatching {
                    URLDecoder.decode(extMatch.groupValues[1].trim().trim('"'), "UTF-8")
                }.getOrNull()
                if (!decoded.isNullOrBlank()) return decoded
            }

            // Standard: filename="swonal-backup.db" or filename=swonal-backup.db
            val quotedMatch = Regex("""filename\s*=\s*"([^"]+)"""", RegexOption.IGNORE_CASE)
                .find(disposition)
            if (quotedMatch != null && quotedMatch.groupValues[1].isNotBlank()) {
                return quotedMatch.groupValues[1].trim()
            }
            val bareMatch = Regex("""filename\s*=\s*([^;\r\n]+)""", RegexOption.IGNORE_CASE)
                .find(disposition)
            if (bareMatch != null && bareMatch.groupValues[1].isNotBlank()) {
                return bareMatch.groupValues[1].trim().trim('"')
            }
        }

        if (!uri.isNullOrBlank()) {
            val withoutQuery = uri.substringBefore('?').substringBefore('#')
            val lastSeg = withoutQuery.substringAfterLast('/')
            if (lastSeg.isNotBlank() && lastSeg.contains('.')) {
                return runCatching { URLDecoder.decode(lastSeg, "UTF-8") }.getOrDefault(lastSeg)
            }
        }
        return null
    }

    /**
     * Exports a consistent SQLite snapshot via `VACUUM INTO` on [Dispatchers.IO]
     * and validates that the resulting file exists and is non-empty.
     */
    suspend fun saveBackupDb(
        context: Context,
        engine: LocalWorkoutEngine
    ): Result<File> = saveBackupDbToDir(resolveExportDir(context), engine)

    internal suspend fun saveBackupDbToDir(
        exportDir: File,
        engine: LocalWorkoutEngine,
        nowMs: Long = System.currentTimeMillis()
    ): Result<File> = withContext(Dispatchers.IO) {
        try {
            if (!exportDir.exists() && !exportDir.mkdirs()) {
                return@withContext Result.failure(IOException("Cannot create backup directory: ${exportDir.absolutePath}"))
            }
            val destFile = resolveUniqueFile(exportDir, timestampedFilename("swonal-backup", "db", nowMs))
            engine.exportSqliteBackup(destFile)
            if (!destFile.exists() || destFile.length() <= 0L) {
                runCatching { destFile.delete() }
                return@withContext Result.failure(IOException("Backup file was empty after export"))
            }
            Result.success(destFile)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    /**
     * Writes UTF-8 text atomically (`.tmp` + rename) on [Dispatchers.IO].
     */
    suspend fun saveTextExport(
        context: Context,
        prefix: String,
        ext: String,
        content: String
    ): Result<File> = saveTextExportToDir(resolveExportDir(context), prefix, ext, content)

    internal suspend fun saveTextExportToDir(
        exportDir: File,
        prefix: String,
        ext: String,
        content: String,
        nowMs: Long = System.currentTimeMillis()
    ): Result<File> = withContext(Dispatchers.IO) {
        var tmpFile: File? = null
        try {
            if (!exportDir.exists() && !exportDir.mkdirs()) {
                return@withContext Result.failure(IOException("Cannot create export directory: ${exportDir.absolutePath}"))
            }
            val destFile = resolveUniqueFile(exportDir, timestampedFilename(prefix, ext, nowMs))
            tmpFile = File.createTempFile(".swonal-export-", ".tmp", exportDir)
            FileOutputStream(tmpFile).use { fos ->
                fos.write(content.toByteArray(Charsets.UTF_8))
                fos.flush()
            }
            moveAtomically(tmpFile, destFile)
            tmpFile = null
            Result.success(destFile)
        } catch (ce: CancellationException) {
            tmpFile?.let { runCatching { it.delete() } }
            throw ce
        } catch (t: Throwable) {
            tmpFile?.let { runCatching { it.delete() } }
            Result.failure(t)
        }
    }

    /**
     * Streams a GeckoView [org.mozilla.geckoview.WebResponse.body] to disk on [Dispatchers.IO]
     * with a bounded byte limit ([maxBytes]) and atomic `.tmp` rename. Always closes [body].
     */
    suspend fun saveExternalStream(
        context: Context,
        suggestedFilename: String?,
        body: InputStream,
        maxBytes: Long = DEFAULT_MAX_EXTERNAL_BYTES
    ): Result<File> = saveExternalStreamToDir(resolveExportDir(context), suggestedFilename, body, maxBytes)

    internal suspend fun saveExternalStreamToDir(
        exportDir: File,
        suggestedFilename: String?,
        body: InputStream,
        maxBytes: Long = DEFAULT_MAX_EXTERNAL_BYTES,
        nowMs: Long = System.currentTimeMillis()
    ): Result<File> = withContext(Dispatchers.IO) {
        var tmpFile: File? = null
        try {
            if (maxBytes <= 0L) {
                runCatching { body.close() }
                return@withContext Result.failure(IllegalArgumentException("maxBytes must be positive"))
            }
            if (!exportDir.exists() && !exportDir.mkdirs()) {
                runCatching { body.close() }
                return@withContext Result.failure(IOException("Cannot create download directory: ${exportDir.absolutePath}"))
            }
            val fallback = timestampedFilename("swonal-download", "bin", nowMs)
            val safeName = sanitizeFilename(suggestedFilename, fallback)
            val destFile = resolveUniqueFile(exportDir, safeName)
            tmpFile = File.createTempFile(".swonal-dl-", ".tmp", exportDir)

            var totalBytes = 0L
            body.use { input ->
                FileOutputStream(tmpFile).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        totalBytes += read
                        if (totalBytes > maxBytes) {
                            throw IOException("Download exceeds maximum size limit (${formatFileSize(maxBytes)})")
                        }
                        output.write(buffer, 0, read)
                    }
                    output.flush()
                }
            }
            moveAtomically(tmpFile, destFile)
            tmpFile = null
            Result.success(destFile)
        } catch (ce: CancellationException) {
            tmpFile?.let { runCatching { it.delete() } }
            runCatching { body.close() }
            throw ce
        } catch (t: Throwable) {
            tmpFile?.let { runCatching { it.delete() } }
            runCatching { body.close() }
            Result.failure(t)
        }
    }

    private fun resolveUniqueFile(dir: File, filename: String): File {
        val candidate = File(dir, filename)
        if (!candidate.exists()) return candidate
        val dotIdx = filename.lastIndexOf('.')
        val base = if (dotIdx > 0) filename.substring(0, dotIdx) else filename
        val ext = if (dotIdx > 0) filename.substring(dotIdx) else ""
        var index = 1
        while (index < 10_000) {
            val next = File(dir, "$base-$index$ext")
            if (!next.exists()) return next
            index++
        }
        return File(dir, "$base-${System.nanoTime()}$ext")
    }

    private fun moveAtomically(src: File, dest: File) {
        if (src.renameTo(dest)) return
        // Fallback if filesystem does not allow atomic rename across mounts
        src.inputStream().use { input ->
            FileOutputStream(dest).use { output ->
                input.copyTo(output)
                output.flush()
            }
        }
        src.delete()
    }
}
