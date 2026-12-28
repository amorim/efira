/*
 * silent_log_test.c: the Shannon helper reading the files of Samsung's Silent log as they are written (silent_log.h), against
 * made-up captures: nothing depends on where a write ends; every file is read, in the order written, whatever its name; a
 * start answer kept from earlier does not set the time, nor do a call's voice records; bytes that are no record are passed over; the seconds inside a
 * write; a held back "state" is answered with the write; what was read is given back (Linux) and removed, unless the
 * recording was someone else's; a start that is refused or fails is said, and stays said; nothing is left when the helper goes; a run
 * whose helper and guard were killed together is ended by the next helper. On the computer, and on a phone (its /sdcard: FUSE):
 *   cc -w -I android/modemd/test/host -o /tmp/silent_log_test android/modemd/test/silent_log_test.c && /tmp/silent_log_test /tmp
 *   aarch64-linux-android28-clang -w -o silent_log_test … && adb push … && adb shell /data/local/tmp/silent_log_test /sdcard
 * With a capture as well it prints the "state" of each second inside it, as the app is given them.
 */
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#ifndef SOCK_CLOEXEC
#define SOCK_CLOEXEC 0
#endif
#ifndef SO_PEERCRED
#define SO_PEERCRED 0
struct ucred { int pid, uid, gid; };
#define accept4(a, b, c, d) accept(a, b, c)
#endif
#include <sys/system_properties.h>
#include <unistd.h>
#ifndef __ANDROID__
#include <signal.h>
#endif
static char dir[200], folder[220], am[220], flag[220], logcat[220], logged[220], mark_file[220];
static const char *em_status = "";      /* "0x0": the build asks for the one-time code */
/* The logger runs while the flag file is there. */
static int test_property(const char *name, char *value) {
    strcpy(value, !strcmp(name, "ro.boot.em.status") ? em_status : !strcmp(name, "dev.silentlog.on") && access(flag, F_OK) == 0 ? "On" : "");
    return (int)strlen(value);
}
#define __system_property_get(name, value) test_property(name, value)
#define LOGGER_AM am
#define LOGGER_LOGCAT logcat
#define LOGGER_MARK mark_file
#define FOLLOW_START_MS 2500
#define FOLLOW_AGAIN_MS 1500
#define FOLLOW_AM_MS 500
#define main helper_main
#include "../efira-sdmd.c"
#undef main

static int failed;
#define CHECK(what, ok) do { int is = !!(ok); printf("%s %s\n", is ? "ok  " : "FAIL", what); failed |= !is; } while (0)

#define T0 1800000000000LL
static uint8_t made[8 << 20];
static size_t made_n;

/* A record of [wall]: SIM 1's LTE item [command] with [value], [size] bytes. */
static void rec(int64_t wall, int radio, int group, int command, uint32_t value, int size) {
    uint8_t *p = made + made_n;
    int len = 17 + size;
    memset(p, 0, (size_t)len + 2);
    p[0] = len & 0xff; p[1] = len >> 8; p[2] = 0x39; p[3] = 0x7f;
    p[4] = wall & 0xff; p[5] = wall >> 8 & 0xff;
    for (int i = 0; i < 4; i++) p[6 + i] = (uint64_t)wall >> (16 + 8 * i) & 0xff;
    p[12] = 0xa1; p[13] = (uint8_t)(radio << 5 | group); p[14] = (uint8_t)command;
    uint32_t tick = (uint32_t)((wall - T0 + 1000000) * 32768 / 1000);
    memcpy(p + 15, &tick, 4);
    memcpy(p + 19, &value, size < 4 ? (size_t)size : 4);
    made_n += (size_t)len + 2;
}

/* [ms] of a log from [at] on: text of the modem's between, and an item that counts the hundreds of ms since T0. */
static void log_of(int64_t at, int ms) {
    for (int64_t t = at; t < at + ms; t += 10) {
        rec(t, 0, 5, 0x90, 0x55555555, 1500);
        if (t % 100 == 0) rec(t, 1, 2, 0x50, 0x01000000 | (uint32_t)((t - T0) / 100), 8);
    }
}

static void put(const char *name, const void *p, size_t n) {
    char path[300];
    snprintf(path, sizeof path, "%s/%s", folder, name);
    int fd = open(path, O_WRONLY | O_CREAT | O_APPEND, 0660);
    if (write(fd, p, n) != (ssize_t)n) perror(path);
    close(fd);
}

static void put_in(const char *sub, const char *name, const void *p, size_t n) {
    char path[400];
    snprintf(path, sizeof path, "%s/%s", folder, sub);
    mkdir(path, 0770);
    snprintf(path, sizeof path, "%s/%s/%s", folder, sub, name);
    int fd = open(path, O_WRONLY | O_CREAT | O_APPEND, 0660);
    if (write(fd, p, n) != (ssize_t)n) perror(path);
    close(fd);
}

static int there(const char *name) {
    char path[300];
    snprintf(path, sizeof path, "%s/%s", folder, name);
    return access(path, F_OK) == 0;
}

static int there_in(const char *sub, const char *name) {
    char path[400];
    snprintf(path, sizeof path, "%s/%s/%s", folder, sub, name);
    return access(path, F_OK) == 0;
}

static int64_t on_disk(const char *name, int64_t *size) {
    char path[300];
    struct stat st = {0};
    snprintf(path, sizeof path, "%s/%s", folder, name);
    stat(path, &st);
    *size = st.st_size;
    return (int64_t)st.st_blocks * 512;
}

static void fresh(int joined) {
    follow_close();
    char cmd[600];
    snprintf(cmd, sizeof cmd, "rm -rf '%s/log'; mkdir -p '%s'", dir, folder);
    system(cmd);
    for (int i = 0; i < item_count; i++) free(items[i].data);
    item_count = 0;
    follow_newest = follow_newest_real = follow_bytes = 0;
    follow_file[0] = follow_before[0] = 0;
    past_next = 1; past_due = 0; past_asked = real_mono(); past_step = 1000;
    sched_started = 0; clock_set = 0;
    log_joined = joined; log_phase = LOG_READING;
    follow_since = time(NULL);
    follow_woken = 1;
    made_n = 0;
}

/* The counting item now: hundreds of ms since T0, -1 without it. */
static long counted(void) {
    for (int i = 0; i < item_count; i++) if (items[i].key == (1 << 16 | 2 << 8 | 0x50)) return (long)(rd32(items[i].data) & 0xffffff);
    return -1;
}

static void turns(int n) { while (n--) { follow_woken = 1; log_turn(); } }

/* The broadcast reaches a stopped package too, and a stuck `am` is ended rather than holding the helper. */
static void broadcasts(void) {
    FILE *f = fopen(am, "w");
    fprintf(f, "#!/bin/sh\necho \"$@\" >> '%s'\n", logged);
    fclose(f);
    chmod(am, 0755);
    unlink(logged);
    logger_broadcast("START");
    logger_broadcast("STOP");
    char all[2048] = "";
    f = fopen(logged, "r");
    if (f) {
        size_t n = fread(all, 1, sizeof all - 1, f);
        all[n] = 0;
        fclose(f);
    }
    int flags = 0;
    for (char *at = all; (at = strstr(at, "--include-stopped-packages")); at++) flags++;
    CHECK("the start broadcast includes stopped packages and the filter",
          strstr(all, "SILENT_LOG_START") && flags == 2 && strstr(all, "logFilter") && strstr(all, "default"));
    CHECK("the stop broadcast includes stopped packages", strstr(all, "SILENT_LOG_STOP") && flags == 2);
    f = fopen(am, "w");
    fprintf(f, "#!/bin/sh\nwhile :; do :; done\n");
    fclose(f);
    chmod(am, 0755);
    char *args[] = {"am", "broadcast", NULL};
    int64_t began = real_mono();
    int rc = run_am(args);
    int64_t took = real_mono() - began;
    CHECK("a stuck am is killed", rc < 0 && took >= FOLLOW_AM_MS - 50 && took < FOLLOW_AM_MS + 600);
}

static void pieces(void) {
    fresh(0);
    log_of(T0, 3000);
    size_t n = made_n, at = 0;
    for (size_t step = 1; at < n; step = step * 7 % 9973 + 1) {
        size_t k = step < n - at ? step : n - at;
        put("a.sdm", made + at, k);
        at += k;
        turns(1);
    }
    CHECK("records cut by the writes anywhere are read", counted() == 29 && follow_newest == T0 + 2990 && follow_bytes == (int64_t)n);
    CHECK("the seconds inside", past_next == 3);
    CHECK("... each as of its moment", past[1] && strstr(past[1], "\"now\":1800000001000") && strstr(past[1], "0900000100000000") == NULL
          && strstr(past[1], "\"hex\":\"09000001\"") && past[2] && strstr(past[2], "\"now\":1800000002000") && strstr(past[2], "\"hex\":\"13000001\""));
}

static void files(void) {
    fresh(0);
    log_of(T0, 1000); put("QB_20261025_025959.sdm", made, made_n);
    turns(1);
    usleep(30000);
    /* Two more before the next look, the clock put back an hour in between. */
    made_n = 0; log_of(T0 + 1000, 1000); put("QB_20261025_020001.sdm", made, made_n);
    usleep(30000);
    made_n = 0; log_of(T0 + 2000, 1000); put("QB_20261025_020030.sdm", made, made_n);
    put(".sbuff_header.sdm", "x", 1); put("sbuff_profile.sdm", "x", 1);
    turns(1);
    int middle = counted() == 19 || past_next > 1;
    turns(3);
    CHECK("files that came together are all read, in order", middle && counted() == 29 && past_next == 3 && strstr(past[1], "\"hex\":\"09000001\"") && strstr(past[2], "\"hex\":\"13000001\""));
    CHECK("the ones read are removed, the last stays", !there("QB_20261025_025959.sdm") && !there("QB_20261025_020001.sdm") && there("QB_20261025_020030.sdm"));
}

static void run_folder(void) {
    fresh(0);
    log_of(T0, 1000);
    put_in("20261226_000915", ".sbuff_header.sdm", "x", 1);
    put_in("20261226_000915", "QB_20261226_000915.sdm", made, made_n);
    turns(2);
    CHECK("a capture in the run folder is read", counted() == 9);
    made_n = 0; log_of(T0 + 1000, 1000);
    put_in("20261226_000915", "QB_20261226_000916.sdm", made, made_n);
    turns(3);
    CHECK("... and the next one there too", counted() == 19 && !there_in("20261226_000915", "QB_20261226_000915.sdm")
          && there_in("20261226_000915", "QB_20261226_000916.sdm"));
}

static void heads(void) {
    fresh(0);
    uint8_t head[67];
    memset(head, 'h', sizeof head);
    memcpy(made, head, sizeof head); made_n = sizeof head;
    rec(T0 - 4500000, 0, 0, 0x01, 0, 40);
    log_of(T0, 500);
    size_t cut = made_n;
    memset(made + made_n, 0x39, 5000); made_n += 5000;
    log_of(T0 + 500, 500);
    put("a.sdm", made, cut + 2500);
    turns(1);
    CHECK("a start answer of an hour ago does not set the time", follow_newest == T0 + 490 && past_next == 1);
    put("a.sdm", made + cut + 2500, made_n - cut - 2500);
    turns(1);
    CHECK("bytes that are no record are passed over", counted() == 9 && follow_newest == T0 + 990);
}

/* A call's voice records, numbered and timed on their own, among the modem's. */
static void voice(void) {
    fresh(0);
    for (int64_t t = T0; t < T0 + 2000; t += 20) {
        rec(t, 1, 2, 0x50, 0x01000000 | (uint32_t)((t - T0) / 100), 8);
        size_t at = made_n;
        rec(t, 0, 0x0c, 0x01, 0x40, 50);
        uint32_t own = 0x96000000u + (uint32_t)(t - T0) * 8400;
        memcpy(made + at + 15, &own, 4);
    }
    put("a.sdm", made, made_n);
    turns(1);
    int64_t off = (clock_at - T0 + 1000000) - (int64_t)clock_tick * 1000 / 32768;
    CHECK("a call's voice records leave the modem's clock alone", clock_set && off >= -1 && off <= 1 && counted() == 19 && item_count == 1);
}

static void given_back(void) {
    fresh(0);
    log_of(T0, 20000);
    put("a.sdm", made, made_n);
    turns(2);
    int64_t size, disk = on_disk("a.sdm", &size);
#ifdef __linux__
    CHECK("what was read is given back, the size stays", size == (int64_t)made_n && disk < size / 8);
#endif
    size_t first = made_n;
    made_n = 0; log_of(T0 + 20000, 1000);
    put("a.sdm", made, made_n);
    turns(1);
    CHECK("... and the log goes on", counted() == 209 && on_disk("a.sdm", &size) >= 0 && size == (int64_t)(first + made_n));
    fresh(1);
    log_of(T0, 1000);
    put("a.sdm", made, made_n);
    turns(1);
    usleep(30000);
    made_n = 0; log_of(T0 + 1000, 1000);
    put("b.sdm", made, made_n);
    turns(2);
    CHECK("someone else's recording is left whole", counted() == 19 && there("a.sdm") && there("b.sdm") && on_disk("b.sdm", &size) >= size);
}

/* The helper itself, over pipes. */
static FILE *said;
static int asks;
static char *ask(const char *q) {
    static char *line; static size_t cap;
    if (write(asks, q, strlen(q)) < 0 || write(asks, "\n", 1) < 0 || getline(&line, &cap, said) < 0) return (char *)"";
    return line;
}

static void helper(void) {
    fresh(0);
    char cmd[700];
    snprintf(cmd, sizeof cmd, "rm -rf '%s/log'", dir);
    system(cmd);
    FILE *f = fopen(am, "w");
    fprintf(f, "#!/bin/sh\ncase \"$*\" in *LOG_START*) mkdir -p '%s'; touch '%s';; *LOG_STOP*) rm -f '%s';; esac\n", folder, flag, flag);
    fclose(f);
    chmod(am, 0755);
    int q[2], a[2];
    if (pipe(q) || pipe(a)) return;
    fflush(stdout);
    pid_t pid = fork();
    if (!pid) {
        close(q[1]); close(a[0]);
        dup2(q[0], 0); dup2(a[1], 1);
        follow_close();
        follow_looked = 0; log_phase = LOG_OFF;
        _exit(follow_main());
    }
    close(q[0]); close(a[1]);
    asks = q[1]; said = fdopen(a[0], "r");
    char *r = "";
    for (int i = 0; i < 50 && !strstr(r = ask("{\"cmd\":\"state\"}"), "\"log\":\"reading\""); i++) usleep(100000);
    CHECK("the logger is started", strstr(r, "\"log\":\"reading\"") && access(flag, F_OK) == 0);
    ask("{\"cmd\":\"past\",\"since\":0,\"step\":1000}");
    log_of(T0, 2500);
    put_in("20261226_120000", "a.sdm", made, made_n);
    for (int i = 0; i < 50 && !strstr(r = ask("{\"cmd\":\"state\"}"), "\"now\":1800000002490"); i++) usleep(20000);
    CHECK("the log is read", strstr(r, "\"now\":1800000002490"));
    int64_t t = real_mono();
    r = ask("{\"cmd\":\"state\",\"unless\":1800000002490}");
    CHECK("the same is not said again", strstr(r, "\"same\":true") && !strstr(r, "items") && strstr(r, "\"log\":\"reading\"") && real_mono() - t < 100);
    t = real_mono();
    r = ask("{\"cmd\":\"state\",\"unless\":1800000002490,\"wait\":400}");
    int64_t took = real_mono() - t;
    CHECK("... nor after the wait", strstr(r, "\"same\":true") && took >= 395 && took < 550);
    made_n = 0; log_of(T0 + 2500, 1000);
    if (!fork()) { usleep(300000); put("a.sdm", made, made_n); _exit(0); }
    t = real_mono();
    r = ask("{\"cmd\":\"state\",\"unless\":1800000002490,\"wait\":1500}");
    took = real_mono() - t;
    printf("     answered %lld ms after the write\n", (long long)took - 300);
    CHECK("a write ends the wait", strstr(r, "\"now\":1800000003490") && strstr(r, "\"items\"") && took >= 290 && took < 450);
    r = ask("{\"cmd\":\"past\",\"since\":0,\"step\":1000}");
    CHECK("the seconds between", strstr(r, "\"now\":1800000001000") && strstr(r, "\"now\":1800000002000") && strstr(r, "\"now\":1800000003000") && strstr(r, "\"last\":3}"));
    /* Silent for longer than the log's time stands still: it goes on, yet that is nothing new to answer with. */
    usleep((FOLLOW_HOLD_MS + 300) * 1000);
    t = real_mono();
    r = ask("{\"cmd\":\"state\",\"unless\":1800000003490,\"wait\":400}");
    took = real_mono() - t;
    CHECK("a silent modem does not end the wait", strstr(r, "\"items\"") && !strstr(r, "\"now\":1800000003490") && took >= 395 && took < 550);
    close(asks);
    int status = 0;
    waitpid(pid, &status, 0);
    char log[300];
    snprintf(log, sizeof log, "%s/log", dir);
    for (int i = 0; i < 40 && access(log, F_OK) == 0; i++) usleep(100000);
    CHECK("the logger is stopped after the helper and nothing is left", access(flag, F_OK) != 0 && access(log, F_OK) != 0);
}

static pid_t helper_of(void) {
    int q[2], a[2];
    if (pipe(q) || pipe(a)) return -1;
    fflush(stdout);
    pid_t pid = fork();
    if (!pid) {
        close(q[1]); close(a[0]);
        dup2(q[0], 0); dup2(a[1], 1);
        follow_close();
        follow_looked = 0; log_phase = LOG_OFF;
        _exit(follow_main());
    }
    close(q[0]); close(a[1]);
    asks = q[1]; said = fdopen(a[0], "r");
    return pid;
}

/* The helper and its guard killed at once, as Android does: the logger records on until the next helper ends that. [run]: the logger's
 * folder for it, or "" where its captures lie beside each other. */
static void killed_together(const char *run) {
    char at[300];
    fresh(0);
    snprintf(at, sizeof at, "rm -rf '%s/log'; rm -f '%s' '%s'", dir, flag, logged);
    system(at);
    FILE *f = fopen(am, "w");
    fprintf(f, "#!/bin/sh\necho \"$*\" >> '%s'\ncase \"$*\" in *LOG_START*) mkdir -p '%s/%s'; touch '%s';; *LOG_STOP*) rm -f '%s';; esac\n", logged, folder, run, flag, flag);
    fclose(f);
    chmod(am, 0755);
    pid_t pid = helper_of();
    char *r = "";
    for (int i = 0; i < 50 && !strstr(r = ask("{\"cmd\":\"state\"}"), "\"log\":\"reading\""); i++) usleep(100000);
    made_n = 0;
    log_of(T0, 2500);
    if (run[0]) put_in(run, "a.sdm", made, made_n); else put("a.sdm", made, made_n);
    for (int i = 0; i < 50 && !strstr(r = ask("{\"cmd\":\"state\"}"), "\"now\":1800000002490"); i++) usleep(20000);
    struct mark m;
    CHECK("a run is noted", mark_read(&m, "") && m.helper == pid && m.runs == 1);
    kill(m.guard, SIGKILL);
    kill(pid, SIGKILL);
    waitpid(pid, NULL, 0);
    close(asks);
    fclose(said);
    CHECK("killed with its guard, the logger records on", access(flag, F_OK) == 0);
    pid = helper_of();
    CHECK("... the next helper answers at once", strstr(ask("{\"cmd\":\"state\"}"), "\"log\":\"starting\",\"joined\":false"));
    for (int i = 0; i < 80 && !strstr(r = ask("{\"cmd\":\"state\"}"), "\"log\":\"reading\""); i++) usleep(100000);
    snprintf(at, sizeof at, "%s/%s%sa.sdm", folder, run, run[0] ? "/" : "");
    CHECK("... and reads a run of its own, the other's files gone", strstr(r, "\"log\":\"reading\",\"joined\":false") && access(at, F_OK) != 0);
    close(asks);
    waitpid(pid, NULL, 0);
    fclose(said);
    snprintf(at, sizeof at, "%s/log", dir);
    for (int i = 0; i < 60 && (access(at, F_OK) == 0 || access(mark_file, F_OK) == 0); i++) usleep(100000);
    CHECK("... which ends as any other", access(flag, F_OK) != 0 && access(at, F_OK) != 0 && access(mark_file, F_OK) != 0);
}

/* The logger does not start: said why, and it stays said while the start is tried again. [says]: what it logs at each. */
static void turned_away(const char *says) {
    unlink(flag); unlink(logged);
    follow_close();
    log_phase = LOG_OFF; log_outcome = LOG_STARTING; log_why[0] = 0; log_joined = 0;
    FILE *f = fopen(am, "w");
    fprintf(f, "#!/bin/sh\ncase \"$*\" in *LOG_START*) echo '%s' >> '%s';; esac\n", says ? says : "", logged);
    fclose(f);
    chmod(am, 0755);
    f = fopen(logcat, "w");      /* as logcat does, only what is asked for by time: never by a count of lines */
    fprintf(f, "#!/bin/sh\necho '--------- beginning of main'\ncase \"$*\" in *' -t '*) ;; *' -T '*) cat '%s' 2>/dev/null;; esac\n", logged);
    fclose(f);
    chmod(logcat, 0755);
}

/* The words "state" gives over [ms], each once, joined. */
static const char *words_over(int ms) {
    static char all[200];
    const char *last = "";
    all[0] = 0;
    for (int64_t until = real_mono() + ms; real_mono() < until; usleep(20000)) {
        log_turn();
        const char *w = LOG_WORDS[log_phase == LOG_STARTING ? log_outcome : log_phase];
        if (strcmp(w, last)) { strcat(all, last[0] ? " " : ""); strcat(all, w); last = w; }
    }
    return all;
}

static void refused(void) {
    turned_away("FAIL OTP");
    log_start();
    const char *w = words_over(2000);
    CHECK("a start refused for want of the code asks for it", !strcmp(w, "starting otp"));
    turned_away("Total memory 0.10GB. Not enough space to create logs.");
    log_start();
    w = words_over(FOLLOW_START_MS + FOLLOW_AGAIN_MS + FOLLOW_START_MS + 700);
    CHECK("a start that fails is said once, and stays said while it is tried again", !strcmp(w, "starting failed"));
    CHECK("... with the logger's last line", !strcmp(log_why, "the logger did not start (Total memory 0.10GB. Not enough space to create logs.)"));
    turned_away(NULL);
    log_start();
    w = words_over(FOLLOW_START_MS + 300);
    CHECK("a logger that says nothing", !strcmp(w, "starting failed") && !strcmp(log_why, "the logger did not answer"));
    em_status = "0x0";
    turned_away(NULL);
    log_start();
    w = words_over(FOLLOW_START_MS + 300);
    CHECK("... on a build that wants the code, without the code", !strcmp(w, "starting otp"));
    em_status = "";
    fclose(fopen(flag, "w"));
    log_phase = LOG_STARTING;
    log_turn();
    CHECK("once it runs all that is forgotten", log_phase == LOG_READING && !log_why[0] && log_outcome == LOG_STARTING);
    unlink(flag);
}

int main(int argc, char **argv) {
    signal(SIGCHLD, SIG_DFL);
    snprintf(dir, sizeof dir, "%s/efira-silent-%d", argc > 1 ? argv[1] : "/tmp", (int)getpid());
    snprintf(folder, sizeof folder, "%s/log/cp", dir);
#ifdef __ANDROID__
    snprintf(am, sizeof am, "/data/local/tmp/efira-silent-%d.am", (int)getpid());   /* no file runs from /sdcard */
    snprintf(logcat, sizeof logcat, "/data/local/tmp/efira-silent-%d.logcat", (int)getpid());
#else
    snprintf(am, sizeof am, "%s/am", dir);
    snprintf(logcat, sizeof logcat, "%s/logcat", dir);
#endif
    snprintf(flag, sizeof flag, "%s/on", dir);
    snprintf(logged, sizeof logged, "%s/logged", dir);
    snprintf(mark_file, sizeof mark_file, "%s/mark", dir);
    mkdir(dir, 0770);
    follow_dir = folder;
    snprintf(follow_root, sizeof follow_root, "%s/log", dir);
    follow_buf = malloc(FOLLOW_BUF);
    fclose(fopen(flag, "w"));
    if (argc > 2) {
        /* A capture in writes of 2 MB. */
        fresh(0);
        int in = open(argv[2], O_RDONLY);
        for (ssize_t n; (n = read(in, made, 2 << 20)) > 0; ) {
            put("a.sdm", made, (size_t)n);
            int64_t from = past_next;
            turns(1);
            for (int64_t k = from; k < past_next; k++) puts(past[k % PAST_MOST]);
        }
    } else {
        broadcasts();
        pieces();
        files();
        run_folder();
        heads();
        voice();
        given_back();
        unlink(flag);
        refused();
        helper();
    killed_together("20260101_130000");
    killed_together("");
        puts(failed ? "FAILED" : "all ok");
    }
    follow_close();
    char cmd[800];
    snprintf(cmd, sizeof cmd, "rm -rf '%s' '%s' '%s'", dir, am, logcat);
    system(cmd);
    return failed;
}
