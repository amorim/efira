package com.efira.app.modem.shizuku

import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import android.os.RemoteException
import com.efira.app.modem.SimControl
import com.efira.app.modem.qc.RootShell
import java.io.FileDescriptor
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Root access without Shizuku: takes the shell user's identity (`su 2000`) and sends each system service call through
 * Android's `service call`. A proxy's packed parcel becomes the command's words and the reply's words are unpacked by
 * the proxy, so code written for Shizuku ([ShellRadio], [SamsungNrMode]) works unchanged. For rooted phones the app has
 * no other way into, such as a Galaxy's Shannon. Calls passing app objects (callbacks, files) can't work ([hears]).
 *
 * [su] runs a command through `su` as the named user (null: root), returning output with errors mixed in; throws on
 * timeout.
 */
internal class RootGate(private val su: (user: String?, command: String, timeoutMs: Long) -> String = RootShell::runAs) : Gate {
    /**
     * The shell user where this phone's `su` accepts a user (Magisk and KernelSU do), else root itself, which also
     * passes telephony's checks under its own name ([caller]). Queried once.
     */
    private val user: String? by lazy { RootShell.SHELL_USER.takeIf { runCatching { su(it, "id -u", CHECK_MS).trim() == it }.getOrDefault(false) } }

    val asShellUser: Boolean get() = user != null

    private fun run(command: String, timeoutMs: Long): String = su(user, command, timeoutMs)

    /** Services known to exist: each checked once, a missing one again (it may not be up yet). */
    private val found = ConcurrentHashMap.newKeySet<String>()

    override fun binder(service: String): IBinder? {
        Hidden.lift()
        if (service !in found) {
            val said = run("service check ${service.asShellWord()}", CHECK_MS)
            if (!ServiceCall.found(said)) {
                if (ServiceCall.missing(said)) return null
                // Neither of the command's answers: it didn't run, which doesn't mean the service is missing.
                throw IOException("root's shell did not run `service`: " + (said.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }?.take(160) ?: "no output"))
            }
            found += service
        }
        return ShellBinder(service, ::run)
    }

    override fun shell(command: String, timeoutMs: Long): String = run(command, timeoutMs)

    override val caller: String get() = if (asShellUser) SHELL_PACKAGE else "root"

    override val hears: Boolean get() = false

    companion object {
        private const val CHECK_MS = 10_000L

        /** Timeout for one call; manual network selection waits for registration, minutes at worst. */
        const val CALL_MS = 150_000L
    }
}

/** A service behind [RootGate]: a proxy built on it packs each call into a parcel, sent here as one `service call`. */
private class ShellBinder(private val service: String, private val run: (String, Long) -> String) : IBinder {
    override fun transact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        val packed = try {
            data.marshall()
        } catch (objects: RuntimeException) {
            // A parcel holding a binder or a file descriptor can't be marshalled.
            throw UnsupportedOperationException("$service call $code hands over a callback or a file: not through root's shell")
        }
        // The command writes the call header (interface name) itself; only the bytes after it are passed.
        val from = ServiceCall.carriedFrom(packed)?.takeIf { it == opening(ServiceCall.interfaceIn(packed).orEmpty()) }
            ?: throw RemoteException("$service call $code: the call does not open as this Android's calls do")
        val out = try {
            run(ServiceCall.command(service, code, packed, from), RootGate.CALL_MS)
        } catch (failure: IOException) {
            throw RemoteException("$service call $code: ${failure.message}")
        }
        val answer = ServiceCall.answer(out)
        val bytes = answer.bytes ?: throw RemoteException("$service call $code: ${answer.problem}")
        // A two-way call always gets at least the "no exception" word; none at all means the call never reached the
        // service (no such transaction, or the shell may not make it).
        if (bytes.isEmpty() && flags and IBinder.FLAG_ONEWAY == 0) throw RemoteException("$service call $code: the service gave no answer")
        if (reply != null) {
            reply.unmarshall(bytes, 0, bytes.size)
            reply.setDataPosition(0)
        }
        return true
    }

    /** The byte size of this Android's call header for interface [name], measured on a real parcel. */
    private fun opening(name: String): Int {
        val parcel = Parcel.obtain()
        try {
            parcel.writeInterfaceToken(name)
            return parcel.dataSize()
        } finally {
            parcel.recycle()
        }
    }

    // The rest of IBinder: there is no service object here, only its name.
    override fun getInterfaceDescriptor(): String? = null
    override fun pingBinder(): Boolean = true
    override fun isBinderAlive(): Boolean = true
    override fun queryLocalInterface(descriptor: String): IInterface? = null
    override fun dump(fd: FileDescriptor, args: Array<out String>?) = Unit
    override fun dumpAsync(fd: FileDescriptor, args: Array<out String>?) = Unit
    override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) = Unit
    override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean = true
}

/** Converts a binder call's parcel bytes to `service call` words and back. Android-free, so unit-tested. */
internal object ServiceCall {
    /**
     * Where a call's payload starts in parcel [packed]: after the header every call has, one to three system words
     * (Android 9: strict mode policy; 10: plus work source; 11+: plus a header marker), then the interface name. Null
     * when the bytes don't start that way.
     */
    fun carriedFrom(packed: ByteArray): Int? = HEADERS.firstNotNullOfOrNull { header -> nameAt(packed, header)?.let { header + nameBytes(it.length) } }

    /** The interface named in a call parcel's header; null when the bytes aren't a call. */
    fun interfaceIn(packed: ByteArray): String? = HEADERS.firstNotNullOfOrNull { header -> nameAt(packed, header) }

    /** Newest layout first: an older layout's name would start inside a newer one's words, and fails to parse there. */
    private val HEADERS = listOf(12, 8, 4)

    /** Bytes of a parcel string: a length word, UTF-16 chars, a zero char, padded to a whole word. */
    private fun nameBytes(length: Int): Int = 4 + ((length + 1) * 2 + 3) / 4 * 4

    private fun nameAt(packed: ByteArray, at: Int): String? {
        if (at + 4 > packed.size) return null
        val length = word(packed, at)
        if (length !in 1..MAX_NAME || at + nameBytes(length) > packed.size) return null
        val name = String(CharArray(length) { (packed[at + 4 + it * 2].toInt() and 0xFF or (packed[at + 5 + it * 2].toInt() and 0xFF shl 8)).toChar() })
        val ended = packed[at + 4 + length * 2].toInt() == 0 && packed[at + 5 + length * 2].toInt() == 0
        return name.takeIf { ended && it.all { char -> char.isLetterOrDigit() && char.code < 128 || char in "._$" } }
    }

    private fun word(bytes: ByteArray, at: Int): Int =
        bytes[at].toInt() and 0xFF or (bytes[at + 1].toInt() and 0xFF shl 8) or (bytes[at + 2].toInt() and 0xFF shl 16) or (bytes[at + 3].toInt() and 0xFF shl 24)

    /** The command for call [number] of [service], passing [packed] from offset [from] as signed `i32` words. */
    fun command(service: String, number: Int, packed: ByteArray, from: Int): String {
        require((packed.size - from) % 4 == 0) { "a parcel of ${packed.size - from} bytes is not whole words" }
        return buildString {
            append("service call ").append(service.asShellWord()).append(' ').append(number)
            for (at in from until packed.size step 4) append(" i32 ").append(word(packed, at))
        }
    }

    /** A call's result: the reply [bytes] (empty for an empty reply), or the [problem]. */
    class Answer(val bytes: ByteArray?, val problem: String?)

    /**
     * Parses the command's output. `Result: Parcel(NULL)` is an empty reply; the command's own complaint (no such
     * service, a call it couldn't send) or an error in place of the parcel becomes [Answer.problem].
     */
    fun answer(out: String): Answer {
        val start = out.indexOf(RESULT)
        if (start < 0) return Answer(null, out.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }?.take(160) ?: "no answer")
        val said = out.substring(start + RESULT.length)
        if (said.trimStart().startsWith("Error")) return Answer(null, said.substringBefore('\n').trim().removeSuffix(")").take(160))
        // After the words come the reply's objects by offset; they aren't part of the words.
        val words = SimControl.parcelWords(out.substring(start).substringBefore("\nObject #")).orEmpty()
        val bytes = ByteArray(words.size * 4)
        for ((index, word) in words.withIndex()) for (byte in 0 until 4) bytes[index * 4 + byte] = (word ushr (byte * 8)).toByte()
        return Answer(bytes, null)
    }

    /** Whether `service check` reports the service found. */
    fun found(out: String): Boolean = out.lineSequence().any { it.trim().startsWith("Service ") && it.trim().endsWith(": found") }

    /** Whether `service check` reports the service missing (rather than saying nothing of the kind). */
    fun missing(out: String): Boolean = out.lineSequence().any { it.trim().startsWith("Service ") && it.trim().endsWith(": not found") }

    private const val RESULT = "Result: Parcel("
    private const val MAX_NAME = 255
}
