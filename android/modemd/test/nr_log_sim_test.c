/*
 * nr_log_sim_test.c: an X60 with NR on SIM 2 (NSA on n257) gives the firmware's serving SNR (B8DD) and transmit power
 * (B8D2) as SIM 1's logs. They must land on SIM 2's carrier: B8DD by the cell it names, B8D2 by the SIM whose NR MAC is
 * heard (nr_log_sim() in diag_nr.h); and stay SIM 1's where NR is its own, or where the modem names SIMs in them. Runs
 * on the computer (in android/modemd):
 *   cc -w -I test/host -o /tmp/nr_log_sim_test test/nr_log_sim_test.c -lm && /tmp/nr_log_sim_test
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
#define main helper_main
#include "../efira-diagd.c"
#undef main

static int failed;

/* Feeds one log as libdiag hands it over: [u16 length][u16 code][u64 time], then [hex] as the payload. */
static void feed(unsigned code, int sim, const char *hex) {
    int n = (int)strlen(hex) / 2;
    uint8_t *p = malloc((size_t)n + LOG_HEADER);
    for (int i = 0; i < n; i++) { unsigned v = 0; sscanf(hex + 2 * i, "%2x", &v); p[LOG_HEADER + i] = (uint8_t)v; }
    p[0] = (uint8_t)(n + LOG_HEADER); p[1] = (uint8_t)((n + LOG_HEADER) >> 8);
    p[2] = (uint8_t)code; p[3] = (uint8_t)(code >> 8);
    memset(p + 4, 0, 8);
    pthread_mutex_lock(&lock);
    decode_locked(sim, 1, p, n + LOG_HEADER);
    pthread_mutex_unlock(&lock);
    free(p);
}

/* B825 0.10: the leg's cells, the PSCell 2069363 / 118 first. */
static const char *B825 =
    "0a00000007010100010000000000000000000000000000000000000000010000000203001400680300000000000000000000000000000000"
    "000001080101010d0701760073931f0073931f0073931f000101020c0c0200027800e5651f0000000000ffffffff0101020c0f0200037a00"
    "676c1f0000000000ffffffff0101020c0f0200047900e9721f0000000000ffffffff0101020c0f02000578006b791f0000000000ffffffff"
    "0101020c0f0200067600ed7f1f0000000000ed7f1f000101020c0f02000776006f861f00000000006f861f000101020c0f0200007600f18c"
    "1f00f18c1f00f18c1f000101020c0c0202010202030000000203000000000000000000";

/* B883 2.11: a PUSCH block of carrier 0. */
static const char *B883 =
    "0b0002000000000000000000000000012c033a09010040008040e38f4021231a0406100002c4662005040000181060010101801008000000"
    "0160e38f3100000000000000";

/* B8DD 0.7: SNR of 2069363 / 118. */
static const char *B8DD =
    "070000003a811d020000000000000000fe0000000000000000000100926c46004f0c0000e1555900be160000000000000000000000000000"
    "0000000085be470057535a000000000000000000d87a020045ca0300000000000000000073931f008045a201dcee9c01e09007091d114e0c"
    "ad00000031f4b1f40000000046e61fe9000000000c0eb30b0000000000000000000000000203020300000000230300000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000"
    "00000000000000000000000000000000000000000000000000000000000000000000000000000000";

/* B8D2 1.0: PUSCH, PUCCH and SRS power of carrier 0. */
static const char *B8D2 =
    "00000100a934cd4c00000000fc1800005a101000049513101002e0031ccc1064fe044000fc1800005a1010000496131118090004054c40c8"
    "fe044000fc1800005a10100004a75303100be0031c0a5064fe044000fc1800005a10100004a8d3051002e0031ccc1064fe044000fc180000"
    "5a10100004a99309100cf0031c0a50e4fe044000fc2800005a10100004aa130b08fe0f040505806c5a10400004ab130c18090004054c40c8"
    "fe044000fc1800005a10100004cc5303100cf0031c0a5064fe044000fc1800005a10100004cd9309100cf0031c0a5064fe044000fc180000"
    "5a10100004ee5303100cf0031c0a5064fe044000";

/* Whether SIM [number]'s next "stats" has [key] on some NR carrier. */
static void check(const char *what, int number, const char *key, int wanted) {
    static char out[65536];
    char find[32];
    write_stats(out, sizeof out, number);
    snprintf(find, sizeof find, "\"%s\":", key);
    const char *nr = strstr(out, "\"nr\":[{");
    int has = nr && strstr(nr, find) != NULL;
    printf("%s %s: SIM %d %s \"%s\"\n", has == wanted ? "ok  " : "FAIL", what, number, has ? "has" : "has no", key);
    failed |= has != wanted;
}

static void forget(void) { memset(sims, 0, sizeof sims); }

int main(void) {
    feed(0xB825, 2, B825);
    feed(0xB883, 2, B883);
    feed(0xB8DD, 1, B8DD);
    check("NR on SIM 2", 2, "sinr", 1);
    feed(0xB8D2, 1, B8D2);
    check("NR on SIM 2", 2, "ul_pwr", 1);
    check("NR on SIM 2", 2, "ul_pucch", 1);    /* these two are held after their window */
    check("NR on SIM 2", 2, "ul_srs", 1);
    check("NR on SIM 2", 1, "ul_pwr", 0);

    forget();
    feed(0xB825, 1, B825);
    feed(0xB883, 1, B883);
    feed(0xB8DD, 1, B8DD);
    check("NR on SIM 1", 1, "sinr", 1);
    feed(0xB8D2, 1, B8D2);
    check("NR on SIM 1", 1, "ul_pwr", 1);
    check("NR on SIM 1", 2, "ul_pwr", 0);

    /* Both on one cell: the SIM whose MAC is heard. */
    forget();
    feed(0xB825, 1, B825);
    feed(0xB825, 2, B825);
    feed(0xB883, 2, B883);
    feed(0xB8DD, 1, B8DD);
    check("one cell, SIM 2 sends", 2, "sinr", 1);

    /* A modem that names SIM 2 in such a log means SIM 1 where it says so. */
    forget();
    feed(0xB825, 1, B825);
    feed(0xB825, 2, B825);
    feed(0xB883, 2, B883);
    feed(0xB8D2, 2, B8D2);
    feed(0xB8DD, 1, B8DD);
    check("the modem names SIMs", 1, "sinr", 1);
    check("the modem names SIMs", 2, "sinr", 0);
    puts(failed ? "FAILED" : "nr_log_sim_test: ok");
    return failed;
}
