package se.gendut.klipp.engine.mix

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger

/**
 * F68 step 7a: a seek's warm-up runs its tracks on threads of their own. What a session renders after it is the same,
 * bit for bit, as after a warm-up one track after another – and as the reference render from the start – with live
 * overrides in force too; a cancellation or a track's failure stops the others and leaves nothing open.
 */
class ParallelWarmTest {
    private val fmt = TrackFormat(1000, 2)

    private class Noise(val seed: Int, val slowNs: Long = 0, val failAt: Long = -1) : PcmSource {
        override fun read(at: Long, frames: Int, dest: FloatArray) {
            if (slowNs > 0) { val t = System.nanoTime(); while (System.nanoTime() - t < slowNs) Thread.onSpinWait() }
            if (failAt >= 0 && at + frames > failAt) error("track $seed: decoder died")
            for (k in 0 until frames) {
                val x = ((at + k) * 2654435761L + seed * 40503L).toInt()
                val v = ((x ushr 8) and 0xffff) / 65536f - 0.5f
                dest[k * 2] = v; dest[k * 2 + 1] = -0.7f * v
            }
        }
    }

    /** A stateful echo (a delay line fed back), with a live parameter "fb". */
    private class Echo(val d: Int, var fb: Float, val closes: AtomicInteger) : Dsp {
        private val line = FloatArray(d * 2); private var i = 0
        override fun process(samples: FloatArray, frames: Int) {
            for (k in 0 until frames * 2) { val y = samples[k] + fb * line[i]; line[i] = y; samples[k] = y; i = (i + 1) % line.size }
        }
        override fun setParam(effect: Int, param: String, value: Float): Float? { if (param != "fb") return null; val w = fb; fb = value; return w }
        override fun close() { closes.incrementAndGet() }
    }

    private fun plan(closes: AtomicInteger, slowNs: Long = 0, failTrack: Int = -1, failAt: Long = -1) = MixPlan(fmt, 12_000, (0 until 4).map { t ->
        TrackPlan(t.toLong() + 1, listOf(
            PlannedVoice(t * 10L + 1, 0, 5000, { Noise(t * 2, slowNs, if (t == failTrack) failAt else -1) }, { 0.8f }, { Echo(97 + t * 13, 0.4f, closes) }),
            PlannedVoice(t * 10L + 2, 6000, 12_000, { Noise(t * 2 + 1, slowNs) }, { f -> 0.5f + (f % 1000) / 2000f }, { Echo(61 + t, 0.3f, closes) }),
        ), { Echo(211 + t * 7, 0.5f, closes) }, { f -> if (f < 7000) 1f else 0.6f })
    }, version = 0)

    private fun render(s: MixSession, from: Long, frames: Int): FloatArray {
        val out = FloatArray(frames * 2); val b = FloatArray(256 * 2); var f = 0
        while (f < frames) { val n = minOf(256, frames - f); s.render(from + f, n, b); System.arraycopy(b, 0, out, f * 2, n * 2); f += n }
        return out
    }

    @Test fun aParallelWarmUpPlaysTheSameAsOneAfterAnotherAndAsTheReference() {
        val closes = AtomicInteger()
        val ref = MixSession.open(plan(closes)).use { render(it, 0, 12_000) }
        for (at in listOf(1L, 4999L, 5000L, 6500L, 11_000L)) {
            val seq = MixSession.open(plan(closes), at, threads = 1).use { render(it, at, (12_000 - at).toInt()) }
            val par = MixSession.open(plan(closes), at, threads = 4).use { render(it, at, (12_000 - at).toInt()) }
            assertArrayEquals("at $at: one after another vs the reference", ref.copyOfRange((at * 2).toInt(), ref.size), seq, 0f)
            assertArrayEquals("at $at: in parallel vs one after another", seq, par, 0f)
        }
    }

    @Test fun withLiveOverridesInForceTooTheSame() {
        val closes = AtomicInteger()
        val bus = LiveBus("pw")
        bus.post(LiveChange.Param("pw", 3, 0, "fb", 0.7f, track = true))
        bus.post(LiveChange.Level("pw", 11, 0.5f))
        bus.post(LiveChange.Param("pw", 22, 0, "fb", 0.1f))
        val seq = MixSession.open(plan(closes), 9000, bus, threads = 1).use { render(it, 9000, 3000) }
        val par = MixSession.open(plan(closes), 9000, bus, threads = 4).use { render(it, 9000, 3000) }
        assertArrayEquals(seq, par, 0f)
        val none = MixSession.open(plan(closes), 9000, threads = 1).use { render(it, 9000, 3000) }
        assertTrue("the overrides are heard", (seq.indices).any { seq[it] != none[it] })
    }

    @Test fun aCancellationStopsEveryTrackAndLeavesNothingOpen() {
        val closes = AtomicInteger()
        val blocks = AtomicInteger()
        try {
            MixSession.open(plan(closes, slowNs = 200_000), 11_000, threads = 4, checkCancelled = { if (blocks.incrementAndGet() > 40) throw CancellationException("a newer seek") })
            fail("not cancelled")
        } catch (e: CancellationException) {}
        // (every chain made was closed: 4 track chains and the clip chains opened by then)
        val made = closes.get()
        assertTrue("chains closed: $made", made >= 4)
        Thread.sleep(200)
        assertEquals("nothing closes later (nothing was left running)", made, closes.get())
    }

    @Test fun aTracksFailureStopsTheOthersAndIsThrown() {
        val closes = AtomicInteger()
        try {
            MixSession.open(plan(closes, slowNs = 50_000, failTrack = 2, failAt = 3000), 11_000, threads = 4)
            fail("no failure")
        } catch (e: IllegalStateException) {
            assertEquals("track 4: decoder died", e.message)
        }
        val made = closes.get()
        Thread.sleep(200)
        assertEquals("nothing left running", made, closes.get())
    }
}
