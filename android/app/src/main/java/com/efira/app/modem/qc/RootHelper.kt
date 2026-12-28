package com.efira.app.modem.qc

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import com.efira.app.modem.ModemJournal
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Why the modem can't be read with root; [message] is user-facing. [holder]: the app that reads it ([Reason.BUSY]), if known. */
class RootFailure(val reason: Reason, message: String, val holder: String? = null) : IOException(message) {
    enum class Reason {
        /** No `su`, or root access was refused (prompt or root manager). */
        NO_ROOT,

        /** The helper didn't start or can't be reached: not a Qualcomm modem, or the system blocks the app. */
        NO_HELPER,

        /**
         * Another app (another Efira build) reads the modem through its own helper of the same name and owns the
         * socket. Its helper is left alone; this app retries later.
         */
        BUSY,

        /** The helper disappeared after the modem had been read (killed, or a failed restart); retried later. */
        LOST,

        /** The helper runs, but the modem sends it nothing though a SIM is on the air; retried later. */
        SILENT;

        /** Root works here and the reading is tried again; the others stand for the app's run. */
        val passing: Boolean get() = this == BUSY || this == LOST || this == SILENT
    }
}

/**
 * Maps a root source's exception for the reading loop: a broken helper (connection failed again after the source's own
 * retry, or an unreadable reply) is [RootFailure.Reason.LOST], like one that went away, and is retried later instead
 * of crashing the app. Anything else is a bug and passes through unchanged.
 */
internal fun asRootFailure(caught: Throwable): Throwable = when (caught) {
    is RootFailure -> caught
    is IOException -> RootFailure(RootFailure.Reason.LOST, caught.message ?: "the helper broke off")
    is JSONException -> RootFailure(RootFailure.Reason.LOST, "a helper's reply could not be read (${caught.message?.take(80)})")
    else -> caught
}

/** The most of a helper's stderr shown with its failure; the whole file goes into the debug archive. */
private const val SAID_MOST = 400

/**
 * Why a helper that never answered gave up, from its stderr: its own lines, the last ones kept first (its final
 * attempts and what stopped it), joined with "; ", at most [SAID_MOST] characters. Left out: the linker's warnings,
 * which a dlopen refused by the default namespace prints in full before the helper's own short line on it, even when
 * a later way to open the library works; routes not tried; the list of the modem's QRTR services; and a reason
 * already kept under another name (the helper's summary repeats its last route's). Empty when nothing else is there.
 */
internal fun helperSaid(stderr: String): String {
    val lines = stderr.lineSequence().map { it.trim() }.filter {
        it.isNotEmpty() && !it.startsWith("WARNING: linker:") && !it.endsWith(": skipped") && !it.startsWith("QRTR: instance ")
    }.toList()
    val kept = ArrayDeque<String>()
    var size = 0
    for (line in lines.asReversed()) {
        val reason = line.substringAfter(": ")
        if (reason != line && kept.any { it.substringAfter(": ") == reason }) continue
        val more = line.length + if (kept.isEmpty()) 0 else 2
        if (size + more > SAID_MOST) {
            if (kept.isEmpty()) kept.add(line.take(SAID_MOST - 1) + "…")
            break
        }
        kept.addFirst(line)
        size += more
    }
    return kept.joinToString("; ")
}

/** Whether the app may run as root, as last asked: not yet, no `su` at all, refused, granted. */
enum class RootAccess { UNKNOWN, NO_SU, DENIED, GRANTED }

/** Runs commands through `su` (provided by Magisk, KernelSU or APatch), in shells kept open between them ([LentShells]). */
internal object RootShell {
    private val shells = LentShells { user -> ProcessBuilder(listOfNotNull("su", user, "-c", "exec sh")).redirectErrorStream(true).start() }

    private val streams = RootStreams({ ProcessBuilder("su", "-c", "exec sh 2>/dev/null").start() }, { pid -> run("kill $pid") })

    /** The result of [ask]; UNKNOWN until asked (or while asking again). */
    val access = kotlinx.coroutines.flow.MutableStateFlow(RootAccess.UNKNOWN)

    /**
     * Asks for root once per app run (the root manager prompts then) and keeps the answer. Concurrent callers wait for
     * the same prompt instead of raising a second one; a refusal isn't asked again until [forget] or the next start.
     */
    @Synchronized
    fun ask(): RootAccess {
        access.value.takeIf { it != RootAccess.UNKNOWN }?.let { return it }
        val answer = when (if (leftOut()) null else isRoot()) {
            null -> RootAccess.NO_SU
            false -> RootAccess.DENIED
            true -> RootAccess.GRANTED
        }
        access.value = answer
        return answer
    }

    /** Debug builds can pretend the phone has no `su`: `adb shell setprop debug.efira.noroot 1`, then [forget] or a restart. */
    fun leftOut(): Boolean = com.efira.app.BuildConfig.DEBUG && runCatching {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, "debug.efira.noroot") == "1"
    }.getOrDefault(false)

    /** Drops the answer and the open shells, so the root manager is asked anew. */
    @Synchronized
    fun forget() {
        access.value = RootAccess.UNKNOWN
        shells.close()
        streams.close()
    }

    class Result(val code: Int, val out: String)

    /** Runs [command] as root; null when there is no `su` at all. What it leaves in the background must not hold its output. */
    fun run(command: String, timeoutMs: Long = 20_000): Result? = try {
        shells.run(null, command, timeoutMs).let { Result(it.code, it.out) }
    } catch (_: IOException) {
        null
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        Result(-1, "")
    }

    /** Starts a command (by its words) that runs as root until stopped. Throws an [IOException] when there is no `su`. */
    fun stream(command: Array<String>): com.efira.app.modem.shizuku.Running = streams.start(command)

    /** Runs [command] as [user] (null: root) and returns its output, errors mixed in; throws on timeout. */
    fun runAs(user: String?, command: String, timeoutMs: Long): String {
        val answer = try {
            shells.run(user, command, timeoutMs)
        } catch (failure: IOException) {
            throw IOException("no su on this phone", failure)
        }
        if (answer.late) throw IOException("no answer within ${timeoutMs / 1000} s")
        return answer.out
    }

    /** [runAs] Android's shell user: its permissions and package. */
    fun runAsShellUser(command: String, timeoutMs: Long): String = runAs(SHELL_USER, command, timeoutMs)

    /** Android's shell user ID, as passed to `su`. */
    const val SHELL_USER = "2000"

    private fun isRoot(): Boolean? = run("id -u")?.let { it.code == 0 && it.out.trim() == "0" }
}

/**
 * Whether a helper that already runs answers. Root is asked first: a helper outlives the access it was started with (a
 * temporary root, access taken back), and the modem read through it would count as read with root, which keeps
 * Shizuku's readings out while nothing else of root works. Then [busy]: another app's helper in use isn't contacted at
 * all, as it serves one client at a time and a request would wait out the whole timeout.
 */
internal inline fun reachRunning(ask: () -> RootAccess, busy: () -> Unit, connect: () -> Boolean): Boolean {
    when (ask()) {
        RootAccess.NO_SU -> throw RootFailure(RootFailure.Reason.NO_ROOT, "su not found")
        RootAccess.DENIED, RootAccess.UNKNOWN -> throw RootFailure(RootFailure.Reason.NO_ROOT, "root denied")
        RootAccess.GRANTED -> Unit
    }
    busy()
    return connect()
}

/**
 * One of the root helpers (modemd/): copied next to the app's files, started as root, and spoken to over its abstract
 * socket with one JSON line each way. Each side checks the other through the kernel (SO_PEERCRED): the helper admits
 * only this app's uid, and the app talks only to a root process, since anyone can take a socket name but not a uid.
 * A helper exits by itself once nobody asks it anything.
 *
 * SELinux is never switched off. Where the policy blocks an app from a root process's socket, one live rule is added
 * through the root manager's own tool (lost on reboot); if that doesn't help, the helper is reported unreachable.
 */
internal class RootHelper(
    private val context: Context,
    /** The file in the APK's assets, and the process name on the phone (unique, so nothing else is ever killed). */
    private val asset: String,
    private val process: String,
    private val socketName: String,
    /** The helper version bundled with the app; a running helper reporting another is stopped and replaced. */
    private val version: String? = null,
    /** A Java helper: the asset is a dex run with app_process from this class (the process is named [process]). */
    private val javaMain: String? = null,
    /**
     * How long to wait for a just-started helper. The MediaTek one first waits for its predecessor to exit (restoring
     * the modem's log port and closing its md_monitor session takes seconds on a Helio), and a start given up on leaves
     * the phone on Android's readings until root access is checked again.
     */
    private val startupMs: Long = 3_000,
    /** Extra arguments besides uid and socket name, evaluated at each start (a setting may change them). */
    private val arguments: () -> String = { "" },
    /** The helper exits at once, with a word on why, where it finds nothing to read: a start is then not waited out. */
    private val leaves: Boolean = false,
) : HelperLink {
    private val dir get() = File(context.filesDir, "modem")
    private val binary get() = File(dir, process)
    private val errors get() = File(context.cacheDir, "$process.err")

    private var socket: LocalSocket? = null
    private var reader: HelperInput? = null
    private var writer: OutputStream? = null

    /** The version a replaced helper of another build reported in [connect] (for the log). */
    private var replaced: String? = null

    /**
     * The command that stops this app's running helper and nothing else. A native one is matched by its file (the start
     * of its command line), so another app's same-named helper is never touched: Efira's release and debug builds share
     * helper names. An app_process one is "main" to the kernel (its comm) and its command line is just its name, so it
     * is matched by that.
     */
    private val kill get() = if (javaMain != null) "pkill -f '^$process( |\$)'" else "pkill -f '^${binary.absolutePath}( |\$)'"

    /** Whether this helper was started before in this app run (a restart means the last one went away). */
    private var started = false

    /** Connects to a running helper, or starts one. */
    @Synchronized
    override fun ensure() {
        if (socket != null) return
        if (reachRunning(RootShell::ask, ::busy, ::connect)) return

        clear()
        install()
        start()
        if (await(FIRST_WAIT_MS)) return journalStart(null)
        if (leaves && left()) return refused()
        // Running but unreachable: let apps connect to the root manager's processes, then retry for as long as a
        // helper may take to start ([startupMs]).
        val ruled = allowSocket()
        if ((ruled || startupMs > FIRST_WAIT_MS) && await(maxOf(startupMs - FIRST_WAIT_MS, FIRST_WAIT_MS))) {
            return journalStart(if (ruled) "reachable after an SELinux rule (or a longer start)" else "reachable after a longer start")
        }
        refused()
    }

    /** The helper just started runs no more and has said why. */
    private fun left(): Boolean =
        runCatching { errors.length() }.getOrDefault(0) > 0 && RootShell.run(kill.replaceFirst("pkill", "pgrep"))?.let { it.code == 1 && it.out.isBlank() } == true

    /** The start is given up: throws why, from the helper's own words. */
    private fun refused(): Nothing {
        val stderr = runCatching { errors.readText() }.getOrDefault("")
        val said = helperSaid(stderr)
        stop()
        ModemJournal.add("$process unreachable" + if (said.isEmpty()) "" else ": $said")
        // A helper that ran earlier in this app run reads this modem, so retry later. Same if its name was still
        // taken (an old helper that won't exit): neither means the modem can't be read.
        val again = started || "already in use" in stderr
        throw RootFailure(if (again) RootFailure.Reason.LOST else RootFailure.Reason.NO_HELPER, said.ifEmpty { "$process unreachable" })
    }

    /**
     * This app's own helper that didn't answer but still holds the socket is stuck (e.g. a MediaTek helper waiting on
     * the phone's logger after the app closed, seen on a Dimensity 8400). It is told to exit, waited for, and killed if
     * needed; the next one restores what it left (the modem log port). One that released the socket is exiting
     * normally, however long restoring takes (seconds on a Helio): it is left alone and the next one waits for it.
     */
    private fun clear() {
        // By PID, taken once: the helper started after this must not be the one killed.
        val said = RootShell.run(
            "grep -qE ' 00010000 0001 01 [0-9]+ @$socketName\$' /proc/net/unix || exit 0; " +
                "p=\$(pgrep ${kill.removePrefix("pkill ")}); [ -n \"\$p\" ] || exit 0; kill \$p; " +
                "alive() { for x in \$p; do [ -d /proc/\$x ] && return 0; done; return 1; }; " +
                "e=\$((\$(date +%s)+$CLEAR_S)); while alive && [ \$(date +%s) -lt \$e ]; do sleep 0.25; done; " +
                "if alive; then kill -9 \$p; echo killed; else echo left; fi",
            (CLEAR_S + 8) * 1_000L,
        )?.out?.trim().orEmpty()
        when {
            said == "killed" -> ModemJournal.add("$process did not answer and did not leave: killed")
            said == "left" -> ModemJournal.add("$process did not answer: stopped")
        }
    }

    /**
     * Another app's helper with this name: while that app runs and the helper has a client, the modem is that app's
     * ([RootFailure.Reason.BUSY]). One with no client, or whose app is gone, holds the socket for nobody and is stopped
     * so this app's can start. Only a native helper names the app it serves (its `-uid`).
     */
    private fun busy() {
        if (javaMain != null) return
        val listing = RootShell.run(
            "for p in \$(pidof $process); do echo \"pid \$p \$(tr '\\0' ' ' < /proc/\$p/cmdline)\"; done; " +
                "echo \"clients \$(grep -cE ' 03 [0-9]+ @$socketName\$' /proc/net/unix)\"",
        )?.out ?: return
        val clients = Regex("""clients (\d+)""").find(listing)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        for (line in listing.lines()) {
            val pid = Regex("""^pid (\d+) """).find(line)?.groupValues?.get(1) ?: continue
            val uid = Regex(""" -uid (\d+)""").find(line)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            if (uid == Process.myUid()) continue
            // The app is identified by the helper's file (its files directory): Android hides other apps' names.
            val owner = Regex("""/data/(?:user/\d+|data)/([A-Za-z0-9_.]+)/""").find(line)?.groupValues?.get(1)
            // An app that can't be identified counts as running, so a helper with a client is left alone.
            val running = owner == null || RootShell.run("pidof $owner")?.out?.isNotBlank() == true
            if (running && clients > 0) throw RootFailure(RootFailure.Reason.BUSY, "${owner ?: "Another app"} reads the modem ($process): close it to read here", owner)
            ModemJournal.add("$process of ${owner ?: "uid $uid"} stopped (${if (running) "it had no client" else "its app no longer runs"})")
            RootShell.run("kill $pid")
        }
    }

    /** Logs a helper start to the modem log: which build, and whether it replaced another or came back. */
    private fun journalStart(how: String?) {
        val what = listOfNotNull(
            replaced?.let { "in place of $it" },
            "again (the last one had gone)".takeIf { started && replaced == null },
            how,
        )
        ModemJournal.add("$process ${version ?: ""} started".replace("  ", " ") + if (what.isEmpty()) "" else ", " + what.joinToString(", "))
        replaced = null
        started = true
    }

    /**
     * One request, one reply. An I/O failure closes the connection and the next [ensure] starts over. So does a reply
     * that isn't JSON: replies are then out of step with requests and can't be trusted. It surfaces as an
     * IOException, since a raw JSONException crashed the app.
     */
    @Synchronized
    override fun request(body: JSONObject): JSONObject {
        val line = requestLine(body)
        return try {
            helperReply(process, line)
        } catch (failure: IOException) {
            close()
            throw failure
        }
    }

    /**
     * A request whose reply is a JSON line followed by as many bytes as its "bytes" says (the raw stream, "diag").
     * Returns the line and the bytes (none if the reply has no "bytes").
     */
    @Synchronized
    override fun requestBytes(body: JSONObject): Pair<JSONObject, ByteArray> {
        val out = writer ?: throw IOException("$process not connected")
        val input = reader ?: throw IOException("$process not connected")
        try {
            out.write((body.toString() + "\n").toByteArray())
            out.flush()
            val line = helperReply(process, input.readLine() ?: throw IOException("$process closed the connection"))
            val size = line.optLong("bytes", 0)
            if (size < 0 || size > MOST_BYTES) throw IOException("$process announced $size bytes")
            return line to input.readBytes(size.toInt())
        } catch (failure: Exception) {
            close()
            throw if (failure is IOException) failure else IOException(failure)
        }
    }

    /** [request] returning the reply text as the helper wrote it (logs store it that way). */
    @Synchronized
    override fun requestLine(body: JSONObject): String {
        val out = writer ?: throw IOException("$process not connected")
        val input = reader ?: throw IOException("$process not connected")
        try {
            out.write((body.toString() + "\n").toByteArray())
            out.flush()
            return input.readLine() ?: throw IOException("$process closed the connection")
        } catch (failure: Exception) {
            close()
            throw if (failure is IOException) failure else IOException(failure)
        }
    }

    @Synchronized
    override fun close() {
        runCatching { socket?.close() }
        socket = null
        reader = null
        writer = null
    }

    /** Asks the helper to exit (it would by itself after a while) and makes sure it has. */
    @Synchronized
    override fun stop() {
        close()
        RootShell.run(kill)
    }

    private fun connect(): Boolean {
        val candidate = LocalSocket()
        return try {
            candidate.connect(LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT))
            // The helper must be root's; anything else holding the name isn't spoken to.
            if (candidate.peerCredentials.uid != 0) throw IOException("@$socketName is not root's")
            candidate.soTimeout = TIMEOUT_MS
            socket = candidate
            reader = HelperInput(candidate.inputStream)
            writer = candidate.outputStream
            // A helper of another build (left running by an older app version) isn't spoken to: it is replaced.
            val hello = request(JSONObject().put("cmd", "version"))
            if (!hello.optBoolean("ok")) throw IOException("refused")
            if (version != null && hello.optString("version") != version) {
                replaced = hello.optString("version").ifEmpty { "a helper without a version" }
                RootShell.run(kill)
                throw IOException("another build of $process")
            }
            true
        } catch (_: IOException) {
            runCatching { candidate.close() }
            close()
            false
        }
    }

    private fun await(ms: Long): Boolean {
        val began = android.os.SystemClock.elapsedRealtime()
        val until = began + ms
        do {
            if (connect()) return true
            Thread.sleep(250)
            if (leaves && android.os.SystemClock.elapsedRealtime() - began > LEAVES_MS && left()) return false
        } while (android.os.SystemClock.elapsedRealtime() < until)
        return false
    }

    /** Installs the helper from the APK when missing or after an app update. */
    private fun install() {
        dir.mkdirs()
        val stamp = File(dir, "$process.stamp")
        val wanted = "${context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime}"
        if (!binary.isFile || runCatching { stamp.readText() }.getOrNull() != wanted) {
            // Stop the running copy; it takes a moment to exit (the DIAG helper unsubscribes first), and while it runs
            // its file can't be written (ETXTBSY, on every app update). The new file is written beside it and renamed
            // over it, which works while the old one still runs.
            sweep(dir)
            RootShell.run(kill)
            val fresh = File(dir, "$process.new")
            fresh.delete()
            context.assets.open(asset).use { input -> fresh.outputStream().use { input.copyTo(it) } }
            if (!fresh.renameTo(binary)) {
                binary.delete()
                if (!fresh.renameTo(binary)) throw IOException("$process could not be put in place")
            }
            stamp.writeText(wanted)
        }
        if (javaMain != null) binary.setReadOnly() else binary.setExecutable(true, false)
        // Left behind by older builds for a helper that took a token.
        File(dir, "$process.token").delete()
    }

    private fun start() {
        errors.delete()
        val arguments = listOf("-uid ${Process.myUid()} -name $socketName", arguments()).filter { it.isNotEmpty() }.joinToString(" ")
        val launch = if (javaMain != null) {
            "CLASSPATH='${binary.absolutePath}' setsid app_process /system/bin --nice-name=$process $javaMain"
        } else {
            "setsid '${binary.absolutePath}'"
        }
        RootShell.run("$launch $arguments </dev/null >/dev/null 2>'${errors.absolutePath}' &")
    }

    /** `allow untrusted_app <root's domain> unix_stream_socket connectto`, live, by whichever tool the phone has. */
    private fun allowSocket(): Boolean {
        var applied = false
        // KernelSU's root runs in "ksu" (older versions "su"), and KernelSU already lets every domain connect to it.
        for (domain in listOf("magisk", "su", "ksu")) {
            val rule = "allow untrusted_app $domain unix_stream_socket connectto"
            val command = "magiskpolicy --live '$rule' 2>/dev/null || /data/adb/magisk/magiskpolicy --live '$rule' 2>/dev/null" +
                " || ksud sepolicy patch '$rule' 2>/dev/null || /data/adb/ksud sepolicy patch '$rule' 2>/dev/null"
            if (RootShell.run(command)?.code == 0) applied = true
        }
        return applied
    }

    private companion object {
        const val TIMEOUT_MS = 8_000

        /** Max bytes a reply may announce after its line (a raw stream reply holds about 1 MB). */
        const val MOST_BYTES = 16L shl 20

        /** How long an unresponsive helper may take to exit before it is killed, s. */
        const val CLEAR_S = 9

        /** How long a helper usually takes to answer once started. */
        const val FIRST_WAIT_MS = 3_000L

        /** A helper that [leaves] is asked after from this long after its start. */
        const val LEAVES_MS = 700L

        /** Prefix of every helper's process name. */
        const val PREFIX = "efira-"

        /**
         * Helpers of an older version that named them differently, on the first start after an update: [kill] can't
         * find them by the current names, and they would hold the modem's port beside the new ones. Whatever still runs
         * from the helpers' folder is stopped and waited for, then its files are deleted (no current helper runs yet).
         * An app_process helper isn't found this way (its command line is its name); it exits by itself.
         */
        @Synchronized
        fun sweep(dir: File) {
            val old = dir.listFiles { file -> file.name.endsWith(".stamp") && !file.name.startsWith(PREFIX) }.orEmpty().map { it.name.removeSuffix(".stamp") }
            if (old.isEmpty()) return
            val running = "pgrep -f '^${dir.absolutePath}/'"
            RootShell.run("pkill -f '^${dir.absolutePath}/'; i=0; while $running >/dev/null && [ \$i -lt 60 ]; do sleep 0.25; i=\$((i+1)); done", 20_000)
            for (name in old) for (suffix in listOf("", ".stamp", ".token", ".new")) File(dir, name + suffix).delete()
            ModemJournal.add("helpers of an earlier build stopped: ${old.joinToString(", ")}")
        }
    }
}

/**
 * Parses a helper's reply line as JSON; throws [IOException] if it isn't. The message gives only the line's length,
 * not its content (it may be arbitrary bytes).
 */
internal fun helperReply(process: String, line: String): JSONObject = try {
    JSONObject(line)
} catch (failure: JSONException) {
    throw IOException("$process sent a reply that is not JSON (${line.length} characters)", failure)
}

/**
 * Reads a helper's replies: text lines (UTF-8, up to a newline) and, after a line that announces them, raw bytes, both
 * from one buffer so neither consumes the other's data.
 */
internal class HelperInput(private val input: InputStream) {
    private val buffer = ByteArray(64 * 1024)
    private var at = 0
    private var end = 0

    private fun fill(): Boolean {
        at = 0
        end = input.read(buffer)
        if (end <= 0) {
            end = 0
            return false
        }
        return true
    }

    /** The next line without its terminator (a "\r" before the newline is dropped too); null at end of stream. */
    fun readLine(): String? {
        var line: ByteArrayOutputStream? = null
        while (true) {
            if (at == end && !fill()) return line?.let { String(it.toByteArray(), Charsets.UTF_8) }
            val from = at
            while (at < end && buffer[at] != '\n'.code.toByte()) at++
            if (at < end) {
                var stop = at
                at++
                if (line == null) {
                    if (stop > from && buffer[stop - 1] == '\r'.code.toByte()) stop--
                    return String(buffer, from, stop - from, Charsets.UTF_8)
                }
                line.write(buffer, from, stop - from)
                val bytes = line.toByteArray()
                val length = if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) bytes.size - 1 else bytes.size
                return String(bytes, 0, length, Charsets.UTF_8)
            }
            (line ?: ByteArrayOutputStream(2 * (end - from)).also { line = it }).write(buffer, from, end - from)
        }
    }

    /** Exactly [size] bytes. */
    fun readBytes(size: Int): ByteArray {
        val out = ByteArray(size)
        var got = 0
        while (got < size) {
            if (at == end && !fill()) throw EOFException("$got of $size bytes")
            val n = minOf(size - got, end - at)
            System.arraycopy(buffer, at, out, got, n)
            at += n
            got += n
        }
        return out
    }
}
