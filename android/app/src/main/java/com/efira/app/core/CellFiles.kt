package com.efira.app.core

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Imported cell files (docs/cell-file.md): stored unchanged in the app's files, parsed at start, and used to
 * name the modem's cells. They never leave the phone. What the phone itself finds that they lack is kept beside them
 * ([collected]), in a file of its own, until it is written into these copies of them ([merge]).
 */
class CellFiles(private val context: Context, private val scope: CoroutineScope) {
    /** A stored file: its original name, the network for rows that give none, and whether it is enabled. */
    class Entry(
        val id: String,
        val name: String,
        val bytes: Long,
        val addedAt: Long,
        val enabled: Boolean,
        val network: Operator?,
        /** Null while parsing, or if parsing [failed]. */
        val data: CellFileData?,
        val failed: Boolean = false,
    ) {
        internal fun with(enabled: Boolean = this.enabled, data: CellFileData? = this.data, failed: Boolean = this.failed, bytes: Long = this.bytes) =
            Entry(id, name, bytes, addedAt, enabled, network, data, failed)
    }

    /** A parsed file not added yet: [copy] is the app's own copy of it. */
    class Pending(val name: String, val copy: File, val data: CellFileData, val network: Operator?) {
        val bytes: Long = copy.length()
    }

    private val dir = File(context.filesDir, "cell_files")
    private val prefs = context.getSharedPreferences("cell_files", Context.MODE_PRIVATE)

    private val list = MutableStateFlow<List<Entry>>(emptyList())
    val files: StateFlow<List<Entry>> = list

    private val found = MutableStateFlow<Map<CellKey, CollectedCell>>(emptyMap())

    /** Cells the phone was on that the files lack, or have another PCI, channel or TAC for ([met]). */
    val collected: StateFlow<Map<CellKey, CollectedCell>> = found

    private val known = MutableStateFlow<Map<CellKey, CellDetails>>(emptyMap())

    /** How wide the cells the phone was on are, how many ports they have and where they look, whether or not the files have them. */
    val details: StateFlow<Map<CellKey, CellDetails>> = known

    private val collectOn = MutableStateFlow(prefs.getBoolean("collect", false))

    /** Whether new ones are collected; those there are stay in use without it. */
    val collecting: StateFlow<Boolean> = collectOn

    private val ownOn = MutableStateFlow(prefs.getBoolean("collected", true))
    private val aside = MutableStateFlow<Set<NodeKey>>(emptySet())

    /** Where the phone was on cells of sites that no file has; only [seen]'s reader uses it, one after another. */
    private val finder = com.efira.app.modem.SiteFinder(File(dir, "sights"))
    private val seen = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    /** Where the phone was on the cells no file has the azimuth of; for the same reader. */
    private val spots = com.efira.app.modem.SpotKeeper(File(dir, "spots"))

    /** What was collected has been read, so that writing it loses nothing, and which files there are. */
    @Volatile
    private var listed = false

    /** Index of the enabled files for naming modem cells; rebuilt whenever a file is parsed, added or toggled, or a cell collected. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val index: StateFlow<com.efira.app.modem.FileCellIndex> = run {
        var last: com.efira.app.modem.FileCellIndex? = null
        val name = context.getString(com.efira.app.R.string.files_collected)
        combine(list, found, ownOn, aside) { files, cells, own, aside ->
            files to com.efira.app.modem.FileCellIndex.Collecting(if (aside.isEmpty()) cells.values else cells.values.filter { it.nodeKey !in aside }, name, own)
        }
            .mapLatest { (files, cells) -> com.efira.app.modem.FileCellIndex.build(files, cells, last).also { last = it } }
            .flowOn(Dispatchers.Default)
            .stateIn(scope, SharingStarted.Eagerly, com.efira.app.modem.FileCellIndex.EMPTY)
    }

    /** The files and, after them, the collected cells' own sites as one more ([com.efira.app.modem.FileCellIndex.own]): all the map has. */
    val layers: StateFlow<List<Entry>> = combine(list, index) { files, index -> files + listOfNotNull(index.own) }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    private val techMask = MutableStateFlow(prefs.getInt("techs", CellTech.ALL))

    /** Technology filter, as a mask of [CellTech.bit]: a site passes if it has any of them. */
    val techs: StateFlow<Int> = techMask

    private val left = MutableStateFlow(prefs.getStringSet("hidden", null)?.toSet().orEmpty())

    /** Networks left out of the map and the search, by [SiteNetwork.key]. The modem's cells are named by them all the same. */
    val hidden: StateFlow<Set<String>> = left

    private val petalsOn = MutableStateFlow(prefs.getBoolean("azimuths", true))

    /** Whether the map shows where the sites' antennas look. */
    val azimuths: StateFlow<Boolean> = petalsOn

    private val petalsStrength = MutableStateFlow(PetalStrength.entries.firstOrNull { it.name == prefs.getString("azimuths_strength", null) } ?: PetalStrength.CLEAR)

    /** How much they stand out there. */
    val azimuthStrength: StateFlow<PetalStrength> = petalsStrength

    init {
        NetworkLooks.choose(NetworkLooks.read(prefs.getString(LOOKS, null)))
        scope.launch(Dispatchers.IO) {
            NetworkLooks.load(context)
            readCollected()
            launch {
                found.drop(1).collect { cells ->
                    writeCollected(cells)
                    // The states in between are left out: on the move there is a new one every few seconds.
                    delay(WRITE_EVERY_MS)
                }
            }
            launch {
                known.drop(1).collect { cells ->
                    writeDetails(cells)
                    delay(WRITE_EVERY_MS)
                }
            }
            launch { index.collect(::settle) }
            launch { for (task in seen) task() }
            load()
        }
    }

    /** Takes out what the files have by now, and gives the cells on their sites those sites' places. */
    private fun settle(files: com.efira.app.modem.FileCellIndex) {
        val stand = files.collected.filter { it.fileId != com.efira.app.modem.FileCellIndex.OWN && !it.cell.exact && !it.cell.saysAs(it.cell.on(it.site)) }
        if (files.told.isEmpty() && stand.isEmpty()) return
        found.update { cells ->
            cells - files.told.filter { cells[it.key] === it }.map { it.key }.toSet() + stand.filter { cells[it.cell.key] === it.cell }.map { on -> on.cell.key to on.cell.on(on.site) }
        }
    }

    /** Cells can be collected now: asked for, and with all the enabled files in [index]. */
    val collects: Boolean get() = collectOn.value && ready

    /** All the enabled files are in [index], so that it says what they lack. */
    private val ready: Boolean get() = listed && list.value.let { files -> index.value.entries == files && files.none { it.enabled && it.data == null && !it.failed } }

    /**
     * The phone is on [cell] for certain ([com.efira.app.modem.CellCollector]): what the files lack of it is kept. [gnbBits]:
     * how long its network's gNB ids are, for a cell no file has the site of.
     */
    fun met(cell: com.efira.app.modem.RadioCell, at: Long, gnbBits: Int) {
        val day = dayOf(at)
        val lacks = index.value.lacking(cell, day)
        found.update { CollectedCells.after(it, cell, day, lacks, gnbBits) }
    }

    /**
     * Takes what a whole log has ([com.efira.app.modem.SessionCells]), once all the enabled files are read; how many cells
     * are new in [collected] or say something else now.
     */
    suspend fun take(log: com.efira.app.modem.SessionCells, gnbBits: (com.efira.app.modem.RadioCell) -> Int): Int {
        while (!ready) delay(READY_EVERY_MS)
        if (!collectOn.value) return 0
        val files = index.value
        files.prepare(log.met.map { it.cell })
        val met = log.met.map { Triple(it.cell, dayOf(it.at), files.lacking(it.cell, dayOf(it.at))) }
        var changed = 0
        found.update { before ->
            val after = met.fold(before) { cells, (cell, day, lacks) -> CollectedCells.after(cells, cell, day, lacks, gnbBits(cell)) }
            changed = after.count { (key, cell) -> before[key]?.saysAs(cell) != true }
            after
        }
        for (seen in log.seen) saw(seen.cell, seen.sights)
        for (told in log.told) told(told.details, told.at)
        return changed
    }

    private fun dayOf(at: Long) = java.time.Instant.ofEpochMilli(at).atZone(java.time.ZoneId.systemDefault()).toLocalDate()

    /** What the modem said of a cell the phone is on, besides who it is. */
    fun told(what: com.efira.app.modem.DetailCollector.Told, at: Long) {
        val key = CollectedCells.keyOf(what.cell) ?: return
        val day = dayOf(at)
        known.update { all ->
            val was = all[key]
            val now = (was ?: CellDetails(key, last = day)).told(what.width, what.ports, day)
            if (now === was) all else all + (key to now)
        }
    }

    /**
     * Where the phone was on [cell], after [met] for it: where its antenna looks, unless a file says, and if no file has its
     * site, the site's place are worked out from this.
     */
    fun saw(cell: com.efira.app.modem.RadioCell, sights: List<com.efira.app.modem.Sight>) {
        val key = CollectedCells.keyOf(cell) ?: return
        if ((index.value.rowOf(key)?.azimuth ?: -1) < 0) seen.trySend { if (spots.add(key, sights)) aim(listOf(key)) }
        val kept = found.value[key] ?: return
        if (kept.exact || index.value.hasSiteOf(kept.key)) return
        val node = kept.nodeKey
        seen.trySend {
            val mast = MastJoin.with(found.value.values, node)
            val place = finder.add(node, sights, mast)
            if (place != null) {
                found.update { cells -> cells + cells.values.filter { it.nodeKey in mast && !it.exact }.mapNotNull { was -> was.foundAt(place)?.let { was.key to it } } }
                aimAll(mast)
            }
        }
    }

    /** Works out anew where the cells [keys] look, from their sites' places as they are now. */
    private fun aim(keys: Collection<CellKey>) {
        val files = index.value
        val now = keys.associateWith { key ->
            val own = found.value[key]?.takeIf { it.placed }
            val site = if (own == null) files.siteOf(key) else null
            when {
                own != null -> com.efira.app.modem.AntennaDirection.of(spots.of(key), own.lat, own.lon, own.accuracyM)
                site != null -> com.efira.app.modem.AntennaDirection.of(spots.of(key), site.lat, site.lon, site.accuracyM)
                else -> null
            } ?: -1
        }
        known.update { all ->
            val turned = now.filter { (key, azimuth) -> (all[key]?.azimuth ?: -1) != azimuth }
            if (turned.isEmpty()) all else all + turned.map { (key, azimuth) -> key to (all[key] ?: CellDetails(key, last = java.time.LocalDate.now())).looking(azimuth) }
        }
    }

    /** The same for all collected cells of [nodes], whose site stands elsewhere now. */
    private fun aimAll(nodes: Set<NodeKey>) = aim(found.value.values.filter { it.nodeKey in nodes }.map { it.key })

    /** Puts a site no file has, with the eNBs and gNBs [nodes], where the person says it stands. */
    fun setPlace(nodes: Set<NodeKey>, lat: Double, lon: Double) {
        found.update { cells -> cells + cells.values.filter { it.nodeKey in nodes }.map { it.key to it.placedAt(lat, lon, 0) } }
        seen.trySend {
            tidy()
            aimAll(nodes)
        }
    }

    /** Calls the mast of the collected eNBs and gNBs [nodes], which no file has, [name]; blank for their numbers again. */
    fun setName(nodes: Set<NodeKey>, name: String) = found.update { MastJoin.named(it, nodes, name) }

    /** Where the antennas of collected cells look as the person says, degrees or [FileCell.ALL_ROUND]; −1 for what the phone works out itself. */
    fun setAzimuths(azimuths: Map<CellKey, Int>) = found.update { cells -> cells + azimuths.mapNotNull { (key, azimuth) -> cells[key]?.let { key to it.aimed(azimuth) } } }

    /** Puts the collected eNBs and gNBs [nodes] on one mast with [near]'s, until they are taken [apart]. */
    fun join(nodes: Set<NodeKey>, near: MastJoin.Near) {
        seen.trySend {
            // Where the phone was on any of them tells of the one mast.
            val place = if (near.nodes.isEmpty()) null else runCatching { finder.place(nodes + near.nodes) }.getOrNull()
            val before = found.value
            found.update { if (near.nodes.isEmpty()) MastJoin.onFile(it, nodes, near.site) else MastJoin.join(it, nodes, near.nodes, place) }
            follow(before, found.value)
            aimAll(nodes + near.nodes)
        }
    }

    /** Each of [nodes] on a mast of its own again. */
    fun apart(nodes: Set<NodeKey>) {
        seen.trySend {
            val places = nodes.associateWith { runCatching { finder.place(it) }.getOrNull() }
            found.update { MastJoin.apart(it, nodes, places::get) }
            tidy()
            aimAll(nodes)
        }
    }

    /** Puts the cells [keys] of a mast, some of its eNBs' and gNBs', on a mast of their own where the person says ([NodeSplit]). */
    fun split(keys: Set<CellKey>, lat: Double, lon: Double) = rearrange { NodeSplit.split(it, keys, lat, lon) }

    /** The parts [nodes] of eNBs and gNBs at their other cells again. */
    fun unsplit(nodes: Set<NodeKey>) = rearrange { NodeSplit.whole(it, nodes) }

    /** Gives cells to other parts of their nodes, with where the phone was on them, and places both anew. */
    private fun rearrange(change: (Map<CellKey, CollectedCell>) -> Map<CellKey, CollectedCell>) {
        // At once, for the map; the rest is the reader's.
        var before = emptyMap<CellKey, CollectedCell>()
        found.update {
            before = it
            change(it)
        }
        val after = found.value
        seen.trySend { follow(before, after) }
    }

    private fun follow(before: Map<CellKey, CollectedCell>, after: Map<CellKey, CollectedCell>) {
        val moved = after.values.filter { cell -> before[cell.key].let { it != null && it.nodeKey != cell.nodeKey } }
        for ((way, cells) in moved.groupBy { before.getValue(it.key).nodeKey to it.nodeKey }) finder.move(way.first, way.second, cells.mapTo(HashSet()) { it.id })
        val nodes = moved.flatMapTo(LinkedHashSet()) { listOf(before.getValue(it.key).nodeKey, it.nodeKey) }
        for (mast in nodes.map { MastJoin.with(found.value.values, it) }.distinct()) {
            val place = runCatching { finder.place(mast) }.getOrNull() ?: continue
            found.update { cells -> cells + cells.values.filter { it.nodeKey in mast && !it.exact }.mapNotNull { was -> was.foundAt(place)?.let { was.key to it } } }
        }
        tidy()
        aim(after.keys.filter { key -> before[key].let { it != null && (it.lat != after.getValue(key).lat || it.lon != after.getValue(key).lon) } })
    }

    /** Takes the site with [nodes] off the map while it is being put in its place; none for none. */
    fun setAside(nodes: Set<NodeKey>) {
        aside.value = nodes
    }

    /** Where the site may stand, or [cells] of it alone, however little is known; null for nothing at all. */
    suspend fun guess(node: NodeKey, cells: Set<Long>? = null): com.efira.app.modem.WorkedOutPlace? {
        val answer = CompletableDeferred<com.efira.app.modem.WorkedOutPlace?>()
        seen.trySend { answer.complete(runCatching { finder.place(node, cells) }.getOrNull()) }
        return answer.await()
    }

    /** Whether the map has, and the modem is named by, the collected cells' own sites. */
    fun setCollectedShown(on: Boolean) {
        ownOn.value = on
        prefs.edit().putBoolean("collected", on).apply()
    }

    fun setCollecting(on: Boolean) {
        collectOn.value = on
        prefs.edit().putBoolean("collect", on).apply()
    }

    /** Forgets a collected cell, or all of them without [keys]. */
    fun forget(keys: Set<CellKey>? = null) {
        found.update { if (keys == null) emptyMap() else it - keys }
        known.update { if (keys == null) emptyMap() else it - keys }
        seen.trySend {
            tidy()
            if (keys == null) spots.clear() else spots.forget(keys)
        }
    }

    /** Leaves where the phone was only for the sites still to be found, and those that may be again ([apart], [unsplit]). */
    private fun tidy() = finder.keep(found.value.values.filter { !it.exact || it.joined != null || it.split > 0 }.mapTo(HashSet()) { it.nodeKey })

    /**
     * The collected cells as a file, the newest first; «changed» are those the files have with another PCI, channel or TAC,
     * «known» those they have as they are, for the sake of their [details].
     */
    fun writeCollected(out: Appendable) {
        val cells = found.value
        val files = index.value
        val more = known.value
        writeCollected(out, cells.values.filter { it.placed } + more.values.filter { it.any && it.key !in cells }.mapNotNull { files.asCollected(it.key, it.last) }, joins = false)
    }

    private fun writeCollected(out: Appendable, cells: Collection<CollectedCell>, joins: Boolean) {
        val changed = index.value.collected.filter { it.was != null }.map { it.cell.key }.toSet()
        val collected = found.value
        CollectedCells.write(
            out, cells.sortedWith(compareByDescending<CollectedCell> { it.last }.thenBy { it.site }.thenBy { it.id }), joins, if (joins) { _ -> null } else known.value::get,
        ) { if (it.key in changed) "changed" else if (it.key in collected) "new" else "known" }
    }

    /** What [merge] would write into a file: [cells], and [details] of these and of others the file has as they are. */
    class ToMerge(val cells: List<com.efira.app.modem.CollectedOnSite>, val details: Map<CellKey, CellDetails>) {
        val adds: Int = cells.count { it.was == null }
        val changes: Int = (cells.filter { it.was != null }.map { it.cell.key } + (details.keys - cells.map { it.cell.key }.toSet())).size
    }

    /** What [merge] has done to [file]; [read] is false if it did not fit the memory beside the old one and is read at the next start. */
    class Merged(val file: Entry, val changed: Int, val added: Int, val read: Boolean)

    /**
     * The files [merge] would change, with the collected cells it would write into each. A CLF has no place for a PCI. A
     * site no file has goes into the one with the most sites of its network, once it stands where it does for certain. An
     * azimuth set by hand is written where the file has none, an estimated one is not, as an approximate site is not.
     */
    fun mergeable(index: com.efira.app.modem.FileCellIndex, details: Map<CellKey, CellDetails>): Map<Entry, ToMerge> {
        val files = index.entries.filter { it.enabled && it.data?.format == CellFileFormat.CSV }
        val own = HashMap<Int, Entry?>()
        val out = LinkedHashMap<Entry, ArrayList<com.efira.app.modem.CollectedOnSite>>()
        for (on in index.collected) {
            val into = if (on.fileId != com.efira.app.modem.FileCellIndex.OWN) files.firstOrNull { it.id == on.fileId } else if (!on.cell.exact) null else {
                val network = on.cell.key.network
                own.getOrPut(network) { files.filter { it.data!!.sitesOf(network) > 0 }.maxByOrNull { it.data!!.sitesOf(network) } }
            }
            if (into != null) out.getOrPut(into) { ArrayList() } += on
        }
        val lacking = index.lacking(details.values)
        return (out.keys + lacking.keys).associateWith { entry ->
            val cells = out[entry].orEmpty()
            ToMerge(cells, (lacking[entry].orEmpty() + cells.mapNotNull { details[it.cell.key] }.filter { it.widthKhz >= 0 || it.portCount >= 0 }).associateBy { it.key })
        }
    }

    /**
     * Writes the collected cells into the app's copies of the files their sites are in, which then have them; the files
     * those were added from stay as they are. [progress] gets the share done, 0–1. Stopped, it leaves all as it was.
     */
    suspend fun merge(progress: (Float) -> Unit = {}): List<Merged> = withContext(Dispatchers.IO) {
        val files = mergeable(index.value, known.value)
        files.entries.mapIndexed { at, (entry, all) ->
            val cells = all.cells
            fun done(share: Float) = progress((at + share) / files.size)
            val table = entry.data!!.table
            val kept = File(dir, entry.id)
            val next = File(dir, entry.id + NEXT)
            val network = entry.network?.let(::networkOf)
            try {
                val result = next.outputStream().buffered(1 shl 16).use { out ->
                    CellFileMerge.merge(
                        { kept.inputStream() }, out, network, cells.filter { it.was != null }.map { it.cell }, cells.filter { it.was == null }.map { it.cell },
                        bandOf = { tech, channel -> (0 until table.cellCount).firstOrNull { table.channel(it) == channel && table.tech(it) == tech }?.let(table::band) }, all.details,
                    ) {
                        ensureActive()
                        done(it * WRITING_SHARE)
                    }
                }
                val data = try {
                    parse(next, entry.network) { done(WRITING_SHARE + it * (1 - WRITING_SHARE)) }
                } catch (_: TooManyRows) {
                    null
                }
                withContext(kotlinx.coroutines.NonCancellable) {
                    val bytes = next.length()
                    if (!next.renameTo(kept)) throw IOException("not renamed")
                    list.update { entries -> entries.map { if (it.id == entry.id) it.with(data = data ?: it.data, bytes = bytes) else it } }
                    // Read again, the file has them and they go by themselves; not read, they must not be written in twice.
                    if (data == null) found.update { it - result.cells }
                }
                Merged(entry, result.changed, result.added, read = data != null)
            } finally {
                next.delete()
            }
        }
    }

    /** Writes the app's copy of a file, with all that was merged into it, to [uri] (from the system picker). */
    suspend fun saveCopy(entry: Entry, uri: Uri) = withContext(Dispatchers.IO) {
        val out = context.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("unwritable")
        out.use { to -> File(dir, entry.id).inputStream().use { from -> copyWhileActive(from, to) } }
    }

    private fun readCollected() {
        val file = File(dir, COLLECTED)
        if (file.isFile) runCatching { file.useLines { lines -> found.value = CollectedCells.read(lines).associateBy { it.key } } }
        val more = File(dir, DETAILS)
        if (more.isFile) runCatching { more.useLines { lines -> known.value = CellDetails.read(lines) } }
        seen.trySend(::tidy)
    }

    private fun writeDetails(cells: Map<CellKey, CellDetails>) {
        runCatching {
            dir.mkdirs()
            val next = File(dir, DETAILS + NEXT)
            next.bufferedWriter().use { CellDetails.write(it, cells.values) }
            if (!next.renameTo(File(dir, DETAILS))) throw IOException("not renamed")
        }
    }

    private fun writeCollected(cells: Map<CellKey, CollectedCell>) {
        runCatching {
            dir.mkdirs()
            val next = File(dir, COLLECTED + NEXT)
            next.bufferedWriter().use { writeCollected(it, cells.values, joins = true) }
            if (!next.renameTo(File(dir, COLLECTED))) throw IOException("not renamed")
        }
    }

    private fun load() {
        val index = runCatching { JSONArray(prefs.getString("index", "[]")) }.getOrDefault(JSONArray())
        val kept = (0 until index.length()).mapNotNull { at ->
            val item = index.optJSONObject(at) ?: return@mapNotNull null
            val id = item.optString("id").ifEmpty { null } ?: return@mapNotNull null
            val file = File(dir, id)
            if (!file.isFile) return@mapNotNull null
            Entry(id, item.optString("name"), file.length(), item.optLong("added"), item.optBoolean("enabled", true), Operator.ofKey(item.optString("network")), null)
        }
        list.value = kept
        listed = true
        // Parse one at a time so small files are ready before a big CLF.
        for (entry in kept) {
            val data = runCatching { CellFileParser.parse({ File(dir, entry.id).inputStream() }, entry.network?.let(::networkOf)) }.getOrNull()
            list.update { entries -> entries.map { if (it.id == entry.id) it.with(data = data, failed = data == null) else it } }
        }
    }

    private fun save() {
        val index = JSONArray()
        for (entry in list.value) {
            index.put(
                JSONObject().put("id", entry.id).put("name", entry.name).put("added", entry.addedAt).put("enabled", entry.enabled)
                    .put("network", entry.network?.key ?: ""),
            )
        }
        prefs.edit().putString("index", index.toString()).apply()
    }

    /**
     * Copies the file at [uri] (from the system picker) and parses the copy, without adding it. [progress] gets the share
     * parsed, 0–1, off the main thread. Throws [TooManyRows] for one that does not fit the memory.
     */
    suspend fun read(uri: Uri, progress: (Float) -> Unit = {}): Pending = withContext(Dispatchers.IO) {
        val name = displayName(uri) ?: uri.lastPathSegment?.substringAfterLast('/') ?: "cells.csv"
        NetworkLooks.load(context)
        // Copies an earlier run of the app left behind.
        context.cacheDir.listFiles { file -> file.name.startsWith(COPY) }?.forEach { it.delete() }
        val copy = File.createTempFile(COPY, null, context.cacheDir)
        try {
            val input = context.contentResolver.openInputStream(uri) ?: throw IOException("unreadable")
            input.use { from -> copy.outputStream().use { to -> copyWhileActive(from, to) } }
            Pending(name, copy, parse(copy, null, progress), null)
        } catch (failure: Throwable) {
            copy.delete()
            throw failure
        }
    }

    /** Drops a pending file that is not to be added. */
    fun discard(pending: Pending) {
        scope.launch(Dispatchers.IO) { pending.copy.delete() }
    }

    private suspend fun copyWhileActive(from: InputStream, to: OutputStream) {
        val buffer = ByteArray(64 * 1024)
        while (true) {
            currentCoroutineContext().ensureActive()
            val read = from.read(buffer)
            if (read < 0) return
            to.write(buffer, 0, read)
        }
    }

    /** Parses [file] until the coroutine is cancelled. */
    private suspend fun parse(file: File, network: Operator?, progress: (Float) -> Unit): CellFileData = withContext(Dispatchers.Default) {
        CellFileParser.parse({ file.inputStream() }, network?.let(::networkOf)) {
            ensureActive()
            progress(it)
        }
    }

    /** Re-parses the pending file with [network] for rows that give none. */
    suspend fun withNetwork(pending: Pending, network: Operator?, progress: (Float) -> Unit = {}): Pending =
        Pending(pending.name, pending.copy, parse(pending.copy, network, progress), network)

    /** Stores the pending file, enabled. */
    suspend fun add(pending: Pending): Entry = withContext(Dispatchers.IO) {
        dir.mkdirs()
        val id = "f" + System.currentTimeMillis()
        val kept = File(dir, id)
        if (!pending.copy.renameTo(kept)) pending.copy.copyTo(kept)
        val entry = Entry(id, pending.name, kept.length(), System.currentTimeMillis(), true, pending.network, pending.data)
        list.update { it + entry }
        save()
        // Added to be seen.
        setHidden(left.value - entry.data?.networks.orEmpty().map { it.network.key }.toSet())
        entry
    }

    fun remove(id: String) {
        list.update { entries -> entries.filterNot { it.id == id } }
        save()
        scope.launch(Dispatchers.IO) { File(dir, id).delete() }
    }

    fun setEnabled(id: String, enabled: Boolean) {
        list.update { entries -> entries.map { if (it.id == id) it.with(enabled = enabled) else it } }
        save()
    }

    fun setAzimuths(on: Boolean) {
        petalsOn.value = on
        prefs.edit().putBoolean("azimuths", on).apply()
    }

    fun setAzimuthStrength(strength: PetalStrength) {
        petalsStrength.value = strength
        prefs.edit().putString("azimuths_strength", strength.name).apply()
    }

    fun setHidden(keys: Set<String>) {
        left.value = keys
        prefs.edit().putStringSet("hidden", keys).apply()
    }

    /** Draws the sites of every network of this name as [look]; null, or its own, for its own. */
    fun setLook(network: SiteNetwork, look: SiteLook?) {
        val looks = NetworkLooks.chosen.value
        NetworkLooks.choose(if (look == null || look == network.ownLook) looks - network.key else looks + (network.key to look))
        prefs.edit().putString(LOOKS, NetworkLooks.write(NetworkLooks.chosen.value)).apply()
    }

    fun setTechs(mask: Int) {
        techMask.value = mask
        prefs.edit().putInt("techs", mask).apply()
    }

    private fun displayName(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()

    companion object {
        /** The preferences' key of the chosen looks; the files' own part of them stays on the phone. */
        const val LOOKS = "looks"

        /** The end of the name of a file being merged into. */
        private const val NEXT = ".new"

        /** How much of [merge]'s time goes into writing the file, the rest into reading it again. */
        private const val WRITING_SHARE = 0.35f

        /** The collected cells' own file, and how often it is written at most. */
        private const val COLLECTED = "collected.csv"
        private const val DETAILS = "details"
        private const val WRITE_EVERY_MS = 5_000L
        private const val READY_EVERY_MS = 200L

        /** Name prefix of the pending files' copies in the cache. */
        private const val COPY = "cell-file"

        /** The networks the app knows by name (Ukraine's); null for any other. */
        fun operatorOf(mcc: Int, mnc: Int): Operator? = if (mcc != 255) null else when (mnc) {
            1 -> Operator.VODAFONE
            2, 3 -> Operator.KYIVSTAR
            6 -> Operator.LIFECELL
            else -> null
        }

        fun mncOf(operator: Operator): Int = when (operator) {
            Operator.KYIVSTAR -> 3
            Operator.VODAFONE -> 1
            Operator.LIFECELL -> 6
        }

        fun networkOf(operator: Operator) = CellFileParser.Network(255, mncOf(operator))

        /** Maps an operator column's value to a network: "Kyivstar", "Київстар", "MTS", … */
        fun operatorNamed(text: String): Operator? {
            val name = text.trim().lowercase().filter { it.isLetterOrDigit() }
            return when {
                name.startsWith("kyiv") || name.startsWith("київ") || name.startsWith("киев") || name == "ks" -> Operator.KYIVSTAR
                name.startsWith("voda") || name.startsWith("вода") || name == "mts" || name == "мтс" || name == "vf" -> Operator.VODAFONE
                name.startsWith("life") || name.startsWith("лайф") || name.startsWith("astelit") || name == "lc" -> Operator.LIFECELL
                else -> null
            }
        }

        /**
         * A template cell file (docs/cell-file.md): a site with a cell of each technology, its address and description in
         * its first row, and a site of another network.
         */
        const val TEMPLATE = "# Efira cell file: one row a cell\n" +
            "tech;mcc;mnc;site;address;description;lat;lon;area;node;cell;code;channel;azimuth;name\n" +
            "GSM;001;01;SITE_0001;1 Sample Street, London;Rooftop, three sectors;51.47790;-0.00150;1203;;12345;35;62;120;SITE_0001_G1\n" +
            "UMTS;001;01;SITE_0001;;;51.47790;-0.00150;1203;342;12345;210;10663;120;SITE_0001_U1\n" +
            "LTE;001;01;SITE_0001;;;51.47790;-0.00150;26768;113931;32;51;1500;120;SITE_0001_L18\n" +
            "NR;001;01;SITE_0001;;;51.47790;-0.00150;26768;113931;801;51;643296;120;SITE_0001_N35\n" +
            "GSM;001;02;SITE_0420;;;51.46900;-0.01410;31011;;4021;12;698;240;\n"
    }
}
