#!/usr/bin/env python
"""Host-side check of firmware/src/store.c (clip log, generations, ACK bookkeeping) against a fake NOR flash.

store.c is compiled with gcc together with host_test/store_host.c (fake flash where programming can only clear bits,
write-error / torn-write injection, fake NVS, stubbed FreeRTOS). Run: python firmware/host_test/test_store.py
"""
import ctypes
import os
import shutil
import struct
import subprocess
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
SRC = os.path.join(HERE, "..", "src")

ESP_OK = 0
ESP_ERR_INVALID_STATE = 0x103
ESP_ERR_NOT_FOUND = 0x105
UNKNOWN = 0xFFFFFFFF
FLAG_RECOVERED, FLAG_TRUNC, FLAG_GAP, FLAG_XFER = 1, 2, 4, 8
ST_UNINIT, ST_READY, ST_ERROR = 0, 1, 2
ITER_OK, ITER_END, ITER_ERR = 0, 1, 2


def build():
    gcc = shutil.which("gcc")
    if not gcc:
        print("SKIP: gcc not found")
        sys.exit(0)
    out = os.path.join(tempfile.mkdtemp(prefix="storehost_"), "store_host.dll" if os.name == "nt" else "store_host.so")
    subprocess.check_call([gcc, "-std=gnu11", "-Wall", "-Wextra", "-O1", "-shared", "-fPIC", "-I", os.path.join(HERE, "stubs"),
                           "-I", SRC, os.path.join(HERE, "store_host.c"), os.path.join(SRC, "store.c"),
                           os.path.join(SRC, "proto.c"), "-o", out])
    return ctypes.CDLL(out)


lib = build()


class Info(ctypes.Structure):
    _fields_ = [("part_size", ctypes.c_uint32), ("wp", ctypes.c_uint32), ("erased_upto", ctypes.c_uint32),
                ("clips", ctypes.c_uint32), ("data_bytes", ctypes.c_uint32), ("next_seq", ctypes.c_uint32),
                ("pending_clips", ctypes.c_uint32), ("pending_bytes", ctypes.c_uint32), ("generation", ctypes.c_uint32),
                ("state", ctypes.c_int), ("full", ctypes.c_bool), ("open", ctypes.c_bool)]


class Clip(ctypes.Structure):
    _fields_ = [("off", ctypes.c_uint32), ("seq", ctypes.c_uint32), ("rate", ctypes.c_uint32), ("len", ctypes.c_uint32),
                ("flags", ctypes.c_uint32), ("start_unix", ctypes.c_uint32)]


class Live(ctypes.Structure):
    _fields_ = [("epoch", ctypes.c_uint32), ("gen", ctypes.c_uint32), ("seq", ctypes.c_uint32), ("off", ctypes.c_uint32),
                ("rate", ctypes.c_uint32), ("start_unix", ctypes.c_uint32), ("committed", ctypes.c_uint32),
                ("open", ctypes.c_bool), ("committed_ok", ctypes.c_bool)]


u32 = ctypes.c_uint32
lib.store_live_get.argtypes = [ctypes.POINTER(Live)]
lib.store_live_get.restype = ctypes.c_bool
lib.store_live_set_waiter.argtypes = [ctypes.c_void_p]
lib.store_clip_final.argtypes = [u32, u32, u32, ctypes.POINTER(Clip)]
lib.store_read_clip.argtypes = [u32, u32, u32, u32, ctypes.c_void_p, ctypes.c_size_t]
lib.store_open.argtypes = [ctypes.c_bool]
lib.store_clip_begin.argtypes = [u32, ctypes.c_int64]
lib.store_clip_append.argtypes = [ctypes.c_char_p, ctypes.c_size_t]
lib.store_clip_end.argtypes = [u32]
lib.store_mark_transferred.argtypes = [u32, u32, u32]
lib.store_erase.argtypes = [ctypes.c_bool]
lib.store_info.argtypes = [ctypes.POINTER(Info)]
lib.store_iter.argtypes = [ctypes.POINTER(u32), u32, ctypes.POINTER(Clip)]
lib.store_find_seq.argtypes = [u32, ctypes.POINTER(Clip)]
lib.store_pending.argtypes = [ctypes.POINTER(u32), ctypes.POINTER(u32)]
lib.store_pending.restype = ctypes.c_bool
lib.hf_nvs_legacy.argtypes = [u32, u32]
lib.hf_flash_peek.argtypes = [u32, ctypes.c_void_p, u32]
lib.hf_flash_poke.argtypes = [u32, ctypes.c_char_p, u32]
lib.hf_rtc_pending.restype = u32
lib.hf_rtc_valid_after_save.restype = ctypes.c_int
ctypes.c_int.in_dll(lib, "hf_fail_write_countdown")


def var(name):
    return ctypes.c_int.in_dll(lib, name)


def info():
    i = Info()
    lib.store_info(ctypes.byref(i))
    return i


def clips():
    out, cur, end = [], u32(0), info().wp
    while True:
        c = Clip()
        r = lib.store_iter(ctypes.byref(cur), end, ctypes.byref(c))
        if r != ITER_OK:
            return out, r
        out.append(c)


def flash(off, n):
    b = (ctypes.c_uint8 * n)()
    lib.hf_flash_peek(off, b, n)
    return bytes(b)


PCM = struct.pack("<h", 0x1234) * 2000     # 4000 bytes, never the reserved 0xFFFF sample


def make_clip(flags=UNKNOWN, data=PCM, start=UNKNOWN):
    assert lib.store_clip_begin(start, 0) == ESP_OK
    if data:
        assert lib.store_clip_append(data, len(data)) == ESP_OK
    return lib.store_clip_end(flags)


class StoreTests(unittest.TestCase):
    def setUp(self):
        lib.hf_reset()
        self.assertEqual(lib.store_open(False), ESP_OK)

    def reopen(self, trust=False):
        self.assertEqual(lib.store_open(trust), ESP_OK)

    def test_pending_counts_survive_reopen_and_rtc_cache(self):
        for _ in range(3):
            self.assertEqual(make_clip(), ESP_OK)
        i = info()
        self.assertEqual((i.clips, i.pending_clips, i.pending_bytes, i.next_seq), (3, 3, 3 * len(PCM), 4))
        cs, _ = clips()
        self.assertEqual([c.seq for c in cs], [1, 2, 3])
        gen = i.generation
        self.assertEqual(lib.store_mark_transferred(gen, 2, cs[1].off), ESP_OK)
        self.assertEqual(lib.store_mark_transferred(gen, 2, cs[1].off), ESP_OK)          # idempotent
        self.assertEqual(info().pending_clips, 2)
        self.assertEqual(lib.hf_rtc_pending(), 2)                                       # snapshot coherent with the counters
        self.reopen(False)                                                              # recount from flash
        self.assertEqual((info().pending_clips, info().pending_bytes), (2, 2 * len(PCM)))
        self.reopen(True)                                                               # RTC fast path
        self.assertEqual(info().pending_clips, 2)
        c, b = u32(), u32()
        self.assertTrue(lib.store_pending(ctypes.byref(c), ctypes.byref(b)))
        self.assertEqual((c.value, b.value), (2, 2 * len(PCM)))

    def test_ack_requires_matching_generation_seq_and_offset(self):
        make_clip(); make_clip()
        cs, _ = clips()
        gen = info().generation
        before = flash(cs[0].off, 32)
        self.assertEqual(lib.store_mark_transferred(gen, 2, cs[0].off), ESP_ERR_NOT_FOUND)      # right offset, wrong seq
        self.assertEqual(lib.store_mark_transferred(gen + 1, 1, cs[0].off), ESP_ERR_NOT_FOUND)  # wrong generation
        self.assertEqual(lib.store_mark_transferred(gen, 1, cs[0].off + 4), ESP_ERR_NOT_FOUND)  # not a clip start
        self.assertEqual(lib.store_mark_transferred(gen, 1, info().wp), ESP_ERR_NOT_FOUND)      # beyond the committed end
        self.assertEqual(lib.store_mark_transferred(gen, 99, 0x7000), ESP_ERR_NOT_FOUND)
        self.assertEqual(flash(cs[0].off, 32), before)                                          # nothing was written
        self.assertEqual(info().pending_clips, 2)
        self.assertEqual(lib.store_mark_transferred(gen, 1, cs[0].off), ESP_OK)

    def test_stale_ack_after_erase_cannot_mark_a_new_clip(self):
        make_clip()
        cs, _ = clips()
        gen = info().generation
        self.assertEqual(lib.store_erase(True), ESP_ERR_INVALID_STATE)                  # still pending: refused
        self.assertEqual(lib.store_mark_transferred(gen, 1, cs[0].off), ESP_OK)
        self.assertEqual(lib.store_erase(True), ESP_OK)
        make_clip()                                                                     # new clip at the same offset
        new, _ = clips()
        self.assertEqual(new[0].off, cs[0].off)
        self.assertEqual(new[0].seq, 2)                                                 # sequence numbers are not reused
        self.assertEqual(lib.store_mark_transferred(gen, 1, cs[0].off), ESP_ERR_NOT_FOUND)       # old generation
        self.assertEqual(lib.store_mark_transferred(gen + 1, 1, cs[0].off), ESP_ERR_NOT_FOUND)   # old seq, new generation
        self.assertTrue(clips()[0][0].flags & FLAG_XFER)                                # still pending
        self.assertEqual(info().pending_clips, 1)

    def test_ambiguous_ack_write_reconciles_counters_from_flash(self):
        make_clip(); make_clip()
        cs, _ = clips()
        gen = info().generation
        # 0: error and nothing programmed -> still pending
        var("hf_fail_write_countdown").value = var("hf_writes").value
        var("hf_fail_mode").value = 0
        self.assertNotEqual(lib.store_mark_transferred(gen, 1, cs[0].off), ESP_OK)
        var("hf_fail_write_countdown").value = -1
        self.assertEqual((info().pending_clips, lib.hf_rtc_pending()), (2, 2))
        # 1: error reported but the bit was programmed -> counters must follow the flash, not the return code
        var("hf_fail_write_countdown").value = var("hf_writes").value
        var("hf_fail_mode").value = 1
        self.assertNotEqual(lib.store_mark_transferred(gen, 1, cs[0].off), ESP_OK)
        var("hf_fail_write_countdown").value = -1
        self.assertEqual((info().pending_clips, lib.hf_rtc_pending()), (1, 1))
        # retry on the already-cleared bit is a clean no-op (no double decrement)
        self.assertEqual(lib.store_mark_transferred(gen, 1, cs[0].off), ESP_OK)
        self.assertEqual(info().pending_clips, 1)
        # 2: write verify mismatch (corrupted programming) -> recount again matches flash
        var("hf_fail_write_countdown").value = var("hf_writes").value
        var("hf_fail_mode").value = 2
        self.assertNotEqual(lib.store_mark_transferred(gen, 2, cs[1].off), ESP_OK)
        var("hf_fail_write_countdown").value = -1
        cs2, _ = clips()
        want = sum(1 for c in cs2 if c.flags & FLAG_XFER)
        self.assertEqual((info().pending_clips, lib.hf_rtc_pending()), (want, want))
        self.reopen(True)
        self.assertEqual(info().pending_clips, want)

    def test_guarded_erase_vs_wipe_and_atomic_meta(self):
        make_clip(); make_clip()
        gen = info().generation
        self.assertEqual(lib.store_erase(True), ESP_ERR_INVALID_STATE)
        self.assertEqual((info().generation, info().clips), (gen, 2))                   # untouched
        self.assertEqual(lib.store_erase(False), ESP_OK)                                # explicit wipe works
        i = info()
        self.assertEqual((i.generation, i.clips, i.pending_clips, i.wp), (gen + 1, 0, 0, 0))
        self.reopen(False)                                                              # generation + seq base come from ONE record
        self.assertEqual((info().generation, info().next_seq), (gen + 1, 3))
        make_clip()
        self.assertEqual(clips()[0][0].seq, 3)

    def test_legacy_nvs_keys_are_migrated_and_bad_meta_is_an_error(self):
        lib.hf_nvs_legacy(3, 10)
        self.reopen(False)
        self.assertEqual((info().generation, info().next_seq), (3, 10))
        make_clip()
        cs, _ = clips()
        self.assertEqual(cs[0].seq, 10)
        self.assertEqual(lib.store_mark_transferred(3, 10, cs[0].off), ESP_OK)
        self.assertEqual(lib.store_erase(True), ESP_OK)                                 # writes the blob
        self.reopen(False)
        self.assertEqual((info().generation, info().next_seq), (4, 11))
        lib.hf_nvs_corrupt_blob()
        self.assertNotEqual(lib.store_open(False), ESP_OK)                              # no silent fallback to generation 0
        self.assertEqual(info().state, ST_ERROR)

    def test_nvs_init_failure_enters_error_without_erasing(self):
        fresh = build()                                  # a second copy: nvs_ready() caches a successful init per process image
        fresh.hf_reset()
        ctypes.c_int.in_dll(fresh, "hf_nvs_init_result").value = 0x110d    # NO_FREE_PAGES: the old code erased NVS here
        fresh.store_open.argtypes = [ctypes.c_bool]
        self.assertNotEqual(fresh.store_open(False), ESP_OK)
        i = Info()
        fresh.store_info.argtypes = [ctypes.POINTER(Info)]
        fresh.store_info(ctypes.byref(i))
        self.assertEqual(i.state, ST_ERROR)
        # (store.c has no nvs_flash_erase reference at all: this DLL would not have linked otherwise)

    def test_recovery_preserves_already_cleared_flag_bits(self):
        make_clip()
        # second clip: flags are committed, then power fails before the length is programmed
        self.assertEqual(lib.store_clip_begin(UNKNOWN, 0), ESP_OK)
        self.assertEqual(lib.store_clip_append(PCM, len(PCM)), ESP_OK)
        flags = 0xFFFFFFFF & ~(FLAG_TRUNC | FLAG_GAP)
        var("hf_fail_write_countdown").value = var("hf_writes").value + 1               # 2nd header write = the length
        var("hf_fail_mode").value = 0
        self.assertNotEqual(lib.store_clip_end(flags), ESP_OK)
        var("hf_fail_write_countdown").value = -1
        var("hf_0to1_attempts").value = 0
        self.reopen(False)                                                              # must recover, not fall into ERROR
        self.assertEqual(info().state, ST_READY)
        self.assertEqual(var("hf_0to1_attempts").value, 0)                              # never asked NOR to set a cleared bit
        cs, r = clips()
        self.assertEqual(r, ITER_END)
        self.assertEqual(len(cs), 2)
        self.assertEqual(cs[1].len, len(PCM))
        self.assertEqual(cs[1].flags & 0xF, 0xF & ~(FLAG_RECOVERED | FLAG_TRUNC | FLAG_GAP))
        self.assertEqual(info().pending_clips, 2)

    def test_zero_length_clips_are_counted_and_go_through_the_ack_flow(self):
        self.assertEqual(make_clip(data=b""), ESP_OK)
        i = info()
        self.assertEqual((i.clips, i.pending_clips, i.pending_bytes), (1, 1, 0))
        cs, r = clips()
        self.assertEqual((len(cs), cs[0].len), (1, 0))
        self.assertEqual(lib.store_erase(True), ESP_ERR_INVALID_STATE)                  # not silently reclaimable
        self.reopen(False)
        self.assertEqual(info().pending_clips, 1)
        self.assertEqual(lib.store_mark_transferred(info().generation, cs[0].seq, cs[0].off), ESP_OK)
        self.assertEqual(info().pending_clips, 0)
        self.assertEqual(lib.store_erase(True), ESP_OK)

    def test_start_time_is_stamped_by_the_writer_at_commit(self):
        ctypes.c_uint32.in_dll(lib, "g_unix_now").value = 0
        ctypes.c_int64.in_dll(lib, "g_us").value = 1_000_000
        self.assertEqual(lib.store_clip_begin(UNKNOWN, 1_000_000), ESP_OK)              # time base not available yet
        self.assertEqual(lib.store_clip_append(PCM, len(PCM)), ESP_OK)
        ctypes.c_uint32.in_dll(lib, "g_unix_now").value = 1_700_000_100                 # RTC read finished mid-clip
        ctypes.c_int64.in_dll(lib, "g_us").value = 6_000_000                            # 5 s after the first sample
        self.assertEqual(lib.store_clip_end(UNKNOWN), ESP_OK)
        self.assertEqual(clips()[0][0].start_unix, 1_700_000_095)
        # known at begin: kept as written
        self.assertEqual(lib.store_clip_begin(1_700_000_500, 7_000_000), ESP_OK)
        self.assertEqual(lib.store_clip_append(PCM, len(PCM)), ESP_OK)
        self.assertEqual(lib.store_clip_end(UNKNOWN), ESP_OK)
        self.assertEqual(clips()[0][1].start_unix, 1_700_000_500)
        # never known: reported as 0 (unknown)
        ctypes.c_uint32.in_dll(lib, "g_unix_now").value = 0
        make_clip()
        self.assertEqual(clips()[0][2].start_unix, 0)

    def live(self):
        lv = Live()
        got = lib.store_live_get(ctypes.byref(lv))
        return got, lv

    def test_live_view_follows_the_open_clip(self):
        got, lv = self.live()
        self.assertFalse(got)                                                           # nothing begun yet
        lib.store_live_set_waiter(1)                                                    # any non-NULL waiter
        n0 = ctypes.c_int.in_dll(lib, "hf_notifies").value
        self.assertEqual(lib.store_clip_begin(1_700_000_000, 0), ESP_OK)
        got, lv = self.live()
        self.assertTrue(got)
        self.assertEqual((lv.open, lv.committed_ok, lv.committed, lv.seq, lv.off, lv.rate, lv.start_unix, lv.gen),
                         (True, False, 0, 1, 0, 16000, 1_700_000_000, info().generation))
        self.assertGreater(ctypes.c_int.in_dll(lib, "hf_notifies").value, n0)           # the waiter is woken on begin
        n1 = ctypes.c_int.in_dll(lib, "hf_notifies").value
        self.assertEqual(lib.store_clip_append(PCM, len(PCM)), ESP_OK)
        got, lv = self.live()
        self.assertEqual((lv.open, lv.committed), (True, len(PCM)))
        self.assertGreater(ctypes.c_int.in_dll(lib, "hf_notifies").value, n1)           # ... and on every append
        # the committed bytes are readable and equal what was written (header page + PCM, below the published position)
        self.assertEqual(flash(lv.off + 256, lv.committed), PCM)
        self.assertEqual(lib.store_clip_append(PCM, 7), ESP_OK)                         # odd tail: never published
        got, lv = self.live()
        self.assertEqual(lv.committed, len(PCM) + 6)
        self.assertEqual(lib.store_clip_end(UNKNOWN), ESP_OK)
        got, lv = self.live()
        self.assertEqual((lv.open, lv.committed_ok, lv.committed), (False, True, len(PCM) + 6))
        cs, _ = clips()
        self.assertEqual((cs[0].seq, cs[0].len), (lv.seq, lv.committed))                # the closed clip is the one just streamed
        self.assertEqual(info().pending_clips, 1)                                       # published only after the commit counted
        # a second clip bumps the epoch and identity
        e1 = lv.epoch
        self.assertEqual(lib.store_clip_begin(UNKNOWN, 0), ESP_OK)
        got, lv = self.live()
        self.assertEqual((lv.epoch, lv.seq, lv.open, lv.start_unix), (e1 + 1, 2, True, 0))
        lib.store_live_set_waiter(None)

    def test_live_view_reports_a_failed_commit_as_discarded(self):
        self.assertEqual(lib.store_clip_begin(UNKNOWN, 0), ESP_OK)
        self.assertEqual(lib.store_clip_append(PCM, len(PCM)), ESP_OK)
        var("hf_fail_write_countdown").value = var("hf_writes").value                   # the length commit write fails
        var("hf_fail_mode").value = 0
        self.assertNotEqual(lib.store_clip_end(UNKNOWN), ESP_OK)
        var("hf_fail_write_countdown").value = -1
        got, lv = self.live()
        self.assertEqual((lv.open, lv.committed_ok), (False, False))                    # live readers must send ERROR 1
        self.assertEqual(info().pending_clips, 0)
        self.assertEqual(info().state, ST_ERROR)

    def test_live_view_clip_without_data_and_truncation(self):
        self.assertEqual(lib.store_clip_begin(UNKNOWN, 0), ESP_OK)
        self.assertEqual(lib.store_clip_end(UNKNOWN), ESP_OK)
        got, lv = self.live()
        self.assertEqual((lv.open, lv.committed_ok, lv.committed), (False, True, 0))
        # fill the partition: the clip ends normally with its final length (truncated flag), the live view says so
        lib.hf_reset()
        self.assertEqual(lib.store_open(False), ESP_OK)
        self.assertEqual(lib.store_clip_begin(UNKNOWN, 0), ESP_OK)
        big = struct.pack("<h", 0x1234) * 2048
        total = 0
        while True:
            r = lib.store_clip_append(big, len(big))
            got, lv = self.live()
            total += len(big) if r == ESP_OK else 0
            self.assertTrue(lv.open)
            self.assertLessEqual(lv.committed, 64 * 4096 - 256)
            if r != ESP_OK:
                break
        self.assertEqual(lib.store_clip_end(0xFFFFFFFF & ~FLAG_TRUNC), ESP_OK)
        got, lv = self.live()
        self.assertEqual((lv.open, lv.committed_ok), (False, True))
        cs, _ = clips()
        self.assertEqual(cs[0].len, lv.committed)

    def final(self, gen, seq, off):
        c = Clip()
        r = lib.store_clip_final(gen, seq, off, ctypes.byref(c))
        return r, c

    def read_clip(self, gen, seq, off, pcm_off, n):
        b = (ctypes.c_uint8 * max(n, 1))()
        r = lib.store_read_clip(gen, seq, off, pcm_off, b, n)
        return r, bytes(b)[:n]

    def test_superseded_clip_resolves_against_its_final_header(self):
        # A is committed, B begins (the live snapshot now describes B): A must still be resolvable and readable by identity
        make_clip()
        a = clips()[0][0]
        gen = info().generation
        got, lv_a = self.live()
        self.assertEqual(lib.store_clip_begin(UNKNOWN, 0), ESP_OK)
        got, lv_b = self.live()
        self.assertEqual(lv_b.seq, a.seq + 1)
        r, c = self.final(gen, a.seq, a.off)
        self.assertEqual((r, c.len, c.seq), (ESP_OK, len(PCM), a.seq))
        r, data = self.read_clip(gen, a.seq, a.off, 0, len(PCM))
        self.assertEqual((r, data), (ESP_OK, PCM))
        # B is still being recorded
        self.assertEqual(self.final(gen, lv_b.seq, lv_b.off)[0], ESP_ERR_INVALID_STATE)
        # reading B beyond what is programmed is refused, up to it is fine
        self.assertEqual(lib.store_clip_append(PCM, len(PCM)), ESP_OK)
        self.assertEqual(self.read_clip(gen, lv_b.seq, lv_b.off, 0, len(PCM))[0], ESP_OK)
        self.assertEqual(self.read_clip(gen, lv_b.seq, lv_b.off, 0, len(PCM) + 2)[0], 0x104)          # ESP_ERR_INVALID_SIZE
        self.assertEqual(self.read_clip(gen, lv_b.seq, lv_b.off, len(PCM), 2)[0], 0x104)

    def test_failed_commit_never_resolves_as_a_clip(self):
        self.assertEqual(lib.store_clip_begin(UNKNOWN, 0), ESP_OK)
        self.assertEqual(lib.store_clip_append(PCM, len(PCM)), ESP_OK)
        got, lv = self.live()
        var("hf_fail_write_countdown").value = var("hf_writes").value
        var("hf_fail_mode").value = 0
        self.assertNotEqual(lib.store_clip_end(UNKNOWN), ESP_OK)
        var("hf_fail_write_countdown").value = -1
        self.assertEqual(self.final(lv.gen, lv.seq, lv.off)[0], ESP_ERR_NOT_FOUND)      # genuine discard
        self.assertEqual(self.read_clip(lv.gen, lv.seq, lv.off, 0, 100)[0], ESP_ERR_NOT_FOUND)

    def test_erase_invalidates_the_live_view_and_every_identity(self):
        make_clip()
        c = clips()[0][0]
        gen = info().generation
        got, lv = self.live()
        self.assertTrue(lv.committed_ok)
        self.assertEqual(lib.store_mark_transferred(gen, c.seq, c.off), ESP_OK)
        self.assertEqual(lib.store_erase(True), ESP_OK)
        got, lv2 = self.live()
        self.assertEqual((lv2.open, lv2.committed_ok, lv2.committed), (False, False, 0))   # no stale "committed_ok"
        self.assertEqual(lv2.gen, info().generation)
        self.assertNotEqual(lv2.gen, gen)                                                  # holders of the old identity mismatch
        self.assertEqual(self.final(gen, c.seq, c.off)[0], ESP_ERR_NOT_FOUND)
        r, _ = self.read_clip(gen, c.seq, c.off, 0, 100)
        self.assertEqual(r, ESP_ERR_NOT_FOUND)                                             # never FF bytes
        # a new clip reusing the same offset does not satisfy the old identity either
        make_clip()
        self.assertEqual(self.read_clip(gen, c.seq, c.off, 0, 100)[0], ESP_ERR_NOT_FOUND)
        new = clips()[0][0]
        self.assertEqual(new.off, c.off)
        self.assertEqual(self.read_clip(info().generation, c.seq, c.off, 0, 100)[0], ESP_ERR_NOT_FOUND)   # old seq at that offset
        self.assertEqual(self.read_clip(info().generation, new.seq, new.off, 0, len(PCM))[1], PCM)

    def test_find_seq(self):
        make_clip(); make_clip(); make_clip()
        c = Clip()
        self.assertEqual(lib.store_find_seq(2, ctypes.byref(c)), ITER_OK)
        self.assertEqual(c.seq, 2)
        self.assertEqual(lib.store_find_seq(9, ctypes.byref(c)), ITER_END)


if __name__ == "__main__":
    unittest.main(verbosity=2)
