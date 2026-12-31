package se.gendut.klipp

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.DiskPairIo
import se.gendut.klipp.engine.MediaRefs
import se.gendut.klipp.engine.PairIo
import se.gendut.klipp.engine.ProjectPair
import se.gendut.klipp.engine.ProjectPair.Settled
import se.gendut.klipp.engine.SideFile
import java.io.File
import java.io.IOException

/** A project's files when one of them is gone, damaged or not what it says, and who still needs a media file. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class K90ProjectFilesTest {
    @get:Rule val tmp = TemporaryFolder()
    private val pf get() = File(tmp.root, "p1.fcproj")
    private val mf get() = File(tmp.root, "p1.media.json")
    private fun stamped(content: String) = JSONObject().put("pair", JSONObject().put("fcproj", ProjectPair.sha256(content.toByteArray())))
    private fun put(path: String, text: String) = File(tmp.root, path).apply { parentFile!!.mkdirs(); writeText(text) }

    @Test fun theLastWholeProjectFileComesBackWhenTheNewestIsGone() {
        ProjectPair.prevOf(pf).writeText("one")
        assertEquals(Settled.PREVIOUS, ProjectPair.settle(pf, stamped("one"), 5))
        assertEquals("one", pf.readText())
        assertFalse("there was nothing to put aside", ProjectPair.rescueOf(pf, 5).exists())
        ProjectPair.prevOf(pf).delete()
        val copy = ProjectPair.forCopy(pf, stamped("another"))
        assertEquals(Settled.UNMATCHED to "one", copy.how to String(copy.project))
    }

    @Test fun aStampWithoutAHashIsNone() {
        for (side in listOf(null, JSONObject(), JSONObject("""{"pair":{}}"""), JSONObject("""{"pair":{"fcproj":""}}"""))) assertNull("$side", ProjectPair.stampOf(side))
        assertEquals("abc", ProjectPair.stampOf(JSONObject("""{"pair":{"fcproj":"abc"}}""")))
    }

    @Test fun anImportIsCheckedAgainstWhatWasGiven() {
        fun via(hash: (File) -> String) = object : PairIo by DiskPairIo { override fun hash(f: File) = hash(f) }
        fun import(io: PairIo) = ProjectPair.writeImported(pf, mf, "film".toByteArray(), JSONObject(), { f, t -> f.writeText(t) }, io)
        assertThrows(IOException::class.java) { import(via { "other bytes" }) }
        val e = assertThrows(IOException::class.java) { import(via { throw IllegalStateException("no digest") }) }
        assertEquals("no digest", e.message)
        assertEquals("no temporary file stays", setOf("p1.fcproj", "p1.media.json"), tmp.root.list()!!.toSet())
        import(DiskPairIo)
        assertEquals(Settled.PAIRED, ProjectPair.settle(pf, JSONObject(mf.readText()), 5))
    }

    @Test fun aSideFileIsReadFromItsBackupAloneAndRescuedAlone() {
        val bak = SideFile.bakOf(mf)
        bak.writeText("""{"media":[]}""")
        assertEquals(SideFile.Read.BACKUP, SideFile.read(mf).second)
        bak.delete()
        mf.writeText("{broken")
        assertEquals(SideFile.Read.BROKEN, SideFile.read(mf).second)
        // none of these is a kept copy of it: a folder, another number of bytes or other bytes, a name without a number
        File(mf.path + ".rescued-7").mkdirs()
        put("p1.media.json.rescued-8", "{brokem"); put("p1.media.json.rescued-x", "{broken")
        assertEquals(listOf("p1.media.json.rescued-9"), SideFile.rescue(mf, 7).map { it.name })
        assertEquals("{brokem", File(mf.path + ".rescued-8").readText())
        assertEquals("the one kept now is used again", listOf("p1.media.json.rescued-9"), SideFile.rescue(mf, 20).map { it.name })
    }

    @Test fun aDamagedSideFileHoldsWhatItNames() {
        val inv = MediaRefs.Inventory(setOf("file:///m/p2/a.mov"), damaged = listOf("""{"uri":"file:///m/p3/b.mov","x":"c.mov"""))
        assertTrue(inv.mayUse("file:///m/p2/a.mov"))
        assertTrue("by its address", inv.mayUse("file:///m/p3/b.mov"))
        assertTrue("by its name", inv.mayUse("content://moved/c.mov"))
        assertFalse(inv.mayUse("file:///m/p3/d.mov"))
        assertFalse("an address without a name is no match for everything", inv.mayUse("////"))
        assertTrue(inv.mayUseUnder("file:///m/p2/")); assertTrue(inv.mayUseUnder("file:///m/p3")); assertFalse(inv.mayUseUnder("file:///m/p4"))
        assertFalse("nothing damaged: only what is named", MediaRefs.Inventory.of(setOf("a")).mayUse("b"))
    }

    @Test fun oddLinksAreNoLinks() {
        put("a.media.json", """{"media":[4,{"item":1},{"uri":""},{"uri":"content://a/1.mov"}]}""")
        put("b.media.json", """{"extra":{}}""")
        put("c.media.json.rescued-5", """{"media":[{"uri":"content://a/gone.mov"}]}""")
        put("notes.json", """{"media":[{"uri":"content://a/note.mov"}]}""")
        val inv = MediaRefs.collect(tmp.root)
        assertEquals(setOf("content://a/1.mov"), inv.uris)
        assertTrue(inv.complete && inv.damaged.isEmpty())
        put("c.fcproj", "film")
        assertTrue("its project is there: the rescued copy counts", MediaRefs.keepsFile(tmp.root, "content://a/gone.mov"))
        assertFalse("a rescued copy of no project", MediaRefs.isLiveRescue(File(tmp.root, ".media.json.rescued-5")))
    }

    @Test fun onlyFoldersThisProjectLinksAreLeftToIt() {
        val media = File(tmp.root, "media")
        for (n in listOf("p1", "p2", "p3", "p4", "p5")) File(media, n).mkdirs()
        File(media, "file").writeText("x")
        val projects = File(tmp.root, "projects").apply { mkdirs() }
        fun left(root: File = media) = MediaRefs.foldersLeftTo("p1", projects, root, { "file:///m/${it.name}" }, { it == "p2" }).map { it.name }.sorted()
        assertEquals("no side file", emptyList<String>(), left())
        put("projects/p1.media.json", """{"media":[{"uri":"file:\/\/\/m\/p1\/a.mov"},{"uri":"file:///m/p2/a.mov"},{"uri":"file:///m/p3/a.mov"},{"uri":"file:///m/file/x"}]}""")
        // a version of its own, one of another project's, and a folder that only looks like versions
        put("projects/versions/p1/1.media.json", "file:///m/p4/a.mov")
        put("projects/versions/p9/1.media.json", "file:///m/p5/a.mov"); put("projects/old/p1/1.media.json", "file:///m/p5/a.mov")
        assertEquals("not its own, not a living project's, no file", listOf("p3", "p4"), left())
        assertEquals("the media can't be listed: nothing is named", emptyList<String>(), left(File(tmp.root, "none")))
    }

    @Test fun theSearchStopsWhenToldAndTellsGoneFromUnreadable() {
        put("dir/deep/b.media.json", "deep"); put("dir/a.media.json", "top")
        val root = File(tmp.root, "dir")
        fun seen(depth: Int, io: PairIo = DiskPairIo, more: Boolean = true) = ArrayList<Pair<String, String?>>().also { l ->
            MediaRefs.eachText(root, depth, { true }, io) { f, t -> l += f.name to t; more }
        }
        assertEquals(listOf("a.media.json" to "top"), seen(1))
        assertEquals(setOf("top", "deep"), seen(2).map { it.second }.toSet())
        // (whichever the folder lists first, a file or the folder with one in it: one and no more)
        for (first in listOf(true, false)) {
            val io = object : PairIo by DiskPairIo { override fun list(dir: File) = DiskPairIo.list(dir).sortedBy { it.isDirectory == first } }
            assertEquals(1, seen(2, io, more = false).size)
        }
        val unreadable = object : PairIo by DiskPairIo { override fun readText(f: File): String = throw IOException("read refused") }
        assertEquals(1, seen(1, unreadable, more = false).size)
        assertNull(seen(1, unreadable).single().second)
        val gone = object : PairIo by DiskPairIo {
            override fun readText(f: File): String { f.delete(); throw IOException("gone") }
            override fun list(dir: File) = if (dir == root) DiskPairIo.list(dir) else { dir.deleteRecursively(); throw IOException("gone") }
        }
        assertEquals("gone meanwhile is simply not there", emptyList<Any>(), seen(2, gone))
        assertThrows(IOException::class.java) { DiskPairIo.list(put("plain", "x")) }
    }
}
