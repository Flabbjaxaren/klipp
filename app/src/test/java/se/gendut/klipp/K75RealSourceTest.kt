package se.gendut.klipp

import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.MediaInfo
import se.gendut.klipp.engine.SourcePlayback

/** The source monitor's marks, edits and transport, and the small pieces beside it (thumbnails, buttons, export). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class K75RealSourceTest {
    @get:Rule(order = 1) val players = K75RealPlayers()
    @get:Rule(order = 2) val rule = createComposeRule()

    private val movie = MediaInfo(1, "beach.mp4", null, 10.0, true, true, 1280, 720, 25.0, null, null)
    private val marks = ArrayList<Pair<Double?, Double?>>()
    private val log = ArrayList<String>()
    private lateinit var source: SourcePlayback

    private fun text(id: Int) = RuntimeEnvironment.getApplication().getString(id)

    private fun panel(m: MediaInfo = movie, magnetic: Boolean = false, marksOk: Boolean = true) {
        accepts = marksOk
        source = players.source()
        val connect: ((() -> Unit) -> Unit)? = if (magnetic) { done -> log += "connect"; done() } else null
        val replace: ((() -> Unit) -> Unit)? = if (magnetic) { done -> log += "replace"; done() } else null
        rule.setContent {
            KlippTheme {
                Column(Modifier.fillMaxSize()) {
                    SourcePanel(m, Uri.parse("file:///k75real-none"), source, EditorState(),
                        setMarks = { a, b -> marks += a to b; log += "marks"; accepts },
                        edit = { overwrite, done -> log += if (overwrite) "overwrite" else "insert"; done() },
                        onClose = { log += "close" }, connect = connect, replace = replace, onFullscreen = { log += "fullscreen" })
                }
            }
        }
        rule.waitForIdle()
    }

    private fun press(id: Int, times: Int = 1) = repeat(times) {
        rule.onNodeWithContentDescription(text(id)).performClick()
        rule.waitForIdle()
    }

    private fun lastMarks(a: Double?, b: Double?) {
        val (x, y) = marks.last()
        if (a == null) assertNull("in", x) else assertEquals("in", a, x!!, 1e-3)
        if (b == null) assertNull("out", y) else assertEquals("out", b, y!!, 1e-3)
    }

    // ---------------------------------------------------------------- marks and transport

    @Test fun frameStepsPlaceTheMarksAndACrossedMarkGoes() {
        panel()
        press(R.string.realmode_next_frame)
        press(R.string.realmode_mark_in)
        lastMarks(0.04, null)
        press(R.string.realmode_next_frame)
        press(R.string.realmode_mark_out)
        lastMarks(0.04, 0.08)
        press(R.string.realmode_next_frame)
        press(R.string.realmode_mark_in)
        lastMarks(0.12, null)
        press(R.string.realmode_previous_frame, times = 2)
        press(R.string.realmode_mark_out)
        lastMarks(null, 0.04)
    }

    @Test fun aStepBackStopsAtTheFilesStart() {
        panel()
        press(R.string.realmode_next_frame)
        press(R.string.realmode_previous_frame, times = 3)
        press(R.string.realmode_mark_in)
        lastMarks(0.0, null)
        assertEquals(0.0, source.positionSec, 0.0)
    }

    @Test fun playAndPauseReachThePlayerAndAStepStopsIt() {
        panel()
        // (the playing position is read every frame: the clock is stepped by hand)
        rule.mainClock.autoAdvance = false
        fun tap(id: Int) { rule.onNodeWithContentDescription(text(id)).performClick(); rule.k75Step() }
        assertFalse(source.player.playWhenReady)
        tap(R.string.realmode_play)
        assertTrue(source.player.playWhenReady)
        tap(R.string.realmode_pause)
        assertFalse(source.player.playWhenReady)
        tap(R.string.realmode_play)
        tap(R.string.realmode_next_frame)
        assertFalse(source.player.playWhenReady)
        rule.onNodeWithContentDescription(text(R.string.realmode_play)).assertExists()
    }

    // ---------------------------------------------------------------- edits

    @Test fun insertSavesTheMarksFirstAndClosesAfter() {
        panel()
        rule.onNodeWithText(text(R.string.realmode_insert)).performClick()
        rule.waitForIdle()
        assertEquals(listOf("marks", "insert", "close"), log)
    }

    @Test fun overwriteIsItsOwnEdit() {
        panel()
        rule.onNodeWithText(text(R.string.realmode_overwrite)).performClick()
        rule.waitForIdle()
        assertEquals(listOf("marks", "overwrite", "close"), log)
        rule.onNodeWithTag("source:connect").assertDoesNotExist()
        rule.onNodeWithTag("source:replace").assertDoesNotExist()
    }

    @Test fun theMagneticTimelineConnectsAndReplaces() {
        panel(magnetic = true)
        rule.onNodeWithTag("source:target").assertDoesNotExist()
        rule.onNodeWithTag("source:connect").performClick()
        rule.waitForIdle()
        assertEquals(listOf("marks", "connect", "close"), log)
        log.clear()
        rule.onNodeWithTag("source:replace").performClick()
        rule.waitForIdle()
        assertEquals(listOf("marks", "replace", "close"), log)
    }

    @Test fun aDoubleTapOnAVideoOpensFullScreen() {
        panel()
        rule.onNodeWithTag("source:picture").performTouchInput { doubleClick() }
        rule.waitForIdle()
        assertEquals(listOf("fullscreen"), log)
    }

    @Test fun aPictureHasNoTimeButCanBeInserted() {
        panel(movie.copy(name = "logo.png", hasAudio = false, kind = "still"))
        rule.onNodeWithTag("scrub").assertDoesNotExist()
        rule.onNodeWithContentDescription(text(R.string.realmode_play)).assertDoesNotExist()
        assertNull("no player for it", source.currentItem)
        rule.onNodeWithTag("source:picture").performTouchInput { doubleClick() }
        rule.waitForIdle()
        assertTrue("no full screen: $log", log.isEmpty())
        rule.onNodeWithText(text(R.string.realmode_insert)).performClick()
        rule.waitForIdle()
        assertEquals(listOf("marks", "insert", "close"), log)
    }

    // ---------------------------------------------------------------- beside it

    @Test fun aThumbnailIsAskedForItsFileAndNotWithoutOne() {
        val asked = ArrayList<Pair<Uri, Double>>()
        val a = Uri.parse("file:///k75real/a.mp4")
        val b = Uri.parse("file:///k75real/b.mp4")
        var uri by mutableStateOf<Uri?>(null)
        val before = Thumbs.testSource
        try {
            Thumbs.testSource = { u, at -> asked += u to at; ImageBitmap(4, 4) }
            rule.setContent { Thumb(uri, Modifier.size(40.dp)) }
            rule.waitForIdle()
            assertTrue(asked.isEmpty())
            uri = a
            rule.waitForIdle()
            uri = b
            rule.waitForIdle()
            assertEquals(listOf(a to 1.0, b to 1.0), asked)
        } finally {
            Thumbs.testSource = before
        }
    }

    @Test fun aButtonThatIsOffTakesNoTap() {
        var on by mutableStateOf(false)
        var taps = 0
        rule.setContent { KlippTheme { BigButton("Go", { taps++ }, color = K.Primary, enabled = on) } }
        rule.onNodeWithText("Go").performClick()
        rule.waitForIdle()
        assertEquals(0, taps)
        on = true
        rule.waitForIdle()
        rule.onNodeWithText("Go").performClick()
        rule.waitForIdle()
        assertEquals(1, taps)
    }

    @Test fun theExportSaysWhatItDoesAndCanBeStopped() {
        // (the progress line's wave moves for ever)
        rule.mainClock.autoAdvance = false
        var progress by mutableStateOf<Int?>(null)
        var checking by mutableStateOf<Int?>(12)
        var stopped = 0
        rule.setContent { KlippTheme { ExportOverlay(progress, checking = checking) { stopped++ } } }
        rule.k75Step()
        rule.onNodeWithTag("exportCancel").assertDoesNotExist()
        progress = 30
        rule.k75Step(500)
        val line = rule.onNodeWithTag("exportProgress", useUnmergedTree = true)
        line.assertTextEquals(RuntimeEnvironment.getApplication().getString(R.string.realmode_export_checking, 12))
        checking = null
        rule.k75Step(500)
        line.assertTextEquals("30 %")
        rule.onNodeWithTag("exportCancel").performClick()
        rule.k75Step()
        assertEquals(1, stopped)
    }

    private var accepts = true

    private fun refusedThenRetried(magnetic: Boolean, edit: String, node: () -> androidx.compose.ui.test.SemanticsNodeInteraction) {
        panel(magnetic = magnetic, marksOk = false)
        node().performClick(); rule.waitForIdle()
        assertEquals(listOf("marks"), log)          // no edit, no close
        assertEquals(1, marks.size)
        node().assertExists()                       // panel still open
        accepts = true; log.clear()
        node().performClick(); rule.waitForIdle()
        assertEquals(listOf("marks", edit, "close"), log)
    }

    @Test fun refusedMarksStopInsert() =
        refusedThenRetried(false, "insert") { rule.onNodeWithText(text(R.string.realmode_insert)) }
    @Test fun refusedMarksStopOverwrite() =
        refusedThenRetried(false, "overwrite") { rule.onNodeWithText(text(R.string.realmode_overwrite)) }
    @Test fun refusedMarksStopConnect() =
        refusedThenRetried(true, "connect") { rule.onNodeWithTag("source:connect") }
    @Test fun refusedMarksStopReplace() =
        refusedThenRetried(true, "replace") { rule.onNodeWithTag("source:replace") }
}
