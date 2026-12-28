package com.efira.app.modem.sec

import android.util.Base64
import com.efira.app.modem.qc.CaComboSet
import com.efira.app.modem.qc.RootShell
import java.io.IOException

/**
 * Band combinations of a Pixel's Shannon modem (root), read from the files the modem loads them from ([UeCapConfig]);
 * they come with the Pixel firmware, so other phones answer [Failure.Kind.NO_FILES] without root being asked for.
 * The EN-DC / NR CA file is the one holding everything shared_modem_platform last handed the modem (its log,
 * `uecap_log_file-*`); the LTE CA file is the one of the same version (nothing names it). Among several, the one a root
 * module put in wins (Magisk, or KernelSU, whose meta-overlayfs keeps them in /data/adb/metamodule/mnt), else the one
 * chosen by name. Read-only; the files are up to 1 MB, so the result is cached while the log and the files stay the
 * same.
 */
class ShannonCombos {
    /**
     * The lists ([CaComboSet.files] names the two files), the carrier file's name, the LTE files to choose from when
     * the version does not decide (empty when it does), and when the modem last asked.
     */
    class Result(
        val set: CaComboSet,
        val nrFile: String,
        val lteFile: String?,
        val lteChoices: List<String>,
        val askedAt: Long,
        /** The source files by name, unchanged: the modem's log, the carrier file, the LTE file. */
        val sources: List<Pair<String, ByteArray>> = emptyList(),
        /** An Exynos 5300's files: no lists in [set] until the phone's hardware variant is known ([ShannonVariant]). */
        val series: Series? = null,
    )

    /**
     * Files of a whole phone series ([UeCapConfig.perSeries]): what the modem took last ([log]) and the carrier file
     * holding it ([file], named [name]), each with every hardware variant's combinations, and the phone's model code.
     */
    class Series(val name: String, val log: UeCapConfig.NrFile, val file: UeCapConfig.NrFile, val sku: String?, val askedAt: Long)

    /** Why the lists could not be read, with a readable message. */
    class Failure(val kind: Kind, message: String) : IOException(message) {
        /**
         * [NO_FILES]: the phone has no combination files at all (none on an Exynos 5123, nor outside Pixels).
         * [SERIES_FILES]: its files serve the whole phone series and don't tell this phone's combinations apart
         * ([UeCapConfig.perSeries], an Exynos 5300).
         */
        enum class Kind { NO_ROOT, NO_LOG, NO_FILE, NO_FILES, SERIES_FILES }
    }

    private var cached: Pair<String, Result>? = null

    /** Reads the lists ([lteChoice]: the chosen LTE file, by name); throws [Failure]. Blocking. */
    @Synchronized
    fun read(lteChoice: String? = null): Result {
        if (!ShannonNv.pixel) throw Failure(Failure.Kind.NO_FILES, "no combination files outside the Pixel firmware")
        val first = shell(
            """
            L=${'$'}(ls -t $LOG_DIR 2>/dev/null | grep '^uecap_log_file-' | head -1)
            if [ -n "${'$'}L" ]; then echo "log ${'$'}L ${'$'}(stat -c %Y $LOG_DIR/${'$'}L) ${'$'}(base64 -w0 $LOG_DIR/${'$'}L)"; fi
            echo "map ${'$'}(base64 -w0 $DIR/ap_plmn_mapping.binarypb 2>/dev/null)"
            echo "sku ${'$'}(getprop ro.boot.hardware.sku)"
            O=${'$'}(getprop persist.vendor.modem.uecapconfig.ota.directory); [ -z "${'$'}O" ] && O=$OTA_DIR
            for d in $DIR "${'$'}O"; do [ -d "${'$'}d" ] && ls -l "${'$'}d" | while read -r m n u g s rest; do echo "file ${'$'}d ${'$'}s ${'$'}{rest##* }"; done; done
            for m in /data/adb/modules/*; do [ -e "${'$'}m/disable" ] || [ -e "${'$'}m/remove" ] || ls "${'$'}m/system/vendor/firmware/uecapconfig/" "/data/adb/metamodule/mnt/${'$'}{m##*/}/system/vendor/firmware/uecapconfig/" 2>/dev/null | grep -v -e ':${'$'}' -e '^${'$'}' | sed 's/^/module /'; done
            """.trimIndent(),
        )
        if (first.none { it.startsWith("file ") || it.startsWith("module ") }) throw Failure(Failure.Kind.NO_FILES, "no combination files in $DIR")
        // Files of a whole series: without the modem's log there is nothing to check a variant against.
        val series = UeCapConfig.perSeries(first.filter { it.startsWith("file ") }.mapNotNull { it.split(' ').getOrNull(3) })
        fun noLog(why: String) = Failure(if (series) Failure.Kind.SERIES_FILES else Failure.Kind.NO_LOG, why)
        val logLine = first.firstOrNull { it.startsWith("log ") }?.split(' ') ?: throw noLog("no uecap_log_file")
        val logName = logLine.getOrNull(1).orEmpty()
        val askedAt = (logLine.getOrNull(2)?.toLongOrNull() ?: 0L) * 1000
        val logBytes = logLine.getOrNull(3)?.let(::decode) ?: throw noLog("$logName: not readable")
        val log = UeCapConfig.nr(logBytes) ?: throw noLog("$logName: not readable")
        val names = first.firstOrNull { it.startsWith("map ") }?.removePrefix("map ")?.trim()?.takeIf { it.isNotEmpty() }
            ?.let(::decode)?.let(UeCapConfig::carrierNames).orEmpty()
        // All files by path; one in the update directory wins over the system file of the same name.
        val files = first.filter { it.startsWith("file ") }.mapNotNull { line ->
            val parts = line.split(' ')
            val name = parts.getOrNull(3) ?: return@mapNotNull null
            if (!SAFE.matches(name) || !SAFE_DIR.matches(parts[1])) null else Listed(parts[1], name, parts[2].toLongOrNull() ?: 0L)
        }
        val modules = first.filter { it.startsWith("module ") }.map { it.removePrefix("module ").trim() }.toSet()
        val key = "$logName@$askedAt|${lteChoice.orEmpty()}|" + files.joinToString("|") { "${it.path}:${it.size}" }.hashCode()
        cached?.let { (known, result) -> if (known == key) return result }
        if (series) {
            val sku = first.firstOrNull { it.startsWith("sku ") }?.removePrefix("sku ")?.trim()?.takeIf { it.isNotEmpty() }
            return series(log, logName, logBytes, askedAt, files, sku).also { cached = key to it }
        }

        // The carrier file of the carrier the log's ID maps to (PLATFORM when the map names none).
        val carrier = names[log.id] ?: if (log.id == 0L) "PLATFORM" else null
        val nrListed = files.filter { listed ->
            val of = UeCapConfig.carrierOf(listed.name)
            of != null && of != "lte" && (carrier == null || of == carrier)
        }
        val lteListed = files.filter { UeCapConfig.carrierOf(it.name) == "lte" }
        val headers = headers(nrListed + lteListed)
        val nrSame = nrListed.filter { headers[it.path]?.let { h -> h.version == log.version && h.id == log.id } == true }
        val nrCandidates = nrSame.ifEmpty { nrListed.filter { headers[it.path]?.id == log.id } }
        if (nrCandidates.isEmpty()) throw Failure(Failure.Kind.NO_FILE, "no file of carrier ${carrier ?: log.id}")
        val nrBytes = HashMap<String, ByteArray>()
        val nrRead = contents(nrCandidates).mapNotNull { (listed, bytes) -> UeCapConfig.nr(bytes)?.let { nrBytes[listed.path] = bytes; listed to it } }
        val (nrPick, nrFile) = UeCapConfig.holding(log, nrRead)?.let { pick -> nrRead.first { it.first == pick } }
            ?: throw Failure(Failure.Kind.NO_FILE, "no file holds the ${log.size} combinations of $logName")

        // The LTE file of the carrier file's version; among several, the one a module put in, else [lteChoice].
        val lteSame = lteListed.filter { headers[it.path]?.version == nrFile.version }.ifEmpty { lteListed }
        val ltePick = lteSame.firstOrNull { it.name == lteChoice }
            ?: lteSame.singleOrNull()
            ?: lteSame.filter { it.name in modules }.singleOrNull()
            ?: lteSame.firstOrNull()
        val lteBytes = ltePick?.let { contents(listOf(it)).firstOrNull()?.second }
        val lteFile = lteBytes?.let(UeCapConfig::lte)
        val choices = if (lteSame.size > 1) lteSame.map { it.name }.sorted() else emptyList()

        val set = CaComboSet(
            lte = lteFile?.combos,
            endc = nrFile.endc,
            nrca = nrFile.nrca,
            lteVersion = null,
            nrVersion = null,
            unknown = emptySet(),
            at = askedAt,
            raw = emptyList(),
            files = listOfNotNull(nrPick.name, ltePick?.name?.takeIf { lteFile != null }),
        )
        val sources = listOfNotNull(
            logName to logBytes,
            nrBytes[nrPick.path]?.let { nrPick.name to it },
            ltePick?.let { pick -> lteBytes?.takeIf { lteFile != null }?.let { pick.name to it } },
        )
        val result = Result(set, nrPick.name, ltePick?.name?.takeIf { lteFile != null }, choices, askedAt, sources)
        cached = key to result
        return result
    }

    /**
     * An Exynos 5300's: the carrier file holding [log], found by carrier number (no carrier map there). No lists yet:
     * which combinations are this phone's is decided against what it sent ([ShannonVariant]).
     */
    private fun series(log: UeCapConfig.NrFile, logName: String, logBytes: ByteArray, askedAt: Long, files: List<Listed>, sku: String?): Result {
        val headers = headers(files)
        val read = contents(files.filter { headers[it.path]?.id == log.id })
            .mapNotNull { (listed, bytes) -> UeCapConfig.nr(bytes)?.let { Triple(listed, it, bytes) } }
        val pick = UeCapConfig.holding(log, read.map { it.first to it.second })?.let { listed -> read.first { it.first == listed } }
            ?: throw Failure(Failure.Kind.SERIES_FILES, "no file holds the ${log.size} combinations of $logName")
        val name = pick.first.name
        val set = CaComboSet(null, null, null, null, null, emptySet(), askedAt, emptyList(), files = listOf(name))
        return Result(set, name, null, emptyList(), askedAt, listOf(logName to logBytes, name to pick.third), Series(name, log, pick.second, sku, askedAt))
    }

    private class Listed(val dir: String, val name: String, val size: Long) {
        val path: String get() = "$dir/$name"
    }

    private fun headers(listed: List<Listed>): Map<String, UeCapConfig.Header> {
        if (listed.isEmpty()) return emptyMap()
        val script = listed.joinToString("\n") { "echo \"${it.path} \$(head -c 32 ${it.path} | od -An -tx1 -v | tr -d ' \\n')\"" }
        return shell(script).mapNotNull { line ->
            val (path, hex) = line.split(' ').takeIf { it.size == 2 } ?: return@mapNotNull null
            UeCapConfig.header(hex.hexBytes())?.let { path to it }
        }.toMap()
    }

    private fun contents(listed: List<Listed>): List<Pair<Listed, ByteArray>> {
        if (listed.isEmpty()) return emptyList()
        val byPath = listed.associateBy { it.path }
        val script = listed.joinToString("\n") { "echo \"${it.path} \$(base64 -w0 ${it.path})\"" }
        return shell(script, timeoutMs = 60_000).mapNotNull { line ->
            val space = line.indexOf(' ')
            if (space < 0) return@mapNotNull null
            val file = byPath[line.substring(0, space)] ?: return@mapNotNull null
            decode(line.substring(space + 1))?.let { file to it }
        }
    }

    private fun shell(script: String, timeoutMs: Long = 30_000): List<String> {
        val result = RootShell.run(script, timeoutMs) ?: throw Failure(Failure.Kind.NO_ROOT, "no su")
        if (result.code != 0 && result.out.isBlank()) throw Failure(Failure.Kind.NO_ROOT, "su: exit ${result.code}")
        return result.out.lines()
    }

    private fun decode(text: String): ByteArray? = runCatching { Base64.decode(text.trim(), Base64.DEFAULT) }.getOrNull()?.takeIf { it.isNotEmpty() }

    private fun String.hexBytes(): ByteArray = ByteArray(length / 2) { substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private companion object {
        const val DIR = "/vendor/firmware/uecapconfig"
        const val OTA_DIR = "/data/vendor/radio/ota_uecap"
        const val LOG_DIR = "/data/vendor/radio/modem_temp_file"
        /** Names passed to the shell verbatim, so nothing a shell would split into more than one word. */
        val SAFE = Regex("""[A-Za-z0-9_]+\.binarypb""")
        val SAFE_DIR = Regex("""/[A-Za-z0-9_/.\-]+""")
    }
}
