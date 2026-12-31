package se.gendut.klipp.engine.mix

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.trackselection.FixedTrackSelection
import androidx.media3.exoplayer.upstream.DefaultAllocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteOrder
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows

/**
 * F68 step 6: the preview's Media3 source over the feeder – the period's contract with the composition player (its
 * positions clamped as the merged silence clamps them, its length the item's), and the samples: the format first, then
 * float PCM stamped by its frames, the same audio as a render from the start; a peek doesn't move on; the end. A start
 * registered by the player ([MixPreview.Entry.start]) takes its own seeks only: a new session at the playhead, silent
 * before it if moved back – nothing before the playhead heard or rendered.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MixMediaSourceTest {
    private val fmt = TrackFormat(1000, 2)

    /** Clicks at voice frames [at] over a low hum, opened at voice frame [from]. */
    private class Clicks(val at: Set<Int>, val from: Long = 0) : PcmSource {
        override fun read(at: Long, frames: Int, dest: FloatArray) {
            for (k in 0 until frames) { val v = if ((from + at + k).toInt() in this.at) 1f else 0.01f; dest[k * 2] = v; dest[k * 2 + 1] = -v }
        }
    }

    private fun plan() = MixPlan(fmt, 3000, listOf(TrackPlan(1, listOf(PlannedVoice(1, 500, 2500, { from -> Clicks(setOf(100, 1200), from) })), null, { 0.5f })))

    /** A start registered with the player's seeks [us] (µs): a new one, silent until timeline frame [until] (−1: none). */
    private fun MixPreview.Entry.starts(us: List<Long>, until: Long, fresh: Boolean = true) = start(us, MixPreview.Start(fresh, until))

    private fun reference(p: MixPlan): FloatArray {
        val out = FloatArray(p.totalFrames.toInt() * 2)
        MixSession.open(p).use { s -> val b = FloatArray(2 * 1024); var f = 0L; while (f < p.totalFrames) { val n = minOf(1024L, p.totalFrames - f).toInt(); s.render(f, n, b); System.arraycopy(b, 0, out, f.toInt() * 2, n * 2); f += n } }
        return out
    }

    private fun period(entry: MixPreview.Entry): Pair<MediaPeriod, SampleStream> {
        val src = MixMediaSource(entry, entry.durationUs, MediaItem.Builder().setUri(entry.uri).build())
        val p = src.createPeriod(MediaSource.MediaPeriodId(Any()), DefaultAllocator(true, 1024), 0)
        p.prepare(object : MediaPeriod.Callback {
            override fun onPrepared(mediaPeriod: MediaPeriod) {}
            override fun onContinueLoadingRequested(source: MediaPeriod) {}
        }, 0)
        val streams = arrayOfNulls<SampleStream>(1)
        val sel: Array<ExoTrackSelection?> = arrayOf(FixedTrackSelection(p.trackGroups[0], 0))
        val start = p.selectTracks(sel, booleanArrayOf(false), streams, booleanArrayOf(false), 0)
        assertEquals(0L, start)
        return p to streams[0]!!
    }

    /** Reads from the stream as the renderer does (polling), until [frames] frames or the end. */
    private fun play(s: SampleStream, frames: Int): Pair<FloatArray, List<Long>> {
        val out = ArrayList<Float>(); val times = ArrayList<Long>()
        val holder = FormatHolder()
        val buf = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
        val end = System.currentTimeMillis() + 10_000
        while (out.size < frames * 2) {
            buf.clear()
            when (s.readData(holder, buf, 0)) {
                C.RESULT_FORMAT_READ -> continue
                C.RESULT_NOTHING_READ -> { check(System.currentTimeMillis() < end) { "nothing came" }; Thread.sleep(1); continue }
                C.RESULT_BUFFER_READ -> {
                    if (buf.isEndOfStream) break
                    times += buf.timeUs
                    val d = buf.data!!; d.flip(); val fb = d.order(ByteOrder.nativeOrder()).asFloatBuffer()
                    while (fb.hasRemaining()) out += fb.get()
                }
            }
        }
        return out.toFloatArray() to times
    }

    @Test fun itPlaysTheMixStampedByItsFrames() {
        val p = plan()
        val ref = reference(p)
        val e = MixPreview.prepared("p#1", 1, p, null)
        try {
            val (period, s) = period(e)
            val holder = FormatHolder()
            assertEquals(C.RESULT_FORMAT_READ, s.readData(holder, DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL), 0))
            assertEquals(C.ENCODING_PCM_FLOAT, holder.format!!.pcmEncoding); assertEquals(1000, holder.format!!.sampleRate); assertEquals(2, holder.format!!.channelCount)
            val (got, times) = play(s, 3000)
            assertEquals(ref.size, got.size)
            for (i in ref.indices) assertEquals("sample $i", ref[i], got[i], 0f)
            assertEquals("stamped by frames", 0L, times.first())
            assertTrue(times.zipWithNext().all { (a, b) -> b > a })
            // (the end: end of stream, everything buffered)
            val eos = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
            assertEquals(C.RESULT_BUFFER_READ, s.readData(holder, eos, 0)); assertTrue(eos.isEndOfStream)
            assertEquals(C.TIME_END_OF_SOURCE, period.bufferedPositionUs)
            assertTrue(!period.isLoading)
        } finally { MixPreview.leave("p#1") }
    }

    /** Positions are clamped as the merged silence clamps them (0…its length), and a seek plays from there. */
    @Test fun aSeekIsClampedAsTheSilencesAndPlaysFromThere() {
        val p = plan()
        val ref = reference(p)
        val e = MixPreview.prepared("p#2", 1, p, null)
        try {
            val (period, s) = period(e)
            assertEquals(3_000_000L, e.durationUs)
            assertEquals(0L, period.seekToUs(-5))
            assertEquals(3_000_000L, period.seekToUs(9_000_000))
            assertEquals(3_000_000L, period.getAdjustedSeekPositionUs(9_000_000, SeekParameters.EXACT))
            assertEquals(1_700_000L, period.seekToUs(1_700_000))
            s.readData(FormatHolder(), DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL), 0)  // (the format)
            val (got, times) = play(s, 500)
            assertEquals(1_700_000L, times.first())
            for (i in 0 until 1000) assertEquals("sample $i", ref[1700 * 2 + i], got[i], 0f)
        } finally { MixPreview.leave("p#2") }
    }

    /** A peek gives the samples without moving on (the next read gives them again). */
    @Test fun aPeekDoesntMoveOn() {
        val e = MixPreview.prepared("p#3", 1, plan(), null)
        try {
            val (_, s) = period(e)
            val h = FormatHolder()
            s.readData(h, DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL), 0)
            val a = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
            val end = System.currentTimeMillis() + 5000
            while (s.readData(h, a, SampleStream.FLAG_PEEK) == C.RESULT_NOTHING_READ) { check(System.currentTimeMillis() < end); Thread.sleep(1); a.clear() }
            val b = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
            assertEquals(C.RESULT_BUFFER_READ, s.readData(h, b, 0))
            assertEquals(a.timeUs, b.timeUs)
        } finally { MixPreview.leave("p#3") }
    }

    /** A block kept by a peek isn't given once the project is left (peek → leave → read): nothing of it is heard. */
    @Test fun aPeekedBlockIsntGivenAfterTheProjectIsLeft() {
        val e = MixPreview.prepared("p#5", 1, plan(), null)
        val (_, s) = period(e)
        val h = FormatHolder()
        s.readData(h, DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL), 0)
        val a = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
        val end = System.currentTimeMillis() + 5000
        while (s.readData(h, a, SampleStream.FLAG_PEEK) == C.RESULT_NOTHING_READ) { check(System.currentTimeMillis() < end); Thread.sleep(1); a.clear() }
        MixPreview.leave("p#5")
        val b = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
        assertEquals("the peeked block after leaving", C.RESULT_NOTHING_READ, s.readData(h, b, 0))
        assertTrue(!s.isReady)
    }

    /**
     * A period made for an order already let go (the project left while the player still played it): it threw on the
     * player's own thread, where nothing caught it, and the app died (seen on a phone: a voice-over stopped by a project
     * switch). It plays silence to its end instead.
     */
    @Test fun aPeriodOfAnOrderLetGoIsSilentNotACrash() {
        val e = MixPreview.prepared("p#6", 1, plan(), null)
        MixPreview.leave("p#6")
        val (p, s) = period(e)
        assertTrue(s.isReady)
        assertEquals(C.TIME_END_OF_SOURCE, p.bufferedPositionUs)
        val (got, _) = play(s, 3000)
        assertEquals(3000 * 2, got.size)
        assertTrue("silence", got.all { it == 0f })
    }

    private fun readFrom(s: SampleStream, frames: Int): FloatArray {
        s.readData(FormatHolder(), DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL), SampleStream.FLAG_REQUIRE_FORMAT)
        return play(s, frames).first
    }

    private fun assertSilentUntil(got: FloatArray, from: Int, until: Int, ref: FloatArray, what: String) {
        for (i in 0 until (until - from) * 2) assertEquals("$what: before the playhead, sample $i", 0f, got[i], 0f)
        for (i in (until - from) * 2 until got.size) assertEquals("$what: from the playhead, sample $i", ref[from * 2 + i], got[i], 0f)
    }

    /**
     * A start moved back before the playhead (the picture's or a rendered piece's edge): silence until the playhead, then
     * the mix as it is from there.
     */
    @Test fun aStartBeforeThePlayheadIsSilentUntilIt() {
        val p = plan(); val ref = reference(p)
        val e = MixPreview.prepared("p#6", 1, p, null)
        try {
            val (period, s) = period(e)
            e.starts(listOf(900_000L), 1500)   // the playhead at 1.5 s, the start's seek to 0.9 s
            assertEquals(900_000L, period.seekToUs(900_000))
            assertSilentUntil(readFrom(s, 1000), 900, 1500, ref, "the start")
            assertTrue("the click at 1.2 s (before the playhead) is there to be silenced", ref[1200 * 2] != 0f)
        } finally { MixPreview.leave("p#6") }
    }

    /** The start's seek comes late (its operation is known, not timed): it still takes the silence. */
    @Test fun aLateStartSeekStillTakesItsSilence() {
        val p = plan(); val ref = reference(p)
        val e = MixPreview.prepared("p#7", 1, p, null)
        try {
            val (period, s) = period(e)
            e.starts(listOf(900_000L), 1500)
            Thread.sleep(500)
            period.seekToUs(900_000)
            assertSilentUntil(readFrom(s, 1000), 900, 1500, ref, "a start seek 500 ms late")
        } finally { MixPreview.leave("p#7") }
    }

    /**
     * The start's silence is the start's: a picture's seek during it (a stall's frame on, a pick) keeps it – nothing
     * before the playhead is heard – and the next start replaces it (a new place: from there, no silence).
     */
    @Test fun aStartsSilenceHoldsThroughThePicturesSeeksUntilTheNextStart() {
        val p = plan(); val ref = reference(p)
        val e = MixPreview.prepared("p#8", 1, p, null)
        try {
            val (period, s) = period(e)
            e.starts(listOf(900_000L), 1500)
            period.seekToUs(900_000)
            period.seekToUs(1_000_000)              // the picture's, during the silence
            assertSilentUntil(readFrom(s, 1000), 1000, 1500, ref, "a picture's seek inside the silence")
            // (a seek that isn't the start's – a paused pick on its way – doesn't end the start registered after it)
            e.starts(listOf(900_000L), 1500)
            period.seekToUs(800_000)
            period.seekToUs(900_000)
            assertSilentUntil(readFrom(s, 1000), 900, 1500, ref, "the start after a pick in flight")
            // the next start, at a new place with no silence: from there
            e.starts(listOf(700_000L), -1)
            period.seekToUs(700_000)
            val got = readFrom(s, 500)
            for (i in got.indices) assertEquals("the next start, sample $i", ref[700 * 2 + i], got[i], 0f)
        } finally { MixPreview.leave("p#8") }
    }

    /** The player's millisecond on and back: both seeks are the start's and keep its silence. */
    @Test fun theStartsMillisecondOnAndBackBothKeepItsSilence() {
        val p = plan(); val ref = reference(p)
        val e = MixPreview.prepared("p#9", 1, p, null)
        try {
            val (period, s) = period(e)
            e.starts(listOf(901_000L, 900_000L), 1500)
            period.seekToUs(901_000)
            period.seekToUs(900_000)
            assertSilentUntil(readFrom(s, 1000), 900, 1500, ref, "on and back")
        } finally { MixPreview.leave("p#9") }
    }

    /**
     * The player dropped the start's millisecond on (a seek to the millisecond it already stands at): only the target
     * arrives – it still takes the silence; and a user's seek after it doesn't inherit it.
     */
    @Test fun theStartsTargetAloneStillTakesItsSilence() {
        val p = plan(); val ref = reference(p)
        val e = MixPreview.prepared("p#11", 1, p, null)
        try {
            val (period, s) = period(e)
            e.starts(listOf(901_000L, 900_000L), 1500)
            period.seekToUs(900_000)              // the millisecond on never came
            assertSilentUntil(readFrom(s, 1000), 900, 1500, ref, "the target alone")
            e.starts(listOf(700_000L), -1)
            period.seekToUs(700_000)
            val after = readFrom(s, 300)
            for (i in after.indices) assertEquals("a user's seek after it, sample $i", ref[700 * 2 + i], after[i], 0f)
        } finally { MixPreview.leave("p#11") }
    }

    /** Neither seek of the pair arrived (the player stood at the target already): silent from the start all the same. */
    @Test fun neitherOfThePairArrivedStillSilentAtTheStart() {
        val p = plan(); val ref = reference(p)
        val e = MixPreview.prepared("p#12", 1, p, null)
        try {
            val (period, s) = period(e)
            period.seekToUs(900_000)
            e.starts(listOf(901_000L, 900_000L), 1500)
            assertSilentUntil(readFrom(s, 1000), 900, 1500, ref, "no seek of the pair")
        } finally { MixPreview.leave("p#12") }
    }

    /** The start's seek dropped (the player stood there already): a stream exactly at the start takes its silence on reading. */
    @Test fun aDroppedStartSeekStillTakesItsSilenceAtTheStart() {
        val p = plan(); val ref = reference(p)
        val e = MixPreview.prepared("p#10", 1, p, null)
        try {
            val (period, s) = period(e)
            period.seekToUs(900_000)              // standing there, paused, nothing read yet
            e.starts(listOf(900_000L), 1500)   // the start's seek to the same place: the player drops it
            assertSilentUntil(readFrom(s, 1000), 900, 1500, ref, "a dropped seek")
        } finally { MixPreview.leave("p#10") }
    }

    /**
     * Nothing before the playhead is computed for a start moved back before it: the track's echo of a click before the
     * playhead (1.2 s, the playhead 1.5 s, the start's seek 0.9 s) is never heard after it – the session starts at the
     * playhead with no history – while a click after it echoes.
     */
    @Test fun aStartBeforeThePlayheadComputesNothingBeforeIt() {
        class Echo(val d: Int) : Dsp {
            private val line = FloatArray(d * 2); private var i = 0
            override fun process(samples: FloatArray, frames: Int) { for (k in 0 until frames * 2) { val y = samples[k] + 0.5f * line[i]; line[i] = y; samples[k] = y; i = (i + 1) % line.size } }
        }
        val p = MixPlan(fmt, 3000, listOf(TrackPlan(1, listOf(PlannedVoice(1, 500, 2500, { from -> Clicks(setOf(700, 1200), from) })), { Echo(400) }, { 1f })))
        val e = MixPreview.prepared("p#13", 1, p, null)
        try {
            val (period, s) = period(e)
            e.starts(listOf(900_000L), 1500)
            period.seekToUs(900_000)
            val got = readFrom(s, 1500)
            for (f in 900 until 1500) assertEquals("silent before the playhead ($f)", 0f, got[(f - 900) * 2], 0f)
            // (the click at 1.2 s would echo at 1.6 s: not heard; the click at 1.7 s is, and its echo at 2.1 s)
            assertTrue("no echo of the click before the playhead: ${got[(1600 - 900) * 2]}", got[(1600 - 900) * 2] < 0.5f)
            assertTrue("the click after the playhead", got[(1700 - 900) * 2] > 0.9f)
            assertTrue("and its echo", got[(2100 - 900) * 2] > 0.45f)
        } finally { MixPreview.leave("p#13") }
    }

    /**
     * A stream silent until the playhead that loses its order's feeder for a moment (another composition attached and
     * released) and owns it again keeps the start at the playhead: nothing before it computed (no echo of the click at 1.2 s).
     */
    @Test fun aStreamOwningAgainDuringItsSilenceKeepsTheStartAtThePlayhead() {
        class Echo(val d: Int) : Dsp {
            private val line = FloatArray(d * 2); private var i = 0
            override fun process(samples: FloatArray, frames: Int) { for (k in 0 until frames * 2) { val y = samples[k] + 0.5f * line[i]; line[i] = y; samples[k] = y; i = (i + 1) % line.size } }
        }
        val p = MixPlan(fmt, 3000, listOf(TrackPlan(1, listOf(PlannedVoice(1, 500, 2500, { from -> Clicks(setOf(700, 1200), from) })), { Echo(400) }, { 1f })))
        val e = MixPreview.prepared("p#15", 1, p, null)
        try {
            val (period, s) = period(e)
            e.starts(listOf(900_000L), 1500)
            period.seekToUs(900_000)
            // (before it read anything – still in its silence – another composition attaches and is released again)
            val other = Any(); e.attach(other); e.detach(other)
            val got = readFrom(s, 1500)
            for (f in 900 until 1500) assertEquals("silent before the playhead ($f)", 0f, got[(f - 900) * 2], 0f)
            assertTrue("no echo of the click before the playhead: ${got[(1600 - 900) * 2]}", got[(1600 - 900) * 2] < 0.5f)
            assertTrue("the click after the playhead", got[(1700 - 900) * 2] > 0.9f)
        } finally { MixPreview.leave("p#15") }
    }

    /**
     * A start that isn't a new one (a pause and play on near an edge: moved back before the playhead) keeps the session:
     * silent until the playhead, and from it what was rendered – its history with it.
     */
    @Test fun aStartThatIsntNewGoesOnWithTheSession() {
        val p = plan(); val ref = reference(p)
        val e = MixPreview.prepared("p#14", 1, p, null)
        try {
            val (period, s) = period(e)
            // (the user's start at 0, played on to 1.8 s)
            e.starts(listOf(0L), -1)
            period.seekToUs(0)
            readFrom(s, 1800)
            val f = e.feederNow!!
            val opened = f.sessionsOpened
            e.starts(listOf(900_000L), 1500, fresh = false)
            period.seekToUs(900_000)
            assertSilentUntil(readFrom(s, 1000), 900, 1500, ref, "a start going on")
            assertEquals("the same session", opened, f.sessionsOpened)
            // (and a new one isn't: a session at the playhead)
            e.starts(listOf(900_000L), 1500)
            period.seekToUs(900_000)
            assertSilentUntil(readFrom(s, 1000), 900, 1500, ref, "a new start")
            assertEquals("a new session", opened + 1, f.sessionsOpened)
        } finally { MixPreview.leave("p#14") }
    }

    /** The period released, or the project left: its feeder is closed and a read hears nothing. */
    @Test fun leavingTheProjectStopsTheMix() {
        val e = MixPreview.prepared("p#4", 1, plan(), null)
        val (period, s) = period(e)
        MixPreview.leave("p#4")
        val buf = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
        s.readData(FormatHolder(), buf, 0)
        buf.clear()
        val r = s.readData(FormatHolder(), buf, 0)
        assertTrue("after leaving: nothing ($r)", r == C.RESULT_NOTHING_READ || (r == C.RESULT_BUFFER_READ && buf.isEndOfStream))
        assertTrue(MixPreview.entryOf(e.uri) == null)
        try { e.attach(Any()); org.junit.Assert.fail("attached to a left mix") } catch (x: IllegalStateException) {}
        (MixMediaSource(e, e.durationUs, MediaItem.EMPTY)).releasePeriod(period)
    }

    private fun SampleStream.take(flags: Int = 0): DecoderInputBuffer {
        val b = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
        var result = readData(FormatHolder(), b, flags)
        val deadline = System.nanoTime() + 5_000_000_000L
        while (result != C.RESULT_BUFFER_READ && System.nanoTime() < deadline) {
            Thread.sleep(2)
            result = readData(FormatHolder(), b, flags)
        }
        assertEquals(C.RESULT_BUFFER_READ, result)
        return b
    }

    private fun assertSilence(b: DecoderInputBuffer, us: Long, frames: Int) {
        assertEquals(us, b.timeUs)
        val data = b.data!!
        assertEquals(frames * 2 * 4, data.position())
        val view = data.duplicate().order(ByteOrder.nativeOrder())
        view.flip()
        while (view.hasRemaining()) assertEquals(0f, view.float, 0f)
    }

    private fun assertPeekAndOmit(s: SampleStream, us: Long, frames: Int) {
        val peek = SampleStream.FLAG_PEEK
        val omit = SampleStream.FLAG_OMIT_SAMPLE_DATA
        assertSilence(s.take(peek), us, frames)
        for (flags in listOf(peek or omit, omit)) {
            val b = s.take(flags)
            assertEquals(us, b.timeUs)
            assertEquals(0, b.data?.position() ?: 0)
        }
    }

    @Test fun onlyTheOwnerThrowsTheFeedersFailure() {
        val gate = CountDownLatch(1)
        val error = IllegalStateException("broken gain")
        val broken = MixPlan(fmt, 3000, listOf(TrackPlan(1,
            listOf(PlannedVoice(1, 500, 2500, { from -> Clicks(emptySet(), from) })),
            null, { check(gate.await(10, TimeUnit.SECONDS)); throw error })))
        val e = MixPreview.prepared("p#6", 1, broken, null)
        try {
            val (p1, old) = period(e)
            val firstFeeder = requireNotNull(e.ownedBy(p1)).second
            val (p2, owner) = period(e)
            assertNull(e.ownedBy(p1))
            val feeder = e.ownedBy(p2)!!.second
            assertSame(firstFeeder, feeder)
            assertEquals(0L, p1.bufferedPositionUs)
            gate.countDown()
            assertTrue(feeder.awaitEnded(5_000))
            val reported = assertThrows(IOException::class.java) { owner.maybeThrowError() }
            assertSame(error, reported.cause)
            old.maybeThrowError()
        } finally {
            gate.countDown()
            MixPreview.leave("p#6")
        }
    }

    @Test fun anOrphanPeeksAndOmitsWithoutShifting() {
        val e = MixPreview.prepared("p#6", 1, plan(), null)
        MixPreview.leave("p#6")
        val (_, s) = period(e)
        assertEquals(C.RESULT_FORMAT_READ,
            s.readData(FormatHolder(), DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL), 0))
        assertPeekAndOmit(s, 0, 1024)
        assertSilence(s.take(), 1_024_000, 1024)
    }

    @Test fun preRollPeeksAndOmitsWithoutShifting() {
        val e = MixPreview.prepared("p#6", 1, plan(), null)
        try {
            val (p, s) = period(e)
            e.starts(listOf(900_000L), 1500)
            p.seekToUs(900_000)
            assertEquals(C.RESULT_FORMAT_READ,
                s.readData(FormatHolder(), DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL), 0))
            assertPeekAndOmit(s, 900_000, 600)
            assertEquals(1_500_000L, s.take().timeUs)
        } finally { MixPreview.leave("p#6") }
    }

    @Test fun startHereDropsSilenceEndingAtTheStart() {
        val e = MixPreview.prepared("p#6", 1, plan(), null)
        try {
            e.starts(listOf(900_000L), 900)
            assertNull(e.startHere(899))
            assertEquals(-1L, e.startHere(900)!!.silentUntil)
            assertNull(e.startHere(900))
            e.starts(listOf(900_000L), 901)
            assertEquals(901L, e.startHere(900)!!.silentUntil)
        } finally { MixPreview.leave("p#6") }
    }
}
