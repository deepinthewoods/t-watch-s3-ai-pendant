package dev.twatch.mic.live

import dev.twatch.mic.log.DebugLog
import dev.twatch.mic.asr.GrowingPcmBuffer
import dev.twatch.mic.asr.Transcriber
import dev.twatch.mic.audio.StreamingConditioner
import dev.twatch.mic.data.ClipRepository
import dev.twatch.mic.data.ClipTimings
import dev.twatch.mic.data.TranscriptionStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/** The live transcript of the clip being recorded right now, for the UI. */
data class LiveUiState(val seq: Long, val text: String, val recording: Boolean)

/**
 * Glue between a transfer session and live transcription (protocol v2 "growing" clips), plus per-clip latency
 * bookkeeping. The session reports clip events through the `on...` methods (from its own thread); for a growing clip
 * the audio is conditioned on the fly ([StreamingConditioner]) and fed to the on-device recognizer while it is still
 * being recorded. When the clip is verified and stored, its live transcript is kept if it has text; otherwise, or if
 * the live session failed, the stored clip goes through the normal batch transcription. If the clip is discarded
 * (link lost, ERROR 1, CRC failure) the live recognizer is cancelled and its result thrown away.
 *
 * Recognition itself must run on the main thread, so [mainScope] must be a Main dispatcher scope.
 */
class LiveClipCoordinator(
    private val repo: ClipRepository,
    private val transcriber: Transcriber,
    private val mainScope: CoroutineScope,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private class Entry(val seq: Long, val rate: Int, val growing: Boolean, val beginMs: Long, val connectMs: Long) {
        @Volatile var firstDataMs = -1L
        @Volatile var endMs = -1L
        @Volatile var firstPartialMs = -1L
        var buffer: GrowingPcmBuffer? = null
        var conditioner: StreamingConditioner? = null
        var job: Job? = null
        val result = CompletableDeferred<String?>()

        val isLive: Boolean get() = job != null

        fun timings(transcriptMs: Long = -1) = ClipTimings(
            live = isLive, connectMs = connectMs, beginMs = beginMs, firstDataMs = firstDataMs,
            endMs = endMs, firstPartialMs = firstPartialMs, transcriptMs = transcriptMs,
        )
    }

    private val entries = ConcurrentHashMap<Long, Entry>()
    @Volatile private var connectMs = -1L

    private val _state = MutableStateFlow<LiveUiState?>(null)
    val state: StateFlow<LiveUiState?> = _state.asStateFlow()

    private val _active = MutableStateFlow(0)
    /** Number of live clips whose transcript is not settled yet (the sync service stays alive while > 0). */
    val active: StateFlow<Int> = _active.asStateFlow()

    fun onLinkUp() {
        connectMs = clock()
        DebugLog.i(TAG, "link up at $connectMs")
    }

    fun onBegin(seq: Long, sampleRate: Long, growing: Boolean) {
        entries.remove(seq)?.let { cancel(it) }
        val rate = if (sampleRate in 4000..192000) sampleRate.toInt() else 16000
        val e = Entry(seq, rate, growing, clock(), connectMs)
        entries[seq] = e
        DebugLog.i(TAG, "clip $seq begin growing=$growing (+${sinceLink(e.beginMs)} ms after link up)")
        if (growing && !transcriber.canRecognize()) {
            DebugLog.i(TAG, "clip $seq: live recognition not possible right now (permission / recognizer); will transcribe at CLIP_END")
        }
        if (growing && transcriber.canRecognize()) {
            val buffer = GrowingPcmBuffer()
            e.buffer = buffer
            e.conditioner = StreamingConditioner(rate)
            _active.update { it + 1 }
            _state.value = LiveUiState(seq, "", recording = true)
            e.job = mainScope.launch {
                try {
                    e.result.complete(transcriber.transcribeLive("live-$seq", buffer, rate) { text -> onPartial(e, text) })
                } catch (ce: CancellationException) {
                    e.result.complete(null)
                    throw ce
                } catch (t: Throwable) {
                    DebugLog.w(TAG, "live transcription of clip $seq failed", t)
                    e.result.complete(null)
                }
            }
        }
    }

    private fun onPartial(e: Entry, text: String) {
        if (e.firstPartialMs < 0 && text.isNotBlank()) {
            e.firstPartialMs = clock()
            DebugLog.i(TAG, "clip ${e.seq} first partial '$text' (${e.firstPartialMs - e.beginMs} ms after CLIP_BEGIN)")
        }
        if (entries[e.seq] === e) _state.value = LiveUiState(e.seq, text, recording = e.endMs < 0)
    }

    fun onFirstData(seq: Long) {
        val e = entries[seq] ?: return
        e.firstDataMs = clock()
        DebugLog.i(TAG, "clip $seq first DATA (${e.firstDataMs - e.beginMs} ms after CLIP_BEGIN)")
    }

    fun onData(seq: Long, pcm: ByteArray) {
        val e = entries[seq] ?: return
        val buffer = e.buffer ?: return
        e.conditioner?.let { buffer.append(it.process(pcm)) }
    }

    fun onEnd(seq: Long) {
        val e = entries[seq] ?: return
        e.endMs = clock()
        e.buffer?.finish()
        _state.update { if (it?.seq == seq) it.copy(recording = false) else it }
        DebugLog.i(TAG, "clip $seq CLIP_END (recording lasted ${e.endMs - e.beginMs} ms on the link)")
    }

    fun onAborted(seq: Long) {
        entries.remove(seq)?.let {
            DebugLog.i(TAG, "clip $seq aborted")
            cancel(it)
        }
    }

    /** Cancels every in-flight live clip (session over). */
    fun abortAll() {
        entries.keys.toList().forEach { onAborted(it) }
    }

    private fun cancel(e: Entry) {
        e.buffer?.cancel()
        if (e.job != null) {
            e.job?.cancel()
            e.result.complete(null)
            _active.update { (it - 1).coerceAtLeast(0) }
        }
        _state.update { if (it?.seq == e.seq) null else it }
    }

    /** The clip was verified and stored as [localId]. */
    fun onSaved(seq: Long, localId: String) {
        val e = entries.remove(seq)
        if (e == null) {
            mainScope.launch { transcriber.enqueue(localId) }
            return
        }
        DebugLog.i(TAG, "clip $seq saved as $localId (live=${e.isLive})")
        repo.update(localId) { it.copy(timings = e.timings()) }
        if (!e.isLive) {
            mainScope.launch { transcriber.enqueue(localId) }
            return
        }
        repo.update(localId) { it.copy(status = TranscriptionStatus.TRANSCRIBING, error = null) }
        mainScope.launch {
            try {
                val text = withTimeoutOrNull(LIVE_RESULT_TIMEOUT_MS) { e.result.await() }
                if (text == null) {
                    e.job?.cancel()
                    e.buffer?.cancel()
                }
                val now = clock()
                if (!text.isNullOrBlank()) {
                    repo.update(localId) {
                        it.copy(
                            status = TranscriptionStatus.DONE, transcript = text, error = null,
                            timings = e.timings(transcriptMs = now),
                        )
                    }
                    DebugLog.i(TAG, "clip $seq LIVE transcript ready ${now - e.endMs} ms after CLIP_END: '$text'")
                } else {
                    DebugLog.i(TAG, "clip $seq live transcript unusable (${if (text == null) "failed" else "empty"}); batch fallback")
                    transcriber.enqueue(localId)
                }
            } finally {
                _active.update { (it - 1).coerceAtLeast(0) }
                _state.update { if (it?.seq == seq) null else it }
            }
        }
    }

    private fun sinceLink(t: Long) = if (connectMs > 0) t - connectMs else -1

    private companion object {
        const val TAG = "TWatchLatency"
        /** After CLIP_END the recognizer needs a moment to finalize; beyond this the batch path takes over. */
        const val LIVE_RESULT_TIMEOUT_MS = 30_000L
    }
}
