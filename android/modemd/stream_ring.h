/* Ring buffer of the raw stream: everything the modem sends while the app asks for it, kept by the DIAG helper
 * (diag_raw.h) and the Shannon helper, and the answer that hands it over. Entries, little-endian:
 *   [u8 kind][u8 SIM][i64 wall-clock ms][u32 length][the bytes]
 * kind: 0x10 Qualcomm log, 0x60 Qualcomm event (see diag_raw.h), 0x7F Shannon SDM frame from 0x7F to 0x7E.
 * SIM: 1, 2, or 0 when the modem names none; a Qualcomm log under a subscription that is no SIM's keeps that number
 * (efira-70). The app writes the entries into its modem log as they come ("DIAG" records, modem/log/LogRecords.kt)
 * and builds a QMDL or SDM file from them on request. When the ring overruns unread data it drops the oldest entries;
 * the next answer counts them ("lost"). The caller serializes all calls with the entries' writer (the DIAG helper's
 * lock). */
#ifndef STREAM_RING_H
#define STREAM_RING_H

#ifndef STREAM_BYTES                  /* tests use a smaller ring */
#define STREAM_BYTES (32u << 20)
#define STREAM_REPLY (1u << 20)       /* max entry bytes per answer (at least one entry, whatever its size) */
#endif
#define STREAM_ENTRY 14               /* entry header size */

static uint8_t *stream_ring;
static uint64_t stream_head, stream_tail;    /* next entry's position; oldest kept entry's (bytes, ever growing) */
static uint32_t stream_seq, stream_first;    /* newest entry's number; oldest kept entry's */
static int64_t stream_stamp;                 /* when set, the entries' time: a log read from files has its own */
static uint32_t cursor_seq;                  /* last entry handed out, and the position of the next */
static uint64_t cursor_pos;

static void ring_put(uint64_t at, const void *p, size_t n) {
    size_t i = (size_t)(at % STREAM_BYTES), first = n < STREAM_BYTES - i ? n : STREAM_BYTES - i;
    memcpy(stream_ring + i, p, first);
    if (first < n) memcpy(stream_ring, (const uint8_t *)p + first, n - first);
}

static void ring_get(uint64_t at, void *p, size_t n) {
    size_t i = (size_t)(at % STREAM_BYTES), first = n < STREAM_BYTES - i ? n : STREAM_BYTES - i;
    memcpy(p, stream_ring + i, first);
    if (first < n) memcpy((uint8_t *)p + first, stream_ring, n - first);
}

/* Length of the entry at [at], header included. */
static uint32_t ring_entry(uint64_t at) {
    uint8_t head[STREAM_ENTRY];
    ring_get(at, head, sizeof head);
    return STREAM_ENTRY + ((uint32_t)head[10] | (uint32_t)head[11] << 8 | (uint32_t)head[12] << 16 | (uint32_t)head[13] << 24);
}

/* Appends an entry, dropping the oldest to make room; no-op while the stream is off. */
static void stream_keep(int kind, int sim_number, const uint8_t *p, int n) {
    if (!stream_ring || n <= 0 || (uint32_t)n + STREAM_ENTRY > STREAM_BYTES / 4) return;
    uint32_t size = STREAM_ENTRY + (uint32_t)n;
    while (stream_head + size - stream_tail > STREAM_BYTES) {
        stream_tail += ring_entry(stream_tail);
        stream_first++;
    }
    struct timespec t;
    clock_gettime(CLOCK_REALTIME, &t);
    int64_t wall = stream_stamp ? stream_stamp : (int64_t)t.tv_sec * 1000 + t.tv_nsec / 1000000;
    uint8_t head[STREAM_ENTRY];
    head[0] = (uint8_t)kind;
    head[1] = (uint8_t)sim_number;
    memcpy(head + 2, &wall, 8);
    uint32_t length = (uint32_t)n;
    memcpy(head + 10, &length, 4);
    ring_put(stream_head, head, sizeof head);
    ring_put(stream_head + STREAM_ENTRY, p, (size_t)n);
    stream_head += size;
    stream_seq++;
}

/* Allocates the ring (empty; entry numbers continue) or frees it. 0 when out of memory. */
static int ring_on(int on) {
    if (on && !stream_ring) {
        stream_ring = malloc(STREAM_BYTES);
        if (!stream_ring) return 0;
        stream_head = stream_tail = cursor_pos = 0;
        stream_first = stream_seq + 1;
        cursor_seq = stream_seq;
    } else if (!on && stream_ring) {
        free(stream_ring);
        stream_ring = NULL;
    }
    return 1;
}

/* The answer to "diag" after entry [since]: its JSON line into [head] ({"ok":true,"level":L,"last":M,"more":bool,
 * "lost":K,"dropped":D,"bytes":B} and a newline; [hn] its length) and the bytes into [out] (the caller frees them):
 * entries after [since], oldest first, about STREAM_REPLY bytes. "last" is the number to ask from next time; "lost"
 * counts entries after [since] the ring no longer had. A [since] from another helper run (larger than any number
 * given out) or 0 starts from the oldest kept. -1 without the ring or out of memory. */
static int stream_answer(uint32_t since, int level, int dropped, char *head, size_t cap, int *hn, uint8_t **out, size_t *bytes) {
    *out = NULL;
    *bytes = 0;
    if (!stream_ring) return -1;
    uint32_t from = stream_first;
    uint64_t at = stream_tail;
    long lost = 0;
    if (since == cursor_seq && cursor_pos >= stream_tail) {
        from = cursor_seq + 1;
        at = cursor_pos;
    } else if (since > 0 && since <= stream_seq) {
        if (since + 1 < stream_first) lost = (long)(stream_first - since - 1);
        while (from <= since && at < stream_head) {
            at += ring_entry(at);
            from++;
        }
    }
    uint64_t end = at;
    uint32_t upto = from - 1;
    while (end < stream_head && (end == at || end - at + ring_entry(end) <= STREAM_REPLY)) {
        end += ring_entry(end);
        upto++;
    }
    size_t n = (size_t)(end - at);
    if (n) {
        *out = malloc(n);
        if (!*out) return -1;
        ring_get(at, *out, n);
    }
    *bytes = n;
    cursor_seq = upto;
    cursor_pos = end;
    *hn = snprintf(head, cap, "{\"ok\":true,\"level\":%d,\"last\":%u,\"more\":%s,\"lost\":%ld,\"dropped\":%d,\"bytes\":%zu}\n",
                   level, upto, end < stream_head ? "true" : "false", lost, dropped, n);
    return 0;
}

#endif
