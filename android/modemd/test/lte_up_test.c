/*
 * lte_up_test.c: the Shannon helper's per-second LTE uplink item (0x83 11, v35; lte_ul_record(), sched_turn()).
 * 0x13 reports only the last grant every 200 ms, so a second's values are the records summed. PCell records from a
 * Exynos 5400 on Telekom.de: a grant (4 RBs, MCS 17, 64QAM, 11 dBm) and a retransmission (MCS 30, 82 % BLER, 24 dBm).
 * The SCell block is the PCell's with other values (no SCell uplink in that log). Runs on the computer:
 *   cc -w -I android/modemd/test/host -o /tmp/lte_up_test android/modemd/test/lte_up_test.c && /tmp/lte_up_test
 */
#include <sys/socket.h>
/* Bionic-only names (for the unused socket server); <sys/system_properties.h> comes from test/host. */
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

static int unhex(const char *s, uint8_t *out) {
    int n = 0;
    for (; s[0] && s[1]; s += 2) { unsigned v; sscanf(s, "%2x", &v); out[n++] = (uint8_t)v; }
    return n;
}

static const char *GRANT = "00000000ac0100000411064c04a0f610f500003818000000000000000000000000000000000000000000000000000000000000000022";
static const char *AGAIN = "08200000df030000081e0260097cfc10f50000581b0000000000000000000000000000000000000000000000000000000000000000960002";

static void feed_hex(int radio, const char *hex, int scell) {
    uint8_t b[256] = {0};
    int n = unhex(hex, b);
    if (scell) {
        /* An SCell with uplink: the PCell's block at 61, 10 RBs, MCS 24, 256QAM, 6.00 dBm; nothing on the PCell. */
        memcpy(b + 61, b, 57);
        b[61 + 8] = 10; b[61 + 9] = 24; b[61 + 10] = 8; b[61 + 11] = 600 & 0xff; b[61 + 12] = 600 >> 8;
        memset(b + 4, 0, 4);
        wr32(b + 57, 1);
        n = 61 + 57;
    }
    lte_ul_record(radio, b, n);
}

static const Item *item(int radio, int number) {
    for (int i = 0; i < item_count; i++) if (items[i].key == ((radio << 16) | (0x83 << 8) | number)) return &items[i];
    return NULL;
}

/* Word [k] of carrier [c]'s twelve; words the helper dropped as trailing zeros read as 0. */
static uint32_t word(const Item *it, int c, int k) {
    int at = 4 + 4 * (c * LTE_UP_WORDS + k);
    uint8_t w[4] = {0};
    for (int i = 0; i < 4; i++) if (at + i < it->len) w[i] = it->data[at + i];
    return rd32(w);
}

int main(void) {
    sched_turn(1000);
    // One second: three grants and one retransmission on the PCell, a grant on the SCell, and an empty record.
    feed_hex(1, GRANT, 0);
    feed_hex(1, GRANT, 0);
    feed_hex(1, GRANT, 0);
    feed_hex(1, AGAIN, 0);
    feed_hex(1, GRANT, 1);
    uint8_t nothing[57] = {0};
    lte_ul_record(1, nothing, sizeof nothing);
    sched_turn(2001);
    const Item *it = item(1, 11);
    CHECK(it != NULL, "no item 11 for SIM 1");
    if (it) {
        CHECK(rd32(it->data) == 1001, "span %u", rd32(it->data));
        CHECK(word(it, 0, 0) == 4, "PCell records %u", word(it, 0, 0));
        CHECK(word(it, 0, 1) == 4 * 3 + 8, "PCell RBs %u", word(it, 0, 1));
        // The retransmission's MCS 30 and QPSK do not describe a new block: not counted.
        CHECK(word(it, 0, 2) == 17 * 3 && word(it, 0, 3) == 3, "PCell MCS %u / %u", word(it, 0, 2), word(it, 0, 3));
        CHECK(word(it, 0, 4) == 8200 && word(it, 0, 5) == 4, "PCell BLER %u / %u", word(it, 0, 4), word(it, 0, 5));
        CHECK(word(it, 0, 6) == 0 && word(it, 0, 7) == 0 && word(it, 0, 8) == 3 && word(it, 0, 9) == 0,
              "PCell modulations %u %u %u %u", word(it, 0, 6), word(it, 0, 7), word(it, 0, 8), word(it, 0, 9));
        CHECK((int32_t)word(it, 0, 10) == 1100 * 3 + 2400 && word(it, 0, 11) == 4, "PCell power %d / %u", (int32_t)word(it, 0, 10), word(it, 0, 11));
        CHECK(word(it, 1, 0) == 1 && word(it, 1, 1) == 10 && word(it, 1, 2) == 24 && word(it, 1, 9) == 1, "SCell %u RBs %u MCS %u 256QAM %u",
              word(it, 1, 0), word(it, 1, 1), word(it, 1, 2), word(it, 1, 9));
        CHECK((int32_t)word(it, 1, 10) == 600 && word(it, 1, 11) == 1, "SCell power %d", (int32_t)word(it, 1, 10));
        CHECK(word(it, 2, 0) == 0, "a carrier never granted has records");
    }
    CHECK(item(2, 11) == NULL, "SIM 2 had no 0x13 and still has the item");
    // A second with only an empty record: zeros, not the previous second's sums.
    lte_ul_record(1, nothing, sizeof nothing);
    sched_turn(3002);
    it = item(1, 11);
    CHECK(it && word(it, 0, 0) == 0 && word(it, 0, 8) == 0 && word(it, 1, 0) == 0, "a quiet second keeps the sums of the one before");
    // A second without any 0x13 also reports zeros (in a connection the modem sends 0x13 every 200 ms).
    sched_turn(4003);
    CHECK(item(1, 11) && word(item(1, 11), 0, 0) == 0, "a second without records");
    // A truncated record is not read past its end.
    uint8_t short_one[20] = {0};
    unhex("00000000ac0100000411064c04a0f610f5000038", short_one);
    lte_ul_record(1, short_one, 12);
    sched_turn(5004);
    CHECK(item(1, 11) && word(item(1, 11), 0, 0) == 0, "a record shorter than its fields counted");
    printf(failures ? "%d failed\n" : "lte_up_test: all passed\n", failures);
    return failures != 0;
}
