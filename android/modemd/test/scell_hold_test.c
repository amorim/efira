/*
 * scell_hold_test.c: how long an SCell stays without a measurement (lte_row_of() in diag_stats.h). A phone at rest may bring its logs
 * in groups: seen on an X85, two rounds a second apart, then three seconds of nothing, while RRC kept the SCell. Packets from an
 * SM8250 (X55): PCell B3 1700/113, SCell B8 3676/309. Runs on the computer:
 *   cc -w -I android/modemd/test/host -o /tmp/scell_hold_test android/modemd/test/scell_hold_test.c -lm && /tmp/scell_hold_test
 * Each case runs in its own child process, so the helper's state starts empty.
 */
#include <sys/socket.h>
#include <sys/wait.h>
#ifndef SOCK_CLOEXEC
#define SOCK_CLOEXEC 0
#endif
#ifndef SO_PEERCRED
#define SO_PEERCRED 0
struct ucred { int pid, uid, gid; };
#define accept4(a, b, c, d) accept(a, b, c)
#endif
#include <time.h>
/* The helper's clock, moved by hand. */
static long long test_ms = 1000000;
static int test_clock(int id, struct timespec *t) { (void)id; t->tv_sec = test_ms / 1000; t->tv_nsec = (test_ms % 1000) * 1000000; return 0; }
#define clock_gettime(id, t) test_clock(id, t)
#define main helper_main
#include "../efira-diagd.c"
#undef main
#undef clock_gettime

static const char *B179_B8 = "04000000020000005c0e00003501790fb105b1056601660100000000";
static const char *B179_B3 = "0400000000000000a40600007100a10f660566057901790100000000";
static const char *B14D_B8 = "a2a758080d0e0100040000008b09000000000000";
static const char *B14D_B3 = "a2d71800091af020040000008e09030000000000";

static void feed(uint16_t code, const char *hex) {
    uint8_t f[256];
    int n = (int)strlen(hex) / 2;
    for (int i = 0; i < n; i++) sscanf(hex + 2 * i, "%2hhx", &f[12 + i]);
    f[0] = (uint8_t)(n + 12); f[1] = 0;
    f[2] = (uint8_t)code; f[3] = (uint8_t)(code >> 8);
    memset(f + 4, 0, 8);
    pthread_mutex_lock(&lock);
    decode_locked(1, 1, f, n + 12);
    pthread_mutex_unlock(&lock);
}
static void pcell(void) { feed(0xB179, B179_B3); }
static void scell(void) { feed(0xB179, B179_B8); }
/* The SCell's RRC index named as the modem's carrier 1. */
static void paired(void) { scell(); pcell(); feed(0xB14D, B14D_B8); feed(0xB14D, B14D_B3); scell(); }

static char out[65536];
static int listed(const char *cell) { write_stats(out, sizeof out, 1); return strstr(out, cell) != NULL; }
static int with_scell(void) { return listed("\"earfcn\":3676,\"pci\":309"); }
static int with_pcell(void) { return listed("\"earfcn\":1700,\"pci\":113"); }

static int failed;
static void check(const char *what, int ok) {
    printf("%s %s\n", ok ? "ok  " : "FAIL", what);
    failed |= !ok;
}

/* Two rounds of both cells a second apart, three seconds of silence, over and over: read every half a second. */
static void logs_in_groups(void) {
    int missing = 0, reads = 0;
    paired();
    for (int group = 0; group < 6; group++) {
        for (int half = 0; half < 8; half++, test_ms += 500) {
            if (half == 0 || half == 2) { pcell(); scell(); }
            missing += !with_scell();
            reads++;
        }
    }
    check("an SCell stays through the silence between two groups of logs", reads == 48 && !missing);
}

/* The PCell measured on, the SCell no longer: released. */
static void released(void) {
    paired();
    int stood = 1;
    for (int i = 0; i < 6; i++) { test_ms += 200; pcell(); stood &= with_scell(); }
    check("an SCell not measured for a second stands", stood);
    for (int i = 0; i < 2; i++) { test_ms += 200; pcell(); }
    check("... gone after a second and a half of the PCell alone", !with_scell() && with_pcell());
}

/* Released in the silence: the next measurement of the PCell alone says so. */
static void released_unseen(void) {
    paired();
    test_ms += 3000;
    check("nothing said yet", with_scell());
    pcell();
    check("the PCell comes alone: the SCell is gone at once", !with_scell() && with_pcell());
}

static void silent(void) {
    paired();
    test_ms += HOLD_MS - 100;
    check("a silent modem's SCell stays as long as its PCell", with_scell() && with_pcell());
    test_ms += 200;
    check("... and goes with it", !with_scell());
}

/* No PCell measured: only the clock tells the SCell's age. */
static void without_a_pcell(void) {
    scell();
    test_ms += SCELL_GONE_MS - 100;
    check("an SCell alone stands for its time", with_scell());
    test_ms += 200;
    check("... and no longer", !with_scell());
}

int main(void) {
    static void (*const CASES[])(void) = { logs_in_groups, released, released_unseen, silent, without_a_pcell };
    int bad = 0;
    for (unsigned i = 0; i < sizeof CASES / sizeof *CASES; i++) {
        fflush(stdout);
        pid_t child = fork();
        if (!child) { CASES[i](); fflush(stdout); _exit(failed); }
        int status = 1;
        waitpid(child, &status, 0);
        bad |= status != 0;
    }
    puts(bad ? "FAILED" : "all passed");
    return bad;
}
