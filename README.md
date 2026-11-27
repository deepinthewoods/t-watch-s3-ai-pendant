# T-Watch S3 AI pendant

Push-to-talk voice notes from a LilyGo T-Watch S3, transcribed on an Android phone.

Hold the crown and speak. The watch records 16 kHz / 16-bit audio to flash within a few milliseconds of the
press and wakes Bluetooth LE. When the phone connects, the clip streams to it live while you're still talking. The
Android app transcribes it on-device with Android's built-in speech recognizer and shows the text. Between uses the
watch is in deep sleep.

- **Watch** (`firmware/`): ESP-IDF 6.1 (PlatformIO, `espressif32@8.0.0`), NimBLE.
  - Crown = AXP2101 power key. The PMU's long-press shutdown is disabled, so the crown works as hold-to-talk.
  - Recording starts with the PDM mic about 3 ms after wake. Clips go into an append-only log in a ~13.9 MB raw
    flash partition (about 7.5 minutes of audio), with verified commits and erase generations.
  - Recording keeps going briefly after release (a voice-activity "smart tail") so the last word isn't cut off.
  - The status dot is green while recording, blinks until the phone confirms the clip, and turns red when the
    buffer is full. The haptic motor buzzes on start, and keeps buzzing while the crown is held if the buffer is full.
  - Clips go to the phone over BLE, and live while recording when a phone is in range. A clip is erased only after
    the phone ACKs it.
  - Battery status is sent to the phone during each transfer.
- **Phone** (`android/`): Kotlin + Jetpack Compose, minSdk 33.
  - Pairs through CompanionDeviceManager and reconnects with a pending `autoConnect` link plus device-presence
    wake-ups.
  - Verifies each clip's CRC before saving it.
  - Cleans up the audio (DC/high-pass, startup-transient mute, gain), then transcribes it, live while it streams.
- **Protocol**: [`docs/ble-protocol.md`](docs/ble-protocol.md). This is the contract between watch and app.
- **Tools**: `tools/twatch.py` talks to the watch over the USB console (`status`, `pull` clips as WAV, `ble status`,
  `rec`, `erase`/`wipe`). `tools/piofast.py` runs PlatformIO with a faster package downloader.

## Build & flash

Firmware (watch on USB; it stays awake while USB power is present, so flashing needs no button):

```
cd firmware
python -m platformio run -t upload --upload-port COM4
python ../tools/twatch.py status
python firmware/host_test/test_proto.py && python firmware/host_test/test_store.py   # host tests (needs gcc)
```

App (JDK 17, Android SDK; create `android/local.properties` with `sdk.dir=...`):

```
cd android
./gradlew assembleDebug testDebugUnitTest
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Hardware notes (T-Watch S3)

- The display panel is powered by **ALDO3** (AVDD), not just ALDO2. ALDO2 feeds the backlight anode, and GPIO45 PWM
  switches the backlight.
- PDM mic on CLK 44 / DATA 47 (always-on 3V3). Speech comes in quiet, around −50 dBFS, with a ~−1450 DC offset and a
  startup transient. The phone does the gain and cleanup.
- AXP2101 IRQ on GPIO21 is the ext1 deep-sleep wake source.
