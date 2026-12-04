package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import se.gendut.klipp.engine.FolderIndex
import se.gendut.klipp.engine.FolderIndex.Entry
import se.gendut.klipp.engine.FolderIndex.Found

/** The picked folder's files for finding missing ones: all files of a name, a bounded walk, called off between folders. */
class FolderIndexTest {
    /** A folder tree: folder id → its entries. */
    private class Tree(val folders: Map<String, List<Entry>>) {
        var read = 0
        fun list(folder: String, each: (Entry) -> Boolean) {
            for (e in folders[folder].orEmpty()) { read++; if (!each(e)) return }
        }
    }

    private fun file(id: String, name: String, size: Long? = null) = Entry(id, name, false, size)
    private fun dir(id: String, name: String) = Entry(id, name, true, null)

    @Test fun everyFileOfANameIsKeptWithWhereItLies() {
        val t = Tree(mapOf(
            "root" to listOf(dir("d1", "Day 1"), dir("d2", "Day 2"), file("m", "music.m4a", 10)),
            "d1" to listOf(file("a", "C0001.MP4", 100)),
            "d2" to listOf(file("b", "c0001.mp4", 200)),
        ))
        val idx = FolderIndex.build("root", list = t::list)
        assertEquals(listOf(Found("a", "Day 1/C0001.MP4", 100), Found("b", "Day 2/c0001.mp4", 200)), idx["c0001.mp4"])
        assertEquals(listOf(Found("m", "music.m4a", 10)), idx["music.m4a"])
    }

    @Test fun oneBigFolderStopsAtTheLimit() {
        val big = (1..50_000).map { file("f$it", "clip$it.mp4") }
        val t = Tree(mapOf("root" to big))
        val idx = FolderIndex.build("root", limit = 20_000, list = t::list)
        assertEquals(20_000, idx.size)
        assertTrue("the folder's reading stopped at the limit, not at its end (${t.read})", t.read <= 20_001)
    }

    @Test fun theLimitCountsAcrossFoldersAndSubfoldersStopDeep() {
        val t = Tree(mapOf(
            "root" to listOf(dir("a", "a"), file("r1", "r1.mp4"), file("r2", "r2.mp4")),
            "a" to listOf(dir("b", "b"), file("a1", "a1.mp4")),
            "b" to listOf(file("b1", "b1.mp4")),
        ))
        assertEquals(setOf("r1.mp4", "r2.mp4"), FolderIndex.build("root", limit = 3, list = t::list).keys)
        // a depth of 1: the folder's own subfolders, not theirs
        assertEquals(setOf("r1.mp4", "r2.mp4", "a1.mp4"), FolderIndex.build("root", depth = 1, list = t::list).keys)
    }

    @Test fun theCandidatesAreEveryFileOfEitherNameTheFilesOwnSizeFirst() {
        val idx = mapOf(
            "c0001.mp4" to listOf(Found("a", "Day 1/C0001.MP4", 100), Found("b", "Day 2/C0001.MP4", 200)),
            "interview.mp4" to listOf(Found("b", "Day 2/C0001.MP4", 200), Found("i", "interview.mp4", null)),
        )
        // the name it was imported with and the name in the project; a file under both names once; the same size first
        assertEquals(listOf("b", "a", "i"), FolderIndex.candidates(idx, listOf("C0001.MP4", "Interview.mp4"), 200).map { it.id })
        // the size not known: as found
        assertEquals(listOf("a", "b"), FolderIndex.candidates(idx, listOf("c0001.mp4", "C0001.mp4"), null).map { it.id })
        assertEquals(emptyList<Found>(), FolderIndex.candidates(idx, listOf("other.mp4"), 5))
    }

    @Test fun aCalledOffSearchStopsBetweenFolders() {
        val t = Tree(mapOf("root" to listOf(dir("a", "a"), dir("b", "b")), "a" to listOf(file("x", "x.mp4")), "b" to listOf(file("y", "y.mp4"))))
        var folders = 0
        try {
            FolderIndex.build("root", alive = { if (++folders > 2) throw java.util.concurrent.CancellationException("off") }, list = t::list)
            fail("it should have stopped")
        } catch (_: java.util.concurrent.CancellationException) {
        }
        assertEquals(3, folders)
    }
}
