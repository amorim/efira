package com.efira.app.modem.log

import com.efira.app.modem.Blocked
import com.efira.app.modem.ModemMonitor
import com.efira.app.modem.ModemState
import com.efira.app.modem.ResolvedSim
import com.efira.app.modem.SourceKind
import com.efira.app.modem.withoutCells
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File

/**
 * A position in [session], playing or paused. [log] is the saved log it was opened from, if any. [sought]: the moment
 * was picked (a seek, a step, a hold), not reached by playback.
 */
data class Cursor(
    val session: ModemSession,
    val at: Long,
    val playing: Boolean = false,
    val speed: Int = 1,
    val log: File? = null,
    val sought: Boolean = true,
)

/**
 * The replay state at the cursor: the reading resolved against the map as live ones are, and the tracks as they stood.
 * [served]: for each SIM without a serving cell at that moment, its last reading that had one, filled in as of its own
 * time. [gone]: where the modem named no SIM (it was restarting), those of the last reading that had any, without cells.
 */
class HeldFrame(
    val cursor: Cursor,
    val state: ModemState,
    val view: SessionView,
    val served: Map<Int, ServedSim> = emptyMap(),
    val gone: GoneSims? = null,
)

/** [sim] as read at [at] from [source], when it last had a serving cell. */
class ServedSim(val sim: ResolvedSim, val at: Long, val source: SourceKind?)

/** The SIMs [read] last, from [source], before the modem named none: without what was read of them. */
class GoneSims(read: List<ResolvedSim>, val source: SourceKind?) {
    val sims: List<ResolvedSim> = read.map { it.withoutCells() }
}

/**
 * Holds the page at a moment of the live session while recording continues, or replays a saved log on its own
 * timeline: seek, step a reading at a time, or play at a chosen speed. With no cursor the page is live.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ModemPlayer(private val monitor: ModemMonitor, private val scope: CoroutineScope) {
    val cursor: StateFlow<Cursor?> get() = held
    private val held = MutableStateFlow<Cursor?>(null)

    /** The part of the cursor's session being picked to keep as a log of its own ([LogCut]); null when none is. */
    val trim: StateFlow<LongRange?> get() = trimmed
    private val trimmed = MutableStateFlow<LongRange?>(null)

    /** Progress of a log being loaded, 0…1; null when none is. */
    val loading: StateFlow<Float?> get() = progress
    private val progress = MutableStateFlow<Float?>(null)

    /** True while the log being loaded is first made of a raw modem log ([loading] is that step's then). */
    val loadingRaw: StateFlow<Boolean> get() = making
    private val making = MutableStateFlow(false)
    private var loader: Job? = null
    private var player: Job? = null

    val frame: StateFlow<HeldFrame?> = held
        .mapLatest { cursor ->
            // Runs after the last frame's block has finished (mapLatest joins it), so nothing refills the cache.
            if (cursor == null) pastStates = emptyList()
            cursor?.let { frameAt(it) }
        }
        .flowOn(Dispatchers.Default)
        .stateIn(scope, SharingStarted.Eagerly, null)

    private fun frameAt(cursor: Cursor): HeldFrame {
        val view = cursor.session.view(cursor.at)
        val state = monitor.named(view.reading, view.place, files = !cursor.session.meta.anonymous)
        val gone = if (state.blocked == Blocked.NO_SIM) cursor.session.lastListedAt(cursor.at)?.let { at -> pastState(cursor.session, at).let { GoneSims(it.sims, it.source) } } else null
        val served = HashMap<Int, ServedSim>()
        for (sim in gone?.sims ?: state.sims) {
            if (sim.primary != null) continue
            val slot = sim.sim.slot
            val at = cursor.session.lastServedAt(slot, cursor.at) ?: continue
            val past = pastState(cursor.session, at)
            past.sims.firstOrNull { it.sim.slot == slot && it.primary != null }?.let { served[slot] = ServedSim(it, at, past.source) }
        }
        return HeldFrame(cursor, state, view, served, gone)
    }

    /** Cache for [pastState]: during playback the same readings are wanted frame after frame. Holds their session. */
    @Volatile
    private var pastStates: List<Triple<ModemSession, Long, ModemState>> = emptyList()

    /** The reading at [at], resolved against the map. */
    private fun pastState(session: ModemSession, at: Long): ModemState =
        pastStates.firstOrNull { it.first === session && it.second == at }?.third
            ?: stateAt(session, at).also { pastStates = pastStates.takeLast(PAST_STATES - 1) + Triple(session, at, it) }

    /**
     * Holds the live session at [at] (its last reading if null), not before its first reading; no-op until there is
     * one. With [mark] the moment is marked in its log ([ModemMonitor.mark]).
     */
    fun hold(at: Long? = null, mark: Boolean = false) {
        val session = monitor.session.value ?: return
        val first = session.firstReadingAt ?: return
        val moment = at?.coerceAtLeast(first) ?: session.lastReadingAt ?: return
        stop()
        if (held.value?.session !== session) trimmed.value = null
        held.value = Cursor(session, moment)
        if (mark) monitor.mark(session, moment)
    }

    /** Starts picking a part of the cursor's session: all of it at first. Playback stops. */
    fun startTrim() {
        val cursor = held.value ?: return
        val first = cursor.session.firstReadingAt ?: return
        stop()
        trimmed.value = first..maxOf(cursor.session.lastReadingAt ?: first, first + 1)
    }

    fun setTrim(from: Long, to: Long) {
        if (trimmed.value != null) trimmed.value = from..to
    }

    fun endTrim() {
        trimmed.value = null
    }

    /**
     * [session]'s reading at [at] named against the map and filled in, as the pages would show it. Blocking: it unpacks the
     * reading.
     */
    fun stateAt(session: ModemSession, at: Long): ModemState {
        val (reading, place) = session.readingAt(at)
        val named = monitor.named(reading, place, files = !session.meta.anonymous)
        return named.copy(sims = named.sims.map { session.filledIn(it, at) })
    }

    /** Returns to live, closing any opened log. */
    fun release() {
        stop()
        loader?.cancel()
        progress.value = null
        making.value = false
        trimmed.value = null
        held.value = null
    }

    /** Stops loading a log (a raw one being made a log stops at once, leaving nothing); what was open stays. */
    fun stopLoading() {
        loader?.cancel()
        loader = null
        progress.value = null
        making.value = false
    }

    /**
     * Moves the cursor, not before the first reading: earlier there is no reading for the pages, only app events and
     * messages. While playing, playback continues from there (the pending step is dropped).
     */
    fun seek(at: Long) {
        // Not coerceIn: live, a new first reading is listed just before lastAt moves to it, so the bounds may cross.
        val cursor = held.updateAndGet { cursor ->
            cursor?.copy(at = at.coerceAtMost(cursor.session.lastAt).coerceAtLeast(cursor.session.firstReadingAt ?: cursor.session.firstAt), sought = true)
        }
        if (cursor?.playing == true && !scrubbing) play()
    }

    /** Scrubbing starts ([on]) or ends; while playing, playback pauses until it ends. */
    fun scrub(on: Boolean) {
        scrubbing = on
        if (held.value?.playing == true) if (on) player?.cancel() else play()
    }

    @Volatile
    private var scrubbing = false

    /** Steps a reading forward (+1) or back (−1). */
    fun step(direction: Int) {
        stop()
        held.update { cursor -> cursor?.session?.stepFrom(cursor.at, direction)?.let { cursor.copy(at = it, playing = false, sought = true) } ?: cursor?.copy(playing = false) }
    }

    fun setSpeed(speed: Int) {
        held.update { it?.copy(speed = speed) }
    }

    fun toggle() {
        val cursor = held.value ?: return
        if (cursor.playing) {
            stop()
            return
        }
        // At the end: start over where the log opened.
        val from = if (cursor.session.stepFrom(cursor.at, 1) == null) cursor.session.openingAt() ?: cursor.at else cursor.at
        held.value = cursor.copy(at = from, playing = true, sought = true)
        if (!scrubbing) play()
    }

    /** Restarts the playback loop from the cursor (so a seek drops the step it was waiting for). */
    private fun play() {
        player?.cancel()
        player = scope.launch {
            while (isActive) {
                val now = held.value ?: break
                if (!now.playing) break
                val next = now.session.stepFrom(now.at, 1)
                if (next == null) {
                    held.update { it?.copy(playing = false) }
                    break
                }
                // Gaps in the log (reading was paused) are capped at MAX_STEP_MS.
                delay(((next - now.at) / now.speed).coerceIn(MIN_STEP_MS, MAX_STEP_MS))
                // Skip the step if the cursor moved meanwhile (a seek during the delay).
                held.update { if (it != null && it.playing && it.session === now.session && it.at == now.at) it.copy(at = next, sought = false) else it }
            }
        }
    }

    private fun stop() {
        player?.cancel()
        player = null
        held.update { it?.copy(playing = false) }
    }

    /** Loads a saved log ([loading] reports progress) and holds it at its first reading; with [trim], picking a part. */
    fun open(file: File, onFailure: (Exception) -> Unit, trim: Boolean = false) = load(onFailure, trim) { file }

    /**
     * Opens what [copy] brings onto the app's storage (picked files): a log as it is, or one made of raw modem logs,
     * which reports its progress to the function it is given ([loadingRaw]). Interrupted when the loading stops.
     */
    fun openImported(onFailure: (Exception) -> Unit, copy: ((Float) -> Unit) -> File) = load(onFailure, file = copy)

    /**
     * Opens a log shared from another app (a messenger, a file manager…): [copy] brings it onto the app's storage, then
     * it opens as in [openImported]. [sent] signals the UI to open it.
     */
    fun openSent(onFailure: (Exception) -> Unit, copy: ((Float) -> Unit) -> File) {
        sentLog.value = true
        load(onFailure, file = copy)
    }

    /** True while a log shared from another app is not opened in the UI yet; cleared by [sentShown]. */
    val sent: StateFlow<Boolean> get() = sentLog
    private val sentLog = MutableStateFlow(false)

    fun sentShown() {
        sentLog.value = false
    }

    private fun load(onFailure: (Exception) -> Unit, trim: Boolean = false, file: ((Float) -> Unit) -> File) {
        stop()
        loader?.cancel()
        trimmed.value = null
        progress.value = 0f
        making.value = false
        loader = scope.launch {
            try {
                // Interruptible: a raw log being made a log stops with the loading.
                val log = runInterruptible(Dispatchers.IO) {
                    file { share ->
                        making.value = true
                        progress.value = share
                    }
                }
                making.value = false
                progress.value = 0f
                // One log in memory at a time: an 8-hour log is ~150 MB of heap, against limits from 192 MB.
                held.update { cursor -> cursor?.takeIf { it.log == null } }
                val session = withContext(Dispatchers.IO) {
                    // Cancelled (another log opened meanwhile): stop reading instead of loading two at once.
                    ModemSession.load(log, monitor.decoder, monitor.gnbLengths) { ensureActive(); progress.value = it }
                }
                held.value = Cursor(session, session.openingAt() ?: session.firstAt, log = log)
                if (trim) startTrim()
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                // Stopped ([stopLoading], another log opened): a raw log stopped while being made fails, and that is
                // no failure to tell.
                if (!isActive) return@launch
                onFailure(failure)
            } finally {
                progress.value = null
                making.value = false
            }
        }
    }

    private companion object {
        const val MIN_STEP_MS = 40L
        const val MAX_STEP_MS = 1_500L

        /** The last with a SIM, and each of two SIMs' last with a serving cell. */
        const val PAST_STATES = 3
    }
}
