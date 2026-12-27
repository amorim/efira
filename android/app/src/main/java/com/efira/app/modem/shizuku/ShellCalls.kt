package com.efira.app.modem.shizuku

import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Messenger
import android.os.ResultReceiver
import android.telephony.AccessNetworkConstants.AccessNetworkType
import android.telephony.CellIdentityGsm
import android.telephony.CellIdentityLte
import android.telephony.CellIdentityNr
import android.telephony.CellIdentityWcdma
import android.telephony.CellInfo
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoWcdma
import android.telephony.CellSignalStrengthNr
import android.telephony.NetworkScanRequest
import android.telephony.RadioAccessSpecifier
import androidx.annotation.RequiresApi
import com.efira.app.modem.CellRole
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.modem.qc.ImsService
import com.efira.app.modem.qc.ImsStatus
import com.efira.app.modem.qc.NetworkScanResult
import com.efira.app.modem.qc.ScannedNetwork
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.lang.reflect.Method

/** The phone's own identifiers for a SIM's radio, read as the shell user through telephony. */
data class DeviceIdentity(val imei: String? = null, val imeisv: String? = null)

/**
 * Telephony methods apps may not call (network scan, SIM files, modem activity), called as the shell user through
 * Shizuku's binder. Android checks the caller's package against its user, which for Shizuku is the shell (or root).
 * SIM files and IMS state can also go through root's shell ([RootGate]), one `su` process per call, ~0.1 s.
 */
internal object ShellCalls {
    private const val INTERFACE = "com.android.internal.telephony.ITelephony"

    val available: Boolean get() = ShizukuAccess.allowed()

    private fun callingPackage(gate: Gate): String = gate.caller

    /** The interface method with this name and parameter count (the count is what changed between releases). */
    private fun method(name: String, parameters: Int): Method? = Hidden.method(INTERFACE, name, parameters)

    private fun telephony(gate: Gate = ShizukuGate): Any {
        if (gate === ShizukuGate && !available) throw IOException("Shizuku is not running or has not allowed the app")
        return gate.binder("phone")?.asHidden(INTERFACE) ?: throw IOException("the phone has no telephony service")
    }

    // ── The SIM's files ─────────────────────────────────────────────────

    /**
     * One command to the SIM (TS 102 221: 192 GET RESPONSE, 176 READ BINARY, 178 READ RECORD) on file [fileId] at
     * [path] ("3F007FFF": the USIM's own files). Returns the card's reply followed by its two status bytes.
     */
    fun simIo(subId: Int, fileId: Int, command: Int, p1: Int, p2: Int, p3: Int, path: String, gate: Gate = ShizukuGate): ByteArray? {
        val exchange = method("iccExchangeSimIO", 7) ?: throw IOException("telephony has no iccExchangeSimIO")
        return exchange.callOn(telephony(gate), subId, fileId, command, p1, p2, p3, path) as? ByteArray
    }

    /**
     * Opens a logical channel to card application [aid] (some radios, such as Qualcomm's, reach USIM files only this
     * way). Returns the channel or null. Close it with [closeChannel]: a card has only about three.
     */
    fun openChannel(subId: Int, aid: String, gate: Gate = ShizukuGate): Int? {
        val service = telephony(gate)
        val response = method("iccOpenLogicalChannel", 4)?.callOn(service, subId, callingPackage(gate), aid, SELECT_FCP)
            // Android 13+: the same in one request object.
            ?: method("iccOpenLogicalChannel", 1)?.let { open ->
                val request = Class.forName(CHANNEL_REQUEST).getDeclaredConstructor().newInstance()
                fun set(name: String, value: Any?) = request.javaClass.getField(name).set(request, value)
                set("subId", subId)
                set("callingPackage", callingPackage(gate))
                set("aid", aid)
                set("p2", SELECT_FCP)
                set("binder", Binder())
                open.callOn(service, request)
            }
            ?: throw IOException("telephony has no iccOpenLogicalChannel")
        val opened = response as? android.telephony.IccOpenLogicalChannelResponse ?: return null
        return opened.channel.takeIf { opened.status == android.telephony.IccOpenLogicalChannelResponse.STATUS_NO_ERROR && it > 0 }
    }

    fun closeChannel(subId: Int, channel: Int, gate: Gate = ShizukuGate) {
        val service = telephony(gate)
        method("iccCloseLogicalChannel", 2)?.callOn(service, subId, channel)
            ?: method("iccCloseLogicalChannel", 1)?.let { close ->
                val request = Class.forName(CHANNEL_REQUEST).getDeclaredConstructor().newInstance()
                request.javaClass.getField("subId").set(request, subId)
                request.javaClass.getField("channel").set(request, channel)
                close.callOn(service, request)
            }
    }

    /**
     * One ISO 7816-4 command on a channel from [openChannel]: the card's reply followed by its two status bytes. [cla]
     * without the channel bits; the radio adds them.
     */
    fun channelApdu(subId: Int, channel: Int, instruction: Int, p1: Int, p2: Int, p3: Int, data: String, gate: Gate = ShizukuGate, cla: Int = 0x00): ByteArray? {
        val transmit = method("iccTransmitApduLogicalChannel", 8) ?: throw IOException("telephony has no iccTransmitApduLogicalChannel")
        val answer = transmit.callOn(telephony(gate), subId, channel, cla, instruction, p1, p2, p3, data) as? String ?: return null
        if (answer.length % 2 != 0) return null
        return runCatching { ByteArray(answer.length / 2) { answer.substring(it * 2, it * 2 + 2).toInt(16).toByte() } }.getOrNull()
    }

    /**
     * The phone's IMEI and IMEISV for the SIM in [slot] ([subId]); nulls where this Android refuses or lacks the call.
     * The shell user's carrier privileges let telephony answer; a normal app gets neither.
     */
    fun deviceIdentity(subId: Int, slot: Int, gate: Gate = ShizukuGate): DeviceIdentity {
        if (gate === ShizukuGate && !available) throw IOException("Shizuku is not running or has not allowed the app")
        val subtitle = "com.android.internal.telephony.IPhoneSubInfo"
        val service = gate.binder("iphonesubinfo")?.asHidden(subtitle) ?: throw IOException("the phone has no iphonesubinfo service")
        val remote = Remote(service, gate::caller)
        fun text(name: String, vararg args: Any?): String? = runCatching {
            (remote.call(name, *args) as? String)?.trim()?.takeIf { it.isNotEmpty() && it != "null" && it.any(Char::isDigit) }
        }.getOrNull()
        val imei = text("getImeiForSubscriber", subId) ?: text("getDeviceIdForPhone", slot) ?: text("getDeviceId") ?: text("getDeviceIdForPhone", subId)
        val svn = text("getDeviceSvnUsingSubId", subId) ?: text("getDeviceSvn")
        // Some radios answer the SVN alone ("21"): IMEISV is the IMEI's first 14 digits and those two.
        val imeisv = when {
            svn == null -> null
            svn.length >= 15 -> svn
            imei != null && svn.length <= 3 -> imei.take(14) + svn.padStart(2, '0')
            else -> null
        }
        return DeviceIdentity(imei, imeisv)
    }

    // ── IMS ─────────────────────────────────────────────────────────────

    /**
     * The SIM's IMS state from Android's IMS service (ImsMmTelManager): registration, technology, MMTEL capabilities.
     * "Registering" and the error code aren't available this way.
     */
    fun ims(subId: Int, gate: Gate = ShizukuGate): ImsStatus {
        val service = telephony(gate)
        fun call(name: String, vararg values: Any): Any? = method(name, values.size)?.callOn(service, *values)
        val registered = call("isImsRegistered", subId) as? Boolean ?: throw IOException("telephony has no isImsRegistered")
        // ImsRegistrationImplBase: -1 none, 0 LTE, 1 IWLAN, 2 cross-SIM, 3 NR.
        val tech = if (registered) call("getImsRegTechnologyForMmTel", subId) as? Int ?: -1 else -1
        val technology = when (tech) {
            0 -> ImsStatus.TECH_LTE
            1 -> ImsStatus.TECH_EPDG
            2 -> ImsStatus.TECH_CROSS_SIM
            3 -> ImsStatus.TECH_NR
            else -> null
        }
        val services = IMS_CAPABILITIES.map { (name, capability) ->
            val available = tech >= 0 && call("isAvailable", subId, capability, tech) == true
            ImsService(name, if (available) 2 else 0, technology.takeIf { available })
        }
        return ImsStatus(registration = if (registered) 2 else 0, technology = technology, errorCode = null, services = services)
    }

    /** MmTelFeature.MmTelCapabilities' bits, in the order the QMI read lists its services. */
    private val IMS_CAPABILITIES = listOf("Voice" to 1, "SMS" to 8, "Video" to 2, "UT" to 4)

    // ── A MediaTek modem's AT channel ───────────────────────────────────

    private const val MTK_INTERFACE = "com.mediatek.internal.telephony.IMtkTelephonyEx"

    /** MediaTek's telephony extension ("phoneEx") with its OEM request, where the phone has one. */
    private val mtk: Pair<Any, Method>? by lazy {
        runCatching {
            val stub = MakerFramework.type("$MTK_INTERFACE\$Stub") ?: return@runCatching null
            val service = ShizukuGate.binder("phoneEx")?.asHidden(MTK_INTERFACE, stub.classLoader) ?: return@runCatching null
            val bytes = ByteArray::class.java
            fun request(name: String, vararg takes: Class<*>) = Hidden.methods(service.javaClass)[name]?.firstOrNull { it.parameterTypes.contentEquals(takes) }
            // By slot where the firmware has it; else the variant that goes to the modem's main SIM.
            val raw = request("invokeOemRilRequestRawBySlot", Integer.TYPE, bytes, bytes) ?: request("invokeOemRilRequestRaw", bytes, bytes) ?: return@runCatching null
            service to raw
        }.getOrNull()
    }

    /** Whether MediaTek's OEM request addresses a SIM; without it every command goes to the main SIM (Helio A22). */
    val mtkBySlot: Boolean get() = mtk?.second?.parameterCount == 3

    val mtkAtAvailable: Boolean get() = available && mtk != null

    /**
     * Sends an AT command to a MediaTek modem's SIM side (slot from 0) through telephony's OEM request, as MediaTek's engineering mode
     * does; returns the reply lines. Throws when there is no such request or telephony refused it.
     */
    fun mtkAt(slot: Int, command: String): String {
        if (!available) throw IOException("Shizuku is not running or has not allowed the app")
        val (service, raw) = mtk ?: throw IOException("no MediaTek OEM request (phoneEx)")
        val response = ByteArray(MTK_RESPONSE_BYTES)
        val request = command.toByteArray(Charsets.US_ASCII)
        val length = (if (raw.parameterCount == 3) raw.callOn(service, slot, request, response) else raw.callOn(service, request, response)) as Int
        if (length < 0) throw IOException("RIL error ${-length}")
        return atLines(String(response, 0, minOf(length, response.size), Charsets.ISO_8859_1), command).joinToString("\n")
    }

    private const val MTK_RESPONSE_BYTES = 4096

    // ── The modem's activity ────────────────────────────────────────────

    /** The modem's account of its time (sleep, idle, receive, transmit by power level) as text; null when none came. */
    suspend fun activity(): String? {
        val request = method("requestModemActivityInfo", 1) ?: throw IOException("telephony has no requestModemActivityInfo")
        val answer = CompletableDeferred<String?>()
        val receiver = object : ResultReceiver(null) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                // The result class is a system one: the bundle is read only for its text.
                resultData?.classLoader = CellInfo::class.java.classLoader
                answer.complete(runCatching { resultData?.keySet()?.firstNotNullOfOrNull { key -> @Suppress("DEPRECATION") resultData.get(key) }?.toString() }.getOrNull())
            }
        }
        withContext(Dispatchers.IO) { request.callOn(telephony(), receiver) }
        return withTimeoutOrNull(ACTIVITY_TIMEOUT_MS) { answer.await() }
    }

    // ── Cells at an interval ────────────────────────────────────────────

    /** Whether telephony takes the SIM along with the interval; before, only the default SIM's modem could be told. */
    val cellRateBySim: Boolean get() = method(CELL_RATE, 2) != null

    /** Tells the modem of [subId] to send its cells every [ms] by itself; Int.MAX_VALUE ends that. */
    fun cellRate(subId: Int, ms: Int) {
        val service = telephony()
        val bySim = method(CELL_RATE, 2)
        if (bySim != null) bySim.callOn(service, ms, subId)
        else (method(CELL_RATE, 1) ?: throw NoSuchCall("$INTERFACE.$CELL_RATE")).callOn(service, ms)
    }

    /** [cellRate] as a shell command, for when this app is gone. */
    fun cellRateCommand(subId: Int, ms: Int): String =
        "service call phone ${Hidden.number(INTERFACE, CELL_RATE)} i32 $ms" + if (cellRateBySim) " i32 $subId" else ""

    private const val CELL_RATE = "setCellInfoListRate"

    // ── A network scan ──────────────────────────────────────────────────

    /**
     * Scans every RAT like Android's own network search, but keeps each network's cells (channel, PCI, level). Takes a
     * minute or more; [onProgress] gets elapsed seconds; cancelling stops the scan. [home]: the SIM's own PLMNs;
     * [forbidden]: its forbidden list.
     */
    suspend fun scan(subId: Int, home: Set<String>, forbidden: Set<String>, onProgress: (Int) -> Unit): NetworkScanResult = withContext(Dispatchers.IO) {
        // The scan request and its cell classes need Android 10 (the test build also runs on older ones).
        if (android.os.Build.VERSION.SDK_INT < 29) throw IOException("the network scan needs Android 10 or later")
        val service = telephony()
        val thread = HandlerThread("efira-shell-scan").apply { start() }
        val found = LinkedHashMap<String, CellInfo>()
        val done = CompletableDeferred<Int>()
        val messenger = Messenger(Handler(thread.looper) { message ->
            when (message.what) {
                SCAN_RESULTS, SCAN_RESTRICTED_RESULTS -> {
                    val data = message.data
                    data.classLoader = CellInfo::class.java.classLoader
                    @Suppress("DEPRECATION")
                    val cells = runCatching { data.getParcelableArray(SCAN_RESULT_KEY) }.getOrNull().orEmpty().filterIsInstance<CellInfo>()
                    synchronized(found) { for (cell in cells) found[key(cell)] = cell }
                }
                SCAN_ERROR -> done.complete(message.arg1)
                SCAN_COMPLETE -> done.complete(0)
                SCAN_DIED -> done.complete(ERROR_DIED)
            }
            true
        })
        fun start(specifiers: Array<RadioAccessSpecifier>): Int {
            val request = NetworkScanRequest(NetworkScanRequest.SCAN_TYPE_ONE_SHOT, specifiers, 5, MAX_SEARCH_S, true, 3, null)
            val token = Binder()
            val scan = method("requestNetworkScan", 7)?.callOn(service, subId, false, request, messenger, token as IBinder, callingPackage(ShizukuGate), null)
                // Android 11 lacks the location flag; Android 10 also the feature ID.
                ?: method("requestNetworkScan", 6)?.callOn(service, subId, request, messenger, token as IBinder, callingPackage(ShizukuGate), null)
                ?: method("requestNetworkScan", 5)?.callOn(service, subId, request, messenger, token as IBinder, callingPackage(ShizukuGate))
                ?: throw IOException("telephony has no requestNetworkScan")
            return scan as Int
        }
        fun specifiers(vararg networks: Int) = Array(networks.size) { RadioAccessSpecifier(networks[it], null, null) }
        var scanId = INVALID_SCAN_ID
        try {
            scanId = start(specifiers(AccessNetworkType.NGRAN, AccessNetworkType.EUTRAN, AccessNetworkType.UTRAN, AccessNetworkType.GERAN))
            if (scanId == INVALID_SCAN_ID) throw IOException("telephony would not start the scan")
            val started = System.currentTimeMillis()
            val ticking = launch {
                while (true) {
                    delay(1_000)
                    onProgress(((System.currentTimeMillis() - started) / 1000).toInt())
                }
            }
            val result = try {
                withTimeoutOrNull((MAX_SEARCH_S + 30) * 1000L) { done.await() }
            } finally {
                ticking.cancel()
            }
            val cells = synchronized(found) { found.values.toList() }
            // A scan the modem cut short, or that timed out, still returns what it had found.
            if (result != null && result != 0 && cells.isEmpty()) throw IOException("the scan stopped: ${errorName(result)}")
            scanId = INVALID_SCAN_ID.takeIf { result != null } ?: scanId
            NetworkScanResult(networks(cells, home, forbidden), if (result == null || result == 0) 0 else 1)
        } finally {
            // Cancelled or timed out: tell the modem to stop.
            if (scanId != INVALID_SCAN_ID) runCatching { method("stopNetworkScan", 2)?.callOn(service, subId, scanId) }
            thread.quitSafely()
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q) // the scan is Android 10's: CellInfoNr is not on Android 9
    private fun key(cell: CellInfo): String = when (cell) {
        is CellInfoLte -> "L${cell.cellIdentity.mccString}${cell.cellIdentity.mncString}/${cell.cellIdentity.earfcn}/${cell.cellIdentity.pci}"
        is CellInfoNr -> (cell.cellIdentity as CellIdentityNr).let { "N${it.mccString}${it.mncString}/${it.nrarfcn}/${it.pci}" }
        is CellInfoWcdma -> "W${cell.cellIdentity.mccString}${cell.cellIdentity.mncString}/${cell.cellIdentity.uarfcn}/${cell.cellIdentity.psc}"
        is CellInfoGsm -> "G${cell.cellIdentity.mccString}${cell.cellIdentity.mncString}/${cell.cellIdentity.arfcn}/${cell.cellIdentity.bsic}"
        else -> cell.toString()
    }

    private class Found(val mcc: String, val mnc: String, val name: String?, val registered: Boolean, val cell: RadioCell)

    private fun Int.known(): Int? = takeIf { it != CellInfo.UNAVAILABLE }

    /** A code (PCI, PSC, BSIC) given its channel: with no channel (Qualcomm's scan), a 0 code is unknown too. */
    private fun Int.codeWith(channel: Int?): Int? = known()?.takeIf { it != 0 || channel != null }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun found(cell: CellInfo): Found? {
        val registered = cell.isRegistered
        fun name(identity: android.telephony.CellIdentity) = identity.operatorAlphaLong?.toString()?.takeIf { it.isNotBlank() }
        return when (cell) {
            is CellInfoLte -> cell.cellIdentity.let { id: CellIdentityLte ->
                Found(
                    id.mccString ?: return null, id.mncString ?: return null, name(id), registered,
                    RadioCell(
                        Rat.LTE, CellRole.NEIGHBOUR, id.mccString, id.mncString, id.tac.known(), id.ci.known()?.toLong(), id.pci.codeWith(id.earfcn.known()), id.earfcn.known(),
                        band = if (android.os.Build.VERSION.SDK_INT >= 30) id.bands.firstOrNull() else null, bandwidthKhz = id.bandwidth.known(),
                        rsrp = cell.cellSignalStrength.rsrp.known()?.toDouble(), rsrq = cell.cellSignalStrength.rsrq.known()?.toDouble(),
                    ),
                )
            }
            is CellInfoNr -> (cell.cellIdentity as CellIdentityNr).let { id ->
                val signal = cell.cellSignalStrength as CellSignalStrengthNr
                Found(
                    id.mccString ?: return null, id.mncString ?: return null, name(id), registered,
                    RadioCell(
                        Rat.NR, CellRole.NEIGHBOUR, id.mccString, id.mncString, id.tac.known(), id.nci.takeIf { it != CellInfo.UNAVAILABLE_LONG }, id.pci.codeWith(id.nrarfcn.known()), id.nrarfcn.known(),
                        band = if (android.os.Build.VERSION.SDK_INT >= 30) id.bands.firstOrNull() else null, rsrp = signal.ssRsrp.known()?.toDouble(), rsrq = signal.ssRsrq.known()?.toDouble(),
                    ),
                )
            }
            is CellInfoWcdma -> cell.cellIdentity.let { id: CellIdentityWcdma ->
                Found(
                    id.mccString ?: return null, id.mncString ?: return null, name(id), registered,
                    RadioCell(Rat.WCDMA, CellRole.NEIGHBOUR, id.mccString, id.mncString, id.lac.known(), id.cid.known()?.toLong(), id.psc.codeWith(id.uarfcn.known()), id.uarfcn.known(), rsrp = cell.cellSignalStrength.dbm.known()?.toDouble()),
                )
            }
            is CellInfoGsm -> cell.cellIdentity.let { id: CellIdentityGsm ->
                // An Exynos 5400's scan reports a GSM network by level only: ARFCN 0 and BSIC 0 mean unknown.
                val unnamed = id.arfcn == 0 && id.bsic == 0
                val arfcn = id.arfcn.known()?.takeUnless { unnamed }
                Found(
                    id.mccString ?: return null, id.mncString ?: return null, name(id), registered,
                    RadioCell(Rat.GSM, CellRole.NEIGHBOUR, id.mccString, id.mncString, id.lac.known(), id.cid.known()?.toLong(), id.bsic.codeWith(arfcn).takeUnless { unnamed }, arfcn, rssi = cell.cellSignalStrength.dbm.known()?.toDouble()),
                )
            }
            else -> null
        }
    }

    /** The scan's cells grouped as networks, one per PLMN: the serving one first, then the strongest. */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun networks(cells: List<CellInfo>, home: Set<String>, forbidden: Set<String>): List<ScannedNetwork> =
        cells.mapNotNull(::found).groupBy { it.mcc + it.mnc }.map { (plmn, list) ->
            val first = list.first()
            ScannedNetwork(
                mcc = first.mcc.toIntOrNull() ?: 0, mnc = first.mnc.toIntOrNull() ?: 0, mncDigits = first.mnc.length,
                name = list.firstNotNullOfOrNull { it.name }.orEmpty(), rats = list.map { it.cell.rat }.toSet(), serving = list.any { it.registered },
                home = plmn in home, roaming = home.isNotEmpty() && plmn !in home, forbidden = plmn in forbidden, preferred = false, nameSource = null,
                cells = list.map { it.cell }.sortedWith(compareByDescending<RadioCell> { it.rat.ordinal }.thenByDescending { it.rsrp ?: it.rssi ?: -999.0 }),
            )
        }.sortedWith(compareByDescending<ScannedNetwork> { it.serving }.thenByDescending { it.home }.thenByDescending { network -> network.cells.maxOfOrNull { it.rsrp ?: it.rssi ?: -999.0 } ?: -999.0 })

    private fun errorName(code: Int): String = when (code) {
        1 -> "modem error"
        2 -> "the modem took the request for a wrong one"
        3 -> "the modem is not there"
        4 -> "the modem has no such scan"
        5 -> "interrupted"
        6 -> "cancelled"
        ERROR_DIED -> "telephony stopped"
        else -> "error $code"
    }

    private const val CHANNEL_REQUEST = "com.android.internal.telephony.IccLogicalChannelRequest"

    /** SELECT's P2 for a UICC application: return its FCP. */
    private const val SELECT_FCP = 0x04

    // TelephonyScanManager's own numbers.
    private const val SCAN_RESULT_KEY = "scanResult"
    private const val SCAN_RESULTS = 1
    private const val SCAN_ERROR = 2
    private const val SCAN_COMPLETE = 3
    private const val SCAN_RESTRICTED_RESULTS = 4
    private const val SCAN_DIED = 5
    private const val INVALID_SCAN_ID = -1
    private const val ERROR_DIED = -100

    /** Maximum search time, seconds (Android accepts 60 to 3600). */
    private const val MAX_SEARCH_S = 180
    private const val ACTIVITY_TIMEOUT_MS = 5_000L
}
