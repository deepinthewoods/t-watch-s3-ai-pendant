#include "blexfer.h"
#include "app.h"
#include "config.h"
#include "pmu.h"
#include "proto.h"
#include "rec.h"
#include "store.h"
#include "twrtc.h"
#include <string.h>
#include <stdio.h>
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "freertos/queue.h"
#include "freertos/semphr.h"
#include "esp_attr.h"
#include "esp_heap_caps.h"
#include "esp_rtc_time.h"
#include "esp_rom_sys.h"
#include "esp_bt.h"
#include "esp_timer.h"
#include "nvs_flash.h"
#include "nimble/nimble_port.h"
#include "nimble/nimble_port_freertos.h"
#include "nimble/nimble_npl.h"
#include "nvs.h"
#include "host/ble_hs.h"
#include "host/util/util.h"
#include "services/gap/ble_svc_gap.h"
#include "services/gatt/ble_svc_gatt.h"

#define RD_BYTES        4096u          // flash read size per step (rounded down to whole notifications)
#define TX_MAX          (PROTO_DATA_HDR_SIZE + PROTO_MAX_PCM)
#define NOTIFY_STUCK_MS 5000u          // a notification that cannot be queued for this long means the link is broken
#define BRINGUP_RETRY_MS 5000u
#define IDX_RESERVE     8              // index slots kept free for RESENDs
#define BATT_REFRESH_MS 10000u
#define BO_MAGIC        0x4258424Fu

enum { ST_OFF = 0, ST_STARTING, ST_UP, ST_STOPPING, ST_BROKEN };
// IS_SENT: CLIP_END went out on this connection (the only state an ACK is accepted in). IS_ACKED: ACK accepted (its flash
// bit may still be queued in s_ackq while a recording is active). IS_FAILED: not sendable now (flash error, aborted live
// stream, RESEND-only); the clip stays pending on the watch. IS_LIVE: CLIP_BEGIN(growing) went out, CLIP_END not yet (not
// ACK-able; a RESEND is remembered and served after it ends).
enum { IS_PENDING = 0, IS_SENT, IS_ACKED, IS_FAILED, IS_LIVE };
#define LEN_UNKNOWN     0xFFFFFFFFu    // entry length not known yet (live clip / aborted live clip): resolved from the final header
#define ACKQ_MAX        64             // ACKs whose header bit is written later (kept apart from the index so they never fill it)
#define ACKQ_FLUSH_AT   48             // ... and written even during a recording once this many are queued
enum { EV_SUBSCRIBE = 1, EV_CMD, EV_BAD_CMD, EV_WAKE };
typedef enum { SC_OK, SC_LINK, SC_FLASH } sc_t;

// ord / hgen: stamped by the GATT callback when the write ARRIVES (global order number, connection generation).
typedef struct { uint8_t type, op; uint16_t conn; uint32_t arg, ord, hgen; } evt_t;
// end_ord: ord mark taken right after CLIP_END was accepted for sending (0 = not sent): only a later ACK counts.
typedef struct { uint32_t off, seq, len, rate, start, gen, end_ord; uint8_t st; bool resend; } ientry_t;
typedef struct { uint32_t gen, seq, off; } ackq_t;

// ---------------------------------------------------------------- state

static TaskHandle_t s_task;
static uint8_t s_evq_mem[24 * sizeof(evt_t)];
static StaticQueue_t s_evq_ctl;
static QueueHandle_t s_evq;
static SemaphoreHandle_t s_sync_sem;
static StaticSemaphore_t s_sync_sem_buf;

static volatile int s_state = ST_OFF;
static volatile uint16_t s_conn = BLE_HS_CONN_HANDLE_NONE;       // connection the bx task is serving
// Link state is published by the GAP callback through these two variables, NOT through the command queue, so a
// connect/disconnect can never be lost to a full queue. The bx task reconciles S.connected against them.
static volatile uint16_t s_host_conn = BLE_HS_CONN_HANDLE_NONE;
static volatile uint32_t s_host_gen;
static volatile uint32_t s_ord;              // total order of ingress events (ACK scope) and CLIP_END marks
static ackq_t s_ackq[ACKQ_MAX];              // accepted ACKs waiting for their flash write
static uint8_t s_ackq_n;
static uint8_t s_own_addr_type;
static uint16_t s_h_ctrl, s_h_data;
static ble_uuid128_t u_svc, u_info, u_ctrl, u_data;

static volatile uint32_t s_req_window_s;     // requested advertising window, applied when no recording is active
static volatile uint32_t s_deadline_ms;      // end of the current advertising window
static volatile uint32_t s_debug_until_ms;
static volatile uint32_t s_cooldown_until_ms;
static volatile bool s_force_stop;
static volatile bool s_live_armed;           // a crown-press recording is in flight: BLE wanted (policy), advertise fast
static volatile uint32_t s_fast_until_ms;    // fast advertising until (0 = never requested)
static volatile bool s_adv_fast;             // the running advertisement uses the fast interval
static uint32_t s_live_clips;
static volatile uint32_t s_track_seq;        // newest clip recorded by a press (0 = none): the one the dot blinks for
static volatile bool s_track_acked;
static bx_live_stats_t s_lat;                // latency instrumentation of the last press (see blexfer.h)
static uint32_t s_retry_ms, s_adv_retry_ms;
static uint32_t s_reconnect_ext;             // reconnect-window extensions used in this wake
static volatile bool s_adv_on;               // advertising is running (maintained by the host-task code that starts/stops it)
static volatile int s_sync_rc;               // result of the on_sync work (address, advertising data, PHY defaults)
static volatile bool s_unbond_req, s_unbond_done;
static volatile bool s_host_task_done;       // the NimBLE host task left nimble_port_run() (set by the host task itself)
static struct { volatile uint16_t mtu, itvl; volatile bool adv; } s_snap;   // what `ble status` may read without touching host locks

void ble_store_config_init(void);            // NimBLE's NVS-backed bond store (no public header in this IDF)

static uint8_t *s_rd;                        // flash read buffer (heap, only while BLE is up)
static ientry_t *s_idx;                      // clip index of the current/last session (heap, only while BLE is up)
static uint8_t s_tx[TX_MAX];                 // notification build buffer

// Battery snapshot for INFO: refreshed by the bx task, read by the NimBLE host callback (which must never do PMU I/O).
static struct { volatile bool valid; volatile uint8_t pct; volatile uint16_t mv; volatile bool charging; } s_batt;

static struct {
    bool connected, sub_ctrl, sub_data, started, all_sent, done, fin, scan_blocked, paused;
    uint32_t last_act_ms, gen_seen, clips_sent, batt_ms, link_chk_ms;
    uint16_t idx_n;
    uint32_t scan_cur;
    uint64_t bytes;
    int64_t t_first_us, t_last_us, pause_us;
    uint32_t hgen;                           // connection generation of this session (commands of older links are ignored)
    uint32_t start_seq;                      // next_seq when START arrived: clips begun later are "pressed during the session"
    // live streaming state (one growing clip at a time; resumable, advanced in bounded steps by live_step())
    bool live_active, live_caught_up, live_stalled;
    uint32_t live_seq, live_gen, live_off, live_sent, live_crc;
    uint32_t live_progress_ms;               // last time the WRITER advanced (committed grew / clip closed), not BLE traffic
    uint32_t live_last_committed, live_t0_ms;
} S;

static bx_stats_t s_st;                      // cumulative counters + last session summary (everything but live fields)

// Wake back-off reference: RTC time (survives deep sleep) of the last recording / connection / successful session.
RTC_DATA_ATTR static uint64_t s_bo_ref_us;
RTC_DATA_ATTR static uint32_t s_bo_magic;

static uint32_t now_ms(void) { return (uint32_t)(esp_timer_get_time() / 1000); }

// ---------------------------------------------------------------- wake back-off

void bx_backoff_reset(void)
{
    s_bo_ref_us = esp_rtc_get_time_us();
    s_bo_magic = BO_MAGIC;
}

static uint32_t backoff_age_s(void)
{
    uint64_t now = esp_rtc_get_time_us();
    if (s_bo_magic != BO_MAGIC || s_bo_ref_us > now) { bx_backoff_reset(); return 0; }
    return (uint32_t)((now - s_bo_ref_us) / 1000000u);
}

static uint32_t backoff_period_s(uint32_t age)
{
    return proto_backoff_period_s(age, ADV_BACKOFF1_S, ADV_RETRY_S, ADV_RETRY2_S, ADV_BACKOFF2_S, ADV_RETRY3_S);
}

// ---------------------------------------------------------------- GATT

static int gatt_access(uint16_t conn, uint16_t attr, struct ble_gatt_access_ctxt *ctxt, void *arg);

static struct ble_gatt_svc_def s_svcs[] = {
    {
        .type = BLE_GATT_SVC_TYPE_PRIMARY,
        .uuid = &u_svc.u,
        .characteristics = (struct ble_gatt_chr_def[]) {
            { .uuid = &u_info.u, .access_cb = gatt_access, .arg = (void *)0, .flags = BLE_GATT_CHR_F_READ },
            { .uuid = &u_ctrl.u, .access_cb = gatt_access, .arg = (void *)1, .val_handle = &s_h_ctrl,
              .flags = BLE_GATT_CHR_F_WRITE | BLE_GATT_CHR_F_NOTIFY },
            { .uuid = &u_data.u, .access_cb = gatt_access, .arg = (void *)2, .val_handle = &s_h_data,
              .flags = BLE_GATT_CHR_F_NOTIFY },
            { 0 },
        },
    },
    { 0 },
};

static void post_evt(const evt_t *e)
{
    if (s_evq) xQueueSend(s_evq, e, 0);
    if (s_task) xTaskNotifyGive(s_task);               // also ends a live-stream wait (store_live_wait) early
}

static void wake_task(void)
{
    evt_t e = { .type = EV_WAKE };
    post_evt(&e);
}

static void refresh_batt(void)
{
    if (!pmu_ready() || app_recording_active()) return;      // no I2C from BLE while capturing: INFO uses the cached sample
    int pct = pmu_batt_pct();
    s_batt.pct = (pct >= 0 && pct <= 100) ? (uint8_t)pct : 255;
    s_batt.mv = pmu_batt_mv();
    s_batt.charging = pmu_charging();
    s_batt.valid = true;
    S.batt_ms = now_ms();
}

// Called in the NimBLE host task: cached values and plain variables only, no PMU / I2C / flash access.
static void fill_info(uint8_t out[PROTO_INFO_SIZE])
{
    proto_info_t i = { .battery_pct = 255, .fw_version = FW_VERSION };
    if (s_batt.valid) { i.battery_pct = s_batt.pct; i.battery_mv = s_batt.mv; i.charging = s_batt.charging; }
    i.usb = app_vbus_present();
    i.buffer_full = store_is_full();
    store_pending(&i.pending_clips, &i.pending_bytes);
    proto_pack_info(out, &i);
}

// Runs in the NimBLE host task: no blocking work here, commands are queued for the bx task.
static int gatt_access(uint16_t conn, uint16_t attr, struct ble_gatt_access_ctxt *ctxt, void *arg)
{
    uintptr_t which = (uintptr_t)arg;
    if (which == 0 && ctxt->op == BLE_GATT_ACCESS_OP_READ_CHR) {
        uint8_t b[PROTO_INFO_SIZE];
        fill_info(b);
        return os_mbuf_append(ctxt->om, b, sizeof b) == 0 ? 0 : BLE_ATT_ERR_INSUFFICIENT_RES;
    }
    if (which == 1 && ctxt->op == BLE_GATT_ACCESS_OP_WRITE_CHR) {
        uint8_t b[PROTO_MAX_CMD_SIZE + 8];
        uint16_t n = OS_MBUF_PKTLEN(ctxt->om);
        if (n > sizeof b) n = sizeof b;
        if (os_mbuf_copydata(ctxt->om, 0, n, b) != 0) return BLE_ATT_ERR_UNLIKELY;
        proto_cmd_t c;
        evt_t e = { .conn = conn, .hgen = s_host_gen };
        e.ord = __atomic_add_fetch(&s_ord, 1, __ATOMIC_SEQ_CST);    // arrival order, fixed here (not when the bx task gets to it)
        if (proto_parse_cmd(b, n, &c) == 0) { e.type = EV_CMD; e.op = c.op; e.arg = c.arg; }
        else e.type = EV_BAD_CMD;
        if (!s_evq || xQueueSend(s_evq, &e, 0) != pdTRUE) return BLE_ATT_ERR_INSUFFICIENT_RES;   // the write fails visibly
        return 0;
    }
    return BLE_ATT_ERR_READ_NOT_PERMITTED;
}

// ---------------------------------------------------------------- GAP

static int gap_event(struct ble_gap_event *ev, void *arg)
{
    evt_t e = { 0 };
    switch (ev->type) {
    case BLE_GAP_EVENT_CONNECT:
        s_adv_on = false;                                  // a connectable advertiser stops on connect (and after a failed attempt)
        s_adv_fast = false;
        if (ev->connect.status == 0) {
            if (s_lat.t_press_us && !s_lat.t_connect_us) s_lat.t_connect_us = esp_timer_get_time();
            s_host_gen++;                                  // (before the handle is published: the session reads the generation after the handle)
            s_host_conn = ev->connect.conn_handle;
            // Data length extension. HCI-issuing calls are made HERE (NimBLE host task) or marshalled to it, never from
            // the bx task: from another task they invert the ble_hs lock / HCI mutex order against the host's SM code.
            ble_gap_set_data_len(ev->connect.conn_handle, 251, 2120);
        }
        wake_task();                                       // (a lost wake-up is harmless: the bx task polls the link state)
        break;
    case BLE_GAP_EVENT_DISCONNECT:
        s_st.last_disc_reason = ev->disconnect.reason;     // HCI reason (0x08 supervision timeout, 0x13 remote, 0x16 local ...)
        if (ev->disconnect.conn.conn_handle == s_host_conn) s_host_conn = BLE_HS_CONN_HANDLE_NONE;
        s_host_gen++;
        wake_task();
        break;
    case BLE_GAP_EVENT_ADV_COMPLETE:
        s_adv_on = false;
        s_adv_fast = false;
        wake_task();
        break;
    case BLE_GAP_EVENT_REPEAT_PAIRING: {
        // The phone pairs again although we still hold a bond for it (it forgot ours): drop the old bond and retry.
        struct ble_gap_conn_desc d;
        if (ble_gap_conn_find(ev->repeat_pairing.conn_handle, &d) == 0) ble_store_util_delete_peer(&d.peer_id_addr);
        return BLE_GAP_REPEAT_PAIRING_RETRY;
    }
    case BLE_GAP_EVENT_SUBSCRIBE:
        e.type = EV_SUBSCRIBE; e.conn = ev->subscribe.conn_handle; e.arg = ev->subscribe.cur_notify;
        e.op = ev->subscribe.attr_handle == s_h_data ? 1 : 0;
        post_evt(&e);
        break;
    case BLE_GAP_EVENT_PHY_UPDATE_COMPLETE:
        if (ev->phy_updated.status == 0) { s_st.phy_tx = ev->phy_updated.tx_phy; s_st.phy_rx = ev->phy_updated.rx_phy; }
        break;
    default:
        break;
    }
    return 0;
}

static void on_reset(int reason) { (void)reason; }

// Runs in the NimBLE host task once host and controller are synchronised. Everything that issues HCI commands during
// bring-up (advertising data, default PHYs) is done here.
static void on_sync(void)
{
    ble_hs_util_ensure_addr(0);
    int rc = ble_hs_id_infer_auto(0, &s_own_addr_type);
    if (rc == 0) {
        // advertisement = flags + complete 128-bit service UUID; scan response = complete local name
        struct ble_hs_adv_fields f;
        memset(&f, 0, sizeof f);
        f.flags = BLE_HS_ADV_F_DISC_GEN | BLE_HS_ADV_F_BREDR_UNSUP;
        f.uuids128 = &u_svc;
        f.num_uuids128 = 1;
        f.uuids128_is_complete = 1;
        rc = ble_gap_adv_set_fields(&f);
        struct ble_hs_adv_fields r;
        memset(&r, 0, sizeof r);
        r.name = (const uint8_t *)BLE_DEVICE_NAME;
        r.name_len = (uint8_t)strlen(BLE_DEVICE_NAME);
        r.name_is_complete = 1;
        if (rc == 0) rc = ble_gap_adv_rsp_set_fields(&r);
        ble_gap_set_prefered_default_le_phy(BLE_GAP_LE_PHY_1M_MASK | BLE_GAP_LE_PHY_2M_MASK,
                                            BLE_GAP_LE_PHY_1M_MASK | BLE_GAP_LE_PHY_2M_MASK);   // accept the phone's 2M request
    }
    s_sync_rc = rc;
    s_st.last_err = rc;
    xSemaphoreGive(s_sync_sem);
}

static volatile bool s_host_exit;            // set (by an event run in the host task) to leave the loop below
static SemaphoreHandle_t s_stop_sem;         // given by the host-stop completion callback
static StaticSemaphore_t s_stop_sem_buf;
static struct ble_hs_stop_listener s_stop_lsn;

// nimble_port_run() equivalent that can also be left by our own event: nimble_port_stop() would have to run
// ble_hs_stop() (HCI commands: advertising disable, terminate) in the CALLER's task, i.e. the bx task, and then waits for
// its private stop event without a timeout. Here the stop runs in this task (see hc_stop_begin) and the wait is bounded.
static void host_task(void *arg)
{
    struct ble_npl_eventq *q = nimble_port_get_dflt_eventq();
    while (!s_host_exit) {
        struct ble_npl_event *ev = ble_npl_eventq_get(q, BLE_NPL_TIME_FOREVER);
        if (ev) ble_npl_event_run(ev);
    }
    s_host_task_done = true;
    nimble_port_freertos_deinit();
}

// ---- Marshalling onto the NimBLE host task.
// NimBLE APIs that issue HCI commands (ble_gap_adv_start/stop, ble_gap_terminate, ble_gap_set_data_len, PHY / connection
// parameter updates, ...) hold the HCI mutex while they wait for the controller's ack, and the ack path needs ble_hs_lock.
// The host task's own SM code takes those two locks in the opposite order, so calling them from the bx task can deadlock
// (observed on hardware). All of them therefore run in the host task: either directly inside GAP callbacks, or through
// host_call(), which posts an event to the host's default event queue and waits (bounded) for it.
static struct {
    int (*fn)(uintptr_t, uintptr_t);
    uintptr_t a, b;
    volatile int rc;
    volatile bool busy;
    SemaphoreHandle_t done;
    StaticSemaphore_t done_buf;
    struct ble_npl_event ev;
    bool ev_ready;               // ev owns a block of the CURRENT NimBLE event pool (the pool is rebuilt on every bring-up)
} HC;

static void hc_run(struct ble_npl_event *ev)
{
    (void)ev;
    HC.rc = HC.fn(HC.a, HC.b);
    HC.busy = false;
    xSemaphoreGive(HC.done);
}

static int host_call(int (*fn)(uintptr_t, uintptr_t), uintptr_t a, uintptr_t b, uint32_t timeout_ms)
{
    if (s_state != ST_UP && s_state != ST_STOPPING && s_state != ST_STARTING) return BLE_HS_ENOTSYNCED;
    if (HC.busy) return BLE_HS_EBUSY;                  // an earlier call timed out and is still queued: never overlap
    if (!HC.done) HC.done = xSemaphoreCreateBinaryStatic(&HC.done_buf);
    HC.fn = fn; HC.a = a; HC.b = b; HC.busy = true;
    xSemaphoreTake(HC.done, 0);
    // NimBLE's event keeps a block of its event pool: initialise it once per bring-up (a stale one from before a
    // tear-down points into freed memory), release it again before the stack is deinitialised (see stop_stack()).
    if (!HC.ev_ready) { memset(&HC.ev, 0, sizeof HC.ev); HC.ev_ready = true; }
    ble_npl_event_init(&HC.ev, hc_run, NULL);
    ble_npl_eventq_put(nimble_port_get_dflt_eventq(), &HC.ev);
    if (xSemaphoreTake(HC.done, pdMS_TO_TICKS(timeout_ms)) != pdTRUE) { s_st.hc_timeouts++; return -1; }
    return HC.rc;
}

// (these run in the host task)
static bool fast_active(uint32_t now) { return s_fast_until_ms && (int32_t)(s_fast_until_ms - now) > 0; }

// Fast interval (20-30 ms) for the first ADV_FAST_S after a press: the advertisement then ends by itself
// (BLE_GAP_EVENT_ADV_COMPLETE) and the bx task restarts it at the normal interval.
static int hc_adv_start(uintptr_t a, uintptr_t b)
{
    (void)a; (void)b;
    uint32_t now = now_ms();
    bool fast = fast_active(now);
    struct ble_gap_adv_params ap;
    memset(&ap, 0, sizeof ap);
    ap.conn_mode = BLE_GAP_CONN_MODE_UND;
    ap.disc_mode = BLE_GAP_DISC_MODE_GEN;
    ap.itvl_min = BLE_GAP_ADV_ITVL_MS(fast ? ADV_FAST_ITVL_MIN_MS : ADV_INTERVAL_MS);
    ap.itvl_max = BLE_GAP_ADV_ITVL_MS(fast ? ADV_FAST_ITVL_MAX_MS : ADV_INTERVAL_MS);
    int32_t dur = fast ? (int32_t)(s_fast_until_ms - now) : BLE_HS_FOREVER;
    int rc = ble_gap_adv_start(s_own_addr_type, NULL, dur, &ap, gap_event, NULL);
    if (rc == 0 || rc == BLE_HS_EALREADY) {
        s_adv_on = true;
        s_adv_fast = fast;
        if (s_lat.t_press_us && !s_lat.t_adv_start_us) s_lat.t_adv_start_us = esp_timer_get_time();
        return 0;
    }
    return rc;
}

static int hc_adv_stop(uintptr_t a, uintptr_t b)
{
    (void)a; (void)b;
    int rc = ble_gap_adv_stop();
    s_adv_on = false;
    s_adv_fast = false;
    return rc;
}

static int hc_terminate(uintptr_t handle, uintptr_t b)
{
    (void)b;
    return ble_gap_terminate((uint16_t)handle, BLE_ERR_REM_USER_CONN_TERM);
}

static void stop_done_cb(int status, void *arg)
{
    (void)status; (void)arg;
    xSemaphoreGive(s_stop_sem);
}

// Host-task side of the shutdown: ble_hs_stop() aborts GAP procedures (advertising disable HCI command) and terminates
// links; its completion callback gives s_stop_sem.
static int hc_stop_begin(uintptr_t a, uintptr_t b)
{
    (void)a; (void)b;
    xSemaphoreTake(s_stop_sem, 0);
    int rc = ble_hs_stop(&s_stop_lsn, stop_done_cb, NULL);
    if (rc == BLE_HS_EALREADY) { xSemaphoreGive(s_stop_sem); return 0; }     // host already off
    return rc;
}

static int hc_host_exit(uintptr_t a, uintptr_t b)
{
    (void)a; (void)b;
    s_host_exit = true;                    // host_task() leaves its loop right after this event returns
    s_adv_on = false;
    return 0;
}

static int hc_store_clear(uintptr_t a, uintptr_t b)
{
    (void)a; (void)b;
    return ble_store_clear();
}

static void start_adv(void)
{
    int rc = host_call(hc_adv_start, 0, 0, 2000);
    if (rc != 0) {
        s_st.last_err = rc;
        s_adv_retry_ms = now_ms() + 1000;
    }
}

// ---------------------------------------------------------------- bring-up / tear-down

static void pump_events(void);
static void handle_event(const evt_t *e);
static void flush_acks(bool force);
static void end_session(void);

// After the host is stopped nothing may reach it any more: the controller task keeps delivering HCI events until
// esp_bt_controller_disable(), and nimble_port_deinit() frees the host's pools BEFORE it disables the controller. This
// callback table swallows everything (installed once the host is stopped, before its structures are freed).
static int vhci_drop_rx(uint8_t *data, uint16_t len) { (void)data; (void)len; return 0; }
static void vhci_drop_tx_ready(void) { }
static const esp_vhci_host_callback_t s_vhci_drop = { .notify_host_send_available = vhci_drop_tx_ready, .notify_host_recv = vhci_drop_rx };

static struct { bool stop_begun, host_stopped, dropped, deinit_done; } SK;    // progress of the current shutdown (retry-safe)

// Orderly shutdown: stop the host (terminates links, waits for the disconnects), fence off the controller->host path,
// then deinit host + controller. host_running = nimble_port_freertos_init() was called. true only if every step succeeded.
static bool stop_stack(bool host_running)
{
    if (host_running && !SK.host_stopped) {
        // 1. the host task starts its own shutdown (HCI from the host task only); 2. we wait for it with a bound; 3. the host
        // task is told to leave its loop. Any failure leaves the stack up: the caller marks BLE broken, and the only way out
        // is a TIMED deep sleep / reboot (bx_sleep_timer_s never lets a broken stack sleep untimed).
        if (!SK.stop_begun) {
            int rc = host_call(hc_stop_begin, 0, 0, 3000);
            if (rc != 0) { s_st.last_err = rc; esp_rom_printf("BX: host stop begin failed rc=%d\n", rc); return false; }
            SK.stop_begun = true;
        }
        if (xSemaphoreTake(s_stop_sem, pdMS_TO_TICKS(BLE_STOP_WAIT_MS)) != pdTRUE) {
            s_st.last_err = -2; esp_rom_printf("BX: host stop timed out\n"); return false;
        }
        int rc = host_call(hc_host_exit, 0, 0, 2000);
        if (rc != 0) { s_st.last_err = rc; esp_rom_printf("BX: host exit failed rc=%d\n", rc); return false; }
        SK.host_stopped = true;
        for (int i = 0; i < 100 && !s_host_task_done; i++) vTaskDelay(1);    // the host task exits and deletes itself
        vTaskDelay(pdMS_TO_TICKS(20));
        if (HC.ev_ready && !HC.busy) { ble_npl_event_deinit(&HC.ev); HC.ev_ready = false; }   // pool block back before the pool goes
    }
    if (!SK.dropped) { esp_vhci_host_register_callback(&s_vhci_drop); SK.dropped = true; }
    if (!SK.deinit_done) {
        esp_err_t e = ESP_FAIL;
        for (int i = 0; i < 3 && e != ESP_OK; i++) {
            e = nimble_port_deinit();
            if (e != ESP_OK) vTaskDelay(pdMS_TO_TICKS(100));
        }
        if (e != ESP_OK) { s_st.last_err = (int)e; esp_rom_printf("BX: nimble_port_deinit failed e=%d\n", (int)e); return false; }
        SK.deinit_done = true;
    }
    return true;
}

static bool bring_up(void)
{
    s_state = ST_STARTING;
    s_st.bringups++;
    memcpy(u_svc.value, PROTO_UUID_SERVICE, 16);   u_svc.u.type = BLE_UUID_TYPE_128;
    memcpy(u_info.value, PROTO_UUID_INFO, 16);     u_info.u.type = BLE_UUID_TYPE_128;
    memcpy(u_ctrl.value, PROTO_UUID_CONTROL, 16);  u_ctrl.u.type = BLE_UUID_TYPE_128;
    memcpy(u_data.value, PROTO_UUID_DATA, 16);     u_data.u.type = BLE_UUID_TYPE_128;

    s_rd = malloc(RD_BYTES);
    s_idx = calloc(BLE_INDEX_MAX, sizeof(ientry_t));
    if (!s_rd || !s_idx) { s_st.last_err = ESP_ERR_NO_MEM; goto fail_mem; }
    nvs_flash_init();                              // PHY calibration data lives in NVS (already initialised after a store open)

    memset(&SK, 0, sizeof SK);
    s_host_task_done = false;
    s_host_exit = false;
    HC.ev_ready = false;                           // (any event of the previous stack died with its pool)
    HC.busy = false;
    esp_err_t e = nimble_port_init();
    if (e != ESP_OK) { s_st.last_err = (int)e; goto fail_mem; }

    ble_hs_cfg.reset_cb = on_reset;
    ble_hs_cfg.sync_cb = on_sync;
    ble_hs_cfg.store_status_cb = ble_store_util_status_rr;   // bond store full: drop the oldest bond
    // Bonding: Just Works (no I/O, no MITM), LE Secure Connections, ENC + ID keys both ways, persisted in NVS. The
    // PHONE initiates pairing / encryption (CompanionDeviceManager bonds at association, later links just encrypt);
    // the watch never requires it and the GATT characteristics stay open (no security flags).
    ble_hs_cfg.sm_io_cap = BLE_HS_IO_NO_INPUT_OUTPUT;
    ble_hs_cfg.sm_bonding = 1;
    ble_hs_cfg.sm_mitm = 0;
    ble_hs_cfg.sm_sc = 1;
    ble_hs_cfg.sm_our_key_dist = BLE_SM_PAIR_KEY_DIST_ENC | BLE_SM_PAIR_KEY_DIST_ID;
    ble_hs_cfg.sm_their_key_dist = BLE_SM_PAIR_KEY_DIST_ENC | BLE_SM_PAIR_KEY_DIST_ID;
    ble_store_config_init();                             // NVS-backed store ("nimble_bond" namespace, separate from our "tw")

    ble_svc_gap_init();
    ble_svc_gatt_init();
    int rc = ble_gatts_count_cfg(s_svcs);
    if (rc == 0) rc = ble_gatts_add_svcs(s_svcs);
    if (rc != 0) { s_st.last_err = rc; goto fail_port; }
    ble_svc_gap_device_name_set(BLE_DEVICE_NAME);
    ble_att_set_preferred_mtu(517);

    xSemaphoreTake(s_sync_sem, 0);
    s_sync_rc = -1;
    s_host_conn = BLE_HS_CONN_HANDLE_NONE;
    s_adv_on = false;
    nimble_port_freertos_init(host_task);
    if (xSemaphoreTake(s_sync_sem, pdMS_TO_TICKS(3000)) != pdTRUE) { s_st.last_err = -1; goto fail_host; }
    if (s_sync_rc != 0) { s_st.last_err = s_sync_rc; goto fail_host; }       // advertising data / address setup failed (host task)

    memset(&S, 0, sizeof S);
    s_adv_retry_ms = 0;
    s_state = ST_UP;
    return true;

fail_host:
    if (!stop_stack(true)) { s_state = ST_BROKEN; return false; }
    goto fail_free;
fail_port:
    if (!stop_stack(false)) { s_state = ST_BROKEN; return false; }
fail_mem:
fail_free:
    free(s_rd); s_rd = NULL;
    free(s_idx); s_idx = NULL;
    s_state = ST_OFF;
    s_retry_ms = now_ms() + BRINGUP_RETRY_MS;
    return false;
}

static bool link_up(void) { return S.connected || s_host_conn != BLE_HS_CONN_HANDLE_NONE; }

// Never entered while a link is up unless the console asked for it (policy: connected => wanted). Order: stop advertising,
// terminate any link and WAIT for the host to see the disconnect, then stop the host and deinit (stop_stack); only then
// are our buffers freed.
static void tear_down(const char *why)
{
    s_state = ST_STOPPING;
    s_st.last_teardown = why;
    esp_rom_printf("BX: tear_down why=%s connected=%d host_conn=%d adv=%d\n", why, S.connected, (int)s_host_conn, s_adv_on);
    flush_acks(false);                                        // acknowledged clips are marked before the link goes away (not under a recording)
    if (s_adv_on) host_call(hc_adv_stop, 0, 0, 2000);         // no new connection can be accepted from here on
    uint16_t h = s_host_conn != BLE_HS_CONN_HANDLE_NONE ? s_host_conn : s_conn;
    if (h != BLE_HS_CONN_HANDLE_NONE) {
        host_call(hc_terminate, h, 0, 2000);
        for (int i = 0; i < 300 && s_host_conn != BLE_HS_CONN_HANDLE_NONE; i++) vTaskDelay(pdMS_TO_TICKS(10));
        if (s_host_conn != BLE_HS_CONN_HANDLE_NONE) esp_rom_printf("BX: link still up after terminate; nimble_port_stop will drop it\n");
    }
    if (S.connected) end_session();
    if (!stop_stack(true)) {
        // Controller/host did not come down cleanly: no further bring-ups; sleep is allowed but only timed (bx_sleep_timer_s).
        s_state = ST_BROKEN;
        app_wake();
        return;
    }
    free(s_rd); s_rd = NULL;
    free(s_idx); s_idx = NULL;
    S.connected = false;
    s_conn = BLE_HS_CONN_HANDLE_NONE;
    s_host_conn = BLE_HS_CONN_HANDLE_NONE;
    s_adv_on = false;
    evt_t e;
    while (xQueueReceive(s_evq, &e, 0) == pdTRUE) { }        // drop stale events
    s_state = ST_OFF;
    app_wake();
}

// ---------------------------------------------------------------- notifications

static void terminate_link(void)
{
    if (s_conn != BLE_HS_CONN_HANDLE_NONE) host_call(hc_terminate, s_conn, 0, 1000);
}

// The host says the link is gone although no disconnect was seen: reconcile with the host's own table.
static void link_gone(void)
{
    if (s_conn == BLE_HS_CONN_HANDLE_NONE) return;
    struct ble_gap_conn_desc d;
    if (ble_gap_conn_find(s_conn, &d) != 0) {
        if (s_host_conn == s_conn) s_host_conn = BLE_HS_CONN_HANDLE_NONE;
        s_st.link_resets++;
        end_session();
    }
}

// Queues one notification. Retries on mbuf / flow-control exhaustion (never drops or reorders); false = link gone.
// A successful notification counts as session activity.
static bool tx(uint16_t attr, const uint8_t *buf, uint16_t len)
{
    uint32_t t0 = now_ms();
    for (;;) {
        g_bx_heartbeat++;
        if (!S.connected || s_conn == BLE_HS_CONN_HANDLE_NONE) return false;
        int rc = BLE_HS_ENOMEM;
        // Never drain the mbuf pool completely: the host needs a few blocks to answer the central's writes (ATT responses);
        // a slow central (Windows) otherwise leaves its own RESEND / ACK writes unanswered until the transfer ends.
        struct os_mbuf *om = os_msys_num_free() >= BLE_TX_MBUF_RESERVE ? ble_hs_mbuf_from_flat(buf, len) : NULL;
        if (om) {
            rc = ble_gatts_notify_custom(s_conn, attr, om);          // consumes om
            if (rc == 0) { S.last_act_ms = now_ms(); return true; }
        }
        if (rc == BLE_HS_ENOMEM || rc == BLE_HS_EAGAIN || rc == BLE_HS_EBUSY) {
            s_st.enomem_retries++;
            if (now_ms() - t0 > s_lat.max_tx_stall_ms) s_lat.max_tx_stall_ms = now_ms() - t0;
            if (now_ms() - t0 > NOTIFY_STUCK_MS) { s_st.tx_fail++; terminate_link(); return false; }
            vTaskDelay(1);                                           // pool drains as the controller sends; poll every tick
            continue;
        }
        s_st.tx_fail++;
        if (rc == BLE_HS_ENOTCONN || rc == BLE_HS_EDISABLED) link_gone();
        else terminate_link();
        return false;
    }
}

static bool tx_ctrl(const uint8_t *b, size_t n) { return tx(s_h_ctrl, b, (uint16_t)n); }

static bool send_error(uint8_t code)
{
    uint8_t b[PROTO_ERROR_SIZE];
    size_t n = proto_build_error(b, code);
    return tx_ctrl(b, n);
}

// ---------------------------------------------------------------- clip index (this session)

// Safe point only (no entry pointers held): drop ACKed entries, then evict the oldest already-sent ones so the scan
// can always advance (an evicted clip stays pending on the watch; a late ACK for it is ignored and it is re-sent next time).
static void idx_make_room(void)
{
    uint16_t w = 0;
    for (uint16_t i = 0; i < S.idx_n; i++) if (s_idx[i].st != IS_ACKED) s_idx[w++] = s_idx[i];
    S.idx_n = w;
    if (S.idx_n < BLE_INDEX_MAX - 2 * IDX_RESERVE) return;
    uint16_t want = BLE_INDEX_MAX / 4, freed = 0;
    w = 0;
    for (uint16_t i = 0; i < S.idx_n; i++) {
        const ientry_t *e = &s_idx[i];
        bool evict = freed < want && (e->st == IS_SENT || e->st == IS_FAILED) && !e->resend;
        if (evict) freed++; else s_idx[w++] = s_idx[i];
    }
    S.idx_n = w;
}

static ientry_t *idx_find(uint32_t seq)
{
    for (uint16_t i = 0; i < S.idx_n; i++) if (s_idx[i].seq == seq) return &s_idx[i];
    return NULL;
}

// Oldest pending clip, except that clips begun after START (pressed during this session) go first: a press never waits
// behind the whole backlog (the clip in flight always finishes first).
static ientry_t *idx_next_pending(void)
{
    ientry_t *first = NULL;
    for (uint16_t i = 0; i < S.idx_n; i++) {
        ientry_t *e = &s_idx[i];
        if (e->st != IS_PENDING) continue;
        if (proto_live_first(S.start_seq, e->seq)) return e;
        if (!first) first = e;
    }
    return first;
}

// A RESEND to serve now. A live clip's RESEND waits for its CLIP_END; an entry whose length is not known (aborted live
// clip) is resolved against the verified FINAL header first (generation, seq, offset, length) and stays pending while the
// clip is still being recorded; it is dropped only if the clip genuinely does not exist (never committed / erased).
static ientry_t *idx_next_resend(void)
{
    for (uint16_t i = 0; i < S.idx_n; i++) {
        ientry_t *e = &s_idx[i];
        if (!e->resend || e->st == IS_LIVE) continue;
        if (e->len == LEN_UNKNOWN) {
            clip_info_t ci;
            esp_err_t r = store_clip_final(e->gen, e->seq, e->off, &ci);
            if (r == ESP_OK) { e->len = ci.len; e->rate = ci.rate; e->start = ci.start_unix; }
            else {
                if (r == ESP_ERR_NOT_FOUND) {                  // genuinely gone: the phone must not wait for it
                    e->resend = false;
                    send_error(PROTO_ERR_FLASH_READ);
                }
                continue;
            }
        }
        return e;
    }
    return NULL;
}

static ientry_t *idx_add(const clip_info_t *ci, uint8_t st)
{
    if (S.idx_n >= BLE_INDEX_MAX) return NULL;             // never compacts: callers may hold entry pointers
    ientry_t *e = &s_idx[S.idx_n++];
    memset(e, 0, sizeof *e);
    e->off = ci->off; e->seq = ci->seq; e->len = ci->len; e->rate = ci->rate; e->start = ci->start_unix;
    e->gen = S.gen_seen; e->st = st;
    return e;
}

// Pick up clips committed since the last scan (also the very first scan of a session). Oldest first.
static void idx_refresh(void)
{
    if (S.scan_blocked) return;
    store_info_t si;
    store_info(&si);
    if (si.generation != S.gen_seen) {                 // erase-all happened: everything we knew is gone
        S.gen_seen = si.generation;
        S.idx_n = 0;
        S.scan_cur = 0;
    }
    if (S.idx_n > BLE_INDEX_MAX - 2 * IDX_RESERVE) idx_make_room();
    while (S.scan_cur < si.wp && S.idx_n < BLE_INDEX_MAX - IDX_RESERVE) {
        clip_info_t ci;
        store_iter_t it = store_iter(&S.scan_cur, si.wp, &ci);
        if (it == ITER_OK) {
            // bit still set = not acknowledged yet. A clip already known (streamed live) is not added again.
            if ((ci.flags & CLIP_FLAG_TRANSFERRED) && !idx_find(ci.seq)) idx_add(&ci, IS_PENDING);
        } else {
            if (it == ITER_ERR) {                      // unreadable / corrupt header: cannot go past it this session
                S.scan_blocked = true;
                s_st.scan_errs++;
                send_error(PROTO_ERR_FLASH_READ);
            }
            break;
        }
    }
}

static bool idx_complete(void)
{
    if (S.scan_blocked) return true;
    store_info_t si;
    store_info(&si);
    return S.scan_cur >= si.wp;
}

// ---------------------------------------------------------------- session

static void pump_events(void)
{
    evt_t e;
    while (xQueueReceive(s_evq, &e, 0) == pdTRUE) handle_event(&e);
}

// A recording is in flight but its clip has not begun yet (the writer waits for MIN_CLIP_MS of audio first, a tap never
// becomes a clip) or a crown is still held after the clip ended. Nothing to send: keep the phone's 30 s inactivity timer
// alive with ERROR(busy) (protocol: at least every 5 s) and wait for the writer (task notification, bounded).
static void live_idle_wait(void)
{
    S.paused = true;
    if (now_ms() - S.last_act_ms >= BLE_BUSY_PERIOD_MS && send_error(PROTO_ERR_BUSY)) s_st.busy_sent++;
    store_live_wait(BLE_LIVE_WAIT_MS);
    S.paused = false;
}

// Streams `bytes` (already in s_rd) as DATA notifications starting at stream offset `off`. false = link gone.
static bool tx_data(uint32_t off, size_t bytes, size_t payload)
{
    for (size_t p = 0; p < bytes;) {
        size_t k = bytes - p < payload ? bytes - p : payload;
        proto_build_data_hdr(s_tx, off + (uint32_t)p);
        memcpy(s_tx + PROTO_DATA_HDR_SIZE, s_rd + p, k);
        if (!S.t_first_us) S.t_first_us = esp_timer_get_time();
        if (!tx(s_h_data, s_tx, (uint16_t)(PROTO_DATA_HDR_SIZE + k))) return false;
        S.t_last_us = esp_timer_get_time();
        S.bytes += k;
        s_st.bytes_sent += (uint32_t)k;
        p += k;
    }
    return true;
}

// CLIP_END accepted for sending: take the ACK-scope mark. Only an ACK that ARRIVED after this point counts.
static void mark_clip_end(ientry_t *e) { e->end_ord = __atomic_add_fetch(&s_ord, 1, __ATOMIC_SEQ_CST); }

// One complete clip: CLIP_BEGIN -> DATA... -> CLIP_END (a zero-length clip has no DATA). Only after CLIP_END went out does
// the entry become IS_SENT, i.e. ACK-able. Every flash read re-validates (generation, seq, offset, range) under the store
// mutex. (No pauses for a recording any more: the recorder has a 1 s DMA + 2 s ring cushion.)
static sc_t send_clip(ientry_t *e)
{
    if (e->len == LEN_UNKNOWN || e->len > 128u * 1024u * 1024u) return SC_FLASH;        // never announce a clip of unknown length as complete
    e->end_ord = 0;                                      // a (re)send: ACKs that arrived before its CLIP_END do not count
    uint8_t cb[PROTO_CLIP_BEGIN_SIZE];
    if (!tx_ctrl(cb, proto_build_clip_begin(cb, e->seq, e->rate, e->len, e->start))) return SC_LINK;
    uint32_t crc = 0, off = 0;
    while (off < e->len) {
        size_t payload = proto_data_payload(ble_att_mtu(s_conn));
        size_t rdmax = (RD_BYTES / payload) * payload;
        size_t chunk = e->len - off < rdmax ? e->len - off : rdmax;
        if (store_read_clip(e->gen, e->seq, e->off, off, s_rd, chunk) != ESP_OK) {
            s_st.read_errs++;
            e->st = IS_FAILED;                           // skipped for this session; the clip stays pending on the watch
            send_error(PROTO_ERR_FLASH_READ);
            return SC_FLASH;
        }
        crc = proto_crc32(crc, s_rd, chunk);
        if (!tx_data(off, chunk, payload)) return SC_LINK;
        off += (uint32_t)chunk;
        pump_events();                                   // ACK / RESEND
        if (!S.connected) return SC_LINK;
    }
    uint8_t ce[PROTO_CLIP_END_SIZE];
    if (!tx_ctrl(ce, proto_build_clip_end(ce, e->seq, crc))) return SC_LINK;
    mark_clip_end(e);
    if (e->st == IS_PENDING) { S.clips_sent++; s_st.clips_sent++; }
    if (e->st != IS_ACKED) e->st = IS_SENT;
    return SC_OK;
}

// ---- the clip being recorded (protocol v2): CLIP_BEGIN(0xFFFFFFFF) -> DATA as the writer commits audio (catch-up from
// flash first, then following the committed position) -> CLIP_END(crc) once the writer finalized the clip (verified header
// commit) and every byte went out. A resumable state machine (S.live_*) advanced by live_step() in bounded units (one
// <= 4 KB read + its notifications, or one <= 20 ms wait), so the outer loop keeps servicing stop / disconnect / DONE.
// Flash is only read through store_read_clip() (identity + generation + range re-checked under the store mutex, an open clip
// only below its programmed length); nothing is ever written. ERROR(flash read) = "discard the clip in progress" is sent
// only when the writer failed to commit the clip, the clip vanished (erase) or a read failed - never for a committed clip.

// Gives the live clip up: the phone is told to drop it, the entry stays (FAILED, length unknown) so the scan does not
// restart it this session; a later RESEND resolves against the final header; the clip itself stays pending on the watch.
static void live_abort(ientry_t *e, bool tell_phone)
{
    if (e) { e->st = IS_FAILED; e->len = LEN_UNKNOWN; e->resend = false; }
    S.live_active = false;
    if (tell_phone) send_error(PROTO_ERR_FLASH_READ);
}

static bool live_start(const store_live_t *lv)
{
    clip_info_t ci = { .off = lv->off, .seq = lv->seq, .rate = lv->rate, .len = LEN_UNKNOWN, .start_unix = lv->start_unix };
    ientry_t *e = idx_add(&ci, IS_LIVE);
    if (!e) { idx_make_room(); e = idx_add(&ci, IS_LIVE); }
    if (!e) { terminate_link(); return false; }
    e->gen = lv->gen;
    uint8_t cb[PROTO_CLIP_BEGIN_SIZE];
    if (!tx_ctrl(cb, proto_build_clip_begin(cb, e->seq, e->rate, PROTO_LIVE_LEN, e->start))) return false;
    S.live_active = true;
    S.live_seq = lv->seq; S.live_gen = lv->gen; S.live_off = lv->off;
    S.live_sent = 0; S.live_crc = 0; S.live_last_committed = 0;
    S.live_caught_up = false;
    S.live_t0_ms = S.live_progress_ms = now_ms();
    s_lat.seq = e->seq;
    s_lat.bytes_sent = 0;
    s_lat.catchup_bytes = lv->committed;
    s_lat.catchup_ms = 0;
    s_lat.max_lag_bytes = 0;
    return true;
}

// One bounded unit of work. true = did work, call again at once; false = idle / waited / link gone.
static bool live_step(void)
{
    ientry_t *e = idx_find(S.live_seq);
    if (!e || e->st != IS_LIVE) { live_abort(NULL, true); return true; }       // (index reset under us: should not happen)
    uint32_t now = now_ms();

    // Where is the clip? The snapshot if it is still ours; otherwise (a newer press replaced it, or an erase invalidated it)
    // the verified final header decides: committed -> continue from the transmitted offset, vanished -> discard.
    store_live_t lv;
    uint32_t committed; bool open, ok;
    if (store_live_get(&lv) && lv.seq == S.live_seq && lv.gen == S.live_gen) {
        committed = lv.committed; open = lv.open; ok = lv.committed_ok;
    } else {
        clip_info_t ci;
        esp_err_t r = store_clip_final(S.live_gen, S.live_seq, S.live_off, &ci);
        if (r == ESP_OK) { committed = ci.len; open = false; ok = true; }
        else if (r == ESP_ERR_INVALID_STATE) { committed = S.live_sent; open = true; ok = false; }
        else { committed = S.live_sent; open = false; ok = false; }
    }
    if (committed > S.live_last_committed || !open) { S.live_last_committed = committed; S.live_progress_ms = now; }   // WRITER progress

    switch (proto_live_next(committed, S.live_sent, open, ok)) {
    case PROTO_LIVE_SEND: {
        size_t payload = proto_data_payload(ble_att_mtu(s_conn));
        size_t rdmax = (RD_BYTES / payload) * payload;
        size_t n = proto_live_chunk(committed, S.live_sent, rdmax);
        if (S.live_caught_up) {
            uint32_t lag = (committed & ~1u) - S.live_sent;
            if (lag > s_lat.max_lag_bytes) s_lat.max_lag_bytes = lag;
        }
        if (store_read_clip(S.live_gen, S.live_seq, S.live_off, S.live_sent, s_rd, n) != ESP_OK) {
            s_st.read_errs++;
            live_abort(e, true);
            return true;
        }
        S.live_crc = proto_crc32(S.live_crc, s_rd, n);
        if (!tx_data(S.live_sent, n, payload)) return false;
        if (!s_lat.t_first_data_us) s_lat.t_first_data_us = esp_timer_get_time();
        S.live_sent += (uint32_t)n;
        s_lat.bytes_sent = S.live_sent;
        return true;
    }
    case PROTO_LIVE_WAIT:
        if (!S.live_caught_up) { S.live_caught_up = true; s_lat.catchup_ms = now - S.live_t0_ms; }
        if (now - S.live_progress_ms > LIVE_STALL_MS) {                    // the writer stopped: not BLE traffic, not a reason to stay up
            S.live_stalled = true;
            live_abort(e, true);
            return true;
        }
        if (now - S.last_act_ms >= BLE_BUSY_PERIOD_MS && send_error(PROTO_ERR_BUSY)) s_st.busy_sent++;
        store_live_wait(BLE_LIVE_WAIT_MS);
        return false;
    case PROTO_LIVE_END: {
        uint8_t ce[PROTO_CLIP_END_SIZE];
        if (!tx_ctrl(ce, proto_build_clip_end(ce, S.live_seq, S.live_crc))) return false;
        mark_clip_end(e);
        s_lat.t_clip_end_us = esp_timer_get_time();
        s_live_clips++;
        S.clips_sent++; s_st.clips_sent++;
        e->len = S.live_sent;
        e->st = IS_SENT;                                 // ACK-able from now on; the scan will not add it again (idx_find)
        S.live_active = false;
        return true;
    }
    case PROTO_LIVE_DISCARD:
    default:
        live_abort(e, true);
        return true;
    }
}

// Write the queued ACKs to flash (never while a recording is active unless forced: BLE does no flash writes then).
static void flush_acks(bool force)
{
    if (!s_ackq_n || (app_recording_active() && !force)) return;
    for (uint8_t i = 0; i < s_ackq_n; i++) {
        esp_err_t r = store_mark_transferred(s_ackq[i].gen, s_ackq[i].seq, s_ackq[i].off);   // one checked op: generation + seq + offset
        if (r == ESP_OK) s_st.acks++;
        else if (r == ESP_ERR_NOT_FOUND) s_st.ack_ignored++;        // stale (erase / reuse): refused
        else s_st.ack_fail++;                                      // ambiguous write: counters were reconciled; the clip is simply sent again
    }
    s_ackq_n = 0;
}

// ACK scope is decided by ARRIVAL: the write must have reached the GATT callback after the CLIP_END of that clip was
// accepted for sending on this connection (e->end_ord / ord, connection generation checked in handle_event()).
static void do_ack(uint32_t seq, uint32_t ord)
{
    ientry_t *e = idx_find(seq);
    if (!e || e->st == IS_LIVE || !proto_ack_in_scope(e->end_ord, ord)) { s_st.ack_ignored++; return; }
    if (e->st == IS_ACKED) return;                       // duplicate
    if (e->st != IS_SENT) { s_st.ack_ignored++; return; }
    if (s_ackq_n >= ACKQ_MAX) flush_acks(true);
    if (s_ackq_n >= ACKQ_MAX) { s_st.ack_ignored++; return; }
    s_ackq[s_ackq_n].gen = e->gen; s_ackq[s_ackq_n].seq = e->seq; s_ackq[s_ackq_n].off = e->off;
    s_ackq_n++;
    e->st = IS_ACKED;                                    // frees its index slot logically; the flash bit follows
    if (e->seq == s_track_seq) s_track_acked = true;
    flush_acks(s_ackq_n >= ACKQ_FLUSH_AT);               // no-op during a recording below the threshold: applied afterwards
}

static void do_resend(uint32_t seq)
{
    ientry_t *e = idx_find(seq);
    if (!e) {
        clip_info_t ci;
        if (store_find_seq(seq, &ci) != ITER_OK) { send_error(PROTO_ERR_BAD_CMD); terminate_link(); return; }
        e = idx_add(&ci, IS_FAILED);                     // tracked per clip; ACK-able only once the resend completed
        if (!e) { terminate_link(); return; }            // cannot track it: fail the session visibly, never drop silently
    }
    if (e->st == IS_PENDING) return;                     // not sent yet: the normal flow will send it
    e->resend = true;                                    // (IS_LIVE: served after its CLIP_END)
    s_st.resends++;
}

static void do_set_time(uint32_t t)
{
    if (t < PROTO_UNIX_MIN || t > PROTO_UNIX_MAX || twrtc_set_unix(t) != ESP_OK) send_error(PROTO_ERR_BAD_CMD);
}

static void begin_session(uint16_t handle)
{
    flush_acks(false);                                   // leftovers of the previous session (skipped while recording)
    memset(&S, 0, sizeof S);
    S.hgen = s_host_gen;
    s_conn = handle;
    S.connected = true;
    S.last_act_ms = now_ms();
    store_info_t si;
    store_info(&si);
    S.gen_seen = si.generation;
    s_st.sessions++;
    s_st.last_result = "in progress";
    s_st.phy_tx = s_st.phy_rx = 1;
    bx_backoff_reset();                                  // a connection attempt restarts the wake back-off
    refresh_batt();
}

static void end_session(void)
{
    if (!S.connected) return;
    S.connected = false;
    s_conn = BLE_HS_CONN_HANDLE_NONE;
    s_st.last_bytes = (uint32_t)S.bytes;
    if (S.fin) {
        s_st.last_result = "completed (DONE)";
        s_st.sessions_done++;
        uint32_t c, b;
        if (store_pending(&c, &b) && c && !s_live_armed && !app_recording_active()) s_cooldown_until_ms = now_ms() + ADV_COOLDOWN_S * 1000u;
    } else {
        s_st.last_result = S.started ? "link lost mid-session" : "link closed before START";
        if (s_reconnect_ext < ADV_RECONNECT_MAX) {         // bounded per wake: short reconnect loops cannot renew advertising forever
            s_reconnect_ext++;
            uint32_t d = now_ms() + ADV_RECONNECT_S * 1000u;
            if ((int32_t)(d - s_deadline_ms) > 0) s_deadline_ms = d;
        }
    }
    app_wake();
}

// The GAP callback publishes link state in s_host_conn; make the session state follow it.
static void link_sync(void)
{
    uint16_t hc = s_host_conn;
    if (S.connected && hc != s_conn) end_session();
    if (!S.connected && hc != BLE_HS_CONN_HANDLE_NONE) begin_session(hc);
}

static void handle_event(const evt_t *e)
{
    switch (e->type) {
    case EV_SUBSCRIBE:
        if (S.connected && e->conn == s_conn) { if (e->op) S.sub_data = e->arg; else S.sub_ctrl = e->arg; }
        S.last_act_ms = now_ms();
        break;
    case EV_BAD_CMD:
        send_error(PROTO_ERR_BAD_CMD);
        break;
    case EV_WAKE:
        break;
    case EV_CMD:
        if (!S.connected || e->conn != s_conn || e->hgen != S.hgen) break;      // not this link (stale handle / older connection)
        S.last_act_ms = now_ms();
        switch (e->op) {
        case PROTO_OP_START:
            if (!S.started) {
                S.started = true;
                store_info_t si;
                store_info(&si);
                S.start_seq = si.next_seq;               // clips begun from now on were pressed during this session
            }
            refresh_batt();
            break;
        case PROTO_OP_ACK:      do_ack(e->arg, e->ord); break;
        case PROTO_OP_RESEND:   do_resend(e->arg); break;
        case PROTO_OP_SET_TIME: do_set_time(e->arg); break;
        case PROTO_OP_DONE:     S.done = true; break;
        }
        break;
    }
}

// DONE: erase only if every committed clip is acknowledged and nothing is recording (the writer re-checks under the
// store mutex), then close the session. (The idle auto-reclaim in main.c does the same without needing DONE.)
static void finish_done(void)
{
    S.done = false;
    S.fin = true;
    flush_acks(false);
    uint32_t c, b;
    store_info_t si;
    store_info(&si);
    if (store_pending(&c, &b) && c == 0 && si.clips > 0 && !app_recording_active()) {
        rec_abort_topup();
        uint32_t ticket = rec_request_erase(true);
        if (ticket) {
            esp_err_t er = ESP_ERR_TIMEOUT;
            for (int i = 0; i < 500; i++) {
                if (rec_erase_poll(ticket, &er)) break;
                vTaskDelay(pdMS_TO_TICKS(10));
            }
            if (er == ESP_OK) { s_st.erases++; rec_request_topup(); }
        }
    }
    bx_backoff_reset();                                  // successful session
    terminate_link();
}

// One pass of the session state machine. true = did work and more may be possible at once (no sleeping before the next pass).
static bool session_step(void)
{
    uint32_t now = now_ms();
    if (S.done) { finish_done(); return false; }

    // No-progress deadline for EVERY state (started or not, waiting for ACKs / DONE / a full index ...). Successful
    // outbound DATA / CLIP_END / ALL_SENT and inbound commands count as progress. A recording exempts it - unless the
    // writer itself stalled (then nothing legitimate is keeping the session open).
    if (now - S.last_act_ms > BLE_SESSION_IDLE_S * 1000u && (!app_recording_active() || S.live_stalled)) {
        s_st.last_result = "idle timeout";
        terminate_link();
        S.last_act_ms = now;
    }
    if (now - S.link_chk_ms > 1000u) {                   // reconcile with the host's connection table
        S.link_chk_ms = now;
        link_gone();
        if (!S.connected) return false;
    }
    if (now - S.batt_ms > BATT_REFRESH_MS) refresh_batt();
    flush_acks(false);
    if (!S.started) return false;

    // Keep-alive whenever nothing was sent for a while although the transfer is not finished (blocked index, waiting for
    // a recording ...): the phone abandons a silent session after 30 s. (The live stream has its own, writer-aware one.)
    if (!S.all_sent && !S.live_active && now - S.last_act_ms >= BLE_BUSY_PERIOD_MS && send_error(PROTO_ERR_BUSY)) s_st.busy_sent++;

    if (S.live_active) return live_step();               // a growing clip owns the DATA stream until its CLIP_END / abort

    // RESEND: tracked per clip, served even after ALL_SENT; a fresh CLIP_BEGIN..CLIP_END, no second ALL_SENT.
    ientry_t *r = idx_next_resend();
    if (r) {
        r->resend = false;
        if (send_clip(r) == SC_FLASH) terminate_link();        // Android would wait for this clip forever: end the session visibly
        return true;                                           // (send_clip makes the entry IS_SENT, i.e. ACK-able, once CLIP_END went out)
    }

    // After ALL_SENT the clip stream is closed: only RESENDs; later recordings wait for the next session.
    if (S.all_sent) return false;

    // Order (protocol v2): the clip in flight finishes first; a clip pressed during this session then goes next (also ahead
    // of the remaining backlog); otherwise complete pending clips oldest first, then the clip being recorded.
    store_live_t lv;
    bool live_new = store_live_get(&lv) && lv.open && lv.gen == S.gen_seen && !idx_find(lv.seq);
    if (live_new && proto_live_first(S.start_seq, lv.seq)) return live_start(&lv);
    idx_refresh();
    ientry_t *e = idx_next_pending();
    if (e) { send_clip(e); return true; }
    if (!idx_complete()) return false;                         // index still filling; the no-progress deadline above applies
    live_new = store_live_get(&lv) && lv.open && lv.gen == S.gen_seen && !idx_find(lv.seq);
    if (live_new) return live_start(&lv);
    if (app_recording_active()) { live_idle_wait(); return false; }   // recording, clip not begun yet (or crown still held): wait, keep-alive

    // Cutoff: nothing recording or in flight, nothing pending. Re-check right before announcing so a clip committed
    // (or begun) since the scan is still included.
    idx_refresh();
    if (idx_next_pending()) return true;
    if (store_live_get(&lv) && lv.open && !idx_find(lv.seq)) return true;
    if (app_recording_active()) return false;
    refresh_batt();                                            // INFO is read right after ALL_SENT
    uint8_t b[PROTO_ALL_SENT_SIZE];
    if (tx_ctrl(b, proto_build_all_sent(b, S.clips_sent))) {
        S.all_sent = true;                                     // (tx() refreshed last_act_ms: fresh housekeeping deadline)
        int64_t dt = S.t_last_us - S.t_first_us - S.pause_us;
        if (dt > 0 && S.bytes) s_st.last_rate_Bps = (uint32_t)((uint64_t)S.bytes * 1000000u / (uint64_t)dt);
        s_st.last_bytes = (uint32_t)S.bytes;
    }
    return true;
}

// ---------------------------------------------------------------- policy + task

static bool debug_active(uint32_t now) { return s_debug_until_ms && (int32_t)(s_debug_until_ms - now) > 0; }

static proto_policy_in_t policy_in(uint32_t now)
{
    uint32_t c = 0, b = 0;
    bool ready = store_state() == STORE_READY;
    if (ready) store_pending(&c, &b);
    proto_policy_in_t p = {
        .store_ready = ready,
        .connected = S.connected || s_host_conn != BLE_HS_CONN_HANDLE_NONE,   // a link the host already has counts before the bx task serves it
        .force_stop = s_force_stop,
        .vbus = app_vbus_present(),
        .pending_clips = c ? c : (debug_active(now) ? 1u : 0u),
        .window_left_ms = (int32_t)(s_deadline_ms - now),
        .cooldown_left_ms = (int32_t)(s_cooldown_until_ms - now),
        .live = s_live_armed,
    };
    return p;
}

static void apply_request(uint32_t now)
{
    if (!s_req_window_s || store_state() == STORE_UNINIT || app_recording_active()) return;
    uint32_t w = __atomic_exchange_n(&s_req_window_s, 0, __ATOMIC_SEQ_CST);
    uint32_t d = now + w * 1000u;
    if (!s_deadline_ms || (int32_t)(d - s_deadline_ms) > 0) s_deadline_ms = d;
}

volatile uint32_t g_bx_heartbeat;            // DEBUG: bumped every bx loop pass (hang detector in main.c)

// What `ble status` shows about the live link, refreshed here so the console never takes a NimBLE host lock.
static void update_snapshot(void)
{
    s_snap.adv = s_adv_on;
    if (S.connected && s_conn != BLE_HS_CONN_HANDLE_NONE) {
        s_snap.mtu = ble_att_mtu(s_conn);
        struct ble_gap_conn_desc d;
        if (ble_gap_conn_find(s_conn, &d) == 0) s_snap.itvl = d.conn_itvl;
    } else {
        s_snap.mtu = 0;
        s_snap.itvl = 0;
    }
}

// Clear all bonds (console "ble unbond"): through the live store when BLE is up, else straight in NVS.
static void do_unbond(void)
{
    s_unbond_req = false;
    if (s_state == ST_UP) {
        host_call(hc_store_clear, 0, 0, 2000);
    } else {
        nvs_flash_init();
        nvs_handle_t h;
        if (nvs_open("nimble_bond", NVS_READWRITE, &h) == ESP_OK) { nvs_erase_all(h); nvs_commit(h); nvs_close(h); }
    }
    s_unbond_done = true;
}

static void bx_task(void *arg)
{
    for (;;) {
        g_bx_heartbeat++;
        uint32_t now = now_ms();
        apply_request(now);
        {   // failsafe: a live request whose recording vanished without a result must not keep BLE up forever
            static uint32_t rec_seen_ms;
            if (!s_live_armed || app_recording_active()) rec_seen_ms = now;
            else if (now - rec_seen_ms > 3000u) s_live_armed = false;
        }
        if (s_unbond_req) do_unbond();
        if (s_state == ST_UP) {
            flush_acks(false);
            link_sync();
            update_snapshot();
        }
        proto_policy_in_t p = policy_in(now);
        bool want = proto_policy_want_ble(&p);
        bool again = false;                                          // state changed: run the next pass without sleeping

        if (s_state == ST_OFF) {
            // A crown-press recording brings BLE up right away (live streaming); any other recording keeps it off.
            if (want && (!app_recording_active() || s_live_armed) && (int32_t)(now - s_retry_ms) >= 0) {
                uint32_t t0 = now;
                if (bring_up()) {
                    if (s_deadline_ms) s_deadline_ms += now_ms() - t0;   // the window counts from when advertising can start
                    if (s_lat.t_press_us && !s_lat.t_ble_up_us) s_lat.t_ble_up_us = esp_timer_get_time();
                    again = true;                                    // advertise right away (no 100 ms poll first)
                }
            }
        } else if (s_state == ST_UP) {
            if (!want) {
                const char *why = p.force_stop ? "force_stop" : !p.store_ready ? "store_not_ready" : !p.pending_clips ? "nothing_pending" :
                                  p.cooldown_left_ms > 0 ? "cooldown" : "window_expired";
                tear_down(why);
            }
            else if (S.connected) { if (session_step()) again = true; }
            else if (!s_adv_on && (int32_t)(now - s_adv_retry_ms) >= 0) start_adv();
            else if (s_adv_on && !link_up() && (int32_t)(now - s_adv_retry_ms) >= 0 &&
                     ((s_adv_fast && !fast_active(now)) ||        // the ABSOLUTE fast deadline passed (a stack-side restart may carry the old duration)
                      (!s_adv_fast && fast_active(now))))         // a press arrived while advertising slowly: restart fast
            { host_call(hc_adv_stop, 0, 0, 2000); again = true; }
        }

        evt_t e;
        TickType_t to = again ? 0 : (s_state == ST_UP && S.connected) ? pdMS_TO_TICKS(5) : pdMS_TO_TICKS(100);
        if (xQueueReceive(s_evq, &e, to) == pdTRUE) handle_event(&e);
    }
}

// ---------------------------------------------------------------- public API

void bx_start(void)
{
    if (s_task) return;
    s_evq = xQueueCreateStatic(24, sizeof(evt_t), s_evq_mem, &s_evq_ctl);
    s_sync_sem = xSemaphoreCreateBinaryStatic(&s_sync_sem_buf);
    s_stop_sem = xSemaphoreCreateBinaryStatic(&s_stop_sem_buf);
    s_st.state = "off";
    s_st.last_result = "none";
    xTaskCreatePinnedToCore(bx_task, "bx", 6144, NULL, PRIO_BLE, &s_task, 0);
    store_live_set_waiter(s_task);                 // the writer notifies us whenever it commits audio / ends the clip
}

void bx_live_press(void)
{
    int64_t t = esp_timer_get_time();
    memset(&s_lat, 0, sizeof s_lat);               // (clips: counted separately)
    s_lat.t_press_us = t;
    s_track_seq = 0;                               // a new recording supersedes the clip the dot was blinking for
    s_track_acked = false;
    if (s_state == ST_UP) s_lat.t_ble_up_us = t;
    if (s_host_conn != BLE_HS_CONN_HANDLE_NONE) s_lat.t_connect_us = t;
    if (s_adv_on && s_adv_fast) s_lat.t_adv_start_us = t;      // already advertising fast
    s_fast_until_ms = now_ms() + ADV_FAST_S * 1000u;
    s_cooldown_until_ms = 0;                       // a new recording deserves an advertisement even right after a session
    s_live_armed = true;
    wake_task();
}

void bx_track_clip(uint32_t seq)
{
    s_track_acked = false;
    s_track_seq = seq;
}

bool bx_transfer_acked(void) { return s_track_seq && s_track_acked; }

bool bx_transfer_waiting(void)
{
    if (!s_track_seq || s_track_acked || s_state == ST_BROKEN || s_force_stop) return false;
    if (link_up()) return true;                                          // a phone is connected: it is being transferred
    if (s_state == ST_UP || s_state == ST_STARTING)                      // advertising: only inside the window
        return s_live_armed || (int32_t)(s_deadline_ms - now_ms()) > 0;
    return false;                                                        // BLE is down: nothing is going to happen
}

void bx_live_release(void)
{
    if (s_lat.t_press_us && !s_lat.t_release_us) s_lat.t_release_us = esp_timer_get_time();
}

void bx_live_end(bool recorded)
{
    s_live_armed = false;
    if (recorded) {                                // the committed clip is pending now: advertise for the usual burst
        uint32_t d = now_ms() + ADV_BURST_S * 1000u;
        if (!s_deadline_ms || (int32_t)(d - s_deadline_ms) > 0) s_deadline_ms = d;
        s_cooldown_until_ms = 0;
    }
    wake_task();
}

void bx_request_window(uint32_t seconds)
{
    if (seconds > s_req_window_s) s_req_window_s = seconds;
    wake_task();
}

void bx_debug_advertise(uint32_t seconds)
{
    s_debug_until_ms = now_ms() + seconds * 1000u;
    s_force_stop = false;
    s_cooldown_until_ms = 0;
    if (!s_deadline_ms || (int32_t)(s_debug_until_ms - s_deadline_ms) > 0) s_deadline_ms = s_debug_until_ms;
    wake_task();
}

void bx_force_stop(void)
{
    s_force_stop = true;
    wake_task();
}

bool bx_session_active(void) { return s_state != ST_OFF && link_up(); }   // includes a link the bx task has not picked up yet

bool bx_idle(void)
{
    if (!s_task) return true;
    if (s_state == ST_BROKEN) return true;                     // cannot be fixed now; sleep is timed (bx_sleep_timer_s)
    if (s_state != ST_OFF) return false;
    if (s_force_stop) return true;
    uint32_t now = now_ms();
    if (store_state() == STORE_UNINIT) return now > 3000;      // wait (bounded) until the clip log tells us what is pending
    if (s_req_window_s) return false;                          // a request is about to be applied
    proto_policy_in_t p = policy_in(now);
    return !proto_policy_want_ble(&p);
}

uint32_t bx_sleep_timer_s(void)
{
    uint32_t c, b, t = 0;
    if (store_pending(&c, &b) && c) t = backoff_period_s(backoff_age_s());
    if (s_state == ST_BROKEN && (t == 0 || t > 30)) t = 30;    // controller left running: never an untimed sleep
    return t;
}

void bx_get_stats(bx_stats_t *o)
{
    uint32_t now = now_ms();
    *o = s_st;
    static const char *names[] = { "off", "starting", "up", "stopping", "broken" };
    int st = s_state;
    o->state = names[st >= 0 && st < 5 ? st : 0];
    o->up = st == ST_UP;
    o->advertising = st == ST_UP && s_snap.adv;
    o->connected = S.connected;
    o->started = S.started;
    o->all_sent = S.all_sent;
    o->paused = S.paused;
    o->mtu = (st == ST_UP && S.connected) ? s_snap.mtu : 0;
    o->window_left_ms = (int32_t)(s_deadline_ms - now);
    o->cooldown_left_ms = (int32_t)(s_cooldown_until_ms - now);
    if (st == ST_UP && S.connected) {
        o->conn_itvl_125us = s_snap.itvl;
        o->last_bytes = (uint32_t)S.bytes;
        int64_t dt = S.t_last_us - S.t_first_us - S.pause_us;
        if (dt > 0 && S.bytes) o->last_rate_Bps = (uint32_t)((uint64_t)S.bytes * 1000000u / (uint64_t)dt);
    }
    store_pending(&o->pending_clips, &o->pending_bytes);
    o->heap_free = (uint32_t)heap_caps_get_free_size(MALLOC_CAP_INTERNAL);
    o->heap_min = (uint32_t)heap_caps_get_minimum_free_size(MALLOC_CAP_INTERNAL);
    o->dma_free = (uint32_t)heap_caps_get_free_size(MALLOC_CAP_DMA | MALLOC_CAP_INTERNAL);
    o->dma_largest = (uint32_t)heap_caps_get_largest_free_block(MALLOC_CAP_DMA | MALLOC_CAP_INTERNAL);
    o->backoff_age_s = backoff_age_s();
    o->backoff_period_s = backoff_period_s(o->backoff_age_s);
    o->adv_fast = st == ST_UP && s_adv_on && s_adv_fast;
    o->live_armed = s_live_armed;
    o->live = s_lat;
    o->live.clips = s_live_clips;
}

// ---- bonds (console "ble bonds" / "ble unbond")

int bx_bonds(bx_bond_t *out, int max)
{
    nvs_flash_init();
    nvs_handle_t h;
    if (nvs_open("nimble_bond", NVS_READONLY, &h) != ESP_OK) return 0;      // namespace absent: no bonds
    int n = 0;
    for (int i = 0; i < 8 && n < max; i++) {
        char key[16];
        snprintf(key, sizeof key, "peer_sec_%d", i);
        struct ble_store_value_sec v;
        size_t len = sizeof v;
        if (nvs_get_blob(h, key, &v, &len) != ESP_OK || len != sizeof v) continue;
        bx_bond_t *b = &out[n++];
        b->addr_type = v.peer_addr.type;
        for (int k = 0; k < 6; k++) b->addr[k] = v.peer_addr.val[5 - k];   // print order
        b->sc = v.sc;
        b->authenticated = v.authenticated;
        b->key_size = v.key_size;
    }
    nvs_close(h);
    return n;
}

bool bx_unbond(void)
{
    if (!s_task) return false;
    s_unbond_done = false;
    s_unbond_req = true;
    wake_task();
    for (int i = 0; i < 300 && !s_unbond_done; i++) vTaskDelay(pdMS_TO_TICKS(10));
    return s_unbond_done;
}
