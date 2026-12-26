package se.gendut.klipp

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The caption lane's gestures: split, swap and open – what each does, and that one taken back does nothing. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class CaptionGesturesTest {
    @get:Rule val rule = createComposeRule()

    private val fps = projectFps
    @Before fun rate() { projectFps = 25.0 }
    @After fun rateBack() { projectFps = fps }

    private val a = UiCaption(1, 2f, 6f, "Nu ska jag gå", 7)
    private val b = UiCaption(2, 7f, 11f, "Vi ses", 7)

    // ------------------------------------------------------------------ pure steps

    @Test fun theWordsAreDividedWhereTheyAreSpoken() {
        // without word times: the word gap nearest the same share of the text
        assertEquals("aa bb" to "cc dd", captionSplitText("aa bb cc dd", 0.0, 4.0, 2.0))
        // with them: what has begun by the cut stays – here three of the words are said early
        assertEquals("aa bb cc" to "dd", captionSplitText("aa bb cc dd", 0.0, 4.0, 2.0, listOf(0.1, 0.4, 0.8, 3.0)))
        // a word that starts right at the cut belongs to the second part
        assertEquals("aa bb" to "cc dd", captionSplitText("aa bb cc dd", 0.0, 4.0, 2.0, listOf(0.0, 1.0, 2.0, 3.0)))
        // word times that don't belong to the text are not used
        assertEquals("aa bb" to "cc dd", captionSplitText("aa bb cc dd", 0.0, 4.0, 2.0, listOf(3.0)))
    }

    @Test fun noPartOfASplitIsLeftWithoutText() {
        assertEquals("aa" to "bb cc", captionSplitText("aa bb cc", 0.0, 4.0, 0.04))
        assertEquals("aa bb" to "cc", captionSplitText("aa bb cc", 0.0, 4.0, 3.96, listOf(0.0, 0.1, 0.2)))
        assertEquals("aa" to "bb", captionSplitText("aa bb", 0.0, 4.0, 1.0, listOf(2.0, 3.0)))
        // a single word can't be divided: both parts show it
        assertEquals("Hallå!" to "Hallå!", captionSplitText("Hallå!", 0.0, 4.0, 2.0))
        assertEquals("" to "", captionSplitText("", 0.0, 4.0, 2.0))
    }

    @Test fun lineBreaksInsideAPartStay() {
        assertEquals("aa\nbb" to "cc dd", captionSplitText("aa\nbb cc dd", 0.0, 4.0, 2.0))
        assertEquals("aa bb" to "cc dd", captionSplitText("aa bb\ncc dd", 0.0, 4.0, 2.0))
    }

    @Test fun aCutLandsOnAFrameInsideTheCaption() {
        assertEquals(4f, captionCutAt(a, 4.01f, null, 0.3f)!!, 1e-3f)
        assertEquals("a frame on the left", 2.04f, captionCutAt(a, 1f, null, 0.3f)!!, 1e-3f)
        assertEquals("a frame on the right", 5.96f, captionCutAt(a, 9f, null, 0.3f)!!, 1e-3f)
        assertEquals("the playhead near", 4.2f, captionCutAt(a, 4f, 4.2f, 0.3f)!!, 1e-3f)
        assertEquals("too far away", 4f, captionCutAt(a, 4f, 4.4f, 0.3f)!!, 1e-3f)
        assertEquals("the playhead on the edge is no place to cut", 2.12f, captionCutAt(a, 2.12f, 2f, 0.3f)!!, 1e-3f)
        assertNull("one frame long", captionCutAt(a.copy(end = 2.04f), 2.02f, null, 0.3f))
        assertEquals("two frames: between them", 2.04f, captionCutAt(a.copy(end = 2.08f), 2f, null, 0.3f)!!, 1e-3f)
    }

    @Test fun twoFramesAreCutBetweenThemAtEveryRate() {
        for (rate in listOf(25.0, 30000.0 / 1001)) {
            projectFps = rate
            fun frame(n: Int) = (n / rate).toFloat()
            for (first in listOf(0, 61, 5003)) {
                val two = UiCaption(1, frame(first), frame(first + 2), "Vi ses", 7)
                for (t in listOf(two.start, frame(first + 1), two.end))
                    assertEquals("$rate fps, frame $first", frame(first + 1), captionCutAt(two, t, null, 0.3f)!!, 1e-3f)
                assertNull("$rate fps: one frame", captionCutAt(two.copy(end = frame(first + 1)), two.start, null, 0.3f))
            }
        }
    }

    @Test fun aTextNeedsTwoWordsToBeSplit() {
        for (t in listOf("", "  \n", "Hallå!", "  Hallå!\n")) assertFalse("\"$t\"", captionCanSplit(t))
        for (t in listOf("Vi ses", "Vi\nses", " aa bb cc ")) assertTrue("\"$t\"", captionCanSplit(t))
    }

    @Test fun theTextsSwapPastTheNeighboursMiddle() {
        val all = listOf(a, b)
        assertNull(captionSwapTarget(a, all, 8.9f, 0.5f))
        assertEquals(b, captionSwapTarget(a, all, 9.1f, 0.5f))
        assertNull(captionSwapTarget(b, all, 4.1f, 0.5f))
        assertEquals(a, captionSwapTarget(b, all, 3.9f, 0.5f))
        // held: let go a little before the middle, not on it
        assertEquals(b, captionSwapTarget(a, all, 8.6f, 0.5f, held = 2, back = 0.5f))
        assertNull(captionSwapTarget(a, all, 8.4f, 0.5f, held = 2, back = 0.5f))
        // a very short neighbour isn't swapped with by a small overshoot
        val short = UiCaption(3, 6f, 6.4f, "Ja", 7)
        assertNull(captionSwapTarget(a, listOf(a, short), 6.5f, 1f))
        assertEquals(short, captionSwapTarget(a, listOf(a, short), 7.1f, 1f))
        // another track, or the same text: nothing to swap
        assertNull(captionSwapTarget(a, listOf(a, b.copy(track = 8)), 10f, 0.5f))
        assertNull(captionSwapTarget(a, listOf(a, b.copy(text = a.text)), 10f, 0.5f))
        assertEquals(listOf(CaptionTextEdit(1, a.text, b.text), CaptionTextEdit(2, b.text, a.text)), captionSwapEdits(a, b))
    }

    @Test fun aSecondTapOpensTheCaptionTheFirstWasOn() {
        val last = CaptionTap(1, 100f, 40f, 1000)
        fun tap(at: Long, x: Float = 100f, y: Float = 40f, first: CaptionTap? = last) = captionDoubleTap(first, at, x, y, 40, 300, 48f)
        assertEquals(1L, tap(1100))
        assertEquals("near is enough", 1L, tap(1100, x = 130f))
        assertNull("a bounce", tap(1010))
        assertNull("too late", tap(1301))
        assertNull("somewhere else", tap(1100, x = 160f))
        assertNull("no first tap", tap(1100, first = null))
    }

    // ------------------------------------------------------------------ in the timeline

    private class Backend(val st: EditorState) : PropsBackend by FakeProps() {
        val log = mutableListOf<String>()
        override fun splitCaption(id: Long, at: Float) { log += "split $id ${"%.2f".format(java.util.Locale.ROOT, at)}" }
        override fun moveCaption(id: Long, dt: Float) { log += "move $id" }
        override fun trimCaption(id: Long, inEdge: Boolean, dt: Float) { log += "trim $id" }
        override fun swapCaptionTexts(a: UiCaption, b: UiCaption, done: (Boolean) -> Unit) {
            log += "swap ${a.id} ${b.id}"
            st.captions = st.captions.map { c -> when (c.id) { a.id -> c.copy(text = b.text); b.id -> c.copy(text = a.text); else -> c } }
            done(true)
        }
    }

    private lateinit var view: android.view.View

    /** The timeline as it is drawn now. */
    private fun picture(): android.graphics.Bitmap {
        rule.waitForIdle()
        return rule.runOnUiThread<android.graphics.Bitmap> {
            android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888).also { view.draw(android.graphics.Canvas(it)) }
        }
    }

    private fun timeline(): Backend {
        val st = EditorState(listOf(Clip(3, "B", ClipKind.VIDEO, 2, 0f, 20f, 0f, 20f, 0))).apply {
            playhead = 15f; magnet = false; markers = emptyList(); hasCaptionLane = true; captions = listOf(a, b)
        }
        val be = Backend(st).also { st.props = it }
        rule.setContent { view = androidx.compose.ui.platform.LocalView.current; KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { Timeline(st, Tool.SELECT, Modifier.fillMaxSize()) } } }
        rule.waitForIdle()
        return be
    }

    /** 16 dp a second; the caption lane is 28–58 dp down. */
    private fun at(sec: Float, yDp: Float = 43f) = rule.density.density.let { Offset(sec * 16f * it, yDp * it) }

    private fun TouchInjectionScope.go(from: Offset, to: Offset, steps: Int = 8) { for (i in 1..steps) moveTo(from + (to - from) * (i / steps.toFloat())) }

    private fun touch(block: TouchInjectionScope.() -> Unit) { rule.onNodeWithTag("timeline").performTouchInput(block); rule.waitForIdle() }

    @Test fun aSwipeDownSplitsAndTakenBackItDoesnt() {
        val be = timeline()
        touch { down(at(4f)); go(at(4f), at(4f, 91f)); go(at(4f, 91f), at(4f)); up() }
        assertEquals("taken back", emptyList<String>(), be.log)
        touch { down(at(4f)); go(at(4f), at(4f, 91f)); up() }
        assertEquals(listOf("split 1 4.00"), be.log)
    }

    @Test fun aDragOverTheNeighbourSwapsTheTexts() {
        val be = timeline()
        touch { down(at(4f)); go(at(4f), at(9.5f)); up() }
        assertEquals("one edit, and no move besides", listOf("swap 1 2"), be.log)
        assertEquals("the times stay", listOf(2f to 6f, 7f to 11f), be.st.captions.map { it.start to it.end })
        assertEquals("the selection goes with the text", 2L, be.st.selectedCaption)
    }

    @Test fun aDragBackFromTheNeighbourSwapsNothing() {
        val be = timeline()
        touch { down(at(4f)); go(at(4f), at(9.5f)); go(at(9.5f), at(4f)); up() }
        assertEquals("no swap, and no move either", emptyList<String>(), be.log)
        assertEquals(listOf(a, b), be.st.captions)
        assertEquals("the playhead goes back", 15f, be.st.playhead, 1e-3f)
        // and a short drag into the gap still moves
        touch { down(at(4f)); go(at(4f), at(5.6f)); up() }
        assertEquals(listOf("move 1"), be.log)
    }

    @Test fun aDragLetGoWhereItBeganChangesNothing() {
        val be = timeline()
        // the finger on the middle, the left and the right edge, with the playhead near enough to that edge to snap to
        for ((from, near) in listOf(4f to 2.32f, 2.1f to 2.32f, 5.9f to 6.32f)) for (back in listOf(0f, 0.2f, -0.2f)) {
            rule.runOnUiThread { be.st.selectedCaption = 1; be.st.playhead = near }
            rule.waitForIdle()
            touch { down(at(from)); go(at(from), at(from + 1.6f)); go(at(from + 1.6f), at(from + back)); up() }
            assertEquals("from $from, let go $back s beside", emptyList<String>(), be.log)
            assertEquals(listOf(a, b), be.st.captions)
            assertEquals("the playhead goes back", near, be.st.playhead, 1e-3f)
        }
        // further out than that it still snaps to the playhead
        rule.runOnUiThread { be.st.playhead = 2.32f }
        rule.waitForIdle()
        touch { down(at(4f)); go(at(4f), at(5.6f)); go(at(5.6f), at(4.5f)); up() }
        assertEquals(listOf("move 1"), be.log)
        assertEquals("on the playhead", 2.32f, be.st.playhead, 1e-3f)
    }

    /** Both captions and the clip under them selected, the playhead near the dragged caption's start. */
    private fun group(): Backend = timeline().also { be ->
        rule.runOnUiThread { be.st.multi = setOf(3); be.st.multiCaptions = setOf(1, 2); be.st.magnet = true; be.st.playhead = 2.32f }
        rule.waitForIdle()
    }

    private fun assertUntouched(what: String, be: Backend, clips: List<Clip>, before: android.graphics.Bitmap) {
        assertEquals(what, clips, be.st.clips)
        assertEquals(what, listOf(a, b), be.st.captions)
        assertEquals("$what: the playhead goes back", 2.32f, be.st.playhead, 1e-3f)
        assertTrue("$what: drawn as before", picture().sameAs(before))
    }

    @Test fun aGroupLetGoWhereItBeganChangesNothing() {
        val be = group()
        val clips = be.st.clips
        val before = picture()
        touch { down(at(4f)); go(at(4f), at(5.6f)); go(at(5.6f), at(4f)); up() }
        assertUntouched("let go", be, clips, before)
    }

    @Test fun aGroupBringsAnOffscreenCaptionIntoViewAndBack() {
        val be = group()
        val bounds = rule.onNodeWithTag("timeline").fetchSemanticsNode().boundsInRoot
        val edge = bounds.width / at(1f).x
        rule.runOnUiThread {
            be.st.multi = emptySet()
            be.st.magnet = false
            be.st.captions = listOf(a, b.copy(start = edge + 0.25f, end = edge + 4f))
        }
        fun sample() = picture().getPixel((bounds.right - at(0.7f).x).toInt(), (bounds.top + at(0f, 35f).y).toInt())
        val empty = sample()
        touch { down(at(4f)); go(at(4f), at(2.2f)) }
        assertFalse("the second caption enters the viewport", sample() == empty)
        touch { go(at(2.2f), at(4f)); up() }
        assertEquals(empty, sample())
        assertTrue(be.log.isEmpty())
    }

    @Test fun aStoppedGroupDragIsDrawnWhereItWas() {
        val be = group()
        val clips = be.st.clips
        val before = picture()
        for (fingers in 1..2) {
            touch { down(0, at(4f)); for (i in 1..8) moveTo(0, at(4f + 1.6f * i / 8)) }
            assertFalse("shown moved while dragged", picture().sameAs(before))
            touch { if (fingers == 1) cancel() else { down(1, at(14f)); up(1); up(0) } }
            assertUntouched(if (fingers == 1) "cancelled" else "two fingers", be, clips, before)
        }
    }

    @Test fun aSingleWordIsNotSplit() {
        val be = timeline()
        rule.runOnUiThread { be.st.captions = listOf(a.copy(text = "Hallå!"), b) }
        rule.waitForIdle()
        touch { down(at(4f)); go(at(4f), at(4f, 91f)); up() }
        assertEquals(emptyList<String>(), be.log)
        // the one beside it, with two words, is
        touch { down(at(9f)); go(at(9f), at(9f, 91f)); up() }
        assertEquals(listOf("split 2 9.00"), be.log)
    }

    @Test fun whatTheSystemOrASecondFingerStopsIsNotDone() {
        val be = timeline()
        for (to in listOf(at(4f, 91f), at(9.5f), at(5.6f))) {
            touch { down(at(4f)); go(at(4f), to); cancel() }
            assertEquals("cancelled", emptyList<String>(), be.log)
            assertEquals("the playhead goes back", 15f, be.st.playhead, 0.05f)
            touch { down(0, at(4f)); for (i in 1..8) moveTo(0, at(4f) + (to - at(4f)) * (i / 8f)); down(1, at(14f)); up(1); up(0) }
            assertEquals("two fingers", emptyList<String>(), be.log)
        }
        assertEquals(listOf(a, b), be.st.captions)
    }

    @Test fun textsAreLeftAloneWhileOneIsTyped() {
        val be = timeline()
        // (a title's text, in the clip sheet)
        rule.runOnUiThread { be.st.inspecting = true; be.st.keyboard(true) }
        assertTrue(be.st.typingInPanel)
        rule.waitForIdle()
        touch { down(at(4f)); go(at(4f), at(4f, 91f)); up() }
        touch { down(at(4f)); go(at(4f), at(9.5f)); up() }
        assertTrue(be.log.toString(), be.log.none { it.startsWith("split") || it.startsWith("swap") })
    }

    @Test fun aCaptionChangedUnderTheFingerIsNotEdited() {
        val be = timeline()
        touch { down(at(4f)); go(at(4f), at(4f, 91f)) }
        rule.runOnUiThread { be.st.captions = listOf(a.copy(text = "En annan"), b) }
        rule.waitForIdle()
        touch { up() }
        assertEquals(emptyList<String>(), be.log)
    }

    @Test fun twoTapsOpenTheCaptionAndTwoSlowOnesDont() {
        val be = timeline()
        touch { down(at(4f)); advanceEventTime(30); up(); advanceEventTime(1000); down(at(4f)); advanceEventTime(30); up() }
        assertFalse("selected and let go", be.st.editingCaption)
        assertNull(be.st.selectedCaption)
        rule.mainClock.advanceTimeBy(1000)
        touch { advanceEventTime(1000); down(at(4f)); advanceEventTime(30); up(); advanceEventTime(100); down(at(4f)); advanceEventTime(30); up() }
        assertTrue(be.st.editingCaption)
        assertEquals(1L, be.st.selectedCaption)
        assertEquals("nothing is edited", emptyList<String>(), be.log)
    }

    @Test fun aTapAndADragIsNoDoubleTap() {
        val be = timeline()
        touch { down(at(4f)); advanceEventTime(30); up(); advanceEventTime(100); down(at(4f)); go(at(4f), at(5.6f)); up() }
        assertFalse(be.st.editingCaption)
        assertEquals(listOf("move 1"), be.log)
    }
}
