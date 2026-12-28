package se.gendut.klipp

import android.widget.Magnifier
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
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

    /** The same place for the same keyboard, up and down: on its way from the first step to the last, and never covered. */
    @Test fun theTimelineIsCarriedByTheKeyboard() {
        for (keys in listOf(900, 200)) {
            var last = 0
            for (now in 0..keys step 10) {
                val over = writeStripOver(now, keys, typed = 264, rest = 546, f = now / keys.toFloat())
                assertTrue("$keys/$now: over the keyboard", now == 0 || over >= now + 264)
                assertEquals("$keys/$now: evenly all the way", 546 + (keys + 264 - 546) * now / keys.toFloat(), over.toFloat(), 1f)
                if (keys == 900) assertTrue("one way only", over >= last)
                last = over
            }
            assertEquals("$keys: where it was", 546, writeStripOver(0, keys, 264, 546, 0f))
            assertEquals("$keys: right over the keys", keys + 264, writeStripOver(keys, keys, 264, 546, 1f))
        }
        assertEquals("a floating keyboard moves nothing", 546, writeStripOver(0, 0, 264, 546, 1f))
        assertEquals("nor one that has been docked", 546, writeStripOver(0, 900, 264, 546, 1f))
        // up already, and told to grow or shrink: from where it is, with the keyboard
        for (keys in listOf(1000, 700)) assertEquals("no leap to $keys", 900 + 264, writeStripOver(900, keys, 264, 546, 1f))
        // a very low screen: less of it is seen without the keyboard than with it
        for (now in 10..900 step 10) assertTrue("low, $now", writeStripOver(now, 900, 264, 100, now / 900f) >= now + 264)
    }

    /** The bars' room under the page holds nothing up: the keyboard takes room of the page from its first step to its last. */
    @Test fun theBarsRoomGoesAlongTheWay() {
        val m = state().apply { openCaptionWrite(this, 1, keyboard = false) }.writeMotion.apply { page = true }
        val k = KeyboardInsets(now = { ime.intValue }, goal = { goal.intValue }, under = { 60 })
        m.now = k.now
        var time = 0L
        fun step(now: Int) { ime.intValue = now; time += 16_000_000L; m.follow(k, "portrait", time) }
        step(0)
        for ((to, way) in listOf(900 to (0..900 step 90).toList(), 0 to (900 downTo 0 step 90).toList())) {
            goal.intValue = to
            for (now in way) {
                step(now)
                assertEquals("to $to at $now", now * 840 / 900f, m.covered().toFloat(), 1f)
                assertTrue("never less than it covers", m.covered() >= now - 60)
            }
        }
    }

    // ---------------------------------------------------------------- on the edit page

    private val ime = mutableIntStateOf(0)
    private val goal = mutableIntStateOf(0)

    private val floating = androidx.compose.runtime.mutableStateOf(false)
    /** The phone's animations are off. */
    private val still = androidx.compose.runtime.mutableStateOf(false)
    private val insets = KeyboardInsets(now = { ime.intValue }, goal = { goal.intValue },
        seen = { ime.intValue > 0 || floating.value }, floating = { floating.value }, still = { still.value })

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
    private fun frameWith(now: Int, to: Int = goal.intValue, bar: Int = bars.intValue): Seen {
        rule.mainClock.advanceTimeByFrame()
        rule.runOnUiThread {
            goal.intValue = to; ime.intValue = now; bars.intValue = bar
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

    /**
     * A move whose insets say nothing of the way there, or little: the same end, with no leap on any frame, one way only,
     * and the head changed once and not on the first frame. (At its quickest the move takes a seventh of the way a frame.)
     * [ways]: how far (0..1) the layout is on each of the [frames]. The timeline is as far on its own way on every one of
     * them: it neither waits for the keyboard nor stops before the rest does.
     */
    private fun checkSmooth(frames: List<Seen>, ways: List<Float>, up: Boolean, what: String) {
        val sign = if (up) -1 else 1
        assertEquals("$what: from one end to the other", if (up) 0f to 1f else 1f to 0f, ways.first() to ways.last())
        assertTrue("$what: more than a few steps: $ways", ways.distinct().size > 8)
        for ((i, p) in ways.zipWithNext().withIndex())
            assertTrue("$what $i: one way, a little at a time: $p", (p.first - p.second) * sign in 0f..0.16f)
        val typed = minOf(frames.first().lane, frames.last().lane)
        val rest = maxOf(frames.first().lane, frames.last().lane)
        assertTrue("$what: the timeline itself in more than a few steps: ${frames.map { it.lane }}", frames.map { it.lane }.distinct().size > 8)
        for ((i, s) in frames.withIndex())
            assertEquals("$what $i: the timeline is as far on its way as the rest", rest + (typed - rest) * ways[i], s.lane, 1f)
        for ((i, p) in frames.zipWithNext().withIndex()) {
            val d = (p.second.lane - p.first.lane) * sign
            assertTrue("$what $i: the timeline leaps $d px", d <= 150)
            assertTrue("$what $i: it goes back $d px", d >= -2)
            assertTrue("$what $i: the text leaps: $p", kotlin.math.abs(p.second.field - p.first.field) <= 90)
        }
        val turns = frames.zipWithNext().withIndex().filter { (_, p) -> p.first.typing != p.second.typing }.map { it.index }
        assertEquals("$what: the head changes once", 1, turns.size)
        assertTrue("$what: on the way, not as it begins: $turns", turns.single() > 3)
    }

    /** The insets stand still all the way, stop after a tenth of it, or give the end alone. */
    @Test fun insetsThatSayNothingOfTheWayGiveTheSameMove() {
        val st = page(state())
        ui { openCaptionWrite(st, 1, keyboard = false) }
        rule.mainClock.autoAdvance = false
        val before = look()
        var typed: Seen? = null
        val ways = listOf<Pair<String, (Int) -> Float>>(
            "still" to { _: Int -> 0f }, "stopped" to { i: Int -> minOf(i * 0.03f, 0.1f) }, "the end alone" to { _: Int -> 1f })
        for ((what, way) in ways) {
            val up = arrayListOf(look())
            val upWays = arrayListOf(st.writeMotion.fraction())
            for (i in 0 until 36) { up += frameWith((900 * way(i)).toInt(), 900); upWays += st.writeMotion.fraction() }
            checkSmooth(up, upWays, true, "$what, up")
            assertFalse("$what: there without the insets", st.writeMotion.moving)
            repeat(3) { frameWith(900) }
            assertEquals("$what: the late end moves nothing", up.last(), look())
            typed = typed ?: look()
            assertEquals("$what: the same place", typed, look())

            val down = arrayListOf(look())
            val downWays = arrayListOf(st.writeMotion.fraction())
            for (i in 0 until 36) { down += frameWith((900 * (1 - way(i))).toInt(), 0); downWays += st.writeMotion.fraction() }
            checkSmooth(down, downWays, false, "$what, down")
            repeat(3) { frameWith(0) }
            assertEquals("$what: as it was", before, look())
        }
    }

    /** Turned round halfway with insets that stand still: on from where it is, and there. */
    @Test fun aMoveOfItsOwnTurnsRoundWhereItIs() {
        val st = page(state())
        ui { openCaptionWrite(st, 1, keyboard = false) }
        rule.mainClock.autoAdvance = false
        val before = look()
        val frames = arrayListOf(before)
        repeat(10) { frames += frameWith(0, 900) }
        assertTrue("on its way", st.writeMotion.moving && st.writeMotion.fraction() in 0.1f..0.95f)
        repeat(36) { frames += frameWith(0, 0) }
        for ((i, p) in frames.zipWithNext().withIndex())
            assertTrue("$i: the timeline leaps: $p", kotlin.math.abs(p.second.lane - p.first.lane) <= 150)
        assertEquals("up and down, no more", 1, frames.map { it.lane }.zipWithNext { a, b -> b - a }.filter { kotlin.math.abs(it) > 2f }
            .zipWithNext().count { (a, b) -> a * b < 0 })
        assertFalse(st.writeMotion.moving)
        assertEquals("as it was", before, look())
    }

    /** The layout is there before the phone says that its keyboard is: the text is let go of when the phone says so. */
    @Test fun theFocusWaitsForTheKeyboardItselfNotForTheLayout() {
        val e = Late()
        e.up()
        calls.clear()
        rule.onNodeWithTag("captionDone").performClick()
        ui { goal.intValue = 0 }
        assertFalse("laid out without it", e.st.writeMotion.moving)
        assertEquals(listOf("hide"), calls)
        rule.onNodeWithTag("captionText").assertIsFocused()
        ui { ime.intValue = 0 }
        assertEquals(listOf("hide", "clear"), calls)
    }

    /** The phone's animations off: no way there at all. */
    @Test fun withoutAnimationsItIsThereAtOnce() {
        val st = page(state())
        ui { openCaptionWrite(st, 1, keyboard = false) }
        still.value = true
        rule.mainClock.autoAdvance = false
        val before = look()
        frameWith(900, 900)
        repeat(2) { frameWith(900) }
        assertFalse(st.writeMotion.moving)
        assertEquals(1f, st.writeMotion.fraction(), 0f)
        assertTrue(look().typing)
        frameWith(0, 0)
        repeat(2) { frameWith(0) }
        assertEquals("as it was", before, look())
    }

    /** Edit right from the timeline: its own tools go with the panel's way in, a little on each frame, and Write's tabs are never there. */
    @Test fun theTimelinesToolsLeaveWithThePanelsWayIn() {
        val st = page(state())
        assertTrue(there("tool:menu"))
        rule.mainClock.autoAdvance = false
        ui { openCaptionWrite(st, 1, keyboard = true) }
        val gone = ArrayList<Float>()
        val tall = HashSet<Int>()
        repeat(30) {
            frame()
            gone += st.writeMotion.rowGone()
            assertFalse("Write's tabs", there("capsPart:write"))
            assertFalse("the tools aren't pressed on their way out", there("tool:menu"))
            if (there("captionInspector")) tall += node("captionInspector").size.height
        }
        assertTrue("not at once: $gone", gone.count { it > 0f && it < 1f } > 5)
        assertTrue("one way: $gone", gone.zipWithNext().all { (a, b) -> b >= a })
        assertEquals(1f, gone.last(), 0f)
        assertEquals("the panel is as high all the way: $tall", 1, tall.size)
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

    // ---- the smallest phone with the text at 2× (as reproduced on an AVD, where the keyboard leaves Write about 145 dp)

    private fun top(tag: String) = node(tag).positionInRoot.y
    private fun end(tag: String) = node(tag).let { it.positionInRoot.y + it.size.height }
    /** What is scrolled in Write, [field] in it. */
    private fun scroller(field: String) = rule.onNode(androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and
        androidx.compose.ui.test.hasAnyDescendant(androidx.compose.ui.test.hasTestTag(field))).fetchSemanticsNode().config
    private fun scrolled(field: String) = scroller(field)[SemanticsProperties.VerticalScrollAxisRange].value()
    private fun scrollToTheEnd(field: String) = ui { scroller(field)[SemanticsActions.ScrollBy].action!!(0f, 5000f) }

    /** The text's [field] stands right under the head, whole, and nothing over the keys ([keys]: their top) is cut into. */
    private fun atHome(what: String, field: String, keys: Float) {
        val dp = rule.density.density
        assertEquals("$what: at the very start of the scroll", 0f, scrolled(field), 0f)
        assertTrue("$what: under the head: ${top(field)} < ${end("captionTypedHead")}", top(field) >= end("captionTypedHead") - 1f)
        // (the new line's tag is within the field's own air, 5 dp over and under; the other's is on the box that is seen)
        val air = if (field == "captionDraftText") 5 * dp else 0f
        assertTrue("$what: whole over the keys: ${end(field) + air} > $keys", end(field) + air <= keys + 1f)
        assertTrue("$what: with room for a line", node(field).size.height + 2 * air >= 48 * dp - 1f)
        assertTrue("$what: the timeline isn't over it: ${top("placementStrip")}", top("placementStrip") >= keys - 1f)
        if (there("captionPosition")) assertTrue("$what: the position is whole or not there", end("captionPosition") <= keys + 1f)
    }

    /**
     * The keyboard comes up to [room] dp from the top, and on its way Write is scrolled to its end, as the text's own way
     * into view did it on the phone: a scroll left there hid the field above the head. It must be at its place all the same
     * when the keyboard is there; the timeline is still scrolled up by hand, and stays; the [next] text is at its place too.
     */
    private fun typedAtHome(field: String, room: Int, next: () -> Unit) {
        val dp = rule.density.density
        val bottom = rule.onRoot().fetchSemanticsNode().size.height.toFloat()
        val keys = (bottom - room * dp).toInt()
        rule.mainClock.autoAdvance = false
        fun step(now: Int) {
            rule.mainClock.advanceTimeByFrame()
            rule.runOnUiThread { goal.intValue = keys; ime.intValue = now; androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications() }
            rule.waitForIdle()
        }
        val late = keys * 7 / 10
        for (now in 0 until late step 50) step(now)
        scrollToTheEnd(field)
        var most = 0f
        for (now in late until keys step 20) { step(now); most = maxOf(most, scrolled(field)) }
        assertTrue("it was scrolled away on the way: $most", most > 10 * dp)
        step(keys)
        rule.mainClock.autoAdvance = true
        rule.mainClock.advanceTimeBy(1000)
        rule.waitForIdle()
        atHome("the keyboard is up", field, bottom - keys)

        scrollToTheEnd(field)
        rule.mainClock.advanceTimeBy(1000)
        rule.waitForIdle()
        assertTrue("the timeline is scrolled up over the keys by hand, and stays: ${end("captionLaneHead")} > ${bottom - keys}",
            end("captionLaneHead") <= bottom - keys + 1f)
        assertEquals("the lane is as high as ever", 60 * dp, node("captionLaneHead").size.height.toFloat(), 2f)
        assertTrue("enough of the head is left to scroll it down by: ${top("placementStrip")}",
            top("placementStrip") >= top("captionTypedHead") + WRITE_HEAD_LEFT * dp - 1f)
        ui(next)
        rule.mainClock.advanceTimeBy(1000)
        rule.waitForIdle()
        atHome("the next text", field, bottom - keys)
    }

    private fun newLineAtHome(room: Int) {
        AppPrefs.setTipSeen(rule.activity, WRITE_TIP)
        val st = page(state())
        ui { startCaptionDraft(st, CaptionSlot(4f, 2f, null), 10) }
        assertEquals("", st.captionDraft)
        typedAtHome("captionDraftText", room) { startCaptionDraft(st, CaptionSlot(8f, 2f, null), 10) }
        rule.onNodeWithTag("captionDraftText").assertIsFocused()
    }

    @Config(qualifiers = "sv-w320dp-h640dp-xxhdpi", fontScale = 2.0f)
    @Test fun aNewLinesEmptyFieldIsSeenOverTheKeysOnTheSmallestPhoneWithLargeText() = newLineAtHome(145)

    /** Lower still: the position has no room, the field has. */
    @Config(qualifiers = "sv-w320dp-h640dp-xxhdpi", fontScale = 2.0f)
    @Test fun aNewLinesFieldGoesBeforeItsPosition() {
        newLineAtHome(125)
        assertFalse("the position", there("captionPosition"))
        assertFalse("the arrow to the caption before still works", node("captionPrev").config.contains(SemanticsProperties.Disabled))
    }

    @Config(qualifiers = "sv-w320dp-h640dp-xxhdpi", fontScale = 2.0f)
    @Test fun aCaptionsTextIsSeenOverTheKeysOnTheSmallestPhoneWithLargeText() {
        AppPrefs.setTipSeen(rule.activity, WRITE_TIP)
        val b = UiCaption(2, 3f, 5f, "Vi ses igen", track = 10)
        val st = page(state().apply { captions = listOf(a, b) })
        ui { openCaptionWrite(st, 1, keyboard = true) }
        typedAtHome("captionTextBox", 145) { goToCaption(st, b) }
        assertEquals(2L, st.selectedCaption)
        rule.onNodeWithTag("captionText").assertIsFocused()
    }

    /** Without the keyboard, in a panel as low as there: a line of the text over the timeline (20 dp of its box were), which is scrolled up. */
    @Config(qualifiers = "sv-w320dp-h380dp-xxhdpi", fontScale = 2.0f)
    @Test fun aLineOfTheTextIsSeenInALowPanelWithLargeText() {
        AppPrefs.setTipSeen(rule.activity, WRITE_TIP)
        val st = page(state())
        ui { openCaptionWrite(st, 1, keyboard = false) }
        val dp = rule.density.density
        val seen = (top("placementStrip") - top("captionTextBox")) / dp
        assertTrue("a line and the air in its box: $seen dp", seen >= 56f)
        scrollToTheEnd("captionTextBox")
        assertTrue("the lane is scrolled up", end("captionLaneHead") <= rule.onRoot().fetchSemanticsNode().size.height + 1f)
    }

    /** Scrolled up, the timeline goes over the head's foot only over the keyboard, and only as far as its rows need. */
    @Test fun theHeadGivesWayOnlyToRowsThatHaveNoRoom() {
        fun top(at: Int, lift: Int, rows: Int = 88, way: Float = 1f) = stripTop(at, lift, head = 52, rows = rows, keep = 32, way = way)
        assertEquals("not scrolled", 125, top(at = 125, lift = 0))
        assertEquals("on its way up", 85, top(at = 125, lift = 40))
        assertEquals("whole over the keys", 125 - 88, top(at = 125, lift = 88))
        assertEquals("room enough: right under the head", 52, top(at = 140, lift = 88))
        assertEquals("and no higher than it was lifted", 57, top(at = 145, lift = 88))
        assertEquals("the head is never wholly covered", 32, top(at = 100, lift = 88))
        assertEquals("without the keyboard never over the head", 52, top(at = 125, lift = 88, way = 0f))
        assertEquals("nor where its rows have their room", 52, top(at = 125, lift = 88, rows = 0))
        val back = (0..10).map { top(at = 125, lift = 88, way = 1f - it / 10f) }
        assertTrue("no leap as the keyboard goes: $back", back.zipWithNext().all { (a, b) -> b - a in 0..2 })
    }

    /** What the timeline leaves without the keyboard: as ever at the ordinary sizes, the higher rows counted in with large text. */
    @Test fun largeTextsHigherRowsAreCountedIn() {
        for (scale in listOf(1f, 1.3f)) for (track in listOf(0f, WRITE_TRACK)) {
            assertEquals(WRITE_TEXT_MIN + WRITE_TEXT_AIR, restBody(track, scale, simple = false), 0f)
            assertEquals(WRITE_HEAD, restHeadSeen(WRITE_HEAD, typing = false, scale), 0f)
        }
        assertEquals("the text alone", 72f, restBody(0f, 2f, simple = false), 0f)
        assertEquals("the track's row over it", 120f, restBody(WRITE_TRACK, 2f, simple = false), 0f)
        assertEquals(68f, restHeadSeen(WRITE_HEAD, typing = false, 2f), 0f)
        assertEquals("keys only", WRITE_HEAD_TYPING, restHeadSeen(WRITE_HEAD_TYPING, typing = true, 2f), 0f)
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
            androidx.compose.ui.test.hasAnyDescendant(androidx.compose.ui.test.hasTestTag("captionTextBox"))).fetchSemanticsNode()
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
        // (frame by frame: insets left standing are gone on for without them)
        rule.mainClock.autoAdvance = false
        ui { goal.intValue = 900 }
        frame()
        for (now in 100..800 step 100) { ui { ime.intValue = now }; frame() }
        ui { ime.intValue = 899 }
        frame()
        assertTrue("still on its way", st.writeMotion.moving)
        val almost = node("captionDraftText").size.height
        ui { ime.intValue = 900 }
        repeat(3) { frame() }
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

    @Test fun theWholeSheetRisesFromBelowTheTimelineWithoutBouncing() {
        val st = page(state())
        rule.mainClock.autoAdvance = false
        ui { openCaptionWrite(st, 1, keyboard = false) }
        val tops = mutableListOf<Float>()
        repeat(30) {
            frame()
            if (there("captionInspector")) tops += node("captionInspector").positionInRoot.y
        }
        val height = node("captionInspector").size.height
        assertTrue("starts below the timeline: $tops", tops.first() - tops.last() > height / 2)
        assertTrue("single direction: $tops", tops.zipWithNext().all { (a,b) -> b <= a + 1 })
        assertEquals(tops.last(), tops[tops.lastIndex - 2])
        assertTrue(there("sheet:done"))
    }

    @Test fun directEditShowsOneHeaderFromFocusRequestUntilTheKeysArrive() {
        val st = page(state())
        rule.mainClock.autoAdvance = false
        ui { openCaptionWrite(st, 1, keyboard = true) }
        repeat(24) {
            frame()
            if (there("captionInspector")) {
                assertTrue("edit actions on frame $it", there("captionDone"))
                assertFalse("no intermediate Write actions", there("sheet:done"))
                assertFalse("no flashing tabs", there("capsPart:write"))
                assertFalse("no flashing picker", there("capTrackPicker"))
            }
        }
        rule.onNodeWithTag("captionText").assertIsFocused()
        for (now in 0..900 step 90) {
            assertTrue(frameWith(now, 900).typing)
            assertFalse(there("capsPart:write"))
        }
        repeat(3) { frameWith(900) }
        for (now in 900 downTo 0 step 90) frameWith(now, 0)
        repeat(4) { frame() }
        assertFalse(there("captionDone"))
        assertTrue(there("sheet:done"))
        assertTrue(there("capsPart:write"))
        assertTrue(there("capTrackPicker"))
    }

    /** What is seen of Write as it slides out, measured from its own top: the same on every frame. */
    private data class Going(val tall: Int, val field: Int, val lane: Int, val text: String, val typing: Boolean, val tracks: Boolean)
    private fun going(field: String = "captionText"): Pair<Float, Going> {
        val panel = node("captionInspector")
        val top = panel.positionInRoot.y
        fun at(tag: String) = Math.round(node(tag).positionInRoot.y - top)
        return top to Going(panel.size.height, at(field), at("captionLaneHead"),
            node(field).config[SemanticsProperties.EditableText].text, there("captionTypedHead"), there("capTrackPicker"))
    }
    private fun press(tag: String) = rule.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick)
    /** Write opened without the keyboard, all the way up, with the clock held from here on. */
    private fun standing(st: EditorState, from: CaptionsPart? = null) {
        rule.mainClock.autoAdvance = false
        ui { openCaptionWrite(st, 1, keyboard = false, from = from) }
        rule.mainClock.advanceTimeBy(500); rule.waitForIdle()
    }
    /** Closed just now: down it goes, evenly, with [was] in it, and is cleared away. */
    private fun checkDown(what: String, was: Pair<Float, Going>, field: String = "captionText") {
        val way = arrayListOf(was)
        var gone = -1
        for (i in 0 until 30) {
            frame()
            if (there("captionInspector")) { assertEquals("$what: never back", -1, gone); way += going(field) } else if (gone < 0) gone = i
        }
        val tops = way.map { it.first }
        assertTrue("$what: as long as the monitor's $WRITE_ENTER_MS ms: gone on frame $gone", gone in 17..23)
        for ((i, s) in way.withIndex()) assertEquals("$what: the same content on frame $i", was.second, s.second)
        assertTrue("$what: one way, no leap: $tops", tops.zipWithNext().all { (a, b) -> b - a in -1f..was.second.tall / 4f })
        assertTrue("$what: all the way down: $tops", tops.last() - tops.first() > was.second.tall * 0.8f)
    }

    /** Done and Back to the timeline: down the way it came, with all that it showed. */
    @Test fun doneAndBackTakeItDownWithWhatItShowed() {
        val st = page(state())
        for ((what, leave) in listOf<Pair<String, () -> Unit>>("Done" to { press("sheet:done") }, "Back" to { ui { captionWriteBack(st) } })) {
            standing(st)
            val was = going()
            assertTrue(was.second.tracks && !was.second.typing)
            leave()
            assertFalse("$what: closed at once", st.captionWriteShown)
            checkDown(what, was)
        }
    }

    /** Opened from a part of the captions sheet Done takes it down to the timeline just the same, and asks for no sheet. */
    @Test fun doneTakesItDownAlsoWhenItCameFromTheSheet() {
        val asked = ArrayList<AddAction>()
        val st = page(state().apply { onAddAction = { asked += it } })
        for (part in CaptionsPart.entries.filter { it != CaptionsPart.WRITE }) {
            standing(st, from = part)
            val was = going()
            press("sheet:done")
            assertFalse("$part: closed at once", st.captionWriteShown)
            checkDown("$part", was)
        }
        assertEquals(emptyList<AddAction>(), asked)
    }

    /** Let go of, and changed in the project, while it goes down: neither is seen in it. */
    @Test fun whatChangesMeanwhileIsNotSeenOnTheWayOut() {
        val st = page(state())
        standing(st)
        val was = going().second
        press("sheet:done")
        repeat(3) { frame() }
        ui { st.captions = listOf(a.copy(text = "Något annat")) }
        frame()
        assertEquals("another text", was, going().second)
        ui { st.clearSelection() }
        frame()
        assertEquals("nothing selected", was, going().second)
    }

    /** A new line thrown away is seen until it is out of sight, and isn't in the editor any more. */
    @Test fun aNewLineThrownAwayGoesDownWithItsText() {
        val st = page(state())
        rule.mainClock.autoAdvance = false
        ui { startCaptionDraft(st, CaptionSlot(4f, 2f, null), 10); st.captionDraft = "Ny rad" }
        rule.mainClock.advanceTimeBy(500); rule.waitForIdle()
        val was = going("captionDraftText")
        ui { st.captionDraft = ""; closeCaptionWrite(st) }
        checkDown("a new line", was, "captionDraftText")
        assertEquals("", st.captionDraft)
        assertEquals(null, st.captionWrite.draft)
    }

    /** Nothing in it can be pressed on its way out, and Done once more does nothing. */
    @Test fun nothingIsPressedOnTheWayOut() {
        val st = page(state())
        standing(st)
        press("sheet:done")
        repeat(3) { frame() }
        val round = st.captionWrite.round
        for (tag in listOf("captionWritePlus", "captionText", "sheet:done")) {
            rule.onNodeWithTag(tag).performTouchInput { click() }
            rule.waitForIdle()
            assertFalse("$tag: stays closed", st.captionWriteShown || st.captionWrite.open || st.captionWrite.choosing)
        }
        rule.onNodeWithTag("captionText").assertIsNotFocused()
        press("sheet:done")
        repeat(30) { frame() }
        assertFalse(there("captionInspector"))
        assertEquals(round, st.captionWrite.round)
        assertEquals("the caption is still selected", 1L, st.selectedCaption)
    }

    /** A space typed last holds nothing up: it is saved once, as Write closes and not as it is cleared away. */
    @Test fun whatIsTypedLastIsSavedOnceOnTheWayOut() {
        val e = Late()
        rule.mainClock.advanceTimeBy(500); rule.waitForIdle()
        rule.mainClock.autoAdvance = false
        e.type("Hej och välkommen ")
        frame()
        assertEquals("not saved yet", emptyList<String>(), e.saved)
        val was = going().second
        assertTrue("typed on keys of its own", was.typing)
        ui { closeCaptionWrite(e.st) }
        assertFalse(e.st.captionWriteShown)
        repeat(3) { frame() }
        assertEquals(listOf("Hej och välkommen "), e.saved)
        rule.onNodeWithTag("captionText").assertIsNotFocused()
        assertEquals("the same head and text", was, going().second)
        rule.mainClock.advanceTimeBy(1500); rule.waitForIdle()
        assertFalse(there("captionInspector"))
        assertEquals("once", listOf("Hej och välkommen "), e.saved)
    }

    /** Opened again halfway down: one panel, up from where it is, that works. */
    @Test fun openedAgainOnTheWayOutItTurnsRound() {
        val st = page(state())
        standing(st)
        val (rest, was) = going()
        press("sheet:done")
        val tops = arrayListOf(rest)
        repeat(6) { frame(); tops += going().first }
        assertTrue("on its way: $tops", tops.last() - rest > was.tall / 10f)
        ui { openCaptionWrite(st, 1, keyboard = false) }
        // (going() finds one panel, or fails)
        repeat(60) { frame(); tops += going().first }
        assertTrue("no leap: $tops", tops.zipWithNext().all { (a, b) -> kotlin.math.abs(b - a) <= was.tall / 4f })
        assertEquals("where it was", rest, tops.last(), 1f)
        assertEquals(was, going().second)
        rule.onNodeWithTag("sheet:done").performTouchInput { click() }
        rule.waitForIdle()
        assertFalse("its keys are pressed again", st.captionWriteShown)
    }

    /** To the captions sheet, to a clip and to another project it is gone at once, also when it was on its way out. */
    @Test fun toAnotherPanelOrProjectItIsGoneAtOnce() {
        val asked = ArrayList<AddAction>()
        val st = page(state().apply { onAddAction = { asked += it } })
        ui { st.captionWrite.showProject(st, "a") }
        standing(st, from = CaptionsPart.STYLE)
        ui { captionWriteBack(st) }
        repeat(3) { frame() }
        assertEquals(listOf(AddAction.CAPTIONS), asked)
        assertFalse("the sheet takes over", there("captionInspector"))

        standing(st)
        ui { st.captionWrite.open = false; st.editingCaption = false }
        repeat(3) { frame() }
        assertFalse("closed by something else", there("captionInspector"))

        standing(st)
        press("sheet:done")
        repeat(3) { frame() }
        assertTrue("on its way", there("captionInspector"))
        ui { st.captionWrite.showProject(st, "b") }
        repeat(2) { frame() }
        assertFalse("nothing of the other project", there("captionInspector"))
    }

    /** The edit page (the first tab) with the app's row at the bottom: undo and redo, the dock and the selection's chip. */
    private fun docked(tab: () -> Float = { 0f }): EditorState {
        val st = state().apply { selectedCaption = 1; writeMotion.page = true }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) {
            // (as in the app: a page further away than the next one isn't composed)
            if (tab() < 1.1f) androidx.compose.runtime.CompositionLocalProvider(LocalBarSpace provides 84.dp) { EditPage(st, Tool.SELECT, {}, Toaster()) }
            androidx.compose.foundation.layout.Column(Modifier.align(androidx.compose.ui.Alignment.BottomStart)) {
                SelectionChip(st, tab)
                androidx.compose.foundation.layout.Row { UndoRedo(st, {}, {}); Dock(st, tab, emptyList(), Modifier.weight(1f)) }
            }
        } } }
        rule.waitForIdle()
        assertTrue("before Write", there("captionBar") && there("selectionChip"))
        return st
    }
    private fun noDock(what: String) {
        assertFalse("$what: the dock", there("dock") || there("captionBar"))
        assertFalse("$what: the chip", there("selectionChip") || there("selection:clear"))
        assertTrue("$what: undo and redo stay", there("undo") && there("redo"))
    }
    /** Frame by frame until the caption's dock is back: never while Write is there, and right after it. */
    private fun untilDock(what: String) {
        var without = 0
        for (i in 0 until 40) {
            frame()
            if (there("captionInspector")) noDock("$what, frame $i")
            else if (there("captionBar")) return
            else assertTrue("$what: the dock comes right after Write", ++without <= 3)
        }
        throw AssertionError("$what: the dock never came back")
    }

    /** The dock is gone with the first frame of Write, and fades in when Write is out of sight: after Done, Back and a pull. */
    @Test fun theDockWaitsUntilWriteIsOutOfSight() {
        val st = docked()
        for ((what, leave) in listOf<Pair<String, () -> Unit>>("Done" to { press("sheet:done") }, "Back" to { ui { captionWriteBack(st) } },
            "pulled" to { ui { st.captionWrite.pulled = true; closeCaptionWrite(st) } })) {
            rule.mainClock.autoAdvance = false
            ui { openCaptionWrite(st, 1, keyboard = false) }
            repeat(30) { frame(); noDock("$what, opening") }
            leave()
            repeat(3) { frame() }
            assertTrue("$what: on its way", there("captionInspector"))
            noDock("$what, on its way")
            untilDock(what)
            val first = node("dock").boundsInRoot.width
            rule.mainClock.advanceTimeBy(1500); rule.waitForIdle()
            assertTrue("$what: it grows and fades in, not at once", first < node("dock").boundsInRoot.width - 1f)
            assertTrue("$what: the chip too", there("selectionChip"))
        }
    }

    /** Write opened again as the dock is on its way in, or before it has begun: it is gone at once. */
    @Test fun writeOpenedAgainTakesTheDockAwayAtOnce() {
        val st = docked()
        rule.mainClock.autoAdvance = false
        for (halfway in listOf(true, false)) {
            ui { openCaptionWrite(st, 1, keyboard = false) }
            rule.mainClock.advanceTimeBy(500); rule.waitForIdle()
            press("sheet:done")
            if (halfway) repeat(6) { frame() } else { untilDock("closed"); repeat(2) { frame() } }
            ui { openCaptionWrite(st, 1, keyboard = false) }
            repeat(30) { frame(); noDock("opened again") }
            press("sheet:done")
            untilDock("and closed")
        }
    }

    /** Whatever takes Write away on its way out, the dock comes back: another tab, another project, closed from elsewhere. */
    @Test fun theDockIsNeverHiddenForGood() {
        val tab = androidx.compose.runtime.mutableFloatStateOf(0f)
        val st = docked { tab.floatValue }
        ui { st.captionWrite.showProject(st, "a") }
        rule.mainClock.autoAdvance = false
        fun open() { ui { openCaptionWrite(st, 1, keyboard = false) }; rule.mainClock.advanceTimeBy(500); rule.waitForIdle(); noDock("open") }
        fun leaving() { open(); press("sheet:done"); repeat(3) { frame() }; assertTrue(there("captionInspector")) }

        leaving()
        ui { tab.floatValue = 2f }
        repeat(3) { frame() }
        assertFalse(there("captionInspector"))
        assertTrue("the sound page's own dock", there("dock"))
        rule.mainClock.advanceTimeBy(1000); rule.waitForIdle()
        ui { tab.floatValue = 0f }
        untilDock("another tab and back")

        leaving()
        ui { st.captionWrite.showProject(st, "b") }
        untilDock("another project")

        open()
        ui { st.captionWrite.open = false; st.editingCaption = false }
        untilDock("closed from elsewhere")
        assertEquals("nothing left counted", 0, st.captionWrite.panels)
    }

    /** Edit: Write stands there at once and takes the focus; closed and opened again it is there too. */
    @Test fun writeIsThereAtOnceAndAgain() {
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
        repeat(30) { frame() }
        assertFalse("nothing left over the timeline", there("captionInspector"))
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

    // ---------------------------------------------------------------- undo and redo under Write's timeline

    /** The phone's bar at the bottom (px): higher with the keyboard on some phones, and lower again only after it is gone. */
    private val bars = mutableIntStateOf(60)

    /** The edit page and undo and redo under it, on the feet the app gives them. */
    private fun footed(st: EditorState) {
        st.writeMotion.page = true
        val k = KeyboardInsets(now = { ime.intValue }, goal = { goal.intValue }, under = { bars.intValue }, still = { still.value })
        val phone = object : androidx.compose.foundation.layout.WindowInsets {
            override fun getLeft(density: androidx.compose.ui.unit.Density, layoutDirection: androidx.compose.ui.unit.LayoutDirection) = 0
            override fun getRight(density: androidx.compose.ui.unit.Density, layoutDirection: androidx.compose.ui.unit.LayoutDirection) = 0
            override fun getTop(density: androidx.compose.ui.unit.Density) = 0
            override fun getBottom(density: androidx.compose.ui.unit.Density) = bars.intValue
        }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) {
            val motion = st.writeMotion
            FollowKeyboard(motion, "portrait", k)
            val foot = if (motion.on) motion.under("portrait", bars.intValue) else null
            Box(Modifier.fillMaxSize().windowInsetsPadding(if (foot == null) phone else androidx.compose.foundation.layout.WindowInsets(bottom = foot))) {
                androidx.compose.runtime.CompositionLocalProvider(LocalBarSpace provides 84.dp) { EditPage(st, Tool.SELECT, {}, Toaster()) }
            }
            Box(Modifier.align(androidx.compose.ui.Alignment.BottomStart).barFoot(motion, foot, phone, 84.dp).padding(start = 8.dp, bottom = 12.dp)) {
                UndoRedo(st, {}, {})
            }
        } } }
        rule.waitForIdle()
    }
    /** One frame: the TXT lane's end, and the top of undo and redo. */
    private data class Foot(val lane: Float, val undo: Float) { val gap get() = undo - lane }
    private fun foot() = Foot(look().laneEnd, node("undoRedo").positionInRoot.y)
    private fun footWith(now: Int, to: Int, bar: Int = bars.intValue): Foot {
        frameWith(now, to, bar)
        return foot()
    }

    /** With the keyboard, up and down, they keep their place under the TXT lane; the bar's height moves nothing, however late it changes. */
    @Test fun undoAndRedoGoWithTheTimelineWhateverThePhonesBarDoes() {
        // (a bar that grows with the keyboard, and one of three keys that doesn't)
        val st = state()
        footed(st)
        ui { openCaptionWrite(st, 1, keyboard = false) }
        rule.mainClock.autoAdvance = false
        val bottom = rule.onRoot().fetchSemanticsNode().size.height.toFloat()
        for ((rest, high) in listOf(60 to 162, 144 to 144)) {
            ui { bars.intValue = rest }
            repeat(3) { frame() }
            val before = foot()
            assertTrue("under the lane: $before", before.gap > 0f)
            val tops = (0..900 step 30).toList()
            val up = listOf(before) + tops.map { footWith(it, 900, high) }
            repeat(3) { footWith(900, 900) }
            assertTrue("behind the keyboard", foot().undo >= bottom - 900)
            val down = listOf(foot()) + tops.reversed().map { footWith(it, 0) }
            for ((what, way) in listOf("up" to up, "down" to down)) {
                for ((i, s) in way.withIndex()) assertEquals("$rest $what $i: as far under the lane", before.gap, s.gap, 1f)
                for ((i, p) in way.zipWithNext().withIndex())
                    assertTrue("$rest $what $i: a leap: $p", kotlin.math.abs(p.second.undo - p.first.undo) <= 75)
            }
            // the keyboard is gone, its bar a little later
            repeat(3) { assertEquals("$rest: the bar is still high", before, footWith(0, 0, high)) }
            repeat(3) { assertEquals("$rest: as it was", before, footWith(0, 0, rest)) }
        }
    }

    /** Turned round halfway, and with insets that say nothing of the way: still under the lane on every frame. */
    @Test fun undoAndRedoGoWithATurnedAndASilentKeyboard() {
        val st = state()
        footed(st)
        ui { openCaptionWrite(st, 1, keyboard = false) }
        rule.mainClock.autoAdvance = false
        val before = foot()
        val seen = ArrayList<Foot>()
        fun go(from: Int, to: Int, goal: Int) { for (now in if (to > from) from..to step 90 else from downTo to step 90) seen += footWith(now, goal, 162) }
        go(0, 450, 900); go(450, 180, 0); go(180, 900, 900); go(900, 0, 0)
        repeat(3) { seen += footWith(0, 0, 60) }
        assertEquals("as it was", before, seen.last())
        // the insets stand still, and are turned round on the way; then the end alone
        repeat(10) { seen += footWith(0, 900, 162) }
        assertTrue("on its way", seen.last().undo < before.undo)
        repeat(36) { seen += footWith(0, 0) }
        repeat(36) { seen += footWith(900, 900) }
        repeat(36) { seen += footWith(0, 0) }
        repeat(3) { seen += footWith(0, 0, 60) }
        for ((i, s) in seen.withIndex()) assertEquals("$i: as far under the lane", before.gap, s.gap, 1f)
        for ((i, p) in seen.zipWithNext().withIndex()) assertTrue("$i: a leap: $p", kotlin.math.abs(p.second.undo - p.first.undo) <= 150)
        assertEquals("as it was", before, seen.last())
    }

    /** Edit right from the timeline: the keyboard covers them where they are, the panel being on its way; down they come with it. */
    @Test fun undoAndRedoStayAsThePanelComesWithItsKeyboard() {
        val st = state()
        footed(st)
        rule.mainClock.autoAdvance = false
        val rest = node("undoRedo").positionInRoot.y
        val bottom = rule.onRoot().fetchSemanticsNode().size.height.toFloat()
        ui { openCaptionWrite(st, 1, keyboard = true) }
        repeat(3) { frame() }
        for (now in 0..900 step 60) assertEquals("up at $now", rest, footWith(now, 900, 162).undo, 0f)
        repeat(12) { footWith(900, 900) }
        val down = (900 downTo 0 step 30).map { it to footWith(it, 0) }
        repeat(6) { footWith(0, 0, 60) }
        val end = foot()
        assertEquals("where they were", rest, end.undo, 0f)
        val seen = down.filter { (now, s) -> s.undo < bottom - now }
        assertTrue("seen on the way", seen.size > 5)
        for ((now, s) in seen) assertEquals("down at $now", end.gap, s.gap, 1f)
    }

    /** The bar's room is taken anew once the keyboard's own is gone, and follows the phone's when no keyboard is about. */
    @Test fun theBarsRoomWaitsForTheKeyboardsBarToGo() {
        val m = state().apply { openCaptionWrite(this, 1, keyboard = false) }.writeMotion.apply { page = true }
        val k = KeyboardInsets(now = { ime.intValue }, goal = { goal.intValue }, under = { bars.intValue })
        m.now = k.now
        var time = 0L
        fun at(now: Int, to: Int, bar: Int): Int {
            ime.intValue = now; goal.intValue = to; bars.intValue = bar; time += 16_000_000L
            m.follow(k, "portrait", time)
            return m.under("portrait", -1)
        }
        assertEquals(60, at(0, 0, 60))
        for (now in 0..900 step 90) assertEquals(60, at(now, 900, 162))
        for (now in 900 downTo 0 step 90) assertEquals(60, at(now, 0, 162))
        repeat(3) { assertEquals("a late bar", 60, at(0, 0, 162)) }
        assertEquals(60, at(0, 0, 60))
        assertEquals("other keys at the bottom", 144, at(0, 0, 144))
    }

    /** The edit page under a picture that makes room for Write, on the moves the app gives it. */
    private fun pictured(st: EditorState) {
        val m = st.writeMotion.apply { page = true }
        rule.setContent { KlippTheme {
            val target = if (st.captionWriteShown) 140.dp else 280.dp
            val h = androidx.compose.animation.core.animateDpAsState(target, if (st.captionWritePulledOut) writePulledMove() else writeMove(), label = "picture")
            val density = androidx.compose.ui.platform.LocalDensity.current
            androidx.compose.runtime.SideEffect {
                val end = with(density) { target.toPx() }
                m.picture = WritePicture(end, end, end)
                m.animated = { with(density) { h.value.toPx() } }
            }
            androidx.compose.foundation.layout.Column(Modifier.fillMaxSize()) {
                Box(Modifier.layout { p, c ->
                    val placed = p.measure(androidx.compose.ui.unit.Constraints.fixed(c.maxWidth, h.value.roundToPx()))
                    layout(placed.width, placed.height) { placed.place(0, 0) }
                }.testTag("picture"))
                Box(Modifier.weight(1f)) {
                    androidx.compose.runtime.CompositionLocalProvider(LocalBarSpace provides 84.dp) { EditPage(st, Tool.SELECT, {}, Toaster()) }
                }
            }
        } }
        rule.waitForIdle()
    }
    private fun picture() = node("picture").size.height.toFloat()

    /** Closed halfway up and opened again halfway down, the panel's edge stays with the picture's on every frame. */
    @Test fun turnedRoundHalfwayThePanelStaysWithThePicture() {
        val st = state()
        pictured(st)
        rule.mainClock.autoAdvance = false
        val bottom = rule.onRoot().fetchSemanticsNode().size.height.toFloat()
        val large = picture()
        val way = ArrayList<Pair<Float, Float>>()
        fun go(n: Int) = repeat(n) { frame(); if (there("captionInspector")) way += node("captionInspector").positionInRoot.y to picture() }
        ui { openCaptionWrite(st, 1, keyboard = false) }
        go(9)
        val up = way.last().second
        val closed = way.size
        press("sheet:done")
        // (the panel is still on its way up in the frame in which it is told, and the way down is slow at first: five frames
        // had taken the picture back only a few px past where it was when Done was pressed)
        go(9)
        val turned = way.last().second
        val back = way.drop(closed)
        val peak = back.indices.minBy { back[it].second }
        assertTrue("turned at once: $back", peak <= 2)
        for ((a, b) in back.drop(peak).zipWithNext().drop(1)) assertTrue("both go down, frame by frame: $back", b.second > a.second && b.first > a.first)
        ui { openCaptionWrite(st, 1, keyboard = false) }
        go(40)
        val (top, small) = way.last()
        assertTrue("turned on its way up: $up", up < large - 10f && up > small + 10f)
        assertTrue("and on its way down: $turned", turned > up + 10f && turned < large - 10f)
        val seen = way.map { (y, h) -> (bottom - y) / (bottom - top) to (large - h) / (large - small) }
        for ((i, p) in seen.withIndex()) assertEquals("frame $i: together: $seen", p.second, p.first, 0.04f)
        for ((i, p) in seen.zipWithNext().withIndex()) assertTrue("frame $i: a leap: $seen", kotlin.math.abs(p.second.first - p.first.first) < 0.11f)
        // and down again, all the way
        press("sheet:done")
        repeat(30) { frame() }
        assertFalse(there("captionInspector"))
        assertEquals(large, picture(), 0f)
    }

    /** Pulled down with the finger: from where it lets go the panel goes out in one move, and the picture with it, as long. */
    @Test fun letGoOfThePanelGoesOnWithThePicture() {
        val st = state()
        pictured(st)
        val large = picture()
        standing(st)
        val bottom = rule.onRoot().fetchSemanticsNode().size.height.toFloat()
        val small = picture()
        val top = node("captionInspector").positionInRoot.y
        rule.onNodeWithTag("captionInspector").performTouchInput {
            val from = Offset(width / 2f, 40f)
            down(from)
            for (i in 1..20) moveTo(Offset(from.x, from.y + height * 0.35f * i / 20))
        }
        repeat(3) { frame() }
        val held = node("captionInspector").positionInRoot.y
        assertTrue("it follows the finger: $held", held > top + 100f)
        assertEquals("the picture waits", small, picture(), 0f)
        // (held still first: let go of without speed)
        rule.onNodeWithTag("captionInspector").performTouchInput { advanceEventTime(500); move(); up() }
        val way = arrayListOf(held to small)
        for (i in 0 until 40) {
            frame()
            if (!there("captionInspector")) break
            way += node("captionInspector").positionInRoot.y to picture()
        }
        assertFalse("closed", st.captionWriteShown)
        assertFalse("gone", there("captionInspector"))
        val moving = way.dropWhile { it.second == small }
        assertTrue("as long as $WRITE_PULLED_MS ms: $way", moving.size in 8..14)
        assertTrue("one way: $way", way.zipWithNext().all { (a, b) -> b.first >= a.first - 1f })
        for ((i, p) in moving.withIndex())
            assertEquals("frame $i: together: $way", (p.second - small) / (large - small), (p.first - held) / (bottom - held), 0.05f)
        repeat(3) { frame() }
        assertEquals("the picture as it was", large, picture(), 0f)
        // the next opening is the common move again, from below
        assertFalse("over with it", st.captionWritePulledOut)
        ui { openCaptionWrite(st, 1, keyboard = false) }
        repeat(30) { frame() }
        assertEquals("in its place", top, node("captionInspector").positionInRoot.y, 1f)
    }

    /** The picture and the panel are one move, both ways: as far on their way on every frame, no part hurrying, and none after the other. */
    @Test fun thePanelAndThePictureAreOneMove() {
        val st = state()
        pictured(st)
        rule.mainClock.autoAdvance = false
        val bottom = rule.onRoot().fetchSemanticsNode().size.height.toFloat()
        val large = picture()
        fun check(what: String, way: List<Pair<Float, Float>>) {
            for ((i, p) in way.withIndex()) assertEquals("$what $i: together: $way", p.second, p.first, 0.1f)
            for ((i, p) in way.zipWithNext().withIndex())
                assertTrue("$what $i: evenly: $way", p.second.first - p.first.first in -0.01f..0.11f)
            assertTrue("$what: at once: $way", way[minOf(4, way.lastIndex)].first > 0.03f)
        }
        for (round in 1..2) {
            ui { openCaptionWrite(st, 1, keyboard = false) }
            val up = ArrayList<Pair<Float, Float>>()
            repeat(30) { frame(); if (there("captionInspector")) up += node("captionInspector").positionInRoot.y to picture() }
            val (top, small) = up.last()
            assertTrue("the picture made room", small < large)
            check("up", up.map { (y, h) -> (bottom - y) / (bottom - top) to (large - h) / (large - small) })
            press("sheet:done")
            val down = ArrayList<Pair<Float, Float>>()
            var gone = -1
            for (i in 0 until 40) {
                frame()
                if (there("captionInspector")) down += node("captionInspector").positionInRoot.y to picture() else { gone = i; break }
            }
            assertTrue("gone on frame $gone", gone in 17..23)
            val out = down.map { (y, h) -> (y - top) / (bottom - top) to (h - small) / (large - small) }
            check("down", out)
            assertTrue("seen until it is over: $out", out.last().first in 0.9f..1.01f)
            repeat(10) { frame() }
            assertEquals("the picture as it was", large, picture(), 0f)
        }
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
}
