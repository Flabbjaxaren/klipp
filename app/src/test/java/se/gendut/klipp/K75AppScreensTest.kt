package se.gendut.klipp

import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.ExportGuard
import se.gendut.klipp.engine.ExportJobs
import se.gendut.klipp.engine.ExportWork
import se.gendut.klipp.engine.RenderCache

/** The app's screen without a project: refusals, how an export's end is told, full screen, the grips and the small parts. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class K75AppScreensTest {
    @get:Rule(order = 0) val globals = K75AppGlobals()
    @get:Rule(order = 1) val rule = createAndroidComposeRule<ComponentActivity>()

    private val ctx get() = RuntimeEnvironment.getApplication()
    private val state = EditorState()
    private val app by lazy { K75AppRig(rule, { rule.activity }) }
    private val file = Uri.parse("content://media/external/video/media/42")

    /** An export that ends as [work] does while the screen watches. */
    private fun export(sound: String? = null, then: () -> Unit = {}, work: ExportWork) {
        rule.runOnUiThread {
            assertTrue(ExportJobs.start(ctx, "Sommar", sound, work))
            assertTrue(ExportJobs.run(ctx, globals.asked.last(), CoroutineScope(Dispatchers.Unconfined)) {})
            then()
        }
        app.settle()
    }

    // ---------------------------------------------------------------- without a project

    @Test fun whatNeedsAProjectSaysSo() {
        app.show(state)
        app.click("projects:open")
        assertEquals(Str.t(R.string.app_prototype_mode), app.said.last())
        assertFalse(app.shown("projects"))
        app.click("export")
        assertEquals(Str.t(R.string.app_export_needs_clips), app.said.last())
        assertFalse(app.shown("exportDialog"))
        for (what in listOf(AddAction.SOUND, AddAction.VOICE, AddAction.TITLE, AddAction.CAPTIONS, AddAction.FILTER, AddAction.FORMAT)) {
            val had = app.said.size
            app.click("export")
            rule.runOnUiThread { state.onAddAction!!(what) }
            app.settle()
            assertEquals("$what", Str.t(R.string.app_prototype_mode), app.said.last())
            assertTrue(app.said.size > had)
        }
        val clips = state.clips.size
        rule.runOnUiThread { state.onAddAction!!(AddAction.MEDIA) }
        app.settle()
        assertTrue("the prototype adds a clip of its own", state.clips.size > clips)
    }

    // ---------------------------------------------------------------- how an export ended

    @Test fun aSavedFilmCanBeOpenedAndShared() {
        app.show(state)
        export { _, _ -> Result.success(file) }
        assertNull(ExportJobs.status)
        assertTrue(app.shown("exportSavedLate"))
        app.click("exp:shareFile")
        val sent = generateSequence { Shadows.shadowOf(rule.activity).nextStartedActivity }.first { it.action == Intent.ACTION_CHOOSER }
        @Suppress("DEPRECATION") val inner = sent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(Intent.ACTION_SEND, inner.action)
        assertEquals(ExportGuard.FILM_MIME, inner.type)
        @Suppress("DEPRECATION") assertEquals(file, inner.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
        app.click("exp:openFile")
        val opened = generateSequence { Shadows.shadowOf(rule.activity).nextStartedActivity }.first { it.action == Intent.ACTION_CHOOSER }
        @Suppress("DEPRECATION") val view = opened.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(Intent.ACTION_VIEW, view.action)
        assertEquals(file, view.data)
        app.click("exportSavedLateOk")
        assertNull(ExportGuard.notice)
        assertFalse(app.shown("exportSavedLate"))
    }

    @Test fun simpleModeSaysTheFilmIsSavedInPassing() {
        AppPrefs.setExperimental(ctx, true)
        AppPrefs.setSimpleMode(ctx, true)
        app.show(state)
        assertTrue(state.simple)
        val had = app.said.size
        export { _, _ -> Result.success(file) }
        assertFalse(app.shown("exportSavedLate"))
        assertEquals(had + 1, app.said.size)
        assertNull(ExportJobs.status)
        // a sound file has its Open and Share there too
        export("audio/wav") { _, _ -> Result.success(file) }
        assertTrue(app.shown("exportSavedLate"))
        assertEquals("audio/wav", ExportGuard.notice?.fileMime)
    }

    @Test fun aFailedExportSaysWhy() {
        app.show(state)
        export { _, _ -> Result.failure(java.io.IOException("disk full\nat some.Place")) }
        assertEquals(Str.t(R.string.app_export_failed, "disk full"), app.said.last())
        assertNull(ExportJobs.status)
        assertNull(ExportGuard.notice)
    }

    @Test fun aStoppedExportSaysWhoStoppedIt() {
        app.show(state)
        export(then = { ExportJobs.cancel(ExportJobs.Reason.TIMEOUT) }) { _, _ -> awaitCancellation() }
        assertEquals(Str.t(R.string.app_export_time_limit), app.said.last())
        export(then = { ExportJobs.cancel(ExportJobs.Reason.USER) }) { _, _ -> awaitCancellation() }
        assertEquals(Str.t(R.string.app_export_cancelled), app.said.last())
        assertNull(ExportJobs.status)
    }

    @Test fun anExportThatEndedUnseenIsToldAtTheNextLook() {
        ExportGuard.keep(ctx, ExportGuard.Notice("Sommar", saved = false))
        app.show(state)
        assertTrue(app.shown("exportInterrupted"))
        rule.onNodeWithText(Str.t(R.string.app_export_interrupted, "Sommar")).assertExists()
        assertFalse("no file to open", app.shown("exp:openFile"))
        app.click("exportInterruptedOk")
        assertNull(ExportGuard.notice)
        rule.runOnUiThread { ExportGuard.keep(ctx, ExportGuard.Notice("Sommar", saved = false, failure = "disk full")) }
        app.settle()
        rule.onNodeWithText(Str.t(R.string.app_export_failed, "disk full")).assertExists()
        app.click("exportFailedLateOk")
        assertFalse(app.shown("exportFailedLate"))
    }

    // ---------------------------------------------------------------- full screen and the grips

    @Test fun fullScreenPlaysToTheEndAndBackLeavesIt() {
        app.show(state)
        rule.onNodeWithTag("monitorArea").performTouchInput { click(center); advanceEventTime(80); click(center) }
        app.settle()
        assertTrue(app.shown("fullViewer"))
        assertFalse(app.shown("timeline"))
        rule.runOnUiThread { state.playhead = state.projectEnd - 0.2f }
        rule.onNodeWithTag("fullViewer").performTouchInput { click(center) }
        rule.mainClock.advanceTimeBy(1500)
        app.settle()
        assertFalse("stopped at the end", state.playing)
        assertEquals(state.projectEnd, state.playhead, 1e-3f)
        app.back()
        assertFalse(app.shown("fullViewer"))
        assertTrue(app.shown("timeline"))
        assertFalse(rule.activity.isFinishing)
    }

    @Test @Config(qualifiers = "w891dp-h411dp-land-xxhdpi") fun theSplitIsKeptAndADoubleTapResetsIt() {
        app.show(state)
        rule.onNodeWithTag("splitHandle").performTouchInput { swipe(center, center.copy(x = center.x + 200f), 400) }
        app.settle()
        val set = AppPrefs.landscapeSplit(ctx)
        assertTrue("wider: $set", set > AppPrefs.LANDSCAPE_SPLIT)
        rule.onNodeWithTag("splitHandle").performTouchInput { doubleClick() }
        app.settle()
        assertEquals(AppPrefs.LANDSCAPE_SPLIT, AppPrefs.landscapeSplit(ctx), 0f)
    }

    @Test fun theColorPageKeepsAMonitorHeightOfItsOwn() {
        app.show(state)
        app.click("modeTab:1")
        rule.mainClock.advanceTimeBy(1000)
        app.settle()
        val key = monitorKey(null, 16f / 9f)
        rule.onNodeWithTag("monitorHandle").performTouchInput { swipe(center, center.copy(y = center.y - 150f), 400) }
        app.settle()
        assertTrue(AppPrefs.monitorHeightFor(ctx, "color_$key") > 0f)
        assertEquals("the other pages keep theirs", 0f, AppPrefs.monitorHeightFor(ctx, key), 0f)
        rule.onNodeWithTag("monitorHandle").performTouchInput { doubleClick() }
        app.settle()
        assertEquals(0f, AppPrefs.monitorHeightFor(ctx, "color_$key"), 0f)
    }

    // ---------------------------------------------------------------- the small parts

    @Test fun theRenderChipAsksForTheSelectionOrAllAndStops() {
        var selection by mutableStateOf<ClosedFloatingPointRange<Double>?>(1.0..2.0)
        val states = RenderCache.states
        try {
            RenderCache.states = emptyList()
            rule.setContent { KlippTheme { RenderChip(Modifier, selection) } }
            app.settle()
            assertFalse("nothing heavy, no chip", app.shown("renderChip"))
            rule.runOnUiThread { RenderCache.states = listOf(RenderCache.ChunkState(0.0, 1.5, ready = false, heavy = true), RenderCache.ChunkState(1.5, 9.0, ready = true, heavy = true)) }
            app.settle()
            rule.onNodeWithTag("renderChip").assertTextEquals(Str.t(R.string.app_render_selection))
            app.click("renderChip")
            assertTrue(RenderCache.renderAll)
            assertEquals(1.0..2.0, RenderCache.renderRange)
            rule.onNodeWithTag("renderChip").assertTextEquals(Str.t(R.string.app_waiting))
            app.click("renderChip")
            assertFalse(RenderCache.renderAll)
            assertTrue(RenderCache.halted)
            // a selection where all is rendered: the chip is for the rest
            rule.runOnUiThread { selection = 3.0..4.0 }
            app.settle()
            rule.onNodeWithTag("renderChip").assertTextEquals(Str.t(R.string.app_render))
            app.click("renderChip")
            assertNull(RenderCache.renderRange)
            assertTrue(RenderCache.renderAll)
            assertFalse(RenderCache.halted)
        } finally {
            RenderCache.states = states
        }
    }

    @Test fun aLabelIsPickedOrTakenAway() {
        var label by mutableStateOf<ClipLabel?>(null)
        rule.setContent { KlippTheme { Row { LabelPicker(label) { label = it } } } }
        app.settle()
        app.click("label:RED")
        assertEquals(ClipLabel.RED, label)
        app.click("label:none")
        assertNull(label)
    }

    @Test fun aMessageShowsInTheTopWindowOnly() {
        val toaster = Toaster()
        var sheet by mutableStateOf(true)
        rule.setContent {
            KlippTheme {
                androidx.compose.foundation.layout.Column {
                    MessageHost(toaster = toaster, layer = 0)
                    if (sheet) MessageHost(inline = true, toaster = toaster)
                }
            }
        }
        app.settle()
        rule.runOnUiThread { toaster.show("Refused") }
        app.settle()
        rule.onNodeWithTag("message").assertTextContains("Refused")
        val key = toaster.key
        rule.runOnUiThread { toaster.show("Refused") }
        assertEquals("the same text while it shows is one message", key, toaster.key)
        // the sheet closes: its message is not shown late in the editor
        rule.runOnUiThread { sheet = false }
        app.settle()
        assertFalse(app.shown("message"))
        rule.runOnUiThread { toaster.show("Saved") }
        app.settle()
        rule.onNodeWithTag("message").assertTextContains("Saved")
    }

    @Test fun aLongMessageStaysLongerButNotForEver() {
        assertEquals(1600L, Toaster.duration(null))
        assertEquals(2000L, Toaster.duration("ten chars!"))
        assertEquals(5000L, Toaster.duration("x".repeat(500)))
    }
}
