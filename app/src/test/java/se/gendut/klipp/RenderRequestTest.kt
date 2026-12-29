package se.gendut.klipp

import android.net.Uri
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.FrameSnap
import se.gendut.klipp.engine.LayerPlanner
import se.gendut.klipp.engine.Perf
import se.gendut.klipp.engine.RenderCache
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.VideoPipeline
import java.io.File

/** "Render selection": what was asked for is made, or said to have failed – never dropped or left waiting in silence. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K75MediaTransformerShadow::class, K75MediaMuxerShadow::class, K75MediaExtractorShadow::class])
class RenderRequestTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private lateinit var dir: File
    private lateinit var src: Uri
    private lateinit var snap: Snapshot
    private lateinit var chunks: List<RenderCache.Chunk>
    private var before: File? = null

    @Before fun setUp() {
        K75MediaPlatform.reset(); FrameSnap.clearForTest()
        RenderCache.init(ctx)
        before = RenderCache.dirForTest
        dir = File(ctx.cacheDir, "render-request").apply { deleteRecursively(); mkdirs() }
        RenderCache.dirForTest = dir
        RenderCache.clear()
        src = Uri.fromFile(File(ctx.cacheDir, "request-source-${System.nanoTime()}.mp4").apply { writeBytes(K75MediaMovie.video(List(250) { it * 40_000L }).bytes()) })
        Perf.hdrForTest(src, false)
        snap = Snapshot.parse(JSONObject(javaClass.classLoader!!.getResource("snapshot_fx.json")!!.readText()))
        chunks = RenderCache.chunks(LayerPlanner.plan(snap) { 10.0 }!!, { null }, { src }, 25.0, VideoPipeline.renderShortFor(1280, 720))
        RenderCache.wanted = chunks.mapTo(HashSet()) { it.hash }
    }

    @After fun tearDown() {
        RenderCache.wanted = emptySet()
        RenderCache.renderAll = false; RenderCache.renderRange = null
        RenderCache.clear()
        RenderCache.dirForTest = before
        FrameSnap.clearForTest(); K75MediaPlatform.reset()
        dir.deleteRecursively()
    }

    private fun ask(range: ClosedFloatingPointRange<Double>?) { RenderCache.renderRange = range; RenderCache.renderAll = true }

    private fun render(todo: List<RenderCache.Chunk>): Int = K75MediaPlatform.end(K75MediaPlatform.begin {
        runBlocking { RenderCache.render(ctx, snap, { src }, emptyMap(), todo, canWork = { true }) {}.fold({ it }, { throw it }) }
    })

    private fun write(t: K75MediaTransformerShadow) {
        val (a, b) = RenderCache.current!!
        t.path.writeBytes(K75MediaMovie.video(List(Math.round((b - a) * 25).toInt() + if (b < 5.99) 1 else 0) { it * 40_000L }).bytes())
    }

    @Test fun aRenderThatEndsLateLeavesANewerRequest() {
        ask(0.0..1.0)
        val old = RenderCache.request
        ask(2.88..6.0)
        val new = RenderCache.request
        assertFalse("another stretch", RenderCache.endRequest(old))
        assertTrue(RenderCache.renderAll)
        assertEquals(2.88..6.0, RenderCache.renderRange)
        assertTrue(RenderCache.endRequest(new))
        assertFalse(RenderCache.renderAll)
        assertNull(RenderCache.renderRange)
        assertFalse("over already", RenderCache.endRequest(new))
    }

    @Test fun theSameStretchAskedForAgainIsANewRequest() {
        val track = RenderCache.RequestTrack()
        ask(2.88..6.0)
        val old = RenderCache.request
        track.begin(old)
        assertTrue(track.goesOnWithout("a", setOf("b")))
        assertTrue(track.goesOnUnfinished(setOf("b")))
        // stopped with the chip, and asked for again before the old render is done
        RenderCache.renderAll = false; RenderCache.renderRange = null
        assertFalse("stopped", RenderCache.isCurrent(old))
        ask(2.88..6.0)
        val new = RenderCache.request
        assertFalse(RenderCache.isCurrent(old))
        assertTrue(RenderCache.isCurrent(new))
        assertFalse("the old render doesn't answer for it", RenderCache.endRequest(old))
        assertTrue(RenderCache.renderAll)
        assertEquals(2.88..6.0, RenderCache.renderRange)
        // and nothing the old one passed over counts against it
        track.begin(new)
        assertFalse(track.leaves("a", asked = false))
        assertTrue(track.goesOnUnfinished(setOf("b")))
        assertTrue(RenderCache.endRequest(new))
    }

    /** The list is worked out again for the same stretch asked for anew: the flow App.kt collects must tell them apart. */
    @Test fun theRequestNumberRisesOnlyWhenAskedFor() {
        val n = RenderCache.request
        ask(null)
        assertEquals(n + 1, RenderCache.request)
        ask(null)
        assertEquals("asked for again while waiting", n + 2, RenderCache.request)
        RenderCache.renderAll = false
        assertEquals(n + 2, RenderCache.request)
    }

    @Test fun clearingForgetsTheStretchToo() {
        ask(2.88..6.0)
        RenderCache.clear()
        assertFalse(RenderCache.renderAll)
        assertNull("the next request for the timeline is for all of it", RenderCache.renderRange)
    }

    @Test fun aNeededPartThatFailsDoesNotStopThePartsAskedFor() {
        val track = RenderCache.RequestTrack()
        val needed = chunks[0]
        val own = chunks.drop(1)
        val hashes = own.mapTo(HashSet()) { it.hash }
        track.begin(1)
        K75MediaPlatform.onTransform = { it.fail("the encoder is busy") }
        assertThrows(Exception::class.java) { render(chunks) }
        assertEquals(needed.hash, RenderCache.lastPart)
        assertTrue(track.goesOnWithout(RenderCache.lastPart, hashes))
        // the next list for the same request
        track.begin(1)
        assertTrue(track.leaves(needed.hash, asked = false))
        K75MediaPlatform.onTransform = { write(it); it.complete() }
        assertEquals(own.size, render(chunks.filter { !track.leaves(it.hash, it.hash in hashes) }))
        assertTrue(own.all { RenderCache.isReady(it) })
        assertFalse(RenderCache.isReady(needed))
        // the request over: the needed part is tried again as before
        track.begin(null)
        assertFalse(track.leaves(needed.hash, asked = false))
    }

    @Test fun aFailedPartEndsTheRequestWhenItIsAskedForOrFailsAgain() {
        val track = RenderCache.RequestTrack()
        track.begin(1)
        assertFalse("asked for itself", track.goesOnWithout("a", setOf("a", "b")))
        assertFalse("failed before any part", track.goesOnWithout(null, setOf("b")))
        assertFalse("nothing left to make", track.goesOnWithout("a", emptySet()))
        assertTrue(track.goesOnWithout("a", setOf("b")))
        assertFalse("never round and round", track.goesOnWithout("a", setOf("b")))
        assertFalse("asked for now: tried", track.leaves("a", asked = true))
    }

    @Test fun partsPassedOverAreTriedOnceMoreAndThenTold() {
        val track = RenderCache.RequestTrack()
        track.begin(1)
        assertTrue(track.goesOnUnfinished(setOf("a", "b")))
        track.begin(1)
        track.made("b")
        assertFalse("left twice, though another was made", track.goesOnUnfinished(setOf("a")))
        // another request begins afresh
        track.begin(2)
        assertTrue(track.goesOnUnfinished(setOf("a")))
        assertTrue("another key (its proxy finished): not tried yet", track.goesOnUnfinished(setOf("a2")))
    }

    @Test fun partsTrimmedAwayAreNotMadeRoundAndRound() {
        val track = RenderCache.RequestTrack()
        track.begin(1)
        // everything is made, and the oldest deleted for space
        listOf("a", "b", "c").forEach { track.made(it) }
        assertFalse(track.goesOnUnfinished(setOf("a")))
        // one that was ready before and went for space is made once, whatever goes instead
        track.begin(2)
        track.made("b")
        assertTrue(track.goesOnUnfinished(setOf("a")))
        track.made("a")
        assertFalse(track.goesOnUnfinished(setOf("b")))
    }
}
