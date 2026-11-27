// Thin C wrapper around XPowersAXP2101 (AXP2101 PMU on the T-Watch S3 I2C bus).
// Every transaction is bounded (50 ms) and retried; configuration is written and read back.
#pragma once
#include <stdint.h>
#include <stdbool.h>
#include "esp_err.h"
#include "driver/i2c_master.h"

#ifdef __cplusplus
extern "C" {
#endif

// AXP2101 IRQ status bits (INTSTS1 | INTSTS2<<8 | INTSTS3<<16), same layout as the XPowersLib enum.
#define PMU_IRQ_PKEY_POSITIVE  (1u << 8)    // crown released
#define PMU_IRQ_PKEY_NEGATIVE  (1u << 9)    // crown pressed
#define PMU_IRQ_VBUS_REMOVE    (1u << 14)
#define PMU_IRQ_VBUS_INSERT    (1u << 15)
#define PMU_IRQ_ENABLED_MASK   (PMU_IRQ_PKEY_POSITIVE | PMU_IRQ_PKEY_NEGATIVE | PMU_IRQ_VBUS_REMOVE | PMU_IRQ_VBUS_INSERT)
#define PMU_IRQ_ERROR          0xFFFFFFFFu

typedef enum { PMU_VBUS_UNKNOWN = 0, PMU_VBUS_PRESENT = 1, PMU_VBUS_ABSENT = 2 } pmu_vbus_t;

esp_err_t pmu_init(void);          // create I2C bus + probe the AXP2101 (fast, no config)
bool pmu_ready(void);
const char *pmu_cfg_fail(void);    // first item that failed verification in pmu_config_cold ("" = none)
bool pmu_config_cold(void);        // full config (charging safety, rails, IRQ mask), verified; true = everything verified
bool pmu_ensure_safe(void);        // verify (and fix) both shutdown-on-long-press bits; true = both clear
bool pmu_irq_mask_ok(void);        // IRQ enable registers read back as expected
bool pmu_irq_mask_apply(void);     // write + verify the IRQ enable registers
uint32_t pmu_irq_read(void);       // one I2C transaction, returns status bits or PMU_IRQ_ERROR
bool pmu_irq_clear(uint32_t bits); // write-1-to-clear exactly these bits (never "all")

// Switched rails used by phase 2 (every change is written and read back; ESP_ERR-free bool API).
typedef enum {
    PMU_RAIL_BACKLIGHT = 0,   /* ALDO2, 3.3 V: LCD_VDD, backlight anode (LEDA) */
    PMU_RAIL_HAPTIC = 1,      /* BLDO2, 3.3 V: DRV2605L */
    PMU_RAIL_LCD = 2,         /* ALDO3, 3.3 V: LDO3 -> AVDD = ST7789 AVDD/IOVDD + panel RST pull-up + touch (schematic p4) */
    PMU_RAIL_COUNT
} pmu_rail_t;
bool pmu_dbg_read(uint8_t reg, uint8_t *v);       // DEBUG: raw register read
bool pmu_rail_set(pmu_rail_t rail, bool on);    // on: voltage verified then enable verified; off: disable verified
int  pmu_rail_state(pmu_rail_t rail);           // 1 on, 0 off, -1 unreadable
bool pmu_irq_asserted(void);                    // PMU IRQ line low: a crown/VBUS event is waiting (peripheral retries back off)

// Shared I2C bus (created by pmu_init) for the DRV2605L haptic driver and the PCF8563 RTC. Hold pmu_bus_lock() around
// every transaction sequence so the PMU driver and the others never interleave; never call pmu_* inside it.
i2c_master_bus_handle_t pmu_i2c_bus(void);
void pmu_bus_lock(void);
void pmu_bus_unlock(void);

pmu_vbus_t pmu_vbus_state(void);   // STATUS1 bit5 "VBUS good"
uint16_t pmu_batt_mv(void);
int pmu_batt_pct(void);
bool pmu_charging(void);
uint16_t pmu_vbus_mv(void);
uint16_t pmu_sys_mv(void);

#ifdef __cplusplus
}
#endif
