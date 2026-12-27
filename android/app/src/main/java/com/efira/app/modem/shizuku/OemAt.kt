package com.efira.app.modem.shizuku

import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import dalvik.system.PathClassLoader
import java.io.File
import java.io.IOException
import java.lang.reflect.Method
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread

/**
 * AT commands to the modem without root, through a vendor telephony service that forwards them to the radio software
 * (MediaTek's OEM request, a vendor "send AT" call, Unisoc's radio tools). Services and forms vary by vendor and
 * firmware, so likely candidates are tried once and the first to answer a plain `AT` is kept.
 *
 * [subscription] maps a slot to its subscription, for Motorola's form.
 */
internal class OemAt(
    private val gate: Gate,
    private val mediatek: Boolean,
    private val subscription: (slot: Int) -> Int,
    private val log: (String) -> Unit = {},
    /** Without root on a UNISOC phone: AT through the phone's log service as the shell user. */
    private val unisocShell: UnisocAtBridge? = null,
    /** On a rooted UNISOC phone: an AT ring of the modem's, held by the app's own helper. It names no SIM. */
    private val unisocRing: UnisocAtBridge? = null,
) {
    private class Way(val name: String, val testMs: Long, val method: Boolean, val sided: Boolean = true, val send: (slot: Int, command: String) -> String) {
        /** A vendor AT call that returns only the reply lines, never the final OK. */
        var bare = false
    }

    private val way: Way? by lazy { runCatching { find() }.onFailure { log("AT through telephony: ${it.message}") }.getOrNull() }

    /** True when a path exists; the first call searches for it (slow on phones with many services). */
    val available: Boolean get() = way != null

    /** The path found, as service and call ("phoneEx.invokeOemRilRequestRawBySlot"). */
    val name: String? get() = way?.name

    /** False when the path ignores the slot and reaches the main SIM: nothing for the other SIM may use it. */
    val namesSim: Boolean get() = way?.sided != false

    /**
     * Sends one command to [slot]'s modem side; returns the reply lines with the final result (`OK`, `ERROR`,
     * `+CME ERROR…`), without the echo. Throws without a path or without an answer within [waitMs].
     */
    fun send(slot: Int, command: String, waitMs: Long = ANSWER_MS): String {
        val way = way ?: throw IOException("no telephony service of this phone passes AT commands on")
        return exchange(way, slot, command, waitMs)
    }

    private fun exchange(way: Way, slot: Int, command: String, waitMs: Long): String {
        // A binder call can't be interrupted: a hung one is abandoned on its thread.
        val task = FutureTask { way.send(slot, command) }
        thread(name = "efira-oem-at", isDaemon = true) { task.run() }
        var reply = try {
            task.get(waitMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            throw IOException("the modem did not answer $command in time")
        } catch (failure: ExecutionException) {
            val cause = failure.cause ?: failure
            throw cause as? IOException ?: IOException("${way.name} refused $command (${cause.javaClass.simpleName}: ${cause.message})")
        }
        // MediaTek's own AT call reports a modem ERROR this way.
        if (reply.trimStart().startsWith("Fail for slotId")) reply = "ERROR"
        val lines = atLines(reply, command)
        if (lines.isEmpty() && !way.bare) throw IOException("$command got no answer through ${way.name}")
        return (if (way.bare && lines.none(::isAtVerdict)) lines + "OK" else lines).joinToString("\n")
    }

    // ── Finding the way ──

    private fun find(): Way? {
        val listed = services()
        val candidates = sequence {
            unisocRing?.let { ring ->
                yield(Way("the root helper's AT ring", BRIDGE_TEST_MS, method = false, sided = false) { slot, command -> ring.send(slot, command) })
            }
            unisocShell?.let { bridge ->
                yield(Way("log_service.sendAt", BRIDGE_TEST_MS, method = false) { slot, command -> bridge.send(slot, command) })
            }
            for (unisoc in UNISOC) if (unisoc.service in listed) {
                shellBinderOf(unisoc.service)?.let { yield(unisocWay(unisoc, it)) }
            }
            extRadioWay(listed)?.let { yield(it) }
            val makers = listOf(MEDIATEK_SERVICE) + listed.keys.filter {
                it != MEDIATEK_SERVICE && it != PHONE_SERVICE && it != EXT_RADIO_SLOT1 && it != EXT_RADIO_SLOT2 && SERVICE_NAMES.containsMatchIn(it)
            }
            for (service in makers) yieldAll(waysOf(service, listed[service], rawOnly = false))
            // Telephony's own interface also passes OEM requests to the radio's software; only MediaTek's answers.
            if (mediatek) yieldAll(waysOf(PHONE_SERVICE, listed[PHONE_SERVICE], rawOnly = true))
        }
        for (way in candidates) {
            val reply = try {
                exchange(way, 0, "AT", way.testMs)
            } catch (failure: Exception) {
                log("${way.name}: ${failure.message}")
                continue
            }
            val lines = reply.lines()
            when {
                lines.any { it == "OK" } -> return way
                // Some vendors' AT calls return the reply without its final line.
                way.method && lines.none(::isAtVerdict) -> return way.also { it.bare = true }
                else -> {
                    log("${way.name} answered AT with: ${lines.joinToString(" ")}")
                    if (mediatek && way.method && passesModemCommands(way)) return way
                }
            }
        }
        return null
    }

    /**
     * MediaTek's own AT call may answer a bare `AT` with ERROR and still pass the modem's commands (an MT6899 and an
     * MT6991 with Android 16–17, where both OEM requests gave RIL error 2). The modem's own RAT query decides: a `+ERAT:`
     * answer without an error takes the way.
     */
    private fun passesModemCommands(way: Way): Boolean {
        val said = try {
            exchange(way, 0, MODEM_QUERY, way.testMs).lines()
        } catch (failure: Exception) {
            log("${way.name}: ${failure.message}")
            return false
        }
        log("${way.name} answered $MODEM_QUERY with: ${said.joinToString(" ")}")
        if (said.none { it.startsWith("+ERAT:") } || said.any { it != "OK" && isAtVerdict(it) }) return false
        if (said.none(::isAtVerdict)) way.bare = true
        return true
    }

    /** The phone's services with their interface descriptors, from the shell's `service list`. */
    private fun services(): Map<String, String?> = gate.shell("service list").lineSequence().mapNotNull { line ->
        val match = SERVICE_LINE.find(line) ?: return@mapNotNull null
        match.groupValues[1] to match.groupValues[2].ifEmpty { null }
    }.toMap()

    /** A vendor service the app can't see in ServiceManager: fetched as the shell's user. */
    private fun shellBinderOf(service: String, logMissing: Boolean = true): IBinder? {
        val binder = try {
            gate.found(service)
        } catch (failure: Exception) {
            log("$service: ${failure.message}")
            return null
        }
        if (binder == null && logMissing) log("$service: not found as ${gate.caller}")
        return binder
    }

    /** A service's forms: OEM request by slot, without slot, by subscription (Motorola), then "send AT" calls. */
    private fun waysOf(service: String, descriptor: String?, rawOnly: Boolean): List<Way> {
        val binder = shellBinderOf(service, logMissing = false) ?: return emptyList()
        val kind = descriptor ?: runCatching { binder.interfaceDescriptor }.getOrNull() ?: return emptyList()
        if (kind.isBlank()) return emptyList()
        val target = runCatching { binder.asHidden(kind, MakerFramework.type("$kind\$Stub")?.classLoader) }.getOrElse {
            if (service == MEDIATEK_SERVICE) log("$service ($kind): its class is not found")
            return emptyList()
        }
        val methods = target.javaClass.methods
        val int = Int::class.javaPrimitiveType
        val bytes = ByteArray::class.java
        fun raw(name: String, vararg types: Class<*>?) = methods.firstOrNull { it.name == name && it.returnType == int && it.parameterTypes.contentEquals(types) }
        fun viaBuffer(method: Method, sided: Boolean = true, first: (slot: Int) -> Int?) = Way("$service.${method.name}", RAW_TEST_MS, method = false, sided = sided) { slot, command ->
            val buffer = ByteArray(BUFFER)
            val request = command.toByteArray(Charsets.US_ASCII)
            val key = first(slot)
            val length = (if (key == null) method.callOn(target, request, buffer) else method.callOn(target, key, request, buffer)) as Int
            // A negative length is the radio's error number.
            if (length < 0) "RIL error ${-length}\nERROR" else String(buffer, 0, minOf(length, buffer.size), Charsets.ISO_8859_1)
        }
        val ways = ArrayList<Way>()
        raw("invokeOemRilRequestRawBySlot", int, bytes, bytes)?.let { ways += viaBuffer(it) { slot -> slot } }
        raw("invokeOemRilRequestRaw", bytes, bytes)?.let { ways += viaBuffer(it, sided = false) { null } }
        raw("vendorInvokeOemRilRequestRawSync", int, bytes, bytes)?.let { ways += viaBuffer(it) { slot -> subscription(slot) } }
        if (!rawOnly) for (method in methods.filter { AT_CALL.containsMatchIn(it.name) }) atCall(service, target, method)?.let { ways += it }
        return ways
    }

    /** A vendor's "send AT command" call in one of its known signatures; null for any other. */
    private fun atCall(service: String, target: Any, method: Method): Way? {
        val types = method.parameterTypes
        val int = Int::class.javaPrimitiveType
        val text = String::class.java
        val bytes = ByteArray::class.java
        val name = "$service.${method.name}(${types.joinToString(", ") { it.simpleName }})"
        fun now(sided: Boolean = true, arguments: (slot: Int, command: String) -> Array<Any?>) = Way(name, CALL_TEST_MS, method = true, sided = sided) { slot, command ->
            // A call without text returns only the modem's verdict: a boolean, or an int that is negative on failure.
            when (val answer = method.callOn(target, *arguments(slot, command))) {
                null -> ""
                is Boolean -> if (answer) "OK" else "ERROR"
                is Int -> if (answer < 0) "ERROR" else "OK"
                else -> spoken(answer) ?: answer.toString()
            }
        }
        // The answer arrives on a vendor-typed listener ([Ear]) passed to the call: its first callback's texts.
        fun later(listener: Class<*>, arguments: (slot: Int, command: String, listener: Any) -> Array<Any?>): Way? {
            if (!listener.isInterface || !IInterface::class.java.isAssignableFrom(listener)) return null
            return Way(name, CALL_TEST_MS, method = true) { slot, command ->
                val told = ArrayBlockingQueue<String>(1)
                val ear = Ear(listener) { _, carried -> told.offer(carried.mapNotNull(::spoken).joinToString("\n")) }
                method.callOn(target, *arguments(slot, command, ear.listener))
                told.poll(LISTENER_MS, TimeUnit.MILLISECONDS) ?: throw IOException("$name never told its answer to $command")
            }
        }
        return when {
            types.contentEquals(arrayOf(text)) -> now(sided = false) { _, command -> arrayOf(command) }
            types.contentEquals(arrayOf(bytes)) -> now(sided = false) { _, command -> arrayOf(command.toByteArray(Charsets.US_ASCII)) }
            types.contentEquals(arrayOf(int, text)) -> now { slot, command -> arrayOf(slot, command) }
            types.contentEquals(arrayOf(int, bytes)) -> now { slot, command -> arrayOf(slot, command.toByteArray(Charsets.US_ASCII)) }
            types.size == 4 && types[0] == int && types[1] == Long::class.javaPrimitiveType && types[2] == text ->
                later(types[3]) { slot, command, listener -> arrayOf(slot, System.nanoTime(), command, listener) }
            types.size == 3 && types[0] == int && types[1] == text -> later(types[2]) { slot, command, listener -> arrayOf(slot, command, listener) }
            else -> null
        }
    }

    // ── Unisoc ──

    /** A Unisoc radio tool: its service, the transaction code of its "send AT", and the request and reply layouts. */
    private class Unisoc(val service: String, val name: String, val code: Int, val write: Parcel.(slot: Int, command: String) -> Unit, val read: Parcel.() -> String) {
        /** AIDL interfaces the shell gets by name; the app itself may not call getInterfaceDescriptor. */
        val interfaceName: String? get() = if (service == TOOL_CONTROL_SERVICE) "vendor.sprd.hardware.tool.IToolControl" else null
    }

    /** Their classes aren't loadable by the app, so each call is laid out by hand ([callByNumber]). */
    private fun unisocWay(tool: Unisoc, binder: IBinder) = Way(tool.name, RAW_TEST_MS, method = false) { slot, command ->
        val named = tool.interfaceName
        if (named != null) {
            binder.callByNumberAs(named, tool.code, { tool.write(this, slot, command) }) { tool.read(this) }
        } else {
            binder.callByNumber(tool.code, { tool.write(this, slot, command) }) { tool.read(this) }
        }
    }

    /**
     * The modem's extended radio service: `sendCmdSync(slot, line)` is the call the tool service itself uses to reach
     * the AT channel. One service per SIM, so the way keeps both.
     */
    private fun extRadioWay(listed: Map<String, String?>): Way? {
        val first = if (EXT_RADIO_SLOT1 in listed) shellBinderOf(EXT_RADIO_SLOT1, logMissing = false) else null
        val second = if (EXT_RADIO_SLOT2 in listed) shellBinderOf(EXT_RADIO_SLOT2, logMissing = false) else null
        if (first == null && second == null) return null
        return Way("IExtRadioModem.sendCmdSync", RAW_TEST_MS, method = false) { slot, command ->
            val binder = (if (slot == 1) second else first) ?: throw IOException("no IExtRadioModem for slot ${slot + 1}")
            binder.callByNumberAs(EXT_RADIO_INTERFACE, EXT_RADIO_SEND_SYNC, {
                writeInt(slot)
                writeString(command)
            }) { readString().orEmpty() }
        }
    }

    private companion object {
        const val PHONE_SERVICE = "phone"
        const val TOOL_CONTROL_SERVICE = "vendor.sprd.hardware.tool.IToolControl/default"
        const val EXT_RADIO_INTERFACE = "vendor.unisoc.hardware.radio.modem.IExtRadioModem"
        const val EXT_RADIO_SLOT1 = "$EXT_RADIO_INTERFACE/slot1"
        const val EXT_RADIO_SLOT2 = "$EXT_RADIO_INTERFACE/slot2"
        const val EXT_RADIO_SEND_SYNC = 5

        /** MediaTek's telephony extension. */
        const val MEDIATEK_SERVICE = "phoneEx"

        /** MediaTek's RAT query: every MediaTek modem has it, unlike the band commands, which differ by generation. */
        const val MODEM_QUERY = "AT+ERAT?"

        val SERVICE_LINE = Regex("""^\d+\s+(\S+): \[(.*)]\s*$""")

        /** Services worth probing: radio-related names, and names carrying a chip, phone or OS vendor's name. */
        val SERVICE_NAMES = Regex(
            (listOf(
                "phone", "telephon", "radio", "modem", "ril", "oem", "vendorlog", "logmanager",
                "engineer", "factory", "diag", "subsys", "ldd", "guru",
            ) + MakerFramework.MAKERS).joinToString("|"),
            RegexOption.IGNORE_CASE,
        )

        /** "sendAt", "sendAtCmd", "invokeATCommand", "atCmd"… */
        val AT_CALL = Regex("^(send|invoke|exec|do)?at($|cmd|command)", RegexOption.IGNORE_CASE)

        val UNISOC = listOf(
            // The radio interactor's sendAtCmd(command, out answer[], phone). Some firmwares marshal the answer array
            // as "out" (length only), others as "inout" (whole). A string whose length is the phone number reads right
            // both ways: as the array's element, or, through its length prefix, as the phone number.
            Unisoc("irit", "irit.sendAtCmd", 2, { slot, command ->
                writeString(command)
                writeInt(1)
                writeString("x".repeat(slot))
                writeInt(slot)
            }) {
                // The return value, then the reply lines; with no lines, the return value gives the result.
                val returned = readInt()
                val said = createStringArray()?.filterNot { it.isNullOrBlank() }.orEmpty()
                if (said.isNotEmpty()) said.joinToString("\n") else if (returned < 0) "ERROR" else ""
            },
            Unisoc(TOOL_CONTROL_SERVICE, "IToolControl #3", 3, { slot, command ->
                writeInt(slot)
                writeString(command)
            }) { readString().orEmpty() },
            Unisoc("vendor.sprd.hardware.log.ILogControl/default", "ILogControl #1", 1, { slot, command ->
                writeString("miscserver")
                writeString("sendAt $slot $command")
            }) { readString().orEmpty() },
        )

        const val BUFFER = 8192

        /** A plain `AT` through an OEM request is answered at once; a vendor's AT call may answer later. */
        const val RAW_TEST_MS = 3_000L
        const val CALL_TEST_MS = 9_000L
        const val LISTENER_MS = 8_000L

        /** The first call through the shell bridge starts its helper; later ones answer like a local socket. */
        const val BRIDGE_TEST_MS = 12_000L

        /** An answer through the radio's software takes longer than one from the modem's own port. */
        const val ANSWER_MS = 10_000L

        /** The text in a vendor call's result or callback: a string, its bytes, or several of either; else null. */
        fun spoken(value: Any?): String? = when (value) {
            is CharSequence -> value.toString()
            is ByteArray -> value.toString(Charsets.ISO_8859_1)
            is Array<*> -> value.mapNotNull(::spoken).joinToString("\n")
            is Iterable<*> -> value.mapNotNull(::spoken).joinToString("\n")
            else -> null
        }
    }
}

private val AT_VERDICT = Regex("""OK|ERROR|\+CM[ES] ERROR.*""")

/** True when [line] ends an AT reply: OK, ERROR, or a numbered error (`+CME`, `+CMS`; 3GPP TS 27.007). */
internal fun isAtVerdict(line: String): Boolean = AT_VERDICT.matches(line)

/** An AT reply's lines as the modem wrote them, without blank lines and the echoed command. */
internal fun atLines(answer: String, command: String): List<String> = answer.lineSequence().map(String::trim).filter { it.isNotEmpty() && it != command }.toList()

/** Vendor framework classes: on the app's class path up to Android 10, since then in vendor jars opened once. */
internal object MakerFramework {
    /** Partitions vendors ship framework jars on. */
    private val PLACES = listOf("system", "system_ext", "product", "vendor", "odm").map { "/$it/framework" }

    /** Class-name words that say nothing about the vendor. */
    private val PLAIN = setOf("com", "android", "internal", "vendor", "hardware", "stub", "ext")

    /** Chip, phone and OS vendor names found in class and jar names. */
    val MAKERS = listOf("mediatek", "mtk", "unisoc", "sprd", "shannon", "exynos", "samsung", "sem", "google", "pixel", "oplus", "oppo", "oneplus", "realme", "moto", "zte", "nubia")

    /** Jar names that may hold vendor telephony whatever the class is called. */
    private val LIKELY_ANYWAY = MAKERS + listOf("telephony", "radio", "framework", "oem")

    private val opened = ConcurrentHashMap<String, ClassLoader>()
    private val nowhere: MutableSet<String> = java.util.Collections.newSetFromMap(ConcurrentHashMap())

    private fun load(name: String, from: ClassLoader?): Class<*>? = try {
        Class.forName(name, false, from)
    } catch (_: ClassNotFoundException) {
        null
    } catch (_: LinkageError) {
        null
    }

    /**
     * The lower-case words of a class name: "com.mediatek.internal.telephony.IMtkTelephonyEx" gives mediatek,
     * telephony, mtk, which the jar it lives in is most likely named after.
     */
    internal fun words(name: String): Set<String> = Regex("[A-Z]?[a-z]+").findAll(name.substringBefore('$')).map { it.value.lowercase() }.filter { it.length > 2 && it !in PLAIN }.toSet()

    /** Loads class [name] from the system or a likely jar (named after its words first, then vendors); else null. */
    fun type(name: String): Class<*>? {
        Hidden.lift()
        val own = MakerFramework::class.java.classLoader
        load(name, own)?.let { return it }
        if (nowhere.contains(name)) return null
        val words = words(name)
        val jars = PLACES.flatMap { place -> File(place).list().orEmpty().filter { it.endsWith(".jar") }.sorted().map { "$place/$it" } }
        fun named(jar: String, after: Collection<String>) = after.any { it in jar.substringAfterLast('/').lowercase() }
        val (first, rest) = jars.partition { named(it, words) }
        for (jar in first + rest.filter { named(it, LIKELY_ANYWAY) }) {
            load(name, opened.getOrPut(jar) { PathClassLoader(jar, own) })?.let { return it }
        }
        nowhere += name
        return null
    }
}
