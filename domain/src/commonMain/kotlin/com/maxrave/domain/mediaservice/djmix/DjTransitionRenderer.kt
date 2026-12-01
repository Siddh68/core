package com.maxrave.domain.mediaservice.djmix

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** How the rendered PCM relates to the songs' own levels. */
enum class DjLevelMode {
    /**
     * Both songs loudness-matched (A times its loudnessGain, B times its own), as djmix5 renders:
     * the player must then play A and B at those gains too.
     */
    NORMALIZED,

    /**
     * Starts at A's own level and ends at B's own level (the loudness match fades from one to the
     * other across the blend), so A[0 : aStart] + rendered + B[bResume :] needs no gain at all.
     */
    RAW_CONTINUOUS,
}

data class DjTransitionOptions(
    /**
     * Mid-song (skip) transition: A's tempo glide starts at this second of A (at the first beat
     * that allows it) instead of 8 beats + the blend before A's music end.
     */
    val skipAtSec: Double? = null,
    /** Which transition to play; tempos too far apart always get [DjStyle.ECHO]. */
    val style: DjStyle = DjStyle.BLEND,
    /** A style published as data (live config); used instead of [style] when the tempos match. */
    val recipe: com.maxrave.domain.live.DjRecipeSpec? = null,
    /** Override of the style's own length in beats at the common tempo (tests). */
    val blendBeats: Int? = null,
    /** Largest tempo bend per song (djmix3.MAX_BEND). */
    val maxBend: Double = 0.085,
    /** Let A move up to one semitone toward a key compatible with B's. */
    val keyShift: Boolean = true,
    val levelMode: DjLevelMode = DjLevelMode.RAW_CONTINUOUS,
    /** Soft peak limiter at -0.2 dBFS on the rendered segment. */
    val limiter: Boolean = true,
)

/** Every decision of a transition, from the two analyses alone (no audio needed). */
data class DjTransitionPlan(
    val matched: Boolean,
    val style: DjStyle,
    /** Set when a live-config recipe drives the mixed part instead of [style]. */
    val recipe: com.maxrave.domain.live.DjRecipeSpec? = null,
    val tempoA: Double,
    /** B's tempo folded by half/double toward A's. */
    val tempoB: Double,
    val commonTempo: Double,
    val rateA: Double,
    val rateB: Double,
    val semitones: Int,
    val beatSec: Double,
    val blendBeats: Int,
    val blendSamples: Int,
    /** First A sample of the rendered segment (A's glide starts here). */
    val aStart: Int,
    /** A sample (input) where the blend starts. */
    val aOverStart: Double,
    /** A sample (input) of A's last played beat. */
    val aExit: Int,
    /** B sample of B's first played beat. */
    val bStart: Int,
    /** Where in the blend the track identity moves to B (B's melody is in), in samples. */
    val identityInBlend: Int,
    /** Song ranges [from, to) the renderer reads. */
    val aWindowFrom: Int,
    val aWindowTo: Int,
    val bWindowFrom: Int,
    val bWindowTo: Int,
)

class RenderedTransition(
    val pcm: StereoPcm,
    /** Play A[0 : aStartFrame], then [pcm], then B from [bResumeFrame]. */
    val aStartFrame: Int,
    val bResumeFrame: Int,
    /** Where the blend (both songs audible) starts in [pcm], and how long it lasts. */
    val blendStart: Int,
    val blendLength: Int,
    /** Frame of [pcm] where the track identity moves to B. */
    val identityFrame: Int,
    val plan: DjTransitionPlan,
    val aGain: Double,
    val bGain: Double,
    val levelMode: DjLevelMode,
    val summary: String,
)

/**
 * Pre-renders one DJ transition from A into B as a short PCM segment the player switches to:
 * - tempos meet in the geometric middle (each bends at most 8.5 %), A gliding there over the 8
 *   beats before the mix, B playing at the common tempo through it and gliding back after; A may
 *   shift a semitone toward B's key;
 * - B enters from its first beat (at most 16 beats later, to land the drop on its first full
 *   part), so no part of the song is skipped, and B's beat grid locks onto A's;
 * - inside the mixed part both songs are split into harmonic/percussive (median-filter HPSS) and
 *   three bands, and the chosen [DjStyle]'s schedule sets each stem's level per sample;
 * - A's last beats go into a tempo-synced ping-pong echo that may ring on past the drop;
 * - the level rides a line from A's level before to B's after, then a look-ahead peak limiter.
 * Tempos too far apart to beat-match always use [DjStyle.ECHO], which needs no alignment.
 */
object DjTransitionRenderer {
    private const val SR = DjDsp.SAMPLE_RATE
    private const val HPSS_FFT = 4096
    private const val HPSS_HOP = 1024
    private const val SPLICE = 1024

    /** Unmatched: untouched A in the segment before the blend starts. */
    private const val UNMATCHED_LEAD_SEC = 2.0

    /** B may start at most this many beats past its first beat, to land the drop on its full part. */
    private const val MAX_DROP_SHIFT_BEATS = 16

    /** How long A's echo may ring on into B after the drop, in beats. */
    private const val ECHO_TAIL_BEATS = 6

    /**
     * Plain B (bit-for-bit B's own audio, unlimited) at the end of every segment, so the player can
     * hand over to B's file well before the segment's last sample: a late hand-over then still has
     * audio under it instead of a gap. Must stay longer than the player's hand-over lead (1.5 s).
     */
    const val HANDOVER_PAD_SEC = 2.0

    fun plan(
        a: DjTrackAnalysis,
        b: DjTrackAnalysis,
        options: DjTransitionOptions = DjTransitionOptions(),
    ): DjTransitionPlan {
        val ta = a.bpm
        val tb = listOf(0.5, 1.0, 2.0).map { b.bpm * it }.minBy { abs(it / ta - 1) }
        var common = sqrt(ta * tb)
        var ra = common / ta
        var rb = common / tb
        val matched = abs(ra - 1) <= options.maxBend && abs(rb - 1) <= options.maxBend
        if (!matched) {
            ra = 1.0
            rb = 1.0
            common = ta
        }
        val style = if (matched) options.style else DjStyle.ECHO
        val recipe = options.recipe?.takeIf { matched }
        val semis = if (matched && options.keyShift) KeyDetector.keyShift(a.keyTonic, a.keyMinor, b.keyTonic, b.keyMinor) else 0
        val beat = 60 / common
        val blendBeats = options.blendBeats ?: recipe?.beats?.coerceIn(8, 64) ?: style.beats
        val blend = blendBeats * beat
        // Untouched A before the mix: A's 8-beat tempo glide, or a short lead-in when unmatched.
        val glideA = if (matched) 8 * 60 / ta else UNMATCHED_LEAD_SEC

        val beatsA = a.beats
        var exitT: Double
        val skip = options.skipAtSec
        if (skip == null) {
            exitT = a.musicEndSec
            if (beatsA.isNotEmpty()) exitT = beatsA.minBy { abs(it - exitT) }
        } else {
            val want = skip + glideA + blend * ra
            // Not before the requested start: the player is already past anything earlier.
            exitT = beatsA.firstOrNull { it >= want } ?: want
        }
        val overStart = exitT - blend * ra
        val bendStart = max(0.0, overStart - glideA)

        // B enters from its first beat, so the listener hears it from near the start and nothing
        // of the song is skipped. Its drop (the last beat of the mixed part) then lands where that
        // puts it; only when B's first full-strength part is a little later, at most
        // [MAX_DROP_SHIFT_BEATS] further on, does B start that much later so the drop hits it.
        val beatsB = b.beats
        val fs = b.firstSoundSec
        val full = b.fullStrengthSec
        var b0 = firstBeatFrom(beatsB, fs)
        if (full != null && beatsB.isNotEmpty()) {
            val natural = b0 + blend * rb
            val late = full - natural
            if (late > 0 && late <= MAX_DROP_SHIFT_BEATS * beat * rb) {
                val want = full - blend * rb
                beatsB.lastOrNull { it >= b0 && it <= want }?.let { b0 = it }
            }
        }
        val aStart = (bendStart * SR).roundToInt()
        val aExit = (exitT * SR).toInt()
        val bStart = (b0 * SR).toInt()
        val n = (blend * SR).toInt()
        // The mix, B's glide back, and room for A's echo ringing on after the drop.
        val bNeedSec = (blend + (2 + ECHO_TAIL_BEATS) * beat) * rb + 8 * 60 / tb + 7.0 + HANDOVER_PAD_SEC
        val identity = (n * (recipe?.identityAt?.coerceIn(0.3, 1.0) ?: style.identityAt)).toInt()
        return DjTransitionPlan(
            matched = matched,
            style = style,
            recipe = recipe,
            tempoA = ta,
            tempoB = tb,
            commonTempo = common,
            rateA = ra,
            rateB = rb,
            semitones = semis,
            beatSec = beat,
            blendBeats = blendBeats,
            blendSamples = n,
            aStart = aStart,
            aOverStart = overStart * SR,
            aExit = aExit,
            bStart = bStart,
            identityInBlend = identity.coerceIn(0, n),
            aWindowFrom = max(0, aStart - 5 * SR),
            aWindowTo = min(a.totalFrames.toInt(), aExit + SR),
            bWindowFrom = bStart,
            bWindowTo = min(b.totalFrames.toInt(), bStart + (bNeedSec * SR).toInt()),
        )
    }

    /**
     * The first beat at or after [fromSec]. The beat tracker drops weak beats at the start of a
     * song, so a quiet intro has none even though the music is already in time; the grid is
     * carried back from the first tracked beat at the song's own beat length (the median of its
     * first 16 intervals) to just after [fromSec].
     */
    private fun firstBeatFrom(
        beats: List<Double>,
        fromSec: Double,
    ): Double {
        val first = beats.firstOrNull() ?: return fromSec
        if (beats.size < 4) return beats.firstOrNull { it >= fromSec } ?: fromSec
        val intervals = beats.take(17).zipWithNext { x, y -> y - x }.sorted()
        val period = intervals[intervals.size / 2]
        if (period <= 0.0) return beats.firstOrNull { it >= fromSec } ?: fromSec
        if (first < fromSec) return beats.firstOrNull { it >= fromSec } ?: fromSec
        val back = kotlin.math.floor((first - fromSec) / period)
        return first - back * period
    }

    /** Render from whole decoded songs (convenience; reads only the plan's windows). */
    fun render(
        a: StereoPcm,
        b: StereoPcm,
        aAnalysis: DjTrackAnalysis,
        bAnalysis: DjTrackAnalysis,
        options: DjTransitionOptions = DjTransitionOptions(),
    ): RenderedTransition {
        val plan = plan(aAnalysis, bAnalysis, options)
        return render(
            plan,
            a.slice(plan.aWindowFrom, plan.aWindowTo),
            b.slice(plan.bWindowFrom, plan.bWindowTo),
            aAnalysis,
            bAnalysis,
            options,
        )
    }

    /**
     * Render from the two windows the [plan] asks for: A[aWindowFrom, aWindowTo) and
     * B[bWindowFrom, bWindowTo) (shorter windows near a song's edge are fine).
     */
    fun render(
        plan: DjTransitionPlan,
        aWindow: StereoPcm,
        bWindow: StereoPcm,
        aAnalysis: DjTrackAnalysis,
        bAnalysis: DjTrackAnalysis,
        options: DjTransitionOptions = DjTransitionOptions(),
    ): RenderedTransition {
        val gA = aAnalysis.loudnessGain
        val gB = bAnalysis.loudnessGain
        val aw = scaled(aWindow, gA)
        val bw = scaled(bWindow, gB)
        val n = plan.blendSamples
        val stretcher = TimeStretcher()

        // --- A: untouched until its glide, then at the common tempo (and maybe a semitone off).
        val la = (plan.aStart - plan.aWindowFrom).toDouble()
        val le = (plan.aExit - plan.aWindowFrom).toDouble()
        val glideA = 8 * 60 / plan.tempoA * SR
        val stretchA = plan.matched && (abs(plan.rateA - 1) > 0.002 || plan.semitones != 0)
        val aOut: StereoPcm
        val aOutputAt: (Double) -> Double
        if (stretchA) {
            val ra = plan.rateA
            val pitchTo = 2.0.pow(plan.semitones / 12.0)
            val res =
                stretcher.stretch(
                    aw,
                    la,
                    le,
                    tempo = { x -> 1 + (ra - 1) * DjDsp.smoothstep((x - la) / glideA) },
                    pitch = if (plan.semitones != 0) ({ x -> 1 + (pitchTo - 1) * DjDsp.smoothstep((x - la) / glideA) }) else null,
                )
            aOut = res.pcm
            aOutputAt = { x -> res.map.outputAt(x) }
            // The pitch path's interpolation filter is not bit-exact at rate 1: blend in from raw A.
            val start = la.roundToInt()
            for (i in 0 until min(SPLICE, aOut.frames)) {
                val w = DjDsp.fadeIn(i, SPLICE)
                aOut.left[i] = aw.left[start + i] * (1 - w) + aOut.left[i] * w
                aOut.right[i] = aw.right[start + i] * (1 - w) + aOut.right[i] * w
            }
        } else {
            aOut = aw.slice(la.roundToInt(), le.toInt())
            aOutputAt = { x -> x - la.roundToInt() }
        }
        val overW = aOut.frames - n
        require(overW >= 0) { "A segment shorter than the blend" }

        // Anchor: the A beat nearest the blend start, in the rendered timeline.
        var anchor = overW.toDouble()
        var bestDist = Double.MAX_VALUE
        for (t in aAnalysis.beats) {
            val pos = aOutputAt(t * SR - plan.aWindowFrom)
            val d = abs(pos - overW)
            if (d < bestDist) {
                bestDist = d
                anchor = pos
            }
        }
        // Unmatched: the tempos never line up, so B simply starts with the blend.
        val lead = if (plan.matched) anchor.toInt() - overW else 0

        // --- B: from its first beat at the common tempo, gliding back to its own after the blend.
        val lb = (plan.bStart - plan.bWindowFrom).toDouble()
        val rb = plan.rateB
        val inBlend = (n + abs(lead)).toDouble() / SR * rb
        val glideB = 8 * 60 / plan.tempoB
        val stretchB = plan.matched && abs(rb - 1) > 0.002
        val bEnd = min(bw.frames.toDouble(), lb + max(inBlend + glideB + 2.5, inBlend + 5.0) * SR)
        val bOut: StereoPcm
        var identityOffset: Int
        var identityFrom: Int
        if (stretchB) {
            val res =
                stretcher.stretch(
                    bw,
                    lb,
                    bEnd,
                    tempo = { x ->
                        val rel = (x - lb) / SR
                        if (rel < inBlend) rb else rb + (1 - rb) * DjDsp.smoothstep((rel - inBlend) / glideB)
                    },
                    silentBefore = true,
                    resyncFrom = lb + (inBlend + glideB) * SR,
                )
            bOut = res.pcm
            if (res.identityOffset != null && res.identityFrom + SPLICE <= bOut.frames) {
                identityOffset = res.identityOffset
                identityFrom = res.identityFrom
            } else {
                // No clean re-sync: splice at the end, aligned by the time map.
                identityFrom = max(0, bOut.frames - SPLICE)
                identityOffset = (res.map.inputAt(identityFrom.toDouble()) - identityFrom).roundToInt()
            }
        } else {
            bOut = bw.slice(lb.roundToInt(), bEnd.toInt())
            identityOffset = lb.roundToInt()
            identityFrom = 0
        }

        fun bAt(
            ch: Int,
            o: Int,
        ): Float {
            if (o < 0) return 0f
            if (o < bOut.frames) return bOut.channel(ch)[o]
            val i = o + identityOffset
            return if (i in 0 until bw.frames) bw.channel(ch)[i] else 0f
        }

        // --- The blend.
        val aBlend = aOut.slice(overW, overW + n)
        val bBlend =
            StereoPcm(
                FloatArray(n) { bAt(0, it - lead) },
                FloatArray(n) { bAt(1, it - lead) },
            )
        val (mix, echoTail) = mixStyle(aBlend, bBlend, plan)

        // Ride the level from A's 4 s before the blend to B's 4 s after it.
        var energyA = 0.0
        var countA = 0
        for (i in max(0, overW - 4 * SR) until overW) {
            energyA += sq(aOut.left[i]) + sq(aOut.right[i])
            countA++
        }
        val rawBefore = 4 * SR - countA
        val startRaw = la.roundToInt()
        for (i in max(0, startRaw - rawBefore) until startRaw) {
            energyA += sq(aw.left[i]) + sq(aw.right[i])
            countA++
        }
        var energyB = 0.0
        val restFrom = n - lead
        for (o in restFrom until restFrom + 4 * SR) energyB += sq(bAt(0, o)) + sq(bAt(1, o))
        val targetA = DjDsp.toDb(energyA / (2.0 * max(1, countA)))
        val targetB = DjDsp.toDb(energyB / (2.0 * 4 * SR))
        DjDsp.ride(mix, targetA, targetB)

        // --- Assemble: A's glide, the mix, then B until its stretch is back in phase with B and
        // A's echo has rung out.
        val splice = if (stretchB) max(identityFrom, restFrom) else restFrom
        val fade = if (stretchB) SPLICE else 0
        val pad = (HANDOVER_PAD_SEC * SR).toInt()
        val tailLen = max(splice - restFrom + fade, echoTail.frames) + pad
        // The echo's last repeats fade out over 0.25 s instead of stopping where its buffer ends.
        val echoFade = min(echoTail.frames, SR / 4)
        for (j in echoTail.frames - echoFade until echoTail.frames) {
            val w = (echoTail.frames - j).toFloat() / echoFade
            echoTail.left[j] *= w
            echoTail.right[j] *= w
        }
        val total = overW + n + tailLen
        val outL = FloatArray(total)
        val outR = FloatArray(total)
        aOut.left.copyInto(outL, 0, 0, overW)
        aOut.right.copyInto(outR, 0, 0, overW)
        mix.left.copyInto(outL, overW)
        mix.right.copyInto(outR, overW)
        for (j in 0 until tailLen) {
            val o = restFrom + j
            var l = bAt(0, o)
            var r = bAt(1, o)
            if (fade > 0 && o >= splice) {
                val w = if (o - splice >= fade) 1f else DjDsp.fadeIn(o - splice, fade)
                val i = o + identityOffset
                val rl = if (i in 0 until bw.frames) bw.left[i] else 0f
                val rr = if (i in 0 until bw.frames) bw.right[i] else 0f
                l = l * (1 - w) + rl * w
                r = r * (1 - w) + rr * w
            }
            if (j < echoTail.frames) {
                l += echoTail.left[j]
                r += echoTail.right[j]
            }
            outL[overW + n + j] = l
            outR[overW + n + j] = r
        }
        val out = StereoPcm(outL, outR)
        val bResume = plan.bWindowFrom + restFrom + tailLen + identityOffset

        if (options.levelMode == DjLevelMode.RAW_CONTINUOUS) {
            val dbA = -DjDsp.toDb(gA * gA)
            val dbB = -DjDsp.toDb(gB * gB)
            for (i in 0 until total) {
                val p = ((i - overW).toDouble() / n).coerceIn(0.0, 1.0)
                val g = 10.0.pow((dbA + (dbB - dbA) * p) / 20).toFloat()
                outL[i] *= g
                outR[i] *= g
            }
        }
        if (options.limiter) limit(out, 0.98f, upTo = total - pad)

        val how =
            if (plan.matched) {
                "${plan.recipe?.let { "recipe ${it.name}" } ?: plan.style}; both meet at ${fmt(plan.commonTempo)} bpm (A x${fmt(plan.rateA, 3)}, B x${fmt(plan.rateB, 3)})"
            } else {
                "${plan.style}; tempo gap too big to beat-match"
            }
        val summary =
            "A ${fmt(plan.tempoA)} bpm ${aAnalysis.keyName} -> B ${fmt(bAnalysis.bpm)} bpm ${bAnalysis.keyName}; $how; " +
                "key shift ${plan.semitones}; blend ${plan.blendBeats} beats (${fmt(n.toDouble() / SR)} s) " +
                "from ${fmt(overW.toDouble() / SR)} s into the segment; B from ${fmt(plan.bStart.toDouble() / SR)} s, lead ${lead} samples"
        return RenderedTransition(
            pcm = out,
            aStartFrame = plan.aStart,
            bResumeFrame = bResume,
            blendStart = overW,
            blendLength = n,
            identityFrame = overW + plan.identityInBlend,
            plan = plan,
            aGain = gA,
            bGain = gB,
            levelMode = options.levelMode,
            summary = summary,
        )
    }

    /**
     * Per-sample levels of each stem of one song through the mixed part: low / mid / high band,
     * each split harmonic (H) / percussive (P). Null = that stem is silent.
     */
    private class StemGains(
        var lowH: FloatArray? = null,
        var lowP: FloatArray? = null,
        var midH: FloatArray? = null,
        var midP: FloatArray? = null,
        var highH: FloatArray? = null,
        var highP: FloatArray? = null,
    )

    /**
     * The chosen style's schedule over the two mix windows (both [n] long, loudness-matched, B's
     * beats on A's). Returns the mixed part and A's echo past its end (to be added onto B's start).
     * Every schedule ends with A silent and B's stems at 1, so B carries on seamlessly after it.
     * Beat positions below are beats from the start of the mixed part.
     */
    private fun mixStyle(
        a: StereoPcm,
        b: StereoPcm,
        plan: DjTransitionPlan,
    ): Pair<StereoPcm, StereoPcm> {
        val m = a.frames
        val beatS = plan.beatSec * SR
        val last = (plan.blendBeats).toDouble()

        // smoothstep from 0 at beat x0 to 1 at beat x1
        fun s(
            x: Double,
            x0: Double,
            x1: Double,
        ): Double = DjDsp.smoothstep((x - x0) / max(1e-6, x1 - x0))

        fun curve(f: (Double) -> Double): FloatArray = FloatArray(m) { f(it / beatS).toFloat() }

        fun box(
            x0: Double,
            x1: Double,
            level: Double,
        ): FloatArray = curve { x -> if (x >= x0 && x < x1) level else 0.0 }

        val ga = StemGains()
        val gb = StemGains()
        var aSource = a
        var send: FloatArray // echo send level per sample (applied to A's mid + high)
        var sendHarmonicOnly = false
        var feedback = 0.5
        var taps = 6

        val recipe = plan.recipe
        if (recipe != null) {
            fun keyframes(k: List<List<Double>>?): FloatArray? {
                val pts = k?.mapNotNull { p -> if (p.size >= 2) p[0] to p[1].coerceIn(0.0, 1.5) else null }?.sortedBy { it.first } ?: return null
                if (pts.isEmpty()) return null
                return curve { x ->
                    when {
                        x <= pts.first().first -> pts.first().second
                        x >= pts.last().first -> pts.last().second
                        else -> {
                            val i = pts.indexOfLast { it.first <= x }
                            val (x0, v0) = pts[i]
                            val (x1, v1) = pts[i + 1]
                            v0 + (v1 - v0) * s(x, x0, x1)
                        }
                    }
                }
            }
            fun apply(
                g: StemGains,
                st: com.maxrave.domain.live.DjRecipeSpec.Stems,
            ) {
                g.lowH = keyframes(st.lowH); g.lowP = keyframes(st.lowP)
                g.midH = keyframes(st.midH); g.midP = keyframes(st.midP)
                g.highH = keyframes(st.highH); g.highP = keyframes(st.highP)
            }
            apply(ga, recipe.a)
            apply(gb, recipe.b)
            // Whatever the recipe says, A is gone by the drop (B carries on alone after it).
            val aOut = curve { x -> 1 - s(x, last - 0.25, last) }
            for (arr in listOfNotNull(ga.lowH, ga.lowP, ga.midH, ga.midP, ga.highH, ga.highP)) {
                for (i in arr.indices) arr[i] *= aOut[i]
            }
            recipe.rollAt?.let { at -> if (at >= 0 && at + 8 <= last) aSource = rolled(a, beatS, at) }
            val e = recipe.echo
            send = if (e != null) box(e.from, e.to, e.level.coerceIn(0.0, 1.0)) else FloatArray(m)
            feedback = e?.feedback?.coerceIn(0.0, 0.7) ?: 0.5
            taps = e?.taps?.coerceIn(1, 10) ?: 6
            sendHarmonicOnly = e?.melodyOnly == true
        } else when (plan.style) {
            DjStyle.BLEND -> {
                // B in without its bass over 16 beats, clearly audible; bass swap on beat 16;
                // A's mids leave over beats 16-32 and its highs over 24-32; A's last beat echoes.
                val swap = curve { x -> s(x, 16.0, 16.05) }
                val bTop = curve { x -> 0.85 * s(x, 0.0, 16.0) + 0.15 * s(x, 16.0, 16.05) }
                gb.midH = bTop; gb.midP = bTop; gb.highH = bTop; gb.highP = bTop
                gb.lowH = swap; gb.lowP = swap
                val aLow = curve { x -> 1 - s(x, 16.0, 16.05) }
                val aMid = curve { x -> 1 - s(x, 16.0, last) }
                val aHigh = curve { x -> 1 - s(x, last - 8, last) }
                ga.lowH = aLow; ga.lowP = aLow; ga.midH = aMid; ga.midP = aMid; ga.highH = aHigh; ga.highP = aHigh
                send = box(last - 1, last, 0.8)
            }
            DjStyle.ROLL -> {
                // 0-8 B's drums rise; 8-16 A's bar at beat 8 loops 2, 1, 1/2, 1/4 beats while its
                // bass leaves and its mids thin; 16-24 A comes back for real; 24-32 B's music rises
                // on top while A's mids (then highs) are filtered away; A's last beat echoes.
                aSource = rolled(a, beatS, 8.0)
                val inRoll = { x: Double -> x >= 8.0 && x < 16.0 }
                val aLow = curve { x -> if (inRoll(x)) 1 - s(x, 8.0, 12.0) else 1.0 }
                val aMid = curve { x -> (if (inRoll(x)) 1 - 0.6 * s(x, 12.0, 16.0) else 1.0) * (1 - s(x, last - 8, last)) }
                val aHigh = curve { x -> (if (inRoll(x)) 1.15 else 1.0) * (1 - s(x, last - 4, last)) }
                ga.lowH = aLow; ga.lowP = aLow; ga.midH = aMid; ga.midP = aMid; ga.highH = aHigh; ga.highP = aHigh
                val bDrums = { x: Double -> if (x < 16.0) 0.9 * s(x, 0.0, 8.0) else 0.6 * (1 - s(x, last - 8, last)) }
                val bTop = { x: Double -> 0.85 * s(x, last - 8, last) }
                gb.midP = curve { x -> bDrums(x) + bTop(x) }
                gb.highP = gb.midP
                gb.midH = curve(bTop)
                gb.highH = gb.midH
                send = box(last - 1, last, 0.8)
            }
            DjStyle.BREAK -> {
                // B's drums creep in under A; for the last 6 beats A's bass and drums are gone and
                // only its melody sings on; B lands in full on the downbeat, A's melody echoes away.
                val brk = last - 6
                val aRhythm = curve { x -> 1 - s(x, brk - 0.5, brk) }
                ga.lowH = aRhythm; ga.lowP = aRhythm; ga.midP = aRhythm; ga.highP = aRhythm
                val aMel = curve { x -> 1 - s(x, last - 0.5, last) }
                ga.midH = aMel; ga.highH = aMel
                val bDrums = curve { x -> 0.6 * s(x, 0.0, brk) }
                gb.midP = bDrums; gb.highP = bDrums
                send = box(last - 1, last, 0.9)
                sendHarmonicOnly = true
            }
            DjStyle.ECHO -> {
                // A plays right up to the downbeat; its last 2 beats go into a long echo.
                val aAll = curve { x -> 1 - s(x, last - 0.25, last) }
                ga.lowH = aAll; ga.lowP = aAll; ga.midH = aAll; ga.midP = aAll; ga.highH = aAll; ga.highP = aAll
                send = box(last - 2, last, 1.0)
                feedback = 0.55
                taps = 8
            }
            DjStyle.FILTER -> {
                // A goes underwater (highs out over 8 beats, mids mostly out by the end) while B
                // arrives thin: its highs first, then its mids; bass swap on the downbeat.
                val aHigh = curve { x -> 1 - s(x, 0.0, 8.0) }
                val aMid = curve { x -> 1 - 0.9 * s(x, 4.0, last) }
                val aLow = curve { x -> 1 - s(x, last - 0.25, last) }
                ga.lowH = aLow; ga.lowP = aLow; ga.midH = aMid; ga.midP = aMid; ga.highH = aHigh; ga.highP = aHigh
                val bHigh = curve { x -> 0.9 * s(x, 0.0, 8.0) }
                val bMid = curve { x -> 0.8 * s(x, 8.0, last) }
                gb.highH = bHigh; gb.highP = bHigh; gb.midH = bMid; gb.midP = bMid
                send = box(last - 1, last, 0.6)
            }
        }

        val stft = Stft(HPSS_FFT, HPSS_HOP)
        val (wl, wh) = DjDsp.bandMasks(HPSS_FFT, SR)
        val bins = stft.bins
        val wm = FloatArray(bins) { max(0f, 1 - wl[it] - wh[it]) }
        val upper = FloatArray(bins) { 1 - wl[it] }
        val tailLen = (ECHO_TAIL_BEATS * beatS).toInt()

        val outL = FloatArray(m)
        val outR = FloatArray(m)
        val sendL = FloatArray(m)
        val sendR = FloatArray(m)
        for (ch in 0..1) {
            val out = if (ch == 0) outL else outR
            for ((pcm, g) in listOf(aSource to ga, b to gb)) {
                val spec = stft.forward(pcm.channel(ch))
                val mask = Hpss.percussiveMask(spec)
                g.lowH?.let { stft.inverseInto(spec, m, out, band = wl, perc = mask, harmonic = true, gain = it) }
                g.lowP?.let { stft.inverseInto(spec, m, out, band = wl, perc = mask, harmonic = false, gain = it) }
                g.midH?.let { stft.inverseInto(spec, m, out, band = wm, perc = mask, harmonic = true, gain = it) }
                g.midP?.let { stft.inverseInto(spec, m, out, band = wm, perc = mask, harmonic = false, gain = it) }
                g.highH?.let { stft.inverseInto(spec, m, out, band = wh, perc = mask, harmonic = true, gain = it) }
                g.highP?.let { stft.inverseInto(spec, m, out, band = wh, perc = mask, harmonic = false, gain = it) }
                if (pcm === aSource) {
                    val sendOut = if (ch == 0) sendL else sendR
                    val band = if (plan.style == DjStyle.FILTER) wm else upper
                    if (sendHarmonicOnly) {
                        stft.inverseInto(spec, m, sendOut, band = band, perc = mask, harmonic = true, gain = send)
                    } else {
                        stft.inverseInto(spec, m, sendOut, band = band, gain = send)
                    }
                }
            }
        }
        val echo = pingPongEcho(sendL, sendR, (0.75 * beatS).toInt(), feedback, taps, m + tailLen)
        for (i in 0 until m) {
            outL[i] += echo.left[i]
            outR[i] += echo.right[i]
        }
        return StereoPcm(outL, outR) to echo.slice(m, m + tailLen)
    }

    /**
     * [a] with its 8 beats from beat [from] replaced by the DJ roll: the bar starting at [from]
     * replayed as 2 + 2 beats, 1 + 1, 1/2 + 1/2, then four 1/4-beat repeats, 4 ms edges each.
     */
    private fun rolled(
        a: StereoPcm,
        beatS: Double,
        from: Double,
    ): StereoPcm {
        val l = a.left.copyOf()
        val r = a.right.copyOf()
        val src0 = (from * beatS).roundToInt()
        val edge = SR / 250
        var dst = from
        for ((len, reps) in listOf(2.0 to 2, 1.0 to 2, 0.5 to 2, 0.25 to 4)) {
            repeat(reps) {
                val d0 = (dst * beatS).roundToInt()
                val count = (len * beatS).roundToInt()
                for (k in 0 until count) {
                    val di = d0 + k
                    val si = src0 + k
                    if (di !in 0 until a.frames || si !in 0 until a.frames) continue
                    val w = min(1f, min(k, count - 1 - k).toFloat() / edge)
                    l[di] = a.left[si] * w
                    r[di] = a.right[si] * w
                }
                dst += len
            }
        }
        return StereoPcm(l, r, a.sampleRate)
    }

    /**
     * Tempo echo: [taps] repeats [delay] samples apart, each [feedback] times the last, every
     * repeat bouncing to the other side and a little darker and thinner (one-pole filters),
     * [length] samples long so it can ring on past the input.
     */
    private fun pingPongEcho(
        inL: FloatArray,
        inR: FloatArray,
        delay: Int,
        feedback: Double,
        taps: Int,
        length: Int,
    ): StereoPcm {
        val outL = FloatArray(length)
        val outR = FloatArray(length)
        var tapL = inL.copyOf()
        var tapR = inR.copyOf()
        for (k in 1..taps) {
            val off = k * delay
            if (off >= length) break
            val cutoff = max(1500.0, 6000.0 - 700.0 * k)
            tapL = lowPass(highPass(tapL, 400.0), cutoff)
            tapR = lowPass(highPass(tapR, 400.0), cutoff)
            val g = feedback.toFloat()
            for (i in tapL.indices) {
                tapL[i] *= g
                tapR[i] *= g
            }
            // Odd repeats swap sides: left-right-left ping-pong.
            val (toL, toR) = if (k % 2 == 1) tapR to tapL else tapL to tapR
            for (i in toL.indices) {
                val o = i + off
                if (o >= length) break
                outL[o] += toL[i]
                outR[o] += toR[i]
            }
        }
        return StereoPcm(outL, outR)
    }

    private fun lowPass(
        x: FloatArray,
        hz: Double,
    ): FloatArray {
        val c = (1 - kotlin.math.exp(-2 * PI * hz / SR)).toFloat()
        val y = FloatArray(x.size)
        var s = 0f
        for (i in x.indices) {
            s += c * (x[i] - s)
            y[i] = s
        }
        return y
    }

    private fun highPass(
        x: FloatArray,
        hz: Double,
    ): FloatArray {
        val lp = lowPass(x, hz)
        return FloatArray(x.size) { x[it] - lp[it] }
    }

    private fun sq(v: Float): Double = v.toDouble() * v

    private fun scaled(
        pcm: StereoPcm,
        g: Double,
    ): StereoPcm {
        val gf = g.toFloat()
        return StereoPcm(FloatArray(pcm.frames) { pcm.left[it] * gf }, FloatArray(pcm.frames) { pcm.right[it] * gf }, pcm.sampleRate)
    }

    /** Look-ahead (5 ms) peak limiter with a 200 ms release; untouched when nothing exceeds [ceiling]. */
    private fun limit(
        pcm: StereoPcm,
        ceiling: Float,
        upTo: Int = pcm.frames,
    ) {
        if (DjDsp.peak(pcm) <= ceiling) return
        val n = min(upTo, pcm.frames)
        val look = SR / 200
        val need = FloatArray(n) { i -> min(1f, ceiling / max(1e-9f, max(abs(pcm.left[i]), abs(pcm.right[i])))) }
        // Minimum over the look-ahead window, then attack over it and release afterwards.
        val target = FloatArray(n)
        val dq = ArrayDeque<Int>()
        for (i in n - 1 downTo 0) {
            while (dq.isNotEmpty() && need[dq.last()] >= need[i]) dq.removeLast()
            dq.addLast(i)
            while (dq.first() > i + look) dq.removeFirst()
            target[i] = need[dq.first()]
        }
        val release = (1 - 1.0 / (0.2 * SR)).toFloat()
        val attack = (1 - 1.0 / look).toFloat()
        var g = 1f
        for (i in 0 until n) {
            val t = target[i]
            g = if (t < g) min(g * attack + t * (1 - attack), g) else g * release + t * (1 - release)
            g = min(g, need[i])
            pcm.left[i] *= g
            pcm.right[i] *= g
        }
        // Past [upTo] the audio must stay B's own: any reduction still in force eases back to
        // exactly 1 over 0.3 s instead of jumping.
        val ease = min(pcm.frames - n, (0.3 * SR).toInt())
        for (j in 0 until ease) {
            val gj = g + (1 - g) * (j + 1).toFloat() / ease
            pcm.left[n + j] *= gj
            pcm.right[n + j] *= gj
        }
    }

    private fun fmt(
        v: Double,
        digits: Int = 1,
    ): String {
        val p = 10.0.pow(digits)
        val r = (v * p).roundToInt() / p
        return r.toString()
    }
}
