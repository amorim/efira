package com.efira.app.modem.shizuku

/**
 * Switches the phone's modem logger off for an app that no longer can: Android kills an app without a word, and the logger
 * would go on writing, hundreds of megabytes a minute on a busy connection. Shell scripts, run as the shell user.
 *
 * [arm] writes a mark and leaves a process of the shell's own that waits for the app ([pid]) to go. A mark of a run that is
 * gone, found at the next start, is of one whose waiting process went too (the phone restarted, the shell's service was
 * stopped): [recover]. Each run has a mark of its own, [marks] with its pid: the app may be started again while the process
 * of the run before still cleans up. In it, the files that run made, a line each.
 */
internal class LoggerGuard(
    private val marks: String,
    private val pid: Int,
    private val folders: List<String> = listOf("/data/ylog/modem"),
    private val everySeconds: Int = 3,
    private val proc: String = "/proc",
) {
    constructor(marks: String, pid: Int, folder: String, proc: String = "/proc") : this(marks, pid, listOf(folder), proc = proc)

    private val mark = "$marks.$pid"

    /** Paths a mark may name, for deleting on recovery: only modem logs in the known ylog trees. */
    private val allowed: String =
        (folders.map { "$it/*" } + UNISOC_LOG_ROOTS.map { "$it/*" } + "/storage/*/ylog/*" + "/mnt/media_rw/*/ylog/*").distinct().joinToString("|")

    /** Finds logs this run created that were not yet named in its mark, in the folders scanned. */
    private val sweep: String = """
        for d in ${folders.joinToString(" ") { it.asShellWord() }}; do
            [ -d "${'$'}d" ] || continue
            case "${'$'}d" in
                ${UNISOC_LOG_SUBDIRS.joinToString("|") { "*/$it" }})
                    find "${'$'}d" -maxdepth 1 -type f -newer $mark \( -name '*.log' -o -name '*.bin' -o -name '*.dat' -o -name '*.raw' -o -name 'md_*' -o -name 'modem*' -o -name 'smp_*' -o -name '*.smp' -o -name 'arm*' -o -name 'dsp*' \) -exec rm -f {} + 2>/dev/null ;;
                *)
                    find "${'$'}d" -maxdepth 1 -type f -newer $mark \( -name 'md_*' -o -name 'md-*' -o -name 'modem*' -o -name 'smp_*' -o -name '*.smp' -o -name 'arm*' -o -name 'dsp*' \) -exec rm -f {} + 2>/dev/null ;;
            esac
        done
    """.trimIndent()

    /** Deletes the files that the mark [of] names. */
    private fun files(of: String): String = """
        while read -r f; do
            case "${'$'}f" in
                $allowed) rm -f "${'$'}f" ;;
            esac
        done < $of
    """.trimIndent()

    /** Before the logger is switched on. Without a look into /proc the app would seem gone at once: then nobody waits. */
    fun arm(cplog: String): String = ": > $mark\n[ -d $proc/$pid ] || exit 0\nsetsid /system/bin/sh -c ${waiting(cplog).asShellWord()} </dev/null >/dev/null 2>&1 &\nexit 0"

    /**
     * What the waiting process does. The app may run again by the time it looks: the logger is that run's then, and so is any
     * file not named in this mark.
     */
    internal fun waiting(cplog: String): String = """
        while [ -e $mark ] && [ -d $proc/$pid ]; do sleep $everySeconds; done
        [ -e $mark ] || exit 0
        other=
        for m in $marks.*; do
            [ "${'$'}m" != $mark ] && [ -d "$proc/${'$'}{m##*.}" ] && other=1
        done
        [ -n "${'$'}other" ] || $cplog setlog modem off
        ${files(mark)}
        if [ -z "${'$'}other" ]; then
            :
            $sweep
        fi
        rm -f $mark
    """.trimIndent()

    /** A log this run made. */
    fun made(path: String): String = "echo ${path.asShellWord()} >> $mark; exit 0"

    /** The logger was switched off as it should: nobody waits any more. */
    fun disarm(): String = "rm -f $mark; exit 0"

    /**
     * At the start of a run: for each run gone that left its mark, off with the logger and with the files it named, no others (the
     * phone's owner may have made some since). A mark of a run that still is stays.
     */
    fun recover(cplog: String): String = """
        for m in $marks.*; do
            [ -e "${'$'}m" ] || continue
            old=${'$'}{m##*.}
            [ "${'$'}old" != $pid ] && [ -d "$proc/${'$'}old" ] && continue
            $cplog setlog modem off
            ${files(FOUND)}
            rm -f "${'$'}m"
        done
        exit 0
    """.trimIndent()

    private companion object {
        /** The mark at hand in [recover]'s loop. */
        const val FOUND = "\"\$m\""
    }
}
