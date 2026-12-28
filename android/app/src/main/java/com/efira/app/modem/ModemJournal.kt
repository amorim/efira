package com.efira.app.modem

/**
 * App-side events on the way to the modem (a root helper started or replaced, falling back from root to Android's
 * readings, diagnostics lost or back, a failed capabilities read), written into the modem log
 * ([com.efira.app.modem.log.AppRecord]) so a shared log explains what the app went through.
 *
 * Lines go to the open log ([attach]); lines from before any log is open (helpers start before the first reading
 * opens one) wait here for the next log ([drain]). The same line within [REPEAT_MS] is written once, so a helper
 * failing every round doesn't flood the log.
 */
object ModemJournal {
    class Line(val at: Long, val slot: Int, val text: String)

    private val waiting = ArrayDeque<Line>()

    /** Where the lines of this run are kept beyond it; null until [keepIn]. */
    private var file: java.io.File? = null
    private val writer by lazy { java.util.concurrent.Executors.newSingleThreadExecutor { work -> Thread(work, "efira-journal").apply { isDaemon = true } } }

    /** The run before's lines, for the debug archive: what went wrong is often looked for after a restart of the app. */
    fun before(folder: java.io.File): String? = java.io.File(folder, BEFORE).takeIf { it.isFile }?.readText()

    /** Keeps the lines in [folder] from now on; those of the run before stay beside them. */
    @Synchronized
    fun keepIn(folder: java.io.File) {
        val now = java.io.File(folder, NOW)
        runCatching {
            folder.mkdirs()
            if (now.length() > 0) now.copyTo(java.io.File(folder, BEFORE), overwrite = true)
            now.writeText("")
            file = now
        }
        for (line in history) store(line)
    }

    /** A line for the archive alone, not for the modem's log (each step of a lock). */
    @Synchronized
    fun note(text: String) = store(Line(System.currentTimeMillis(), -1, text))

    private fun store(line: Line) {
        val to = file ?: return
        writer.execute {
            runCatching {
                if (to.length() < FILE_MOST) to.appendText(
                    java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date(line.at)) + (if (line.slot >= 0) " [SIM ${line.slot + 1}]" else "") + "  ${line.text}\n",
                )
            }
        }
    }

    /** Recent lines of this app run, whichever log took them; for the debug archive. */
    private val history = ArrayDeque<Line>()
    private val lastSaid = HashMap<String, Long>()
    private var sink: ((Line) -> Boolean)? = null

    /** Adds an app event; [slot] is the SIM (0-based), or −1 if not SIM-specific. */
    fun add(text: String, slot: Int = -1) = put(text, slot, once = true)

    /**
     * Adds an app-generated event (a script's HTTP, FTP and ping steps: Http_Get_Start…), written as "Title: detail"
     * among the app's lines ([SCRIPT_EVENT] recognizes it when reading). Never deduplicated: a repeated step repeats.
     */
    fun event(title: String, detail: String?, slot: Int = -1) = put(if (detail.isNullOrEmpty()) title else "$title: $detail", slot, once = false)

    /** Script event names: "Title" or "Title: detail" at the start of an app line. */
    val SCRIPT_EVENT = Regex("^((?:Http_(?:Get|Post)|Ftp_(?:Download|Upload))_(?:Start|Connect|FirstData|Success|Failure)|Ping_(?:Start|End|Failure)|Mark)(?:: (.*))?$", RegexOption.DOT_MATCHES_ALL)

    /** Event name for a numbered location mark; logged like script events. */
    const val MARK = "Mark"

    private fun put(text: String, slot: Int, once: Boolean) {
        val line = Line(System.currentTimeMillis(), slot, text)
        val target = synchronized(this) {
            if (once) {
                val key = "$slot $text"
                if (lastSaid[key]?.let { line.at - it < REPEAT_MS } == true) return
                lastSaid[key] = line.at
                if (lastSaid.size > 64) lastSaid.entries.removeAll { line.at - it.value >= REPEAT_MS }
            }
            history.addLast(line)
            while (history.size > HISTORY_MAX) history.removeFirst()
            store(line)
            sink
        }
        if (target?.invoke(line) == true) return
        synchronized(this) {
            waiting.addLast(line)
            while (waiting.size > WAITING_MAX) waiting.removeFirst()
        }
    }

    /** Sets the line consumer; [sink] returns false when no log takes a line, which then waits for the next log. */
    @Synchronized
    fun attach(sink: (Line) -> Boolean) {
        this.sink = sink
    }

    /** Lines no log has taken yet, oldest first; returned only once. */
    @Synchronized
    fun drain(): List<Line> = waiting.toList().also { waiting.clear() }

    /** This run's last [HISTORY_MAX] lines, oldest first. */
    @Synchronized
    fun recent(): List<Line> = history.toList()

    private const val NOW = "journal.txt"
    private const val BEFORE = "journal-before.txt"
    private const val FILE_MOST = 256L shl 10
    private const val REPEAT_MS = 60_000L
    private const val HISTORY_MAX = 500
    private const val WAITING_MAX = 32
}
