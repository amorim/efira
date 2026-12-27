/* The database of a MediaTek modem without the logging agent (MOLY.LR12A), as the phone's logger copies it beside its
 * log (MDDB_*.EDB): what of md1_mdmlayout the helper and the app read, made out of it without root.
 *
 * The file: "CATD", then records "DATA" [u32 id, u32 offset, u32 length, u32 unpacked length]; id 0x41 is LZMA (5 bytes
 * of properties, no length, an end marker) and unpacks to about 100 MB: "LTED", u32 2, u32 64, then 64 u32 offsets of
 * tables. A table is "HEAD", u32 16 and 16 pairs [u32 offset, u32 length], its parts. A part is pages of 128 KB (twice,
 * four times … that where one row does not fit): u16 number, u16 FFFF, u32 kind (3: rows), u32 rows, u32 end of the data,
 * u32 free; a row is found by its pair [u32 offset in the page, u32 length], the pairs run down from the page's end.
 * Rows name others and strings by [u16 page, u16 row, u32 the address it had where the file was made]; page FFFF: none.
 *   0 structures:   part 0 rows of 40: u32 at 4 the number of members, at 12 their list (part 6: 8 bytes each), at 20 the
 *                   name (part 5); part 1 members of 52: u32 type at 4, names of the type at 8 and of the member at 16,
 *                   array sizes at 40 (part 6: u32 each)
 *   1 unions:       the same
 *   2 enumerations: part 0 rows of 32: u32 values, at 4 the name (part 6), at 12 the list (part 7); part 1 values of 12:
 *                   the name at 0, the number at 8
 *   4 typedefs:     part 1 rows of 52 as the members': what it stands for at 8, the name at 16 (part 5)
 *   5 messages:     part 0 rows of 12: u32 number, at 4 a row of part 1, whose structure is named at 8 (part 4)
 *   12 traces:      part 0 rows of 64: u32 id, at 8 the name, at 16 the format (part 4), u32 at 24 the parameters' bytes
 * A type: bits 0-3 pointers, 4-7 dimensions, 15 a function; 16 void, 17 char, 18 short, 19 int, 20 long, 21 long long,
 * 22 float, 23 double, 25 enumeration, 26 structure, 27 union, 28 typedef, 31 unsigned.
 * Fields lie as the modem's compiler puts them: each at a multiple of its own alignment, an enumeration as small as its
 * values allow. What is made this way is what md1_mdmlayout has: the fields, every over-the-air trace, its offset and the
 * second SIM's modules (MOLY.LR12A.R2 and R3, LR13.R1 and R2). */
#ifndef MTK_MDDB_H
#define MTK_MDDB_H

#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <fcntl.h>
#include <unistd.h>
#include <sys/mman.h>
#include <sys/stat.h>

#define MDDB_ID 0x41
#define MDDB_MOST (512u << 20)

static uint32_t mddb_u32(const uint8_t *p) { return p[0] | (p[1] << 8) | (p[2] << 16) | ((uint32_t)p[3] << 24); }
static uint32_t mddb_u16(const uint8_t *p) { return p[0] | (p[1] << 8); }

/* ── LZMA (one stream, unpacked whole into memory, which is its dictionary) ── */

typedef struct { const uint8_t *p, *end; uint32_t range, code; int over; } LzIn;
typedef struct { uint16_t choice, choice2, low[16][8], mid[16][8], high[256]; } LzLength;
typedef struct {
    uint16_t match[12][16], rep[12], rep0[12], rep1[12], rep2[12], rep0_long[12][16];
    uint16_t slot[4][64], special[128], align[16];
    LzLength length, rep_length;
    uint16_t literal[];
} LzModel;

static inline int lz_bit(LzIn *in, uint16_t *prob) {
    uint32_t p = *prob, bound = (in->range >> 11) * p;
    int bit;
    if (in->code < bound) { in->range = bound; *prob = (uint16_t)(p + ((2048 - p) >> 5)); bit = 0; }
    else { in->range -= bound; in->code -= bound; *prob = (uint16_t)(p - (p >> 5)); bit = 1; }
    if (in->range < (1u << 24)) {
        in->range <<= 8;
        in->code <<= 8;
        if (in->p < in->end) in->code |= *in->p++;
        else in->over++;
    }
    return bit;
}

static uint32_t lz_tree(LzIn *in, uint16_t *probs, int bits) {
    uint32_t m = 1;
    for (int i = 0; i < bits; i++) m = (m << 1) | (uint32_t)lz_bit(in, &probs[m]);
    return m - (1u << bits);
}

static uint32_t lz_tree_back(LzIn *in, uint16_t *probs, int bits) {
    uint32_t m = 1, v = 0;
    for (int i = 0; i < bits; i++) { uint32_t b = (uint32_t)lz_bit(in, &probs[m]); m = (m << 1) | b; v |= b << i; }
    return v;
}

static uint32_t lz_length(LzIn *in, LzLength *l, uint32_t pos) {
    if (!lz_bit(in, &l->choice)) return lz_tree(in, l->low[pos], 3);
    if (!lz_bit(in, &l->choice2)) return 8 + lz_tree(in, l->mid[pos], 3);
    return 16 + lz_tree(in, l->high, 8);
}

/* Unpacks [n] bytes at [in] into [out] of exactly [size]; 0, or -1 when they are not that. */
static int lz_unpack(const uint8_t *from, size_t n, uint8_t *out, size_t size, const volatile int *stop) {
    if (n < 10 || from[0] >= 9 * 5 * 5) return -1;
    int lc = from[0] % 9, lp = from[0] / 9 % 5, pb = from[0] / 45;
    size_t literals = (size_t)0x300 << (lc + lp), probs = sizeof(LzModel) / 2 + literals;
    LzModel *m = malloc(probs * 2);
    if (!m) return -1;
    for (size_t i = 0; i < probs; i++) ((uint16_t *)m)[i] = 1024;
    /* The first byte of the coded data is always 0. */
    LzIn in = {from + 10, from + n, 0xFFFFFFFFu, 0, from[5] != 0};
    in.code = ((uint32_t)from[6] << 24) | ((uint32_t)from[7] << 16) | ((uint32_t)from[8] << 8) | from[9];
    uint32_t rep0 = 0, rep1 = 0, rep2 = 0, rep3 = 0, state = 0, pos_mask = (1u << pb) - 1, lit_mask = (1u << lp) - 1;
    size_t at = 0;
    int bad = -1;
    for (uint32_t turn = 0; ; turn++) {
        if (in.over > 4 || (!(turn & 0xFFFF) && stop && *stop)) break;
        uint32_t pos = (uint32_t)at & pos_mask, len;
        if (!lz_bit(&in, &m->match[state][pos])) {
            if (at >= size) break;
            uint32_t before = at ? out[at - 1] : 0, symbol = 1;
            uint16_t *p = m->literal + (size_t)0x300 * (((((uint32_t)at & lit_mask) << lc)) + (before >> (8 - lc)));
            if (state >= 7) {
                uint32_t same = out[at - rep0 - 1];
                do {
                    uint32_t bit = (same >> 7) & 1;
                    same <<= 1;
                    uint32_t got = (uint32_t)lz_bit(&in, &p[((1 + bit) << 8) + symbol]);
                    symbol = (symbol << 1) | got;
                    if (bit != got) break;
                } while (symbol < 0x100);
            }
            while (symbol < 0x100) symbol = (symbol << 1) | (uint32_t)lz_bit(&in, &p[symbol]);
            out[at++] = (uint8_t)symbol;
            state = state < 4 ? 0 : state < 10 ? state - 3 : state - 6;
            continue;
        }
        if (lz_bit(&in, &m->rep[state])) {
            if (!at) break;
            if (!lz_bit(&in, &m->rep0[state])) {
                if (!lz_bit(&in, &m->rep0_long[state][pos])) {
                    if (at >= size || rep0 >= at) break;
                    out[at] = out[at - rep0 - 1];
                    at++;
                    state = state < 7 ? 9 : 11;
                    continue;
                }
            } else {
                uint32_t far;
                if (!lz_bit(&in, &m->rep1[state])) far = rep1;
                else {
                    if (!lz_bit(&in, &m->rep2[state])) far = rep2;
                    else { far = rep3; rep3 = rep2; }
                    rep2 = rep1;
                }
                rep1 = rep0;
                rep0 = far;
            }
            len = lz_length(&in, &m->rep_length, pos);
            state = state < 7 ? 8 : 11;
        } else {
            rep3 = rep2; rep2 = rep1; rep1 = rep0;
            len = lz_length(&in, &m->length, pos);
            state = state < 7 ? 7 : 10;
            uint32_t slot = lz_tree(&in, m->slot[len < 4 ? len : 3], 6);
            if (slot < 4) rep0 = slot;
            else {
                int bits = (int)(slot >> 1) - 1;
                uint32_t far = (2 | (slot & 1)) << bits;
                if (slot < 14) far += lz_tree_back(&in, m->special + far - slot, bits);
                else {
                    uint32_t direct = 0;
                    for (int i = 0; i < bits - 4; i++) {
                        in.range >>= 1;
                        in.code -= in.range;
                        uint32_t t = 0u - (in.code >> 31);
                        in.code += in.range & t;
                        direct = (direct << 1) + t + 1;
                        if (in.range < (1u << 24)) {
                            in.range <<= 8;
                            in.code <<= 8;
                            if (in.p < in.end) in.code |= *in.p++;
                            else in.over++;
                        }
                    }
                    far += (direct << 4) + lz_tree_back(&in, m->align, 4);
                }
                rep0 = far;
                if (rep0 == 0xFFFFFFFFu) { bad = at == size ? 0 : -1; break; }   /* the end marker */
            }
        }
        len += 2;
        if (rep0 >= at || len > size - at) break;
        const uint8_t *src = out + at - rep0 - 1;
        for (uint32_t i = 0; i < len; i++) out[at + i] = src[i];
        at += len;
    }
    free(m);
    return bad;
}

/* ── The tables ── */

typedef struct { const uint8_t *at; uint32_t len, page; } MdPart;
typedef struct { uint16_t page, row; } MdRef;
/* A name table: rows by their names' hash. */
typedef struct { uint32_t *slots, mask; int table, rows, names, name_at; } MdIndex;
typedef struct {
    const uint8_t *b;
    size_t len;
    MdPart part[13][16];
    MdIndex types, structs, unions, enums;
    FILE *out;
    /* Whether a line (its message's name is [n] long) is wanted. */
    int (*wanted)(const char *line, size_t n);
    int lines, broken;
    /* Types looked at so far: a damaged file may name them in circles. */
    uint32_t steps;
} Mddb;

#define MD_NONE ((MdRef){0xFFFF, 0})
/* What no real layout comes near (90 000 lines, a million types); a damaged file ends here. */
#define MD_LINES 400000
#define MD_STEPS 20000000
#define MD_DEPTH 24

static MdRef md_ref(const uint8_t *row, int at) { return (MdRef){(uint16_t)mddb_u16(row + at), (uint16_t)mddb_u16(row + at + 2)}; }

/* The rows of a page and where it begins; NULL when it holds none. */
static const uint8_t *md_page(const MdPart *p, uint32_t page, uint32_t *rows) {
    if (!p->page || (uint64_t)(page + 1) * p->page > p->len) return NULL;
    const uint8_t *at = p->at + (size_t)page * p->page;
    if (mddb_u16(at) != page || mddb_u32(at + 4) != 3) return NULL;
    *rows = mddb_u32(at + 8);
    if (*rows > (p->page - 32) / 8) return NULL;
    return at;
}

static const uint8_t *md_row(const Mddb *d, int table, int part, MdRef ref, uint32_t *len) {
    const MdPart *p = &d->part[table][part];
    uint32_t rows;
    const uint8_t *page = ref.page == 0xFFFF ? NULL : md_page(p, ref.page, &rows);
    if (!page || ref.row >= rows) return NULL;
    const uint8_t *pair = page + p->page - 8 * (size_t)(ref.row + 1);
    uint32_t at = mddb_u32(pair), n = mddb_u32(pair + 4);
    if (at > p->page || n > p->page - at || !n) return NULL;
    *len = n;
    return page + at;
}

/* A row of at least [need] bytes, or NULL. */
static const uint8_t *md_row_of(const Mddb *d, int table, int part, MdRef ref, uint32_t need) {
    uint32_t len;
    const uint8_t *row = md_row(d, table, part, ref, &len);
    return row && len >= need ? row : NULL;
}

static const char *md_name(const Mddb *d, int table, int part, MdRef ref) {
    uint32_t len;
    const uint8_t *row = md_row(d, table, part, ref, &len);
    return row && memchr(row, 0, len) ? (const char *)row : "";
}

/* Every row of a part, one after the other: [ref] begins as {2, 0} (pages 0 and 1 are the part's own). */
static const uint8_t *md_next(const Mddb *d, int table, int part, MdRef *ref, uint32_t *len, MdRef *here) {
    const MdPart *p = &d->part[table][part];
    while (p->page && (uint64_t)(ref->page + 1) * p->page <= p->len) {
        uint32_t rows = 0;
        const uint8_t *page = md_page(p, ref->page, &rows);
        while (page && ref->row < rows) {
            *here = *ref;
            if (ref->row == 0xFFFF) break;
            ref->row++;
            const uint8_t *row = md_row(d, table, part, *here, len);
            if (row) return row;
        }
        ref->page++;
        ref->row = 0;
    }
    return NULL;
}

static uint32_t md_hash(const char *s) {
    uint32_t h = 2166136261u;
    for (; *s; s++) h = (h ^ (uint8_t)*s) * 16777619u;
    return h;
}

static int md_index(const Mddb *d, MdIndex *x, int table, int rows, int names, int name_at) {
    x->table = table; x->rows = rows; x->names = names; x->name_at = name_at;
    uint32_t count = 0, len, size = 1024;
    MdRef next = {2, 0}, here;
    while (md_next(d, table, rows, &next, &len, &here)) count++;
    while (size < count * 2) size *= 2;
    x->mask = size - 1;
    x->slots = calloc(size, sizeof(uint32_t));
    if (!x->slots) return -1;
    next = (MdRef){2, 0};
    for (const uint8_t *row; (row = md_next(d, table, rows, &next, &len, &here)); ) {
        if (len < (uint32_t)name_at + 8) continue;
        const char *name = md_name(d, table, names, md_ref(row, name_at));
        if (!*name) continue;
        uint32_t at = md_hash(name) & x->mask;
        while (x->slots[at]) at = (at + 1) & x->mask;
        x->slots[at] = ((uint32_t)here.page << 16) | here.row;
    }
    return count ? 0 : -1;
}

static const uint8_t *md_find(const Mddb *d, const MdIndex *x, const char *name, uint32_t need) {
    if (!*name) return NULL;
    for (uint32_t at = md_hash(name) & x->mask, seen = 0; x->slots[at] && seen <= x->mask; at = (at + 1) & x->mask, seen++) {
        const uint8_t *row = md_row_of(d, x->table, x->rows, (MdRef){(uint16_t)(x->slots[at] >> 16), (uint16_t)x->slots[at]}, need);
        if (row && !strcmp(md_name(d, x->table, x->names, md_ref(row, x->name_at)), name)) return row;
    }
    return NULL;
}

/* ── Types ── */

enum {
    MD_POINTER = 0xF, MD_ARRAY = 0xF0, MD_FUNCTION = 0x8000, MD_KIND = 0x7FFF0000,
    MD_VOID = 0x10000, MD_CHAR = 0x20000, MD_SHORT = 0x40000, MD_INT = 0x80000, MD_LONG = 0x100000, MD_LONG_LONG = 0x200000,
    MD_FLOAT = 0x400000, MD_DOUBLE = 0x800000, MD_ENUM = 0x2000000, MD_STRUCT = 0x4000000, MD_UNION = 0x8000000, MD_TYPEDEF = 0x10000000,
};
typedef struct { uint32_t size, align; } MdSize;
typedef struct { const char *type, *name; uint32_t kind, count, sizes[4]; int dimensions; } MdMember;

static MdSize md_size(Mddb *d, uint32_t kind, const char *type, int depth);

/* The sizes of an array ([row] of part [part]); their product, 0 when they cannot be. */
static uint32_t md_sizes(Mddb *d, int table, int part, MdRef ref, uint32_t sizes[4], int *dimensions) {
    uint32_t len, all = 1;
    const uint8_t *row = md_row(d, table, part, ref, &len);
    *dimensions = 0;
    if (!row || len < 4 || len > 16) return 0;
    for (uint32_t i = 0; i + 4 <= len; i += 4) {
        uint32_t n = mddb_u32(row + i);
        if (n == 0 || n > 0x100000 || (uint64_t)all * n > 0x1000000) return 0;
        sizes[(*dimensions)++] = n;
        all *= n;
    }
    return all;
}

/* Member [i] of a structure or union (its [row] in [table]). */
static int md_member(Mddb *d, int table, const uint8_t *row, uint32_t i, MdMember *m) {
    uint32_t len;
    const uint8_t *list = md_row(d, table, 6, md_ref(row, 12), &len);
    if (!list || (uint64_t)(i + 1) * 8 > len) return -1;
    const uint8_t *own = md_row_of(d, table, 1, md_ref(list, (int)(8 * i)), 52);
    if (!own) return -1;
    m->kind = mddb_u32(own + 4);
    m->type = md_name(d, table, 5, md_ref(own, 8));
    m->name = md_name(d, table, 5, md_ref(own, 16));
    m->dimensions = 0;
    m->count = m->kind & MD_ARRAY ? md_sizes(d, table, 6, md_ref(own, 40), m->sizes, &m->dimensions) : 1;
    return m->count ? 0 : -1;
}

static MdSize md_enum_size(Mddb *d, const char *name) {
    const uint8_t *row = md_find(d, &d->enums, name, 24);
    uint32_t len, count = row ? mddb_u32(row) : 0;
    const uint8_t *list = row ? md_row(d, 2, 7, md_ref(row, 12), &len) : NULL;
    if (!list || !count || (uint64_t)count * 8 > len) return (MdSize){4, 4};
    int64_t least = 0, most = 0;
    for (uint32_t i = 0; i < count; i++) {
        const uint8_t *value = md_row_of(d, 2, 1, md_ref(list, (int)(8 * i)), 12);
        int64_t v = value ? (int32_t)mddb_u32(value + 8) : 0;
        if (v < least) least = v;
        if (v > most) most = v;
    }
    uint32_t n = least < 0 ? (least >= -128 && most <= 127 ? 1 : least >= -32768 && most <= 32767 ? 2 : 4) : (most <= 0xFF ? 1 : most <= 0xFFFF ? 2 : 4);
    return (MdSize){n, n};
}

static uint32_t md_up(uint32_t at, uint32_t align) { return (at + align - 1) / align * align; }

static MdSize md_struct_size(Mddb *d, int table, const uint8_t *row, int depth) {
    uint32_t at = 0, end = 0, align = 1, count = mddb_u32(row + 4);
    for (uint32_t i = 0; i < count; i++) {
        MdMember m;
        MdSize s;
        if (md_member(d, table, row, i, &m) != 0 || !(s = md_size(d, m.kind, m.type, depth + 1)).align) return (MdSize){0, 0};
        at = table == 1 ? 0 : md_up(at, s.align);
        if ((uint64_t)at + (uint64_t)s.size * m.count > 0x1000000) return (MdSize){0, 0};
        at += s.size * m.count;
        if (s.align > align) align = s.align;
        if (at > end) end = at;
    }
    return (MdSize){md_up(end, align), align};
}

/* One element of a type; align 0 when it is not known. */
static MdSize md_size(Mddb *d, uint32_t kind, const char *type, int depth) {
    static const MdSize unknown = {0, 0};
    if (depth > MD_DEPTH || ++d->steps > MD_STEPS) return unknown;
    if (kind & (MD_POINTER | MD_FUNCTION)) return (MdSize){4, 4};
    switch (kind & MD_KIND) {
        case MD_VOID: case MD_CHAR: return (MdSize){1, 1};
        case MD_SHORT: return (MdSize){2, 2};
        case MD_INT: case MD_LONG: case MD_FLOAT: return (MdSize){4, 4};
        case MD_LONG_LONG: case MD_DOUBLE: return (MdSize){8, 8};
        case MD_ENUM: return md_enum_size(d, type);
        case MD_STRUCT: case MD_UNION: {
            int table = (kind & MD_KIND) == MD_UNION;
            const uint8_t *row = md_find(d, table ? &d->unions : &d->structs, type, 28);
            return row ? md_struct_size(d, table, row, depth) : unknown;
        }
        case MD_TYPEDEF: {
            const uint8_t *row = md_find(d, &d->types, type, 52);
            if (!row) return unknown;
            uint32_t of = mddb_u32(row + 4), sizes[4], all = 1;
            int dimensions;
            MdSize s = md_size(d, of, md_name(d, 4, 5, md_ref(row, 8)), depth + 1);
            if (of & MD_ARRAY) all = md_sizes(d, 4, 6, md_ref(row, 40), sizes, &dimensions);
            if (!all || (uint64_t)s.size * all > 0x1000000) return unknown;
            s.size *= all;
            return s;
        }
        default: return unknown;
    }
}

/* ── What md1_mdmlayout has ── */

/* The fields of a structure or union at [at], each a line "MSG_ID_…(id), field, offset, size"; [line] holds what comes
 * before the field and its path so far ([n] long, the message's name [name] long). */
static void md_fields(Mddb *d, uint32_t kind, const char *type, uint32_t at, char *line, size_t room, size_t n, size_t name, int depth) {
    for (int hops = 0; (kind & MD_KIND) == MD_TYPEDEF && !(kind & (MD_POINTER | MD_ARRAY | MD_FUNCTION)); hops++) {
        const uint8_t *row = hops < MD_DEPTH ? md_find(d, &d->types, type, 52) : NULL;
        if (!row) return;
        kind = mddb_u32(row + 4);
        type = md_name(d, 4, 5, md_ref(row, 8));
    }
    if ((kind & (MD_POINTER | MD_ARRAY | MD_FUNCTION)) || depth > MD_DEPTH) return;
    int table = (kind & MD_KIND) == MD_UNION;
    if (!table && (kind & MD_KIND) != MD_STRUCT) return;
    const uint8_t *row = md_find(d, table ? &d->unions : &d->structs, type, 28);
    if (!row) { d->broken = 1; return; }
    uint32_t off = 0, count = mddb_u32(row + 4);
    for (uint32_t i = 0; i < count && !d->broken; i++) {
        MdMember m;
        MdSize s;
        if (md_member(d, table, row, i, &m) != 0 || !(s = md_size(d, m.kind, m.type, depth + 1)).align) { d->broken = 1; return; }
        off = table ? 0 : md_up(off, s.align);
        for (uint32_t k = 0; k < m.count && !d->broken; k++) {
            int w = snprintf(line + n, room - n, "%s", m.name);
            size_t to = n + (size_t)w;
            uint32_t left = m.count, rest = k;
            for (int q = 0; q < m.dimensions && w >= 0 && to < room; q++) {
                left /= m.sizes[q];
                w = snprintf(line + to, room - to, "[%u]", rest / left);
                rest %= left;
                to += (size_t)w;
            }
            if (w < 0 || to + 32 >= room || ++d->lines > MD_LINES) { d->broken = 1; return; }
            /* The line as it will stand: an array's elements past the first may not be wanted. */
            if (d->wanted(line, name)) fprintf(d->out, "%s, %u, %u\n", line, at + off + k * s.size, s.size);
            else if (strchr(line, '[')) continue;
            if (!(m.kind & (MD_POINTER | MD_FUNCTION))) {
                line[to] = '.';
                md_fields(d, m.kind & ~(uint32_t)MD_ARRAY, m.type, at + off + k * s.size, line, room, to + 1, name, depth + 1);
            }
            line[to] = 0;
        }
        off += s.size * m.count;
    }
}

/* Calls [each] with every name and number of an enumeration. */
static int md_enumeration(Mddb *d, const char *name, void (*each)(Mddb *, const char *, uint32_t, void *), void *with) {
    const uint8_t *type = md_find(d, &d->types, name, 52);
    const uint8_t *row = md_find(d, &d->enums, name, 24);
    if (!row && type && (mddb_u32(type + 4) & MD_KIND) == MD_ENUM) row = md_find(d, &d->enums, md_name(d, 4, 5, md_ref(type, 8)), 24);
    uint32_t len, count = row ? mddb_u32(row) : 0;
    const uint8_t *list = row ? md_row(d, 2, 7, md_ref(row, 12), &len) : NULL;
    if (!list || !count || (uint64_t)count * 8 > len) return -1;
    for (uint32_t i = 0; i < count; i++) {
        const uint8_t *value = md_row_of(d, 2, 1, md_ref(list, (int)(8 * i)), 12);
        if (value) each(d, md_name(d, 2, 6, md_ref(value, 0)), mddb_u32(value + 8), with);
    }
    return 0;
}

typedef struct { uint32_t id; const char *name, *type; } MdMessage;
typedef struct { MdMessage all[512]; int count; } MdMessages;

static void md_take_message(Mddb *d, const char *name, uint32_t id, void *with) {
    MdMessages *m = with;
    if (m->count < (int)(sizeof m->all / sizeof m->all[0]) && d->wanted(name, strlen(name))) m->all[m->count++] = (MdMessage){id, name, NULL};
}

static void md_take_module(Mddb *d, const char *name, uint32_t id, void *with) {
    (void)with;
    size_t n = strlen(name);
    if (n > 6 && !strncmp(name, "MOD_", 4) && !strcmp(name + n - 2, "_2")) fprintf(d->out, "%u\n", id);
}

/* Numbers of an enumeration by their names; those it does not have stay as they are. */
typedef struct { const char *const *names; uint32_t *numbers; int count; } MdNumbers;

static void md_take_number(Mddb *d, const char *name, uint32_t id, void *with) {
    (void)d;
    MdNumbers *n = with;
    for (int i = 0; i < n->count; i++) if (!strcmp(name, n->names[i])) n->numbers[i] = id;
}

/* The parts of the unpacked database; -1 when it is another kind. */
static int md_open(Mddb *d, const uint8_t *b, size_t len) {
    memset(d, 0, sizeof *d);
    d->b = b;
    d->len = len;
    if (len < 0x110 || memcmp(b, "LTED", 4) || mddb_u32(b + 4) != 2 || mddb_u32(b + 8) != 64) return -1;
    for (int t = 0; t < 13; t++) {
        uint32_t head = mddb_u32(b + 12 + 4 * t);
        if (head > len - 0x88 || memcmp(b + head, "HEAD", 4) || mddb_u32(b + head + 4) != 16) return -1;
        for (int k = 0; k < 16; k++) {
            uint32_t at = mddb_u32(b + head + 8 + 8 * k), n = mddb_u32(b + head + 12 + 8 * k), page = 0x20000;
            if (at > len || n > len - at) return -1;
            /* The second page says where it is: only then is it known how long one is. */
            while (page + 32 <= n && !(mddb_u16(b + at + page) == 1 && mddb_u16(b + at + page + 2) == 0xFFFF && mddb_u32(b + at + page + 4) == 2)) {
                if (page > 0x4000000) break;
                page *= 2;
            }
            d->part[t][k] = (MdPart){b + at, n, page + 32 <= n ? page : 0};
        }
    }
    return 0;
}

/* Writes the layout out of an unpacked database; 0 or -1. */
static int md_write(Mddb *d) {
    if (md_index(d, &d->types, 4, 1, 5, 16) || md_index(d, &d->structs, 0, 0, 5, 20) || md_index(d, &d->unions, 1, 0, 5, 20) || md_index(d, &d->enums, 2, 0, 6, 4)) return -1;
    uint32_t len;
    MdRef next = {2, 0}, here;
    int traces = 0;
    fputs("#OTA_INFO\n", d->out);
    for (const uint8_t *row; (row = md_next(d, 12, 0, &next, &len, &here)); ) {
        if (len < 64) continue;
        const char *format = md_name(d, 12, 4, md_ref(row, 16)), *name = md_name(d, 12, 4, md_ref(row, 8));
        uint32_t parameters = mddb_u32(row + 24);
        if ((strncmp(format, "[NW->MS]", 8) && strncmp(format, "[MS->NW]", 8)) || !*name || parameters > 1024) continue;
        /* The id, 4 bytes of its source, the parameters, 4 bytes of the message's own head. */
        fprintf(d->out, "%s(%u), OTA_MSG_OFFSET, %u\n", name, mddb_u32(row), 12 + parameters);
        traces++;
    }
    if (!traces) return -1;
    fputs("#GLOBAL_ID\n", d->out);
    next = (MdRef){2, 0};
    for (const uint8_t *row; (row = md_next(d, 2, 1, &next, &len, &here)); ) {
        const char *name = len >= 12 ? md_name(d, 2, 6, md_ref(row, 0)) : "";
        if (!strncmp(name, "PROTOCOL_SECTION_", 17)) fprintf(d->out, "%s(%u)\n", name, mddb_u32(row + 8));
    }
    MdMessages *messages = calloc(1, sizeof *messages);
    if (!messages) return -1;
    md_enumeration(d, "msg_type", md_take_message, messages);
    next = (MdRef){2, 0};
    for (const uint8_t *row; (row = md_next(d, 5, 0, &next, &len, &here)); ) {
        if (len < 12) continue;
        for (int i = 0; i < messages->count; i++) {
            if (messages->all[i].id != mddb_u32(row)) continue;
            const uint8_t *own = md_row_of(d, 5, 1, md_ref(row, 4), 24);
            if (own) messages->all[i].type = md_name(d, 5, 4, md_ref(own, 8));
        }
    }
    fputs("#MSG_INFO\n", d->out);
    for (int i = 0; i < messages->count; i++) {
        MdMessage *m = &messages->all[i];
        if (!m->type || !*m->type) continue;
        char line[512];
        int n = snprintf(line, sizeof line, "%s(%u), ", m->name, m->id);
        d->broken = 0;
        /* A message's structure stands after 20 bytes of the primitive's head. */
        if (n > 0 && n < 256) md_fields(d, MD_TYPEDEF, m->type, 20, line, sizeof line, (size_t)n, strlen(m->name), 0);
        if (d->broken) m->type = NULL;
    }
    fputs("#SIM2_INFO\n", d->out);
    md_enumeration(d, "module_type", md_take_module, NULL);
    /* What md1_mdmlayout has not: the message that orders the engineering ones, its SAP, the task that sends it and the one
     * it is for, of either SIM. */
    static const char *const message[] = {"MSG_ID_DHLL4C_EM_UPDATE_REQ"}, *const sap[] = {"EM_PS_SAP"}, *const tasks[] = {"MOD_DHL_READER", "MOD_L4C", "MOD_L4C_2"};
    uint32_t order[5] = {0};
    md_enumeration(d, "msg_type", md_take_number, &(MdNumbers){message, order, 1});
    md_enumeration(d, "sap_type", md_take_number, &(MdNumbers){sap, order + 1, 1});
    md_enumeration(d, "module_type", md_take_number, &(MdNumbers){tasks, order + 2, 3});
    if (order[0] && order[1] && order[2] && order[3]) fprintf(d->out, "#EM_ORDER\n%u %u %u %u %u\n", order[0], order[1], order[2], order[3], order[4]);
    fputs("#PEER_INFO\n", d->out);
    for (int i = 0; i < messages->count; i++) {
        MdMessage *m = &messages->all[i];
        MdSize s = m->type && *m->type ? md_size(d, MD_TYPEDEF, m->type, 0) : (MdSize){0, 0};
        /* What follows a message's structure has a head of 8 bytes. */
        if (s.align) fprintf(d->out, "%s(%u), PEER_OFFSET, %u\n", m->name, m->id, 20 + s.size + 8);
    }
    free(messages);
    return 0;
}

/* The packed database in [b]: where it is, its length and unpacked length; -1 when the file is another kind, 1 when it is
 * not whole yet. */
static int mddb_packed(const uint8_t *b, size_t len, uint32_t *at, uint32_t *n, uint32_t *unpacked) {
    if (len < 256 || memcmp(b, "CATD", 4)) return -1;
    size_t head = len < 16384 ? len : 16384;
    for (size_t i = 4; i + 20 <= head; i++) {
        if (memcmp(b + i, "DATA", 4) || mddb_u32(b + i + 4) != MDDB_ID) continue;
        *at = mddb_u32(b + i + 8);
        *n = mddb_u32(b + i + 12);
        *unpacked = mddb_u32(b + i + 16);
        if (*unpacked < 0x1000 || *unpacked > MDDB_MOST || *at < i || *n < 32) return -1;
        return (uint64_t)*at + *n > len ? 1 : 0;
    }
    return -1;
}

/* Writes what [path] (an MDDB_*.EDB) tells of the log as md1_mdmlayout's text; NULL, or why not. */
static const char *mddb_layout(const char *path, FILE *out, int (*wanted)(const char *, size_t), const volatile int *stop) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    struct stat st;
    if (fd < 0) return "it cannot be opened";
    if (fstat(fd, &st) != 0 || st.st_size < 256 || st.st_size > (off_t)MDDB_MOST) { close(fd); return "it is empty"; }
    size_t len = (size_t)st.st_size;
    uint8_t *b = mmap(NULL, len, PROT_READ, MAP_PRIVATE, fd, 0);
    close(fd);
    if (b == MAP_FAILED) return "it cannot be read";
    uint32_t at = 0, n = 0, unpacked = 0;
    const char *why = NULL;
    int kind = mddb_packed(b, len, &at, &n, &unpacked);
    uint8_t *whole = MAP_FAILED;
    if (kind) why = kind > 0 ? "it is cut short" : "it is of another kind";
    else if ((whole = mmap(NULL, unpacked, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0)) == MAP_FAILED) why = "there is no memory for it";
    else if (lz_unpack(b + at, n, whole, unpacked, stop) != 0) why = "it does not unpack";
    munmap(b, len);
    if (!why) {
        Mddb d;
        if (md_open(&d, whole, unpacked) != 0) why = "its tables are of another kind";
        else {
            d.out = out;
            d.wanted = wanted;
            if (md_write(&d) != 0) why = "its tables have no traces";
            free(d.types.slots); free(d.structs.slots); free(d.unions.slots); free(d.enums.slots);
        }
    }
    if (whole != MAP_FAILED) munmap(whole, unpacked);
    return why;
}

#endif
