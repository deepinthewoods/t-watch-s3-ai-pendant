// Control-task API used by the console.
#pragma once
#include <stdint.h>
#include <stdbool.h>
#include "rec.h"

// Force deep sleep as soon as idle (even with VBUS present). timer_s > 0 additionally arms a timer wake
// (test/fail-safe only; the product only wakes on the crown/PMU IRQ).
void app_request_sleep(uint32_t timer_s);

// Debug recording as if the crown were held for `ms`. slot: -1 keep current mic slot, 0 LEFT, 1 RIGHT. live: also request
// BLE like a crown press does (bring-up, fast advertising, live streaming of the clip).
// Blocks (console task) until the clip is finished; false if the recorder is busy or the request failed.
bool app_test_record(uint32_t ms, int slot, bool live, rec_result_t *out);

// Simulated crown for tests (console `dbg press` / `dbg release`): handled by the control loop exactly like the PMU key IRQs.
void app_dbg_crown(bool down);

// Release-tail statistics of the last clip (for `status`).
typedef struct {
    uint32_t tail_ms;               // how long recording continued after the release
    const char *reason;             // "none" (never), "tap", "silence", "max", "buffer_full"
    uint32_t floor, thresh, rms;    // VAD noise floor / voice threshold / last frame RMS at the stop
    uint32_t count;
} app_tail_t;
void app_get_tail(app_tail_t *out);

bool app_pmu_good(void);            // PMU initialised, shutdown bits + IRQ mask verified
bool app_pmu_cfg_ok(void);          // cold-boot charging/rail configuration verified
const char *app_vbus_str(void);     // "present" / "absent" / "unknown"

bool app_vbus_present(void);        // fresh-enough "VBUS good" from the PMU
bool app_recording_active(void);    // crown held / a recording session in flight / a clip still being committed
void app_wake(void);                // wake the control task (state changed elsewhere)
