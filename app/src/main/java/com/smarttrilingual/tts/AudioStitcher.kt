package com.smarttrilingual.tts

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Turns raw float samples from a model into click-free 16-bit PCM that can be
 * stitched and streamed to the Android TTS framework.
 */
object AudioStitcher {

    /** Anything quieter than this is treated as silence and trimmed at run edges. */
    private const val SILENCE_THRESHOLD = 0.004f

    /** Boundary fade length to avoid clicks when runs are joined. */
    private const val FADE_MS = 5

    /** Short pause inserted between two language runs. */
    const val INTER_RUN_GAP_MS = 24

    /**
     * Full chain for one run: resample to [targetRate], trim near-silence and
     * apply a 5 ms fade-in / fade-out.
     */
    fun prepare(samples: FloatArray, sourceRate: Int, targetRate: Int = TtsEngineManager.TARGET_SAMPLE_RATE): FloatArray {
        if (samples.isEmpty()) return samples
        val resampled = resample(samples, sourceRate, targetRate)
        val trimmed = trimSilence(resampled)
        return applyFades(trimmed, targetRate, FADE_MS)
    }

    /** Linear-interpolation resampler. Returns the input when rates already match. */
    fun resample(samples: FloatArray, fromRate: Int, toRate: Int): FloatArray {
        if (fromRate == toRate || fromRate <= 0 || toRate <= 0 || samples.isEmpty()) return samples
        val outLength = ((samples.size.toLong() * toRate) / fromRate).toInt().coerceAtLeast(1)
        val out = FloatArray(outLength)
        val step = fromRate.toDouble() / toRate.toDouble()
        for (i in 0 until outLength) {
            val pos = i * step
            val index = pos.toInt()
            val frac = (pos - index).toFloat()
            val a = samples[index]
            val b = if (index + 1 < samples.size) samples[index + 1] else a
            out[i] = a + (b - a) * frac
        }
        return out
    }

    /** Removes leading and trailing samples below [SILENCE_THRESHOLD]. */
    fun trimSilence(samples: FloatArray, threshold: Float = SILENCE_THRESHOLD): FloatArray {
        var start = 0
        var end = samples.size - 1
        while (start <= end && abs(samples[start]) < threshold) start++
        while (end >= start && abs(samples[end]) < threshold) end--
        if (start > end) return FloatArray(0)
        return if (start == 0 && end == samples.size - 1) samples else samples.copyOfRange(start, end + 1)
    }

    /** Applies a short linear fade-in and fade-out so starts and joins do not click. */
    fun applyFades(samples: FloatArray, sampleRate: Int, fadeMs: Int = FADE_MS): FloatArray {
        if (samples.size < 2 || fadeMs <= 0) return samples
        val out = samples.copyOf()
        val fade = ((sampleRate.toLong() * fadeMs) / 1000L).toInt().coerceAtLeast(1)
        val n = minOf(fade, out.size / 2)
        for (i in 0 until n) {
            val gain = i.toFloat() / n.toFloat()
            out[i] *= gain
            out[out.size - 1 - i] *= gain
        }
        return out
    }

    /** Prepends a short silence to [samples]. */
    fun prependSilence(samples: FloatArray, sampleRate: Int, gapMs: Int): FloatArray {
        if (gapMs <= 0 || samples.isEmpty()) return samples
        val gap = ((sampleRate.toLong() * gapMs) / 1000L).toInt().coerceAtLeast(1)
        val out = FloatArray(gap + samples.size)
        samples.copyInto(out, destinationOffset = gap)
        return out
    }

    /** Converts float samples in [-1, 1] to little-endian 16-bit PCM. */
    fun toPcm16(samples: FloatArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        var j = 0
        for (sample in samples) {
            val clamped = sample.coerceIn(-1f, 1f)
            val value = (clamped * 32767f).roundToInt().coerceIn(-32768, 32767)
            out[j++] = (value and 0xFF).toByte()
            out[j++] = ((value shr 8) and 0xFF).toByte()
        }
        return out
    }
}
