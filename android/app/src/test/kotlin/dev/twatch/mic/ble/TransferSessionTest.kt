package dev.twatch.mic.ble

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/** Scriptable stand-in for the BLE link. [onWrite] lets a test react to commands the app sends (like the watch). */
private class FakeTransport : GattTransport {
    val channel = Channel<TransportEvent>(Channel.UNLIMITED)
    override val events: ReceiveChannel<TransportEvent> get() = channel

    val ops = mutableListOf<String>()
    val writes = mutableListOf<ByteArray>()
    var connectOk = true
    var notificationsOk = true
    var infoBytes: ByteArray? = null
    var failWriteOpcode: Int? = null
    var disconnects = 0
    override var lastFailureStatus: Int = 0
    var onWrite: (ByteArray) -> Unit = {}

    fun emit(e: TransportEvent) {
        channel.trySend(e)
    }

    fun opcodes(): List<Int> = writes.map { it[0].toInt() and 0xFF }

    override suspend fun connect(): Boolean {
        ops += "connect"
        return connectOk
    }

    override suspend fun requestMtu(mtu: Int): Int? {
        ops += "mtu:$mtu"
        return mtu
    }

    override suspend fun requestPhy2M(): Boolean {
        ops += "phy2m"
        return true
    }

    override fun requestHighPriority() {
        ops += "priority"
    }

    override suspend fun enableNotifications(characteristic: UUID): Boolean {
        ops += "notify:$characteristic"
        return notificationsOk
    }

    override suspend fun writeControl(value: ByteArray): Boolean {
        val op = value[0].toInt() and 0xFF
        ops += "write:$op"
        if (failWriteOpcode == op) return false
        writes += value
        onWrite(value)
        return true
    }

    override suspend fun readInfo(): ByteArray? {
        ops += "readInfo"
        return infoBytes
    }

    override suspend fun disconnect() {
        disconnects++
    }
}

private class FakeSink(val stored: MutableMap<Long, ReceivedClip> = HashMap(), var saveOk: Boolean = true) : ClipSink {
    var saveCalls = 0
    val savedIds = mutableListOf<String>()

    override suspend fun hasIdenticalClip(seq: Long, byteLength: Long, crc32: Long): Boolean {
        val c = stored[seq] ?: return false
        return c.pcm.size.toLong() == byteLength && ClipAssembler.crc32(c.pcm) == crc32
    }

    override suspend fun saveClip(clip: ReceivedClip): String? {
        saveCalls++
        if (!saveOk) return null
        stored[clip.seq] = clip // (the real repository keeps both recordings; the fake only needs the latest)
        return "id$saveCalls".also { savedIds += it }
    }
}

private class RecordingObserver : SessionObserver {
    val phases = mutableListOf<SessionPhase>()
    var info: WatchInfo? = null
    val saved = mutableListOf<Long>()
    val savedLocalIds = mutableListOf<String>()
    val errors = mutableListOf<Int>()
    var incompatible = 0
    val begun = mutableListOf<Pair<Long, Boolean>>() // seq, growing
    val firstData = mutableListOf<Long>()
    val ended = mutableListOf<Long>()
    val aborted = mutableListOf<Long>()
    val liveData = HashMap<Long, java.io.ByteArrayOutputStream>()

    override fun onClipBegin(seq: Long, sampleRate: Long, growing: Boolean, startUnixSeconds: Long) {
        begun += seq to growing
    }

    override fun onClipFirstData(seq: Long) {
        firstData += seq
    }

    override fun onClipData(seq: Long, pcm: ByteArray) {
        liveData.getOrPut(seq) { java.io.ByteArrayOutputStream() }.write(pcm)
    }

    override fun onClipEnd(seq: Long) {
        ended += seq
    }

    override fun onClipAborted(seq: Long) {
        aborted += seq
    }

    override fun onPhase(phase: SessionPhase) {
        phases += phase
    }

    override fun onInfo(info: WatchInfo) {
        this.info = info
    }

    override fun onIncompatibleWatch(protocolVersion: Int) {
        incompatible = protocolVersion
    }

    override fun onClipSaved(seq: Long, localId: String) {
        saved += seq
        savedLocalIds += localId
    }

    override fun onWatchError(code: Int) {
        errors += code
    }
}

class TransferSessionTest {
    // ---- notification builders -------------------------------------------------------------------------

    private fun pcm(n: Int, salt: Int = 0) = ByteArray(n) { (it * 13 + salt).toByte() }

    private fun clipBegin(seq: Long, len: Int, start: Long = 1_700_000_000L, rate: Long = 16000): TransportEvent {
        val b = ByteArray(17)
        b[0] = Protocol.EVT_CLIP_BEGIN.toByte()
        Protocol.putU32(b, 1, seq)
        Protocol.putU32(b, 5, rate)
        Protocol.putU32(b, 9, len.toLong())
        Protocol.putU32(b, 13, start)
        return TransportEvent.Control(b)
    }

    private fun clipEnd(seq: Long, crc: Long): TransportEvent {
        val b = ByteArray(9)
        b[0] = Protocol.EVT_CLIP_END.toByte()
        Protocol.putU32(b, 1, seq)
        Protocol.putU32(b, 5, crc)
        return TransportEvent.Control(b)
    }

    private fun allSent(n: Long): TransportEvent {
        val b = ByteArray(5)
        b[0] = Protocol.EVT_ALL_SENT.toByte()
        Protocol.putU32(b, 1, n)
        return TransportEvent.Control(b)
    }

    private fun data(offset: Int, d: ByteArray, from: Int, to: Int): TransportEvent {
        val b = ByteArray(4 + to - from)
        Protocol.putU32(b, 0, offset.toLong())
        System.arraycopy(d, from, b, 4, to - from)
        return TransportEvent.Data(b)
    }

    private fun dataEvents(d: ByteArray, chunk: Int = 100): List<TransportEvent> =
        (d.indices step chunk).map { data(it, d, it, minOf(it + chunk, d.size)) }

    /** The events a watch would send for one clip. */
    private fun clipEvents(seq: Long, d: ByteArray, crc: Long = ClipAssembler.crc32(d), chunk: Int = 100) =
        listOf(clipBegin(seq, d.size)) + dataEvents(d, chunk) + clipEnd(seq, crc)

    private fun infoBytes(pct: Int = 80, flags: Int = 0, version: Int = 1) = ByteArray(16).also {
        it[0] = version.toByte()
        it[1] = pct.toByte()
        it[2] = (4100 and 0xFF).toByte()
        it[3] = (4100 shr 8).toByte()
        it[4] = flags.toByte()
    }

    private fun session(
        t: FakeTransport,
        sink: ClipSink,
        obs: SessionObserver = RecordingObserver(),
        idleMs: Long = 30_000,
        maxResends: Int = 3,
    ) = TransferSession(
        t,
        sink,
        obs,
        nowUnixSeconds = { 1_700_000_123L },
        idleTimeoutMs = idleMs,
        maxResendsPerClip = maxResends,
    )

    /** Watch behaviour: once START arrives, emit [script]. */
    private fun FakeTransport.onStart(script: () -> List<TransportEvent>) {
        val previous = onWrite
        onWrite = { w ->
            previous(w)
            if (w[0].toInt() == Protocol.OP_START) script().forEach { emit(it) }
        }
    }

    // ---- tests -----------------------------------------------------------------------------------------

    @Test fun happyPathTwoClips() = runTest {
        val a = pcm(1000, 1)
        val b = pcm(550, 2)
        val t = FakeTransport().apply {
            infoBytes = infoBytes(pct = 64, flags = 4)
            onStart { clipEvents(5, a) + clipEvents(6, b) + allSent(2) }
        }
        val sink = FakeSink()
        val obs = RecordingObserver()
        val result = session(t, sink, obs).run()

        assertEquals(SessionOutcome.COMPLETED, result.outcome)
        assertEquals(2, result.clipsSaved)
        assertEquals(2, result.clipsAcked)
        // order of operations from the spec: audio first, housekeeping last
        assertEquals(
            listOf(
                "connect", "priority", "mtu:517",
                "notify:${Protocol.CONTROL_UUID}", "notify:${Protocol.DATA_UUID}",
                "write:2", // START: nothing slow (PHY switch etc.) sits between the link coming up and START
                "phy2m",
            ),
            t.ops.take(7),
        )
        assertEquals(listOf("write:1", "readInfo", "write:5"), t.ops.takeLast(3))
        assertEquals(listOf(2, 3, 3, 1, 5), t.opcodes())
        // ACKs carry the seq; SET_TIME carries our clock and comes after the clips
        assertEquals(5L, Protocol.getU32(t.writes[1], 1))
        assertEquals(6L, Protocol.getU32(t.writes[2], 1))
        assertEquals(1_700_000_123L, Protocol.getU32(t.writes[3], 1))
        assertArrayEquals(a, sink.stored[5]!!.pcm)
        assertArrayEquals(b, sink.stored[6]!!.pcm)
        assertEquals(1_700_000_000L, sink.stored[5]!!.startUnixSeconds)
        assertEquals(16000L, sink.stored[5]!!.sampleRate)
        assertEquals(listOf<Long>(5, 6), obs.saved)
        assertEquals(listOf("id1", "id2"), obs.savedLocalIds)
        assertEquals(64, obs.info!!.batteryPercent)
        assertTrue(obs.info!!.bufferFull)
        assertEquals(1, t.disconnects)
        assertEquals(
            listOf(SessionPhase.CONNECTING, SessionPhase.CONFIGURING, SessionPhase.TRANSFERRING, SessionPhase.FINISHING),
            obs.phases,
        )
    }

    @Test fun nothingPendingStillRunsHousekeepingAndSendsDone() = runTest {
        val t = FakeTransport().apply { onStart { listOf(allSent(0)) } }
        val result = session(t, FakeSink()).run()
        assertEquals(SessionOutcome.COMPLETED, result.outcome)
        assertEquals(listOf(2, 1, 5), t.opcodes())
        assertEquals(listOf("phy2m", "write:1", "readInfo", "write:5"), t.ops.takeLast(4))
    }

    @Test fun crcMismatchTriggersResendThenAck() = runTest {
        val d = pcm(400)
        val t = FakeTransport()
        val sink = FakeSink()
        var sends = 0
        t.onWrite = { w ->
            when (w[0].toInt()) {
                Protocol.OP_START -> {
                    sends++
                    clipEvents(9, d, crc = ClipAssembler.crc32(d) xor 0xFF).forEach { t.emit(it) }
                    t.emit(allSent(1))
                }
                Protocol.OP_RESEND -> {
                    sends++
                    clipEvents(9, d).forEach { t.emit(it) }
                }
            }
        }
        val result = session(t, sink).run()

        assertEquals(SessionOutcome.COMPLETED, result.outcome)
        assertEquals(2, sends)
        // START, RESEND 9, ACK 9, SET_TIME, DONE  (finalization waits for the resent clip even though ALL_SENT came first)
        assertEquals(listOf(2, 4, 3, 1, 5), t.opcodes())
        assertEquals(9L, Protocol.getU32(t.writes[1], 1))
        assertArrayEquals(d, sink.stored[9]!!.pcm)
        assertEquals(1, sink.saveCalls)
    }

    @Test fun shortClipTriggersResend() = runTest {
        val d = pcm(400)
        val t = FakeTransport()
        t.onWrite = { w ->
            when (w[0].toInt()) {
                Protocol.OP_START -> {
                    // last 100 bytes lost
                    (listOf(clipBegin(3, d.size)) + dataEvents(d.copyOf(300)) + clipEnd(3, ClipAssembler.crc32(d)) + allSent(1))
                        .forEach { t.emit(it) }
                }
                Protocol.OP_RESEND -> clipEvents(3, d).forEach { t.emit(it) }
            }
        }
        val sink = FakeSink()
        val result = session(t, sink).run()
        assertEquals(SessionOutcome.COMPLETED, result.outcome)
        assertEquals(listOf(2, 4, 3, 1, 5), t.opcodes())
        assertArrayEquals(d, sink.stored[3]!!.pcm)
    }

    @Test fun longClipTriggersResend() = runTest {
        val d = pcm(400)
        val t = FakeTransport()
        t.onWrite = { w ->
            when (w[0].toInt()) {
                Protocol.OP_START -> {
                    // watch announces 400 bytes but sends 500
                    val longer = pcm(500)
                    (listOf(clipBegin(3, d.size)) + dataEvents(longer) + clipEnd(3, ClipAssembler.crc32(d)) + allSent(1))
                        .forEach { t.emit(it) }
                }
                Protocol.OP_RESEND -> clipEvents(3, d).forEach { t.emit(it) }
            }
        }
        val result = session(t, FakeSink()).run()
        assertEquals(SessionOutcome.COMPLETED, result.outcome)
        assertEquals(listOf(2, 4, 3, 1, 5), t.opcodes())
    }

    @Test fun givesUpAfterMaxResendsButStillFinishes() = runTest {
        val d = pcm(200)
        val t = FakeTransport()
        t.onWrite = { w ->
            val bad = clipEvents(4, d, crc = 1234)
            when (w[0].toInt()) {
                Protocol.OP_START -> {
                    bad.forEach { t.emit(it) }
                    t.emit(allSent(1))
                }
                Protocol.OP_RESEND -> bad.forEach { t.emit(it) }
            }
        }
        val sink = FakeSink()
        val result = session(t, sink, maxResends = 2).run()
        assertEquals(SessionOutcome.COMPLETED, result.outcome)
        assertEquals(1, result.clipsGivenUp)
        assertEquals(0, result.clipsAcked)
        assertEquals(0, sink.saveCalls)
        // START, RESEND, RESEND, SET_TIME, DONE: no ACK for the bad clip
        assertEquals(listOf(2, 4, 4, 1, 5), t.opcodes())
    }

    @Test fun duplicateWithMatchingLengthAndCrcIsReAckedNotStoredAgain() = runTest {
        val d = pcm(300)
        val stored = ReceivedClip(7, 16000, 1_700_000_000L, d)
        val sink = FakeSink(stored = mutableMapOf(7L to stored))
        val t = FakeTransport().apply { onStart { clipEvents(7, d) + allSent(1) } }
        val result = session(t, sink).run()
        assertEquals(SessionOutcome.COMPLETED, result.outcome)
        assertEquals(0, sink.saveCalls)
        assertEquals(1, sink.stored.size)
        assertEquals(1, result.clipsAcked)
        assertEquals(listOf(2, 3, 1, 5), t.opcodes())
        assertEquals(7L, Protocol.getU32(t.writes[1], 1))
    }

    @Test fun sameSeqButDifferentContentIsStoredAsNewClipAndAcked() = runTest {
        val old = pcm(300, 1)
        val fresh = pcm(300, 77) // same seq and length, different recording
        val sink = FakeSink(stored = mutableMapOf(7L to ReceivedClip(7, 16000, 1_700_000_000L, old)))
        val obs = RecordingObserver()
        val t = FakeTransport().apply { onStart { clipEvents(7, fresh) + allSent(1) } }
        val result = session(t, sink, obs).run()
        assertEquals(SessionOutcome.COMPLETED, result.outcome)
        assertEquals(1, sink.saveCalls)
        assertArrayEquals(fresh, sink.stored[7]!!.pcm)
        assertEquals(listOf(7L), obs.saved)
        assertEquals(1, obs.savedLocalIds.size)
        assertEquals(listOf(2, 3, 1, 5), t.opcodes())
    }

    @Test fun sameSeqDifferentLengthIsStoredAsNewClip() = runTest {
        val sink = FakeSink(stored = mutableMapOf(7L to ReceivedClip(7, 16000, 1_700_000_000L, pcm(300))))
        val fresh = pcm(500)
        val t = FakeTransport().apply { onStart { clipEvents(7, fresh) + allSent(1) } }
        assertEquals(SessionOutcome.COMPLETED, session(t, sink).run().outcome)
        assertEquals(1, sink.saveCalls)
        assertEquals(listOf(2, 3, 1, 5), t.opcodes())
    }

    @Test fun reSentIdenticalClipIsReAckedEvenIfItsDataWasGarbled() = runTest {
        // the CRC from the watch equals the stored clip's CRC, so the data itself is irrelevant
        val d = pcm(300)
        val sink = FakeSink(stored = mutableMapOf(7L to ReceivedClip(7, 16000, 1_700_000_000L, d)))
        val t = FakeTransport().apply {
            onStart { listOf(clipBegin(7, d.size), clipEnd(7, ClipAssembler.crc32(d)), allSent(1)) }
        }
        assertEquals(SessionOutcome.COMPLETED, session(t, sink).run().outcome)
        assertEquals(0, sink.saveCalls)
        assertEquals(listOf(2, 3, 1, 5), t.opcodes())
    }

    @Test fun duplicateSeqWithinSessionIsStoredOnce() = runTest {
        val d = pcm(300)
        val sink = FakeSink()
        val t = FakeTransport().apply { onStart { clipEvents(7, d) + clipEvents(7, d) + allSent(2) } }
        val result = session(t, sink).run()
        assertEquals(SessionOutcome.COMPLETED, result.outcome)
        assertEquals(1, sink.saveCalls)
        assertEquals(listOf(2, 3, 3, 1, 5), t.opcodes())
    }

    @Test fun fullSizeNotificationsOf508BytesReassemble() = runTest {
        // MTU 517: 512 max attribute value - 4 offset bytes = 508 PCM bytes per DATA notification
        val d = pcm(508 * 5 + 100)
        val sink = FakeSink()
        val t = FakeTransport().apply { onStart { clipEvents(1, d, chunk = 508) + allSent(1) } }
        assertEquals(SessionOutcome.COMPLETED, session(t, sink).run().outcome)
        assertArrayEquals(d, sink.stored[1]!!.pcm)
    }

    @Test fun duplicateAndOutOfOrderDataChunksStillVerify() = runTest {
        val d = pcm(600)
        val chunks = dataEvents(d, 150)
        val events = listOf(clipBegin(1, d.size)) +
            listOf(chunks[2], chunks[0], chunks[0], chunks[3], chunks[1], chunks[1]) +
            clipEnd(1, ClipAssembler.crc32(d)) + allSent(1)
        val t = FakeTransport().apply { onStart { events } }
        val sink = FakeSink()
        val result = session(t, sink).run()
        assertEquals(SessionOutcome.COMPLETED, result.outcome)
        assertArrayEquals(d, sink.stored[1]!!.pcm)
        assertEquals(listOf(2, 3, 1, 5), t.opcodes())
    }

    @Test fun disconnectMidClipDiscardsPartialAndSendsNothingMore() = runTest {
        val d = pcm(1000)
        val t = FakeTransport().apply {
            onStart {
                listOf(clipBegin(2, d.size)) + dataEvents(d).take(4) + TransportEvent.Disconnected(8)
            }
        }
        val sink = FakeSink()
        val result = session(t, sink).run()
        assertEquals(SessionOutcome.DISCONNECTED, result.outcome)
        assertEquals(0, sink.saveCalls)
        assertFalse(sink.stored.containsKey(2))
        assertEquals(listOf(2), t.opcodes()) // no ACK, no SET_TIME, no DONE
        assertEquals(1, t.disconnects)
    }

    @Test fun disconnectAfterFirstClipKeepsFirstClip() = runTest {
        val a = pcm(300)
        val b = pcm(300, 9)
        val t = FakeTransport().apply {
            onStart { clipEvents(1, a) + clipBegin(2, b.size) + dataEvents(b).take(1) + TransportEvent.Disconnected(19) }
        }
        val sink = FakeSink()
        val result = session(t, sink).run()
        assertEquals(SessionOutcome.DISCONNECTED, result.outcome)
        assertEquals(setOf(1L), sink.stored.keys)
        assertEquals(1, result.clipsAcked)
        assertEquals(listOf(2, 3), t.opcodes())
    }

    @Test fun silenceTimesOut() = runTest {
        val t = FakeTransport() // watch never answers START
        val result = session(t, FakeSink(), idleMs = 5_000).run()
        assertEquals(SessionOutcome.TIMEOUT, result.outcome)
        assertEquals(listOf(2), t.opcodes()) // no DONE on a dead link
        assertEquals(1, t.disconnects)
    }

    @Test fun connectFailure() = runTest {
        val t = FakeTransport().apply { connectOk = false }
        val result = session(t, FakeSink()).run()
        assertEquals(SessionOutcome.CONNECT_FAILED, result.outcome)
        assertTrue(t.writes.isEmpty())
        assertEquals(1, t.disconnects)
    }

    @Test fun notificationSetupFailure() = runTest {
        val t = FakeTransport().apply { notificationsOk = false }
        val result = session(t, FakeSink()).run()
        assertEquals(SessionOutcome.SETUP_FAILED, result.outcome)
        assertTrue(t.writes.isEmpty())
    }

    @Test fun ackWriteFailureEndsSessionWithoutDone() = runTest {
        val d = pcm(200)
        val t = FakeTransport().apply {
            failWriteOpcode = Protocol.OP_ACK
            onStart { clipEvents(1, d) + allSent(1) }
        }
        val sink = FakeSink()
        val result = session(t, sink).run()
        assertEquals(SessionOutcome.WRITE_FAILED, result.outcome)
        assertTrue(Protocol.OP_DONE !in t.opcodes())
        assertEquals(1, sink.saveCalls) // saved; next session will re-ACK it as an identical re-send
    }

    @Test fun storageFailureWithholdsAck() = runTest {
        val d = pcm(200)
        val t = FakeTransport().apply { onStart { clipEvents(1, d) + allSent(1) } }
        val sink = FakeSink(saveOk = false)
        val result = session(t, sink).run()
        assertEquals(SessionOutcome.COMPLETED, result.outcome)
        assertEquals(0, result.clipsAcked)
        assertEquals(listOf(2, 1, 5), t.opcodes()) // never ACK what we could not store
    }

    @Test fun versionMismatchStillSendsDoneAndFlagsWatch() = runTest {
        val d = pcm(200)
        val t = FakeTransport().apply {
            infoBytes = infoBytes(pct = 50, version = 3)
            onStart { clipEvents(1, d) + allSent(1) }
        }
        val sink = FakeSink()
        val obs = RecordingObserver()
        val result = session(t, sink, obs).run()
        assertEquals(SessionOutcome.COMPLETED, result.outcome)
        assertEquals(3, obs.incompatible)
        assertEquals(null, obs.info) // battery fields of an incompatible watch are not reported
        assertEquals(listOf(2, 3, 1, 5), t.opcodes()) // clip stored + ACKed, then SET_TIME, then DONE
        assertTrue(sink.stored.containsKey(1))
    }

    @Test fun shortInfoReadIsNonFatalAndStillSendsDone() = runTest {
        val t = FakeTransport().apply {
            infoBytes = ByteArray(15)
            onStart { listOf(allSent(0)) }
        }
        val obs = RecordingObserver()
        assertEquals(SessionOutcome.COMPLETED, session(t, FakeSink(), obs).run().outcome)
        assertEquals(listOf(2, 1, 5), t.opcodes())
        assertEquals(null, obs.info)
        assertEquals(0, obs.incompatible)
    }

    @Test fun setTimeFailureSkipsDone() = runTest {
        val t = FakeTransport().apply {
            failWriteOpcode = Protocol.OP_SET_TIME
            onStart { listOf(allSent(0)) }
        }
        val result = session(t, FakeSink()).run()
        assertEquals(SessionOutcome.WRITE_FAILED, result.outcome)
        assertTrue(Protocol.OP_DONE !in t.opcodes())
    }

    @Test fun busyKeepAliveDuringPauseResetsIdleTimeout() = runTest {
        val d = pcm(200)
        val t = FakeTransport()
        t.onStart { listOf(clipBegin(1, d.size)) }
        val busy = TransportEvent.Control(byteArrayOf(Protocol.EVT_ERROR.toByte(), 2))
        // Pretend the watch is paused for 4 x 20 s, sending ERROR(busy) in between, then resumes.
        val job = launch {
            repeat(4) {
                delay(20_000)
                t.emit(busy)
            }
            (dataEvents(d) + clipEnd(1, ClipAssembler.crc32(d)) + allSent(1)).forEach { t.emit(it) }
        }
        val result = session(t, FakeSink()).run()
        job.join()
        assertEquals(SessionOutcome.COMPLETED, result.outcome)
    }

    @Test fun missingInfoIsNotFatal() = runTest {
        val t = FakeTransport().apply {
            infoBytes = null
            onStart { listOf(allSent(0)) }
        }
        val obs = RecordingObserver()
        val result = session(t, FakeSink(), obs).run()
        assertEquals(SessionOutcome.COMPLETED, result.outcome)
        assertEquals(listOf(2, 1, 5), t.opcodes())
        assertEquals(null, obs.info)
    }

    @Test fun emptyClipIsAckedWithoutSaving() = runTest {
        val t = FakeTransport().apply { onStart { listOf(clipBegin(1, 0), clipEnd(1, 0), allSent(1)) } }
        val sink = FakeSink()
        val result = session(t, sink).run()
        assertEquals(SessionOutcome.COMPLETED, result.outcome)
        assertEquals(0, sink.saveCalls)
        assertEquals(listOf(2, 3, 1, 5), t.opcodes())
    }

    @Test fun newClipBeginAbandonsAnUnfinishedPartial() = runTest {
        // CLIP_BEGIN for seq 1 never gets its END; seq 2 begins -> partial 1 is dropped, 2 is stored.
        val a = pcm(300)
        val b = pcm(300, 4)
        val t = FakeTransport().apply {
            onStart { listOf(clipBegin(1, a.size)) + dataEvents(a).take(1) + clipEvents(2, b) + allSent(1) }
        }
        val sink = FakeSink()
        val result = session(t, sink).run()
        assertEquals(SessionOutcome.COMPLETED, result.outcome)
        assertEquals(setOf(2L), sink.stored.keys)
        assertNotNull(sink.stored[2])
        assertEquals(listOf(2, 3, 1, 5), t.opcodes())
    }

    @Test fun watchErrorIsReportedAndIgnored() = runTest {
        val t = FakeTransport().apply {
            onStart { listOf(TransportEvent.Control(byteArrayOf(Protocol.EVT_ERROR.toByte(), 2)), allSent(0)) }
        }
        val obs = RecordingObserver()
        val result = session(t, FakeSink(), obs).run()
        assertEquals(SessionOutcome.COMPLETED, result.outcome)
        assertEquals(listOf(2), obs.errors)
    }

    private fun flashError() = TransportEvent.Control(byteArrayOf(Protocol.EVT_ERROR.toByte(), Protocol.ERR_FLASH_READ.toByte()))

    @Test fun flashReadErrorDiscardsPartialClipAndTheResentClipIsStoredOnce() = runTest {
        val d = pcm(600)
        val t = FakeTransport().apply {
            onStart {
                // partial clip, then the watch reports a flash read error, then re-sends the same seq in full
                listOf(clipBegin(3, d.size)) + dataEvents(d).take(3) + flashError() + clipEvents(3, d) + allSent(1)
            }
        }
        val sink = FakeSink()
        val obs = RecordingObserver()
        val result = session(t, sink, obs).run()
        assertEquals(SessionOutcome.COMPLETED, result.outcome)
        assertEquals(listOf(Protocol.ERR_FLASH_READ), obs.errors)
        assertEquals(1, sink.saveCalls) // the partial was not saved
        assertArrayEquals(d, sink.stored[3]!!.pcm)
        assertEquals(1, result.clipsAcked)
        assertEquals(listOf(2, 3, 1, 5), t.opcodes()) // START, one ACK, SET_TIME, DONE
        assertEquals(3L, Protocol.getU32(t.writes[1], 1))
    }

    @Test fun flashReadErrorFollowedByAllSentStoresAndAcksNothing() = runTest {
        val d = pcm(600)
        val t = FakeTransport().apply {
            onStart { listOf(clipBegin(3, d.size)) + dataEvents(d).take(3) + flashError() + allSent(0) }
        }
        val sink = FakeSink()
        val result = session(t, sink).run()
        assertEquals(SessionOutcome.COMPLETED, result.outcome)
        assertEquals(0, sink.saveCalls)
        assertTrue(sink.stored.isEmpty())
        assertEquals(0, result.clipsAcked)
        assertEquals(listOf(2, 1, 5), t.opcodes()) // no ACK for seq 3; housekeeping and DONE still happen
    }

    @Test fun flashReadErrorDoesNotLetALateClipEndCompleteTheDiscardedClip() = runTest {
        // after ERROR(1) the open clip is gone: a stray CLIP_END for it must not be ACKed or stored
        val d = pcm(300)
        val t = FakeTransport().apply {
            onStart { listOf(clipBegin(3, d.size)) + dataEvents(d) + flashError() + clipEnd(3, ClipAssembler.crc32(d)) + allSent(0) }
        }
        val sink = FakeSink()
        val result = session(t, sink).run()
        assertEquals(SessionOutcome.COMPLETED, result.outcome)
        assertEquals(0, sink.saveCalls)
        assertEquals(listOf(2, 1, 5), t.opcodes())
    }

    @Test fun garbageNotificationsAreIgnored() = runTest {
        val t = FakeTransport().apply {
            onStart {
                listOf(
                    TransportEvent.Control(byteArrayOf()),
                    TransportEvent.Control(byteArrayOf(0x7F, 1, 2)),
                    TransportEvent.Data(byteArrayOf(1)), // too short, and no clip open
                    allSent(0),
                )
            }
        }
        assertEquals(SessionOutcome.COMPLETED, session(t, FakeSink()).run().outcome)
    }

    @Test fun connectFailureWithAuthStatusSuggestsStaleBond() = runTest {
        for (status in listOf(5, 15, 137)) {
            val t = FakeTransport().apply {
                connectOk = false
                lastFailureStatus = status
            }
            val result = session(t, FakeSink()).run()
            assertEquals(SessionOutcome.CONNECT_FAILED, result.outcome)
            assertTrue("status $status", result.suspectedStaleBond)
        }
    }

    @Test fun micFailureOrLlTimeoutDuringSetupSuggestsStaleBond() = runTest {
        for (status in listOf(0x3D, 0x22)) {
            val t = FakeTransport().apply {
                notificationsOk = false // setup fails after connecting
                lastFailureStatus = status
            }
            val result = session(t, FakeSink()).run()
            assertEquals(SessionOutcome.SETUP_FAILED, result.outcome)
            assertTrue("status $status", result.suspectedStaleBond)
        }
    }

    @Test fun llTimeoutMidTransferIsJustADroppedLink() = runTest {
        val t = FakeTransport().apply {
            lastFailureStatus = 0x22
            onStart { listOf(TransportEvent.Disconnected(0x22)) }
        }
        val result = session(t, FakeSink()).run()
        assertEquals(SessionOutcome.DISCONNECTED, result.outcome)
        assertFalse(result.suspectedStaleBond)
    }

    @Test fun ordinaryFailuresAreNotStaleBond() = runTest {
        for (status in listOf(0, 8, 19, 133)) {
            val t = FakeTransport().apply {
                connectOk = false
                lastFailureStatus = status
            }
            assertFalse("status $status", session(t, FakeSink()).run().suspectedStaleBond)
        }
    }

    @Test fun completedSessionIsNeverStaleBond() = runTest {
        val t = FakeTransport().apply {
            lastFailureStatus = 5 // e.g. a transient error that was recovered from
            onStart { listOf(allSent(0)) }
        }
        val result = session(t, FakeSink()).run()
        assertEquals(SessionOutcome.COMPLETED, result.outcome)
        assertFalse(result.suspectedStaleBond)
    }

    // ---- protocol v2: growing (live) clips ----------------------------------------------------------------

    private fun growingBegin(seq: Long, start: Long = 1_700_000_000L): TransportEvent {
        val b = ByteArray(17)
        b[0] = Protocol.EVT_CLIP_BEGIN.toByte()
        Protocol.putU32(b, 1, seq)
        Protocol.putU32(b, 5, 16000)
        Protocol.putU32(b, 9, Protocol.UNKNOWN_LENGTH)
        Protocol.putU32(b, 13, start)
        return TransportEvent.Control(b)
    }

    private fun liveClipEvents(seq: Long, d: ByteArray, crc: Long = ClipAssembler.crc32(d), chunk: Int = 508) =
        listOf(growingBegin(seq)) + dataEvents(d, chunk) + clipEnd(seq, crc)

    @Test fun protocolVersion2IsAcceptedAndVersion3IsNot() = runTest {
        val ok = FakeTransport().apply {
            infoBytes = infoBytes(pct = 77, version = 2)
            onStart { listOf(allSent(0)) }
        }
        val obs = RecordingObserver()
        assertEquals(SessionOutcome.COMPLETED, session(ok, FakeSink(), obs).run().outcome)
        assertEquals(77, obs.info!!.batteryPercent)
        assertEquals(0, obs.incompatible)
    }

    @Test fun growingClipHappyPath() = runTest {
        val d = pcm(508 * 6 + 200, 5)
        val t = FakeTransport().apply { onStart { liveClipEvents(9, d) + allSent(1) } }
        val sink = FakeSink()
        val obs = RecordingObserver()
        val result = session(t, sink, obs).run()
        assertEquals(SessionOutcome.COMPLETED, result.outcome)
        assertArrayEquals(d, sink.stored[9]!!.pcm)
        assertEquals(listOf(9L to true), obs.begun)
        assertEquals(listOf(9L), obs.firstData)
        assertEquals(listOf(9L), obs.ended)
        assertTrue(obs.aborted.isEmpty())
        assertEquals(listOf(9L), obs.saved)
        // every byte was handed to the live consumer exactly once, in order, before the clip was stored
        assertArrayEquals(d, obs.liveData[9]!!.toByteArray())
        assertEquals(listOf(2, 3, 1, 5), t.opcodes()) // START, ACK only after the CRC matched, SET_TIME, DONE
    }

    @Test fun growingClipDuplicateAndOverlappingChunksAreDeliveredOnce() = runTest {
        val d = pcm(250)
        val chunks = listOf(data(0, d, 0, 100), data(0, d, 0, 100), data(100, d, 100, 200), data(150, d, 150, 250))
        val t = FakeTransport().apply {
            onStart { listOf(growingBegin(1)) + chunks + clipEnd(1, ClipAssembler.crc32(d)) + allSent(1) }
        }
        val sink = FakeSink()
        val obs = RecordingObserver()
        assertEquals(SessionOutcome.COMPLETED, session(t, sink, obs).run().outcome)
        assertArrayEquals(d, obs.liveData[1]!!.toByteArray())
        assertArrayEquals(d, sink.stored[1]!!.pcm)
    }

    @Test fun growingClipWithAGapIsResentAndTheResentCompleteClipIsStored() = runTest {
        val d = pcm(600)
        val t = FakeTransport()
        t.onWrite = { w ->
            when (w[0].toInt()) {
                Protocol.OP_START -> {
                    // bytes 200..400 never arrive: not contiguous from 0
                    (listOf(growingBegin(4)) + listOf(data(0, d, 0, 200), data(400, d, 400, 600)) + clipEnd(4, ClipAssembler.crc32(d)) + allSent(1))
                        .forEach { t.emit(it) }
                }
                // "RESEND of a clip that is still recording is answered after it ends": here it already ended, so v1 style
                Protocol.OP_RESEND -> clipEvents(4, d).forEach { t.emit(it) }
            }
        }
        val sink = FakeSink()
        val obs = RecordingObserver()
        val result = session(t, sink, obs).run()
        assertEquals(SessionOutcome.COMPLETED, result.outcome)
        assertEquals(listOf(2, 4, 3, 1, 5), t.opcodes()) // no ACK before the RESEND
        assertEquals(listOf(4L), obs.aborted) // the live attempt was discarded
        assertEquals(listOf(4L to true, 4L to false), obs.begun)
        assertArrayEquals(d, sink.stored[4]!!.pcm)
        assertEquals(1, sink.saveCalls)
    }

    @Test fun growingClipWithBadCrcIsResentAndNeverAckedUntilItMatches() = runTest {
        val d = pcm(1016)
        val t = FakeTransport()
        t.onWrite = { w ->
            when (w[0].toInt()) {
                Protocol.OP_START -> (liveClipEvents(2, d, crc = 12345) + allSent(1)).forEach { t.emit(it) }
                Protocol.OP_RESEND -> clipEvents(2, d).forEach { t.emit(it) }
            }
        }
        val sink = FakeSink()
        val obs = RecordingObserver()
        assertEquals(SessionOutcome.COMPLETED, session(t, sink, obs).run().outcome)
        assertEquals(listOf(2, 4, 3, 1, 5), t.opcodes())
        assertEquals(listOf(2L), obs.aborted)
        assertEquals(1, sink.saveCalls)
    }

    @Test fun oddLengthGrowingClipIsRejected() = runTest {
        val d = pcm(301)
        val t = FakeTransport()
        t.onWrite = { w ->
            when (w[0].toInt()) {
                Protocol.OP_START -> (liveClipEvents(3, d) + allSent(1)).forEach { t.emit(it) }
                Protocol.OP_RESEND -> {
                    // gives up: the watch keeps failing
                    (liveClipEvents(3, d)).forEach { t.emit(it) }
                }
            }
        }
        val sink = FakeSink()
        val result = session(t, sink, maxResends = 1).run()
        assertEquals(SessionOutcome.COMPLETED, result.outcome)
        assertEquals(0, sink.saveCalls)
        assertEquals(1, result.clipsGivenUp)
    }

    @Test fun linkLossMidGrowingClipDiscardsThePartial() = runTest {
        val d = pcm(508 * 4)
        val t = FakeTransport().apply {
            onStart { listOf(growingBegin(7)) + dataEvents(d, 508).take(2) + TransportEvent.Disconnected(8) }
        }
        val sink = FakeSink()
        val obs = RecordingObserver()
        val result = session(t, sink, obs).run()
        assertEquals(SessionOutcome.DISCONNECTED, result.outcome)
        assertEquals(0, sink.saveCalls)
        assertEquals(listOf(7L), obs.aborted)
        assertEquals(1016, obs.liveData[7]!!.size()) // the live consumer saw them, and was told to throw them away
        assertEquals(listOf(2), t.opcodes()) // no ACK, no DONE
    }

    @Test fun error1DiscardsTheGrowingClipInProgress() = runTest {
        // e.g. a short tap: the watch discards the recording and tells us with ERROR(1), then has nothing more to send
        val d = pcm(508 * 2)
        val t = FakeTransport().apply {
            onStart { listOf(growingBegin(8)) + dataEvents(d, 508) + flashError() + allSent(0) }
        }
        val sink = FakeSink()
        val obs = RecordingObserver()
        val result = session(t, sink, obs).run()
        assertEquals(SessionOutcome.COMPLETED, result.outcome)
        assertEquals(0, sink.saveCalls)
        assertEquals(listOf(8L), obs.aborted)
        assertTrue(obs.ended.isEmpty())
        assertEquals(listOf(2, 1, 5), t.opcodes()) // no ACK for the discarded clip; housekeeping + DONE still happen
    }

    @Test fun olderCompleteClipsThenTheLiveClip() = runTest {
        val a = pcm(400, 1)
        val b = pcm(600, 2)
        val live = pcm(508 * 3 + 100, 3)
        val t = FakeTransport().apply {
            onStart { clipEvents(1, a) + clipEvents(2, b) + liveClipEvents(3, live) + allSent(3) }
        }
        val sink = FakeSink()
        val obs = RecordingObserver()
        val result = session(t, sink, obs).run()
        assertEquals(SessionOutcome.COMPLETED, result.outcome)
        assertEquals(listOf(1L, 2L, 3L), obs.saved)
        assertEquals(listOf(1L to false, 2L to false, 3L to true), obs.begun)
        assertEquals(setOf(3L), obs.liveData.keys) // only the growing clip feeds live consumers
        assertEquals(listOf(2, 3, 3, 3, 1, 5), t.opcodes())
        assertEquals(3L, result.clipsAcked.toLong())
    }

    @Test fun liveClipThatIsIdenticalToAStoredOneIsOnlyReAcked() = runTest {
        val d = pcm(1016, 6)
        val sink = FakeSink(stored = mutableMapOf(5L to ReceivedClip(5, 16000, 1_700_000_000L, d)))
        val t = FakeTransport().apply { onStart { liveClipEvents(5, d) + allSent(1) } }
        val obs = RecordingObserver()
        assertEquals(SessionOutcome.COMPLETED, session(t, sink, obs).run().outcome)
        assertEquals(0, sink.saveCalls)
        assertEquals(listOf(5L), obs.aborted) // live work for it is thrown away; the stored clip already has a transcript
        assertEquals(listOf(2, 3, 1, 5), t.opcodes())
    }

    @Test fun anotherClipBeginWhileGrowingClipIsOpenSupersedesIt() = runTest {
        val d = pcm(300)
        val t = FakeTransport().apply {
            onStart { listOf(growingBegin(1)) + dataEvents(pcm(200), 100) + clipEvents(2, d) + allSent(1) }
        }
        val obs = RecordingObserver()
        val sink = FakeSink()
        assertEquals(SessionOutcome.COMPLETED, session(t, sink, obs).run().outcome)
        assertEquals(listOf(1L), obs.aborted)
        assertEquals(setOf(2L), sink.stored.keys)
    }

    @Test fun localSaveFailureOfAResentClipDoesNotLeaveTheSessionWaiting() = runTest {
        // first delivery has a bad CRC -> RESEND; the resent clip verifies but cannot be stored locally
        val d = pcm(400)
        val t = FakeTransport()
        t.onWrite = { w ->
            when (w[0].toInt()) {
                Protocol.OP_START -> (clipEvents(6, d, crc = 999) + allSent(1)).forEach { t.emit(it) }
                Protocol.OP_RESEND -> clipEvents(6, d).forEach { t.emit(it) }
            }
        }
        val sink = FakeSink(saveOk = false)
        val result = session(t, sink, idleMs = 5_000).run()
        // finishes (SET_TIME + DONE) instead of timing out; the clip is left un-ACKed on the watch
        assertEquals(SessionOutcome.COMPLETED, result.outcome)
        assertEquals(listOf(2, 4, 1, 5), t.opcodes()) // START, RESEND, SET_TIME, DONE: no ACK
        assertEquals(0, result.clipsAcked)
        assertEquals(1, sink.saveCalls)
    }

    @Test fun secondPressWhilePreviousClipIsStillTransferringLetsThePreviousClipFinishFirst() = runTest {
        // watch: live clip 5 keeps streaming (no ERROR 1), a second press queues clip 6 which starts after 5 ended
        val a = pcm(508 * 4, 1)
        val b = pcm(508 * 2, 2)
        val t = FakeTransport().apply {
            onStart { liveClipEvents(5, a) + liveClipEvents(6, b) + allSent(2) }
        }
        val sink = FakeSink()
        val obs = RecordingObserver()
        val result = session(t, sink, obs).run()
        assertEquals(SessionOutcome.COMPLETED, result.outcome)
        assertEquals(listOf(5L, 6L), obs.saved)
        assertTrue(obs.aborted.isEmpty())
        assertArrayEquals(a, sink.stored[5]!!.pcm)
        assertArrayEquals(b, sink.stored[6]!!.pcm)
        assertEquals(listOf(5L to true, 6L to true), obs.begun)
        assertEquals(listOf(2, 3, 3, 1, 5), t.opcodes())
    }

    @Test fun reconnectBeforeReleaseRestartsTheClipAsAFreshGrowingClip() = runTest {
        // session 1: live clip 5 is cut by a link loss; session 2 (a new connection): the same seq starts over
        val d = pcm(508 * 5, 3)
        val sink = FakeSink()

        val t1 = FakeTransport().apply {
            onStart { listOf(growingBegin(5)) + dataEvents(d, 508).take(2) + TransportEvent.Disconnected(8) }
        }
        val obs1 = RecordingObserver()
        assertEquals(SessionOutcome.DISCONNECTED, session(t1, sink, obs1).run().outcome)
        assertEquals(listOf(5L), obs1.aborted)
        assertEquals(0, sink.saveCalls)

        val t2 = FakeTransport().apply { onStart { liveClipEvents(5, d) + allSent(1) } }
        val obs2 = RecordingObserver()
        val result2 = session(t2, sink, obs2).run()
        assertEquals(SessionOutcome.COMPLETED, result2.outcome)
        assertEquals(listOf(5L to true), obs2.begun)
        assertArrayEquals(d, obs2.liveData[5]!!.toByteArray()) // fed again from offset 0, nothing carried over
        assertArrayEquals(d, sink.stored[5]!!.pcm)
        assertEquals(1, sink.saveCalls)
        assertEquals(listOf(2, 3, 1, 5), t2.opcodes())
    }

    @Test fun restartOfTheSameGrowingClipWithinOneSessionReplacesThePartial() = runTest {
        // no link loss: the watch just sends CLIP_BEGIN for the same seq again from offset 0
        val d = pcm(508 * 3, 4)
        val t = FakeTransport().apply {
            onStart {
                listOf(growingBegin(5)) + dataEvents(d, 508).take(2) + liveClipEvents(5, d) + allSent(1)
            }
        }
        val sink = FakeSink()
        val obs = RecordingObserver()
        assertEquals(SessionOutcome.COMPLETED, session(t, sink, obs).run().outcome)
        assertEquals(listOf(5L), obs.aborted) // the first attempt
        assertEquals(1, sink.saveCalls)
        assertArrayEquals(d, sink.stored[5]!!.pcm)
        assertEquals(listOf(2, 3, 1, 5), t.opcodes())
    }

    @Test fun startIsWrittenBeforeThePhySwitchAndNothingBlocksBetweenLinkUpAndStart() = runTest {
        val t = FakeTransport().apply { onStart { listOf(allSent(0)) } }
        session(t, FakeSink()).run()
        val startAt = t.ops.indexOf("write:2")
        assertTrue(startAt in 0 until t.ops.indexOf("phy2m"))
        // between connect and START only: priority, mtu, two notification subscriptions
        assertEquals(listOf("priority", "mtu:517", "notify:${Protocol.CONTROL_UUID}", "notify:${Protocol.DATA_UUID}"), t.ops.subList(1, startAt))
    }

    @Test fun sessionWritesADiagnosticTrace() = runTest {
        val d = pcm(300)
        val t = FakeTransport().apply { onStart { liveClipEvents(7, d) + allSent(1) } }
        val lines = mutableListOf<String>()
        val s = TransferSession(t, FakeSink(), object : SessionObserver {}, nowUnixSeconds = { 1L }, log = { lines += it })
        assertEquals(SessionOutcome.COMPLETED, s.run().outcome)
        val text = lines.joinToString("\n")
        for (needle in listOf("connecting", "link up", "mtu=", "notifications enabled", "START written", "ClipBegin", "ClipEnd", "ACK 7", "finalizing", "session result COMPLETED")) {
            assertTrue("missing '$needle' in:\n$text", text.contains(needle))
        }
        assertTrue(text.indexOf("START written") < text.indexOf("ClipBegin"))
        assertTrue(lines.all { it.startsWith("+") && it.contains(" ms ") })
    }
}
