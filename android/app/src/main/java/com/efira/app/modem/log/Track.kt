package com.efira.app.modem.log

/** A step-wise value that holds from [at] on. */
class Timed<T>(val at: Long, val value: T)

/**
 * An append-only list in time order, searched by bisection. [upTo] and [all] return views that stay valid as it grows:
 * items below their size never change, and growth allocates a new array. One writer (under the session's lock), any
 * number of readers.
 *
 * Items are expected in time order; one that arrives slightly early (modem clock vs. phone clock) is keyed by the
 * latest time before it, so a search never misses an item already in the list. [insert] is for lists of several sources,
 * some of which tell seconds late.
 */
internal class Track<T>(private val atOf: (T) -> Long) {
    @Volatile
    private var items: Array<Any?> = arrayOfNulls(16)

    @Volatile
    private var keys = LongArray(16)

    @Volatile
    var size = 0
        private set

    fun add(item: T) {
        val count = size
        if (count == items.size) {
            items = items.copyOf(count * 2)
            keys = keys.copyOf(count * 2)
        }
        items[count] = item
        keys[count] = if (count == 0) atOf(item) else maxOf(atOf(item), keys[count - 1])
        size = count + 1
    }

    /** Adds [item] among the others by its time: one that is told late. Lists given out before stay as they are. */
    fun insert(item: T) {
        val at = atOf(item)
        val place = count(at)
        val count = size
        if (place == count) return add(item)
        val room = if (count == items.size) count * 2 else items.size
        val placed = arrayOfNulls<Any?>(room)
        val placedKeys = LongArray(room)
        items.copyInto(placed, 0, 0, place)
        keys.copyInto(placedKeys, 0, 0, place)
        placed[place] = item
        placedKeys[place] = at
        items.copyInto(placed, place + 1, place, count)
        keys.copyInto(placedKeys, place + 1, place, count)
        items = placed
        keys = placedKeys
        size = count + 1
    }

    /** How many items came at or before [at]. */
    fun count(at: Long): Int {
        val known = size
        val sorted = keys
        var low = 0
        var high = known
        while (low < high) {
            val middle = (low + high) ushr 1
            if (sorted[middle] <= at) low = middle + 1 else high = middle
        }
        return low
    }

    fun upTo(at: Long): List<T> = View(items, count(at))

    fun all(): List<T> = View(items, size)

    /** The last item at or before [at]; null before the first. */
    fun last(at: Long): T? = count(at).takeIf { it > 0 }?.let { get(it - 1) }

    @Suppress("UNCHECKED_CAST")
    operator fun get(index: Int): T = items[index] as T

    /** The search key of item [index]. */
    fun keyAt(index: Int): Long = keys[index]

    private class View<T>(private val items: Array<Any?>, override val size: Int) : AbstractList<T>(), RandomAccess {
        @Suppress("UNCHECKED_CAST")
        override fun get(index: Int): T {
            if (index !in 0 until size) throw IndexOutOfBoundsException("$index of $size")
            return items[index] as T
        }
    }
}
