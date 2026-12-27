package com.efira.app.modem.shizuku

import com.efira.app.modem.qc.QcLogRaw

/**
 * Keeps what the phone's own log says of a call until the modem's log has come to the same moment: that one is up to two
 * seconds behind, and a call's SIP belongs between the modem's messages, its sound beside the figures of the same second.
 * Nothing is kept while the modem's log is not read ([reads]), and nothing for longer than [MOST_MS]: a modem at rest may
 * have nothing to log.
 *
 * Fed on the threads of the logs, emptied on the modem's.
 */
internal class ModemPace(private val reads: () -> Boolean, private val clock: () -> Long = System::currentTimeMillis) {
    private class Line(val at: Long, val text: String)

    private val lines = ArrayDeque<Line>()
    private val messages = ArrayDeque<QcLogRaw>()

    /** The moment everything was let through to. */
    private var reached = 0L

    /** Whether the [line] made at [at] was kept; else it is the caller's to read now. */
    @Synchronized
    fun keeps(line: String, at: Long): Boolean {
        if (!reads()) return false
        lines += Line(at, line)
        return true
    }

    /** The same for a [message]. */
    @Synchronized
    fun keeps(message: QcLogRaw): Boolean {
        if (!reads()) return false
        messages += message
        return true
    }

    /** The modem's messages [logs] with those kept from their time, each in its place. */
    @Synchronized
    fun among(logs: List<QcLogRaw>): List<QcLogRaw> {
        if (messages.isEmpty() || logs.isEmpty()) return logs
        val last = logs.maxOf { it.at }
        val out = ArrayList<QcLogRaw>(logs.size + messages.size)
        for (log in logs) {
            while (messages.isNotEmpty() && messages.first().at < log.at) out += messages.removeFirst()
            out += log
        }
        while (messages.isNotEmpty() && messages.first().at <= last) out += messages.removeFirst()
        return out
    }

    /**
     * The modem's figures are of [at]: hands on the lines and messages up to then, or older than [MOST_MS], and all of them
     * once the log is no longer read. The moment reached.
     */
    fun reach(at: Long, onLine: (String) -> Unit, onMessages: (List<QcLogRaw>) -> Unit): Long {
        val told = ArrayList<String>()
        val sent = ArrayList<QcLogRaw>()
        val moment = synchronized(this) {
            val now = clock()
            // A phone's clock set back leaves the moment reached ahead of it.
            if (reached > now) reached = 0
            reached = if (reads()) maxOf(reached, minOf(at, now), now - MOST_MS) else now
            while (lines.isNotEmpty() && (lines.first().at <= reached || lines.first().at > now)) told += lines.removeFirst().text
            while (messages.isNotEmpty() && (messages.first().at <= reached || messages.first().at > now)) sent += messages.removeFirst()
            reached
        }
        told.forEach(onLine)
        if (sent.isNotEmpty()) onMessages(sent)
        return moment
    }

    /** The logs are left: the lines go, the messages are still the session's. */
    fun leave(onMessages: (List<QcLogRaw>) -> Unit) {
        val left = synchronized(this) {
            lines.clear()
            messages.toList().also { messages.clear() }
        }
        if (left.isNotEmpty()) onMessages(left)
    }

    companion object {
        /** Longest wait for the modem's log. */
        const val MOST_MS = 3_000L
    }
}
