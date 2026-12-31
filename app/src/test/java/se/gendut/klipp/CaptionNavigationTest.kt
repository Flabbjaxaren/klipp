package se.gendut.klipp

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Write with the keyboard up: from text to text, a new one after, what there is room for – and nothing lost on the way. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class CaptionNavigationTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val fps = projectFps
    @Before fun rate() { projectFps = 25.0 }
    @After fun rateBack() { projectFps = fps }

    private val a = UiCaption(1, 1f, 2f, "Ett", track = 10)
    private val b = UiCaption(2, 2f, 3f, "Två", track = 10)
    private val c = UiCaption(3, 5f, 6f, "Tre", track = 10)
    /** Over all of it, on a track that isn't the one edited. */
    private val other = UiCaption(4, 0f, 9f, "Another track", track = 11)

    /** Does to the captions what the engine does: at once, or – with [hold] – when it is told to [answer]. */
    private class Backend(val st: EditorState) : PropsBackend by FakeProps().apply({ tracks = listOf(CaptionTrackUi(10, "Tal", 3, true), CaptionTrackUi(11, "Engelska", 1, true)) }) {
        val log = ArrayList<String>()
        var refuse = false
        var hold = false
        private val held = ArrayDeque<() -> Unit>()
        private var next = 100L
        private fun soon(work: () -> Unit) { if (hold) held.addLast(work) else work() }
        fun answer() { while (held.isNotEmpty()) held.removeFirst()() }
        override fun afterCaptionEdits(done: () -> Unit) = soon(done)
        override fun setCaptionText(id: Long, text: String, session: Any?) = soon {
            if (!refuse) st.captions = st.captions.map { if (it.id == id) it.copy(text = text) else it }
        }
        val sent = ArrayList<String>()
        override fun splitCaption(id: Long, at: Float) { sent += "split $id ${Math.round(at * 100)}" }
        override fun trimCaption(id: Long, inEdge: Boolean, dt: Float) {
            log += "trim $id $inEdge"
            sent += "trim $id $inEdge ${Math.round(dt * 100)}"
        }
        override fun saveWrittenCaption(slot: CaptionSlot, text: String, track: Long?, newTrackName: String, done: (Long?, Long?) -> Unit) = soon {
            if (refuse) done(null, null)
            else {
                val id = next++
                st.captions = (st.captions + UiCaption(id, slot.start, slot.end, text, track = track!!)).sortedBy { it.start }
                done(id, track)
            }
        }
    }

    private val notices = ArrayList<String>()
    private fun state() = EditorState(emptyList()).apply {
        captions = listOf(other, a, b, c); playhead = 0f; markers = emptyList(); hasCaptionLane = true
        onNotice = { notices += it }
        props = Backend(this)
    }
    private val EditorState.engine get() = props as Backend
    private val EditorState.lines get() = captions.filter { it.track == 10L }
    private fun EditorState.textOf(id: Long) = captions.first { it.id == id }.text

    private var tall by mutableIntStateOf(600)
    private var large by mutableFloatStateOf(1f)

    /** Write in a panel [tall] dp high with the keyboard up; it takes no room of the panel's own (see [keyboard]). */
    private fun panel(st: EditorState): EditorState {
        st.timelineZoom.floatValue = 50f * rule.density.density
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, large)) { KlippTheme {
                Box(Modifier.fillMaxWidth().height(tall.dp).background(K.Bg)) { if (st.captionWriteShown) CaptionInspector(st) }
            } }
        }
        rule.waitForIdle()
        return st
    }
    private fun typing(id: Long): EditorState = panel(state().apply { openCaptionWrite(this, id, keyboard = true); keyboard(true) })
    /** A new line in the gap at 3–5 s, begun with plus from the first text. */
    private fun drafting(): EditorState = typing(1).also { tap("captionNewAfter") }

    private fun ui(block: () -> Unit) { rule.runOnUiThread(block); rule.waitForIdle() }
    private fun tap(tag: String) { rule.onNodeWithTag(tag).performClick(); rule.waitForIdle() }
    private fun choose(tag: String) { rule.onNodeWithTag(tag).performScrollTo().performClick(); rule.waitForIdle() }
    private fun write(text: String, tag: String = "captionText") { rule.onNodeWithTag(tag).performTextReplacement(text); rule.waitForIdle() }
    private fun has(tag: String) = rule.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()
    private fun says(text: String) { rule.onNodeWithTag("captionPosition").assertContentDescriptionEquals(text) }
    private fun focused(tag: String = "captionText") { rule.onNodeWithTag(tag).assertIsFocused() }

    // ---------------------------------------------------------------- where a new one goes

    @Test fun plusTakesTheFirstGapWithRoomAfterTheText() {
        val lines = listOf(other, a, b, c)
        val gap = captionFreeAfter(lines, 10, a.end, 2f)
        assertEquals("over the one that follows on", 3f to 5f, gap.start to gap.end)
        assertEquals("shorter than the gap", 4f, captionFreeAfter(lines, 10, a.end, 1f).end, 1e-4f)
        assertEquals("after the last there is always room", 6f, captionFreeAfter(lines, 10, c.end, 2f).start, 1e-4f)
        // 0.28 s is no room, and an end between two frames counts from the next one
        assertEquals(2f, captionFreeAfter(listOf(a.copy(start = 0f, end = 1f), b.copy(start = 1.28f, end = 2f)), 10, 1f, 2f).start, 1e-4f)
        assertEquals(5.4f, captionFreeAfter(listOf(a.copy(end = 5.39f)), 10, 5.39f, 2f).start, 1e-4f)
    }

    @Test fun twoTapsInAGapStartWhereTheFirstPutThePlayheadOrInThatGap() {
        val lines = listOf(other, a, b, c)
        assertEquals(4f, captionGapSlot(lines, 10, 4f, 4f, 2f)!!.start, 1e-4f)
        assertEquals("held on the edge by the magnet", 3f, captionGapSlot(lines, 10, 3f, 3.1f, 2f)!!.start, 1e-4f)
        // held on the start of the next text: the end of the gap the finger was in
        val late = captionGapSlot(lines, 10, 5f, 4.9f, 2f)!!
        assertEquals(3f, late.start, 1e-4f)
        assertEquals(5f, late.end, 1e-4f)
        assertNull("too short a gap", captionGapSlot(listOf(a, b.copy(start = 2.2f)), 10, 2.1f, 2.1f, 2f))
    }

    // ---------------------------------------------------------------- from text to text

    @Test fun theArrowsSayWhereOneIsAndEndWithTheTrack() {
        val st = typing(1)
        val field = rule.onNodeWithTag("captionText").fetchSemanticsNode().id
        says("Undertext 1 av 3")
        rule.onNodeWithTag("captionPrev").assertIsNotEnabled()
        tap("captionNext")
        assertEquals(2L, st.selectedCaption)
        assertEquals(2f, st.playhead, 1e-4f)
        says("Undertext 2 av 3")
        rule.onNodeWithTag("captionPrev").assertIsEnabled()
        tap("captionNext")
        assertEquals("never to another track", 3L, st.selectedCaption)
        says("Undertext 3 av 3")
        rule.onNodeWithTag("captionNext").assertIsNotEnabled()
        rule.onNodeWithTag("captionText").assertTextEquals("Tre")
        focused()
        assertEquals("the same field all the way", field, rule.onNodeWithTag("captionText").fetchSemanticsNode().id)
        tap("captionPrev")
        assertEquals(2L, st.selectedCaption)
        assertTrue(st.typingInPanel)
    }

    @Test fun anArrowSavesFirstAndStaysWhenItIsRefused() {
        val st = typing(1)
        st.engine.refuse = true
        write("Nytt")
        tap("captionNext")
        assertEquals(1L, st.selectedCaption)
        rule.onNodeWithTag("captionText").assertTextEquals("Nytt")
        focused()
        assertEquals(listOf(Str.t(R.string.caption_write_finish)), notices)
        st.engine.refuse = false
        tap("captionNext")
        assertEquals("Nytt", st.textOf(1))
        assertEquals(2L, st.selectedCaption)
        focused()
    }

    /** The engine answers late: what was asked for last holds. */
    @Test fun restoringCallsOffAnArrowOnItsWay() {
        val st = typing(1)
        st.engine.hold = true
        write("Sen")
        tap("captionNext")
        assertEquals("not before it is saved", 1L, st.selectedCaption)
        tap("captionCancel")
        ui { st.engine.answer() }
        assertEquals(1L, st.selectedCaption)
        assertEquals("Ett", st.textOf(1))
        assertNull(st.captionWrite.switchRequest)
    }

    @Test fun playingCallsOffAnArrowOnItsWay() {
        val st = typing(1)
        st.engine.hold = true
        tap("captionNext")
        ui { st.transportPlay() }
        val at = st.playhead
        ui { st.engine.answer() }
        assertEquals(1L, st.selectedCaption)
        assertTrue(st.playing)
        assertEquals(at, st.playhead, 0f)
    }

    /** Nothing leaves a text that has been emptied: it is written, or restored. */
    @Test fun anEmptiedTextStays() {
        val st = typing(1)
        write("  ")
        for (key in listOf("captionNext", "captionNewAfter", "captionDone")) {
            notices.clear()
            tap(key)
            assertEquals(key, listOf(Str.t(R.string.caption_write_blank)), notices)
            assertEquals(key, 1L, st.selectedCaption)
            assertNull(key, st.captionWrite.draft)
            focused()
        }
        assertEquals("Ett", st.textOf(1))
        tap("captionCancel")
        rule.onNodeWithTag("captionText").assertTextEquals("Ett")
        assertEquals(listOf(a, b, c), st.lines)
    }

    // ---------------------------------------------------------------- a new one

    @Test fun plusBeginsANewOneInItsPlaceAmongTheOthers() {
        val st = drafting()
        assertEquals(3f, st.captionWrite.draft!!.start, 1e-4f)
        focused("captionDraftText")
        says("Undertext 3 av 4")
        assertEquals("nothing in the project yet", listOf(a, b, c), st.lines)
        tap("captionCancel")
        assertEquals("back on the text it was begun from", 1L, st.selectedCaption)
        assertNull(st.captionWrite.draft)
    }

    @Test fun plusSavesTheTextItLeaves() {
        val st = typing(1)
        write("Ändrat")
        tap("captionNewAfter")
        assertEquals("Ändrat", st.textOf(1))
        assertNotNull(st.captionWrite.draft)
    }

    @Test fun anEmptyNewOneIsLetGoOf() {
        val st = drafting()
        tap("captionPrev")
        assertEquals(2L, st.selectedCaption)
        assertNull(st.captionWrite.draft)
        assertEquals("", st.captionDraft)
        assertEquals(listOf(a, b, c), st.lines)
        focused()
    }

    @Test fun aWrittenNewOneIsSavedBeforeItIsLeft() {
        val st = drafting()
        write("Mellan", "captionDraftText")
        st.engine.refuse = true
        tap("captionNext")
        assertNotNull("refused: still there", st.captionWrite.draft)
        assertEquals("Mellan", st.captionDraft)
        st.engine.refuse = false
        write("Ny rad", "captionDraftText")
        tap("captionNext")
        assertEquals(listOf("Ett", "Två", "Ny rad", "Tre"), st.lines.map { it.text })
        assertEquals(3L, st.selectedCaption)
        assertEquals("", st.captionDraft)
        focused()
    }

    /** The save comes back when something is played: the text is saved and shown, the playback goes on. */
    @Test fun aLateSaveLeavesThePlaybackAlone() {
        val st = drafting()
        write("Mellan", "captionDraftText")
        st.engine.hold = true
        tap("captionNext")
        assertTrue(st.captionWrite.saving)
        write("Sent förslag", "captionDraftText")
        assertEquals("Mellan", st.captionDraft)
        focused("captionDraftText")
        ui { st.transportPlay() }
        val at = st.playhead
        ui { st.engine.answer() }
        val saved = st.lines.single { it.text == "Mellan" }
        assertEquals(saved.id, st.selectedCaption)
        assertTrue(st.playing)
        assertEquals(at, st.playhead, 0f)
        assertEquals("the listen is now of the saved one", saved.id, st.captionPreview?.id)
        focused()
    }

    @Test fun delayedSaveDoesNotAskForADismissedKeyboard() {
        val st = drafting()
        write("Mellan", "captionDraftText")
        st.engine.hold = true
        tap("captionNext")
        ui { st.transportPlay(); st.keyboard(false) }
        ui { st.engine.answer() }
        assertNull(st.captionWrite.keyboard)
        rule.onNodeWithTag("captionText").assertIsNotFocused()
    }

    @Test fun aNewOneIsListenedToInItsOwnPlace() {
        val st = state().apply { openCaptionWrite(this, 1, keyboard = true); keyboard(true) }
        writeCaptionAfter(st, a.end, 10, 1)
        st.captionDraft = "Mellan"
        st.transportPlay()
        assertTrue(st.playing)
        assertEquals(NEW_LINE, st.captionPreview!!.id)
        assertEquals("8 frames before it", 2.68f, st.playhead, 1e-4f)
        assertFalse(st.finishCaptionPreview(5.2))
        assertTrue(st.finishCaptionPreview(5.33))
        assertEquals(3f, st.playhead, 1e-4f)
        assertFalse(st.playing)
        assertEquals("nothing is saved by listening", listOf(a, b, c), st.lines)
        assertEquals("Mellan", st.captionDraft)
    }

    // ---------------------------------------------------------------- in the timeline

    private fun touch(block: TouchInjectionScope.(at: (Float) -> Offset) -> Unit) {
        val strip = rule.onNodeWithTag("placementStrip")
        val lane = rule.onNodeWithTag("captionLaneHead").fetchSemanticsNode().boundsInRoot
        val y = lane.center.y - strip.fetchSemanticsNode().boundsInRoot.top
        val px = 50f * rule.density.density
        val at: (Float) -> Offset = { Offset(it * px, y) }
        strip.performTouchInput { block(at) }
        rule.waitForIdle()
    }
    private fun TouchInjectionScope.press(at: Offset, ms: Long = 30) { down(at); advanceEventTime(ms); up() }
    private fun twice(t: Float) = touch { at -> press(at(t)); advanceEventTime(100); press(at(t)) }

    @Test fun twoTapsInAGapBeginANewOneThereAsOneTypes() {
        val st = typing(1)
        write("Ändrat")
        twice(4f)
        assertEquals("saved on the way", "Ändrat", st.textOf(1))
        assertEquals(4f, st.captionWrite.draft!!.start, 0.05f)
        assertEquals("no longer than the gap", 5f, st.captionWrite.draft!!.end, 1e-3f)
        focused("captionDraftText")
    }

    @Test fun twoTapsInAGapBeginANewOneWithoutTheKeyboard() {
        val st = panel(state().apply { openCaptionWrite(this, 1, keyboard = false) })
        twice(4f)
        assertEquals(4f, st.captionWrite.draft!!.start, 0.05f)
    }

    @Test fun oneTapInAGapOnlySeeks() {
        val st = typing(1)
        touch { at -> press(at(4f)) }
        assertEquals("at once", 4f, st.playhead, 0.05f)
        assertNull(st.captionWrite.draft)
        assertEquals(1L, st.selectedCaption)
        focused()
    }

    @Test fun aNewOneMovesToAnotherGapEmptyOrSaved() {
        val st = state().apply { openCaptionWrite(this, 1, keyboard = true) }
        writeCaptionAfter(st, a.end, 10, 1)
        leaveDraftForGap(st, 4f, 4f)
        assertEquals("within its own place nothing happens", 3f, st.captionWrite.draft!!.start, 1e-4f)
        leaveDraftForGap(st, 7f, 7f)
        assertEquals(7f, st.captionWrite.draft!!.start, 1e-4f)
        assertEquals(listOf(a, b, c), st.lines)
        st.captionDraft = "Sist"
        leaveDraftForGap(st, 4f, 4f)
        assertEquals("Sist", st.lines.last().text)
        assertEquals(4f, st.captionWrite.draft!!.start, 1e-4f)
        assertEquals("", st.captionDraft)
        cancelCaptionDraft(st)
        assertEquals("past both, to the text it began from", 1L, st.selectedCaption)
    }

    @Test fun aTapOnATextLeavesAnEmptyNewOne() {
        val st = drafting()
        touch { at -> press(at(5.5f)) }
        assertEquals(3L, st.selectedCaption)
        assertEquals(listOf(a, b, c), st.lines)
        focused()
    }

    @Test fun aHoldSavesWhatIsTypedAndOpensTheMenuOfTheOneHeld() {
        val st = typing(1)
        write("Ändrat")
        touch { at -> press(at(5.5f), ms = 700) }
        assertEquals("Ändrat", st.textOf(1))
        assertEquals(3L, st.captionWrite.menu)
        assertEquals("the one shown stays", 1L, st.selectedCaption)
    }

    // ---------------------------------------------------------------- what there is room for

    /** Every part whole or not at all, and never more than the room, at every height and text size. */
    @Test fun thePartsNeverTakeMoreThanTheRoom() {
        for (scale in listOf(1f, 1.15f, 1.3f, 1.5f, 2f)) for (track in listOf(0f, WRITE_TRACK)) {
            var last: TypedLayout? = null
            for (room in 200..560) {
                val l = typedLayout(room.toFloat(), WRITE_STRIP, scale, track)
                val what = "$room dp at $scale: $l"
                if (l.strip) assertTrue(what, WRITE_HEAD_TYPING + WRITE_TEXT_AIR + typedCountHeight(scale) + l.field + WRITE_STRIP +
                    (if (l.track) track else 0f) + (if (l.tools) 12f + maxOf(48f, 40f * scale) else 0f) + (if (l.note) 36f * scale else 0f) <= room + 1e-2f)
                assertTrue("$what: a line of the text", l.field >= WRITE_TEXT_MIN)
                assertTrue(what, (l.strip || !l.tools) && (l.tools || !l.note) && (track > 0f || !l.track))
                // (more room never takes a part away)
                last?.let { p -> assertTrue(what, (l.strip || !p.strip) && (l.tools || !p.tools) && (l.note || !p.note)) }
                last = l
            }
            assertTrue("$scale: all of it in the end", last!!.note)
        }
    }

    @Test fun thePartsComeOneByOneAtTheOrdinarySize() {
        fun at(room: Float) = typedLayout(room, WRITE_STRIP, 1f).let { listOf(it.strip, it.tools, it.note) }
        assertEquals(listOf(false, false, false), at(211f))
        assertEquals(listOf(true, false, false), at(212f))
        assertEquals(listOf(true, false, false), at(299f))
        assertEquals(listOf(true, true, false), at(300f))
        assertEquals(listOf(true, true, true), at(336f))
    }

    @Test fun aLongTextIsCutBetweenTwoLines() {
        assertEquals("it fits", 80, wholeLines(80, text = 40, air = 28, line = 20))
        assertEquals("two lines and the air", 68, wholeLines(80, text = 100, air = 28, line = 20))
        assertEquals("never less than one", 48, wholeLines(40, text = 100, air = 28, line = 20))
        assertEquals("not laid out yet", 80, wholeLines(80, text = 100, air = 28, line = 0))
    }

    /** The same as it is laid out: the rows stand whole over one another, and there is nothing to scroll where they fit. */
    @Test fun noRowIsCutInTheLayout() {
        val st = typing(1)
        ui { st.playhead = 1.4f }
        fun top(tag: String) = rule.onNodeWithTag(tag).fetchSemanticsNode().positionInRoot.y
        fun end(tag: String) = top(tag) + rule.onNodeWithTag(tag).fetchSemanticsNode().size.height
        for (scale in listOf(1f, 1.3f, 2f)) for (room in listOf(180, 215, 250, 305, 340, 385)) {
            ui { large = scale; tall = room }
            val l = typedLayout(room.toFloat(), WRITE_STRIP, scale)
            val what = "$room dp at $scale: $l"
            val foot = room * rule.density.density
            assertEquals(what, l.tools, has("captionTimes"))
            if (!l.strip) { assertTrue("$what: none of the timeline", top("placementStrip") >= foot - 1f); continue }
            assertTrue("$what: the lane is whole", end("captionLaneHead") <= foot + 1f)
            assertTrue("$what: the text over it", end("captionTextBox") <= top("placementStrip") + 1f)
            if (l.tools) assertTrue("$what: the keys between them", top("captionTimes") >= end("captionTextBox") - 1f && end("captionTimes") <= top("placementStrip") + 1f)
            val scroll = rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and hasAnyDescendant(hasTestTag("captionTextBox")))
                .fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
            assertEquals("$what: nothing to scroll", 0f, scroll.maxValue(), 3f)
        }
    }

    @Test fun keysWithoutRoomAreInTheMenu() {
        tall = 230
        val st = typing(1)
        ui { st.playhead = 1.4f }
        assertFalse(has("captionTimes"))
        tap("captionWriteMore")
        assertFalse("the timeline shows its own", has("captionMenuMagnet"))
        assertTrue(has("captionMenuSetEnd"))
        assertFalse("plus is in the head", has("captionMenuNew"))
        focused()
        choose("captionMenuSetStart")
        assertEquals(listOf("trim 1 true"), st.engine.log)
    }

    @Test fun theMagnetIsInTheMenuWhenTheTimelineIsAway() {
        tall = 180
        val st = typing(1)
        val on = st.writeMagnet
        tap("captionWriteMore")
        choose("captionMenuMagnet")
        assertEquals(!on, st.writeMagnet)
        focused()
    }

    /** Every key of the head whole within the screen, beside the others. */
    private fun checkHead(tags: List<String>) {
        val dp = rule.density.density
        val width = rule.activity.resources.displayMetrics.widthPixels.toFloat()
        for (scale in listOf(1f, 1.15f, 1.3f, 2f)) {
            ui { large = scale }
            var from = 0f
            for (tag in tags) {
                val n = rule.onNodeWithTag(tag).fetchSemanticsNode()
                val x = n.positionInRoot.x
                assertTrue("$tag at $scale: beside the one before", x >= from - 1f)
                assertTrue("$tag at $scale: as large as a finger", n.size.width >= 48 * dp - 1f && n.size.height >= 48 * dp - 1f)
                from = x + n.size.width
            }
            assertTrue("at $scale: within the screen", from <= width)
        }
    }

    @Config(qualifiers = "sv-w320dp-h640dp-xxhdpi")
    @Test fun onANarrowScreenPlusIsInTheMenu() {
        val st = typing(1)
        assertFalse(has("captionNewAfter"))
        checkHead(listOf("captionCancel", "captionPrev", "captionNext", "captionWriteMore", "captionDone"))
        tap("captionWriteMore")
        choose("captionMenuNew")
        assertEquals(3f, st.captionWrite.draft!!.start, 1e-4f)
        focused("captionDraftText")
    }

    @Config(qualifiers = "sv-w360dp-h760dp-xxhdpi")
    @Test fun from360PlusIsInTheHead() {
        typing(1)
        checkHead(listOf("captionCancel", "captionPrev", "captionNext", "captionNewAfter", "captionWriteMore", "captionDone"))
    }

    private fun ready(): EditorState {
        val st = state()
        st.captions = st.captions.map { if (it.id == 1L) it.copy(text = "Ett ord") else it }
        st.captionWrite.showProject(st, "A")
        panel(st.apply { openCaptionWrite(this, 1, keyboard = true); keyboard(true) })
        ui { st.playhead = 1.4f }
        return st
    }
    private fun press(tag: String) {
        rule.onNodeWithTag(tag).assertIsEnabled().performClick()
        rule.waitForIdle()
    }
    private fun stopped(change: (EditorState) -> Unit) {
        val st = ready()
        st.engine.hold = true
        press("captionSetStart")
        assertEquals(emptyList<String>(), st.engine.sent)
        ui { change(st) }
        ui { st.engine.answer() }
        assertEquals(emptyList<String>(), st.engine.sent)
    }

    @Test fun startSendsDelta() {
        val st = ready()
        press("captionSetStart")
        assertEquals(listOf("trim 1 true 40"), st.engine.sent)
    }
    @Test fun endSendsDelta() {
        val st = ready()
        press("captionSetEnd")
        assertEquals(listOf("trim 1 false -60"), st.engine.sent)
    }
    @Test fun splitUsesTimeOfPressAfterSave() {
        val st = ready()
        st.engine.hold = true
        write("Nytt ord")
        press("captionWriteSplit")
        assertEquals(emptyList<String>(), st.engine.sent)
        ui { st.playhead = 1.8f }
        ui { st.engine.answer() }
        assertEquals("Nytt ord", st.textOf(1))
        assertEquals(listOf("split 1 140"), st.engine.sent)
    }
    @Test fun refusedTextPreventsSplit() {
        val st = ready()
        st.engine.refuse = true
        st.engine.hold = true
        write("Nytt ord")
        press("captionWriteSplit")
        ui { st.engine.answer() }
        assertEquals("Ett ord", st.textOf(1))
        assertEquals(emptyList<String>(), st.engine.sent)
    }
    @Test fun changedTimeStopsTrim() = stopped { st ->
        st.captions = st.captions.map { if (it.id == 1L) it.copy(end = 1.8f) else it }
    }
    @Test fun changedTextStopsTrim() = stopped { st ->
        st.captions = st.captions.map { if (it.id == 1L) it.copy(text = "Annat ord") else it }
    }
    @Test fun changedSelectionStopsTrim() = stopped { st -> st.selectedCaption = 2 }

    @Test fun changedProjectStopsLateAnswer() = pendingTrimAcrossProjects(false)
    @Test fun reopeningTheOriginalProjectStopsLateAnswer() = pendingTrimAcrossProjects(true)

    private fun pendingTrimAcrossProjects(reopen: Boolean) {
        val st = ready()
        st.engine.hold = true
        press("captionSetStart")
        ui {
            assertTrue(st.captionWrite.showProject(st, "B"))
            st.editingCaption = false
        }
        if (reopen) ui { assertTrue(st.captionWrite.showProject(st, "A")) }
        ui { assertTrue(openCaptionWrite(st, 1, keyboard = true)) }
        assertEquals(1L, st.selectedCaption)
        assertTrue(st.editingCaption)
        ui { st.engine.answer() }
        assertEquals(emptyList<String>(), st.engine.sent)
    }
}
