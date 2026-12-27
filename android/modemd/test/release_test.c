/*
 * release_test.c: how long NR carriers and NR neighbours are held after the modem stops measuring them
 * (nr_released(), nr_leg_silent(), nr_beams_hold() in diag_stats.h). Without this, an SM8850 (X85, SA n1 + n28) would keep the n28
 * SCell 4.7–6 s after each RRC Release, and NR cells measured from LTE 5 s after each burst. B825 3.0 and B97F 3.0
 * are built here from their layouts. Runs on the computer (in android/modemd):
 *   cc -w -I test/host -o /tmp/release_test test/release_test.c -lm && /tmp/release_test
 */
#include <sys/socket.h>
/* Bionic-only names; <android/dlext.h> and <sys/prctl.h> come from test/host. */
#ifndef SOCK_CLOEXEC
#define SOCK_CLOEXEC 0
#endif
#ifndef SO_PEERCRED
#define SO_PEERCRED 0
struct ucred { int pid, uid, gid; };
#define accept4(a, b, c, d) accept(a, b, c)
#endif
#include <time.h>
/* The helper runs on the test's clock. */
static long long test_ms = 1000000;
static int test_clock(int id, struct timespec *t) { (void)id; t->tv_sec = test_ms / 1000; t->tv_nsec = test_ms % 1000 * 1000000; return 0; }
#define clock_gettime(id, t) test_clock(id, t)
#define main helper_main
#include "../efira-diagd.c"
#undef main
#undef clock_gettime

static void put_word(uint8_t *p, int at, uint32_t v) { for (int i = 0; i < 4; i++) p[at + i] = (uint8_t)(v >> 8 * i); }
static void put_half(uint8_t *p, int at, unsigned v) { p[at] = (uint8_t)v; p[at + 1] = (uint8_t)(v >> 8); }
static uint32_t level_q7(double db) { return (uint32_t)(int32_t)lround(db * 128); }

struct nr { int cc, pci; uint32_t arfcn; int band; };
static const struct nr N1 = { 0, 517, 431070, 1 }, N28 = { 1, 711, 154570, 28 };

/* Feeds an NR5G RRC Configuration Info 3.0 with the configured serving cells (none when idle). */
static void b825_log(const struct nr *cells, int n) {
    uint8_t p[63 + 4 * 22] = { 0, 0, 3, 0 };
    p[60] = (uint8_t)n;
    for (int k = 0; k < n; k++) {
        uint8_t *c = p + 63 + k * 22;
        c[0] = (uint8_t)cells[k].cc;
        put_half(c, 1, (unsigned)cells[k].pci);
        put_word(c, 3, cells[k].arfcn);
        put_word(c, 11, cells[k].arfcn);
        put_half(c, 15, (unsigned)cells[k].band);
        c[18] = 3;                                            /* 20 MHz */
        c[20] = 4;
    }
    sim_select(0);
    S->last_log = now_ms();
    b825(p, 63 + n * 22);
}

/* Feeds an NR5G ML1 Searcher Measurement Database Update Ext 3.0, one layer and one beam per cell. With [serving]
 * each cell is its carrier's serving cell; otherwise its layer serves nothing (NR cells measured from LTE). */
static void b97f_log(const struct nr *cells, int n, int serving, double rsrp) {
    uint8_t p[20 + 4 * (40 + 16 + 84)] = { 0, 0, 3, 0 };
    p[8] = (uint8_t)n;
    uint8_t *at = p + 20;
    for (int k = 0; k < n; k++, at += 40 + 16 + 84) {
        uint8_t *layer = at, *c = at + 40, *b = c + 16;
        put_word(layer, 0, cells[k].arfcn);
        layer[4] = (uint8_t)cells[k].cc;
        layer[5] = 1;                                         /* cells */
        put_half(layer, 6, serving ? (unsigned)cells[k].pci : 0xFFFF);
        layer[8] = serving ? 0 : 255;                         /* serving cell */
        layer[9] = serving ? 2 : 255;                         /* its SSB */
        put_half(c, 0, (unsigned)cells[k].pci);
        c[4] = 1;                                             /* beams */
        put_word(c, 8, level_q7(rsrp - k));
        put_word(c, 12, level_q7(-11));
        put_half(b, 0, 2);                                    /* SSB 2 */
        put_word(b, 20, level_q7(rsrp - k));
        put_word(b, 24, level_q7(rsrp - k));
        put_word(b, 68, level_q7(rsrp - k));
        put_word(b, 72, level_q7(-11));
    }
    sim_select(0);
    S->last_log = now_ms();
    b97f(p, (int)(at - p));
}

static char out[65536];
static int failed;

/* PCIs of the answer's "nr" carriers or "nr_nb" beams, space-separated ("517 711"). */
static void pcis(const char *key, char *said, size_t cap) {
    char find[16];
    snprintf(find, sizeof find, "\"%s\":[", key);
    said[0] = 0;
    const char *at = strstr(out, find);
    if (!at) { snprintf(said, cap, "none"); return; }
    at += strlen(find);
    for (int depth = 1; *at && depth > 0; at++) {
        if (*at == '[' || *at == '{') depth++;
        if (*at == ']' || *at == '}') depth--;
        int pci;
        if (!strncmp(at, "\"pci\":", 6) && sscanf(at + 6, "%d", &pci) == 1) snprintf(said + strlen(said), cap - strlen(said), "%s%d", *said ? " " : "", pci);
        /* a beam: [channel,PCI,…] */
        if (!strcmp(key, "nr_nb") && *at == '[' && sscanf(at, "[%*u,%d", &pci) == 1) snprintf(said + strlen(said), cap - strlen(said), "%s%d", *said ? " " : "", pci);
    }
}

static void check(const char *what, const char *key, const char *wanted) {
    char said[256];
    pcis(key, said, sizeof said);
    int ok = !strcmp(said, wanted);
    printf("%s %s: %s [%s]%s%s%s\n", ok ? "ok  " : "FAIL", what, key, said, ok ? "" : ", wanted [", ok ? "" : wanted, ok ? "" : "]");
    failed |= !ok;
}

static void stats(void) { write_stats(out, sizeof out, 1); }

/* An SA connection with an SCell: both measured every 100 ms for a second. */
static void connected(void) {
    const struct nr both[2] = { N1, N28 };
    b825_log(both, 2);
    for (int k = 0; k < 10; k++) { b97f_log(both, 2, 1, -90); test_ms += 100; }
}

static void anchor_measured(void) {
    S->lte[0].seen = (struct seen){ { 1300, 453 }, now_ms() };
    S->last_log = now_ms();
}

/* A log of the leg's too short to read: only that it came counts. */
static void leg_log(uint16_t code) {
    const uint8_t log[LOG_HEADER + 1] = { 0 };
    S->last_log = now_ms();
    read_log(code, 1, log, log + LOG_HEADER, 1);
}

int main(void) {
    const struct nr idle[1] = { N1 }, measured[2] = { { 0, 598, 372750, 3 }, { 1, 625, 628800, 78 } };

    /* SA: the release drops the SCell at once; the PCell, where the phone camps, is held until measured again a
     * paging cycle later. */
    connected();
    stats();
    check("SA connected", "nr", "517 711");
    test_ms += 300;
    b825_log(NULL, 0);
    test_ms += 700;
    stats();
    check("SA a second after the release", "nr", "517");
    test_ms += 1280;
    b97f_log(idle, 1, 1, -92);
    test_ms += 720;
    stats();
    check("SA idle", "nr", "517");
    test_ms += HOLD_MS + 1000;
    stats();
    check("SA idle, not measured for long", "nr", "");

    /* SCell released in a connection: the new configuration has only the PCell. */
    connected();
    b825_log(idle, 1);
    test_ms += 50;
    stats();
    check("SCell released", "nr", "517");

    /* NSA (LTE measured too): releasing the NR leg leaves no NR carrier. */
    connected();
    S->lte[0].seen = (struct seen){ { 1300, 453 }, now_ms() };
    b825_log(NULL, 0);
    test_ms += 500;
    S->lte[0].seen.at = now_ms();
    stats();
    check("NSA leg released", "nr", "");
    memset(&S->lte[0].seen, 0, sizeof S->lte[0].seen);

    /* NSA leg released by an LTE handover without a new B825: gone once LTE is measured HOLD_MS after the leg's last log,
     * and still gone when LTE pauses; back with its next measurement. */
    const struct nr leg[1] = { N1 };
    b825_log(leg, 1);
    S->nr_mode = 1;
    for (int k = 0; k < 10; k++) { b97f_log(leg, 1, 1, -90); anchor_measured(); test_ms += 100; }
    stats();
    check("NSA leg", "nr", "517");
    for (int k = 0; k < 40; k++) { anchor_measured(); test_ms += 100; }
    stats();
    check("NSA leg silent for 4 s", "nr", "517");
    for (int k = 0; k < 20; k++) { anchor_measured(); test_ms += 100; }
    stats();
    check("NSA leg silent for 6 s", "nr", "");
    test_ms += LIVE_MS + 1000;
    S->last_log = now_ms();
    stats();
    check("NSA leg silent, LTE pausing", "nr", "");
    b97f_log(leg, 1, 1, -90);
    anchor_measured();
    stats();
    check("NSA leg measured again", "nr", "517");

    /* Data on the leg is a sign of it without measurements; NR neighbours measured from LTE are not. */
    for (int k = 0; k < 70; k++) { if (k < 40) leg_log(0xB887); anchor_measured(); b97f_log(measured, 2, 0, -108); test_ms += 100; }
    stats();
    check("NSA leg 3 s after its data", "nr", "517");
    for (int k = 0; k < 30; k++) { anchor_measured(); b97f_log(measured, 2, 0, -108); test_ms += 100; }
    stats();
    check("NSA leg silent, neighbours measured", "nr", "");

    /* Both silent (nothing logged): no sign of a release. */
    b825_log(leg, 1);
    b97f_log(leg, 1, 1, -90);
    anchor_measured();
    test_ms += HOLD_MS + 2000;
    S->last_log = now_ms();
    stats();
    check("NSA, both paused", "nr", "517");

    /* A mask without the leg's logs: the configuration alone stands. */
    memset(S->nr, 0, sizeof S->nr);
    S->nr_heard_at = 0;
    b825_log(leg, 1);
    for (int k = 0; k < 100; k++) { anchor_measured(); test_ms += 100; }
    stats();
    check("NSA leg never logged", "nr", "517");
    S->nr_mode = 0;
    b825_log(NULL, 0);
    memset(&S->lte[0].seen, 0, sizeof S->lte[0].seen);

    /* Without a B825, a carrier is held HOLD_MS after its last measurement. */
    test_ms += HOLD_MS + 1000;
    sims[0].nr_cfg_at = 0;
    const struct nr one[1] = { N28 };
    b97f_log(one, 1, 1, -95);
    test_ms += HOLD_MS - 1000;
    stats();
    check("no configuration seen", "nr", "711");
    test_ms += 2000;
    stats();
    check("no configuration seen, too old", "nr", "");

    /* NR cells measured from LTE in bursts: gone one window after the burst, not 5 s later. */
    for (int k = 0; k < 12; k++) { b97f_log(measured, 2, 0, -108); test_ms += 120; }
    stats();
    check("measuring", "nr_nb", "598 625");
    test_ms += 1000;
    stats();
    check("a second after the burst", "nr_nb", "none");

    /* Idle measures once per paging cycle (1.28 s): the list is held in between and dropped after two missed. */
    for (int k = 0; k < 4; k++) {
        b97f_log(measured, 2, 0, -108);
        test_ms += 640;
        stats();
        check("idle, half a cycle on", "nr_nb", "598 625");
        test_ms += 640;
        stats();
        check("idle, a cycle on", "nr_nb", "598 625");
    }
    test_ms += 1280 + 100;
    stats();
    check("idle, two cycles missed", "nr_nb", "none");

    /* Lists a few ms apart are one measurement and do not shorten the hold. */
    b97f_log(measured, 2, 0, -108);
    test_ms += 5;
    b97f_log(measured, 2, 0, -108);
    test_ms += 1000;
    stats();
    check("one measuring in two logs", "nr_nb", "598 625");
    return failed;
}
