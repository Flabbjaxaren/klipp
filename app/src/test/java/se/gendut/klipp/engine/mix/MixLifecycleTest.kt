package se.gendut.klipp.engine.mix

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.trackselection.FixedTrackSelection
import androidx.media3.exoplayer.upstream.DefaultAllocator
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteOrder

/**
 * F68 step 6 B: the preview mix's lifecycle across the player's periods. The period attached last owns the order's
 * feeder: a composition rebuilt for its picture takes it over – its session and what it rendered, kept a while behind
 * the read point – with no new session; an older period then neither reads nor seeks it, and its release doesn't close
 * it; released, the owner gives it back to the period before it. A new structure is a new order with a fresh feeder;
 * a project left (even while its session renders) or the player released stops it; a feeder no period holds is closed
 * after a while.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MixLifecycleTest {
    private val fmt = TrackFormat(1000, 2)

    /** A ramp over each second of voice frames, opened at voice frame [from]. */
    private class Ramp(val slowMs: Long = 0, val from: Long = 0) : PcmSource {
        override fun read(at: Long, frames: Int, dest: FloatArray) {
            if (slowMs > 0) Thread.sleep(slowMs)
            for (k in 0 until frames) { val v = ((from + at + k) % 1000) / 1000f; dest[k * 2] = v; dest[k * 2 + 1] = -v }
        }
    }

    private fun plan(frames: Long = 6000, slowMs: Long = 0, gain: Float = 1f) =
        MixPlan(fmt, frames, listOf(TrackPlan(1, listOf(PlannedVoice(1, 0, frames, { from -> Ramp(slowMs, from) }, { gain })), null, { 1f })))

    private fun reference(p: MixPlan): FloatArray {
        val out = FloatArray(p.totalFrames.toInt() * 2)
        MixSession.open(p).use { s -> val b = FloatArray(2 * 1024); var f = 0L; while (f < p.totalFrames) { val n = minOf(1024L, p.totalFrames - f).toInt(); s.render(f, n, b); System.arraycopy(b, 0, out, f.toInt() * 2, n * 2); f += n } }
        return out
    }

    private class P(val source: MixMediaSource, val period: MediaPeriod, val stream: SampleStream) {
        fun release() = source.releasePeriod(period)
    }

    /** A period of [e]'s order (a composition built with it), its stream started at frame [at]. */
    private fun period(e: MixPreview.Entry, at: Long = 0): P {
        val src = MixMediaSource(e, e.durationUs, MediaItem.Builder().setUri(e.uri).build())
        val p = src.createPeriod(MediaSource.MediaPeriodId(Any()), DefaultAllocator(true, 1024), 0)
        p.prepare(object : MediaPeriod.Callback {
            override fun onPrepared(mediaPeriod: MediaPeriod) {}
            override fun onContinueLoadingRequested(source: MediaPeriod) {}
        }, 0)
        val streams = arrayOfNulls<SampleStream>(1)
        val sel: Array<ExoTrackSelection?> = arrayOf(FixedTrackSelection(p.trackGroups[0], 0))
        p.selectTracks(sel, booleanArrayOf(false), streams, booleanArrayOf(false), at * 1000)
        val s = streams[0]!!
        s.readData(FormatHolder(), DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL), SampleStream.FLAG_REQUIRE_FORMAT)
        return P(src, p, s)
    }

    /** Reads at least [frames] frames as the renderer does (polling) – whole buffers: all it read is returned. */
    private fun play(s: SampleStream, frames: Int, ms: Long = 10_000): FloatArray {
        val out = ArrayList<Float>()
        val buf = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
        val end = System.currentTimeMillis() + ms
        while (out.size < frames * 2) {
            buf.clear()
            when (s.readData(FormatHolder(), buf, 0)) {
                C.RESULT_NOTHING_READ -> { check(System.currentTimeMillis() < end) { "nothing came" }; Thread.sleep(1) }
                C.RESULT_BUFFER_READ -> {
                    if (buf.isEndOfStream) break
                    val d = buf.data!!; d.flip(); val fb = d.order(ByteOrder.nativeOrder()).asFloatBuffer()
                    while (fb.hasRemaining()) out += fb.get()
                }
                else -> {}
            }
        }
        return out.toFloatArray()
    }

    private fun nothing(s: SampleStream): Boolean {
        val buf = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
        repeat(20) { buf.clear(); if (s.readData(FormatHolder(), buf, 0) != C.RESULT_NOTHING_READ) return false; Thread.sleep(2) }
        return true
    }

    private fun sameAs(ref: FloatArray, from: Int, got: FloatArray, what: String) {
        for (i in got.indices) assertEquals("$what, sample $i", ref[from * 2 + i], got[i], 0f)
    }

    @After fun clean() { MixPreview.leaveAll(); MixPreview.parkMs = 5000 }

    /** A composition rebuilt for its picture (the new period attached, then the old released): the same session goes on. */
    @Test fun aPictureRebuildTakesTheFeederOverWithItsSession() {
        val pl = plan(); val ref = reference(pl)
        val e = MixPreview.prepared("lc#1", 1, pl, null)
        val p1 = period(e)
        play(p1.stream, 1500)
        val f = e.feederNow!!
        val opened = f.sessionsOpened
        val p2 = period(e, at = 1000)           // the player's position: behind what was read ahead
        p1.release()
        sameAs(ref, 1000, play(p2.stream, 1500), "the new composition from the playhead")
        assertSame("the same feeder", f, e.feederNow)
        assertEquals("no new session", opened, f.sessionsOpened)
        p2.release()
    }

    /** The other order: the old period released first (the feeder parked), the new one attached after. */
    @Test fun aRebuildReleasingFirstTakesTheParkedFeeder() {
        val pl = plan(); val ref = reference(pl)
        val e = MixPreview.prepared("lc#2", 1, pl, null)
        val p1 = period(e)
        play(p1.stream, 1500)
        val f = e.feederNow!!
        val opened = f.sessionsOpened
        p1.release()
        assertSame("parked, not closed", f, e.feederNow)
        val p2 = period(e, at = 1000)
        sameAs(ref, 1000, play(p2.stream, 1500), "from the playhead")
        assertEquals("no new session", opened, f.sessionsOpened)
        p2.release()
    }

    /** Both periods alive: the old one neither reads nor seeks the feeder, and its release doesn't close it. */
    @Test fun anOldPeriodNeitherReadsNorSeeksTheNewOnesFeeder() {
        val pl = plan(); val ref = reference(pl)
        val e = MixPreview.prepared("lc#3", 1, pl, null)
        val p1 = period(e)
        val read1 = play(p1.stream, 500).size / 2
        // (the new period a little before where the old one read to – it reads whole blocks, so how far varies – so the
        // feeder, a ring ahead of the new one, renders past the old one's position)
        val at2 = maxOf(500, read1 - 200)
        val p2 = period(e, at = at2.toLong())
        // (the feeder has rendered past the old period's position: were it let read, it could)
        val f = e.feederNow!!
        val end = System.currentTimeMillis() + 5000
        while (f.buffered < read1 - at2 + 50 && System.currentTimeMillis() < end) Thread.sleep(2)
        assertTrue("rendered past it: read to $read1, the new period at $at2, ${f.buffered} ahead", f.buffered >= read1 - at2 + 50)
        assertTrue("the old period reads nothing", nothing(p1.stream))
        p1.period.seekToUs(4_000_000)           // the old player seeks: not the feeder
        val a = play(p2.stream, 1000)
        sameAs(ref, at2, a, "the new period, undisturbed")
        p1.release()
        sameAs(ref, at2 + a.size / 2, play(p2.stream, 1000), "after the old one's release")
        assertTrue(!e.feederNow!!.isClosed)
        p2.release()
    }

    /** The newest released (its composition failed, say): the period before it owns the feeder again, from its own frame. */
    @Test fun theNewestReleasedGivesTheFeederBack() {
        val pl = plan(); val ref = reference(pl)
        val e = MixPreview.prepared("lc#4", 1, pl, null)
        val p1 = period(e)
        val read = play(p1.stream, 1200).size / 2
        val p2 = period(e, at = 3000)
        play(p2.stream, 300)
        p2.release()
        sameAs(ref, read, play(p1.stream, 600), "the old period again, from where it was")
        p1.release()
    }

    /** A change of structure is a new order: the old one's periods hear nothing, the new one starts fresh. */
    @Test fun anAudioChangeIsANewOrderWithAFreshFeeder() {
        val pl = plan(); val pl2 = plan(gain = 0.5f); val ref2 = reference(pl2)
        val e = MixPreview.prepared("lc#5", 1, pl, null)
        val p1 = period(e)
        play(p1.stream, 800)
        val old = e.feederNow!!
        val e2 = MixPreview.prepared("lc#5", 2, pl2, null)
        assertTrue("the old order's period hears nothing", nothing(p1.stream))
        assertTrue(old.awaitEnded(2000))
        val p2 = period(e2, at = 800)
        assertNotSame(old, e2.feederNow)
        sameAs(ref2, 800, play(p2.stream, 500), "the new order")
        p1.release(); p2.release()
    }

    /** The project left while its feeder's session renders (a slow mix): it stops at once. */
    @Test fun aProjectLeftWhileItsSessionRendersStopsIt() {
        val e = MixPreview.prepared("lc#6", 1, plan(frames = 60_000, slowMs = 50), null)
        val p1 = period(e, at = 55_000)
        val f = e.feederNow!!
        val end = System.currentTimeMillis() + 2000
        while (f.sessionsOpened == 0 && System.currentTimeMillis() < end) Thread.sleep(2)
        assertTrue("a session renders", f.sessionsOpened == 1)
        MixPreview.leave("lc#6")
        assertTrue("stopped", f.awaitEnded(2000))
        assertTrue(nothing(p1.stream))
        p1.release()
    }

    /**
     * A composition rebuilt while playing registers its seek as the sound going on (Playback.update): a new order's first
     * session – at where it plays, nothing before it – is the user's, so a pause and play on goes on with it.
     */
    @Test fun aNewOrdersFirstSessionWhilePlayingIsGoneOnWith() {
        val e = MixPreview.prepared("lc#13", 2, plan(), null)
        e.start(listOf(800_000L), MixPreview.Start(false))
        val p = period(e, at = 800)
        play(p.stream, 500)
        val f = e.feederNow!!
        val opened = f.sessionsOpened
        // (paused at 1.0 s, played on there: a start going on)
        e.start(listOf(1_000_000L), MixPreview.Start(false))
        p.period.seekToUs(1_000_000)
        play(p.stream, 200)
        assertEquals("the same session", opened, f.sessionsOpened)
        p.release()
    }

    /**
     * A composition rebuilt during a start's silence before the playhead (its pre-roll): the new period's stream is silent
     * until the playhead too, and the session the user started at the playhead goes on – nothing before it heard or
     * rendered (no echo of the click at 1.2 s; the click at 1.7 s and its echo heard).
     */
    @Test fun aRebuildDuringAStartsSilenceKeepsIt() {
        class Clicks(val from: Long) : PcmSource {
            override fun read(at: Long, frames: Int, dest: FloatArray) {
                for (k in 0 until frames) { val v = if ((from + at + k).toInt() in setOf(700, 1200)) 1f else 0f; dest[k * 2] = v; dest[k * 2 + 1] = v }
            }
        }
        class Echo : Dsp {
            private val line = FloatArray(800); private var i = 0
            override fun process(samples: FloatArray, frames: Int) { for (k in 0 until frames * 2) { val y = samples[k] + 0.5f * line[i]; line[i] = y; samples[k] = y; i = (i + 1) % line.size } }
        }
        val e = MixPreview.prepared("lc#14", 1, MixPlan(fmt, 3000, listOf(TrackPlan(1, listOf(PlannedVoice(1, 500, 2500, { from -> Clicks(from) })), { Echo() }, { 1f }))), null)
        e.start(listOf(900_000L), MixPreview.Start(true, 1500))
        val p1 = period(e, at = 900)
        val f = e.feederNow!!
        val end = System.currentTimeMillis() + 5000
        while (f.buffered == 0 && System.currentTimeMillis() < end) Thread.sleep(2)
        val opened = f.sessionsOpened
        // (rebuilt at 1.0 s, still in the pre-roll)
        e.start(listOf(1_000_000L), MixPreview.Start(false, 1500))
        val p2 = period(e, at = 1000)
        p1.release()
        val got = play(p2.stream, 1300)
        for (k in 0 until 500) assertEquals("silent before the playhead (${1000 + k})", 0f, got[k * 2], 0f)
        assertTrue("no echo of the click before the playhead", got[(1600 - 1000) * 2] < 0.5f)
        assertEquals("the click after it", 1f, got[(1700 - 1000) * 2], 1e-6f)
        assertEquals("and its echo", 0.5f, got[(2100 - 1000) * 2], 1e-6f)
        assertEquals("the user's session went on", opened, f.sessionsOpened)
        p2.release()
    }

    /** The player released: every mix stops. */
    @Test fun thePlayerReleasedStopsEveryMix() {
        val a = MixPreview.prepared("lc#7a", 1, plan(), null)
        val b = MixPreview.prepared("lc#7b", 1, plan(), null)
        val pa = period(a); val pb = period(b)
        play(pa.stream, 100); play(pb.stream, 100)
        val fa = a.feederNow!!; val fb = b.feederNow!!
        MixPreview.leaveAll()
        assertTrue(fa.awaitEnded(2000) && fb.awaitEnded(2000))
        assertTrue(nothing(pa.stream) && nothing(pb.stream))
        pa.release(); pb.release()
    }

    /** A feeder no period holds is closed after its time (its decoders and chains freed). */
    @Test fun aParkedFeederIsClosedAfterItsTime() {
        MixPreview.parkMs = 100
        val e = MixPreview.prepared("lc#8", 1, plan(), null)
        val p1 = period(e)
        play(p1.stream, 100)
        val f = e.feederNow!!
        p1.release()
        assertTrue("closed after its time", f.awaitEnded(2000))
        assertNull(e.feederNow)
    }

    /** A pure delay of [latency] frames (stereo): what it gives lags what it takes. */
    private class Delay(override val latency: Int) : Dsp {
        private val line = FloatArray(latency * 2); private var at = 0
        override fun process(samples: FloatArray, frames: Int) {
            for (k in 0 until frames * 2) { val v = line[at]; line[at] = samples[k]; samples[k] = v; at = (at + 1) % line.size }
        }
    }

    /**
     * A live change taken by the session is heard only after its chains' latency: the blocks rendered just after it still
     * carry the old value. The picture's seek back into what was rendered goes on with the session all the same (the
     * change is heard as it is while playing); the user's start there is a new session, the change in it from the start.
     */
    @Test fun aLiveChangeBehindAChainsLatencyGoesOnUnlessANewStart() {
        val bus = LiveBus("lc#10")
        val pl = MixPlan(fmt, 8000, listOf(TrackPlan(1, listOf(PlannedVoice(1, 0, 8000, { from -> Ramp(from = from) }, { 1f })), { Delay(500) }, { 1f })))
        val f = MixFeeder(pl, bus, aheadFrames = 300, block = 100, trailFrames = 3000, settleMs = 0)
        try {
            f.seek(2000, MixFeeder.Seek.START)
            val buf = FloatArray(200)
            fun readAt(from: Long, n: Int): FloatArray {
                val out = FloatArray(n * 2); var got = 0; val end = System.currentTimeMillis() + 5000
                while (got < n) { val k = f.read(from + got, minOf(100, n - got), buf); check(k >= 0); if (k == 0) { check(System.currentTimeMillis() < end); Thread.sleep(1); continue }; System.arraycopy(buf, 0, out, got * 2, k * 2); got += k }
                return out
            }
            readAt(2000, 1000)
            bus.post(LiveChange.Level("lc#10", 1, 0.5f))
            val after = readAt(3000, 2000)
            // (the core compensates the chain's latency: what is heard at v is the input at v)
            val firstHalf = (0 until 2000).first { k -> val r = ((3000 + k) % 1000) / 1000f; r > 0.01f && kotlin.math.abs(after[k * 2] - r * 0.5f) < 1e-6f }
            assertTrue("heard later than the change was taken", firstHalf > 0)
            val opened = f.sessionsOpened
            val target = 3000L + firstHalf - 1          // just before the change is heard: rendered after it was taken
            val r = (target % 1000) / 1000f
            f.seek(target)
            assertEquals("the picture's seek: what was rendered", r, readAt(target, 1)[0], 1e-6f)
            assertEquals(opened, f.sessionsOpened)
            f.seek(target, MixFeeder.Seek.START)
            assertEquals("a start: a new session plays the change from the target", r * 0.5f, readAt(target, 1)[0], 1e-6f)
            assertEquals(opened + 1, f.sessionsOpened)
        } finally { f.close() }
    }

    /**
     * A feeder that failed is never handed on: a composition rebuilt after the failure gets a fresh one (its retry doesn't
     * depend on how long a feeder is kept), and the failed one is closed when its period goes.
     */
    @Test fun aFailedFeederIsNeverHandedOn() {
        class Failing : PcmSource { override fun read(at: Long, frames: Int, dest: FloatArray) { if (at >= 300) error("decoder died"); java.util.Arrays.fill(dest, 0, frames * 2, 0.1f) } }
        val e = MixPreview.prepared("lc#11", 1, MixPlan(fmt, 3000, listOf(TrackPlan(1, listOf(PlannedVoice(1, 0, 3000, { Failing() })), null, { 1f }))), null)
        val p1 = period(e)
        val f = e.feederNow!!
        val end = System.currentTimeMillis() + 5000
        while (f.failed == null && System.currentTimeMillis() < end) { runCatching { play(p1.stream, 100, 100) }; Thread.sleep(2) }
        assertTrue("failed", f.failed != null)
        p1.release()
        assertTrue("closed with its period, not parked", f.awaitEnded(2000) && f.isClosed)
        val p2 = period(e)
        assertNotSame("a fresh feeder", f, e.feederNow)
        p2.release()
    }

    /**
     * B1: a feeder fails while its period stays; a rebuilt composition's period attaches (the failed feeder replaced by a
     * fresh one) and is released again: the period before it owns the order again – and plays from the fresh feeder, not
     * the closed one it was made with.
     */
    @Test fun aPeriodOwningAgainAfterAFailedFeederWasReplacedPlaysTheNewOne() {
        val fails = java.util.concurrent.atomic.AtomicInteger(1)
        class FailsOnce(val from: Long) : PcmSource {
            override fun read(at: Long, frames: Int, dest: FloatArray) {
                if (from + at >= 300 && fails.getAndDecrement() > 0) error("decoder died")
                for (k in 0 until frames) { val v = ((from + at + k) % 1000) / 1000f; dest[k * 2] = v; dest[k * 2 + 1] = -v }
            }
        }
        val pl = MixPlan(fmt, 6000, listOf(TrackPlan(1, listOf(PlannedVoice(1, 0, 6000, { from -> FailsOnce(from) })), null, { 1f })))
        val ref = reference(MixPlan(fmt, 6000, listOf(TrackPlan(1, listOf(PlannedVoice(1, 0, 6000, { from -> Ramp(from = from) })), null, { 1f }))))
        val e = MixPreview.prepared("lc#12", 1, pl, null)
        val p1 = period(e)
        val f = e.feederNow!!
        val end = System.currentTimeMillis() + 5000
        while (f.failed == null && System.currentTimeMillis() < end) { runCatching { play(p1.stream, 100, 100) }; Thread.sleep(2) }
        assertTrue("failed", f.failed != null)
        val p2 = period(e, at = 2000)              // P1 still there
        assertNotSame(f, e.feederNow)
        p2.release()                                // the order back to P1
        p1.period.seekToUs(1_000_000)
        val got = play(p1.stream, 500, 5000)
        sameAs(ref, 1000, got, "P1 again, from the fresh feeder")
        p1.release()
    }

    /**
     * A live change since what was rendered: a composition rebuilt for its picture seeks back into it and goes on with the
     * session – what was rendered before the change is heard as rendered, no new session (the change comes as it does
     * while playing).
     */
    @Test fun aPictureRebuildAfterALiveChangeGoesOnWithTheSession() {
        val bus = LiveBus("lc#9")
        val pl = plan()
        val e = MixPreview.prepared("lc#9", 1, pl, bus)
        val p1 = period(e)
        play(p1.stream, 1500)
        val f = e.feederNow!!
        val opened = f.sessionsOpened
        bus.post(LiveChange.Level("lc#9", 1, 0.5f))
        val p2 = period(e, at = 1000)
        p1.release()
        val got = play(p2.stream, 300)
        assertEquals("no new session", opened, f.sessionsOpened)
        val ref = reference(pl)
        assertEquals("rendered before the change: as it was", ref[1000 * 2 + 2], got[2], 1e-6f)
        p2.release()
    }
}
