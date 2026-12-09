package com.swonal.wear.shared

import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Path

class ApkDeltaPatcherTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `applyPatch reconstructs target bytes and returns matching SHA-256`() {
        val baseBytes = "PK\u0003\u0004swonal-mobile-v1.0.0-payload-0123456789".toByteArray()
        val targetBytes = "PK\u0003\u0004swonal-mobile-v1.1.0-payload-0123456789-extra!".toByteArray()

        val baseFile = tempDir.resolve("base.apk").toFile().apply { writeBytes(baseBytes) }
        val targetFile = tempDir.resolve("target.apk").toFile().apply { writeBytes(targetBytes) }
        val patchFile = tempDir.resolve("delta.bsdiff").toFile().apply {
            writeBytes(buildSyntheticPatch(baseBytes, targetBytes))
        }
        val outFile = tempDir.resolve("reconstructed.apk").toFile()

        val progressValues = mutableListOf<Int>()
        val sha = ApkDeltaPatcher.applyPatch(baseFile, patchFile, outFile) { pct ->
            progressValues += pct
        }

        assertArrayEquals(targetBytes, outFile.readBytes())
        assertEquals(ApkDeltaPatcher.computeSha256(targetFile), sha)
        assertTrue(progressValues.contains(100))
    }

    @Test
    fun `applyPatch rejects invalid BSDIFF40 magic`() {
        val baseFile = tempDir.resolve("base.apk").toFile().apply { writeBytes(ByteArray(64)) }
        val badPatch = tempDir.resolve("bad.bsdiff").toFile().apply { writeBytes("NOTADIFF".repeat(8).toByteArray()) }
        val outFile = tempDir.resolve("out.apk").toFile()

        assertThrows(IOException::class.java) {
            ApkDeltaPatcher.applyPatch(baseFile, badPatch, outFile)
        }
    }

    @Test
    fun `offt roundtrip handles positive zero and negative values`() {
        val buf = ByteArray(8)
        for (value in listOf(0L, 1L, 4096L, 123456789L, -1L, -4096L, -987654321L)) {
            ApkDeltaPatcher.writeOfft(value, buf, 0)
            assertEquals(value, ApkDeltaPatcher.readOfft(buf, 0))
        }
    }

    private fun buildSyntheticPatch(oldBytes: ByteArray, newBytes: ByteArray): ByteArray {
        val commonLen = minOf(oldBytes.size, newBytes.size)
        val extraLen = newBytes.size - commonLen

        val ctrlRaw = ByteArray(24)
        ApkDeltaPatcher.writeOfft(commonLen.toLong(), ctrlRaw, 0)
        ApkDeltaPatcher.writeOfft(extraLen.toLong(), ctrlRaw, 8)
        ApkDeltaPatcher.writeOfft(0L, ctrlRaw, 16)

        val diffRaw = ByteArray(commonLen) { i ->
            ((newBytes[i].toInt() - oldBytes[i].toInt()) and 0xFF).toByte()
        }
        val extraRaw = newBytes.copyOfRange(commonLen, newBytes.size)

        val ctrlBz2 = bzip2(ctrlRaw)
        val diffBz2 = bzip2(diffRaw)
        val extraBz2 = bzip2(extraRaw)

        val header = ByteArray(32)
        "BSDIFF40".toByteArray().copyInto(header, 0)
        ApkDeltaPatcher.writeOfft(ctrlBz2.size.toLong(), header, 8)
        ApkDeltaPatcher.writeOfft(diffBz2.size.toLong(), header, 16)
        ApkDeltaPatcher.writeOfft(newBytes.size.toLong(), header, 24)

        return ByteArrayOutputStream().apply {
            write(header)
            write(ctrlBz2)
            write(diffBz2)
            write(extraBz2)
        }.toByteArray()
    }

    private fun bzip2(data: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream()
        BZip2CompressorOutputStream(baos).use { it.write(data) }
        return baos.toByteArray()
    }
}
