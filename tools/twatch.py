#!/usr/bin/env python
"""Host tool for the T-Watch S3 push-to-talk recorder firmware (USB-Serial-JTAG console).

  python twatch.py status
  python twatch.py pull  [--out DIR]    # dump every clip -> clip_<seq>.wav (length + CRC-32 verified)
  python twatch.py erase                # guarded: only when every clip has been transferred to the phone
  python twatch.py wipe --yes          # deliberate full wipe (destroys clips the phone has not received)
  python twatch.py sleep [SECONDS]      # force deep sleep (optional timer wake, test only)
  python twatch.py rec [SECONDS] [left|right] [live]   # debug: record as if the crown were held, report peak/rms
                                        # (live: also bring BLE up and stream the clip, like a crown press)
  python twatch.py ble [status|adv [SECONDS]|stop]   # BLE state / force an advertising window / stop BLE
  python twatch.py time [set [UNIX]]    # show the watch RTC; `time set` programs it (default: this PC's UTC time)

Exit status is non-zero on any device `ERR` line, timeout, CRC/length mismatch or serial error.
"""
import argparse
import os
import sys
import time
import wave
import zlib

import serial

DEFAULT_PORT = "COM4"
DEFAULT_OUT = r"F:\_dev\twatch\recordings"

CLIP_FLAGS = ((0, "recovered"), (1, "truncated(full)"), (2, "GAP(audio lost)"), (3, "transferred"))


def open_port(port, timeout=2.0):
    # Set DTR/RTS low before opening so the USB-Serial-JTAG auto-reset logic is not triggered.
    ser = serial.Serial()
    ser.port = port
    ser.baudrate = 115200
    ser.timeout = timeout
    ser.dtr = False
    ser.rts = False
    ser.open()
    time.sleep(0.05)
    ser.reset_input_buffer()
    return ser


def send(ser, cmd):
    ser.reset_input_buffer()
    ser.write(b"\n" + cmd.encode() + b"\n")
    ser.flush()


def read_line(ser, deadline):
    buf = bytearray()
    while time.time() < deadline:
        c = ser.read(1)
        if not c:
            continue
        if c == b"\n":
            return bytes(buf).decode("ascii", "replace").rstrip("\r")
        buf += c
    raise TimeoutError("timeout waiting for line from device (is the firmware awake and VBUS present?)")


def read_until_ok(ser, timeout):
    lines = []
    deadline = time.time() + timeout
    while True:
        line = read_line(ser, deadline)
        if not line:
            continue
        lines.append(line)
        if line.startswith("OK") or line.startswith("ERR"):
            return lines


def cmd_text(args, cmd, timeout=10.0):
    """Run a text command, print the reply, return an exit code (1 when the device answered ERR)."""
    with open_port(args.port) as ser:
        send(ser, cmd)
        lines = read_until_ok(ser, timeout)
    print("\n".join(lines))
    return 1 if any(l.startswith("ERR") for l in lines) else 0


def read_exact(ser, n, deadline):
    buf = bytearray()
    while len(buf) < n:
        chunk = ser.read(min(n - len(buf), 65536))
        if chunk:
            buf += chunk
            deadline = max(deadline, time.time() + 5)
        elif time.time() > deadline:
            raise TimeoutError("timeout while receiving clip data (%d of %d bytes)" % (len(buf), n))
    return bytes(buf)


def read_wav_pcm(path):
    try:
        with wave.open(path, "rb") as w:
            return w.getframerate(), w.readframes(w.getnframes())
    except (wave.Error, EOFError, OSError):
        return None, None


def unique_path(out_dir, seq, rate, pcm):
    """clip_<seq>.wav, never overwriting. Returns (path, already_present)."""
    base = os.path.join(out_dir, "clip_%d" % seq)
    path = base + ".wav"
    n = 0
    while os.path.exists(path):
        old_rate, old_pcm = read_wav_pcm(path)
        if old_rate == rate and old_pcm == pcm:
            return path, True
        n += 1
        path = "%s_%d.wav" % (base, n)
    return path, False


def flag_text(flags):
    names = [name for bit, name in CLIP_FLAGS if not (flags >> bit) & 1]
    return ",".join(names) if names else "-"


def cmd_pull(args):
    os.makedirs(args.out, exist_ok=True)
    count = 0
    with open_port(args.port, timeout=1.0) as ser:
        send(ser, "dump")
        deadline = time.time() + 20
        while True:
            line = read_line(ser, deadline)
            if line == "END":
                break
            if line.startswith("ERR"):
                print(line, file=sys.stderr)
                return 1
            if not line.startswith("CLIP "):
                continue  # stray bytes from a previous command
            try:
                fields = dict(kv.split("=", 1) for kv in line.split()[1:])
                seq, rate, nbytes = int(fields["seq"]), int(fields["rate"]), int(fields["bytes"])
                flags = int(fields.get("flags", "0xffffffff"), 0)
                start = int(fields.get("start", "0"), 0)
                want_crc = int(fields["crc32"], 0)
            except (KeyError, ValueError):
                print("error: malformed header line: %r" % line, file=sys.stderr)
                return 1
            t0 = time.time()
            pcm = read_exact(ser, nbytes, time.time() + 20)
            got_crc = zlib.crc32(pcm) & 0xFFFFFFFF
            if got_crc != want_crc:
                print("error: clip %d CRC mismatch (device 0x%08x, host 0x%08x) - not saved" % (seq, want_crc, got_crc), file=sys.stderr)
                return 1
            path, present = unique_path(args.out, seq, rate, pcm)
            if present:
                print("clip %d: already pulled (identical) -> %s" % (seq, path))
            else:
                with wave.open(path, "wb") as w:
                    w.setnchannels(1)
                    w.setsampwidth(2)
                    w.setframerate(rate)
                    w.writeframes(pcm)
                dt = max(time.time() - t0, 1e-6)
                when = (" start=" + time.strftime("%Y-%m-%d %H:%M:%SZ", time.gmtime(start))) if start else ""
                print("clip %d: %d bytes (%.1f s) crc ok flags=%s%s -> %s  [%.0f KB/s]" %
                      (seq, nbytes, nbytes / (rate * 2), flag_text(flags), when, path, nbytes / 1024 / dt))
            count += 1
            deadline = time.time() + 20
    print("%d clip(s) pulled" % count)
    return 0


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--port", default=DEFAULT_PORT)
    sub = ap.add_subparsers(dest="cmd", required=True)
    sub.add_parser("status")
    p = sub.add_parser("pull")
    p.add_argument("--out", default=DEFAULT_OUT)
    sub.add_parser("erase")
    p = sub.add_parser("wipe")
    p.add_argument("--yes", action="store_true", help="required: confirms destroying ALL clips")
    p = sub.add_parser("ble")
    p.add_argument("args", nargs="*")
    p = sub.add_parser("time")
    p.add_argument("args", nargs="*")
    p = sub.add_parser("sleep")
    p.add_argument("seconds", nargs="?", type=int, default=0)
    p = sub.add_parser("rec")
    p.add_argument("seconds", nargs="?", type=float, default=2.0)
    p.add_argument("opts", nargs="*", help="left | right | live")
    args = ap.parse_args()

    try:
        if args.cmd == "status":
            return cmd_text(args, "status")
        if args.cmd == "pull":
            return cmd_pull(args)
        if args.cmd == "erase":
            return cmd_text(args, "erase", timeout=60)
        if args.cmd == "wipe":
            if not args.yes:
                print("error: wipe destroys ALL clips, including ones not yet transferred; pass --yes to confirm", file=sys.stderr)
                return 2
            return cmd_text(args, "wipe yes", timeout=60)
        if args.cmd == "sleep":
            return cmd_text(args, "sleep %d" % args.seconds if args.seconds else "sleep")
        if args.cmd == "ble":
            return cmd_text(args, ("ble " + " ".join(args.args)).strip(), timeout=10)
        if args.cmd == "time":
            a = list(args.args)
            if a and a[0] == "set" and len(a) == 1:
                a.append(str(int(time.time())))
            return cmd_text(args, ("time " + " ".join(a)).strip())
        if args.cmd == "rec":
            return cmd_text(args, ("rec %g %s" % (args.seconds, " ".join(args.opts))).strip(), timeout=args.seconds + 60)
    except (serial.SerialException, TimeoutError) as e:
        print("error: %s" % e, file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
