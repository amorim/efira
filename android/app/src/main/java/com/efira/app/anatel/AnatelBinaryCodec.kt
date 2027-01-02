package com.efira.app.anatel

import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZInputStream
import org.tukaani.xz.XZOutputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.math.roundToInt

/**
 * Compact binary + XZ (LZMA2) codec for preloaded all-Brazil Anatel cell sites (`ANATEL1\0`).
 *
 * Matches `scripts/build_anatel_cache.py` byte-for-byte. Decodes ~118,000 sites in a single
 * streaming pass with minimal allocations.
 */
object AnatelBinaryCodec {
    private val MAGIC = byteArrayOf(
        'A'.code.toByte(), 'N'.code.toByte(), 'A'.code.toByte(), 'T'.code.toByte(),
        'E'.code.toByte(), 'L'.code.toByte(), '1'.code.toByte(), 0,
    )
    private val SEI_TRAILER_MAGIC = byteArrayOf(
        'S'.code.toByte(), 'E'.code.toByte(), 'I'.code.toByte(), 'X'.code.toByte(),
        '1'.code.toByte(), 0,
    )
    private const val SEI_TRAILER_VERSION = 2
    const val SEI_KIND_NEW = 1
    const val SEI_KIND_UPGRADE = 2
    const val FORMAT_VERSION = 2
    const val MIN_FORMAT_VERSION = 1

    private val TECH_BY_ORD = arrayOf(
        AnatelTech.NR,
        AnatelTech.LTE,
        AnatelTech.WCDMA,
        AnatelTech.GSM,
        AnatelTech.CDMA,
    )

    data class Header(
        val version: Int,
        val generatedAtSec: Long,
        val siteCount: Int,
    )

    data class SeiSiteMeta(
        val stationId: Long,
        val indicativeName: String,
        val seiProtocol: String,
        val seiDate: String,
        val seiKind: Int = SEI_KIND_NEW,
        val upgradedBandsCsv: String = "",
    ) {
        val isUpgrade: Boolean get() = seiKind == SEI_KIND_UPGRADE
        val upgradedBands: Set<String>
            get() = if (upgradedBandsCsv.isBlank()) emptySet() else upgradedBandsCsv.split(',').filter { it.isNotBlank() }.toSet()
    }

    data class DecodedArchive(
        val header: Header,
        val sites: List<AnatelSite>,
        val equipments: List<EquipmentInfo> = emptyList(),
    )

    /** Reads an XZ-compressed `anatel-sites.bin.xz` stream and emits equipments, each [AnatelSite], and optional SEI metadata. */
    fun decodeXzStream(
        input: InputStream,
        onHeader: (Header) -> Unit = {},
        onEquipment: (List<EquipmentInfo>) -> Unit = {},
        onSite: (AnatelSite) -> Unit,
        onSeiMeta: (List<SeiSiteMeta>) -> Unit = {},
    ): Header {
        XZInputStream(BufferedInputStream(input, 64 * 1024)).use { xz ->
            return decodeRawStream(xz, onHeader, onEquipment, onSite, onSeiMeta)
        }
    }

    /** Convenience helper that decodes an XZ-compressed stream into lists (useful for unit tests). */
    fun decodeXz(input: InputStream): DecodedArchive {
        val list = ArrayList<AnatelSite>()
        var eqs: List<EquipmentInfo> = emptyList()
        var seiMetaMap: Map<Long, SeiSiteMeta> = emptyMap()
        val header = decodeXzStream(
            input = input,
            onEquipment = { eqs = it },
            onSite = { list.add(it) },
            onSeiMeta = { metaList -> seiMetaMap = metaList.associateBy { it.stationId } },
        )
        val mergedSites = if (seiMetaMap.isEmpty()) {
            list
        } else {
            list.map { s ->
                val m = seiMetaMap[s.stationId]
                if (m != null) {
                    s.copy(
                        isSei = true,
                        isSeiUpgrade = m.isUpgrade,
                        seiUpgradedBands = m.upgradedBands,
                        indicativeName = m.indicativeName.ifEmpty { null },
                        seiProtocol = m.seiProtocol.ifEmpty { null },
                    )
                } else {
                    s
                }
            }
        }
        return DecodedArchive(header, mergedSites, eqs)
    }

    /** Decodes an uncompressed `ANATEL1` binary stream (v1 or v2, plus optional `SEIX1` SEI trailer). */
    fun decodeRawStream(
        input: InputStream,
        onHeader: (Header) -> Unit = {},
        onEquipment: (List<EquipmentInfo>) -> Unit = {},
        onSite: (AnatelSite) -> Unit,
        onSeiMeta: (List<SeiSiteMeta>) -> Unit = {},
    ): Header {
        val r = Reader(input)
        val magic = r.readBytes(8)
        if (!magic.contentEquals(MAGIC)) throw IOException("Invalid Anatel cache magic header")
        val version = r.readU16LE()
        if (version !in MIN_FORMAT_VERSION..FORMAT_VERSION) {
            throw IOException("Unsupported Anatel cache format version: $version")
        }
        val generatedAt = r.readI64LE()
        val siteCount = r.readI32LE()
        if (siteCount < 0 || siteCount > 2_000_000) throw IOException("Invalid site count: $siteCount")

        val header = Header(version, generatedAt, siteCount)
        onHeader(header)

        val ufs = r.readStringTable()
        val entities = r.readStringTable()
        val cities = r.readStringTable()
        val bands = r.readStringTable()
        val rrus = r.readStringTable()
        val ants = r.readStringTable()
        val dates = r.readStringTable()
        val nrModes = r.readStringTable()

        if (version >= 2) {
            val eqCount = r.readUVarint().toInt()
            val eqs = ArrayList<EquipmentInfo>(eqCount)
            for (i in 0 until eqCount) {
                val id = r.readString()
                val vendor = r.readString()
                val mimo = r.readString().ifEmpty { null }
                val massive = r.readU8() != 0
                val nameCount = r.readUVarint().toInt()
                val names = ArrayList<String>(nameCount)
                for (n in 0 until nameCount) names.add(r.readString())
                eqs.add(EquipmentInfo(anatelId = id, names = names, vendor = vendor, mimo = mimo, massiveMimo = massive))
            }
            onEquipment(eqs)
        }

        var prevStationId = 0L
        for (i in 0 until siteCount) {
            val deltaId = r.readUVarint()
            val stationId = prevStationId + deltaId
            prevStationId = stationId

            val uf = ufs[r.readUVarint().toInt()]
            val entity = entities[r.readUVarint().toInt()]
            val city = cities[r.readUVarint().toInt()]
            val address = r.readString()
            val lat = r.readI32LE() / 1_000_000.0
            val lon = r.readI32LE() / 1_000_000.0
            val techMask = r.readU8()
            val techCount = r.readU8()

            val techs = ArrayList<AnatelTechInfo>(techCount)
            for (tIdx in 0 until techCount) {
                val techOrd = r.readU8()
                val techCode = TECH_BY_ORD.getOrNull(techOrd)?.code ?: "LTE"

                val bandCount = r.readU8()
                val bandInfos = ArrayList<AnatelBandInfo>(bandCount)
                for (bIdx in 0 until bandCount) {
                    val band = bands[r.readUVarint().toInt()]
                    val bflags = r.readU8()
                    val powerW = if ((bflags and (1 shl 0)) != 0) r.readUVarint() / 10.0 else null
                    val rruCode = if ((bflags and (1 shl 1)) != 0) rrus[r.readUVarint().toInt()] else null
                    val antennaCode = if ((bflags and (1 shl 2)) != 0) ants[r.readUVarint().toInt()] else null
                    val licensingDate = if ((bflags and (1 shl 3)) != 0) dates[r.readUVarint().toInt()] else null
                    val nrMode = if ((bflags and (1 shl 4)) != 0) nrModes[r.readUVarint().toInt()].ifEmpty { null } else null

                    val carrierCount = r.readU8()
                    val carriers = ArrayList<MergedCarrier>(carrierCount)
                    for (cIdx in 0 until carrierCount) {
                        val centerTx = r.readUVarint() / 1000.0
                        val bw = r.readUVarint() / 1000.0
                        val low = r.readUVarint() / 1000.0
                        val high = r.readUVarint() / 1000.0
                        val cflags = r.readU8()
                        val hasRx = (cflags and 1) != 0
                        val nmIdx = (cflags ushr 1) and 0x7F
                        val rx = if (hasRx) r.readUVarint() / 1000.0 else null
                        val cNrMode = nrModes.getOrNull(nmIdx)?.ifEmpty { null }
                        carriers.add(
                            MergedCarrier(
                                centerTxMhz = centerTx,
                                bwMhz = bw,
                                lowMhz = low,
                                highMhz = high,
                                rxMhz = rx,
                                nrMode = cNrMode,
                            ),
                        )
                    }
                    bandInfos.add(
                        AnatelBandInfo(
                            band = band,
                            carriers = carriers,
                            powerW = powerW,
                            rruCode = rruCode,
                            antennaCode = antennaCode,
                            licensingDate = licensingDate,
                            nrMode = nrMode,
                        ),
                    )
                }

                val sectorCount = r.readU8()
                val sectors = ArrayList<AnatelSector>(sectorCount)
                for (sIdx in 0 until sectorCount) {
                    val az = r.readU16LE()
                    val sflags = r.readU8()
                    val bwDeg = if ((sflags and (1 shl 0)) != 0) r.readUVarint() / 10.0 else null
                    val hM = if ((sflags and (1 shl 1)) != 0) r.readUVarint() / 10.0 else null
                    val tiltDeg = if ((sflags and (1 shl 2)) != 0) r.readSVarint() / 10.0 else null
                    val gainDbi = if ((sflags and (1 shl 3)) != 0) r.readUVarint() / 10.0 else null
                    val powerW = if ((sflags and (1 shl 4)) != 0) r.readUVarint() / 10.0 else null
                    val rruCode = if ((sflags and (1 shl 5)) != 0) rrus[r.readUVarint().toInt()] else null
                    val antennaCode = if ((sflags and (1 shl 6)) != 0) ants[r.readUVarint().toInt()] else null
                    val sBandCount = r.readU8()
                    val sBands = ArrayList<String>(sBandCount)
                    for (sbIdx in 0 until sBandCount) {
                        sBands.add(bands[r.readUVarint().toInt()])
                    }
                    sectors.add(
                        AnatelSector(
                            azimuthDeg = az,
                            beamwidthDeg = bwDeg,
                            heightM = hM,
                            tiltDeg = tiltDeg,
                            gainDbi = gainDbi,
                            powerW = powerW,
                            rruCode = rruCode,
                            antennaCode = antennaCode,
                            bands = sBands,
                        ),
                    )
                }

                techs.add(AnatelTechInfo(tech = techCode, bands = bandInfos, sectors = sectors))
            }

            onSite(
                AnatelSite(
                    stationId = stationId,
                    uf = uf,
                    city = city,
                    address = address,
                    entity = entity,
                    lat = lat,
                    lon = lon,
                    active = true,
                    techMask = techMask,
                    hasMassiveMimo = false,
                    vendors = emptyList(),
                    techs = techs,
                ),
            )
        }

        // Optional backwards-compatible SEI metadata trailer (`SEIX1\0`).
        val firstTrailerByte = r.tryReadU8()
        if (firstTrailerByte == (SEI_TRAILER_MAGIC[0].toInt() and 0xFF)) {
            val rest = r.readBytes(SEI_TRAILER_MAGIC.size - 1)
            var magicMatch = true
            for (idx in rest.indices) {
                if (rest[idx] != SEI_TRAILER_MAGIC[idx + 1]) {
                    magicMatch = false
                    break
                }
            }
            if (magicMatch) {
                val trailerVer = r.readU8()
                if (trailerVer == 1 || trailerVer == SEI_TRAILER_VERSION) {
                    val seiCount = r.readUVarint().toInt()
                    if (seiCount in 0..2_000_000) {
                        val seiList = ArrayList<SeiSiteMeta>(seiCount)
                        var prevSeiId = 0L
                        for (idx in 0 until seiCount) {
                            val sid = prevSeiId + r.readUVarint()
                            prevSeiId = sid
                            val seiKind = if (trailerVer >= 2) r.readU8() else SEI_KIND_NEW
                            val indicativeName = r.readString()
                            val seiProtocol = r.readString()
                            val seiDate = r.readString()
                            val upgradedBandsCsv = if (trailerVer >= 2) r.readString() else ""
                            seiList.add(SeiSiteMeta(sid, indicativeName, seiProtocol, seiDate, seiKind, upgradedBandsCsv))
                        }
                        onSeiMeta(seiList)
                    }
                }
            }
        }

        return header
    }

    /** Encodes [sites] + [equipments] into XZ-compressed `ANATEL1` v2 binary format (used for tests). */
    fun encodeXz(
        sites: List<AnatelSite>,
        generatedAtSec: Long,
        out: OutputStream,
        preset: Int = 3,
        equipments: List<EquipmentInfo> = emptyList(),
    ) {
        XZOutputStream(BufferedOutputStream(out, 64 * 1024), LZMA2Options(preset)).use { xz ->
            encodeRaw(sites, generatedAtSec, xz, equipments)
        }
    }

    /** Encodes [sites] + [equipments] into uncompressed `ANATEL1` v2 binary format. */
    fun encodeRaw(
        sites: List<AnatelSite>,
        generatedAtSec: Long,
        out: OutputStream,
        equipments: List<EquipmentInfo> = emptyList(),
    ) {
        val ordered = sites.associateBy { it.stationId }.values.sortedBy { it.stationId }
        val ufs = TableBuilder()
        val entities = TableBuilder()
        val cities = TableBuilder()
        val bands = TableBuilder()
        val rrus = TableBuilder()
        val ants = TableBuilder()
        val dates = TableBuilder()
        val nrModes = TableBuilder().apply { intern("") }

        for (s in ordered) {
            ufs.intern(s.uf)
            entities.intern(s.entity)
            cities.intern(s.city)
            for (t in s.techs) {
                for (b in t.bands) {
                    bands.intern(b.band)
                    b.rruCode?.let(rrus::intern)
                    b.antennaCode?.let(ants::intern)
                    b.licensingDate?.let(dates::intern)
                    b.nrMode?.let(nrModes::intern)
                    for (c in b.carriers) c.nrMode?.let(nrModes::intern)
                }
                for (sec in t.sectors) {
                    sec.rruCode?.let(rrus::intern)
                    sec.antennaCode?.let(ants::intern)
                    for (sb in sec.bands) bands.intern(sb)
                }
            }
        }

        val w = Writer(out)
        w.writeBytes(MAGIC)
        w.writeU16LE(FORMAT_VERSION)
        w.writeI64LE(generatedAtSec)
        w.writeI32LE(ordered.size)

        w.writeStringTable(ufs.items)
        w.writeStringTable(entities.items)
        w.writeStringTable(cities.items)
        w.writeStringTable(bands.items)
        w.writeStringTable(rrus.items)
        w.writeStringTable(ants.items)
        w.writeStringTable(dates.items)
        w.writeStringTable(nrModes.items)

        w.writeUVarint(equipments.size.toLong())
        for (eq in equipments) {
            w.writeString(eq.anatelId)
            w.writeString(eq.vendor)
            w.writeString(eq.mimo.orEmpty())
            w.writeU8(if (eq.massiveMimo) 1 else 0)
            w.writeUVarint(eq.names.size.toLong())
            for (name in eq.names) w.writeString(name)
        }

        var prevId = 0L
        for (s in ordered) {
            w.writeUVarint(s.stationId - prevId)
            prevId = s.stationId

            w.writeUVarint(ufs.indexOf(s.uf).toLong())
            w.writeUVarint(entities.indexOf(s.entity).toLong())
            w.writeUVarint(cities.indexOf(s.city).toLong())
            w.writeString(s.address)
            w.writeI32LE((s.lat * 1_000_000.0).roundToInt())
            w.writeI32LE((s.lon * 1_000_000.0).roundToInt())
            w.writeU8(s.techMask)
            w.writeU8(s.techs.size)

            for (t in s.techs) {
                val ord = TECH_BY_ORD.indexOfFirst { it.code == t.tech }.coerceAtLeast(0)
                w.writeU8(ord)
                w.writeU8(t.bands.size)
                for (b in t.bands) {
                    w.writeUVarint(bands.indexOf(b.band).toLong())
                    var bflags = 0
                    if (b.powerW != null) bflags = bflags or (1 shl 0)
                    if (b.rruCode != null) bflags = bflags or (1 shl 1)
                    if (b.antennaCode != null) bflags = bflags or (1 shl 2)
                    if (b.licensingDate != null) bflags = bflags or (1 shl 3)
                    if (b.nrMode != null) bflags = bflags or (1 shl 4)
                    w.writeU8(bflags)
                    b.powerW?.let { w.writeUVarint((it * 10.0).roundToInt().toLong()) }
                    b.rruCode?.let { w.writeUVarint(rrus.indexOf(it).toLong()) }
                    b.antennaCode?.let { w.writeUVarint(ants.indexOf(it).toLong()) }
                    b.licensingDate?.let { w.writeUVarint(dates.indexOf(it).toLong()) }
                    b.nrMode?.let { w.writeUVarint(nrModes.indexOf(it).toLong()) }

                    w.writeU8(b.carriers.size)
                    for (c in b.carriers) {
                        w.writeUVarint((c.centerTxMhz * 1000.0).roundToInt().toLong())
                        w.writeUVarint((c.bwMhz * 1000.0).roundToInt().toLong())
                        w.writeUVarint((c.lowMhz * 1000.0).roundToInt().toLong())
                        w.writeUVarint((c.highMhz * 1000.0).roundToInt().toLong())
                        val nmIdx = c.nrMode?.let(nrModes::indexOf) ?: 0
                        val cflags = (if (c.rxMhz != null) 1 else 0) or ((nmIdx and 0x7F) shl 1)
                        w.writeU8(cflags)
                        c.rxMhz?.let { w.writeUVarint((it * 1000.0).roundToInt().toLong()) }
                    }
                }

                w.writeU8(t.sectors.size)
                for (sec in t.sectors) {
                    w.writeU16LE(sec.azimuthDeg)
                    var sflags = 0
                    if (sec.beamwidthDeg != null) sflags = sflags or (1 shl 0)
                    if (sec.heightM != null) sflags = sflags or (1 shl 1)
                    if (sec.tiltDeg != null) sflags = sflags or (1 shl 2)
                    if (sec.gainDbi != null) sflags = sflags or (1 shl 3)
                    if (sec.powerW != null) sflags = sflags or (1 shl 4)
                    if (sec.rruCode != null) sflags = sflags or (1 shl 5)
                    if (sec.antennaCode != null) sflags = sflags or (1 shl 6)
                    w.writeU8(sflags)
                    sec.beamwidthDeg?.let { w.writeUVarint((it * 10.0).roundToInt().toLong()) }
                    sec.heightM?.let { w.writeUVarint((it * 10.0).roundToInt().toLong()) }
                    sec.tiltDeg?.let { w.writeSVarint((it * 10.0).roundToInt().toLong()) }
                    sec.gainDbi?.let { w.writeUVarint((it * 10.0).roundToInt().toLong()) }
                    sec.powerW?.let { w.writeUVarint((it * 10.0).roundToInt().toLong()) }
                    sec.rruCode?.let { w.writeUVarint(rrus.indexOf(it).toLong()) }
                    sec.antennaCode?.let { w.writeUVarint(ants.indexOf(it).toLong()) }
                    w.writeU8(sec.bands.size)
                    for (sb in sec.bands) w.writeUVarint(bands.indexOf(sb).toLong())
                }
            }
        }

        // Optional backwards-compatible SEI metadata trailer (`SEIX1\0` v2).
        val seiSites = ordered.filter { it.isSei }
        if (seiSites.isNotEmpty()) {
            w.writeBytes(SEI_TRAILER_MAGIC)
            w.writeU8(SEI_TRAILER_VERSION)
            w.writeUVarint(seiSites.size.toLong())
            var prevSeiId = 0L
            for (s in seiSites) {
                w.writeUVarint(s.stationId - prevSeiId)
                prevSeiId = s.stationId
                w.writeU8(if (s.isSeiUpgrade) SEI_KIND_UPGRADE else SEI_KIND_NEW)
                w.writeString(s.indicativeName.orEmpty())
                w.writeString(s.seiProtocol.orEmpty())
                val seiDate = s.techs.asSequence().flatMap { it.bands.asSequence() }
                    .mapNotNull { it.licensingDate }.maxOrNull().orEmpty()
                w.writeString(seiDate)
                w.writeString(s.seiUpgradedBands.sorted().joinToString(","))
            }
        }
        out.flush()
    }

    private class TableBuilder {
        val items = ArrayList<String>()
        private val index = HashMap<String, Int>()
        fun intern(s: String): Int = index.getOrPut(s) {
            items.add(s)
            items.size - 1
        }
        fun indexOf(s: String): Int = index.getValue(s)
    }

    /** Unsynchronized buffered reader over [input] (avoids 25M+ per-byte synchronized calls on BufferedInputStream). */
    private class Reader(private val input: InputStream) {
        private val buf = ByteArray(64 * 1024)
        private var pos = 0
        private var limit = 0

        private fun refill(): Boolean {
            pos = 0
            while (true) {
                val n = input.read(buf, 0, buf.size)
                if (n < 0) {
                    limit = 0
                    return false
                }
                if (n > 0) {
                    limit = n
                    return true
                }
            }
        }

        fun tryReadU8(): Int {
            if (pos >= limit && !refill()) return -1
            return buf[pos++].toInt() and 0xFF
        }

        fun readU8(): Int {
            if (pos >= limit && !refill()) throw EOFException("Unexpected EOF")
            return buf[pos++].toInt() and 0xFF
        }

        fun readBytes(n: Int): ByteArray {
            val out = ByteArray(n)
            var off = 0
            while (off < n) {
                val avail = limit - pos
                if (avail <= 0) {
                    if (!refill()) throw EOFException("Unexpected EOF")
                    continue
                }
                val take = minOf(avail, n - off)
                System.arraycopy(buf, pos, out, off, take)
                pos += take
                off += take
            }
            return out
        }

        fun readU16LE(): Int {
            if (limit - pos >= 2) {
                val p = pos
                pos = p + 2
                return (buf[p].toInt() and 0xFF) or ((buf[p + 1].toInt() and 0xFF) shl 8)
            }
            val b0 = readU8()
            val b1 = readU8()
            return b0 or (b1 shl 8)
        }

        fun readI32LE(): Int {
            if (limit - pos >= 4) {
                val p = pos
                pos = p + 4
                return (buf[p].toInt() and 0xFF) or
                    ((buf[p + 1].toInt() and 0xFF) shl 8) or
                    ((buf[p + 2].toInt() and 0xFF) shl 16) or
                    ((buf[p + 3].toInt() and 0xFF) shl 24)
            }
            val b0 = readU8()
            val b1 = readU8()
            val b2 = readU8()
            val b3 = readU8()
            return b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
        }

        fun readI64LE(): Long {
            var v = 0L
            for (i in 0 until 8) {
                v = v or (readU8().toLong() shl (i * 8))
            }
            return v
        }

        fun readUVarint(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                val b = readU8()
                result = result or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
                if (shift > 63) throw IOException("Varint overflow")
            }
        }

        fun readSVarint(): Long {
            val zz = readUVarint()
            return (zz ushr 1) xor -(zz and 1L)
        }

        fun readString(): String {
            val len = readUVarint().toInt()
            if (len < 0) throw IOException("Negative string length: $len")
            if (len == 0) return ""
            if (len <= limit - pos) {
                val s = String(buf, pos, len, Charsets.UTF_8)
                pos += len
                return s
            }
            return String(readBytes(len), Charsets.UTF_8)
        }

        fun readStringTable(): Array<String> {
            val count = readUVarint().toInt()
            return Array(count) { readString() }
        }
    }

    private class Writer(private val out: OutputStream) {
        fun writeU8(v: Int) = out.write(v and 0xFF)
        fun writeBytes(b: ByteArray) = out.write(b)
        fun writeU16LE(v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
        }
        fun writeI32LE(v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
            out.write((v ushr 16) and 0xFF)
            out.write((v ushr 24) and 0xFF)
        }
        fun writeI64LE(v: Long) {
            for (i in 0 until 8) out.write(((v ushr (i * 8)) and 0xFFL).toInt())
        }
        fun writeUVarint(value: Long) {
            var v = value
            while (v >= 0x80L) {
                out.write(((v and 0x7FL) or 0x80L).toInt())
                v = v ushr 7
            }
            out.write(v.toInt())
        }
        fun writeSVarint(value: Long) {
            val zz = (value shl 1) xor (value shr 63)
            writeUVarint(zz)
        }
        fun writeString(s: String) {
            val b = s.toByteArray(Charsets.UTF_8)
            writeUVarint(b.size.toLong())
            if (b.isNotEmpty()) out.write(b)
        }
        fun writeStringTable(items: List<String>) {
            writeUVarint(items.size.toLong())
            for (s in items) writeString(s)
        }
    }
}
