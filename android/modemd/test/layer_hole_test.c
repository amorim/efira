/*
 * layer_hole_test.c: rates by layer after a hole in the logs. Runs on the computer (in android/modemd):
 *   cc -w -I test/host -o /tmp/layer_hole_test test/layer_hole_test.c -lm && /tmp/layer_hole_test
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

static int failed;
static long long modem_ms = 5000000;    /* the modem's clock, its own */
static uint32_t sent;                   /* the bearer's counter: 100 bytes a ms, 0.8 Mbit/s */

static void put_word(uint8_t *p, int at, uint32_t v) { for (int i = 0; i < 4; i++) p[at + i] = (uint8_t)(v >> 8 * i); }

static void pass(int ms) { test_ms += ms; modem_ms += ms; sent += 100 * ms; }

/* 0xB84D 0.4 of [n] readings of bearer 4, [step] bytes apart, the last one [last]; written [late] ms before it arrives. */
static int code = 0xB84D;
static void rlc(int n, uint32_t last, uint32_t step, int late) {
    static uint8_t log[LOG_HEADER + 84 + 100 * 18];
    memset(log, 0, sizeof log);
    const int size = LOG_HEADER + 84 + 100 * n;
    log[0] = (uint8_t)size; log[1] = (uint8_t)(size >> 8);
    log[2] = (uint8_t)code; log[3] = (uint8_t)(code >> 8);
    const uint64_t stamp = (uint64_t)((modem_ms - late) * 4 / 5) << 16;
    for (int i = 0; i < 8; i++) log[4 + i] = (uint8_t)(stamp >> 8 * i);
    uint8_t *p = log + LOG_HEADER;
    p[0] = code == 0xB84D ? 4 : 49; p[4] = (uint8_t)n;
    for (int i = 0; i < n; i++) { p[84 + 100 * i] = 4; put_word(p, 84 + 100 * i + 94, last - (uint32_t)(n - 1 - i) * step); }
    decode_locked(1, 1, log, size);
}

/* Closes the window: the kilobytes counted in it. */
static double window(void) {
    const double bytes = layer_bytes_s[0][code == 0xB84D ? LAYER_NR_RLC_DL : LAYER_LTE_RLC_DL];
    sim_select(0);
    window_restart(now_ms());
    return bytes / 1000;
}

static void check(const char *what, double got, double want, double off) {
    if (fabs(got - want) <= off) return;
    failed = 1;
    printf("FAILED %s: %.1f, wanted %.1f\n", what, got, want);
}

/* A second of logs every [step] ms. */
static double second(int step) {
    for (int ms = 0; ms < 1000; ms += step) { pass(step); rlc(1, sent, 0, 0); }
    return window();
}

int main(void) {
    rlc(1, sent, 0, 0);
    window();
    check("a steady second", second(100), 100, 0.1);

    /* 3.45 s without a log; the window it ends in opened 0.85 s before. */
    pass(2600); window();
    pass(850); rlc(1, sent, 0, 0);
    pass(100); rlc(1, sent, 0, 0);
    check("a hole of 3.45 s", window(), 95, 0.2);
    check("the second after it", second(100), 100, 0.1);

    /* The same, its end a full backlog: the first 18 readings after the break, old by now. */
    const uint32_t before = sent;
    pass(2600); window();
    pass(850); rlc(18, before + 18 * 10000, 10000, 0);
    pass(100); rlc(1, sent, 0, 0);
    check("a hole with a backlog", window(), 95, 0.2);
    check("the second after the backlog", second(100), 100, 0.1);

    pass(500); window();
    pass(900); rlc(1, sent, 0, 0);
    check("a hole of 1.4 s", window(), 90, 0.2);

    /* Logs that arrive in batches, by their own times a step apart. */
    pass(1500);
    for (int k = 14; k >= 0; k--) rlc(1, sent - (uint32_t)k * 10000, 0, k * 100);
    check("a batch of 1.5 s", window(), 150, 0.2);

    /* A window as long as the hole has all of it. */
    pass(4000); rlc(1, sent, 0, 0);
    check("a window of 4 s", window(), 400, 0.2);

    /* LTE's logs may be 1.44 s apart, unevenly: no holes. */
    code = 0xB087;
    rlc(1, sent, 0, 0); window();
    double sum = 0;
    for (int i = 0; i < 25; i++) {
        pass(200); rlc(1, sent, 0, 0);
        pass(500); sum += window();
        pass(940); rlc(1, sent, 0, 0);
    }
    check("LTE at 0.2 and 1.44 s", sum + window(), 25 * 164, 0.1);
    pass(3000); window();
    pass(500); rlc(1, sent, 0, 0);
    check("a hole in LTE", window(), 50, 0.2);

    printf(failed ? "FAILED\n" : "all passed\n");
    return failed;
}
