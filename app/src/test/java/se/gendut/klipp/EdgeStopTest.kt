package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EdgeStopTest {
    private val w = 1920f; private val h = 1080f

    @Test fun aScaledUpPictureStopsAtTheEdgeThenLetsGoWithoutAJump() {
        val l = EdgeStop.limits(1920, 1080, 150f, 0f, w, h)
        assertEquals(480f, l.u!!, 0.01f); assertEquals(270f, l.v!!, 0.01f)
        val inside = EdgeStop.hold(960f + 300f, 540f, 0f, w, h, l, 40f)
        assertEquals(1260f, inside.x, 0.01f); assertFalse(inside.held)
        val held = EdgeStop.hold(960f + 500f, 540f, 0f, w, h, l, 40f)
        assertEquals(1440f, held.x, 0.01f); assertTrue(held.held)
        // past the slack it follows the finger, the slack behind
        val free = EdgeStop.hold(960f + 560f, 540f, 0f, w, h, l, 40f)
        assertEquals(1480f, free.x, 0.01f); assertFalse(free.held)
        assertEquals(1440f, EdgeStop.hold(960f + 520f, 540f, 0f, w, h, l, 40f).x, 0.01f)
    }

    @Test fun aPictureSmallerThanTheFrameMovesFreelyOnThatAxis() {
        // a 16:9 picture fitted into a 2.39 frame: narrower than the frame, as high as it
        val l = EdgeStop.limits(1920, 1080, 100f, 0f, 1920f, 804f)
        assertNull(l.u); assertEquals(0f, l.v!!, 0.01f)
        val m = EdgeStop.hold(960f + 300f, 402f + 20f, 0f, 1920f, 804f, l, 40f)
        assertEquals(1260f, m.x, 0.01f); assertEquals(402f, m.y, 0.01f); assertTrue(m.held)
        // with Fill (as wide as the frame) it stays centred across and moves up and down to its edges
        val fill = EdgeStop.limits(1920, 1080, 100f * 1920f / (1920f * 804f / 1080f), 0f, 1920f, 804f)
        assertEquals(0f, fill.u!!, 0.5f); assertEquals(138f, fill.v!!, 0.5f)
    }

    @Test fun aTurnedPictureStopsAlongItsOwnAxes() {
        // turned a quarter: the picture's short side lies across the screen
        val l = EdgeStop.limits(1920, 1080, 300f, 90f, w, h)
        assertEquals(2340f, l.u!!, 0.5f); assertEquals(660f, l.v!!, 0.5f)
        val m = EdgeStop.hold(960f + 680f, 540f, 90f, w, h, l, 40f)
        assertEquals(960f + 660f, m.x, 0.5f); assertEquals(540f, m.y, 0.5f); assertTrue(m.held)
        // a slight turn at 100 % leaves black corners anyway: nothing to stop
        val tilt = EdgeStop.limits(1920, 1080, 100f, 10f, w, h)
        assertNull(tilt.u); assertNull(tilt.v)
        // turned 10° and scaled up enough to cover: the stop holds the corner inside
        val big = EdgeStop.limits(1920, 1080, 140f, 10f, w, h)
        val far = EdgeStop.hold(960f + 2000f, 540f + 900f, 10f, w, h, big, 1e6f)
        val corner = cornerInside(far.x, far.y, 1920f * 1.4f, 1080f * 1.4f, 10f)
        assertTrue(corner)
    }

    /** Every corner of the frame lies inside the turned picture centred at [cx], [cy]. */
    private fun cornerInside(cx: Float, cy: Float, pw: Float, ph: Float, deg: Float): Boolean {
        val a = Math.toRadians(deg.toDouble()); val c = Math.cos(a); val s = Math.sin(a)
        return listOf(0f to 0f, w to 0f, 0f to h, w to h).all { (fx, fy) ->
            val dx = fx - cx; val dy = fy - cy
            val u = dx * c + dy * s; val v = -dx * s + dy * c
            kotlin.math.abs(u) <= pw / 2 + 0.5 && kotlin.math.abs(v) <= ph / 2 + 0.5
        }
    }
}
