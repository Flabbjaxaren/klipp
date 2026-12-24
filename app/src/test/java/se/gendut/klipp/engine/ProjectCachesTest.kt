package se.gendut.klipp.engine

import android.net.Uri
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * F0664: one project's caches are cleared, and nothing else – not the originals, not what another project (its versions,
 * its unsaved links) uses too, not a file whose source isn't known; jobs under way for it put nothing back.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ProjectCachesTest {
    private val ctx = RuntimeEnvironment.getApplication()
    private val root = File.createTempFile("project-caches", "").apply { delete(); mkdirs() }
    private val projects = File(root, "projekt").apply { mkdirs() }
    private val renders = File(root, "render").apply { mkdirs() }
    private var renderDirWas: File? = null

    /** The originals: real files, to see that they stay. */
    private fun original(name: String): Uri = Uri.fromFile(File(root, "$name.mp4").apply { if (!exists()) writeText("original $name") })
    private val a = original("a")
    private val b = original("b")
    private val both = original("both")

    @Before fun setUp() {
        renderDirWas = RenderCache.dirForTest
        RenderCache.dirForTest = renders
        Proxies.hold(true) // (nothing is transcoded: the queue is what is looked at)
        Proxies.clear(ctx); NodeCache.clear(ctx)
    }

    @After fun tearDown() {
        Proxies.clear(ctx); NodeCache.clear(ctx); RenderCache.clear()
        Proxies.hold(false)
        RenderCache.dirForTest = renderDirWas
        root.deleteRecursively()
    }

    private fun side(vararg uris: Uri) =
        JSONObject().put("media", JSONArray().apply { uris.forEachIndexed { i, u -> put(JSONObject().put("item", i + 1).put("uri", u.toString())) } }).toString()

    private fun project(id: String, vararg uris: Uri) {
        File(projects, "$id.fcproj").writeText("x")
        File(projects, "$id.media.json").writeText(side(*uris))
    }

    private fun version(id: String, vararg uris: Uri) {
        File(projects, "versions/$id").mkdirs()
        File(projects, "versions/$id/17.media.json").writeText(side(*uris))
    }

    private fun proxy(u: Uri): File = File(File(ctx.filesDir, "proxies").apply { mkdirs() }, Proxies.fileName(u.toString(), "1080-1-8"))
        .apply { writeBytes(ByteArray(100)); Proxies.putReadyForTest(u, this, "1080-1-8") }

    private fun render(hash: String, vararg media: Uri): File =
        File(renders, "$hash.mp4").apply { writeBytes(ByteArray(10)); RenderCache.noteForTest(hash, media.toList()) }

    private fun node(key: String, source: Uri?): File = File(File(ctx.filesDir, "nodecache").apply { mkdirs() }, "$key.mp4")
        .apply { writeBytes(ByteArray(1)); NodeCache.putReadyForTest(key, this, source?.toString()) }

    private fun clear(id: String, open: ProjectCaches.Open? = null) = runBlocking { ProjectCaches.clear(ctx, projects, id) { open } }

    @Test fun onlyTheProjectsOwnCachesGo() {
        project("p1", a, both); project("p2", b, both)
        val (pa, pb, ps) = listOf(a, b, both).map(::proxy)
        val ra = render("aaaaaaaaaa1", a)
        // (a piece with both clips: its key names a, so only p1 can ask for it)
        val mixed = render("aaaaaaaaaa2", a, both)
        val rb = render("bbbbbbbbbb1", b)
        val rs = render("cccccccccc1", both)
        val unknown = render("dddddddddd1")
        val (na, nb, ns) = listOf(node("na", a), node("nb", b), node("ns", both))
        val nu = node("nu", null)

        val use = runBlocking { ProjectCaches.use(ctx, projects, "p1") { null } }!!
        assertEquals(listOf(100L, 20L, 1L), listOf(use.proxies, use.renders, use.nodes))
        assertEquals(1, use.shared)
        assertEquals("what was said is what is freed", use.total, clear("p1"))

        for (f in listOf(pa, ra, mixed, na)) assertFalse(f.name, f.exists())
        for (f in listOf(pb, ps, rb, rs, unknown, nb, ns, nu)) assertTrue(f.name, f.exists())
        for (u in listOf(a, b, both)) assertTrue("the originals", File(u.path!!).readText().startsWith("original"))
        // the indexes agree with the files, in memory and on disk
        assertEquals(a, Proxies.videoUri(a))
        assertEquals(Uri.fromFile(pb), Proxies.videoUri(b))
        assertFalse(NodeCache.hasForTest("na")); assertTrue(NodeCache.hasForTest("nb"))
        val index = File(ctx.filesDir, "proxies/index.json").readText().replace("\\/", "/")
        assertFalse(pa.name in index); assertTrue(pb.name in index)
        assertEquals("nothing is left to clear", 0L, clear("p1"))
    }

    @Test fun aVersionOfAnotherProjectKeepsWhatItLinks() {
        project("p1", a, b); project("p2"); version("p2", a)
        val pa = proxy(a); val pb = proxy(b)
        assertEquals(100L, clear("p1"))
        assertTrue(pa.exists()); assertFalse(pb.exists())
    }

    @Test fun theProjectsOwnVersionsAreItsOwn() {
        // (p1 and p11: an id that begins with the other's is another project)
        project("p1"); version("p1", a); project("p11", b)
        val pa = proxy(a); val pb = proxy(b)
        clear("p1")
        assertFalse(pa.exists()); assertTrue(pb.exists())
    }

    @Test fun theOpenProjectsUnsavedLinksCount() {
        project("p1", a, b); project("p2")
        val pa = proxy(a); val pb = proxy(b)
        assertEquals(100L, clear("p1", ProjectCaches.Open("p2", listOf(a.toString()))))
        assertTrue("just imported in the open project", pa.exists()); assertFalse(pb.exists())
        // and when the project itself is open, its unsaved ones are its own
        clear("p2", ProjectCaches.Open("p2", listOf(both.toString()))).also { assertEquals(0L, it) }
        val ps = proxy(both)
        clear("p2", ProjectCaches.Open("p2", listOf(both.toString())))
        assertFalse(ps.exists())
    }

    /** A link made in the open project while the side files are read counts as well. */
    @Test fun aLinkMadeMeanwhileCounts() {
        project("p1", a); project("p2")
        val pa = proxy(a)
        var asked = 0
        runBlocking { ProjectCaches.clear(ctx, projects, "p1") { ProjectCaches.Open("p2", if (asked++ == 0) emptyList() else listOf(a.toString())) } }
        assertTrue(pa.exists())
    }

    @Test fun whatCantBeReadClearsNothing() {
        project("p1", a); project("p2", b)
        val p2 = File(projects, "p2.media.json")
        val io = object : PairIo by DiskPairIo {
            override fun readText(f: File) = if (f == p2) throw java.io.IOException("I/O error") else DiskPairIo.readText(f)
        }
        assertNull(ProjectCaches.owned(projects, "p1", null, io))
        // a side file cut short that names the file: kept
        p2.writeText(side(a).dropLast(3))
        val pa = proxy(a)
        assertEquals(0L, clear("p1"))
        assertTrue(pa.exists())
    }

    /** An index entry that points outside the cache folder (at an original) is never followed. */
    @Test fun aFileOutsideTheCacheFolderIsNeverDeleted() {
        project("p1", a)
        val f = File(a.path!!)
        Proxies.putReadyForTest(a, f, "1080-1-8")
        NodeCache.putReadyForTest("x", f, a.toString())
        assertEquals(0L, clear("p1"))
        assertTrue(f.exists())
    }

    @Test fun jobsOfTheProjectStopAndOthersGoOn() {
        project("p1", a); project("p2", b)
        val looper = shadowOf(android.os.Looper.getMainLooper())
        // (their threads have posted; the main thread hasn't run it: requests begun before the clear)
        Proxies.request(ctx, a); Proxies.request(ctx, b)
        Thread.sleep(500)
        clear("p1")
        looper.idle()
        assertFalse(Proxies.isPending(a)); assertTrue(Proxies.isPending(b))
        // the project opened again: its proxy is asked for as before – and a queued one goes with a clear too
        Proxies.request(ctx, a)
        Thread.sleep(500)
        looper.idle()
        assertTrue(Proxies.isPending(a))
        clear("p1")
        assertFalse(Proxies.isPending(a)); assertTrue(Proxies.isPending(b))
    }

    @Test fun theOpenProjectsRenderIsStopped() {
        project("p1", a); project("p2", b)
        RenderCache.wanted = setOf("k")
        val gen = RenderCache.generation
        clear("p1", ProjectCaches.Open("p2", listOf(b.toString())))
        assertEquals("another project's render goes on", setOf("k"), RenderCache.wanted)
        assertEquals(gen, RenderCache.generation)
        clear("p1", ProjectCaches.Open("p1", listOf(a.toString())))
        assertTrue(RenderCache.wanted.isEmpty())
        assertTrue(RenderCache.generation > gen)
    }

    @Test fun whatRendersAreMadeOfIsKeptOverARestart() {
        project("p1", a); project("p2", b)
        val ra = render("aaaaaaaaaa1", a); val rb = render("bbbbbbbbbb1", b)
        RenderCache.reloadNotesForTest()
        clear("p1")
        assertFalse(ra.exists()); assertTrue(rb.exists())
    }

    /** The chunks name every clip's file they are made of, and playing one from before the notes notes it. */
    @Test fun chunksNameTheirMedia() {
        val snap = Snapshot.parse(JSONObject(javaClass.classLoader!!.getResource("snapshot_fx.json")!!.readText()))
        val plan = LayerPlanner.plan(snap) { 30.0 }!!
        val chunks = RenderCache.chunks(plan, { null }, { a }, 30.0, 1080)
        assertTrue(chunks.isNotEmpty() && chunks.all { it.media == setOf(a) })
        project("p1", a)
        RenderCache.frameTimesForTest = { (0 until 300).map { it * 33_333L } }
        try {
            val f = File(renders, chunks.first().hash + ".mp4").apply { writeBytes(ByteArray(10)) }
            assertEquals("not known whose", 0L, clear("p1"))
            RenderCache.substitute(plan, chunks)
            assertEquals(10L, clear("p1"))
            assertFalse(f.exists())
            assertFalse(RenderCache.isReady(chunks.first()))
        } finally {
            RenderCache.frameTimesForTest = null
        }
    }
}
