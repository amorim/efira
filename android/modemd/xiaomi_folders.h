/* The folders of Xiaomi's logger: which of the two it is depends on the firmware, not on Android's version, and shows with the
 * first capture. Until then both are kept in readiness, the mask in each. */
#ifndef XIAOMI_FOLDERS_H
#define XIAOMI_FOLDERS_H

#ifndef XIAOMI_DIRS
#define XIAOMI_DIRS "/sdcard/Xiaomi/diag_logs", "/sdcard/diag_logs"
#define XIAOMI_ABOVE "/sdcard/Xiaomi"  /* above the first; others keep files there */
#endif
static const char *const xiaomi_dirs[2] = { XIAOMI_DIRS };
static int xiaomi_was[2];              /* they were there before the start */

static void xiaomi_seen(void) {
    struct stat st;
    for (int i = 0; i < 2; i++) xiaomi_was[i] = !stat(xiaomi_dirs[i], &st);
}

static int xiaomi_inside(const char *path) {
    for (int i = 0; i < 2; i++) {
        const size_t n = strlen(xiaomi_dirs[i]);
        if (!strncmp(path, xiaomi_dirs[i], n) && path[n] == '/') return 1;
    }
    return 0;
}

/* The folder with the newest capture of this run is the one that is read. */
static void xiaomi_settle(void) {
    int64_t newest = 0;
    for (int i = 0; i < 2; i++) {
        struct capture_find found;
        memset(&found, 0, sizeof found);
        capture_scan(xiaomi_dirs[i], 0, &found);
        for (int k = 1; k < CAPTURE_RANKS; k++) {
            if (!found.path[k][0] || found.at[k] <= newest) continue;
            newest = found.at[k];
            follow_dir = xiaomi_dirs[i];
            snprintf(follow_root, sizeof follow_root, "%s", follow_dir);
        }
    }
}

/* The "catch log" app adds copies of the Wi-Fi traces to the folder at each stop. */
static void xiaomi_copies(time_t since) {
    for (int i = 0; i < 2; i++) {
        DIR *d = opendir(xiaomi_dirs[i]);
        if (!d) continue;
        for (struct dirent *e; (e = readdir(d)); ) {
            char path[500];
            struct stat st;
            snprintf(path, sizeof path, "%s/%s", xiaomi_dirs[i], e->d_name);
            if (!strncmp(e->d_name, "tcpdump.pcap", 12) && !lstat(path, &st) && S_ISREG(st.st_mode) && st.st_mtime >= since) unlink(path);
        }
        closedir(d);
    }
}

/* As remove_run(), of both: what was there before stays. */
static void xiaomi_remove(time_t since) {
    for (int i = 0; i < 2; i++) if (!remove_newer(xiaomi_dirs[i], xiaomi_was[i] ? since : 0) && !xiaomi_was[i]) rmdir(xiaomi_dirs[i]);
    if (!xiaomi_was[0]) rmdir(XIAOMI_ABOVE);   /* only where it is empty */
}

/* The folders, where they are empty. */
static void xiaomi_drop(void) {
    for (int i = 0; i < 2; i++) rmdir(xiaomi_dirs[i]);
    rmdir(XIAOMI_ABOVE);
}

#endif
