#include "store.h"
#include "config.h"
#include "rtcstate.h"
#include "proto.h"
#include "twrtc.h"
#include <string.h>
#include "esp_partition.h"
#include "esp_attr.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "freertos/task.h"
#include "nvs_flash.h"
#include "nvs.h"

typedef struct __attribute__((packed)) {
    uint32_t magic;
    uint16_t version;
    uint16_t hdr_size;
    uint32_t seq;
    uint32_t rate;
    uint32_t length;
    uint32_t flags;
    uint32_t generation;
    uint32_t start_unix;      // v3: RTC time at clip start (0xFFFFFFFF = unknown); blank (0xFF..) in v2 headers
} clip_hdr_t;
_Static_assert(sizeof(clip_hdr_t) == 32, "header must fit the 32-byte verified write");
#define HDR_LEN_OFF   16u
#define HDR_FLAGS_OFF 20u
#define HDR_START_OFF 28u

RTC_DATA_ATTR store_rtc_t g_store_rtc;

static const esp_partition_t *s_part;
static uint32_t s_size;
static uint32_t s_wp, s_erased_upto, s_next_seq, s_clips, s_data_bytes, s_gen;
static uint32_t s_pending_clips, s_pending_bytes;   // committed clips whose CLIP_FLAG_TRANSFERRED bit is still set
static bool s_full;
static volatile store_state_t s_state = STORE_UNINIT;
static const char *s_err_what = "";
static SemaphoreHandle_t s_mtx;
static StaticSemaphore_t s_mtx_buf;
static uint8_t s_scratch[SECTOR_SIZE];   // used by open()/recovery only (writer task)

// open clip
static bool s_open;
static uint32_t s_clip_off, s_pos;
static bool s_start_blank;           // open clip's start_unix field is still 0xFFFFFFFF: the writer fills it in at commit
static int64_t s_start_t0_us;        // esp_timer time of the open clip's first sample (for that)

// live view (see store.h): written by the writer (store mutex held) and read by any task; every access to the
// snapshot itself is inside a short critical section (a handful of word copies, no flash / no notifications in it).
static store_live_t s_lv;
static portMUX_TYPE s_lv_mux = portMUX_INITIALIZER_UNLOCKED;
static TaskHandle_t s_lv_waiter;

#define ALIGN_UP(x, a) (((x) + (a) - 1) & ~((a) - 1))

static inline void lock(void) { if (s_mtx) xSemaphoreTake(s_mtx, portMAX_DELAY); }
static inline void unlock(void) { if (s_mtx) xSemaphoreGive(s_mtx); }

// Publish the live view (store mutex held). begin = a new clip: identity fields are written too.
static void live_publish(bool begin, uint32_t start_unix, bool open, bool ok, uint32_t committed)
{
    portENTER_CRITICAL(&s_lv_mux);
    if (begin) {
        s_lv.epoch++;
        s_lv.gen = s_gen; s_lv.seq = s_next_seq - 1; s_lv.off = s_clip_off; s_lv.rate = SAMPLE_RATE_HZ;
        s_lv.start_unix = start_unix == CLIP_START_UNKNOWN ? 0 : start_unix;
    }
    s_lv.open = open; s_lv.committed_ok = ok; s_lv.committed = committed & ~1u;
    portEXIT_CRITICAL(&s_lv_mux);
    if (s_lv_waiter) xTaskNotifyGive(s_lv_waiter);
}

// Erase-all: whatever was streaming is gone. The generation field moves on so every holder of the old identity mismatches.
static void live_invalidate(void)
{
    portENTER_CRITICAL(&s_lv_mux);
    s_lv.gen = s_gen; s_lv.open = false; s_lv.committed_ok = false; s_lv.committed = 0;
    portEXIT_CRITICAL(&s_lv_mux);
    if (s_lv_waiter) xTaskNotifyGive(s_lv_waiter);
}

bool store_live_get(store_live_t *o)
{
    portENTER_CRITICAL(&s_lv_mux);
    *o = s_lv;
    portEXIT_CRITICAL(&s_lv_mux);
    return o->epoch != 0;
}

void store_live_set_waiter(void *task) { s_lv_waiter = (TaskHandle_t)task; }

bool store_live_wait(uint32_t timeout_ms) { return ulTaskNotifyTake(pdTRUE, pdMS_TO_TICKS(timeout_ms)) != 0; }

// ---------------------------------------------------------------- RTC cache

static uint32_t rtc_check(const store_rtc_t *r)
{
    const uint32_t *w = (const uint32_t *)r;
    uint32_t x = 0x5A5A5A5Au;
    for (size_t i = 0; i < (sizeof(*r) / 4) - 1; i++) x = (x << 1 | x >> 31) ^ w[i];
    return x;
}

// Must be called with the store mutex held: every snapshot is then coherent and none can overwrite a newer one.
static void rtc_save(void)
{
    store_rtc_t r = {
        .magic = RTC_MAGIC, .wp = s_wp, .erased_upto = s_erased_upto, .next_seq = s_next_seq,
        .clips = s_clips, .data_bytes = s_data_bytes, .dirty = s_open ? 1 : 0, .full = s_full ? 1 : 0,
        .gen = s_gen, .state = (uint32_t)s_state, .pending_clips = s_pending_clips, .pending_bytes = s_pending_bytes,
    };
    r.check = rtc_check(&r);
    g_store_rtc = r;
}

static bool rtc_valid(void)
{
    const store_rtc_t *r = &g_store_rtc;
    return r->magic == RTC_MAGIC && r->check == rtc_check(r) && !r->dirty;
}

bool store_rtc_hint_full(void)
{
    return rtc_valid() && g_store_rtc.full;
}

// ---------------------------------------------------------------- helpers

static void set_error(const char *what)
{
    s_state = STORE_ERROR;
    s_err_what = what;
    rtc_save();
}

static bool is_blank(const uint8_t *p, size_t n)
{
    const uint32_t *w = (const uint32_t *)p;
    for (size_t i = 0; i < n / 4; i++) if (w[i] != 0xFFFFFFFFu) return false;
    for (size_t i = n & ~3u; i < n; i++) if (p[i] != 0xFF) return false;
    return true;
}

static void update_full(void)
{
    s_full = (s_size - s_wp) < MIN_CLIP_ROOM;
}

// Program up to 32 bytes and read them back.
static esp_err_t write_verify(uint32_t off, const void *src, size_t n)
{
    uint8_t back[32];
    if (n > sizeof back) return ESP_ERR_INVALID_SIZE;
    esp_err_t e = esp_partition_write(s_part, off, src, n);
    if (e != ESP_OK) return e;
    e = esp_partition_read(s_part, off, back, n);
    if (e != ESP_OK) return e;
    return memcmp(back, src, n) == 0 ? ESP_OK : ESP_ERR_INVALID_CRC;
}

// Erase [s_erased_upto, end) in 4 KB sectors (called with s_mtx held, state READY, erased_upto >= wp).
static esp_err_t ensure_erased(uint32_t end)
{
    if (end > s_size) end = s_size;
    while (s_erased_upto < end) {
        esp_err_t e = esp_partition_erase_range(s_part, s_erased_upto, SECTOR_SIZE);
        if (e != ESP_OK) return e;
        s_erased_upto += SECTOR_SIZE;
    }
    return ESP_OK;
}

// ---------------------------------------------------------------- NVS metadata (generation + seq high-water)

static esp_err_t nvs_ready(void)
{
    static bool inited;
    if (inited) return ESP_OK;
    // Never erase the NVS partition here: it holds the erase generation and the sequence high-water mark, and losing
    // them silently would let old headers look current / sequence numbers repeat. An init failure puts the store in
    // the ERROR state (reported by "status"); recovery is an explicit maintenance action.
    esp_err_t e = nvs_flash_init();
    if (e == ESP_OK) inited = true;
    return e;
}

// Generation and sequence base live in ONE blob with its own CRC, so a power cut can never leave the new generation
// with the old base (a reused sequence number would look like a duplicate to the phone). NVS item writes are atomic.
typedef struct { uint32_t magic, gen, base, crc; } meta_t;
#define META_MAGIC 0x314D5754u   // "TWM1"

static uint32_t meta_crc(const meta_t *m) { return proto_crc32(0, (const uint8_t *)m, 12); }

static esp_err_t nvs_meta_load(uint32_t *gen, uint32_t *base)
{
    esp_err_t e = nvs_ready();
    if (e != ESP_OK) return e;
    nvs_handle_t h;
    e = nvs_open("tw", NVS_READWRITE, &h);
    if (e != ESP_OK) return e;
    *gen = 0; *base = 0;
    meta_t m;
    size_t len = sizeof m;
    e = nvs_get_blob(h, "meta", &m, &len);
    if (e == ESP_OK) {
        if (len != sizeof m || m.magic != META_MAGIC || m.crc != meta_crc(&m)) e = ESP_ERR_INVALID_CRC;
        else { *gen = m.gen; *base = m.base; }
    } else if (e == ESP_ERR_NVS_NOT_FOUND) {                 // phase 1/2 firmware: two separate scalar keys
        e = nvs_get_u32(h, "gen", gen);
        if (e == ESP_ERR_NVS_NOT_FOUND) { *gen = 0; e = ESP_OK; }
        if (e == ESP_OK) {
            e = nvs_get_u32(h, "seq_base", base);
            if (e == ESP_ERR_NVS_NOT_FOUND) { *base = 0; e = ESP_OK; }
        }
    }
    nvs_close(h);
    return e;
}

// Commit and read back (via a fresh handle) before returning ESP_OK.
static esp_err_t nvs_meta_store(uint32_t gen, uint32_t base)
{
    esp_err_t e = nvs_ready();
    if (e != ESP_OK) return e;
    nvs_handle_t h;
    e = nvs_open("tw", NVS_READWRITE, &h);
    if (e != ESP_OK) return e;
    meta_t m = { .magic = META_MAGIC, .gen = gen, .base = base };
    m.crc = meta_crc(&m);
    e = nvs_set_blob(h, "meta", &m, sizeof m);
    if (e == ESP_OK) e = nvs_commit(h);
    nvs_close(h);
    if (e != ESP_OK) return e;
    uint32_t g2 = 0, b2 = 0;
    e = nvs_meta_load(&g2, &b2);
    if (e != ESP_OK) return e;
    return (g2 == gen && b2 == base) ? ESP_OK : ESP_ERR_INVALID_CRC;
}

// ---------------------------------------------------------------- recovery / open

// End of the PCM of an unfinished clip: the last 16-bit sample that is not 0xFFFF before the first fully blank
// segment. (The capture path never produces the sample 0xFFFF, so PCM never contains a fully blank segment.)
static esp_err_t recover_len(uint32_t clip_off, uint32_t *out)
{
    uint32_t d0 = clip_off + CLIP_HDR_SIZE, pos = d0, last = d0;
    while (pos < s_size) {
        uint32_t seg_end = ALIGN_UP(pos + 1, SECTOR_SIZE);
        if (seg_end > s_size) seg_end = s_size;
        uint32_t n = seg_end - pos;
        esp_err_t e = esp_partition_read(s_part, pos, s_scratch, n);
        if (e != ESP_OK) return e;                          // never shorten a clip because of a read error
        const uint16_t *w = (const uint16_t *)s_scratch;
        uint32_t k = n / 2;
        while (k > 0 && w[k - 1] == 0xFFFF) k--;
        if (k == 0) break;                                  // fully blank segment: end of data
        last = pos + k * 2;
        pos = seg_end;
    }
    *out = last - d0;
    return ESP_OK;
}

// A non-blank, non-current slot is only "end of log" if no current-generation header exists further on.
static esp_err_t orphan_scan(uint32_t from)
{
    clip_hdr_t h;
    for (uint32_t o = from; o < s_size; o += SECTOR_SIZE) {
        if (esp_partition_read(s_part, o, &h, sizeof h) != ESP_OK) { s_err_what = "orphan scan read"; return ESP_FAIL; }
        if (h.magic == CLIP_MAGIC && h.generation == s_gen) { s_err_what = "current clip header beyond a bad slot"; return ESP_ERR_INVALID_STATE; }
    }
    return ESP_OK;
}

static esp_err_t walk_log(void)
{
    uint32_t base = 0;
    esp_err_t e = nvs_meta_load(&s_gen, &base);
    if (e != ESP_OK) { s_err_what = "nvs metadata"; return e; }

    uint32_t off = 0, seq_max = 0;
    s_clips = 0; s_data_bytes = 0; s_pending_clips = 0; s_pending_bytes = 0;
    while (off < s_size) {
        if (esp_partition_read(s_part, off, s_scratch, CLIP_HDR_SIZE) != ESP_OK) { s_err_what = "header read"; return ESP_FAIL; }
        if (is_blank(s_scratch, CLIP_HDR_SIZE)) break;                 // verified blank slot: end of log
        clip_hdr_t h;
        memcpy(&h, s_scratch, sizeof h);
        if (!(h.magic == CLIP_MAGIC && h.generation == s_gen)) {       // stale generation or foreign data
            e = orphan_scan(off + SECTOR_SIZE);
            if (e != ESP_OK) return e;
            break;
        }
        if (h.version < CLIP_VERSION_MIN || h.version > CLIP_VERSION || h.hdr_size != CLIP_HDR_SIZE ||
            (h.length != CLIP_LEN_OPEN && ((h.length & 1) || h.length > s_size - off - CLIP_HDR_SIZE))) {
            s_err_what = "corrupt clip header";
            return ESP_ERR_INVALID_STATE;
        }
        uint32_t len = h.length;
        if (len == CLIP_LEN_OPEN) {
            e = recover_len(off, &len);
            if (e != ESP_OK) { s_err_what = "recovery read"; return e; }
            uint32_t fl = h.flags & ~CLIP_FLAG_RECOVERED;     // NOR can only clear bits: keep GAP/TRUNCATED already programmed
            e = write_verify(off + HDR_FLAGS_OFF, &fl, 4);
            if (e == ESP_OK) e = write_verify(off + HDR_LEN_OFF, &len, 4);
            if (e != ESP_OK) { s_err_what = "recovery write"; return e; }
        }
        s_clips++; s_data_bytes += len;                                 // zero-length clips too: they go through the ACK flow
        if (h.flags & CLIP_FLAG_TRANSFERRED) { s_pending_clips++; s_pending_bytes += len; }
        if (h.seq > seq_max && h.seq != 0xFFFFFFFFu) seq_max = h.seq;
        off = ALIGN_UP(off + CLIP_HDR_SIZE + len, SECTOR_SIZE);
    }
    s_wp = off;

    // Blank scan in front of the write pointer (optimisation only: a read error just stops it).
    s_erased_upto = s_wp;
    uint32_t limit = s_wp + BLANK_SCAN_LIMIT;
    if (limit > s_size) limit = s_size;
    while (s_erased_upto < limit) {
        if (esp_partition_read(s_part, s_erased_upto, s_scratch, SECTOR_SIZE) != ESP_OK) break;
        if (!is_blank(s_scratch, SECTOR_SIZE)) break;
        s_erased_upto += SECTOR_SIZE;
    }
    s_next_seq = (seq_max + 1 > base) ? seq_max + 1 : base;
    if (s_next_seq == 0) s_next_seq = 1;
    return ESP_OK;
}

esp_err_t store_open(bool trust_rtc)
{
    if (!s_mtx) s_mtx = xSemaphoreCreateMutexStatic(&s_mtx_buf);
    s_part = esp_partition_find_first(ESP_PARTITION_TYPE_DATA, (esp_partition_subtype_t)0x40, "audio");
    if (!s_part) { s_err_what = "audio partition missing"; s_state = STORE_ERROR; return ESP_ERR_NOT_FOUND; }
    s_size = s_part->size;
    s_open = false;
    portENTER_CRITICAL(&s_lv_mux);                                      // live view back to "no clip yet"
    memset(&s_lv, 0, sizeof s_lv);
    portEXIT_CRITICAL(&s_lv_mux);

    const store_rtc_t *r = &g_store_rtc;
    if (trust_rtc && rtc_valid() && r->state == STORE_READY &&
        r->wp <= s_size && r->erased_upto >= r->wp && r->erased_upto <= s_size) {
        bool ok = true;
        if (r->wp < s_size) {              // cheap sanity: the next header slot must be blank
            uint32_t w = 0;
            ok = esp_partition_read(s_part, r->wp, &w, 4) == ESP_OK && w == 0xFFFFFFFFu;
        }
        if (ok) {
            s_wp = r->wp; s_erased_upto = r->erased_upto; s_next_seq = r->next_seq;
            s_clips = r->clips; s_data_bytes = r->data_bytes; s_gen = r->gen;
            s_pending_clips = r->pending_clips; s_pending_bytes = r->pending_bytes;
            update_full();
            s_state = STORE_READY;
            return ESP_OK;                 // the RTC snapshot we trusted is still in place
        }
    }
    esp_err_t e = walk_log();
    if (e != ESP_OK) {
        lock();
        s_state = STORE_ERROR;
        rtc_save();
        unlock();
        return e;
    }
    update_full();
    lock();
    s_state = STORE_READY;
    rtc_save();
    unlock();
    return ESP_OK;
}

store_state_t store_state(void) { return s_state; }
const char *store_error_str(void) { return s_err_what; }

void store_info(store_info_t *o)
{
    o->part_size = s_size; o->wp = s_wp; o->erased_upto = s_erased_upto; o->clips = s_clips;
    o->data_bytes = s_data_bytes; o->next_seq = s_next_seq; o->generation = s_gen; o->state = s_state;
    o->pending_clips = s_pending_clips; o->pending_bytes = s_pending_bytes;
    o->full = store_is_full(); o->open = s_open;
}

bool store_is_full(void)
{
    return s_state == STORE_UNINIT ? store_rtc_hint_full() : s_full;
}

// ---------------------------------------------------------------- clips

esp_err_t store_clip_begin(uint32_t start_unix, int64_t t0_us)
{
    if (s_state != STORE_READY) return ESP_ERR_INVALID_STATE;
    xSemaphoreTake(s_mtx, portMAX_DELAY);
    esp_err_t e = ESP_OK;
    if (s_open) { e = ESP_ERR_INVALID_STATE; goto out; }
    if (s_size - s_wp < MIN_CLIP_ROOM) { s_full = true; rtc_save(); e = ESP_ERR_NO_MEM; goto out; }
    // header sector + one more erased sector beyond it
    e = ensure_erased(ALIGN_UP(s_wp + CLIP_HDR_SIZE, SECTOR_SIZE) + SECTOR_SIZE);
    if (e != ESP_OK) { set_error("erase failed"); goto out; }
    clip_hdr_t h = {
        .magic = CLIP_MAGIC, .version = CLIP_VERSION, .hdr_size = CLIP_HDR_SIZE, .seq = s_next_seq,
        .rate = SAMPLE_RATE_HZ, .length = CLIP_LEN_OPEN, .flags = 0xFFFFFFFFu, .generation = s_gen,
        .start_unix = start_unix,
    };
    s_open = true;
    rtc_save();                                   // dirty = 1 before touching flash
    e = write_verify(s_wp, &h, sizeof h);
    if (e != ESP_OK) { s_open = false; set_error("header write"); goto out; }
    s_clip_off = s_wp;
    s_start_blank = (start_unix == CLIP_START_UNKNOWN);
    s_start_t0_us = t0_us;
    s_next_seq++;
    s_pos = s_wp + CLIP_HDR_SIZE;
    live_publish(true, start_unix, true, false, 0);
out:
    xSemaphoreGive(s_mtx);
    return e;
}

size_t store_clip_chunk_hint(void)
{
    return SECTOR_SIZE - (s_pos % SECTOR_SIZE);
}

uint32_t store_clip_room(void)
{
    return s_open ? s_size - s_pos : 0;
}

uint32_t store_clip_len(void)
{
    return s_open ? s_pos - (s_clip_off + CLIP_HDR_SIZE) : 0;
}

esp_err_t store_clip_append(const void *data, size_t len)
{
    const uint8_t *p = data;
    xSemaphoreTake(s_mtx, portMAX_DELAY);
    esp_err_t e = ESP_OK;
    if (!s_open || s_state != STORE_READY) { e = ESP_ERR_INVALID_STATE; goto out; }
    while (len) {
        if (s_pos >= s_size) { e = ESP_ERR_NO_MEM; break; }
        uint32_t n = SECTOR_SIZE - (s_pos % SECTOR_SIZE);
        if (n > len) n = len;
        if (n > s_size - s_pos) n = s_size - s_pos;
        // the sector(s) being written plus one erased sector beyond them
        e = ensure_erased(ALIGN_UP(s_pos + n, SECTOR_SIZE) + SECTOR_SIZE);
        if (e != ESP_OK) { set_error("erase failed"); break; }
        e = esp_partition_write(s_part, s_pos, p, n);
        if (e != ESP_OK) { set_error("data write"); break; }
        s_pos += n; p += n; len -= n;
    }
    if (s_open) live_publish(false, 0, true, false, s_pos - (s_clip_off + CLIP_HDR_SIZE));   // bytes below s_pos are programmed
out:
    xSemaphoreGive(s_mtx);
    return e;
}

esp_err_t store_clip_end(uint32_t flags)
{
    xSemaphoreTake(s_mtx, portMAX_DELAY);
    esp_err_t e = ESP_OK;
    if (!s_open) { e = ESP_ERR_INVALID_STATE; goto out; }
    uint32_t len = (s_pos - (s_clip_off + CLIP_HDR_SIZE)) & ~1u;
    if (s_state != STORE_READY) { s_open = false; e = ESP_ERR_INVALID_STATE; goto aborted; }
    if (s_start_blank && s_start_t0_us) {              // the time base became available during the clip: stamp it now
        uint32_t now_unix = twrtc_unix_now();
        if (now_unix) {
            uint32_t secs = (uint32_t)((esp_timer_get_time() - s_start_t0_us) / 1000000);
            uint32_t st = now_unix > secs ? now_unix - secs : now_unix;
            if (st != CLIP_START_UNKNOWN) write_verify(s_clip_off + HDR_START_OFF, &st, 4);   // best effort
        }
    }
    s_start_blank = false;
    if (flags != 0xFFFFFFFFu) {
        e = write_verify(s_clip_off + HDR_FLAGS_OFF, &flags, 4);
        if (e != ESP_OK) { s_open = false; set_error("commit flags"); goto aborted; }
    }
    e = write_verify(s_clip_off + HDR_LEN_OFF, &len, 4);              // finalizes the clip
    if (e != ESP_OK) { s_open = false; set_error("commit length"); goto aborted; }
    // committed and verified: now publish
    s_wp = ALIGN_UP(s_pos, SECTOR_SIZE);
    if (s_wp > s_size) s_wp = s_size;
    if (s_erased_upto < s_wp) s_erased_upto = s_wp;   // cannot happen (invariant keeps >= 1 erased sector ahead)
    s_clips++; s_data_bytes += len; s_pending_clips++; s_pending_bytes += len;
    s_open = false;
    update_full();
    rtc_save();
    live_publish(false, 0, false, true, len);         // after the counters / log end: a reader that sees "closed" finds the clip
    goto out;
aborted:
    live_publish(false, 0, false, false, len);        // the clip was given up: live readers must discard what they sent
out:
    xSemaphoreGive(s_mtx);
    return e;
}

esp_err_t store_topup(volatile bool *abort)
{
    if (s_state != STORE_READY) return ESP_ERR_INVALID_STATE;
    esp_err_t e = ESP_OK;
    while (!(abort && *abort)) {
        xSemaphoreTake(s_mtx, portMAX_DELAY);
        // only ever erase at/after the verified end of the log
        uint32_t target = ALIGN_UP(s_wp + ERASE_AHEAD_BYTES, SECTOR_SIZE);
        if (target > s_size) target = s_size;
        bool more = !s_open && s_state == STORE_READY && s_erased_upto >= s_wp && s_erased_upto < target;
        if (more) {
            e = esp_partition_erase_range(s_part, s_erased_upto, SECTOR_SIZE);
            if (e == ESP_OK) s_erased_upto += SECTOR_SIZE; else set_error("topup erase");
        }
        xSemaphoreGive(s_mtx);
        if (!more || e != ESP_OK) break;
        vTaskDelay(1);      // a FreeRTOS mutex is not fair: without this pause the (higher priority) writer re-takes it at once and a
                            // waiting reader (BLE streaming the end of a clip) starves for the whole top-up (~3 s)
    }
    lock();
    if (!s_open) rtc_save();
    unlock();
    return e;
}

esp_err_t store_erase(bool only_if_all_transferred)
{
    if (s_state == STORE_UNINIT || !s_part) return ESP_ERR_INVALID_STATE;
    xSemaphoreTake(s_mtx, portMAX_DELAY);
    esp_err_t e = ESP_OK;
    if (s_open) { e = ESP_ERR_INVALID_STATE; goto out; }
    if (only_if_all_transferred && (s_pending_clips || s_state != STORE_READY)) { e = ESP_ERR_INVALID_STATE; goto out; }
    uint32_t new_gen = s_gen + 1;
    uint32_t base = s_next_seq;                    // sequence numbers stay unique across erases
    // Durable first: from here on every old header is stale, even if power is lost before the flash is touched.
    e = nvs_meta_store(new_gen, base);
    if (e != ESP_OK) goto out;                     // nothing changed
    e = esp_partition_erase_range(s_part, 0, SECTOR_SIZE);
    s_gen = new_gen;
    live_invalidate();                             // a BLE stream still serving the old log must see it vanish
    s_wp = 0; s_erased_upto = 0; s_clips = 0; s_data_bytes = 0; s_pending_clips = 0; s_pending_bytes = 0;
    if (e != ESP_OK) { s_full = false; set_error("erase sector 0"); goto out; }
    s_erased_upto = SECTOR_SIZE;
    s_state = STORE_READY;                         // a successful erase-all also clears an ERROR state
    s_err_what = "";
    update_full();
    rtc_save();
out:
    xSemaphoreGive(s_mtx);
    return e;
}

// ---------------------------------------------------------------- reading / transfer bookkeeping

bool store_pending(uint32_t *clips, uint32_t *bytes)
{
    store_state_t st = s_state;
    if (st == STORE_READY) {
        *clips = s_pending_clips; *bytes = s_pending_bytes;
        return true;
    }
    if (st == STORE_UNINIT && rtc_valid() && g_store_rtc.state == STORE_READY) {
        *clips = g_store_rtc.pending_clips; *bytes = g_store_rtc.pending_bytes;
        return true;
    }
    *clips = 0; *bytes = 0;
    return false;
}

// Header of a finalized clip at `off` (store mutex held). ESP_ERR_INVALID_STATE if it is not a valid committed clip.
static esp_err_t read_clip_hdr(uint32_t off, clip_hdr_t *h)
{
    if (!s_part || off >= s_wp || (off % SECTOR_SIZE)) return ESP_ERR_INVALID_ARG;
    esp_err_t e = esp_partition_read(s_part, off, h, sizeof *h);
    if (e != ESP_OK) return e;
    if (h->magic != CLIP_MAGIC || h->version < CLIP_VERSION_MIN || h->version > CLIP_VERSION || h->hdr_size != CLIP_HDR_SIZE ||
        h->generation != s_gen || h->length == CLIP_LEN_OPEN || (h->length & 1) || h->length > s_size - off - CLIP_HDR_SIZE)
        return ESP_ERR_INVALID_STATE;
    return ESP_OK;
}

// Rebuild clips / bytes / pending from the headers (store mutex held). Used after an ambiguous header write so the
// counters (and the RTC snapshot that drives wake-ups and erase decisions) never disagree with flash.
static esp_err_t recount_locked(void)
{
    uint32_t clips = 0, bytes = 0, pc = 0, pb = 0, off = 0;
    while (off < s_wp) {
        clip_hdr_t h;
        esp_err_t e = read_clip_hdr(off, &h);
        if (e != ESP_OK) { set_error("recount"); return e; }
        clips++; bytes += h.length;
        if (h.flags & CLIP_FLAG_TRANSFERRED) { pc++; pb += h.length; }
        off = ALIGN_UP(off + CLIP_HDR_SIZE + h.length, SECTOR_SIZE);
    }
    s_clips = clips; s_data_bytes = bytes; s_pending_clips = pc; s_pending_bytes = pb;
    rtc_save();
    return ESP_OK;
}

esp_err_t store_mark_transferred(uint32_t gen, uint32_t seq, uint32_t off)
{
    if (!s_mtx || s_state != STORE_READY) return ESP_ERR_INVALID_STATE;
    lock();
    clip_hdr_t h;
    esp_err_t e = ESP_OK;
    if (gen != s_gen) { e = ESP_ERR_NOT_FOUND; goto out; }          // an erase happened since the clip was sent
    e = read_clip_hdr(off, &h);
    if (e == ESP_ERR_INVALID_STATE || e == ESP_ERR_INVALID_ARG) e = ESP_ERR_NOT_FOUND;
    if (e != ESP_OK) goto out;
    if (h.seq != seq) { e = ESP_ERR_NOT_FOUND; goto out; }          // the header at that offset is not the clip we sent
    if (h.flags & CLIP_FLAG_TRANSFERRED) {
        uint32_t nf = h.flags & ~CLIP_FLAG_TRANSFERRED;             // only ever clears a bit (NOR 1 -> 0)
        e = write_verify(off + HDR_FLAGS_OFF, &nf, 4);
        if (e == ESP_OK) {
            if (s_pending_clips) s_pending_clips--;
            s_pending_bytes = s_pending_bytes > h.length ? s_pending_bytes - h.length : 0;
            rtc_save();
        } else {
            // Ambiguous: the bit may or may not have been programmed. Drop the cached snapshot and recount from flash.
            g_store_rtc.magic = 0;
            recount_locked();
        }
    }
out:
    unlock();
    return e;
}

store_iter_t store_iter(uint32_t *cursor, uint32_t end, clip_info_t *ci)
{
    if (!s_part) return ITER_ERR;
    lock();
    store_iter_t res = ITER_END;
    while (*cursor < end) {
        clip_hdr_t h;
        uint32_t off = *cursor;
        if (esp_partition_read(s_part, off, &h, sizeof h) != ESP_OK) { res = ITER_ERR; break; }
        if (h.magic != CLIP_MAGIC || h.version < CLIP_VERSION_MIN || h.version > CLIP_VERSION || h.hdr_size != CLIP_HDR_SIZE ||
            h.generation != s_gen) { res = ITER_ERR; break; }
        if (h.length == CLIP_LEN_OPEN || (h.length & 1) || h.length > s_size - off - CLIP_HDR_SIZE) { res = ITER_ERR; break; }
        uint32_t next = ALIGN_UP(off + CLIP_HDR_SIZE + h.length, SECTOR_SIZE);
        if (next > end) { res = ITER_ERR; break; }
        *cursor = next;
        ci->off = off; ci->seq = h.seq; ci->rate = h.rate; ci->len = h.length; ci->flags = h.flags;
        ci->start_unix = (h.version >= 3 && h.start_unix != CLIP_START_UNKNOWN) ? h.start_unix : 0;
        res = ITER_OK;
        break;
    }
    unlock();
    return res;
}

store_iter_t store_find_seq(uint32_t seq, clip_info_t *ci)
{
    uint32_t cur = 0, end = s_wp;
    store_iter_t it;
    while ((it = store_iter(&cur, end, ci)) == ITER_OK) {
        if (ci->seq == seq) return ITER_OK;
    }
    return it;
}

esp_err_t store_read(uint32_t off, void *buf, size_t len)
{
    if (!s_part) return ESP_ERR_INVALID_STATE;
    lock();
    esp_err_t e = esp_partition_read(s_part, off, buf, len);
    unlock();
    return e;
}

// ---- validated transfer access (BLE): a clip is addressed by (generation, seq, header offset); every call re-checks that
// identity under the store mutex, so an erase / reuse of the space can never leak foreign bytes into a stream.

esp_err_t store_clip_final(uint32_t gen, uint32_t seq, uint32_t off, clip_info_t *ci)
{
    if (!s_part || !s_mtx) return ESP_ERR_INVALID_STATE;
    lock();
    esp_err_t e;
    clip_hdr_t h;
    if (gen != s_gen) e = ESP_ERR_NOT_FOUND;
    else if (s_open && off == s_clip_off) e = (seq == s_next_seq - 1) ? ESP_ERR_INVALID_STATE : ESP_ERR_NOT_FOUND;   // still recording
    else {
        e = read_clip_hdr(off, &h);
        if (e == ESP_ERR_INVALID_STATE || e == ESP_ERR_INVALID_ARG) e = ESP_ERR_NOT_FOUND;   // never committed / gone
        if (e == ESP_OK && h.seq != seq) e = ESP_ERR_NOT_FOUND;
        if (e == ESP_OK && ci) {
            ci->off = off; ci->seq = h.seq; ci->rate = h.rate; ci->len = h.length; ci->flags = h.flags;
            ci->start_unix = (h.version >= 3 && h.start_unix != CLIP_START_UNKNOWN) ? h.start_unix : 0;
        }
    }
    unlock();
    return e;
}

esp_err_t store_read_clip(uint32_t gen, uint32_t seq, uint32_t off, uint32_t pcm_off, void *buf, size_t n)
{
    if (!s_part || !s_mtx) return ESP_ERR_INVALID_STATE;
    lock();
    esp_err_t e = ESP_OK;
    uint32_t limit = 0;
    clip_hdr_t h;
    if (gen != s_gen) e = ESP_ERR_NOT_FOUND;
    else if (s_open && off == s_clip_off) {
        if (seq != s_next_seq - 1) e = ESP_ERR_NOT_FOUND;
        else limit = (s_pos - (s_clip_off + CLIP_HDR_SIZE)) & ~1u;          // only what is programmed
    } else {
        e = read_clip_hdr(off, &h);
        if (e == ESP_ERR_INVALID_STATE || e == ESP_ERR_INVALID_ARG) e = ESP_ERR_NOT_FOUND;
        if (e == ESP_OK && h.seq != seq) e = ESP_ERR_NOT_FOUND;
        if (e == ESP_OK) limit = h.length;
    }
    if (e == ESP_OK && (pcm_off > limit || n > limit - pcm_off)) e = ESP_ERR_INVALID_SIZE;
    if (e == ESP_OK) e = esp_partition_read(s_part, off + CLIP_HDR_SIZE + pcm_off, buf, n);
    unlock();
    return e;
}
