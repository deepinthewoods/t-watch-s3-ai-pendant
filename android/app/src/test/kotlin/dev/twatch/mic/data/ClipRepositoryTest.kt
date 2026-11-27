package dev.twatch.mic.data

import dev.twatch.mic.audio.AudioConditioner
import dev.twatch.mic.ble.ClipAssembler
import dev.twatch.mic.ble.Protocol
import dev.twatch.mic.ble.ReceivedClip
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ClipRepositoryTest {
    @get:Rule val tmp = TemporaryFolder()

    private companion object {
        const val WATCH = "AA:BB:CC:DD:EE:01"
        const val OTHER_WATCH = "AA:BB:CC:DD:EE:02"
    }

    private fun repo(now: Long = 1_800_000_000L) = ClipRepository(tmp.root, nowUnix = { now })

    private fun info() = Protocol.parseInfo(
        ByteArray(16).also {
            it[0] = 1
            it[1] = 55
            it[2] = 0xA4.toByte()
            it[3] = 0x0F // 4004 mV
            it[4] = 1 // charging
        },
    )!!

    @Test fun saveClipWritesWavAndIndex() = runTest {
        val pcm = ByteArray(32000) { it.toByte() } // 1 s
        val r = repo()
        assertEquals("w42", r.saveClip(WATCH, ReceivedClip(42, 16000, 1_700_000_000L, pcm)))
        val rec = r.find("w42")!!
        assertEquals(42L, rec.watchSeq)
        assertEquals(1_700_000_000L, rec.recordedAtUnix)
        assertEquals(1000L, rec.durationMs)
        assertEquals(TranscriptionStatus.QUEUED, rec.status)
        assertEquals(WATCH, rec.watchId)
        assertEquals(pcm.size.toLong(), rec.pcmBytes)
        assertEquals(ClipAssembler.crc32(pcm), rec.pcmCrc32)
        assertTrue(r.hasIdenticalClip(WATCH, 42, pcm.size.toLong(), ClipAssembler.crc32(pcm)))
        assertFalse(r.hasIdenticalClip(WATCH, 43, pcm.size.toLong(), ClipAssembler.crc32(pcm)))
        val bytes = r.rawFile(rec).readBytes()
        val wav = Wav.parse(bytes)!!
        assertEquals(16000, wav.sampleRate)
        assertArrayEquals(pcm, bytes.copyOfRange(wav.dataOffset, wav.dataOffset + wav.dataLength))
    }

    @Test fun saveClipAlsoWritesProcessedWavAndKeepsRawUntouched() = runTest {
        // 1 s of 300 Hz at amplitude 800 on a -1450 DC offset
        val pcm = ByteArray(32000)
        for (i in 0 until 16000) {
            val v = (-1450 + 800 * Math.sin(2 * Math.PI * 300 * i / 16000)).toInt()
            pcm[2 * i] = v.toByte()
            pcm[2 * i + 1] = (v shr 8).toByte()
        }
        val r = repo()
        r.saveClip(WATCH, ReceivedClip(5, 16000, 1_700_000_000L, pcm))
        val rec = r.find("w5")!!
        assertEquals(AudioConditioner.VERSION, rec.processingVersion)
        val rawBytes = r.rawFile(rec).readBytes()
        assertArrayEquals(pcm, rawBytes.copyOfRange(44, rawBytes.size)) // raw is exactly what was received
        val procBytes = r.processedFile(rec).readBytes()
        val info = Wav.parse(procBytes)!!
        assertEquals(16000, info.sampleRate)
        assertEquals(1, info.channels)
        assertEquals(16, info.bitsPerSample)
        assertEquals(pcm.size, info.dataLength)
        assertTrue(procBytes.copyOfRange(44, procBytes.size).any { it.toInt() != 0 })
        assertEquals(r.processedFile(rec), r.playbackFile(rec))
        // re-running is a no-op that keeps the same file
        assertEquals(r.processedFile(rec), r.ensureProcessed("w5"))
    }

    @Test fun missingOrOutdatedProcessedFileIsRegenerated() = runTest {
        val r = repo()
        r.saveClip(WATCH, ReceivedClip(1, 16000, 1_700_000_000L, ByteArray(6400) { (it % 7).toByte() }))
        val rec = r.find("w1")!!
        r.processedFile(rec).delete()
        assertEquals(r.rawFile(rec), r.playbackFile(rec)) // falls back to raw until regenerated
        val out = r.ensureProcessed("w1")!!
        assertTrue(out.exists())
        assertEquals(out, r.playbackFile(r.find("w1")!!))
        // simulate an old index entry (version 0)
        r.update("w1") { it.copy(processingVersion = 0) }
        r.reprocessStale()
        assertEquals(AudioConditioner.VERSION, r.find("w1")!!.processingVersion)
    }

    @Test fun unknownStartTimeFallsBackToReceiveTime() = runTest {
        val r = repo(now = 1_800_000_500L)
        r.saveClip(WATCH, ReceivedClip(1, 16000, 0, ByteArray(100)))
        assertEquals(1_800_000_500L, r.find("w1")!!.recordedAtUnix)
    }

    @Test fun indexSurvivesReloadAndSortsNewestFirst() = runTest {
        val r = repo()
        r.saveClip(WATCH, ReceivedClip(1, 16000, 1_700_000_100L, ByteArray(64)))
        r.saveClip(WATCH, ReceivedClip(2, 16000, 1_700_000_300L, ByteArray(64)))
        r.saveClip(WATCH, ReceivedClip(3, 16000, 1_700_000_200L, ByteArray(64)))
        r.update("w2") { it.copy(status = TranscriptionStatus.DONE, transcript = "hello \"world\"\nline two") }
        r.recordInfo(info())
        r.recordSyncCompleted()

        val reloaded = repo()
        assertEquals(listOf("w3", "w2", "w1"), reloaded.clips.value.map { it.id }) // received-time, then seq, descending
        val two = reloaded.find("w2")!!
        assertEquals(TranscriptionStatus.DONE, two.status)
        assertEquals("hello \"world\"\nline two", two.transcript)
        val w = reloaded.watchStatus.value!!
        assertEquals(55, w.info!!.batteryPercent)
        assertEquals(4004, w.info.batteryMv)
        assertTrue(w.info.charging)
        assertEquals(1_800_000_000L, w.infoReceivedAtUnix)
        assertEquals(1_800_000_000L, w.lastSyncUnix)
    }

    @Test fun interruptedTranscriptionBecomesQueuedAfterReload() = runTest {
        val r = repo()
        r.saveClip(WATCH, ReceivedClip(1, 16000, 1_700_000_000L, ByteArray(64)))
        r.update("w1") { it.copy(status = TranscriptionStatus.TRANSCRIBING) }
        assertEquals(TranscriptionStatus.QUEUED, repo().find("w1")!!.status)
    }

    @Test fun importedClipHasNoSeq() = runTest {
        val r = repo()
        val rec = r.addImported(ByteArray(640), 16000)
        assertTrue(rec.isImported)
        assertFalse(r.hasIdenticalClip(WATCH, -1, 640, ClipAssembler.crc32(ByteArray(640))))
        assertNotNull(r.find(rec.id))
        assertTrue(r.rawFile(rec).exists())
    }

    @Test fun corruptIndexStartsEmpty() {
        tmp.root.resolve("index.json").writeText("{ not json")
        val r = repo()
        assertTrue(r.clips.value.isEmpty())
        assertNull(r.watchStatus.value)
    }

    @Test fun updateOfUnknownIdIsNoop() {
        val r = repo()
        r.update("nope") { it.copy(transcript = "x") }
        assertTrue(r.clips.value.isEmpty())
    }

    private fun clipOf(seq: Long, salt: Int, n: Int = 640) = ReceivedClip(seq, 16000, 1_700_000_000L + salt, ByteArray(n) { (it + salt).toByte() })

    private fun crc(c: ReceivedClip) = ClipAssembler.crc32(c.pcm)

    @Test fun identicalResendIsRecognisedAndCreatesNoNewFile() = runTest {
        val r = repo()
        val c = clipOf(5, 1)
        r.saveClip(WATCH, c)
        val filesBefore = tmp.root.resolve("clips").list()!!.sorted()
        assertTrue(r.hasIdenticalClip(WATCH, 5, c.pcm.size.toLong(), crc(c)))
        assertEquals(filesBefore, tmp.root.resolve("clips").list()!!.sorted())
        assertEquals(1, r.clips.value.size)
    }

    @Test fun sameSeqDifferentCrcIsANewClipAndTheOldFileIsUntouched() = runTest {
        val r = repo()
        val first = clipOf(5, 1)
        val second = clipOf(5, 9) // same seq and length, different audio
        assertEquals("w5", r.saveClip(WATCH, first))
        val firstFile = r.rawFile(r.find("w5")!!)
        val firstBytes = firstFile.readBytes()

        assertFalse(r.hasIdenticalClip(WATCH, 5, second.pcm.size.toLong(), crc(second)))
        val id2 = r.saveClip(WATCH, second)!!
        assertEquals("w5_2", id2)
        assertEquals(2, r.clips.value.size)
        assertEquals(5L, r.find(id2)!!.watchSeq) // seq kept as metadata
        assertTrue(r.rawFile(r.find(id2)!!) != firstFile)
        assertArrayEquals(firstBytes, firstFile.readBytes()) // never overwritten
        // both recordings are now recognised as already-stored re-sends
        assertTrue(r.hasIdenticalClip(WATCH, 5, first.pcm.size.toLong(), crc(first)))
        assertTrue(r.hasIdenticalClip(WATCH, 5, second.pcm.size.toLong(), crc(second)))
        // and a third distinct one gets yet another id
        assertEquals("w5_3", r.saveClip(WATCH, clipOf(5, 20)))
    }

    @Test fun sameSeqDifferentLengthIsNotIdentical() = runTest {
        val r = repo()
        val c = clipOf(5, 1, 640)
        r.saveClip(WATCH, c)
        assertFalse(r.hasIdenticalClip(WATCH, 5, 800, crc(c)))
    }

    @Test fun differentWatchWithSameSeqAndSameContentIsNotADuplicate() = runTest {
        val r = repo()
        val c = clipOf(1, 3)
        r.saveClip(WATCH, c)
        assertFalse(r.hasIdenticalClip(OTHER_WATCH, 1, c.pcm.size.toLong(), crc(c)))
        val id = r.saveClip(OTHER_WATCH, c)!!
        assertEquals("w1_2", id)
        assertEquals(OTHER_WATCH, r.find(id)!!.watchId)
        assertEquals(WATCH, r.find("w1")!!.watchId)
        assertTrue(r.hasIdenticalClip(OTHER_WATCH, 1, c.pcm.size.toLong(), crc(c)))
    }

    @Test fun watchIdAndFingerprintSurviveReload() = runTest {
        val r = repo()
        val c = clipOf(2, 4)
        r.saveClip(WATCH, c)
        val reloaded = repo()
        assertEquals(WATCH, reloaded.find("w2")!!.watchId)
        assertTrue(reloaded.hasIdenticalClip(WATCH, 2, c.pcm.size.toLong(), crc(c)))
    }

    @Test fun legacyRecordWithoutWatchIdBelongsToTheCurrentWatch() = runTest {
        val c = clipOf(8, 6)
        // an index written by the previous app version: no watchId / pcmBytes / pcmCrc32 fields
        val r0 = repo()
        r0.saveClip(WATCH, c)
        val json = org.json.JSONObject(tmp.root.resolve("index.json").readText())
        val clip = json.getJSONArray("clips").getJSONObject(0)
        listOf("watchId", "pcmBytes", "pcmCrc32").forEach { clip.remove(it) }
        tmp.root.resolve("index.json").writeText(json.toString())

        val r = repo()
        val legacy = r.find("w8")!!
        assertEquals("", legacy.watchId)
        assertEquals(-1L, legacy.pcmBytes)
        // identical content: recognised (fingerprint computed from the raw file) and adopted by the current watch
        assertTrue(r.hasIdenticalClip(OTHER_WATCH, 8, c.pcm.size.toLong(), crc(c)))
        assertEquals(OTHER_WATCH, r.find("w8")!!.watchId)
        assertEquals(crc(c), r.find("w8")!!.pcmCrc32)
        // different content with the same seq: a new clip
        val other = clipOf(8, 50)
        assertFalse(r.hasIdenticalClip(OTHER_WATCH, 8, other.pcm.size.toLong(), crc(other)))
    }

    @Test fun indexJsonStoresSeqUnderTheSeqKey() = runTest {
        val r = repo()
        r.saveClip(WATCH, clipOf(42, 1))
        r.addImported(ByteArray(64), 16000)
        val json = org.json.JSONObject(tmp.root.resolve("index.json").readText())
        val clips = json.getJSONArray("clips")
        val bySeq = (0 until clips.length()).map { clips.getJSONObject(it) }
        val watchClip = bySeq.first { it.getString("id") == "w42" }
        assertEquals(42L, watchClip.getLong("seq"))
        assertFalse(watchClip.has("watchSeq"))
        // imported clips have no watch seq at all
        assertTrue(bySeq.first { it.getString("id").startsWith("i") }.isNull("seq"))
        assertEquals(42L, repo().find("w42")!!.watchSeq)
    }

    @Test fun indexWrittenByEarlierBuildsWithWatchSeqStillLoads() = runTest {
        val r0 = repo()
        r0.saveClip(WATCH, clipOf(9, 2))
        val json = org.json.JSONObject(tmp.root.resolve("index.json").readText())
        val clip = json.getJSONArray("clips").getJSONObject(0)
        clip.put("watchSeq", clip.remove("seq"))
        tmp.root.resolve("index.json").writeText(json.toString())
        assertEquals(9L, repo().find("w9")!!.watchSeq)
    }

    @Test fun lastSyncClipCountIsStoredAndSurvivesInfoUpdates() = runTest {
        val r = repo()
        r.recordSyncCompleted(4)
        r.recordInfo(info()) // must not wipe the sync summary
        val w = repo().watchStatus.value!!
        assertEquals(4, w.lastSyncClips)
        assertEquals(1_800_000_000L, w.lastSyncUnix)
        assertEquals(55, w.info!!.batteryPercent)
    }

    @Test fun clipWithAFutureWatchTimeDoesNotJumpTheQueue() = runTest {
        // the watch RTC was 7.5 h ahead: an old clip with a bogus future time must not outrank a newer correct one
        var now = 1_800_000_000L
        val r = ClipRepository(tmp.root, nowUnix = { now })
        r.saveClip(WATCH, ReceivedClip(16, 16000, now + 27_000, ByteArray(64)))
        now += 600
        r.saveClip(WATCH, ReceivedClip(30, 16000, now - 10, ByteArray(64)))
        assertEquals(listOf("w30", "w16"), r.clips.value.map { it.id })
        // the bogus time is replaced by the receive time; the believable one is kept
        assertEquals(1_800_000_000L, r.find("w16")!!.recordedAtUnix)
        assertEquals(now - 10, r.find("w30")!!.recordedAtUnix)
    }

    @Test fun implausiblyOldWatchTimeMeansUnknown() {
        assertEquals(500L, ClipRepository.plausibleRecordedAt(0, 500))
        assertEquals(1_800_000_000L, ClipRepository.plausibleRecordedAt(1000, 1_800_000_000L)) // RTC never set
        assertEquals(1_799_999_000L, ClipRepository.plausibleRecordedAt(1_799_999_000L, 1_800_000_000L))
    }

    @Test fun legacyFutureTimesAreCorrectedWhenTheIndexIsLoaded() = runTest {
        val r0 = repo()
        r0.saveClip(WATCH, clipOf(1, 1))
        val json = org.json.JSONObject(tmp.root.resolve("index.json").readText())
        json.getJSONArray("clips").getJSONObject(0).put("recordedAtUnix", 1_800_000_000L + 27_000)
        tmp.root.resolve("index.json").writeText(json.toString())
        assertEquals(1_800_000_000L, repo().find("w1")!!.recordedAtUnix)
    }

    @Test fun aWriteThroughOneHandleIsVisibleToACollectorOnAnotherAfterReload() = runTest {
        val writer = repo() // e.g. what a background service would hold if it ever had its own instance
        val reader = repo() // e.g. the UI
        val seen = mutableListOf<List<String>>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { reader.clips.collect { seen += it.map { c -> c.id } } }
        assertEquals(listOf(emptyList<String>()), seen)
        writer.saveClip(WATCH, clipOf(30, 1))
        writer.saveClip(WATCH, clipOf(31, 2))
        reader.reloadFromDisk() // what MainActivity.onStart does
        assertEquals(listOf("w31", "w30"), seen.last())
        // and an update made through a sink handle on the same instance reaches collectors immediately
        reader.sinkFor(WATCH).saveClip(clipOf(32, 3))
        assertEquals(listOf("w32", "w31", "w30"), seen.last())
        job.cancel()
    }

    @Test fun reloadDoesNotDemoteAClipThatIsBeingTranscribed() = runTest {
        val r = repo()
        r.saveClip(WATCH, clipOf(1, 1))
        r.update("w1") { it.copy(status = TranscriptionStatus.TRANSCRIBING) }
        r.reloadFromDisk()
        assertEquals(TranscriptionStatus.TRANSCRIBING, r.find("w1")!!.status)
    }

    @Test fun clipTimingsSurviveReload() = runTest {
        val r = repo()
        r.saveClip(WATCH, clipOf(3, 1))
        val t = ClipTimings(live = true, connectMs = 1000, beginMs = 1200, firstDataMs = 1250, endMs = 9000, firstPartialMs = 1900, transcriptMs = 10_800)
        r.update("w3") { it.copy(timings = t) }
        val loaded = repo().find("w3")!!.timings
        assertEquals(t, loaded)
        assertEquals(1800L, loaded.transcriptAfterEndMs)
        assertEquals(null, ClipTimings().transcriptAfterEndMs)
    }

    @Test fun clipsWithoutTimingsInTheIndexStillLoad() = runTest {
        val r0 = repo()
        r0.saveClip(WATCH, clipOf(3, 1))
        val json = org.json.JSONObject(tmp.root.resolve("index.json").readText())
        json.getJSONArray("clips").getJSONObject(0).remove("timings")
        tmp.root.resolve("index.json").writeText(json.toString())
        assertEquals(ClipTimings(), repo().find("w3")!!.timings)
    }

    @Test fun deleteRemovesTheRecordBothFilesAndPersists() = runTest {
        val r = repo()
        r.saveClip(WATCH, clipOf(1, 1))
        r.saveClip(WATCH, clipOf(2, 2))
        val victim = r.find("w1")!!
        assertTrue(r.rawFile(victim).exists())
        assertTrue(r.processedFile(victim).exists())

        assertTrue(r.delete("w1"))
        assertNull(r.find("w1"))
        assertFalse(r.rawFile(victim).exists())
        assertFalse(r.processedFile(victim).exists())
        assertEquals(listOf("w2"), r.clips.value.map { it.id })
        assertEquals(listOf("w2"), repo().clips.value.map { it.id }) // gone from the index too
        assertTrue(r.rawFile(r.find("w2")!!).exists()) // the other clip is untouched
    }

    @Test fun deletingAnUnknownClipIsANoop() = runTest {
        val r = repo()
        r.saveClip(WATCH, clipOf(1, 1))
        assertFalse(r.delete("nope"))
        assertEquals(1, r.clips.value.size)
    }

    @Test fun deletedClipCanBeStoredAgainWithoutCollision() = runTest {
        val r = repo()
        val c = clipOf(1, 1)
        r.saveClip(WATCH, c)
        r.delete("w1")
        assertEquals("w1", r.saveClip(WATCH, c)) // the id and file name are free again
    }
}
