package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** Who a routine can be copied to, and the copy's name. */
class RoutineCopyTest {

    private val ana = User(id = "u-ana", name = "Ana")
    private val ben = User(id = "u-ben", name = "Ben")
    private val cal = User(id = "u-cal", name = "Cal")

    @Test
    fun `other lifters come first in list order, the routine's own lifter last as the only duplicate`() {
        assertEquals(
            listOf(
                RoutineCopy.Target("u-ana", "Ana", duplicate = false),
                RoutineCopy.Target("u-cal", "Cal", duplicate = false),
                RoutineCopy.Target("u-ben", "Ben", duplicate = true)
            ),
            RoutineCopy.targets(listOf(ana, ben, cal), ownerId = "u-ben")
        )
    }

    @Test
    fun `an owner who isn't listed gets no duplicate entry`() {
        assertEquals(
            listOf(
                RoutineCopy.Target("u-ana", "Ana", duplicate = false),
                RoutineCopy.Target("u-ben", "Ben", duplicate = false)
            ),
            RoutineCopy.targets(listOf(ana, ben), ownerId = "u-gone")
        )
    }

    @Test
    fun `a single-lifter household can only duplicate, and no lifters means no targets`() {
        assertEquals(listOf(RoutineCopy.Target("u-ana", "Ana", duplicate = true)), RoutineCopy.targets(listOf(ana), "u-ana"))
        assertEquals(emptyList<RoutineCopy.Target>(), RoutineCopy.targets(emptyList(), "u-ana"))
    }

    @Test
    fun `a copy for another lifter keeps the name, a duplicate gets the suffix`() {
        assertEquals("Push Day", RoutineCopy.copyName("Push Day", sameLifter = false))
        assertEquals("Push Day (copy)", RoutineCopy.copyName("Push Day", sameLifter = true))
        assertEquals("Push Day (copy) (copy)", RoutineCopy.copyName("Push Day (copy)", sameLifter = true))
    }

    @Test
    fun `a duplicate's name is shortened to fit the sync limit, never splitting a surrogate pair`() {
        val fits = "a".repeatTo(113)
        assertEquals("$fits (copy)", RoutineCopy.copyName(fits, sameLifter = true))
        assertEquals(120, RoutineCopy.copyName(fits, sameLifter = true).length)

        val long = "b".repeatTo(150)
        assertEquals("b".repeatTo(113) + " (copy)", RoutineCopy.copyName(long, sameLifter = true))

        // An emoji (two chars) straddling the cut is dropped whole.
        val emoji = "c".repeatTo(112) + "💪" + "tail"
        assertEquals("c".repeatTo(112) + " (copy)", RoutineCopy.copyName(emoji, sameLifter = true))
    }

    @Test
    fun `another lifter's copy keeps a name that fits and shortens a longer one to the sync limit`() {
        val fits = "d".repeatTo(120)
        assertEquals(fits, RoutineCopy.copyName(fits, sameLifter = false))

        val long = "e".repeatTo(150)
        assertEquals("e".repeatTo(120), RoutineCopy.copyName(long, sameLifter = false))
        assertEquals(RoutineCopy.MAX_NAME_LENGTH, RoutineCopy.copyName(long, sameLifter = false).length)

        // An emoji (two chars) straddling the cut is dropped whole.
        val emoji = "f".repeatTo(119) + "💪" + "tail"
        assertEquals("f".repeatTo(119), RoutineCopy.copyName(emoji, sameLifter = false))
        // One ending right at the limit is kept.
        val emojiAtEnd = "g".repeatTo(118) + "💪" + "tail"
        assertEquals("g".repeatTo(118) + "💪", RoutineCopy.copyName(emojiAtEnd, sameLifter = false))
    }

    /** [n] copies of this string, without `String.repeat`, which the repo's API 23 rules flag. */
    private fun String.repeatTo(n: Int): String = buildString { for (i in 0 until n) append(this@repeatTo) }
}
