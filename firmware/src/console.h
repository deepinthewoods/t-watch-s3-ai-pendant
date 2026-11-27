// Line-command console on the USB-Serial-JTAG peripheral (only useful while VBUS is present).
#pragma once

// Installs the USB-Serial-JTAG driver and starts the console task. Idempotent. Silences ESP_LOG so that
// text/binary protocol output never interleaves with log lines.
void console_start(void);
