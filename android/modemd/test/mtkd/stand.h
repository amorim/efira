/* For follow.sh: what a case says of its phone, in files of its own. "started": when it was started, s by the clock;
 * "down": it is being shut down. */
#include <stdio.h>
#include <string.h>
#include <sys/system_properties.h>
#include <time.h>
#include <unistd.h>
static int stand_clock(clockid_t id, struct timespec *t) {
    long long started = 0;
    FILE *f = id == CLOCK_BOOTTIME ? fopen("started", "re") : NULL;
    if (f) {
        if (fscanf(f, "%lld", &started) != 1) started = 0;
        fclose(f);
    }
    int r = clock_gettime(started ? CLOCK_REALTIME : id, t);
    if (started) t->tv_sec -= (time_t)started;
    return r;
}
static int stand_property(const char *name, char *value) {
    if (strcmp(name, "sys.shutdown.requested")) return __system_property_get(name, value);
    strcpy(value, access("down", F_OK) == 0 ? "1" : "");
    return (int)strlen(value);
}
#define clock_gettime stand_clock
#define __system_property_get stand_property
