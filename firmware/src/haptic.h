// DRV2605L haptic driver (I2C 0x5A on the shared bus, powered by PMU BLDO2), register level.
#pragma once
#include <stdint.h>
#include <stdbool.h>
#include "esp_err.h"

esp_err_t haptic_init(void);              // BLDO2 must be on; exits standby, ERM open-loop, library 1 (LilyGo init)
void      haptic_play(uint8_t effect);    // fire-and-forget library effect (1 = strong click, 14 = strong buzz, ...)
void      haptic_standby(void);           // device standby (before cutting BLDO2); haptic_init() is needed again afterwards
