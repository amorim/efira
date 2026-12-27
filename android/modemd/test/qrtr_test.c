/*
 * qrtr_test.c: the helper without libdiag, sending command packets straight over QRTR (diag_qrtr.h) to a fake modem
 * behind the socket calls. Covers the name service listing DSP DIAG servers beside the modem's, answers framed both
 * ways (bare and with a 4-byte prefix), datagrams from another server, late and duplicate answers, the modem's
 * refusal 0x42, a modem restarting on another port and a phone without DIAG. Then the efs_test.c scenes with the same
 * requests and answers (test/made_up_efs.h). Build and run (in android/modemd):
 *   cc -w -I test/host -o /tmp/qrtr_test test/qrtr_test.c -lm && /tmp/qrtr_test
 */
#include <assert.h>
#include <poll.h>
#include <stdint.h>
#include <sys/socket.h>
#include <time.h>
#include <linux/qrtr.h>         /* test/host's */
#ifndef SOCK_CLOEXEC
#define SOCK_CLOEXEC 0
#endif
#ifndef SO_PEERCRED
#define SO_PEERCRED 0
struct ucred { int pid, uid, gid; };
#define accept4(a, b, c, d) accept(a, b, c)
#endif

/* The QRTR socket calls go to the test's fakes. */
static int made_up_socket(int family, int type, int protocol);
static int made_up_getsockname(int fd, struct sockaddr *at, socklen_t *size);
static ssize_t made_up_sendto(int fd, const void *bytes, size_t n, int flags, const struct sockaddr *to, socklen_t size);
static ssize_t made_up_recvfrom(int fd, void *into, size_t room, int flags, struct sockaddr *from, socklen_t *size);
static int made_up_poll(struct pollfd *waits, nfds_t count, int ms);
static int made_up_close(int fd);
#define qrtr_socket made_up_socket
#define qrtr_getsockname made_up_getsockname
#define qrtr_sendto made_up_sendto
#define qrtr_recvfrom made_up_recvfrom
#define qrtr_poll made_up_poll
#define qrtr_close made_up_close

/* So does the helper's clock: each reading advances 1 ms, and a poll that gets no datagram skips the whole wait. */
static long long test_ms = 1000000;
static int test_clock(int id, struct timespec *t) { (void)id; test_ms += 1; t->tv_sec = test_ms / 1000; t->tv_nsec = test_ms % 1000 * 1000000; return 0; }
#define clock_gettime(id, t) test_clock(id, t)
#define main helper_main
#include "../efira-diagd.c"
#undef main
#undef clock_gettime

#include "made_up_efs.h"

/* ── Fake QRTR ──────────────────────────────────────────────────────────────────────────────────────────────────
 * The phone is node 1, the modem node 0, the name service on the control port. Each new socket gets a fresh port; a
 * datagram to a closed socket's port is lost. */
#define FIRST_FD 1000
#define SOCKETS 6
#define QUEUE 64
#define OWN_NODE 1
#define MODEM_NODE 0
struct waiting { struct sockaddr_qrtr from; int n; unsigned char bytes[9000]; };
static struct { int open; uint32_t port; int queued; struct waiting queue[QUEUE]; } sockets[SOCKETS];
static uint32_t ports = 0x4000;
static int made, lost_on_the_way;

/* DIAG servers in the name service's order (port 0: absent). The modem's command server comes after two DSP
 * servers and before the third. */
static struct qrtr_server servers[] = { { 65, 5, 9 }, { 257, 9, 11 }, { 1, MODEM_NODE, 0x7001 }, { 385, 10, 3 }, { 0, MODEM_NODE, 0x7000 }, { 2, MODEM_NODE, 0x7002 } };
#define SERVERS ((int)(sizeof servers / sizeof servers[0]))
#define MODEM_SERVER 2

/* Quirks the test switches on. */
static int prefixed;            /* answers carry the 4-byte prefix */
static int names_gone;          /* the name service cannot be asked */
static int silent;              /* the modem holds its answer until the next command, then sends it first */
static int twice;               /* the next answer comes twice */
static int other_first;         /* a DSP server sends a packet before the modem's answer */
static int garbage_first;       /* the modem sends a non-frame before its answer */
static int stale_first;         /* ...or whole frames answering other commands */
static uint32_t held_port;      /* who the held answer is for, and the answer */
static unsigned char held[9000];
static int held_n, lookups;
static const struct qrtr_server *more;      /* servers listed instead of the usual ones */
static int more_n;

static void deliver(uint32_t port, uint32_t from_node, uint32_t from_port, const void *bytes, int n) {
    for (int i = 0; i < SOCKETS; i++) {
        if (!sockets[i].open || sockets[i].port != port) continue;
        assert(sockets[i].queued < QUEUE && n <= 9000);
        struct waiting *w = &sockets[i].queue[sockets[i].queued++];
        memset(&w->from, 0, sizeof w->from);
        w->from.sq_family = AF_QIPCRTR;
        w->from.sq_node = from_node;
        w->from.sq_port = from_port;
        w->n = n;
        memcpy(w->bytes, bytes, (size_t)n);
        return;
    }
    lost_on_the_way++;
}

static int made_up_socket(int family, int type, int protocol) {
    assert(family == AF_QIPCRTR && (type & SOCK_DGRAM) && protocol == 0);
    for (int i = 0; i < SOCKETS; i++) {
        if (sockets[i].open) continue;
        sockets[i].open = 1;
        sockets[i].port = ++ports;
        sockets[i].queued = 0;
        made++;
        return FIRST_FD + i;
    }
    assert(!"the helper leaves its sockets open");
    return -1;
}

static int made_up_close(int fd) {
    assert(fd >= FIRST_FD && fd < FIRST_FD + SOCKETS && sockets[fd - FIRST_FD].open);
    sockets[fd - FIRST_FD].open = 0;
    return 0;
}

static int made_up_getsockname(int fd, struct sockaddr *at, socklen_t *size) {
    struct sockaddr_qrtr own = { .sq_family = AF_QIPCRTR, .sq_node = OWN_NODE, .sq_port = sockets[fd - FIRST_FD].port };
    assert(*size >= sizeof own);
    memcpy(at, &own, sizeof own);
    *size = sizeof own;
    return 0;
}

static int made_up_poll(struct pollfd *waits, nfds_t count, int ms) {
    assert(count == 1 && ms >= 0 && sockets[waits->fd - FIRST_FD].open);
    waits->revents = sockets[waits->fd - FIRST_FD].queued ? POLLIN : 0;
    if (!waits->revents) test_ms += ms;
    return waits->revents != 0;
}

static ssize_t made_up_recvfrom(int fd, void *into, size_t room, int flags, struct sockaddr *from, socklen_t *size) {
    assert(flags == MSG_DONTWAIT && *size >= sizeof(struct sockaddr_qrtr) && sockets[fd - FIRST_FD].open);
    if (!sockets[fd - FIRST_FD].queued) {
        errno = EAGAIN;
        return -1;
    }
    struct waiting *w = sockets[fd - FIRST_FD].queue;
    size_t n = (size_t)w->n < room ? (size_t)w->n : room;
    memcpy(into, w->bytes, n);
    memcpy(from, &w->from, sizeof w->from);
    memmove(w, w + 1, (size_t)(--sockets[fd - FIRST_FD].queued) * sizeof *w);
    return (ssize_t)n;
}

/* Frames a packet as the modem does: an optional 4-byte prefix, then 7E 01 <u16 length> packet 7E. */
static int framed(const unsigned char *packet, int n, unsigned char *out) {
    int at = 0;
    if (prefixed) {
        uint16_t rest = (uint16_t)(n + 5);
        out[0] = prefixed == 1 ? 0x08 : 0x07;       /* an SM8850's, an X52's */
        out[1] = 0x00;
        memcpy(out + 2, &rest, 2);
        at = 4;
    }
    uint16_t length = (uint16_t)n;
    out[at] = 0x7E;
    out[at + 1] = 0x01;
    memcpy(out + at + 2, &length, 2);
    memcpy(out + at + 4, packet, (size_t)n);
    out[at + 4 + n] = 0x7E;
    return at + 5 + n;
}

/* The modem's command server receives a datagram: the bare packet, unframed. */
static void modem_takes(uint32_t asker, const unsigned char *bytes, int n) {
    static unsigned char request[9000], answer[9000], out[9000];
    uint32_t own = servers[MODEM_SERVER].port;
    memcpy(request, bytes, (size_t)n);
    if (held_n) {                               /* the held answer, finally, to whoever asked for it */
        deliver(held_port, MODEM_NODE, own, held, held_n);
        held_n = 0;
    }
    int length = modem_answers(request, n, answer);
    if (length <= 0) return;
    int size = framed(answer, length, out);
    if (silent) {
        silent = 0;
        held_port = asker;
        held_n = size;
        memcpy(held, out, (size_t)size);
        return;
    }
    if (other_first) {                          /* a DSP's well-framed packet that starts like the request */
        unsigned char theirs[64], frame[80];
        memset(theirs, 0xEE, sizeof theirs);
        memcpy(theirs, request, n < 4 ? (size_t)n : 4);
        deliver(asker, servers[0].node, servers[0].port, frame, framed(theirs, sizeof theirs, frame));
        other_first = 0;
    }
    if (garbage_first) {
        deliver(asker, MODEM_NODE, own, "\x7E\x01\x40\x00\x4B\x13", 6);    /* a frame claiming to be longer */
        deliver(asker, MODEM_NODE, own, request, n);                       /* the request, unframed */
        garbage_first = 0;
    }
    if (stale_first) {
        unsigned char frame[80];
        /* an EFS answer to another EFS command, another command's answer, a refusal of another request */
        deliver(asker, MODEM_NODE, own, frame, framed((const unsigned char *)"\x4B\x13\x0F\x00\x00\x00\x00\x00", 8, frame));
        deliver(asker, MODEM_NODE, own, frame, framed((const unsigned char *)"\x41\x01", 2, frame));
        deliver(asker, MODEM_NODE, own, frame, framed((const unsigned char *)"\x13\x29\x05\x00", 4, frame));
        stale_first = 0;
    }
    deliver(asker, MODEM_NODE, own, out, size);
    if (twice) {
        deliver(asker, MODEM_NODE, own, out, size);
        twice = 0;
    }
    /* The helper's "modem_restart" (an injected error) restarts the modem, its server on another port. */
    if (n >= 3 && request[0] == 0x4B && request[1] == 0x25 && request[2] == 0x03) servers[MODEM_SERVER].port += 0x100;
}

static ssize_t made_up_sendto(int fd, const void *bytes, size_t n, int flags, const struct sockaddr *to, socklen_t size) {
    struct sockaddr_qrtr where;
    assert(size == sizeof where && (flags == 0 || flags == MSG_DONTWAIT) && sockets[fd - FIRST_FD].open);
    memcpy(&where, to, sizeof where);
    uint32_t asker = sockets[fd - FIRST_FD].port;
    assert(where.sq_family == AF_QIPCRTR);
    if (where.sq_port == QRTR_PORT_CTRL) {
        struct qrtr_ctrl_pkt ask, told;
        assert(where.sq_node == OWN_NODE && n == sizeof ask);
        if (names_gone) {
            errno = ENETDOWN;
            return -1;
        }
        memcpy(&ask, bytes, sizeof ask);
        assert(ask.cmd == QRTR_TYPE_NEW_LOOKUP && ask.server.service == QRTR_DIAG && !ask.server.instance);
        lookups++;
        memset(&told, 0, sizeof told);
        told.cmd = 7;                               /* a name-service message that is not a server */
        deliver(asker, OWN_NODE, QRTR_PORT_CTRL, &told, sizeof told);
        const struct qrtr_server *named = more_n ? more : servers;
        for (int i = 0; i < (more_n ? more_n : SERVERS); i++) {
            if (!named[i].port) continue;
            told.cmd = QRTR_TYPE_NEW_SERVER;
            told.server.service = QRTR_DIAG;
            told.server.instance = named[i].instance;
            told.server.node = named[i].node;
            told.server.port = named[i].port;
            deliver(asker, OWN_NODE, QRTR_PORT_CTRL, &told, sizeof told);
        }
        memset(&told, 0, sizeof told);              /* the empty one that ends the list */
        told.cmd = QRTR_TYPE_NEW_SERVER;
        deliver(asker, OWN_NODE, QRTR_PORT_CTRL, &told, sizeof told);
        return (ssize_t)n;
    }
    /* Only the modem's command server may be addressed; a packet to a port it has left is lost. */
    assert(where.sq_node == MODEM_NODE && (where.sq_port & 0xFF) == 0x01);
    if (where.sq_port == servers[MODEM_SERVER].port) modem_takes(asker, bytes, (int)n);
    return (ssize_t)n;
}

/* ── Framing and matching ───────────────────────────────────────────────────────────────────────────────────── */

static void frames(void) {
    const unsigned char *packet;
    int prefix;
    assert(qrtr_unframe((const unsigned char *)"\x7E\x01\x02\x00\x29\x05\x7E", 7, &packet, &prefix) == 2 && packet[0] == 0x29 && !prefix);
    assert(qrtr_unframe((const unsigned char *)"\x08\x00\x07\x00\x7E\x01\x02\x00\x29\x05\x7E", 11, &packet, &prefix) == 2 && packet[1] == 0x05 && prefix);
    assert(qrtr_unframe((const unsigned char *)"\x7E\x01\x00\x00\x7E", 5, &packet, &prefix) == 0);
    assert(qrtr_unframe((const unsigned char *)"\x7E\x01\x02\x00\x29\x05\x7D", 7, &packet, &prefix) < 0);         /* no end */
    assert(qrtr_unframe((const unsigned char *)"\x7E\x01\x03\x00\x29\x05\x7E", 7, &packet, &prefix) < 0);         /* longer than it is */
    assert(qrtr_unframe((const unsigned char *)"\x7E\x02\x02\x00\x29\x05\x7E", 7, &packet, &prefix) < 0);         /* another kind of frame */
    assert(qrtr_unframe((const unsigned char *)"\x29\x05\x00", 3, &packet, &prefix) < 0);                         /* no frame */
    assert(qrtr_unframe((const unsigned char *)"\x08\x00\x07\x00\x7E\x01", 6, &packet, &prefix) < 0);
    assert(qrtr_unframe((const unsigned char *)"", 0, &packet, &prefix) < 0);

    const unsigned char efs[] = { 0x4B, 0x13, 0x0C, 0x00, 1, 0, 0, 0 }, mode[] = { 0x29, 0x05, 0x00 };
    assert(qrtr_answers(efs, 8, (const unsigned char *)"\x4B\x13\x0C\x00\x01\x00", 6));
    assert(!qrtr_answers(efs, 8, (const unsigned char *)"\x4B\x13\x0B\x00\x01\x00", 6));     /* another command of the subsystem */
    assert(!qrtr_answers(efs, 8, (const unsigned char *)"\x4B\x3E\x0C\x00\x01\x00", 6));     /* another subsystem */
    assert(!qrtr_answers(efs, 8, (const unsigned char *)"\x4B\x13\x0C", 3));                 /* too short to say */
    assert(qrtr_answers(mode, 3, (const unsigned char *)"\x29\x05\x00", 3));
    assert(qrtr_answers(mode, 3, (const unsigned char *)"\x29", 1));
    assert(!qrtr_answers(mode, 3, (const unsigned char *)"\x41\x01", 2));
    /* A refusal belongs to this request when the request follows it, whole or truncated. */
    assert(qrtr_answers(efs, 8, (const unsigned char *)"\x13\x4B\x13\x0C\x00\x01\x00\x00\x00", 9));
    assert(qrtr_answers(efs, 8, (const unsigned char *)"\x42\x4B\x13\x0C", 4));
    assert(qrtr_answers(efs, 8, (const unsigned char *)"\x18\x4B\x13\x0C\x00\x01\x00\x00\x00\x00\x00", 11));
    assert(!qrtr_answers(efs, 8, (const unsigned char *)"\x13\x4B\x13\x0B\x00", 5));         /* another request's */
    assert(!qrtr_answers(efs, 8, (const unsigned char *)"\x42", 1));                         /* names no request */
    assert(!qrtr_answers(efs, 8, (const unsigned char *)"\x19\x4B\x13\x0C\x00", 5));         /* not a refusal */
    assert(!qrtr_answers(efs, 8, (const unsigned char *)"", 0));
}

/* ── Start-up ───────────────────────────────────────────────────────────────────────────────────────────────── */

static void starting(void) {
    /* No modem DIAG command server on QRTR: the helper cannot start, and reports what it found. */
    uint32_t port = servers[MODEM_SERVER].port;
    servers[MODEM_SERVER].port = 0;
    assert(!commands_only() && !qrtr.on && qrtr.asked && qrtr.nlisted == 5 && lookups == 1);
    names_gone = 1;
    assert(!commands_only() && !qrtr.on && !qrtr.asked && qrtr.nlisted == 0);
    names_gone = 0;
    servers[MODEM_SERVER].port = port;

    /* More servers than the list holds, the modem's command server last: still found. */
    static struct qrtr_server many[QRTR_LISTED + 6];
    for (int i = 0; i < QRTR_LISTED + 5; i++) many[i] = (struct qrtr_server){ 64 + (uint32_t)i, 5, 20 + (uint32_t)i };
    many[QRTR_LISTED + 5] = (struct qrtr_server){ 1, MODEM_NODE, 0x7001 };
    more = many;
    more_n = QRTR_LISTED + 6;
    assert(qrtr_find() && qrtr.nlisted == QRTR_LISTED && qrtr.modem.sq_port == 0x7001 && qrtr.listed[QRTR_LISTED - 1].instance == 1);
    more_n = 0;
    lookups = 1;
    made = 2;

    /* libdiag left out, as on a phone without it: the helper runs with commands only. */
    setenv("EFIRA_DIAG_NO_LIBDIAG", "1", 1);
    assert(!modem_open() && !strcmp(logs_off, "libdiag.so left out (EFIRA_DIAG_NO_LIBDIAG)"));
    diag.health = (int (*)(int, struct dci_health *, int))abort;       /* a library call that must be cleared */
    assert(commands_only() && qrtr.on && !diag.health && !dci_send);
    /* Of the six servers listed, the modem's command server is picked: not a DSP's, not another modem channel. */
    assert(qrtr.nlisted == 6 && qrtr.found && qrtr.modem.sq_node == MODEM_NODE && qrtr.modem.sq_port == 0x7001);
    for (int i = 0; i < SOCKETS; i++) assert(!sockets[i].open);        /* the lookup socket is closed */
}

static void without_logs(void) {
    const char *stats = ask("{\"cmd\":\"stats\",\"sim\":1}");
    expect(stats, "{\"ok\":true,\"version\":\"" HELPER_VERSION "\",\"no_logs\":\"libdiag.so left out (EFIRA_DIAG_NO_LIBDIAG)\",\"retry\":true,\"md_mode\":\"external\",");
    expect(stats, "\"qrtr\":{\"found\":true,\"node\":0,\"port\":28673,\"instances\":[65,257,1,385,0,2],");
    assert(stats[strlen(stats) - 2] == '}' && !strstr(stats, "carriers"));
    expect(ask("{\"cmd\":\"raws\"}"), "\"no_logs\":\"libdiag.so left out");
    expect(ask("{\"cmd\":\"l3\",\"since\":0}"), "{\"ok\":true,\"msgs\":[]");
    expect(ask("{\"cmd\":\"combos\",\"since\":0}"), "\"dropped\":-1}");
    refuse(ask("{\"cmd\":\"subscribe\"}"));
    expect(ask("{\"cmd\":\"version\"}"), "{\"ok\":true,\"version\":\"" HELPER_VERSION "\"}");
    assert(subscribe_again() == 0);
}

/* ── The transport ──────────────────────────────────────────────────────────────────────────────────────────── */

static const char *MODE_FILE = "{\"cmd\":\"efs_read\",\"path\":\"/nv/item_files/mode\"}";

static void transport(void) {
    /* Answers framed both ways. */
    expect(ask(MODE_FILE), "\"how\":\"open\",\"hex\":\"0500\"}");
    assert(!qrtr.prefixed && qrtr.fd >= FIRST_FD);
    prefixed = 1;
    expect(ask(MODE_FILE), "\"how\":\"open\",\"hex\":\"0500\"}");
    expect(ask("{\"cmd\":\"stats\"}"), "\"prefixed\":true,\"len\":17,\"head\":\"08000d007e0108004b130300000000007e\"}");
    assert(qrtr.prefixed && qrtr.dropped == 0);
    expect(ask("{\"cmd\":\"modem_mode\",\"mode\":\"lpm\"}"), "{\"ok\":true}");
    assert(mode_set == 5);
    prefixed = 0;
    expect(ask("{\"cmd\":\"modem_mode\",\"mode\":\"online\"}"), "{\"ok\":true}");
    assert(mode_set == 4 && !qrtr.prefixed && made == 4 && lookups == 2);      /* one socket for everything so far */

    /* A DSP server's packet in the same socket, in the modem's framing and starting like the request: dropped. */
    long dropped = qrtr.dropped;
    other_first = 1;
    expect(ask(MODE_FILE), "\"how\":\"open\",\"hex\":\"0500\"}");
    assert(qrtr.dropped == dropped + 1);
    /* Incomplete frames are dropped too. */
    garbage_first = 1;
    expect(ask(MODE_FILE), "\"how\":\"open\",\"hex\":\"0500\"}");
    assert(qrtr.dropped == dropped + 3);
    /* So is a whole modem frame that cannot answer this command (a late answer to another). */
    stale_first = 1;
    expect(ask(MODE_FILE), "\"how\":\"open\",\"hex\":\"0500\"}");
    assert(qrtr.dropped == dropped + 6 && made == 4);

    /* Writing a locked item: the modem refuses with 0x42 followed by the request. */
    expect(ask("{\"cmd\":\"nv_write\",\"item\":10,\"hex\":\"0a0b\"}"), "{\"ok\":false,\"error\":\"refused\",\"code\":66}");

    /* A late answer: the modem stays silent for the 2 s the helper waits... */
    long long before = test_ms;
    int sockets_before = made, asked_before = lookups;
    silent = 1;
    expect(ask("{\"cmd\":\"nv_read\",\"item\":10}"), "{\"ok\":false,\"error\":\"no answer\"");
    assert(test_ms - before >= QRTR_ANSWER_MS && test_ms - before < QRTR_ANSWER_MS + 100 && held_n && qrtr.fd < 0 && !qrtr.found);
    /* ...and sends it with the next command. That one goes out on a new socket after a fresh lookup, so the late
     * answer hits the closed socket and the status read is the item's own (5: never set), not the mode's. */
    int lost = lost_on_the_way;
    expect(ask("{\"cmd\":\"modem_mode\",\"mode\":\"lpm\"}"), "{\"ok\":true}");
    assert(lost_on_the_way == lost + 1 && made == sockets_before + 2 && lookups == asked_before + 1 && qrtr.found);
    expect(ask("{\"cmd\":\"nv_read\",\"item\":10}"), "{\"ok\":true,\"status\":5,");

    /* A duplicate answer waits in the socket when the next command goes out and would pass for its answer (same
     * request, item written meanwhile). It is drained first. */
    twice = 1;
    expect(ask("{\"cmd\":\"nv_read\",\"item\":11}"), "{\"ok\":true,\"status\":5,");
    nv_set[0][1] = 1;
    nv[0][1][0] = 0x77;
    dropped = qrtr.dropped;
    expect(ask("{\"cmd\":\"nv_read\",\"item\":11}"), "{\"ok\":true,\"status\":0,\"hex\":\"77");
    assert(qrtr.dropped == dropped + 1);
    nv_set[0][1] = 0;
    nv[0][1][0] = 0;

    /* The modem restarts ("modem_restart") with its server on another port: the command sent to the old port gets
     * no answer, the next finds the new one. While the modem is away, commands fail at once. */
    expect(ask("{\"cmd\":\"modem_restart\"}"), "{\"ok\":true,\"offline\":\"290000\",\"crash\":\"134b2503000001\"}");
    assert(servers[MODEM_SERVER].port == 0x7101 && mode_set == 0);
    refuse(ask("{\"cmd\":\"modem_mode\",\"mode\":\"online\"}"));
    assert(!qrtr.found && qrtr.fd < 0);
    uint32_t port = servers[MODEM_SERVER].port;
    servers[MODEM_SERVER].port = 0;
    before = test_ms;
    refuse(ask("{\"cmd\":\"modem_mode\",\"mode\":\"online\"}"));
    assert(test_ms - before < 100);
    expect(ask("{\"cmd\":\"stats\"}"), "\"qrtr\":{\"found\":false,");
    servers[MODEM_SERVER].port = port;
    expect(ask("{\"cmd\":\"modem_mode\",\"mode\":\"online\"}"), "{\"ok\":true}");
    assert(qrtr.found && qrtr.modem.sq_port == 0x7101 && mode_set == 4);
}

int main(void) {
    frames();
    stage();
    starting();
    without_logs();
    transport();

    /* EFS, NV items by number, the alternate subsystem and raw packets: same results as through the DCI client. */
    long sent_before = qrtr.sent, answered_before = qrtr.answered;
    reading();
    prefixed = 2;
    writing();
    items_by_number();
    prefixed = 0;
    alternate_subsystem();
    no_reply();
    long_line();
    printf("scenes: %ld packets, %ld without an answer\n", qrtr.sent - sent_before, qrtr.sent - qrtr.answered - (sent_before - answered_before));
    assert(qrtr.sent - sent_before > 1000 && qrtr.sent - qrtr.answered - (sent_before - answered_before) < 20);

    /* The helper's exit closes the socket. */
    qrtr_lost();
    for (int i = 0; i < SOCKETS; i++) assert(!sockets[i].open);
    puts("qrtr_test: ok");
    return 0;
}
