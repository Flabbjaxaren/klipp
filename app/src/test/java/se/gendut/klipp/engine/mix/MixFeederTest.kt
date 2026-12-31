package se.gendut.klipp.engine.mix

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F68 step 6: the preview's feeder – the session's lifecycle before anything is wired to Media3. The expected audio is
 * clicks put at known frames (and their echoes, worked out by hand) or what a session of its own opened at the same
 * frame renders (the core's contract: a start with no history, ContinuousMixTest) – never the feeder.
 */
class MixFeederTest {
    private val fmt = TrackFormat(1000, 1)

    @Test fun replayRestoresOnlyReadPeaksAfterFlush() {
        for (rate in listOf(1000, 44100, 48000)) for (lookAhead in listOf(0, rate / 4)) {
            val n = rate / 100
            val log = Log()
            val reports = ArrayList<Triple<Int, Long, Float>>()
            val tracks = (0..1).map { i ->
                TrackPlan(i.toLong(), listOf(PlannedVoice(i.toLong(), 0, rate.toLong(), { from ->
                    Clicks(rate, setOf(n + n / 2), log, from = from)
                })), null, { if (i == 0) 1f else 0.5f }, meter = i)
            }
            val limiter: (() -> Dsp)? = if (lookAhead == 0) null else ({
                object : Dsp {
                    override val latency = lookAhead
                    override fun process(samples: FloatArray, frames: Int) = Unit
                }
            })
            val plan = MixPlan(TrackFormat(rate, 1), rate.toLong(), tracks, master = limiter)
            MixFeeder(plan, aheadFrames = n * 4, block = n + 3, trailFrames = n * 3, settleMs = 0,
                meter = TrackMeter { i, t, v -> reports.add(Triple(i,t,v)) }).use { feeder ->
                feeder.seek(0, MixFeeder.Seek.START)
                play(feeder, 0, n * 3)
                assertEquals(6, reports.size)
                reports.clear()
                val resume = (n + 1).toLong()
                feeder.seek(resume, MixFeeder.Seek.ON)
                play(feeder, resume, n - 2)
                assertTrue(reports.isEmpty())
                play(feeder, 2L * n - 1, 1)
                assertEquals(listOf(Triple(0,10000L,1f), Triple(1,10000L,0.5f)), reports)
                assertEquals(1, feeder.sessionsOpened)
                reports.clear()
                feeder.seek(50L*n, MixFeeder.Seek.START)
                play(feeder, 50L*n, n)
                assertEquals(listOf(Triple(0,500000L,0f), Triple(1,500000L,0f)), reports)
            }
        }
    }

    private class Log { @Volatile var opened = 0; @Volatile var closed = 0; @Volatile var reads = 0 }

    /** Clicks at [at] (voice frames), opened at voice frame [from] and read in order; [slowNs] per read. */
    private class Clicks(val len: Int, val at: Set<Int>, val log: Log, val slowNs: Long = 0, val failAt: Long = -1, val from: Long = 0) : PcmSource {
        init { log.opened++ }
        override fun read(at: Long, frames: Int, dest: FloatArray) {
            log.reads++
            val v = from + at
            if (failAt in v until v + frames) throw java.io.IOException("can't read")
            if (slowNs > 0) java.util.concurrent.locks.LockSupport.parkNanos(slowNs)
            for (k in 0 until frames) dest[k] = if ((v + k).toInt() in this.at) 1f else 0f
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
        PlannedVoice(1, 0, 5000, { from -> Clicks(5000, setOf(1000, 4000), log, slowNs, failAt, from) }),
        PlannedVoice(2, 6000, 9000, { from -> Clicks(3000, setOf(1500), log, slowNs, from = from) }),
    ), { Echo(300, 0.5f, log) }, { 1f })))

    /** What a session of its own opened at [at] renders, at timeline indices (before [at]: 0). */
    private fun reference(p: MixPlan, at: Long = 0): FloatArray {
        val out = FloatArray(p.totalFrames.toInt())
        MixSession.open(p, at).use { s -> var f = at; val b = FloatArray(1024); while (f < p.totalFrames) { val n = minOf(1024L, p.totalFrames - f).toInt(); s.render(f, n, b); System.arraycopy(b, 0, out, f.toInt(), n); f += n } }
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

    @Test fun whatIsPlayedAfterAStartIsASessionStartedThere() {
        val log = Log()
        val p = plan(log)
        val ref = reference(p)
        // (the facit of its own: the clicks where they were put, and the echo's repeats after them – through the gap)
        assertEquals(1f, ref[1000], 0f); assertEquals(0.5f, ref[1300], 1e-6f); assertEquals(0.25f, ref[1600], 1e-6f)
        assertEquals(1f, ref[7500], 0f); assertEquals(0.5f, ref[7800], 1e-6f)
        MixFeeder(p, aheadFrames = 700).use { f ->
            for (at in listOf(0L, 1150L, 4200L, 7499L)) {
                f.seek(at, MixFeeder.Seek.START)
                val got = play(f, at, 1500.coerceAtMost((p.totalFrames - at).toInt()))
                assertArrayEquals("from $at", reference(p, at).copyOfRange(at.toInt(), at.toInt() + got.size), got, 0f)
            }
            // (by hand: started at 1150, the click at 1000 is never heard – nor its echoes)
            f.seek(1150, MixFeeder.Seek.START)
            val got = play(f, 1150, 700)
            assertEquals(0f, got[1300 - 1150], 0f); assertEquals(0f, got[1600 - 1150], 0f)
        }
    }

    /** A burst of seeks (a scrub that rests, the +1/−1 ms pairs): only the latest opens a session, and only its audio is heard. */
    @Test fun theLatestSeekWins() {
        val log = Log()
        val p = plan(log)
        MixFeeder(p, aheadFrames = 500, settleMs = 40).use { f ->
            // (10 ms apart – a scrub that rests, the +1/−1 ms pairs – each within the last one's settling time)
            for (at in listOf(2000L, 2001L, 2000L, 5000L, 3000L)) { f.seek(at); Thread.sleep(10) }
            val got = play(f, 3000, 2000)
            assertArrayEquals(reference(p, 3000).copyOfRange(3000, 5000), got, 0f)
            assertEquals("one session for the burst", 1, f.sessionsOpened)
        }
    }

    /**
     * A seek while a session renders slowly stops it at its next block – the old one renders at most the block it is in
     * once the seek is made – and nothing rendered for the old one is ever heard.
     */
    @Test fun aSeekStopsTheSessionBeforeIt() {
        val late = Log()
        fun p(late: Log) = MixPlan(fmt, 10_000, listOf(TrackPlan(1, listOf(
            PlannedVoice(1, 0, 5000, { from -> Clicks(5000, setOf(1000, 4000), Log(), from = from) }),
            // (three slow voices at once: a block reads each – a seek stops it before the next one)
            PlannedVoice(2, 6000, 9000, { from -> Clicks(3000, setOf(1500), late, 30_000_000, from = from) }),
            PlannedVoice(3, 6000, 9000, { from -> Clicks(3000, setOf(), late, 30_000_000, from = from) }),
            PlannedVoice(4, 6000, 9000, { from -> Clicks(3000, setOf(), late, 30_000_000, from = from) }),
        ), { Echo(300, 0.5f, Log()) }, { 1f })))
        val ref = reference(p(Log()), 1100)
        val p = p(late)
        MixFeeder(p, aheadFrames = 3000, settleMs = 0).use { f ->
            f.seek(6000, MixFeeder.Seek.START)
            val t0 = System.currentTimeMillis()
            while (late.reads < 1) { check(System.currentTimeMillis() - t0 < 5000); Thread.sleep(1) }
            val before = late.reads
            f.seek(1100, MixFeeder.Seek.START)
            val got = play(f, 1100, 600)
            assertArrayEquals(ref.copyOfRange(1100, 1700), got, 0f)
            assertEquals(2, f.sessionsOpened)
            // (the block it was in had two more voices to read, and 3000 frames ahead were left: it stopped after the read it was in)
            Thread.sleep(200)
            assertEquals("the old session read on after the read it was in", 0, late.reads - before)
        }
    }

    /** A seek to where a session was just opened, nothing of it read yet (a start's seeks arriving twice, a rebuilt composition): it goes on. */
    @Test fun aSeekToWhereASessionJustOpenedLetsItGoOn() {
        val log = Log()
        val p = plan(log, slowNs = 30_000_000)
        MixFeeder(p, aheadFrames = 300, settleMs = 0).use { f ->
            f.seek(8999, MixFeeder.Seek.START)
            val t0 = System.currentTimeMillis()
            while (log.reads < 1) { check(System.currentTimeMillis() - t0 < 5000); Thread.sleep(1) }
            f.seek(8999, MixFeeder.Seek.START)
            f.seek(8999)
            val got = play(f, 8999, 1000)
            assertArrayEquals(reference(p, 8999).copyOfRange(8999, 9999), got, 0f)
            assertEquals("one session", 1, f.sessionsOpened)
        }
    }

    /** Reading never waits: while the session's source is inside a read, a read of the feeder gives nothing at once. */
    @Test fun aReadNeverWaits() {
        val inRead = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        class Held : PcmSource {
            override fun read(at: Long, frames: Int, dest: FloatArray) { inRead.countDown(); release.await(); java.util.Arrays.fill(dest, 0, frames, 0f) }
        }
        val p = MixPlan(fmt, 10_000, listOf(TrackPlan(1, listOf(PlannedVoice(1, 0, 10_000, { Held() })), null, { 1f })))
        MixFeeder(p, settleMs = 0).use { f ->
            f.seek(9000)
            assertTrue(inRead.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val r0 = System.nanoTime()
            assertEquals(0, f.read(9000, 100, FloatArray(100)))
            assertTrue("read waited ${(System.nanoTime() - r0) / 1_000_000} ms", System.nanoTime() - r0 < 20_000_000)
            release.countDown()
        }
    }

    /**
     * The picture's seek inside what is rendered – ahead of the read point, or back into what was kept behind it (a
     * composition rebuilt for its picture seeks back to the playhead) – moves the read point: the same session, its
     * history with it (the echo of the click at 1000 is heard at 1300).
     */
    @Test fun thePicturesSeekInsideWhatIsRenderedGoesOn() {
        val log = Log()
        val p = plan(log)
        val ref = reference(p, 500)
        MixFeeder(p, aheadFrames = 2000, trailFrames = 1000, settleMs = 0).use { f ->
            f.seek(500, MixFeeder.Seek.START)
            play(f, 500, 100)
            val t0 = System.currentTimeMillis()
            while (f.buffered < 1500) { check(System.currentTimeMillis() - t0 < 5000); Thread.sleep(1) }
            // ahead
            f.seek(1200)
            assertArrayEquals(ref.copyOfRange(1200, 1600), play(f, 1200, 400), 0f)
            assertEquals(0.5f, ref[1300], 1e-6f)
            // back into the trail
            f.seek(1250)
            assertArrayEquals(ref.copyOfRange(1250, 1400), play(f, 1250, 150), 0f)
            assertEquals(1, f.sessionsOpened)
        }
    }

    /**
     * A start going on (a pause and play on) goes on with the session the user started, where it holds the frame – its
     * history with it; a session the picture's seek opened (a paused pick before the playhead, a new order's first) is
     * never gone on with: the start begins one there.
     */
    @Test fun aStartGoingOnGoesOnOnlyWithTheUsersSession() {
        val log = Log()
        val p = plan(log)
        MixFeeder(p, aheadFrames = 2000, trailFrames = 1000, settleMs = 0).use { f ->
            f.seek(500, MixFeeder.Seek.START)
            play(f, 500, 100)
            val t0 = System.currentTimeMillis()
            while (f.buffered < 1500) { check(System.currentTimeMillis() - t0 < 5000); Thread.sleep(1) }
            f.seek(1200, MixFeeder.Seek.ON)
            val kept = play(f, 1200, 400)
            assertEquals("the user's session goes on: the echo of the click at 1000", 0.5f, kept[1300 - 1200], 1e-6f)
            assertEquals(1, f.sessionsOpened)
            // the picture's seek before what is rendered (a paused pick): a session at its frame – not the user's
            f.seek(150)
            play(f, 150, 50)
            assertEquals(2, f.sessionsOpened)
            val t1 = System.currentTimeMillis()
            while (f.buffered < 1500) { check(System.currentTimeMillis() - t1 < 5000); Thread.sleep(1) }
            // a start going on at 1200, inside what that one rendered: a session there, not the picture's
            f.seek(1200, MixFeeder.Seek.ON)
            val fresh = play(f, 1200, 400)
            assertEquals("begun at the start: no echo of the click at 1000", 0f, fresh[1300 - 1200], 0f)
            assertEquals(3, f.sessionsOpened)
            // and that one is the user's: a pause and play on goes on with it
            f.seek(1250, MixFeeder.Seek.ON)
            play(f, 1250, 100)
            assertEquals(3, f.sessionsOpened)
        }
    }

    /** Nothing ready where the player reads – a session opening – is said ([MixFeeder.waiting]), and not once it has sound. */
    @Test fun itSaysWhenNothingIsReadyYet() {
        val inRead = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        class Held : PcmSource {
            override fun read(at: Long, frames: Int, dest: FloatArray) { inRead.countDown(); release.await(); java.util.Arrays.fill(dest, 0, frames, 0f) }
        }
        val p = MixPlan(fmt, 10_000, listOf(TrackPlan(1, listOf(PlannedVoice(1, 0, 10_000, { Held() })), null, { 1f })))
        MixFeeder(p, settleMs = 0).use { f ->
            assertTrue("before any seek: nothing asked", !f.waiting)
            f.seek(9000, MixFeeder.Seek.START)
            assertTrue(inRead.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("opening", f.waiting)
            release.countDown()
            val t0 = System.currentTimeMillis()
            while (f.buffered == 0) { check(System.currentTimeMillis() - t0 < 5000); Thread.sleep(1) }
            assertTrue("sound ready", !f.waiting)
        }
    }

    /** The user's start inside what is rendered is a new session there all the same: none of the history before it. */
    @Test fun aStartInsideWhatIsRenderedIsANewSession() {
        val log = Log()
        val p = plan(log)
        MixFeeder(p, aheadFrames = 2000, trailFrames = 1000, settleMs = 0).use { f ->
            f.seek(500, MixFeeder.Seek.START)
            play(f, 500, 100)
            val t0 = System.currentTimeMillis()
            while (f.buffered < 1500) { check(System.currentTimeMillis() - t0 < 5000); Thread.sleep(1) }
            f.seek(1200, MixFeeder.Seek.START)
            val got = play(f, 1200, 400)
            assertArrayEquals(reference(p, 1200).copyOfRange(1200, 1600), got, 0f)
            assertEquals("no echo of the click at 1000", 0f, got[1300 - 1200], 0f)
            assertEquals(2, f.sessionsOpened)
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

    private class Ramp(val gateAt: Long, val fail: Boolean = false) : PcmSource {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val closes = java.util.concurrent.atomic.AtomicInteger()
        override fun read(at: Long, frames: Int, dest: FloatArray) {
            if (at >= gateAt) {
                entered.countDown()
                check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
                if (fail) throw RuntimeException("late decoder failure")
            }
            for (i in 0 until frames) dest[i] = (at + i) / 10_000f
        }
        override fun close() { closes.incrementAndGet() }
    }

    private fun rampPlan(total: Long, src: Ramp) =
        MixPlan(fmt, total, listOf(TrackPlan(1, listOf(PlannedVoice(1, 0, total, { src })), null, { 1f })))

    private fun await(l: java.util.concurrent.CountDownLatch) =
        assertTrue(l.await(5, java.util.concurrent.TimeUnit.SECONDS))

    private fun assertRead(f: MixFeeder, at: Int, ask: Int, expected: Int) {
        val buf = FloatArray(ask)
        assertEquals(expected, f.read(at.toLong(), ask, buf))
        for (i in 0 until expected) assertEquals((at + i) / 10_000f, buf[i], 1e-6f)
    }

    @Test(timeout = 15_000) fun onlyForwardHitsInsideBufferConsume() {
        val src = Ramp(256)
        val f = MixFeeder(rampPlan(1000, src), aheadFrames = 512, block = 64, settleMs = 0)
        try {
            assertTrue(!f.waiting)
            assertRead(f, 0, 16, 0)
            assertRead(f, 1000, 16, 0)
            f.seek(0)
            await(src.entered)
            assertEquals(256, f.buffered)
            assertRead(f, 0, 16, 16)
            assertRead(f, 100, 16, 16)
            for (miss in listOf(50, 256, 300)) assertRead(f, miss, 16, 0)
            assertRead(f, 116, 16, 16) // the misses did not consume samples
            assertRead(f, 250, 16, 6)
            assertRead(f, 256, 16, 0)
            assertTrue(f.waiting)
            assertRead(f, 1000, 16, -1)
        } finally {
            f.close(); src.release.countDown()
        }
        assertTrue(f.awaitEnded(5000))
        assertEquals(1, src.closes.get())
    }

    @Test(timeout = 15_000) fun endGivesShortReadThenMinusOne() {
        val src = Ramp(Long.MAX_VALUE)
        MixFeeder(rampPlan(200, src), block = 64, settleMs = 0).use { f ->
            f.seek(0)
            val out = play(f, 0, 300)
            assertArrayEquals(FloatArray(200) { it / 10_000f }, out, 1e-6f)
            assertRead(f, 200, 16, -1)
            assertRead(f, 201, 16, -1)
            assertTrue(!f.waiting)
        }
    }

    @Test(timeout = 15_000) fun decoderErrorWhileOpenIsReported() = lateError(closeFirst = false)

    @Test(timeout = 15_000) fun decoderErrorAfterCloseIsSilent() = lateError(closeFirst = true)

    private fun lateError(closeFirst: Boolean) {
        val src = Ramp(0, fail = true)
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val told = java.util.concurrent.CountDownLatch(1)
        val f = MixFeeder(rampPlan(1000, src), settleMs = 0,
            onFailed = { _, _ -> calls.incrementAndGet(); told.countDown() })
        try {
            f.seek(0)
            await(src.entered)
            if (closeFirst) {
                f.close()
                assertRead(f, 0, 16, -1)
                f.close()
            }
            src.release.countDown()
            if (!closeFirst) await(told)
        } finally {
            f.close(); src.release.countDown()
        }
        assertTrue(f.awaitEnded(5000))
        assertEquals(if (closeFirst) 0 else 1, calls.get())
        assertTrue(!f.waiting)
        assertEquals(if (closeFirst) null else "late decoder failure", f.failed?.message)
        assertEquals(1, src.closes.get())
        assertRead(f, 0, 16, -1)
    }
}
