package dev.twatch.mic.data

import dev.twatch.mic.ble.WatchInfo
import org.json.JSONArray
import org.json.JSONObject

/** NO_SPEECH: transcription ran fine but found nothing to transcribe (silence / room noise). Terminal, not a failure. */
/**
 * Phone-clock timestamps (epoch milliseconds, -1 = not observed) used to measure press -> transcript latency.
 * [endMs] is when CLIP_END arrived, i.e. when the watch finished sending the clip (for a live clip: just after the
 * recording ended).
 */
data class ClipTimings(
    val live: Boolean = false,
    /** Link up (connect + service discovery done) for the session that delivered the clip. */
    val connectMs: Long = -1,
    val beginMs: Long = -1,
    val firstDataMs: Long = -1,
    val endMs: Long = -1,
    /** First partial transcript of a live clip. */
    val firstPartialMs: Long = -1,
    val transcriptMs: Long = -1,
) {
    /** How long after the recording/transfer ended the transcript was ready, or null if unknown. */
    val transcriptAfterEndMs: Long?
        get() = if (transcriptMs > 0 && endMs > 0) (transcriptMs - endMs).coerceAtLeast(0) else null
}

enum class TranscriptionStatus { QUEUED, TRANSCRIBING, DONE, NO_SPEECH, FAILED }

data class ClipRecord(
    /** Local unique id: "w<seq>" for watch clips, "i<millis>" for imported WAVs. */
    val id: String,
    /** The watch's clip counter, or -1 for imported clips. */
    val watchSeq: Long,
    /** When the clip was recorded (watch RTC), or when it was received if the watch didn't know. Unix seconds. */
    val recordedAtUnix: Long,
    val receivedAtUnix: Long,
    val durationMs: Long,
    val sampleRate: Int,
    val fileName: String,
    val transcript: String = "",
    val status: TranscriptionStatus = TranscriptionStatus.QUEUED,
    /** Last failure / waiting reason, shown in the UI when [status] is not DONE. */
    val error: String? = null,
    /** [dev.twatch.mic.audio.AudioConditioner.VERSION] the processed WAV was made with; 0 = not processed yet. */
    val processingVersion: Int = 0,
    /** Identity of the watch the clip came from (its BLE address); empty for clips stored before this was tracked. */
    val watchId: String = "",
    /** Length of the raw PCM and its CRC-32, used to tell a re-sent clip from a different recording with the same seq. -1 = not computed yet. */
    val pcmBytes: Long = -1,
    val pcmCrc32: Long = -1,
    val timings: ClipTimings = ClipTimings(),
) {
    val isImported: Boolean get() = watchSeq < 0
}

/** Latest INFO read from the watch plus when we read it, and when the last complete sync finished. */
data class WatchStatus(
    val info: WatchInfo?,
    val infoReceivedAtUnix: Long,
    val lastSyncUnix: Long,
    /** protocol_version reported by a watch we can't talk to properly (0 = none seen). */
    val incompatibleProtocolVersion: Int = 0,
    /** How many new clips the last complete sync stored. */
    val lastSyncClips: Int = 0,
)

/** The on-disk index. Plain JSON so it stays inspectable and needs no annotation processing. */
data class ClipIndex(val clips: List<ClipRecord>, val watch: WatchStatus?) {

    fun toJson(): String {
        val root = JSONObject()
        root.put("version", 1)
        root.put("clips", JSONArray().also { arr -> clips.forEach { arr.put(it.toJson()) } })
        watch?.let { w ->
            root.put(
                "watch",
                JSONObject().apply {
                    put("infoReceivedAtUnix", w.infoReceivedAtUnix)
                    put("lastSyncUnix", w.lastSyncUnix)
                    put("incompatibleProtocolVersion", w.incompatibleProtocolVersion)
                    put("lastSyncClips", w.lastSyncClips)
                    w.info?.let { put("info", it.toJson()) }
                },
            )
        }
        return root.toString(2)
    }

    companion object {
        val EMPTY = ClipIndex(emptyList(), null)

        fun fromJson(text: String): ClipIndex {
            val root = JSONObject(text)
            val arr = root.optJSONArray("clips") ?: JSONArray()
            val clips = (0 until arr.length()).map { clipFromJson(arr.getJSONObject(it)) }
            val watch = root.optJSONObject("watch")?.let { w ->
                WatchStatus(
                    info = w.optJSONObject("info")?.let { infoFromJson(it) },
                    infoReceivedAtUnix = w.optLong("infoReceivedAtUnix", 0),
                    lastSyncUnix = w.optLong("lastSyncUnix", 0),
                    incompatibleProtocolVersion = w.optInt("incompatibleProtocolVersion", 0),
                    lastSyncClips = w.optInt("lastSyncClips", 0),
                )
            }
            return ClipIndex(clips, watch)
        }

        private fun ClipRecord.toJson() = JSONObject().apply {
            put("id", id)
            if (watchSeq >= 0) put("seq", watchSeq) // imported clips have no watch seq
            put("recordedAtUnix", recordedAtUnix)
            put("receivedAtUnix", receivedAtUnix)
            put("durationMs", durationMs)
            put("sampleRate", sampleRate)
            put("fileName", fileName)
            put("transcript", transcript)
            put("status", status.name)
            error?.let { put("error", it) }
            put("processingVersion", processingVersion)
            put("watchId", watchId)
            put("pcmBytes", pcmBytes)
            put("pcmCrc32", pcmCrc32)
            put(
                "timings",
                JSONObject().apply {
                    put("live", timings.live)
                    put("connectMs", timings.connectMs)
                    put("beginMs", timings.beginMs)
                    put("firstDataMs", timings.firstDataMs)
                    put("endMs", timings.endMs)
                    put("firstPartialMs", timings.firstPartialMs)
                    put("transcriptMs", timings.transcriptMs)
                },
            )
        }

        private fun clipFromJson(o: JSONObject) = ClipRecord(
            id = o.getString("id"),
            // "seq" is the current key; "watchSeq" was written by earlier builds
            watchSeq = o.optLong("seq", o.optLong("watchSeq", -1)),
            recordedAtUnix = o.optLong("recordedAtUnix", 0),
            receivedAtUnix = o.optLong("receivedAtUnix", 0),
            durationMs = o.optLong("durationMs", 0),
            sampleRate = o.optInt("sampleRate", 16000),
            fileName = o.getString("fileName"),
            transcript = o.optString("transcript", ""),
            status = runCatching { TranscriptionStatus.valueOf(o.optString("status")) }
                .getOrDefault(TranscriptionStatus.QUEUED),
            error = if (o.has("error")) o.optString("error") else null,
            processingVersion = o.optInt("processingVersion", 0),
            watchId = o.optString("watchId", ""),
            pcmBytes = o.optLong("pcmBytes", -1),
            pcmCrc32 = o.optLong("pcmCrc32", -1),
            timings = o.optJSONObject("timings")?.let { t ->
                ClipTimings(
                    live = t.optBoolean("live"),
                    connectMs = t.optLong("connectMs", -1),
                    beginMs = t.optLong("beginMs", -1),
                    firstDataMs = t.optLong("firstDataMs", -1),
                    endMs = t.optLong("endMs", -1),
                    firstPartialMs = t.optLong("firstPartialMs", -1),
                    transcriptMs = t.optLong("transcriptMs", -1),
                )
            } ?: ClipTimings(),
        )

        private fun WatchInfo.toJson() = JSONObject().apply {
            put("protocolVersion", protocolVersion)
            put("batteryPercent", batteryPercent ?: -1)
            put("batteryMv", batteryMv)
            put("charging", charging)
            put("usbPowerPresent", usbPowerPresent)
            put("bufferFull", bufferFull)
            put("firmwareVersion", firmwareVersion)
            put("pendingBytes", pendingBytes)
            put("pendingClips", pendingClips)
        }

        private fun infoFromJson(o: JSONObject) = WatchInfo(
            protocolVersion = o.optInt("protocolVersion", 1),
            batteryPercent = o.optInt("batteryPercent", -1).takeIf { it >= 0 },
            batteryMv = o.optInt("batteryMv", 0),
            charging = o.optBoolean("charging"),
            usbPowerPresent = o.optBoolean("usbPowerPresent"),
            bufferFull = o.optBoolean("bufferFull"),
            firmwareVersion = o.optInt("firmwareVersion", 0),
            pendingBytes = o.optLong("pendingBytes", 0),
            pendingClips = o.optLong("pendingClips", 0),
        )
    }
}
