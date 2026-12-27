/*
 * session_watch_test.c: the Shannon helper's session that went silent. The main loop runs against a made-up modem and app
 * in the test's own time: a session is asked for again for as long as nothing comes, however long the modem was away;
 * its answers to the helper alone are not data; "state" says how long it has been silent; an IMS message captured
 * meanwhile keeps the time it was captured at. Runs on the computer:
 *   cc -w -I android/modemd/test/host -o /tmp/session_watch_test android/modemd/test/session_watch_test.c && /tmp/session_watch_test
 */
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>
#ifndef SOCK_CLOEXEC
#define SOCK_CLOEXEC 0
#endif
#ifndef SO_PEERCRED
#define SO_PEERCRED 0
struct ucred { int pid, uid, gid; };
#endif

#define START 1800000000000LL
#define PORT 1001
#define SERVER 1002
#define APP 1003

static long long clock_ms;             /* time of the test, from 0 */
static long long away_from, away_to;   /* the modem is off the air: takes nothing, sends nothing */
static long long mute_from, mute_to;   /* the modem answers a start and sends nothing else */
static int session;                    /* the modem has a session open */
static int answers;                    /* start answers waiting to be read */
static int starts;                     /* starts the helper sent */
static long long next_item, app_next, end_at;
static int app_in;
static char reply[1 << 16];
static size_t reply_len;
static long long quiet_most, data_at;
static void turn(void);

static int within(long long from, long long to) { return clock_ms >= from && clock_ms < to; }
static int sends(void) { return session && !within(away_from, away_to) && !within(mute_from, mute_to); }

static int test_gettime(int which, struct timespec *t) {
    long long at = START + clock_ms;
    t->tv_sec = at / 1000;
    t->tv_nsec = at % 1000 * 1000000;
    return 0;
}
static int test_usleep(unsigned us) { clock_ms += us / 1000; return 0; }

static int test_poll(struct pollfd *p, nfds_t n, int ms) {
    turn();
    for (int waited = 0;; waited += 10) {
        int ready = 0;
        for (nfds_t i = 0; i < n; i++) {
            p[i].revents = 0;
            if (p[i].fd == PORT && (answers > 0 || (sends() && clock_ms >= next_item))) p[i].revents = POLLIN;
            if (p[i].fd == SERVER && !app_in) p[i].revents = POLLIN;
            if (p[i].fd == APP && clock_ms >= app_next) p[i].revents = POLLIN;
            if (p[i].revents) ready++;
        }
        if (ready || waited >= ms) return ready;
        clock_ms += 10;
    }
}

/* A packet of the modem's, its tick the time of the test (the modem started at 0). */
static int frame(uint8_t *f, int group, int command) {
    static const uint8_t body[2] = { 1, 2 };
    uint32_t tick = (uint32_t)((clock_ms + 1000) * 32768 / 1000);
    int total = 18, len1 = total - 2, len2 = len1 - 3;
    memset(f, 0, 18);
    f[0] = 0x7f; f[1] = len1; f[4] = len2;
    f[8] = 0xa1; f[9] = (uint8_t)((group ? 1 << 5 : 0) | group); f[10] = (uint8_t)command;
    f[11] = tick & 0xff; f[12] = (tick >> 8) & 0xff; f[13] = (tick >> 16) & 0xff; f[14] = tick >> 24;
    memcpy(f + 15, body, 2);
    f[17] = 0x7e;
    return total;
}

static ssize_t test_read(int fd, void *to, size_t room) {
    if (fd == PORT) {
        if (answers > 0) { answers--; return frame(to, 0x00, 0x01); }
        next_item = clock_ms + 100;
        data_at = clock_ms;
        return frame(to, 0x02, 0x10);
    }
    if (fd == APP) {
        static const char ask[] = "{\"cmd\":\"state\"}\n";
        app_next = clock_ms + 1000;
        reply_len = 0;
        memcpy(to, ask, sizeof ask - 1);
        return sizeof ask - 1;
    }
    return read(fd, to, room);
}

static ssize_t test_write(int fd, const void *from, size_t n) {
    const uint8_t *b = from;
    if (fd == PORT) {
        if (b[9] == 0 && b[10] == 0x00) starts++;
        if (within(away_from, away_to)) return n;             /* taken by the kernel, lost with the modem */
        if (b[9] == 0 && b[10] == 0x02) session = 0;
        if (b[9] == 0 && b[10] == 0x00) { session = 1; answers++; }
        return n;
    }
    if (fd == APP) {
        if (reply_len + n < sizeof reply) { memcpy(reply + reply_len, from, n); reply_len += n; reply[reply_len] = 0; }
        const char *quiet = strstr(reply, "\"quiet\":");
        if (quiet && atoll(quiet + 8) > quiet_most) quiet_most = atoll(quiet + 8);
        return n;
    }
    return write(fd, from, n);
}

static int test_open(const char *path, int flags, ...) { return strstr(path, "umts_dm0") ? PORT : -1; }
static int test_close(int fd) { return fd >= 1000 ? 0 : close(fd); }
static int test_accept(void) { app_in = 1; return APP; }
static int test_getsockopt(struct ucred *cr) { cr->uid = 10000; return 0; }

#define clock_gettime(which, t) test_gettime(0, t)
#define poll test_poll
#define usleep test_usleep
#define open test_open
#define read test_read
#define write test_write
#define close test_close
#define socket(a, b, c) SERVER
#define accept4(a, b, c, d) test_accept()
#define getsockopt(a, b, c, d, e) test_getsockopt(d)
#define stat(path, st) ((st)->st_mode = strstr(path, "umts_dm0") ? S_IFCHR : 0, 0)
#define bind(a, b, c) 0
#define listen(a, b) 0
#define main helper_main
#include "../efira-sdmd.c"
#undef main

static int failures;
static long long sip_at;

static void turn(void) {
    if (sip_at && clock_ms >= sip_at) {
        static const char sip[] = "REGISTER sip:ims.example SIP/2.0\r\n\r\n";
        sip_at = 0;
        sdm_on_sip(1, 1, (const uint8_t *)sip, sizeof sip - 1, 0);
        const Msg *m = &ring[(next_number - 1) % RING];
        long long told = clock_at + (int64_t)(int32_t)(m->tick - clock_tick) * 1000 / 32768;
        long long off = told - (START + clock_ms);
        if (off < -50 || off > 50) { failures++; printf("FAIL: a message captured in the silence is timed %lld ms off\n", off); }
    }
    /* The modem that was away has lost its session. */
    if (within(away_from, away_to)) session = 0;
    if (clock_ms >= end_at) quit = 1;
}

static void run(long long from, long long to, int mute, long long until, long long sip) {
    char *args[] = {"efira-sdmd", "-uid", "10000"};
    clock_ms = next_item = app_next = quiet_most = data_at = 0;
    session = answers = starts = app_in = quit = 0;
    clock_set = 0;
    away_from = mute ? 0 : from; away_to = mute ? 0 : to;
    mute_from = mute ? from : 0; mute_to = mute ? to : 0;
    end_at = until;
    sip_at = sip;
    helper_main(3, args);
}

static void check(int right, const char *what) {
    if (right) return;
    failures++;
    printf("FAIL: %s (data last at %lld ms, %d starts, quiet up to %lld ms)\n", what, data_at, starts, quiet_most);
}

int main(void) {
    setenv("EFIRA_SIP_CAP", "0", 1);
    run(0, 0, 0, 60000, 0);
    check(data_at > 59000 && starts <= 2, "a modem that sends is left alone");
    check(quiet_most < 1000, "a modem that sends is not silent");
    run(10000, 40000, 0, 120000, 0);
    check(data_at > 119000, "back after 30 s, the modem is read again");
    run(10000, 310000, 0, 400000, 0);
    check(data_at > 399000, "back after 5 min, the modem is read again");
    check(starts < 20, "a modem that is away is not asked all the time");
    run(10000, 100000, 1, 100000, 60000);
    check(quiet_most > 80000, "answers to the start alone are silence");
    printf(failures ? "%d failures\n" : "session watch: ok\n", failures);
    return failures != 0;
}
