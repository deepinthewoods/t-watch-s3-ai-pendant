package dev.twatch.mic.asr

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class GrowingPcmBufferTest {
    private fun bytes(n: Int, salt: Int = 0) = ByteArray(n) { (it + salt).toByte() }

    @Test fun readsWhatWasAppended() {
        val b = GrowingPcmBuffer()
        b.append(bytes(100))
        val buf = ByteArray(40)
        assertEquals(40, b.read(0, buf))
        assertArrayEquals(bytes(40), buf)
        assertEquals(40, b.read(60, buf))
        assertArrayEquals(bytes(100).copyOfRange(60, 100), buf)
        assertEquals(100, b.length)
    }

    @Test fun positionsCanBeReReadForARestartedSession() {
        val b = GrowingPcmBuffer()
        b.append(bytes(1000))
        val buf = ByteArray(1000)
        assertEquals(1000, b.read(0, buf))
        assertEquals(500, b.read(500, buf)) // read again from an earlier position
        assertArrayEquals(bytes(1000).copyOfRange(500, 1000), buf.copyOf(500))
    }

    @Test fun readBlocksUntilDataArrives() {
        val b = GrowingPcmBuffer()
        val got = AtomicInteger(-99)
        val started = CountDownLatch(1)
        val done = CountDownLatch(1)
        Thread {
            started.countDown()
            got.set(b.read(0, ByteArray(10)))
            done.countDown()
        }.start()
        started.await()
        Thread.sleep(50)
        assertEquals(1, done.count) // still blocked
        b.append(bytes(4))
        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertEquals(4, got.get())
    }

    @Test fun finishReleasesBlockedReadersWithEnd() {
        val b = GrowingPcmBuffer()
        b.append(bytes(10))
        val got = AtomicInteger(-99)
        val done = CountDownLatch(1)
        Thread {
            got.set(b.read(10, ByteArray(10))) // at the end, waiting for more
            done.countDown()
        }.start()
        Thread.sleep(50)
        b.finish()
        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertEquals(PcmSource.END, got.get())
        assertEquals(PcmSource.END, b.read(10, ByteArray(10)))
        assertEquals(10, b.read(0, ByteArray(100))) // data before the end is still readable
    }

    @Test fun cancelReleasesBlockedReadersAndIgnoresLaterAppends() {
        val b = GrowingPcmBuffer()
        val got = AtomicInteger(-99)
        val done = CountDownLatch(1)
        Thread {
            got.set(b.read(0, ByteArray(10)))
            done.countDown()
        }.start()
        Thread.sleep(50)
        b.cancel()
        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertEquals(PcmSource.CANCELLED, got.get())
        b.append(bytes(5))
        assertEquals(PcmSource.CANCELLED, b.read(0, ByteArray(5)))
    }

    @Test fun growsPastTheInitialCapacity() {
        val b = GrowingPcmBuffer()
        val big = bytes(900_000, 3)
        b.append(big, 0, 500_000)
        b.append(big, 500_000, 400_000)
        b.finish()
        val out = ByteArray(900_000)
        var pos = 0
        val chunk = ByteArray(65_536)
        while (true) {
            val n = b.read(pos.toLong(), chunk)
            if (n < 0) break
            System.arraycopy(chunk, 0, out, pos, n)
            pos += n
        }
        assertArrayEquals(big, out)
    }
}
