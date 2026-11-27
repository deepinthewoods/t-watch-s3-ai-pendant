// PCF8563 real-time clock (I2C 0x51, backup-powered through PMU ALDO1) + the system time base derived from it.
//
// The RTC is read once per wake (never on the audio start path) and the time then advances with esp_timer, so a
// clip's start time needs no I2C transaction. SET_TIME (BLE) programs the RTC, clears VL and re-bases.
#pragma once
#include <stdint.h>
#include <stdbool.h>
#include "esp_err.h"

typedef struct twrtc_status_s {
    bool     present;      // device answered on the bus
    bool     valid;        // time base valid (RTC read with VL clear, or SET_TIME done)
    bool     vl;           // VL (voltage low) seen at the last RTC read: the stored time was not trustworthy
    bool     clkout_off;   // CLKOUT verified disabled
    uint32_t unix_now;     // 0 if unknown
    uint32_t sets;         // SET_TIME count since boot
} twrtc_status_t;

esp_err_t twrtc_init(void);                 // needs the I2C bus (pmu_init). Idempotent; ESP_OK once the device is usable.
bool      twrtc_present(void);
uint32_t  twrtc_unix_now(void);             // seconds since 1970 UTC from the time base, 0 = unknown (never set / VL)
esp_err_t twrtc_set_unix(uint32_t unix_s);  // program the RTC (clears VL), read back, re-base
void      twrtc_get_status(twrtc_status_t *out);
