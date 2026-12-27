/* Reading modem logs: little-endian bytes, bit fields, the version tables of diag_layouts.h, and a cursor over a log.
 * Part of efira-diagd.c (one translation unit). */
#ifndef DIAG_READ_H
#define DIAG_READ_H

#include <math.h>
#include <stddef.h>
#include <stdint.h>

/* Little-endian number of `count` bytes. */
static uint64_t le_bytes(const uint8_t *p, int count) {
    uint64_t v = 0;
    while (count-- > 0) v = v << 8 | p[count];
    return v;
}

static uint16_t le16(const uint8_t *p) { return (uint16_t)le_bytes(p, 2); }
static uint32_t le32(const uint8_t *p) { return (uint32_t)le_bytes(p, 4); }

/* A log's time in ms, by its modem's clock (its u64 counts 1.25 ms in the upper 48 bits). */
static long long log_time_ms(const uint8_t *log) { return (long long)(le_bytes(log + 4, 8) >> 16) * 5 / 4; }

/* Up to 32 bits from bit `at`, counted from the LSB of the first byte, as the modem packs its logs. Reads only the
 * bytes the run covers, so a caller that bounds-checked the run reads nothing else. */
static uint32_t bits(const uint8_t *p, int at, int width) {
    if (width <= 0) return 0;
    int first = at >> 3, last = (at + width - 1) >> 3;
    uint64_t v = le_bytes(p + first, last - first + 1) >> (at & 7);
    return width >= 32 ? (uint32_t)v : (uint32_t)v & ((1u << width) - 1);
}

/* The same, as two's complement. */
static int sbits(const uint8_t *p, int at, int width) {
    uint32_t v = bits(p, at, width);
    return width > 0 && width < 32 && (v >> (width - 1)) ? (int)v - (1 << width) : (int)v;
}

/* A layout cell for a bit field: first bit and width; 0 = the version lacks the field. */
#define FLD(bit, width) ((bit) << 6 | (width))
#define VER(major, minor) ((major) << 16 | (minor))   /* NR log version, as its first word reads */

static int f_width(int32_t f) { return f & 63; }
static int f_bit(int32_t f) { return f >> 6; }
static int f_has(int32_t f) { return f_width(f) != 0; }
/* First bit after the field; 0 if absent. */
static int f_end(int32_t f) { return f_has(f) ? f_bit(f) + f_width(f) : 0; }
/* Whether the field ends within `bytes` bytes (an absent field always does). */
static int f_within(int32_t f, int bytes) { return f_bit(f) + f_width(f) <= bytes * 8; }
/* The same field shifted by `by` bits. */
static int32_t f_moved(int32_t f, int by) { return f + (by << 6); }
/* The all-ones value of the field, which logs often use for "no value". */
static uint32_t f_ones(int32_t f) { return (1u << f_width(f)) - 1; }

/* The field's value; 0 where the version lacks it. */
static uint32_t f_get(const uint8_t *p, int32_t f) { return bits(p, f_bit(f), f_width(f)); }
static int f_sget(const uint8_t *p, int32_t f) { return sbits(p, f_bit(f), f_width(f)); }

/* The table row for a version; NULL for an unknown version, whose log is then skipped. */
static const int32_t *layout_row(const int32_t *rows, size_t count, size_t columns, uint32_t version) {
    for (const int32_t *row = rows; row < rows + count * columns; row += columns)
        if ((uint32_t)row[0] == version) return row;
    return NULL;
}
#define LAYOUT(log, version) layout_row(&log##_ROWS[0][0], sizeof log##_ROWS / sizeof log##_ROWS[0], \
                                        sizeof log##_ROWS[0] / sizeof log##_ROWS[0][0], (uint32_t)(version))

/* NR logs start with a version word, major number in the upper half; compares with VER(). */
static uint32_t nr_version(const uint8_t *p) { return le32(p); }

/* Number of whole `size`-byte pieces in `room` bytes, at most `count`. */
static int whole(int room, int count, int size) {
    if (room < 0 || size <= 0 || count <= 0) return 0;
    return count < room / size ? count : room / size;
}

/* Strict range check (ends excluded), used to reject implausible levels. */
static int between(double v, double low, double high) { return v > low && v < high; }

/* Converts a linear SNR, where `unit` is 0 dB, to dB. False for 0 (no value) and for an implausible result. */
static int linear_db(uint32_t raw, double unit, double *db) {
    if (!raw) return 0;
    *db = 10.0 * log10(raw / unit);
    return between(*db, -30, 60);
}

/* Cursor over a log, read front to back. After a request for a missing piece, n stays below 0 and nothing more is
 * read; a log whose pieces must fill it exactly was whole if n ends at 0. */
struct rest { const uint8_t *p; int n; };

/* Marks the log as malformed. Always false, for the caller to pass on. */
static int rest_spoilt(struct rest *r) {
    r->n = -1;
    return 0;
}

/* Takes the next `size` bytes; NULL if fewer remain. */
static const uint8_t *take(struct rest *r, int size) {
    if (size < 0 || size > r->n) {
        rest_spoilt(r);
        return NULL;
    }
    const uint8_t *piece = r->p;
    r->p += size;
    r->n -= size;
    return piece;
}

/* Takes a `size`-byte header and returns its count from `field`; -1 if the header is missing (or the field lies
 * outside it). */
static int take_count(struct rest *r, int size, int32_t field) {
    const uint8_t *head = take(r, f_within(field, size) ? size : -1);
    return head ? (int)f_get(head, field) : -1;
}

/* Skips a block of a fixed part plus counted entries, the count in its first byte. False if it is truncated. */
static int skip_counted(struct rest *r, int fixed, int entry) {
    if (r->n < 1 || entry <= 0) return rest_spoilt(r);
    return take(r, fixed + r->p[0] * entry) != NULL;
}

#endif
