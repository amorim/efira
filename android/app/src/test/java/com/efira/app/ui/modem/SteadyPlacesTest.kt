package com.efira.app.ui.modem

import org.junit.Assert.assertEquals
import org.junit.Test

class SteadyPlacesTest {
    private fun List<SteadyPlaces.Place<String, Int>>.text() = joinToString(" ") { it.key + (it.value ?: "–") }

    @Test
    fun anItemKeepsItsPlaceAsLevelsMove() {
        val places = SteadyPlaces<String, Int>()
        assertEquals("a1 b2 c3", places.update(listOf("a" to 1, "b" to 2, "c" to 3)).text())
        // The strongest now: sorted elsewhere, shown where it was.
        assertEquals("a4 b5 c6", places.update(listOf("c" to 6, "b" to 5, "a" to 4)).text())
    }

    @Test
    fun aSilentItemStaysAndANewOneGoesToTheEnd() {
        val places = SteadyPlaces<String, Int>()
        places.update(listOf("a" to 1, "b" to 2))
        assertEquals("a– b2 c3", places.update(listOf("c" to 3, "b" to 2)).text())
        assertEquals("a– b– c–", places.update(emptyList()).text())
        assertEquals("a7 b– c–", places.update(listOf("a" to 7)).text())
    }

    @Test
    fun aFullListGivesTheLongestSilentPlaceAway() {
        val places = SteadyPlaces<String, Int>(most = 3)
        // More at once than fit: the first ones.
        assertEquals("a1 b1 c1", places.update(listOf("a" to 1, "b" to 1, "c" to 1, "d" to 1)).text())
        // All heard: a new one is left out.
        assertEquals("a2 b2 c2", places.update(listOf("e" to 2, "a" to 2, "b" to 2, "c" to 2)).text())
        places.update(listOf("b" to 3, "c" to 3))
        places.update(listOf("c" to 4))
        assertEquals("e5 b– c5", places.update(listOf("c" to 5, "e" to 5)).text())
        // The one that lost its place comes back as a new one.
        assertEquals("e6 a6 c–", places.update(listOf("a" to 6, "e" to 6)).text())
    }

    @Test
    fun theFirstOfTwoAlikeCounts() {
        assertEquals("a1 b3", SteadyPlaces<String, Int>().update(listOf("a" to 1, "a" to 2, "b" to 3)).text())
    }
}
