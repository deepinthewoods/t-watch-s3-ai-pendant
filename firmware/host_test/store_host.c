// Host harness for firmware/src/store.c: a fake NOR flash (programming can only clear bits, with error / torn-write
// injection), a fake NVS and stubbed OS pieces, so the clip-log logic runs under gcc (see test_store.py).
#include <stdlib.h>
#include <string.h>
#include "esp_partition.h"
#include "nvs.h"
#include "nvs_flash.h"
#include "esp_timer.h"
#include "../src/store.h"
#include "../src/rtcstate.h"

#define PART_SECTORS 64
static uint8_t g_flash[PART_SECTORS * 4096];
static esp_partition_t g_part = { PART_SECTORS * 4096 };

// ---- fault injection
int hf_fail_write_countdown = -1;     // write #N (0-based) fails: mode below
int hf_fail_mode = 0;                 // 0 = error, nothing programmed; 1 = error but fully programmed; 2 = silently corrupt (verify fails)
int hf_nvs_init_result = 0;
int hf_nvs_erase_calls = 0;
int hf_writes = 0;
int hf_0to1_attempts = 0;
uint32_t g_unix_now = 0;
int64_t g_us = 0;
int hf_notifies = 0, hf_waits = 0;

int64_t esp_timer_get_time(void) { return g_us; }
uint32_t twrtc_unix_now(void) { return g_unix_now; }

const esp_partition_t *esp_partition_find_first(esp_partition_type_t t, esp_partition_subtype_t s, const char *l) { (void)t; (void)s; (void)l; return &g_part; }
esp_err_t esp_partition_read(const esp_partition_t *p, size_t off, void *dst, size_t n)
{
    (void)p;
    if (off + n > sizeof g_flash) return ESP_ERR_INVALID_SIZE;
    memcpy(dst, g_flash + off, n);
    return ESP_OK;
}
esp_err_t esp_partition_write(const esp_partition_t *p, size_t off, const void *src, size_t n)
{
    (void)p;
    if (off + n > sizeof g_flash) return ESP_ERR_INVALID_SIZE;
    int idx = hf_writes++;
    int fail = hf_fail_write_countdown >= 0 && idx == hf_fail_write_countdown;
    const uint8_t *s = src;
    if (fail && hf_fail_mode == 0) return ESP_FAIL;
    for (size_t i = 0; i < n; i++) {
        if (s[i] & ~g_flash[off + i]) hf_0to1_attempts++;      // NOR cannot set a bit without an erase
        uint8_t v = g_flash[off + i] & s[i];
        if (fail && hf_fail_mode == 2) v ^= 0x01;
        g_flash[off + i] = v;
    }
    return fail && hf_fail_mode == 1 ? ESP_FAIL : ESP_OK;
}
esp_err_t esp_partition_erase_range(const esp_partition_t *p, size_t off, size_t n)
{
    (void)p;
    if (off % 4096 || n % 4096 || off + n > sizeof g_flash) return ESP_ERR_INVALID_ARG;
    memset(g_flash + off, 0xFF, n);
    return ESP_OK;
}

// ---- fake NVS: one namespace, a few keys; item writes are atomic
static struct { uint8_t blob[16]; size_t blob_len; int has_blob; uint32_t gen, base; int has_gen, has_base; } g_nvs;
esp_err_t nvs_flash_init(void) { return hf_nvs_init_result; }
esp_err_t nvs_open(const char *ns, int mode, nvs_handle_t *h) { (void)ns; (void)mode; *h = 1; return ESP_OK; }
void nvs_close(nvs_handle_t h) { (void)h; }
esp_err_t nvs_get_u32(nvs_handle_t h, const char *k, uint32_t *v)
{
    (void)h;
    if (!strcmp(k, "gen")) { if (!g_nvs.has_gen) return ESP_ERR_NVS_NOT_FOUND; *v = g_nvs.gen; return ESP_OK; }
    if (!strcmp(k, "seq_base")) { if (!g_nvs.has_base) return ESP_ERR_NVS_NOT_FOUND; *v = g_nvs.base; return ESP_OK; }
    return ESP_ERR_NVS_NOT_FOUND;
}
esp_err_t nvs_get_blob(nvs_handle_t h, const char *k, void *v, size_t *len)
{
    (void)h;
    if (strcmp(k, "meta") || !g_nvs.has_blob) return ESP_ERR_NVS_NOT_FOUND;
    size_t n = g_nvs.blob_len < *len ? g_nvs.blob_len : *len;
    memcpy(v, g_nvs.blob, n);
    *len = g_nvs.blob_len;
    return ESP_OK;
}
esp_err_t nvs_set_blob(nvs_handle_t h, const char *k, const void *v, size_t len)
{
    (void)h;
    if (strcmp(k, "meta") || len > sizeof g_nvs.blob) return ESP_FAIL;
    memcpy(g_nvs.blob, v, len); g_nvs.blob_len = len; g_nvs.has_blob = 1;
    return ESP_OK;
}
esp_err_t nvs_commit(nvs_handle_t h) { (void)h; return ESP_OK; }

// ---- helpers exported to the Python test
void hf_reset(void)
{
    memset(g_flash, 0xFF, sizeof g_flash);
    memset(&g_nvs, 0, sizeof g_nvs);
    memset(&g_store_rtc, 0, sizeof g_store_rtc);
    hf_fail_write_countdown = -1; hf_fail_mode = 0; hf_nvs_init_result = 0; hf_nvs_erase_calls = 0; hf_writes = 0; hf_0to1_attempts = 0;
    g_unix_now = 0; g_us = 0; hf_notifies = 0; hf_waits = 0;
}
void hf_nvs_legacy(uint32_t gen, uint32_t base) { memset(&g_nvs, 0, sizeof g_nvs); g_nvs.gen = gen; g_nvs.base = base; g_nvs.has_gen = g_nvs.has_base = 1; }
void hf_nvs_corrupt_blob(void) { g_nvs.blob[5] ^= 0x40; }
void hf_flash_peek(uint32_t off, void *dst, uint32_t n) { memcpy(dst, g_flash + off, n); }
void hf_flash_poke(uint32_t off, const void *src, uint32_t n) { memcpy(g_flash + off, src, n); }   // raw, may set bits (corruption)
int hf_rtc_valid_after_save(void) { return g_store_rtc.magic == RTC_MAGIC; }
void hf_rtc_kill(void) { g_store_rtc.magic = 0; }
uint32_t hf_rtc_pending(void) { return g_store_rtc.pending_clips; }
