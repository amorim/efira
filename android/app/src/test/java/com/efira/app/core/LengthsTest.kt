package com.efira.app.core

import com.efira.app.R
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class LengthsTest {
    @Test
    fun feetThenMiles() {
        val before = Locale.getDefault()
        Locale.setDefault(Locale.US)
        try {
            assertEquals(R.string.length_ft to "328", Lengths.imperialWay(100.0))
            assertEquals(R.string.length_ft to "999", Lengths.imperialWay(304.6))
            assertEquals(R.string.length_mi to "0.19", Lengths.imperialWay(305.0))
            assertEquals(listOf("0.75", "1.0", "1.2", "99.9", "100"), listOf(1_207.0, 1_605.0, 1_931.0, 160_774.0, 161_000.0).map { Lengths.imperialWay(it).second })
        } finally {
            Locale.setDefault(before)
        }
    }
}
