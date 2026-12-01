package com.maxrave.domain.mediaservice.djmix

import kotlin.random.Random

/**
 * The DJ transition styles the iOS renderer can play, each one approved by ear from an offline
 * prototype before it went in. [beats] is the length of the mixed part at the common tempo; the
 * incoming song always drops in full on the last beat of it.
 */
enum class DjStyle(
    val beats: Int,
    /** Where in the mixed part the song "becomes" B (title and artwork switch), 0..1. */
    val identityAt: Double,
) {
    /** 32-beat live mix: both songs clearly together, bass swap half way, A filtered away, echo out. */
    BLEND(32, 0.75),

    /** B's drums rise, A's bar loops shorter and shorter, A comes back, then a hand-off and the drop. */
    ROLL(32, 0.875),

    /** The extended-mix join: A's bass and drums drop out for 6 beats while its melody sings on. */
    BREAK(16, 0.94),

    /** A plays to the downbeat, its last 2 beats echo away, B starts clean on the one. */
    ECHO(8, 0.875),

    /** A goes "underwater" (highs, then mids closed off) while B arrives thin and fills in. */
    FILTER(16, 0.875),
    ;

    companion object {
        /** A stored setting: a style name, or anything else (e.g. "AUTO") for automatic choice. */
        fun parse(value: String?): DjStyle? = entries.firstOrNull { it.name.equals(value, ignoreCase = true) }
    }
}

/**
 * Picks the style for one transition from what the two songs are like, so a playlist does not run
 * every join the same way:
 * - tempos too far apart to beat-match: only [DjStyle.ECHO] works (nothing has to line up);
 * - drums-led, punchy pairs lean to [DjStyle.ROLL] and [DjStyle.BREAK];
 * - smooth, vocal pairs lean to [DjStyle.BLEND] and [DjStyle.FILTER], but only when the keys fit,
 *   because those two overlap both songs' melodies (ROLL and BREAK only overlap B's drums);
 * - never the style of the previous transition twice in a row;
 * - the pick is weighted-random, seeded by the pair, so the same two songs always get the same style.
 */
object DjStyleChooser {
    /** Percussive share (DjMatch.percussiveRatio) at which a song counts as fully drums-led; party
     *  tracks measure ~0.2, ballads lower. */
    private const val PUNCHY = 0.26
    private const val SMOOTH = 0.12

    fun choose(
        a: DjTrackAnalysis,
        b: DjTrackAnalysis,
        previous: DjStyle?,
        seed: Int,
        options: DjTransitionOptions = DjTransitionOptions(),
        taste: DjTaste? = null,
        remoteWeights: Map<String, Double> = emptyMap(),
    ): DjStyle = choose(a.matchTraits(), b.matchTraits(), previous, seed, options, taste, remoteWeights)

    fun choose(
        a: DjMatchTraits,
        b: DjMatchTraits,
        previous: DjStyle?,
        seed: Int,
        options: DjTransitionOptions = DjTransitionOptions(),
        taste: DjTaste? = null,
        /** Per style name, from the live config: lets a published file favour or retire a style. */
        remoteWeights: Map<String, Double> = emptyMap(),
    ): DjStyle {
        // What the listener kept or skipped before tilts the odds (DjTaste), then the live config.
        val w =
            weights(a, b, options).mapValues { (style, weight) ->
                weight * (taste?.styleBias(style) ?: 1.0) * (remoteWeights[style.name]?.coerceIn(0.0, 5.0) ?: 1.0)
            }.filterValues { it > 0.0 }.ifEmpty { mapOf(DjStyle.ECHO to 1.0) }
        if (w.size == 1) return w.keys.first()
        val pool = w.filterKeys { it != previous }.ifEmpty { w }
        val total = pool.values.sum()
        var r = Random(seed).nextDouble() * total
        for ((style, weight) in pool) {
            r -= weight
            if (r <= 0) return style
        }
        return pool.keys.last()
    }

    /** The candidate styles and their weights; one entry only when nothing else can work. */
    fun weights(
        a: DjMatchTraits,
        b: DjMatchTraits,
        options: DjTransitionOptions = DjTransitionOptions(),
    ): Map<DjStyle, Double> {
        if (DjMatch.tempoBend(a.bpm, b.bpm) > options.maxBend) return mapOf(DjStyle.ECHO to 1.0)
        val pa = a.percussive ?: 0.4
        val pb = b.percussive ?: 0.4
        // 0 = both smooth, 1 = both drums-led.
        val punch = (((pa + pb) / 2 - SMOOTH) / (PUNCHY - SMOOTH)).coerceIn(0.0, 1.0)
        val keysFit = DjMatch.keyScore(a, b, options.keyShift) >= 0.5
        val melodic = if (keysFit) 1.0 else 0.15
        return linkedMapOf(
            DjStyle.BLEND to (0.6 + 2.0 * (1 - punch)) * melodic,
            DjStyle.ROLL to 0.6 + 2.0 * punch,
            DjStyle.BREAK to 0.6 + 1.6 * punch,
            DjStyle.FILTER to (0.5 + 1.5 * (1 - punch)) * (if (keysFit) 1.0 else 0.3),
            DjStyle.ECHO to 0.5,
        )
    }
}
