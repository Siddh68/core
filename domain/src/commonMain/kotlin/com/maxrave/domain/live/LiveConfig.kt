package com.maxrave.domain.live

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Live content pushed to installed apps without a reinstall: a JSON file published in the GitHub
 * repository with a detached Ed25519 signature. The app only applies a file whose signature
 * verifies against [LiveConfigSignature.PUBLIC_KEY], so nobody but the key holder can change what
 * users see. Data only: no code is downloaded or run.
 *
 * Everything is optional, so an older app simply ignores fields it does not know.
 */
@Serializable
data class LiveConfig(
    /** Increases with every published file; an older one is never applied over a newer one. */
    val version: Int = 0,
    val announcement: Announcement? = null,
    val latestBuild: LatestBuild? = null,
    val theme: Theme? = null,
    val dj: Dj? = null,
    /** Feature switches by name. */
    val flags: Map<String, Boolean> = emptyMap(),
) {
    @Serializable
    data class Announcement(
        /** Shown once per id. */
        val id: String,
        val title: String,
        val text: String,
        val url: String? = null,
    )

    @Serializable
    data class LatestBuild(
        val build: Int,
        val name: String = "",
        val notes: String = "",
        val url: String = "",
    )

    @Serializable
    data class Theme(
        /** Seed colour as 8-digit ARGB hex ("FF8ECAE6"); applied only while the user has not chosen one. */
        val color: String? = null,
    )

    @Serializable
    data class Dj(
        /** Multiplier per built-in style name (BLEND, ROLL, BREAK, ECHO, FILTER), default 1. */
        val styleWeights: Map<String, Double> = emptyMap(),
        /** Extra transition styles described as data (see DjRecipe). */
        val recipes: List<DjRecipeSpec> = emptyList(),
        val eightD: EightD? = null,
    )

    @Serializable
    data class EightD(
        val period: Double? = null,
        val elevationPeriod: Double? = null,
        val elevationRange: Double? = null,
    )

    companion object {
        /** Settings-store key of the last verified config (its JSON text). */
        const val STORE_KEY = "live_config"
        private val json = Json { ignoreUnknownKeys = true }

        fun decode(text: String?): LiveConfig? = text?.let { runCatching { json.decodeFromString(serializer(), it) }.getOrNull() }
    }
}

/**
 * A transition style as data: per-stem gain curves over the mixed part plus an echo send.
 * Curves are keyframes [beat, level] joined by smooth (smoothstep) segments; before the first
 * keyframe the first level holds, after the last the last. A stem with no curve is silent for A
 * and, for B, silent until the drop. The renderer still guarantees the drop: at the last beat A is
 * gone and B plays in full.
 */
@Serializable
data class DjRecipeSpec(
    val name: String,
    /** Length of the mixed part in beats (8..64). */
    val beats: Int = 16,
    /** Where the track identity moves to B, 0..1 of the mixed part. */
    val identityAt: Double = 0.85,
    /** Pick weight next to the built-in styles (they weigh ~0.5-2.6 each). */
    val weight: Double = 1.0,
    /** Only for pairs whose tempos can be beat-matched. */
    val a: Stems = Stems(),
    val b: Stems = Stems(),
    val echo: Echo? = null,
    /** Beat at which A's bar is looped shorter and shorter (the DJ roll), or null. */
    val rollAt: Double? = null,
) {
    @Serializable
    data class Stems(
        val lowH: List<List<Double>>? = null,
        val lowP: List<List<Double>>? = null,
        val midH: List<List<Double>>? = null,
        val midP: List<List<Double>>? = null,
        val highH: List<List<Double>>? = null,
        val highP: List<List<Double>>? = null,
    )

    @Serializable
    data class Echo(
        val from: Double,
        val to: Double,
        val level: Double = 0.8,
        val feedback: Double = 0.5,
        val taps: Int = 6,
        /** Melody only (harmonic part) instead of everything above the bass. */
        val melodyOnly: Boolean = false,
    )
}

/** The Ed25519 check, done by the platform (CryptoKit on iOS); null where none is available. */
object LiveConfigSignature {
    /** Base64 of the raw 32-byte Ed25519 public key whose signatures the app accepts. */
    const val PUBLIC_KEY = "5rjdKwSwLLTINsstKEm5Fn1c9/HSrvK4IcXeKxN9Xew="

    var verify: ((publicKeyBase64: String, message: String, signatureBase64: String) -> Boolean)? = null

    fun isValid(
        message: String,
        signatureBase64: String,
    ): Boolean = verify?.invoke(PUBLIC_KEY, message, signatureBase64.trim()) == true
}
