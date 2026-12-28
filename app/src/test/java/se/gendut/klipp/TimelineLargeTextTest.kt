package se.gendut.klipp

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.RenderCache

/** The timeline's fixed rows with the phone's largest text: nothing cut or on top of its neighbour; as ever at 1×. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "en-w320dp-h640dp-xhdpi")
class TimelineLargeTextTest : K75TimelineBase() {
    @get:Rule override val rule = createComposeRule()

    private fun open(scale: Float) {
        st = state(clip(1, V1, 0f, 8f), clip(2, V2, 0f, 8f), clip(3, A1, 0f, 8f)) {
            hasCaptionLane = true
            captions = listOf(UiCaption(1, 0f, 3f, "Caption"))
        }
        rule.setContent {
            val d = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(d.density, scale)) {
                KlippTheme { Box(Modifier.fillMaxSize()) { Timeline(st, Tool.SELECT, Modifier.fillMaxSize()) } }
            }
        }
        settle()
    }

    private val laidOut = SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult)

    private fun text(text: String, inside: String): SemanticsNodeInteraction =
        rule.onNode(hasText(text) and laidOut and hasAnyAncestor(hasTestTag(inside)), useUnmergedTree = true)

    private fun SemanticsNodeInteraction.laid(): TextLayoutResult {
        val got = mutableListOf<TextLayoutResult>()
        val node = fetchSemanticsNode()
        rule.runOnIdle { node.config[SemanticsActions.GetTextLayoutResult].action!!(got) }
        return got.single()
    }

    /**
     * All of the text is seen: one line, with room for it sideways and in height, and nothing around it cuts that room.
     * Measured against the room the text has on the screen, not with hasVisualOverflow: that compares it with the width
     * the text was laid out in, which for a short text in a wide row is the row's.
     */
    private fun assertWhole(what: String, node: SemanticsNodeInteraction) {
        val t = node.laid()
        val p = t.multiParagraph
        val n = node.fetchSemanticsNode()
        val seen = n.boundsInRoot
        val all = "$what: \"${t.layoutInput.text}\" takes ${p.maxIntrinsicWidth} x ${p.height}, laid out in ${p.width}, has ${n.size}, seen $seen, " +
            "line ${t.layoutInput.style.lineHeight}, overflow: width ${t.didOverflowWidth}, height ${t.didOverflowHeight}"
        assertEquals("one line. $all", 1, t.lineCount)
        assertFalse("lines left out. $all", p.didExceedMaxLines)
        assertTrue("cut sideways. $all", p.maxIntrinsicWidth <= n.size.width + 0.5f)
        assertTrue("cut in height. $all", p.height <= n.size.height + 0.5f)
        assertEquals("its room is cut sideways. $all", n.size.width.toFloat(), seen.width, 1f)
        assertEquals("its room is cut in height. $all", n.size.height.toFloat(), seen.height, 1f)
    }

    /** The size the letters really have, in dp. */
    private fun TextLayoutResult.letters() = with(layoutInput.density) { layoutInput.style.fontSize.toDp().value }

    @Test fun atNormalTextSizeEveryRowIsWrittenAsBefore() {
        open(1f)
        val expected = listOf(
            Triple(text("00:00", "timeline"), 10, 24), Triple(text("V1", "trackHeader:V1"), 12, 24),
            Triple(text("V3", "trackHeader:V3"), 9, 24), Triple(text("k1", "clip:1"), 11, 16),
        )
        for ((node, size, line) in expected) {
            val style = node.laid().layoutInput.style
            assertEquals(size.sp, style.fontSize)
            assertEquals(line.sp, style.lineHeight)
        }
        assertEquals("the ruler's times stand where they stood", 3f, topInTimeline(text("00:00", "timeline")), 0.6f)
    }

    @Test fun theRulersTimesAreLargerAndWholeWithLargeText() {
        open(2f)
        val first = text("00:00", "timeline")
        val laid = first.laid()
        assertTrue("larger than at 1×", laid.letters() > 10f)
        assertWhole("the ruler's time", first)
        val top = topInTimeline(first)
        val foot = top + with(rule.density) { laid.getLineBaseline(0).toDp().value }
        assertTrue("the digits end above the small ticks, at $foot dp", foot <= 22f)
        assertTrue("clear of the next time", first.getUnclippedBoundsInRoot().right <= text("00:05", "timeline").getUnclippedBoundsInRoot().left)
    }

    @Test fun trackNamesLeaveTheirButtonsRoomWithLargeText() {
        open(2f)
        for (name in listOf("V1", "V2", "A1")) {
            val node = text(name, "trackHeader:$name")
            assertTrue("$name larger than at 1×", node.laid().letters() > 12f)
            assertWhole(name, node)
            val button = rule.onNodeWithTag("trackToggle:$name", useUnmergedTree = true).getUnclippedBoundsInRoot()
            assertEquals("$name's button is not squeezed", 28f, (button.right - button.left).value, 0.6f)
            assertTrue("$name beside its button", node.getUnclippedBoundsInRoot().right <= button.left)
        }
        val slim = text("V3", "trackHeader:V3")
        assertTrue("an empty track's name too", slim.laid().letters() > 9f)
        assertWhole("an empty track's name", slim)
    }

    /** V1–V6 and A1–A10, all as high as with clips on them (on a screen high enough to show them all). */
    @Test @Config(sdk = [35], qualifiers = "en-w320dp-h1000dp-xhdpi")
    fun everyTracksNameIsWholeBesideItsButtonWithLargeText() {
        val rows = trackRows(MAX_VIDEO_TRACKS, MAX_AUDIO_TRACKS)
        val clips = rows.mapIndexed { i, t -> clip(i + 1L, i, 0f, 8f, kind = if (t.kind == TrackKind.AUDIO) ClipKind.AUDIO else ClipKind.VIDEO) }
        st = state(*clips.toTypedArray()) { setTrackRows(rows) }
        rule.setContent {
            val d = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(d.density, 2f)) {
                KlippTheme { Box(Modifier.fillMaxSize()) { Timeline(st, Tool.SELECT, Modifier.fillMaxSize()) } }
            }
        }
        settle()
        for (t in rows) {
            val node = text(t.name, "trackHeader:${t.name}")
            assertTrue("${t.name} no smaller than at 1×", node.laid().letters() >= 12f)
            assertWhole(t.name, node)
            val button = rule.onNodeWithTag("trackToggle:${t.name}", useUnmergedTree = true).getUnclippedBoundsInRoot()
            assertEquals("${t.name}'s button is not squeezed", 28f, (button.right - button.left).value, 0.1f)
            assertTrue("${t.name} beside its button", node.getUnclippedBoundsInRoot().right <= button.left)
        }
    }

    @Test fun theCaptionLanesNameIsWholeWithLargeText() {
        open(2f)
        val node = rule.onNode(hasText("TXT") and laidOut, useUnmergedTree = true)
        assertTrue(node.laid().letters() > 11f)
        assertWhole("the caption lane's name", node)
        val eye = rule.onNodeWithTag("capToggle", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue(node.getUnclippedBoundsInRoot().right <= eye.left)
    }

    @Test fun clipLabelsStayInsideTheirClipsWithLargeText() {
        open(2f)
        for (id in listOf(1L, 2L, 3L)) {
            val node = text("k$id", "clip:$id")
            assertTrue(node.laid().letters() > 11f)
            assertWhole("label $id", node)
            val clip= rule.onNodeWithTag("clip:$id", useUnmergedTree = true).getUnclippedBoundsInRoot()
            assertTrue("label $id ends inside its clip", node.getUnclippedBoundsInRoot().bottom <= clip.bottom)
        }
    }

    @Test fun theRenderChipsWordIsWholeWithLargeText() {
        val before = RenderCache.states
        try {
            RenderCache.states = listOf(RenderCache.ChunkState(0.0, 1.0, ready = false, heavy = true))
            rule.setContent {
                val d = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(d.density, 2f)) {
                    KlippTheme { Box(Modifier.fillMaxSize()) { RenderChip(Modifier.align(Alignment.TopEnd)) } }
                }
            }
            rule.waitForIdle()
            // (this test's own application: Str keeps one that an earlier test in the same run gave to Str.init, with that test's language)
            val render = RuntimeEnvironment.getApplication().getString(R.string.app_render)
            val node = rule.onNode(hasText(render) and laidOut, useUnmergedTree = true)
            assertTrue(node.laid().letters() > 11f)
            assertWhole("the chip's word", node)
            val chip = rule.onNodeWithTag("renderChip", useUnmergedTree = true).getUnclippedBoundsInRoot()
            val word = node.getUnclippedBoundsInRoot()
            assertTrue("inside the chip", word.top >= chip.top && word.bottom <= chip.bottom && word.right <= chip.right)
        } finally {
            RenderCache.states = before
        }
    }

    private fun topInTimeline(node: SemanticsNodeInteraction) =
        (node.getUnclippedBoundsInRoot().top - lanes.getUnclippedBoundsInRoot().top).value
}
