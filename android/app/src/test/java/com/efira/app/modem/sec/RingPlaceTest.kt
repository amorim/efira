package com.efira.app.modem.sec

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** The place in the Shannon helper's ring over connections and helpers. */
class RingPlaceTest {
    /** A helper process with [count] messages kept so far, the last 1024 in its ring. */
    private class Helper(val pid: Int, var count: Long) {
        fun answer(since: Long): JSONObject {
            val first = maxOf(since + 1, count - 1023, 1)
            return JSONObject().put("ok", true).put("msgs", JSONArray((first..count).map { JSONObject().put("n", it) })).put("pid", pid).put("last", count)
        }
    }

    private fun JSONObject.numbers() = getJSONArray("msgs").let { all -> (0 until all.length()).map { all.getJSONObject(it).getLong("n") } }

    @Test
    fun theSameHelperGoesOnWhereItWas() {
        val place = RingPlace()
        val helper = Helper(100, 9_822)
        assertEquals(8_799L..9_822L, place.next(helper::answer).numbers().let { it.first()..it.last() })
        assertEquals(emptyList<Long>(), place.next(helper::answer).numbers())
        helper.count += 2
        assertEquals(listOf(9_823L, 9_824L), place.next(helper::answer).numbers())
    }

    @Test
    fun anotherHelperIsReadFromItsBeginning() {
        // Behind the old place, and past it at once by what the modem had kept.
        for (count in listOf(5L, 12_000L)) {
            val place = RingPlace()
            place.next(Helper(100, 11_500)::answer)
            val asked = ArrayList<Long>()
            val next = Helper(200, count)
            val told = place.next { since -> asked += since; next.answer(since) }.numbers()
            assertEquals(listOf(11_500L, 0L), asked)
            assertEquals(maxOf(1, count - 1023)..count, told.first()..told.last())
            assertEquals(emptyList<Long>(), place.next(next::answer).numbers())
        }
    }

    @Test
    fun aRefusalMovesNothing() {
        val place = RingPlace()
        val helper = Helper(100, 7)
        place.next(helper::answer)
        place.next { JSONObject().put("ok", false) }
        helper.count++
        assertEquals(listOf(8L), place.next(helper::answer).numbers())
    }
}
