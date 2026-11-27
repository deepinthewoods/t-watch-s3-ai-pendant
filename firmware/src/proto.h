// Pure (no ESP-IDF / FreeRTOS) protocol + time helpers, compiled both into the firmware and on the host with gcc
// (see firmware/host_test/test_proto.py). Contract: docs/ble-protocol.md (v2). All integers little-endian.
#pragma once
#include <stdint.h>
#include <stddef.h>
#include <stdbool.h>

#ifdef __cplusplus
extern "C" {
#endif

#define PROTO_VERSION        2
#define PROTO_LIVE_LEN       0xFFFFFFFFu   // CLIP_BEGIN byte_length of a clip that is still being recorded

// CONTROL writes (app -> watch)
#define PROTO_OP_SET_TIME    0x01
#define PROTO_OP_START       0x02
#define PROTO_OP_ACK         0x03
#define PROTO_OP_RESEND      0x04
#define PROTO_OP_DONE        0x05
// CONTROL notifications (watch -> app)
#define PROTO_EVT_CLIP_BEGIN 0x81
#define PROTO_EVT_CLIP_END   0x82
#define PROTO_EVT_ALL_SENT   0x83
#define PROTO_EVT_ERROR      0x84
// ERROR codes
#define PROTO_ERR_FLASH_READ 1
#define PROTO_ERR_BUSY       2
#define PROTO_ERR_BAD_CMD    3

#define PROTO_INFO_SIZE        16
#define PROTO_CLIP_BEGIN_SIZE  17
#define PROTO_CLIP_END_SIZE    9
#define PROTO_ALL_SENT_SIZE    5
#define PROTO_ERROR_SIZE       2
#define PROTO_DATA_HDR_SIZE    4
#define PROTO_MAX_CMD_SIZE     5
#define PROTO_MAX_ATTR_VALUE   512      // ATT_MAX_ATTR_LEN: a notification value (offset + PCM) must not exceed this
#define PROTO_MAX_PCM          (PROTO_MAX_ATTR_VALUE - PROTO_DATA_HDR_SIZE)   // 508

// UUIDs in BLE wire order (little endian, as NimBLE's ble_uuid128_t.value wants them).
extern const uint8_t PROTO_UUID_SERVICE[16];
extern const uint8_t PROTO_UUID_INFO[16];
extern const uint8_t PROTO_UUID_CONTROL[16];
extern const uint8_t PROTO_UUID_DATA[16];

typedef struct {
    uint8_t  op;
    uint32_t arg;      // unix seconds (SET_TIME) or clip seq (ACK / RESEND); 0 otherwise
} proto_cmd_t;

// Parses a CONTROL write. 0 = ok; -1 = unknown opcode, empty or too short (the app gets ERROR 3). Extra trailing
// bytes are ignored (forward compatible).
int proto_parse_cmd(const uint8_t *p, size_t n, proto_cmd_t *out);

size_t proto_build_clip_begin(uint8_t *out, uint32_t seq, uint32_t rate, uint32_t byte_len, uint32_t start_unix);
size_t proto_build_clip_end(uint8_t *out, uint32_t seq, uint32_t crc);
size_t proto_build_all_sent(uint8_t *out, uint32_t clips_sent);
size_t proto_build_error(uint8_t *out, uint8_t code);
void   proto_build_data_hdr(uint8_t *out, uint32_t offset);

// PCM bytes per DATA notification: min(MTU - 7, 508), rounded down to a whole sample, so offset + PCM <= 512 even at
// MTU 517 (Android discards notifications whose value is longer than the 512-byte ATT maximum).
size_t proto_data_payload(uint16_t att_mtu);

typedef struct {
    uint8_t  battery_pct;       // 0..100, 255 = unknown
    uint16_t battery_mv;
    bool     charging, usb, buffer_full;
    uint16_t fw_version;
    uint32_t pending_bytes;
    uint32_t pending_clips;
} proto_info_t;
void proto_pack_info(uint8_t out[PROTO_INFO_SIZE], const proto_info_t *i);

// zlib / IEEE 802.3 CRC-32 (start with crc = 0, feed chunks, the result of the last call is the CRC).
uint32_t proto_crc32(uint32_t crc, const uint8_t *p, size_t n);

// ---- time: PCF8563 register codec (regs 0x02..0x08: sec/min/hour/day/weekday/month+century/year, BCD, UTC)
#define PROTO_UNIX_MIN 946684800u     // 2000-01-01 00:00:00 UTC (RTC range start)
#define PROTO_UNIX_MAX 4102444799u    // 2099-12-31 23:59:59 UTC
bool proto_rtc_encode(uint32_t unix_s, uint8_t regs[7]);      // false if outside 2000..2099; VL bit is written as 0
bool proto_rtc_decode(const uint8_t regs[7], uint32_t *unix_s); // false if VL (time invalid) or any field is invalid

// ---- BLE advertising policy (pure so it can be tested on the host)
typedef struct {
    bool     store_ready;       // clip log opened, pending counts are valid
    bool     connected;         // a central is connected or connecting (session in progress): always keeps BLE wanted
    bool     force_stop;        // sleep requested by the console
    bool     vbus;              // USB power present: advertise continuously
    uint32_t pending_clips;     // untransferred committed clips
    int32_t  window_left_ms;    // time left in the current advertising window (<= 0: none)
    int32_t  cooldown_left_ms;  // > 0: no advertising yet (just finished a session)
    bool     live;              // a crown-press recording is in flight: BLE comes up / stays up for live streaming
} proto_policy_in_t;
bool proto_policy_want_ble(const proto_policy_in_t *p);        // should the BLE stack be up (advertising / connected)?

// ---- live streaming of a growing clip (pure decision, host-tested). committed = PCM bytes of the clip programmed into
// flash (even), sent = bytes already notified, open = the writer has not finished the clip, commit_ok = it finished it
// with a verified header commit (only meaningful when !open).
typedef enum {
    PROTO_LIVE_SEND = 0,     // committed bytes are waiting: read + notify them
    PROTO_LIVE_WAIT,         // caught up, writer still recording: wait for more
    PROTO_LIVE_END,          // caught up and the clip is final: CLIP_END
    PROTO_LIVE_DISCARD,      // the writer gave the clip up (error) or the counters are inconsistent: ERROR 1
} proto_live_act_t;
proto_live_act_t proto_live_next(uint32_t committed, uint32_t sent, bool open, bool commit_ok);
// Bytes to read/send next: min(committed - sent, max_chunk), rounded down to a whole sample.
size_t proto_live_chunk(uint32_t committed, uint32_t sent, size_t max_chunk);

// ACK scope (decided at INGRESS): `end_ord` = order mark taken once the clip's CLIP_END was accepted for sending (0 = never
// sent), `ack_ord` = order number the ACK write got when it ARRIVED. Only an ACK that arrived after the CLIP_END counts.
bool proto_ack_in_scope(uint32_t end_ord, uint32_t ack_ord);
// A clip begun after START (seq >= start_seq, start_seq != 0) was pressed during the session: it goes right after the clip
// in flight instead of behind the whole backlog.
bool proto_live_first(uint32_t start_seq, uint32_t seq);

// Release tail: how much longer to record after the crown was released. A hold shorter than the minimum clip is a tap and
// gets NO tail (it is discarded at once); `tail_ms` is the configured tail.
uint32_t proto_release_tail_ms(uint32_t hold_ms, uint32_t min_clip_ms, uint32_t tail_ms);

// Smart release tail decision (pure). Called while the tail runs: `release_us` = when the crown was released, `last_voice_us` =
// time of the latest voice frame (0 = none). STOP_MAX: max_ms after the release. STOP_SILENCE: at least min_ms after the
// release AND silence_ms without voice. Otherwise CONTINUE.
typedef enum { PROTO_TAIL_CONTINUE = 0, PROTO_TAIL_STOP_SILENCE, PROTO_TAIL_STOP_MAX } proto_tail_t;
proto_tail_t proto_tail_decide(int64_t now_us, int64_t release_us, int64_t last_voice_us,
                               uint32_t min_ms, uint32_t silence_ms, uint32_t max_ms);

// Auto-reclaim (guarded erase of fully acknowledged clips): idle = no recording / test in progress, link_up = a central is
// connected OR the host reports a link (so a session in progress is never disturbed), writer_idle = no flash job queued.
bool proto_reclaim_due(bool idle, bool link_up, bool writer_idle, bool store_ready, uint32_t fail_count,
                       uint32_t pending_clips, uint32_t clips, bool open_clip);

// Timer-wake back-off while clips are pending on battery: `age_s` since the last recording / connection attempt.
//   age < p1_len            -> r1
//   age < p1_len + p2_len   -> r2
//   otherwise               -> r3
uint32_t proto_backoff_period_s(uint32_t age_s, uint32_t p1_len, uint32_t r1, uint32_t r2, uint32_t p2_len, uint32_t r3);

#ifdef __cplusplus
}
#endif
