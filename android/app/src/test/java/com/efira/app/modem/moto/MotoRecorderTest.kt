package com.efira.app.modem.moto

import com.efira.app.modem.shizuku.SamsungSilentLog.State
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** What Motorola's log service is asked for on a Qualcomm phone, and what is said of the recorder. */
class MotoRecorderTest {
    @Test
    fun theServiceIsGivenAProfileAndItsLimits() {
        val asked = JSONObject(MotoRecorder.config("QC_default.cfg", 25, 4))
        assertEquals("qcom", asked.getString("type"))
        assertEquals("QC_default.cfg", asked.getString("mask"))
        assertEquals(25, asked.getInt("maxLogFileSize"))
        assertEquals(4, asked.getInt("numDiagLogFiles"))
    }

    @Test
    fun theServicesReasonIsSaidWhileNothingIsRead() {
        assertEquals(State.Failed("refused"), MotoLogSource.shown(State.Starting, "refused", byHand = false))
        assertEquals(State.Failed("refused"), MotoLogSource.shown(State.Failed("the phone's logger did not start"), "refused", byHand = false))
        for (state in listOf(State.Reading, State.NoShizuku, State.Off)) assertEquals(state, MotoLogSource.shown(state, "refused", byHand = false))
        assertEquals(State.Stopped, MotoLogSource.shown(State.Stopped, null, byHand = false))
    }

    @Test
    fun withoutTheServiceTheSwitchIsThePersons() {
        for (state in listOf(State.Starting, State.Stopped, State.Failed("the phone's logger did not start"))) assertEquals(State.ByHand, MotoLogSource.shown(state, null, byHand = true))
        for (state in listOf(State.Reading, State.NoShizuku, State.Off)) assertEquals(state, MotoLogSource.shown(state, null, byHand = true))
    }
}
