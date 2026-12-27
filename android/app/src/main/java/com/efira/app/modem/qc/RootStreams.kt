package com.efira.app.modem.qc

import com.efira.app.modem.shizuku.Running
import com.efira.app.modem.shizuku.asShellWord
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Commands that run until stopped, each read as it writes, in shells kept open through `su` as [LentShells] keeps its own: a
 * command started again and again (a file followed after each rotation) must not be a new request to the root manager. A
 * shell runs one command at a time and serves the next once that one has ended; up to [SPARE] stay open between them.
 *
 * [open] starts a shell that reads commands from its input and writes only what they do; [kill] ends a process by its pid.
 */
internal class RootStreams(private val open: () -> Process, private val kill: (pid: String) -> Unit) {
    private val spare = ArrayDeque<Process>()
    private val count = AtomicInteger()

    /** Counts [close] calls: a shell taken before one is not kept after it. */
    private var round = 0

    /** Starts [command], given by its words. Its errors are dropped and its input is empty. */
    fun start(command: Array<String>): Running {
        val mark = "efira-end-${count.incrementAndGet()}-${System.nanoTime()}"
        // The process writes its pid, then becomes the command: that pid ends it.
        val script = "echo \$\$; exec " + command.joinToString(" ") { it.asShellWord() }
        val line = "sh -c ${script.asShellWord()} </dev/null 2>/dev/null; echo $mark\n".toByteArray()
        while (true) {
            val (kept, taken) = synchronized(this) { take() to round }
            val shell = kept ?: open()
            try {
                shell.outputStream.write(line)
                shell.outputStream.flush()
            } catch (failure: IOException) {
                end(shell)
                // A kept shell may have gone meanwhile; a new one that takes nothing is no shell.
                if (kept != null) continue
                throw IOException("root's shell did not take the command", failure)
            }
            val output = Output(shell, "$mark\n".toByteArray(), taken)
            return Running(output, { output.runs }, output::halt)
        }
    }

    /** Closes the spare shells; one in use is closed after its command. */
    fun close() {
        val all = synchronized(this) {
            round++
            spare.toList().also { spare.clear() }
        }
        all.forEach(::end)
    }

    private fun take(): Process? {
        while (true) {
            val shell = spare.removeLastOrNull() ?: return null
            if (shell.isAlive) return shell
            end(shell)
        }
    }

    private fun giveBack(shell: Process, taken: Int) {
        val kept = synchronized(this) { (taken == round && spare.size < SPARE && shell.isAlive).also { if (it) spare.addLast(shell) } }
        if (!kept) end(shell)
    }

    private fun end(shell: Process) {
        runCatching { shell.outputStream.close() }
        shell.destroy()
    }

    /** One command's part of its shell's output: from after the pid's line to before [mark], which the shell writes when it has ended. */
    private inner class Output(private val shell: Process, private val mark: ByteArray, private val taken: Int) : InputStream() {
        private val from = shell.inputStream
        private val buffer = ByteArray(64 * 1024)

        /** In [buffer]: the next byte to hand out, the end of those that are surely the command's, the end of what was read. */
        private var at = 0
        private var sure = 0
        private var read = 0

        @Volatile
        private var pid: String? = null

        @Volatile
        private var halted = false

        /** The command has ended and the shell was given back, or closed. */
        @Volatile
        private var over = false

        @Volatile
        private var closed = false

        val runs: Boolean get() = !over && shell.isAlive

        /** Ends the command; one whose pid is not known yet ends as soon as it is. */
        fun halt() {
            halted = true
            pid?.takeIf { !over }?.let(kill)
        }

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        @Synchronized
        override fun read(into: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            while (at == sure) if (closed || !more()) return -1
            val n = minOf(length, sure - at)
            System.arraycopy(buffer, at, into, offset, n)
            at += n
            return n
        }

        /** What can be read without waiting. */
        override fun available(): Int = if (over) sure - at else sure - at + runCatching { from.available() }.getOrDefault(0)

        /** Reads on until something of the command's is there; false at its end. */
        private fun more(): Boolean {
            if (over) return false
            if (pid == null) {
                pid = firstLine() ?: return gone()
                if (halted) pid?.let(kill)
            }
            // The kept beginning of a mark goes to the front.
            System.arraycopy(buffer, at, buffer, 0, read - at)
            read -= at
            at = 0
            sure = 0
            while (true) {
                val n = from.read(buffer, read, buffer.size - read)
                if (n < 0) return gone()
                read += n
                val found = markIn()
                if (found >= 0) {
                    sure = found
                    over = true
                    giveBack(shell, taken)
                    return sure > 0
                }
                sure = read - begun()
                if (sure > 0) return true
            }
        }

        private fun gone(): Boolean {
            over = true
            end(shell)
            // The shell went without a mark: what looked like one's beginning was the command's.
            sure = read
            return sure > at
        }

        private fun firstLine(): String? {
            val line = StringBuilder()
            while (true) {
                val c = from.read()
                if (c < 0) return null
                if (c == '\n'.code) return line.toString()
                line.append(c.toChar())
            }
        }

        private fun markIn(): Int {
            var i = 0
            val last = read - mark.size
            while (i <= last) {
                if (buffer[i] == mark[0] && matches(i, mark.size)) return i
                i++
            }
            return -1
        }

        /**
         * How many of the last bytes read may be the beginning of the mark. The shell writes it at once, so it comes cut only where
         * the buffer ended; elsewhere a few bytes that match are the command's, and are not held back until its next ones.
         */
        private fun begun(): Int {
            val least = if (read == buffer.size) 1 else HELD_FROM
            for (n in minOf(mark.size - 1, read) downTo least) if (matches(read - n, n)) return n
            return 0
        }

        private fun matches(from: Int, size: Int): Boolean {
            for (k in 0 until size) if (buffer[from + k] != mark[k]) return false
            return true
        }

        /** The command is ended and the rest of its output read away, so that its shell serves the next; one that does not end is closed. */
        override fun close() {
            if (closed) return
            closed = true
            if (over) return
            halt()
            thread(isDaemon = true, name = "efira-root-stream-end") {
                val rest = thread(isDaemon = true, name = "efira-root-stream-rest") { synchronized(this) { while (more()) at = sure } }
                rest.join(END_MS)
                if (!over) {
                    over = true
                    end(shell)
                }
            }
        }
    }

    private companion object {
        const val SPARE = 2

        /** A match this long at the end of what came is no chance. */
        const val HELD_FROM = 4

        /** How long a command may take to end once told to. */
        const val END_MS = 5_000L
    }
}
