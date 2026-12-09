package com.swonal.wear.companion.update

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MobileAppUpdateManagerTest {

    @Test
    fun `parseReleaseUpdate selects mobile apk, matching delta, checksum manifest, and wear apk`() {
        val releaseJson = """
            {
              "tag_name": "v1.12.0",
              "name": "Swonal v1.12.0",
              "published_at": "2026-12-06T22:00:00Z",
              "body": "### Features\n- Added mobile auto-update and delta diffs\n- Added LAN auto-find Tonal",
              "assets": [
                {
                  "name": "swonal-kiosk-v1.12.0.apk",
                  "size": 45000000,
                  "browser_download_url": "https://github.com/brombomb/swonal-ui/releases/download/v1.12.0/swonal-kiosk-v1.12.0.apk"
                },
                {
                  "name": "swonal-wear-v1.12.0.apk",
                  "size": 8000000,
                  "browser_download_url": "https://github.com/brombomb/swonal-ui/releases/download/v1.12.0/swonal-wear-v1.12.0.apk"
                },
                {
                  "name": "swonal-wear-mobile-v1.12.0.apk",
                  "size": 10000000,
                  "browser_download_url": "https://github.com/brombomb/swonal-ui/releases/download/v1.12.0/swonal-wear-mobile-v1.12.0.apk"
                },
                {
                  "name": "swonal-wear-mobile-delta-from-v1.11.0.bsdiff",
                  "size": 1500000,
                  "browser_download_url": "https://github.com/brombomb/swonal-ui/releases/download/v1.12.0/swonal-wear-mobile-delta-from-v1.11.0.bsdiff"
                },
                {
                  "name": "swonal-wear-mobile-checksums.json",
                  "size": 512,
                  "browser_download_url": "https://github.com/brombomb/swonal-ui/releases/download/v1.12.0/swonal-wear-mobile-checksums.json"
                }
              ]
            }
        """.trimIndent()

        val result = MobileAppUpdateManager.parseReleaseUpdate(releaseJson, "1.11.0")
        assertTrue(result is MobileUpdateCheckResult.UpdateAvailable)
        val info = (result as MobileUpdateCheckResult.UpdateAvailable).info
        assertEquals("1.12.0", info.versionName)
        assertEquals("v1.12.0", info.tagName)
        assertTrue(info.hasDeltaForCurrentVersion)
        assertEquals(85, info.deltaSavingsPercent)
        assertEquals("swonal-wear-mobile-delta-from-v1.11.0.bsdiff", info.deltaAssetName)
        assertEquals("swonal-wear-v1.12.0.apk", info.wearApkAssetName)
        assertNotNull(info.checksumManifestUrl)
        assertEquals(2, info.changelogBullets.size)
    }

    @Test
    fun `parseReleaseUpdate reports up to date when version is same or older`() {
        val releaseJson = """{"tag_name": "v1.11.0", "assets": []}"""
        val same = MobileAppUpdateManager.parseReleaseUpdate(releaseJson, "1.11.0")
        assertTrue(same is MobileUpdateCheckResult.UpToDate)
    }

    @Test
    fun `parseWearReleaseAsset selects wear apk and not mobile apk`() {
        val releaseJson = """
            {
              "tag_name": "v1.12.0",
              "assets": [
                {
                  "name": "swonal-wear-mobile-v1.12.0.apk",
                  "size": 10000000,
                  "browser_download_url": "https://github.com/brombomb/swonal-ui/releases/download/v1.12.0/swonal-wear-mobile-v1.12.0.apk"
                },
                {
                  "name": "swonal-wear-v1.12.0.apk",
                  "size": 7500000,
                  "browser_download_url": "https://github.com/brombomb/swonal-ui/releases/download/v1.12.0/swonal-wear-v1.12.0.apk"
                }
              ]
            }
        """.trimIndent()

        val asset = MobileAppUpdateManager.parseWearReleaseAsset(releaseJson, matchedExactVersion = true)
        assertNotNull(asset)
        assertEquals("swonal-wear-v1.12.0.apk", asset!!.assetName)
        assertEquals("1.12.0", asset.versionName)
        assertTrue(asset.matchedExactVersion)
    }

    @Test
    fun `parseChecksumManifest reads mobile delta and wear sha256 fields`() {
        val manifestJson = """
            {
              "fullSha256": "aaaa",
              "fullSizeBytes": 10000,
              "patchFromVersion": "1.11.0",
              "patchFromSha256": "bbbb",
              "patchAssetName": "swonal-wear-mobile-delta-from-v1.11.0.bsdiff",
              "patchSha256": "cccc",
              "patchSizeBytes": 1500,
              "wearAssetName": "swonal-wear-v1.12.0.apk",
              "wearSha256": "dddd",
              "wearSizeBytes": 7500
            }
        """.trimIndent()

        val parsed = MobileAppUpdateManager.parseChecksumManifest(manifestJson)
        assertNotNull(parsed)
        assertEquals("aaaa", parsed!!.fullSha256)
        assertEquals("cccc", parsed.patchSha256)
        assertEquals("dddd", parsed.wearSha256)
        assertEquals("swonal-wear-v1.12.0.apk", parsed.wearAssetName)
    }

    @Test
    fun `download url allowlist blocks non-github and http hosts`() {
        assertTrue(MobileAppUpdateManager.isAllowedDownloadUrl("https://github.com/brombomb/swonal-ui/releases/download/v1.12.0/swonal-wear-mobile-v1.12.0.apk"))
        assertTrue(MobileAppUpdateManager.isAllowedDownloadUrl("https://objects.githubusercontent.com/some/path"))
        assertFalse(MobileAppUpdateManager.isAllowedDownloadUrl("http://github.com/brombomb/swonal-ui/releases/download/v1.12.0/a.apk"))
        assertFalse(MobileAppUpdateManager.isAllowedDownloadUrl("https://evil.example.com/swonal.apk"))
        assertNull(MobileAppUpdateManager.parseWearReleaseAsset("""{"tag_name":"v1.0.0","assets":[{"name":"swonal-wear-v1.0.0.apk","browser_download_url":"https://evil.example.com/a.apk"}]}""", true))
    }
}
