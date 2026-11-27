#include "console.h"
#include "app.h"
#include "config.h"
#include "rtcstate.h"
#include "pmu.h"
#include "rec.h"
#include "store.h"
#include "proto.h"
#include "twrtc.h"
#include "ui.h"
#include "display.h"
#include "blexfer.h"
#include <stdio.h>
#include <stdarg.h>
#include <string.h>
#include <stdlib.h>
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "driver/usb_serial_jtag.h"
#include "esp_log.h"
#include "esp_system.h"
#include "esp_timer.h"
#include "driver/gpio.h"

static bool s_started;

#define crc32_update proto_crc32     // zlib/IEEE CRC-32, shared with the BLE transfer (host-tested in proto.c)

static bool cwrite(const void *data, size_t len)
{
    const uint8_t *p = data;
    int stalls = 0;
    while (len) {
        int n = usb_serial_jtag_write_bytes(p, len > 1024 ? 1024 : len, pdMS_TO_TICKS(200));
        if (n <= 0) {
            if (++stalls >= 10) return false;   // host not reading
            continue;
        }
        stalls = 0;
        p += n; len -= n;
    }
    return true;
}

static bool cprintf(const char *fmt, ...)
{
    char b[256];
    va_list ap;
    va_start(ap, fmt);
    int n = vsnprintf(b, sizeof b, fmt, ap);
    va_end(ap);
    if (n > (int)sizeof b - 1) n = sizeof b - 1;
    return n <= 0 || cwrite(b, n);
}

static void print_timing(const char *tag, const wake_timing_t *t)
{
    cprintf("%s.wake_causes=0x%x reset_reason=%u boot=%u wake_irq=0x%06x outcome=%u\n", tag,
            (unsigned)t->wake_cause, (unsigned)t->reset_reason, (unsigned)t->boot_count,
            (unsigned)(t->wake_irq & 0xFFFFFFu), (unsigned)t->outcome);
    cprintf("%s.t_app_main_us=%lld t_pdm_us=%lld t_first_dma_us=%lld t_pmu_us=%lld\n", tag,
            (long long)t->t_app_main_us, (long long)t->t_pdm_us, (long long)t->t_first_dma_us, (long long)t->t_pmu_us);
    cprintf("%s.t_confirm_us=%lld t_flash_us=%lld t_done_us=%lld\n", tag,
            (long long)t->t_confirm_us, (long long)t->t_flash_us, (long long)t->t_done_us);
    cprintf("%s.captured_bytes=%u committed_bytes=%u ring_dropped_bytes=%u dma_ovf=%u peak=%d rms=%u\n", tag,
            (unsigned)t->clip_bytes, (unsigned)t->committed_bytes, (unsigned)t->dropped_bytes, (unsigned)t->dma_ovf,
            (int)t->peak, (unsigned)t->rms);
}

static const char *state_str(store_state_t s)
{
    return s == STORE_READY ? "ready" : s == STORE_ERROR ? "error" : "uninit";
}

// The writer opens the store in the background after boot; wait for it (bounded).
static bool wait_store(void)
{
    for (int i = 0; i < 300 && store_state() == STORE_UNINIT; i++) vTaskDelay(pdMS_TO_TICKS(10));
    return store_state() != STORE_UNINIT;
}

static void print_rtc_ui(void)
{
    twrtc_status_t r;
    twrtc_get_status(&r);
    cprintf("rtc=%s time_valid=%d vl_at_boot=%d clkout_off=%d unix=%u sets=%u\n", r.present ? "present" : "absent", r.valid, r.vl,
            r.clkout_off, (unsigned)r.unix_now, (unsigned)r.sets);
    ui_status_t u;
    ui_get_status(&u);
    cprintf("ui task=%d display_on=%d haptic_on=%d dot=%d off_state=%d buzzes=%u pulses=%u display_err=0x%x haptic_err=0x%x\n",
            u.task_up, u.display_on, u.haptic_on, (int)u.dot_shown, (int)u.off_state, (unsigned)u.buzzes, (unsigned)u.pulses,
            (unsigned)u.display_err, (unsigned)u.haptic_err);
}

static void print_ble(bool verbose)
{
    bx_stats_t b;
    bx_get_stats(&b);
    cprintf("ble=%s advertising=%d connected=%d started=%d all_sent=%d paused=%d mtu=%u phy=%u/%u itvl_ms=%u.%02u\n", b.state,
            b.advertising, b.connected, b.started, b.all_sent, b.paused, b.mtu, b.phy_tx, b.phy_rx,
            (unsigned)(b.conn_itvl_125us * 5 / 4), (unsigned)((b.conn_itvl_125us * 125) % 100));
    cprintf("ble_policy window_left_ms=%d cooldown_left_ms=%d pending_clips=%u pending_bytes=%u sleep_timer_s=%u\n",
            (int)b.window_left_ms, (int)b.cooldown_left_ms, (unsigned)b.pending_clips, (unsigned)b.pending_bytes,
            (unsigned)bx_sleep_timer_s());
    cprintf("ble_last disc_reason=0x%x result=\"%s\" bytes=%u rate_Bps=%u err=%d teardown=%s\n", (unsigned)b.last_disc_reason, b.last_result ? b.last_result : "-", (unsigned)b.last_bytes,
            (unsigned)b.last_rate_Bps, b.last_err, b.last_teardown ? b.last_teardown : "-");
    if (verbose) {
        cprintf("ble_stats bringups=%u sessions=%u done=%u clips_sent=%u bytes_sent=%u resends=%u acks=%u ack_fail=%u\n",
                (unsigned)b.bringups, (unsigned)b.sessions, (unsigned)b.sessions_done, (unsigned)b.clips_sent,
                (unsigned)b.bytes_sent, (unsigned)b.resends, (unsigned)b.acks, (unsigned)b.ack_fail);
        cprintf("ble_stats hc_timeouts=%u busy_sent=%u enomem_retries=%u tx_fail=%u read_errs=%u scan_errs=%u erases=%u ack_ignored=%u link_resets=%u\n",
                (unsigned)b.hc_timeouts, (unsigned)b.busy_sent, (unsigned)b.enomem_retries, (unsigned)b.tx_fail, (unsigned)b.read_errs,
                (unsigned)b.scan_errs, (unsigned)b.erases, (unsigned)b.ack_ignored, (unsigned)b.link_resets);
    }
    {   // press -> transcript latency (esp_timer us; *_ms = since the press, -1 = not reached)
        const bx_live_stats_t *l = &b.live;
#define REL(t) ((l->t_press_us && (t)) ? (int)(((t) - l->t_press_us + 500) / 1000) : -1)
        cprintf("ble_live armed=%d adv_fast=%d seq=%u clips=%u live_bytes_sent=%u catchup_bytes=%u catchup_ms=%u max_lag_bytes=%u tx_stall_ms=%u\n",
                b.live_armed, b.adv_fast, (unsigned)l->seq, (unsigned)l->clips, (unsigned)l->bytes_sent, (unsigned)l->catchup_bytes,
                (unsigned)l->catchup_ms, (unsigned)l->max_lag_bytes, (unsigned)l->max_tx_stall_ms);
        cprintf("ble_live_us t_press=%lld t_ble_up=%lld t_adv_start=%lld t_connect=%lld\n", (long long)l->t_press_us,
                (long long)l->t_ble_up_us, (long long)l->t_adv_start_us, (long long)l->t_connect_us);
        cprintf("ble_live_us t_first_live_data=%lld t_release=%lld t_live_clip_end=%lld\n", (long long)l->t_first_data_us,
                (long long)l->t_release_us, (long long)l->t_clip_end_us);
        cprintf("ble_live_ms ble_up=%d adv_start=%d connect=%d first_live_data=%d release=%d live_clip_end=%d\n", REL(l->t_ble_up_us),
                REL(l->t_adv_start_us), REL(l->t_connect_us), REL(l->t_first_data_us), REL(l->t_release_us), REL(l->t_clip_end_us));
#undef REL
    }
    cprintf("ble_wake backoff_age_s=%u backoff_period_s=%u\n", (unsigned)b.backoff_age_s, (unsigned)b.backoff_period_s);
    cprintf("heap_free=%u heap_min_free=%u dma_free=%u dma_largest=%u\n", (unsigned)b.heap_free, (unsigned)b.heap_min,
            (unsigned)b.dma_free, (unsigned)b.dma_largest);
}

static void cmd_status(void)
{
    store_info_t si;
    store_info(&si);
    uint32_t free_b = si.part_size > si.wp ? si.part_size - si.wp : 0;
    uint32_t usable = free_b > CLIP_HDR_SIZE ? free_b - CLIP_HDR_SIZE : 0;
    uint32_t secs = usable / BYTES_PER_SEC;
    cprintf("fw=twatch-ptt-phase4-live fw_version=%d uptime_ms=%lld recording=%d writer_idle=%d\n", FW_VERSION,
            (long long)(esp_timer_get_time() / 1000), !rec_sessions_idle(), rec_writer_idle());
    cprintf("store=%s%s%s generation=%u open_clip=%d\n", state_str(si.state), si.state == STORE_ERROR ? " why=" : "",
            si.state == STORE_ERROR ? store_error_str() : "", (unsigned)si.generation, si.open);
    cprintf("partition_size=%u clips=%u pcm_bytes=%u bytes_used=%u bytes_free=%u erased_upto=%u next_seq=%u full=%d\n",
            (unsigned)si.part_size, (unsigned)si.clips, (unsigned)si.data_bytes, (unsigned)si.wp,
            (unsigned)free_b, (unsigned)si.erased_upto, (unsigned)si.next_seq, si.full);
    cprintf("pending_clips=%u pending_bytes=%u\n", (unsigned)si.pending_clips, (unsigned)si.pending_bytes);
    cprintf("minutes_left=%u.%u (at %d B/s)\n", (unsigned)(secs / 60), (unsigned)((secs % 60) * 10 / 60), BYTES_PER_SEC);
    cprintf("pmu_good=%d pmu_cfg_ok=%d pmu_cfg_fail=%s vbus=%s batt_mv=%u batt_pct=%d charging=%d vbus_mv=%u sys_mv=%u\n",
            app_pmu_good(), app_pmu_cfg_ok(), pmu_cfg_fail()[0] ? pmu_cfg_fail() : "-", app_vbus_str(),
            pmu_batt_mv(), pmu_batt_pct(), pmu_charging(), pmu_vbus_mv(), pmu_sys_mv());
    cprintf("mic_slot=%s dma_ovf_total=%u\n", rec_mic_slot_right() ? "right" : "left", (unsigned)rec_dma_ovf_total());
    print_rtc_ui();
    {
        app_tail_t tl;
        app_get_tail(&tl);
        rec_vad_t v;
        rec_vad_get(&v);
        cprintf("tail last_ms=%u reason=%s floor=%u thresh=%u rms=%u n=%u | vad_now floor=%u thresh=%u rms=%u (cfg min=%d silence=%d max=%d)\n",
                (unsigned)tl.tail_ms, tl.reason, (unsigned)tl.floor, (unsigned)tl.thresh, (unsigned)tl.rms, (unsigned)tl.count,
                (unsigned)v.floor, (unsigned)v.thresh, (unsigned)v.rms, TAIL_MIN_MS, TAIL_SILENCE_MS, RELEASE_TAIL_MS);
    }
    print_ble(false);
    print_timing("cur", &g_cur);
    print_timing("last_crown", &g_last_crown);
    cprintf("OK\n");
}

static void cmd_dump(void)
{
    if (!rec_sessions_idle()) { cprintf("ERR busy recording\n"); return; }
    if (!wait_store()) { cprintf("ERR store not ready\n"); return; }
    if (store_state() != STORE_READY) { cprintf("ERR store error: %s\n", store_error_str()); return; }
    static uint8_t buf[4096];
    store_info_t si;
    store_info(&si);
    const uint32_t end = si.wp;                       // snapshot of the committed end
    uint32_t cur = 0;
    clip_info_t ci;
    store_iter_t it;
    while ((it = store_iter(&cur, end, &ci)) == ITER_OK) {
        // pass 1: CRC over the PCM
        uint32_t crc = 0, off = ci.off + CLIP_HDR_SIZE, left = ci.len;
        while (left) {
            uint32_t n = left > sizeof buf ? sizeof buf : left;
            if (store_read(off, buf, n) != ESP_OK) { cprintf("ERR dump: flash read failed in clip %u\n", (unsigned)ci.seq); return; }
            crc = crc32_update(crc, buf, n);
            off += n; left -= n;
        }
        if (!cprintf("CLIP seq=%u rate=%u bytes=%u flags=0x%x crc32=0x%08x start=%u\n", (unsigned)ci.seq, (unsigned)ci.rate,
                     (unsigned)ci.len, (unsigned)ci.flags, (unsigned)crc, (unsigned)ci.start_unix)) return;
        // pass 2: send, re-checking the CRC so a flash glitch between the passes is reported
        uint32_t crc2 = 0;
        off = ci.off + CLIP_HDR_SIZE; left = ci.len;
        while (left) {
            uint32_t n = left > sizeof buf ? sizeof buf : left;
            if (store_read(off, buf, n) != ESP_OK) { cprintf("\nERR dump: flash read failed in clip %u\n", (unsigned)ci.seq); return; }
            crc2 = crc32_update(crc2, buf, n);
            if (!cwrite(buf, n)) return;                // TX failure: nothing sensible left to say
            off += n; left -= n;
        }
        if (crc2 != crc) { cprintf("\nERR dump: clip %u changed while reading\n", (unsigned)ci.seq); return; }
    }
    if (it == ITER_ERR) { cprintf("ERR dump: bad or unreadable clip header near offset %u\n", (unsigned)cur); return; }
    cprintf("END\n");
}

// Shared by "erase" (guarded) and "wipe" (deliberate full wipe).
static void do_erase(bool guarded)
{
    if (!rec_sessions_idle()) { cprintf("ERR busy recording\n"); return; }
    if (bx_session_active()) { cprintf("ERR a BLE central is connected (a transfer may be serving a clip): disconnect it or run 'ble stop' first\n"); return; }
    if (!wait_store()) { cprintf("ERR store not ready\n"); return; }
    store_info_t si0;
    store_info(&si0);
    rec_abort_topup();
    uint32_t ticket = rec_request_erase(guarded);
    if (!ticket) { cprintf("ERR erase already pending\n"); return; }
    int64_t t0 = esp_timer_get_time();
    esp_err_t e = ESP_ERR_TIMEOUT;
    for (int i = 0; i < 3000; i++) {                    // writer owns the erase; it takes ~50 ms
        if (rec_erase_poll(ticket, &e)) break;
        vTaskDelay(pdMS_TO_TICKS(10));
    }
    store_info_t si;
    store_info(&si);
    if (e == ESP_OK) cprintf("OK erased in %lld ms (generation %u; stale data is erased lazily)\n",
                             (long long)((esp_timer_get_time() - t0) / 1000), (unsigned)si.generation);
    else if (guarded && e == ESP_ERR_INVALID_STATE)
        cprintf("ERR erase refused: %u clip(s) not yet transferred to the phone (or a clip is open). Nothing was erased. "
                "Use 'wipe yes' for a deliberate full wipe.\n", (unsigned)si.pending_clips);
    else cprintf("ERR erase failed 0x%x\n", (unsigned)e);
}

static void cmd_erase(void) { do_erase(true); }

// wipe yes: unconditional full wipe (destroys clips the phone has not received yet).
static void cmd_wipe(char *arg)
{
    char *a = strtok(arg, " ");
    if (!a || strcmp(a, "yes")) { cprintf("ERR wipe destroys ALL clips, including untransferred ones. Run 'wipe yes' to confirm.\n"); return; }
    do_erase(false);
}

// rec [seconds] [left|right] [live]     live: behave like a crown press (BLE up, fast advertising, live streaming)
static void cmd_rec(char *arg)
{
    double sec = 2.0;
    int slot = -1;
    bool live = false;
    for (char *tok = strtok(arg, " "); tok; tok = strtok(NULL, " ")) {
        if (!strcmp(tok, "left")) slot = 0;
        else if (!strcmp(tok, "right")) slot = 1;
        else if (!strcmp(tok, "live")) live = true;
        else sec = atof(tok);
    }
    uint32_t ms = (uint32_t)(sec * 1000.0);
    if (ms < 100) ms = 100;
    if (ms > 120000) ms = 120000;
    if (!wait_store()) { cprintf("ERR store not ready\n"); return; }
    rec_result_t r;
    if (!app_test_record(ms, slot, live, &r)) { cprintf("ERR busy or recording could not start\n"); return; }
    cprintf("mic_slot=%s outcome=%u seq=%u captured=%u committed=%u ring_dropped=%u dma_ovf=%u peak=%d rms=%u\n",
            rec_mic_slot_right() ? "right" : "left", (unsigned)r.outcome, (unsigned)r.seq, (unsigned)r.captured,
            (unsigned)r.committed, (unsigned)r.ring_dropped, (unsigned)r.dma_ovf, (int)r.peak, (unsigned)r.rms);
    if (r.outcome == OUT_RECORDED || r.outcome == OUT_DISCARDED) cprintf("OK\n");
    else cprintf("ERR recording outcome %u%s%s\n", (unsigned)r.outcome, store_state() == STORE_ERROR ? " store: " : "",
                 store_state() == STORE_ERROR ? store_error_str() : "");
}

// ble [status|adv [seconds]|bonds|unbond|stop]
static void cmd_ble(char *arg)
{
    char *sub = strtok(arg, " ");
    if (!sub || !strcmp(sub, "status")) {
        print_ble(true);
        cprintf("OK\n");
    } else if (!strcmp(sub, "adv")) {
        char *n = strtok(NULL, " ");
        uint32_t sec = n ? (uint32_t)atoi(n) : 30;
        bx_debug_advertise(sec ? sec : 30);
        cprintf("OK advertising window %u s requested (also without pending clips)\n", (unsigned)(sec ? sec : 30));
    } else if (!strcmp(sub, "bonds")) {
        bx_bond_t b[4];
        int n = bx_bonds(b, 4);
        cprintf("bonds=%d\n", n);
        for (int i = 0; i < n; i++)
            cprintf("bond %d addr=%02x:%02x:%02x:%02x:%02x:%02x type=%u sc=%d authenticated=%d key_size=%u\n", i, b[i].addr[0], b[i].addr[1],
                    b[i].addr[2], b[i].addr[3], b[i].addr[4], b[i].addr[5], b[i].addr_type, b[i].sc, b[i].authenticated, b[i].key_size);
        cprintf("OK\n");
    } else if (!strcmp(sub, "unbond")) {
        if (bx_unbond()) cprintf("OK all bonds cleared (forget the watch on the phone too)\n");
        else cprintf("ERR unbond timed out\n");
    } else if (!strcmp(sub, "stop")) {
        bx_force_stop();
        cprintf("OK BLE stopping (stays off until the next boot or ble adv)\n");
    } else {
        cprintf("ERR usage: ble [status|adv [seconds]|bonds|unbond|stop]\n");
    }
}

// time            show the RTC / time base
// time set <unix> program the RTC (UTC seconds), clears VL
static void cmd_time(char *arg)
{
    char *sub = strtok(arg, " ");
    if (sub && !strcmp(sub, "set")) {
        char *n = strtok(NULL, " ");
        if (!n) { cprintf("ERR usage: time set <unix_seconds>\n"); return; }
        esp_err_t e = twrtc_set_unix((uint32_t)strtoul(n, NULL, 10));
        if (e != ESP_OK) { cprintf("ERR rtc set failed 0x%x\n", (unsigned)e); return; }
    }
    twrtc_status_t r;
    twrtc_get_status(&r);
    cprintf("rtc=%s time_valid=%d vl_at_boot=%d clkout_off=%d unix=%u sets=%u\n", r.present ? "present" : "absent", r.valid, r.vl,
            r.clkout_off, (unsigned)r.unix_now, (unsigned)r.sets);
    cprintf("OK\n");
}

// DEBUG: display/backlight bring-up helpers.
static void cmd_dbg(char *arg)
{
    char *sub = arg; char *val = strchr(arg, ' '); if (val) *val++ = 0;
    if (!strcmp(sub, "pmu")) {
        static const uint8_t regs[] = { 0x80, 0x90, 0x91, 0x92, 0x93, 0x94, 0x95, 0x96, 0x97, 0x22, 0x10 };
        static const char *names[] = { "DCDC_ONOFF", "LDO_ONOFF0", "LDO_ONOFF1", "ALDO1_V", "ALDO2_V", "ALDO3_V", "ALDO4_V", "BLDO1_V", "BLDO2_V", "PWROFF_EN", "COMMON_CFG" };
        for (size_t i = 0; i < sizeof regs; i++) {
            uint8_t v = 0; bool ok = pmu_dbg_read(regs[i], &v);
            cprintf("%s(0x%02x)=%s0x%02x\n", names[i], regs[i], ok ? "" : "ERR ", v);
        }
        cprintf("OK\n");
    } else if (!strcmp(sub, "io")) {
        cprintf("gpio45 level(in)=%d\n", gpio_get_level(PIN_TFT_BL));
        gpio_dump_io_configuration(stdout, 1ULL << PIN_TFT_BL);
        fflush(stdout);
        cprintf("OK\n");
    } else if (!strcmp(sub, "press") || !strcmp(sub, "release")) {
        app_dbg_crown(sub[0] == 'p');
        cprintf("OK simulated crown %s\n", sub);
    } else if (!strcmp(sub, "dot")) {
        bool on = !val || strcmp(val, "off") != 0;
        ui_recording(on);
        cprintf("OK dot %s\n", on ? "on" : "off");
    } else if (!strcmp(sub, "duty")) {
        if (val) display_set_duty((uint32_t)atoi(val));
        ui_full_notice();                                  // show a (red) dot for UI_OFF_DELAY_MS at this level
        cprintf("OK duty=%u of %u\n", (unsigned)display_get_duty(), (unsigned)((1u << TFT_BL_DUTY_BITS) - 1));
    } else if (!strcmp(sub, "bl")) {
        int on = val ? atoi(val) : 1;
        gpio_reset_pin(PIN_TFT_BL);
        gpio_set_direction(PIN_TFT_BL, GPIO_MODE_INPUT_OUTPUT);
        gpio_set_level(PIN_TFT_BL, on);
        cprintf("OK gpio45 forced %d (readback %d)\n", on, gpio_get_level(PIN_TFT_BL));
    } else {
        cprintf("ERR dbg pmu|io|dot <s>|bl <0|1>|press|release\n");
    }
}

static void handle_line(char *line)
{
    while (*line == ' ') line++;
    char *arg = strchr(line, ' ');
    if (arg) { *arg++ = 0; }
    if (!strcmp(line, "status")) cmd_status();
    else if (!strcmp(line, "dump")) cmd_dump();
    else if (!strcmp(line, "erase")) cmd_erase();
    else if (!strcmp(line, "wipe")) cmd_wipe(arg ? arg : (char *)"");
    else if (!strcmp(line, "rec")) cmd_rec(arg ? arg : (char *)"");
    else if (!strcmp(line, "ble")) cmd_ble(arg ? arg : (char *)"");
    else if (!strcmp(line, "time")) cmd_time(arg ? arg : (char *)"");
    else if (!strcmp(line, "sleep")) { cprintf("OK sleeping\n"); vTaskDelay(pdMS_TO_TICKS(50)); app_request_sleep(arg ? (uint32_t)atoi(arg) : 0); }
    else if (!strcmp(line, "reboot")) { cprintf("OK rebooting\n"); vTaskDelay(pdMS_TO_TICKS(100)); esp_restart(); }
    else if (!strcmp(line, "ping")) cprintf("OK pong\n");
    else if (!strcmp(line, "dbg")) cmd_dbg(arg ? arg : (char *)"");
    else if (*line) cprintf("ERR unknown command '%s'\n", line);
}

static void console_task(void *arg)
{
    char line[64];
    size_t n = 0;
    uint8_t b[32];
    for (;;) {
        int r = usb_serial_jtag_read_bytes(b, sizeof b, pdMS_TO_TICKS(50));
        for (int i = 0; i < r; i++) {
            char c = (char)b[i];
            if (c == '\n' || c == '\r') {
                if (n) { line[n] = 0; handle_line(line); n = 0; }
            } else if (n < sizeof line - 1) {
                line[n++] = c;
            }
        }
    }
}

void console_start(void)
{
    if (s_started) return;
    s_started = true;
    esp_log_level_set("*", ESP_LOG_NONE);
    usb_serial_jtag_driver_config_t cfg = USB_SERIAL_JTAG_DRIVER_CONFIG_DEFAULT();
    cfg.tx_buffer_size = 4096;
    cfg.rx_buffer_size = 512;
    if (usb_serial_jtag_driver_install(&cfg) != ESP_OK) { s_started = false; return; }
    xTaskCreatePinnedToCore(console_task, "console", 6144, NULL, PRIO_CONSOLE, NULL, 0);
}
