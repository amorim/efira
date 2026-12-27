/*
 * efira-unisocat — AT commands as the shell user without root, through the phone's log service (GPL-3.0, like the app).
 *
 * The log service (`/system_ext/bin/log_service`) listens on the abstract socket `hidl_common_socket`, looks its clients
 * up by process name and forwards "miscserver sendAt <phoneId> <command>" to the vendor log HAL
 * (`vendor.sprd.hardware.log.ILogControl`), which talks to `srtd` (`miscserver`) and its AT channel. The shell may
 * connect to the service (`log_service` socket) by policy; this helper takes one of the service's client process names
 * (`PR_SET_NAME`) before connecting. `srtd` accepts the HAL's process name.
 *
 * Spoken over stdin/stdout like the other helpers: one JSON line each way.
 *   {"cmd":"version"}                       -> {"ok":true,"version":"1"}
 *   {"cmd":"at","slot":0,"line_hex":"..."}  -> {"ok":true,"hex":"<raw modem reply>"}
 *                                           -> {"ok":false,"error":"..."}
 * Each AT command opens a connection to `hidl_common_socket`, writes "miscserver sendAt <slot> <command>", waits for
 * the reply (up to RESPONSE_MS, stopping at an AT verdict or a short quiet gap) and closes it. If the service closes a
 * connection without data (its client-name check refused it), the next known client name is tried.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#define VERSION "1"
#define LOG_SOCKET "hidl_common_socket"
#define RESPONSE_MS 3000
#define QUIET_MS 120
#define MAX_COMMAND 1024
#define MAX_REPLY 8192
#define MAX_REQUEST 2048

static int64_t mono_ms(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (int64_t)t.tv_sec * 1000 + t.tv_nsec / 1000000;
}

static int utf8_put(char *out, size_t cap, size_t *at, unsigned cp) {
    if (cp < 0x80) {
        if (*at + 1 > cap) return -1;
        out[(*at)++] = (char)cp;
    } else if (cp < 0x800) {
        if (*at + 2 > cap) return -1;
        out[(*at)++] = (char)(0xC0 | (cp >> 6));
        out[(*at)++] = (char)(0x80 | (cp & 0x3F));
    } else {
        if (*at + 3 > cap) return -1;
        out[(*at)++] = (char)(0xE0 | (cp >> 12));
        out[(*at)++] = (char)(0x80 | ((cp >> 6) & 0x3F));
        out[(*at)++] = (char)(0x80 | (cp & 0x3F));
    }
    return 0;
}

/* A string field of a flat JSON object; only the escapes JSONObject may write are needed. */
static int json_string(const char *json, const char *key, char *out, size_t cap) {
    char pat[64];
    if (snprintf(pat, sizeof pat, "\"%s\"", key) >= (int)sizeof pat) return -1;
    const char *p = strstr(json, pat);
    if (!p) return -1;
    p += strlen(pat);
    while (*p == ' ' || *p == '\t') p++;
    if (*p++ != ':') return -1;
    while (*p == ' ' || *p == '\t') p++;
    if (*p++ != '"') return -1;
    size_t at = 0;
    while (*p && *p != '"') {
        unsigned char c = (unsigned char)*p++;
        if (c == '\\') {
            char e = *p++;
            if (!e) return -1;
            switch (e) {
                case '"': c = '"'; break;
                case '\\': c = '\\'; break;
                case '/': c = '/'; break;
                case 'b': c = '\b'; break;
                case 'f': c = '\f'; break;
                case 'n': c = '\n'; break;
                case 'r': c = '\r'; break;
                case 't': c = '\t'; break;
                case 'u': {
                    unsigned cp = 0;
                    for (int k = 0; k < 4; k++) {
                        if (*p < '0' || (!(*p >= '0' && *p <= '9') && !(*p >= 'a' && *p <= 'f') && !(*p >= 'A' && *p <= 'F'))) return -1;
                        cp = (cp << 4) | (unsigned)(*p <= '9' ? *p - '0' : (*p | 32) - 'a' + 10);
                        p++;
                    }
                    if (utf8_put(out, cap ? cap - 1 : 0, &at, cp) != 0) return -1;
                    continue;
                }
                default: return -1;
            }
        }
        if (at + 1 >= cap) return -1;
        out[at++] = (char)c;
    }
    if (*p != '"') return -1;
    if (cap) out[at] = '\0';
    return (int)at;
}

static int json_int(const char *json, const char *key, int *out) {
    char pat[64];
    if (snprintf(pat, sizeof pat, "\"%s\"", key) >= (int)sizeof pat) return -1;
    const char *p = strstr(json, pat);
    if (!p) return -1;
    p += strlen(pat);
    while (*p == ' ' || *p == '\t') p++;
    if (*p++ != ':') return -1;
    while (*p == ' ' || *p == '\t') p++;
    char *end;
    long v = strtol(p, &end, 10);
    if (end == p) return -1;
    *out = (int)v;
    return 0;
}

static int hex_value(int c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
}

static int hex_decode(const char *hex, char *out, size_t cap, size_t *out_len) {
    size_t n = strlen(hex), at = 0;
    if (n % 2 != 0) return -1;
    for (size_t i = 0; i < n; i += 2) {
        int h = hex_value((unsigned char)hex[i]), l = hex_value((unsigned char)hex[i + 1]);
        if (h < 0 || l < 0 || at + 1 >= cap) return -1;
        char c = (char)((h << 4) | l);
        if (c == '\0') return -1;
        out[at++] = c;
    }
    out[at] = '\0';
    *out_len = at;
    return 0;
}

static void json_escape(char *out, size_t cap, const char *src) {
    size_t at = 0;
    for (; *src && at + 1 < cap; src++) {
        unsigned char c = (unsigned char)*src;
        if (c == '"' || c == '\\') {
            if (at + 2 >= cap) break;
            out[at++] = '\\';
            out[at++] = (char)c;
        } else if (c == '\n') {
            if (at + 2 >= cap) break;
            out[at++] = '\\';
            out[at++] = 'n';
        } else if (c == '\r') {
            if (at + 2 >= cap) break;
            out[at++] = '\\';
            out[at++] = 'r';
        } else if (c == '\t') {
            if (at + 2 >= cap) break;
            out[at++] = '\\';
            out[at++] = 't';
        } else if (c < 0x20) {
            if (at + 6 >= cap) break;
            int wrote = snprintf(out + at, cap - at, "\\u%04x", c);
            if (wrote < 0) break;
            at += (size_t)wrote;
        } else {
            out[at++] = (char)c;
        }
    }
    out[at] = '\0';
}

static void say(int ok, const char *hex, const char *error) {
    if (ok) {
        printf("{\"ok\":true,\"hex\":\"%s\"}\n", hex ? hex : "");
    } else {
        char escaped[1024];
        json_escape(escaped, sizeof escaped, error ? error : "unknown error");
        printf("{\"ok\":false,\"error\":\"%s\"}\n", escaped);
    }
    fflush(stdout);
}

static int connect_abstract(const char *name) {
    int fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd < 0) return -1;
    fcntl(fd, F_SETFD, FD_CLOEXEC);
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof addr);
    addr.sun_family = AF_UNIX;
    size_t n = strlen(name);
    if (n + 1 > sizeof addr.sun_path) {
        close(fd);
        errno = ENAMETOOLONG;
        return -1;
    }
    addr.sun_path[0] = '\0';
    memcpy(addr.sun_path + 1, name, n);
    socklen_t len = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + n);
    if (connect(fd, (struct sockaddr *)&addr, len) != 0) {
        int saved = errno;
        close(fd);
        errno = saved;
        return -1;
    }
    return fd;
}

static int write_all(int fd, const char *data, size_t len) {
    size_t sent = 0;
    while (sent < len) {
        ssize_t w = write(fd, data + sent, len - sent);
        if (w > 0) {
            sent += (size_t)w;
        } else if (w < 0 && errno == EINTR) {
            continue;
        } else {
            return -1;
        }
    }
    return 0;
}

static int is_verdict_line(const char *line, size_t len) {
    while (len && (*line == ' ' || *line == '\t')) { line++; len--; }
    while (len && (line[len - 1] == ' ' || line[len - 1] == '\t')) len--;
    if (len == 2 && memcmp(line, "OK", 2) == 0) return 1;
    if (len == 5 && memcmp(line, "ERROR", 5) == 0) return 1;
    if (len >= 10 && memcmp(line, "+CME ERROR", 10) == 0) return 1;
    if (len >= 10 && memcmp(line, "+CMS ERROR", 10) == 0) return 1;
    if (len >= 6 && memcmp(line, "ERROR:", 6) == 0) return 1;
    return 0;
}

/* True once the bytes read contain a terminated final-result line. */
static int reply_complete(const char *data, size_t len) {
    size_t start = 0;
    for (size_t i = 0; i < len; i++) {
        if (data[i] == '\n' || data[i] == '\r') {
            if (i > start && is_verdict_line(data + start, i - start)) return 1;
            start = i + 1;
        }
    }
    return 0;
}

static void hex_encode(const char *src, size_t len, char *out) {
    static const char digits[] = "0123456789abcdef";
    for (size_t i = 0; i < len; i++) {
        unsigned char c = (unsigned char)src[i];
        out[i * 2] = digits[c >> 4];
        out[i * 2 + 1] = digits[c & 15];
    }
    out[len * 2] = '\0';
}

/* One command through the log service; returns 0 and the raw reply in [out], or -1 with [why]. */
static int at_through_service(int slot, const char *command, char *out, size_t cap, size_t *out_len, char *why, size_t why_cap) {
    /* Client process names the log service admits (15 characters each, as `/proc/<pid>/status` shows them). */
    static const char *const CLIENTS[] = {
        "rd.engineermode", "validationtools", "spreadtrum.sgps", "om.sprd.autoslt", "om.sprd.runtime", "sprd.logmanager",
    };
    char request[MAX_REQUEST];
    int n = snprintf(request, sizeof request, "miscserver sendAt %d %s", slot, command);
    if (n < 0 || n >= (int)sizeof request) {
        snprintf(why, why_cap, "AT command too long");
        return -1;
    }
    int connected = 0;
    for (size_t c = 0; c < sizeof CLIENTS / sizeof CLIENTS[0]; c++) {
        prctl(PR_SET_NAME, (unsigned long)CLIENTS[c], 0, 0, 0);
        int fd = connect_abstract(LOG_SOCKET);
        if (fd < 0) {
            if (!connected) snprintf(why, why_cap, "log service socket: %s", strerror(errno));
            return -1;
        }
        connected = 1;
        if (write_all(fd, request, (size_t)n) != 0) {
            int saved = errno;
            close(fd);
            snprintf(why, why_cap, "log service write: %s", strerror(saved));
            return -1;
        }
        size_t at = 0;
        int failed = 0, timed_out = 0;
        int64_t deadline = mono_ms() + RESPONSE_MS;
        int64_t quiet = 0;
        for (;;) {
            int64_t now = mono_ms();
            int64_t rem = deadline - now;
            if (rem <= 0) { timed_out = 1; break; }
            if (at && quiet) {
                int64_t q = quiet - now;
                if (q <= 0) break;
                if (q < rem) rem = q;
            }
            struct pollfd pfd = { .fd = fd, .events = POLLIN };
            int r = poll(&pfd, 1, (int)rem);
            if (r < 0) {
                if (errno == EINTR) continue;
                failed = 1;
                break;
            }
            if (r == 0) {
                if (at && quiet) break;
                continue;
            }
            if (pfd.revents & (POLLIN | POLLHUP)) {
                if (at + 1 >= cap) { failed = 1; break; }
                ssize_t got = read(fd, out + at, cap - 1 - at);
                if (got > 0) {
                    at += (size_t)got;
                    if (reply_complete(out, at)) break;
                    quiet = mono_ms() + QUIET_MS;
                    continue;
                }
                if (got == 0) break;
                if (errno == EINTR) continue;
                failed = 1;
                break;
            }
            if (pfd.revents & (POLLERR | POLLNVAL)) { failed = 1; break; }
        }
        close(fd);
        if (at > 0) {
            out[at] = '\0';
            *out_len = at;
            return 0;
        }
        if (failed) {
            snprintf(why, why_cap, "log service read failed");
            return -1;
        }
        if (!timed_out) {
            /* The service closed without data: this process name was refused. Try the next one. */
            continue;
        }
        snprintf(why, why_cap, "log service gave no answer");
        return -1;
    }
    if (!connected) snprintf(why, why_cap, "log service is not reachable");
    else snprintf(why, why_cap, "log service refused the helper (no admitted client process name)");
    return -1;
}

int main(void) {
    char *line = NULL;
    size_t line_cap = 0;
    for (;;) {
        ssize_t got = getline(&line, &line_cap, stdin);
        if (got < 0) break;
        while (got > 0 && (line[got - 1] == '\n' || line[got - 1] == '\r')) line[--got] = '\0';
        char cmd[16];
        if (json_string(line, "cmd", cmd, sizeof cmd) < 0) {
            say(0, NULL, "missing cmd");
            continue;
        }
        if (strcmp(cmd, "version") == 0) {
            printf("{\"ok\":true,\"version\":\"" VERSION "\"}\n");
            fflush(stdout);
            continue;
        }
        if (strcmp(cmd, "at") != 0) {
            say(0, NULL, "unknown command");
            continue;
        }
        int slot = -1;
        char hex[MAX_COMMAND * 2 + 16];
        if (json_int(line, "slot", &slot) != 0 || slot < 0 || slot > 1) {
            say(0, NULL, "bad slot");
            continue;
        }
        if (json_string(line, "line_hex", hex, sizeof hex) < 0) {
            say(0, NULL, "missing command");
            continue;
        }
        char command[MAX_COMMAND + 1];
        size_t command_len = 0;
        if (hex_decode(hex, command, sizeof command, &command_len) != 0) {
            say(0, NULL, "bad command encoding");
            continue;
        }
        char reply[MAX_REPLY];
        size_t reply_len = 0;
        char why[256];
        if (at_through_service(slot, command, reply, sizeof reply, &reply_len, why, sizeof why) != 0) {
            say(0, NULL, why);
            continue;
        }
        static char encoded[MAX_REPLY * 2 + 1];
        hex_encode(reply, reply_len, encoded);
        say(1, encoded, NULL);
    }
    free(line);
    return 0;
}
