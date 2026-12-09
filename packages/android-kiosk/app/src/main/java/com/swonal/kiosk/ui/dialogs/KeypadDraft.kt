package com.swonal.kiosk.ui.dialogs

/** What a key does to [NumericKeypadDialog]'s typed number (no Android types, so it is JVM-tested). */
internal object KeypadDraft {
    /** Sets the number to 0. */
    const val CLEAR = "Clear"

    /** Removes the last character (0 when one is left). */
    const val BACKSPACE = "⌫"

    /** Decimal point, on keypads that allow one decimal digit. */
    const val DOT = "."

    /**
     * The number after [key] is pressed on [draft]. [startNew]: this is the first key on a keypad that
     * opened showing a value, and a digit (or, with [allowDecimal], a [DOT]) starts a new number
     * instead of adding to it; [CLEAR] and [BACKSPACE] act on the shown value as usual.
     */
    fun next(draft: String, key: String, allowDecimal: Boolean, maxDigits: Int, startNew: Boolean): String {
        val startsNumber = key.singleOrNull()?.isDigit() == true || (key == DOT && allowDecimal)
        val text = if (startNew && startsNumber) "0" else draft
        return when (key) {
            CLEAR -> "0"
            BACKSPACE -> if (text.length <= 1) "0" else text.dropLast(1)
            DOT -> {
                if (!allowDecimal || text.contains('.')) text
                else if (text.length < maxDigits - 1) "$text." else text
            }
            else -> {
                val dotIdx = text.indexOf('.')
                when {
                    dotIdx >= 0 && text.length - dotIdx > 1 -> text // max 1 decimal digit
                    text == "0" -> key
                    text.length < maxDigits -> text + key
                    else -> text
                }
            }
        }
    }
}
