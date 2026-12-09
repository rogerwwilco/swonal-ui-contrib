package com.swonal.kiosk.net

import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Locale

/**
 * Memory-bounded, Android 6.0 (API 23) compatible `BSDIFF40` binary delta patcher (`bspatch`).
 *
 * Reconstructs the exact byte-for-byte signed target APK from the currently installed base APK
 * (`context.applicationInfo.sourceDir`) and a small `.bsdiff` patch. Preserving exact bytes keeps
 * APK v1/v2/v3 signatures valid and enables exact SHA-256 verification before installation.
 *
 * Unlike naive implementations that buffer both APKs in heap (~500 MB), this streams via
 * [RandomAccessFile] and fixed 64 KB buffers (< 15 MB peak heap on 2 GB RAM Tonal V1 hardware).
 */
object ApkDeltaPatcher {

    private val BSDIFF_MAGIC = byteArrayOf(
        'B'.code.toByte(),
        'S'.code.toByte(),
        'D'.code.toByte(),
        'I'.code.toByte(),
        'F'.code.toByte(),
        'F'.code.toByte(),
        '4'.code.toByte(),
        '0'.code.toByte()
    )

    private const val HEADER_SIZE = 32L
    private const val BUFFER_SIZE = 64 * 1024
    private const val MAX_OUTPUT_BYTES = 1024L * 1024L * 1024L // 1 GiB sanity cap

    /**
     * Apply a `BSDIFF40` [patchFile] against [baseFile] and write the reconstructed target to
     * [outputFile].
     *
     * @param baseFile Currently installed base APK (read-only).
     * @param patchFile Downloaded `BSDIFF40` delta patch file.
     * @param outputFile Destination file for the reconstructed APK (overwritten).
     * @param onProgress Optional callback invoked with `(percent 0..100)` as output bytes are written.
     * @return Lowercase hex SHA-256 digest of the reconstructed [outputFile].
     * @throws IOException if the patch is malformed, truncated, corrupt, or I/O fails.
     */
    @Throws(IOException::class)
    fun applyPatch(
        baseFile: File,
        patchFile: File,
        outputFile: File,
        onProgress: ((percent: Int) -> Unit)? = null
    ): String {
        if (!baseFile.isFile || !baseFile.canRead()) {
            throw IOException("Base APK is missing or unreadable: ${baseFile.absolutePath}")
        }
        if (!patchFile.isFile || !patchFile.canRead()) {
            throw IOException("Delta patch file is missing or unreadable: ${patchFile.absolutePath}")
        }

        val patchSize = patchFile.length()
        if (patchSize < HEADER_SIZE) {
            throw IOException("Delta patch is truncated (size=$patchSize < $HEADER_SIZE)")
        }

        val header = ByteArray(HEADER_SIZE.toInt())
        FileInputStream(patchFile).use { fis ->
            readFully(fis, header, 0, header.size, "BSDIFF40 header")
        }

        for (i in BSDIFF_MAGIC.indices) {
            if (header[i] != BSDIFF_MAGIC[i]) {
                throw IOException("Invalid delta patch magic (expected BSDIFF40)")
            }
        }

        val ctrlLen = readOfft(header, 8)
        val diffLen = readOfft(header, 16)
        val newSize = readOfft(header, 24)

        if (ctrlLen < 0L || diffLen < 0L || newSize < 0L) {
            throw IOException("Corrupt BSDIFF40 header: negative section length")
        }
        if (newSize > MAX_OUTPUT_BYTES) {
            throw IOException("Corrupt BSDIFF40 header: output size $newSize exceeds limit")
        }
        val diffStart = HEADER_SIZE + ctrlLen
        val extraStart = diffStart + diffLen
        if (diffStart < HEADER_SIZE || extraStart < diffStart || extraStart > patchSize) {
            throw IOException(
                "Corrupt BSDIFF40 header: sections exceed patch length ($extraStart > $patchSize)"
            )
        }
        val extraLen = patchSize - extraStart

        val oldSize = baseFile.length()
        val digest = MessageDigest.getInstance("SHA-256")

        RandomAccessFile(baseFile, "r").use { oldRaf ->
            openBzip2Section(patchFile, HEADER_SIZE, ctrlLen).use { ctrlStream ->
                openBzip2Section(patchFile, diffStart, diffLen).use { diffStream ->
                    openBzip2Section(patchFile, extraStart, extraLen).use { extraStream ->
                        BufferedOutputStream(FileOutputStream(outputFile), BUFFER_SIZE).use { outStream ->
                            val ctrlBuf = ByteArray(24)
                            val diffBuf = ByteArray(BUFFER_SIZE)
                            val oldBuf = ByteArray(BUFFER_SIZE)
                            val extraBuf = ByteArray(BUFFER_SIZE)

                            var oldPos = 0L
                            var newPos = 0L
                            var lastReportedPct = -1

                            while (newPos < newSize) {
                                readFully(ctrlStream, ctrlBuf, 0, 24, "BSDIFF40 control block")
                                val addLen = readOfft(ctrlBuf, 0)
                                val copyLen = readOfft(ctrlBuf, 8)
                                val seekDelta = readOfft(ctrlBuf, 16)

                                if (addLen < 0L || copyLen < 0L) {
                                    throw IOException("Corrupt BSDIFF40 control block: negative length")
                                }
                                if (addLen > newSize - newPos) {
                                    throw IOException("Corrupt BSDIFF40 control block: addLen exceeds newSize")
                                }

                                // 1. Add diff bytes to corresponding bytes from oldFile
                                var addRemaining = addLen
                                while (addRemaining > 0L) {
                                    val chunk = minOf(addRemaining, BUFFER_SIZE.toLong()).toInt()
                                    readFully(diffStream, diffBuf, 0, chunk, "BSDIFF40 diff stream")

                                    if (oldPos < oldSize) {
                                        val chunkEnd = if (oldPos > Long.MAX_VALUE - chunk) Long.MAX_VALUE else oldPos + chunk
                                        val overlapStart = maxOf(0L, oldPos)
                                        val overlapEnd = minOf(oldSize, chunkEnd)
                                        if (overlapStart < overlapEnd) {
                                            val overlapLen = (overlapEnd - overlapStart).toInt()
                                            val bufOffset = (overlapStart - oldPos).toInt()
                                            oldRaf.seek(overlapStart)
                                            oldRaf.readFully(oldBuf, 0, overlapLen)
                                            for (i in 0 until overlapLen) {
                                                val idx = bufOffset + i
                                                diffBuf[idx] = ((diffBuf[idx].toInt() + oldBuf[i].toInt()) and 0xFF).toByte()
                                            }
                                        }
                                    }

                                    outStream.write(diffBuf, 0, chunk)
                                    digest.update(diffBuf, 0, chunk)
                                    newPos += chunk
                                    oldPos += chunk
                                    addRemaining -= chunk

                                    lastReportedPct = reportProgress(newPos, newSize, lastReportedPct, onProgress)
                                }

                                // 2. Copy literal bytes from extra stream
                                if (copyLen > newSize - newPos) {
                                    throw IOException("Corrupt BSDIFF40 control block: copyLen exceeds newSize")
                                }
                                var copyRemaining = copyLen
                                while (copyRemaining > 0L) {
                                    val chunk = minOf(copyRemaining, BUFFER_SIZE.toLong()).toInt()
                                    readFully(extraStream, extraBuf, 0, chunk, "BSDIFF40 extra stream")
                                    outStream.write(extraBuf, 0, chunk)
                                    digest.update(extraBuf, 0, chunk)
                                    newPos += chunk
                                    copyRemaining -= chunk

                                    lastReportedPct = reportProgress(newPos, newSize, lastReportedPct, onProgress)
                                }

                                // 3. Adjust oldFile position
                                oldPos += seekDelta
                            }

                            // Read past the end of each BZip2 stream so the decoder verifies the
                            // final block CRC and stream footer rather than silently accepting
                            // truncated or corrupted trailers.
                            for (stream in listOf(ctrlStream, diffStream, extraStream)) {
                                if (stream.read() != -1) {
                                    throw IOException("BSDIFF40 section did not end cleanly")
                                }
                            }

                            outStream.flush()
                            if (lastReportedPct < 100) {
                                onProgress?.invoke(100)
                            }
                        }
                    }
                }
            }
        }

        if (outputFile.length() != newSize) {
            throw IOException("Reconstructed APK size mismatch (${outputFile.length()} != $newSize)")
        }
        return toHex(digest.digest())
    }

    /**
     * Compute lowercase hex SHA-256 digest of [file] using a bounded 64 KB buffer.
     */
    @Throws(IOException::class)
    fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(BUFFER_SIZE)
        FileInputStream(file).use { fis ->
            while (true) {
                val n = fis.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return toHex(digest.digest())
    }

    /**
     * Decode bsdiff's 64-bit sign-magnitude little-endian integer (`offtin`).
     */
    internal fun readOfft(buf: ByteArray, offset: Int): Long {
        var y = (buf[offset + 7].toLong() and 0x7FL)
        y = (y shl 8) or (buf[offset + 6].toLong() and 0xFFL)
        y = (y shl 8) or (buf[offset + 5].toLong() and 0xFFL)
        y = (y shl 8) or (buf[offset + 4].toLong() and 0xFFL)
        y = (y shl 8) or (buf[offset + 3].toLong() and 0xFFL)
        y = (y shl 8) or (buf[offset + 2].toLong() and 0xFFL)
        y = (y shl 8) or (buf[offset + 1].toLong() and 0xFFL)
        y = (y shl 8) or (buf[offset].toLong() and 0xFFL)
        return if ((buf[offset + 7].toInt() and 0x80) != 0) -y else y
    }

    /**
     * Encode a 64-bit integer into bsdiff's sign-magnitude little-endian format (`offtout`).
     */
    internal fun writeOfft(value: Long, buf: ByteArray, offset: Int) {
        var y = if (value < 0L) -value else value
        for (i in 0..6) {
            buf[offset + i] = (y and 0xFFL).toByte()
            y = y ushr 8
        }
        var last = (y and 0x7FL).toInt()
        if (value < 0L) {
            last = last or 0x80
        }
        buf[offset + 7] = last.toByte()
    }

    private fun reportProgress(
        newPos: Long,
        newSize: Long,
        lastReportedPct: Int,
        onProgress: ((Int) -> Unit)?
    ): Int {
        if (onProgress == null || newSize <= 0L) return lastReportedPct
        val pct = ((newPos * 100L) / newSize).toInt().coerceIn(0, 100)
        if (pct != lastReportedPct) {
            onProgress(pct)
            return pct
        }
        return lastReportedPct
    }

    @Throws(IOException::class)
    private fun openBzip2Section(file: File, start: Long, length: Long): BZip2CompressorInputStream {
        val slice = FileSliceInputStream(file, start, length)
        return try {
            BZip2CompressorInputStream(BufferedInputStream(slice, BUFFER_SIZE))
        } catch (e: Throwable) {
            runCatching { slice.close() }
            throw e
        }
    }

    @Throws(IOException::class)
    private fun readFully(
        input: InputStream,
        buf: ByteArray,
        offset: Int,
        length: Int,
        label: String
    ) {
        var read = 0
        while (read < length) {
            val n = input.read(buf, offset + read, length - read)
            if (n < 0) {
                throw EOFException("Unexpected EOF while reading $label ($read / $length bytes)")
            }
            read += n
        }
    }

    private fun toHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            sb.append(String.format(Locale.US, "%02x", b.toInt() and 0xFF))
        }
        return sb.toString()
    }

    /**
     * Bounded [InputStream] over a slice `[startOffset, startOffset + length)` of a file.
     * Avoids loading any section of the patch file into memory at once.
     */
    private class FileSliceInputStream(
        file: File,
        startOffset: Long,
        length: Long
    ) : InputStream() {
        private val raf = RandomAccessFile(file, "r")
        private var remaining = length

        init {
            try {
                raf.seek(startOffset)
            } catch (e: IOException) {
                runCatching { raf.close() }
                throw e
            }
        }

        override fun read(): Int {
            if (remaining <= 0L) return -1
            val b = raf.read()
            if (b >= 0) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0L) return -1
            val toRead = minOf(len.toLong(), remaining).toInt()
            val n = raf.read(b, off, toRead)
            if (n > 0) remaining -= n
            return n
        }

        override fun close() {
            raf.close()
        }
    }
}
