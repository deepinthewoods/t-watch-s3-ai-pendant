package dev.twatch.mic.asr

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.speech.ModelDownloadListener
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import dev.twatch.mic.log.DebugLog
import androidx.core.content.ContextCompat
import dev.twatch.mic.data.ClipRecord
import dev.twatch.mic.data.ClipRepository
import dev.twatch.mic.data.TranscriptionStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

/** Progress of the current transcription batch: [done] of [total] clips finished (both 0 when idle). */
data class TranscriptionProgress(val done: Int = 0, val total: Int = 0)

/**
 * Transcribes stored clips one at a time with the on-device [SpeechRecognizer].
 *
 * Must be driven from the main thread ([scope] should be Dispatchers.Main): SpeechRecognizer requires it.
 * The clip's PCM is streamed into the recognizer through a pipe (EXTRA_AUDIO_SOURCE). Long clips use a segmented
 * session; if the recognizer ends early (silence timeout, no segmented support) the remaining audio is fed to a
 * fresh session, so a clip with long pauses is still transcribed end to end (best effort, see [transcribe]).
 */
class Transcriber(
    private val context: Context,
    private val repo: ClipRepository,
    private val scope: CoroutineScope,
) {
    private val mainExecutor = ContextCompat.getMainExecutor(context)
    private val queue = ArrayDeque<String>()
    private val waitingForModel = HashSet<String>()
    private var worker: Job? = null
    private var downloadRecognizer: SpeechRecognizer? = null

    private val _busy = MutableStateFlow(false)
    /** True while any clip is queued or being transcribed. */
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    /** A user-facing note about the recognizer itself (model downloading, unavailable, permission). */
    val message: StateFlow<String?> = _message.asStateFlow()

    private val _progress = MutableStateFlow(TranscriptionProgress())
    val progress: StateFlow<TranscriptionProgress> = _progress.asStateFlow()
    private var batchTotal = 0
    private var batchDone = 0
    private var currentId: String? = null

    private fun publishProgress() {
        _progress.value = TranscriptionProgress(batchDone, batchTotal)
    }

    private fun addToQueue(id: String) {
        if (id in queue || id == currentId) return
        if (worker?.isActive != true && queue.isEmpty()) {
            batchTotal = 0
            batchDone = 0
        }
        queue.addLast(id)
        batchTotal++
        publishProgress()
    }

    fun enqueue(id: String) {
        repo.update(id) { it.copy(status = TranscriptionStatus.QUEUED, error = null) }
        addToQueue(id)
        startWorker()
    }

    /** Re-queues every clip that is still waiting (e.g. after a permission grant or app start). */
    fun resumePending() {
        repo.clips.value.filter { it.status == TranscriptionStatus.QUEUED }
            .reversed() // oldest first
            .forEach { addToQueue(it.id) }
        if (queue.isNotEmpty()) startWorker()
    }

    private fun startWorker() {
        if (worker?.isActive == true) return
        _busy.value = true
        worker = scope.launch {
            try {
                while (queue.isNotEmpty()) {
                    val id = queue.removeFirst()
                    currentId = id
                    try {
                        process(id)
                    } finally {
                        currentId = null
                        batchDone++
                        publishProgress()
                    }
                }
            } finally {
                _busy.value = false
                batchTotal = 0
                batchDone = 0
                publishProgress()
            }
        }
    }

    private suspend fun process(id: String) {
        val record = repo.find(id) ?: return
        if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
            _message.value = "On-device speech recognition is not available on this device."
            fail(id, "On-device speech recognition is not available")
            return
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            // The platform RecognitionService requires RECORD_AUDIO from the caller even when audio is supplied.
            _message.value = "Allow the microphone permission: the speech recognizer requires it, even for files."
            repo.update(id) {
                it.copy(status = TranscriptionStatus.QUEUED, error = "Waiting for the microphone permission")
            }
            return
        }
        repo.update(id) { it.copy(status = TranscriptionStatus.TRANSCRIBING, error = null) }
        // Transcribe the conditioned audio (also regenerates it for old clips / after an algorithm change).
        val audio = runCatching { repo.ensureProcessed(id) }.getOrNull()
        if (audio == null) {
            fail(id, "Could not prepare the audio for transcription")
            return
        }
        val tag = resolveLanguage(id) ?: return
        when (val r = transcribe(record, audio, tag)) {
            is Outcome.Text -> {
                _message.value = null
                asr("clip $id finished: ${if (r.text.isBlank()) "NO_SPEECH" else "DONE"} text='${r.text}'")
                // Never store an empty DONE: a clip the recognizer heard nothing in is NO_SPEECH, not a failure.
                val now = System.currentTimeMillis()
                repo.update(id) {
                    val t = it.timings.copy(transcriptMs = now)
                    if (r.text.isBlank()) {
                        it.copy(status = TranscriptionStatus.NO_SPEECH, transcript = "", error = null, timings = t)
                    } else {
                        it.copy(status = TranscriptionStatus.DONE, transcript = r.text, error = null, timings = t)
                    }
                }
                DebugLog.i(LATENCY_TAG, "clip $id batch transcript ready; ${r.text.length} chars")
            }
            is Outcome.Failure -> handleFailure(id, tag, r.code)
        }
    }

    private fun handleFailure(id: String, tag: String, code: Int) {
        when (code) {
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                _message.value = "Allow the microphone permission: the speech recognizer requires it, even for files."
                repo.update(id) {
                    it.copy(status = TranscriptionStatus.QUEUED, error = "Waiting for the microphone permission")
                }
            }
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> {
                cachedLanguage = null
                waitingForModel += id
                startModelDownload(tag)
                fail(id, "Speech model for $tag isn't installed; downloading. It will retry automatically.")
            }
            else -> fail(id, errorText(code))
        }
    }

    private fun fail(id: String, message: String) {
        repo.update(id) { it.copy(status = TranscriptionStatus.FAILED, error = message) }
    }

    // ---- language model -------------------------------------------------------------------------------------

    /** The language tag known to work, so live clips don't pay for a support check before every recording. */
    @Volatile private var cachedLanguage: String? = null

    /** Asks the recognizer which models are installed (cached once a usable language is found). */
    private suspend fun lookupLanguage(): LanguagePicker.Choice {
        cachedLanguage?.let { return LanguagePicker.Choice.Installed(it) }
        val device = Locale.getDefault().toLanguageTag()
        val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        try {
            val support = withTimeoutOrNull(10_000) { checkSupport(recognizer, device) }
            val choice = if (support == null) {
                LanguagePicker.Choice.TryAnyway(device)
            } else {
                LanguagePicker.pick(
                    device,
                    support.installedOnDeviceLanguages,
                    support.supportedOnDeviceLanguages,
                    support.pendingOnDeviceLanguages,
                )
            }
            when (choice) {
                is LanguagePicker.Choice.Installed -> cachedLanguage = choice.tag
                is LanguagePicker.Choice.TryAnyway -> cachedLanguage = choice.tag
                is LanguagePicker.Choice.NeedsDownload -> Unit
            }
            return choice
        } finally {
            recognizer.destroy()
        }
    }

    /** Returns the language tag to recognize with, or null if the clip was parked waiting for a model download. */
    private suspend fun resolveLanguage(id: String): String? =
        when (val choice = lookupLanguage()) {
            is LanguagePicker.Choice.Installed -> choice.tag
            is LanguagePicker.Choice.TryAnyway -> choice.tag
            is LanguagePicker.Choice.NeedsDownload -> {
                waitingForModel += id
                startModelDownload(choice.tag)
                fail(id, "Speech model for ${choice.tag} isn't installed; downloading. It will retry automatically.")
                null
            }
        }

    /** Resolves the language ahead of time (app start) so the first live clip can start its recognizer at once. */
    fun warmUp() {
        scope.launch {
            if (!canRecognize()) return@launch
            runCatching { lookupLanguage() }
        }
    }

    fun canRecognize(): Boolean =
        SpeechRecognizer.isOnDeviceRecognitionAvailable(context) &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private suspend fun checkSupport(recognizer: SpeechRecognizer, tag: String): RecognitionSupport? =
        suspendCancellableCoroutine { cont ->
            recognizer.checkRecognitionSupport(
                baseIntent(tag),
                mainExecutor,
                object : RecognitionSupportCallback {
                    override fun onSupportResult(recognitionSupport: RecognitionSupport) {
                        if (cont.isActive) cont.resume(recognitionSupport)
                    }

                    override fun onError(error: Int) {
                        if (cont.isActive) cont.resume(null)
                    }
                },
            )
        }

    private fun startModelDownload(tag: String) {
        if (downloadRecognizer != null) return // already downloading
        _message.value = "Downloading the on-device speech model for $tag..."
        val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        downloadRecognizer = recognizer
        val intent = baseIntent(tag)
        if (Build.VERSION.SDK_INT >= 34) {
            recognizer.triggerModelDownload(
                intent,
                mainExecutor,
                object : ModelDownloadListener {
                    override fun onProgress(completedPercent: Int) {
                        _message.value = "Downloading the on-device speech model for $tag ($completedPercent%)..."
                    }

                    override fun onSuccess() {
                        _message.value = "Speech model for $tag is ready."
                        finishDownload()
                        retryWaiting()
                    }

                    override fun onScheduled() {
                        _message.value = "Speech model download for $tag is scheduled (needs Wi-Fi/charging?)."
                    }

                    override fun onError(error: Int) {
                        _message.value = "Speech model download for $tag failed (error $error). Retry a clip later."
                        finishDownload()
                    }
                },
            )
        } else {
            recognizer.triggerModelDownload(intent)
            _message.value = "Requested the speech model for $tag; retry the clip once it has downloaded."
        }
    }

    private fun finishDownload() {
        downloadRecognizer?.destroy()
        downloadRecognizer = null
    }

    private fun retryWaiting() {
        val ids = waitingForModel.toList()
        waitingForModel.clear()
        ids.forEach { enqueue(it) }
    }

    // ---- recognition ----------------------------------------------------------------------------------------

    private sealed interface Outcome {
        class Text(val text: String) : Outcome
        class Failure(val code: Int) : Outcome
    }

    private class Pass(val segments: List<String>, val error: Int?, val writerFinished: Boolean, val bytesWritten: Long)

    /**
     * Streams the clip through one or more recognizer sessions. A session that ends before the audio has been
     * fully consumed (silence timeout, non-segmented recognizer) is followed by another one starting shortly before
     * the point the previous one stopped reading (the pipe buffer makes the exact point unknowable, so we back up
     * by [RESTART_SLACK_BYTES]; a few words may repeat rather than be lost).
     */
    private suspend fun transcribe(record: ClipRecord, file: File, tag: String): Outcome {
        val source = FilePcmSource(file)
        val first = transcribeOnce(record.id, source, record.sampleRate, tag, startSegmented = true)
        if (first is Outcome.Text && first.text.isBlank()) {
            // Heard nothing in a segmented session. Before calling it silence, try once without segmentation.
            asr("segmented session produced no text for ${record.id}; retrying once without EXTRA_SEGMENTED_SESSION")
            val second = transcribeOnce(record.id, source, record.sampleRate, tag, startSegmented = false)
            return when {
                second is Outcome.Failure &&
                    (second.code == SpeechRecognizer.ERROR_NO_MATCH || second.code == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) ->
                    Outcome.Text("")
                else -> second
            }
        }
        return first
    }

    /**
     * Live transcription of a clip that is still being recorded: [source] grows as audio arrives and ends when the
     * clip does. [onText] receives the transcript so far (committed text plus the current partial) every time it
     * changes. Returns the final transcript (blank = nothing heard), or null when live recognition is not possible or
     * failed, in which case the caller falls back to batch transcription of the stored clip. Cancelling the calling
     * coroutine tears the recognizer down.
     */
    suspend fun transcribeLive(label: String, source: PcmSource, rate: Int, onText: (String) -> Unit): String? {
        if (!canRecognize()) return null
        val tag = when (val choice = lookupLanguage()) {
            is LanguagePicker.Choice.Installed -> choice.tag
            is LanguagePicker.Choice.TryAnyway -> choice.tag
            is LanguagePicker.Choice.NeedsDownload -> {
                startModelDownload(choice.tag)
                return null
            }
        }
        val r = transcribeOnce(label, source, rate, tag, startSegmented = true, live = true, onText = onText)
        return (r as? Outcome.Text)?.text
    }

    private suspend fun transcribeOnce(
        label: String,
        source: PcmSource,
        rate: Int,
        tag: String,
        startSegmented: Boolean,
        live: Boolean = false,
        onText: ((String) -> Unit)? = null,
    ): Outcome {
        val minAdvance = rate * 2L // one second of 16-bit mono
        val texts = ArrayList<String>()
        var offset = 0L
        var segmented = startSegmented
        var passes = 0
        var transientRetries = 0
        while (true) {
            passes++
            asr("pass $passes for $label: offset=$offset segmented=$segmented live=$live")
            val pass = runPass(
                source, rate, offset, tag, segmented,
                // a live clip must not wait before its first session; later passes keep the gap that avoids "busy"
                gapMs = if (live && passes == 1) 0 else SESSION_GAP_MS,
                onText = onText?.let { cb ->
                    { segs: List<String>, partial: String? -> cb(join(texts + segs + listOfNotNull(partial))) }
                },
            )
            asr(
                "pass $passes ended: error=${pass.error} segments=${pass.segments.size} " +
                    "writerFinished=${pass.writerFinished} bytesWritten=${pass.bytesWritten}",
            )
            texts += pass.segments
            val err = pass.error
            if (err != null && err in TRANSIENT_ERRORS && transientRetries < MAX_TRANSIENT_RETRIES) {
                // The on-device recognizer service is still busy with the previous session (or restarting).
                // a live clip is being recorded right now: retry quickly (the audio is buffered, nothing is lost)
                val wait = (if (live) LIVE_TRANSIENT_BACKOFF_MS else TRANSIENT_BACKOFF_MS) shl transientRetries
                transientRetries++
                asr("transient recognizer error $err; retry $transientRetries/$MAX_TRANSIENT_RETRIES in ${wait}ms")
                delay(wait)
                continue
            }
            if (err != null && err != SpeechRecognizer.ERROR_NO_MATCH && err != SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                val fallbackable = err != SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS &&
                    err != SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED &&
                    err != SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE &&
                    err !in TRANSIENT_ERRORS
                if (segmented && texts.isEmpty() && passes == 1 && fallbackable) {
                    DebugLog.w(TAG, "segmented session failed ($err); retrying without EXTRA_SEGMENTED_SESSION")
                    segmented = false
                    continue
                }
                // Keep what we have if the failure came after some text was recognized.
                return if (texts.isNotEmpty() && err == ERR_TIMEOUT) Outcome.Text(join(texts)) else Outcome.Failure(err)
            }
            if (pass.writerFinished || passes >= MAX_PASSES) break
            val resumeAt = ((pass.bytesWritten - RESTART_SLACK_BYTES).coerceAtLeast(0) / 2) * 2
            if (resumeAt - offset < minAdvance) {
                // A stored clip that didn't advance is done; a live clip is still being recorded, so keep listening.
                if (!live) break
                delay(LIVE_RESTART_DELAY_MS)
            }
            offset = maxOf(offset, resumeAt)
        }
        return Outcome.Text(join(texts))
    }

    private fun join(texts: List<String>) = texts.filter { it.isNotBlank() }.joinToString(" ") { it.trim() }

    private suspend fun runPass(
        source: PcmSource,
        rate: Int,
        startOffset: Long,
        tag: String,
        segmented: Boolean,
        gapMs: Long,
        onText: ((List<String>, String?) -> Unit)?,
    ): Pass {
        if (gapMs > 0) delay(gapMs)
        val pipe = ParcelFileDescriptor.createPipe()
        val readFd = pipe[0]
        val writeFd = pipe[1]
        val written = AtomicLong(startOffset)
        val writerDone = AtomicBoolean(false)
        val lastActivity = AtomicLong(SystemClock.elapsedRealtime())
        fun touch() = lastActivity.set(SystemClock.elapsedRealtime())

        val writer = Thread({
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(writeFd).use { out ->
                    val buf = ByteArray(8192)
                    var pos = startOffset
                    while (true) {
                        val n = source.read(pos, buf)
                        if (n == PcmSource.END) {
                            writerDone.set(true)
                            break
                        }
                        if (n < 0) break // cancelled
                        out.write(buf, 0, n)
                        pos += n
                        written.set(pos)
                        touch()
                    }
                }
            } catch (_: IOException) {
                // The recognizer closed its end early; the pass result tells how far we got.
            }
        }, "asr-pcm-writer").apply { isDaemon = true }

        val result = CompletableDeferred<Pass>()
        val segments = ArrayList<String>()
        // Observed on the Pixel: the final onResults bundle can be empty even though partial results carried the
        // text ("Five six seven eight nine"). Keep the latest partial and use it if no final text arrives for it.
        var pendingPartial: String? = null
        fun flushPending() {
            pendingPartial?.let { segments += it }
            pendingPartial = null
        }
        fun finish(error: Int?) {
            result.complete(Pass(segments.toList(), error, writerDone.get(), written.get()))
        }

        fun textOf(bundle: Bundle?): String? =
            bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()
                ?.takeIf { it.isNotEmpty() }

        val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        var watchdog: Job? = null
        try {
            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    asr("onReadyForSpeech")
                    touch()
                }

                override fun onBeginningOfSpeech() {
                    asr("onBeginningOfSpeech")
                    touch()
                }

                override fun onRmsChanged(rmsdB: Float) = touch()
                override fun onBufferReceived(buffer: ByteArray?) = touch()

                override fun onEndOfSpeech() {
                    asr("onEndOfSpeech")
                    touch()
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    asr("onPartialResults '${allTexts(partialResults)}'")
                    touch()
                    textOf(partialResults)?.let {
                        pendingPartial = it
                        onText?.invoke(segments.toList(), it)
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) = touch()

                override fun onSegmentResults(segmentResults: Bundle) {
                    asr("onSegmentResults '${allTexts(segmentResults)}'")
                    touch()
                    val text = textOf(segmentResults)
                    if (text != null) segments += text else flushPending()
                    pendingPartial = null
                    onText?.invoke(segments.toList(), null)
                }

                override fun onEndOfSegmentedSession() {
                    asr("onEndOfSegmentedSession (segments=${segments.size}, pendingPartial='${pendingPartial ?: ""}')")
                    flushPending()
                    finish(null)
                }

                override fun onResults(results: Bundle?) {
                    asr("onResults '${allTexts(results)}' (segments so far=${segments.size})")
                    // Segmented sessions deliver text via onSegmentResults; only use this when nothing came that way.
                    val text = textOf(results)
                    if (segments.isEmpty() && text != null) segments += text else if (segments.isEmpty()) flushPending()
                    pendingPartial = null
                    onText?.invoke(segments.toList(), null)
                    finish(null)
                }

                override fun onError(error: Int) {
                    asr("onError $error (${errorText(error)}) pendingPartial='${pendingPartial ?: ""}'")
                    if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                        flushPending()
                    }
                    finish(error)
                }
            })

            val intent = baseIntent(tag).apply {
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, readFd)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, rate)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true) // partials are only logged
                if (segmented) putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, true)
            }
            recognizer.startListening(intent)
            writer.start()

            watchdog = scope.launch {
                var stopRequested = false
                while (isActive && !result.isCompleted) {
                    delay(2_000)
                    val idle = SystemClock.elapsedRealtime() - lastActivity.get()
                    if (writerDone.get()) {
                        if (idle > FLUSH_WAIT_MS && !stopRequested) {
                            stopRequested = true
                            recognizer.stopListening()
                        }
                        if (idle > FLUSH_WAIT_MS * 2 + 10_000) finish(ERR_TIMEOUT)
                    } else if (idle > STALL_MS) {
                        finish(ERR_TIMEOUT)
                    }
                }
            }
            return result.await()
        } finally {
            watchdog?.cancel()
            runCatching { recognizer.destroy() }
            runCatching { readFd.close() }
            runCatching { writeFd.close() }
        }
    }

    private fun asr(msg: String) {
        DebugLog.i(ASR_TAG, msg)
    }

    private fun allTexts(bundle: Bundle?): String =
        bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.joinToString(" | ") ?: "<none>"

    /** Queues every stored clip again (debug: re-run transcription without new transfers). */
    fun retranscribeAll() {
        repo.clips.value.reversed().forEach { enqueue(it.id) } // oldest first
    }

    private fun baseIntent(tag: String) = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, tag)
        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
    }

    private fun errorText(code: Int): String = when (code) {
        ERR_TIMEOUT -> "The recognizer stopped responding"
        SpeechRecognizer.ERROR_AUDIO -> "Audio error"
        SpeechRecognizer.ERROR_CLIENT -> "Recognizer client error"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Missing permission"
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Network error"
        SpeechRecognizer.ERROR_NO_MATCH -> "No speech recognized"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Recognizer busy; retry"
        SpeechRecognizer.ERROR_SERVER, SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> "Recognizer service error"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech heard"
        SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "Too many requests; retry later"
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "Language not supported"
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "Language model not available"
        SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT -> "Cannot check language support"
        else -> "Recognition error $code"
    }

    private companion object {
        const val TAG = "Transcriber"
        const val ASR_TAG = "TWatchAsr"
        const val LATENCY_TAG = "TWatchLatency"
        /** Pause before re-opening a live session that ended while the clip is still being recorded. */
        const val LIVE_RESTART_DELAY_MS = 300L
        /** ERROR_RECOGNIZER_BUSY, ERROR_TOO_MANY_REQUESTS, ERROR_SERVER_DISCONNECTED: seen when sessions follow each other too fast. */
        val TRANSIENT_ERRORS = setOf(
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
            SpeechRecognizer.ERROR_TOO_MANY_REQUESTS,
            SpeechRecognizer.ERROR_SERVER_DISCONNECTED,
        )
        const val MAX_TRANSIENT_RETRIES = 4
        const val TRANSIENT_BACKOFF_MS = 600L
        const val LIVE_TRANSIENT_BACKOFF_MS = 200L
        /** Pause before each session so the previous one has fully released the service. */
        const val SESSION_GAP_MS = 400L
        const val ERR_TIMEOUT = -2
        const val MAX_PASSES = 200
        const val RESTART_SLACK_BYTES = 128 * 1024L
        /** After all audio has been delivered, ask the recognizer to finish if it has been quiet this long. */
        const val FLUSH_WAIT_MS = 20_000L
        /** Abandon a session that has produced no activity at all for this long. */
        const val STALL_MS = 90_000L
    }
}
