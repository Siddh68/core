package com.maxrave.domain.mediaservice.djmix

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.test.Test

/**
 * Listening harness for the DJ styles: renders A→B in every [DjStyle] with the real renderer, as
 * the player would hear it (20 s of A before the segment, the segment, 20 s of B after), to WAV.
 * Runs only when DJSTYLE_A and DJSTYLE_B point at interleaved 44.1 kHz stereo float32 files
 * (`ffmpeg -i song -f f32le -ac 2 -ar 44100 a.f32`) and DJSTYLE_OUT at a folder.
 */
class DjStyleListening {
    private val sr = DjDsp.SAMPLE_RATE

    @Test
    fun renderEveryStyle() {
        val aFile = System.getenv("DJSTYLE_A")?.let(::File) ?: return
        val bFile = System.getenv("DJSTYLE_B")?.let(::File) ?: return
        val out = System.getenv("DJSTYLE_OUT")?.let(::File) ?: return
        out.mkdirs()
        val a = read(aFile)
        val b = read(bFile)
        val ia = DjTrackAnalyzer.analyze(a)
        val ib = DjTrackAnalyzer.analyze(b)
        println("A ${ia.bpm} bpm ${ia.keyName} perc ${ia.percussiveRatio}; B ${ib.bpm} bpm ${ib.keyName} perc ${ib.percussiveRatio}")
        println("B firstSound ${ib.firstSoundSec} fullStrength ${ib.fullStrengthSec} firstBeats ${ib.beats.take(4)} beats ${ib.beats.size}")
        println("auto weights ${DjStyleChooser.weights(ia.matchTraits(), ib.matchTraits())}")
        val recipe =
            com.maxrave.domain.live.LiveConfig.decode(
                """{"dj":{"recipes":[{"name":"sweep-swap","beats":16,
                  "a":{"lowH":[[0,1],[12,1],[12.5,0]],"lowP":[[0,1],[12,1],[12.5,0]],"midH":[[0,1],[16,0]],"midP":[[0,1],[16,0]],"highH":[[0,1],[8,0.3],[16,0]],"highP":[[0,1],[8,0.3],[16,0]]},
                  "b":{"highH":[[0,0],[4,0.9]],"highP":[[0,0],[4,0.9]],"midH":[[8,0],[16,0.8]],"midP":[[8,0],[16,0.8]]},
                  "echo":{"from":15,"to":16,"level":0.7}}]}}""",
            )!!.dj!!.recipes.single()
        for ((style, rec) in DjStyle.entries.map { it to null } + listOf(DjStyle.BLEND to recipe)) {
            val opts = DjTransitionOptions(style = style, recipe = rec)
            val plan = DjTransitionRenderer.plan(ia, ib, opts)
            val r = DjTransitionRenderer.render(plan, a.slice(plan.aWindowFrom, plan.aWindowTo), b.slice(plan.bWindowFrom, plan.bWindowTo), ia, ib, opts)
            val pre = 20 * sr
            val post = 20 * sr
            val aFrom = r.aStartFrame - pre
            val total = pre + r.pcm.frames + post
            val l = FloatArray(total)
            val rr = FloatArray(total)
            for (i in 0 until pre) {
                val j = aFrom + i
                if (j in 0 until a.frames) {
                    l[i] = a.left[j]
                    rr[i] = a.right[j]
                }
            }
            r.pcm.left.copyInto(l, pre)
            r.pcm.right.copyInto(rr, pre)
            for (i in 0 until post) {
                val j = r.bResumeFrame + i
                if (j in 0 until b.frames) {
                    l[pre + r.pcm.frames + i] = b.left[j]
                    rr[pre + r.pcm.frames + i] = b.right[j]
                }
            }
            // The hand-over pad must be B's own audio, sample for sample (after the limiter's ease).
            val padFrames = (DjTransitionRenderer.HANDOVER_PAD_SEC * sr).toInt()
            var maxDiff = 0f
            for (j in (0.4 * sr).toInt() until padFrames) {
                val seg = r.pcm.frames - padFrames + j
                val src = r.bResumeFrame - padFrames + j
                maxDiff = maxOf(maxDiff, kotlin.math.abs(r.pcm.left[seg] - b.left[src]), kotlin.math.abs(r.pcm.right[seg] - b.right[src]))
            }
            val label = rec?.let { "recipe ${it.name}" } ?: style.name
            println("$label: hand-over pad max difference from B = $maxDiff")
            val mixAt = (pre + r.blendStart).toDouble() / sr
            val dropAt = mixAt + r.blendLength.toDouble() / sr
            println("$label: mix from ${fmt(mixAt)} s, drop at ${fmt(dropAt)} s, segment ${fmt(r.pcm.frames.toDouble() / sr)} s; ${r.summary}")
            writeWav(File(out, "kotlin-${label.lowercase().replace(' ', '-')}.wav"), StereoPcm(l, rr))
        }
    }

    private fun fmt(v: Double) = ((v * 10).roundToInt() / 10.0).toString()

    private fun read(f: File): StereoPcm {
        val bytes = f.readBytes()
        val fb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        val data = FloatArray(fb.remaining())
        fb.get(data)
        return StereoPcm.fromInterleaved(data)
    }

    private fun writeWav(
        f: File,
        pcm: StereoPcm,
    ) {
        val n = pcm.frames
        val buf = ByteBuffer.allocate(44 + n * 4).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray()).putInt(36 + n * 4).put("WAVE".toByteArray())
        buf.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(2).putInt(sr).putInt(sr * 4).putShort(4).putShort(16)
        buf.put("data".toByteArray()).putInt(n * 4)
        for (i in 0 until n) {
            buf.putShort((min(1f, maxOf(-1f, pcm.left[i])) * 32767).roundToInt().toShort())
            buf.putShort((min(1f, maxOf(-1f, pcm.right[i])) * 32767).roundToInt().toShort())
        }
        RandomAccessFile(f, "rw").use { it.setLength(0); it.write(buf.array()) }
    }
}
