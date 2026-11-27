// Hooks into the user-interface layer (screen dot, haptics).
#pragma once
#include <stdbool.h>

// Called when the user holds the crown but there is no room left to record, either because the partition was
// already full at press time or because it filled up during the clip. Pulses the DRV2605 haptic motor and shows the
// red dot while `crown_held` stays true; called repeatedly while held, and once with false on release. Called from the
// control task (app_main); non-blocking (the ui task does the I2C/SPI work).
void hook_buffer_full(bool crown_held);
