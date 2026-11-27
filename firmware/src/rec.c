#include "rec.h"
#include "config.h"
#include "rtcstate.h"
#include "store.h"
#include "twrtc.h"
#include <string.h>
#include <math.h>
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "freertos/queue.h"
#include "freertos/stream_buffer.h"
#include "driver/i2s_pdm.h"
#include "esp_timer.h"
#include "esp_attr.h"

enum { CMD_SESSION = 1, CMD_TOPUP = 2, CMD_ERASE = 3 };
typedef struct { uint8_t type; uint8_t slot; uint32_t ticket; } cmd_t;

typedef struct {
    volatile uint32_t id;              // 0 = free
    volatile bool confirmed, cancel, stop_req, cap_done;
    volatile uint32_t pushed;          // bytes this session put into the ring
    volatile uint32_t dropped;         // bytes the capture task had to drop (ring full)
    volatile uint32_t consumed;        // bytes the writer took out of the ring for this session
    volatile uint32_t ovf_start, ovf_end;
    volatile int32_t  peak;
    volatile uint64_t sumsq;
    volatile uint32_t sumn;
} session_t;

// ---- static resources (no heap use on the wake path)
static uint8_t s_ring_mem[PCM_RING_BYTES + 1];
static StaticStreamBuffer_t s_ring_ctl;
static StreamBufferHandle_t s_sb;

static uint8_t s_cmdq_mem[8 * sizeof(cmd_t)];
static StaticQueue_t s_cmdq_ctl;
static QueueHandle_t s_cmdq;

static uint8_t s_resq_mem[4 * sizeof(rec_result_t)];
static StaticQueue_t s_resq_ctl;
static QueueHandle_t s_resq;

static StackType_t s_cap_stack[3072] __attribute__((aligned(16)));
static StaticTask_t s_cap_tcb;
static StackType_t s_wr_stack[5120] __attribute__((aligned(16)));
static StaticTask_t s_wr_tcb;
static TaskHandle_t s_cap_task, s_wr_task, s_notify_task;

static bool s_init_ok;
static bool s_trust_rtc;
static i2s_chan_handle_t s_rx;
static bool s_slot_right;                  // default: LEFT (SELECT strap not fitted => pulled low)
static volatile uint32_t DRAM_ATTR s_ovf_count;

static session_t s_sess[2];
static session_t *volatile s_cap_sess;
static volatile bool s_cap_running;
static uint32_t s_next_id = 1;

static volatile bool s_abort_topup;
static volatile int  s_jobs_pending;
// Erase jobs carry a ticket: the admission flag is cleared by the writer itself when the job ends, so an erase whose
// requester gave up waiting can never block later requests; the requester polls its own ticket for the result.
static volatile bool s_erase_inflight;
static volatile uint32_t s_erase_next_ticket = 1, s_erase_done_ticket;
static volatile esp_err_t s_erase_res;

static uint8_t s_chunk[SECTOR_SIZE];

static inline int64_t now_us(void) { return esp_timer_get_time(); }

static void notify_ctl(void)
{
    if (s_notify_task) xTaskNotifyGive(s_notify_task);
}

// ---------------------------------------------------------------- PDM channel

static bool IRAM_ATTR on_q_ovf(i2s_chan_handle_t handle, i2s_event_data_t *event, void *user_ctx)
{
    s_ovf_count++;
    return false;
}

static esp_err_t pdm_setup(void)
{
    i2s_chan_config_t cc = I2S_CHANNEL_DEFAULT_CONFIG(I2S_NUM_0, I2S_ROLE_MASTER);
    cc.dma_desc_num = DMA_DESC_NUM;
    cc.dma_frame_num = DMA_FRAME_NUM;
    esp_err_t e = i2s_new_channel(&cc, NULL, &s_rx);
    if (e != ESP_OK) return e;

    i2s_pdm_rx_config_t pc = {
        .clk_cfg = I2S_PDM_RX_CLK_DEFAULT_CONFIG(SAMPLE_RATE_HZ),
        .slot_cfg = I2S_PDM_RX_SLOT_DEFAULT_CONFIG(I2S_DATA_BIT_WIDTH_16BIT, I2S_SLOT_MODE_MONO),
        .gpio_cfg = {
            .clk = PIN_MIC_CLK,
            .din = PIN_MIC_DATA,
            .invert_flags = { .clk_inv = false },
        },
    };
    pc.slot_cfg.slot_mask = s_slot_right ? I2S_PDM_SLOT_RIGHT : I2S_PDM_SLOT_LEFT;
    e = i2s_channel_init_pdm_rx_mode(s_rx, &pc);
    if (e == ESP_OK) {
        i2s_event_callbacks_t cbs = { .on_recv_q_ovf = on_q_ovf };
        e = i2s_channel_register_event_callback(s_rx, &cbs, NULL);
    }
    if (e != ESP_OK) { i2s_del_channel(s_rx); s_rx = NULL; }
    return e;
}

// ---------------------------------------------------------------- capture task (core 1)

// ---- voice activity detection (reads the samples, never modifies them; integer high-pass, float only for the RMS)
#define HP_A_Q15 31507                                      // one-pole DC blocker / high-pass, fc ~ 100 Hz at 16 kHz: y = a (y + x - x_prev)
static struct { int32_t xp, y; uint32_t samples; float floor; bool seeded; int hang; } s_vad;
static volatile int64_t s_vad_last_voice_us;
static volatile uint32_t s_vad_rms, s_vad_floor, s_vad_thr;

static void vad_reset(void)
{
    memset(&s_vad, 0, sizeof s_vad);
    s_vad_last_voice_us = 0;
    s_vad_rms = s_vad_floor = s_vad_thr = 0;
}

void rec_vad_get(rec_vad_t *o)
{
    o->last_voice_us = s_vad_last_voice_us;
    o->rms = s_vad_rms; o->floor = s_vad_floor; o->thresh = s_vad_thr;
}

static void vad_frame(const int16_t *smp, size_t n)
{
    int32_t xp = s_vad.xp, y = s_vad.y;
    uint64_t sq = 0;
    for (size_t i = 0; i < n; i++) {
        int32_t x = smp[i];
        y = (int32_t)(((int64_t)HP_A_Q15 * (y + x - xp)) >> 15);
        xp = x;
        sq += (uint64_t)((int64_t)y * y);
    }
    s_vad.xp = xp; s_vad.y = y;
    s_vad.samples += (uint32_t)n;
    if (n < 128) return;                                    // a drain fragment: filter state only
    float rms = sqrtf((float)sq / (float)n);
    uint32_t ms = s_vad.samples / (SAMPLE_RATE_HZ / 1000);
    s_vad_rms = (uint32_t)rms;
    if (ms < VAD_SKIP_MS) return;                           // start-up transient
    if (ms < VAD_SKIP_MS + VAD_SEED_MS) {                   // seed: the quietest frame of the window
        if (!s_vad.seeded || rms < s_vad.floor) s_vad.floor = rms;
        s_vad.seeded = true;
    } else if (!s_vad.seeded) {
        s_vad.floor = rms;
        s_vad.seeded = true;
    }
    if (s_vad.floor < VAD_FLOOR_MIN) s_vad.floor = VAD_FLOOR_MIN;
    if (s_vad.floor > VAD_FLOOR_MAX) s_vad.floor = VAD_FLOOR_MAX;
    float thr = s_vad.floor * VAD_FLOOR_MULT;
    if (thr < VAD_ABS_MIN) thr = VAD_ABS_MIN;
    bool raw = rms > thr;
    if (raw) s_vad.hang = VAD_HANGOVER_FRAMES;
    bool voice = raw || s_vad.hang > 0;
    if (!raw && s_vad.hang > 0) s_vad.hang--;
    if (ms >= VAD_SKIP_MS + VAD_SEED_MS) {                  // afterwards: snap down, rise slowly and only in silence
        if (rms < s_vad.floor) s_vad.floor = rms;
        else if (!voice) s_vad.floor += (rms - s_vad.floor) / 64.0f;
        if (s_vad.floor < VAD_FLOOR_MIN) s_vad.floor = VAD_FLOOR_MIN;
        if (s_vad.floor > VAD_FLOOR_MAX) s_vad.floor = VAD_FLOOR_MAX;
    }
    s_vad_floor = (uint32_t)s_vad.floor;
    s_vad_thr = (uint32_t)thr;
    if (voice) s_vad_last_voice_us = esp_timer_get_time();
}

static void push_samples(session_t *s, int16_t *smp, size_t n_bytes)
{
    vad_frame(smp, n_bytes / 2);
    size_t n = n_bytes / 2;
    int32_t peak = s->peak;
    uint64_t sq = 0;
    for (size_t i = 0; i < n; i++) {
        int32_t v = smp[i];
        if (v == -1) { smp[i] = 0; v = 0; }        // 0xFFFF is reserved: it looks like erased flash
        int32_t a = v < 0 ? -v : v;
        if (a > peak) peak = a;
        sq += (uint32_t)(v * v);
    }
    s->peak = peak;
    s->sumsq += sq;
    s->sumn += n;
    if (xStreamBufferSpacesAvailable(s_sb) >= n_bytes) {
        xStreamBufferSend(s_sb, smp, n_bytes, 0);
        s->pushed += n_bytes;                       // after the send: the writer never counts bytes not yet in the ring
    } else {
        s->dropped += n_bytes;
    }
}

static void capture_task(void *arg)
{
    static int16_t buf[CAPTURE_READ_BYTES / 2];
    for (;;) {
        ulTaskNotifyTake(pdTRUE, portMAX_DELAY);            // session start
        session_t *s = s_cap_sess;
        vad_reset();
        s->ovf_start = s_ovf_count;
        bool first = true;
        for (;;) {
            size_t n = 0;
            i2s_channel_read(s_rx, buf, sizeof buf, &n, 50);
            if (n) {
                if (first) { g_cur.t_first_dma_us = now_us(); first = false; }
                push_samples(s, buf, n & ~1u);
            }
            if (s->stop_req) {
                n = 0;
                while (i2s_channel_read(s_rx, buf, sizeof buf, &n, 0) == ESP_OK && n) {
                    push_samples(s, buf, n & ~1u);
                    n = 0;
                }
                break;
            }
        }
        s->ovf_end = s_ovf_count;
        i2s_channel_disable(s_rx);
        s->cap_done = true;
        s_cap_running = false;
    }
}

// ---------------------------------------------------------------- writer task

static void stop_and_wait(session_t *s)
{
    s->stop_req = true;
    while (!s->cap_done) vTaskDelay(1);
}

// Throw away whatever of this session is still in the ring (the next session's bytes are behind it).
static void discard_leftover(session_t *s)
{
    int idle = 0;
    while (s->consumed < s->pushed && idle < 200) {
        uint32_t want = s->pushed - s->consumed;
        if (want > sizeof s_chunk) want = sizeof s_chunk;
        size_t n = xStreamBufferReceive(s_sb, s_chunk, want, pdMS_TO_TICKS(10));
        s->consumed += n;
        idle = n ? 0 : idle + 1;
    }
}

static void finish(session_t *s, rec_outcome_t out, uint32_t seq, uint32_t committed, bool full_end)
{
    stop_and_wait(s);
    discard_leftover(s);
    rec_result_t r = {
        .id = s->id, .outcome = out, .seq = seq, .captured = s->pushed, .committed = committed,
        .ring_dropped = s->dropped, .dma_ovf = s->ovf_end - s->ovf_start, .peak = s->peak,
        .rms = s->sumn ? (uint32_t)__builtin_sqrt((double)s->sumsq / (double)s->sumn) : 0,
        .full_at_end = full_end,
    };
    g_cur.outcome = out;
    g_cur.clip_bytes = r.captured;
    g_cur.committed_bytes = committed;
    g_cur.dropped_bytes = r.ring_dropped;
    g_cur.dma_ovf = r.dma_ovf;
    g_cur.peak = r.peak;
    g_cur.rms = r.rms;
    g_cur.t_done_us = now_us();
    xQueueSend(s_resq, &r, 0);
    s->id = 0;                                              // free the slot last
    notify_ctl();
}

static void run_session(session_t *s)
{
    int64_t t0 = now_us();

    // Pending phase: wait for confirmation + MIN_CLIP_MS of audio. Nothing is written to flash yet.
    for (;;) {
        bool done = s->cap_done;
        uint32_t avail = s->pushed - s->consumed;
        if (s->cancel) { finish(s, OUT_NOT_CROWN, 0, 0, false); return; }
        if (s->confirmed && avail >= MIN_CLIP_BYTES) break;
        if (done) {
            avail = s->pushed - s->consumed;                // capture is over: pushed is final
            if (s->confirmed && avail >= MIN_CLIP_BYTES) break;
            finish(s, s->confirmed ? OUT_DISCARDED : OUT_NOT_CROWN, 0, 0, false);
            return;
        }
        if (!s->confirmed && now_us() - t0 > 1500000) { s->cancel = true; s->stop_req = true; }   // never confirmed
        vTaskDelay(pdMS_TO_TICKS(2));
    }

    if (store_state() != STORE_READY) { finish(s, OUT_ERROR, 0, 0, false); return; }
    uint32_t start = twrtc_unix_now();                        // 0 = time base not available (yet): header field stays patchable
    uint32_t back = s->pushed / BYTES_PER_SEC;
    if (start) { if (start > back) start -= back; }
    else start = CLIP_START_UNKNOWN;                        // the writer stamps it at commit if the time base shows up meanwhile
    int64_t t0_us = now_us() - (int64_t)s->pushed * 1000000 / BYTES_PER_SEC;
    esp_err_t e = store_clip_begin(start, t0_us);
    if (e == ESP_ERR_NO_MEM) { finish(s, OUT_FULL, 0, 0, true); return; }
    if (e != ESP_OK) { finish(s, OUT_ERROR, 0, 0, false); return; }
    store_info_t si;
    store_info(&si);
    uint32_t seq = si.next_seq - 1;

    bool full = false, bad = false, first = true;
    for (;;) {
        uint32_t room = store_clip_room();
        if (room == 0) { full = true; break; }              // exactly at the end of the partition
        size_t target = store_clip_chunk_hint();            // up to the next sector boundary
        if (target > room) target = room;
        if (target > sizeof s_chunk) target = sizeof s_chunk;
        size_t fill = 0;
        while (fill < target) {
            bool done = s->cap_done;
            uint32_t rem = s->pushed - s->consumed;
            if (rem == 0) {
                if (done) break;
                vTaskDelay(pdMS_TO_TICKS(2));
                continue;
            }
            size_t want = target - fill;
            if (want > rem) want = rem;
            size_t n = xStreamBufferReceive(s_sb, s_chunk + fill, want, pdMS_TO_TICKS(10));
            fill += n;
            s->consumed += n;
        }
        bool finished = fill < target;                      // capture over and this session's bytes drained
        if (fill) {
            e = store_clip_append(s_chunk, fill);
            if (first) { g_cur.t_flash_us = now_us(); first = false; }
            if (e == ESP_ERR_NO_MEM) full = true;
            else if (e != ESP_OK) bad = true;
        }
        if (bad || full || finished) break;
    }

    stop_and_wait(s);                                       // gap statistics are final after this
    uint32_t flags = 0xFFFFFFFFu;
    if (full) flags &= ~CLIP_FLAG_TRUNCATED;
    if (s->dropped || (s->ovf_end - s->ovf_start)) flags &= ~CLIP_FLAG_GAP;
    uint32_t committed = store_clip_len() & ~1u;
    if (store_clip_end(flags) != ESP_OK) bad = true;
    finish(s, bad ? OUT_ERROR : OUT_RECORDED, seq, committed, full);
}

static void job_done(void)
{
    __atomic_fetch_sub(&s_jobs_pending, 1, __ATOMIC_SEQ_CST);
    notify_ctl();
}

static void writer_task(void *arg)
{
    store_open(s_trust_rtc);                                // result is visible through store_state()
    for (;;) {
        cmd_t c;
        xQueueReceive(s_cmdq, &c, portMAX_DELAY);
        if (c.type == CMD_SESSION) {
            run_session(&s_sess[c.slot]);
        } else if (c.type == CMD_TOPUP) {
            if (store_state() == STORE_READY && !s_abort_topup) store_topup(&s_abort_topup);
            job_done();
        } else if (c.type == CMD_ERASE) {
            s_erase_res = store_erase(c.slot != 0);
            s_erase_done_ticket = c.ticket;
            s_erase_inflight = false;
            job_done();
        }
    }
}

// ---------------------------------------------------------------- public API

esp_err_t rec_init(void)
{
    s_sb = xStreamBufferCreateStatic(PCM_RING_BYTES, 1, s_ring_mem, &s_ring_ctl);
    s_cmdq = xQueueCreateStatic(8, sizeof(cmd_t), s_cmdq_mem, &s_cmdq_ctl);
    s_resq = xQueueCreateStatic(4, sizeof(rec_result_t), s_resq_mem, &s_resq_ctl);
    if (!s_sb || !s_cmdq || !s_resq) return ESP_ERR_NO_MEM;
    s_cap_task = xTaskCreateStaticPinnedToCore(capture_task, "cap", sizeof s_cap_stack, NULL, PRIO_CAPTURE,
                                               s_cap_stack, &s_cap_tcb, 1);
    if (!s_cap_task) return ESP_ERR_NO_MEM;
    s_init_ok = true;
    return ESP_OK;
}

esp_err_t rec_start_writer(bool trust_rtc_store)
{
    if (s_wr_task) return ESP_OK;
    s_trust_rtc = trust_rtc_store;
    s_wr_task = xTaskCreateStaticPinnedToCore(writer_task, "wr", sizeof s_wr_stack, NULL, PRIO_WRITER,
                                              s_wr_stack, &s_wr_tcb, tskNO_AFFINITY);
    return s_wr_task ? ESP_OK : ESP_ERR_NO_MEM;
}

void rec_set_notify_task(void *h) { s_notify_task = (TaskHandle_t)h; }

static session_t *find_session(uint32_t id)
{
    if (!id) return NULL;
    for (int i = 0; i < 2; i++) if (s_sess[i].id == id) return &s_sess[i];
    return NULL;
}

uint32_t rec_session_start(void)
{
    if (!s_init_ok || s_cap_running) return 0;
    int slot = -1;
    for (int i = 0; i < 2; i++) if (s_sess[i].id == 0) { slot = i; break; }
    if (slot < 0) return 0;
    if (!s_rx && pdm_setup() != ESP_OK) return 0;

    session_t *s = &s_sess[slot];
    s->confirmed = false; s->cancel = false; s->stop_req = false; s->cap_done = false;
    s->pushed = 0; s->dropped = 0; s->consumed = 0; s->peak = 0; s->sumsq = 0; s->sumn = 0;
    s->ovf_start = s->ovf_end = 0;
    uint32_t id = s_next_id++;
    if (!s_next_id) s_next_id = 1;
    s_abort_topup = true;                                   // a new press always preempts background erase-ahead
    s_cap_sess = s;
    s_cap_running = true;
    esp_err_t e = i2s_channel_enable(s_rx);
    g_cur.t_pdm_us = now_us();
    if (e != ESP_OK) { s_cap_running = false; return 0; }
    s->id = id;
    xTaskNotifyGive(s_cap_task);
    cmd_t c = { CMD_SESSION, (uint8_t)slot, 0 };
    xQueueSend(s_cmdq, &c, 0);
    return id;
}

void rec_session_confirm(uint32_t id)
{
    session_t *s = find_session(id);
    if (!s) return;
    g_cur.t_confirm_us = now_us();
    s->confirmed = true;
}

void rec_session_cancel(uint32_t id)
{
    session_t *s = find_session(id);
    if (!s) return;
    s->cancel = true;
    s->stop_req = true;
}

void rec_session_stop(uint32_t id)
{
    session_t *s = find_session(id);
    if (!s) return;
    if (!s->confirmed) { s->cancel = true; s->stop_req = true; return; }
    s->stop_req = true;
}

bool rec_poll_result(rec_result_t *r)
{
    return s_resq && xQueueReceive(s_resq, r, 0) == pdTRUE;
}

bool rec_capture_busy(void) { return s_cap_running; }

bool rec_sessions_idle(void)
{
    return !s_cap_running && s_sess[0].id == 0 && s_sess[1].id == 0 && (!s_resq || uxQueueMessagesWaiting(s_resq) == 0);
}

void rec_abort_all(void)
{
    for (int i = 0; i < 2; i++) {
        session_t *s = &s_sess[i];
        if (!s->id) continue;
        s->cancel = true;
        s->stop_req = true;
        while (!s->cap_done) vTaskDelay(1);
        if (!s_wr_task) s->id = 0;      // no writer to finish it
    }
    if (s_cmdq) xQueueReset(s_cmdq);
}

esp_err_t rec_set_mic_slot(bool right)
{
    if (!rec_sessions_idle()) return ESP_ERR_INVALID_STATE;
    if (right == s_slot_right) return ESP_OK;
    if (s_rx) { i2s_del_channel(s_rx); s_rx = NULL; }
    s_slot_right = right;
    return ESP_OK;
}

bool rec_mic_slot_right(void) { return s_slot_right; }
uint32_t rec_dma_ovf_total(void) { return s_ovf_count; }

bool rec_store_ready(void) { return store_state() == STORE_READY; }

static bool enqueue_job(uint8_t type, uint8_t arg, uint32_t ticket)
{
    cmd_t c = { type, arg, ticket };
    __atomic_fetch_add(&s_jobs_pending, 1, __ATOMIC_SEQ_CST);
    if (!s_cmdq || xQueueSend(s_cmdq, &c, 0) != pdTRUE) {
        __atomic_fetch_sub(&s_jobs_pending, 1, __ATOMIC_SEQ_CST);
        return false;
    }
    return true;
}

void rec_request_topup(void)
{
    s_abort_topup = false;
    enqueue_job(CMD_TOPUP, 0, 0);
}

void rec_abort_topup(void) { s_abort_topup = true; }

uint32_t rec_request_erase(bool only_if_all_transferred)
{
    if (s_erase_inflight) return 0;
    uint32_t ticket = s_erase_next_ticket++;
    if (!ticket) ticket = s_erase_next_ticket++;
    s_erase_inflight = true;
    if (!enqueue_job(CMD_ERASE, only_if_all_transferred ? 1 : 0, ticket)) { s_erase_inflight = false; return 0; }
    return ticket;
}

bool rec_erase_poll(uint32_t ticket, esp_err_t *result)
{
    if (!ticket || s_erase_done_ticket != ticket) return false;
    *result = s_erase_res;
    return true;
}

esp_err_t rec_prepare(void)
{
    if (!s_init_ok) return ESP_ERR_INVALID_STATE;
    if (s_rx) return ESP_OK;
    return pdm_setup();                                     // channel + DMA descriptors/buffers allocated, NOT enabled
}

bool rec_writer_idle(void)
{
    return rec_sessions_idle() && s_jobs_pending <= 0;
}
