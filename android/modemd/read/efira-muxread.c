/*
 * efira-muxread: a MediaTek modem's raw log through the phone's own MediaTek helper (android/modemd/efira-mtkd.c: how
 * it keeps records, over-the-air messages and the agent's events, and its answers, unchanged), on a computer — as
 * efira-qdss does for Qualcomm DIAG. The Mac's raw log converter (shared/engine/raw, efira.raw.Open) reads what it prints
 * and writes the modem log with the app's code (MediatekSource's agent round).
 *
 *   efira-muxread [--anchor <ms>] [--end <ms>] [--rate <ms>] [--codes <n,…>] [--recent <n,…>] <muxz|muxraw>:<file>…
 *
 * In, the parts in order (an MDLog folder's .muxz in name order: one log):
 *   muxz:   the phone's own modem log: "MUZ" 1A, then [u8 tag][u16 length][value]… up to tag 0 (whose value is "MUZ" 1A
 *           again) — a0 the chip ("MT6899"), a1 the modem's software, 03 [u32 start, unix s][i32 its UTC offset, s][name];
 *           then blocks [u24 unpacked length][u24 packed length][Snappy], read one at a time.
 *   muxraw: the logger port's bytes as Efira's «Save raw DIAG» writes them, no wall time.
 * Both hold the logger's frames: u32 0x10EFCAAC, u32 length, u32 kind, u32 the XOR of the three; a data frame's (kind
 * 0x10) payload is records [u8 type][u24 length]…. The log's time is the helper's ("The time in a log"): the text trace's
 * counter and the modem's ms in the records of the physical layer and RRC. The wall time is the part's start (03) — or
 * --anchor, or for a .muxraw --end less the log's length — plus the log's own; a recording's first part begins with what
 * the modem had held from before, so its start stands for the beginning found by the helper's start_look.
 *
 * Out, a line each, as the app asks the helper live: once every --rate ms (1000) of the log's time
 *   O <the helper's "ota" reply>                  the messages over the air since the last (also asked when 384 wait)
 *   C <the helper's "recent" reply for --recent>  the events, random access, SIP… records since the last (also at 768)
 *   R <ms> <the helper's "records" reply for --codes>   the last records of each code, with their ages
 * then
 *   H <json>   what the head said: {"chip":…,"software":…,"start":<unix ms>,"offset":<s>} (the first part's)
 *   E <frames> <bad frame bytes> <records> <rounds> <time: 0 from the head or --anchor, 2 from --end, 3 none> <first ms> <last ms>
 *     <blocks unpacked> <blocks bad>
 * and on the error stream «P <0..1>» as it reads. More than MAX_PARTS parts: refused (exit 2), none read.
 *
 * Not read: md_monitor traps (a Helio's export without the agent) and the classic trace — they need the modem's own
 * md1_mdmlayout, which an MDLog folder does not hold; L1's compact traces (most of a log's bytes) need the vendor's tool.
 *
 * Build: engine/build-muxread.sh (cc -O2 -w -I android/modemd/test/host; xattr shims: a Mac's take six arguments);
 * for the phone app, android/modemd/build-readers.sh (the NDK: bionic has the four-argument ones).
 */
#include <sys/xattr.h>
#ifdef __APPLE__
#define getxattr(p, n, v, s) getxattr(p, n, v, s, 0, 0)
#define setxattr(p, n, v, s, f) setxattr(p, n, v, s, 0, f)
#define lsetxattr(p, n, v, s, f) setxattr(p, n, v, s, 0, (f) | XATTR_NOFOLLOW)
#define lgetxattr(p, n, v, s) getxattr(p, n, v, s, 0, XATTR_NOFOLLOW)
#endif
#include <sys/socket.h>
#ifndef SOCK_CLOEXEC
#define SOCK_CLOEXEC 0
#endif
#ifndef SO_PEERCRED
#define SO_PEERCRED 0
struct ucred { int pid, uid, gid; };
#define accept4(a, b, c, d) accept(a, b, c)
#endif
#include <time.h>
#include <stdio.h>
#include <limits.h>
#include <sys/stat.h>
static long long trace_ms;
static int trace_clock(int id, struct timespec *t) { (void)id; t->tv_sec = trace_ms / 1000; t->tv_nsec = trace_ms % 1000 * 1000000; return 0; }
#define clock_gettime(id, t) trace_clock(id, t)
#define main helper_main
#include "../../../android/modemd/efira-mtkd.c"
#undef main
#undef clock_gettime

#define MAX_PARTS 256
#define ROUND_GAP_MS 3600000LL
#define LEAP_MS 3600000             /* a stamp further ahead is of another clock */
#define LOOK_BYTES (64 << 20)       /* the beginning of a recording is looked for in so much of a part */
#define APART_MS 30000              /* two times of one moment that far apart are not of one recording */

typedef struct { int muz; const char *path; long long size; } Part;
static Part parts[MAX_PARTS];
static int nparts;
static long long total_bytes, done_bytes;

static void progress(void) {
    static double told = -1;
    double f = total_bytes ? (double)done_bytes / total_bytes : 1;
    if (f - told < 0.005 && f < 1) return;
    told = f;
    fprintf(stderr, "P %.3f\n", f);
}

/* ── Snappy (the raw format: a varint length, then literals and copies) ── */

static int64_t unsnappy(const uint8_t *s, size_t n, uint8_t *d, size_t cap) {
    size_t i = 0, o = 0;
    uint32_t len = 0;
    int sh = 0;
    while (i < n) {
        uint8_t b = s[i++];
        len |= (uint32_t)(b & 0x7f) << sh;
        sh += 7;
        if (!(b & 0x80)) break;
        if (sh > 28) return -1;
    }
    if (len > cap) return -1;
    while (i < n) {
        uint8_t t = s[i++];
        uint32_t l, of;
        if ((t & 3) == 0) {
            l = t >> 2;
            if (l >= 60) {
                int k = (int)l - 59;
                if (i + (size_t)k > n) return -2;
                l = 0;
                for (int j = 0; j < k; j++) l |= (uint32_t)s[i++] << (8 * j);
            }
            l++;
            if (i + l > n || o + l > cap) return -2;
            memcpy(d + o, s + i, l);
            i += l;
            o += l;
            continue;
        }
        if ((t & 3) == 1) {
            if (i + 1 > n) return -3;
            l = ((t >> 2) & 7) + 4;
            of = ((uint32_t)(t >> 5) << 8) | s[i++];
        } else if ((t & 3) == 2) {
            if (i + 2 > n) return -3;
            l = (t >> 2) + 1;
            of = s[i] | s[i + 1] << 8;
            i += 2;
        } else {
            if (i + 4 > n) return -3;
            l = (t >> 2) + 1;
            of = rd32le(s + i);
            i += 4;
        }
        if (of == 0 || of > o || o + l > cap) return -3;
        for (uint32_t j = 0; j < l; j++) d[o + j] = d[o + j - of];
        o += l;
    }
    return o == len ? (int64_t)o : -4;
}

/* ── The log's time ────────────────────────────────────────────────────── */

static LogClock clock_now = {.at = -1};  /* the log's own time (the helper's "The time in a log") */
static long long anchor_wall = -1;      /* the wall time of anchor_at */
static long long anchor_at = 0;         /* a moment of the log's own time */
static long long held_until = 0;        /* the wall time the recording began at: the records before it the modem had held */
static int left;                        /* counter values to leave out with all before them */
static int timing = 3;
static long long first_ms, last_ms;
static long frames_n, frame_bad, records_n, rounds, blocks_n, blocks_bad;

/* ── Rounds ────────────────────────────────────────────────────────────── */

static char codes_json[2048] = "", recent_json[1024] = "", em_json[512] = "", recent_em_json[256] = "";
static long long round_ms = 1000, next_round;
static int64_t ota_since, recent_since;

static void ask(const char *prefix, const char *question) {
    fputs(prefix, stdout);
    fflush(stdout);
    answer(1, question);
}

static void ask_ota(void) {
    char q[96];
    snprintf(q, sizeof q, "{\"cmd\":\"ota\",\"since\":%lld}", (long long)ota_since);
    ask("O ", q);
    ota_since = ota_next - 1;
}

static void ask_recent(void) {
    char q[1536];
    snprintf(q, sizeof q, "{\"cmd\":\"recent\",\"since\":%lld%s%s%s%s%s%s}", (long long)recent_since,
             recent_json[0] ? ",\"codes\":[" : "", recent_json, recent_json[0] ? "]" : "",
             recent_em_json[0] ? ",\"em\":[" : "", recent_em_json, recent_em_json[0] ? "]" : "");
    ask("C ", q);
    recent_since = recent_next - 1;
}

static void round_out(void) {
    ask_ota();
    ask_recent();
    char head[48], q[2800];
    snprintf(head, sizeof head, "R %lld ", trace_ms);
    rounds++;
    /* Of what the modem held from before the recording only the messages and events are taken: its cells are seconds of the
     * recording before, minutes old. */
    if (trace_ms < held_until) { printf("%s{\"ok\":true,\"records\":[]}\n", head); return; }
    snprintf(q, sizeof q, "{\"cmd\":\"records\"%s%s%s%s%s%s}",
             codes_json[0] ? ",\"codes\":[" : "", codes_json, codes_json[0] ? "]" : "",
             em_json[0] ? ",\"em\":[" : "", em_json, em_json[0] ? "]" : "");
    ask(head, q);
}

/* ── Records and frames ────────────────────────────────────────────────── */

static int scanning;   /* pass one: only the modem's clock */

static LogStart start;              /* of the part looked through */
static int looking, has_before;
static uint32_t before;             /* the counter where the part before ended */

static void record(const uint8_t *p, int n) {
    if (looking) { start_look(&start, has_before ? &before : NULL, p, n); return; }
    if (left_out(&left, p, n)) return;
    if (clock_move(&clock_now, p, n, LEAP_MS) && !scanning) {
        long long wall = anchor_wall + (clock_now.at - anchor_at);
        if (wall > trace_ms || !trace_ms) trace_ms = wall;
    }
    if (scanning) return;
    if (!trace_ms) return;      /* nothing has told the time yet */
    if (!first_ms) first_ms = trace_ms;
    if (next_round == 0) next_round = trace_ms - trace_ms % round_ms + round_ms;
    /* A leap of over an hour (a damaged head, a part started much later) gets one round, not one for every step between. */
    if (trace_ms - next_round > ROUND_GAP_MS) next_round = trace_ms - trace_ms % round_ms;
    while (trace_ms >= next_round) {
        long long now = trace_ms;
        trace_ms = next_round;
        round_out();
        trace_ms = now;
        next_round += round_ms;
    }
    last_ms = trace_ms;
    records_n++;
    on_record_kept(p, n);
    if (ota_next - 1 - ota_since > OTA_RING * 3 / 4) ask_ota();
    if (recent_next - 1 - recent_since > RECENT * 3 / 4) ask_recent();
}

/* The records of a data frame's payload. */
static void payload(const uint8_t *p, long n) {
    long i = 0;
    while (i + 4 <= n) {
        long l = p[i + 1] | p[i + 2] << 8 | (long)p[i + 3] << 16;
        if ((p[i] & 0xf0) == 0 || l < 4 || i + l > n) break;
        record(p + i, (int)l);
        i += l;
    }
}

/* Frames out of a stream of bytes, the part not yet whole kept for the next call. */
static uint8_t *fbuf;
static size_t fhave, fcap;
static void frames(const uint8_t *p, size_t n, int last) {
    if (fhave + n > fcap) {
        size_t cap = fcap ? fcap : (1 << 22);
        while (cap < fhave + n) cap *= 2;
        fbuf = realloc(fbuf, cap);
        if (!fbuf) { fprintf(stderr, "out of memory\n"); exit(3); }
        fcap = cap;
    }
    if (n) memcpy(fbuf + fhave, p, n);
    fhave += n;
    size_t i = 0;
    while (i + 16 <= fhave) {
        if (rd32le(fbuf + i) != FRAME_MAGIC) { i++; frame_bad++; continue; }
        uint32_t l = rd32le(fbuf + i + 4), kind = rd32le(fbuf + i + 8), x = rd32le(fbuf + i + 12);
        if ((FRAME_MAGIC ^ l ^ kind) != x || l > FRAME_MAX) { i++; frame_bad++; continue; }
        if (i + 16 + l > fhave) break;
        frames_n++;
        if ((kind & 0xffff) == 0x10) payload(fbuf + i + 16, l);
        i += 16 + l;
    }
    if (last) { frame_bad += (long)(fhave - i); i = fhave; }
    memmove(fbuf, fbuf + i, fhave - i);
    fhave -= i;
}

/* ── Parts ─────────────────────────────────────────────────────────────── */

static char head_json[512];
static long long part_start_ms = -1;
static int part_offset_s;

/* A .muxz's head: its tags up to tag 0; where the blocks begin, −1 when it is not one. */
static long muz_head(FILE *in, int first_part) {
    uint8_t h[4];
    if (fread(h, 1, 4, in) != 4 || memcmp(h, "MUZ\x1a", 4)) return -1;
    long at = 4;
    char chip[64] = "", software[96] = "";
    long long start = -1;
    int offset = 0;
    for (int k = 0; k < 64; k++) {
        uint8_t t[3];
        if (fread(t, 1, 3, in) != 3) return -1;
        int tag = t[0], len = t[1] | t[2] << 8;
        uint8_t v[4096];
        if (len > (int)sizeof v || fread(v, 1, (size_t)len, in) != (size_t)len) return -1;
        at += 3 + len;
        if (tag == 0) break;
        if ((tag == 0xa0 || tag == 0xa1) && len > 0) {
            char *dst = tag == 0xa0 ? chip : software;
            int size = tag == 0xa0 ? (int)sizeof chip : (int)sizeof software, j = 0;
            for (int i = 0; i < len && j < size - 1 && v[i]; i++) if (v[i] >= 0x20 && v[i] < 0x7f && v[i] != '"' && v[i] != '\\') dst[j++] = (char)v[i];
            dst[j] = 0;
        }
        if (tag == 0x03 && len >= 8) {
            start = (long long)rd32le(v) * 1000;
            offset = (int32_t)rd32le(v + 4);
        }
    }
    part_start_ms = start;
    part_offset_s = offset;
    if (first_part) snprintf(head_json, sizeof head_json, "{\"chip\":\"%s\",\"software\":\"%s\",\"start\":%lld,\"offset\":%d}", chip, software, start, offset);
    return at;
}

static uint8_t packed[1 << 24], unpacked[1 << 24];

/* The next block of [in], unpacked: its length, how much of the file it took in [size]; −1 at the end. */
static int64_t block(FILE *in, uint32_t *size, uint32_t *raw) {
    uint8_t b[6];
    if (fread(b, 1, 6, in) != 6) return -1;
    *raw = b[0] | b[1] << 8 | (uint32_t)b[2] << 16;
    *size = b[3] | b[4] << 8 | (uint32_t)b[5] << 16;
    if (*size == 0 || *size > sizeof packed || fread(packed, 1, *size, in) != *size) return -1;
    int64_t got = unsnappy(packed, *size, unpacked, sizeof unpacked);
    return got < 0 ? 0 : got;
}

/* A frame may go on in the next part (the logger starts a new file where its size is reached); one cut short by the end
 * of a recording does not: the part after it begins with a frame of its own. */
static void join_part(const uint8_t *p, size_t n) {
    if (!fhave || n < 16 || rd32le(p) != FRAME_MAGIC || (FRAME_MAGIC ^ rd32le(p + 4) ^ rd32le(p + 8)) != rd32le(p + 12)) return;
    frame_bad += (long)fhave;
    fhave = 0;
}

/* Looks through a part for where its recording begins; the reader's state is as before then. */
static void look(FILE *in) {
    static uint8_t *rest;
    long long bad = frame_bad, frames_so = frames_n, bytes = 0;
    size_t had = fhave;
    if (had) { free(rest); rest = malloc(had); if (!rest) exit(3); memcpy(rest, fbuf, had); }
    memset(&start, 0, sizeof start);
    has_before = clock_now.counted;
    before = clock_now.count;
    looking = 1;
    while (bytes < LOOK_BYTES && start.begins != 1 && !(start.begins < 0 && start.counted)) {
        uint32_t size, raw;
        int64_t got = block(in, &size, &raw);
        if (got < 0) break;
        if (!bytes) join_part(unpacked, (size_t)got);
        bytes += got;
        frames(unpacked, (size_t)got, 0);
    }
    looking = 0;
    fhave = had;
    if (had) memcpy(fbuf, rest, had);
    frame_bad = bad;
    frames_n = frames_so;
}

/* Where in the log's own time the part at hand is once the counter says [count]; the clock stays as it is. */
static long long part_at(uint32_t count) {
    long long now = clock_now.at < 0 ? 0 : clock_now.at;
    int32_t on = (int32_t)(count - clock_now.count);
    if (!clock_now.counted || on < -COUNTS(CLOCK_BACK_MS))      /* taken up here, or started over */
        return now + (int64_t)(int32_t)(count - start.resumed) * COUNT_US / 1000;
    return clock_now.count_from + (clock_now.counts + on) * COUNT_US / 1000;
}

/* The wall time of the log from this part on: its head says when its file was begun, in whole seconds. */
static void part_time(int first_part, long long given) {
    long long held = start_held(&start), at;
    int goes_back = start.begins == 1 && (int64_t)(int32_t)(start.begun - start.first) * COUNT_US / 1000 >= HELD_MS;
    left = left_before(&start);
    if (first_part) {
        anchor_at = goes_back ? held : 0;
        anchor_wall = given > 0 ? given : part_start_ms + (goes_back ? 500 : 0);
        timing = 0;
    } else {
        /* Without the counter only the head tells of a pause between the parts. */
        at = start.counted ? part_at(goes_back ? start.begun : start.resumed) : clock_now.at;
        if (part_start_ms - (anchor_wall + at - anchor_at) > APART_MS) {
            anchor_wall = part_start_ms;
            anchor_at = at;
            if (!start.counted) clock_now.stamped = 0;
        }
    }
    held_until = goes_back ? anchor_wall + part_at(start.begun) - anchor_at : 0;
}

static int read_parts(void) {
    static uint8_t chunk[1 << 20];
    for (int k = 0; k < nparts; k++) {
        FILE *in = fopen(parts[k].path, "rb");
        if (!in) { fprintf(stderr, "cannot read %s\n", parts[k].path); return -1; }
        if (parts[k].muz) {
            long at = muz_head(in, k == 0);
            if (at < 0) { fprintf(stderr, "not a MediaTek log: %s\n", parts[k].path); fclose(in); return -1; }
            done_bytes += at;
            if (!scanning && part_start_ms > 0) {
                look(in);
                part_time(k == 0 || anchor_wall < 0, anchor_wall);
                rewind(in);
                muz_head(in, k == 0);
            }
            for (int first = 1;; first = 0) {
                uint32_t size, raw;
                int64_t got = block(in, &size, &raw);
                if (got < 0) break;
                if (first) join_part(unpacked, (size_t)got);
                done_bytes += 6 + size;
                blocks_n++;
                if (got != (int64_t)raw) { blocks_bad++; if (got == 0) continue; }
                frames(unpacked, (size_t)got, 0);
                if (!scanning) progress();
            }
        } else {
            size_t got;
            while ((got = fread(chunk, 1, sizeof chunk, in)) > 0) {
                done_bytes += (long long)got;
                frames(chunk, got, 0);
                if (!scanning) progress();
            }
        }
        if (k == nparts - 1) frames(NULL, 0, 1);
        fclose(in);
    }
    return 0;
}

/* "36865,28672,…" checked to be numbers and commas only. */
static int numbers(const char *s) {
    for (; *s; s++) if (!(*s >= '0' && *s <= '9') && *s != ',') return 0;
    return 1;
}

int main(int argc, char **argv) {
    long long given_anchor = -1, end = -1;
    for (int i = 1; i < argc; i++) {
        if (!strcmp(argv[i], "--anchor") && i + 1 < argc) given_anchor = atoll(argv[++i]);
        else if (!strcmp(argv[i], "--end") && i + 1 < argc) end = atoll(argv[++i]);
        else if (!strcmp(argv[i], "--rate") && i + 1 < argc) { round_ms = atoll(argv[++i]); if (round_ms < 100) round_ms = 100; }
        else if (!strcmp(argv[i], "--codes") && i + 1 < argc && numbers(argv[i + 1]) && strlen(argv[i + 1]) < sizeof codes_json) strcpy(codes_json, argv[++i]);
        else if (!strcmp(argv[i], "--recent") && i + 1 < argc && numbers(argv[i + 1]) && strlen(argv[i + 1]) < sizeof recent_json) strcpy(recent_json, argv[++i]);
        else if (!strcmp(argv[i], "--em") && i + 1 < argc && numbers(argv[i + 1]) && strlen(argv[i + 1]) < sizeof em_json) strcpy(em_json, argv[++i]);
        else if (!strcmp(argv[i], "--recent-em") && i + 1 < argc && numbers(argv[i + 1]) && strlen(argv[i + 1]) < sizeof recent_em_json) strcpy(recent_em_json, argv[++i]);
        else if (!strncmp(argv[i], "muxz:", 5) || !strncmp(argv[i], "muxraw:", 7)) {
            if (nparts == MAX_PARTS) { fprintf(stderr, "too many log parts (at most %d)\n", MAX_PARTS); return 2; }
            int muz = argv[i][3] == 'z';
            const char *path = argv[i] + (muz ? 5 : 7);
            struct stat st;
            if (stat(path, &st)) { fprintf(stderr, "cannot read %s\n", path); return 2; }
            parts[nparts++] = (Part){ muz, path, (long long)st.st_size };
            total_bytes += (long long)st.st_size;
        } else {
            fprintf(stderr, "usage: efira-muxread [--anchor ms] [--end ms] [--rate ms] [--codes n,…] [--recent n,…] muxz:<file>|muxraw:<file>…\n");
            return 2;
        }
    }
    if (!nparts) { fprintf(stderr, "no input\n"); return 2; }
    recent = calloc(RECENT, sizeof(Recent));
    rbuf = malloc(RBUF);
    otas = calloc(OTA_RING, sizeof(OtaRec));
    cbuf = malloc(CBUF);
    em_ring = calloc(EM_RING, sizeof(EmEvent));
    ring = malloc(1);
    if (!recent || !rbuf || !otas || !cbuf || !em_ring) return 3;
    agent = 1;

    if (given_anchor > 0) { anchor_wall = given_anchor; timing = 0; }
    else if (!parts[0].muz && end > 0) {
        /* No wall time in it: the last record at --end. Pass one measures the log by the modem's ms. */
        scanning = 1;
        if (read_parts()) return 2;
        scanning = 0;
        anchor_wall = end - (clock_now.at < 0 ? 0 : clock_now.at);
        clock_now = LOG_CLOCK_NEW;
        timing = 2;
        done_bytes = 0;
        frames_n = frame_bad = blocks_n = blocks_bad = 0;
    }
    if (read_parts()) return 2;
    if (trace_ms) {
        trace_ms += round_ms;
        round_out();
    }
    printf("H %s\n", head_json[0] ? head_json : "{}");
    printf("E %ld %ld %ld %ld %d %lld %lld %ld %ld\n", frames_n, frame_bad, records_n, rounds, anchor_wall < 0 ? 3 : timing,
           first_ms, last_ms, blocks_n, blocks_bad);
    fflush(stdout);
    fprintf(stderr, "P 1.000\n");
    return 0;
}
