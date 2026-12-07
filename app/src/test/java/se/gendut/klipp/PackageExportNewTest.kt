package se.gendut.klipp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import se.gendut.klipp.engine.PackagePublish
import java.io.File
import java.io.IOException

/**
 * Exporting a package to a place the user chose (F74's neighbour): the destination goes again only while it was
 * empty before and the package isn't known whole – never a package already read back whole when a cancellation lands
 * as the IO work hands back, and never an earlier file that was there.
 */
class PackageExportNewTest {
    @get:Rule val tmp = TemporaryFolder()

    private val bytes = ByteArray(100_000) { (it * 13 + 1).toByte() }

    private fun write(dest: File) { dest.writeBytes(bytes); check(dest.readBytes().contentEquals(bytes)) }

    @Test
    fun cancelAfterTheCheckedExport_keepsThePackage() {
        val dest = tmp.newFile("chosen.klipp")
        var removed = 0
        var thrown: Throwable? = null
        runBlocking {
            lateinit var job: Job
            job = launch {
                try {
                    PackagePublish.writeNew(Dispatchers.IO, { false }, { _ ->
                        write(dest)
                        // the user leaves as the read-back finishes: the cancellation lands as the IO work hands back
                        job.cancel()
                    }, { removed++; dest.delete() })
                } catch (e: Throwable) {
                    thrown = e
                    throw e
                }
            }
            job.join()
        }
        assertTrue("the cancellation reached the export: $thrown", thrown is CancellationException)
        assertEquals("a package read back whole is not removed", 0, removed)
        assertTrue(dest.readBytes().contentEquals(bytes))
    }

    @Test
    fun aFailedExportIntoAnEmptyDestination_removesTheHalfFile() {
        val dest = tmp.newFile("chosen.klipp")
        var removed = 0
        val e = runCatching {
            runBlocking {
                PackagePublish.writeNew(Dispatchers.IO, { false }, { _ ->
                    dest.writeBytes(bytes.copyOf(10))
                    throw IOException("read-back failed")
                }, { removed++; dest.delete() })
            }
        }.exceptionOrNull()
        assertTrue(e is IOException)
        assertEquals(1, removed)
    }

    @Test
    fun aCancelWhileWritingIntoAnEmptyDestination_removesTheHalfFile() {
        val dest = tmp.newFile("chosen.klipp")
        var removed = 0
        runBlocking {
            lateinit var job: Job
            job = launch {
                PackagePublish.writeNew(Dispatchers.IO, { false }, { _ ->
                    dest.writeBytes(bytes.copyOf(10))
                    job.cancel()
                    throw CancellationException("left while writing")
                }, { removed++; dest.delete() })
            }
            job.join()
        }
        assertEquals(1, removed)
    }

    @Test
    fun replacingAnEarlierFile_neverRemovesIt() {
        val dest = tmp.newFile("chosen.klipp").apply { writeBytes(ByteArray(10) { 5 }) }
        var removed = 0
        var replacing: Boolean? = null
        runCatching {
            runBlocking {
                PackagePublish.writeNew(Dispatchers.IO, { true }, { r -> replacing = r; throw IOException("replace failed") }, { removed++ })
            }
        }
        assertEquals(true, replacing)
        assertEquals(0, removed)
    }
}
