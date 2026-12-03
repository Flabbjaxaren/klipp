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

    @Test fun aPictureAlreadyOutPastTheEdgeFollowsTheFingerAtOnce() {
        // 16:9 picture at 200 % in a 1920×1080 frame: it may go 960 px sideways, 540 px up and down
        val l = EdgeStop.limits(1920, 1080, 200f, 0f, 1920f, 1080f)
        val slack = 100f
        // placed 300 px past the right-hand stop (by a slider): the drag starts where the picture is …
        val x0 = 960f + 960f + 300f; val y0 = 540f
        val (rx, ry) = EdgeStop.start(x0, y0, 0f, 1920f, 1080f, l, slack)
        val shown = EdgeStop.hold(rx, ry, 0f, 1920f, 1080f, l, slack)
        assertEquals(x0, shown.x, 0.01f); assertEquals(y0, shown.y, 0.01f)
        // … and follows the finger from the first pixel (it jumped back the slack's length)
        val moved = EdgeStop.hold(rx - 50f, ry, 0f, 1920f, 1080f, l, slack)
        assertEquals(x0 - 50f, moved.x, 0.01f)
        // inside the stops, or at one: the start is the picture's own position
        assertEquals(1000f to 500f, EdgeStop.start(1000f, 500f, 0f, 1920f, 1080f, l, slack))
        assertEquals(1920f to 540f, EdgeStop.start(1920f, 540f, 0f, 1920f, 1080f, l, slack))
        // a turned picture: along its own axes
        val t = EdgeStop.limits(1920, 1080, 300f, 30f, 1920f, 1080f)
        val (tx, ty) = EdgeStop.start(4200f, 2400f, 30f, 1920f, 1080f, t, slack)
        val back = EdgeStop.hold(tx, ty, 30f, 1920f, 1080f, t, slack)
        assertEquals(4200f, back.x, 0.05f); assertEquals(2400f, back.y, 0.05f)
    }
}
