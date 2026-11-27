#!/usr/bin/env python
"""Host-side check of firmware/src/proto.c (pure C: protocol encoders, CRC-32, PCF8563 codec, advertising policy).

Builds proto.c into a shared library with gcc and drives it through ctypes, comparing against zlib / datetime /
struct. Run:  python firmware/host_test/test_proto.py      (needs gcc on PATH; exits 0 on success)
"""
import ctypes
import datetime
import os
import random
import shutil
import struct
import subprocess
import sys
import tempfile
import unittest
import uuid
import zlib

HERE = os.path.dirname(os.path.abspath(__file__))
SRC = os.path.join(HERE, "..", "src")


def build():
    gcc = shutil.which("gcc")
    if not gcc:
        print("SKIP: gcc not found")
        sys.exit(0)
    out = os.path.join(tempfile.mkdtemp(prefix="protohost_"), "proto.dll" if os.name == "nt" else "proto.so")
    subprocess.check_call([gcc, "-std=c99", "-Wall", "-Wextra", "-Werror", "-O1", "-shared", "-fPIC", "-I", SRC,
                           os.path.join(SRC, "proto.c"), "-o", out])
    return ctypes.CDLL(out)


lib = build()
u8p = ctypes.POINTER(ctypes.c_uint8)


class Cmd(ctypes.Structure):
    _fields_ = [("op", ctypes.c_uint8), ("arg", ctypes.c_uint32)]


class Info(ctypes.Structure):
    _fields_ = [("battery_pct", ctypes.c_uint8), ("battery_mv", ctypes.c_uint16), ("charging", ctypes.c_bool),
                ("usb", ctypes.c_bool), ("buffer_full", ctypes.c_bool), ("fw_version", ctypes.c_uint16),
                ("pending_bytes", ctypes.c_uint32), ("pending_clips", ctypes.c_uint32)]


class Policy(ctypes.Structure):
    _fields_ = [("store_ready", ctypes.c_bool), ("connected", ctypes.c_bool), ("force_stop", ctypes.c_bool),
                ("vbus", ctypes.c_bool), ("pending_clips", ctypes.c_uint32), ("window_left_ms", ctypes.c_int32),
                ("cooldown_left_ms", ctypes.c_int32), ("live", ctypes.c_bool)]


lib.proto_parse_cmd.argtypes = [ctypes.c_char_p, ctypes.c_size_t, ctypes.POINTER(Cmd)]
lib.proto_parse_cmd.restype = ctypes.c_int
lib.proto_build_clip_begin.argtypes = [u8p, ctypes.c_uint32, ctypes.c_uint32, ctypes.c_uint32, ctypes.c_uint32]
lib.proto_build_clip_begin.restype = ctypes.c_size_t
lib.proto_build_clip_end.argtypes = [u8p, ctypes.c_uint32, ctypes.c_uint32]
lib.proto_build_clip_end.restype = ctypes.c_size_t
lib.proto_build_all_sent.argtypes = [u8p, ctypes.c_uint32]
lib.proto_build_all_sent.restype = ctypes.c_size_t
lib.proto_build_error.argtypes = [u8p, ctypes.c_uint8]
lib.proto_build_error.restype = ctypes.c_size_t
lib.proto_build_data_hdr.argtypes = [u8p, ctypes.c_uint32]
lib.proto_data_payload.argtypes = [ctypes.c_uint16]
lib.proto_data_payload.restype = ctypes.c_size_t
lib.proto_pack_info.argtypes = [u8p, ctypes.POINTER(Info)]
lib.proto_crc32.argtypes = [ctypes.c_uint32, ctypes.c_char_p, ctypes.c_size_t]
lib.proto_crc32.restype = ctypes.c_uint32
lib.proto_rtc_encode.argtypes = [ctypes.c_uint32, u8p]
lib.proto_rtc_encode.restype = ctypes.c_bool
lib.proto_rtc_decode.argtypes = [u8p, ctypes.POINTER(ctypes.c_uint32)]
lib.proto_rtc_decode.restype = ctypes.c_bool
lib.proto_policy_want_ble.argtypes = [ctypes.POINTER(Policy)]
lib.proto_policy_want_ble.restype = ctypes.c_bool
lib.proto_live_next.argtypes = [ctypes.c_uint32, ctypes.c_uint32, ctypes.c_bool, ctypes.c_bool]
lib.proto_live_next.restype = ctypes.c_int
lib.proto_live_chunk.argtypes = [ctypes.c_uint32, ctypes.c_uint32, ctypes.c_size_t]
lib.proto_live_chunk.restype = ctypes.c_size_t
lib.proto_ack_in_scope.argtypes = [ctypes.c_uint32, ctypes.c_uint32]
lib.proto_ack_in_scope.restype = ctypes.c_bool
lib.proto_live_first.argtypes = [ctypes.c_uint32, ctypes.c_uint32]
lib.proto_live_first.restype = ctypes.c_bool
lib.proto_release_tail_ms.argtypes = [ctypes.c_uint32] * 3
lib.proto_release_tail_ms.restype = ctypes.c_uint32
lib.proto_tail_decide.argtypes = [ctypes.c_int64] * 3 + [ctypes.c_uint32] * 3
lib.proto_tail_decide.restype = ctypes.c_int
lib.proto_reclaim_due.argtypes = [ctypes.c_bool] * 4 + [ctypes.c_uint32] * 3 + [ctypes.c_bool]
lib.proto_reclaim_due.restype = ctypes.c_bool
lib.proto_backoff_period_s.argtypes = [ctypes.c_uint32] * 6
lib.proto_backoff_period_s.restype = ctypes.c_uint32


def buf(n):
    return (ctypes.c_uint8 * n)()


def uuid_bytes(sym):
    return bytes((ctypes.c_uint8 * 16).in_dll(lib, sym))


class ProtoTests(unittest.TestCase):
    def test_uuids_match_spec(self):
        # NimBLE ble_uuid128_t.value is the UUID in little-endian (reversed canonical) byte order.
        self.assertEqual(uuid_bytes("PROTO_UUID_SERVICE"), uuid.UUID("8dcf8a23-4cb1-4523-94c2-35ac06a1b961").bytes[::-1])
        self.assertEqual(uuid_bytes("PROTO_UUID_INFO"), uuid.UUID("39a205cb-70be-49f5-826e-e3c58be750f3").bytes[::-1])
        self.assertEqual(uuid_bytes("PROTO_UUID_CONTROL"), uuid.UUID("07db1beb-273b-43a3-a65e-5c04f15d589f").bytes[::-1])
        self.assertEqual(uuid_bytes("PROTO_UUID_DATA"), uuid.UUID("61917d92-697d-4d9b-9659-f75e2398e12e").bytes[::-1])

    def test_parse_commands(self):
        c = Cmd()
        self.assertEqual(lib.proto_parse_cmd(b"\x02", 1, ctypes.byref(c)), 0)
        self.assertEqual(c.op, 2)
        self.assertEqual(lib.proto_parse_cmd(b"\x05", 1, ctypes.byref(c)), 0)
        self.assertEqual(c.op, 5)
        for op in (1, 3, 4):
            pkt = bytes([op]) + struct.pack("<I", 0xDEADBEEF)
            self.assertEqual(lib.proto_parse_cmd(pkt, len(pkt), ctypes.byref(c)), 0)
            self.assertEqual((c.op, c.arg), (op, 0xDEADBEEF))
            self.assertEqual(lib.proto_parse_cmd(pkt, len(pkt) - 1, ctypes.byref(c)), -1)   # truncated
            ext = pkt + b"\x00\x01"
            self.assertEqual(lib.proto_parse_cmd(ext, len(ext), ctypes.byref(c)), 0)         # trailing bytes ignored
        self.assertEqual(lib.proto_parse_cmd(b"", 0, ctypes.byref(c)), -1)
        for op in (0x00, 0x06, 0x81, 0xFF):
            self.assertEqual(lib.proto_parse_cmd(bytes([op, 0, 0, 0, 0]), 5, ctypes.byref(c)), -1)

    def test_builders(self):
        b = buf(32)
        n = lib.proto_build_clip_begin(b, 7, 16000, 96000, 1_790_000_000)
        self.assertEqual(bytes(b[:n]), struct.pack("<BIIII", 0x81, 7, 16000, 96000, 1_790_000_000))
        n = lib.proto_build_clip_begin(b, 0xFFFFFFFF, 16000, 2, 0)
        self.assertEqual(bytes(b[:n]), struct.pack("<BIIII", 0x81, 0xFFFFFFFF, 16000, 2, 0))
        n = lib.proto_build_clip_begin(b, 9, 16000, 0xFFFFFFFF, 0)           # v2: clip still being recorded
        self.assertEqual(bytes(b[:n]), struct.pack("<BIIII", 0x81, 9, 16000, 0xFFFFFFFF, 0))
        with open(os.path.join(SRC, "proto.h")) as f:
            self.assertIn("#define PROTO_LIVE_LEN       0xFFFFFFFFu", f.read())      # the growing-length marker of the spec
        n = lib.proto_build_clip_end(b, 7, 0xCAFEBABE)
        self.assertEqual(bytes(b[:n]), struct.pack("<BII", 0x82, 7, 0xCAFEBABE))
        n = lib.proto_build_all_sent(b, 3)
        self.assertEqual(bytes(b[:n]), struct.pack("<BI", 0x83, 3))
        for code in (1, 2, 3):
            n = lib.proto_build_error(b, code)
            self.assertEqual(bytes(b[:n]), bytes([0x84, code]))
        lib.proto_build_data_hdr(b, 0x01020304)
        self.assertEqual(bytes(b[:4]), b"\x04\x03\x02\x01")

    def test_data_payload(self):
        # DATA notification value = u32 offset + PCM: must fit ATT_MTU - 3 and never exceed the 512-byte ATT maximum
        for mtu in (0, 1, 22, 23, 24, 100, 185, 247, 515, 516, 517, 600, 65535):
            p = lib.proto_data_payload(mtu)
            eff = max(mtu, 23)
            self.assertEqual(p % 2, 0, mtu)
            self.assertGreaterEqual(p, 16, mtu)
            self.assertLessEqual(p + 4, eff - 3, mtu)
            self.assertLessEqual(p + 4, 512, mtu)
            self.assertGreaterEqual(p + 4, min(eff - 3, 512) - 1 - 1, mtu)      # no more than one sample lost to alignment
        self.assertEqual(lib.proto_data_payload(517), 508)
        self.assertEqual(lib.proto_data_payload(515), 508)
        self.assertEqual(lib.proto_data_payload(247), 240)
        self.assertEqual(lib.proto_data_payload(23), 16)
        self.assertEqual(lib.proto_data_payload(0), 16)

    def test_info_layout(self):
        i = Info(battery_pct=77, battery_mv=3987, charging=True, usb=False, buffer_full=True, fw_version=3,
                 pending_bytes=1_234_567, pending_clips=9)
        b = buf(16)
        lib.proto_pack_info(b, ctypes.byref(i))
        self.assertEqual(bytes(b), struct.pack("<BBHBBHII", 2, 77, 3987, 0b101, 0, 3, 1_234_567, 9))
        i = Info(battery_pct=255, battery_mv=0, charging=False, usb=True, buffer_full=False, fw_version=3,
                 pending_bytes=0, pending_clips=0)
        lib.proto_pack_info(b, ctypes.byref(i))
        self.assertEqual(bytes(b), struct.pack("<BBHBBHII", 2, 255, 0, 0b010, 0, 3, 0, 0))

    def test_crc32_matches_zlib(self):
        rnd = random.Random(1)
        self.assertEqual(lib.proto_crc32(0, b"", 0), 0)
        self.assertEqual(lib.proto_crc32(0, b"123456789", 9), 0xCBF43926)
        for size in (1, 2, 15, 16, 510, 4080, 4096, 100003):
            data = rnd.randbytes(size)
            self.assertEqual(lib.proto_crc32(0, data, size), zlib.crc32(data))
            # incremental in odd chunks, like the streaming path
            crc, pos = 0, 0
            while pos < size:
                n = min(rnd.randint(1, 700), size - pos)
                crc = lib.proto_crc32(crc, data[pos:pos + n], n)
                pos += n
            self.assertEqual(crc, zlib.crc32(data))

    def rtc_regs(self, t):
        b = buf(7)
        ok = lib.proto_rtc_encode(t, b)
        return ok, bytes(b)

    def test_rtc_encode_matches_datetime(self):
        rnd = random.Random(2)
        samples = [946684800, 951782400, 951868800, 1_709_164_800, 1_709_251_199, 1_709_251_200, 4102444799,
                   1_000_000_000, 1_790_000_000, 1_735_689_599, 1_735_689_600]
        samples += [rnd.randint(946684800, 4102444799) for _ in range(5000)]
        for t in samples:
            ok, regs = self.rtc_regs(t)
            self.assertTrue(ok, t)
            d = datetime.datetime.fromtimestamp(t, datetime.timezone.utc)
            bcd = lambda v: ((v // 10) << 4) | (v % 10)
            want = bytes([bcd(d.second), bcd(d.minute), bcd(d.hour), bcd(d.day), (d.weekday() + 1) % 7,
                          bcd(d.month), bcd(d.year - 2000)])
            self.assertEqual(regs, want, t)
            back = ctypes.c_uint32()
            self.assertTrue(lib.proto_rtc_decode((ctypes.c_uint8 * 7).from_buffer_copy(regs), ctypes.byref(back)))
            self.assertEqual(back.value, t)

    def test_rtc_range_and_vl(self):
        for t in (0, 946684799, 4102444800, 0xFFFFFFFF):
            ok, _ = self.rtc_regs(t)
            self.assertFalse(ok, t)
        ok, regs = self.rtc_regs(1_700_000_000)
        out = ctypes.c_uint32()
        good = (ctypes.c_uint8 * 7).from_buffer_copy(regs)
        self.assertTrue(lib.proto_rtc_decode(good, ctypes.byref(out)))
        vl = bytearray(regs)
        vl[0] |= 0x80                                    # VL set -> time invalid
        self.assertFalse(lib.proto_rtc_decode((ctypes.c_uint8 * 7).from_buffer_copy(bytes(vl)), ctypes.byref(out)))
        century = bytearray(regs)
        century[5] |= 0x80
        self.assertFalse(lib.proto_rtc_decode((ctypes.c_uint8 * 7).from_buffer_copy(bytes(century)), ctypes.byref(out)))
        for idx, bad in ((0, 0x60), (1, 0x60), (2, 0x24), (3, 0x00), (3, 0x32), (5, 0x13), (5, 0x00), (6, 0xA0), (1, 0x1A)):
            r = bytearray(regs)
            r[idx] = bad
            self.assertFalse(lib.proto_rtc_decode((ctypes.c_uint8 * 7).from_buffer_copy(bytes(r)), ctypes.byref(out)), (idx, bad))
        # 30 February never decodes
        r = bytearray(regs)
        r[3], r[5] = 0x30, 0x02
        self.assertFalse(lib.proto_rtc_decode((ctypes.c_uint8 * 7).from_buffer_copy(bytes(r)), ctypes.byref(out)))
        # all-zero registers after a power loss (VL clear, month 0) are rejected
        self.assertFalse(lib.proto_rtc_decode(buf(7), ctypes.byref(out)))

    def test_policy(self):
        def want(**kw):
            base = dict(store_ready=True, connected=False, force_stop=False, vbus=False, pending_clips=1,
                        window_left_ms=1000, cooldown_left_ms=0)
            base.update(kw)
            return lib.proto_policy_want_ble(ctypes.byref(Policy(**base)))

        self.assertTrue(want())
        self.assertFalse(want(pending_clips=0))                       # nothing to send: no advertising
        self.assertFalse(want(window_left_ms=0))                      # window expired
        self.assertFalse(want(window_left_ms=-5))
        self.assertTrue(want(window_left_ms=0, vbus=True))            # USB: advertise continuously
        self.assertFalse(want(pending_clips=0, vbus=True))
        self.assertFalse(want(vbus=True, cooldown_left_ms=500))       # cool-down after a finished session
        self.assertFalse(want(store_ready=False))
        self.assertFalse(want(force_stop=True))
        self.assertTrue(want(connected=True, pending_clips=0, window_left_ms=0))   # session in progress stays up
        self.assertFalse(want(connected=True, force_stop=True))
        # connected => wanted, even with nothing pending / no window / cool-down / store trouble: only force_stop ends it
        self.assertTrue(want(connected=True, pending_clips=0, window_left_ms=-1000, cooldown_left_ms=5000, vbus=False))
        self.assertTrue(want(connected=True, store_ready=False))
        self.assertTrue(want(connected=True, pending_clips=0, store_ready=False, window_left_ms=0, cooldown_left_ms=1))
        self.assertFalse(want(connected=True, pending_clips=0, force_stop=True))
        # v2: a crown press being recorded brings BLE up although nothing is pending / no window / cool-down is running
        self.assertTrue(want(live=True, pending_clips=0, window_left_ms=0))
        self.assertTrue(want(live=True, pending_clips=0, window_left_ms=-1, cooldown_left_ms=20000))
        self.assertTrue(want(live=True, pending_clips=3, cooldown_left_ms=20000))
        self.assertFalse(want(live=True, store_ready=False))          # the clip log is not open yet: wait for it
        self.assertFalse(want(live=True, force_stop=True))
        self.assertFalse(want(live=False, pending_clips=0, window_left_ms=1000))   # the request lapsed (tap): nothing to send

    def test_live_stream_decisions(self):
        SEND, WAIT, END, DISCARD = 0, 1, 2, 3
        nxt = lib.proto_live_next
        self.assertEqual(nxt(0, 0, True, False), WAIT)                 # clip begun, no audio committed yet
        self.assertEqual(nxt(3840, 0, True, False), SEND)              # catch-up
        self.assertEqual(nxt(3840, 3840, True, False), WAIT)           # caught up, still recording
        self.assertEqual(nxt(3840, 3840, False, True), END)            # final, every byte sent: CLIP_END
        self.assertEqual(nxt(8000, 3840, False, True), SEND)           # final but bytes left: keep sending first
        self.assertEqual(nxt(3840, 3840, False, False), DISCARD)       # writer gave the clip up
        self.assertEqual(nxt(4000, 3840, False, False), DISCARD)       # (even with unsent bytes: the clip is not valid)
        self.assertEqual(nxt(0, 0, False, True), END)                  # committed empty clip
        self.assertEqual(nxt(100, 200, True, False), DISCARD)          # sent more than committed: never happens, never continue
        self.assertEqual(nxt(3841, 3840, True, False), WAIT)           # odd tail is not sent (final length is even)
        self.assertEqual(nxt(3841, 3840, False, True), END)
        ch = lib.proto_live_chunk
        self.assertEqual(ch(10000, 0, 4096), 4096)
        self.assertEqual(ch(10000, 8192, 4096), 1808)
        self.assertEqual(ch(10001, 8192, 4096), 1808)                  # odd committed rounds down
        self.assertEqual(ch(8192, 8192, 4096), 0)
        self.assertEqual(ch(100, 200, 4096), 0)
        for committed, sent, mx in ((5000, 0, 4064), (2, 0, 508), (123456, 1000, 4064)):
            n = ch(committed, sent, mx)
            self.assertEqual(n % 2, 0)
            self.assertLessEqual(n, mx)
            self.assertLessEqual(sent + n, committed)

    def test_ack_scope_is_decided_by_arrival_order(self):
        sc = lib.proto_ack_in_scope
        self.assertFalse(sc(0, 5))                    # CLIP_END never sent: nothing to acknowledge
        self.assertFalse(sc(10, 4))                   # ACK arrived before the CLIP_END was accepted (even if dequeued later)
        self.assertFalse(sc(10, 10))
        self.assertTrue(sc(10, 11))                   # arrived afterwards
        self.assertTrue(sc(0xFFFFFFFE, 3))            # order counter wrap
        self.assertFalse(sc(3, 0xFFFFFFFE))
        # a resend resets the mark: an ACK that belonged to the previous copy no longer counts
        self.assertFalse(sc(0, 11))

    def test_press_during_session_goes_before_backlog(self):
        first = lib.proto_live_first
        self.assertFalse(first(0, 99))                # START not received yet
        self.assertFalse(first(50, 49))               # recorded before START: normal order (backlog first)
        self.assertTrue(first(50, 50))                # begun right after START
        self.assertTrue(first(50, 77))

    def test_release_tail(self):
        tail = lib.proto_release_tail_ms
        self.assertEqual(tail(299, 300, 1000), 0)        # a tap-length hold: discarded at once, no tail
        self.assertEqual(tail(0, 300, 1000), 0)
        self.assertEqual(tail(300, 300, 1000), 1000)     # the minimum counts the HOLD only, not hold + tail
        self.assertEqual(tail(5000, 300, 1000), 1000)
        self.assertEqual(tail(5000, 300, 0), 0)          # tail disabled

    def test_smart_tail_decision(self):
        CONT, SIL, MAX = 0, 1, 2
        MIN, SILENCE, MAXT = 150, 300, 1000
        ms = 1000

        def dec(now, rel, voice):
            return lib.proto_tail_decide(now * ms, rel * ms, voice * ms if voice else 0, MIN, SILENCE, MAXT)

        rel = 10_000
        # silence right at release (last voice long before): stops exactly at TAIL_MIN_MS
        self.assertEqual(dec(rel + 0, rel, rel - 2000), CONT)
        self.assertEqual(dec(rel + 149, rel, rel - 2000), CONT)
        self.assertEqual(dec(rel + 150, rel, rel - 2000), SIL)
        self.assertEqual(dec(rel + 150, rel, 0), SIL)                    # never any voice
        # continuous voice: runs to RELEASE_TAIL_MS and stops there
        for t in range(0, 1000, 20):
            self.assertEqual(dec(rel + t, rel, rel + t - 10), CONT, t)
        self.assertEqual(dec(rel + 1000, rel, rel + 995), MAX)
        self.assertEqual(dec(rel + 5000, rel, rel + 4990), MAX)
        # voice ending 200 ms after the release: stops ~300 ms of silence later = 500 ms after the release
        self.assertEqual(dec(rel + 499, rel, rel + 200), CONT)
        self.assertEqual(dec(rel + 500, rel, rel + 200), SIL)
        # speech right up to the release: waits for the silence window (300 ms), not just the minimum
        self.assertEqual(dec(rel + 150, rel, rel - 10), CONT)
        self.assertEqual(dec(rel + 289, rel, rel - 10), CONT)
        self.assertEqual(dec(rel + 290, rel, rel - 10), SIL)
        # the hard cap wins over ongoing voice, and max < min can never stop before max
        self.assertEqual(dec(rel + 1000, rel, rel + 1000), MAX)
        # tap rule unchanged: a hold under the minimum clip gets no tail at all
        self.assertEqual(lib.proto_release_tail_ms(200, 300, 1000), 0)

    def test_reclaim_policy(self):
        def due(**kw):
            base = dict(idle=True, link_up=False, writer_idle=True, store_ready=True, fail_count=0,
                        pending_clips=0, clips=7, open_clip=False)
            base.update(kw)
            return lib.proto_reclaim_due(*[base[k] for k in ("idle", "link_up", "writer_idle", "store_ready", "fail_count",
                                                              "pending_clips", "clips", "open_clip")])

        self.assertTrue(due())                                   # all acknowledged, nobody connected
        self.assertFalse(due(link_up=True))                      # a session in progress (SET_TIME / INFO / DONE still to come)
        self.assertFalse(due(idle=False))                        # recording
        self.assertFalse(due(writer_idle=False))
        self.assertFalse(due(store_ready=False))
        self.assertFalse(due(fail_count=3))
        self.assertFalse(due(pending_clips=1))
        self.assertFalse(due(clips=0))                           # nothing to reclaim
        self.assertFalse(due(open_clip=True))

    def test_backoff_schedule(self):
        # config.h: 60 s for the first 15 min, 300 s for the next 2 h, then 900 s (until a recording/session resets it)
        P1, R1, R2, P2, R3 = 15 * 60, 60, 300, 2 * 3600, 900

        def period(age):
            return lib.proto_backoff_period_s(age, P1, R1, R2, P2, R3)

        self.assertEqual(period(0), 60)
        self.assertEqual(period(P1 - 1), 60)
        self.assertEqual(period(P1), 300)
        self.assertEqual(period(P1 + P2 - 1), 300)
        self.assertEqual(period(P1 + P2), 900)
        self.assertEqual(period(0xFFFFFFFF), 900)
        # monotonic non-decreasing in age (back-off never speeds up by itself)
        prev = 0
        for age in range(0, P1 + P2 + 5000, 37):
            cur = period(age)
            self.assertGreaterEqual(cur, prev)
            prev = cur

    def test_config_constants_match_test(self):
        # keep the schedule asserted above tied to config.h
        with open(os.path.join(SRC, "config.h")) as f:
            cfg = f.read()
        for name, want in (("ADV_RETRY_S", "60"), ("ADV_RETRY2_S", "(5 * 60)"), ("ADV_RETRY3_S", "(15 * 60)"),
                           ("ADV_BACKOFF1_S", "(15 * 60)"), ("ADV_BACKOFF2_S", "(2 * 60 * 60)")):
            line = [l for l in cfg.splitlines() if l.startswith("#define " + name + " ")]
            self.assertTrue(line, name)
            self.assertEqual(line[0].split(None, 2)[2].split("//")[0].strip(), want, name)


if __name__ == "__main__":
    unittest.main(verbosity=2)
