/*
 * csi_resource_test.c: the Shannon helper's CSI-RS SINR by resource (v65, item 16 under 0x83; csi_occasion_*() and
 * frame_clock_record() in efira-sdmd.c), on records laid out as interfaces 9.00, 7.00 and 7.03 send them. Runs on the computer:
 *   cc -w -I android/modemd/test/host -o /tmp/csi_resource_test android/modemd/test/csi_resource_test.c && /tmp/csi_resource_test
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
#define main helper_main
#include "../efira-sdmd.c"
#undef main

static int failures = 0;
#define CHECK(cond, ...) do { if (!(cond)) { failures++; printf("FAIL %s:%d: ", __FILE__, __LINE__); printf(__VA_ARGS__); printf("\n"); } } while (0)

/* A common 0xF1 packet as the modem sends it, at [tick]. */
static void metric(uint32_t tick, const uint8_t *body, int n) {
    uint8_t p[128] = {0x7f};
    p[8] = 0xa1;
    p[9] = 0x01;
    p[10] = 0xf1;
    wr32(p + 11, tick);
    memcpy(p + 15, body, (size_t)n);
    p[15 + n] = 0x7e;
    packet(p, 16 + n);
}

/* 10: one resource's SINR, at its place in the set; [size] 44 (9.00), 40 (7.00) or 28 (7.03, packed). */
static void sinr(uint32_t tick, int size, int index, int a, int b, int c, int d) {
    uint8_t body[44] = {10};
    int at = size == 40 ? 8 : 12;
    int v[4] = {a, b, c, d};
    if (size == 28) {
        uint32_t w = (uint32_t)index << 28;
        for (int i = 0; i < 4; i++) w |= ((uint32_t)v[i] & 0x7f) << (7 * i);
        wr32(body + at, w);
        for (int k = 1; k < 4; k++) wr32(body + at + 4 * k, (uint32_t)k << 28);
    } else {
        for (int i = 0; i < 4; i++) body[at + i] = (uint8_t)v[i];
        body[at + 4] = (uint8_t)index;
    }
    metric(tick, body, size);
}

/* 30: a resource's RSRP. */
static void level(uint32_t tick, int resource) {
    uint8_t body[22] = {30};
    wr16(body + 4, (uint32_t)resource);
    for (int i = 0; i < 4; i++) wr32(body + 6 + 4 * i, (uint32_t)-11800);
    metric(tick, body, sizeof body);
}

/* 11: a PUSCH, by which the frames are timed. */
static void pusch(uint32_t tick, int sfn, int sub, int slot) {
    uint8_t body[36] = {11};
    wr32(body + 4, (uint32_t)((sfn << 4) | (sub << 14) | (slot << 18)));
    metric(tick, body, sizeof body);
}

static uint32_t ticks(double ms) { return (uint32_t)(ms * 32.768 + 0.5); }

static uint8_t got[2048];
static int turn(void) {
    static int64_t second = 1000;
    second += 1000;
    sched_turn(second);
    memset(got, 0, sizeof got);
    for (int i = 0; i < item_count; i++) if (items[i].key == ((0x83 << 8) | 16)) { memcpy(got, items[i].data, (size_t)items[i].len); return (int)rd32(got + 4); }
    return -1;
}
#define AT(k) (got + 8 + 26 * (k))
#define S16(p) ((int16_t)rd16(p))
static void group(int k, int resource, int index, int timed, double ms, int count, int sum, int line) {
    const uint8_t *g = AT(k);
    double at = rd16(g + 4) / 32.0;
    if ((int)rd16(g) != resource || g[2] != index || g[3] != timed || (timed && (at < ms - 0.1 || at > ms + 0.1)) || (int)rd16(g + 6) != count || S16(g + 8) != sum) {
        failures++;
        printf("FAIL line %d: group %d: %u/%u timed %u at %.2f, %u of sum %d\n", line, k, rd16(g), g[2], g[3], at, rd16(g + 6), S16(g + 8));
    }
}
#define GROUP(...) group(__VA_ARGS__, __LINE__)

int main(void) {
    sched_turn(1000);

    /* 9.00: four beams 5 ms apart, each followed by the first one's again; the first beam is measured every 20 ms here. */
    const uint32_t zero = 5000000;
    pusch(zero, 100, 0, 0);                                   /* frame 100 begins: 0 ms into 40 ms */
    sinr(zero + ticks(1.5), 44, 1, -4, -7, -7, -8);
    sinr(zero + ticks(1.5), 44, 0, 9, 7, 0, 0);
    level(zero + ticks(1.5), 45);
    sinr(zero + ticks(6.5), 44, 0, 10, 8, 7, 5);
    sinr(zero + ticks(6.5), 44, 0, 10, 8, 0, 0);
    level(zero + ticks(6.5) + 1, 44);
    sinr(zero + ticks(26.5), 44, 0, 8, 8, 7, 5);
    sinr(zero + ticks(26.5), 44, 0, 8, 8, 0, 0);
    level(zero + ticks(26.5), 44);
    sinr(zero + ticks(46.5), 44, 0, 9, 8, 7, 5);
    sinr(zero + ticks(46.5), 44, 0, 9, 8, 0, 0);
    level(zero + ticks(46.5), 44);
    sinr(zero + ticks(60), 44, 0, 1, 1, 1, 1);                /* closes the last one; without its RSRP it counts for none */
    CHECK(turn() == 3, "9.00: %d groups", (int)rd32(got + 4));
    GROUP(0, 45, 1, 1, 1.5, 1, -4);
    GROUP(1, 44, 0, 1, 6.5, 2, 19);
    GROUP(2, 44, 0, 1, 26.5, 1, 8);
    CHECK(rd16(AT(1) + 10) == 2 && S16(AT(1) + 18) == 19 && S16(AT(1) + 24) == 10, "per antenna: %u, %d, %d", rd16(AT(1) + 10), S16(AT(1) + 18), S16(AT(1) + 24));
    CHECK(turn() == 0, "an empty second repeats %d groups", (int)rd32(got + 4));

    /* 7.03: a set of four in one occasion (packed), the RSRPs in the same order. */
    uint32_t t = zero + ticks(1000 + 13 + 1.5);               /* frame 200, 13 ms on = 13 ms into 40 ms */
    int best[4] = {-12, -4, 6, 9}, id[4] = {0, 181, 182, 183};
    for (int k = 0; k < 4; k++) sinr(t + (uint32_t)k, 28, k, best[k], best[k] - 2, best[k] - 3, best[k] - 1);
    sinr(t + 4, 28, 0, -12, -14, 0, 0);
    for (int k = 0; k < 4; k++) level(t + 5, id[k]);
    /* Two cells at one time, one after the other. */
    t += ticks(100);
    sinr(t, 28, 0, 7, 3, 0, 0); sinr(t, 28, 0, 7, 3, 0, 0); level(t, 28);
    sinr(t, 28, 0, -2, -3, -3, -4); sinr(t, 28, 0, -2, -3, 0, 0); level(t, 28);
    /* RSRPs of a beam report's set: no SINR with them. */
    t += ticks(100);
    for (int k = 0; k < 4; k++) level(t, 60 + k);
    /* A record lost: the pairs can't be told. */
    t += ticks(100);
    sinr(t, 28, 0, 20, 20, 20, 20); sinr(t, 28, 1, 20, 20, 20, 20); sinr(t, 28, 0, 20, 20, 0, 0); level(t, 70);
    sinr(t + ticks(30), 28, 0, 1, 1, 1, 1);
    CHECK(turn() == 5, "7.03: %d groups", (int)rd32(got + 4));
    for (int k = 0; k < 4; k++) GROUP(k, id[k], k, 1, 14.5, 1, best[k]);
    GROUP(4, 28, 0, 1, 34.5, 2, 5);

    /* 7.00, whose record is a word shorter. Another primary cell, with other frames, puts away what came before it. */
    t = zero + ticks(3000);
    pusch(t, 400, 0, 0);
    sinr(t + ticks(2), 40, 0, 11, 9, 0, 0); sinr(t + ticks(2), 40, 0, 11, 9, 0, 0); level(t + ticks(2), 5);
    sinr(t + ticks(5), 40, 0, 11, 9, 0, 0);
    pusch(t + ticks(20), 740, 5, 0);
    sinr(t + ticks(24), 40, 0, 3, 1, 2, 0); sinr(t + ticks(24), 40, 0, 3, 1, 0, 0); level(t + ticks(24), 5);
    sinr(t + ticks(40), 40, 0, 1, 1, 1, 1);
    CHECK(turn() == 1, "7.00: %d groups", (int)rd32(got + 4));
    GROUP(0, 5, 0, 1, 9.0, 1, 3);

    /* Frames last timed long ago, and a word that names no slot: no time. */
    t += ticks(8000);
    uint8_t odd[36] = {11};
    wr32(odd + 4, 0xffffffff);
    metric(t, odd, sizeof odd);
    sinr(t, 44, 0, 5, 5, 5, 5); sinr(t, 44, 0, 5, 5, 0, 0); level(t, 28);
    sinr(t + ticks(5), 44, 0, 1, 1, 1, 1);
    CHECK(turn() == 1, "untimed: %d groups", (int)rd32(got + 4));
    GROUP(0, 28, 0, 0, 0, 1, 5);

    /* More resources than fit are left out, not written past the end. */
    for (int k = 0; k < 80; k++) { t += ticks(20); sinr(t, 44, 0, 5, 5, 5, 5); sinr(t, 44, 0, 5, 5, 0, 0); level(t, 100 + k); }
    for (int k = 0; k < 40; k++) sinr(t + 1, 44, 0, 5, 5, 5, 5);
    CHECK(turn() == CSI_GROUPS, "full: %d groups", (int)rd32(got + 4));

    printf(failures ? "%d FAILED\n" : "csi_resource_test: ok\n", failures);
    return failures ? 1 : 0;
}
