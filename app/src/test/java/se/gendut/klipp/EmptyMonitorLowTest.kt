package se.gendut.klipp

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The empty monitor on a small phone on its side (640×320 dp), as reproduced on an AVD: the picture's room is about 52 dp
 * high there, and the import button under "No media yet" was cut in half, with the text at 2× out of reach.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "en-w640dp-h320dp-land-xxhdpi", shadows = [ProjectCoverageEngineShadow::class, K75SurfaceViewShadow::class])
class EmptyMonitorLowTest {
    @get:Rule(order = 0) val fix = ProjectCoverageFixture()
    @get:Rule(order = 1) val players = K75RealPlayers()
    @get:Rule(order = 2) val rule = createComposeRule()

    private var width by mutableStateOf(272.dp)
    private var height by mutableStateOf(LOW)
    private var fontScale by mutableFloatStateOf(1f)
    private var imports = 0

    private fun text(id: Int) = fix.context.getString(id)
    private fun button(id: Int = R.string.realmode_import_video) = rule.onNodeWithText(text(id))

    private fun monitor() {
        val playback = players.program()
        playback.update(fix.controller.snapshot, fix.controller::uriOf, 0.0)
        rule.mainClock.autoAdvance = false
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                KlippTheme {
                    ProgramMonitor(fix.controller, playback, fix.state, modifier = Modifier.size(width, height).testTag("monitor"), onImport = { imports++ })
                }
            }
        }
        rule.k75Step()
    }

    private fun emptyProject() = fix.k75Open("new") { it.put("media", JSONArray()); it.k75NoClips("video"); it.k75NoClips("audio"); it.k75NoCaptions() }

    private fun set(h: Dp, scale: Float) {
        height = h
        fontScale = scale
        rule.k75Step()
    }

    /** The button is whole inside the monitor, its words too. */
    private fun buttonIsWhole(what: String) {
        val room = rule.onNodeWithTag("monitor").getUnclippedBoundsInRoot()
        val b = button().getUnclippedBoundsInRoot()
        assertTrue("$what: $b inside $room", b.top >= room.top - SLACK && b.bottom <= room.bottom + SLACK && b.left >= room.left - SLACK && b.right <= room.right + SLACK)
        assertEquals("$what: its full height", 52f, (b.bottom - b.top).value, 0.5f)
        wordsAreWhole(what)
    }

    /**
     * All of the label is seen: one line, none of it left out, with room for it sideways and in height, and nothing around
     * it cuts that room. Measured against the room the text has on the screen, not with hasVisualOverflow: that compares it
     * with the width the text was laid out in, which for a short label is all the button could have had.
     */
    private fun wordsAreWhole(what: String) {
        val label = rule.onNodeWithText(text(R.string.realmode_import_video), useUnmergedTree = true)
        val n = label.fetchSemanticsNode()
        val out = ArrayList<TextLayoutResult>()
        rule.runOnUiThread { n.config[SemanticsActions.GetTextLayoutResult].action!!(out) }
        val t = out.single()
        val p = t.multiParagraph
        val seen = n.boundsInRoot
        val all = "$what: \"${t.layoutInput.text}\" takes ${p.maxIntrinsicWidth} x ${p.height}, laid out in ${p.width}, has ${n.size}, seen $seen"
        assertEquals("one line. $all", 1, t.lineCount)
        assertFalse("words left out. $all", p.didExceedMaxLines)
        assertTrue("cut sideways. $all", p.maxIntrinsicWidth <= n.size.width + 0.5f)
        assertTrue("cut in height. $all", p.height <= n.size.height + 0.5f)
        assertEquals("its room is cut sideways. $all", n.size.width.toFloat(), seen.width, 1f)
        assertEquals("its room is cut in height. $all", n.size.height.toFloat(), seen.height, 1f)
        val b = button().getUnclippedBoundsInRoot()
        val w = label.getUnclippedBoundsInRoot()
        assertTrue("clear of the round ends, $w in $b. $all", w.left - b.left >= 24.dp - SLACK && b.right - w.right >= 24.dp - SLACK)
        // the letters' size from the line's height: a text that has shrunk still tells the size it was asked for
        val line = p.height / rule.density.density
        if (fontScale == 1f) {
            assertEquals("as ever at 1×. $all", 15.sp, t.layoutInput.style.fontSize)
            assertEquals("as ever at 1×. $all", 24f, line, 0.4f)
        } else assertTrue("larger than at 1×, ${line / 1.3f} dp. $all", line / 1.3f > 15.5f)
    }

    /** The label whole in the AVD's monitor and one 8 dp narrower, low and high, at both text sizes. */
    private fun labelIsWholeInNarrowMonitors(label: String) {
        assertEquals("the test's language", label, text(R.string.realmode_import_video))
        emptyProject()
        monitor()
        for (w in listOf(272.dp, 264.dp)) for (scale in listOf(1f, 2f)) for (h in listOf(LOW, 180.dp)) {
            width = w
            set(h, scale)
            buttonIsWhole("$w x $h, text at $scale")
        }
    }

    @Test fun theEnglishLabelIsWhole() = labelIsWholeInNarrowMonitors("Import video")

    @Test @Config(sdk = [35], qualifiers = "sv-w640dp-h320dp-land-xxhdpi")
    fun theSwedishLabelIsWhole() = labelIsWholeInNarrowMonitors("Importera video")

    private fun messageIsTheButtonsState(message: Int, label: Int = R.string.realmode_import_video) {
        rule.onNodeWithText(text(message)).assertDoesNotExist()
        button(label).assertHasClickAction().assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text(message)))
    }

    @Test fun aLowMonitorGivesItsRoomToTheButton() {
        emptyProject()
        monitor()
        for ((i, scale) in listOf(1f, 2f).withIndex()) {
            set(LOW, scale)
            buttonIsWhole("text at $scale")
            messageIsTheButtonsState(R.string.realmode_no_media)
            button().performClick()
            // (until the button has sprung back to its size: what is seen of its words is measured next)
            rule.k75Step(1000)
            assertEquals("text at $scale: pressed", i + 1, imports)
        }
    }

    /** With room for both the message stands 12 dp over the button, the two centered; also after the monitor was low. */
    @Test fun aMonitorWithRoomShowsBoth() {
        emptyProject()
        monitor()
        for (scale in listOf(1f, 2f)) {
            set(LOW, scale)
            set(180.dp, scale)
            buttonIsWhole("text at $scale")
            val room = rule.onNodeWithTag("monitor").getUnclippedBoundsInRoot()
            val m = rule.onNodeWithText(text(R.string.realmode_no_media)).getUnclippedBoundsInRoot()
            val b = button().getUnclippedBoundsInRoot()
            assertEquals("the gap", 12f, (b.top - m.bottom).value, 0.5f)
            assertEquals("centered", (m.top - room.top).value, (room.bottom - b.bottom).value, 1f)
            button().assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
        }
    }

    /** The message goes exactly when the two no longer fit, not before. */
    @Test fun theMessageStaysAsLongAsBothFit() {
        emptyProject()
        monitor()
        for (scale in listOf(1f, 2f)) {
            set(180.dp, scale)
            val m = rule.onNodeWithText(text(R.string.realmode_no_media)).getUnclippedBoundsInRoot()
            val needed = (button().getUnclippedBoundsInRoot().bottom - m.top)
            set(needed + 1.dp, scale)
            rule.onNodeWithText(text(R.string.realmode_no_media)).assertExists()
            buttonIsWhole("just enough at $scale")
            set(needed - 1.dp, scale)
            messageIsTheButtonsState(R.string.realmode_no_media)
            buttonIsWhole("just too little at $scale")
        }
    }

    @Test fun anEmptyTimelineAndSoundAloneAreSaidToo() {
        fix.k75Open("empty") { it.k75NoClips("video"); it.k75NoClips("audio"); it.k75NoCaptions() }
        monitor()
        messageIsTheButtonsState(R.string.realmode_timeline_empty, R.string.realmode_open_media)
        fix.k75Open("sound") { it.k75NoClips("video"); it.k75NoCaptions() }
        rule.k75Step()
        messageIsTheButtonsState(R.string.realmode_sound_only, R.string.realmode_open_media)
    }

    private companion object {
        /** The monitor's height on the AVD. */
        val LOW = 52.dp
        val SLACK = 0.5.dp
    }
}
