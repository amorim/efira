/* A fake Pixel 11 RIL behind its rild-atci socket, holding the modem's band masks. A command is prefixed by its length
 * (u32 big endian, CR included); the answer is bare text. Strict: a wrong length, a missing CR or a five-field NR mask
 * is refused. Two SIMs, each with its own LTE masks: the one spoken for is named by a property, read with every
 * command. Logs each command to stderr; test/mtkd/run.sh runs efira-mtkd against it. GPL-3.0.
 *   fake_atci <socket path> [deaf]   deaf: the property is ignored */
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/system_properties.h>
#include <sys/un.h>
#include <unistd.h>

static char lte[2][512] = {"154,147,524511,160,66,0,0,0,0,0", "154,147,4,0,0,0,0,0,0,0"};
static char nr[512] = "\"0000009A\",\"00000093\",\"0008006F0000000000000002\",\"080000550000000000003000\"";
/* Only the query answer has a second NR mask; it disappears (equals the first) once a mask is set. */
static char second[512] = "\"080000550000000000001000\"";

static int take(int fd, char *out, size_t size) {
    uint8_t head[4];
    if (recv(fd, head, 4, MSG_WAITALL) != 4) return -1;
    uint32_t n = (uint32_t)head[0] << 24 | (uint32_t)head[1] << 16 | (uint32_t)head[2] << 8 | head[3];
    if (n == 0 || n >= size) return -2;
    if (recv(fd, out, n, MSG_WAITALL) != (ssize_t)n || out[n - 1] != '\r') return -2;
    out[n - 1] = 0;
    return (int)n;
}

static int fields(const char *s) { int n = 1; for (; *s; s++) n += *s == ','; return n; }

int main(int argc, char **argv) {
    if (argc < 2) return 2;
    unlink(argv[1]);
    int server = socket(AF_UNIX, SOCK_STREAM, 0);
    struct sockaddr_un a;
    memset(&a, 0, sizeof a);
    a.sun_family = AF_UNIX;
    snprintf(a.sun_path, sizeof a.sun_path, "%s", argv[1]);
    if (bind(server, (struct sockaddr *)&a, sizeof a) < 0 || listen(server, 2) < 0) { perror(argv[1]); return 1; }
    for (;;) {
        int fd = accept(server, NULL, NULL);
        if (fd < 0) continue;
        char c[600], out[2048] = "\r\nERROR\r\n";
        int n = take(fd, c, sizeof c);
        char told[PROP_VALUE_MAX] = "";
        __system_property_get("debug.efira.atci.sim", told);
        int sim = argc < 3 && atoi(told) == 1;
        fprintf(stderr, "SIM %d: %d %s\n", sim + 1, n, n > 0 ? c : "(bad frame)");
        if (n > 0) {
            if (!strcmp(c, "AT+EPBSE?")) snprintf(out, sizeof out, "\r\n+EPBSE: %s\r\n\r\nOK\r\n", lte[sim]);
            else if (!strcmp(c, "AT+CIMI")) snprintf(out, sizeof out, "\r\n%s\r\n\r\nOK\r\n", sim ? "001029876543210" : "001010123456789");
            else if (!strcmp(c, "AT")) snprintf(out, sizeof out, "\r\nOK\r\n");
            else if (!strcmp(c, "AT+EPBSE=?")) snprintf(out, sizeof out, "\r\n+EPBSE: 154,147,4294967295,255,127,0,0,0,0,0\r\n\r\nOK\r\n");
            else if (!strcmp(c, "AT+EPBSEH?")) snprintf(out, sizeof out, "\r\n+EPBSEH: %s%s%s\r\n\r\nOK\r\n", nr, second[0] ? "," : "", second);
            /* Exactly as the RIL sends it: no line end after the result. */
            else if (!strcmp(c, "AT+EPBSEH=?")) snprintf(out, sizeof out, "\r\n+EPBSEH: \"0000009A\",\"00000093\",\"FFFFFFFF000000FF0000007F\",\"FFFFFFFFFFFFFFFFFFFFFFFF0000000F000000000000000000000000000000000000001B\"\r\n\r\nOK");
            else if (!strncmp(c, "AT+EPBSE=", 9) && fields(c + 9) == 10) { snprintf(lte[sim], sizeof lte[sim], "%s", c + 9); snprintf(out, sizeof out, "\r\nOK\r\n"); }
            else if (!strncmp(c, "AT+EPBSEH=", 10) && fields(c + 10) == 4) { snprintf(nr, sizeof nr, "%s", c + 10); second[0] = 0; snprintf(out, sizeof out, "\r\nOK\r\n"); }
            else if (!strcmp(c, "AT+EMMCHLCK=?")) snprintf(out, sizeof out, "\r\n+CME ERROR: 100\r\n");
        }
        write(fd, out, strlen(out) + (n > 0)); /* including the trailing NUL */
        usleep(300000); /* kept open, as the RIL does */
        close(fd);
    }
}
