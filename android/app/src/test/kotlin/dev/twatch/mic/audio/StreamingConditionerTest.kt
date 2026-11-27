package dev.twatch.mic.audio

import dev.twatch.mic.data.Wav
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

class StreamingConditionerTest {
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

    private fun dbfs(v: Double) = 20 * log10(v / 32767.0)

    private fun runAll(pcm: ByteArray, chunk: Int = pcm.size): ByteArray {
        val c = StreamingConditioner(rate)
        val out = ByteArrayOutputStream()
        var off = 0
        while (off < pcm.size) {
            val n = minOf(chunk, pcm.size - off)
            out.write(c.process(pcm, off, n))
            off += n
        }
        return out.toByteArray()
    }

    /** DC -1450, decaying low-frequency start-up transient, noise, and a 440 Hz "speech" tone from [toneStartMs]. */
    private fun watchLike(seconds: Double = 3.0, toneAmp: Double = 800.0, toneStartMs: Int = 1000, noise: Double = 6.0): DoubleArray {
        val rnd = Random(7)
        return DoubleArray((seconds * rate).toInt()) { i ->
            val t = i.toDouble() / rate
            var v = -1450.0 + rnd.nextGaussian() * noise + 15000.0 * Math.exp(-t / 0.05) * sin(2 * PI * 20 * t + 0.4)
            if (i >= toneStartMs * rate / 1000) v += toneAmp * sin(2 * PI * 440 * t)
            v
        }
    }

    @Test fun chunkingDoesNotChangeTheOutput() {
        val pcm = toPcm(watchLike())
        val whole = runAll(pcm)
        for (chunk in listOf(1, 2, 3, 7, 508, 509, 4096)) {
            assertArrayEquals("chunk=$chunk", whole, runAll(pcm, chunk))
        }
        assertEquals(pcm.size, whole.size)
    }

    @Test fun outputLengthMatchesInputOverAWholeClip() {
        val pcm = toPcm(watchLike(1.0))
        assertEquals(pcm.size, runAll(pcm, 13).size)
    }

    @Test fun startupIsMutedThenFadedInAndDcIsGone() {
        val s = samples(runAll(toPcm(watchLike())))
        val mute = AudioConditioner.MUTE_MS * rate / 1000
        for (i in 0 until mute) assertEquals("sample $i", 0, s[i])
        // steady state: DC removed (mean ~ 0 relative to the signal)
        val from = rate
        val mean = (from until s.size).sumOf { s[it].toDouble() } / (s.size - from)
        assertTrue("mean=$mean rms=${rms(s, from)}", abs(mean) < 0.02 * rms(s, from))
    }

    @Test fun speechAfterTheMuteSurvivesAndIsAmplifiedToTheTarget() {
        val s = samples(runAll(toPcm(watchLike(toneAmp = 600.0, toneStartMs = 300))))
        val body = s.drop(rate)
        val peak = body.maxOf { abs(it) }
        // AGC lifts a -35 dBFS tone to about the -3 dBFS target (within a few dB: the follower is not a percentile)
        assertTrue("peak=${dbfs(peak.toDouble())} dBFS", dbfs(peak.toDouble()) in -6.0..-0.5)
        assertTrue(s.all { it in -32767..32767 })
    }

    @Test fun firstWordAfterSilenceIsNotLeftQuiet() {
        // 1 s of room noise, then speech: the gain must jump up within a few tens of ms, not creep up over seconds
        val s = samples(runAll(toPcm(watchLike(seconds = 2.5, toneAmp = 600.0, toneStartMs = 1000))))
        val first100ms = rms(s, rate, rate + rate / 10)
        val later = rms(s, 2 * rate, 2 * rate + rate / 2)
        assertTrue("first=$first100ms later=$later", first100ms > 0.4 * later)
    }

    @Test fun gainIsCapped() {
        val s = samples(runAll(toPcm(watchLike(toneAmp = 150.0, toneStartMs = 200))))
        // 150-amplitude tone * +36 dB (x63) ~= 9450 at most (plus noise), far below the -3 dBFS target
        val peak = s.drop(rate).maxOf { abs(it) }
        assertTrue("peak=$peak", peak < 13_000)
    }

    @Test fun silenceStaysQuiet() {
        val s = samples(runAll(toPcm(watchLike(toneAmp = 0.0, noise = 7.0))))
        assertTrue(s.all { abs(it) < 200 })
        assertTrue(dbfs(rms(s, rate)) < -60)
    }

    @Test fun neverClipsOnSpikes() {
        val x = watchLike(toneAmp = 1000.0, toneStartMs = 200)
        for (k in 0 until 10) x[20000 + k * 50] += 30000.0
        val s = samples(runAll(toPcm(x), 508))
        assertTrue(s.all { it in -32767..32767 })
    }

    @Test fun veryShortInputsDoNotCrash() {
        for (n in listOf(0, 1, 2, 3, 100, 2399, 2400, 5000)) {
            val out = runAll(toPcm(DoubleArray(n) { -1450.0 + 3000 * sin(it * 0.2) }))
            assertEquals(n * 2, out.size)
        }
        assertEquals(0, StreamingConditioner(rate).process(ByteArray(0)).size)
    }

    @Test fun realClipStreamsToASaneLevel() {
        val f = listOf(File("F:/_dev/twatch/recordings/clip_6.wav"), File("../../recordings/clip_6.wav")).firstOrNull { it.isFile }
        assumeTrue("clip_6.wav not present", f != null)
        val bytes = f!!.readBytes()
        val info = Wav.parse(bytes)!!
        val pcm = bytes.copyOfRange(info.dataOffset, info.dataOffset + info.dataLength)
        val s = samples(runAll(pcm, 508))
        val mute = AudioConditioner.MUTE_MS * rate / 1000
        assertTrue((0 until mute).all { s[it] == 0 })
        val body = s.drop(rate / 2)
        val level = dbfs(rms(body.toIntArray()))
        assertTrue("speech rms=$level dBFS", level in -35.0..-8.0)
        assertTrue(s.all { it in -32767..32767 })
        // the counted words are far louder than the room noise before them (speech starts ~0.85 s in)
        val speech = rms(s, (1.5 * rate).toInt(), 3 * rate)
        val noise = rms(s, rate / 4, rate / 2)
        assertTrue("speech=$speech noise=$noise", speech > 5 * noise)
    }
}
