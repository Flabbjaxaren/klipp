package se.gendut.klipp

import android.net.Uri
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.SrtSave
import java.io.File

/** A15-F35: a caption track's SRT written to the place picked – whole, or the new document removed and said. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SrtSaveTest {
    private val c = RuntimeEnvironment.getApplication()
    private val uri = Uri.parse("content://docs/document/captions.srt")
    private val text = "1\n00:00:01,000 --> 00:00:02,000\nHej\n\n"

    @Before fun setUp() = Str.init(c)

    /** The picked document as a provider keeps it: [keep] what it holds of a write, [length] what it says of it. */
    private class Docs(
        val keep: (ByteArray) -> ByteArray = { it },
        val length: (ByteArray) -> Long = { it.size.toLong() },
        val onWrite: () -> Unit = {},
        val fail: Boolean = false,
    ) : SrtSave.Io {
        val files = HashMap<Uri, ByteArray>()
        val deleted = mutableListOf<Uri>()
        override fun write(uri: Uri, bytes: ByteArray) {
            if (fail) throw java.io.IOException("no room")
            files[uri] = keep(bytes)
            onWrite()
        }
        override fun length(uri: Uri) = length(files[uri] ?: ByteArray(0))
        override fun matches(uri: Uri, bytes: ByteArray) = files[uri]?.contentEquals(bytes) == true
        override fun delete(uri: Uri) { deleted += uri; files.remove(uri) }
    }

    private fun record() = File(c.filesDir, "pending_srt.json").apply { writeText(JSONObject().put("text", text).put("n", 1).toString()) }
    private val failed get() = Str.t(R.string.projectcontroller_captions_srt_failed, "")

    @Test fun aWholeWriteIsSavedAndSaid() = runBlocking {
        val rec = record()
        val docs = Docs()
        val msg = SrtSave.picked(rec, uri, docs)
        assertEquals(Str.p(R.plurals.projectcontroller_captions_srt_saved, 1, 1), msg)
        assertArrayEquals(text.toByteArray(), docs.files[uri])
        assertFalse("nothing waits any more", rec.exists())
    }

    /** The project closed (the controller's scope cancelled) in the middle of the write. */
    @Test fun aCancelInTheWriteRemovesTheDocumentAndKeepsTheSrtWaiting() = runBlocking {
        val rec = record()
        lateinit var job: Job
        // half of it written when the cancel comes (the write stops there)
        val docs = Docs(keep = { it.copyOf(it.size / 2) }, onWrite = { job.cancel(); throw kotlinx.coroutines.CancellationException("stopped in the write") })
        job = launch(Dispatchers.Default, start = CoroutineStart.LAZY) { SrtSave.picked(rec, uri, docs) }
        job.start()
        job.join()
        assertEquals("the half file removed", listOf(uri), docs.deleted)
        assertTrue("the SRT still waits", rec.exists())
    }

    @Test fun aLengthTheProviderCantTellIsCheckedByReadingItBack() = runBlocking {
        val rec = record()
        // the provider kept 10 bytes and can't say how long the file is
        val docs = Docs(keep = { it.copyOf(10) }, length = { -1L })
        val msg = SrtSave.picked(rec, uri, docs)
        assertTrue(msg, msg!!.startsWith(failed))
        assertEquals(listOf(uri), docs.deleted)
        assertFalse(rec.exists())
    }

    @Test fun aFailedWriteIsSaidAndItsDocumentRemoved() = runBlocking {
        val rec = record()
        val docs = Docs(fail = true)
        val msg = SrtSave.picked(rec, uri, docs)
        assertTrue(msg, msg!!.startsWith(failed))
        assertEquals(listOf(uri), docs.deleted)
        assertFalse(rec.exists())
    }

    @Test fun missingOrBrokenRecordDoesNotLeaveABlankDocument() = runBlocking {
        for (contents in listOf(null, "{", "{}", """{"n":1,"text":""}""")) {
            val rec = record()
            if (contents == null) rec.delete() else rec.writeText(contents)
            val docs = Docs()
            val msg = SrtSave.picked(rec, uri, docs)
            assertTrue(msg, msg!!.startsWith(failed))
            assertEquals(listOf(uri), docs.deleted)
            assertFalse(rec.exists())
        }
    }

    @Test fun noPlacePickedLetsTheSrtGo() = runBlocking {
        val rec = record()
        assertNull(SrtSave.picked(rec, null, Docs()))
        assertFalse(rec.exists())
    }

    @Test fun matchingLengthDoesNotHideCorruptedCaptions() = runBlocking {
        val docs = Docs(keep = { it.copyOf().apply { this[0] = 0 } })
        val msg = SrtSave.picked(record(), uri, docs)
        assertTrue(msg, msg!!.startsWith(failed))
        assertEquals(listOf(uri), docs.deleted)
    }
}
