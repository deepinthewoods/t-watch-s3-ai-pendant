package dev.twatch.mic.log

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

class RollingLogFileTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun log(max: Long = 1_000, keep: Long = 400, now: () -> Long = { 1_700_000_000_000L }, elapsed: () -> Long = { 12_345 }) =
        RollingLogFile(tmp.root.resolve("files/debug.log"), max, keep, now, elapsed)

    @Test fun linesCarryWallClockElapsedTagAndMessage() {
        val l = log()
        l.append("TWatchLatency", "standby link UP")
        val line = tmp.root.resolve("files/debug.log").readText().trim()
        assertTrue(line, Regex("""^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3} \[ +12345] TWatchLatency standby link UP$""").matches(line))
    }

    @Test fun neverGrowsPastTheCapAndKeepsTheNewestLinesWhole() {
        val l = log(max = 1_000, keep = 400)
        repeat(200) { l.append("T", "message number $it") }
        val f = tmp.root.resolve("files/debug.log")
        assertTrue("size=${f.length()}", f.length() <= 1_000)
        val lines = f.readLines()
        assertTrue(lines.last().endsWith("message number 199"))
        // every remaining line is complete (starts with the date) and they are consecutive
        assertTrue(lines.all { it.matches(Regex("""^\d{4}-.* T message number \d+$""")) })
        val numbers = lines.map { it.substringAfterLast(' ').toInt() }
        assertEquals(numbers, (numbers.first()..numbers.last()).toList())
        assertFalse(numbers.first() == 0) // the oldest were dropped
    }

    @Test fun concurrentWritersDoNotCorruptLines() {
        val l = log(max = 100_000, keep = 50_000)
        val start = CountDownLatch(1)
        val threads = (0 until 4).map { n ->
            thread { start.await(); repeat(100) { l.append("T$n", "line $it") } }
        }
        start.countDown()
        threads.forEach { it.join() }
        val lines = tmp.root.resolve("files/debug.log").readLines()
        assertEquals(400, lines.size)
        assertTrue(lines.all { it.matches(Regex("""^\d{4}-.* T\d line \d+$""")) })
    }

    @Test fun unwritableLocationNeverThrows() {
        val blocker = tmp.newFile("blocker")
        RollingLogFile(blocker.resolve("sub/debug.log")).append("T", "x") // parent is a file: must not crash the app
    }
}
