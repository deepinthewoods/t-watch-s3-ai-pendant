#include "ui.h"
#include "config.h"
#include "app.h"
#include "pmu.h"
#include "haptic.h"
#include "twrtc.h"
#include "blexfer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "esp_timer.h"

static TaskHandle_t s_task;

// requests (written by other tasks, read by the ui task)
static volatile dot_t s_dot_req;
static volatile uint32_t s_dot_expire_ms;      // 0 = no expiry
static volatile uint32_t s_buzz_req, s_caught_req;
static volatile bool s_full_active;
static volatile uint32_t s_full_seen_ms;
static volatile bool s_off_req;
static volatile int s_off_state = UI_OFF_PENDING;   // unknown until the first verified power-down / baseline check

// task state / diagnostics
static bool s_disp_on, s_hap_on;
static dot_t s_shown = DOT_NONE;
static uint32_t s_buzz_done, s_caught_done, s_pulses;
static volatile int s_disp_err, s_hap_err;
static int s_disp_fail, s_hap_fail;
static bool s_hap_rail_on;                    // BLDO2 may be on (enabled, init failed or not yet verified off)
static int s_off_attempts;                   // verified power-down attempts for the current sleep request
static bool s_disp_off_ok, s_hap_off_ok;     // rail verified off at the last power-down (and not switched on since)

static uint32_t now_ms(void) { return (uint32_t)(esp_timer_get_time() / 1000); }
static bool due(uint32_t t) { return (int32_t)(now_ms() - t) >= 0; }
static void poke(void) { if (s_task) xTaskNotifyGive(s_task); }

// ---------------------------------------------------------------- public API (non-blocking)

void ui_recording(bool on)
{
    if (on) {
        s_off_req = false;
        s_off_state = UI_OFF_PENDING;
        s_off_attempts = 0;
        s_dot_expire_ms = 0;
        s_dot_req = DOT_GREEN;
        s_buzz_req++;
        poke();
    } else if (s_dot_req == DOT_GREEN) {        // a full-buffer red dot is not touched by the end of a recording
        s_dot_req = DOT_NONE;
        poke();
    }
}

void ui_caught(void)
{
    s_caught_req++;
    poke();
}

void ui_buffer_full(bool held)
{
    uint32_t t = now_ms();
    if (held) {
        bool was = s_full_active;
        s_off_req = false;
        s_off_state = UI_OFF_PENDING;
        s_off_attempts = 0;
        s_full_seen_ms = t;
        s_full_active = true;
        s_dot_expire_ms = t + 500;              // self-clears if the repeated calls stop (lost release)
        s_dot_req = DOT_RED;
        if (!was) poke();
    } else if (s_full_active) {
        s_full_active = false;
        s_dot_req = DOT_NONE;
        poke();
    }
}

void ui_full_notice(void)
{
    s_off_req = false;
    s_off_state = UI_OFF_PENDING;
    s_off_attempts = 0;
    s_dot_expire_ms = now_ms() + UI_OFF_DELAY_MS;
    s_dot_req = DOT_RED;
    poke();
}

ui_off_t ui_request_off(void)
{
    int st = s_off_state;
    if (st == UI_OFF_DONE) return UI_OFF_DONE;
    if (st == UI_OFF_FAILED) {
        if (s_off_attempts >= 3) return UI_OFF_FAILED;        // bounded recovery used up: the caller sleeps on a timer only
        s_off_state = UI_OFF_PENDING;                         // retry the verified power-down
    }
    s_off_req = true;
    poke();
    return UI_OFF_PENDING;
}

void ui_get_status(ui_status_t *o)
{
    o->task_up = s_task != NULL;
    o->display_on = s_disp_on;
    o->haptic_on = s_hap_on;
    o->dot_shown = s_shown;
    o->off_state = (ui_off_t)s_off_state;
    o->buzzes = s_buzz_done;
    o->pulses = s_pulses;
    o->display_err = s_disp_err;
    o->haptic_err = s_hap_err;
}

// ---------------------------------------------------------------- hardware (ui task only)

static bool haptic_down(void);

static bool haptic_up(void)
{
    if (s_hap_on) return true;
    if (s_hap_fail >= 3) return false;
    s_hap_off_ok = false;
    s_off_state = UI_OFF_PENDING;
    s_hap_rail_on = true;                                     // from here on BLDO2 may be powered: it must be verified off again
    if (!pmu_rail_set(PMU_RAIL_HAPTIC, true)) { s_hap_fail++; s_hap_err = ESP_FAIL; haptic_down(); return false; }
    esp_err_t e = haptic_init();
    if (e != ESP_OK) { vTaskDelay(pdMS_TO_TICKS(5)); e = haptic_init(); }   // the rail may still be ramping
    s_hap_err = e;
    if (e != ESP_OK) { s_hap_fail++; haptic_down(); return false; }       // never leave the rail on after a failed init
    s_hap_on = true;
    return true;
}

static bool haptic_down(void)
{
    if (s_hap_on) haptic_standby();
    s_hap_on = false;
    s_hap_off_ok = pmu_rail_set(PMU_RAIL_HAPTIC, false);
    s_hap_rail_on = !s_hap_off_ok;
    return s_hap_off_ok;
}

static bool display_up(void)
{
    if (s_disp_on) return true;
    if (s_disp_fail >= 3) return false;
    s_disp_off_ok = false;
    s_off_state = UI_OFF_PENDING;
    // ALDO3 powers the panel itself (AVDD/IOVDD, and RST via R35/C64 ~5 ms RC); ALDO2 powers the backlight anode.
    if (!pmu_rail_set(PMU_RAIL_LCD, true) || !pmu_rail_set(PMU_RAIL_BACKLIGHT, true)) {
        s_disp_fail++; s_disp_err = ESP_FAIL;
        pmu_rail_set(PMU_RAIL_BACKLIGHT, false); pmu_rail_set(PMU_RAIL_LCD, false);
        return false;
    }
    vTaskDelay(pdMS_TO_TICKS(LCD_POWER_UP_MS));              // panel power-on reset (RST rises with AVDD through the RC)
    esp_err_t e = display_power_on();
    s_disp_err = e;
    if (e != ESP_OK) { s_disp_fail++; pmu_rail_set(PMU_RAIL_BACKLIGHT, false); pmu_rail_set(PMU_RAIL_LCD, false); return false; }
    s_disp_on = true;
    s_shown = DOT_NONE;
    return true;
}

static bool display_down(void)
{
    if (s_disp_on || display_is_on()) display_power_off();
    s_disp_on = false;
    s_shown = DOT_NONE;
    bool bl = pmu_rail_set(PMU_RAIL_BACKLIGHT, false);
    bool lcd = pmu_rail_set(PMU_RAIL_LCD, false);
    s_disp_off_ok = bl && lcd;
    return s_disp_off_ok;
}

// After an idle power-down: if both rails are verified off the watch may sleep without another round trip.
static void update_off_state(void)
{
    if (!s_disp_on && !s_hap_on && !s_hap_rail_on && s_disp_off_ok && s_hap_off_ok && s_off_state == UI_OFF_PENDING) {
        s_off_state = UI_OFF_DONE;
        app_wake();
    }
}

// Everything off, both PMU rails read back as off. Returns true only when verified.
static bool power_down_all(void)
{
    bool a = display_down();
    bool b = haptic_down();
    return a && b;
}

static void ui_task(void *arg)
{
    while (!pmu_ready()) ulTaskNotifyTake(pdTRUE, pdMS_TO_TICKS(5));      // I2C bus comes up after the capture decision

    // Per wake: buzz/dot first (fastest feedback), then the RTC time base (a clip header wants it ~300 ms into a
    // recording), then one verified "rails are off" baseline unless a request is already pending (then the rails are
    // switched on below and verified off before sleep).
    bool rtc_done = false, first = true;
    int rtc_tries = 0;
    bool baseline = false;
    uint32_t last_haptic_ms = 0, last_pulse_ms = 0, linger_until_ms = 0;
    bool lingering = false;
    int blink = 0;                                     // 0 none, 1 blinking (waiting for the phone), 2 gave up (cap)
    uint32_t blink_t0 = 0, blink_phase_ms = 0;
    bool blink_on = false;

    for (;;) {
        bool active = s_disp_on || s_hap_on || s_hap_rail_on || s_full_active || s_dot_req != DOT_NONE || s_buzz_done != s_buzz_req || s_caught_done != s_caught_req;
        if (!first) ulTaskNotifyTake(pdTRUE, pdMS_TO_TICKS(active ? 20 : 250));
        first = false;
        uint32_t t = now_ms();

        if (!baseline && s_dot_req == DOT_NONE && s_buzz_done == s_buzz_req && !s_full_active) {
            baseline = true;
            if (s_off_state == UI_OFF_PENDING) {
                bool ok = power_down_all();
                s_off_state = ok ? UI_OFF_DONE : UI_OFF_FAILED;
                app_wake();
            }
        }

        if (s_off_req) {                                   // about to sleep: everything off now, verified
            bool ok = power_down_all();
            s_off_state = ok ? UI_OFF_DONE : UI_OFF_FAILED;
            if (ok) s_off_attempts = 0; else s_off_attempts++;
            s_off_req = false;
            lingering = false;
            baseline = true;
            app_wake();
            continue;
        }

        // one short buzz per confirmed recording (before the screen: it is the fastest feedback)
        if (s_buzz_done != s_buzz_req) {
            s_buzz_done = s_buzz_req;
            if (haptic_up()) { haptic_play(HAPTIC_EFFECT_CONFIRM); last_haptic_ms = t; }
        }

        if (s_caught_done != s_caught_req) {               // tail press caught: a subtle bump
            s_caught_done = s_caught_req;
            if (haptic_up()) { haptic_play(HAPTIC_EFFECT_CAUGHT); last_haptic_ms = t; }
        }

        // buffer full with the crown held: strong click every HAPTIC_FULL_PERIOD_MS, gone within ~200 ms of release
        bool full = s_full_active && (int32_t)(t - s_full_seen_ms) < 200;
        if (full && (last_pulse_ms == 0 || (int32_t)(t - last_pulse_ms) >= HAPTIC_FULL_PERIOD_MS)) {
            if (haptic_up()) { haptic_play(HAPTIC_EFFECT_FULL); last_haptic_ms = t; last_pulse_ms = t; s_pulses++; }
        }
        if (!full) last_pulse_ms = 0;

        // dot expiry (full-buffer red notice / lost release)
        if (s_dot_req != DOT_NONE && s_dot_expire_ms && due(s_dot_expire_ms)) {
            s_dot_req = DOT_NONE;
            s_full_active = false;
        }

        if (!rtc_done) {
            rtc_done = twrtc_init() == ESP_OK || ++rtc_tries >= 5;
            if (rtc_tries && !rtc_done) vTaskDelay(pdMS_TO_TICKS(10));
        }

        dot_t want = s_dot_req;
        if (want != DOT_NONE) {
            lingering = false;
            blink = 0;                                      // recording / red notice has priority: solid
            if (display_up() && s_shown != want) { display_dot(want); s_shown = want; }
        } else if (s_disp_on) {
            // After the recording: blink the green dot until the phone has the clip (the panel stays initialised, only the
            // dot is redrawn). Stops when the clip is acknowledged, the transfer cannot happen any more (BLE down / window
            // over / stopped) or after UI_BLINK_MAX_MS. State comes from blexfer through plain volatile flags.
            bool waiting = bx_transfer_waiting();
            if (blink == 0 && waiting) { blink = 1; blink_t0 = blink_phase_ms = t; blink_on = true; display_dot(DOT_GREEN); s_shown = DOT_GREEN; }
            else if (blink == 1 && (!waiting || (int32_t)(t - blink_t0) >= UI_BLINK_MAX_MS)) blink = waiting ? 2 : 0;
            else if (blink == 2 && !waiting) blink = 0;
            if (blink == 1) {
                lingering = false;
                if ((int32_t)(t - blink_phase_ms) >= UI_BLINK_MS) {
                    blink_phase_ms = t;
                    blink_on = !blink_on;
                    display_dot(blink_on ? DOT_GREEN : DOT_NONE);
                    s_shown = blink_on ? DOT_GREEN : DOT_NONE;
                }
            } else {
            if (s_shown != DOT_NONE) {                      // recording ended: clear the dot, keep the panel for a while
                display_dot(DOT_NONE);
                s_shown = DOT_NONE;
            }
            if (!lingering) {
                lingering = true;
                linger_until_ms = t + (bx_transfer_acked() ? UI_OFF_AFTER_ACK_MS : UI_OFF_DELAY_MS);
            } else if (due(linger_until_ms)) {
                display_down();
                lingering = false;
                blink = 0;
                s_disp_fail = 0;
                update_off_state();
            }
            }
        } else {
            blink = 0;
            s_disp_fail = 0;
        }

        if ((s_hap_on || s_hap_rail_on) && !full && s_buzz_done == s_buzz_req && s_caught_done == s_caught_req && (int32_t)(t - last_haptic_ms) > HAPTIC_IDLE_OFF_MS) {
            haptic_down();
            s_hap_fail = 0;
            update_off_state();
        }
    }
}

void ui_start(void)
{
    if (s_task) return;
    xTaskCreatePinnedToCore(ui_task, "ui", 4096, NULL, PRIO_UI, &s_task, 0);
}
