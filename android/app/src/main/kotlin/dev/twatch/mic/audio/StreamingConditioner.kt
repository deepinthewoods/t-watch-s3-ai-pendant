package dev.twatch.mic.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Real-time counterpart of [AudioConditioner] for audio that is still being recorded (live transcription). Pure
 * Kotlin, stateful, chunk-size independent: feeding the same bytes in any chunking yields the same output.
 *
 * A clip is not known in advance, so the batch algorithm's global statistics are replaced by running ones:
 *  1. **DC removal**: a one-pole tracker ([DC_TIME_CONSTANT_S]) seeded with the first sample, so there is no start-up
 *     step into the filter. It is deliberately slow; the high-pass below removes what it misses.
 *  2. **High-pass**: the same 100 Hz 2nd-order Butterworth biquad as the batch path, carried across chunks.
 *  3. **Mute + fade-in** by absolute sample index: [AudioConditioner.MUTE_MS] of silence then the same raised-cosine
 *     fade, so the hardware start-up transient never reaches the recognizer.
 *  4. **AGC**: a peak follower (instant attack, [RELEASE_TIME_CONSTANT_S] release) stands in for the batch 99.9th
 *     percentile. The gain brings the followed peak to [AudioConditioner.TARGET_PEAK_DBFS], capped at
 *     +[AudioConditioner.MAX_GAIN_DB], with the cap fading in smoothly above [AudioConditioner.NOISE_ONLY_PEAK] (unity
 *     at or below it) so room noise is not boosted. Gain falls instantly (no overshoot on a loud
 *     onset) and rises with a short [GAIN_RISE_TIME_CONSTANT_S] (20 ms) so the first word after silence is not left at unity gain.
 *  5. **Soft limiter**: [AudioConditioner.softLimit].
 *
 * The audio that is stored and played back is still produced by the batch [AudioConditioner]; this class only feeds
 * the live recognizer, so it can afford to differ slightly (the AGC reacts to what it has heard so far).
 */
class StreamingConditioner(sampleRate: Int = 16000) {
    private val fs = if (sampleRate in 4000..192000) sampleRate else 16000
    private val mute = (AudioConditioner.MUTE_MS.toLong() * fs / 1000).toInt()
    private val fade = (AudioConditioner.FADE_IN_MS.toLong() * fs / 1000).toInt()

    private val dcAlpha = 1.0 - exp(-1.0 / (DC_TIME_CONSTANT_S * fs))
    private val peakDecay = exp(-1.0 / (RELEASE_TIME_CONSTANT_S * fs))
    private val gainRise = 1.0 - exp(-1.0 / (GAIN_RISE_TIME_CONSTANT_S * fs))
    private val maxGain = 10.0.pow(AudioConditioner.MAX_GAIN_DB / 20.0)
    private val targetPeak = FULL_SCALE * 10.0.pow(AudioConditioner.TARGET_PEAK_DBFS / 20.0)

    // high-pass biquad state
    private val b0: Double
    private val b1: Double
    private val b2: Double
    private val a1: Double
    private val a2: Double
    private var x1 = 0.0
    private var x2 = 0.0
    private var y1 = 0.0
    private var y2 = 0.0

    private var dc = 0.0
    private var peak = 0.0
    private var gain = 1.0
    private var index = 0L
    private var carry = -1 // low byte of a sample split across two chunks, or -1

    init {
        val w0 = 2 * PI * AudioConditioner.HIGH_PASS_HZ / fs
        val alpha = sin(w0) / (2 * (1.0 / sqrt(2.0)))
        val c = cos(w0)
        val a0 = 1 + alpha
        b0 = (1 + c) / 2 / a0
        b1 = -(1 + c) / a0
        b2 = b0
        a1 = -2 * c / a0
        a2 = (1 - alpha) / a0
    }

    /** Total conditioned samples produced so far. */
    val samplesProcessed: Long get() = index

    /**
     * Conditions the next chunk of 16-bit little-endian mono PCM. A trailing odd byte is held back until the next
     * call, so the output can be up to one sample shorter or longer than the input; over a whole clip the total
     * matches.
     */
    fun process(pcm: ByteArray, offset: Int = 0, length: Int = pcm.size - offset): ByteArray {
        val total = length + (if (carry >= 0) 1 else 0)
        val samples = total / 2
        val out = ByteArray(samples * 2)
        var inPos = offset
        val end = offset + length
        for (s in 0 until samples) {
            val lo: Int
            if (carry >= 0) {
                lo = carry
                carry = -1
            } else {
                lo = pcm[inPos++].toInt() and 0xFF
            }
            val hi = pcm[inPos++].toInt()
            val v = conditionSample(((hi shl 8) or lo).toShort().toDouble())
            out[2 * s] = v.toByte()
            out[2 * s + 1] = (v shr 8).toByte()
        }
        if (inPos < end) carry = pcm[inPos].toInt() and 0xFF
        return out
    }

    private fun conditionSample(raw: Double): Int {
        // 1. DC
        if (index == 0L) dc = raw else dc += dcAlpha * (raw - dc)
        val x0 = raw - dc
        // 2. high-pass
        val y0 = b0 * x0 + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
        x2 = x1; x1 = x0
        y2 = y1; y1 = y0
        var v = y0
        // 3. mute + fade-in
        val i = index++
        v = when {
            i < mute -> 0.0
            i < mute + fade -> v * (0.5 - 0.5 * cos(PI * (i - mute + 0.5) / fade))
            else -> v
        }
        // 4. AGC. The follower only listens after the mute so the start-up transient can't set the gain.
        val a = abs(v)
        if (i >= mute) peak = if (a > peak) a else peak * peakDecay
        val wanted = min(targetPeak / peak.coerceAtLeast(1.0), noiseAwareGainCap(peak))
        gain = if (wanted < gain) wanted else gain + (wanted - gain) * gainRise
        // 5. limiter + convert
        val limited = AudioConditioner.softLimit(v * gain / FULL_SCALE) * FULL_SCALE
        return limited.roundToInt().coerceIn(-32767, 32767)
    }

    /**
     * Largest gain allowed for a followed peak. Unity below [AudioConditioner.NOISE_ONLY_PEAK]; between that and
     * [SPEECH_PEAK_FACTOR] times it the cap rises smoothly (log-linearly) to +36 dB. A hard step there would let a
     * single noise outlier just above the threshold switch the gain from x1 to x63 (heard as a burst of hiss).
     */
    private fun noiseAwareGainCap(peak: Double): Double {
        val lo = AudioConditioner.NOISE_ONLY_PEAK
        val hi = lo * SPEECH_PEAK_FACTOR
        if (peak <= lo) return 1.0
        if (peak >= hi) return maxGain
        return maxGain.pow((peak - lo) / (hi - lo))
    }

    companion object {
        /** Followed peaks at or above NOISE_ONLY_PEAK x this are treated as speech (full gain allowed). */
        const val SPEECH_PEAK_FACTOR = 3.0
        const val DC_TIME_CONSTANT_S = 0.5
        const val RELEASE_TIME_CONSTANT_S = 1.5
        const val GAIN_RISE_TIME_CONSTANT_S = 0.02
        private const val FULL_SCALE = 32767.0
    }
}
