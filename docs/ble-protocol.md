# T-Watch Mic — BLE transfer protocol (v1)

Contract between the watch firmware (BLE peripheral, ESP32-S3 / NimBLE) and the Android app (BLE central).
All multi-byte integers are **little-endian**. Audio is raw PCM, 16 kHz, 16-bit signed, mono.

## Roles and discovery

- The watch advertises **only while it has unsent clips** (and for a while after recording / periodically on a
  timer wake — see firmware). Advertising name: `TWatchMic`. The advertisement includes the service UUID below.
- The phone connects, transfers everything, then tells the watch it is done. The watch then erases what was
  acknowledged and goes back to deep sleep.
- Advertising payload (31-byte limit): **advertisement** = flags + complete list of 128-bit service UUIDs
  (the service below); **scan response** = complete local name `TWatchMic`. The app's association filter matches
  on the service UUID (and name when available).

## GATT

Service `8dcf8a23-4cb1-4523-94c2-35ac06a1b961`

| Characteristic | UUID | Properties | Purpose |
|---|---|---|---|
| INFO    | `39a205cb-70be-49f5-826e-e3c58be750f3` | read | Battery + pending summary (read once per transfer) |
| CONTROL | `07db1beb-273b-43a3-a65e-5c04f15d589f` | write (with response), notify | Commands app→watch, events watch→app |
| DATA    | `61917d92-697d-4d9b-9659-f75e2398e12e` | notify | Audio payload |

### INFO (16 bytes, read)

| Offset | Type | Field |
|---|---|---|
| 0 | u8  | protocol_version (= 1; = 2 with live streaming, see v2 section) |
| 1 | u8  | battery_percent (0–100, 255 = unknown) |
| 2 | u16 | battery_mv |
| 4 | u8  | flags: bit0 charging, bit1 usb_power_present, bit2 buffer_full |
| 5 | u8  | reserved (0) |
| 6 | u16 | firmware_version |
| 8 | u32 | pending_bytes (PCM bytes not yet acknowledged) |
| 12 | u32 | pending_clips |

### CONTROL writes (app → watch)

First byte is the opcode.

| Opcode | Name | Payload | Meaning |
|---|---|---|---|
| 0x01 | SET_TIME | u32 unix_seconds (UTC) | Sets the watch RTC. Sent once per session, after ALL_SENT, before DONE. |
| 0x02 | START | — | Begin sending all unacknowledged clips, oldest first. |
| 0x03 | ACK | u32 seq | Clip `seq` received intact and stored on the phone. |
| 0x04 | RESEND | u32 seq | CRC/length mismatch — send clip `seq` again. |
| 0x05 | DONE | — | Phone is finished. Watch may erase acknowledged clips and sleep. |

### CONTROL notifications (watch → app)

| Opcode | Name | Payload |
|---|---|---|
| 0x81 | CLIP_BEGIN | u32 seq, u32 sample_rate, u32 byte_length, u32 start_unix_seconds (0 = unknown) |
| 0x82 | CLIP_END | u32 seq, u32 crc32 (IEEE 802.3 / zlib CRC-32 over the clip's PCM bytes) |
| 0x83 | ALL_SENT | u32 clips_sent_this_session |
| 0x84 | ERROR | u8 code (1 = flash read error, 2 = busy, 3 = bad command) |

### DATA notifications (watch → app)

`u32 offset` (byte offset within the current clip's PCM) followed by PCM bytes: at most `min(ATT_MTU − 7, 508)`,
rounded down to an even count, so the whole value never exceeds 512 bytes (the ATT maximum attribute length;
Android discards larger notifications).
Data notifications only ever belong to the clip announced by the most recent CLIP_BEGIN.

## Session flow

Audio first, housekeeping last (user decision 2026-11-27):

1. App connects, requests MTU 517, LE 2M PHY and high connection priority, enables notifications on CONTROL and DATA.
2. App writes `START` immediately.
3. For each clip: `CLIP_BEGIN` → DATA notifications covering `[0, byte_length)` → `CLIP_END`.
   App checks length + CRC, saves the clip, writes `ACK seq` (or `RESEND seq`).
   The watch may continue with the next clip without waiting for the ACK.
4. Watch sends `ALL_SENT` once every clip it had has been sent. Clips recorded during the session are sent too
   (before ALL_SENT).
5. Once `ALL_SENT` has arrived and no RESEND is outstanding, the app writes `SET_TIME`, then reads `INFO`
   (battery shown on the phone; `protocol_version` checked here), then writes `DONE` and disconnects.
   `SET_TIME` and the INFO read must both come before `DONE`, because `DONE` lets the watch erase and sleep.
   A failed/short INFO read is non-fatal (still send `DONE`). With zero pending clips the flow is just
   START → ALL_SENT(0) → SET_TIME → INFO → DONE.
6. The watch erases only ACKed clips. If the link drops mid-session, unacknowledged clips are simply sent again
   next time — the app must tolerate receiving a `seq` it already has (re-ACK it, don't duplicate it).
   Clip `start_unix_seconds` come from the watch RTC, which is only as accurate as the last `SET_TIME`
   (0 = RTC never set).

## Edge cases (agreed after the app was built)

- **RESEND**: the watch re-sends the clip as a fresh `CLIP_BEGIN` → DATA → `CLIP_END`. It does not send a second
  `ALL_SENT`. The app writes `DONE` once `ALL_SENT` has arrived and no RESEND is outstanding. After 3 RESENDs of the
  same seq the app gives up on it for this session (it stays unacknowledged on the watch and is retried next time).
- DATA outside `[0, byte_length)` fails the clip → RESEND. `byte_length` = 0 → ACK without storing.
  Odd `byte_length` or > 128 MiB → RESEND.
- INFO `protocol_version` ≠ 1 → app logs/flags an incompatible watch and skips showing its battery data, but still
  sends `DONE` (clips already ACKed are safe on the phone).
- `ERROR` code 1 (flash read error) discards the clip in progress on the app side; other codes are logged.
- **Keep-alive while paused**: the app abandons a session after 30 s with no CONTROL/DATA traffic. Whenever the watch
  pauses the transfer (e.g. crown held / recording), it sends `ERROR` code 2 (busy) at least every 5 s until it
  resumes. Any notification counts as progress for the app's timeout.

- **ACK scope** (review fix): the watch accepts `ACK seq` only for a clip whose `CLIP_END` it sent on the current
  connection; anything else is ignored.
- **ALL_SENT cutoff**: clips committed (or being committed) when the watch decides to send `ALL_SENT` are included;
  recordings started after that wait for the next session. After `ALL_SENT` only RESENDs are served.
- **Reclaim without DONE**: once every clip is ACKed the watch may erase on its own when idle, even if the link
  dropped before `DONE` (ACKed clips are already safe on the phone).
- **Duplicates on the phone**: a `seq` the phone already has counts as a duplicate only if length **and** CRC match
  the stored clip; otherwise it is a new recording. Clips are keyed by (watch identity, seq).

## v2: live streaming while recording (user decision 2026-11-27)

Goal: minimise press → transcript latency. The watch still deep-sleeps between uses; on a crown press it records to
flash exactly as before AND brings BLE up straight away (after capture is running — audio start is never delayed),
advertising fast. As soon as the phone connects, the clip being recorded is streamed live.

- INFO `protocol_version` = **2**. The app accepts 1 and 2.
- **Growing clip**: `CLIP_BEGIN` with `byte_length = 0xFFFFFFFF` means "being recorded, length not known yet".
  DATA for it arrives in increasing offset order as audio is committed to flash (catch-up first, then live, typically
  < 0.5 s behind). The clip ends with `CLIP_END(seq, crc32)` once recording has stopped and every byte was sent; the
  final length = highest offset + payload length (the app must check it is even and contiguous from 0).
- Clips that are already complete are sent as in v1 (known `byte_length`).
- Order: complete pending clips oldest first, then the live clip. If a press happens mid-session, the live clip is
  sent as soon as the current clip finishes (no more ERROR-busy pauses for recording; ERROR 2 keep-alive is only used
  if the watch has nothing to send for > 5 s while a session is open).
- `ALL_SENT` is sent only after the live clip (if any) has ended and been sent.
- A growing clip that loses the link mid-way stays pending on the watch. If the central reconnects while the clip is
  still being recorded, the watch **restarts it live**: a new session sends `CLIP_BEGIN` (same `seq`, `0xFFFFFFFF`) again and
  streams from offset 0 (the app discards the earlier partial, as for any interrupted clip). If the recording has ended
  meanwhile, the clip is sent complete (v1 style, known `byte_length`) as usual.
- `RESEND` of a clip that is still recording is remembered and answered after its `CLIP_END` (with the final length).
- Two presses back to back: the first clip is always completed (`CLIP_END`) before the second `CLIP_BEGIN`; `ERROR 1` during
  a growing clip is only sent when the watch failed to commit the clip, the clip vanished (erase-all) or a flash read failed
  - never for a clip that was committed successfully.
- The app may start transcribing a growing clip immediately (live recognizer input); the stored WAV / CRC check
  happens at `CLIP_END` as before, and ACK is only sent after the CRC matches.

### v2 firmware behaviour (implemented in fw_version 4)

- A confirmed crown press requests BLE immediately after capture is running: the watch advertises at 20-30 ms for the
  first ~10 s after the press, then at 100 ms (the normal burst / back-off policy applies once the recording has ended).
- The live clip is streamed after `START` (nothing is sent before it). If `START` arrives before the clip has begun (the
  watch starts the clip after 300 ms of audio; a shorter tap never becomes a clip) the watch sends `ERROR` 2 (busy) at least
  every 4 s and then either streams the clip or, for a tap, goes straight on to `ALL_SENT`. A clip the watch gives up after
  `CLIP_BEGIN` (storage error) is answered with `ERROR` 1 (discard the clip in progress).
- DATA of a growing clip is read from flash only below the writer's committed position (the writer commits in chunks of at
  most 4 KB = 128 ms of audio), so the stream is typically 0.1-0.3 s behind the microphone once caught up.
- Complete older clips are no longer paused while a recording runs.

## Notes

- Recording always has priority on the watch; transfer may pause while the crown is held (see keep-alive above).
- `seq` is a monotonically increasing per-watch clip counter; it does not reset after erase.
