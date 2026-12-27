/*
 * ims_log_test.c: the codec's bandwidth and the round trip from a Pixel's system log (ims_log.h): its lines, whole and in
 * pieces, and one logcat a call, here a script in its place. Runs on the computer (in android/modemd):
 *   cc -Wall -Wextra -I test/host -o /tmp/ims_log_test test/ims_log_test.c && /tmp/ims_log_test
 */
#include <stdint.h>
#include <sys/stat.h>
static char script[64] = "/tmp/ims_log_test.XXXXXX";
#define IMS_LOGCAT script
#include "../ims_log.h"

static int failed;
static void check(const char *what, int band, int rate, int trip) {
    const int ok = ims_log.band == band && ims_log.rate == rate && ims_log.trip == trip;
    printf("%s %s: %d %d %d\n", ok ? "ok  " : "FAIL", what, ims_log.band, ims_log.rate, ims_log.trip);
    failed |= !ok;
}
static void is(const char *what, int ok) { printf("%s %s\n", ok ? "ok  " : "FAIL", what); failed |= !ok; }

#define CODEC(rate, band) "   1765797962.191  2553  2553 I SHANNON_IMS: 7175 [NETW] #:PURP:# UNSOL {RILC_UNSOL_AIMS_CODEC_INFO} : call-id : 0  " \
    "audio-quality : 12  min-bitrate : 5900  max-bitrate : 24400  current-bitrate : " rate "  min-bandwidth : 8000  max-bandwidth : 32000  " \
    "current-bandwidth : " band "  limit-voice-band : 0  (NetworkAdaptor)\n"
#define QUALITY(trip) "   1765797967.191  2553  2553 I SHANNON_IMS: 7205 [NETW] #:PURP:# UNSOL {RILC_UNSOL_AIMS_VOICE_RTP_QUALITY} : call-id : 0  " \
    "num-rtp-trans : 445  max-rel-jitter : 2  avg-round-trip-time : " trip "  rtp-inactivity-detected : false  (NetworkAdaptor)\n"

static void tell(const char *text) { ims_log_bytes(text, (int)strlen(text)); }

/* Reads until the log says [trip], at most two seconds. */
static void wait_trip(int trip) { for (int i = 0; i < 200 && ims_log.trip != trip; i++) { ims_log_read(); usleep(10000); } }

int main(void) {
    tell("--------- beginning of main\n");
    check("nothing yet", 0, 0, 0);
    tell(CODEC("24400", "32000"));
    check("codec", 32000, 24400, 0);
    tell(QUALITY("0"));
    check("no report yet", 32000, 24400, 0);
    const char *parts = QUALITY("12") CODEC("13200", "16000");
    for (const char *p = parts; *p; p++) ims_log_bytes(p, 1);
    check("byte by byte", 16000, 13200, 12);
    tell(CODEC("0", "0"));
    check("a bandwidth of none", 16000, 13200, 12);
    static char wide[9000];
    memset(wide, 'x', sizeof wide);
    ims_log_bytes(wide, sizeof wide);
    tell("\n" QUALITY("29"));
    check("after a line too long", 16000, 13200, 29);
    ims_log.band = ims_log.rate = ims_log.trip = 0;

    /* The script notes each start and its -T, tells the codec and a trip, and stays. */
    char body[1024], notes[80], line[128];
    const int fd = mkstemp(script);
    snprintf(notes, sizeof notes, "%s.log", script);
    const int n = snprintf(body, sizeof body, "#!/bin/sh\necho \"$4 $6\" >> %s\nprintf '%%s' '%s%s'\nexec /bin/sleep 30\n", notes, CODEC("24400", "32000"), QUALITY("41"));
    is("the script", write(fd, body, (size_t)n) == n && !fchmod(fd, 0700) && !close(fd));

    int64_t now = 1000000;
    const int64_t wall = 1765797970250;
    ims_log_second(0, now, wall);
    is("no call, no logcat", ims_log.fd < 0);
    ims_log_second(1, now, wall);
    const int first = ims_log.pid;
    wait_trip(41);
    check("a call", 32000, 24400, 41);
    for (int s = 1; s <= 60; s++) { ims_log_second(s % 20 < 12, now + s * 1000, wall + s * 1000); ims_log_read(); }
    is("one logcat for the call, pauses in it too", ims_log.fd >= 0 && ims_log.pid == first);
    now += 60000;
    for (int s = 1; s <= 30; s++) ims_log_second(0, now + s * 1000, wall + 60000 + s * 1000);
    is("over with the call", ims_log.fd < 0 && kill(first, 0) < 0 && errno == ESRCH);
    now += 90000;
    ims_log_second(1, now, wall + 150000);
    check("the next call starts empty", 0, 0, 0);
    wait_trip(41);
    kill(ims_log.pid, SIGKILL);
    for (int i = 0; i < 200 && ims_log.fd >= 0; i++) { ims_log_read(); usleep(10000); }
    ims_log_second(1, now + 1000, wall + 151000);
    is("one that died is not started again at once", ims_log.fd < 0);
    check("and what it told stays", 32000, 24400, 41);
    ims_log_second(1, now + 6000, wall + 156000);
    is("but later", ims_log.fd >= 0);
    usleep(200000);
    ims_log_stop();
    FILE *f = fopen(notes, "r");
    static const char *const from[] = { "1765797960.250 SHANNON_IMS:I\n", "1765798110.250 SHANNON_IMS:I\n", "1765798110.250 SHANNON_IMS:I\n" };
    int k = 0, same = 1;
    while (f && fgets(line, sizeof line, f)) { same &= k < 3 && !strcmp(line, from[k]); k++; }
    if (f) fclose(f);
    is("each from ten seconds before its call", same && k == 3);
    unlink(notes);
    unlink(script);
    puts(failed ? "FAILED" : "all ok");
    return failed;
}
