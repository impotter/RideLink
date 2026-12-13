package com.ridelink.audio.dsp

import kotlin.math.log10
import kotlin.math.sqrt

/** Fixed audio formats used throughout RIDE LINK. */
object AudioFormats {
    /** Voice: wideband mono, matches HFP mSBC (16 kHz) and is resampled by Android for CVSD (8 kHz) headsets. */
    const val VOICE_RATE = 16_000
    const val VOICE_FRAME_MS = 20
    const val VOICE_FRAME_SAMPLES = VOICE_RATE * VOICE_FRAME_MS / 1000 // 320

    /** Music: full-band stereo, the shared stream format. */
    const val MUSIC_RATE = 48_000
    const val MUSIC_CHANNELS = 2
    const val MUSIC_FRAME_MS = 20
    const val MUSIC_FRAME_SAMPLES = MUSIC_RATE * MUSIC_FRAME_MS / 1000 // 960 per channel
}

object Pcm {
    fun rms(pcm: ShortArray, len: Int = pcm.size): Double {
        if (len == 0) return 0.0
        var acc = 0.0
        for (i in 0 until len) { val s = pcm[i].toDouble(); acc += s * s }
        return sqrt(acc / len)
    }

    fun dbfs(rms: Double): Double = if (rms <= 0.5) -96.0 else 20 * log10(rms / 32768.0)

    fun peakDbfs(pcm: ShortArray, len: Int = pcm.size): Double {
        var p = 0
        for (i in 0 until len) { val a = kotlin.math.abs(pcm[i].toInt()); if (a > p) p = a }
        return dbfs(p.toDouble())
    }

    fun clip(v: Float): Short {
        // Soft knee above ~-3 dBFS so stacked voices + music never hard-clip in the helmet.
        val x = v / 32768f
        val y = if (x > 0.7f) 0.7f + (1 - 0.7f) * kotlin.math.tanh((x - 0.7f) / 0.3f)
        else if (x < -0.7f) -0.7f - (1 - 0.7f) * kotlin.math.tanh((-x - 0.7f) / 0.3f)
        else x
        return (y * 32767f).toInt().coerceIn(-32768, 32767).toShort()
    }

    /** 16 kHz mono -> 48 kHz (stereo when [stereo]) by linear interpolation. */
    fun upsample3(src: ShortArray, srcLen: Int, stereo: Boolean, out: FloatArray, gain: Float = 1f) {
        val ch = if (stereo) 2 else 1
        for (i in 0 until srcLen) {
            val a = src[i].toFloat()
            val b = if (i + 1 < srcLen) src[i + 1].toFloat() else a
            for (k in 0 until 3) {
                val v = (a + (b - a) * (k / 3f)) * gain
                val o = (i * 3 + k) * ch
                out[o] += v
                if (stereo) out[o + 1] += v
            }
        }
    }

    /** 48 kHz interleaved (1 or 2 ch) -> 16 kHz mono, 3-tap box filter + decimate. */
    fun downmixDecimate3(src: ShortArray, srcFrames: Int, srcChannels: Int, out: FloatArray, gain: Float = 1f) {
        val outFrames = srcFrames / 3
        for (o in 0 until outFrames) {
            var acc = 0f
            for (k in 0 until 3) {
                val f = o * 3 + k
                if (srcChannels == 2) acc += (src[f * 2] + src[f * 2 + 1]) * 0.5f
                else acc += src[f].toFloat()
            }
            out[o] += acc / 3f * gain
        }
    }
}

/** Generic linear resampler for odd source rates (e.g. 44.1 kHz music files -> 48 kHz). */
class LinearResampler(private val inRate: Int, private val outRate: Int, private val channels: Int) {
    private var pos = 0.0
    private val last = FloatArray(channels)

    fun process(input: ShortArray, inFrames: Int): ShortArray {
        if (inRate == outRate) return input.copyOf(inFrames * channels)
        val step = inRate.toDouble() / outRate
        val out = ArrayList<Short>((inFrames * outRate / inRate + 2) * channels)
        while (pos < inFrames) {
            val i = pos.toInt()
            val frac = (pos - i).toFloat()
            for (c in 0 until channels) {
                val a = if (i == 0) last[c] else input[(i - 1) * channels + c].toFloat()
                val b = input[i * channels + c].toFloat()
                out.add((a + (b - a) * frac).toInt().toShort())
            }
            pos += step
        }
        pos -= inFrames
        for (c in 0 until channels) last[c] = input[(inFrames - 1) * channels + c].toFloat()
        return out.toShortArray()
    }
}
