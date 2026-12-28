package se.gendut.klipp

import android.net.Uri
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import se.gendut.klipp.engine.FrameSnap
import se.gendut.klipp.engine.LayerPlanner
import se.gendut.klipp.engine.Perf
import se.gendut.klipp.engine.RenderCache
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.StopGate
import se.gendut.klipp.engine.VideoPipeline
import se.gendut.klipp.engine.VideoStill
import java.io.File
import java.time.Duration
import java.util.concurrent.ExecutorService

/**
 * Pre-rendering as it runs: the timeline's parts rendered, checked, cut and joined, and what is left when a render fails,
 * is stopped by playback or an edit, or its files are cleared meanwhile. The timeline: 6 s at 25 fps, in four parts.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K75MediaTransformerShadow::class, K75MediaMuxerShadow::class, K75MediaExtractorShadow::class])
class K75MediaRenderRunTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private lateinit var dir: File
    private lateinit var src: Uri
    private lateinit var snap: Snapshot
    private lateinit var chunks: List<RenderCache.Chunk>
    private var before: File? = null
    private val uriOf: (Long) -> Uri? = { src }

    @Before fun setUp() {
        K75MediaPlatform.reset(); FrameSnap.clearForTest()
        RenderCache.init(ctx)
        before = RenderCache.dirForTest
        dir = File(ctx.cacheDir, "k75-render").apply { deleteRecursively(); mkdirs() }
        RenderCache.dirForTest = dir
        RenderCache.clear()
        val f = File(ctx.cacheDir, "k75-source-${System.nanoTime()}.mp4").apply { writeBytes(K75MediaMovie.video(List(250) { it * 40_000L }).bytes()) }
        src = Uri.fromFile(f)
        Perf.hdrForTest(src, false)
        snap = Snapshot.parse(JSONObject(javaClass.classLoader!!.getResource("snapshot_fx.json")!!.readText()))
        chunks = RenderCache.chunks(LayerPlanner.plan(snap) { 10.0 }!!, { null }, uriOf, 25.0, VideoPipeline.renderShortFor(1280, 720))
        RenderCache.wanted = chunks.mapTo(HashSet()) { it.hash }
        K75MediaPlatform.onTransform = { write(it); it.complete() }
    }

    @After fun tearDown() {
        RenderCache.wanted = emptySet()
        RenderCache.clear()
        RenderCache.dirForTest = before
        FrameSnap.clearForTest(); K75MediaPlatform.reset()
        dir.deleteRecursively()
    }

    /** The part being rendered, as the encoder makes it: a frame past its end when the timeline goes on. */
    private fun write(t: K75MediaTransformerShadow, hole: Boolean = false, csd: Int = 1) {
        val (a, b) = RenderCache.current!!
        val n = Math.round((b - a) * 25).toInt() + if (b < 5.99) 1 else 0
        val times = List(n) { it * 40_000L }
        t.path.writeBytes(K75MediaMovie.video(if (hole) listOf(0L) else times, csd = csd).bytes())
    }

    private fun begin(todo: List<RenderCache.Chunk> = chunks, canWork: () -> Boolean = { true }, onChunk: () -> Unit = {}) =
        K75MediaPlatform.begin { runBlocking { RenderCache.render(ctx, snap, uriOf, emptyMap(), todo, canWork, onChunk = onChunk).fold({ it }, { throw it }) } }

    private fun render(todo: List<RenderCache.Chunk> = chunks) = K75MediaPlatform.end(begin(todo))
    private fun files(end: String) = dir.list()!!.filter { it.endsWith(end) }
    private fun fileOf(c: RenderCache.Chunk) = File(dir, "${c.hash}.mp4")

    /** A marker on the single writer finishes after all previously queued metadata writes. */
    private fun notesWritten() {
        val writer = ReflectionHelpers.getStaticField<Lazy<ExecutorService>>(RenderCache::class.java, "noteWriter\$delegate")
        val last = writer.value.submit(Runnable {})
        K75MediaPlatform.until("the files' notes are written") { last.isDone }
    }

    private fun atRest() {
        notesWritten()
        assertNull(RenderCache.progress)
        assertNull(RenderCache.current)
        assertEquals(emptyList<String>(), files(".tmp") + files(".cut"))
        assertEquals(0, K75MediaPlatform.openExtractors.get())
        assertTrue(K75MediaPlatform.muxers.all { it.released })
    }

    @Test fun everyPartIsRenderedCutToItsFramesAndJoinedForPlayback() {
        var told = 0
        assertEquals(4, K75MediaPlatform.end(begin(onChunk = { told++ })))
        assertEquals(4, told)
        for (c in chunks) {
            val n = Math.round((c.b - c.a) * 25).toInt()
            assertEquals("${c.a}–${c.b}", List(n) { it * 40_000L }, K75MediaMovie.of(fileOf(c)).times("video"))
            assertTrue(RenderCache.isReady(c))
        }
        atRest()
        assertEquals("nothing is rendered twice", 0, render())
        assertEquals(4, K75MediaPlatform.transforms.size)
        RenderCache.joinRuns(chunks)
        val (_, at, joined) = RenderCache.diagFiles(chunks).single { it.first == "join" }
        assertEquals(0.0, at, 0.0)
        assertEquals("one film without a gap or a doubled frame", List(150) { it * 40_000L }, K75MediaMovie.of(joined).times("video"))
        val plan = RenderCache.substitute(LayerPlanner.plan(snap) { 10.0 }!!, chunks)
        assertEquals("playback plays it as one piece", Uri.fromFile(joined), RenderCache.uriOf(plan.layers.single().segs.single().src.item))
        // joined already: left as it is
        val muxers = K75MediaPlatform.muxers.size
        RenderCache.joinRuns(chunks)
        assertEquals(muxers, K75MediaPlatform.muxers.size)
        // its media cleared: every file made of it goes
        assertTrue(RenderCache.sizeOf(setOf(src.toString())) > 0)
        assertTrue(RenderCache.clearFor(setOf(src.toString())) > 0)
        assertEquals(emptyList<String>(), files(".mp4"))
        assertFalse(chunks.any { RenderCache.isReady(it) })
    }

    @Test fun partsEncodedDifferentlyAreNotJoinedAcross() {
        var n = 0
        K75MediaPlatform.onTransform = { write(it, csd = if (n++ >= 2) 9 else 1); it.complete() }
        // (the last part isn't cut, so its file is the encoder's own)
        assertEquals(4, render())
        RenderCache.joinRuns(chunks)
        val join = RenderCache.diagFiles(chunks).filter { it.first == "join" }.minBy { it.second }.third
        assertEquals("the first two only", 85, K75MediaMovie.of(join).times("video").size)
    }

    @Test fun aPartWithAHoleIsRenderedOnceMoreAndAFailureTwiceEndsIt() {
        K75MediaPlatform.onTransform = { write(it, hole = K75MediaPlatform.transforms.size == 1); it.complete() }
        assertEquals(1, render(chunks.take(1)))
        assertEquals(2, K75MediaPlatform.transforms.size)
        assertEquals(65, K75MediaMovie.of(fileOf(chunks[0])).times("video").size)
        atRest()
        K75MediaPlatform.transforms.clear()
        K75MediaPlatform.onTransform = { it.path.writeText("half"); it.fail("the encoder is busy") }
        assertThrows(Exception::class.java) { render(chunks.drop(1)) }
        assertEquals("the next part isn't begun", 2, K75MediaPlatform.transforms.size)
        assertEquals(listOf("${chunks[0].hash}.mp4"), files(".mp4"))
        atRest()
    }

    @Test fun aDamagedFileOnDiskIsThrownAwayAndRenderedAgain() {
        fileOf(chunks[0]).writeText("not a film")
        assertFalse(RenderCache.isReady(chunks[0]))
        assertFalse(fileOf(chunks[0]).exists())
        // whole but ending a second early: as useless
        fileOf(chunks[1]).writeBytes(K75MediaMovie.video(List(2) { it * 40_000L }).bytes())
        assertFalse(RenderCache.isReady(chunks[1]))
        assertEquals(2, render(chunks.take(2)))
        assertTrue(RenderCache.isReady(chunks[0]) && RenderCache.isReady(chunks[1]))
    }

    @Test fun playbackStopsAPartAndItIsRenderedFromItsStartAfterwards() {
        var allowed = true
        K75MediaPlatform.onTransform = {}
        val f = begin(chunks.take(1), { allowed })
        K75MediaPlatform.until("the render has begun") { K75MediaPlatform.transforms.size == 1 }
        allowed = false
        K75MediaPlatform.until("the render is stopped") { K75MediaPlatform.transforms[0].cancelled }
        assertFalse(f.isDone)
        K75MediaPlatform.onTransform = { write(it); it.complete() }
        allowed = true
        assertEquals(1, K75MediaPlatform.end(f))
        assertEquals(2, K75MediaPlatform.transforms.size)
        assertTrue("each try its own file", K75MediaPlatform.transforms[0].path != K75MediaPlatform.transforms[1].path)
        atRest()
    }

    @Test fun anEditedTimelineEndsTheRenderAndLeavesTheRestToTheNext() {
        K75MediaPlatform.onTransform = {}
        val f = begin()
        K75MediaPlatform.until("the render has begun") { K75MediaPlatform.transforms.size == 1 }
        RenderCache.stopForClear()
        assertEquals(0, K75MediaPlatform.end(f))
        assertTrue(K75MediaPlatform.transforms.single().cancelled)
        assertEquals(emptyList<String>(), files(".mp4"))
        atRest()
        // the part under way is still wanted: it is finished, the others are left
        RenderCache.wanted = chunks.mapTo(HashSet()) { it.hash }
        K75MediaPlatform.onTransform = { write(it); RenderCache.generation++; it.complete() }
        assertEquals(1, render())
        assertEquals(1, files(".mp4").size)
        atRest()
    }

    @Test fun aPartWhoseProjectWasClearedMeanwhileIsNotPutBack() {
        K75MediaPlatform.onTransform = { write(it); RenderCache.clearFor(setOf(src.toString())); it.complete() }
        assertEquals(0, render())
        assertEquals(emptyList<String>(), files(".mp4"))
        assertFalse(RenderCache.isReady(chunks[0]))
        atRest()
    }

    @Test fun aStretchRenderedByItselfHoldsExactlyItsFrames() {
        val out = File(dir, "stretch.mov")
        fun stretch() = K75MediaPlatform.offMain { runBlocking { RenderCache.renderRange(ctx, snap, uriOf, emptyMap(), 1.0, 2.0, out).isSuccess } }
        K75MediaPlatform.onTransform = { t -> t.path.writeBytes(K75MediaMovie.video(List(26) { it * 40_000L }).bytes()); t.complete() }
        assertTrue(stretch())
        assertEquals(List(25) { it * 40_000L }, K75MediaMovie.of(out).times("video"))
        assertFalse(File(out.path + ".tmp").exists())
        K75MediaPlatform.onTransform = { it.path.writeText("half"); it.fail("no") }
        assertFalse(stretch())
        assertFalse(out.exists() || File(out.path + ".tmp").exists())
    }
}

/** A still read through the video chain: the frame it gives, and that no job outlives its read. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K75MediaTransformerShadow::class, K75MediaGlShadow::class])
class K75MediaVideoStillRunTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val uri = Uri.parse("file:///media/k75.mp4")
    private val gate get() = ReflectionHelpers.getStaticField<StopGate>(VideoStill::class.java, "gate")

    @Before fun setUp() = K75MediaPlatform.reset()

    @After fun tearDown() {
        VideoStill.cancelFailsForTest = false
        VideoStill.holdStartForTest = 0; VideoStill.holdStartReads.set(0)
        VideoStill.attemptsForTest().forEach { gate.stopped(it.id) }
        K75MediaPlatform.reset()
    }

    private fun grab(waitMs: Long = 10_000, box: Int = 4) = K75MediaPlatform.offMain { VideoStill.grabFrame(ctx, uri, 1.5, box, waitMs) }

    /** The read's own effect in the chain, set up for 8×4 pictures. */
    private fun reader(t: K75MediaTransformerShadow): BaseGlShaderProgram {
        val effects = t.composition.sequences[0].editedMediaItems[0].effects.videoEffects
        val capture = effects.first { it.javaClass.name.contains("VideoStill") } as GlEffect
        return (capture.toGlShaderProgram(ctx, false) as BaseGlShaderProgram).apply { configure(8, 4) }
    }

    private fun stopped() {
        assertTrue(K75MediaPlatform.transforms.all { it.cancelled })
        assertEquals(0, VideoStill.tempFilesForTest(ctx))
        assertFalse(VideoStill.stopUnconfirmed())
    }

    @Test fun theFirstFrameIsReadWithItsSixteenBitsAndItsTime() {
        K75MediaPlatform.readBytes += listOf(0x80.toByte(), 0x10.toByte())
        K75MediaPlatform.onTransform = { t -> reader(t).apply { drawFrame(7, 1000); drawFrame(7, 41_000); release() } }
        val f = grab()!!
        assertEquals("fitted in the box, its shape kept", 4 to 2, f.width to f.height)
        for (c in 0..3) assertEquals(0x8010, f.sample(3, 1, c))
        assertEquals("the read's start (1 ms early) and the frame's time in it", 1_500_000L, f.ptsUs)
        assertEquals("the second frame isn't read", 2, K75MediaPlatform.reads.get())
        val a = VideoStill.attemptsForTest().last()
        assertEquals(2, a.drawn.get())
        assertTrue(a.configured && a.cancelOk && !a.timedOut && !a.unconfirmed)
        assertEquals(1_499_000L, a.fromUs)
        val item = K75MediaPlatform.transforms.single().composition.sequences[0].editedMediaItems[0]
        assertTrue(item.removeAudio)
        assertEquals(1_799_000L, item.mediaItem.clippingConfiguration.endPositionUs)
        stopped()
        // never enlarged
        assertEquals(8 to 4, grab(box = 1000)!!.let { it.width to it.height })
    }

    @Test fun aFailedReadGivesNoFrameAndTheNextOneRuns() {
        K75MediaPlatform.onTransform = { it.fail("no decoder") }
        assertNull(grab())
        assertFalse(VideoStill.attemptsForTest().last().timedOut)
        K75MediaPlatform.onTransform = { throw IllegalStateException("start failed") }
        assertNull(grab())
        stopped()
        K75MediaPlatform.onTransform = { t -> reader(t).drawFrame(7, 0) }
        assertNotNull(grab())
        stopped()
    }

    @Test fun aFrameThatComesAfterTheWaitIsNobodys() {
        lateinit var late: BaseGlShaderProgram
        K75MediaPlatform.onTransform = { late = reader(it) }
        assertNull(grab(waitMs = 300))
        val a = VideoStill.attemptsForTest().last()
        assertTrue(a.timedOut && a.configured)
        stopped()
        late.drawFrame(7, 0)
        assertEquals(1, a.late.get())
        assertEquals(-1L, a.ptsUs)
    }

    @Test fun aReadThatGaveUpBeforeItsStartStartsNothing() {
        VideoStill.holdStartForTest = 60_000; VideoStill.holdStartReads.set(1)
        assertNull(grab(waitMs = 100))
        shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMinutes(2))
        assertTrue(K75MediaPlatform.transforms.isEmpty())
        assertEquals(60_000L, VideoStill.attemptsForTest().last().startHeldMs)
        stopped()
    }

    @Test fun aJobThatCannotBeStoppedHoldsEveryLaterReadBack() {
        K75MediaPlatform.onTransform = { t -> reader(t).drawFrame(7, 0) }
        VideoStill.cancelFailsForTest = true
        val e = assertThrows(StopGate.Unstopped::class.java) { grab() }
        assertTrue(e.message, e.message!!.contains("cancel failed"))
        val held = VideoStill.attemptsForTest().last()
        assertTrue(held.unconfirmed && VideoStill.stopUnconfirmed())
        assertTrue(VideoStill.gateState().contains("read ${held.id}"))
        VideoStill.cancelFailsForTest = false
        assertThrows(StopGate.Unstopped::class.java) { grab() }
        assertNotNull(VideoStill.attemptsForTest().last().refused)
        assertEquals("the refused read started nothing", 1, K75MediaPlatform.transforms.size)
        assertEquals(0, VideoStill.tempFilesForTest(ctx))
        // stopped after all: the way is open again
        gate.stopped(held.id)
        assertNotNull(grab())
        stopped()
    }

    @Test fun theMainThreadMayNotRead() {
        assertThrows(IllegalStateException::class.java) { VideoStill.grabFrame(ctx, uri, 0.0, 4) }
        assertTrue(K75MediaPlatform.transforms.isEmpty())
    }
}
