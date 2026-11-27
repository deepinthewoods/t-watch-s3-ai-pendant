package dev.twatch.mic.ble

import dev.twatch.mic.ble.ClipAssembler.ChunkResult
import dev.twatch.mic.ble.ClipAssembler.FinishResult
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipAssemblerTest {
    private fun pcm(n: Int) = ByteArray(n) { (it * 31 + 7).toByte() }

    private fun chunk(offset: Long, data: ByteArray, from: Int = 0, to: Int = data.size): DataChunk {
        val payload = ByteArray(4 + to - from)
        Protocol.putU32(payload, 0, offset)
        System.arraycopy(data, from, payload, 4, to - from)
        return DataChunk(offset, payload, 4)
    }

    private fun feed(a: ClipAssembler, data: ByteArray, step: Int) {
        var off = 0
        while (off < data.size) {
            val end = minOf(off + step, data.size)
            a.addChunk(chunk(off.toLong(), data, off, end))
            off = end
        }
    }

    private fun crc(d: ByteArray) = ClipAssembler.crc32(d)

    @Test fun inOrderCompletes() {
        val d = pcm(1000)
        val a = ClipAssembler(1, 16000, d.size.toLong(), 0)
        feed(a, d, 244)
        val r = a.finish(crc(d)) as FinishResult.Ok
        assertArrayEquals(d, r.pcm)
        assertEquals(1000, a.receivedBytes)
    }

    @Test fun outOfOrderCompletes() {
        val d = pcm(600)
        val a = ClipAssembler(1, 16000, 600, 0)
        a.addChunk(chunk(400, d, 400, 600))
        a.addChunk(chunk(0, d, 0, 200))
        a.addChunk(chunk(200, d, 200, 400))
        assertArrayEquals(d, (a.finish(crc(d)) as FinishResult.Ok).pcm)
    }

    @Test fun duplicateChunksAreIdempotent() {
        val d = pcm(600)
        val a = ClipAssembler(1, 16000, 600, 0)
        assertEquals(ChunkResult.ACCEPTED, a.addChunk(chunk(0, d, 0, 300)))
        assertEquals(ChunkResult.DUPLICATE, a.addChunk(chunk(0, d, 0, 300)))
        assertEquals(ChunkResult.ACCEPTED, a.addChunk(chunk(300, d, 300, 600)))
        assertEquals(ChunkResult.DUPLICATE, a.addChunk(chunk(100, d, 100, 200)))
        assertEquals(600, a.receivedBytes)
        assertEquals(2, a.duplicateChunks)
        assertTrue(a.finish(crc(d)) is FinishResult.Ok)
    }

    @Test fun partiallyOverlappingChunkCountsOnlyNewBytes() {
        val d = pcm(400)
        val a = ClipAssembler(1, 16000, 400, 0)
        a.addChunk(chunk(0, d, 0, 250))
        assertEquals(ChunkResult.ACCEPTED, a.addChunk(chunk(200, d, 200, 400)))
        assertEquals(400, a.receivedBytes)
        assertTrue(a.finish(crc(d)) is FinishResult.Ok)
    }

    @Test fun shortClipIsLengthMismatch() {
        val d = pcm(500)
        val a = ClipAssembler(1, 16000, 500, 0)
        a.addChunk(chunk(0, d, 0, 400)) // 100 bytes never arrive
        val r = a.finish(crc(d)) as FinishResult.LengthMismatch
        assertEquals(400, r.received)
        assertEquals(500L, r.expected)
    }

    @Test fun gapInTheMiddleIsLengthMismatch() {
        val d = pcm(500)
        val a = ClipAssembler(1, 16000, 500, 0)
        a.addChunk(chunk(0, d, 0, 200))
        a.addChunk(chunk(300, d, 300, 500))
        assertTrue(a.finish(crc(d)) is FinishResult.LengthMismatch)
    }

    @Test fun longClipOutOfRangeIsRejected() {
        val d = pcm(500)
        val a = ClipAssembler(1, 16000, 400, 0)
        a.addChunk(chunk(0, d, 0, 400))
        assertEquals(ChunkResult.OUT_OF_RANGE, a.addChunk(chunk(400, d, 400, 500)))
        // even though the announced range is complete and the CRC over it would match
        assertTrue(a.finish(crc(d.copyOf(400))) is FinishResult.OutOfRange)
    }

    @Test fun chunkStraddlingEndIsOutOfRange() {
        val d = pcm(500)
        val a = ClipAssembler(1, 16000, 400, 0)
        assertEquals(ChunkResult.OUT_OF_RANGE, a.addChunk(chunk(300, d, 300, 500)))
        assertEquals(0, a.receivedBytes)
    }

    @Test fun hugeOffsetIsOutOfRange() {
        val a = ClipAssembler(1, 16000, 400, 0)
        assertEquals(ChunkResult.OUT_OF_RANGE, a.addChunk(chunk(0xFFFFFFF0L, pcm(10))))
    }

    @Test fun crcMismatch() {
        val d = pcm(300)
        val a = ClipAssembler(1, 16000, 300, 0)
        feed(a, d, 100)
        val r = a.finish(crc(d) xor 1) as FinishResult.CrcMismatch
        assertEquals(crc(d), r.actual)
    }

    @Test fun corruptedByteFailsCrc() {
        val d = pcm(300)
        val bad = d.copyOf().also { it[150] = (it[150] + 1).toByte() }
        val a = ClipAssembler(1, 16000, 300, 0)
        feed(a, bad, 100)
        assertTrue(a.finish(crc(d)) is FinishResult.CrcMismatch)
    }

    @Test fun emptyClipCompletes() {
        val a = ClipAssembler(1, 16000, 0, 0)
        val r = a.finish(0) as FinishResult.Ok
        assertEquals(0, r.pcm.size)
    }

    @Test fun oddLengthAndHugeLengthRejected() {
        val odd = ClipAssembler(1, 16000, 101, 0)
        assertTrue(odd.finish(0) is FinishResult.Rejected)
        assertEquals(ChunkResult.REJECTED_CLIP, odd.addChunk(chunk(0, pcm(10))))
        val huge = ClipAssembler(1, 16000, ClipAssembler.MAX_CLIP_BYTES + 2, 0)
        assertTrue(huge.finish(0) is FinishResult.Rejected)
    }

    @Test fun worksWithAnyNotificationPayloadSize() {
        // MTU 517 -> at most 508 PCM bytes per DATA notification (512 max attribute value - 4 offset bytes);
        // nothing may assume another size (e.g. 510) or alignment.
        for (step in listOf(508, 507, 510, 244, 1, 3)) {
            val d = pcm(5000)
            val a = ClipAssembler(1, 16000, d.size.toLong(), 0)
            feed(a, d, step)
            assertArrayEquals("step=$step", d, (a.finish(crc(d)) as FinishResult.Ok).pcm)
        }
    }

    @Test fun crcMatchesStandardCheckValue() {
        // CRC-32 (IEEE 802.3 / zlib) of "123456789" is 0xCBF43926
        assertEquals(0xCBF43926L, ClipAssembler.crc32("123456789".toByteArray()))
    }

    // ---- v2 growing clips ---------------------------------------------------------------------------------

    private fun growing() = ClipAssembler(1, 16000, Protocol.UNKNOWN_LENGTH, 0)

    @Test fun growingClipAssemblesContiguousChunksPastTheInitialCapacity() {
        val d = pcm(700_000) // more than the initial buffer, forces growth
        val a = growing()
        assertTrue(a.growing)
        feed(a, d, 508)
        assertEquals(d.size.toLong(), a.byteLength)
        assertArrayEquals(d, (a.finish(crc(d)) as FinishResult.Ok).pcm)
    }

    @Test fun growingClipTailAndOverlapAreHandled() {
        val d = pcm(1000)
        val a = growing()
        assertEquals(ChunkResult.ACCEPTED, a.addChunk(chunk(0, d, 0, 400)))
        assertEquals(ChunkResult.DUPLICATE, a.addChunk(chunk(100, d, 100, 300))) // entirely inside what we have
        assertEquals(ChunkResult.ACCEPTED, a.addChunk(chunk(300, d, 300, 700))) // overlaps 100 bytes, adds 300
        assertEquals(700, a.receivedBytes)
        assertArrayEquals(d.copyOfRange(400, 700), a.copyRange(400, 700))
        a.addChunk(chunk(700, d, 700, 1000))
        assertArrayEquals(d, (a.finish(crc(d)) as FinishResult.Ok).pcm)
    }

    @Test fun growingClipWithAGapFails() {
        val d = pcm(600)
        val a = growing()
        a.addChunk(chunk(0, d, 0, 200))
        assertEquals(ChunkResult.OUT_OF_RANGE, a.addChunk(chunk(300, d, 300, 600)))
        assertTrue(a.finish(crc(d)) is FinishResult.OutOfRange)
    }

    @Test fun growingClipWithOddFinalLengthIsRejected() {
        val d = pcm(301)
        val a = growing()
        feed(a, d, 100)
        assertTrue(a.finish(crc(d)) is FinishResult.Rejected)
    }

    @Test fun growingClipChecksTheCrcOverTheFinalLength() {
        val d = pcm(800)
        val a = growing()
        feed(a, d, 508)
        assertTrue(a.finish(crc(d) xor 1) is FinishResult.CrcMismatch)
        val b = growing()
        feed(b, d.copyOf(600), 508) // the CRC covers 800 bytes, we only got 600
        assertTrue(b.finish(crc(d)) is FinishResult.CrcMismatch)
    }

    @Test fun emptyGrowingClipCompletes() {
        assertEquals(0, (growing().finish(0) as FinishResult.Ok).pcm.size)
    }
}
