package se.gendut.klipp

import android.net.Uri
import android.os.Looper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ExportAttempts
import se.gendut.klipp.engine.ExportSettings
import se.gendut.klipp.engine.SdEncoder
import se.gendut.klipp.engine.BackgroundWork
import se.gendut.klipp.engine.ExportGuard
import se.gendut.klipp.engine.ExportJobs
import se.gendut.klipp.engine.ExportJobs.Phase
import se.gendut.klipp.engine.ExportService

/** The export job: owned by the service, not the screen; its end follows its file; one at a time; late callbacks ignored. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ExportJobsTest {
    private val c = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val asked = mutableListOf<Long>()
    private lateinit var realStart: (android.content.Context, Long, String) -> Unit
    private val file = Uri.parse("content://media/external/video/media/42")

    @Before fun setUp() {
        Str.init(c)
        realStart = ExportJobs.startService
        ExportJobs.startService = { _, id, _ -> asked += id }
        ExportJobs.watching = true
        ExportGuard.notice = null
    }

    @After fun tearDown() {
        ExportJobs.cancel(ExportJobs.Reason.USER)
        ExportJobs.status?.let { ExportJobs.ack(it.id) }
        ExportJobs.startService = realStart
        ExportJobs.watching = false
        ExportGuard.notice = null
        ExportGuard.end(c)
    }

    private fun startAndRun(name: String, work: se.gendut.klipp.engine.ExportWork, onEnd: () -> Unit = {}): Long {
        assertTrue(ExportJobs.start(c, name, work))
        val id = asked.last()
        assertTrue(ExportJobs.run(c, id, scope, onEnd))
        return id
    }

    @Test fun postedStagesCannotOverwriteTheNextJob() {
        val gate = CompletableDeferred<Unit>()
        val first = startAndRun("First", { _, _ -> gate.await(); Result.success(file) })
        ExportJobs.checking(42)
        ExportJobs.mixing(77)
        gate.complete(Unit)
        ExportJobs.ack(first)
        startAndRun("Next", { _, _ -> awaitCancellation() })
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(Phase.RUNNING, ExportJobs.status?.phase)
        assertNull(ExportJobs.status?.checking)
        assertNull(ExportJobs.status?.mixing)
    }

    @Test fun aJobRunsToSavedAndCleansUp() {
        var ended = false
        val gate = CompletableDeferred<Unit>()
        val id = startAndRun("Klar", { _, p -> p(30); gate.await(); Result.success(file) }) { ended = true }
        assertEquals(Phase.RUNNING, ExportJobs.status?.phase)
        assertEquals(30, ExportJobs.status?.percent)
        assertTrue("background work held while it runs", BackgroundWork.exporting)
        assertEquals("marked while it runs", ExportGuard.Notice("Klar", saved = false), peekMark())
        gate.complete(Unit)
        assertEquals(Phase.SAVED, ExportJobs.status?.phase)
        assertTrue(ended)
        assertFalse(BackgroundWork.exporting)
        assertNull("the mark gone", peekMark())
        ExportJobs.ack(id)
        assertNull(ExportJobs.status)
    }

    /** F68: the sound mixed first is said as such, with its own progress, until the export's own progress comes. */
    @Test fun theSoundMixedFirstIsSaidUntilTheExportsProgress() {
        val gate = CompletableDeferred<Unit>()
        val step = CompletableDeferred<Unit>()
        val id = startAndRun("Mix", { _, p -> ExportJobs.mixing(40); step.await(); p(10); gate.await(); Result.success(file) })
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(40, ExportJobs.status?.mixing)
        step.complete(Unit)
        assertEquals(null, ExportJobs.status?.mixing)
        assertEquals(10, ExportJobs.status?.percent)
        gate.complete(Unit)
        ExportJobs.ack(id)
    }

    /** The prefs mark as the next start would read it – without clearing it for the job (read, then put back). */
    private fun peekMark(): ExportGuard.Notice? {
        val p = c.getSharedPreferences("export_guard", 0)
        val name = p.getString("running", null) ?: return null
        return ExportGuard.Notice(name, saved = p.getBoolean("published", false))
    }

    @Test fun theUsersCancelReachesTheJob() {
        var cancelled = false
        startAndRun("Avbryt", { _, _ -> try { awaitCancellation() } finally { cancelled = true } })
        ExportJobs.cancel(ExportJobs.Reason.USER)
        assertTrue("the work itself was cancelled", cancelled)
        assertEquals(Phase.CANCELLED, ExportJobs.status?.phase)
        assertEquals(ExportJobs.Reason.USER, ExportJobs.status?.reason)
        assertFalse(BackgroundWork.exporting)
        assertNull(peekMark())
    }

    @Test fun aCancelBeforePublishingIsCancelled() {
        startAndRun("Halv", { ctx, _ -> ExportGuard.writing(ctx, file); awaitCancellation() })
        ExportJobs.cancel(ExportJobs.Reason.USER)
        assertEquals(Phase.CANCELLED, ExportJobs.status?.phase)
    }

    @Test fun aCancelAfterPublishingKeepsItSaved() {
        startAndRun("Hel", { ctx, _ -> ExportGuard.writing(ctx, file); ExportGuard.published(ctx); awaitCancellation() })
        ExportJobs.cancel(ExportJobs.Reason.USER)
        assertEquals("a published file is saved, whatever came after", Phase.SAVED, ExportJobs.status?.phase)
    }

    @Test fun aRefusedForegroundStartsNothing() {
        ExportJobs.startService = { _, _, _ -> throw IllegalStateException("refused") }
        var ran = false
        assertFalse(ExportJobs.start(c, "Nekad") { _, _ -> ran = true; Result.success(file) })
        assertEquals(Phase.DENIED, ExportJobs.status?.phase)
        assertFalse(ran)
        assertFalse(BackgroundWork.exporting)
        assertNull("no mark", peekMark())
        // the service that couldn't get into the foreground: nothing to run either
        assertFalse(ExportJobs.run(c, ExportJobs.status!!.id, scope) {})
    }

    @Test fun aRefusalInTheServiceStartsNothing() {
        var ran = false
        assertTrue(ExportJobs.start(c, "Nekad i tjänsten") { _, _ -> ran = true; Result.success(file) })
        val id = asked.last()
        ExportJobs.denied(id, SecurityException("not allowed"))
        assertEquals(Phase.DENIED, ExportJobs.status?.phase)
        assertFalse(ExportJobs.run(c, id, scope) {})
        assertFalse(ran)
        assertNull(peekMark())
    }

    @Test fun oneJobAtATime() {
        startAndRun("Första", { _, _ -> awaitCancellation() })
        val first = ExportJobs.status!!.id
        assertFalse("a double tap or a returning screen starts no second", ExportJobs.start(c, "Andra") { _, _ -> Result.success(file) })
        assertEquals(first, ExportJobs.status?.id)
        assertEquals(1, asked.size)
    }

    @Test fun aLateProgressOfAnEndedJobChangesNothing() {
        val nm = c.getSystemService(android.app.NotificationManager::class.java)
        var oldProgress: ((Int) -> Unit)? = null
        val gate = CompletableDeferred<Unit>()
        val a = startAndRun("A", { _, p -> oldProgress = p; gate.await(); Result.success(file) })
        gate.complete(Unit)
        ExportJobs.ack(a)
        val notesAfterA = Shadows.shadowOf(nm).allNotifications.size
        oldProgress!!(77)
        assertEquals("no notification put back by the ended job", notesAfterA, Shadows.shadowOf(nm).allNotifications.size)
        startAndRun("B", { _, p -> p(10); awaitCancellation() })
        oldProgress!!(99)
        assertEquals("B's progress is B's", 10, ExportJobs.status?.percent)
        assertEquals("B", ExportJobs.status?.name)
    }

    @Test fun anEndNobodyWatchedWaitsAsANotice() {
        ExportJobs.watching = false
        val gate = CompletableDeferred<Unit>()
        startAndRun("I bakgrunden", { _, _ -> gate.await(); Result.success(file) })
        gate.complete(Unit)
        assertNull("nothing for a screen that isn't there", ExportJobs.status)
        assertEquals(ExportGuard.Notice("I bakgrunden", saved = true, place = Str.t(R.string.exportui_place_default), fileUri = file, fileMime = "video/mp4"), ExportGuard.notice)
        assertEquals(Phase.SAVED, ExportJobs.last?.phase)
    }

    @Test fun aFailureNobodyWatchedSaysTheError() {
        ExportJobs.watching = false
        startAndRun("Fel", { _, _ -> Result.failure(IllegalStateException("kodaren sa nej")) })
        assertEquals(ExportGuard.Notice("Fel", saved = false, failure = "kodaren sa nej"), ExportGuard.notice)
    }

    /**
     * A15-F34: an end nobody saw outlives the process – the marks were cleared and the notice held in memory only, so a
     * process gone before the next screen lost the failure. Kept in the preferences, said once at the next start.
     */
    @Test fun anUnseenFailureOutlivesTheProcess() {
        ExportJobs.watching = false
        startAndRun("Fel", { _, _ -> Result.failure(IllegalStateException("kodaren sa nej")) })
        // the process gone: what memory held is lost
        ExportGuard.notice = null
        assertEquals(ExportGuard.Notice("Fel", saved = false, failure = "kodaren sa nej"), ExportGuard.interrupted(c))
        assertNull("said once", ExportGuard.interrupted(c))
        // read on a screen in the same process: not said again at the next start
        startAndRun("Fel igen", { _, _ -> Result.failure(IllegalStateException("igen")) })
        ExportGuard.dismiss(c)
        assertNull(ExportGuard.notice)
        assertNull(ExportGuard.interrupted(c))
    }

    /**
     * A15-F38: the end says where the file went, decided when the job ends from the file's own address – also for a
     * cancel after publishing (no URI back), and whatever place is chosen after.
     */
    @Test fun theEndSaysWhereTheFileWent() {
        val a = "primary:Film/A"
        val doc = android.provider.DocumentsContract.buildDocumentUriUsingTree(Uri.parse("content://com.android.externalstorage.documents/tree/" + Uri.encode(a)), "$a/Hel.mp4")
        startAndRun("Hel", { ctx, _ -> ExportGuard.writing(ctx, doc); ExportGuard.published(ctx); awaitCancellation() })
        ExportJobs.cancel(ExportJobs.Reason.USER)
        assertEquals(Phase.SAVED, ExportJobs.status?.phase)
        assertEquals("Film/A", ExportJobs.status?.place)
        // unseen, then the process gone: the notice keeps the place
        ExportJobs.status?.let { ExportJobs.ack(it.id) }
        ExportJobs.watching = false
        startAndRun("Hel igen", { ctx, _ -> ExportGuard.writing(ctx, doc); ExportGuard.published(ctx); Result.success(doc) })
        ExportGuard.notice = null
        assertEquals("Film/A", ExportGuard.interrupted(c)?.place)
    }

    /** Work that throws instead of returning its failure: a failed export with the error, not a stopped one, no crash. */
    @Test fun aThrownErrorIsAFailureNotACancel() {
        var ended = false
        val id = startAndRun("Kastar", { _, _ -> throw IllegalStateException("muxern sa nej") }) { ended = true }
        val s = ExportJobs.status!!
        assertEquals(id, s.id)
        assertEquals(Phase.FAILED, s.phase)
        assertEquals("muxern sa nej", s.message)
        assertTrue(ended)
        assertFalse(BackgroundWork.exporting)
        assertNull("the mark gone", peekMark())
    }

    @Test fun theServiceOwnsTheJobAndItsTimeLimitStopsIt() {
        ExportJobs.startService = realStart
        var cancelled = false
        assertTrue(ExportJobs.start(c, "Tidsgräns") { _, _ -> try { awaitCancellation() } finally { cancelled = true } })
        val intent = Shadows.shadowOf(c).nextStartedService
        assertEquals(ExportService::class.java.name, intent?.component?.className)
        val controller = Robolectric.buildService(ExportService::class.java, intent).create()
        try {
            val service = controller.get()
            service.onStartCommand(intent, 0, 1)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals("run by the service", Phase.RUNNING, ExportJobs.status?.phase)
            assertTrue(BackgroundWork.exporting)
            service.onTimeout(1, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertTrue("the job itself stopped", cancelled)
            assertEquals(Phase.CANCELLED, ExportJobs.status?.phase)
            assertEquals(ExportJobs.Reason.TIMEOUT, ExportJobs.status?.reason)
            assertTrue(Shadows.shadowOf(service).isStoppedBySelf)
            assertFalse(BackgroundWork.exporting)
            assertNull(peekMark())
        } finally {
            // Robolectric records stopSelf without calling onDestroy, leaving ExportService.current set.
            controller.destroy()
        }
        assertNull(ExportService.current)
    }

    @Test fun theServiceStoppedFromOutsideStopsTheJob() {
        ExportJobs.startService = realStart
        assertTrue(ExportJobs.start(c, "Stoppad") { _, _ -> awaitCancellation() })
        val intent = Shadows.shadowOf(c).nextStartedService
        val controller = Robolectric.buildService(ExportService::class.java, intent).create()
        controller.get().onStartCommand(intent, 0, 1)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        controller.destroy()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(Phase.CANCELLED, ExportJobs.status?.phase)
        assertEquals(ExportJobs.Reason.SERVICE_STOPPED, ExportJobs.status?.reason)
    }

    /** Cancelled before its service began, and the next asked for: the first start's end must not stop the service for the second. */
    @Test fun aCancelledStartDoesNotStopTheServiceForTheNextExport() {
        ExportJobs.startService = realStart
        assertTrue(ExportJobs.start(c, "Första") { _, _ -> awaitCancellation() })
        val first = Shadows.shadowOf(c).nextStartedService
        ExportJobs.cancel(ExportJobs.Reason.USER)
        assertTrue(ExportJobs.start(c, "Andra") { _, _ -> awaitCancellation() })
        val second = Shadows.shadowOf(c).nextStartedService
        val controller = Robolectric.buildService(ExportService::class.java, first).create()
        try {
            controller.get().onStartCommand(first, 0, 1)
            assertEquals("stopped for the first start only", 1, Shadows.shadowOf(controller.get()).stopSelfId)
            controller.get().onStartCommand(second, 0, 2)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals("Andra", ExportJobs.status?.name)
            assertEquals(Phase.RUNNING, ExportJobs.status?.phase)
        } finally {
            controller.destroy()
        }
    }

    /** The ended export's service destroyed late: the next export, waiting for its own service, is not cancelled. */
    @Test fun anEndedServiceDestroyedLateLeavesTheNextExportWaiting() {
        ExportJobs.startService = realStart
        assertTrue(ExportJobs.start(c, "Klar") { _, _ -> Result.success(file) })
        val intent = Shadows.shadowOf(c).nextStartedService
        val controller = Robolectric.buildService(ExportService::class.java, intent).create()
        controller.get().onStartCommand(intent, 0, 1)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(Phase.SAVED, ExportJobs.status?.phase)
        ExportJobs.ack(ExportJobs.status!!.id)
        assertTrue(ExportJobs.start(c, "Nästa") { _, _ -> awaitCancellation() })
        controller.destroy()
        assertEquals("Nästa", ExportJobs.status?.name)
        assertEquals(Phase.STARTING, ExportJobs.status?.phase)
    }

    /** A job that ends at once leaves its service free: a start delivered to the same service runs. */
    @Test fun aServiceWhoseJobEndedAtOnceRunsTheNextStart() {
        ExportJobs.startService = realStart
        assertTrue(ExportJobs.start(c, "Direkt") { _, _ -> Result.success(file) })
        val first = Shadows.shadowOf(c).nextStartedService
        val controller = Robolectric.buildService(ExportService::class.java, first).create()
        try {
            controller.get().onStartCommand(first, 0, 1)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            ExportJobs.ack(ExportJobs.status!!.id)
            assertTrue(ExportJobs.start(c, "Nästa") { _, _ -> awaitCancellation() })
            controller.get().onStartCommand(Shadows.shadowOf(c).nextStartedService, 0, 2)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals("Nästa", ExportJobs.status?.name)
            assertEquals(Phase.RUNNING, ExportJobs.status?.phase)
        } finally {
            controller.destroy()
        }
    }

    /** A full phone while the film is encoded is said in words, not as Media3's "Muxer error" – also in the unseen notice. */
    @Test fun aFullDiskIsSaidInWords() {
        val e = androidx.media3.transformer.ExportException.createForUnexpected(java.io.IOException("write failed: ENOSPC (No space left on device)"))
        val id = startAndRun("Full", { _, _ -> Result.failure(e) })
        assertEquals(Phase.FAILED, ExportJobs.status?.phase)
        assertEquals(Str.t(R.string.projectcontroller_out_of_space), ExportJobs.status?.message)
        ExportJobs.ack(id)
        ExportJobs.watching = false
        startAndRun("Full", { _, _ -> Result.failure(se.gendut.klipp.engine.mix.ContinuousExport.NoRoom(500L shl 20, 100L shl 20)) })
        assertEquals(Str.t(R.string.projectcontroller_out_of_space), ExportGuard.notice?.failure)
    }

    /** The finished film kept in Klipp because the disk was full: that is what is said, not only that it is full. */
    @Test fun aFilmKeptInKlippIsStillSaid() {
        val kept = java.io.IOException(Str.t(R.string.export_video_kept), java.io.IOException("write failed: ENOSPC (No space left on device)"))
        startAndRun("Kvar", { _, _ -> Result.failure(kept) })
        assertEquals(Str.t(R.string.export_video_kept), ExportJobs.status?.message)
    }

    @Test fun theCopyStopsAtACancel() {
        val data = ByteArray(1_000_000) { it.toByte() }
        val out = java.io.ByteArrayOutputStream()
        var reads = 0
        val src = object : java.io.InputStream() {
            val inner = data.inputStream()
            override fun read() = inner.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int { reads++; return inner.read(b, off, len) }
        }
        try {
            se.gendut.klipp.engine.Exporter.copyFile(src, out, data.size.toLong()) { reads >= 3 }
            throw AssertionError("not stopped")
        } catch (_: kotlinx.coroutines.CancellationException) {
        }
        assertTrue(out.size() < data.size)
    }

    @Test fun theAfterPublishingTestPointHoldsOnlyThere() {
        val latch = se.gendut.klipp.engine.ExportLatch
        latch.enabled = true
        try {
            latch.arm(30, "published")
            latch.atCopy(10)   // not this one
            assertEquals("armed", latch.state)
            val t = Thread { latch.atPublished() }.apply { start() }
            var waited = 0
            while (latch.state != "held published" && waited < 5000) { Thread.sleep(10); waited += 10 }
            assertEquals("held published", latch.state)
            latch.release()
            t.join(5000)
            assertEquals("released", latch.state)
        } finally {
            latch.enabled = false
        }
    }

    @Test fun theEncoderFailureTestPointFiresOnceAndOnlyInATestBuild() {
        val tp = se.gendut.klipp.engine.ExportTestPoints
        val latch = se.gendut.klipp.engine.ExportLatch
        assertFalse("off unless the build has TEST_HOOKS", latch.enabled)
        try { tp.failNextEncode(); throw AssertionError("allowed outside the test build") } catch (_: IllegalStateException) {}
        latch.enabled = true
        try {
            tp.failNextEncode()
            assertFalse("not before the encoding is under way", tp.takeFailure(2))
            assertTrue(tp.takeFailure(6))
            assertFalse("once", tp.takeFailure(7))
        } finally {
            latch.enabled = false
        }
    }

    private fun idle() = Shadows.shadowOf(Looper.getMainLooper()).idle()

    private fun stages(film: (Int?) -> Unit) {
        ExportJobs.checking(42)
        ExportJobs.mixing(77)
        film(88)
        idle()
    }

    @Test fun repeatedStagesKeepTheLatestValues() {
        startAndRun("Upprepa", { _, _ -> awaitCancellation() })
        val film = ExportJobs.filmProgress()
        repeat(2) { ExportJobs.checking(42); ExportJobs.mixing(77) }
        idle()
        assertEquals(42, ExportJobs.status?.checking)
        assertEquals(77, ExportJobs.status?.mixing)
        repeat(2) { film(88) }
        assertEquals(88, ExportJobs.status?.film)
        assertNull(ExportJobs.status?.checking)
        assertNull(ExportJobs.status?.mixing)
    }

    @Test fun aDeniedJobsStagesCannotReachTheNext() {
        assertTrue(ExportJobs.start(c, "Nekad") { _, _ -> Result.success(file) })
        ExportJobs.denied(asked.last(), SecurityException("nej"))
        val film = ExportJobs.filmProgress()
        ExportJobs.checking(42)
        ExportJobs.mixing(77)
        startAndRun("Nästa", { _, _ -> awaitCancellation() })
        val next = ExportJobs.status
        film(88)
        idle()
        assertEquals(next, ExportJobs.status)
    }

    @Test fun stagesDuringACancelAndAfterItChangeNothing() {
        val cleanup = CompletableDeferred<Unit>()
        lateinit var progress: (Int) -> Unit
        startAndRun("Stoppas", { _, p ->
            progress = p
            try { awaitCancellation() }
            finally { withContext(NonCancellable) { cleanup.await() } }
        })
        val film = ExportJobs.filmProgress()
        try {
            ExportJobs.cancel(ExportJobs.Reason.USER)
            val stopping = ExportJobs.status
            assertEquals(Phase.RUNNING, stopping?.phase)
            ExportJobs.cancel(ExportJobs.Reason.TIMEOUT)
            progress(90)
            stages(film)
            assertEquals(stopping, ExportJobs.status)
        } finally {
            cleanup.complete(Unit)
        }
        val end = ExportJobs.status
        assertEquals(Phase.CANCELLED, end?.phase)
        assertEquals(ExportJobs.Reason.USER, end?.reason)
        stages(film)
        assertEquals(end, ExportJobs.status)
    }

    @Test fun delayedStagesCannotReviveAnUnwatchedEnd() {
        ExportJobs.watching = false
        val gate = CompletableDeferred<Unit>()
        startAndRun("Osedd", { _, _ -> gate.await(); Result.success(file) })
        val film = ExportJobs.filmProgress()
        ExportJobs.checking(42)
        ExportJobs.mixing(77)
        gate.complete(Unit)
        assertNull(ExportJobs.status)
        val last = ExportJobs.last
        val notice = ExportGuard.notice
        assertEquals(Phase.SAVED, last?.phase)
        assertEquals(file, notice?.fileUri)
        film(88)
        idle()
        assertNull(ExportJobs.status)
        assertEquals(last, ExportJobs.last)
        assertEquals(notice, ExportGuard.notice)
    }

    @Test fun anUnwatchedCancelBeforeServiceStaysCleared() {
        ExportJobs.watching = false
        assertTrue(ExportJobs.start(c, "Tidigt") { _, _ -> Result.success(file) })
        val id = asked.last()
        val film = ExportJobs.filmProgress()
        ExportJobs.checking(42)
        ExportJobs.mixing(77)
        ExportJobs.cancel(ExportJobs.Reason.USER)
        film(88)
        idle()
        assertNull(ExportJobs.status)
        assertEquals(id, ExportJobs.last?.id)
        assertEquals(Phase.CANCELLED, ExportJobs.last?.phase)
        assertFalse(ExportJobs.run(c, id, scope) {})
    }

    @Test fun lateServiceRepliesAndAcknowledgementsDoNotConsumeAnotherStart() {
        val early = ExportJobs.filmProgress()
        ExportJobs.checking(10)
        ExportJobs.mixing(20)
        ExportJobs.ack(0)
        assertTrue(ExportJobs.start(c, "Första") { _, _ -> awaitCancellation() })
        val first = asked.last()
        ExportJobs.cancel(ExportJobs.Reason.USER)
        ExportJobs.denied(first, SecurityException("late"))
        assertEquals(Phase.CANCELLED, ExportJobs.status?.phase)
        assertTrue(ExportJobs.start(c, "Andra") { _, _ -> Result.success(file) })
        val second = asked.last()
        ExportJobs.denied(first, SecurityException("late"))
        ExportJobs.ack(first)
        ExportJobs.ack(second)
        assertEquals(Phase.STARTING, ExportJobs.status?.phase)
        assertEquals(second, ExportJobs.status?.id)
        assertTrue(ExportJobs.run(c, second, scope) {})
        early(88)
        idle()
        assertEquals(Phase.SAVED, ExportJobs.status?.phase)
        assertNull(ExportJobs.status?.film)
        ExportJobs.ack(second)
        assertNull(ExportJobs.status)
    }

    private val main = CoroutineScope(Dispatchers.Main.immediate)

    private fun go(
        work: se.gendut.klipp.engine.ExportWork,
        mime: String? = null,
        s: CoroutineScope = main,
        onEnd: () -> Unit = {},
    ) {
        assertTrue(ExportJobs.start(c, "x", mime, work))
        assertTrue(ExportJobs.run(c, asked.last(), s, onEnd))
    }

    @Test fun cancelledScopeEndsWithoutWork() {
        var ran = false
        var ends = 0
        val dead = CoroutineScope(Dispatchers.Main.immediate + kotlinx.coroutines.Job().apply { cancel() })
        go({ _, _ -> ran = true; Result.success(file) }, s = dead) { ends++ }
        idle()
        assertFalse(ran)
        assertEquals(1, ends)
        assertEquals(Phase.CANCELLED, ExportJobs.status?.phase)
        assertEquals(ExportJobs.Reason.SERVICE_STOPPED, ExportJobs.status?.reason)
        assertFalse(BackgroundWork.exporting)
        assertNull(peekMark())
        go({ _, _ -> Result.success(file) })
        assertEquals(Phase.SAVED, ExportJobs.status?.phase)
    }

    @Test fun cancelBeforeFirstSuspensionIsKept() {
        val gate = CompletableDeferred<Unit>()
        try {
            go({ _, _ ->
                ExportJobs.cancel(ExportJobs.Reason.USER)
                gate.await()
                Result.success(file)
            })
            assertEquals(Phase.CANCELLED, ExportJobs.status?.phase)
            assertEquals(ExportJobs.Reason.USER, ExportJobs.status?.reason)
        } finally {
            gate.complete(Unit)
        }
    }

    @Test fun jobStartedFromOnEndStaysCancellable() {
        val gate = CompletableDeferred<Unit>()
        var started = false
        try {
            go({ _, _ -> Result.success(file) }) {
                started = ExportJobs.start(c, "b") { _, _ -> gate.await(); Result.success(file) } &&
                    ExportJobs.run(c, asked.last(), main) {}
            }
            idle()
            assertTrue(started)
            assertEquals(Phase.RUNNING, ExportJobs.status?.phase)
            ExportJobs.cancel(ExportJobs.Reason.USER)
            idle()
            assertEquals(Phase.CANCELLED, ExportJobs.status?.phase)
        } finally {
            gate.complete(Unit)
            idle()
        }
    }

    @Test fun progressAfterImmediateCancelIsIgnored() {
        var seen: Int? = null
        go({ _, progress ->
            ExportJobs.cancel(ExportJobs.Reason.USER)
            progress(70)
            seen = ExportJobs.status?.percent
            Result.failure(kotlinx.coroutines.CancellationException())
        })
        assertEquals(0, seen)
        assertEquals(Phase.CANCELLED, ExportJobs.status?.phase)
        assertEquals(ExportJobs.Reason.USER, ExportJobs.status?.reason)
    }

    @Test fun aPublishedBackgroundTakeKeepsItsMimeAndAddressEvenAfterCancel() {
        ExportJobs.watching = false
        go({ ctx, _ ->
            ExportGuard.writing(ctx, file)
            ExportGuard.published(ctx)
            awaitCancellation()
        }, mime = "audio/mp4")
        ExportJobs.cancel(ExportJobs.Reason.USER)
        idle()
        assertNull(ExportJobs.status)
        assertEquals(true, ExportGuard.notice?.saved)
        assertEquals("audio/mp4", ExportGuard.notice?.fileMime)
        assertEquals(file, ExportGuard.notice?.fileUri)
    }

    @Test fun repeatedProgressEndsMixEvenWhenVideoPercentHasNotMoved() {
        lateinit var send: (Int) -> Unit
        go({ _, p -> send = p; p(22); awaitCancellation() })
        ExportJobs.mixing(76)
        idle()
        assertEquals(76, ExportJobs.status?.mixing)
        send(22)
        assertNull(ExportJobs.status?.mixing)
        val advanced = ExportJobs.status
        send(22)
        assertTrue(advanced === ExportJobs.status)
        ExportJobs.cancel(ExportJobs.Reason.USER)
        idle()
        val ended = ExportJobs.status
        send(98)
        assertTrue(ended === ExportJobs.status)
    }

    @Test fun thrownErrorWithCauseFailsOnce() {
        var ends = 0
        go({ _, _ -> throw IllegalStateException("outer", java.io.IOException("inner")) }) { ends++ }
        assertEquals(Phase.FAILED, ExportJobs.status?.phase)
        assertTrue(ExportJobs.status?.message != null)
        assertEquals(1, ends)
    }

    private val type = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING

    private fun serve(name: String, work: se.gendut.klipp.engine.ExportWork): org.robolectric.android.controller.ServiceController<ExportService> {
        ExportJobs.startService = realStart
        assertTrue(ExportJobs.start(c, name, work))
        val i = Shadows.shadowOf(c).nextStartedService
        return Robolectric.buildService(ExportService::class.java, i).create()
            .also { it.get().onStartCommand(i, 0, 1); idle() }
    }

    @Test fun lateTimeoutsLeaveTheWaitingExport() {
        val a = serve("A") { _, _ -> Result.success(file) }
        try {
            ExportJobs.ack(ExportJobs.status!!.id)
            assertTrue(ExportJobs.start(c, "B") { _, _ -> awaitCancellation() })
            repeat(2) { a.get().onTimeout(1, type); idle() }
            assertEquals("B", ExportJobs.status?.name)
            assertEquals(Phase.STARTING, ExportJobs.status?.phase)
        } finally { a.destroy() }
    }

    @Test fun onlyTheActiveServiceActsOnTimeout() {
        val a = serve("A") { _, _ -> Result.success(file) }
        ExportJobs.ack(ExportJobs.status!!.id)
        val b = serve("B") { _, _ -> awaitCancellation() }
        try {
            repeat(2) { a.get().onTimeout(1, type); idle() }
            assertEquals(Phase.RUNNING, ExportJobs.status?.phase)
            b.get().onTimeout(99, type); idle()
            assertEquals(Phase.CANCELLED, ExportJobs.status?.phase)
            assertEquals(ExportJobs.Reason.TIMEOUT, ExportJobs.status?.reason)
        } finally { a.destroy(); b.destroy() }
    }

    @Test fun timeoutWaitsForCleanupBeforeTheNextExportCanRun() {
        val gate = CompletableDeferred<Unit>()
        val s = serve("A") { _, _ ->
            try { awaitCancellation() }
            finally { withContext(NonCancellable) { gate.await() } }
        }
        try {
            s.get().onTimeout(1, type); idle()
            assertFalse(ExportJobs.start(c, "early") { _, _ -> awaitCancellation() })
            gate.complete(Unit); idle()
            assertEquals(Phase.CANCELLED, ExportJobs.status?.phase)
            ExportJobs.ack(ExportJobs.status!!.id)
            assertTrue(ExportJobs.start(c, "B") { _, _ -> awaitCancellation() })
            s.get().onStartCommand(Shadows.shadowOf(c).nextStartedService, 0, 2); idle()
            assertEquals(Phase.RUNNING, ExportJobs.status?.phase)
            s.get().onTimeout(2, type); idle()
            assertEquals(Phase.CANCELLED, ExportJobs.status?.phase)
        } finally { gate.complete(Unit); s.destroy() }
    }

    @Test fun timeoutHookCancelsOnlyTheRunningExport() {
        val latch = se.gendut.klipp.engine.ExportLatch
        val old = latch.enabled
        val service = serve("Timeout") { _, _ -> awaitCancellation() }
        try {
            assertEquals(Phase.RUNNING, ExportJobs.status?.phase)
            latch.enabled = true
            se.gendut.klipp.engine.ExportTestPoints.timeout()
            idle()
            assertEquals(Phase.CANCELLED, ExportJobs.status?.phase)
            assertEquals(ExportJobs.Reason.TIMEOUT, ExportJobs.status?.reason)
        } finally {
            latch.enabled = old
            service.destroy()
        }
    }

    @Test fun noRetryOnFullDiskEvenWhenTheEncoderWrapsTheCause() {
        val error = K75ExportingEncoder.codecError(androidx.media3.transformer.ExportException.ERROR_CODE_ENCODING_FAILED,
            IllegalStateException("muxer", java.io.IOException("write failed: ENOSPC")))
        assertTrue(ExportAttempts.videoFailed(error))
        assertFalse(SdEncoder.retryOrdinary(error))
        var attempts = 0
        val result = kotlinx.coroutines.runBlocking {
            ExportAttempts.run(ExportSettings(), tenBit = true, anyHdr = true) {
                attempts++
                Result.failure<Uri>(error)
            }
        }
        assertEquals(1, attempts)
        assertFalse(result.eightBit)
        assertFalse(result.usedAlternateTone)
        assertEquals(error, result.result.exceptionOrNull())
        go({ _, _ -> Result.failure(error) })
        assertEquals(Phase.FAILED, ExportJobs.status?.phase)
        assertEquals(Str.t(R.string.projectcontroller_out_of_space), ExportJobs.status?.message)
        assertFalse(ExportAttempts.videoFailed(K75ExportingEncoder.readError()))
    }

    @Test fun failureWithNoMessageCannotReuseThePreviousFailure() {
        ExportJobs.watching = false
        go({ _, _ -> Result.failure(java.io.IOException("previous")) })
        assertEquals("previous", ExportGuard.notice?.failure)
        go({ _, _ -> Result.failure(java.io.IOException()) })
        assertEquals(Phase.FAILED, ExportJobs.last?.phase)
        assertEquals(asked.last(), ExportJobs.last?.id)
        assertEquals("", ExportGuard.notice?.failure)
        assertEquals(ExportGuard.Notice("x", false, failure = ""), ExportGuard.interrupted(c))
        assertEquals("", ExportAttempts.failureText(null))
    }

    @Test fun returnedCancellationWithoutAnExplicitReasonIsAServiceStop() {
        go({ _, _ -> Result.failure(kotlinx.coroutines.CancellationException("service stopped")) })
        assertEquals(Phase.CANCELLED, ExportJobs.status?.phase)
        assertEquals(ExportJobs.Reason.SERVICE_STOPPED, ExportJobs.status?.reason)
        assertNull(ExportJobs.status?.uri)
        assertFalse(BackgroundWork.exporting)
    }

    @Test fun lateErrorAfterPublicationKeepsTheActualMovieAddressAndDetail() {
        val address = Uri.parse("content://media/external/video/media/712")
        val owner = se.gendut.klipp.engine.Exporter::class.java
        val old = se.gendut.klipp.engine.Exporter.lastResult
        ExportJobs.watching = false
        try {
            org.robolectric.util.ReflectionHelpers.setStaticField(owner, "lastResult", "published on card")
            go({ ctx, _ ->
                ExportGuard.writing(ctx, address)
                ExportGuard.published(ctx)
                Result.failure(java.io.IOException("late failure"))
            })
            assertEquals(Phase.SAVED, ExportJobs.last?.phase)
            assertEquals(asked.last(), ExportJobs.last?.id)
            assertEquals(address, ExportJobs.last?.uri)
            assertNull(ExportJobs.status)
            val notice = ExportGuard.interrupted(c)
            assertEquals(true, notice?.saved)
            assertEquals(address, notice?.fileUri)
            assertEquals("video/mp4", notice?.fileMime)
            assertEquals("published on card", notice?.detail)
            assertNull(notice?.failure)
        } finally {
            org.robolectric.util.ReflectionHelpers.setStaticField(owner, "lastResult", old)
        }
    }
}
