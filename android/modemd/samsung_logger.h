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
 *   log_set_up()          what is written into the folder before the logger's start, each file told to mark_made()
 *
 * A shipped phone starts the logger only after Samsung's one-time code, entered once in its own menu (the app does that),
 * which leaves /efs/sec_efs/.otp_auth: until then a refused start leaves the state "otp", and log_again() tries again. A
 * guard process stops the logger and removes the files of the run when the helper ends. A recording that was going on
 * before is joined: neither stopped nor removed. inotify says when a file grows: FUSE passes the writes on; what was read
 * is given back to the file system at once (a hole in the file, FOLLOW_KEEP_HEAD kept).
 *
 * The guard can go with the helper: Android ends every process of its debugging service at once when that restarts
 * (debugging or the USB mode switched, Wi-Fi gone under wireless debugging), all the shell user's among them. The logger is
 * the system's and records on, for nobody and until the phone restarts. So each run is noted in LOGGER_MARK, and the next
 * helper ends one left behind before it starts its own ([mark_left], LOG_ENDING).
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
#define XIAOMI_PROP "debug.offline_log.enable"
#ifndef XIAOMI_MARK
#define XIAOMI_MARK "/data/local/tmp/efira-xiaomi-log"
#endif
#ifndef LOGGER_AM                      /* the test has its own */
#define LOGGER_AM "/system/bin/am"
#endif
#ifndef LOGGER_LOGCAT
#define LOGGER_LOGCAT "/system/bin/logcat"
#endif
#ifndef LOGGER_PROC
#define LOGGER_PROC "/proc"
#endif
#ifndef LOGGER_MARK                    /* one for all apps with these helpers: the phone has one logger */
#define LOGGER_MARK "/data/local/tmp/efira-samsung-log"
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
#ifndef FOLLOW_ENDING_MS
#define FOLLOW_ENDING_MS 40000         /* a run left behind, or being ended by its guard, is waited for this long */
#endif
#define FOLLOW_GONE_MS 10000           /* nothing read for this long: whether the recorder still runs is looked at */
#define WATCH_LOOK_MS 1000             /* [log_watch]: its process is looked for this often */
#ifndef WATCH_START_MS
#define WATCH_START_MS 20000           /* ... and is there this soon after it was asked for */
#endif
#define FOLLOW_JOIN_TAIL (4 << 20)     /* a recording joined is read from this far before its end */
#define FOLLOW_TURN_BYTES (4 << 20)    /* read at most this much between two looks at the requests: a write is read whole */
#define FOLLOW_LOOK_MS 300             /* the folder is listed again this often without inotify */
#define FOLLOW_POLL_MS 100             /* ... or this often where inotify is not available at all */
#define FOLLOW_SURE_MS 3000            /* ... and with it, in case an event was lost */
#define FOLLOW_WAKE_MS 500             /* with inotify: a turn at least this often, for the logger's property */
#define FOLLOW_KEEP_HEAD 65536         /* never given back: the head and the modem's start answer, for one who joins */

/* What the logger is doing, as "log" says it. */
enum { LOG_OFF, LOG_OTP, LOG_STARTING, LOG_READING, LOG_STOPPED, LOG_FAILED, LOG_ENDING, LOG_DIAL };   /* LOG_DIAL: only the dialer's code starts it */
static const char *const LOG_WORDS[] = {"off", "otp", "starting", "reading", "stopped", "failed", "starting", "dial"};
static int log_phase = LOG_OFF;
static int log_outcome = LOG_STARTING; /* how the last start ended (LOG_OTP, LOG_FAILED): said while the next is on its way */
static char log_why[160] = "";
static char log_last[100] = "";        /* the last line the logger wrote about the start */
static int log_debug_skip;             /* it refused the start because the debug level is LOW */
static int log_taken = 0;              /* it was, for a helper of before: gone on with */
static int log_joined = 0;             /* it was recording before this helper: not stopped, nothing removed */
static int log_xiaomi = 0;             /* the logger is Xiaomi's (xiaomi_logger.h): told and seen otherwise, kept in order alike */
static int log_watch = 0;              /* another starts and stops the recorder and keeps its files in order: they are only read */
static const char *log_gone_to = NULL; /* then: the app's receiver the guard calls, as nobody else would have the recorder stopped */
static int64_t log_asked = 0;          /* real ms of the last start broadcast; 0: none */
static int64_t log_otp_checked = 0;    /* real ms of the last look at the logger's log for a refused start */
static int64_t log_sent = 0;           /* wall ms just before the start broadcast: the logger's lines from then on count */
static int log_otp_absent = 1;         /* the authorisation file was not there on the last look */
static int log_folder_was = 0;         /* /sdcard/log was there before the first start */
static int64_t follow_bytes = 0, rate_at = 0, rate_bytes = 0;
static double follow_rate = 0;
static int64_t gone_bytes = 0, gone_at = 0;   /* what was read when something last was, and when */

/* What the logger's property says: it records, or is to. */
static int logger_on(void) {
    char v[PROP_VALUE_MAX] = "";
    __system_property_get(log_xiaomi ? XIAOMI_PROP : LOGGER_PROP, v);
    return !strcasecmp(v, log_xiaomi ? "true" : "On");
}

static const char *mark_path(void) { return log_xiaomi ? XIAOMI_MARK : LOGGER_MARK; }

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

#include "xiaomi_logger.h"

static int xiaomi_dialed(void) { return log_xiaomi && xiaomi_way == XIAOMI_DIAL; }

static void logger_broadcast(const char *what) {
    if (log_xiaomi) {
        if (strcmp(what, "START")) xiaomi_set(0);
        else xiaomi_start();
        return;
    }
    char action[96];
    snprintf(action, sizeof action, "%s%s", LOGGER_ACTION, what);
    char *start[] = {"am", "broadcast", "--receiver-foreground", "--include-stopped-packages", "--user", "0", "-n", LOGGER_RECEIVER, "-a", action, LOGGER_START_EXTRA, NULL};
    char *stop[] = {"am", "broadcast", "--receiver-foreground", "--include-stopped-packages", "--user", "0", "-n", LOGGER_RECEIVER, "-a", action, NULL};
    run_am(!strcmp(what, "START") ? start : stop);
}

/* The logger's app ended between a stop and the end of its recorder leaves the property on for good: it then takes neither
 * a start nor a stop. Its "save" has no such check, and stops what there is. */
static void logger_clear(void) {
    if (log_xiaomi) { xiaomi_set(0); return; }
    char *save[] = {"am", "broadcast", "--receiver-foreground", "--include-stopped-packages", "--user", "0", "-n", LOGGER_RECEIVER, "-a", LOGGER_APP ".cplogging.SAVE_SILENT_LOG", NULL};
    run_am(save);
}

/* The recorder's process: 1 there, 0 not, -1 where the processes of others cannot be seen. */
static int logger_process(void) {
#ifdef LOGGER_PROCESS
    char line[64];
    int seen = 0;
    DIR *d = opendir(LOGGER_PROC);
    if (!d) return -1;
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
        if (strstr(line, LOGGER_PROCESS)) { closedir(d); return 1; }
    }
    closedir(d);
    return seen ? 0 : -1;
#else
    return -1;
#endif
}

/* There is no recorder, whatever the property says. */
static int logger_gone(void) { return !logger_process(); }

/* Whether someone else's recording is on: a property left behind is cleared first. */
static int logger_records(void) {
    if (!logger_on()) return 0;
    if (!logger_gone()) return 1;
    logger_clear();
    for (int64_t until = real_mono() + FOLLOW_START_MS; logger_on() && real_mono() < until; ) usleep(200 * 1000);
    return logger_on();
}

/* Ends the logger's app process (not force-stop: it shares the system uid), and with it its logcat children and
 * notification. Background kill only: its service is stopped first, which ends its foreground state. */
static void logger_app_end(void) {
    if (log_xiaomi) return;            /* part of the system: it stays */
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
    if (log_xiaomi) return 0;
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
static void mark_run(const char *capture);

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
            if (stat(path, &st) || ((!log_joined || log_watch) && st.st_mtime < follow_since - 2)) continue;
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

static void remove_run(int folder_was, time_t since);
static int remove_newer(const char *path, time_t since);
#include "xiaomi_folders.h"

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
    if (!log_joined && !log_watch) {
        mark_run(path);
        follow_free_fd = open(path, O_WRONLY | O_CLOEXEC);
    }
    struct stat st;
    /* Known before anything is in it: a file still empty is not followed by the ones before it. */
    if (!fstat(follow_fd, &st)) follow_written = WRITTEN_NS(st);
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
    if (log_xiaomi && follow_fd < 0) xiaomi_settle();
    if (!next_capture(path, sizeof path, &kind)) return;
    int first = follow_fd < 0, was = follow_kind;
    if (!first) {
        follow_read(INT64_MAX);
        if (!log_joined && !log_watch && kind == was) unlink(follow_file);
        follow_woken = 1;                  /* there may be one more after it */
    }
    follow_open(path, kind, first && (log_joined || log_taken));
}

/* ── The logger ───────────────────────────────────────────────────────── */

/* Removes what the logger wrote in this run: everything under the logger's folder when it was not there before; else the
 * files made after [since] (wall s). */
static void remove_run(int folder_was, time_t since);

static void guard_tell(char what);
enum { GUARD_NOTHING, GUARD_STOP };

static void log_start(void) {
    if (log_watch) {
        log_phase = LOG_STARTING;
        log_asked = real_mono();
        return;
    }
    if (xiaomi_dialed()) {
        log_phase = log_outcome = LOG_DIAL;
        log_asked = real_mono();
        guard_tell(GUARD_STOP);
        return;
    }
    if (logger_on()) {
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

static void log_ending(int on, int64_t now);

/* [log_watch]: whether the recorder runs, by its process: its property is closed to the shell user. */
static void watch_turn(int64_t now) {
    static int64_t looked;
    if (looked && now - looked < WATCH_LOOK_MS) return;
    looked = now;
    if (!logger_gone()) {
        if (!access(follow_dir, R_OK | X_OK)) { log_phase = LOG_READING; return; }
        log_phase = log_outcome = LOG_FAILED;
        snprintf(log_why, sizeof log_why, "this phone's firmware keeps the modem's log closed (%s)", strerror(errno));
    } else if (log_phase == LOG_READING) {
        log_phase = LOG_STOPPED;
        log_asked = now;
    } else if (log_phase == LOG_STARTING && now - log_asked > WATCH_START_MS) {
        log_phase = log_outcome = LOG_FAILED;
        snprintf(log_why, sizeof log_why, "the phone's logger did not start");
    }
}

/* One turn of the logger's state; the files are read in LOG_READING. Whether more of them waits to be read. */
static int log_turn(void) {
    int more = 0;
    int64_t now = real_mono();
    int on = logger_on();
    if (log_watch) watch_turn(now);
    else switch (log_phase) {
    case LOG_STARTING:
        if (on) {
            /* The daemon writes: the app's process and its AP logcat copies may go. */
            if (!LOGGER_APP_STAYS) logger_app_end();
            log_phase = LOG_READING;
        } else {
            if (log_xiaomi && xiaomi_ask(now)) log_asked = now;
            else if (now - log_asked >= 800 && (!log_otp_checked || now - log_otp_checked >= 700)) {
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
            log_phase = xiaomi_dialed() ? LOG_DIAL : LOG_STOPPED;
            log_asked = now;
        } else if (follow_bytes != gone_bytes) {
            gone_bytes = follow_bytes;
            gone_at = now;
        } else if (now - gone_at > (log_xiaomi ? XIAOMI_GONE_MS : FOLLOW_GONE_MS)) {
            gone_at = now;
            if (logger_gone()) {
                if (xiaomi_dialed()) log_phase = LOG_DIAL;
                else logger_clear();
            }
        }
        break;
    case LOG_DIAL:
        if (on && !logger_gone()) {
            log_phase = LOG_READING;
            gone_at = now;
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
    case LOG_ENDING:
        log_ending(on, now);
        break;
    }
    if (log_phase == LOG_READING) {
        log_outcome = LOG_STARTING;
        log_why[0] = 0;
    }
    if (log_phase == LOG_READING || ((log_phase == LOG_STOPPED || log_phase == LOG_DIAL) && follow_fd >= 0)) {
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

/* Stops the logger once this helper is gone (the app killed, Shizuku stopped): it would write on by itself, megabytes a
 * second. A process of its own, told over a pipe whether there is anything to stop. */
static int guard_fd = -1;
static pid_t guard_pid;
static void guard_waits(void);

static void start_guard(time_t since) {
    int ends[2];
    if (pipe(ends) != 0) return;
    fcntl(ends[0], F_SETFD, FD_CLOEXEC);
    fcntl(ends[1], F_SETFD, FD_CLOEXEC);
    guard_pid = fork();
    if (guard_pid == 0) {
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
        if (log_gone_to) execl(LOGGER_AM, "am", "broadcast", "--receiver-foreground", "--include-stopped-packages", "-n", log_gone_to, (char *)NULL);
        if (xiaomi_dialed()) {
            guard_waits();
            _exit(0);
        }
        if (last == GUARD_STOP) {
            /* A start still on its way would come after a stop: it is waited for. The receiver ignores a stop while the
             * logger is off (after seven seconds of looking). */
            while (!logger_on() && real_mono() - told < FOLLOW_START_MS) usleep(200 * 1000);
            if (logger_on()) logger_broadcast("STOP");
            int64_t until = real_mono() + FOLLOW_OFF_MS;
            while (logger_on() && real_mono() < until) {
                usleep(200 * 1000);
                if (log_xiaomi) xiaomi_stop_again();
            }
            usleep(300 * 1000);
            if (!logger_on()) logger_app_end();   /* it clears the property: not before that */
            remove_run(log_folder_was, since);
        }
        if (!logger_on()) unlink(mark_path());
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
    if (log_xiaomi) { xiaomi_remove(since); return; }
    /* A folder that was not there is removed whole; otherwise only what is newer than the run. */
    int left = remove_newer(follow_root, folder_was ? since : 0);
    if (!folder_was && !left) rmdir(follow_root);
}

/* ── The mark of a run ────────────────────────────────────────────────── */

/* LOGGER_MARK: "<the helper's pid> <its guard's>", then a line for each thing the run has made: "run <path>", a folder of
 * captures (or a capture where the logger makes none), and "own <path>", a file this helper wrote. The guard removes it. */
struct mark {
    int helper, guard;
    int runs, known;                   /* its "run" lines, and whether the capture asked about lies in one */
};
static int log_marked;                 /* this helper's run has its mark */
static char mark_noted[400];           /* the last "run" line of it */
static int64_t ending_since;           /* real ms since when a run left behind is being ended */
static int ending_told;                /* the logger has been told to stop it */

static void mark_line(const char *what, const char *path) {
    int fd = log_marked ? open(mark_path(), O_WRONLY | O_APPEND | O_CLOEXEC) : -1;
    if (fd < 0) return;
    dprintf(fd, "%s %s\n", what, path);
    close(fd);
}

static void mark_made(const char *path) { mark_line("own", path); }

static void mark_run(const char *capture) {
    char run[400];
    const size_t n = strlen(follow_dir);
    if (strncmp(capture, follow_dir, n) || capture[n] != '/') return;
    snprintf(run, sizeof run, "%s", capture);
    char *rest = strchr(run + n + 1, '/');
    if (rest) *rest = 0;
    if (!strcmp(run, mark_noted)) return;
    snprintf(mark_noted, sizeof mark_noted, "%s", run);
    mark_line("run", run);
}

static void mark_begin(void) {
    unlink(mark_path());               /* Shizuku may have run as root before */
    mark_noted[0] = 0;
    int fd = open(mark_path(), O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0644);
    if (fd < 0) return;
    log_marked = dprintf(fd, "%d %d\n", (int)getpid(), (int)guard_pid) > 0;
    close(fd);
}

static int path_inside(const char *path, const char *folder) {
    const size_t n = strlen(folder);
    return n && !strncmp(path, folder, n) && (!path[n] || path[n] == '/');
}

static int mark_read(struct mark *m, const char *capture) {
    char line[500];
    memset(m, 0, sizeof *m);
    FILE *f = fopen(mark_path(), "r");
    if (!f) return 0;
    const int there = fgets(line, sizeof line, f) && sscanf(line, "%d %d", &m->helper, &m->guard) == 2;
    while (there && fgets(line, sizeof line, f)) {
        line[strcspn(line, "\n")] = 0;
        if (strncmp(line, "run ", 4)) continue;
        m->runs++;
        m->known |= path_inside(capture, line + 4);
    }
    fclose(f);
    return there;
}

static void path_drop(const char *path) {
    struct stat st;
    if (lstat(path, &st)) return;
    if (!S_ISDIR(st.st_mode)) { unlink(path); return; }
    remove_newer(path, 0);
    rmdir(path);
}

/* Removes what the run with the mark left, nothing else and only below the logger's folder; the folders if that empties
 * them; and the mark. */
static void mark_clean(void) {
    char line[500], path[700];
    const size_t n = strlen(follow_root);
    FILE *f = fopen(mark_path(), "r");
    if (f) {
        while (fgets(line, sizeof line, f)) {
            line[strcspn(line, "\n")] = 0;
            const int run = !strncmp(line, "run ", 4);
            const char *what = line + 4;
            const int inside = log_xiaomi ? xiaomi_inside(what) : !strncmp(what, follow_root, n) && what[n] == '/';
            if ((!run && strncmp(line, "own ", 4)) || !inside || strstr(what, "/..")) continue;
            path_drop(what);
            if (!run) continue;
            snprintf(path, sizeof path, "%s/ap_silentlog%s", follow_root, strrchr(what, '/'));   /* the phone's own log of that run */
            path_drop(path);
        }
        fclose(f);
        unlink(mark_path());
    }
    if (log_xiaomi) {
        /* Each stop writes these anew: after a run with a mark they are of its own. */
        if (f && xiaomi_way != XIAOMI_MTB) xiaomi_copies(0);
        xiaomi_drop();
        return;
    }
    snprintf(path, sizeof path, "%s/ap_silentlog", follow_root);
    rmdir(path);
    rmdir(follow_dir);
    rmdir(follow_root);
}

/* Whether [pid] is a process of these helpers. One whose command line cannot be seen is taken for one. */
static int helper_runs(int pid) {
    if (pid <= 1 || pid == getpid() || (kill(pid, 0) && errno != EPERM)) return 0;
    char path[64], line[200];
    snprintf(path, sizeof path, LOGGER_PROC "/%d/cmdline", pid);
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return 1;
    ssize_t n = read(fd, line, sizeof line - 1);
    close(fd);
    line[n > 0 ? n : 0] = 0;           /* empty: it has ended, and nobody has asked how */
    return strstr(line, "efira") != NULL;
}

/* Whether a run of a helper that is gone is still to be ended: its guard is at it, or went too and the logger records on.
 * What is left of one that has ended otherwise is removed. */
static int mark_left(void) {
    struct mark m;
    char capture[400] = "";
    next_capture(capture, sizeof capture, NULL);
    if (!mark_read(&m, capture) || helper_runs(m.helper)) return 0;
    if (helper_runs(m.guard)) return 1;
    if (!logger_on()) {
        mark_clean();
        return 0;
    }
    return m.known || !m.runs;         /* else someone has started a recording of their own since */
}

static void log_set_up(void);

/* LOG_DIAL: nobody but the user stops the logger. The guard waits for that, however long, and removes the run then; a helper
 * that comes meanwhile goes on with the run, and has a guard of its own named in the mark. */
#ifndef GUARD_LOOK_MS
#define GUARD_LOOK_MS 2000
#endif
static void guard_waits(void) {
    struct mark m;
    while (mark_read(&m, "") && m.guard == getpid()) {
        if (!logger_on() && logger_process() != 1) {
            mark_clean();
            return;
        }
        usleep(GUARD_LOOK_MS * 1000);
    }
}

/* Goes on with the run of a helper that is gone, the logger recording still: its mark becomes this one's. */
static void mark_take(void) {
    static char kept[8192];
    size_t n = 0;
    FILE *f = fopen(mark_path(), "r");
    if (f) {
        if (fgets(kept, sizeof kept, f)) n = fread(kept, 1, sizeof kept, f);
        fclose(f);
    }
    mark_begin();
    int fd = log_marked ? open(mark_path(), O_WRONLY | O_APPEND | O_CLOEXEC) : -1;
    if (fd < 0) return;
    if (write(fd, kept, n) != (ssize_t)n) { /* what it has not is left on the phone */ }
    close(fd);
}

static void log_take(void) {
    log_joined = 0;
    log_taken = 1;
    follow_since = 0;                  /* its captures are older than this helper */
    start_guard(time(NULL));
    mark_take();
    log_set_up();
    log_start();
    if (logger_on() && !logger_gone()) log_phase = LOG_READING;
}

/* Begins this helper's own run, or joins the recording of someone else. */
static void log_begin(void) {
    struct stat st;
    log_folder_was = stat(follow_root, &st) == 0;
    if (log_xiaomi) xiaomi_seen();
    log_joined = logger_records();
    follow_since = time(NULL);
    if (!log_joined) {
        start_guard(follow_since);
        mark_begin();
        log_set_up();
    }
    log_start();
}

static void log_open(void) {
    if (log_watch) {
        log_joined = !logger_gone();
        follow_since = time(NULL);
        if (log_gone_to) start_guard(follow_since);
        log_start();
        return;
    }
    if (log_xiaomi) xiaomi_settle();
    if (!mark_left()) {
        log_begin();
        return;
    }
    if (xiaomi_dialed() && logger_on()) {
        log_take();
        return;
    }
    log_phase = LOG_ENDING;
    ending_since = real_mono();
    ending_told = 0;
}

/* LOG_ENDING: the guard of the run left behind is waited for; without one the logger is stopped here. Then this helper's
 * begins. One that does not end in FOLLOW_ENDING_MS is joined. */
static void log_ending(int on, int64_t now) {
    struct mark m;
    if (now - ending_since < FOLLOW_ENDING_MS) {
        if (mark_read(&m, "") && helper_runs(m.guard)) return;
        if (on && xiaomi_dialed()) { log_take(); return; }
        if (on) {
            if (ending_told) return;
            ending_told = 1;
            if (logger_gone()) logger_clear();
            else logger_broadcast("STOP");
            return;
        }
    }
    if (!on) mark_clean();
    log_begin();
}

/* The app asks for a start now (the one-time code has been taken). */
static void log_again(void) {
    log_outcome = LOG_STARTING;
    log_why[0] = 0;
    if (log_phase != LOG_READING && log_phase != LOG_STARTING && log_phase != LOG_ENDING) {
        log_asked = 0;
        log_start();
    }
}

/* What "log" says: a start under way as the last one ended. */
static const char *log_word(void) { return LOG_WORDS[log_phase == LOG_STARTING ? log_outcome : log_phase]; }

#endif
