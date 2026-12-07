package se.gendut.klipp

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.PackagePublish
import se.gendut.klipp.engine.ProjectPackage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Replacing a project package the user chose to overwrite: whatever fails while the new one is written (a write
 * error after the first block, a read-back that doesn't check out, the app dying), a whole package – the earlier one
 * or the new one – is left, in its place or kept in the app.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PackagePublishTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var dest: File
    private lateinit var newPkg: File
    private lateinit var keep: File
    private lateinit var old: ByteArray

    private fun pkg(name: String, media: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val side = JSONObject().put("media", JSONArray().put(JSONObject().put("item", 1).put("uri", "content://x/1"))).put("meta", JSONObject().put("name", name))
        ProjectPackage.write(out, name.toByteArray(), side, null, listOf(ProjectPackage.Media(1, "a.mp4") { ByteArrayInputStream(ByteArray(media) { (it * 31 + name.length).toByte() }) }), "test")
        return out.toByteArray()
    }

    @Before fun setUp() {
        old = pkg("Earlier", 150_000)
        dest = tmp.newFile("chosen.klipp").apply { writeBytes(old) }
        newPkg = tmp.newFile("new.klipp").apply { writeBytes(pkg("Newer", 400_000)) }
        keep = File(tmp.newFolder("package-replace"), "1_chosen.klipp")
    }

    /** A stream that writes [limit] bytes and then fails, as a pulled card or a lost permission does. */
    private class Failing(o: OutputStream, private val limit: Int) : FilterOutputStream(o) {
        private var n = 0
        override fun write(b: Int) { if (++n > limit) throw IOException("card removed"); out.write(b) }
        override fun write(b: ByteArray, off: Int, len: Int) {
            if (n + len > limit) throw IOException("card removed")
            n += len; out.write(b, off, len)
        }
    }

    private fun openIn(): InputStream = dest.inputStream()
    /** "wt": truncated as soon as it is opened. */
    private fun openOut(): OutputStream = FileOutputStream(dest, false)
    private val check: (InputStream) -> Unit = { i -> val v = ProjectPackage.verify(i); if (!v.ok) throw IOException(v.problem) }

    private fun assertEarlierInPlace() {
        assertArrayEquals("the earlier package is back, byte for byte", old, dest.readBytes())
        assertTrue(dest.inputStream().use { ProjectPackage.verify(it) }.ok)
    }

    @Test fun writeFailsAfterFirstBlock_earlierPackageBack() {
        var opens = 0
        val r = PackagePublish.replace(newPkg, keep, ::openIn, { opens++; if (opens == 1) Failing(openOut(), 1 shl 16) else openOut() }, check)
        assertTrue("reported as failed, earlier one back: $r", r is PackagePublish.Result.Restored)
        assertEarlierInPlace()
        assertFalse("no copy left behind once the earlier one is back", keep.exists())
    }

    @Test fun writeFailsAndRestoreFails_copyKept() {
        var opens = 0
        val r = PackagePublish.replace(newPkg, keep, ::openIn, {
            opens++
            if (opens == 1) Failing(openOut(), 1 shl 16) else throw SecurityException("permission gone")
        }, check)
        assertTrue("reported as kept: $r", r is PackagePublish.Result.Kept)
        assertEquals(keep, (r as PackagePublish.Result.Kept).keep)
        assertArrayEquals("the earlier package is whole in the app", old, keep.readBytes())
        assertEquals(listOf(keep), PackagePublish.kept(keep.parentFile!!))
    }

    @Test fun readBackDoesNotCheckOut_earlierPackageBack() {
        var reads = 0
        val r = PackagePublish.replace(newPkg, keep, ::openIn, ::openOut, { i -> reads++; i.read(); throw IOException("did not check out") })
        assertTrue("reported as failed: $r", r is PackagePublish.Result.Restored)
        assertEquals(1, reads)
        assertEarlierInPlace()
    }

    /**
     * A provider that takes the write without an error but leaves the earlier bytes in place (a stale cache, a write
     * that went elsewhere): the earlier file is a valid package too, so a read-back that only checks the structure
     * would count it as the new one and throw away the only copy of it. Only the new package's own bytes count.
     */
    @Test fun writeIgnored_earlierValidPackageLeft_notPublished() {
        val r = PackagePublish.replace(newPkg, keep, ::openIn, { OutputStream.nullOutputStream() }, check)
        assertTrue("a destination still holding the earlier package is not the new one: $r", r is PackagePublish.Result.Restored)
        assertTrue("the cause says it didn't land", (r as PackagePublish.Result.Restored).cause is PackagePublish.NotLanded)
        assertEarlierInPlace()
        assertFalse("the earlier file is in place, so its copy goes", keep.exists())
    }

    /** The read-back compares bytes with the new package also when the caller adds no check of its own. */
    @Test fun readBackComparesBytesWithoutACallerCheck() {
        var opens = 0
        // the first write stops after one block without an error (a provider that cuts it off quietly); the restore writes
        val r = PackagePublish.replace(newPkg, keep, ::openIn, {
            if (++opens > 1) openOut() else Failing(openOut(), 1 shl 16).let { f -> object : FilterOutputStream(f) {
                override fun write(b: ByteArray, off: Int, len: Int) { try { f.write(b, off, len) } catch (e: IOException) { } }
            } }
        })
        assertTrue("a cut-off new package is not published: $r", r is PackagePublish.Result.Restored)
        assertEarlierInPlace()
        assertTrue(PackagePublish.replace(newPkg, keep, ::openIn, ::openOut) is PackagePublish.Result.Published)
        assertArrayEquals(newPkg.readBytes(), dest.readBytes())
    }

    private class Killed : Error("app killed")

    @Test fun appDiesAfterTruncate_copyFoundAgain() {
        try {
            PackagePublish.replace(newPkg, keep, ::openIn, { openOut().also { throw Killed() } }, check)
            fail("the app died")
        } catch (e: Killed) {
        }
        assertEquals("the chosen file was cut off", 0L, dest.length())
        assertEquals("the earlier package is found again at the next start", listOf(keep), PackagePublish.kept(keep.parentFile!!))
        assertArrayEquals(old, keep.readBytes())
    }

    @Test fun success_newPackageInPlace_noCopyLeft() {
        val r = PackagePublish.replace(newPkg, keep, ::openIn, ::openOut, check)
        assertTrue(r is PackagePublish.Result.Published)
        assertArrayEquals(newPkg.readBytes(), dest.readBytes())
        assertFalse(keep.exists())
        assertEquals(emptyList<File>(), PackagePublish.kept(keep.parentFile!!))
    }

    @Test fun earlierUnreadable_neverOpenedForWriting() {
        var opened = false
        try {
            PackagePublish.replace(newPkg, keep, { throw SecurityException("no read") }, { opened = true; openOut() }, check)
            fail("should stop")
        } catch (e: PackagePublish.EarlierUnreadable) {
        }
        assertFalse(opened)
        assertEarlierInPlace()
        assertEquals(emptyList<File>(), PackagePublish.kept(keep.parentFile!!))
    }

    @Test fun halfCopyIsNotListedAndIsSwept() {
        val dir = keep.parentFile!!
        File(dir, "2_x.klipp.part").writeBytes(ByteArray(10))
        assertEquals(emptyList<File>(), PackagePublish.kept(dir))
        PackagePublish.sweepParts(dir)
        assertEquals(0, dir.listFiles()!!.size)
    }

    @Test fun holdsBytes_decidedByTheFirstByteWhenTheSizeIsUnknownOrZero() {
        val full = { ByteArrayInputStream(byteArrayOf(1, 2)) as InputStream }
        assertTrue("no size listed, file not empty", PackagePublish.holdsBytes(null, full))
        assertTrue("size 0 listed, file not empty", PackagePublish.holdsBytes(0L, full))
        assertTrue("size listed", PackagePublish.holdsBytes(10L) { throw AssertionError("not opened") })
        assertFalse("the empty document the picker just made", PackagePublish.holdsBytes(null) { ByteArrayInputStream(ByteArray(0)) })
        assertFalse("a file not there yet (the bridge's file://)", PackagePublish.holdsBytes(null) { throw FileNotFoundException() })
        assertTrue("unreadable: unknown, so an earlier file", PackagePublish.holdsBytes(null) { throw SecurityException() })
    }
}
