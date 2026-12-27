/* Samsung's own modem logger (com.sec.modem.settings, «Silent log») as the shell user: started and stopped through its app's
 * receiver, its files found, watched, read as they grow and given back. Shared by the helpers that read what it writes:
 * efira-sdmd.c (an Exynos modem: silent_log.h) and efira-qlogd.c (a Qualcomm one). The includer gives, before or after:
 *   LOGGER_START_EXTRA    the extras of the start broadcast ("--es", name, value, …)
 *   LOGGER_APP_STAYS 1    the logger's app may not be ended while it records (the recorder is its child)
 *   capture_name()        whether a file name is a capture's
 *   follow_parse()        takes what it can of the bytes read so far, and says how many
 *   follow_fresh()        a file is done with, or another begins
 *   follow_joined()       where to go on in a recording joined midway
 *   real_mono()           the phone's own uptime clock, ms
 *   LOGGER_PROCESS        optional: how the recorder's command line begins, to tell a recording from a property left behind
 *
 * A shipped phone starts the logger only after Samsung's one-time code, entered once in its own menu (the app does that),
 * which leaves /efs/sec_efs/.otp_auth: until then a refused start leaves the state "otp", and log_again() tries again. A
 * guard process stops the logger and removes the files of the run when the helper ends, however it ends. A recording that
 * was going on before is joined: neither stopped nor removed. inotify says when a file grows: FUSE passes the writes on;
 * what was read is given back to the file system at once (a hole in the file, FOLLOW_KEEP_HEAD kept).
 */
#ifndef SAMSUNG_LOGGER_H
#define SAMSUNG_LOGGER_H

#include <strings.h>
#include <sys/wait.h>
#ifdef __linux__
#include <linux/falloc.h>
#include <sys/inotify.h>
#endif

#define LOGGER_APP "com.sec.modem.settings"
#define LOGGER_RECEIVER LOGGER_APP "/.cplogging.SilentLogReceiver"
#define LOGGER_SERVICE LOGGER_APP "/.cplogging.SilentLogService"
#define LOGGER_ACTION LOGGER_APP ".cplogging.SilentLog.SILENT_LOG_"
#define LOGGER_PROP "dev.silentlog.on"
#define LOGGER_OTP "/efs/sec_efs/.otp_auth"
#ifndef LOGGER_AM                      /* the test has its own */
#define LOGGER_AM "/system/bin/am"
#endif
#ifndef LOGGER_LOGCAT
#define LOGGER_LOGCAT "/system/bin/logcat"
#endif
#ifndef LOGGER_PROC
#define LOGGER_PROC "/proc"
#endif
#ifndef FOLLOW_START_MS
#define FOLLOW_START_MS 10000          /* the logger's property is On this soon after the broadcast */
#define FOLLOW_AGAIN_MS 10000          /* a logger that stopped or did not start is asked again no sooner */
#endif
#ifndef FOLLOW_AM_MS
#define FOLLOW_AM_MS 8000              /* a stuck `am` is killed this long after it starts */
#endif
#ifndef FOLLOW_OFF_MS
#define FOLLOW_OFF_MS 25000            /* the property is cleared this soon after a stop: a stop right after a start waits up to 10 s */
#endif
#define FOLLOW_GONE_MS 10000           /* nothing read for this long: whether the recorder still runs is looked at */
#define FOLLOW_JOIN_TAIL (4 << 20)     /* a recording joined is read from this far before its end */
#define FOLLOW_TURN_BYTES (4 << 20)    /* read at most this much between two looks at the requests: a write is read whole */
#define FOLLOW_LOOK_MS 300             /* the folder is listed again this often without inotify */
#define FOLLOW_POLL_MS 100             /* ... or this often where inotify is not available at all */
#define FOLLOW_SURE_MS 3000            /* ... and with it, in case an event was lost */
#define FOLLOW_WAKE_MS 500             /* with inotify: a turn at least this often, for the logger's property */
#define FOLLOW_KEEP_HEAD 65536         /* never given back: the head and the modem's start answer, for one who joins */

/* What the logger is doing, as "log" says it. */
enum { LOG_OFF, LOG_OTP, LOG_STARTING, LOG_READING, LOG_STOPPED, LOG_FAILED };
static const char *const LOG_WORDS[] = {"off", "otp", "starting", "reading", "stopped", "failed"};
static int log_phase = LOG_OFF;
static int log_outcome = LOG_STARTING; /* how the last start ended (LOG_OTP, LOG_FAILED): said while the next is on its way */
static char log_why[160] = "";
static char log_last[100] = "";        /* the last line the logger wrote about the start */
static int log_debug_skip;             /* it refused the start because the debug level is LOW */
static int log_joined = 0;             /* it was recording before this helper: not stopped, nothing removed */
static int64_t log_asked = 0;          /* real ms of the last start broadcast; 0: none */
static int64_t log_otp_checked = 0;    /* real ms of the last look at the logger's log for a refused start */
static int64_t log_sent = 0;           /* wall ms just before the start broadcast: the logger's lines from then on count */
static int log_otp_absent = 1;         /* the authorisation file was not there on the last look */
static int log_folder_was = 0;         /* /sdcard/log was there before the first start */
static int64_t follow_bytes = 0, rate_at = 0, rate_bytes = 0;
static double follow_rate = 0;
static int64_t gone_bytes = 0, gone_at = 0;   /* what was read when something last was, and when */

static int prop_on(const char *name) {
    char v[PROP_VALUE_MAX] = "";
    __system_property_get(name, v);
    return !strcasecmp(v, "On");
}

/* Runs `am` with [args], output dropped, and waits for it (it takes up to two seconds; a stuck command is killed at
 * FOLLOW_AM_MS). */
static int run_am(char *const args[]) {
    pid_t pid = fork();
    if (pid == 0) {
        int null = open("/dev/null", O_RDWR);
        dup2(null, 0);
        dup2(null, 1);
        dup2(null, 2);
        execv(LOGGER_AM, args);
        _exit(127);
    }
    int status = -1;
    for (int waited = 0; pid > 0; ) {
        pid_t ended = waitpid(pid, &status, WNOHANG);
        if (ended == pid) return WIFEXITED(status) ? WEXITSTATUS(status) : -1;
        if (ended < 0 && errno != EINTR) return -1;
        if (waited >= FOLLOW_AM_MS) {
            kill(pid, SIGKILL);
            waitpid(pid, &status, 0);
            return -1;
        }
        int step = 10;
        usleep(step * 1000);
        waited += step;
    }
    return -1;
}

static void logger_broadcast(const char *what) {
    char action[96];
    snprintf(action, sizeof action, "%s%s", LOGGER_ACTION, what);
    char *start[] = {"am", "broadcast", "--receiver-foreground", "--include-stopped-packages", "--user", "0", "-n", LOGGER_RECEIVER, "-a", action, LOGGER_START_EXTRA, NULL};
    char *stop[] = {"am", "broadcast", "--receiver-foreground", "--include-stopped-packages", "--user", "0", "-n", LOGGER_RECEIVER, "-a", action, NULL};
    run_am(!strcmp(what, "START") ? start : stop);
}

/* The logger's app ended between a stop and the end of its recorder leaves the property on for good: it then takes neither
 * a start nor a stop. Its "save" has no such check, and stops what there is. */
static void logger_clear(void) {
    char *save[] = {"am", "broadcast", "--receiver-foreground", "--include-stopped-packages", "--user", "0", "-n", LOGGER_RECEIVER, "-a", LOGGER_APP ".cplogging.SAVE_SILENT_LOG", NULL};
    run_am(save);
}

/* The property is on, and there is no recorder: known only where the processes of others can be seen. */
static int logger_gone(void) {
#ifdef LOGGER_PROCESS
    char line[64];
    int seen = 0;
    DIR *d = opendir(LOGGER_PROC);
    if (!d) return 0;
    for (struct dirent *e; (e = readdir(d)); ) {
        if (e->d_name[0] < '0' || e->d_name[0] > '9') continue;
        char path[300];
        snprintf(path, sizeof path, LOGGER_PROC "/%s/cmdline", e->d_name);
        int fd = open(path, O_RDONLY | O_CLOEXEC);
        if (fd < 0) continue;
        ssize_t n = read(fd, line, sizeof line - 1);
        close(fd);
        if (n <= 0) continue;
        line[n] = 0;
        if (!strcmp(e->d_name, "1")) seen = 1;
        if (strstr(line, LOGGER_PROCESS)) { closedir(d); return 0; }
    }
    closedir(d);
    return seen;
#else
    return 0;
#endif
}

/* Whether someone else's recording is on: a property left behind is cleared first. */
static int logger_records(void) {
    if (!prop_on(LOGGER_PROP)) return 0;
    if (!logger_gone()) return 1;
    logger_clear();
    for (int64_t until = real_mono() + FOLLOW_START_MS; prop_on(LOGGER_PROP) && real_mono() < until; ) usleep(200 * 1000);
    return prop_on(LOGGER_PROP);
}

/* Ends the logger's app process (not force-stop: it shares the system uid), and with it its logcat children and
 * notification. Background kill only: its service is stopped first, which ends its foreground state. */
static void logger_app_end(void) {
    char *stop[] = {"am", "stopservice", "--user", "0", "-n", LOGGER_SERVICE, NULL};
    char *kill_it[] = {"am", "kill", "--user", "0", LOGGER_APP, NULL};
    run_am(stop);
    usleep(300 * 1000);
    run_am(kill_it);
}

/* The authorisation file is not there: a start will be refused on a phone that asks for the code. */
static int otp_absent(void) {
    return access(LOGGER_OTP, F_OK) != 0;
}

/* This build asks for the code (com.sec.modem.settings reads the same property), and there is none: known for sure only
 * where the shell user may look. */
static int code_missing(void) {
    char v[PROP_VALUE_MAX] = "";
    __system_property_get("ro.boot.em.status", v);
    if (strcmp(v, "0x0") && strcmp(v, "0x2")) return 0;
    return access(LOGGER_OTP, F_OK) != 0 && errno == ENOENT;
}

/* Whether the logger has refused the start for want of the code (current and earlier builds); its last line to [log_last].
 * Read by time: a count of lines (-t) is taken before the tags are looked at, and other apps write hundreds a second. */
static int logger_refused(void) {
    char cmd[300];
    snprintf(cmd, sizeof cmd, "%s -d -b main -v raw -T %lld.%03d -s SilentLogReceiver:V SilentLogService:V SilentLog:V 2>/dev/null",
             LOGGER_LOGCAT, (long long)(log_sent / 1000), (int)(log_sent % 1000));
    FILE *f = popen(cmd, "r");
    if (!f) return 0;
    char line[512];
    int refused = 0;
    while (fgets(line, sizeof line, f)) {
        if (!strncmp(line, "-----", 5)) continue;   /* "beginning of main" */
        for (char *c = line; *c; c++) if ((unsigned char)*c < ' ') *c = c[1] ? ' ' : 0;
        if (!line[0]) continue;
        if (strstr(line, "FAIL OTP") || strstr(line, "commercial version and no Authentication")) refused = 1;
        if (strstr(line, "SILENTLOG SKIPPED by DEBUG LEVEL")) log_debug_skip = 1;
        snprintf(log_last, sizeof log_last, "%s", line);
    }
    pclose(f);
    return refused;
}

/* ── The files ────────────────────────────────────────────────────────── */

static char follow_root[200] = "";     /* the folder above <folder>: /sdcard/log */
static time_t follow_since = 0;        /* wall s this helper began: older captures are a run before's, not read */
static char follow_file[400] = "";     /* the capture being read */
static char follow_before[400] = "";   /* the one read before it */
static int64_t follow_written = 0;     /* ns since 1970 of the logger's last write to it, as far as it is read */
static int follow_fd = -1;
static int follow_kind = 0;            /* the kind of capture being read, as CAPTURE_KIND says */
static int64_t follow_offset = 0;
static int64_t follow_looked = 0;
static uint8_t *follow_buf;
static size_t follow_have = 0;
static int64_t follow_freed = 0;       /* the file is given back up to here */
static int follow_free_fd = -1;        /* the file open for writing, for that; -1: not given back */
static int follow_events = -1;         /* inotify, or -1 */
#define FOLLOW_WATCHES 32
static int follow_watch[FOLLOW_WATCHES];
static char follow_watch_path[FOLLOW_WATCHES][400];
static int follow_wcount = 0;          /* its watches: the folder and the run folders in it */
static int follow_woken = 0;           /* a file came or went: the folder is to be listed */
#define FOLLOW_BUF (1 << 21)

#ifndef CAPTURE_KIND
#define CAPTURE_KIND(name) (capture_name(name) ? 1 : 0)
static int capture_name(const char *name);
#endif
#define CAPTURE_RANKS 4
struct capture_find {
    int64_t at[CAPTURE_RANKS];
    char path[CAPTURE_RANKS][400];
};
static size_t follow_parse(const uint8_t *bytes, size_t n);
static void follow_fresh(void);
static void follow_joined(int64_t size);

#ifdef __APPLE__
#define WRITTEN_NS(st) ((int64_t)(st).st_mtimespec.tv_sec * 1000000000LL + (st).st_mtimespec.tv_nsec)
#else
#define WRITTEN_NS(st) ((int64_t)(st).st_mtim.tv_sec * 1000000000LL + (st).st_mtim.tv_nsec)
#endif

/* A capture anywhere under the logger's folder: old builds write it there, newer ones in a stamped run folder.
 * The kind with the highest number wins (QDSS over QMDL2 over QMDL); within the kind being read the next file after
 * the last write is taken, and otherwise the newest. */
static void capture_scan(const char *dir, int depth, struct capture_find *found) {
    DIR *d = opendir(dir);
    if (!d) return;
    for (struct dirent *e; (e = readdir(d)); ) {
        if (!strcmp(e->d_name, ".") || !strcmp(e->d_name, "..")) continue;
        char path[512];
        snprintf(path, sizeof path, "%s/%s", dir, e->d_name);
        int kind = CAPTURE_KIND(e->d_name);
        if (kind > 0 && kind < CAPTURE_RANKS) {
            struct stat st;
            if (stat(path, &st) || (!log_joined && st.st_mtime < follow_since - 2)) continue;
            int64_t at = WRITTEN_NS(st);
            if (follow_fd >= 0 && (at < follow_written || !strcmp(path, follow_file) || !strcmp(path, follow_before))) continue;
            char *have = found->path[kind];
            if (!have[0]) {
                found->at[kind] = at;
                snprintf(have, 400, "%s", path);
            } else if (follow_fd >= 0 && kind == follow_kind) {
                /* the next rotated file, in order */
                if (at < found->at[kind] || (at == found->at[kind] && strcmp(path, have) < 0)) {
                    found->at[kind] = at;
                    snprintf(have, 400, "%s", path);
                }
            } else if (at > found->at[kind] || (at == found->at[kind] && strcmp(path, have) > 0)) {
                found->at[kind] = at;
                snprintf(have, 400, "%s", path);
            }
        } else if (depth < 4 && e->d_name[0] != '.') {
            struct stat st;
            if (!lstat(path, &st) && S_ISDIR(st.st_mode)) capture_scan(path, depth + 1, found);
        }
    }
    closedir(d);
}

/* The capture to read into [out] of [kind], 0 without one: the next of the kind being read, a higher kind when one
 * appeared meanwhile, else the newest of the highest kind. */
static int next_capture(char *out, size_t size, int *kind) {
    struct capture_find found;
    memset(&found, 0, sizeof found);
    capture_scan(follow_dir, 0, &found);
    int pick = 0;
    if (follow_fd >= 0) {
        for (int k = CAPTURE_RANKS - 1; k >= follow_kind; k--) if (found.path[k][0]) { pick = k; break; }
    } else {
        for (int k = CAPTURE_RANKS - 1; k >= 1; k--) if (found.path[k][0]) { pick = k; break; }
    }
    if (!pick) return 0;
    snprintf(out, size, "%s", found.path[pick]);
    if (kind) *kind = pick;
    return 1;
}

/* The events of the folder: a write to the capture ends the wait, a file come or gone has the folder listed. */
static int follow_watching(void) {
    for (int i = 0; i < follow_wcount; i++) if (follow_watch[i] >= 0) return 1;
    return 0;
}

static void follow_watch_drop(int wd) {
    for (int i = 0; i < follow_wcount; i++) {
        if (follow_watch[i] != wd) continue;
        for (int j = i + 1; j < follow_wcount; j++) {
            follow_watch[j - 1] = follow_watch[j];
            snprintf(follow_watch_path[j - 1], sizeof follow_watch_path[j - 1], "%s", follow_watch_path[j]);
        }
        follow_wcount--;
        return;
    }
}

static void follow_watch_add(const char *path) {
#ifdef __linux__
    if (follow_events < 0 || follow_wcount >= FOLLOW_WATCHES) return;
    for (int i = 0; i < follow_wcount; i++) if (!strcmp(follow_watch_path[i], path)) return;
    int wd = inotify_add_watch(follow_events, path, IN_MODIFY | IN_CREATE | IN_MOVED_TO | IN_DELETE_SELF | IN_MOVE_SELF | IN_ONLYDIR);
    if (wd < 0) return;
    follow_watch[follow_wcount] = wd;
    snprintf(follow_watch_path[follow_wcount], sizeof follow_watch_path[follow_wcount], "%s", path);
    follow_wcount++;
    follow_woken = 1;   /* a file made before it was watched */
#else
    (void)path;
#endif
}

static void follow_watch_folder(void) {
#ifdef __linux__
    if (follow_events < 0) return;
    follow_watch_add(follow_dir);
    DIR *d = opendir(follow_dir);
    if (!d) return;
    for (struct dirent *e; (e = readdir(d)); ) {
        if (!strcmp(e->d_name, ".") || !strcmp(e->d_name, "..") || e->d_name[0] == '.') continue;
        char path[400];
        snprintf(path, sizeof path, "%s/%s", follow_dir, e->d_name);
        struct stat st;
        if (!lstat(path, &st) && S_ISDIR(st.st_mode)) follow_watch_add(path);
    }
    closedir(d);
#endif
}

static void follow_events_read(void) {
#ifdef __linux__
    char buf[4096] __attribute__((aligned(8)));
    for (ssize_t n; (n = read(follow_events, buf, sizeof buf)) > 0; ) {
        for (char *p = buf; p < buf + n; p += sizeof(struct inotify_event) + ((struct inotify_event *)p)->len) {
            struct inotify_event *e = (struct inotify_event *)p;
            if (e->mask & (IN_CREATE | IN_MOVED_TO | IN_Q_OVERFLOW)) follow_woken = 1;
            if (e->mask & (IN_DELETE_SELF | IN_MOVE_SELF | IN_IGNORED)) {
                if (!(e->mask & IN_IGNORED)) inotify_rm_watch(follow_events, e->wd);
                follow_watch_drop(e->wd);
            }
        }
    }
#endif
}

/* Gives what was read of the file back to the file system (which counts as a write to it). */
static void follow_free(void) {
#ifdef __linux__
    if (follow_free_fd < 0) return;
    int64_t upto = (follow_offset - (int64_t)follow_have) & ~4095LL;
    if (upto <= follow_freed) return;
    if (fallocate(follow_free_fd, FALLOC_FL_PUNCH_HOLE | FALLOC_FL_KEEP_SIZE, follow_freed, upto - follow_freed)) {
        close(follow_free_fd);             /* not on this file system */
        follow_free_fd = -1;
    }
    follow_freed = upto;
#endif
}

/* Reads what the file has gained, up to [most] bytes; the bytes read. */
static int64_t follow_read(int64_t most) {
    int64_t read_now = 0;
    while (follow_fd >= 0 && read_now < most) {
        size_t room = FOLLOW_BUF - follow_have;
        if ((int64_t)room > most - read_now) room = (size_t)(most - read_now);
        ssize_t got = read(follow_fd, follow_buf + follow_have, room);
        if (got < 0 && errno == EINTR) continue;
        if (got <= 0) break;
        follow_have += (size_t)got;
        follow_offset += got;
        read_now += got;
        size_t pos = follow_parse(follow_buf, follow_have);
        memmove(follow_buf, follow_buf + pos, follow_have - pos);
        follow_have -= pos;
        if (follow_have == FOLLOW_BUF) follow_have = 0;   /* nothing but garbage */
    }
    follow_bytes += read_now;
    struct stat st;
    if (read_now && !fstat(follow_fd, &st)) follow_written = WRITTEN_NS(st);
    if (read_now) follow_free();
    return read_now;
}

static void follow_close(void) {
    if (follow_fd >= 0) close(follow_fd);
    if (follow_free_fd >= 0) close(follow_free_fd);
    follow_fd = follow_free_fd = -1;
    follow_have = 0;
    follow_fresh();
}

/* Starts on [path]: from the beginning, or (a recording joined) its first records, for the modem's start answer, then from
 * shortly before its end. */
static void follow_open(const char *path, int kind, int tail) {
    follow_close();
    follow_fd = open(path, O_RDONLY | O_CLOEXEC);
    follow_kind = kind;
    snprintf(follow_before, sizeof follow_before, "%s", follow_file);
    snprintf(follow_file, sizeof follow_file, "%s", path);
    follow_written = 0;
    follow_offset = 0;
    follow_freed = FOLLOW_KEEP_HEAD;
    if (follow_fd < 0) return;
    if (!log_joined) follow_free_fd = open(path, O_WRONLY | O_CLOEXEC);
    struct stat st;
    if (tail && !fstat(follow_fd, &st) && st.st_size > FOLLOW_JOIN_TAIL * 2) {
        follow_joined(st.st_size);
    }
}

/* Goes on to the next capture: the daemon begins one at its size limit. The one before is read to its end and removed,
 * unless the recording was someone else's. */
static void follow_look(void) {
    int64_t now = real_mono();
    follow_watch_folder();
    if (!follow_woken && now - follow_looked < (!follow_watching() ? FOLLOW_POLL_MS : follow_fd >= 0 ? FOLLOW_SURE_MS : FOLLOW_LOOK_MS)) return;
    follow_looked = now;
    follow_woken = 0;
    char path[400];
    int kind = 0;
    if (!next_capture(path, sizeof path, &kind)) return;
    int first = follow_fd < 0, was = follow_kind;
    if (!first) {
        follow_read(INT64_MAX);
        if (!log_joined && kind == was) unlink(follow_file);
        follow_woken = 1;                  /* there may be one more after it */
    }
    follow_open(path, kind, first && log_joined);
}

/* ── The logger ───────────────────────────────────────────────────────── */

/* Removes what the logger wrote in this run: everything under the logger's folder when it was not there before; else the
 * files made after [since] (wall s). */
static void remove_run(int folder_was, time_t since);

static void guard_tell(char what);
enum { GUARD_NOTHING, GUARD_STOP };

static void log_start(void) {
    if (prop_on(LOGGER_PROP)) {
        log_phase = LOG_READING;
        return;
    }
    struct timespec wall;
    clock_gettime(CLOCK_REALTIME, &wall);
    log_sent = (int64_t)wall.tv_sec * 1000 + wall.tv_nsec / 1000000;
    log_last[0] = 0;
    log_debug_skip = 0;
    log_phase = LOG_STARTING;
    log_asked = real_mono();
    log_otp_checked = 0;
    guard_tell(GUARD_STOP);
    logger_broadcast("START");
}

/* One turn of the logger's state; the files are read in LOG_READING. Whether more of them waits to be read. */
static int log_turn(void) {
    int more = 0;
    int64_t now = real_mono();
    int on = prop_on(LOGGER_PROP);
    switch (log_phase) {
    case LOG_STARTING:
        if (on) {
            /* The daemon writes: the app's process and its AP logcat copies may go. */
            if (!LOGGER_APP_STAYS) logger_app_end();
            log_phase = LOG_READING;
        } else {
            if (now - log_asked >= 800 && (!log_otp_checked || now - log_otp_checked >= 700)) {
                log_otp_checked = now;
                if (logger_refused()) log_phase = LOG_OTP;
                else if (log_debug_skip) {
                    log_phase = LOG_FAILED;
                    log_asked = INT64_MAX / 2;   /* only a reboot can change the debug level: no repeated starts */
                    snprintf(log_why, sizeof log_why, "set Debug Level to MID in Samsung's service menu (*#9900#), then reboot");
                }
            }
            if (log_phase == LOG_STARTING && now - log_asked > FOLLOW_START_MS) {
                log_phase = code_missing() ? LOG_OTP : LOG_FAILED;
                log_asked = now;
                snprintf(log_why, sizeof log_why, log_last[0] ? "the logger did not start (%s)" : "the logger did not answer", log_last);
            }
            if (log_phase != LOG_STARTING) log_outcome = log_phase;
        }
        break;
    case LOG_READING:
        if (!on) {
            log_phase = LOG_STOPPED;
            log_asked = now;
        } else if (follow_bytes != gone_bytes) {
            gone_bytes = follow_bytes;
            gone_at = now;
        } else if (now - gone_at > FOLLOW_GONE_MS) {
            gone_at = now;
            if (logger_gone()) logger_clear();
        }
        break;
    case LOG_STOPPED:
    case LOG_FAILED:
        if (!log_joined && now - log_asked > FOLLOW_AGAIN_MS) log_start();
        break;
    case LOG_OTP: {
        int absent = otp_absent();
        if (on) {
            logger_app_end();
            log_phase = LOG_READING;
        } else {
            if (!absent && log_otp_absent) log_asked = 0;   /* the file just came: try without waiting */
            if (!absent && now - log_asked > FOLLOW_AGAIN_MS) log_start();
        }
        log_otp_absent = absent;
        break;
    }
    }
    if (log_phase == LOG_READING) {
        log_outcome = LOG_STARTING;
        log_why[0] = 0;
    }
    if (log_phase == LOG_READING || (log_phase == LOG_STOPPED && follow_fd >= 0)) {
        follow_look();
        more = follow_read(FOLLOW_TURN_BYTES) >= FOLLOW_TURN_BYTES || (follow_woken && follow_fd >= 0);
    }
    if (now - rate_at >= 5000) {
        follow_rate = rate_at ? (double)(follow_bytes - rate_bytes) * 1000.0 / (double)(now - rate_at) : 0;
        rate_at = now;
        rate_bytes = follow_bytes;
    }
    return more;
}

/* Stops the logger once this helper is gone, however it went (the app killed, Shizuku stopped): it would write on by
 * itself, megabytes a second. A process of its own, told over a pipe whether there is anything to stop. */
static int guard_fd = -1;

static void start_guard(time_t since) {
    int ends[2];
    if (pipe(ends) != 0) return;
    fcntl(ends[0], F_SETFD, FD_CLOEXEC);
    fcntl(ends[1], F_SETFD, FD_CLOEXEC);
    if (fork() == 0) {
        setsid();
        for (int fd = 3; fd < 256; fd++) if (fd != ends[0]) close(fd);
        signal(SIGTERM, SIG_IGN);
        signal(SIGINT, SIG_IGN);
        signal(SIGHUP, SIG_IGN);
        signal(SIGCHLD, SIG_DFL);
        char last = GUARD_NOTHING, c;
        int64_t told = 0;
        for (;;) {
            ssize_t got = read(ends[0], &c, 1);
            if (got == 1) { last = c; told = real_mono(); }
            else if (got == 0 || errno != EINTR) break;
        }
        if (last == GUARD_STOP) {
            /* A start still on its way would come after a stop: it is waited for. The receiver ignores a stop while the
             * logger is off (after seven seconds of looking). */
            while (!prop_on(LOGGER_PROP) && real_mono() - told < FOLLOW_START_MS) usleep(200 * 1000);
            if (prop_on(LOGGER_PROP)) logger_broadcast("STOP");
            int64_t until = real_mono() + FOLLOW_OFF_MS;
            while (prop_on(LOGGER_PROP) && real_mono() < until) usleep(200 * 1000);
            usleep(300 * 1000);
            if (!prop_on(LOGGER_PROP)) logger_app_end();   /* it clears the property: not before that */
            remove_run(log_folder_was, since);
        }
        _exit(0);
    }
    close(ends[0]);
    guard_fd = ends[1];
}

static void guard_tell(char what) { if (guard_fd >= 0 && write(guard_fd, &what, 1) != 1) { /* it is gone */ } }

static int remove_newer(const char *path, time_t since) {
    DIR *d = opendir(path);
    if (!d) return 0;
    int left = 0;
    for (struct dirent *e; (e = readdir(d)); ) {
        if (!strcmp(e->d_name, ".") || !strcmp(e->d_name, "..")) continue;
        char child[600];
        snprintf(child, sizeof child, "%s/%s", path, e->d_name);
        struct stat st;
        if (lstat(child, &st)) continue;
        if (S_ISDIR(st.st_mode)) {
            if (remove_newer(child, since) || (st.st_mtime < since && st.st_ctime < since) || rmdir(child)) left++;
        } else if (st.st_mtime < since || unlink(child)) {
            left++;
        }
    }
    closedir(d);
    return left;
}

static void remove_run(int folder_was, time_t since) {
    /* A folder that was not there is removed whole; otherwise only what is newer than the run. */
    int left = remove_newer(follow_root, folder_was ? since : 0);
    if (!folder_was && !left) rmdir(follow_root);
}

/* The app asks for a start now (the one-time code has been taken). */
static void log_again(void) {
    log_outcome = LOG_STARTING;
    log_why[0] = 0;
    if (log_phase != LOG_READING && log_phase != LOG_STARTING) {
        log_asked = 0;
        log_start();
    }
}

/* What "log" says: a start under way as the last one ended. */
static const char *log_word(void) { return LOG_WORDS[log_phase == LOG_STARTING ? log_outcome : log_phase]; }

#endif
