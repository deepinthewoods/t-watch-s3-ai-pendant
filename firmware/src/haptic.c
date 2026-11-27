#include "haptic.h"
#include "config.h"
#include "pmu.h"
#include "driver/i2c_master.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"

// DRV2605L registers
#define R_STATUS    0x00
#define R_MODE      0x01   // bit6 STANDBY, bits2:0 mode (0 = internal trigger)
#define R_RTP       0x02
#define R_LIBRARY   0x03   // bits2:0 library select (1 = ERM library A)
#define R_WAVESEQ1  0x04
#define R_WAVESEQ2  0x05
#define R_GO        0x0C
#define R_FEEDBACK  0x1A   // bit7 N_ERM_LRA: 0 = ERM
#define R_CONTROL3  0x1D   // bit5 ERM_OPEN_LOOP

static i2c_master_dev_handle_t s_dev;

// One transaction per lock hold, retry delay with the lock released, retries cancelled while a PMU interrupt
// (crown) is pending: the control task always gets the bus first.
static esp_err_t rd1(uint8_t reg, uint8_t *v)
{
    esp_err_t e = ESP_FAIL;
    for (int i = 0; i < 3; i++) {
        pmu_bus_lock();
        e = i2c_master_transmit_receive(s_dev, &reg, 1, v, 1, 20);
        pmu_bus_unlock();
        if (e == ESP_OK || pmu_irq_asserted()) break;
        vTaskDelay(1);
    }
    return e;
}

static esp_err_t wr1(uint8_t reg, uint8_t v)
{
    uint8_t b[2] = { reg, v };
    esp_err_t e = ESP_FAIL;
    for (int i = 0; i < 3; i++) {
        pmu_bus_lock();
        e = i2c_master_transmit(s_dev, b, 2, 20);
        pmu_bus_unlock();
        if (e == ESP_OK || pmu_irq_asserted()) break;
        vTaskDelay(1);
    }
    return e;
}

esp_err_t haptic_init(void)
{
    if (!s_dev) {
        i2c_master_bus_handle_t bus = pmu_i2c_bus();
        if (!bus) return ESP_ERR_INVALID_STATE;
        i2c_device_config_t dc = {
            .dev_addr_length = I2C_ADDR_BIT_LEN_7,
            .device_address = HAPTIC_I2C_ADDR,
            .scl_speed_hz = 400000,
        };
        i2c_master_dev_handle_t dev;
        esp_err_t e = i2c_master_bus_add_device(bus, &dc, &dev);
        if (e != ESP_OK) return e;
        s_dev = dev;
    }
    uint8_t v;
    vTaskDelay(1);                                      // rail settle
    esp_err_t e = rd1(R_STATUS, &v);                    // presence probe
    if (e != ESP_OK) return e;
    e = wr1(R_MODE, 0x00);                              // out of standby, internal trigger
    if (e == ESP_OK) e = wr1(R_RTP, 0x00);
    if (e == ESP_OK) e = wr1(R_LIBRARY, 1);             // LilyGo: selectLibrary(1)
    if (e == ESP_OK) e = rd1(R_FEEDBACK, &v);
    if (e == ESP_OK) e = wr1(R_FEEDBACK, v & 0x7F);     // useERM()
    if (e == ESP_OK) e = rd1(R_CONTROL3, &v);
    if (e == ESP_OK) e = wr1(R_CONTROL3, v | 0x20);     // ERM open loop (library 1 is the open-loop ERM library)
    return e;
}

void haptic_play(uint8_t effect)
{
    if (!s_dev) return;
    if (wr1(R_WAVESEQ1, effect) == ESP_OK && wr1(R_WAVESEQ2, 0) == ESP_OK) wr1(R_GO, 1);
}

void haptic_standby(void)
{
    if (s_dev) wr1(R_MODE, 0x40);
}
