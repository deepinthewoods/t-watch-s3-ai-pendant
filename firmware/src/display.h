// ST7789 240x240 status display (esp_lcd over SPI2) + LEDC backlight. Only ever shows a black screen with a dot.
// The caller (ui.c) owns the PMU backlight rail ALDO2: it must be on before display_power_on() and is switched off
// after display_power_off().
#pragma once
#include <stdbool.h>
#include "esp_err.h"

typedef enum { DOT_NONE = 0, DOT_GREEN = 1, DOT_RED = 2 } dot_t;

esp_err_t display_power_on(void);     // bus + panel init (~150 ms: SWRESET, sleep-out), clear to black, display on, backlight
void      display_dot(dot_t dot);     // draw the centred dot (DOT_NONE = black); only valid while powered on
void      display_power_off(void);    // backlight off, display off + sleep-in, release SPI + pins
bool      display_is_on(void);
void      display_set_duty(uint32_t duty);   // DEBUG/tuning: backlight level 0..(2^TFT_BL_DUTY_BITS - 1)
uint32_t  display_get_duty(void);
