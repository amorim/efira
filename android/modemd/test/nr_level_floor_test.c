/*
 * nr_level_floor_test.c: a 5G carrier just added has no level until the modem has one (diag_nr.h: nr_cell_level, nr_climbing). B97F
 * 2.10 (X70: receivers 0 and 1 in the beam, 2 and 3 in the layer) and 3.3 (X105: in the layer's block), with levels as those
 * modems log them. Runs on the computer:
 *   cc -w -I android/modemd/test/host -o /tmp/nr_level_floor_test android/modemd/test/nr_level_floor_test.c -lm && /tmp/nr_level_floor_test
 */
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
static long long test_ms = 1000000;
static int test_clock(int id, struct timespec *t) { (void)id; t->tv_sec = test_ms / 1000; t->tv_nsec = test_ms % 1000 * 1000000; return 0; }
#define clock_gettime(id, t) test_clock(id, t)
#define main helper_main
#include "../efira-diagd.c"
#undef main
#undef clock_gettime

static void word(uint8_t *p, int at, uint32_t v) { for (int i = 0; i < 4; i++) p[at + i] = (uint8_t)(v >> 8 * i); }
static uint32_t q(double db) { return (uint32_t)(int32_t)lround(db * 128); }

/* One carrier with its serving cell on SSB 2: the cell's level, and its receivers' (0: not measured). */
static void log_of(uint32_t version, double rsrp, double rsrq, const double rx[4]) {
    static uint8_t p[400];
    const int block = version == 0x00030003, layer = block ? 24 + 4 * 12 : 32, cell = block ? 20 : 16;
    memset(p, 0, sizeof p);
    word(p, 0, version);
    p[8] = 1;
    uint8_t *h = p + 20, *c = h + layer, *b = c + cell;
    word(h, 0, 628800);
    h[4] = 0; h[5] = 1; h[6] = 665 & 255; h[7] = 665 >> 8; h[9] = 2;
    if (block) {
        h[10] = 4;
        for (int i = 0; i < 4; i++) { word(h, 12 + 12 * i, q(rx[i])); word(h, 16 + 12 * i, rx[i] ? q(9) : 0xFFFF8000u); }
    } else {
        word(h, 12, q(rx[2]));
        word(h, 16, q(rx[3]));
        word(b, 20, q(rx[0]));
        word(b, 24, q(rx[1]));
    }
    c[0] = 665 & 255; c[1] = 665 >> 8; c[4] = 1;
    word(c, 8, q(rsrp));
    word(c, 12, q(rsrq));
    b[0] = 2;
    word(b, 68, q(rsrp));
    word(b, 72, q(rsrq));
    S->last_log = now_ms();
    b97f(p, 20 + layer + cell + 84);
}

static char out[65536], said[32];
/* The carrier's [key] in the stats, "none" without one; "no carrier" when it is not listed. */
static const char *value(const char *key) {
    char find[32];
    const char *at = strstr(out, "\"nr\":[{"), *end = at ? strchr(at, '}') : NULL;
    if (!at) return "no carrier";
    snprintf(find, sizeof find, "\"%s\":", key);
    at = strstr(at, find);
    if (!at || at > end) return "none";
    sscanf(at + strlen(find), "%31[^,}]", said);
    return said;
}
static void stats(void) { test_ms += 500; write_stats(out, sizeof out, 1); }
static int is(const char *key, const char *what) { return !strcmp(value(key), what); }

static int failed;
static void check(const char *what, int ok) {
    printf("%s %s\n", ok ? "ok  " : "FAIL", what);
    failed |= !ok;
}

static void carrier(const char *name, uint32_t version) {
    static const double NONE[4] = { -156, -156, 0, 0 }, FAR[4] = { -99.25, -100.5, -103, 0 }, UNEVEN[4] = { -105.5, -88.5, -106.5, -102.25 },
                        EDGE[4] = { -127, -129.5, 0, 0 };
    printf("%s\n", name);
    test_ms += 3 * HOLD_MS;
    stats();
    log_of(version, -156, -43, NONE);
    stats();
    check("not measured yet: listed, with no level", is("pci", "665") && is("rsrp", "none") && is("rsrp_last", "none") && is("rsrq", "none"));
    static const double CLIMB[4][2] = { { -151.9, -41 }, { -145.4, -37.2 }, { -134.6, -32.7 }, { -124.1, -28.3 } };
    int none = 1, receivers = 1;
    for (int i = 0; i < 4; i++) {
        log_of(version, CLIMB[i][0], CLIMB[i][1], FAR);
        stats();
        none &= is("rsrp", "none") && is("rsrq", "none");
        receivers &= !strncmp(value("rsrp_rx"), "[-99.25", 7);
    }
    check("climbing from the bottom of the scale: no level either", none);
    check("... its receivers' stand", receivers);
    log_of(version, -155.98, -42.98, NONE);
    stats();
    none = is("rsrp", "none");
    log_of(version, -138.93, -32.53, NONE);
    stats();
    check("... nor with no receiver to tell by", none && is("rsrp", "none") && is("rsrq", "none"));
    log_of(version, -99.5, -12.5, FAR);
    stats();
    check("there: the level", is("rsrp", "-99.50") && is("rsrq", "-12.50"));
    log_of(version, -156, -43, NONE);
    stats();
    check("lost for a moment: the last one is held", is("rsrp", "-99.50"));
    log_of(version, -104.5, -11.5, UNEVEN);
    stats();
    check("far below one receiver, with a real RSRQ: a level", is("rsrp", "-104.50"));
    log_of(version, -128, -22.5, EDGE);
    stats();
    check("a weak cell its receivers hear as weak: a level", is("rsrp", "-128.00") && is("rsrq", "-22.50"));
    log_of(version, -118.5, -19.5, NONE);
    stats();
    check("a level without a receiver's, its RSRQ a real one", is("rsrp", "-118.50"));
}

int main(void) {
    sim_select(0);
    carrier("2.10", 0x0002000A);
    carrier("3.3", 0x00030003);
    puts(failed ? "FAILED" : "all passed");
    return failed;
}
