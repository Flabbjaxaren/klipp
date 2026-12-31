package se.gendut.klipp.engine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import kotlin.math.PI

class K90cFaceMotionTest {
    private fun face(x: Double, size: Double = 20.0) =
        FaceFollow.Obs(x, 500.0, size, 0.0, FloatArray(10))

    private fun follower() = FaceFollow.Follower(1000, 1000, 500.0, 500.0, 50.0)

    @Test fun choosesNearestAndKeepsItAmongSeveralTracks() {
        val follower = follower()
        val far = face(900.0)
        val other = face(532.0)
        val wanted = face(520.0)
        val third = face(470.0)
        assertNull(follower.step(listOf(far)))
        assertSame(wanted, follower.step(listOf(other, wanted, third, far)))
        repeat(2) {
            assertSame(wanted, follower.step(listOf(third, far, wanted, other)))
        }
    }

    @Test fun sizeGateRejectsFaceAtSamePosition() {
        val follower = follower()
        val first = face(500.0)
        assertSame(first, follower.step(listOf(first)))
        assertNull(follower.step(listOf(face(500.0, 34.0))))
    }

    @Test fun unwrapHandlesBothDirections() {
        val up = FaceFollow.unwrap(doubleArrayOf(3.0, -3.0))
        val down = FaceFollow.unwrap(doubleArrayOf(-3.0, 3.0))
        assertArrayEquals(doubleArrayOf(3.0, 2 * PI - 3.0), up, 1e-9)
        assertArrayEquals(doubleArrayOf(-3.0, 3.0 - 2 * PI), down, 1e-9)
    }

    @Test fun emptyAndShortSeries() {
        val none = doubleArrayOf()
        assertEquals(0, FaceFollow.oneEuro(none, none, none, 1.0, 0.0).size)
        val state = FaceFollow.State(0.0, 1.0, 2.0, 3.0, 0.0)
        for (n in 0..2) {
            val series = List(n) { state }
            assertEquals(series, FaceFollow.smooth(series))
        }
    }
}
