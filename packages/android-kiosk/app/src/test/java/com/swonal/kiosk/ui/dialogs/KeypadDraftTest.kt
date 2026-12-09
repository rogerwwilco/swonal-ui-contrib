package com.swonal.kiosk.ui.dialogs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class KeypadDraftTest {

    private val clear = KeypadDraft.CLEAR
    private val back = KeypadDraft.BACKSPACE
    private val dot = KeypadDraft.DOT

    /**
     * Presses [keys] in order on a keypad that opened on [start], the way [NumericKeypadDialog] does:
     * only the first key may start a new number, and only when [replaceOnFirstKey] is on. Returns the
     * number after each key.
     */
    private fun press(
        start: String,
        vararg keys: String,
        replaceOnFirstKey: Boolean,
        allowDecimal: Boolean = false,
        maxDigits: Int = 5
    ): List<String> {
        var draft = start
        return keys.mapIndexed { i, key ->
            draft = KeypadDraft.next(draft, key, allowDecimal, maxDigits, startNew = replaceOnFirstKey && i == 0)
            draft
        }
    }

    @Test
    fun `off, a digit adds to the value the keypad opened on (the main keypads)`() {
        assertEquals(listOf("35"), press("3", "5", replaceOnFirstKey = false))
        assertEquals(listOf("451", "4513", "45135"), press("45", "1", "3", "5", replaceOnFirstKey = false))
        assertEquals(listOf("42.5"), press("42.", "5", replaceOnFirstKey = false, allowDecimal = true))
    }

    @Test
    fun `on, the first digit starts a new number and later digits add to it`() {
        assertEquals(listOf("5"), press("3", "5", replaceOnFirstKey = true))
        assertEquals(listOf("1", "13", "135"), press("45", "1", "3", "5", replaceOnFirstKey = true))
        assertEquals(listOf("0", "7"), press("12", "0", "7", replaceOnFirstKey = true))
    }

    @Test
    fun `on, a first point starts 0 point in kg`() {
        assertEquals(listOf("0.", "0.5"), press("42.5", dot, "5", replaceOnFirstKey = true, allowDecimal = true))
        // Without decimals the point does nothing, and the next digit still adds
        assertEquals(listOf("12", "125"), press("12", dot, "5", replaceOnFirstKey = true, allowDecimal = false, maxDigits = 3))
    }

    @Test
    fun `on, backspace and Clear edit the shown value and count as the first key`() {
        assertEquals(listOf("4", "45"), press("45", back, "5", replaceOnFirstKey = true))
        assertEquals(listOf("0", "5", "55"), press("45", clear, "5", "5", replaceOnFirstKey = true))
        assertEquals(listOf("42.", "42.3"), press("42.5", back, "3", replaceOnFirstKey = true, allowDecimal = true))
    }

    @Test
    fun `an empty draft (an AUTO step) takes digits either way`() {
        assertEquals(listOf("1", "13"), press("", "1", "3", replaceOnFirstKey = true))
        assertEquals(listOf("1", "13"), press("", "1", "3", replaceOnFirstKey = false))
        assertEquals(listOf("0"), press("", back, replaceOnFirstKey = true))
    }

    @Test
    fun `digit, decimal and length limits hold`() {
        // maxDigits 3 (counts): a fourth digit is ignored
        assertEquals(listOf("1", "12", "123", "123"), press("9", "1", "2", "3", "4", replaceOnFirstKey = true, maxDigits = 3))
        // One decimal digit at most, and a second point is ignored
        assertEquals(listOf("2.", "2.5", "2.5", "2.5"), press("2", dot, "5", "7", dot, replaceOnFirstKey = false, allowDecimal = true))
        // "0" followed by a digit replaces the 0
        assertEquals(listOf("0", "8"), press("5", clear, "8", replaceOnFirstKey = false))
    }
}
