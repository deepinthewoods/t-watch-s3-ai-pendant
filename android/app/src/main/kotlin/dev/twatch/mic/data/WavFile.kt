package dev.twatch.mic.data

import java.io.OutputStream

/** Minimal RIFF/WAVE support: canonical 44-byte PCM headers out, tolerant header parsing in. */
object Wav {
    const val HEADER_SIZE = 44
    const val PCM_FORMAT = 1
    const val EXTENSIBLE_FORMAT = 0xFFFE

    fun header(sampleRate: Int, channels: Int, bitsPerSample: Int, dataLength: Int): ByteArray {
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8
        val h = ByteArray(HEADER_SIZE)
        fun str(off: Int, s: String) = s.forEachIndexed { i, c -> h[off + i] = c.code.toByte() }
        fun u32(off: Int, v: Int) {
            h[off] = v.toByte(); h[off + 1] = (v shr 8).toByte(); h[off + 2] = (v shr 16).toByte(); h[off + 3] = (v shr 24).toByte()
        }
        fun u16(off: Int, v: Int) {
            h[off] = v.toByte(); h[off + 1] = (v shr 8).toByte()
        }
        str(0, "RIFF"); u32(4, 36 + dataLength); str(8, "WAVE")
        str(12, "fmt "); u32(16, 16); u16(20, PCM_FORMAT); u16(22, channels)
        u32(24, sampleRate); u32(28, byteRate); u16(32, blockAlign); u16(34, bitsPerSample)
        str(36, "data"); u32(40, dataLength)
        return h
    }

    /** Writes a complete 16-bit mono WAV file (header + PCM) to [out]. */
    fun write(out: OutputStream, pcm: ByteArray, sampleRate: Int, channels: Int = 1, bitsPerSample: Int = 16) {
        out.write(header(sampleRate, channels, bitsPerSample, pcm.size))
        out.write(pcm)
    }

    data class Info(
        val formatTag: Int,
        val channels: Int,
        val sampleRate: Int,
        val bitsPerSample: Int,
        val dataOffset: Int,
        val dataLength: Int,
    ) {
        val isPcm: Boolean get() = formatTag == PCM_FORMAT || formatTag == EXTENSIBLE_FORMAT
    }

    /**
     * Parses a RIFF/WAVE byte array, walking chunks until "fmt " and "data" are found. Returns null if it isn't a
     * WAV file. A data chunk that claims more bytes than exist (streamed WAVs) is clamped to what is present.
     */
    fun parse(bytes: ByteArray): Info? {
        if (bytes.size < 12 || tag(bytes, 0) != "RIFF" || tag(bytes, 8) != "WAVE") return null
        var pos = 12
        var fmtTag = -1
        var channels = 0
        var rate = 0
        var bits = 0
        while (pos + 8 <= bytes.size) {
            val id = tag(bytes, pos)
            val size = u32(bytes, pos + 4)
            val body = pos + 8
            if (id == "fmt " && body + 16 <= bytes.size) {
                fmtTag = u16(bytes, body)
                channels = u16(bytes, body + 2)
                rate = u32(bytes, body + 4).toInt()
                bits = u16(bytes, body + 14)
            } else if (id == "data") {
                if (fmtTag < 0) return null
                val avail = (bytes.size - body).toLong()
                val len = if (size > avail) avail else size
                return Info(fmtTag, channels, rate, bits, body, len.toInt())
            }
            val next = body.toLong() + size + (size and 1L) // chunks are word aligned
            if (next > bytes.size) return null
            pos = next.toInt()
        }
        return null
    }

    fun durationMs(pcmBytes: Long, sampleRate: Long, channels: Int = 1, bitsPerSample: Int = 16): Long {
        val bytesPerSecond = sampleRate * channels * bitsPerSample / 8
        return if (bytesPerSecond <= 0) 0 else pcmBytes * 1000 / bytesPerSecond
    }

    private fun tag(b: ByteArray, off: Int) = String(b, off, 4, Charsets.ISO_8859_1)
    private fun u16(b: ByteArray, off: Int) = (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)
    private fun u32(b: ByteArray, off: Int): Long =
        (u16(b, off).toLong()) or (u16(b, off + 2).toLong() shl 16)
}
