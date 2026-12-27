package com.efira.app.ui.modem

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

/**
 * Places for a list that is picked from while its readings go on. An item keeps the place it first got, wherever its
 * level would sort it, and stays when it is no longer heard; a new one goes to the end. At [most] items a new one takes
 * the place of the one silent longest, and is left out while all are heard.
 */
internal class SteadyPlaces<K : Any, V : Any>(private val most: Int = Int.MAX_VALUE) {
    /** An item of the list; [value] is null while it is not heard. */
    data class Place<K, V>(val key: K, val value: V?)

    private val keys = ArrayList<K>()
    private val heardAt = HashMap<K, Long>()
    private var turn = 0L

    /** The list with the items heard [now], in the order they came the first time. */
    fun update(now: List<Pair<K, V>>): List<Place<K, V>> {
        turn++
        val values = LinkedHashMap<K, V>()
        for ((key, value) in now) values.putIfAbsent(key, value)
        for (key in values.keys) if (key in heardAt) heardAt[key] = turn
        for (key in values.keys) {
            if (key in heardAt) continue
            if (keys.size < most) {
                keys += key
            } else {
                val oldest = keys.filter { heardAt.getValue(it) < turn }.minByOrNull { heardAt.getValue(it) } ?: continue
                keys[keys.indexOf(oldest)] = key
                heardAt -= oldest
            }
            heardAt[key] = turn
        }
        return keys.map { Place(it, values[it]) }
    }
}

/** [SteadyPlaces] of what is heard [now], begun anew when one of [of] (the SIM, the technology) changes. */
@Composable
internal fun <K : Any, V : Any> steadyPlaces(now: List<Pair<K, V>>, vararg of: Any?, most: Int = Int.MAX_VALUE): List<SteadyPlaces.Place<K, V>> {
    val places = remember(*of) { SteadyPlaces<K, V>(most) }
    return remember(places, now) { places.update(now) }
}
