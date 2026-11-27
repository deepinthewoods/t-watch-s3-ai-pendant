package dev.twatch.mic.audio

import dev.twatch.mic.data.Wav
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

class AudioConditionerTest {
    private val rate = 16000

    private fun toPcm(x: DoubleArray): ByteArray {
        val out = ByteArray(x.size * 2)
        for (i in x.indices) {
            val v = Math.round(x[i]).toInt().coerceIn(-32768, 32767)
            out[2 * i] = v.toByte()
            out[2 * i + 1] = (v shr 8).toByte()
        }
        return out
    }

    private fun samples(pcm: ByteArray) =
        IntArray(pcm.size / 2) { ((pcm[2 * it].toInt() and 0xFF) or (pcm[2 * it + 1].toInt() shl 8)).toShort().toInt() }

    private fun rms(s: IntArray, from: Int = 0, to: Int = s.size): Double {
        var acc = 0.0
        for (i in from until to) acc += s[i].toDouble() * s[i]
        return sqrt(acc / (to - from))
    }

    private fun mean(s: IntArray, from: Int, to: Int): Double = (from until to).sumOf { s[it].toDouble() } / (to - from)

    private fun p999(s: IntArray, from: Int): Int =
        s.drop(from).map { abs(it) }.sorted().let { it[(it.size * 0.999).toInt().coerceAtMost(it.size - 1)] }

    private fun dbfs(v: Double) = 20 * log10(v / 32767.0)

    /** A synthetic clip like the real watch's: DC -1450, decaying low-frequency start-up transient, noise, a tone. */
    private fun watchLikeClip(
        seconds: Double = 3.0,
        toneAmp: Double = 800.0,
        toneStartMs: Int = 1000,
        noiseRms: Double = 6.0,
        seed: Long = 1,
    ): DoubleArray {
        val n = (seconds * rate).toInt()
        val rnd = Random(seed)
        return DoubleArray(n) { i ->
            val t = i.toDouble() / rate
            var v = -1450.0 + rnd.nextGaussian() * noiseRms
            v += 15000.0 * Math.exp(-t / 0.05) * sin(2 * PI * 20 * t + 0.4) // transient, well below 100 Hz
            if (i >= toneStartMs * rate / 1000) v += toneAmp * sin(2 * PI * 440 * t)
            v
        }
    }

    @Test fun dcIsRemoved() {
        val r = AudioConditioner.process(toPcm(watchLikeClip()))
        val s = samples(r.pcm)
        assertEquals(-1450.0, r.dcOffset, 150.0) // reports roughly what it removed
        // mean over the body (after mute/fade) is ~0, tiny relative to the signal
        val m = mean(s, rate / 2, s.size)
        assertTrue("mean=$m", abs(m) < 0.01 * rms(s, rate / 2, s.size))
    }

    @Test fun startupTransientIsMuted() {
        val s = samples(AudioConditioner.process(toPcm(watchLikeClip())).pcm)
        val mute = AudioConditioner.MUTE_MS * rate / 1000
        val fade = AudioConditioner.FADE_IN_MS * rate / 1000
        for (i in 0 until mute) assertEquals("sample $i", 0, s[i])
        // fade-in region is monotonically bounded by the body's level, and body after it is live noise (non-zero)
        assertTrue((mute + fade until mute + fade + 400).any { s[it] != 0 })
        // whatever remains in the first 150 ms stays far below the speech level (the raw transient was +-15000 against
        // speech of +-800, i.e. ~19x louder than the speech)
        val speechPeak = p999(s, mute + fade)
        assertTrue((0 until mute + fade).all { abs(s[it]) < 0.3 * speechPeak })
    }

    @Test fun speechStartingRightAfterTheMuteSurvives() {
        // tone begins at 200 ms, i.e. shortly after the 150 ms mute + fade
        val withLate = samples(AudioConditioner.process(toPcm(watchLikeClip(toneStartMs = 200))).pcm)
        val a = (0.25 * rate).toInt()
        val b = (0.5 * rate).toInt()
        val early = rms(withLate, a, b)
        val later = rms(withLate, (1.5 * rate).toInt(), (1.75 * rate).toInt())
        assertTrue("early=$early later=$later", early > 0.8 * later)
    }

    @Test fun gainTargetsPeakWithinCap() {
        // tone amplitude 2000 -> p99.9 ~2000 -> gain ~11.6 (21 dB), below the cap
        val r = AudioConditioner.process(toPcm(watchLikeClip(toneAmp = 2000.0)))
        assertTrue("gain=${r.gainDb}", r.gainDb in 19.0..23.0)
        assertTrue(r.gainDb <= AudioConditioner.MAX_GAIN_DB)
        val p = p999(samples(r.pcm), (AudioConditioner.MUTE_MS + AudioConditioner.FADE_IN_MS) * rate / 1000)
        assertEquals(AudioConditioner.TARGET_PEAK_DBFS, dbfs(p.toDouble()), 1.0)
    }

    @Test fun gainIsCapped() {
        // tone amplitude 200 would need ~41 dB; must stop at the cap
        val r = AudioConditioner.process(toPcm(watchLikeClip(toneAmp = 200.0)))
        assertEquals(AudioConditioner.MAX_GAIN_DB, r.gainDb, 0.01)
    }

    @Test fun loudSignalIsAttenuatedNotAmplified() {
        val r = AudioConditioner.process(toPcm(watchLikeClip(toneAmp = 30000.0)))
        assertTrue("gain=${r.gainDb}", r.gainDb < 0)
    }

    @Test fun neverClipsEvenWithSpikes() {
        val x = watchLikeClip(toneAmp = 1000.0)
        // a handful of very loud spikes, far above the 99.9th percentile
        for (k in 0 until 20) x[20000 + k * 50] += 30000.0 * if (k % 2 == 0) 1 else -1
        val s = samples(AudioConditioner.process(toPcm(x)).pcm)
        assertTrue(s.all { it in -32767..32767 })
        // the spikes are compressed smoothly rather than flat-topped: far fewer samples sit on the rail than spikes
        assertTrue(s.count { abs(it) == 32767 } <= 20)
    }

    @Test fun softLimiterIsIdentityBelowKneeMonotonicAndBounded() {
        val knee = AudioConditioner.LIMITER_KNEE
        assertEquals(0.5, AudioConditioner.softLimit(0.5), 1e-12)
        assertEquals(-0.3, AudioConditioner.softLimit(-0.3), 1e-12)
        assertEquals(knee, AudioConditioner.softLimit(knee), 1e-12)
        assertEquals(knee + 1e-6, AudioConditioner.softLimit(knee + 1e-6), 1e-6) // continuous, slope 1
        var prev = -2.0
        var v = -20.0
        while (v <= 20.0) {
            val y = AudioConditioner.softLimit(v)
            assertTrue(y >= prev)
            assertTrue(abs(y) <= 1.0)
            prev = y
            v += 0.01
        }
        assertEquals(1.0, AudioConditioner.softLimit(50.0), 1e-9)
    }

    @Test fun silenceStaysQuiet() {
        val r = AudioConditioner.process(toPcm(watchLikeClip(toneAmp = 0.0, noiseRms = 7.0)))
        val s = samples(r.pcm)
        assertEquals(0.0, r.gainDb, 1e-9) // treated as noise only: not boosted
        assertTrue("rms=${rms(s)}", dbfs(rms(s)) < -60.0)
        assertTrue(s.all { abs(it) < 200 })
    }

    @Test fun allZeroAndConstantInputStayZero() {
        assertTrue(samples(AudioConditioner.process(ByteArray(64000)).pcm).all { it == 0 })
        val dcOnly = toPcm(DoubleArray(32000) { -1450.0 })
        val s = samples(AudioConditioner.process(dcOnly).pcm)
        assertTrue(s.all { abs(it) <= 2 })
    }

    @Test fun shortClipsDoNotCrashAndKeepTheirLength() {
        for (n in listOf(0, 1, 2, 3, 50, 480, 2399, 2400, 2401, 2880, 3000, 4000)) {
            val x = DoubleArray(n) { -1450.0 + 5000.0 * sin(it * 0.3) }
            val out = AudioConditioner.process(toPcm(x)).pcm
            assertEquals("n=$n", n * 2, out.size)
            assertTrue(samples(out).all { it in -32767..32767 })
        }
        // clips shorter than the mute are fully silenced
        assertTrue(samples(AudioConditioner.process(toPcm(DoubleArray(1500) { 9000.0 * sin(it * 0.2) })).pcm).all { it == 0 })
        // odd byte count: trailing half-sample is dropped, no crash
        assertEquals(4, AudioConditioner.process(ByteArray(5)).pcm.size)
    }

    @Test fun bogusSampleRateDoesNotBreak() {
        val out = AudioConditioner.process(toPcm(watchLikeClip(1.0)), sampleRate = 0).pcm
        assertEquals(32000, out.size)
    }

    @Test fun reprocessingIsStable() {
        val once = AudioConditioner.process(toPcm(watchLikeClip(toneAmp = 600.0)))
        val twice = AudioConditioner.process(once.pcm)
        assertEquals(0.0, twice.gainDb, 1.0) // already normalised: gain ~0 dB
        val a = samples(once.pcm)
        val b = samples(twice.pcm)
        assertEquals(rms(a, 16000, a.size), rms(b, 16000, b.size), 0.1 * rms(a, 16000, a.size))
    }

    // ---- real watch recordings (skipped when absent) -----------------------------------------------------

    private fun recording(name: String): File? =
        listOf(File("F:/_dev/twatch/recordings/$name"), File("../../recordings/$name"), File("../recordings/$name"))
            .firstOrNull { it.isFile }

    private fun loadPcm(f: File): ByteArray {
        val bytes = f.readBytes()
        val info = Wav.parse(bytes)!!
        assertEquals(16000, info.sampleRate)
        assertEquals(1, info.channels)
        assertEquals(16, info.bitsPerSample)
        return bytes.copyOfRange(info.dataOffset, info.dataOffset + info.dataLength)
    }

    @Test fun realClip6HasSaneLevels() {
        val f = recording("clip_6.wav")
        assumeTrue("recordings/clip_6.wav not present", f != null)
        val raw = loadPcm(f!!)
        val r = AudioConditioner.process(raw)
        val s = samples(r.pcm)
        val bodyStart = (AudioConditioner.MUTE_MS + AudioConditioner.FADE_IN_MS) * rate / 1000

        assertEquals(raw.size, r.pcm.size)
        assertEquals(-1450.0, r.dcOffset, 200.0)
        assertTrue((0 until AudioConditioner.MUTE_MS * rate / 1000).all { s[it] == 0 })
        assertTrue("mean=${mean(s, bodyStart, s.size)}", abs(mean(s, bodyStart, s.size)) < 15)
        assertTrue("gain=${r.gainDb}", r.gainDb in 10.0..AudioConditioner.MAX_GAIN_DB)
        assertEquals(AudioConditioner.TARGET_PEAK_DBFS, dbfs(p999(s, bodyStart).toDouble()), 1.0)
        assertTrue(s.all { it in -32767..32767 })
        val level = dbfs(rms(s, bodyStart, s.size))
        assertTrue("rms=$level dBFS", level in -35.0..-8.0)

        // optional: write the processed clip for listening, e.g. TWATCH_WRITE_PROCESSED=F:\_dev\twatch\recordings\processed
        System.getenv("TWATCH_WRITE_PROCESSED")?.takeIf { it.isNotBlank() }?.let { dir ->
            File(dir).mkdirs()
            File(dir, "clip_6_processed.wav").outputStream().use { Wav.write(it, r.pcm, 16000) }
        }
    }

    @Test fun realSilenceClipStaysQuiet() {
        val f = recording("clip_1.wav")
        assumeTrue("recordings/clip_1.wav not present", f != null)
        val s = samples(AudioConditioner.process(loadPcm(f!!)).pcm)
        val bodyStart = (AudioConditioner.MUTE_MS + AudioConditioner.FADE_IN_MS) * rate / 1000
        assertTrue("rms=${dbfs(rms(s, bodyStart, s.size))}", dbfs(rms(s, bodyStart, s.size)) < -50.0)
    }

    @Test fun otherRealClipsNormaliseToTarget() {
        for (name in listOf("clip_3.wav", "clip_8.wav")) {
            val f = recording(name) ?: continue
            val s = samples(AudioConditioner.process(loadPcm(f)).pcm)
            val bodyStart = (AudioConditioner.MUTE_MS + AudioConditioner.FADE_IN_MS) * rate / 1000
            val p = dbfs(p999(s, bodyStart).toDouble())
            assertTrue("$name p99.9=$p dBFS", p in -6.0..-2.0)
        }
    }
}
