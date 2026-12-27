/*
 * efs_test.c: EFS commands, NV items by number, the service programming code and raw packets against the fake modem
 * and scenarios of test/made_up_efs.h, sent through the DCI client (test/qrtr_test.c runs the same over QRTR).
 * Build and run (in android/modemd):
 *   cc -w -I test/host -o /tmp/efs_test test/efs_test.c -lm && /tmp/efs_test
 */
#include <assert.h>
#include <sys/socket.h>
#ifndef SOCK_CLOEXEC
#define SOCK_CLOEXEC 0
#endif
#ifndef SO_PEERCRED
#define SO_PEERCRED 0
struct ucred { int pid, uid, gid; };
#define accept4(a, b, c, d) accept(a, b, c)
#endif
#define main helper_main
#include "../efira-diagd.c"
#undef main
#include "made_up_efs.h"

/* libdiag's side of a command: the packet goes to the modem, the answer comes back through the callback. */
static int modem(int client, unsigned char *req, int n, unsigned char *buf, int cap, void (*reply)(unsigned char *, int, void *), void *cookie) {
    assert(client == 5 && cap >= 8192);
    int length = modem_answers(req, n, buf);
    if (length > 0) reply(buf, length, cookie);
    return DCI_NO_ERROR;
}

int main(void) {
    dci_send = modem;
    sources[SOC].client = 5;
    sources[SOC].open = 1;
    stage();
    reading();
    writing();
    items_by_number();
    alternate_subsystem();
    no_reply();
    long_line();
    assert(!qrtr.on && !qrtr.lookups && !qrtr.sent && qrtr.fd < 0);
    puts("efs_test: ok");
    return 0;
}
