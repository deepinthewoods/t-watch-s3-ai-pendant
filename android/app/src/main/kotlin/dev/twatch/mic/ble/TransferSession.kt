package dev.twatch.mic.ble

import kotlinx.coroutines.withTimeoutOrNull

/** A clip that passed the length + CRC checks. */
class ReceivedClip(val seq: Long, val sampleRate: Long, val startUnixSeconds: Long, val pcm: ByteArray)

/** Where verified clips go (already bound to one watch identity). */
interface ClipSink {
    /**
     * True if a clip with this watch [seq] AND the same PCM length and CRC-32 is already stored, i.e. this is a
     * re-send of something we have (re-ACK it). Same seq but different content is a different recording.
     */
    suspend fun hasIdenticalClip(seq: Long, byteLength: Long, crc32: Long): Boolean

    /**
     * Persist the clip as a new record (never overwriting) and return its local id, or null on failure; the clip is
     * then NOT ACKed and will be sent again next time.
     */
    suspend fun saveClip(clip: ReceivedClip): String?
}

enum class SessionPhase { CONNECTING, CONFIGURING, TRANSFERRING, FINISHING }

interface SessionObserver {
    fun onPhase(phase: SessionPhase) {}
    fun onInfo(info: WatchInfo) {}
    /** INFO reported a protocol_version the app does not support; its battery fields are not trusted or reported. */
    fun onIncompatibleWatch(protocolVersion: Int) {}

    /** CLIP_BEGIN arrived. [growing] = v2 live clip (length unknown, being recorded right now). */
    fun onClipBegin(seq: Long, sampleRate: Long, growing: Boolean, startUnixSeconds: Long) {}

    /** The first DATA notification of a clip arrived. */
    fun onClipFirstData(seq: Long) {}

    /**
     * Growing (live) clips only: new contiguous PCM bytes `pcm[0 until pcm.size]` of the clip, in order, each byte
     * delivered exactly once. Not verified yet (the CRC only arrives with CLIP_END).
     */
    fun onClipData(seq: Long, pcm: ByteArray) {}

    /** CLIP_END arrived for the clip being received (before the length / CRC checks). */
    fun onClipEnd(seq: Long) {}

    /**
     * The clip being received will not be stored from this transfer: link lost, ERROR 1, CRC/length failure (a
     * RESEND follows), superseded by another CLIP_BEGIN, or an identical copy already exists. Live consumers must
     * discard whatever they derived from it.
     */
    fun onClipAborted(seq: Long) {}

    /** [totalBytes] is -1 for a growing clip. */
    fun onClipProgress(seq: Long, receivedBytes: Long, totalBytes: Long) {}
    fun onClipSaved(seq: Long, localId: String) {}
    fun onWatchError(code: Int) {}
}

enum class SessionOutcome {
    /** ALL_SENT received, everything ACKed (or given up on), DONE written. */
    COMPLETED,
    CONNECT_FAILED,
    SETUP_FAILED,
    /** The link dropped mid-session. Partial clips were discarded; unacknowledged clips will be sent again. */
    DISCONNECTED,
    /** Nothing happened for too long. */
    TIMEOUT,
    WRITE_FAILED,
}

data class SessionResult(
    val outcome: SessionOutcome,
    val clipsSaved: Int = 0,
    val clipsAcked: Int = 0,
    /** Clips we asked to RESEND too often and gave up on (left un-ACKed on the watch). */
    val clipsGivenUp: Int = 0,
    val message: String? = null,
    /** The failure looks like the phone holds a bond the watch has forgotten: the user should re-pair. */
    val suspectedStaleBond: Boolean = false,
) {
    val success: Boolean get() = outcome == SessionOutcome.COMPLETED
}

/**
 * Runs one transfer session against the watch as specified in docs/ble-protocol.md ("Session flow"). Pure Kotlin;
 * all I/O goes through [GattTransport] and [ClipSink], so it is driven by a fake in unit tests.
 */
class TransferSession(
    private val transport: GattTransport,
    private val sink: ClipSink,
    private val observer: SessionObserver = object : SessionObserver {},
    private val nowUnixSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
    /** Max silence from the watch before the session is abandoned. Generous: transfer pauses while recording. */
    private val idleTimeoutMs: Long = 30_000,
    private val maxResendsPerClip: Int = 3,
    /** Diagnostic trace (the app writes it to the persistent debug log). Never carries audio. */
    private val log: (String) -> Unit = {},
) {
    private val t0 = System.nanoTime()
    private fun l(msg: String) = log("+${(System.nanoTime() - t0) / 1_000_000} ms $msg")

    private class Receiving(val assembler: ClipAssembler) {
        val seq: Long get() = assembler.seq
        var lastReported: Int = 0
        var firstDataSeen: Boolean = false
    }

    private var current: Receiving? = null
    private var allSent = false
    private var startWritten = false
    private var saved = 0
    private var acked = 0
    private var givenUp = 0
    private val resendCount = HashMap<Long, Int>()
    private val pendingResend = HashSet<Long>()

    suspend fun run(): SessionResult {
        try {
            observer.onPhase(SessionPhase.CONNECTING)
            l("connecting")
            if (!transport.connect()) return result(SessionOutcome.CONNECT_FAILED, "could not connect to the watch")
            l("link up, services discovered")

            observer.onPhase(SessionPhase.CONFIGURING) // (= link is up)
            // Everything between "link up" and START is latency while the watch may already be recording, so this is
            // the minimum: connection priority (instant), MTU (skipped when the stack already negotiated it), the two
            // notification subscriptions, START. The 2M PHY switch is requested afterwards and not waited for.
            transport.requestHighPriority()
            val mtu = transport.requestMtu(Protocol.REQUESTED_MTU)
            l("mtu=$mtu")
            if (!transport.enableNotifications(Protocol.CONTROL_UUID)) {
                return result(SessionOutcome.SETUP_FAILED, "could not enable CONTROL notifications")
            }
            if (!transport.enableNotifications(Protocol.DATA_UUID)) {
                return result(SessionOutcome.SETUP_FAILED, "could not enable DATA notifications")
            }
            l("notifications enabled")
            // Audio first: START immediately. SET_TIME / INFO / DONE come after every clip is safely ACKed.
            if (!transport.writeControl(Protocol.startCommand())) {
                return result(SessionOutcome.WRITE_FAILED, "START write failed")
            }
            startWritten = true
            l("START written")
            transport.requestPhy2M()

            observer.onPhase(SessionPhase.TRANSFERRING)
            return eventLoop()
        } finally {
            transport.disconnect()
        }
    }

    private suspend fun eventLoop(): SessionResult {
        while (true) {
            val received = withTimeoutOrNull(idleTimeoutMs) { transport.events.receiveCatching() }
                ?: return result(SessionOutcome.TIMEOUT, "no data from the watch for ${idleTimeoutMs / 1000}s")
            // A closed channel without a Disconnected event is treated as a lost link.
            val event = received.getOrNull() ?: TransportEvent.Disconnected(-1)
            if (event is TransportEvent.Control) l("CONTROL ${Protocol.parseControlEvent(event.bytes)}")
            if (event is TransportEvent.Disconnected) l("link lost status=${event.status}")
            when (event) {
                is TransportEvent.Disconnected -> {
                    abortCurrent() // discard the partial clip; the watch still has it and will resend
                    return result(SessionOutcome.DISCONNECTED, "link lost (status ${event.status})")
                }
                is TransportEvent.Data -> onData(event.bytes)
                is TransportEvent.Control -> {
                    if (!onControl(Protocol.parseControlEvent(event.bytes))) {
                        return result(SessionOutcome.WRITE_FAILED, "CONTROL write failed")
                    }
                }
            }
            if (allSent && pendingResend.isEmpty()) return finalizeSession()
        }
    }

    /**
     * Housekeeping once all audio is done: SET_TIME, then read INFO, then DONE (DONE lets the watch erase and sleep,
     * so the other two must precede it). If the link drops during this, the next session simply repeats it.
     */
    private suspend fun finalizeSession(): SessionResult {
        observer.onPhase(SessionPhase.FINISHING)
        l("finalizing: SET_TIME, INFO, DONE")
        if (!transport.writeControl(Protocol.setTimeCommand(nowUnixSeconds()))) {
            return result(SessionOutcome.WRITE_FAILED, "SET_TIME write failed")
        }
        // A failed/short INFO read is not fatal; clips are already stored and ACKed.
        val info = transport.readInfo()?.let { Protocol.parseInfo(it) }
        var message: String? = null
        if (info != null) {
            if (info.protocolVersion !in Protocol.SUPPORTED_VERSIONS) {
                observer.onIncompatibleWatch(info.protocolVersion)
                message = "incompatible watch firmware (protocol v${info.protocolVersion})"
            } else {
                observer.onInfo(info)
            }
        }
        if (!transport.writeControl(Protocol.doneCommand())) {
            return result(SessionOutcome.WRITE_FAILED, "DONE write failed")
        }
        return result(SessionOutcome.COMPLETED, message)
    }

    private fun onData(bytes: ByteArray) {
        val cur = current ?: return // no clip in progress
        val chunk = Protocol.parseData(bytes) ?: return
        val asm = cur.assembler
        if (!cur.firstDataSeen) {
            cur.firstDataSeen = true
            observer.onClipFirstData(cur.seq)
        }
        val before = asm.receivedBytes
        val result = asm.addChunk(chunk)
        if (asm.growing && result == ClipAssembler.ChunkResult.ACCEPTED && asm.receivedBytes > before) {
            observer.onClipData(cur.seq, asm.copyRange(before, asm.receivedBytes))
        }
        val got = asm.receivedBytes
        if (got - cur.lastReported >= PROGRESS_STEP) {
            cur.lastReported = got
            observer.onClipProgress(cur.seq, got.toLong(), if (asm.growing) -1 else asm.byteLength)
        }
    }

    /** Drops the clip being received (if any) and tells live consumers. */
    private fun abortCurrent() {
        current?.let { observer.onClipAborted(it.seq) }
        current = null
    }

    /** Returns false if a CONTROL write failed (link is unusable). */
    private suspend fun onControl(event: ControlEvent): Boolean {
        when (event) {
            is ControlEvent.ClipBegin -> {
                // A new CLIP_BEGIN while one is open means the previous CLIP_END never came: drop the partial.
                abortCurrent() // a new CLIP_BEGIN while one is open: the previous CLIP_END never came
                // Whether it is a re-send of a clip we already have is only decidable at CLIP_END (needs the CRC).
                current = Receiving(
                    ClipAssembler(event.seq, event.sampleRate, event.byteLength, event.startUnixSeconds),
                )
                observer.onClipBegin(event.seq, event.sampleRate, event.growing, event.startUnixSeconds)
                observer.onClipProgress(event.seq, 0, if (event.growing) -1 else event.byteLength)
            }
            is ControlEvent.ClipEnd -> return onClipEnd(event)
            is ControlEvent.AllSent -> {
                abortCurrent() // anything still open never got its CLIP_END; it stays on the watch
                allSent = true
            }
            is ControlEvent.Error -> {
                observer.onWatchError(event.code)
                if (event.code == Protocol.ERR_FLASH_READ) abortCurrent() // also used when a live recording is discarded
            }
            is ControlEvent.Unknown, is ControlEvent.Malformed -> Unit // ignore; forward compatible
        }
        return true
    }

    private suspend fun onClipEnd(event: ControlEvent.ClipEnd): Boolean {
        val cur = current
        if (cur == null || cur.seq != event.seq) return true // stray CLIP_END
        current = null
        val a = cur.assembler
        observer.onClipEnd(a.seq)
        // Same watch + seq + length + CRC as a stored clip: the watch just didn't see our ACK. Re-ACK, store nothing.
        if (sink.hasIdenticalClip(a.seq, a.byteLength, event.crc32)) {
            observer.onClipAborted(a.seq)
            return ack(event.seq)
        }
        when (val r = a.finish(event.crc32)) {
            is ClipAssembler.FinishResult.Ok -> {
                if (r.pcm.isNotEmpty()) {
                    val id = sink.saveClip(ReceivedClip(a.seq, a.sampleRate, a.startUnixSeconds, r.pcm))
                    if (id == null) {
                        observer.onClipAborted(a.seq)
                        // Can't store it: don't ACK (the watch keeps it and resends next session). The clip did
                        // arrive, so if it was a RESEND the watch's answer is no longer outstanding; waiting for
                        // another one would only end in a timeout after ALL_SENT.
                        pendingResend.remove(event.seq)
                        return true
                    }
                    saved++
                    observer.onClipSaved(event.seq, id)
                } else {
                    observer.onClipAborted(a.seq)
                }
                return ack(event.seq)
            }
            else -> {
                observer.onClipAborted(a.seq)
                return resend(event.seq)
            }
        }
    }

    private suspend fun ack(seq: Long): Boolean {
        l("ACK $seq")
        if (!transport.writeControl(Protocol.ackCommand(seq))) return false
        acked++
        pendingResend.remove(seq)
        return true
    }

    private suspend fun resend(seq: Long): Boolean {
        val n = (resendCount[seq] ?: 0) + 1
        resendCount[seq] = n
        if (n > maxResendsPerClip) {
            pendingResend.remove(seq)
            givenUp++
            return true
        }
        l("RESEND $seq (attempt $n)")
        if (!transport.writeControl(Protocol.resendCommand(seq))) return false
        pendingResend.add(seq)
        return true
    }

    private fun result(outcome: SessionOutcome, message: String?): SessionResult {
        l("session result $outcome ${message ?: ""}")
        return buildResult(outcome, message)
    }

    private fun buildResult(outcome: SessionOutcome, message: String?) = SessionResult(
        outcome, saved, acked, givenUp, message,
        suspectedStaleBond = outcome != SessionOutcome.COMPLETED &&
            BondErrors.looksLikeStaleBond(transport.lastFailureStatus, duringSetup = !startWritten),
    )

    private companion object {
        const val PROGRESS_STEP = 16 * 1024
    }
}
