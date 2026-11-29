package se.gendut.klipp.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.math.hypot

class FlowBlurTest {
    @get:Rule val tmp = TemporaryFolder()

    /** A buffer-oriented grid response as nativeFlowFrame gives it: [gw, gh, dx, dy, …] in work px. */
    private fun grid(gw: Int, gh: Int, f: (Int, Int) -> Pair<Float, Float>): FloatArray {
        val v = FloatArray(2 + gw * gh * 2)
        v[0] = gw.toFloat(); v[1] = gh.toFloat()
        for (j in 0 until gh) for (i in 0 until gw) { val (x, y) = f(i, j); v[2 + (j * gw + i) * 2] = x; v[3 + (j * gw + i) * 2] = y }
        return v
    }

    @Test
    fun aFlowFileReadsBackAsWritten() {
        val file = tmp.newFile("a.kflw")
        val w = MotionFlow.Writer(file, 0)
        for (k in 0 until 5) w.add(k / 30.0, grid(12, 7) { i, j -> (i + k).toFloat() to -j.toFloat() }, 48, 28)
        assertTrue(w.close())
        val f = MotionFlow.Field(file)
        assertEquals(12, f.gw); assertEquals(7, f.gh)
        assertEquals(5, f.times.size)
        assertEquals(1 / 30.0, f.dt, 1e-9)
        assertEquals(3, f.nearest(3.1 / 30))
        val fr = f.frame(3)
        // cell (5, 2): (5 + 3) / 48 across, −2 / 28 down – kept to a quarter pixel at 1920
        assertEquals(8f / 48, fr[(2 * 12 + 5) * 2], 2e-4f)
        assertEquals(-2f / 28, fr[(2 * 12 + 5) * 2 + 1], 2e-4f)
        f.close()
    }

    @Test
    fun aPortraitClipStoredSidewaysIsTurnedUpright() {
        // stored turned 90°: the buffer is 4 × 2 cells; upright it is 2 wide, 4 high
        val file = tmp.newFile("b.kflw")
        val w = MotionFlow.Writer(file, 90)
        // motion to the buffer's right (+u) is, upright, motion down
        w.add(0.0, grid(4, 2) { i, _ -> if (i == 0) 8f to 0f else 0f to 0f }, 40, 20)
        assertTrue(w.close())
        val f = MotionFlow.Field(file)
        assertEquals(2, f.gw); assertEquals(4, f.gh)
        val fr = f.frame(0)
        // buffer column 0 is the upright picture's top row
        for (i in 0 until 2) {
            assertEquals(0f, fr[(0 * 2 + i) * 2], 1e-4f)
            assertEquals(8f / 40, fr[(0 * 2 + i) * 2 + 1], 2e-4f)
        }
        assertEquals(0f, fr[(3 * 2 + 0) * 2 + 1], 1e-4f)
    }

    @Test
    fun aPanBlursEverywhereByTheShutter() {
        val gw = 30; val gh = 17
        // the whole picture moves 1 % of its width per source frame
        val flow = FloatArray(gw * gh * 2) { if (it % 2 == 0) 0.01f else 0f }
        // 180° at the source's own rate: half a frame's motion
        val o = FlowBlurField.compute(flow, gw, gh, 1920f, 1080f, null, null, FlowBlurField.scale(180f, 1.0, 1 / 30.0, 1 / 30.0))
        assertEquals(9.6f, o.cells[0], 1e-3f)
        assertEquals(0f, o.cells[1], 1e-6f)
        // all of it moves with the dominant motion: nothing is in front
        assertEquals(0f, o.cells[2], 1e-4f)
        assertEquals(9.6f, o.longest, 1e-3f)
        assertEquals(9.6f, o.tiles[0], 1e-3f)
    }

    @Test
    fun aMovingThingIsNearerThanTheStillWorld() {
        val gw = 30; val gh = 17
        val flow = FloatArray(gw * gh * 2)
        // a small thing in the middle moves; the rest stands
        for (j in 7..9) for (i in 13..16) flow[(j * gw + i) * 2] = 0.02f
        val o = FlowBlurField.compute(flow, gw, gh, 1920f, 1080f, null, null, 0.5f)
        val mid = (8 * gw + 14) * 4
        assertEquals(19.2f, o.cells[mid], 1e-3f)
        assertTrue("moving is nearer", o.cells[mid + 2] < -10f)
        assertEquals(0f, o.cells[2], 1e-4f)
        // the tiles around it reach for its streak; far tiles do not
        val side = kotlin.math.ceil(FlowBlurField.MAX * 0.5f * gw).toInt()
        val tile = (8 / side) * o.tw + 14 / side
        assertEquals(19.2f, hypot(o.tiles[tile * 2], o.tiles[tile * 2 + 1]), 1e-3f)
        assertEquals(0f, o.tiles[0], 1e-6f)
    }

    @Test
    fun stabilizationTakesAwayTheMotionItCancels() {
        val gw = 30; val gh = 17
        // the camera shakes right by 1 % a frame; the stabilization moves the picture back by as much
        val flow = FloatArray(gw * gh * 2) { if (it % 2 == 0) 0.01f else 0f }
        val t0 = Affine(1f, 0f, 0f, 1f, 0f, 0f)
        val t1 = Affine(1f, 0f, 0f, 1f, -19.2f, 0f)
        val o = FlowBlurField.compute(flow, gw, gh, 1920f, 1080f, t0, t1, 1f)
        assertEquals(0f, o.longest, 1e-2f)
    }

    @Test
    fun aWhipPanIsCapped() {
        val flow = FloatArray(10 * 6 * 2) { if (it % 2 == 0) 0.5f else 0f }
        val o = FlowBlurField.compute(flow, 10, 6, 1000f, 600f, null, null, 1f)
        assertEquals(FlowBlurField.MAX * 1000f, o.longest, 1e-2f)
    }

    @Test
    fun theShutterFollowsSpeedAndRates() {
        assertEquals(0.5f, FlowBlurField.scale(180f, 1.0, 1 / 30.0, 1 / 30.0), 1e-6f)
        // twice as fast: twice the motion per output frame
        assertEquals(1f, FlowBlurField.scale(180f, 2.0, 1 / 30.0, 1 / 30.0), 1e-6f)
        // 60 fps footage in a 30 fps film: an output frame spans two source frames
        assertEquals(1f, FlowBlurField.scale(180f, 1.0, 1 / 30.0, 1 / 60.0), 1e-6f)
        assertEquals(0.5f, FlowBlurField.scale(180f, -1.0, 1 / 30.0, 1 / 30.0), 1e-6f)
    }
}
