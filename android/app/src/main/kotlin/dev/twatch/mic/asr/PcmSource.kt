package dev.twatch.mic.asr

import java.io.File
import java.io.RandomAccessFile

/**
 * Where the recognizer's audio comes from, addressed by absolute byte position in the PCM stream so a restarted
 * recognizer session can resume from any earlier point. Pure Kotlin / blocking: called from a feeder thread.
 */
interface PcmSource {
    /**
     * Reads up to `buf.size` bytes starting at [position], blocking until at least one byte is available.
     * Returns [END] when [position] is at the end of the audio and no more will come, [CANCELLED] if the source was
     * abandoned.
     */
    fun read(position: Long, buf: ByteArray): Int

    companion object {
        const val END = -1
        const val CANCELLED = -2
    }
}

/** A stored clip: the PCM that follows a canonical 44-byte WAV header. */
class FilePcmSource(private val file: File, private val headerSize: Int = 44) : PcmSource {
    override fun read(position: Long, buf: ByteArray): Int {
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(headerSize + position)
            val n = raf.read(buf)
            return if (n < 0) PcmSource.END else n
        }
    }
}

/**
 * Audio that is still being produced (live clip): the producer calls [append] as data arrives and [finish] when the
 * clip ends (or [cancel] if it is discarded); readers block until the data they need exists. All bytes are kept, so a
 * restarted recognizer session can re-read from an earlier position.
 */
class GrowingPcmBuffer : PcmSource {
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val lock = Object()
    private var data = ByteArray(256 * 1024)
    private var size = 0
    private var finished = false
    private var cancelled = false

    val length: Int get() = synchronized(lock) { size }
    val isFinished: Boolean get() = synchronized(lock) { finished }

    fun append(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
        if (length <= 0) return
        synchronized(lock) {
            if (finished || cancelled) return
            if (size + length > data.size) data = data.copyOf(maxOf(data.size * 2, size + length))
            System.arraycopy(bytes, offset, data, size, length)
            size += length
            lock.notifyAll()
        }
    }

    /** No more data will come: readers at the end get [PcmSource.END]. */
    fun finish() {
        synchronized(lock) {
            finished = true
            lock.notifyAll()
        }
    }

    /** Abandon: every blocked and future read returns [PcmSource.CANCELLED]. */
    fun cancel() {
        synchronized(lock) {
            cancelled = true
            lock.notifyAll()
        }
    }

    override fun read(position: Long, buf: ByteArray): Int {
        synchronized(lock) {
            while (true) {
                if (cancelled) return PcmSource.CANCELLED
                if (position < size) {
                    val n = minOf(buf.size.toLong(), size - position).toInt()
                    System.arraycopy(data, position.toInt(), buf, 0, n)
                    return n
                }
                if (finished) return PcmSource.END
                try {
                    lock.wait()
                } catch (_: InterruptedException) {
                    return PcmSource.CANCELLED
                }
            }
        }
    }
}
