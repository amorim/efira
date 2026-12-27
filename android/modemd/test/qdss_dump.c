/*
 * qdss_dump <file.qdss>: the DIAG packets the helper takes out of a trace, one line each (length and a checksum of its bytes), fed in
 * pieces of odd sizes as a growing file gives them. For a comparison with the desktop converter (efira.raw.Qdss) on the same file.
 */
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "../qdss_log.h"
static long packets;
static void packet(const uint8_t *p, int n) {
    int at = n >= 8 && p[0] == 0x98 ? 8 : 0;
    if (n <= at || (p[at] != 0x10 && p[at] != 0x60 && p[at] != 0x9E)) return;
    uint32_t sum = 2166136261u;
    for (int i = 0; i < n; i++) sum = (sum ^ p[i]) * 16777619u;
    printf("%d %08x\n", n, sum);
    packets++;
}
int main(int argc, char **argv) {
    FILE *f = argc > 1 ? fopen(argv[1], "rb") : NULL;
    if (!f) return 2;
    uint8_t four[4];
    if (fread(four, 1, 4, f) != 4) return 2;
    fseek(f, four[0] | four[1] << 8 | four[2] << 16 | (long)four[3] << 24, SEEK_SET);
    static struct qdss q;
    static uint8_t buf[1 << 20];
    size_t have = 0, piece = 1000;
    qdss_begin(&q);
    for (size_t n; (n = fread(buf + have, 1, piece, f)) > 0; piece = piece * 7 % 139264 + 17) {
        have += n;
        size_t took = qdss_take(&q, buf, have, packet);
        memmove(buf, buf + took, have - took);
        have -= took;
    }
    fprintf(stderr, "%ld packets\n", packets);
    return 0;
}
