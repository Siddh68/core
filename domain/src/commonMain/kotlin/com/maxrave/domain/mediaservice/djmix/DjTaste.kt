package com.maxrave.domain.mediaservice.djmix

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.math.exp

/**
 * What the DJ has learned about this listener, on the device only, day by day:
 * - per [DjStyle]: transitions skipped right after they finished count against the style, ones
 *   listened through count for it; the style chooser's weights are multiplied by [styleBias];
 * - per song: skipping it early counts against it, playing it to the end, picking it again and
 *   liking it count for it; the "smart next" pick adds [songBonus] to each candidate's score.
 * Every update is small and scores decay toward neutral, so one bad evening does not ban a style
 * and old habits fade. Plain data: serialised to JSON and kept in the settings store.
 */
@Serializable
class DjTaste(
    val styles: MutableMap<String, Double> = mutableMapOf(),
    val songs: MutableMap<String, Double> = mutableMapOf(),
) {
    /** Multiplier for the style chooser's weight of [style], 0.4..2.5 (1 = no opinion yet). */
    fun styleBias(style: DjStyle): Double = exp(styles[style.name] ?: 0.0).coerceIn(0.4, 2.5)

    /** Added to a "smart next" candidate's score, -2..2 (0 = no opinion yet). */
    fun songBonus(id: String): Double = (songs[id] ?: 0.0).coerceIn(-2.0, 2.0)

    /** A DJ transition ended and B was skipped within seconds: the style and B both lose a little. */
    fun transitionSkipped(
        style: DjStyle,
        b: String,
    ) {
        nudgeStyle(style, -0.25)
        nudgeSong(b, -0.4)
    }

    /** A DJ transition ended and B kept playing: the style and B both gain a little. */
    fun transitionKept(
        style: DjStyle,
        b: String,
    ) {
        nudgeStyle(style, +0.12)
        nudgeSong(b, +0.1)
    }

    /** The listener skipped [id] early (before ~30 s). */
    fun skippedEarly(id: String) = nudgeSong(id, -0.3)

    /** [id] played to its end (or into a DJ transition) without being skipped. */
    fun finished(id: String) = nudgeSong(id, +0.1)

    /** The listener started [id] themselves (search, a list): a stronger sign than a queue pick. */
    fun chosen(id: String) = nudgeSong(id, +0.2)

    fun liked(
        id: String,
        liked: Boolean,
    ) = nudgeSong(id, if (liked) +1.0 else -0.5)

    private fun nudgeStyle(
        style: DjStyle,
        by: Double,
    ) {
        // Decay all styles a little toward neutral first, then apply the new evidence.
        for (k in styles.keys.toList()) styles[k] = styles.getValue(k) * DECAY
        styles[style.name] = ((styles[style.name] ?: 0.0) + by).coerceIn(-1.0, 1.0)
    }

    private fun nudgeSong(
        id: String,
        by: Double,
    ) {
        songs[id] = ((songs[id] ?: 0.0) * DECAY + by).coerceIn(-2.0, 2.0)
        if (songs.size > MAX_SONGS) {
            // Forget the songs with the weakest opinion first.
            songs.entries.sortedBy { kotlin.math.abs(it.value) }.take(songs.size - MAX_SONGS).forEach { songs.remove(it.key) }
        }
    }

    fun encode(): String = json.encodeToString(serializer(), this)

    companion object {
        private const val DECAY = 0.98
        private const val MAX_SONGS = 500
        private val json = Json { ignoreUnknownKeys = true }

        fun decode(text: String?): DjTaste = text?.let { runCatching { json.decodeFromString(serializer(), it) }.getOrNull() } ?: DjTaste()
    }
}
