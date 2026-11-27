package dev.twatch.mic.data

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class WavFileTest {
    @Test fun headerLayout() {
        val h = Wav.header(16000, 1, 16, 32000)
        assertEquals(44, h.size)
        assertEquals("RIFF", String(h, 0, 4))
        assertEquals("WAVE", String(h, 8, 4))
        assertEquals("fmt ", String(h, 12, 4))
        assertEquals("data", String(h, 36, 4))
        fun u32(o: Int) = (h[o].toLong() and 0xFF) or ((h[o + 1].toLong() and 0xFF) shl 8) or
            ((h[o + 2].toLong() and 0xFF) shl 16) or ((h[o + 3].toLong() and 0xFF) shl 24)
        fun u16(o: Int) = (h[o].toInt() and 0xFF) or ((h[o + 1].toInt() and 0xFF) shl 8)
        assertEquals(36L + 32000, u32(4)) // RIFF chunk size
        assertEquals(16L, u32(16)) // fmt chunk size
        assertEquals(1, u16(20)) // PCM
        assertEquals(1, u16(22)) // mono
        assertEquals(16000L, u32(24))
        assertEquals(32000L, u32(28)) // byte rate
        assertEquals(2, u16(32)) // block align
        assertEquals(16, u16(34))
        assertEquals(32000L, u32(40)) // data size
    }

    @Test fun writeThenParseRoundTrip() {
        val pcm = ByteArray(1000) { it.toByte() }
        val out = ByteArrayOutputStream()
        Wav.write(out, pcm, 16000)
        val bytes = out.toByteArray()
        assertEquals(44 + 1000, bytes.size)
        val info = Wav.parse(bytes)!!
        assertTrue(info.isPcm)
        assertEquals(16000, info.sampleRate)
        assertEquals(1, info.channels)
        assertEquals(16, info.bitsPerSample)
        assertEquals(44, info.dataOffset)
        assertEquals(1000, info.dataLength)
        assertArrayEquals(pcm, bytes.copyOfRange(info.dataOffset, info.dataOffset + info.dataLength))
    }

    @Test fun parseSkipsExtraChunks() {
        val pcm = ByteArray(10) { 5 }
        val base = Wav.header(16000, 1, 16, 10)
        // LIST chunk with an odd size (3) followed by its pad byte
        val list = "LIST".toByteArray() + byteArrayOf(3, 0, 0, 0) + byteArrayOf(1, 2, 3, 0)
        val bytes = base.copyOfRange(0, 36) + list + base.copyOfRange(36, 44) + pcm
        val info = Wav.parse(bytes)!!
        assertEquals(10, info.dataLength)
        assertEquals(36 + list.size + 8, info.dataOffset)
    }

    @Test fun parseClampsOversizedDataChunk() {
        val h = Wav.header(16000, 1, 16, 0x7FFFFFF0)
        assertEquals(100, Wav.parse(h + ByteArray(100))!!.dataLength)
    }

    @Test fun parseRejectsGarbage() {
        assertNull(Wav.parse(ByteArray(5)))
        assertNull(Wav.parse("RIFFxxxxWAVEjunkjunkjunk".toByteArray()))
        assertNull(Wav.parse(ByteArray(64)))
        // data chunk before fmt chunk
        val noFmt = "RIFF".toByteArray() + ByteArray(4) + "WAVE".toByteArray() + "data".toByteArray() + ByteArray(4)
        assertNull(Wav.parse(noFmt))
    }

    @Test fun parseReportsOtherFormats() {
        val h = Wav.header(44100, 2, 16, 0)
        val info = Wav.parse(h)!!
        assertEquals(44100, info.sampleRate)
        assertEquals(2, info.channels)
        val float = h.copyOf().also { it[20] = 3 } // IEEE float format tag
        assertFalse(Wav.parse(float)!!.isPcm)
    }

    @Test fun duration() {
        assertEquals(1000L, Wav.durationMs(32000, 16000))
        assertEquals(0L, Wav.durationMs(100, 0))
    }
}
