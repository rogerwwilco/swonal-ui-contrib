package com.swonal.wear.companion.update

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import com.google.android.gms.wearable.Wearable
import com.swonal.wear.companion.BuildConfig
import com.swonal.wear.shared.ApkDeltaPatcher
import com.swonal.wear.shared.WearDataPaths
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext

data class MobileUpdateInfo(
    val versionName: String,
    val tagName: String,
    val title: String,
    val changelogBullets: List<String>,
    val apkDownloadUrl: String,
    val apkSizeBytes: Long,
    val publishedAt: String,
    val deltaDownloadUrl: String? = null,
    val deltaSizeBytes: Long = 0L,
    val deltaFromVersion: String? = null,
    val deltaAssetName: String? = null,
    val checksumManifestUrl: String? = null,
    val wearApkDownloadUrl: String? = null,
    val wearApkAssetName: String? = null,
    val wearApkSizeBytes: Long = 0L
) {
    /** True when a smaller BSDIFF40 delta patch matching the currently installed version is available. */
    val hasDeltaForCurrentVersion: Boolean
        get() = !deltaDownloadUrl.isNullOrBlank() &&
            deltaSizeBytes > 0L &&
            (apkSizeBytes <= 0L || deltaSizeBytes < apkSizeBytes)

    /** Percentage of download bytes saved by using the delta patch vs the full APK. */
    val deltaSavingsPercent: Int
        get() = if (hasDeltaForCurrentVersion && apkSizeBytes > 0L) {
            (((apkSizeBytes - deltaSizeBytes) * 100L) / apkSizeBytes).toInt().coerceIn(1, 99)
        } else {
            0
        }
}

data class MobileUpdateChecksums(
    val fullSha256: String? = null,
    val fullSizeBytes: Long = 0L,
    val patchFromVersion: String? = null,
    val patchFromSha256: String? = null,
    val patchAssetName: String? = null,
    val patchSha256: String? = null,
    val patchSizeBytes: Long = 0L,
    val wearAssetName: String? = null,
    val wearSha256: String? = null,
    val wearSizeBytes: Long = 0L
)

data class WearApkReleaseAsset(
    val versionName: String,
    val tagName: String,
    val assetName: String,
    val downloadUrl: String,
    val sizeBytes: Long,
    val checksumManifestUrl: String? = null,
    val matchedExactVersion: Boolean = true
)

sealed class MobileUpdateCheckResult {
    data class UpdateAvailable(val info: MobileUpdateInfo) : MobileUpdateCheckResult()
    data class UpToDate(val currentVersion: String) : MobileUpdateCheckResult()
    data class Error(val message: String) : MobileUpdateCheckResult()
}

sealed class MobileUpdateInstallResult {
    data class InstallerLaunched(val file: File, val usedDelta: Boolean) : MobileUpdateInstallResult()
    data class PermissionRequired(val message: String) : MobileUpdateInstallResult()
    data class Failed(val message: String) : MobileUpdateInstallResult()
}

sealed class WearApkDownloadResult {
    data class Ready(
        val file: File,
        val versionName: String,
        val matchedExactVersion: Boolean,
        val savedToDownloads: Boolean
    ) : WearApkDownloadResult()
    data class Failed(val message: String) : WearApkDownloadResult()
}

/**
 * Checks GitHub Releases for newer Swonal Mobile Companion APKs (`swonal-wear-mobile-*.apk`),
 * supports incremental BSDIFF40 delta patching (`swonal-wear-mobile-delta-from-v*.bsdiff`) with
 * SHA-256 verification and automatic full-APK fallback, and downloads the matching-version Wear OS
 * APK (`swonal-wear-*.apk`) so users can push or sideload it straight to their Pixel Watch.
 */
object MobileAppUpdateManager {
    private const val TAG = "MobileAppUpdateManager"
    private const val DEFAULT_LATEST_RELEASE_URL =
        "https://api.github.com/repos/brombomb/swonal-ui/releases/latest"
    private const val RELEASE_BY_TAG_URL_PREFIX =
        "https://api.github.com/repos/brombomb/swonal-ui/releases/tags/"
    private const val CHECKSUM_MANIFEST_ASSET = "swonal-wear-mobile-checksums.json"
    private const val MAX_CHECKSUM_MANIFEST_BYTES = 64 * 1024L
    private const val MAX_REDIRECTS = 5

    private val json = Json { ignoreUnknownKeys = true }

    val isUpdateInProgress = AtomicBoolean(false)

    @Volatile
    private var cachedClient: OkHttpClient? = null

    private fun getHttpClient(): OkHttpClient {
        cachedClient?.let { return it }
        return OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
            .also { cachedClient = it }
    }

    @Throws(IOException::class)
    internal fun executeWithValidatedRedirects(
        initialUrl: String,
        userAgent: String,
        acceptHeader: String? = null,
        client: OkHttpClient = getHttpClient(),
        job: Job? = null,
        isUrlAllowed: (String) -> Boolean
    ): Response {
        var currentUrl = initialUrl.trim()
        if (!isUrlAllowed(currentUrl)) {
            throw IOException("Blocked untrusted URL")
        }

        for (hop in 0..MAX_REDIRECTS) {
            job?.ensureActive()
            val reqBuilder = Request.Builder()
                .url(currentUrl)
                .header("User-Agent", userAgent)
                .get()
            if (!acceptHeader.isNullOrBlank()) {
                reqBuilder.header("Accept", acceptHeader)
            }
            val call = client.newCall(reqBuilder.build())
            val cancelHandle = job?.invokeOnCompletion { cause ->
                if (cause != null) call.cancel()
            }
            val resp = try {
                call.execute()
            } catch (e: IOException) {
                job?.ensureActive()
                throw e
            } finally {
                cancelHandle?.dispose()
            }
            val code = resp.code
            val isRedirect = code == 301 || code == 302 || code == 303 || code == 307 || code == 308
            if (!isRedirect) {
                return resp
            }

            val location = resp.header("Location")?.trim()
            val resolved = if (!location.isNullOrBlank()) {
                resp.request.url.resolve(location)?.toString()
            } else {
                null
            }
            resp.close()

            if (resolved.isNullOrBlank()) {
                throw IOException("Redirect response (HTTP $code) missing valid Location header")
            }
            if (!isUrlAllowed(resolved)) {
                throw IOException("Blocked redirect to untrusted host")
            }
            if (hop == MAX_REDIRECTS) {
                throw IOException("Too many redirects (>$MAX_REDIRECTS)")
            }
            currentUrl = resolved
        }

        throw IOException("Too many redirects (>$MAX_REDIRECTS)")
    }

    suspend fun checkForUpdate(
        currentVersion: String = BuildConfig.VERSION_NAME,
        releaseApiUrl: String = DEFAULT_LATEST_RELEASE_URL
    ): MobileUpdateCheckResult = withContext(Dispatchers.IO) {
        try {
            executeWithValidatedRedirects(
                initialUrl = releaseApiUrl,
                userAgent = "SwonalMobile/$currentVersion",
                acceptHeader = "application/vnd.github+json",
                job = coroutineContext[Job],
                isUrlAllowed = ::isAllowedReleaseApiUrl
            ).use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext MobileUpdateCheckResult.Error("Update server returned HTTP ${resp.code}")
                }
                val raw = resp.body?.string().orEmpty()
                parseReleaseUpdate(raw, currentVersion)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Update check failed: ${e.message}")
            MobileUpdateCheckResult.Error(e.message ?: "Unable to check for updates")
        }
    }

    /**
     * Fetch the Wear OS APK release asset matching [targetVersion] (e.g. `v1.12.0`).
     * If the exact tag does not exist on GitHub (for example, local dev builds), falls back
     * to the latest published release with [WearApkReleaseAsset.matchedExactVersion] = `false`.
     */
    suspend fun fetchMatchingWearRelease(
        targetVersion: String = BuildConfig.VERSION_NAME
    ): Result<WearApkReleaseAsset> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanVer = normalizeVersion(targetVersion)
            val exactTagUrl = "${RELEASE_BY_TAG_URL_PREFIX}v$cleanVer"
            val exact = fetchWearAssetFromUrl(exactTagUrl, cleanVer, matchedExactVersion = true)
            if (exact != null) return@runCatching exact

            val latest = fetchWearAssetFromUrl(DEFAULT_LATEST_RELEASE_URL, cleanVer, matchedExactVersion = false)
            latest ?: throw IOException("No Wear OS APK asset found in GitHub Releases")
        }
    }

    private suspend fun fetchWearAssetFromUrl(
        releaseUrl: String,
        currentVersion: String,
        matchedExactVersion: Boolean
    ): WearApkReleaseAsset? {
        return executeWithValidatedRedirects(
            initialUrl = releaseUrl,
            userAgent = "SwonalMobile/$currentVersion",
            acceptHeader = "application/vnd.github+json",
            job = coroutineContext[Job],
            isUrlAllowed = ::isAllowedReleaseApiUrl
        ).use { resp ->
            if (!resp.isSuccessful) return@use null
            val raw = resp.body?.string().orEmpty()
            parseWearReleaseAsset(raw, matchedExactVersion)
        }
    }

    private fun JsonElement?.stringOrNull(): String? =
        (this as? JsonPrimitive)?.contentOrNull

    private fun JsonElement?.longOrNullSafe(): Long? =
        (this as? JsonPrimitive)?.longOrNull

    internal fun parseReleaseUpdate(rawJson: String, currentVersion: String): MobileUpdateCheckResult {
        val obj = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull()
            ?: return MobileUpdateCheckResult.Error("Invalid release response payload")
        val tag = obj["tag_name"].stringOrNull()?.trim().orEmpty()
        if (tag.isBlank()) {
            return MobileUpdateCheckResult.Error("Release response missing tag_name")
        }
        val cleanVersion = normalizeVersion(tag)
        if (!isNewerVersion(cleanVersion, currentVersion)) {
            return MobileUpdateCheckResult.UpToDate(currentVersion)
        }

        val assets = (obj["assets"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val mobileApkAsset = assets.firstOrNull { asset ->
            val name = asset["name"].stringOrNull()?.lowercase(Locale.US).orEmpty()
            name.startsWith("swonal-wear-mobile-") && name.endsWith(".apk")
        } ?: return MobileUpdateCheckResult.Error("Release $tag has no Mobile Companion APK asset yet")

        val downloadUrl = mobileApkAsset["browser_download_url"].stringOrNull().orEmpty()
        if (!isAllowedDownloadUrl(downloadUrl)) {
            return MobileUpdateCheckResult.Error("Blocked untrusted APK download host")
        }

        val sizeBytes = mobileApkAsset["size"].longOrNullSafe() ?: 0L
        val title = obj["name"].stringOrNull()?.takeIf { it.isNotBlank() } ?: "Swonal $tag"
        val body = obj["body"].stringOrNull().orEmpty()
        val publishedAt = obj["published_at"].stringOrNull().orEmpty()

        val normalizedCurrent = normalizeVersion(currentVersion)
        val expectedDeltaNames = setOf(
            "swonal-wear-mobile-delta-from-v$normalizedCurrent.bsdiff".lowercase(Locale.US),
            "swonal-wear-mobile-delta-from-$normalizedCurrent.bsdiff".lowercase(Locale.US)
        )
        val deltaAsset = assets.firstOrNull { asset ->
            val name = asset["name"].stringOrNull()?.lowercase(Locale.US).orEmpty()
            name in expectedDeltaNames
        }
        val candidateDeltaUrl = deltaAsset?.get("browser_download_url").stringOrNull().orEmpty()
        val candidateDeltaSize = deltaAsset?.get("size").longOrNullSafe() ?: 0L
        val candidateDeltaName = deltaAsset?.get("name").stringOrNull()
        val useDelta = candidateDeltaUrl.isNotBlank() &&
            isAllowedDownloadUrl(candidateDeltaUrl) &&
            candidateDeltaSize > 0L &&
            (sizeBytes <= 0L || candidateDeltaSize < sizeBytes)

        val manifestAsset = assets.firstOrNull { asset ->
            val name = asset["name"].stringOrNull()?.lowercase(Locale.US).orEmpty()
            name == CHECKSUM_MANIFEST_ASSET
        }
        val manifestUrl = manifestAsset?.get("browser_download_url").stringOrNull()
            ?.takeIf { isAllowedDownloadUrl(it) }

        val wearAsset = findWearApkAsset(assets)
        val wearUrl = wearAsset?.get("browser_download_url").stringOrNull()
            ?.takeIf { isAllowedDownloadUrl(it) }

        return MobileUpdateCheckResult.UpdateAvailable(
            MobileUpdateInfo(
                versionName = cleanVersion,
                tagName = tag,
                title = title,
                changelogBullets = formatChangelogBullets(body),
                apkDownloadUrl = downloadUrl,
                apkSizeBytes = sizeBytes,
                publishedAt = publishedAt,
                deltaDownloadUrl = if (useDelta) candidateDeltaUrl else null,
                deltaSizeBytes = if (useDelta) candidateDeltaSize else 0L,
                deltaFromVersion = if (useDelta) normalizedCurrent else null,
                deltaAssetName = if (useDelta) candidateDeltaName else null,
                checksumManifestUrl = manifestUrl,
                wearApkDownloadUrl = wearUrl,
                wearApkAssetName = wearAsset?.get("name").stringOrNull(),
                wearApkSizeBytes = wearAsset?.get("size").longOrNullSafe() ?: 0L
            )
        )
    }

    internal fun parseWearReleaseAsset(rawJson: String, matchedExactVersion: Boolean): WearApkReleaseAsset? {
        val obj = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull() ?: return null
        val tag = obj["tag_name"].stringOrNull()?.trim().orEmpty()
        if (tag.isBlank()) return null
        val assets = (obj["assets"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val wearAsset = findWearApkAsset(assets) ?: return null
        val assetName = wearAsset["name"].stringOrNull()?.trim().orEmpty()
        val downloadUrl = wearAsset["browser_download_url"].stringOrNull().orEmpty()
        if (assetName.isBlank() || !isAllowedDownloadUrl(downloadUrl)) return null
        val sizeBytes = wearAsset["size"].longOrNullSafe() ?: 0L

        val manifestAsset = assets.firstOrNull { asset ->
            asset["name"].stringOrNull()?.lowercase(Locale.US) == CHECKSUM_MANIFEST_ASSET
        }
        val manifestUrl = manifestAsset?.get("browser_download_url").stringOrNull()
            ?.takeIf { isAllowedDownloadUrl(it) }

        return WearApkReleaseAsset(
            versionName = normalizeVersion(tag),
            tagName = tag,
            assetName = assetName,
            downloadUrl = downloadUrl,
            sizeBytes = sizeBytes,
            checksumManifestUrl = manifestUrl,
            matchedExactVersion = matchedExactVersion
        )
    }

    private fun findWearApkAsset(assets: List<JsonObject>): JsonObject? {
        return assets.firstOrNull { asset ->
            val name = asset["name"].stringOrNull()?.lowercase(Locale.US).orEmpty()
            name.startsWith("swonal-wear-") &&
                !name.startsWith("swonal-wear-mobile-") &&
                name.endsWith(".apk")
        }
    }

    internal fun parseChecksumManifest(rawJson: String): MobileUpdateChecksums? {
        return runCatching {
            val obj = json.parseToJsonElement(rawJson) as? JsonObject ?: return null
            MobileUpdateChecksums(
                fullSha256 = obj["fullSha256"].stringOrNull()?.trim()?.takeIf { it.isNotEmpty() },
                fullSizeBytes = obj["fullSizeBytes"].longOrNullSafe() ?: 0L,
                patchFromVersion = obj["patchFromVersion"].stringOrNull()?.trim()?.takeIf { it.isNotEmpty() },
                patchFromSha256 = obj["patchFromSha256"].stringOrNull()?.trim()?.takeIf { it.isNotEmpty() },
                patchAssetName = obj["patchAssetName"].stringOrNull()?.trim()?.takeIf { it.isNotEmpty() },
                patchSha256 = obj["patchSha256"].stringOrNull()?.trim()?.takeIf { it.isNotEmpty() },
                patchSizeBytes = obj["patchSizeBytes"].longOrNullSafe() ?: 0L,
                wearAssetName = obj["wearAssetName"].stringOrNull()?.trim()?.takeIf { it.isNotEmpty() },
                wearSha256 = obj["wearSha256"].stringOrNull()?.trim()?.takeIf { it.isNotEmpty() },
                wearSizeBytes = obj["wearSizeBytes"].longOrNullSafe() ?: 0L
            )
        }.getOrNull()
    }

    private fun readBoundedUtf8(input: InputStream, maxBytes: Long): String? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private suspend fun fetchChecksumManifest(manifestUrl: String): MobileUpdateChecksums? {
        if (!isAllowedDownloadUrl(manifestUrl)) return null
        val activeJob = coroutineContext[Job]
        return runCatching {
            executeWithValidatedRedirects(
                initialUrl = manifestUrl,
                userAgent = "SwonalMobile/${BuildConfig.VERSION_NAME}",
                job = activeJob,
                isUrlAllowed = ::isAllowedDownloadUrl
            ).use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body ?: return@use null
                val contentLength = body.contentLength()
                if (contentLength > MAX_CHECKSUM_MANIFEST_BYTES) return@use null
                val raw = body.byteStream().use { readBoundedUtf8(it, MAX_CHECKSUM_MANIFEST_BYTES) }
                if (raw.isNullOrBlank()) return@use null
                parseChecksumManifest(raw)
            }
        }.onFailure { err ->
            if (err is CancellationException) throw err
            Log.w(TAG, "Optional checksum manifest fetch failed: ${err.message}")
        }.getOrNull()
    }

    private suspend fun downloadToFile(
        url: String,
        expectedSizeBytes: Long,
        destFile: File,
        onDownloadProgress: (downloaded: Long, total: Long, pct: Int) -> Unit
    ) {
        if (!isAllowedDownloadUrl(url)) {
            throw IOException("Untrusted download URL")
        }
        val activeJob = coroutineContext[Job]
        coroutineContext.ensureActive()

        executeWithValidatedRedirects(
            initialUrl = url,
            userAgent = "SwonalMobile/${BuildConfig.VERSION_NAME}",
            job = activeJob,
            isUrlAllowed = ::isAllowedDownloadUrl
        ).use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("Download failed (HTTP ${resp.code})")
            }
            val body = resp.body ?: throw IOException("Empty download body")
            val totalBytes = body.contentLength().takeIf { it > 0L } ?: expectedSizeBytes

            var downloaded = 0L
            var lastReportedPct = -1
            val cancelHandle = activeJob?.invokeOnCompletion { cause ->
                if (cause != null) runCatching { resp.close() }
            }
            try {
                body.byteStream().use { input ->
                    FileOutputStream(destFile).use { output ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            coroutineContext.ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            output.write(buf, 0, n)
                            downloaded += n
                            if (totalBytes > 0L) {
                                val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                if (pct != lastReportedPct) {
                                    lastReportedPct = pct
                                    onDownloadProgress(downloaded, totalBytes, pct)
                                }
                            }
                        }
                        output.flush()
                    }
                }
            } catch (e: IOException) {
                coroutineContext.ensureActive()
                throw e
            } finally {
                cancelHandle?.dispose()
            }
        }
    }

    /**
     * Download (via BSDIFF40 delta patch with automatic full-APK fallback), verify SHA-256,
     * and launch the Android system package installer for the Mobile Companion APK.
     */
    suspend fun downloadAndInstallMobileUpdate(
        context: Context,
        update: MobileUpdateInfo,
        onProgress: (percent: Int, status: String) -> Unit
    ): MobileUpdateInstallResult = withContext(Dispatchers.IO) {
        if (!isAllowedDownloadUrl(update.apkDownloadUrl)) {
            return@withContext MobileUpdateInstallResult.Failed("Untrusted download URL")
        }
        if (!isUpdateInProgress.compareAndSet(false, true)) {
            return@withContext MobileUpdateInstallResult.Failed("An update is already in progress")
        }

        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        val patchFile = File(updatesDir, "swonal-mobile-update.bsdiff.tmp")
        val tmpFile = File(updatesDir, "swonal-mobile-update.apk.tmp")
        val finalFile = File(updatesDir, "swonal-mobile-${update.tagName}.apk")
        runCatching { patchFile.delete() }
        runCatching { tmpFile.delete() }

        try {
            onProgress(0, "Connecting to GitHub Releases…")
            val checksums = update.checksumManifestUrl?.let { fetchChecksumManifest(it) }
            val manifestMatchesDelta = checksums != null &&
                !checksums.patchAssetName.isNullOrBlank() &&
                checksums.patchAssetName.equals(update.deltaAssetName, ignoreCase = true)
            val deltaInputsVerifiable = manifestMatchesDelta &&
                !checksums?.patchFromSha256.isNullOrBlank() &&
                !checksums?.patchSha256.isNullOrBlank() &&
                !checksums?.fullSha256.isNullOrBlank()

            var deltaSucceeded = false
            val deltaUrl = update.deltaDownloadUrl
            if (update.hasDeltaForCurrentVersion &&
                deltaUrl != null &&
                isAllowedDownloadUrl(deltaUrl) &&
                deltaInputsVerifiable
            ) {
                val baseApk = context.applicationInfo.sourceDir
                    ?.takeIf { it.isNotBlank() }
                    ?.let(::File)

                if (baseApk != null && baseApk.isFile && baseApk.canRead()) {
                    try {
                        val expectedBaseSha = checksums?.patchFromSha256
                        if (!expectedBaseSha.isNullOrBlank()) {
                            onProgress(0, "Verifying installed APK for delta patch…")
                            val actualBaseSha = ApkDeltaPatcher.computeSha256(baseApk)
                            if (!actualBaseSha.equals(expectedBaseSha, ignoreCase = true)) {
                                throw IOException("Installed APK checksum does not match delta base")
                            }
                        }

                        val deltaMbTotal = update.deltaSizeBytes / (1024.0 * 1024.0)
                        onProgress(0, String.format(Locale.US, "Downloading delta patch (%.1f MB)…", deltaMbTotal))
                        downloadToFile(
                            url = deltaUrl,
                            expectedSizeBytes = update.deltaSizeBytes,
                            destFile = patchFile
                        ) { downloaded, total, pct ->
                            val mbDone = downloaded / (1024.0 * 1024.0)
                            val mbTotal = total / (1024.0 * 1024.0)
                            val scaledPct = (pct * 60) / 100
                            onProgress(
                                scaledPct,
                                String.format(Locale.US, "Downloading delta patch (%.1f / %.1f MB)…", mbDone, mbTotal)
                            )
                        }

                        val expectedPatchSha = checksums?.patchSha256
                        if (!expectedPatchSha.isNullOrBlank()) {
                            val actualPatchSha = ApkDeltaPatcher.computeSha256(patchFile)
                            if (!actualPatchSha.equals(expectedPatchSha, ignoreCase = true)) {
                                throw IOException("Delta patch SHA-256 mismatch")
                            }
                        }

                        onProgress(60, "Applying delta patch (0%)…")
                        val reconstructedSha = ApkDeltaPatcher.applyPatch(
                            baseFile = baseApk,
                            patchFile = patchFile,
                            outputFile = tmpFile
                        ) { patchPct ->
                            val scaledPct = 60 + ((patchPct * 39) / 100)
                            onProgress(scaledPct, "Applying delta patch ($patchPct%)…")
                        }

                        if (!isValidApkFile(tmpFile)) {
                            throw IOException("Patched APK failed ZIP header check")
                        }
                        val expectedFullSha = checksums?.fullSha256
                        if (!expectedFullSha.isNullOrBlank() &&
                            !reconstructedSha.equals(expectedFullSha, ignoreCase = true)
                        ) {
                            throw IOException("Reconstructed APK SHA-256 mismatch")
                        }

                        deltaSucceeded = true
                        Log.i(TAG, "Applied mobile delta patch (${update.deltaSizeBytes} B -> ${tmpFile.length()} B)")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        coroutineContext.ensureActive()
                        Log.w(TAG, "Delta update failed (${e.message}); falling back to full APK")
                        runCatching { patchFile.delete() }
                        runCatching { tmpFile.delete() }
                        onProgress(0, "Delta unavailable — downloading full APK…")
                    } finally {
                        runCatching { patchFile.delete() }
                    }
                }
            }

            if (!deltaSucceeded) {
                downloadToFile(
                    url = update.apkDownloadUrl,
                    expectedSizeBytes = update.apkSizeBytes,
                    destFile = tmpFile
                ) { downloaded, total, pct ->
                    val mbDone = downloaded / (1024.0 * 1024.0)
                    val mbTotal = total / (1024.0 * 1024.0)
                    onProgress(
                        pct,
                        String.format(Locale.US, "Downloading full APK (%.1f / %.1f MB)…", mbDone, mbTotal)
                    )
                }

                if (!isValidApkFile(tmpFile)) {
                    runCatching { tmpFile.delete() }
                    return@withContext MobileUpdateInstallResult.Failed("Downloaded file is not a valid APK")
                }

                val expectedFullSha = checksums?.fullSha256
                if (!expectedFullSha.isNullOrBlank()) {
                    onProgress(100, "Verifying APK checksum…")
                    val actualFullSha = ApkDeltaPatcher.computeSha256(tmpFile)
                    if (!actualFullSha.equals(expectedFullSha, ignoreCase = true)) {
                        runCatching { tmpFile.delete() }
                        return@withContext MobileUpdateInstallResult.Failed("Downloaded APK failed SHA-256 verification")
                    }
                }
            }

            runCatching { finalFile.delete() }
            if (!tmpFile.renameTo(finalFile)) {
                tmpFile.copyTo(finalFile, overwrite = true)
                runCatching { tmpFile.delete() }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
                val settingsIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(settingsIntent)
                return@withContext MobileUpdateInstallResult.PermissionRequired(
                    "Enable 'Install unknown apps' for Swonal, then tap Update again."
                )
            }

            onProgress(100, "Launching Android installer…")
            val contentUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.updateprovider",
                finalFile
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(installIntent)
            MobileUpdateInstallResult.InstallerLaunched(finalFile, usedDelta = deltaSucceeded)
        } catch (e: CancellationException) {
            runCatching { patchFile.delete() }
            runCatching { tmpFile.delete() }
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Mobile update failed", e)
            runCatching { patchFile.delete() }
            runCatching { tmpFile.delete() }
            MobileUpdateInstallResult.Failed(e.message ?: "Update failed")
        } finally {
            runCatching { patchFile.delete() }
            isUpdateInProgress.set(false)
        }
    }

    /**
     * Download the Wear OS APK matching [targetVersion] (falling back to latest if unreleased),
     * verify its ZIP header and optional SHA-256 checksum, cache it for sharing/pushing to the
     * watch, and export a copy to Android's public Downloads folder.
     */
    suspend fun downloadMatchingWearApk(
        context: Context,
        targetVersion: String = BuildConfig.VERSION_NAME,
        onProgress: (percent: Int, status: String) -> Unit
    ): WearApkDownloadResult = withContext(Dispatchers.IO) {
        try {
            onProgress(0, "Finding Wear OS APK v${normalizeVersion(targetVersion)}…")
            val asset = fetchMatchingWearRelease(targetVersion).getOrElse { err ->
                return@withContext WearApkDownloadResult.Failed(err.message ?: "Could not locate Wear OS APK")
            }

            val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
            val safeName = asset.assetName.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val finalFile = File(updatesDir, safeName)
            val tmpFile = File(updatesDir, "$safeName.tmp")

            val checksums = asset.checksumManifestUrl?.let { fetchChecksumManifest(it) }
            val expectedWearSha = checksums?.wearSha256?.takeIf {
                checksums.wearAssetName.isNullOrBlank() ||
                    checksums.wearAssetName.equals(asset.assetName, ignoreCase = true)
            }

            // Reuse cached file if already downloaded and verified
            if (isValidApkFile(finalFile) && (expectedWearSha.isNullOrBlank() ||
                    ApkDeltaPatcher.computeSha256(finalFile).equals(expectedWearSha, ignoreCase = true))
            ) {
                val saved = exportToPublicDownloads(context, finalFile, safeName)
                onProgress(100, "Wear OS APK v${asset.versionName} ready")
                return@withContext WearApkDownloadResult.Ready(
                    file = finalFile,
                    versionName = asset.versionName,
                    matchedExactVersion = asset.matchedExactVersion,
                    savedToDownloads = saved
                )
            }

            runCatching { tmpFile.delete() }
            downloadToFile(
                url = asset.downloadUrl,
                expectedSizeBytes = asset.sizeBytes,
                destFile = tmpFile
            ) { downloaded, total, pct ->
                val mbDone = downloaded / (1024.0 * 1024.0)
                val mbTotal = total / (1024.0 * 1024.0)
                onProgress(
                    pct,
                    String.format(Locale.US, "Downloading Wear APK (%.1f / %.1f MB)…", mbDone, mbTotal)
                )
            }

            if (!isValidApkFile(tmpFile)) {
                runCatching { tmpFile.delete() }
                return@withContext WearApkDownloadResult.Failed("Downloaded Wear file is not a valid APK")
            }
            if (!expectedWearSha.isNullOrBlank()) {
                onProgress(100, "Verifying Wear APK checksum…")
                val actualSha = ApkDeltaPatcher.computeSha256(tmpFile)
                if (!actualSha.equals(expectedWearSha, ignoreCase = true)) {
                    runCatching { tmpFile.delete() }
                    return@withContext WearApkDownloadResult.Failed("Wear APK failed SHA-256 verification")
                }
            }

            runCatching { finalFile.delete() }
            if (!tmpFile.renameTo(finalFile)) {
                tmpFile.copyTo(finalFile, overwrite = true)
                runCatching { tmpFile.delete() }
            }

            val saved = exportToPublicDownloads(context, finalFile, safeName)
            onProgress(100, "Wear OS APK v${asset.versionName} ready")
            WearApkDownloadResult.Ready(
                file = finalFile,
                versionName = asset.versionName,
                matchedExactVersion = asset.matchedExactVersion,
                savedToDownloads = saved
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Wear APK download failed", e)
            WearApkDownloadResult.Failed(e.message ?: "Wear APK download failed")
        }
    }

    /**
     * Stream a downloaded Wear OS APK directly to paired Pixel Watch(es) over Play Services
     * Wearable `ChannelClient` (`/swonal/apk/install`). Requires Swonal Wear to be installed on
     * the watch; for first-time installs, use [createShareWearApkIntent] with Wear Installer 2 / ADB.
     */
    suspend fun pushWearApkToWatch(
        context: Context,
        apkFile: File,
        onProgress: (percent: Int, status: String) -> Unit
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            if (!isValidApkFile(apkFile)) {
                throw IllegalStateException("Wear APK file is missing or invalid")
            }
            val nodes = Wearable.getNodeClient(context.applicationContext).connectedNodes.await()
            if (nodes.isEmpty()) {
                throw IllegalStateException("No connected Pixel Watch found. Pair via Bluetooth or use Share / Sideload.")
            }
            val channelClient = Wearable.getChannelClient(context.applicationContext)
            val totalBytes = apkFile.length().coerceAtLeast(1L)
            var pushedCount = 0

            for ((index, node) in nodes.withIndex()) {
                onProgress(0, "Streaming Wear APK to ${node.displayName}…")
                val channel = channelClient.openChannel(node.id, WearDataPaths.APK_INSTALL_CHANNEL_PATH).await()
                try {
                    channelClient.getOutputStream(channel).await().use { out ->
                        FileInputStream(apkFile).use { input ->
                            val buf = ByteArray(16 * 1024)
                            var sent = 0L
                            var lastPct = -1
                            while (true) {
                                coroutineContext.ensureActive()
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                sent += n
                                val pct = ((sent * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    onProgress(pct, "Sending to ${node.displayName} ($pct%)…")
                                }
                            }
                            out.flush()
                        }
                    }
                    pushedCount++
                } finally {
                    runCatching { channelClient.close(channel).await() }
                }
                if (index + 1 == nodes.size) {
                    onProgress(100, "Sent to $pushedCount watch(es) — check watch screen to confirm install")
                }
            }
            pushedCount
        }
    }

    /**
     * Build a chooser intent to share or sideload the downloaded Wear OS APK via apps like
     * Wear Installer 2, Bugjaeger, or Android file managers.
     */
    fun createShareWearApkIntent(context: Context, apkFile: File): Intent {
        val contentUri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.updateprovider",
            apkFile
        )
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "application/vnd.android.package-archive"
            putExtra(Intent.EXTRA_STREAM, contentUri)
            putExtra(Intent.EXTRA_SUBJECT, apkFile.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(sendIntent, "Send Wear OS APK to Watch Installer / Sideloader")
    }

    private fun exportToPublicDownloads(context: Context, sourceFile: File, displayName: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        return runCatching {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, displayName)
                put(MediaStore.Downloads.MIME_TYPE, "application/vnd.android.package-archive")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return false
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(sourceFile).use { input -> input.copyTo(out) }
                } ?: return false
                val doneValues = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                resolver.update(uri, doneValues, null, null)
                true
            } catch (e: Exception) {
                runCatching { resolver.delete(uri, null, null) }
                false
            }
        }.getOrDefault(false)
    }

    private fun normalizeVersion(raw: String): String =
        raw.trim().removePrefix("v").removePrefix("V")

    private fun isValidApkFile(file: File): Boolean {
        if (!file.exists() || file.length() < 1024L) return false
        return runCatching {
            val header = ByteArray(4)
            file.inputStream().use { it.read(header) == 4 } &&
                header[0] == 0x50.toByte() &&
                header[1] == 0x4B.toByte() &&
                header[2] == 0x03.toByte() &&
                header[3] == 0x04.toByte()
        }.getOrDefault(false)
    }

    fun isAllowedDownloadUrl(url: String): Boolean {
        val parsed = runCatching { URI(url.trim()) }.getOrNull() ?: return false
        if (!parsed.scheme.equals("https", ignoreCase = true)) return false
        val host = parsed.host?.lowercase(Locale.US).orEmpty()
        return host == "github.com" ||
            host == "objects.githubusercontent.com" ||
            host == "release-assets.githubusercontent.com" ||
            host.endsWith(".githubusercontent.com")
    }

    fun isAllowedReleaseApiUrl(url: String): Boolean {
        val parsed = runCatching { URI(url.trim()) }.getOrNull() ?: return false
        if (!parsed.scheme.equals("https", ignoreCase = true)) return false
        val host = parsed.host?.lowercase(Locale.US).orEmpty()
        return host == "api.github.com" || isAllowedDownloadUrl(url)
    }

    fun isNewerVersion(remote: String, current: String): Boolean {
        val r = parseSemVer(remote) ?: return false
        val c = parseSemVer(current) ?: return false
        for (i in 0..2) {
            if (r[i] != c[i]) return r[i] > c[i]
        }
        return false
    }

    private fun parseSemVer(raw: String): IntArray? {
        val cleaned = normalizeVersion(raw).substringBefore('-')
        val parts = cleaned.split('.')
        if (parts.isEmpty()) return null
        val nums = IntArray(3)
        for (i in 0..2) {
            nums[i] = parts.getOrNull(i)?.toIntOrNull() ?: 0
        }
        return nums
    }

    fun formatChangelogBullets(rawMarkdown: String): List<String> {
        if (rawMarkdown.isBlank()) {
            return listOf("Bug fixes, performance improvements, and stability updates.")
        }
        val bullets = mutableListOf<String>()
        rawMarkdown.lineSequence().forEach { rawLine ->
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) return@forEach
            if (trimmed.startsWith("#")) return@forEach
            if (trimmed.startsWith("**Full Changelog**", ignoreCase = true)) return@forEach
            if (trimmed.startsWith("Full Changelog:", ignoreCase = true)) return@forEach

            var cleaned = trimmed
                .removePrefix("- ")
                .removePrefix("* ")
                .removePrefix("• ")
                .trim()

            cleaned = cleaned
                .replace(Regex("\\*\\*(.+?)\\*\\*"), "$1")
                .replace("`", "")
                .replace(Regex("\\s+by\\s+@[A-Za-z0-9_-]+\\s+in\\s+https?://\\S+"), "")
                .replace(Regex("\\s*\\(https?://\\S+\\)"), "")
                .trim()

            if (cleaned.length >= 4 && bullets.size < 10) {
                bullets += cleaned
            }
        }
        return bullets.ifEmpty {
            listOf("Bug fixes, performance improvements, and stability updates.")
        }
    }
}
