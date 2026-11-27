package dev.twatch.mic.log

import android.util.Log
import java.io.File

/**
 * Logcat plus a persistent rolling file (`files/debug.log`, at most ~1 MB), so a field test can be analysed
 * afterwards even though logcat has long rotated: `adb exec-out run-as dev.twatch.mic cat files/debug.log`.
 * Safe to call before [init] (then it only logs to logcat).
 */
object DebugLog {
    @Volatile private var sink: RollingLogFile? = null

    fun init(file: File, elapsed: () -> Long) {
        sink = RollingLogFile(file, elapsed = elapsed)
    }

    fun i(tag: String, message: String) {
        Log.i(tag, message)
        sink?.append(tag, message)
    }

    fun w(tag: String, message: String, t: Throwable? = null) {
        Log.w(tag, message, t)
        sink?.append(tag, "WARN $message${t?.let { " :: $it" } ?: ""}")
    }

    fun e(tag: String, message: String, t: Throwable? = null) {
        Log.e(tag, message, t)
        sink?.append(tag, "ERROR $message${t?.let { " :: $it" } ?: ""}")
    }
}
