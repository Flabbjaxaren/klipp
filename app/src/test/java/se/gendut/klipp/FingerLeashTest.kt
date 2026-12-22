package se.gendut.klipp

import androidx.compose.runtime.BroadcastFrameClock
import kotlin.math.abs
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Test 596: a held finger moves nothing, a lifted thumb leaves its place, a throw stops in good time. */
class FingerLeashTest {
    private fun leash() = FingerLeash(5f, 16f).apply { start(100f, 0) }

    @Test fun aHeldFingersWanderMovesNothing() {
        val l = leash()
        l.at(300f, 100)
        val held = l.at(300f, 250)
        for ((k, x) in listOf(302f, 298f, 304f, 297f, 299f, 296f, 300f).withIndex()) assertEquals(held, l.at(x, 200L + k * 40), 0f)
    }

    /** One pixel at a time: followed all the way, never by more than the finger's own step. */
    @Test fun aSlowDragIsFollowedWithoutJumps() {
        val l = leash()
        var last = 100f
        for (k in 1..200) {
            val at = l.at(100f + k, k * 30L)
            assertTrue(at - last in 0f..1.21f); last = at
        }
        assertEquals(295f, last, 0.01f)
    }

    /** Rest after rest the same way: the lag doesn't grow, and is taken back on the way. */
    @Test fun theLagDoesNotGrowWithEveryRest() {
        val l = leash()
        var x = 100f; var ms = 0L; var last = 100f
        repeat(12) {
            repeat(40) { x += 3f; ms += 16; val at = l.at(x, ms); assertTrue(at - last in 0f..3.7f); last = at }
            repeat(10) { ms += 50; last = l.at(x + (it % 3 - 1) * 2f, ms) }
        }
        assertTrue("${x - last}", x - last in 0f..15.1f)
    }

    /** A hair at a time, a rest after each: followed, never falling further behind than a few px. */
    @Test fun smallStepsWithRestsAreFollowed() {
        val l = leash()
        for (k in 1..30) { l.at(100f + k * 7f, k * 200L); l.at(100f + k * 7f, k * 200L + 100) }
        assertTrue("${l.lift(9000)}", l.lift(9000) > 310f - 15.1f)
    }

    @Test fun aLiftedThumbLeavesThePlaceItRestedOn() {
        val l = leash()
        val rest = l.at(300f, 100)
        l.at(306f, 600); l.at(312f, 616); l.at(314f, 632)
        assertEquals(rest, l.lift(640), 0f)
        assertTrue(l.resting(640))
        // a real move after a rest is one, however soon it is let go; so is one still going on
        val m = leash(); m.at(300f, 100); val far = m.at(360f, 600)
        assertEquals(far, m.lift(620), 0f); assertTrue(!m.resting(620))
        val n = leash(); n.at(300f, 100); n.at(306f, 600); val slow = n.at(312f, 660)
        assertEquals(slow, n.lift(760), 0f)
    }

    private fun run(v: Float, grid: Float = 0f): List<Float> = runBlocking {
        val clock = BroadcastFrameClock()
        val out = ArrayList<Float>()
        val job = launch(clock) { runOut(0f, v, 3.25f, grid) { out += it; true } }
        var t = 0L
        yield()
        while (job.isActive && t < 5_000_000_000L) { t += 8_333_333L; clock.sendFrame(t); yield() }
        out
    }

    @Test fun aThrowStopsInGoodTimeAndNeverTurnsBack() {
        for (v in listOf(500f, 1500f, 3000f, 8000f, -3000f)) {
            val p = run(v)
            assertTrue("$v: ${p.size} frames", p.size * 8.33 < 1000)
            for ((a, b) in p.zipWithNext()) assertTrue("$v", (b - a) * v >= -1e-2f)
            // as far as before, but for the last bit
            assertTrue("$v: ${p.last()}", abs(p.last()) > abs(v) / 5.88f * 0.85f - 40f)
        }
        // (a thumb lifted, not a throw)
        assertTrue(run(300f).isEmpty())
        // on a whole frame, 7 px each
        assertEquals(0f, run(2000f, 7f).last() % 7f, 0.01f)
        // … also 40 dp each (zoomed in), never back to the one it has passed
        for (v in listOf(700f, 1500f, 2500f, -1500f)) {
            val p = run(v, 130f)
            assertEquals(0f, Math.round(p.last()) % 130f, 0.01f)
            for ((a, b) in p.zipWithNext()) assertTrue("$v", (b - a) * v >= -1e-2f)
        }
    }
}
