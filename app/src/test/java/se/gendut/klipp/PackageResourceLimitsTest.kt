package se.gendut.klipp

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.PackageLimits
import se.gendut.klipp.engine.PackageTooLarge
import se.gendut.klipp.engine.PackageZip
import se.gendut.klipp.engine.ProjectPackage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Project packages are read with limits on what they unpack – counted in the bytes the zip gives, entries passed over
 * included – and a failed read removes only the files it made. What Klipp writes, it reads back.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PackageResourceLimitsTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun zip(vararg entries: Pair<String, ByteArray>): ByteArray = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { z -> for ((n, b) in entries) { z.putNextEntry(ZipEntry(n)); z.write(b); z.closeEntry() } }
    }.toByteArray()

    private inline fun tooLarge(block: () -> Unit) {
        try { block(); fail("expected PackageTooLarge") } catch (_: PackageTooLarge) {}
    }

    private val project = "project.fcproj" to byteArrayOf(1)
    private val side = "side.json" to "{}".toByteArray()

    @Test fun theBytesTheZipGivesAreCounted() {
        // the local header says nothing of the size (streamed entry): only counting what comes out stops it
        val bytes = zip("side.json" to ByteArray(4096))
        tooLarge { PackageZip(ByteArrayInputStream(bytes), PackageLimits(maxSideBytes = 128)).use { z -> z.next(); z.readBytes() } }
    }

    @Test fun anEntryPassedOverIsCountedToo() {
        val bytes = zip("unknown.bin" to ByteArray(4096), side)
        // never read: next() reads it through, counted
        tooLarge { PackageZip(ByteArrayInputStream(bytes), PackageLimits(maxOtherEntryBytes = 128)).use { z -> z.next(); z.next() } }
        // and in read(), where unknown entries are passed over
        tooLarge { ProjectPackage.read(ByteArrayInputStream(zip(project, "unknown.bin" to ByteArray(4096), side)), tmp.newFolder("u"),
            limits = PackageLimits(maxOtherEntryBytes = 128)) }
    }

    @Test fun manySmallEntriesAreBoundedTogether() {
        val bytes = zip(project, side, "a.bin" to ByteArray(100), "b.bin" to ByteArray(100))
        tooLarge { ProjectPackage.read(ByteArrayInputStream(bytes), tmp.newFolder("m"), limits = PackageLimits(maxMetadataBytes = 150)) }
    }

    @Test fun theUnpackedTotalIsBounded() {
        val bytes = zip(project, side, "media/1_a" to ByteArray(100), "media/2_b" to ByteArray(100))
        val dir = tmp.newFolder("t")
        tooLarge { ProjectPackage.read(ByteArrayInputStream(bytes), dir, limits = PackageLimits(maxTotalBytes = 150)) }
        assertTrue("the files it made are gone", dir.listFiles().orEmpty().isEmpty())
    }

    @Test fun theNumberOfEntriesIsBounded() {
        val bytes = zip(project, side, "a" to byteArrayOf(), "b" to byteArrayOf())
        tooLarge { ProjectPackage.read(ByteArrayInputStream(bytes), tmp.newFolder("n"), limits = PackageLimits(maxEntries = 3)) }
    }

    @Test fun twoMediaFilesWithOneNameAreRefusedAndRemoved() {
        val dir = tmp.newFolder("c")
        val bytes = zip(project, side, "media/a?.mp4" to byteArrayOf(2), "media/a*.mp4" to byteArrayOf(3))
        try { ProjectPackage.read(ByteArrayInputStream(bytes), dir); fail() } catch (_: ProjectPackage.NotAPackage) {}
        assertTrue(dir.listFiles().orEmpty().isEmpty())
    }

    @Test fun aFileAlreadyThereIsNeverWrittenOverNorRemoved() {
        val dir = tmp.newFolder("e")
        val mine = File(dir, "1_a.mp4").apply { writeBytes(byteArrayOf(7, 7, 7)) }
        val other = File(dir, "keep.txt").apply { writeText("x") }
        val bytes = zip(project, side, "media/0_b.mp4" to byteArrayOf(1), "media/1_a.mp4" to byteArrayOf(9))
        try { ProjectPackage.read(ByteArrayInputStream(bytes), dir); fail() } catch (_: ProjectPackage.NotAPackage) {}
        assertArrayEquals(byteArrayOf(7, 7, 7), mine.readBytes())
        assertTrue(other.exists())
        assertFalse("the file this read made is gone", File(dir, "0_b.mp4").exists())
    }

    @Test fun aLateFailureRemovesTheUnpackedMedia() {
        val dir = tmp.newFolder("late")
        val bytes = zip("media/1_a.mp4" to ByteArray(1000), side) // no project
        try { ProjectPackage.read(ByteArrayInputStream(bytes), dir); fail() } catch (_: ProjectPackage.NotAPackage) {}
        assertFalse(File(dir, "1_a.mp4").exists())
    }

    @Test fun aCancelledReadStopsAndRemovesItsFiles() {
        val dir = tmp.newFolder("cancel")
        val bytes = zip(project, side, "media/1_a.mp4" to ByteArray(1 shl 20), "media/2_b.mp4" to ByteArray(1 shl 20))
        var calls = 0
        var reached = 0L
        try {
            // a coroutine's ensureActive() throws CancellationException once the job is cancelled
            ProjectPackage.read(ByteArrayInputStream(bytes), dir, progress = { reached = it },
                check = { if (++calls > 20) throw CancellationException("cancelled") })
            fail()
        } catch (_: CancellationException) {}
        assertTrue("stopped part way", reached < 2L shl 20)
        assertTrue(dir.listFiles().orEmpty().isEmpty())
    }

    @Test fun whatKlippWritesItReadsBack() {
        val limits = PackageLimits(maxProjectBytes = 2000, maxSideBytes = 2000, maxThumbBytes = 100, maxMetadataBytes = 12_000)
        val video = ByteArray(50_000) { it.toByte() }
        val out = ByteArrayOutputStream()
        ProjectPackage.write(out, ByteArray(2000), JSONObject().put("meta", JSONObject().put("name", "x")), ByteArray(500),
            listOf(ProjectPackage.Media(3, "a.mp4") { ByteArrayInputStream(video) }), limits = limits)
        assertTrue(ProjectPackage.verify(ByteArrayInputStream(out.toByteArray()), limits).ok)
        val u = ProjectPackage.read(ByteArrayInputStream(out.toByteArray()), tmp.newFolder("rt"), limits = limits)
        assertArrayEquals(video, u.media.getValue(3).readBytes())
        assertEquals("a thumbnail over its limit is left out, not the package", null, u.thumb)
    }

    @Test fun aProjectTooLargeForAPackageIsNotWritten() {
        val out = ByteArrayOutputStream()
        tooLarge { ProjectPackage.write(out, ByteArray(3000), JSONObject(), null, emptyList(), limits = PackageLimits(maxProjectBytes = 2000)) }
        assertEquals("nothing written", 0, out.size())
    }

    @Test fun aPackagePastTheLimitsDoesNotCheckOut() {
        val out = ByteArrayOutputStream()
        ProjectPackage.write(out, ByteArray(3000), JSONObject(), null, emptyList())
        val v = ProjectPackage.verify(ByteArrayInputStream(out.toByteArray()), PackageLimits(maxProjectBytes = 2000))
        assertFalse(v.ok)
    }
}
