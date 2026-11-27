package dev.twatch.mic.ble

import java.util.BitSet
import java.util.zip.CRC32

/**
 * Reassembles one clip from DATA notifications by byte offset.
 *
 * - Chunks may arrive in any order; chunks that overlap already received bytes are tolerated.
 * - Any chunk reaching outside `[0, byteLength)` is dropped and remembered ([hadOutOfRange]); the clip is then
 *   rejected at [finish], which makes the session ask for a RESEND.
 * - [finish] verifies full coverage and the CRC-32 over exactly the clip's PCM bytes.
 */
class ClipAssembler(
    val seq: Long,
    val sampleRate: Long,
    /** Announced length, or [Protocol.UNKNOWN_LENGTH] for a v2 growing (live) clip. */
    declaredLength: Long,
    val startUnixSeconds: Long,
) {
    /** v2 live clip: length unknown until CLIP_END; DATA must arrive contiguous from offset 0. */
    val growing: Boolean = declaredLength == Protocol.UNKNOWN_LENGTH

    /** Non-null when the announced clip can't be accepted at all (absurd length, odd length). */
    val rejectReason: String? = when {
        growing -> null
        declaredLength > MAX_CLIP_BYTES -> "clip too large ($declaredLength bytes)"
        declaredLength % 2L != 0L -> "odd PCM byte length ($declaredLength)"
        else -> null
    }

    private val declared: Long = declaredLength
    private val size: Int = if (rejectReason == null && !growing) declaredLength.toInt() else 0
    private var buffer = ByteArray(if (growing) INITIAL_GROWING_CAPACITY else size)
    private val covered = BitSet(size)

    /** Contiguous bytes received so far (growing clips only). */
    private var grownLength = 0

    /** Final length for a known-length clip; the length received so far for a growing one. */
    val byteLength: Long get() = if (growing) grownLength.toLong() else declared

    var hadOutOfRange: Boolean = false
        private set
    var duplicateChunks: Int = 0
        private set

    /** Number of distinct bytes received so far (maintained incrementally; BitSet.cardinality() is O(n)). */
    var receivedBytes: Int = 0
        private set

    enum class ChunkResult { ACCEPTED, DUPLICATE, OUT_OF_RANGE, REJECTED_CLIP }

    fun addChunk(chunk: DataChunk): ChunkResult {
        if (rejectReason != null) return ChunkResult.REJECTED_CLIP
        val len = chunk.length
        if (len == 0) return ChunkResult.ACCEPTED
        return if (growing) addGrowing(chunk, len) else addKnown(chunk, len)
    }

    private fun addGrowing(chunk: DataChunk, len: Int): ChunkResult {
        val end = chunk.offset + len
        if (chunk.offset > grownLength || end > MAX_CLIP_BYTES) {
            // a gap (or runaway length): the contiguous-from-0 rule is broken, the clip will fail at CLIP_END
            hadOutOfRange = true
            return ChunkResult.OUT_OF_RANGE
        }
        if (end <= grownLength) {
            duplicateChunks++
            return ChunkResult.DUPLICATE
        }
        val skip = (grownLength - chunk.offset).toInt() // overlap with what we already have
        val add = len - skip
        if (grownLength + add > buffer.size) {
            buffer = buffer.copyOf(maxOf(buffer.size * 2, grownLength + add))
        }
        System.arraycopy(chunk.payload, chunk.payloadStart + skip, buffer, grownLength, add)
        grownLength += add
        receivedBytes = grownLength
        return ChunkResult.ACCEPTED
    }

    private fun addKnown(chunk: DataChunk, len: Int): ChunkResult {
        val end = chunk.offset + len
        if (chunk.offset >= size || end > size) {
            hadOutOfRange = true
            return ChunkResult.OUT_OF_RANGE
        }
        val off = chunk.offset.toInt()
        val newBytes = len - covered.get(off, off + len).cardinality()
        System.arraycopy(chunk.payload, chunk.payloadStart, buffer, off, len)
        covered.set(off, off + len)
        receivedBytes += newBytes
        if (newBytes == 0) {
            duplicateChunks++
            return ChunkResult.DUPLICATE
        }
        return ChunkResult.ACCEPTED
    }

    /** A copy of `[from, to)` of the contiguous data received so far (used to feed live consumers). */
    fun copyRange(from: Int, to: Int): ByteArray = buffer.copyOfRange(from, to)

    sealed interface FinishResult {
        class Ok(val pcm: ByteArray) : FinishResult
        data class Rejected(val reason: String) : FinishResult
        data class LengthMismatch(val received: Int, val expected: Long) : FinishResult
        data class OutOfRange(val received: Int) : FinishResult
        data class CrcMismatch(val expected: Long, val actual: Long) : FinishResult
    }

    fun finish(expectedCrc: Long): FinishResult {
        rejectReason?.let { return FinishResult.Rejected(it) }
        if (hadOutOfRange) return FinishResult.OutOfRange(receivedBytes)
        if (growing) {
            if (grownLength % 2 != 0) return FinishResult.Rejected("odd PCM byte length ($grownLength)")
            val pcm = buffer.copyOf(grownLength)
            val actual = crc32(pcm)
            if (actual != (expectedCrc and 0xFFFFFFFFL)) return FinishResult.CrcMismatch(expectedCrc, actual)
            return FinishResult.Ok(pcm)
        }
        val got = receivedBytes
        if (got.toLong() != declared) return FinishResult.LengthMismatch(got, declared)
        val actual = crc32(buffer)
        if (actual != (expectedCrc and 0xFFFFFFFFL)) return FinishResult.CrcMismatch(expectedCrc, actual)
        return FinishResult.Ok(buffer)
    }

    companion object {
        /** 128 MiB = ~70 minutes of 16 kHz/16-bit mono. Anything larger is refused rather than risking an OOM. */
        const val MAX_CLIP_BYTES = 128L * 1024 * 1024
        private const val INITIAL_GROWING_CAPACITY = 256 * 1024

        fun crc32(data: ByteArray): Long = CRC32().also { it.update(data, 0, data.size) }.value
    }
}
