/* Without root: Samsung's Silent log, read as it is written. Part of efira-sdmd.c (included before its answer()).
 *
 *   efira-sdmd -follow <folder>        run as the shell user; requests on stdin, answers on stdout
 *
 * The shell user reaches neither the DM port nor the vendor daemon (dmd) that holds it, but the phone's own logger, Silent
 * log (com.sec.modem.settings), has that daemon write the whole DM stream into <folder> (/sdcard/log/cp) or a run folder
 * inside it (newer builds use <folder>/<timestamp>), which the shell user may read: every item of every group, the metrics,
 * and the modem's text traces, nine tenths of it (Exynos 2200: 0.6 MB/s at rest, 3 MB/s in a connection). The logger is
 * started and stopped through its app's receiver. A shipped phone starts it only after Samsung's one-time code, entered once
 * in its own menu (the app does that), which leaves /efs/sec_efs/.otp_auth: until then a refused start leaves "log" "otp",
 * and {"cmd":"log_start"} tries again.
 *
 * The logger's app also starts logcat copies of the AP log: its process is killed as soon as the daemon writes, which ends
 * them and its notification; the daemon goes on. A guard process stops the logger and removes the files of the run when this
 * helper ends, however it ends. A recording that was going on before is joined: neither stopped nor removed.
 *
 * The daemon writes 2 MB at a time (every 3.2 s at rest, 0.7 s in a connection), whatever the time since the last write; the
 * last record of a write is some 40 ms old by then. inotify says when: FUSE passes the daemon's writes on; the watches cover
 * <folder> and its run folders. What was read is
 * given back to the file system at once (a hole in the file, FOLLOW_KEEP_HEAD kept), most of it before it ever reaches the
 * flash: the daemon begins a new file only after 100 MB, and keeps ten. Its files are read in the order they were last
 * written in: their names hold the local time, which goes back an hour in autumn. A record is a frame of the DM port behind
 * a header with the wall time the daemon read it at (ms since 1970, 48 bits): [u16 length][u16 0x7F39][u16 ms low]
 * [u32 ms high][u16 sequence][direction][group][command][u32 time][payload]. The helper's clock is the newest record's
 * time, standing still between two writes for FOLLOW_HOLD_MS; what "state" would have answered is kept for each step of the
 * log's time inside a write ({"cmd":"past"}, as efira-mtkd's). In "state" also: "now", the log's moment (wall ms); "log":
 * off, otp, starting, reading, stopped (by someone else) or failed ("why"), the last two of a start staying while it is
 * tried again; "joined"; "bytes" read and "rate" (B/s).
 * {"cmd":"state","unless":N} is answered without the items, "same" true, while "now" is still N; with "wait":ms the answer
 * is held back that long for the next write, and given as soon as it is read.
 */
#ifndef SILENT_LOG_H
#define SILENT_LOG_H

#define LOGGER_START_EXTRA "--es", "logFilter", "default"
#define LOGGER_APP_STAYS 0
#include "samsung_logger.h"

#define FOLLOW_STALE_MS 60000          /* a first record this much older than the next: a start answer kept from earlier */

static int follow_head = 0;            /* records of the current file read so far, up to 2 */

/* A capture of the logger's, not its header copy (.sbuff_header.sdm) nor its profile (sbuff_profile.sdm). */
static int capture_name(const char *name) {
    size_t n = strlen(name);
    return n > 4 && !strcmp(name + n - 4, ".sdm") && name[0] != '.' && strncmp(name, "sbuff_", 6);
}

/* Where the first of three records in a row starts in [b, b + n); −1 when none (efira-sdmread's). */
static long record_start(const uint8_t *b, long n) {
    for (long p = 0; p + 4 <= n; p++) {
        long at = p;
        int good = 0;
        while (good < 3 && at + 4 <= n) {
            int len = b[at] | b[at + 1] << 8;
            if (len < 17 || (b[at + 2] | b[at + 3] << 8) != 0x7f39) break;
            at += 2 + len;
            good++;
        }
        if (good >= 3) return p;
    }
    return -1;
}

/* ── Feeding the records ──────────────────────────────────────────────── */

/* The seconds inside a write: what "state" would have answered at each [past_step] ms of the log's time, while the app
 * asks for them. */
#define PAST_MOST 32
#define PAST_ASKED_MS 15000
#define PAST_GAP_MS 8000               /* a longer silence in the log is no seconds missed */
static char *past[PAST_MOST];
static int64_t past_next = 1, past_due = 0, past_asked = 0;
static int past_step = 1000;

static void state_json(Out *o, int64_t mono);

static void past_keep(int64_t at) {
    if (!past_asked || real_mono() - past_asked > PAST_ASKED_MS) { past_due = 0; return; }
    if (!past_due || at - past_due > PAST_GAP_MS) { past_due = at - at % past_step + past_step; return; }
    for (; at >= past_due; past_due += past_step) {
        Out o = {0};
        char tmp[64];
        state_json(&o, past_due);
        snprintf(tmp, sizeof tmp, ",\"number\":%lld}", (long long)past_next);
        out_str(&o, tmp);
        if (!o.p) continue;
        free(past[past_next % PAST_MOST]);
        past[past_next++ % PAST_MOST] = o.p;
    }
}

/* A first record of a file waits for the second: its time may be an earlier start's. */
static uint8_t held_frame[70000];
static int held_len = 0;
static int64_t held_wall = 0;

/* Records fed so far, and at the last "state" answered. */
static long follow_fed = 0, told_fed = -1;

static void feed(const uint8_t *frame, int n, int64_t wall) {
    if (wall < follow_newest) wall = follow_newest;   /* stamped before the last: the time stays where it is */
    past_keep(wall);
    follow_fed++;
    follow_newest = wall;
    int64_t real = real_mono(), pause = 2 * (real - follow_newest_real);
    if (follow_newest_real && pause > 1000) follow_hold = pause < FOLLOW_HOLD_MS ? FOLLOW_HOLD_MS : pause > FOLLOW_HOLD_MOST_MS ? FOLLOW_HOLD_MOST_MS : pause;
    follow_newest_real = real;
    sched_turn(wall);
    if (stream_level) {
        stream_stamp = wall;
        stream_keep(0x7f, frame[8] == 0xa1 ? frame[9] >> 5 : 0, frame, n);
        stream_stamp = 0;
    }
    packet(frame, n);
    if (frame[9] & 0x1f) item_at = wall;
}

/* One record (from its length field on) made the DM port's frame again, and fed. */
static void record(const uint8_t *r, int len) {
    static uint8_t frame[70000];
    const uint8_t *pkt = r + 2;
    int payload = len - 17;
    if (payload < 0 || payload + 16 > (int)sizeof frame) return;
    int64_t wall = (int64_t)((uint64_t)(pkt[4] | pkt[5] << 8 | pkt[6] << 16 | (uint64_t)pkt[7] << 24) << 16 | (pkt[2] | pkt[3] << 8));
    int len1 = payload + 14, len2 = payload + 11;
    frame[0] = 0x7f; frame[1] = len1 & 0xff; frame[2] = len1 >> 8; frame[3] = 0; frame[4] = len2 & 0xff; frame[5] = len2 >> 8;
    frame[6] = 0; frame[7] = 0;
    frame[8] = pkt[10]; frame[9] = pkt[11]; frame[10] = pkt[12];
    memcpy(frame + 11, pkt + 13, 4);
    memcpy(frame + 15, pkt + 17, (size_t)payload);
    frame[15 + payload] = 0x7e;
    int n = payload + 16;
    if (follow_head == 0) {
        memcpy(held_frame, frame, (size_t)n);
        held_len = n;
        held_wall = wall;
        follow_head = 1;
        return;
    }
    if (follow_head == 1) {
        follow_head = 2;
        if (held_len) feed(held_frame, held_len, wall - held_wall > FOLLOW_STALE_MS ? wall : held_wall);
        held_len = 0;
    }
    feed(frame, n, wall);
}

/* Takes the whole records of [b]; how many bytes that is. */
static size_t follow_parse(const uint8_t *b, size_t n) {
    size_t pos = 0;
    while (pos + 4 <= n) {
        int len = b[pos] | b[pos + 1] << 8;
        if (len < 17 || (b[pos + 2] | b[pos + 3] << 8) != 0x7f39) {
            /* A head before the first record, or a step lost: on to the next run of records. */
            long s = record_start(b + pos + 1, (long)(n - pos - 1));
            if (s < 0) { pos = n > 65536 ? n - 65536 : pos; break; }
            pos += (size_t)s + 1;
            continue;
        }
        if (n - pos < (size_t)len + 2) break;
        record(b + pos, len);
        pos += (size_t)len + 2;
    }
    return pos;
}

static void follow_fresh(void) {
    follow_head = 0;
    held_len = 0;
}

/* A recording joined: its first records, for the modem's start answer, then from shortly before its end. */
static void follow_joined(int64_t size) {
    follow_read(65536);
    follow_head = 2;
    follow_have = 0;
    follow_offset = lseek(follow_fd, size - FOLLOW_JOIN_TAIL, SEEK_SET);
}

/* ── The requests ─────────────────────────────────────────────────────── */

/* The ones that need the DM port. */
static int follow_refused(const char *line) {
    char cmd[32];
    return json_text(line, "cmd", cmd, sizeof cmd) && !strncmp(cmd, "menu_", 5);
}

/* A "state" with "wait": what it was asked with, and when it is answered whatever came. It waits for a record, not for the
 * log's time to move: that goes on by itself once the modem has been silent for a while. */
#define HELD_MOST_MS 2000
static int64_t held_unless = 0, held_until = 0;
static int held_phase = LOG_OFF;

static int follow_state(int fd, int64_t unless) {
    Out o = {0};
    char tmp[256];
    int64_t now = mono_ms();
    told_fed = follow_fed;
    if (unless && unless == now) {
        snprintf(tmp, sizeof tmp, "{\"ok\":true,\"same\":true,\"now\":%lld", (long long)now);
        out_str(&o, tmp);
    } else {
        state_json(&o, now);
    }
    snprintf(tmp, sizeof tmp, ",\"log\":\"%s\",\"joined\":%s,\"bytes\":%lld,\"rate\":%.0f,\"why\":", log_word(),
             log_joined ? "true" : "false", (long long)follow_bytes, follow_rate);
    out_str(&o, tmp);
    out_str(&o, "\"");
    for (const char *c = log_why; *c; c++) if (*c != '"' && *c != '\\') out_add(&o, c, 1);
    out_str(&o, "\"}\n");
    int r = o.p ? write_all(fd, o.p, o.len) : -1;
    free(o.p);
    return r;
}

/* The held back answer, once there is something to say or [now] is the end of the wait. */
static int follow_held(int fd, int now) {
    if (!held_unless || (!now && told_fed == follow_fed && held_phase == log_phase && real_mono() < held_until)) return 0;
    int64_t unless = held_unless;
    held_unless = 0;
    return follow_state(fd, unless);
}

static int follow_answer(int fd, const char *line) {
    char tmp[256];
    if (follow_refused(line)) {
        static const char no[] = "{\"ok\":false,\"error\":\"not without root\"}\n";
        return write_all(fd, no, sizeof no - 1);
    }
    if (strstr(line, "\"cmd\":\"log_start\"")) {
        log_again();
        snprintf(tmp, sizeof tmp, "{\"ok\":true,\"log\":\"%s\"}\n", LOG_WORDS[log_phase]);
        return write_all(fd, tmp, strlen(tmp));
    }
    if (strstr(line, "\"cmd\":\"past\"")) {
        int64_t since = json_number(line, "since", 0);
        long step = json_number(line, "step", 1000);
        past_step = step < 250 ? 250 : step > 10000 ? 10000 : (int)step;
        past_asked = real_mono();
        Out o = {0};
        out_str(&o, "{\"ok\":true,\"past\":[");
        int any = 0;
        for (int64_t n = past_next > PAST_MOST ? past_next - PAST_MOST : 1; n < past_next; n++) {
            if (n <= since || !past[n % PAST_MOST]) continue;
            if (any++) out_str(&o, ",");
            out_str(&o, past[n % PAST_MOST]);
        }
        snprintf(tmp, sizeof tmp, "],\"last\":%lld}\n", (long long)(past_next - 1));
        out_str(&o, tmp);
        int r = o.p ? write_all(fd, o.p, o.len) : -1;
        free(o.p);
        return r;
    }
    if (strstr(line, "\"state\"")) {
        int64_t unless = json_number(line, "unless", 0);
        long wait = json_number(line, "wait", 0);
        if (unless && wait > 0 && told_fed == follow_fed) {
            held_unless = unless;
            held_phase = log_phase;
            held_until = real_mono() + (wait > HELD_MOST_MS ? HELD_MOST_MS : wait);
            return 0;
        }
        return follow_state(fd, unless);
    }
    return answer(fd, line);
}

static int follow_main(void) {
    /* Whatever a child prints must not get among the answers. */
    int in = fcntl(0, F_DUPFD_CLOEXEC, 3), out = fcntl(1, F_DUPFD_CLOEXEC, 3), null = open("/dev/null", O_RDWR | O_CLOEXEC);
    if (in < 0 || out < 0 || null < 0) return 3;
    dup2(null, 0);
    dup2(null, 1);
    dup2(null, 2);
    follow_buf = malloc(FOLLOW_BUF);
    if (!follow_buf) return 3;
    snprintf(follow_root, sizeof follow_root, "%s", follow_dir);
    char *slash = strrchr(follow_root, '/');
    if (slash && slash != follow_root) *slash = 0;
    struct stat st;
    log_folder_was = stat(follow_root, &st) == 0;
    log_joined = logger_records();
    follow_since = time(NULL);
#ifdef __linux__
    follow_events = inotify_init1(IN_CLOEXEC | IN_NONBLOCK);
#endif
    if (!log_joined) start_guard(follow_since);
    log_start();
    static char line[4096];
    int len = 0, over = 0;
    int64_t last_request = real_mono();
    int more = 0;
    while (!quit) {
        struct pollfd pf[2] = {{in, POLLIN, 0}, {follow_events, POLLIN, 0}};   /* poll() passes over a negative one */
        int wait = more ? 0 : log_phase != LOG_READING ? 200 : follow_watching() ? FOLLOW_WAKE_MS : 50;
        if (held_unless) {
            int64_t left = held_until - real_mono();
            wait = left < 0 ? 0 : left < wait ? (int)left : wait;
        }
        int ready = poll(pf, 2, wait);
        if (ready < 0 && errno != EINTR) break;
        if (ready > 0 && pf[1].revents) follow_events_read();
        more = log_turn();
        sched_turn(mono_ms());
        if (stream_level && real_mono() - stream_asked > STREAM_IDLE_MS) stream_set(0);
        if (real_mono() - last_request > IDLE_MS) break;
        if (!more && follow_held(out, 0) < 0) break;
        if (ready <= 0 || !pf[0].revents) continue;
        char buf[4096];
        ssize_t got = read(in, buf, sizeof buf);
        if (got <= 0) break;   /* the app is gone */
        int failed = 0;
        for (ssize_t j = 0; j < got && !failed; j++) {
            if (buf[j] != '\n') {
                if (len < (int)sizeof line - 1) line[len++] = buf[j]; else over = 1;
                continue;
            }
            line[len] = 0;
            last_request = real_mono();
            if (follow_held(out, 1) < 0) { failed = 1; break; }
            static const char too_long[] = "{\"ok\":false,\"error\":\"request too long\"}\n";
            failed = (over ? write_all(out, too_long, sizeof too_long - 1) : follow_answer(out, line)) < 0;
            len = 0;
            over = 0;
        }
        if (failed) break;
    }
    follow_close();
    return 0;   /* the guard sees the pipe close and stops the logger */
}

#endif
