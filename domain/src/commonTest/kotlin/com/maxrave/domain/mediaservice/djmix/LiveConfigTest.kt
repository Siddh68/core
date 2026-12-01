package com.maxrave.domain.mediaservice.djmix

import com.maxrave.domain.live.LiveConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LiveConfigTest {
    @Test
    fun readsThePublishedFormatAndIgnoresUnknownFields() {
        val text =
            """
            {"version": 3, "future": {"x": 1},
             "latestBuild": {"build": 5, "notes": "n"},
             "dj": {"styleWeights": {"ROLL": 0.5},
                    "recipes": [{"name": "swap", "beats": 16,
                                 "a": {"midH": [[0, 1], [16, 0]]},
                                 "b": {"highP": [[0, 0], [8, 0.9]]},
                                 "echo": {"from": 15, "to": 16}}],
                    "eightD": {"period": 6}}}
            """.trimIndent()
        val c = LiveConfig.decode(text)!!
        assertEquals(3, c.version)
        assertEquals(5, c.latestBuild?.build)
        assertEquals(0.5, c.dj?.styleWeights?.get("ROLL"))
        assertEquals("swap", c.dj?.recipes?.single()?.name)
        assertEquals(listOf(listOf(0.0, 1.0), listOf(16.0, 0.0)), c.dj?.recipes?.single()?.a?.midH)
        assertEquals(6.0, c.dj?.eightD?.period)
        assertNull(LiveConfig.decode("{broken"))
    }

    @Test
    fun aZeroWeightRetiresAStyle() {
        val t = DjMatchTraits(bpm = 128.0, keyTonic = 0, keyMinor = false, percussive = 0.2)
        repeat(200) { seed ->
            val s = DjStyleChooser.choose(t, t, null, seed, remoteWeights = mapOf("ROLL" to 0.0))
            kotlin.test.assertNotEquals(DjStyle.ROLL, s)
        }
    }
}
