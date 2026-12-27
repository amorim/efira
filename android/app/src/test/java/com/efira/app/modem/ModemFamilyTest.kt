package com.efira.app.modem

import com.efira.app.modem.qc.RootFailure
import com.efira.app.modem.unisoc.UnisocSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

/** The family the root path reads, and what it does when a helper fails. */
class ModemFamilyTest {
    @Test
    fun theFamiliesInTheirOrder() {
        assertEquals(SourceKind.SHANNON, familyOf({ true }, { true }, { true }))
        assertEquals(SourceKind.MEDIATEK, familyOf({ false }, { true }, { true }))
        assertEquals(SourceKind.UNISOC, familyOf({ false }, { false }, { true }))
        assertEquals(SourceKind.QUALCOMM, familyOf({ false }, { false }, { false }))
        // Later tests are not asked once one answers.
        assertEquals(SourceKind.SHANNON, familyOf({ true }, { error("asked") }, { error("asked") }))
    }

    @Test
    fun aRuledOutUnisocPhoneIsReadAsQualcomm() {
        // A T606 phone's platform, before and after its declaration ruled the modem out.
        assertEquals(SourceKind.UNISOC, familyOf({ false }, { false }, { UnisocSource.likely(false, null, "ums9230") }))
        assertEquals(SourceKind.QUALCOMM, familyOf({ false }, { false }, { UnisocSource.likely(true, null, "ums9230") }))
    }

    @Test
    fun onlyAUnisocRuleOutMovesOnToTheNextFamily() {
        assertEquals(AfterRootFailure.OTHER_FAMILY, afterRootFailure(SourceKind.UNISOC, true, RootFailure.Reason.NO_HELPER))
        // No helper on a phone whose family stands: Android's readings.
        assertEquals(AfterRootFailure.GIVE_UP, afterRootFailure(SourceKind.QUALCOMM, false, RootFailure.Reason.NO_HELPER))
        assertEquals(AfterRootFailure.GIVE_UP, afterRootFailure(SourceKind.UNISOC, false, RootFailure.Reason.NO_HELPER))
        assertEquals(AfterRootFailure.GIVE_UP, afterRootFailure(SourceKind.SHANNON, false, RootFailure.Reason.NO_HELPER))
        assertEquals(AfterRootFailure.GIVE_UP, afterRootFailure(SourceKind.UNISOC, false, RootFailure.Reason.NO_ROOT))
        // A rule-out earlier in the run does not make another family's failure a move.
        assertEquals(AfterRootFailure.GIVE_UP, afterRootFailure(SourceKind.QUALCOMM, true, RootFailure.Reason.NO_HELPER))
        assertEquals(AfterRootFailure.RETRY, afterRootFailure(SourceKind.QUALCOMM, false, RootFailure.Reason.LOST))
        assertEquals(AfterRootFailure.RETRY, afterRootFailure(SourceKind.UNISOC, false, RootFailure.Reason.BUSY))
        assertEquals(AfterRootFailure.RETRY, afterRootFailure(SourceKind.SHANNON, false, RootFailure.Reason.SILENT))
    }

    @Test
    fun aRootedUnisocPhoneForcesThroughRootsShell() {
        assertEquals(true, rootShellForcing(false, false) { SourceKind.UNISOC })
        // Without root: Shizuku's shell.
        assertEquals(false, rootShellForcing(false, true) { SourceKind.UNISOC })
        // Other rooted families: their own root path.
        assertEquals(false, rootShellForcing(false, false) { SourceKind.QUALCOMM })
        assertEquals(false, rootShellForcing(false, false) { SourceKind.MEDIATEK })
        // A Shannon phone without the menu, whatever else holds; the family is not asked.
        assertEquals(true, rootShellForcing(true, true) { error("asked") })
        assertEquals(true, rootShellForcing(true, false) { error("asked") })
    }

    /** [forcesByRoot] on a phone that gave root, unless said otherwise. */
    private fun byRoot(source: SourceKind?, problem: RootFailure.Reason? = null, granted: Boolean = true, without: Boolean = false, held: Boolean = false) =
        forcesByRoot(source, without, held, granted, problem)

    @Test
    fun aLostHelperLeavesForcingWithRoot() {
        // Android's readings stand in while the helper is away, as after a modem restart; Shizuku's too.
        for (away in listOf(RootFailure.Reason.LOST, RootFailure.Reason.BUSY, RootFailure.Reason.SILENT)) {
            assertEquals(true, byRoot(SourceKind.ANDROID, away))
            assertEquals(true, byRoot(SourceKind.SHIZUKU, away))
            assertEquals(true, byRoot(null, away))
            assertEquals(false, byRoot(SourceKind.ANDROID, away, granted = false))
        }
    }

    @Test
    fun forcingWithoutRootGoesThroughShizuku() {
        for (why in listOf(RootFailure.Reason.NO_ROOT, RootFailure.Reason.NO_HELPER)) {
            assertEquals(false, byRoot(SourceKind.ANDROID, why))
            assertEquals(false, byRoot(null, why))
        }
        assertEquals(false, byRoot(SourceKind.SHIZUKU, granted = false))
        assertEquals(false, byRoot(null, granted = false))
        // A MediaTek modem read from its logger's files through Shizuku.
        assertEquals(false, byRoot(SourceKind.MEDIATEK, granted = false, without = true))
    }

    @Test
    fun forcingWithRootBySourceAndBeforeTheFirstReading() {
        for (source in listOf(SourceKind.QUALCOMM, SourceKind.SHANNON, SourceKind.MEDIATEK, SourceKind.UNISOC)) assertEquals(true, byRoot(source))
        assertEquals(true, byRoot(null))
        // A Pixel's MediaTek modem: read without root, locked with it.
        assertEquals(true, byRoot(SourceKind.ANDROID, RootFailure.Reason.NO_HELPER, held = true))
    }

    @Test
    fun androidsReadingsStandInUntilTheModemIsUp() = runBlocking {
        val starts = MutableStateFlow(4)
        val seen = mutableListOf<Int>()
        // Endless, as Android's are: only the modem's start ends them.
        val android = flow { var n = 0; while (true) { emit(n++); delay(5) } }
        withTimeout(5_000) {
            android.untilPast(starts, 4).collect {
                seen += it
                if (it == 3) starts.value = 5
            }
        }
        assertEquals(listOf(0, 1, 2, 3), seen.take(4))
    }

    @Test
    fun aModemUpDuringTheVainTryIsNotWaitedFor() = runBlocking {
        val read = withTimeout(5_000) { flow<Int> { error("read") }.untilPast(MutableStateFlow(5), 4).toList() }
        assertEquals(emptyList<Int>(), read)
    }
}
