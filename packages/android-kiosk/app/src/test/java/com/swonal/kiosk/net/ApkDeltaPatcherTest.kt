package com.swonal.kiosk.net

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Path
import java.util.Random

class ApkDeltaPatcherTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `offt encoding round-trips positive, zero, negative, and large values`() {
        val samples = listOf(0L, 1L, -1L, 127L, -127L, 65536L, -65536L, 250_000_000L, -250_000_000L)
        val buf = ByteArray(8)
        for (value in samples) {
            ApkDeltaPatcher.writeOfft(value, buf, 0)
            assertEquals(value, ApkDeltaPatcher.readOfft(buf, 0), "Mismatch for value=$value")
        }
    }

    @Test
    fun `applyPatch reconstructs exact multi-chunk target bytes and SHA-256`() {
        val rng = Random(42L)
        // Use > 128 KB so the 64 KB streaming buffer loops multiple times
        val baseBytes = ByteArray(150_000).also { rng.nextBytes(it) }

        // Construct a target file composed of:
        //  1) 70,000 bytes diffed against base[0..70000) with small mutations
        //  2) 5,000 literal extra bytes inserted
        //  3) seek forward +10,000 bytes in base, then 40,000 bytes diffed against base[80000..120000)
        //  4) seek backward -20,000 bytes in base, then 30,000 bytes diffed against base[100000..130000)
        //  5) 2,000 trailing literal extra bytes
        val part1 = baseBytes.copyOfRange(0, 70_000)
        part1[123] = (part1[123] + 7).toByte()
        part1[69_999] = (part1[69_999] - 19).toByte()

        val extra1 = ByteArray(5_000).also { rng.nextBytes(it) }

        val part2 = baseBytes.copyOfRange(80_000, 120_000)
        part2[0] = (part2[0] + 42).toByte()

        val part3 = baseBytes.copyOfRange(100_000, 130_000)
        part3[15_000] = (part3[15_000] + 100).toByte()

        val extra2 = ByteArray(2_000).also { rng.nextBytes(it) }

        val expectedTarget = ByteArrayOutputStream().apply {
            write(part1)
            write(extra1)
            write(part2)
            write(part3)
            write(extra2)
        }.toByteArray()

        val diff1 = ByteArray(part1.size) { i -> ((part1[i].toInt() - baseBytes[i].toInt()) and 0xFF).toByte() }
        val diff2 = ByteArray(part2.size) { i -> ((part2[i].toInt() - baseBytes[80_000 + i].toInt()) and 0xFF).toByte() }
        val diff3 = ByteArray(part3.size) { i -> ((part3[i].toInt() - baseBytes[100_000 + i].toInt()) and 0xFF).toByte() }

        val patchBytes = buildBsdiff40Patch(
            newSize = expectedTarget.size.toLong(),
            controls = listOf(
                Triple(part1.size.toLong(), extra1.size.toLong(), 10_000L),
                Triple(part2.size.toLong(), 0L, -20_000L),
                Triple(part3.size.toLong(), extra2.size.toLong(), 0L)
            ),
            diffData = ByteArrayOutputStream().apply {
                write(diff1); write(diff2); write(diff3)
            }.toByteArray(),
            extraData = ByteArrayOutputStream().apply {
                write(extra1); write(extra2)
            }.toByteArray()
        )

        val baseFile = tempDir.resolve("base.apk").toFile().apply { writeBytes(baseBytes) }
        val patchFile = tempDir.resolve("delta.bsdiff").toFile().apply { writeBytes(patchBytes) }
        val outFile = tempDir.resolve("reconstructed.apk").toFile()
        val expectedFile = tempDir.resolve("expected.apk").toFile().apply { writeBytes(expectedTarget) }

        val progressEvents = mutableListOf<Int>()
        val sha256 = ApkDeltaPatcher.applyPatch(baseFile, patchFile, outFile) { pct ->
            progressEvents += pct
        }

        assertArrayEquals(expectedTarget, outFile.readBytes())
        assertEquals(ApkDeltaPatcher.computeSha256(expectedFile), sha256)
        assertEquals(sha256, ApkDeltaPatcher.computeSha256(outFile))
        assertTrue(progressEvents.isNotEmpty())
        assertEquals(100, progressEvents.last())
    }

    @Test
    fun `applyPatch rejects corrupt magic, truncated header, and truncated streams`() {
        val baseFile = tempDir.resolve("base.bin").toFile().apply { writeBytes(ByteArray(2048) { it.toByte() }) }
        val outFile = tempDir.resolve("out.bin").toFile()

        // 1. Truncated header (< 32 bytes)
        val shortPatch = tempDir.resolve("short.bsdiff").toFile().apply { writeBytes("BSDIFF40".toByteArray()) }
        assertThrows(IOException::class.java) {
            ApkDeltaPatcher.applyPatch(baseFile, shortPatch, outFile)
        }

        // 2. Wrong magic
        val badMagic = tempDir.resolve("badmagic.bsdiff").toFile().apply {
            writeBytes(ByteArray(64) { 'X'.code.toByte() })
        }
        assertThrows(IOException::class.java) {
            ApkDeltaPatcher.applyPatch(baseFile, badMagic, outFile)
        }

        // 3. Valid header pointing to truncated/corrupt BZip2 body
        val validPatch = buildBsdiff40Patch(
            newSize = 1024L,
            controls = listOf(Triple(1024L, 0L, 0L)),
            diffData = ByteArray(1024),
            extraData = ByteArray(0)
        )
        val truncatedPatch = tempDir.resolve("truncated.bsdiff").toFile().apply {
            writeBytes(validPatch.copyOf(validPatch.size - 10))
        }
        assertThrows(IOException::class.java) {
            ApkDeltaPatcher.applyPatch(baseFile, truncatedPatch, outFile)
        }
    }

    @Test
    fun `applyPatch against wrong base file produces mismatched SHA-256`() {
        val realBase = ByteArray(4096) { (it * 3).toByte() }
        val wrongBase = ByteArray(4096) { (it * 7 + 1).toByte() }
        val target = realBase.copyOf().also { it[500] = (it[500] + 1).toByte() }
        val diff = ByteArray(target.size) { i -> ((target[i].toInt() - realBase[i].toInt()) and 0xFF).toByte() }

        val patchBytes = buildBsdiff40Patch(
            newSize = target.size.toLong(),
            controls = listOf(Triple(target.size.toLong(), 0L, 0L)),
            diffData = diff,
            extraData = ByteArray(0)
        )

        val expectedFile = tempDir.resolve("expected.bin").toFile().apply { writeBytes(target) }
        val wrongBaseFile = tempDir.resolve("wrong-base.bin").toFile().apply { writeBytes(wrongBase) }
        val patchFile = tempDir.resolve("delta.bsdiff").toFile().apply { writeBytes(patchBytes) }
        val outFile = tempDir.resolve("reconstructed.bin").toFile()

        val actualSha = ApkDeltaPatcher.applyPatch(wrongBaseFile, patchFile, outFile)
        val expectedSha = ApkDeltaPatcher.computeSha256(expectedFile)
        assertNotEquals(expectedSha, actualSha)
    }

    @Test
    fun `parseReleaseUpdate selects matching delta patch for installed version`() {
        val releaseJson = """
            {
              "tag_name": "v2.17.0",
              "name": "Swonal v2.17.0",
              "body": "- Added incremental APK updates",
              "published_at": "2026-12-05T20:00:00Z",
              "assets": [
                {
                  "name": "swonal-kiosk-v2.17.0.apk",
                  "size": 234521752,
                  "browser_download_url": "https://github.com/brombomb/swonal-ui/releases/download/v2.17.0/swonal-kiosk-v2.17.0.apk"
                },
                {
                  "name": "swonal-kiosk-delta-from-v2.16.1.bsdiff",
                  "size": 4194304,
                  "browser_download_url": "https://github.com/brombomb/swonal-ui/releases/download/v2.17.0/swonal-kiosk-delta-from-v2.16.1.bsdiff"
                },
                {
                  "name": "swonal-kiosk-checksums.json",
                  "size": 512,
                  "browser_download_url": "https://github.com/brombomb/swonal-ui/releases/download/v2.17.0/swonal-kiosk-checksums.json"
                }
              ]
            }
        """.trimIndent()

        // Installed v2.16.1 -> should pick delta patch + checksum manifest
        val matched = AppUpdateManager.parseReleaseUpdate(releaseJson, currentVersion = "2.16.1")
        assertTrue(matched is UpdateCheckResult.UpdateAvailable)
        val info = (matched as UpdateCheckResult.UpdateAvailable).info
        assertTrue(info.hasDeltaForCurrentVersion)
        assertEquals(4194304L, info.deltaSizeBytes)
        assertEquals("2.16.1", info.deltaFromVersion)
        assertEquals("swonal-kiosk-delta-from-v2.16.1.bsdiff", info.deltaAssetName)
        assertNotNull(info.deltaDownloadUrl)
        assertNotNull(info.checksumManifestUrl)

        // Installed v2.15.0 -> delta is for 2.16.1, so should fall back to full APK
        val mismatched = AppUpdateManager.parseReleaseUpdate(releaseJson, currentVersion = "2.15.0")
        assertTrue(mismatched is UpdateCheckResult.UpdateAvailable)
        val fallbackInfo = (mismatched as UpdateCheckResult.UpdateAvailable).info
        assertFalse(fallbackInfo.hasDeltaForCurrentVersion)
        assertNull(fallbackInfo.deltaDownloadUrl)
        assertEquals(0L, fallbackInfo.deltaSizeBytes)
        assertNotNull(fallbackInfo.checksumManifestUrl)
    }

    @Test
    fun `parseReleaseUpdate ignores oversized or untrusted delta assets`() {
        val releaseJson = """
            {
              "tag_name": "v2.17.0",
              "name": "Swonal v2.17.0",
              "body": "- Release",
              "published_at": "2026-12-05T20:00:00Z",
              "assets": [
                {
                  "name": "swonal-kiosk-v2.17.0.apk",
                  "size": 10000000,
                  "browser_download_url": "https://github.com/brombomb/swonal-ui/releases/download/v2.17.0/swonal-kiosk-v2.17.0.apk"
                },
                {
                  "name": "swonal-kiosk-delta-from-v2.16.1.bsdiff",
                  "size": 12000000,
                  "browser_download_url": "https://github.com/brombomb/swonal-ui/releases/download/v2.17.0/swonal-kiosk-delta-from-v2.16.1.bsdiff"
                }
              ]
            }
        """.trimIndent()

        val result = AppUpdateManager.parseReleaseUpdate(releaseJson, currentVersion = "2.16.1")
        assertTrue(result is UpdateCheckResult.UpdateAvailable)
        val info = (result as UpdateCheckResult.UpdateAvailable).info
        assertFalse(info.hasDeltaForCurrentVersion)
        assertNull(info.deltaDownloadUrl)
    }

    @Test
    fun `parseChecksumManifest parses full and delta checksums`() {
        val manifestJson = """
            {
              "version": "2.17.0",
              "tagName": "v2.17.0",
              "fullAssetName": "swonal-kiosk-v2.17.0.apk",
              "fullSha256": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
              "fullSizeBytes": 234521752,
              "patchFromVersion": "2.16.1",
              "patchFromSha256": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
              "patchAssetName": "swonal-kiosk-delta-from-v2.16.1.bsdiff",
              "patchSha256": "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc",
              "patchSizeBytes": 3145728
            }
        """.trimIndent()

        val parsed = AppUpdateManager.parseChecksumManifest(manifestJson)
        assertNotNull(parsed)
        assertEquals("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", parsed!!.fullSha256)
        assertEquals("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", parsed.patchFromSha256)
        assertEquals("cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc", parsed.patchSha256)
        assertEquals("swonal-kiosk-delta-from-v2.16.1.bsdiff", parsed.patchAssetName)
        assertEquals(3145728L, parsed.patchSizeBytes)
    }

    @Test
    fun `applyPatch rejects truncated BZip2 footer in extra section`() {
        val baseBytes = "base-payload-0123456789".toByteArray()
        val extraBytes = "extra-payload-abcdef".toByteArray()
        val patchBytes = buildBsdiff40Patch(
            newSize = (baseBytes.size + extraBytes.size).toLong(),
            controls = listOf(Triple(baseBytes.size.toLong(), extraBytes.size.toLong(), 0L)),
            diffData = ByteArray(baseBytes.size),
            extraData = extraBytes
        )
        // Truncate the last 4 bytes of the extra BZip2 stream (its end-of-stream CRC footer).
        val truncatedPatch = patchBytes.copyOf(patchBytes.size - 4)

        val baseFile = tempDir.resolve("base-trunc.apk").toFile().apply { writeBytes(baseBytes) }
        val patchFile = tempDir.resolve("trunc.bsdiff").toFile().apply { writeBytes(truncatedPatch) }
        val outFile = tempDir.resolve("out-trunc.apk").toFile()

        assertThrows(IOException::class.java) {
            ApkDeltaPatcher.applyPatch(baseFile, patchFile, outFile)
        }
    }

    @Test
    fun `parseReleaseUpdate tolerates malformed optional delta metadata and keeps full APK`() {
        val releaseJson = """
            {
              "tag_name": "v2.17.0",
              "name": "Swonal v2.17.0",
              "body": "- Release",
              "published_at": "2026-12-05T20:00:00Z",
              "assets": [
                {
                  "name": "swonal-kiosk-v2.17.0.apk",
                  "size": 10000000,
                  "browser_download_url": "https://github.com/brombomb/swonal-ui/releases/download/v2.17.0/swonal-kiosk-v2.17.0.apk"
                },
                {
                  "name": "swonal-kiosk-delta-from-v2.16.1.bsdiff",
                  "size": {},
                  "browser_download_url": "https://github.com/brombomb/swonal-ui/releases/download/v2.17.0/swonal-kiosk-delta-from-v2.16.1.bsdiff"
                }
              ]
            }
        """.trimIndent()

        val result = AppUpdateManager.parseReleaseUpdate(releaseJson, currentVersion = "2.16.1")
        assertTrue(result is UpdateCheckResult.UpdateAvailable)
        val info = (result as UpdateCheckResult.UpdateAvailable).info
        assertFalse(info.hasDeltaForCurrentVersion)
        assertNull(info.deltaDownloadUrl)
        assertEquals(10_000_000L, info.apkSizeBytes)
    }

    @Test
    fun `executeWithValidatedRedirects blocks untrusted redirect before connecting`() {
        val allowedServer = MockWebServer()
        val evilServer = MockWebServer()
        allowedServer.start()
        evilServer.start()
        try {
            val allowedStartUrl = allowedServer.url("/release.apk").toString()
            val evilTargetUrl = evilServer.url("/steal").toString()
            allowedServer.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .addHeader("Location", evilTargetUrl)
            )
            evilServer.enqueue(MockResponse().setResponseCode(200).setBody("evil"))

            val testClient = OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .build()

            assertThrows(IOException::class.java) {
                AppUpdateManager.executeWithValidatedRedirects(
                    initialUrl = allowedStartUrl,
                    userAgent = "SwonalTest",
                    client = testClient,
                    isUrlAllowed = { url -> url == allowedStartUrl }
                ).close()
            }
            // Verify the allowed origin was contacted once and evilServer never received a connection.
            assertEquals(1, allowedServer.requestCount)
            assertEquals(0, evilServer.requestCount)
        } finally {
            allowedServer.shutdown()
            evilServer.shutdown()
        }
    }

    @Test
    fun `isAllowedDownloadUrl rejects URLs with embedded credentials`() {
        assertFalse(
            AppUpdateManager.isAllowedDownloadUrl(
                "https://user:pass@github.com/brombomb/swonal-ui/releases/download/v2.17.0/swonal.apk"
            )
        )
        assertFalse(
            AppUpdateManager.isAllowedReleaseApiUrl(
                "https://token@api.github.com/repos/brombomb/swonal-ui/releases/latest"
            )
        )
    }

    @Test
    fun `readBoundedUtf8 enforces byte cap`() {
        val exact = "a".repeat(64)
        assertEquals(exact, AppUpdateManager.readBoundedUtf8(exact.byteInputStream(), 64L))
        val over = "a".repeat(65)
        assertNull(AppUpdateManager.readBoundedUtf8(over.byteInputStream(), 64L))
    }

    @Test
    fun `parseChecksumManifest resolves multi-release deltas and preserves legacy fallback`() {
        val multiJson = """
            {
              "version": "2.26.0",
              "tagName": "v2.26.0",
              "fullAssetName": "swonal-kiosk-v2.26.0.apk",
              "fullSha256": "fullsha226",
              "fullSizeBytes": 235000000,
              "patchFromVersion": "2.25.0",
              "patchFromSha256": "basesha225",
              "patchAssetName": "swonal-kiosk-delta-from-v2.25.0.bsdiff",
              "patchSha256": "patchsha225",
              "patchSizeBytes": 3500000,
              "deltas": [
                {
                  "fromVersion": "2.25.0",
                  "fromTag": "v2.25.0",
                  "fromSha256": "basesha225",
                  "assetName": "swonal-kiosk-delta-from-v2.25.0.bsdiff",
                  "sha256": "patchsha225",
                  "sizeBytes": 3500000
                },
                {
                  "fromVersion": "2.22.0",
                  "fromTag": "v2.22.0",
                  "fromSha256": "basesha222",
                  "assetName": "swonal-kiosk-delta-from-v2.22.0.bsdiff",
                  "sha256": "patchsha222",
                  "sizeBytes": 5100000
                }
              ]
            }
        """.trimIndent()

        val checksums = AppUpdateManager.parseChecksumManifest(multiJson)!!
        assertEquals(2, checksums.deltas.size)
        val older = checksums.findDeltaForAsset("swonal-kiosk-delta-from-v2.22.0.bsdiff")!!
        assertEquals("basesha222", older.fromSha256)
        assertEquals("patchsha222", older.sha256)
        assertEquals(5100000L, older.sizeBytes)
        assertNull(checksums.findDeltaForAsset("swonal-kiosk-delta-from-v2.19.0.bsdiff"))

        val legacyJson = """
            {
              "fullSha256": "fullsha225",
              "patchFromVersion": "2.24.0",
              "patchFromSha256": "basesha224",
              "patchAssetName": "swonal-kiosk-delta-from-v2.24.0.bsdiff",
              "patchSha256": "patchsha224",
              "patchSizeBytes": 3600000
            }
        """.trimIndent()
        val legacy = AppUpdateManager.parseChecksumManifest(legacyJson)!!
        assertTrue(legacy.deltas.isEmpty())
        val fallback = legacy.findDeltaForAsset("swonal-kiosk-delta-from-v2.24.0.bsdiff")!!
        assertEquals("basesha224", fallback.fromSha256)
        assertEquals("patchsha224", fallback.sha256)
    }

    @Test
    fun `parseReleaseUpdate selects kiosk APK over wear APKs and matches older multi-release delta`() {
        val releaseJson = """
            {
              "tag_name": "v2.26.0",
              "name": "Swonal v2.26.0",
              "body": "- Multi-release delta support",
              "published_at": "2026-12-07T00:00:00Z",
              "assets": [
                {
                  "name": "swonal-wear-v2.26.0.apk",
                  "size": 3100000,
                  "browser_download_url": "https://github.com/brombomb/swonal-ui/releases/download/v2.26.0/swonal-wear-v2.26.0.apk"
                },
                {
                  "name": "swonal-kiosk-v2.26.0.apk",
                  "size": 235000000,
                  "browser_download_url": "https://github.com/brombomb/swonal-ui/releases/download/v2.26.0/swonal-kiosk-v2.26.0.apk"
                },
                {
                  "name": "swonal-kiosk-delta-from-v2.25.0.bsdiff",
                  "size": 3500000,
                  "browser_download_url": "https://github.com/brombomb/swonal-ui/releases/download/v2.26.0/swonal-kiosk-delta-from-v2.25.0.bsdiff"
                },
                {
                  "name": "swonal-kiosk-delta-from-v2.22.0.bsdiff",
                  "size": 5200000,
                  "browser_download_url": "https://github.com/brombomb/swonal-ui/releases/download/v2.26.0/swonal-kiosk-delta-from-v2.22.0.bsdiff"
                }
              ]
            }
        """.trimIndent()

        val result = AppUpdateManager.parseReleaseUpdate(releaseJson, currentVersion = "2.22.0")
        assertTrue(result is UpdateCheckResult.UpdateAvailable)
        val info = (result as UpdateCheckResult.UpdateAvailable).info
        assertTrue(info.apkDownloadUrl.endsWith("swonal-kiosk-v2.26.0.apk"))
        assertTrue(info.hasDeltaForCurrentVersion)
        assertEquals("swonal-kiosk-delta-from-v2.22.0.bsdiff", info.deltaAssetName)
        assertEquals(5200000L, info.deltaSizeBytes)
    }

    private fun buildBsdiff40Patch(
        newSize: Long,
        controls: List<Triple<Long, Long, Long>>,
        diffData: ByteArray,
        extraData: ByteArray
    ): ByteArray {
        val ctrlRaw = ByteArrayOutputStream()
        val tripleBuf = ByteArray(24)
        for ((addLen, copyLen, seekDelta) in controls) {
            ApkDeltaPatcher.writeOfft(addLen, tripleBuf, 0)
            ApkDeltaPatcher.writeOfft(copyLen, tripleBuf, 8)
            ApkDeltaPatcher.writeOfft(seekDelta, tripleBuf, 16)
            ctrlRaw.write(tripleBuf)
        }

        val ctrlBz2 = bzip2(ctrlRaw.toByteArray())
        val diffBz2 = bzip2(diffData)
        val extraBz2 = bzip2(extraData)

        val header = ByteArray(32)
        "BSDIFF40".toByteArray(Charsets.US_ASCII).copyInto(header, 0)
        ApkDeltaPatcher.writeOfft(ctrlBz2.size.toLong(), header, 8)
        ApkDeltaPatcher.writeOfft(diffBz2.size.toLong(), header, 16)
        ApkDeltaPatcher.writeOfft(newSize, header, 24)

        return ByteArrayOutputStream().apply {
            write(header)
            write(ctrlBz2)
            write(diffBz2)
            write(extraBz2)
        }.toByteArray()
    }

    private fun bzip2(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        BZip2CompressorOutputStream(out).use { bz ->
            bz.write(data)
        }
        return out.toByteArray()
    }
}
