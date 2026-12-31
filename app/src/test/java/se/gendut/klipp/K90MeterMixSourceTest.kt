package se.gendut.klipp

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Timeline
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.LoadingInfo
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.drm.DefaultDrmSessionManagerProvider
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.trackselection.FixedTrackSelection
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.mix.MixMediaSource
import se.gendut.klipp.engine.mix.MixPlan
import se.gendut.klipp.engine.mix.MixPreview
import se.gendut.klipp.engine.mix.MixSourceFactory
import se.gendut.klipp.engine.mix.PcmSource
import se.gendut.klipp.engine.mix.PlannedVoice
import se.gendut.klipp.engine.mix.StallTest
import se.gendut.klipp.engine.mix.TrackFormat
import se.gendut.klipp.engine.mix.TrackPlan
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The continuous mix's source beyond plain playing (MixMediaSourceTest, MixLifecycleTest): what the player asks around it
 * – its timeline, chosen tracks, reads that only look or only skip – and what it is told when the mix waits, fails, is
 * another period's or is gone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class K90MeterMixSourceTest {
    private val ctx: Context get() = RuntimeEnvironment.getApplication()

    @After fun clean() { MixPreview.leaveAll(); StallTest.mode = StallTest.OFF; StallTest.times = 0; StallTest.atUs = 0 }

    /** A ramp over each second; [before] runs ahead of every block read. */
    private fun plan(frames: Long = 3000, version: Long = 0, rate: Int = 1000, before: () -> Unit = {}) = MixPlan(
        TrackFormat(rate, 2), frames,
        listOf(TrackPlan(1, listOf(PlannedVoice(1, 0, frames, { from ->
            object : PcmSource {
                override fun read(at: Long, frames: Int, dest: FloatArray) {
                    before()
                    for (k in 0 until frames) { dest[k * 2] = ramp(from + at + k); dest[k * 2 + 1] = 0f }
                }
            }
        })), null, { 1f })),
        version = version,
    )
    private fun ramp(frame: Long) = (frame % 1000) / 1000f

    private fun item(e: MixPreview.Entry) = MediaItem.Builder().setUri(e.uri).build()

    private class P(val source: MixMediaSource, val period: MediaPeriod) {
        val streams = arrayOfNulls<SampleStream>(1)
        val stream get() = streams[0]!!
        fun choose(on: Boolean, retain: Boolean, atUs: Long): Pair<Long, Boolean> {
            val reset = booleanArrayOf(false)
            val chosen: Array<ExoTrackSelection?> = arrayOf(if (on) FixedTrackSelection(period.trackGroups[0], 0) else null)
            return period.selectTracks(chosen, booleanArrayOf(retain), streams, reset, atUs) to reset[0]
        }
        fun release() = source.releasePeriod(period)
    }

    private fun bare(e: MixPreview.Entry): P {
        val s = MixMediaSource(e, e.durationUs, item(e))
        return P(s, s.createPeriod(MediaSource.MediaPeriodId(Any()), DefaultAllocator(true, 1024), 0))
    }

    /** A period of [e] with its stream at [atUs], the format already given. */
    private fun period(e: MixPreview.Entry, atUs: Long = 0) = bare(e).also { p ->
        p.choose(on = true, retain = false, atUs)
        assertEquals(C.RESULT_FORMAT_READ, p.stream.readData(FormatHolder(), buffer(), 0))
    }

    private fun buffer(mode: Int = DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL) = DecoderInputBuffer(mode)

    private fun until(what: String, ok: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (!ok()) { check(System.nanoTime() < end) { "still waiting: $what" }; Thread.sleep(1) }
    }

    /** The next buffer, once there is one; a read without the samples gets a buffer that couldn't take any. */
    private fun next(s: SampleStream, flags: Int = 0): DecoderInputBuffer {
        val b = buffer(if (flags and SampleStream.FLAG_OMIT_SAMPLE_DATA != 0) DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DISABLED else DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
        until("a buffer") { b.clear(); s.readData(FormatHolder(), b, flags) == C.RESULT_BUFFER_READ }
        return b
    }
    private fun samples(b: DecoderInputBuffer): List<Float> { b.flip(); val f = b.data!!.order(ByteOrder.nativeOrder()).asFloatBuffer(); return List(f.remaining()) { f.get(it) } }

    // ---- the source

    @Test fun theSourceTellsItsLengthAndItsItemEachTimeItIsPrepared() {
        val e = MixPreview.prepared("k90-timeline", 1, plan(), null)
        val source = MixMediaSource(e, e.durationUs, item(e))
        val renamed = item(e).buildUpon().setMediaId("renamed").build()
        assertTrue(source.canUpdateMediaItem(renamed))
        source.updateMediaItem(renamed)
        val told = ArrayList<Timeline>()
        val caller = MediaSource.MediaSourceCaller { _, t -> told += t }
        val meter = DefaultBandwidthMeter.Builder(ctx).build()
        repeat(2) { source.prepareSource(caller, PlayerId.UNSET, meter); source.maybeThrowSourceInfoRefreshError(); source.releaseSource(caller) }
        assertEquals(2, told.size)
        for (t in told) {
            val w = t.getWindow(0, Timeline.Window())
            assertEquals(3_000_000L, w.durationUs)
            assertTrue(w.isSeekable && !w.isDynamic)
            assertEquals(renamed, w.mediaItem)
        }
        assertNull("a source alone holds no feeder", e.feederNow)
    }

    @Test fun theFactoryKnowsTheMixFromFiles() {
        val factory = MixSourceFactory(ctx)
        assertSame(factory, factory.setDrmSessionManagerProvider(DefaultDrmSessionManagerProvider()))
        assertSame(factory, factory.setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy()))
        assertTrue(C.CONTENT_TYPE_OTHER in factory.supportedTypes)
        val e = MixPreview.prepared("k90-factory", 4, plan(), null)
        val mix = factory.createMediaSource(item(e))
        assertTrue(mix is MixMediaSource)
        assertEquals(item(e), mix.mediaItem)
        val file = MediaItem.fromUri("file:///m/film.mp4")
        assertTrue(factory.createMediaSource(file).let { it !is MixMediaSource && it.mediaItem == file })
        MixPreview.leave("k90-factory")
        assertThrows("a mix that is gone is no file to look for", IllegalStateException::class.java) { factory.createMediaSource(item(e)) }
        assertTrue("an item without an address", runCatching { factory.createMediaSource(MediaItem.EMPTY) }.isFailure)
    }

    @Test fun anOrderIsFoundByItsWholeAddressOnly() {
        val e = MixPreview.prepared("projekt 1#2/ö", 7, plan(), null)
        assertSame(e, MixPreview.entryOf(e.uri))
        for (u in listOf("klippmix:nowhere", "klippmix://unknown/7", "klippmix://unknown", "klippmix://unknown/seven")) assertNull(u, MixPreview.entryOf(Uri.parse(u)))
        assertNull("an earlier order of it", MixPreview.entryOf(e.uri.buildUpon().path("6").build()))
        val newer = MixPreview.prepared("projekt 1#2/ö", 8, plan(), null)
        assertTrue("replaced: closed", e.isClosed && !newer.isClosed)
        assertNull(MixPreview.entryOf(e.uri))
        assertSame(newer, MixPreview.entryOf(newer.uri))
    }

    // ---- the period

    @Test fun tracksAreChosenKeptReplacedAndLeft() {
        val e = MixPreview.prepared("k90-tracks", 1, plan(), null)
        val p = bare(e)
        assertEquals("nothing chosen: only the place, inside the mix", 3_000_000L to false, p.choose(on = false, retain = false, 9_000_000))
        assertNull(p.streams[0])
        assertEquals("nothing to wait for", C.TIME_END_OF_SOURCE, p.period.bufferedPositionUs)
        assertFalse(p.period.isLoading)
        assertEquals(500_000L to true, p.choose(on = true, retain = false, 500_000))
        val first = p.stream
        assertEquals("kept: no reset", 500_000L to false, p.choose(on = true, retain = true, 500_000))
        assertSame(first, p.stream)
        assertEquals("not to be kept: a new one", 700_000L to true, p.choose(on = true, retain = false, 700_000))
        assertNotSame(first, p.stream)
        p.stream.readData(FormatHolder(), buffer(), 0)
        assertEquals(700_000L, next(p.stream).timeUs)
        p.choose(on = false, retain = true, 700_000)
        assertNull("left", p.streams[0])
        // the player's other questions: the mix fills itself, and never jumps by its own accord
        p.period.maybeThrowPrepareError(); p.period.discardBuffer(0, false); p.period.reevaluateBuffer(0)
        assertFalse(p.period.continueLoading(LoadingInfo.Builder().setPlaybackPositionUs(0).build()))
        assertEquals(C.TIME_UNSET, p.period.readDiscontinuity())
        assertEquals(p.period.bufferedPositionUs, p.period.nextLoadPositionUs)
        p.release()
    }

    @Test fun aReadWithoutSamplesMovesOnAndTheNextIsRightAfterIt() {
        val p = period(MixPreview.prepared("k90-omit", 1, plan(), null))
        val look = SampleStream.FLAG_OMIT_SAMPLE_DATA
        assertEquals("a look moves nothing", 0L, next(p.stream, look or SampleStream.FLAG_PEEK).timeUs)
        val skipped = next(p.stream, look)
        assertEquals(0L, skipped.timeUs)
        assertNull(skipped.data)
        val b = next(p.stream)
        assertTrue("moved on: ${b.timeUs}", b.timeUs > 0 && b.isKeyFrame)
        assertEquals("the sound of its own time", ramp(b.timeUs / 1000), samples(b).first(), 1e-6f)
        p.release()
    }

    @Test fun skippingCountsBlocksForwardAndNeverBack() {
        val p = period(MixPreview.prepared("k90-skip", 1, plan(), null))
        assertEquals(2, p.stream.skipData(2_048_000))
        assertEquals("it stands there", 2_048_000L, next(p.stream, SampleStream.FLAG_PEEK).timeUs)
        assertEquals(0, p.stream.skipData(100_000))
        assertEquals(100_000L, next(p.stream).timeUs)
        p.stream.skipData(99_000_000)
        assertTrue("past the end: the end", next(p.stream).isEndOfStream)
        assertTrue(p.stream.isReady)
        p.release()
    }

    @Test fun theSilenceOfAnOrderLetGoCanBeLookedAtAndSkippedToo() {
        val e = MixPreview.prepared("k90-gone", 1, plan(), null)
        MixPreview.leave("k90-gone")
        val p = period(e)
        assertFalse(p.period.isLoading)
        p.stream.maybeThrowError()
        val look = SampleStream.FLAG_OMIT_SAMPLE_DATA
        assertEquals(0L, next(p.stream, look or SampleStream.FLAG_PEEK).timeUs)
        next(p.stream, look).let { assertEquals(0L, it.timeUs); assertNull(it.data) }
        assertEquals("a block further on", 1_024_000L, next(p.stream).timeUs)
        assertEquals(2_900_000L, p.period.seekToUs(2_900_000))
        assertEquals("no longer than the mix", List(200) { 0f }, samples(next(p.stream)))
        assertTrue(next(p.stream).isEndOfStream)
        p.release(); p.release()
    }

    @Test fun theSilenceBeforeThePlayheadCanBeLookedAtAndSkippedToo() {
        val e = MixPreview.prepared("k90-silence", 1, plan(), null)
        e.start(listOf(900_000L), MixPreview.Start(true, 1500))
        val p = period(e, atUs = 900_000)
        assertTrue("silence needs no mix", p.stream.isReady)
        assertTrue("it is there already", p.period.bufferedPositionUs.let { it == C.TIME_END_OF_SOURCE || it >= 1_500_000 })
        val look = SampleStream.FLAG_OMIT_SAMPLE_DATA
        assertEquals(900_000L, next(p.stream, look or SampleStream.FLAG_PEEK).timeUs)
        next(p.stream, look).let { assertEquals(900_000L, it.timeUs); assertNull(it.data) }
        val b = next(p.stream)
        assertEquals("the mix from the playhead", 1_500_000L, b.timeUs)
        assertEquals(ramp(1500), samples(b).first(), 1e-6f)
        p.release()
    }

    // ---- waiting, failing, not one's own

    @Test fun aMixNotRenderedYetIsWaitedForNotEnded() {
        val gate = CountDownLatch(1)
        val e = MixPreview.prepared("k90-waits", 1, plan { gate.await(30, TimeUnit.SECONDS) }, null)
        assertFalse("no feeder, nothing waits", e.waiting)
        try {
            val p = period(e, atUs = 400_000)
            assertTrue(e.waiting && MixPreview.anyWaiting)
            assertFalse(p.stream.isReady)
            assertTrue(p.period.isLoading)
            assertEquals(400_000L, p.period.bufferedPositionUs)
            assertEquals(C.RESULT_NOTHING_READ, p.stream.readData(FormatHolder(), buffer(), 0))
            gate.countDown()
            until("the mix") { p.stream.isReady }
            assertFalse(MixPreview.anyWaiting)
            assertTrue(p.period.bufferedPositionUs > 400_000)
            assertEquals(400_000L, next(p.stream).timeUs)
        } finally { gate.countDown() }
    }

    @Test fun aFailureIsThrownToThePlayerSaidOnceAndTheNextTryIsFresh() {
        val broken = AtomicBoolean(true)
        val e = MixPreview.prepared("k90-fails", 1, plan { if (broken.get()) error("decoder died") }, null)
        val said = CopyOnWriteArrayList<Pair<Long, Boolean>>()
        e.onFailure = { gen, why -> said += gen to (why != null) }
        assertEquals(0L, e.currentFeederGen())
        val p = period(e)
        p.stream.maybeThrowError()
        until("the failure") { said.size == 2 }
        assertEquals("a fresh feeder, then its failure", listOf(1L to false, 1L to true), said.toList())
        assertTrue("ready: the player comes and hears of it", p.stream.isReady)
        val thrown = assertThrows(java.io.IOException::class.java) { p.stream.maybeThrowError() }
        assertTrue("$thrown", generateSequence<Throwable>(thrown) { it.cause }.any { it.message == "decoder died" })
        assertEquals("nothing is heard", C.RESULT_NOTHING_READ, p.stream.readData(FormatHolder(), buffer(), 0))
        assertFalse("failed is not waiting", e.waiting)
        p.release()
        assertNull("not kept for the next", e.feederNow)
        broken.set(false)
        val again = period(e)
        assertEquals(0L, next(again.stream).timeUs)
        assertEquals(2L to (2L to false), e.currentFeederGen() to said.last())
        MixPreview.leave("k90-fails")
        assertEquals("gone: no feeder's news counts", -1L, e.currentFeederGen())
        again.release()
    }

    @Test fun aPeriodThatLostTheMixOnlyKeepsItsPlace() {
        val e = MixPreview.prepared("k90-lost", 1, plan(), null)
        val p = period(e, atUs = 500_000)
        next(p.stream, SampleStream.FLAG_PEEK)
        val other = Any()
        e.attach(other)
        assertFalse(p.stream.isReady)
        assertEquals("what it peeked at isn't given either", C.RESULT_NOTHING_READ, p.stream.readData(FormatHolder(), buffer(), 0))
        p.stream.maybeThrowError()
        assertEquals(500_000L, p.period.bufferedPositionUs)
        assertEquals(700_000L, p.period.seekToUs(700_000))
        assertEquals(700_000L, p.period.bufferedPositionUs)
        e.detach(Any())
        assertTrue("a stranger's leaving changes nothing", e.ownedBy(other) != null && !p.stream.isReady)
        e.detach(other)
        val b = next(p.stream)
        assertEquals("its own again, from its place", 700_000L, b.timeUs)
        assertEquals(ramp(700), samples(b).first(), 1e-6f)
        p.release()
    }

    // ---- the order itself

    @Test fun aStartIsTakenByItsOwnSeeksAndEndsWithTheLast() {
        val e = MixPreview.prepared("k90-start", 1, plan(), null)
        val fresh = MixPreview.Start(true, 400)
        assertNull("none registered", e.startHere(0))
        e.start(listOf(100_000L, 200_000L), fresh)
        assertNull("the picture's seek", e.takeStart(50_000, 50))
        assertEquals("the target alone", fresh, e.takeStart(200_000, 200))
        assertNull("ended with it", e.takeStart(100_000, 100))
        e.start(listOf(500_000L), MixPreview.Start(false, 500))
        assertEquals("a silence ending where it starts is none", MixPreview.Start(false), e.takeStart(500_000, 500))
        e.start(listOf(9_000_000L), MixPreview.Start(true))
        assertEquals("past the end: the end", MixPreview.Start(true), e.takeStart(3_000_000, 3000))
        // the player stood at the target already
        e.start(listOf(100_000L, 600_000L), MixPreview.Start(true, 600))
        assertNull("not at the first of them", e.startHere(100))
        assertEquals(MixPreview.Start(true), e.startHere(600))
        assertNull("once", e.startHere(600))
        e.start(listOf(100_000L), fresh)
        e.start(emptyList(), fresh)
        assertNull("replaced by a start without seeks", e.takeStart(100_000, 100))
    }

    @Test fun onlyAPlanOfTheSameShapeIsSwappedInPlace() {
        val e = MixPreview.prepared("k90-swap", 1, plan(version = 1), null)
        val uri = e.uri
        val next = plan(version = 2)
        var during = 0L
        e.swap(next) { during = e.version }
        assertEquals("the live controls move first", 1L, during)
        assertSame(next, e.currentPlan())
        assertEquals("the same address, another version", uri to 2L, e.uri to e.version)
        for (other in listOf(plan(frames = 4000, version = 3), plan(rate = 2000, version = 3))) {
            var committed = false
            assertThrows(IllegalArgumentException::class.java) { e.swap(other) { committed = true } }
            assertFalse(committed)
            assertSame(next, e.plan)
        }
    }

    @Test fun theStallToolHoldsFromItsPlaceAsOftenAsAsked() {
        assertFalse("not asked for", StallTest.take(5_000_000))
        StallTest.mode = StallTest.SEEK; StallTest.atUs = 1_000_000; StallTest.times = 2
        assertFalse("before the place", StallTest.take(999_999))
        assertEquals(listOf(true, true, false), List(3) { StallTest.take(1_000_000L + it) })
        assertEquals(0, StallTest.times)
    }
}
