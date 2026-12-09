package com.swonal.kiosk.ui.dialogs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Unit tests can't show a dialog, so these guard the source: where the awards card sits in the summary,
 * that it loads off the main thread in the view's scope, and only shows
 * once there is something to show.
 */
class AwardsSummaryCardSourceTest {

    private fun source(name: String) =
        File("src/main/java/com/swonal/kiosk/ui/dialogs/$name").readText().replace("\r\n", "\n")

    private val dialog = source("PostWorkoutSummaryDialog.kt")
    private val card = source("AwardsSummaryCard.kt")

    private fun indexOf(src: String, needle: String): Int =
        src.indexOf(needle).also { assertTrue(it >= 0, "missing: $needle") }

    @Test
    fun `the card goes right after the PR card block, before the heart-rate card`() {
        // Order: PR, Awards, heart rate.
        val placement = Regex(
            """content\.addView\(prCard\)\n[ \t]*\}\n[ \t]*AwardsSummaryCard\.attach\(this, content, session, repo, p\)\n\n[ \t]*session\.heartRateSummary\?\.let"""
        )
        assertTrue(placement.containsMatchIn(dialog), "AwardsSummaryCard.attach must follow the PR card block directly")
        assertEquals(1, Regex("""AwardsSummaryCard\.attach\(""").findAll(dialog).count(), "the dialog attaches the card once")
    }

    @Test
    fun `the placeholder is added hidden`() {
        assertTrue(Regex("""val card = LinearLayout\([^)]*\)\.apply \{[^}]*visibility = View\.GONE[^}]*\}\s*content\.addView\(card\)""")
            .containsMatchIn(card), "the placeholder must be GONE when it is added")
    }

    @Test
    fun `the read runs on IO, time-limited, in the dialog's view scope, and is re-checked before showing`() {
        assertTrue(card.contains("fragment.viewLifecycleOwner.lifecycleScope.launch("))
        assertTrue(Regex("""awardsCardContent\(\s*LOAD_TIMEOUT_MS,""").containsMatchIn(card))
        assertTrue(Regex("""withContext\(Dispatchers\.IO\)\s*\{\s*db\.awardsEarnedInWorkout\(""").containsMatchIn(card),
            "the read must run inside withContext(Dispatchers.IO)")
        assertTrue(Regex("""stillWanted = \{[^}]*fragment\.isAdded[^}]*fragment\.view != null""")
            .containsMatchIn(card), "the view must be re-checked once the read is done")
        assertFalse(card.contains("GlobalScope"))
    }

    @Test
    fun `the load is posted to Main, so it never runs inline in onCreateView before the view is set`() {
        // The scope's default Main.immediate would start the load inside onCreateView; a read that finished
        // before withContext suspended would then reach `fragment.view != null` while the view is still null.
        assertEquals(1, Regex("""lifecycleScope\.launch\b""").findAll(card).count(), "the card launches one load")
        assertTrue(card.contains("fragment.viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Main) {"),
            "the load must be launched with Dispatchers.Main")
        assertFalse(card.contains("Main.immediate)"), "Main.immediate would run the load inline")
    }

    @Test
    fun `the card is made visible once, only when there is something to show`() {
        val visible = Regex("""View\.VISIBLE""").findAll(card).map { it.range.first }.toList()
        assertEquals(1, visible.size, "the card is made visible in one place")
        assertTrue(indexOf(card, "if (sections.isEmpty()) return@launch") < visible.single())
    }
}
