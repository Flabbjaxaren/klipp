package se.gendut.klipp

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.junit4.v2.createComposeRule
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.ChromaKey
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.LayerFx
import se.gendut.klipp.engine.LayerMask
import se.gendut.klipp.engine.MaskKey
import se.gendut.klipp.engine.Wheel
import se.gendut.klipp.engine.CutTrace
import se.gendut.klipp.engine.Proxies
import se.gendut.klipp.engine.ProRes
import se.gendut.klipp.engine.ScrubFrames
import se.gendut.klipp.engine.SourceIds
import java.io.File

/**
 * Which frame of which file the preview shows: the frame grabber stands in with frames that carry their file and number
 * ([K75LayersFrameGrabber]), and the numbers are read back from the monitor.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-mdpi", shadows = [K90PhotoDecoderShadow::class, K90PhotoImageInfoShadow::class, ProjectCoverageEngineShadow::class, K75LayersFrameGrabber::class])
class K75LayersFilmFrameTest {
    @get:Rule(order = 0) val p = ProjectCoverageFixture()
    @get:Rule(order = 1) val rule = createComposeRule()
    private val stage by lazy { K75LayersStage(rule, p) }

    private fun preview() = stage.show { LivePreview(p.controller, p.state) }
    private fun scrubTo(t: Float) { p.state.scrubbing = true; p.state.playhead = t }
    private fun untilFrame(file: Int, frame: Int, x: Float = 0.5f) = stage.untilColor(K75LayersFrameGrabber.colorOf(file, frame), x, tol = 0)

    @Test fun eachPlaceShowsItsClipsOwnSourceFrame() {
        stage.open(mapOf(1L to stage.film(1), 2L to stage.film(2)), listOf(stage.clip(100, 1, 0.0, 2.0), stage.clip(101, 2, 2.0, 3.0)))
        preview()
        scrubTo(0f)
        untilFrame(1, 25)
        scrubTo(1f)
        untilFrame(1, 50)
        // one frame on: another picture
        scrubTo(1.04f)
        untilFrame(1, 51)
        scrubTo(1.96f)
        untilFrame(1, 74)
        scrubTo(2f)
        untilFrame(2, 25)
        // at the film's end its last frame, never one past the clip's out point
        scrubTo(5f)
        untilFrame(2, 99)
    }

    @Test fun speedReverseAndFreezeChangeTheFrameNotThePlace() {
        stage.open(mapOf(1L to stage.film(1), 2L to stage.film(2), 3L to stage.film(3)), listOf(
            stage.clip(100, 1, 0.0, 2.0, "speed" to 2.0), stage.clip(101, 2, 2.0, 2.0, "reverse" to true), stage.clip(102, 3, 4.0, 2.0, "hold" to 4.0)))
        preview()
        scrubTo(1f)
        untilFrame(1, 75)
        // 0.52 s into the reversed clip: that far back from its out point (3 s)
        scrubTo(2.52f)
        untilFrame(2, 62)
        scrubTo(4f)
        untilFrame(3, 100)
        scrubTo(5.52f)
        untilFrame(3, 100)
    }

    @Test fun scrubReportsTimelineFramesWhileShowingTheRightSourcePixels() {
        stage.open(
            mapOf(1L to stage.film(1), 2L to stage.film(2), 3L to stage.film(3), 4L to stage.plain(Color.BLUE)),
            listOf(
                stage.clip(100, 1, 0.0, 2.0, "speed" to 2.0),
                stage.clip(101, 2, 2.0, 2.0, "reverse" to true),
                stage.clip(102, 3, 4.0, 2.0, "hold" to 4.0),
                stage.clip(103, 4, 6.0, 2.0),
            ),
        )
        val previous = CutTrace.only
        val fps = projectFps
        try {
            projectFps = 25.0
            CutTrace.only = setOf("drag")
            preview()
            fun at(frame: Int, moving: Boolean, pixels: () -> Unit) {
                CutTrace.drain()
                scrubTo(frame / 25f)
                pixels()
                val trace = CutTrace.drain()
                assertTrue("missing frame $frame in $trace", trace.lineSequence().any {
                    it.endsWith(" drag still target=$frame shown=$frame")
                })
                if (moving) assertEquals(frame / 25.0, checkNotNull(p.state.stillAt), 0.0001)
                else assertNull(p.state.stillAt)
            }
            at(25, true) { untilFrame(1, 75) }
            at(26, true) { untilFrame(1, 77) }
            at(63, true) { untilFrame(2, 62) }
            at(100, false) { untilFrame(3, 100) }
            at(163, false) { stage.untilColor(Color.BLUE, tol = 0) }
        } finally {
            CutTrace.only = previous
            CutTrace.drain()
            projectFps = fps
        }
    }

    @Test fun theFirstScrubLeavesThePlayerVisibleUntilDecoded() {
        stage.open(mapOf(1L to stage.film(1)), listOf(stage.clip(100, 1, 0.0, 2.0)))
        held { release ->
            scrubTo(1f)
            preview()
            stage.frames(4)
            stage.assertColor("waiting for decode", K75LayersStage.BEHIND, tol = 0)
            assertFalse(p.state.previewCovers)
            release()
            untilFrame(1, 50)
            assertTrue(p.state.previewCovers)
        }
    }

    private fun blockedCut(single: Boolean, gap: Boolean, hold: Boolean = false) {
        val start = if (gap) 3.0 else 2.0
        val second = stage.film(2)
        stage.open(
            mapOf(1L to stage.film(1), 2L to second),
            listOf(stage.clip(100, 1, 0.0, 2.0), stage.clip(101, 2, start, 2.0)),
            change = { q ->
                val tracks = q.getJSONArray("video")
                check(tracks.length() >= 2)
                if (single) for (i in 1 until tracks.length())
                    tracks.getJSONObject(i).put("enabled", false)
            })
        val tracks = checkNotNull(p.controller.snapshot.sequence).video
        assertEquals(single, tracks.count { it.enabled } == 1)
        preview()
        scrubTo(1f)
        untilFrame(1, 50)
        val old = stage.at(.5f, .5f)

        held { release ->
            if (hold) {
                p.state.hidePlayer = true
                p.state.playerScrub = true
                p.state.stillHeld = true
            }
            fun pending() {
                stage.frames(6)
                if (!gap) {
                    assertEquals(old, stage.at(.5f, .5f))
                    assertEquals(1f, p.state.pictureAt!!, .001f)
                } else if (stage.shown("livepreview")) {
                    stage.assertColor("gap", Color.BLACK, tol = 0)
                } else {
                    stage.assertColor("player behind the gap", K75LayersStage.BEHIND, tol = 0)
                    assertFalse(p.state.previewCovers)
                }
            }
            if (gap) {
                scrubTo(2.5f)
                stage.untilColor(Color.BLACK, tol = 0)
                assertNull(p.state.stillAt)
            }
            scrubTo(3.4f)
            pending()

            assertNull(Frames.cached(second, 4.4 - start))
            release()
            val frame = if (gap) 35 else 60
            if (hold) {
                stage.until("second file decoded while held") { Frames.cached(second, 2.4) != null }
                pending()
                p.state.stillHeld = false
            }
            untilFrame(2, frame)
            assertEquals(3.4, checkNotNull(p.state.stillAt), 0.0001)
        }
    }

    @Test fun singleCut() = blockedCut(single = true, gap = false)
    @Test fun atomicCut() = blockedCut(single = false, gap = false)
    @Test fun singleGap() = blockedCut(single = true, gap = true)
    @Test fun atomicGap() = blockedCut(single = false, gap = true)
    @Test fun heldSceneUntilReleased() =
        blockedCut(single = false, gap = false, hold = true)

    private fun gradeInFlight(scrub: Boolean, changeTime: Boolean, layer: LayerFx = LayerFx(), size: Pair<Int, Int>? = null) {
        val uri = stage.film(2)
        stage.open(mapOf(2L to uri), listOf(stage.clip(100, 2, 0.0, 4.0)))
        runBlocking {
            checkNotNull(Frames.load(p.context, uri, 2.0))
            checkNotNull(Frames.load(p.context, uri, 2.24))
        }
        if (size != null) {
            seedGradeFrame(uri, 2.24, Bitmap.createBitmap(size.first, size.second, Bitmap.Config.ARGB_8888).apply {
                eraseColor(K75LayersFrameGrabber.colorOf(2, 56))
            })
        }
        fun gain(value: Float) = ClipGrade(listOf(GradeNode(1, gain = Wheel(master = value))), layer = layer)
        val gs = GradeState()
        gs.setLive(100, gain(-0.5f))
        p.state.scrubbing = scrub
        stage.go(1f)
        stage.show { LivePreview(p.controller, p.state, gs = gs) }
        fun pixel() = stage.at(0.25f, 0.5f)
        fun times(at: Double) {
            assertEquals(at + 1, gs.stillTimes.getValue(100L), 0.001)
            assertEquals(at, checkNotNull(p.state.stillAt), 0.001)
        }
        stage.until("initial graded picture") { Color.green(pixel()) in 1..49 && p.state.stillAt != null }
        val old = pixel()
        if (layer.mask != null) stage.assertColor("old mask", Color.BLACK, 0.75f)
        times(1.0)
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        GradeWorker.dispatcher.executor.execute {
            entered.countDown()
            gate.await(10, TimeUnit.SECONDS)
        }
        try {
            check(entered.await(5, TimeUnit.SECONDS))
            val before = GradeWorker.lastRun
            if (changeTime) p.state.playhead = 1.24f else gs.setLive(100, gain(0.5f))
            stage.until("next grade requested") { GradeWorker.lastRun != before }
            assertEquals(old, pixel())
            if (size != null) stage.assertColor("previous aspect", old, 0.1f, 0.1f, tol = 0)
            if (layer.mask != null) stage.assertColor("mask stays on the left", Color.BLACK, 0.75f)
            times(1.0)
        } finally { gate.countDown() }
        stage.until("next graded picture") { pixel() != old && pixel() != K75LayersStage.BEHIND }
        if (layer.mask != null) {
            assertEquals(Color.BLACK, pixel())
            assertTrue(Color.green(stage.at(0.75f, 0.5f)) in 26..49)
        }
        if (layer.key != null) assertEquals(Color.BLACK, pixel())
        if (size != null) stage.assertColor("new aspect", Color.BLACK, 0.1f, 0.1f, tol = 0)
        times(if (changeTime) 1.24 else 1.0)
    }

    @Test fun liveScrubKeepsWindowTimeWithTheGradedFrame() = gradeInFlight(true, true)
    @Test fun liveSeekKeepsWindowTimeWithTheGradedFrame() = gradeInFlight(false, true)
    @Test fun gainChangeStaysOnTheSameFrame() = gradeInFlight(false, false)

    @Test fun narrowerSourceKeepsPreviousAspectUntilGraded() = gradeInFlight(true, true, size = 40 to 36)
    @Test fun tallerSourceKeepsPreviousAspectUntilGraded() = gradeInFlight(true, true, size = 64 to 60)

    @Test fun firstGradeDoesNotFlashRawPixels() {
        val uri = stage.film(2)
        stage.open(mapOf(2L to uri), listOf(stage.clip(100, 2, 0.0, 4.0)))
        runBlocking { checkNotNull(Frames.load(p.context, uri, 2.0)) }
        val gs = GradeState()
        gs.setLive(100, ClipGrade(listOf(GradeNode(1, gain = Wheel(master = -0.5f)))))
        scrubTo(1f)
        val gate = CountDownLatch(1)
        GradeWorker.dispatcher.executor.execute { gate.await(10, TimeUnit.SECONDS) }
        try {
            val before = GradeWorker.lastRun
            stage.show { LivePreview(p.controller, p.state, gs = gs) }
            stage.until("first grade requested") { GradeWorker.lastRun != before }
            stage.assertColor("player while waiting", K75LayersStage.BEHIND, tol = 0)
            assertFalse(p.state.previewCovers)
        } finally { gate.countDown() }
        stage.untilColor(Color.rgb(60, 25, 0), tol = 1)
        assertTrue(p.state.previewCovers)
        assertEquals(2.0, gs.stillTimes.getValue(100L), 0.001)
    }

    @Test fun trackedMaskMovesOnlyWithItsFrame() {
        val mask = LayerMask(feather = 0f, keys = listOf(
            MaskKey(2.0, 0.25f, 0.5f, 0.4f, 0.9f, tracked = true),
            MaskKey(2.24, 0.75f, 0.5f, 0.4f, 0.9f, tracked = true),
        ))
        gradeInFlight(true, true, LayerFx(mask = mask))
    }

    @Test fun chromaUsesTheSourceOfTheVisibleGrade() {
        val key = ChromaKey(K75LayersFrameGrabber.colorOf(2, 56), tolerance = 0.001f, softness = 0.001f, spill = 0f)
        gradeInFlight(true, true, LayerFx(key = key))
    }

    private fun successiveGrades(changeKey: Boolean, removeKey: Boolean = false, doubleSize: Boolean = false) {
        val uri = stage.film(2)
        stage.open(mapOf(2L to uri), listOf(stage.clip(100, 2, 0.0, 4.0)))
        runBlocking { for (t in listOf(2.0, 2.24, 2.4)) checkNotNull(Frames.load(p.context, uri, t)) }
        if (doubleSize) seedGradeFrame(uri, 2.4, Bitmap.createBitmap(128, 72, Bitmap.Config.ARGB_8888).apply {
            eraseColor(K75LayersFrameGrabber.colorOf(2, 60))
        })
        val gs = GradeState()
        fun key(frame: Int?, mask: LayerMask? = null) {
            val chroma = frame?.let { ChromaKey(K75LayersFrameGrabber.colorOf(2, it), 0.001f, 0.001f, 0f) }
            gs.setLive(100, ClipGrade(listOf(GradeNode(1, gain = Wheel(master = -0.5f))), layer = LayerFx(key = chroma, mask = mask)))
        }
        key(56)
        scrubTo(1f)
        stage.show { LivePreview(p.controller, p.state, gs = gs) }
        stage.untilColor(Color.rgb(60, 25, 0), tol = 1)
        val first = CountDownLatch(1)
        val second = CountDownLatch(1)
        try {
            GradeWorker.dispatcher.executor.execute { first.await(10, TimeUnit.SECONDS) }
            val before = GradeWorker.lastRun
            scrubTo(1.24f)
            stage.until("grade for frame 56 requested") { GradeWorker.lastRun != before }
            GradeWorker.dispatcher.executor.execute { second.await(10, TimeUnit.SECONDS) }
            val mid = GradeWorker.lastRun
            if (changeKey) key(if (removeKey) null else 60)
            scrubTo(1.4f)
            stage.frames(4)
            first.countDown()
            stage.until("grade for frame 60 requested") { GradeWorker.lastRun != mid }
            if (!changeKey) {
                stage.untilColor(Color.BLACK, tol = 0)
                assertEquals(2.24, gs.stillTimes.getValue(100L), 0.001)
            } else {
                stage.untilColor(Color.rgb(60, 28, 0), tol = 1)
                assertEquals(2.24, gs.stillTimes.getValue(100L), 0.001)
                // Apply the current key and mask to frame 56 while the grade for 60 waits.
                key(56)
                stage.untilColor(Color.BLACK, tol = 0)
                key(null)
                stage.untilColor(Color.rgb(60, 28, 0), tol = 1)
                key(60, LayerMask(cx = 0.25f, w = 0.4f, feather = 0f))
                stage.untilColor(Color.rgb(60, 28, 0), 0.25f, tol = 1)
                stage.assertColor("right masked", Color.BLACK, 0.75f)
                key(60, LayerMask(cx = 0.75f, w = 0.4f, feather = 0f))
                stage.untilColor(Color.rgb(60, 28, 0), 0.75f, tol = 1)
                stage.assertColor("left masked", Color.BLACK, 0.25f)
                key(if (removeKey) null else 60)
            }
        } finally {
            first.countDown()
            second.countDown()
        }
        val final = if (changeKey && !removeKey) Color.BLACK else Color.rgb(60, 30, 0)
        stage.until("last frame ready") { gs.stillTimes[100L]?.let { kotlin.math.abs(it - 2.4) < 0.001 } == true }
        stage.untilColor(final, tol = 1)
        assertEquals(2.4, gs.stillTimes.getValue(100L), 0.001)
    }

    @Test fun continuousScrubShowsEachFinishedKeyedFrame() = successiveGrades(false)
    @Test fun changedKeySupersedesAnInFlightGrade() = successiveGrades(true)
    @Test fun removedKeySupersedesAnInFlightGrade() = successiveGrades(true, removeKey = true)

    @Test fun aLargerFrameWithTheSameAspectAllowsTheCompletedGrade() = successiveGrades(false, doubleSize = true)

    @Test fun keyImageRecoveryIsBounded() {
        var attempts = 0
        val image = blue
        assertSame(image, LayerAlpha.tryTwice { if (++attempts == 1) error("busy") else image })
        assertEquals(2, attempts)
        attempts = 0
        assertNull(LayerAlpha.tryTwice { attempts++; error("lost") })
        assertEquals(2, attempts)
        assertSame(image, LayerAlpha.tryTwice { image })
    }

    @Test fun keySamplesAreIndependentOfTheFullFrame() {
        for (width in listOf(64, 960)) {
            val raw = Bitmap.createBitmap(width, width / 2, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
            val sample = LayerAlpha.sample(raw.asImageBitmap())
            assertEquals(minOf(480, width), sample.width)
            assertEquals(sample.width / 2, sample.height)
            raw.eraseColor(Color.BLUE)
            val key = LayerFx(key = ChromaKey(Color.RED))
            val alpha = checkNotNull(LayerAlpha.of(key, sample, 0.0))
            assertEquals(0, Color.alpha(alpha.asAndroidBitmap().getPixel(0, 0)))
        }
    }

    @Test fun relinkCannotReuseThePreviousFilesKeySample() {
        val uri = stage.film(2)
        val replacement = stage.film(3)
        stage.open(mapOf(2L to uri), listOf(stage.clip(100, 2, 0.0, 4.0)))
        runBlocking { for (file in listOf(uri, replacement)) checkNotNull(Frames.load(p.context, file, 2.0)) }
        val gs = GradeState()
        val key = ChromaKey(K75LayersFrameGrabber.colorOf(2, 50), 0.001f, 0.001f, 0f)
        gs.setLive(100, ClipGrade(listOf(GradeNode(1, gain = Wheel(master = -0.5f))), layer = LayerFx(key = key)))
        scrubTo(1f)
        stage.show { LivePreview(p.controller, p.state, gs = gs) }
        stage.untilColor(Color.BLACK, tol = 0)
        val gate = CountDownLatch(1)
        GradeWorker.dispatcher.executor.execute { gate.await(10, TimeUnit.SECONDS) }
        try {
            p.controller.projectSession.uris[2L] = replacement
            p.call { refresh(force = true) }
            stage.frames(5)
            stage.assertColor("old keyed frame discarded", K75LayersStage.BEHIND, tol = 0)
        } finally { gate.countDown() }
        stage.untilColor(Color.rgb(90, 25, 0), tol = 1)
    }

    private fun waitingForUpper(live: Boolean, forced: Boolean = false, gap: Boolean = false) {
        val low = stage.film(1)
        val up = stage.film(2)
        stage.open(mapOf(1L to low, 2L to up),
            listOf(stage.clip(100, 1, 0.0, 4.0), stage.clip(103, 1, 5.0, 2.0)),
            listOf(stage.clip(102, 2, 1.0, 2.0, "scale" to 50.0)))
        runBlocking {
            for (s in listOf(2.0, 3.0, 3.4)) checkNotNull(Frames.load(p.context, low, s))
            for (s in listOf(1.0, 2.0, 2.4)) checkNotNull(Frames.load(p.context, up, s))
        }
        val gs = GradeState()
        val grade = ClipGrade(listOf(GradeNode(1, gain = Wheel(master = -0.5f))))
        if (live) gs.setLive(102, grade) else gs.set(102, grade, record = false)
        p.state.scrubbing = !forced
        stage.go(1f)
        stage.show { LivePreview(p.controller, p.state, gs = gs, force = forced) }
        fun top() = stage.at(0.5f, 0.5f)
        fun bottom() = stage.at(0.1f, 0.1f)
        fun times(lower: Double, upper: Double, at: Double) {
            assertEquals(lower, gs.stillTimes.getValue(100L), 0.001)
            assertEquals(upper, gs.stillTimes.getValue(102L), 0.001)
            assertEquals(at, checkNotNull(p.state.stillAt), 0.001)
        }
        stage.untilColor(Color.rgb(60, 13, 0), tol = 1)
        stage.frames(25)
        val oldTop = top()
        val oldBottom = bottom()
        times(2.0, 1.0, 1.0)

        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        GradeWorker.dispatcher.executor.execute {
            entered.countDown(); gate.await(10, TimeUnit.SECONDS)
        }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            for (t in listOf(2f, 2.4f)) {
                p.state.playhead = t
                stage.frames(25)
                assertTrue(p.state.previewCovers)
                assertEquals(oldTop, top())
                assertEquals(oldBottom, bottom())
                times(2.0, 1.0, 1.0)
                assertEquals(1.0, checkNotNull(p.state.pictureAt).toDouble(), 0.001)
            }
            if (gap) {
                p.state.playhead = 4.5f
                stage.untilColor(Color.BLACK, tol = 0)
                assertTrue(gs.stillTimes.isEmpty())
                assertNull(p.state.stillAt)
                p.state.playhead = 6f
                untilFrame(1, 50)
                assertEquals(mapOf(103L to 2.0), gs.stillTimes)
            }
        } finally { gate.countDown() }
        if (gap) {
            stage.frames(10)
            stage.assertColor("old upper gone", K75LayersFrameGrabber.colorOf(1, 50), tol = 0)
            return
        }

        stage.untilColor(Color.rgb(60, 30, 0), tol = 1)
        times(3.4, 2.4, 2.4)
        stage.assertColor("new bottom", K75LayersFrameGrabber.colorOf(1, 85), 0.1f, 0.1f, tol = 0)
        stage.assertColor("new upper", Color.rgb(60, 30, 0), tol = 1)
        if (live) assertNull(p.state.pictureAt) else assertEquals(2.4f, p.state.pictureAt)
    }

    @Test fun liveGradeKeepsTheTimeOfBothLayers() = waitingForUpper(live = true)
    @Test fun savedGradeKeepsTheTimeOfBothLayers() = waitingForUpper(live = false)
    @Test fun forcedRebuildKeepsTheTimeOfBothLayers() = waitingForUpper(live = true, forced = true)
    @Test fun aGapDropsBothLayersEvenDuringGrading() = waitingForUpper(live = true, gap = true)

    @Test fun bothLayersShowTheSameMoment() {
        stage.open(mapOf(1L to stage.film(1), 2L to stage.film(2)), listOf(stage.clip(100, 1, 0.0, 4.0)),
            listOf(stage.clip(102, 2, 1.0, 2.0, "scale" to 50.0)))
        preview()
        for ((t, below, above) in listOf(Triple(1f, 50, 25), Triple(2f, 75, 50), Triple(1.48f, 62, 37))) {
            scrubTo(t)
            untilFrame(2, above)
            // (one scene: by the time the upper layer is at the new place, the lower is too)
            stage.assertColor("the lower layer at $t", K75LayersFrameGrabber.colorOf(1, below), 0.1f, 0.1f, tol = 0)
        }
    }

    @Test fun theScrubFramesColoursWinOverAGrabberThatHasThemWrong() {
        val film = stage.film(1)
        stage.open(mapOf(1L to film), listOf(stage.clip(100, 1, 0.0, 4.0)))
        // the file's own blue at 2 s, made ahead; the grabber makes the same frame another colour
        val root = File(p.context.cacheDir, "k75-scrub").apply { mkdirs() }
        ScrubFrames.useRoot(root)
        val key = ScrubFrames.keyOf(film)
        File(root, ScrubFrames.dirName(key)).apply {
            mkdirs()
            File(this, "key").writeText(key)
            File(this, "klar").createNewFile()
            val b = Bitmap.createBitmap(64, 36, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
            File(this, "2000.jpg").outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 100, it) }
        }
        assertEquals(setOf(2000L), ScrubFrames.indexOf(key).keys)
        assertTrue(Frames.trusts(film))
        preview()
        scrubTo(1f)
        stage.untilColor(Color.BLUE)
        stage.until("the grabber's still compared") { !Frames.trusts(film) }
        stage.frames(10)
        stage.assertColor("the file's own colours stay", Color.BLUE)
        assertNull("the wrong still isn't handed out from the cache either", Frames.cached(film, 2.0))
    }

    // ---------------------------------------------------------------- the trim monitor

    private fun trimmed(): Pair<Int, Int> = stage.at(0.5f, 0.5f).let { Color.red(it) / 60 to Color.green(it) }

    @Test fun aTrimShowsTheEdgesFrameWithoutTheScrub() {
        stage.open(mapOf(1L to stage.film(1), 2L to stage.film(2)), listOf(stage.clip(100, 1, 0.0, 2.0)))
        preview()
        p.state.trimView = TrimView(1, 2.0)
        stage.until("the frame at the edge") { stage.shown("trimframe") && trimmed().first == 1 }
        val start = trimmed().second
        assertTrue("$start", start in 49..51)
        // an out point is the end of the frame before it
        p.state.trimView = TrimView(1, 2.0, ending = true)
        stage.until("the clip's last frame") { trimmed().second == start - 1 }
        p.state.trimView = TrimView(1, 3.0)
        stage.until("the edge moved on") { trimmed() == 1 to start + 25 }
        p.state.trimView = null
        stage.untilColor(K75LayersStage.BEHIND)
        assertFalse(stage.shown("trimframe"))
    }

    @Test fun relinkingOneSideOfARollDoesNotKeepTheOldFile() {
        stage.open(mapOf(1L to stage.film(1), 2L to stage.film(2)),
            listOf(stage.clip(100, 1, 0.0, 2.0), stage.clip(101, 2, 2.0, 2.0)))
        preview()
        p.state.trimView = TrimView(1, 2.0, pair = TrimView(2, 1.0))
        untilFrame(1, 50, 0.25f)
        untilFrame(2, 25, 0.75f)
        p.controller.projectSession.uris[2L] = stage.damaged("mp4")
        p.call { refresh(force = true) }
        stage.frames(12)
        stage.assertColor("unreadable replacement", Color.BLACK, 0.75f)
        untilFrame(1, 50, 0.25f)
        p.controller.projectSession.uris[2L] = stage.film(3)
        p.call { refresh(force = true) }
        untilFrame(3, 25, 0.75f)
        untilFrame(1, 50, 0.25f)
    }

    @Test fun trimReadsNewBytesAtTheSameAddress() {
        val uri = stage.film(1)
        stage.open(mapOf(1L to uri), listOf(stage.clip(100, 1, 0.0, 2.0)))
        SourceIds.onProjectSource = null
        SourceIds.accept(p.context, uri, "first")
        preview()
        p.state.trimView = TrimView(1, 2.0)
        untilFrame(1, 50)
        stage.frames(15)
        val old = ScrubFrames.keyOf(uri)
        File(stage.film(2).path!!).copyTo(File(uri.path!!), overwrite = true)
        SourceIds.accept(p.context, uri, "second")
        assertFalse(old == ScrubFrames.keyOf(uri))
        untilFrame(2, 50)
    }

    @Test fun unreadableReplacementAtTheSameAddressDropsTheTrimPicture() {
        val uri = stage.film(1)
        stage.open(mapOf(1L to uri), listOf(stage.clip(100, 1, 0.0, 2.0)))
        SourceIds.onProjectSource = null
        SourceIds.accept(p.context, uri, "first")
        preview()
        p.state.trimView = TrimView(1, 2.0)
        untilFrame(1, 50)
        stage.frames(15)
        File(uri.path!!).writeText("broken")
        SourceIds.accept(p.context, uri, "broken")
        stage.frames(12)
        stage.assertColor("same address, different bytes", Color.BLACK)
    }

    @Test fun trimOfTheSameItemInAnotherProjectUsesItsOwnFile() {
        val clips = listOf(stage.clip(100, 1, 0.0, 2.0))
        stage.open(mapOf(1L to stage.film(1)), clips, id = "before")
        preview()
        p.state.trimView = TrimView(1, 2.0)
        untilFrame(1, 50)
        stage.open(mapOf(1L to stage.film(2)), clips, id = "after")
        p.state.trimView = TrimView(1, 2.0)
        untilFrame(2, 50)
    }

    @Test fun pausedTrimPicksUpAProxyAndReturnsToTheOriginal() {
        val uri = stage.film(1)
        val proxy = File(stage.film(2).path!!)
        val enabled = Proxies.enabled
        stage.open(mapOf(1L to uri), listOf(stage.clip(100, 1, 0.0, 2.0)))
        try {
            Proxies.switchForSession(true)
            preview()
            p.state.trimView = TrimView(1, 2.0)
            untilFrame(1, 50)
            stage.frames(15)
            Proxies.putReadyForTest(uri, proxy, "test")
            Proxies.bumpForTest()
            untilFrame(2, 50)
            Proxies.switchForSession(false)
            untilFrame(1, 50)
        } finally {
            Proxies.putReadyForTest(uri, proxy, null)
            Proxies.switchForSession(enabled)
        }
    }

    @Test fun pausedTrimCanReadAFinishedProResIntermediate() {
        val uri = stage.film(1)
        stage.open(mapOf(1L to uri), listOf(stage.clip(100, 1, 0.0, 2.0)))
        try {
            ProRes.putForTest(uri, null)
            preview()
            p.state.trimView = TrimView(1, 2.0)
            stage.until("waiting for the intermediate") { stage.shown("trimframe") }
            stage.assertColor("not ready yet", Color.BLACK)
            ProRes.putForTest(uri, File(stage.film(3).path!!))
            // The test fixture inserts the file directly. Signal the same change as the worker.
            val revision = ProRes.revision
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(ProRes, "setRevision",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType!!, revision + 1))
            untilFrame(3, 50)
        } finally { ProRes.clearForTest() }
    }

    @Test fun aRollShowsBothSidesOfTheCutWithALineBetween() {
        stage.open(mapOf(1L to stage.film(1), 2L to stage.film(2)), listOf(stage.clip(100, 1, 0.0, 2.0), stage.clip(101, 2, 2.0, 2.0)))
        preview()
        fun files() = Color.red(stage.at(0.25f, 0.5f)) / 60 to Color.red(stage.at(0.75f, 0.5f)) / 60
        p.state.trimView = TrimView(1, 2.0, pair = TrimView(2, 1.0))
        stage.until("the trimmed clip to the left") { stage.shown("trimframe2") && files() == 1 to 2 }
        stage.assertColor("the line", K.Primary.toArgb(), 0.5f, 0.5f, tol = 8)
        stage.assertColor("above the fitted frames", Color.BLACK, 0.25f, 0.05f)
        p.state.trimView = TrimView(1, 2.0, pair = TrimView(2, 1.0), pairLeft = true)
        stage.until("the trimmed clip to the right") { files() == 2 to 1 }
        // a file that isn't there leaves its own half black, not the other
        p.state.trimView = TrimView(1, 2.0, pair = TrimView(77, 1.0))
        stage.untilColor(Color.BLACK, 0.75f)
        assertEquals(1, Color.red(stage.at(0.25f, 0.5f)) / 60)
    }

    // ---------------------------------------------------------------- the stills' cache

    private val blue get() = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        .apply { eraseColor(Color.BLUE) }.asImageBitmap()

    private fun held(body: suspend CoroutineScope.(() -> Unit) -> Unit): Unit = runBlocking {
        val worker = ReflectionHelpers.getStaticField<CoroutineDispatcher>(Frames::class.java, "worker")
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        launch(worker) { entered.countDown(); check(gate.await(10, TimeUnit.SECONDS)) }
        try {
            check(entered.await(5, TimeUnit.SECONDS))
            body { gate.countDown() }
        } finally { gate.countDown() }
    }

    private fun race(like: ImageBitmap, accepted: Boolean) = held { release ->
        val uri = stage.film(3)
        val plain = async(start = CoroutineStart.UNDISPATCHED) { Frames.loadTimed(p.context, uri, 1.0) }
        val alike = async(start = CoroutineStart.UNDISPATCHED) { Frames.loadAlike(p.context, uri, 1.0, like) }
        release()
        assertNotNull(plain.await())
        assertEquals(accepted, alike.await() != null)
        assertEquals(accepted, Frames.trusts(uri))
    }

    @Test fun queuedMismatch() = race(blue, false)

    @Test fun queuedMatch() =
        race(runBlocking { checkNotNull(Frames.load(p.context, stage.film(3), 1.0)) }, true)

    @Test fun serialMismatchKeepsFallback(): Unit = runBlocking {
        val uri = stage.film(3)
        checkNotNull(Frames.load(p.context, uri, 1.0))
        assertNull(Frames.loadAlike(p.context, uri, 1.0, blue))
        assertNotNull(Frames.loadTimed(p.context, uri, 1.0, like = blue))
    }

    private fun replaced(primed: Boolean) {
        val uri = stage.film(3)
        SourceIds.onProjectSource = null
        SourceIds.accept(p.context, uri, "first")
        if (primed) runBlocking { checkNotNull(Frames.load(p.context, uri, 1.0)) }
        held { release ->
            val before = ScrubFrames.keyOf(uri)
            val old = async(start = CoroutineStart.UNDISPATCHED) {
                Frames.loadAlike(p.context, uri, 1.0, blue)
            }
            File(stage.film(2).path!!).copyTo(File(uri.path!!), overwrite = true)
            SourceIds.accept(p.context, uri, "second")
            assertFalse(before == ScrubFrames.keyOf(uri))
            release()
            assertNull(old.await())
            assertTrue(Frames.trusts(uri))
            assertNotNull(Frames.loadAlike(p.context, uri, 1.0, null))
        }
    }

    @Test fun staleCacheHit() = replaced(true)
    @Test fun staleMiss() = replaced(false)

    @Test fun aStillIsReadOnceAndADamagedFileGivesNone() = runBlocking {
        val film = stage.film(3)
        assertNull(Frames.cached(film, 1.0))
        val first = checkNotNull(Frames.loadTimed(p.context, film, 1.0))
        assertEquals(1.0, first.first, 0.0)
        assertSame(first.second, Frames.load(p.context, film, 1.0))
        assertSame(first.second, Frames.cached(film, 1.0))
        assertNull("the next frame is another", Frames.cached(film, 1.04))
        // the same bytes no longer readable: the still read before is kept, a new one isn't made up
        val broken = stage.damaged("mp4")
        assertNull(Frames.load(p.context, broken, 1.0))
        assertNull(Frames.cached(broken, 1.0))
        assertNull(Frames.loadAlike(p.context, broken, 1.0, null))
    }

    @Test fun aPictureIsReadOnceForAllTimes() = runBlocking {
        val picture = stage.plain(Color.BLUE)
        assertNull(Frames.cachedPicture(picture))
        val read = Frames.loadPicture(p.context, picture)
        assertNotNull(read)
        assertSame(read, Frames.cachedPicture(picture))
        // (its file gone: what was read is still shown)
        File(checkNotNull(picture.path)).delete()
        assertSame(read, Frames.loadPicture(p.context, picture))
        assertNull(Frames.loadPicture(p.context, stage.damaged()))
        assertNull(Frames.loadPicture(p.context, Uri.fromFile(File(p.context.filesDir, "gone.png"))))
    }
}
