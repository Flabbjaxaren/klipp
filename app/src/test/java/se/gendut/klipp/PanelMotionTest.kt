package se.gendut.klipp

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Dp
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

private fun ComposeContentTestRule.set(change: () -> Unit) = runOnUiThread { change(); Snapshot.sendApplyNotifications() }

/** The docked sheet's height as a share of the screen, from its top edge (laid out taller while it is dragged). */
private fun ComposeContentTestRule.dockShare(): Float {
    val root = onNodeWithTag("editor").fetchSemanticsNode().size.height.toFloat()
    return 1f - onNodeWithTag("sheet").fetchSemanticsNode().positionInRoot.y / root
}

private fun ComposeContentTestRule.dock(low: () -> Boolean = { false }, pinned: () -> Dp? = { null }) {
    setContent {
        KlippTheme {
            Box(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize().testTag("editor"))
                DockSheet("sheet", {}, low = low(), pinned = pinned()) { _ -> Box(Modifier.fillMaxWidth().height(100.dp)) }
            }
        }
    }
    waitForIdle()
}

/** What the app moves together stays together, also when it is turned around on its way, and never leaps. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class PanelMotionTest {
    @get:Rule val rule = createComposeRule()

    /** The shares of [n] frames, one after the other. */
    private fun frames(n: Int): List<Float> = List(n) { rule.mainClock.advanceTimeByFrame(); rule.dockShare() }

    private fun assertNoLeap(way: List<Float>) {
        for ((i, p) in way.zipWithNext().withIndex()) assertTrue("frame $i leaps: $way", kotlin.math.abs(p.second - p.first) < 0.08f)
    }

    /** The clip sheet and the picture: closed halfway up, the edge and the picture's height turn in the same frame. */
    @Test fun aPanelTurnedAroundHalfwayStaysWithThePicture() {
        val shown = mutableStateOf(false)
        rule.setContent {
            Box(Modifier.fillMaxSize().testTag("editor")) {
                val picture by animateDpAsState(if (shown.value) 100.dp else 300.dp, panelMove(), label = "picture")
                Box(Modifier.fillMaxWidth().height(picture).testTag("picture"))
                PanelSlide(shown.value, Modifier.fillMaxSize()) { Box(Modifier.fillMaxSize().testTag("panel")) }
            }
        }
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
        val root = rule.onNodeWithTag("editor").fetchSemanticsNode().size.height.toFloat()
        val large = rule.onNodeWithTag("picture").fetchSemanticsNode().size.height.toFloat()
        fun panel(): Float = rule.onAllNodesWithTag("panel").fetchSemanticsNodes().firstOrNull()?.let { 1f - it.positionInRoot.y / root } ?: 0f
        fun picture(): Float = (1f - rule.onNodeWithTag("picture").fetchSemanticsNode().size.height / large) * 1.5f
        fun together(what: String, n: Int) = repeat(n) {
            rule.mainClock.advanceTimeByFrame()
            assertEquals("$what, frame $it", picture(), panel(), 0.01f)
        }
        rule.set { shown.value = true }
        together("up", 9)
        assertTrue("on its way: ${panel()}", panel() in 0.1f..0.9f)
        rule.set { shown.value = false }
        together("turned down", 5)
        assertTrue("still on its way: ${panel()}", panel() > 0.05f)
        rule.set { shown.value = true }
        together("up again", 30)
        assertEquals(1f, panel(), 0f)
        rule.set { shown.value = false }
        together("down", 30)
        rule.onAllNodesWithTag("panel").fetchSemanticsNodes().let { assertTrue("gone when it is down", it.isEmpty()) }
    }

    /** A part that asks for the smaller state, left again before the sheet is there: it turns where it is. */
    @Test fun theSheetTurnsAroundWhereItIs() {
        val low = mutableStateOf(false)
        rule.dock(low = { low.value })
        rule.mainClock.autoAdvance = false
        rule.set { low.value = true }
        val down = frames(9)
        assertTrue("on its way: $down", down.last() in DOCK_LOW + 0.05f..DOCK_HIGH - 0.05f)
        rule.set { low.value = false }
        val up = frames(30)
        assertNoLeap(down + up)
        assertEquals(DOCK_HIGH, up.last(), 0.005f)
    }

    /** The smaller state asked for and the height pinned while the sheet is on its way there: one height wins, the last. */
    @Test fun aPinnedHeightTakesOverOnTheWay() {
        val low = mutableStateOf(false)
        val pin = mutableStateOf<Dp?>(null)
        rule.dock(low = { low.value }, pinned = { pin.value })
        rule.mainClock.autoAdvance = false
        rule.set { low.value = true }
        val first = frames(6)
        rule.set { pin.value = 268.dp }
        val second = frames(6)
        rule.set { pin.value = 356.dp }
        val third = frames(30)
        assertNoLeap(first + second + third)
        assertEquals("at the last height", 356f / 891f, third.last(), 0.03f)
        rule.set { pin.value = null }
        val back = frames(30)
        assertNoLeap(third + back)
        assertEquals("back to where it rests", DOCK_LOW, back.last(), 0.005f)
    }

    /** The app wants another height while a finger holds the sheet: the finger keeps it, and where it lets go is by hand. */
    @Test fun theFingerKeepsTheSheet() {
        val low = mutableStateOf(false)
        rule.dock(low = { low.value })
        rule.onNodeWithTag("dockHandle").performTouchInput {
            down(center)
            repeat(10) { moveBy(Offset(0f, 30f)) }
        }
        rule.waitForIdle()
        val held = rule.dockShare()
        assertTrue("pulled down a little: $held", held < DOCK_HIGH - 0.05f)
        rule.set { low.value = true }
        rule.waitForIdle()
        assertEquals("still at the finger", held, rule.dockShare(), 0.002f)
        rule.onNodeWithTag("dockHandle").performTouchInput {
            advanceEventTime(500)
            move()
            up()
        }
        rule.waitForIdle()
        assertEquals("where the hand left it", DOCK_HIGH, rule.dockShare(), 0.005f)
        // (and it stays the hand's as the part is left)
        rule.set { low.value = false }
        rule.waitForIdle()
        assertEquals(DOCK_HIGH, rule.dockShare(), 0.005f)
    }

    /** Taken by a finger on its way: it stops there and follows, and the move it interrupted doesn't go on. */
    @Test fun aFingerTakesTheSheetOnItsWay() {
        val low = mutableStateOf(false)
        rule.dock(low = { low.value })
        rule.mainClock.autoAdvance = false
        rule.set { low.value = true }
        frames(8)
        rule.onNodeWithTag("dockHandle").performTouchInput {
            down(center)
            repeat(4) { moveBy(Offset(0f, -30f)) }
        }
        frames(2)
        val still = frames(20)
        assertEquals("held: $still", still.first(), still.last(), 0.002f)
        assertTrue("held on its way: $still", still.last() in DOCK_LOW + 0.03f..DOCK_HIGH - 0.03f)
        rule.onNodeWithTag("dockHandle").performTouchInput {
            advanceEventTime(500)
            move()
            up()
        }
        val end = frames(90).last()
        assertTrue("at rest in one of its states: $end", minOf(kotlin.math.abs(end - DOCK_LOW), kotlin.math.abs(end - DOCK_HIGH)) < 0.005f)
    }
}

/** A panel pulled down with the finger, lower than the slide it lies in and with a dimming behind it, as the media sheet. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class PanelPullTest {
    @get:Rule val rule = createComposeRule()

    private val shown = mutableStateOf(true)
    private lateinit var way: androidx.compose.runtime.State<Float>
    private var rest = 0f
    private var own = 0f

    private fun show(onClose: () -> Unit) {
        rule.setContent { KlippTheme {
            val pull = androidx.compose.runtime.remember { PanelPull() }
            way = panelWay(shown.value, pull)
            Box(Modifier.fillMaxSize()) {
                PanelSlide(shown.value, way = way, share = 0f, fade = true) { Box(Modifier.fillMaxSize().testTag("dim")) }
                PanelSlide(shown.value, pull = pull, way = way) {
                    Box(Modifier.fillMaxSize(), contentAlignment = androidx.compose.ui.Alignment.BottomCenter) {
                        Box(Modifier.fillMaxWidth().fillMaxHeight(0.72f).pullDownToClose(pull = pull, onClose = onClose).testTag("panel"))
                    }
                }
            }
        } }
        rule.waitForIdle()
        val n = rule.onNodeWithTag("panel").fetchSemanticsNode()
        rest = n.positionInRoot.y
        own = n.size.height.toFloat()
        rule.mainClock.autoAdvance = false
    }

    private fun there(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    /** How far under its place the panel is after one more frame. */
    private fun frame(): Float? {
        rule.mainClock.advanceTimeByFrame()
        return rule.onAllNodesWithTag("panel").fetchSemanticsNodes().firstOrNull()?.let { it.positionInRoot.y - rest }
    }
    /** Pulls it [px] down and lets go; where the finger had it right before, which it is to go on from. */
    private fun pullAndLetGo(px: Float): Float {
        var slop = 0f
        rule.onNodeWithTag("panel").performTouchInput {
            slop = viewConfiguration.touchSlop
            val from = Offset(width / 2f, 40f)
            down(from)
            for (i in 1..20) moveTo(Offset(from.x, from.y + px * i / 20))
        }
        // (the last move is shown with the next frame)
        frame()
        val held = frame()!!
        assertEquals("all of the finger's way but what it takes to begin", px - slop, held, 2f)
        rule.onNodeWithTag("panel").performTouchInput { up() }
        return held
    }

    /** From where the finger let go it is one move, out of sight as its way ends and with the dimming. */
    @Test fun itGoesOutInOneMove() {
        show { shown.value = false }
        val finger = pullAndLetGo(900f)
        val held = frame()!!
        assertTrue("where the finger had it: $held", held > 700f)
        assertEquals("no leap as it is let go of", finger, held, 1f)
        val tops = arrayListOf(held)
        for (i in 0 until 60) {
            val y = frame()
            assertEquals("frame $i: with its dimming", there("dim"), y != null)
            if (y == null) break
            assertEquals("frame $i: on its way alone: $tops", own + (held - own) * way.value, y, 1.5f)
            tops += y
        }
        assertFalse(shown.value)
        assertFalse("gone", there("panel"))
        assertTrue("only down: $tops", tops.zipWithNext().all { (a, b) -> b >= a })
        assertTrue("as quick as a panel: ${tops.size} frames", tops.size in 8..26)

        // and opened again it comes as ever
        rule.set { shown.value = true }
        repeat(30) { frame() }
        assertEquals(0f, frame()!!, 0f)
    }

    /** Opened again on its way out it goes back up from where it is. */
    @Test fun openedAgainOnItsWayOutItDoesNotLeap() {
        show { shown.value = false }
        val finger = pullAndLetGo(900f)
        val tops = arrayListOf(frame()!!)
        assertEquals("no leap as it is let go of", finger, tops[0], 1f)
        repeat(4) { frame()?.let { tops += it } }
        assertTrue("on its way out: ${way.value}", way.value in 0.2f..0.95f)
        rule.set { shown.value = true }
        repeat(30) { tops += frame()!! }
        assertTrue("no leap: $tops", tops.zipWithNext().all { (a, b) -> kotlin.math.abs(b - a) < 250f })
        assertEquals("in its place", 0f, tops.last(), 0f)
    }

    /** What shows it doesn't close it: it comes back from where the finger had it, and can be pulled again. */
    @Test fun notClosedItComesBack() {
        var asked = 0
        show { asked++ }
        for (n in 1..2) {
            val finger = pullAndLetGo(900f)
            val tops = List(100) { frame()!! }
            assertEquals("asked once for each pull", n, asked)
            assertTrue("held first: $tops", tops.first() > 700f)
            assertEquals("no leap as it is let go of", finger, tops.first(), 1f)
            assertTrue("no leap: $tops", tops.zipWithNext().all { (a, b) -> kotlin.math.abs(b - a) < 250f })
            assertEquals("back in its place", 0f, tops.last(), 1f)
        }
    }
}

/** The row at the bottom: undo and redo with the dock beside them. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class PanelRowTest {
    @get:Rule val rule = createComposeRule()

    private fun node(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
    private fun there(tag: String, unmerged: Boolean = true) = rule.onAllNodesWithTag(tag, useUnmergedTree = unmerged).fetchSemanticsNodes().isNotEmpty()
    private fun frame() { rule.mainClock.advanceTimeByFrame(); rule.waitForIdle() }

    /** All of the pill's measures follow the one way it is given, at its ends and between them. */
    @Test fun undoAndRedoAreShapedByTheirWay() {
        val way = mutableFloatStateOf(0f)
        // (inPanel says the other end: the way given is what counts)
        rule.setContent { KlippTheme { UndoRedo(EditorState(), {}, {}, inPanel = true, way = way) } }
        for (f in listOf(0f, 0.25f, 0.5f, 1f, 0.5f)) {
            rule.set { way.floatValue = f }
            rule.waitForIdle()
            fun dp(v: Float) = with(rule.density) { v.dp.toPx() }
            val half = 36f + 14f * f
            val gap = 2f - 2f * f
            assertEquals("height at $f", dp(72f - 20f * f), node("undoRedo").size.height.toFloat(), 1f)
            assertEquals("width at $f", dp(2f * half + gap), node("undoRedo").size.width.toFloat(), 2f)
            for (tag in listOf("undo", "redo")) assertEquals("$tag at $f", dp(half), node(tag).size.width.toFloat(), 1f)
            assertEquals("the gap at $f", dp(half + gap), node("redo").positionInRoot.x - node("undo").positionInRoot.x, 2f)
        }
    }

    /** For the clip's sheet the whole row goes: the dock as it was beside undo, to the last frame, and nothing in it is pressed. */
    @Test fun theDockGoesWithItsRow() {
        val st = EditorState(listOf(Clip(1, "klipp.mp4", ClipKind.VIDEO, 2, 0f, 8f, 1f, 40f, 0))).apply { props = FakeProps(); selected = 1L }
        rule.setContent { KlippTheme { CompositionLocalProvider(LocalGradeState provides GradeState()) {
            PanelSlide(!st.inspecting, fade = true) {
                Row(Modifier.fillMaxWidth()) { UndoRedo(st, {}, {}); Dock(st, { 0f }, emptyList(), Modifier.weight(1f), withRow = true) }
            }
        } } }
        rule.waitForIdle()
        fun press() = rule.onNodeWithTag("ctx:speed", useUnmergedTree = true).performTouchInput { click() }
        press()
        rule.waitForIdle()
        assertEquals("pressed while it stands", DockRow.SPEED, st.dockRow)
        rule.set { st.dockRow = DockRow.NONE }
        rule.waitForIdle()

        /** The dock's place from undo's, and its size. */
        fun beside() = (node("dock").positionInRoot - node("undoRedo").positionInRoot) to node("dock").size
        val rest = beside()
        rule.mainClock.autoAdvance = false
        rule.set { st.inspecting = true }
        var seen = 0
        while (seen < 40) {
            frame()
            if (!there("undoRedo")) break
            seen++
            assertEquals("frame $seen", rest, beside())
            assertTrue("the same dock on frame $seen", there("ctx:speed"))
            assertFalse("not offered on frame $seen", there("dock", unmerged = false))
            if (seen == 4) press()
        }
        assertTrue("gone after $seen frames", seen in 10..25)
        assertFalse("with its row", there("dock"))
        assertEquals("nothing was pressed", DockRow.NONE, st.dockRow)

        rule.set { st.inspecting = false }
        repeat(6) {
            frame()
            assertEquals("together again", there("undoRedo"), there("dock"))
            if (there("dock")) assertEquals("as it was", rest, beside())
        }
        assertTrue("back, and offered", there("dock", unmerged = false))
    }

    /** The chip over the dock goes with the row too, as it was and not pressed – and none comes for a clip opened right away. */
    @Test fun theChipGoesWithItsRow() {
        val st = EditorState(listOf(Clip(1, "klipp.mp4", ClipKind.VIDEO, 2, 0f, 8f, 1f, 40f, 0))).apply { props = FakeProps(); selected = 1L }
        rule.setContent { KlippTheme { CompositionLocalProvider(LocalGradeState provides GradeState()) {
            PanelSlide(!st.inspecting, fade = true) {
                androidx.compose.foundation.layout.Column {
                    SelectionChip(st, { 0f }, withRow = true)
                    Row(Modifier.fillMaxWidth()) { UndoRedo(st, {}, {}); Dock(st, { 0f }, emptyList(), Modifier.weight(1f), withRow = true) }
                }
            }
        } } }
        rule.waitForIdle()
        fun beside() = (node("selectionChip").positionInRoot - node("undoRedo").positionInRoot) to node("selectionChip").size
        val rest = beside()
        rule.mainClock.autoAdvance = false
        /** The sheet opened by [open]: [each] frame until the row is gone. */
        fun leave(open: () -> Unit, each: (Int) -> Unit) {
            rule.set(open)
            var seen = 0
            while (seen < 40) {
                frame()
                if (!there("undoRedo")) break
                each(++seen)
            }
            assertTrue("gone after $seen frames", seen in 10..25)
            assertFalse("with its row", there("selectionChip"))
        }
        leave({ st.inspecting = true }) {
            assertEquals("frame $it", rest, beside())
            assertFalse("not offered on frame $it", there("selectionChip", unmerged = false))
            if (it == 4) rule.onNodeWithTag("selection:clear", useUnmergedTree = true).performTouchInput { click() }
        }
        assertEquals("nothing was pressed", 1L, st.selected)

        // back with its row, and it works
        rule.set { st.inspecting = false }
        repeat(30) { frame() }
        assertEquals("as it was", rest, beside())
        rule.onNodeWithTag("selection:clear", useUnmergedTree = true).performTouchInput { click() }
        repeat(60) { frame() }
        assertEquals(null, st.selected)
        assertFalse("nothing selected", there("selectionChip"))

        leave({ st.selected = 1L; st.inspecting = true }) { assertFalse("none on frame $it", there("selectionChip")) }
    }

    /** Let go of, the panel goes on from where it was with the finger's speed, and turned around from where it is. */
    @Test fun aPullIsPartOfTheWayOut() {
        // (as the media sheet: 1440 high at the foot of a slide of 2000)
        fun place(p: PanelPull, visible: Boolean, now: Float) = (1f - now) * 2000f + p.at(visible, now, 2000f)
        val p = PanelPull()
        assertEquals("comes from below", 2000f, place(p, true, 0f), 0f)
        assertEquals(1000f, place(p, true, 0.5f), 0f)
        assertEquals(0f, place(p, true, 1f), 0f)
        p.letGo(440f, 3000f, 1440)
        assertEquals("held until it is closed", 440f, place(p, true, 1f), 0f)
        assertEquals("no leap", 440f, place(p, false, 1f), 0f)
        assertEquals("1000 px left", -3f, p.speed(1f)!!, 0.001f)
        assertEquals("asked for once", null, p.speed(1f))
        assertEquals(940f, place(p, false, 0.5f), 0.01f)
        assertEquals("turned: no leap", 940f, place(p, true, 0.5f), 0.01f)
        assertEquals("halfway back", 470f, place(p, true, 0.75f), 0.01f)
        assertEquals("closed by its button: no leap", 470f, place(p, false, 0.75f), 0.01f)
        assertEquals("no finger's speed", null, p.speed(0.75f))
        assertEquals("the whole slide", 2000f, place(p, false, 0f), 0.01f)

        // taken by the finger on its way in; the speed asked for before it is placed
        val q = PanelPull()
        place(q, true, 0f); place(q, true, 0.8f)
        q.letGo(40f, 3000f, 1440)
        assertEquals("1000 px left of 0.8", -2.4f, q.speed(0.8f)!!, 0.001f)
        assertEquals("no leap", 440f, place(q, false, 0.8f), 0.01f)
        assertEquals("out of sight with its way", 1440f, place(q, false, 0f), 0.01f)

        // never closed: the finger's again
        val r = PanelPull()
        place(r, true, 0f); place(r, true, 1f)
        r.letGo(300f, 0f, 1440)
        assertEquals(300f, r.takeBack()!!, 0f)
        assertEquals(0f, place(r, true, 1f), 0f)
        assertEquals(null, r.takeBack())
    }

    /** Turned around a panel goes on from where it is, whatever the way back is as long as; a finger's pull is part of it. */
    @Test fun aFallGoesOnFromWhereThePanelIs() {
        val f = PanelFall()
        assertEquals("under its place", 1000f, f.at(true, 0f, 1000) { 0 }, 0f)
        // (the page grows: the way up keeps the length it had)
        assertEquals(500f, f.at(true, 0.5f, 1200) { 0 }, 0f)
        assertEquals("turned: no leap", 500f, f.at(false, 0.5f, 1300) { 900 }, 0f)
        assertEquals("halfway from there", 700f, f.at(false, 0.25f, 1300) { 1 }, 0f)
        assertEquals("turned again: no leap", 700f, f.at(true, 0.25f, 1300) { 0 }, 0f)
        assertEquals("in place", 0f, f.at(true, 1f, 1300) { 0 }, 0f)
        f.pulled = 300f
        assertEquals("where the finger let go", 300f, f.at(false, 1f, 1300) { 900 }, 0f)
        assertEquals(600f, f.at(false, 0.5f, 1300) { 0 }, 0f)
        assertEquals("out of sight", 900f, f.at(false, 0f, 1300) { 0 }, 0f)
        assertEquals("made with the panel in place", 0f, PanelFall().at(true, 1f, 1000) { 0 }, 0f)
    }

    /** Told to turn a panel has gone on a frame the old way since it was last placed: it turns there, where the picture does. */
    @Test fun aPanelTurnsWhereItsOldWayHasTakenIt() {
        val f = PanelFall()
        f.at(true, 0f, 1000) { 0 }
        assertEquals(600f, f.at(true, 0.4f, 1000) { 0 }, 0.01f)
        assertEquals("on to 0.5, then down", 500f, f.at(false, 0.5f, 1000) { 900 }, 0.01f)
        assertEquals(700f, f.at(false, 0.25f, 1000) { 0 }, 0.01f)
        assertEquals("on to 0.2, then up", 740f, f.at(true, 0.2f, 1000) { 0 }, 0.01f)
        assertEquals(370f, f.at(true, 0.6f, 1000) { 0 }, 0.01f)
        f.pulled = 100f
        assertEquals("on to 0.8, and what the finger had", 285f, f.at(false, 0.8f, 1000) { 900 }, 0.01f)

        fun place(p: PanelPull, visible: Boolean, now: Float) = (1f - now) * 2000f + p.at(visible, now, 2000f)
        val p = PanelPull()
        place(p, true, 0f); place(p, true, 1f)
        p.letGo(440f, 3000f, 1440)
        assertEquals(440f, place(p, false, 1f), 0.01f)
        assertEquals(840f, place(p, false, 0.6f), 0.01f)
        assertEquals("on to 0.5, then up", 940f, place(p, true, 0.5f), 0.01f)
        assertEquals(470f, place(p, true, 0.75f), 0.01f)
        assertEquals("on to 0.8, then down", 376f, place(p, false, 0.8f), 0.01f)
        assertEquals("the whole slide", 2000f, place(p, false, 0f), 0.01f)

        // (let go of on its way back in: the speed is asked for before it is placed, a frame on)
        val q = PanelPull()
        place(q, true, 0f); place(q, true, 1f)
        q.letGo(440f, 0f, 1440)
        place(q, false, 1f); place(q, false, 0.5f); place(q, true, 0.5f)
        assertEquals(470f, place(q, true, 0.75f), 0.01f)
        q.letGo(64f, 1000f, 1440)
        assertEquals("1000 px left of 0.8", -0.8f, q.speed(0.8f)!!, 0.001f)
        assertEquals("no leap", 440f, place(q, false, 0.8f), 0.01f)
    }

    /** The bar at the bottom comes as far as the clip sheet goes, and as far as its own reasons let it. */
    @Test fun theBarGoesAsTheClipSheetDoes() {
        for (f in listOf(0f, 0.2f, 0.7f, 1f)) assertEquals("at $f", 1f - f, barBesidePanel(1f, f, 0f), 0f)
        assertEquals("the sheet a little past its end", 1f, barBesidePanel(1f, -0.02f, 0f), 0f)
        assertEquals("away for another reason", 0.3f, barBesidePanel(0.3f, 0f, 0f), 0f)
        assertEquals("on its way to the next page", 0.5f, barBesidePanel(1f, 1f, 0.5f), 0f)
        for (page in listOf(1f, 2f)) assertEquals("page $page has no clip sheet", 1f, barBesidePanel(1f, 1f, page), 0f)
    }

    private fun handle(): Float = rule.onNodeWithTag("monitorHandle").fetchSemanticsNode().size.height.toFloat()

    /** The real grip at each place of the sheet and of the pages: whole px, and nothing is composed for it. */
    @Test fun theGripIsAsHighAsTheClipSheetHasCome() {
        val way = mutableFloatStateOf(0f)
        val page = mutableFloatStateOf(0f)
        var composed = 0
        rule.setContent {
            KlippTheme {
                composed++
                Box(Modifier.fillMaxSize()) { MonitorHandle({ clipSheetThere(way.floatValue, page.floatValue) }, {}, {}, {}) }
            }
        }
        rule.waitForIdle()
        val first = composed
        fun at(w: Float, p: Float = 0f): Float { rule.set { way.floatValue = w; page.floatValue = p }; rule.waitForIdle(); return handle() }
        assertEquals("away", 42f, at(0f), 0f)
        assertEquals("halfway", 63f, at(0.5f), 0f)
        assertEquals("up", 84f, at(1f), 0f)
        assertEquals("turned", 63f, at(0.5f), 0f)
        assertEquals("a little past its end", 42f, at(-0.02f), 0f)
        assertEquals("halfway to the next page", 63f, at(1f, 0.5f), 0f)
        assertEquals("the color page", 42f, at(1f, 1f), 0f)
        assertEquals("read in layout only", first, composed)
    }

    /** In the editor itself: what lies under the grip goes down as the clip sheet comes and up as it goes, never in one frame. */
    @Test fun theEditorsGripMovesWithTheClipSheetAndTurnsWithIt() {
        val st = EditorState().apply { props = FakeProps(); selected = 1L; inspectGroup = GROUP_PICTURE }
        rule.setContent { KlippTheme { KlippApp(st, AppUi()) } }
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
        assertEquals(42f, handle(), 0f)
        fun way(open: Boolean, frames: Int): List<Float> {
            val seen = arrayListOf(handle())
            rule.set { st.inspecting = open }
            repeat(frames) { rule.mainClock.advanceTimeByFrame(); seen += handle() }
            val steps = seen.zipWithNext { a, b -> b - a }
            assertTrue("no leap (open $open): $seen", steps.all { kotlin.math.abs(it) < 10f })
            // (told to turn it has one frame left of the old way, as the sheet itself does)
            assertTrue("one way only (open $open): $seen", steps.drop(1).all { if (open) it >= 0f else it <= 0f })
            return seen
        }
        assertTrue("on its way", way(true, 9).last() in 45f..81f)
        assertTrue("turned", way(false, 5).last() in 43f..81f)
        assertEquals("up", 84f, way(true, 40).last(), 0f)
        assertEquals("down", 42f, way(false, 40).last(), 0f)
    }

    /** The grip and what lies under it, which composes anew when it is laid out in another size, as the pages do. */
    @Test fun whatLiesUnderTheGripIsOnlyMoved() {
        val way = mutableFloatStateOf(0f)
        var composed = 0
        var measured = 0
        var room = 0
        var dragged = 0f
        rule.setContent {
            KlippTheme {
                androidx.compose.foundation.layout.Column(Modifier.fillMaxSize().testTag("editor")) {
                    Box(Modifier.gripRoom { 0f }.stepAside({ 0f })) { MonitorHandle({ way.floatValue }, { dragged += it }, {}, {}) }
                    UnderGrip(Modifier.weight(1f).fillMaxWidth(), more = { gripPx(way.floatValue) - gripPx(0f) }) {
                        androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize().testTag("under")) {
                            composed++
                            room = constraints.maxHeight
                            Box(Modifier.fillMaxSize().layout { m, c ->
                                measured++
                                val p = m.measure(c)
                                layout(p.width, p.height) { p.place(0, 0) }
                            }) { Box(Modifier.fillMaxSize().aboveGripFoot()) { Box(Modifier.fillMaxSize().testTag("sheet")) } }
                        }
                    }
                }
            }
        }
        rule.waitForIdle()
        val first = composed to measured
        val foot = rule.onNodeWithTag("editor").fetchSemanticsNode().size.height
        assertEquals("composed for the height under the low grip", foot - 42, room)
        for (f in listOf(0.1f, 0.5f, 0.9f, 1f, 0.6f, 0f)) {
            rule.set { way.floatValue = f }
            rule.waitForIdle()
            val under = rule.onNodeWithTag("under").fetchSemanticsNode()
            assertEquals("right under the grip at $f", handle(), under.positionInRoot.y, 0f)
            assertEquals("as high as ever at $f", foot - 42, under.size.height)
            assertEquals("neither composed nor measured at $f", first, composed to measured)
            if (f == 1f) {
                rule.onNodeWithTag("sheet").fetchSemanticsNode().let {
                    assertEquals("the sheet ends at the foot", foot.toFloat(), it.positionInRoot.y + it.size.height, 0f)
                }
                // (84 px high in a room of 42: the lower half is the grip's too)
                rule.onNodeWithTag("monitorHandle").performTouchInput { down(Offset(width / 2f, height - 4f)); moveBy(Offset(0f, 200f)); up() }
                rule.waitForIdle()
                assertTrue("taken hold of at its lower edge: $dragged", dragged > 0f)
            }
        }
    }

    /** In the editor itself: the timeline and the clip sheet keep their sizes all the way, up, turned and down. */
    @Test fun theEditorsPagesAreNotMeasuredForTheClipSheet() {
        val st = EditorState().apply { props = FakeProps(); selected = 1L; inspectGroup = GROUP_PICTURE }
        rule.setContent { KlippTheme { KlippApp(st, AppUi()) } }
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
        fun node(tag: String) = rule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()
        fun foot(tag: String) = node(tag)!!.let { it.positionInRoot.y + it.size.height }
        val timeline = node("timeline")!!.size
        val from = node("timeline")!!.positionInRoot.y
        val end = foot("pages")
        val sheets = hashSetOf<androidx.compose.ui.unit.IntSize>()
        fun way(open: Boolean, frames: Int) {
            rule.set { st.inspecting = open }
            repeat(frames) {
                rule.mainClock.advanceTimeByFrame()
                assertEquals("the timeline's size (open $open), frame $it", timeline, node("timeline")!!.size)
                assertEquals("it goes with the grip (open $open), frame $it", handle() - 42f, node("timeline")!!.positionInRoot.y - from, 0.5f)
                assertEquals("the pages end where they did (open $open), frame $it", end, foot("pages"), 0f)
                node("properties")?.let { n -> sheets += n.size }
            }
        }
        way(true, 9)
        way(false, 5)
        way(true, 40)
        assertEquals("the high grip", 84f, handle(), 0f)
        assertEquals("the sheet is seen whole, to the page's foot", end, foot("properties"), 0f)
        // (the timeline's row of tools lies between them)
        val row = with(rule.density) { EDIT_ROW_H.roundToPx() }
        assertEquals("and begins right under the grip and the row", foot("monitorHandle") + row, node("properties")!!.positionInRoot.y, 0f)
        way(false, 40)
        assertEquals("the low grip", 42f, handle(), 0f)
        assertEquals("as it was", from, node("timeline")!!.positionInRoot.y, 0f)
        assertEquals("one size for the sheet: $sheets", 1, sheets.size)
    }

    /** What makes room for the clip sheet: on the sheet's own way, and by itself only for its other reasons. */
    @Test fun whatMakesRoomGoesWithTheClipSheet() {
        val open = mutableStateOf(false)
        val wanted = mutableStateOf(true)
        val panel = mutableFloatStateOf(0f)
        var part = -1f
        var composed = 0
        rule.setContent {
            // (as in the editor: the reasons hold only while the sheet is open)
            part = besideClipSheet(open.value, open.value && wanted.value, panel).value
            composed++
        }
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
        fun frames(n: Int) = List(n) { rule.mainClock.advanceTimeByFrame(); part }
        fun to(p: Float): Float { rule.set { panel.floatValue = p }; return frames(2).last() }
        assertEquals(0f, part, 0f)
        rule.set { open.value = true }
        frames(3)
        for (p in listOf(0.2f, 0.7f, 1f)) assertEquals("up at $p", p, to(p), 0f)
        // a finger's speed: the sheet is far down after a frame or two
        rule.set { open.value = false }
        for (p in listOf(0.4f, 0.1f)) assertEquals("down at $p", p, to(p), 0f)
        rule.set { open.value = true }
        for (p in listOf(0.3f, 1f)) assertEquals("turned at $p", p, to(p), 0f)
        // typing: its own move, the sheet stays up
        rule.set { wanted.value = false }
        val typing = frames(30)
        assertTrue("on its own move: $typing", typing.any { it in 0.2f..0.8f })
        assertEquals(0f, typing.last(), 0f)
        // the sheet goes, and what typing had moved doesn't come back on the way
        rule.set { open.value = false; wanted.value = true }
        val before = composed
        for (p in listOf(0.8f, 0.4f, 0.1f, 0f)) assertEquals("stays at $p", 0f, to(p), 0f)
        assertTrue("composed for the close alone: ${composed - before}", composed - before <= 1)
        // opened again it is with the sheet from the first frame
        rule.set { open.value = true }
        frames(3)
        assertEquals(0.5f, to(0.5f), 0f)
    }
}

/** With the phone's animations off a panel is there, and gone, at once. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class PanelMotionOffTest {
    private object Off : MotionDurationScale { override val scaleFactor = 0f }

    @get:Rule val rule = createComposeRule(effectContext = Off)

    @Test fun theSheetIsThereAtOnce() {
        val low = mutableStateOf(false)
        rule.dock(low = { low.value })
        rule.mainClock.autoAdvance = false
        rule.set { low.value = true }
        repeat(4) { rule.mainClock.advanceTimeByFrame() }
        assertEquals(DOCK_LOW, rule.dockShare(), 0.005f)
    }

    @Test fun thePanelIsThereAtOnce() {
        val shown = mutableStateOf(false)
        rule.setContent { PanelSlide(shown.value, Modifier.fillMaxSize()) { Box(Modifier.fillMaxSize().testTag("panel")) } }
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
        rule.set { shown.value = true }
        repeat(4) { rule.mainClock.advanceTimeByFrame() }
        assertEquals(0f, rule.onNodeWithTag("panel").fetchSemanticsNode().positionInRoot.y, 0f)
        rule.set { shown.value = false }
        repeat(4) { rule.mainClock.advanceTimeByFrame() }
        assertTrue(rule.onAllNodesWithTag("panel").fetchSemanticsNodes().isEmpty())
    }
}
