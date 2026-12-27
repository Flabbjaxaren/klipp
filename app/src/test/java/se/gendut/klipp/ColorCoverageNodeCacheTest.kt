package se.gendut.klipp

import android.net.Uri
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.BackgroundWork
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.Drt
import se.gendut.klipp.engine.Film
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.NodeCache
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.Wheel
import java.io.File

/**
 * The node cache's bookkeeping: which part of a file it asks for, when a finished file may be played, and what it says
 * about each clip. An export is "running" throughout, so what is queued stays queued and nothing is rendered.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ColorCoverageNodeCacheTest {
    private val ctx = RuntimeEnvironment.getApplication()
    private val snap = Snapshot.parse(JSONObject(javaClass.classLoader!!.getResource("snapshot.json")!!.readText()))
    private val clip = snap.sequence!!.video[0].clips.first()
    private val uri = Uri.parse("file:///color-coverage/cache.mp4")
    private val node = GradeNode(1, gain = Wheel(0.2f, 0f, 0.1f), cache = true)
    private val grade = ClipGrade(listOf(node, GradeNode(2, sat = 1.3f)))
    private val dir = File(ctx.filesDir, "nodecache")

    @Before fun hold() {
        BackgroundWork.export(true)
        NodeCache.clear(ctx)
    }

    @After fun release() {
        // (nothing wanted and nothing queued is left behind when the work may go on)
        NodeCache.clear(ctx)
        sync(emptyMap())
        NodeCache.clear(ctx)
        BackgroundWork.export(false)
    }

    private fun sync(g: Map<Long, ClipGrade>, uriOf: (Long) -> Uri? = { uri }) = NodeCache.sync(ctx, snap, g, uriOf)

    /** The request [NodeCache.sync] makes for the clip (its file's length as the project knows it). */
    private fun request(g: ClipGrade) = NodeCache.request(clip, uri, snap.media.first { it.id == clip.item }.duration.takeIf { it > 0 }, g)!!

    private fun finished(key: String, name: String = "$key.mp4", bytes: Int = 10): File {
        dir.mkdirs()
        return File(dir, name).apply { writeBytes(ByteArray(bytes)); NodeCache.putReadyForTest(key, this, uri.toString()) }
    }

    @Test fun theClipsPartOfTheFileWithRoomAroundIt() {
        fun range(srcIn: Double, dur: Double, speed: Double, file: Double?) =
            NodeCache.request(clip.copy(sourceIn = srcIn, duration = dur, speed = speed), uri, file, grade)?.let { it.start to it.end }
        assertEquals("whole seconds and two more each way", 8.0 to 16.0, range(10.4, 3.2, 1.0, null))
        assertEquals("at double speed twice as much is read", 8.0 to 19.0, range(10.4, 3.2, 2.0, null))
        assertEquals("within the file", 0.0 to 5.5, range(1.0, 4.0, 1.0, 5.5))
        assertNull("nothing of the file is left there", range(50.0, 2.0, 1.0, 48.0))
    }

    @Test fun whatDoesntShowDoesntMakeANewFile() {
        val r = request(grade)
        assertSame("the same grade asked again", r, request(grade))
        val renamed = grade.copy(nodes = listOf(node.copy(label = "Hud"), grade.nodes[1]))
        assertEquals("a name isn't in the picture", r.key, request(renamed).key)
        // a transform after a whole film isn't computed: with or without it, the same picture
        val film = GradeNode(1, film = Film())
        assertEquals(request(ClipGrade(listOf(film, GradeNode(2, cache = true)))).key, request(ClipGrade(listOf(film, GradeNode(2, drt = Drt(), cache = true)))).key)
        assertEquals("the point is the last cached node that is on", 0, request(grade.copy(nodes = listOf(node, GradeNode(2, sat = 1.3f, cache = true, enabled = false)))).point)
    }

    @Test fun aFileIsPlayedOnlyWhereItReaches() {
        val r = request(grade)
        assertNull(NodeCache.lookup(r, 0.0, 1.0))
        val f = finished(r.key) // (covers 0 to 1 s)
        assertSame(f, NodeCache.lookup(r, 0.2, 0.9)!!.file)
        assertNotNull("a rounding at the ends is let through", NodeCache.lookup(r, -0.0005, 1.0005))
        assertNull(NodeCache.lookup(r, -0.1, 0.5))
        assertNull(NodeCache.lookup(r, 0.5, 1.1))
        assertTrue(f.delete())
        assertNull("the system emptied the folder", NodeCache.lookup(r, 0.2, 0.9))
    }

    @Test fun aClipsStatusFromQueuedToCached() {
        assertNull(NodeCache.status(clip.id))
        sync(mapOf(clip.id to grade))
        assertEquals(mapOf(clip.id to -1), NodeCache.progress.toMap())
        assertEquals(Str.t(R.string.nodecache_status_queued), NodeCache.status(clip.id))
        // changed before its turn came: still one job for the clip, for the new grade
        val changed = grade.copy(nodes = listOf(node.copy(sat = 0.5f), grade.nodes[1]))
        sync(mapOf(clip.id to changed))
        assertEquals(1, NodeCache.progress.size)
        NodeCache.progress[clip.id] = 40
        assertEquals(Str.t(R.string.nodecache_status_caching, 40), NodeCache.status(clip.id))
        // cleared: it is wanted but not under way, until a file is there
        NodeCache.clear(ctx)
        assertEquals(Str.t(R.string.nodecache_status_waiting), NodeCache.status(clip.id))
        finished(request(grade).key)
        assertEquals("the old grade's file doesn't count", Str.t(R.string.nodecache_status_waiting), NodeCache.status(clip.id))
        finished(request(changed).key)
        assertEquals(Str.t(R.string.nodecache_status_cached), NodeCache.status(clip.id))
    }

    @Test fun aClipThatNoLongerCachesLeavesTheQueue() {
        sync(mapOf(clip.id to grade))
        assertEquals(1, NodeCache.progress.size)
        sync(mapOf(clip.id to grade.copy(nodes = listOf(node.copy(cache = false), grade.nodes[1]))))
        assertTrue(NodeCache.progress.isEmpty())
        assertNull(NodeCache.status(clip.id))
        sync(mapOf(clip.id to grade)) { null }
        assertTrue("a clip whose file is gone isn't queued", NodeCache.progress.isEmpty())
    }

    /** The player's rebuild key names the clips that read a finished file, and only those. */
    @Test fun theRebuildKeyFollowsTheFinishedFiles() {
        val grades = mapOf(clip.id to grade)
        assertEquals("", NodeCache.usage(snap, grades) { uri })
        val r = request(grade)
        finished(r.key)
        assertEquals("${clip.id}=${r.key.take(12)};", NodeCache.usage(snap, grades) { uri })
        assertEquals("another grade", "", NodeCache.usage(snap, mapOf(clip.id to grade.copy(nodes = listOf(node.copy(sat = 0.5f))))) { uri })
        assertEquals("no cache point", "", NodeCache.usage(snap, mapOf(clip.id to ClipGrade(listOf(node.copy(cache = false))))) { uri })
        assertEquals("another file", "", NodeCache.usage(snap, grades) { Uri.parse("file:///color-coverage/other.mp4") })
        assertEquals("no project open", "", NodeCache.usage(Snapshot.EMPTY, grades) { uri })
    }

    @Test fun theSizeIsTheFinishedFilesAndClearTakesAll() {
        val a = finished("a", bytes = 300); val b = finished("b", bytes = 200)
        val half = File(dir, "c.mp4.tmp").apply { writeBytes(ByteArray(1000)) }
        assertEquals("a file under way isn't counted", 500L, NodeCache.size(ctx))
        assertTrue(NodeCache.describe().contains("2 files"))
        val before = NodeCache.revision
        NodeCache.clear(ctx)
        assertEquals(0L, NodeCache.size(ctx))
        for (f in listOf(a, b, half)) assertTrue(f.name, !f.exists())
        assertTrue("the player is told", NodeCache.revision > before)
        assertTrue(NodeCache.describe().contains("0 files"))
    }
}
