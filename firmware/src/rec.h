// Recorder: PDM capture task (core 1, high priority) + flash writer task.
//
// A "session" is one capture run. It starts speculatively (at wake the PDM is started before we even know
// whether the crown was pressed), is confirmed or cancelled by the PMU IRQ decision, and ends on crown release.
// Audio is held in RAM until the session is confirmed and at least MIN_CLIP_MS has been captured, so taps and
// non-crown wakes never touch flash.
//
// Two sessions can be in flight at once (the writer finalizing clip A while capture already runs clip B); the
// shared PCM ring carries them back to back and each session knows exactly how many bytes belong to it.
#pragma once
#include <stdint.h>
#include <stdbool.h>
#include "esp_err.h"

typedef enum {
    OUT_NONE = 0,
    OUT_RECORDED = 1,
    OUT_DISCARDED = 2,    // too short / tap
    OUT_NOT_CROWN = 3,    // wake was not a crown press / cancelled
    OUT_FULL = 4,         // partition full, nothing recorded
    OUT_ERROR = 5,        // storage error or writer unavailable
} rec_outcome_t;

typedef struct {
    uint32_t id;
    rec_outcome_t outcome;
    uint32_t seq;              // clip sequence number (0 if nothing was written)
    uint32_t captured;         // PCM bytes delivered to the ring
    uint32_t committed;        // PCM bytes written to flash
    uint32_t ring_dropped;     // PCM bytes dropped between capture task and writer
    uint32_t dma_ovf;          // I2S DMA receive-queue overflows (audio lost) during the session
    int32_t  peak;
    uint32_t rms;
    bool     full_at_end;      // partition ended the clip
} rec_result_t;

esp_err_t rec_init(void);                   // static ring/queues + capture task (cheap, cannot allocate)
esp_err_t rec_start_writer(bool trust_rtc_store);   // writer task (opens the store); call AFTER the PDM is running

uint32_t rec_session_start(void);           // enable PDM + capture; returns session id, 0 on failure/busy
void rec_session_confirm(uint32_t id);      // crown press confirmed
void rec_session_cancel(uint32_t id);       // discard
void rec_session_stop(uint32_t id);         // crown released (finish the clip, or discard if unconfirmed)
bool rec_poll_result(rec_result_t *r);      // non-blocking; one finished session per call
bool rec_capture_busy(void);                // capture task still running a session
bool rec_sessions_idle(void);               // no session in flight at all
void rec_abort_all(void);                   // cancel everything and wait (used when the writer is missing)

esp_err_t rec_prepare(void);                // create (not enable) the PDM channel + DMA buffers now, so a later press cannot fail allocation
esp_err_t rec_set_mic_slot(bool right);     // only while no session is active; re-creates the PDM channel
bool      rec_mic_slot_right(void);
uint32_t  rec_dma_ovf_total(void);

// Voice activity of the running capture (published by the capture task, read by the control loop; see config.h VAD_*).
typedef struct { int64_t last_voice_us; uint32_t rms, floor, thresh; } rec_vad_t;   // esp_timer time of the latest voice frame (0 = none)
void rec_vad_get(rec_vad_t *out);

bool rec_store_ready(void);
void rec_request_topup(void);               // pre-erase flash in front of the write pointer (background)
void rec_abort_topup(void);
// Writer-owned erase (generation bump). Returns a non-zero ticket, or 0 if one is already queued/running.
// only_if_all_transferred: the writer refuses (ESP_ERR_INVALID_STATE, nothing touched) if any committed clip is
// untransferred or a clip is open. The requester polls its ticket; giving up never blocks later requests.
uint32_t rec_request_erase(bool only_if_all_transferred);
bool rec_erase_poll(uint32_t ticket, esp_err_t *result);   // true once that ticket's erase finished (result valid)
bool rec_writer_idle(void);                 // no session in flight and no topup/erase queued or running

// Notified (task notification) when the writer finishes a session or job.
void rec_set_notify_task(void *task_handle);
