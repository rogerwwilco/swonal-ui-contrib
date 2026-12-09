package com.swonal.kiosk.net

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Path
import java.util.zip.GZIPOutputStream

class DaemonBundleInstallerTest {

    @Test
    fun `normalizeAllowedEntryPath accepts daemon code files and rejects traversal or config`() {
        assertEquals("src/main.py", DaemonBundleInstaller.normalizeAllowedEntryPath("./src/main.py"))
        assertEquals("src/motor_bridge.py", DaemonBundleInstaller.normalizeAllowedEntryPath("src/motor_bridge.py"))
        assertEquals("swolectl/messages.py", DaemonBundleInstaller.normalizeAllowedEntryPath("swolectl/messages.py"))
        assertEquals("start-daemon.sh", DaemonBundleInstaller.normalizeAllowedEntryPath("./start-daemon.sh"))
        assertEquals("supervise-daemon.sh", DaemonBundleInstaller.normalizeAllowedEntryPath("supervise-daemon.sh"))

        assertNull(DaemonBundleInstaller.normalizeAllowedEntryPath("config.yaml"))
        assertNull(DaemonBundleInstaller.normalizeAllowedEntryPath("../etc/passwd"))
        assertNull(DaemonBundleInstaller.normalizeAllowedEntryPath("/etc/passwd"))
        assertNull(DaemonBundleInstaller.normalizeAllowedEntryPath("src/../../evil.py"))
        assertNull(DaemonBundleInstaller.normalizeAllowedEntryPath("random.txt"))
    }

    @Test
    fun `extractTarGz extracts only allowed daemon files and skips disallowed entries`(@TempDir tmpDir: Path) {
        val tarGz = tmpDir.resolve("swonal-tonal-daemon.tar.gz").toFile()
        val stageDir = tmpDir.resolve("stage").toFile()

        writeSimpleTarGz(
            tarGz,
            listOf(
                "src/main.py" to "print('ok')\n".toByteArray(),
                "src/motor_bridge.py" to "VALID_PROFILES = {'bell_eccentric'}\n".toByteArray(),
                "config.yaml" to "secret: should-not-extract\n".toByteArray(),
                "../escape.txt" to "nope".toByteArray()
            )
        )

        val count = DaemonBundleInstaller.extractTarGz(tarGz, stageDir)
        assertEquals(2, count)
        assertTrue(File(stageDir, "src/main.py").isFile)
        assertTrue(File(stageDir, "src/motor_bridge.py").isFile)
        assertFalse(File(stageDir, "config.yaml").exists())
        assertFalse(File(tmpDir.toFile(), "escape.txt").exists())
    }

    @Test
    fun `parseReleaseUpdate detects tonal-daemon bundle asset alongside APK`() {
        val raw = """
            {
              "tag_name": "v2.28.0",
              "name": "v2.28.0",
              "body": "- Syncs tonal-daemon",
              "published_at": "2026-12-08T00:00:00Z",
              "assets": [
                {
                  "name": "swonal-kiosk-v2.28.0.apk",
                  "size": 200000000,
                  "browser_download_url": "https://github.com/brombomb/swonal-ui/releases/download/v2.28.0/swonal-kiosk-v2.28.0.apk"
                },
                {
                  "name": "swonal-tonal-daemon.tar.gz",
                  "size": 98304,
                  "browser_download_url": "https://github.com/brombomb/swonal-ui/releases/download/v2.28.0/swonal-tonal-daemon.tar.gz"
                }
              ]
            }
        """.trimIndent()

        val result = AppUpdateManager.parseReleaseUpdate(raw, "2.27.0")
        assertTrue(result is UpdateCheckResult.UpdateAvailable)
        val info = (result as UpdateCheckResult.UpdateAvailable).info
        assertNotNull(info.daemonDownloadUrl)
        assertTrue(info.daemonDownloadUrl!!.endsWith("/swonal-tonal-daemon.tar.gz"))
        assertEquals(98304L, info.daemonSizeBytes)
    }

    private fun writeSimpleTarGz(dest: File, entries: List<Pair<String, ByteArray>>) {
        val tarBytes = ByteArrayOutputStream()
        for ((name, data) in entries) {
            val header = ByteArray(512)
            val nameBytes = name.toByteArray(Charsets.UTF_8)
            System.arraycopy(nameBytes, 0, header, 0, nameBytes.size)
            writeOctal(header, 100, 8, 0b110100100L) // 0644
            writeOctal(header, 108, 8, 0L)
            writeOctal(header, 116, 8, 0L)
            writeOctal(header, 124, 12, data.size.toLong())
            writeOctal(header, 136, 12, 0L)
            for (i in 148 until 156) header[i] = ' '.code.toByte()
            header[156] = '0'.code.toByte()
            val ustar = "ustar\u000000".toByteArray(Charsets.US_ASCII)
            System.arraycopy(ustar, 0, header, 257, ustar.size)
            var sum = 0
            for (b in header) sum += (b.toInt() and 0xFF)
            writeOctal(header, 148, 7, sum.toLong())
            header[155] = ' '.code.toByte()

            tarBytes.write(header)
            tarBytes.write(data)
            val pad = (512 - (data.size % 512)) % 512
            if (pad > 0) tarBytes.write(ByteArray(pad))
        }
        tarBytes.write(ByteArray(1024)) // EOF blocks
        GZIPOutputStream(FileOutputStream(dest)).use { gz ->
            gz.write(tarBytes.toByteArray())
        }
    }

    private fun writeOctal(buf: ByteArray, offset: Int, len: Int, value: Long) {
        val oct = java.lang.Long.toOctalString(value).padStart(len - 1, '0')
        val bytes = oct.toByteArray(Charsets.US_ASCII)
        System.arraycopy(bytes, 0, buf, offset, bytes.size.coerceAtMost(len - 1))
        buf[offset + len - 1] = 0
    }
}
