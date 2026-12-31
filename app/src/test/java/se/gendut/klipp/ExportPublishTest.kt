package se.gendut.klipp

import android.net.Uri
import android.content.ContextWrapper
import se.gendut.klipp.engine.SoundFormat
import android.system.OsConstants
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ExportGuard
import se.gendut.klipp.engine.ExportPublish
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream

/**
 * An export's file counts as saved only once it is written, flushed, synced through its still open descriptor, closed,
 * checked where it lies and published – in that order ([ExportPublish]). Through the real save with destinations of
 * the tests' own: every step recorded, failures and cancels at each step, the process dying at each boundary (an Error
 * no cleanup catches, then the next start's [ExportGuard.interrupted]), and a document provider that hands over a file
 * (or a filesystem without fsync) that can't be synced – and what the trace then says it confirmed. (The real descriptor's fstat/fsync can't run here – Robolectric doesn't emulate them –
 * so the device check is the export's trace: "export: saved, synced to storage".)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ExportPublishTest {
    private val c = RuntimeEnvironment.getApplication()
    private val log = mutableListOf<String>()

    private val initialRevision = ExportPublish.keptRevision.intValue

    @Before fun setUp() {
        Str.init(c)
        ExportGuard.end(c)
        ExportPublish.steps = { log += "step $it" }
    }

    @After fun tearDown() {
        ExportPublish.keptRevision.intValue = initialRevision
        ExportPublish.steps = null
        ExportGuard.end(c)
    }

    /** The process dying here: nothing catches it, as nothing runs after a kill. */
    private class ProcessDeath : Error("process killed")

    private fun export(bytes: Int = 300_000) = File.createTempFile("export_", ".mp4", c.cacheDir).apply { writeBytes(ByteArray(bytes) { (it * 7).toByte() }) }

    /** A destination's writable side: records writes, flush, sync and close (and what failed). */
    private inner class FakeOut(val sync: ExportPublish.Sync = ExportPublish.Sync.SYNCED, val failSync: Boolean = false, val failClose: Boolean = false,
                                val onSync: () -> Unit = {}) : ExportPublish.Out {
        val data = ByteArrayOutputStream()
        var closes = 0
        var open = true
        override val stream: OutputStream = object : OutputStream() {
            var wrote = false
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) {
                check(open) { "written after close" }
                if (!wrote) { wrote = true; log += "write" }
                data.write(b, off, len)
            }
            override fun flush() { log += "flush" }
        }
        override fun sync(): ExportPublish.Sync {
            check(open) { "synced after close" }
            log += "sync"; onSync()
            if (failSync) throw IOException("EIO (Input/output error)")
            return sync
        }
        override fun close() {
            closes++; log += "close"
            open = false
            if (failClose) throw IOException("close failed: the provider reported an error")
        }
    }

    /** Where the file goes: verify, publish and discard recorded; [published] is what the next start would find. */
    private inner class FakeTarget(val out: FakeOut, val failVerify: Boolean = false, val onPublish: () -> Unit = {}) : ExportPublish.Target {
        override val uri: Uri = Uri.parse("content://media/external/video/media/77")
        var published = false
        var discarded = false
        override fun open() = out
        override fun verify(length: Long) {
            log += "verify (closed: ${!out.open}, ${out.data.size()} of $length bytes)"
            if (failVerify) error("The saved file isn't whole")
        }
        override fun publish() {
            log += "publish (verified before: ${log.any { it.startsWith("verify") }}, noted before: ${ExportGuard.isPublished(c)})"
            published = true
            onPublish()
        }
        override fun discard() { log += "discard"; discarded = true }
    }

    @Test fun failureBeforeOpeningAlsoDiscardsBothFiles() {
        val file = export()
        val target = FakeTarget(FakeOut())
        val broken = object : ExportPublish.Target by target {
            override val uri: Uri get() = throw IOException("cannot register destination")
        }
        val error = runCatching { ExportPublish.save(c, broken, file) { false } }.exceptionOrNull()
        assertTrue(error is IOException)
        assertTrue(target.discarded)
        assertFalse(file.exists())
    }

    @Test fun theOrderIsWriteFlushSyncCloseVerifyPublishNote() {
        val f = export()
        val out = FakeOut()
        val t = FakeTarget(out)
        ExportGuard.begin(c, "Ordning")
        val r = ExportPublish.save(c, t, f) { false }
        log += "saved (noted: ${ExportGuard.isPublished(c)})"
        assertEquals(ExportPublish.Sync.SYNCED, r)
        assertEquals(listOf(
            // (the copy flushes once halfway, for the test build's latch)
            "write", "flush", "step written", "flush", "step flushed", "sync", "step synced synced", "close", "step closed",
            "verify (closed: true, 300000 of 300000 bytes)", "step verified",
            "publish (verified before: true, noted before: false)", "step published", "step noted", "saved (noted: true)",
        ), log)
        assertEquals("closed once", 1, out.closes)
        assertFalse("the export's temporary file goes", f.exists())
        assertEquals(t.uri, ExportGuard.file(c))
    }

    @Test fun aSyncFailureStopsThePublishingAndRemovesOnlyTheJobsFile() {
        val f = export()
        val out = FakeOut(failSync = true)
        val t = FakeTarget(out)
        ExportGuard.begin(c, "Synkfel")
        try { ExportPublish.save(c, t, f) { false }; fail("saved despite the sync failure") } catch (e: IOException) { assertTrue(e.message!!.contains("EIO")) }
        assertFalse(t.published); assertTrue(t.discarded)
        assertEquals("closed once, after the failed sync", 1, out.closes)
        assertFalse(log.any { it.startsWith("verify") || it.startsWith("publish") })
        assertFalse(ExportGuard.isPublished(c))
        assertFalse(f.exists())
    }

    @Test fun aCloseFailureStopsThePublishing() {
        val f = export()
        val out = FakeOut(failClose = true)
        val t = FakeTarget(out)
        ExportGuard.begin(c, "Stängfel")
        try { ExportPublish.save(c, t, f) { false }; fail("saved despite the close failure") } catch (e: IOException) { assertTrue(e.message!!.contains("close")) }
        assertEquals("not closed twice", 1, out.closes)
        assertFalse(t.published); assertTrue(t.discarded)
        assertFalse(log.any { it.startsWith("verify") || it.startsWith("publish") })
        assertFalse(ExportGuard.isPublished(c))
    }

    @Test fun aFailedCheckStopsThePublishing() {
        val t = FakeTarget(FakeOut(), failVerify = true)
        ExportGuard.begin(c, "Kontrollfel")
        try { ExportPublish.save(c, t, export()) { false }; fail() } catch (_: IllegalStateException) {}
        assertFalse(t.published); assertTrue(t.discarded); assertFalse(ExportGuard.isPublished(c))
    }

    @Test fun aCancelInTheCopyOrBeforePublishingIsNotSaved() {
        for (late in listOf(false, true)) {
            log.clear()
            var cancel = !late
            // late: the cancel comes while the data are synced – after the copy, before publishing
            val out = FakeOut(onSync = { cancel = true })
            val t = FakeTarget(out)
            ExportGuard.begin(c, "Avbruten")
            try { ExportPublish.save(c, t, export()) { cancel }; fail("saved despite the cancel (late=$late)") } catch (_: java.util.concurrent.CancellationException) {}
            assertFalse(t.published); assertTrue(t.discarded); assertFalse(ExportGuard.isPublished(c))
            assertEquals(1, out.closes)
            ExportGuard.end(c)
        }
    }

    @Test fun aCancelAfterPublishingKeepsTheFile() {
        var cancel = false
        val t = FakeTarget(FakeOut(), onPublish = { cancel = true })
        ExportGuard.begin(c, "Sen avbrytning")
        ExportPublish.save(c, t, export()) { cancel }
        assertTrue(t.published); assertFalse("a published export is never removed", t.discarded)
        assertTrue(ExportGuard.isPublished(c))
    }

    /** MediaStore as the next start sees it: the entry pending (true) or published (false); deletions recorded. */
    private class Entries(val uri: Uri, var pending: Boolean?) : ExportGuard.Entries {
        val deleted = mutableListOf<Uri>()
        override fun pending(c: android.content.Context, uri: Uri) = if (uri == this.uri) pending else null
        override fun ownPending(c: android.content.Context, before: Long) = emptyList<Uri>()
        override fun delete(c: android.content.Context, uri: Uri) { deleted += uri; pending = null }
    }

    /** The process killed at [where]: what the next start says, and whether it removed the file. */
    private fun dieAt(where: String): Pair<ExportGuard.Notice?, Boolean> {
        log.clear()
        val out = FakeOut(onSync = { if (where == "sync") throw ProcessDeath() })
        val t = FakeTarget(out, onPublish = { if (where == "published") throw ProcessDeath() })
        ExportPublish.steps = { s -> log += "step $s"; if ((where == "written" && s == "written") || (where == "closed" && s == "closed") || (where == "verified" && s == "verified")) throw ProcessDeath() }
        ExportGuard.begin(c, "Dog vid $where")
        try { ExportPublish.save(c, t, export()) { false }; fail("not killed at $where") } catch (_: ProcessDeath) {}
        assertFalse("a death runs no cleanup", t.discarded)
        // the next start: the entry as the death left it
        val e = Entries(t.uri, pending = !t.published)
        val real = ExportGuard.entries
        ExportGuard.entries = e
        return try { ExportGuard.interrupted(c) to e.deleted.isNotEmpty() } finally { ExportGuard.entries = real; ExportPublish.steps = { log += "step $it" } }
    }

    @Test fun theProcessDyingBeforePublishingLeavesNoFileAndNoSavedNotice() {
        for (where in listOf("written", "sync", "closed", "verified")) {
            val (n, removed) = dieAt(where)
            assertEquals(where, false, n?.saved)
            assertTrue("the half or unconfirmed entry is removed ($where)", removed)
        }
    }

    @Test fun theProcessDyingRightAfterPublishingIsSavedAndKept() {
        val (n, removed) = dieAt("published")
        assertEquals(true, n?.saved)
        assertFalse("a published file is never removed", removed)
    }

    /**
     * A document provider that hands over a regular file (synced), a pipe or socket, or a file on a filesystem without
     * fsync (neither can be synced): all saved, each checked after the close, and the trace says what was confirmed –
     * never more (a pipe is how the bytes are taken, not where the file is stored).
     */
    @Test fun aFolderWithAFileOrAPipeIsSaved() {
        for (kind in ExportPublish.Sync.entries) {
            log.clear()
            val t = FakeTarget(FakeOut(sync = kind))
            ExportGuard.begin(c, "Mapp $kind")
            assertEquals(kind, ExportPublish.save(c, t, export()) { false })
            assertTrue(t.published); assertTrue(ExportGuard.isPublished(c))
            assertTrue("verified after the close also without a sync", log.indexOf("close") < log.indexOfFirst { it.startsWith("verify") })
            ExportGuard.end(c)
        }
    }

    /** fsync's "can't be synced" errors are told apart from its failures. */
    @Test fun unsupportedSyncIsNotAFailure() {
        assertNotEquals("the platform's errno values are there", OsConstants.EINVAL, OsConstants.EIO)
        for (e in listOf(OsConstants.EINVAL, OsConstants.ENOTSUP, OsConstants.EOPNOTSUPP, OsConstants.ENOSYS)) assertTrue("$e", ExportPublish.unsupported(e))
        for (e in listOf(OsConstants.EIO, OsConstants.ENOSPC, OsConstants.EDQUOT, OsConstants.EBADF, OsConstants.EROFS)) assertFalse("$e", ExportPublish.unsupported(e))
    }

    @Test fun theTraceSaysWhatWasConfirmedAndNoMore() {
        assertEquals("export: saved – written, fsync returned, closed, read back (length, tracks)",
            ExportPublish.confirmed(ExportPublish.Sync.SYNCED, provider = false))
        assertEquals("export: saved – written, closed (a pipe or socket: no fsync possible), read back (length, tracks); storage behind the provider's descriptor not confirmed",
            ExportPublish.confirmed(ExportPublish.Sync.NOT_A_FILE, provider = true))
        assertEquals("export: saved – written, closed (fsync not supported by that filesystem), read back (length, tracks); storage behind the provider's descriptor not confirmed",
            ExportPublish.confirmed(ExportPublish.Sync.UNSUPPORTED, provider = true))
        // a synced document from a provider: fsync on its descriptor – still nothing claimed about storage behind it
        assertTrue(ExportPublish.confirmed(ExportPublish.Sync.SYNCED, provider = true).endsWith("not confirmed"))
    }

    @Test fun failedFolderVerificationCanReuseRenderForMovies() {
        val file = export()
        val bytes = file.readBytes()
        val folder = FakeTarget(FakeOut(), failVerify = true)
        val movies = FakeTarget(FakeOut())
        ExportGuard.begin(c, "fallback")
        ExportPublish.folderOrMovies(c, folder, file, { false }) {
            assertTrue(folder.discarded)
            assertTrue(file.readBytes().contentEquals(bytes))
            ExportPublish.save(c, movies, file) { false }
            movies.uri
        }
        assertTrue(movies.published)
        assertFalse(file.exists())
    }

    /** The folder's provider keeps the half file: the export goes to Movies, and the half file is removed at a later start. */
    @Test fun aHalfFileTheFolderKeepsIsNotForgotten() {
        val file = export()
        val doc = Uri.parse("content://com.example.documents/tree/a/document/half")
        val folder = object : ExportPublish.Target {
            override val uri = doc
            override fun open() = FakeOut(failSync = true)
            override fun verify(length: Long) = Unit
            override fun publish() = Unit
            override fun discard() = error("the provider kept it")
        }
        val movies = FakeTarget(FakeOut())
        ExportGuard.begin(c, "kvar")
        ExportPublish.folderOrMovies(c, folder, file, { false }) { ExportPublish.save(c, movies, file) { false }; movies.uri }
        ExportGuard.end(c)
        assertTrue(movies.published)
        val e = Entries(movies.uri, false)
        val real = ExportGuard.entries
        ExportGuard.entries = e
        try { ExportGuard.interrupted(c) } finally { ExportGuard.entries = real }
        assertEquals(listOf(doc), e.deleted)
    }

    @Test fun cancelledFolderCopyNeverFallsBack() {
        val file = export()
        val folder = FakeTarget(FakeOut())
        val result = runCatching { ExportPublish.folderOrMovies(c, folder, file, { true }) { error("unexpected retry") } }
        assertTrue(result.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertTrue(folder.discarded)
        assertFalse(file.exists())
    }

    @Test fun failedFinalDestinationKeepsFinishedVideoForRetry() {
        val dir = File(c.filesDir, "package-replace")
        val file = export()
        val bytes = file.readBytes()
        val result = runCatching {
            ExportPublish.moviesOrKeep(c, file, "export/title", { false }) { FakeTarget(FakeOut(failSync = true)) }
        }
        assertTrue(result.exceptionOrNull() is IOException)
        val kept = dir.listFiles()!!.single { it.name.endsWith("_export-title.mp4") }
        try {
            assertFalse(file.exists())
            assertTrue(bytes.contentEquals(kept.readBytes()))
        } finally { kept.delete() }
    }

    @Test fun cancelNeverRescuesOrPublishesAVideo() {
        val file = export()
        val revision = ExportPublish.keptRevision.intValue
        val result = runCatching {
            ExportPublish.moviesOrKeep(c, file, "cancel", { true }) { error("must not start") }
        }
        assertTrue(result.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertFalse(file.exists())
        assertEquals(revision, ExportPublish.keptRevision.intValue)
    }

    private fun dir() = java.nio.file.Files.createTempDirectory(c.cacheDir.toPath(), "t").toFile()
    private fun isolated(files: File) = object : ContextWrapper(c) {
        override fun getFilesDir() = files
    }

    @Test fun cancelDuringFallbackStages() {
        for (stage in listOf("folder", "before", "create", "insert", "copy", "sync", "syncFail")) {
            var stop = false
            var copying = false
            val files = dir()
            val x = isolated(files)
            val file = export()
            val cancelled = { stop || (copying && "write" in log) }
            val folder = FakeTarget(FakeOut(failSync = true, onSync = { if (stage == "folder") stop = true }))
            val movies = FakeTarget(FakeOut(failSync = stage == "syncFail",
                onSync = { if (stage.startsWith("sync")) stop = true }))
            val result = runCatching {
                ExportPublish.folderOrMovies(x, folder, file, cancelled) {
                    assertFalse(stage == "folder")
                    if (stage == "before") stop = true
                    ExportPublish.moviesOrKeep(x, file, stage, cancelled) {
                        if (stage == "create" || stage == "insert") stop = true
                        if (stage == "insert") error("insert")
                        if (stage == "copy") { log.clear(); copying = true }
                        movies
                    }
                }
            }
            assertTrue(stage, result.exceptionOrNull() is kotlinx.coroutines.CancellationException)
            assertTrue(folder.discarded)
            assertEquals(stage, stage in listOf("create", "copy", "sync", "syncFail"), movies.discarded)
            assertFalse(movies.published)
            assertFalse(File(files, "package-replace").exists())
            assertFalse(file.exists())
        }
    }

    @Test fun postPublicationThrowNeverDuplicates() {
        for (at in listOf("published", "noted")) for (inMovies in listOf(false, true)) {
            ExportPublish.steps = { if (it == at) error("after publication") }
            val files = dir()
            val x = isolated(files)
            val file = export()
            val target = FakeTarget(FakeOut())
            var fallbacks = 0
            val failure = runCatching {
                if (inMovies) ExportPublish.moviesOrKeep(x, file, "x", { false }) { target }
                else ExportPublish.folderOrMovies(x, target, file, { false }) { fallbacks++; target.uri }
            }
            assertEquals("after publication", failure.exceptionOrNull()?.message)
            assertTrue(target.published)
            assertFalse(target.discarded)
            assertEquals(0, fallbacks)
            assertFalse(File(files, "package-replace").exists())
        }
    }

    private fun rescued(name: String, ext: String): File {
        val files = dir()
        val file = File.createTempFile("export_", ".$ext", c.cacheDir).apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val result = runCatching {
            ExportPublish.moviesOrKeep(isolated(files), file, name, { false }) { error("insert") }
        }
        assertTrue(result.exceptionOrNull() is IOException)
        assertFalse(file.exists())
        return File(files, "package-replace").listFiles()!!.single()
    }

    @Test fun rescueKeepsSoundType() {
        for (format in SoundFormat.entries) {
            val kept = rescued("ljud", format.ext)
            assertEquals(format.ext, kept.extension)
            assertTrue(byteArrayOf(1, 2, 3).contentEquals(kept.readBytes()))
        }
    }

    @Test fun rescueNamesBlankAndLongEmoji() {
        assertTrue(rescued("   ", "mp4").name.endsWith("_Klipp.mp4"))
        val name = "a" + "😀".repeat(100)
        assertTrue(rescued(name, "mp4").name.endsWith("_a" + "😀".repeat(23) + ".mp4"))
    }

    @Test fun impossibleRescueKeepsOriginalError() {
        val notDirectory = File.createTempFile("blocked", null, c.cacheDir)
        val file = export()
        val error = IOException("insert")
        val revision = ExportPublish.keptRevision.intValue
        val result = runCatching {
            ExportPublish.moviesOrKeep(isolated(notDirectory), file, "x", { false }) { throw error }
        }
        assertTrue(result.exceptionOrNull() === error)
        assertEquals(revision, ExportPublish.keptRevision.intValue)
        assertFalse(file.exists())
        assertTrue(notDirectory.isFile)
    }
}
