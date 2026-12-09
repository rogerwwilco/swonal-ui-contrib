package com.swonal.kiosk.ui.history

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Unit tests can't run History's views, so this guards the calendar medals' wiring in the source:
 * CalendarTab only has hook lines, the award read runs off the main thread after the grid's own
 * token check and drops stale results, colors come from the theme layer, and TalkBack hears the award count.
 */
class CalendarAwardMedalsSourceTest {

    // Line endings normalized: Windows checkouts use CRLF.
    private fun source(name: String): String =
        File("src/main/java/com/swonal/kiosk/ui/history/$name").readText().replace("\r\n", "\n")

    private val tab by lazy { source("CalendarTab.kt") }
    private val medals by lazy { source("CalendarAwardMedals.kt") }
    private val marks by lazy { source("CalendarAwardMarks.kt") }

    @Test
    fun `CalendarTab has only the hook lines`() {
        assertEquals(1, Regex("""CalendarAwardCache\(\)""").findAll(tab).count())
        assertTrue(tab.contains("private val medals = CalendarAwardMedals(host, lifterId, tz, weekStart, awardCache) { root.parent != null }\n"))
        assertTrue(
            Regex("""grid\.removeAllViews\(\)\n\s*medals\.forgetCells\(\)\n""").containsMatchIn(tab),
            "renderGrid forgets the old cells before building new ones"
        )
        assertTrue(
            Regex("""medals\.attach\(label, dayKey, todayKey, hasWorkout = day != null\)\n\s*return label\n""").containsMatchIn(tab),
            "dayCell registers the finished cell"
        )
        assertEquals(3, Regex("""\bmedals\.""").findAll(tab).count(), "only attach, forgetCells and refresh")
        for (logic in listOf("awardsFor", "ic_award_medal", "AwardColors", "spokenSuffix", "LayerDrawable")) {
            assertFalse(tab.contains(logic), "medal logic stays out of CalendarTab: found $logic")
        }
    }

    @Test
    fun `the award read runs after the grid's token check, off the main thread, and drops stale results`() {
        assertTrue(
            Regex(
                """if \(token != loadToken \|\| root\.parent == null\) return@launch\n\s*renderGrid\(month, shownMonth, now\)\n\s*if \(month != null\) medals\.refresh\(now\)\n"""
            ).containsMatchIn(tab),
            "medals refresh only for a grid that rendered a month, right after it"
        )
        assertEquals(1, Regex("""\bawardsFor\(""").findAll(medals).count(), "one read site")
        assertTrue(medals.contains("withContext(Dispatchers.IO) { db.awardsFor(lifterId, nowMs, tz)?.let { CalendarAwardMarks.byDay(it, tz) } }"))
        assertTrue(medals.contains("host.scope.launch {"), "the read runs in the page's scope")
        assertTrue(Regex("""catch \(e: CancellationException\) \{\n\s*throw e""").containsMatchIn(medals), "cancellation is rethrown")
        assertTrue(
            medals.contains("if (read == null || key != wantedKey || nowMs != readAtMs || !isShown()) return@launch"),
            "only the latest read lands: same key and same read time"
        )
        assertTrue(
            Regex(
                """if \(key != wantedKey \|\| CalendarAwardMarks\.isExpired\(readAtMs, nowMs\)\) \{\n\s*wantedKey = key\n""" +
                    """\s*val cached = cache\.entryFor\(key, nowMs\)\n\s*marks = cached\?\.marks\n""" +
                    """\s*readAtMs = cached\?\.readAtMs \?: nowMs\n\s*if \(cached == null\) read\(key, nowMs\)\n"""
            ).containsMatchIn(medals),
            "a read starts only for a new key or expired marks, without an unexpired cached result"
        )
        assertTrue(medals.contains("cache.store(key, nowMs, read)"), "the cache keeps the read's own now")
    }

    @Test
    fun `no hardcoded colors`() {
        for ((name, text) in listOf("CalendarAwardMedals.kt" to medals, "CalendarAwardMarks.kt" to marks)) {
            for (pattern in listOf("""0x[0-9A-Fa-f]{6,8}""", """#[0-9A-Fa-f]{6,8}\b""", """Color\.(rgb|argb|parseColor|[A-Z]{3,})""")) {
                assertFalse(Regex(pattern).containsMatchIn(text), "$name must take colors from the theme: $pattern")
            }
        }
        assertTrue(medals.contains("val gold = AwardColors.goldInk(p.isDark)"))
        assertTrue(medals.contains("medal.setTint(gold)"))
        assertTrue(medals.contains("medal.setTintMode(PorterDuff.Mode.MULTIPLY)"))
        assertTrue(medals.contains("setStroke(host.dp(CHIP_STROKE_DP), gold)"))
        assertTrue(medals.contains("setColor(ColorUtils.compositeColors(p.bgElevated, p.bgCanvas))"), "an opaque chip")
    }

    @Test
    fun `TalkBack hears the award count after the day's description`() {
        assertTrue(medals.contains("cell.view.contentDescription = cell.description?.let { \"\$it\${CalendarAwardMarks.spokenSuffix(count)}\" }"))
        assertTrue(medals.contains("cells += Cell(cell, dayKey, todayKey, cell.contentDescription, background)"))
    }
}
