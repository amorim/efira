/* The DIAG packets of a Qualcomm QDSS trace, taken out as the trace grows. diag_mdlog writes such a file (.qdss) where the
 * modem sends its diagnostics into the chip's trace buffer: after its own head, CoreSight formatter frames.
 *
 *  1. A frame is 16 bytes, 15 of data or trace IDs and one of flags. The DIAG stream is what trace ID 50 carries.
 *  2. That stream is in units of 16 bytes, the first [channel:3][start:1][type:4]; type 3 is data. Where the units begin is
 *     the offset whose every 16th byte is most often a head (2 or 3), judged over QDSS_LINE bytes: 98 % of them at the right
 *     one, under 25 % at any other (Snapdragon 8 Gen 2).
 *  3. A start unit is [head][flags][u16 length][12 bytes]; the packet is length + 4 bytes and as many as flags 0x70 say.
 *     While 240 bytes or more are left they come in groups of 15 units [head][15 bytes] whose first bytes are displaced into
 *     a 16th unit; then units of 12 bytes behind three zeros, and a last one of under 12 with its words in reverse. Flags & 7:
 *     1 a whole packet, 3 / 4 / 5 its first, middle and last part. A packet whose first word is not zero is a text trace: most
 *     of the stream, left out unread.
 */
#ifndef QDSS_LOG_H
#define QDSS_LOG_H

#define QDSS_ID 50
#define QDSS_LINE 16384
#define QDSS_CHANNELS 8
#define QDSS_MOST ((1 << 16) + 32)     /* a packet's length is a u16 */
#define QDSS_JOINED (1 << 20)          /* one sent in parts, at the most */
#define QDSS_CHECK 256                 /* units between two looks at whether they still begin where they did */

struct qdss_packet {
    int on, text, flags, total, have, held;
    uint8_t data[QDSS_MOST];
    uint8_t group[15][15];
};
struct qdss {
    int id, lined;
    uint8_t *stream;                   /* of trace ID 50, not yet taken in units */
    size_t have, room;
    int seen, odd;                     /* units since the last look, and heads among them of no known type */
    struct qdss_packet of[QDSS_CHANNELS];
    struct { uint8_t *bytes; int have, on; } part[QDSS_CHANNELS];
};

static void qdss_begin(struct qdss *q) {
    q->id = q->lined = q->seen = q->odd = 0;
    q->have = 0;
    for (int c = 0; c < QDSS_CHANNELS; c++) q->of[c].on = q->part[c].on = 0;
}

/* Where the units begin in the stream's first QDSS_LINE bytes. */
static int qdss_line(const uint8_t *s) {
    int best = -1, at = 0;
    for (int from = 0; from < 16; from++) {
        int good = 0;
        for (int i = from; i < QDSS_LINE; i += 16) good += (s[i] & 15) == 2 || (s[i] & 15) == 3;
        if (good > best) { best = good; at = from; }
    }
    return at;
}

static void qdss_add(struct qdss_packet *p, const uint8_t *b, int n) {
    if (!p->text && p->have < (int)sizeof p->data) memcpy(p->data + p->have, b, (size_t)(n < (int)sizeof p->data - p->have ? n : (int)sizeof p->data - p->have));
    p->have += n;
}

/* A whole packet of a channel: handed on, or kept with the parts before it. */
static void qdss_whole(struct qdss *q, int c, void (*packet)(const uint8_t *, int)) {
    struct qdss_packet *p = &q->of[c];
    p->on = 0;
    if (p->text) return;
    int skip = 4 + (p->flags >> 4 & 7), n = p->total - skip, kind = p->flags & 7;
    if (n <= 0) return;
    if (kind == 1) { packet(p->data + skip, n); return; }
    if (kind < 3 || kind > 5) return;
    if (kind == 3) {
        if (!q->part[c].bytes) q->part[c].bytes = malloc(QDSS_JOINED);
        q->part[c].on = q->part[c].bytes != NULL;
        q->part[c].have = 0;
    }
    if (!q->part[c].on) return;
    if (q->part[c].have + n > QDSS_JOINED) { q->part[c].on = 0; return; }
    memcpy(q->part[c].bytes + q->part[c].have, p->data + skip, (size_t)n);
    q->part[c].have += n;
    if (kind == 5) {
        q->part[c].on = 0;
        packet(q->part[c].bytes, q->part[c].have);
    }
}

static void qdss_unit(struct qdss *q, const uint8_t *u, void (*packet)(const uint8_t *, int)) {
    int c = u[0] >> 5;
    struct qdss_packet *p = &q->of[c];
    if (u[0] & 0x10) {
        p->on = 1;
        p->flags = u[1];
        p->total = (u[2] | u[3] << 8) + 4 + (u[1] >> 4 & 7);
        p->have = p->held = 0;
        p->text = (u[4] | u[5] | u[6] | u[7]) != 0;
        qdss_add(p, u + 4, 12);
    } else if (!p->on) {
        return;
    } else if (p->held || p->total - p->have >= 240) {
        if (p->held < 15) {
            if (!p->text) memcpy(p->group[p->held], u + 1, 15);
            p->held++;
        } else {
            for (int i = 0; i < 15; i++) {
                qdss_add(p, u + 1 + i, 1);
                qdss_add(p, p->group[i], 15);
            }
            p->held = 0;
        }
    } else if (p->total - p->have < 12) {
        int left = p->total - p->have, words = (left + 3) >> 2;
        uint8_t turned[12];
        for (int i = 0; i < words; i++) memcpy(turned + 4 * (words - 1 - i), u + 4 + 4 * i, 4);
        qdss_add(p, turned, left);
    } else {
        qdss_add(p, u + 4, 12);
    }
    if (p->have >= p->total && !p->held) qdss_whole(q, c, packet);
}

/* Takes the whole frames of [b, b + n), handing on each packet they end; how many bytes that is. */
static size_t qdss_take(struct qdss *q, const uint8_t *b, size_t n, void (*packet)(const uint8_t *, int)) {
    n &= ~(size_t)15;
    if (q->have + n > q->room) {
        uint8_t *grown = realloc(q->stream, q->have + n);
        if (!grown) return n;
        q->stream = grown;
        q->room = q->have + n;
    }
    uint8_t *s = q->stream;
    size_t have = q->have;
    int id = q->id;
    for (const uint8_t *f = b, *end = b + n; f < end; f += 16) {
        int flags = f[15];
        for (int i = 0; i < 8; i++) {
            int even = f[2 * i];
            if (even & 1) {
                /* An ID: it holds from the next byte on, or, by the flag, from the one after. */
                int late = flags >> i & 1;
                if (late && i < 7 && id == QDSS_ID) s[have++] = f[2 * i + 1];
                id = even >> 1;
                if (!late && i < 7 && id == QDSS_ID) s[have++] = f[2 * i + 1];
            } else if (id == QDSS_ID) {
                s[have++] = (uint8_t)(even | (flags >> i & 1));
                if (i < 7) s[have++] = f[2 * i + 1];
            }
        }
    }
    q->id = id;
    size_t at = 0;
    while (1) {
        if (!q->lined) {
            if (have - at < QDSS_LINE) break;
            at += (size_t)qdss_line(s + at);
            q->lined = 1;
            q->seen = q->odd = 0;
            for (int c = 0; c < QDSS_CHANNELS; c++) q->of[c].on = q->part[c].on = 0;
        }
        if (have - at < 16) break;
        int type = s[at] & 15;
        if (type == 3) qdss_unit(q, s + at, packet);
        else if (type != 2 && type != 0) q->odd++;
        at += 16;
        if (++q->seen == QDSS_CHECK) {
            if (q->odd > QDSS_CHECK / 4) q->lined = 0;   /* bytes were lost: found anew */
            q->seen = q->odd = 0;
        }
    }
    memmove(s, s + at, have - at);
    q->have = have - at;
    return n;
}

#endif
