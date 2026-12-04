package se.gendut.klipp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import se.gendut.klipp.engine.PackagePublish
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException

/**
 * Saving a package copy kept in the app to a place the user chose: whatever ends the save – a failed read-back, a
 * failed replace, a cancellation, also one that lands after the save was verified – one whole copy stays.
 */
class PackageKeptSaveTest {
    @get:Rule val tmp = TemporaryFolder()

    private val bytes = ByteArray(200_000) { (it * 31 + 7).toByte() }

    private fun kept(): File = tmp.newFile("123_film.klipp").apply { writeBytes(bytes) }

    /** True when [f] holds the kept copy's bytes whole. */
    private fun whole(f: File) = f.isFile && f.readBytes().contentEquals(bytes)

    @Test
    fun cancelAfterTheVerifiedSave_keepsTheSavedCopy() {
        val keep = kept()
        val dest = tmp.newFile("chosen.klipp") // the picker's new, empty document
        var removed = 0
        var thrown: Throwable? = null
        runBlocking {
            lateinit var job: Job
            job = launch {
                try {
                    PackagePublish.saveKept(
                        Dispatchers.IO, { keep }, { false }, { error("nothing to replace") },
                        { dest.outputStream() },
                        // the user leaves as the read-back finishes: the cancellation lands as the IO work hands back
                        { object : FilterInputStream(dest.inputStream()) { override fun close() { super.close(); job.cancel() } } },
                        { IOException("not whole") },
                        { removed++; dest.delete() },
                    )
                } catch (e: Throwable) {
                    thrown = e
                    throw e
                }
            }
            job.join()
        }
        assertTrue("the cancellation reached the save: $thrown", thrown is CancellationException)
        assertTrue("one whole copy stays (saved=${whole(dest)}, kept=${whole(keep)})", whole(dest) || whole(keep))
        assertEquals("a verified save is not removed", 0, removed)
        assertTrue(whole(dest))
    }

    @Test
    fun aReadBackThatDoesNotCheckOut_removesTheNewFileAndKeepsTheCopy() {
        val keep = kept()
        val dest = tmp.newFile("chosen.klipp")
        var removed = 0
        val e = runCatching {
            runBlocking {
                PackagePublish.saveKept(
                    Dispatchers.IO, { keep }, { false }, { error("nothing to replace") },
                    { dest.outputStream() },
                    { ByteArrayInputStream(bytes.copyOf(bytes.size - 1)) }, // a short file landed
                    { IOException("not whole") },
                    { removed++; dest.delete() },
                )
            }
        }.exceptionOrNull()
        assertEquals("not whole", e?.message)
        assertEquals(1, removed)
        assertFalse(dest.exists())
        assertArrayEquals(bytes, keep.readBytes())
    }

    @Test
    fun cancelWhileWriting_removesTheHalfFileAndKeepsTheCopy() {
        val keep = kept()
        val dest = tmp.newFile("chosen.klipp")
        var removed = 0
        var thrown: Throwable? = null
        runCatching {
            runBlocking {
                lateinit var job: Job
                job = launch {
                    try {
                        PackagePublish.saveKept(
                            Dispatchers.IO, { keep }, { false }, { error("nothing to replace") },
                            { job.cancel(); throw IOException("cancelled while writing") },
                            { dest.inputStream() },
                            { IOException("not whole") },
                            { removed++; dest.delete() },
                        )
                    } catch (e: Throwable) {
                        thrown = e
                        throw e
                    }
                }
                job.join()
            }
        }
        assertEquals("cancelled while writing", thrown?.message)
        assertFalse(dest.exists())
        assertEquals(1, removed)
        assertArrayEquals(bytes, keep.readBytes())
    }

    @Test
    fun replacingAnEarlierFile_neverRemovesIt_andTheCopyGoesOnlyWhenPublished() {
        val keep = kept()
        var removed = 0
        val e = runCatching {
            runBlocking {
                PackagePublish.saveKept(
                    Dispatchers.IO, { keep }, { true }, { throw IOException("replace failed") },
                    { error("not written directly") }, { error("not read directly") },
                    { IOException("not whole") }, { removed++ },
                )
            }
        }.exceptionOrNull()
        assertEquals("replace failed", e?.message)
        assertEquals("an earlier file is never the save's own to remove", 0, removed)
        assertArrayEquals(bytes, keep.readBytes())

        var replacedWith: File? = null
        runBlocking {
            PackagePublish.saveKept(
                Dispatchers.IO, { keep }, { true }, { replacedWith = it },
                { error("not written directly") }, { error("not read directly") },
                { IOException("not whole") }, { removed++ },
            )
        }
        assertEquals(keep, replacedWith)
        assertFalse("the kept copy goes once the replace is published", keep.exists())
        assertEquals(0, removed)
    }

    @Test
    fun aMissingKeptCopy_touchesNothing() {
        var opened = false
        var removed = 0
        val e = runCatching {
            runBlocking {
                PackagePublish.saveKept(
                    Dispatchers.IO, { throw java.io.FileNotFoundException("gone") }, { opened = true; false }, { },
                    { opened = true; error("x") }, { opened = true; error("x") },
                    { IOException("not whole") }, { removed++ },
                )
            }
        }.exceptionOrNull()
        assertTrue(e is java.io.FileNotFoundException)
        assertFalse(opened)
        assertEquals(0, removed)
    }
}
