package com.efira.app.modem.qc

import com.efira.app.modem.shizuku.asShellWord
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Shells kept open through `su`, each running one command after another. A root manager takes every `su` process for a
 * new request (Magisk logs it and shows a toast), so a command must not start its own. A shell serves one command at a
 * time; a command that comes meanwhile gets another shell, and up to [SPARE] per user stay open for the next ones. They
 * end with the app's process, which closes their input.
 *
 * [open] starts a shell that reads commands from its input, as the given user (null: root).
 */
internal class LentShells(private val open: (user: String?) -> Process) {
    /** What a command gave: its exit [code] and its output, errors mixed in. [late]: it did not end in time, code -1. */
    class Answer(val code: Int, val out: String, val late: Boolean = false)

    private val spare = HashMap<String?, ArrayDeque<LentShell>>()

    /** Counts [close] calls: a shell taken before one is not kept after it. */
    private var round = 0

    /** Runs [command] as [user]. Blocks. A shell whose command is late or interrupted is closed. */
    fun run(user: String?, command: String, timeoutMs: Long): Answer {
        while (true) {
            val (kept, taken) = synchronized(this) { take(user) to round }
            val shell = kept ?: LentShell(open(user))
            var answer: Answer? = null
            try {
                answer = shell.run(command, timeoutMs)
            } finally {
                if (answer == null || answer.late || shell.ended || !keep(user, shell, taken)) shell.close()
            }
            // Null: a kept shell was gone before it took the command.
            if (answer != null) return answer
        }
    }

    /** Closes the spare shells; one in use is closed after its command. */
    fun close() {
        val all = synchronized(this) {
            round++
            spare.values.flatten().also { spare.clear() }
        }
        all.forEach { it.close() }
    }

    private fun take(user: String?): LentShell? {
        val shells = spare[user] ?: return null
        while (true) {
            val shell = shells.removeLastOrNull() ?: return null
            if (!shell.ended) return shell
            shell.close()
        }
    }

    @Synchronized
    private fun keep(user: String?, shell: LentShell, taken: Int): Boolean {
        if (taken != round) return false
        val shells = spare.getOrPut(user) { ArrayDeque() }
        if (shells.size >= SPARE) return false
        shells.addLast(shell)
        return true
    }

    private companion object {
        const val SPARE = 2
    }
}

/** One open shell. [LentShells] hands it to one caller at a time. */
private class LentShell(private val process: Process) {
    /** Output as it comes, by line; [END] after the last one. */
    private val lines = LinkedBlockingQueue<Any>()
    private var count = 0

    @Volatile
    private var over = false

    init {
        // Read on a thread of its own, so a command's timeout applies to the wait and not to a blocking read.
        thread(isDaemon = true, name = "efira-lent-shell") {
            runCatching { process.inputStream.bufferedReader().forEachLine { lines.add(it) } }
            lines.add(END)
        }
    }

    val ended: Boolean get() = over || !process.isAlive

    /**
     * Runs one command in a child `sh`, so neither its `exit` nor a syntax error ends this shell, and without input, so
     * it can't swallow the next command. A shell that ends instead of answering (`su` refused) gives its own exit code
     * and words. Null when a shell used before was gone before it took the command.
     */
    fun run(command: String, timeoutMs: Long): LentShells.Answer? {
        val mark = "efira-end-${++count}-${System.nanoTime()}"
        try {
            process.outputStream.write("sh -c ${command.asShellWord()} </dev/null 2>&1; r=\$?; echo; echo $mark \$r\n".toByteArray())
            process.outputStream.flush()
        } catch (_: IOException) {
            over = true
            if (count > 1) return null
        }
        val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        val out = ArrayList<String>()
        fun text() = out.joinToString("") { it + "\n" }
        while (true) {
            val line = lines.poll(until - System.nanoTime(), TimeUnit.NANOSECONDS) ?: return LentShells.Answer(-1, text(), late = true)
            if (line === END) {
                over = true
                val code = if (process.waitFor(EXIT_MS, TimeUnit.MILLISECONDS)) process.exitValue() else -1
                return LentShells.Answer(code, text())
            }
            line as String
            if (line.startsWith(mark)) {
                // The line break before the mark: an empty line, unless the output's last line lacked its own.
                if (out.lastOrNull()?.isEmpty() == true) out.removeAt(out.lastIndex)
                return LentShells.Answer(line.substring(mark.length).trim().toIntOrNull() ?: -1, text())
            }
            out += line
        }
    }

    fun close() {
        over = true
        runCatching { process.outputStream.close() }
        process.destroy()
    }

    private companion object {
        val END = Any()

        /** How long a shell whose output has ended may take to exit. */
        const val EXIT_MS = 1_000L
    }
}
