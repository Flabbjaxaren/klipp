package se.gendut.klipp

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.RenderCache
import se.gendut.klipp.engine.RenderCache.Chunk
import se.gendut.klipp.engine.Snapshot
import java.io.File

/** The pre-rendered files: a broken one is thrown away, what plays from them, clearing, and how early a part is read. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MediaCoverageRenderCacheTest {
    private val ctx = RuntimeEnvironment.getApplication()
    private val dir = kotlin.io.path.createTempDirectory("render-cache").toFile()
    private val dirWas = RenderCache.dirForTest
    private val autoWas = RenderCache.auto
    private val haltedWas = RenderCache.halted
    /** Frames the files are read as holding, 30 a second. */
    private var frames = 60

    @Before fun setUp() {
        RenderCache.dirForTest = dir
        RenderCache.frameTimesForTest = { (0 until frames).map { it * 33_333L } }
    }

    @After fun tearDown() {
        RenderCache.dirForTest = dir
        RenderCache.clear()
        RenderCache.states = emptyList()
        RenderCache.setAuto(ctx, autoWas); RenderCache.halted = haltedWas
        RenderCache.frameTimesForTest = null
        RenderCache.dirForTest = dirWas
        dir.deleteRecursively()
    }

    private fun put(hash: String, size: Int = 10) = File(dir, "$hash.mp4").apply { writeBytes(ByteArray(size)) }

    private fun snap(edit: (JSONObject) -> Unit = {}): Snapshot {
        val o = JSONObject(javaClass.classLoader!!.getResource("snapshot_fx.json")!!.readText())
        edit(o)
        return Snapshot.parse(o)
    }

    // ------------------------------------------------------------------ files

    @Test fun aFileThatEndsEarlyIsThrownAwayAndTheNextOneCounts() {
        val c = Chunk(1.0, 3.0, "c0a0000001", heavy = true)
        assertFalse("nothing there", RenderCache.isReady(c))
        put(c.hash, 0)
        assertFalse("empty", RenderCache.isReady(c))
        frames = 30 // one second of two
        val f = put(c.hash)
        assertFalse(RenderCache.isReady(c)); assertFalse(f.exists())
        frames = 60
        put(c.hash)
        assertTrue(RenderCache.isReady(c)); assertTrue(f.exists())
    }

    @Test fun aPartWithoutItsOwnFilePlaysFromALongerOne() {
        val c = Chunk(1.0, 3.0, "c0b0000001", heavy = false, longer = listOf("c0b0000002" to 0.0, "c0b0000003" to 1.5))
        assertFalse(RenderCache.isReady(c)); assertEquals("", RenderCache.usedFiles(listOf(c)))
        val long = put("c0b0000003")
        assertTrue(RenderCache.isReady(c))
        val id = RenderCache.usedFiles(listOf(c)).toLong()
        assertTrue(RenderCache.isChunk(id)); assertFalse(RenderCache.isChunk(1)); assertFalse("a reversed clip's", RenderCache.isChunk(-2))
        assertEquals(Uri.fromFile(long), RenderCache.uriOf(id))
        // its own file goes before the longer one
        val own = put(c.hash)
        assertEquals(Uri.fromFile(own), RenderCache.uriOf(RenderCache.usedFiles(listOf(c)).toLong()))
        long.delete()
        assertNull("a file deleted is not played", RenderCache.uriOf(id))
        assertNull(RenderCache.uriOf(1))
    }

    @Test fun theDiagnosticsListTheFilesInTimelineOrder() {
        val first = Chunk(0.0, 2.0, "c0c0000001", heavy = true); val later = Chunk(4.0, 6.0, "c0c0000002", heavy = true)
        val empty = Chunk(2.0, 4.0, "c0c0000003", heavy = true); val missing = Chunk(6.0, 8.0, "c0c0000004", heavy = true)
        val f1 = put(first.hash); val f2 = put(later.hash); put(empty.hash, 0)
        assertEquals(listOf(Triple("chunk", 0.0, f1), Triple("chunk", 4.0, f2)), RenderCache.diagFiles(listOf(later, missing, empty, first)))
    }

    @Test fun clearingDeletesTheFilesAndMarksThePartsAsNotRendered() {
        val c = Chunk(0.0, 2.0, "c0d0000001", heavy = true)
        put(c.hash, 40); put("c0d0000002", 2)
        assertTrue(RenderCache.isReady(c))
        val id = RenderCache.usedFiles(listOf(c)).toLong()
        RenderCache.states = listOf(RenderCache.ChunkState(0.0, 2.0, ready = true, heavy = true))
        RenderCache.renderAll = true
        assertEquals(42L, RenderCache.bytes())
        val cleared = RenderCache.cleared; val revision = RenderCache.revision
        RenderCache.clear()
        assertEquals(0L, RenderCache.bytes())
        assertFalse(RenderCache.isReady(c)); assertNull(RenderCache.uriOf(id))
        assertEquals(listOf(RenderCache.ChunkState(0.0, 2.0, ready = false, heavy = true)), RenderCache.states)
        assertFalse(RenderCache.renderAll)
        assertEquals(cleared + 1, RenderCache.cleared); assertEquals(revision + 1, RenderCache.revision)
    }

    // ------------------------------------------------------------------ rendering and its settings

    private fun render(todo: List<Chunk>): Pair<Result<Int>, Int> = runBlocking {
        var told = 0
        RenderCache.render(ctx, snap(), { null }, emptyMap(), todo, canWork = { error("nothing should be rendered") }) { told++ } to told
    }

    @Test fun partsAlreadyThereAreNotRenderedAgain() {
        val c = Chunk(0.0, 2.0, "c0e0000001", heavy = true)
        val f = put(c.hash)
        assertEquals(Result.success(0) to 0, render(emptyList()))
        assertEquals(Result.success(0) to 0, render(listOf(c)))
        assertTrue(f.exists()); assertNull(RenderCache.progress)
    }

    @Test fun aRenderWithoutAFolderFailsInsteadOfThrowing() {
        RenderCache.dirForTest = null
        val (r, told) = render(listOf(Chunk(0.0, 2.0, "c0e0000002", heavy = true)))
        assertEquals("no directory", r.exceptionOrNull()?.message)
        assertEquals(0, told); assertEquals(0L, RenderCache.bytes())
    }

    @Test fun aPartFoundSlowIsToldOnce() {
        val slow = Chunk(0.0, 1.0, "c0f0000001", heavy = false); val fine = Chunk(1.0, 2.0, "c0f0000002", heavy = false)
        val before = RenderCache.slowRevision
        RenderCache.markSlow(setOf(slow.hash))
        assertTrue(RenderCache.isSlow(slow)); assertFalse(RenderCache.isSlow(fine))
        RenderCache.markSlow(setOf(slow.hash)); RenderCache.markSlow(emptySet())
        assertEquals(before + 1, RenderCache.slowRevision)
    }

    @Test fun automaticRenderingIsSavedAndLiftsTheUsersStop() {
        val prefs = ctx.getSharedPreferences("klipp", Context.MODE_PRIVATE)
        RenderCache.halted = true
        RenderCache.setAuto(ctx, false)
        assertTrue("turning it off starts nothing", RenderCache.halted)
        assertFalse(prefs.getBoolean("renderAuto", true))
        RenderCache.setAuto(ctx, true)
        assertFalse(RenderCache.halted); assertTrue(RenderCache.auto)
        assertTrue(prefs.getBoolean("renderAuto", false))
    }

    // ------------------------------------------------------------------ how early a part is read

    private fun clips(o: JSONObject, track: Int) = o.getJSONObject("sequence").getJSONArray("video").getJSONObject(track).getJSONArray("clips")

    @Test fun aPartIsReadAFewSourceFramesEarly() {
        val s = snap()
        assertEquals("the timeline's start", 0.0, RenderCache.preRoll(s, 0.0), 0.0)
        // 25 fps: two and a half frames and a slot
        assertEquals(0.14, RenderCache.preRoll(s, 4.0), 1e-9)
        assertEquals("never before the timeline", 0.05, RenderCache.preRoll(s, 0.05), 1e-9)
        assertEquals("after the last clip", 0.0, RenderCache.preRoll(s, 7.0), 0.0)
        // at 2 s a second track plays something whose rate isn't known
        assertEquals(0.25, RenderCache.preRoll(s, 2.0), 1e-9)
        assertEquals("a disabled clip doesn't count", 0.14, RenderCache.preRoll(snap { clips(it, 1).getJSONObject(0).put("enabled", false) }, 2.0), 1e-9)
    }

    @Test fun slowMotionIsReadEarlierUpToASecond() {
        assertEquals(0.24, RenderCache.preRoll(snap { clips(it, 0).getJSONObject(1).put("speed", 0.5) }, 4.0), 1e-9)
        assertEquals(1.0, RenderCache.preRoll(snap { clips(it, 0).getJSONObject(1).put("speed", 0.05) }, 4.0), 1e-9)
    }
}
