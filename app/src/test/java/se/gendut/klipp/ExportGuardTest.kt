package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ExportGuard
import se.gendut.klipp.engine.ExportService
import android.net.Uri
import java.io.File

/** An export lost with the process is reported at the next start, and its leftovers are removed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ExportGuardTest {
    private val c = RuntimeEnvironment.getApplication()

    @Test fun anExportCutOffIsReportedOnceAndItsFilesGo() {
        Str.init(c)
        ExportGuard.begin(c, "Sommarfilm")
        val tmp = File(c.cacheDir, "export_123.mp4").apply { writeText("x") }
        val pkg = File(c.cacheDir, "package_9.klipp").apply { writeText("x") }
        val other = File(c.cacheDir, "thumbs.bin").apply { writeText("x") }
        // (the process died here) – the next start:
        assertEquals(ExportGuard.Notice("Sommarfilm", saved = false), ExportGuard.interrupted(c))
        assertFalse(tmp.exists())
        assertFalse(pkg.exists())
        assertTrue("other cache files stay", other.exists())
        assertNull("said once", ExportGuard.interrupted(c))
    }

    @Test fun aFinishedExportIsNotReported() {
        Str.init(c)
        ExportGuard.begin(c, "Klar")
        ExportGuard.end(c)
        assertNull(ExportGuard.interrupted(c))
    }

    /** MediaStore as the tests set it: entry → pending (true), published (false); gone when absent. Made at [added] (s). */
    private class FakeEntries(val rows: MutableMap<Uri, Boolean>, val added: MutableMap<Uri, Long> = mutableMapOf()) : ExportGuard.Entries {
        val deleted = mutableListOf<Uri>()
        /** Called while listing: an export starting in the middle of the sweep. */
        var whileListing: () -> Unit = {}
        override fun pending(c: android.content.Context, uri: Uri) = rows[uri]
        override fun ownPending(c: android.content.Context, before: Long): List<Uri> {
            whileListing()
            return rows.filter { (u, p) -> p && (added[u] ?: 0) < before }.keys.toList()
        }
        /** Documents in a chosen folder: whole, half or not to be told; [stuck]: the provider keeps them. */
        val docs = mutableMapOf<Uri, Boolean?>()
        var stuck = false
        override fun whole(c: android.content.Context, uri: Uri, length: Long) = docs[uri]
        override fun delete(c: android.content.Context, uri: Uri) { if (stuck) error("kept"); deleted += uri; rows.remove(uri) }
    }

    private val doc = Uri.parse("content://com.example.documents/tree/a/document/b")

    /** The mark that says "published" didn't reach the disk: the document itself tells, and a finished film is never removed. */
    @Test fun aWholeDocumentWithoutItsMarkIsKeptAndSaidSaved() {
        Str.init(c)
        val f = FakeEntries(mutableMapOf()).apply { docs[doc] = true }
        withEntries(f) {
            ExportGuard.begin(c, "Hel"); ExportGuard.writing(c, doc, 1000)
            assertEquals(true, ExportGuard.interrupted(c)?.saved)
            assertTrue(f.deleted.isEmpty())
            assertNull(ExportGuard.interrupted(c)); assertTrue(f.deleted.isEmpty())
        }
    }

    /** A half document is removed – at a later start too, when the process went or the folder didn't answer at the first. */
    @Test fun aHalfDocumentIsRemovedOnceItsFolderAnswers() {
        Str.init(c)
        val f = FakeEntries(mutableMapOf()).apply { docs[doc] = null }
        withEntries(f) {
            ExportGuard.begin(c, "Halv"); ExportGuard.writing(c, doc, 1000)
            // the marks taken, then the process goes before the work on them is done
            ExportGuard.captureInterrupted(c)
            assertNull(ExportGuard.interrupted(c)); assertTrue("not told: left alone", f.deleted.isEmpty())
            f.docs[doc] = false; f.stuck = true
            ExportGuard.interrupted(c); assertTrue(f.deleted.isEmpty())
            f.stuck = false
            ExportGuard.interrupted(c); assertEquals(listOf(doc), f.deleted)
            ExportGuard.interrupted(c); assertEquals("once", listOf(doc), f.deleted)
        }
    }

    @Test fun aFolderThatNeverAnswersIsForgottenInTheEnd() {
        Str.init(c)
        val f = FakeEntries(mutableMapOf()).apply { docs[doc] = null }
        withEntries(f) {
            ExportGuard.leave(c, doc, 1000)
            repeat(20) { ExportGuard.interrupted(c) }
            f.docs[doc] = false
            ExportGuard.interrupted(c)
            assertTrue(f.deleted.isEmpty())
        }
    }

    private fun withEntries(f: FakeEntries, block: () -> Unit) {
        val real = ExportGuard.entries
        ExportGuard.entries = f
        try { block() } finally { ExportGuard.entries = real }
    }

    @Test fun theProcessDyingInTheCopyLeavesNoHalfFile() {
        Str.init(c)
        val half = Uri.parse("content://media/external/video/media/11")
        val f = FakeEntries(mutableMapOf(half to true))
        withEntries(f) {
            ExportGuard.begin(c, "Halv")
            ExportGuard.writing(c, half)
            // (the process died in the copy) – the next start:
            assertEquals(ExportGuard.Notice("Halv", saved = false), ExportGuard.interrupted(c))
            assertEquals(listOf(half), f.deleted)
        }
    }

    @Test fun theProcessDyingRightAfterPublishingIsReportedAsSaved() {
        Str.init(c)
        val whole = Uri.parse("content://media/external/video/media/12")
        // published in MediaStore, the process gone before it could note it
        val f = FakeEntries(mutableMapOf(whole to false))
        withEntries(f) {
            ExportGuard.begin(c, "Sparad")
            ExportGuard.writing(c, whole)
            assertEquals(ExportGuard.Notice("Sparad", saved = true, place = Str.t(R.string.exportui_place_default), fileUri = whole, fileMime = "video/mp4"), ExportGuard.interrupted(c))
            assertTrue("a published file is never removed", f.deleted.isEmpty())
        }
    }

    @Test fun thePublishedMarkMeansSavedWithoutAsking() {
        Str.init(c)
        val f = FakeEntries(mutableMapOf())
        withEntries(f) {
            ExportGuard.begin(c, "Klar men avbruten")
            ExportGuard.writing(c, Uri.parse("content://media/external/video/media/13"))
            ExportGuard.published(c)
            assertEquals(ExportGuard.Notice("Klar men avbruten", saved = true, place = Str.t(R.string.exportui_place_default),
                fileUri = Uri.parse("content://media/external/video/media/13"), fileMime = "video/mp4"), ExportGuard.interrupted(c))
        }
    }

    @Test fun theStartRemovesHalfFilesLeftWithoutAMark() {
        Str.init(c)
        val a = Uri.parse("content://media/external/video/media/21")
        val b = Uri.parse("content://media/external/video/media/22")
        val whole = Uri.parse("content://media/external/video/media/23")
        val f = FakeEntries(mutableMapOf(a to true, b to true, whole to false))
        withEntries(f) {
            ExportGuard.end(c)
            assertEquals(2, ExportGuard.sweep(c, before = 1_000))
            assertEquals(setOf(a, b), f.deleted.toSet())
            // an export begun meanwhile: its entry is left alone
            f.rows[a] = true
            ExportGuard.begin(c, "Pågår")
            assertEquals(0, ExportGuard.sweep(c, before = 1_000))
            ExportGuard.end(c)
        }
    }

    /** An export that starts while the sweep looks – after its check that none runs – keeps its new entry. */
    @Test fun anExportStartedDuringTheSweepKeepsItsFile() {
        Str.init(c)
        val old = Uri.parse("content://media/external/video/media/31")
        val fresh = Uri.parse("content://media/external/video/media/32")
        val f = FakeEntries(mutableMapOf(old to true), mutableMapOf(old to 900))
        withEntries(f) {
            ExportGuard.end(c)
            // the process started at 1000 s; the export begins and makes its entry while the sweep lists
            f.whileListing = { ExportGuard.begin(c, "Ny"); ExportGuard.writing(c, fresh); f.rows[fresh] = true; f.added[fresh] = 1_005 }
            assertEquals(1, ExportGuard.sweep(c, before = 1_000))
            assertEquals(listOf(old), f.deleted)
            assertEquals(true, f.rows[fresh])
            ExportGuard.end(c)
        }
    }

    @Test fun theCopyIsWholeAndTheTestLatchHoldsItHalfway() {
        val data = ByteArray(1_000_000) { (it * 31).toByte() }
        // not armed (Klipp itself): straight through
        val out1 = java.io.ByteArrayOutputStream()
        se.gendut.klipp.engine.Exporter.copyFile(data.inputStream(), out1, data.size.toLong())
        assertTrue(data.contentEquals(out1.toByteArray()))
        // armed: held with half in the file, until released
        val latch = se.gendut.klipp.engine.ExportLatch
        latch.enabled = true
        try {
            latch.arm(30)
            val out2 = java.io.ByteArrayOutputStream()
            val t = Thread { se.gendut.klipp.engine.Exporter.copyFile(data.inputStream(), out2, data.size.toLong()) }.apply { start() }
            var waited = 0
            while (!latch.state.startsWith("held") && waited < 5000) { Thread.sleep(10); waited += 10 }
            val held = latch.state.removePrefix("held ").toLong()
            assertTrue(held >= data.size / 2 && held < data.size)
            Thread.sleep(100)
            assertEquals("nothing more written while held", held, out2.size().toLong())
            latch.release()
            t.join(5000)
            assertEquals("released", latch.state)
            assertTrue(data.contentEquals(out2.toByteArray()))
        } finally {
            latch.enabled = false
        }
    }


    @Test fun delayedProviderCleanupCannotConsumeANewExportsMarks() {
        Str.init(c)
        val old = Uri.parse("content://cloud/tree/a/document/old")
        val next = Uri.parse("content://cloud/tree/a/document/new")
        val f = FakeEntries(mutableMapOf(old to true, next to true)).apply { docs[old] = false; docs[next] = false }
        withEntries(f) {
            ExportGuard.begin(c, "Old")
            ExportGuard.writing(c, old)
            val cleanup = ExportGuard.captureInterrupted(c)
            assertTrue(f.deleted.isEmpty())
            ExportGuard.begin(c, "New")
            ExportGuard.writing(c, next)
            try {
                assertEquals(ExportGuard.Notice("Old", false), cleanup())
                assertEquals(listOf(old), f.deleted)
                assertEquals(next, ExportGuard.file(c))
            } finally { ExportGuard.end(c) }
        }
    }
}
