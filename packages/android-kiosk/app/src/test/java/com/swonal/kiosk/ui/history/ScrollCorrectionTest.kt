package com.swonal.kiosk.ui.history

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * Where History's awards views leave a page's scroll when they appear, change height or go
 * ([scrolledAfterChange]), and the space a view takes ([occupiedHeight]).
 */
class ScrollCorrectionTest {

    private val topMargin = 14
    private val bottomMargin = 6
    private val scrollY = 1_200
    private val above = scrollY - 100

    /** A card 100 px tall, as it takes space with its margins. */
    private val card = occupiedHeight(shown = true, height = 100, topMargin = topMargin, bottomMargin = bottomMargin)

    /** The same card after it lost a row (60 px). */
    private val shorter = occupiedHeight(shown = true, height = 60, topMargin = topMargin, bottomMargin = bottomMargin)

    /** A long page: its end is far below. */
    private val farEnd = 10_000

    /** No clamp and no scrolling meanwhile: the page is where it was when the view changed. */
    private fun scrolled(top: Int, before: Int, after: Int, y: Int = scrollY) = scrolledAfterChange(top, before, after, y, y, farEnd)

    @Test
    fun `a shown view takes its height and margins, a hidden or unlaid one nothing`() {
        assertEquals(120, card)
        assertEquals(0, occupiedHeight(shown = false, height = 100, topMargin = topMargin, bottomMargin = bottomMargin))
        assertEquals(0, occupiedHeight(shown = true, height = 0, topMargin = topMargin, bottomMargin = bottomMargin))
    }

    @Test
    fun `a view above the viewport that appears or grows moves the page down by the space it added`() {
        assertEquals(scrollY + 120, scrolled(above, before = 0, after = card))
        assertEquals(scrollY + 120, scrolled(0, before = 0, after = card))
        assertEquals(scrollY + 40, scrolled(above, before = shorter, after = card))
    }

    @Test
    fun `a view above the viewport that shrinks or goes moves the page up by the space it gave back`() {
        assertEquals(scrollY - 40, scrolled(above, before = card, after = shorter))
        assertEquals(scrollY - 120, scrolled(above, before = card, after = 0))
    }

    @Test
    fun `a page clamped to its new end by the shrink moves from where it was, not twice`() {
        // At the bottom: the layout already pulled the page up to its new end (120 px shorter).
        assertEquals(scrollY - 120, scrolledAfterChange(above, card, 0, scrollYAtChange = scrollY, scrollYNow = scrollY - 120, maxScrollY = scrollY - 120))
        // Partly clamped (the page was 10 px from its end): still one move of 40.
        assertEquals(scrollY - 40, scrolledAfterChange(above, card, shorter, scrollYAtChange = scrollY, scrollYNow = scrollY - 30, maxScrollY = scrollY - 30))
    }

    @Test
    fun `a page that moved since the change, as by a restored scroll position, moves from where it is now`() {
        assertEquals(scrollY + 120, scrolledAfterChange(above, 0, card, scrollYAtChange = 0, scrollYNow = scrollY, maxScrollY = farEnd))
        assertEquals(scrollY - 120, scrolledAfterChange(above, card, 0, scrollYAtChange = 0, scrollYNow = scrollY, maxScrollY = farEnd))
    }

    @Test
    fun `a lifter's upward drag before the next draw is kept, and the shrink applied on top`() {
        // Dragged up 100 px between the change and the draw, away from the page's end: 1100 - 40, not 1200 - 40.
        assertEquals(1_060, scrolledAfterChange(900, card, shorter, scrollYAtChange = 1_200, scrollYNow = 1_100, maxScrollY = farEnd))
        assertEquals(980, scrolledAfterChange(900, card, 0, scrollYAtChange = 1_200, scrollYNow = 1_100, maxScrollY = farEnd))
    }

    @Test
    fun `a change in or below the viewport leaves the page where it is`() {
        listOf(0 to card, card to shorter, card to 0).forEach { (before, after) ->
            assertEquals(scrollY, scrolled(scrollY, before, after))
            assertEquals(scrollY, scrolled(scrollY + 2_000, before, after))
        }
    }

    @Test
    fun `nothing scrolled, no change, or a view not laid out yet, moves nothing`() {
        assertEquals(0, scrolled(0, before = 0, after = card, y = 0))
        assertEquals(scrollY, scrolled(above, before = card, after = card))
        val unlaid = occupiedHeight(shown = true, height = 0, topMargin = topMargin, bottomMargin = bottomMargin)
        assertEquals(scrollY, scrolled(above, before = 0, after = unlaid))
    }
}
