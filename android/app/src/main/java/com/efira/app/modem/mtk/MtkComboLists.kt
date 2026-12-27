package com.efira.app.modem.mtk

import android.content.Context
import android.os.Build
import com.efira.app.modem.ModemJournal
import com.efira.app.modem.qc.CaComboSet
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * A MediaTek modem's band combinations: what to look for in its log ([format], read from the modem's database once per
 * firmware and kept) and the lists found there ([MtkCombos]), given to [onLists] by 0-based slot.
 */
class MtkComboLists internal constructor(private val context: Context, private val scope: CoroutineScope, private val onLists: (Map<Int, CaComboSet>) -> Unit) {
    sealed interface State {
        /** The database has not been read on this firmware yet. */
        data object Unread : State
        data object Reading : State
        /** The log is searched for [lte] lists, [nr] lists. */
        class Ready(val lte: Boolean, val nr: Boolean) : State
        class Failed(val why: String) : State
    }

    private val current = MutableStateFlow<State>(State.Unread)
    val state: StateFlow<State> get() = current

    @Volatile
    internal var format: MtkComboFormat? = null
        private set
    private val lists = MtkCombos(File(context.filesDir, "modem"))

    /** What an earlier run on this firmware read; blocks for a moment. */
    fun recall() {
        val kept = kept(context) ?: return
        take(kept)
    }

    private fun take(read: MtkComboFormat) {
        format = read
        current.value = State.Ready(read.lte.isNotEmpty(), read.hasNr)
        runCatching { lists.known(read) }.getOrNull()?.takeIf { it.isNotEmpty() }?.let(onLists)
    }

    /** Reads the modem's database through [source], unless it has been (again after a failure): seconds, and some 60 MB for them. */
    internal fun read(source: MediatekSource) {
        val now = current.value
        if (now is State.Reading || now is State.Ready) return
        current.value = State.Reading
        scope.launch(Dispatchers.IO) {
            try {
                val started = System.nanoTime()
                val read = MtkComboFormat.parse(MtkDatabaseFile.tables(source.database()) { it in MtkComboFormat.TABLES })
                    ?: throw IOException("the modem's database names no combination lists")
                // Records kept from another firmware have its numbers.
                lists.forget()
                file(context).writeText(JSONObject().put("version", VERSION).put("firmware", Build.FINGERPRINT).put("format", read.toJson()).toString())
                ModemJournal.add("MediaTek: combination lists named by the modem's database in ${(System.nanoTime() - started) / 1_000_000} ms: LTE ${read.lte.map { it.number }}, NR ${read.traces.size} traces")
                take(read)
            } catch (failure: Exception) {
                ModemJournal.add("MediaTek: combination lists: ${failure.message ?: failure.javaClass.simpleName}")
                current.value = State.Failed(failure.message ?: failure.javaClass.simpleName)
            }
        }
    }

    /** Log records the helper kept, in the order they came. */
    internal fun on(raws: List<MtkCombos.Raw>) {
        val read = format ?: return
        lists.on(read, raws)?.let(onLists)
    }

    companion object {
        private const val VERSION = 1

        private fun file(context: Context) = File(context.filesDir, "modem/mtk_combos.json")

        private fun kept(context: Context): MtkComboFormat? = runCatching {
            val json = JSONObject(file(context).takeIf { it.isFile }?.readText() ?: return null)
            if (json.optInt("version") != VERSION || json.optString("firmware") != Build.FINGERPRINT) return null
            MtkComboFormat.of(json.getJSONObject("format"))
        }.getOrNull()
    }
}
