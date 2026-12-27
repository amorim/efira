package com.efira.app.modem.shizuku

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class CellPushTest {
    private var now = 100_000L
    private var chosen = 250L
    private val left = ArrayList<Boolean>()
    private val said = ArrayList<String>()

    private inner class Phone : CellPush.Port {
        override var allowed = true
        override var screenOn = true
        var only: Set<Int>? = null
        val told = ArrayList<Pair<Int, Int>>()
        var watched = 0
        override fun reachable(present: Set<Int>) = only?.intersect(present) ?: present
        override fun tell(subscriptionId: Int, ms: Int) {
            if (!allowed) throw IOException("Shizuku is gone")
            told += subscriptionId to ms
        }

        override fun watch(subscriptionIds: Set<Int>): CellPush.Watch {
            watched++
            return CellPush.Watch { left += it }
        }
    }

    private val phone = Phone()
    private var shown = true
    private val push = CellPush({ chosen }, phone, { now }, { said += it }, { shown })

    /** Readings every [step] ms for [ms], with the newest list of each SIM as [stamps] has it. */
    private fun run(ms: Long, step: Long = 250, stamps: (Long) -> Map<Int, Long?>) {
        val until = now + ms
        while (now < until) {
            push.read(stamps(now))
            now += step
        }
    }

    private fun every(gap: Long, vararg sims: Int): (Long) -> Map<Int, Long?> = { at -> sims.associateWith { at / gap * gap } }

    @Test
    fun `a modem that keeps to the interval is told once`() {
        run(20_000, stamps = every(250, 1, 2))
        assertEquals(setOf(1, 2), push.answers.value)
        assertEquals(250L, push.interval)
        assertEquals(listOf(1 to 250, 2 to 250), phone.told)
        assertEquals(1, said.size)
    }

    @Test
    fun `while the cells are not shown the modem is told to stop and nothing more`() {
        run(5_000, stamps = every(250, 1))
        shown = false
        run(5_000, stamps = every(250, 1))
        assertEquals(listOf(1 to 250, 1 to CellPush.STOP), phone.told)
        assertTrue(push.answers.value.isEmpty())
        assertNull(push.interval)
        shown = true
        run(5_000, stamps = every(250, 1))
        assertEquals(1 to 250, phone.told.last())
        assertEquals(setOf(1), push.answers.value)
    }

    @Test
    fun `lists no closer than Android asks prove nothing, and the modem is left alone`() {
        run(12_000, stamps = every(2_000, 1))
        assertTrue(push.answers.value.isEmpty())
        assertNull(push.interval)
        assertEquals(1 to CellPush.STOP, phone.told.last())
        assertEquals(listOf(true), left)
        // Not tried again at each reading, but later.
        val before = phone.told.size
        run(60_000, stamps = every(2_000, 1))
        assertEquals(before, phone.told.size)
        run(600_000, stamps = every(2_000, 1))
        assertTrue(phone.told.size > before)
        assertEquals(1, said.size)
    }

    @Test
    fun `a modem gone silent is told again`() {
        run(5_000, stamps = every(250, 1))
        val last = now
        run(2_000) { mapOf(1 to last) }
        assertEquals(setOf(1), push.answers.value)
        assertTrue(phone.told.size in 4..6)
        assertTrue(phone.told.all { it == 1 to 250 })
    }

    @Test
    fun `one silent SIM is told beside another that sends`() {
        run(5_000) { mapOf(1 to it / 250 * 250, 2 to 1_000L) }
        assertEquals(1, phone.told.count { it.first == 1 })
        assertTrue(phone.told.count { it.first == 2 } > 5)
    }

    @Test
    fun `taken back with the screen off, told again with it on`() {
        run(5_000, stamps = every(250, 1))
        phone.screenOn = false
        run(3_000, stamps = every(2_000, 1))
        assertEquals(listOf(1 to 250, 1 to CellPush.STOP), phone.told)
        assertEquals(listOf(true), left)
        assertNull(push.interval)
        assertEquals(setOf(1), push.answers.value)
        phone.screenOn = true
        run(1_000, stamps = every(250, 1))
        assertEquals(1 to 250, phone.told.last())
        assertEquals(2, phone.watched)
    }

    @Test
    fun `with Shizuku gone the watch takes it back`() {
        run(5_000, stamps = every(250, 1))
        phone.allowed = false
        run(500, stamps = every(2_000, 1))
        assertEquals(listOf(false), left)
        assertTrue(push.answers.value.isEmpty())
        assertNull(push.interval)
    }

    @Test
    fun `the end of the readings takes it back`() {
        run(5_000, stamps = every(250, 1, 2))
        push.release()
        push.release()
        assertEquals(listOf(1 to CellPush.STOP, 2 to CellPush.STOP), phone.told.takeLast(2))
        assertEquals(listOf(true), left)
        assertEquals(setOf(1, 2), push.answers.value)
    }

    @Test
    fun `another interval is told at once`() {
        run(5_000, stamps = every(250, 1))
        chosen = 1_000
        push.read(mapOf(1 to now))
        assertEquals(1 to 1_000, phone.told.last())
        assertEquals(1_000L, push.interval)
    }

    @Test
    fun `other SIMs are told anew`() {
        run(3_000, stamps = every(250, 1))
        run(3_000, stamps = every(250, 1, 2))
        assertEquals(listOf(1 to 250, 1 to CellPush.STOP, 1 to 250, 2 to 250), phone.told)
        phone.only = setOf(2)
        run(500, stamps = every(250, 1, 2))
        assertEquals(2 to 250, phone.told.last())
    }

    @Test
    fun `only the SIMs that are sent faster count`() {
        run(5_000) { mapOf(1 to it / 250 * 250, 2 to it / 2_000 * 2_000) }
        assertEquals(setOf(1), push.answers.value)
        // Another default SIM on a phone that is told of that one only.
        phone.only = setOf(2)
        run(250, stamps = every(2_000, 1, 2))
        assertTrue(push.answers.value.isEmpty())
        run(3_000, stamps = every(250, 1, 2))
        assertEquals(setOf(2), push.answers.value)
    }

    @Test
    fun `no SIM to tell is no refusal`() {
        phone.only = emptySet()
        run(15_000, stamps = every(2_000, 1))
        assertEquals(0, phone.watched)
        phone.only = null
        run(3_000, stamps = every(250, 1))
        assertEquals(setOf(1), push.answers.value)
    }

    @Test
    fun `no service says nothing of the modem`() {
        run(60_000) { mapOf(1 to null) }
        assertEquals(250L, push.interval)
        run(3_000, stamps = every(250, 1))
        assertEquals(setOf(1), push.answers.value)
    }

    @Test
    fun `a modem that stopped answering is given up`() {
        run(5_000, stamps = every(250, 1))
        run(65_000, stamps = every(2_000, 1))
        assertTrue(push.answers.value.isEmpty())
        assertEquals(1 to CellPush.STOP, phone.told.last())
    }
}
