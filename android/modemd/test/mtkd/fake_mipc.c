/* A made-up libmipc.so for running efira-mtkd on any rooted phone: each value set is written to mipc.log in the current
 * folder as "<message> = <value>". With FAKE_MIPC=hang in the environment mipc_init never returns. GPL-3.0. */
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

typedef struct { uint32_t type, value; } Message;

static void say(const char *what, unsigned a, unsigned b) {
    FILE *f = fopen("mipc.log", "a");
    if (!f) return;
    fprintf(f, what, a, b);
    fclose(f);
}

int mipc_init(const char *path) {
    (void)path;
    const char *how = getenv("FAKE_MIPC");
    if (how && !strcmp(how, "hang")) for (;;) pause();
    say("init\n", 0, 0);
    return 0;
}

void mipc_deinit(const char *path) { (void)path; }

void *mipc_msg_init(uint32_t type, uint32_t sim) {
    (void)sim;
    Message *m = calloc(1, sizeof *m);
    m->type = type;
    return m;
}

int mipc_msg_add_tlv(void *message, uint32_t tag, uint32_t length, const void *value) {
    if (tag != 0x100 || length != 4) return -1;
    memcpy(&((Message *)message)->value, value, 4);
    return 0;
}

void mipc_msg_deinit(void *message) { free(message); }
void mipc_msg_set_timeout_once(uint32_t ms) { (void)ms; }

int mipc_msg_sync_timeout_with_cause(void *message, void **answer) {
    Message *m = message;
    say("%u = %u\n", m->type, m->value);
    *answer = calloc(1, sizeof(Message)); /* its value 0: accepted */
    return 0;
}

void *mipc_msg_get_val_ptr(void *message, uint32_t tag, uint32_t *length) {
    if (tag != 0) return NULL;
    if (length) *length = 4;
    return &((Message *)message)->value;
}
