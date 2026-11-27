// T-Watch S3 push-to-talk recorder (phase 1 recording, phase 2 status dot + haptic, phase 3 BLE transfer).
//
// Wake path (ext1 on the PMU IRQ line, i.e. crown press), in this order:
//   1. static ring/queues + capture task, PDM RX channel started (audio flows into RAM)
//   2. writer task (opens the flash store) - after the PDM is running
//   3. I2C + PMU probe, read + clear exactly the PMU IRQ bits that were read -> was it really a crown press?
//   4. confirm (or cancel) the session; flash writing starts once >= MIN_CLIP_MS is captured
//   5. everything else (ui/ble tasks on core 0 at low priority, verified PMU safety settings, VBUS state, GPIO ISR,
//      USB console). Display, haptic, RTC and BLE are never touched before capture is running.
#include <string.h>
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "driver/gpio.h"
#include "driver/rtc_io.h"
#include "esp_sleep.h"
#include "esp_system.h"
#include "esp_timer.h"
#include "esp_log.h"
#include "config.h"
#include "rtcstate.h"
#include "pmu.h"
#include "proto.h"
#include "rec.h"
#include "store.h"
#include "console.h"
#include "hooks.h"
#include "ui.h"
#include "blexfer.h"
#include "esp_debug_helpers.h"
#include "esp_rom_sys.h"
#include "app.h"

#define PMU_MAX_TRIES 10

wake_timing_t g_cur;
RTC_DATA_ATTR wake_timing_t g_last_crown;
RTC_DATA_ATTR static uint32_t s_boot_count;

static TaskHandle_t s_ctl;
static volatile bool s_rec_active;       // crown held / session in flight (read by the BLE task: recording has priority)
static volatile bool s_force_sleep;
static volatile uint32_t s_force_timer_s;

// PMU state
static bool s_pmu_good;           // ready + shutdown bits verified + IRQ mask verified
static bool s_cfg_ok = true;      // cold-boot configuration verified (true on warm boots)
static bool s_need_cold_cfg;
static int s_pmu_tries;
static int64_t s_pmu_try_t;
static int s_low_streak;

// VBUS: unknown / present / absent, reconciled every second
static pmu_vbus_t s_vbus = PMU_VBUS_UNKNOWN;
static int64_t s_vbus_t;

// crown + sessions
static bool s_key_down;           // last known key state
static bool s_hold_served;        // a session (or the full/error hook) was already handled for this hold
static int64_t s_key_since_us;
static uint32_t s_cur_id;         // session bound to the current hold
static uint32_t s_tail_id;        // session in its release tail (crown up, still recording; s_cur_id stays set)
static int64_t s_tail_start_us;   // when the crown was released (start of the tail)
static app_tail_t s_tail_stats = { .reason = "none" };
static uint32_t s_live_id;        // session that requested BLE live streaming (bx_live_press), 0 = none
static uint32_t s_spec_id;        // speculative session started at wake, not yet confirmed/cancelled
static bool s_is_crown[2];        // indexed by session id & 1
static bool s_need_topup = true;
static bool s_full_hold;          // hook_buffer_full(true) is active for this hold
static int64_t s_off_wait_t;      // when we started waiting for the UI to power down before sleep
static uint32_t s_reclaim_ticket; // auto-reclaim (guarded erase of fully acknowledged clips) in flight
static int64_t s_reclaim_next_us;
static int s_reclaim_fail;

// debug recording (console "rec")
static volatile int s_test_state; // 0 idle, 1 requested, 2 running, 3 done, 4 failed
static uint32_t s_test_ms;
static int s_test_slot;
static bool s_test_live;          // the debug recording also requests BLE, like a crown press
static uint32_t s_test_id;
static int64_t s_test_stop_at_us;
static rec_result_t s_test_res;

static inline int64_t now_us(void) { return esp_timer_get_time(); }

// A confirmed recording session asks for BLE (live streaming): bring-up on core 0 right after capture is running,
// fast advertising, the clip is streamed to the phone while it is being recorded. Only sets flags / timestamps.
static void live_begin(uint32_t id)
{
    s_live_id = id;
    bx_live_press();
}

static void live_stop(uint32_t id)
{
    if (id && id == s_live_id) bx_live_release();
}

static void IRAM_ATTR pmu_isr(void *arg)
{
    BaseType_t woken = pdFALSE;
    vTaskNotifyGiveFromISR(s_ctl, &woken);
    if (woken) portYIELD_FROM_ISR();
}

static void gpio_setup(void)
{
    gpio_config_t io = {
        .pin_bit_mask = 1ULL << PIN_PMU_INT,
        .mode = GPIO_MODE_INPUT,
        .pull_up_en = GPIO_PULLUP_ENABLE,
        .pull_down_en = GPIO_PULLDOWN_DISABLE,
        .intr_type = GPIO_INTR_NEGEDGE,
    };
    gpio_config(&io);
    gpio_install_isr_service(0);
    gpio_isr_handler_add(PIN_PMU_INT, pmu_isr, NULL);
}

static void vbus_refresh(void)
{
    s_vbus = pmu_vbus_state();
    s_vbus_t = now_us();
    if (s_vbus == PMU_VBUS_PRESENT) console_start();
}

// ---------------------------------------------------------------- crown / sessions

static void key_press(void)
{
    s_key_down = true;
    bool cont = s_tail_id && s_tail_id == s_cur_id;      // pressed again inside the release tail: the SAME clip goes on
    if (!cont) s_key_since_us = now_us();                // (the hold time keeps counting from the first press)
    s_hold_served = false;
    if (cont) {
        s_tail_id = 0;
        s_hold_served = true;                            // (no new session for this hold)
        ui_caught();
    }
    s_rec_active = true;                                 // the BLE task pauses its transfer from this moment
    if (s_test_id) { live_stop(s_test_id); rec_session_stop(s_test_id); }   // a real press preempts a debug recording
    if (s_spec_id) {                                     // the wake-time speculative session becomes the real one
        s_cur_id = s_spec_id;
        s_spec_id = 0;
        rec_session_confirm(s_cur_id);
        s_hold_served = true;
        live_begin(s_cur_id);                            // BLE comes up now (bx task, core 0), after capture is running
        ui_recording(true);                              // green dot + one buzz (non-blocking; the ui task starts after capture)
    }
    bx_backoff_reset();                                  // a recording restarts the wake back-off (after the session is confirmed)
}

static void key_release(void)
{
    s_key_down = false;
    if (s_full_hold) { s_full_hold = false; hook_buffer_full(false); }
    if (s_cur_id && !s_tail_id) {
        // A real hold gets a tail (the last word is not clipped); a tap-length hold (< MIN_CLIP_MS) is stopped at once and
        // the writer discards it. Press / release IRQs that were coalesced into one batch land here too.
        uint32_t hold_ms = (uint32_t)((now_us() - s_key_since_us) / 1000);
        uint32_t tail = proto_release_tail_ms(hold_ms, MIN_CLIP_MS, RELEASE_TAIL_MS);
        if (tail) { s_tail_id = s_cur_id; s_tail_start_us = now_us(); }
        else {
            s_tail_stats.tail_ms = 0; s_tail_stats.reason = hold_ms < MIN_CLIP_MS ? "tap" : "none"; s_tail_stats.count++;
            live_stop(s_cur_id); rec_session_stop(s_cur_id); s_cur_id = 0;
        }
    }
    if (s_spec_id) { rec_session_cancel(s_spec_id); s_spec_id = 0; }
}

// Interpret one batch of latched IRQ bits using the previous known key state.
static void handle_irq(uint32_t irq)
{
    bool neg = irq & PMU_IRQ_PKEY_NEGATIVE, pos = irq & PMU_IRQ_PKEY_POSITIVE;
    if (neg && pos) {
        if (s_key_down) { key_release(); key_press(); }   // was down: released and pressed again -> down now
        else if (s_spec_id) { rec_session_cancel(s_spec_id); s_spec_id = 0; }   // was up: a tap
    } else if (pos) {
        key_release();
    } else if (neg) {
        key_press();
    }
    if (irq & (PMU_IRQ_VBUS_INSERT | PMU_IRQ_VBUS_REMOVE)) vbus_refresh();
}

// ---------------------------------------------------------------- PMU bring-up

static bool pmu_bringup(void)
{
    if (!pmu_ready() && pmu_init() != ESP_OK) return false;
    if (s_need_cold_cfg) {
        s_cfg_ok = pmu_config_cold();
        if (s_cfg_ok) s_need_cold_cfg = false;
    }
    bool safe = pmu_ensure_safe();                       // verified every boot/wake
    bool mask = pmu_irq_mask_ok() || pmu_irq_mask_apply();
    return safe && mask;
}

// ---------------------------------------------------------------- sleep

// Returns only if sleeping was not possible (event pending / line stuck low / PMU unreadable).
static void try_deep_sleep(uint32_t timer_s)
{
    bool drained = !pmu_ready();
    for (int i = 0; !drained && i < 6; i++) {
        uint32_t irq = pmu_irq_read();
        if (irq != PMU_IRQ_ERROR) {
            if (irq & PMU_IRQ_ENABLED_MASK) {            // something happened: process it instead of sleeping
                pmu_irq_clear(irq);
                handle_irq(irq);
                return;
            }
            if (irq) pmu_irq_clear(irq);                 // bits we did not ask for: clear exactly what we saw
            if (gpio_get_level(PIN_PMU_INT) == 1) drained = true;
        }
        if (!drained) vTaskDelay(pdMS_TO_TICKS(2));
    }
    if (!drained) return;
    if (gpio_get_level(PIN_PMU_INT) == 0) return;        // would wake instantly

    bool wake_ok = esp_sleep_enable_ext1_wakeup_io(1ULL << PIN_PMU_INT, ESP_EXT1_WAKEUP_ANY_LOW) == ESP_OK;
    wake_ok &= esp_sleep_pd_config(ESP_PD_DOMAIN_RTC_PERIPH, ESP_PD_OPTION_ON) == ESP_OK;
    wake_ok &= rtc_gpio_init(PIN_PMU_INT) == ESP_OK;
    wake_ok &= rtc_gpio_set_direction(PIN_PMU_INT, RTC_GPIO_MODE_INPUT_ONLY) == ESP_OK;
    wake_ok &= rtc_gpio_pulldown_dis(PIN_PMU_INT) == ESP_OK;
    wake_ok &= rtc_gpio_pullup_en(PIN_PMU_INT) == ESP_OK;
    // Never sleep untimed unless both the PMU IRQ setup and the ESP wake source are verified.
    if (timer_s == 0 && (!s_pmu_good || !wake_ok)) timer_s = 30;
    // A timer is the only safety net when the crown path is unverified or clips are pending: if it cannot be armed, do not sleep.
    if (timer_s && esp_sleep_enable_timer_wakeup((uint64_t)timer_s * 1000000ULL) != ESP_OK) return;
    esp_deep_sleep_start();
}

void app_request_sleep(uint32_t timer_s)
{
    s_force_timer_s = timer_s;
    s_force_sleep = true;
    bx_force_stop();                                     // the controller must be down before deep sleep
    if (s_ctl) xTaskNotifyGive(s_ctl);
}

bool app_test_record(uint32_t ms, int slot, bool live, rec_result_t *out)
{
    if (s_test_state != 0) return false;
    s_test_ms = ms;
    s_test_slot = slot;
    s_test_live = live;
    s_test_state = 1;
    xTaskNotifyGive(s_ctl);
    for (uint32_t waited = 0; waited < ms + 15000; waited += 10) {
        vTaskDelay(pdMS_TO_TICKS(10));
        if (s_test_state == 3 || s_test_state == 4) break;
    }
    bool ok = (s_test_state == 3);
    if (ok) *out = s_test_res;
    s_test_state = 0;
    return ok;
}

bool app_vbus_present(void) { return s_vbus == PMU_VBUS_PRESENT; }
bool app_recording_active(void) { return s_rec_active; }
static volatile int s_dbg_crown;     // 1 = simulated press, 2 = simulated release (console)
void app_dbg_crown(bool down) { s_dbg_crown = down ? 1 : 2; if (s_ctl) xTaskNotifyGive(s_ctl); }
void app_get_tail(app_tail_t *o) { *o = s_tail_stats; }
void app_wake(void) { if (s_ctl) xTaskNotifyGive(s_ctl); }

bool app_pmu_good(void) { return s_pmu_good; }
bool app_pmu_cfg_ok(void) { return s_cfg_ok; }
const char *app_vbus_str(void)
{
    return s_vbus == PMU_VBUS_PRESENT ? "present" : s_vbus == PMU_VBUS_ABSENT ? "absent" : "unknown";
}

// ---------------------------------------------------------------- main

void app_main(void)
{
    int64_t t_enter = esp_timer_get_time();
    esp_reset_reason_t rr = esp_reset_reason();
    bool warm = (rr == ESP_RST_DEEPSLEEP);
    uint32_t wake_causes = warm ? esp_sleep_get_wakeup_causes() : 0;    // bitmap of esp_sleep_source_t
    bool crown_wake = (wake_causes & BIT(ESP_SLEEP_WAKEUP_EXT1)) != 0;
    bool known_full = warm && store_rtc_hint_full();     // validated RTC state: only gates the speculative capture

    memset(&g_cur, 0, sizeof g_cur);
    g_cur.t_app_main_us = t_enter;
    g_cur.wake_cause = wake_causes;
    g_cur.reset_reason = (uint32_t)rr;
    g_cur.boot_count = ++s_boot_count;
    g_cur.wake_irq = PMU_IRQ_ERROR;
    s_need_cold_cfg = !warm;
    s_cfg_ok = warm;

    s_ctl = xTaskGetCurrentTaskHandle();
    vTaskPrioritySet(NULL, PRIO_CTL);
    rec_set_notify_task(s_ctl);

    // 1. audio first
    bool rec_ok = (rec_init() == ESP_OK);
    if (rec_ok && crown_wake && !known_full) s_spec_id = rec_session_start();
    if (s_spec_id) s_is_crown[s_spec_id & 1] = true;

    // 2. writer (store open) only after the PDM is running; unwind cleanly if it cannot start
    if (!rec_ok || rec_start_writer(warm) != ESP_OK) {
        rec_abort_all();
        s_spec_id = 0;
    }

    // 3. PMU + IRQ decision
    bool init_ok = false;
    for (int i = 0; i < 3 && !init_ok; i++) {
        init_ok = (pmu_init() == ESP_OK);
        if (!init_ok) vTaskDelay(1);
    }
    uint32_t irq = PMU_IRQ_ERROR;
    if (init_ok && warm) {
        irq = pmu_irq_read();
        if (irq != PMU_IRQ_ERROR && irq) pmu_irq_clear(irq);   // exactly the bits that were read
    }
    g_cur.wake_irq = irq;
    g_cur.t_pmu_us = now_us();

    // 4. decision (key state before wake: up, because we only ever sleep with the crown released)
    if (crown_wake) {
        if (irq != PMU_IRQ_ERROR) handle_irq(irq & ~(PMU_IRQ_VBUS_INSERT | PMU_IRQ_VBUS_REMOVE));
        if (s_spec_id) { rec_session_cancel(s_spec_id); s_spec_id = 0; }   // no (single) press seen: tap, VBUS wake, or PMU unreadable
    }

    // 5. everything else. UI (display/haptic/RTC) and BLE tasks start only now, after capture is running, on core 0 at
    // low priority; they wait for the PMU/I2C bus themselves.
    s_rec_active = s_key_down || s_cur_id || s_spec_id || !rec_sessions_idle();   // BLE only starts under a recording if it was requested (live)
    if (rec_ok) rec_prepare();               // no-op after a crown wake; otherwise the PDM channel + DMA buffers exist before BLE can take the heap
    ui_start();
    bx_start();
    bool timer_wake = warm && !crown_wake && (wake_causes & BIT(ESP_SLEEP_WAKEUP_TIMER));
    bx_request_window(timer_wake ? ADV_RETRY_WINDOW_S : ADV_BURST_S);   // only acted on if clips are pending
    if (init_ok) {
        s_pmu_good = pmu_bringup();
        vbus_refresh();
    }
    s_pmu_try_t = now_us();
    gpio_setup();
    if (warm && !crown_wake && irq != PMU_IRQ_ERROR && irq) handle_irq(irq);   // e.g. a timer wake that also latched a press

    for (;;) {
        bool test_busy = (s_test_state == 1 || s_test_state == 2);
        bool busy = s_key_down || s_cur_id || s_spec_id || test_busy || !rec_sessions_idle();
        s_rec_active = busy;
        ulTaskNotifyTake(pdTRUE, pdMS_TO_TICKS(busy ? 20 : 100));
        int64_t t = now_us();

        if (s_dbg_crown) {                                   // simulated crown (console)
            int dc = s_dbg_crown;
            s_dbg_crown = 0;
            handle_irq(dc == 1 ? PMU_IRQ_PKEY_NEGATIVE : PMU_IRQ_PKEY_POSITIVE);
        }

        // PMU IRQ: edge ISR + level poll. Clear only bits that were actually read.
        if (pmu_ready() && gpio_get_level(PIN_PMU_INT) == 0) {
            uint32_t q = pmu_irq_read();
            if (q != PMU_IRQ_ERROR) {
                if (q) pmu_irq_clear(q);
                if (q & PMU_IRQ_ENABLED_MASK) { s_low_streak = 0; handle_irq(q); }
                else s_low_streak++;
            } else {
                s_low_streak++;
            }
            if (s_low_streak == 25) pmu_irq_mask_apply();        // bounded recovery for a line that stays low
            if (s_low_streak == 50) s_pmu_good = false;          // force a full bring-up below
        } else {
            s_low_streak = 0;
        }

        // finished sessions
        rec_result_t r;
        while (rec_poll_result(&r)) {
            bool crown = s_is_crown[r.id & 1];
            if (r.id == s_cur_id) s_cur_id = 0;
            if (r.id == s_tail_id) {                            // (clip ended by itself, e.g. buffer full, during the tail)
                s_tail_stats.tail_ms = (uint32_t)((now_us() - s_tail_start_us) / 1000); s_tail_stats.reason = "buffer_full"; s_tail_stats.count++;
                s_tail_id = 0;
            }
            if (r.id == s_spec_id) s_spec_id = 0;
            if (r.id == s_live_id) {
                s_live_id = 0;
                if (r.outcome == OUT_RECORDED) bx_track_clip(r.seq);      // the dot blinks until the phone acknowledges it
                bx_live_end(r.outcome == OUT_RECORDED);
            }   // result known: the BLE request lapses (or the clip is pending now)
            if (r.id == s_test_id) {
                s_test_res = r;
                s_test_id = 0;
                s_test_stop_at_us = 0;
                if (s_test_state == 2) s_test_state = 3;
            }
            if (crown && r.outcome != OUT_NONE && r.outcome != OUT_NOT_CROWN) g_last_crown = g_cur;
            s_need_topup = true;
            if (r.outcome == OUT_RECORDED) { bx_backoff_reset(); bx_request_window(ADV_BURST_S); }    // advertise after every committed clip
            if ((r.full_at_end || r.outcome == OUT_FULL) && !s_key_down) ui_full_notice();
        }
        if (!s_key_down && !s_cur_id && !s_spec_id && !(s_test_state == 1 || s_test_state == 2) && rec_sessions_idle())
            ui_recording(false);                                              // dot off (a red full-buffer dot is kept)

        // release tail over: stop exactly as a release did before (the debug `rec` sessions have no tail)
        if (s_tail_id) {
            rec_vad_t v;
            rec_vad_get(&v);
            proto_tail_t d = proto_tail_decide(t, s_tail_start_us, v.last_voice_us, TAIL_MIN_MS, TAIL_SILENCE_MS, RELEASE_TAIL_MS);
            if (d != PROTO_TAIL_CONTINUE) {
                s_tail_stats.tail_ms = (uint32_t)((t - s_tail_start_us) / 1000);
                s_tail_stats.reason = d == PROTO_TAIL_STOP_SILENCE ? "silence" : "max";
                s_tail_stats.floor = v.floor; s_tail_stats.thresh = v.thresh; s_tail_stats.rms = v.rms; s_tail_stats.count++;
                live_stop(s_tail_id);
                rec_session_stop(s_tail_id);
                if (s_cur_id == s_tail_id) s_cur_id = 0;
                s_tail_id = 0;
            }
        }

        // debug recording
        if (s_test_state == 1) {
            if (s_key_down || s_cur_id || s_spec_id || !rec_sessions_idle()) {
                s_test_state = 4;
            } else {
                bool ok = (s_test_slot < 0) || rec_set_mic_slot(s_test_slot == 1) == ESP_OK;
                uint32_t id = ok ? rec_session_start() : 0;
                if (id) {
                    s_is_crown[id & 1] = false;
                    rec_session_confirm(id);
                    if (s_test_live) live_begin(id);
                    ui_recording(true);
                    s_test_id = id;
                    s_test_stop_at_us = t + (int64_t)s_test_ms * 1000;
                    s_test_state = 2;
                } else {
                    s_test_state = 4;
                }
            }
        }
        if (s_test_id && s_test_stop_at_us && t >= s_test_stop_at_us) {   // deadline belongs to this session only
            live_stop(s_test_id);
            rec_session_stop(s_test_id);
            s_test_stop_at_us = 0;
        }

        // crown held without a session: start one as soon as capture is free (level-triggered, release cannot wipe it)
        if (s_key_down && !s_cur_id && !s_spec_id) {
            if (store_is_full()) {
                if (!s_hold_served) g_cur.outcome = OUT_FULL;
                s_hold_served = true;
                s_full_hold = true;
                hook_buffer_full(true);                          // repeated while held: red dot + haptic click every 400 ms
            } else if (!s_hold_served) {
                if (store_state() == STORE_ERROR) {
                    s_hold_served = true;
                } else {
                    uint32_t id = rec_session_start();           // 0 while the previous capture is still draining
                    if (id) {
                        s_is_crown[id & 1] = true;
                        rec_session_confirm(id);
                        live_begin(id);
                        ui_recording(true);
                        s_cur_id = id;
                        s_hold_served = true;
                    }
                }
            }
            if (!s_cur_id && t - s_key_since_us > 20000000) s_key_down = false;   // lost release event: give up
        }

        // PMU / VBUS upkeep
        if (pmu_ready() && t - s_vbus_t > 1000000) vbus_refresh();
        if ((!s_pmu_good || s_need_cold_cfg) && s_pmu_tries < PMU_MAX_TRIES && t - s_pmu_try_t > 1000000) {
            s_pmu_try_t = t;
            s_pmu_tries++;
            s_pmu_good = pmu_bringup();
            if (pmu_ready()) vbus_refresh();
        }

        bool test_idle = !(s_test_state == 1 || s_test_state == 2);
        bool no_session = !s_key_down && !s_cur_id && !s_spec_id && test_idle;
        if (no_session && s_need_topup && rec_writer_idle()) { s_need_topup = false; rec_request_topup(); }

        s_rec_active = !no_session || !rec_sessions_idle();

        // Auto-reclaim: idle, no BLE session, everything acknowledged -> the writer performs the guarded erase. The
        // acknowledged clips are safe on the phone, so a lost link before DONE can never strand a full log.
        if (s_reclaim_ticket) {
            esp_err_t er;
            if (rec_erase_poll(s_reclaim_ticket, &er)) {
                s_reclaim_ticket = 0;
                s_reclaim_next_us = t + 2000000;
                if (er == ESP_OK) { s_need_topup = true; s_reclaim_fail = 0; }
                else if (er != ESP_ERR_INVALID_STATE) s_reclaim_fail++;     // INVALID_STATE = refused (a clip appeared): not a failure
            }
        }
        bool reclaim_due = false;
        if (!s_reclaim_ticket && store_state() == STORE_READY) {
            store_info_t rsi;
            store_info(&rsi);
            // Never while a central is connected / connecting (bx_session_active covers the host-level link too): the phone
            // still needs SET_TIME / INFO / DONE after its last ACK. BLE may stay up; only the link matters.
            reclaim_due = proto_reclaim_due(no_session, bx_session_active(), rec_writer_idle(), true, (uint32_t)s_reclaim_fail,
                                            rsi.pending_clips, rsi.clips, rsi.open);
            if (reclaim_due && t >= s_reclaim_next_us) {
                rec_abort_topup();
                s_reclaim_ticket = rec_request_erase(true);
                if (!s_reclaim_ticket) s_reclaim_next_us = t + 1000000;
            }
        }

        {   // DEBUG hang detector: BLE task made no progress for 15 s -> dump every task's backtrace once
            static uint32_t hb_last; static int64_t hb_t; static bool hb_dumped;
            uint32_t hb = g_bx_heartbeat;
            if (hb != hb_last || hb == 0) { hb_last = hb; hb_t = t; }
            else if (!hb_dumped && t - hb_t > 15000000) {
                hb_dumped = true;
                esp_rom_printf("\n=== BX HANG DETECTED (no progress 15 s) ===\n");
                esp_backtrace_print_all_tasks(24);
                esp_rom_printf("=== END HANG DUMP ===\n");
            }
        }

        bool quiescent = no_session && !s_need_topup && rec_writer_idle() && bx_idle() && !s_reclaim_ticket && !reclaim_due;
        if (quiescent) {
            bool go = false;
            uint32_t timer = 0;
            if (s_force_sleep) {
                go = true;
                timer = s_force_timer_s;
            } else if (!s_pmu_good) {
                if (s_pmu_tries >= PMU_MAX_TRIES) { go = true; timer = 30; }      // never untimed with an unverified PMU
            } else if (s_vbus != PMU_VBUS_PRESENT) {
                vbus_refresh();                                                   // sleep only on a fresh "absent" reading
                go = (s_vbus == PMU_VBUS_ABSENT);
            }
            if (go) {
                ui_off_t u = ui_request_off();           // screen + backlight/haptic rails off and verified, or not at all
                if (u == UI_OFF_PENDING) {
                    if (!s_off_wait_t) s_off_wait_t = t;
                    if (t - s_off_wait_t < 2000000) go = false;                   // wait for the ui task (it wakes us)
                    else u = UI_OFF_FAILED;                                       // ui task unresponsive: treat as unverified
                }
                if (go) {
                    s_off_wait_t = 0;
                    if (u == UI_OFF_FAILED && timer == 0) timer = 30;             // rails not verified off: never untimed
                    uint32_t bt = bx_sleep_timer_s();                             // clips pending: also wake periodically to advertise
                    if (bt && (timer == 0 || bt < timer)) timer = bt;
                    try_deep_sleep(timer);
                }
            } else {
                s_off_wait_t = 0;
            }
        }
    }
}
