/* Xiaomi's logger on a Qualcomm modem, as samsung_logger.h needs it. Its modem test app (com.xiaomi.mtb, of the system)
 * takes a request from anyone and has init start or stop the logger, a diag_mdlog run as the shell user:
 *
 *   xiaomi.intent.action.DIAG_LOG_STATUS_SET, with the module "modem" and the state wanted; a state it already has is passed over
 *   debug.offline_log.enable                  the state, set by the app: "true" says that the logger was started, not that it runs
 *
 * The request is heard only while the app runs and has reached the modem's own service, so it is woken first
 * (ONLY_FOR_WAKEUP_MTB) and asked again until the property follows.
 *
 * The property is off at once, while the recorder takes some seconds to end; init passes over a start of a service that still
 * runs, and the property would say "true" of nothing. So a start waits for the process to be gone.
 *
 * The logger's mask is Diag.cfg in its folder; without one, the phone's own with every log and the text traces.
 *
 * Firmware before Android 16 has no such request. Its "catch log" app (com.bsp.catchlog) starts the same recorder:
 *   versions 1.0-1.4       on a request too, with extra_action "start" or "stop" ([xiaomi_way] XIAOMI_CATCHLOG); it passes over
 *                          one that comes within 3 s of another
 *   versions 9-13          only on the dialer's code 995995, which turns it on and off (XIAOMI_DIAL): this helper sees to the
 *                          mask and the files, and says when the code is wanted
 */
#ifndef XIAOMI_LOGGER_H
#define XIAOMI_LOGGER_H

#define XIAOMI_APP "com.xiaomi.mtb"
enum { XIAOMI_MTB, XIAOMI_CATCHLOG, XIAOMI_DIAL };
static int xiaomi_way = XIAOMI_MTB;
#ifndef XIAOMI_ASK_MS
#define XIAOMI_ASK_MS 1200             /* the app is asked again this often until the property follows */
#endif

#ifndef XIAOMI_ENDS_MS
#define XIAOMI_ENDS_MS 15000           /* the recorder is given this long to end before it is started again */
#endif
#define XIAOMI_GONE_MS 3000            /* nothing read for this long: whether it still runs is looked at */

static int64_t xiaomi_asked;           /* real ms of the last request */
static int64_t xiaomi_waits;           /* real ms since when a start waits for the recorder of before to end; 0: none does */
static int logger_process(void);

static void xiaomi_set(int on) {
    if (xiaomi_way == XIAOMI_DIAL) return;
    if (xiaomi_way == XIAOMI_CATCHLOG) {
        char *ask[] = {"am", "broadcast", "--receiver-foreground", "--include-stopped-packages", "--user", "0", "-n", "com.bsp.catchlog/.CatchLogReceiver",
            "-a", "com.efira.action.MODEM_LOG", "-d", "android_secret_code://995995", "--es", "extra_action", on ? "start" : "stop",
            "--ez", "extra_is_toast", "false", "--ez", "extra_is_catch_284", "false", NULL};
        run_am(ask);
        xiaomi_asked = real_mono();
        return;
    }
    char *wake[] = {"am", "broadcast", "--receiver-foreground", "--include-stopped-packages", "--user", "0", "-p", XIAOMI_APP,
        "-a", "xiaomi.intent.action.ONLY_FOR_WAKEUP_MTB", NULL};
    char *set[] = {"am", "broadcast", "--receiver-foreground", "--include-stopped-packages", "--user", "0", "-p", XIAOMI_APP,
        "-a", "xiaomi.intent.action.DIAG_LOG_STATUS_SET", "--es", "BC_DIAG_LOG_STATUS_SET_MODULE", "modem",
        "--ez", "BC_DIAG_LOG_STATUS_SET_STATE", on ? "true" : "false", NULL};
    run_am(wake);
    run_am(set);
    xiaomi_asked = real_mono();
}

/* Starts it, or has the start wait: then 1. */
static int xiaomi_start(void) {
    const int64_t now = real_mono();
    if (logger_process() == 1 && now - (xiaomi_waits ? xiaomi_waits : now) < XIAOMI_ENDS_MS) {
        if (!xiaomi_waits) xiaomi_waits = now;
        return 1;
    }
    xiaomi_waits = 0;
    xiaomi_set(1);
    return 0;
}

/* The stop again, where the property has not followed. */
static void xiaomi_stop_again(void) {
    if (real_mono() - xiaomi_asked >= XIAOMI_ASK_MS) xiaomi_set(0);
}

/* A recorder without a flush timer (its service has no "-j") writes only what fills its buffer of some 120 KB: with the logs
 * alone, seconds apart. The text traces fill it several times a second; they are passed over in reading. */
#ifndef XIAOMI_RC
#define XIAOMI_RC "/vendor/etc/init/hw/init.qcom.rc"
#endif
static int xiaomi_slow(void) {
    char line[300];
    int slow = 0;
    FILE *f = fopen(XIAOMI_RC, "r");
    if (!f) return xiaomi_way == XIAOMI_DIAL;
    while (fgets(line, sizeof line, f)) if (strstr(line, "service diag_mdlog_start ")) slow = !strstr(line, " -j ");
    fclose(f);
    return slow;
}

/* The start again, where the property has not followed; 1 while it waits. */
static int xiaomi_ask(int64_t now) {
    if (xiaomi_waits) return xiaomi_start();
    if (now - xiaomi_asked >= XIAOMI_ASK_MS) xiaomi_start();
    return xiaomi_waits != 0;
}

#endif
