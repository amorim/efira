/*
 * efira-qlogd: a Qualcomm modem without root, as the shell user, out of what the phone's own modem logger records. It takes
 * the DIAG packets out of the trace that writes (qdss_log.h), and puts them through the readers of the DIAG helper
 * (efira-diagd.c, taken in whole): the same figures as with root.
 *
 *   efira-qlogd -follow <folder>          a Samsung: its logger is had record what the app reads (samsung_logger.h);
 *                                         the logger's folder, /sdcard/log/cp
 *   efira-qlogd -follow <folder> -watch [-gone <component>]
 *                                         another phone: the app has the logger started and stopped, its files are only read.
 *                                         [component]: a receiver called once this helper is gone, to stop it
 *   efira-qlogd -xiaomi                   a Xiaomi: as a Samsung, through its modem test app (xiaomi_logger.h),
 *               [-catchlog | -dial]       ... or on older firmware its "catch log" app; -dial: started and stopped by the dialer's code
 *
 * One JSON object per line each way, on stdin and stdout:
 *   {"cmd":"stats","sim":1,"wait":700}    the DIAG helper's "stats"; "same" instead where the modem's time has not moved on
 *                                         since the last ones, "wait" ms at the most included. With them:
 *                                         "log": off | otp | starting | reading | stopped | failed, and "why";
 *                                         "joined": someone else's recording; "own": this helper's mask is in force;
 *                                         "rate": bytes/s; "behind": the clock, "lag": the youngest and the oldest log
 *                                         since SIM 1's, ms; "clock": how far the modem's own time is behind the
 *                                         phone's, ms; "now": the clock's wall time. Before the first log only these
 *   {"cmd":"l3" | "combos" | "raw" | "raws" | "diag", …}   the DIAG helper's
 *   {"cmd":"log_start"}                   the one-time code has been taken: the logger is started now
 *   {"cmd":"stop"}
 * What needs a command to the modem is refused: the logger takes none.
 *
 * What is recorded: Samsung's receiver takes the name of a mask, a file of DIAG commands in the logger's folder, and uses
 * one that is there already. This helper writes its own, with the logs and events the app reads and no text traces, and
 * another with every radio log for the raw stream's level 2 (changing it restarts the logger, about seven seconds). Where
 * nothing is traced with its own, Samsung's is used.
 *
 * The clock of the readers is the modem's: a log counts at the time it was made, not at the time its piece of the file
 * came (140 KB each 0.3 to 1 s; on 2G in idle each 5 s), so windows and speeds are of the modem's seconds. It is put on
 * the phone's time, which the modem's own is up to a second behind ([clock_settle]). With no logs it runs on LAG_MS behind
 * the phone's.
 */
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <sys/socket.h>
#ifndef SOCK_CLOEXEC                     /* on a Mac, for the tests */
#define SOCK_CLOEXEC 0
#endif
#ifndef SO_PEERCRED
#define SO_PEERCRED 0
struct ucred { int pid, uid, gid; };
#define accept4(a, b, c, d) accept(a, b, c)
#endif
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#define LOG_VERSION "12"

/* ── The clock ────────────────────────────────────────────────────────── */

#define LAG_MS 3000                      /* with no logs the clock runs on this far behind the phone's, */
#define LAG_MOST_MS 8000                 /* or, where they come later (2G in idle), as far as they lately did, up to this */
#define CLOCK_AHEAD_MS 2000              /* a log further ahead of the phone's clock, or further behind, is on another base: */
#define CLOCK_BEHIND_MS 60000            /* the modem's clock is not set, or the phone's was changed */
#define CLOCK_COARSE_MS 1000             /* a modem's clock that is set is behind by less than this; a log older than that came late */
#define CLOCK_SPELL_MS 30000             /* how far it is behind is known from the logs of this long and of as long before */

static int64_t clock_of(int id) {
    struct timespec t;
    clock_gettime(id, &t);
    return (int64_t)t.tv_sec * 1000 + t.tv_nsec / 1000000;
}
static int64_t real_mono(void) { return clock_of(CLOCK_MONOTONIC); }

static int64_t log_mono;                 /* the readers' uptime clock: when the latest log was made */
static int64_t log_wall;                 /* the phone's wall clock less its uptime clock */
static int64_t log_base;                 /* added to the modem's time */
static int64_t log_stamp;                /* the wall time of the log being read, 0 while none is */
static int64_t clock_late;               /* how far the modem's time is behind the phone's */
static int64_t late_least[2] = { INT64_MAX, INT64_MAX }, late_since;   /* the least a log was behind in this spell, the last */
static int64_t lag_lately;               /* how old the last pieces of the file were at the most */
static int64_t lag_least = -1, lag_most; /* how old logs were when they came, since the last "stats" */

static int log_clock(int id, struct timespec *t) {
    const int64_t ms = id == CLOCK_MONOTONIC ? log_mono : log_stamp ? log_stamp : log_mono + log_wall;
    t->tv_sec = ms / 1000;
    t->tv_nsec = ms % 1000 * 1000000;
    return 0;
}

/*
 * How far the modem's time is behind the phone's. A modem sets its clock by the network's time, whole seconds, and stays
 * as far behind as that left it (0.88 s on an SM8550: a call's bearer is there before the phone asks for the call). No
 * log comes before it is made, so the youngest tells the difference, to the few ms it took to come. Settled between two
 * pieces of the file: the logs of one keep their distances.
 */
static void clock_settle(void) {
    const int64_t mono = real_mono(), spell = mono - late_since;
    if (spell >= CLOCK_SPELL_MS) {
        late_least[1] = spell >= 2 * CLOCK_SPELL_MS ? INT64_MAX : late_least[0];
        late_least[0] = INT64_MAX;
        late_since = mono;
    }
    const int64_t least = late_least[0] < late_least[1] ? late_least[0] : late_least[1];
    if (least != INT64_MAX) clock_late = least > CLOCK_COARSE_MS ? CLOCK_COARSE_MS : least;
}

/* A log made at [ms] by the modem's clock (UTC) has come. */
static void clock_log(int64_t ms) {
    const int64_t mono = real_mono(), wall = clock_of(CLOCK_REALTIME);
    int64_t late = wall - (ms + log_base);
    if (late < -CLOCK_AHEAD_MS || late > CLOCK_BEHIND_MS) {
        log_base = wall - ms;
        late = clock_late = 0;
        late_least[0] = late_least[1] = INT64_MAX;
    }
    if (late < late_least[0]) late_least[0] = late;
    const int64_t behind = late > clock_late ? late - clock_late : 0;
    if (lag_least < 0 || behind < lag_least) lag_least = behind;
    if (behind > lag_most) lag_most = behind;
    if (behind > lag_lately) lag_lately = behind;
    log_wall = wall - mono;
    log_stamp = wall - behind;
    if (behind > 0 && mono - behind > log_mono) log_mono = mono - behind;
    else if (behind <= 0) log_mono = mono;
}

static void clock_on(void) {
    const int64_t mono = real_mono(), late = lag_lately + 200;
    const int64_t lag = late < LAG_MS ? LAG_MS : late > LAG_MOST_MS ? LAG_MOST_MS : late;
    if (mono - log_mono <= lag) return;
    log_mono = mono - lag;
    log_wall = clock_of(CLOCK_REALTIME) - mono;
}

/* ── The DIAG helper's readers ────────────────────────────────────────── */

/* md_packet() hands on what it passes by writing to a pipe: here a buffer, under a number no file has. */
#define PAIR (-2)
static uint8_t *pair_bytes;
static size_t pair_have, pair_room;
static ssize_t pair_write(int fd, const void *s, size_t n) {
    if (fd != PAIR) return write(fd, s, n);
    if (pair_have + n > pair_room) {
        uint8_t *grown = realloc(pair_bytes, pair_have + n + 65536);
        if (!grown) { errno = ENOMEM; return -1; }
        pair_bytes = grown;
        pair_room = pair_have + n + 65536;
    }
    memcpy(pair_bytes + pair_have, s, n);
    pair_have += n;
    return (ssize_t)n;
}

/* A piece of the file brings the signalling of up to two seconds at once: a change of NR mode alone 420 messages on an X70. */
#define L3_RING 1024
#define clock_gettime(id, t) log_clock(id, t)
#define write(fd, s, n) pair_write(fd, s, n)
#define main helper_main
#include "efira-diagd.c"
#undef main
#undef write
#undef clock_gettime

/* DIAG time: the upper 48 bits count 1.25 ms from the GPS epoch (1980-01-06), shown as UTC. */
#define GPS_EPOCH_MS 315964800000LL
static long long follow_logs;            /* logs and events read since this helper began (any file) */

/* What md_packet() handed on, to the readers (diag_md.h, md_reader). */
static void take_handed(void) {
    for (size_t at = 0; at + 4 <= pair_have; ) {
        const uint8_t *h = pair_bytes + at;
        const int n = h[2] | h[3] << 8, sub = h[1] == 0 || h[1] == 3 ? 1 : h[1];
        at += 4 + (size_t)n;
        if (at > pair_have) break;
        if (sub > SIMS) continue;
        if (h[1] <= 4) md_subs[h[1]] += h[0] == 1;
        if (h[0] == 1) decode_locked(sub, h[1] == 1 || h[1] == 2, h + 4, n);
        else if (h[0] == 6) event_md_locked(sub, h + 4, n);
    }
    pair_have = 0;
}

static void diag_packet(const uint8_t *p, int n) {
    const int at = n >= 8 && p[0] == 0x98 ? 8 : 0;
    if (n <= at) return;
    static int64_t last;                 /* an event has no time of its own the readers take: the last log's */
    if (p[at] == 0x10 && n >= at + 16) {
        clock_log(GPS_EPOCH_MS + (int64_t)((le_bytes(p + at + 8, 8) >> 16) * 5 / 4));
        follow_logs++;
    } else if (p[at] != 0x60 && p[at] != 0x9E) return;
    else { log_stamp = last; follow_logs++; }
    last = log_stamp;
    md_packet(PAIR, p, n);
    take_handed();
    log_stamp = 0;
}

/* ── The logger and its files ─────────────────────────────────────────── */

static const char *follow_dir = "";
static const char *mask_name = "efira";
#define LOGGER_START_EXTRA "--es", "profile", (char *)mask_name
#define LOGGER_APP_STAYS 1
#define LOGGER_PROCESS "diag_mdlog"
/* Higher rank wins when one run has both: QDSS carries the logs on boards that enable it, QMDL2 does otherwise. */
enum { CAP_QMDL = 1, CAP_QMDL2 = 2, CAP_QDSS = 3 };
static int capture_kind(const char *name) {
    size_t n = strlen(name);
    if (n > 5 && !strcasecmp(name + n - 5, ".qdss")) return CAP_QDSS;
    if (n > 6 && !strcasecmp(name + n - 6, ".qmdl2")) return CAP_QMDL2;
    if (n > 5 && !strcasecmp(name + n - 5, ".qmdl")) return CAP_QMDL;
    return 0;
}
#define CAPTURE_KIND(name) capture_kind(name)
#include "samsung_logger.h"
#include "qdss_log.h"

#define QDSS_KEEP (1 << 20)
#define QMDL_FRAME (1 << 17)

static struct qdss trace;
static int64_t trace_head = -1;          /* the head of the file still to be passed over; -1: its length is not read yet */

/* QMDL2 and QMDL: HDLC frames [packet][crc16, low byte first][0x7e], with the two bytes 0x7d 0x20 escaped. */
static uint8_t qmdl_frame[QMDL_FRAME];
static int qmdl_have, qmdl_escape, qmdl_drop;
static void qmdl_begin(void) { qmdl_have = qmdl_escape = qmdl_drop = 0; }
static void qmdl_whole(void) {
    if (!qmdl_drop && qmdl_have >= 3) {
        const int n = qmdl_have - 2;
        if (hdlc_crc(qmdl_frame, n) == le16(qmdl_frame + n)) diag_packet(qmdl_frame, n);
    }
    qmdl_have = qmdl_escape = qmdl_drop = 0;
}
static size_t qmdl_take(const uint8_t *b, size_t n) {
    for (size_t i = 0; i < n; i++) {
        uint8_t c = b[i];
        if (c == 0x7E) { qmdl_whole(); continue; }
        if (qmdl_drop) continue;
        if (qmdl_escape) { c ^= 0x20; qmdl_escape = 0; }
        else if (c == 0x7D) { qmdl_escape = 1; continue; }
        if (qmdl_have >= QMDL_FRAME) { qmdl_have = 0; qmdl_escape = 0; qmdl_drop = 1; continue; }
        qmdl_frame[qmdl_have++] = c;
    }
    return n;
}

static size_t follow_parse(const uint8_t *b, size_t n) {
    size_t at = 0;
    clock_settle();
    if (follow_kind == CAP_QDSS || follow_kind == CAP_QMDL2) {
        if (trace_head < 0) {
            if (n < 4) return 0;
            trace_head = le32(b);        /* its own four bytes included */
            if (trace_head < 4 || trace_head > QDSS_KEEP) trace_head = 0;
        }
        if (trace_head > 0) {
            at = (int64_t)n < trace_head ? n : (size_t)trace_head;
            trace_head -= (int64_t)at;
            if (trace_head > 0) return at;
        }
    } else {
        trace_head = 0;
    }
    if (follow_kind == CAP_QDSS) {
        lag_lately -= lag_lately / 4;    /* forgotten over a few pieces */
        return at + qdss_take(&trace, b + at, n - at, diag_packet);
    }
    return at + qmdl_take(b + at, n - at);
}

static void follow_fresh(void) {
    qdss_begin(&trace);
    qmdl_begin();
    trace_head = -1;
}

/* A recording joined: from shortly before its end. QDSS is entered at a 16-byte frame boundary; an HDLC stream at any
 * byte, since bytes before its first 0x7e are dropped. */
static void follow_joined(int64_t size) {
    if (follow_kind == CAP_QDSS) {
        uint8_t four[4];
        if (pread(follow_fd, four, 4, 0) != 4) return;
        const int64_t head = le32(four), from = head + ((size - FOLLOW_JOIN_TAIL - head) & ~15LL);
        if (head < 4 || head > QDSS_KEEP || from <= head) return;
        trace_head = 0;
        follow_offset = lseek(follow_fd, from, SEEK_SET);
        return;
    }
    int64_t from = size > FOLLOW_JOIN_TAIL ? size - FOLLOW_JOIN_TAIL : 0;
    if (follow_kind == CAP_QMDL2 && from > 0) {
        trace_head = 0;                  /* the head is behind us */
    } else {
        trace_head = -1;
    }
    follow_offset = lseek(follow_fd, from, SEEK_SET);
}

/* ── The masks ────────────────────────────────────────────────────────── */

#define MASK_OWN "efira"
#define MASK_ALL "efira_all"             /* every radio log and event: the raw stream's level 2 */
#define MASK_PHONE "default"             /* Samsung's */
#define MASK_WAIT_MS 15000               /* on a network, a trace of nothing but its head this long after the start: Samsung's then */
#define MASK_EVENTS 4096

static int mask_failed;                  /* nothing was traced with this helper's own; 2: nor with Samsung's */
static int mask_change;                  /* the logger was stopped for another one */
static int64_t mask_since;               /* real ms from which the trace is expected; 0: it came */
static int legacy_logger;                /* one mask of a fixed name, rewritten before a restart: builds before diag_mdlog_system, whose
                                          * receiver ignores the profile extra (Diag_default.cfg), and Xiaomi's (Diag.cfg) */
static int legacy_all;                   /* what it is: 0 the app's, 1 the raw stream's level 2, -1 none there, the phone's own then */
static int mask_theirs;                  /* Xiaomi's folder has a mask someone put there: it stays, and is what is recorded */

/* Has the modem send its diagnostics into the trace buffer, [u16 module][u16 levels, a bit each] for each module of text
 * traces: the modules of Samsung's own masks. Without the command the file stays at its head. The modem hands the buffer
 * over as it fills up, and in idle its logs alone do not fill it (nothing in 45 s on a Snapdragon 8 Gen 2). So the modules
 * and levels that write evenly in idle and grow little on a connection are left on (KB/s in idle, on a connection): 73 (54,
 * 130) and 83 without its first level (84, 250; that level 180, 1100) in NR, 9 in LTE, the others wherever the phone is. */
static const struct { uint8_t module, levels; } TRACE_MODULES[] = {
    { 9, 0x02 }, { 11, 0 }, { 13, 0 }, { 15, 0 }, { 16, 0 }, { 18, 0 }, { 42, 0x07 }, { 45, 0 }, { 47, 0 }, { 52, 0 },
    { 53, 0 }, { 54, 0x03 }, { 61, 0 }, { 64, 0 }, { 73, 0xBF }, { 76, 0x03 }, { 80, 0 }, { 83, 0x3E }, { 84, 0 }, { 85, 0 },
    { 86, 0 }, { 87, 0 }, { 98, 0 }, { 99, 0 }, { 100, 0 }, { 101, 0 }, { 103, 0 }, { 105, 0 }, { 107, 0x02 }, { 108, 0 },
    { 109, 0 }, { 110, 0 }, { 124, 0 }, { 125, 0 }, { 126, 0 },
};
#define TRACES ((int)(sizeof TRACE_MODULES / sizeof TRACE_MODULES[0]))
#define TRACE_HEAD 20
static int trace_command(uint8_t *p) {
    static const uint8_t head[TRACE_HEAD] = { 0x4B, 0x44, 0x01, 0x90, 0x26, 0, 0, 0, 1, 0, 0, 0, 1, 0, 0, 0, TRACES };
    memset(p, 0, TRACE_HEAD + 4 * TRACES);
    memcpy(p, head, sizeof head);
    for (int i = 0; i < TRACES; i++) {
        p[TRACE_HEAD + 4 * i] = TRACE_MODULES[i].module;
        p[TRACE_HEAD + 4 * i + 2] = TRACE_MODULES[i].levels;
    }
    return TRACE_HEAD + 4 * TRACES;
}

static void mask_frame(FILE *f, const uint8_t *p, int n) {
    const uint16_t crc = hdlc_crc(p, n);
    for (int i = 0; i < n + 2; i++) {
        const uint8_t b = i < n ? p[i] : (uint8_t)(i == n ? crc : crc >> 8);
        if (b == 0x7D || b == 0x7E) { fputc(0x7D, f); fputc(b ^ 0x20, f); }
        else fputc(b, f);
    }
    fputc(0x7E, f);
}

static void mask_logs(FILE *f, int equipment, const uint8_t *bits, int items) {
    static uint8_t p[16 + 512];
    memset(p, 0, 16);
    p[0] = 0x73;
    p[4] = 3;                            /* set the mask */
    p[8] = (uint8_t)equipment;
    p[12] = (uint8_t)items;
    p[13] = (uint8_t)(items >> 8);
    memcpy(p + 16, bits, (size_t)(items + 7) / 8);
    mask_frame(f, p, 16 + (items + 7) / 8);
}

/* [u8 0x82][u8 0][u16 0][u16 bits][the bits] */
static void mask_events(FILE *f, const uint8_t *bits, int count) {
    static uint8_t p[6 + MASK_EVENTS / 8];
    memset(p, 0, sizeof p);
    p[0] = 0x82;
    p[4] = (uint8_t)count;
    p[5] = (uint8_t)(count >> 8);
    memcpy(p + 6, bits, (size_t)(count + 7) / 8);
    if (count & 7) p[6 + count / 8] &= (uint8_t)((1 << (count & 7)) - 1);
    mask_frame(f, p, 6 + (count + 7) / 8);
}

/* The DIAG commands the logger is to send at its start, into the file [path]. */
static int mask_texts;                   /* the text traces go into it: what is written comes sooner (xiaomi_slow()) */

static int mask_write_to(const char *path, int all) {
    FILE *f = fopen(path, "w");
    if (!f) return 0;
    const uint8_t texts[] = { 0x7D, 5, 0, 0, mask_texts ? 0x1F : 0, 0, 0, 0 };
    static const uint8_t version[] = { 0 }, build[] = { 0x7C }, logs_off_[] = { 0x73, 0, 0, 0, 0, 0, 0, 0 };
    mask_frame(f, version, sizeof version);
    mask_frame(f, build, sizeof build);
    mask_frame(f, texts, sizeof texts);
    mask_frame(f, logs_off_, sizeof logs_off_);
    for (int equipment = 0; equipment < 16; equipment++) {
        uint8_t bits[512] = { 0 };
        int items = 0;
        for (int item = 0; item < 4096; item++) {
            const uint16_t code = (uint16_t)(equipment << 12 | item);
            const int radio = equipment == 1 || equipment == 4 || equipment == 5 || equipment == 7 || equipment == 0xB || equipment == 0xD;
            int wanted = in_codes(code) >= 0 || (all && radio);
            for (int i = 0; i < N_STANDARD_CODES && !wanted; i++) wanted = STANDARD_CODES[i] == code;
            if (!wanted) continue;
            bits[item >> 3] |= (uint8_t)(1 << (item & 7));
            items = item + 1;
        }
        if (items) mask_logs(f, equipment, bits, items);
    }
    static const uint8_t events_on[] = { 0x60, 1 };
    static uint8_t events[MASK_EVENTS / 8];
    memset(events, 0, sizeof events);
    int last = 0;
    for (int id = 0; id < MASK_EVENTS; id++) {
        int wanted = all || in_events(id);
        for (int i = 0; i < N_STANDARD_EVENTS && !wanted; i++) wanted = STANDARD_EVENTS[i] == id;
        if (!wanted) continue;
        events[id >> 3] |= (uint8_t)(1 << (id & 7));
        last = id + 1;
    }
    mask_frame(f, events_on, sizeof events_on);
    /* A file cannot ask how many events the modem has, and it may refuse a mask for more: shorter ones go first (3000, a
     * diag-router's answer; 3450, the phones' own masks'), and the last one taken stands. */
    static const int shorter[] = { 3000, 3450 };
    for (int i = 0; i < 2; i++) if (shorter[i] < last) mask_events(f, events, shorter[i]);
    mask_events(f, events, last);
    uint8_t trace_on[TRACE_HEAD + 4 * TRACES];
    mask_frame(f, trace_on, trace_command(trace_on));
    mark_made(path);
    return fclose(f) == 0;
}

/* The logger asks for room for all its files at once, 800 MB for each of ten: it is told of two, and of one of the phone's
 * own log, unless someone has set the numbers. */
static void sizes_write(void) {
    char path[300];
    snprintf(path, sizeof path, "%s/silentlog_size", follow_dir);
    int fd = open(path, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0660);
    if (fd < 0) return;
    if (write(fd, "2\n1", 3) != 3) unlink(path);
    close(fd);
    mark_made(path);
}

/* ... into <folder>/Diag_<name>.cfg. */
static int mask_write(const char *name, int all) {
    char path[300];
    snprintf(path, sizeof path, "%s/Diag_%s.cfg", follow_dir, name);
    return mask_write_to(path, all);
}

/* A SIM is on a network of the modem's: only then is something traced for certain. */
static int on_network(void) {
    char types[PROP_VALUE_MAX] = "";
    __system_property_get("gsm.network.type", types);
    for (char *rest = types, *type; (type = strsep(&rest, ",")) != NULL; )
        if (type[0] && strcmp(type, "Unknown") && strcmp(type, "IWLAN")) return 1;
    return 0;
}

/* The older logger (Android 11 and before on some builds): no diag_mdlog_system, a single default config, and the
 * receiver does not pass a profile name. Its mask is therefore written as Diag_default.cfg. */
static int logger_is_legacy(void) {
    static const char *const newer[] = {
        "/system/system_ext/bin/diag_mdlog_system", "/system/bin/diag_mdlog_system",
        "/system/vendor/bin/diag_mdlog_system", "/vendor/bin/diag_mdlog_system",
    };
    for (size_t i = 0; i < sizeof newer / sizeof newer[0]; i++) if (!access(newer[i], F_OK)) return 0;
    static const char *const older[] = {
        "/system/vendor/bin/diag_mdlog", "/system/bin/diag_mdlog",
        "/system/vendor/bin/diag_mdlog_sglte", "/system/bin/diag_mdlog_sglte",
    };
    for (size_t i = 0; i < sizeof older / sizeof older[0]; i++) if (!access(older[i], F_OK)) return 1;
    return 0;
}

/* Puts [legacy_all] in the place of the one mask. */
static void mask_put(void) {
    if (!log_xiaomi) { mask_write(MASK_PHONE, legacy_all); return; }
    for (int i = 0; i < 2; i++) {
        char path[300];
        snprintf(path, sizeof path, "%s/Diag.cfg", xiaomi_dirs[i]);
        if (legacy_all < 0 || !mask_write_to(path, legacy_all)) unlink(path);
    }
    mark_line("all", legacy_all == 1 ? "1" : "0");
}

/* Which of the two masks the run gone on with was begun with; -1: neither. */
static int mask_marked(void) {
    char line[500];
    int all = -1;
    FILE *f = fopen(mark_path(), "r");
    while (f && fgets(line, sizeof line, f)) if (!strncmp(line, "all ", 4)) all = line[4] == '1';
    if (f) fclose(f);
    return all;
}

/* A logger started by the dialer's code that brings nothing of the modem on a network: a modem whose DIAG hangs, or a recorder that
 * hung on its way out, over which init starts no other. Nothing without root ends either. */
#ifndef DIAL_WAIT_MS
#define DIAL_WAIT_MS 20000
#endif
#define DIAL_WHY "the modem gives its logger nothing, restart the phone"
static int dial_silent, dial_hung;
static int64_t dial_since;               /* real ms since when follow_logs stands at */
static long long dial_logs;

/* A recorder told to end is gone in four seconds. */
static void dial_watch(void) {
    static int64_t looked, ends;
    const int64_t now = real_mono();
    if (!xiaomi_dialed() || (looked && now - looked < 500)) return;
    looked = now;
    if (logger_on() || logger_process() != 1) ends = dial_hung = 0;
    else if (!ends) ends = now;
    else if (now - ends > XIAOMI_ENDS_MS) dial_hung = 1;
}

/* The mask the app needs now, and the logger stopped for it when another is in force. */
static void mask_turn(void) {
    if (log_joined || log_watch || mask_theirs || !log_asked) return;
    if (xiaomi_dialed()) {               /* only the user stops it: until then the mask in force is read on */
        if (!dial_since || log_phase != LOG_READING || follow_logs != dial_logs || !on_network()) {
            dial_since = real_mono();
            dial_logs = follow_logs;
            dial_silent = 0;
        } else if (real_mono() - dial_since > DIAL_WAIT_MS) {
            dial_silent = 1;
        }
        const int all = stream_level == 2;
        mask_change = all != legacy_all && log_phase == LOG_READING;
        if (all == legacy_all || mask_change) return;
        legacy_all = all;
        mask_put();
        return;
    }
    if (mask_failed == 2 && log_phase == LOG_STOPPED) {
        log_phase = log_outcome = LOG_FAILED;
        log_asked = INT64_MAX / 2;       /* not by itself any more */
        return;
    }
    if (legacy_logger) {
        if (mask_change) {
            if (log_phase == LOG_READING) {
                if (log_xiaomi) xiaomi_stop_again();
                return;
            }
            mask_change = 0;
            mask_put();
            log_asked = 0;
            log_start();
            return;
        }
        if (log_phase != LOG_READING) { mask_since = real_mono(); return; }
        if (mask_since && (follow_kind == CAP_QDSS ? follow_bytes > 65536 : follow_logs > 0)) mask_since = 0;
        if (mask_since && !on_network()) mask_since = real_mono();
        if (mask_since && real_mono() - mask_since > MASK_WAIT_MS && mask_failed < 2 && ++mask_failed == 2) {
            snprintf(log_why, sizeof log_why, "the logger writes no trace of the modem on this phone");
            logger_broadcast("STOP");
        }
        if (mask_failed == 2) return;
        const int want_all = mask_failed && log_xiaomi ? -1 : stream_level == 2;
        if (want_all != legacy_all) {
            legacy_all = want_all;
            mask_change = 1;
            logger_broadcast("STOP");
        }
        return;
    }
    if (mask_change) {
        if (log_phase == LOG_READING) return;       /* it is still on its way out, and read meanwhile */
        mask_change = 0;
        log_asked = 0;
        log_start();
        return;
    }
    if (log_phase != LOG_READING) { mask_since = real_mono(); return; }
    if (mask_since && (follow_kind == CAP_QDSS ? follow_bytes > 65536 : follow_logs > 0)) mask_since = 0;
    if (mask_since && !on_network()) mask_since = real_mono();
    if (mask_since && real_mono() - mask_since > MASK_WAIT_MS && mask_failed < 2 && ++mask_failed == 2) {
        snprintf(log_why, sizeof log_why, "the logger writes no trace of the modem on this phone");
        logger_broadcast("STOP");
    }
    if (mask_failed == 2) return;
    const char *wanted = mask_failed ? MASK_PHONE : stream_level == 2 ? MASK_ALL : MASK_OWN;
    if (!strcmp(wanted, mask_name)) return;
    mask_name = wanted;
    mask_change = 1;
    logger_broadcast("STOP");
}

/* The logger's app also keeps the phone's own log, five files of up to 25 MB each before it begins another: what is
 * written is taken away (a file open in it goes when it is closed). */
#define PHONE_LOG_MS 20000
static void phone_log_clear(void) {
    static int64_t at;
    if (log_joined || log_watch || log_xiaomi || !follow_since || real_mono() - at < PHONE_LOG_MS) return;
    at = real_mono();
    char dir[300];
    snprintf(dir, sizeof dir, "%s/ap_silentlog", follow_root);
    DIR *d = opendir(dir);
    if (!d) return;
    for (struct dirent *e; (e = readdir(d)); ) {
        char run[600];
        struct stat st;
        snprintf(run, sizeof run, "%s/%s", dir, e->d_name);
        if (e->d_name[0] == '.' || lstat(run, &st) || !S_ISDIR(st.st_mode)) continue;
        DIR *files = opendir(run);
        if (!files) continue;
        for (struct dirent *f; (f = readdir(files)); ) {
            char path[900];
            snprintf(path, sizeof path, "%s/%s", run, f->d_name);
            if (f->d_name[0] != '.' && !lstat(path, &st) && S_ISREG(st.st_mode) && st.st_mtime >= follow_since) unlink(path);
        }
        closedir(files);
    }
    closedir(d);
}

/* ── The requests ─────────────────────────────────────────────────────── */

#define STATS_LEAST_MS 100               /* a window shorter than this waits for the next piece of the file, */
#define STATS_WAIT_MS 700                /* no longer than this, or than "wait": the answer is "same" then */

/* Waits up to [ms] for the file to grow, and reads it. */
static void files_turn(int ms) {
    struct pollfd events = { follow_events, POLLIN, 0 };
    if (poll(&events, 1, !follow_watching() && ms > 50 ? 50 : ms) > 0 && events.revents) follow_events_read();
    while (log_turn()) { }
    clock_on();
}

static int say_log_stats(int fd, const char *line) {
    static char text[49152 + 1024];
    const char *which = after(line, "\"sim\":");
    const int slot = which && atoi(which) == 2;
    const char *wait = after(line, "\"wait\":");
    const int64_t until = real_mono() + (wait && atoi(wait) >= 0 && atoi(wait) < STATS_WAIT_MS ? atoi(wait) : STATS_WAIT_MS);
    while (log_phase == LOG_READING && n_logs && now_ms() - sims[slot].window_start < STATS_LEAST_MS && real_mono() < until) files_turn(50);
    int n;
    if (n_logs && now_ms() - sims[slot].window_start < STATS_LEAST_MS) {
        n = sprintf(text, "{\"ok\":true,\"version\":\"%s\",\"logs\":%ld,\"same\":true", HELPER_VERSION, n_logs);
    } else if (n_logs) {
        lte_up_settle();
        n = write_stats(text, 49152, slot + 1);
        if (n < 0) return -1;
        while (n > 0 && text[n - 1] != '}') n--;
        n--;
    } else {
        n = sprintf(text, "{\"ok\":true,\"version\":\"%s\",\"logs\":0", HELPER_VERSION);
    }
    char why[sizeof log_why];
    int k = 0;
    for (const char *c = dial_silent || dial_hung ? DIAL_WHY : log_why; *c; c++) if (*c != '"' && *c != '\\') why[k++] = *c;
    why[k] = 0;
    n += snprintf(text + n, sizeof text - (size_t)n, ",\"log\":\"%s\",\"why\":\"%s\",\"joined\":%s,\"redial\":%s,\"own\":%s,\"rate\":%.0f,\"behind\":%lld,\"lag\":[%lld,%lld],\"clock\":%lld,\"now\":%lld}\n",
                  dial_silent || dial_hung ? LOG_WORDS[LOG_FAILED] : mask_change && log_phase != LOG_READING ? LOG_WORDS[LOG_STARTING] : log_word(), why, log_joined ? "true" : "false", xiaomi_dialed() && mask_change ? "true" : "false",
                  !log_joined && !mask_failed ? "true" : "false", follow_rate, (long long)(real_mono() - log_mono), (long long)lag_least, (long long)lag_most, (long long)clock_late, (long long)(log_mono + log_wall));
    if (!slot) {                         /* the first of a round */
        lag_least = -1;
        lag_most = 0;
    }
    return write_all(fd, text, (size_t)n);
}

static int log_answer(int fd, const char *line) {
    static const char *const PASSED[] = { "\"l3\"", "\"combos\"", "\"raw\"", "\"raws\"", "\"diag\"", "\"stop\"" };
    if (strstr(line, "\"stats\"")) return say_log_stats(fd, line);
    if (strstr(line, "\"log_start\"")) {
        if (mask_failed == 2) mask_failed = 0;
        log_again();
        return say(fd, "{\"ok\":true}\n");
    }
    if (strstr(line, "\"version\"")) return say(fd, "{\"ok\":true,\"version\":\"" LOG_VERSION "/" HELPER_VERSION "\"}\n");
    for (size_t i = 0; i < sizeof PASSED / sizeof PASSED[0]; i++) {
        long unused;
        if (strstr(line, PASSED[i])) return answer(fd, line, &unused);
    }
    return say(fd, "{\"ok\":false,\"error\":\"not without root\"}\n");
}

/* The masks and the sizes, before the logger's start. */
static void log_set_up(void) {
    if (log_xiaomi) {
        mkdir(XIAOMI_ABOVE, 0770);
        mask_theirs = 0;
        for (int i = 0; i < 2; i++) {
            char path[300];
            mkdir(xiaomi_dirs[i], 0770);
            snprintf(path, sizeof path, "%s/Diag.cfg", xiaomi_dirs[i]);
            mask_theirs |= !access(path, F_OK);
        }
        legacy_logger = 1;
        legacy_all = 0;
        if (log_taken) {                 /* the mask is of the helper before, and in force */
            legacy_all = mask_marked();
            mask_theirs = legacy_all < 0;
        }
        mask_texts = xiaomi_slow();
        if (!log_taken && !mask_theirs) mask_put();
        return;
    }
    mkdir(follow_root, 0770);
    mkdir(follow_dir, 0770);
    legacy_logger = logger_is_legacy();
    if (legacy_logger) {
        mask_name = MASK_PHONE;
        legacy_all = 0;
        if (!mask_write(MASK_PHONE, 0)) mask_failed = 1;
    } else if (!mask_write(MASK_OWN, 0) || !mask_write(MASK_ALL, 1)) {
        mask_failed = 1;
        mask_name = MASK_PHONE;
    }
    sizes_write();
}

static int log_main(void) {
    /* Whatever a child prints must not get among the answers. */
    int in = fcntl(0, F_DUPFD_CLOEXEC, 3), out = fcntl(1, F_DUPFD_CLOEXEC, 3), null = open("/dev/null", O_RDWR | O_CLOEXEC);
    if (in < 0 || out < 0 || null < 0) return 3;
    dup2(null, 0);
    dup2(null, 1);
    dup2(null, 2);
    follow_buf = malloc(FOLLOW_BUF);
    if (!follow_buf) return 3;
    snprintf(follow_root, sizeof follow_root, "%s", follow_dir);
    char *slash = log_xiaomi ? NULL : strrchr(follow_root, '/');   /* Xiaomi's folder has others' beside it */
    if (slash && slash != follow_root) *slash = 0;
#ifdef __linux__
    follow_events = inotify_init1(IN_CLOEXEC | IN_NONBLOCK);
#endif
    log_mono = real_mono();
    log_wall = clock_of(CLOCK_REALTIME) - log_mono;
    for (int i = 0; i < SIMS; i++) sims[i].window_start = now_ms();
    md_only = 1;                         /* no DCI client: a command finds no session to go to */
    lib_route = "none";
    modem_up.on = 1;
    follow_fresh();
    log_open();
    static char line[4096];
    int len = 0, over = 0;
    int64_t last_request = real_mono();
    while (!ending && real_mono() - last_request <= WATCHDOG_MS) {
        struct pollfd pf[2] = {{in, POLLIN, 0}, {follow_events, POLLIN, 0}};   /* poll() passes over a negative one */
        int ready = poll(pf, 2, log_phase != LOG_READING ? 200 : follow_watching() ? FOLLOW_WAKE_MS : 50);
        if (ready < 0 && errno != EINTR) break;
        if (ready > 0 && pf[1].revents) follow_events_read();
        while (log_turn()) { }
        clock_on();
        mask_turn();
        dial_watch();
        phone_log_clear();
        stream_idle(now_ms());
        if (ready <= 0 || !pf[0].revents) continue;
        char buf[4096];
        ssize_t got = read(in, buf, sizeof buf);
        if (got <= 0) break;             /* the app is gone */
        int failed = 0;
        for (ssize_t j = 0; j < got && !failed; j++) {
            if (buf[j] != '\n') {
                if (len < (int)sizeof line - 1) line[len++] = buf[j]; else over = 1;
                continue;
            }
            line[len] = 0;
            last_request = real_mono();
            failed = (over ? say(out, "{\"ok\":false,\"error\":\"request too long\"}\n") : log_answer(out, line)) < 0;
            len = 0;
            over = 0;
        }
        if (failed) break;
    }
    follow_close();
    return 0;                            /* the guard sees the pipe close and stops the logger */
}

#ifndef EFIRA_TEST
int main(int argc, char **argv) {
    const char *folder = helper_option(argc, argv, "-follow");
    for (int i = 1; i < argc; i++) {
        if (!strcmp(argv[i], "-watch")) log_watch = 1;
        if (!strcmp(argv[i], "-xiaomi")) log_xiaomi = 1;
        if (!strcmp(argv[i], "-catchlog")) xiaomi_way = XIAOMI_CATCHLOG;
        if (!strcmp(argv[i], "-dial")) xiaomi_way = XIAOMI_DIAL;
    }
    if (log_xiaomi) folder = xiaomi_dirs[0];
    if (!folder) {
        fprintf(stderr, "usage: %s -follow <folder> [-watch [-gone <component>]] | -xiaomi [-catchlog | -dial]\n", argv[0]);
        return 2;
    }
    if (log_watch) log_gone_to = helper_option(argc, argv, "-gone");
    signal(SIGPIPE, SIG_IGN);
    struct sigaction on_end;
    memset(&on_end, 0, sizeof on_end);
    on_end.sa_handler = end_asked;
    sigaction(SIGTERM, &on_end, NULL);
    sigaction(SIGINT, &on_end, NULL);
    follow_dir = folder;
    return log_main();
}
#endif
