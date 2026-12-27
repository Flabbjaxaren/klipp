package se.gendut.klipp

import androidx.activity.ComponentActivity
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

/** The captions' five parts are one panel: from one to another its edge moves on from where it is, frame by frame. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class CaptionPanelTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val keys = mapOf(CaptionsPart.EXISTING to "existing", CaptionsPart.WRITE to "write", CaptionsPart.SPEECH to "speech",
        CaptionsPart.STYLE to "style", CaptionsPart.FILE to "file")

    private fun state() = EditorState().apply {
        captions = listOf(UiCaption(1, 0.5f, 2f, "Hej och välkommen", track = 10), UiCaption(2, 5f, 7f, "I dag ska vi", track = 10))
        playhead = 1f
        props = FakeProps().apply { tracks = listOf(CaptionTrackUi(10, "Tal", 2, true)) }
    }
    private fun app(st: EditorState = state()): EditorState {
        rule.setContent { KlippTheme { KlippApp(st, AppUi()) } }
        rule.waitForIdle()
        return st
    }
    private fun ui(block: () -> Unit) { rule.runOnUiThread(block); rule.waitForIdle() }
    private fun frame() { rule.mainClock.advanceTimeByFrame(); rule.waitForIdle() }
    private fun still() { rule.mainClock.advanceTimeBy(1500); rule.waitForIdle() }
    private fun nodes(tag: String) = rule.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes()
    private fun there(tag: String) = nodes(tag).isNotEmpty()
    private fun y(tag: String) = rule.onNodeWithTag(tag).fetchSemanticsNode().positionInRoot.y
    /** Pressed without a finger: the clock is held, and the row need not be scrolled to it. */
    private fun go(part: CaptionsPart) {
        rule.onNodeWithTag("capsPart:${keys[part]}").performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
    }
    private fun open(st: EditorState) { ui { st.onAddAction!!(AddAction.CAPTIONS) }; still() }

    /** The tabs' place on the screen: there is one row of them on every frame, whichever host has it. */
    private fun tabs(what: String): Float {
        val n = nodes("capsPart:style")
        assertEquals("$what: one panel, with one row of tabs", 1, n.size)
        assertFalse("$what: both hosts at once", there("captionInspector") && there("captionsSheet"))
        assertTrue("$what: neither", there("captionInspector") || there("captionsSheet"))
        return n.single().positionInRoot.y
    }

    private fun check(what: String, way: List<Float>, far: Float) {
        for ((i, p) in way.zipWithNext().withIndex())
            assertTrue("$what, frame $i: the edge leaps ${p.second - p.first} px: $way", abs(p.second - p.first) <= far * 0.25f + 6f)
    }

    // ---------------------------------------------------------------- the numbers

    @Test fun theWayIsExactAtBothEnds() {
        assertEquals(-400f, panelWay(100f, 500f, 0f), 0f)
        assertEquals(0f, panelWay(100f, 500f, 1f), 0f)
        assertEquals(150f, panelWay(800f, 500f, 0.5f), 0f)
        assertEquals(listOf(0f, 1f, 1f), listOf(0f, 0.7f, 1f).map { turnAlpha(it) })
    }

    @Test fun aPartComesFromTheSideItLiesOn() {
        for (a in CaptionsPart.entries) for (b in CaptionsPart.entries) if (a != b)
            assertEquals("$a to $b", if (a.ordinal < b.ordinal) 1 else -1, turnSide(a, b))
        assertEquals("as the row has them", listOf("EXISTING", "WRITE", "SPEECH", "STYLE", "FILE"), CaptionsPart.entries.map { it.name })
    }

    /** On every screen and with every height of the picture: the ruler is whole with air under it, or wholly covered. */
    @Test fun theStyleNeverLiesOverAPartOfTheRuler() {
        var whole = 0
        var covered = 0
        for (room in 520..1100 step 7) for (set in 120..620 step 3) {
            val p = stylePlace(room.dp, set.dp, 50.dp, 120.dp)
            val top = room - p.sheet.value
            val page = p.picture.value + 50 + 14
            val ruler = page + EDIT_ROW_H.value
            val what = "room $room, picture $set: $p"
            assertTrue("$what: its controls have their room", p.sheet >= CAPTION_STYLE_SHEET)
            assertTrue("$what: the picture isn't made higher", p.picture.value <= set + 0.01f)
            if (top >= ruler + 28 + 8 - 0.01f) { whole++; assertEquals("$what: no higher than it needs to be", CAPTION_STYLE_SHEET, p.sheet) }
            else { covered++; assertTrue("$what: from the page's top", top <= page + 0.01f) }
        }
        assertTrue("both are seen: $whole, $covered", whole > 100 && covered > 100)
    }

    // ---------------------------------------------------------------- in the editor

    /** Every part to every other: one panel on every frame, its edge moving on from where it stood and one way only. */
    @Test fun everyPartGoesOverIntoEveryOtherAsOnePanel() {
        val st = app()
        rule.mainClock.autoAdvance = false
        open(st)
        for (a in CaptionsPart.entries) for (b in CaptionsPart.entries) if (a != b) {
            val what = "$a to $b"
            go(a); still()
            val way = arrayListOf(tabs(what))
            go(b)
            repeat(50) { frame(); way += tabs(what) }
            still()
            val end = tabs(what)
            check(what, way, abs(end - way.first()))
            assertEquals("$what: there", end, way.last(), 2f)
            val up = end < way.first()
            for ((i, p) in way.zipWithNext().withIndex())
                assertTrue("$what, frame $i: it turns back: $way", if (up) p.second <= p.first + 3f else p.second >= p.first - 3f)
            assertEquals("$what: Write is Write", b == CaptionsPart.WRITE, there("captionInspector"))
            assertEquals("$what: come in", 1f, st.captionPanel.seen, 0f)
            assertEquals("$what: from its side", if (a.ordinal < b.ordinal) 1 else -1, st.captionPanel.side)
        }
    }

    /** Turned round before it is there, again and again: on from where it is. */
    @Test fun quickChangesGoOnFromWhereThePanelIs() {
        val st = app()
        rule.mainClock.autoAdvance = false
        open(st)
        val high = tabs("open")
        go(CaptionsPart.STYLE); still()
        val low = tabs("the style")
        go(CaptionsPart.EXISTING); still()
        val way = arrayListOf(tabs("before"))
        for (part in listOf(CaptionsPart.WRITE, CaptionsPart.EXISTING, CaptionsPart.WRITE, CaptionsPart.STYLE, CaptionsPart.WRITE, CaptionsPart.FILE, CaptionsPart.WRITE)) {
            go(part)
            repeat(6) { frame(); way += tabs("$part") }
        }
        check("back and forth", way, low - high)
        still()
        assertTrue(there("captionInspector") && !there("captionsSheet"))
        assertEquals("Write's edge is the page's", 0f, st.captionPanel.edge(), 0f)
        assertFalse(st.captionPanel.joining)
    }

    /** A line opened from the list, and Back to it: the same panel both ways. */
    @Test fun aLineFromTheListAndBackAreTheSamePanel() {
        val st = app()
        rule.mainClock.autoAdvance = false
        open(st)
        val high = tabs("the list")
        ui { openCaptionWrite(st, 2, keyboard = false, from = CaptionsPart.EXISTING) }
        val way = arrayListOf(high)
        // (the sheet makes way as the editor learns that a caption is open, which may take it a frame)
        repeat(3) { frame() }
        repeat(40) { frame(); way += tabs("to the line") }
        val write = way.last()
        assertTrue("Write lies lower than the list", write > high + 100f)
        ui { captionWriteBack(st) }
        val back = arrayListOf(write)
        repeat(40) { frame(); back += tabs("Back") }
        check("Back", back, write - high)
        still()
        assertEquals("the list as it was", high, tabs("the list again"), 1f)
        assertTrue(there("caption:row:2"))
    }

    /** The panel's upper edge on the screen, whichever host has it. */
    private fun edge(st: EditorState): Float =
        if (there("captionsSheet")) y("captionsSheet") else st.captionPanel.page!!.positionInRoot().y + st.captionPanel.edge()

    /** Done before Write has come to rest: to the timeline all the same, without the sheet or its tabs for a single frame. */
    @Test fun doneHalfwayIntoWriteGoesToTheTimeline() {
        val st = app()
        rule.mainClock.autoAdvance = false
        for (part in CaptionsPart.entries.filter { it != CaptionsPart.WRITE }) for (frames in listOf(3, 6, 12)) {
            val what = "$part, Done after $frames frames"
            open(st)
            go(part); still()
            go(CaptionsPart.WRITE)
            repeat(frames) { frame() }
            assertTrue("$what: Write is on its way", st.captionPanel.joining && there("captionInspector"))
            val chosen = st.selectedCaption
            val tall = rule.onNodeWithTag("captionInspector").fetchSemanticsNode().size.height
            val way = arrayListOf(y("captionInspector"))
            rule.onNodeWithTag("sheet:done").performSemanticsAction(SemanticsActions.OnClick)
            rule.waitForIdle()
            assertFalse("$what: taken", st.captionWriteShown)
            repeat(50) { i ->
                frame()
                assertFalse("$what, frame $i: the sheet", there("captionsSheet"))
                assertFalse("$what, frame $i: the tabs", there("capsPart:style"))
                if (there("captionInspector")) way += y("captionInspector")
            }
            for ((p, q) in way.zipWithNext()) assertTrue("$what: a leap: $way", abs(q - p) <= tall / 4f)
            assertTrue("$what: down: $way", way.last() > way.first() + 100f)
            still()
            assertFalse("$what: gone", there("captionInspector") || there("captionsSheet"))
            assertFalse("$what: nothing left on its way", st.captionPanel.joining)
            assertEquals("$what: the same caption", chosen, st.selectedCaption)
        }
    }

    /** Back in Write before Write has come to rest, from a taller part and a lower one: to that part, from where the edge is. */
    @Test fun backHalfwayIntoWriteGoesToThePartItCameFrom() {
        val st = app()
        rule.mainClock.autoAdvance = false
        open(st)
        go(CaptionsPart.WRITE); still()
        val write = edge(st)
        for (part in listOf(CaptionsPart.SPEECH, CaptionsPart.STYLE)) for (frames in listOf(3, 6, 12)) {
            val what = "$part, Back after $frames frames"
            go(part); still()
            val rest = edge(st)
            val far = abs(write - rest)
            assertTrue("$what: there is a way to go", far > 100f)
            go(CaptionsPart.WRITE)
            repeat(frames) { frame(); tabs(what) }
            assertTrue("$what: Write is on its way", st.captionPanel.joining && there("captionInspector"))
            val way = arrayListOf(edge(st))
            ui { captionWriteBack(st) }
            assertFalse("$what: taken", st.captionWriteShown)
            repeat(50) { frame(); tabs(what); way += edge(st) }
            check(what, way, far)
            assertTrue("$what: it goes on from where it was: $way", abs(way[1] - way[0]) <= far * 0.15f + 6f)
            still()
            assertEquals("$what: where the part was", rest, edge(st), 1f)
            assertTrue(there("captionsSheet") && !there("captionInspector"))
            rule.onNodeWithTag("capsPart:${keys[part]}").assertIsSelected()
            assertEquals("$what: come in", 1f, st.captionPanel.seen, 0f)
            assertFalse("$what: nothing left on its way", st.captionPanel.joining)
        }
    }

    /** What is in the panel goes with its tabs, down from a high part and up from a low one, into Write and out of it. */
    @Test fun theContentStaysRightUnderTheTabs() {
        val st = app()
        rule.mainClock.autoAdvance = false
        open(st)
        fun foot() = rule.onNodeWithTag("capsPart:style").fetchSemanticsNode().let { it.positionInRoot.y + it.size.height }
        for (part in listOf(CaptionsPart.SPEECH, CaptionsPart.STYLE)) {
            go(part); still()
            go(CaptionsPart.WRITE)
            var seen = 0
            // (the sheet may be there for a frame more)
            repeat(30) { i -> frame(); if (there("captionInspector")) { seen++; assertEquals("$part to Write, frame $i", foot(), y("captionInspector"), 2f) } }
            assertTrue("$part to Write: seen on its way, $seen frames", seen > 20)
            still()
            assertEquals("at rest", foot(), y("captionInspector"), 2f)
        }
        go(CaptionsPart.STYLE); still()
        val under = y("capTab:styles") - foot()
        go(CaptionsPart.WRITE); still()
        go(CaptionsPart.STYLE)
        var seen = 0
        repeat(30) { i -> frame(); if (there("capTab:styles")) { seen++; assertEquals("Write to the style, frame $i", under, y("capTab:styles") - foot(), 2f) } }
        assertTrue("the style seen on its way, $seen frames", seen > 20)
    }

    /** From the timeline, and back to it, Write still goes up from the page's foot and down again. */
    @Test fun theTimelineOpensAndClosesThePanel() {
        val st = app()
        rule.mainClock.autoAdvance = false
        ui { openCaptionWrite(st, 1, keyboard = false) }
        assertFalse(st.captionPanel.joined)
        frame(); frame()
        val first = y("captionInspector")
        still()
        assertTrue("it came up", first > y("captionInspector") + 100f)
        ui { closeCaptionWrite(st) }
        repeat(4) { frame() }
        assertTrue("on its way down", there("captionInspector"))
        still()
        assertFalse(there("captionInspector") || there("captionsSheet"))
        // the sheet too, opened anew: from the window's foot, not from where Write once was
        ui { st.onAddAction!!(AddAction.CAPTIONS) }
        repeat(3) { frame() }
        val low = y("captionsSheet")
        still()
        assertTrue("from the foot", low > y("captionsSheet") + 100f)
    }

    /** A line not saved keeps Write where it is, and the panel with it. */
    @Test fun anUnsavedLineKeepsThePanel() {
        val st = app()
        ui { st.playhead = 3f; startCaptionDraft(st, CaptionSlot(3f, 1f, null), 10L); st.captionDraft = "Ny rad"; st.captionWrite.back = CaptionsPart.STYLE }
        ui { closeCaptionWrite(st) }
        assertTrue("asked first", st.captionWrite.asking && st.captionWriteShown)
        assertEquals("nothing has moved", 1f, st.captionPanel.seen, 0f)
        assertFalse(there("captionsSheet"))
        assertEquals("Ny rad", st.captionDraft)
    }

    private fun styleOver(height: Float) {
        AppPrefs.setMonitorHeightFor(ApplicationProvider.getApplicationContext(), "1.778", height)
        val st = app()
        rule.mainClock.autoAdvance = false
        open(st)
        go(CaptionsPart.STYLE); still()
        val dp = rule.density.density
        val sheet = y("captionsSheet")
        val tools = y("tool:menu") - 4 * dp // (44 dp high in a row of 52)
        val ruler = tools + 52 * dp
        assertTrue("picture $height: the sheet at $sheet, the page at $tools, its ruler at $ruler",
            sheet >= ruler + 36 * dp - 2f || sheet <= tools + 2f)
        assertTrue("its last control is in the window", there("capStylePart"))
    }

    @Test @Config(qualifiers = "sv-w360dp-h792dp-xxhdpi") fun aLowPictureLeavesTheRulerWhole() = styleOver(220f)
    @Test @Config(qualifiers = "sv-w360dp-h792dp-xxhdpi") fun aPictureGivesWayALittleForTheRuler() = styleOver(300f)
    @Test @Config(qualifiers = "sv-w360dp-h792dp-xxhdpi") fun aTallPictureHasTheRulerCovered() = styleOver(340f)
}
