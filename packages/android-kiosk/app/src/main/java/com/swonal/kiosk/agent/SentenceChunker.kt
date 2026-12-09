package com.swonal.kiosk.agent

/**
 * Buffers streamed text deltas from an agent turn into natural spoken sentence chunks so TTS can
 * start speaking immediately without waiting for the entire response to finish.
 */
class SentenceChunker(private val maxBufferChars: Int = 180) {
    private val buffer = StringBuilder()

    fun append(delta: String): List<String> {
        if (delta.isEmpty()) return emptyList()
        buffer.append(delta)
        val emitted = mutableListOf<String>()

        while (true) {
            val boundary = findBoundaryIndex(buffer)
            if (boundary >= 0) {
                val chunk = buffer.substring(0, boundary + 1).trim()
                buffer.delete(0, boundary + 1)
                if (chunk.isNotEmpty()) {
                    emitted.add(chunk)
                }
                continue
            }
            if (buffer.length >= maxBufferChars) {
                val splitAt = findSoftSplitIndex(buffer, maxBufferChars)
                val chunk = buffer.substring(0, splitAt).trim()
                buffer.delete(0, splitAt)
                if (chunk.isNotEmpty()) {
                    emitted.add(chunk)
                }
                continue
            }
            break
        }
        return emitted
    }

    fun flush(): String? {
        val rem = buffer.toString().trim()
        buffer.setLength(0)
        return rem.takeIf { it.isNotEmpty() }
    }

    fun clear() {
        buffer.setLength(0)
    }

    private fun findBoundaryIndex(sb: CharSequence): Int {
        for (i in 0 until sb.length) {
            val ch = sb[i]
            if (ch == '\n') return i
            if (ch == '.' || ch == '!' || ch == '?') {
                // Only split when followed by whitespace or end-of-chunk (Wait for next char on decimals/URLs)
                if (i + 1 < sb.length && sb[i + 1].isWhitespace()) {
                    return i
                }
            }
        }
        return -1
    }

    private fun findSoftSplitIndex(sb: CharSequence, limit: Int): Int {
        val upper = limit.coerceAtMost(sb.length)
        for (i in (upper - 1) downTo 1) {
            if (sb[i].isWhitespace()) return i + 1
        }
        return upper
    }
}
