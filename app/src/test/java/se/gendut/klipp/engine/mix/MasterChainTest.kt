package se.gendut.klipp.engine.mix

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.reachWithLimiter
import kotlin.math.abs

/**
 * The whole mix's chain (the normalization's limiter, [MixPlan.master]): after the tracks' sum, its look-ahead made up
 * for – the sound where the picture is, from the start and from a seek – and closed with the session.
 */
class MasterChainTest {
    private val mono = TrackFormat(1000, 1)

    private class Arr(val data: FloatArray, val from: Long) : PcmSource {
        override fun read(at: Long, frames: Int, dest: FloatArray) {
            for (i in 0 until frames) dest[i] = data.getOrElse((from + at + i).toInt()) { 0f }
        }
    }

    /** A pure delay of [latency] frames that says so (a look-ahead limiter with nothing to hold). */
    private class Lag(override val latency: Int) : Dsp {
        private val q = ArrayDeque<Float>().apply { repeat(latency) { add(0f) } }
        var closed = false
        override fun process(samples: FloatArray, frames: Int) {
            for (i in 0 until frames) { q.addLast(samples[i]); samples[i] = q.removeFirst() }
        }
        override fun close() { closed = true }
    }

    /** A look-ahead "limiter": delays by [latency] and holds every sample within ±[ceiling]. */
    private class Hold(override val latency: Int, val ceiling: Float) : Dsp {
        private val q = ArrayDeque<Float>().apply { repeat(latency) { add(0f) } }
        override fun process(samples: FloatArray, frames: Int) {
            for (i in 0 until frames) { q.addLast(samples[i]); samples[i] = q.removeFirst().coerceIn(-ceiling, ceiling) }
        }
    }

    private fun voice(id: Long, start: Long, data: FloatArray) =
        PlannedVoice(id, start, start + data.size, { from -> Arr(data, from) })

    private fun plan(master: (() -> Dsp)?, total: Long = 400) = MixPlan(mono, total, listOf(
        TrackPlan(1, listOf(voice(1, 10, FloatArray(200) { (it % 23) / 23f - 0.3f })), null, { 1f }),
        TrackPlan(2, listOf(voice(2, 150, FloatArray(250) { if (it == 40) 3f else (it % 7) / 14f })), null, { 0.5f }),
    ), master = master)

    private fun render(plan: MixPlan, at: Long = 0, block: Int = 64): FloatArray {
        val out = FloatArray((plan.totalFrames - at).toInt())
        MixSession.open(plan, at, maxBlockFrames = 256).use { s ->
            var f = at
            val buf = FloatArray(256)
            while (f < plan.totalFrames) {
                val n = minOf(block.toLong(), plan.totalFrames - f).toInt()
                s.render(f, n, buf)
                System.arraycopy(buf, 0, out, (f - at).toInt(), n)
                f += n
            }
        }
        return out
    }

    @Test fun aPureDelayOnTheMixChangesNothingItsLatencyIsMadeUpFor() {
        val plain = render(plan(null))
        for (l in listOf(1, 7, 64, 300)) assertArrayEquals("latency $l", plain, render(plan({ Lag(l) })), 0f)
    }

    @Test fun fromASeekToo() {
        for (at in listOf(5L, 149L, 190L, 399L)) {
            val plain = render(plan(null), at = at, block = 13)
            assertArrayEquals("seek to $at", plain, render(plan({ Lag(37) }), at = at, block = 13), 0f)
        }
    }

    @Test fun theChainHoldsThePeaksOfTheSumWhereTheyAre() {
        val plain = render(plan(null))
        val held = render(plan({ Hold(20, 1f) }))
        assertTrue("the click is in the plain mix", plain.any { it > 1f })
        for (i in plain.indices) assertEquals("frame $i", plain[i].coerceIn(-1f, 1f), held[i], 0f)
    }

    @Test fun theChainIsClosedWithTheSession() {
        var made: Lag? = null
        render(plan({ Lag(5).also { made = it } }))
        assertTrue(made!!.closed)
    }

    /** The planner puts the limiter on the mix only when the normalization raises past the peaks, and the raise after each track. */
    @Test fun theLimiterComesWithARaise() {
        assertEquals("hard_limiter", ContinuousPlanner.LIMITER.id)
        assertEquals(-1.0, ContinuousPlanner.LIMITER.params["max"]!!, 0.0)
        assertEquals(0.0, ContinuousPlanner.LIMITER.params["boost"]!!, 0.0)
    }

    /** The raise with the limiter is corrected by what is measured through it, to the target. */
    @Test fun theRaiseIsCorrectedToTheTarget() = runBlocking {
        // a limiter that takes a third of each dB past 6 dB of raise
        val asked = ArrayList<Double>()
        val r = reachWithLimiter(-16.0, 7.0) { b -> asked += b; Triple(-23.0 + b - maxOf(0.0, b - 6.0) / 3, -1.0, 9.0) }
        assertNotNull(r)
        assertEquals(-16.0, r!!.second.first, 0.15)
        assertTrue("measured more than once", asked.size >= 2)
        assertEquals("the raise kept is the one measured last", asked.last(), r.first, 0.0)
        // not measurable as it plays (the old path): nothing
        assertNull(reachWithLimiter(-16.0, 7.0) { null })
        // reached at once: one measurement
        asked.clear()
        reachWithLimiter(-14.0, 3.0) { b -> asked += b; Triple(-17.0 + b, -1.0, 5.0) }
        assertEquals(1, asked.size)
    }

    @Test fun neverMoreThanThreeMeasurements() = runBlocking {
        var n = 0
        val r = reachWithLimiter(-14.0, 10.0) { n++; Triple(-40.0, -1.0, 1.0) }
        assertEquals(3, n)
        assertTrue(abs(r!!.first) <= 30.0)
    }
}
