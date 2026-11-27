#include "twrtc.h"
#include "config.h"
#include "pmu.h"
#include "proto.h"
#include <string.h>
#include "driver/i2c_master.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "esp_timer.h"

// PCF8563 registers
#define REG_CTRL1   0x00   // bit7 TEST1, bit5 STOP, bit3 TESTC
#define REG_SEC     0x02   // bit7 VL, then 7 time registers up to REG_YEAR
#define REG_CLKOUT  0x0D   // bit7 FE (CLKOUT enable)

static i2c_master_dev_handle_t s_dev;
static portMUX_TYPE s_mux = portMUX_INITIALIZER_UNLOCKED;
static uint32_t s_base_unix;
static int64_t s_base_us;
static volatile bool s_valid, s_vl, s_clk_off, s_present;
static bool s_inited;
static volatile uint32_t s_sets;

// One bus transaction per lock hold; the retry delay happens with the lock released, and a pending PMU interrupt
// (crown) cancels the retries: crown handling always wins over this peripheral.
static esp_err_t rd(uint8_t reg, uint8_t *buf, size_t n)
{
    esp_err_t e = ESP_FAIL;
    for (int i = 0; i < 3; i++) {
        pmu_bus_lock();
        e = i2c_master_transmit_receive(s_dev, &reg, 1, buf, n, 20);
        pmu_bus_unlock();
        if (e == ESP_OK || pmu_irq_asserted()) break;
        vTaskDelay(1);
    }
    return e;
}

static esp_err_t wr(uint8_t reg, const uint8_t *buf, size_t n)
{
    uint8_t tmp[8];
    if (n > sizeof tmp - 1) return ESP_ERR_INVALID_SIZE;
    tmp[0] = reg;
    memcpy(tmp + 1, buf, n);
    esp_err_t e = ESP_FAIL;
    for (int i = 0; i < 3; i++) {
        pmu_bus_lock();
        e = i2c_master_transmit(s_dev, tmp, n + 1, 20);
        pmu_bus_unlock();
        if (e == ESP_OK || pmu_irq_asserted()) break;
        vTaskDelay(1);
    }
    return e;
}

static void rebase(uint32_t unix_s, int64_t at_us)
{
    portENTER_CRITICAL(&s_mux);
    s_base_unix = unix_s;
    s_base_us = at_us;
    s_valid = true;
    portEXIT_CRITICAL(&s_mux);
    // (an open clip without a start time is stamped by the writer at commit; nothing touches flash from here)
}

esp_err_t twrtc_init(void)
{
    if (s_inited) return ESP_OK;
    if (!s_dev) {
        i2c_master_bus_handle_t bus = pmu_i2c_bus();
        if (!bus) return ESP_ERR_INVALID_STATE;
        i2c_device_config_t dc = {
            .dev_addr_length = I2C_ADDR_BIT_LEN_7,
            .device_address = RTC_I2C_ADDR,
            .scl_speed_hz = 400000,
        };
        i2c_master_dev_handle_t dev;
        esp_err_t e = i2c_master_bus_add_device(bus, &dc, &dev);
        if (e != ESP_OK) return e;
        s_dev = dev;
    }

    uint8_t c1;
    esp_err_t e = rd(REG_CTRL1, &c1, 1);
    if (e != ESP_OK) { s_present = false; return e; }          // I/O failure: retryable
    s_present = true;
    if (c1 & 0xA8) {                                    // STOP / TEST bits must be clear for a running clock
        uint8_t v = c1 & (uint8_t)~0xA8;
        wr(REG_CTRL1, &v, 1);
    }

    // CLKOUT off (saves backup current): FE = 0, verified.
    uint8_t co = 0xFF;
    e = rd(REG_CLKOUT, &co, 1);
    if (e != ESP_OK) return e;
    if (co & 0x80) {
        uint8_t v = co & (uint8_t)~0x80;
        wr(REG_CLKOUT, &v, 1);
        e = rd(REG_CLKOUT, &co, 1);
        if (e != ESP_OK) return e;
    }
    s_clk_off = !(co & 0x80);

    uint8_t regs[7];
    int64_t t = esp_timer_get_time();
    e = rd(REG_SEC, regs, sizeof regs);
    if (e != ESP_OK) return e;                          // a failed read is not "VL set": the caller retries
    s_vl = (regs[0] & 0x80) != 0;
    uint32_t u;
    if (proto_rtc_decode(regs, &u)) rebase(u, t);       // VL set / invalid fields: time stays unknown until SET_TIME
    s_inited = true;
    return ESP_OK;
}

bool twrtc_present(void) { return s_present; }

uint32_t twrtc_unix_now(void)
{
    if (!s_valid) return 0;
    int64_t now = esp_timer_get_time();
    portENTER_CRITICAL(&s_mux);
    uint32_t u = s_base_unix + (uint32_t)((now - s_base_us) / 1000000);
    portEXIT_CRITICAL(&s_mux);
    return u;
}

esp_err_t twrtc_set_unix(uint32_t unix_s)
{
    if (!s_dev) return ESP_ERR_INVALID_STATE;
    uint8_t regs[7];
    if (!proto_rtc_encode(unix_s, regs)) return ESP_ERR_INVALID_ARG;
    int64_t t = esp_timer_get_time();
    esp_err_t e = wr(REG_SEC, regs, sizeof regs);       // VL = 0 in regs[0]: writing seconds clears VL
    if (e != ESP_OK) return e;
    uint8_t back[7];
    e = rd(REG_SEC, back, sizeof back);
    if (e != ESP_OK) return e;
    uint32_t u;
    if (!proto_rtc_decode(back, &u) || u < unix_s || u > unix_s + 2) return ESP_ERR_INVALID_CRC;   // verified
    uint8_t c1;
    if (rd(REG_CTRL1, &c1, 1) == ESP_OK && (c1 & 0xA8)) { c1 &= (uint8_t)~0xA8; wr(REG_CTRL1, &c1, 1); }
    s_vl = false;
    s_sets++;
    rebase(unix_s, t);
    return ESP_OK;
}

void twrtc_get_status(twrtc_status_t *o)
{
    o->present = s_present;
    o->valid = s_valid;
    o->vl = s_vl;
    o->clkout_off = s_clk_off;
    o->unix_now = twrtc_unix_now();
    o->sets = s_sets;
}
