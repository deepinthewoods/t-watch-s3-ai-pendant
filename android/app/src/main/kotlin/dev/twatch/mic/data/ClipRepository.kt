package dev.twatch.mic.data

import dev.twatch.mic.audio.AudioConditioner
import dev.twatch.mic.ble.ClipAssembler
import dev.twatch.mic.ble.ClipSink
import dev.twatch.mic.ble.ReceivedClip
import dev.twatch.mic.ble.WatchInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Clip storage: WAV files under `<dir>/clips/` plus a JSON index (`<dir>/index.json`), exposed as StateFlows.
 * Free of Android classes so it can be unit-tested with a temp folder.
 */
class ClipRepository(
    private val dir: File,
    private val nowUnix: () -> Long = { System.currentTimeMillis() / 1000 },
) {

    private val clipsDir = File(dir, "clips").also { it.mkdirs() }
    private val indexFile = File(dir, "index.json")
    private val lock = Any()

    private val _clips = MutableStateFlow<List<ClipRecord>>(emptyList())
    /**
     * Newest first. Ordered by when the phone *received* the clip (then watch seq), not by the watch's recording time:
     * the watch RTC can be wrong (it is only set at the end of a sync), and a bogus time must not push a fresh clip
     * to the bottom of the list.
     */
    val clips: StateFlow<List<ClipRecord>> = _clips.asStateFlow()

    private val _watch = MutableStateFlow<WatchStatus?>(null)
    val watchStatus: StateFlow<WatchStatus?> = _watch.asStateFlow()

    init {
        // A crash mid-transcription leaves TRANSCRIBING behind; treat it as queued again (only at process start).
        loadFromDisk { if (it.status == TranscriptionStatus.TRANSCRIBING) it.copy(status = TranscriptionStatus.QUEUED) else it }
    }

    private fun loadFromDisk(adjust: (ClipRecord) -> ClipRecord) {
        synchronized(lock) {
            val index = runCatching { if (indexFile.exists()) ClipIndex.fromJson(indexFile.readText()) else ClipIndex.EMPTY }
                .getOrDefault(ClipIndex.EMPTY)
            _clips.value = sorted(
                index.clips.map {
                    val c = adjust(it)
                    // clips stored by earlier builds may carry a bogus (future) watch time
                    c.copy(recordedAtUnix = plausibleRecordedAt(c.recordedAtUnix, c.receivedAtUnix))
                },
            )
            _watch.value = index.watch
        }
    }

    /**
     * Re-reads the index from disk and publishes it to every collector. The repository is a process-wide singleton
     * (see TWatchApp) and persists synchronously on every write, so this normally changes nothing; it is a safety net
     * the UI calls on resume so it can never keep showing a stale snapshot.
     */
    fun reloadFromDisk() = loadFromDisk { it }

    /** The WAV exactly as received from the watch / imported (ground truth, never modified). */
    fun rawFile(record: ClipRecord): File = File(clipsDir, record.fileName)

    /** The conditioned WAV (DC removed, high-passed, transient muted, normalised); this is what is transcribed and played. */
    fun processedFile(record: ClipRecord): File =
        File(clipsDir, record.fileName.removeSuffix(".wav") + "_processed.wav")

    /** What to play: the processed WAV when it is current, otherwise the raw one. */
    fun playbackFile(record: ClipRecord): File {
        val processed = processedFile(record)
        return if (record.processingVersion == AudioConditioner.VERSION && processed.exists()) processed else rawFile(record)
    }

    private val processLock = Mutex()

    /**
     * Makes sure the processed WAV for [id] exists and was made by the current [AudioConditioner.VERSION], creating
     * it from the raw WAV if needed (new clips, old clips, algorithm changes, retries). Always derives from the raw
     * file, so it is safe to call repeatedly. Returns the processed file, or null if the clip/raw file is missing.
     */
    suspend fun ensureProcessed(id: String): File? = withContext(Dispatchers.IO) {
        processLock.withLock {
            val record = find(id) ?: return@withLock null
            val out = processedFile(record)
            if (record.processingVersion == AudioConditioner.VERSION && out.exists()) return@withLock out
            val bytes = rawFile(record).takeIf { it.exists() }?.readBytes() ?: return@withLock null
            val info = Wav.parse(bytes) ?: return@withLock null
            val pcm = bytes.copyOfRange(info.dataOffset, info.dataOffset + info.dataLength)
            val result = AudioConditioner.process(pcm, record.sampleRate)
            val tmp = File(clipsDir, out.name + ".tmp")
            tmp.outputStream().buffered().use { Wav.write(it, result.pcm, record.sampleRate) }
            check(tmp.renameTo(out) || (out.delete() && tmp.renameTo(out))) { "could not move $tmp" }
            update(id) { it.copy(processingVersion = AudioConditioner.VERSION) }
            out
        }
    }

    /** Processes every clip whose processed WAV is missing or outdated (call once at app start). */
    suspend fun reprocessStale() {
        for (record in _clips.value.filter { it.processingVersion != AudioConditioner.VERSION }) {
            runCatching { ensureProcessed(record.id) }
        }
    }

    fun find(id: String): ClipRecord? = _clips.value.firstOrNull { it.id == id }

    /** A [ClipSink] bound to one watch, for [dev.twatch.mic.ble.TransferSession]. */
    fun sinkFor(watchId: String): ClipSink = object : ClipSink {
        override suspend fun hasIdenticalClip(seq: Long, byteLength: Long, crc32: Long) =
            this@ClipRepository.hasIdenticalClip(watchId, seq, byteLength, crc32)

        override suspend fun saveClip(clip: ReceivedClip) = this@ClipRepository.saveClip(watchId, clip)
    }

    private fun belongsTo(record: ClipRecord, watchId: String) =
        record.watchId == watchId || record.watchId.isEmpty() // legacy records belong to the current association

    /**
     * True if this watch already delivered a clip with this [seq] whose raw PCM has the same length and CRC-32.
     * Clips are keyed by (watchId, seq) and a seq alone is not trusted: a watch that lost its counter (power loss during
     * erase) or a replacement watch can reuse a seq for a different recording, which must be stored as a new clip.
     */
    suspend fun hasIdenticalClip(watchId: String, seq: Long, byteLength: Long, crc32: Long): Boolean =
        withContext(Dispatchers.IO) {
            if (seq < 0) return@withContext false
            val candidates = _clips.value.filter { it.watchSeq == seq && belongsTo(it, watchId) }
            for (c in candidates) {
                val (len, crc) = fingerprint(c) ?: continue
                if (len == byteLength && crc == (crc32 and 0xFFFFFFFFL)) {
                    if (c.watchId.isEmpty()) update(c.id) { it.copy(watchId = watchId) } // adopt legacy record
                    return@withContext true
                }
            }
            false
        }

    /** Length and CRC-32 of a stored clip's raw PCM; computed from the raw file (and remembered) for legacy records. */
    private fun fingerprint(c: ClipRecord): Pair<Long, Long>? {
        if (c.pcmBytes >= 0 && c.pcmCrc32 >= 0) return c.pcmBytes to c.pcmCrc32
        val bytes = rawFile(c).takeIf { it.exists() }?.readBytes() ?: return null
        val info = Wav.parse(bytes) ?: return null
        val crc = ClipAssembler.crc32(bytes.copyOfRange(info.dataOffset, info.dataOffset + info.dataLength))
        val len = info.dataLength.toLong()
        update(c.id) { it.copy(pcmBytes = len, pcmCrc32 = crc) }
        return len to crc
    }

    /**
     * Stores a verified watch clip as a new record (never overwriting an existing file) and returns its local id,
     * or null if it could not be stored.
     */
    suspend fun saveClip(watchId: String, clip: ReceivedClip): String? = withContext(Dispatchers.IO) {
        val record = runCatching {
            addClip(
                idBase = "w${clip.seq}",
                watchSeq = clip.seq,
                watchId = watchId,
                recordedAt = plausibleRecordedAt(clip.startUnixSeconds, nowUnix()),
                pcm = clip.pcm,
                sampleRate = clip.sampleRate.toInt(),
            )
        }.getOrNull() ?: return@withContext null
        // The raw clip is safe on disk; a conditioning failure must not stop the ACK (it is retried lazily).
        runCatching { ensureProcessed(record.id) }
        record.id
    }

    /** Adds an imported 16 kHz mono 16-bit clip (no watch seq). */
    suspend fun addImported(pcm: ByteArray, sampleRate: Int): ClipRecord = withContext(Dispatchers.IO) {
        val record = addClip("i${System.currentTimeMillis()}", -1, "", nowUnix(), pcm, sampleRate)
        runCatching { ensureProcessed(record.id) }
        find(record.id) ?: record
    }

    /** Picks `base`, or `base_2`, `base_3`... so neither an id nor a file name is ever reused. */
    private fun uniqueId(base: String): String {
        var id = base
        var n = 1
        while (_clips.value.any { it.id == id } || File(clipsDir, "clip_$id.wav").exists()) {
            n++
            id = "${base}_$n"
        }
        return id
    }

    private fun addClip(
        idBase: String,
        watchSeq: Long,
        watchId: String,
        recordedAt: Long,
        pcm: ByteArray,
        sampleRate: Int,
    ): ClipRecord {
        val record: ClipRecord
        synchronized(lock) {
            val id = uniqueId(idBase)
            val fileName = "clip_$id.wav"
            val file = File(clipsDir, fileName)
            val tmp = File(clipsDir, "$fileName.tmp")
            tmp.outputStream().buffered().use { Wav.write(it, pcm, sampleRate) }
            check(tmp.renameTo(file)) { "could not move $tmp" }
            record = ClipRecord(
                id = id,
                watchSeq = watchSeq,
                recordedAtUnix = recordedAt,
                receivedAtUnix = nowUnix(),
                durationMs = Wav.durationMs(pcm.size.toLong(), sampleRate.toLong()),
                sampleRate = sampleRate,
                fileName = fileName,
                watchId = watchId,
                pcmBytes = pcm.size.toLong(),
                pcmCrc32 = ClipAssembler.crc32(pcm),
            )
            _clips.value = sorted(_clips.value + record)
            persistLocked()
        }
        return record
    }

    /** Atomically replaces the record with [id] using [change]; no-op if it doesn't exist. */
    fun update(id: String, change: (ClipRecord) -> ClipRecord) {
        synchronized(lock) {
            val list = _clips.value
            if (list.none { it.id == id }) return
            _clips.value = sorted(list.map { if (it.id == id) change(it) else it })
            persistLocked()
        }
    }

    /**
     * Removes a clip: its record and both WAV files. The raw audio is the only copy on the phone, so callers confirm
     * with the user first. A transcription that is queued or running for it simply finds nothing to do.
     */
    fun delete(id: String): Boolean {
        val record = find(id) ?: return false
        synchronized(lock) {
            _clips.value = _clips.value.filterNot { it.id == id }
            persistLocked()
        }
        rawFile(record).delete()
        processedFile(record).delete()
        File(clipsDir, rawFile(record).name + ".tmp").delete()
        return true
    }

    fun recordInfo(info: WatchInfo) {
        synchronized(lock) {
            _watch.value = (_watch.value ?: WatchStatus(null, 0, 0))
                .copy(info = info, infoReceivedAtUnix = nowUnix(), incompatibleProtocolVersion = 0)
            persistLocked()
        }
    }

    /** The watch reported an unsupported protocol_version: remember it for the UI and drop stale battery data. */
    fun recordIncompatible(protocolVersion: Int) {
        synchronized(lock) {
            _watch.value = (_watch.value ?: WatchStatus(null, 0, 0))
                .copy(info = null, infoReceivedAtUnix = 0, incompatibleProtocolVersion = protocolVersion)
            persistLocked()
        }
    }

    fun recordSyncCompleted(newClips: Int = 0) {
        synchronized(lock) {
            _watch.value = (_watch.value ?: WatchStatus(null, 0, 0))
                .copy(lastSyncUnix = nowUnix(), lastSyncClips = newClips)
            persistLocked()
        }
    }

    private fun sorted(list: List<ClipRecord>) = list.sortedWith(
        compareByDescending<ClipRecord> { it.receivedAtUnix }.thenByDescending { it.watchSeq },
    )

    companion object {
        /** A clip cannot have been recorded after it was received (beyond clock-skew slack). */
        const val FUTURE_TOLERANCE_SECONDS = 300L
        /** Earlier than this means "RTC was never set" (the watch counts from 1970 / 2000). */
        const val MIN_PLAUSIBLE_UNIX = 1_577_836_800L // 2020-01-01

        /** The watch's start time if believable, otherwise the receive time. */
        fun plausibleRecordedAt(startUnix: Long, receivedUnix: Long): Long =
            if (startUnix >= MIN_PLAUSIBLE_UNIX && startUnix <= receivedUnix + FUTURE_TOLERANCE_SECONDS) startUnix else receivedUnix
    }

    private fun persistLocked() {
        val tmp = File(dir, "index.json.tmp")
        tmp.writeText(ClipIndex(_clips.value, _watch.value).toJson())
        if (!tmp.renameTo(indexFile)) {
            indexFile.delete()
            tmp.renameTo(indexFile)
        }
    }
}
