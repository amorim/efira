/* A fake logger daemon's command socket for follow.sh: one NUL-terminated request per connection, the answer
 * "<request>,<value>", as the real daemon has it. Each request goes to <dir>/emd.log; silent_log_path,<base> also
 * leaves <base> in <dir>/path for the fake logger's app. It exits after a minute without a connection so a test that
 * crashed leaves nothing behind. GPL-3.0. */
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

static volatile sig_atomic_t stop = 0;

static void on_signal(int sig) { (void)sig; stop = 1; }

static int64_t mono_ms(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (int64_t)t.tv_sec * 1000 + t.tv_nsec / 1000000;
}

static void put(const char *dir, const char *name, const char *data, size_t size) {
    char path[512];
    if (snprintf(path, sizeof path, "%s/%s", dir, name) >= (int)sizeof path) return;
    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (fd < 0) return;
    if (write(fd, data, size) != (ssize_t)size) { /* the test sees the file is short */ }
    close(fd);
}

static void append(const char *dir, const char *text) {
    char path[512];
    if (snprintf(path, sizeof path, "%s/emd.log", dir) >= (int)sizeof path) return;
    int fd = open(path, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0644);
    if (fd < 0) return;
    if (write(fd, text, strlen(text)) < 0 || write(fd, "\n", 1) < 0) { /* the test reads what it got */ }
    close(fd);
}

int main(int argc, char **argv) {
    if (argc < 3) return 2;
    const char *name = argv[1], *dir = argv[2];
    signal(SIGPIPE, SIG_IGN);
    signal(SIGTERM, on_signal);
    signal(SIGINT, on_signal);
    signal(SIGHUP, on_signal);
    if (mkdir(dir, 0777) != 0 && errno != EEXIST) return 3;
    char pid[32];
    int pn = snprintf(pid, sizeof pid, "%d\n", (int)getpid());
    put(dir, "pid", pid, (size_t)pn);
    int srv = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (srv < 0) return 4;
    struct sockaddr_un a;
    memset(&a, 0, sizeof a);
    a.sun_family = AF_UNIX;
    size_t n = strlen(name);
    if (n > sizeof a.sun_path - 2) return 4;
    memcpy(a.sun_path + 1, name, n);
    if (bind(srv, (struct sockaddr *)&a, (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + n)) < 0 || listen(srv, 8) < 0) return 4;
    int64_t last = mono_ms();
    while (!stop) {
        struct pollfd pf = {srv, POLLIN, 0};
        int ready = poll(&pf, 1, 200);
        if (ready < 0 && errno != EINTR) break;
        if (ready == 0) {
            if (mono_ms() - last > 60000) break;
            continue;
        }
        int fd = accept4(srv, NULL, NULL, SOCK_CLOEXEC);
        if (fd < 0) continue;
        last = mono_ms();
        char req[1024];
        size_t got = 0;
        while (got < sizeof req - 1) {
            struct pollfd cf = {fd, POLLIN, 0};
            if (poll(&cf, 1, 1000) <= 0) break;
            ssize_t r = read(fd, req + got, sizeof req - 1 - got);
            if (r <= 0) break;
            got += (size_t)r;
            if (memchr(req, 0, got)) break;
        }
        got = strnlen(req, sizeof req - 1);
        req[got] = 0;
        if (!got) { close(fd); continue; }
        append(dir, req);
        if (!strncmp(req, "silent_log_path,", 16)) {
            const char *base = req + 16;
            if (strcmp(base, "/data") != 0) put(dir, "path", base, strlen(base));
        }
        char reply[1200];
        int rn = snprintf(reply, sizeof reply, "%s,1", req);
        if (rn > 0) {
            if (rn >= (int)sizeof reply) rn = (int)sizeof reply - 1;
            if (write(fd, reply, (size_t)rn) < 0) { /* the helper sees no answer */ }
        }
        close(fd);
        if (strcmp(req, "silent_log_path,/data") == 0) break;
    }
    close(srv);
    return 0;
}
