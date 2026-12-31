package se.gendut.klipp

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.IOException
import kotlin.coroutines.Continuation
import kotlin.coroutines.cancellation.CancellationException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import se.gendut.klipp.engine.CrawImport
import se.gendut.klipp.engine.CrawSettings
import se.gendut.klipp.engine.CrawSource

@Implements(value = CrawImport::class, isInAndroidSdk = false)
class K90CrawShadow {
    @Suppress("unused", "UNUSED_PARAMETER")
    @Implementation
    fun convert(context: Context, uri: Uri, destination: File, settings: CrawSettings,
                continuation: Continuation<Unit>): Any? {
        outputs += destination
        destination.writeText("developed ${settings.ei}")
        probe()
        failure?.let { throw it }
        return Unit
    }

    companion object {
        val outputs = mutableListOf<File>()
        var failure: Throwable? = null
        var probe: () -> Unit = {}
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    instrumentedPackages = ["se.gendut.klipp.engine.CrawImport"],
    shadows = [ProjectCoverageEngineShadow::class, K90CrawShadow::class],
)
class K90RedevelopTest {
    @get:Rule val fix = ProjectCoverageFixture()

    private val old = CrawSettings()
    private val new = old.copy(ei = 800)
    private lateinit var original: File

    @Before fun open() {
        K90CrawShadow.outputs.clear()
        K90CrawShadow.failure = null
        K90CrawShadow.probe = {}
        original = File(fix.context.filesDir, "original.craw").apply { writeText("raw") }
        openSource(false)
    }

    private fun openSource(shared: Boolean) {
        val files = fix.k75Files()
        val entry = files.getJSONObject(0)
        entry.put("craw", CrawSource(Uri.fromFile(original), old).toJson())
        if (shared) {
            val sharedFile = File(fix.context.filesDir, "media/shared/edit.mp4")
            sharedFile.parentFile!!.mkdirs()
            sharedFile.writeText("shared")
            for (i in 0..1) files.getJSONObject(i).put("uri", Uri.fromFile(sharedFile).toString())
        }
        fix.k75Open(if (shared) "shared" else "film", files)
        assertEquals(old, fix.controller.crawSettings(1L))
    }

    private fun uri() = checkNotNull(fix.controller.uriOf(1L))

    private fun assertPersisted(settings: CrawSettings, file: File = fix.side("film"), expected: Uri = uri()) {
        val media = JSONObject(file.readText()).getJSONArray("media")
        val item = (0 until media.length()).map { media.getJSONObject(it) }.single { it.getLong("item") == 1L }
        assertEquals(expected.toString(), item.getString("uri"))
        assertEquals(CrawSource(Uri.fromFile(original), settings), CrawSource.fromJson(item.getJSONObject("craw")))
    }

    @Test fun missingAndUnchangedDoNothing() {
        var calls = 0
        fix.run { redevelopCraw(2L, new) { calls++ } }
        fix.run { redevelopCraw(99L, new) { calls++ } }
        fix.run { redevelopCraw(1L, old) { calls++ } }

        assertTrue(K90CrawShadow.outputs.isEmpty())
        assertTrue(fix.messages.isEmpty())
        assertEquals(0, calls)
        assertFalse(fix.controller.busy)
    }

    @Test fun successPersistsAndProtectsTheBackup() {
        val calls = mutableListOf<CrawSettings>()
        var busyDuringConvert = false
        K90CrawShadow.probe = { busyDuringConvert = fix.controller.busy }

        fix.run { redevelopCraw(1L, new) { calls += it } }
        val first = K90CrawShadow.outputs.single()
        assertTrue(busyDuringConvert)
        assertEquals(listOf(old), calls)
        assertEquals(new, fix.controller.crawSettings(1L))
        assertEquals(Uri.fromFile(first), uri())
        assertPersisted(new)

        fix.run { redevelopCraw(1L, old) { calls += it } }
        val second = K90CrawShadow.outputs.last()
        assertEquals(listOf(old, new), calls)
        assertPersisted(old)
        assertPersisted(new, File(fix.dir, "film.media.json.bak"), Uri.fromFile(first))
        assertEquals("developed 800", first.readText())
        assertEquals("developed 0", second.readText())
        assertEquals("raw", original.readText())
        assertFalse(fix.controller.busy)
    }

    @Test fun twoRequestsBeforeTheFirstFinishesDoNotDevelopTwice() {
        val calls = mutableListOf<CrawSettings>()
        fix.run {
            redevelopCraw(1L, new) { calls += it }
            redevelopCraw(1L, old.copy(ei = 1600)) { calls += it }
        }
        assertEquals(listOf(old), calls)
        assertEquals(Uri.fromFile(K90CrawShadow.outputs.single()), uri())
        assertPersisted(new)
        assertFalse(fix.controller.busy)
    }

    @Test fun sharedDevelopedCopySurvives() {
        openSource(true)
        val shared = File(checkNotNull(uri().path))
        assertEquals(uri(), fix.controller.uriOf(2L))
        fix.run { redevelopCraw(1L, new) {} }

        assertEquals("shared", shared.readText())
        assertEquals(Uri.fromFile(shared), fix.controller.uriOf(2L))
        assertNotEquals(Uri.fromFile(shared), uri())
        assertEquals("raw", original.readText())
    }

    @Test fun engineRejectionCleansOutput() {
        fix.engine.refuse("media.relink", "k90-refused")
        assertFailureCleans()
        assertTrue(fix.messages.any { "k90-refused" in it.toString() })
    }

    @Test fun conversionFailureCleansOutput() {
        K90CrawShadow.failure = IOException("k90-broken")
        assertFailureCleans()
        assertTrue(fix.messages.any { "k90-broken" in it.toString() })
    }

    @Test fun cancellationCleansWithoutFailureMessage() {
        K90CrawShadow.failure = CancellationException("k90-cancel")
        assertFailureCleans()
        // bara "framkallar"-meddelandet
        assertEquals(1, fix.messages.size)
    }

    private fun assertFailureCleans() {
        val before = uri()
        var calls = 0
        fix.run { redevelopCraw(1L, new) { calls++ } }

        assertFalse(K90CrawShadow.outputs.single().exists())
        assertEquals(before, uri())
        assertPersisted(old)
        assertEquals(old, fix.controller.crawSettings(1L))
        assertEquals(0, calls)
        assertEquals("raw", original.readText())
        assertFalse(fix.controller.busy)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    instrumentedPackages = ["se.gendut.klipp.engine.CrawImport"],
    shadows = [ProjectCoverageEngineShadow::class, K90CrawShadow::class],
)
class K90CrawImportRecoveryTest {
    @get:Rule val fix = ProjectCoverageFixture()
    private lateinit var desk: K75ControllerDesk
    private val settings = CrawSettings(ei = 400, high = true)

    @Before fun setup() {
        K90CrawShadow.outputs.clear()
        K90CrawShadow.failure = null
        K90CrawShadow.probe = {}
        desk = K75ControllerDesk(fix)
        desk.openFilm()
    }

    @org.junit.After fun close() = desk.close()

    private fun accepted(failures: Int, partial: Boolean, cancel: Boolean = false) {
        val raw = desk.own("camera.craw")
        val other = desk.own(if (partial) "bad.bad" else "other.mp4")
        lateinit var job: kotlinx.coroutines.Job
        var made: List<Long>? = null
        var accepted = 0
        desk.shape = {
            accepted++
            fix.engine.snapshotFailures = failures
            if (cancel) job.cancel()
        }
        fix.run { job = import(listOf(other, raw), settings) { made = it } }
        assertEquals(if (partial) 1 else 2, accepted)
        assertEquals(cancel, job.isCancelled)
        assertFalse(fix.controller.busy)
        val output = K90CrawShadow.outputs.single()
        assertTrue("the engine accepted this file", output.exists())
        val ids = checkNotNull(made)
        assertEquals(accepted, ids.size)
        val id = ids.last()
        assertEquals(Uri.fromFile(output), fix.controller.originalUriOf(id))
        assertEquals(settings, fix.controller.crawSettings(id))
        if (!partial) assertEquals(other, fix.controller.originalUriOf(ids.first()))
        assertEquals(1, fix.steps)
        if (cancel) {
            assertTrue(fix.controller.snapshot.media.any { it.id == id })
            fix.run { undo() }
            assertFalse(fix.controller.snapshot.media.any { it.id == id })
            fix.run { redo() }
            assertEquals(Uri.fromFile(output), fix.controller.originalUriOf(id))
        }
        assertEquals(0, fix.engine.snapshotFailures)
        assertTrue(fix.controller.snapshot.media.any { it.id == id })
        fix.call { save() }
        fix.restart()
        desk.install()
        fix.run { restore() }
        assertEquals(Uri.fromFile(output), fix.controller.originalUriOf(id))
        assertEquals(settings, fix.controller.crawSettings(id))
        assertEquals("developed 400", output.readText())
    }

    @Test fun singleReadFailureAfterImport() = accepted(1, false)
    @Test fun twoReadFailuresAfterImport() = accepted(2, false)
    @Test fun firstFileRefusedAndOneReadFailure() = accepted(1, true)
    @Test fun firstFileRefusedAndTwoReadFailures() = accepted(2, true)
    @Test fun cancellationInsideImportKeepsAcceptedSources() = accepted(0, true, cancel = true)
    @Test fun ordinaryPartialImport() = accepted(0, true)

    @Test fun legacyPartialImportUsesSnapshotPaths() {
        desk.importReceipts = false
        accepted(2, partial = true)
    }

    @Test fun legacyUnambiguousImportCanRecoverByOrder() {
        desk.importReceipts = false
        accepted(3, partial = false)
    }

    @Test fun persistentReadFailureDoesNotLoseTheAcceptedSourceOrRetryImport() {
        desk.shape = { fix.engine.snapshotError = "disk busy" }
        var result: List<Long>? = null
        fix.run { import(listOf(desk.own("bad.bad"), desk.own("a.craw")), settings) { result = it } }
        assertEquals(1, fix.engine.calls("file.import").size)
        val id = checkNotNull(result).single()
        val output = K90CrawShadow.outputs.single()
        assertTrue(fix.messages.any { "disk busy" in it })
        assertEquals(Uri.fromFile(output), fix.controller.originalUriOf(id))
        assertEquals(settings, fix.controller.crawSettings(id))
        fix.engine.snapshotError = null
        fix.call { refresh() }
        assertTrue(fix.controller.snapshot.media.any { it.id == id })
        fix.call { save() }
        fix.restart()
        desk.install()
        fix.run { restore() }
        assertEquals(Uri.fromFile(output), fix.controller.originalUriOf(id))
        assertEquals("developed 400", output.readText())
    }

    @Test fun unresolvedLegacyPartialImportNeverGuessesOrDeletesTheAcceptedFile() {
        desk.importReceipts = false
        desk.shape = { fix.engine.snapshotError = "disk busy" }
        var result: List<Long>? = null
        fix.run { import(listOf(desk.own("bad.bad"), desk.own("a.craw")), settings) { result = it } }
        fix.engine.snapshotError = null
        val id = checkNotNull(result).single()
        assertNull(fix.controller.originalUriOf(id))
        assertTrue(fix.messages.any { "disk busy" in it })
        assertTrue(K90CrawShadow.outputs.single().exists())
    }

    private enum class Receipt { GOOD, MISSING, NULL_ENTRY, SHORT, LONG, FOREIGN, DUPLICATE }

    // One ordinary movie between two develops. A rejection at the front must never shift the others.
    private fun batch(receipt: Receipt, rejectFirst: Boolean, unreadable: Boolean, warning: Boolean = false) {
        val picked = listOf(desk.own("first.craw"), desk.own("movie.mp4"), desk.own("last.craw"))
        val originals = picked.map { File(checkNotNull(it.path)) }
        val bytes = originals.map { it.readBytes() }
        val session = fix.controller.projectSession
        val before = session.fds.toList()
        val previousIds = fix.controller.snapshot.media.map { it.id }.toSet()
        desk.rejectImport = { rejectFirst && it == 0 }
        desk.importReceipt = { result ->
            val paths = result.getJSONArray("itemPaths")
            when (receipt) {
                Receipt.GOOD -> Unit
                Receipt.MISSING -> result.remove("itemPaths")
                Receipt.NULL_ENTRY -> paths.put(0, JSONObject.NULL)
                Receipt.SHORT -> paths.remove(0)
                Receipt.LONG -> paths.put("/not/a/source")
                Receipt.FOREIGN -> paths.put(0, "/not/a/source")
                Receipt.DUPLICATE -> paths.put(1, paths.getString(0))
            }
            if (warning) result.getJSONArray("errors").put("unattributed error")
        }
        if (unreadable) desk.shape = { fix.engine.snapshotFailures = 3 }
        val callbacks = mutableListOf<List<Long>>()
        fix.run { import(picked, settings) { callbacks += it } }
        assertFalse(fix.controller.busy)
        val accepted = if (rejectFirst) listOf(1, 2) else listOf(0, 1, 2)
        val ids = callbacks.single()
        assertEquals(accepted.size, ids.distinct().size)
        val newMedia = fix.controller.snapshot.media.filterNot { it.id in previousIds }
        assertEquals(ids, newMedia.map { it.id })
        val sent = fix.engine.calls("file.import").single().getJSONArray("paths")
        assertEquals(accepted.map { sent.getString(it) }, newMedia.map { it.path })
        val outputs = K90CrawShadow.outputs
        assertEquals(2, outputs.size)
        val sources = listOf(Uri.fromFile(outputs.first()), picked[1], Uri.fromFile(outputs.last()))
        // Only a complete, error-free legacy import can be recovered by order without a snapshot.
        val known = when {
            !unreadable || (!rejectFirst && !warning) || receipt == Receipt.GOOD -> accepted
            receipt == Receipt.NULL_ENTRY || receipt == Receipt.FOREIGN -> accepted.drop(1)
            receipt == Receipt.DUPLICATE -> listOf(accepted.first())
            else -> emptyList()
        }
        for ((item, index) in ids.zip(accepted)) {
            val expected = sources[index].takeIf { index in known }
            assertEquals(expected, fix.controller.originalUriOf(item))
            val raw = if (index != 1 && index in known) CrawSource(picked[index], settings) else null
            assertEquals(raw, session.crawSources[item])
            if (expected != null) assertEquals(originals[index].name, newMedia.single { it.id == item }.name)
        }
        // Unresolved ownership must conservatively protect every candidate until project close.
        val retained = if (known == accepted) accepted else picked.indices.toList()
        val expectedHandles = retained.map { sent.getString(it).substringAfterLast('/').substringBefore('.').toInt() }
        assertEquals(expectedHandles, (session.fds - before.toSet()).map { it.fd })
        assertEquals(0 in retained, outputs.first().exists())
        assertEquals("developed 400", outputs.last().readText())
        originals.forEachIndexed { index, file -> assertArrayEquals(bytes[index], file.readBytes()) }
        if (warning || rejectFirst) assertTrue(fix.messages.any {
            it.contains(Str.p(R.plurals.projectcontroller_files_import_failed, 1, 1))
        })
        if (unreadable) {
            assertEquals(0, fix.engine.snapshotFailures)
            assertTrue(fix.messages.toString(), fix.messages.any {
                it.contains(Str.t(R.string.projectcontroller_read_project_failed, "busy"))
            })
        }
    }

    @Test fun rejectedDevelopOnlyLosesItsOwnCopy() = batch(Receipt.GOOD, true, false)
    @Test fun shortReceiptRequiresSnapshotPaths() = batch(Receipt.SHORT, true, false)
    @Test fun longReceiptRequiresSnapshotPaths() = batch(Receipt.LONG, true, false)
    @Test fun nullReceiptEntryIsFilledBySnapshot() = batch(Receipt.NULL_ENTRY, true, false)
    @Test fun foreignReceiptEntryIsFilledBySnapshot() = batch(Receipt.FOREIGN, true, false)
    @Test fun repeatedReceiptEntryIsFilledBySnapshot() = batch(Receipt.DUPLICATE, true, false)
    @Test fun fullBatchCanRecoverNullEntryByOrder() = batch(Receipt.NULL_ENTRY, false, true)
    @Test fun fullBatchCanRecoverTruncatedReceiptByOrder() = batch(Receipt.SHORT, false, true)
    @Test fun fullBatchCanRecoverOverlongReceiptByOrder() = batch(Receipt.LONG, false, true)
    @Test fun evenFullBatchWithErrorsCannotAssumeOrder() = batch(Receipt.MISSING, false, true, warning = true)
    @Test fun partialImportCannotTrustTruncatedReceiptByOrder() = batch(Receipt.SHORT, true, true)
    @Test fun partialImportCannotTrustOverlongReceiptByOrder() = batch(Receipt.LONG, true, true)
    @Test fun unknownHandleDoesNotBorrowARejectedRaw() = batch(Receipt.FOREIGN, true, true)
    @Test fun nullHandleDoesNotBorrowARejectedRaw() = batch(Receipt.NULL_ENTRY, true, true)
    @Test fun oneHandleCannotBeClaimedTwice() = batch(Receipt.DUPLICATE, true, true)

    @Test fun sameSourcePickedTwiceKeepsBothHandles() {
        val raw = desk.own("a.craw")
        var result: List<Long>? = null
        fix.run { import(listOf(raw, raw), settings) { result = it } }
        val ids = checkNotNull(result)
        assertEquals(2, ids.distinct().size)
        assertEquals(2, K90CrawShadow.outputs.distinct().size)
        assertEquals(K90CrawShadow.outputs.map { Uri.fromFile(it) }, ids.map { fix.controller.originalUriOf(it) })
        assertTrue(K90CrawShadow.outputs.all { it.exists() })
    }

    @Test fun cancelDuringConversionDoesNotSubmitAPartialBatch() {
        lateinit var job: kotlinx.coroutines.Job
        var result: List<Long>? = null
        K90CrawShadow.probe = { job.cancel() }
        fix.run { job = import(listOf(desk.own("a.craw")), settings) { result = it } }
        assertTrue(job.isCancelled)
        assertEquals(emptyList<Long>(), result)
        assertTrue(fix.engine.calls("file.import").isEmpty())
        assertFalse(K90CrawShadow.outputs.single().exists())
        assertFalse(fix.controller.busy)
    }

    @Test fun refusalCleansTheNewCopyOnly() {
        val original = desk.own("camera.craw")
        fix.engine.refuse("file.import", "refused")
        var result: List<Long>? = null
        fix.run { import(listOf(original), settings) { result = it } }
        assertEquals(emptyList<Long>(), result)
        assertFalse(K90CrawShadow.outputs.single().exists())
        assertTrue(File(checkNotNull(original.path)).exists())
        assertFalse(fix.controller.busy)
    }
}
