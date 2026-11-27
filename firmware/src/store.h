// Append-only clip log in the raw "audio" flash partition.
//
// Layout (partition-relative):
//   clip   := [ header page (256 B, first 32 B used) | PCM data ... ]   each clip starts on a 4 KB sector boundary
//   header := magic, version, hdr_size, seq, sample_rate, length, flags, generation, start_unix   (little endian, packed)
// Version 3 added start_unix (RTC time at clip start, 0xFFFFFFFF = unknown/not recorded). Version 2 headers (phase 1/2
// firmware) are still read; their start_unix bytes are blank, i.e. unknown.
// NOR trick: the header is programmed with length = 0xFFFFFFFF and flags = 0xFFFFFFFF at clip start; the real
// length (and flag bits cleared) are programmed in place at clip end (bits only go 1 -> 0, no erase needed) and
// read back. A clip whose length is still 0xFFFFFFFF after power loss is recovered by locating the end of data.
//
// Erase generations: every header carries the generation that was current when it was written. The current
// generation (and the sequence-number high-water mark) live in NVS. "Erase all" = commit + verify generation+1 in
// NVS, then erase sector 0; every header of an older generation is stale (end of log, safe to overwrite) and is
// erased lazily (on demand / by the erase-ahead top-up).
//
// End of log is only ever a *verified blank* header slot or a *stale/foreign* slot with no current-generation
// header after it. Unreadable or corrupt current-generation data puts the store in the ERROR state: no appends,
// no erase-ahead (erase-all is still allowed, it explicitly discards everything).
//
// Invariant while a clip is open: at least one erased sector beyond the write position, so power-loss recovery
// always stops at blank space.
#pragma once
#include <stdint.h>
#include <stdbool.h>
#include <stddef.h>
#include "esp_err.h"

#define CLIP_MAGIC        0x50415754u   // "TWAP"
#define CLIP_VERSION      3u            // written by this firmware
#define CLIP_VERSION_MIN  2u            // oldest layout still readable
#define CLIP_LEN_OPEN     0xFFFFFFFFu
// Flags: a cleared bit means "set".
#define CLIP_FLAG_RECOVERED    (1u << 0) // length was recovered after power loss
#define CLIP_FLAG_TRUNCATED    (1u << 1) // clip ended because the partition filled up
#define CLIP_FLAG_GAP          (1u << 2) // audio was lost (DMA/ring overflow) while recording this clip
#define CLIP_FLAG_TRANSFERRED  (1u << 3) // BLE transfer acknowledged by the phone (cleared by store_mark_transferred)
#define CLIP_START_UNKNOWN     0xFFFFFFFFu

typedef enum { STORE_UNINIT = 0, STORE_READY = 1, STORE_ERROR = 2 } store_state_t;

typedef struct {
    uint32_t part_size;
    uint32_t wp;            // next clip start (committed end of the log)
    uint32_t erased_upto;   // [wp, erased_upto) is known blank
    uint32_t clips;         // non-empty clips
    uint32_t data_bytes;    // total PCM bytes in finalized clips
    uint32_t next_seq;
    uint32_t pending_clips; // committed, untransferred clips
    uint32_t pending_bytes;
    uint32_t generation;
    store_state_t state;
    bool     full;
    bool     open;
} store_info_t;

typedef struct {
    uint32_t off;           // clip start offset (header)
    uint32_t seq;
    uint32_t rate;
    uint32_t len;           // PCM bytes
    uint32_t flags;
    uint32_t start_unix;    // 0 = unknown
} clip_info_t;

typedef enum { ITER_OK = 0, ITER_END = 1, ITER_ERR = 2 } store_iter_t;

esp_err_t     store_open(bool trust_rtc);   // ESP_OK = READY, otherwise the store is in the ERROR state
store_state_t store_state(void);
const char   *store_error_str(void);        // what went wrong (valid in the ERROR state)
void          store_info(store_info_t *out);
bool          store_is_full(void);          // live state once opened, validated RTC hint before that
bool          store_rtc_hint_full(void);    // validated RTC state only (used to skip speculative capture at wake)

// start_unix: RTC time at clip start, or CLIP_START_UNKNOWN. t0_us: esp_timer time of the clip's first sample. When the
// start is unknown the field is left blank and the WRITER fills it in at commit (store_clip_end) if the time base
// has become available meanwhile (now - elapsed); nothing else ever touches an open clip's header.
esp_err_t store_clip_begin(uint32_t start_unix, int64_t t0_us);

// Appends PCM. Returns ESP_ERR_NO_MEM when the partition end was reached (data up to the end is kept).
esp_err_t store_clip_append(const void *data, size_t len);
size_t    store_clip_chunk_hint(void);      // bytes that fit before the next sector boundary
uint32_t  store_clip_room(void);            // bytes that still fit before the end of the partition
uint32_t  store_clip_len(void);
esp_err_t store_clip_end(uint32_t flags);   // verified commit; on failure the store enters the ERROR state

// ---- Live view of the clip being recorded (for BLE streaming while recording). The writer publishes a consistent
// snapshot (written under the store mutex, read by any task WITHOUT taking it, protected by a short critical section) every
// time the clip begins, grows or ends; an erase-all invalidates it. A reader may read flash [off + CLIP_HDR_SIZE, + committed) of an OPEN clip (through store_read, i.e.
// under the store mutex) and never beyond: those bytes are programmed and are never rewritten.
typedef struct {
    uint32_t epoch;         // clips begun since boot (0 = none yet: the other fields are meaningless)
    uint32_t gen;           // erase generation of the clip
    uint32_t seq;           // sequence number of the most recently begun clip
    uint32_t off;           // its header offset
    uint32_t rate;
    uint32_t start_unix;    // 0 = unknown (may still be stamped at commit)
    uint32_t committed;     // PCM bytes programmed into flash so far (even); the final length once !open
    bool     open;          // the writer is still recording it
    bool     committed_ok;  // !open: finalized with a verified header commit (false: aborted / commit failed)
} store_live_t;
bool store_live_get(store_live_t *out);                 // false until the first clip has begun
void store_live_set_waiter(void *task_handle);          // the task store_live_wait() blocks (notified on every publish)
bool store_live_wait(uint32_t timeout_ms);              // true if the writer published something (task notification)

// Pre-erase ahead of the verified end of the log (4 KB sector erases, abort checked between sectors).
esp_err_t store_topup(volatile bool *abort);
// Bump the erase generation (verified in NVS) and erase sector 0. Everything older becomes stale.
// only_if_all_transferred: fails with ESP_ERR_INVALID_STATE (nothing touched) if any committed clip is untransferred
// (checked under the store mutex, so a clip committed meanwhile is never lost).
esp_err_t store_erase(bool only_if_all_transferred);

// Zero-length committed clips (only possible after a power cut right after a clip header was written) are NOT
// abandoned: they are counted, enumerated and go through CLIP_BEGIN(len 0) -> CLIP_END -> ACK like any other clip, so
// the guarded erase never reclaims anything the phone has not acknowledged.
// Committed clips not yet acknowledged. false = unknown (store not open yet and no valid RTC hint).
bool      store_pending(uint32_t *clips, uint32_t *bytes);
// Clear CLIP_FLAG_TRANSFERRED of the clip (generation, seq, offset) as ONE checked operation under the store mutex:
// the header at `off` must be a valid committed clip of that generation with that seq, else ESP_ERR_NOT_FOUND and
// nothing is written. Verified NOR write (1 -> 0 only), idempotent. If the write cannot be verified the counters are
// rebuilt from flash and the RTC snapshot is dropped, so they can never disagree with the headers.
esp_err_t store_mark_transferred(uint32_t gen, uint32_t seq, uint32_t off);
// Find a finalized clip by sequence number (scans headers from the start of the log).
store_iter_t store_find_seq(uint32_t seq, clip_info_t *ci);

// Iterate finalized clips below `end` (snapshot of info.wp). Start with *cursor = 0. Takes the store mutex, so it
// never collides with a write/erase.
store_iter_t store_iter(uint32_t *cursor, uint32_t end, clip_info_t *ci);
esp_err_t    store_read(uint32_t off, void *buf, size_t len);   // also under the store mutex

// Validated access for the BLE transfer. A clip is identified by (erase generation, seq, header offset).
// store_clip_final: ESP_OK = committed clip with its verified final header in *ci; ESP_ERR_INVALID_STATE = still being
// recorded; ESP_ERR_NOT_FOUND = not (or no longer) there: never committed (failed commit), erased, or the space was reused.
esp_err_t store_clip_final(uint32_t gen, uint32_t seq, uint32_t off, clip_info_t *ci);
// store_read_clip: reads PCM [pcm_off, pcm_off + n) of that clip under the store mutex after re-checking identity,
// generation and range (an open clip only up to its programmed length). ESP_ERR_NOT_FOUND = identity / generation mismatch,
// ESP_ERR_INVALID_SIZE = outside the clip.
esp_err_t store_read_clip(uint32_t gen, uint32_t seq, uint32_t off, uint32_t pcm_off, void *buf, size_t n);
