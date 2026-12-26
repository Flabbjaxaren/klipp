package se.gendut.klipp

import android.widget.Magnifier
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/** A keyboard seen in a panel on its own, as [WriteMotion] is told of it: there it takes no room of the panel's. */
internal fun EditorState.keyboard(up: Boolean) =
    writeMotion.follow(KeyboardInsets(now = { 0 }, goal = { 0 }, seen = { up }, floating = { up }), null)

/**
 * The text field's magnifier, never put on the screen. Robolectric gives its window no surface, and taking that window
 * away then fails in Android's own code. Without a window the real dismiss and update have nothing to do; the touches
 * and the focus are the real ones.
 */
@Implements(Magnifier::class)
class UnshownMagnifier {
    /** The other show ends up here too. */
    @Suppress("UNUSED_PARAMETER")
    @Implementation
    fun show(sourceCenterX: Float, sourceCenterY: Float, magnifierCenterX: Float, magnifierCenterY: Float) {}
}

/** Write opens, closes and makes room for the keyboard in one move, laid out once. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class WriteMotionTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val a = UiCaption(1, 0.5f, 2f, "Hej och välkommen", track = 10)
    private fun state() = EditorState().apply {
        captions = listOf(a); playhead = 1f
        props = FakeProps().apply { tracks = listOf(CaptionTrackUi(10, "Tal", 1, true)) }
    }
    private fun ui(block: () -> Unit) { rule.runOnUiThread(block); rule.waitForIdle() }
    /** One frame with the clock held. What was changed must have reached Compose first (see [ui]), or the frame shows nothing of it. */
    private fun frame() { rule.mainClock.advanceTimeByFrame(); rule.waitForIdle() }
    private fun node(tag: String) = rule.onNodeWithTag(tag).fetchSemanticsNode()
    private fun there(tag: String) = rule.onAllNodes(androidx.compose.ui.test.hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()

    // ---------------------------------------------------------------- the numbers

    private fun Keyboard.to(now: Int, goal: Int, floating: Boolean = false) = next(now, goal, now > 0 || floating, floating)

    @Test fun theWayGoesOnFromWhereItIs() {
        val up = Keyboard().to(0, 900)
        assertEquals(listOf(0f, 0.25f, 1f, 1f), listOf(0, 225, 900, 1000).map { up.way(it) })
        // turned round halfway, and round again
        val down = up.to(450, 0)
        assertEquals("no jump", up.way(450), down.way(450), 0f)
        assertEquals(0.25f, down.way(225), 0f)
        val again = down.to(225, 900)
        assertEquals("no jump", down.way(225), again.way(225), 0f)
        assertEquals(1f, again.way(900), 0f)
        // there; then it grows, and shrinks: the layout is all the way there and stays
        val there = up.to(900, 900)
        assertTrue(there.arrived)
        for (goal in listOf(1000, 700)) for (now in listOf(700, 900, 1000)) assertEquals(1f, there.to(900, goal).way(now), 0f)
        assertEquals("told to go nowhere else, it stays", 1f, there.way(400), 0f)
        // floating: nothing to follow, at once – and docked to floating keeps the layout
        assertEquals(1f, Keyboard().to(0, 0, floating = true).way(0), 0f)
        val loose = there.to(900, 0, floating = true)
        assertEquals(listOf(1f, 1f, 1f), listOf(900, 400, 0).map { loose.way(it) })
        // the phone's animations off: there at once
        assertTrue(Keyboard().to(900, 900).let { it.arrived && it.way(900) == 1f })
        assertTrue("nothing new is the same object", there.to(900, 900) === there)
    }

    /** What the page has and what it has left are the same height at every step, both ways, also as the picture is still moving. */
    @Test fun thePanelsFinalHeightIsKnownFromTheFirstFrame() {
        val total = 2000
        val rows = intArrayOf(151, 37, 157)
        val end = 500.4f
        val type = 360.6f
        // (whole px, as laid out: not one off at any step)
        for (now in listOf(500.4f, 571.3f, 640f)) for (i in 0..900) {
            val f = i / 900f
            val page = total - writePicture(f, now, type) - rows.sumOf { steppedHeight(it, f) }
            assertEquals("up at $i", total - 361, page + writeRest(true, f, now, end, type, rows))
            assertEquals("down at $i", total - 500 - rows.sum(), page + writeRest(false, f, now, end, type, rows))
        }
    }

    /** The same place for the same keyboard, up and down: it is carried once it is reached, and never covered. */
    @Test fun theTimelineIsCarriedByTheKeyboard() {
        for (keys in listOf(900, 200)) {
            var last = 0
            for (now in 0..keys step 10) {
                val over = writeStripOver(now, keys, typed = 264, rest = 546, f = now / keys.toFloat())
                assertTrue("$keys/$now: over the keyboard", now == 0 || over >= now + 264)
                if (keys == 900) assertTrue("one way only", over >= last)
                last = over
            }
            assertEquals("$keys: where it was", 546, writeStripOver(0, keys, 264, 546, 0f))
            assertEquals("$keys: right over the keys", keys + 264, writeStripOver(keys, keys, 264, 546, 1f))
        }
        assertEquals("a floating keyboard moves nothing", 546, writeStripOver(0, 0, 264, 546, 1f))
    }

    // ---------------------------------------------------------------- on the edit page

    private val ime = mutableIntStateOf(0)
    private val goal = mutableIntStateOf(0)

    private val floating = androidx.compose.runtime.mutableStateOf(false)
    private val insets = KeyboardInsets(now = { ime.intValue }, goal = { goal.intValue },
        seen = { ime.intValue > 0 || floating.value }, floating = { floating.value })

    /** The edit page under what the app puts above it. Only the phone's insets are changed here: what follows from them is the app's. */
    private fun page(st: EditorState, bar: Int = 84): EditorState {
        st.writeMotion.page = true
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) {
            FollowKeyboard(st.writeMotion, "portrait", insets)
            val real = androidx.compose.ui.platform.LocalFocusManager.current
            val counted = androidx.compose.runtime.remember(real) {
                object : androidx.compose.ui.focus.FocusManager by real {
                    override fun clearFocus(force: Boolean) { calls += "clear"; real.clearFocus(force) }
                }
            }
            val keys = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
            val countedKeys = androidx.compose.runtime.remember(keys) {
                object : androidx.compose.ui.platform.SoftwareKeyboardController {
                    override fun show() { keys?.show() }
                    override fun hide() { calls += "hide"; keys?.hide() }
                }
            }
            androidx.compose.runtime.CompositionLocalProvider(LocalBarSpace provides bar.dp, androidx.compose.ui.platform.LocalFocusManager provides counted,
                androidx.compose.ui.platform.LocalSoftwareKeyboardController provides countedKeys) {
                EditPage(st, Tool.SELECT, {}, Toaster())
            }
        } } }
        rule.waitForIdle()
        return st
    }
    /** What the [page] has asked for, in order: "hide" the keyboard, "clear" the focus. */
    private val calls = ArrayList<String>()

    /** What is seen of Write in one frame. [strip], [stripTall]: which timeline it is, and how high (another number: made anew). */
    private data class Seen(val field: Float, val fieldEnd: Float, val lane: Float, val laneEnd: Float, val tall: Int, val typing: Boolean, val track: Float,
                            val strip: Int, val stripTall: Int)
    private fun look(): Seen {
        val field = node("captionTextBox")
        val lane = node("captionLaneHead")
        val strip = node("placementStrip")
        return Seen(field.positionInRoot.y, field.positionInRoot.y + field.size.height, lane.positionInRoot.y, lane.positionInRoot.y + lane.size.height,
            node("captionInspector").size.height, there("captionDone"), if (there("capTrackPicker")) node("capTrackPicker").boundsInRoot.height else 0f,
            strip.id, strip.size.height)
    }

    /**
     * One frame as the phone makes it: composed with the insets as they were, then they change, and only then it is laid
     * out. The held clock composes; what is changed after that reaches layout alone until the next frame.
     */
    private fun frameWith(now: Int, to: Int = goal.intValue): Seen {
        rule.mainClock.advanceTimeByFrame()
        rule.runOnUiThread {
            goal.intValue = to; ime.intValue = now
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        }
        rule.waitForIdle()
        return look()
    }

    /** [frames] in a row: no part leaps, none is cut, and what Write is changes once. */
    private fun checkMove(frames: List<Seen>, step: Int, bottom: Float, keys: List<Int>) {
        for ((i, s) in frames.withIndex()) {
            assertTrue("$i: the TXT lane is whole over the keyboard: $s", s.laneEnd <= bottom - keys[i] + 1f)
            assertTrue("$i: the text ends over the timeline: $s", s.fieldEnd <= s.lane + 1f)
            if (i == 0) continue
            val p = frames[i - 1]
            for ((what, d) in listOf("the text" to s.field - p.field, "its end" to s.fieldEnd - p.fieldEnd, "the timeline" to s.lane - p.lane))
                assertTrue("$i: $what leaps $d px: $p → $s", kotlin.math.abs(d) <= step)
        }
        assertTrue("once: ${frames.map { it.typing }}", frames.zipWithNext().count { (a, b) -> a.typing != b.typing } <= 1)
        assertTrue("one height each way: ${frames.map { it.tall }}", frames.map { it.tall }.zipWithNext().count { (a, b) -> a != b } <= 1)
    }

    /** The insets change between composition and layout, both ways: no frame in between shows the other layout, or half of each. */
    @Test fun noFrameIsLaidOutHalfway() {
        val st = page(state())
        ui { openCaptionWrite(st, 1, keyboard = false) }
        val bottom = rule.onRoot().fetchSemanticsNode().size.height.toFloat()
        rule.mainClock.autoAdvance = false
        val before = look()
        assertTrue(before.track > 0f)
        val tops = (0..900 step 30).toList()
        val up = listOf(before) + tops.map { frameWith(it, 900) }
        checkMove(up, step = 75, bottom = bottom, keys = listOf(0) + tops)
        repeat(3) { frameWith(900) }
        val typed = look()
        assertTrue(typed.typing && typed.track == 0f)
        assertFalse("the tabs are away", there("capsPart:write"))
        // right over the keys, with the row under the lane that a panel this high has room for – as high as without them
        assertEquals("the timeline's end", bottom - 900 - WRITE_SOUND * rule.density.density, typed.laneEnd, 1f)
        assertEquals("the same timeline, as high", before.strip to before.stripTall, typed.strip to typed.stripTall)
        assertEquals("all the way", 1, up.map { it.strip to it.stripTall }.distinct().size)
        val back = tops.reversed()
        val down = listOf(typed) + back.map { frameWith(it, 0) }
        checkMove(down, step = 75, bottom = bottom, keys = listOf(900) + back)
        repeat(3) { frameWith(0) }
        assertEquals("as it was", before, look())
        assertTrue("the tabs are back", there("capsPart:write"))
    }

    /**
     * 140 dp over the keys: the text is whole, the timeline is the same one all the time – partly under the keyboard, and
     * scrolled up over it with its magnet. Scrolled, it goes back with the keyboard without a leap.
     */
    @Config(qualifiers = "sv-w360dp-h640dp-xxhdpi")
    @Test fun onAVeryLowScreenTheTextIsWholeAndTheTimelineIsScrolledUp() {
        // (the tip is there without the keyboard only)
        AppPrefs.resetTips(rule.activity)
        val st = page(state())
        ui { openCaptionWrite(st, 1, keyboard = false) }
        assertTrue(there("captionWriteTip"))
        veryLow()
    }

    /** The same with the playhead in another caption: a reason under the keys while typing, nothing without. */
    @Config(qualifiers = "sv-w360dp-h640dp-xxhdpi")
    @Test fun onAVeryLowScreenTheLineUnderTheKeysMovesNothingAtOnce() {
        AppPrefs.setTipSeen(rule.activity, WRITE_TIP)
        val st = page(state().apply { captions = listOf(a, UiCaption(2, 3f, 5f, "Vi ses igen", track = 10)) })
        ui { openCaptionWrite(st, 1, keyboard = false) }
        ui { st.playhead = 3.5f }
        assertFalse(there("captionEdgeWhy") || there("captionWriteTip"))
        assertEquals("the open caption stays", 1L, st.selectedCaption)
        veryLow()
        assertEquals("and with the keyboard up and down", 1L, st.selectedCaption)
        assertFalse(there("captionEdgeWhy") || there("captionWriteTip"))
    }

    /** The keyboard up to 140 dp from the top, scrolled to the end, and the keyboard down again. */
    private fun veryLow() {
        val dp = rule.density.density
        val bottom = rule.onRoot().fetchSemanticsNode().size.height.toFloat()
        val keys = (bottom - 140 * dp).toInt()
        rule.mainClock.autoAdvance = false
        val before = look()
        val tops = (0 until keys step 50).toList() + keys
        val frames = arrayListOf(before)
        for (now in tops) frames += frameWith(now, keys)
        repeat(3) { frames += frameWith(keys) }
        val typed = frames.last()
        assertTrue("the text is whole over the keys: $typed", typed.field >= 52 * dp - 1f && typed.fieldEnd <= bottom - keys + 1f)
        assertTrue("the lane isn't", typed.laneEnd > bottom - keys)
        // scrolled to the end
        rule.mainClock.autoAdvance = true
        val scroller = rule.onNode(androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsProperties.VerticalScrollAxisRange) and
            androidx.compose.ui.test.hasAnyDescendant(androidx.compose.ui.test.hasTestTag("captionSetStart"))).fetchSemanticsNode()
        ui { scroller.config[androidx.compose.ui.semantics.SemanticsActions.ScrollBy].action!!(0f, 5000f) }
        val scrolled = look()
        assertTrue("the lane is whole over the keys: $scrolled", scrolled.laneEnd <= bottom - keys + 1f)
        val magnet = node("write:magnet")
        assertTrue("and the magnet, under the head", magnet.positionInRoot.y >= 52 * dp - 1f && magnet.positionInRoot.y + magnet.size.height <= bottom - keys + 1f)
        rule.mainClock.autoAdvance = false
        val down = arrayListOf(scrolled)
        for (now in tops.reversed()) down += frameWith(now, 0)
        repeat(3) { down += frameWith(0) }
        assertEquals("as it was", before, look())
        for (way in listOf(frames, down)) {
            assertEquals("one timeline, one height", 1, way.map { it.strip to it.stripTall }.distinct().size)
            for ((i, p) in way.zipWithNext().withIndex()) {
                assertTrue("$i: the timeline leaps: $p", kotlin.math.abs(p.second.lane - p.first.lane) <= 110)
                assertTrue("$i: the text leaps: $p", kotlin.math.abs(p.second.field - p.first.field) <= 110)
            }
        }
    }

    /** Done, Cancel and Back alike: the keyboard is put away with the focus kept, and the text let go of once, when it is wholly down. */
    @Test fun theFocusIsLetGoOfOnceTheKeyboardIsDown() {
        val st = page(state())
        for (key in listOf("captionDone", "captionCancel", null)) {
            val asked = if (key == null) emptyList() else listOf("hide")
            ui { openCaptionWrite(st, 1, keyboard = true) }
            rule.onNodeWithTag("captionText").assertIsFocused()
            ui { goal.intValue = 900 }
            ui { ime.intValue = 900 }
            calls.clear()
            if (key != null) { rule.onNodeWithTag(key).performClick(); rule.waitForIdle() }
            assertEquals("$key", asked, calls)
            rule.onNodeWithTag("captionText").assertIsFocused()
            ui { goal.intValue = 0 }
            for (now in listOf(600, 300, 1)) {
                ui { ime.intValue = now }
                assertEquals("$key: on its way at $now", asked, calls)
                rule.onNodeWithTag("captionText").assertIsFocused()
            }
            ui { ime.intValue = 0 }
            assertEquals("$key: down", asked + "clear", calls)
            rule.onNodeWithTag("captionText").assertIsNotFocused()
        }
    }

    /** One that floats takes no room: it is down when it is out of sight. */
    @Test fun aFloatingKeyboardIsPutAwayBeforeTheFocusIsLetGoOf() {
        val st = page(state())
        ui { openCaptionWrite(st, 1, keyboard = true) }
        ui { floating.value = true }
        calls.clear()
        rule.onNodeWithTag("captionDone").performClick()
        rule.waitForIdle()
        assertEquals(listOf("hide"), calls)
        rule.onNodeWithTag("captionText").assertIsFocused()
        ui { floating.value = false }
        assertEquals(listOf("hide", "clear"), calls)
        rule.onNodeWithTag("captionText").assertIsNotFocused()
    }

    /** Typed on keys of its own there is nothing to put away: Done lets go of the text at once. */
    @Test fun withoutAKeyboardOnTheScreenDoneLetsGoAtOnce() {
        val e = Late()
        e.type("Ett")
        calls.clear()
        rule.onNodeWithTag("captionDone").performClick()
        rule.waitForIdle()
        assertEquals(listOf("clear"), calls)
        assertEquals(listOf("Ett"), e.saved)
        rule.onNodeWithTag("captionText").assertIsNotFocused()
    }

    /**
     * Done, and one tap on the text with the keyboard halfway down. Once in a test only: a second tap in the same place, as
     * close in the test's time, may be taken for a double tap – that chooses a word and is no press of its own.
     */
    private fun tappedOnTheWayDown(): Late {
        val (e, cursor) = touchedOnTheWayDown { click(it) }
        assertTrue("one tap, on the text: $cursor", cursor.collapsed && cursor.start in 5..6)
        return e
    }

    /** Done, and [touch] on the c of "och" with the keyboard halfway down; with what is selected after it. */
    private fun touchedOnTheWayDown(touch: TouchInjectionScope.(Offset) -> Unit): Pair<Late, TextRange> {
        val e = Late()
        e.up()
        calls.clear()
        rule.onNodeWithTag("captionDone").performClick()
        ui { goal.intValue = 0 }
        ui { ime.intValue = 450 }
        val text = rule.onNodeWithTag("captionText")
        // on a letter in the middle of a word: the field's own middle is beside the text, and the cursor stands after it
        val letter = 5
        val laid = ArrayList<TextLayoutResult>()
        text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(laid) }
        val at = laid.single().getBoundingBox(letter).center
        text.performTouchInput { touch(at) }
        rule.waitForIdle()
        return e to selected()
    }
    private fun selected(): TextRange = node("captionText").config[SemanticsProperties.TextSelectionRange]

    /** A word held as the keyboard leaves: it stays selected, with the focus, when the keyboard is down – that time, and not the next. */
    @Config(shadows = [UnshownMagnifier::class])
    @Test fun aWordHeldKeepsTheFocusAsTheKeyboardGoesDown() {
        val (e, word) = touchedOnTheWayDown { longClick(it) }
        assertEquals("the word held", TextRange(4, 7), word)
        ui { ime.intValue = 0 }
        assertEquals(listOf("hide"), calls)
        rule.onNodeWithTag("captionText").assertIsFocused()
        assertEquals("still selected", word, selected())
        // the selection is an old one the next time
        e.up(); e.down()
        assertEquals(listOf("hide", "clear"), calls)
        rule.onNodeWithTag("captionText").assertIsNotFocused()
    }

    /** What was selected before Done or Cancel holds nothing: the text is let go of as ever. */
    @Test fun anOldSelectionDoesNotKeepTheFocus() {
        val st = page(state())
        for (key in listOf("captionDone", "captionCancel")) {
            ui { openCaptionWrite(st, 1, keyboard = true) }
            ui { goal.intValue = 900 }
            ui { ime.intValue = 900 }
            rule.onNodeWithTag("captionText").performSemanticsAction(SemanticsActions.SetSelection) { it(4, 7, true) }
            rule.waitForIdle()
            assertEquals(TextRange(4, 7), selected())
            calls.clear()
            rule.onNodeWithTag(key).performClick()
            ui { goal.intValue = 0 }
            ui { ime.intValue = 450 }
            rule.onNodeWithTag("captionText").assertIsFocused()
            ui { ime.intValue = 0 }
            assertEquals(key, listOf("hide", "clear"), calls)
            rule.onNodeWithTag("captionText").assertIsNotFocused()
        }
    }

    /** The text tapped as the keyboard leaves, and the keyboard turns round: the focus is kept. */
    @Config(shadows = [UnshownMagnifier::class])
    @Test fun theTextTappedKeepsTheFocusAsTheKeyboardTurnsRound() {
        val e = tappedOnTheWayDown()
        e.up()
        assertEquals("turned round", listOf("hide"), calls)
        rule.onNodeWithTag("captionText").assertIsFocused()
    }

    /** The same when the keyboard first goes all the way down – that time, and not the next. */
    @Config(shadows = [UnshownMagnifier::class])
    @Test fun theTextTappedKeepsTheFocusAsTheKeyboardFirstGoesDown() {
        val e = tappedOnTheWayDown()
        ui { ime.intValue = 0 }
        assertEquals("the phone hasn't answered the tap yet", listOf("hide"), calls)
        rule.onNodeWithTag("captionText").assertIsFocused()
        // that tap is no longer counted the next time
        e.up(); e.down()
        assertEquals(listOf("hide", "clear"), calls)
        rule.onNodeWithTag("captionText").assertIsNotFocused()
    }

    /** Done, and the keyboard turned round on its way out: Cancel then goes back to what Done saved, not to what was before. */
    @Test fun cancelAfterATurnedKeyboardGoesBackToWhatDoneSaved() {
        val e = Late()
        e.up(); e.type("Ett")
        rule.onNodeWithTag("captionDone").performClick()
        ui { goal.intValue = 0 }
        ui { ime.intValue = 450 }
        e.up(); e.type("Två")
        rule.onNodeWithTag("captionCancel").performClick()
        rule.waitForIdle()
        e.shows("Ett")
        e.down()
        e.answer()
        assertEquals("Ett", e.st.captions.single().text)
        assertEquals(null, e.st.captionWrite.unfinished)
    }

    /** What the keyboard still sends on its way out is saved before the text is let go of. */
    @Test fun whatComesAsTheKeyboardLeavesIsSaved() {
        val e = Late()
        e.up(); e.type("Ett")
        rule.onNodeWithTag("captionDone").performClick()
        ui { goal.intValue = 0 }
        ui { ime.intValue = 450 }
        e.type("Ett till")
        ui { ime.intValue = 0 }
        assertEquals(listOf("Ett", "Ett till"), e.saved)
        assertFalse("not laid out as unsaved", there("captionDone"))
        e.answer()
        assertEquals("Ett till", e.st.captions.single().text)
        assertEquals(null, e.st.captionWrite.unfinished)
    }

    /** Turned round twice on the way, the text keeps the focus and nothing leaps. */
    @Test fun aKeyboardTurnedRoundGoesOnFromWhereItIs() {
        val st = page(state())
        ui { openCaptionWrite(st, 1, keyboard = true) }
        val bottom = rule.onRoot().fetchSemanticsNode().size.height.toFloat()
        rule.mainClock.autoAdvance = false
        val keys = ArrayList<Int>()
        val frames = ArrayList<Seen>()
        fun go(from: Int, to: Int, goal: Int) {
            for (now in if (to > from) from..to step 30 else from downTo to step 30) { frames += frameWith(now, goal); keys += now }
        }
        go(0, 450, 900)
        rule.onNodeWithTag("captionText").assertIsFocused()
        go(450, 210, 0)
        go(210, 900, 900)
        for (i in 1 until frames.size) {
            assertTrue("$i: the timeline", kotlin.math.abs(frames[i].lane - frames[i - 1].lane) <= 75)
            assertTrue("$i: the text", kotlin.math.abs(frames[i].field - frames[i - 1].field) <= 75)
            assertTrue("$i: over the keyboard", frames[i].laneEnd <= bottom - keys[i] + 1f)
        }
        repeat(3) { frameWith(900) }
        assertTrue(st.typingInPanel && !st.writeMotion.moving)
    }

    /** Up from the start, grown by a row of its own, floated and docked again: the text's field is the same one throughout. */
    @Test fun aKeyboardAlreadyUpOneThatGrowsAndOneThatFloats() {
        val st = state()
        goal.intValue = 800; ime.intValue = 800
        page(st)
        ui { openCaptionWrite(st, 1, keyboard = true) }
        assertTrue(st.typingInPanel)
        assertFalse("there from the start", there("capsPart:write"))
        rule.onNodeWithTag("captionText").assertIsFocused()
        ui { goal.intValue = 900 }
        assertEquals("the rows stay away", 1f, st.writeMotion.fraction(), 0f)
        ui { ime.intValue = 900 }
        ui { floating.value = true; goal.intValue = 0 }
        assertTrue("floating is typing too", st.typingInPanel)
        ui { ime.intValue = 0 }
        assertTrue(there("captionDone"))
        assertFalse(there("capsPart:write"))
        rule.onNodeWithTag("captionText").assertIsFocused()
        ui { floating.value = false }
        assertFalse(st.typingInPanel)
        assertTrue(there("capsPart:write"))
    }

    /** A bar the phone makes higher with its keyboard is the keyboard's, not the page's; turned, the page's is measured anew. */
    @Test fun theBarsRoomIsTheOneWithoutTheKeyboard() {
        val m = state().writeMotion.apply { page = true }
        var under = 60
        val k = KeyboardInsets(now = { ime.intValue }, goal = { goal.intValue }, under = { under })
        m.follow(k, "portrait")
        assertEquals(60, m.under("portrait", 0))
        under = 140; goal.intValue = 900
        m.follow(k, "portrait"); ime.intValue = 900; m.follow(k, "portrait")
        assertEquals(60, m.under("portrait", 140))
        assertEquals("not measured yet", 33, m.under("turned", 33))
        m.follow(k, "turned")
        assertEquals(140, m.under("turned", 0))
    }

    /** The text typed is saved as the keyboard goes: Write doesn't stand as unsaved until the engine has answered. */
    @Test fun aTextTypedGoesWithoutASecondLayout() {
        val answers = ArrayList<() -> Unit>()
        val st = state()
        st.props = object : PropsBackend by FakeProps().apply({ tracks = listOf(CaptionTrackUi(10, "Tal", 1, true)) }) {
            override fun setCaptionText(id: Long, text: String, session: Any?) {
                answers += { st.captions = st.captions.map { if (it.id == id) it.copy(text = text) else it } }
            }
            override fun afterCaptionEdits(done: () -> Unit) { answers += done }
        }
        page(st)
        ui { openCaptionWrite(st, 1, keyboard = true) }
        ui { goal.intValue = 900 }
        ui { ime.intValue = 900 }
        rule.onNodeWithTag("captionText").performTextReplacement("Hej")
        ui { goal.intValue = 0 }
        assertFalse("laid out as saved at once", there("captionDone"))
        assertTrue(there("capTrackPicker"))
        ui { ime.intValue = 0 }
        val waiting = look()
        assertEquals("still guarded", 1L, st.captionWrite.unfinished)
        ui { answers.toList().forEach { it() } }
        assertEquals("Hej", st.captions.single().text)
        assertEquals(waiting, look())
        assertEquals(null, st.captionWrite.unfinished)
    }

    /**
     * The keyboard up again before the engine has answered the first time: that answer says nothing of the text typed
     * since – come while it is up, or after. The new text is saved as the keyboard goes, and Write doesn't stand as unsaved.
     */
    @Test fun aLateAnswerIsNotTakenForTheNextOnes() {
        val answers = ArrayList<() -> Unit>()
        val saved = ArrayList<String>()
        val st = state()
        st.props = object : PropsBackend by FakeProps().apply({ tracks = listOf(CaptionTrackUi(10, "Tal", 1, true)) }) {
            override fun setCaptionText(id: Long, text: String, session: Any?) {
                saved += text
                answers += { st.captions = st.captions.map { if (it.id == id) it.copy(text = text) else it } }
            }
            override fun afterCaptionEdits(done: () -> Unit) { answers += done }
        }
        page(st)
        fun up() { ui { goal.intValue = 900 }; ui { ime.intValue = 900 } }
        fun down() { ui { goal.intValue = 0 }; ui { ime.intValue = 0 } }
        fun type(text: String) { rule.onNodeWithTag("captionText").performTextReplacement(text); rule.waitForIdle() }
        /** What the engine has been asked so far, answered. */
        fun answer(asked: List<() -> Unit>) { ui { asked.forEach { it() } }; answers.removeAll(asked) }
        ui { openCaptionWrite(st, 1, keyboard = true) }
        // up and down with nothing typed: there is an answer to wait for all the same
        up(); down()
        val first = answers.toList()
        assertEquals(1, first.size)
        // it comes after the second time is over
        up(); type("Två"); down()
        assertEquals("Två", saved.last())
        answer(first)
        assertEquals("the second is still on its way", 1L, st.captionWrite.unfinished)
        assertFalse("not laid out as unsaved", there("captionDone"))
        val second = answers.toList()
        // the second comes while the keyboard is up a third time
        up(); type("Tre")
        answer(second)
        assertTrue(there("captionDone"))
        down()
        assertEquals("saved as the keyboard goes", "Tre", saved.last())
        assertFalse(there("captionDone"))
        answer(answers.toList())
        assertEquals("Tre", st.captions.single().text)
        assertEquals(null, st.captionWrite.unfinished)
        assertFalse(there("captionDone"))
    }

    /** Write with an engine that answers only when it is told to, in the order it was asked. */
    private inner class Late {
        val answers = ArrayList<() -> Unit>()
        val saved = ArrayList<String>()
        /** Texts the engine says no to. */
        val refused = HashSet<String>()
        val st = state()
        init {
            st.props = object : PropsBackend by FakeProps().apply({ tracks = listOf(CaptionTrackUi(10, "Tal", 1, true)) }) {
                override fun setCaptionText(id: Long, text: String, session: Any?) {
                    saved += text
                    answers += { if (text !in refused) set(text.replace("\r\n", "\n")) }
                }
                override fun afterCaptionEdits(done: () -> Unit) { answers += done }
            }
            page(st)
            ui { openCaptionWrite(st, 1, keyboard = true) }
        }
        fun set(text: String) { st.captions = st.captions.map { if (it.id == 1L) it.copy(text = text) else it } }
        fun up() { ui { goal.intValue = 900 }; ui { ime.intValue = 900 } }
        fun down() { ui { goal.intValue = 0 }; ui { ime.intValue = 0 } }
        fun type(text: String) { rule.onNodeWithTag("captionText").performTextReplacement(text); rule.waitForIdle() }
        /** What the engine has been asked so far, answered; [then] comes before anything is composed. */
        fun answer(asked: List<() -> Unit> = answers.toList(), then: () -> Unit = {}) { ui { asked.forEach { it() }; then() }; answers.removeAll(asked) }
        fun shows(text: String) { rule.onNodeWithTag("captionText").assertTextEquals(text) }
        /** "Ett" typed and saved, then "Två": the engine has answered neither. What it was asked the first time is returned. */
        fun ettThenTwo(): List<() -> Unit> {
            up(); type("Ett"); down()
            val first = answers.toList()
            up(); type("Två"); down()
            assertEquals(listOf("Ett", "Två"), saved)
            return first
        }
    }

    /** Two texts on their way: the first one's landing leaves the second in the field, still guarded, until it has landed too. */
    @Test fun anEarlierSaveLandingLeavesTheNewerTextInTheField() {
        val e = Late()
        val first = e.ettThenTwo()
        e.answer(first)
        assertEquals("Ett", e.st.captions.single().text)
        e.shows("Två")
        assertEquals("the second is still on its way", 1L, e.st.captionWrite.unfinished)
        assertFalse("not laid out as unsaved", there("captionDone"))
        e.answer()
        assertEquals("Två", e.st.captions.single().text)
        e.shows("Två")
        assertEquals(null, e.st.captionWrite.unfinished)
        assertFalse(there("captionDone"))
        // undo and redo from here on are the project's: the field follows
        for (text in listOf("Ett", "Två", "Hej och välkommen")) { ui { e.set(text) }; e.shows(text) }
        assertEquals(null, e.st.captionWrite.unfinished)
    }

    /** An undo right behind the save, before a frame has shown it, is an undo and no refusal. */
    @Test fun anUndoInTheSameFrameAsTheAnswerIsFollowed() {
        val e = Late()
        e.ettThenTwo()
        e.answer { e.set("Ett") }
        e.shows("Ett")
        assertEquals(null, e.st.captionWrite.unfinished)
    }

    /** The newer text refused, both answers in one frame: it stays in the field, as unsaved, until the project's text is another. */
    @Test fun aRefusedNewerTextStaysAsUnsaved() {
        val e = Late().apply { refused += "Två" }
        e.ettThenTwo()
        e.answer()
        assertEquals("Ett", e.st.captions.single().text)
        e.shows("Två")
        assertEquals(1L, e.st.captionWrite.unfinished)
        assertTrue("shown as unsaved", there("captionDone"))
        ui { e.set("Hej och välkommen") }
        e.shows("Hej och välkommen")
        assertEquals(null, e.st.captionWrite.unfinished)
    }

    /** Cancel goes back to what the field had as the keyboard came up, also when that text is still on its way. */
    @Test fun cancelGoesBackToATextStillOnItsWay() {
        val e = Late()
        e.up(); e.type("Ett"); e.down()
        e.up(); e.type("Två")
        rule.onNodeWithTag("captionCancel").performClick()
        rule.waitForIdle()
        e.shows("Ett")
        e.down()
        e.answer()
        assertEquals("Ett", e.st.captions.single().text)
        e.shows("Ett")
        assertEquals(null, e.st.captionWrite.unfinished)
    }

    /** The engine keeps line ends its own way: the field takes them over. */
    @Test fun theFieldTakesOverTheEnginesLineEnds() {
        val e = Late()
        e.up(); e.type("Ett\r\nTvå"); e.down()
        e.answer()
        assertEquals("Ett\nTvå", e.st.captions.single().text)
        e.shows("Ett\nTvå")
        assertEquals(null, e.st.captionWrite.unfinished)
    }

    /** With large text the hint in an empty new line is higher than the field's least height: the way ends at that height too. */
    @Test fun aNewLinesFieldEndsAsHighAsItsHint() {
        val st = state()
        st.writeMotion.page = true
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) {
            FollowKeyboard(st.writeMotion, "portrait", insets)
            androidx.compose.runtime.CompositionLocalProvider(
                LocalBarSpace provides 84.dp,
                androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(rule.density.density, 2f),
            ) { EditPage(st, Tool.SELECT, {}, Toaster()) }
        } } }
        ui { startCaptionDraft(st, CaptionSlot(4f, 2f, null), 10) }
        ui { goal.intValue = 900 }
        for (now in 100..800 step 100) ui { ime.intValue = now }
        ui { ime.intValue = 899 }
        assertTrue("still on its way", st.writeMotion.moving)
        val almost = node("captionDraftText").size.height
        ui { ime.intValue = 900 }
        assertFalse(st.writeMotion.moving)
        assertEquals(almost.toFloat(), node("captionDraftText").size.height.toFloat(), 3f)
    }

    /** Right before the keyboard is there the field is as high as when it is, and on the way back too: one line, two, and more than it shows. */
    @Test fun theFieldEndsAsHighAsItsTextIs() {
        val way = androidx.compose.runtime.mutableFloatStateOf(0f)
        val text = androidx.compose.runtime.mutableStateOf("Hej")
        val room = WriteTextRoom(200.dp) { way.floatValue }
        val props = FakeProps()
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize()) { androidx.compose.runtime.key(text.value) {
            CaptionTextField(a.copy(text = text.value), props, room = room)
        } } } }
        for (t in listOf("Hej", "Hej\nhej", "Hej\nhej\nhej\nhej\nhej")) {
            ui { way.floatValue = 0f; text.value = t }
            assertEquals("$t: the room", 200 * rule.density.density, node("captionTextBox").size.height.toFloat(), 1f)
            // (many frames on the way: whatever the field is given must not come back as the text's height)
            for (i in 1..9) ui { way.floatValue = i / 10f }
            ui { way.floatValue = 0.9999f }
            val almost = node("captionTextBox").size.height
            ui { way.floatValue = 1f }
            assertEquals("$t: no leap at the end", almost.toFloat(), node("captionTextBox").size.height.toFloat(), 1f)
            ui { way.floatValue = 0.9999f }
            assertEquals("$t: nor on the way back", almost.toFloat(), node("captionTextBox").size.height.toFloat(), 1f)
        }
    }

    /** Edit: Write stands there at once and takes the focus; Done: gone at once, nothing left over the timeline to touch. */
    @Test fun writeIsThereAtOnceAndGoneAtOnce() {
        val st = page(state())
        rule.mainClock.autoAdvance = false
        ui { openCaptionWrite(st, 1, keyboard = true) }
        repeat(3) { frame() }
        assertTrue(there("captionInspector"))
        rule.onNodeWithTag("captionText").assertIsFocused()
        rule.mainClock.advanceTimeBy(500)
        rule.waitForIdle()
        assertEquals("nothing holds it open", null, st.captionWrite.unfinished)
        ui { closeCaptionWrite(st) }
        assertFalse("Done was taken", st.captionWriteShown)
        repeat(3) { frame() }
        assertFalse("no picture of it on the way out", there("captionInspector"))
        // and in again, at once
        ui { openCaptionWrite(st, 1, keyboard = false) }
        repeat(3) { frame() }
        assertTrue(there("captionInspector"))
    }

    /** Pulled down it slides on out with the height it had; opened again meanwhile it starts anew. */
    @Test fun pulledDownItKeepsItsHeightAndCanBeOpenedAgain() {
        val st = page(state())
        ui { openCaptionWrite(st, 1, keyboard = false) }
        val height = node("captionInspector").size.height
        rule.mainClock.autoAdvance = false
        ui { st.captionWrite.pulled = true; closeCaptionWrite(st) }
        repeat(3) { frame() }
        assertEquals(height, node("captionInspector").size.height)
        val round = st.captionWrite.round
        rule.runOnUiThread { openCaptionWrite(st, 1, keyboard = false) }
        assertEquals(round + 1, st.captionWrite.round)
        assertFalse(st.captionWrite.pulled)
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        assertTrue(there("captionInspector"))
        ui { closeCaptionWrite(st) }
        assertFalse(there("captionInspector"))
    }

    /** Sideways, and on the page on its own, the keyboard is the page's: nothing here moves. */
    @Test fun withoutThePortraitPageNothingMoves() {
        val st = state().apply { openCaptionWrite(this, 1, keyboard = false) }
        val m = st.writeMotion
        m.now = { 400 }
        m.follow(KeyboardInsets(now = { 400 }, goal = { 900 }), null)
        assertTrue("typing all the same", st.typingInPanel)
        assertFalse(m.on)
        assertEquals(0f, m.fraction(), 0f)
        assertEquals(0, m.rest())
        assertEquals(0, m.monitorShift())
        assertEquals("the page makes the room", WriteRoom(typing = true, keys = 0), m.room)
        assertFalse("and the picture's size waits for nothing", m.moving)
    }

    // ---------------------------------------------------------------- the picture's surface

    private val measured = androidx.compose.runtime.mutableStateOf(IntSize.Zero)
    private val given = ArrayList<IntSize>()

    /** The monitor's size as [settledSizes] gives it on, with the clock held; Write is open and its keyboard down. */
    private fun sizes(): WriteMotion {
        val m = state().apply { openCaptionWrite(this, 1, keyboard = false) }.writeMotion
        m.page = true
        rule.mainClock.autoAdvance = false
        rule.setContent {
            FollowKeyboard(m, "portrait", insets)
            androidx.compose.runtime.LaunchedEffect(Unit) { settledSizes({ measured.value }, m) { given += it } }
        }
        pass(50)
        assertEquals("not measured yet", emptyList<IntSize>(), given)
        size(500)
        pass(50)
        assertEquals("the first at once", listOf(IntSize(900, 500)), given)
        given.clear()
        return m
    }
    private fun size(h: Int) = ui { measured.value = IntSize(900, h) }
    private fun pass(ms: Long) { rule.mainClock.advanceTimeBy(ms); rule.waitForIdle() }

    /** A slow frame on the way, and turned round halfway: one size, when the keyboard has arrived. */
    @Test fun thePictureGetsOneSizeWhenTheKeyboardHasArrived() {
        sizes()
        ui { goal.intValue = 900 }
        for (now in 100..500 step 100) { ui { ime.intValue = now }; size(500 - now / 10); pass(16) }
        pass(400)
        assertEquals("a slow frame is no arrival", emptyList<IntSize>(), given)
        ui { goal.intValue = 0 }
        for (now in 400 downTo 200 step 100) { ui { ime.intValue = now }; size(500 - now / 10); pass(16) }
        ui { goal.intValue = 900 }
        for (now in 300..900 step 100) { ui { ime.intValue = now }; size(500 - now / 10); pass(16) }
        assertEquals("not before it stands still", emptyList<IntSize>(), given)
        pass(200)
        assertEquals(listOf(IntSize(900, 410)), given)
    }

    /** The animations off, a floating keyboard, the monitor's handle: as before, a tenth of a second after the last change. */
    @Test fun withoutAMovingKeyboardTheSizeComesAsBefore() {
        sizes()
        ui { goal.intValue = 900; ime.intValue = 900 }
        size(410)
        pass(50)
        assertEquals(emptyList<IntSize>(), given)
        pass(100)
        assertEquals(listOf(IntSize(900, 410)), given)
    }

    /** Turned on its side midway the keyboard is no longer Write's; and one that never says it has arrived holds nothing for good. */
    @Test fun thePictureNeverWaitsForGood() {
        val m = sizes()
        ui { goal.intValue = 900; ime.intValue = 300 }
        size(470)
        pass(300)
        assertEquals(emptyList<IntSize>(), given)
        ui { m.page = false }
        pass(50)
        assertEquals("turned", listOf(IntSize(900, 470)), given)
        ui { m.page = true }
        size(460)
        pass(MONITOR_STILL_MS + KEYS_HOLD_MS + 100)
        assertEquals("stuck", listOf(IntSize(900, 470), IntSize(900, 460)), given)
    }
}
