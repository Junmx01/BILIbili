package io.github.sodarx.biliplay.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LanesTest {
    private fun song(n: Int, seconds: Long) =
        Track(n.toLong(), "BV%010d".format(n), "synthetic $n", "up", "", seconds)

    private val a = song(1, 215)
    private val mix = song(2, 3 * 3600)
    private val b = song(3, 360)
    private val live = song(4, 361)
    private val unknown = song(5, 0)
    private val list = listOf(a, mix, b, live, unknown)

    @Test
    fun sixMinutesIsTheBoundary() {
        assertFalse(Lanes.isLong(b))
        assertTrue(Lanes.isLong(live))
        assertFalse(Lanes.isLong(unknown))
        assertEquals(listOf(a, b, unknown), Lanes.singles(list))
        assertEquals(listOf(mix, live), Lanes.mixes(list))
    }

    @Test
    fun startingFromASingleQueuesOnlySingles() {
        val queue = Lanes.queueFor(b, list)
        assertEquals(listOf(a, b, unknown), queue)
        assertTrue(queue.none { it.duration > 6 * 60 })
    }

    @Test
    fun startingFromAMixQueuesOnlyMixes() {
        assertEquals(listOf(mix, live), Lanes.queueFor(mix, list))
    }

    @Test
    fun theChosenSongIsAlwaysInTheQueue() {
        assertEquals(listOf(a), Lanes.queueFor(a, emptyList()))
        // Picked from a list it is not part of: it leads, and the other lane stays out.
        assertEquals(listOf(mix), Lanes.queueFor(mix, listOf(a)))
    }
}
