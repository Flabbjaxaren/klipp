package se.gendut.klipp

import android.os.SystemClock
import androidx.media3.effect.KlippPrecision
import java.time.Duration
import org.junit.Assert.assertNotNull
import org.robolectric.shadows.ShadowSystemClock
import se.gendut.klipp.engine.Occlusion
import androidx.media3.exoplayer.video.VideoFrameReleaseControl
import androidx.media3.common.C
import androidx.media3.common.Format
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.Seg
import se.gendut.klipp.engine.SegSrc
import se.gendut.klipp.engine.SequenceSnap
import se.gendut.klipp.engine.Snapshot

/** What the layers' sync goes by: the frames released, the places in an item and the measured drift. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class K75LayersSyncTest {
    private val format = Format.Builder().build()
    private fun ReleasedFrames.out(pts: Long, at: Long) = onVideoFrameAboutToBeRendered(pts, at, format, null)
    private fun clip(id: Long, start: Double = 0.0, opacity: Double = 100.0) = ClipSnap(id, 1, "c$id", start, 2.0, 1.0, 1.0, null, opacity = opacity)

    @After fun forget() = SyncStats.reset()

    @Test fun theFrameOnTheSurfaceIsFoundByItsReleaseTime() {
        val r = ReleasedFrames()
        assertNull(r.latest()); assertNull(r.stepUs()); assertNull(r.ptsAt(0))
        r.out(0, 1_000)
        assertNull("one frame tells no rate", r.stepUs())
        r.out(40_000, 2_000)
        assertEquals(0L, r.ptsAt(1_000))
        assertEquals(40_000L, r.ptsAt(2_000))
        assertNull(r.ptsAt(1_500))
        assertEquals(40_000L, r.stepUs())
        // dropped by the player: no time to be shown at, so not a frame out
        r.out(80_000, C.TIME_UNSET)
        assertEquals(40_000L to 2_000L, r.latest())
        // two for the same refresh: the surface holds the later one
        r.out(80_000, 2_000)
        assertEquals(80_000L, r.ptsAt(2_000))
        r.clear()
        assertNull(r.latest()); assertNull(r.ptsAt(2_000))
    }

    @Test fun onlyTheLastSixteenFramesAreKnown() {
        val r = ReleasedFrames()
        for (k in 1L..20L) r.out(k * 40_000, k * 100)
        assertNull(r.ptsAt(400))
        assertEquals(200_000L, r.ptsAt(500))
        assertEquals(800_000L to 2_000L, r.latest())
        assertEquals("the newest shown by then", 480_000L to 1_200L, r.latest(byNs = 1_250))
        assertNull("all of them later", r.latest(byNs = 499))
    }

    @Test fun aJumpInTheFileIsNoFrameRate() {
        val r = ReleasedFrames()
        r.out(1_000_000, 1); r.out(40_000, 2)
        assertNull("backwards", r.stepUs())
        r.out(240_000, 3)
        assertEquals("the longest taken for a frame", 200_000L, r.stepUs())
        r.out(440_001, 4)
        assertNull(r.stepUs())
    }

    @Test fun aFrameIsSkippedOnlyBetweenTwoThatWereSeen() {
        val r = ReleasedFrames()
        for (k in 1L..4L) r.out(k, k * 100)
        assertTrue(r.skippedBetween(100, 300))
        assertFalse("neighbours", r.skippedBetween(200, 300))
        assertFalse("the same", r.skippedBetween(300, 300))
        assertFalse("one never released", r.skippedBetween(150, 400))
        assertFalse("nothing seen before", r.skippedBetween(0, 300))
    }

    @Test fun aWholeMillisecondIsReadAsTheFrameItWasRoundedFrom() {
        assertEquals(181 / 30.0, LayerSync.timelineSec(6033, 30.0), 0.0)
        assertEquals("between frames: the time itself", 6.040, LayerSync.timelineSec(6040, 30.0), 0.0)
        assertEquals(1.04, LayerSync.timelineSec(1040, 25.0), 0.0)
    }

    @Test fun aFreezeFramesItemHasOnePlace() {
        val still = Seg(2.0, 3.0, SegSrc.Still(1, 4.0), null)
        for (t in listOf(1.0, 2.0, 4.5)) {
            assertEquals(0L, LayerSync.targetMs(t, still, 250))
            assertEquals(0L, LayerSync.pausedMs(t, still, 250))
        }
        assertEquals(0L, LayerSync.frameMs(3_000_000, still, 250))
        assertEquals(0L, layerLeadMs(still))
        assertEquals("the item begins at the frame held", 4_000L, clipStartMs(still, 0))
    }

    @Test fun anItemNeverBeginsBeforeItsFile() {
        fun at(srcIn: Double) = Seg(5.0, 1.0, SegSrc.Media(1, srcIn, 1.0), null)
        assertEquals(750L, clipStartMs(at(1.0), 250))
        assertEquals(0L, clipStartMs(at(0.1), 250))
    }

    @Test fun aPictureIsKeptOnlyForTheSameClipFromTheSamePlace() {
        fun seg(c: ClipSnap, srcIn: Double = 1.0, item: Long = 1, dur: Double = 2.0) = Seg(c.start, dur, SegSrc.Media(item, srcIn, 1.0), c)
        val a = seg(clip(1)); val b = seg(clip(2, 2.0))
        val old = listOf(a, b)
        fun kept(new: List<Seg>, pre: List<Long> = List(new.size) { 1L }) = LayerKeep.index(old, listOf(1, 1), 1, new, pre)
        assertEquals(1, kept(old))
        assertEquals("the clip before it is gone", 0, kept(listOf(b)))
        assertEquals("it ends elsewhere", 1, kept(listOf(a, seg(clip(2, 2.0), dur = 1.0))))
        assertNull("another pre-roll", kept(old, listOf(1, 0)))
        assertNull("from another place in the file", kept(listOf(a, seg(clip(2, 2.0), srcIn = 1.5))))
        assertNull("another file", kept(listOf(a, seg(clip(2, 2.0), item = 9))))
        assertNull("moved", kept(listOf(a, seg(clip(2, 2.5)))))
        assertNull("changed", kept(listOf(a, seg(clip(2, 2.0, opacity = 50.0)))))
        assertNull("nothing was on the surface", LayerKeep.index(old, listOf(1, 1), -1, old, listOf(1, 1)))
    }

    @Test fun theDriftIsKeptWithItsWorstAndTheWaitsBetweenFrames() {
        val l = SyncStats.forLayer("V2")
        l.record(10); l.record(-30); l.record(20)
        assertEquals(20L, l.drift)
        assertEquals("the largest either way, with its sign", -30L, l.maxDrift)
        assertEquals("V2: drift 20 ms (avg ±20, max -30), corrections 0\n", SyncStats.describe())
        l.visible(ts = 5, now = 1_000)
        l.frame(5, 1_100)
        assertEquals("the same frame still", 0L, l.frames)
        l.frame(6, 1_140); l.frame(7, 1_180)
        assertEquals(2L, l.frames)
        assertEquals("from when the layer was seen", 140L, l.maxGap)
        // playback starts again: counted from there, the drift's history kept
        SyncStats.start()
        assertEquals(0L, l.frames); assertEquals(0L, l.maxGap)
        assertEquals(3L, l.samples)
        assertNull("a run this short says nothing", SyncStats.summary())
        assertFalse(SyncStats.fellBehind(25.0))
    }

    @Test fun theLastFrameLiesAFrameBeforeTheEnd() {
        fun film(end: Double, fps: Double = 25.0) = Snapshot(0.0, fps, false, false, emptyList(), SequenceSnap(1280, 720, end, emptyList(), emptyList()))
        assertEquals(4.96, lastFrameAt(film(5.0))!!, 1e-9)
        assertEquals("shorter than a frame", 0.0, lastFrameAt(film(0.02))!!, 0.0)
        assertNull("an empty timeline", lastFrameAt(film(0.0)))
        assertNull("no timeline", lastFrameAt(Snapshot.EMPTY))
    }

    private fun field(o: Any, name: String) = o.javaClass.getDeclaredField(name).apply { isAccessible = true }
    private fun age(ms: Long) = field(SyncStats, "markAt").setLong(SyncStats, System.nanoTime() - ms * 1_000_000)
    private fun advance(ms: Long) = ShadowSystemClock.advanceBy(Duration.ofMillis(ms))
    private fun notCovered(n: Int) {
        val text = SyncStats.summary()!!
        assertTrue(text, text.contains("($n not covered)"))
    }

    private fun isolated(block: () -> Unit) {
        val shown = KlippPrecision.framesShown
        val late = KlippPrecision.framesLate
        val skipped = Occlusion.skipped
        val times = KlippPrecision.lateTimes.toList()
        try {
            KlippPrecision.lateTimes.clear()
            SyncStats.reset()
            SyncStats.start()
            block()
        } finally {
            KlippPrecision.framesShown = shown
            KlippPrecision.framesLate = late
            Occlusion.skipped = skipped
            KlippPrecision.lateTimes.clear()
            KlippPrecision.lateTimes.addAll(times)
            SyncStats.start()
            field(SyncStats, "markAt").setLong(SyncStats, 0L)
        }
    }

    @Test fun summaryIgnoresShortAndUnstartedRuns() = isolated {
        field(SyncStats, "markAt").setLong(SyncStats, 0L)
        assertNull(SyncStats.summary())
        assertFalse(SyncStats.fellBehind(25.0))
        age(100)
        assertNull(SyncStats.summary())
        age(1_500)
        assertNotNull(SyncStats.summary())
    }

    @Test fun summaryReportsDeltasAndOnlyShownLayersInNameOrder() = isolated {
        val old = SyncStats.forLayer("old")
        old.visible(1, 10)
        old.frame(2, 20)
        SyncStats.start()
        val b = SyncStats.forLayer("b")
        b.visible(1, 100)
        b.frame(1, 130)
        b.frame(2, 140)
        b.frame(3, 200)
        val a = SyncStats.forLayer("a")
        a.visible(1, 100)
        a.frame(2, 120)
        SyncStats.forLayer("hidden")
        KlippPrecision.framesLate += 12
        age(3_000)

        val plain = SyncStats.summary()!!
        assertTrue(plain, plain.contains("12 late (0 not covered); a 1 frames, longest wait 20 ms; b 2 frames, longest wait 60 ms"))
        assertFalse(plain.contains("old "))
        assertFalse(plain.contains("hidden "))
        assertFalse(plain.contains("film skipped"))

        Occlusion.skipped += 2
        assertTrue(SyncStats.summary()!!.contains("film skipped under a layer ×2"))
    }

    @Test fun fellBehindRequiresAgeLateFramesAndLowRate() = isolated {
        KlippPrecision.framesShown += 240
        KlippPrecision.framesLate += 9
        age(3_000)
        assertFalse(SyncStats.fellBehind(110.0))
        KlippPrecision.framesLate += 1
        assertTrue(SyncStats.fellBehind(110.0))
        assertFalse(SyncStats.fellBehind(45.0))
        assertFalse(SyncStats.fellBehind(0.0))
        assertFalse(SyncStats.fellBehind(-25.0))
        age(100)
        assertFalse(SyncStats.fellBehind(1_000.0))
        age(2_000)
        assertTrue(SyncStats.fellBehind(1_000.0))
    }

    @Test fun handoffIncludesEdgesAndIgnoresRepeatedCalls() = isolated {
        val mark = SystemClock.uptimeMillis()
        SyncStats.handoff(false)
        advance(5)
        val begin = SystemClock.uptimeMillis()
        SyncStats.handoff(true)
        advance(10)
        SyncStats.handoff(true)
        advance(10)
        SyncStats.handoff(false)
        advance(10)
        SyncStats.handoff(false)
        KlippPrecision.lateTimes.addAll(listOf(mark - 1, begin - 1, begin, begin + 5, begin + 20, begin + 21))
        age(3_000)
        notCovered(2)
    }

    @Test fun startClearsAnOpenHandoffAndNewOneCoversUntilClosed() = isolated {
        SyncStats.handoff(true)
        advance(10)
        SyncStats.start()
        KlippPrecision.lateTimes.add(SystemClock.uptimeMillis())
        age(3_000)
        notCovered(1)
        advance(1)
        SyncStats.handoff(true)
        advance(100)
        KlippPrecision.lateTimes.add(SystemClock.uptimeMillis())
        notCovered(1)
    }

    @Test fun handoffKeepsOnlyTheLatest64Spans() = isolated {
        val starts = mutableListOf<Long>()
        fun span() {
            starts.add(SystemClock.uptimeMillis())
            SyncStats.handoff(true)
            advance(1)
            SyncStats.handoff(false)
            advance(1)
        }
        repeat(64) { span() }
        KlippPrecision.lateTimes.addAll(listOf(starts[0], starts[1]))
        age(3_000)
        notCovered(0)
        span()
        KlippPrecision.lateTimes.add(starts[64])
        notCovered(1)
    }

    private fun layerClock(): Any = Class.forName("se.gendut.klipp.LayerClock")
        .getDeclaredConstructor().apply { isAccessible = true }.newInstance()

    private fun clockCall(clock: Any, name: String, vararg args: Long): Any? =
        clock.javaClass.getDeclaredMethod(name, *Array(args.size) { Long::class.javaPrimitiveType!! })
            .apply { isAccessible = true }.invoke(clock, *args.toTypedArray())

    private fun segment(speed: Double): Any {
        val d = Double::class.javaPrimitiveType!!
        return Class.forName("se.gendut.klipp.LayerClock\$SegTime")
            .getDeclaredConstructor(d, d, d, d, Boolean::class.javaPrimitiveType!!)
            .apply { isAccessible = true }.newInstance(5.0, 10.0, speed, 20.0, false)
    }

    @Test fun layerClockRejectsBadBasesAndReadsItemOrFileTime() {
        val c = layerClock()
        field(c, "srcIn").set(c, 10.0)
        assertEquals(10.0, clockCall(c, "fileSec", 0L) as Double, 1e-9)
        field(c, "baseUs").set(c, 11_500_000L)
        assertEquals(11.5, clockCall(c, "fileSec", 0L) as Double, 1e-9)
        field(c, "baseUs").set(c, 11_500_001L)
        assertEquals(10.0, clockCall(c, "fileSec", 0L) as Double, 1e-9)
        field(c, "posSec").set(c, 2.0)
        field(c, "baseUs").set(c, 100_000_000L)
        assertEquals(12.0, clockCall(c, "fileSec", 2_000_000L) as Double, 1e-9)
        assertEquals(12.0, clockCall(c, "fileSec", 12_000_000L) as Double, 1e-9)
        assertEquals(10_000_000L, clockCall(c, "itemUs", 12_000_000L, 2_000L))
    }

    @Test fun layerClockScalesLeadAndRejectsInvalidSpeeds() {
        val c = layerClock()
        field(c, "srcIn").set(c, 10.0)
        assertNull(clockCall(c, "timelineUs", 11_000_000L))
        for (speed in listOf(0.0, -1.0, Double.NaN)) {
            field(c, "seg").set(c, segment(speed))
            assertNull(clockCall(c, "timelineUs", 11_000_000L))
        }
        field(c, "seg").set(c, segment(2.0))
        assertEquals(5_500_500L, clockCall(c, "timelineUs", 11_000_000L))
        field(c, "seg").set(c, segment(0.25))
        assertEquals(9_004_000L, clockCall(c, "timelineUs", 11_000_000L))
    }

    private fun control(): VideoFrameReleaseControl {
        val type = VideoFrameReleaseControl.FrameTimingEvaluator::class.java
        val proxy = java.lang.reflect.Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, m, _ ->
            throw AssertionError("Oväntat anrop: ${m.name}")
        } as VideoFrameReleaseControl.FrameTimingEvaluator
        return VideoFrameReleaseControl(org.robolectric.RuntimeEnvironment.getApplication(), proxy, 0L)
    }
    private fun ramp(c: VideoFrameReleaseControl) =
        EarlyRamp(50_000).also { it.control = c; it.start() }
    private fun limit(us: Long, c: VideoFrameReleaseControl) =
        assertEquals(us, field(c, "earlySchedulingThresholdUs").get(c) as Long)
    private fun EarlyRamp.at(ms: Long, earlyMs: Long = 0) =
        released(ms * 1_000_000, (ms - earlyMs) * 1_000_000)

    @Test fun restartRestoresMax() {
        val c = control(); val r = ramp(c)
        limit(50_000, c)
        r.at(1000, 10); limit(18_000, c)
        r.start(); limit(50_000, c)
        r.at(1040); limit(8_000, c)
    }

    @Test fun pauseAndJumpsUseFallback() {
        val c = control(); val r = ramp(c)
        r.at(1000)
        r.at(3000, 5); limit(13_000, c)
        r.at(600_000, 1); limit(9_000, c)
        r.at(2000); limit(8_000, c)
    }

    @Test fun fastAndLateFrames() {
        val c = control(); val r = ramp(c)
        r.at(1000)
        r.released(1_008_333_333, 1_008_333_333); limit(3_333, c)
        r.released(1_008_334_333, 1_008_334_333); limit(0, c)
        r.at(1040, -500); limit(12_666, c)
    }

    @Test fun exactLimits() {
        listOf(-1L to 8_000L, 0L to 8_000L, 1L to 0L, 3L to 1L, 100_000L to 40_000L, 100_001L to 8_000L)
            .forEach { (gap, slack) -> assertEquals(slack, EarlyRamp.slackUs(gap)) }
        listOf(-1L to 8_000L, 41_999L to 49_999L, 42_000L to 50_000L, 90_000L to 50_000L)
            .forEach { (early, next) -> assertEquals(next, EarlyRamp.next(early, 0, 50_000)) }
    }

    @Test fun missingControlRemembersNothing() {
        val c = control(); val r = ramp(c)
        r.at(1000)
        r.control = null; r.at(1020); limit(8_000, c)
        r.control = c; r.at(1050); limit(20_000, c)
    }

    @Test fun callbackIgnoresUnsetAndClampsPast() {
        val c = control()
        val frames = ReleasedFrames(ramp(c))
        val past = System.nanoTime() - 1_000_000_000
        frames.out(0, C.TIME_UNSET); limit(50_000, c)
        frames.out(1, past); limit(8_000, c)
        frames.out(2, C.TIME_UNSET)
        frames.out(3, past + 30_000_000); limit(12_000, c)
    }

    @Test fun dragNeverRepeats() {
        val l = LayerLanding()
        l.plain(0, 5, drag = true)
        assertFalse(l.repeats(0, 7, 100, 100, 100_000))
        assertTrue(l.shown(0, 5, 7, drag = true))
        l.plain(0, 5)
        assertTrue(l.repeats(0, 7, 100, 100, 100_000))
    }

    @Test fun repeatBoundaries() {
        val l = LayerLanding()
        l.plain(0, 5)
        assertTrue(l.repeats(0, 7, 99, 100, 100_000))
        assertFalse(l.repeats(0, 7, 101, 100, 101_000))
        assertFalse(l.repeats(0, 7, 100, 100, 99_999))
        assertFalse(l.repeats(1, 7, 100, 100, 100_000))
        assertFalse(l.repeats(0, 0, 100, 100, 100_000))
        l.seek(7); l.plain(0, 5)
        assertFalse(l.repeats(0, 7, 100, 100, 100_000))
        assertTrue(l.repeats(0, 8, 100, 100, 100_000))
    }
}
