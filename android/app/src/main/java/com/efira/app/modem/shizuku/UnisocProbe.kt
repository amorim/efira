package com.efira.app.modem.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import java.io.IOException
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * What a UNISOC phone lets the shell user (Shizuku) see for modem AT commands, written into the debug archive:
 * binder services, abstract sockets, the log daemons and their init scripts. On Android 14+ the log service was
 * renamed `tool_service` and folded the old `log_service` (`hidl_common_socket`) and `cmd_services` paths; where the
 * old socket is refused this tells which services and sockets exist and where the new bridge is.
 *
 * Read-only: commands are listed here for a person reading the archive; [Result.files] holds copies of the tool
 * service binary and the SELinux policy when the shell may read them. Blocking: run on a worker thread.
 */
internal class UnisocProbe(private val gate: Gate = ShizukuGate, private val context: Context? = null) {
    class Result(val text: String, val files: Map<String, ByteArray> = emptyMap())

    private val out = StringBuilder()

    private fun line(text: String = "") {
        out.append(text).append('\n')
    }

    /** A shell command's output; a refusal reads like an answer in the probe. */
    private fun sh(command: String, timeoutMs: Long = 20_000): String =
        try {
            gate.shell(command, timeoutMs)
        } catch (failure: IOException) {
            "(failed: ${failure.message})"
        }

    private fun section(title: String, command: String, timeoutMs: Long = 20_000) {
        line("== $title")
        line(sh(command, timeoutMs).ifEmpty { "(nothing)" })
        line()
    }

    fun run(): Result {
        section("Shell", "id; getenforce; getprop ro.build.version.release; getprop ro.board.platform")
        section(
            "Properties",
            """getprop | grep -iE 'tool_service|log_service|ylog|slogmodem|srtd|cplog|sprd|unisoc|atci|engpc|modem|radio|hidl_common|vendor\.tool|persist\.sys\.log|persist\.sys\.ylog'; true""",
        )
        section("Services", "service list")
        section(
            "HAL",
            """lshal 2>/dev/null | grep -iE 'sprd|unisoc|tool|log|modem|radio|ylog|srtd' | head -n 120; true""",
            25_000,
        )
        // Named abstract and filesystem Unix sockets; unnamed rows carry no path.
        section(
            "Sockets",
            """cat /proc/net/unix | awk 'NR==1 || NF>=8'; ls -la /dev/socket 2>&1 | grep -iE 'tool|log|ylog|cplog|hidl|modem|engpc'; true""",
        )
        section(
            "Processes",
            """ps -A -o USER,PID,NAME,ARGS | grep -iE 'tool_service|tool-|log_service|hardware\.tool|hardware\.log|ylog|slogmodem|srtd|cplog|engpc|uniview|atci|get.*log|modem' | grep -v ' grep '; true""",
        )
        section(
            "Tool process",
            """for p in ${'$'}(pidof tool_service) ${'$'}(pidof vendor.sprd.hardware.tool-service); do echo "--- pid ${'$'}p"; cat /proc/${'$'}p/attr/current 2>&1; ls -l /proc/${'$'}p/fd 2>&1 | head -n 60; done; true""",
        )
        section(
            "Vendor processes",
            """ps -A -o USER,PID,NAME,ARGS | grep -iE 'oem|daemon|vts|ldd|subsys|ext_data|srmi|radio' | grep -v ' grep '; true""",
        )
        section(
            "Devices",
            """ls -lZ /dev/stty* /dev/sctl* /dev/at* /dev/ttyGS* /dev/ttyHS* /dev/smd* 2>&1 | head -n 80; true""",
        )
        section(
            "Binaries",
            """for d in /system_ext/bin /system/system_ext/bin /vendor/bin /odm/bin /system/bin /system_ext/bin/hw /system/system_ext/bin/hw /vendor/bin/hw /system/bin/hw /odm/bin/hw /product/bin; do echo --- ${'$'}d; ls -la ${'$'}d 2>&1 | grep -iE 'log|tool|ylog|slog|srtd|atci|engpc|uniview|cplog|modem|get.*log'; done; true""",
        )
        section(
            "Packages",
            """pm list packages -f 2>&1 | grep -iE 'engineer|logmanager|factory|diag|telephony|telephon|vts|unisoc|sprd|zte|nubia' | head -n 160; true""",
            25_000,
        )
        section(
            "Frameworks",
            """ls -l /system/framework /system_ext/framework /product/framework /vendor/framework 2>&1 | grep -iE 'telephon|radio|vts|zte|unisoc|sprd|framework\.jar|services\.jar' | head -n 160; true""",
            25_000,
        )
        section(
            "Vendor libs",
            """ls -lZ /vendor/lib64 /vendor/lib64/hw 2>&1 | grep -iE 'ril|atci|radio|modem|tool' | head -n 120; true""",
            20_000,
        )
        section(
            "URILD files",
            """which urild 2>&1; which rild 2>&1; ls -lZ /proc/${'$'}(pidof urild)/exe /proc/${'$'}(pidof urild)/cmdline /proc/${'$'}(pidof urild)/attr/current 2>&1; for d in /system/vendor/bin /system/vendor/bin/hw /system/vendor/lib64 /system/vendor/lib64/hw /vendor/bin /vendor/bin/hw /vendor/lib64 /vendor/lib /vendor/lib64/hw /vendor/lib64/radio /system/bin /system_ext/bin /system_ext/bin/hw /system_ext/lib64 /product/bin /product/bin/hw /product/lib64 /odm/bin /odm/lib64 /system/lib64; do echo "--- ${'$'}d"; ls -lZ "${'$'}d" 2>&1 | grep -iE 'urild|rild|ril|atci|radio|modem|nook' | head -n 60; done; cat /system/etc/selinux/plat_file_contexts /system_ext/etc/selinux/system_ext_file_contexts /product/etc/selinux/product_file_contexts /vendor/etc/selinux/vendor_file_contexts 2>/dev/null | grep -iE 'urild|rild|impl-ril|atci' | head -n 80; true""",
            30_000,
        )
        section(
            "Modem packages",
            """for p in com.zte.nook.modem com.android.modem.service com.zte.emode com.zte.emodeservice com.android.subsys com.sprd.validationtools com.sprd.engineermode com.sprd.logmanager; do echo "--- ${'$'}p"; pm path ${'$'}p 2>&1; dumpsys package ${'$'}p 2>&1 | grep -iE 'versionName=|userId=|Service|permission|exported|processName|enabled=' | head -n 50; done; true""",
            30_000,
        )
        section(
            "Data dirs",
            """ls -lZ /data/local /data/local/lite_logs /data/local/lite_logs/logcat /data/local/slogmodem /data/vendor/local/slogmodem /data/ylog /data/ylog/modem /data/vendor/ylog /data/vendor/ylog/modem /cache/ylog /storage/emulated/0/ylog /storage/emulated/0/ylog/modem /sdcard/ylog /sdcard/ylog/modem 2>&1 | head -n 220; true""",
            15_000,
        )
        section(
            "Jar scan",
            """for j in /system/framework/unisoc-services.jar /system/framework/services.jar /system/framework/telephony-common.jar; do echo "=== ${'$'}j"; unzip -l "${'$'}j" 2>&1 | head -n 8; for d in classes.dex classes2.dex classes3.dex; do unzip -p "${'$'}j" "${'$'}d" 2>/dev/null | grep -a -o -E 'IToolControl|sendAtCmd|runCmdForResult|PowerGuruService|RadioInteractor' | sort | uniq -c | head -n 20; done; done; true""",
            90_000,
        )
        section(
            "Policy files",
            """ls -lZ /system/etc/selinux /system_ext/etc/selinux /product/etc/selinux /vendor/etc/selinux /odm/etc/selinux 2>&1 | head -n 160; true""",
            25_000,
        )
        section(
            "SELinux contexts",
            """ls -lZ /system_ext/bin/tool_service /system/system_ext/bin/tool_service /system_ext/bin/log_service /system/bin/tool_service /vendor/bin/srtd /vendor/bin/ylog /system_ext/bin/ylog /system/bin/slogmodem 2>&1; true""",
        )
        section(
            "Init scripts",
            """for d in /system_ext/etc/init /system/system_ext/etc/init /vendor/etc/init /odm/etc/init /system/etc/init /product/etc/init; do for f in ${'$'}d/*.rc ${'$'}d/*/*.rc; do [ -f "${'$'}f" ] || continue; if grep -qiE 'tool_service|log_service|vendor\.tool|vendor\.sprd\.hardware\.(log|tool)|hidl_common_socket|cmd_skt|miscserver|service ylog|service slogmodem' "${'$'}f" 2>/dev/null; then echo "=== ${'$'}f"; cat "${'$'}f" 2>&1; fi; done; done; true""",
            25_000,
        )
        section(
            "Logcat",
            """logcat -d -v threadtime -b all -t 5000 2>&1 | grep -iE 'avc:|audit|tool_service|log_service|IToolControl|ILogControl|hal_tool|vendor\.sprd\.hardware\.(tool|log)|hidl_common|cmd_skt|ylog|slogmodem|cplog' | tail -n 300; true""",
            25_000,
        )
        section(
            "Shell permissions",
            """for p in com.android.shell com.sprd.engineermode com.sprd.logmanager; do echo "--- ${'$'}p"; dumpsys package ${'$'}p 2>&1 | grep -iE 'RADIO_INTERACTOR|START_ANY_ACTIVITY|versionName=|userId=' | head -n 20; done; true""",
            25_000,
        )
        section(
            "Kernel log",
            """dmesg 2>&1 | grep -iE 'avc: *denied|tool_service|hal_tool|binder' | tail -n 120; true""",
        )
        line("== Binder lookup")
        for (name in BINDER_SERVICES) {
            val binder = try {
                gate.found(name)
            } catch (failure: Exception) {
                line("$name: lookup failed: ${failure.message}")
                continue
            }
            binderLine(name, binder)
        }
        line()
        serviceInterfaces()
        readCalls()
        powerGuruAt()
        nookModem()
        phoneAtMethods()
        val files = LinkedHashMap<String, ByteArray>()
        val tool = binary(
            listOf(
                "/system_ext/bin/tool_service",
                "/system/system_ext/bin/tool_service",
                "/system_ext/bin/hw/tool_service",
                "/system/system_ext/bin/hw/tool_service",
                "/system/bin/tool_service",
                "/vendor/bin/tool_service",
                "/product/bin/tool_service",
                "/odm/bin/tool_service",
                "/vendor/bin/hw/vendor.sprd.hardware.tool-service",
            ),
        )
        if (tool != null) {
            files["unisoc-tool_service.bin"] = tool
            line("Copied tool_service: ${tool.size} B")
        }
        if (tool == null) {
            val support = binary(
                listOf(
                    "/system_ext/bin/slogmodem",
                    "/system/system_ext/bin/slogmodem",
                    "/vendor/bin/slogmodem_vendor",
                    "/vendor/bin/hw/vendor.sprd.hardware.tool-service",
                ),
            )
            if (support != null) {
                files["unisoc-tool-support.bin"] = support
                line("Copied tool support: ${support.size} B")
            }
        }
        if (files.keys.none { it.startsWith("unisoc-tool") }) line("tool_service not readable by the shell")
        copyJar(files, "target-vendor-telephony-framework.jar", "vendor-telephony-framework.jar")
        copyJar(files, "target-vendor-telephony-common.jar", "vendor-telephony-common.jar")
        copyJar(files, "target-ldd-cmd-framework.jar", "ldd-cmd-framework.jar")
        copyJar(files, "target-unisoc-services.jar", "unisoc-services.jar")
        copyJar(files, "target-system-services.jar", "system-services.jar")
        copyJar(files, "target-unisoc-framework.jar", "unisoc-framework.jar")
        copyJar(files, "target-subsys-framework.jar", "subsys-framework.jar")
        copyJar(files, "target-ultra-services.jar", "ultra-services.jar")
        copyJar(files, "target-unipnp-services.jar", "unipnp-services.jar")
        for ((name, path) in APP_FILES) {
            val size = readableSize(path)
            if (size == null) {
                line("$path not readable by the shell")
            } else if (size > APP_COPY_LIMIT) {
                line("$path is $size B (skipped, over $APP_COPY_LIMIT)")
            } else {
                val bytes = binary(listOf(path))
                if (bytes != null) {
                    files[name] = bytes
                    line("Copied $name: ${bytes.size} B")
                }
            }
        }
        val urildPath = sh("which urild 2>/dev/null || true", 5_000).trim().lineSequence().firstOrNull()
        if (!urildPath.isNullOrBlank()) {
            val bytes = binary(listOf(urildPath))
            if (bytes != null) {
                files["target-urild"] = bytes
                line("Copied target-urild from $urildPath: ${bytes.size} B")
            }
        }
        val urildExe = binary(listOf("/proc/788/exe"))
        if (urildExe != null) {
            files["target-urild-exe"] = urildExe
            line("Copied target-urild-exe: ${urildExe.size} B")
        }
        for (jar in EXTRA_JARS) copyJar(files, "target-$jar", jar)
        for (path in VENDOR_LIBS) {
            val data = binary(listOf(path)) ?: continue
            val name = "target-" + path.substringAfterLast('/')
            files[name] = data
            line("Copied $name: ${data.size} B")
        }
        for (path in CONTEXT_PATHS) {
            val data = binary(listOf(path)) ?: continue
            val name = "target-" + path.substringAfterLast('/')
            files[name] = data
            line("Copied $name: ${data.size} B")
        }
        var policyPath: String? = null
        var policy: ByteArray? = null
        for (path in POLICY_PATHS) {
            policy = gzipFile(path)
            if (policy != null) {
                policyPath = path
                break
            }
        }
        if (policy != null) {
            val gz = policy.size > 2 && policy[0] == 0x1f.toByte() && policy[1] == 0x8b.toByte()
            val name = if (gz) "selinux-policy.bin.gz" else "selinux-policy.bin"
            files[name] = policy
            line("Copied SELinux policy: ${policy.size} B from $policyPath")
        } else {
            line("SELinux policy not readable by the shell")
        }
        return Result(out.toString(), files)
    }

    private fun readableSize(path: String): Long? {
        val quoted = "'" + path.replace("'", "'\\''") + "'"
        val out = runCatching { gate.shell("if [ -r $quoted ]; then stat -c %s $quoted 2>/dev/null; fi", 5_000) }.getOrNull() ?: return null
        return out.trim().toLongOrNull()
    }

    private fun copyJar(files: MutableMap<String, ByteArray>, name: String, file: String) {
        val paths = FRAMEWORK_DIRS.map { "$it/$file" }
        val data = binary(paths) ?: return
        files[name] = data
        line("Copied $name: ${data.size} B")
    }

    /** Safe read-only calls of the vendor telephony service, as the shell user. */
    private fun readCalls() {
        line("== Read calls")
        val descriptor = "com.android.vts.IVendorTelephony"
        val binder = try {
            gate.found("VendorTelephonyService")
        } catch (failure: Exception) {
            line("VendorTelephonyService: lookup failed: ${failure.message}")
            null
        }
        if (binder == null) {
            line("VendorTelephonyService: not found")
        } else {
            val stub = MakerFramework.type("$descriptor\$Stub")
            val target = stub?.let { runCatching { binder.asHidden(descriptor, it.classLoader) }.getOrNull() }
            if (target == null) {
                line("VendorTelephonyService: proxy not available")
            } else {
                val int = Int::class.javaPrimitiveType!!
                val one = arrayOf<Class<*>>(int)
                val none = emptyArray<Class<*>>()
                val calls = listOf(
                    ReadCall("getBandsLock", arrayOf<Any?>(0), one),
                    ReadCall("getBandsLock", arrayOf<Any?>(1), one),
                    ReadCall("getRfBandInfo", emptyArray<Any?>(), none),
                    ReadCall("getTxRxInfo", arrayOf<Any?>(0), one),
                    ReadCall("getLteWcdmaParamsInfo", emptyArray<Any?>(), none),
                    ReadCall("getNr5gPCI", emptyArray<Any?>(), none),
                    ReadCall("getRssiInfo", emptyArray<Any?>(), none),
                    ReadCall("getSignalLevel", emptyArray<Any?>(), none),
                    ReadCall("getState", emptyArray<Any?>(), none),
                    ReadCall("getAllCellInfoForSubscriber", arrayOf<Any?>(0), one),
                    ReadCall("getIVtsMessenger", emptyArray<Any?>(), none),
                )
                for (call in calls) {
                    val name = call.name
                    val args = call.args
                    val method = target.javaClass.methods.firstOrNull { it.name == name && it.parameterTypes.contentEquals(call.types) }
                    if (method == null) {
                        line("$name: method not found")
                        continue
                    }
                    try {
                        val value = method.invoke(target, *args)
                        line("$name(${args.joinToString(",")}): ${describe(value)}")
                    } catch (failure: java.lang.reflect.InvocationTargetException) {
                        val cause = failure.cause ?: failure
                        line("$name(${args.joinToString(",")}): failed: ${cause.javaClass.simpleName}: ${cause.message}")
                    } catch (failure: Throwable) {
                        line("$name(${args.joinToString(",")}): failed: ${failure.javaClass.simpleName}: ${failure.message}")
                    }
                }
            }
        }
        line()
    }

    private class ReadCall(val name: String, val args: Array<Any?>, val types: Array<Class<*>>)

    /**
     * Sends AT through system_server's PowerGuru service (allowed to call the tool HAL), then reads the radio log,
     * where the RIL library logs each command and response. Also tries the radio modem binder directly with logs on.
     */
    private fun powerGuruAt() {
        line("== PowerGuru AT")
        val binder = try {
            gate.found("Upowerguru")
        } catch (failure: Exception) {
            line("Upowerguru: lookup failed: ${failure.message}")
            null
        }
        if (binder == null) {
            line("Upowerguru: not found")
            line()
            return
        }
        val descriptor = "android.app.unisocpower.IPowerGuru"
        val stub = MakerFramework.type("$descriptor\$Stub")
        val target = stub?.let { runCatching { binder.asHidden(descriptor, it.classLoader) }.getOrNull() }
        if (target == null) {
            line("Upowerguru: proxy not available")
            line()
            return
        }
        val method = target.javaClass.methods.firstOrNull {
            it.name == "sendDozeAtCmd" && it.parameterTypes.contentEquals(arrayOf(String::class.java))
        }
        if (method == null) {
            line("sendDozeAtCmd: method not found")
            line()
            return
        }
        // release builds set persist.log.tag=S; a tag-specific property takes precedence over the global one.
        line("--- log levels")
        for (tag in listOf("RIL", "ATCI", "PowerGuruService", "RadioInteractor")) {
            line(sh("setprop log.tag.$tag V 2>&1; echo \"$tag=$(getprop log.tag.$tag)\"", 5_000))
        }
        line("global: " + sh("setprop log.tag V 2>&1; echo \"log.tag=$(getprop log.tag)\"", 5_000))
        line(sh("echo \"RIL=$(getprop log.tag.RIL) ATCI=$(getprop log.tag.ATCI) PowerGuru=$(getprop log.tag.PowerGuruService)\"", 5_000))

        line("--- IExtRadioModem direct")
        val extInterface = "vendor.unisoc.hardware.radio.modem.IExtRadioModem"
        for ((svc, simId) in listOf("$extInterface/slot1" to 0, "$extInterface/slot2" to 1)) {
            val ext = runCatching { gate.found(svc) }.getOrNull()
            if (ext == null) {
                line("$svc: not found")
                continue
            }
            try {
                val answer = ext.callByNumberAs(extInterface, 5, {
                    writeInt(simId)
                    writeString("AT")
                }) { readString().orEmpty() }
                line("$svc sendCmdSync -> ${answer.ifEmpty { "(empty)" }}")
            } catch (failure: Throwable) {
                line("$svc sendCmdSync failed: ${failure.javaClass.simpleName}: ${failure.message}")
            }
        }

        val radioFilter = """p=${'$'}(pidof urild); q=${'$'}(pidof vendor.sprd.hardware.tool-service); logcat -d -b radio -v threadtime -t 20000 2>&1 | awk -v p="${'$'}p" -v q="${'$'}q" '${'$'}3 == p || ${'$'}3 == q' | tail -n 160; true"""
        for (command in listOf("AT", "ATI", "AT+SPLBAND=0")) {
            try {
                val returned = method.invoke(target, command)
                line("sendDozeAtCmd($command): returned ${returned ?: "void"}")
            } catch (failure: java.lang.reflect.InvocationTargetException) {
                val cause = failure.cause ?: failure
                line("sendDozeAtCmd($command): failed ${cause.javaClass.simpleName}: ${cause.message}")
            } catch (failure: Throwable) {
                line("sendDozeAtCmd($command): failed ${failure.javaClass.simpleName}: ${failure.message}")
            }
            Thread.sleep(1_000)
            line("--- radio log (urild/tool-service) after $command")
            line(sh(radioFilter, 15_000))
        }

        for (tag in listOf("RIL", "ATCI", "PowerGuruService", "RadioInteractor")) {
            sh("setprop log.tag.$tag S", 5_000)
        }
        sh("setprop log.tag S", 5_000)
        line()
    }

    /** The phone process's ITelephony methods that mention modem, OEM, AT or commands. */
    private fun phoneAtMethods() {
        line("== Phone methods")
        val binder = runCatching { gate.found("phone") }.getOrNull()
        if (binder == null) {
            line("phone: not found")
            line()
            return
        }
        val descriptor = "com.android.internal.telephony.ITelephony"
        val stub = MakerFramework.type("$descriptor\$Stub")
        val target = stub?.let { runCatching { binder.asHidden(descriptor, it.classLoader) }.getOrNull() }
        if (target == null) {
            line("phone: proxy not available")
            line()
            return
        }
        val pattern = Regex("(?i)atcmd|sendat|\bat\b|oem|raw|command|modem|secret|band|cellinfo|diag")
        var count = 0
        for (method in target.javaClass.methods.sortedBy { it.name }) {
            if (!pattern.containsMatchIn(method.name)) continue
            val args = method.parameterTypes.joinToString(", ") { it.simpleName }
            line("  ${method.name}($args) : ${method.returnType.simpleName}")
            count++
        }
        line("phone methods shown: $count")
        line()
    }

    /** Binds ZTE's modem service, if exported, and runs a few read-only calls. */
    private fun nookModem() {
        line("== Nook modem")
        val holder = context
        if (holder == null) {
            line("no context")
            line()
            return
        }
        val intent = Intent().setClassName("com.zte.nook.modem", "com.zte.nook.modem.ModemService")
        val latch = CountDownLatch(1)
        val got = arrayOfNulls<IBinder>(1)
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                got[0] = service
                latch.countDown()
            }
            override fun onServiceDisconnected(name: ComponentName?) {}
        }
        val bound = try {
            holder.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        } catch (failure: Throwable) {
            line("bindService failed: ${failure.javaClass.simpleName}: ${failure.message}")
            false
        }
        line("bindService: $bound")
        if (bound) {
            val connected = runCatching { latch.await(3, TimeUnit.SECONDS) }.getOrDefault(false)
            line("connected: $connected binder=${got[0]?.javaClass?.name ?: "null"}")
            val binder = got[0]
            if (binder != null) {
                val descriptor = "com.zte.nook.modem.IModem"
                val stub = MakerFramework.type("$descriptor\$Stub")
                val target = stub?.let { runCatching { binder.asHidden(descriptor, it.classLoader) }.getOrNull() }
                if (target == null) {
                    line("IModem proxy not available")
                } else {
                    val int = Int::class.javaPrimitiveType!!
                    val byte = Byte::class.javaPrimitiveType!!
                    val text = String::class.java
                    fun call(name: String, args: Array<Any?>, types: Array<Class<*>>) {
                        val method = target.javaClass.methods.firstOrNull {
                            it.name == name && it.parameterTypes.contentEquals(types)
                        }
                        if (method == null) {
                            line("$name: method not found")
                            return
                        }
                        try {
                            val answer = method.invoke(target, *args)
                            line("$name: ${describeCall(answer)}")
                        } catch (failure: java.lang.reflect.InvocationTargetException) {
                            val cause = failure.cause ?: failure
                            line("$name: failed ${cause.javaClass.simpleName}: ${cause.message}")
                        } catch (failure: Throwable) {
                            line("$name: failed ${failure.javaClass.simpleName}: ${failure.message}")
                        }
                    }
                    call("getBuildId", emptyArray(), emptyArray())
                    call("getBuildTime", emptyArray(), emptyArray())
                    call("getOperatingMode", emptyArray(), emptyArray())
                    call("getSimlockFuseState", emptyArray(), emptyArray())
                    call("get5gPowerSaveSwitch", emptyArray(), emptyArray())
                    call("getActiveMbnInfo", arrayOf<Any?>(0), arrayOf<Class<*>>(int))
                    call("getMbnList", emptyArray(), emptyArray())
                    call("getModemProperty", arrayOf<Any?>("persist.vendor.radio.modem.config"), arrayOf<Class<*>>(text))
                    call("readEfs", arrayOf<Any?>(66633, 0.toByte()), arrayOf<Class<*>>(int, byte))
                    call("readEfs", arrayOf<Any?>(75087, 0.toByte()), arrayOf<Class<*>>(int, byte))
                    call("readEfs", arrayOf<Any?>(75213, 0.toByte()), arrayOf<Class<*>>(int, byte))
                    call("readEfs", arrayOf<Any?>(1078, 0.toByte()), arrayOf<Class<*>>(int, byte))
                    call("readNv", arrayOf<Any?>(946, 0.toByte(), 0.toByte()), arrayOf<Class<*>>(int, byte, byte))
                }
            }
            runCatching { holder.unbindService(connection) }
        }
        line()
    }

    private fun describeCall(value: Any?): String = when (value) {
        null -> "null"
        is ByteArray -> value.joinToString(" ") { "%02x".format(it) } + " (${value.size} B)"
        is Array<*> -> value.joinToString(" | ") { it.toString() }
        else -> value.toString()
    }

    private fun describe(value: Any?): String = when (value) {
        null -> "null"
        is android.os.IBinder -> "IBinder ${value.javaClass.name}"
        else -> value.toString().replace('\n', ' ').take(500)
    }

    /** Method names of services that may carry a vendor AT or radio command call. */
    private fun serviceInterfaces() {
        line("== Service interfaces")
        val listed = runCatching { gate.shell("service list") }.getOrNull().orEmpty().lineSequence().mapNotNull { text ->
            val match = SERVICE_LINE.find(text) ?: return@mapNotNull null
            match.groupValues[1] to match.groupValues[2].ifEmpty { null }
        }.toMap()
        for (name in METHOD_SERVICES) {
            val binder = try {
                gate.found(name)
            } catch (failure: Exception) {
                line("$name: lookup failed: ${failure.message}")
                continue
            }
            if (binder == null) {
                line("$name: not found")
                continue
            }
            val descriptor = listed[name] ?: runCatching { binder.interfaceDescriptor }.getOrNull()
            if (descriptor.isNullOrBlank()) {
                line("$name: no descriptor")
                continue
            }
            val stub = MakerFramework.type("$descriptor\$Stub")
            if (stub == null) {
                line("$name [$descriptor]: stub class not loadable")
                continue
            }
            val target = runCatching { binder.asHidden(descriptor, stub.classLoader) }.getOrNull()
            if (target == null) {
                line("$name [$descriptor]: proxy not built")
                continue
            }
            val methods = target.javaClass.methods.filter { it.declaringClass.name != "java.lang.Object" }.sortedBy { it.name }
            line("$name [$descriptor]: ${methods.size} methods")
            for (method in methods.take(160)) {
                val args = method.parameterTypes.joinToString(", ") { it.simpleName }
                line("  ${method.name}($args) : ${method.returnType.simpleName}")
            }
        }
        line()
    }

    /** A readable file's bytes, gzipped when `gzip` works; null when unreadable. */
    private fun gzipFile(path: String): ByteArray? {
        val quoted = "'" + path.replace("'", "'\\''") + "'"
        val command = "if [ -r $quoted ]; then (gzip -c $quoted 2>/dev/null || cat $quoted) | base64; fi"
        val text = runCatching { gate.shell(command, 30_000) }.getOrNull() ?: return null
        if (text.isBlank()) return null
        return runCatching { Base64.getMimeDecoder().decode(text) }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    private fun binderLine(name: String, binder: android.os.IBinder?) {
        if (binder == null) {
            line("$name: not found")
            return
        }
        val descriptor = runCatching { binder.interfaceDescriptor }.getOrElse { "descriptor failed: ${it.message}" }
        line("$name: found, interface $descriptor")
    }

    /** A readable file's bytes through `base64`; null when none exists or every read is refused. */
    private fun binary(paths: List<String>): ByteArray? {
        val list = paths.joinToString(" ") { "'" + it.replace("'", "'\\''") + "'" }
        val command = "for p in $list; do [ -r \"\$p\" ] && cat \"\$p\" && break; done | base64"
        val text = runCatching { gate.shell(command, 30_000) }.getOrNull() ?: return null
        if (text.isBlank()) return null
        return runCatching { Base64.getMimeDecoder().decode(text) }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    private companion object {
        val BINDER_SERVICES = listOf(
            "irit",
            "vendor.sprd.hardware.tool.IToolControl/default",
            "vendor.sprd.hardware.log.ILogControl/default",
            "vendor.unisoc.hardware.radio.modem.IExtRadioModem/slot1",
            "vendor.unisoc.hardware.radio.modem.IExtRadioModem/slot2",
            "vendor.sprd.hardware.cplog_svc.ISysLogControl/default",
        )

        val METHOD_SERVICES = listOf(
            "VendorTelephonyService",
            "VendorLogManagerService",
            "VendorSubscriptionService",
            "ZteLddCmdService",
            "Upowerguru",
            "phone_dmyk",
            "uni_phone",
            "uni_telephony",
            "unisoc_telephony",
            "SubsysService",
            "vendor.zte.ldd.cmd.IZteLddCmd/default",
            "vendor.sprd.hardware.cplog_svc.ISysLogControl/default",
        )

        val SERVICE_LINE = Regex("""^\d+\s+(\S+): \[(.*)]\s*$""")

        val FRAMEWORK_DIRS = listOf("/system/framework", "/system_ext/framework", "/product/framework", "/vendor/framework", "/odm/framework")

        const val APP_COPY_LIMIT = 10_000_000L

        val APP_FILES = listOf(
            "target-ValidationTools.apk" to "/product/app/ValidationTools/ValidationTools.apk",
            "target-EMode.apk" to "/system/app/EMode/EMode.apk",
            "target-EModeService.apk" to "/system/app/EModeService/EModeService.apk",
            "target-DeviceDiagnostics.apk" to "/system/priv-app/DeviceDiagnostics/DeviceDiagnostics.apk",
            "target-SubsysService.apk" to "/system_ext/priv-app/SubsysService/SubsysService.apk",
        )

        val EXTRA_JARS = listOf(
            "nook-modem-framework.jar",
            "uni-telephony-common.jar",
            "com.unisoc.sdk.common.jar",
            "stab-services.jar",
            "stab-framework.jar",
            "ultra-framework.jar",
            "unisoc-network.jar",
            "unipnp-framework.jar",
            "unipnp-zte-features.jar",
            "radio_interactor_common.jar",
            "miframework.jar",
            "subsys-service.jar",
        )

        val VENDOR_LIBS = listOf(
            "/system/vendor/bin/hw/urild",
            "/system/vendor/bin/urild",
            "/system/vendor/lib64/libimpl-ril.so",
            "/system/vendor/lib64/libatci.so",
            "/system/vendor/lib64/libreference-ril.so",
            "/vendor/bin/urild",
            "/vendor/bin/hw/urild",
            "/vendor/bin/hw/vendor.unisoc.hardware.radio-service",
            "/vendor/lib64/libimpl-ril.so",
            "/vendor/lib64/libatci.so",
            "/vendor/lib64/libreference-ril.so",
            "/vendor/lib64/libunisoc-radio-modem.so",
            "/vendor/lib64/vendor.unisoc.hardware.radio.modem-V1-ndk.so",
            "/vendor/lib64/libnook-modem.so",
        )

        val CONTEXT_PATHS = listOf(
            "/system/etc/selinux/plat_service_contexts",
            "/system_ext/etc/selinux/system_ext_service_contexts",
            "/product/etc/selinux/product_service_contexts",
            "/system/etc/selinux/plat_seapp_contexts",
            "/product/etc/selinux/product_seapp_contexts",
            "/vendor/etc/selinux/vendor_seapp_contexts",
        )

        val POLICY_PATHS = listOf(
            "/sys/fs/selinux/policy",
            "/vendor/etc/selinux/precompiled_sepolicy",
            "/system/etc/selinux/precompiled_sepolicy",
            "/system_ext/etc/selinux/precompiled_sepolicy",
            "/product/etc/selinux/precompiled_sepolicy",
            "/odm/etc/selinux/precompiled_sepolicy",
        )
    }
}
