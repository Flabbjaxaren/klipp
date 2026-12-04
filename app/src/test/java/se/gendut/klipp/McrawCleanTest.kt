package se.gendut.klipp

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.DiskPairIo
import se.gendut.klipp.engine.McrawStore
import se.gendut.klipp.engine.PairIo
import java.io.File

/**
 * Cleaning the MotionCam develops reads the projects' files only for develops that could go (older than the half hour a
 * new one is left, not named yet), one file at a time, and stops as soon as each of those is found named. It read every
 * project, side, backup and version file into memory first, on every project open, even when nothing could go.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class McrawCleanTest {
    private val ctx = RuntimeEnvironment.getApplication()
    private val projects = File.createTempFile("projects", "").apply { delete(); mkdirs() }
    private lateinit var dir: File
    private val old = System.currentTimeMillis() - 2 * 60 * 60 * 1000L

    @Before fun setUp() { dir = McrawStore.dir(ctx).apply { listFiles()?.forEach { it.delete() } } }
    @After fun tearDown() { projects.deleteRecursively(); dir.listFiles()?.forEach { it.delete() } }

    /** Reads through the disk, counting the reads; [fail] files throw what it gives. */
    private class CountingIo(val fail: Map<File, Throwable> = emptyMap()) : PairIo {
        var reads = 0
        override fun readText(f: File): String {
            reads++
            fail[f]?.let { throw it }
            return DiskPairIo.readText(f)
        }
        override fun hash(f: File) = DiskPairIo.hash(f)
        override fun copy(from: File, to: File) = DiskPairIo.copy(from, to)
        override fun writeText(f: File, text: String) = DiskPairIo.writeText(f, text)
    }

    /** Three projects, two saved versions of the first – each naming [text]. */
    private fun projectFiles(text: String): List<File> {
        val v = File(projects, "versions/p1").apply { mkdirs() }
        return listOf(
            File(projects, "p1.fcproj"), File(projects, "p1.media.json"), File(projects, "p2.media.json.bak"),
            File(v, "100.fcproj"), File(v, "100.media.json"),
        ).onEach { it.writeText("{\"path\":\"$text\"}") }
    }

    @Test fun nothingIsReadWhenNoDevelopCouldGo() {
        val young = File(dir, "take_a.mp4").apply { writeText("v") }
        projectFiles("elsewhere")
        val io = CountingIo()
        McrawStore.clean(ctx, projects, io)
        assertEquals("no develop is old enough to go: no project file is read", 0, io.reads)
        assertTrue(young.exists())
    }

    @Test fun readingStopsOnceEveryOlderDevelopIsFoundNamed() {
        val used = File(dir, "take_b.mp4").apply { writeText("v"); setLastModified(old) }
        val files = projectFiles(used.path)
        val io = CountingIo()
        McrawStore.clean(ctx, projects, io)
        assertEquals("named in the first file read: the rest aren't read", 1, io.reads)
        assertTrue(files.size > 1)
        assertTrue(used.exists())
    }

    /** A read that runs out of memory stops the clean, and keeps every develop. */
    @Test fun aReadOutOfMemoryKeepsTheDevelops() {
        val named = File(dir, "old_x.mp4").apply { writeText("v"); setLastModified(old) }
        val nowhere = File(dir, "old_y.mp4").apply { writeText("v"); setLastModified(old) }
        val v = File(projects, "versions/p1").apply { mkdirs() }
        val only = File(v, "123.media.json").apply { writeText("{\"path\":\"${named.path}\"}") }
        File(projects, "p1.fcproj").writeText("{}")
        runCatching { McrawStore.clean(ctx, projects, CountingIo(mapOf(only to OutOfMemoryError("test")))) }
        assertTrue("named only in the version that couldn't be read", named.exists())
        assertTrue("nothing goes as unused on a clean that couldn't read everything", nowhere.exists())
        McrawStore.clean(ctx, projects, CountingIo())
        assertTrue(named.exists()); assertFalse(nowhere.exists())
    }

    /** What goes and what stays is as before: a young develop, ones named in a project file, a backup or a version stay. */
    @Test fun theSameDevelopsGoAsBefore() {
        val young = File(dir, "young.mp4").apply { writeText("v") }
        val inProject = File(dir, "in_project.mp4").apply { writeText("v"); setLastModified(old) }
        val inBak = File(dir, "in_bak.mp4").apply { writeText("v"); setLastModified(old) }
        val inVersion = File(dir, "in_version.mp4").apply { writeText("v"); setLastModified(old) }
        val unused = File(dir, "unused.mp4").apply { writeText("v"); setLastModified(old) }
        val stale = File(dir, "stopped.mp4.part").apply { writeText("v"); setLastModified(old) }
        val freshPart = File(dir, "making.mp4.part").apply { writeText("v") }
        val oldOther = File(dir, "notes.txt").apply { writeText("v"); setLastModified(old) }
        File(projects, "p1.fcproj").writeText("{\"path\":\"${inProject.path}\"}")
        File(projects, "p1.media.json").writeText("{}")
        File(projects, "p2.media.json.bak").writeText("{\"x\":\"file://${inBak.path}\"}")
        File(projects, "versions/p1").mkdirs()
        File(projects, "versions/p1/100.media.json").writeText("{\"u\":\"${inVersion.name}\"}")
        File(projects, "p3.txt").writeText(unused.name) // not a project file: names nothing
        McrawStore.clean(ctx, projects, CountingIo())
        assertEquals(
            setOf(young, inProject, inBak, inVersion, freshPart, oldOther).map { it.name }.sorted(),
            dir.listFiles()!!.map { it.name }.filter { it != "index.json" }.sorted(),
        )
        assertFalse(unused.exists()); assertFalse(stale.exists())
    }
}
