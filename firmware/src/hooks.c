#include "hooks.h"
#include "ui.h"

void hook_buffer_full(bool crown_held)
{
    ui_buffer_full(crown_held);   // red dot + haptic click every HAPTIC_FULL_PERIOD_MS while held; stops at once on release
}
