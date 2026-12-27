/*
 * lte_grants_test.c: LTE's uplink in a raw log with a part of B139 and without B16D: the blocks by B16E, the grants by B16C,
 * the PUCCH power by B16F (b16e(), b16c(), b16f(), lte_up_settle() in diag_lte.h, put_lte_up() in diag_stats.h). The
 * records are made up in the layouts of an X70 (B16C 49, B16E 48, B16F 49). Runs on the computer, in android/modemd:
 *   cc -w -fsanitize=address,undefined -I test/host -o /tmp/lte_grants_test test/lte_grants_test.c -lm && /tmp/lte_grants_test
 */
#include <sys/socket.h>
#include <time.h>
#ifndef SOCK_CLOEXEC
#define SOCK_CLOEXEC 0
#endif
#ifndef SO_PEERCRED
#define SO_PEERCRED 0
struct ucred { int pid, uid, gid; };
#define accept4(a, b, c, d) accept(a, b, c)
#endif
/* The helper's clock is the test's. */
static long at_ms = 1000000;
static int test_clock(struct timespec *t) {
    t->tv_sec = at_ms / 1000;
    t->tv_nsec = at_ms % 1000 * 1000000;
    return 0;
}
#define clock_gettime(id, t) test_clock(t)
#define main helper_main
#include "../efira-diagd.c"
#undef main
#undef clock_gettime

static void feed(uint16_t code, int sim_number, const uint8_t *payload, int n) {
    uint8_t f[2048] = { 0 };
    f[0] = (uint8_t)(n + 12);
    f[1] = (uint8_t)((n + 12) >> 8);
    f[2] = (uint8_t)code;
    f[3] = (uint8_t)(code >> 8);
    memcpy(f + 12, payload, (size_t)n);
    pthread_mutex_lock(&lock);
    decode_locked(sim_number, 1, f, n + 12);
    pthread_mutex_unlock(&lock);
}

static void set(uint8_t *p, int at, int width, unsigned v) {
    for (int b = 0; b < width; b++) {
        p[(at + b) >> 3] &= (uint8_t)~(1 << ((at + b) & 7));
        p[(at + b) >> 3] |= (uint8_t)((v >> b & 1) << ((at + b) & 7));
    }
}

/* B16E with blocks as they are sent: the record's other bits hold what would be told if a place were wrong. */
struct sent { int carrier, subframe, rbs, bytes, tpc; };
static void sends(const struct sent *s, int count) {
    uint8_t p[4 + 12 * 50];
    memset(p, 0x5A, sizeof p);
    p[0] = 48; p[3] = (uint8_t)count;
    for (int i = 0; i < count; i++) {
        uint8_t *rec = p + 4 + 12 * i;
        set(rec, 0, 3, (unsigned)s[i].carrier);
        set(rec, 3, 10, (unsigned)s[i].subframe / 10);
        set(rec, 13, 4, (unsigned)s[i].subframe % 10);
        set(rec, 23, 7, (unsigned)s[i].rbs);
        set(rec, 32, 14, (unsigned)s[i].bytes);
        set(rec, 66, 4, (unsigned)s[i].tpc);
        set(rec, 79, 8, 10);
    }
    feed(0xB16E, 1, p, 4 + 12 * count);
}

/* One subframe's B16C: [ups] uplink grants and [downs] downlink ones; [cut]: bytes missing at the end. */
struct grant { int index, mcs, tbs, mod; };
static void grants(const struct grant *g, int ups, int downs, int cut) {
    uint8_t p[256];
    memset(p, 0x5A, sizeof p);
    int n = 8 + 16 * ups + 8 * downs;
    p[0] = 49; p[1] = 0x3C; p[2] = 0; p[3] = 0;
    set(p, 14, 10, 1);
    set(p, 32 + 14, 3, (unsigned)ups);
    set(p, 32 + 17, 3, (unsigned)downs);
    for (int i = 0; i < ups; i++) {
        uint8_t *up = p + 8 + 16 * i;
        set(up, 0, 3, (unsigned)g[i].index);
        set(up, 21, 5, (unsigned)g[i].mcs);
        set(up, 26, 6, (unsigned)g[i].tbs);
        set(up, 32, 3, (unsigned)g[i].mod);
    }
    feed(0xB16C, 1, p, n - cut);
}
static void grant(int index, int mcs, int tbs, int mod) { grants(&(struct grant){ index, mcs, tbs, mod }, 1, 1, 0); }

/* B16F with one record: the power asked for, and the one sent. */
static void pucch(int asked, int sent) {
    uint8_t p[16];
    memset(p, 0x5A, sizeof p);
    p[0] = 49; p[3] = 1;
    p[14] = (uint8_t)asked; p[15] = (uint8_t)sent;
    feed(0xB16F, 1, p, sizeof p);
}

/* B067 version 4: 100 ms with these bytes granted, a quarter of them used. */
static void granted(uint32_t bytes) {
    uint8_t p[88] = { 1, 1, 0, 0, 0x0B, 4, 84, 0, 1, 100 };
    for (int b = 0; b < 4; b++) p[18 + b] = (uint8_t)(bytes >> 8 * b), p[22 + b] = (uint8_t)(bytes / 4 >> 8 * b);
    feed(0xB067, 1, p, sizeof p);
}

/* B139 version 161 with one block of 10 RBs, 64QAM, on the PCell. */
static void block(int bytes) {
    uint8_t p[108] = { 161, 0, 2 };
    set(p + 8, 47, 7, 10);
    set(p + 8, 64, 16, (unsigned)bytes);
    p[8 + 36] = 3 << 2;
    feed(0xB139, 1, p, sizeof p);
}

/* B16D version 51 with one new PUSCH block of MCS 2. */
static void report(void) {
    static const char *HEX = "333c020151b74900c103010000004000120040102d81000000c0b045a0fa0c0e181818004a0900003f00000055150000";
    uint8_t p[64];
    int n = (int)strlen(HEX) / 2;
    for (int i = 0; i < n; i++) sscanf(HEX + 2 * i, "%2hhx", &p[i]);
    feed(0xB16D, 1, p, n);
}

/* The carrier as measured, on a channel. */
static void on_channel(int carrier, uint32_t channel) {
    pthread_mutex_lock(&lock);
    sim_select(0);
    S->lte[carrier].seen = (struct seen){ { channel, 100 + carrier }, now_ms() };
    pthread_mutex_unlock(&lock);
}

static int failed;
static char told[65536];

/* The end of a second: SIM 1's answer. */
static void second(void) {
    pthread_mutex_lock(&lock);
    lte_up_settle();
    pthread_mutex_unlock(&lock);
    write_stats(told, sizeof told, 1);
}

static void word(char *into, const char *from, const char *end, const char *key) {
    const char *at = from ? strstr(from, key) : NULL;
    strcpy(into, "-");
    if (at && at < end) sscanf(at + strlen(key), "%15[^,}]", into);
}

/* A carrier's uplink as told: "Mbit/s RBs MCS modulation BLER PUCCH", then "part" where the blocks are not known. */
static void check(const char *what, int carrier, const char *wanted) {
    static const char *KEYS[] = { "\"ul_mbps\":", "\"ul_rbs\":", "\"ul_mcs\":", "\"ul_mod\":", "\"ul_bler\":", "\"ul_pucch\":" };
    char slot[24], said[160] = "", one[24];
    snprintf(slot, sizeof slot, "{\"slot\":%d,", carrier);
    const char *from = strstr(told, slot), *end = from ? strstr(from + 1, "{\"slot\":") : NULL;
    if (!end) end = strstr(told, "],\"nr\":");
    for (size_t k = 0; k < sizeof KEYS / sizeof KEYS[0]; k++) {
        word(one, from, end, KEYS[k]);
        snprintf(said + strlen(said), sizeof said - strlen(said), "%s%s", k ? " " : "", one);
    }
    if (strstr(told, "\"lte_ul_part\":true")) strcat(said, " part");
    int ok = !strcmp(said, wanted);
    printf("%s %s: %s%s%s\n", ok ? "ok  " : "FAIL", what, said, ok ? "" : ", wanted ", ok ? "" : wanted);
    failed |= !ok;
}

/* A second: ten times 100 ms, each with its grants for 10 000 bytes, B139 keeping one block of the ten. */
static int frame = 100;
static void busy_second(int blocks_logged) {
    for (int i = 0; i < 10; i++) {
        if (i == 5) block(500);
        if (blocks_logged) {
            grant(0, 24, 32, 4);
            sends((struct sent[]){ { 0, frame, 84, 5000, 0 }, { 0, frame + 1, 82, 5000, 0 } }, 2);
            grant(0, 20, 28, 3);
        }
        frame += 100;
        at_ms += 100;
        granted(10000);
    }
}

int main(void) {
    /* The phone's live reading does not count these logs. */
    on_channel(0, 1300);
    second();
    at_ms += 100;
    block(125);
    grant(0, 24, 32, 4);
    sends(&(struct sent){ 0, 50, 84, 5000, 0 }, 1);
    pucch(5, 5);
    at_ms += 900;
    second();
    check("live reading", 0, "0.001 10.00 - \"64QAM\" - -");

    modem_up.on = 1;
    at_ms += 5000;
    on_channel(0, 1300);
    second();

    /* The grants and blocks of the second; the rate stays B067's. */
    pucch(27, 23);
    pucch(3, 3);
    busy_second(1);
    second();
    check("blocks and grants", 0, "0.800 83.00 22.00 \"64QAM\" 0.00 13.00");
    /* B139 alone, few of them: the rate and nothing of the blocks. */
    at_ms += 20000;
    on_channel(0, 1300);
    modem_up.asked = modem_up.logged = 0;
    second();
    busy_second(0);
    second();
    check("no blocks", 0, "0.800 - - - - - part");
    modem_up.asked = modem_up.logged = 0;

    /* Repeats: a block again 8 subframes later without a grant, one again 16 later, and one by a grant of MCS 30. Not
     * repeats: another size, a semi-persistent block of one size every 20, a granted one of the size before. */
    at_ms += 1000;
    on_channel(0, 1300);
    second();
    sends((struct sent[]){
        { 0, 10235, 10, 1000, 0 }, { 0, 3, 10, 1000, 7 },                                   /* over the frame numbers' end */
        { 0, 40, 10, 700, 0 }, { 0, 48, 10, 0, 0 }, { 0, 56, 10, 700, 7 },
        { 0, 100, 10, 300, 0 }, { 0, 108, 10, 310, 7 },
        { 0, 200, 10, 90, 7 }, { 0, 220, 10, 90, 7 }, { 0, 240, 10, 90, 7 },
        { 0, 300, 10, 800, 0 }, { 0, 308, 10, 800, 15 }, { 0, 400, 10, 1000, 0 } }, 13);
    grant(0, 30, 20, 3);
    grant(0, 29, 0, 1);                                                                    /* a channel report alone */
    grant(0, 10, 10, 1);
    at_ms += 100;
    granted(7000);
    at_ms += 900;
    second();
    check("repeats", 0, "0.056 10.00 10.00 \"QPSK\" 25.00 -");

    /* TDD: retransmissions do not come every 8 subframes. */
    on_channel(0, 38000);
    sends((struct sent[]){ { 0, 1000, 10, 1000, 0 }, { 0, 1008, 10, 1000, 7 } }, 2);
    grant(0, 10, 10, 1);
    at_ms += 100;
    granted(1000);
    at_ms += 900;
    second();
    check("TDD", 0, "0.008 10.00 10.00 \"QPSK\" - -");

    /* Two carriers in one subframe: the rate shared out by their blocks. The grant names the SCell by RRC's index, 4;
     * its blocks come under carrier 1. */
    on_channel(0, 1300);
    on_channel(1, 3000);
    pthread_mutex_lock(&lock);
    sim_select(0);
    scell_pair(4, 1, S->lte[1].seen.cell);
    pthread_mutex_unlock(&lock);
    grants((struct grant[]){ { 0, 5, 5, 1 }, { 4, 25, 33, 4 } }, 2, 3, 0);
    sends((struct sent[]){ { 0, 2000, 20, 1000, 0 }, { 1, 2000, 60, 3000, 0 } }, 2);
    at_ms += 100;
    granted(4000);
    at_ms += 900;
    second();
    check("two carriers, the PCell", 0, "0.008 20.00 5.00 \"QPSK\" 0.00 -");
    check("two carriers, the SCell", 1, "0.024 60.00 25.00 \"256QAM\" 0.00 -");

    /* A log cut short is not read at all. */
    on_channel(0, 1300);
    grants((struct grant[]){ { 0, 5, 5, 1 } }, 1, 2, 1);
    grant(0, 12, 12, 2);
    sends(&(struct sent){ 0, 3000, 20, 1000, 0 }, 1);
    at_ms += 100;
    granted(1000);
    at_ms += 900;
    second();
    check("a log cut short", 0, "0.008 20.00 12.00 \"16QAM\" 0.00 -");

    /* A whole B139 keeps its own blocks; the MCS and the rest come from the grants while no B16D was read. */
    on_channel(0, 1300);
    block(1000);
    grant(0, 12, 12, 2);
    sends(&(struct sent){ 0, 4000, 20, 1000, 0 }, 1);
    pucch(1, 1);
    at_ms += 100;
    granted(1000);
    at_ms += 900;
    second();
    check("whole B139", 0, "0.008 10.00 12.00 \"64QAM\" 0.00 1.00");
    on_channel(0, 1300);
    block(1000);
    report();
    grant(0, 12, 12, 2);
    sends(&(struct sent){ 0, 5000, 20, 1000, 0 }, 1);
    pucch(1, 1);
    at_ms += 100;
    granted(1000);
    at_ms += 900;
    second();
    check("whole B139 with B16D", 0, "0.008 10.00 2.00 \"64QAM\" 0.00 -");
    puts(failed ? "FAILED" : "lte_grants_test: ok");
    return failed;
}
