// Status dot + haptic feedback + RTC bring-up, all in one low-priority task on core 0 (created only after the PDM
// capture is running). The functions below only set flags / send a task notification: they never block and never
// touch I2C/SPI, so they are safe to call from the control task at any time.
#pragma once
#include <stdint.h>
#include <stdbool.h>
#include "display.h"

typedef enum { UI_OFF_DONE = 0, UI_OFF_PENDING = 1, UI_OFF_FAILED = 2 } ui_off_t;

typedef struct {
    bool     task_up;
    bool     display_on;
    bool     haptic_on;
    dot_t    dot_shown;
    ui_off_t off_state;       // DONE = panel, backlight rail (ALDO2) and haptic rail (BLDO2) verified off
    uint32_t buzzes;          // confirm buzzes played
    uint32_t pulses;          // buffer-full pulses played
    int      display_err;     // last esp_err_t from display bring-up (0 = ok)
    int      haptic_err;      // last esp_err_t from haptic bring-up (0 = ok)
} ui_status_t;

void ui_start(void);                     // create the task (call after capture is running)
void ui_recording(bool on);              // true: recording confirmed -> green dot + one buzz; false: recording ended -> dot off
void ui_caught(void);                    // a press during the release tail was caught (continues the same clip): one soft bump, no dot change
void ui_buffer_full(bool crown_held);    // true (repeated while held): red dot + haptic click every HAPTIC_FULL_PERIOD_MS; false: stop at once
void ui_full_notice(void);               // red dot for UI_OFF_DELAY_MS (a clip just ended because the partition filled up)
ui_off_t ui_request_off(void);           // power everything down before deep sleep; call repeatedly until != PENDING
void ui_get_status(ui_status_t *out);
