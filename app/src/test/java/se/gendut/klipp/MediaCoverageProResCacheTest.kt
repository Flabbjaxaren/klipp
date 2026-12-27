package se.gendut.klipp

import android.net.Uri
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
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
import se.gendut.klipp.engine.CameraLog
import se.gendut.klipp.engine.MediaRefs
import se.gendut.klipp.engine.ProRes
import se.gendut.klipp.engine.ProResPlan
import java.io.File

/** The ProRes intermediates on disk: what a restart finds again, what is swept, and a source replaced, offline or failed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MediaCoverageProResCacheTest {
    private val ctx = RuntimeEnvironment.getApplication()
    private val dir = File(ctx.filesDir, "prores").apply { mkdirs() }
    private val index = File(dir, "index.json")
    private val sources = kotlin.io.path.createTempDirectory("prores-src").toFile()

    @Before fun setUp() { ProRes.clearForTest(); CameraLog.clearForTest() }

    @After fun tearDown() {
        ProRes.clearForTest(); CameraLog.clearForTest()
        dir.deleteRecursively(); sources.deleteRecursively()
    }

    private fun src(name: String) = Uri.fromFile(File(sources, name))
    private fun made(name: String, size: Int = 16) = File(dir, name).apply { writeBytes(ByteArray(size)) }
    private fun item(file: String, audio: JSONArray? = null) = JSONObject().put("f", file).put("key", "k").put("note", "").apply { audio?.let { put("audio", it) } }

    private fun writeIndex(vararg items: Pair<Uri, JSONObject>, version: Int = ProRes.VERSION) {
        val o = JSONObject()
        for ((u, i) in items) o.put(u.toString(), i)
        index.writeText(JSONObject().put("version", version).put("items", o).toString())
    }

    private fun restart() { ProRes.clearForTest(); ProRes.init(ctx) }

    // ------------------------------------------------------------------ the index at start

    @Test fun aRestartFindsTheFinishedFilesAndCleansUpTheRest() {
        val kept = made("kept.mov"); val empty = made("empty.mov", 0); val orphan = made("orphan.mov"); val half = made("half.tmp.mov")
        val a = src("a.mov"); val b = src("b.mov"); val c = src("c.mov")
        writeIndex(a to item("kept.mov", JSONArray("[[0,2],null,[2,1]]")), b to item("empty.mov"), c to item("missing.mov"))
        restart()
        assertEquals(Uri.fromFile(kept), ProRes.playable(a))
        assertEquals(ProRes.Status.Ready, ProRes.statusOf(a))
        // each stream's channels are read back, the one that was left out too
        assertEquals(listOf(ProResPlan.Slot(0, 2), null, ProResPlan.Slot(2, 1)), ProRes.audioSlots(Uri.fromFile(kept)))
        // an empty or missing file is no intermediate
        assertNull(ProRes.isProRes(b)); assertNull(ProRes.isProRes(c))
        assertFalse(empty.exists()); assertFalse(orphan.exists()); assertFalse(half.exists())
        assertTrue(kept.exists())
    }

    @Test fun filesOfAnotherVersionAreMadeAgain() {
        val old = made("old.mov")
        writeIndex(src("a.mov") to item("old.mov"), version = ProRes.VERSION - 1)
        restart()
        assertFalse(old.exists()); assertFalse(index.exists())
        assertNull(ProRes.isProRes(src("a.mov")))
    }

    @Test fun aDamagedIndexThrowsNoFinishedFileAway() {
        val done = made("done.mov"); val half = made("half.tmp.mov")
        index.writeText("""{"version":${ProRes.VERSION},"items":{""")
        restart()
        assertTrue(done.exists()); assertFalse(half.exists())
        assertNull(ProRes.audioSlots(Uri.fromFile(done)))
    }

    // ------------------------------------------------------------------ which file is whose

    @Test fun anIntermediateLeadsBackToItsSource() {
        val f = made("x.mov"); val a = src("a.mov")
        ProRes.putForTest(a, f, audio = listOf(ProResPlan.Slot(0, 4)))
        assertEquals(a, ProRes.originalOf(Uri.fromFile(f)))
        assertEquals(listOf(ProResPlan.Slot(0, 4)), ProRes.audioSlots(Uri.fromFile(f)))
        for (other in listOf(a, Uri.parse("content://media/1"), Uri.parse("file:"))) {
            assertNull("$other", ProRes.originalOf(other)); assertNull("$other", ProRes.audioSlots(other))
        }
    }

    // ------------------------------------------------------------------ sweeping

    @Test fun theSweepTakesOnlyWhatNoProjectUses() {
        val used = src("used.mov"); val unused = src("unused.mov"); val busy = src("busy.mov")
        ProRes.init(ctx) // (no index yet)
        val files = listOf(used, unused, busy).map { u -> made("i_" + u.lastPathSegment).also { ProRes.putForTest(u, it) } }
        ProRes.progress[busy.toString()] = 10

        ProRes.sweep(ctx, MediaRefs.Inventory.UNKNOWN)
        assertTrue("projects that couldn't be read delete nothing", files.all { it.exists() })

        ProRes.sweep(ctx, MediaRefs.Inventory.of(setOf(used.toString())))
        assertEquals(listOf(true, false, true), files.map { it.exists() })
        assertNull("its source waits for a new one", ProRes.playable(unused))
        // and the index agrees after a restart
        restart()
        assertEquals(Uri.fromFile(files[0]), ProRes.playable(used))
        assertNull(ProRes.isProRes(unused))
    }

    @Test fun onlyFinishedFilesCountInTheSize() {
        made("a.mov", 100); made("b.mov", 20); index.writeText("{}")
        assertEquals(120L, ProRes.size(ctx))
    }

    // ------------------------------------------------------------------ sources that change

    @Test fun aChangedSourceLosesItsIntermediateForGood() {
        val f = made("x.mov"); val a = src("a.mov")
        writeIndex(a to item("x.mov"))
        restart()
        ProRes.sourceChanged(ctx, a)
        assertFalse(f.exists())
        assertNull("what it is now has to be looked at", ProRes.isProRes(a))
        assertEquals(0, JSONObject(index.readText()).getJSONObject("items").length())
        restart()
        assertEquals(a, ProRes.playable(a))
    }

    @Test fun aFileLinkedAnewIsLookedAtAgain() {
        val f = made("x.mov")
        val a = src("a.mov").also { File(it.path!!).writeBytes(MediaCoverageFixtures.movie("apcn")) }
        assertTrue(ProRes.probe(ctx, a))
        ProRes.putForTest(a, f)
        File(a.path!!).writeBytes(MediaCoverageFixtures.movie("avc1"))
        assertTrue("looked at once per run", ProRes.probe(ctx, a))
        ProRes.lookAgain(a)
        assertFalse(ProRes.probe(ctx, a))
        assertFalse("the old film's intermediate", f.exists())
        assertEquals(a, ProRes.playable(a))
    }

    @Test fun anOfflineSourceKeepsItsIntermediate() {
        val f = made("x.mov"); val a = src("offline.mov")
        ProRes.putForTest(a, f)
        ProRes.lookAgain(a)
        assertTrue(ProRes.probe(ctx, a))
        assertEquals(Uri.fromFile(f), ProRes.playable(a))
        // one never seen is not remembered as anything
        val b = src("never.mov")
        assertFalse(ProRes.probe(ctx, b)); assertNull(ProRes.isProRes(b))
    }

    // ------------------------------------------------------------------ calling off, waiting, failing

    @Test fun aConversionCalledOffIsNoLongerUnderWay() {
        val a = src("a.mov"); val b = src("b.mov")
        ProRes.putForTest(a, null); ProRes.putForTest(b, null)
        ProRes.progress[a.toString()] = 40; ProRes.progress[b.toString()] = 7
        ProRes.cancel(a); ProRes.cancel(src("other.mov"))
        assertEquals(ProRes.Status.Queued, ProRes.statusOf(a))
        assertEquals(mapOf(b.toString() to 7), ProRes.progress.toMap())
    }

    @Test fun theExportStopsWithTheReasonAConversionFailed() {
        val a = src("await-prores.mov"); val v = src("await-apv.mp4")
        ProRes.putForTest(a, null); ProRes.failures[a.toString()] = "the disk is full"
        ProRes.putApvForTest(v, accepted = true); ProRes.failures[v.toString()] = "no encoder"
        val e = assertThrows(IllegalStateException::class.java) { runBlocking { ProRes.await(ctx, listOf(a)) } }
        assertEquals(Str.t(R.string.prores_export_failed, "await-prores.mov", "the disk is full"), e.message)
        val e2 = assertThrows(IllegalStateException::class.java) { runBlocking { ProRes.await(ctx, listOf(v)) } }
        assertEquals(Str.t(R.string.apv_export_failed, "await-apv.mp4", "no encoder"), e2.message)
    }

    @Test fun theExportGoesOnWhenNothingIsMissing() {
        val done = src("done.mov"); val plain = src("plain.mp4")
        ProRes.putForTest(plain, null, isProRes = false)
        ProRes.init(ctx)
        ProRes.putForTest(done, made("x.mov"))
        runBlocking { ProRes.await(ctx, listOf(done, plain)) }
        assertTrue("nothing was queued", ProRes.progress.isEmpty())
    }

    @Test fun theDiagnosticsCountEachState() {
        assertEquals("", ProRes.describe())
        ProRes.putForTest(src("a.mov"), made("x.mov"))
        ProRes.putForTest(src("b.mov"), null); ProRes.progress[src("b.mov").toString()] = 5
        ProRes.putForTest(src("c.mov"), null); ProRes.failures[src("c.mov").toString()] = "x"
        assertEquals("prores: 1 ready, 1 converting, 1 failed\n", ProRes.describe())
    }
}
