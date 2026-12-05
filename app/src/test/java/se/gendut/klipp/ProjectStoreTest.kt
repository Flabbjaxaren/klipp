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

    @Test fun aProjectCopiedWhileItIsDeletedKeepsItsMedia() {
        project("p1", side(clip))
        val ranBetween = deleteDuring {
            store.create(read = { File(projects, "p1.fcproj").readBytes() to File(projects, "p1.media.json").readText() }) { (p, s) ->
                File(projects, "p2.fcproj").writeBytes(p)
                File(projects, "p2.media.json").writeText(s)
            }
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
            store.create(read = { File(versions, "100.fcproj").readBytes() to File(versions, "100.media.json").readText() }) { (p, s) ->
                File(projects, "p3.fcproj").writeBytes(p)
                File(projects, "p3.media.json").writeText(s)
            }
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
                store.create(read = { File(versions, "100.fcproj").takeIf { it.exists() }?.readBytes() }) { p -> File(projects, "p3.fcproj").writeBytes(p) }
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
}
