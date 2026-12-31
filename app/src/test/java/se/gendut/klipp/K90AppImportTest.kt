package se.gendut.klipp

import android.app.Activity
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.core.app.ActivityOptionsCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The files app's answer belongs to the project that was open when the picker started. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", shadows = [ProjectCoverageEngineShadow::class, K75SurfaceViewShadow::class])
class K90AppImportTest {
    @get:Rule(order = 0) val globals = K75AppGlobals()
    @get:Rule(order = 1) val film = ProjectCoverageFixture()
    @get:Rule(order = 2) val rule = createAndroidComposeRule<ComponentActivity>()

    private class Launch(val code: Int, val contract: ActivityResultContract<*, *>)

    private class Phone : ActivityResultRegistryOwner {
        val launches = mutableListOf<Launch>()
        override val activityResultRegistry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                // (permission questions are the system's own)
                if (contract is ActivityResultContracts.RequestPermission || contract is ActivityResultContracts.RequestMultiplePermissions) return
                launches += Launch(requestCode, contract)
            }
        }
    }

    private val phone = Phone()
    private val app by lazy { K75AppRig(rule, { rule.activity }, film) }
    private val sample = Uri.parse("file:///missing/sample.craw")
    private val many = listOf(sample, Uri.parse("file:///missing/b.craw"), Uri.parse("file:///missing/c.craw"))

    private val toaster = Toaster()

    private fun start() {
        film.k75Open("empty") { movie ->
            movie.put("media", org.json.JSONArray())
            movie.k75NoClips("video")
            movie.k75NoClips("audio")
            movie.k75NoCaptions()
        }
        val ui = AppUi()
        rule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides phone) {
                KlippTheme { KlippApp(film.state, ui, film.controller, toaster) }
            }
        }
        app.settle()
        assertEquals("empty", film.controller.currentId)
    }

    /** Presses through to the system's picker and returns what was started. */
    private fun pressFiles(): Launch {
        val before = phone.launches.size
        app.click("add:media")
        app.click("videoPicker:files")
        assertEquals(before + 1, phone.launches.size)
        return phone.launches.last().also { assertTrue(it.contract is ActivityResultContracts.OpenMultipleDocuments) }
    }

    private fun answer(l: Launch, uris: List<Uri>) {
        rule.runOnUiThread { assertTrue(phone.activityResultRegistry.dispatchResult(l.code, uris)) }
        app.settle()
    }

    private fun cancel(l: Launch) {
        rule.runOnUiThread { assertTrue(phone.activityResultRegistry.dispatchResult(l.code, Activity.RESULT_CANCELED, null)) }
        app.settle()
    }

    private fun asked() = rule.onAllNodesWithTag("rawImport:go").fetchSemanticsNodes().isNotEmpty()
    private fun awaitAsked() = rule.waitUntil(5_000) { asked() }

    private fun reopen() {
        val epoch = film.controller.projectEpoch
        film.run { restore() }
        app.settle()
        assertTrue(film.controller.projectEpoch > epoch)
        assertEquals("empty", film.controller.currentId)
    }

    private fun dropped() {
        assertEquals(Str.t(R.string.projectcontroller_import_elsewhere), toaster.message)
        assertFalse(asked())
    }

    @Test fun answerAfterSwitchingProjectsDoesNotStartRawImport() {
        start()
        val pending = pressFiles()
        film.openFilm()
        app.settle()
        assertEquals("film", film.controller.currentId)
        answer(pending, listOf(sample))
        dropped()
    }

    @Test fun theBuiltInPickerClosesOnReopening() {
        start()
        app.click("add:media")
        assertTrue(app.shown("videoPicker"))
        reopen()
        rule.mainClock.advanceTimeBy(1000)
        app.settle()
        assertFalse(app.shown("videoPicker"))
    }

    @Test fun rawAnswerInTheSameProjectAsksWithoutImporting() {
        start()
        val l = pressFiles()
        assertFalse(asked())
        answer(l, listOf(sample))
        awaitAsked()
        rule.onAllNodesWithTag("rawImport:go").assertCountEquals(1)
    }

    @Test fun answerAfterTheProjectWasReopenedIsDropped() {
        start()
        val l = pressFiles()
        reopen()
        assertEquals("empty", film.controller.currentId)
        answer(l, listOf(sample))
        dropped()
    }

    @Test fun aFreshPickAfterReopeningStillAsks() {
        start()
        val stale = pressFiles()
        reopen()
        answer(stale, listOf(sample))
        dropped()
        val fresh = pressFiles()
        answer(fresh, listOf(sample))
        awaitAsked()
    }

    @Test fun theQuestionGoesAwayWhenTheProjectChangesAfterTheAnswer() {
        start()
        answer(pressFiles(), listOf(sample))
        awaitAsked()
        reopen()
        rule.mainClock.advanceTimeBy(500)
        app.settle()
        assertFalse(asked())
    }

    @Test fun aCancelledPickerAsksNothingAndCanBeRestarted() {
        start()
        cancel(pressFiles())
        assertFalse(asked())
        assertFalse(toaster.message == Str.t(R.string.projectcontroller_import_elsewhere))
        answer(pressFiles(), listOf(sample))
        awaitAsked()
    }

    @Test fun severalFilesAskOnce() {
        start()
        answer(pressFiles(), many)
        awaitAsked()
        rule.onAllNodesWithTag("rawImport:go").assertCountEquals(1)
    }

    private fun media() = film.controller.snapshot.media

    private fun awaitMedia(n: Int) {
        rule.waitUntil(10_000) { film.run {}; media().size == n && !film.controller.busy }
        app.settle()
    }

    /** Clips on the first video track, in timeline order. */
    private fun videoClips() = film.seq.video[0].clips.sortedBy { it.start }

    private fun withDesk(addOnImport: Boolean, body: (K75ControllerDesk) -> Unit) {
        val desk = K75ControllerDesk(film)
        val saved = AppPrefs.addOnImport(film.context)
        try {
            AppPrefs.setAddOnImport(film.context, addOnImport)
            start()
            body(desk)
        } finally {
            AppPrefs.setAddOnImport(film.context, saved)
            desk.close()
        }
    }

    @Test fun oneFilePickedIsImportedIntoTheProject() = withDesk(false) { desk ->
        val l = pressFiles()
        answer(l, listOf(desk.own("A.mp4")))
        awaitMedia(1)
        app.await("source:picture")
        assertTrue(Str.p(R.plurals.projectcontroller_clips_imported, 1, 1) in film.messages)
        assertEquals("A.mp4", media().single().name)
        assertEquals("empty", film.controller.currentId)
        assertTrue("nothing on the timeline without add-on-import", videoClips().isEmpty())
    }

    @Test fun severalFilesPickedAreAllInTheMediaSheet() = withDesk(false) { desk ->
        val l = pressFiles()
        answer(l, listOf(desk.own("A.mp4"), desk.own("B.mp4"), desk.own("C.mp4")))
        awaitMedia(3)
        assertEquals(3, media().size)
        assertEquals(3, media().map { it.id }.toSet().size)
        rule.onAllNodesWithTag("mediaSheet").assertCountEquals(1)
    }

    @Test fun addOnImportPutsOneFileOnTheTimeline() = withDesk(true) { desk ->
        val l = pressFiles()
        answer(l, listOf(desk.own("A.mp4")))
        awaitMedia(1)
        val clips = videoClips()
        assertEquals(1, clips.size)
        assertEquals(media().single().id, clips.single().item)
        assertEquals(0.0, clips.single().start, 1e-6)
    }

    @Test fun addOnImportPutsTwoFilesOnTheTimelineInNameOrder() = withDesk(true) { desk ->
        val l = pressFiles()
        answer(l, listOf(desk.own("B2.mp4"), desk.own("a1.mp4")))
        awaitMedia(2)
        val byId = media().associateBy { it.id }
        val clips = videoClips()
        assertEquals(2, clips.size)
        assertEquals("back to back", clips[0].end, clips[1].start, 1e-6)
        // a1 sorts before B2 although B2 was picked first
        assertEquals(listOf("a1.mp4", "B2.mp4"), clips.map { byId.getValue(it.item).name })
    }

    @Test fun aRefusedImportLeavesNothingAndANewTryWorks() = withDesk(false) { desk ->
        val first = pressFiles()
        film.engine.refuse("file.import", "out of handles")
        val before = film.messages.size
        val expected = Str.t(R.string.projectcontroller_import_failed, "out of handles")
        fun messages() = film.messages.drop(before)
        fun details() = "Expected $expected, got ${messages()}, media=${media().size}, busy=${film.controller.busy}"
        answer(first, listOf(desk.own("A.mp4")))
        // The picker and the import finish asynchronously. Only the import's own result counts.
        try {
            rule.waitUntil(10_000) {
                film.run {}
                expected in messages() || media().isNotEmpty()
            }
        } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError(details(), e)
        }
        app.settle()
        assertTrue(details(), expected in messages())
        film.engine.accept()
        assertEquals("nothing half-imported", 0, media().size)

        val second = pressFiles()
        answer(second, listOf(desk.own("A.mp4")))
        awaitMedia(1)
        assertEquals(1, media().size)
    }

    @Test fun anImportArrivingWhileAnotherViewOpensKeepsThatView() = withDesk(false) { desk ->
        val l = pressFiles()
        app.click("add:title")
        answer(l, listOf(desk.own("A.mp4")))
        awaitMedia(1)
        assertEquals("the file is still imported", 1, media().size)
        assertTrue(app.shown("titleSheet"))
        assertFalse(app.shown("source:picture"))
        assertEquals("empty", film.controller.currentId)
    }
}
