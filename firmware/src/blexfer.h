// BLE clip transfer (peripheral side of docs/ble-protocol.md) on NimBLE.
//
// One task ("bx", core 0, below the writer in priority) owns the whole BLE lifecycle: the controller/host are only
// brought up while there is something to send (or a session is open) and are fully stopped before deep sleep. The
// NimBLE host and controller tasks do nothing but forward events to it; flash reads/writes for BLE go through the
// store mutex and happen in this task only.
#pragma once
#include <stdint.h>
#include <stdbool.h>

extern volatile uint32_t g_bx_heartbeat;   // DEBUG hang detector

// Press -> transcript latency instrumentation (esp_timer microseconds, 0 = not reached since the last press).
typedef struct {
    int64_t  t_press_us;        // crown press confirmed (bx_live_press)
    int64_t  t_ble_up_us;       // BLE stack synced (or already up at the press)
    int64_t  t_adv_start_us;    // advertising started
    int64_t  t_connect_us;      // central connected
    int64_t  t_first_data_us;   // first DATA notification of the live clip
    int64_t  t_release_us;      // recording stopped (crown released)
    int64_t  t_clip_end_us;     // CLIP_END of the live clip sent
    uint32_t seq;               // live clip sequence number
    uint32_t bytes_sent;        // live clip bytes notified so far
    uint32_t catchup_bytes;     // backlog (committed - sent) when live streaming started
    uint32_t catchup_ms;        // time until the stream first caught up with the writer
    uint32_t max_lag_bytes;     // largest backlog seen after catching up (committed but not yet sent)
    uint32_t max_tx_stall_ms;   // longest wait for notification buffers (flow control) since the press
    uint32_t clips;             // live clips fully streamed since boot
} bx_live_stats_t;

typedef struct {
    const char *state;          // "off" / "starting" / "up" / "stopping" / "broken"
    bool     up;                // host synced
    bool     advertising;
    bool     connected;
    bool     started;           // START received in the current session
    bool     all_sent;          // ALL_SENT sent in the current session
    bool     paused;            // streaming paused for a recording
    uint16_t mtu;
    uint8_t  phy_tx, phy_rx;    // 1 = 1M, 2 = 2M, 3 = coded
    uint16_t conn_itvl_125us;   // connection interval in 1.25 ms units
    int32_t  window_left_ms;    // advertising window left (<= 0: none)
    int32_t  cooldown_left_ms;
    uint32_t pending_clips, pending_bytes;
    uint32_t bringups, sessions, sessions_done;
    uint32_t clips_sent, resends, acks, ack_fail, busy_sent, bytes_sent;
    uint32_t enomem_retries, tx_fail, read_errs, scan_errs, erases;
    uint32_t last_disc_reason;             // HCI reason code of the last disconnect
    uint32_t hc_timeouts;                  // host-task calls that did not complete in time
    uint32_t ack_ignored, link_resets;     // ACKs refused (unknown / not yet sent / stale) ; links dropped by reconciliation
    uint32_t last_bytes, last_rate_Bps;   // last/current session: PCM bytes sent, streaming rate (pauses excluded)
    const char *last_result;
    const char *last_teardown;  // why BLE was last torn down (nothing_pending / window_expired / cooldown / force_stop / store_not_ready)
    int      last_err;          // last bring-up / advertising error code
    uint32_t heap_free, heap_min;         // internal heap now / low-water mark (runtime headroom)
    uint32_t dma_free, dma_largest;       // DMA-capable internal heap: free bytes / largest block (a PDM channel needs ~35 KB)
    uint32_t backoff_age_s, backoff_period_s;   // seconds since the last recording/connection; timer-wake period that implies
    bool     adv_fast;          // advertising at the fast (post-press) interval
    bool     live_armed;        // a crown-press recording is in flight (BLE wanted for live streaming)
    bx_live_stats_t live;
} bx_stats_t;

void bx_start(void);                       // create the task (cheap; BLE itself stays off until wanted)
void bx_request_window(uint32_t seconds);  // advertise for at least `seconds` once no recording is active, if clips are pending
void bx_debug_advertise(uint32_t seconds); // advertise for `seconds` even without pending clips (console "ble adv")
// Live streaming (protocol v2): a confirmed crown press (or the console's `rec ... live`) calls bx_live_press() as soon as
// capture is running. BLE comes up on core 0 and advertises fast; once a central is connected and has sent START, the clip
// being recorded is streamed while the writer commits it. bx_live_release() marks the end of the recording (timing only),
// bx_live_end() the end of the session (result known): recorded = a clip was committed, else (tap/error) the request lapses.
// All three only set flags / timestamps (safe from any task, before bx_start()).
void bx_live_press(void);
void bx_live_release(void);
void bx_live_end(bool recorded);
// Dot blinking (ui task polls these, no locks): the live clip `seq` was committed and is waiting for the phone.
void bx_track_clip(uint32_t seq);
bool bx_transfer_waiting(void);            // tracked clip not ACKed yet AND a transfer is still possible (link up, or BLE up inside its window)
bool bx_transfer_acked(void);              // the tracked clip was acknowledged by the phone
void bx_force_stop(void);                  // sleep requested: bring BLE down and keep it down
bool bx_session_active(void);              // a central is connected (session in progress)
void bx_backoff_reset(void);               // new recording / connection / successful session: restart the wake back-off
bool bx_idle(void);                        // controller stopped and nothing wants it: deep sleep is OK
uint32_t bx_sleep_timer_s(void);           // timer wake period to arm for deep sleep (ADV_RETRY_S while clips are pending, else 0)
void bx_get_stats(bx_stats_t *out);

typedef struct { uint8_t addr[6]; uint8_t addr_type; bool sc, authenticated; uint8_t key_size; } bx_bond_t;
int  bx_bonds(bx_bond_t *out, int max);    // bonds persisted in NVS (works with BLE off); returns the count
bool bx_unbond(void);                      // forget every bond (via the live store if BLE is up, else NVS); false on timeout
