/*
 * efira-mtkd — the Efira app's root helper for a MediaTek modem (Dimensity, Helio). GPL-3.0, like the app.
 *
 *   efira-mtkd -uid <app uid> [-name <abstract socket name>]
 *
 * On a Helio the vendor's md_monitor service is the more useful path: this helper creates a narrowly scoped monitor
 * session, subscribes to EM_EL1_STATUS_IND and receives its traps over a private abstract socket. The message body is
 * the same md1_mdmlayout-described primitive the classic
 * trace carries, so both paths feed the same decoder. If md_monitor is absent or refuses the session, the helper falls
 * back to the logger below.
 *
 * The modem's log. A MediaTek phone's own logger (init service emdlogger1) writes the modem log to the USB serial port
 * /dev/ttyGS3 in its "deep" (PC tool) mode. This helper puts a pseudo terminal in place of that port (/dev/ttyGS3
 * renamed to /dev/ttyGS3.bak, a symlink to the terminal's slave in its place, with the port's owner and mode) and
 * tells the logger over its socket @com.mediatek.mdlogger.socket1 to start: commands are NUL-terminated strings, the
 * answer is "<command>,<result>". The logger's output then comes out of the terminal's master. Newer modems behind the
 * wwan driver expose the log as a device of their own (/dev/wwanD0MDLog, read while the vendor's collector mdl_coll
 * is stopped). On exit the logger is paused, the port restored, the log level lowered, the collector restarted.
 * Once the log flows, the helper talks to the modem's logging agent. Both ways the bytes are frames: u32 0x10EFCAAC,
 * u32 payload length, u32 kind (0x10 = data; this helper writes 0xA010), u32 the XOR of the three; a data frame's
 * payload is records, each u8 type + u24 length (header included). A request is record 0x17 (8 bytes: 17 08 00 00
 * AC DB CF E5) followed by record 0x12: 12 bytes (0x12, u24 length, 0, sequence, request type, 0, u32 the sum of the
 * first two words) and its payload; the answer is a record 0x12 with a 20-byte header.
 * Start sequence: the phone's own log filter (md1_filter from its partition, via the vendor's libccci_util_sys.so) is
 * sent as is; request 1 (version: hardware and software names); for filter kind 3 (the trace) request 5 (the ID
 * ranges) and request 7 (a range's bitmap) with every bit off; for kinds 4 (OTA), 0 (event) and 1 (record) the same
 * with the ID tables of efira-mtkd-ids.h on; request 3 (flush).
 * What comes is split into records and kept: an ICD record (type 0x11, body from byte 20; type 0x20, from byte 16;
 * u16 logcode at byte 6) the last of each logcode, and event / OTA records (and unknown record types) in a ring as
 * they pass. The app does not decode them yet: they go to its debug archive. The last RING_BYTES of the raw log are
 * kept too. From v18 over-the-air messages (trace records, type 0x15) are extracted from the log and handed on like
 * the classic trace's ({"cmd":"ota"}, with the channel the record names).
 * A 5G modem (Dimensity) is read by its log first, md_monitor only where no agent answers; a Helio the other way round.
 *
 * The modem's AT channel (for forcing: +ERAT, +EPBSE / +EPBSEH, +EMMCHLCK): the ATCI daemon's socket
 * /dev/socket/adb_atci_socket (its service atcid-daemon-u is started meanwhile if it was not running), else the RIL's
 * /dev/radio/pttynwcmd, else /dev/ttyC0. A command goes as the app wrote it, with CR; the answer is everything up to
 * the final result (OK, ERROR, +CME ERROR …).
 * A Pixel with a MediaTek modem (Pixel 11) has none of these daemons: there the RIL's own ATCI socket
 * /dev/socket/rild-atci takes the command behind its length (u32, big endian, CR included) and answers with bare
 * text. Untested; on other phones it is tried last.
 *
 * The app asks over an abstract socket, one JSON line each way, only from its own uid (SO_PEERCRED):
 *
 *   {"cmd":"version"}                 → {"ok":true,"version":"29","mode":"monitor|pty|wwan|none","at":"<path>",
 *                                        "atsim":"<the slot the RIL's sockets are set to, empty: the first>","error":"…"}
 *   {"cmd":"state"}                   → {"ok":true,"mode":…,"bytes":<log bytes so far>,"age":<ms since the last>,
 *                                        "rate":<bytes/s>,"emd":[{"cmd":"…","reply":"…"},…],"error":"…"}
 *   {"cmd":"raw","since":N,"max":M}   → {"ok":true,"from":F,"next":G,"hex":"…"} (the log from byte N, or the oldest kept)
 *   {"cmd":"at","line":"AT+ERAT?"}    → {"ok":true,"reply":"…","final":"OK"}  /  {"ok":false,"error":"…"}
 *   {"cmd":"at","line":"…","sim":1}   → the same for the other SIM's side of the modem (v28; see "The other SIM" below)
 *   {"cmd":"rtp"}                     → {"ok":true,"seen":<IMS packets>,"rtp":<RTP among them>,"now":<wall ms, v81>,
 *                                        "streams":[{"stack":…,"ssrc":…,"pt":…,
 *                                        "kind":…,"n":<packets>,"bytes":<their payload>,"first":<seq>,"last":<seq>,"cycles":…,
 *                                        "ts":<RTP time of the last>,"span":<ms first to last>,"age":<ms since the last>},…],
 *                                        "sample":"<the last RTP record, hex>"}  (v29; see "A call's packets" below)
 *   {"cmd":"records"[,"codes":[…]]}   → {"ok":true,"records":[{"c":<logcode>,"t":<type>,"n":<count>,"age":ms,"hex":"…"},…]}
 *                                        (v17: only these logcodes; LTE and NR (0x7xxx, 0x9xxx) each of its last sixteen records,
 *                                        v21: the scheduler's (0x9009, 0x700A) last forty-eight, v24: 0x900C's as well)
 *   {"cmd":"recent","since":N[,"codes":[…]]} → {"ok":true,"last":M,"msgs":[{"n":…,"t":<ms>,"hex":"…"},…]}
 *                                        (v23: the SIP messages among them, records 0x13 by their message's number; v24: the IMS
 *                                        registration's, which "records" has the last of as well)
 * The messages over the air (an agent's log; without an agent a Helio's classic trace, read by the modem's own
 * md1_mdmlayout — see "The classic trace" below — whose engineering messages come too):
 *   {"cmd":"ota","since":N}           → {"ok":true,"last":M,"msgs":[{"n":…,"t":<wall ms>,"id":<trace>,"mod":…,"ch":<OTA id>,
 *                                        "pre":"<its parameters>","hex":"…"},…]}  (ch, pre: an agent's log, v18;
 *                                        ch also of a Helio's, v39)
 *   {"cmd":"em","ids":[16370,…]}      → {"ok":true,"em":[{"m":<message id>,"mod":<source module>,"age":ms,"hex":"…"},…]}
 *   {"cmd":"emlog","since":N}         → {"ok":true,"last":M,"msgs":[{"n":…,"t":<wall ms>,"m":…,"mod":…,"hex":"…"},…]}
 *                                        (engineering messages of up to 512 bytes, each as it came)
 * "state" also says what the modem answered at the start: "hw", "sw", "ups", "start" (the filters, in words), the
 * start's last step ("step", v67: while "started" is false, what it is busy with), and
 * "frames", "records", "codes" (distinct logcodes), "types" ({"<record type>":count}); without root "pls", "pls_files", "pls_told".
 *
 * The raw stream (v27), as in the Qualcomm and Shannon helpers (stream_ring.h):
 *   {"cmd":"diag","since":N[,"all":true]} → {"ok":true,"level":L,"last":M,"more":bool,"lost":K,"dropped":-1,"bytes":B} and
 *                                        right after the line B bytes of entries [u8 kind][u8 0][i64 wall ms][u32 length][bytes]:
 *     0x70  a data frame record as it came (u8 type, u24 length …): ICD 0x11 / 0x20, engineering 0x13, 0x14, the
 *           over-the-air ones among 0x15; not the text traces (most of 0x15), the agent's answers 0x12 or the request
 *           marks 0x17 (level 1: about 40 KB/s on a Dimensity 8400);
 *     0x71  the log's bytes as read, every frame of every kind, L1's too (nine tenths of it) (level 2: about 6 MB/s
 *           there);
 *     0x72  an md_monitor trap as it came (its records [u8 kind][u32 length][data]), at both levels: that path gives
 *           no more;
 *     0x73  a record found in the classic trace (its head 20 <0|1> <u16 length> <4 bytes>, then its body) (level 1).
 *   {"cmd":"diag","on":false}         → {"ok":true,"level":0}. Off, or no "diag" for STREAM_IDLE_MS: the ring is freed.
 *   The modem's filters stay those set at the start: level 2 is everything they let through.
 *
 * The modem's NVRAM (v32; v33 writes as well), read and written through the modem's own NVRAM task: the app composes
 * the request from the modem's database and the helper only carries it; a write carries the record (up to 64 KB).
 *   {"cmd":"mddb"}                    → {"ok":true,"path":…,"size":N,"images":…}: the database, beside the helper (see
 *                                        restore_database)
 *   {"cmd":"nvram","dhl":C,"hex":"…","cnf":M,"module":D,"access":A[,"modfilter":F,"sapfilter":G,"sap":S]}
 *                                     → {"ok":true,"hex":"<the confirm's record>"} or {"ok":false,"error":…}: DHL
 *                                        command C (the database's DHL_CMD_INJECT_ILM) with the message "hex"; the
 *                                        confirm is message M passing from module D to module D (a request sent from
 *                                        the NVRAM module to itself is answered to it, so only the log sees the
 *                                        answer) whose local parameters carry access byte A after their 4-byte header.
 *                                        Waits up to 6 s (the app gives up on an answer after 8). F and G: the partial
 *                                        filter commands that let module D and SAP S into the log, sent once per log.
 *
 * The band combinations the modem supports (v68), as its log has them while it builds its capabilities; the app names what
 * to keep, by the numbers of the modem's database:
 *   {"cmd":"combos","since":N,"dhl":D,"messages":[…],"module":T,"traces":[…]}
 *                                     → {"ok":true,"lost":K,"last":M,"more":bool,"msgs":[{"n":…,"t":<wall ms>,"hex":"…"},…]}:
 *                                        messages to module D (the logging task), LTE's lists, and text traces, NR's, by their
 *                                        ids: T (SIM 1's task) × 2^20 + each of "traces". The phone's default filter
 *                                        lets both through, so nothing is sent to the modem for them. Above all not DHL
 *                                        command 43 (SET_PARTIAL_PS_TRC_FILTER): MOLY.NR17.R2 stores its value at an odd
 *                                        address for an even task and stops with a fatal error.
 *                                        Kept whole, the newest COMBO_BYTES of them; answered up to COMBO_ANSWER at a time.
 *   {"cmd":"database"}                → without root: {"ok":true,"bytes":B} and B bytes, the database beside the log being read
 *
 * With nobody asking for IDLE_MS, the logger is paused, everything restored, and the helper exits.
 *
 * Without root (v41): efira-mtkd -follow <the logger's folder>, run as the shell user. That user owns the folder the
 * phone's logger writes its files to, but reaches neither the modem's ports nor the logger's socket: the logger is
 * started and stopped through its app's broadcast, and the log is read out of the file as it grows, about half a second
 * late. The same requests, one JSON line each way, come on stdin and are answered on stdout; the AT channel and the
 * filters are refused; the database is read beside the log and the NVRAM is exchanged through the filter and log
 * (v74). See "The logger's own files" below. The logger's filter is a file the user chooses
 * once and this helper writes (v43, "The logger's filter"); "state" then has "filter": "making" (no file to choose yet),
 * "selecting" (the helper is choosing its file through the logger's Dynamic Settings, v46), "phone" (the phone's own
 * set), "other" (another file, named in "filter_name"), "setting", "full", "silent" (the modem did not take it) or
 * "unable". Where a Helio's order takes one recording on the public storage (v50, "An order lent a public log" below):
 * "once" (it can be made), "asking" (the logger warns the person of that storage), and
 *   {"cmd":"order_start"}             → {"ok":true|false}: it is begun, if "filter" is "once"
 * Where only copies of that folder can be had (v89, -pieces <folder> in place of -follow; "The log in pieces" below),
 * {"cmd":"state","raw":0|1|2} reads what has come; "state" has "pieces":true, "piece" (the last one read) and "left" (there is
 * more to read: ask again), and "records" and "past" answer as for the flushes (v61). -gone <component>: the app's receiver to
 * call once this helper is gone, however it went.
 * A modem without the agent (v44): its classic trace is read by what the modem's database beside the log tells ("A modem
 * without the agent, without root"). "state" has "layout": "making", "ready" or "missing" ("layout_why"), and
 *   {"cmd":"layout"}                  → {"ok":true,"bytes":N} and right after the line that text, as md1_mdmlayout has it
 * A logger that did not answer the broadcast (v45): "state" has "no_file":true, the folder is looked at all the same, and
 *   {"cmd":"log_start"}               → {"ok":true}: it is asked once more, LOGGER_WAKE_MS later (its app was just opened)
 * -logger <package> names the logger's app where it is not com.debug.loggerui; "none" (v47): the maker left it out, and
 * the log is only waited for, begun by hand in the maker's own menu.
 * What differs between makers and Android versions is told by the app (v47, "The logger's own files" below):
 *   -follow, given several times: every folder the log may be in; '*' stands for one name on the way (a memory card's);
 *   -public <kind>: the logger writes to the public storage, by its own name for it; it is told to use the closed folder
 *     before each start and given <kind> back afterwards;
 *   -asks: it asks the person on the screen before it writes: "state" has "asks":true until its file comes;
 *   -lends <kind> (v50): its name for a public storage it can be told to use for one recording, where no filter can be chosen;
 *   -end (v90): only what helpers before this one left behind is ended, and said in a line.
 * "closed":true in "state": this firmware does not let the shell user into the logger's folder, so it is not started.
 * The logger is stopped and set back once the helper has gone, by a process it leaves; where both were killed at once, by the
 * next helper (v90, "What a run leaves to be done" below). While a recording of its goes on, "state" has "run", the file that is
 * noted in, and "stops", the commands that stop the logger in its mode at hand (v91): an app left alone with it can send them.
 * A firmware that keeps the shell user out of the logger's folder while its app may read it (v51): the helper has the
 * app copy the growing log into shared storage through its Dynamic Settings, and reads that copy; see "The logger's
 * files through its app" below. "state" then has "bridge":true.
 * Where the logger's daemon takes its path from the shell user (v52), the helper tells it to write in shared storage
 * instead (silent_log_path), starts it there and gives the daemon its path back on leaving; see "The logger's files in
 * shared storage" below. Where the shell user cannot reach the daemon's socket (v53), the logger's app sends it through
 * its ADB command receiver instead (cmd_name), and sends the path back the same way. "state" has
 * "redirect":{"tried","ok","via","step","errno","reply","dir","app":{"tried","sent","result"}}.
 * Where a customer load pins set_storage_path to /data (ro.vendor.customer_logpath), the SD mode writes only there
 * whatever silent_log_path says (v56): the daemon's PLS mode (setauto,3, deep_start,3) copies a file for each log_flush
 * into silent_log_path. The helper sends that path for every flush (StopPolling clears it), reads and deletes each
 * file from shared storage; see "The logger's files through its PLS flushes" below. "state" has "pls", "pls_files" and
 * "pls_told" (how many of the files were known by their renaming, v80) and "pls_lag" (how old the newest record of the last
 * one was when it had been read, ms, v81). A file is there every 2.5 s; to have it at once (v81):
 *   {"cmd":"await","unless":N,"wait":ms}  → {"ok":true,"came":bool}: answered when "now" of "records" is no longer N, or after
 *                                        "wait" ms.
 * In that mode the modem gets the helper's filter by a command of the daemon's own (v78), not by a choice in filter_config,
 * which the daemon loses at the first flush (see "The filter of a PLS log" below).
 */
#include <dirent.h>
#include <dlfcn.h>
#include <pthread.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pty.h>
#include <signal.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#ifdef __ANDROID__
#include <sys/inotify.h>    /* a computer that reads raw logs with this file has none */
#endif
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <sys/xattr.h>
#include <sys/system_properties.h>
#include <sys/un.h>
#include <termios.h>
#include <time.h>
#include <unistd.h>

#include "efira-mtkd-ids.h"
#include "stream_ring.h"
#include "mtk_mddb.h"
#define STREAM_IDLE_MS 20000

#define VERSION "91"
/* (Names can be overridden at build time: test/mtkd runs the helper against a fake logger.) */
#ifndef GS_PORT
#define GS_PORT "/dev/ttyGS3"
#define LOCK_FILE "/dev/efira-mtkd.lock"
#define MDM_SOCKET "com.mediatek.mdmonitor.command"
#endif
#ifndef EMD_SOCKET
#define EMD_SOCKET "com.mediatek.mdlogger.socket1"
#endif
#ifndef RIL_ATCI
#define RIL_ATCI "/dev/socket/rild-atci"
#endif
/* Which SIM the RIL's sockets speak for: a slot from 0, unset for the first. The RIL reads it with every command. */
#ifndef RIL_ATCI_SIM
#define RIL_ATCI_SIM "persist.vendor.service.atci.sim"
#endif
#define GS_BACKUP GS_PORT ".bak"
#define EMD_SERVICE "emdlogger1"
#ifndef WWAN_LOG
#define WWAN_LOG "/dev/wwanD0MDLog"
#endif
#define WWAN_SERVICE "mdl_coll"
#define ATCI_SOCKET "/dev/socket/adb_atci_socket"
#define ATCI_SERVICE "atcid-daemon-u"
#define MDM_SERVICE "md_monitor"
#define MDM_SECRET "GnoOEMrMmamimToNKdTReA"
#define IDLE_MS 20000
#define LINE_BYTES (160 * 1024)
#define NVRAM_MESSAGE_BYTES (0xFFFF + 1024)
#define RING_BYTES (4 << 20)
#define MAX_CLIENTS 4
#define MAX_EMD 24
/* Shorter than the app's 8 s wait for an answer, so the app learns why none came. */
#define AT_TIMEOUT_MS 7000
/* A logger answer without its own terminator is complete after this long without more. */
#define EMD_QUIET_MS 150
/* Time each stop command may take, and how long to wait for the previous helper. */
#define STOP_MS 1500
#define PREVIOUS_MS 60000
/* An agent-answered modem's log never pauses this long: the logger is restarted, at most this often. */
#define STALL_MS 30000
#define RESTART_MS 60000
#define MAX_RESTARTS 5

static volatile sig_atomic_t quit = 0;

/* Told to exit: anything waiting on the logger, the modem or md_monitor stops waiting at once (on a Dimensity 8400 a
 * start cut short after 4 s ran on for a minute holding its socket, so the next helper could not start).
 * [stopping]: the restore steps do wait, briefly. */
static volatile int stopping = 0;
static int aborted(void) { return quit && !stopping; }

/* The filter image sent (-filter: another of the modem's, e.g. md1_filter_PLS_PS_ONLY, the protocol stack without
 * L1), whether the engineering-message filter md1_emfilter follows it (-em), whether a log without an agent continues
 * (-keep), and a file the log is also written to (-dump; for working out formats, unused by the app). */
static const char *filter_name = "md1_filter";
static int em_filter = 0, keep_log = 0, dump_fd = -1;

static int64_t mono_ms(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (int64_t)t.tv_sec * 1000 + t.tv_nsec / 1000000;
}

/* Wall-clock ms: signalling timestamps, as the other helpers give theirs. */
static int64_t wall_ms(void) {
    struct timespec t;
    clock_gettime(CLOCK_REALTIME, &t);
    return (int64_t)t.tv_sec * 1000 + t.tv_nsec / 1000000;
}

/* A log read from the logger's files (-follow) comes in batches: how long before now the record at hand was made, by the
 * modem's own clock, and when the newest record was. A log read as it flows has no lag. */
static const char *follow_dir = NULL;   /* the folder in use, of those the log may be in */
#define MAX_FOLDERS 8
static const char *follow_dirs[MAX_FOLDERS];
static int follow_dir_count = 0;
static int pieces = 0;                  /* the app puts the log there piece by piece: "The log in pieces" below */
static int64_t copied_at = 0;           /* when the piece at hand was copied (monotonic); 0 not told */
static int64_t piece_read = 0;          /* the number of the last one read */
static int pieces_left = 0;             /* there is more to read */
static const char *gone_to = NULL;      /* the app's receiver the guard calls when this helper is gone */
/* The logger's app; NULL where the phone has none. */
static const char *logger_app = "com.debug.loggerui";
/* The logger's name for the public storage it uses by default, where it can be told to use the closed folder; whether it
 * asks the person before it writes. */
static const char *logger_public = NULL;
static int logger_asks = 0;
/* Its name for a public storage it can be told to use for the one recording a Helio's order takes. */
static const char *logger_lends = NULL;
/* Its app has no page to choose a filter on. */
static int logger_fixed = 0;
/* What became of the logger's filter ("The logger's filter" below), and the other file's name when one is chosen. */
static const char *filter_state = "making";
#ifdef __ANDROID__
/* "An NVRAM exchange in the daemon's PLS mode" below: the logger is or was a moment ago in that mode for one; when it goes back
 * to recording, 0 once told to; how the last one went, for the state. */
static int memory_on = 0;
static int64_t memory_until = 0;
static char memory_told[160] = "";
static const char *nvram_way(void);
#endif
static char filter_other[64] = "";
/* What describes the classic trace of a modem without the agent ("A modem without the agent, without root" below):
 * making / ready / missing, "" for any other modem; why it is missing. */
static const char *volatile layout_state = "";
static const char *volatile layout_why = "";
/* Without root: the logger was asked, and no file came; it is asking the person; its folder is closed to this user. */
static volatile int follow_no_file = 0, follow_asking = 0, follow_closed = 0;
/* Without root, where the shell user cannot read the logger's folder: its app copies the log into shared storage. The
 * folder and Dynamic Settings file are overridable for the tests. */
#define BRIDGE_ROOT_DEFAULT "/storage/emulated/0/.efira-mtk-log"
#define BRIDGE_DS_DEFAULT "/storage/emulated/0/EfiraLog_dynamic.ds"
#define BRIDGE_TARGET "EfiraLog/Efira/Log/Sync"
static char bridge_root[220] = BRIDGE_ROOT_DEFAULT, bridge_ds[220] = BRIDGE_DS_DEFAULT;
static char bridge_script[250], bridge_logs[240], bridge_ran[240], bridge_busy[240], bridge_config[240];
static volatile int bridge_active = 0;
static int bridge_failed = 0, bridge_confirmed = 0;
static int64_t bridge_at = 0, bridge_shot = 0, bridge_idle_at = 0;
/* Without root where the folder is closed: the logger's daemon is told to write in shared storage. Its socket and the
 * base folder are overridable for the tests. */
#define REDIRECT_BASE_DEFAULT "/storage/emulated/0"
#define REDIRECT_RESTORE "/data"
#define REDIRECT_ASK_MS 2000
#define REDIRECT_WAIT_MS 3000
static char redirect_base[220] = REDIRECT_BASE_DEFAULT, redirect_dir[280], redirect_cmd[300], redirect_set_cmd[300];
static const char *emd_socket = EMD_SOCKET;
static int redirect_tried = 0, redirect_ok = 0, redirect_ready = 0, redirect_errno = 0, redirect_by_app = 0, redirect_mkdir_errno = 0;
static const char *redirect_step = "";
static char redirect_reply[160] = "";
static int redirect_app_tried = 0, redirect_app_sent = 0;
static char redirect_app_result[200] = "";
static int64_t redirect_wait = 0;
static int force_closed = 0;   /* tests: the shell user cannot look at the direct folder */
/* Without root where the customer load pins set_storage_path to /data: the SD mode writes there whatever
 * silent_log_path says, but the PLS mode (setauto,3, deep_start,3) copies a file for each log_flush into
 * silent_log_path (the file's folder directly, without debuglogger/mdlog1) and deletes it from /data. The helper
 * sends silent_log_path for every flush (StopPolling clears the flag in the daemon), reads the copy and deletes it.
 * The path and times are overridable for the tests. */
#define PLS_FOLDER "efira-mtk"
#define PLS_LEAF "mdlog1"
#ifndef PLS_TRY_MS
#define PLS_TRY_MS 3000
#endif
#ifndef PLS_FIRST_MS
#define PLS_FIRST_MS 800
#endif
/* From a file's name to log_flush: the daemon still removes its own copy and tells its app, 10 to 13 ms. A flush meanwhile
 * would have its log come before the daemon is ready for it, and the file would be all but empty. */
#ifndef PLS_FREE_MS
#define PLS_FREE_MS 30
#endif
/* From log_flush to the path of its copy: read only as the file closes, 2.3 s after the flush, and forgotten there, so it
 * goes in the time the daemon waits anyway, and well after the file before. */
#ifndef PLS_PATH_MS
#define PLS_PATH_MS 300
#endif
/* The daemon closes a file after 2 s without a byte, which is fixed in it, and 0.3 s for the bytes: looked for closely then. */
#ifndef PLS_DUE_MS
#define PLS_DUE_MS 2100
#endif
/* No file by then (its path came too late, and it stayed in /data): the memory still holds that long, so asked again. */
#ifndef PLS_COPY_MS
#define PLS_COPY_MS 6000
#endif
#ifndef PLS_STABLE_MS
#define PLS_STABLE_MS 50
#endif
#ifndef PLS_TIMEOUT_MS
#define PLS_TIMEOUT_MS 25000
#endif
/* "The filter of a PLS log" below: how often the daemon's log is asked whether it has started and how long at most, from there
 * to the choice (its first look is over, the next is 2 s after it), from the filter's commands to the first flush, from the
 * filter to the look whether it holds and between two of those, and how long a pause of the logger takes. */
#ifndef PLS_LOOK_MS
#define PLS_LOOK_MS 100
#endif
#ifndef PLS_LOOKS_MS
#define PLS_LOOKS_MS 6000
#endif
#ifndef PLS_SETTLE_MS
#define PLS_SETTLE_MS 500
#endif
#ifndef PLS_GIVE_MS
#define PLS_GIVE_MS 300
#endif
#ifndef PLS_HELD_MS
#define PLS_HELD_MS 4000
#endif
#ifndef PLS_HELD_EVERY_MS
#define PLS_HELD_EVERY_MS 25000
#endif
#ifndef PLS_REST_MS
#define PLS_REST_MS 3000
#endif
#ifndef LOGCAT
#define LOGCAT "/system/bin/logcat"
#endif
static char pls_parent[260], pls_base[300], pls_cmd[320];
static int pls_wanted = 0, pls_files = 0;
#define PLS_FREE "pull_mdlog_stop"
static char pls_said_last[256] = "";    /* the daemon's line of the filter it gave last */
static int pls_filter_on = 0;   /* the helper's filter is given to the modem in this mode */
static int pls_phase = 0;    /* 0 no flush requested, 1 flush requested and its file waited for */
static int pls_reading = 0;
static int64_t pls_start_at = 0, pls_next_at = 0, pls_at = 0, pls_seen_at = 0, pls_read_at = 0, pls_seen_size = 0;
static ino_t pls_seen_ino = 0;
static int64_t pls_lag = 0;     /* how old the newest record was when its file had been read, ms */
/* The daemon writes its copy as <name>.muxz.tmp and renames it: once it has the name it is whole. Where that is not told (no
 * inotify in that folder, a daemon that writes it in place), a size that stays the same is waited for. */
static int pls_events = -1, pls_named = 0, pls_told = 0;    /* inotify; a file got its name; how many were known by that */
static void bridge_paths(void) {
    snprintf(bridge_script, sizeof bridge_script, "%s/.sync.sh", bridge_root);
    snprintf(bridge_logs, sizeof bridge_logs, "%s/log", bridge_root);
    snprintf(bridge_ran, sizeof bridge_ran, "%s/ran", bridge_root);
    snprintf(bridge_busy, sizeof bridge_busy, "%s/busy", bridge_root);
    snprintf(bridge_config, sizeof bridge_config, "%s/filter_config", bridge_root);
}
static int64_t log_lag = 0, log_newest = 0;
static int64_t last_data = -1;

/* When the bytes at hand came from the modem at the latest. */
static int64_t came_ms(void) { return copied_at ? copied_at : mono_ms(); }

static int64_t record_mono(void) {
    int64_t at = came_ms() - log_lag;
    if (at > log_newest) log_newest = at;
    return at;
}
static int64_t record_wall(void) { return record_mono() + wall_ms() - mono_ms(); }

/* The moment ages are counted to. Between two batches a file's log stands still: its readings are not older for that,
 * until the pause is longer than the logger holds data back (its flush timer is 5 s), or a piece of a log takes. */
#define FOLLOW_HOLD_MS (pieces ? 40000 : 6000)
static int64_t log_now(void) {
    int64_t mono = mono_ms();
    if (!follow_dir || last_data < 0) return mono;
    int64_t pause = mono - last_data;
    return log_newest + (pause > FOLLOW_HOLD_MS ? pause - FOLLOW_HOLD_MS : 0);
}

/* The same moment by the wall clock, as the records' own are given ([record_wall]). */
static int64_t log_wall(void) { return wall_ms() - (mono_ms() - log_now()); }

static int prop_is(const char *name, const char *value) {
    char v[PROP_VALUE_MAX] = "";
    __system_property_get(name, v);
    return strcmp(v, value) == 0;
}

static int service_running(const char *service) {
    char name[96];
    snprintf(name, sizeof name, "init.svc.%s", service);
    return prop_is(name, "running");
}

/* Google's own chip (a Pixel): none of MediaTek's services beside the modem, and of the AT channels the RIL's socket is
 * the one known to answer. */
static int tensor(void) {
#ifdef TENSOR
    return TENSOR;
#endif
    return prop_is("ro.soc.manufacturer", "Google");
}

static void service(const char *verb, const char *name) {
    char command[128];
    snprintf(command, sizeof command, "%s %s >/dev/null 2>&1", verb, name);
    if (system(command) != 0) { /* the next step finds out */ }
}

/* ── What the app is told about the start ─────────────────────────────── */

static const char *mode = "none";
static char error_text[256] = "";
static char at_path[64] = "";

typedef struct { char cmd[48]; char reply[128]; } Emd;
static Emd emd_log[MAX_EMD];
static int emd_count = 0;

/* What the log's start is busy with: string constants only, written by the start thread, read while answering. */
static const char *volatile start_step = "";

static void fail(const char *what) {
    /* Written only by the start thread. */
    if (!error_text[0]) snprintf(error_text, sizeof error_text, "%s", what);
    fprintf(stderr, "%s\n", what);
}

static void note(const char *fmt, const char *what, int a, int b);
static void note_text(const char *what, const char *text);

/* [what] failed, with errno in words and as a number. */
static void fail_errno(const char *what) {
    int code = errno;
    char line[200];
    snprintf(line, sizeof line, "%s: %s (%d)", what, strerror(code), code);
    fail(line);
}

/* ── The log as it came ──────────────────────────────────────────────── */

static uint8_t *ring;
static int64_t total = 0;
static int64_t rate_mark_at = 0, rate_mark_bytes = 0;
static double rate = 0;

/* The raw stream: 0 off, 1 the records, 2 every byte; and the app's last "diag". */
static int stream_level;
static int64_t stream_asked;

static void keep(const uint8_t *p, ssize_t n) {
    for (ssize_t i = 0; i < n;) {
        int64_t at = total % RING_BYTES;
        ssize_t room = (ssize_t)(RING_BYTES - at);
        ssize_t take = n - i < room ? n - i : room;
        memcpy(ring + at, p + i, (size_t)take);
        total += take;
        i += take;
    }
    last_data = mono_ms();
}


/* ── Frames and records ─────────────────────────────────────────────────
 * Everything the app reads is accessed under [lock]: the start (its own thread) parses the log while it waits for the
 * modem's answers, the main loop after that. */

static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;

#define FRAME_MAGIC 0x10EFCAACu
#define MAX_CODES 512
#define REC_MAX 4096
#define RECENT 8192
#define RECENT_MAX 16384

static uint32_t rd32le(const uint8_t *p) { return p[0] | (p[1] << 8) | (p[2] << 16) | ((uint32_t)p[3] << 24); }
static uint16_t rd16le(const uint8_t *p) { return (uint16_t)(p[0] | (p[1] << 8)); }
static void wr16le(uint8_t *p, uint16_t v) { p[0] = v; p[1] = v >> 8; }
static void wr32le(uint8_t *p, uint32_t v) { p[0] = v; p[1] = v >> 8; p[2] = v >> 16; p[3] = v >> 24; }

/* How many of a logcode's last records are kept. The scheduler's (NL1 / EL1 DCI Info, and their PDCCHs) arrive about
 * seventy a second under load: sixteen covered only a quarter of a second. */
#define HIST_MAX 48
static int hist_of(uint16_t code) { return code == 0x9009 || code == 0x900C || code == 0x700A ? HIST_MAX : 16; }

typedef struct { uint16_t code; uint8_t type; uint32_t count; int64_t at; uint16_t len; uint8_t *data;
                 /* v17: NR L1's (0x9000…0x9FFF) last few too (v18: LTE's, 0x7000…0x7FFF, as well), oldest first from
                  * hist_next: one record per carrier, so with carrier aggregation the carriers do not crowd each
                  * other out (the app keeps the freshest of each). */
                 uint8_t *hist[HIST_MAX]; uint16_t hist_len[HIST_MAX], hist_cap[HIST_MAX]; int64_t hist_at[HIST_MAX]; int hist_next; } Rec;
static int by_carrier(uint16_t code) { return (code >> 12) == 0x9 || (code >> 12) == 0x7; }
static Rec recs[MAX_CODES];
static int rec_count = 0;

/* Each as long as it came (a SIP message is several KB), in wall time; the app builds logs from them. */
typedef struct { int64_t n; int64_t at; uint16_t len, cap; uint8_t *data; } Recent;
static Recent *recent;
static int64_t recent_next = 1;

static int64_t frames_total = 0, frames_bad = 0, records_total = 0, file_blocks_bad = 0;
static uint32_t type_counts[256];

/* The answer a request waits for: a record 0x12 of the expected answer type (or with its sequence number). */
static struct { int active, done, len; uint8_t seq, expect; uint8_t data[4096]; } waiting;

static int listed(uint16_t code, const uint16_t *ids, int n) {
    int lo = 0, hi = n - 1;
    while (lo <= hi) {
        int mid = (lo + hi) / 2;
        if (ids[mid] == code) return 1;
        if (ids[mid] < code) lo = mid + 1; else hi = mid - 1;
    }
    return 0;
}

static void keep_recent(const uint8_t *p, int n) {
    Recent *r = &recent[recent_next % RECENT];
    if (n > RECENT_MAX) n = RECENT_MAX;
    if (r->cap < n) {
        uint8_t *grown = realloc(r->data, (size_t)n);
        if (!grown) return;
        r->data = grown;
        r->cap = (uint16_t)n;
    }
    r->n = recent_next++;
    r->at = record_wall();
    r->len = (uint16_t)n;
    memcpy(r->data, p, (size_t)n);
}

/* Records where each one counts, not only the last: SIP, random access as the physical layer saw it and how long it took
 * (LTE's once a second, NR's per access), aggregated carriers. They pass like events. */
static int streamed(uint16_t code) {
    return code == 0x2000 || code == 0x7006 || code == 0x9006 || code == 0x7082 || code == 0x9082 || code == 0x7105;
}

static void keep_record(uint8_t type, uint16_t code, const uint8_t *p, int n) {
    Rec *r = NULL;
    for (int i = 0; i < rec_count; i++) if (recs[i].code == code && recs[i].type == type) { r = &recs[i]; break; }
    if (!r) {
        if (rec_count == MAX_CODES) return;
        r = &recs[rec_count++];
        r->code = code;
        r->type = type;
        r->data = malloc(REC_MAX);
        if (!r->data) { rec_count--; return; }
    }
    r->count++;
    r->at = record_mono();
    r->len = (uint16_t)(n < REC_MAX ? n : REC_MAX);
    memcpy(r->data, p, r->len);
    if (by_carrier(code)) {
        int k = r->hist_next % hist_of(code);
        if (r->hist_cap[k] < r->len) {
            uint8_t *grown = realloc(r->hist[k], r->len);
            if (grown) { r->hist[k] = grown; r->hist_cap[k] = r->len; }
        }
        if (r->hist_cap[k] >= r->len) {
            r->hist_len[k] = r->len;
            r->hist_at[k] = r->at;
            memcpy(r->hist[k], p, r->len);
            r->hist_next++;
        }
    }
}

/* Agent engineering messages where each one counts: whole SIP messages (records 0x2000 have only their first lines)
 * and the IMS registration state. */
static const char *const AGENT_EM_NAMES[] = {"MSG_ID_EM_IMC_SIP_INFO_IND", "MSG_ID_EM_IMC_REG_INFO_IND", "MSG_ID_EM_IMC_PCSCF_INFO_IND"};
#define AGENT_EM_COUNT ((int)(sizeof AGENT_EM_NAMES / sizeof AGENT_EM_NAMES[0]))
/* Decoded for the app, the last of each kept like every message ("records"), not streamed: the speech codec's (about
 * fifty a second in a call), the network and cell the SIM is registered on, GSM's measurement report, radio link
 * counter, LAI, cell selection parameters, GPRS block/TBF stats and L1 Rx info, and 3G's camped cell, idle neighbours, connected pilot set, HS-DSCH serving cell, RRC state, mean transmit power,
 * HSPA stats and RLC throughput (Dimensity names FDD ones MSG_ID_FDD_EM_…, older modems may omit FDD_).
 * Also subscribed via md_monitor on Helio alongside MDM_EM_NAMES. */
#define WCDMA_EM(name) "MSG_ID_FDD_EM_" name, "MSG_ID_EM_" name
static const char *const AGENT_EM_KEPT[] = {
    "MSG_ID_EM_SPEECH_INFO_SPH_CODEC_IND", "MSG_ID_EM_RRM_MEASUREMENT_REPORT_INFO_IND", "MSG_ID_EM_RRM_RADIO_LINK_COUNTER_INFO_IND",
    "MSG_ID_EM_RAC_INFO_IND", "MSG_ID_EM_RRM_CELL_SELECT_PARA_INFO_IND",
    "MSG_ID_EM_RRM_LAI_INFO_IND", "MSG_ID_EM_MAC_BLK_INFO_IND", "MSG_ID_EM_MAC_TBF_INFO_IND", "MSG_ID_EM_GSM_RXD_INFO_IND",
    WCDMA_EM("CSCE_SERV_CELL_S_STATUS_IND"), WCDMA_EM("CSCE_NEIGH_CELL_S_STATUS_IND"),
    WCDMA_EM("MEME_DCH_UMTS_CELL_INFO_IND"), WCDMA_EM("MEME_DCH_H_SERVING_CELL_INFO_IND"),
    WCDMA_EM("URR_3G_GENERAL_STATUS_IND"), WCDMA_EM("UL1_RFPD_AVG_INFO_IND"),
    WCDMA_EM("UL1_HSPA_INFO_GROUP_IND"), WCDMA_EM("URLC_LAYER_TPUT_IND"),
};
#define AGENT_EM_KEPT_COUNT ((int)(sizeof AGENT_EM_KEPT / sizeof AGENT_EM_KEPT[0]))
static uint16_t agent_kept_ids[AGENT_EM_KEPT_COUNT];
static uint16_t agent_em_ids[AGENT_EM_COUNT];
static int agent_streamed(uint16_t msg) {
    for (int k = 0; k < AGENT_EM_COUNT; k++) if (agent_em_ids[k] && agent_em_ids[k] == msg) return 1;
    return 0;
}

static void keep_ota(uint32_t id, uint16_t module, uint32_t channel, const uint8_t *before, int before_len, const uint8_t *p, int n);

/* A trace record (type 0x15): u8 flag, u8 type (1 = an indexed trace), two bytes, then the trace as the classic log
 * has it (u32 id, u8 kind (0x0F: an over-the-air message), u8, u16 source module, its parameters, including the cell's
 * channel and PCI) and, after the four bytes 8F 9A 9A 8D ("peer" with its bits inverted), u16, the channel u32 (703
 * LTE RRC DL-DCCH, 1301 NR RRC DL-DCCH, 801 EPS NAS…: the OTA filter's ids), the length u16 and the message itself. */
static const uint8_t PEER[4] = {0x8F, 0x9A, 0x9A, 0x8D};
static int64_t dhl_total = 0, dhl_odd = 0;

/* 1 when the trace record holds an over-the-air message (kept), 0 for the rest (text traces). */
/* An awaited protocol-stack message (an NVRAM confirm to a request the app had injected): its number, the module it
 * passes between (source and destination both), the access byte its local parameters start with after their 4-byte
 * header. [data] gets the whole record. */
static struct { int active, done, len; uint16_t msg, module; uint8_t access; uint8_t *data; } prim_wait;

/* ── The band combinations ("combos" at the top) ──
 * An LTE list is a burst of messages of 8 KB, 173 combinations each; an NR one a few thousand short traces within a second:
 * the rings of the passing records would lose both. */
#define COMBO_BYTES (4 << 20)
#define COMBO_RECORDS 16384
#define COMBO_ANSWER (192 << 10)
#define COMBO_TRACES 64
typedef struct { int64_t n, at; int len; uint8_t *data; } Combo;
static Combo *combos;
static int64_t combo_first = 1, combo_next = 1, combo_lost = 0;
static size_t combo_held = 0;
static uint16_t combo_messages[4], combo_traces[COMBO_TRACES];
static int combo_message_count = 0, combo_trace_count = 0, combo_dhl = -1, combo_module = -1;

static void combo_keep(const uint8_t *p, int n) {
    if (!combos && !(combos = calloc(COMBO_RECORDS, sizeof *combos))) return;
    uint8_t *copy = malloc((size_t)n);
    if (!copy) return;
    while (combo_first < combo_next && (combo_next - combo_first >= COMBO_RECORDS || combo_held + (size_t)n > COMBO_BYTES)) {
        Combo *old = &combos[combo_first++ % COMBO_RECORDS];
        combo_held -= (size_t)old->len;
        free(old->data);
        old->data = NULL;
        combo_lost++;
    }
    memcpy(copy, p, (size_t)n);
    Combo *c = &combos[combo_next % COMBO_RECORDS];
    c->n = combo_next++;
    c->at = record_wall();
    c->len = n;
    c->data = copy;
    combo_held += (size_t)n;
}

/* A text trace of the NR lists: after the record's 8-byte head and, with flag 4, 4 more bytes (NR17 sets it on every trace):
 * u32 id (the module that owns it × 2^20 + its number), u8 class, u8, u16 source module, then the parameters. */
static int combo_trace(const uint8_t *p, int n) {
    int at = 8 + ((p[4] & 4) ? 4 : 0);
    if (!combo_trace_count || n < at + 8) return 0;
    uint32_t id = rd32le(p + at);
    if ((int)(id >> 20) != combo_module) return 0;
    for (int i = 0; i < combo_trace_count; i++) if ((id & 0xFFFFF) == combo_traces[i]) { combo_keep(p, n); return 1; }
    return 0;
}

/* A protocol-stack message as it passed (record 0x15, kind 0): after the record's 8-byte head and, with flag 4, a
 * 4-byte caller address: u16 source module, u16 destination, u16 SAP (bit 15: inline, no buffers), u16 message,
 * u32 local parameters' length, u32 peer buffer's, two addresses; then the local parameters and the peer buffer. Under
 * [lock] (the log is fed under it). */
static void on_primitive(const uint8_t *p, int n) {
    int at = 8 + ((p[4] & 4) ? 4 : 0);
    if (n < at + 24) return;
    const uint8_t *h = p + at;
    if (rd16le(h + 2) == combo_dhl) for (int i = 0; i < combo_message_count; i++) if (rd16le(h + 6) == combo_messages[i]) { combo_keep(p, n); break; }
    if (prim_wait.active && !prim_wait.done && rd16le(h + 6) == prim_wait.msg && rd16le(h) == prim_wait.module &&
        rd16le(h + 2) == prim_wait.module && !(rd16le(h + 4) & 0x8000)) {
        uint32_t local = rd32le(h + 8), peer = rd32le(h + 12);
        if (local >= 5 && (int64_t)at + 24 + local + peer <= n && h[24 + 4] == prim_wait.access) {
            uint8_t *copy = malloc((size_t)n);
            if (copy) {
                memcpy(copy, p, (size_t)n);
                prim_wait.data = copy;
                prim_wait.len = n;
                prim_wait.done = 1;
            }
        }
    }
}

static int on_dhl(const uint8_t *p, int n) {
    dhl_total++;
    if (n >= 8 + 24 && p[5] == 0 && p[7] == (uint8_t)(p[4] ^ p[5] ^ p[6])) { on_primitive(p, n); return 0; }
    if (n >= 16 && p[5] == 1 && combo_trace(p, n)) return 0;
    if (n < 8 + 8 + 12 || p[5] != 1) return 0;
    const uint8_t *b = p + 8;
    int len = n - 8;
    if (b[4] != 0x0F) return 0;
    for (int s = 8; s + 12 <= len; s++) {
        if (memcmp(b + s, PEER, 4) != 0) continue;
        int size = b[s + 10] | (b[s + 11] << 8);
        if (size == 0 || s + 12 + size > len) { dhl_odd++; return 0; }
        keep_ota(rd32le(b), rd16le(b + 6), rd32le(b + s + 6), b + 8, s - 8, b + s + 12, size);
        return 1;
    }
    return 0;
}

static void on_record_kept(const uint8_t *p, int n);

/* A file of the logger's memory is looked through for an awaited message alone ("An NVRAM exchange in the daemon's PLS
 * mode"): what else it holds was not recorded for the log. */
static int memory_looks = 0;

static void memory_record(const uint8_t *p, int n) {
    if (p[0] == 0x15 && n >= 8 + 24 && p[5] == 0 && p[7] == (uint8_t)(p[4] ^ p[5] ^ p[6])) on_primitive(p, n);
}

/* ── A call's packets ──
 * Record 0x2300 is an IMS bearer IP packet as it passes: u32 version (1), u32 kind (3 in the one record seen), u32
 * packet length, the packet. Record counts on a Dimensity 8400 (MT6899) suggest a call's RTP comes in them, though no
 * RTP-bearing record has been seen yet. The modem reports a call's bytes only when it ends; counted here, each stream
 * has them while it runs. Parsed strictly (IPv4 or IPv6 straight into UDP, RTP version 2, not RTCP), lengths from the
 * headers themselves (a record may hold only the packet's start). "rtp" returns the last such record whole, to verify
 * this. */
#define RTP_STREAMS 8
typedef struct {
    uint32_t ssrc, packets, cycles, ts;
    uint64_t bytes;
    int64_t first_ms, last_ms;
    uint16_t first_seq, last_seq;
    uint8_t used, stack, pt, kind;
} RtpStream;
static RtpStream rtp_streams[RTP_STREAMS];
static uint32_t ims_seen, ims_rtp;
static uint8_t rtp_sample[200];
static int rtp_sample_len;

static void ims_packet(const uint8_t *p, int n) {
    ims_seen++;
    if (n < 20 + 12 + 20 + 8 + 12) return;
    const uint8_t *b = p + 20 + 12;
    int left = n - 32, head;
    if ((b[0] >> 4) == 6) {
        if (left < 40 || b[6] != 17) return;
        head = 40;
    } else if ((b[0] >> 4) == 4) {
        head = (b[0] & 15) * 4;
        /* UDP, and not a later fragment of one. */
        if (head < 20 || left < head || b[9] != 17 || (b[6] & 0x1F) || b[7]) return;
    } else {
        return;
    }
    const uint8_t *u = b + head;
    left -= head;
    if (left < 8 + 12) return;
    int ulen = (u[4] << 8) | u[5];
    const uint8_t *r = u + 8;
    int pt = r[1] & 0x7F;
    if (ulen < 8 + 12 || (r[0] >> 6) != 2 || (pt >= 72 && pt <= 76)) return;
    int rtp_head = 12 + 4 * (r[0] & 15);
    if (r[0] & 0x10) {
        if (left - 8 < rtp_head + 4) return;
        rtp_head += 4 + 4 * ((r[rtp_head + 2] << 8) | r[rtp_head + 3]);
    }
    int payload = ulen - 8 - rtp_head;
    if (payload < 0) return;
    uint16_t seq = (uint16_t)((r[2] << 8) | r[3]);
    uint32_t ts = ((uint32_t)r[4] << 24) | (r[5] << 16) | (r[6] << 8) | r[7];
    uint32_t ssrc = ((uint32_t)r[8] << 24) | (r[9] << 16) | (r[10] << 8) | r[11];
    uint8_t stack = p[4] >> 4;
    int64_t now = mono_ms();
    RtpStream *s = NULL, *oldest = &rtp_streams[0];
    for (int i = 0; i < RTP_STREAMS; i++) {
        RtpStream *x = &rtp_streams[i];
        if (x->used && x->ssrc == ssrc && x->stack == stack) { s = x; break; }
        if (!x->used || (oldest->used && x->last_ms < oldest->last_ms)) oldest = x;
    }
    if (!s) {
        s = oldest;
        memset(s, 0, sizeof *s);
        s->used = 1;
        s->ssrc = ssrc;
        s->stack = stack;
        s->first_seq = s->last_seq = seq;
        s->first_ms = now;
    } else if ((uint16_t)(seq - s->last_seq) < 0x8000) {
        /* Forward (an out-of-order packet changes nothing here): past 65535 the numbers wrap. */
        if (seq < s->last_seq) s->cycles++;
        s->last_seq = seq;
    }
    s->pt = (uint8_t)pt;
    s->kind = p[20 + 4];
    s->ts = ts;
    s->packets++;
    s->bytes += (uint64_t)payload;
    s->last_ms = now;
    ims_rtp++;
    rtp_sample_len = n < (int)sizeof rtp_sample ? n : (int)sizeof rtp_sample;
    memcpy(rtp_sample, p, (size_t)rtp_sample_len);
}

/* ── The time in a log ────────────────────────────────────────────────────
 * Two clocks run through the records. Those of the physical layer and RRC carry the modem's ms (type 0x11: u32 at 12,
 * 0x20: at 8). The text trace passes a counter of 64 µs, up to a thousand a second (15 10 00 00 | 00 05 F8 FD | 01 01 |
 * u48, the low 32 bits taken here), also while nothing else is logged; in 900 s it strays from the ms by 4 ms at most
 * (MOLY.NR15.R3, NR17.R2). Either starts over with the modem. */
#define COUNT_US 64
#define COUNTS(ms) ((int32_t)((ms) * 1000 / COUNT_US))
#define CLOCK_BACK_MS 5000

typedef struct {
    int64_t at;                     /* the log's time: ms since its first stamp, −1 before it */
    int counted, stamped, odd;
    uint32_t count, stamp;          /* the last of each clock */
    int64_t counts, count_from;     /* the counter's way since it was taken up, and the log's time then */
    int64_t stamp_at;               /* the log's time at the last ms */
} LogClock;
#define LOG_CLOCK_NEW ((LogClock){.at = -1})

static int count_of(const uint8_t *p, int n, uint32_t *count) {
    static const uint8_t mark[10] = {0x15, 0x10, 0, 0, 0, 0x05, 0xF8, 0xFD, 1, 1};
    if (n != 16 || memcmp(p, mark, sizeof mark) != 0) return 0;
    *count = rd32le(p + sizeof mark);
    return 1;
}

static int ms_of(const uint8_t *p, int n, uint32_t *ms) {
    if (p[0] == 0x11 && n >= 16) *ms = rd32le(p + 12);
    else if (p[0] == 0x20 && n >= 12) *ms = rd32le(p + 8);
    else return 0;
    return 1;
}

/* Moves the clock by a record; 0 for one without a stamp. A leap over [most] ms, or back, is another clock's, which a
 * few records carry; a run of them is the modem's, started over: the log goes on from where it is. */
static int clock_move(LogClock *c, const uint8_t *p, int n, int64_t most) {
    uint32_t now;
    if (count_of(p, n, &now)) {
        if (c->at < 0) c->at = 0;
        int32_t step = c->counted ? (int32_t)(now - c->count) : 0;
        if (!c->counted || step < -COUNTS(CLOCK_BACK_MS)) {
            if (c->counted) c->stamped = 0;
            c->counted = 1;
            c->counts = 0;
            c->count_from = c->at;
        } else c->counts += step;
        c->count = now;
        int64_t at = c->count_from + c->counts * COUNT_US / 1000;
        if (at > c->at) c->at = at;
        return 1;
    }
    if (!ms_of(p, n, &now)) return 0;
    if (c->at < 0) c->at = 0;
    int64_t at = c->stamped ? c->stamp_at + (int32_t)(now - c->stamp) : c->at;
    if (at - c->at > most || at - c->at < -CLOCK_BACK_MS) {
        if (++c->odd < 16) return 0;
        at = c->at;
    }
    c->stamped = 1;
    c->odd = 0;
    c->stamp = now;
    c->stamp_at = at;
    if (at > c->at) c->at = at;
    return 1;
}

/* Where a recording begins in its first file. Started, the logger asks the modem for its log (a 0x17 comes with each
 * answer), and gets first what the modem still held: the end of the recording before and what it kept in memory since,
 * 10 s to 11 min of it. That ends with the second request; the third comes under a second after the
 * recording has begun, the later ones about twice a second. A file that goes on with a recording, or a log saved
 * otherwise, has no 0x17 first. */
#define HELD_MS 3000            /* less held than this is the requests' own pace */
#define HOLE_MS 60000           /* what lies before a longer silence is of another time */
typedef struct {
    int records, requests, begins;              /* begins: 1 found, −1 none to be */
    int counted, passed, before_passed;         /* counter values so far; those to be left out with all before the next */
    uint32_t first, resumed, begun, last;       /* the counter: the first, the one after a hole, at the beginning, the last */
} LogStart;

/* [before]: the counter where the file read before ended, NULL when there is none. */
static void start_look(LogStart *s, const uint32_t *before, const uint8_t *p, int n) {
    uint32_t count;
    if (!s->records++ && p[0] != 0x17) s->begins = -1;
    if (p[0] == 0x17 && !s->begins && ++s->requests == 3) {
        s->begins = s->counted ? 1 : -1;
        s->begun = s->last;
        /* What the file before had is not taken twice. */
        if (before && s->counted && (int32_t)(s->begun - *before) > 0 && s->before_passed > s->passed) {
            s->passed = s->before_passed;
            if ((int32_t)(*before - s->resumed) > 0) s->resumed = *before;
        }
    }
    if (!count_of(p, n, &count)) return;
    int32_t step = (int32_t)(count - s->last);
    if (!s->counted) s->first = s->resumed = count;
    else if (!s->begins && (step < 0 || step > COUNTS(HOLE_MS))) { s->resumed = count; s->passed = s->counted; }
    s->counted++;
    s->last = count;
    if (before && !s->begins && (int32_t)(count - *before) <= 0) s->before_passed = s->counted;
}

/* How long before its beginning a recording's file goes back, ms. */
static int64_t start_held(const LogStart *s) {
    return s->begins == 1 ? (int64_t)(int32_t)(s->begun - s->resumed) * COUNT_US / 1000 : 0;
}

/* Whether the record at hand is of those left out: all before the counter's value number [left]. */
static int left_out(int *left, const uint8_t *p, int n) {
    uint32_t count;
    if (*left <= 0) return 0;
    return !(count_of(p, n, &count) && --*left == 0);
}
static int left_before(const LogStart *s) { return s->passed ? s->passed + 1 : 0; }

/* The log's clock against ours, read live: a batch's newest record comes with the smallest delay seen, the others before
 * it. */
static LogClock log_clock = {.at = -1};
static int64_t clock_offset = 0;
static int clock_known = 0;
/* Up to here the delay is known beforehand, however long: what a file holds when it is opened is looked through first
 * ("The files" below). */
static int64_t log_known = 0;
static LogStart log_start;
static int log_looking = 0, log_left = 0;
static uint32_t log_before;     /* the counter where the last file read ended, if one did */
static int log_has_before = 0;

/* ── The moment of a flush ────────────────────────────────────────────────
 * A flush file ("The logger's files through its PLS flushes" below) is there 2.3 s after its newest record was made, each of
 * them: the smallest delay seen is no measure of the clocks. Its head has one: the modem's counter at the flush and the
 * phone's second then (tag 5: u32 s, u32 zone, u32 counter, the file's name). Within that second the flush was when the
 * command for it had been passed on. The command can only be late, so the least of the last files' is taken. */
#define FLUSH_CLOCKS 16
#define FLUSH_APART_MS 1000         /* further from the head's second, the command was another file's */
#define FLUSH_FAR_MS 60000          /* the counter in the head from the last one read */
#define FLUSH_RISE_MS 50            /* a rise under this is the commands' own unevenness, not the clocks' */
static struct {
    int64_t sent;                   /* when the command had been passed on; 0 not known */
    int64_t second;                 /* the head's second, by the monotonic clock */
    uint32_t count;                 /* the modem's counter in the head */
    int told;                       /* the file at hand has them */
    int n;                          /* files measured since the log's clock was taken up */
    int64_t offsets[FLUSH_CLOCKS];
} flush_at;

/* The clocks by the flush of the file at hand, [log_at] the log's time where its counter was [count]; 0 when it can't be told
 * (a counter far from that is of a modem that has started over since). */
static int flush_clock(uint32_t count, int64_t log_at) {
    int64_t into = flush_at.sent - flush_at.second, ahead = (int32_t)(flush_at.count - count), least = INT64_MAX;
    if (!flush_at.told || !flush_at.sent || into < -FLUSH_APART_MS || into > 1000 + FLUSH_APART_MS || llabs(ahead) > COUNTS(FLUSH_FAR_MS)) return 0;
    flush_at.offsets[flush_at.n++ % FLUSH_CLOCKS] = flush_at.second + (into < 0 ? 0 : into > 999 ? 999 : into) - (log_at + ahead * COUNT_US / 1000);
    for (int i = 0; i < flush_at.n && i < FLUSH_CLOCKS; i++) if (flush_at.offsets[i] < least) least = flush_at.offsets[i];
    if (clock_known && least >= clock_offset && least - clock_offset < FLUSH_RISE_MS) return 1;
    if (clock_known) log_newest += least - clock_offset;
    clock_offset = least;
    clock_known = 1;
    return 1;
}

static void stamp_record(const uint8_t *p, int n) {
    if (!clock_move(&log_clock, p, n, HOLE_MS)) {
        /* A flush file's first new records without a stamp go on from where the file before ended, 2.7 s ago. */
        if ((pls_wanted || pieces) && clock_known) log_lag = came_ms() - log_clock.at - clock_offset;
        return;
    }
    int64_t offset = came_ms() - log_clock.at;
    if (!clock_known || (!flush_at.n && (offset < clock_offset || (offset - clock_offset > (pieces ? 60000 : 10000) && log_clock.at >= log_known)))) {
        /* The newest record's moment moves with the clock: left behind, it would make every reading look that much older. */
        if (clock_known) log_newest += offset - clock_offset;
        clock_offset = offset;
    }
    clock_known = 1;
    log_lag = offset - clock_offset;
}

/* ── What a flush repeats ─────────────────────────────────────────────────
 * A log_flush ("The logger's files through its PLS flushes" below) gives all the logger holds in memory, 15 MB, so a file
 * has again what the one before it had: up to minutes of a quiet modem's log for the 2.7 s that are new. The text trace's
 * counter only goes forward and never stands (90 000 of them on an MT6991), so the last value read finds the place, and the
 * records after it are counted. A file that begins past that value has lost what lies between. */
#define PLS_LOST_MOST_MS 600000     /* a longer leap is another clock, not a loss */
enum { AGAIN_NONE, AGAIN_LOOKS, AGAIN_TAIL };
static struct {
    int state, known, tail, passing;    /* known: a value was read; tail: records after it; passing: of those, still to come */
    int first, timed;                   /* first: no value in this file yet; timed: the clock runs through what is passed too */
    uint32_t count;
    int64_t bytes, records, lost_ms;    /* read again, and what no file had; sums */
} again;

static void past_keep(int64_t at);

static void again_begin(int timed) {
    again.state = again.known ? AGAIN_LOOKS : AGAIN_NONE;
    again.first = 1;
    again.timed = timed;
}

/* Whether a file before had the record at hand. */
static int read_before(const uint8_t *p, int n) {
    uint32_t count;
    int counted = count_of(p, n, &count);
    if (again.state == AGAIN_TAIL) {
        if (again.passing-- > 0) return 1;
        again.state = AGAIN_NONE;
    } else if (again.state == AGAIN_LOOKS) {
        int32_t step = counted ? (int32_t)(count - again.count) : -1;
        if (step < 0) { again.first &= !counted; return 1; }
        if (step == 0) { again.state = AGAIN_TAIL; again.passing = again.tail; return 1; }
        if (again.first && step < COUNTS(PLS_LOST_MOST_MS)) again.lost_ms += (int64_t)step * COUNT_US / 1000;
        again.state = AGAIN_NONE;
    }
    if (counted) { again.known = 1; again.count = count; again.tail = 0; }
    else again.tail++;
    return 0;
}

/* A record for raw stream level 1: everything but text traces, agent answers and request marks. */
static void on_record(const uint8_t *p, int n) {
    uint8_t type = p[0];
    if (log_looking) { start_look(&log_start, log_has_before ? &log_before : NULL, p, n); return; }
    if (left_out(&log_left, p, n)) return;
    if (pls_wanted && read_before(p, n)) {
        again.records++;
        if (again.timed) stamp_record(p, n);
        return;
    }
    if (follow_dir) stamp_record(p, n);
    if (pls_wanted || pieces) past_keep(came_ms() - log_lag);
    if (stream_level == 1) {
        int trace = type == 0x15 || (type == 0x14 && n >= 28 + 8 && p[24] == 0x15 && (int)(p[25] | (p[26] << 8) | (p[27] << 16)) == n - 24);
        if (trace) {
            records_total++;
            type_counts[type]++;
            if (type == 0x15 ? on_dhl(p, n) : on_dhl(p + 24, n - 24)) stream_keep(0x70, 0, p, n);
            return;
        }
        if (type != 0x12 && type != 0x17) stream_keep(0x70, 0, p, n);
    }
    on_record_kept(p, n);
}

#ifdef __ANDROID__
static void filter_answer(const uint8_t *p, int n);
#endif

static void on_record_kept(const uint8_t *p, int n) {
    uint8_t type = p[0];
    records_total++;
    type_counts[type]++;
    if (type == 0x12) {
#ifdef __ANDROID__
        if (follow_dir) filter_answer(p, n);
#endif
        if (waiting.active && !waiting.done && n >= 12 &&
            ((waiting.expect && p[6] == waiting.expect) || (!waiting.expect && p[5] == waiting.seq))) {
            waiting.len = n < (int)sizeof waiting.data ? n : (int)sizeof waiting.data;
            memcpy(waiting.data, p, (size_t)waiting.len);
            waiting.done = 1;
        }
        return;
    }
    if (type == 0x17) return; /* the request marker */
    if (type == 0x15) { on_dhl(p, n); return; }
    /* An engineering message (type 0x13): source module is the u32 at 16, its number the one at 20, the lengths of
     * its parameters and of what follows them the two after; fields as md1_mdmlayout says. The last of each is kept
     * for the debug archive (2G and 3G measurements come this way), apart from the passing ones they would crowd out;
     * those that count each also pass. */
    if (type == 0x13 && n >= 28) {
        uint32_t msg = rd32le(p + 20);
        if (msg > 0xFFFF) return;
        keep_record(type, (uint16_t)msg, p, n);
        /* Also stream whole SIP (em_info == 107) without md1_mdmlayout. */
        if (agent_streamed((uint16_t)msg) || (n >= 60 && rd32le(p + 56) == 107)) keep_recent(p, n);
        return;
    }
    /* A trace record wrapped in an ICD one: 24 bytes on, its own type and length saying it fills the rest. */
    if (type == 0x14 && n >= 28 + 8 && p[24] == 0x15 && (int)(p[25] | (p[26] << 8) | (p[27] << 16)) == n - 24) { on_dhl(p + 24, n - 24); return; }
    if ((type == 0x11 || type == 0x20) && n >= 8) {
        uint16_t code = (uint16_t)(p[6] | (p[7] << 8));
        if (code == 0x2300 && type == 0x11) ims_packet(p, n);
        if (listed(code, RECORD_IDS, (int)(sizeof RECORD_IDS / sizeof RECORD_IDS[0]))) {
            keep_record(type, code, p, n);
            if (streamed(code)) keep_recent(p, n);
        } else {
            keep_recent(p, n);
        }
        return;
    }
    keep_recent(p, n);
}


/* ── The classic trace (a modem without the agent: Helio) ─────────────────
 * The modem's partition holds its own description of the trace, md1_mdmlayout (restored like the filter): which trace
 * records carry an over-the-air message and from which byte (#OTA_INFO: "NAME(id), OTA_MSG_OFFSET, n"), which
 * primitives are engineering messages (#MSG_INFO: "MSG_ID_NAME(id), field, offset, size"). In the log such a record
 * is 20 <kind> <u16 length> <4 bytes> and its body: kind 1 a trace (its id the first u32; at OTA_MSG_OFFSET u16 ×3
 * and the message's u16 length, then the message; the body padded to 4 bytes), kind 0 a primitive (source module u16
 * at 0, SIM 2's being SIM 1's + 1; message id u16 at 6; 20 bytes when it came without data). The log mixes these
 * records with L1's compact trace, so they are found by their expected shape rather than walked in sequence. Seen on
 * a Helio A22 (MT6761, LR12A) with the PS-only filter and the EM filter from its own partition. */

typedef struct { uint32_t id; uint16_t off; } OtaKind;
static OtaKind *ota_kinds;
static int ota_kind_count = 0;
static uint16_t *em_ids;
static int em_id_count = 0;
static volatile int classic = 0;

typedef struct { uint16_t msg, module; int64_t at; uint16_t len, cap; uint8_t *data; } EmRec;
#define MAX_EM 256
#define EM_MAX_BYTES 16384
#define EM_RING 512
#define EM_RING_BYTES 512
static EmRec ems[MAX_EM];
static int em_count = 0;
static int64_t em_total = 0;

/* Small engineering messages also go into a ring as they come (random access steps come several at once, and the app
 * must see each, not only the last): {"cmd":"emlog","since":N}. */
typedef struct { int64_t n, at; uint16_t msg, module, len; uint8_t data[EM_RING_BYTES]; } EmEvent;
static EmEvent *em_ring;
static int64_t em_next = 1;


/* Each message as long as it came (a capability is several KB). [channel]: the OTA id an agent's record names (0 in
 * the classic trace, whose trace id implies it); [before]: its parameters. */
#define OTA_MAX 32768
#define OTA_BEFORE 32
typedef struct { int64_t n, at; uint32_t id, channel; uint16_t module, len, cap, before_len; uint8_t before[OTA_BEFORE]; uint8_t *data; } OtaRec;
#define OTA_RING 512
static OtaRec *otas;
static int64_t ota_next = 1;

static uint8_t *cbuf;
static int clen = 0;
#define CBUF (1 << 17)
/* RRC's measurements are 4.7 KB on every Helio, the MAC's last blocks 12.8. A primitive over [LONG_RECORD] is taken only at
 * its message's own length: a chance match that long would swallow the records after it. IMS ones carry a text of any length. */
#define MAX_RECORD 16384
#define LONG_RECORD 4096
#define LONG_KINDS 64
static struct { uint16_t id; uint32_t end; } long_kinds[LONG_KINDS];
static int long_kind_count = 0;

/* A field of message [id] ends at [end]. */
static void long_kind(uint16_t id, uint32_t end) {
    if (end <= LONG_RECORD) return;
    for (int k = 0; k < long_kind_count; k++) if (long_kinds[k].id == id) { if (end > long_kinds[k].end) long_kinds[k].end = end; return; }
    if (long_kind_count < LONG_KINDS) { long_kinds[long_kind_count].id = id; long_kinds[long_kind_count++].end = end; }
}

static int long_fits(uint16_t id, int len) {
    for (int k = 0; k < long_kind_count; k++) if (long_kinds[k].id == id) return len >= (int)long_kinds[k].end && len < (int)long_kinds[k].end + 8;
    return agent_streamed(id);
}

static int cmp_ota(const void *a, const void *b) {
    uint32_t x = ((const OtaKind *)a)->id, y = ((const OtaKind *)b)->id;
    return x < y ? -1 : x > y;
}

static int cmp_u16(const void *a, const void *b) { return (int)*(const uint16_t *)a - (int)*(const uint16_t *)b; }

static const OtaKind *ota_kind(uint32_t id) {
    int lo = 0, hi = ota_kind_count - 1;
    while (lo <= hi) {
        int mid = (lo + hi) / 2;
        if (ota_kinds[mid].id == id) return &ota_kinds[mid];
        if (ota_kinds[mid].id < id) lo = mid + 1; else hi = mid - 1;
    }
    return NULL;
}

static void keep_em(uint16_t msg, uint16_t module, const uint8_t *p, int n) {
    if (n > EM_MAX_BYTES) n = EM_MAX_BYTES;
    if (em_ring && n <= EM_RING_BYTES) {
        EmEvent *e = &em_ring[em_next % EM_RING];
        e->n = em_next++;
        e->at = record_wall();
        e->msg = msg;
        e->module = module;
        e->len = (uint16_t)n;
        memcpy(e->data, p, (size_t)n);
    }
    EmRec *r = NULL;
    for (int i = 0; i < em_count; i++) if (ems[i].msg == msg && ems[i].module == module) { r = &ems[i]; break; }
    if (!r) {
        if (em_count == MAX_EM) return;
        r = &ems[em_count];
        memset(r, 0, sizeof *r);
        r->msg = msg;
        r->module = module;
        em_count++;
    }
    if (r->cap < n) {
        /* Each message as long as it comes (EL1 status 920 bytes, L2's 11 KB). */
        uint8_t *grown = realloc(r->data, (size_t)n);
        if (!grown) return;
        r->data = grown;
        r->cap = (uint16_t)n;
    }
    r->at = record_mono();
    r->len = (uint16_t)n;
    memcpy(r->data, p, (size_t)n);
    em_total++;
}

static void keep_ota(uint32_t id, uint16_t module, uint32_t channel, const uint8_t *before, int before_len, const uint8_t *p, int n) {
    OtaRec *r = &otas[ota_next % OTA_RING];
    if (n > OTA_MAX) n = OTA_MAX;
    if (r->cap < n) {
        uint8_t *grown = realloc(r->data, (size_t)n);
        if (!grown) return;
        r->data = grown;
        r->cap = (uint16_t)n;
    }
    r->n = ota_next++;
    r->at = record_wall();
    r->id = id;
    r->channel = channel;
    r->module = module;
    r->before_len = (uint16_t)(before_len < OTA_BEFORE ? before_len : OTA_BEFORE);
    if (r->before_len) memcpy(r->before, before, r->before_len);
    r->len = (uint16_t)n;
    memcpy(r->data, p, (size_t)n);
}

static void classic_scan(const uint8_t *p, ssize_t n) {
    if (n > CBUF) { p += n - CBUF; n = CBUF; }
    if (clen + n > CBUF) { int drop = clen + (int)n - CBUF; memmove(cbuf, cbuf + drop, (size_t)(clen - drop)); clen -= drop; }
    memcpy(cbuf + clen, p, (size_t)n);
    clen += (int)n;
    int i = 0;
    while (i + 8 <= clen) {
        if (cbuf[i] != 0x20 || cbuf[i + 1] > 1) { i++; continue; }
        int len = cbuf[i + 2] | (cbuf[i + 3] << 8);
        if (len < 8 || len > MAX_RECORD) { i++; continue; }
        if (i + 16 > clen) break;
        const uint8_t *r = cbuf + i + 8;
        if (cbuf[i + 1] == 1 ? !ota_kind(rd32le(r)) : !listed(rd16le(r + 6), em_ids, em_id_count)) { i++; continue; }
        if (cbuf[i + 1] == 0 && len > LONG_RECORD && !long_fits(rd16le(r + 6), len)) { i++; continue; }
        if (i + 8 + len > clen) break; /* the rest comes with the next read */
        if (cbuf[i + 1] == 1) {
            const OtaKind *k = ota_kind(rd32le(r));
            if (k && k->off + 8 <= len) {
                int pdu = r[k->off + 6] | (r[k->off + 7] << 8);
                if (pdu > 0 && k->off + 8 + pdu <= len && len - (k->off + 8 + pdu) < 4) {
                    keep_ota(k->id, (uint16_t)(r[6] | (r[7] << 8)), rd16le(r + k->off + 2), NULL, 0, r + k->off + 8, pdu);
                    if (stream_level == 1) stream_keep(0x73, 0, cbuf + i, 8 + len);
                    i += 8 + len;
                    continue;
                }
            }
        } else if (len > 20) {
            keep_em(rd16le(r + 6), rd16le(r), r, len);
            if (stream_level == 1) stream_keep(0x73, 0, cbuf + i, 8 + len);
            i += 8 + len;
            continue;
        }
        i++;
    }
    if (i > 0) { memmove(cbuf, cbuf + i, (size_t)(clen - i)); clen -= i; }
}

/* The classic log is blocks one right after another: AC CA, the source's number inverted, the number, u16 length (at
 * most 65530), the bytes, with nothing between them (Helio A22, P35, G85). A record goes on in the next block of its source, so the 6 bytes are cut out of the stream; left in,
 * a message across the border had them in its middle. The records above come from source 0xFF. 0x67 and 0x69 are
 * the physical layer's own traces, nine tenths of the bytes: they hold no messages, so they are not looked through; any
 * other source is. A log without such blocks, or one read from its
 * middle, is looked through whole until the first head. (AC CA EF 10 is an agent's frame, with a u32 length.) */
#define BLOCK_HEAD 6
#define BLOCK_AGENT 0x10
#define BLOCK_L1 0x67
#define BLOCK_L1_TOO 0x69
static uint8_t block_head[BLOCK_HEAD];
static int block_head_len = 0, blocks_known = 0, block_skipped = 0;
static uint32_t block_left = 0;

/* A record cut short by what is missing is not joined to what comes. */
static void blocks_anew(void) { block_head_len = 0; blocks_known = 0; block_left = 0; clen = 0; }

static void block_begin(const uint8_t *h) {
    blocks_known = 1;
    block_head_len = 0;
    block_left = rd16le(h + 4);
    block_skipped = h[3] == BLOCK_L1 || h[3] == BLOCK_L1_TOO;
}

/* Whether [n] bytes are a block's head, or can be its beginning. */
static int block_heads(const uint8_t *p, int n) {
    if ((n > 0 && p[0] != 0xAC) || (n > 1 && p[1] != 0xCA)) return 0;
    return n < 4 || (p[2] == (uint8_t)~p[3] && p[3] != BLOCK_AGENT);
}

static void classic_feed(const uint8_t *p, ssize_t n) {
    static uint8_t look[BLOCK_HEAD + 4096];
    while (n > 0) {
        if (block_left > 0) {
            ssize_t take = n < (ssize_t)block_left ? n : (ssize_t)block_left;
            if (take > CBUF / 2) take = CBUF / 2;
            if (!block_skipped) classic_scan(p, take);
            block_left -= (uint32_t)take;
            p += take;
            n -= take;
            continue;
        }
        if (blocks_known) {
            block_head[block_head_len++] = *p++;
            n--;
            if (block_head_len < BLOCK_HEAD) continue;
            if (block_heads(block_head, BLOCK_HEAD)) block_begin(block_head);
            else { blocks_known = 0; clen = 0; } /* a part of the log is missing: the next head is looked for, from these bytes on */
            continue;
        }
        int had = block_head_len, take = n < 4096 ? (int)n : 4096, all = had + take, at = 0;
        memcpy(look, block_head, (size_t)had);
        memcpy(look + had, p, (size_t)take);
        while (at + BLOCK_HEAD <= all && !block_heads(look + at, BLOCK_HEAD)) at++;
        if (at + BLOCK_HEAD <= all) {
            if (at > 0) classic_scan(look, at);
            block_begin(look + at);
            p += at + BLOCK_HEAD - had;
            n -= at + BLOCK_HEAD - had;
            continue;
        }
        int rest = all < BLOCK_HEAD ? all : BLOCK_HEAD - 1;
        while (rest > 0 && !block_heads(look + all - rest, rest)) rest--;
        if (all > rest) classic_scan(look, all - rest);
        memcpy(block_head, look + all - rest, (size_t)rest);
        block_head_len = rest;
        p += take;
        n -= take;
    }
}

static int parse_layout(const char *path, int extract);

/* Loads the layout from the partition (stored beside the helper, readable by the app: it names what is passed on). */
static int load_layout(void) {
    if (ota_kinds && em_ids && (ota_kind_count || em_id_count)) return 0;
    char path[200] = "/data/local/tmp/efira-md1_mdmlayout.bin", self[160];
    ssize_t l = readlink("/proc/self/exe", self, sizeof self - 1);
    if (l > 0) { self[l] = 0; char *slash = strrchr(self, '/'); if (slash) { *slash = 0; snprintf(path, sizeof path, "%s/md1_mdmlayout.bin", self); } }
    void *lib = dlopen("libccci_util_sys.so", RTLD_NOW);
    if (!lib) lib = dlopen("/system/lib64/libccci_util_sys.so", RTLD_NOW);
    if (!lib) lib = dlopen("/vendor/lib64/libccci_util_sys.so", RTLD_NOW);
    if (!lib) lib = dlopen("/system/lib/libccci_util_sys.so", RTLD_NOW);
    if (!lib) lib = dlopen("/vendor/lib/libccci_util_sys.so", RTLD_NOW);
    int (*restore)(const char *, const char *) = lib ? (int (*)(const char *, const char *))dlsym(lib, "restore_image_from_pt") : NULL;
    if (restore) restore("md1_mdmlayout", path);
    if (lib) dlclose(lib);
    chmod(path, 0644);
    return parse_layout(path, 1);
}

/* ── The modem's database (its NVRAM records, structures and message numbers, for the app) ──
 * The modem's partition (md1img) holds its images one after another, each behind a header: u32 0x58881688, u32 data
 * length, char name[32], u32 load address, u32 mode; an extended header (u32 0x58891689 at 48) gives the header's own
 * length at 52 and the alignment of the data at 68 (16 without it). The database is the image whose data starts with
 * "CATD": restore_image_from_pt gives it by name where the name is known, else the partition is read for it. */
static int is_database(const char *path) {
    uint8_t head[4];
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return 0;
    int ok = read(fd, head, 4) == 4 && !memcmp(head, "CATD", 4);
    close(fd);
    return ok;
}

static int modem_partition(char *out, size_t size) {
    char slot[PROP_VALUE_MAX] = "";
    __system_property_get("ro.boot.slot_suffix", slot);
    static const char *const dirs[] = {"/dev/block/by-name/", "/dev/block/platform/bootdevice/by-name/"};
    for (int i = 0; i < 2; i++) {
        snprintf(out, size, "%smd1img%s", dirs[i], slot);
        if (access(out, R_OK) == 0) return 0;
        snprintf(out, size, "%smd1img", dirs[i]);
        if (access(out, R_OK) == 0) return 0;
    }
    return -1;
}

/* Writes the database to [path]; [names] gets the partition's image names ("name:length,…") when it was read. 0 or −1. */
static int restore_database(const char *path, char *names, size_t names_size) {
    names[0] = 0;
    void *lib = dlopen("libccci_util_sys.so", RTLD_NOW);
    if (!lib) lib = dlopen("/system/lib64/libccci_util_sys.so", RTLD_NOW);
    if (!lib) lib = dlopen("/vendor/lib64/libccci_util_sys.so", RTLD_NOW);
    int (*restore)(const char *, const char *) = lib ? (int (*)(const char *, const char *))dlsym(lib, "restore_image_from_pt") : NULL;
    unlink(path);
    if (restore) restore("md1_mddb", path);
    if (lib) dlclose(lib);
    if (is_database(path)) { chmod(path, 0644); return 0; }
    unlink(path);
    char part[96];
    if (modem_partition(part, sizeof part) != 0) return -1;
    int fd = open(part, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    int64_t at = 0, best_at = -1;
    uint32_t best_len = 0;
    size_t used = 0;
    for (int images = 0; images < 64; images++) {
        uint8_t head[512];
        if (pread(fd, head, sizeof head, at) != (ssize_t)sizeof head || rd32le(head) != 0x58881688u) break;
        uint32_t length = rd32le(head + 4), header = 512, align = 16;
        if (rd32le(head + 48) == 0x58891689u) {
            if (rd32le(head + 52) >= 64 && rd32le(head + 52) <= 4096) header = rd32le(head + 52);
            if (rd32le(head + 68) >= 1 && rd32le(head + 68) <= 65536) align = rd32le(head + 68);
        }
        char name[33];
        memcpy(name, head + 8, 32);
        name[32] = 0;
        for (char *c = name; *c; c++) if ((unsigned char)*c < 0x20 || *c == '"' || *c == '\\') *c = '?';
        int wrote = snprintf(names + used, names_size - used, "%s%s:%u", used ? "," : "", name, length);
        if (wrote > 0 && (size_t)wrote < names_size - used) used += (size_t)wrote;
        uint8_t magic[4];
        if (pread(fd, magic, 4, at + header) == 4 && !memcmp(magic, "CATD", 4) && !strstr(name, "meta") && length > best_len) {
            best_at = at + header;
            best_len = length;
        }
        at += header + ((int64_t)length + align - 1) / align * align;
    }
    int ok = -1;
    if (best_at >= 0) {
        int out = open(path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
        if (out >= 0) {
            uint8_t chunk[65536];
            uint32_t left = best_len;
            int64_t from = best_at;
            while (left > 0) {
                ssize_t n = pread(fd, chunk, left < sizeof chunk ? left : sizeof chunk, from);
                if (n <= 0 || write(out, chunk, (size_t)n) != n) break;
                left -= (uint32_t)n;
                from += n;
            }
            close(out);
            if (left == 0) { chmod(path, 0644); ok = 0; } else unlink(path);
        }
    }
    close(fd);
    return ok;
}

/* What md_monitor is asked for (its traps): the engineering messages the app reads, by name (their ids differ between
 * modem builds; the layout names them), and the signalling of the over-the-air channels below (#GLOBAL_ID). */
static const char *const MDM_EM_NAMES[] = {
    "MSG_ID_EM_EL1_STATUS_IND",                     /* each LTE carrier: levels per RX, CQI, rank, MCS, rates, uplink */
    "MSG_ID_EM_ERRC_MOB_MEAS_INTRARAT_INFO_IND",    /* the serving cell as RRC measures it and the LTE neighbours */
    "MSG_ID_EM_ERRC_SERVING_INFO_IND",              /* cell identity, tracking area, uplink EARFCN */
    "MSG_ID_EM_EMAC_RACH_TRIGGER_IND",              /* the random access, step by step */
    "MSG_ID_EM_EMAC_MSG2_REPORT_IND",
    "MSG_ID_EM_EMAC_MSG4_REPORT_IND",
    "MSG_ID_EM_EMAC_RACH_FINISH_IND",
    "MSG_ID_EM_EMAC_RACH_SUCCESS_IND",
    "MSG_ID_EM_EMAC_RACH_FAILURE_IND",
    "MSG_ID_EM_EMAC_OV_STATUS_500_IND",             /* MAC: bits each way, CRC and HARQ counts, SCells' states */
    "MSG_ID_EM_UPCM_PS_TPUT_INFO_IND",              /* the data's own rate each way */
    "MSG_ID_EM_EMAC_DL_TBS_REPORT_IND",             /* the MAC's last 400 downlink blocks, their sizes (12.8 KB) */
};
#define MDM_EM_COUNT ((int)(sizeof MDM_EM_NAMES / sizeof MDM_EM_NAMES[0]))
static uint16_t mdm_em_ids[MDM_EM_COUNT];

/* LTE RRC (BCCH-BCH … MCCH) and EPS NAS (protected and plain); of 2G, RR, GPRS RLC/MAC control and the NAS of both domains
 * (MM, CC and supplementary services, GMM, SM; no SMS), as the app's signalling decoder reads them. */
static const char *const MDM_OTA_PREFIXES[] = {
    "PROTOCOL_SECTION__LTE_RRC_", "PROTOCOL_SECTION__NAS_EPS", "PROTOCOL_SECTION__RR(", "PROTOCOL_SECTION__RR_",
    "PROTOCOL_SECTION__GSM_RLCMAC_", "PROTOCOL_SECTION__NAS(", "PROTOCOL_SECTION__NAS_MM_", "PROTOCOL_SECTION__NAS_CC_",
    "PROTOCOL_SECTION__NAS_CISS_", "PROTOCOL_SECTION__NAS_GMM_", "PROTOCOL_SECTION__NAS_SM(",
};
#define MDM_OTA_MAX 48
static uint32_t mdm_ota_ids[MDM_OTA_MAX];
static int mdm_ota_count = 0;

/* L1 messages md_monitor omits for one SIM (on a Helio A22 SIM 1's EL1 status never reaches it, under load either) go
 * to the RIL instead when requested as MediaTek's engineering mode does: `AT+EINFO=<flag|8>,<EM index>,0` on that SIM's channel,
 * after which the modem sends `+ENWINFO: <EM index>,<hex of the message from byte 28>` to rild. rild writes the line
 * to the radio log ("[<slot>] AT< +ENWINFO: …", tag AT, cut at 1023 characters: an EL1 status keeps its carriers and
 * downlink, not its uplink), where the helper reads it. A message's EM index comes from #MSG_EM_ID_MAPPING. */
static const char *const EINFO_NAMES[] = {
    "MSG_ID_EM_EL1_STATUS_IND",          /* carriers, downlink: CQI, rank, MCS, RBs, modulation, BLER, rate */
    "MSG_ID_EM_EL1_CIQ_PUSCH_IND",       /* PUSCH power, transmissions, the CSI reports' rank and CQI */
    "MSG_ID_EM_EL1_STATUS_UL_TPUT_IND",  /* the uplink's rate */
    "MSG_ID_EM_EL1_STATUS_PUSCH_RPT_IND", /* PUSCH transmissions one by one: RBs, modulation, TB, power (some 11 fit) */
};
#define EINFO_COUNT ((int)(sizeof EINFO_NAMES / sizeof EINFO_NAMES[0]))
static uint16_t einfo_msgs[EINFO_COUNT];
static int einfo_types[EINFO_COUNT];
static uint16_t sim2_module = 0;   /* a module #SIM2_INFO lists: what the app reads as SIM 2 */
/* #EM_ORDER of a layout made of the database: the message that orders engineering messages, its SAP, its sender, L4C of
 * either SIM. And of the messages that come only when ordered, those that tell it worked: RRC's measurements are not one, a
 * Helio G85 sends them unasked. */
static uint32_t em_order[5];
static const char *const ORDER_SIGNS[] = {"MSG_ID_EM_RAC_INFO_IND", "MSG_ID_EM_EMAC_OV_STATUS_500_IND", "MSG_ID_EM_RRM_MEASUREMENT_REPORT_INFO_IND"};
#define ORDER_SIGN_COUNT ((int)(sizeof ORDER_SIGNS / sizeof ORDER_SIGNS[0]))
static uint16_t order_signs[ORDER_SIGN_COUNT];
static void start_einfo(void);

/* Whether a #MSG_INFO line is one of the messages the helper passes on (its name before the bracket). */
static int wanted_message(const char *line, size_t n) {
    for (int k = 0; k < MDM_EM_COUNT; k++) if (strlen(MDM_EM_NAMES[k]) == n && !strncmp(line, MDM_EM_NAMES[k], n)) return 1;
    for (int k = 0; k < EINFO_COUNT; k++) if (strlen(EINFO_NAMES[k]) == n && !strncmp(line, EINFO_NAMES[k], n)) return 1;
    /* For an agent's messages, only the strings' first characters (the registration's run to about 1400 lines). */
    const char *element = strchr(line, '[');
    if (element && strncmp(element, "[0]", 3)) return 0;
    for (int k = 0; k < AGENT_EM_COUNT; k++) if (strlen(AGENT_EM_NAMES[k]) == n && !strncmp(line, AGENT_EM_NAMES[k], n)) return 1;
    for (int k = 0; k < AGENT_EM_KEPT_COUNT; k++) if (strlen(AGENT_EM_KEPT[k]) == n && !strncmp(line, AGENT_EM_KEPT[k], n)) return 1;
    return 0;
}

/* The layout is parsed here anyway in a fraction of a second, while the app takes 64–122 s for all 7.4 MB on a Helio
 * A22. So the lines the app reads (section heads, OTA kinds, channel names, the fields of passed-on messages, SIM 2's
 * modules: about 0.9 MB) are also written beside it as "<name>.app.txt", whole or not at all (written aside, then
 * renamed). */
/* [extract]: the lines the app reads are written beside it too. */
static int parse_layout(const char *path, int extract) {
    FILE *f = fopen(path, "r");
    if (!f) return -1;
    char line[512], app_path[220], app_tmp[230];
    snprintf(app_path, sizeof app_path, "%s", path);
    char *dot = strrchr(app_path, '.');
    if (dot && !strcmp(dot, ".bin")) *dot = 0;
    strncat(app_path, ".app.txt", sizeof app_path - strlen(app_path) - 1);
    snprintf(app_tmp, sizeof app_tmp, "%s.new", app_path);
    FILE *app = extract ? fopen(app_tmp, "w") : NULL;
    if (app) fputs("###### VER 2.0 ######\n", app);
    int capacity_ota = 1024, capacity_em = 1024, section = 0;
    ota_kinds = malloc(sizeof(OtaKind) * (size_t)capacity_ota);
    em_ids = malloc(sizeof(uint16_t) * (size_t)capacity_em);
    if (!ota_kinds || !em_ids) { fclose(f); if (app) { fclose(app); unlink(app_tmp); } return -1; }
    while (fgets(line, sizeof line, f)) {
        if (line[0] == '#') {
            section = !strncmp(line, "#OTA_INFO", 9) ? 1 : !strncmp(line, "#MSG_INFO", 9) ? 2 : !strncmp(line, "#GLOBAL_ID", 10) ? 3
                : !strncmp(line, "#MSG_EM_ID_MAPPING", 18) ? 4 : !strncmp(line, "#SIM2_INFO", 10) ? 5
                /* (and not "#PEER_INFO_WITHOUT_HEADER") */
                : !strncmp(line, "#PEER_INFO", 10) && line[10] != '_' ? 6 : !strncmp(line, "#EM_ORDER", 9) ? 7 : 0;
            if (app && (section == 1 || section == 2 || section == 3 || section == 5 || section == 6)) fputs(line, app);
            continue;
        }
        if (section == 7) {
            uint32_t n[5];
            if (sscanf(line, "%u %u %u %u %u", &n[0], &n[1], &n[2], &n[3], &n[4]) == 5) memcpy(em_order, n, sizeof em_order);
            continue;
        }
        if (section == 6) {
            /* Where what follows a message's parameters begins, per message, in a section of its own. */
            char *bracket = strchr(line, '(');
            if (app && bracket && wanted_message(line, (size_t)(bracket - line))) fputs(line, app);
            continue;
        }
        if (app && (section == 3 || section == 5)) fputs(line, app);
        if (app && section == 1 && strstr(line, ", OTA_MSG_OFFSET, ")) fputs(line, app);
        if (app && section == 2) {
            char *bracket = strchr(line, '(');
            if (bracket && wanted_message(line, (size_t)(bracket - line))) fputs(line, app);
        }
        if (section == 4) {
            /* "16370, 249": a message and its EM index */
            unsigned long msg = strtoul(line, NULL, 10);
            char *comma = strchr(line, ',');
            for (int k = 0; comma && k < EINFO_COUNT; k++) if (einfo_msgs[k] && einfo_msgs[k] == msg) einfo_types[k] = (int)strtol(comma + 1, NULL, 10);
            continue;
        }
        if (section == 5) {
            unsigned long module = strtoul(line, NULL, 10);
            if (!sim2_module && module > 0 && module <= 0xFFFF) sim2_module = (uint16_t)module;
            continue;
        }
        char *open_ = strchr(line, '('), *close_ = open_ ? strchr(open_, ')') : NULL;
        if (!open_ || !close_) continue;
        unsigned long id = strtoul(open_ + 1, NULL, 10);
        if (section == 3) {
            for (size_t k = 0; k < sizeof MDM_OTA_PREFIXES / sizeof MDM_OTA_PREFIXES[0]; k++) {
                size_t n = strlen(MDM_OTA_PREFIXES[k]);
                if (strncmp(line, MDM_OTA_PREFIXES[k], n) || mdm_ota_count == MDM_OTA_MAX) continue;
                int seen = 0;
                for (int i = 0; i < mdm_ota_count; i++) if (mdm_ota_ids[i] == id) seen = 1;
                if (!seen) mdm_ota_ids[mdm_ota_count++] = (uint32_t)id;
            }
            continue;
        }
        if (section == 2 && id <= 0xFFFF) {
            size_t n = (size_t)(open_ - line);
            /* "MSG_ID_NAME(id), field, offset, size" */
            char *size = strrchr(close_, ','), *offset = size;
            while (offset && offset > close_ + 1 && *--offset != ',') {}
            if (size && offset < size && *offset == ',') long_kind((uint16_t)id, (uint32_t)(strtoul(offset + 1, NULL, 10) + strtoul(size + 1, NULL, 10)));
            for (int k = 0; k < MDM_EM_COUNT; k++)
                if (strlen(MDM_EM_NAMES[k]) == n && !strncmp(line, MDM_EM_NAMES[k], n)) mdm_em_ids[k] = (uint16_t)id;
            for (int k = 0; k < EINFO_COUNT; k++)
                if (strlen(EINFO_NAMES[k]) == n && !strncmp(line, EINFO_NAMES[k], n)) einfo_msgs[k] = (uint16_t)id;
            for (int k = 0; k < AGENT_EM_COUNT; k++)
                if (strlen(AGENT_EM_NAMES[k]) == n && !strncmp(line, AGENT_EM_NAMES[k], n)) agent_em_ids[k] = (uint16_t)id;
            for (int k = 0; k < AGENT_EM_KEPT_COUNT; k++)
                if (strlen(AGENT_EM_KEPT[k]) == n && !strncmp(line, AGENT_EM_KEPT[k], n)) agent_kept_ids[k] = (uint16_t)id;
            for (int k = 0; k < ORDER_SIGN_COUNT; k++)
                if (strlen(ORDER_SIGNS[k]) == n && !strncmp(line, ORDER_SIGNS[k], n)) order_signs[k] = (uint16_t)id;
        }
        if (section == 1) {
            char *at = strstr(close_, ", OTA_MSG_OFFSET, ");
            if (!at || ota_kind_count == capacity_ota) continue;
            ota_kinds[ota_kind_count].id = (uint32_t)id;
            ota_kinds[ota_kind_count].off = (uint16_t)strtoul(at + 18, NULL, 10);
            ota_kind_count++;
        } else if (section == 2 && id <= 0xFFFF) {
            if (em_id_count && em_ids[em_id_count - 1] == (uint16_t)id) continue; /* a message's fields come together */
            if (em_id_count == capacity_em) continue;
            em_ids[em_id_count++] = (uint16_t)id;
        }
    }
    fclose(f);
    if (app) {
        int ok = !ferror(app);
        ok &= fclose(app) == 0;
        if (ok && !rename(app_tmp, app_path)) chmod(app_path, 0644);
        else unlink(app_tmp);
    }
    qsort(ota_kinds, (size_t)ota_kind_count, sizeof(OtaKind), cmp_ota);
    qsort(em_ids, (size_t)em_id_count, sizeof(uint16_t), cmp_u16);
    int k = 0;
    for (int i = 0; i < em_id_count; i++) if (!k || em_ids[k - 1] != em_ids[i]) em_ids[k++] = em_ids[i];
    em_id_count = k;
    return ota_kind_count > 0 || em_id_count > 0 ? 0 : -1;
}

/* ── The vendor's modem monitor (Helio) ──────────────────────────────────────────────
 *
 * md_monitor's command socket uses MCP frames: AE CD E8 F4, a little-endian u16 kind, a little-endian u32 length,
 * then the data. Commands are NUL-terminated JSON (0x5775); replies are 0x5875. Trap frames delivered to the client
 * use kind 0xCAAC. Their body is one or more [u8 trap kind, u32 length, raw data] records. EM is kind 3, and its raw
 * data is the complete primitive: source module at 0, message id at 6, md1_mdmlayout fields at their named offsets.
 *
 * Subscriptions name a trap kind and an id: "EM" (kind 3) a message id of #MSG_INFO, "OTA" (kind 2) a channel of
 * #GLOBAL_ID (703 = LTE RRC DL-DCCH, 801 = plain EPS NAS…); a trace id is refused (ret 12), as are "IP" and "ALL". An
 * OTA trap's raw data is the classic trace's record body: the trace id at 0, the source module at 6, at the trace's
 * OTA_MSG_OFFSET four u16 (4, the channel, 0, the message's length) and the message, the body padded past it. Each
 * subscription enables its message in the modem's EM filter (md_monitor's Filter_EnableEM), so messages the phone's
 * own logging leaves off arrive too. Seen on a Helio A22 (MT6761): EL1 status about once a second on the SIM whose
 * radio is on, neighbours every 5 s, random access step by step, RRC and NAS as they pass.
 *
 * The server accepts sessions only from a short built-in MediaTek client allowlist. This root-only helper has no
 * Android package identity, so it uses the engineering mode's client identity and vendor protocol secret solely for the fixed list of
 * read-only subscriptions above (MDM_EM_NAMES, MDM_OTA_PREFIXES). Neither value is accepted from the app or exposed as
 * a general command.
 */
#define MCP_MAGIC 0xF4E8CDAEu
#define MCP_REQUEST 0x5775u
#define MCP_RESPONSE 0x5875u
#define MCP_TRAPS 0xCAACu
#define MDM_STREAM_BYTES (1 << 17)

static int mdm_command_fd = -1, mdm_listener = -1;
static volatile int mdm_data_fd = -1;
static unsigned long long mdm_session = 0;
static int mdm_started = 0;
static uint8_t mdm_stream[MDM_STREAM_BYTES];
static int mdm_stream_len = 0;

static int abstract_socket(const char *name, int server) {
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    struct sockaddr_un a;
    memset(&a, 0, sizeof a);
    a.sun_family = AF_UNIX;
    size_t n = strlen(name);
    if (n > sizeof a.sun_path - 2) { close(fd); errno = ENAMETOOLONG; return -1; }
    memcpy(a.sun_path + 1, name, n);
    socklen_t alen = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + n);
    int r = server ? bind(fd, (struct sockaddr *)&a, alen) : connect(fd, (struct sockaddr *)&a, alen);
    if (r < 0 || (server && listen(fd, 1) < 0)) { int e = errno; close(fd); errno = e; return -1; }
    return fd;
}

static int mdm_all(int fd, void *data, size_t n, int writing, int timeout_ms) {
    uint8_t *p = data;
    int64_t until = mono_ms() + timeout_ms;
    while (n) {
        ssize_t k = writing ? write(fd, p, n) : read(fd, p, n);
        if (k > 0) { p += k; n -= (size_t)k; continue; }
        if (k == 0) return -1;
        if (errno == EINTR) continue;
        if (errno != EAGAIN && errno != EWOULDBLOCK) return -1;
        int left = (int)(until - mono_ms());
        if (left <= 0 || aborted()) return -1;
        struct pollfd pf = {fd, writing ? POLLOUT : POLLIN, 0};
        if (poll(&pf, 1, left < 200 ? left : 200) < 0 && errno != EINTR) return -1;
    }
    return 0;
}

static int mdm_exchange(const char *json, char *reply, size_t reply_size) {
    uint8_t h[10] = {0xAE, 0xCD, 0xE8, 0xF4};
    size_t json_len = strlen(json) + 1; /* the NUL is part of MCP's payload */
    int wait = stopping ? STOP_MS : 5000;
    if (mdm_command_fd < 0 || json_len > 65535 || reply_size < 2) return -1;
    wr16le(h + 4, MCP_REQUEST);
    wr32le(h + 6, (uint32_t)json_len);
    if (mdm_all(mdm_command_fd, h, sizeof h, 1, wait) || mdm_all(mdm_command_fd, (void *)json, json_len, 1, wait) ||
        mdm_all(mdm_command_fd, h, sizeof h, 0, wait)) return -1;
    uint32_t n = rd32le(h + 6);
    if (rd32le(h) != MCP_MAGIC || rd16le(h + 4) != MCP_RESPONSE || n >= reply_size) return -1;
    if (mdm_all(mdm_command_fd, reply, n, 0, wait)) return -1;
    reply[n] = 0;
    return strstr(reply, "\"ret\":0") ? 0 : -1;
}

static int mdm_call(const char *api, const char *method, unsigned long long doer, const char *arg,
                    char *reply, size_t reply_size) {
    char json[1024];
    int n = snprintf(json, sizeof json,
                     "{\"api\":\"%s\",\"method\":\"%s\",\"version\":1,\"secret\":\"%s\",\"doerId\":%llu,\"arg\":%s}",
                     api, method, MDM_SECRET, doer, arg);
    return n > 0 && n < (int)sizeof json ? mdm_exchange(json, reply, reply_size) : -1;
}

static void stop_md_monitor(void) {
    char reply[1024], arg[128];
    if (mdm_command_fd >= 0 && mdm_session) {
        snprintf(arg, sizeof arg, "{\"sessionId\":%llu}", mdm_session);
        mdm_call("MDMonitor.Trap", "disable", mdm_session, arg, reply, sizeof reply);
        mdm_call("MDMonitor.Session", "close", mdm_session, arg, reply, sizeof reply);
    }
    int data = mdm_data_fd;
    mdm_data_fd = -1;
    if (data >= 0) close(data);
    if (mdm_listener >= 0) close(mdm_listener);
    if (mdm_command_fd >= 0) close(mdm_command_fd);
    mdm_listener = mdm_command_fd = -1;
    mdm_session = 0;
    mdm_stream_len = 0;
    if (mdm_started) { service("stop", MDM_SERVICE); mdm_started = 0; }
}

static int start_md_monitor(void) {
    mdm_command_fd = abstract_socket(MDM_SOCKET, 0);
    /* Not on a Pixel: there is no such service to start, and the wait for it would hold the log up. */
    if (mdm_command_fd < 0 && !tensor() && !service_running(MDM_SERVICE)) {
        service("start", MDM_SERVICE);
        mdm_started = 1;
        for (int i = 0; i < 25 && mdm_command_fd < 0 && !aborted(); i++) {
            usleep(200000);
            mdm_command_fd = abstract_socket(MDM_SOCKET, 0);
        }
    }
    if (mdm_command_fd < 0) { note("%s: no command socket", "md_monitor", 0, 0); stop_md_monitor(); return -1; }
    if (load_layout() != 0) { note("%s: no layout", "md_monitor", 0, 0); stop_md_monitor(); return -1; }
    fcntl(mdm_command_fd, F_SETFL, fcntl(mdm_command_fd, F_GETFL) | O_NONBLOCK);

    char reply[2048] = "";
    if (mdm_call("MDMonitor.Session", "create", 0,
                 "{\"client_package\":\"com.mediatek.engineermode\"}", reply, sizeof reply)) {
        /* Note the reply, so the archive tells a refusal from a service speaking another protocol. */
        note_text("md_monitor refused the session", reply);
        stop_md_monitor();
        return -1;
    }
    const char *id = strstr(reply, "\"sessionId\":");
    mdm_session = id ? strtoull(id + 12, NULL, 10) : 0;
    if (!mdm_session) { stop_md_monitor(); return -1; }

    char receiver[64], arg[512];
    snprintf(receiver, sizeof receiver, "efira_mdm_%ld", (long)getpid());
    mdm_listener = abstract_socket(receiver, 1);
    if (mdm_listener < 0) { stop_md_monitor(); return -1; }
    snprintf(arg, sizeof arg, "{\"sessionId\":%llu,\"server_name\":\"%s\"}", mdm_session, receiver);
    if (mdm_call("MDMonitor.Trap.Receiver", "set", mdm_session, arg, reply, sizeof reply)) {
        stop_md_monitor();
        return -1;
    }
    /* One at a time: a build lacking one of the messages still gives the others. */
    int em_ok = 0, ota_ok = 0;
    for (int k = 0; k < MDM_EM_COUNT; k++) {
        if (!mdm_em_ids[k] || aborted()) continue;
        snprintf(arg, sizeof arg, "{\"sessionId\":%llu,\"type\":\"EM\",\"msgId\":%u}", mdm_session, mdm_em_ids[k]);
        if (!mdm_call("MDMonitor.Trap", "subscribe", mdm_session, arg, reply, sizeof reply)) em_ok++;
    }
    for (int k = 0; k < AGENT_EM_KEPT_COUNT; k++) {
        if (!agent_kept_ids[k] || aborted()) continue;
        snprintf(arg, sizeof arg, "{\"sessionId\":%llu,\"type\":\"EM\",\"msgId\":%u}", mdm_session, agent_kept_ids[k]);
        if (!mdm_call("MDMonitor.Trap", "subscribe", mdm_session, arg, reply, sizeof reply)) em_ok++;
    }
    for (int k = 0; k < mdm_ota_count && !aborted(); k++) {
        snprintf(arg, sizeof arg, "{\"sessionId\":%llu,\"type\":\"OTA\",\"msgId\":%u}", mdm_session, mdm_ota_ids[k]);
        if (!mdm_call("MDMonitor.Trap", "subscribe", mdm_session, arg, reply, sizeof reply)) ota_ok++;
    }
    if (!em_ok && !ota_ok) {
        note("%s: no subscription taken", "md_monitor", 0, 0);
        stop_md_monitor();
        return -1;
    }
    snprintf(arg, sizeof arg, "{\"sessionId\":%llu}", mdm_session);
    if (mdm_call("MDMonitor.Trap", "enable", mdm_session, arg, reply, sizeof reply)) {
        stop_md_monitor();
        return -1;
    }
    struct pollfd pf = {mdm_listener, POLLIN, 0};
    int came = 0;
    for (int i = 0; i < 25 && !came && !aborted(); i++) came = poll(&pf, 1, 200) > 0;
    if (!came || (mdm_data_fd = accept4(mdm_listener, NULL, NULL, SOCK_CLOEXEC)) < 0) {
        stop_md_monitor();
        return -1;
    }
    fcntl(mdm_data_fd, F_SETFL, fcntl(mdm_data_fd, F_GETFL) | O_NONBLOCK);
    pthread_mutex_lock(&lock);
    classic = 1; /* layout-backed messages, whether they came from the trace or md_monitor */
    pthread_mutex_unlock(&lock);
    mode = "monitor";
    note("%s: %d engineering messages, %d signalling channels", "md_monitor", em_ok, ota_ok);
    return 0;
}

static void process_mdm_traps(const uint8_t *p, uint32_t n) {
    pthread_mutex_lock(&lock);
    keep(p, n);
    if (stream_level) stream_keep(0x72, 0, p, (int)n);
    frames_total++;
    uint32_t at = 0;
    while (at + 5 <= n) {
        uint8_t type = p[at];
        uint32_t len = rd32le(p + at + 1);
        if (len > n - at - 5) break;
        type_counts[type]++;
        records_total++;
        const uint8_t *raw = p + at + 5;
        if (type == 3 && len >= 8) {
            uint16_t msg = rd16le(raw + 6);
            if (listed(msg, em_ids, em_id_count)) keep_em(msg, rd16le(raw), raw, (int)len);
        } else if (type == 2 && len >= 8) {
            /* The message itself, from the trace's body (its padding is not part of the message). */
            const OtaKind *k = ota_kind(rd32le(raw));
            if (k && k->off + 8u <= len) {
                uint32_t pdu = rd16le(raw + k->off + 6);
                if (pdu > 0 && k->off + 8u + pdu <= len) keep_ota(k->id, rd16le(raw + 6), rd16le(raw + k->off + 2), NULL, 0, raw + k->off + 8, (int)pdu);
            }
        }
        at += 5 + len;
    }
    pthread_mutex_unlock(&lock);
}

static int drain_md_monitor(void) {
    int fd = mdm_data_fd;
    if (fd < 0) return -1;
    for (int round = 0; round < 16; round++) {
        if (mdm_stream_len == MDM_STREAM_BYTES) mdm_stream_len = 0;
        ssize_t got = read(fd, mdm_stream + mdm_stream_len, (size_t)(MDM_STREAM_BYTES - mdm_stream_len));
        if (got > 0) mdm_stream_len += (int)got;
        else if (got < 0 && (errno == EAGAIN || errno == EINTR)) break;
        else return -1;
        int pos = 0;
        while (mdm_stream_len - pos >= 10) {
            if (rd32le(mdm_stream + pos) != MCP_MAGIC) { pos++; continue; }
            uint32_t len = rd32le(mdm_stream + pos + 6);
            if (len > MDM_STREAM_BYTES - 10) { pos++; continue; }
            if ((int)(10 + len) > mdm_stream_len - pos) break;
            if (rd16le(mdm_stream + pos + 4) == MCP_TRAPS) process_mdm_traps(mdm_stream + pos + 10, len);
            pos += 10 + (int)len;
        }
        if (pos > 0) {
            memmove(mdm_stream, mdm_stream + pos, (size_t)(mdm_stream_len - pos));
            mdm_stream_len -= pos;
        }
    }
    return 0;
}

/* Parses the log as it comes: frames from the bytes, data frame payloads joined, records from those. A frame's payload
 * is consumed as it passes, however long the frame: under load the logger makes them half a megabyte (other streams
 * up to 1.4 MB, per a Dimensity 8400's own muxz log). */
static uint8_t *rbuf;
static int rlen = 0;
/* A record of a busy modem is up to hundreds of KB long; one over half the buffer would be taken for lost sync. */
#define RBUF (2 << 20)
/* Longest plausible frame: a header naming more is not one. */
#define FRAME_MAX (4u << 20)
static uint8_t head[16];
static int head_len = 0;
/* How much of the frame's payload is still to come, and whether it is records. */
static uint32_t payload_left = 0;
static int payload_records = 0;
/* Start of the frame's records in rbuf, until it is settled whether what preceded continues in it (-1: settled). */
static int frame_at = -1;

/* A record head: a type the agent uses, with a plausible record length. */
static int record_head(const uint8_t *p) {
    int n = p[1] | p[2] << 8 | p[3] << 16;
    return ((p[0] >= 0x11 && p[0] <= 0x17) || p[0] == 0x20) && n >= 8 && n < 65536;
}

static void parse_records(void) {
    int pos = 0;
    while (rlen - pos >= 4) {
        uint8_t type = rbuf[pos];
        uint32_t len = rbuf[pos + 1] | (rbuf[pos + 2] << 8) | ((uint32_t)rbuf[pos + 3] << 16);
        if ((type & 0xf0) == 0 || len < 4 || len > RBUF / 2) { pos++; continue; }
        if ((int)len > rlen - pos) break;
        if (memory_looks) memory_record(rbuf + pos, (int)len);
        else on_record(rbuf + pos, (int)len);
        pos += (int)len;
    }
    if (pos > 0) { memmove(rbuf, rbuf + pos, (size_t)(rlen - pos)); rlen -= pos; }
}

/* Whether a log that flowed is restarted when it stops (the agent answered once). */
static volatile int agent = 0;

/* Whether the NVRAM module's messages were let into the log since the log began ({"cmd":"nvram"}). */
static int nvram_filtered = 0;

static int waits_len = 0;   /* the bytes of a flush file held back ("raw_new" below) */
/* Another log begins (the logger was restarted): a half-read record is not its start. */
static void feed_anew(void) { again.bytes += waits_len; waits_len = 0; head_len = 0; payload_left = 0; rlen = 0; frame_at = -1; nvram_filtered = 0; blocks_anew(); }

/* The raw log of a flush file, kept and passed on, is whole frames from the first with a new record in it. The bytes since
 * the last frame began wait here while all in them was read before. */
static uint8_t *waits;
static int waits_cap = 0;

static void waits_add(const uint8_t *p, int n) {
    if (waits_len + n > waits_cap) {
        uint8_t *grown = realloc(waits, (size_t)(waits_len + n));
        if (!grown) { waits_len = 0; return; }
        waits = grown;
        waits_cap = waits_len + n;
    }
    memcpy(waits + waits_len, p, (size_t)n);
    waits_len += n;
}

static void raw_log(const uint8_t *p, int n) {
    keep(p, n);
    if (stream_level == 2) stream_keep(0x71, 0, p, n);
}

/* After [p] was parsed; [frames]: how many had begun before it. */
static void raw_new(const uint8_t *p, int n, int64_t frames) {
    if (again.state != AGAIN_NONE && frames_total != frames && waits_len >= (int)sizeof head) {
        /* Its head may have begun in the bytes before. */
        again.bytes += waits_len - (int)sizeof head;
        memmove(waits, waits + waits_len - sizeof head, sizeof head);
        waits_len = (int)sizeof head;
    }
    waits_add(p, n);
    if (again.state != AGAIN_NONE) return;
    for (int at = 0; at < waits_len; at += 65536) raw_log(waits + at, waits_len - at < 65536 ? waits_len - at : 65536);
    waits_len = 0;
}

static void feed(const uint8_t *p, ssize_t n) {
    pthread_mutex_lock(&lock);
    const int passes = pls_wanted && again.state != AGAIN_NONE;
    const uint8_t *all = p;
    const ssize_t all_n = n;
    const int64_t frames = frames_total;
    if (!log_looking && !passes && !memory_looks) raw_log(p, (int)n);
    if (dump_fd >= 0 && !memory_looks && write(dump_fd, p, (size_t)n) != n) { close(dump_fd); dump_fd = -1; }
    if (classic && !memory_looks) classic_feed(p, n);
    while (n > 0) {
        if (payload_left > 0) {
            int take = (int)(n < (ssize_t)payload_left ? n : (ssize_t)payload_left);
            if (payload_records) {
                if (take > RBUF / 2) take = RBUF / 2;
                if (rlen + take > RBUF) { rlen = 0; frame_at = -1; } /* records lost sync: start over */
                memcpy(rbuf + rlen, p, (size_t)take);
                rlen += take;
                /* A frame starts with a record (all 1532 of a Dimensity 8400's log do, and end with one): a half record
                 * before it is left over from a lost part of the log. */
                if (frame_at > 0 && rlen - frame_at >= 4) {
                    if (record_head(rbuf + frame_at)) { memmove(rbuf, rbuf + frame_at, (size_t)(rlen - frame_at)); rlen -= frame_at; }
                    frame_at = -1;
                }
                if (frame_at <= 0) { frame_at = -1; parse_records(); }
            }
            payload_left -= (uint32_t)take;
            p += take;
            n -= take;
            continue;
        }
        head[head_len++] = *p++;
        n--;
        /* Bytes holding no frame start are dropped, except a possible magic's first ones. */
        static const uint8_t magic[4] = {FRAME_MAGIC & 0xff, FRAME_MAGIC >> 8 & 0xff, FRAME_MAGIC >> 16 & 0xff, FRAME_MAGIC >> 24};
        while (head_len > 0 && memcmp(head, magic, (size_t)(head_len < 4 ? head_len : 4)) != 0) memmove(head, head + 1, (size_t)--head_len);
        if (head_len < (int)sizeof head) continue;
        uint32_t len = rd32le(head + 4), kind = rd32le(head + 8), check = rd32le(head + 12);
        if ((len ^ kind ^ FRAME_MAGIC) != check || len > FRAME_MAX) {
            frames_bad++;
            memmove(head, head + 1, (size_t)--head_len);
            while (head_len > 0 && memcmp(head, magic, (size_t)(head_len < 4 ? head_len : 4)) != 0) memmove(head, head + 1, (size_t)--head_len);
            continue;
        }
        frames_total++;
        head_len = 0;
        payload_left = len;
        payload_records = (kind & 0xffff) == 0x10;
        if (payload_records) frame_at = rlen;
    }
    if (!log_looking && passes) raw_new(all, (int)all_n, frames);
    pthread_mutex_unlock(&lock);
}

static int log_fd = -1;
/* The main loop reads the log only after the start (its own thread) finishes. */
static volatile int log_ready = 0;

static void drain_log(void) {
    if (log_fd < 0) return;
    uint8_t buf[65536];
    for (int round = 0; round < 16; round++) {
        ssize_t got = read(log_fd, buf, sizeof buf);
        if (got > 0) { feed(buf, got); continue; }
        if (got < 0 && (errno == EAGAIN || errno == EINTR)) return;
        if (got < 0 && errno == EIO) return; /* a pty master reads EIO until the logger opens the slave */
        return;
    }
}

/* ── The logger (emdlogger) and the pseudo terminal ───────────────────── */

static int emd = -1;
static int pty_ready = 0;

static int emd_connect(void) {
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    struct sockaddr_un a;
    memset(&a, 0, sizeof a);
    a.sun_family = AF_UNIX;
    size_t n = strlen(EMD_SOCKET);
    memcpy(a.sun_path + 1, EMD_SOCKET, n);
    if (connect(fd, (struct sockaddr *)&a, (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + n)) < 0) {
        close(fd);
        return -1;
    }
    return fd;
}

/* Sends one command to the logger; its result (what follows "<command>,") goes into [result]. -1: no answer. */
static int emd_command(const char *command, int timeout_ms, char *result, size_t result_size) {
    if (result_size) result[0] = 0;
    if (emd < 0) return -1;
    /* A late answer to the previous command is not this one's. */
    char late[128];
    struct pollfd pl = {emd, POLLIN, 0};
    while (poll(&pl, 1, 0) > 0 && (pl.revents & POLLIN) && read(emd, late, sizeof late) > 0) {}
    int64_t asked = mono_ms();
    size_t n = strlen(command) + 1;
    if (write(emd, command, n) != (ssize_t)n) return -1;
    char reply[128];
    int got = 0;
    size_t cl = strlen(command);
    int64_t until = asked + timeout_ms, heard = 0;
    while (got < (int)sizeof reply - 1) {
        int64_t now = mono_ms();
        int left = (int)(until - now);
        if (left <= 0 || aborted()) break;
        if (got > 0 && now - heard >= EMD_QUIET_MS) {
            /* Some loggers end an answer with a NUL, an older one (a Helio's on Android 8) writes it bare, in one
             * piece: waiting for the NUL made every command take its full timeout. An answer naming another command
             * is not this one's. */
            if ((size_t)got > cl + 1 && strncmp(reply, command, cl) == 0 && reply[cl] == ',') break;
            got = 0;
        }
        int wait = got > 0 ? (int)(heard + EMD_QUIET_MS - now) : 200;
        struct pollfd pf[2] = {{emd, POLLIN, 0}, {log_fd, POLLIN, 0}};
        int ready = poll(pf, log_fd >= 0 ? 2 : 1, left < wait ? left : wait);
        if (ready < 0 && errno == EINTR) continue;
        if (ready < 0) break;
        if (ready == 0) continue;
        if (log_fd >= 0 && (pf[1].revents & POLLIN)) drain_log();
        if (!(pf[0].revents & POLLIN)) continue;
        ssize_t r = read(emd, reply + got, sizeof reply - 1 - got);
        if (r <= 0) break;
        got += (int)r;
        heard = mono_ms();
        if (memchr(reply, 0, got)) break;
    }
    reply[got] = 0;
    pthread_mutex_lock(&lock);
    if (emd_count < MAX_EMD) {
        snprintf(emd_log[emd_count].cmd, sizeof emd_log[0].cmd, "%s", command);
        snprintf(emd_log[emd_count].reply, sizeof emd_log[0].reply, "%.90s (%lld ms)", got ? reply : "(no answer)", (long long)(mono_ms() - asked));
        emd_count++;
    }
    pthread_mutex_unlock(&lock);
    if (got == 0) return -1;
    if (strncmp(reply, command, cl) == 0 && reply[cl] == ',') {
        if (result_size) snprintf(result, result_size, "%s", reply + cl + 1);
        return 1;
    }
    return 0;
}

/* The logger's SELinux domain may open the terminal's slave and follow the symlink to it. */
static void allow_logger(const char *slave) {
    /* The terminal's own type (devpts, unless the root domain's terminals have one of theirs). */
    char label[128] = "", type[64] = "devpts";
    ssize_t ln = getxattr(slave, "security.selinux", label, sizeof label - 1);
    if (ln > 0) {
        label[ln] = 0;
        char *a = strchr(label, ':');
        a = a ? strchr(a + 1, ':') : NULL;
        char *b = a ? strchr(a + 1, ':') : NULL;
        if (a && b && b - a - 1 < (int)sizeof type) { memcpy(type, a + 1, (size_t)(b - a - 1)); type[b - a - 1] = 0; }
        for (unsigned i = 0; type[i]; i++) if (!((type[i] >= 'a' && type[i] <= 'z') || (type[i] >= '0' && type[i] <= '9') || type[i] == '_')) { snprintf(type, sizeof type, "devpts"); break; }
    }
    DIR *proc = opendir("/proc");
    if (!proc) return;
    char domain[96] = "";
    struct dirent *e;
    while ((e = readdir(proc)) && !domain[0]) {
        if (e->d_name[0] < '0' || e->d_name[0] > '9') continue;
        char path[64], line[256];
        snprintf(path, sizeof path, "/proc/%s/cmdline", e->d_name);
        int fd = open(path, O_RDONLY | O_CLOEXEC);
        if (fd < 0) continue;
        ssize_t n = read(fd, line, sizeof line - 1);
        close(fd);
        if (n <= 0) continue;
        line[n] = 0;
        if (!strstr(line, "emdlogger")) continue;
        snprintf(path, sizeof path, "/proc/%s/attr/current", e->d_name);
        fd = open(path, O_RDONLY | O_CLOEXEC);
        if (fd < 0) continue;
        n = read(fd, line, sizeof line - 1);
        close(fd);
        if (n <= 0) continue;
        line[n] = 0;
        /* u:r:<domain>:s0 */
        char *a = strchr(line, ':');
        a = a ? strchr(a + 1, ':') : NULL;
        char *b = a ? strchr(a + 1, ':') : NULL;
        if (a && b && b - a - 1 < (int)sizeof domain) { memcpy(domain, a + 1, (size_t)(b - a - 1)); domain[b - a - 1] = 0; }
    }
    closedir(proc);
    if (!domain[0]) return;
    for (unsigned i = 0; domain[i]; i++) if (!((domain[i] >= 'a' && domain[i] <= 'z') || (domain[i] >= '0' && domain[i] <= '9') || domain[i] == '_')) return;
    /* Magisk's tool takes the rules in one go (APatch carries a copy of it), KernelSU's one at a time. */
    char command[1536];
    snprintf(command, sizeof command,
             "a='allow %1$s %2$s chr_file { open read write ioctl getattr }'; b='allow %1$s device lnk_file { read getattr }'; "
             "for t in magiskpolicy /data/adb/magisk/magiskpolicy /data/adb/ap/bin/magiskpolicy; do "
             "$t --live \"$a\" \"$b\" >/dev/null 2>&1 && exit 0; done; "
             "for t in ksud /data/adb/ksud /data/adb/ksu/bin/ksud; do "
             "$t sepolicy patch \"$a\" >/dev/null 2>&1 && { $t sepolicy patch \"$b\" >/dev/null 2>&1; exit 0; }; done; exit 1",
             domain, type);
    /* Without a tool to add them, the logger may already be allowed. */
    note(system(command) == 0 ? "%s: SELinux rules added" : "%s: no SELinux rules added", domain, 0, 0);
}

/* Restores the port: the symlink goes, the port comes back from its backup. */
static void put_port_back(void) {
    struct stat st;
    if (access(GS_BACKUP, F_OK) != 0) return;
    if (lstat(GS_PORT, &st) == 0) {
        if (!S_ISLNK(st.st_mode)) return; /* a real port is there again: the backup is someone else's business */
        unlink(GS_PORT);
    }
    if (rename(GS_BACKUP, GS_PORT) != 0) fprintf(stderr, "rename %s back: %s\n", GS_BACKUP, strerror(errno));
}

/* The terminal's slave end is kept open, so the logger may open and close the port freely without the terminal
 * hanging up (with no slave open, the start's first request meets a hang-up and is mistaken for a modem without an
 * agent). */
static int pty_slave = -1;

static void stop_pty(void) {
    char result[96];
    if (emd >= 0) {
        emd_command("setauto,0", STOP_MS, result, sizeof result);
        emd_command("getstatus", STOP_MS, result, sizeof result);
        emd_command("deep_pause", 2 * STOP_MS, result, sizeof result);
        close(emd);
        emd = -1;
    }
    if (pty_ready) put_port_back();
    pty_ready = 0;
    if (pty_slave >= 0) close(pty_slave);
    pty_slave = -1;
}

/* Starts the log to the port. The logger answers a number, 1 or more for a started log; if refused, it is paused and
 * asked once more. */
static int deep_start(void) {
    char result[96];
    int started = 0;
    for (int attempt = 0; attempt < 2 && !aborted(); attempt++) {
        int said = emd_command("deep_start,1", 30000, result, sizeof result);
        started = said < 0 ? -1 : said == 1 ? atoi(result) : 0;
        if (started != 0) break;
        emd_command("deep_pause", 5000, result, sizeof result);
        usleep(500000);
    }
    if (aborted()) return -1;
    if (started < 0) fail("the logger did not answer deep_start");
    else if (started == 0) fail("the logger refused deep_start");
    return started > 0 ? 0 : -1;
}

static int start_pty(void) {
    struct stat port;
    /* A backup left by an unfinished earlier run: restore the port first. */
    put_port_back();
    if (lstat(GS_PORT, &port) != 0) { fail("no " GS_PORT); return -1; }
    emd = emd_connect();
    if (emd < 0) { fail("the logger's socket @" EMD_SOCKET " cannot be reached"); return -1; }

    int master = -1, slave = -1;
    char name[64];
    if (openpty(&master, &slave, name, NULL, NULL) < 0) { fail("openpty failed"); close(emd); emd = -1; return -1; }
    struct termios t;
    if (tcgetattr(master, &t) == 0) {
        cfmakeraw(&t);
        t.c_cc[VMIN] = 1;
        t.c_cc[VTIME] = 0;
        tcsetattr(master, TCSANOW, &t);
    }
    fcntl(master, F_SETFL, fcntl(master, F_GETFL) | O_NONBLOCK);
    fcntl(master, F_SETFD, FD_CLOEXEC);
    fcntl(slave, F_SETFD, FD_CLOEXEC);
    if (chown(name, port.st_uid, port.st_gid) != 0 || chmod(name, port.st_mode & 07777) != 0) fprintf(stderr, "chown/chmod %s: %s\n", name, strerror(errno));
    if (rename(GS_PORT, GS_BACKUP) != 0) { fail("cannot move " GS_PORT " aside"); close(master); close(slave); close(emd); emd = -1; return -1; }
    if (symlink(name, GS_PORT) != 0) { fail("cannot put the terminal in place of " GS_PORT); put_port_back(); close(master); close(slave); close(emd); emd = -1; return -1; }
    pty_ready = 1;
    pty_slave = slave;
    log_fd = master;
    mode = "pty";
    allow_logger(name);

    char result[96];
    /* A logger still busy with the previous helper (it may serve one client at a time, a start taking up to half a
     * minute) answers when done; one left running by a killed helper is paused first, or it keeps writing to that
     * helper's terminal, gone with it. */
    if (emd_command("getstatus", 20000, result, sizeof result) == 1 && atoi(result) > 0) emd_command("deep_pause", 5000, result, sizeof result);
    emd_command("disable_gps_location", 3000, result, sizeof result);
    emd_command("setlogsize,1000", 3000, result, sizeof result);
    emd_command("setauto,1", 3000, result, sizeof result);
    emd_command("set_storage_path,/data", 3000, result, sizeof result);
    deep_start();
    /* Whatever it answered, ask the modem's agent: the log may flow anyway. */
    return aborted() ? -1 : 0;
}

static int wwan_stopped = 0;

/* Tells the modem how much to log via the vendor's MIPC library: message 43 the log level, 119 the flush interval in
 * ms, the value in TLV 0x100; the answer's TLV 0 is the result. 1 when the modem accepted it. On exit both go back to
 * the values of a modem nobody reads. */
#ifndef WWAN_MIPC
#define WWAN_MIPC "/dev/wwanD0MIPC0"
#endif
#define WWAN_LEVEL 2
#define WWAN_FLUSH_MS 250
#define WWAN_IDLE_LEVEL 0
#define WWAN_IDLE_FLUSH_MS 30000
#define MIPC_TIMEOUT_MS 3000
/* The library's own start has no timeout. */
#define MIPC_OPEN_MS 5000
static void *(*mipc_msg_init_)(uint32_t, uint32_t);
static int (*mipc_add_tlv_)(void *, uint32_t, uint32_t, const void *);
static void (*mipc_msg_deinit_)(void *);
static void (*mipc_timeout_)(uint32_t);
static int (*mipc_sync_)(void *, void **);
static void *(*mipc_val_)(void *, uint32_t, uint32_t *);

static int mipc_set(uint32_t type, uint32_t value, uint32_t wait_ms) {
    void *msg = mipc_msg_init_(type, 16), *said = NULL;
    if (!msg) return 0;
    mipc_add_tlv_(msg, 0x100, 4, &value);
    mipc_timeout_(wait_ms);
    int ok = 0;
    if (mipc_sync_(msg, &said) == 0 && said) {
        uint32_t *result = mipc_val_(said, 0, NULL);
        ok = result && *result == 0;
    }
    mipc_msg_deinit_(msg);
    if (said) mipc_msg_deinit_(said);
    return ok;
}

/* Why MIPC cannot be used; written before [mipc_state] says so. */
static char mipc_why[200] = "";
enum { MIPC_CLOSED, MIPC_OPENING, MIPC_OPEN };
static int mipc_state = MIPC_CLOSED;

static int mipc_load(void) {
    void *lib = dlopen("libmipc.so", RTLD_NOW | RTLD_LOCAL);
    if (!lib) {
        const char *said = dlerror();
        snprintf(mipc_why, sizeof mipc_why, "%s", said ? said : "no libmipc.so");
    }
    if (!lib) lib = dlopen("/vendor/lib64/libmipc.so", RTLD_NOW | RTLD_LOCAL);
    if (!lib) lib = dlopen("/system/lib64/libmipc.so", RTLD_NOW | RTLD_LOCAL);
    if (!lib) return 0;
    int (*init)(const char *) = (int (*)(const char *))dlsym(lib, "mipc_init");
    void (*deinit)(const char *) = (void (*)(const char *))dlsym(lib, "mipc_deinit");
    mipc_msg_init_ = (void *(*)(uint32_t, uint32_t))dlsym(lib, "mipc_msg_init");
    mipc_add_tlv_ = (int (*)(void *, uint32_t, uint32_t, const void *))dlsym(lib, "mipc_msg_add_tlv");
    mipc_msg_deinit_ = (void (*)(void *))dlsym(lib, "mipc_msg_deinit");
    mipc_timeout_ = (void (*)(uint32_t))dlsym(lib, "mipc_msg_set_timeout_once");
    mipc_sync_ = (int (*)(void *, void **))dlsym(lib, "mipc_msg_sync_timeout_with_cause");
    mipc_val_ = (void *(*)(void *, uint32_t, uint32_t *))dlsym(lib, "mipc_msg_get_val_ptr");
    if (!init || !deinit || !mipc_msg_init_ || !mipc_add_tlv_ || !mipc_msg_deinit_ || !mipc_timeout_ || !mipc_sync_ || !mipc_val_) {
        snprintf(mipc_why, sizeof mipc_why, "libmipc.so lacks a function");
        dlclose(lib);
        return 0;
    }
    deinit(WWAN_MIPC);
    int result = init(WWAN_MIPC);
    if (result != 0) {
        snprintf(mipc_why, sizeof mipc_why, "mipc_init(%s) = %d", WWAN_MIPC, result);
        dlclose(lib);
        return 0;
    }
    return 1;
}

static void *mipc_opener(void *unused) {
    (void)unused;
    int open_now = mipc_load();
    __atomic_store_n(&mipc_state, open_now ? MIPC_OPEN : MIPC_CLOSED, __ATOMIC_RELEASE);
    return NULL;
}

static int mipc_ready(void) { return __atomic_load_n(&mipc_state, __ATOMIC_ACQUIRE) == MIPC_OPEN; }

/* 1 once MIPC can be used. Opened in a thread of its own: one that never comes back holds up neither the log nor the
 * helper's exit. */
static int mipc_open(void) {
    if (mipc_ready()) return 1;
    if (__atomic_load_n(&mipc_state, __ATOMIC_ACQUIRE) == MIPC_CLOSED) {
        pthread_t opener;
        mipc_state = MIPC_OPENING;
        if (pthread_create(&opener, NULL, mipc_opener, NULL) != 0) {
            snprintf(mipc_why, sizeof mipc_why, "no thread for it");
            mipc_state = MIPC_CLOSED;
            return 0;
        }
        pthread_detach(opener);
    }
    int64_t until = mono_ms() + MIPC_OPEN_MS;
    while (__atomic_load_n(&mipc_state, __ATOMIC_ACQUIRE) == MIPC_OPENING && mono_ms() < until && !aborted()) usleep(20000);
    return mipc_ready();
}

/* The logger's hello and goodbye to the log: the marker, then a frame with the records 0x17 and 0x16. */
static const uint8_t WWAN_SYNC[4] = {0xAC, 0xDB, 0xCF, 0xE5};
static const uint8_t WWAN_HELLO[40] = {
    0xAC, 0xCA, 0xEF, 0x10, 0x18, 0, 0, 0, 0x10, 0xA0, 0, 0, 0xA4, 0x6A, 0xEF, 0x10, 0x17, 0x08, 0, 0, 0xAC, 0xDB, 0xCF, 0xE5,
    0x16, 0x10, 0, 0, 0, 0x2E, 0, 0x2E, 0, 0x02, 0, 0, 0xBD, 0xDB, 0x5E, 0,
};
static const uint8_t WWAN_BYE[40] = {
    0xAC, 0xCA, 0xEF, 0x10, 0x18, 0, 0, 0, 0x10, 0xA0, 0, 0, 0xA4, 0x6A, 0xEF, 0x10, 0x17, 0x08, 0, 0, 0xAC, 0xDB, 0xCF, 0xE5,
    0x16, 0x10, 0, 0, 0, 0x2F, 0, 0x2F, 0x01, 0, 0, 0, 0xBD, 0xDB, 0x5F, 0,
};
static int wwan_open = 0;

static int start_wwan(void) {
    start_step = "stopping " WWAN_SERVICE;
    if (service_running(WWAN_SERVICE)) { service("stop", WWAN_SERVICE); wwan_stopped = 1; usleep(500000); }
    start_step = "opening libmipc.so";
    int told = mipc_open();
    start_step = "opening " WWAN_LOG;
    log_fd = open(WWAN_LOG, O_RDWR | O_NONBLOCK | O_CLOEXEC);
    if (log_fd < 0) { fail_errno("cannot open " WWAN_LOG); return -1; }
    mode = "wwan";
    wwan_open = 1;
    start_step = "greeting the log";
    if (write(log_fd, WWAN_SYNC, sizeof WWAN_SYNC) < 0 || write(log_fd, WWAN_HELLO, sizeof WWAN_HELLO) < 0) note("%s: the hello was not taken (%d)", "wwan", errno, 0);
    usleep(500000);
    start_step = "setting the log level";
    if (told) {
        int level = mipc_set(43, WWAN_LEVEL, MIPC_TIMEOUT_MS), flush = mipc_set(119, WWAN_FLUSH_MS, MIPC_TIMEOUT_MS);
        note("%s: log level %d, flush %d", "wwan", level, flush);
    } else {
        note_text("MIPC", __atomic_load_n(&mipc_state, __ATOMIC_ACQUIRE) == MIPC_OPENING ? "libmipc.so did not start in time" : mipc_why);
    }
    return 0;
}

/* The modem back to logging for nobody, then the goodbye. Waits briefly: the app is not answered meanwhile. */
static void stop_wwan(void) {
    if (!wwan_open) return;
    wwan_open = 0;
    if (mipc_ready()) {
        int level = mipc_set(43, WWAN_IDLE_LEVEL, STOP_MS), flush = mipc_set(119, WWAN_IDLE_FLUSH_MS, STOP_MS);
        note("%s: given back: log level %d, flush %d", "wwan", level, flush);
    }
    if (log_fd >= 0 && (write(log_fd, WWAN_SYNC, sizeof WWAN_SYNC) < 0 || write(log_fd, WWAN_BYE, sizeof WWAN_BYE) < 0)) { /* it is being closed anyway */ }
}

/* No log device: the modem's ports there are, for a firmware that names them otherwise. */
static void note_ports(void) {
    char found[240] = "";
    DIR *dir = opendir("/dev");
    if (dir) {
        for (struct dirent *e; (e = readdir(dir)); ) {
            if (strncmp(e->d_name, "wwan", 4)) continue;
            size_t used = strlen(found);
            snprintf(found + used, sizeof found - used, "%s%s", used ? " " : "", e->d_name);
        }
        closedir(dir);
    }
    note_text("/dev/wwan*", found[0] ? found : "none");
}


/* ── The logging agent ────────────────────────────────────────────────────────────── */

static char hw_name[72] = "", sw_name[72] = "";
static int ups = -1;
static char start_note[1536] = "";
static uint8_t sequence = 0;

static void note(const char *fmt, const char *what, int a, int b) {
    char line[128];
    snprintf(line, sizeof line, fmt, what, a, b);
    pthread_mutex_lock(&lock);
    size_t used = strlen(start_note);
    snprintf(start_note + used, sizeof start_note - used, "%s%s", used ? "; " : "", line);
    pthread_mutex_unlock(&lock);
}

/* [what] and, after a colon, what the other side said (truncated; line ends and quotes kept, the JSON escapes them). */
static void note_text(const char *what, const char *text) {
    char line[360];
    snprintf(line, sizeof line, "%s: %.260s", what, text[0] ? text : "no answer");
    pthread_mutex_lock(&lock);
    size_t used = strlen(start_note);
    snprintf(start_note + used, sizeof start_note - used, "%s%s", used ? "; " : "", line);
    pthread_mutex_unlock(&lock);
}

/* Sends bytes to the modem through the logger. While the terminal's input is full the log is read meanwhile: the
 * logger cannot take our bytes while it waits to write its own (a 9.6 KB filter sent after another hangs the start
 * for good on a Helio A22). */
static int send_bytes(const uint8_t *p, size_t n) {
    int64_t until = mono_ms() + 5000;
    while (n > 0) {
        ssize_t w = write(log_fd, p, n);
        if (w < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN) {
                if (mono_ms() > until || aborted()) return -1;
                struct pollfd pf = {log_fd, POLLOUT | POLLIN, 0};
                if (poll(&pf, 1, 200) > 0 && (pf.revents & POLLIN)) drain_log();
                continue;
            }
            return -1;
        }
        p += w;
        n -= (size_t)w;
    }
    return 0;
}

/* The kind of the data frames sent. 0xA010 through the port of any modem; in the logger's filter file the one of the
 * phone's own frames: 0xA010 since MOLY.NR17, 0x10 before. */
static uint32_t frame_kind = 0xA010;

/* Request [type] with its number and [payload] as the bytes sent; their count, REQUEST_HEAD + n. */
#define REQUEST_HEAD 36
static int request_frame(uint8_t *frame, uint8_t type, uint8_t seq, const uint8_t *payload, int n) {
    int total = 12 + n;
    uint32_t w0 = 0x12u | ((uint32_t)total << 8), w1 = ((uint32_t)type << 16) | ((uint32_t)seq << 8);
    wr32le(frame, FRAME_MAGIC);
    wr32le(frame + 4, (uint32_t)total + 8);
    wr32le(frame + 8, frame_kind);
    wr32le(frame + 12, ((uint32_t)total + 8) ^ frame_kind ^ FRAME_MAGIC);
    wr32le(frame + 16, 0x817);
    wr32le(frame + 20, 0xE5CFDBACu);
    wr32le(frame + 24, w0);
    wr32le(frame + 28, w1);
    wr32le(frame + 32, w0 + w1);
    if (n) memcpy(frame + REQUEST_HEAD, payload, (size_t)n);
    return REQUEST_HEAD + n;
}

/* Request [type] with [payload]; its answer into [out]. The answer's length, or −1 when none came in [timeout_ms]. */
static int transact(uint8_t type, const uint8_t *payload, int n, int timeout_ms, uint8_t *out, int out_size) {
    uint8_t frame[2200];
    if (REQUEST_HEAD + n > (int)sizeof frame) return -1;
    uint8_t seq = sequence++;
    int size = request_frame(frame, type, seq, payload, n);
    static const uint8_t answers[8] = {0, 2, 0, 4, 0, 9, 0, 8};
    pthread_mutex_lock(&lock);
    waiting.active = 1;
    waiting.done = 0;
    waiting.seq = seq;
    waiting.expect = type < 8 ? answers[type] : 0;
    pthread_mutex_unlock(&lock);
    int got = -1;
    if (send_bytes(frame, (size_t)size) == 0) {
        int64_t until = mono_ms() + timeout_ms;
        while (!quit) {
            pthread_mutex_lock(&lock);
            int done = waiting.done;
            if (done) { got = waiting.len < out_size ? waiting.len : out_size; memcpy(out, waiting.data, (size_t)got); }
            pthread_mutex_unlock(&lock);
            if (done) break;
            int left = (int)(until - mono_ms());
            if (left <= 0) break;
            struct pollfd pf = {log_fd, POLLIN, 0};
            if (poll(&pf, 1, left < 100 ? left : 100) > 0) {
                if (pf.revents & (POLLERR | POLLHUP | POLLNVAL)) break; /* the logger let go of the terminal */
                drain_log();
            }
        }
    }
    pthread_mutex_lock(&lock);
    waiting.active = 0;
    pthread_mutex_unlock(&lock);
    return got;
}

/* A command to the modem's DHL (the hello above is one): after the marker, record 0x16 —
 * u8 0x16, u24 length (all of it), 0, the command, 0, the command again (the XOR of the two bytes before it), the
 * payload, then BD DB and the u16 sum of every byte after the record's 4-byte header. */
#define COMMAND_HEAD 32
static int command_frame(uint8_t *frame, uint8_t command, const uint8_t *payload, int n) {
    int record = 8 + n + 4;
    wr32le(frame, FRAME_MAGIC);
    wr32le(frame + 4, (uint32_t)(8 + record));
    wr32le(frame + 8, frame_kind);
    wr32le(frame + 12, (uint32_t)(8 + record) ^ frame_kind ^ FRAME_MAGIC);
    wr32le(frame + 16, 0x817);
    wr32le(frame + 20, 0xE5CFDBACu);
    uint8_t *r = frame + 24;
    wr32le(r, 0x16u | ((uint32_t)record << 8));
    r[4] = 0;
    r[5] = command;
    r[6] = 0;
    r[7] = command;
    if (n) memcpy(r + 8, payload, (size_t)n);
    uint32_t sum = 0;
    for (int i = 4; i < 8 + n; i++) sum += r[i];
    r[8 + n] = 0xBD;
    r[9 + n] = 0xDB;
    r[10 + n] = (uint8_t)sum;
    r[11 + n] = (uint8_t)(sum >> 8);
    return 24 + record;
}

static int send_dhl(uint8_t command, const uint8_t *payload, int n) {
    if (n < 0 || n > 0xFFF0) return -1;
    uint8_t *frame = malloc((size_t)(COMMAND_HEAD + n + 4));
    if (!frame) return -1;
    int rc = send_bytes(frame, (size_t)command_frame(frame, command, payload, n));
    free(frame);
    return rc;
}

/* The bytes of the hex string under [key] in [line] into [out]; their count, or −1 when there is no such string or it is
 * longer than [max] bytes. */
static int hex_after(const char *line, const char *key, uint8_t *out, int max) {
    const char *s = strstr(line, key);
    if (!s || !(s = strchr(s + strlen(key), '"'))) return -1;
    int n = 0;
    for (s++; *s && *s != '"'; s += 2) {
        int hi = s[0] >= 'a' ? s[0] - 'a' + 10 : s[0] >= 'A' ? s[0] - 'A' + 10 : s[0] - '0';
        int lo = s[1] >= 'a' ? s[1] - 'a' + 10 : s[1] >= 'A' ? s[1] - 'A' + 10 : s[1] - '0';
        if (!s[1] || hi < 0 || hi > 15 || lo < 0 || lo > 15 || n >= max) return -1;
        out[n++] = (uint8_t)(hi << 4 | lo);
    }
    return *s == '"' ? n : -1;
}

/* One message into the modem's protocol stack and its confirm out of the log ({"cmd":"nvram"}, see the top): 0 and the
 * confirm's record in [*record] (the caller frees it), or −1 with [why]. The first time in a log the NVRAM module and
 * SAP are let into it: the partial filter commands change only them ([module_filter] the command for a module, payload
 * u32 count, u16 module ids, a bit each; [sap_filter] for a SAP, u32 count, u16 SAP ids, a level byte each, 7 = with
 * the message's parameters and peer buffer). */
static int inject_wait(uint8_t command, const uint8_t *message, int n, uint16_t confirm, uint16_t module, uint8_t access,
                       int module_filter, int sap_filter, int sap, int timeout_ms, uint8_t **record, int *record_len, const char **why) {
    *record = NULL;
    *record_len = 0;
    if (!log_ready || log_fd < 0) { *why = "the modem log is not running"; return -1; }
    if (!agent) { *why = "this modem's log carries no messages back (no logging agent)"; return -1; }
    if (!nvram_filtered && module_filter > 0 && sap_filter > 0 && sap >= 0) {
        const uint8_t on_module[7] = {1, 0, 0, 0, (uint8_t)module, (uint8_t)(module >> 8), 1};
        const uint8_t on_sap[7] = {1, 0, 0, 0, (uint8_t)sap, (uint8_t)(sap >> 8), 7};
        if (send_dhl((uint8_t)module_filter, on_module, 7) != 0 || send_dhl((uint8_t)sap_filter, on_sap, 7) != 0) { *why = "the filter could not be sent"; return -1; }
        nvram_filtered = 1;
        usleep(100000);
        drain_log();
    }
    pthread_mutex_lock(&lock);
    free(prim_wait.data);
    prim_wait.data = NULL;
    prim_wait.len = 0;
    prim_wait.msg = confirm;
    prim_wait.module = module;
    prim_wait.access = access;
    prim_wait.done = 0;
    prim_wait.active = 1;
    pthread_mutex_unlock(&lock);
    int rc = -1;
    *why = "no answer from the modem";
    if (send_dhl(command, message, n) != 0) {
        *why = "the message could not be sent";
    } else {
        int64_t until = mono_ms() + timeout_ms;
        while (!quit) {
            pthread_mutex_lock(&lock);
            int done = prim_wait.done;
            if (done) { *record = prim_wait.data; *record_len = prim_wait.len; prim_wait.data = NULL; }
            pthread_mutex_unlock(&lock);
            if (done) { rc = 0; break; }
            int left = (int)(until - mono_ms());
            if (left <= 0) break;
            struct pollfd pf = {log_fd, POLLIN, 0};
            if (poll(&pf, 1, left < 100 ? left : 100) > 0) {
                if (pf.revents & (POLLERR | POLLHUP | POLLNVAL)) { *why = "the log closed"; break; }
                drain_log();
            }
        }
    }
    pthread_mutex_lock(&lock);
    prim_wait.active = 0;
    free(prim_wait.data);
    prim_wait.data = NULL;
    pthread_mutex_unlock(&lock);
    return rc;
}

/* The ID ranges in an answer to request 5. */
static int ranges_in(const uint8_t *answer_, int n, uint16_t ranges[][2], int max) {
    const uint8_t *p = answer_ + 20;
    int at = p[0] == 2 ? 2 : 1; /* format 2 has a byte more before the count */
    int count = p[at], k = 0;
    for (int i = 0; i < count && k < max && 20 + at + 2 + 4 * i + 4 <= n; i++) {
        const uint8_t *r = p + at + 2 + 4 * i;
        ranges[k][0] = (uint16_t)(r[0] | (r[1] << 8));
        ranges[k][1] = (uint16_t)(r[2] | (r[3] << 8));
        if (ranges[k][1] >= ranges[k][0]) k++;
    }
    return k;
}

/* Request 7 for one range: its bitmap with the listed IDs on ([on] counts them); the payload's length, 0 when the range
 * is too long for a frame. */
#define RANGE_BYTES 1024
static int range_request(uint8_t *ask, uint8_t kind, int start, int end, const uint16_t *ids, int count, int *on) {
    int bytes = (end - start + 8) / 8;
    if (bytes > RANGE_BYTES) return 0;
    memset(ask, 0, (size_t)(7 + bytes));
    ask[0] = 15;
    ask[2] = kind;
    ask[3] = (uint8_t)start; ask[4] = (uint8_t)(start >> 8);
    ask[5] = (uint8_t)end; ask[6] = (uint8_t)(end >> 8);
    for (int k = 0; k < count; k++) if (ids[k] >= start && ids[k] <= end) { ask[7 + (ids[k] - start) / 8] |= (uint8_t)(1 << ((ids[k] - start) % 8)); (*on)++; }
    return 7 + bytes;
}

/* The filter kinds in the order they are set, with the IDs on in each: none of the trace. */
static const struct { uint8_t kind; const char *name; const uint16_t *ids; int count; } FILTER_KINDS[4] = {
    {3, "trace", NULL, 0},
    {4, "ota", OTA_IDS, (int)(sizeof OTA_IDS / sizeof OTA_IDS[0])},
    {0, "event", EVENT_IDS, (int)(sizeof EVENT_IDS / sizeof EVENT_IDS[0])},
    {1, "record", RECORD_IDS, (int)(sizeof RECORD_IDS / sizeof RECORD_IDS[0])},
};

/* The ID ranges the modem has for a filter kind (request 5). */
static int filter_ranges(uint8_t kind, uint16_t ranges[][2], int max) {
    uint8_t ask[3] = {1, kind, 0}, answer_[2048];
    for (int attempt = 0; attempt < 3; attempt++) {
        int n = transact(5, ask, 3, 500, answer_, sizeof answer_);
        if (n >= 24) return ranges_in(answer_, n, ranges, max);
    }
    return -1;
}

/* Sets a kind's IDs on as listed (all off without a list), range by range (request 7). */
static void set_filter(uint8_t kind, const char *name, const uint16_t *ids, int count) {
    uint16_t ranges[64][2];
    int n = filter_ranges(kind, ranges, 64);
    if (n < 0) { note("%s: no ranges", name, 0, 0); return; }
    int ok = 0, failed = 0, on = 0;
    for (int i = 0; i < n && !aborted(); i++) {
        uint8_t ask[8 + RANGE_BYTES], answer_[256];
        int size = range_request(ask, kind, ranges[i][0], ranges[i][1], ids, count, &on);
        if (!size) { failed++; continue; }
        int got = transact(7, ask, size, 500, answer_, sizeof answer_);
        /* Any answer counts as done (the byte after the header is not checked). */
        if (got >= 0) ok++; else failed++;
    }
    char line[64];
    snprintf(line, sizeof line, "%%s: %d ranges, %%d set, %%d unanswered, %d on", n, on);
    note(line, name, ok, failed);
}

/* A filter image from the modem's partition, sent first, as the vendor's logger sends it: [header] says it starts with
 * CD AB 54 24, version 2 (the md1_filter* images; md1_emfilter is the commands themselves). */
static void send_phone_filter_named(const char *image, int header) {
    char path[160] = "/data/local/tmp/efira-md1_filter.bin";
    char self[160];
    ssize_t l = readlink("/proc/self/exe", self, sizeof self - 1);
    if (l > 0) { self[l] = 0; char *slash = strrchr(self, '/'); if (slash) { *slash = 0; snprintf(path, sizeof path, "%s/%s.bin", self, image); } }
    void *lib = dlopen("libccci_util_sys.so", RTLD_NOW);
    if (!lib) lib = dlopen("/system/lib64/libccci_util_sys.so", RTLD_NOW);
    if (!lib) lib = dlopen("/vendor/lib64/libccci_util_sys.so", RTLD_NOW);
    if (!lib) { note("%s: no libccci_util_sys.so", "filter", 0, 0); return; }
    int (*restore)(const char *, const char *) = (int (*)(const char *, const char *))dlsym(lib, "restore_image_from_pt");
    int r = restore ? restore(image, path) : -4;
    dlclose(lib);
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) { note("%s: not restored (%d)", "filter", r, 0); return; }
    int sent = 0;
    if (header) {
        uint8_t head[8];
        if (read(fd, head, 8) != 8 || rd32le(head) != 0x2454ABCDu || rd32le(head + 4) != 2) {
            close(fd);
            note("%s: not a filter file (%d)", image, r, 0);
            return;
        }
        static const uint8_t sync[4] = {0xAC, 0xDB, 0xCF, 0xE5};
        sent = send_bytes(sync, 4) == 0 ? 4 : 0;
    }
    uint8_t chunk[1024];
    ssize_t got;
    while (!aborted() && (got = read(fd, chunk, sizeof chunk)) > 0) {
        if (send_bytes(chunk, (size_t)got) != 0) break;
        sent += (int)got;
        drain_log();
        usleep(20000);
    }
    close(fd);
    note("%s: %d bytes sent", image, sent, 0);
}

static void send_phone_filter(void) {
    send_phone_filter_named(filter_name, 1);
    if (em_filter) send_phone_filter_named("md1_emfilter", 0);
}

/* No agent answered (an older modem: a Helio A22's LR12A writes the classic trace, which needs the firmware's trace
 * database to read): the first LEGACY_BYTES or LEGACY_MS of the log are kept for the archive, then the logger pauses. */
#define LEGACY_BYTES (4 << 20)
#define LEGACY_MS 30000
static volatile int legacy = 0;
static int64_t legacy_since = 0;

/* Whether the agent answered: 1; 0 when it did not (no agent, or no log at all). */
static int handshake(void) {
    send_phone_filter();
    uint8_t answer_[512];
    int known = 0;
    for (int attempt = 0; attempt < 3 && !known && !aborted(); attempt++) {
        int n = transact(1, NULL, 0, 1000, answer_, sizeof answer_);
        if (n < 0x96) continue;
        pthread_mutex_lock(&lock);
        memcpy(hw_name, answer_ + 20, 64); hw_name[64] = 0;
        memcpy(sw_name, answer_ + 84, 64); sw_name[64] = 0;
        ups = (answer_[148] << 8) | answer_[149];
        pthread_mutex_unlock(&lock);
        known = 1;
    }
    if (!known) {
        if (!aborted()) note("%s: no answer (%d KB of the log, %d frames)", "version", (int)(total >> 10), (int)frames_total);
        return 0;
    }
    for (int i = 0; i < 4; i++) set_filter(FILTER_KINDS[i].kind, FILTER_KINDS[i].name, FILTER_KINDS[i].ids, FILTER_KINDS[i].count);
    uint8_t zero = 0;
    if (!aborted() && transact(3, &zero, 1, 500, answer_, sizeof answer_) < 0) note("%s: no answer", "flush", 0, 0);
    return 1;
}

/* A modem without the agent: the classic trace, read via its own layout (or its start kept for the archive). */
static void classic_trace(void) {
    note("%s", "no agent, the classic trace", 0, 0);
    if (load_layout() == 0) {
        /* The protocol stack only (the L1 trace is most of the bytes and none of what is read) and the engineering
         * messages, both from the modem's own filters. */
        send_phone_filter_named("md1_filter_PLS_PS_ONLY", 1);
        send_phone_filter_named("md1_emfilter", 0);
        pthread_mutex_lock(&lock);
        classic = 1;
        pthread_mutex_unlock(&lock);
        note("%s: %d OTA kinds, %d engineering messages", "layout", ota_kind_count, em_id_count);
    } else {
        legacy_since = mono_ms();
        legacy = 1;
    }
}

/* Whether the modem is 5G: a Dimensity, whose physical layer and 5G signalling come through the logging agent
 * (md_monitor's engineering messages the app knows are LTE's). Decided by the first protocol stack's RAT list
 * ("N/Lf/Lt/W/G"), else the modem's version ("MOLY.NR17…"). A Pixel's is always 5G and named otherwise ("a900a-…"). */
static int nr_modem(void) {
#ifdef NR_MODEM
    return NR_MODEM;
#endif
    if (tensor()) return 1;
    char v[PROP_VALUE_MAX] = "";
    __system_property_get("ro.vendor.mtk_protocol1_rat_config", v);
    for (const char *t = v; *t; ) {
        size_t n = strcspn(t, "/");
        if (n == 1 && t[0] == 'N') return 1;
        t += n + (t[n] == '/');
    }
    __system_property_get("gsm.version.baseband", v);
    return strstr(v, "MOLY.NR") != NULL;
}

static int lock_fd = -1;

/* One helper at a time: a stopping one restores the port and pauses the logger, which takes seconds; the next one's
 * log waits for it (a start meanwhile would have its terminal swapped back under it), while the app is answered
 * throughout. */
static void wait_previous(void) {
    if (lock_fd < 0 || flock(lock_fd, LOCK_EX | LOCK_NB) == 0) return;
    note("%s", "waiting for the helper before this one", 0, 0);
    int64_t until = mono_ms() + PREVIOUS_MS;
    while (!quit && mono_ms() < until) {
        usleep(100000);
        if (flock(lock_fd, LOCK_EX | LOCK_NB) == 0) return;
    }
    if (!quit) note("%s", "the helper before this one has not left", 0, 0);
}

static void close_log(void) {
    stop_pty();
    stop_wwan();
    if (log_fd >= 0) close(log_fd);
    log_fd = -1;
    if (wwan_stopped) { service("start", WWAN_SERVICE); wwan_stopped = 0; }
}

/* Starts the log and tells the agent what to send, in a thread of its own: the logger takes up to half a minute. */
static void *start_log(void *unused) {
    (void)unused;
    start_step = "waiting for the helper before this one";
    wait_previous();
    if (quit) { log_ready = 1; return NULL; }
    /* A Helio's own monitor first; for a 5G modem the log first, the monitor only where no agent answers. */
    int nr = nr_modem();
    if (!nr) {
        start_step = "asking " MDM_SERVICE;
        if (start_md_monitor() == 0) { start_einfo(); log_ready = 1; return NULL; }
        note("%s: unavailable, using the modem log", "md_monitor", 0, 0);
    }
    if (!aborted()) {
        if (access(WWAN_LOG, F_OK) == 0) start_wwan();
        else if (service_running(EMD_SERVICE) || access(GS_PORT, F_OK) == 0 || access(GS_BACKUP, F_OK) == 0) {
            start_step = "starting the logger " EMD_SERVICE;
            start_pty();
        } else {
            fail("no modem log on this phone (neither " WWAN_LOG " nor the logger " EMD_SERVICE ")");
            note_ports();
        }
    }
    if (log_fd >= 0 && !aborted()) {
        start_step = "asking the modem's agent";
        int answered = handshake();
        if (!answered && total == 0 && emd >= 0 && !aborted()) {
            /* Not a byte of log: pause the logger and start it once more (it considered the start done already). */
            char result[96];
            emd_command("deep_pause", 5000, result, sizeof result);
            if (deep_start() == 0 && !aborted()) answered = handshake();
        }
        if (answered) {
            agent = 1;
            /* The log is read from now on; the layout only says which modules are SIM 2's (and goes to the archive). */
            log_ready = 1;
            if (!aborted() && load_layout() != 0) note("%s: not restored", "layout", 0, 0);
            return NULL;
        }
        if (!aborted()) {
            start_step = "no agent: another way to read";
            if (nr && start_md_monitor() == 0) { close_log(); mode = "monitor"; start_einfo(); }
            else if (!aborted()) classic_trace();
        }
    } else if (nr && !aborted()) {
        start_step = "asking " MDM_SERVICE;
        if (start_md_monitor() == 0) start_einfo();
    }
    log_ready = 1;
    return NULL;
}

/* ── The AT channel ──────────────────────────────────────────────────── */

static int atci_started = 0;

static void find_at(void) {
    if (tensor() && access(RIL_ATCI, F_OK) == 0) {
        snprintf(at_path, sizeof at_path, "%s", RIL_ATCI);
    } else if (access(ATCI_SOCKET, F_OK) == 0) {
        if (!service_running(ATCI_SERVICE)) { service("start", ATCI_SERVICE); atci_started = 1; usleep(300000); }
        snprintf(at_path, sizeof at_path, "%s", ATCI_SOCKET);
    } else if (access("/dev/radio/pttynwcmd", F_OK) == 0) {
        snprintf(at_path, sizeof at_path, "%s", "/dev/radio/pttynwcmd");
    } else if (access("/dev/ttyC0", F_OK) == 0) {
        snprintf(at_path, sizeof at_path, "%s", "/dev/ttyC0");
    } else if (access(RIL_ATCI, F_OK) == 0) {
        snprintf(at_path, sizeof at_path, "%s", RIL_ATCI);
    }
}

static int at_open(void) {
    if (!strcmp(at_path, ATCI_SOCKET) || !strcmp(at_path, RIL_ATCI)) {
        int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
        if (fd < 0) return -1;
        struct sockaddr_un a;
        memset(&a, 0, sizeof a);
        a.sun_family = AF_UNIX;
        snprintf(a.sun_path, sizeof a.sun_path, "%s", at_path);
        if (connect(fd, (struct sockaddr *)&a, sizeof a) < 0) { close(fd); return -1; }
        return fd;
    }
    int fd = open(at_path, O_RDWR | O_NOCTTY | O_NONBLOCK | O_CLOEXEC);
    if (fd < 0) return -1;
    struct termios t;
    if (tcgetattr(fd, &t) == 0) { cfmakeraw(&t); tcsetattr(fd, TCSANOW, &t); }
    return fd;
}

/* Whether [line] (one line of the answer) is the command's final result. */
static int final_line(const char *line) {
    return !strcmp(line, "OK") || !strcmp(line, "ERROR") || !strncmp(line, "+CME ERROR", 10) || !strncmp(line, "+CMS ERROR", 10) ||
           !strcmp(line, "NO CARRIER") || !strcmp(line, "COMMAND NOT SUPPORT");
}

/* The command's answer into [reply] (lines joined by \n), its final line into [final]. 0 when it came. */
static int at_command_locked(const char *command, char *reply, size_t reply_size, char *final, size_t final_size, char *why, size_t why_size);

/* One command at a time on the channel: the app's and the helper's own (EINFO, from the start thread). */
static pthread_mutex_t at_lock = PTHREAD_MUTEX_INITIALIZER;

/* ── The other SIM ──
 * A modem's AT channel speaks for one protocol stack (the first: the phone's main SIM) until switched: `AT+ESUO=5` to
 * the second stack, `=4` back to the first. The channel is switched only
 * when a command targets another stack, under the channel's lock, so the
 * helper's own commands (EINFO, first stack) switch it back themselves; the app ends its commands for the other SIM
 * with one for the first. Not around every command: on a Helio A22, switching back and forth per command leaves a
 * command unanswered for 7 s and loses a cell lock release. The RIL's sockets take the SIM from a property instead
 * (ril_turn_locked). A helper stopped while switched leaves the channel so: the first command of each start
 * checks. */
#define AT_HOME 4
#define AT_TURN_MS 3000
static int at_stack = -1; /* the stack the channel is on (0 the first); -1: not checked yet */
static int at_wait_ms = 0; /* how long this command's answer is waited for; 0: AT_TIMEOUT_MS */

static int at_turnable(void) { return at_path[0] && strcmp(at_path, ATCI_SOCKET) && strcmp(at_path, RIL_ATCI); }

/* The slot (from 0) of the phone's main SIM, the first protocol stack's. */
static int main_slot(void) {
    char v[PROP_VALUE_MAX] = "";
    if (__system_property_get("persist.vendor.radio.simswitch", v) <= 0) __system_property_get("persist.radio.simswitch", v);
    return atoi(v) == 2 ? 1 : 0;
}

/* The slot the RIL's sockets speak for now. */
static int ril_slot(void) {
    char v[PROP_VALUE_MAX] = "";
    __system_property_get(RIL_ATCI_SIM, v);
    return atoi(v);
}

static int ril_slots = 0; /* 1: the RIL was seen to answer for the slot it is told, -1: not to */
static int ril_moved = 0; /* the property was changed here */

static int ril_tell(int slot) {
    char v[8];
    snprintf(v, sizeof v, "%d", slot);
    if (ril_slot() == slot) return 0;
    if (__system_property_set(RIL_ATCI_SIM, v)) return -1;
    ril_moved = 1;
    for (int i = 0; i < 20 && ril_slot() != slot; i++) usleep(10000);
    return ril_slot() == slot ? 0 : -1;
}

/* The subscriber number the RIL's socket gives for [slot]; empty without one. Compared only, never passed on. */
static int ril_imsi(int slot, char *out, size_t size) {
    char final[64], why[160];
    if (ril_tell(slot)) return -1;
    at_wait_ms = AT_TURN_MS;
    int r = at_command_locked("AT+CIMI", out, size, final, sizeof final, why, sizeof why);
    at_wait_ms = 0;
    if (r) return -1;
    if (strcmp(final, "OK")) out[0] = 0;
    return 0;
}

/* Points the RIL's sockets at the SIM of [stack]: its slot goes into a property. Before the first change the two slots
 * are seen to answer for two SIMs; a RIL that ignores the property would take one SIM's commands for the other's. */
static int ril_turn_locked(int stack, char *why, size_t why_size) {
    int slot = stack == 0 ? main_slot() : 1 - main_slot(), was = ril_slot();
    if (stack > 1) { snprintf(why, why_size, "the RIL's socket speaks for two SIMs"); return -1; }
    if (was == slot) return 0;
    if (ril_slots == 0) {
        char first[64], second[64];
        int r = ril_imsi(0, first, sizeof first) || ril_imsi(1, second, sizeof second);
        if (!r) ril_slots = strcmp(first, second) ? 1 : -1;
        ril_tell(was);
        if (r) { snprintf(why, why_size, "the RIL's socket did not say which SIM it speaks for"); return -1; }
    }
    if (ril_slots < 0) { snprintf(why, why_size, "%s speaks for one SIM only", at_path); return -1; }
    if (ril_tell(slot)) { snprintf(why, why_size, "%s could not be set", RIL_ATCI_SIM); return -1; }
    return 0;
}

/* Switches the channel to [stack]. 0 when it is there (or cannot switch and [stack] is the first). Under [at_lock]. */
static int at_turn_locked(int stack, char *why, size_t why_size) {
    if (!at_path[0]) {
        if (stack == 0) return 0;
        snprintf(why, why_size, "no AT channel on this phone");
        return -1;
    }
    if (!at_turnable()) return ril_turn_locked(stack, why, why_size);
    char reply[256], final[64], turn[32];
    if (at_stack < 0) {
        /* At start: wherever an earlier helper left the channel; a modem without the command has one stack only. */
        at_wait_ms = AT_TURN_MS;
        int r = at_command_locked("AT+ESUO?", reply, sizeof reply, final, sizeof final, why, why_size);
        at_wait_ms = 0;
        if (r) return stack == 0 ? 0 : -1;
        const char *said = strcmp(final, "OK") ? NULL : strstr(reply, "+ESUO:");
        if (!said) {
            if (stack == 0) { at_stack = 0; return 0; }
            snprintf(why, why_size, "this modem's AT channel is not turned to another SIM (AT+ESUO?: %s)", final);
            return -1;
        }
        at_stack = atoi(said + 6) - AT_HOME;
        if (at_stack != 0) note("%s: the AT channel was found on stack %d (asked for %d)", "ESUO", at_stack + 1, stack + 1);
    }
    if (at_stack == stack) return 0;
    snprintf(turn, sizeof turn, "AT+ESUO=%d", AT_HOME + stack);
    at_wait_ms = AT_TURN_MS;
    int r = at_command_locked(turn, reply, sizeof reply, final, sizeof final, why, why_size);
    at_wait_ms = 0;
    if (r) { at_stack = -1; return -1; } /* no answer: the channel's stack is unknown now */
    if (strcmp(final, "OK")) {
        snprintf(why, why_size, "the modem did not turn its AT channel to SIM stack %d: %s", stack + 1, final);
        return -1;
    }
    at_stack = stack;
    return 0;
}

/* Runs [command] on protocol stack [stack]: 0 the first (the helper's and the main SIM's commands), 1 the second… */
static int at_command_on(int stack, const char *command, char *reply, size_t reply_size, char *final, size_t final_size, char *why, size_t why_size) {
    reply[0] = 0;
    final[0] = 0;
    pthread_mutex_lock(&at_lock);
    int r = at_turn_locked(stack, why, why_size);
    /* A failed switch keeps a first-stack command of the helper's own from going out at all: none is better than one
     * on the other SIM's side. */
    if (r == 0) r = at_command_locked(command, reply, reply_size, final, final_size, why, why_size);
    pthread_mutex_unlock(&at_lock);
    return r;
}

static int at_command(const char *command, char *reply, size_t reply_size, char *final, size_t final_size, char *why, size_t why_size) {
    return at_command_on(0, command, reply, reply_size, final, final_size, why, why_size);
}


static int at_command_locked(const char *command, char *reply, size_t reply_size, char *final, size_t final_size, char *why, size_t why_size) {
    reply[0] = 0;
    final[0] = 0;
    if (!at_path[0]) { snprintf(why, why_size, "no AT channel on this phone"); return -1; }
    int fd = at_open();
    if (fd < 0) { snprintf(why, why_size, "%s: %s", at_path, strerror(errno)); return -1; }
    /* Anything the channel said before (unsolicited lines) is not this command's. */
    char junk[512];
    struct pollfd pj = {fd, POLLIN, 0};
    while (poll(&pj, 1, 30) > 0 && read(fd, junk, sizeof junk) > 0) {}
    char out[600];
    /* The RIL's socket gets the command's length first; both go out together. */
    int head = strcmp(at_path, RIL_ATCI) ? 0 : 4;
    int n = snprintf(out + head, sizeof out - 4, "%s\r", command);
    if (head) { out[0] = out[1] = 0; out[2] = (char)(n >> 8); out[3] = (char)n; }
    if (n <= 0 || n >= (int)sizeof out - 4 || write(fd, out, (size_t)(head + n)) != head + n) { close(fd); snprintf(why, why_size, "write to %s failed", at_path); return -1; }
    char line[1024];
    int line_len = 0;
    size_t used = 0;
    int64_t until = mono_ms() + (stopping ? STOP_MS : at_wait_ms ? at_wait_ms : AT_TIMEOUT_MS);
    int done = 0;
    while (!done) {
        int left = (int)(until - mono_ms());
        if (left <= 0 || aborted()) break;
        struct pollfd pa = {fd, POLLIN, 0};
        int ready = poll(&pa, 1, left < 200 ? left : 200);
        if (ready < 0 && errno == EINTR) continue;
        if (ready < 0) break;
        char buf[512];
        ssize_t got = pa.revents & (POLLIN | POLLHUP) ? read(fd, buf, sizeof buf) : -1;
        if (head && got <= 0 && line_len > 0) {
            /* The RIL's socket writes bare text: a result with no line end after it, and nothing more comes. */
            line[line_len] = 0;
            if (final_line(line)) { snprintf(final, final_size, "%s", line); done = 1; break; }
        }
        if (!(pa.revents & (POLLIN | POLLHUP))) continue;
        if (got <= 0) { if (got < 0 && errno == EAGAIN) continue; break; }
        for (ssize_t i = 0; i < got && !done; i++) {
            char c = buf[i];
            if (c == 0) continue; /* the RIL's socket may end its strings with one */
            if (c == '\r' || c == '\n') {
                if (line_len == 0) continue;
                line[line_len] = 0;
                line_len = 0;
                if (!strcmp(line, command)) continue; /* the channel's echo */
                if (final_line(line)) { snprintf(final, final_size, "%s", line); done = 1; break; }
                size_t l = strlen(line);
                if (used + l + 2 < reply_size) {
                    if (used) reply[used++] = '\n';
                    memcpy(reply + used, line, l);
                    used += l;
                    reply[used] = 0;
                }
            } else if (line_len < (int)sizeof line - 1) {
                line[line_len++] = c;
            }
        }
    }
    close(fd);
    if (!done) { snprintf(why, why_size, "no final answer from %s in %d s", at_path, (at_wait_ms ? at_wait_ms : AT_TIMEOUT_MS) / 1000); return -1; }
    return 0;
}

/* ── EINFO: the L1 md_monitor leaves out, through the RIL's log (see EINFO_NAMES) ─────────────────── */

static int einfo_flag = -1, einfo_was = -1;
static int einfo_on[EINFO_COUNT];
static pid_t einfo_logcat = -1;
static volatile int einfo_fd = -1;
static char einfo_line[4096];
static int einfo_len = 0;
static int64_t einfo_total = 0;

/* Messages switched on. A handover can leave some stuck: on a Helio A22, after one under load only the EL1 status
 * keeps coming while PUSCH, CIQ and the uplink rate stop for good, and `,0` again changes nothing (the modem keeps
 * counting them on); switched off (`,1`) and on again half a second later, they come back at once. */
static int64_t einfo_seen[EINFO_COUNT], einfo_kicked[EINFO_COUNT];

/* The PUSCH report is the heaviest (1.3 KB per message, 2.5 KB of hex in rild's URC) and comes up to 9 times a second
 * on a Helio A22 with only background uplink (30–47 kbit/s): about 23 KB/s through the RIL's mux, whose 4 KB buffer
 * overflows during re-attaches (`Internal re-assembly buffer partly flushed`; lost bytes, AT answers among them, end
 * in a modem reset). So it is on only while the uplink rate (its own message) shows real traffic, and off again after
 * EINFO_PUSCH_QUIET_MS of quiet. */
#define EINFO_UL_BUSY_BPS 256000
#define EINFO_PUSCH_QUIET_MS 5000
static int einfo_pusch = -1, einfo_ul = -1;
static int64_t einfo_ul_busy = 0;

static int einfo_set(int k, int off) {
    char reply[256], final[64], why[160], command[64];
    snprintf(command, sizeof command, "AT+EINFO=%d,%d,%d", einfo_flag, einfo_types[k], off);
    return !at_command(command, reply, sizeof reply, final, sizeof final, why, sizeof why) && !strcmp(final, "OK");
}

static int einfo_arm(void) {
    int on = 0;
    int64_t now = mono_ms();
    for (int k = 0; k < EINFO_COUNT; k++) {
        if (!strcmp(EINFO_NAMES[k], "MSG_ID_EM_EL1_STATUS_PUSCH_RPT_IND")) einfo_pusch = k;
        if (!strcmp(EINFO_NAMES[k], "MSG_ID_EM_EL1_STATUS_UL_TPUT_IND")) einfo_ul = k;
    }
    for (int k = 0; k < EINFO_COUNT; k++) {
        if (einfo_types[k] <= 0 || k == einfo_pusch) continue;
        int ok = einfo_set(k, 0);
        einfo_on[k] |= ok;
        on += ok;
        einfo_seen[k] = einfo_kicked[k] = now;
    }
    return on;
}

#define EINFO_SILENT_MS 6000
#define EINFO_KICK_MS 10000
static volatile int einfo_running = 0;

/* A message silent for EINFO_SILENT_MS while the EL1 status keeps coming (radio on, SIM measured) is switched off and
 * on, at most every EINFO_KICK_MS; the status itself when it is silent. In idle the CIQ and uplink rate come every
 * second on a Helio A22, the PUSCH report whenever anything goes up. */
static void *einfo_watch(void *unused) {
    (void)unused;
    while (einfo_running) {
        usleep(1000000);
        int64_t now = mono_ms();
        pthread_mutex_lock(&lock);
        int64_t status = einfo_types[0] > 0 ? einfo_seen[0] : 0;
        int64_t busy = einfo_ul_busy;
        pthread_mutex_unlock(&lock);
        /* The PUSCH report while something goes up (see EINFO_UL_BUSY_BPS). */
        if (einfo_pusch >= 0 && einfo_types[einfo_pusch] > 0) {
            int want = busy && now - busy < EINFO_PUSCH_QUIET_MS;
            if (want && !einfo_on[einfo_pusch] && einfo_set(einfo_pusch, 0)) {
                einfo_on[einfo_pusch] = 1;
                pthread_mutex_lock(&lock);
                einfo_seen[einfo_pusch] = now;
                pthread_mutex_unlock(&lock);
                einfo_kicked[einfo_pusch] = now;
            } else if (!want && einfo_on[einfo_pusch] && einfo_set(einfo_pusch, 1)) {
                einfo_on[einfo_pusch] = 0;
            }
        }
        for (int k = 0; k < EINFO_COUNT && einfo_running; k++) {
            if (einfo_types[k] <= 0 || !einfo_on[k]) continue;
            pthread_mutex_lock(&lock);
            int64_t seen = einfo_seen[k];
            pthread_mutex_unlock(&lock);
            int alive = k == 0 || now - status < 3000;
            if (!alive || now - seen < EINFO_SILENT_MS || now - einfo_kicked[k] < EINFO_KICK_MS) continue;
            einfo_kicked[k] = now;
            einfo_set(k, 1);
            /* Switched on right after off, it stays off on a Helio A22 (the modem applies the off a moment later): so
             * on again after a pause, like two manual commands. */
            usleep(500000);
            einfo_set(k, 0);
        }
    }
    return NULL;
}

/* Requests SIM 1's EL1 status, PUSCH and uplink rate via rild (the helper's AT channel is SIM 1's) and follows rild's
 * log of them; a message that stops is restarted (einfo_watch). Only where md_monitor runs: it shows which SIM the L1
 * omits. */
static pthread_t einfo_thread;

/* Follows rild's log from its last line on, in a child; -1 when it could not start. */
static int einfo_follow(void) {
    int fds[2];
    if (pipe(fds)) return -1;
    pid_t pid = fork();
    if (pid == 0) {
        dup2(fds[1], 1);
        int null = open("/dev/null", O_WRONLY);
        if (null >= 0) dup2(null, 2);
        close(fds[0]);
        execl("/system/bin/logcat", "logcat", "-b", "radio", "-v", "raw", "-s", "AT:I", "-T", "1", (char *)NULL);
        _exit(127);
    }
    close(fds[1]);
    if (pid < 0) { close(fds[0]); return -1; }
    fcntl(fds[0], F_SETFL, fcntl(fds[0], F_GETFL) | O_NONBLOCK | O_CLOEXEC);
    einfo_logcat = pid;
    einfo_len = 0;
    einfo_fd = fds[0];
    return 0;
}

/* The child ends when logd restarts (seen on a Helio A22 7 minutes after the phone started): reaped, and rild's log
 * followed anew after EINFO_AGAIN_MS, since the modem goes on telling the RIL. */
#define EINFO_AGAIN_MS 5000
static int64_t einfo_again = 0;
static int einfo_closes = 0;

static void einfo_closed(int64_t now) {
    if (einfo_fd >= 0) close(einfo_fd);
    einfo_fd = -1;
    if (einfo_logcat > 0) { kill(einfo_logcat, SIGKILL); waitpid(einfo_logcat, NULL, 0); }
    einfo_logcat = -1;
    einfo_again = now + EINFO_AGAIN_MS;
}

static void start_einfo(void) {
    char reply[256], final[64], why[160];
    int any = 0;
    for (int k = 0; k < EINFO_COUNT; k++) any |= einfo_types[k] > 0;
    if (!any || at_command("AT+EINFO?", reply, sizeof reply, final, sizeof final, why, sizeof why) || strcmp(final, "OK")) return;
    const char *at = strstr(reply, "+EINFO:");
    if (!at) return;
    einfo_was = (int)strtol(at + 7, NULL, 10);
    einfo_flag = einfo_was | 8; /* the engineering mode's bit: EM indications on */
    int on = einfo_arm();
    if (!on || einfo_follow()) return;
    einfo_running = 1;
    if (pthread_create(&einfo_thread, NULL, einfo_watch, NULL)) einfo_running = 0;
    note("%s: %d messages of SIM 1 through the RIL (flag %d)", "einfo", on, einfo_flag);
}

/* Switches off what was switched on, as the engineering mode does (`,1` per message; the flag reset if it lacked the bit). */
static void stop_einfo(void) {
    char reply[256], final[64], why[160], command[64];
    if (einfo_running) { einfo_running = 0; pthread_join(einfo_thread, NULL); }
    if (einfo_logcat > 0) { kill(einfo_logcat, SIGTERM); waitpid(einfo_logcat, NULL, 0); einfo_logcat = -1; }
    int fd = einfo_fd;
    einfo_fd = -1;
    if (fd >= 0) close(fd);
    for (int k = 0; k < EINFO_COUNT; k++) {
        if (!einfo_on[k]) continue;
        snprintf(command, sizeof command, "AT+EINFO=%d,%d,1", einfo_flag, einfo_types[k]);
        at_command(command, reply, sizeof reply, final, sizeof final, why, sizeof why);
        einfo_on[k] = 0;
    }
    if (einfo_was >= 0 && einfo_was != einfo_flag) {
        snprintf(command, sizeof command, "AT+EINFO=%d", einfo_was);
        at_command(command, reply, sizeof reply, final, sizeof final, why, sizeof why);
    }
}

static int hex_value(char c) {
    return c >= '0' && c <= '9' ? c - '0' : c >= 'a' && c <= 'f' ? c - 'a' + 10 : c >= 'A' && c <= 'F' ? c - 'A' + 10 : -1;
}

/* "[0] AT< +ENWINFO: 249,0101…": kept as the message itself (with a synthesized 28-byte header: the source module,
 * SIM 1's as 0 or one of SIM 2's, the id at 6, the EM index at 24), beside md_monitor's. */
static void einfo_line_in(const char *line) {
    const char *at = strstr(line, "AT< +ENWINFO: ");
    if (line[0] != '[' || !at) return;
    int slot = (int)strtol(line + 1, NULL, 10);
    char *end;
    long type = strtol(at + 14, &end, 10);
    if (*end != ',') return;
    int k;
    for (k = 0; k < EINFO_COUNT; k++) if (einfo_types[k] == type && einfo_msgs[k]) break;
    if (k == EINFO_COUNT) return;
    uint8_t message[28 + 1024];
    memset(message, 0, 28);
    uint16_t module = slot == 1 ? sim2_module : 0;
    message[0] = (uint8_t)module;
    message[1] = (uint8_t)(module >> 8);
    message[6] = (uint8_t)einfo_msgs[k];
    message[7] = (uint8_t)(einfo_msgs[k] >> 8);
    wr32le(message + 24, (uint32_t)type);
    int n = 28;
    for (const char *h = end + 1; n < (int)sizeof message; h += 2) {
        int hi = hex_value(h[0]), lo = hi >= 0 ? hex_value(h[1]) : -1;
        if (hi < 0 || lo < 0) break;
        message[n++] = (uint8_t)(hi << 4 | lo);
    }
    if (n == 28) return;
    pthread_mutex_lock(&lock);
    keep_em(einfo_msgs[k], module, message, n);
    einfo_total++;
    if (slot == 0) einfo_seen[k] = mono_ms();
    /* The uplink rate (ulTputVal, bit/s, at 32): what switches the PUSCH report on. */
    if (slot == 0 && k == einfo_ul && n >= 36 && rd32le(message + 32) >= EINFO_UL_BUSY_BPS) einfo_ul_busy = mono_ms();
    pthread_mutex_unlock(&lock);
}

static int drain_einfo(void) {
    int fd = einfo_fd;
    if (fd < 0) return -1;
    char buf[4096];
    for (;;) {
        ssize_t got = read(fd, buf, sizeof buf);
        if (got == 0) return -1;
        if (got < 0) return errno == EAGAIN || errno == EINTR ? 0 : -1;
        for (ssize_t i = 0; i < got; i++) {
            if (buf[i] == '\n') {
                einfo_line[einfo_len] = 0;
                einfo_line_in(einfo_line);
                einfo_len = 0;
            } else if (einfo_len < (int)sizeof einfo_line - 1) {
                einfo_line[einfo_len++] = buf[i];
            }
        }
    }
}

/* ── The app's requests ───────────────────────────────────────────────── */

typedef struct { char *p; size_t len, cap; } Out;

static void out_add(Out *o, const char *s, size_t n) {
    if (o->len + n + 1 > o->cap) {
        size_t cap = o->cap ? o->cap * 2 : 65536;
        while (cap < o->len + n + 1) cap *= 2;
        char *grown = realloc(o->p, cap);
        if (!grown) return;
        o->p = grown;
        o->cap = cap;
    }
    memcpy(o->p + o->len, s, n);
    o->len += n;
    o->p[o->len] = 0;
}

static void out_str(Out *o, const char *s) { out_add(o, s, strlen(s)); }

/* A JSON string, quotes included. */
static void out_json(Out *o, const char *s) {
    out_add(o, "\"", 1);
    for (; *s; s++) {
        unsigned char c = (unsigned char)*s;
        char tmp[8];
        if (c == '"' || c == '\\') { tmp[0] = '\\'; tmp[1] = (char)c; out_add(o, tmp, 2); }
        else if (c < 0x20 || c == 0x7f) { snprintf(tmp, sizeof tmp, "\\u%04x", c); out_add(o, tmp, 6); }
        /* UTF-8 passes as is (valid JSON); the modem's own names are ASCII anyway. */
        else out_add(o, (const char *)&c, 1);
    }
    out_add(o, "\"", 1);
}

static void out_ring(Out *o, int64_t from, int64_t count) {
    static const char digits[] = "0123456789abcdef";
    char chunk[1024];
    int k = 0;
    for (int64_t i = 0; i < count; i++) {
        uint8_t b = ring[(from + i) % RING_BYTES];
        chunk[k++] = digits[b >> 4];
        chunk[k++] = digits[b & 15];
        if (k == (int)sizeof chunk) { out_add(o, chunk, (size_t)k); k = 0; }
    }
    out_add(o, chunk, (size_t)k);
}

static void out_hex(Out *o, const uint8_t *p, int n) {
    static const char digits[] = "0123456789abcdef";
    char chunk[1024];
    int k = 0;
    for (int i = 0; i < n; i++) {
        chunk[k++] = digits[p[i] >> 4];
        chunk[k++] = digits[p[i] & 15];
        if (k == (int)sizeof chunk) { out_add(o, chunk, (size_t)k); k = 0; }
    }
    out_add(o, chunk, (size_t)k);
}

static int64_t number_after(const char *line, const char *key, int64_t fallback) {
    const char *s = strstr(line, key);
    if (!s) return fallback;
    s = strchr(s + strlen(key), ':');
    return s ? strtoll(s + 1, NULL, 10) : fallback;
}

/* The string value of "line" (JSON escapes \" \\ \/ undone); 0 when there is none. */
static int line_value(const char *line, char *value, size_t size) {
    const char *s = strstr(line, "\"line\"");
    if (!s) return 0;
    s = strchr(s + 6, ':');
    if (!s) return 0;
    while (*++s == ' ') {}
    if (*s != '"') return 0;
    size_t n = 0;
    for (s++; *s && *s != '"'; s++) {
        char c = *s;
        if (c == '\\' && s[1]) c = *++s;
        if (n + 1 < size) value[n++] = c;
    }
    value[n] = 0;
    return *s == '"';
}

static int write_all(int fd, const char *p, size_t n) {
    while (n > 0) {
        ssize_t w = write(fd, p, n);
        if (w < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN) { struct pollfd pf = {fd, POLLOUT, 0}; poll(&pf, 1, 1000); continue; }
            return -1;
        }
        p += w;
        n -= (size_t)w;
    }
    return 0;
}

/* Numbers in a JSON array field (e.g. "codes":[…], "em":[…]); 0 when absent. */
static int u16s_of(const char *line, const char *key, uint16_t *want, int max) {
    int wanted = 0;
    const char *p = strstr(line, key);
    if (!p) return 0;
    p += strlen(key);
    while (*p == ' ') p++;
    if (*p != ':') return 0;
    p++;
    while (*p == ' ') p++;
    if (*p != '[') return 0;
    char *end;
    for (p++; wanted < max; p = end) {
        while (*p == ' ' || *p == ',') p++;
        long v = strtol(p, &end, 10);
        if (end == p) break;
        want[wanted++] = (uint16_t)v;
    }
    return wanted;
}

/* How often the log was restarted, and the thread that starts it. */
static int restarts = 0;

/* An AT command runs aside, its answer written by its own thread (up to AT_TIMEOUT_MS), so the helper keeps serving
 * the app's other connections; a blocked one was taken for gone. The descriptor is the thread's own copy. */
typedef struct { int fd; int stack; char command[512]; } AtJob;

static void *at_job(void *arg) {
    AtJob *job = arg;
    char reply[8192], final[96], why[160];
    Out o = {0};
    if (at_command_on(job->stack, job->command, reply, sizeof reply, final, sizeof final, why, sizeof why) == 0) {
        out_str(&o, "{\"ok\":true,\"reply\":");
        out_json(&o, reply);
        out_str(&o, ",\"final\":");
        out_json(&o, final);
    } else {
        out_str(&o, "{\"ok\":false,\"reply\":");
        out_json(&o, reply);
        out_str(&o, ",\"error\":");
        out_json(&o, why);
    }
    out_str(&o, "}\n");
    if (o.p) write_all(job->fd, o.p, o.len);
    free(o.p);
    close(job->fd);
    free(job);
    return NULL;
}

/* Turns the raw stream on (1 the records, 2 every byte) or off: its ring. Under [lock]. */
static void stream_set(int level) {
    if (level == stream_level) return;
    if (!ring_on(level > 0)) level = 0;
    stream_level = level;
}

/* {"cmd":"diag","since":N[,"all":true]} and {"cmd":"diag","on":false}: see the top. */
static int write_stream(int fd, const char *line) {
    stream_asked = mono_ms();
    if (strstr(line, "\"on\":false")) {
        pthread_mutex_lock(&lock);
        stream_set(0);
        pthread_mutex_unlock(&lock);
        const char *off = "{\"ok\":true,\"level\":0}\n";
        return write_all(fd, off, strlen(off));
    }
    const char *number = strstr(line, "\"since\":");
    uint32_t since = number ? (uint32_t)strtoul(number + 8, NULL, 10) : 0;
    char head[256];
    int hn = 0, r;
    uint8_t *out = NULL;
    size_t bytes = 0;
    pthread_mutex_lock(&lock);
    stream_set(strstr(line, "\"all\":true") ? 2 : 1);
    r = stream_answer(since, stream_level, -1, head, sizeof head, &hn, &out, &bytes);
    pthread_mutex_unlock(&lock);
    if (r < 0) {
        const char *no = "{\"ok\":false,\"error\":\"no memory for the stream\"}\n";
        return write_all(fd, no, strlen(no));
    }
    r = write_all(fd, head, (size_t)hn);
    if (r == 0 && bytes) r = write_all(fd, (const char *)out, bytes);
    free(out);
    return r;
}

/* The records asked for by [line] as they stand, their ages counted to [mono], which is [wall] by the clock on the wall; with
 * the lock held. All of them without "codes" and "em". */
static void records_json(Out *o, const char *line, int64_t mono, int64_t wall, int64_t number) {
    char tmp[256];
    uint16_t want[128], em_want[32];
    int wanted = u16s_of(line, "\"codes\"", want, 128);
    int em_wanted = u16s_of(line, "\"em\"", em_want, 32);
    snprintf(tmp, sizeof tmp, "{\"ok\":true,\"now\":%lld,\"number\":%lld,\"records\":[", (long long)wall, (long long)number);
    out_str(o, tmp);
    int any = 0;
    for (int i = 0; i < rec_count; i++) {
        Rec *r = &recs[i];
        if (wanted || em_wanted) {
            int hit = 0;
            if (wanted) {
                for (int k = 0; k < wanted; k++) if (want[k] == r->code) { hit = 1; break; }
            }
            if (!hit && em_wanted && r->type == 0x13 && r->len >= 60) {
                uint32_t em = rd32le(r->data + 56);
                for (int k = 0; k < em_wanted; k++) if (em_want[k] == em) { hit = 1; break; }
            }
            if (!hit) continue;
        }
        if (by_carrier(r->code) && r->hist_next > 0) {
            /* The last few, oldest first (the newest is the one the others name too). */
            int depth = hist_of(r->code);
            int first = r->hist_next > depth ? r->hist_next - depth : 0;
            for (int h = first; h < r->hist_next; h++) {
                int k = h % depth;
                snprintf(tmp, sizeof tmp, "%s{\"c\":%u,\"t\":%u,\"n\":%u,\"age\":%lld,\"hex\":\"", any++ ? "," : "", r->code, r->type, r->count, (long long)(mono - r->hist_at[k]));
                out_str(o, tmp);
                out_hex(o, r->hist[k], r->hist_len[k]);
                out_str(o, "\"}");
            }
            continue;
        }
        snprintf(tmp, sizeof tmp, "%s{\"c\":%u,\"t\":%u,\"n\":%u,\"age\":%lld,\"hex\":\"", any++ ? "," : "", r->code, r->type, r->count, (long long)(mono - r->at));
        out_str(o, tmp);
        out_hex(o, r->data, r->len);
        out_str(o, "\"}");
    }
    out_str(o, "]}");
}

/* ── The seconds inside a flush ───────────────────────────────────────────
 * A flush file brings 2.7 s of the log at once, and a poll after it sees only their end. So while the file is read, what a
 * poll would have been answered is kept for each [past_step] ms of the log's own time, for the app's last "records" request.
 * Its last moment is the poll's own. Kept while the app asks for them ({"cmd":"past"}). */
#define PAST_MOST 32
#define PAST_ASKED_MS 15000
#define PAST_GAP_MS 8000            /* a longer silence in the log is no seconds missed */
static char *past[PAST_MOST];
static int64_t past_next = 1, past_due = 0, past_asked = 0;
static int past_step = 0;
static char past_line[8192];

/* Before a record of the moment [at] (monotonic) is taken. */
static void past_keep(int64_t at) {
    if (!past_due || at < past_due) return;
    if (!past_line[0] || mono_ms() - past_asked > PAST_ASKED_MS) { past_due = 0; return; }
    if (at - past_due > PAST_GAP_MS) past_due = at;
    for (; at >= past_due; past_due += past_step) {
        Out o = {0};
        records_json(&o, past_line, past_due, past_due + wall_ms() - mono_ms(), past_next);
        free(past[past_next % PAST_MOST]);
        past[past_next++ % PAST_MOST] = o.p;
    }
}

#ifdef __ANDROID__
static void run_told(Out *o);
#endif

static int answer(int fd, const char *line) {
    Out o = {0};
    char tmp[256];
    /* Before "raw" and the rest: command names are matched anywhere in the line. */
    if (strstr(line, "\"diag\"")) return write_stream(fd, line);
    if (strstr(line, "\"version\"")) {
        snprintf(tmp, sizeof tmp, "{\"ok\":true,\"version\":\"%s\",\"mode\":\"%s\",\"at\":", VERSION, mode);
        out_str(&o, tmp);
        out_json(&o, at_path);
        char sim[PROP_VALUE_MAX] = "";
        if (at_path[0] && !at_turnable()) __system_property_get(RIL_ATCI_SIM, sim);
        out_str(&o, ",\"atsim\":");
        out_json(&o, sim);
        out_str(&o, ",\"error\":");
        out_json(&o, error_text);
        out_str(&o, "}\n");
    } else if (strstr(line, "\"state\"")) {
        int64_t mono = mono_ms();
        pthread_mutex_lock(&lock);
        snprintf(tmp, sizeof tmp, "{\"ok\":true,\"mode\":\"%s\",\"bytes\":%lld,\"age\":%lld,\"rate\":%.0f,\"started\":%s,\"ups\":%d,\"frames\":%lld,\"bad\":%lld,\"records\":%lld,\"codes\":%d,\"hw\":",
                 mode, (long long)total, (long long)(last_data < 0 ? -1 : mono - last_data), rate, log_ready ? "true" : "false", ups,
                 (long long)frames_total, (long long)(frames_bad + file_blocks_bad), (long long)records_total, rec_count);
        out_str(&o, tmp);
        out_json(&o, hw_name);
        out_str(&o, ",\"sw\":");
        out_json(&o, sw_name);
        out_str(&o, ",\"start\":");
        out_json(&o, start_note);
        out_str(&o, ",\"step\":");
        out_json(&o, start_step);
        snprintf(tmp, sizeof tmp, ",\"classic\":%s,\"em\":%lld,\"ota\":%lld,\"einfo\":%lld,\"einfo_closes\":%d,\"agent\":%s,\"dhl\":%lld,\"dhl_odd\":%lld,\"restarts\":%d", classic ? "true" : "false",
                 (long long)em_total, (long long)(ota_next - 1), (long long)einfo_total, einfo_closes, agent ? "true" : "false", (long long)dhl_total, (long long)dhl_odd, restarts);
        out_str(&o, tmp);
#ifdef __ANDROID__
        if (follow_dir) {
            out_str(&o, ",\"filter\":");
            out_json(&o, filter_state);
            out_str(&o, ",\"filter_name\":");
            out_json(&o, filter_other);
            out_str(&o, ",\"nvram\":");
            out_json(&o, nvram_way());
            if (memory_told[0]) { out_str(&o, ",\"nvram_last\":"); out_json(&o, memory_told); }
            out_str(&o, ",\"layout\":");
            out_json(&o, layout_state);
            out_str(&o, ",\"layout_why\":");
            out_json(&o, layout_why);
            out_str(&o, follow_no_file ? ",\"no_file\":true" : ",\"no_file\":false");
            out_str(&o, follow_asking ? ",\"asks\":true" : ",\"asks\":false");
            out_str(&o, follow_closed ? ",\"closed\":true" : ",\"closed\":false");
            out_str(&o, bridge_active ? ",\"bridge\":true" : ",\"bridge\":false");
            out_str(&o, ",\"redirect\":{\"tried\":");
            out_str(&o, redirect_tried ? "true" : "false");
            out_str(&o, ",\"ok\":");
            out_str(&o, redirect_ok ? "true" : "false");
            out_str(&o, ",\"via\":");
            out_json(&o, redirect_by_app ? "app" : redirect_ok ? "socket" : "");
            snprintf(tmp, sizeof tmp, ",\"errno\":%d,\"mkdir\":%d,\"step\":", redirect_errno, redirect_mkdir_errno);
            out_str(&o, tmp);
            out_json(&o, redirect_step);
            out_str(&o, ",\"reply\":");
            out_json(&o, redirect_reply);
            out_str(&o, ",\"dir\":");
            out_json(&o, redirect_dir);
            out_str(&o, ",\"app\":{\"tried\":");
            out_str(&o, redirect_app_tried ? "true" : "false");
            out_str(&o, ",\"sent\":");
            out_str(&o, redirect_app_sent ? "true" : "false");
            out_str(&o, ",\"result\":");
            out_json(&o, redirect_app_result);
            out_str(&o, "}}");
            out_str(&o, ",\"folder\":");
            out_json(&o, follow_dir);
            out_str(&o, pls_wanted ? ",\"pls\":true" : ",\"pls\":false");
            if (pieces) {
                snprintf(tmp, sizeof tmp, ",\"pieces\":true,\"piece\":%lld%s", (long long)piece_read, pieces_left ? ",\"left\":true" : "");
                out_str(&o, tmp);
            }
            snprintf(tmp, sizeof tmp, ",\"pls_files\":%d,\"pls_told\":%d,\"pls_lag\":%lld,\"again\":%lld,\"again_records\":%lld,\"lost_ms\":%lld", pls_files, pls_told, (long long)pls_lag, (long long)again.bytes,
                     (long long)again.records, (long long)again.lost_ms);
            out_str(&o, tmp);
            out_str(&o, ",\"filter_sent\":");
            out_json(&o, pls_said_last);
            run_told(&o);
        }
#endif
        out_str(&o, ",\"types\":{");
        for (int t = 0, any = 0; t < 256; t++) if (type_counts[t]) { snprintf(tmp, sizeof tmp, "%s\"%d\":%u", any++ ? "," : "", t, type_counts[t]); out_str(&o, tmp); }
        out_str(&o, "},\"emd\":[");
        for (int i = 0; i < emd_count; i++) {
            out_str(&o, i ? ",{\"cmd\":" : "{\"cmd\":");
            out_json(&o, emd_log[i].cmd);
            out_str(&o, ",\"reply\":");
            out_json(&o, emd_log[i].reply);
            out_str(&o, "}");
        }
        pthread_mutex_unlock(&lock);
        out_str(&o, "],\"error\":");
        out_json(&o, error_text);
        out_str(&o, "}\n");
    } else if (strstr(line, "\"raw\"")) {
        int64_t since = number_after(line, "\"since\"", 0);
        int64_t max = number_after(line, "\"max\"", 65536);
        if (max <= 0 || max > (1 << 20)) max = 1 << 20;
        int64_t oldest = total > RING_BYTES ? total - RING_BYTES : 0;
        int64_t from = since < oldest ? oldest : since > total ? total : since;
        int64_t count = total - from < max ? total - from : max;
        snprintf(tmp, sizeof tmp, "{\"ok\":true,\"from\":%lld,\"next\":%lld,\"hex\":\"", (long long)from, (long long)(from + count));
        out_str(&o, tmp);
        pthread_mutex_lock(&lock);
        out_ring(&o, from, count);
        pthread_mutex_unlock(&lock);
        out_str(&o, "\"}\n");
    } else if (strstr(line, "\"cmd\":\"em\"")) {
        /* {"cmd":"em","ids":[16370,…]}: the last of each of these engineering messages, by source module. */
        uint16_t want[128];
        int wanted = u16s_of(line, "\"ids\"", want, 128);
        int64_t mono = log_now();
        snprintf(tmp, sizeof tmp, "{\"ok\":true,\"now\":%lld,\"em\":[", (long long)log_wall());
        out_str(&o, tmp);
        pthread_mutex_lock(&lock);
        int any = 0;
        for (int i = 0; i < em_count; i++) {
            EmRec *r = &ems[i];
            int hit = 0;
            for (int k = 0; k < wanted; k++) if (want[k] == r->msg) hit = 1;
            if (!hit) continue;
            snprintf(tmp, sizeof tmp, "%s{\"m\":%u,\"mod\":%u,\"age\":%lld,\"hex\":\"", any++ ? "," : "", r->msg, r->module, (long long)(mono - r->at));
            out_str(&o, tmp);
            out_hex(&o, r->data, r->len);
            out_str(&o, "\"}");
        }
        pthread_mutex_unlock(&lock);
        out_str(&o, "]}\n");
    } else if (strstr(line, "\"cmd\":\"nvram\"")) {
        uint8_t *message = malloc(NVRAM_MESSAGE_BYTES);
        int n = message ? hex_after(line, "\"hex\"", message, NVRAM_MESSAGE_BYTES) : -1;
        int64_t command = number_after(line, "\"dhl\"", -1), confirm = number_after(line, "\"cnf\"", -1);
        int64_t module = number_after(line, "\"module\"", -1), access = number_after(line, "\"access\"", -1);
        uint8_t *record = NULL;
        int record_len = 0;
        const char *why = "a malformed request";
        int r = -1;
        if (n > 0 && command > 0 && command < 256 && confirm > 0 && confirm < 65536 && module >= 0 && module < 65536 && access >= 0 && access < 256) {
            r = inject_wait((uint8_t)command, message, n, (uint16_t)confirm, (uint16_t)module, (uint8_t)access,
                            (int)number_after(line, "\"modfilter\"", -1), (int)number_after(line, "\"sapfilter\"", -1),
                            (int)number_after(line, "\"sap\"", -1), 6000, &record, &record_len, &why);
        }
        if (r == 0) {
            out_str(&o, "{\"ok\":true,\"hex\":\"");
            out_hex(&o, record, record_len);
            out_str(&o, "\"}\n");
        } else {
            out_str(&o, "{\"ok\":false,\"error\":");
            out_json(&o, why);
            out_str(&o, "}\n");
        }
        free(record);
        free(message);
    } else if (strstr(line, "\"cmd\":\"combos\"")) {
        uint16_t messages[4], traces[COMBO_TRACES];
        int message_count = u16s_of(line, "\"messages\"", messages, 4), trace_count = u16s_of(line, "\"traces\"", traces, COMBO_TRACES);
        int64_t since = number_after(line, "\"since\"", 0);
        pthread_mutex_lock(&lock);
        combo_dhl = (int)number_after(line, "\"dhl\"", -1);
        combo_module = (int)number_after(line, "\"module\"", -1);
        memcpy(combo_messages, messages, sizeof combo_messages);
        memcpy(combo_traces, traces, sizeof combo_traces);
        combo_message_count = message_count;
        combo_trace_count = combo_module >= 0 ? trace_count : 0;
        if (since >= combo_next) since = 0;   /* the app outlived the helper */
        int64_t k = since + 1 > combo_first ? since + 1 : combo_first;
        snprintf(tmp, sizeof tmp, "{\"ok\":true,\"lost\":%lld,\"msgs\":[", (long long)combo_lost);
        out_str(&o, tmp);
        for (int bytes = 0, any = 0; k < combo_next && bytes < COMBO_ANSWER; k++) {
            Combo *c = &combos[k % COMBO_RECORDS];
            snprintf(tmp, sizeof tmp, "%s{\"n\":%lld,\"t\":%lld,\"hex\":\"", any++ ? "," : "", (long long)c->n, (long long)c->at);
            out_str(&o, tmp);
            out_hex(&o, c->data, c->len);
            out_str(&o, "\"}");
            bytes += c->len;
        }
        snprintf(tmp, sizeof tmp, "],\"last\":%lld,\"more\":%s}\n", (long long)(k - 1), k < combo_next ? "true" : "false");
        pthread_mutex_unlock(&lock);
        out_str(&o, tmp);
    } else if (strstr(line, "\"cmd\":\"mddb\"")) {
        /* {"cmd":"mddb"} → {"ok":true,"path":…,"size":N,"images":"name:length,…"}: the modem's database, beside the
         * helper and readable by the app; "images" only when the partition had to be read for it. */
        char path[200] = "/data/local/tmp/efira-md1_mddb.edb", self[160], images[1536];
        ssize_t l = readlink("/proc/self/exe", self, sizeof self - 1);
        if (l > 0) { self[l] = 0; char *slash = strrchr(self, '/'); if (slash) { *slash = 0; snprintf(path, sizeof path, "%s/md1_mddb.edb", self); } }
        int r = restore_database(path, images, sizeof images);
        struct stat st;
        if (r == 0 && stat(path, &st) == 0) {
            snprintf(tmp, sizeof tmp, "{\"ok\":true,\"size\":%lld,\"path\":", (long long)st.st_size);
            out_str(&o, tmp);
            out_json(&o, path);
        } else {
            out_str(&o, "{\"ok\":false,\"error\":\"no database in the modem partition\"");
        }
        out_str(&o, ",\"images\":");
        out_json(&o, images);
        out_str(&o, "}\n");
    } else if (strstr(line, "\"cmd\":\"filter\"")) {
        /* {"cmd":"filter","name":"md1_emfilter"}: resends one of the modem's own filter images (md1_filter* carry the
         * CD AB 54 24 header, md1_emfilter is the commands themselves). */
        char image[64] = "";
        const char *at = strstr(line, "\"name\"");
        if (at && (at = strchr(at + 6, '"'))) {
            const char *end = strchr(at + 1, '"');
            if (end && end - at - 1 < (int)sizeof image) { memcpy(image, at + 1, (size_t)(end - at - 1)); image[end - at - 1] = 0; }
        }
        int valid = !strncmp(image, "md1_", 4) && !strpbrk(image, "/.");
        if (valid && log_ready && log_fd >= 0) send_phone_filter_named(image, strcmp(image, "md1_emfilter") != 0);
        out_str(&o, valid && log_ready && log_fd >= 0 ? "{\"ok\":true}\n" : "{\"ok\":false,\"error\":\"no such filter or no log\"}\n");
    } else if (strstr(line, "\"cmd\":\"emlog\"")) {
        /* {"cmd":"emlog","since":N}: the small engineering messages since N, in the order they came. */
        int64_t since = number_after(line, "\"since\"", 0);
        out_str(&o, "{\"ok\":true,\"msgs\":[");
        pthread_mutex_lock(&lock);
        int64_t first = em_next - EM_RING;
        if (since + 1 > first) first = since + 1;
        if (first < 1) first = 1;
        int any = 0;
        for (int64_t k = first; k < em_next; k++) {
            EmEvent *e = &em_ring[k % EM_RING];
            if (e->n != k) continue;
            snprintf(tmp, sizeof tmp, "%s{\"n\":%lld,\"t\":%lld,\"m\":%u,\"mod\":%u,\"hex\":\"", any++ ? "," : "", (long long)e->n, (long long)e->at, e->msg, e->module);
            out_str(&o, tmp);
            out_hex(&o, e->data, e->len);
            out_str(&o, "\"}");
        }
        snprintf(tmp, sizeof tmp, "],\"last\":%lld}\n", (long long)(em_next - 1));
        pthread_mutex_unlock(&lock);
        out_str(&o, tmp);
    } else if (strstr(line, "\"cmd\":\"ota\"")) {
        int64_t since = number_after(line, "\"since\"", 0);
        out_str(&o, "{\"ok\":true,\"msgs\":[");
        pthread_mutex_lock(&lock);
        int64_t first = ota_next - OTA_RING;
        if (since + 1 > first) first = since + 1;
        if (first < 1) first = 1;
        int any = 0;
        for (int64_t k = first; k < ota_next; k++) {
            OtaRec *r = &otas[k % OTA_RING];
            if (r->n != k) continue;
            snprintf(tmp, sizeof tmp, "%s{\"n\":%lld,\"t\":%lld,\"id\":%u,\"mod\":%u,\"ch\":%u,\"pre\":\"", any++ ? "," : "", (long long)r->n, (long long)r->at, r->id, r->module, r->channel);
            out_str(&o, tmp);
            out_hex(&o, r->before, r->before_len);
            out_str(&o, "\",\"hex\":\"");
            out_hex(&o, r->data, r->len);
            out_str(&o, "\"}");
        }
        snprintf(tmp, sizeof tmp, "],\"last\":%lld}\n", (long long)(ota_next - 1));
        pthread_mutex_unlock(&lock);
        out_str(&o, tmp);
    } else if (strstr(line, "\"cmd\":\"recent\"")) {
        /* {"cmd":"recent","since":N[,"codes":[…]][,"em":[…]]}: v19 logcodes, v34 0x13 em_info fallback (all without). */
        uint16_t want[64], em_want[32];
        int wanted = u16s_of(line, "\"codes\"", want, 64);
        int em_wanted = u16s_of(line, "\"em\"", em_want, 32);
        int64_t since = number_after(line, "\"since\"", 0);
        out_str(&o, "{\"ok\":true,\"msgs\":[");
        pthread_mutex_lock(&lock);
        int64_t first = recent_next - RECENT;
        if (since + 1 > first) first = since + 1;
        if (first < 1) first = 1;
        int any = 0;
        for (int64_t k = first; k < recent_next; k++) {
            Recent *r = &recent[k % RECENT];
            if (r->n != k) continue;
            if (wanted || em_wanted) {
                int hit = 0;
                if (wanted) {
                    uint16_t code = r->len >= 8 && (r->data[0] == 0x11 || r->data[0] == 0x20) ? rd16le(r->data + 6)
                        : r->len >= 28 && r->data[0] == 0x13 ? rd16le(r->data + 20) : 0;
                    for (int c = 0; c < wanted; c++) if (want[c] == code) { hit = 1; break; }
                }
                if (!hit && em_wanted && r->len >= 60 && r->data[0] == 0x13) {
                    uint32_t em = rd32le(r->data + 56);
                    for (int c = 0; c < em_wanted; c++) if (em_want[c] == em) { hit = 1; break; }
                }
                if (!hit) continue;
            }
            snprintf(tmp, sizeof tmp, "%s{\"n\":%lld,\"t\":%lld,\"hex\":\"", any++ ? "," : "", (long long)r->n, (long long)r->at);
            out_str(&o, tmp);
            out_hex(&o, r->data, r->len);
            out_str(&o, "\"}");
        }
        snprintf(tmp, sizeof tmp, "],\"last\":%lld}\n", (long long)(recent_next - 1));
        pthread_mutex_unlock(&lock);
        out_str(&o, tmp);
    } else if (strstr(line, "\"records\"")) {
        /* {"cmd":"records"}: all of them, for the debug archive; {"cmd":"records","codes":[…],"em":[…]} (v17/v34): only
         * these logcodes or 0x13 em_info values, the app's poll every second. */
        if ((pls_wanted || pieces) && strstr(line, "\"codes\"")) snprintf(past_line, sizeof past_line, "%s", line);
        int64_t mono = log_now(), wall = log_wall(), unless = number_after(line, "\"unless\"", 0);
        /* "unless": nothing has come since that "now", and hundreds of KB are not said again. */
        if ((pls_wanted || pieces) && unless && llabs(wall - unless) <= 5) {
            snprintf(tmp, sizeof tmp, "{\"ok\":true,\"now\":%lld,\"same\":true}\n", (long long)unless);
            out_str(&o, tmp);
        } else {
            pthread_mutex_lock(&lock);
            records_json(&o, line, mono, wall, 0);
            pthread_mutex_unlock(&lock);
            out_str(&o, "\n");
        }
    } else if (strstr(line, "\"cmd\":\"past\"")) {
        /* {"cmd":"past","since":N,"step":ms}: the seconds inside the flush files read since number N ("The seconds inside a
         * flush" above), each as "records" would have been answered then; "last" is the newest number. */
        int64_t since = number_after(line, "\"since\"", 0);
        int64_t step = number_after(line, "\"step\"", 1000);
        past_step = step < 250 ? 250 : step > 10000 ? 10000 : (int)step;
        past_asked = mono_ms();
        out_str(&o, "{\"ok\":true,\"past\":[");
        int any = 0;
        for (int64_t n = past_next > PAST_MOST ? past_next - PAST_MOST : 1; n < past_next; n++) {
            if (n <= since || !past[n % PAST_MOST]) continue;
            if (any++) out_str(&o, ",");
            out_str(&o, past[n % PAST_MOST]);
        }
        snprintf(tmp, sizeof tmp, "],\"last\":%lld}\n", (long long)(past_next - 1));
        out_str(&o, tmp);
    } else if (strstr(line, "\"cmd\":\"rtp\"")) {
        char tmp[256];
        pthread_mutex_lock(&lock);
        int64_t now = mono_ms();
        snprintf(tmp, sizeof tmp, "{\"ok\":true,\"seen\":%u,\"rtp\":%u,\"now\":%lld,\"streams\":[", ims_seen, ims_rtp, (long long)log_wall());
        out_str(&o, tmp);
        int first = 1;
        for (int i = 0; i < RTP_STREAMS; i++) {
            RtpStream *x = &rtp_streams[i];
            if (!x->used) continue;
            snprintf(tmp, sizeof tmp, "%s{\"stack\":%d,\"ssrc\":%u,\"pt\":%d,\"kind\":%d,\"n\":%u,\"bytes\":%llu,\"first\":%d,\"last\":%d,\"cycles\":%u,"
                     "\"ts\":%u,\"span\":%lld,\"age\":%lld}", first ? "" : ",", x->stack, x->ssrc, x->pt, x->kind, x->packets,
                     (unsigned long long)x->bytes, x->first_seq, x->last_seq, x->cycles, x->ts, (long long)(x->last_ms - x->first_ms), (long long)(now - x->last_ms));
            out_str(&o, tmp);
            first = 0;
        }
        out_str(&o, "],\"sample\":\"");
        for (int i = 0; i < rtp_sample_len; i++) { snprintf(tmp, sizeof tmp, "%02x", rtp_sample[i]); out_str(&o, tmp); }
        pthread_mutex_unlock(&lock);
        out_str(&o, "\"}\n");
    } else if (strstr(line, "\"at\"")) {
        char command[512];
        int valid = line_value(line, command, sizeof command) && (command[0] == 'A' || command[0] == 'a') &&
                    (command[1] == 'T' || command[1] == 't') && !strpbrk(command, "\r\n");
        if (!valid) {
            out_str(&o, "{\"ok\":false,\"error\":\"not an AT command\"}\n");
        } else {
            AtJob *job = calloc(1, sizeof *job);
            pthread_t thread;
            pthread_attr_t attr;
            pthread_attr_init(&attr);
            pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
            int copy = job ? fcntl(fd, F_DUPFD_CLOEXEC, 0) : -1;
            if (copy >= 0) {
                job->fd = copy;
                int stack = (int)number_after(line, "\"sim\"", 0);
                job->stack = stack < 0 || stack > 3 ? 0 : stack;
                snprintf(job->command, sizeof job->command, "%s", command);
            }
            int started = copy >= 0 && pthread_create(&thread, &attr, at_job, job) == 0;
            pthread_attr_destroy(&attr);
            if (started) return 0; /* the thread answers */
            if (copy >= 0) close(copy);
            free(job);
            out_str(&o, "{\"ok\":false,\"error\":\"no thread for the command\"}\n");
        }
    } else {
        out_str(&o, "{\"ok\":false,\"error\":\"unknown command\"}\n");
    }
    int r = o.p ? write_all(fd, o.p, o.len) : -1;
    free(o.p);
    return r;
}

#ifdef __ANDROID__   /* not in the raw log readers built for a computer */
/* ── The logger's own files (without root) ────────────────────────────────
 * The logger keeps its log in <folder>/MDLog1_<date>/MDLog1_<date>.muxz, called .muxz.tmp while it is written, about
 * 200 MB each: "MUZ\x1A", fields [u8 tag, u16 length, bytes] naming the modem, "MUZ\x1A" again, then blocks of [u24
 * length, u24 packed length, Snappy]. Unpacked they are the frames the port gives, running on from one file into the
 * next. The logger deletes its oldest files itself (1000 MB in all on a Dimensity 8400).
 *
 * Where <folder> is depends on the firmware (mtklog-config.prop, mtklog_path):
 *  - /data/debuglogger/mdlog1, closed to apps and open to the shell user: Android 11 and later. From Android 12 on the
 *    daemon of a retail build writes there whatever its app tells it (ro.vendor.customer_logpath);
 *  - debuglogger/mdlog1 on the public storage: Android 10 and some of 11. Its app then warns the person before every start
 *    that anyone can read the log there (one maker took that out); told "switch_logpath_system_data" it writes to the closed folder and has nothing
 *    to warn of. From Android 12 on that command is refused, so the warning has to be answered;
 *  - mtklog/mdlog1 on the public storage: Android 9 and before, no warning;
 *  - log/cp/mdlog1 on the public storage, whatever the app shows: the daemon in Samsung's phones (Android 12, MT6765); a newer
 *    one has the folders named by the time in log/cp itself. The file being written ends in ".muxz.muxz" there, and the
 *    filter is chosen in log/cp/mdlog1_config by both.
 * Some makers keep /data/debuglogger from the shell user, by its owner or by the policy. Its app may still read it: the
 * helper then has that app copy the newest log into shared storage ("The logger's files through its app" below). */

/* The app before Android 11: its folder is on the shared storage, and it keeps 2000 MB of its files unless told otherwise. */
#define LOGGER_BEFORE "com.mediatek.mtklogger"
#ifndef LOGGER_AM
#define LOGGER_AM "/system/bin/am"
#endif
/* Unpacked, a block is up to 256 KB in every log seen. */
#define BLOCK_MAX (4 << 20)
#define PACK_BYTES (8 << 20)
/* A log already long is joined this far before its end. */
#define JOIN_BYTES (2 << 20)
/* One begun by hand after the logger was asked is read whole up to this long: it opens with the modem's answers. */
#define WHOLE_BYTES (16 << 20)
/* A file written within this long is one being recorded. */
#define LIVE_S 10
/* And one closed this recently is of a logger that may not be done stopping. */
#define CLOSED_S 4
#define FOLLOW_LOOK_MS 300
#define FOLLOW_FOUND_MS 1500
#define FOLLOW_START_MS 25000
/* The second try, with the mode set as well; and one the person has to answer on the screen first, told of once the
 * logger had time to begin without. */
#define FOLLOW_AGAIN_MS 15000
#define FOLLOW_ASKING_MS 4000
#ifndef FOLLOW_ASKS_MS
#define FOLLOW_ASKS_MS 60000
#endif
#define FOLLOW_QUIET_MS 1000
#define FOLLOW_WAIT_MS 1000
/* The logger's app connects to its daemon this long after it is opened (0.7 s on a Dimensity 9400). */
#define LOGGER_WAKE_MS 2000
/* The log counts as coming in this long after its last bytes. */
#define FOLLOW_FLOWS_MS 15000
#define FLOWS_MS (pieces ? 60000 : FOLLOW_FLOWS_MS)         /* 18 s to the next copy, 9 s for that of a long log, 10 s for a new recording */

/* One Snappy block: the number of bytes unpacked, or -1. */
static int unpack_block(const uint8_t *in, int n, uint8_t *out, int cap) {
    int i = 0, o = 0;
    uint32_t want = 0;
    for (int shift = 0; ; shift += 7) {
        if (i >= n || shift > 28) return -1;
        uint8_t b = in[i++];
        want |= (uint32_t)(b & 0x7f) << shift;
        if (!(b & 0x80)) break;
    }
    if (want > (uint32_t)cap) return -1;
    while (i < n) {
        uint8_t tag = in[i++];
        uint32_t len, from;
        if ((tag & 3) == 0) {
            len = tag >> 2;
            if (len >= 60) {
                int bytes = (int)len - 59;
                if (n - i < bytes) return -1;
                len = 0;
                for (int k = 0; k < bytes; k++) len |= (uint32_t)in[i++] << (8 * k);
            }
            if (len >= (uint32_t)cap) return -1;
            len++;
            if (len > (uint32_t)(n - i) || len > want - (uint32_t)o) return -1;
            memcpy(out + o, in + i, len);
            i += (int)len;
            o += (int)len;
            continue;
        }
        int more = (tag & 3) == 1 ? 1 : (tag & 3) == 2 ? 2 : 4;
        if (n - i < more) return -1;
        if (more == 1) { len = ((tag >> 2) & 7) + 4; from = ((uint32_t)(tag >> 5) << 8) | in[i]; }
        else { len = (tag >> 2) + 1; from = more == 2 ? rd16le(in + i) : rd32le(in + i); }
        i += more;
        if (from == 0 || from > (uint32_t)o || len > want - (uint32_t)o) return -1;
        for (uint32_t k = 0; k < len; k++, o++) out[o] = out[o - (int)from];
    }
    return (uint32_t)o == want ? o : -1;
}

/* A block's head at [p] (its unpacked length stands twice, the second time in Snappy's own): its whole size, 0 when it is
 * no block, -1 when more bytes are needed to tell. */
static int block_at(const uint8_t *p, int n) {
    if (n < 6) return -1;
    uint32_t raw = p[0] | (p[1] << 8) | ((uint32_t)p[2] << 16), packed = p[3] | (p[4] << 8) | ((uint32_t)p[5] << 16);
    if (raw == 0 || raw > BLOCK_MAX || packed < 2 || packed > raw + raw / 6 + 32) return 0;
    uint32_t told = 0;
    for (int k = 0; ; k++) {
        if (k > 3) return 0;
        if (6 + k >= n) return -1;
        told |= (uint32_t)(p[6 + k] & 0x7f) << (7 * k);
        if (!(p[6 + k] & 0x80)) break;
    }
    return told == raw ? 6 + (int)packed : 0;
}

/* Whether blocks begin at [p]: 1 (the heads of three in a row), 0, or -1 when the bytes end before that is settled. */
static int blocks_begin(const uint8_t *p, int n) {
    int at = 0;
    for (int k = 0; k < 3; k++) {
        if (at > n) return -1;
        int size = block_at(p + at, n - at);
        if (size <= 0) return size;
        at += size;
    }
    return 1;
}

typedef struct { char path[320], folder[200]; ino_t ino; int64_t size; time_t at; long ns; } LogFile;

/* A log's file; not the dump of a modem that stopped ("…_data.muxz", "cpcrash_…") nor what was kept from before the start
 * ("Bootup_…"), which lie in the same folders. */
static int log_file_name(const char *name) {
    const char *end = strstr(name, ".muxz");
    if (!end || (strcmp(end, ".muxz") && strcmp(end, ".muxz.tmp") && strcmp(end, ".muxz.muxz"))) return 0;
    return !(end - name >= 5 && !strncmp(end - 5, "_data", 5)) && strncmp(name, "cpcrash_", 8) && strncmp(name, "Bootup_", 7);
}

/* Whether the file is still written: it has a second ending until it is closed, ".tmp" or Samsung's. */
static int log_file_open(const char *path) { return strstr(path, ".muxz.") != NULL; }

/* The folders as last looked at: why one did not open (errno; a missing one does not count beside others), and how many
 * files they had. */
static int folder_error = 0, folder_files = 0;

/* The log file written last of one recording, [name] in [folder], when newer than [out] ([found]: there is one yet). */
static int newest_of(const char *folder, const char *name, LogFile *out, int found) {
    char path[320];
    if (snprintf(path, sizeof path, "%s/%s", folder, name) >= (int)sizeof path) return found;
    DIR *dir = opendir(path);
    if (!dir) return found;
    for (struct dirent *f; (f = readdir(dir)); ) {
        if (!log_file_name(f->d_name)) continue;
        LogFile now;
        struct stat st;
        if (snprintf(now.path, sizeof now.path, "%s/%s", path, f->d_name) >= (int)sizeof now.path || stat(now.path, &st) != 0) continue;
        now.ino = st.st_ino;
        now.size = st.st_size;
        now.at = st.st_mtim.tv_sec;
        now.ns = st.st_mtim.tv_nsec;
        snprintf(now.folder, sizeof now.folder, "%s", folder);
        if (!found || now.at > out->at || (now.at == out->at && now.ns > out->ns)) *out = now;
        found = 1;
        folder_files++;
    }
    closedir(dir);
    return found;
}

/* The log file written last of [folder] or of a folder below it, when newer than [out] ([found]: there is one yet). */
static int newest_in(const char *folder, LogFile *out, int found) {
    DIR *dir = opendir(folder);
    if (!dir) {
        if (!folder_error || folder_error == ENOENT) folder_error = errno;
        return found;
    }
    for (struct dirent *e; (e = readdir(dir)); ) if (e->d_name[0] != '.') found = newest_of(folder, e->d_name, out, found);
    closedir(dir);
    return found;
}

/* The log file written last in any of the folders. */
static int newest_file(LogFile *out) {
    int found = 0;
    folder_error = folder_files = 0;
    if (force_closed) { folder_error = EACCES; return 0; }
    for (int i = 0; i < follow_dir_count; i++) {
        const char *any = strchr(follow_dirs[i], '*');
        if (!any) { found = newest_in(follow_dirs[i], out, found); continue; }
        /* "/storage/<star>/debuglogger/mdlog1": the cards there are now. */
        char above[200], folder[200];
        snprintf(above, sizeof above, "%.*s", (int)(any - follow_dirs[i]), follow_dirs[i]);
        int error = folder_error;
        DIR *dir = opendir(above);
        for (struct dirent *e; dir && (e = readdir(dir)); ) {
            if (e->d_name[0] == '.') continue;
            if (snprintf(folder, sizeof folder, "%s%s%s", above, e->d_name, any + 1) < (int)sizeof folder) found = newest_in(folder, out, found);
        }
        if (dir) closedir(dir);
        /* A card without a log, or one that cannot be looked at, tells nothing about the logger. */
        folder_error = error;
    }
    return found;
}

/* Whether this user is kept out of the logger's folder, by its owner or by the policy. */
static int folder_shut(void) { return folder_error == EACCES || folder_error == EPERM; }

/* Whether the logger's app has a process: a broadcast may leave a phone's sleeping app asleep. */
static int logger_awake(void) {
    int awake = 0;
    if (!logger_app) return 0;
    DIR *dir = opendir("/proc");
    if (!dir) return 0;
    for (struct dirent *e; !awake && (e = readdir(dir)); ) {
        if (e->d_name[0] < '1' || e->d_name[0] > '9') continue;
        char path[300], name[128] = "";
        snprintf(path, sizeof path, "/proc/%s/cmdline", e->d_name);
        int fd = open(path, O_RDONLY | O_CLOEXEC);
        if (fd < 0) continue;
        awake = read(fd, name, sizeof name - 1) > 0 && !strcmp(name, logger_app);
        close(fd);
    }
    closedir(dir);
    return awake;
}

/* What "am" said of a command it could not send, from the process that ran it. */
static int am_said[2] = {-1, -1};

/* One command to the logger through its app, waited for: "am" takes up to two seconds. A stopped app is included: one
 * the person or the phone put to rest hears no other broadcast. */
static void logger_command(const char *command) {
    char action[96], receiver[128], said[1024];
    int ends[2], n = 0;
    snprintf(action, sizeof action, "%s.ADB_CMD", logger_app);
    snprintf(receiver, sizeof receiver, "%s/.framework.LogReceiver", logger_app);
    if (pipe2(ends, O_CLOEXEC) != 0) return;
    pid_t pid = fork();
    if (pid == 0) {
        dup2(ends[1], 1);
        dup2(ends[1], 2);
        execl(LOGGER_AM, "am", "broadcast", "--receiver-foreground", "--include-stopped-packages", "-a", action, "-e", "cmd_name", command,
              "--ei", "cmd_target", "2", "-n", receiver, (char *)NULL);
        _exit(127);
    }
    close(ends[1]);
    for (ssize_t got; pid > 0 && n < (int)sizeof said - 1 && (got = read(ends[0], said + n, sizeof said - 1 - (size_t)n)) != 0; ) {
        if (got > 0) n += (int)got;
        else if (errno != EINTR) break;
    }
    close(ends[0]);
    int status = 0;
    while (pid > 0 && waitpid(pid, &status, 0) < 0 && errno == EINTR) {}
    said[n] = 0;
    char *wrong = strstr(said, "xception");
    if (!wrong) wrong = strstr(said, "Error");
    if (am_said[1] < 0 || (!wrong && status == 0)) return;
    char line[160];
    while (wrong && wrong > said && wrong[-1] != '\n') wrong--;
    int size = wrong ? snprintf(line, sizeof line, "%.*s", (int)strcspn(wrong, "\n"), wrong) : snprintf(line, sizeof line, "ended with %d", WIFEXITED(status) ? WEXITSTATUS(status) : -1);
    if (size >= (int)sizeof line) size = sizeof line - 1;
    if (write(am_said[1], line, (size_t)size + 1) < 0) { /* nobody listens */ }
}

/* One command through the logger's app, its output kept: for a command the app forwards to its daemon as it is (the
 * modem log's ADB command receiver passes an unknown cmd_name to the daemon's socket). 1 when am did not report an error. */
static int logger_command_result(const char *command, char *result, size_t result_size) {
    if (result && result_size) result[0] = 0;
    if (!logger_app) return 0;
    char action[96], receiver[128], said[1536];
    int ends[2], n = 0;
    snprintf(action, sizeof action, "%s.ADB_CMD", logger_app);
    snprintf(receiver, sizeof receiver, "%s/.framework.LogReceiver", logger_app);
    if (pipe2(ends, O_CLOEXEC) != 0) return 0;
    pid_t pid = fork();
    if (pid == 0) {
        dup2(ends[1], 1);
        dup2(ends[1], 2);
        execl(LOGGER_AM, "am", "broadcast", "--receiver-foreground", "--include-stopped-packages", "-a", action, "-e", "cmd_name", command,
              "--ei", "cmd_target", "2", "-n", receiver, (char *)NULL);
        _exit(127);
    }
    close(ends[1]);
    for (ssize_t got; pid > 0 && n < (int)sizeof said - 1 && (got = read(ends[0], said + n, sizeof said - 1 - (size_t)n)) != 0; ) {
        if (got > 0) n += (int)got;
        else if (errno != EINTR) break;
    }
    close(ends[0]);
    while (pid > 0 && waitpid(pid, NULL, 0) < 0 && errno == EINTR) {}
    said[n] = 0;
    if (result && result_size) {
        size_t out = 0, last_space = 1;
        for (int i = 0; i < n && out + 1 < result_size; i++) {
            unsigned char c = (unsigned char)said[i];
            if (c <= ' ') {
                if (last_space) continue;
                c = ' ';
                last_space = 1;
            } else last_space = 0;
            result[out++] = (char)c;
        }
        while (out > 0 && result[out - 1] == ' ') out--;
        result[out] = 0;
    }
    return n > 0 && !strstr(said, "xception") && !strstr(said, "Error") && !strstr(said, "Permission Denial");
}

/* Commands one after the other, in a process of its own: sent side by side they could arrive in any order. */
static void logger_run(const char *const *commands, int n) {
    if (!logger_app) return;
    for (int i = 0; i < n; i++) note("logger: %s", commands[i], 0, 0);
    if (fork() != 0) return;
    signal(SIGCHLD, SIG_DFL);
    /* It outlives a helper that ends meanwhile: neither the app nor the guard may wait for its copies of their pipes. */
    for (int fd = 3; fd < 256; fd++) if (fd != am_said[1]) close(fd);
    for (int i = 0; i < n; i++) logger_command(commands[i]);
    _exit(0);
}

/* The same with a pause before the first and between the commands; for the repeated path and flush commands no note is
 * written. Only one group runs at a time: a new one is refused while the previous child still sends, so groups cannot mix.
 * After a pause nothing is sent for a helper that has ended: the guard may have given the logger its own path back. */
static int logger_gap_done = -1;
static int64_t logger_gap_flushed = 0;  /* when the group's log_flush had been passed on; 0 not yet */

/* Whether the group still sends, after up to [wait_ms] (−1 until it ends). */
static int logger_gap_sends(int wait_ms) {
    while (logger_gap_done >= 0) {
        struct pollfd pf = {logger_gap_done, POLLIN, 0};
        int r = poll(&pf, 1, wait_ms);
        if (r < 0 && errno == EINTR && wait_ms < 0) continue;
        if (r <= 0) return 1;
        int64_t at;
        ssize_t got = read(logger_gap_done, &at, sizeof at);
        if (got == (ssize_t)sizeof at) { logger_gap_flushed = at; continue; }
        if (got < 0 && errno == EINTR) continue;
        close(logger_gap_done);
        logger_gap_done = -1;
    }
    return 0;
}
static int logger_gap_busy(void) { return logger_gap_sends(0); }
static void logger_gap_wait(void) { logger_gap_sends(-1); }

static int logger_run_gap(const char *const *commands, int n, int before_ms, int gap_ms) {
    if (!logger_app) return 0;
    if (logger_gap_busy()) return -1;
    int done[2];
    if (pipe2(done, O_CLOEXEC) != 0) return -1;
    pid_t helper = getpid(), pid = fork();
    if (pid == 0) {
        close(done[0]);
        signal(SIGCHLD, SIG_DFL);
        for (int fd = 3; fd < 256; fd++) if (fd != am_said[1] && fd != done[1]) close(fd);
        for (int i = 0; i < n; i++) {
            int wait_ms = i ? gap_ms : before_ms;
            if (wait_ms > 0) usleep((useconds_t)wait_ms * 1000);
            if (wait_ms > 0 && getppid() != helper) break;
            logger_command(commands[i]);
            if (strcmp(commands[i], "log_flush") != 0) continue;
            int64_t at = mono_ms();
            if (write(done[1], &at, sizeof at) < 0) break;
        }
        _exit(0);
    }
    close(done[1]);
    if (pid < 0) {
        close(done[0]);
        return -1;
    }
    logger_gap_done = done[0];
    logger_gap_flushed = 0;
    return 0;
}

static void logger_send(const char *command) { logger_run(&command, 1); }

#define LOGGER_CLOSED "switch_logpath_system_data"
/* The logger is told to use a public storage: given back its own, or lent one. */
static const char *logger_storage(const char *kind) {
    static char command[64];
    snprintf(command, sizeof command, "switch_logpath_%s", kind);
    return command;
}

/* Ends the logger's app, and with it a question of its nobody waits for any more. */
static void logger_quit(void) {
    note("logger: %s", "force-stop", 0, 0);
    pid_t pid = fork();
    if (pid == 0) {
        execl(LOGGER_AM, "am", "force-stop", logger_app, (char *)NULL);
        _exit(127);
    }
    while (pid > 0 && waitpid(pid, NULL, 0) < 0 && errno == EINTR) {}
}

/* A Dynamic Settings command to the logger through its app: the target names the file, category, group and item. */
static int logger_dynamic(const char *command, const char *target) {
    pid_t pid = fork();
    if (pid != 0) return pid < 0 ? -1 : 0;
    signal(SIGCHLD, SIG_DFL);
    char action[96], receiver[128];
    snprintf(action, sizeof action, "%s.ADB_CMD", logger_app);
    snprintf(receiver, sizeof receiver, "%s/.framework.LogReceiver", logger_app);
    execl(LOGGER_AM, "am", "broadcast", "--receiver-foreground", "--include-stopped-packages", "-a", action, "-e", "cmd_name", command, "-e",
          "cmd_target", target, "-n", receiver, (char *)NULL);
    _exit(127);
}

/* ── The logger's filter ──────────────────────────────────────────────────
 * The phone's own filter leaves out records the app reads (on a Dimensity 8400 the shares of the NR modulations, the
 * PDCCH levels, LTE's downlink blocks). The logger passes the file named in <folder>_config/filter_config to the modem
 * at every start, as it is: CD AB 54 24, u32 2, then frames as on its port. Naming a file takes the logger's settings or
 * the engineering menu; what is in the file is this helper's to write, so once "Efira" is chosen there it holds, by turns
 *  - asking: the phone's default set, then request 5 for every kind; the answers come in the log;
 *  - full: the default set, then the app's IDs on in the ranges the modem named, the same requests as with root;
 *  - resting: the set the logger itself uses between recordings, when it goes on logging into memory with this very file.
 * The default set comes first because the modem's filter is empty at a start, and an empty one passes no answer either.
 * Modems of MOLY.NR16 and NR17 have their sets by name (command 0x37); an older one gets them as a file of requests, which
 * the logger's app of the newest firmwares extracts beside this one when told to. The ranges are kept per firmware: a
 * foreign one may lie outside the modem's tables. */
/* A 5G modem ([nr_modem]): it has the agent. An LTE one may have it too, which its records tell. */
static int follow_nr = 1;
static int records_seen(void);
static int agentless(void) { return !follow_nr && !records_seen(); }
/* Samsung's daemon: the choice lies on the public storage, for this user to make ("The filter over the phone's own"). */
static int filter_over(void) { return strstr(follow_dir, "/log/cp") != NULL; }
/* Elsewhere it is made in the logger's app, and named beside its own folder. */
static int filter_none(void) { return !logger_app || filter_over(); }
static void over_prepare(void);
static int over_tick(int64_t mono);

/* Where the choice lies: beside the log's folder, in Samsung's newer phones inside it. */
static int filter_config(char *path, size_t size) {
    if (pls_wanted) return snprintf(path, size, "%s/debuglogger/mdlog1_config/filter_config", pls_base) < (int)size ? 0 : -1;
    size_t n = strlen(follow_dir);
    int inside = n > 7 && !strcmp(follow_dir + n - 7, "/log/cp");
    return snprintf(path, size, inside ? "%s/mdlog1_config/filter_config" : "%s_config/filter_config", follow_dir) < (int)size ? 0 : -1;
}

/* The same where this user may write it; 0 elsewhere. A log begun in Samsung's own menu goes by a path that menu gives, and
 * the daemon then makes no such file, though it goes on looking for one. */
static int filter_config_mine(char *path, size_t size) {
    if (filter_config(path, size) != 0) return 0;
    if (access(path, W_OK) == 0) return 1;
    if (errno != ENOENT || !filter_over()) return 0;
    char *slash = strrchr(path, '/');
    *slash = 0;
    mkdir(path, 0775);
    *slash = '/';
    int fd = open(path, O_WRONLY | O_CREAT | O_CLOEXEC, 0664);
    if (fd < 0) return 0;
    close(fd);
    return 1;
}
/* A Helio's file is of another kind ("A Helio's engineering messages" below). */
static void order_prepare(int started);
static void order_tick(int64_t mono);
static void order_leave(int recording);
static void order_choose(const char *config, int ours);
static void order_clear(void);
#ifndef FILTER_FOLDER
#define FILTER_FOLDER "/sdcard/mdlogfilters"
#endif
#ifndef FILTER_AUTO_DIR
#define FILTER_AUTO_DIR "/storage/emulated/0"
#endif
#ifndef FILTER_AUTO_MS
#define FILTER_AUTO_MS 10000
#endif
#define FILTER_PREFIX "catcher_filter_1_ulwctg_n_"
#define FILTER_FILE FILTER_PREFIX "Efira.bin"
#ifndef FILTER_PATH
#define FILTER_PATH "/storage/emulated/0/mdlogfilters/" FILTER_FILE
#endif
#define FILTER_PAYLOAD FILTER_AUTO_DIR "/.efira_filter_path"
#define FILTER_DS FILTER_AUTO_DIR "/EfiraAuto_dynamic.ds"
#define FILTER_DYNAMIC "EfiraAuto/Efira/Filter/Apply"
#define FILTER_BY_NAME 0x37
#define FILTER_LOOK_MS 2000
#define FILTER_ANSWER_MS 15000
#ifndef FILTER_EXTRACT_MS
#define FILTER_EXTRACT_MS 20000
#endif
#ifndef FILTER_SECTION_MS
#define FILTER_SECTION_MS 8000
#endif
#define FILTER_DEFAULT FILTER_PREFIX "_Default.bin"
/* A section of the modem's image laid out as a file by the logger's daemon; its app (6.1.0, 6.2.0) hands on a command it does
 * not know. The app's own page and command ask for md1_filter__Default, which no MOLY.NR15 modem has. */
#define FILTER_SECTION "extract_filter_file,md1_filter,/storage/emulated/0/mdlogfilters/" FILTER_DEFAULT
#define FILTER_MAX (1 << 20)

typedef struct { uint8_t *data; int len; } FilterFile;

static uint16_t filter_ranges_of[4][64][2];
static int filter_range_count[4];
/* The ranges are this firmware's. At the logger's last start: the choice ([filter_chosen]) and the other file's name,
 * whether this file was asking, and whether this helper started it. */
static int filter_known = 0, filter_choice = 0, filter_asking = 0, filter_started = 0, filter_unable = 0;
/* Unable only as no default set came: one may still come. */
static int filter_missing = 0, filter_section_asked = 0;
/* Frames appended to the chosen filter file while the helper runs one NVRAM exchange over it (without root). */
static const uint8_t *filter_inject = NULL;
static int filter_inject_len = 0;
/* A filter start that got no answers: 1 after a restart with the same file, 2 after forgetting remembered ranges
 * and asking the kinds again. */
static int filter_retry = 0;
/* This file is chosen, but the phone has not given out its default set yet. */
static int filter_waiting = 0;
static char filter_named[sizeof filter_other] = "";
/* The answers to request 7, by number, and how many are due. */
static uint8_t filter_taken[256];
static int filter_due = 0, filter_8_seen = 0;
/* When the file was last written or the log with it began. */
static int64_t filter_since = 0, filter_looked = 0, filter_extracted = 0;
/* Choosing Efira's file without the logger's settings: its app runs a Dynamic Settings command from shared storage as
 * its own user, which may write <folder>_config/filter_config. 0 not tried, 1 waiting for the choice, 2 done. */
static int filter_auto = 0;
static int64_t filter_auto_at = 0;

static int filter_add(FilterFile *f, const uint8_t *p, int n) {
    if (n < 0 || f->len + n > FILTER_MAX) return -1;
    uint8_t *more = realloc(f->data, (size_t)(f->len + n));
    if (!more) return -1;
    memcpy(more + f->len, p, (size_t)n);
    f->data = more;
    f->len += n;
    return 0;
}

static int filter_read(const char *name, FilterFile *f) {
    char path[320];
    if (snprintf(path, sizeof path, "%s/%s", FILTER_FOLDER, name) >= (int)sizeof path) return -1;
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    uint8_t buf[8192];
    ssize_t got;
    while ((got = read(fd, buf, sizeof buf)) > 0) if (filter_add(f, buf, (int)got) != 0) break;
    close(fd);
    static const uint8_t head[8] = {0xCD, 0xAB, 0x54, 0x24, 2, 0, 0, 0};
    return got == 0 && f->len > 8 && memcmp(f->data, head, 8) == 0 ? 0 : -1;
}

/* A set named in the modem, as the phone's own files have it. */
static int filter_add_named(FilterFile *f, const char *name) {
    uint8_t text[256] = {0}, frame[COMMAND_HEAD + sizeof text + 4];
    memcpy(text, name, strlen(name));
    return filter_add(f, frame, command_frame(frame, FILTER_BY_NAME, text, sizeof text));
}

static int filter_names_set(const FilterFile *f) { return f->len > 8 + 32 && f->data[8 + 24] == 0x16 && f->data[8 + 29] == FILTER_BY_NAME; }

/* Whether the modem has its sets by name, and the kind of its frames. Told by its version: the log's head has it, the
 * phone's property may be the maker's own text. Not known, one of the phone's files tells, or the one written here before:
 * the guard never reads a log. */
static int filter_by_name(void) {
    char v[PROP_VALUE_MAX] = "";
    __system_property_get("gsm.version.baseband", v);
    const char *version = strstr(hw_name, "MOLY.") ? hw_name : v;
    int older = strstr(version, "MOLY.NR16") != NULL;
    if (older || strstr(version, "MOLY.NR17")) { frame_kind = older ? 0x10 : 0xA010; return 1; }
    static const char *const files[] = {FILTER_PREFIX "1_Moderate.bin", FILTER_FILE};
    int named = 0;
    for (int i = 0; i < 2 && !named; i++) {
        FilterFile f = {0};
        named = filter_read(files[i], &f) == 0 && filter_names_set(&f);
        if (named) frame_kind = rd32le(f.data + 8 + 8);
        free(f.data);
    }
    return named;
}

/* Frames to the very end: a file still being written is cut within one. */
static int filter_whole(const FilterFile *f) {
    int at = 8;
    while (at + 16 <= f->len && rd32le(f->data + at) == FRAME_MAGIC) {
        uint32_t n = rd32le(f->data + at + 4);
        if (n > (uint32_t)(f->len - at - 16)) return 0;
        at += 16 + (int)n;
    }
    return at > 8 && at == f->len;
}

/* Begins a file with the header and the phone's default set, or the resting one; -1 where the phone gives none. */
static int filter_begin(FilterFile *f, int resting) {
    static const uint8_t head[8] = {0xCD, 0xAB, 0x54, 0x24, 2, 0, 0, 0};
    const char *base = resting || pls_wanted ? "PLS_PS_ONLY" : "Default";
    if (filter_by_name()) return filter_add(f, head, 8) == 0 && filter_add_named(f, base) == 0 ? 0 : -1;
    if (filter_read(FILTER_DEFAULT, f) != 0 || !filter_whole(f)) return -1;
    frame_kind = rd32le(f->data + 8 + 8);
    return 0;
}

static int filter_add_request(FilterFile *f, uint8_t type, uint8_t seq, const uint8_t *payload, int n) {
    uint8_t frame[REQUEST_HEAD + 8 + RANGE_BYTES];
    return filter_add(f, frame, request_frame(frame, type, seq, payload, n));
}

/* The questions, twice: numbers 1–4 and 7–10 are the kinds' ([filter_answer]). */
static int filter_ask(FilterFile *f) {
    const uint8_t zero = 0;
    int bad = 0;
    for (uint8_t seq = 0; seq < 12; ) {
        bad |= filter_add_request(f, 1, seq++, NULL, 0);
        for (int i = 0; i < 4; i++) { const uint8_t ask[3] = {1, FILTER_KINDS[i].kind, 0}; bad |= filter_add_request(f, 5, seq++, ask, 3); }
        bad |= filter_add_request(f, 3, seq++, &zero, 1);
    }
    return bad;
}

/* The app's IDs on; how many requests that takes, -1 when they do not fit. */
static int filter_fill(FilterFile *f) {
    const uint8_t zero = 0;
    uint8_t seq = 0;
    int bad = filter_add_request(f, 1, seq++, NULL, 0), on = 0;
    for (int i = 0; i < 4; i++) for (int k = 0; k < filter_range_count[i]; k++) {
        uint8_t ask[8 + RANGE_BYTES];
        int size = range_request(ask, FILTER_KINDS[i].kind, filter_ranges_of[i][k][0], filter_ranges_of[i][k][1], FILTER_KINDS[i].ids, FILTER_KINDS[i].count, &on);
        if (!size || seq > 250) return -1;
        bad |= filter_add_request(f, 7, seq++, ask, size);
    }
    int due = seq - 1;
    bad |= filter_add_request(f, 3, seq, &zero, 1);
    return bad ? -1 : due;
}

/* Puts the file in its place, unless it says the same already: written beside it and renamed, as the logger watches it. */
static int filter_write(const FilterFile *f) {
    FilterFile now = {0};
    int same = filter_read(FILTER_FILE, &now) == 0 && now.len == f->len && memcmp(now.data, f->data, (size_t)f->len) == 0;
    free(now.data);
    if (same) return 0;
    mkdir(FILTER_FOLDER, 0775);
    int fd = open(FILTER_FOLDER "/.efira-filter", O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0664);
    if (fd < 0) return -1;
    int bad = write(fd, f->data, (size_t)f->len) != f->len;
    bad |= close(fd) != 0;
    /* Replacing a file on shared storage: remove the old name first, as a rename over it can fail there. */
    if (!bad) unlink(FILTER_FOLDER "/" FILTER_FILE);
    if (!bad && rename(FILTER_FOLDER "/.efira-filter", FILTER_FOLDER "/" FILTER_FILE) == 0) return 0;
    unlink(FILTER_FOLDER "/.efira-filter");
    return -1;
}

/* Writes a small file into shared storage, where the logger's app scans for Dynamic Settings. */
static int filter_auto_put(const char *path, const void *data, size_t size) {
    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (fd < 0) return -1;
    ssize_t w = write(fd, data, size);
    int bad = w != (ssize_t)size || close(fd) != 0;
    return bad ? -1 : 0;
}

/* The logger's Dynamic Settings file: its header and XML command, each byte through the affine map its decoder
 * reverses. The command runs in the logger's app, which may write filter_config. */
static int filter_auto_ds(const char *path) {
    static const char head[] = "dynamic settings V1.0";
    static const char xml[] =
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
        "<EfiraAutoSettings>\n"
        "  <Category name=\"Efira\">\n"
        "    <Group name=\"Filter\">\n"
        "      <Command id=\"apply\" name=\"Apply\" ui_type=\"button\" cmd_type=\"adb shell\" "
        "button_action=\"adb shell cat /storage/emulated/0/.efira_filter_path &gt; /data/debuglogger/mdlog1_config/filter_config\"/>\n"
        "    </Group>\n"
        "  </Category>\n"
        "</EfiraAutoSettings>\n";
    unsigned char buf[sizeof head - 1 + sizeof xml - 1];
    memcpy(buf, head, sizeof head - 1);
    memcpy(buf + sizeof head - 1, xml, sizeof xml - 1);
    for (size_t i = 0; i < sizeof buf; i++) {
        unsigned x = buf[i];
        x = (x * 5 + 3) & 255;
        x = (x * 3 + 10) & 255;
        x = (x * 7 + 25) & 255;
        buf[i] = (unsigned char)x;
    }
    return filter_auto_put(path, buf, sizeof buf);
}

static void filter_auto_clean(void) {
    unlink(FILTER_PAYLOAD);
    unlink(FILTER_DS);
}

/* Whether the logger's app reads Dynamic Settings files: com.debug.loggerui on Android 11 and later. */
static int filter_auto_supported(void) {
    return logger_app && strcmp(logger_app, "com.debug.loggerui") == 0;
}

/* The file is there for the logger to apply, and the phone's logger has a config folder to write. */
static int filter_auto_ready(void) {
    return filter_auto_supported() && !filter_unable && access(FILTER_FOLDER "/" FILTER_FILE, F_OK) == 0;
}

/* Sends the logger's Dynamic Settings command; 1 sent, 0 its config folder is not there yet, -1 files failed. */
static int filter_auto_start(void) {
    char dir[320];
    snprintf(dir, sizeof dir, "%s_config", follow_dir);
    /* Through the app's copy the shell user cannot see the config folder, but its app has made it with the log. */
    if (access(dir, F_OK) != 0 && !bridge_active) return 0;
    if (filter_auto_put(FILTER_PAYLOAD, FILTER_PATH, sizeof FILTER_PATH - 1) != 0 || filter_auto_ds(FILTER_DS) != 0 ||
        logger_dynamic("execute_dynamic_settings_command_CLICK", FILTER_DYNAMIC) != 0) {
        filter_auto_clean();
        return -1;
    }
    return 1;
}

/* Nothing records: the logger is left its own small set. Also run by the guard, which has only what the phone keeps. */
static void filter_rest(void) {
    FilterFile f = {0};
    if (filter_begin(&f, 1) == 0) filter_write(&f);
    free(f.data);
}

/* The file chosen: 0 none (the phone's own filter), 1 this one, 2 another ([filter_other]). */
static int filter_chosen(void) {
    char path[420], said[512];
    filter_other[0] = 0;
    if (pls_wanted) return pls_filter_on;
    if (filter_config(path, sizeof path) != 0) return 0;
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    /* Kept out of the folder, the app's copy of the config is read instead. */
    if (fd < 0 && bridge_active) fd = open(bridge_config, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return 0;
    ssize_t n = read(fd, said, sizeof said - 1);
    close(fd);
    while (n > 0 && (uint8_t)said[n - 1] <= ' ') n--;
    if (n <= 0) return 0;
    said[n] = 0;
    char *name = strrchr(said, '/');
    name = name ? name + 1 : said;
    if (strcmp(name, FILTER_FILE) == 0) return 1;
    if (strncmp(name, FILTER_PREFIX, strlen(FILTER_PREFIX)) == 0) name += strlen(FILTER_PREFIX);
    char *end = strstr(name, ".bin");
    if (end) *end = 0;
    snprintf(filter_other, sizeof filter_other, "%s", name);
    return 2;
}

/* Where the ranges are kept: beside this helper, with the firmware they are of. */
static int filter_memory(char *path, size_t size, char *firmware, size_t firmware_size) {
    char build[PROP_VALUE_MAX] = "", modem[PROP_VALUE_MAX] = "";
    ssize_t n = readlink("/proc/self/exe", path, size - 1);
    if (n <= 0 || (size_t)n + 8 >= size) return -1;
    path[n] = 0;
    strcat(path, ".filter");
    __system_property_get("gsm.version.baseband", modem);
    __system_property_get("ro.build.version.incremental", build);
    snprintf(firmware, firmware_size, "%s %s", modem, build);
    return modem[0] ? 0 : -1;
}

static void filter_recall(void) {
    char path[320], firmware[2 * PROP_VALUE_MAX + 2], line[256];
    memset(filter_range_count, 0, sizeof filter_range_count);
    filter_known = 0;
    if (filter_memory(path, sizeof path, firmware, sizeof firmware) != 0) return;
    FILE *f = fopen(path, "re");
    if (!f) return;
    if (fgets(line, sizeof line, f)) {
        line[strcspn(line, "\n")] = 0;
        if (strcmp(line, firmware) == 0) {
            unsigned kind, from, to;
            while (fscanf(f, "%u %x %x", &kind, &from, &to) == 3) {
                if (kind > 3 || filter_range_count[kind] >= 64 || from > to || to > 0xFFFF) continue;
                int k = filter_range_count[kind]++;
                filter_ranges_of[kind][k][0] = (uint16_t)from;
                filter_ranges_of[kind][k][1] = (uint16_t)to;
            }
            filter_known = filter_range_count[0] && filter_range_count[1] && filter_range_count[2] && filter_range_count[3];
        }
    }
    fclose(f);
}

static void filter_remember(void) {
    char path[320], firmware[2 * PROP_VALUE_MAX + 2];
    if (filter_memory(path, sizeof path, firmware, sizeof firmware) != 0) return;
    FILE *f = fopen(path, "we");
    if (!f) return;
    fprintf(f, "%s\n", firmware);
    for (int i = 0; i < 4; i++) for (int k = 0; k < filter_range_count[i]; k++) fprintf(f, "%d %x %x\n", i, filter_ranges_of[i][k][0], filter_ranges_of[i][k][1]);
    fclose(f);
}

/* Asked anew at the next start. */
static void filter_forget(void) {
    char path[320], firmware[2 * PROP_VALUE_MAX + 2];
    if (filter_memory(path, sizeof path, firmware, sizeof firmware) == 0) unlink(path);
}

/* The modem's answers in the log, to the numbers the file gave its requests. Runs with the lock held. Request 7 is
 * answered by the 20-byte header alone (no payload), so only the header bytes p[5], p[6] are needed. */
static void filter_answer(const uint8_t *p, int n) {
    if (filter_choice != 1 || n < 12) return;
    if (filter_asking && p[6] == 9 && n >= 24 && p[5] < 12 && p[5] % 6 >= 1 && p[5] % 6 <= 4) {
        int i = p[5] % 6 - 1;
        if (!filter_range_count[i]) filter_range_count[i] = ranges_in(p, n, filter_ranges_of[i], 64);
    } else if (!filter_asking && p[6] == 8) {
        filter_taken[p[5]] = 1;
        filter_8_seen++;
    }
}

/* With this file not in force. */
static const char *filter_idle_state(int chosen) {
    return chosen == 2 ? "other" : filter_unable || logger_fixed ? "unable" : access(FILTER_FOLDER "/" FILTER_FILE, F_OK) == 0 ? "phone" : "making";
}

/* Before the logger starts (or has just been found at work): what it is to pass to the modem, if this file is chosen. */
static void filter_prepare(int started) {
    if (agentless()) { order_prepare(started); return; }
    if (filter_over()) { filter_started = started; over_prepare(); return; }
    if (filter_none()) { filter_started = started; filter_state = "unable"; return; }
    int chosen = filter_chosen();
    memcpy(filter_named, filter_other, sizeof filter_named);
    filter_started = started;
    filter_since = mono_ms();
    filter_state = filter_idle_state(chosen);
    FilterFile f = {0};
    int asking = 0, bad = 0;
    filter_waiting = chosen == 1 && filter_begin(&f, 0) != 0;
    if (filter_waiting) {
        filter_state = filter_unable ? "unable" : "setting";
    } else if (chosen == 1) {
        filter_recall();
        if (filter_known) {
            int base = f.len;
            filter_due = filter_fill(&f);
            if (filter_due < 0) { f.len = base; filter_known = 0; memset(filter_range_count, 0, sizeof filter_range_count); }
        }
        asking = !filter_known;
        if (asking) bad = filter_ask(&f);
        if (!bad && filter_inject && filter_inject_len > 0) bad = filter_add(&f, filter_inject, filter_inject_len);
        if (!bad) bad = filter_write(&f);
        filter_state = bad ? "silent" : "setting";
        if (bad) note("%s: the file could not be written", "filter", 0, 0);
    }
    if (chosen != 1 && filter_auto < 2 && filter_auto_ready()) filter_state = "selecting";
    free(f.data);
    pthread_mutex_lock(&lock);
    filter_choice = chosen;
    filter_asking = asking || filter_waiting;
    memset(filter_taken, 0, sizeof filter_taken);
    filter_8_seen = 0;
    pthread_mutex_unlock(&lock);
}

/* The file is there to be chosen before anything else: at rest, with what the phone itself would use. */
static void filter_offer(int64_t mono) {
    if ((filter_unable && !filter_missing) || (!filter_waiting && access(FILTER_FOLDER "/" FILTER_FILE, F_OK) == 0)) return;
    FilterFile f = {0};
    if (filter_begin(&f, 1) == 0) {
        filter_unable = filter_missing = 0;
        if (filter_write(&f) != 0) { filter_unable = 1; note("%s: the file could not be written", "filter", 0, 0); }
    } else if (!filter_section_asked) {
        filter_section_asked = 1;
        filter_extracted = mono;
        mkdir(FILTER_FOLDER, 0775);
        logger_send(FILTER_SECTION);
    } else if (filter_section_asked == 1 && mono - filter_extracted > FILTER_SECTION_MS) {
        filter_section_asked = 2;
        filter_extracted = mono;
        logger_send("extract_default_filter_file");
    } else if (filter_section_asked == 2 && !filter_unable && mono - filter_extracted > FILTER_EXTRACT_MS) {
        filter_unable = filter_missing = 1;
        note("%s: the phone gives out no default one", "filter", 0, 0);
    }
    free(f.data);
}

/* No file of this helper's is chosen: the logger's Dynamic Settings are tried once, then it is a person's to choose. */
static void filter_select(int64_t mono, int chosen) {
    if (filter_auto == 0 && filter_auto_ready()) {
        if (!filter_auto_at) filter_auto_at = mono;
        if (mono - filter_auto_at >= FILTER_AUTO_MS) {
            filter_auto = 2;
            filter_auto_clean();
            note("%s: not selected automatically", "filter", 0, 0);
        } else {
            int sent = filter_auto_start();
            if (sent > 0) { filter_auto = 1; filter_auto_at = mono; note("%s: selecting automatically", "filter", 0, 0); }
            else if (sent < 0) { filter_auto = 2; note("%s: not selected automatically", "filter", 0, 0); }
        }
    } else if (filter_auto == 1 && mono - filter_auto_at >= FILTER_AUTO_MS) {
        filter_auto = 2;
        filter_auto_clean();
        note("%s: not selected automatically", "filter", 0, 0);
    }
    filter_state = filter_auto == 1 || (filter_auto == 0 && filter_auto_ready()) ? "selecting" : filter_idle_state(chosen);
}

/* Every couple of seconds while the log is read: 1 when the logger has to start over, with another file or another
 * content of this one. */
static int filter_tick(int64_t mono) {
    if (agentless()) { order_tick(mono); return 0; }
    if (mono - filter_looked < FILTER_LOOK_MS) return 0;
    filter_looked = mono;
    if (filter_over()) return over_tick(mono);
    if (filter_none()) return 0;
    filter_offer(mono);
    int chosen = filter_chosen();
    if (chosen == 1 && filter_auto == 1) {
        filter_auto = 2;
        filter_auto_clean();
    }
    if (chosen != filter_choice || strcmp(filter_other, filter_named)) {
        filter_retry = 0;
        note("%s: another choice (%d)", "filter", chosen, 0);
        if (filter_started) return 1;
        /* Somebody else's recording goes on; the logger itself sends a file that has changed. */
        filter_prepare(0);
        return 0;
    }
    if (filter_waiting) {
        FilterFile f = {0};
        int given = filter_begin(&f, 0) == 0;
        free(f.data);
        if (given && filter_started) return 1;
        if (given) filter_prepare(0);
    }
    if (chosen != 1) {
        filter_select(mono, chosen);
    } else if (filter_waiting && filter_unable) filter_state = "unable";
    if (filter_waiting || strcmp(filter_state, "setting")) return 0;
    int answered = 0, due = filter_asking ? 4 : filter_due;
    pthread_mutex_lock(&lock);
    if (filter_asking) for (int i = 0; i < 4; i++) answered += filter_range_count[i] > 0;
    else for (int i = 1; i <= due; i++) answered += filter_taken[i];
    pthread_mutex_unlock(&lock);
    if (answered < due) {
        if (last_data < 0 || mono - filter_since < FILTER_ANSWER_MS) return 0;
        // A start that got nothing back can be a logger that was just starting and missed the file, or ranges
        // remembered from another firmware state. Start over once with the same file; then ask the kinds again.
        if (answered == 0 && filter_retry == 0) {
            filter_retry = 1;
            note("%s: no answer, started over", "filter", 0, 0);
            return 1;
        }
        if (answered == 0 && filter_retry == 1 && !filter_asking) {
            filter_retry = 2;
            note("%s: no answer, asking again", "filter", 0, 0);
            filter_forget();
            filter_known = 0;
            memset(filter_range_count, 0, sizeof filter_range_count);
            filter_state = "setting";
            return 1;
        }
        note("%s: %d of %d answered", "filter", answered, due);
        if (!filter_asking && filter_8_seen) note("%s: %d type-8 answers seen", "filter", filter_8_seen, 0);
        filter_state = "silent";
        if (!filter_asking) filter_forget();
        filter_retry = 0;
        return 0;
    }
    filter_retry = 0;
    note(filter_asking ? "%s: %d kinds of IDs named" : "%s: %d ranges taken", "filter", due, 0);
    if (!filter_asking) { filter_state = "full"; return 0; }
    filter_remember();
    if (filter_started) return 1;
    filter_prepare(0);
    return 0;
}

/* ── What a run leaves to be done ─────────────────────────────────────────
 * The logger is the system's: once started it records on, several MB a second, until it is told to stop, and goes on by itself
 * after a restart of the phone (its start switches that on, its stop off). Stopping it and giving it back its settings is the
 * guard's: a process of its own that outlives the helper, however that went (the app killed, Shizuku stopped), and is told
 * over a pipe what is left to do.
 *
 * The two can go at once: with the phone, or with Android's debugging service, which ends all that was started through it as it
 * restarts (debugging or the USB mode switched, Wi-Fi gone under wireless debugging). So what is left to do stands in a file
 * too, one for each helper (RUN_NAME…). Both keep it locked while they live, and the guard removes it when it is through. One that
 * nobody keeps locked is of a run left behind: the next helper does what its guard would have ("Runs left behind" below). A phone
 * that is being shut down gives the time to do it before: some seconds from its word to the end of the processes. */
/* _BACK: it was stopped by hand, only its storage is to be given back; _DOWN: at once, the phone is being shut down. */
enum { GUARD_NOTHING, GUARD_STOP, GUARD_BACK, GUARD_SILENT, GUARD_SILENT_APP, GUARD_DOWN };
/* The commands of a start may still be on their way this long: a stop must not get ahead of them. */
#define GUARD_START_MS 5000
/* Those of a public recording and of its end are one more. */
#define GUARD_LENT_MS 3000
static int guard_fd = -1;
/* The logger closes its file this long after a stop. */
#define LEND_CLOSE_MS 2000
/* And a stop has not reached it when the file is still written after this long. */
#define RUN_CLOSE_MS 10000
/* The daemon's own words for its PLS mode ("An order in the daemon's PLS mode"); a test may talk to an older one. */
#ifndef QUIET_PATH
#define QUIET_PATH "silent_log_path"
#endif
#ifndef QUIET_START
#define QUIET_START "deep_start,3"
#endif
#ifndef QUIET_PAUSE
#define QUIET_PAUSE "deep_pause"
#endif
#ifndef QUIET_TREE
#define QUIET_TREE "debuglogger"
#endif
#ifndef QUIET_APP
#define QUIET_APP "com.debug.loggerui"
#endif
/* What a Helio's order needs to be ended by the guard, which is started before any of it is known: in memory both have. */
enum { LENT_NOT, LENT_ASKED, LENT_RECORDS, LENT_ENDING };
typedef struct { uint32_t order[5]; int agentless, ordered, lent, pls, quiet; char config[320], lent_log[320]; } OrderLeft;
static OrderLeft *order_left = NULL;
/* One for all apps with this helper: the phone has one logger. */
#ifndef RUN_FOLDER
#define RUN_FOLDER "/data/local/tmp"
#endif
#define RUN_NAME "efira-mtk-log."
#ifndef BOOT_ID
#define BOOT_ID "/proc/sys/kernel/random/boot_id"
#endif
/* What a file of these begins with; another number whenever the struct changes. */
static const char RUN_HEAD[16] = "efira-mtk-log 1";
typedef struct {
    char head[sizeof RUN_HEAD], boot[40];   /* boot: the phone's start it is of */
    int last, silent, waits;                /* what the guard was told last, and of the daemon's path; told to start, and no file yet */
    int64_t told, asked;                    /* when the logger was last told to start: by [mono_ms], and by the clock, s */
    char folder[80];                        /* the folder of its recording, by its name alone; the last one's while it waits */
    OrderLeft order;
} RunLeft;
static RunLeft *run_left = NULL;
static char run_path[sizeof RUN_FOLDER + 32] = "", run_boot[40] = "";
static int run_fd = -1;
/* [quiet]: the daemon has the path it was told, or forgot it as it laid out its memory there. */
enum { QUIET_KEPT = 1, QUIET_FORGOTTEN };
static void lend_remove(void);
static void redirect_restore(int by_app);
static void pls_clean(void);
static void pls_clear_files(void);
static void quiet_clean(void);
static const char *quiet_back(void);
static void rm_tree(const char *path);

static void read_boot(void) {
    int fd = open(BOOT_ID, O_RDONLY | O_CLOEXEC);
    ssize_t n = fd < 0 ? 0 : read(fd, run_boot, sizeof run_boot - 1);
    if (fd >= 0) close(fd);
    run_boot[n > 0 ? n : 0] = 0;
    run_boot[strcspn(run_boot, "\n")] = 0;
}

/* Writes down what has changed of it; -1 when it can't be. */
static int run_save(void) {
    static RunLeft saved;
    if (run_fd < 0 || !run_left || !memcmp(&saved, run_left, sizeof saved)) return 0;
    RunLeft now = *run_left;
    if (pwrite(run_fd, &now, sizeof now, 0) != (ssize_t)sizeof now) return -1;
    saved = now;
    return 0;
}

/* In memory for the guard, which is started before any of it is known, and in the file: that has its name only once it is
 * locked and whole. No file where there is no logger to be told anything (-pieces). */
static void run_begin(void) {
    run_left = mmap(NULL, sizeof *run_left, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
    if (run_left == MAP_FAILED) { run_left = NULL; return; }
    order_left = &run_left->order;
    memcpy(run_left->head, RUN_HEAD, sizeof run_left->head);
    memcpy(run_left->boot, run_boot, sizeof run_left->boot);
    if (!logger_app) return;
    char made[] = RUN_FOLDER "/.efira-mtk-log.XXXXXX";
    run_fd = mkostemp(made, O_CLOEXEC);
    if (run_fd < 0) return;
    snprintf(run_path, sizeof run_path, "%s/%s%s", RUN_FOLDER, RUN_NAME, strrchr(made, '.') + 1);
    if (flock(run_fd, LOCK_EX | LOCK_NB) == 0 && fchmod(run_fd, 0644) == 0 && run_save() == 0 && rename(made, run_path) == 0) return;
    unlink(made);
    close(run_fd);
    run_fd = -1;
    run_path[0] = 0;
}

/* Of a process that outlives the helper: none of its pipes and files but [kept], as the app would wait for their end. */
static void stand_apart(const int *kept, int n) {
    setsid();
    for (int fd = 3; fd < 256; fd++) {
        int keep = 0;
        for (int i = 0; i < n; i++) keep |= kept[i] == fd;
        if (!keep) close(fd);
    }
    signal(SIGTERM, SIG_IGN);
    signal(SIGINT, SIG_IGN);
    signal(SIGHUP, SIG_IGN);
    signal(SIGCHLD, SIG_DFL);
}

/* The commands that stop the logger in the mode it was put into, one after the other. */
static int run_stops(const char *commands[4], int quiet) {
    int n = 0;
    /* The daemon does neither of the two while a filter given by command is noted ("The filter of a PLS log"). */
    if (order_left && order_left->pls) commands[n++] = PLS_FREE;
    /* The app may take a recording it did not start itself for none. */
    if (quiet) commands[n++] = QUIET_PAUSE;
    if (quiet == QUIET_KEPT) commands[n++] = quiet_back();
    /* The app's word for setauto,0 and deep_pause: autostart goes off too, whatever mode was on. */
    commands[n++] = "stop";
    return n;
}

/* For "state": while the guard would stop a recording, the file of this run and the commands for it. */
static void run_told(Out *o) {
    const char *commands[5];
    int n = 0;
    if (!run_path[0] || run_left->last != GUARD_STOP) return;
    if (order_left->lent) commands[n++] = LOGGER_CLOSED;
    n += run_stops(commands + n, order_left->quiet);
    out_str(o, ",\"run\":");
    out_json(o, run_path);
    for (int i = 0; i < n; i++) {
        out_str(o, i ? "," : ",\"stops\":[");
        out_json(o, commands[i]);
    }
    out_str(o, "]");
}

/* Does what [order_left] and these tell; [recording]: a log goes on till then. */
static void run_end(int last, int silent, int64_t told, int recording) {
    int lent = order_left ? order_left->lent : LENT_NOT, quiet = order_left ? order_left->quiet : 0;
    int64_t early = told + GUARD_START_MS + (lent || quiet ? GUARD_LENT_MS : 0) - mono_ms();
    if (last == GUARD_STOP && early > 0) usleep((useconds_t)early * 1000);
    if (order_left && order_left->ordered) order_leave(recording);
    else if (order_left && order_left->config[0]) order_clear();
    if (lent == LENT_ASKED) logger_quit();
    if (lent) logger_command(LOGGER_CLOSED);
    if (last == GUARD_STOP) {
        const char *commands[4];
        if ((!order_left || (!order_left->agentless && !order_left->pls)) && !filter_over()) filter_rest();
        for (int i = 0, n = run_stops(commands, quiet); i < n; i++) logger_command(commands[i]);
    }
    if (lent) { usleep(LEND_CLOSE_MS * 1000); lend_remove(); }
    if (quiet) quiet_clean();
    if (last != GUARD_NOTHING && logger_public) logger_command(logger_storage(logger_public));
    if (silent) redirect_restore(silent == 2);
    if (order_left && order_left->pls) {
        usleep(3000 * 1000);
        pls_clean();
    }
}

/* Whether the recording in the folder of this name is over: its last file closed, or not written for long. One that can't be looked
 * at counts as over. */
static int run_over(const char *folder) {
    LogFile last;
    for (int i = 0; folder[0] && i < follow_dir_count; i++) {
        if (newest_of(follow_dirs[i], folder, &last, 0) && log_file_open(last.path) && time(NULL) - last.at < LIVE_S) return 0;
    }
    return 1;
}

/* Waits for that; 0 when it goes on all the same. */
static int run_closes(const char *folder) {
    for (int64_t until = mono_ms() + RUN_CLOSE_MS; !run_over(folder); usleep(200 * 1000)) if (mono_ms() > until) return 0;
    return 1;
}

static void start_guard(void) {
    int ends[2];
    run_begin();
    if (pipe2(ends, O_CLOEXEC) != 0) return;
    if (fork() == 0) {
        const int kept[] = {ends[0], run_fd};
        stand_apart(kept, 2);
        am_said[1] = -1;
        char last = GUARD_NOTHING, c;
        int silent = 0, down = 0;
        int64_t told = 0;
        while (!down) {
            ssize_t got = read(ends[0], &c, 1);
            if (got == 1) {
                if (c == GUARD_DOWN) down = 1;
                else if (c == GUARD_SILENT || c == GUARD_SILENT_APP) silent = c == GUARD_SILENT_APP ? 2 : 1;
                else { last = c; told = mono_ms(); }
            } else if (got == 0 || errno != EINTR) break;
        }
        if (gone_to) {
            execl(LOGGER_AM, "am", "broadcast", "--receiver-foreground", "--include-stopped-packages", "-n", gone_to, (char *)NULL);
            _exit(127);
        }
        /* The modem goes with the phone, and an order with it. */
        run_end(last, silent, down ? 0 : told, last != GUARD_BACK && !down);
        /* A stop that did not get through, or may have been before the start, is left to the next helper. */
        if (run_path[0] && (last != GUARD_STOP || (run_closes(run_left->folder) && !(down && run_left->waits)))) unlink(run_path);
        _exit(0);
    }
    close(ends[0]);
    guard_fd = ends[1];
}

static void guard_tell(char left) {
    if (run_left) {
        if (left == GUARD_SILENT || left == GUARD_SILENT_APP) run_left->silent = left == GUARD_SILENT_APP ? 2 : 1;
        else if (left != GUARD_DOWN) run_left->last = left;
        /* Each start makes a folder of its own; the recording before it may go on for a moment. */
        if (left == GUARD_STOP) { run_left->told = mono_ms(); run_left->asked = time(NULL); run_left->waits = 1; }
        run_save();
    }
    if (guard_fd >= 0 && write(guard_fd, &left, 1) != 1) { /* it is gone */ }
}

static LogFile file_now;

/* ── A modem without the agent, without root ──────────────────────────────
 * A Helio's log is the classic trace, read by md1_mdmlayout, which only root takes out of the modem's partition. The
 * logger copies the modem's database beside every log (MDDB_*.EDB), and what is needed is made out of that (mtk_mddb.h):
 * seconds, in a thread of its own while the log already comes, once per firmware (kept beside the helper). */
#define LAYOUT_WAIT_MS 20000
#define LAYOUT_LOOK_MS 700
/* Another number whenever what is written changes. */
#define LAYOUT_FORMAT 2
static char layout_path[336] = "", layout_head[2 * PROP_VALUE_MAX + 64] = "", layout_from[600] = "";
static int64_t layout_since = 0, layout_looked = 0;

/* The database beside the log being read: the longest MDDB_*.EDB that is whole. */
static int database_beside(char *out, size_t size) {
    char folder[320];
    snprintf(folder, sizeof folder, "%s", file_now.path);
    char *slash = strrchr(folder, '/');
    if (!slash) return -1;
    *slash = 0;
    DIR *dir = opendir(folder);
    if (!dir) return -1;
    off_t longest = 0;
    for (struct dirent *f; (f = readdir(dir)); ) {
        size_t n = strlen(f->d_name);
        /* "MDDB.META…" beside it holds other things. */
        if (n < 9 || strncmp(f->d_name, "MDDB_", 5) || strcmp(f->d_name + n - 4, ".EDB")) continue;
        char path[600];
        struct stat st;
        uint8_t head[4096];
        uint32_t at, len, unpacked;
        if (snprintf(path, sizeof path, "%s/%s", folder, f->d_name) >= (int)sizeof path || stat(path, &st) != 0 || st.st_size <= longest) continue;
        int fd = open(path, O_RDONLY | O_CLOEXEC);
        ssize_t got = fd < 0 ? -1 : read(fd, head, sizeof head);
        if (fd >= 0) close(fd);
        if (got < 256 || mddb_packed(head, (size_t)got, &at, &len, &unpacked) < 0 || (uint64_t)at + len > (uint64_t)st.st_size) continue;
        longest = st.st_size;
        snprintf(out, size, "%s", path);
    }
    closedir(dir);
    return longest ? 0 : -1;
}

/* Takes the layout into use: from here on the trace is read. */
static int layout_use(void) {
    FILE *f = fopen(layout_path, "re");
    char line[sizeof layout_head + 8] = "";
    if (!f) return -1;
    int same = fgets(line, sizeof line, f) != NULL;
    fclose(f);
    line[strcspn(line, "\n")] = 0;
    if (!same || strcmp(line, layout_head) || parse_layout(layout_path, 0) != 0) return -1;
    pthread_mutex_lock(&lock);
    clen = 0;
    classic = 1;
    pthread_mutex_unlock(&lock);
    layout_state = "ready";
    note("%s: %d OTA kinds, %d engineering messages", "layout", ota_kind_count, em_id_count);
    return 0;
}

static void layout_failed(const char *why) {
    layout_why = why;
    layout_state = "missing";
    note_text("layout", why);
}

static void *layout_make(void *unused) {
    (void)unused;
    char fresh[352];
    int64_t began = mono_ms();
    snprintf(fresh, sizeof fresh, "%s.new", layout_path);
    FILE *f = fopen(fresh, "we");
    if (!f) { layout_failed("what the modem's database tells cannot be written"); return NULL; }
    fprintf(f, "%s\n", layout_head);
    const char *why = mddb_layout(layout_from, f, wanted_message, &quit);
    int bad = ferror(f);
    bad |= fclose(f) != 0;
    if (why) { layout_failed(why); unlink(fresh); return NULL; }
    if (bad || rename(fresh, layout_path) != 0 || layout_use() != 0) { unlink(fresh); layout_failed("what the modem's database tells cannot be kept"); return NULL; }
    note("%s: made of the modem's database in %d ms", "layout", (int)(mono_ms() - began), 0);
    return NULL;
}

static void layout_tick(int64_t mono) {
    if (!agentless() || *layout_state == 'r' || *layout_state == 'm' || mono - layout_looked < LAYOUT_LOOK_MS) return;
    layout_looked = mono;
    if (!layout_since) layout_since = mono;
    if (!layout_path[0]) {
        char firmware[2 * PROP_VALUE_MAX + 2];
        if (filter_memory(layout_path, sizeof layout_path, firmware, sizeof firmware) != 0) snprintf(firmware, sizeof firmware, "%s", hw_name);
        char *dot = strrchr(layout_path, '.');
        if (!dot) { layout_failed("its place is not known"); return; }
        strcpy(dot, ".layout");
        snprintf(layout_head, sizeof layout_head, "###### %d %s", LAYOUT_FORMAT, firmware);
        if (layout_use() == 0) return;
    }
    if (database_beside(layout_from, sizeof layout_from) == 0) {
        layout_state = "making";
        pthread_t maker;
        if (pthread_create(&maker, NULL, layout_make, NULL) == 0) pthread_detach(maker);
        else layout_make(NULL);
    } else if (mono - layout_since > LAYOUT_WAIT_MS) {
        layout_failed("the phone's logger left no modem database beside its log");
    }
}

/* {"cmd":"layout"}: the text itself after {"ok":true,"bytes":N}. */
/* The modem's database beside the log, whole. */
static int write_database(int fd) {
    static const char none[] = "{\"ok\":false,\"error\":\"the phone's logger left no modem database beside its log\"}\n";
    char path[600];
    struct stat st;
    int from = file_now.path[0] && database_beside(path, sizeof path) == 0 ? open(path, O_RDONLY | O_CLOEXEC) : -1;
    if (from < 0 || fstat(from, &st) != 0 || st.st_size > (64 << 20)) {
        if (from >= 0) close(from);
        return write_all(fd, none, sizeof none - 1);
    }
    /* Read before a byte is promised: a file cut short would leave the app waiting. */
    char *data = malloc((size_t)st.st_size);
    size_t got = 0;
    for (ssize_t n; data && got < (size_t)st.st_size && (n = read(from, data + got, (size_t)st.st_size - got)) > 0; ) got += (size_t)n;
    close(from);
    int r;
    if (!data || got != (size_t)st.st_size) r = write_all(fd, none, sizeof none - 1);
    else {
        char head[64];
        int n = snprintf(head, sizeof head, "{\"ok\":true,\"bytes\":%zu}\n", got);
        r = write_all(fd, head, (size_t)n);
        if (r == 0) r = write_all(fd, data, got);
    }
    free(data);
    return r;
}

static int write_layout(int fd) {
    static const char none[] = "{\"ok\":false,\"error\":\"no layout\"}\n";
    int from = *layout_state == 'r' ? open(layout_path, O_RDONLY | O_CLOEXEC) : -1;
    struct stat st;
    char *text = NULL;
    if (from >= 0 && fstat(from, &st) == 0 && st.st_size > 0 && st.st_size < (16 << 20)) text = malloc((size_t)st.st_size);
    ssize_t got = text ? read(from, text, (size_t)st.st_size) : -1;
    if (from >= 0) close(from);
    int r;
    if (got <= 0) r = write_all(fd, none, sizeof none - 1);
    else {
        char head[64];
        int n = snprintf(head, sizeof head, "{\"ok\":true,\"bytes\":%zd}\n", got);
        r = write_all(fd, head, (size_t)n);
        if (r == 0) r = write_all(fd, text, (size_t)got);
    }
    free(text);
    return r;
}

/* ── A Helio's engineering messages ───────────────────────────────────────
 * Its modem reports neighbour cells, random access, MAC, the uplink or the registration only when that is ordered, and the
 * phone's own filter orders nothing. The logger's file can: beside filters it holds messages to be put into the modem
 * (command 0x0D), and one of them, from the logging task to L4C, has a byte for each of 1024 kinds of report. The numbers of
 * the message, its SAP and the tasks are the firmware's, out of its database (#EM_ORDER); those of the reports are the same
 * in all eleven firmwares compared (LR12A.R2 to LR13.R2), whose own md1_emfilter these frames equal byte for byte.
 *
 * An order stands until the modem restarts, whatever the logger does, and every 2 s of a recording the logger looks whether
 * the file chosen is there and new, and sends it beside what is in force. While it is not there, the phone's own filter is
 * taken. So the file is put only once the log flows and taken away when the reports come: a recording always begins with
 * the phone's filter, whoever starts it. The same file with no report ordered ends it.
 * Before Android 10, and in Samsung's phones, the choice lies where this user may write, and is made and undone here. Later the logger's app makes
 * it, as for a Dimensity: until then the file lies there to be chosen.
 *
 * An order lent a public log (v50). The app of Android 10 and 11 has no page to choose on, and the choice lies in the closed
 * folder. But the logger looks for it beside the log, wherever that is: told to record to the public storage, it takes one
 * this user made there. Before such a recording it warns the person of that storage, so it is begun only on request
 * ("order_start"). Once the reports come, the log goes on in the closed folder, the one on the public storage is deleted, and
 * the order stays in the modem until that restarts: it could only be ended the same way. So a log is first listened to for
 * reports ordered before.
 *
 * An order in the daemon's PLS mode (v82). From version 6.1 of the app on, where the choice lies in the closed folder too, no
 * log is lent: in that mode (deep_start,3) the daemon keeps the log in memory and looks for the choice under
 * silent_log_path, which it takes from this user on any load (set_storage_path is held to ro.vendor.customer_logpath). The
 * app hands both commands on as they are. So the recording is paused, the daemon started in that mode with the file chosen,
 * and once it has read the file the usual recording goes on: seconds, once after each start of the phone. The daemon keeps
 * that path until it next saves its memory, and between recordings, in that mode again, makes its folders there; so it is
 * told the logger's own folder before it goes on. */
#ifndef ORDER_AGAIN_MS
#define ORDER_AGAIN_MS 60000
#endif
/* A phone at rest reports nothing for minutes: an order once taken is repeated for a modem that may have restarted, and its
 * silence then tells nothing. */
#define ORDER_QUIET_MS 300000
/* The logger looks every 2 s: a file is left to it this long, whatever comes meanwhile. A report may also be the last of an
 * order ended before, or lie in the trace read since the start. */
#ifndef ORDER_SEEN_MS
#define ORDER_SEEN_MS 3000
#endif
#define ORDER_BYTES (42 + 1024)
static const uint16_t REPORTS[] = {
    0, 4, 5, 6, 11, 12, 950,                    /* 2G: selection, area, radio link, measurements, blocks, TBFs, antennas */
    70, 75, 76, 178, 201, 500, 503,             /* 3G: state, cell, neighbours, HSPA, antennas, active set, HS-DSCH cell */
    210, 249, 291, 334, 932, 943,               /* LTE: cells, carriers, PUSCH, identity, each transmission, uplink rate */
    276, 277, 278, 279, 285, 286, 280, 288, 358, /* random access, MAC, downlink blocks, the data's own rate */
    107, 251, 605, 610, 630,                    /* SIP, the registered cell, IMS registration, its P-CSCF, speech codec */
};
#ifndef ORDER_LISTEN_MS
#define ORDER_LISTEN_MS 12000
#endif
/* The person's answer is waited for this long; a refusal is not told. */
#ifndef LEND_ASK_MS
#define LEND_ASK_MS 45000
#endif
static enum { ORDER_DUE, ORDER_PUT, ORDER_IN_FORCE } order_state = ORDER_DUE;
static int64_t order_at = 0, order_next = 0;
/* When the logger was started, and since when its trace is read. */
static int64_t order_began = 0, order_since = 0;
/* The public recording did what it was for (1), or did not (-1); and that this was so the last time. */
static int lend_over = 0, lend_failed = 0;
/* The modem has taken the order: since this helper began, or since the phone did ([order_recall]). */
static int order_known = 0;

/* Reports ordered before come several times a second. */
#ifndef QUIET_LISTEN_MS
#define QUIET_LISTEN_MS 4000
#endif
/* The daemon looks at the choice as it starts and 2 s later, and is waited for this long. That it read the file to its end is
 * seen at once; what it says of it in the system's log is asked for this often, but a phone may take 15 s to answer. */
#define QUIET_ASK_MS 1000
#ifndef QUIET_HOLD_MS
#define QUIET_HOLD_MS 4500
#endif
/* A file read this soon was read by the storage itself, which looks at a new one: the daemon is told to start after two other
 * commands. Once read, the file is with the modem in this long. */
#define QUIET_OWN_MS 500
#define QUIET_GIVE_MS 300
/* A phone where it came to nothing this many times is left alone: each time costs seconds of the log. */
#define QUIET_TRIES 3
static enum { QUIET_NOT, QUIET_SENDS, QUIET_HOLDS } quiet_state = QUIET_NOT;
static int64_t quiet_at = 0, quiet_asked = 0, quiet_wall = 0, quiet_begun = 0, quiet_read = 0;
static int quiet_events = -1;
/* To be begun; made in this run already; its log is being judged by the reports. */
static int quiet_wanted = 0, quiet_made = 0, quiet_judged = 0;

/* An order made in a public log outlives this helper: when the phone was started is kept beside it. */
static int64_t phone_started(void) {
    struct timespec up;
    clock_gettime(CLOCK_BOOTTIME, &up);
    return (int64_t)time(NULL) - up.tv_sec;
}

static int order_memory(char *path, size_t size) {
    char firmware[2 * PROP_VALUE_MAX + 2];
    filter_memory(path, size, firmware, sizeof firmware);
    char *dot = strrchr(path, '.');
    if (!dot || strcmp(dot, ".filter")) return -1;
    strcpy(dot, ".order");
    return 0;
}

static void order_remember(void) {
    char path[320] = "";
    FILE *f = order_memory(path, sizeof path) == 0 ? fopen(path, "we") : NULL;
    if (!f) return;
    fprintf(f, "%lld\n", (long long)phone_started());
    fclose(f);
}

/* The clock may be set right by the network meanwhile. */
static int order_recall(void) {
    char path[320] = "";
    long long then = 0;
    FILE *f = order_memory(path, sizeof path) == 0 ? fopen(path, "re") : NULL;
    if (!f) return 0;
    int read = fscanf(f, "%lld", &then) == 1;
    fclose(f);
    return read && llabs(then - (long long)phone_started()) <= 120;
}

/* One SIM's order as a frame of the logger's file: AC DB CF E5, 0x40, the command, u16 length, the payload, 00 FF 04 00
 * 00 00, the sum of the payload's bytes and the sum of the four after the marker, a byte each. */
static int order_frame(uint8_t *out, const uint32_t *order, uint32_t l4c, int on) {
    memset(out, 0, 8 + ORDER_BYTES + 8);
    uint8_t *p = out + 8, *tail = p + ORDER_BYTES;
    wr32le(out, 0xE5CFDBACu);
    out[4] = 0x40;
    out[5] = 0x0D;
    wr16le(out + 6, ORDER_BYTES);
    p[0] = 2;
    p[1] = 0x10;
    p[3] = 0x18;
    wr16le(p + 5, (uint16_t)order[2]);
    wr16le(p + 7, (uint16_t)l4c);
    wr16le(p + 9, (uint16_t)order[1]);
    wr32le(p + 11, order[0]);
    /* The parameters: a head of 4 bytes with their length, then the table. */
    wr32le(p + 15, 4 + 1024);
    wr32le(p + 21, 4 + 1024);
    p[38] = 1;
    wr16le(p + 40, 4 + 1024);
    if (on) for (size_t i = 0; i < sizeof REPORTS / sizeof REPORTS[0]; i++) p[42 + REPORTS[i]] = 1;
    tail[1] = 0xFF;
    tail[2] = 4;
    for (int i = 0; i < ORDER_BYTES; i++) tail[6] = (uint8_t)(tail[6] + p[i]);
    tail[7] = (uint8_t)(out[4] + out[5] + out[6] + out[7]);
    return 8 + ORDER_BYTES + 8;
}

static int order_write(const uint32_t *order, int on) {
    static const uint8_t head[8] = {0xCD, 0xAB, 0x54, 0x24, 2, 0, 0, 0};
    uint8_t frame[8 + ORDER_BYTES + 8];
    FilterFile f = {0};
    int bad = filter_add(&f, head, sizeof head);
    for (int sim = 0; sim < 2; sim++) if (order[3 + sim]) bad |= filter_add(&f, frame, order_frame(frame, order, order[3 + sim], on));
    if (!bad) bad = filter_write(&f);
    free(f.data);
    return bad;
}

/* The choice where this user may make it: names the file, or nothing again. */
static void order_choose(const char *config, int ours) {
    int fd = open(config, O_WRONLY | O_TRUNC | O_CLOEXEC);
    if (fd < 0) return;
    if (ours && write(fd, FILTER_PATH, sizeof FILTER_PATH - 1) < 0) { /* seen by the reports that do not come */ }
    close(fd);
}

/* The file is gone, and so is the choice if it was made here. */
static void order_clear(void) {
    unlink(FILTER_FOLDER "/" FILTER_FILE);
    if (!order_left || !order_left->config[0]) return;
    order_choose(order_left->config, 0);
    rmdir(FILTER_FOLDER);   /* an empty one was made for this file */
}

/* Ends the order, if a recording still goes on to carry that. Run by the guard. */
static void order_leave(int recording) {
    if (recording && order_write(order_left->order, 0) == 0) {
        if (order_left->config[0]) order_choose(order_left->config, 1);
        usleep(ORDER_SEEN_MS * 1000);
    }
    order_clear();
}

/* ── The filter over the phone's own ──────────────────────────────────────
 * For a Dimensity in a Samsung phone. A file chosen during a recording is sent over what is in force, so this one holds
 * requests alone: the phone's own set stands, nothing is started over, and once the modem has taken them the choice and the
 * file are gone again. Every recording thus begins with the phone's own set, whoever starts it, and has these IDs to its end. */
#define OVER_EMPTY_MS 6000
static enum { OVER_DUE, OVER_SENT, OVER_DONE } over_state = OVER_DUE;
static int over_failed = 0;

static void over_prepare(void) {
    char config[320];
    /* Left by a helper that was killed in the midst of it: at a start it would be all the modem gets. */
    if (filter_chosen() == 1 && filter_config(config, sizeof config) == 0) { order_choose(config, 0); unlink(FILTER_FOLDER "/" FILTER_FILE); }
    over_state = over_failed ? OVER_DONE : OVER_DUE;
    filter_state = over_failed ? "silent" : "making";
}

/* The questions about the ID ranges, or the IDs on in the ranges known. */
static int over_send(int asking, const char *config) {
    static const uint8_t head[8] = {0xCD, 0xAB, 0x54, 0x24, 2, 0, 0, 0};
    FilterFile f = {0};
    int bad = filter_add(&f, head, sizeof head);
    if (!bad && asking) bad = filter_ask(&f);
    else if (!bad) bad = (filter_due = filter_fill(&f)) < 0;
    pthread_mutex_lock(&lock);
    filter_choice = 1;
    filter_asking = asking;
    if (asking) memset(filter_range_count, 0, sizeof filter_range_count);
    memset(filter_taken, 0, sizeof filter_taken);
    pthread_mutex_unlock(&lock);
    if (!bad) bad = filter_write(&f);
    free(f.data);
    if (bad || !order_left) { note("%s: the file could not be written", "filter", 0, 0); return -1; }
    snprintf(order_left->config, sizeof order_left->config, "%s", config);
    order_choose(config, 1);
    filter_since = mono_ms();
    filter_state = "setting";
    over_state = OVER_SENT;
    return 0;
}

static void over_end(const char *state) {
    order_clear();
    if (order_left) order_left->config[0] = 0;
    filter_state = state;
    over_state = OVER_DONE;
}

/* 1 when the logger has to start over. */
static int over_tick(int64_t mono) {
    char config[320];
    if (over_state == OVER_DONE) {
        /* The modem's own filter gone with it, the phone's comes back with another recording: once. */
        if (over_failed != 1 || last_data < 0 || mono - last_data < OVER_EMPTY_MS) return 0;
        over_failed = 2;
        return filter_started;
    }
    if (over_state == OVER_DUE) {
        if (!records_seen()) return 0;
        if (!filter_config_mine(config, sizeof config)) { filter_state = "unable"; return 0; }
        if (filter_chosen() == 2) { filter_state = "other"; return 0; }
        if (!filter_by_name()) {
            if (!strstr(hw_name, "MOLY.NR15")) { filter_state = "unable"; return 0; }
            frame_kind = 0x10;
        }
        filter_recall();
        if (over_send(!filter_known, config) != 0) over_end("unable");
        return 0;
    }
    int answered = 0, due = filter_asking ? 4 : filter_due;
    pthread_mutex_lock(&lock);
    if (filter_asking) for (int i = 0; i < 4; i++) answered += filter_range_count[i] > 0;
    else for (int i = 1; i <= due; i++) answered += filter_taken[i];
    pthread_mutex_unlock(&lock);
    if (answered < due) {
        if (mono - filter_since < FILTER_ANSWER_MS) return 0;
        note("%s: %d of %d answered", "filter", answered, due);
        if (!filter_asking) filter_forget();
        over_failed = 1;
        over_end("silent");
        return 0;
    }
    note(filter_asking ? "%s: %d kinds of IDs named" : "%s: %d ranges taken", "filter", due, 0);
    if (!filter_asking) { over_end("full"); return 0; }
    filter_remember();
    filter_config(config, sizeof config);
    if (over_send(0, config) != 0) over_end("unable");
    return 0;
}

/* When a report that comes only when ordered last did. */
static int64_t order_answered(void) {
    int64_t at = 0;
    pthread_mutex_lock(&lock);
    for (int i = 0; i < em_count; i++) for (int k = 0; k < ORDER_SIGN_COUNT; k++) if (order_signs[k] && ems[i].msg == order_signs[k] && ems[i].at > at) at = ems[i].at;
    pthread_mutex_unlock(&lock);
    return at;
}

static void order_prepare(int started) {
    filter_started = started;
    filter_state = "making";
    order_state = ORDER_DUE;
    order_next = 0;
    order_began = mono_ms();
    order_since = 0;
    if (order_left) order_left->agentless = 1;
    if (started && filter_chosen() == 1) unlink(FILTER_FOLDER "/" FILTER_FILE);
}

/* The choice is out of reach: an order made before is told by its reports, and without one a public log is offered. */
static void order_listen(int64_t mono) {
    if (order_answered() >= order_began) {
        order_state = ORDER_IN_FORCE;
        note("%s: the reports ordered before come", "filter", 0, 0);
        filter_state = "full";
        lend_failed = 0;
        if (!order_known) order_remember();
        order_known = 1;
    } else if (order_known || (order_known = order_recall())) {
        filter_state = "full";
    } else if (mono - order_since > ORDER_LISTEN_MS) {
        filter_state = lend_failed ? "silent" : "once";
    }
}

/* The choice under the path given: [file], and the folders down to it. */
static int quiet_choose(const char *file) {
    char path[420];
    mkdir(pls_parent, 0777);
    mkdir(pls_base, 0777);
    if (snprintf(path, sizeof path, "%s/" QUIET_TREE, pls_base) >= (int)sizeof path) return -1;
    mkdir(path, 0777);
    if (snprintf(path, sizeof path, "%s/" QUIET_TREE "/mdlog1_config", pls_base) >= (int)sizeof path) return -1;
    mkdir(path, 0777);
    if (snprintf(path, sizeof path, "%s/" QUIET_TREE "/mdlog1_config/filter_config", pls_base) >= (int)sizeof path) return -1;
    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0664);
    if (fd < 0) return -1;
    int bad = write(fd, file, strlen(file)) != (ssize_t)strlen(file);
    return close(fd) != 0 || bad ? -1 : 0;
}

/* The folder of the logs themselves: what the daemon saves goes straight into the path, and the source is gone even if that
 * could not be written. */
static const char *quiet_back(void) {
    static char command[400];
    snprintf(command, sizeof command, "%s,%s", QUIET_PATH, follow_dirs[0]);
    return command;
}

/* Folders of the daemon's there show that it still has the path, from a helper that did not take it back. */
static int quiet_kept(void) {
    char path[420];
    return snprintf(path, sizeof path, "%s/" QUIET_TREE, pls_base) < (int)sizeof path && access(path, F_OK) == 0;
}

static void quiet_clean(void) {
    char path[420];
    /* A Helio's order; a file with filters stays to be chosen. */
    if (!order_left || order_left->agentless) {
        unlink(FILTER_FOLDER "/" FILTER_FILE);
        rmdir(FILTER_FOLDER);   /* an empty one was made for this file */
    }
    pls_clear_files();
    if (snprintf(path, sizeof path, "%s/" QUIET_TREE, pls_base) < (int)sizeof path) rm_tree(path);
    rmdir(pls_base);
    rmdir(pls_parent);
    if (order_left) order_left->quiet = 0;
}

/* How often in a row it came to nothing with this firmware and helper; [now] >= 0 is kept as that number. */
static int quiet_misses(int now) {
    static int known = -1;
    char path[320], firmware[2 * PROP_VALUE_MAX + 2], line[2 * PROP_VALUE_MAX + 32], whose[2 * PROP_VALUE_MAX + 32];
    if (now < 0 && known >= 0) return known;
    if (now >= 0) known = now;
    int placed = filter_memory(path, sizeof path, firmware, sizeof firmware) == 0;
    char *dot = placed ? strrchr(path, '.') : NULL;
    if (!dot) return known = known < 0 ? 0 : known;
    strcpy(dot, ".quiet");
    snprintf(whose, sizeof whose, "%s %s", VERSION, firmware);
    if (now == 0) { unlink(path); return 0; }
    FILE *f = fopen(path, now > 0 ? "we" : "re");
    if (now > 0) {
        if (f) { fprintf(f, "%s\n%d\n", whose, now); fclose(f); }
        return known;
    }
    known = 0;
    if (f && fgets(line, sizeof line, f)) {
        line[strcspn(line, "\n")] = 0;
        if (strcmp(line, whose) || fscanf(f, "%d", &known) != 1) known = 0;
    }
    if (f) fclose(f);
    return known;
}

static int quiet_able(void) {
    return logger_app && !strcmp(logger_app, QUIET_APP) && !logger_lends && !redirect_ok && !bridge_active && !pls_wanted && quiet_misses(-1) < QUIET_TRIES;
}

/* A recording of this helper's with the choice out of reach: 1 while the order is this way's to make or is in force. */
static int quiet_tick(int64_t mono) {
    if (!quiet_made && !quiet_able()) return 0;
    if (order_answered() >= order_began) {
        order_state = ORDER_IN_FORCE;
        if (quiet_made) quiet_misses(0);
        note(quiet_judged ? "%s: the reports ordered come" : "%s: the reports ordered before come", "filter", 0, 0);
        filter_state = "full";
        quiet_judged = 0;
        if (!order_known) order_remember();
        order_known = 1;
        return 1;
    }
    if (order_known || (order_known = order_recall())) { filter_state = "full"; return 1; }
    if (quiet_judged) {
        filter_state = "setting";
        if (mono - order_since <= FILTER_ANSWER_MS) return 1;
        quiet_judged = 0;
        quiet_misses(quiet_misses(-1) + 1);
        note("%s: no report came", "filter", 0, 0);
    }
    /* Not again in this run: the reports may still come, from a phone that was at rest. */
    if (quiet_made) return 0;
    if (mono - order_since > QUIET_LISTEN_MS) { filter_state = "setting"; quiet_wanted = 1; }
    return 1;
}

static void order_tick(int64_t mono) {
    if (mono - filter_looked < (order_state == ORDER_PUT ? FOLLOW_LOOK_MS : FILTER_LOOK_MS)) return;
    filter_looked = mono;
    if (*layout_state != 'r') { if (!strcmp(layout_state, "missing")) filter_state = "unable"; return; }
    if (!order_left || !em_order[0]) { filter_state = "unable"; return; }
    if (!order_since) order_since = mono;
    int chosen = filter_chosen();
    if (order_state == ORDER_PUT) {
        int came = order_answered() >= order_at;
        if (mono - order_at < (came ? ORDER_SEEN_MS : FILTER_ANSWER_MS)) return;
        order_clear();
        int taken = came || order_known;
        order_state = taken ? ORDER_IN_FORCE : ORDER_DUE;
        order_next = mono + (came || !order_known ? ORDER_AGAIN_MS : ORDER_QUIET_MS);
        if (strcmp(filter_state, taken ? "full" : "silent")) note(taken ? "%s: the reports ordered come" : "%s: no report came", "filter", 0, 0);
        if (came) order_known = 1;
        if (order_left->lent) { if (came) order_remember(); lend_over = came ? 1 : -1; return; }
        filter_state = taken ? "full" : "silent";
        return;
    }
    /* A modem that restarted has forgotten the order. */
    if (order_state == ORDER_IN_FORCE) {
        if (mono - order_answered() < ORDER_AGAIN_MS) return;
        order_state = ORDER_DUE;
        order_began = order_since = mono;
    }
    if (mono < order_next) return;
    /* Where this user may choose, a choice of this file is its own, if only left by a helper that was killed. */
    char config[sizeof order_left->config] = "";
    if (chosen == 2 || !filter_config_mine(config, sizeof config)) config[0] = 0;
    if (chosen == 1 && filter_auto == 1) { filter_auto = 2; filter_auto_clean(); }
    if (chosen != 1 && !config[0]) {
        if (filter_none()) { filter_state = "unable"; return; }
        /* The logger makes the file of the choice as it starts. */
        if (order_left->lent) { if (mono - order_since > FILTER_ANSWER_MS) lend_over = -1; return; }
        if (logger_lends && filter_started) { order_listen(mono); return; }
        if (chosen == 0 && filter_started && quiet_tick(mono)) return;
        if (chosen == 0 && !logger_fixed && access(FILTER_FOLDER "/" FILTER_FILE, F_OK) != 0 && order_write(em_order, 1) != 0) filter_unable = 1;
        filter_select(mono, chosen);
        return;
    }
    memcpy(order_left->order, em_order, sizeof em_order);
    snprintf(order_left->config, sizeof order_left->config, "%s", config);
    order_left->ordered = 1;
    if (order_write(em_order, 1) != 0) {
        note("%s: the file could not be written", "filter", 0, 0);
        filter_state = "unable";
        order_next = mono + ORDER_AGAIN_MS;
        return;
    }
    if (config[0]) order_choose(config, 1);
    order_state = ORDER_PUT;
    order_at = mono;
    if (!order_known && strcmp(filter_state, "silent")) filter_state = "setting";
}

/* FOLLOW_WAIT: no file came, and one may still be started by hand or by the next broadcast. */
static enum { FOLLOW_LOOK, FOLLOW_ASKED, FOLLOW_WAIT, FOLLOW_READ } follow_state = FOLLOW_LOOK;
/* When the logger is to be asked once more; 0 for not. */
static int64_t follow_again = 0;
static int file_fd = -1, file_ended = 0;
/* The file left behind when the logger was started over: closed, it is still the newest one for a moment. */
static ino_t file_left = 0;
static int64_t file_at = 0, follow_since = 0, follow_looked = 0, follow_grew = 0;
static uint8_t *pack;
static int pack_len = 0, in_blocks = 0;

/* ── The logger's files through its app (without root) ────────────────────
 * Some firmwares keep the shell user out of the logger's folder (`folder_shut`), while the logger's own app still reads
 * and writes it. The helper then has that app copy the growing log into shared storage, where the shell user reads it.
 * The app runs a command named in a Dynamic Settings file for a broadcast, as its own user: the same way the helper
 * chooses its filter. One small script there copies the newest log in pieces, keeping the same name and the head of a
 * file recorded before, and the logger's filter config beside it. The helper reads the copy as if it were the folder;
 * it starts the script on each broadcast and the script ends its short turn itself (the app's command runs to its end).
 * What the copy holds is removed when the helper leaves or starts again. */
static void rm_tree(const char *path) {
    struct stat st;
    if (lstat(path, &st) != 0) return;
    if (S_ISDIR(st.st_mode)) {
        DIR *dir = opendir(path);
        if (dir) {
            for (struct dirent *e; (e = readdir(dir)); ) {
                if (!strcmp(e->d_name, ".") || !strcmp(e->d_name, "..")) continue;
                char child[520];
                if (snprintf(child, sizeof child, "%s/%s", path, e->d_name) < (int)sizeof child) rm_tree(child);
            }
            closedir(dir);
        }
        rmdir(path);
    } else {
        unlink(path);
    }
}

static void bridge_cleanup(void) {
    rm_tree(bridge_root);
    unlink(bridge_ds);
}

/* A Dynamic Settings file for the logger's app: header and XML, each byte through the affine map its decoder reverses. */
static int bridge_dynamic_put(const char *path, const char *xml) {
    static const char head[] = "dynamic settings V1.0";
    size_t hn = sizeof head - 1, xn = strlen(xml), n = hn + xn;
    unsigned char *buf = malloc(n);
    if (!buf) return -1;
    memcpy(buf, head, hn);
    memcpy(buf + hn, xml, xn);
    for (size_t i = 0; i < n; i++) {
        unsigned x = buf[i];
        x = (x * 5 + 3) & 255;
        x = (x * 3 + 10) & 255;
        x = (x * 7 + 25) & 255;
        buf[i] = (unsigned char)x;
    }
    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    int bad = fd < 0 || write_all(fd, (const char *)buf, n) != 0;
    if (fd >= 0) bad |= close(fd) != 0;
    free(buf);
    return bad ? -1 : 0;
}

static int bridge_script_make(const char *src) {
    int fd = open(bridge_script, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (fd < 0) return -1;
    static const char head[] =
        "#!/system/bin/sh\n"
        "SRC='";
    static const char mid[] =
        "'\nROOT='";
    static const char body[] =
        "'\nLOG=\"$ROOT/log\"\n"
        "STATE=\"$ROOT/state\"\n"
        "BUSY=\"$ROOT/busy\"\n"
        "CFG=\"${SRC}_config/filter_config\"\n"
        "[ -d \"$ROOT\" ] || exit 0\n"
        ": > \"$ROOT/ran\" 2>/dev/null || exit 0\n"
        "echo $$ > \"$BUSY\" 2>/dev/null || exit 0\n"
        "trap 'rm -f \"$BUSY\"' EXIT\n"
        "mkdir -p \"$LOG\" 2>/dev/null || exit 0\n"
        "exec >/dev/null 2>&1\n"
        "ino=; src=; dst=; off=0\n"
        "[ -f \"$STATE\" ] && read ino src dst off < \"$STATE\"\n"
        "i=0\n"
        "while [ $i -lt 12 ]; do\n"
        "    i=$((i + 1))\n"
        "    [ -d \"$ROOT\" ] || break\n"
        "    if [ -r \"$CFG\" ]; then\n"
        "        if [ ! -f \"$ROOT/filter_config\" ] || ! cmp -s \"$CFG\" \"$ROOT/filter_config\"; then\n"
        "            cat \"$CFG\" > \"$ROOT/filter_config\"\n"
        "        fi\n"
        "    else\n"
        "        rm -f \"$ROOT/filter_config\"\n"
        "    fi\n"
        "    newest=\n"
        "    for f in \"$SRC\"/*/*.muxz.tmp \"$SRC\"/*/*.muxz; do\n"
        "        [ -f \"$f\" ] || continue\n"
        "        case \"${f##*/}\" in *_data.muxz|*_data.muxz.tmp|cpcrash_*|Bootup_*) continue ;; esac\n"
        "        if [ -z \"$newest\" ] || [ \"$f\" -nt \"$newest\" ]; then newest=\"$f\"; fi\n"
        "    done\n"
        "    if [ -n \"$newest\" ]; then\n"
        "        set -- $(stat -c '%i %s' \"$newest\" 2>/dev/null)\n"
        "        if [ $# -eq 2 ]; then\n"
        "            ni=$1; nsize=$2\n"
        "            if [ \"$ni\" != \"$ino\" ]; then\n"
        "                if [ -n \"$src\" ] && [ -f \"$src\" ] && [ -f \"$dst\" ]; then\n"
        "                    set -- $(stat -c '%i %s' \"$src\" 2>/dev/null)\n"
        "                    if [ $# -eq 2 ] && [ \"$1\" = \"$ino\" ] && [ \"$2\" -gt \"$off\" ]; then\n"
        "                        tail -c +$((off + 1)) \"$src\" | head -c 4194304 >> \"$dst\"\n"
        "                    fi\n"
        "                fi\n"
        "                rel=${newest#\"$SRC\"/}\n"
        "                ddir=\"$LOG/${rel%/*}\"\n"
        "                ndst=\"$LOG/$rel\"\n"
        "                if mkdir -p \"$ddir\"; then\n"
        "                    rm -f \"$ndst\"\n"
        "                    if [ \"$nsize\" -gt 4194304 ] && [ \"${newest%.muxz.tmp}\" != \"$newest\" ]; then\n"
        "                        head -c 4096 \"$newest\" > \"$ndst\"\n"
        "                        start=$((nsize - 2097152))\n"
        "                        [ $start -lt 4096 ] && start=4096\n"
        "                        tail -c +$((start + 1)) \"$newest\" | head -c 2097152 >> \"$ndst\"\n"
        "                        noff=$nsize\n"
        "                    else\n"
        "                        cat \"$newest\" > \"$ndst\"\n"
        "                        noff=$(stat -c %s \"$ndst\" 2>/dev/null)\n"
        "                        [ -n \"$noff\" ] || noff=0\n"
        "                    fi\n"
        "                    ino=$ni; src=$newest; dst=$ndst; off=$noff\n"
        "                    echo \"$ino $src $dst $off\" > \"$STATE\"\n"
        "                fi\n"
        "            elif [ -f \"$dst\" ]; then\n"
        "                if [ \"${newest%.muxz.tmp}\" != \"$newest\" ] && [ \"${dst%.muxz.tmp}\" = \"$dst\" ]; then\n"
        "                    ndst=\"${dst%.tmp}\"\n"
        "                    if mv \"$dst\" \"$ndst\" 2>/dev/null; then dst=$ndst; fi\n"
        "                fi\n"
        "                [ \"$src\" = \"$newest\" ] || src=$newest\n"
        "                if [ \"$nsize\" -gt \"$off\" ]; then\n"
        "                    before=$(stat -c %s \"$dst\" 2>/dev/null)\n"
        "                    [ -n \"$before\" ] || before=0\n"
        "                    tail -c +$((off + 1)) \"$newest\" | head -c 4194304 >> \"$dst\"\n"
        "                    after=$(stat -c %s \"$dst\" 2>/dev/null)\n"
        "                    [ -n \"$after\" ] || after=$before\n"
        "                    got=$((after - before))\n"
        "                    [ $got -gt 0 ] && off=$((off + got))\n"
        "                fi\n"
        "                echo \"$ino $src $dst $off\" > \"$STATE\"\n"
        "            fi\n"
        "        fi\n"
        "    fi\n"
        "    sleep 0.25\n"
        "done\n"
        "rm -f \"$BUSY\"\n";
    int bad = write_all(fd, head, sizeof head - 1) != 0 || write_all(fd, src, strlen(src)) != 0 ||
              write_all(fd, mid, sizeof mid - 1) != 0 || write_all(fd, bridge_root, strlen(bridge_root)) != 0 ||
              write_all(fd, body, sizeof body - 1) != 0;
    bad |= close(fd) != 0;
    return bad ? -1 : 0;
}

/* Sets up the copy; 0 when the logger's app may make it. */
static int bridge_setup(int64_t mono) {
    const char *src = follow_dir_count ? follow_dirs[0] : NULL;
    if (!src || !src[0] || !logger_app || strcmp(logger_app, "com.debug.loggerui") != 0) return -1;
    if (strpbrk(src, "'\n\r") || strpbrk(bridge_root, "'\n\r\"&<>")) return -1;
    char source[200];
    snprintf(source, sizeof source, "%s", src);
    size_t n = strlen(source);
    while (n > 1 && source[n - 1] == '/') source[--n] = 0;
    if (strchr(source, '*')) return -1;
    bridge_cleanup();
    if (mkdir(bridge_root, 0777) != 0) return -1;
    if (bridge_script_make(source) != 0) { bridge_cleanup(); return -1; }
    char xml[640];
    snprintf(xml, sizeof xml,
             "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
             "<EfiraLogSettings>\n"
             "  <Category name=\"Efira\">\n"
             "    <Group name=\"Log\">\n"
             "      <Command id=\"sync\" name=\"Sync\" ui_type=\"button\" cmd_type=\"adb shell\" "
             "button_action=\"adb shell sh %s\"/>\n"
             "    </Group>\n"
             "  </Category>\n"
             "</EfiraLogSettings>\n", bridge_script);
    if (strpbrk(bridge_script, "\"&<>") || bridge_dynamic_put(bridge_ds, xml) != 0) { bridge_cleanup(); return -1; }
    bridge_active = 1;
    bridge_confirmed = 0;
    bridge_at = mono;
    bridge_shot = bridge_idle_at = 0;
    note("bridge: %s", "the logger's app copies its files", 0, 0);
    return 0;
}

/* The newest file of the copy; [folder_error] stays what the direct folder said. */
static int bridge_newest(LogFile *out) {
    int error = folder_error, files = folder_files;
    int found = newest_in(bridge_logs, out, 0);
    folder_error = error;
    folder_files = files;
    return found;
}

static int newest_log(LogFile *out) {
    return bridge_active ? bridge_newest(out) : newest_file(out);
}

/* Removes copied files of a log the helper left behind. */
static void bridge_prune(const char *keep) {
    if (!bridge_active) return;
    DIR *dir = opendir(bridge_logs);
    if (!dir) return;
    for (struct dirent *e; (e = readdir(dir)); ) {
        if (e->d_name[0] == '.') continue;
        char folder[420];
        if (snprintf(folder, sizeof folder, "%s/%s", bridge_logs, e->d_name) >= (int)sizeof folder) continue;
        DIR *sub = opendir(folder);
        if (!sub) continue;
        for (struct dirent *f; (f = readdir(sub)); ) {
            if (f->d_name[0] == '.') continue;
            char path[600];
            if (snprintf(path, sizeof path, "%s/%s", folder, f->d_name) < (int)sizeof path && strcmp(path, keep) != 0) unlink(path);
        }
        closedir(sub);
        rmdir(folder);
    }
    closedir(dir);
}

#define BRIDGE_CONFIRM_MS 6000
#define BRIDGE_BUSY_MS 12000
/* Keeps the app copying while the helper lives: one turn at a time (the app's command runs to its end). */
static void bridge_pump(int64_t mono) {
    if (!bridge_active) return;
    struct stat st;
    if (stat(bridge_ran, &st) == 0) {
        if (!bridge_confirmed) {
            bridge_confirmed = 1;
            note("bridge: %s", "its app runs it", 0, 0);
        }
    } else if (!bridge_confirmed && mono - bridge_at > BRIDGE_CONFIRM_MS) {
        note("bridge: %s", "the logger's app did not run it", 0, 0);
        bridge_active = 0;
        bridge_failed = 1;
        bridge_cleanup();
        return;
    }
    if (stat(bridge_busy, &st) == 0) {
        bridge_idle_at = 0;
        if (wall_ms() - ((int64_t)st.st_mtime * 1000 + st.st_mtim.tv_nsec / 1000000) > BRIDGE_BUSY_MS) unlink(bridge_busy);
        return;
    }
    int64_t gap = bridge_confirmed ? 150 : 800;
    if (bridge_shot && mono - bridge_shot < gap) return;
    /* Idle this long: a command queued right behind this one starts in the meantime, and does not add another. */
    if (!bridge_idle_at) { bridge_idle_at = mono; return; }
    if (mono - bridge_idle_at < 150) return;
    bridge_idle_at = 0;
    bridge_shot = mono;
    logger_dynamic("execute_dynamic_settings_command_CLICK", BRIDGE_TARGET);
}

/* ── The logger's files in shared storage (without root) ──────────────────
 * Where the firmware keeps the shell user out of the logger's folder, the daemon behind it may still take a path from
 * this user: silent_log_path,<base> has it write <base>/debuglogger/mdlog1 (and its _config) instead, without the
 * customer-load check that holds set_storage_path to /data. The request is one NUL-terminated line on a connection of
 * its own to the daemon's abstract socket; the answer is "<command>,<value>". The helper sends it once when the direct
 * folder cannot be opened, stops any recording still on the old path, starts the logger again after 3 s and reads the
 * shared folder like any other (the app already lists it). The daemon is given /data back after the stop, also by the
 * guard when this helper went away. */
static int emd_ask_once(const char *command, int timeout_ms, char *reply, size_t reply_size, int *err, const char **step) {
    *err = 0;
    *step = "socket";
    reply[0] = 0;
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) { *err = errno; return -1; }
    struct sockaddr_un a;
    memset(&a, 0, sizeof a);
    a.sun_family = AF_UNIX;
    size_t n = strlen(emd_socket);
    if (n > sizeof a.sun_path - 2) { *err = ENAMETOOLONG; close(fd); return -1; }
    memcpy(a.sun_path + 1, emd_socket, n);
    *step = "connect";
    if (connect(fd, (struct sockaddr *)&a, (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + n)) < 0) {
        *err = errno;
        close(fd);
        return -1;
    }
    *step = "write";
    size_t total = strlen(command) + 1, sent = 0;
    while (sent < total) {
        ssize_t w = write(fd, command + sent, total - sent);
        if (w > 0) { sent += (size_t)w; continue; }
        if (w < 0 && errno == EINTR) continue;
        *err = w < 0 ? errno : EIO;
        close(fd);
        return -1;
    }
    *step = "read";
    size_t got = 0;
    int64_t until = mono_ms() + timeout_ms, heard = 0;
    while (got < reply_size - 1) {
        int64_t now = mono_ms();
        int left = (int)(until - now);
        if (left <= 0) {
            if (got) break;
            *err = ETIMEDOUT;
            *step = "timeout";
            close(fd);
            return -1;
        }
        if (got && now - heard >= EMD_QUIET_MS) break;
        int wait = got ? (int)(heard + EMD_QUIET_MS - now) : (left < 200 ? left : 200);
        if (wait > left) wait = left;
        if (wait < 0) wait = 0;
        struct pollfd pf = {fd, POLLIN, 0};
        int ready = poll(&pf, 1, wait);
        if (ready < 0) {
            if (errno == EINTR) continue;
            *err = errno;
            *step = "poll";
            close(fd);
            return -1;
        }
        if (ready == 0) continue;
        ssize_t r = read(fd, reply + got, reply_size - 1 - got);
        if (r > 0) {
            got += (size_t)r;
            heard = mono_ms();
            if (memchr(reply, 0, got)) break;
            continue;
        }
        if (r == 0) break;
        if (errno != EINTR) {
            *err = errno;
            *step = "read";
            close(fd);
            return -1;
        }
    }
    close(fd);
    reply[got] = 0;
    if (!got) { *step = "no answer"; return -1; }
    return 0;
}

static void redirect_paths(void) {
    size_t n = strlen(redirect_base);
    while (n > 1 && redirect_base[n - 1] == '/') redirect_base[--n] = 0;
    snprintf(redirect_dir, sizeof redirect_dir, "%s/debuglogger/mdlog1", redirect_base);
    snprintf(redirect_cmd, sizeof redirect_cmd, "silent_log_path,%s", redirect_base);
    snprintf(redirect_set_cmd, sizeof redirect_set_cmd, "set_storage_path,%s", redirect_base);
    snprintf(pls_parent, sizeof pls_parent, "%s/%s", redirect_base, PLS_FOLDER);
    snprintf(pls_base, sizeof pls_base, "%s/%s", pls_parent, PLS_LEAF);
    snprintf(pls_cmd, sizeof pls_cmd, "silent_log_path,%s", pls_base);
}

static void redirect_accept(int by_app) {
    redirect_ok = 1;
    redirect_by_app = by_app;
    if (!by_app) {
        redirect_step = "accepted";
        redirect_errno = 0;
    }
    redirect_wait = mono_ms() + REDIRECT_WAIT_MS;
    follow_dir = redirect_dir;
    int have = 0;
    for (int i = 0; i < follow_dir_count; i++) if (!strcmp(follow_dirs[i], redirect_dir)) have = 1;
    if (!have && follow_dir_count < MAX_FOLDERS) follow_dirs[follow_dir_count++] = redirect_dir;
    char parent[300], config[300];
    snprintf(parent, sizeof parent, "%s/debuglogger", redirect_base);
    snprintf(config, sizeof config, "%s_config", redirect_dir);
    redirect_mkdir_errno = 0;
    mkdir(redirect_base, 0777);
    if (mkdir(parent, 0777) != 0 && errno != EEXIST) redirect_mkdir_errno = errno;
    if (mkdir(redirect_dir, 0777) != 0 && errno != EEXIST && !redirect_mkdir_errno) redirect_mkdir_errno = errno;
    if (mkdir(config, 0777) != 0 && errno != EEXIST && !redirect_mkdir_errno) redirect_mkdir_errno = errno;
    note("redirect: %s", by_app ? "the logger's app is told to write in shared storage" : "the logger is told to write in shared storage", 0, 0);
    guard_tell(by_app ? GUARD_SILENT_APP : GUARD_SILENT);
    logger_send("stop");
}

static void redirect_try(int64_t mono) {
    (void)mono;
    if (redirect_tried) return;
    redirect_tried = 1;
    redirect_step = "socket";
    redirect_errno = 0;
    redirect_reply[0] = 0;
    int err = 0;
    const char *step = "socket";
    int asked = emd_ask_once(redirect_cmd, REDIRECT_ASK_MS, redirect_reply, sizeof redirect_reply, &err, &step);
    redirect_errno = err;
    redirect_step = step;
    if (asked == 0) {
        size_t cl = strlen(redirect_cmd);
        const char *value = NULL;
        if (!strncmp(redirect_reply, redirect_cmd, cl) && redirect_reply[cl] == ',') value = redirect_reply + cl + 1;
        else if (!strncmp(redirect_reply, "silent_log_path,", 16) && !strchr(redirect_reply + 16, ',')) value = redirect_reply + 16;
        char said[64] = "";
        if (value) snprintf(said, sizeof said, "%s", value);
        for (size_t i = strlen(said); i > 0 && (unsigned char)said[i - 1] <= ' '; i--) said[i - 1] = 0;
        if (!strcmp(said, "1")) {
            redirect_accept(0);
            return;
        }
        redirect_step = "answer";
    }
    /* The daemon's socket is closed to the shell user: its app sends the same command to the daemon itself. */
    if (logger_app && !strcmp(logger_app, "com.debug.loggerui")) {
        redirect_app_tried = 1;
        redirect_app_sent = logger_command_result(redirect_cmd, redirect_app_result, sizeof redirect_app_result);
        if (redirect_app_sent) {
            /* Twice: the app's socket to the daemon may be the stale end of the previous request. */
            char again[sizeof redirect_app_result];
            if (!logger_command_result(redirect_cmd, again, sizeof again)) redirect_app_sent = 0;
            else usleep(500000);
        }
        if (redirect_app_sent) {
            redirect_accept(1);
            return;
        }
    }
    char why[360];
    if (redirect_errno) snprintf(why, sizeof why, "%s: %s (errno %d)", redirect_step, strerror(redirect_errno), redirect_errno);
    else if (redirect_reply[0]) snprintf(why, sizeof why, "%s: %.150s", redirect_step, redirect_reply);
    else snprintf(why, sizeof why, "%s", redirect_step);
    if (redirect_app_tried) {
        size_t used = strlen(why);
        snprintf(why + used, sizeof why - used, "; app: %s", redirect_app_result[0] ? redirect_app_result : "no answer");
    }
    note_text("redirect", why);
}

static void redirect_restore(int by_app) {
    char command[64] = "silent_log_path," REDIRECT_RESTORE;
    if (by_app) {
        char result[160];
        usleep(500000);
        logger_command_result(command, result, sizeof result);
        usleep(500000);
        logger_command_result(command, result, sizeof result);
    } else {
        char reply[128];
        int err = 0;
        const char *step = "";
        emd_ask_once(command, 1500, reply, sizeof reply, &err, &step);
    }
}

/* The modem's names out of a file's head. */
static void read_names(int fd) {
    uint8_t h[1024];
    ssize_t n = pread(fd, h, sizeof h, 0);
    for (int i = 4; i + 3 <= n && memcmp(h + i, "MUZ\x1a", 4) != 0; ) {
        int len = rd16le(h + i + 1);
        if (i + 3 + len > n) break;
        /* As the agent's answer has them: the software first. */
        char *into = h[i] == 0xA1 ? hw_name : h[i] == 0xA0 ? sw_name : NULL;
        if (into) snprintf(into, sizeof hw_name, "%.*s", len, (const char *)h + i + 3);
        i += 3 + len;
    }
}

/* The flush of the file at hand, whose command had been passed on at [sent] ("The moment of a flush" above). */
static void read_flush(int fd, int64_t sent) {
    uint8_t h[1024];
    ssize_t n = pread(fd, h, sizeof h, 0);
    flush_at.told = 0;
    flush_at.sent = sent;
    for (int i = 4; i + 3 <= n && memcmp(h + i, "MUZ\x1a", 4) != 0; i += 3 + rd16le(h + i + 1)) {
        if (h[i] != 5 || rd16le(h + i + 1) < 12 || i + 15 > n) continue;
        flush_at.second = (int64_t)rd32le(h + i + 3) * 1000 - wall_ms() + mono_ms();
        flush_at.count = rd32le(h + i + 11);
        flush_at.told = 1;
    }
}

/* What a file holds when it is opened was not made now: it is looked through to its end for the delay of its newest
 * record, a recording's own first file until past its beginning, and then read from the start. */
#define LOOK_MS 3000
static int64_t look_since = 0, look_from = 0;
static int64_t look_frames = 0, look_frames_bad = 0, look_blocks_bad = 0;

static void look_begin(void) {
    if (log_clock.counted) { log_before = log_clock.count; log_has_before = 1; }
    log_clock = LOG_CLOCK_NEW;
    clock_known = 0;
    flush_at.n = 0;
    log_known = log_left = 0;
    memset(&log_start, 0, sizeof log_start);
    if (file_at > 0) log_start.begins = -1;
    log_looking = follow_nr;
    look_since = mono_ms();
    look_from = file_at;
    look_frames = frames_total;
    look_frames_bad = frames_bad;
    look_blocks_bad = file_blocks_bad;
}

static int look_over(void) { return pieces || log_start.begins || mono_ms() - look_since > LOOK_MS; }

static void look_end(void) {
    log_looking = 0;
    if (log_start.counted) {
        log_left = left_before(&log_start);
        log_known = (int64_t)(int32_t)(log_start.last - log_start.resumed) * COUNT_US / 1000;
        if (!flush_clock(log_start.last, log_known)) {
            clock_offset = came_ms() - log_known;
            clock_known = 1;
        }
        if (start_held(&log_start) >= HELD_MS) note("%s: goes back %d s before the start", "log", (int)(start_held(&log_start) / 1000), 0);
    }
    file_at = look_from;
    pack_len = 0;
    in_blocks = 0;
    feed_anew();
    frames_total = look_frames;
    frames_bad = look_frames_bad;
    file_blocks_bad = look_blocks_bad;
}

/* The name of the folder [f] lies in: one for each start of the logger, however many files it writes. */
static void recording_name(const LogFile *f, char *name, size_t size) {
    const char *end = strrchr(f->path, '/'), *from = end;
    while (from && from > f->path && from[-1] != '/') from--;
    snprintf(name, size, "%.*s", end ? (int)(end - from) : 0, end ? from : "");
}

static int open_file(const LogFile *f, int joined) {
    int fd = open(f->path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    if (file_fd >= 0) close(file_fd);
    file_fd = fd;
    file_now = *f;
    if (run_left && filter_started) { recording_name(f, run_left->folder, sizeof run_left->folder); run_left->waits = 0; }
    if (!bridge_active) follow_dir = file_now.folder;
    bridge_prune(file_now.path);
    if (file_ended) { error_text[0] = 0; if (over_state == OVER_DONE && !over_failed) over_state = OVER_DUE; }   /* recorded again */
    file_at = joined && f->size > JOIN_BYTES ? f->size - JOIN_BYTES : 0;
    file_ended = 0;
    pack_len = 0;
    in_blocks = 0;
    follow_grew = mono_ms();
    if (follow_state != FOLLOW_READ) filter_since = follow_grew;
    if (follow_state != FOLLOW_READ || log_looking) look_begin();
    static int sized = 0;
    if (logger_app && !strcmp(logger_app, LOGGER_BEFORE) && !sized++) logger_send("set_total_log_size_1000");
    if (!hw_name[0]) read_names(fd);
    return 0;
}

/* Unpacks the whole blocks read so far. */
static void unpack(void) {
    static uint8_t *out;
    if (!out && !(out = malloc(BLOCK_MAX))) return;
    int at = 0;
    while (at < pack_len) {
        if (!in_blocks) {
            int begins = 0;
            while (at < pack_len && (begins = blocks_begin(pack + at, pack_len - at)) == 0) at++;
            if (begins != 1) break;
            in_blocks = 1;
        }
        int size = block_at(pack + at, pack_len - at);
        if (size < 0 || size > pack_len - at) break;
        int n = size ? unpack_block(pack + at + 6, size - 6, out, BLOCK_MAX) : -1;
        if (n < 0) { file_blocks_bad++; in_blocks = 0; blocks_anew(); at++; continue; }
        feed(out, n);
        at += size;
    }
    if (at > 0) { memmove(pack, pack + at, (size_t)(pack_len - at)); pack_len -= at; }
    else if (pack_len == PACK_BYTES) { pack_len = 0; in_blocks = 0; }
}

/* Reads what the file has grown by, up to a little over READ_MOST; how much. */
#define READ_MOST (8 << 20)
static int64_t read_file(void) {
    int64_t read_now = 0;
    while (read_now < READ_MOST) {
        ssize_t got = pread(file_fd, pack + pack_len, (size_t)(PACK_BYTES - pack_len), file_at);
        if (got <= 0) {
            if (!log_looking || !look_over()) break;
            look_end();
            continue;
        }
        file_at += got;
        pack_len += (int)got;
        read_now += got;
        unpack();
    }
    return read_now;
}

static int records_seen(void) {
    for (int i = 0; i < rec_count; i++) if (recs[i].type == 0x11) return 1;
    return 0;
}

/* ── The logger's files through its PLS flushes (without root) ───────────
 * On a customer load the daemon keeps set_storage_path at /data, so its SD mode writes there however silent_log_path
 * is set. The PLS mode (setauto,3, deep_start,3) takes silent_log_path as the folder a log_flush copies its file to; the
 * daemon's StopPolling clears the flag the path sets, so the path is sent again for every flush: it is read only there, so
 * log_flush goes first and the path while the daemon waits for the log's end; before the first flush, or after one without
 * a file, the path goes first. The copy lies <base>/efira-mtk/mdlog1/MDLog1_*.muxz (flat, complete files only); the helper reads and deletes each one and
 * schedules the next flush. On leaving the guard stops the logger, which switches autostart off, and gives /data back. */
static int logger_pinned(void) {
    char v[PROP_VALUE_MAX] = "";
    __system_property_get("ro.vendor.customer_logpath", v);
    return v[0] != 0;
}

/* The newest finished file of the logger in [pls_base]; .muxz.tmp is not one. */
static int pls_newest(LogFile *out) {
    DIR *dir = opendir(pls_base);
    if (!dir) return 0;
    int found = 0;
    for (struct dirent *e; (e = readdir(dir)); ) {
        if (e->d_name[0] == '.') continue;
        const char *end = strstr(e->d_name, ".muxz");
        if (!end || strcmp(end, ".muxz") != 0 || !log_file_name(e->d_name)) continue;
        LogFile now;
        struct stat st;
        if (snprintf(now.path, sizeof now.path, "%s/%s", pls_base, e->d_name) >= (int)sizeof now.path) continue;
        if (stat(now.path, &st) != 0 || !S_ISREG(st.st_mode)) continue;
        now.ino = st.st_ino;
        now.size = st.st_size;
        now.at = st.st_mtim.tv_sec;
        now.ns = st.st_mtim.tv_nsec;
        snprintf(now.folder, sizeof now.folder, "%s", pls_parent);
        if (!found || now.at > out->at || (now.at == out->at && now.ns > out->ns)) *out = now;
        found = 1;
    }
    closedir(dir);
    return found;
}

static void pls_clear_files(void) {
    DIR *dir = opendir(pls_base);
    if (!dir) return;
    for (struct dirent *e; (e = readdir(dir)); ) {
        if (e->d_name[0] == '.') continue;
        char path[420];
        struct stat st;
        if (snprintf(path, sizeof path, "%s/%s", pls_base, e->d_name) < (int)sizeof path && lstat(path, &st) == 0 && S_ISREG(st.st_mode)) unlink(path);
    }
    closedir(dir);
}

static void pls_clean(void) {
    pls_clear_files();
    char tree[420];
    if (snprintf(tree, sizeof tree, "%s/debuglogger", pls_base) < (int)sizeof tree) rm_tree(tree);
}

static void pls_watch(void) {
    if (pls_events < 0) pls_events = inotify_init1(IN_NONBLOCK | IN_CLOEXEC);
    if (pls_events >= 0 && inotify_add_watch(pls_events, pls_base, IN_MOVED_TO) < 0) { close(pls_events); pls_events = -1; }
}

static void pls_read_events(void) {
    _Alignas(struct inotify_event) char buf[4096];
    for (ssize_t got; pls_events >= 0 && (got = read(pls_events, buf, sizeof buf)) > 0; ) {
        for (ssize_t at = 0; at < got; ) {
            const struct inotify_event *e = (const struct inotify_event *)(buf + at);
            const char *end = e->len ? strstr(e->name, ".muxz") : NULL;
            if (end && !end[5] && log_file_name(e->name)) pls_named = 1;
            at += (ssize_t)(sizeof *e + e->len);
        }
    }
}

static void pls_setup(void) {
    pls_wanted = 1;
    follow_dir = pls_parent;
    if (order_left) order_left->pls = 1;
    mkdir(pls_parent, 0777);
    mkdir(pls_base, 0777);
    pls_clean();
    pls_watch();
    pls_named = 0;
    pls_phase = 0;
    pls_reading = 0;
    pls_seen_ino = 0;
    pls_seen_size = 0;
    filter_auto = 2;
    pthread_mutex_lock(&lock);
    filter_choice = 0;
    filter_asking = 0;
    filter_started = 0;
    pthread_mutex_unlock(&lock);
    filter_state = "unable";
    pls_filter_on = 1;
    note("pls: %s", "the logger's flush files are read in shared storage", 0, 0);
}

/* ── The filter of a PLS log ─────────────────────────────────────────────
 * On a customer load every flush points the daemon at /data again, where this user can't write a choice. A thread of the
 * daemon looks every 2 s for the file chosen, beginning at the start, and once it had one and finds none it gives the modem
 * the small PLS_PS_ONLY: a choice made before the start holds until the second look. It does nothing while it never found
 * one. So the choice is there only between its first two looks, for a command that gives the modem the chosen filter at once
 * (the daemon's log tells when the thread begins: 12 to 27 ms after deep_start, once 2 s after it):
 *  start · (first look) · filter_config written · meta_mdfilter,0 · pull_mdlog_stop · filter_config gone · first flush
 * After meta_mdfilter the daemon answers deep_start, deep_pause (so the app's stop too), setauto and set_storage_path
 * without doing them, until pull_mdlog_stop, which does nothing else. A start gives the modem the small set first, so the
 * filter is given after each. Whether it held is seen in the daemon's log. */
enum { GIVE_NOTHING, GIVE_STARTED, GIVE_LOOKED, GIVE_SETTLES, GIVE_SENT, GIVE_DONE };
static int pls_giving = GIVE_NOTHING;
static int64_t pls_give_at = 0, pls_held_at = 0, pls_look_at = 0;
static int64_t pls_started_wall = 0;    /* when the start was sent */
static int pls_again = 0;               /* another start: 1 once the flush asked for is read, 2 the logger is pausing */
static int64_t pls_again_at = 0;
static int pls_lost = 0;                /* times in a row the daemon gave another filter after this one */
static int pls_said = -1;               /* logcat's output, read as it comes */
static pid_t pls_said_by = 0;
static int64_t pls_said_since = 0;
static char pls_said_line[1024];
static int pls_said_len = 0;
static int pls_said_looks = 0;          /* the thread has begun, by the lines read */
/* Older daemons name the file in a line of its own before they say it was sent: it is this helper's, and it was. */
static int pls_said_named = 0, pls_said_given = 0;

static int pls_choice(int there) {
    char path[420];
    if (snprintf(path, sizeof path, "%s/debuglogger", pls_base) >= (int)sizeof path) return -1;
    mkdir(path, 0777);
    if (snprintf(path, sizeof path, "%s/debuglogger/mdlog1_config", pls_base) >= (int)sizeof path) return -1;
    mkdir(path, 0777);
    if (filter_config(path, sizeof path) != 0) return -1;
    if (!there) return unlink(path);
    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0664);
    if (fd < 0) return -1;
    int bad = write(fd, FILTER_PATH, sizeof FILTER_PATH - 1) != (ssize_t)sizeof FILTER_PATH - 1;
    return close(fd) != 0 || bad ? -1 : 0;
}

/* The daemon runs as this user. */
static int daemon_pid(void) {
    DIR *dir = opendir("/proc");
    int found = 0;
    if (!dir) return 0;
    for (struct dirent *e; !found && (e = readdir(dir)); ) {
        int pid = atoi(e->d_name);
        char path[64], name[32] = "";
        if (pid <= 0) continue;
        snprintf(path, sizeof path, "/proc/%d/comm", pid);
        int fd = open(path, O_RDONLY | O_CLOEXEC);
        if (fd < 0) continue;
        if (read(fd, name, sizeof name - 1) > 0 && !strncmp(name, "emdlogger", 9)) found = pid;
        close(fd);
    }
    closedir(dir);
    return found;
}

static void pls_said_close(void) {
    if (pls_said >= 0) close(pls_said);
    pls_said = -1;
    if (pls_said_by > 0) kill(pls_said_by, SIGKILL);
    pls_said_by = 0;
}

/* Its lines since [wall], or its last ones. */
static void pls_ask_daemon(int64_t mono, int64_t wall) {
    int ends[2];
    char of[32], from[32];
    pls_said_len = pls_said_looks = pls_said_named = pls_said_given = 0;
    if (wall) snprintf(from, sizeof from, "%lld.%03d", (long long)(wall / 1000), (int)(wall % 1000));
    else snprintf(from, sizeof from, "800");
    int daemon = daemon_pid();
    if (daemon) snprintf(of, sizeof of, "--pid=%d", daemon);
    else snprintf(of, sizeof of, "-vthreadtime");
    if (pipe2(ends, O_CLOEXEC | O_NONBLOCK) != 0) return;
    pid_t pid = fork();
    if (pid == 0) {
        int null = open("/dev/null", O_RDWR | O_CLOEXEC);
        dup2(null, 0);
        dup2(null, 2);
        fcntl(ends[1], F_SETFL, 0);
        dup2(ends[1], 1);
        execl(LOGCAT, "logcat", "-d", wall ? "-T" : "-t", from, of, "-s", "EMDLOGGER1", (char *)NULL);
        _exit(127);
    }
    close(ends[1]);
    if (pid < 0) { close(ends[0]); return; }
    pls_said = ends[0];
    pls_said_by = pid;
    pls_said_since = mono;
}

/* The filter the daemon gave last: 1 this helper's, 0 another, −1 none of late, −2 not read yet. */
static int pls_daemon_said(int64_t mono) {
    static int told = 0;
    char chunk[8192];
    for (;;) {
        ssize_t got = read(pls_said, chunk, sizeof chunk);
        if (got < 0 && errno == EINTR) continue;
        if (got < 0) {
            if (mono - pls_said_since < 10000) return -2;
            pls_said_close();
            return -1;
        }
        if (got == 0) break;
        for (ssize_t i = 0; i < got; i++) {
            if (chunk[i] != '\n') { if (pls_said_len < (int)sizeof pls_said_line - 1) pls_said_line[pls_said_len++] = chunk[i]; continue; }
            pls_said_line[pls_said_len] = 0;
            pls_said_len = 0;
            const char *sent = strstr(pls_said_line, "filter successfully sent:");
            const char *named = strstr(pls_said_line, "filter path:");
            if (strstr(pls_said_line, "Detect filter thread started")) pls_said_looks = 1;
            if (named) pls_said_named = strstr(named, FILTER_FILE) != NULL;
            if (strstr(pls_said_line, "filter successfully sent")) pls_said_given |= pls_said_named;
            if (sent) { snprintf(pls_said_last, sizeof pls_said_last, "%s", sent); told = 1; }
        }
    }
    pls_said_by = 0;
    pls_said_close();
    int any = told;
    told = 0;
    return !any ? -1 : strstr(pls_said_last, FILTER_FILE) != NULL;
}

/* From the start to the filter: 1 while no flush may be asked for. */
static int pls_give(int64_t mono) {
    static const char *const commands[] = {"meta_mdfilter,0", PLS_FREE};
    switch (pls_giving) {
    case GIVE_STARTED:
        if (logger_gap_busy()) return 1;
        pls_give_at = pls_look_at = mono;
        pls_giving = GIVE_LOOKED;
        return 1;
    case GIVE_LOOKED:
        if (pls_said >= 0) {
            if (pls_daemon_said(mono) == -2) return 1;
            pls_look_at = mono + PLS_LOOK_MS;
        } else if (mono >= pls_look_at) {
            pls_ask_daemon(mono, pls_started_wall);
            return 1;
        }
        if (!pls_said_looks && mono - pls_give_at < PLS_LOOKS_MS) return 1;
        pls_give_at = mono;
        pls_giving = GIVE_SETTLES;
        return 1;
    case GIVE_SETTLES:
        if (mono - pls_give_at < PLS_SETTLE_MS) return 1;
        if (pls_choice(1) != 0 || logger_run_gap(commands, 2, 0, 0) != 0) {
            note("%s: the choice could not be written", "filter", 0, 0);
            pls_choice(0);
            pls_filter_on = filter_choice = 0;
            filter_state = "unable";
            pls_giving = GIVE_NOTHING;
            pls_next_at = mono;
            return 0;
        }
        pls_giving = GIVE_SENT;
        pls_give_at = 0;
        return 1;
    case GIVE_SENT:
        if (logger_gap_busy()) return 1;
        if (!pls_give_at) pls_give_at = mono;
        if (mono - pls_give_at < PLS_GIVE_MS) return 1;
        pls_choice(0);
        pls_giving = GIVE_DONE;
        filter_since = pls_next_at = mono;
        pls_held_at = mono + PLS_HELD_MS;
        return 0;
    default:
        return 0;
    }
}

/* Whether what was given is answered and still in force; another start where it is not. */
static void pls_filter_tick(int64_t mono) {
    if (pls_giving != GIVE_DONE || !pls_filter_on || pls_again) return;
    if (filter_tick(mono)) { pls_again = 1; return; }
    if (pls_said >= 0) {
        int said = pls_daemon_said(mono);
        if (said == -2) return;
        if (said == 0) {
            if (++pls_lost < 3) {
                note("%s: the logger gave its own after it, started over (%d)", "filter", pls_lost, 0);
                pls_again = 1;
            } else {
                note("%s: the logger keeps its own", "filter", 0, 0);
                pls_filter_on = filter_choice = 0;
                filter_state = "unable";
            }
        } else if (said == 1 && mono - filter_since > 60000) pls_lost = 0;
        return;
    }
    if (mono < pls_held_at) return;
    pls_held_at = mono + PLS_HELD_EVERY_MS;
    pls_ask_daemon(mono, 0);
}

/* The logger is told to write files as well: it may be set to the memory or to USB. */
static int follow_second = 0;
static void logger_start(void);

static void pls_switch(int64_t mono) {
    (void)mono;
    if (pls_wanted) return;
    pls_setup();
    logger_start();
}

static void logger_start(void) {
    const char *commands[6];
    int n = 0;
    follow_again = 0;
    follow_no_file = 0;
    if (redirect_ok && logger_app && !pls_wanted && logger_pinned()) pls_setup();
    if (pls_wanted) {
        follow_state = FOLLOW_ASKED;
        follow_since = mono_ms();
        follow_no_file = follow_closed = follow_asking = 0;
        error_text[0] = 0;
        if (file_fd >= 0) { close(file_fd); file_fd = -1; }
        feed_anew();
        pls_reading = 0;
        pls_phase = 0;
        pls_seen_ino = 0;
        pls_seen_size = 0;
        pls_start_at = follow_since;
        pls_next_at = follow_since + PLS_FIRST_MS;
        filter_auto = 2;
        pls_choice(0);
        pls_said_close();
        pls_again = 0;
        filter_prepare(1);
        if (filter_waiting || strcmp(filter_state, "setting")) { pls_filter_on = filter_choice = 0; filter_state = "unable"; }
        const char *pls_commands[] = {PLS_FREE, pls_cmd, "set_storage_path,/data", "setauto,3", "deep_start,3"};
        logger_gap_wait();
        pls_started_wall = wall_ms();
        pls_said_looks = 0;
        pls_giving = logger_run_gap(pls_commands, 5, 0, 0) == 0 && pls_filter_on ? GIVE_STARTED : GIVE_NOTHING;
        guard_tell(GUARD_STOP);
        return;
    }
    filter_prepare(1);
    if (redirect_ok) {
        /* The app's own start sends set_storage_path,/data before deep_start: start the daemon with the
         * commands it sends, but with the shared path, and silent_log_path last. */
        if (redirect_by_app) {
            commands[n++] = redirect_set_cmd;
            commands[n++] = redirect_cmd;
        }
        commands[n++] = "setauto,2";
        commands[n++] = "deep_start,2";
    } else {
        /* Kept out of the closed folder, this user reads the public one. */
        if ((logger_public && !folder_shut()) || (order_left && order_left->lent)) commands[n++] = LOGGER_CLOSED;
        if (order_left && order_left->lent) order_left->lent = LENT_ENDING;
        if (order_left && order_left->quiet) commands[n++] = QUIET_PAUSE;
        if (order_left && order_left->quiet == QUIET_KEPT) commands[n++] = quiet_back();
        if (follow_second) commands[n++] = "switch_modem_log_mode_2";
        commands[n++] = "start";
    }
    logger_run(commands, n);
    guard_tell(GUARD_STOP);
    follow_state = FOLLOW_ASKED;
    follow_since = mono_ms();
}

/* The clock goes on from file to file. The first one, and one after a long pause, is looked through before it is read, for
 * the delay of its newest record: what it holds from before is not of now. */
#define PLS_PAUSE_MS 8000
static void pls_look(void) {
    past_due = 0;   /* what it holds from before the pause was not missed */
    look_begin();
    log_looking = 1;
    log_start.begins = -1;   /* the logger's requests in it do not mark a beginning */
    again_begin(1);
}

static void pls_begin(int64_t since_last) {
    if (log_looking || !log_clock.counted || since_last > PLS_PAUSE_MS) { pls_look(); return; }
    again_begin(0);
    flush_clock(log_clock.count, log_clock.at);
}

/* None of the counter's values reached the one read last: it started over with the modem, and all of the file is new. */
static int pls_anew(void) {
    if (again.state == AGAIN_TAIL) again.state = AGAIN_NONE;   /* nothing new in it */
    if (again.state != AGAIN_LOOKS) return 0;
    note("pls: %s", "the modem's log began anew", 0, 0);
    again.known = 0;
    file_at = 0;
    pack_len = 0;
    in_blocks = 0;
    feed_anew();
    pls_look();
    return 1;
}

/* Reads a complete flush file to its end and deletes it; a file that stopped making progress is dropped too. */
static void pls_read_file(int64_t mono) {
    int64_t got_total = 0;
    for (int round = 0; round < 16; round++) {
        if (file_at >= file_now.size && !log_looking) {
            struct stat st;
            if (stat(file_now.path, &st) == 0 && st.st_size > file_now.size) file_now.size = st.st_size;
            else if (!pls_anew()) break;
        }
        int64_t got = read_file();
        if (got <= 0) break;
        got_total += got;
    }
    if (got_total > 0) { follow_grew = mono; pls_read_at = mono; }
    int done = file_at >= file_now.size;
    if (!done && mono - pls_read_at <= 2000) return;
    char path[320];
    snprintf(path, sizeof path, "%s", file_now.path);
    if (file_fd >= 0) close(file_fd);
    file_fd = -1;
    if (done) file_left = file_now.ino;
    file_now.ino = 0;
    pls_lag = mono_ms() - log_newest;
    if (!past_step || !log_newest) past_due = 0;
    else if (past_due < log_newest + past_step) past_due = log_newest + past_step;
    pls_reading = 0;
    unlink(path);
    feed_anew();
}

static void pls_tick(int64_t mono) {
    if (follow_state == FOLLOW_WAIT && follow_again && mono >= follow_again) {
        error_text[0] = 0;
        follow_no_file = 0;
        logger_start();
        mono = mono_ms();
    }
    if (!pls_files && !follow_no_file && mono - pls_start_at > PLS_TIMEOUT_MS) {
        fail("the phone's logger wrote no file");
        follow_no_file = 1;
        log_ready = 1;
        follow_state = FOLLOW_WAIT;
    }
    if (pls_reading) { pls_read_file(mono); return; }
    if (pls_give(mono)) return;
    pls_filter_tick(mono);
    if (pls_again == 1 && pls_phase == 0 && !logger_gap_busy()) {
        static const char *const pause[] = {PLS_FREE, "deep_pause"};
        logger_run_gap(pause, 2, 0, 0);
        pls_again = 2;
        pls_again_at = mono;
    }
    if (pls_again == 2) {
        if (mono - pls_again_at < PLS_REST_MS) return;
        pls_clear_files();
        logger_start();
        return;
    }
    LogFile f;
    if (pls_newest(&f)) {
        if (f.ino != pls_seen_ino || f.size != pls_seen_size) {
            pls_seen_ino = f.ino;
            pls_seen_size = f.size;
            pls_seen_at = mono;
            if (!pls_named || f.size <= 0) return;
        }
        if (f.size <= 0) {
            if (mono - pls_seen_at > 3000) {
                unlink(f.path);
                pls_seen_ino = 0;
                pls_seen_size = 0;
            }
            return;
        }
        if (!pls_named && mono - pls_seen_at < PLS_STABLE_MS) return;
        pls_told += pls_named;
        pls_named = 0;
        pls_seen_ino = 0;
        pls_seen_size = 0;
        int64_t sent = logger_gap_busy() ? 0 : logger_gap_flushed;
        /* Ask for the next flush before this file is parsed: the daemon's wait then overlaps the reading. */
        if (pls_again) {
            pls_phase = 0;
        } else if (pls_phase == 1) {
            const char *flush_cmds[] = {"log_flush", pls_cmd};
            if (logger_run_gap(flush_cmds, 2, PLS_FREE_MS, PLS_PATH_MS) == 0) pls_at = mono;
            else { pls_phase = 0; pls_next_at = mono + 100; }
        } else {
            pls_phase = 0;
            pls_next_at = mono;
        }
        feed_anew();
        int64_t since_last = mono - follow_grew;
        if (open_file(&f, 0) != 0) {
            unlink(f.path);
            return;
        }
        read_flush(file_fd, sent);
        pls_begin(since_last);
        pls_reading = 1;
        pls_read_at = mono;
        follow_state = FOLLOW_READ;
        mode = "file";
        log_ready = 1;
        follow_no_file = follow_closed = follow_asking = 0;
        error_text[0] = 0;
        pls_files++;
        pls_read_file(mono);
        return;
    }
    if (pls_phase == 0) {
        if (mono < pls_next_at || logger_gap_busy()) return;
        const char *flush_cmds[] = {pls_cmd, "log_flush"};
        if (logger_run_gap(flush_cmds, 2, 0, 0) != 0) return;
        pls_phase = 1;
        pls_at = mono;
        pls_seen_ino = 0;
        pls_seen_size = 0;
        return;
    }
    if (mono - pls_at > PLS_COPY_MS) {
        pls_phase = 0;
        pls_next_at = mono + 100;
    }
}

/* Nothing to start: the log is waited for, begun by hand (no app here) or not to be read at all (its folder is closed). */
static void logger_wait(void) {
    follow_state = FOLLOW_WAIT;
    follow_asking = 0;
    follow_again = 0;
    follow_closed = logger_app != NULL;
    follow_no_file = !follow_closed;
    if (!logger_app) filter_state = "unable";
    if (follow_closed) fail("this phone's firmware keeps the logger's folder closed");
    log_ready = 1;
}

/* What the last commands met with. */
static void read_am(void) {
    char said[200];
    ssize_t got = am_said[0] < 0 ? -1 : read(am_said[0], said, sizeof said - 1);
    if (got <= 0) return;
    said[got] = 0;
    note_text("am", said);
}

/* The file read is done with, though still the newest for a moment. */
static void file_leave(void) {
    feed_anew();
    file_left = file_now.ino;
    if (file_fd >= 0) close(file_fd);
    file_fd = -1;
}

/* Has the logger begin a file after the one read. */
static void logger_next(void) {
    file_leave();
    logger_start();
}

static void logger_anew(void) {
    logger_send("stop");
    sleep(3);
    logger_next();
}

/* ── An order lent a public log ("A Helio's engineering messages" above) ── */
static int lend_wanted = 0;

static void lend_step(const char *const *commands, int n, const char *state) {
    file_leave();
    order_prepare(1);
    filter_state = state;
    logger_run(commands, n);
    guard_tell(GUARD_STOP);
    follow_state = FOLLOW_ASKED;
    follow_since = mono_ms();
    follow_again = 0;
    follow_no_file = 0;
}

/* The logger warns the person and records to the public storage once that is answered. */
static void lend_begin(void) {
    const char *const commands[] = {"stop", logger_storage(logger_lends), "start"};
    lend_over = 0;
    order_left->lent = LENT_ASKED;
    order_left->lent_log[0] = 0;
    lend_step(commands, 3, "asking");
    follow_asking = 1;
}

/* On in the closed folder. That is told before the stop: after one the logger warns of a log left on the public storage, and
 * this one is deleted. */
static void lend_end(void) {
    static const char *const commands[] = {LOGGER_CLOSED, "stop", "start"};
    int taken = lend_over > 0;
    lend_failed = lend_over < 0;
    lend_over = 0;
    order_left->ordered = 0;
    order_left->config[0] = 0;
    order_left->lent = LENT_ENDING;
    lend_step(commands, 3, taken ? "setting" : "making");
    follow_asking = 0;
}

/* Deletes the recording that lay on the public storage: the folder the logger made for it. */
static void lend_remove(void) {
    const char *folder = order_left->lent_log;
    DIR *dir = folder[0] ? opendir(folder) : NULL;
    for (struct dirent *f; dir && (f = readdir(dir)); ) {
        char path[600];
        if (strcmp(f->d_name, ".") && strcmp(f->d_name, "..") && snprintf(path, sizeof path, "%s/%s", folder, f->d_name) < (int)sizeof path) unlink(path);
    }
    if (dir) { closedir(dir); rmdir(folder); }
    order_left->lent_log[0] = 0;
}

/* A log came: the public one, or the next in the closed folder. */
static void lend_log_came(void) {
    if (!order_left) return;
    if (order_left->lent == LENT_ASKED) {
        order_left->lent = LENT_RECORDS;
        filter_state = "setting";
        /* Only what lies there: a logger may go on in its own folder whatever it was told. */
        char *slash = strrchr(file_now.path, '/');
        if (slash && strcmp(file_now.folder, follow_dirs[0])) snprintf(order_left->lent_log, sizeof order_left->lent_log, "%.*s", (int)(slash - file_now.path), file_now.path);
    } else if (order_left->lent == LENT_ENDING) {
        lend_remove();
        order_left->lent = LENT_NOT;
    }
}

/* ── An order in the daemon's PLS mode ("A Helio's engineering messages" above) ── */
static char quiet_path[300];

static void quiet_unwatch(void) {
    if (quiet_events >= 0) close(quiet_events);
    quiet_events = -1;
}

/* When the file made for the daemon was last read to its end. */
static void quiet_see(int64_t mono) {
    _Alignas(struct inotify_event) char buf[1024];
    for (ssize_t got; quiet_events >= 0 && (got = read(quiet_events, buf, sizeof buf)) > 0; ) if (mono - quiet_begun >= QUIET_OWN_MS) quiet_read = mono;
}

static void quiet_begin(int64_t mono) {
    static const char *commands[] = {QUIET_PAUSE, quiet_path, QUIET_START};
    quiet_made = 1;
    snprintf(quiet_path, sizeof quiet_path, "%s,%s", QUIET_PATH, pls_base);
    if (order_left) order_left->quiet = QUIET_KEPT;
    if (!order_left || order_write(em_order, 1) != 0 || quiet_choose(FILTER_PATH) != 0) {
        note_text("filter", "the shared storage cannot be written");
        quiet_clean();
        return;
    }
    file_leave();
    quiet_begun = mono;
    quiet_read = 0;
    quiet_events = inotify_init1(IN_NONBLOCK | IN_CLOEXEC);
    if (quiet_events >= 0 && inotify_add_watch(quiet_events, FILTER_FOLDER "/" FILTER_FILE, IN_CLOSE_NOWRITE) < 0) quiet_unwatch();
    filter_state = "setting";
    follow_state = FOLLOW_ASKED;
    follow_since = mono;
    quiet_state = QUIET_SENDS;
    quiet_wall = wall_ms();
    logger_gap_wait();
    logger_run_gap(commands, 3, 0, 0);
    guard_tell(GUARD_STOP);
}

/* The log goes on in its own folder; whether the modem took the order is seen there. */
static void quiet_end(const char *said) {
    note_text("filter", said);
    pls_said_close();
    quiet_unwatch();
    quiet_state = QUIET_NOT;
    logger_start();
    filter_state = "setting";
    quiet_judged = 1;
}

static void quiet_go_on(int64_t mono) {
    quiet_see(mono);
    if (quiet_state == QUIET_SENDS) {
        if (logger_gap_busy()) return;
        quiet_state = QUIET_HOLDS;
        quiet_at = quiet_asked = mono;
        return;
    }
    if (quiet_read && mono - quiet_read >= QUIET_GIVE_MS) { quiet_end("read by the logger in its memory mode"); return; }
    if (pls_said >= 0) {
        if (pls_daemon_said(mono) == 1 || pls_said_given) { quiet_end("sent by the logger in its memory mode"); return; }
    } else if (mono - quiet_asked >= QUIET_ASK_MS) {
        quiet_asked = mono;
        pls_ask_daemon(mono, quiet_wall);
    }
    if (mono - quiet_at > QUIET_HOLD_MS) quiet_end("the logger does not say it was sent");
}

/* ── Runs left behind ("What a run leaves to be done" above) ──────────────
 * Looked for once, before anything else. A recording of theirs is stopped, by a process of its own that does it all as their
 * guards would have; then this helper begins as if there had been none. Somebody else's is left alone and read, and what the
 * runs left stays as it is until that is over. A run whose guard is at it still is not one of these: its recording is read up to
 * its end (FOLLOW_ENDING_MS). */
#define RUNS_MOST 8
/* The longest an ending takes is some 25 s: that of an order lent a public log, or of the PLS mode. */
#define RUNS_END_MS 40000
/* From the last file closed for a restart of the phone to its start, s. */
#define RESTART_S 120
/* From that start to the recording the logger goes on with, s: its app begins once the person has unlocked the phone. */
#define RESUMED_S 900
/* From the word to start to the recording, s: the logger's app may be slow, or ask the person first. */
#ifndef ASKED_S
#define ASKED_S 90
#endif
static enum { RUNS_LOOK, RUNS_END, RUNS_OVER } runs_state = RUNS_LOOK;
static struct { char path[sizeof RUN_FOLDER + 300]; int fd; RunLeft left; } runs[RUNS_MOST];
static int runs_n = 0, runs_done = -1;
static int runs_held = 0, runs_ended = 0;   /* files of helpers at work; whether any were left behind and ended */
static pid_t runs_by = 0;
static int64_t runs_since = 0, runs_looked = 0;

static int run_nothing(const RunLeft *left) {
    return left->last == GUARD_NOTHING && !left->silent && !left->order.lent && !left->order.quiet && !left->order.pls;
}

static void run_unchoose(OrderLeft *left);

/* Takes the files nobody keeps locked. */
static void runs_find(void) {
    runs_held = 0;
    DIR *dir = opendir(RUN_FOLDER);
    if (!dir) return;
    for (struct dirent *e; runs_n < RUNS_MOST && (e = readdir(dir)); ) {
        if (strncmp(e->d_name, RUN_NAME, sizeof RUN_NAME - 1)) continue;
        char *path = runs[runs_n].path;
        RunLeft *left = &runs[runs_n].left;
        struct stat st;
        if (snprintf(path, sizeof runs[0].path, "%s/%s", RUN_FOLDER, e->d_name) >= (int)sizeof runs[0].path) continue;
        int taken = 0;
        for (int i = 0; i < runs_n; i++) taken |= !strcmp(runs[i].path, path);
        if (taken) continue;
        int fd = open(path, O_RDONLY | O_CLOEXEC);
        if (fd < 0) continue;
        int held = flock(fd, LOCK_EX | LOCK_NB) != 0;
        runs_held += held;
        /* Read once it is locked: its guard may have finished with it in between. */
        if (held || fstat(fd, &st) != 0 || !st.st_nlink || st.st_size != sizeof *left ||
            read(fd, left, sizeof *left) != (ssize_t)sizeof *left || memcmp(left->head, RUN_HEAD, sizeof left->head)) {
            close(fd);
            continue;
        }
        left->boot[sizeof left->boot - 1] = left->folder[sizeof left->folder - 1] = 0;
        left->order.config[sizeof left->order.config - 1] = left->order.lent_log[sizeof left->order.lent_log - 1] = 0;
        if (run_nothing(left)) {
            run_unchoose(&left->order);
            unlink(path);
            close(fd);
            continue;
        }
        runs[runs_n++].fd = fd;
    }
    closedir(dir);
}

/* When the logger made a folder, by the date and time at the end of its name; 0 without them. */
static time_t folder_time(const char *name) {
    int digits[14], n = 14;
    for (size_t i = strlen(name); i > 0 && n > 0; i--) if (name[i - 1] >= '0' && name[i - 1] <= '9') digits[--n] = name[i - 1] - '0';
    if (n) return 0;
    struct tm t = {0};
    t.tm_year = digits[0] * 1000 + digits[1] * 100 + digits[2] * 10 + digits[3] - 1900;
    t.tm_mon = digits[4] * 10 + digits[5] - 1;
    t.tm_mday = digits[6] * 10 + digits[7];
    t.tm_hour = digits[8] * 10 + digits[9];
    t.tm_min = digits[10] * 10 + digits[11];
    t.tm_sec = digits[12] * 10 + digits[13];
    t.tm_isdst = -1;
    time_t at = mktime(&t);
    return at > 0 ? at : 0;
}

/* Whether the recording [now], called [name], is what the logger went on with by itself after the phone was restarted in the
 * midst of the run. A restart cuts a file short, a stop closes it: with one closed since, somebody has stopped the logger and
 * started it. The run's own folder may be gone, as the logger deletes its oldest files: then the moment tells, unless there has
 * been another recording since, which may have been anybody's. */
static int run_resumed(const RunLeft *left, const LogFile *now, const char *name) {
    const time_t started = (time_t)phone_started();
    int there = 0, others = 0;
    DIR *dir = opendir(now->folder);
    for (struct dirent *e; dir && (e = readdir(dir)); ) {
        LogFile last;
        if (e->d_name[0] == '.' || !strcmp(e->d_name, name)) continue;
        int its = !strcmp(e->d_name, left->folder);
        time_t made = folder_time(e->d_name);
        if ((!its && (!made || made < left->asked)) || !newest_of(now->folder, e->d_name, &last, 0)) continue;
        const int cut = log_file_open(last.path);
        /* One closed shortly before the start may have been closed for it. */
        if (!cut && (last.at > started || started - last.at > RESTART_S)) { closedir(dir); return 0; }
        if (its) there = cut; else others = 1;
    }
    if (dir) closedir(dir);
    time_t made = folder_time(name);
    return there || (!others && made > started && made - started < RESUMED_S);
}

/* Whether [now], a file being written, is of the run's recording. */
static int run_records(const RunLeft *left, const LogFile *now) {
    char name[sizeof left->folder];
    if (left->last != GUARD_STOP) return 0;
    recording_name(now, name, sizeof name);
    if (left->folder[0] && !strcmp(name, left->folder)) return 1;
    if (strcmp(left->boot, run_boot)) return run_resumed(left, now, name);
    /* Told to start, and gone before a file came. */
    time_t made = folder_time(name);
    return left->waits && made >= left->asked - 1 && made <= left->asked + ASKED_S;
}

/* A log lent to an order is deleted only where the logger puts them. */
static int in_log_folders(const char *path) {
    for (int i = 0; i < follow_dir_count; i++) {
        size_t n = strlen(follow_dirs[i]);
        if (!strncmp(path, follow_dirs[i], n) && path[n] == '/' && path[n + 1] && path[n + 1] != '.' && !strchr(path + n + 1, '/')) return 1;
    }
    return 0;
}

/* What is chosen for the logger at [config]: 0 nothing, 1 the file made here, 2 somebody's own. */
static int choice_at(const char *config) {
    char said[420];
    int fd = config[0] ? open(config, O_RDONLY | O_CLOEXEC) : -1;
    ssize_t n = fd < 0 ? 0 : read(fd, said, sizeof said - 1);
    if (fd >= 0) close(fd);
    while (n > 0 && (uint8_t)said[n - 1] <= ' ') n--;
    said[n > 0 ? n : 0] = 0;
    return !said[0] ? 0 : strcmp(said, FILTER_PATH) ? 2 : 1;
}

/* A file chosen for an order in the midst of which its helper went: all that a recording begun since had from the modem. The
 * logger takes the phone's own filter again within 2 s. */
static void run_unchoose(OrderLeft *left) {
    if (choice_at(left->config) != 1) return;
    order_left = left;
    order_clear();
    order_left = run_left ? &run_left->order : NULL;
}

/* Ends them all, their files locked till then; [now]: the file of theirs being written, NULL for none. */
static int runs_end(const LogFile *now) {
    int done[2];
    if (pipe2(done, O_CLOEXEC) != 0) return -1;
    runs_by = fork();
    if (runs_by == 0) {
        int kept[2 + RUNS_MOST] = {done[1], am_said[1]};
        for (int i = 0; i < runs_n; i++) kept[2 + i] = runs[i].fd;
        stand_apart(kept, 2 + runs_n);
        for (int i = 0; i < runs_n; i++) {
            run_left = &runs[i].left;
            order_left = &run_left->order;
            /* The modem has restarted with the phone and forgotten an order, and [mono_ms] began anew. */
            const int since = !strcmp(run_left->boot, run_boot);
            if (!since || run_left->told > mono_ms()) run_left->told = 0;
            if (choice_at(order_left->config) == 2) {
                unlink(FILTER_FOLDER "/" FILTER_FILE);
                order_left->ordered = order_left->config[0] = 0;
            }
            if (!in_log_folders(order_left->lent_log)) order_left->lent_log[0] = 0;
            run_end(run_left->last, run_left->silent, run_left->told, now != NULL && since);
        }
        char folder[sizeof run_left->folder] = "";
        if (now) recording_name(now, folder, sizeof folder);
        if (run_closes(folder)) for (int i = 0; i < runs_n; i++) unlink(runs[i].path);
        _exit(0);
    }
    close(done[1]);
    if (runs_by > 0) { runs_done = done[0]; runs_ended = 1; return 0; }
    close(done[0]);
    return -1;
}

static void runs_let_go(void) {
    for (int i = 0; i < runs_n; i++) close(runs[i].fd);
    runs_n = 0;
}

/* 1 while runs left behind are being ended. */
static int runs_tick(int64_t mono) {
    if (runs_state == RUNS_OVER) return 0;
    if (runs_looked && mono - runs_looked < FOLLOW_LOOK_MS) return 1;
    if (!runs_looked) runs_since = mono;
    runs_looked = mono;
    if (runs_state == RUNS_LOOK) {
        LogFile now;
        runs_find();
        if (runs_n) {
            /* Where the folder is closed to this user, nothing tells of anybody else's: what goes on there is taken for the run's.
             * A file cut short by a restart of the phone is written no more. */
            int here = newest_log(&now), writes = here && log_file_open(now.path) && now.at >= phone_started(), its = 0;
            /* Between two files of one recording there is a moment without one being written. */
            if (here && !writes && time(NULL) - now.at < CLOSED_S && mono - runs_since < FOLLOW_HOLD_MS) return 1;
            for (int i = 0; writes && i < runs_n; i++) its |= run_records(&runs[i].left, &now);
            if (writes && !its) {
                note("%s: somebody else's recording after one left behind", "logger", 0, 0);
                for (int i = 0; i < runs_n; i++) run_unchoose(&runs[i].left.order);
            } else if (runs_end(its ? &now : NULL) == 0) {
                note(its ? "%s: a recording left behind is stopped" : "%s: a run left behind is ended", "logger", 0, 0);
                runs_let_go();
                runs_state = RUNS_END;
                runs_since = mono;
                return 1;
            }
            runs_let_go();
        }
    } else {
        struct pollfd pf = {runs_done, POLLIN, 0};
        int r = poll(&pf, 1, 0);
        if (r == 0 || (r < 0 && errno == EINTR)) {
            if (mono - runs_since < RUNS_END_MS) return 1;
            note("%s: it takes too long, left at that", "logger", 0, 0);
            kill(runs_by, SIGKILL);
        }
        close(runs_done);
        runs_done = -1;
    }
    runs_state = RUNS_OVER;
    follow_since = mono;
    if (order_left && !follow_nr && !strcmp(logger_app, QUIET_APP) && quiet_kept()) order_left->quiet = QUIET_KEPT;
    return 0;
}

/* When a recording already going on was joined. One that ends this soon after was being stopped before: the guard of the
 * last helper does so in its own time. It counts as none found, not as one stopped by hand. */
#define FOLLOW_ENDING_MS 20000
static int64_t follow_joined = 0;

/* The phone has said that it is being shut down: its processes, the logger's app among them, go on for some seconds. */
#define DOWN_LOOK_MS 500
static int phone_goes(int64_t mono) {
    static int before = -1, goes = 0;
    static int64_t looked = 0;
    if (goes || (looked && mono - looked < DOWN_LOOK_MS)) return goes;
    looked = mono;
    char v[PROP_VALUE_MAX] = "";
    __system_property_get("sys.shutdown.requested", v);
    /* Said before this helper began, it means nothing here. */
    if (before < 0) before = v[0] != 0;
    if (before || !v[0]) return 0;
    goes = 1;
    guard_tell(GUARD_DOWN);
    note("%s: stopped, the phone is being shut down", "logger", 0, 0);
    return 1;
}

static void follow_tick(void) {
    int64_t mono = mono_ms();
    LogFile found;
    if (phone_goes(mono)) return;
    run_save();
    if (logger_app && runs_tick(mono)) return;
    bridge_pump(mono);
    if (pls_wanted) { pls_tick(mono); return; }
    if (quiet_state != QUIET_NOT) { quiet_go_on(mono); return; }
    if (memory_until) {
        if (mono >= memory_until) { memory_until = 0; logger_start(); }
        return;
    }
    if (follow_state == FOLLOW_READ) {
        int64_t read_now = read_file();
        layout_tick(mono);
        if (!file_ended && filter_tick(mono) && logger_app) { logger_anew(); return; }
        if (lend_over) { lend_end(); return; }
        if (quiet_wanted) {
            quiet_wanted = 0;
            if (!file_ended) { quiet_begin(mono); return; }
        }
        if (lend_wanted) {
            lend_wanted = 0;
            if (!file_ended && strcmp(filter_state, "full")) { lend_begin(); return; }
            if (file_ended) filter_state = "once";
        }
        if (read_now > 0) { follow_grew = mono_ms(); return; }
        int64_t quiet = mono - follow_grew;
        if (quiet > FOLLOW_QUIET_MS && mono - follow_looked > FOLLOW_LOOK_MS) {
            follow_looked = mono;
            if (newest_log(&found) && found.ino != file_now.ino) {
                /* The next file goes on where this one ended. */
                open_file(&found, 0);
                return;
            }
            /* Without its .tmp and with none after it, the file was closed: the logger was stopped. */
            if (quiet > 5000 && !file_ended && access(file_now.path, F_OK) != 0) {
                if (logger_app && follow_joined && mono - follow_joined < FOLLOW_ENDING_MS) {
                    follow_joined = 0;
                    note("%s: ended just after it was joined", "log", 0, 0);
                    logger_next();
                    return;
                }
                file_ended = 1;
                if (filter_started) guard_tell(GUARD_BACK);
                note("%s: the logger closed it (%d KB)", "log", (int)(total >> 10), 0);
                snprintf(error_text, sizeof error_text, "the phone's logger was stopped");
            }
        }
        if (logger_app && !file_ended && quiet > STALL_MS && restarts < MAX_RESTARTS) {
            restarts++;
            note("%s: quiet for %d s, started over", "log", (int)(quiet / 1000), 0);
            logger_anew();
        }
        return;
    }
    if (mono - follow_looked < (follow_state == FOLLOW_WAIT ? FOLLOW_WAIT_MS : FOLLOW_LOOK_MS)) return;
    follow_looked = mono;
    static LogFile before;
    int here = newest_log(&found) && found.ino != file_left;
    /* Its name ends so while it is written: a file closed between two looks has grown too. */
    int writing = here && log_file_open(found.path);
    if (writing && found.ino == before.ino && found.size > before.size) {
        /* One recorded already is joined near its end, and left running afterwards. */
        if (open_file(&found, follow_state == FOLLOW_LOOK || (follow_state == FOLLOW_WAIT && found.size > WHOLE_BYTES)) == 0) {
            mode = "file";
            note(follow_state == FOLLOW_LOOK ? "%s: already recording" : "%s: recording", "logger", 0, 0);
            if (follow_state == FOLLOW_LOOK) { filter_prepare(0); follow_joined = mono; }
            follow_state = FOLLOW_READ;
            follow_no_file = follow_asking = follow_closed = 0;
            lend_log_came();
            if (order_left && order_left->quiet) quiet_clean();
            memory_on = 0;
            error_text[0] = 0;
            log_ready = 1;
            return;
        }
        fail("the logger's file cannot be read");
        follow_state = FOLLOW_WAIT;
        follow_no_file = 0;
        log_ready = 1;
        before = found;
        return;
    }
    /* Kept out of the folder: the logger's daemon is told to write in shared storage before it is started. */
    int live = 0;
    if (here && writing) {
        struct timespec seen;
        clock_gettime(CLOCK_REALTIME, &seen);
        live = seen.tv_sec - found.at < LIVE_S;
    }
    if (follow_state == FOLLOW_LOOK && !redirect_tried && !redirect_ok && logger_app && folder_shut() && !live) redirect_try(mono);
    if (redirect_ok && !redirect_ready) {
        if (mono < redirect_wait) return;
        redirect_ready = 1;
    }
    if (here) before = found;
    if (follow_state == FOLLOW_ASKED && order_left && order_left->lent == LENT_ASKED) {
        if (mono - follow_since > LEND_ASK_MS) { note("%s: the logger's question was not answered", "filter", 0, 0); lend_end(); }
        return;
    }
    if (follow_state == FOLLOW_ASKED && logger_asks && mono - follow_since > FOLLOW_ASKING_MS) follow_asking = 1;
    /* The SD mode of a customer load writes to /data whatever path it was given: after a moment without a file here, the
     * PLS flushes are tried. */
    if (follow_state == FOLLOW_ASKED && redirect_ok && logger_app && !here && mono - follow_since >= PLS_TRY_MS) {
        pls_switch(mono);
        return;
    }
    if (follow_state == FOLLOW_LOOK && mono - follow_since > FOLLOW_FOUND_MS) {
        struct timespec now;
        clock_gettime(CLOCK_REALTIME, &now);
        /* Written a moment ago, a log may only be waiting for the logger's buffer to fill. */
        if (here && now.tv_sec - found.at < (writing ? LIVE_S : CLOSED_S) && mono - follow_since < FOLLOW_HOLD_MS) return;
        /* Kept out of the folder: the logger's app copies it out before the logger is started. */
        if (!redirect_ok && !bridge_active && !bridge_failed && folder_shut() && !here && logger_app) {
            if (bridge_setup(mono) != 0) {
                bridge_failed = 1;
                note("bridge: %s", "cannot be made", 0, 0);
            }
        }
        if (bridge_active && !bridge_confirmed) return;
        if (!logger_app || (!bridge_active && !redirect_ok && folder_shut() && !logger_public)) logger_wait();
        else logger_start();
    } else if (follow_state == FOLLOW_ASKED && mono - follow_since > (logger_asks ? FOLLOW_ASKS_MS : follow_second ? FOLLOW_AGAIN_MS : FOLLOW_START_MS)) {
        int awake = logger_awake();
        if (awake && !logger_asks && !follow_second && (!folder_shut() || bridge_active || redirect_ok)) { follow_second = 1; logger_start(); return; }
        struct timespec now;
        clock_gettime(CLOCK_REALTIME, &now);
        int unread = folder_shut() && !bridge_active && !redirect_ok;
        note(awake ? "%s: awake" : "%s: not awake", "logger's app", 0, 0);
        if (folder_error && !bridge_active && !redirect_ok) note_text("folder", strerror(folder_error));
        else note(here ? "%s: %d files, the last one %d s old" : "%s: %d files", "folder", folder_files, here ? (int)(now.tv_sec - found.at) : 0);
        fail(unread ? "the logger's folder cannot be read" : "the phone's logger wrote no file");
        follow_no_file = !unread;
        follow_closed = unread;
        follow_asking = 0;
        follow_state = FOLLOW_WAIT;
        log_ready = 1;
        /* Written where nobody reads it, the log is not wanted. */
        if (unread) { logger_send("stop"); guard_tell(GUARD_BACK); }
    } else if (follow_state == FOLLOW_WAIT && follow_again && mono >= follow_again) {
        error_text[0] = 0;
        logger_start();
    }
}

/* Asks a logger that has not answered once more. */
static int write_log_start(int out) {
    if (follow_state == FOLLOW_WAIT && logger_app && !follow_closed) follow_again = mono_ms() + LOGGER_WAKE_MS;
    static const char ok[] = "{\"ok\":true}\n";
    return write_all(out, ok, sizeof ok - 1);
}

/* Has the order made in a public log, the logger's question first. */
static int write_order_start(int out) {
    static const char yes[] = "{\"ok\":true}\n", no[] = "{\"ok\":false,\"error\":\"nothing to order\"}\n";
    lend_wanted = follow_state == FOLLOW_READ && !strcmp(filter_state, "once");
    if (lend_wanted) filter_state = "asking";
    return lend_wanted ? write_all(out, yes, sizeof yes - 1) : write_all(out, no, sizeof no - 1);
}

/* ── An NVRAM exchange in the daemon's PLS mode ──
 * Where nobody has chosen this helper's filter, the frames go the way of a Helio's order ("A Helio's engineering messages"
 * above): in a file of the phone's default set and them, beside the choice under silent_log_path and never among those a
 * person picks from. The modem's answer lies in the daemon's memory then. log_flush has it laid out as a file at that path,
 * which the daemon forgets as it does so, and the answer alone is taken out of it. The usual recording goes on a moment
 * later, unless another exchange follows: each costs the log some seconds. */
/* From the file read by the daemon to the flush: the modem saves a record before it confirms it. */
#ifndef MEMORY_GIVE_MS
#define MEMORY_GIVE_MS 1000
#endif
/* From log_flush to the file: 2 s of silence and the copy. */
#define MEMORY_FILE_MS 5000
#define MEMORY_NEXT_MS 700
/* All of it: the app takes a helper silent for 25 s for a dead one and asks another. */
#define MEMORY_MOST_MS 20000
/* It came to nothing this many times in a row: the choice is left to a person. */
#define MEMORY_TRIES 2
static int memory_misses = 0;

/* How NVRAM can be asked for: with the filter chosen, through the logger's memory, or not. */
static const char *nvram_way(void) {
    if (pls_wanted) return "";
    if (filter_choice == 1) return strcmp(filter_state, "full") ? "" : "filter";
    if (memory_misses >= MEMORY_TRIES) return "";
    if (memory_on) return "memory";
    /* The file to choose is there: this phone has a default set to begin with. */
    int able = follow_nr && follow_state == FOLLOW_READ && !file_ended && filter_started && records_seen() && logger_app && !strcmp(logger_app, QUIET_APP) &&
               !logger_public && !logger_lends && !logger_fixed && !redirect_ok && !bridge_active && !filter_over() &&
               (!strcmp(filter_state, "phone") || !strcmp(filter_state, "other")) && access(FILTER_FOLDER "/" FILTER_FILE, F_OK) == 0;
    return able ? "memory" : "";
}

typedef struct { uint8_t command, access; uint16_t confirm, module; int modfilter, sapfilter, sap, n; const uint8_t *message; } Exchange;

/* The partial filters that let the module and its SAP into the log, then the message. */
static int exchange_frames(FilterFile *f, const Exchange *e) {
    uint8_t *frame = malloc(COMMAND_HEAD + (size_t)e->n + 4 + 16);
    if (!frame) return -1;
    int bad = 0;
    if (e->modfilter > 0 && e->modfilter < 256 && e->sapfilter > 0 && e->sapfilter < 256 && e->sap >= 0 && e->sap < 65536) {
        const uint8_t on_module[7] = {1, 0, 0, 0, (uint8_t)e->module, (uint8_t)(e->module >> 8), 1};
        const uint8_t on_sap[7] = {1, 0, 0, 0, (uint8_t)e->sap, (uint8_t)(e->sap >> 8), 7};
        bad |= filter_add(f, frame, command_frame(frame, (uint8_t)e->modfilter, on_module, 7));
        bad |= filter_add(f, frame, command_frame(frame, (uint8_t)e->sapfilter, on_sap, 7));
    }
    bad |= filter_add(f, frame, command_frame(frame, e->command, e->message, e->n));
    free(frame);
    return bad ? -1 : 0;
}

static void exchange_await(const Exchange *e) {
    pthread_mutex_lock(&lock);
    free(prim_wait.data);
    prim_wait.data = NULL;
    prim_wait.len = 0;
    prim_wait.msg = e->confirm;
    prim_wait.module = e->module;
    prim_wait.access = e->access;
    prim_wait.done = 0;
    prim_wait.active = 1;
    pthread_mutex_unlock(&lock);
}

static int exchange_came(void) {
    pthread_mutex_lock(&lock);
    int done = prim_wait.done;
    pthread_mutex_unlock(&lock);
    return done;
}

/* The confirm's record, the caller's to free; NULL when none came. */
static uint8_t *exchange_end(int *len) {
    pthread_mutex_lock(&lock);
    uint8_t *record = prim_wait.done ? prim_wait.data : NULL;
    *len = record ? prim_wait.len : 0;
    prim_wait.data = NULL;
    prim_wait.len = prim_wait.active = prim_wait.done = 0;
    pthread_mutex_unlock(&lock);
    return record;
}

/* Looks through a file of the daemon's memory for the message awaited. */
static void memory_look(const char *path) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return;
    const int64_t frames = frames_total, bad = frames_bad, blocks = file_blocks_bad;
    feed_anew();
    pack_len = 0;
    in_blocks = 0;
    memory_looks = 1;
    for (ssize_t got; !exchange_came() && (got = read(fd, pack + pack_len, (size_t)(PACK_BYTES - pack_len))) > 0; ) {
        pack_len += (int)got;
        unpack();
    }
    memory_looks = 0;
    feed_anew();
    pack_len = 0;
    in_blocks = 0;
    frames_total = frames;
    frames_bad = bad;
    file_blocks_bad = blocks;
    close(fd);
}

static int memory_put(const char *path, const FilterFile *f) {
    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0664);
    if (fd < 0) return -1;
    int bad = write(fd, f->data, (size_t)f->len) != f->len;
    return close(fd) != 0 || bad ? -1 : 0;
}

/* One exchange, from the recording paused to the answer: NULL when it came, or why not. */
static const char *memory_exchange(const Exchange *e, int64_t since) {
    static const char *const starts[] = {QUIET_PAUSE, quiet_path, QUIET_START}, *const flushes[] = {quiet_path, "log_flush"};
    static char file[420];
    const char *how = "";
    FilterFile f = {0};
    if (snprintf(file, sizeof file, "%s/" QUIET_TREE "/mdlog1_config/" FILTER_FILE, pls_base) >= (int)sizeof file) return "the shared storage cannot be written";
    snprintf(quiet_path, sizeof quiet_path, "%s,%s", QUIET_PATH, pls_base);
    if (filter_begin(&f, 0) != 0 || exchange_frames(&f, e) != 0) {
        free(f.data);
        return "the phone's own filter cannot be read";
    }
    /* Nothing of the last one may be taken for this one's. */
    logger_gap_wait();
    pls_clear_files();
    if (order_left) order_left->quiet = QUIET_KEPT;
    int bad = quiet_choose(file) != 0 || memory_put(file, &f) != 0;
    free(f.data);
    if (bad) {
        quiet_clean();
        return "the shared storage cannot be written";
    }
    memory_on = 1;
    memory_until = 0;
    file_leave();
    follow_state = FOLLOW_ASKED;
    int64_t began = follow_since = quiet_begun = mono_ms(), at = 0, asked = 0, given = 0, laid = 0;
    int flushed = 0, files = 0;
    enum { SENDS, HOLDS, FLUSHES, WAITS } step = SENDS;
    LogFile seen = {0}, found;
    quiet_read = 0;
    quiet_events = inotify_init1(IN_NONBLOCK | IN_CLOEXEC);
    if (quiet_events >= 0 && inotify_add_watch(quiet_events, file, IN_CLOSE_NOWRITE) < 0) quiet_unwatch();
    quiet_wall = wall_ms();
    exchange_await(e);
    int sent = logger_run_gap(starts, 3, 0, 0) == 0;
    guard_tell(GUARD_STOP);
    for (int64_t mono; sent && !quit && !exchange_came() && (mono = mono_ms()) - since < MEMORY_MOST_MS; usleep(20000)) {
        quiet_see(mono);
        read_am();
        if (step == SENDS) {
            if (logger_gap_busy()) continue;
            step = HOLDS;
            at = asked = mono;
        } else if (step == HOLDS) {
            if (!given) {
                if (quiet_read) { given = quiet_read; how = "read"; }
                else if (pls_said >= 0) { if (pls_daemon_said(mono) == 1 || pls_said_given) { given = mono; how = "sent"; } }
                else if (mono - asked >= QUIET_ASK_MS) { asked = mono; pls_ask_daemon(mono, quiet_wall); }
                if (!given && mono - at > QUIET_HOLD_MS) { given = mono; how = "not told"; }
            }
            if (given && mono - given >= MEMORY_GIVE_MS) step = FLUSHES;
        } else if (step == FLUSHES) {
            if (flushed == 2) break;
            if (logger_run_gap(flushes, 2, 0, 0) != 0) continue;
            if (order_left) order_left->quiet = QUIET_KEPT;
            flushed++;
            at = mono;
            step = WAITS;
        } else if (!pls_newest(&found)) {
            if (mono - at > MEMORY_FILE_MS) step = FLUSHES;
        } else if (found.ino != seen.ino || found.size != seen.size) {
            seen = found;
        } else if (found.size > 0 && !logger_gap_busy()) {
            if (order_left) order_left->quiet = QUIET_FORGOTTEN;
            files++;
            laid = found.size;
            memory_look(found.path);
            unlink(found.path);
            step = FLUSHES;
        }
    }
    int came = exchange_came();
    snprintf(memory_told, sizeof memory_told, "%s after %d ms; filter %s, %d flushes, %d files, %lld KB", came ? "answered" : "no answer", (int)(mono_ms() - began), given ? how : "not reached",
             flushed, files, (long long)(laid >> 10));
    pls_said_close();
    quiet_unwatch();
    unlink(file);
    pls_clear_files();
    memory_misses = came ? 0 : memory_misses + 1;
    if (!came && memory_misses >= MEMORY_TRIES) note_text("nvram", memory_told);
    memory_until = mono_ms() + MEMORY_NEXT_MS;
    return came ? NULL : files ? "no answer from the modem in the logger's memory" : "the logger did not lay out its memory";
}

/* With the filter chosen: the frames are appended to its file, the logger starts over with it so the modem takes them, and the
 * confirm is read from the new log. The file goes back to its own content afterwards; the running logger keeps the filter
 * it took at its start. */
static const char *chosen_exchange(const Exchange *e) {
    FilterFile base = {0}, frames = {0};
    const char *why = NULL;
    if (!filter_known || filter_waiting) why = "the logger's filter is not ready";
    else if (filter_read(FILTER_FILE, &base) != 0) why = "the filter file cannot be read";
    else if (exchange_frames(&frames, e) != 0) why = "no memory for the filter frames";
    else {
        const char *saved_state = filter_state;
        exchange_await(e);
        filter_inject = frames.data;
        filter_inject_len = frames.len;
        logger_anew();
        filter_inject = NULL;
        filter_inject_len = 0;
        // The filter answers in the new log are of no use here; keep "full" so filter_tick does not wait for them (and
        // forget the ranges) while the confirm is awaited.
        filter_state = saved_state;
        int64_t until = mono_ms() + 15000;
        while (!quit && !exchange_came() && mono_ms() < until) {
            follow_tick();
            usleep(20000);
        }
        if (!exchange_came()) why = "no answer from the modem in 15 s";
        filter_write(&base);
        filter_state = saved_state;
    }
    free(base.data);
    free(frames.data);
    return why;
}

/* {"cmd":"nvram",...} without root: one message into the modem's protocol stack and its confirm, by frames in a filter file. */
static int follow_nvram(int out, const char *line) {
    int64_t since = mono_ms();
    uint8_t *message = malloc(NVRAM_MESSAGE_BYTES);
    int64_t command = number_after(line, "\"dhl\"", -1), confirm = number_after(line, "\"cnf\"", -1);
    int64_t module = number_after(line, "\"module\"", -1), access_tag = number_after(line, "\"access\"", -1);
    Exchange e = {
        .command = (uint8_t)command, .access = (uint8_t)access_tag, .confirm = (uint16_t)confirm, .module = (uint16_t)module,
        .modfilter = (int)number_after(line, "\"modfilter\"", -1), .sapfilter = (int)number_after(line, "\"sapfilter\"", -1), .sap = (int)number_after(line, "\"sap\"", -1),
        .n = message ? hex_after(line, "\"hex\"", message, NVRAM_MESSAGE_BYTES) : -1, .message = message,
    };
    const char *why = NULL, *way = nvram_way();
    /* The recording is on its way back from the last one. */
    if (!strcmp(way, "memory") && memory_on && !memory_until) {
        while (!quit && memory_on && mono_ms() - since < 8000) {
            follow_tick();
            usleep(20000);
        }
        if (memory_on) why = "the logger is not recording yet";
    }
    if (e.n <= 0 || command <= 0 || command > 255 || confirm <= 0 || confirm > 65535 || module < 0 || module > 65535 || access_tag < 0 || access_tag > 255) why = "a malformed request";
    else if (why) { /* not now */ }
    else if (pls_wanted) why = "not where the log comes out of the logger's memory";
    else if (filter_choice == 1) why = chosen_exchange(&e);
    else if (*way) why = memory_exchange(&e, since);
    else why = "the logger's filter is not Efira's";
    int len = 0;
    uint8_t *record = exchange_end(&len);
    Out o = {0};
    if (!why && record) {
        out_str(&o, "{\"ok\":true,\"hex\":\"");
        out_hex(&o, record, len);
        out_str(&o, "\"}\n");
    } else {
        out_str(&o, "{\"ok\":false,\"error\":");
        out_json(&o, why ? why : "no answer from the modem");
        out_str(&o, "}\n");
    }
    free(record);
    free(message);
    int r = o.p ? write_all(out, o.p, o.len) : -1;
    free(o.p);
    return r;
}

/* The requests that need the modem's ports or partition. */
static int needs_root(const char *line) {
    return strstr(line, "\"cmd\":\"at\"") || strstr(line, "\"cmd\":\"mddb\"") || strstr(line, "\"cmd\":\"filter\"");
}

/* ── Waiting for the next flush file ──────────────────────────────────────
 * A file comes every 2.5 s, at no moment the app's own polls would meet: {"cmd":"await"} is answered once one has been read. */
#define AWAIT_MOST_MS 5000
static int64_t await_until = 0, await_unless = 0;   /* 0: nobody waits */

static int await_came(void) { return !pls_reading && llabs(log_wall() - await_unless) > 5; }

/* Answers the one waiting when there is something to say, or with [now] at once; −1 when it is gone. */
static int await_tell(int out, int now) {
    if (!await_until) return 0;
    static const char yes[] = "{\"ok\":true,\"came\":true}\n", no[] = "{\"ok\":true,\"came\":false}\n";
    int came = await_came();
    if (!came && !now && mono_ms() < await_until) return 0;
    await_until = 0;
    return came ? write_all(out, yes, sizeof yes - 1) : write_all(out, no, sizeof no - 1);
}

static int await_ask(int out, const char *line) {
    int64_t wait = number_after(line, "\"wait\"", 0);
    await_unless = number_after(line, "\"unless\"", 0);
    await_until = mono_ms() + (wait < 1 ? 1 : wait > AWAIT_MOST_MS ? AWAIT_MOST_MS : wait);
    return await_tell(out, !pls_wanted);
}

/* ── The log in pieces ────────────────────────────────────────────────────
 * Where the logger's folder is closed to this user and another program hands out copies of it, the app lays down what is new
 * in each copy as a file of its own in -pieces <folder>/active: "<number>[n]-<when it was copied, wall ms>.piece", whole as
 * soon as it has that name, "n" where another of the logger's files begins. The records' ages are counted from the copy. So
 * there is no logger to start or to choose a filter for here, and the pieces are read when the app asks for the state, which
 * tells the level of the raw stream ("raw"): the first records are to be in it too. The app deletes what has been read
 * ("piece"). A long piece is read 8 MB at a time, "left" telling that there is more: its raw stream, twice as long, would not
 * all fit into the ring. */
static int next_piece(LogFile *out, int64_t *number, int *anew, int64_t *copied) {
    DIR *dir = NULL;
    *number = 0;
    if (snprintf(out->folder, sizeof out->folder, "%s/active", follow_dirs[0]) < (int)sizeof out->folder) dir = opendir(out->folder);
    for (struct dirent *e; dir && (e = readdir(dir)); ) {
        char *end;
        long long n = strtoll(e->d_name, &end, 10), at;
        int first = *end == 'n';
        if (n <= piece_read || (*number && n > *number) || end[first] != '-') continue;
        at = strtoll(end + first + 1, &end, 10);
        if (strcmp(end, ".piece") != 0 || snprintf(out->path, sizeof out->path, "%s/%s", out->folder, e->d_name) >= (int)sizeof out->path) continue;
        *number = n;
        *anew = first;
        *copied = at;
    }
    if (dir) closedir(dir);
    return *number > 0;
}

static void pieces_read(const char *line) {
    static int64_t number = 0;      /* of the piece being read, 0 none */
    if (!strstr(line, "\"cmd\":\"state\"")) return;
    int64_t raw = number_after(line, "\"raw\"", 0), copied = 0;
    if (raw > 0) {
        pthread_mutex_lock(&lock);
        stream_set(raw >= 2 ? 2 : 1);
        pthread_mutex_unlock(&lock);
        stream_asked = mono_ms();
    }
    pieces_left = 0;
    for (;;) {
        if (!number) {
            LogFile found = {0};
            int anew = 0;
            if (!next_piece(&found, &number, &anew, &copied)) break;
            int fd = open(found.path, O_RDONLY | O_CLOEXEC);
            if (fd < 0) { piece_read = number; number = 0; continue; }
            copied_at = copied > 0 ? mono_ms() - (wall_ms() - copied) : 0;
            file_fd = fd;
            file_at = 0;
            file_now = found;
            follow_dir = file_now.folder;
            /* A block goes on from one piece into the next. */
            if (anew || follow_state != FOLLOW_READ) { pack_len = 0; in_blocks = 0; }
            if (follow_state != FOLLOW_READ) look_begin();
            if (!hw_name[0]) read_names(fd);
            mode = "file";
            follow_state = FOLLOW_READ;
            log_ready = 1;
        }
        if (read_file() >= READ_MOST) { pieces_left = 1; break; }
        close(file_fd);
        file_fd = -1;
        piece_read = number;
        number = 0;
    }
    layout_tick(mono_ms());
    agent = last_data >= 0 && mono_ms() - last_data < FLOWS_MS && records_seen();
}

static int follow_main(void) {
    /* Whatever a child prints must not get among the answers. */
    int in = fcntl(0, F_DUPFD_CLOEXEC, 3), out = fcntl(1, F_DUPFD_CLOEXEC, 3), null = open("/dev/null", O_RDWR | O_CLOEXEC);
    if (in < 0 || out < 0 || null < 0) return 3;
    dup2(null, 0);
    dup2(null, 1);
    dup2(null, 2);
    signal(SIGCHLD, SIG_IGN);
    pack = malloc(PACK_BYTES);
    if (!pack) return 3;
    if (pipe2(am_said, O_CLOEXEC | O_NONBLOCK) != 0) am_said[0] = am_said[1] = -1;
    redirect_paths();
    read_boot();
    start_guard();
    filter_auto_clean();
    bridge_paths();
    bridge_cleanup();
    static char line[8192];
    int len = 0, over = 0;
    int64_t last_request = mono_ms();
    follow_since = rate_mark_at = last_request;
    follow_nr = nr_modem();
    while (!quit) {
        struct pollfd pf[2] = {{in, POLLIN, 0}, {pls_events, POLLIN, 0}};   /* a negative one is passed over */
        /* The filter is to be given before the daemon's second look, and a file read as soon as it is there. */
        int64_t asked = pls_wanted && pls_phase == 1 ? mono_ms() - pls_at : 0;
        int close_look = (pls_giving != GIVE_NOTHING && pls_giving != GIVE_DONE) || (asked > PLS_DUE_MS && asked < PLS_DUE_MS + 2000);
        int pause = pieces ? 1000 : close_look ? 20 : 100;
        if (await_until && await_until - mono_ms() < pause) pause = await_until > mono_ms() ? (int)(await_until - mono_ms()) : 0;
        int ready = poll(pf, 2, pause);
        if (ready < 0 && errno != EINTR) break;
        pls_read_events();
        if (!pieces) follow_tick();
        if (await_tell(out, 0) < 0) break;
        read_am();
        int64_t mono = mono_ms();
        if (mono - last_request > IDLE_MS) break;
        agent = last_data >= 0 && mono - last_data < FLOWS_MS && !file_ended && records_seen();
        if (stream_level && mono - stream_asked > STREAM_IDLE_MS) {
            pthread_mutex_lock(&lock);
            stream_set(0);
            pthread_mutex_unlock(&lock);
        }
        if (mono - rate_mark_at >= 5000) {
            rate = (double)(total - rate_mark_bytes) * 1000.0 / (double)(mono - rate_mark_at);
            rate_mark_at = mono;
            rate_mark_bytes = total;
        }
        if (ready <= 0 || !pf[0].revents) continue;
        char buf[4096];
        ssize_t got = read(in, buf, sizeof buf);
        if (got <= 0) break;   /* the app is gone */
        int failed = 0;
        for (ssize_t j = 0; j < got && !failed; j++) {
            if (buf[j] != '\n') {
                if (len < (int)sizeof line - 1) line[len++] = buf[j]; else over = 1;
                continue;
            }
            line[len] = 0;
            last_request = mono_ms();
            static const char too_long[] = "{\"ok\":false,\"error\":\"request too long\"}\n", root[] = "{\"ok\":false,\"error\":\"not without root\"}\n";
            if (pieces && !over) pieces_read(line);
            failed = await_tell(out, 1) < 0
                || (over ? write_all(out, too_long, sizeof too_long - 1) : strstr(line, "\"cmd\":\"await\"") ? await_ask(out, line) : needs_root(line) ? write_all(out, root, sizeof root - 1) : strstr(line, "\"cmd\":\"layout\"") ? write_layout(out)
                      : strstr(line, "\"cmd\":\"database\"") ? write_database(out)
                      : strstr(line, "\"cmd\":\"nvram\"") ? follow_nvram(out, line)
                      : strstr(line, "\"cmd\":\"log_start\"") ? write_log_start(out)
                      : strstr(line, "\"cmd\":\"order_start\"") ? write_order_start(out) : answer(out, line)) < 0;
            len = 0;
            over = 0;
        }
        if (failed) break;
    }
    filter_auto_clean();
    bridge_cleanup();
    logger_gap_wait();
    return 0;   /* the guard sees the pipe close and stops the logger */
}

/* -end: what other helpers left behind is ended and nothing begun, for an app that does not read the log (any more). Says what it
 * did. */
static int runs_main(void) {
    signal(SIGCHLD, SIG_IGN);
    redirect_paths();
    read_boot();
    while (!quit && logger_app && runs_tick(mono_ms())) usleep(100000);
    /* The app's copy of a closed folder, which a helper removes as it begins; one at work may be reading its own there. */
    if (runs_ended && !runs_held) {
        bridge_paths();
        bridge_cleanup();
        filter_auto_clean();
    }
    if (start_note[0]) printf("%s\n", start_note);
    return 0;
}

#endif

static void on_signal(int sig) { (void)sig; quit = 1; }

int main(int argc, char **argv) {
    long app_uid = -1;
    int runs_only = 0;
    const char *name = "efira_mtk";
    for (int i = 1; i + 1 < argc; i++) {
        if (!strcmp(argv[i], "-uid")) app_uid = strtol(argv[i + 1], NULL, 10);
        else if (!strcmp(argv[i], "-name")) name = argv[i + 1];
        else if (!strcmp(argv[i], "-filter")) filter_name = argv[i + 1];
        else if (!strcmp(argv[i], "-follow")) { if (follow_dir_count < MAX_FOLDERS) follow_dirs[follow_dir_count++] = argv[i + 1]; }
        else if (!strcmp(argv[i], "-gone")) gone_to = argv[i + 1];
        else if (!strcmp(argv[i], "-pieces")) {
            pieces = 1;
            filter_state = "unable";
            logger_app = NULL;
            follow_dirs[0] = argv[i + 1];
            follow_dir_count = 1;
        }
        else if (!strcmp(argv[i], "-logger")) logger_app = strcmp(argv[i + 1], "none") ? argv[i + 1] : NULL;
        else if (!strcmp(argv[i], "-public")) logger_public = argv[i + 1];
        else if (!strcmp(argv[i], "-lends")) logger_lends = argv[i + 1];
        else if (!strcmp(argv[i], "-bridge")) snprintf(bridge_root, sizeof bridge_root, "%s", argv[i + 1]);
        else if (!strcmp(argv[i], "-bridge-ds")) snprintf(bridge_ds, sizeof bridge_ds, "%s", argv[i + 1]);
        else if (!strcmp(argv[i], "-emd-socket")) emd_socket = argv[i + 1];
        else if (!strcmp(argv[i], "-redirect-base")) snprintf(redirect_base, sizeof redirect_base, "%s", argv[i + 1]);
        else if (!strcmp(argv[i], "-dump")) dump_fd = open(argv[i + 1], O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    }
    for (int i = 1; i < argc; i++) {
        if (!strcmp(argv[i], "-em")) em_filter = 1;
        else if (!strcmp(argv[i], "-keep")) keep_log = 1;
        else if (!strcmp(argv[i], "-asks")) logger_asks = 1;
        else if (!strcmp(argv[i], "-no-choice")) logger_fixed = 1;
        else if (!strcmp(argv[i], "-closed")) force_closed = 1;
        else if (!strcmp(argv[i], "-end")) runs_only = 1;
    }
    if (follow_dir_count) follow_dir = follow_dirs[0];
    if (app_uid < 0 && !follow_dir) { fprintf(stderr, "usage: %s -uid <app uid> [-name <socket>] | -follow <folder> …\n", argv[0]); return 2; }
    /* One lock for every helper copy (the app's, one run by hand): /dev is the device's own tmpfs. The log's start
     * waits for it (wait_previous); the app's requests do not. */
    if (!follow_dir) lock_fd = open(LOCK_FILE, O_RDWR | O_CREAT | O_CLOEXEC, 0600);

    ring = malloc(RING_BYTES);
    recent = calloc(RECENT, sizeof(Recent));
    rbuf = malloc(RBUF);
    otas = calloc(OTA_RING, sizeof(OtaRec));
    cbuf = malloc(CBUF);
    em_ring = calloc(EM_RING, sizeof(EmEvent));
    if (!ring || !recent || !rbuf || !otas || !cbuf || !em_ring) return 3;
#ifdef __ANDROID__
    if (follow_dir) {
        signal(SIGTERM, on_signal);
        signal(SIGINT, on_signal);
        signal(SIGHUP, on_signal);
        signal(SIGPIPE, SIG_IGN);
        return runs_only ? runs_main() : follow_main();
    }
#endif

    int server = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    struct sockaddr_un a;
    memset(&a, 0, sizeof a);
    a.sun_family = AF_UNIX;
    size_t name_len = strlen(name);
    if (name_len > sizeof a.sun_path - 2) name_len = sizeof a.sun_path - 2;
    memcpy(a.sun_path + 1, name, name_len);
    signal(SIGTERM, on_signal);
    signal(SIGINT, on_signal);
    signal(SIGHUP, on_signal);
    signal(SIGPIPE, SIG_IGN);

    /* A helper told to exit releases the name at once (an older build only after restoring everything). */
    int bound = -1;
    for (int i = 0; i < 170 && !quit; i++) {
        bound = bind(server, (struct sockaddr *)&a, (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + name_len));
        if (bound == 0 || errno != EADDRINUSE) break;
        usleep(100000);
    }
    if (bound < 0 || listen(server, 4) < 0) {
        fprintf(stderr, "socket %s: %s\n", name, strerror(errno));
        return 4;
    }

    /* The log: the wwan device where there is one, else the logger through the terminal; started, and the agent told
     * what to send, in a thread while the app is answered. Without a log the helper still serves AT. */
    find_at();
    pthread_t starter;
    int starter_running = pthread_create(&starter, NULL, start_log, NULL) == 0;
    if (!starter_running) start_log(NULL);

    int clients[MAX_CLIENTS];
    /* A request is one line; an NVRAM record written is in it as hex (up to 64 KB of record, 128 KB of text). */
    static char lines[MAX_CLIENTS][LINE_BYTES];
    int line_len[MAX_CLIENTS];
    /* A line longer than that is refused whole: cut short, a write would carry part of its record. */
    int line_over[MAX_CLIENTS];
    for (int i = 0; i < MAX_CLIENTS; i++) clients[i] = -1;
    int64_t last_request = mono_ms(), last_start = last_request;
    rate_mark_at = mono_ms();

    while (!quit) {
        struct pollfd pf[4 + MAX_CLIENTS];
        int np = 0;
        pf[np++] = (struct pollfd){server, POLLIN, 0};
        pf[np++] = (struct pollfd){log_ready ? log_fd : -1, POLLIN, 0};
        pf[np++] = (struct pollfd){log_ready ? mdm_data_fd : -1, POLLIN, 0};
        pf[np++] = (struct pollfd){log_ready ? einfo_fd : -1, POLLIN, 0};
        for (int i = 0; i < MAX_CLIENTS; i++) if (clients[i] >= 0) pf[np++] = (struct pollfd){clients[i], POLLIN, 0};
        int ready = poll(pf, np, 500);
        int64_t mono = mono_ms();
        if (mono - last_request > IDLE_MS) break;
        if (stream_level && mono - stream_asked > STREAM_IDLE_MS) {   /* the app stopped asking for the stream */
            pthread_mutex_lock(&lock);
            stream_set(0);
            pthread_mutex_unlock(&lock);
        }
        if (ready < 0) { if (errno == EINTR) continue; break; }
        if (log_ready && log_fd >= 0 && (pf[1].revents & POLLIN)) drain_log();
        if (log_ready && log_fd >= 0 && (pf[1].revents & (POLLERR | POLLHUP | POLLNVAL)) && !(pf[1].revents & POLLIN)) {
            /* The logger let go of the terminal (it stopped, or another tool took the port): the log ends, AT stays. */
            close(log_fd);
            log_fd = -1;
            note("%s: the logger closed it (%d)", "log", (int)(total >> 10), 0);
        }
        int mdm_closed = log_ready && mdm_data_fd >= 0 && (pf[2].revents & POLLIN) && drain_md_monitor() < 0;
        if (log_ready && mdm_data_fd >= 0 && (mdm_closed || (pf[2].revents & (POLLERR | POLLHUP | POLLNVAL)))) {
            close(mdm_data_fd);
            mdm_data_fd = -1;
            note("%s: trap receiver closed (%d)", "md_monitor", (int)em_total, 0);
        }
        if (agent && log_ready && restarts < MAX_RESTARTS && mono - last_start > RESTART_MS && last_data >= 0 && mono - last_data > STALL_MS) {
            /* An agent-answered modem's log went quiet (the logger restarted, another tool took the port, the modem
             * came back up with its own filters): start everything over. */
            if (starter_running) pthread_join(starter, NULL);
            log_ready = 0;
            close_log();
            feed_anew();
            restarts++;
            last_start = mono;
            note("%s: quiet for %d s, started over", "log", (int)((mono - last_data) / 1000), 0);
            starter_running = pthread_create(&starter, NULL, start_log, NULL) == 0;
            if (!starter_running) log_ready = 1;
        }
        if (legacy && !keep_log && log_ready && log_fd >= 0 && (total >= LEGACY_BYTES || mono - legacy_since > LEGACY_MS)) {
            /* Enough of the classic trace for the archive: the logger pauses, the port comes back. */
            close_log();
            mode = "legacy";
            note("%s: %d KB kept, the logger paused", "trace", (int)(total >> 10), 0);
        }
        if (log_ready && einfo_running && einfo_fd < 0 && mono >= einfo_again && einfo_follow()) einfo_again = mono + EINFO_AGAIN_MS;
        if (mono - rate_mark_at >= 5000) {
            rate = (double)(total - rate_mark_bytes) * 1000.0 / (double)(mono - rate_mark_at);
            rate_mark_at = mono;
            rate_mark_bytes = total;
        }
        if (pf[0].revents & POLLIN) {
            int fd = accept4(server, NULL, NULL, SOCK_CLOEXEC);
            if (fd >= 0) {
                struct ucred cr;
                socklen_t cl = sizeof cr;
                int slot = -1;
                for (int i = 0; i < MAX_CLIENTS; i++) if (clients[i] < 0) { slot = i; break; }
                if (slot < 0 || getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &cr, &cl) < 0 || ((long)cr.uid != app_uid && cr.uid != 0)) {
                    close(fd);
                } else {
                    clients[slot] = fd;
                    line_len[slot] = 0;
                    line_over[slot] = 0;
                }
            }
        }
        if (log_ready && einfo_fd >= 0 && (pf[3].revents & (POLLIN | POLLHUP | POLLERR)) && drain_einfo() < 0) {
            einfo_closed(mono);
            if (!einfo_closes++) note("%s: the radio log closed (%d), followed anew", "einfo", (int)einfo_total, 0);
        }
        for (int k = 4; k < np; k++) {
            if (!(pf[k].revents & (POLLIN | POLLHUP | POLLERR))) continue;
            int i;
            for (i = 0; i < MAX_CLIENTS; i++) if (clients[i] == pf[k].fd) break;
            if (i == MAX_CLIENTS) continue;
            char buf[8192];
            ssize_t got = read(clients[i], buf, sizeof buf);
            if (got <= 0) { close(clients[i]); clients[i] = -1; continue; }
            for (ssize_t j = 0; j < got; j++) {
                if (buf[j] == '\n') {
                    lines[i][line_len[i]] = 0;
                    last_request = mono_ms();
                    static const char too_long[] = "{\"ok\":false,\"error\":\"request too long\"}\n";
                    int failed = line_over[i] ? write_all(clients[i], too_long, sizeof too_long - 1) < 0 : answer(clients[i], lines[i]) < 0;
                    line_len[i] = 0;
                    line_over[i] = 0;
                    if (failed) { close(clients[i]); clients[i] = -1; break; }
                } else if (line_len[i] < (int)sizeof lines[i] - 1) {
                    lines[i][line_len[i]++] = buf[j];
                } else {
                    line_over[i] = 1;
                }
            }
        }
    }

    /* The name is freed at once for the next helper; anything still waiting is cut short, then everything restored. */
    quit = 1;
    close(server);
    for (int i = 0; i < MAX_CLIENTS; i++) if (clients[i] >= 0) close(clients[i]);
    if (starter_running) pthread_join(starter, NULL);
    stopping = 1;
    stop_einfo();
    stop_md_monitor();
    close_log();
    if (ril_moved) ril_tell(0); /* as the RIL has it by itself */
    if (atci_started) service("stop", ATCI_SERVICE);
    return 0;
}
