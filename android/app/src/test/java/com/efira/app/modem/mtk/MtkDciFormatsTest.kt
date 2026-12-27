package com.efira.app.modem.mtk

import com.efira.app.modem.qc.hexToBytes
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** DCI formats of a log without PDCCH records, out of "NL1 DCI Stats" (0x9028) of a Dimensity 8400: n3 + n78. */
class MtkDciFormatsTest {
    @Test
    fun formatsFromTheSecondsCount() {
        val records = listOf(PCELL, SCELL).mapNotNull { MtkNr.record(500, hexToBytes(it)) }
        val carriers = MtkDebug.nr(records, null)!!.getJSONArray("cc")
        assertEquals(2, carriers.length())
        assertEquals(JSONArray(PCELL_COUNTS).toString(), carriers.getJSONObject(0).getJSONArray("dci").toString())
        assertEquals(JSONArray(SCELL_COUNTS).toString(), carriers.getJSONObject(1).getJSONArray("dci").toString())
        // Nothing tells the aggregation levels then.
        assertFalse(carriers.getJSONObject(0).has("al"))
    }

    private companion object {
        const val PCELL = "11340000180a2890293e28900027e5a2a201d08705931b0000201b0800806a00c38491000abcb402563ac01602a0a00fe8030000"
        const val SCELL = "11340000180a2890293e2890c129e5a2a201d28705da43040000010c00e0c00042e48f003ba03503710261260042810c40060000"
        val PCELL_COUNTS = listOf(0, 217, 0, 852, 0, 0, 0, 0)
        val SCELL_COUNTS = listOf(0, 8, 0, 1543, 0, 0, 0, 0)
    }
}
