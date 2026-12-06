package se.gendut.klipp.engine.mix

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F68 step 6: the preview's feeder – the session's lifecycle before anything is wired to Media3. The expected audio is
 * clicks put at known frames (and their echoes, worked out by hand) or a render from the start by a session of its own
 * – never the feeder.
 */
class MixFeederTest {
    private val fmt = TrackFormat(1000, 1)

    private class Log { @Volatile var opened = 0; @Volatile var closed = 0; @Volatile var reads = 0 }

    /** Clicks at [at] (voice frames), read in order only (so a seek warms up from the start); [slowNs] per read. */
    private class Clicks(val len: Int, val at: Set<Int>, val log: Log, val slowNs: Long = 0, val failAt: Long = -1) : PcmSource {
        init { log.opened++ }
        override fun read(at: Long, frames: Int, dest: FloatArray) {
            log.reads++
            if (failAt in at until at + frames) throw java.io.IOException("can't read")
            if (slowNs > 0) java.util.concurrent.locks.LockSupport.parkNanos(slowNs)
            for (k in 0 until frames) dest[k] = if ((at + k).toInt() in this.at) 1f else 0f
        }
        override fun close() { log.closed++ }
    }

    private class Echo(val d: Int, val fb: Float, val log: Log) : Dsp {
        private val line = FloatArray(d); private var i = 0
        init { log.opened++ }
        override fun process(samples: FloatArray, frames: Int) { for (f in 0 until frames) { val y = samples[f] + fb * line[i]; line[i] = y; samples[f] = y; i = (i + 1) % d } }
        override fun close() { log.closed++ }
    }

    /** 10 s: clicks at 1, 4 and 7.5 s on two clips with a gap, a track echo of 0.3 s at 50 %. */
    private fun plan(log: Log, slowNs: Long = 0, failAt: Long = -1) = MixPlan(fmt, 10_000, listOf(TrackPlan(1, listOf(
        PlannedVoice(1, 0, 5000, { Clicks(5000, setOf(1000, 4000), log, slowNs, failAt) }),
        PlannedVoice(2, 6000, 9000, { Clicks(3000, setOf(1500), log, slowNs) }),
    ), { Echo(300, 0.5f, log) }, { 1f })))

    private fun reference(p: MixPlan): FloatArray {
        val out = FloatArray(p.totalFrames.toInt())
        MixSession.open(p).use { s -> var f = 0L; val b = FloatArray(1024); while (f < p.totalFrames) { val n = minOf(1024L, p.totalFrames - f).toInt(); s.render(f, n, b); System.arraycopy(b, 0, out, f.toInt(), n); f += n } }
        return out
    }

    /** Reads [frames] from [from] as the player would: polling, never waiting inside read. */
    private fun play(f: MixFeeder, from: Long, frames: Int, timeoutMs: Long = 10_000): FloatArray {
        val out = FloatArray(frames)
        val buf = FloatArray(256)
        var got = 0
        val end = System.currentTimeMillis() + timeoutMs
        while (got < frames) {
            val n = f.read(from + got, minOf(256, frames - got), buf)
            if (n < 0) break
            if (n == 0) { check(System.currentTimeMillis() < end) { "nothing came" }; Thread.sleep(1); continue }
            System.arraycopy(buf, 0, out, got, n); got += n
        }
        return out.copyOf(got)
    }

    @Test fun whatIsPlayedAfterASeekIsTheRenderFromTheStart() {
        val log = Log()
        val p = plan(log)
        val ref = reference(p)
        // (the facit of its own: the clicks where they were put, and the echo's repeats after them – through the gap)
        assertEquals(1f, ref[1000], 0f); assertEquals(0.5f, ref[1300], 1e-6f); assertEquals(0.25f, ref[1600], 1e-6f)
        assertEquals(1f, ref[7500], 0f); assertEquals(0.5f, ref[7800], 1e-6f)
        MixFeeder(p, aheadFrames = 700).use { f ->
            for (at in listOf(0L, 1150L, 4200L, 7499L)) {
                f.seek(at)
                val got = play(f, at, 1500.coerceAtMost((p.totalFrames - at).toInt()))
                assertArrayEquals("from $at", ref.copyOfRange(at.toInt(), at.toInt() + got.size), got, 0f)
            }
        }
    }

    /** A burst of seeks (a scrub that rests, the +1/−1 ms pairs): only the latest opens a session, and only its audio is heard. */
    @Test fun theLatestSeekWins() {
        val log = Log()
        val p = plan(log)
        val ref = reference(p)
        MixFeeder(p, aheadFrames = 500, settleMs = 40).use { f ->
            // (10 ms apart – a scrub that rests, the +1/−1 ms pairs – each within the last one's settling time)
            for (at in listOf(2000L, 2001L, 2000L, 5000L, 3000L)) { f.seek(at); Thread.sleep(10) }
            val got = play(f, 3000, 2000)
            assertArrayEquals(ref.copyOfRange(3000, 5000), got, 0f)
            assertEquals("one session for the burst", 1, f.sessionsOpened)
        }
    }

    /**
     * A seek while a long warm-up runs stops it at its next block – the new seek's sound comes long before the old warm-up
     * could have ended – and nothing rendered for the old one is ever heard.
     */
    @Test fun aSeekDuringAWarmUpStopsIt() {
        val ref = reference(plan(Log()))
        // (how long the warm-up to 8.999 s takes when nothing stops it: a read of up to 1024 frames takes 30 ms)
        val full = MixFeeder(plan(Log(), slowNs = 30_000_000), aheadFrames = 300, settleMs = 0).use { f ->
            val t0 = System.nanoTime(); f.seek(8999); play(f, 8999, 1); (System.nanoTime() - t0) / 1_000_000
        }
        MixFeeder(plan(Log(), slowNs = 30_000_000), aheadFrames = 300, settleMs = 0).use { f ->
            f.seek(8999)
            val t0 = System.currentTimeMillis()
            while (!f.warming) { check(System.currentTimeMillis() - t0 < 5000); Thread.sleep(1) }
            val t1 = System.nanoTime()
            f.seek(1100)
            val got = play(f, 1100, 600)
            val switched = (System.nanoTime() - t1) / 1_000_000
            assertArrayEquals(ref.copyOfRange(1100, 1700), got, 0f)
            assertEquals(2, f.sessionsOpened)
            assertTrue("the old warm-up ran on: ${switched} ms to the new sound, a whole warm-up takes $full ms", switched < full * 0.6)
        }
    }

    /** A seek to the very target a warm-up is going to (a composition rebuilt meanwhile) lets it go on: no new warm-up. */
    @Test fun aSeekToTheTargetBeingWarmedUpToLetsItGoOn() {
        val ref = reference(plan(Log()))
        MixFeeder(plan(Log(), slowNs = 30_000_000), aheadFrames = 300, settleMs = 0).use { f ->
            f.seek(8999)
            val t0 = System.currentTimeMillis()
            while (!f.warming) { check(System.currentTimeMillis() - t0 < 5000); Thread.sleep(1) }
            f.seek(8999)
            val got = play(f, 8999, 1000)
            assertArrayEquals(ref.copyOfRange(8999, 9999), got, 0f)
            assertEquals("one warm-up", 1, f.sessionsOpened)
        }
    }

    /** Reading never waits: during a warm-up it gives nothing at once, and says how far the warm-up has come. */
    @Test fun aReadNeverWaits() {
        val log = Log()
        val p = plan(log, slowNs = 20_000_000)
        MixFeeder(p, settleMs = 0).use { f ->
            f.seek(9000)
            val t0 = System.currentTimeMillis()
            while (!f.warming) { check(System.currentTimeMillis() - t0 < 5000); Thread.sleep(1) }
            val r0 = System.nanoTime()
            assertEquals(0, f.read(9000, 100, FloatArray(100)))
            assertTrue("read waited ${(System.nanoTime() - r0) / 1_000_000} ms", System.nanoTime() - r0 < 20_000_000)
            assertTrue(f.progress in 0f..1f)
        }
    }

    /** A seek inside what is rendered moves the read point: no new session, the same audio. */
    @Test fun aSeekInsideWhatIsRenderedReusesIt() {
        val log = Log()
        val p = plan(log)
        val ref = reference(p)
        MixFeeder(p, aheadFrames = 2000, settleMs = 0).use { f ->
            f.seek(500)
            play(f, 500, 100)
            val t0 = System.currentTimeMillis()
            while (f.buffered < 1500) { check(System.currentTimeMillis() - t0 < 5000); Thread.sleep(1) }
            f.seek(1000)
            assertArrayEquals(ref.copyOfRange(1000, 1400), play(f, 1000, 400), 0f)
            assertEquals(1, f.sessionsOpened)
        }
    }

    /** The ring stays within its read-ahead. */
    @Test fun itRendersOnlySoFarAhead() {
        MixFeeder(plan(Log()), aheadFrames = 400, settleMs = 0).use { f ->
            f.seek(0)
            Thread.sleep(200)
            assertTrue("buffered ${f.buffered}", f.buffered in 400..(400 + 1024))
        }
    }

    /**
     * Closing (the project left, the composition replaced) stops everything: a read gives nothing ever again, the
     * feeder's thread ends, every source and chain is closed and its live subscription gone.
     */
    @Test fun closingStopsEverythingAndHearsNothingMore() {
        val log = Log()
        val bus = LiveBus("p1#1")
        val f = MixFeeder(plan(log, slowNs = 1_000_000), live = bus, settleMs = 0)
        f.seek(7000)
        Thread.sleep(30)
        f.close()
        assertTrue("thread ended", f.awaitEnded(5000))
        assertEquals(-1, f.read(7000, 10, FloatArray(10)))
        f.seek(0)
        assertEquals(-1, f.read(0, 10, FloatArray(10)))
        assertEquals("all closed", log.opened, log.closed)
        assertEquals("unsubscribed", 0, bus.sessions)
    }

    /**
     * Two loads of projects, each its own bus (keyed by id and load): the old feeder closed hears nothing, a change posted
     * for the old load never reaches the new one.
     */
    @Test fun oneProjectsLoadNeverReachesAnother() {
        val echoes = ArrayList<Echo>()
        fun p() = MixPlan(fmt, 3000, listOf(TrackPlan(1, listOf(PlannedVoice(1, 0, 3000, { Clicks(3000, setOf(100), Log()) })),
            { Echo(300, 0.5f, Log()).also { echoes += it } }, { 1f })))
        val a = LiveBus("p1#1"); val b = LiveBus("p1#2")
        val fa = MixFeeder(p(), live = a, settleMs = 0)
        fa.seek(0); play(fa, 0, 50)
        fa.close()
        val fb = MixFeeder(p(), live = b, settleMs = 0)
        fb.use {
            a.post(LiveChange.Level("p1#1", 1, 0f))
            fb.seek(0)
            val got = play(fb, 0, 200)
            assertEquals("the old load's drag didn't reach the new one", 1f, got[100], 0f)
            assertEquals(-1, fa.read(50, 10, FloatArray(10)))
        }
    }

    /**
     * Closing doesn't wait for the feeder thread (it is called on the main and the playback thread): with the source
     * stuck inside a read, close returns at once and nothing is heard from then on; once the read returns, the feeder
     * ends and everything it held is closed.
     */
    @Test fun closingDoesntWaitForAStuckSourceAndFreesEverythingAfter() {
        val log = Log()
        val inRead = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        class Stuck : PcmSource {
            init { log.opened++ }
            override fun read(at: Long, frames: Int, dest: FloatArray) { inRead.countDown(); release.await(); java.util.Arrays.fill(dest, 0, frames, 0f) }
            override fun close() { log.closed++ }
        }
        val p = MixPlan(fmt, 5000, listOf(TrackPlan(1, listOf(PlannedVoice(1, 0, 5000, { Stuck() })), { Echo(300, 0.5f, log) }, { 1f })))
        val f = MixFeeder(p, settleMs = 0)
        f.seek(100)
        assertTrue("the source is inside a read", inRead.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val t0 = System.nanoTime()
        f.close()
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("close waited $ms ms", ms < 50)
        assertEquals(-1, f.read(100, 10, FloatArray(10)))
        assertTrue("still inside the read", !f.ended)
        release.countDown()
        assertTrue("ended after the read returned", f.awaitEnded(5000))
        assertEquals("all closed after", log.opened, log.closed)
    }

    /** A source that fails: the feeder says so and gives nothing; everything is closed. */
    @Test fun aFailureIsSaidAndNothingIsPlayed() {
        val log = Log()
        MixFeeder(plan(log, failAt = 2500), settleMs = 0).use { f ->
            f.seek(0)
            val got = play(f, 0, 5000, timeoutMs = 3000)
            assertTrue("stopped before the failure: ${got.size}", got.size <= 2500)
            assertTrue(f.failed is java.io.IOException)
            assertEquals(-1, f.read(got.size.toLong(), 10, FloatArray(10)))
        }
        assertEquals(log.opened, log.closed)
    }
}
