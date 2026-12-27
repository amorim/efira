package com.efira.app.modem.shizuku

import android.content.Context

/**
 * Restores a SIM's user allowed network types when the app is killed while they are temporarily changed (the UNISOC
 * capability refresh). [arm] leaves a detached shell process waiting for this [pid]; if the app goes before [disarm],
 * the process puts the original mask back. [recover] restores a mark left by a previous run whose waiter is gone too.
 * The mark: pid, then the slot and the bit mask to put back.
 */
internal class RadioGuard(
    private val mark: String,
    private val pid: Int,
    private val slot: Int,
    private val command: String = "/system/bin/cmd",
    private val everySeconds: Int = 2,
    private val maxSeconds: Int = 30,
) {
    /** Writes the mark and starts the detached waiter; the shell script to run before changing the mask. */
    fun arm(mask: Long): String {
        val bits = bitString(mask)
        val wait = """
            end=${'$'}(( ${'$'}(date +%s) + $maxSeconds ))
            while [ "${'$'}(head -n 1 $mark 2>/dev/null)" = $pid ] && [ -d /proc/$pid ] && [ "${'$'}(date +%s)" -lt "${'$'}end" ]; do
                sleep $everySeconds
            done
            if [ "${'$'}(head -n 1 $mark 2>/dev/null)" = $pid ]; then
                for attempt in 1 2 3 4 5; do
                    $command phone set-allowed-network-types-for-users -s $slot $bits >/dev/null 2>&1 && { [ "${'$'}(head -n 1 $mark 2>/dev/null)" = $pid ] && rm -f $mark; break; }
                    sleep 1
                done
            fi
        """.trimIndent()
        return "echo $pid > $mark\n" +
            "echo \"$slot $bits\" >> $mark\n" +
            "[ -d /proc/$pid ] || exit 0\n" +
            "setsid /system/bin/sh -c ${wait.asShellWord()} </dev/null >/dev/null 2>&1 &\nexit 0"
    }

    /** Says [FREE] where no change is under way; one that a process now gone left is put back first. */
    fun busy(): String = "old=${'$'}(head -n 1 $mark 2>/dev/null); [ -n \"${'$'}old\" ] && [ -d \"/proc/${'$'}old\" ] && exit 0\n(\n${recover()}\n)\necho $FREE"

    /** The app restored the mask itself: nobody waits any more. */
    fun disarm(): String = "[ \"${'$'}(head -n 1 $mark 2>/dev/null)\" = $pid ] && rm -f $mark; exit 0"

    /**
     * A mark of a run gone (no process, or another process): puts its mask back and removes the mark. A mark of a run
     * that still shows in /proc is another app process's and stays.
     */
    fun recover(): String = """
        [ -e $mark ] || exit 0
        old=${'$'}(head -n 1 $mark 2>/dev/null)
        [ "${'$'}old" != "$pid" ] && [ -n "${'$'}old" ] && [ -d "/proc/${'$'}old" ] && exit 0
        set -- ${'$'}(tail -n +2 $mark | head -n 1)
        s=${'$'}1
        b=${'$'}2
        if [ -n "${'$'}s" ] && [ -n "${'$'}b" ]; then
            for attempt in 1 2 3 4 5; do
                $command phone set-allowed-network-types-for-users -s "${'$'}s" "${'$'}b" >/dev/null 2>&1 && { rm -f $mark; break; }
                sleep 1
            done
        fi
        exit 0
    """.trimIndent()

    companion object {
        const val FREE = "free"

        fun mark(context: Context): String = "/data/local/tmp/efira-unisoc-radio.${context.packageName}"

        /** The 20-bit network-type string `cmd phone set-allowed-network-types-for-users` takes (type 20 first). */
        fun bitString(mask: Long): String = buildString {
            for (type in MAX_TYPES downTo 1) append(if (mask and (1L shl (type - 1)) != 0L) '1' else '0')
        }

        private const val MAX_TYPES = 20
    }
}
