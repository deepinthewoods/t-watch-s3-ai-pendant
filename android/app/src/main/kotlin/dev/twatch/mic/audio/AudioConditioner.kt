package dev.twatch.mic.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Cleans up clips from the T-Watch's PDM microphone (SPM1423) before they are transcribed or played back.
 * Pure Kotlin (no Android classes). Input and output are 16-bit little-endian mono PCM, same length.
 *
 * Measured on real clips: speech is very quiet (~ -50 dBFS, speech-band RMS 40..560 of 32767, noise floor RMS ~5-7),
 * there is a constant DC offset of about -1450, and the decimation filter leaves a large low-frequency start-up
 * transient (peaks of +-18000) that decays over roughly the first 50-300 ms.
 *
 * Pipeline, in order:
 *  1. **DC removal**: subtract the clip's mean, estimated *after* the start-up transient ([DC_ESTIMATE_SKIP_MS]) so the
 *     transient doesn't bias it (whole clip if it is too short for that).
 *  2. **High-pass**, 2nd-order Butterworth biquad at [HIGH_PASS_HZ]: removes residual DC drift and the low-frequency
 *     part of the transient (the transient is almost entirely below 100 Hz) while leaving speech (>~ 100 Hz) intact.
 *  3. **Transient mute + fade-in**: the first [MUTE_MS] are silenced, then a raised-cosine fade-in over [FADE_IN_MS].
 *     After step 2 the transient is already mostly gone by ~40 ms; the generous 120 ms mute is insurance. Speech that
 *     starts after 150 ms is untouched.
 *  4. **Gain normalisation**: gain so the [PEAK_PERCENTILE] absolute sample (measured after the fade) lands at
 *     [TARGET_PEAK_DBFS]. A percentile instead of the true maximum keeps one click from dictating the gain. Capped at
 *     +[MAX_GAIN_DB] so very quiet clips are not blown up into hiss; clips whose measured peak is below
 *     [NOISE_ONLY_PEAK] (noise floor p99.9 measured ~25-30, quietest real speech ~300) are treated as silence and left at
 *     unity gain.
 *  5. **Soft limiter** ([softLimit]): linear up to [LIMITER_KNEE] of full scale, then a tanh roll-off asymptotic to
 *     full scale, so the loudest 0.1% of samples never hard-clip.
 *
 * Re-running on already conditioned audio is harmless (the gain comes out ~0 dB), so retries can simply reprocess.
 */
object AudioConditioner {
    /** Bump when the algorithm or its constants change; stored clips with an older version are reprocessed. */
    const val VERSION = 1

    const val HIGH_PASS_HZ = 100.0
    /** Start-up transient is silenced for this long. */
    const val MUTE_MS = 120
    /** Raised-cosine fade-in after the mute. */
    const val FADE_IN_MS = 30
    /** The DC estimate ignores this much of the start (transient) when the clip is long enough. */
    const val DC_ESTIMATE_SKIP_MS = 300

    const val PEAK_PERCENTILE = 0.999
    const val TARGET_PEAK_DBFS = -3.0
    /** +36 dB = x63. Quiet real speech (p99.9 ~300) still reaches about -5 dBFS; noise-only clips are not boosted more. */
    const val MAX_GAIN_DB = 36.0
    /** Measured peaks below this (sample units, about -60 dBFS) are considered noise only: no gain applied. */
    const val NOISE_ONLY_PEAK = 100.0
    /** Fraction of full scale where the soft limiter starts to compress. */
    const val LIMITER_KNEE = 0.8

    private const val FULL_SCALE = 32767.0

    class Result(
        val pcm: ByteArray,
        /** Applied gain in dB (0 for noise-only clips and empty input). */
        val gainDb: Double,
        /** The DC offset that was removed (sample units). */
        val dcOffset: Double,
        /** Measured [PEAK_PERCENTILE] absolute sample after DC removal / high-pass / mute (sample units). */
        val measuredPeak: Double,
    )

    fun process(pcm: ByteArray, sampleRate: Int = 16000): Result {
        val n = pcm.size / 2
        val sampleRate = if (sampleRate in 4000..192000) sampleRate else 16000 // guard against a bogus header value
        val x = DoubleArray(n) { i -> ((pcm[2 * i].toInt() and 0xFF) or (pcm[2 * i + 1].toInt() shl 8)).toShort().toDouble() }
        if (n == 0) return Result(ByteArray(0), 0.0, 0.0, 0.0)

        // 1. DC removal
        val skip = ms(DC_ESTIMATE_SKIP_MS, sampleRate)
        val from = if (n > 2 * skip) skip else 0
        var sum = 0.0
        for (i in from until n) sum += x[i]
        val dc = sum / (n - from)
        for (i in 0 until n) x[i] -= dc

        // 2. High-pass
        Biquad.highPass(HIGH_PASS_HZ, sampleRate.toDouble()).processInPlace(x)

        // 3. Mute + fade-in
        val mute = ms(MUTE_MS, sampleRate)
        val fade = ms(FADE_IN_MS, sampleRate)
        for (i in 0 until min(n, mute)) x[i] = 0.0
        for (i in mute until min(n, mute + fade)) {
            x[i] *= 0.5 - 0.5 * cos(PI * (i - mute + 0.5) / fade)
        }

        // 4. Gain
        val bodyStart = min(n, mute + fade)
        val peak = percentileAbs(x, bodyStart, n, PEAK_PERCENTILE)
        val gain = if (peak < NOISE_ONLY_PEAK) {
            1.0
        } else {
            min(FULL_SCALE * dbToLin(TARGET_PEAK_DBFS) / peak, dbToLin(MAX_GAIN_DB))
        }

        // 5. Soft limit and convert
        val out = ByteArray(n * 2)
        for (i in 0 until n) {
            val v = (softLimit(x[i] * gain / FULL_SCALE) * FULL_SCALE).roundToInt().coerceIn(-32767, 32767)
            out[2 * i] = v.toByte()
            out[2 * i + 1] = (v shr 8).toByte()
        }
        return Result(out, 20 * log10(gain), dc, peak)
    }

    /**
     * Soft limiter on a normalised sample (full scale = 1.0). Identity up to [LIMITER_KNEE], then compresses
     * smoothly (continuous value and slope at the knee) towards, but never above, 1.0. Odd and monotonic.
     */
    fun softLimit(v: Double): Double {
        val a = abs(v)
        if (a <= LIMITER_KNEE) return v
        val room = 1.0 - LIMITER_KNEE
        val limited = LIMITER_KNEE + room * tanh((a - LIMITER_KNEE) / room)
        return if (v < 0) -limited else limited
    }

    private fun ms(millis: Int, sampleRate: Int) = (millis.toLong() * sampleRate / 1000).toInt()

    private fun dbToLin(db: Double) = 10.0.pow(db / 20.0)

    /** The [p] quantile of |x[from until to]|, using an integer histogram (O(n)). 0 for an empty range. */
    private fun percentileAbs(x: DoubleArray, from: Int, to: Int, p: Double): Double {
        val count = to - from
        if (count <= 0) return 0.0
        val hist = IntArray(MAX_BIN + 1)
        for (i in from until to) hist[min(abs(x[i]).roundToInt(), MAX_BIN)]++
        val threshold = (p * count).toLong().coerceAtLeast(1)
        var cum = 0L
        for (b in 0..MAX_BIN) {
            cum += hist[b]
            if (cum >= threshold) return b.toDouble()
        }
        return MAX_BIN.toDouble()
    }

    private const val MAX_BIN = 65535

    /** Direct-form-I biquad (RBJ cookbook high-pass, Butterworth Q). */
    private class Biquad(
        private val b0: Double, private val b1: Double, private val b2: Double,
        private val a1: Double, private val a2: Double,
    ) {
        fun processInPlace(x: DoubleArray) {
            var x1 = 0.0
            var x2 = 0.0
            var y1 = 0.0
            var y2 = 0.0
            for (i in x.indices) {
                val x0 = x[i]
                val y0 = b0 * x0 + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
                x2 = x1; x1 = x0
                y2 = y1; y1 = y0
                x[i] = y0
            }
        }

        companion object {
            fun highPass(cutoffHz: Double, sampleRate: Double): Biquad {
                val w0 = 2 * PI * cutoffHz / sampleRate
                val q = 1.0 / sqrt(2.0)
                val alpha = sin(w0) / (2 * q)
                val c = cos(w0)
                val a0 = 1 + alpha
                return Biquad(
                    (1 + c) / 2 / a0, -(1 + c) / a0, (1 + c) / 2 / a0,
                    -2 * c / a0, (1 - alpha) / a0,
                )
            }
        }
    }
}
