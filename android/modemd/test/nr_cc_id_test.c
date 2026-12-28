/*
 * nr_cc_id_test.c: uplink CA on n257 in NSA: B825 0.10 lists the PSCell and seven SCells with the "CC Id"
 * 1 to 7 and 0, while the MAC logs number the carriers by place in that list. The PSCell's grants (number 0) and those
 * of the last SCell (number 7) must land on the two cells the list gives an uplink, and on no other (b825() in
 * diag_nr.h). Runs on the computer (in android/modemd):
 *   cc -w -I test/host -o /tmp/nr_cc_id_test test/nr_cc_id_test.c -lm && /tmp/nr_cc_id_test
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

/* B825 0.10: eight cells on n257, uplink channels on 2069363 (first, CC Id 1) and 2067697 (last, CC Id 0). */
static const char *B825 =
    "0a00000007010100010000000000000000000000000000000000000000010000000203001400680300000000000000000000000000000000"
    "000001080101010d0701760073931f0073931f0073931f000101020c0c0200027800e5651f0000000000ffffffff0101020c0f0200037a00"
    "676c1f0000000000ffffffff0101020c0f0200047900e9721f0000000000ffffffff0101020c0f02000578006b791f0000000000ffffffff"
    "0101020c0f0200067600ed7f1f0000000000ed7f1f000101020c0f02000776006f861f00000000006f861f000101020c0f0200007600f18c"
    "1f00f18c1f00f18c1f000101020c0c0202010202030000000203000000000000000000";

/* B883 2.11: one PUSCH block of carrier 0. The carrier's number is the low three bits of byte 24. */
static const char *B883 =
    "0b0002000000000000000000000000012c033a09010040008040e38f4021231a0406100002c4662005040000181060010101801008000000"
    "0160e38f3100000000000000";

/* B887 2.5: one block down of carrier 0, which it also names: 2069363. */
static const char *B887 =
    "050002000000000000000000000000010803280101000000012821a276cc4d7e800a80190478802103004100";

static char out[65536];

/* The NR carrier on this channel in the last "stats": its [key], or "none". */
static void check(const char *what, int channel, const char *key, const char *wanted) {
    char find[32], said[32] = "none";
    snprintf(find, sizeof find, "\"arfcn\":%d,", channel);
    const char *at = strstr(out, "\"nr\":[");
    at = at ? strstr(at, find) : NULL;
    const char *end = at ? strchr(at, '}') : NULL;
    snprintf(find, sizeof find, "\"%s\":", key);
    const char *value = at ? strstr(at, find) : NULL;
    if (value && value < end) sscanf(value + strlen(find), "%31[-0-9.]", said);
    int ok = !strcmp(said, wanted);
    printf("%s %s: %s %s%s%s\n", ok ? "ok  " : "FAIL", what, key, said, ok ? "" : ", wanted ", ok ? "" : wanted);
    failed |= !ok;
}

int main(void) {
    char last[512];
    strcpy(last, B883);
    last[49] = '7';                   /* the same block, of carrier 7 */
    feed(0xB825, 1, B825);
    feed(0xB887, 1, B887);
    feed(0xB883, 1, B883);
    feed(0xB883, 1, B883);
    feed(0xB883, 1, last);
    write_stats(out, sizeof out, 1);
    check("PSCell", 2069363, "tb", "1");
    check("PSCell", 2069363, "ul_tb", "2");
    check("the SCell with an uplink", 2067697, "ul_tb", "1");
    check("an SCell without one", 2066031, "ul_tb", "none");
    check("an SCell without one", 2064365, "ul_tb", "none");
    puts(failed ? "FAILED" : "nr_cc_id_test: ok");
    return failed;
}
