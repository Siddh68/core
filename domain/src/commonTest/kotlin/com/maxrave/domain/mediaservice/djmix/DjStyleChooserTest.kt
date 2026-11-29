package com.maxrave.domain.mediaservice.djmix

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class DjStyleChooserTest {
    private fun t(
        bpm: Double,
        perc: Double,
        tonic: Int = 0,
    ) = DjMatchTraits(bpm = bpm, keyTonic = tonic, keyMinor = false, percussive = perc)

    @Test
    fun tempoTooFarApartOnlyEchoes() {
        assertEquals(DjStyle.ECHO, DjStyleChooser.choose(t(128.0, 0.2), t(90.0, 0.2), previous = DjStyle.ECHO, seed = 1))
    }

    @Test
    fun neverTheSameStyleTwiceInARow() {
        for (prev in DjStyle.entries) {
            for (seed in 0 until 200) {
                assertNotEquals(prev, DjStyleChooser.choose(t(128.0, 0.2), t(126.0, 0.21), prev, seed))
            }
        }
    }

    @Test
    fun punchyPairsLeanToRollAndBreakSmoothOnesToBlend() {
        val punchy = DjStyleChooser.weights(t(128.0, 0.3), t(128.0, 0.3))
        assertTrue(punchy.getValue(DjStyle.ROLL) > punchy.getValue(DjStyle.BLEND))
        val smooth = DjStyleChooser.weights(t(90.0, 0.08), t(90.0, 0.08))
        assertTrue(smooth.getValue(DjStyle.BLEND) > smooth.getValue(DjStyle.ROLL))
    }

    @Test
    fun clashingKeysAvoidMelodicOverlap() {
        // C into D: no fit even with the renderer's one-semitone key shift.
        val w = DjStyleChooser.weights(t(90.0, 0.08, tonic = 0), t(90.0, 0.08, tonic = 2))
        assertTrue(w.getValue(DjStyle.BLEND) < w.getValue(DjStyle.ROLL))
    }

    @Test
    fun everyStyleGetsPickedAcrossAPlaylist() {
        val seen = HashSet<DjStyle>()
        var prev: DjStyle? = null
        for (seed in 0 until 300) {
            val s = DjStyleChooser.choose(t(128.0, 0.2), t(127.0, 0.19), prev, seed)
            seen += s
            prev = s
        }
        assertEquals(DjStyle.entries.toSet(), seen)
    }
}
