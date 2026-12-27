/* What a Pixel's IMS service writes of a call in the system log. Part of efira-sdmd.c. */
#ifndef IMS_LOG_H
#define IMS_LOG_H

#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/system_properties.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

/* The codec's audio bandwidth is not in RTP, and the SDP gives only a range (bw=nb-swb); RTCP's round trip is not among
 * what the modem sends here. The service (tag SHANNON_IMS) logs what the modem told it:
 *   AIMS_CODEC_INFO, a little before the first packet and at every change: "current-bitrate : <bit/s>" and
 *     "current-bandwidth : <sampling rate, Hz>";
 *   AIMS_VOICE_RTP_QUALITY, every five seconds: "avg-round-trip-time : <ms>", 0 until the first report.
 * One logcat follows the log from the first packet of a call to its end. The helper runs it, not the app: root managers
 * show a notice of every `su`. */
#ifndef IMS_LOGCAT
#define IMS_LOGCAT "/system/bin/logcat"
#endif
#define IMS_GAP_MS 15000              /* no RTP for so long: the call is over */
#define IMS_BEFORE_MS 10000           /* how far before the first packet the codec may be told */
#define IMS_AGAIN_MS 5000             /* a logcat that ended is started again no sooner */

static struct {
    int fd, pid;                      /* the running logcat's output, -1 when none runs */
    int64_t heard, tried;             /* when RTP came last, when logcat was started last; 0: never */
    int64_t since;                    /* the call's log from here on, wall clock, ms */
    int band, rate, trip;             /* Hz, bit/s, ms; 0: not told */
    int len;
    char line[4400];                  /* an entry holds up to 4068 bytes */
} ims_log = { .fd = -1 };

/* The number after "[key] :" in [line], -1 without one. */
static int ims_log_number(const char *line, const char *key) {
    const char *at = strstr(line, key);
    if (!at) return -1;
    at += strlen(key);
    at += strspn(at, " ");
    if (*at++ != ':') return -1;
    at += strspn(at, " ");
    return *at >= '0' && *at <= '9' ? atoi(at) : -1;
}

static void ims_log_line(const char *line) {
    if (strstr(line, "AIMS_CODEC_INFO")) {
        const int band = ims_log_number(line, "current-bandwidth"), rate = ims_log_number(line, "current-bitrate");
        if (band == 8000 || band == 16000 || band == 32000 || band == 48000) {
            ims_log.band = band;
            ims_log.rate = rate > 0 ? rate : 0;
        }
    } else if (strstr(line, "AIMS_VOICE_RTP_QUALITY")) {
        const int trip = ims_log_number(line, "avg-round-trip-time");
        if (trip >= 1 && trip <= 10000) ims_log.trip = trip;
    }
}

/* The next [n] bytes of the log; of a line too long, its beginning. */
static void ims_log_bytes(const char *p, int n) {
    for (int i = 0; i < n; i++) {
        if (p[i] == '\n') {
            ims_log.line[ims_log.len] = 0;
            ims_log_line(ims_log.line);
            ims_log.len = 0;
        } else if (ims_log.len < (int)sizeof ims_log.line - 1) {
            ims_log.line[ims_log.len++] = p[i];
        }
    }
}

static void ims_log_stop(void) {
    if (ims_log.fd < 0) return;
    close(ims_log.fd);
    ims_log.fd = -1;
    kill(ims_log.pid, SIGKILL);
    while (waitpid(ims_log.pid, NULL, 0) < 0 && errno == EINTR) {}
}

static void ims_log_start(int64_t now) {
    ims_log.tried = now;
    ims_log.len = 0;
    int p[2];
    if (pipe(p) < 0) return;
    char from[32];
    snprintf(from, sizeof from, "%lld.%03d", (long long)(ims_log.since / 1000), (int)(ims_log.since % 1000));
    const pid_t pid = fork();
    if (pid == 0) {
        static char *const env[] = { "PATH=/system/bin", "ANDROID_ROOT=/system", "ANDROID_DATA=/data", NULL };
        char *const args[] = { "logcat", "-v", "epoch", "-T", from, "-s", "SHANNON_IMS:I", NULL };
        prctl(PR_SET_PDEATHSIG, SIGKILL);
        const int null = open("/dev/null", O_RDWR);
        dup2(null, STDIN_FILENO);
        dup2(p[1], STDOUT_FILENO);
        dup2(null, STDERR_FILENO);
        for (int fd = 3; fd < 1024; fd++) close(fd);
        execve(IMS_LOGCAT, args, env);
        _exit(127);
    }
    close(p[1]);
    if (pid < 0) {
        close(p[0]);
        return;
    }
    fcntl(p[0], F_SETFD, FD_CLOEXEC);
    fcntl(p[0], F_SETFL, O_NONBLOCK);
    ims_log.fd = p[0];
    ims_log.pid = pid;
}

/* Whether this phone's IMS service writes these lines: Google's. */
static int ims_log_wanted(void) {
    static int wanted = -1;
    if (wanted < 0) {
        char maker[PROP_VALUE_MAX] = "";
        __system_property_get("ro.product.manufacturer", maker);
        wanted = !strcmp(maker, "Google");
    }
    return wanted;
}

/* Once a second, at [now] (monotonic, ms): [packets] says RTP came in it. [wall]: the wall clock, ms. */
static void ims_log_second(int packets, int64_t now, int64_t wall) {
    if (packets) {
        if (!ims_log.heard || now - ims_log.heard > IMS_GAP_MS) {
            ims_log_stop();
            ims_log.band = ims_log.rate = ims_log.trip = 0;
            ims_log.tried = 0;
            ims_log.since = wall - IMS_BEFORE_MS;
        }
        ims_log.heard = now;
        if (ims_log.fd < 0 && (!ims_log.tried || now - ims_log.tried >= IMS_AGAIN_MS)) ims_log_start(now);
    } else if (now - ims_log.heard > IMS_GAP_MS) ims_log_stop();
}

/* Reads what logcat has written. */
static void ims_log_read(void) {
    char buf[4096];
    while (ims_log.fd >= 0) {
        const ssize_t n = read(ims_log.fd, buf, sizeof buf);
        if (n > 0) ims_log_bytes(buf, (int)n);
        else if (n < 0 && errno == EINTR) continue;
        else if (n < 0 && errno == EAGAIN) return;
        else ims_log_stop();
    }
}

#endif
