package dev.twatch.mic.ble

import java.util.UUID

/**
 * Wire-level definitions from docs/ble-protocol.md (v1). Pure Kotlin/JVM: no Android classes, so it is unit-testable.
 * All multi-byte integers are little-endian; u32 values are exposed as [Long].
 */
object Protocol {
    const val ADVERTISED_NAME = "TWatchMic"
    /** The base protocol version; v2 adds live "growing" clips. The app accepts every version in [SUPPORTED_VERSIONS]. */
    const val PROTOCOL_VERSION = 1
    val SUPPORTED_VERSIONS: Set<Int> = setOf(1, 2)

    /** CLIP_BEGIN `byte_length` meaning "being recorded right now, final length not known yet" (v2). */
    const val UNKNOWN_LENGTH = 0xFFFFFFFFL
    const val REQUESTED_MTU = 517
    const val INFO_SIZE = 16

    val SERVICE_UUID: UUID = UUID.fromString("8dcf8a23-4cb1-4523-94c2-35ac06a1b961")
    val INFO_UUID: UUID = UUID.fromString("39a205cb-70be-49f5-826e-e3c58be750f3")
    val CONTROL_UUID: UUID = UUID.fromString("07db1beb-273b-43a3-a65e-5c04f15d589f")
    val DATA_UUID: UUID = UUID.fromString("61917d92-697d-4d9b-9659-f75e2398e12e")

    // CONTROL writes (app -> watch)
    const val OP_SET_TIME = 0x01
    const val OP_START = 0x02
    const val OP_ACK = 0x03
    const val OP_RESEND = 0x04
    const val OP_DONE = 0x05

    // CONTROL notifications (watch -> app)
    const val EVT_CLIP_BEGIN = 0x81
    const val EVT_CLIP_END = 0x82
    const val EVT_ALL_SENT = 0x83
    const val EVT_ERROR = 0x84

    const val ERR_FLASH_READ = 1
    const val ERR_BUSY = 2
    const val ERR_BAD_COMMAND = 3

    fun setTimeCommand(unixSeconds: Long): ByteArray = cmd(OP_SET_TIME, 4).also { putU32(it, 1, unixSeconds) }
    fun startCommand(): ByteArray = byteArrayOf(OP_START.toByte())
    fun ackCommand(seq: Long): ByteArray = cmd(OP_ACK, 4).also { putU32(it, 1, seq) }
    fun resendCommand(seq: Long): ByteArray = cmd(OP_RESEND, 4).also { putU32(it, 1, seq) }
    fun doneCommand(): ByteArray = byteArrayOf(OP_DONE.toByte())

    private fun cmd(opcode: Int, payload: Int): ByteArray = ByteArray(1 + payload).also { it[0] = opcode.toByte() }

    fun putU32(dst: ByteArray, offset: Int, value: Long) {
        dst[offset] = value.toByte()
        dst[offset + 1] = (value shr 8).toByte()
        dst[offset + 2] = (value shr 16).toByte()
        dst[offset + 3] = (value shr 24).toByte()
    }

    fun getU32(src: ByteArray, offset: Int): Long =
        (src[offset].toLong() and 0xFF) or
            ((src[offset + 1].toLong() and 0xFF) shl 8) or
            ((src[offset + 2].toLong() and 0xFF) shl 16) or
            ((src[offset + 3].toLong() and 0xFF) shl 24)

    fun getU16(src: ByteArray, offset: Int): Int =
        (src[offset].toInt() and 0xFF) or ((src[offset + 1].toInt() and 0xFF) shl 8)

    /** Parses the 16-byte INFO characteristic. Returns null when it is too short. Extra bytes are ignored. */
    fun parseInfo(bytes: ByteArray): WatchInfo? {
        if (bytes.size < INFO_SIZE) return null
        val flags = bytes[4].toInt() and 0xFF
        val pct = bytes[1].toInt() and 0xFF
        return WatchInfo(
            protocolVersion = bytes[0].toInt() and 0xFF,
            batteryPercent = if (pct == 255) null else pct.coerceAtMost(100),
            batteryMv = getU16(bytes, 2),
            charging = flags and 0x01 != 0,
            usbPowerPresent = flags and 0x02 != 0,
            bufferFull = flags and 0x04 != 0,
            firmwareVersion = getU16(bytes, 6),
            pendingBytes = getU32(bytes, 8),
            pendingClips = getU32(bytes, 12),
        )
    }

    /** Parses a CONTROL notification. Never throws; garbage becomes [ControlEvent.Malformed] / [ControlEvent.Unknown]. */
    fun parseControlEvent(bytes: ByteArray): ControlEvent {
        if (bytes.isEmpty()) return ControlEvent.Malformed(0, "empty notification")
        val op = bytes[0].toInt() and 0xFF
        return when (op) {
            EVT_CLIP_BEGIN ->
                if (bytes.size < 17) ControlEvent.Malformed(op, "CLIP_BEGIN too short (${bytes.size})")
                else ControlEvent.ClipBegin(
                    seq = getU32(bytes, 1),
                    sampleRate = getU32(bytes, 5),
                    byteLength = getU32(bytes, 9),
                    startUnixSeconds = getU32(bytes, 13),
                )
            EVT_CLIP_END ->
                if (bytes.size < 9) ControlEvent.Malformed(op, "CLIP_END too short (${bytes.size})")
                else ControlEvent.ClipEnd(seq = getU32(bytes, 1), crc32 = getU32(bytes, 5))
            EVT_ALL_SENT ->
                if (bytes.size < 5) ControlEvent.Malformed(op, "ALL_SENT too short (${bytes.size})")
                else ControlEvent.AllSent(clipsSent = getU32(bytes, 1))
            EVT_ERROR ->
                if (bytes.size < 2) ControlEvent.Malformed(op, "ERROR too short (${bytes.size})")
                else ControlEvent.Error(code = bytes[1].toInt() and 0xFF)
            else -> ControlEvent.Unknown(op)
        }
    }

    /** Parses a DATA notification: u32 offset followed by PCM bytes. Returns null if shorter than the 4-byte offset. */
    fun parseData(bytes: ByteArray): DataChunk? {
        if (bytes.size < 4) return null
        return DataChunk(offset = getU32(bytes, 0), payload = bytes, payloadStart = 4)
    }
}

data class WatchInfo(
    val protocolVersion: Int,
    /** null = unknown (255 on the wire). */
    val batteryPercent: Int?,
    val batteryMv: Int,
    val charging: Boolean,
    val usbPowerPresent: Boolean,
    val bufferFull: Boolean,
    val firmwareVersion: Int,
    val pendingBytes: Long,
    val pendingClips: Long,
)

sealed interface ControlEvent {
    data class ClipBegin(val seq: Long, val sampleRate: Long, val byteLength: Long, val startUnixSeconds: Long) : ControlEvent {
        /** v2 live clip: DATA keeps arriving (contiguous from 0) until CLIP_END. */
        val growing: Boolean get() = byteLength == Protocol.UNKNOWN_LENGTH
    }
    data class ClipEnd(val seq: Long, val crc32: Long) : ControlEvent
    data class AllSent(val clipsSent: Long) : ControlEvent
    data class Error(val code: Int) : ControlEvent
    data class Unknown(val opcode: Int) : ControlEvent
    data class Malformed(val opcode: Int, val reason: String) : ControlEvent
}

/** A DATA notification. The PCM is `payload[payloadStart until payload.size]`; no copy is made. */
class DataChunk(val offset: Long, val payload: ByteArray, val payloadStart: Int) {
    val length: Int get() = payload.size - payloadStart
}
