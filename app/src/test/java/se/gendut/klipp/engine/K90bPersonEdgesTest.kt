package se.gendut.klipp.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class K90bPersonEdgesTest {
    private val box = PersonBox(0.25f, 0.125f, 0.75f, 0.875f)
    private val moved = PersonBox(0.5f, 0.125f, 1f, 0.875f)
    private val d = 1f / 256f

    @Test
    fun tapsAroundAllFourEdges() {
        assertTrue(box.contains(box.l + d, 0.5f))
        assertFalse(box.contains(box.l - d, 0.5f))
        assertTrue(box.contains(box.r - d, 0.5f))
        assertFalse(box.contains(box.r + d, 0.5f))
        assertTrue(box.contains(0.5f, box.t + d))
        assertFalse(box.contains(0.5f, box.t - d))
        assertTrue(box.contains(0.5f, box.b - d))
        assertFalse(box.contains(0.5f, box.b + d))
    }

    @Test
    fun quarterSecondLimitsAndEmptyTrack() {
        val track = listOf(1.0 to box)
        assertNull(PersonFollow.at(emptyList(), 1.0))
        assertEquals(box, PersonFollow.at(track, 1.0))
        assertEquals(box, PersonFollow.at(track, 0.765625))
        assertNull(PersonFollow.at(track, 0.75))
        assertEquals(box, PersonFollow.at(track, 1.234375))
        assertNull(PersonFollow.at(track, 1.25))
    }

    @Test
    fun oneSecondGapLimit() {
        val half = PersonBox(0.375f, 0.125f, 0.875f, 0.875f)
        assertEquals(half, PersonFollow.at(listOf(1.0 to box, 2.0 to moved), 1.5))
        assertNull(PersonFollow.at(listOf(1.0 to box, 2.015625 to moved), 1.5))
    }

    @Test
    fun extremelyNarrowTallBoxIsFiltered() {
        val narrow = PersonBox(0.5f, 0.125f, 0.515625f, 0.875f)
        val wideEnough = PersonBox(0.25f, 0.125f, 0.28125f, 0.875f)
        assertEquals(listOf(wideEnough), PersonFollow.shown(listOf(narrow, wideEnough)))
    }
}
