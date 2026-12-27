package com.efira.app.modem

import com.efira.app.modem.qc.RootFailure
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.takeWhile

/**
 * The modem family the root path reads, in the order it is decided: Shannon, MediaTek, UNISOC, else Qualcomm. The
 * tests are asked lazily in that order, as each may read a property or start a process.
 */
internal inline fun familyOf(shannon: () -> Boolean, mediatek: () -> Boolean, unisoc: () -> Boolean): SourceKind = when {
    shannon() -> SourceKind.SHANNON
    mediatek() -> SourceKind.MEDIATEK
    unisoc() -> SourceKind.UNISOC
    else -> SourceKind.QUALCOMM
}

/**
 * [familyOf] for this phone now. Not cached: a Pixel 11 is told from a Shannon Pixel only once its radio has reported,
 * and UNISOC can be ruled out at run time.
 */
fun familyNow(): SourceKind = familyOf(
    { com.efira.app.modem.sec.ShannonSource.likely() },
    { com.efira.app.modem.mtk.MediatekSource.likely() },
    { com.efira.app.modem.unisoc.UnisocSource.likely() },
)

/** What the root path does after a helper failed. */
internal enum class AfterRootFailure {
    /** The family tried was ruled out: read the next one at once. */
    OTHER_FAMILY,

    /** Busy or lost: Android's readings for a while, then root again. */
    RETRY,

    /** Root cannot work in this run: Android's readings. */
    GIVE_UP,
}

/**
 * The next step after [reason] while reading [tried]. Only a UNISOC rule-out moves on to another family; any other
 * change of the family's answer meanwhile does not.
 */
internal fun afterRootFailure(tried: SourceKind, unisocRuledOut: Boolean, reason: RootFailure.Reason): AfterRootFailure = when {
    tried == SourceKind.UNISOC && unisocRuledOut -> AfterRootFailure.OTHER_FAMILY
    reason.passing -> AfterRootFailure.RETRY
    else -> AfterRootFailure.GIVE_UP
}

/**
 * These readings, standing in for root's, until [starts] (the modem's starts) moves on from [seen]; none where it has
 * already: the modem may come up while root is being tried in vain.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun <T : Any> Flow<T>.untilPast(starts: StateFlow<Int>, seen: Int): Flow<T> =
    starts.flatMapLatest { now -> if (now == seen) this else flowOf(null) }.takeWhile { it != null }.filterNotNull()

/**
 * Forcing goes through Android's radio interface with root lending the shell user: on a rooted Shannon phone without the
 * engineering menu ([menuless]), and on a rooted UNISOC phone ([viaShizuku] false), whose own forcing commands are not
 * documented. [family] is asked only when it decides.
 */
internal inline fun rootShellForcing(menuless: Boolean, viaShizuku: Boolean, family: () -> SourceKind): Boolean =
    menuless || !viaShizuku && family() == SourceKind.UNISOC

/**
 * Forcing uses root rather than Shizuku, by the [source] last read (null: nothing yet) and the last root reading's
 * [problem]. With root [granted], a lost or busy helper or a silent modem is no reason for Shizuku, though Android's
 * readings stand in meanwhile (a modem restart may take the helper away): the change restarts the helper or names the
 * app holding the modem.
 * [readsWithoutRoot]: a rooted family read through Shizuku; [heldByRoot]: [ModemMonitor.heldByRoot].
 */
internal fun forcesByRoot(source: SourceKind?, readsWithoutRoot: Boolean, heldByRoot: Boolean, granted: Boolean, problem: RootFailure.Reason?): Boolean = when {
    heldByRoot -> true
    granted && problem?.passing == true -> true
    source != null -> source.forcible && !readsWithoutRoot
    else -> granted && problem == null
}
