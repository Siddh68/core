package com.maxrave.domain.mediaservice.djmix

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DjTasteTest {
    private fun t(
        bpm: Double,
        perc: Double,
    ) = DjMatchTraits(bpm = bpm, keyTonic = 0, keyMinor = false, percussive = perc)

    @Test
    fun skippedStylesGetPickedLessOften() {
        val taste = DjTaste()
        repeat(6) { taste.transitionSkipped(DjStyle.ROLL, "b") }
        repeat(6) { taste.transitionKept(DjStyle.BREAK, "b") }
        assertTrue(taste.styleBias(DjStyle.ROLL) < 0.6)
        assertTrue(taste.styleBias(DjStyle.BREAK) > 1.3)

        fun count(t: DjTaste?): Int = (0 until 400).count { seed -> DjStyleChooser.choose(t(128.0, 0.25), t(127.0, 0.25), null, seed, taste = t) == DjStyle.ROLL }
        assertTrue(count(taste) < count(null) / 2, "ROLL ${count(taste)} with taste vs ${count(null)} without")
    }

    @Test
    fun songHabitsMoveTheNextPick() {
        val taste = DjTaste()
        repeat(4) { taste.skippedEarly("disliked") }
        taste.liked("loved", true)
        assertTrue(taste.songBonus("disliked") < -1.0)
        assertTrue(taste.songBonus("loved") > 0.9)
        // Two equally good candidates: the loved one wins once habits count.
        val c = t(128.0, 0.2)
        val choice = DjMatch.choose(c, listOf(c, c), minMargin = 0.5, bonus = listOf(taste.songBonus("disliked"), taste.songBonus("loved")))
        assertEquals(1, choice.index)
    }

    @Test
    fun survivesSavingAndLoading() {
        val taste = DjTaste()
        taste.transitionKept(DjStyle.BLEND, "x")
        taste.liked("x", true)
        val back = DjTaste.decode(taste.encode())
        assertEquals(taste.styleBias(DjStyle.BLEND), back.styleBias(DjStyle.BLEND))
        assertEquals(taste.songBonus("x"), back.songBonus("x"))
        assertEquals(1.0, DjTaste.decode("not json").styleBias(DjStyle.BLEND))
    }
}
