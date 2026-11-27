// Board pins and tunables for the T-Watch S3 push-to-talk recorder (phases 1-3).
#pragma once
#include <stdint.h>

// --- pins (LilyGo utilities.h, USING_TWATCH_S3) ---
#define PIN_I2C_SDA        10
#define PIN_I2C_SCL        11
#define PIN_PMU_INT        21   // AXP2101 IRQ, open drain, active low
#define PIN_MIC_CLK        44
#define PIN_MIC_DATA       47
#define PMU_I2C_ADDR       0x34
#define HAPTIC_I2C_ADDR    0x5A   // DRV2605L (powered by PMU BLDO2)
#define RTC_I2C_ADDR       0x51   // PCF8563 (backup-powered via ALDO1)
#define PIN_TFT_MOSI       13
#define PIN_TFT_SCLK       18
#define PIN_TFT_CS         12
#define PIN_TFT_DC         38
#define PIN_TFT_BL         45     // backlight enable/PWM; the backlight supply is PMU ALDO2

// --- audio ---
#define SAMPLE_RATE_HZ     16000
#define BYTES_PER_SEC      (SAMPLE_RATE_HZ * 2)           // 16-bit mono
#define DMA_FRAME_NUM      256                            // 16 ms per DMA buffer
#define DMA_DESC_NUM       64                             // 64 * 16 ms = 1.024 s of DMA cushion
#define CAPTURE_READ_BYTES (DMA_FRAME_NUM * 2)            // exactly one DMA buffer per read
#define PCM_RING_BYTES     (64 * 1024)                    // 2.0 s between capture and writer
#define MIN_CLIP_MS        300
// Smart release tail: after the crown is released (hold >= MIN_CLIP_MS) recording continues while the user is still speaking.
#define RELEASE_TAIL_MS    1000                           // ... at most this long (0 = no tail at all)
#define TAIL_MIN_MS        150                            // ... at least this long (a trailing consonant is not clipped)
#define TAIL_SILENCE_MS    300                            // ... and stop once there has been this much silence
// Voice activity (capture task, per 16 ms DMA buffer, reads the samples only): ~100 Hz one-pole high-pass, frame RMS,
// slowly adapting noise floor; voice = RMS > max(floor * VAD_FLOOR_MULT, VAD_ABS_MIN) (+ hangover).
#define VAD_SKIP_MS        400                            // ignore the start-up transient (DC step through the high-pass)
#define VAD_SEED_MS        300                            // then seed the floor with the minimum frame RMS of this window
#define VAD_FLOOR_MIN      4
#define VAD_FLOOR_MAX      40
#define VAD_FLOOR_MULT     3                              // ~10 dB above the floor
#define VAD_ABS_MIN        18
#define VAD_HANGOVER_FRAMES 2
#define MIN_CLIP_BYTES     (BYTES_PER_SEC / 1000 * MIN_CLIP_MS)

// --- storage ---
#define SECTOR_SIZE        4096u
#define CLIP_HDR_SIZE      256u                           // one flash page, only first 32 bytes used
#define ERASE_AHEAD_BYTES  (256u * 1024u)                 // keep this much pre-erased in front of the write pointer (4 KB sector erases only)
#define MIN_CLIP_ROOM      (CLIP_HDR_SIZE + MIN_CLIP_BYTES) // below this much free space a new clip cannot start: "buffer full"
#define BLANK_SCAN_LIMIT   (2u * 1024u * 1024u)           // cold-boot blank scan limit

// --- phase 2: status dot + haptic ---
#define FW_VERSION         4
#define TFT_SPI_HZ         40000000
#define LCD_POWER_UP_MS    30                             // after ALDO3 on: AVDD rise + panel power-on reset (R35 4k7 / C64 1 uF)
#define TFT_BL_DUTY_BITS   12                             // LEDC resolution of the backlight PWM (1 kHz): 12 bit so the low end has fine steps
#define TFT_BL_DUTY        128                            // of 4095 (~3 %): the user-tested minimum that is still clearly visible (64 was invisible)
#define TFT_GRAM_W         240                            // ST7789 controller RAM is 240x320
#define TFT_GRAM_H         320
#define TFT_Y_GAP          80                             // rotation 2 (MX|MY) on a 240x240 glass: visible rows start at 320-240
#define TFT_COLOR_BGR      1                              // LilyGo's TFT_eSPI setup drives this panel in BGR order (MADCTL bit3); 0 = RGB
#define DOT_DIAMETER       24
#define UI_OFF_DELAY_MS    3000                           // screen/backlight/rail stay on this long after recording ends
#define UI_OFF_AFTER_ACK_MS 800                           // ... but only this long once the phone has acknowledged the clip
#define UI_BLINK_MS        500                            // after release the dot blinks (500 ms on / 500 ms off) until the clip is acknowledged
#define UI_BLINK_MAX_MS    60000                          // hard cap: the screen is never kept on longer than this waiting for a transfer
#define HAPTIC_EFFECT_CONFIRM 14                          // DRV2605 library effect: Strong Buzz 100%
#define HAPTIC_EFFECT_CAUGHT  7                           // DRV2605 library effect: Soft Bump 100% (a press during the release tail was caught)
#define HAPTIC_EFFECT_FULL    1                           // Strong Click 100%
#define HAPTIC_FULL_PERIOD_MS 400                         // click period while the crown is held with a full buffer
#define HAPTIC_IDLE_OFF_MS    1500                        // haptic rail (BLDO2) off this long after the last effect

// --- phase 3: BLE transfer (advertising / sleep policy) ---
#define BLE_DEVICE_NAME       "TWatchMic"
#define ADV_INTERVAL_MS       100                         // normal advertising interval
#define ADV_FAST_ITVL_MIN_MS  20                          // after a crown press (live streaming): discovery as fast as the spec allows ...
#define ADV_FAST_ITVL_MAX_MS  30
#define ADV_FAST_S            10                          // ... for this long, then ADV_INTERVAL_MS again
#define ADV_BURST_S           60                          // advertise this long after a clip is committed / on a wake with pending clips
#define ADV_RETRY_S           60                          // timer wake period while clips are pending (deep sleep): phase 1 of the back-off
#define ADV_BACKOFF1_S        (15 * 60)                   // phase 1 lasts this long after the last recording / connection ...
#define ADV_RETRY2_S          (5 * 60)                    // ... then phase 2 (timer wake period) ...
#define ADV_BACKOFF2_S        (2 * 60 * 60)               // ... for this long ...
#define ADV_RETRY3_S          (15 * 60)                   // ... then phase 3 (timer wake period) until a recording / session resets it
#define ADV_RETRY_WINDOW_S    4                           // advertising window on a timer wake
#define ADV_RECONNECT_S       15                          // keep advertising this long after a link dropped mid-session ...
#define ADV_RECONNECT_MAX     3                           // ... at most this many times per wake (battery)
#define ADV_COOLDOWN_S        30                          // no advertising for this long after a completed session (pending clips left)
#define BLE_SESSION_IDLE_S    60                          // terminate a connected but silent central after this long
#define BLE_BUSY_FIRST_MS     1000                        // paused for recording: first ERROR(busy) after this long ...
#define BLE_BUSY_PERIOD_MS    4000                        // ... then at least this often (protocol: <= 5 s)
#define BLE_TX_MBUF_RESERVE   10                          // notifications leave this many NimBLE mbuf blocks free (ATT responses / ACK writes need them)
#define BLE_LIVE_WAIT_MS      20                          // live streaming caught up with the writer: wait (task notification) at most this long
#define LIVE_STALL_MS         10000                       // a growing clip whose writer made no progress for this long is given up (ERROR 1)
#define BLE_STOP_WAIT_MS      4000                        // bounded wait for the NimBLE host stop (links terminated, advertising off)
#define BLE_INDEX_MAX         128                         // clips tracked per session (more are picked up as ACKs free slots)

// --- tasks ---
#define PRIO_CAPTURE       20
#define PRIO_CTL           10
#define PRIO_WRITER        6
#define PRIO_CONSOLE       3
#define PRIO_UI            4                              // display / haptic / RTC, core 0
#define PRIO_BLE           5                              // BLE session + streaming, core 0 (NimBLE host/controller are above)
