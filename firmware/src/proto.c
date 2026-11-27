#include "proto.h"
#include <string.h>

const uint8_t PROTO_UUID_SERVICE[16] = {0x61, 0xb9, 0xa1, 0x06, 0xac, 0x35, 0xc2, 0x94, 0x23, 0x45, 0xb1, 0x4c, 0x23, 0x8a, 0xcf, 0x8d};
const uint8_t PROTO_UUID_INFO[16]    = {0xf3, 0x50, 0xe7, 0x8b, 0xc5, 0xe3, 0x6e, 0x82, 0xf5, 0x49, 0xbe, 0x70, 0xcb, 0x05, 0xa2, 0x39};
const uint8_t PROTO_UUID_CONTROL[16] = {0x9f, 0x58, 0x5d, 0xf1, 0x04, 0x5c, 0x5e, 0xa6, 0xa3, 0x43, 0x3b, 0x27, 0xeb, 0x1b, 0xdb, 0x07};
const uint8_t PROTO_UUID_DATA[16]    = {0x2e, 0xe1, 0x98, 0x23, 0x5e, 0xf7, 0x59, 0x96, 0x9b, 0x4d, 0x7d, 0x69, 0x92, 0x7d, 0x91, 0x61};

static void put_u16(uint8_t *p, uint16_t v) { p[0] = (uint8_t)v; p[1] = (uint8_t)(v >> 8); }
static void put_u32(uint8_t *p, uint32_t v)
{
    p[0] = (uint8_t)v; p[1] = (uint8_t)(v >> 8); p[2] = (uint8_t)(v >> 16); p[3] = (uint8_t)(v >> 24);
}
static uint32_t get_u32(const uint8_t *p)
{
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}

int proto_parse_cmd(const uint8_t *p, size_t n, proto_cmd_t *out)
{
    if (!p || !n || !out) return -1;
    out->op = p[0];
    out->arg = 0;
    switch (p[0]) {
    case PROTO_OP_START:
    case PROTO_OP_DONE:
        return 0;
    case PROTO_OP_SET_TIME:
    case PROTO_OP_ACK:
    case PROTO_OP_RESEND:
        if (n < 5) return -1;
        out->arg = get_u32(p + 1);
        return 0;
    default:
        return -1;
    }
}

size_t proto_build_clip_begin(uint8_t *out, uint32_t seq, uint32_t rate, uint32_t byte_len, uint32_t start_unix)
{
    out[0] = PROTO_EVT_CLIP_BEGIN;
    put_u32(out + 1, seq);
    put_u32(out + 5, rate);
    put_u32(out + 9, byte_len);
    put_u32(out + 13, start_unix);
    return PROTO_CLIP_BEGIN_SIZE;
}

size_t proto_build_clip_end(uint8_t *out, uint32_t seq, uint32_t crc)
{
    out[0] = PROTO_EVT_CLIP_END;
    put_u32(out + 1, seq);
    put_u32(out + 5, crc);
    return PROTO_CLIP_END_SIZE;
}

size_t proto_build_all_sent(uint8_t *out, uint32_t clips_sent)
{
    out[0] = PROTO_EVT_ALL_SENT;
    put_u32(out + 1, clips_sent);
    return PROTO_ALL_SENT_SIZE;
}

size_t proto_build_error(uint8_t *out, uint8_t code)
{
    out[0] = PROTO_EVT_ERROR;
    out[1] = code;
    return PROTO_ERROR_SIZE;
}

void proto_build_data_hdr(uint8_t *out, uint32_t offset) { put_u32(out, offset); }

size_t proto_data_payload(uint16_t att_mtu)
{
    if (att_mtu < 23) att_mtu = 23;                  // ATT default MTU
    size_t pcm = (size_t)att_mtu - 3 - PROTO_DATA_HDR_SIZE;
    if (pcm > PROTO_MAX_PCM) pcm = PROTO_MAX_PCM;    // total value <= 512 (ATT max attribute length; Android drops larger)
    return pcm & ~(size_t)1;
}

void proto_pack_info(uint8_t out[PROTO_INFO_SIZE], const proto_info_t *i)
{
    memset(out, 0, PROTO_INFO_SIZE);
    out[0] = PROTO_VERSION;
    out[1] = i->battery_pct;
    put_u16(out + 2, i->battery_mv);
    out[4] = (uint8_t)((i->charging ? 1 : 0) | (i->usb ? 2 : 0) | (i->buffer_full ? 4 : 0));
    out[5] = 0;
    put_u16(out + 6, i->fw_version);
    put_u32(out + 8, i->pending_bytes);
    put_u32(out + 12, i->pending_clips);
}

uint32_t proto_crc32(uint32_t crc, const uint8_t *p, size_t n)
{
    static const uint32_t t[16] = {
        0x00000000, 0x1DB71064, 0x3B6E20C8, 0x26D930AC, 0x76DC4190, 0x6B6B51F4, 0x4DB26158, 0x5005713C,
        0xEDB88320, 0xF00F9344, 0xD6D6A3E8, 0xCB61B38C, 0x9B64C2B0, 0x86D3D2D4, 0xA00AE278, 0xBDBDF21C,
    };
    crc = ~crc;
    while (n--) {
        crc ^= *p++;
        crc = (crc >> 4) ^ t[crc & 15];
        crc = (crc >> 4) ^ t[crc & 15];
    }
    return ~crc;
}

// ---------------------------------------------------------------- calendar (Howard Hinnant's civil algorithms)

static int64_t days_from_civil(int64_t y, unsigned m, unsigned d)
{
    y -= m <= 2;
    int64_t era = (y >= 0 ? y : y - 399) / 400;
    unsigned yoe = (unsigned)(y - era * 400);
    unsigned doy = (153 * (m > 2 ? m - 3 : m + 9) + 2) / 5 + d - 1;
    unsigned doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    return era * 146097 + (int64_t)doe - 719468;
}

static void civil_from_days(int64_t z, int *y, unsigned *m, unsigned *d)
{
    z += 719468;
    int64_t era = (z >= 0 ? z : z - 146096) / 146097;
    unsigned doe = (unsigned)(z - era * 146097);
    unsigned yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365;
    int64_t yy = (int64_t)yoe + era * 400;
    unsigned doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    unsigned mp = (5 * doy + 2) / 153;
    *d = doy - (153 * mp + 2) / 5 + 1;
    *m = mp < 10 ? mp + 3 : mp - 9;
    *y = (int)(yy + (*m <= 2));
}

static unsigned days_in_month(int y, unsigned m)
{
    static const uint8_t dm[12] = {31, 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31};
    if (m == 2 && ((y % 4 == 0 && y % 100 != 0) || y % 400 == 0)) return 29;
    return dm[m - 1];
}

static uint8_t to_bcd(unsigned v) { return (uint8_t)(((v / 10) << 4) | (v % 10)); }
static bool from_bcd(uint8_t b, unsigned *v)
{
    if ((b & 0x0F) > 9 || (b >> 4) > 9) return false;
    *v = (unsigned)((b >> 4) * 10 + (b & 0x0F));
    return true;
}

bool proto_rtc_encode(uint32_t unix_s, uint8_t regs[7])
{
    if (unix_s < PROTO_UNIX_MIN || unix_s > PROTO_UNIX_MAX) return false;
    uint32_t days = unix_s / 86400u, rem = unix_s % 86400u;
    int y; unsigned m, d;
    civil_from_days((int64_t)days, &y, &m, &d);
    unsigned wd = (days + 4) % 7;                    // 1970-01-01 was a Thursday; 0 = Sunday
    regs[0] = to_bcd(rem % 60);                      // VL = 0
    regs[1] = to_bcd((rem / 60) % 60);
    regs[2] = to_bcd(rem / 3600);
    regs[3] = to_bcd(d);
    regs[4] = (uint8_t)wd;
    regs[5] = to_bcd(m);                             // century bit C = 0: 20xx
    regs[6] = to_bcd((unsigned)(y - 2000));
    return true;
}

bool proto_rtc_decode(const uint8_t regs[7], uint32_t *unix_s)
{
    if (regs[0] & 0x80) return false;                // VL: voltage low, integrity of the time is not guaranteed
    if (regs[5] & 0x80) return false;                // century bit set: not 20xx
    unsigned sec, min, hour, day, mon, yr;
    if (!from_bcd(regs[0] & 0x7F, &sec) || !from_bcd(regs[1] & 0x7F, &min) || !from_bcd(regs[2] & 0x3F, &hour) ||
        !from_bcd(regs[3] & 0x3F, &day) || !from_bcd(regs[5] & 0x1F, &mon) || !from_bcd(regs[6], &yr)) return false;
    if (sec > 59 || min > 59 || hour > 23 || mon < 1 || mon > 12 || day < 1) return false;
    int y = 2000 + (int)yr;
    if (day > days_in_month(y, mon)) return false;
    int64_t days = days_from_civil(y, mon, day);
    int64_t t = days * 86400 + (int64_t)hour * 3600 + (int64_t)min * 60 + sec;
    if (t < (int64_t)PROTO_UNIX_MIN || t > (int64_t)PROTO_UNIX_MAX) return false;
    *unix_s = (uint32_t)t;
    return true;
}

bool proto_policy_want_ble(const proto_policy_in_t *p)
{
    if (p->force_stop) return false;                 // the console / deep sleep: the only thing that may end a live link
    if (p->connected) return true;                   // a connection keeps BLE wanted (DONE / disconnect / no-progress timeout end it),
                                                     // even with nothing pending: the phone still needs SET_TIME / INFO / DONE
    if (!p->store_ready) return false;
    if (p->live) return true;                        // a crown press is being recorded: advertise now (ignores window / cool-down)
    if (!p->pending_clips) return false;             // advertise only while there is something to send
    if (p->cooldown_left_ms > 0) return false;
    if (p->vbus) return true;
    return p->window_left_ms > 0;
}

proto_live_act_t proto_live_next(uint32_t committed, uint32_t sent, bool open, bool commit_ok)
{
    committed &= ~1u;                                // whole samples only (an odd tail is never sent; the final length is even)
    if (!open && !commit_ok) return PROTO_LIVE_DISCARD;       // the writer gave the clip up: stop at once
    if (sent > committed) return PROTO_LIVE_DISCARD;
    if (committed > sent) return PROTO_LIVE_SEND;
    if (open) return PROTO_LIVE_WAIT;
    return commit_ok ? PROTO_LIVE_END : PROTO_LIVE_DISCARD;
}

size_t proto_live_chunk(uint32_t committed, uint32_t sent, size_t max_chunk)
{
    committed &= ~1u;
    if (committed <= sent) return 0;
    size_t n = committed - sent;
    if (n > max_chunk) n = max_chunk;
    return n & ~(size_t)1;
}

bool proto_ack_in_scope(uint32_t end_ord, uint32_t ack_ord)
{
    return end_ord != 0 && (int32_t)(ack_ord - end_ord) > 0;
}

bool proto_live_first(uint32_t start_seq, uint32_t seq)
{
    return start_seq != 0 && (int32_t)(seq - start_seq) >= 0;
}

uint32_t proto_release_tail_ms(uint32_t hold_ms, uint32_t min_clip_ms, uint32_t tail_ms)
{
    return hold_ms >= min_clip_ms ? tail_ms : 0;
}

proto_tail_t proto_tail_decide(int64_t now_us, int64_t release_us, int64_t last_voice_us,
                               uint32_t min_ms, uint32_t silence_ms, uint32_t max_ms)
{
    int64_t since_release_ms = (now_us - release_us) / 1000;
    if (since_release_ms >= (int64_t)max_ms) return PROTO_TAIL_STOP_MAX;
    if (since_release_ms < (int64_t)min_ms) return PROTO_TAIL_CONTINUE;
    int64_t since_voice_ms = last_voice_us > 0 ? (now_us - last_voice_us) / 1000 : (int64_t)1 << 40;
    return since_voice_ms >= (int64_t)silence_ms ? PROTO_TAIL_STOP_SILENCE : PROTO_TAIL_CONTINUE;
}

bool proto_reclaim_due(bool idle, bool link_up, bool writer_idle, bool store_ready, uint32_t fail_count,
                       uint32_t pending_clips, uint32_t clips, bool open_clip)
{
    if (!idle || link_up || !writer_idle || !store_ready || fail_count >= 3) return false;   // never while a link / recording is active
    return pending_clips == 0 && clips > 0 && !open_clip;
}

uint32_t proto_backoff_period_s(uint32_t age_s, uint32_t p1_len, uint32_t r1, uint32_t r2, uint32_t p2_len, uint32_t r3)
{
    if (age_s < p1_len) return r1;
    if (age_s - p1_len < p2_len) return r2;
    return r3;
}
