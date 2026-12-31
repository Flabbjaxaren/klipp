package se.gendut.klipp

import android.net.Uri
import android.os.Build
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import se.gendut.klipp.K75MediaPlatform.until
import se.gendut.klipp.engine.BackgroundWork
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.DecodeCalibration
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.GradeNodeEffect
import se.gendut.klipp.engine.NodeCache
import se.gendut.klipp.engine.Perf
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.Wheel
import java.io.File

/** The node cache's work: a clip's file is made, replaced, stopped and thrown away – with the encoder's part played by the test. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K75MediaTransformerShadow::class])
class K90ColorNodeCacheTest {
    private val ctx = RuntimeEnvironment.getApplication()
    private val snap = Snapshot.parse(JSONObject(javaClass.classLoader!!.getResource("snapshot.json")!!.readText()))
    private val clip = snap.sequence!!.video[0].clips.first()
    private val uri = Uri.parse("file:///color-k90/cache.mp4")
    private val node = GradeNode(1, gain = Wheel(0.2f, 0f, 0.1f), cache = true)
    private val grade = ClipGrade(listOf(node, GradeNode(2, sat = 1.3f)))
    private val changed = grade.copy(nodes = listOf(node.copy(sat = 0.5f), grade.nodes[1]))
    private val uncached = grade.copy(nodes = listOf(node.copy(cache = false), grade.nodes[1]))
    private val dir = File(ctx.filesDir, "nodecache")
    private val transforms get() = K75MediaPlatform.transforms

    @Before fun setUp() {
        K75MediaPlatform.reset()
        BackgroundWork.export(false)
        NodeCache.init(ctx)
        ReflectionHelpers.setField(NodeCache, "app", ctx) // (kept from the test before: another application's folder)
        DecodeCalibration.init(ctx)
        Perf.hdrForTest(uri, false)
        NodeCache.clear(ctx)
        colorsChecked("id")
    }

    @After fun tearDown() {
        BackgroundWork.export(true)
        NodeCache.clear(ctx)
        sync(null)
        NodeCache.clear(ctx)
        BackgroundWork.export(false)
        Perf.hdrForTest(uri, null)
        DecodeCalibration.decodingChanged()
        K75MediaPlatform.reset()
    }

    /** What an earlier check of this phone's colors saved ([result] null: never checked). */
    private fun colorsChecked(result: String?) {
        DecodeCalibration.decodingChanged()
        val e = ctx.getSharedPreferences("decodecal", 0).edit().clear()
        if (result != null) for (ten in listOf(true, false)) {
            val (mime, profile) = DecodeCalibration.formatFor(ten)
            e.putString("v1|${Build.FINGERPRINT}|$mime|${profile != null}" + if (androidx.media3.effect.KlippPrecision.sdrYuv) "|yuv" else "", result)
        }
        e.commit()
    }

    private fun sync(g: ClipGrade?) = NodeCache.sync(ctx, snap, if (g == null) emptyMap() else mapOf(clip.id to g)) { uri }
    private fun request(g: ClipGrade) = NodeCache.request(clip, uri, snap.media.first { it.id == clip.item }.duration.takeIf { it > 0 }, g)!!
    private fun assertStatus(id: Int, vararg args: Any) = assertEquals(Str.t(id, *args), NodeCache.status(clip.id))

    /** The [n]th render has begun and told how far it is. */
    private fun rendering(n: Int): K75MediaTransformerShadow {
        until("render $n") { transforms.size == n && NodeCache.progress[clip.id] == 50 }
        return transforms[n - 1]
    }

    /** The clip's file for [g], made. */
    private fun made(g: ClipGrade, n: Int, text: String = "picture"): File {
        sync(g)
        val t = rendering(n)
        t.path.writeText(text)
        t.complete()
        val key = request(g).key
        until("the file is there") { NodeCache.hasForTest(key) }
        return File(t.path.path.removeSuffix(".tmp"))
    }

    // ------------------------------------------------------------------ made and replaced

    @Test fun aCachedNodeIsRenderedFromTheOriginalAndThenPlayed() {
        sync(grade)
        assertStatus(R.string.nodecache_status_queued)
        val t = rendering(1)
        assertStatus(R.string.nodecache_status_caching, 50)
        val r = request(grade)
        assertEquals("not the finished file's name until it is finished", "tmp", t.path.extension)
        val item = t.composition.sequences.single().editedMediaItems.single()
        assertEquals(uri, item.mediaItem.localConfiguration!!.uri)
        assertEquals((r.start * 1e6).toLong(), item.mediaItem.clippingConfiguration.startPositionUs)
        assertEquals((r.end * 1e6).toLong(), item.mediaItem.clippingConfiguration.endPositionUs)
        assertTrue(item.removeAudio)
        assertEquals("the node after the point is not in the file", 1, item.effects.videoEffects.filterIsInstance<GradeNodeEffect>().size)
        sync(grade)
        assertEquals("asked for again meanwhile: still the one render", 1, transforms.size)

        t.path.writeText("picture")
        t.complete()
        until("it is there") { NodeCache.hasForTest(r.key) }
        assertStatus(R.string.nodecache_status_cached)
        assertFalse(t.path.exists())
        assertEquals("picture", NodeCache.lookup(r, r.start, r.end)!!.file.readText())
        assertEquals(7L, NodeCache.sizeOf(ctx, setOf(uri.toString())))
    }

    @Test fun aNewGradesFileTakesTheOldOnesPlace() {
        val old = made(grade, 1)
        val new = made(changed, 2)
        assertNotEquals(old, new)
        until("the old one is deleted") { !old.exists() }
        assertFalse(NodeCache.hasForTest(request(grade).key))
        assertTrue(new.exists())
        sync(uncached)
        assertFalse("the clip no longer caches", new.exists())
        assertNull(NodeCache.status(clip.id))
        assertEquals(2, transforms.size)
    }

    @Test fun aGradeChangedMidwayStopsTheRender() {
        sync(grade)
        val first = rendering(1)
        sync(changed)
        assertTrue(first.cancelled)
        val second = rendering(2)
        assertNotEquals(first.path, second.path)
        second.path.writeText("new")
        second.complete()
        until("the new one is there") { NodeCache.hasForTest(request(changed).key) }
        assertFalse(NodeCache.hasForTest(request(grade).key))
    }

    @Test fun aRenderTheClipNoLongerWantsWhileItIsPreparedNeverStarts() {
        sync(grade)
        sync(null) // (the file is still being probed)
        assertTrue(NodeCache.progress.isEmpty())
        made(changed, 1)
        assertFalse(NodeCache.hasForTest(request(grade).key))
    }

    // ------------------------------------------------------------------ failures and stops

    @Test fun aFailedRenderIsToldAndNotTriedAgainForTheSameGrade() {
        for ((i, fail) in listOf<(K75MediaTransformerShadow) -> Unit>({ it.path.writeText("half"); it.fail("the encoder broke") }, { throw IllegalStateException("no codec") }).withIndex()) {
            val g = if (i == 0) grade else changed
            K75MediaPlatform.onTransform = fail
            sync(g)
            until("it has failed") { NodeCache.status(clip.id) == Str.t(R.string.nodecache_status_failed) }
            assertFalse("the half file is gone", transforms[i].path.exists())
            sync(g)
            assertTrue(NodeCache.progress.isEmpty())
            assertEquals(i + 1, transforms.size)
        }
        // cleared by the person: it may be tried again
        K75MediaPlatform.onTransform = {}
        NodeCache.clear(ctx)
        made(grade, 3)
        assertStatus(R.string.nodecache_status_cached)
    }

    @Test fun anExportGoesFirstAndTheRenderIsMadeAgainAfterIt() {
        sync(grade)
        val first = rendering(1)
        first.path.writeText("half")
        BackgroundWork.export(true)
        until("it has stopped") { first.cancelled }
        assertFalse(first.path.exists())
        assertStatus(R.string.nodecache_status_waiting)
        assertEquals(1, transforms.size)
        BackgroundWork.export(false)
        val second = rendering(2)
        assertEquals(first.path, second.path)
        second.path.writeText("whole")
        second.complete()
        until("it is there") { NodeCache.hasForTest(request(grade).key) }
    }

    // ------------------------------------------------------------------ one project's files

    @Test fun clearingOneProjectLeavesTheOthersFiles() {
        val mine = made(grade, 1, "12345")
        val other = File(dir, "other.mp4").apply { writeText("other") }
        NodeCache.putReadyForTest("other", other, "file:///color-k90/other.mp4")
        val outside = File(ctx.cacheDir, "outside.mp4").apply { writeText("not ours") }
        NodeCache.putReadyForTest("outside", outside, uri.toString())
        sync(changed)
        val running = rendering(2)
        running.path.writeText("half")

        assertEquals("only the cache's own files count", 5L, runBlocking { NodeCache.clearFor(ctx, setOf(uri.toString())) })
        assertFalse(mine.exists())
        assertTrue(running.cancelled)
        assertFalse(running.path.exists())
        assertNull(NodeCache.status(clip.id))
        assertTrue(other.exists() && NodeCache.hasForTest("other"))
        assertTrue("a file outside the folder is never deleted", outside.exists() && NodeCache.hasForTest("outside"))
        assertEquals(5L, NodeCache.sizeOf(ctx, setOf("file:///color-k90/other.mp4")))
        assertEquals(0L, runBlocking { NodeCache.clearFor(ctx, setOf("file:///color-k90/nothing.mp4")) })
        assertTrue(outside.delete())
    }

    /** A file from before sources were kept: the clip that asks for exactly it proves where it came from. */
    @Test fun anOldFilesSourceIsLearnedFromTheClipThatUsesIt() {
        dir.mkdirs()
        val f = File(dir, "old.mp4").apply { writeText("0123456789") }
        NodeCache.putReadyForTest(request(grade).key, f, null)
        assertEquals(0L, NodeCache.sizeOf(ctx, setOf(uri.toString())))
        sync(grade)
        assertStatus(R.string.nodecache_status_cached)
        assertEquals(10L, NodeCache.sizeOf(ctx, setOf(uri.toString())))
        assertTrue(transforms.isEmpty())
    }

    @Test fun theFilesAreFoundAgainAtTheNextStart() {
        val f = made(grade, 1)
        val key = request(grade).key
        val index = File(dir, "index.json")
        val o = JSONObject(index.readText())
        o.getJSONObject("files").put("gone", JSONObject().put("f", File(dir, "gone.mp4").path).put("a", 0.0).put("b", 1.0))
        o.getJSONObject("clips").put("not a clip", "gone")
        index.writeText(o.toString())
        for (m in listOf("ready", "byClip")) ReflectionHelpers.getField<MutableMap<*, *>>(NodeCache, m).clear()
        assertFalse(NodeCache.hasForTest(key))

        ReflectionHelpers.setField(NodeCache, "app", null)
        NodeCache.init(ctx)
        assertTrue(NodeCache.hasForTest(key))
        assertFalse("its file no longer exists", NodeCache.hasForTest("gone"))
        assertEquals(f.length(), NodeCache.sizeOf(ctx, setOf(uri.toString())))
        // it is still known as the clip's: uncaching takes it away, and the index forgets it
        sync(uncached)
        assertFalse(f.exists())
        assertFalse(JSONObject(index.readText()).getJSONObject("files").has(key))
    }

    // ------------------------------------------------------------------ the color check before the first file

    @Test fun theFirstFileWaitsForTheColorCheckAndIsMadeEvenIfThatFails() {
        colorsChecked(null)
        sync(grade)
        until("the check has begun") { transforms.size == 1 }
        assertEquals("coded.mp4", transforms[0].path.name)
        assertStatus(R.string.nodecache_status_caching, 0)
        transforms[0].fail("no encoder")
        val t = rendering(2)
        assertEquals("tmp", t.path.extension)
        t.path.writeText("picture")
        t.complete()
        until("it is there") { NodeCache.hasForTest(request(grade).key) }
        assertNull("a check that failed corrects nothing", NodeCache.correction(NodeCache.Entry(t.path, 0.0, 1.0, false)))
    }

    @Test fun nothingIsRenderedForAClipLeftDuringTheColorCheck() {
        colorsChecked(null)
        sync(grade)
        until("the check has begun") { transforms.size == 1 }
        sync(null)
        transforms[0].fail("no encoder")
        until("the check has ended") { DecodeCalibration.isChecked(ctx, DecodeCalibration.formatFor(true).first, false) }
        assertTrue(NodeCache.progress.isEmpty())
        // the queue goes on with the next one
        made(changed, 2)
    }

    @Test fun aSavedCorrectionIsUsedAndABrokenOneIsNot() {
        val e = NodeCache.Entry(File(dir, "x.mp4"), 0.0, 1.0, false)
        val m = FloatArray(12) { 0.01f * it }
        colorsChecked(m.joinToString(","))
        assertArrayEquals(m, NodeCache.correction(e), 1e-6f)
        for (s in listOf("id", "1,2,3", "")) {
            colorsChecked(s)
            assertNull("\"$s\"", NodeCache.correction(e))
        }
    }
}
