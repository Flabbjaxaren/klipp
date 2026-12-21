package se.gendut.klipp

import android.net.Uri
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ProjectStore
import java.io.File

/**
 * A project deleted while it is copied, restored from a version or opened: the delete read which projects linked the
 * imported project's media folder, and removed it, in between the copy's reading and writing – the copy then linked
 * media that were gone. Each case is held at the point where the delete used to land, and the delete must wait.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ProjectStoreTest {
    private val root = File.createTempFile("store", "").apply { delete(); mkdirs() }
    private val projects = File(root, "projekt").apply { mkdirs() }
    private val media = File(root, "media").apply { mkdirs() }
    /** Imported project p1's media folder, and the clip its side file links. */
    private val folder = File(media, "p1").apply { mkdirs(); File(this, "clip.mp4").writeText("x") }
    private val clip = Uri.fromFile(File(folder, "clip.mp4")).toString()
    private val store = ProjectStore(projects, media)

    @Test fun failedPrimaryDeletionKeepsRecoveryFilesAndMedia() = runBlocking {
        project("p1", side(clip))
        val primary = File(projects, "p1.fcproj")
        val backup = File(projects, "p1.fcproj.prev")
        assertTrue(primary.renameTo(backup))
        assertTrue(primary.mkdir())
        assertFalse(deleteP1())
        assertFalse(File(projects, "p1.deleting").exists())
        assertTrue(backup.isFile)
        assertTrue(File(projects, "p1.media.json").isFile)
        assertTrue(File(folder, "clip.mp4").isFile)
    }

    @Test fun cannotStartDeletionWithoutARegularMarker() = runBlocking {
        project("p1", side(clip))
        assertTrue(File(projects, "p1.deleting").mkdir())
        assertFalse(deleteP1())
        assertTrue(File(projects, "p1.fcproj").isFile)
        assertTrue(File(folder, "clip.mp4").isFile)
    }

    @Test fun missingIdNeverTargetsAllVersionsOrMedia() = runBlocking {
        val version = File(projects, "versions/p1/a").apply { parentFile!!.mkdirs(); writeText("keep") }
        assertFalse(store.delete("", { true }, { emptyList() }, { false }))
        assertTrue(version.isFile)
        assertTrue(File(folder, "clip.mp4").isFile)
    }

    @After fun tearDown() { root.deleteRecursively() }

    private fun side(vararg uris: String) = JSONObject().put("media", JSONArray().also { a ->
        uris.forEachIndexed { i, u -> a.put(JSONObject().put("item", i + 1).put("uri", u)) }
    }).toString()

    private fun project(id: String, side: String, dir: File = projects, name: String = id) {
        File(dir, "$name.fcproj").writeText("<fcpxml/>")
        File(dir, "$name.media.json").writeText(side)
    }

    private suspend fun deleteP1(open: () -> Boolean = { false }) =
        store.delete("p1", mayDelete = { !open() }, open = { emptySet() }, isSchemaBackup = { false })

    /** [first] held at its pause while p1 is deleted; the delete must not finish before [first] is let go. */
    private fun deleteDuring(first: suspend () -> Unit): Boolean {
        val reached = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        store.pauseForTest = { reached.complete(Unit); go.await() }
        return runBlocking {
            withTimeout(10_000) {
                val a = async(Dispatchers.Default) { first() }
                reached.await()
                val del = async(Dispatchers.Default) { deleteP1() }
                delay(300)
                val ranBetween = del.isCompleted
                go.complete(Unit)
                a.await()
                del.await()
                ranBetween
            }
        }
    }

    /**
     * The alpha.14 review's R03: a project being packed (a backup, a package export) is held – a delete refuses it, its
     * files and its imported media folder stay; once let go it can be deleted.
     */
    @Test fun aProjectBeingPackedIsNotDeleted() = runBlocking {
        project("p1", side(clip))
        store.hold("p1")
        assertTrue(store.isHeld("p1"))
        assertFalse("refused while packed", deleteP1())
        assertTrue(File(projects, "p1.fcproj").exists())
        assertTrue("its media too", File(folder, "clip.mp4").exists())
        // (a second packing of it at once: held until both let go)
        store.hold("p1"); store.unhold("p1")
        assertFalse(deleteP1())
        store.unhold("p1")
        assertFalse(store.isHeld("p1"))
        assertTrue("deleted once let go", deleteP1())
        assertFalse(File(projects, "p1.fcproj").exists())
    }

    @Test fun aProjectCopiedWhileItIsDeletedKeepsItsMedia() {
        project("p1", side(clip))
        val ranBetween = deleteDuring {
            store.create(read = { File(projects, "p1.fcproj").readBytes() to File(projects, "p1.media.json").readText() }, write = { (p, s) ->
                File(projects, "p2.fcproj").writeBytes(p)
                File(projects, "p2.media.json").writeText(s)
            }, undo = {})
        }
        assertFalse("the delete ran between the copy's reading and writing", ranBetween)
        assertFalse(File(projects, "p1.fcproj").exists())
        assertTrue(File(projects, "p2.media.json").readText().contains("clip.mp4"))
        assertTrue("the copy links media that were deleted", File(folder, "clip.mp4").exists())
    }

    @Test fun aVersionRestoredWhileItsProjectIsDeletedKeepsItsMedia() {
        project("p1", side(clip))
        val versions = File(projects, "versions/p1").apply { mkdirs() }
        project("p1", side(clip), versions, "100")
        val ranBetween = deleteDuring {
            store.create(read = { File(versions, "100.fcproj").readBytes() to File(versions, "100.media.json").readText() }, write = { (p, s) ->
                File(projects, "p3.fcproj").writeBytes(p)
                File(projects, "p3.media.json").writeText(s)
            }, undo = {})
        }
        assertFalse("the delete ran between the restore's reading and writing", ranBetween)
        assertFalse(versions.exists())
        assertTrue("the restored version links media that were deleted", File(folder, "clip.mp4").exists())
    }

    @Test fun aRestoreAfterTheDeleteFindsNoVersionAndWritesNothing() {
        project("p1", side(clip))
        val versions = File(projects, "versions/p1").apply { mkdirs() }
        project("p1", side(clip), versions, "100")
        runBlocking { assertTrue(deleteP1()) }
        val made = runBlocking {
            runCatching {
                store.create(read = { File(versions, "100.fcproj").takeIf { it.exists() }?.readBytes() }, write = { p -> File(projects, "p3.fcproj").writeBytes(p) }, undo = {})
            }.getOrNull()
        }
        assertNull(made)
        assertFalse(File(projects, "p3.fcproj").exists())
        assertFalse("nothing links the folder any more", folder.exists())
    }

    @Test fun aProjectOpenedWhileItIsDeletedIsntDeleted() {
        project("p1", side(clip))
        var current = ""
        val reached = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        val deleted = runBlocking {
            withTimeout(10_000) {
                // the open takes the project while the delete (tapped before the open finished) is on its way
                val open = async(Dispatchers.Default) { store.exclusive { reached.complete(Unit); go.await(); current = "p1" } }
                reached.await()
                val del = async(Dispatchers.Default) { deleteP1 { current == "p1" } }
                delay(300)
                assertFalse("the delete went ahead while the project was being opened", del.isCompleted)
                go.complete(Unit)
                open.await()
                del.await()
            }
        }
        assertFalse(deleted)
        assertTrue(File(projects, "p1.fcproj").exists())
        assertTrue(File(folder, "clip.mp4").exists())
    }

    @Test fun aProjectWithNoOtherLinkStillGoesWithItsFolder() {
        project("p1", side(clip))
        project("p5", side())
        assertTrue(runBlocking { deleteP1() })
        assertFalse(File(projects, "p1.fcproj").exists())
        assertFalse(folder.exists())
        assertEquals(listOf("p5.fcproj", "p5.media.json"), projects.list()!!.filter { !File(projects, it).isDirectory }.sorted())
    }

    /** The files a copy as p2 makes (side file first, the project file – what lists it – last). */
    private val p2 = listOf(File(projects, "p2.media.json"), File(projects, "p2.fcproj"))
    private fun undoP2() { p2.forEach { it.delete() } }

    /**
     * A copy whose second file fails: what it made was removed outside the lock, after it – a project operation
     * waiting for the lock (an open of the new project) could find the half copy first.
     */
    @Test fun aFailedCopyIsGoneBeforeAnotherOperationGetsTheLock() {
        project("p1", side(clip))
        val made = CompletableDeferred<Unit>()
        val fail = CompletableDeferred<Unit>()
        var seen: List<Boolean>? = null
        runBlocking {
            withTimeout(10_000) {
                val copy = async(Dispatchers.Default) {
                    runCatching {
                        store.create(read = { File(projects, "p1.media.json").readText() }, write = { s ->
                            p2[0].writeText(s)
                            made.complete(Unit); fail.await()
                            throw java.io.IOException("No space left on device")
                        // (removing takes its time, as on a slow disk: the window the lock must cover)
                        }, undo = { Thread.sleep(300); undoP2() })
                    }
                }
                made.await()
                val open = async(Dispatchers.Default) { store.exclusive { seen = p2.map { it.exists() } } }
                delay(200)
                fail.complete(Unit)
                assertTrue(copy.await().isFailure)
                open.await()
            }
        }
        assertEquals("the open found the half copy", listOf(false, false), seen)
        assertTrue(p2.none { it.exists() })
        assertTrue("the source is untouched", File(projects, "p1.fcproj").exists())
    }

    /** Cancelled between its two files: the copy stopped there, its side file alone was left. It now finishes, whole. */
    @Test fun aCopyCancelledHalfwayIsFinishedWholeNotLeftHalf() {
        project("p1", side(clip))
        val made = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        runBlocking {
            withTimeout(10_000) {
                val copy = async(Dispatchers.Default) {
                    store.create(read = { File(projects, "p1.fcproj").readBytes() to File(projects, "p1.media.json").readText() }, write = { (p, s) ->
                        p2[0].writeText(s)
                        made.complete(Unit); go.await()
                        p2[1].writeBytes(p)
                    }, undo = ::undoP2)
                }
                made.await()
                copy.cancel()
                delay(100)
                go.complete(Unit)
                runCatching { copy.await() }
                assertTrue(copy.isCancelled)
            }
        }
        assertEquals("half a project", listOf(true, true), p2.map { it.exists() })
    }

    /** A cancellation before the write (the read still running): nothing is made. */
    @Test fun aCopyCancelledBeforeItsWriteMakesNothing() {
        project("p1", side(clip))
        val reading = CompletableDeferred<Unit>()
        runBlocking {
            withTimeout(10_000) {
                val copy = async(Dispatchers.Default) {
                    store.create(read = { reading.complete(Unit); delay(5_000); "x" }, write = { s -> p2[0].writeText(s); p2[1].writeText(s) }, undo = ::undoP2)
                }
                reading.await()
                copy.cancel()
                runCatching { copy.await() }
            }
        }
        assertTrue(p2.none { it.exists() })
    }

    /** [f] last changed [minutes] ago. */
    private fun aged(f: File, minutes: Int) = f.apply { setLastModified(System.currentTimeMillis() - minutes * 60_000L) }

    /**
     * M1: a copy (a restored version, an import) that died between its side file and its project file left the side
     * file alone, unlisted. It linked the imported project's media folder, so that folder was kept for good after its
     * project – and every copy of it – was deleted. Such a side file goes once it is older than any write in progress.
     */
    @Test fun aSideFileWhoseProjectFileNeverCameIsSweptAndItsMediaGoWithTheProject() {
        project("p1", side(clip))
        aged(File(projects, "p9.media.json").apply { writeText(side(clip)) }, 30)
        aged(File(projects, "p9.media.json.bak").apply { writeText(side(clip)) }, 30)
        assertTrue(runBlocking { deleteP1() })
        assertTrue("kept for the side file", folder.exists())
        assertEquals(1, runBlocking { store.sweepLeftovers({ emptyList() }) })
        assertFalse(File(projects, "p9.media.json").exists())
        assertFalse(File(projects, "p9.media.json.bak").exists())
        assertFalse("the deleted project's media stayed", folder.exists())
    }

    /**
     * The death that leaves a side file alone almost always lands while the project file is being written: its
     * temporary file ("p9.fcproj.tmp", "p9.fcproj123.tmp") stayed too, and counted as the project file – nothing was
     * swept. An import's half-written side file ("p10.media.json123.tmp") kept its media folder the same way.
     */
    @Test fun aDeathsTemporaryFilesDontKeepItsLeftovers() {
        project("p1", side(clip))
        aged(File(projects, "p9.media.json").apply { writeText(side(clip)) }, 30)
        aged(File(projects, "p9.fcproj.tmp").apply { writeText("<fcp") }, 30)
        aged(File(projects, "p9.fcproj4471.tmp").apply { writeText("<fcp") }, 30)
        assertTrue(runBlocking { deleteP1() })
        val unpacked = aged(File(media, "p10").apply { mkdirs(); File(this, "b.mp4").writeText("x") }, 30)
        aged(File(projects, "p10.media.json5521.tmp").apply { writeText("{") }, 30)
        assertEquals(2, runBlocking { store.sweepLeftovers({ emptyList() }) })
        assertEquals(emptyList<String>(), projects.list()!!.filter { it.startsWith("p9.") || it.startsWith("p10.") })
        assertFalse(folder.exists())
        assertFalse(unpacked.exists())
    }

    /**
     * M9: a delete cut short by a death after its project file went – its .prev, side file, versions and media folder
     * left (a sweep never takes an id with versions) – is finished by the next sweep, by the delete's own marker.
     */
    @Test fun aDeleteCutShortIsFinishedByTheNextSweep() {
        project("p1", side(clip))
        File(projects, "p1.fcproj.prev").writeText("<fcp")
        val versions = File(File(projects, "versions"), "p1").apply { mkdirs(); File(this, "1.fcproj").writeText("<fcp") }
        // the death: the marker made, the project file gone, nothing else yet
        File(projects, "p1.deleting").createNewFile()
        File(projects, "p1.fcproj").delete()
        assertTrue(runBlocking { store.sweepLeftovers({ emptyList() }) } >= 1)
        assertEquals(emptyList<String>(), projects.list()!!.filter { it.startsWith("p1.") })
        assertFalse(versions.exists())
        assertFalse("the media folder only it used", folder.exists())
        // an ordinary delete leaves no marker behind
        project("p2", side())
        assertTrue(runBlocking { store.delete("p2", mayDelete = { true }, open = { emptyList() }, isSchemaBackup = { false }, before = {}) })
        assertFalse(File(projects, "p2.deleting").exists())
    }

    /** What may still become a project, or is one, is never swept. */
    @Test fun noSideFileThatMayStillBeAProjectsIsSwept() {
        project("p1", side(clip))
        // a project's own (also an old one), one written moments ago (its project file on the way), one whose project
        // file is being replaced or was set aside, the open project's and one whose id is held
        aged(File(projects, "p1.media.json"), 60)
        File(projects, "p2.media.json").writeText(side(clip))
        aged(File(projects, "p3.media.json").apply { writeText(side(clip)) }, 30); File(projects, "p3.fcproj.prev").writeText("x")
        aged(File(projects, "p4.media.json").apply { writeText(side(clip)) }, 30); File(projects, "p4.fcproj.unpaired-1").writeText("x")
        aged(File(projects, "p5.media.json").apply { writeText(side(clip)) }, 30)
        val s = ProjectStore(projects, media) { "p5" }
        val held = s.reserve()
        aged(File(projects, "$held.media.json").apply { writeText(side(clip)) }, 30)
        assertEquals(0, runBlocking { s.sweepLeftovers({ emptyList() }) })
        assertTrue(listOf("p1", "p2", "p3", "p4", "p5", held).all { File(projects, "$it.media.json").exists() })
        assertTrue(folder.exists())
    }

    /**
     * M4: an imported project deleted while a copy still linked its media folder kept the folder for the copy. When the
     * copy's last link went another way – its clips removed and saved, its versions pruned – nothing deleted the folder.
     */
    @Test fun aMediaFolderWhoseProjectIsGoneAndThatNothingLinksIsSwept() {
        project("p1", side(clip))
        project("p2", side(clip))
        assertTrue(runBlocking { deleteP1() })
        assertTrue("kept for the copy", folder.exists())
        File(projects, "p2.media.json").writeText(side())
        aged(folder, 30)
        assertEquals(1, runBlocking { store.sweepLeftovers({ emptyList() }) })
        assertFalse("nothing links the folder, and it stayed", folder.exists())
    }

    /** A folder a project has, may still get, or links, is never swept – nor one that can't be told. */
    @Test fun noMediaFolderThatMayBeUsedIsSwept() {
        // a project's own (its develops, linked or not), a just-made one, the open project's, a held id's, a linked one
        // and one with a damaged side file around
        project("p5", side()); val own = aged(File(media, "p5").apply { mkdirs() }, 30)
        val young = File(media, "p6").apply { mkdirs() }
        val opened = aged(File(media, "p7").apply { mkdirs() }, 30)
        val s = ProjectStore(projects, media) { "p7" }
        val held = aged(File(media, s.reserve()).apply { mkdirs() }, 30)
        project("p8", side(Uri.fromFile(File(media, "p20/a.mp4")).toString())); val linked = aged(File(media, "p20").apply { mkdirs() }, 30)
        val byOpen = aged(File(media, "p21").apply { mkdirs() }, 30)
        aged(folder, 30)
        val p21 = Uri.fromFile(File(media, "p21/b.mp4")).toString()
        assertEquals(0, runBlocking { s.sweepLeftovers({ listOf(p21, clip) }) })
        assertTrue(listOf(own, young, opened, held, linked, byOpen, folder).all { it.exists() })
        // (cut short: its links can't be read, but the folder's address is there)
        File(projects, "p9.media.json").writeText(side(clip).dropLast(8))
        File(projects, "p9.fcproj").writeText("x")
        assertEquals(0, runBlocking { s.sweepLeftovers({ listOf(p21) }) })
        assertTrue("swept though a damaged side file names it", folder.exists())
    }

    /**
     * Review of M1/M4: the sweep is started inside the open's lock and runs once that is let go – but the open
     * project's links were read where it was started. A link the open project got while the sweep waited wasn't known
     * to it, and the folder went. Both the open id and its links are now read once the sweep has the lock.
     */
    @Test fun theSweepTakesTheOpenProjectAsItIsOnceItHasTheLock() {
        val openNow = java.util.concurrent.atomic.AtomicReference<String?>("p5")
        val refs = java.util.concurrent.CopyOnWriteArrayList<String>()
        val s = ProjectStore(projects, media) { openNow.get() }
        val linked = aged(File(media, "p21").apply { mkdirs(); File(this, "b.mp4").writeText("x") }, 30)
        val opened = aged(File(media, "p23").apply { mkdirs() }, 30)
        val swept = runBlocking {
            withTimeout(10_000) {
                val holding = CompletableDeferred<Unit>()
                val go = CompletableDeferred<Unit>()
                val holder = async(Dispatchers.Default) { s.exclusive { holding.complete(Unit); go.await() } }
                holding.await()
                // (started as the open starts it: while the lock is held)
                val sweep = async(Dispatchers.Default) { s.sweepLeftovers({ refs.toList() }) }
                delay(300)
                assertFalse("ran without the lock", sweep.isCompleted)
                openNow.set("p23")
                refs += Uri.fromFile(File(linked, "b.mp4")).toString()
                go.complete(Unit)
                holder.await()
                sweep.await()
            }
        }
        assertEquals(0, swept)
        assertTrue("a link the open project got while the sweep waited", linked.exists())
        assertTrue("the project opened while the sweep waited", opened.exists())
    }

    /**
     * Review of M1/M4: a side file alone was never swept while its id had versions, but that id's media folder was –
     * once no side file or version linked it. An id whose versions are left (a delete the app died in, M9) is now
     * untouched by every part of the sweep: its folder goes with the rest of it, when the delete is finished.
     */
    @Test fun noPartOfTheSweepTakesAnIdThatHasVersions() {
        val v = File(projects, "versions/p30").apply { mkdirs() }
        File(v, "1700000000000.fcproj").writeText("<fcpxml/>")
        File(v, "1700000000000.media.json").writeText(side())
        val own = aged(File(media, "p30").apply { mkdirs(); File(this, "a.mp4").writeText("x") }, 30)
        aged(File(projects, "p31.media.json").apply { writeText(side()) }, 30)
        File(projects, "versions/p31").mkdirs()
        aged(File(projects, "p32.media.json").apply { writeText(side()) }, 30)
        val ownOf32 = aged(File(media, "p32").apply { mkdirs() }, 30)
        File(projects, "versions/p32").mkdirs()
        assertEquals(0, runBlocking { store.sweepLeftovers({ emptyList() }) })
        assertTrue("the folder of an id with versions", own.exists())
        assertTrue(File(projects, "p31.media.json").exists())
        assertTrue(File(projects, "p32.media.json").exists() && ownOf32.exists())
    }

    /**
     * Copies, imports and new projects took their ids each from the time on its own: at the same millisecond two got
     * the same one, and the one that failed removed the other's files. Every id now comes from one place.
     */
    @Test fun newProjectsAtTheSameMomentGetDifferentIds() {
        store.clockForTest = { 1_000L }
        val got = java.util.Collections.synchronizedList(ArrayList<String>())
        val threads = List(3) { Thread { got += store.reserve() } }
        threads.forEach { it.start() }; threads.forEach { it.join() }
        assertEquals(3, got.toSet().size)
        assertEquals(setOf("p1000", "p1001", "p1002"), got.toSet())
        // ids a project, its leftovers, its versions or media folder, or the open project have aren't given either
        File(projects, "p1003.fcproj.prev").writeText("x")
        File(projects, "versions/p1004").mkdirs()
        File(media, "p1005").mkdirs()
        assertEquals("p1007", store.reserve(inUse = { it == "p1006" }))
        // a released id is free again once nothing on disk has it
        store.release("p1000")
        assertEquals("p1000", store.reserve())
    }
}
