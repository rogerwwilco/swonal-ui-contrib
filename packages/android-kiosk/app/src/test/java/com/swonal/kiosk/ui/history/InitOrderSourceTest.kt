package com.swonal.kiosk.ui.history

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Unit tests can't construct a View (no Robolectric; android.jar's stubs throw), so this guards the
 * source instead. Kotlin runs property initializers and `init` blocks in source order: a property
 * declared with an initializer below an `init` that calls into the class is still unset (null for an
 * object, so writing `refreshDue.value` crashed the Summary) while `init` runs, and is then reset
 * to its initial value, undoing what `init` wrote. PeriodSummaryPanel's `init` calls refresh(), so
 * every property with an initializer in that file is declared above the `init` block.
 */
class InitOrderSourceTest {

    private val dir = File("src/main/java/com/swonal/kiosk/ui/history")

    /** A class member property with an initializer (not a getter-only property). */
    private val initializedProperty =
        Regex("""^    (?:private |internal |protected |public |override |lateinit )*(?:val|var) (\w+)\b(?!.*\bget\(\))[^=]*=""")

    /** "File.kt: name" for each property initialized below its class's first `init` block. */
    private fun violations(file: File): List<String> {
        val out = mutableListOf<String>()
        var seenInit = false
        for (line in file.readLines()) {
            if (line.isNotEmpty() && !line[0].isWhitespace() && !line.startsWith("}")) seenInit = false // a new top-level declaration
            if (line.startsWith("    init {") || line == "    init{") seenInit = true
            val m = initializedProperty.find(line)
            if (seenInit && m != null) out += "${file.name}: ${m.groupValues[1]}"
        }
        return out
    }

    @Test
    fun `the Summary panel declares the state refresh writes before init calls refresh`() {
        val file = File(dir, "PeriodSummaryScreen.kt")
        assertTrue(file.readText().contains("    init {"), "the guard must find the panel's init block")
        assertEquals(emptyList<String>(), violations(file))
    }
}
