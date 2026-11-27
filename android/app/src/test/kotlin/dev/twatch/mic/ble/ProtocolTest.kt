package dev.twatch.mic.ble

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {
    private fun infoBytes(
        version: Int = 1,
        pct: Int = 87,
        mv: Int = 4012,
        flags: Int = 0,
        fw: Int = 3,
        pendingBytes: Long = 123456,
        pendingClips: Long = 4,
    ) = ByteArray(16).also {
        it[0] = version.toByte()
        it[1] = pct.toByte()
        it[2] = mv.toByte()
        it[3] = (mv shr 8).toByte()
        it[4] = flags.toByte()
        it[5] = 0
        it[6] = fw.toByte()
        it[7] = (fw shr 8).toByte()
        Protocol.putU32(it, 8, pendingBytes)
        Protocol.putU32(it, 12, pendingClips)
    }

    @Test fun infoParsesAllFields() {
        val i = Protocol.parseInfo(infoBytes(flags = 0b101, mv = 0x1234, fw = 0x0102, pendingBytes = 0xFFFFFFFEL))!!
        assertEquals(1, i.protocolVersion)
        assertEquals(87, i.batteryPercent)
        assertEquals(0x1234, i.batteryMv)
        assertTrue(i.charging)
        assertFalse(i.usbPowerPresent)
        assertTrue(i.bufferFull)
        assertEquals(0x0102, i.firmwareVersion)
        assertEquals(0xFFFFFFFEL, i.pendingBytes) // unsigned
        assertEquals(4L, i.pendingClips)
    }

    @Test fun infoFlagsIndividually() {
        assertTrue(Protocol.parseInfo(infoBytes(flags = 1))!!.charging)
        assertTrue(Protocol.parseInfo(infoBytes(flags = 2))!!.usbPowerPresent)
        assertTrue(Protocol.parseInfo(infoBytes(flags = 4))!!.bufferFull)
        val none = Protocol.parseInfo(infoBytes(flags = 0))!!
        assertFalse(none.charging || none.usbPowerPresent || none.bufferFull)
    }

    @Test fun infoUnknownBattery() {
        assertNull(Protocol.parseInfo(infoBytes(pct = 255))!!.batteryPercent)
    }

    @Test fun infoHighMvIsUnsigned() {
        assertEquals(0xFFFF, Protocol.parseInfo(infoBytes(mv = 0xFFFF))!!.batteryMv)
    }

    @Test fun infoTooShortIsNull() {
        assertNull(Protocol.parseInfo(ByteArray(15)))
        assertNull(Protocol.parseInfo(ByteArray(0)))
    }

    @Test fun infoLongerIsAccepted() {
        assertNotNull(Protocol.parseInfo(ByteArray(20).also { it[0] = 1 }))
    }

    @Test fun clipBegin() {
        val b = ByteArray(17)
        b[0] = 0x81.toByte()
        Protocol.putU32(b, 1, 7)
        Protocol.putU32(b, 5, 16000)
        Protocol.putU32(b, 9, 3_000_000_000L)
        Protocol.putU32(b, 13, 1_700_000_000L)
        val e = Protocol.parseControlEvent(b) as ControlEvent.ClipBegin
        assertEquals(7L, e.seq)
        assertEquals(16000L, e.sampleRate)
        assertEquals(3_000_000_000L, e.byteLength)
        assertEquals(1_700_000_000L, e.startUnixSeconds)
    }

    @Test fun clipEnd() {
        val b = ByteArray(9)
        b[0] = 0x82.toByte()
        Protocol.putU32(b, 1, 9)
        Protocol.putU32(b, 5, 0xDEADBEEFL)
        val e = Protocol.parseControlEvent(b) as ControlEvent.ClipEnd
        assertEquals(9L, e.seq)
        assertEquals(0xDEADBEEFL, e.crc32)
    }

    @Test fun allSentAndError() {
        val a = ByteArray(5).also {
            it[0] = 0x83.toByte()
            Protocol.putU32(it, 1, 12)
        }
        assertEquals(ControlEvent.AllSent(12), Protocol.parseControlEvent(a))
        assertEquals(ControlEvent.Error(2), Protocol.parseControlEvent(byteArrayOf(0x84.toByte(), 2)))
    }

    @Test fun malformedAndUnknown() {
        assertTrue(Protocol.parseControlEvent(ByteArray(0)) is ControlEvent.Malformed)
        assertTrue(Protocol.parseControlEvent(byteArrayOf(0x81.toByte(), 1, 2)) is ControlEvent.Malformed)
        assertTrue(Protocol.parseControlEvent(byteArrayOf(0x82.toByte())) is ControlEvent.Malformed)
        assertTrue(Protocol.parseControlEvent(byteArrayOf(0x83.toByte(), 0, 0)) is ControlEvent.Malformed)
        assertTrue(Protocol.parseControlEvent(byteArrayOf(0x84.toByte())) is ControlEvent.Malformed)
        assertEquals(ControlEvent.Unknown(0x99), Protocol.parseControlEvent(byteArrayOf(0x99.toByte(), 1, 2, 3)))
    }

    @Test fun commandEncoding() {
        assertArrayEquals(byteArrayOf(1, 0x00, 0x65, 0x53.toByte(), 0x65), Protocol.setTimeCommand(0x65536500L))
        assertArrayEquals(byteArrayOf(2), Protocol.startCommand())
        assertArrayEquals(byteArrayOf(3, 0x78, 0x56, 0x34, 0x12), Protocol.ackCommand(0x12345678L))
        assertArrayEquals(byteArrayOf(4, 0x01, 0, 0, 0), Protocol.resendCommand(1))
        assertArrayEquals(byteArrayOf(5), Protocol.doneCommand())
        // u32 above Int.MAX_VALUE round-trips
        assertEquals(0xFFFFFFFFL, Protocol.getU32(Protocol.ackCommand(0xFFFFFFFFL), 1))
    }

    @Test fun dataChunk() {
        val raw = byteArrayOf(0x10, 0x00, 0x00, 0x00, 1, 2, 3)
        val c = Protocol.parseData(raw)!!
        assertEquals(16L, c.offset)
        assertEquals(3, c.length)
        assertNull(Protocol.parseData(byteArrayOf(1, 2, 3)))
        assertEquals(0, Protocol.parseData(byteArrayOf(0, 0, 0, 0))!!.length)
    }

    @Test fun uuidsMatchSpec() {
        assertEquals("8dcf8a23-4cb1-4523-94c2-35ac06a1b961", Protocol.SERVICE_UUID.toString())
        assertEquals("39a205cb-70be-49f5-826e-e3c58be750f3", Protocol.INFO_UUID.toString())
        assertEquals("07db1beb-273b-43a3-a65e-5c04f15d589f", Protocol.CONTROL_UUID.toString())
        assertEquals("61917d92-697d-4d9b-9659-f75e2398e12e", Protocol.DATA_UUID.toString())
    }
}
