package com.swonal.kiosk.agent

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class SentenceChunkerTest {

    @Test
    fun `emits sentences on punctuation followed by whitespace and flushes remainder`() {
        val chunker = SentenceChunker()
        assertEquals(emptyList<String>(), chunker.append("Nice set"))
        assertEquals(emptyList<String>(), chunker.append("!"))
        assertEquals(listOf("Nice set!"), chunker.append(" Try adding "))
        assertEquals(listOf("Try adding 5.5 lb next round."), chunker.append("5.5 lb next round. Keep"))
        assertEquals(emptyList<String>(), chunker.append(" breathing."))
        assertEquals("Keep breathing.", chunker.flush())
        assertNull(chunker.flush())
    }

    @Test
    fun `splits on newlines and caps overly long unpunctuated streams`() {
        val chunker = SentenceChunker(maxBufferChars = 30)
        val out1 = chunker.append("Line one\nLine two ")
        assertEquals(listOf("Line one"), out1)

        val out2 = chunker.append("with several extra words to exceed thirty chars")
        assertEquals(1, out2.size)
        assertEquals("Line two with several extra", out2[0])
        assertEquals("words to exceed thirty chars", chunker.flush())
    }
}
