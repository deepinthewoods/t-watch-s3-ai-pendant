// State that lives in RTC memory across deep sleep (wake latency instrumentation + storage fast path).
#pragma once
#include <stdint.h>
#include <stdbool.h>

#define RTC_MAGIC 0x54575332u  // 'TWS2' (layout changed in phase 3: pending counters)

typedef struct {
    uint32_t wake_cause;         // esp_sleep_source_t of this boot (0 = not from deep sleep)
    uint32_t reset_reason;       // esp_reset_reason_t
    uint32_t boot_count;
    uint32_t wake_irq;           // PMU IRQ status read at wake (0xFFFFFFFF = unread/error)
    uint32_t outcome;            // 0 none, 1 recorded, 2 discarded(short/tap), 3 not-crown, 4 full, 5 error
    uint32_t clip_bytes;         // PCM bytes captured in this session
    uint32_t dropped_bytes;      // PCM bytes dropped between capture task and writer (ring overrun)
    uint32_t dma_ovf;            // I2S DMA receive-queue overflows during the session (audio lost)
    uint32_t committed_bytes;    // PCM bytes actually written to flash
    int32_t  peak;               // peak |sample| in this session
    uint32_t rms;                // rms of this session
    int64_t  t_app_main_us;      // esp_timer at app_main entry
    int64_t  t_pdm_us;           // PDM channel enabled
    int64_t  t_first_dma_us;     // first DMA buffer delivered to the capture task
    int64_t  t_pmu_us;           // PMU init + IRQ read/clear finished
    int64_t  t_confirm_us;       // crown press confirmed
    int64_t  t_flash_us;         // first byte of the clip programmed into flash
    int64_t  t_done_us;          // clip finalized
} wake_timing_t;

typedef struct {
    uint32_t magic;
    uint32_t wp;                 // start of next clip (sector aligned)
    uint32_t erased_upto;        // [wp, erased_upto) is known blank
    uint32_t next_seq;
    uint32_t clips;
    uint32_t data_bytes;
    uint32_t dirty;              // set while a clip is open
    uint32_t full;
    uint32_t gen;                // erase generation
    uint32_t state;              // store_state_t at last save (only READY is trusted)
    uint32_t pending_clips;      // committed clips not yet acknowledged by the phone
    uint32_t pending_bytes;      // PCM bytes in those clips
    uint32_t check;
} store_rtc_t;

extern wake_timing_t g_cur;         // this boot
extern wake_timing_t g_last_crown;  // snapshot of the last boot that handled a crown press
extern store_rtc_t   g_store_rtc;
