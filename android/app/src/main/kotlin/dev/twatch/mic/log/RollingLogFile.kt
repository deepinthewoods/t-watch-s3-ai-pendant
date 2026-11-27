package dev.twatch.mic.log

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A single text log file that never grows past [maxBytes]: when it would, the oldest part is dropped (the newest
 * [keepBytes] are kept, cut at a line boundary). Pure JVM, thread-safe. Lines look like
 * `2026-11-27 21:14:03.123 [  123456] TAG message` (wall clock, then milliseconds on the monotonic [elapsed] clock).
 */
class RollingLogFile(
    private val file: File,
    private val maxBytes: Long = 1_000_000,
    private val keepBytes: Long = 500_000,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val elapsed: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val lock = Any()
    private val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    fun append(tag: String, message: String) {
        val line = "${format.format(Date(clock()))} [${elapsed().toString().padStart(9)}] $tag $message\n"
        synchronized(lock) {
            runCatching {
                file.parentFile?.mkdirs()
                if (file.exists() && file.length() + line.length > maxBytes) trimLocked()
                file.appendText(line)
            }
        }
    }

    private fun trimLocked() {
        val bytes = file.readBytes()
        val from = (bytes.size - keepBytes).coerceAtLeast(0).toInt()
        // start at the next line boundary so we never keep half a line
        var start = from
        while (start < bytes.size && bytes[start] != '\n'.code.toByte()) start++
        start = if (start < bytes.size) start + 1 else bytes.size
        file.writeBytes(bytes.copyOfRange(start, bytes.size))
    }
}
