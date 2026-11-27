#include "pmu.h"
#include "config.h"

#define XPOWERS_CHIP_AXP2101
#include "XPowersLib.h"
#include "driver/i2c_master.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "freertos/semphr.h"
#include "driver/gpio.h"

static XPowersPMU s_pmu;
static i2c_master_bus_handle_t s_bus = NULL;
static SemaphoreHandle_t s_lock = NULL;
static volatile bool s_ready = false;
static const char *s_cfg_fail = "";

struct Lock {
    Lock()  { if (s_lock) xSemaphoreTake(s_lock, portMAX_DELAY); }
    ~Lock() { if (s_lock) xSemaphoreGive(s_lock); }
};

// ---- raw, retried register helpers (caller holds the lock) ----
// No sleeping in here: the lock is never held across a retry delay (the crown IRQ read waits on this lock). Callers
// that want a delay between whole operations release the lock first (see pmu_rail_set / pmu_irq_read).

static bool rd(uint8_t reg, uint8_t *v)
{
    for (int i = 0; i < 3; i++) {
        int r = s_pmu.readRegister(reg);
        if (r >= 0) { *v = (uint8_t)r; return true; }
    }
    return false;
}

static bool wr(uint8_t reg, uint8_t v)
{
    for (int i = 0; i < 3; i++) {
        if (s_pmu.writeRegister(reg, v) == 0) return true;
    }
    return false;
}

// Make (reg & mask) == val, write if needed, read back. Up to 3 attempts.
static bool set_verified(uint8_t reg, uint8_t mask, uint8_t val)
{
    for (int i = 0; i < 3; i++) {
        uint8_t cur;
        if (!rd(reg, &cur)) continue;
        if ((cur & mask) == val) return true;
        if (!wr(reg, (uint8_t)((cur & ~mask) | val))) continue;
        if (rd(reg, &cur) && (cur & mask) == val) return true;
    }
    return false;
}

// AXP2101 enable registers: crown press/release (INTEN2 bits 1,0) and VBUS insert/remove (INTEN2 bits 7,6).
static const uint8_t kIntEn[3] = {0x00, 0xC3, 0x00};

static bool ensure_safe_locked(void)
{
    // Holding the crown must never power the watch off (we use hold-to-talk):
    //   REG22h bit1 = power off on long press, REG10h bit2 = 16 s PWRON shutdown.
    bool a = set_verified(XPOWERS_AXP2101_PWROFF_EN, 0x02, 0x00);
    bool b = set_verified(XPOWERS_AXP2101_COMMON_CONFIG, 0x04, 0x00);
    return a && b;
}

static bool irq_mask_apply_locked(void)
{
    bool ok = true;
    for (int i = 0; i < 3; i++) ok &= set_verified(XPOWERS_AXP2101_INTEN1 + i, 0xFF, kIntEn[i]);
    return ok;
}

extern "C" esp_err_t pmu_init(void)
{
    if (s_ready) return ESP_OK;
    if (!s_lock) s_lock = xSemaphoreCreateMutex();

    if (!s_bus) {
        i2c_master_bus_config_t cfg = {};
        cfg.i2c_port = I2C_NUM_0;
        cfg.sda_io_num = (gpio_num_t)PIN_I2C_SDA;
        cfg.scl_io_num = (gpio_num_t)PIN_I2C_SCL;
        cfg.clk_source = I2C_CLK_SRC_DEFAULT;
        cfg.glitch_ignore_cnt = 7;
        cfg.flags.enable_internal_pullup = true;
        esp_err_t e = i2c_new_master_bus(&cfg, &s_bus);
        if (e != ESP_OK) return e;
    }
    Lock l;
    if (!s_pmu.begin(s_bus, PMU_I2C_ADDR)) return ESP_FAIL;   // reads chip id, disables TS pin measure
    s_ready = true;
    return ESP_OK;
}

extern "C" bool pmu_ready(void) { return s_ready; }
extern "C" const char *pmu_cfg_fail(void) { return s_cfg_fail; }

extern "C" bool pmu_ensure_safe(void)
{
    if (!s_ready) return false;
    Lock l;
    return ensure_safe_locked();
}

extern "C" bool pmu_irq_mask_ok(void)
{
    if (!s_ready) return false;
    Lock l;
    for (int i = 0; i < 3; i++) {
        uint8_t v;
        if (!rd(XPOWERS_AXP2101_INTEN1 + i, &v) || v != kIntEn[i]) return false;
    }
    return true;
}

extern "C" bool pmu_irq_mask_apply(void)
{
    if (!s_ready) return false;
    Lock l;
    return irq_mask_apply_locked();
}

extern "C" bool pmu_config_cold(void)
{
    if (!s_ready) return false;
    Lock l;
    bool ok = true;
    s_cfg_fail = "";
#define CHECK(name, expr) do { if (!(expr)) { ok = false; if (!s_cfg_fail[0]) s_cfg_fail = name; } } while (0)
    // Mirror of LilyGoLib::beginPower() charging safety, minus screen/haptic/GPS/speaker rails.
    s_pmu.setVbusVoltageLimit(XPOWERS_AXP2101_VBUS_VOL_LIM_4V36);
    CHECK("vbus_cur_lim_900ma", s_pmu.setVbusCurrentLimit(XPOWERS_AXP2101_VBUS_CUR_LIM_900MA));
    CHECK("sys_power_down_voltage", s_pmu.setSysPowerDownVoltage(2600));

    // DC1 (ESP32 VDD) is never touched.
    CHECK("aldo1_voltage", s_pmu.setALDO1Voltage(3300));       // RTC VBAT
    CHECK("enable_aldo1", s_pmu.enableALDO1());

    // Phase 1: everything we do not need is off (no screen, touch, radio, GPS, haptic, speaker).
    s_pmu.disableALDO2();              // TFT backlight
    s_pmu.disableALDO3();              // LDO3 -> AVDD: LCD panel + touch (switched on by the ui task only while the dot is shown)
    s_pmu.disableALDO4();              // LoRa radio
    s_pmu.disableBLDO1();              // GPS
    s_pmu.disableDC3();                // GPS (older units)
    s_pmu.disableBLDO2();              // DRV2605 haptic
    s_pmu.disableDLDO1();              // speaker
    s_pmu.disableDC2();
    s_pmu.disableDC4();
    s_pmu.disableDC5();
    s_pmu.disableCPUSLDO();
    s_pmu.disableDLDO2();

    s_pmu.setPowerKeyPressOffTime(XPOWERS_POWEROFF_4S);
    s_pmu.setPowerKeyPressOnTime(XPOWERS_POWERON_128MS);
    CHECK("safe", ensure_safe_locked());

    // Without a battery NTC the TS pin must not be measured, else charging misbehaves.
    s_pmu.disableTSPinMeasure();
    s_pmu.enableBattDetection();
    s_pmu.enableVbusVoltageMeasure();
    s_pmu.enableBattVoltageMeasure();
    s_pmu.enableSystemVoltageMeasure();
    s_pmu.setChargingLedMode(XPOWERS_CHG_LED_OFF);

    // Charging safety: write, then verify each setting by reading it back (retry on mismatch).
    CHECK("iprechg_set", set_verified(XPOWERS_AXP2101_IPRECHG_SET, 0x0F, XPOWERS_AXP2101_PRECHARGE_50MA));
    CHECK("icc_chg_set", set_verified(XPOWERS_AXP2101_ICC_CHG_SET, 0x1F, XPOWERS_AXP2101_CHG_CUR_125MA));
    CHECK("iterm_chg_set_ctrl", set_verified(XPOWERS_AXP2101_ITERM_CHG_SET_CTRL, 0x0F, XPOWERS_AXP2101_CHG_ITERM_25MA));
    CHECK("cv_chg_vol_set", set_verified(XPOWERS_AXP2101_CV_CHG_VOL_SET, 0x07, XPOWERS_AXP2101_CHG_VOL_4V35));
    CHECK("btn_bat_chg_vol_set", set_verified(XPOWERS_AXP2101_BTN_BAT_CHG_VOL_SET, 0x07,
                       (3300 - XPOWERS_AXP2101_BTN_VOL_MIN) / XPOWERS_AXP2101_BTN_VOL_STEPS));
    // REG18h: bit1 = cell (main battery) charger enable, bit2 = button battery charger enable
    CHECK("charge_gauge_wdt_ctrl", set_verified(XPOWERS_AXP2101_CHARGE_GAUGE_WDT_CTRL, 0x06, 0x06));
    // TS pin measurement disabled (REG50h low bits as the library writes them, REG30h bit1 clear)
    CHECK("ts_pin_ctrl", set_verified(XPOWERS_AXP2101_TS_PIN_CTRL, 0x1F, 0x10));
    // REG30h ADC channels: batt (bit0), VBUS (bit2), system (bit3) on, TS (bit1) off
    CHECK("adc_channel_ctrl", set_verified(XPOWERS_AXP2101_ADC_CHANNEL_CTRL, 0x0F, 0x0D));

    // IRQs: only crown press/release and VBUS insert/remove.
    CHECK("irq_mask", irq_mask_apply_locked());

    // Drain what is latched right now (exactly the bits we can read - never a blind clear).
    uint8_t b[3] = {0, 0, 0};
    if (s_pmu.readRegister(XPOWERS_AXP2101_INTSTS1, b, 3) == 0) {
        for (int i = 0; i < 3; i++) if (b[i]) s_pmu.writeRegister(XPOWERS_AXP2101_INTSTS1 + i, b[i]);
    }
#undef CHECK
    return ok;
}

extern "C" uint32_t pmu_irq_read(void)
{
    if (!s_ready) return PMU_IRQ_ERROR;
    for (int i = 0; i < 3; i++) {
        {
            Lock l;                                   // one transaction per lock hold
            uint8_t b[3] = {0, 0, 0};
            if (s_pmu.readRegister(XPOWERS_AXP2101_INTSTS1, b, 3) == 0)
                return ((uint32_t)b[2] << 16) | ((uint32_t)b[1] << 8) | b[0];
        }
        vTaskDelay(1);
    }
    return PMU_IRQ_ERROR;
}

extern "C" bool pmu_irq_clear(uint32_t bits)
{
    if (!s_ready) return false;
    Lock l;
    bool ok = true;
    for (int i = 0; i < 3; i++) {
        uint8_t v = (uint8_t)(bits >> (8 * i));
        if (v) ok &= wr(XPOWERS_AXP2101_INTSTS1 + i, v);   // write-1-to-clear
    }
    return ok;
}

static const struct { uint8_t bit; uint8_t vol_reg; } kRails[] = {
    { 1, XPOWERS_AXP2101_LDO_VOL1_CTRL },   // ALDO2: TFT backlight supply
    { 5, XPOWERS_AXP2101_LDO_VOL5_CTRL },   // BLDO2: DRV2605L haptic driver
    { 2, XPOWERS_AXP2101_LDO_VOL2_CTRL },   // ALDO3: LDO3 -> AVDD, the ST7789 panel supply (and touch)
};
#define RAIL_MV 3300
#define RAIL_VOL_CODE ((RAIL_MV - 500) / 100)   // ALDO/BLDO: 500 mV + 100 mV steps, bits 4:0

extern "C" bool pmu_rail_set(pmu_rail_t rail, bool on)
{
    if (!s_ready || (unsigned)rail >= PMU_RAIL_COUNT) return false;
    uint8_t mask = (uint8_t)(1u << kRails[rail].bit);
    for (int attempt = 0; attempt < 3; attempt++) {
        bool ok;
        {
            Lock l;                                   // short hold: the crown IRQ read can interleave between steps
            ok = on ? set_verified(kRails[rail].vol_reg, 0x1F, RAIL_VOL_CODE) : true;
        }
        if (ok) {
            Lock l;
            ok = set_verified(XPOWERS_AXP2101_LDO_ONOFF_CTRL0, mask, on ? mask : 0);
        }
        if (ok) return true;
        if (pmu_irq_asserted()) return false;         // a crown event is waiting: let the control task have the bus
        vTaskDelay(1);                                // lock released while waiting
    }
    return false;
}

extern "C" bool pmu_dbg_read(uint8_t reg, uint8_t *v) { if (!s_ready) return false; Lock l; return rd(reg, v); }

extern "C" bool pmu_irq_asserted(void) { return gpio_get_level((gpio_num_t)PIN_PMU_INT) == 0; }

extern "C" int pmu_rail_state(pmu_rail_t rail)
{
    if (!s_ready || (unsigned)rail >= PMU_RAIL_COUNT) return -1;
    Lock l;
    uint8_t v;
    if (!rd(XPOWERS_AXP2101_LDO_ONOFF_CTRL0, &v)) return -1;
    return (v >> kRails[rail].bit) & 1;
}

extern "C" i2c_master_bus_handle_t pmu_i2c_bus(void) { return s_bus; }
extern "C" void pmu_bus_lock(void)   { if (s_lock) xSemaphoreTake(s_lock, portMAX_DELAY); }
extern "C" void pmu_bus_unlock(void) { if (s_lock) xSemaphoreGive(s_lock); }

extern "C" pmu_vbus_t pmu_vbus_state(void)
{
    if (!s_ready) return PMU_VBUS_UNKNOWN;
    Lock l;
    uint8_t v;
    if (!rd(XPOWERS_AXP2101_STATUS1, &v)) return PMU_VBUS_UNKNOWN;
    return (v & 0x20) ? PMU_VBUS_PRESENT : PMU_VBUS_ABSENT;   // "VBUS good"
}

extern "C" uint16_t pmu_batt_mv(void)   { if (!s_ready) return 0; Lock l; return s_pmu.getBattVoltage(); }
extern "C" int pmu_batt_pct(void)       { if (!s_ready) return -1; Lock l; return s_pmu.getBatteryPercent(); }
extern "C" bool pmu_charging(void)      { if (!s_ready) return false; Lock l; return s_pmu.isCharging(); }
extern "C" uint16_t pmu_vbus_mv(void)   { if (!s_ready) return 0; Lock l; return s_pmu.getVbusVoltage(); }
extern "C" uint16_t pmu_sys_mv(void)    { if (!s_ready) return 0; Lock l; return s_pmu.getSystemVoltage(); }
