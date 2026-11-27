#include "display.h"
#include "config.h"
#include <string.h>
#include "driver/spi_master.h"
#include "driver/ledc.h"
#include "driver/gpio.h"
#include "esp_lcd_panel_io.h"
#include "esp_lcd_panel_ops.h"
#include "esp_lcd_panel_st7789.h"
#include "esp_lcd_panel_vendor.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "freertos/semphr.h"

#define SPI_HOST_ID   SPI2_HOST
#define STRIP_ROWS    8
#define COL_GREEN     0x07E0u
#define COL_RED       0xF800u

// DMA buffers (internal DRAM, static: no heap use / fragmentation while recording)
static uint16_t s_strip[TFT_GRAM_W * STRIP_ROWS];            // black
static uint16_t s_dot[DOT_DIAMETER * DOT_DIAMETER];

static esp_lcd_panel_io_handle_t s_io;
static esp_lcd_panel_handle_t s_panel;
static SemaphoreHandle_t s_done;
static StaticSemaphore_t s_done_buf;
static bool s_bus_ok, s_on;

static bool on_color_done(esp_lcd_panel_io_handle_t io, esp_lcd_panel_io_event_data_t *ev, void *ctx)
{
    BaseType_t woken = pdFALSE;
    xSemaphoreGiveFromISR(s_done, &woken);
    return woken == pdTRUE;
}

static esp_err_t draw(int x0, int y0, int x1, int y1, const void *px)
{
    xSemaphoreTake(s_done, 0);                                // clear a stale token
    esp_err_t e = esp_lcd_panel_draw_bitmap(s_panel, x0, y0, x1, y1, px);
    if (e == ESP_OK && xSemaphoreTake(s_done, pdMS_TO_TICKS(200)) != pdTRUE) e = ESP_ERR_TIMEOUT;
    return e;
}

// Plain duty update. (ledc_set_duty_and_update() is part of the fade API and returns ESP_FAIL unless
// ledc_fade_func_install() was called - which silently left the backlight at duty 0.)
static uint32_t s_duty = TFT_BL_DUTY;                     // runtime brightness (dbg duty)

static esp_err_t backlight(uint32_t duty)
{
    esp_err_t e = ledc_set_duty(LEDC_LOW_SPEED_MODE, LEDC_CHANNEL_0, duty);
    if (e == ESP_OK) e = ledc_update_duty(LEDC_LOW_SPEED_MODE, LEDC_CHANNEL_0);
    return e;
}

esp_err_t display_power_on(void)
{
    if (s_on) return ESP_OK;
    if (!s_done) s_done = xSemaphoreCreateBinaryStatic(&s_done_buf);
    memset(s_strip, 0, sizeof s_strip);

    spi_bus_config_t bc = {
        .mosi_io_num = PIN_TFT_MOSI, .miso_io_num = -1, .sclk_io_num = PIN_TFT_SCLK,
        .quadwp_io_num = -1, .quadhd_io_num = -1,
        .max_transfer_sz = sizeof s_strip,
    };
    esp_err_t e = spi_bus_initialize(SPI_HOST_ID, &bc, SPI_DMA_CH_AUTO);
    if (e != ESP_OK) return e;
    s_bus_ok = true;

    esp_lcd_panel_io_spi_config_t ic = {
        .cs_gpio_num = PIN_TFT_CS, .dc_gpio_num = PIN_TFT_DC, .spi_mode = 0, .pclk_hz = TFT_SPI_HZ,
        .trans_queue_depth = 2, .lcd_cmd_bits = 8, .lcd_param_bits = 8,
        .on_color_trans_done = on_color_done,
    };
    e = esp_lcd_new_panel_io_spi((esp_lcd_spi_bus_handle_t)SPI_HOST_ID, &ic, &s_io);
    if (e != ESP_OK) goto fail;

    esp_lcd_panel_dev_config_t pc = {
        .reset_gpio_num = -1,                                 // RST is not connected: the driver issues SWRESET
#if TFT_COLOR_BGR
        .rgb_ele_order = LCD_RGB_ELEMENT_ORDER_BGR,
#else
        .rgb_ele_order = LCD_RGB_ELEMENT_ORDER_RGB,
#endif
        .data_endian = LCD_RGB_DATA_ENDIAN_LITTLE,            // we hand it native (little endian) RGB565
        .bits_per_pixel = 16,
    };
    e = esp_lcd_new_panel_st7789(s_io, &pc, &s_panel);
    if (e != ESP_OK) goto fail;

    // SWRESET (+20 ms) then sleep-out (+100 ms), MADCTL, COLMOD, RAMCTRL
    if ((e = esp_lcd_panel_reset(s_panel)) != ESP_OK) goto fail;
    if ((e = esp_lcd_panel_init(s_panel)) != ESP_OK) goto fail;
    esp_lcd_panel_invert_color(s_panel, true);                // the T-Watch panel needs inversion (TFT_INVERSION_ON)
    esp_lcd_panel_mirror(s_panel, true, true);                // LilyGo rotation 2: MADCTL MX | MY

    // Clear the whole 240x320 controller RAM (gap 0) so nothing random is visible whichever rows the glass shows.
    esp_lcd_panel_set_gap(s_panel, 0, 0);
    for (int y = 0; y < TFT_GRAM_H; y += STRIP_ROWS) {
        if ((e = draw(0, y, TFT_GRAM_W, y + STRIP_ROWS, s_strip)) != ESP_OK) goto fail;
    }
    // Rotation 2 flips the row order, so the 240 visible rows are RAM rows 80..319.
    esp_lcd_panel_set_gap(s_panel, 0, TFT_Y_GAP);

    esp_lcd_panel_disp_on_off(s_panel, true);

    ledc_timer_config_t tc = {
        .speed_mode = LEDC_LOW_SPEED_MODE, .duty_resolution = (ledc_timer_bit_t)TFT_BL_DUTY_BITS, .timer_num = LEDC_TIMER_0,
        .freq_hz = 1000, .clk_cfg = LEDC_AUTO_CLK,
    };
    ledc_channel_config_t cc = {
        .gpio_num = PIN_TFT_BL, .speed_mode = LEDC_LOW_SPEED_MODE, .channel = LEDC_CHANNEL_0,
        .timer_sel = LEDC_TIMER_0, .duty = s_duty, .hpoint = 0,   // starts lit: the panel RAM is already black
    };
    if ((e = ledc_timer_config(&tc)) != ESP_OK || (e = ledc_channel_config(&cc)) != ESP_OK) goto fail;
    s_on = true;
    if ((e = backlight(s_duty)) != ESP_OK) goto fail;   // last: the screen is already black
    return ESP_OK;

fail:
    display_power_off();
    return e;
}

void display_dot(dot_t dot)
{
    if (!s_on) return;
    uint16_t col = dot == DOT_GREEN ? COL_GREEN : dot == DOT_RED ? COL_RED : 0;
    const int d = DOT_DIAMETER;
    const int r2 = d * d;                                     // compare in doubled coordinates: (2x+1-d)^2 + (2y+1-d)^2 <= d^2
    for (int y = 0; y < d; y++) {
        for (int x = 0; x < d; x++) {
            int dx = 2 * x + 1 - d, dy = 2 * y + 1 - d;
            s_dot[y * d + x] = (col && dx * dx + dy * dy <= r2) ? col : 0;
        }
    }
    int x0 = (240 - d) / 2, y0 = (240 - d) / 2;
    draw(x0, y0, x0 + d, y0 + d, s_dot);
}

void display_power_off(void)
{
    if (s_on || s_bus_ok) {
        ledc_stop(LEDC_LOW_SPEED_MODE, LEDC_CHANNEL_0, 0);    // backlight GPIO low
    }
    if (s_panel) {
        esp_lcd_panel_disp_on_off(s_panel, false);
        esp_lcd_panel_disp_sleep(s_panel, true);              // ST7789 sleep-in (includes a 100 ms wait)
        esp_lcd_panel_del(s_panel);
        s_panel = NULL;
    }
    if (s_io) { esp_lcd_panel_io_del(s_io); s_io = NULL; }
    if (s_bus_ok) { spi_bus_free(SPI_HOST_ID); s_bus_ok = false; }
    s_on = false;
}

bool display_is_on(void) { return s_on; }

// DEBUG/tuning: change the backlight level at runtime (applied immediately if the panel is on).
void display_set_duty(uint32_t duty)
{
    uint32_t max = (1u << TFT_BL_DUTY_BITS) - 1;
    s_duty = duty > max ? max : duty;
    if (s_on) backlight(s_duty);
}

uint32_t display_get_duty(void) { return s_duty; }
