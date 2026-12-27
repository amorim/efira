/*
 * qlogd_test.c: the helper that reads a Qualcomm modem out of Samsung's Silent log (efira-qlogd.c), against made-up
 * traces: a log cut anywhere by the writes and by the trace's own frames is read whole, at its own time; text traces are
 * left out; a burst of signalling is kept whole; after lost frames the units are found again; a modem clock that is not set is put on the phone's; "stats" with
 * nothing new are "same"; the masks written; a logger that traces nothing with them gets Samsung's; the property of a
 * recorder that is gone is cleared; a recording joined is read from near its end and left alone; nothing is left when the
 * helper goes. On the computer:
 *   cc -w -I android/modemd/test/host -o /tmp/qlogd_test android/modemd/test/qlogd_test.c && /tmp/qlogd_test /tmp
 */
#include <stdio.h>
#include <string.h>
#include <sys/system_properties.h>
#include <unistd.h>
static char dir[200], folder[220], am[220], flag[220], logged[220];
static const char *network = "NR,Unknown";
static int test_property(const char *name, char *value) {
    strcpy(value, !strcmp(name, "gsm.network.type") ? network : !strcmp(name, "dev.silentlog.on") && access(flag, F_OK) == 0 ? "On" : "");
    return (int)strlen(value);
}
#define __system_property_get(name, value) test_property(name, value)
#define LOGGER_AM am
#define LOGGER_LOGCAT "/usr/bin/true"
#define LOGGER_PROC "/tmp/efira_qlogd_test_proc"
#define FOLLOW_START_MS 2500
#define FOLLOW_AGAIN_MS 1500
#define FOLLOW_AM_MS 1500
#define FOLLOW_OFF_MS 3000
#define EFIRA_TEST
#include "../efira-qlogd.c"

static int failed;
static void am_writes(const char *trace);
static int said(const char *what);
#define CHECK(what, ok) do { int is = !!(ok); printf("%s %s\n", is ? "ok  " : "FAIL", what); failed |= !is; } while (0)

/* ── A made-up trace ──────────────────────────────────────────────────── */

static uint8_t made[8 << 20];            /* the stream of trace ID 50 */
static size_t made_n;

static void unit(int head, const uint8_t *body, int from, int n) {
    uint8_t *u = made + made_n;
    memset(u, 0, 16);
    u[0] = (uint8_t)head;
    memcpy(u + from, body, (size_t)n);
    made_n += 16;
}

/* A packet on a channel, [first] its first word: 0 for a DIAG packet, another for a text trace. */
static void packet_of(int channel, uint32_t first, int kind, const uint8_t *p, int n) {
    static uint8_t d[70000];
    memcpy(d, &first, 4);
    memcpy(d + 4, p, (size_t)n);
    int total = n + 4, at = 12;
    uint8_t body[15] = { (uint8_t)kind, (uint8_t)n, (uint8_t)(n >> 8) };
    memcpy(body + 3, d, 12);
    unit(channel << 5 | 0x13, body, 1, 15);
    while (total - at >= 240) {
        uint8_t firsts[15];
        for (int i = 0; i < 15; i++) {
            firsts[i] = d[at + 16 * i];
            unit(channel << 5 | 3, d + at + 16 * i + 1, 1, 15);
        }
        unit(channel << 5 | 3, firsts, 1, 15);
        at += 240;
    }
    for (; total - at >= 12; at += 12) unit(channel << 5 | 3, d + at, 4, 12);
    if (total > at) {
        int words = (total - at + 3) >> 2;
        uint8_t turned[12] = { 0 }, padded[12] = { 0 };
        memcpy(padded, d + at, (size_t)(total - at));
        for (int i = 0; i < words; i++) memcpy(turned + 4 * i, padded + 4 * (words - 1 - i), 4);
        unit(channel << 5 | 3, turned, 4, 12);
    }
}

static void text_of(int n) {
    static uint8_t t[60000];
    memset(t, 0x5A, sizeof t);
    packet_of(1, 0x12345678, 1, t, n);
}

/* A log of SIM [sim] made at [ms] (UTC): [n] bytes counting up from [value]. */
static int log_bytes(uint8_t *p, int sim, int code, int64_t ms, int value, int n) {
    const uint64_t ts = (uint64_t)((ms - GPS_EPOCH_MS) * 4 / 5) << 16;
    const int length = 12 + n;
    memset(p, 0, 8);
    p[0] = 0x98; p[1] = 1; p[4] = (uint8_t)sim;
    p[8] = 0x10; p[9] = 0;
    p[10] = p[12] = (uint8_t)length; p[11] = p[13] = (uint8_t)(length >> 8);
    p[14] = (uint8_t)code; p[15] = (uint8_t)(code >> 8);
    memcpy(p + 16, &ts, 8);
    for (int i = 0; i < n; i++) p[24 + i] = (uint8_t)(value + i);
    return 24 + n;
}
static void log_of(int sim, int code, int64_t ms, int value, int n) {
    static uint8_t p[66000];
    packet_of(2, 0, 1, p, log_bytes(p, sim, code, ms, value, n));
}

/* The file of the stream: its head, then frames, each naming trace ID 50, with one of another ID now and then. */
static uint8_t file[10 << 20];
static size_t file_n;
static void frames(size_t from, size_t to) {
    for (size_t at = from; at < to; at += 14) {
        for (int other = at % 700 == 0; other >= 0; other--) {
            uint8_t *f = file + file_n;
            memset(f, 0, 16);
            f[0] = (uint8_t)((other ? 21 : QDSS_ID) << 1 | 1);
            for (int i = 0; i < 14; i++) {
                const uint8_t b = other ? 0x33 : at + (size_t)i < to ? made[at + i] : 0;
                if (i & 1) { f[i + 1] = b & 0xFE; f[15] |= (uint8_t)((b & 1) << ((i + 1) / 2)); }
                else f[i + 1] = b;
            }
            file_n += 16;
        }
    }
}
static void head(void) {
    memset(file, 0xAA, 800);
    file[0] = 800 & 255; file[1] = 800 >> 8; file[2] = file[3] = 0;
    file_n = 800;
}

static void file_put(const char *name, const void *p, size_t n) {
    char path[400];
    snprintf(path, sizeof path, "%s/%s", folder, name);
    int fd = open(path, O_WRONLY | O_CREAT | O_APPEND, 0660);
    if (write(fd, p, n) != (ssize_t)n) perror(path);
    close(fd);
}
static int there(const char *name) {
    char path[400];
    snprintf(path, sizeof path, "%s/%s", dir, name);
    return access(path, F_OK) == 0;
}

/* ── QMDL2 / QMDL frames (HDLC with CRC-16/X.25, 0x7e ends a frame) ───── */

static void qmdl_head(const char *name, int header) {
    char path[400];
    snprintf(path, sizeof path, "%s/%s", folder, name);
    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC, 0660);
    if (fd < 0) return;
    uint8_t h[800] = {0};
    h[0] = (uint8_t)header; h[1] = (uint8_t)(header >> 8);
    h[2] = (uint8_t)(header >> 16); h[3] = (uint8_t)(header >> 24);
    if (header > 0) { if (write(fd, h, (size_t)header) != header) perror(path); }
    close(fd);
}

static int qmdl_encode(uint8_t *out, const uint8_t *p, int n, int bad) {
    uint16_t crc = hdlc_crc(p, n);
    if (bad) crc ^= 1;
    int o = 0;
    for (int i = 0; i < n + 2; i++) {
        uint8_t b = i < n ? p[i] : (uint8_t)(i == n ? crc : crc >> 8);
        if (b == 0x7D || b == 0x7E) { out[o++] = 0x7D; out[o++] = b ^ 0x20; }
        else out[o++] = b;
    }
    out[o++] = 0x7E;
    return o;
}

/* A log packet without the 0x98 SIM header (older single-SIM modems): [10 00][u16 len][u16 len][u16 code][u64 time][payload]. */
static int raw_log_bytes(uint8_t *p, int code, int64_t ms, int value, int n) {
    const uint64_t ts = (uint64_t)((ms - GPS_EPOCH_MS) * 4 / 5) << 16;
    const int length = 12 + n;
    memset(p, 0, 16);
    p[0] = 0x10; p[1] = 0;
    p[2] = p[4] = (uint8_t)length; p[3] = p[5] = (uint8_t)(length >> 8);
    p[6] = (uint8_t)code; p[7] = (uint8_t)(code >> 8);
    memcpy(p + 8, &ts, 8);
    for (int i = 0; i < n; i++) p[16 + i] = (uint8_t)(value + i);
    return 16 + n;
}

static void fresh_run(int joined) {
    follow_close();
    char cmd[900];
    snprintf(cmd, sizeof cmd, "rm -rf '%s/log'; mkdir -p '%s/run'; touch '%s'", dir, folder, flag);
    system(cmd);
    follow_file[0] = follow_before[0] = 0;
    follow_bytes = 0;
    follow_kind = 0;
    follow_logs = 0;
    log_joined = joined;
    log_phase = LOG_READING;
    log_asked = 1;
    follow_since = time(NULL);
    follow_woken = 1;
    made_n = 0;
    n_logs = 0;
    l3_seq = 0;
    log_base = 0;
    log_mono = real_mono() - 30000;
    clock_late = late_least[0] = 0;          /* the modem's clock is the phone's */
    late_least[1] = INT64_MAX;
    late_since = real_mono();
    mask_failed = mask_change = 0;
    mask_name = MASK_OWN;
    mask_since = 0;
    for (int i = 0; i < SIMS; i++) sims[i].window_start = now_ms();
    head();
}
static void turns(int n) { while (n--) { follow_woken = 1; log_turn(); } }

/* What the helper answers, through a file: an answer may be longer than a pipe takes. */
static char reply[2 << 20];
static const char *asked(const char *line) {
    char path[300];
    snprintf(path, sizeof path, "%s/reply", dir);
    int fd = open(path, O_RDWR | O_CREAT | O_TRUNC, 0660);
    log_answer(fd, line);
    lseek(fd, 0, SEEK_SET);
    ssize_t n = read(fd, reply, sizeof reply - 1);
    reply[n > 0 ? n : 0] = 0;
    close(fd);
    return reply;
}

/* A log of the ring with [code], its [value] first; its time, 0 when it is not there whole. */
static int64_t kept(int code, int value, int n) {
    for (uint32_t i = 0; i < l3_seq && i < L3_RING; i++) {
        const struct l3 *e = &l3_ring[i];
        if (e->code != code || e->len != n || e->data[0] != (uint8_t)value) continue;
        int whole = 1;
        for (int b = 0; b < e->kept; b++) whole &= e->data[b] == (uint8_t)(value + b);
        if (whole) return e->wall_ms;
    }
    return 0;
}

static int64_t wall(void) { return clock_of(CLOCK_REALTIME); }
#define NEAR(a, b, by) ((a) - (b) <= (by) && (b) - (a) <= (by))

/* ── The checks ───────────────────────────────────────────────────────── */

static void pieces(void) {
    fresh_run(0);
    const int64_t t = wall() - 3000;
    text_of(20000);
    for (int i = 0; i < 40; i++) {
        text_of(1 + 211 * i);
        log_of(2, 0xB821, t + 50 * i, i, 1 + 37 * i);
    }
    /* One sent in three parts, with another channel's packet between them. */
    static uint8_t p[8000];
    int n = log_bytes(p, 1, 0xB80A, t + 2000, 7, 5000);
    packet_of(3, 0, 3, p, 2000);
    text_of(700);
    packet_of(3, 0, 4, p + 2000, 2000);
    packet_of(3, 0, 5, p + 4000, n - 4000);
    text_of(300);
    frames(0, made_n);
    size_t at = 0;
    for (size_t step = 1; at < file_n; step = step * 7 % 9973 + 1) {
        size_t k = step < file_n - at ? step : file_n - at;
        file_put("run/a.qdss", file + at, k);
        at += k;
        turns(1);
    }
    int whole = 0, timed = 0;
    for (int i = 0; i < 40; i++) {
        const int64_t w = kept(0xB821, i, 1 + 37 * i);
        whole += w != 0;
        timed += NEAR(w, t + 50 * i, 3);
    }
    CHECK("logs cut anywhere by the writes and the frames are read whole", whole == 40 && n_logs == 41);
    CHECK("... each at the time it was made", timed == 40);
    CHECK("a log sent in parts is joined", NEAR(kept(0xB80A, 7, 5000), t + 2000, 3));
}

/* Two seconds of signalling in one piece of the file, more than the DIAG helper's own ring holds. */
static void burst(void) {
    fresh_run(0);
    const int64_t t = wall() - 3000;
    text_of(20000);
    for (int i = 0; i < 700; i++) {
        /* An event of the app's among those of the raw stream's list, one in a hundred. */
        const uint16_t id = i % 100 ? 1951 : 1611;
        const uint8_t event[] = { 0x60, 14, 0, (uint8_t)id, (uint8_t)(id >> 8 | 0x60), 1, 2, 3, 4, 5, 6, 7, 8, 3, 9, 9, 9 };
        log_of(2, 0xB821, t + 2 * i, i, 1 + i);
        packet_of(4, 0, 1, event, sizeof event);
    }
    text_of(100);
    frames(0, made_n);
    file_put("run/a.qdss", file, file_n);
    turns(1);
    int told = 0;
    for (uint32_t since = 0; since < l3_seq; since += L3_REPLY) {
        char line[60];
        snprintf(line, sizeof line, "{\"cmd\":\"l3\",\"since\":%u}", since);
        for (const char *at = asked(line); (at = strstr(at, "\"n\":")); at++) told++;
    }
    CHECK("a burst of signalling is told whole", n_logs == 700 && told == (int)l3_seq);
    CHECK("... with the events the app reads, not the raw stream's", n_events == 700 && l3_seq == 707);
}

static void losses(void) {
    fresh_run(0);
    const int64_t t = wall() - 3000;
    text_of(20000);
    log_of(1, 0xB821, t, 1, 100);
    text_of(9000);
    const size_t gap = made_n;
    log_of(1, 0xB821, t + 100, 2, 100);
    text_of(30000);
    log_of(1, 0xB821, t + 200, 3, 100);
    text_of(20000);
    log_of(1, 0xB821, t + 300, 4, 100);
    text_of(100);
    frames(0, gap / 14 * 14);
    frames(gap / 14 * 14 + 14 * 3, made_n);   /* three frames are missing: the units no longer begin where they did */
    file_put("run/a.qdss", file, file_n);
    turns(2);
    CHECK("after lost frames the units are found again", kept(0xB821, 1, 100) && kept(0xB821, 4, 100));
}

static void clocks(void) {
    fresh_run(0);
    text_of(20000);
    log_of(1, 0xB821, GPS_EPOCH_MS + 5000, 1, 100);
    log_of(1, 0xB821, GPS_EPOCH_MS + 5400, 2, 100);
    text_of(100);
    const size_t cut = made_n / 14 * 14;     /* whole frames: the next piece goes on with the stream */
    frames(0, cut);
    file_put("run/a.qdss", file, file_n);
    turns(2);
    CHECK("a modem clock that is not set is put on the phone's", NEAR(kept(0xB821, 1, 100), wall(), 1000) && NEAR(kept(0xB821, 2, 100), wall(), 1000));
    const int64_t before = now_ms();
    usleep(20000);
    clock_on();
    CHECK("the clock stands while logs may still come", now_ms() == before);
    log_mono -= 10000;
    clock_on();
    CHECK("... and runs on behind the phone's without them", NEAR(now_ms(), real_mono() - LAG_MS, 20));
    /* A piece that comes 6 s late, after the clock has run on. */
    const int64_t t = wall() - 6000;
    file_n = 0;
    log_base = clock_late = late_least[0] = 0;
    log_of(1, 0xB821, t, 3, 100);
    text_of(400);
    frames(cut, made_n);
    file_put("run/a.qdss", file, file_n);
    turns(2);
    CHECK("a log that comes late keeps its own time", NEAR(kept(0xB821, 3, 100), t, 3));
    log_mono -= 20000;
    clock_on();
    CHECK("... and the clock then waits as long", NEAR(now_ms(), real_mono() - 6200, 1700) && now_ms() < real_mono() - LAG_MS - 1000);
}

/* A piece of the file with a log [age] ms old, and one [young] ms old, by a clock [late] ms behind the phone's. The time of the first
 * as it was kept, less its own. */
static int64_t clock_piece(int64_t late, int64_t age, int64_t young) {
    static int value;
    static size_t done;
    if (!follow_bytes) done = 0;
    value = value % 200 + 1;
    const int64_t t = wall();
    log_of(1, 0xB821, t - late - age, value, 100);
    log_of(1, 0xB821, t - late - young, value, 60);
    text_of(100);
    const size_t cut = made_n / 14 * 14;
    if (done) file_n = 0;
    frames(done, cut);
    done = cut;
    file_put("run/a.qdss", file, file_n);
    turns(2);
    const int64_t at = kept(0xB821, value, 100);
    return at ? at - (t - age) : INT64_MIN;
}

static void clock_differences(void) {
    fresh_run(0);
    text_of(20000);
    late_least[0] = INT64_MAX;
    CHECK("until a piece has been read the modem's time stands", NEAR(clock_piece(880, 700, 15), -880, 5));
    CHECK("... then it is put on the phone's by the youngest log", NEAR(clock_piece(880, 900, 300), 15, 5) && NEAR(clock_late, 895, 5));
    CHECK("... and stays there while logs come late", NEAR(clock_piece(880, 2500, 1200), 15, 5));
    CHECK("a clock set forward is followed from the next piece", clock_piece(300, 700, 10) != INT64_MIN && NEAR(clock_piece(300, 700, 10), 10, 5));
    late_since -= CLOCK_SPELL_MS;
    clock_piece(900, 700, 10);
    late_since -= CLOCK_SPELL_MS;
    clock_piece(900, 700, 10);
    CHECK("... one set back when the spells with the old one are over", NEAR(clock_piece(900, 700, 10), 10, 5));
    late_since -= 2 * CLOCK_SPELL_MS;
    clock_piece(0, 5000, 4000);
    clock_piece(0, 5000, 4000);
    CHECK("logs that all come late are late, not the clock", clock_late == CLOCK_COARSE_MS);
    late_since -= 2 * CLOCK_SPELL_MS;
    clock_piece(-400, 700, 10);
    CHECK("a clock ahead of the phone's is put back", NEAR(clock_piece(-400, 700, 10), 10, 5) && NEAR(clock_late, -390, 5));
}

static void answers(void) {
    fresh_run(0);
    CHECK("no figures before the first log", strstr(asked("{\"cmd\":\"stats\",\"sim\":1}"), "\"logs\":0,\"log\":\"reading\""));
    text_of(20000);
    log_of(2, 0xB821, wall() - 1500, 1, 100);
    text_of(100);
    frames(0, made_n);
    file_put("run/a.qdss", file, file_n);
    turns(2);
    const char *first = asked("{\"cmd\":\"stats\",\"sim\":2,\"wait\":0}");
    CHECK("the figures come with the logger's state", strstr(first, "\"carriers\":[") && strstr(first, "\"log\":\"reading\"") && strstr(first, "\"own\":true") && first[strlen(first) - 2] == '}');
    int64_t began = real_mono();
    CHECK("nothing new: the same, at once", strstr(asked("{\"cmd\":\"stats\",\"sim\":2,\"wait\":0}"), "\"same\":true") && real_mono() - began < 100);
    began = real_mono();
    asked("{\"cmd\":\"stats\",\"sim\":2,\"wait\":300}");
    CHECK("... or after the wait", strstr(reply, "\"same\":true") && real_mono() - began >= 290 && real_mono() - began < 600);
    CHECK("the signalling is the DIAG helper's", strstr(asked("{\"cmd\":\"l3\",\"since\":0}"), "\"code\":47137"));
    CHECK("a command to the modem is refused", strstr(asked("{\"cmd\":\"efs_ls\",\"path\":\"/\"}"), "not without root"));
    CHECK("the version names the readers' too", strstr(asked("{\"cmd\":\"version\"}"), LOG_VERSION "/" HELPER_VERSION));
}

static void qmdl_stream(void) {
    fresh_run(0);
    const int64_t t = wall() - 3000;
    qmdl_head("run/a.qmdl2", 800);
    static uint8_t p[66000], enc[140000];
    int n = log_bytes(p, 2, 0xB821, t, 0x7D, 100);
    int elen = qmdl_encode(enc, p, n, 0);
    size_t at = 0;
    while (at < (size_t)elen) {
        size_t k = at == 0 ? 17 : at + 211 < (size_t)elen ? 211 : (size_t)elen - at;
        file_put("run/a.qmdl2", enc + at, k);
        at += k;
        turns(1);
    }
    CHECK("a qmdl2 log cut through frames and escapes is read whole",
          kept(0xB821, 0x7D, 100) && NEAR(kept(0xB821, 0x7D, 100), t, 3));

    n = raw_log_bytes(p, 0xB821, t + 100, 0x11, 90);
    elen = qmdl_encode(enc, p, n, 0);
    file_put("run/a.qmdl2", enc, (size_t)elen);
    turns(1);
    CHECK("a single-SIM log without the 0x98 header is SIM 1's", kept(0xB821, 0x11, 90));

    n = log_bytes(p, 1, 0xB821, t + 200, 0x99, 100);
    elen = qmdl_encode(enc, p, n, 1);
    file_put("run/a.qmdl2", enc, (size_t)elen);
    turns(1);
    CHECK("a frame with a bad CRC is left out", !kept(0xB821, 0x99, 100));

    fresh_run(0);
    qmdl_head("run/only.qmdl", 0);
    n = log_bytes(p, 1, 0xB821, t, 0x55, 120);
    elen = qmdl_encode(enc, p, n, 0);
    file_put("run/only.qmdl", enc, (size_t)elen);
    turns(2);
    CHECK("a plain .qmdl (no head) is read too", kept(0xB821, 0x55, 120));

    fresh_run(0);
    qmdl_head("run/a.qmdl2", 800);
    n = log_bytes(p, 1, 0xB821, t + 300, 0x66, 100);
    elen = qmdl_encode(enc, p, n, 0);
    file_put("run/a.qmdl2", enc, (size_t)elen);
    turns(2);
    mask_failed = 0;
    mask_name = MASK_OWN;
    mask_change = 0;
    mask_since = real_mono() - MASK_WAIT_MS - 1;
    mask_turn();
    CHECK("logs in a qmdl2 stream show the mask works", mask_since == 0 && mask_failed == 0);
}

static void chooses(void) {
    fresh_run(0);
    const int64_t t = wall() - 3000;
    static uint8_t p[66000], enc[140000];
    qmdl_head("run/a.qmdl2", 800);
    int n = log_bytes(p, 1, 0xB821, t, 0x31, 100);
    int elen = qmdl_encode(enc, p, n, 0);
    file_put("run/a.qmdl2", enc, (size_t)elen);
    turns(2);
    CHECK("without qdss the qmdl2 stream is read", kept(0xB821, 0x31, 100));

    fresh_run(0);
    qmdl_head("run/a.qmdl2", 800);
    file_put("run/a.qmdl2", enc, (size_t)elen);
    made_n = 0;
    text_of(20000);
    log_of(1, 0xB80A, t + 500, 0x42, 80);
    head();
    frames(0, made_n);
    file_put("run/b.qdss", file, file_n);
    turns(2);
    CHECK("qdss is preferred when both appear together",
          kept(0xB80A, 0x42, 80) && !kept(0xB821, 0x31, 100));

    fresh_run(0);
    qmdl_head("run/a.qmdl2", 800);
    file_put("run/a.qmdl2", enc, (size_t)elen);
    turns(1);
    made_n = 0;
    text_of(20000);
    log_of(1, 0xB80A, t + 500, 0x42, 80);
    head();
    frames(0, made_n);
    file_put("run/b.qdss", file, file_n);
    turns(2);
    CHECK("a qdss appearing after a qmdl2 takes over", kept(0xB80A, 0x42, 80));
}

static void legacy(void) {
    fresh_run(0);
    am_writes("");
    legacy_logger = 1;
    mask_name = MASK_PHONE;
    legacy_all = 0;
    mask_failed = 0;
    mask_change = 0;
    CHECK("legacy logger: the default mask is written", mask_write(MASK_PHONE, 0));
    mask_since = real_mono() - MASK_WAIT_MS - 1;
    follow_kind = CAP_QMDL2;
    follow_logs = 1;
    mask_turn();
    CHECK("legacy logger: logs show the mask works without stopping", mask_since == 0 && !said("LOG_STOP"));
    stream_level = 2;
    mask_turn();
    CHECK("legacy logger: level 2 stops for a rewritten mask", mask_change == 1 && said("LOG_STOP") == 1);
    turns(1);
    mask_turn();
    turns(1);
    CHECK("legacy logger: started again with the default profile", log_phase == LOG_READING && said("LOG_START") == 1);
    stream_level = 0;
    legacy_logger = 0;
    legacy_all = 0;
}

/* The frames of a mask file, told apart and checked. */
static int mask_frames(const char *name, int *logs, int *b8d8, int *b8c0, int *texts, int *trace, int *spoilt) {
    char path[300];
    snprintf(path, sizeof path, "%s/Diag_%s.cfg", folder, name);
    static uint8_t raw[1 << 16], f[1 << 14];
    int fd = open(path, O_RDONLY), n = (int)read(fd, raw, sizeof raw), k = 0, count = 0;
    close(fd);
    *logs = *b8d8 = *b8c0 = *texts = *trace = *spoilt = 0;
    for (int i = 0; i < n; i++) {
        if (raw[i] == 0x7D) { f[k++] = raw[++i] ^ 0x20; continue; }
        if (raw[i] != 0x7E) { f[k++] = raw[i]; continue; }
        *spoilt += k < 3 || hdlc_crc(f, k - 2) != le16(f + k - 2);
        if (f[0] == 0x73 && f[4] == 3) {
            const int items = (int)le32(f + 12);
            for (int b = 0; b < items; b++) *logs += f[16 + b / 8] >> b % 8 & 1;
            if (f[8] == 0xB) { *b8d8 = f[16 + 0x8D8 / 8] >> 0x8D8 % 8 & 1; *b8c0 = items > 0x8C0 && f[16 + 0x8C0 / 8] >> 0x8C0 % 8 & 1; }
        }
        *texts += f[0] == 0x7D && f[1] == 4;
        *trace += f[0] == 0x4B && f[1] == 0x44 && k - 2 == 160 && f[16] == 35;
        count++;
        k = 0;
    }
    return count;
}

static void masks(void) {
    fresh_run(0);
    int logs, b8d8, b8c0, texts, trace, spoilt;
    CHECK("the masks are written", mask_write(MASK_OWN, 0) && mask_write(MASK_ALL, 1));
    int n = mask_frames(MASK_OWN, &logs, &b8d8, &b8c0, &texts, &trace, &spoilt);
    CHECK("the app's: its logs, no text traces, the trace on", n > 8 && !spoilt && logs >= NCODES && logs < 1000 && b8d8 && !b8c0 && !texts && trace == 1);
    n = mask_frames(MASK_ALL, &logs, &b8d8, &b8c0, &texts, &trace, &spoilt);
    CHECK("everything's: every radio log", n > 8 && !spoilt && logs >= 6 * 4096 && b8d8 && b8c0 && !texts && trace == 1);
}

/* The logger: START makes the flag and a run with [trace] in it, STOP and SAVE take the flag away. */
static void am_writes(const char *trace) {
    FILE *f = fopen(am, "w");
    fprintf(f, "#!/bin/sh\necho \"$@\" >> '%s'\ncase \"$*\" in\n*LOG_START*) mkdir -p '%s/run2' '%s/log/ap_silentlog/run2'; echo x > '%s/log/ap_silentlog/run2/main.log'; %s touch '%s';;\n"
               "*LOG_STOP*|*SAVE_SILENT*) rm -f '%s';;\nesac\n", logged, folder, dir, dir, trace, flag, flag);
    fclose(f);
    chmod(am, 0755);
    unlink(logged);
}
static int said(const char *what) {
    static char all[1 << 16];
    int fd = open(logged, O_RDONLY), n = fd < 0 ? 0 : (int)read(fd, all, sizeof all - 1), count = 0;
    all[n < 0 ? 0 : n] = 0;
    if (fd >= 0) close(fd);
    for (const char *at = all; (at = strstr(at, what)); at++) count++;
    return count;
}

static void starts(void) {
    fresh_run(0);
    unlink(flag);
    am_writes("");
    log_phase = LOG_OFF;
    log_start();
    turns(1);
    CHECK("the logger is started with the app's mask", log_phase == LOG_READING && said("--es profile efira") == 1);
    CHECK("... and its app is left to run", !said("kill") && !said("stopservice"));
    phone_log_clear();
    CHECK("the phone's own log is taken away", !there("log/ap_silentlog/run2/main.log") && there("log/ap_silentlog/run2"));
    mask_turn();
    mask_since = real_mono() - MASK_WAIT_MS - 1;
    network = "Unknown,IWLAN";
    mask_turn();
    CHECK("nothing traced without a network: no sign of anything", !mask_failed && !said("LOG_STOP"));
    network = "NR,Unknown";
    mask_since = real_mono() - MASK_WAIT_MS - 1;
    mask_turn();
    CHECK("nothing traced: Samsung's own mask", mask_failed == 1 && said("LOG_STOP") == 1);
    turns(1);
    mask_turn();
    turns(1);
    CHECK("... the logger started over with it", log_phase == LOG_READING && said("--es profile default") == 1 && strstr(asked("{\"cmd\":\"stats\",\"sim\":1}"), "\"own\":false"));
    mask_turn();
    mask_since = real_mono() - MASK_WAIT_MS - 1;
    mask_turn();
    turns(1);
    mask_turn();
    CHECK("nothing with that either: said, and left alone", log_phase == LOG_FAILED && strstr(asked("{\"cmd\":\"stats\",\"sim\":1}"), "\"log\":\"failed\",\"why\":\"the logger writes no trace"));
    usleep((FOLLOW_AGAIN_MS + 100) * 1000);
    turns(2);
    CHECK("... for good", said("LOG_START") == 2);
    asked("{\"cmd\":\"log_start\"}");
    CHECK("... until asked", said("LOG_START") == 3);
}

static void raw_level(void) {
    fresh_run(0);
    am_writes("");
    follow_bytes = 1 << 20;
    asked("{\"cmd\":\"diag\",\"since\":0,\"all\":true}");
    mask_turn();
    CHECK("everything asked for: the logger stopped", said("LOG_STOP") == 1 && !strcmp(mask_name, MASK_ALL));
    turns(1);
    mask_turn();
    turns(1);
    mask_turn();
    CHECK("... and started with every log", log_phase == LOG_READING && said("--es profile efira_all") == 1 && said("LOG_START") == 1);
    asked("{\"cmd\":\"diag\",\"on\":false}");
}

static void left_behind(void) {
    fresh_run(0);
    am_writes("");
    system("rm -rf " LOGGER_PROC "; mkdir -p " LOGGER_PROC "/1 " LOGGER_PROC "/77; printf init > " LOGGER_PROC "/1/cmdline; printf 'diag_mdlog_system -f' > " LOGGER_PROC "/77/cmdline");
    CHECK("a recorder at work: someone else's recording", logger_records() && !said("SAVE"));
    system("rm -rf " LOGGER_PROC "/77");
    CHECK("the property without a recorder is cleared", !logger_records() && said("SAVE_SILENT_LOG") == 1 && access(flag, F_OK));
    system("rm -rf " LOGGER_PROC "/1; mkdir -p " LOGGER_PROC "/5");
    char cmd[300];
    snprintf(cmd, sizeof cmd, "touch '%s'", flag);
    system(cmd);
    CHECK("... not where the processes cannot be seen", logger_records() && said("SAVE_SILENT_LOG") == 1);
    system("rm -rf " LOGGER_PROC);
}

static void joined(void) {
    fresh_run(1);
    am_writes("");
    text_of(20000);
    log_of(1, 0xB821, wall() - 20000, 1, 100);
    while (made_n < (FOLLOW_JOIN_TAIL * 9 / 4) / 16 * 14) text_of(50000);
    log_of(1, 0xB821, wall() - 1000, 2, 100);
    text_of(500);
    frames(0, made_n);
    file_put("run/a.qdss", file, file_n);
    turns(3);
    CHECK("a recording joined is read from near its end", !kept(0xB821, 1, 100) && kept(0xB821, 2, 100));
    stream_level = 2;
    mask_turn();
    stream_level = 0;
    phone_log_clear();
    CHECK("... and left as it is", !said("am") && !said("LOG_ST") && there("log/cp/run/a.qdss"));
}

/* The helper as the app runs it: it goes, and nothing is left. */
static void goes(void) {
    follow_close();
    char cmd[900];
    snprintf(cmd, sizeof cmd, "rm -rf '%s/log'; rm -f '%s'", dir, flag);
    system(cmd);
    am_writes("");
    int to[2], from[2];
    pipe(to);
    pipe(from);
    pid_t pid = fork();
    if (pid == 0) {
        dup2(to[0], 0);
        dup2(from[1], 1);
        close(to[1]);
        close(from[0]);
        log_phase = LOG_OFF;
        _exit(log_main());
    }
    close(to[0]);
    close(from[1]);
    static const char ask[] = "{\"cmd\":\"stats\",\"sim\":1}\n";
    write(to[1], ask, sizeof ask - 1);
    char got[4096];
    ssize_t n = read(from[0], got, sizeof got - 1);
    got[n > 0 ? n : 0] = 0;
    CHECK("the helper answers", strstr(got, "\"ok\":true") && there("log/cp/Diag_efira.cfg") && there("log/cp/silentlog_size"));
    close(to[1]);
    int status = 0;
    waitpid(pid, &status, 0);
    for (int i = 0; i < 60 && there("log"); i++) usleep(100 * 1000);
    CHECK("it goes with the app: the logger stopped, its files and the masks removed", WIFEXITED(status) && !WEXITSTATUS(status) && access(flag, F_OK) && !there("log"));
}

int main(int argc, char **argv) {
    setvbuf(stdout, NULL, _IONBF, 0);
    snprintf(dir, sizeof dir, "%s/qlogd_test_%d", argc > 1 ? argv[1] : "/tmp", (int)getpid());
    snprintf(folder, sizeof folder, "%s/log/cp", dir);
    snprintf(am, sizeof am, "%s/am", dir);
    snprintf(flag, sizeof flag, "%s/on", dir);
    snprintf(logged, sizeof logged, "%s/said", dir);
    mkdir(dir, 0770);
    snprintf(follow_root, sizeof follow_root, "%s/log", dir);
    follow_dir = folder;
    follow_buf = malloc(FOLLOW_BUF);
    md_only = 1;
    lib_route = "none";
    modem_up.on = 1;
    log_wall = clock_of(CLOCK_REALTIME) - real_mono();
    pieces();
    burst();
    losses();
    clocks();
    clock_differences();
    answers();
    qmdl_stream();
    chooses();
    legacy();
    masks();
    starts();
    raw_level();
    left_behind();
    joined();
    goes();
    char cmd[300];
    snprintf(cmd, sizeof cmd, "rm -rf '%s'", dir);
    system(cmd);
    printf(failed ? "FAILED\n" : "all ok\n");
    return failed;
}
